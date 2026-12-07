package dev.shinsou.kmp.plugin.v2

import dev.shinsou.kmp.domain.model.Chapter
import dev.shinsou.kmp.domain.model.SourceKey
import dev.shinsou.kmp.domain.model.encodeExtensionLibraryPublicationUrl
import dev.shinsou.kmp.domain.model.extensionAcquisitionId
import dev.shinsou.kmp.domain.model.extensionPublicationKey
import dev.shinsou.kmp.domain.model.extensionUnitKey
import dev.shinsou.kmp.domain.model.encodeTypedLocalChapterUrl
import dev.shinsou.kmp.plugin.browse.newestFirstSourceOrder

/**
 * How one extension-backed library title moves to another exact source publication.
 *
 * [moved] keeps every matched chapter row (its id, read mark, page and history) and only rewrites
 * its typed compatibility URL to the target unit, so the reader and the detail screen resolve the
 * carried-over progress against the new source. [droppedChapterIds] had no counterpart.
 */
internal data class ExtensionLibraryMigrationPlanV2(
    val libraryUrl: String,
    val moved: List<Chapter>,
    val droppedChapterIds: List<Long>,
)

/**
 * Matches the title's local chapter rows to [targetUnits] (in source order): first by the same
 * normalized chapter title, then by the chapter number the source states (or the title writes). Pure and offline.
 */
internal fun planExtensionLibraryMigrationV2(
    oldChapters: List<Chapter>,
    targetSourceKey: SourceKey,
    targetRemotePublicationId: String,
    targetUnits: List<RemoteUnitV2>,
): ExtensionLibraryMigrationPlanV2 {
    val publicationKey = extensionPublicationKey(targetSourceKey, targetRemotePublicationId)
    val acquisitionId = extensionAcquisitionId(targetSourceKey, targetRemotePublicationId)
    val units = targetUnits.distinctBy(RemoteUnitV2::remoteId)
    val claimedUnits = mutableSetOf<String>()
    // A title the source only wrote from its number (`Chapter 7.5` for 7.5, or one reading the
    // same) says no more than the number: it matches through the number alone, where a number two
    // chapters share decides nothing.
    val byTitle = units.withIndex()
        .filterNot { (_, unit) -> isNumberOnlyTitle(unit.title) }
        .groupBy { titleMatchKey(it.value.title) }
    // A number decides only when it names exactly one chapter on each side: specials, volume
    // labels and alternate versions often repeat a number, and a guess would move read marks.
    val byNumber = units.withIndex()
        // A number the source states decides alone: a title it wrote from that number (`Chapter 7.5`) says no more.
        // A range title (`Chapter 7–8`) is no one chapter's, whatever number the source gives it besides.
        .mapNotNull { indexed ->
            val unit = indexed.value
            if (isRangeTitle(unit.title)) return@mapNotNull null
            (unit.number?.let(::numberKey) ?: unitNumberKey(unit.title).takeIf { unit.number == null })?.let { it to indexed }
        }
        .groupBy({ it.first }, { it.second })
        .filterValues { it.size == 1 }
    val oldNumberCounts = oldChapters.mapNotNull { unitNumberKey(it.name) }.groupingBy { it }.eachCount()

    fun claim(candidates: List<IndexedValue<RemoteUnitV2>>?): IndexedValue<RemoteUnitV2>? =
        candidates?.firstOrNull { it.value.remoteId !in claimedUnits }?.also { claimedUnits += it.value.remoteId }

    // Title matches first for every chapter, so a number match never steals an exact title.
    // A number-only title on either side matches through its number alone (`Chapter 78` is no `Chapter 7–8`).
    val titleMatches = oldChapters.associate { chapter ->
        val title = titleMatchKey(chapter.name)
        chapter.id to claim(byTitle[title].takeIf { title.first.isNotEmpty() && !isNumberOnlyTitle(chapter.name) })
    }
    val moved = mutableListOf<Chapter>()
    val dropped = mutableListOf<Long>()
    oldChapters.forEach { chapter ->
        val match = titleMatches[chapter.id]
            ?: unitNumberKey(chapter.name)
                ?.takeIf { oldNumberCounts[it] == 1 }
                ?.let { number -> claim(byNumber[number]) }
        if (match == null) {
            dropped += chapter.id
            return@forEach
        }
        val unitKey = extensionUnitKey(targetSourceKey, targetRemotePublicationId, match.value.remoteId)
        moved += chapter.copy(
            url = encodeTypedLocalChapterUrl(publicationKey, acquisitionId, unitKey),
            name = match.value.title,
            sourceOrder = dev.shinsou.kmp.plugin.browse.newestFirstSourceOrder(match.index, units.size),
        )
    }
    return ExtensionLibraryMigrationPlanV2(
        libraryUrl = encodeExtensionLibraryPublicationUrl(targetSourceKey, targetRemotePublicationId),
        moved = moved,
        droppedChapterIds = dropped,
    )
}

/**
 * [number] as chapter numbers are compared: `7` for 7.0, `7.5` for 7.5, so a fractional chapter
 * matches only the same fraction, never 7 nor 75. Null for a number that is no chapter's.
 */
private fun numberKey(number: Double): String? = when {
    !number.isFinite() || number < 0 -> null
    number == kotlin.math.floor(number) && number <= Long.MAX_VALUE -> number.toLong().toString()
    else -> number.toString()
}

/**
 * The chapter number a title states plainly, as [numberKey] writes it: a decimal one
 * (`Chapter 7.5`, `Ch. 7.5`, `7.5 …`) too, besides every whole one [unitNumber] reads.
 */
internal fun unitNumberKey(title: String): String? =
    // A number-only title, its decoration (`- 7 -`) aside, is read the way it was classified.
    numberOnlyKey(title) ?: rangeText(title).let { text ->
        // A range (`Chapter 7.5–8.5`, `7-8`) is no one chapter's number: it matches by its whole title only.
        val stated = statedNumber(text)
        if (rangeAtNumber(text, readableNumberAt(stated))) null else stated?.second
    }

/**
 * What a title matches by: its normalized text, and whether it names a range. Normalizing drops the
 * range's separator (`第二〜三章` and `第二三章` both read `第二三章`), so a range never takes a
 * single chapter's read marks, nor one a range's.
 */
private fun titleMatchKey(title: String): Pair<String, Boolean> = normalizedUnitTitle(title) to isRangeTitle(title)

/**
 * Whether [title] names a range of chapters (`Chapter 7–8`, `7 to 8`): no one chapter's number. A
 * range elsewhere in the title (`Chapter 7: The 1939–1945 War`) leaves its chapter number standing.
 */
private fun isRangeTitle(title: String): Boolean = rangeText(title).let { text -> rangeAtNumber(text, readableNumberAt(statedNumber(text))) }

/** [title] as its number and ranges are read: ASCII digits, each run of white space one space (`Vol.  2` reads as `Vol. 2`). */
private fun rangeText(title: String): String = asciiDigits(title).replace(WHITE_SPACE_RUN, " ")

private val WHITE_SPACE_RUN = Regex("""\s+""")

/** Where [stated] stands, when its number can be read: one that cannot (`Chapter 999999999999`) states none. */
private fun readableNumberAt(stated: Pair<IntRange, String?>?): IntRange? = stated?.takeIf { it.second != null }?.first

/**
 * Whether [text] writes a range ([namesRange]) where it states its number ([number], the stated
 * label and number): one in a subtitle names no chapters. A title that states no number counts any
 * range it writes (`Chapters 7–8`), so an unread label never lets a range pass for one chapter.
 */
private fun rangeAtNumber(text: String, number: IntRange?): Boolean =
    RANGE_PATTERNS.any { pattern ->
        pattern.findAll(text).any { range -> number == null || (range.range.first <= number.last && number.first <= range.range.last) }
    }

/**
 * Whether [text] (its digits ASCII) writes a range: two numbers joined by a dash of any kind, a
 * tilde or `to`/`through`/`thru`, bare (`7–8`) or each with the same label (`第7章〜第8章`, `Ch. 7 - Ch. 8`).
 */
private fun namesRange(text: String): Boolean = RANGE_PATTERNS.any { it.containsMatchIn(text) }

private val RANGE_PATTERNS by lazy {
    listOf(
        NUMBER_RANGE,
        LABELED_CJK_RANGE,
        LABELED_LATIN_RANGE,
        SHARED_CJK_RANGE,
        COUNTED_THEN_BARE_CJK_RANGE,
        LATIN_THEN_CJK_RANGE,
        CJK_THEN_LATIN_RANGE,
        BARE_THEN_LABELED_RANGE,
    )
}

/**
 * Where [text] (its digits ASCII) states its number plainly, and that number, decimal or whole: the one it states first,
 * so `Chapter 7: Ch. 7.5 recap` and `7: Ch. 7.5 recap` are chapter 7, never the number a later
 * part of the title names.
 */
private fun statedNumber(text: String): Pair<IntRange, String?>? {
    val decimal = DECIMAL_UNIT_NUMBER.find(text)?.let { match ->
        match.range to match.groupValues.drop(1).firstOrNull(String::isNotEmpty)?.let(::decimalKey)
    }
    val labeled = UNIT_NUMBER.find(text)?.let { match ->
        match.range to parseUnitNumber(match.groupValues[1].ifEmpty { match.groupValues[2] })?.toString()
    }
    val leading = LEADING_NUMBER.find(text)?.let { match -> match.range to match.groupValues[1].toIntOrNull()?.toString() }
    // Where the title states it (its label and number) and, when it can be read, its key.
    return listOfNotNull(decimal, labeled, leading).minByOrNull { it.first.first }
}

/** [text] with full-width digits and decimal points written as ASCII, so `７．５` reads as `7.5`. */
private fun asciiDigits(text: String): String = buildString {
    // Every decimal digit (full-width, Arabic-Indic, Devanagari, the mathematical ones beyond the
    // BMP …) as its ASCII digit, read by code point so a surrogate pair is one character.
    var index = 0
    while (index < text.length) {
        val char = text[index]
        val low = text.getOrNull(index + 1)
        if (char.isHighSurrogate() && low != null && low.isLowSurrogate()) {
            val digit = supplementaryDigit(char, low)
            if (digit != null) append('0' + digit) else append(char).append(low)
            index += 2
            continue
        }
        append(
            when {
                char.isDigit() -> '0' + char.digitToInt()
                char == '．' -> '.'
                // Every kind of space (a non-breaking one included) as a plain one, so `7 to 8` reads as a range.
                char.isWhitespace() || char in EXTRA_SPACES -> ' '
                else -> char
            },
        )
        index++
    }
}

/**
 * The value of a decimal digit outside the BMP ([high] + [low]), or null for any other character:
 * the Unicode blocks of decimal digits there run in tens from their zero.
 */
private fun supplementaryDigit(high: Char, low: Char): Int? {
    val codePoint = 0x10000 + ((high.code - 0xD800) shl 10) + (low.code - 0xDC00)
    return SUPPLEMENTARY_DIGIT_ZEROS.firstNotNullOfOrNull { (zero, count) ->
        (codePoint - zero).takeIf { it in 0 until count }?.rem(DECIMAL_BASE)
    }
}

private const val DECIMAL_BASE = 10

/** Zero of each run of decimal digits beyond the BMP, and its length: mathematical digits (five runs of ten) and others. */
private val SUPPLEMENTARY_DIGIT_ZEROS = listOf(
    0x1D7CE to 50, // MATHEMATICAL BOLD … MONOSPACE DIGIT ZERO..NINE
    0x104A0 to 10, // OSMANYA
    0x11066 to 10, // BRAHMI
    0x1E950 to 10, // ADLAM
    0x1FBF0 to 10, // SEGMENTED DIGITS
)

/**
 * Whether [title] is a chapter number and nothing else (`Chapter 7.5`, `Ch. 07.50`, `7`, `第五章`):
 * it then matches only through that number, where a number two chapters share decides nothing.
 */
internal fun isNumberOnlyTitle(title: String): Boolean = numberOnlyMatch(title) != null

/**
 * [title] read as a number-only title: its decoration gone ([normalizedUnitTitle]), but only when
 * it writes one number, so a range (`7–8`, which would read as `78`) is never taken for one.
 */
private fun numberOnlyMatch(title: String): MatchResult? {
    val text = asciiDigits(title)
    // Two numbers (`7 8`), or a range written in words that normalizing would join (`第二〜三章`), are no one number.
    if (DIGIT_GROUP.findAll(text).count() > 1 || namesRange(text)) return null
    return NUMBER_ONLY_TITLE.matchEntire(normalizedUnitTitle(text))
}

/** Unicode `White_Space` characters [Char.isWhitespace] leaves out on some platforms (NEXT LINE). */
private const val EXTRA_SPACES = "\u0085"

/** A dash of any kind (hyphens, figure dash, en, em and two- and three-em dashes, minus, the small, vertical and full-width ones, the swung dash) or a tilde. */
private const val RANGE_MARKS = "\\-\u2010\u2011\u2012\u2013\u2014\u2015\u2212\uFE58\uFE63\uFF0D\u2E3A\u2E3B\u2053\uFE31\uFE32~\u223C\u301C\uFF5E"
private const val RANGE_JOIN = """(?:\s*[${RANGE_MARKS}]\s*|\s+(?:to|through|thru)\s+)"""
private val NUMBER_RANGE = Regex("""\d+(?:\.\d+)?${RANGE_JOIN}\d""", RegexOption.IGNORE_CASE)
/** The labels a Latin title writes before a chapter number, longest first; the same everywhere it is read. */
private const val UNIT_LABELS = "chapter|chap|ch|episode|ep"

/** A label as a word of its own: the `ch` ending `Patch` or the `ep` in `Step` is no label. */
private const val UNIT_LABEL = """(?<![A-Za-z])(?:$UNIT_LABELS)"""

/** `第二〜三章`, `第2-3話`: one counter after both numbers. */
private val SHARED_CJK_RANGE = Regex(
    """第\s*[\d零〇一二三四五六七八九十百千两兩]+(?:\.\d+)?${RANGE_JOIN}第?\s*[\d零〇一二三四五六七八九十百千两兩]+(?:\.\d+)?\s*[章話话回節节卷集篇]""",
    RegexOption.IGNORE_CASE,
)

/** `第7章〜第8章`, `7話-8話`, `第七章～第八章`, `第7章〜第8集`: a counter after each number, alike or not. */
private val LABELED_CJK_RANGE = Regex(
    """[\d零〇一二三四五六七八九十百千两兩]+(?:\.\d+)?\s*[章話话回節节卷集篇]${RANGE_JOIN}第?\s*[\d零〇一二三四五六七八九十百千两兩]+(?:\.\d+)?\s*[章話话回節节卷集篇]""",
    RegexOption.IGNORE_CASE,
)
/**
 * `Ch. 7 - Ch. 8`, `Episode 7 to Episode 8`, `Chapter 7–Ch. 8`, `Chapter 7–Ch8`: a label before each number, spelt
 * alike or not (a range either way, so it never takes one chapter's progress).
 */
private val LABELED_LATIN_RANGE = Regex(
    """\b(?:$UNIT_LABELS)\.?\s*\d+(?:\.\d+)?${RANGE_JOIN}(?:$UNIT_LABELS)\.?\s*\d""",
    RegexOption.IGNORE_CASE,
)

/** `第7話〜8`, `7章-8`: a counter after the first number only, the second bare. */
private val COUNTED_THEN_BARE_CJK_RANGE = Regex(
    """[\d零〇一二三四五六七八九十百千两兩]+(?:\.\d+)?\s*[章話话回節节卷集篇]${RANGE_JOIN}第?\s*[\d零〇一二三四五六七八九十百千两兩]+(?:\.\d+)?(?![\d零〇一二三四五六七八九十百千两兩.])""",
    RegexOption.IGNORE_CASE,
)

/** One end of a range written the CJK way: `第8話`, `第8`, `8話`. */
private const val CJK_RANGE_END =
    """(?:第\s*[\d零〇一二三四五六七八九十百千两兩]+(?:\.\d+)?\s*[章話话回節节卷集篇]?|[\d零〇一二三四五六七八九十百千两兩]+(?:\.\d+)?\s*[章話话回節节卷集篇])"""

/** One end of a range written the Latin way: `Chapter 7`, `Ch. 7`, `Ep7`. */
private const val LATIN_RANGE_END = """(?<![A-Za-z])(?:$UNIT_LABELS)\.?\s*\d+(?:\.\d+)?"""

/** `Chapter 7 to 第8話`: a Latin label on the first number, a CJK one on the second. */
private val LATIN_THEN_CJK_RANGE = Regex("""$LATIN_RANGE_END$RANGE_JOIN$CJK_RANGE_END""", RegexOption.IGNORE_CASE)

/** `第7話 to Chapter 8`: a CJK label on the first number, a Latin one on the second. */
private val CJK_THEN_LATIN_RANGE = Regex("""$CJK_RANGE_END$RANGE_JOIN$LATIN_RANGE_END""", RegexOption.IGNORE_CASE)

/**
 * `7 to 第8話`, `7 - Chapter 8`: a bare first number, a labelled second one. Only a number that no
 * word or label leads (`Vol.2 - Chapter 8` is volume 2's chapter 8, not a range).
 */
private val BARE_THEN_LABELED_RANGE = Regex(
    """(?<![\p{L}\d.])(?<![\p{L}.]\s)\d+(?:\.\d+)?$RANGE_JOIN(?:$CJK_RANGE_END|$LATIN_RANGE_END)""",
    RegexOption.IGNORE_CASE,
)

private val DIGIT_GROUP = Regex("""[0-9]+(?:\.[0-9]+)?""")

/** The number of a number-only title ([isNumberOnlyTitle]), as [unitNumberKey] writes it; null for any other title. */
private fun numberOnlyKey(title: String): String? {
    val match = numberOnlyMatch(title) ?: return null
    val (latin, cjkDigits, cjkWords) = match.destructured
    return when {
        latin.isNotEmpty() -> decimalKey(latin)
        cjkDigits.isNotEmpty() -> decimalKey(cjkDigits)
        else -> unitNumber("第${cjkWords}章")?.toString()
    }
}

/**
 * A number-only title as [normalizedUnitTitle] reads it, the same reading title matching uses: its
 * decoration (`Chapter 7.5!`, `- 7 -`) is gone there too, so it never tells two numbers apart.
 */
private val NUMBER_ONLY_TITLE = Regex(
    // `7話` too: a counter after the number says no more than `第7話`.
    """(?:$UNIT_LABELS)?([0-9]+(?:\.[0-9]+)?)|第?(?:([0-9]+(?:\.[0-9]+)?)|([零〇一二兩两三四五六七八九十百千]+))[章話话回節节卷集篇]""",
)

/**
 * A decimal a title writes, as [numberKey] writes the same number, read from its digits (never
 * through a [Double], which would round `7.0000000000000001` to 7): `07.50` is `7.5`, `7.0` is `7`.
 */
private fun decimalKey(text: String): String {
    val (whole, fraction) = text.replace('．', '.').split('.', limit = 2).let { it[0] to it.getOrElse(1) { "" } }
    val integer = whole.trimStart('0').ifEmpty { "0" }
    val decimals = fraction.trimEnd('0')
    return if (decimals.isEmpty()) integer else "$integer.$decimals"
}

private val DECIMAL_UNIT_NUMBER =
    Regex(
        """$UNIT_LABEL\.?\s*(\d+\.\d+)(?!\.?\d)|^\s*(\d+\.\d+)(?!\.?\d)$NOT_LATIN_LETTER|第\s*(\d+\.\d+)\s*[章話话回節节卷集篇]""",
        RegexOption.IGNORE_CASE,
    )

/** `Chapter 7`, `Chapter 7.5`: the title of a chapter its source names only by number. */
internal fun numberedUnitTitle(number: Double): String =
    "Chapter " + if (number == kotlin.math.floor(number) && number <= Long.MAX_VALUE) number.toLong().toString() else number.toString()

/**
 * [value] as titles are compared: lower case, letters and digits only, except a decimal point
 * between two digits, so `Chapter 7.5` never reads as `Chapter 75`, and a space between two digit
 * groups anything else parted, so `Chapter 7–8` never reads as `Chapter 78`.
 */
internal fun normalizedUnitTitle(value: String): String {
    // Every script's digits as ASCII first (`𝟟` beyond the BMP too, one code point read as one
    // digit): a digit no `Char` reads as one would otherwise vanish, and `𝟟–𝟠` read as `78`.
    val text = asciiDigits(value).lowercase()
    return buildString {
        var parted = false
        text.forEachIndexed { index, char ->
            when {
                // `〇` is a number letter, no letter nor digit: `第二〇二章` is never `第二二章`.
                char.isLetterOrDigit() || char == '〇' -> {
                    if (parted && char.isDigit() && lastOrNull()?.isDigit() == true) append(' ')
                    append(char)
                    parted = false
                }
                char in DECIMAL_POINTS && text.getOrNull(index - 1)?.isDigit() == true &&
                    text.getOrNull(index + 1)?.isDigit() == true -> append('.')
                else -> parted = true
            }
        }
    }
}

private const val DECIMAL_POINTS = ".．"

/** The most digits written one by one that still fit a chapter number. */
private const val MAX_POSITIONAL_DIGITS = 9
private val CJK_DIGITS = mapOf('零' to 0, '〇' to 0, '一' to 1, '二' to 2, '兩' to 2, '两' to 2, '三' to 3, '四' to 4,
    '五' to 5, '六' to 6, '七' to 7, '八' to 8, '九' to 9)
private val CJK_UNITS = mapOf('十' to 10, '百' to 100, '千' to 1000)

/** [text], CJK digits written one by one (`二〇二`), read by position; null for anything else or too long. */
private fun positionalCjkNumber(text: String): Int? =
    if (text.isEmpty() || text.length > MAX_POSITIONAL_DIGITS || text.any { it !in CJK_DIGITS }) null
    else text.fold(0) { number, c -> number * 10 + CJK_DIGITS.getValue(c) }

/** A whole number only: `7.5` (or `7．5`) is no chapter 7, nor is any shorter run of its digits. */
private const val NOT_FRACTION = """(?![.．]?\d)"""
private val UNIT_NUMBER = Regex("""第\s*([0-9０-９零〇一二兩两三四五六七八九十百千]+)\s*[章話话回節节卷集篇]|$UNIT_LABEL\.?\s*(\d+)$NOT_FRACTION""", RegexOption.IGNORE_CASE)
/**
 * Not followed by a Latin letter, by block (Basic Latin, the ordinal indicators `ª` `º`, Latin-1
 * Supplement, Extended-A/B, IPA, spacing modifiers, phonetic extensions and their modifier letters
 * such as `ᵉ`, Extended Additional, super- and subscript letters, Extended-C/D/E, full-width): a
 * leading number glued to a Latin word (`2nd Season`, `2ème`, `2ᵉ saison`, `1º`, `3.5D`) is an
 * ordinal or a name, no chapter number. A CJK counter after it (`7話`) still makes it one.
 */
private const val NOT_LATIN_LETTER =
    """(?![A-Za-z\u00AA\u00BA\u00C0-\u00D6\u00D8-\u00F6\u00F8-\u02FF\u1D00-\u1DBF\u1E00-\u1EFF\u2071\u207F\u2090-\u209C\u2C60-\u2C7F\uA720-\uA7FF\uAB30-\uAB6F\uFF21-\uFF3A\uFF41-\uFF5A])"""
private val LEADING_NUMBER = Regex("""^\s*(\d+)$NOT_FRACTION$NOT_LATIN_LETTER""")

/** The chapter number a title states, if it states one plainly. */
internal fun unitNumber(title: String): Int? {
    UNIT_NUMBER.find(title)?.let { match ->
        val raw = match.groupValues[1].ifEmpty { match.groupValues[2] }
        return parseUnitNumber(raw)
    }
    return LEADING_NUMBER.find(title)?.groupValues?.get(1)?.toIntOrNull()
}

private fun parseUnitNumber(raw: String): Int? {
    val ascii = raw.map { c -> if (c in '０'..'９') '0' + (c - '０') else c }.joinToString("")
    ascii.toIntOrNull()?.let { return it }
    val digits = CJK_DIGITS
    val units = CJK_UNITS
    // Digits written one by one (`二〇二` for 202) are read by position, as Arabic ones are.
    if (ascii.none { it in units }) return positionalCjkNumber(ascii)
    var total = 0
    var current = 0
    for (c in ascii) {
        when (c) {
            // Two digits in a row before a unit (`二三百`) is no number written with units.
            in digits -> if (current != 0 && digits.getValue(c) != 0) return null else current = digits.getValue(c)
            in units -> {
                total += (if (current == 0) 1 else current) * units.getValue(c)
                current = 0
            }
            else -> return null
        }
    }
    // A written zero (`第零章`, `第〇章`) is chapter 0, as `0` is; anything else that sums to nothing is no number.
    return (total + current).takeIf { it > 0 || ascii.all { c -> c == '零' || c == '〇' } }
}
