package dev.shinsou.kmp.ui.reader

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextIndent
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import dev.shinsou.kmp.domain.content.RichBlock
import dev.shinsou.kmp.domain.content.RichCell
import dev.shinsou.kmp.domain.content.RichTable
import kotlin.math.ceil

/** The most columns of a table drawn as a grid; a wider one is read as cards (docs/architecture/0010 section 3.6). */
internal const val RICH_TABLE_MAX_COLUMNS: Int = 8

/** The room a cell leaves around its text, in ems. */
private const val CELL_PADDING_EM = 0.4f

/** The narrowest a column is made when the table has to share the width: this many ems of its text, at most. */
private const val MIN_COLUMN_EM = 4f

/** The width of a column of cells that have no text. */
private const val EMPTY_COLUMN_EM = 2f

private const val CARD_LABEL_SEPARATOR = "："

/** A cell of a row, [widthPx] wide and [column] columns from the left, with the text in it and how that is set. */
@Suppress("LongParameterList") // What one cell is: where it is, how wide, what it says and in what style.
internal class RichTableCellLayout(
    val column: Int,
    /** How far the cell is from the left of the table. */
    val xPx: Int,
    val widthPx: Int,
    val text: AnnotatedString,
    val style: TextStyle,
    val header: Boolean,
    /** The room the text is set in: the cell's width less its padding. */
    val textWidthPx: Int,
)

/** A row of a table: its cells, how tall it is and the part of the text it holds ([sourceStart] to [sourceEnd]). */
internal class RichTableRowLayout(
    val heightPx: Int,
    val cells: List<RichTableCellLayout>,
    val sourceStart: Int,
    val sourceEnd: Int,
)

/**
 * A table measured for a page [widthPx] wide: every row with the height its cells need at their widths. A table that is read as
 * [cards] has one cell, the page's width, in each row (what a card says is each cell of the row with the heading of its column).
 * The first [headerRows] rows are the heading, which a page that goes on with the table repeats.
 */
internal class RichTablePlan(
    val rows: List<RichTableRowLayout>,
    val headerRows: Int,
    val widthPx: Int,
    val cards: Boolean,
    val paddingPx: Int,
)

/** One cell put in the grid: where it starts and how far it reaches. */
private class PlacedCell(val cell: RichCell, val row: Int, val column: Int)

/** What measuring the cells of a grid takes: the geometry, the text and where the cell's lines are. */
private class TableMeasure(val text: String, val index: RichLayoutIndex, val geometry: RichPageGeometry, val widthPx: Int) {
    val paddingPx: Int = geometry.px(CELL_PADDING_EM)

    fun styleOf(block: RichBlock, header: Boolean): TextStyle {
        val base = richBlockStyle(geometry.base.textStyle, block, firstLine = false)
        return base.copy(
            textIndent = TextIndent.None,
            textAlign = TextAlign.Start,
            fontWeight = if (header) FontWeight.Bold else base.fontWeight,
        )
    }

    fun measure(annotated: AnnotatedString, style: TextStyle, widthPx: Int): androidx.compose.ui.text.TextLayoutResult =
        geometry.base.textMeasurer.measure(
            text = annotated,
            style = style,
            overflow = TextOverflow.Clip,
            softWrap = true,
            constraints = Constraints(maxWidth = widthPx.coerceAtLeast(1)),
        )

    fun maxContentWidth(annotated: AnnotatedString, style: TextStyle): Int =
        ceil(
            geometry.base.textMeasurer.measure(
                text = annotated,
                style = style,
                overflow = TextOverflow.Clip,
                softWrap = false,
                constraints = Constraints(maxWidth = Constraints.Infinity),
            ).size.width.toFloat(),
        ).toInt()
}

/**
 * Plans [table] for a page of [geometry]: a grid when it has few enough columns and its columns fit the page with room for the
 * longest word of each, otherwise cards. Decided here, from the page, and not at import: the same table is a grid on a tablet
 * and cards on a phone.
 */
internal fun planRichTable(text: String, index: RichLayoutIndex, table: RichTable, geometry: RichPageGeometry): RichTablePlan {
    val measure = TableMeasure(text, index, geometry, geometry.columnPx)
    val placed = placeCells(table)
    val columns = (placed.maxOfOrNull { it.column + it.cell.colSpan.coerceAtLeast(1) } ?: 0).coerceAtLeast(1)
    val widths = if (table.linear || columns > RICH_TABLE_MAX_COLUMNS) null else columnWidths(placed, columns, measure)
    return if (widths == null) cardPlan(table, placed, columns, measure) else gridPlan(table, placed, widths, measure)
}

/** Puts the cells in a grid, a cell spanning rows keeping the columns it covers busy in the rows below. */
private fun placeCells(table: RichTable): List<PlacedCell> {
    val placed = ArrayList<PlacedCell>()
    val busyUntil = HashMap<Int, Int>()
    table.rows.forEachIndexed { rowIndex, row ->
        var column = 0
        row.forEach { cell ->
            while ((busyUntil[column] ?: 0) > rowIndex) column++
            placed += PlacedCell(cell, rowIndex, column)
            val span = cell.colSpan.coerceAtLeast(1)
            if (cell.rowSpan > 1) for (covered in column until column + span) busyUntil[covered] = rowIndex + cell.rowSpan
            column += span
        }
    }
    return placed
}

private fun RichCell.annotated(measure: TableMeasure, header: Boolean): Pair<AnnotatedString, TextStyle>? {
    val block = block.takeIf { it >= 0 }?.let { measure.index.blocks.getOrNull(it) } ?: return null
    val style = measure.styleOf(block, header)
    val run = richRun(measure.text, measure.index, RichTextRange(this.block, block.start, block.end), style)
    return run.text to style
}

/**
 * The widths of the columns, or null when the table does not fit [TableMeasure.widthPx]: each column is as wide as its widest cell
 * where all of them fit, otherwise they share the width in proportion to how much more than their narrowest each needs.
 */
private fun columnWidths(placed: List<PlacedCell>, columns: Int, measure: TableMeasure): IntArray? {
    val wanted = IntArray(columns)
    val narrowest = IntArray(columns)
    val minimum = measure.geometry.px(MIN_COLUMN_EM)
    val pad = measure.paddingPx * 2
    placed.filter { it.cell.colSpan <= 1 }.forEach { item ->
        val (annotated, style) = item.cell.annotated(measure, item.cell.header) ?: return@forEach
        val natural = measure.maxContentWidth(annotated, style) + pad
        wanted[item.column] = maxOf(wanted[item.column], natural)
        narrowest[item.column] = maxOf(narrowest[item.column], minOf(natural, minimum + pad))
    }
    val empty = measure.geometry.px(EMPTY_COLUMN_EM)
    for (column in 0 until columns) {
        if (wanted[column] == 0) {
            wanted[column] = empty
            narrowest[column] = empty
        }
    }
    return shareWidth(wanted, narrowest, measure.widthPx)
}

/**
 * The widths of columns that each want [wanted] and can do with [narrowest], to fill at most [available]: what they want where all of
 * it fits, otherwise the narrowest and a share of the rest in proportion to how much more than their narrowest each wants. Null
 * when even the narrowest do not fit.
 */
internal fun shareWidth(wanted: IntArray, narrowest: IntArray, available: Int): IntArray? = when {
    narrowest.sum() > available -> null
    wanted.sum() <= available -> wanted
    else -> {
        val columns = wanted.size
        val spare = available - narrowest.sum()
        val extra = IntArray(columns) { wanted[it] - narrowest[it] }
        val extraTotal = extra.sum().coerceAtLeast(1)
        val widths = IntArray(columns) { narrowest[it] + (spare.toLong() * extra[it] / extraTotal).toInt() }
        // What integer division left over goes to the last column that can use it.
        var rest = available - widths.sum()
        for (column in columns - 1 downTo 0) {
            val give = minOf(rest, wanted[column] - widths[column]).coerceAtLeast(0)
            widths[column] += give
            rest -= give
        }
        widths
    }
}

private fun gridPlan(table: RichTable, placed: List<PlacedCell>, widths: IntArray, measure: TableMeasure): RichTablePlan {
    val pad = measure.paddingPx
    val rows = ArrayList<RichTableRowLayout>()
    val offsets = widths.runningFold(0) { sum, width -> sum + width }
    table.rows.forEachIndexed { rowIndex, row ->
        val cells = ArrayList<RichTableCellLayout>()
        var height = 0
        var start = Int.MAX_VALUE
        var end = 0
        placed.filter { it.row == rowIndex }.forEach { item ->
            val span = item.cell.colSpan.coerceAtLeast(1)
            val last = (item.column + span).coerceAtMost(widths.size)
            val width = offsets[last] - offsets[item.column]
            val header = item.cell.header
            val block = item.cell.block.takeIf { it >= 0 }?.let { measure.index.blocks.getOrNull(it) }
            val content = item.cell.annotated(measure, header)
            if (block != null && content != null) {
                start = minOf(start, block.start)
                end = maxOf(end, block.end)
                val textWidth = (width - pad * 2).coerceAtLeast(1)
                // A cell that spans rows takes the height of its first row only: the rows under it are not made taller for it.
                height = maxOf(height, measure.measure(content.first, content.second, textWidth).size.height)
                cells += RichTableCellLayout(item.column, offsets[item.column], width, content.first, content.second, header, textWidth)
            } else {
                cells += RichTableCellLayout(item.column, offsets[item.column], width, AnnotatedString(""), measure.geometry.base.textStyle, header, (width - pad * 2).coerceAtLeast(1))
            }
        }
        val lineHeight = measure.geometry.px(1f)
        rows += RichTableRowLayout(maxOf(height, lineHeight) + pad * 2, cells, if (start == Int.MAX_VALUE) 0 else start, end)
    }
    return RichTablePlan(
        rows = fillEmptyRanges(rows),
        headerRows = headerRowCount(table),
        widthPx = widths.sum(),
        cards = false,
        paddingPx = pad,
    )
}

/** A row of cells that have no text has no range of its own: it is taken to be where the row before it ends. */
private fun fillEmptyRanges(rows: List<RichTableRowLayout>): List<RichTableRowLayout> {
    var previousEnd = rows.firstOrNull { it.sourceEnd > 0 }?.sourceStart ?: 0
    return rows.map { row ->
        if (row.sourceEnd == 0) {
            RichTableRowLayout(row.heightPx, row.cells, previousEnd, previousEnd)
        } else {
            previousEnd = row.sourceEnd
            row
        }
    }
}

/** How many rows at the top of the table are heading: those whose cells that have text are all headings. */
private fun headerRowCount(table: RichTable): Int {
    var count = 0
    for (row in table.rows) {
        val withText = row.filter { it.block >= 0 }
        if (withText.isEmpty() || !withText.all { it.header }) break
        count++
    }
    return if (count >= table.rows.size) 0 else count
}

/**
 * Cards: each row after the heading is one cell of the page's width, a line for each cell of the row (the heading of its column,
 * a colon, and what the cell says). The heading row is not drawn; the first card holds its range, so that every character is on a page.
 */
private fun cardPlan(table: RichTable, placed: List<PlacedCell>, columns: Int, measure: TableMeasure): RichTablePlan {
    val pad = measure.paddingPx
    val headerRows = headerRowCount(table)
    val labels = arrayOfNulls<String>(columns)
    placed.filter { it.row < headerRows }.forEach { item ->
        item.cell.annotated(measure, true)?.let { (annotated, _) -> labels[item.column] = annotated.text.trim() }
    }
    val base = measure.geometry.base.textStyle.copy(textIndent = TextIndent.None, textAlign = TextAlign.Start)
    val width = measure.widthPx
    val textWidth = (width - pad * 2).coerceAtLeast(1)
    val rows = ArrayList<RichTableRowLayout>()
    var carriedStart: Int? = rangeOfRows(table, measure, 0 until headerRows)?.first
    for (rowIndex in headerRows until table.rows.size) {
        val items = placed.filter { it.row == rowIndex }
        val card = buildAnnotatedString {
            var first = true
            items.forEach { item ->
                val block = item.cell.block.takeIf { it >= 0 }?.let { measure.index.blocks.getOrNull(it) } ?: return@forEach
                val value = measure.text.substring(block.start, block.end).replace("￼", "").trim()
                if (!first) append('\n')
                first = false
                labels.getOrNull(item.column)?.takeIf { it.isNotEmpty() }?.let { label ->
                    pushStyle(SpanStyle(fontWeight = FontWeight.Bold))
                    append(label)
                    pop()
                    append(CARD_LABEL_SEPARATOR)
                }
                append(value)
            }
        }
        val range = rangeOfRows(table, measure, rowIndex..rowIndex)
        val start = carriedStart ?: range?.first ?: rows.lastOrNull()?.sourceEnd ?: 0
        carriedStart = null
        val end = range?.second ?: start
        val height = measure.measure(card, base, textWidth).size.height.coerceAtLeast(measure.geometry.px(1f))
        rows += RichTableRowLayout(
            heightPx = height + pad * 2,
            cells = listOf(RichTableCellLayout(0, 0, width, card, base, header = false, textWidthPx = textWidth)),
            sourceStart = start,
            sourceEnd = end,
        )
    }
    return RichTablePlan(rows = rows, headerRows = 0, widthPx = width, cards = true, paddingPx = pad)
}

/** The range of text that the rows [rows] of [table] hold; null when none of their cells has text. */
private fun rangeOfRows(table: RichTable, measure: TableMeasure, rows: IntRange): Pair<Int, Int>? {
    var start = Int.MAX_VALUE
    var end = -1
    for (rowIndex in rows) {
        table.rows.getOrNull(rowIndex)?.forEach { cell ->
            val block = cell.block.takeIf { it >= 0 }?.let { measure.index.blocks.getOrNull(it) } ?: return@forEach
            start = minOf(start, block.start)
            end = maxOf(end, block.end)
        }
    }
    return if (end < 0) null else start to end
}

/** The table whose first cell is block [blockIndex], when the layout draws it as a table. */
internal fun RichLayoutIndex.tableStartingAt(blockIndex: Int): RichTable? = tablesByFirstBlock[blockIndex]
