package dev.shinsou.kmp.ui.reader

/**
 * The horizontal characters that have a character of their own for vertical text, the vertical presentation forms of Unicode
 * (docs/architecture/0010 section 3.12.3): what a vertical text draws in their place. Characters that are not in the table and
 * are turned a quarter turn (the long vowel mark, the wave dash, arrows) are drawn rotated.
 */
internal object VerticalPunctuation {
    private val forms: Map<Int, Int> = mapOf(
        0xFF0C to 0xFE10, 0x3001 to 0xFE11, 0x3002 to 0xFE12,
        0xFF1A to 0xFE13, 0xFF1B to 0xFE14, 0xFF01 to 0xFE15,
        0xFF1F to 0xFE16, 0x3016 to 0xFE17, 0x3017 to 0xFE18,
        0x2026 to 0xFE19, 0x2025 to 0xFE30, 0x2014 to 0xFE31,
        0x2013 to 0xFE32, 0xFF3F to 0xFE33, 0xFF08 to 0xFE35,
        0xFF09 to 0xFE36, 0xFF5B to 0xFE37, 0xFF5D to 0xFE38,
        0x3014 to 0xFE39, 0x3015 to 0xFE3A, 0x3010 to 0xFE3B,
        0x3011 to 0xFE3C, 0x300A to 0xFE3D, 0x300B to 0xFE3E,
        0x3008 to 0xFE3F, 0x3009 to 0xFE40, 0x300C to 0xFE41,
        0x300D to 0xFE42, 0x300E to 0xFE43, 0x300F to 0xFE44,
    )

    private val reverse: Map<Int, Int> = forms.entries.associate { (horizontal, vertical) -> vertical to horizontal }

    /** The vertical form of [codePoint], or null when it has none. */
    fun verticalForm(codePoint: Int): Int? = forms[codePoint]

    /**
     * The characters whose vertical form is not drawn although the table has one: the en and em dash. Their forms (U+FE32, U+FE31) are
     * drawn as horizontal strokes by the font the desktop falls back to (docs/architecture/0010 section 6.1), so the dash is turned instead.
     */
    private val turnedInstead: Set<Int> = setOf(0x2013, 0x2014)

    /** The form [codePoint] is drawn as when the vertical forms are used, or null when it is turned or left as it is. */
    fun drawnForm(codePoint: Int): Int? = if (codePoint in turnedInstead) null else forms[codePoint]

    /** The horizontal character a vertical form is the form of; null for a character that is not one. */
    fun horizontalForm(codePoint: Int): Int? = reverse[codePoint]

    /** The horizontal characters that have a vertical form. */
    val horizontalCharacters: Set<Int> get() = forms.keys
}

/**
 * [text] with the vertical presentation forms in it changed back to the horizontal characters they stand for: what a text some
 * converters wrote for vertical use is shown as in horizontal text. Only what is shown changes; the text itself does not.
 */
internal fun horizontalPunctuation(text: String): String {
    if (text.none { VerticalPunctuation.horizontalForm(it.code) != null }) return text
    return buildString(text.length) {
        text.forEach { character -> append(VerticalPunctuation.horizontalForm(character.code)?.toChar() ?: character) }
    }
}

/** How a run of ASCII characters is set in vertical text. */
internal enum class VerticalRunSetting {
    /** Side by side in the width of one cell (tate-chu-yoko). */
    COMBINED,

    /** One character, upright in its cell. */
    UPRIGHT,

    /** Turned a quarter turn, as a word of Latin letters is. */
    ROTATED,
}

private const val TCY_MIN_DIGITS = 2
private const val TCY_MAX_CHARS = 4

/**
 * How the run [run] of ASCII letters, digits and signs, standing between characters that are not any of those, is set
 * (docs/architecture/0010 section 3.12.3): two to four digits are combined (`12` in 第12話, `2026` in 2026年), one is upright,
 * more are turned; a pair of `!` and `?` is combined; anything with a letter in it, or with signs among its digits, is turned.
 */
internal fun verticalRunSetting(run: String): VerticalRunSetting = when {
    run.isEmpty() -> VerticalRunSetting.ROTATED
    run.all { it in '0'..'9' } -> when {
        run.length == 1 -> VerticalRunSetting.UPRIGHT
        run.length in TCY_MIN_DIGITS..TCY_MAX_CHARS -> VerticalRunSetting.COMBINED
        else -> VerticalRunSetting.ROTATED
    }
    run.all { it == '!' || it == '?' } -> when (run.length) {
        1 -> VerticalRunSetting.UPRIGHT
        2 -> VerticalRunSetting.COMBINED
        else -> VerticalRunSetting.ROTATED
    }
    else -> VerticalRunSetting.ROTATED
}

/** The most characters of a marked span (tate-chu-yoko in the text's layout) that are combined into one cell; longer ones are turned. */
internal const val TCY_SPAN_MAX_CHARS: Int = TCY_MAX_CHARS

/** The narrowest a combined run is squeezed to, as a share of its natural width; narrower than that it is turned instead. */
internal const val TCY_MIN_SCALE: Float = 0.5f

/**
 * How far a run [naturalWidth] wide is squeezed to be [cell] wide: not at all when it fits, and null when it would have to be
 * squeezed to less than [TCY_MIN_SCALE], when it is turned instead.
 */
internal fun tateChuYokoScale(naturalWidth: Int, cell: Int): Float? {
    if (naturalWidth <= cell || naturalWidth <= 0) return 1f
    val scale = cell.toFloat() / naturalWidth
    return if (scale < TCY_MIN_SCALE) null else scale
}
