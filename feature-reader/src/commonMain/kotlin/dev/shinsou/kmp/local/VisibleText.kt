package dev.shinsou.kmp.local

import dev.shinsou.kmp.domain.model.TextQuote

/** The character that stands for a picture in the canonical text of a rich book (docs/architecture/0010 section 3.1). */
internal const val OBJECT_CHAR: Char = '\uFFFC'

/**
 * [source] without its object characters, with where each remaining character was: what a text that has no pictures (an EPUB's
 * quote, say) is searched in.
 */
internal class VisibleText(source: String) {
    val text: String
    private val offsets: IntArray

    init {
        val kept = IntArray(source.length)
        var count = 0
        val builder = StringBuilder(source.length)
        source.forEachIndexed { index, char ->
            if (char != OBJECT_CHAR) {
                builder.append(char)
                kept[count++] = index
            }
        }
        text = builder.toString()
        offsets = kept.copyOf(count)
    }

    /** The offset in the source of the character at [index] of [text]. */
    fun sourceOffset(index: Int): Int = offsets[index]

    /** The index in [text] of the first character at or after the [sourceOffset] of the source. */
    fun indexOfSource(sourceOffset: Int): Int {
        var low = 0
        var high = offsets.size
        while (low < high) {
            val middle = (low + high) ushr 1
            if (offsets[middle] < sourceOffset) low = middle + 1 else high = middle
        }
        return low.coerceAtMost((offsets.size - 1).coerceAtLeast(0))
    }
}

/** The quote of [text] from [start] to [end], with the characters around it and its number among equal ones. */
internal fun quoteOfRange(text: String, start: Int, end: Int): TextQuote {
    val exact = text.substring(start, end)
    var prefix = text.substring((start - QUOTE_CONTEXT_CHARS).coerceAtLeast(0), start)
    if (prefix.isNotEmpty() && prefix.first().isLowSurrogate()) prefix = prefix.drop(1)
    var suffix = text.substring(end, (end + QUOTE_CONTEXT_CHARS).coerceAtMost(text.length))
    if (suffix.isNotEmpty() && suffix.last().isHighSurrogate()) suffix = suffix.dropLast(1)
    val probe = TextQuote(exact, prefix, suffix, occurrence = 0)
    var occurrence = 0
    var index = text.indexOf(exact)
    while (index in 0 until start) {
        if (probe.matchesAt(text, index)) occurrence++
        index = text.indexOf(exact, index + 1)
    }
    return probe.copy(occurrence = occurrence)
}

private const val QUOTE_CONTEXT_CHARS: Int = 32
