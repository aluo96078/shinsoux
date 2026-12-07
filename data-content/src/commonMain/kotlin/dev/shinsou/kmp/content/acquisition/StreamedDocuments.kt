package dev.shinsou.kmp.content.acquisition

import dev.shinsou.kmp.content.blob.ImportScratchSession
import okio.Path

/*
 * One spine document of a book too large to hold, read without the document in memory (docs/architecture/0012, problem 5): the bytes of the
 * entry are decoded a slice at a time ([StreamedDocumentDecoder], the readings [StrictTextDecoder] makes of a whole array, made in pieces) and
 * the characters are written to a scratch file, which [HtmlTokenizer] reads through the window of a [PagedText]. A document small enough
 * to hold is read as it always was, into a string. What the readers do with the document does not depend on which it is.
 */

/** The decoded text of one document, and what to release when it has been read. */
internal class OpenedDocument(val text: CharSequence, private val onClose: () -> Unit = {}) : AutoCloseable {
    override fun close() = onClose()
}

/** How a book too large to hold is read; tests make the limits small to cut documents where they would otherwise not be cut. */
internal class LargeReadTuning(
    /** A document of at most this many bytes is decoded into a string in memory; a larger one goes through a scratch file. */
    val inMemoryDocumentBytes: Long = DEFAULT_IN_MEMORY_DOCUMENT_BYTES,
    /** The length of the pieces a long text is given to the readers in. */
    val textPieceChars: Int = HtmlTokenizer.TEXT_PIECE_CHARS,
    /** The most one spine document may be (a larger one makes the book one of its own layout, [EpubLayoutRequirement.TOO_LARGE]). */
    val maximumDocumentBytes: Long = LARGE_RICH_DOCUMENT_BYTES,
    /** The most characters one line of text may have ([HtmlTextEmitter.MAX_LINE_CHARS]); a test makes it small. */
    val maxLineChars: Int = HtmlTextEmitter.MAX_LINE_CHARS,
) {
    fun withMaximumDocumentBytes(bytes: Long): LargeReadTuning = LargeReadTuning(inMemoryDocumentBytes, textPieceChars, bytes, maxLineChars)

    companion object {
        const val DEFAULT_IN_MEMORY_DOCUMENT_BYTES: Long = 1024L * 1024
        val DEFAULT = LargeReadTuning()
    }
}

/** A document that cannot be read as text: not valid in its encoding, or not text. */
private class DocumentUndecodable(cause: Throwable) : RuntimeException(cause.message, cause)

/**
 * Decodes a document the bytes of which come in slices, as [StrictTextDecoder.decode] does the array of them: the byte-order mark picks the
 * encoding (UTF-8 without one), the text must be valid in it, and a CR or CRLF is a LF; the characters are given to [consumer] in pieces.
 * An encoding named inside the document is not looked at, as it is not when the document is read whole. Throws [IllegalArgumentException] when
 * the document is not valid.
 */
internal class StreamedDocumentDecoder(
    private val checkpoint: () -> Unit,
    consumer: NormalizedCharConsumer,
) {
    private val pipeline = ReadingCharPipeline(consumer)
    private val head = ByteArray(BYTE_ORDER_MARK_PROBE_BYTES)
    private var headCount = 0
    private var decoder: TextChunkDecoder? = null
    private val decoded = StringBuilder()

    fun feed(bytes: ByteArray, offset: Int, count: Int) {
        var at = offset
        var left = count
        while (decoder == null && left > 0) {
            head[headCount++] = bytes[at++]
            left--
            if (headCount == BYTE_ORDER_MARK_PROBE_BYTES) start(head, headCount)
        }
        if (left > 0) decode(bytes, at, left, last = false)
    }

    /** The document has no more bytes. */
    fun finish() {
        if (decoder == null) start(head, headCount)
        decode(ByteArray(0), 0, 0, last = true)
        pipeline.finish()
        require(pipeline.valid) { pipeline.failure ?: "Text is invalid" }
    }

    /** Picks the reading from the first [count] bytes, which are then decoded (but for the byte-order mark). */
    private fun start(first: ByteArray, count: Int) {
        val prefix = first.copyOf(count)
        require(!prefix.hasPrefix(UTF_32_LE_BOM) && !prefix.hasPrefix(UTF_32_BE_BOM)) { "UTF-32 text is not supported" }
        val bomSize = when {
            prefix.hasPrefix(UTF_8_BOM) -> UTF_8_BOM.size
            prefix.hasPrefix(UTF_16_LE_BOM) || prefix.hasPrefix(UTF_16_BE_BOM) -> UTF_16_LE_BOM.size
            else -> 0
        }
        decoder = when {
            prefix.hasPrefix(UTF_16_LE_BOM) -> Utf16ChunkDecoder(littleEndian = true, cancellationCheckpoint = checkpoint)
            prefix.hasPrefix(UTF_16_BE_BOM) -> Utf16ChunkDecoder(littleEndian = false, cancellationCheckpoint = checkpoint)
            else -> Utf8ChunkDecoder(checkpoint)
        }
        if (count > bomSize) decode(prefix, bomSize, count - bomSize, last = false)
    }

    private fun decode(bytes: ByteArray, offset: Int, length: Int, last: Boolean) {
        decoded.setLength(0)
        val reading = checkNotNull(decoder)
        require(reading.feed(bytes, offset, length, last, decoded)) { reading.failure ?: "Text is invalid" }
        pipeline.accept(decoded)
        decoded.setLength(0)
        require(pipeline.valid) { pipeline.failure ?: "Text is invalid" }
    }

    private companion object {
        const val BYTE_ORDER_MARK_PROBE_BYTES = 4
    }
}

/**
 * Opens the markup documents of [book] for reading as text. A document of at most [LargeReadTuning.inMemoryDocumentBytes], or any
 * when there is no [scratch] or the book cannot hand over a document in slices, is decoded into a string; a larger one into a scratch
 * file (the same file for each document: one is open at a time).
 */
internal class DocumentOpener(
    private val book: EpubTextBook,
    private val scratch: ImportScratchSession?,
    private val checkpoint: () -> Unit,
    private val tuning: LargeReadTuning = LargeReadTuning.DEFAULT,
) {
    private val resourceByHref = book.resources.associateBy(EpubTextResource::href)
    private var file: Path? = null

    /** The text of the document at [href]; null when it is not markup, cannot be read, or is not valid text. */
    fun open(href: String): OpenedDocument? {
        val resource = resourceByHref[href]
        return if (resource == null || !isMarkupMediaType(resource.mediaType)) null else read(href)
    }

    private fun read(href: String): OpenedDocument? {
        val stream = streamOf(href)
        return if (stream != null) openStreamed(href, stream) else book.read(href)?.let(::decodeInMemory)?.let { OpenedDocument(it) }
    }

    /** How to read the document in slices, when it is to be: it is larger than a string of it may be and there is a file to put it in. */
    private fun streamOf(href: String): ExpansionStream? {
        val size = book.byteSizeOf?.invoke(href)
        return book.readStream.takeIf { scratch != null && size != null && size > tuning.inMemoryDocumentBytes }
    }

    private fun decodeInMemory(bytes: ByteArray): String? = try {
        StrictTextDecoder.decode(bytes, cancellationCheckpoint = checkpoint).text
    } catch (expected: IllegalArgumentException) {
        // Not valid text: the document cannot be read.
        null
    }

    private fun openStreamed(href: String, stream: ExpansionStream): OpenedDocument? {
        val session = checkNotNull(scratch)
        val writer = ScratchTextWriter(session, file ?: session.newFile().also { file = it })
        var opened: OpenedDocument? = null
        try {
            if (decodeInto(writer, href, stream)) {
                val text = writer.finish()
                opened = OpenedDocument(text) { text.close() }
            }
        } finally {
            if (opened == null) writer.abort()
        }
        return opened
    }

    /** Decodes the document into [writer] as it comes; false when it is not there or not valid text. */
    private fun decodeInto(writer: ScratchTextWriter, href: String, stream: ExpansionStream): Boolean {
        val decoder = StreamedDocumentDecoder(checkpoint) { chars, count -> writer.append(chars, count) }
        return try {
            val found = stream.expand(href) { buffer, offset, count ->
                try {
                    decoder.feed(buffer, offset, count)
                } catch (invalid: IllegalArgumentException) {
                    throw DocumentUndecodable(invalid)
                }
            }
            found && decoder.finishes()
        } catch (expected: DocumentUndecodable) {
            // Not valid text: the document cannot be read.
            false
        }
    }
}

/** Whether the document ended as valid text. */
private fun StreamedDocumentDecoder.finishes(): Boolean = try {
    finish()
    true
} catch (expected: IllegalArgumentException) {
    false
}

internal fun isMarkupMediaType(mediaType: String): Boolean = mediaType.lowercase().let {
    it == "application/xhtml+xml" || it == "text/html" || it == "application/xml" || it == "text/xml"
}
