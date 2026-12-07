package dev.shinsou.kmp.content.acquisition

/*
 * How the outline detector and the split planner read a text that may be a [PagedText] of a gigabyte
 * (docs/architecture/0011 section 3.3, pass 3): by the line and by the block, never by a call per character
 * where a page or a string can answer for a range.
 */

/** The index of the first [char] at or after [startIndex], or -1; a page of a [PagedText] is scanned as an array. */
public fun CharSequence.indexOfChar(char: Char, startIndex: Int): Int = when (this) {
    is String -> indexOf(char, startIndex)
    is PagedText -> indexOf(char, startIndex)
    else -> {
        var index = startIndex.coerceAtLeast(0)
        while (index < length && this[index] != char) index++
        if (index < length) index else -1
    }
}

/** Copies [count] characters from [start] into [destination] from index 0. */
internal fun CharSequence.readChars(start: Int, destination: CharArray, count: Int) {
    when (this) {
        is String -> toCharArray(destination, 0, start, start + count)
        is PagedText -> copyTo(start, destination, 0, count)
        else -> for (offset in 0 until count) destination[offset] = this[start + offset]
    }
}

/** The characters of `[start, end)` as a string. */
public fun CharSequence.readText(start: Int, end: Int): String = subSequence(start, end).toString()
