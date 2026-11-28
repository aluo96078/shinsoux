package dev.shinsou.kmp.reader

import dev.shinsou.kmp.content.acquisition.SemanticXmlHandler
import dev.shinsou.kmp.content.acquisition.SemanticXmlStream
import dev.shinsou.kmp.content.acquisition.XmlElement
import dev.shinsou.kmp.content.blob.ContentBlobStore
import dev.shinsou.kmp.content.blob.ContentBlobStoreException
import dev.shinsou.kmp.crypto.Sha256
import dev.shinsou.kmp.domain.content.BlobRef
import dev.shinsou.kmp.domain.content.EpubSpineNavigation
import dev.shinsou.kmp.domain.model.cfiWithTextOffset
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.yield
import dev.shinsou.kmp.domain.model.ReadingLocator
import dev.shinsou.kmp.domain.model.ReadingRange
import dev.shinsou.kmp.domain.model.TextDirection
import dev.shinsou.kmp.domain.model.TextQuote

/** One exact XHTML text-node run and its stable EPUB CFI identity. */
public data class EpubSemanticTextBlock(
    val blockId: String,
    val startUtf16: Int,
    val endUtf16: Int,
    /** Point CFI whose terminal text offset is zero for this exact DOM text node. */
    val cfiBase: String,
) {
    init {
        require(blockId.isNotBlank() && blockId.none(Char::isWhitespace) && blockId.none(Char::isISOControl)) {
            "EPUB semantic block id is invalid"
        }
        require(startUtf16 >= 0 && endUtf16 > startUtf16) {
            "EPUB semantic block range is invalid"
        }
        require(cfiBase.endsWith(":0)")) { "EPUB semantic block CFI must start at its text node" }
    }
}

/**
 * Rebuildable semantic view of one spine resource.
 *
 * [canonicalText] preserves every admitted XML text node verbatim and inserts one `\n` only
 * between nodes. Consequently UTF-16 offsets are stable, while each block's CFI offset remains
 * relative to the publisher DOM text node rather than to the derived concatenation.
 */
public data class EpubSemanticDocument(
    val representationId: String,
    val resourceId: String,
    val resourceHref: String,
    val documentIndex: Int,
    val canonicalText: String,
    val blocks: List<EpubSemanticTextBlock>,
) {
    init {
        require(representationId.isNotBlank() && representationId.none(Char::isWhitespace)) {
            "EPUB semantic representation id is invalid"
        }
        require(resourceId.isNotBlank() && resourceId.none(Char::isWhitespace)) {
            "EPUB semantic resource id is invalid"
        }
        require(resourceHref.isNotBlank() && resourceHref.none(Char::isWhitespace)) {
            "EPUB semantic resource href is invalid"
        }
        require(documentIndex >= 0) { "EPUB semantic document index is invalid" }
        require(canonicalText.length <= MAX_EPUB_SEMANTIC_TEXT_UTF16) {
            "EPUB semantic text exceeds the configured limit"
        }
        require(blocks.isNotEmpty()) { "EPUB semantic document contains no readable text" }
        require(blocks.size <= MAX_EPUB_SEMANTIC_BLOCKS) { "EPUB semantic document has too many text nodes" }
        require(blocks.zipWithNext().all { (left, right) -> left.endUtf16 <= right.startUtf16 }) {
            "EPUB semantic blocks must be ordered and non-overlapping"
        }
        require(blocks.last().endUtf16 <= canonicalText.length) {
            "EPUB semantic block exceeds canonical text"
        }
        require(blocks.map(EpubSemanticTextBlock::blockId).distinct().size == blocks.size) {
            "EPUB semantic block ids must be unique"
        }
    }

    public fun blockFor(locator: ReadingLocator.Epub): EpubSemanticTextBlock? {
        if (locator.resourceId != resourceId || locator.resourceHref != resourceHref) return null
        val offset = locator.resolveOffset(canonicalText) ?: return null
        return blockAtOffset(offset, locator.direction)
    }

    public fun blockAtOffset(
        offsetUtf16: Int,
        direction: TextDirection = TextDirection.FORWARD,
    ): EpubSemanticTextBlock {
        require(offsetUtf16 in 0..canonicalText.length) { "EPUB semantic offset is out of range" }
        if (direction == TextDirection.BACKWARD) {
            blocks.lastOrNull { offsetUtf16 in (it.startUtf16 + 1)..it.endUtf16 }?.let { return it }
        }
        return blocks.firstOrNull { offsetUtf16 in it.startUtf16 until it.endUtf16 }
            ?: blocks.firstOrNull { it.startUtf16 >= offsetUtf16 }
            ?: blocks.last()
    }

    public fun locatorForProgression(
        navigation: EpubSpineNavigation,
        progression: Double,
        direction: TextDirection = TextDirection.FORWARD,
    ): ReadingLocator.Epub {
        require(progression.isFinite()) { "EPUB document progression is invalid" }
        val normalized = progression.coerceIn(0.0, 1.0)
        val requested = if (canonicalText.isEmpty()) 0 else {
            (canonicalText.length.toDouble() * normalized).toInt().coerceIn(0, canonicalText.length)
        }
        return locatorForOffset(navigation, nearestUtf16Boundary(canonicalText, requested), direction)
    }

    public fun locatorForOffset(
        navigation: EpubSpineNavigation,
        offsetUtf16: Int,
        direction: TextDirection = TextDirection.FORWARD,
        quote: TextQuote? = null,
    ): ReadingLocator.Epub {
        require(navigation.representationId == representationId) {
            "EPUB semantic document belongs to another representation"
        }
        val document = navigation.representation.documents.getOrNull(documentIndex)
        require(document?.resourceId == resourceId && document.href == resourceHref) {
            "EPUB semantic document does not match its spine identity"
        }
        require(offsetUtf16 in 0..canonicalText.length && isUtf16Boundary(canonicalText, offsetUtf16)) {
            "EPUB semantic locator offset is invalid"
        }
        val block = blockAtOffset(offsetUtf16, direction)
        val blockOffset = (offsetUtf16 - block.startUtf16).coerceIn(0, block.endUtf16 - block.startUtf16)
        return navigation.locator(
            documentIndex = documentIndex,
            cfi = cfiWithTextOffset(block.cfiBase, blockOffset),
            progression = progression(offsetUtf16, canonicalText.length),
            direction = direction,
            offsetHint = offsetUtf16,
            blockIdHint = block.blockId,
            quote = quote,
        )
    }

    /** Deterministic quote fallback for viewport progress and point selections. */
    public fun locatorForProgressionWithQuote(
        navigation: EpubSpineNavigation,
        progression: Double,
        direction: TextDirection = TextDirection.FORWARD,
    ): ReadingLocator.Epub {
        val point = locatorForProgression(navigation, progression, direction)
        val offset = requireNotNull(point.offsetHint)
        return point.copy(quote = quoteAt(offset))
    }

    /**
     * Resolves a browser selection back into the extractor's exact href/CFI identity.
     * Repeated quotes are disambiguated by the viewport progression and retain an occurrence
     * fallback so re-anchoring remains deterministic after process restart.
     */
    public fun rangeForSelection(
        navigation: EpubSpineNavigation,
        exactSelection: String,
        viewportProgression: Double,
    ): ReadingRange? {
        val exact = exactSelection
            .replace('\u0000', ' ')
            .take(MAX_EPUB_QUOTE_EXACT_UTF16)
        if (exact.isBlank() || !isWellFormedSelection(exact)) return null
        val targetOffset = (canonicalText.length.toDouble() * viewportProgression.coerceIn(0.0, 1.0)).toInt()
        val windowStart = maxOf(0, targetOffset - MAX_SELECTION_SEARCH_WINDOW_UTF16)
        val windowEnd = minOf(canonicalText.length, targetOffset + MAX_SELECTION_SEARCH_WINDOW_UTF16)
        val window = canonicalText.substring(windowStart, windowEnd)
        val occurrences = mutableListOf<Int>()
        var cursor = 0
        while (cursor <= window.length - exact.length && occurrences.size <= MAX_SELECTION_OCCURRENCES) {
            val localMatch = window.indexOf(exact, cursor)
            if (localMatch < 0) break
            val match = windowStart + localMatch
            if (isUtf16Boundary(canonicalText, match) &&
                isUtf16Boundary(canonicalText, match + exact.length)
            ) {
                occurrences += match
            }
            cursor = localMatch + 1
        }
        if (occurrences.isEmpty()) return null
        val start = occurrences.minWithOrNull(compareBy<Int> { kotlin.math.abs(it - targetOffset) }.thenBy { it })
            ?: return null
        val end = start + exact.length
        val prefixStart = nearestUtf16Boundary(
            canonicalText,
            maxOf(0, start - MAX_EPUB_QUOTE_CONTEXT_UTF16),
        )
        val suffixEnd = nearestUtf16Boundary(
            canonicalText,
            minOf(canonicalText.length, end + MAX_EPUB_QUOTE_CONTEXT_UTF16),
        )
        val quote = TextQuote(
            exact = exact,
            prefix = canonicalText.substring(prefixStart, start),
            suffix = canonicalText.substring(end, suffixEnd),
            occurrence = 0,
        )
        return ReadingRange(
            start = locatorForOffset(navigation, start, quote = quote),
            end = locatorForOffset(navigation, end, direction = TextDirection.BACKWARD),
            quote = quote,
        )
    }

    public fun rangeForBlock(
        navigation: EpubSpineNavigation,
        block: EpubSemanticTextBlock,
    ): ReadingRange {
        require(block in blocks) { "EPUB semantic block belongs to another document" }
        val quoteEnd = nearestUtf16Boundary(
            canonicalText,
            minOf(block.endUtf16, block.startUtf16 + MAX_EPUB_QUOTE_EXACT_UTF16),
        )
        val suffixEnd = nearestUtf16Boundary(
            canonicalText,
            minOf(canonicalText.length, quoteEnd + MAX_EPUB_QUOTE_CONTEXT_UTF16),
        )
        val quote = TextQuote(
            exact = canonicalText.substring(block.startUtf16, quoteEnd),
            suffix = canonicalText.substring(quoteEnd, suffixEnd),
        )
        return ReadingRange(
            start = locatorForOffset(navigation, block.startUtf16, quote = quote),
            end = locatorForOffset(
                navigation,
                block.endUtf16,
                direction = TextDirection.BACKWARD,
            ),
            quote = quote,
        )
    }

    public fun rangeForOffsets(
        navigation: EpubSpineNavigation,
        startUtf16: Int,
        endUtf16: Int,
    ): ReadingRange {
        require(startUtf16 in 0 until endUtf16 && endUtf16 <= canonicalText.length) {
            "EPUB semantic range is invalid"
        }
        require(isUtf16Boundary(canonicalText, startUtf16) && isUtf16Boundary(canonicalText, endUtf16)) {
            "EPUB semantic range splits a UTF-16 code point"
        }
        val quoteEnd = nearestUtf16Boundary(
            canonicalText,
            minOf(endUtf16, startUtf16 + MAX_EPUB_QUOTE_EXACT_UTF16),
        )
        val prefixStart = nearestUtf16Boundary(
            canonicalText,
            maxOf(0, startUtf16 - MAX_EPUB_QUOTE_CONTEXT_UTF16),
        )
        val suffixEnd = nearestUtf16Boundary(
            canonicalText,
            minOf(canonicalText.length, quoteEnd + MAX_EPUB_QUOTE_CONTEXT_UTF16),
        )
        val exact = canonicalText.substring(startUtf16, quoteEnd)
        val quote = TextQuote(
            exact = exact,
            prefix = canonicalText.substring(prefixStart, startUtf16),
            suffix = canonicalText.substring(quoteEnd, suffixEnd),
            occurrence = 0,
        )
        return ReadingRange(
            start = locatorForOffset(navigation, startUtf16, quote = quote),
            end = locatorForOffset(navigation, endUtf16, direction = TextDirection.BACKWARD),
            quote = quote,
        )
    }

    private fun quoteAt(offsetUtf16: Int): TextQuote {
        val start = nearestUtf16Boundary(canonicalText, offsetUtf16.coerceIn(0, canonicalText.length - 1))
        val end = nearestUtf16Boundary(
            canonicalText,
            minOf(canonicalText.length, start + MAX_EPUB_POINT_QUOTE_EXACT_UTF16),
        ).let { if (it == start) nearestUtf16Boundary(canonicalText, minOf(canonicalText.length, start + 2)) else it }
        val prefixStart = nearestUtf16Boundary(
            canonicalText,
            maxOf(0, start - MAX_EPUB_QUOTE_CONTEXT_UTF16),
        )
        val suffixEnd = nearestUtf16Boundary(
            canonicalText,
            minOf(canonicalText.length, end + MAX_EPUB_QUOTE_CONTEXT_UTF16),
        )
        return TextQuote(
            exact = canonicalText.substring(start, end),
            prefix = canonicalText.substring(prefixStart, start),
            suffix = canonicalText.substring(end, suffixEnd),
            occurrence = 0,
        )
    }
}

/** Bounded, script-free XHTML semantic extractor used by search, TTS and annotation. */
public object EpubSemanticExtractor {
    public fun extract(
        navigation: EpubSpineNavigation,
        documentIndex: Int,
        xhtmlBytes: ByteArray,
    ): EpubSemanticDocument = extract(
        navigation = navigation,
        documentIndex = documentIndex,
        xhtmlBytes = xhtmlBytes,
        cancellationCheckpoint = {},
    )

    internal fun extract(
        navigation: EpubSpineNavigation,
        documentIndex: Int,
        xhtmlBytes: ByteArray,
        cancellationCheckpoint: () -> Unit,
    ): EpubSemanticDocument {
        cancellationCheckpoint()
        require(xhtmlBytes.size.toLong() <= MAX_EPUB_SEMANTIC_XHTML_BYTES) {
            "EPUB XHTML exceeds the semantic extraction limit"
        }
        val extraction = EpubSemanticStreamExtraction(navigation, documentIndex, xhtmlBytes.size, cancellationCheckpoint)
        var offset = 0
        while (offset < xhtmlBytes.size) {
            val count = minOf(SEMANTIC_SLICE_BYTES, xhtmlBytes.size - offset)
            extraction.feed(xhtmlBytes, offset, count)
            offset += count
        }
        return extraction.finish().also { cancellationCheckpoint() }
    }

    public suspend fun extractCancellable(
        navigation: EpubSpineNavigation,
        documentIndex: Int,
        xhtmlBytes: ByteArray,
    ): EpubSemanticDocument {
        val context = currentCoroutineContext()
        yield()
        return extract(navigation, documentIndex, xhtmlBytes) { context.ensureActive() }
    }
}

/**
 * The semantic text and CFI identities of one XHTML document, made as its bytes come ([feed], then [finish]) without a tree of the document
 * (docs/reports/0012, second round, item 1): the heap this takes is the text and the text nodes it finds (at most
 * [MAX_EPUB_SEMANTIC_TEXT_UTF16] characters and [MAX_EPUB_SEMANTIC_BLOCKS] nodes), whatever the size of the document, so that a document of the
 * size the extractor reads ([MAX_EPUB_SEMANTIC_XHTML_BYTES]) is read or refused by its limits, never by the heap. What it makes of a document is
 * what the extractor that built a tree of it made, which [ReferenceEpubSemanticExtractor] (the test oracle) shows for every document it is given.
 *
 * A text node is the characters between element boundaries, as the tree of the bounded parser had it (comments and processing instructions
 * between two pieces of character data do not part them); its CFI step is `2n + 1` for the `n` elements before it in its parent.
 */
internal class EpubSemanticStreamExtraction(
    private val navigation: EpubSpineNavigation,
    private val documentIndex: Int,
    sizeHint: Int,
    cancellationCheckpoint: () -> Unit,
) : SemanticXmlHandler {
    private class Frame(val path: String, val group: String, val skip: Boolean) {
        /** How many elements this one has had so far: the number of the element a text node after them is in the CFI of. */
        var children = 0
        val text = StringBuilder()
        var hasNonBlank = false

        /** The text was blank and longer than the semantic text may be: it is not kept, and it is refused if anything that is not blank follows it. */
        var overlongBlank = false
    }

    private val spine = navigation.representation.documents.getOrNull(documentIndex)
        ?: throw IllegalArgumentException("EPUB semantic document index is out of range")
    private val packageStep = (documentIndex + 1) * 2
    private val canonical = StringBuilder(minOf(MAX_EPUB_SEMANTIC_TEXT_UTF16, maxOf(sizeHint, MIN_CANONICAL_CAPACITY)))
    private val blocks = ArrayList<EpubSemanticTextBlock>()
    private val frames = ArrayList<Frame>()
    private var rootChildren = 0
    private var inBody = false
    private var lastGroup: String? = null
    private val stream = SemanticXmlStream(this, cancellationCheckpoint, MAX_EPUB_SEMANTIC_XHTML_BYTES)

    fun feed(bytes: ByteArray, offset: Int, count: Int) = stream.feed(bytes, offset, count)

    fun finish(): EpubSemanticDocument {
        stream.finish()
        require(blocks.isNotEmpty()) { "EPUB content document contains no readable body text" }
        return EpubSemanticDocument(
            representationId = navigation.representationId,
            resourceId = spine.resourceId,
            resourceHref = spine.href,
            documentIndex = documentIndex,
            canonicalText = canonical.toString(),
            blocks = blocks,
        )
    }

    override fun startElement(element: XmlElement, depth: Int) {
        when {
            depth == 0 -> require(element.localName.equals("html", ignoreCase = true)) {
                "EPUB content document has the wrong root element"
            }
            depth == 1 -> {
                rootChildren++
                if (element.localName.equals("body", ignoreCase = true)) {
                    val path = "/${rootChildren * 2}"
                    frames += Frame(path = path, group = path, skip = false)
                    inBody = true
                }
            }
            inBody -> {
                val parent = frames.last()
                // The text before this element is a node of its own, which comes before what is in the element.
                flush(parent)
                parent.children++
                val name = element.localName.lowercase()
                val path = "${parent.path}/${parent.children * 2}"
                frames += Frame(
                    path = path,
                    group = if (name in SEMANTIC_BLOCK_ELEMENTS) path else parent.group,
                    skip = parent.skip || name in NON_SEMANTIC_ELEMENTS,
                )
            }
        }
    }

    override fun text(text: String) {
        val frame = frames.lastOrNull()?.takeUnless { it.skip } ?: return
        val blank = text.all { it.isWhitespace() }
        if (frame.overlongBlank) {
            require(blank) { "EPUB semantic text exceeds the configured limit" }
            return
        }
        frame.text.append(text)
        if (!blank) frame.hasNonBlank = true
        if (frame.hasNonBlank) {
            // It is a text node of the document, so it has to fit what is left of the text the document may have.
            require(canonical.length.toLong() + frame.text.length <= MAX_EPUB_SEMANTIC_TEXT_UTF16) {
                "EPUB semantic text exceeds the configured limit"
            }
        } else if (frame.text.length > MAX_EPUB_SEMANTIC_TEXT_UTF16) {
            frame.text.setLength(0)
            frame.text.trimToSize()
            frame.overlongBlank = true
        }
    }

    override fun endElement(element: XmlElement, depth: Int) {
        if (depth == 0 || !inBody) return
        flush(frames.last())
        frames.removeAt(frames.lastIndex)
        if (depth == 1) inBody = false
    }

    /** Makes a text node of what [frame] has read since its last element, if it is not blank. */
    private fun flush(frame: Frame) {
        if (frame.hasNonBlank) {
            require(blocks.size < MAX_EPUB_SEMANTIC_BLOCKS) { "EPUB content document has too many text nodes" }
            val cfiBase = "epubcfi(/6/$packageStep!${frame.path}/${frame.children * 2 + 1}:0)"
            if (blocks.isNotEmpty() && lastGroup != frame.group) canonical.append('\n')
            val start = canonical.length
            canonical.append(frame.text)
            require(canonical.length <= MAX_EPUB_SEMANTIC_TEXT_UTF16) { "EPUB semantic text exceeds the configured limit" }
            blocks += EpubSemanticTextBlock(
                blockId = Sha256.hex("epub-semantic:${navigation.representationId}:${spine.resourceId}:$cfiBase".encodeToByteArray()),
                startUtf16 = start,
                endUtf16 = canonical.length,
                cfiBase = cfiBase,
            )
            lastGroup = frame.group
        }
        frame.text.setLength(0)
        if (frame.text.capacity() > FRAME_TEXT_KEPT_CAPACITY) frame.text.trimToSize()
        frame.hasNonBlank = false
    }
}

/** The semantic text/CFI map of one EPUB spine document, built from its verified XHTML body. */
public interface EpubSemanticDocuments {
    public fun create(
        navigation: EpubSpineNavigation,
        documentIndex: Int,
        resourceReadGate: EpubResourceReadGate = EpubResourceReadGate.Direct,
    ): EpubSemanticDocument

    /** Chunked/cancellable body hydration for reader-on-demand and low-priority indexing. */
    public suspend fun createCancellable(
        navigation: EpubSpineNavigation,
        documentIndex: Int,
        resourceReadGate: EpubResourceReadGate = EpubResourceReadGate.Direct,
    ): EpubSemanticDocument
}

/**
 * Reads one immutable XHTML body, in slices, and makes its semantic document as the slices come; the declared digest and size are verified
 * once the whole body has been read, before the document is given out (a body that fails is never given, whatever it parsed as).
 */
public class EpubSemanticDocumentFactory(
    private val blobStore: ContentBlobStore,
) : EpubSemanticDocuments {
    override fun create(
        navigation: EpubSpineNavigation,
        documentIndex: Int,
        resourceReadGate: EpubResourceReadGate,
    ): EpubSemanticDocument {
        val reference = bodyOf(navigation, documentIndex)
        var document: EpubSemanticDocument? = null
        requireNotNull(
            resourceReadGate.read {
                val lease = blobStore.openRead(reference)
                if (lease == null) {
                    null
                } else {
                    try {
                        val read = VerifiedSemanticRead(reference, navigation, documentIndex) {}
                        while (true) {
                            val chunk = lease.readChunk() ?: break
                            read.feed(chunk)
                        }
                        document = read.finish()
                        byteArrayOf(1)
                    } finally {
                        lease.close()
                    }
                }
            },
        ) { "EPUB semantic resource read was denied or unavailable" }
        return checkNotNull(document)
    }

    override suspend fun createCancellable(
        navigation: EpubSpineNavigation,
        documentIndex: Int,
        resourceReadGate: EpubResourceReadGate,
    ): EpubSemanticDocument {
        val reference = bodyOf(navigation, documentIndex)
        val authorizationProbe = requireNotNull(resourceReadGate.read { byteArrayOf(1) }) {
            "EPUB semantic resource read was denied or unavailable"
        }
        authorizationProbe.fill(0)
        if (reference.byteSize > blobStore.maximumBlobSizeBytes) {
            throw ContentBlobStoreException.SizeLimitExceeded(reference.byteSize, blobStore.maximumBlobSizeBytes)
        }
        val context = currentCoroutineContext()
        context.ensureActive()
        val lease = blobStore.openRead(reference) ?: throw ContentBlobStoreException.CorruptBlob(reference.blobId)
        try {
            val read = VerifiedSemanticRead(reference, navigation, documentIndex) { context.ensureActive() }
            while (true) {
                context.ensureActive()
                val chunk = lease.readChunk() ?: break
                read.feed(chunk)
                yield()
            }
            context.ensureActive()
            return read.finish()
        } finally {
            lease.close()
        }
    }

    /** The body of the XHTML resource of the document [documentIndex], which must be one the extraction reads. */
    private fun bodyOf(navigation: EpubSpineNavigation, documentIndex: Int): BlobRef {
        val document = navigation.representation.documents.getOrNull(documentIndex)
            ?: throw IllegalArgumentException("EPUB semantic document index is out of range")
        val resource = navigation.representation.packageGraph.resources.singleOrNull { candidate ->
            candidate.id == document.resourceId && candidate.href == document.href
        } ?: throw IllegalArgumentException("EPUB semantic spine resource is unavailable")
        require(
            resource.mediaType.equals("application/xhtml+xml", ignoreCase = true) ||
                resource.mediaType.equals("text/html", ignoreCase = true),
        ) { "EPUB semantic resource is not an HTML document" }
        val reference = resource.resource.blob
        reference.validate()
        require(reference.byteSize <= MAX_EPUB_SEMANTIC_XHTML_BYTES) {
            "EPUB XHTML exceeds the semantic extraction limit"
        }
        return reference
    }
}

/**
 * The slices of one body made into its semantic document, and counted and digested as they go. A document that is not valid is not given up at
 * once: the rest of the body is still read, because a body that is not what it was published as is refused for that, whatever it parsed as.
 */
private class VerifiedSemanticRead(
    private val reference: BlobRef,
    navigation: EpubSpineNavigation,
    documentIndex: Int,
    cancellationCheckpoint: () -> Unit,
) {
    private val digest = Sha256.Incremental()
    private val extraction = EpubSemanticStreamExtraction(
        navigation,
        documentIndex,
        reference.byteSize.coerceAtMost(MAX_EPUB_SEMANTIC_XHTML_BYTES).toInt(),
        cancellationCheckpoint,
    )
    private var count = 0L
    private var invalid: IllegalArgumentException? = null

    /** Takes [chunk], which is cleared when it has been read. */
    fun feed(chunk: ByteArray) {
        try {
            require(chunk.isNotEmpty()) { "Blob reader returned an empty chunk before EOF" }
            count += chunk.size
            if (count > reference.byteSize) throw ContentBlobStoreException.SizeMismatch(reference.byteSize, count)
            digest.update(chunk)
            if (invalid == null) {
                try {
                    extraction.feed(chunk, 0, chunk.size)
                } catch (refused: IllegalArgumentException) {
                    invalid = refused
                }
            }
        } finally {
            chunk.fill(0)
        }
    }

    fun finish(): EpubSemanticDocument {
        if (count != reference.byteSize) throw ContentBlobStoreException.SizeMismatch(reference.byteSize, count)
        val hash = digest.finish().joinToString("") { byte -> byte.toUByte().toString(HEX_RADIX).padStart(2, '0') }
        require(hash == reference.plaintextDigest) { "EPUB semantic resource failed integrity verification" }
        invalid?.let { throw it }
        return extraction.finish()
    }

    private companion object {
        const val HEX_RADIX = 16
    }
}

/** Re-anchors a derived hit/utterance within the same exact DOM text node. */
public fun ReadingLocator.Epub.withRelativeTextOffset(
    deltaUtf16: Int,
    progression: Double?,
    quote: TextQuote? = null,
): ReadingLocator.Epub {
    require(deltaUtf16 >= 0) { "EPUB relative text offset must be non-negative" }
    val currentCfiOffset = cfiTextOffset(cfi)
    val currentDocumentOffset = requireNotNull(offsetHint) {
        "EPUB locator needs a canonical UTF-16 offset hint"
    }
    return copy(
        cfi = cfiWithTextOffset(cfi, currentCfiOffset + deltaUtf16),
        progression = progression,
        offsetHint = currentDocumentOffset + deltaUtf16,
        quote = quote,
    )
}

private fun cfiTextOffset(cfi: String): Int {
    val colon = cfi.lastIndexOf(':')
    require(colon >= 0 && cfi.endsWith(')')) { "EPUB CFI has no terminal text offset" }
    return cfi.substring(colon + 1, cfi.length - 1).toIntOrNull()
        ?: throw IllegalArgumentException("EPUB CFI terminal text offset is invalid")
}

private fun progression(offsetUtf16: Int, lengthUtf16: Int): Double =
    if (lengthUtf16 == 0) 0.0 else offsetUtf16.toDouble() / lengthUtf16.toDouble()

private fun nearestUtf16Boundary(text: String, requested: Int): Int {
    var offset = requested.coerceIn(0, text.length)
    if (!isUtf16Boundary(text, offset)) offset--
    return offset
}

private fun isUtf16Boundary(text: String, offset: Int): Boolean =
    offset == 0 || offset == text.length ||
        !(text[offset - 1].isHighSurrogate() && text[offset].isLowSurrogate())

private fun isWellFormedSelection(value: String): Boolean {
    var index = 0
    while (index < value.length) {
        val character = value[index]
        if (character.isISOControl() && character !in "\n\r\t") return false
        when {
            character.isHighSurrogate() -> {
                if (index + 1 >= value.length || !value[index + 1].isLowSurrogate()) return false
                index += 2
            }
            character.isLowSurrogate() -> return false
            else -> index++
        }
    }
    return true
}

private val NON_SEMANTIC_ELEMENTS: Set<String> = setOf(
    "head",
    "script",
    "style",
    "template",
    "noscript",
    "iframe",
    "object",
)
private val SEMANTIC_BLOCK_ELEMENTS: Set<String> = setOf(
    "address", "article", "aside", "blockquote", "dd", "div", "dl", "dt", "figcaption",
    "figure", "footer", "h1", "h2", "h3", "h4", "h5", "h6", "header", "li", "main",
    "nav", "ol", "p", "pre", "section", "table", "tbody", "td", "tfoot", "th", "thead",
    "tr", "ul",
)

private const val MAX_EPUB_SEMANTIC_XHTML_BYTES: Long = 16L * 1024 * 1024
private const val MAX_EPUB_SEMANTIC_TEXT_UTF16: Int = 5_000_000
private const val MAX_EPUB_SEMANTIC_BLOCKS: Int = 100_000
private const val MAX_EPUB_QUOTE_EXACT_UTF16: Int = 256
private const val MAX_EPUB_POINT_QUOTE_EXACT_UTF16: Int = 48
private const val MAX_EPUB_QUOTE_CONTEXT_UTF16: Int = 64
private const val MAX_SELECTION_OCCURRENCES: Int = 10_000
private const val MAX_SELECTION_SEARCH_WINDOW_UTF16: Int = 128 * 1024
/** The bytes of the document the extraction is given at a time when it has them all. */
private const val SEMANTIC_SLICE_BYTES: Int = 64 * 1024
private const val MIN_CANONICAL_CAPACITY: Int = 256
private const val FRAME_TEXT_KEPT_CAPACITY: Int = 8 * 1024
