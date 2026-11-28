package dev.shinsou.kmp.content.acquisition

import dev.shinsou.kmp.crypto.Sha256
import dev.shinsou.kmp.domain.content.RichAnchor
import dev.shinsou.kmp.domain.content.RichBlockKind
import dev.shinsou.kmp.domain.content.RichCell
import dev.shinsou.kmp.domain.content.RichLink
import dev.shinsou.kmp.domain.content.RichObject
import dev.shinsou.kmp.domain.content.RichObjectKind
import dev.shinsou.kmp.domain.content.RichPlacement
import dev.shinsou.kmp.domain.content.RichSpan
import dev.shinsou.kmp.domain.content.RichSpanKind
import dev.shinsou.kmp.domain.content.RichTable
import dev.shinsou.kmp.domain.content.RichTextLayout
import dev.shinsou.kmp.domain.content.RichTextLayoutCodec
import dev.shinsou.kmp.domain.content.RichWritingMode

/** The import id prefix of the rich-text version of an EPUB; the digest of the EPUB file follows. */
public const val EPUB_RICH_IMPORT_ID_PREFIX: String = "epub-rich-v1:"

/**
 * The base import id of the rich text a file of the SHA-256 [archiveSha256Hex] reads as, which a split
 * plan's `#split-v1:<digest>` is added to ([TextSplitPlan.splitImportId]). It is neither the id of the
 * EPUB version (`local-epub:sha256:`) nor that of the plain-text version ([epubTextBaseImportId]), so the
 * three are three titles. Any change of the extraction rules (the styles read, the stray-tag rule) has
 * to be a new prefix, so that a book already imported keeps its identity.
 */
public fun epubRichBaseImportId(archiveSha256Hex: String): String = "$EPUB_RICH_IMPORT_ID_PREFIX$archiveSha256Hex"

/**
 * What the reading judgement needs of an EPUB, over [EpubTextBook]: its language, and which spine documents
 * are fixed-layout ([fixedLayoutSpine], one per spine document, or empty when none is).
 */
public class EpubReadingBook(
    public val text: EpubTextBook,
    public val language: String?,
    public val fixedLayoutSpine: List<Boolean> = emptyList(),
) {
    /**
     * [text] as the plain-text judgement takes it: a book with any fixed-layout spine document is not plain text (the rich
     * reading, which takes a book as fixed only when its package, or most of its documents, is, does not mind one cover).
     */
    internal fun plainTextView(): EpubTextBook =
        if (text.fixedLayout || fixedLayoutSpine.none { it }) text else text.withFixedLayout(true)
}

/** A picture of a rich book: where its bytes are in the package, and the size its header declares (0 when unknown). */
public class RichBookImage(
    public val href: String,
    public val mediaType: String,
    public val widthPx: Int,
    public val heightPx: Int,
)

/** Where the text of one spine document lies in [RichBook.text], and how it is written. */
public class RichDocumentRange(
    public val spineIndex: Int,
    public val startUtf16: Int,
    public val endUtf16: Int,
    public val writingMode: RichWritingMode,
    /** The characters of the document that are not space and not pictures; 0 for a document of pictures only. */
    public val textChars: Int,
)

/** A heading block (`h1` to `h3`) of a rich book: where its line lies in the text, and its level. */
public class RichHeading(public val start: Int, public val end: Int, public val level: Int)

/**
 * What the planning and the publishing of a rich book need of it, whether it is held whole ([RichBook]) or read a document at a time
 * and kept on disk ([LargeRichBook], docs/architecture/0011 stage S7): its canonical [text] (one line per paragraph, an object
 * character for each picture), where each spine document lies in it, its pictures and how it is written.
 *
 * The characters the rich reading adds to what [analyzeEpubAsPlainText] reads (picture lines, the text of a stray tag) are
 * insertions; the text without them is [projectedText].
 */
public interface RichBookContent {
    public val text: CharSequence
    public val documents: List<RichDocumentRange>
    public val images: List<RichBookImage>
    public val writingMode: RichWritingMode
    public val degradations: Set<RichDegradation>
    public val restoredTags: Int

    /** [text] without the characters the rich reading added: the text of the plain-text reading. */
    public val projectedText: CharSequence

    /** The position in [projectedText] of the character at [offset] of [text] (of the next kept one when it is inserted). */
    public fun projectedOffset(offset: Int): Int

    /** The offset in [text] of the character at [projectedOffset] of [projectedText], past any insertion that stands just before it. */
    public fun canonicalOffset(projectedOffset: Int): Int

    /** Whether the text is too large to hold: it, and its layout, are on disk and cut chapter by chapter. */
    public val isLarge: Boolean

    /** The offset of the text the id [key] (`<spine index>#<id>`) of the markup stands at; null for an id that is not kept. */
    public fun anchorOffset(key: String): Int?

    /** The characters from [start] to [end] of [text] that are not space and not pictures. */
    public fun visibleChars(start: Int, end: Int): Int

    /** The `h1` to `h3` headings, in order. */
    public fun headings(): List<RichHeading>
}

/**
 * A book read for rich text (docs/architecture/0010): [text] is its canonical text, one line per paragraph,
 * with an object character (U+FFFC) for each picture, and [layout] says how to draw it, in offsets of [text].
 * Both are of the whole book; storing it as chapters cuts both ([RichTextAcquisitionService]).
 *
 * The characters the rich reading adds to what [analyzeEpubAsPlainText] reads (picture lines, the text of
 * a stray tag) are [insertions]; without them [text] is that plain text ([projectedText]).
 */
@Suppress("LongParameterList") // A holder of what the extraction produced; every field is set once where it is built.
public class RichBook internal constructor(
    override val text: String,
    override val documents: List<RichDocumentRange>,
    public val layout: RichTextLayout,
    override val images: List<RichBookImage>,
    override val writingMode: RichWritingMode,
    public val insertions: List<IntRange>,
    override val restoredTags: Int,
    override val degradations: Set<RichDegradation>,
    /**
     * Every id of the markup with the offset of [text] it stands at, by `<spine index>#<id>` (what [layout]'s anchors
     * hold only for the ids a link leads to): where an EPUB navigation point `ch1.xhtml#part2` points to.
     */
    internal val anchorOffsets: Map<String, Int> = emptyMap(),
) : RichBookContent {
    override val isLarge: Boolean get() = false

    override fun anchorOffset(key: String): Int? = anchorOffsets[key]

    override fun visibleChars(start: Int, end: Int): Int {
        var count = 0
        for (at in start until end) {
            val char = text[at]
            if (char != OBJECT_CHARACTER && !char.isWhitespace()) count++
        }
        return count
    }

    override fun headings(): List<RichHeading> = layout.blocks
        .filter { it.kind == RichBlockKind.HEADING && it.level in 1..MAX_RICH_HEADING_LEVEL }
        .map { RichHeading(it.start, it.end, it.level) }

    private val insertedBefore: IntArray = IntArray(insertions.size).also { before ->
        var total = 0
        insertions.forEachIndexed { index, range ->
            before[index] = total
            total += range.last - range.first + 1
        }
    }

    /** [text] without the characters the rich reading added: the text of the plain-text reading. */
    override val projectedText: String by lazy {
        buildString(text.length) {
            var cursor = 0
            insertions.forEach { range ->
                append(text, cursor, range.first)
                cursor = range.last + 1
            }
            append(text, cursor, text.length)
        }
    }

    override fun projectedOffset(offset: Int): Int {
        var removed = 0
        for (index in insertions.indices) {
            val range = insertions[index]
            if (range.first >= offset) break
            removed += minOf(range.last + 1, offset) - range.first
        }
        return offset - removed
    }

    override fun canonicalOffset(projectedOffset: Int): Int {
        var low = 0
        var high = insertions.size
        // The first insertion that starts after the projected character.
        while (low < high) {
            val mid = (low + high) ushr 1
            if (insertions[mid].first - insertedBefore[mid] <= projectedOffset) low = mid + 1 else high = mid
        }
        val inserted = if (low == 0) 0 else insertedBefore[low - 1] + insertions[low - 1].let { it.last - it.first + 1 }
        return projectedOffset + inserted
    }
}

/** What a reader of the book is told about reading it as text. */
public enum class EpubReadingClass {
    /** Nothing a plain text would lose: only (at most) the cover picture. */
    TEXT,

    /** Pictures, tables, ruby, vertical writing and the like, which the rich reading keeps, perhaps approximately. */
    RICH,
}

/** Why a book has to be read in its own layout. */
public enum class EpubLayoutRequirement {
    /** The package, or most of its documents, is pre-paginated. */
    FIXED_LAYOUT,

    /** Mostly pictures and hardly any text: a comic or a picture book. */
    IMAGE_DOMINANT,

    /** Mostly audio, video or other embedded content. */
    MEDIA_DOMINANT,

    /** Most documents run scripts. */
    SCRIPTED,

    /** A spine document is not markup, or could not be read. */
    UNREADABLE_DOCUMENT,

    /** The book has no text. */
    EMPTY,

    /** The text, or the layout, is larger than the importer takes. */
    TOO_LARGE,

    /** The rich reading could not make a consistent layout of the book. */
    EXTRACTION_FAILED,

    /**
     * The archive or an entry is larger than 64 MiB ([LEGACY_EPUB_BODY_BYTES]): such a book imports, in its own layout, and is read
     * as rich text only where a scratch directory holds it (docs/architecture/0011 stage S7).
     */
    LARGE_BOOK,
}

/** A thing the rich reading shows only approximately; [count] of them in the book. */
public enum class EpubApproximationKind {
    /** A table drawn as a simple grid. */
    TABLE_GRID,

    /** A table too wide or too complicated for a grid: one card for each row. */
    TABLE_CARDS,

    /** A vector drawing that is shown as a placeholder. */
    VECTOR_GRAPHIC,

    /** Audio, video or other embedded content shown as a placeholder. */
    MEDIA_PLACEHOLDER,

    /** Math written out as text. */
    MATH_AS_TEXT,

    /** A picture written into the markup (`data:`), which is left out. */
    INLINE_PICTURE_DROPPED,

    /** A document written from the left (`vertical-lr`), drawn from the right. */
    VERTICAL_LEFT_TO_RIGHT,

    /** A block of horizontal writing in a vertical document, drawn between the columns. */
    HORIZONTAL_BLOCK_IN_VERTICAL,

    /** A block of vertical writing in a horizontal book, drawn horizontally. */
    VERTICAL_BLOCK_IN_HORIZONTAL,

    /** Right-to-left writing (Arabic, Hebrew) in the reader's bidirectional layout. */
    BIDIRECTIONAL_TEXT,
}

public class EpubApproximation(public val kind: EpubApproximationKind, public val count: Int)

/** The judgement of [analyzeEpubForReading] (docs/architecture/0010 section 3.9). */
public sealed interface EpubReadingAnalysis {
    /** The book can be read as rich text; [book] holds it, [approximations] what is shown only approximately. */
    public class Readable(
        public val readingClass: EpubReadingClass,
        public val book: RichBook,
        public val approximations: List<EpubApproximation>,
    ) : EpubReadingAnalysis

    /**
     * [Readable] for a book too large to hold (docs/architecture/0011 stage S7): [book] keeps its text and layout in files. Whoever
     * has it closes it, which releases them.
     */
    public class ReadableLarge(
        public val readingClass: EpubReadingClass,
        public val book: LargeRichBook,
        public val approximations: List<EpubApproximation>,
    ) : EpubReadingAnalysis

    /** The book has to be read in its own layout, for [reason]. */
    public class LayoutRequired(public val reason: EpubLayoutRequirement) : EpubReadingAnalysis
}

/**
 * Judges how an EPUB is to be read as text, and reads it (docs/architecture/0010 stage R1): [EpubReadingAnalysis.Readable]
 * with the rich book, or [EpubReadingAnalysis.LayoutRequired] for a fixed-layout book, a comic, a book of
 * media or scripts, or one that cannot be read. A book is [EpubReadingClass.TEXT] when
 * [analyzeEpubAsPlainText] would take it for plain text (its rich text then projects to exactly that
 * text), and [EpubReadingClass.RICH] otherwise.
 *
 * The result is deterministic, so the same book gives the same text and layout on every device. Pure, and
 * safe off the main thread; [cancellationCheckpoint] is called often and may throw.
 */
public fun analyzeEpubForReading(
    book: EpubReadingBook,
    cancellationCheckpoint: () -> Unit = {},
): EpubReadingAnalysis = analyzeEpubForReading(book, RichExtractionLimits(), cancellationCheckpoint)

internal fun analyzeEpubForReading(
    book: EpubReadingBook,
    limits: RichExtractionLimits,
    cancellationCheckpoint: () -> Unit,
): EpubReadingAnalysis {
    val spineSize = book.text.spineHrefs.size
    val fixed = book.text.fixedLayout || book.fixedLayoutSpine.count { it } * 2 > spineSize
    val scripted = scriptedDocuments(book.text) * 2 > spineSize
    val early = when {
        fixed -> EpubLayoutRequirement.FIXED_LAYOUT
        scripted -> EpubLayoutRequirement.SCRIPTED
        else -> null
    }
    if (early != null) return EpubReadingAnalysis.LayoutRequired(early)
    return when (val extraction = extractRichBook(book, limits, cancellationCheckpoint)) {
        is RichExtraction.Failed -> EpubReadingAnalysis.LayoutRequired(extraction.reason)
        is RichExtraction.Done -> classify(book, extraction, cancellationCheckpoint)
    }
}

private fun scriptedDocuments(book: EpubTextBook): Int {
    val byHref = book.resources.associateBy(EpubTextResource::href)
    return book.spineHrefs.count { "scripted" in byHref[it]?.properties.orEmpty() }
}

private fun classify(book: EpubReadingBook, extraction: RichExtraction.Done, checkpoint: () -> Unit): EpubReadingAnalysis {
    val stats = extraction.stats
    val rich = extraction.book
    val required = when {
        stats.isImageDominant() -> EpubLayoutRequirement.IMAGE_DOMINANT
        stats.documents.count { it.mediaObjects > 0 } * 2 > stats.documents.size -> EpubLayoutRequirement.MEDIA_DOMINANT
        rich.text.isBlank() -> EpubLayoutRequirement.EMPTY
        else -> null
    }
    if (required != null) return EpubReadingAnalysis.LayoutRequired(required)
    val plain = analyzeEpubAsPlainText(book.plainTextView(), checkpoint)
    return when {
        plain is EpubTextAnalysis.PlainText && plain.text != rich.projectedText ->
            // The two readings disagree, which they must not: keep the book in its own layout rather than trust either.
            EpubReadingAnalysis.LayoutRequired(EpubLayoutRequirement.EXTRACTION_FAILED)
        plain is EpubTextAnalysis.PlainText -> EpubReadingAnalysis.Readable(EpubReadingClass.TEXT, rich, emptyList())
        else -> EpubReadingAnalysis.Readable(EpubReadingClass.RICH, rich, stats.approximations(rich.writingMode, book))
    }
}

// ---- Extraction ----

internal class DocumentStats(
    val textChars: Int,
    val imageObjects: Int,
    val mediaObjects: Int,
)

@Suppress("LongParameterList") // A tally of what the documents held; every field is set once where it is totalled.
internal class RichStats(
    val documents: List<DocumentStats>,
    val tables: Int,
    val linearTables: Int,
    val vectorObjects: Int,
    val mediaObjects: Int,
    val mathElements: Int,
    val droppedInlinePictures: Int,
    val verticalLeftToRightDocuments: Int,
    val horizontalBlocksInVertical: Int,
    val verticalBlocksInHorizontal: Int,
) {
    fun isImageDominant(): Boolean {
        if (documents.isEmpty()) return false
        val pictureOnly = documents.count { it.textChars <= PICTURE_ONLY_TEXT_CHARS && it.imageObjects >= 1 }
        val pictures = documents.sumOf { it.imageObjects }
        val text = documents.sumOf { it.textChars }
        return pictureOnly * PERCENT >= documents.size * IMAGE_DOMINANT_PERCENT && pictures > 0 && text / pictures < IMAGE_DOMINANT_CHARS_PER_PICTURE
    }

    fun approximations(bookMode: RichWritingMode, source: EpubReadingBook): List<EpubApproximation> = buildList {
        fun add(kind: EpubApproximationKind, count: Int) {
            if (count > 0) add(EpubApproximation(kind, count))
        }
        add(EpubApproximationKind.TABLE_GRID, tables - linearTables)
        add(EpubApproximationKind.TABLE_CARDS, linearTables)
        add(EpubApproximationKind.VECTOR_GRAPHIC, vectorObjects)
        add(EpubApproximationKind.MEDIA_PLACEHOLDER, mediaObjects)
        add(EpubApproximationKind.MATH_AS_TEXT, mathElements)
        add(EpubApproximationKind.INLINE_PICTURE_DROPPED, droppedInlinePictures)
        add(EpubApproximationKind.VERTICAL_LEFT_TO_RIGHT, verticalLeftToRightDocuments)
        add(EpubApproximationKind.HORIZONTAL_BLOCK_IN_VERTICAL, horizontalBlocksInVertical)
        add(EpubApproximationKind.VERTICAL_BLOCK_IN_HORIZONTAL, verticalBlocksInHorizontal)
        if (source.text.rightToLeft && bookMode == RichWritingMode.HORIZONTAL) add(EpubApproximationKind.BIDIRECTIONAL_TEXT, 1)
    }

    private companion object {
        const val PICTURE_ONLY_TEXT_CHARS = 8
        const val PERCENT = 100
        const val IMAGE_DOMINANT_PERCENT = 80
        const val IMAGE_DOMINANT_CHARS_PER_PICTURE = 50
    }
}

internal sealed interface RichExtraction {
    class Done(val book: RichBook, val stats: RichStats) : RichExtraction

    class Failed(val reason: EpubLayoutRequirement) : RichExtraction
}

/** Reads every spine document of [book] and assembles the rich book; or says why it cannot be. */
internal fun extractRichBook(book: EpubReadingBook, limits: RichExtractionLimits, checkpoint: () -> Unit): RichExtraction {
    val environment = RichBookEnvironmentImpl(book.text, checkpoint)
    val documents = ArrayList<String>(book.text.spineHrefs.size)
    for (href in book.text.spineHrefs) {
        checkpoint()
        documents += environment.readDocument(href) ?: return RichExtraction.Failed(EpubLayoutRequirement.UNREADABLE_DOCUMENT)
    }
    val builder = RichBookBuilder(limits, checkpoint)
    val reader = RichBookReader(book, environment, builder, documents)
    return try {
        reader.read()
    } catch (_: RichExtractionTooLarge) {
        RichExtraction.Failed(EpubLayoutRequirement.TOO_LARGE)
    }
}

/** The picture the book names as its cover (by its manifest, else its file name or id); whether a document shows it is another question. */
internal fun coverCandidateOf(book: EpubReadingBook): EpubTextResource? {
    val images = book.text.resources.filter { it.mediaType.lowercase().let { type -> type.startsWith("image/") && type != "image/svg+xml" } }
    return images.firstOrNull { "cover-image" in it.properties }
        ?: images.firstOrNull { fileNameOf(it.href).substringBeforeLast('.').lowercase().startsWith("cover") || it.id.lowercase().startsWith("cover") }
}

/** Whether the text of a document mentions the file of [resource] by its name, as it would to show it. */
internal fun mentionsFileOf(resource: EpubTextResource, html: CharSequence): Boolean =
    fileNameOf(resource.href).let { name -> html.indexOfString(name) >= 0 || html.indexOfString(resource.href.substringAfterLast('/')) >= 0 }

/** The lower-case language subtags that write vertically by default when the book turns pages right to left. */
private val VERTICAL_LANGUAGES = setOf("ja", "zh", "ko")

internal fun isVerticalLanguage(language: String?): Boolean =
    language != null && language.trim().lowercase().substringBefore('-').substringBefore('_') in VERTICAL_LANGUAGES

/** Runs the documents of a book through [RichDocumentSink]s and puts what they found together. */
private class RichBookReader(
    private val book: EpubReadingBook,
    private val environment: RichBookEnvironmentImpl,
    private val builder: RichBookBuilder,
    private val documents: List<String>,
) {
    @Suppress("LongParameterList") // What one document gave, set once where it has been read.
    private class Read(
        val index: Int,
        val start: Int,
        val end: Int,
        val firstBlock: Int,
        val lastBlockExclusive: Int,
        val mode: RichWritingMode,
        val sink: RichDocumentSink,
        val imageObjects: Int,
    )

    fun read(): RichExtraction {
        val cover = coverToAdd()
        val reads = ArrayList<Read>(documents.size)
        for ((index, html) in documents.withIndex()) {
            builder.checkpoint()
            val sources = headSources(html, book.text.spineHrefs[index])
            val sink = RichDocumentSink(builder, index, book.text.spineHrefs[index], environment, sources)
            builder.document = sink
            val start = builder.emitter.length
            val firstBlock = builder.blocks.size
            val firstObject = builder.objects.size
            if (index == 0 && cover != null) sink.placeCover(cover)
            readingLines(book.text.spineHrefs[index]) { HtmlTokenizer(html, sink, builder.checkpoint).run() }
            sink.finish()
            if (builder.emitter.exceeded) return RichExtraction.Failed(EpubLayoutRequirement.TOO_LARGE)
            // The cover added to the book is not a sign of a book of pictures.
            val coverObjects = if (index == 0 && cover != null) 1 else 0
            val imageObjects = builder.objects.subList(firstObject, builder.objects.size).count { it.spec.kind == RichObjectKind.IMAGE } - coverObjects
            reads += Read(index, start, builder.emitter.length, firstBlock, builder.blocks.size, documentMode(sink, firstBlock), sink, imageObjects)
        }
        builder.finishAnchors()
        return assemble(reads, cover != null)
    }

    /** The cover picture the book names and no document shows, which becomes the first page of the book. */
    private fun coverToAdd(): ResolvedImage? =
        coverCandidateOf(book)?.takeUnless { named(it) }?.let { environment.imageByHref(it.href) }

    /** Whether some document mentions the file of [resource] by its name, as it would to show it. */
    private fun named(resource: EpubTextResource): Boolean {
        val name = fileNameOf(resource.href)
        val encoded = resource.href.substringAfterLast('/')
        return documents.any { name in it || encoded in it }
    }

    private fun headSources(html: String, href: String): List<StyleSource> {
        val bodyAt = html.indexOf("<body", ignoreCase = true).let { if (it < 0) html.length else it }
        val scanner = StyleSourceScanner(href)
        HtmlTokenizer(html.substring(0, bodyAt), scanner, builder.checkpoint).run()
        return scanner.sources
    }

    private fun documentMode(sink: RichDocumentSink, firstBlock: Int): RichWritingMode =
        documentWritingMode(sink, builder.blocks.subList(firstBlock, builder.blocks.size), book)

    private fun assemble(reads: List<Read>, coverAdded: Boolean): RichExtraction {
        val text = builder.emitter.finish()
        reads.forEach { read ->
            val vertical = read.mode == RichWritingMode.VERTICAL_RL
            for (index in read.firstBlock until read.lastBlockExclusive) {
                val block = builder.blocks[index]
                block.horizontalInVertical = vertical && block.writingStyle == CssWritingMode.HORIZONTAL
            }
        }
        if (coverAdded) builder.objects.first().placement = RichPlacement.PAGE
        // A document that is pictures alone shows each as a page.
        for (obj in builder.objects) {
            val read = reads[obj.document]
            if (read.sink.textChars == 0 && obj.placement == RichPlacement.BLOCK && obj.spec.kind == RichObjectKind.IMAGE) {
                obj.placement = RichPlacement.PAGE
            }
        }
        val ranges = reads.map { RichDocumentRange(it.index, it.start, it.end, it.mode, it.sink.textChars) }
        val bookMode = bookWritingMode(ranges)
        val links = LinkResolver(builder, reads.map { it.start }).resolve()
        val layout = makeLayout(text, bookMode, links)
        val images = environment.images
        runCatching { RichTextLayoutCodec.validateBook(layout, images.size) }.onFailure {
            return RichExtraction.Failed(EpubLayoutRequirement.EXTRACTION_FAILED)
        }
        val rich = RichBook(
            text = text,
            documents = ranges,
            layout = layout,
            images = images,
            writingMode = bookMode,
            insertions = builder.emitter.insertions,
            restoredTags = builder.restoredTags,
            degradations = builder.degradations,
            anchorOffsets = builder.anchorOffsets,
        )
        return RichExtraction.Done(rich, statsOf(reads))
    }


    private fun makeLayout(text: String, mode: RichWritingMode, links: ResolvedLinks): RichTextLayout {
        val spans = builder.spans.mapNotNull { draft ->
            val spec = draft.spec
            when (spec.kind) {
                RichSpanKind.LINK, RichSpanKind.NOTE_REF -> links.remap(spec.ref)?.let { ref ->
                    RichSpan(draft.start, draft.end, spec.kind, text = links.anchorIdOf(spec.ref, spec), ref = ref)
                }
                else -> RichSpan(
                    draft.start,
                    draft.end,
                    spec.kind,
                    text = spec.text,
                    emphasis = spec.emphasis,
                    filled = spec.filled,
                    scaleSteps = spec.scaleSteps,
                )
            }
        }.sortedWith(compareBy<RichSpan>({ it.start }, { -it.end }, { it.kind.ordinal }))
        return RichTextLayout(
            textUtf16Length = text.length,
            textSha256 = utf8Sha256Hex(text),
            writingMode = mode,
            blocks = builder.blocks.map(BlockDraft::toBlock),
            spans = spans,
            objects = builder.objects.map { draft ->
                RichObject(
                    offset = draft.offset,
                    kind = draft.spec.kind,
                    imageIndex = draft.spec.imageIndex,
                    placement = draft.placement,
                    widthPx = draft.spec.widthPx,
                    heightPx = draft.spec.heightPx,
                    alt = draft.spec.alt,
                    heightInEm = draft.spec.heightInEm,
                )
            },
            marks = builder.marks.toList(),
            tables = builder.tables.map { table ->
                RichTable(
                    firstBlock = table.firstBlock,
                    lastBlock = table.lastBlock,
                    rows = table.rows.map { row -> row.map { RichCell(it.block, it.colSpan, it.rowSpan, it.header) } },
                    linear = table.linear,
                )
            },
            anchors = links.anchors,
            links = links.links,
        )
    }

    private fun statsOf(reads: List<Read>): RichStats {
        val lr = reads.count { it.sink.leftToRight }
        var horizontalInVertical = 0
        var verticalInHorizontal = 0
        reads.forEach { read ->
            for (index in read.firstBlock until read.lastBlockExclusive) {
                val block = builder.blocks[index]
                if (block.horizontalInVertical) horizontalInVertical++
                if (read.mode == RichWritingMode.HORIZONTAL && block.writingStyle?.isVertical() == true) verticalInHorizontal++
            }
        }
        return RichStats(
            documents = reads.map { DocumentStats(it.sink.textChars, it.imageObjects, it.sink.mediaObjects) },
            tables = reads.sumOf { it.sink.tableCount },
            linearTables = reads.sumOf { it.sink.linearTableCount },
            vectorObjects = reads.sumOf { it.sink.vectorObjects },
            mediaObjects = reads.sumOf { it.sink.mediaObjects },
            mathElements = reads.sumOf { it.sink.mathCount },
            droppedInlinePictures = reads.sumOf { it.sink.droppedInlineImages },
            verticalLeftToRightDocuments = lr,
            horizontalBlocksInVertical = horizontalInVertical,
            verticalBlocksInHorizontal = verticalInHorizontal,
        )
    }
}

/** How the document [sink] read is written: what its `html` or `body` says, else the direction most of its lines [blocks] are in, else the book's. */
internal fun documentWritingMode(sink: RichDocumentSink, blocks: List<BlockDraft>, book: EpubReadingBook): RichWritingMode {
    val declared = sink.bodyStyle?.takeIf { it.writingModeDeclared } ?: sink.htmlStyle?.takeIf { it.writingModeDeclared }
    if (declared?.writingMode != null) return declared.writingMode.toRich()
    var vertical = 0L
    var other = 0L
    for (block in blocks) {
        val length = (block.end - block.start).toLong()
        if (block.writingStyle?.isVertical() == true) vertical += length else other += length
    }
    return when {
        vertical > 0 -> if (vertical >= other) RichWritingMode.VERTICAL_RL else RichWritingMode.HORIZONTAL
        book.text.rightToLeft && isVerticalLanguage(book.language) -> RichWritingMode.VERTICAL_RL
        else -> RichWritingMode.HORIZONTAL
    }
}

/** The direction most of the text of a book is written in, by the characters of its documents that have text; vertical on a tie. */
internal fun bookWritingMode(ranges: List<RichDocumentRange>): RichWritingMode {
    var vertical = 0L
    var horizontal = 0L
    ranges.filter { it.textChars > 0 }.forEach { range ->
        val length = (range.endUtf16 - range.startUtf16).toLong()
        if (range.writingMode == RichWritingMode.VERTICAL_RL) vertical += length else horizontal += length
    }
    return if (vertical > 0 && vertical >= horizontal) RichWritingMode.VERTICAL_RL else RichWritingMode.HORIZONTAL
}

internal fun CssWritingMode.isVertical(): Boolean = this != CssWritingMode.HORIZONTAL

internal fun CssWritingMode.toRich(): RichWritingMode =
    if (this == CssWritingMode.HORIZONTAL) RichWritingMode.HORIZONTAL else RichWritingMode.VERTICAL_RL

/** Finds the stylesheets a document's head names, so the styles are known before its first element. */
internal class StyleSourceScanner(private val documentHref: String) : HtmlSink {
    val sources = ArrayList<StyleSource>()

    override fun startElement(tag: HtmlTag) {
        if (tag.name != "link") return
        val rel = tag.attributes["rel"].orEmpty().lowercase().split(' ')
        val reference = tag.attributes["href"]?.trim().orEmpty()
        if ("stylesheet" in rel && reference.isNotEmpty()) {
            resolveReference(documentHref, reference)?.let { sources += StyleSource.Link(it) }
        }
    }

    override fun endElement(name: String) = Unit

    override fun text(text: String) = Unit

    override fun rawText(element: String, content: String) {
        if (element == "style") sources += StyleSource.Inline(content)
    }
}

/** The SHA-256 of the UTF-8 bytes of [text] from [start] to [end], as lowercase hex, without holding them all. */
internal fun utf8Sha256Hex(text: String, start: Int = 0, end: Int = text.length): String {
    val digest = Sha256.Incremental()
    var cursor = start
    while (cursor < end) {
        var chunkEnd = minOf(cursor + UTF8_CHUNK_CHARS, end)
        if (chunkEnd < end && text[chunkEnd - 1].isHighSurrogate() && text[chunkEnd].isLowSurrogate()) chunkEnd--
        val bytes = text.substring(cursor, chunkEnd).encodeToByteArray()
        digest.update(bytes, 0, bytes.size)
        cursor = chunkEnd
    }
    return digest.finish().joinToString("") { it.toUByte().toString(16).padStart(2, '0') }
}

/** [utf8Sha256Hex] of the text from [start] to [end] of any text: a [PagedText] of a gigabyte is read a chunk at a time. */
internal fun utf8Sha256HexOf(text: CharSequence, start: Int = 0, end: Int = text.length): String {
    if (text is String) return utf8Sha256Hex(text, start, end)
    val digest = Sha256.Incremental()
    val buffer = CharArray(UTF8_CHUNK_CHARS)
    var cursor = start
    while (cursor < end) {
        var count = minOf(UTF8_CHUNK_CHARS, end - cursor)
        // A pair is not cut in two: its low half goes with its high one into the next chunk.
        text.readChars(cursor, buffer, count)
        if (count < end - cursor && buffer[count - 1].isHighSurrogate() && text[cursor + count].isLowSurrogate()) count--
        val bytes = buffer.concatToString(0, count).encodeToByteArray()
        digest.update(bytes, 0, bytes.size)
        cursor += count
    }
    return digest.finish().joinToString("") { it.toUByte().toString(16).padStart(2, '0') }
}

private const val UTF8_CHUNK_CHARS = 16_384

/** The links of a book as the layout stores them, and what became of each the markup wrote. */
internal class ResolvedLinks(
    val links: List<RichLink>,
    val anchors: List<RichAnchor>,
    private val remapped: IntArray,
    private val anchorIds: List<String?>,
) {
    fun remap(pending: Int): Int? = remapped.getOrNull(pending)?.takeIf { it >= 0 }

    /** The id of the anchor the note reference [pending] leads to (what its span's text is). */
    fun noteAnchorId(pending: Int): String = anchorIds.getOrNull(pending).orEmpty()

    /** The text of a note reference span: the id of the anchor it leads to; others keep their own. */
    fun anchorIdOf(pending: Int, spec: SpanSpec): String? =
        if (spec.kind == RichSpanKind.NOTE_REF) anchorIds.getOrNull(pending).orEmpty() else spec.text
}

internal class LinkResolver(private val builder: RichBookBuilder, private val documentStarts: List<Int>) {
    fun resolve(): ResolvedLinks {
        val links = ArrayList<RichLink>()
        val anchors = LinkedHashMap<String, RichAnchor>()
        val remapped = IntArray(builder.pendingLinks.size) { -1 }
        val anchorIds = ArrayList<String?>(builder.pendingLinks.size)
        builder.pendingLinks.forEachIndexed { index, pending ->
            val resolved = resolveOne(pending, anchors)
            anchorIds += resolved?.second
            resolved?.first?.let {
                remapped[index] = links.size
                links += it
            }
        }
        return ResolvedLinks(links, anchors.values.sortedBy { it.offset }, remapped, anchorIds)
    }

    private fun resolveOne(pending: PendingLink, anchors: MutableMap<String, RichAnchor>): Pair<RichLink, String?>? {
        val fragment = pending.fragment
        return when {
            pending.url != null -> RichLink(url = pending.url) to null
            fragment == null -> documentStarts.getOrNull(pending.document)?.let { RichLink(offset = it) to null }
            else -> {
                val key = anchorKey(pending.document, fragment)
                builder.anchorOffsets[key]?.let { offset ->
                    anchors.getOrPut(key) { RichAnchor(key, offset) }
                    RichLink(offset = offset) to key
                }
            }
        }
    }
}

internal const val MAX_RICH_HEADING_LEVEL: Int = 3
