package dev.shinsou.kmp.content.acquisition

import dev.shinsou.kmp.contract.ZipNameEncoding

/*
 * A ZIP that is only listed and unpacked entry by entry (docs/architecture/0011 section 8): the archives a user collects books in (a cloud
 * drive's export, a folder of novels), each of which can hold any number of TXT and EPUB files at any depth next to files that mean nothing
 * (desktop.ini, __MACOSX, .DS_Store). The reader is [ZipArchiveReader]'s, with its limits (entry count, central directory size, sizes,
 * compression ratio) and its streaming expansion; what differs is that the central directory is read leniently ([ZipNames.LENIENT]): a
 * name that is not UTF-8 (a legacy code page) is decoded, and an entry that is unsafe, encrypted or of an unsupported method is listed
 * and refused only if somebody asks for its bytes, so one such entry does not cost the archive its other books. The whole archive is
 * indexed when it is opened: every entry's local header is checked against its central record, and an entry whose data overlaps another's, that is
 * a symbolic link, whose path is another entry's too, or whose local header disagrees with the central directory, is marked with its
 * problem (and refused when it is read) while the others stay usable.
 */

/** Takes the expanded bytes of an entry, slice by slice: [buffer] is only valid during the call. */
public fun interface ZipBookSink {
    public fun accept(buffer: ByteArray, offset: Int, count: Int)
}

/** Why an entry cannot be expanded, when it cannot. */
public enum class ZipBookEntryProblem {
    /** The name is an absolute path, climbs out with `..`, or holds a control character: it is never expanded. */
    UNSAFE_PATH,

    /** The entry is encrypted. */
    ENCRYPTED,

    /** The entry is compressed with a method other than stored or DEFLATE. */
    UNSUPPORTED_METHOD,

    /** The entry is a Unix symbolic link: its data is the path it points to, not a file. */
    SYMLINK,

    /** Another entry of the archive has the same path: which of them is meant is not known, so none is taken. */
    DUPLICATE_PATH,

    /** The data of the entry overlaps that of another entry (or of its own header): the shared-data trick of an archive bomb. */
    OVERLAPPING_DATA,

    /** The local header of the entry (name, method, flags, checksum or sizes) does not say what the central directory says. */
    HEADER_MISMATCH,

    /** The data descriptor behind the entry's data is missing or says another checksum or size than the central directory. */
    DESCRIPTOR_MISMATCH,
}

/** One file of the archive; directories are not listed. */
public class ZipBookEntry internal constructor(
    internal val record: ZipEntryRecord,
    /** Where its data is, once its local header was checked; null for an entry that has a [problem]. */
    internal val plan: ZipEntryPlan?,
    private val indexProblem: ZipBookEntryProblem?,
) {
    /** The name as the archive spells it (decoded), with `/` between folders; for an [problem] of [ZipBookEntryProblem.UNSAFE_PATH] only to be shown. */
    public val path: String get() = record.path

    /** Whether the name is non-ASCII and the archive does not say it is UTF-8: its code page is a guess ([ZipBookArchive.legacyNames]). */
    public val legacyName: Boolean get() = record.legacyName

    /** Whether the name is a legacy one whose bytes are not UTF-8 either, so a code page was really guessed (a name that is valid UTF-8 is almost surely that). */
    public val guessedName: Boolean get() = record.legacyName && strictUtf8(record.rawPath) == null

    /** The name without its folders. */
    public val fileName: String get() = record.path.substringAfterLast('/')

    /** The size of the entry expanded. */
    public val byteSize: Long get() = record.expandedSize

    public val compressedSize: Long get() = record.compressedSize

    /**
     * The path as the archive is read when its names are read as [encoding] ([ZipBookArchive.open]'s `nameEncoding`), or null when that reading is not a safe
     * relative path. A name the archive gives in UTF-8 or in a Unicode Path field reads the same in any encoding.
     */
    public fun pathReadAs(encoding: ZipNameEncoding): String? =
        if (!record.legacyName) record.path else canonicalLenientZipPath(decodeLenientZipName(record.rawPath, encoding, utf8Flagged = false))

    /** Whether the name is the one of a valid Info-ZIP Unicode Path field: [rawPathBytes] is then only the fallback an old tool reads, and [path] is what the archive declares. */
    public val declaresUnicodePath: Boolean get() = record.unicodePathName

    /** The name field of the central record, as the archive holds it (before any code page is applied): a copy. */
    public fun rawPathBytes(): ByteArray = record.rawPath.copyOf()

    /** What keeps the entry from being expanded; null when it can be. */
    public val problem: ZipBookEntryProblem?
        get() = when {
            record.unsafePath -> ZipBookEntryProblem.UNSAFE_PATH
            record.flags and ENCRYPTION_FLAGS != 0 -> ZipBookEntryProblem.ENCRYPTED
            record.compressionMethod != METHOD_STORED && record.compressionMethod != METHOD_DEFLATE -> ZipBookEntryProblem.UNSUPPORTED_METHOD
            else -> indexProblem
        }

    private companion object {
        const val ENCRYPTION_FLAGS: Int = (1 shl 0) or (1 shl 6) or (1 shl 13)
        const val METHOD_STORED: Int = 0
        const val METHOD_DEFLATE: Int = 8
    }
}

/** An opened ZIP: its [entries], and [expand] for the bytes of one. Holds only the central directory and the places of the entries (bounded by the limits). */
public class ZipBookArchive private constructor(
    private val archive: EpubArchiveSource,
    /** Every file entry in the order of the central directory (directories are left out). */
    public val entries: List<ZipBookEntry>,
    /** Whether some name of the archive is non-ASCII without the archive saying it is UTF-8 (read by a code page or guessed UTF-8, [ZipNameEncoding]): the user can then choose another. */
    public val legacyNames: Boolean,
) {
    /** Whether some name is not even valid UTF-8, so a legacy code page was guessed for it ([ZipBookEntry.guessedName]). */
    public val guessedNames: Boolean get() = entries.any { it.guessedName }

    /**
     * Gives the expanded body of [entry] to [sink] in slices of at most 64 KiB and checks its size and CRC-32 at the end: a failure throws
     * [EpubAcquisitionException.InvalidArchive], and what was given before it is to be discarded. An entry with a [ZipBookEntry.problem] is refused.
     */
    public fun expand(entry: ZipBookEntry, sink: ZipBookSink) {
        val problem = entry.problem
        requireArchive(problem == null) { "ZIP entry cannot be read ($problem): ${entry.path}" }
        val plan = checkNotNull(entry.plan) { "ZIP entry has no place: ${entry.path}" }
        expandZipEntry(archive, plan) { buffer, offset, count -> sink.accept(buffer, offset, count) }
    }

    public companion object {
        /**
         * Reads the central directory of [archive] within [limits] and indexes every entry; an archive that is not a ZIP, is multi-disk, is over a
         * limit or has a central directory that does not hold together is refused with [EpubAcquisitionException.InvalidArchive].
         */
        public fun open(archive: EpubArchiveSource, limits: EpubArchiveLimits, nameEncoding: ZipNameEncoding = ZipNameEncoding.AUTO): ZipBookArchive {
            requireArchive(archive.byteSize <= limits.maximumArchiveBytes) { "ZIP archive exceeds the configured size limit" }
            val directory = readZipCentralDirectory(archive, limits, ZipNames.LENIENT, nameEncoding)
            return ZipBookArchive(archive, indexEntries(archive, directory), directory.records.any { it.legacyName })
        }
    }
}

/**
 * The whole archive's index: the region of every record whose local header can be found ([delimitZipEntry]: the header, the data and the data
 * descriptor, with what they say of the checksum and sizes), importable or not, then the regions sorted by where they begin: any two that share bytes are
 * found, whatever either record is (a directory, a link, a path the archive has twice, an unsafe name), and a valid file that shares a region with one of
 * them is marked too. The records of a path that is there more than once, the symbolic links, and the entries whose header or descriptor disagrees with
 * the central directory are marked as such. Only the entries at fault are marked.
 */
private fun indexEntries(archive: EpubArchiveSource, directory: ZipCentralDirectory): List<ZipBookEntry> {
    val records = directory.records
    val copies = HashMap<String, Int>(records.size)
    records.forEach { record -> if (!record.directory) copies[record.path] = (copies[record.path] ?: 0) + 1 }
    val regions = arrayOfNulls<ZipRegion>(records.size)
    records.forEachIndexed { index, record ->
        archive.cancellationCheckpoint()
        regions[index] = try {
            delimitZipEntry(archive, record, directory.offset)
        } catch (_: EpubAcquisitionException.InvalidArchive) {
            null
        }
    }
    val problems = Array(records.size) { index -> if (records[index].directory || records[index].unsafePath) null else problemOf(records[index], regions[index], copies) }
    markOverlaps(regions, problems)
    return records.indices.filterNot { records[it].directory }.map { index ->
        ZipBookEntry(records[index], if (problems[index] == null) regions[index]?.toPlan() else null, problems[index])
    }
}

/** Why the file [record] cannot be expanded, as its place and what its header and descriptor say show; null when nothing is wrong with it so far. */
private fun problemOf(record: ZipEntryRecord, region: ZipRegion?, copies: Map<String, Int>): ZipBookEntryProblem? = when {
    record.symlink -> ZipBookEntryProblem.SYMLINK
    (copies[record.path] ?: 0) > 1 -> ZipBookEntryProblem.DUPLICATE_PATH
    region == null || region.verdict == ZipLocalVerdict.HEADER_MISMATCH -> ZipBookEntryProblem.HEADER_MISMATCH
    region.verdict == ZipLocalVerdict.DESCRIPTOR_MISMATCH -> ZipBookEntryProblem.DESCRIPTOR_MISMATCH
    else -> null
}

/**
 * Marks every record whose region begins before the end of an earlier one's, and that earlier one: a file that shares bytes with any other record (a
 * directory or a link too, whether or not it is importable) is marked [ZipBookEntryProblem.OVERLAPPING_DATA] unless it is at fault for another reason already.
 */
private fun markOverlaps(regions: Array<ZipRegion?>, problems: Array<ZipBookEntryProblem?>) {
    fun mark(index: Int) {
        if (problems[index] == null && !checkNotNull(regions[index]).record.directory) problems[index] = ZipBookEntryProblem.OVERLAPPING_DATA
    }
    val placed = regions.indices.filter { regions[it] != null }.sortedBy { checkNotNull(regions[it]).headerStart }
    var holder = -1
    var holderEnd = 0L
    for (index in placed) {
        val region = checkNotNull(regions[index])
        if (holder >= 0 && region.headerStart < holderEnd) {
            mark(index)
            mark(holder)
            if (region.end > holderEnd) {
                holder = index
                holderEnd = region.end
            }
        } else {
            holder = index
            holderEnd = region.end
        }
    }
}

/**
 * The path of a ZIP entry: the name with `/` between folders, or null when it is not a safe relative path (an absolute path, a drive, a
 * `..` or `.` or empty folder, a control character such as NUL, a lone surrogate, or longer than the limit). Unlike the name of an EPUB entry (which is a URI) it may
 * hold `%` and any other character a file name can: it is shown and sorted, never used as a path to write to. A backslash is a separator (the
 * archives of Windows tools use it). A directory keeps its trailing `/`.
 */
internal fun canonicalLenientZipPath(decoded: String): String? {
    val normalized = decoded.replace('\\', '/')
    val directory = normalized.endsWith('/')
    val body = if (directory) normalized.dropLast(1) else normalized
    val safe = body.isNotBlank() && body.length <= MAX_ZIP_PATH_LENGTH && body.none(Char::isISOControl) && !body.hasLoneSurrogate() &&
        !body.startsWith('/') && !WINDOWS_DRIVE_PATH.containsMatchIn(body) && body.split('/').none { it.isEmpty() || it == "." || it == ".." }
    return if (safe) normalized else null
}

private val WINDOWS_DRIVE_PATH = Regex("^[A-Za-z]:/")
private const val MAX_ZIP_PATH_LENGTH: Int = 4096

/** Whether a surrogate of the text has no partner: such a name is not a name of any file system. */
private fun String.hasLoneSurrogate(): Boolean = indices.any { index ->
    val char = this[index]
    (char.isHighSurrogate() && !(index + 1 < length && this[index + 1].isLowSurrogate())) ||
        (char.isLowSurrogate() && !(index > 0 && this[index - 1].isHighSurrogate()))
}

/**
 * The name of a central record in the code page it was written in. With [ZipNameEncoding.AUTO] a name that is valid UTF-8 (what one marked with
 * general purpose bit 11 is, and a legacy name practically never is) is read as UTF-8; else it is read as GB18030 (the Windows code page
 * of a Simplified Chinese system, a superset of GBK) or Big5 (Traditional Chinese) when that reads as Chinese text, and last as CP437, the code page the ZIP
 * specification names for names without the flag, which decodes every byte.
 *
 * Whether a legacy reading is Chinese text, or the Western name CP437 reads it as: a Chinese reading has to be a valid sequence of the code page with
 * ideographs in it and none of the private-use or replacement characters, and when the CP437 reading is a Western word (every byte above 0x7F is an
 * accented Latin letter, and none is followed by the ASCII punctuation that Big5 uses as a second byte), it has to be the likelier one: made of characters of the
 * common part of the code page (GB2312 for GB18030, the two frequency levels of Big5) with the rare ones (extensions, user-defined) at most half of them,
 * and not an ideograph or two among Latin letters (`ñana` is `兀na` in Big5: it is not taken for a Chinese word whose every ideograph is stuck to a Latin letter).
 * A name whose CP437 reading is not a Western word (box drawing, Greek and mathematical signs: what the bytes of a Chinese name are in CP437) is Chinese even if its
 * characters are rare (`龘`). Where both GB18030 and Big5 read it, the one made of more ideographs wins, and a tie is GB18030, so a short name of a few
 * characters that both read as ideographs may come out in the wrong one.
 *
 * An [encoding] the user chose applies to every name that is not flagged as UTF-8 ([utf8Flagged]); a name that is not valid in it is read as [ZipNameEncoding.AUTO] would.
 */
internal fun decodeLenientZipName(rawPath: ByteArray, encoding: ZipNameEncoding = ZipNameEncoding.AUTO, utf8Flagged: Boolean = false): String {
    if (rawPath.none { it < 0 }) return rawPath.decodeToString()
    // A name flagged as UTF-8 that is not valid UTF-8 is a damaged one: it is read as any other.
    val utf8 = strictUtf8(rawPath)?.takeIf { utf8Flagged || encoding == ZipNameEncoding.AUTO || encoding == ZipNameEncoding.UTF_8 }
    return utf8 ?: decodeInEncoding(rawPath, encoding)
}

/** The name read as [encoding] (which is not valid UTF-8 where it is UTF-8: replacement characters); as it is guessed when [encoding] is automatic or the name is not valid in it. */
private fun decodeInEncoding(rawPath: ByteArray, encoding: ZipNameEncoding): String = when (encoding) {
    ZipNameEncoding.UTF_8 -> rawPath.decodeToString()
    ZipNameEncoding.CP437 -> cp437(rawPath)
    ZipNameEncoding.GBK -> legacyChinese(rawPath, SourceTextEncoding.GB18030)
    ZipNameEncoding.BIG5 -> legacyChinese(rawPath, SourceTextEncoding.BIG5)
    ZipNameEncoding.SHIFT_JIS -> decodeShiftJisName(rawPath)?.takeIf { '\ufffd' !in it }
    ZipNameEncoding.AUTO -> null
} ?: legacyChineseName(rawPath) ?: cp437(rawPath)

/** The name read as GB18030 or Big5 (the one made of more ideographs when both read it; a tie is GB18030), or null when neither reads as Chinese text and not a Western word. */
private fun legacyChineseName(rawPath: ByteArray): String? {
    val western = looksLikeWesternWord(rawPath)
    fun reading(encoding: SourceTextEncoding, pairs: PairCounts): String? = legacyChinese(rawPath, encoding)?.takeIf { text ->
        hasIdeograph(text) && (!western || (plausibleChinese(pairs) && !everyIdeographIsStuckToALatinLetter(text)))
    }
    val gb = reading(SourceTextEncoding.GB18030, gb2312Pairs(rawPath))
    // Where every second byte is an ASCII letter, a Western word of accented letters is the likelier text (`ñoño`: Big5 reads it as two characters).
    val big5 = if (western && everySecondByteIsALetter(rawPath)) null else reading(SourceTextEncoding.BIG5, big5Pairs(rawPath))
    return if (gb != null && big5 != null && ideographScore(big5) > ideographScore(gb)) big5 else gb ?: big5
}

/**
 * Whether CP437 reads [rawPath] as a Western word: every byte above 0x7F is an accented letter of the Latin alphabet (`ñ`, `ü`, `é`, `ß`), and none is
 * followed by ASCII punctuation that is a second byte of Big5 (`@ [ \ ] ^ _ \` { | } ~`), which a Western word does not have after a letter.
 */
private fun looksLikeWesternWord(rawPath: ByteArray): Boolean = rawPath.indices.all { index ->
    val byte = rawPath[index]
    byte >= 0 || (CP437_HIGH[byte.toInt() and 0x7f].let { it.isLetter() && it.code < LATIN_LETTER_LIMIT } &&
        (index + 1 >= rawPath.size || rawPath[index + 1].toInt().toChar() !in BIG5_TRAIL_PUNCTUATION))
}

/** Whether every byte above 0x7F of [rawPath] is followed by an ASCII letter (and there is one): the pattern of accented letters in a Western word. */
private fun everySecondByteIsALetter(rawPath: ByteArray): Boolean {
    var pairs = 0
    var letters = true
    rawPath.forEachIndexed { index, byte ->
        if (byte < 0) {
            pairs += 1
            letters = letters && index + 1 < rawPath.size && rawPath[index + 1].toInt().toChar().isAsciiLetter()
        }
    }
    return pairs > 0 && letters
}

private const val LATIN_LETTER_LIMIT: Int = 0x250
private const val BIG5_TRAIL_PUNCTUATION: String = "@[\\]^_`{|}~"

private fun isIdeograph(char: Char): Boolean = char in '\u4e00'..'\u9fff' || char in '\u3400'..'\u4dbf'

private fun hasIdeograph(text: String): Boolean = text.any(::isIdeograph) && text.none { it in '\ue000'..'\uf8ff' || it == '\ufffd' }

/** Whether every ideograph of [text] has an ASCII letter right next to it (`兀na`): a reading that is a Latin word with a Chinese character in it. */
private fun everyIdeographIsStuckToALatinLetter(text: String): Boolean = text.indices.filter { isIdeograph(text[it]) }.all { index ->
    (index > 0 && text[index - 1].isAsciiLetter()) || (index + 1 < text.length && text[index + 1].isAsciiLetter())
}

private fun Char.isAsciiLetter(): Boolean = this in 'A'..'Z' || this in 'a'..'z'

/** How many double-byte characters of a legacy reading are of the common part of its code page, and how many are not. */
private class PairCounts(val common: Int, val rare: Int)

/** A reading is Chinese text when it has common characters and its rare ones (extensions, user-defined, a stray accent) are at most half of them. */
private fun plausibleChinese(pairs: PairCounts): Boolean = pairs.common > 0 && pairs.rare * 2 <= pairs.common

private fun gb2312Pairs(bytes: ByteArray): PairCounts = countPairs(bytes) { lead, trail -> lead in 0xA1..0xF7 && trail in 0xA1..0xFE }

private fun big5Pairs(bytes: ByteArray): PairCounts =
    countPairs(bytes) { lead, trail -> lead in 0xA1..0xF9 && (trail in 0x40..0x7E || trail in 0xA1..0xFE) }

private fun countPairs(bytes: ByteArray, common: (lead: Int, trail: Int) -> Boolean): PairCounts {
    var commonCount = 0
    var rareCount = 0
    var index = 0
    while (index < bytes.size) {
        val lead = bytes[index].toInt() and 0xff
        if (lead < 0x80) {
            index += 1
            continue
        }
        val trail = if (index + 1 < bytes.size) bytes[index + 1].toInt() and 0xff else -1
        if (trail >= 0 && common(lead, trail)) commonCount += 1 else rareCount += 1
        // A GB18030 four-byte character (a digit as the second byte) is a rare one of four bytes.
        index += if (trail in 0x30..0x39) 4 else 2
    }
    return PairCounts(commonCount, rareCount)
}

private fun cp437(rawPath: ByteArray): String = buildString(rawPath.size) {
    rawPath.forEach { byte -> append(if (byte >= 0) byte.toInt().toChar() else CP437_HIGH[byte.toInt() and 0x7f]) }
}

/** How much of [text] reads as Chinese: ideographs count for it, private-use and replacement characters against it. */
private fun ideographScore(text: String): Int = text.sumOf { char ->
    when (char) {
        in '\u4e00'..'\u9fff', in '\u3400'..'\u4dbf' -> 1
        in '\ue000'..'\uf8ff', '\ufffd' -> -2
        else -> 0
    }.toInt()
}

internal fun strictUtf8(bytes: ByteArray): String? = try {
    bytes.decodeToString(throwOnInvalidSequence = true)
} catch (_: CharacterCodingException) {
    null
}

private fun legacyChinese(bytes: ByteArray, encoding: SourceTextEncoding): String? {
    val decoder = createLegacyChunkDecoder(encoding) ?: return null
    val out = StringBuilder()
    return if (decoder.feed(bytes, 0, bytes.size, true, out) && out.none { it == '�' }) out.toString() else null
}

/** CP437 for the bytes 0x80..0xFF. */
private const val CP437_HIGH: String =
    "ÇüéâäàåçêëèïîìÄÅÉæÆôöòûùÿÖÜ¢£¥₧ƒáíóúñÑªº¿⌐¬½¼¡«»░▒▓│┤╡╢╖╕╣║╗╝╜╛┐└┴┬├─┼╞╟╚╔╩╦╠═╬╧╨╤╥╙╘╒╓╫╪┘┌█▄▌▐▀αßΓπΣσµτΦΘΩδ∞φε∩≡±≥≤⌠⌡÷≈°∙·√ⁿ²■ "
