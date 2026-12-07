package dev.shinsou.kmp.content.acquisition

/** The family of pattern a heading line matched; the scorer weighs each family differently. */
internal enum class TextOutlineHeadingKind { CJK_NUMBERED, SPECIAL, KOREAN, LATIN, MARKDOWN, BARE_NUMBER }

/**
 * One line read as a heading by [TextOutlinePatterns].
 *
 * [signature] is the shape of the line with its number abstracted away: headings of one shape
 * (`第D章`) form a cluster whose numbers are expected to count up. [titleTail] is what follows
 * the number and unit (empty for none), kept to judge whether the line reads like a sentence.
 */
@Suppress("LongParameterList") // A record of one recognized line; only markdownDepth has a default.
internal data class ParsedHeading(
    val kind: TextOutlineHeadingKind,
    val level: TextOutlineLevel,
    val number: Int?,
    val title: String,
    val titleTail: String,
    val signature: String,
    val directTitle: Boolean,
    val markdownDepth: Int = 0,
    /** Characters of a trailing bracketed author note (`（第三更）`) the line ends with; [titleTail] excludes them. */
    val annotationLength: Int = 0,
    /** The volume part of a `第X卷 name 第N章 title` line, whose [title] is then the chapter part only. */
    val volumeTitle: String? = null,
    /** Which volume [volumeTitle] names (its number and unit), so a restart of chapter numbers can be told. */
    val volumeKey: String? = null,
    /**
     * The line wears something a heading rarely does (a closing `。`, a bracket pair, a decoration, a book name before it):
     * it is a heading only when its shape forms a regular cluster of its own, never on its own merits ([TextOutlineDecorations]).
     */
    val needsCluster: Boolean = false,
    /**
     * The name before the number when nothing but a space (or nothing at all) sets it off from the heading (`書名 第12章 標題`, `書名第12集`): it is
     * a title of the book only when the same name begins several headings, which the outline checks ([TextOutlineDecorations]).
     */
    val loosePrefix: String? = null,
    /** The line with a [loosePrefix] also ended in a full stop (which [TextOutlineDecorations] took off): a sentence unless there are many of them. */
    val looseSentenceLike: Boolean = false,
)

/**
 * Recognizers for heading lines. Pure and platform independent. Each recognizer is strict about
 * what may follow the number: a line that continues like prose (`第一回合他就輸了。`) is not a heading.
 */
// Guard clauses: every return is a line that is not the pattern, and each recognizer reads straight down.
@Suppress("ReturnCount")
internal object TextOutlinePatterns {
    /** Cheap pre-filter: whether a line starting with [first] can be a heading at all. */
    fun mayStartHeading(first: Char): Boolean =
        first == '第' || first == '제' || first == '#' || first.isDigit() ||
            first in 'A'..'Z' || first in 'a'..'z' || first in SPECIAL_FIRST_CHARS

    /**
     * Reads one trimmed line (1..160 characters) as a heading, or null. A line that wears something (a closing `。`, a bracket
     * pair, a mark or a name before the number) is not read: [parseWorn] reads those, which are headings only in a cluster.
     */
    fun parse(line: String): ParsedHeading? {
        if (line.isEmpty()) return null
        return when (line[0]) {
            '第' -> parseCjkNumbered(line)
            '#' -> parseMarkdown(line)
            '제' -> parseKorean(line)
            else -> parseNumberLed(line) ?: parseWordLed(line)
        }
    }

    /** [parse], and failing that the heading that [line] wears something over ([TextOutlineDecorations]). */
    fun parseWorn(line: String): ParsedHeading? = parse(line) ?: TextOutlineDecorations.parse(line)

    private fun parseNumberLed(line: String): ParsedHeading? =
        if (isDigit(line[0])) parseBareNumber(line) ?: parseKoreanEpisode(line) else null

    private fun parseWordLed(line: String): ParsedHeading? = parseSpecial(line) ?: parseLatin(line)

    /** `第` + number + unit of [line]: the number, where the unit is, and whether the number is in digits. */
    private class CjkNumberSpan(val number: Int, val unitIndex: Int, val digits: Boolean)

    private fun cjkNumberSpan(line: String): CjkNumberSpan? {
        // Up to two spaces may sit between 第 and the number and between the number and the unit.
        val numberStart = skipPaddingSpaces(line, 1)
        if (numberStart >= line.length) return null
        val digits = isDigit(line[numberStart])
        var index = numberStart
        while (index < line.length && (if (digits) isDigit(line[index]) else CjkNumerals.isNumeral(line[index]))) {
            index++
        }
        if (index - numberStart !in 1..MAX_NUMBER_CHARS || index >= line.length) return null
        val numberText = line.substring(numberStart, index)
        val number = (if (digits) parseArabic(numberText) else CjkNumerals.parse(numberText)) ?: return null
        // `第979、980章`: two chapters in one file section; the first number counts.
        val unitIndex = skipPaddingSpaces(line, secondNumberEnd(line, index, digits))
        return if (unitIndex < line.length) CjkNumberSpan(number, unitIndex, digits) else null
    }

    /** The end of a second number after `、` at [index] in the same style as the first, or [index] when there is none. */
    private fun secondNumberEnd(line: String, index: Int, digits: Boolean): Int {
        if (line.getOrNull(index) != '、') return index
        var end = index + 1
        while (end < line.length && (if (digits) isDigit(line[end]) else CjkNumerals.isNumeral(line[end]))) end++
        return if (end - index - 1 in 1..MAX_NUMBER_CHARS) end else index
    }

    private fun parseCjkNumbered(line: String): ParsedHeading? {
        if (line.length < 3) return null
        val span = cjkNumberSpan(line) ?: return null
        val number = span.number
        val unitIndex = span.unitIndex
        val digits = span.digits
        val unit = line[unitIndex]
        val level = when (unit) {
            in CHAPTER_UNITS -> TextOutlineLevel.CHAPTER
            in VOLUME_UNITS -> TextOutlineLevel.VOLUME
            else -> return null
        }
        if (level == TextOutlineLevel.VOLUME) {
            inlineVolumeChapter(line, unitIndex, "$number|$unit")?.let { return it }
        }
        val tail = tailAfter(line, unitIndex + 1, denyDirect = denyAfter(unit), hardProse = SEPARATED_PROSE) ?: return null
        return ParsedHeading(
            kind = TextOutlineHeadingKind.CJK_NUMBERED,
            level = level,
            number = number,
            title = line,
            titleTail = tail.text,
            signature = "CJK|${if (digits) 'D' else 'N'}|$unit",
            directTitle = tail.direct,
            annotationLength = tail.annotationLength,
        )
    }

    /**
     * `第七卷 name 第661章 title`: a volume and a chapter on one line is a chapter that names its volume.
     * [unitIndex] is the volume unit of [line]. Null when the rest of the line is not a chapter heading
     * after a short, sentence-free volume name.
     */
    private fun inlineVolumeChapter(line: String, unitIndex: Int, volumeKey: String): ParsedHeading? {
        val chapterStart = line.indexOf('第', unitIndex + 1)
        if (chapterStart < 0 || chapterStart - unitIndex - 1 > MAX_VOLUME_NAME_CHARS) return null
        val name = line.substring(unitIndex + 1, chapterStart)
        val glued = name.isNotEmpty() && !isSeparator(name[0])
        if (name.any { it in DIRECT_PROSE } || (glued && name[0] in denyAfter(line[unitIndex]))) return null
        val chapter = parseCjkNumbered(line.substring(chapterStart)) ?: return null
        if (chapter.level != TextOutlineLevel.CHAPTER || chapter.volumeTitle != null) return null
        val volumeTitle = line.substring(0, chapterStart).trimEnd { isSeparator(it) }
        return ParsedHeading(
            kind = chapter.kind,
            level = chapter.level,
            number = chapter.number,
            title = chapter.title,
            titleTail = chapter.titleTail,
            signature = chapter.signature,
            directTitle = chapter.directTitle,
            annotationLength = chapter.annotationLength,
            volumeTitle = volumeTitle,
            volumeKey = volumeKey,
        )
    }

    private fun parseMarkdown(line: String): ParsedHeading? {
        var depth = 0
        while (depth < line.length && line[depth] == '#') depth++
        if (depth > MAX_MARKDOWN_DEPTH || depth >= line.length || !line[depth].isWhitespace()) return null
        val title = line.substring(depth).trim().trimEnd('#').trim()
        if (title.isEmpty()) return null
        return ParsedHeading(
            kind = TextOutlineHeadingKind.MARKDOWN,
            level = TextOutlineLevel.CHAPTER,
            number = null,
            title = title,
            titleTail = "",
            signature = "MD",
            directTitle = false,
            markdownDepth = depth,
        )
    }

    /** `제3장`, `제2권`: the Korean ordinal prefix, a number and a unit. */
    private fun parseKorean(line: String): ParsedHeading? {
        var index = 1
        while (index < line.length && isDigit(line[index])) index++
        if (index == 1 || index - 1 > MAX_NUMBER_CHARS || index >= line.length) return null
        return koreanHeading(line, 1, index, prefix = "제")
    }

    /** `12화`, `3장`, `7회`, `2막`: a bare number and a Korean chapter unit at the start of the line. */
    internal fun parseKoreanEpisode(line: String): ParsedHeading? {
        var index = 0
        while (index < line.length && isDigit(line[index])) index++
        if (index !in 1..MAX_NUMBER_CHARS || line.getOrNull(index)?.let { it in KOREAN_EPISODE_UNITS } != true) return null
        return koreanHeading(line, 0, index, prefix = "")
    }

    private fun koreanHeading(line: String, numberStart: Int, unitIndex: Int, prefix: String): ParsedHeading? {
        val number = parseArabic(line.substring(numberStart, unitIndex)) ?: return null
        val unit = line[unitIndex]
        val level = when (unit) {
            in KOREAN_CHAPTER_UNITS -> TextOutlineLevel.CHAPTER
            '권', '부' -> TextOutlineLevel.VOLUME
            else -> return null
        }
        val tail = tailAfter(line, unitIndex + 1, denyDirect = null, hardProse = SEPARATED_PROSE) ?: return null
        return ParsedHeading(
            kind = TextOutlineHeadingKind.KOREAN,
            level = level,
            number = number,
            title = line,
            titleTail = tail.text,
            signature = "KO|$prefix|$unit",
            directTitle = false,
            annotationLength = tail.annotationLength,
        )
    }

    /** A line of digits alone (`1.`, `001`, `１２`). Only a cluster of them is ever a heading. */
    private fun parseBareNumber(line: String): ParsedHeading? {
        var index = 0
        while (index < line.length && isDigit(line[index])) index++
        if (index == 0 || index > MAX_BARE_NUMBER_CHARS) return null
        val suffix = if (index < line.length) {
            if (index == line.length - 1 && line[index] in BARE_SUFFIXES) line[index].toString() else return null
        } else {
            ""
        }
        val number = parseArabic(line.substring(0, index)) ?: return null
        return ParsedHeading(
            kind = TextOutlineHeadingKind.BARE_NUMBER,
            level = TextOutlineLevel.CHAPTER,
            number = number,
            title = line,
            titleTail = "",
            // Width is deliberately not part of the shape: `01`..`12` is one sequence although `10` has no
            // leading zero, and the cluster check already rejects numbers that do not count up.
            signature = "BARE|$suffix",
            directTitle = false,
        )
    }

    private fun parseSpecial(line: String): ParsedHeading? {
        val lower = line.lowercase()
        if (lower.length != line.length) return null
        return SPECIAL_WORDS.firstNotNullOfOrNull { word -> if (lower.startsWith(word)) specialHeading(line, word) else null }
    }

    private fun specialHeading(line: String, word: String): ParsedHeading? {
        val tail = tailAfter(line, specialTailStart(line, word), denyDirect = null, hardProse = SEPARATED_PROSE)
            ?: return null
        return ParsedHeading(
            kind = TextOutlineHeadingKind.SPECIAL,
            level = TextOutlineLevel.CHAPTER,
            number = null,
            title = line,
            titleTail = tail.text,
            signature = "SP|$word",
            directTitle = false,
            annotationLength = tail.annotationLength,
        )
    }

    /** Where the title part of a special heading starts; 番外 and 番外篇 may carry their own number (番外一, 番外篇 2). */
    private fun specialTailStart(line: String, word: String): Int {
        if (word != SIDE_STORY && word != SIDE_STORY_ARTICLE) return word.length
        var cursor = word.length
        while (cursor < line.length && line[cursor].isWhitespace()) cursor++
        val numberStart = cursor
        while (cursor < line.length && (isDigit(line[cursor]) || CjkNumerals.isNumeral(line[cursor]))) cursor++
        return if (cursor > numberStart) cursor else word.length
    }

    /** A Latin keyword and the number after it: where the number (and its CJK unit, if any) ends and in which style it was written. */
    private class LatinNumber(val keyword: LatinKeyword, val number: Int, val style: String, val end: Int)

    private fun latinNumberOf(line: String, lower: String): LatinNumber? {
        val keyword = LATIN_KEYWORDS.firstOrNull { lower.startsWith(it.word) } ?: return null
        var index = keyword.word.length
        val spaceStart = index
        while (index < line.length && line[index].isWhitespace()) index++
        if (index == spaceStart && !keyword.word.endsWith('.')) return null
        val tokenStart = index
        while (index < lower.length && (lower[index] in 'a'..'z' || lower[index] in '0'..'9')) index++
        if (index == tokenStart) return null
        val (number, numberStyle) = latinNumber(lower.substring(tokenStart, index)) ?: return null
        // `Chapter 12話`: the number is in digits and a CJK unit follows it directly.
        val unit = latinNumberUnit(line, index, numberStyle)
        return LatinNumber(keyword, number, "$numberStyle${unit ?: ""}", if (unit != null) index + 1 else index)
    }

    /** `Chapter 12`, `CHAPTER One: Title`, `Part IV`, `Book 2`, `Vol. 3`, `Chapter 12話`. */
    private fun parseLatin(line: String): ParsedHeading? {
        val lower = line.lowercase()
        if (lower.length != line.length) return null
        val latin = latinNumberOf(line, lower) ?: return null
        val tail = tailAfter(line, latin.end, denyDirect = null, hardProse = LATIN_PROSE) ?: return null
        return ParsedHeading(
            kind = TextOutlineHeadingKind.LATIN,
            level = latin.keyword.level,
            number = latin.number,
            title = line,
            titleTail = tail.text,
            signature = "LATIN|${latin.keyword.word}|${latin.style}",
            directTitle = false,
            annotationLength = tail.annotationLength,
        )
    }

    private fun latinNumberUnit(line: String, index: Int, numberStyle: Char): Char? =
        if (numberStyle == 'D') line.getOrNull(index)?.takeIf { it in LATIN_NUMBER_UNITS } else null

    private fun latinNumber(token: String): Pair<Int, Char>? {
        if (token.all { it in '0'..'9' }) return parseArabic(token)?.let { it to 'D' }
        val word = NUMBER_WORDS.indexOf(token)
        if (word >= 0) return (word + 1) to 'W'
        return romanToInt(token)?.let { it to 'R' }
    }

    private class Tail(val text: String, val direct: Boolean, val annotationLength: Int = 0)

    /**
     * What follows a number and unit at [from]: nothing, a separator and an optional title, or (when
     * [denyDirect] is not null) a title with no separator, which is accepted only when it cannot
     * begin a common word with the unit (`回合`, `部分`) and reads like a title rather than a sentence.
     * A trailing bracketed note (`（第三更，求月票）`) is set aside first and judged by nobody.
     */
    private fun tailAfter(line: String, from: Int, denyDirect: String?, hardProse: String): Tail? {
        if (from >= line.length) return Tail("", false)
        val first = line[from]
        if (isSeparator(first)) {
            var index = from
            while (index < line.length && isSeparator(line[index])) index++
            val rest = line.substring(index).trim()
            val bare = withoutAnnotation(rest)
            return if (bare.any { it in hardProse }) null else Tail(bare, false, rest.length - bare.length)
        }
        if (denyDirect == null || first in denyDirect) return null
        val rest = line.substring(from)
        val bare = withoutAnnotation(rest)
        if (bare.isEmpty()) return Tail("", false, rest.length)
        // A short glued title may end with `！` or `？`; anything longer or with inner sentence marks is prose.
        val core = bare.trimEnd { it in MILD_DIRECT_ENDERS }.takeIf { bare.length <= MAX_MILD_DIRECT_CHARS } ?: bare
        if (bare.length > MAX_DIRECT_TITLE_CHARS || core.any { it in DIRECT_PROSE } || core.lastOrNull()?.let { it in CLOSING_ENDERS } == true) {
            return null
        }
        return Tail(bare, true, rest.length - bare.length)
    }

    /** [text] without a trailing `（…）`, `(…)`, `【…】` or `[…]` note of at most [MAX_ANNOTATION_CHARS], and the space before it. */
    private fun withoutAnnotation(text: String): String {
        val trimmed = text.trimEnd()
        val open = when (trimmed.lastOrNull()) {
            '）' -> '（'
            ')' -> '('
            '】' -> '【'
            ']' -> '['
            else -> return text
        }
        val start = trimmed.lastIndexOf(open)
        return if (start < 0 || trimmed.length - start > MAX_ANNOTATION_CHARS) text else trimmed.substring(0, start).trimEnd()
    }

    /** The index after at most [MAX_PADDING_SPACES] ASCII or ideographic spaces at [from]. */
    private fun skipPaddingSpaces(line: String, from: Int): Int {
        var index = from
        while (index < line.length && index - from < MAX_PADDING_SPACES && isPaddingSpace(line[index])) index++
        return index
    }

    private fun isPaddingSpace(char: Char): Boolean = char == ' ' || char == '\u3000'

    private fun isSeparator(char: Char): Boolean = char.isWhitespace() || char in SEPARATOR_CHARS

    private fun isDigit(char: Char): Boolean = char in '0'..'9' || char in '０'..'９'

    private fun digitValue(char: Char): Int = if (char in '０'..'９') char - '０' else char - '0'

    private fun parseArabic(text: String): Int? {
        if (text.isEmpty() || text.length > MAX_ARABIC_DIGITS) return null
        var value = 0
        for (char in text) {
            if (!isDigit(char)) return null
            value = value * 10 + digitValue(char)
        }
        return value
    }

    /** The standard form only (`XIV`, not `IIV`), up to 3999. */
    fun romanToInt(token: String): Int? {
        if (token.isEmpty() || token.length > MAX_ROMAN_CHARS) return null
        var total = 0
        var index = 0
        while (index < token.length) {
            val value = ROMAN_VALUES[token[index].lowercaseChar()] ?: return null
            val next = token.getOrNull(index + 1)?.lowercaseChar()?.let { ROMAN_VALUES[it] } ?: 0
            if (value < next) total -= value else total += value
            index++
        }
        return total.takeIf { it in 1..MAX_ROMAN_VALUE && toRoman(it).equals(token, ignoreCase = true) }
    }

    private fun toRoman(value: Int): String {
        val output = StringBuilder()
        var rest = value
        for ((symbol, size) in ROMAN_SYMBOLS) {
            while (rest >= size) {
                output.append(symbol)
                rest -= size
            }
        }
        return output.toString()
    }

    /** The second characters that make a unit part of a common word instead of a heading. */
    private fun denyAfter(unit: Char): String = when (unit) {
        '回' -> "合到来來去头頭答事想归歸复復覆忆憶味顾顧避应應收"
        '章' -> "程魚鱼法節节"
        '部' -> "分門门隊队長长落份件"
        '篇' -> "幅"
        '集' -> "合中結结體体團团訓训會会市"
        '话', '話' -> "说說語语題题筒"
        '节', '節' -> "目日奏制省操"
        '幕' -> "后後僚布"
        '卷' -> "入起走曲土宗"
        '册', '冊' -> "子封"
        '折' -> "扣磨騰腾衷"
        else -> ""
    }

    private const val CHAPTER_UNITS: String = "章回节節话話幕集折"
    private const val KOREAN_CHAPTER_UNITS: String = "장화회막"
    private const val KOREAN_EPISODE_UNITS: String = "화장회막"
    /** The unit a `Chapter 12話` may put straight after its number: the keyword is Latin, the unit is not. */
    private const val LATIN_NUMBER_UNITS: String = "話话화장章回節节集회막"
    private const val VOLUME_UNITS: String = "卷部篇册冊"
    private const val SEPARATOR_CHARS: String = ":：.．、-－—–·・"
    // A comma after a separator is common in titles (`第12章 師兄，請留步`); the scorer weighs it instead.
    private const val SEPARATED_PROSE: String = "。；"
    private const val LATIN_PROSE: String = "。；"
    private const val DIRECT_PROSE: String = "。，！？；…,"
    private const val CLOSING_ENDERS: String = "。！？」』\"”)）"
    private const val MILD_DIRECT_ENDERS: String = "！？!?"
    private const val BARE_SUFFIXES: String = ".．、)"
    private const val SIDE_STORY: String = "番外"
    private const val SIDE_STORY_ARTICLE: String = "番外篇"
    private const val MAX_PADDING_SPACES: Int = 2
    private const val MAX_NUMBER_CHARS: Int = 12
    private const val MAX_BARE_NUMBER_CHARS: Int = 5
    private const val MAX_ARABIC_DIGITS: Int = 9
    private const val MAX_DIRECT_TITLE_CHARS: Int = 40
    private const val MAX_MILD_DIRECT_CHARS: Int = 20
    private const val MAX_VOLUME_NAME_CHARS: Int = 30
    private const val MAX_ANNOTATION_CHARS: Int = 30
    private const val MAX_MARKDOWN_DEPTH: Int = 6
    private const val MAX_ROMAN_CHARS: Int = 15 // MMMDCCCLXXXVIII (3888) is the longest canonical numeral
    private const val MAX_ROMAN_VALUE: Int = 3999

    /** Longest first, so `序章` is tried before `序`. Latin words are lower case. */
    private val SPECIAL_WORDS: List<String> = listOf(
        "序章", "序言", "序", "楔子", "引子", "前言", "引言", "开篇", "開篇", "番外篇", "番外", "外传", "外傳",
        "尾声", "尾聲", "终章", "終章", "后记", "後記", "完本感言", "结语", "結語", "附录", "附錄",
        "プロローグ", "エピローグ", "あとがき", "序幕", "終幕",
        "prologue", "epilogue", "afterword", "interlude", "foreword", "preface",
    ).sortedByDescending(String::length)

    private val SPECIAL_FIRST_CHARS: Set<Char> = SPECIAL_WORDS.map { it[0] }.toSet()

    private class LatinKeyword(val word: String, val level: TextOutlineLevel)

    private val LATIN_KEYWORDS: List<LatinKeyword> = listOf(
        LatinKeyword("chapter", TextOutlineLevel.CHAPTER),
        LatinKeyword("volume", TextOutlineLevel.VOLUME),
        LatinKeyword("vol.", TextOutlineLevel.VOLUME),
        LatinKeyword("vol", TextOutlineLevel.VOLUME),
        LatinKeyword("part", TextOutlineLevel.VOLUME),
        LatinKeyword("book", TextOutlineLevel.VOLUME),
    )

    private val NUMBER_WORDS: List<String> = listOf(
        "one", "two", "three", "four", "five", "six", "seven", "eight", "nine", "ten",
        "eleven", "twelve", "thirteen", "fourteen", "fifteen", "sixteen", "seventeen", "eighteen",
        "nineteen", "twenty",
    )

    private val ROMAN_VALUES: Map<Char, Int> =
        mapOf('i' to 1, 'v' to 5, 'x' to 10, 'l' to 50, 'c' to 100, 'd' to 500, 'm' to 1000)

    private val ROMAN_SYMBOLS: List<Pair<String, Int>> = listOf(
        "M" to 1000, "CM" to 900, "D" to 500, "CD" to 400, "C" to 100, "XC" to 90,
        "L" to 50, "XL" to 40, "X" to 10, "IX" to 9, "V" to 5, "IV" to 4, "I" to 1,
    )
}

/** Chinese numerals to numbers; heading numbers are small, so nothing above 萬 is read. */
// Guard clauses: every return is text that is not a numeral.
@Suppress("ReturnCount", "CyclomaticComplexMethod")
internal object CjkNumerals {
    fun isNumeral(char: Char): Boolean = digitOf(char) != null || unitOf(char) != null

    /**
     * Positional (`一百零三`, `十二`, `二十`, `兩千`, `一萬二千`) and digit-by-digit (`一〇三`) forms.
     * Null for anything else. A trailing digit after 百 or 千 is a plain unit (`一百二` is 102, not 120).
     */
    fun parse(text: String): Int? {
        if (text.isEmpty()) return null
        if (text.none { unitOf(it) != null }) return parseDigitByDigit(text)
        var total = 0L
        var section = 0L
        var current: Int? = null
        var sawTenThousand = false
        for (char in text) {
            val digit = digitOf(char)
            val unit = unitOf(char)
            when {
                digit == 0 -> if (current != null) return null
                digit != null -> {
                    if (current != null) return null
                    current = digit
                }
                unit == TEN_THOUSAND -> {
                    val part = section + (current ?: 0)
                    if (sawTenThousand || part == 0L) return null
                    total += part * TEN_THOUSAND
                    sawTenThousand = true
                    section = 0
                    current = null
                }
                unit != null -> {
                    val multiplier = current ?: if (unit == TEN) 1 else return null
                    section += multiplier.toLong() * unit
                    current = null
                }
                else -> return null
            }
        }
        val result = total + section + (current ?: 0)
        return result.takeIf { it <= Int.MAX_VALUE }?.toInt()
    }

    private fun parseDigitByDigit(text: String): Int? {
        if (text.length > MAX_DIGIT_BY_DIGIT) return null
        var value = 0
        for (char in text) value = value * DECIMAL_BASE + (digitOf(char) ?: return null)
        return value
    }

    private fun digitOf(char: Char): Int? = when (char) {
        '零', '〇' -> 0
        '一', '壹' -> 1
        '二', '两', '兩', '贰', '貳' -> 2
        '三', '叁', '參' -> 3
        '四', '肆' -> 4
        '五', '伍' -> 5
        '六', '陆', '陸' -> 6
        '七', '柒' -> 7
        '八', '捌' -> 8
        '九', '玖' -> 9
        else -> null
    }

    private fun unitOf(char: Char): Int? = when (char) {
        '十', '拾' -> TEN
        '百', '佰' -> HUNDRED
        '千', '仟' -> THOUSAND
        '萬', '万' -> TEN_THOUSAND
        else -> null
    }

    private const val TEN: Int = 10
    private const val HUNDRED: Int = 100
    private const val THOUSAND: Int = 1000
    private const val TEN_THOUSAND: Int = 10_000
    private const val DECIMAL_BASE: Int = 10
    private const val MAX_DIGIT_BY_DIGIT: Int = 9
}
