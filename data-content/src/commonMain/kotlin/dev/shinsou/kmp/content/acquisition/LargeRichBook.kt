package dev.shinsou.kmp.content.acquisition

import dev.shinsou.kmp.domain.content.RichAnchor
import dev.shinsou.kmp.domain.content.RichBlock
import dev.shinsou.kmp.domain.content.RichLink
import dev.shinsou.kmp.domain.content.RichMark
import dev.shinsou.kmp.domain.content.RichObject
import dev.shinsou.kmp.domain.content.RichSpan
import dev.shinsou.kmp.domain.content.RichSpanKind
import dev.shinsou.kmp.domain.content.RichTable
import dev.shinsou.kmp.domain.content.RichTextLayoutCodec
import dev.shinsou.kmp.domain.content.RichWritingMode

/**
 * A rich book too large to hold (docs/architecture/0011 stage S7): the same book a [RichBook] is, with its canonical [text] in a
 * scratch file read through a window ([PagedText]) and its layout in another, a document's worth of it at a time. What it keeps in
 * memory is what grows with the number of documents, anchors, links and pictures, not with the size of the text: the range of each
 * document, the anchors and links (bounded, [RichExtractionLimits.large]), the places of the headings, the pictures, the places of
 * the insertions and a count of the visible characters at every [VISIBLE_BUCKET_CHARS]th one.
 *
 * Close it when whoever owns the import is done: it releases the files (the import's scratch session deletes them).
 * One owner at a time, as [PagedText] is.
 */
@Suppress("LongParameterList") // What the extraction made of the book, set once where it is built.
public class LargeRichBook internal constructor(
    private val pagedText: PagedText,
    override val documents: List<RichDocumentRange>,
    override val images: List<RichBookImage>,
    override val writingMode: RichWritingMode,
    private val insertionStarts: IntArray,
    private val insertionEnds: IntArray,
    override val restoredTags: Int,
    override val degradations: Set<RichDegradation>,
    private val anchorOffsets: Map<String, Int>,
    private val headingList: List<RichHeading>,
    private val visibleBuckets: IntArray,
    private val layout: LayoutScratch,
    private val resolved: ResolvedLinks,
    private val materializeProjected: (PagedText, IntArray, IntArray) -> PagedText,
    private val onClose: () -> Unit,
) : RichBookContent, AutoCloseable {
    override val text: CharSequence get() = pagedText

    override val isLarge: Boolean get() = true

    private val insertedBefore: IntArray = IntArray(insertionStarts.size).also { before ->
        var total = 0
        for (index in insertionStarts.indices) {
            before[index] = total
            total += insertionEnds[index] - insertionStarts[index]
        }
    }

    private var projected: PagedText? = null
    private var closed = false

    /** The text without the characters the rich reading added, in a scratch file of its own (the text itself when nothing was added). */
    override val projectedText: CharSequence
        get() = if (insertionStarts.isEmpty()) {
            pagedText
        } else {
            projected ?: materializeProjected(pagedText, insertionStarts, insertionEnds).also { projected = it }
        }

    override fun projectedOffset(offset: Int): Int {
        var removed = 0
        for (index in insertionStarts.indices) {
            if (insertionStarts[index] >= offset) break
            removed += minOf(insertionEnds[index], offset) - insertionStarts[index]
        }
        return offset - removed
    }

    override fun canonicalOffset(projectedOffset: Int): Int {
        var low = 0
        var high = insertionStarts.size
        // The first insertion that starts after the projected character.
        while (low < high) {
            val mid = (low + high) ushr 1
            if (insertionStarts[mid] - insertedBefore[mid] <= projectedOffset) low = mid + 1 else high = mid
        }
        val inserted = if (low == 0) 0 else insertedBefore[low - 1] + insertionEnds[low - 1] - insertionStarts[low - 1]
        return projectedOffset + inserted
    }

    override fun anchorOffset(key: String): Int? = anchorOffsets[key]

    override fun headings(): List<RichHeading> = headingList

    override fun visibleChars(start: Int, end: Int): Int = if (end <= start) 0 else visibleBefore(end) - visibleBefore(start)

    /** The visible characters of the text before [position]: the count at the bucket it is in, and those of the bucket up to it. */
    private fun visibleBefore(position: Int): Int {
        val bucket = position / VISIBLE_BUCKET_CHARS
        var count = visibleBuckets[bucket]
        val from = bucket * VISIBLE_BUCKET_CHARS
        val buffer = CharArray(position - from)
        pagedText.copyTo(from, buffer, 0, buffer.size)
        for (char in buffer) if (char != OBJECT_CHARACTER && !char.isWhitespace()) count++
        return count
    }

    /** What the chapters' layouts are cut from. */
    internal fun sliceSource(): SliceSource = LargeSliceSource()

    override fun close() {
        if (closed) return
        closed = true
        runCatching { projected?.close() }
        runCatching { pagedText.close() }
        runCatching { layout.close() }
        onClose()
    }

    private inner class LargeSliceSource : SliceSource {
        private val anchors: List<RichAnchor> = resolved.anchors

        override val textLength: Int get() = pagedText.length
        override val documents: List<RichDocumentRange> get() = this@LargeRichBook.documents
        override val links: List<RichLink> get() = resolved.links

        override fun textSha256(start: Int, end: Int): String = utf8Sha256HexOf(pagedText, start, end)

        override fun anchorsIn(start: Int, end: Int): List<RichAnchor> {
            var low = 0
            var high = anchors.size
            while (low < high) {
                val mid = (low + high) ushr 1
                if (anchors[mid].offset < start) low = mid + 1 else high = mid
            }
            val found = ArrayList<RichAnchor>()
            var index = low
            while (index < anchors.size && anchors[index].offset <= end) found += anchors[index++]
            return found
        }

        override fun window(start: Int, end: Int): LayoutWindow? {
            val collector = WindowCollector(start, end)
            var index = firstDocumentEndingAtOrAfter(start)
            while (index < documents.size && documents[index].startUtf16 <= end) {
                if (!collector.add(layout.read(index))) return null
                index++
            }
            return collector.finish()
        }

        private fun firstDocumentEndingAtOrAfter(offset: Int): Int {
            var low = 0
            var high = documents.size
            while (low < high) {
                val mid = (low + high) ushr 1
                if (documents[mid].endUtf16 < offset) low = mid + 1 else high = mid
            }
            return low
        }
    }

    /** Gathers the layout of the documents a chapter lies in; false from [add] when the chapter has more blocks or pictures than a layout holds. */
    private inner class WindowCollector(private val start: Int, private val end: Int) {
        private var baseBlock = -1
        private val blocks = ArrayList<RichBlock>()
        private val spans = ArrayList<RichSpan>()
        private val objects = ArrayList<RichObject>()
        private val marks = ArrayList<RichMark>()
        private val tables = ArrayList<RichTable>()
        private var chapterBlocks = 0
        private var chapterObjects = 0
        private var overflow = false

        fun add(piece: DocumentLayoutPiece): Boolean {
            // Only the blocks of the chapter are taken (the blocks are in order): what the chapter is cut from does not grow with the document.
            val first = firstBlockStartingAtOrAfter(piece.blocks, start)
            val last = firstBlockStartingAtOrAfter(piece.blocks, end)
            if (baseBlock < 0) baseBlock = piece.firstBlock + first
            for (index in first until last) blocks += piece.blocks[index]
            chapterBlocks += last - first
            piece.objects.filterTo(objects) { it.offset in start until end }.also { chapterObjects = objects.size }
            piece.marks.filterTo(marks) { it.offset in start..end }
            tables += piece.tables
            if (!overflow) piece.spans.forEach { raw -> if (raw.start >= start && raw.end <= end) resolve(raw)?.let { spans += it } }
            if (spans.size > RichTextLayoutCodec.MAX_SPANS) {
                overflow = true
                spans.clear()
            }
            return chapterBlocks <= RichTextLayoutCodec.MAX_BLOCKS && chapterObjects <= RichTextLayoutCodec.MAX_OBJECTS
        }

        /** The index of the first of [blocks] (in order) that starts at [offset] or after it; the size when none does. */
        private fun firstBlockStartingAtOrAfter(blocks: List<RichBlock>, offset: Int): Int {
            var low = 0
            var high = blocks.size
            while (low < high) {
                val mid = (low + high) ushr 1
                if (blocks[mid].start < offset) low = mid + 1 else high = mid
            }
            return low
        }

        /** [raw] as the layout of the whole book has it: a link or a note reference names the link of the book, or is none (it is left out). */
        private fun resolve(raw: RichSpan): RichSpan? {
            val isLink = raw.kind == RichSpanKind.LINK || raw.kind == RichSpanKind.NOTE_REF
            val ref = if (isLink) resolved.remap(raw.ref) else null
            return when {
                !isLink -> raw
                ref == null -> null
                else -> RichSpan(
                    raw.start,
                    raw.end,
                    raw.kind,
                    text = if (raw.kind == RichSpanKind.NOTE_REF) resolved.noteAnchorId(raw.ref) else raw.text,
                    ref = ref,
                )
            }
        }

        fun finish(): LayoutWindow = LayoutWindow(
            baseBlock = maxOf(baseBlock, 0),
            blocks = blocks,
            spans = spans.sortedWith(compareBy<RichSpan>({ it.start }, { -it.end }, { it.kind.ordinal })),
            objects = objects,
            marks = marks,
            tables = tables,
            spansOverflow = overflow,
        )
    }

    internal companion object {
        /** The visible characters are counted up to every this many characters of the text (a counter of 4 bytes for each). */
        const val VISIBLE_BUCKET_CHARS: Int = 4096
    }
}
