package dev.shinsou.kmp.content.acquisition

import dev.shinsou.kmp.crypto.Sha256

/**
 * Immutable random-access EPUB input owned by the host.
 *
 * A platform document picker can implement this with an app-private file or content-provider
 * handle.  Reads must return exactly [byteCount] bytes and the content must remain unchanged for
 * the lifetime of an acquisition.  Keeping this seam in common code prevents a large archive from
 * being copied into several `ByteArray`s merely to inspect ZIP headers and publish the original
 * package blob.
 */
public interface EpubArchiveSource {
    public val byteSize: Long
    public fun read(offset: Long, byteCount: Int): ByteArray
    /** Cooperative CPU/read checkpoint used by bounded parsers and platform inflaters. */
    public fun cancellationCheckpoint() {}
}

/** Byte-array compatibility source. The caller retains ownership until acquisition returns. */
public class ByteArrayEpubArchiveSource(
    private val bytes: ByteArray,
) : EpubArchiveSource {
    override val byteSize: Long get() = bytes.size.toLong()

    override fun read(offset: Long, byteCount: Int): ByteArray {
        require(offset in 0..bytes.size.toLong() && byteCount >= 0 &&
            byteCount.toLong() <= bytes.size.toLong() - offset) { "EPUB source read is out of bounds" }
        return bytes.copyOfRange(offset.toInt(), offset.toInt() + byteCount)
    }

    internal fun unsafeArray(): ByteArray = bytes
}

/**
 * One file of an EPUB archive, of [byteSize] expanded bytes.
 *
 * The production extractor gives a streaming entry (docs/architecture/0011 stage S6): nothing of its body is held, and each
 * read of it ([expand], [bytesWithin], [sha256Hex]) inflates it again from the archive, checking its declared size and
 * CRC-32 as it goes. The first full expansion also takes its SHA-256, which is kept (64 characters), so
 * the digest pass of an import and the verification of the entry are one expansion; publishing it is the second.
 * Compatibility extractors (and tests) give an entry that holds a bounded in-memory body.
 */
public class EpubArchiveEntry private constructor(
    public val path: String,
    public val byteSize: Long,
    public val compressedSizeBytes: Long,
    private val body: ByteArray?,
    private val stream: ((ExpansionSink) -> Unit)?,
) {
    public constructor(path: String, bytes: ByteArray, compressedSizeBytes: Long) : this(
        path = path,
        byteSize = bytes.size.toLong(),
        compressedSizeBytes = compressedSizeBytes,
        body = bytes.copyOf(),
        stream = null,
    )

    private var verifiedSha256: String? = null

    /** The expanded body as a new array: only for an entry that fits one, which an in-memory (compatibility) entry always does. */
    public val bytes: ByteArray get() = bytesWithin(Int.MAX_VALUE.toLong()).copyOf()

    init {
        require(compressedSizeBytes >= 0) { "EPUB compressed entry size must be non-negative" }
        require((body == null) != (stream == null)) { "An EPUB entry has either a body or a stream" }
    }

    /**
     * The expanded body, which must be at most [maximum] bytes (and fit one array), else [EpubAcquisitionException.InvalidArchive]
     * without reading anything. A streaming entry is expanded into an array of exactly its size. For an in-memory entry the
     * array is the entry's own: the caller must not modify it.
     */
    internal fun bytesWithin(maximum: Long): ByteArray {
        requireArchive(byteSize <= maximum && byteSize <= Int.MAX_VALUE.toLong()) { "EPUB entry is too large to be read whole: $path" }
        body?.let { return it }
        val output = ByteArray(byteSize.toInt())
        var written = 0
        val hash = if (verifiedSha256 == null) Sha256.Incremental() else null
        expand { buffer, offset, count ->
            requireArchive(count <= output.size - written) { "EPUB entry expanded further than declared: $path" }
            buffer.copyInto(output, written, offset, offset + count)
            hash?.update(buffer, offset, count)
            written += count
        }
        requireArchive(written == output.size) { "EPUB entry replay returned a different size: $path" }
        hash?.let { verifiedSha256 = it.finish().toLowerHex() }
        return output
    }

    /**
     * The first [maxBytes] bytes of the expanded body (all of it when that is less): a streaming entry is inflated until they are out
     * and no further, so a header is read without the entry. A body read to its end is verified as any expansion is.
     */
    internal fun head(maxBytes: Int): ByteArray {
        val wanted = minOf(byteSize, maxBytes.toLong()).toInt()
        val output = ByteArray(wanted)
        val owned = body
        if (owned != null) {
            owned.copyInto(output, 0, 0, wanted)
        } else if (wanted > 0) {
            expandHead(output, wanted)
        }
        return output
    }

    private fun expandHead(output: ByteArray, wanted: Int) {
        var written = 0
        try {
            expand { buffer, offset, count ->
                val take = minOf(count, wanted - written)
                buffer.copyInto(output, written, offset, offset + take)
                written += take
                if (written >= wanted && wanted < byteSize) throw HeadComplete
            }
        } catch (_: HeadComplete) {
            // Enough: the rest of the entry is not read.
        }
    }

    /**
     * The SHA-256 (lowercase hex) of the expanded body. A streaming entry is inflated once, with its size and CRC-32
     * checked, and the digest is kept: the entry is verified by this, so an import hashes every entry in one expansion.
     */
    internal fun sha256Hex(): String {
        verifiedSha256?.let { return it }
        val hash = Sha256.Incremental()
        expand { buffer, offset, count -> hash.update(buffer, offset, count) }
        return hash.finish().toLowerHex().also { verifiedSha256 = it }
    }

    /** Gives the expanded body to [sink] in slices of at most 64 KiB; a streaming entry is verified when the last slice is out. */
    internal fun expand(sink: ExpansionSink) {
        val owned = body
        if (owned != null) {
            var offset = 0
            while (offset < owned.size) {
                val count = minOf(EXPANSION_SLICE_BYTES, owned.size - offset)
                sink.accept(owned, offset, count)
                offset += count
            }
        } else {
            checkNotNull(stream)(sink)
        }
    }

    internal companion object {
        fun fromStream(
            path: String,
            byteSize: Long,
            compressedSizeBytes: Long,
            stream: (ExpansionSink) -> Unit,
        ): EpubArchiveEntry = EpubArchiveEntry(path, byteSize, compressedSizeBytes, body = null, stream = stream)
    }
}

private const val EXPANSION_SLICE_BYTES: Int = 64 * 1024

/** What [EpubArchiveEntry.head] stops an expansion with when it has the bytes it wanted. */
private object HeadComplete : RuntimeException("The head of the entry is read")

private fun ByteArray.toLowerHex(): String = joinToString("") { it.toUByte().toString(16).padStart(2, '0') }

/**
 * Platform seam for ZIP extraction. Compatibility implementations receive the exact archive bytes
 * and may return bounded expanded bodies. The production implementation returns streaming entries
 * over the random-access source; the common acquisition service revalidates every limit.
 */
public fun interface EpubArchiveExtractor {
    public fun extract(archiveBytes: ByteArray, limits: EpubArchiveLimits): List<EpubArchiveEntry>

    /**
     * Streaming/random-access entry point. Legacy extractors remain source compatible and receive
     * one bounded materialization; the production extractor overrides this method.
     */
    public fun extract(archive: EpubArchiveSource, limits: EpubArchiveLimits): List<EpubArchiveEntry> {
        if (archive.byteSize > limits.maximumArchiveBytes || archive.byteSize > Int.MAX_VALUE.toLong()) {
            throw invalidArchive("EPUB archive exceeds the configured size limit")
        }
        return extract(archive.readExact(0, archive.byteSize.toInt()), limits)
    }
}

/**
 * Production OCF ZIP reader shared by every target (docs/architecture/0011 stage S6).
 *
 * The central directory (ZIP or ZIP64) and every local header are parsed and bounded before any entry is inflated, and
 * an entry is not inflated here at all: the entries returned stream their body from the archive when they are read, each
 * checked against its declared size and CRC-32 at the end of an expansion (the digest pass of an import is the first one).
 * Only the two methods required by OCF (stored and raw DEFLATE) are accepted; encrypted and multi-disk archives fail
 * closed; local headers must agree with their central records (every 64-bit value of a ZIP64 entry included), entries
 * must not overlap, and the sizes and ratio declared are limited before anything is expanded. The raw inflater
 * ([RawInflater]) is the only platform-specific operation.
 */
public class BoundedEpubArchiveExtractor : EpubArchiveExtractor {
    override fun extract(archiveBytes: ByteArray, limits: EpubArchiveLimits): List<EpubArchiveEntry> {
        return extract(ByteArrayEpubArchiveSource(archiveBytes), limits)
    }

    override fun extract(archive: EpubArchiveSource, limits: EpubArchiveLimits): List<EpubArchiveEntry> {
        if (archive.byteSize > limits.maximumArchiveBytes) {
            throw invalidArchive("EPUB archive exceeds the configured size limit")
        }
        val directory = readZipCentralDirectory(archive, limits)
        return planZipEntries(archive, directory).map { plan ->
            EpubArchiveEntry.fromStream(
                path = plan.record.path,
                byteSize = plan.record.expandedSize,
                compressedSizeBytes = plan.record.compressedSize,
            ) { sink -> expandZipEntry(archive, plan, sink) }
        }.sortedBy(EpubArchiveEntry::path)
    }
}

public data class EpubArchiveLimits(
    /** The most of an archive file (docs/architecture/0011 stage S6: 256 GiB; the disk, checked before an import, is the real limit). */
    val maximumArchiveBytes: Long = DEFAULT_MAXIMUM_EPUB_ARCHIVE_BYTES,
    /** The most entries (100,000, what the content manifest takes at most). */
    val maximumEntries: Int = 100_000,
    val maximumEntryBytes: Long = DEFAULT_MAXIMUM_EPUB_ARCHIVE_BYTES,
    /** The most of all entries expanded together. */
    val maximumExpandedBytes: Long = 2 * DEFAULT_MAXIMUM_EPUB_ARCHIVE_BYTES,
    val maximumCompressionRatio: Double = 200.0,
    /** What a container, an encryption document or the XML of any other part may be, and what a package or navigation document may be to be read as a tree: parsed whole. */
    val maximumXmlBytes: Long = 4L * 1024 * 1024,
    /**
     * What a package document, a navigation document or an NCX may be (64 MiB): one larger than [maximumXmlBytes] is read as a stream, of which
     * only what an import needs is kept ([StreamingXmlParser]); a larger one is refused (a navigation document is then left out, and the book is
     * cut by its NCX or its spine).
     */
    val maximumLargeXmlBytes: Long = 64L * 1024 * 1024,
    /** The most of one entry's compressed data (read in slices; a bound on what a declared size can claim). */
    val maximumCompressedEntryBytes: Long = DEFAULT_MAXIMUM_EPUB_ARCHIVE_BYTES,
    /**
     * The most the central directory may be (8 MiB: names, extra fields and comments of every entry). Its records are held while the book is
     * read, and an entry may have a name of 4,096 characters, so the count of entries alone does not bound what is held.
     */
    val maximumCentralDirectoryBytes: Long = 8L * 1024 * 1024,
) {
    init {
        require(maximumArchiveBytes > 0) { "Maximum EPUB archive size must be positive" }
        require(maximumEntries in 1..100_000) { "Maximum EPUB entry count must fit the content manifest" }
        require(maximumEntryBytes > 0) { "Maximum EPUB entry size must be positive" }
        require(maximumExpandedBytes > 0) { "Maximum EPUB expanded size must be positive" }
        require(maximumCompressionRatio.isFinite() && maximumCompressionRatio >= 1.0) {
            "Maximum EPUB compression ratio must be finite and at least one"
        }
        require(maximumXmlBytes > 0 && maximumXmlBytes <= maximumEntryBytes && maximumXmlBytes <= Int.MAX_VALUE) {
            "Maximum EPUB XML size must be positive, addressable and no larger than an entry"
        }
        require(maximumLargeXmlBytes >= maximumXmlBytes) { "Maximum streamed EPUB XML size must not be smaller than the size read whole" }
        require(maximumCompressedEntryBytes > 0) { "Maximum compressed EPUB entry size must be positive" }
        require(maximumCentralDirectoryBytes > 0) { "Maximum EPUB central directory size must be positive" }
    }
}

/**
 * 8 MiB: the largest spine document (XHTML or HTML) the EPUB reader's renderer loads, as one response, to show a chapter in the layout of the
 * book. The renderer's own limit ([dev.shinsou.kmp.reader.EpubRenderMemoryPolicy.DEFAULT_MAXIMUM_DOCUMENT_BYTES]) is this constant, and an import
 * checks the book against it ([EpubAcquisitionService.layoutBlocker]): a book is never imported to be read in its layout with a document the
 * renderer will not open.
 */
public const val EPUB_RENDERER_MAX_DOCUMENT_BYTES: Long = 8L * 1024 * 1024

/** The spine document of an EPUB that the reader cannot show in the layout of the book: [href] is [byteSize] bytes, over [maximumBytes]. */
public class EpubOversizedDocument(
    public val href: String,
    public val byteSize: Long,
    public val maximumBytes: Long,
)

/** 256 GiB: the largest EPUB archive an import takes (the free disk is checked first; the ZIP64 offsets reach far beyond). */
public const val DEFAULT_MAXIMUM_EPUB_ARCHIVE_BYTES: Long = 256L * 1024 * 1024 * 1024

@Suppress("LongParameterList") // One bound for each thing an import holds, each with a default; a test lowers one.
public class EpubAcquisitionPolicy(
    public val archiveLimits: EpubArchiveLimits = EpubArchiveLimits(),
    /** Empty by default: encrypted resources fail closed until a lawful provider is installed. */
    supportedEncryptionAlgorithms: Set<String> = emptySet(),
    /**
     * The most one body of an EPUB (the archive, an entry) may be. Bodies are streamed into the content store
     * (docs/architecture/0011 stage S6), so this is the blob store's own limit by default and the store's takes
     * over when smaller.
     */
    public val maximumBodyBytes: Long = DEFAULT_MAXIMUM_EPUB_BODY_BYTES,
    /**
     * What an EPUB (its archive and each expanded entry) may be to be read as text: its documents are read into memory for that,
     * until stage S7 reads them in parts. [LEGACY_EPUB_BODY_BYTES] (64 MiB, what an EPUB could be before stage S6); a test lowers it.
     */
    public val legacyBodyBytes: Long = LEGACY_EPUB_BODY_BYTES,
    /**
     * The most one spine document of a book larger than that may be to be read as rich text (docs/architecture/0011 stage S7): a
     * document is read whole, one at a time ([LARGE_RICH_DOCUMENT_BYTES], 32 MiB); a book with a larger one is read in its own layout.
     */
    public val largeRichDocumentBytes: Long = LARGE_RICH_DOCUMENT_BYTES,
    /**
     * The most one spine document may be for a book to be read as text held whole (docs/architecture/0012, problem 5): [HELD_RICH_DOCUMENT_BYTES]
     * (8 MiB, what the renderer shows too). A book with a larger document is read a document at a time, from scratch files, whatever the size of
     * its archive, because a document that large cannot be held beside the rest of the book on a small heap.
     */
    public val heldDocumentBytes: Long = HELD_RICH_DOCUMENT_BYTES,
    /**
     * The most all the spine documents of a book together may be for it to be read as text held whole (docs/architecture/0012, second round, item 2):
     * [HELD_RICH_MARKUP_TOTAL_BYTES] (16 MiB). A book with more markup than that is read a document at a time too, because the whole book is in
     * memory on the held path: at -Xmx128m it takes 24 MiB of dense markup and not 32.
     */
    public val heldMarkupTotalBytes: Long = HELD_RICH_MARKUP_TOTAL_BYTES,
) {
    /** What all the entries of an EPUB may expand to, to be read as text: 8 times [legacyBodyBytes] (512 MiB, the total the extractor took before stage S6). */
    public val legacyExpandedBytes: Long get() = legacyBodyBytes * LEGACY_EPUB_EXPANDED_FACTOR

    public val supportedEncryptionAlgorithms: Set<String> = supportedEncryptionAlgorithms.toSet()

    init {
        require(
            maximumBodyBytes > 0 && legacyBodyBytes > 0 && largeRichDocumentBytes > 0 && heldDocumentBytes > 0 && heldMarkupTotalBytes > 0,
        ) {
            "Maximum EPUB body size must be positive"
        }
        require(supportedEncryptionAlgorithms.all { algorithm ->
            algorithm.isNotBlank() && algorithm.length <= 2048 && algorithm.none(Char::isISOControl)
        }) { "Supported EPUB encryption algorithms must be bounded and printable" }
    }
}

/** 1 TiB: what a file-backed blob store takes of one body; a smaller store limit takes over. */
public const val DEFAULT_MAXIMUM_EPUB_BODY_BYTES: Long = 1L shl 40

/**
 * 64 MiB: what an EPUB body could be before stage S6 (the archive and every entry were held whole). An EPUB within it
 * (the archive and each expanded entry) keeps the rich-text reading and the text conversions, which read documents into memory
 * until stage S7; a larger one is read in its own layout.
 */
public const val LEGACY_EPUB_BODY_BYTES: Long = 64L * 1024 * 1024

/**
 * 8 MiB: the largest spine document of a book read as text held whole. A book with a larger one (and a document may be [LARGE_RICH_DOCUMENT_BYTES],
 * 32 MiB) is read in parts, the way a book of more than [LEGACY_EPUB_BODY_BYTES] is, so its import id is the id of a book read in parts.
 */
public const val HELD_RICH_DOCUMENT_BYTES: Long = EPUB_RENDERER_MAX_DOCUMENT_BYTES

/**
 * 16 MiB: the most the spine documents of a book may total for it to be read as text held whole (the book is in memory all at once on that path).
 * Measured on the desktop JVM with dense documents (docs/reports/0012, second round): the held path imports 24 MiB of markup at -Xmx128m and runs
 * out of memory at 32 MiB; at 112m it takes 16 MiB and not 24; at 96m 8 MiB and not 16. 16 MiB is what 112m takes, so 128m has a margin of one
 * eighth. A book with more is read in parts, so its import id is the id of a book read in parts.
 */
public const val HELD_RICH_MARKUP_TOTAL_BYTES: Long = 2 * HELD_RICH_DOCUMENT_BYTES

/** How many times [LEGACY_EPUB_BODY_BYTES] all the entries of a book may expand to, to be read as text: 512 MiB. */
public const val LEGACY_EPUB_EXPANDED_FACTOR: Long = 8

/** What a stylesheet may be in a book that was importable before stage S6 (read whole to find the resources it names); in a larger book it is as small as an XML part. */
internal const val MAX_PARSED_EPUB_RESOURCE_BYTES: Long = LEGACY_EPUB_BODY_BYTES

public sealed class EpubAcquisitionException(message: String) : IllegalArgumentException(message) {
    /**
     * Whether the book is refused for a limit it exceeds (its size, its number of parts, how much metadata it may have) and not because it
     * is not a valid EPUB: what a screen tells apart as "too large".
     */
    public open val isLimitExceeded: Boolean get() = false

    public class InvalidArchive(message: String) : EpubAcquisitionException(message) {
        override val isLimitExceeded: Boolean
            get() = LIMIT_WORDS.any { it in message.orEmpty() }
    }

    public open class InvalidPackage(message: String) : EpubAcquisitionException(message)

    /**
     * The persisted metadata of the book would be over what a stored row (or all the rows of one book) may be, not that the book is
     * invalid: a book with chapters is stored by chapter and does not need one row; publishing it whole reports this.
     */
    public class PersistenceLimitExceeded(message: String) : InvalidPackage(message) {
        override val isLimitExceeded: Boolean get() = true
    }

    /** An XML part of the package (its package document, navigation) is larger than the size it may be ([maximumBytes]). */
    public class XmlPartTooLarge(
        public val path: String,
        public val byteSize: Long,
        public val maximumBytes: Long,
    ) : InvalidPackage(
        "EPUB XML part $path is $byteSize bytes, over the $maximumBytes bytes a package part may be",
    ) {
        override val isLimitExceeded: Boolean get() = true
    }

    /**
     * A line of the text of the document [href] (a paragraph with no break in it) is longer than the [maximumChars] a line may be, which is
     * held whole while it is read; it was refused when it reached [chars].
     */
    public class LineTooLong(
        public val href: String,
        public val chars: Long,
        public val maximumChars: Long,
    ) : EpubAcquisitionException(
        "EPUB document $href has a line of text of $chars characters or more, over the $maximumChars characters a line may be",
    ) {
        override val isLimitExceeded: Boolean get() = true
    }

    public class ResourceMissing(public val path: String) :
        EpubAcquisitionException("EPUB resource is missing: $path")
    public class UnsupportedEncryption(public val algorithms: Set<String>) :
        EpubAcquisitionException("EPUB uses unsupported encryption: ${algorithms.sorted().joinToString()}")
}

private val LIMIT_WORDS = listOf("exceeds", "too large", "larger than", "bounded")

internal fun validateArchiveEntries(
    archiveByteSize: Long,
    entries: List<EpubArchiveEntry>,
    limits: EpubArchiveLimits,
): List<EpubArchiveEntry> {
    if (archiveByteSize !in 0..limits.maximumArchiveBytes) {
        throw EpubAcquisitionException.InvalidArchive("EPUB archive exceeds the configured size limit")
    }
    if (entries.isEmpty() || entries.size > limits.maximumEntries) {
        throw EpubAcquisitionException.InvalidArchive("EPUB must contain a bounded, non-empty entry set")
    }
    var expanded = 0L
    val paths = HashSet<String>()
    entries.forEach { entry ->
        val canonical = runCatching { canonicalArchivePath(entry.path) }.getOrElse { error ->
            throw EpubAcquisitionException.InvalidArchive(error.message ?: "EPUB contains an unsafe entry path")
        }
        if (canonical != entry.path) {
            throw EpubAcquisitionException.InvalidArchive("EPUB entry paths must already be canonical: ${entry.path}")
        }
        if (!paths.add(canonical)) {
            throw EpubAcquisitionException.InvalidArchive("EPUB contains a duplicate entry path: $canonical")
        }
        if (entry.byteSize > limits.maximumEntryBytes) {
            throw EpubAcquisitionException.InvalidArchive("EPUB entry exceeds the configured size limit: $canonical")
        }
        if (entry.compressedSizeBytes > limits.maximumCompressedEntryBytes) {
            throw EpubAcquisitionException.InvalidArchive(
                "EPUB compressed entry exceeds the configured size limit: $canonical",
            )
        }
        if (expanded > limits.maximumExpandedBytes - entry.byteSize) {
            throw EpubAcquisitionException.InvalidArchive("EPUB expanded size exceeds the configured limit")
        }
        expanded += entry.byteSize
        if (entry.byteSize > 0 && entry.compressedSizeBytes == 0L) {
            throw EpubAcquisitionException.InvalidArchive("EPUB entry has an invalid zero compressed size: $canonical")
        }
        if (entry.byteSize > 0) {
            val ratio = entry.byteSize.toDouble() / entry.compressedSizeBytes.toDouble()
            if (!ratio.isFinite() || ratio > limits.maximumCompressionRatio) {
                throw EpubAcquisitionException.InvalidArchive("EPUB entry exceeds the compression-ratio limit: $canonical")
            }
        }
    }
    return entries.sortedBy(EpubArchiveEntry::path)
}

internal fun canonicalArchivePath(value: String): String {
    require(value.isNotBlank() && value.length <= MAX_EPUB_PATH_LENGTH) { "EPUB entry path must be bounded" }
    require(value.none(Char::isISOControl) && '\\' !in value && '%' !in value) {
        "EPUB entry path contains unsafe characters"
    }
    require(value.isWellFormedUtf16Path()) { "EPUB entry path contains malformed Unicode" }
    require(!value.startsWith('/') && !WINDOWS_DRIVE.containsMatchIn(value) &&
        !URI_SCHEME.containsMatchIn(value)
    ) { "EPUB entry path must be relative" }
    require(!value.endsWith('/')) { "EPUB directory entries are not resources" }
    val segments = value.split('/')
    require(segments.none { it.isEmpty() || it == "." || it == ".." }) { "EPUB entry path contains traversal" }
    return segments.joinToString("/")
}

/** Resolves an OPF/CSS/XHTML relative reference to an exact archive path. */
internal fun resolveArchivePath(basePath: String, reference: String): String {
    require(reference.isNotBlank() && reference.length <= MAX_EPUB_REFERENCE_LENGTH) {
        "EPUB resource reference must be bounded"
    }
    require(reference.none(Char::isISOControl) && '\\' !in reference) { "EPUB resource reference is unsafe" }
    require(!reference.startsWith('/') && !reference.startsWith("//") && !URI_SCHEME.containsMatchIn(reference)) {
        "EPUB resource reference must be relative"
    }
    val pathReference = reference.substringBefore('#').substringBefore('?')
    require(pathReference.isNotEmpty()) { "EPUB resource reference has no path" }
    val decoded = percentDecodeUtf8(pathReference)
    require(decoded.none(Char::isISOControl) && '\\' !in decoded && !decoded.startsWith('/')) {
        "EPUB resource reference decodes to an unsafe path"
    }
    val output = ArrayList<String>()
    val baseDirectory = basePath.substringBeforeLast('/', "")
    if (baseDirectory.isNotEmpty()) output += baseDirectory.split('/')
    decoded.split('/').forEach { segment ->
        when (segment) {
            "", "." -> Unit
            ".." -> {
                require(output.isNotEmpty()) { "EPUB resource reference escapes the archive root" }
                output.removeAt(output.lastIndex)
            }
            else -> output += segment
        }
    }
    return canonicalArchivePath(output.joinToString("/"))
}

internal fun archiveHref(path: String): String {
    val canonical = canonicalArchivePath(path)
    return buildString {
        var index = 0
        while (index < canonical.length) {
            val character = canonical[index]
            when {
                character == '/' || character in 'a'..'z' || character in 'A'..'Z' ||
                    character in '0'..'9' || character in "-._~" -> {
                    append(character)
                    index++
                }
                else -> {
                    val end = if (character.isHighSurrogate()) index + 2 else index + 1
                    canonical.substring(index, end).encodeToByteArray().forEach { byte ->
                        append('%')
                        append(HEX[(byte.toInt() ushr 4) and 0x0f])
                        append(HEX[byte.toInt() and 0x0f])
                    }
                    index = end
                }
            }
        }
    }
}

// A parse probe: a reference that does not resolve inside the archive answers null.
internal fun resolveOptionalArchivePath(basePath: String, reference: String): String? =
    runCatching { resolveArchivePath(basePath, reference) }.getOrNull()

private fun percentDecodeUtf8(value: String): String {
    val output = StringBuilder(value.length)
    var index = 0
    while (index < value.length) {
        if (value[index] != '%') {
            output.append(value[index++])
            continue
        }
        val runStart = index
        while (index < value.length && value[index] == '%') {
            require(index + 2 < value.length) { "EPUB resource reference has an incomplete percent escape" }
            index += 3
        }
        val bytes = ByteArray((index - runStart) / 3) { byteIndex ->
            val encodedAt = runStart + byteIndex * 3
            value.substring(encodedAt + 1, encodedAt + 3).toIntOrNull(16)?.toByte()
                ?: throw IllegalArgumentException("EPUB resource reference has an invalid percent escape")
        }
        val decoded = try {
            bytes.decodeToString(throwOnInvalidSequence = true)
        } catch (error: Throwable) {
            throw IllegalArgumentException("EPUB resource reference has malformed UTF-8 escapes", error)
        }
        output.append(decoded)
    }
    return output.toString()
}

private fun String.isWellFormedUtf16Path(): Boolean {
    var index = 0
    while (index < length) {
        when {
            this[index].isHighSurrogate() -> {
                if (index + 1 >= length || !this[index + 1].isLowSurrogate()) return false
                index += 2
            }
            this[index].isLowSurrogate() -> return false
            else -> index++
        }
    }
    return true
}

private val WINDOWS_DRIVE = Regex("^[A-Za-z]:")
private val URI_SCHEME = Regex("^[A-Za-z][A-Za-z0-9+.-]*:")
private const val MAX_EPUB_PATH_LENGTH: Int = 4096
private const val MAX_EPUB_REFERENCE_LENGTH: Int = 4096
private const val HEX: String = "0123456789ABCDEF"
