package dev.shinsou.kmp.content.acquisition

/*
 * The physical layout of the entries of an archive that is only listed (docs/architecture/0011 section 8.2): where each one's local header, data and data
 * descriptor lie, and whether what those say is what the central directory says. Where an entry lies is told apart from whether it can be imported: every
 * record whose local header can be found has a region (a directory, a link, an entry with a path the archive has twice, an unsafe name...), so two
 * records that share bytes are found whatever either of them is, and a valid file cannot share a region with a record that was left out of the index.
 */

/** What the local header and the data descriptor of an entry say, next to the central record. */
internal enum class ZipLocalVerdict {
    /** Flags, method, name, checksum and sizes (of the header and of the descriptor, when there is one) are the central record's. */
    AGREES,

    /** The local header disagrees with the central record in flags, method, name, checksum or sizes. */
    HEADER_MISMATCH,

    /** The data descriptor behind the data is not there, or says another checksum or size than the central record. */
    DESCRIPTOR_MISMATCH,
}

/** The bytes of an entry in the archive: [headerStart] until [end] (local header, name, extra field, data, descriptor), and what they say. */
internal class ZipRegion(val record: ZipEntryRecord, val headerStart: Long, val dataStart: Long, val end: Long, val verdict: ZipLocalVerdict) {
    /** Where the entry's data is, for expanding it. */
    fun toPlan(): ZipEntryPlan = ZipEntryPlan(record, dataStart, descriptorBytes = end - (dataStart + record.compressedSize))
}

/**
 * The region of [record], or null when its local header cannot be placed at all (it is not there, or its name, extra field or data run out of the
 * archive before the central directory at [centralOffset]). A region is given even when the header disagrees with the record: [ZipRegion.verdict] says so.
 */
internal fun delimitZipEntry(archive: EpubArchiveSource, record: ZipEntryRecord, centralOffset: Long): ZipRegion? {
    val local = readLocalHeader(archive, record, centralOffset) ?: return null
    val dataEnd = local.dataStart + record.compressedSize
    val descriptor = if (local.deferred) descriptorOf(archive, record, local, dataEnd, centralOffset) else DescriptorReading(0L, true)
    val verdict = when {
        !local.agreesWith(record) -> ZipLocalVerdict.HEADER_MISMATCH
        !descriptor.agrees -> ZipLocalVerdict.DESCRIPTOR_MISMATCH
        else -> ZipLocalVerdict.AGREES
    }
    return ZipRegion(record, record.localHeaderOffset, local.dataStart, dataEnd + descriptor.length, verdict)
}

/** The local header of [record] with where its data starts; null when there is no header there, or its name, extra field or data run out of the archive before the central directory. */
private fun readLocalHeader(archive: EpubArchiveSource, record: ZipEntryRecord, centralOffset: Long): LocalHeader? {
    val offset = record.localHeaderOffset
    val header = if (offset in 0..(centralOffset - ZIP_LOCAL_FIXED_SIZE)) archive.readExact(offset, ZIP_LOCAL_FIXED_SIZE).takeIf { it.hasSignature(0, ZIP_LOCAL_SIGNATURE) } else null
    val pathLength = header?.u16(26) ?: 0
    val extraLength = header?.u16(28) ?: 0
    val pathStart = offset + ZIP_LOCAL_FIXED_SIZE
    val dataStart = pathStart + pathLength + extraLength
    val fits = header != null && record.compressedSize >= 0 && dataStart <= centralOffset && dataStart + record.compressedSize <= centralOffset
    return if (fits) {
        LocalHeader(checkNotNull(header), header.u16(6), archive.readExact(pathStart, pathLength), archive.readExact(pathStart + pathLength, extraLength), dataStart)
    } else {
        null
    }
}

/** The fixed part of a local header, with its name and extra field, and where its data starts. */
private class LocalHeader(header: ByteArray, val flags: Int, val rawPath: ByteArray, val extra: ByteArray, val dataStart: Long) {
    val method: Int = header.u16(8)
    val crc32: Long = header.u32(14)
    val compressed: Long = header.u32(18)
    val expanded: Long = header.u32(22)
    val deferred: Boolean = (flags and ZIP_FLAG_DATA_DESCRIPTOR) != 0
    val saturated: Boolean get() = compressed == ZIP64_U32_SENTINEL || expanded == ZIP64_U32_SENTINEL

    /** The ZIP64 extra field of the local header; null when there is none (a field that is there twice or is cut short counts as none that can be trusted). */
    val zip64Field: ByteArray? by lazy(LazyThreadSafetyMode.NONE) {
        try {
            zip64ExtraFieldOrNull(extra)?.takeIf { it.size >= ZIP64_LOCAL_VALUES_BYTES }
        } catch (_: EpubAcquisitionException.InvalidArchive) {
            null
        }
    }

    /** Whether the sizes of the entry are ZIP64 ones, so that its data descriptor holds 8-byte sizes: the central or the local record says so. */
    fun sizesAreZip64(record: ZipEntryRecord): Boolean = record.sizesZip64 || saturated || zip64Field != null

    /** The original size the header gives; where it is saturated, the local ZIP64 field's (the original one first); null where only a descriptor can say it. */
    private fun givenExpanded(): Long? = if (expanded == ZIP64_U32_SENTINEL) zip64Field?.u64(0) else expanded

    private fun givenCompressed(): Long? = if (compressed == ZIP64_U32_SENTINEL) zip64Field?.u64(8) else compressed

    /** A saturated size with no ZIP64 field to say it is not a header that can be checked, unless a descriptor follows the data. */
    private fun isCheckable(): Boolean = !saturated || deferred || zip64Field != null

    /** Flags, method, name, and the checksum and sizes (a value that follows the data, in a descriptor, may be zero here) are the central record's. */
    fun agreesWith(record: ZipEntryRecord): Boolean {
        fun same(given: Long?, central: Long) = given == null || given == central || (deferred && given == 0L)
        return isCheckable() && flags == record.flags && method == record.compressionMethod && rawPath.contentEquals(record.rawPath) &&
            same(crc32, record.crc32) && same(givenCompressed(), record.compressedSize) && same(givenExpanded(), record.expandedSize)
    }
}

/** The data descriptor behind an entry's data: how many bytes it takes, and whether it says what the central record says. */
private class DescriptorReading(val length: Long, val agrees: Boolean)

/**
 * The data descriptor after the data of [record]: an optional signature, the checksum, then both sizes, in 4 bytes each, or in 8 bytes when the sizes of the
 * entry are ZIP64 ones ([LocalHeader.sizesAreZip64]; an entry whose offset only is ZIP64 has the narrow one). Whether the signature is there is read off
 * the bytes and settled by the values: the layout whose checksum and sizes are the central record's is the one. When none is, the descriptor is missing or
 * wrong, the entry is refused alone and its region ends at the end of its data (a guessed descriptor length could reach into the next entry's header).
 */
private fun descriptorOf(archive: EpubArchiveSource, record: ZipEntryRecord, local: LocalHeader, dataEnd: Long, centralOffset: Long): DescriptorReading {
    val width = if (local.sizesAreZip64(record)) 8 else 4
    val withoutSignature = 4 + 2 * width
    val available = minOf((4 + withoutSignature).toLong(), centralOffset - dataEnd).toInt()
    val bytes = if (available > 0) archive.readExact(dataEnd, available) else ByteArray(0)
    val signed = bytes.hasSignature(0, ZIP_DESCRIPTOR_SIGNATURE)
    fun matches(start: Int): Boolean =
        bytes.size >= start + withoutSignature && bytes.u32(start) == record.crc32 &&
            descriptorSize(bytes, start + 4, width) == record.compressedSize && descriptorSize(bytes, start + 4 + width, width) == record.expandedSize
    return when {
        signed && matches(4) -> DescriptorReading((4 + withoutSignature).toLong(), true)
        matches(0) -> DescriptorReading(withoutSignature.toLong(), true)
        // No descriptor that says the central record's values: the entry's region ends where its data does, so the next entry's header is not taken for part of it.
        else -> DescriptorReading(0L, false)
    }
}

/** A size of a descriptor (4 or 8 bytes); a value that does not fit is not any entry's size (-1). */
private fun descriptorSize(bytes: ByteArray, offset: Int, width: Int): Long =
    if (width == 4) bytes.u32(offset) else (bytes.u32(offset) or (bytes.u32(offset + 4) shl 32)).takeIf { it >= 0 } ?: -1L

private const val ZIP64_LOCAL_VALUES_BYTES: Int = 16
