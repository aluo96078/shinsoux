package dev.shinsou.kmp.content.acquisition

import dev.shinsou.kmp.contract.ZipNameEncoding
import kotlinx.coroutines.CancellationException

/*
 * The ZIP container of an EPUB (docs/architecture/0011 section 3.5, stage S6): the end record (with ZIP64), the central
 * directory, the local headers, and the streaming expansion of one entry. Nothing here holds more than a 64 KiB slice of an
 * archive or of an expanded entry, and every 64-bit value of a ZIP64 archive has to agree with the local header it
 * describes, or the archive is refused (fail closed). Each check of a hostile archive is a `requireArchive`: one
 * line that says what is refused.
 */

/** Takes the expanded bytes of an entry, slice by slice: [buffer] is only valid during the call. */
internal fun interface ExpansionSink {
    fun accept(buffer: ByteArray, offset: Int, count: Int)
}

/** One central directory record, with its ZIP64 values resolved. */
@Suppress("LongParameterList") // What the central directory says of one entry; every field is set once where it is read.
internal class ZipEntryRecord(
    val path: String,
    rawPath: ByteArray,
    val flags: Int,
    val compressionMethod: Int,
    val crc32: Long,
    val compressedSize: Long,
    val expandedSize: Long,
    val localHeaderOffset: Long,
    val directory: Boolean,
    /** Whether a value of the record came from a ZIP64 extra field (then the local header has to agree with every one). */
    val zip64: Boolean,
    /**
     * The name is not a safe relative path (an absolute path, `..`, a control character...): only a [ZipNames.LENIENT] read keeps such a
     * record, so a caller that lists an archive of unknown content can skip it. [path] is then the name as decoded, never to be used as a path.
     */
    val unsafePath: Boolean = false,
    /** The record is a Unix symbolic link (its external attributes say so): its data is the link's target, never the contents of a file. */
    val symlink: Boolean = false,
    /** Whether the record's sizes are ZIP64 ones (a size field of the central record is saturated): the data descriptor of such an entry has 8-byte sizes. An entry whose offset only is ZIP64 has the 4-byte ones. */
    val sizesZip64: Boolean = false,
    /** The name was not UTF-8 and was read by a code page the reader guessed or was told ([ZipNameEncoding]); false when the archive gave the name in UTF-8 or in a Unicode Path field. */
    val legacyName: Boolean = false,
    /** The name is the one of a valid Unicode Path field (the name field [rawPath] is then only the fallback an old tool reads). */
    val unicodePathName: Boolean = false,
) {
    // The name as the directory spells it, kept only when it is not the UTF-8 of [path] (a record of 100,000 entries is held while the
    // book is imported: docs/architecture/0011 section 6.2).
    private val rawPathIfOther: ByteArray? = rawPath.takeUnless { it.contentEquals(path.encodeToByteArray()) }

    val rawPath: ByteArray get() = rawPathIfOther ?: path.encodeToByteArray()
}

internal class ZipCentralDirectory(
    /** Where the central directory starts: every entry's data ends at or before it. */
    val offset: Long,
    val records: List<ZipEntryRecord>,
)

/** A record whose local header was checked: where its compressed data starts, and the data descriptor that follows it (ZIP64 entries). */
internal class ZipEntryPlan(val record: ZipEntryRecord, val dataStart: Long, val descriptorBytes: Long = 0) {
    val dataEnd: Long get() = dataStart + record.compressedSize

    /** Where everything of the entry ends: its data and its descriptor. */
    val extentEnd: Long get() = dataEnd + descriptorBytes
}

/** Refuses the archive with [message] unless [condition] holds. */
internal inline fun requireArchive(condition: Boolean, message: () -> String) {
    if (!condition) throw invalidArchive(message())
}

/**
 * How the names (and the flags and compression methods) of the central directory are held to account. An EPUB is read [STRICT]: any
 * name that is not valid UTF-8 and a safe relative path, any unsupported method, refuses the archive. An archive of unknown content
 * that is only listed (the books inside a ZIP, docs/architecture/0011 section 8) is read [LENIENT]: names of the legacy code pages
 * are decoded ([decodeLenientZipName]), a record that is unsafe or of a method or encryption this reader does not take is kept, marked, and
 * refused only if it is read. The sizes, counts and ratios are bounded the same way in both.
 */
internal enum class ZipNames { STRICT, LENIENT }

/** Reads and bounds the central directory (ZIP or ZIP64) without touching any entry's data. */
internal fun readZipCentralDirectory(
    archive: EpubArchiveSource,
    limits: EpubArchiveLimits,
    names: ZipNames = ZipNames.STRICT,
    nameEncoding: ZipNameEncoding = ZipNameEncoding.AUTO,
): ZipCentralDirectory {
    val location = locateCentralDirectory(archive, limits)
    // The records are held: what a name may be (4,096 characters) times the entry count is not a bound, the size of the directory is.
    requireArchive(location.end - location.offset <= limits.maximumCentralDirectoryBytes) { "EPUB central directory exceeds the configured size limit" }
    var cursor = location.offset
    var expandedTotal = 0L
    // Bounded by the limits (at most 100,000) when the location was found.
    val entryCount = location.entryCount.toInt()
    val paths = HashSet<String>(entryCount)
    val records = ArrayList<ZipEntryRecord>(entryCount)
    repeat(entryCount) {
        val parsed = readCentralRecord(archive, cursor, location.end, names, nameEncoding)
        val record = parsed.record
        requireArchive(names == ZipNames.LENIENT || paths.add(record.path)) { "EPUB contains a duplicate entry path: ${record.path}" }
        if (!record.directory) {
            validateDeclaredZipLimits(record, expandedTotal, limits)
            expandedTotal += record.expandedSize
        }
        records += record
        cursor = parsed.nextCursor
    }
    requireArchive(cursor == location.end) { "EPUB central directory size does not match its entries" }
    requireArchive(names == ZipNames.LENIENT || records.any { !it.directory }) { "EPUB archive contains no resource entries" }
    return ZipCentralDirectory(location.offset, records)
}

private class ParsedRecord(val record: ZipEntryRecord, val nextCursor: Long)

/** Where the central directory is: the entries it holds, the offset it starts at, and where it ends (the next record). */
private class ZipLocation(val entryCount: Long, val offset: Long, val end: Long)

/** The fields of the classic end record. */
private class ClassicEndRecord(
    val disk: Int,
    val centralDisk: Int,
    val entriesOnDisk: Int,
    val entryCount: Int,
    val centralSize: Long,
    val centralOffset: Long,
) {
    /** Whether a field is saturated: the real value is in the ZIP64 end record. */
    val saturated: Boolean
        get() = listOf(disk, centralDisk, entriesOnDisk, entryCount).any { it == ZIP64_U16_SENTINEL } ||
            centralSize == ZIP64_U32_SENTINEL || centralOffset == ZIP64_U32_SENTINEL
}

private fun locateCentralDirectory(archive: EpubArchiveSource, limits: EpubArchiveLimits): ZipLocation {
    val eocdOffset = findEndOfCentralDirectory(archive)
    val end = archive.readExact(eocdOffset, ZIP_EOCD_FIXED_SIZE)
    val classic = ClassicEndRecord(end.u16(4), end.u16(6), end.u16(8), end.u16(10), end.u32(12), end.u32(16))
    val locatorOffset = eocdOffset - ZIP64_LOCATOR_SIZE
    val locator = if (locatorOffset >= 0) archive.readExact(locatorOffset, ZIP64_LOCATOR_SIZE) else null
    val hasLocator = locator != null && locator.hasSignature(0, ZIP64_LOCATOR_SIGNATURE)
    // The bytes before the end record are a locator unless the classic record is whole and its directory ends right there
    // (then they are the end of the last entry's comment, which may hold any bytes).
    val classicFits = !classic.saturated && classic.centralOffset + classic.centralSize == eocdOffset
    val useZip64 = hasLocator && !classicFits
    requireArchive(useZip64 || !classic.saturated) { "ZIP64 EPUB end record is missing" }
    val location = if (useZip64) {
        zip64Location(archive, checkNotNull(locator), locatorOffset, classic)
    } else {
        classicLocation(archive, classic, eocdOffset)
    }
    requireArchive(location.entryCount > 0 && location.entryCount <= limits.maximumEntries) {
        "EPUB must contain a bounded, non-empty entry set"
    }
    return location
}

private fun classicLocation(archive: EpubArchiveSource, classic: ClassicEndRecord, eocdOffset: Long): ZipLocation {
    requireArchive(classic.disk == 0 && classic.centralDisk == 0 && classic.entriesOnDisk == classic.entryCount) {
        "Multi-disk EPUB ZIP archives are unsupported"
    }
    val centralEnd = checkedEnd(classic.centralOffset, classic.centralSize, archive.byteSize, "EPUB central directory")
    requireArchive(centralEnd == eocdOffset) { "EPUB central directory is not contiguous with its end record" }
    return ZipLocation(classic.entryCount.toLong(), classic.centralOffset, centralEnd)
}

/**
 * The ZIP64 end record behind [locator]: it has to sit exactly between the central directory and the locator, be of the
 * standard size (no extensible data), describe one disk, and agree with every value the classic end record gives.
 */
private fun zip64Location(archive: EpubArchiveSource, locator: ByteArray, locatorOffset: Long, classic: ClassicEndRecord): ZipLocation {
    requireArchive(locator.u32(4) == 0L && locator.u32(16) == 1L) { "Multi-disk EPUB ZIP archives are unsupported" }
    val recordOffset = locator.u64(8)
    requireArchive(recordOffset <= locatorOffset - ZIP64_EOCD_FIXED_SIZE) { "EPUB ZIP64 end record exceeds the archive bounds" }
    requireArchive(recordOffset + ZIP64_EOCD_FIXED_SIZE == locatorOffset) { "EPUB ZIP64 end record is not contiguous with its locator" }
    val record = archive.readExact(recordOffset, ZIP64_EOCD_FIXED_SIZE)
    requireSignature(record, 0, ZIP64_EOCD_SIGNATURE, "EPUB ZIP64 end record")
    requireArchive(record.u64(4) == ZIP64_EOCD_FIXED_SIZE - 12L) { "EPUB ZIP64 end record has extensible data" }
    requireArchive(record.u32(16) == 0L && record.u32(20) == 0L) { "Multi-disk EPUB ZIP archives are unsupported" }
    val entriesOnDisk = record.u64(24)
    val entryCount = record.u64(32)
    val centralSize = record.u64(40)
    val centralOffset = record.u64(48)
    requireArchive(entriesOnDisk == entryCount) { "Multi-disk EPUB ZIP archives are unsupported" }
    requireArchive(classic.agreesWith(entriesOnDisk, entryCount, centralSize, centralOffset)) {
        "EPUB ZIP64 and classic end records disagree"
    }
    val centralEnd = checkedEnd(centralOffset, centralSize, recordOffset, "EPUB central directory")
    requireArchive(centralEnd == recordOffset) { "EPUB central directory is not contiguous with its end record" }
    return ZipLocation(entryCount, centralOffset, centralEnd)
}

/** A value the classic record gives (not saturated) has to be the one of the ZIP64 record. */
private fun ClassicEndRecord.agreesWith(onDisk: Long, count: Long, size: Long, offset: Long): Boolean =
    (disk == ZIP64_U16_SENTINEL || disk == 0) && (centralDisk == ZIP64_U16_SENTINEL || centralDisk == 0) &&
        (entriesOnDisk == ZIP64_U16_SENTINEL || entriesOnDisk.toLong() == onDisk) &&
        (entryCount == ZIP64_U16_SENTINEL || entryCount.toLong() == count) &&
        (centralSize == ZIP64_U32_SENTINEL || centralSize == size) &&
        (centralOffset == ZIP64_U32_SENTINEL || centralOffset == offset)

private fun readCentralRecord(archive: EpubArchiveSource, cursor: Long, centralEnd: Long, names: ZipNames, nameEncoding: ZipNameEncoding): ParsedRecord {
    val header = archive.readExact(cursor, ZIP_CENTRAL_FIXED_SIZE)
    requireSignature(header, 0, ZIP_CENTRAL_SIGNATURE, "EPUB central directory entry")
    val flags = header.u16(8)
    val method = header.u16(10)
    val pathLength = header.u16(28)
    val extraLength = header.u16(30)
    val commentLength = header.u16(32)
    val lenient = names == ZipNames.LENIENT
    if (!lenient) {
        rejectUnsafeZipFlags(flags)
        requireArchive(method == ZIP_METHOD_STORED || method == ZIP_METHOD_DEFLATE) { "EPUB ZIP compression method $method is unsupported" }
    }
    val variableSize = pathLength.toLong() + extraLength.toLong() + commentLength.toLong()
    val recordEnd = checkedEnd(cursor + ZIP_CENTRAL_FIXED_SIZE, variableSize, centralEnd, "EPUB central directory entry")
    requireArchive(lenient || pathLength > 0) { "EPUB ZIP entry has an empty path" }
    val rawPath = archive.readExact(cursor + ZIP_CENTRAL_FIXED_SIZE, pathLength)
    val named = if (lenient) {
        lenientZipPath(rawPath, unicodePathOf(archive, cursor + ZIP_CENTRAL_FIXED_SIZE + pathLength, extraLength, rawPath), nameEncoding, flags)
    } else {
        NamedPath(canonicalZipPath(decodeZipPath(rawPath)), unsafe = false, legacy = false, declared = false)
    }
    val path = named.path
    val directory = path.endsWith('/')
    val values = centralValues(archive, header, cursor + ZIP_CENTRAL_FIXED_SIZE + pathLength, extraLength, path)
    // Many ZIP tools store directories as an empty raw-DEFLATE stream (2 bytes), so a small
    // compressed body is tolerated as long as nothing expands. Directory bodies are never read.
    requireArchive(!directory || (values.expandedSize == 0L && values.compressedSize <= MAX_DIRECTORY_COMPRESSED_BYTES)) {
        "EPUB directory entry contains a body: $path"
    }
    val record = ZipEntryRecord(
        path = path,
        rawPath = rawPath,
        flags = flags,
        compressionMethod = method,
        crc32 = header.u32(16),
        compressedSize = values.compressedSize,
        expandedSize = values.expandedSize,
        localHeaderOffset = values.localOffset,
        directory = directory,
        zip64 = values.zip64,
        unsafePath = named.unsafe,
        symlink = isSymlinkAttributes(header.u32(38)),
        sizesZip64 = values.sizesZip64,
        legacyName = named.legacy,
        unicodePathName = named.declared,
    )
    return ParsedRecord(record, recordEnd)
}

private class NamedPath(val path: String, val unsafe: Boolean, val legacy: Boolean, val declared: Boolean)

/**
 * The path of a record read leniently: the Unicode Path extra field when it is valid, else the name decoded as the code page it was written
 * in (guessed, or [nameEncoding] when the user chose one); canonical when it is a safe relative path, else the name as decoded, marked unsafe.
 */
private fun lenientZipPath(rawPath: ByteArray, unicodePath: String?, nameEncoding: ZipNameEncoding, flags: Int): NamedPath {
    val utf8Flagged = (flags and ZIP_FLAG_UTF8_NAMES) != 0
    val decoded = unicodePath ?: decodeLenientZipName(rawPath, nameEncoding, utf8Flagged)
    // A non-ASCII name that the archive does not say is UTF-8 (no flag, no Unicode Path field): which code page it is in is a guess, even where its bytes happen
    // to be valid UTF-8, and the user may want to change it.
    val legacy = unicodePath == null && !utf8Flagged && rawPath.any { it < 0 }
    val canonical = canonicalLenientZipPath(decoded)
    val declared = unicodePath != null
    return NamedPath(canonical ?: decoded, unsafe = canonical == null, legacy = legacy, declared = declared)
}

/**
 * The name of the Info-ZIP Unicode Path extra field (id 0x7075: version 1, the CRC-32 of the name field it replaces, the name in UTF-8), when
 * the record has one that is valid: version 1, the checksum of [rawPath], and well-formed UTF-8. Anything else is as if there were none.
 */
private fun unicodePathOf(archive: EpubArchiveSource, extraOffset: Long, extraLength: Int, rawPath: ByteArray): String? {
    if (extraLength < ZIP_EXTRA_HEADER_BYTES + UNICODE_PATH_FIXED_BYTES) return null
    val extra = archive.readExact(extraOffset, extraLength)
    var found: String? = null
    var cursor = 0
    while (found == null && cursor + ZIP_EXTRA_HEADER_BYTES <= extra.size) {
        val size = extra.u16(cursor + 2)
        if (size > extra.size - cursor - ZIP_EXTRA_HEADER_BYTES) break
        if (extra.u16(cursor) == ZIP_UNICODE_PATH_FIELD_ID) found = unicodePathField(extra, cursor + ZIP_EXTRA_HEADER_BYTES, size, rawPath)
        cursor += ZIP_EXTRA_HEADER_BYTES + size
    }
    return found
}

/** The name in the Unicode Path field of [size] bytes at [start]: version 1, the checksum of [rawPath], valid UTF-8; else null. */
private fun unicodePathField(extra: ByteArray, start: Int, size: Int, rawPath: ByteArray): String? {
    val valid = size > UNICODE_PATH_FIXED_BYTES && extra[start].toInt() == 1 && extra.u32(start + 1) == Crc32().also { it.update(rawPath) }.value
    return if (valid) extra.copyOfRange(start + UNICODE_PATH_FIXED_BYTES, start + size).decodeToStringOrNull() else null
}

private fun ByteArray.decodeToStringOrNull(): String? = try {
    decodeToString(throwOnInvalidSequence = true)
} catch (_: CharacterCodingException) {
    null
}

/**
 * Whether the external attributes say the entry is a symbolic link: the file type in their high half (the Unix mode, `st_mode`) is a link. The host
 * that made the entry is deliberately not asked: Unix and macOS tools write the mode, and so do some tools that mark themselves as another host (a
 * mode copied into an archive made on FAT or NTFS); a link's data is the path it points to, never the text of a book, and a DOS-style attribute word
 * (the low half only) has zeros there, so an entry that says "link" in these bits is not read as a file wherever it comes from. The tools whose archives
 * this was checked against are listed in docs/architecture/0011 section 8.2.
 */
private fun isSymlinkAttributes(externalAttributes: Long): Boolean =
    ((externalAttributes ushr 16).toInt() and UNIX_FILE_TYPE_MASK) == UNIX_SYMLINK

/** The canonical path of a central record's name; a directory keeps its trailing slash. */
private fun canonicalZipPath(decoded: String): String {
    val directory = decoded.endsWith('/')
    val canonical = try {
        canonicalArchivePath(if (directory) decoded.dropLast(1) else decoded)
    } catch (error: IllegalArgumentException) {
        throw invalidArchive(error.message ?: "EPUB contains an unsafe entry path", error)
    }
    return if (directory) "$canonical/" else canonical
}

private class CentralValues(
    val compressedSize: Long,
    val expandedSize: Long,
    val localOffset: Long,
    val zip64: Boolean,
    /** A size field of the record was saturated: the sizes of the entry are ZIP64 ones. */
    val sizesZip64: Boolean,
)

/**
 * The sizes and offset of a central record: the 32-bit fields, and where one is saturated (0xFFFFFFFF) the ZIP64 extra
 * field (id 0x0001), which then holds exactly the saturated values (original size, compressed size, header offset, disk
 * number; in that order) and nothing else.
 */
private fun centralValues(archive: EpubArchiveSource, header: ByteArray, extraOffset: Long, extraLength: Int, path: String): CentralValues {
    val saturated = listOf(
        header.u32(24) == ZIP64_U32_SENTINEL, // original size
        header.u32(20) == ZIP64_U32_SENTINEL, // compressed size
        header.u32(42) == ZIP64_U32_SENTINEL, // header offset
        header.u16(34) == ZIP64_U16_SENTINEL, // disk number
    )
    var expanded = header.u32(24)
    var compressed = header.u32(20)
    var offset = header.u32(42)
    var disk = header.u16(34).toLong()
    if (saturated.any { it }) {
        val field = Zip64Field(zip64ExtraField(archive.readExact(extraOffset, extraLength), path), path)
        field.requireSize(saturated.take(3).count { it } * 8 + if (saturated[3]) 4 else 0)
        if (saturated[0]) expanded = field.nextLong()
        if (saturated[1]) compressed = field.nextLong()
        if (saturated[2]) offset = field.nextLong()
        if (saturated[3]) disk = field.nextInt()
    }
    requireArchive(disk == 0L) { "Multi-disk EPUB entries are unsupported" }
    return CentralValues(compressed, expanded, offset, saturated.any { it }, saturated[0] || saturated[1])
}

/** The values of a ZIP64 extra field, in order. */
private class Zip64Field(private val data: ByteArray, private val path: String) {
    private var cursor = 0

    fun requireSize(expected: Int) {
        requireArchive(data.size == expected) { "EPUB ZIP64 extra field does not match its record: $path" }
    }

    fun nextLong(): Long = data.u64(cursor).also { cursor += 8 }
    fun nextInt(): Long = data.u32(cursor).also { cursor += 4 }
}

/** The data of the ZIP64 extra field (id 0x0001) among [extra], which has to be there exactly once. */
private fun zip64ExtraField(extra: ByteArray, path: String): ByteArray =
    zip64ExtraFieldOrNull(extra) ?: throw invalidArchive("EPUB ZIP64 extra field is missing: $path")

/** The ZIP64 extra field among [extra]; null when there is none; a field that is there twice is a refusal. */
internal fun zip64ExtraFieldOrNull(extra: ByteArray): ByteArray? {
    var found: ByteArray? = null
    var cursor = 0
    while (cursor + 4 <= extra.size) {
        val id = extra.u16(cursor)
        val size = extra.u16(cursor + 2)
        if (size > extra.size - cursor - 4) break
        if (id == ZIP64_EXTRA_FIELD_ID) {
            requireArchive(found == null) { "EPUB ZIP64 extra field is repeated" }
            found = extra.copyOfRange(cursor + 4, cursor + 4 + size)
        }
        cursor += 4 + size
    }
    return found
}

private const val MAX_DIRECTORY_COMPRESSED_BYTES = 16L

/** The sizes a record declares: within the limits, and a ratio an inflater cannot exceed (the bomb check, before anything is expanded). */
private fun validateDeclaredZipLimits(record: ZipEntryRecord, expandedTotal: Long, limits: EpubArchiveLimits) {
    val path = record.path
    val expandedSize = record.expandedSize
    val compressedSize = record.compressedSize
    requireArchive(expandedSize <= limits.maximumEntryBytes) { "EPUB entry exceeds the configured size limit: $path" }
    requireArchive(compressedSize <= limits.maximumCompressedEntryBytes) {
        "EPUB compressed entry exceeds the configured size limit: $path"
    }
    requireArchive(expandedTotal <= limits.maximumExpandedBytes - expandedSize) { "EPUB expanded size exceeds the configured limit" }
    requireArchive(expandedSize == 0L || compressedSize > 0) { "EPUB entry has an invalid zero compressed size: $path" }
    requireArchive(expandedSize == 0L || compressionRatioOf(expandedSize, compressedSize) <= limits.maximumCompressionRatio) {
        "EPUB entry exceeds the compression-ratio limit: $path"
    }
}

private fun compressionRatioOf(expandedSize: Long, compressedSize: Long): Double {
    val ratio = expandedSize.toDouble() / compressedSize.toDouble()
    return if (ratio.isFinite()) ratio else Double.POSITIVE_INFINITY
}

/**
 * Checks the local header of every file entry against its central record, where its data is, and that no two entries
 * (header and data) overlap or reach into the central directory: the shared-data trick of an overlapping-entries bomb is refused.
 */
internal fun planZipEntries(archive: EpubArchiveSource, directory: ZipCentralDirectory): List<ZipEntryPlan> {
    // A directory entry is never read, so only a ZIP64 one (a form no earlier reader took) is held to its offset and its place.
    val located = directory.records.filter { !it.directory || it.zip64 }.map { record ->
        archive.cancellationCheckpoint()
        locateEntryData(archive, record, directory.offset)
    }
    var previousEnd = 0L
    located.sortedBy { it.record.localHeaderOffset }.forEach { plan ->
        requireArchive(plan.record.localHeaderOffset >= previousEnd) { "EPUB entries overlap: ${plan.record.path}" }
        previousEnd = plan.extentEnd
    }
    return located.filterNot { it.record.directory }
}

private fun locateEntryData(archive: EpubArchiveSource, record: ZipEntryRecord, centralOffset: Long): ZipEntryPlan =
    locateZipEntryData(archive, record, centralOffset, checkLocalValues = false)

/**
 * Checks the local header of [record] against it and says where its data is. With [checkLocalValues] the checksum and the sizes of the local header
 * have to be the central record's too (an entry whose sizes follow its data may leave them zero), which a reader of an archive of unknown
 * content asks and an EPUB, whose writers are many, is not held to.
 */
internal fun locateZipEntryData(archive: EpubArchiveSource, record: ZipEntryRecord, centralOffset: Long, checkLocalValues: Boolean): ZipEntryPlan {
    val offset = record.localHeaderOffset
    requireArchive(offset <= centralOffset - ZIP_LOCAL_FIXED_SIZE) { "EPUB local file header exceeds the archive bounds" }
    val header = archive.readExact(offset, ZIP_LOCAL_FIXED_SIZE)
    requireSignature(header, 0, ZIP_LOCAL_SIGNATURE, "EPUB local file header")
    val localFlags = header.u16(6)
    val pathLength = header.u16(26)
    val extraLength = header.u16(28)
    rejectUnsafeZipFlags(localFlags)
    requireArchive(localFlags == record.flags && header.u16(8) == record.compressionMethod) {
        "EPUB local and central ZIP headers disagree: ${record.path}"
    }
    val pathStart = offset + ZIP_LOCAL_FIXED_SIZE
    val dataStart = checkedEnd(pathStart, pathLength.toLong() + extraLength.toLong(), centralOffset, "EPUB local file header")
    requireArchive(archive.readExact(pathStart, pathLength).contentEquals(record.rawPath)) {
        "EPUB local and central entry paths disagree: ${record.path}"
    }
    val dataEnd = checkedEnd(dataStart, record.compressedSize, centralOffset, "EPUB compressed entry")
    val localSizes = LocalSizes(header, localFlags)
    requireArchive(!checkLocalValues || record.zip64 || localSizes.saturated || localSizes.agreesWith(record)) {
        "ZIP local header and central record disagree on the checksum or the sizes: ${record.path}"
    }
    val descriptorBytes = if (record.zip64 || localSizes.saturated) {
        requireLocalAgrees(archive, record, localSizes, Zip64Place(pathStart + pathLength, extraLength, dataEnd, centralOffset))
    } else {
        0L
    }
    return ZipEntryPlan(record, dataStart, descriptorBytes)
}

private class LocalSizes(header: ByteArray, flags: Int) {
    val crc32: Long = header.u32(14)
    val compressed: Long = header.u32(18)
    val expanded: Long = header.u32(22)
    val deferred: Boolean = (flags and ZIP_FLAG_DATA_DESCRIPTOR) != 0
    val saturated: Boolean get() = compressed == ZIP64_U32_SENTINEL || expanded == ZIP64_U32_SENTINEL

    /** Whether the checksum and sizes are the record's; a value that follows the data (a data descriptor) may be left zero. */
    fun agreesWith(record: ZipEntryRecord): Boolean {
        fun same(local: Long, central: Long) = local == central || (deferred && local == 0L)
        return same(crc32, record.crc32) && same(compressed, record.compressedSize) && same(expanded, record.expandedSize)
    }
}

/** Where the ZIP64 parts of an entry are: its local extra field, and the end of its data (a descriptor follows) before the central directory. */
private class Zip64Place(val extraOffset: Long, val extraLength: Int, val dataEnd: Long, val centralOffset: Long)

/**
 * The local header of a ZIP64 entry (or of one whose local sizes are saturated) has to give the very sizes and checksum of
 * the central record: both 64-bit values come from the local ZIP64 extra field where saturated. An entry whose sizes follow its data
 * (the data-descriptor flag) may leave them zero or saturated in the local header, and then has a data descriptor after its data, with
 * 8-byte sizes, which says the same. Returns the length of the descriptor (0 when there is none), which is part of the entry's extent.
 */
private fun requireLocalAgrees(archive: EpubArchiveSource, record: ZipEntryRecord, local: LocalSizes, place: Zip64Place): Long {
    var compressed: Long? = local.compressed
    var expanded: Long? = local.expanded
    if (local.saturated) {
        val field = zip64ExtraFieldOrNull(archive.readExact(place.extraOffset, place.extraLength))
        requireArchive(field != null || local.deferred) { "EPUB ZIP64 extra field is missing: ${record.path}" }
        // The local ZIP64 field holds both sizes, the original (uncompressed) one first.
        requireArchive(field == null || field.size >= ZIP64_LOCAL_FIELD_BYTES) { "EPUB local ZIP64 extra field is truncated: ${record.path}" }
        expanded = if (local.expanded != ZIP64_U32_SENTINEL) local.expanded else field?.u64(0)
        compressed = if (local.compressed != ZIP64_U32_SENTINEL) local.compressed else field?.u64(8)
    }
    // Sizes that follow the data may be left out here (zero); any size given is the central one.
    fun agrees(given: Long?, central: Long) = given == null || given == central || (local.deferred && given == 0L)
    requireArchive(agrees(compressed, record.compressedSize) && agrees(expanded, record.expandedSize) && agrees(local.crc32, record.crc32)) {
        "EPUB local and central ZIP64 values disagree: ${record.path}"
    }
    return if (local.deferred) descriptorBytesOf(archive, record, place) else 0L
}

/** The data descriptor after the data of a ZIP64 entry: an optional signature, the checksum, both sizes in 8 bytes, as the central record says. */
private fun descriptorBytesOf(archive: EpubArchiveSource, record: ZipEntryRecord, place: Zip64Place): Long {
    val available = minOf(ZIP_DESCRIPTOR_MAX_BYTES.toLong(), place.centralOffset - place.dataEnd).toInt()
    requireArchive(available >= ZIP_DESCRIPTOR_MIN_BYTES) { "EPUB ZIP64 data descriptor is missing: ${record.path}" }
    val bytes = archive.readExact(place.dataEnd, available)
    val start = if (bytes.hasSignature(0, ZIP_DESCRIPTOR_SIGNATURE)) 4 else 0
    requireArchive(available >= start + ZIP_DESCRIPTOR_MIN_BYTES) { "EPUB ZIP64 data descriptor is truncated: ${record.path}" }
    requireArchive(bytes.u32(start) == record.crc32 && bytes.u64(start + 4) == record.compressedSize && bytes.u64(start + 12) == record.expandedSize) {
        "EPUB ZIP64 data descriptor and central record disagree: ${record.path}"
    }
    return start + ZIP_DESCRIPTOR_MIN_BYTES.toLong()
}

/**
 * Expands one entry slice by slice into [sink], the compressed data read from [archive] in 64 KiB pieces, and
 * checks the declared sizes and the CRC-32 when the last slice is out: a mismatch throws, the slices already given are
 * to be discarded by the caller (a stage aborted, a buffer dropped). Memory: two 64 KiB buffers.
 */
internal fun expandZipEntry(archive: EpubArchiveSource, plan: ZipEntryPlan, sink: ExpansionSink) {
    val record = plan.record
    val crc = Crc32()
    val produced = when (record.compressionMethod) {
        ZIP_METHOD_STORED -> copyStored(archive, plan, crc, sink)
        ZIP_METHOD_DEFLATE -> inflateEntry(archive, plan, crc, sink)
        else -> throw invalidArchive("EPUB entry uses unsupported ZIP compression method ${record.compressionMethod}: ${record.path}")
    }
    requireArchive(produced == record.expandedSize) { "EPUB entry expanded size does not match its central record: ${record.path}" }
    requireArchive(crc.value == record.crc32) { "EPUB entry failed CRC-32 verification: ${record.path}" }
}

private fun copyStored(archive: EpubArchiveSource, plan: ZipEntryPlan, crc: Crc32, sink: ExpansionSink): Long {
    val record = plan.record
    requireArchive(record.compressedSize == record.expandedSize) { "Stored EPUB entry has mismatched sizes: ${record.path}" }
    var offset = 0L
    while (offset < record.expandedSize) {
        archive.cancellationCheckpoint()
        val count = minOf(ZIP_SLICE_BYTES.toLong(), record.expandedSize - offset).toInt()
        val slice = archive.readExact(plan.dataStart + offset, count)
        crc.update(slice)
        sink.accept(slice, 0, count)
        offset += count
    }
    return offset
}

private fun inflateEntry(archive: EpubArchiveSource, plan: ZipEntryPlan, crc: Crc32, sink: ExpansionSink): Long {
    val record = plan.record
    val inflater = RawInflater()
    try {
        val output = ByteArray(ZIP_SLICE_BYTES)
        var fed = 0L
        var produced = 0L
        while (!inflater.isFinished) {
            archive.cancellationCheckpoint()
            if (inflater.needsInput && fed < record.compressedSize) {
                val count = minOf(ZIP_SLICE_BYTES.toLong(), record.compressedSize - fed).toInt()
                inflater.setInput(archive.readExact(plan.dataStart + fed, count), 0, count)
                fed += count
            }
            // One byte more than the declared size is asked for, so a stream that expands further is caught at once.
            val room = minOf(output.size.toLong(), record.expandedSize - produced + 1).toInt()
            val count = inflateSlice(inflater, output, room, record.path)
            produced += count
            requireArchive(produced <= record.expandedSize) { "EPUB DEFLATE stream exceeds its declared size: ${record.path}" }
            if (count > 0) {
                crc.update(output, 0, count)
                sink.accept(output, 0, count)
            }
            // Input used up is not the end of the stream (the last bytes can still be inside the inflater, so it is asked
            // once more after the last of them is given): nothing produced and nothing left to give it, is.
            requireArchive(count > 0 || inflater.isFinished || (inflater.needsInput && fed < record.compressedSize)) {
                "EPUB DEFLATE stream ended early or made no progress: ${record.path}"
            }
        }
        requireArchive(inflater.remainingInput == 0 && fed == record.compressedSize) {
            "EPUB DEFLATE stream does not match its declared bounds: ${record.path}"
        }
        return produced
    } finally {
        inflater.close()
    }
}

/** One call of the inflater: a stream it finds malformed is a refusal of the archive (what the sink does with the bytes is not its business). */
private fun inflateSlice(inflater: RawInflater, output: ByteArray, room: Int, path: String): Int = try {
    inflater.inflate(output, 0, room)
} catch (error: IllegalArgumentException) {
    throw invalidArchive("EPUB entry could not be inflated: $path", error)
}

private fun findEndOfCentralDirectory(archive: EpubArchiveSource): Long {
    requireArchive(archive.byteSize >= ZIP_EOCD_FIXED_SIZE) { "EPUB ZIP end record is missing" }
    val tailSize = minOf(archive.byteSize, (ZIP_EOCD_FIXED_SIZE + ZIP_MAX_COMMENT_LENGTH).toLong()).toInt()
    val tailOffset = archive.byteSize - tailSize
    val tail = archive.readExact(tailOffset, tailSize)
    var cursor = tail.size - ZIP_EOCD_FIXED_SIZE
    var found = -1L
    while (cursor >= 0 && found < 0) {
        if (tail.hasSignature(cursor, ZIP_EOCD_SIGNATURE) && cursor + ZIP_EOCD_FIXED_SIZE + tail.u16(cursor + 20) == tail.size) {
            found = tailOffset + cursor
        }
        cursor--
    }
    requireArchive(found >= 0) { "EPUB ZIP end record is missing or malformed" }
    return found
}

private fun rejectUnsafeZipFlags(flags: Int) {
    val unsafe = ZIP_FLAG_ENCRYPTED or ZIP_FLAG_STRONG_ENCRYPTION or ZIP_FLAG_MASKED_HEADERS
    requireArchive((flags and unsafe) == 0) { "Encrypted ZIP containers are not supported for EPUB" }
}

private fun decodeZipPath(rawPath: ByteArray): String = try {
    rawPath.decodeToString(throwOnInvalidSequence = true)
} catch (error: CharacterCodingException) {
    throw invalidArchive("EPUB ZIP entry path is not valid UTF-8", error)
}

internal fun checkedEnd(start: Long, size: Long, bound: Long, label: String): Long {
    requireArchive(start in 0..bound) { "$label exceeds the archive bounds" }
    requireArchive(size in 0..(bound - start)) { "$label exceeds the archive bounds" }
    return start + size
}

/**
 * A cancellation, what is already a refusal, and running out of memory (which says nothing of the archive, and is reported as what it
 * is: docs/architecture/0012, problem 6) go on as they are; anything else a platform threw is a refusal with [message].
 */
private fun Throwable.asArchiveFailure(message: String): Throwable =
    if (this is CancellationException || this is EpubAcquisitionException.InvalidArchive || this is OutOfMemoryError) this else invalidArchive(message, this)

/** Exactly [byteCount] bytes of the archive from [offset]; a source that fails or comes up short is a refusal (a cancellation goes on). */
@Suppress("TooGenericExceptionCaught") // A host source may throw anything (a revoked document, an I/O error); none of it is a valid archive.
internal fun EpubArchiveSource.readExact(offset: Long, byteCount: Int): ByteArray {
    requireArchive(offset in 0..byteSize && byteCount >= 0 && byteCount.toLong() <= byteSize - offset) {
        "EPUB source read exceeds the archive bounds"
    }
    val bytes = try {
        read(offset, byteCount)
    } catch (error: Throwable) {
        throw error.asArchiveFailure("EPUB source read failed")
    }
    requireArchive(bytes.size == byteCount) { "EPUB source returned a truncated read" }
    return bytes
}

internal fun requireAvailable(archive: ByteArray, offset: Int, size: Int, label: String) {
    requireArchive(offset in 0..archive.size && size in 0..(archive.size - offset)) { "$label is truncated" }
}

internal fun requireSignature(archive: ByteArray, offset: Int, signature: Long, label: String) {
    requireAvailable(archive, offset, 4, label)
    requireArchive(archive.hasSignature(offset, signature)) { "$label has an invalid signature" }
}

internal fun ByteArray.hasSignature(offset: Int, signature: Long): Boolean =
    offset >= 0 && offset <= size - 4 && u32(offset) == signature

internal fun ByteArray.u16(offset: Int): Int {
    requireAvailable(this, offset, 2, "EPUB ZIP integer")
    return (this[offset].toInt() and 0xff) or ((this[offset + 1].toInt() and 0xff) shl 8)
}

internal fun ByteArray.u32(offset: Int): Long {
    requireAvailable(this, offset, 4, "EPUB ZIP integer")
    return (this[offset].toLong() and 0xffL) or
        ((this[offset + 1].toLong() and 0xffL) shl 8) or
        ((this[offset + 2].toLong() and 0xffL) shl 16) or
        ((this[offset + 3].toLong() and 0xffL) shl 24)
}

/** A 64-bit ZIP value; one that does not fit a signed `Long` is out of any archive's range and refused. */
internal fun ByteArray.u64(offset: Int): Long {
    requireAvailable(this, offset, 8, "EPUB ZIP integer")
    val value = u32(offset) or (u32(offset + 4) shl 32)
    requireArchive(value >= 0) { "EPUB ZIP64 value is out of range" }
    return value
}

internal fun invalidArchive(message: String, @Suppress("UNUSED_PARAMETER") cause: Throwable? = null): EpubAcquisitionException.InvalidArchive =
    EpubAcquisitionException.InvalidArchive(message)

internal const val ZIP_LOCAL_SIGNATURE: Long = 0x04034b50L
private const val ZIP_CENTRAL_SIGNATURE: Long = 0x02014b50L
private const val ZIP_EOCD_SIGNATURE: Long = 0x06054b50L
internal const val ZIP_DESCRIPTOR_SIGNATURE: Long = 0x08074b50L
private const val ZIP_DESCRIPTOR_MIN_BYTES: Int = 20
private const val ZIP_DESCRIPTOR_MAX_BYTES: Int = 24
private const val ZIP64_EOCD_SIGNATURE: Long = 0x06064b50L
private const val ZIP64_LOCATOR_SIGNATURE: Long = 0x07064b50L
internal const val ZIP_LOCAL_FIXED_SIZE: Int = 30
private const val ZIP_CENTRAL_FIXED_SIZE: Int = 46
private const val ZIP_EOCD_FIXED_SIZE: Int = 22
private const val ZIP64_EOCD_FIXED_SIZE: Int = 56
private const val ZIP64_LOCATOR_SIZE: Int = 20
private const val ZIP64_LOCAL_FIELD_BYTES: Int = 16
private const val ZIP64_EXTRA_FIELD_ID: Int = 0x0001
private const val ZIP_MAX_COMMENT_LENGTH: Int = 65_535
private const val ZIP64_U16_SENTINEL: Int = 0xffff
internal const val ZIP64_U32_SENTINEL: Long = 0xffffffffL
private const val ZIP_METHOD_STORED: Int = 0
private const val ZIP_METHOD_DEFLATE: Int = 8
private const val ZIP_FLAG_ENCRYPTED: Int = 1 shl 0
internal const val ZIP_FLAG_DATA_DESCRIPTOR: Int = 1 shl 3
private const val ZIP_FLAG_UTF8_NAMES: Int = 1 shl 11
private const val ZIP_FLAG_STRONG_ENCRYPTION: Int = 1 shl 6
private const val ZIP_FLAG_MASKED_HEADERS: Int = 1 shl 13
private const val ZIP_SLICE_BYTES: Int = 64 * 1024
private const val ZIP_EXTRA_HEADER_BYTES: Int = 4
private const val ZIP_UNICODE_PATH_FIELD_ID: Int = 0x7075
private const val UNICODE_PATH_FIXED_BYTES: Int = 5
private const val UNIX_FILE_TYPE_MASK: Int = 0xF000
private const val UNIX_SYMLINK: Int = 0xA000
