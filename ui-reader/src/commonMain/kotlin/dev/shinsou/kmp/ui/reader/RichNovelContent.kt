package dev.shinsou.kmp.ui.reader

import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Density
import dev.shinsou.kmp.domain.content.RichBlock
import dev.shinsou.kmp.domain.content.RichBlockKind
import dev.shinsou.kmp.domain.content.RichMark
import dev.shinsou.kmp.domain.content.RichObject
import dev.shinsou.kmp.domain.content.RichObjectKind
import dev.shinsou.kmp.domain.content.RichTable
import dev.shinsou.kmp.domain.content.RichTextLayout

/**
 * What the reader needs to show a chapter with a layout (docs/architecture/0010 section 3.6): the [layout], and how to get a
 * picture. The text it describes is the chapter's canonical text, which the reader has already.
 */
internal class RichNovelContent(
    val layout: RichTextLayout,
    /** One key for each picture of the chapter, in the order the layout's objects index them; what the picture cache is keyed by. */
    val imageKeys: List<String>,
    /**
     * The stored size in bytes of each picture, in the same order; a picture over [RICH_IMAGE_MAX_BYTES] is shown as too large
     * without being read. Empty when the sizes are not known, and then a picture's size is learned only by reading it.
     */
    val imageByteSizes: List<Long> = emptyList(),
    /** The bytes of the picture at an index, read through the rights gate; throws when they cannot be read. */
    val loadImage: suspend (imageIndex: Int) -> ByteArray,
) {
    val index: RichLayoutIndex by lazy { RichLayoutIndex(layout) }

    /** Whether the picture at [imageIndex] is known to be larger than a page decodes, so that reading it would only be refused. */
    fun isImageTooLarge(imageIndex: Int): Boolean = (imageByteSizes.getOrNull(imageIndex) ?: 0L) > RICH_IMAGE_MAX_BYTES
}

/** The rich content the pages being composed belong to; null for a text with no layout. */
internal val LocalRichNovelContent = compositionLocalOf<RichNovelContent?> { null }

/** A [RichTextLayout] with what paging needs found in it once: the spans of each block, the objects by offset, the marks in order. */
internal class RichLayoutIndex(val layout: RichTextLayout) {
    val blocks: List<RichBlock> = layout.blocks
    val marks: List<RichMark> = layout.marks.sortedBy { it.offset }
    private val spanFirst = IntArray(blocks.size)
    private val spanEnd = IntArray(blocks.size)
    private val objects = HashMap<Int, RichObject>(layout.objects.size * 2)

    /** The tables that are drawn as tables, by the block of their first cell. */
    val tablesByFirstBlock: Map<Int, RichTable> = layout.tables
        .filter { table ->
            table.firstBlock in blocks.indices && table.lastBlock in blocks.indices && table.firstBlock <= table.lastBlock &&
                (table.firstBlock..table.lastBlock).all { blocks[it].kind == RichBlockKind.TABLE_CELL }
        }
        .associateBy { it.firstBlock }

    init {
        var cursor = 0
        val spans = layout.spans
        for (block in blocks.indices) {
            while (cursor < spans.size && spans[cursor].start < blocks[block].start) cursor++
            spanFirst[block] = cursor
            while (cursor < spans.size && spans[cursor].start < blocks[block].end) cursor++
            spanEnd[block] = cursor
        }
        layout.objects.forEach { objects[it.offset] = it }
    }

    /** The indexes in [RichTextLayout.spans] of the spans of block [block]. */
    fun spansOf(block: Int): IntRange = spanFirst[block] until spanEnd[block]

    fun objectAt(offset: Int): RichObject? = objects[offset]

    /** The first block that ends after [offset]: the one that holds it, or the next one when it lies between blocks. */
    fun firstBlockEndingAfter(offset: Int): Int {
        var low = 0
        var high = blocks.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (blocks[mid].end > offset) high = mid else low = mid + 1
        }
        return low
    }

    /** The first mark at or after [offset]. */
    fun firstMarkAtOrAfter(offset: Int): Int {
        var low = 0
        var high = marks.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (marks[mid].offset >= offset) high = mid else low = mid + 1
        }
        return low
    }
}

/** The pixels one page is laid out in, and the density that turns sizes of the text and of pictures into them. */
internal class RichPageGeometry(val base: NovelPageGeometry, val density: Density) {
    /** The pixels of one em of the reader's text. */
    val emPx: Float = with(density) { base.textStyle.fontSize.toPx() }

    val columnPx: Int get() = base.maxWidthPixels
    val pageHeightPx: Int get() = base.maxHeightPixels

    /** [em] ems in whole pixels. */
    fun px(em: Float): Int = (em * emPx + HALF).toInt()

    private companion object {
        const val HALF = 0.5f
    }
}

/** One thing on a [NovelVisualPage.Rich], from the top down; each says how much room it left before it ([gapBeforePx]). */
internal sealed interface RichPageItem {
    val gapBeforePx: Int

    /** [text] set in [style] at [widthPx] and [heightPx] pixels, [leftPx] from the left of the column. */
    @Suppress("LongParameterList") // One run of text on a page: what it is, how it is set and where it sits.
    class TextRun(
        val text: AnnotatedString,
        val style: TextStyle,
        val leftPx: Int,
        val widthPx: Int,
        val heightPx: Int,
        override val gapBeforePx: Int,
        /** The list marker drawn in the room before the first line, if the run starts a list item. */
        val marker: String?,
        /** A quotation's rule is drawn before it. */
        val quoted: Boolean,
        /** What the text is drawn from besides its characters: inline pictures, ruby and emphasis marks. */
        val run: RichRun,
        /** Where [text] begins in the chapter's text. */
        val sourceStart: Int,
    ) : RichPageItem

    /**
     * A picture of the chapter drawn [widthPx] by [heightPx], centred in a slot [slotHeightPx] high (the page, for a plate). A
     * slice of a strip (a very long picture) is the [tile] of it, which is all that is decoded for the item.
     */
    @Suppress("LongParameterList") // One picture on a page: which, how big, how it is described and where it sits.
    class Picture(
        val imageIndex: Int,
        val widthPx: Int,
        val heightPx: Int,
        val slotHeightPx: Int,
        val alt: String?,
        val declaredPixels: Long,
        override val gapBeforePx: Int,
        val tile: RichImageTile? = null,
    ) : RichPageItem

    /** A box standing for what the reader cannot draw (a vector drawing, audio or video), [heightPx] high. */
    class Placeholder(val kind: RichObjectKind, val heightPx: Int, override val gapBeforePx: Int) : RichPageItem

    /** Rows of a table: the [plan]'s rows [firstRow] to [endRow], of which the first [repeatedHeaderRows] are the heading repeated. */
    class Table(
        val plan: RichTablePlan,
        val rows: List<RichTableRowLayout>,
        val repeatedHeaderRows: Int,
        override val gapBeforePx: Int,
    ) : RichPageItem {
        val heightPx: Int get() = rows.sumOf { it.heightPx }
    }

    /** A horizontal rule ([heightPx] of room for it). */
    class Rule(val heightPx: Int, override val gapBeforePx: Int) : RichPageItem
}
