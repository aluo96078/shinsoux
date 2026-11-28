package dev.shinsou.kmp.content.acquisition

import dev.shinsou.kmp.content.blob.ImportScratchSession
import dev.shinsou.kmp.crypto.Sha256
import dev.shinsou.kmp.domain.content.RichBlockKind
import dev.shinsou.kmp.domain.content.RichObjectKind
import dev.shinsou.kmp.domain.content.RichPlacement
import dev.shinsou.kmp.domain.content.RichWritingMode

/*
 * Reading an EPUB too large to hold as rich text (docs/architecture/0011 section 3.6, stage S7): the same extraction as
 * [extractRichBook], a spine document at a time, in two passes.
 *
 * Pass 1 reads every document through the same [RichDocumentSink] and keeps only what is told of each (its statistics, how it is
 * written, a digest of its text without what the rich reading added, whether a document shows the cover) and nothing of its text and
 * layout. It settles what a book is before anything is written: a book that has to keep its own layout (pictures, media, nothing to
 * read) costs no scratch file, and the text of a book of plain text is compared with the plain-text reading by digest.
 *
 * Pass 2, for a book that is read as text, reads every document again, writes its text to a scratch file and its layout to another
 * (with the place of the layout of each document), and keeps what the book needs in memory: the range of each document, the anchors
 * and links (bounded), the places of the headings, the pictures. A document is read whole, one at a time ([documentBytes] at most).
 */

/** The most one spine document of a book too large to hold may be, to be read as rich text: 32 MiB. */
public const val LARGE_RICH_DOCUMENT_BYTES: Long = 32L * 1024 * 1024

internal sealed interface LargeReadingAnalysis {
    class Readable(
        val readingClass: EpubReadingClass,
        val book: LargeRichBook,
        val approximations: List<EpubApproximation>,
    ) : LargeReadingAnalysis

    class LayoutRequired(val reason: EpubLayoutRequirement) : LargeReadingAnalysis
}

/**
 * [analyzeEpubForReading] for a book too large to hold: the judgement is the same, the book is read in two passes and kept on disk
 * ([LargeRichBook]; [scratch] holds its files, and [onClose] runs when the book is closed). Throws what [checkpoint] throws.
 */
internal fun analyzeLargeEpubForReading(
    book: EpubReadingBook,
    scratch: ImportScratchSession,
    checkpoint: () -> Unit,
    onClose: () -> Unit = {},
    tuning: LargeReadTuning = LargeReadTuning.DEFAULT,
): LargeReadingAnalysis = LargeRichExtractor(book, scratch, RichExtractionLimits.large(tuning.maxLineChars), checkpoint, onClose, tuning).analyze()

/**
 * [analyzeEpubForReading] for a book too large to hold, whatever it is read from (docs/architecture/0011 stage S7): [book] is read in
 * two passes, one spine document at a time, and what it reads as is kept in files of [scratch] ([EpubReadingAnalysis.ReadableLarge];
 * [onClose] runs when that book is closed). [book] should read a resource only up to what a document may be ([EpubTextBook.withLargeReads]).
 * A book with a document larger than [documentBytes] is read in its own layout ([EpubLayoutRequirement.TOO_LARGE]). The caller closes a
 * book it gets.
 */
public fun analyzeEpubForReadingInParts(
    book: EpubReadingBook,
    scratch: ImportScratchSession,
    cancellationCheckpoint: () -> Unit = {},
    documentBytes: Long = LARGE_RICH_DOCUMENT_BYTES,
    onClose: () -> Unit = {},
): EpubReadingAnalysis =
    analyzeEpubForReadingInParts(book, scratch, cancellationCheckpoint, onClose, LargeReadTuning.DEFAULT.withMaximumDocumentBytes(documentBytes))

/** [analyzeEpubForReadingInParts] read as [tuning] says (its [LargeReadTuning.maximumDocumentBytes] is the most a document may be). */
internal fun analyzeEpubForReadingInParts(
    book: EpubReadingBook,
    scratch: ImportScratchSession,
    cancellationCheckpoint: () -> Unit,
    onClose: () -> Unit,
    tuning: LargeReadTuning,
): EpubReadingAnalysis = when (val analysis = analyzeLargeEpubForReading(book, scratch, cancellationCheckpoint, onClose, tuning)) {
    is LargeReadingAnalysis.LayoutRequired -> EpubReadingAnalysis.LayoutRequired(analysis.reason)
    is LargeReadingAnalysis.Readable -> EpubReadingAnalysis.ReadableLarge(analysis.readingClass, analysis.book, analysis.approximations)
}

/** A running SHA-256 of UTF-8 text given in pieces (a surrogate pair is not cut by a piece). */
internal class Utf8Hasher {
    private val digest = Sha256.Incremental()
    var chars: Long = 0
        private set

    fun update(text: String, from: Int = 0, to: Int = text.length) {
        var cursor = from
        while (cursor < to) {
            var chunkEnd = minOf(cursor + HASH_CHUNK_CHARS, to)
            if (chunkEnd < to && text[chunkEnd - 1].isHighSurrogate() && text[chunkEnd].isLowSurrogate()) chunkEnd--
            val bytes = text.substring(cursor, chunkEnd).encodeToByteArray()
            digest.update(bytes, 0, bytes.size)
            cursor = chunkEnd
        }
        chars += to - from
    }

    fun finish(): String = digest.finish().joinToString("") { it.toUByte().toString(16).padStart(2, '0') }

    private companion object {
        const val HASH_CHUNK_CHARS = 16_384
    }
}

private class LargeRichExtractor(
    private val book: EpubReadingBook,
    private val scratch: ImportScratchSession,
    private val limits: RichExtractionLimits,
    private val checkpoint: () -> Unit,
    private val onClose: () -> Unit,
    private val tuning: LargeReadTuning,
) {
    private val documentBytes: Long get() = tuning.maximumDocumentBytes

    private val opener = DocumentOpener(book.text, scratch, checkpoint, tuning)

    /** Where the text of the book goes as it is written, in pieces: what the pass in hand does with it. */
    private var textTo: (String) -> Unit = {}

    /** What reading one document gave, before it is kept or dropped (its text went to [textTo] as it was written). */
    private class Read(
        val start: Int,
        val range: RichDocumentRange,
        val imageObjects: Int,
        val mediaObjects: Int,
        val sink: RichDocumentSink,
    )

    /** What pass 1 learned of the book. */
    private class Scan(
        val ranges: List<RichDocumentRange>,
        val stats: RichStats,
        val coverNamed: Boolean,
        val projectedChars: Long,
        val projectedSha256: String,
        val blank: Boolean,
    )

    /** The sums of what the documents held that [RichStats] totals. */
    private class Tally {
        val documents = ArrayList<DocumentStats>()
        var tables = 0
        var linearTables = 0
        var vectorObjects = 0
        var mediaObjects = 0
        var mathElements = 0
        var droppedInlinePictures = 0
        var verticalLeftToRightDocuments = 0
        var horizontalBlocksInVertical = 0
        var verticalBlocksInHorizontal = 0

        fun add(read: Read, blocks: List<BlockDraft>) {
            val sink = read.sink
            documents += DocumentStats(sink.textChars, read.imageObjects, sink.mediaObjects)
            tables += sink.tableCount
            linearTables += sink.linearTableCount
            vectorObjects += sink.vectorObjects
            mediaObjects += sink.mediaObjects
            mathElements += sink.mathCount
            droppedInlinePictures += sink.droppedInlineImages
            if (sink.leftToRight) verticalLeftToRightDocuments++
            blocks.forEach { block ->
                if (block.horizontalInVertical) horizontalBlocksInVertical++
                if (read.range.writingMode == RichWritingMode.HORIZONTAL && block.writingStyle?.isVertical() == true) verticalBlocksInHorizontal++
            }
        }

        fun stats(): RichStats = RichStats(
            documents = documents,
            tables = tables,
            linearTables = linearTables,
            vectorObjects = vectorObjects,
            mediaObjects = mediaObjects,
            mathElements = mathElements,
            droppedInlinePictures = droppedInlinePictures,
            verticalLeftToRightDocuments = verticalLeftToRightDocuments,
            horizontalBlocksInVertical = horizontalBlocksInVertical,
            verticalBlocksInHorizontal = verticalBlocksInHorizontal,
        )
    }

    /** A document that is not markup, or cannot be read (the reason is why), or is too large to be read. */
    private class DocumentFailure(val reason: EpubLayoutRequirement) : RuntimeException(reason.name)

    @Suppress("ReturnCount") // The first thing that settles what the book is ends the judgement.
    fun analyze(): LargeReadingAnalysis {
        val spineSize = book.text.spineHrefs.size
        val fixed = book.text.fixedLayout || book.fixedLayoutSpine.count { it } * 2 > spineSize
        val scripted = scriptedDocumentCount() * 2 > spineSize
        val early = when {
            fixed -> EpubLayoutRequirement.FIXED_LAYOUT
            scripted -> EpubLayoutRequirement.SCRIPTED
            else -> null
        }
        if (early != null) return LargeReadingAnalysis.LayoutRequired(early)
        val scan = try {
            scan()
        } catch (failure: DocumentFailure) {
            return LargeReadingAnalysis.LayoutRequired(failure.reason)
        } catch (_: RichExtractionTooLarge) {
            return LargeReadingAnalysis.LayoutRequired(EpubLayoutRequirement.TOO_LARGE)
        }
        val required = layoutRequirementOf(scan)
        return if (required != null) LargeReadingAnalysis.LayoutRequired(required) else readable(scan)
    }

    private fun scriptedDocumentCount(): Int {
        val byHref = book.text.resources.associateBy(EpubTextResource::href)
        return book.text.spineHrefs.count { "scripted" in byHref[it]?.properties.orEmpty() }
    }

    /** Why the book has to keep its layout, from what pass 1 learned of it; null for a book that is read as text. */
    private fun layoutRequirementOf(scan: Scan): EpubLayoutRequirement? {
        val stats = scan.stats
        return when {
            stats.isImageDominant() -> EpubLayoutRequirement.IMAGE_DOMINANT
            stats.documents.count { it.mediaObjects > 0 } * 2 > stats.documents.size -> EpubLayoutRequirement.MEDIA_DOMINANT
            scan.blank -> EpubLayoutRequirement.EMPTY
            else -> null
        }
    }

    @Suppress("ReturnCount") // The first thing that settles what the book is ends the judgement.
    private fun readable(scan: Scan): LargeReadingAnalysis {
        // A book of plain text reads as exactly the plain-text reading: both are hashed as they are written and compared.
        val plainHash = Utf8Hasher()
        val plain = analyzeEpubAsPlainTextStreamed(book.plainTextView(), checkpoint, scratch, tuning) { plainHash.update(it) }
        val isPlain = plain is EpubTextAnalysis.PlainText
        if (isPlain && (plainHash.chars != scan.projectedChars || plainHash.finish() != scan.projectedSha256)) {
            // The two readings disagree, which they must not: keep the book in its own layout rather than trust either.
            return LargeReadingAnalysis.LayoutRequired(EpubLayoutRequirement.EXTRACTION_FAILED)
        }
        val rich = try {
            emit(scan)
        } catch (failure: DocumentFailure) {
            return LargeReadingAnalysis.LayoutRequired(failure.reason)
        } catch (_: RichExtractionTooLarge) {
            return LargeReadingAnalysis.LayoutRequired(EpubLayoutRequirement.TOO_LARGE)
        }
        return if (isPlain) {
            LargeReadingAnalysis.Readable(EpubReadingClass.TEXT, rich, emptyList())
        } else {
            LargeReadingAnalysis.Readable(EpubReadingClass.RICH, rich, scan.stats.approximations(rich.writingMode, book))
        }
    }

    // ---- Pass 1 ----

    private fun scan(): Scan {
        val environment = RichBookEnvironmentImpl(book.text, checkpoint)
        val builder = RichBookBuilder(limits, checkpoint) { chunk -> textTo(chunk) }
        val candidate = coverCandidateOf(book)
        var named = false
        val tally = Tally()
        val ranges = ArrayList<RichDocumentRange>(book.text.spineHrefs.size)
        val hasher = Utf8Hasher()
        val projection = Projection()
        var textBase = 0
        textTo = { chunk ->
            projection.feed(chunk, textBase, builder.emitter, hasher)
            textBase += chunk.length
        }
        for (index in book.text.spineHrefs.indices) {
            checkpoint()
            openDocument(index).use { opened ->
                val html = opened.text
                if (candidate != null && !named && mentionsFileOf(candidate, html)) named = true
                val read = readDocument(builder, environment, index, html, cover = null)
                val blocks = builder.blocks.toList()
                tally.add(read, blocks)
                ranges += read.range
                builder.releaseDocument()
            }
        }
        val coverAdded = candidate != null && !named
        return Scan(
            ranges = ranges,
            stats = tally.stats(),
            coverNamed = named,
            projectedChars = hasher.chars,
            projectedSha256 = hasher.finish(),
            blank = builder.emitter.isBlank && !coverAdded,
        )
    }

    /** Hands the text of a document, without the characters the rich reading inserted, on to [Utf8Hasher]. */
    private class Projection {
        private var cursor = 0

        fun feed(text: String, base: Int, emitter: HtmlTextEmitter, hasher: Utf8Hasher) {
            val count = emitter.insertionCount
            while (cursor < count && emitter.insertionEnd(cursor) <= base) cursor++
            var index = cursor
            var from = 0
            while (index < count && emitter.insertionStart(index) < base + text.length) {
                val start = maxOf(emitter.insertionStart(index) - base, 0)
                val end = minOf(emitter.insertionEnd(index) - base, text.length)
                hasher.update(text, from, start)
                from = end
                index++
            }
            hasher.update(text, from, text.length)
        }
    }

    // ---- Pass 2 ----

    private fun emit(scan: Scan): LargeRichBook {
        val environment = RichBookEnvironmentImpl(book.text, checkpoint)
        val builder = RichBookBuilder(limits, checkpoint) { chunk -> textTo(chunk) }
        // The cover the book names and no document shows is the first page of the book: the first picture there is.
        val cover = coverCandidateOf(book)?.takeUnless { scan.coverNamed }?.let { environment.imageByHref(it.href) }
        val textWriter = ScratchTextWriter(scratch)
        val layoutWriter = LayoutScratchWriter(scratch)
        val text = VisibleIndex()
        textTo = { chunk ->
            textWriter.append(chunk)
            text.add(chunk)
        }
        val pass = EmitPass(builder, environment, cover, layoutWriter)
        val headings = pass.headings
        val ranges = pass.ranges
        var done = false
        try {
            for (index in book.text.spineHrefs.indices) pass.document(index)
            builder.finishAnchors()
            val resolved = LinkResolver(builder, ranges.map { it.startUtf16 }).resolve()
            val emitter = builder.emitter
            val insertionStarts = IntArray(emitter.insertionCount) { emitter.insertionStart(it) }
            val insertionEnds = IntArray(emitter.insertionCount) { emitter.insertionEnd(it) }
            val pagedText = textWriter.finish()
            val layout = layoutWriter.finish()
            done = true
            return LargeRichBook(
                pagedText = pagedText,
                documents = ranges,
                images = environment.images.toList(),
                writingMode = bookWritingMode(ranges),
                insertionStarts = insertionStarts,
                insertionEnds = insertionEnds,
                restoredTags = builder.restoredTags,
                degradations = builder.degradations.toSet(),
                anchorOffsets = HashMap(builder.anchorOffsets),
                headingList = headings,
                visibleBuckets = text.finish(),
                layout = layout,
                resolved = resolved,
                materializeProjected = { source, starts, ends -> projectedCopy(source, starts, ends) },
                onClose = onClose,
            )
        } finally {
            if (!done) {
                textWriter.abort()
                layoutWriter.abort()
            }
        }
    }

    /** What pass 2 keeps of the documents as it reads them: where they are, the headings, and their layout written to the file. */
    private inner class EmitPass(
        private val builder: RichBookBuilder,
        private val environment: RichBookEnvironmentImpl,
        private val cover: ResolvedImage?,
        private val layoutWriter: LayoutScratchWriter,
    ) {
        val headings = ArrayList<RichHeading>()
        val ranges = ArrayList<RichDocumentRange>(book.text.spineHrefs.size)

        fun document(index: Int) {
            checkpoint()
            openDocument(index).use { opened ->
                val read = readDocument(builder, environment, index, opened.text, cover)
                builder.blocks.forEach { block ->
                    if (block.kind == RichBlockKind.HEADING && block.level in 1..MAX_RICH_HEADING_LEVEL) {
                        headings += RichHeading(block.start, block.end, block.level)
                    }
                }
                layoutWriter.appendDrafts(
                    firstBlock = builder.blockCount - builder.blocks.size,
                    blocks = builder.blocks,
                    spans = builder.spans,
                    objects = builder.objects,
                    marks = builder.marks,
                    tables = builder.tables,
                )
                ranges += read.range
                builder.releaseDocument()
            }
        }
    }

    /** The count of the visible characters before every [LargeRichBook.VISIBLE_BUCKET_CHARS]th character. */
    private class VisibleIndex {
        private val counts = IntList()
        private var position = 0
        private var visible = 0

        fun add(text: String) {
            for (char in text) {
                if (position % LargeRichBook.VISIBLE_BUCKET_CHARS == 0) counts.add(visible)
                if (char != OBJECT_CHARACTER && !char.isWhitespace()) visible++
                position++
            }
        }

        fun finish(): IntArray {
            if (position % LargeRichBook.VISIBLE_BUCKET_CHARS == 0) counts.add(visible)
            return IntArray(counts.size) { counts[it] }
        }
    }

    /** The text of [source] without the characters of [starts] to [ends] (exclusive), in a scratch file of its own. */
    private fun projectedCopy(source: PagedText, starts: IntArray, ends: IntArray): PagedText {
        val writer = ScratchTextWriter(scratch)
        var done = false
        try {
            val buffer = CharArray(COPY_CHARS)
            fun copy(from: Int, to: Int) {
                var position = from
                while (position < to) {
                    checkpoint()
                    val count = minOf(COPY_CHARS, to - position)
                    source.copyTo(position, buffer, 0, count)
                    writer.append(buffer.concatToString(0, count))
                    position += count
                }
            }
            var position = 0
            for (index in starts.indices) {
                copy(position, starts[index])
                position = ends[index]
            }
            copy(position, source.length)
            return writer.finish().also { done = true }
        } finally {
            if (!done) writer.abort()
        }
    }

    // ---- One document ----

    /** The markup of the spine document [index], or [DocumentFailure] when it is no markup, cannot be read or is too large. */
    private fun openDocument(index: Int): OpenedDocument {
        val href = book.text.spineHrefs[index]
        val size = book.text.byteSizeOf?.invoke(href)
        if (size != null && size > documentBytes) throw DocumentFailure(EpubLayoutRequirement.TOO_LARGE)
        return opener.open(href) ?: throw DocumentFailure(EpubLayoutRequirement.UNREADABLE_DOCUMENT)
    }

    /**
     * Runs the document [index] through a sink of [builder] as [extractRichBook] does, and finishes it the way the book's assembly does
     * a document at a time: how it is written, which of its blocks are horizontal in it, the placement of its pictures. What the
     * builder holds of the document stays until [RichBookBuilder.releaseDocument]; its text is handed out.
     */
    private fun readDocument(
        builder: RichBookBuilder,
        environment: RichBookEnvironmentImpl,
        index: Int,
        html: CharSequence,
        cover: ResolvedImage?,
    ): Read {
        val href = book.text.spineHrefs[index]
        val sink = RichDocumentSink(builder, index, href, environment, headSources(html, href))
        builder.document = sink
        val start = builder.emitter.length
        val firstObject = builder.objects.size
        if (index == 0 && cover != null) sink.placeCover(cover)
        readingLines(href) { HtmlTokenizer(html, sink, checkpoint, pieceChars = tuning.textPieceChars).run() }
        sink.finish()
        if (builder.emitter.exceeded) throw RichExtractionTooLarge()
        val end = builder.emitter.length
        val mode = documentWritingMode(sink, builder.blocks, book)
        val vertical = mode == RichWritingMode.VERTICAL_RL
        builder.blocks.forEach { block -> block.horizontalInVertical = vertical && block.writingStyle == CssWritingMode.HORIZONTAL }
        // The cover added to the book is not a sign of a book of pictures.
        val coverObjects = if (index == 0 && cover != null) 1 else 0
        val imageObjects = builder.objects.subList(firstObject, builder.objects.size).count { it.spec.kind == RichObjectKind.IMAGE } - coverObjects
        if (coverObjects == 1) builder.objects.first().placement = RichPlacement.PAGE
        // A document that is pictures alone shows each as a page.
        for (obj in builder.objects) {
            if (sink.textChars == 0 && obj.placement == RichPlacement.BLOCK && obj.spec.kind == RichObjectKind.IMAGE) obj.placement = RichPlacement.PAGE
        }
        textTo(builder.emitter.drain())
        val range = RichDocumentRange(index, start, end, mode, sink.textChars)
        return Read(start, range, imageObjects, sink.mediaObjects, sink)
    }

    private fun headSources(html: CharSequence, href: String): List<StyleSource> {
        val bodyAt = html.indexOfString("<body", ignoreCase = true).let { if (it < 0) html.length else it }
        val scanner = StyleSourceScanner(href)
        HtmlTokenizer(html, scanner, checkpoint, end = bodyAt, pieceChars = tuning.textPieceChars).run()
        return scanner.sources
    }

    private companion object {
        const val COPY_CHARS = 64 * 1024
    }
}
