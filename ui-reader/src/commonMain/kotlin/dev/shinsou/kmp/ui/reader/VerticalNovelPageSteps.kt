package dev.shinsou.kmp.ui.reader

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import dev.shinsou.kmp.domain.content.RichBlock
import dev.shinsou.kmp.domain.content.RichBlockKind
import dev.shinsou.kmp.domain.content.RichMarkKind
import dev.shinsou.kmp.domain.content.RichObjectKind
import dev.shinsou.kmp.domain.content.RichSpanKind

/** A column to put on a page, with the room it asks for before it and after it, and whether it has to begin a page. */
internal class FeedColumn(val column: VerticalColumn, val gapBeforePx: Int, val gapAfterPx: Int, val breakBefore: Boolean)

/** The columns of a vertical text one after the other, as pages ask for them; each is built when the one before it is used up. */
internal abstract class VerticalColumnFeed {
    private val queue = ArrayDeque<FeedColumn>()
    private var exhausted = false

    /** Adds the columns of what comes next to [push]; false when nothing is left. */
    protected abstract fun refill(): Boolean

    protected fun push(item: FeedColumn) {
        queue.addLast(item)
    }

    fun peek(): FeedColumn? {
        while (queue.isEmpty() && !exhausted) {
            if (!refill()) exhausted = true
        }
        return queue.firstOrNull()
    }

    fun pop(): FeedColumn = queue.removeFirst()

    fun hasMore(): Boolean = peek() != null
}

/**
 * Fills pages with columns from a feed (docs/architecture/0010 section 3.12.4): from the right edge towards the left, a column at a time,
 * until the next does not fit. Every column is on exactly one page, so every character is.
 */
internal class VerticalPageAssembler(private val widthPx: Int, private val heightPx: Int) {
    fun assemble(feed: VerticalColumnFeed): NovelVisualPage.Vertical? {
        val placed = ArrayList<VerticalColumn>()
        var x = widthPx
        var previousAfter = 0
        var next = feed.peek()
        while (next != null) {
            val gap = if (placed.isEmpty()) 0 else maxOf(previousAfter, next.gapBeforePx)
            val fits = placed.isEmpty() || !next.breakBefore && gap + next.column.pitch <= x
            if (!fits) break
            feed.pop()
            val right = x - gap
            placed += next.column.placedAt(right)
            x = right - next.column.pitch
            previousAfter = next.gapAfterPx
            next = feed.peek()
        }
        if (placed.isEmpty()) return null
        return NovelVisualPage.Vertical(placed, widthPx, heightPx, placed.first().sourceStart, placed.last().sourceEnd)
    }
}

/** What [VerticalFlow] makes of the paragraphs as a stream of columns: the room before is on the first, the room after on the last. */
private fun VerticalColumnFeed.pushParagraph(columns: ParagraphColumns, breakBefore: Boolean, push: (FeedColumn) -> Unit) {
    columns.columns.forEachIndexed { position, column ->
        push(
            FeedColumn(
                column,
                gapBeforePx = if (position == 0) columns.gapBeforePx else 0,
                gapAfterPx = if (position == columns.columns.lastIndex) columns.gapAfterPx else 0,
                breakBefore = breakBefore && position == 0,
            ),
        )
    }
}

/**
 * The columns of the part [regionStart] to [regionEnd] of a text with a layout: its paragraph blocks set vertically, its rules as
 * vertical lines, a forced page break as the next column beginning a page.
 */
internal class VerticalRichFeed(
    private val text: String,
    private val index: RichLayoutIndex,
    private val regionStart: Int,
    private val regionEnd: Int,
    private val flow: VerticalFlow,
    /** Marks at the very end of the region belong to it only when the region ends the text. */
    private val endsText: Boolean,
) : VerticalColumnFeed() {
    private var blockCursor = index.firstBlockEndingAfter(regionStart)
    private var markCursor = index.firstMarkAtOrAfter(regionStart)
    private var breakPending = false

    override fun refill(): Boolean {
        val block = nextBlock()
        takeMarks(block?.start ?: regionEnd, atEnd = block == null)
        if (block == null) return false
        val position = blockCursor
        blockCursor++
        val columns = flow.columnsOf(paragraphOf(position, block))
        if (columns.columns.isNotEmpty()) {
            val breakBefore = breakPending
            breakPending = false
            pushParagraph(columns, breakBefore) { push(it) }
        }
        return true
    }

    private fun nextBlock(): RichBlock? {
        while (blockCursor < index.blocks.size && index.blocks[blockCursor].end <= regionStart) blockCursor++
        return index.blocks.getOrNull(blockCursor)?.takeIf { it.start < regionEnd }
    }

    private fun takeMarks(limit: Int, atEnd: Boolean) {
        while (markCursor < index.marks.size) {
            val mark = index.marks[markCursor]
            // A mark at the start of a block is before it; one at the end of the region is the region's only when the text ends there.
            val inside = mark.offset < limit || mark.offset == limit && (!atEnd || endsText)
            if (!inside) return
            markCursor++
            when (mark.kind) {
                RichMarkKind.PAGE_BREAK -> breakPending = true
                RichMarkKind.RULE -> {
                    val breakBefore = breakPending
                    breakPending = false
                    push(FeedColumn(flow.ruleColumn(mark.offset), 0, 0, breakBefore))
                }
            }
        }
    }

    private fun paragraphOf(position: Int, block: RichBlock): VerticalParagraph {
        val spans = index.spansOf(position).map { spanIndex ->
            val span = index.layout.spans[spanIndex]
            VerticalSpan(span.start, span.end, span.kind, span.text, span.emphasis, span.filled, span.scaleSteps)
        }.filter { it.kind != RichSpanKind.CODE }
        return VerticalParagraph(
            text = text,
            from = maxOf(block.start, regionStart),
            to = minOf(block.end, regionEnd),
            sourceOf = { it },
            sizeScale = richBlockScale(block),
            bold = block.kind == RichBlockKind.HEADING || block.bold,
            italic = block.italic,
            align = block.align,
            firstIndentEm = block.indentSteps * HALF_EM,
            blockIndentEm = richIndentEm(block),
            spaceBeforeEm = richSpaceBeforeEm(block),
            spaceAfterEm = richSpaceAfterEm(block),
            spans = spans,
            marker = if (block.kind == RichBlockKind.LIST_ITEM) richListMarker(block) else null,
            quoted = block.kind == RichBlockKind.QUOTE,
            imageAt = { offset -> index.objectAt(offset)?.takeIf { it.kind == RichObjectKind.IMAGE }?.imageIndex ?: -1 },
            imagePixels = { offset -> index.objectAt(offset)?.let { it.widthPx.toLong() * it.heightPx } ?: 0L },
        )
    }

    private companion object {
        const val HALF_EM = 0.5f
    }
}

/** The columns of the lines of one text segment of a text with no layout: [shown] is what the segment is shown as. */
internal class VerticalPlainFeed(
    private val shown: NovelDisplayText,
    private val sourceBase: Int,
    private val flow: VerticalFlow,
) : VerticalColumnFeed() {
    private var lineStart = 0

    override fun refill(): Boolean {
        val text = shown.value
        while (lineStart < text.length) {
            val end = text.indexOf('\n', lineStart).let { if (it < 0) text.length else it }
            val from = lineStart
            lineStart = end + 1
            val columns = if (end > from) {
                flow.columnsOf(VerticalParagraph(text = text, from = from, to = end, sourceOf = { sourceBase + shown.sourceOffsets[it] }))
            } else {
                null
            }
            if (columns != null && columns.columns.isNotEmpty()) {
                pushParagraph(columns, breakBefore = false) { push(it) }
                return true
            }
        }
        return false
    }
}

/** Pages laid out as the vertical engine makes them: the pages of [laidOut], each ending where the next one starts. */
internal abstract class VerticalPageSteps : NovelPageSteps {
    protected val laidOut = ArrayList<NovelVisualPage>()

    override val pages: List<NovelVisualPage> get() = laidOut

    protected fun add(page: NovelVisualPage) {
        closeLastPageAt(page.sourceStartUtf16)
        laidOut += page
    }

    protected fun closeLastPageAt(end: Int) {
        val last = laidOut.lastOrNull() ?: return
        laidOut[laidOut.lastIndex] = last.endingAt(maxOf(end, last.sourceStartUtf16))
    }
}

private fun NovelVisualPage.endingAt(end: Int): NovelVisualPage = when (this) {
    is NovelVisualPage.Text -> copy(sourceEndUtf16 = end)
    is NovelVisualPage.Image -> copy(sourceEndUtf16 = end)
    is NovelVisualPage.Rich -> copy(sourceEndUtf16 = end)
    is NovelVisualPage.Vertical -> copy(sourceEndUtf16 = end)
    is NovelVisualPage.Pending -> this
}

/** The measures of the vertical engine for a page of [widthPx] by [heightPx], where a run of turned letters is as wide as [measurer] says. */
@Suppress("LongParameterList") // The text measuring, the style and the density it is done in, and the page's measures.
internal fun verticalMetricsOf(
    measurer: TextMeasurer,
    textStyle: TextStyle,
    emPx: Float,
    lineHeightMultiplier: Float,
    widthPx: Int,
    heightPx: Int,
    density: androidx.compose.ui.unit.Density,
    strategy: VerticalPunctuationStrategy = VERTICAL_PUNCTUATION_STRATEGY,
): VerticalMetrics = VerticalMetrics(
    emPx = emPx,
    lineHeightMultiplier = lineHeightMultiplier,
    pageWidthPx = widthPx,
    pageHeightPx = heightPx,
    strategy = strategy,
    runWidth = { run, sizePx, bold, italic ->
        val style = textStyle.copy(
            fontSize = with(density) { sizePx.toFloat().toSp() },
            lineHeight = androidx.compose.ui.unit.TextUnit.Unspecified,
            letterSpacing = androidx.compose.ui.unit.TextUnit.Unspecified,
            fontWeight = if (bold) FontWeight.Bold else textStyle.fontWeight,
            fontStyle = if (italic) FontStyle.Italic else textStyle.fontStyle,
        )
        measurer.measure(
            text = run,
            style = style,
            overflow = TextOverflow.Clip,
            softWrap = false,
            maxLines = 1,
            constraints = Constraints(),
        ).size.width
    },
)

/**
 * How the marks with a vertical shape are drawn on every platform: the presentation forms of Unicode (U+FE10 to U+FE44), and a mark
 * that has none is turned. See docs/architecture/0010 section 6.1 for how this was chosen over the font's `vert` feature and over
 * moving and turning every mark.
 */
internal val VERTICAL_PUNCTUATION_STRATEGY: VerticalPunctuationStrategy = VerticalPunctuationStrategy.PRESENTATION_FORMS

/** Pages of a text with a layout, set vertically (docs/architecture/0010 section 3.12.4). */
internal class VerticalRichPageSteps(
    private val text: String,
    private val index: RichLayoutIndex,
    private val sectionStart: Int,
    private val sectionEnd: Int,
    private val horizontal: RichPageGeometry,
    metrics: VerticalMetrics,
) : VerticalPageSteps() {
    private class Region(val start: Int, val end: Int, val horizontal: Boolean)

    private val flow = VerticalFlow(metrics)
    private val assembler = VerticalPageAssembler(metrics.pageWidthPx, metrics.pageHeightPx)
    private val regions: List<Region> by lazy { regionsOf() }
    private var regionCursor = 0
    private var feed: VerticalRichFeed? = null
    private var regionPages = 0

    override fun step(): Boolean {
        var added = false
        while (!added && regionCursor < regions.size) {
            val region = regions[regionCursor]
            added = if (region.horizontal) stepHorizontal(region) else stepVertical(region)
        }
        return finishedOrMore()
    }

    /** Lays out the horizontal [region] whole; true when that made pages. */
    private fun stepHorizontal(region: Region): Boolean {
        val added = layOutHorizontal(region)
        regionCursor++
        return added > 0
    }

    /** Lays out the next vertical page of [region]; false when it had no more (the region is then done). */
    private fun stepVertical(region: Region): Boolean {
        val current = feed ?: VerticalRichFeed(text, index, region.start, region.end, flow, endsText = region.end == text.length)
            .also { feed = it }
        val page = assembler.assemble(current)
        if (page == null) {
            endRegion()
            return false
        }
        add(if (regionPages == 0) page.copy(sourceStartUtf16 = region.start) else page)
        regionPages++
        if (!current.hasMore()) endRegion()
        return true
    }

    private fun endRegion() {
        feed = null
        regionCursor++
        regionPages = 0
    }

    private fun finishedOrMore(): Boolean {
        val more = regionCursor < regions.size
        if (!more) closeLastPageAt(sectionEnd)
        return more
    }

    /** Lays out [region] as horizontal pages, all at once (a table, a picture, a block of code), and returns how many pages that is. */
    private fun layOutHorizontal(region: Region): Int {
        val steps = RichNovelPageSteps(text, index, region.start, region.end, horizontal)
        steps.stepToTheEnd()
        steps.pages.forEach { add(it) }
        return steps.pages.size
    }

    /** The parts of the section that are set vertically and those that are set horizontally (tables, code, pictures), in order, tiling it. */
    private fun regionsOf(): List<Region> {
        val horizontalBlocks = BooleanArray(index.blocks.size)
        index.blocks.forEachIndexed { position, block ->
            horizontalBlocks[position] = block.horizontalInVertical ||
                block.kind == RichBlockKind.PRE || block.kind == RichBlockKind.OBJECT || block.kind == RichBlockKind.TABLE_CELL
        }
        val found = ArrayList<Region>()
        var current: Boolean? = null
        var start = sectionStart
        var position = index.firstBlockEndingAfter(sectionStart)
        while (position < index.blocks.size && index.blocks[position].start < sectionEnd) {
            val isHorizontal = horizontalBlocks[position]
            if (current == null) {
                current = isHorizontal
            } else if (isHorizontal != current) {
                val boundary = index.blocks[position].start
                found += Region(start, boundary, current)
                start = boundary
                current = isHorizontal
            }
            position++
        }
        if (current != null) found += Region(start, sectionEnd, current)
        return found
    }
}

/** Pages of a text with no layout (a text file, an online novel), set vertically: its lines are the paragraphs, a picture a page. */
internal class VerticalPlainPageSteps(
    private val source: String,
    private val sourceOffset: Int,
    metrics: VerticalMetrics,
) : VerticalPageSteps() {
    private val flow = VerticalFlow(metrics)
    private val assembler = VerticalPageAssembler(metrics.pageWidthPx, metrics.pageHeightPx)
    private val segments: List<NovelReaderSegment> by lazy { parseNovelReaderSegments(source) }
    private var segmentIndex = 0
    private var feed: VerticalPlainFeed? = null

    override fun step(): Boolean {
        var added = false
        while (!added && segmentIndex < segments.size) {
            added = when (val segment = segments[segmentIndex]) {
                is NovelReaderSegment.Image -> {
                    add(
                        NovelVisualPage.Image(
                            segment.url, segment.alt, sourceOffset + segment.sourceStartUtf16, sourceOffset + segment.sourceEndUtf16,
                        ),
                    )
                    segmentIndex++
                    true
                }
                is NovelReaderSegment.Text -> stepText(segment)
            }
        }
        return finishedOrMore()
    }

    /** Lays out the next page of the text [segment]; false when it had no more (the segment is then done). */
    private fun stepText(segment: NovelReaderSegment.Text): Boolean {
        val current = feed ?: VerticalPlainFeed(sanitizeNovelDisplayText(segment.value), sourceOffset + segment.sourceStartUtf16, flow)
            .also { feed = it }
        val page = assembler.assemble(current)
        if (page == null) {
            feed = null
            segmentIndex++
            return false
        }
        add(if (laidOut.isEmpty()) page.copy(sourceStartUtf16 = sourceOffset) else page)
        if (!current.hasMore()) {
            feed = null
            segmentIndex++
        }
        return true
    }

    private fun finishedOrMore(): Boolean {
        val more = segmentIndex < segments.size
        if (!more) closeLastPageAt(sourceOffset + source.length)
        return more
    }
}

/** The whole of [text] set vertically at once: what a text short enough to lay out in one go gets. */
internal fun paginateVerticalRich(
    text: String,
    index: RichLayoutIndex,
    horizontal: RichPageGeometry,
    metrics: VerticalMetrics,
): List<NovelVisualPage> {
    val steps = VerticalRichPageSteps(text, index, 0, text.length, horizontal, metrics)
    steps.stepToTheEnd()
    return steps.pages.ifEmpty { listOf(NovelVisualPage.Text(NOVEL_EMPTY_TEXT_PAGE, 0, text.length)) }
}

internal fun paginateVerticalPlain(source: String, metrics: VerticalMetrics): List<NovelVisualPage> {
    val steps = VerticalPlainPageSteps(source, 0, metrics)
    steps.stepToTheEnd()
    return steps.pages.ifEmpty { listOf(NovelVisualPage.Text(NOVEL_EMPTY_TEXT_PAGE, 0, source.length)) }
}

// ---- hit tests and rectangles (docs/architecture/0010 section 3.12.7) ----

/** The offset of the text of the character at [x], [y] of the page; null where there is none. */
internal fun NovelVisualPage.Vertical.offsetAt(x: Float, y: Float): Int? {
    var low = 0
    var high = columns.size
    // Columns are from right to left: the first whose left edge is at or left of x.
    while (low < high) {
        val middle = (low + high) ushr 1
        val column = columns[middle]
        if (column.xRight - column.pitch <= x) high = middle else low = middle + 1
    }
    val column = columns.getOrNull(low)?.takeIf { x <= it.xRight && !it.rule }
    return column?.glyphAt(y)?.takeIf { y < it.y + it.advance }?.sourceStart
}

/** The last glyph of the column that begins at or above [y]; null when [y] is above the first. */
private fun VerticalColumn.glyphAt(y: Float): VerticalGlyph? {
    var first = 0
    var last = glyphs.size
    while (first < last) {
        val middle = (first + last) ushr 1
        if (glyphs[middle].y <= y) first = middle + 1 else last = middle
    }
    return glyphs.getOrNull(first - 1)
}

/** The rectangles of the characters of [start] to [end] on the page, one for each column they are in (the stretch of the column). */
internal fun NovelVisualPage.Vertical.rectsFor(start: Int, end: Int): List<Rect> = columns.mapNotNull { column ->
    val inside = column.glyphs.filter { it.sourceStart >= start && it.sourceEnd <= end && it.sourceEnd > it.sourceStart }
    if (inside.isEmpty()) {
        null
    } else {
        Rect(
            left = (column.xRight - column.pitch).toFloat(),
            top = inside.first().y.toFloat(),
            right = column.xRight.toFloat(),
            bottom = (inside.last().y + inside.last().advance).toFloat(),
        )
    }
}
