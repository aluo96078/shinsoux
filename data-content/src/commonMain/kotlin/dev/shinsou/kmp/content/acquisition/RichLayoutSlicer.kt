package dev.shinsou.kmp.content.acquisition

import dev.shinsou.kmp.domain.content.RichAnchor
import dev.shinsou.kmp.domain.content.RichBlock
import dev.shinsou.kmp.domain.content.RichLink
import dev.shinsou.kmp.domain.content.RichMark
import dev.shinsou.kmp.domain.content.RichObject
import dev.shinsou.kmp.domain.content.RichObjectKind
import dev.shinsou.kmp.domain.content.RichSpan
import dev.shinsou.kmp.domain.content.RichSpanKind
import dev.shinsou.kmp.domain.content.RichTable
import dev.shinsou.kmp.domain.content.RichTextLayout
import dev.shinsou.kmp.domain.content.RichTextLayoutCodec
import dev.shinsou.kmp.domain.content.RichWritingMode

/** The layout of one chapter of a rich book, with the pictures it uses (indexes into the book's images, in the order the layout names them). */
internal class ChapterLayout(val layout: RichTextLayout, val bookImageIndexes: List<Int>, val degraded: Boolean)

/**
 * Cuts the layout of a [RichBook] to the chapters of a plan (docs/architecture/0010 section 3.8): each chapter gets the
 * blocks, spans, objects, marks, tables and anchors inside its range with offsets of its own text, its own list of
 * pictures, and links whose targets are in the chapter or, for another chapter, name its unit.
 */
internal class RichLayoutSlicer(
    private val book: SliceSource,
    private val starts: List<Int>,
    private val unitIds: List<String>,
) {
    constructor(book: RichBook, starts: List<Int>, unitIds: List<String>) : this(WholeBookSliceSource(book), starts, unitIds)

    private fun chapterOf(offset: Int): Int {
        var low = 0
        var high = starts.lastIndex
        while (low < high) {
            val mid = (low + high + 1) ushr 1
            if (starts[mid] <= offset) low = mid else high = mid - 1
        }
        return low
    }

    @Suppress("ReturnCount") // Whole, else without styles, else none.
    fun slice(index: Int): ChapterLayout? {
        val start = starts[index]
        val end = starts.getOrNull(index + 1) ?: book.textLength
        // A chapter of a book read a document at a time is cut from the layout of the documents it lies in; one with more blocks or
        // pictures than any layout holds is none (the same answer, found without building it).
        val window = book.window(start, end) ?: return null
        val full = if (window.spansOverflow) null else build(index, start, end, window, keepStyles = true)
        if (full != null && fits(full)) return full
        // Over the limits: the text keeps its blocks and pictures and loses spans, links, anchors and tables.
        val bare = build(index, start, end, window, keepStyles = false)
        return if (fits(bare)) bare else null
    }

    private fun fits(chapter: ChapterLayout): Boolean = try {
        RichTextLayoutCodec.encode(chapter.layout, chapter.bookImageIndexes.size)
        true
    } catch (_: IllegalArgumentException) {
        false
    }

    @Suppress("CyclomaticComplexMethod") // The parts of a layout are cut one after another, each by the same range.
    private fun build(index: Int, start: Int, end: Int, source: LayoutWindow, keepStyles: Boolean): ChapterLayout {
        val last = index == starts.lastIndex
        val firstLocal = source.blocks.indexOfFirst { it.start >= start }.let { if (it < 0) source.blocks.size else it }
        val endLocal = source.blocks.indexOfFirst { it.start >= end }.let { if (it < 0) source.blocks.size else it }
        val firstBlock = source.baseBlock + firstLocal
        val endBlock = source.baseBlock + endLocal
        val blocks = source.blocks.subList(firstLocal, endLocal).map { shift(it, start) }
        val images = ArrayList<Int>()
        val objects = source.objects.filter { it.offset in start until end }.map { obj ->
            val local = if (obj.kind == RichObjectKind.IMAGE) {
                images.indexOf(obj.imageIndex).let { found -> if (found >= 0) found else images.also { it += obj.imageIndex }.lastIndex }
            } else {
                RichObject.NO_IMAGE
            }
            obj.copy(offset = obj.offset - start, imageIndex = local)
        }
        val marks = source.marks.filter { it.offset in start until end || last && it.offset == end }.map { it.copy(offset = it.offset - start) }
        val linkTable = LinkTable(start)
        val spans = if (keepStyles) {
            source.spans.filter { it.start >= start && it.end <= end }.mapNotNull { span -> shiftSpan(span, start, linkTable) }
        } else {
            emptyList()
        }
        val tables = if (keepStyles) {
            source.tables.filter { it.firstBlock >= firstBlock && it.lastBlock < endBlock }.map { shiftTable(it, firstBlock) }
        } else {
            emptyList()
        }
        val anchors = if (keepStyles) {
            book.anchorsIn(start, end).filter { it.offset < end || last }.map { RichAnchor(it.id, it.offset - start) }
        } else {
            emptyList()
        }
        val layout = RichTextLayout(
            textUtf16Length = end - start,
            textSha256 = book.textSha256(start, end),
            writingMode = chapterMode(start, end),
            blocks = blocks,
            spans = spans,
            objects = objects,
            marks = marks,
            tables = tables,
            anchors = anchors,
            links = linkTable.links,
        )
        return ChapterLayout(layout, images, degraded = !keepStyles)
    }

    private fun shift(block: RichBlock, by: Int): RichBlock = block.copy(start = block.start - by, end = block.end - by)

    private inner class LinkTable(private val chapterStart: Int) {
        val links = ArrayList<RichLink>()
        private val known = HashMap<Int, Int>()

        fun map(sourceIndex: Int): Int? {
            val link = book.links.getOrNull(sourceIndex)
            return if (link == null) null else known[sourceIndex] ?: add(sourceIndex, link)
        }

        private fun add(sourceIndex: Int, link: RichLink): Int {
            val mapped = if (link.url != null) {
                link
            } else {
                val target = chapterOf(link.offset.coerceAtMost(book.textLength))
                if (starts[target] == chapterStart) {
                    RichLink(offset = link.offset - chapterStart)
                } else {
                    RichLink(unitId = unitIds[target], offset = link.offset - starts[target])
                }
            }
            links += mapped
            known[sourceIndex] = links.lastIndex
            return links.lastIndex
        }
    }

    private fun shiftSpan(span: RichSpan, by: Int, links: LinkTable): RichSpan? {
        val moved = span.copy(start = span.start - by, end = span.end - by)
        if (span.kind != RichSpanKind.LINK && span.kind != RichSpanKind.NOTE_REF) return moved
        return links.map(span.ref)?.let { moved.copy(ref = it) }
    }

    private fun shiftTable(table: RichTable, firstBlock: Int): RichTable = RichTable(
        firstBlock = table.firstBlock - firstBlock,
        lastBlock = table.lastBlock - firstBlock,
        rows = table.rows.map { row -> row.map { cell -> if (cell.block < 0) cell else cell.copy(block = cell.block - firstBlock) } },
        linear = table.linear,
    )

    /** The direction most of the chapter's text is written in: by the characters of each document that lie in it, vertical on a tie. */
    private fun chapterMode(start: Int, end: Int): RichWritingMode {
        var vertical = 0L
        var horizontal = 0L
        for (document in book.documents) {
            if (document.textChars <= 0) continue
            val overlap = minOf(end, document.endUtf16) - maxOf(start, document.startUtf16)
            if (overlap > 0) {
                if (document.writingMode == RichWritingMode.VERTICAL_RL) vertical += overlap else horizontal += overlap
            }
        }
        return if (vertical > 0 && vertical >= horizontal) RichWritingMode.VERTICAL_RL else RichWritingMode.HORIZONTAL
    }
}

/**
 * The window of a book's layout a chapter is cut from: the blocks of the whole book from the one with the index [baseBlock] on, and
 * the spans, objects, marks and tables in the places the blocks lie in. A book held whole has one window, all of it; a book read a
 * document at a time has the documents the chapter lies in.
 */
@Suppress("LongParameterList") // The parts of a layout, one list each.
internal class LayoutWindow(
    val baseBlock: Int,
    val blocks: List<RichBlock>,
    /** Spans whose link and note references ([RichSpan.ref]) are those of [SliceSource.links], sorted as a layout's are. */
    val spans: List<RichSpan>,
    val objects: List<RichObject>,
    val marks: List<RichMark>,
    val tables: List<RichTable>,
    /** More spans than a layout holds lie in the window: the chapter keeps no style, and none of them was kept. */
    val spansOverflow: Boolean = false,
)

/** What [RichLayoutSlicer] needs of a book: where its text lies, its links and anchors, and the layout around a range of its text. */
internal interface SliceSource {
    val textLength: Int
    val documents: List<RichDocumentRange>

    /** The links of the book, which the spans of a window name by index. */
    val links: List<RichLink>

    /** The SHA-256 (lowercase hex) of the UTF-8 of the text from [start] to [end]. */
    fun textSha256(start: Int, end: Int): String

    /** The anchors at offsets from [start] to [end] (both included), in order. */
    fun anchorsIn(start: Int, end: Int): List<RichAnchor>

    /** The layout around [start] to [end]; null when it is more than any layout holds (such a chapter has none). */
    fun window(start: Int, end: Int): LayoutWindow?
}

/** A [RichBook] held whole as the source of its chapters' layouts. */
internal class WholeBookSliceSource(private val book: RichBook) : SliceSource {
    override val textLength: Int get() = book.text.length
    override val documents: List<RichDocumentRange> get() = book.documents
    override val links: List<RichLink> get() = book.layout.links

    override fun textSha256(start: Int, end: Int): String = utf8Sha256Hex(book.text, start, end)

    override fun anchorsIn(start: Int, end: Int): List<RichAnchor> = book.layout.anchors.filter { it.offset in start..end }

    override fun window(start: Int, end: Int): LayoutWindow {
        val layout = book.layout
        return LayoutWindow(0, layout.blocks, layout.spans, layout.objects, layout.marks, layout.tables)
    }
}
