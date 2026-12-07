package dev.shinsou.kmp.files

/**
 * Whether every half of a character written as two (an emoji) has its other half. Storage encodes
 * text as UTF-8, which replaces or refuses such a half: a value holding one cannot be stored as it
 * is, so a store treats it as unreadable rather than keep another value in its place.
 */
public fun String.isWholeText(): Boolean = indices.all { index ->
    val char = this[index]
    when {
        char.isHighSurrogate() -> index + 1 < length && this[index + 1].isLowSurrogate()
        char.isLowSurrogate() -> index > 0 && this[index - 1].isHighSurrogate()
        else -> true
    }
}
