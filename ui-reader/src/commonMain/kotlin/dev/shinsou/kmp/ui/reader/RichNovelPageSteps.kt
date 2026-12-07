package dev.shinsou.kmp.ui.reader

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import dev.shinsou.kmp.domain.content.RichBlock
import dev.shinsou.kmp.domain.content.RichBlockKind
import dev.shinsou.kmp.domain.content.RichMarkKind
import dev.shinsou.kmp.domain.content.RichObject
import dev.shinsou.kmp.domain.content.RichObjectKind
import dev.shinsou.kmp.domain.content.RichPlacement
import dev.shinsou.kmp.domain.content.RichTable
import kotlin.math.min

/** How big a picture is drawn on a page, and whether it takes the whole page. */
internal class RichPictureSize(val widthPx: Int, val heightPx: Int, val fullPage: Boolean)

/** A picture of a block taller than this share of the page takes the whole page (docs/architecture/0010 section 3.6). */
private const val FULL_PAGE_SHARE = 0.6f

/** The height, in ems, of the box that stands for a drawing or a media the reader cannot show. */
private const val PLACEHOLDER_EM = 5f

private const val RULE_EM = 1f

/** The room around a table, in ems. */
private const val TABLE_GAP_EM = 0.5f

/** Text measured in one go for finding a page end: grown while all of it fits a page. */
private const val FIRST_REACH_CHARS = 1_200

/**
 * The size [obj] is drawn at on a page whose column is [columnPx] wide and [pageHeightPx] high, where one pixel of the
 * picture is [density] pixels of the screen (docs/architecture/0010 section 3.6): a plate, or one that would be over
 * [FULL_PAGE_SHARE] of the page, is fitted to the page, larger than it is if need be; a picture between the lines is
 * its own size, or the column's width where that is less. A picture of no known size is taken to be 4:3.
 */
internal fun richPictureSize(obj: RichObject, columnPx: Int, pageHeightPx: Int, density: Float): RichPictureSize {
    val known = obj.widthPx > 0 && obj.heightPx > 0
    val naturalWidth = if (known) obj.widthPx * density else columnPx.toFloat()
    val naturalHeight = if (known) obj.heightPx * density else columnPx * UNKNOWN_ASPECT
    val fit = minOf(columnPx / naturalWidth, pageHeightPx / naturalHeight)
    val scaled = minOf(1f, columnPx / naturalWidth)
    val takesPage = obj.placement == RichPlacement.PAGE || naturalHeight * scaled > pageHeightPx * FULL_PAGE_SHARE
    val scale = if (takesPage) fit else scaled
    return RichPictureSize(
        widthPx = (naturalWidth * scale).toInt().coerceIn(1, columnPx),
        heightPx = (naturalHeight * scale).toInt().coerceIn(1, pageHeightPx),
        fullPage = takesPage,
    )
}

private const val UNKNOWN_ASPECT = 0.75f

/**
 * Lays the blocks of a rich text out in pages, a page at a time (docs/architecture/0010 section 3.6): the lines of a block
 * go on as many pages as they need, a picture goes where it fits or on a page of its own, and the text between the blocks
 * belongs to the page before them. The pages of the section [sectionStart] to [sectionEnd] of [text] cover it, each ending
 * where the next one starts. Text is measured with the reader's own [TextMeasurer][geometry] and drawn by [RichNovelPage]
 * with the same style and width, so what is measured is what is drawn.
 */
internal class RichNovelPageSteps(
    private val text: String,
    private val index: RichLayoutIndex,
    private val sectionStart: Int,
    private val sectionEnd: Int,
    private val geometry: RichPageGeometry,
) : NovelPageSteps {
    private val laidOut = ArrayList<NovelVisualPage>()
    private var blockCursor = index.firstBlockEndingAfter(sectionStart)
    private var fragmentFrom = -1
    private var markCursor = index.firstMarkAtOrAfter(sectionStart)
    private var finished = false
    private var reach = FIRST_REACH_CHARS

    /** The tables measured so far for this page geometry, by the block of their first cell, and the row of the one being laid out. */
    private val tablePlans = HashMap<Int, RichTablePlan>()
    private var tableRow = 0

    /** Where the strip being laid out stops: how many pixels of its long edge the pages so far have taken. */
    private var stripCursor = 0

    override val pages: List<NovelVisualPage> get() = laidOut

    override fun step(): Boolean {
        if (finished) return false
        val before = Triple(blockCursor, fragmentFrom, markCursor)
        val builder = PageBuilder()
        builder.fill()
        if (builder.items.isNotEmpty()) {
            val start = if (laidOut.isEmpty()) sectionStart else builder.firstStart
            closeLastPageAt(start)
            laidOut += NovelVisualPage.Rich(builder.items, builder.fullPage, start, builder.lastEnd)
        }
        // Nothing was consumed: stop rather than loop.
        finished = !hasMore() || (builder.items.isEmpty() && before == Triple(blockCursor, fragmentFrom, markCursor))
        if (finished) closeLastPageAt(sectionEnd)
        return !finished
    }

    private fun closeLastPageAt(end: Int) {
        val last = laidOut.lastOrNull() as? NovelVisualPage.Rich ?: return
        laidOut[laidOut.lastIndex] = last.copy(sourceEndUtf16 = maxOf(end, last.sourceStartUtf16))
    }

    private fun hasMore(): Boolean = nextBlock() != null || markCursor < index.marks.size && markInSection(index.marks[markCursor].offset, sectionEnd, atEnd = true)

    private fun markInSection(offset: Int, limit: Int, atEnd: Boolean): Boolean =
        offset < limit || offset == limit && (!atEnd || sectionEnd == text.length)

    /** The part of the next block that is still to be laid out and lies in the section; null when there is none. */
    @Suppress("ReturnCount") // Blocks that lie outside the section are passed over, and the first past it ends the search.
    private fun nextBlock(): PendingBlock? {
        while (blockCursor < index.blocks.size) {
            val block = index.blocks[blockCursor]
            if (block.start >= sectionEnd) return null
            val from = maxOf(block.start, sectionStart, fragmentFrom)
            val to = min(block.end, sectionEnd)
            if (to > from) return PendingBlock(blockCursor, from, to)
            blockCursor++
            fragmentFrom = -1
        }
        return null
    }

    private class PendingBlock(val index: Int, val from: Int, val to: Int)

    private fun consume(block: PendingBlock) {
        if (blockCursor == block.index) {
            blockCursor++
            fragmentFrom = -1
        }
    }

    private fun measure(text: AnnotatedString, placeholders: List<AnnotatedString.Range<Placeholder>>, style: TextStyle, widthPx: Int): TextLayoutResult =
        geometry.base.textMeasurer.measure(
            text = text,
            style = style,
            overflow = TextOverflow.Clip,
            softWrap = true,
            placeholders = placeholders,
            constraints = Constraints(maxWidth = widthPx),
        )

    /** Whether [table] lies wholly in the section: one that does not is laid out as the lines of its cells. */
    private fun tableInSection(table: RichTable): Boolean =
        index.blocks[table.firstBlock].start >= sectionStart && index.blocks[table.lastBlock].end <= sectionEnd

    /** One page being filled: what it holds so far, how much of its height that takes, and where it begins and ends in the text. */
    private inner class PageBuilder {
        val items = ArrayList<RichPageItem>()
        var firstStart = sectionStart
        var lastEnd = sectionStart
        var fullPage = false
        private var used = 0
        private var previousAfter = 0

        fun fill() {
            while (true) {
                val block = nextBlock()
                if (!consumeMarks(block?.from ?: sectionEnd, block == null)) return
                if (block == null || !place(block)) return
            }
        }

        /** Takes the marks before [limit]: a rule is drawn, a page break ends the page. False when the page is over. */
        @Suppress("ReturnCount") // The page is over at the first mark that ends it, and the marks after the limit are left.
        private fun consumeMarks(limit: Int, atEnd: Boolean): Boolean {
            while (markCursor < index.marks.size) {
                val mark = index.marks[markCursor]
                if (!markInSection(mark.offset, limit, atEnd)) return true
                when (mark.kind) {
                    RichMarkKind.PAGE_BREAK -> {
                        markCursor++
                        if (items.isNotEmpty()) return false
                    }
                    RichMarkKind.RULE -> {
                        val height = geometry.px(RULE_EM)
                        if (items.isNotEmpty() && used + height > geometry.pageHeightPx) return false
                        begin(mark.offset)
                        items += RichPageItem.Rule(height, gapBeforePx = 0)
                        used += height
                        previousAfter = 0
                        markCursor++
                    }
                }
            }
            return true
        }

        private fun begin(offset: Int) {
            if (items.isEmpty()) firstStart = offset
        }

        private fun gapBefore(block: RichBlock): Int =
            if (items.isEmpty()) 0 else maxOf(previousAfter, geometry.px(richSpaceBeforeEm(block)))

        /** Lays out the block's part [pending]; false when the page is over (full, or a picture comes that has to start one). */
        private fun place(pending: PendingBlock): Boolean {
            val block = index.blocks[pending.index]
            val table = index.tableStartingAt(pending.index)?.takeIf { pending.from == block.start && tableInSection(it) }
            if (table != null) return placeTable(table)
            val obj = if (block.kind == RichBlockKind.OBJECT && pending.from == block.start) index.objectAt(block.start) else null
            return if (obj != null) placeObject(pending, block, obj) else placeText(pending, block)
        }

        /**
         * Lays out rows of [table] on this page, from the row the last page stopped at: its heading repeated first on a page that
         * goes on with it. A table whose first row does not fit what is left of the page starts the next one. False when the
         * page is over (the table goes on, or is done and the page is full).
         */
        @Suppress("ReturnCount", "CyclomaticComplexMethod") // The row that does not fit ends the page, which is also how a table that is too tall starts one.
        private fun placeTable(table: RichTable): Boolean {
            val plan = tablePlans.getOrPut(table.firstBlock) { planRichTable(text, index, table, geometry) }
            if (plan.rows.isEmpty()) {
                finishTable(table)
                return true
            }
            val gap = if (items.isEmpty()) 0 else maxOf(previousAfter, geometry.px(TABLE_GAP_EM))
            val repeated = if (tableRow >= plan.headerRows && tableRow > 0) plan.rows.take(plan.headerRows) else emptyList()
            var height = repeated.sumOf { it.heightPx }
            val available = geometry.pageHeightPx - used - gap
            val fresh = ArrayList<RichTableRowLayout>()
            var row = tableRow
            while (row < plan.rows.size) {
                val next = plan.rows[row]
                if (height + next.heightPx > available && (fresh.isNotEmpty() || items.isNotEmpty())) break
                fresh += next
                height += next.heightPx
                row++
            }
            if (fresh.isEmpty()) return false
            begin(fresh.first().sourceStart)
            items += RichPageItem.Table(plan, repeated + fresh, repeated.size, gap)
            used += gap + height
            previousAfter = geometry.px(TABLE_GAP_EM)
            lastEnd = maxOf(lastEnd, fresh.last().sourceEnd)
            tableRow = row
            if (row < plan.rows.size) return false
            finishTable(table)
            return true
        }

        private fun finishTable(table: RichTable) {
            blockCursor = table.lastBlock + 1
            fragmentFrom = -1
            tableRow = 0
        }

        @Suppress("ReturnCount") // A strip is laid out by its own steps; a picture that does not fit ends the page.
        private fun placeObject(pending: PendingBlock, block: RichBlock, obj: RichObject): Boolean {
            val gap = gapBefore(block)
            val strip = if (obj.kind == RichObjectKind.IMAGE) richStripPlan(obj.widthPx, obj.heightPx, geometry.columnPx, geometry.pageHeightPx) else null
            if (strip != null) return placeStrip(pending, block, obj, strip, gap)
            val size = if (obj.kind == RichObjectKind.IMAGE) {
                richPictureSize(obj, geometry.columnPx, geometry.pageHeightPx, geometry.density.density)
            } else {
                RichPictureSize(geometry.columnPx, geometry.px(PLACEHOLDER_EM), fullPage = false)
            }
            // A plate has a page to itself; one between the lines goes where it fits.
            if (items.isNotEmpty() && (size.fullPage || used + gap + size.heightPx > geometry.pageHeightPx)) return false
            begin(pending.from)
            items += if (obj.kind == RichObjectKind.IMAGE) {
                RichPageItem.Picture(
                    imageIndex = obj.imageIndex,
                    widthPx = size.widthPx,
                    heightPx = size.heightPx,
                    slotHeightPx = if (size.fullPage) geometry.pageHeightPx else size.heightPx,
                    alt = obj.alt,
                    declaredPixels = obj.widthPx.toLong() * obj.heightPx,
                    gapBeforePx = gap,
                )
            } else {
                RichPageItem.Placeholder(obj.kind, size.heightPx, gap)
            }
            used += gap + size.heightPx
            previousAfter = geometry.px(richSpaceAfterEm(block))
            lastEnd = pending.to
            consume(pending)
            fullPage = size.fullPage
            return !size.fullPage
        }

        /**
         * Lays out slices of the strip [obj] from where the last page stopped (docs/architecture/0010 section 3.7): a strip starts a
         * page of its own, a slice takes what is left of it, and what is left of the strip goes on the next page. False when the
         * page is over; true when the strip is done and the page has room for more.
         */
        @Suppress("LongParameterList", "ReturnCount") // One strip on the page: where it is, what it is, how it is cut and the room before it.
        private fun placeStrip(pending: PendingBlock, block: RichBlock, obj: RichObject, strip: RichStripPlan, gap: Int): Boolean {
            if (items.isNotEmpty() && stripCursor == 0) return false
            var placed = false
            while (stripCursor < strip.length) {
                val slice = strip.sliceAt(stripCursor, geometry.pageHeightPx - used, geometry.pageHeightPx) ?: break
                begin(pending.from)
                items += RichPageItem.Picture(
                    imageIndex = obj.imageIndex,
                    widthPx = slice.widthPx,
                    heightPx = slice.heightPx,
                    slotHeightPx = slice.heightPx,
                    alt = obj.alt,
                    declaredPixels = obj.widthPx.toLong() * obj.heightPx,
                    gapBeforePx = if (placed) 0 else gap,
                    tile = slice.tile,
                )
                used += (if (placed) 0 else gap) + slice.heightPx
                placed = true
                lastEnd = pending.to
                stripCursor = if (strip.tall) slice.tile.srcY + slice.tile.srcHeight else slice.tile.srcX + slice.tile.srcWidth
                // A tall strip's page is full of it; the one after goes on.
                fullPage = strip.tall && !slice.last
            }
            if (stripCursor < strip.length) return false
            stripCursor = 0
            previousAfter = geometry.px(richSpaceAfterEm(block))
            consume(pending)
            return true
        }

        private fun placeText(pending: PendingBlock, block: RichBlock): Boolean {
            val style = richBlockStyle(
                geometry.base.textStyle,
                block,
                firstLine = pending.from == block.start,
                annotated = richBlockHasAnnotations(index, pending.index),
            )
            val left = geometry.px(richIndentEm(block))
            val width = (geometry.columnPx - left).coerceAtLeast(1)
            val gap = gapBefore(block)
            val remaining = geometry.pageHeightPx - used - gap
            var window = min(pending.to, previousUtf16Boundary(text, pending.from + reach).coerceAtLeast(pending.from + 1))
            while (true) {
                val run = richRun(text, index, RichTextRange(pending.index, pending.from, window), style)
                val laid = measure(run.text, run.placeholders, style, width)
                var fit = 0
                while (fit < laid.lineCount && laid.getLineBottom(fit) <= remaining) fit++
                // The paragraph's height is what the page is made of: if it is more than the lines' bottoms say, the last line is not room enough.
                if (fit == laid.lineCount && laid.lineCount > 0 && laid.size.height > remaining) fit = laid.lineCount - 1
                val truncated = window < pending.to
                when {
                    fit == laid.lineCount && !truncated -> {
                        addText(pending, block, run, style, left, width, laid.size.height, gap, pending.to)
                        consume(pending)
                        return true
                    }
                    // Everything measured fits and there is more text: measure further.
                    fit == laid.lineCount -> {
                        reach *= 2
                        window = min(pending.to, previousUtf16Boundary(text, pending.from + reach).coerceAtLeast(window + 1))
                    }
                    else -> return splitText(pending, block, style, laid, fit, left, width, gap)
                }
            }
        }

        /** The block does not end on this page: [fit] lines of it do (none: the page is over, unless it is empty). */
        @Suppress("LongParameterList") // What one split of a block needs: the block, how it was measured, and where it goes.
        private fun splitText(
            pending: PendingBlock,
            block: RichBlock,
            style: TextStyle,
            laid: TextLayoutResult,
            fit: Int,
            left: Int,
            width: Int,
            gap: Int,
        ): Boolean {
            // Not even one line is room: another page, but a line that is taller than a page is forced onto an empty one.
            if (fit == 0 && items.isNotEmpty()) return false
            val lines = maxOf(fit, 1)
            val end = (pending.from + laid.getLineEnd(lines - 1, visibleEnd = false)).let { raw ->
                maxOf(previousUtf16Boundary(text, raw), nextUtf16Boundary(text, pending.from))
            }
            addText(
                pending, block, richRun(text, index, RichTextRange(pending.index, pending.from, end), style), style, left, width,
                kotlin.math.ceil(laid.getLineBottom(lines - 1)).toInt(), gap, end,
            )
            reach = maxOf(FIRST_REACH_CHARS, (end - pending.from) * 2)
            var next = end
            while (next < pending.to && (text[next] == ' ' || text[next] == '\t')) next++
            fragmentFrom = next
            return false
        }

        @Suppress("LongParameterList") // One run of text on the page: what it is, how it is set, and where it sits.
        private fun addText(
            pending: PendingBlock,
            block: RichBlock,
            run: RichRun,
            style: TextStyle,
            left: Int,
            width: Int,
            height: Int,
            gap: Int,
            end: Int,
        ) {
            begin(pending.from)
            val startsItem = block.kind == RichBlockKind.LIST_ITEM && pending.from == block.start
            items += RichPageItem.TextRun(
                text = run.text,
                style = style,
                leftPx = left,
                widthPx = width,
                heightPx = height,
                gapBeforePx = gap,
                marker = if (startsItem) richListMarker(block) else null,
                quoted = block.kind == RichBlockKind.QUOTE,
                run = run,
                sourceStart = pending.from,
            )
            used += gap + height
            previousAfter = geometry.px(richSpaceAfterEm(block))
            lastEnd = end
        }
    }
}

/** The whole of [text] laid out at once: what a text short enough to lay out in one go gets (docs/architecture/0010 section 3.6). */
internal fun paginateRichNovelContent(text: String, index: RichLayoutIndex, geometry: RichPageGeometry): List<NovelVisualPage> {
    val steps = RichNovelPageSteps(text, index, sectionStart = 0, sectionEnd = text.length, geometry = geometry)
    steps.stepToTheEnd()
    return steps.pages.ifEmpty { listOf(NovelVisualPage.Text(NOVEL_EMPTY_TEXT_PAGE, 0, text.length)) }
}
