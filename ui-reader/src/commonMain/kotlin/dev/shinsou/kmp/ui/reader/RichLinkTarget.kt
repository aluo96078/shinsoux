package dev.shinsou.kmp.ui.reader

import dev.shinsou.kmp.domain.content.RichSpanKind

/**
 * Where a link of a rich text leads (docs/architecture/0010 section 3.2): [offset] of the chapter [unitId] (null: the chapter
 * being read). A [note] is a note reference: its text is shown in a popup, with a way to go to it.
 */
internal class RichLinkTarget(val unitId: String?, val offset: Int, val note: Boolean)

/**
 * The link at [offset] of the text, the innermost when links are nested; null where there is none, and for a link to another
 * website, which the reader shows underlined but does not open (the local reader has no network).
 */
internal fun richLinkAt(index: RichLayoutIndex, offset: Int): RichLinkTarget? {
    val block = index.firstBlockEndingAfter(offset)
    if (block >= index.blocks.size || index.blocks[block].start > offset) return null
    return index.spansOf(block).asSequence()
        .map { index.layout.spans[it] }
        .filter { (it.kind == RichSpanKind.LINK || it.kind == RichSpanKind.NOTE_REF) && offset >= it.start && offset < it.end }
        .mapNotNull { span ->
            index.layout.links.getOrNull(span.ref)?.takeIf { it.url == null }
                ?.let { RichLinkTarget(it.unitId, it.offset, note = span.kind == RichSpanKind.NOTE_REF) }
        }
        .lastOrNull()
}

/** The longest note shown in a popup: a note is a few lines, and a target that is a whole chapter is not one. */
private const val NOTE_MAX_CHARS = 1_500

/**
 * The text of the note that begins at [offset] of [text]: the line that holds the offset, or the next one, without the
 * characters of pictures. Blank when there is no text there.
 */
internal fun richNoteText(text: String, index: RichLayoutIndex, offset: Int): String {
    val block = index.blocks.getOrNull(index.firstBlockEndingAfter(offset)) ?: return ""
    val from = maxOf(block.start, offset.coerceAtMost(block.end))
    return text.substring(from.coerceAtLeast(block.start), block.end)
        .replace("\uFFFC", "")
        .trim()
        .take(NOTE_MAX_CHARS)
}
