package dev.shinsou.kmp.ui.reader

/**
 * How a character is set in vertical text (docs/architecture/0010 section 3.12.3), after the Vertical_Orientation of Unicode
 * UAX #50 (Unicode 15.1) grouped by what the reader has to do with it.
 */
internal enum class VerticalOrientation {
    /** Upright in its cell: ideographs, kana, hangul, fullwidth letters and digits, symbols (UAX #50 `U`). */
    UPRIGHT,

    /** Upright, but a different glyph or a different place in the cell is wanted: ideographic stops and commas, small kana (`Tu`). */
    UPRIGHT_VARIANT,

    /** Turned a quarter turn unless the vertical form of it is used: brackets, dashes, ellipses, the long vowel mark (`Tr`). */
    ROTATED_VARIANT,

    /** Turned a quarter turn; strings of them are set together (`R`): Latin, Greek, Cyrillic, digits, ASCII punctuation. */
    ROTATED,
}

/** The orientation of [codePoint]. */
internal fun verticalOrientationOf(codePoint: Int): VerticalOrientation = when {
    codePoint < LATIN_1_END -> if (codePoint in UPRIGHT_LATIN_1) VerticalOrientation.UPRIGHT else VerticalOrientation.ROTATED
    codePoint in VARIANT_ROTATED -> VerticalOrientation.ROTATED_VARIANT
    codePoint in 0x2190..0x21FF -> VerticalOrientation.ROTATED_VARIANT
    codePoint in 0x2000..0x2BFF -> generalPunctuationOrSymbol(codePoint)
    codePoint in 0x3000..0x30FF -> cjkSymbolOrKana(codePoint)
    codePoint in 0xFF00..0xFFEF -> fullwidthForm(codePoint)
    inAny(UPRIGHT_BLOCKS, codePoint) -> VerticalOrientation.UPRIGHT
    isUprightPlane(codePoint) -> VerticalOrientation.UPRIGHT
    else -> VerticalOrientation.ROTATED
}

private const val LATIN_1_END = 0x100

/** The Latin-1 characters that stand upright: section, copyright, registered, plus-minus, fractions, multiply, divide. */
private val UPRIGHT_LATIN_1: Set<Int> = setOf(0xA7, 0xA9, 0xAE, 0xB1, 0xBC, 0xBD, 0xBE, 0xD7, 0xF7)

/** Characters that are turned unless the vertical form of them is used and that are not in the blocks below: dashes, ellipses. */
private val VARIANT_ROTATED: Set<Int> = setOf(0x2013, 0x2014, 0x2015, 0x2025, 0x2026)

private val UPRIGHT_BLOCKS: List<IntRange> = listOf(
    0x1100..0x11FF, // Hangul Jamo
    0x2E80..0x2FDF, // CJK radicals, Kangxi radicals
    0x2FF0..0x2FFF, // Ideographic description characters
    0x3100..0x318F, // Bopomofo, Hangul compatibility Jamo
    0x3190..0x31EF, // Kanbun, Bopomofo extended, CJK strokes
    0x31F0..0x31FF, // Katakana phonetic extensions
    0x3200..0x33FF, // Enclosed CJK letters, CJK compatibility
    0x3400..0x4DBF, // CJK extension A
    0x4DC0..0x4DFF, // Hexagram symbols
    0x4E00..0x9FFF, // CJK unified ideographs
    0xA000..0xA4CF, // Yi
    0xAC00..0xD7AF, // Hangul syllables
    0xE000..0xF8FF, // Private use (outer characters of CJK fonts)
    0xF900..0xFAFF, // CJK compatibility ideographs
    0xFE10..0xFE1F, // Vertical forms
    0xFE30..0xFE6F, // CJK compatibility forms and small form variants
)

private fun inAny(ranges: List<IntRange>, codePoint: Int): Boolean = ranges.any { codePoint in it }

private fun isUprightPlane(codePoint: Int): Boolean =
    codePoint in 0x1B000..0x1B16F || codePoint in 0x1F000..0x1FAFF || codePoint in 0x20000..0x3FFFF

private fun generalPunctuationOrSymbol(codePoint: Int): VerticalOrientation = when (codePoint) {
    in 0x2016..0x2016, in 0x2020..0x2021, in 0x2030..0x2031, in 0x203B..0x203C, in 0x2047..0x2049 -> VerticalOrientation.UPRIGHT
    in 0x2460..0x2BFF -> VerticalOrientation.UPRIGHT
    else -> VerticalOrientation.ROTATED
}

private val CJK_SYMBOL_ROTATED_VARIANT = (0x3008..0x3011) + (0x3014..0x301F) + listOf(0x3030, 0x30A0, 0x30FC)

private val SMALL_KANA: Set<Int> = setOf(
    0x3041, 0x3043, 0x3045, 0x3047, 0x3049, 0x3063, 0x3083, 0x3085, 0x3087, 0x308E, 0x3095, 0x3096,
    0x30A1, 0x30A3, 0x30A5, 0x30A7, 0x30A9, 0x30C3, 0x30E3, 0x30E5, 0x30E7, 0x30EE, 0x30F5, 0x30F6,
    0x31F0, 0x31F1, 0x31F2, 0x31F3, 0x31F4, 0x31F5, 0x31F6, 0x31F7, 0x31F8, 0x31F9, 0x31FA, 0x31FB, 0x31FC, 0x31FD, 0x31FE, 0x31FF,
)

private fun cjkSymbolOrKana(codePoint: Int): VerticalOrientation = when {
    codePoint == 0x3001 || codePoint == 0x3002 || codePoint == 0x309B || codePoint == 0x309C -> VerticalOrientation.UPRIGHT_VARIANT
    codePoint in SMALL_KANA -> VerticalOrientation.UPRIGHT_VARIANT
    codePoint in CJK_SYMBOL_ROTATED_VARIANT -> VerticalOrientation.ROTATED_VARIANT
    else -> VerticalOrientation.UPRIGHT
}

private val FULLWIDTH_ROTATED_VARIANT: Set<Int> = setOf(
    0xFF08, 0xFF09, 0xFF0D, 0xFF1A, 0xFF1B, 0xFF1D, 0xFF3B, 0xFF3D, 0xFF3F, 0xFF5B, 0xFF5C, 0xFF5D, 0xFF5E, 0xFF5F, 0xFF60,
)

private val FULLWIDTH_UPRIGHT_VARIANT: Set<Int> = setOf(0xFF01, 0xFF0C, 0xFF0E, 0xFF1F)

private fun fullwidthForm(codePoint: Int): VerticalOrientation = when (codePoint) {
    in FULLWIDTH_ROTATED_VARIANT -> VerticalOrientation.ROTATED_VARIANT
    in FULLWIDTH_UPRIGHT_VARIANT -> VerticalOrientation.UPRIGHT_VARIANT
    else -> VerticalOrientation.UPRIGHT
}

/**
 * Whether [codePoint] joins the character before it into one cluster that is set as one: a combining mark, a variation selector, a
 * zero-width joiner, a skin tone modifier. Enough of grapheme clustering for running text; what is not covered is a cluster of its own.
 */
internal fun isClusterExtender(codePoint: Int): Boolean = when (codePoint) {
    in 0x0300..0x036F, in 0x1AB0..0x1AFF, in 0x1DC0..0x1DFF, in 0x20D0..0x20FF -> true
    in 0x3099..0x309A, in 0xFE00..0xFE0F, in 0xFE20..0xFE2F, 0x200D, in 0x1F3FB..0x1F3FF, in 0xE0100..0xE01EF, in 0xE0020..0xE007F -> true
    else -> false
}

/** The characters that may not begin a column (line-start prohibition, kinsoku): closing marks, stops, the long vowel mark, small kana. */
private val NO_START: Set<Int> = buildSet {
    "、。，．）」』】〕》〉！？：；ー…‥ゝゞ々）〗〙〛｝］,.)]!?:;".forEach { add(it.code) }
    addAll(SMALL_KANA.filter { it < 0x31F0 })
}

/** The characters that may not end a column (line-end prohibition): opening marks. */
private val NO_END: Set<Int> = "（「『【〔《〈〖〘〚｛［([{".map { it.code }.toSet()

/** The stops and commas that may hang below the end of a column when it is full (burasage). */
private val HANGING: Set<Int> = "、。，．".map { it.code }.toSet()

internal fun verticalNoStart(codePoint: Int): Boolean = codePoint in NO_START

internal fun verticalNoEnd(codePoint: Int): Boolean = codePoint in NO_END

internal fun verticalMayHang(codePoint: Int): Boolean = codePoint in HANGING
