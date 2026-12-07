package dev.shinsou.kmp.content.acquisition

import dev.shinsou.kmp.domain.content.RichAlign
import dev.shinsou.kmp.domain.content.RichBlock
import dev.shinsou.kmp.domain.content.RichBlockKind
import dev.shinsou.kmp.domain.content.RichEmphasisStyle
import dev.shinsou.kmp.domain.content.RichMark
import dev.shinsou.kmp.domain.content.RichMarkKind
import dev.shinsou.kmp.domain.content.RichObjectKind
import dev.shinsou.kmp.domain.content.RichPlacement
import dev.shinsou.kmp.domain.content.RichSpanKind

/** How much of a book the rich reading will build before it gives up some of the layout (docs/architecture/0010 section 3.2). */
@Suppress("LongParameterList") // One bound for each thing the reading builds, each with a default.
internal class RichExtractionLimits(
    val maxBlocks: Int = 2_000_000,
    val maxSpans: Int = 1_000_000,
    val maxObjects: Int = 100_000,
    val maxAnchors: Int = 500_000,
    val maxTextChars: Int = 24_000_000,
    /** The most distinct links a book has (a link past it is left out and counts as dropped anchors). */
    val maxLinks: Int = Int.MAX_VALUE,
    /** The most characters one line (one block) may have; a longer one is refused ([EpubAcquisitionException.LineTooLong]). */
    val maxLineChars: Int = HtmlTextEmitter.MAX_LINE_CHARS,
) {
    companion object {
        /**
         * What a book read a document at a time ([LargeRichExtractor], docs/architecture/0011 stage S7) may build: the blocks, spans
         * and pictures are those of one document (the book's go to disk), the text as long as a string is; the anchors and links, which
         * stay in memory for the whole book, are bounded smaller than for a book held whole.
         */
        fun large(maxLineChars: Int = HtmlTextEmitter.MAX_LINE_CHARS): RichExtractionLimits = RichExtractionLimits(
            maxBlocks = 250_000,
            maxSpans = 400_000,
            maxObjects = 100_000,
            maxAnchors = 150_000,
            maxTextChars = Int.MAX_VALUE,
            maxLinks = 100_000,
            maxLineChars = maxLineChars,
        )
    }
}

@Suppress("LongParameterList") // The fields of a block of the layout, set once where the line is classified.
internal class BlockDraft(
    val start: Int,
    val end: Int,
    val kind: RichBlockKind,
    val level: Int,
    val ordered: Boolean,
    val number: Int,
    val align: RichAlign,
    val indentSteps: Int,
    var spaceBeforeSteps: Int,
    var spaceAfterSteps: Int,
    val fontScaleSteps: Int,
    val bold: Boolean,
    val italic: Boolean,
    val document: Int,
    val writingStyle: CssWritingMode?,
) {
    var horizontalInVertical: Boolean = false

    fun toBlock(): RichBlock = RichBlock(
        start = start,
        end = end,
        kind = kind,
        level = level,
        ordered = ordered,
        number = number,
        align = align,
        indentSteps = indentSteps,
        spaceBeforeSteps = spaceBeforeSteps,
        spaceAfterSteps = spaceAfterSteps,
        fontScaleSteps = fontScaleSteps,
        bold = bold,
        italic = italic,
        horizontalInVertical = horizontalInVertical,
    )
}

/** What a span is, apart from where it lies. */
internal class SpanSpec(
    val kind: RichSpanKind,
    val text: String? = null,
    val ref: Int = -1,
    val emphasis: RichEmphasisStyle? = null,
    val filled: Boolean = true,
    val scaleSteps: Int = RichBlock.NORMAL_FONT_SCALE_STEPS,
)

internal class SpanDraft(var start: Int, var end: Int, val spec: SpanSpec)

/** A span that has begun on the line being built; [startIndex] is a position in the line buffer. */
internal class OpenSpan(var startIndex: Int, val spec: SpanSpec)

internal class ClosedSpan(val startIndex: Int, val endIndex: Int, val spec: SpanSpec)

internal class ObjectSpec(
    val kind: RichObjectKind,
    val imageIndex: Int,
    val widthPx: Int,
    val heightPx: Int,
    val alt: String?,
    val heightInEm: Boolean,
)

internal class ObjectDraft(var offset: Int, val spec: ObjectSpec, var placement: RichPlacement, val document: Int)

internal class CellDraft(val block: Int, val colSpan: Int, val rowSpan: Int, val header: Boolean)

internal class TableDraft(var firstBlock: Int, var lastBlock: Int, val rows: List<List<CellDraft>>, val linear: Boolean)

/** A link as the markup wrote it: a place in a spine document ([fragment] null for its start), or an address. */
internal class PendingLink(val document: Int, val fragment: String?, val url: String?)

/** Something to place at a position of the line being built. */
internal sealed interface LinePoint {
    val index: Int

    class ObjectAt(override val index: Int, val spec: ObjectSpec) : LinePoint

    class AnchorAt(override val index: Int, val key: String) : LinePoint
}

internal const val OBJECT_CHARACTER: Char = '￼'

/**
 * The state of a rich reading of a whole book, and what the emitter reports of each line it writes
 * (docs/architecture/0010 section 3.3). The spine documents are read one after another by
 * [RichDocumentSink]s that share it: the text, blocks, spans and objects accumulate here.
 */
internal class RichBookBuilder(
    val limits: RichExtractionLimits,
    val checkpoint: () -> Unit,
    /** Given the text of the book as it is written, in pieces (a book too large to hold); null when [HtmlTextEmitter.finish] gives it. */
    spill: ((String) -> Unit)? = null,
) : EmittedLineListener {
    val emitter = HtmlTextEmitter(limits.maxTextChars, this, spill, maxLineChars = limits.maxLineChars)
    /** The blocks since the last [releaseDocument] (all of them for a book held whole); [blockBase] come before. */
    val blocks = ArrayList<BlockDraft>()
    val spans = ArrayList<SpanDraft>()
    val objects = ArrayList<ObjectDraft>()
    val marks = ArrayList<RichMark>()
    val tables = ArrayList<TableDraft>()
    private var blockBase = 0
    private var objectBase = 0
    private var lastMark: RichMark? = null

    /** The index of the next block among those of the whole book. */
    val blockCount: Int get() = blockBase + blocks.size

    /** The block at [index] among those of the whole book, which has to be one of the document being read. */
    fun blockAt(index: Int): BlockDraft = blocks[index - blockBase]

    /** The objects of the whole book so far. */
    val objectCount: Int get() = objectBase + objects.size

    /**
     * Forgets the blocks, spans, objects, marks and tables of the document just read, which the caller has taken; what links one
     * document to the next (the text, the anchors, the links, an anchor waiting for a line) stays.
     */
    fun releaseDocument() {
        blockBase += blocks.size
        objectBase += objects.size
        blocks.clear()
        spans.clear()
        objects.clear()
        marks.clear()
        tables.clear()
    }
    val anchorOffsets = HashMap<String, Int>()
    val pendingLinks = ArrayList<PendingLink>()
    private val linkIndexByKey = HashMap<String, Int>()
    val degradations = LinkedHashSet<RichDegradation>()
    var restoredTags: Int = 0

    val openSpans = ArrayList<OpenSpan>()
    private val closedSpans = ArrayList<ClosedSpan>()
    private val linePoints = ArrayList<LinePoint>()
    private val carriedAnchors = ArrayList<String>()
    var document: RichDocumentSink? = null

    /** Whether the line being built has room for another object (the objects limit); false counts a degradation. */
    fun canAddObject(): Boolean {
        val room = objectCount + linePoints.count { it is LinePoint.ObjectAt } < limits.maxObjects
        if (!room) degradations += RichDegradation.OBJECTS_DROPPED
        return room
    }

    fun addMark(kind: RichMarkKind) {
        val offset = emitter.length
        if (lastMark?.let { it.offset == offset && it.kind == kind } != true) {
            marks += RichMark(offset, kind).also { lastMark = it }
        }
    }

    fun addLinePoint(point: LinePoint) {
        if (point is LinePoint.AnchorAt && anchorOffsets.size + linePoints.size + carriedAnchors.size >= limits.maxAnchors) {
            degradations += RichDegradation.ANCHORS_DROPPED
            return
        }
        linePoints += point
    }

    fun openSpan(spec: SpanSpec): OpenSpan = OpenSpan(emitter.bufferLength, spec).also { openSpans += it }

    fun closeSpan(span: OpenSpan) {
        if (openSpans.remove(span)) closedSpans += ClosedSpan(span.startIndex, emitter.bufferLength, span.spec)
    }

    fun closeFrameSpans(spans: List<OpenSpan>) = spans.forEach(::closeSpan)

    /** Drops [span] without writing it. */
    fun discardSpan(span: OpenSpan) {
        openSpans.remove(span)
    }

    /** Closes [span] with another [spec] (a ruby base that has found its reading). */
    fun closeSpanAs(span: OpenSpan, spec: SpanSpec) {
        if (openSpans.remove(span)) closedSpans += ClosedSpan(span.startIndex, emitter.bufferLength, spec)
    }

    fun addClosedSpan(startIndex: Int, endIndex: Int, spec: SpanSpec) {
        closedSpans += ClosedSpan(startIndex, endIndex, spec)
    }

    /** The index of [link] among the links of the book; -1 when the book has as many as it may. */
    fun linkIndex(link: PendingLink): Int {
        val key = "${link.document}#${link.fragment.orEmpty()}|${link.url.orEmpty()}"
        val known = linkIndexByKey[key]
        return when {
            known != null -> known
            pendingLinks.size >= limits.maxLinks -> {
                degradations += RichDegradation.ANCHORS_DROPPED
                -1
            }
            else -> {
                pendingLinks += link
                linkIndexByKey[key] = pendingLinks.lastIndex
                pendingLinks.lastIndex
            }
        }
    }

    // ---- What the emitter writes ----

    override fun lineWritten(start: Int, map: LineMap, insertedOnly: Boolean, onlyObjectCharacter: Boolean, significantChars: Int) {
        val sink = checkNotNull(document) { "A line was written outside a document" }
        if (blocks.size >= limits.maxBlocks) throw RichExtractionTooLarge()
        carriedAnchors.forEach { anchorOffsets[it] = start }
        carriedAnchors.clear()
        val onlyObject = onlyObjectCharacter && linePoints.count { it is LinePoint.ObjectAt } == 1
        blocks += sink.blockFor(start, start + map.length, onlyObject)
        sink.noteLine(significantChars, insertedOnly)
        for (point in linePoints) {
            val offset = start + map.at(point.index.coerceAtMost(map.bufferLength))
            when (point) {
                is LinePoint.ObjectAt -> objects += ObjectDraft(
                    offset,
                    point.spec,
                    placementOf(point.spec, onlyObject),
                    sink.documentIndex,
                )
                is LinePoint.AnchorAt -> anchorOffsets[point.key] = offset
            }
        }
        clipSpans(start, map)
        linePoints.clear()
    }

    override fun lineDropped(bufferLength: Int, offset: Int) {
        for (point in linePoints) if (point is LinePoint.AnchorAt) carriedAnchors += point.key
        linePoints.clear()
        closedSpans.clear()
        openSpans.forEach { it.startIndex = 0 }
    }

    private fun placementOf(spec: ObjectSpec, alone: Boolean): RichPlacement = when {
        !alone || spec.heightInEm -> RichPlacement.INLINE
        else -> RichPlacement.BLOCK
    }

    /** Writes the spans of the line just emitted, closed ones and those still open, and lets the open ones go on. */
    private fun clipSpans(start: Int, map: LineMap) {
        fun add(startIndex: Int, endIndex: Int, spec: SpanSpec) {
            val from = start + map.at(startIndex.coerceIn(0, map.bufferLength))
            val to = start + map.at(endIndex.coerceIn(0, map.bufferLength))
            if (to > from && to <= start + map.length) addSpan(SpanDraft(from, to, spec))
        }
        closedSpans.forEach { add(it.startIndex, it.endIndex, it.spec) }
        closedSpans.clear()
        for (span in openSpans) {
            // A ruby base with no reading yet is not a span.
            if (!(span.spec.kind == RichSpanKind.RUBY && span.spec.text == null)) add(span.startIndex, map.bufferLength, span.spec)
            span.startIndex = 0
        }
    }

    private fun addSpan(span: SpanDraft) {
        if (spans.size >= limits.maxSpans) {
            degradations += RichDegradation.SPANS_DROPPED
        } else {
            spans += span
        }
    }

    /** What is left of the line buffer after the last line: anchors waiting for a line go to the end of the text. */
    fun finishAnchors() {
        carriedAnchors.forEach { anchorOffsets[it] = emitter.length }
        carriedAnchors.clear()
    }
}

/** What the rich reading gave up to stay within its limits; reported to the importer. */
public enum class RichDegradation {
    /** Spans past the limit were left out: the text is drawn with less emphasis. */
    SPANS_DROPPED,

    /** Pictures past the limit were left out of the text. */
    OBJECTS_DROPPED,

    /** Anchors (link and note targets) past the limit were left out. */
    ANCHORS_DROPPED,
}

/** The book has more blocks than the rich reading builds. */
internal class RichExtractionTooLarge : RuntimeException("The rich reading would need too many blocks")
