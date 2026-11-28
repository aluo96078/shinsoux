package dev.shinsou.kmp.ui.reader

import dev.shinsou.kmp.domain.content.RichAlign
import dev.shinsou.kmp.domain.content.RichBlock
import dev.shinsou.kmp.domain.content.RichBlockKind
import dev.shinsou.kmp.domain.content.RichCell
import dev.shinsou.kmp.domain.content.RichEmphasisStyle
import dev.shinsou.kmp.domain.content.RichLink
import dev.shinsou.kmp.domain.content.RichMark
import dev.shinsou.kmp.domain.content.RichMarkKind
import dev.shinsou.kmp.domain.content.RichObject
import dev.shinsou.kmp.domain.content.RichObjectKind
import dev.shinsou.kmp.domain.content.RichPlacement
import dev.shinsou.kmp.domain.content.RichSpan
import dev.shinsou.kmp.domain.content.RichSpanKind
import dev.shinsou.kmp.domain.content.RichTable
import dev.shinsou.kmp.domain.content.RichTextLayout
import dev.shinsou.kmp.domain.content.RichWritingMode

/** A text built line by line with its layout, for the reader tests; the text in it is made up for the purpose. */
internal class TestBook {
    val text = StringBuilder()
    val blocks = ArrayList<RichBlock>()
    val spans = ArrayList<RichSpan>()
    val objects = ArrayList<RichObject>()
    val marks = ArrayList<RichMark>()
    val tables = ArrayList<RichTable>()
    val links = ArrayList<RichLink>()

    fun line(content: String, block: (Int, Int) -> RichBlock): Int {
        val start = text.length
        text.append(content).append('\n')
        blocks += block(start, start + content.length)
        return start
    }

    fun paragraph(content: String, align: RichAlign = RichAlign.START, indent: Int = 0, before: Int = 0, after: Int = 0): Int =
        line(content) { s, e -> RichBlock(s, e, align = align, indentSteps = indent, spaceBeforeSteps = before, spaceAfterSteps = after) }

    fun heading(content: String, level: Int = 1): Int = line(content) { s, e -> RichBlock(s, e, RichBlockKind.HEADING, level = level) }

    fun item(content: String, ordered: Boolean = false, number: Int = 0, depth: Int = 1): Int =
        line(content) { s, e -> RichBlock(s, e, RichBlockKind.LIST_ITEM, level = depth, ordered = ordered, number = number) }

    fun quote(content: String): Int = line(content) { s, e -> RichBlock(s, e, RichBlockKind.QUOTE, level = 1) }

    fun pre(content: String): Int = line(content) { s, e -> RichBlock(s, e, RichBlockKind.PRE) }

    fun picture(index: Int, placement: RichPlacement, width: Int = 800, height: Int = 600, kind: RichObjectKind = RichObjectKind.IMAGE): Int {
        val start = line("￼") { s, e -> RichBlock(s, e, RichBlockKind.OBJECT) }
        objects += RichObject(start, kind, if (kind == RichObjectKind.IMAGE) index else RichObject.NO_IMAGE, placement, width, height, "alt$index")
        return start
    }

    /** A line of text with a picture in it at [at] characters from its start. */
    fun inlinePicture(before: String, after: String, imageIndex: Int): Int {
        val start = line(before + "￼" + after) { s, e -> RichBlock(s, e) }
        objects += RichObject(start + before.length, RichObjectKind.IMAGE, imageIndex, RichPlacement.INLINE, 32, 32, "glyph", heightInEm = true)
        return start
    }

    fun rule() {
        marks += RichMark(text.length, RichMarkKind.RULE)
    }

    fun pageBreak() {
        marks += RichMark(text.length, RichMarkKind.PAGE_BREAK)
    }

    fun span(start: Int, end: Int, kind: RichSpanKind, scale: Int = RichBlock.NORMAL_FONT_SCALE_STEPS) {
        spans += RichSpan(start, end, kind, scaleSteps = scale)
    }

    fun ruby(start: Int, end: Int, reading: String) {
        spans += RichSpan(start, end, RichSpanKind.RUBY, text = reading)
    }

    fun emphasis(start: Int, end: Int, style: RichEmphasisStyle = RichEmphasisStyle.SESAME) {
        spans += RichSpan(start, end, RichSpanKind.EMPHASIS_MARK, emphasis = style)
    }

    fun tcy(start: Int, end: Int) {
        spans += RichSpan(start, end, RichSpanKind.TCY)
    }

    /** A link span over [start] to [end] that leads to [offset] of [unitId] (null: this chapter), or to the website [url]. */
    fun link(start: Int, end: Int, offset: Int = 0, unitId: String? = null, url: String? = null, note: Boolean = false) {
        links += RichLink(url = url, unitId = unitId, offset = offset)
        spans += RichSpan(start, end, if (note) RichSpanKind.NOTE_REF else RichSpanKind.LINK, text = if (note) "a" else null, ref = links.lastIndex)
    }

    /**
     * A table of rows of cell texts; the cells of the [headerRows] first rows are headings. Each cell is a line of the text, the
     * cells in row order, an empty string is an empty cell.
     */
    fun table(rows: List<List<String>>, headerRows: Int = 1, linear: Boolean = false): Int {
        val first = blocks.size
        var firstOffset = -1
        val cellRows = rows.mapIndexed { rowIndex, row ->
            row.map { cell ->
                if (cell.isEmpty()) {
                    RichCell(RichCell.NO_BLOCK, header = rowIndex < headerRows)
                } else {
                    val start = line(cell) { s, e -> RichBlock(s, e, RichBlockKind.TABLE_CELL) }
                    if (firstOffset < 0) firstOffset = start
                    RichCell(blocks.lastIndex, header = rowIndex < headerRows)
                }
            }
        }
        tables += RichTable(first, blocks.lastIndex, cellRows, linear)
        return firstOffset
    }

    fun layout(mode: RichWritingMode = RichWritingMode.HORIZONTAL): RichTextLayout = RichTextLayout(
        textUtf16Length = text.length,
        textSha256 = "0".repeat(64),
        writingMode = mode,
        blocks = blocks,
        spans = spans.sortedWith(compareBy({ it.start }, { -it.end })),
        objects = objects,
        marks = marks,
        tables = tables,
        links = links,
    )

    fun index(mode: RichWritingMode = RichWritingMode.HORIZONTAL): RichLayoutIndex = RichLayoutIndex(layout(mode))
}
