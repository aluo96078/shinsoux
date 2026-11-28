package dev.shinsou.kmp.content.acquisition

/**
 * Headings that [TextOutlinePatterns] does not read as they stand but that a book of one maker repeats all the way
 * through: `第12章 標題。` (a closing full stop), `<第12話>` or `【第12回 標題】` (a bracket pair), `♪第12集` or `＃第12集`
 * (a mark), `《書名》第12章 標題` or `書名-第12話` (what the title of the book or of the chapter put before the number).
 *
 * A line like this is easily a sentence of the story (`我讀完第3章 重新開始。`), so it is never a heading on its own
 * ([ParsedHeading.needsCluster]): it counts only when the lines of its shape count up like chapters. It keeps the shape
 * ([ParsedHeading.signature]) of the plain heading it contains, so that a book that mixes `第12章` and `<第13章>` is one run
 * of chapters. A heading that is followed directly by the rest of its title (`第12章他說了這句話。`) is never read this way.
 */
// Guard clauses: every return is a line that is not the pattern.
@Suppress("ReturnCount")
internal object TextOutlineDecorations {
    /**
     * Whether the trimmed line `text[start, end)` may be a heading that wears something, without reading it into a string:
     * a mark or a bracket pair around a heading, or `第` / `화` within the first characters (a prefix before it).
     */
    fun mayBeDecorated(text: CharSequence, start: Int, end: Int): Boolean {
        val first = text[start]
        if (first in DECORATION_CHARS) return true
        val closer = BRACKET_PAIRS[first]
        if (closer != null && text[end - 1] == closer && end - start >= MIN_WRAPPED_CHARS) {
            // A quotation of speech (`“你好。”`) is not looked at: what stands inside the pair must itself start like a heading.
            var inner = start + 1
            while (inner < end - 1 && text[inner].isBlankLike()) inner++
            if (inner < end - 1 && TextOutlinePatterns.mayStartHeading(text[inner])) return true
        }
        val last = minOf(end - 1, start + MAX_PREFIX_CHARS)
        for (index in start + 1..last) if (text[index] == '第' || text[index] == '화') return true
        return false
    }

    /** Reads one trimmed line (1..160 characters) that [TextOutlinePatterns.parse] did not read, or null. */
    fun parse(line: String): ParsedHeading? {
        val withoutPeriod = withoutClosingPeriod(line)
        if (withoutPeriod != null) {
            // `第12章 標題。`: the same line without its full stop.
            TextOutlinePatterns.parse(withoutPeriod)?.takeIf { !it.directTitle }?.let { return it.copy(needsCluster = true) }
        }
        return decorated(withoutPeriod ?: line, closedByPeriod = withoutPeriod != null)
    }

    private fun decorated(line: String, closedByPeriod: Boolean): ParsedHeading? =
        afterMarks(line) ?: bracketed(line) ?: prefixed(line, closedByPeriod) ?: numberlessChapter(line)

    /**
     * [line] without its single closing `。` (which may stand before a trailing note: `第12章 標題。(2)`), or null when the line
     * does not end in one or has other sentence marks: that is a sentence.
     */
    private fun withoutClosingPeriod(line: String): String? {
        val period = line.indexOf('。')
        if (period < 0 || line.indexOf('。', period + 1) >= 0 || line.indexOf('；') >= 0) return null
        val after = line.substring(period + 1).trim()
        val noteOnly = after.isEmpty() || (after.length <= MAX_NOTE_CHARS && after.first() in NOTE_OPENERS && after.last() in NOTE_CLOSERS)
        return if (noteOnly) (line.substring(0, period) + line.substring(period + 1)).trimEnd() else null
    }

    /** `♪第12集`, `＃第12集`, `-第12話`: a mark, then the heading. */
    private fun afterMarks(line: String): ParsedHeading? {
        var index = 0
        while (index < line.length && (line[index] in DECORATION_CHARS || line[index].isWhitespace())) index++
        if (index == 0 || index >= line.length) return null
        return clustered(line.substring(index))
    }

    /** `<第12話>`, `【第12回 標題】`, `“第12 集”`: the heading is all that stands inside a bracket pair. */
    private fun bracketed(line: String): ParsedHeading? {
        val closer = BRACKET_PAIRS[line[0]] ?: return null
        if (line.length < MIN_WRAPPED_CHARS || line.last() != closer) return null
        val inner = line.substring(1, line.length - 1).trim()
        return if (inner.isEmpty()) null else clustered(inner)
    }

    /**
     * `《書名》第12章 標題`, `書名第12集`, `標題-第12話`, `절대회귀 12화`: a short run of text without sentence marks, then
     * the heading, which has no title glued to it. The whole line is the title.
     */
    private fun prefixed(line: String, closedByPeriod: Boolean): ParsedHeading? {
        val last = minOf(line.length - 1, MAX_PREFIX_CHARS)
        for (index in 1..last) prefixedAt(line, index, closedByPeriod)?.let { return it }
        return null
    }

    /** The heading of [line] that starts at [index] after a prefix that may be one, with the whole line as its title. */
    private fun prefixedAt(line: String, index: Int, closedByPeriod: Boolean): ParsedHeading? {
        val heading = headingAt(line, index)
        if (heading == null || heading.level != TextOutlineLevel.CHAPTER) return null
        val loose = loosePrefixOf(line, index, heading) ?: return strongPrefixed(line, index, heading)
        // A name set off by nothing but a space is the book's only when it repeats; with a full stop at the end too it is a sentence unless there are many.
        return eligible(heading)?.copy(title = line, needsCluster = true, loosePrefix = loose, looseSentenceLike = closedByPeriod)
    }

    private fun strongPrefixed(line: String, index: Int, heading: ParsedHeading): ParsedHeading? =
        if (isPlausiblePrefix(line, index, heading)) eligible(heading)?.copy(title = line, needsCluster = true) else null

    /**
     * The name before the heading at [headingStart] of [line] when it can be one but nothing marks it as one: it runs straight into the
     * number and nothing but the unit follows (`書名第12集`), or only a space sets it off (`書名 第12章 標題`). Null when it is set off by a
     * bracket pair or a separator, is no name at all, or the heading is separated from its title.
     */
    private fun loosePrefixOf(line: String, headingStart: Int, heading: ParsedHeading): String? {
        val raw = line.substring(0, headingStart)
        val prefix = raw.trimEnd { it.isWhitespace() || it in PREFIX_TRAILERS }
        val plausible = prefix.isNotEmpty() && prefix.length <= MAX_PREFIX_CHARS && prefix.none { it in PREFIX_PROSE } && !hasUnclosedOpener(raw)
        val marked = isMarkedOff(raw) || hasSeparatedTitle(heading)
        val loose = heading.titleTail.isEmpty() || raw.last().isWhitespace()
        return if (plausible && !marked && loose) prefix else null
    }

    /** The heading that starts at [index] of [line]: a `第` heading, or a Korean number with its unit after a space. */
    private fun headingAt(line: String, index: Int): ParsedHeading? {
        val char = line[index]
        return when {
            char == '第' -> TextOutlinePatterns.parse(line.substring(index))
            char in '0'..'9' || char in '０'..'９' -> {
                val prefixEnd = line[index - 1]
                val isFirstDigit = !(prefixEnd in '0'..'9' || prefixEnd in '０'..'９')
                if (isFirstDigit && prefixEnd.isWhitespace() && koreanUnitFollows(line, index)) {
                    TextOutlinePatterns.parseKoreanEpisode(line.substring(index))
                } else {
                    null
                }
            }
            else -> null
        }
    }

    private fun koreanUnitFollows(line: String, from: Int): Boolean {
        var index = from
        while (index < line.length && (line[index] in '0'..'9' || line[index] in '０'..'９')) index++
        return index < line.length && line[index] in KOREAN_UNITS
    }

    /**
     * What stands before a heading may be a name or a title: short, one run, no sentence marks, and recognisable as a name set
     * off from the heading. It is when it is a bracket pair of its own (`《書名》`, `【書名】`), when it ends in a separator
     * (`書名-`, `書名：`) or in a space (`書名 第12章 標題`), or when nothing but the number and its unit follows it (`書名第12集`).
     * Words that run straight into the number and are followed by a title (`我讀完第3章 才去吃飯`) are a sentence, however short.
     */
    private fun isPlausiblePrefix(line: String, headingStart: Int, heading: ParsedHeading): Boolean {
        val raw = line.substring(0, headingStart)
        val prefix = raw.trimEnd { it.isWhitespace() || it in PREFIX_TRAILERS }
        val plausible = prefix.isNotEmpty() && prefix.length <= MAX_PREFIX_CHARS && prefix.none { it in PREFIX_PROSE } &&
            !hasUnclosedOpener(raw)
        return plausible && (isMarkedOff(raw) || hasSeparatedTitle(heading))
    }

    /** Whether a separator (`-`, `：`, `/`) stands between the unit of [heading] and its title: `第 87 話-惡棍篇`, not `第3章 才去吃飯`. */
    private fun hasSeparatedTitle(heading: ParsedHeading): Boolean {
        val titleAt = heading.title.lastIndexOf(heading.titleTail)
        return titleAt > 0 && heading.title.substring(0, titleAt).any { it in TAIL_SEPARATORS }
    }

    /** Whether [raw], what comes before a heading, is a bracket pair of its own, or ends in a separator (a space after the separator is fine). */
    private fun isMarkedOff(raw: String): Boolean {
        val trimmed = raw.trimEnd()
        if (trimmed.isEmpty()) return false
        val closer = BRACKET_PAIRS[trimmed.first()]
        // The name in a bracket pair of its own, whatever follows it (`《書名》外傳 第3話`).
        return trimmed.last() in PREFIX_TRAILERS || (closer != null && trimmed.indexOf(closer, 1) > 0)
    }

    /**
     * A quotation mark or round bracket opened in [raw] and never closed in it: the line is speech or an aside that goes on past
     * the heading. (A prefix inside `【…】` or `《…》` is a title, and is let through.)
     */
    private fun hasUnclosedOpener(raw: String): Boolean =
        QUOTE_OPENERS.any { open -> raw.count { it == open } > raw.count { it == BRACKET_PAIRS.getValue(open) } }

    /** `Chapter. 標題`: the word, a full stop and a title, with no number (the shape of the lines is what makes it a heading). */
    private fun numberlessChapter(line: String): ParsedHeading? {
        val inner = line.trimStart { it in DECORATION_CHARS || it.isWhitespace() }
        if (inner.length < NUMBERLESS_KEYWORD.length + 2 || !inner.startsWith(NUMBERLESS_KEYWORD, ignoreCase = true)) return null
        val title = inner.substring(NUMBERLESS_KEYWORD.length).trim()
        if (title.isEmpty() || title.length > MAX_NUMBERLESS_TITLE_CHARS || title.any { it in PREFIX_PROSE }) return null
        return ParsedHeading(
            kind = TextOutlineHeadingKind.LATIN,
            level = TextOutlineLevel.CHAPTER,
            number = null,
            title = inner,
            titleTail = title,
            signature = "LATIN|chapter.|T",
            directTitle = false,
            needsCluster = true,
        )
    }

    /** The plain heading [text] is, when it is one a mark or a bracket pair may sit on. */
    private fun clustered(text: String): ParsedHeading? =
        TextOutlinePatterns.parse(text)?.let(::eligible)?.copy(needsCluster = true) ?: numberlessChapter(text)

    /** Only a numbered chapter or volume heading with a title that is not glued to it can wear something. */
    private fun eligible(heading: ParsedHeading): ParsedHeading? = heading.takeIf {
        !it.directTitle && it.kind != TextOutlineHeadingKind.BARE_NUMBER && it.kind != TextOutlineHeadingKind.MARKDOWN &&
            it.kind != TextOutlineHeadingKind.SPECIAL && it.number != null
    }

    private const val MAX_PREFIX_CHARS: Int = 30
    private const val MIN_WRAPPED_CHARS: Int = 4
    private const val MAX_NOTE_CHARS: Int = 30
    private const val MAX_NUMBERLESS_TITLE_CHARS: Int = 60
    private const val NUMBERLESS_KEYWORD: String = "chapter."
    private const val KOREAN_UNITS: String = "화회"
    private const val NOTE_OPENERS: String = "（(【["
    private const val NOTE_CLOSERS: String = "）)】]"
    private const val PREFIX_PROSE: String = "。，！？；…,"
    private const val PREFIX_TRAILERS: String = ":：.．、-－—–·・》〉>＞/／|｜"

    /** What may stand between the unit of a heading and its title when a name runs straight into the number: `小妖精第 87 話-惡棍篇`. */
    private const val TAIL_SEPARATORS: String = "-－—–:：·・/／|｜"

    /** The openers of speech and asides; their closers are in [BRACKET_PAIRS]. */
    private const val QUOTE_OPENERS: String = "「『“‘（("

    /** Marks a maker puts before a heading. */
    private const val DECORATION_CHARS: String = "♪★☆■□●◆◇▲△※*＊-－—–~～＃#"

    private val BRACKET_PAIRS: Map<Char, Char> = mapOf(
        '<' to '>', '＜' to '＞', '《' to '》', '〈' to '〉', '【' to '】', '[' to ']', '（' to '）', '(' to ')',
        '“' to '”', '「' to '」', '『' to '』', '"' to '"', '‘' to '’', '〔' to '〕',
    )
}

/**
 * Whether a character counts as blank when a line is trimmed: white space, and the zero-width characters (U+200B..U+200D,
 * U+2060, U+FEFF) that a copy of a web page leaves in a line and that [Char.isWhitespace] does not know.
 */
internal fun Char.isBlankLike(): Boolean = isWhitespace() || isZeroWidth()

private fun Char.isZeroWidth(): Boolean = this in '\u200B'..'\u200D' || this == '\u2060' || this == '\uFEFF'

/** [line] without the zero-width characters inside it; the same instance when it has none. */
internal fun withoutZeroWidth(line: String): String = if (line.any { it.isZeroWidth() }) line.filterNot { it.isZeroWidth() } else line
