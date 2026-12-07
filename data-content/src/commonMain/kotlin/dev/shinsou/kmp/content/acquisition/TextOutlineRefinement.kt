package dev.shinsou.kmp.content.acquisition

import kotlin.math.abs

/*
 * What is done with the headings [detectTextOutline] accepted, before and after they are made entries: two lines that are
 * one heading are merged, a table of contents at the front is no chapters, and a section too long to read as one chapter is
 * cut by size. Pure functions of the text and of the headings; nothing here reads more than a bounded stretch of text around
 * a heading, except cutting a long section, which reads forward through it once.
 */

/**
 * Merges a heading with the one before it when nothing but a few characters lies between the two and they are the same
 * heading said twice: the same number (`第12章` then `12.`, or then `<第12章>`), a bare number beside a named heading, a heading
 * that wears a name or a bracket pair beside another (`第12章` then `書名 第13章`), or the same title line twice. The section starts at the first line and is titled by the more complete of the two (a
 * bare number gives way to a named heading; otherwise the longer title wins, the first on a tie).
 */
internal fun mergingEmptyHeadings(text: CharSequence, accepted: List<AcceptedHeading>): List<AcceptedHeading> {
    if (accepted.size < 2) return accepted
    val merged = ArrayList<AcceptedHeading>(accepted.size)
    for (heading in accepted) {
        val previous = merged.lastOrNull()
        if (previous != null && isSameHeadingAgain(text, previous, heading)) {
            val keep = moreComplete(previous, heading)
            merged[merged.lastIndex] = AcceptedHeading(
                candidate = keep.candidate,
                level = keep.level,
                confidence = maxOf(previous.confidence, heading.confidence),
                sectionStart = previous.start,
            )
        } else {
            merged += heading
        }
    }
    return merged
}

private fun isSameHeadingAgain(text: CharSequence, previous: AcceptedHeading, next: AcceptedHeading): Boolean {
    val before = previous.candidate.parsed
    val after = next.candidate.parsed
    val bothChapters = previous.level == TextOutlineLevel.CHAPTER && next.level == TextOutlineLevel.CHAPTER &&
        before.kind != TextOutlineHeadingKind.MARKDOWN && after.kind != TextOutlineHeadingKind.MARKDOWN
    if (!bothChapters || !isNearlyEmpty(text, previous.bodyStart, next.candidate.start, MERGE_GAP_CHARS)) return false
    val adjacent = isNearlyEmpty(text, previous.bodyStart, next.candidate.start, 0)
    // Two parts of one chapter (`標題 (1)`, `標題 (2)`) are two sections, however short the first is, unless it has no text at all.
    return (adjacent || !partsDiffer(before, after)) && sayTheSame(before, after, adjacent)
}

/** Whether the two headings are different parts of a chapter: unlike markers, but a heading with none beside the first part is its copy. */
private fun partsDiffer(before: ParsedHeading, after: ParsedHeading): Boolean {
    val first = partMarker(before.title)
    val second = partMarker(after.title)
    return first != second && !(first == null && second in FIRST_PART_MARKERS)
}

/**
 * Whether two headings with next to nothing between them are one heading said twice. With a sentence between them they are two
 * chapters unless they say the same thing: the same number and a title one of them leaves out or both say alike. Headings with
 * nothing at all between them ([adjacent]) are one when the number is the same whatever the titles say (a heading copied with a
 * title worded another way), or when it is off by one with a plain heading and a worn one (see [isNamedCopyBeside]).
 */
private fun sayTheSame(before: ParsedHeading, after: ParsedHeading, adjacent: Boolean): Boolean {
    val sameNumber = isSameNumber(before, after)
    val sameTitleLine = before.number == null && after.number == null && withoutSpace(before.title) == withoutSpace(after.title)
    return (sameNumber && (adjacent || titlesAgree(before, after))) || sameTitleLine || (adjacent && isNamedCopyBeside(before, after))
}

/**
 * A heading with nothing at all between it and the one before: a plain heading that is only a number and a unit (`第166章`), or a
 * word on its own (`外傳`), beside a bare number (`第198章` then `197`, a faulty copy) or beside one that wears a name or a bracket
 * pair (`書名 第167章`) with a number at most one off. Two worn headings, two bare numbers or two with titles are a list (a table of
 * contents, scene numbers) and never one.
 */
private fun isNamedCopyBeside(before: ParsedHeading, after: ParsedHeading): Boolean =
    isCopiedBy(before, after) || isCopiedBy(after, before)

/** Whether [plain] is a plain heading without a title (or a word on its own), and [other] a bare number or one that wears something and has a close number. */
private fun isCopiedBy(plain: ParsedHeading, other: ParsedHeading): Boolean =
    !plain.needsCluster && plain.kind != TextOutlineHeadingKind.BARE_NUMBER && (plain.number == null || plain.titleTail.isBlank()) &&
        (other.kind == TextOutlineHeadingKind.BARE_NUMBER || (other.needsCluster && isNumberClose(plain, other)))

private fun isNumberClose(first: ParsedHeading, second: ParsedHeading): Boolean =
    first.number == null || second.number == null || abs(first.number - second.number) <= 1

private fun isSameNumber(before: ParsedHeading, after: ParsedHeading): Boolean = before.number != null && before.number == after.number

/** Whether the titles after the number are the same, or one heading has none (`<第12章>` beside `第12章 標題`, or `12.`). */
private fun titlesAgree(before: ParsedHeading, after: ParsedHeading): Boolean {
    val first = titleKey(before)
    val second = titleKey(after)
    return first.isEmpty() || second.isEmpty() || first == second
}

/** The words of the title after the number, without a part marker, spaces or marks. */
private fun titleKey(heading: ParsedHeading): String {
    val tail = heading.titleTail.trimEnd()
    val withoutMarker = if (partMarker(tail) != null) tail.substring(0, tail.lastIndexOfAny(charArrayOf('(', '（'))) else tail
    return withoutMarker.filter { it.isLetterOrDigit() }
}

/** Whether `text[from, to)` has at most [limit] characters that are not blank. */
private fun isNearlyEmpty(text: CharSequence, from: Int, to: Int, limit: Int): Boolean {
    var visible = 0
    for (index in from until to) {
        if (!text[index].isBlankLike() && ++visible > limit) return false
    }
    return true
}

private fun withoutSpace(title: String): String = title.filterNot { it.isBlankLike() }

private fun moreComplete(first: AcceptedHeading, second: AcceptedHeading): AcceptedHeading {
    val firstBare = first.candidate.parsed.kind == TextOutlineHeadingKind.BARE_NUMBER
    val secondBare = second.candidate.parsed.kind == TextOutlineHeadingKind.BARE_NUMBER
    return when {
        firstBare != secondBare -> if (firstBare) second else first
        second.candidate.parsed.title.length > first.candidate.parsed.title.length -> second
        else -> first
    }
}

/**
 * Drops the tables of contents that were taken for chapters. Their lines are then text of the section before them, not chapters.
 *
 * - One at the front of the text: a run of at least [CONTENTS_MIN_ENTRIES] headings, each with next to nothing after it, among the first
 *   few headings, that is followed by headings of the same kind counting from the beginning again (the book itself).
 * - One between chapters (a book of volumes that lists the chapters of each volume before them): a run of at least
 *   [INLINE_CONTENTS_MIN_ENTRIES] headings with numbers going up and next to nothing after each, followed by a heading with the
 *   number the run began with.
 *
 * A run of short chapters with nothing counting from the beginning again after it is not a table of contents.
 */
internal fun droppingContents(text: CharSequence, accepted: List<AcceptedHeading>): List<AcceptedHeading> =
    withoutInlineContents(text, withoutFrontContents(text, accepted))

private fun withoutFrontContents(text: CharSequence, accepted: List<AcceptedHeading>): List<AcceptedHeading> {
    // The list and at least one heading of the book after it: a book of two chapters has a contents just as one of two hundred.
    if (accepted.size <= CONTENTS_MIN_ENTRIES) return accepted
    val contentsEnd = (0..minOf(CONTENTS_MAX_FIRST_INDEX, accepted.lastIndex)).firstNotNullOfOrNull { first ->
        val number = accepted[first].candidate.parsed.number
        val restart = if (number == null) -1 else restartAfter(accepted, first, number)
        restart.takeIf { it >= 0 && isRunOfEmptyHeadings(text, accepted, first, it) }
    }
    return if (contentsEnd == null) accepted else accepted.subList(contentsEnd, accepted.size)
}

private fun withoutInlineContents(text: CharSequence, accepted: List<AcceptedHeading>): List<AcceptedHeading> {
    val kept = ArrayList<AcceptedHeading>(accepted.size)
    var index = 0
    while (index < accepted.size) {
        val runEnd = emptyRunEnd(text, accepted, index)
        val isContents = runEnd - index >= INLINE_CONTENTS_MIN_ENTRIES && startsAgainAt(accepted, index, runEnd)
        if (!isContents) kept += accepted.subList(index, maxOf(runEnd, index + 1))
        index = maxOf(runEnd, index + 1)
    }
    return kept
}

/** The end of the run of headings from [start] with next to nothing after them and numbers that go up; [start] when it begins none. */
private fun emptyRunEnd(text: CharSequence, accepted: List<AcceptedHeading>, start: Int): Int {
    var end = start
    var previous = Int.MIN_VALUE
    while (end < accepted.size && isEmptyHeading(text, accepted, end)) {
        val number = accepted[end].candidate.parsed.number
        if (number == null || number <= previous) break
        previous = number
        end++
    }
    return end
}

/** Whether the heading at [restart] is the kind and number of the one at [first]: the run before it was a list of what follows. */
private fun startsAgainAt(accepted: List<AcceptedHeading>, first: Int, restart: Int): Boolean {
    val begins = accepted[first].candidate.parsed
    val again = accepted.getOrNull(restart)?.candidate?.parsed
    return again != null && again.kind == begins.kind && again.number == begins.number
}

private fun isEmptyHeading(text: CharSequence, accepted: List<AcceptedHeading>, index: Int): Boolean =
    (accepted.getOrNull(index + 1)?.start ?: text.length) - accepted[index].bodyStart < CONTENTS_ENTRY_MAX_CHARS

/**
 * The index of the first heading at least [CONTENTS_MIN_ENTRIES] after [first], of the kind of the one at [first], that is numbered
 * from the beginning again, or -1. The book may count in other digits than its contents (`第 12 章` against `第十二章`).
 */
private fun restartAfter(accepted: List<AcceptedHeading>, first: Int, number: Int): Int {
    val kind = accepted[first].candidate.parsed.kind
    for (index in first + CONTENTS_MIN_ENTRIES until accepted.size) {
        val parsed = accepted[index].candidate.parsed
        if (parsed.kind == kind && parsed.number != null && parsed.number <= number + 1) return index
    }
    return -1
}

/** Whether nearly all of the headings from [from] up to [to] have under [CONTENTS_ENTRY_MAX_CHARS] characters after them. */
private fun isRunOfEmptyHeadings(text: CharSequence, accepted: List<AcceptedHeading>, from: Int, to: Int): Boolean {
    val empty = (from until to).count { isEmptyHeading(text, accepted, it) }
    return empty * PERCENT >= (to - from) * CONTENTS_EMPTY_PERCENT
}

private const val PART_MARKER_WORDS: String = "上中下前後后"
private val FIRST_PART_MARKERS: Set<String?> = setOf("1", "１", "上", "前")

/** The part marker [title] ends with (`(2)`, `（上）`: what stands inside), or null. */
internal fun partMarker(title: String): String? {
    val trimmed = title.trimEnd()
    val open = trimmed.lastIndexOfAny(charArrayOf('(', '（'))
    val closed = trimmed.lastOrNull().let { it == ')' || it == '）' }
    val inner = if (open < 0 || !closed) "" else trimmed.substring(open + 1, trimmed.length - 1).trim()
    val isMarker = inner.isNotEmpty() && inner.length <= PART_MARKER_MAX_CHARS &&
        (inner.all { it in '0'..'9' || it in '０'..'９' } || (inner.length == 1 && inner[0] in PART_MARKER_WORDS))
    return if (isMarker) inner else null
}

/** Whether [title] ends with the number of a part of a chapter: `(2)`, `（3）`, `(上)`. */
internal fun endsWithPartMarker(title: String): Boolean = partMarker(title) != null

/** Whether [title] is that of a piece after the first of a section cut by size ([continuationTitle]): `title (2)`. */
internal fun isContinuationTitle(title: String): Boolean {
    if (!title.endsWith(')')) return false
    val open = title.lastIndexOf(" (")
    val number = if (open < 0) null else title.substring(open + 2, title.length - 1).toIntOrNull()
    return number != null && number >= 2
}

/**
 * Cuts the sections of [entries] that are too long to read as one chapter into pieces of about the size of a chapter, at paragraph
 * boundaries: a section of more than [HUGE_SECTION_CHARS] characters, or of more than [HUGE_SECTION_MEDIAN_FACTOR] times the median
 * with at least [HUGE_SECTION_MINIMUM_CHARS]. This is the case when the few headings found are only some of the book's, which
 * would otherwise be one chapter of hundreds of thousands of characters (or a whole book of one). A piece after the first of a
 * titled section is titled as the cut of a chapter by the reader is, `title (2)`, `title (3)`; a piece of the text before the first
 * heading has no title, as a section cut by size has none. The first piece keeps everything else of the section. At most
 * [TextOutlineOptions.maximumEntries] entries are made: pieces grow longer for a text that would need more.
 */
internal fun subdividingLongEntries(
    text: CharSequence,
    entries: List<TextOutlineEntry>,
    options: TextOutlineOptions,
    cancellationCheckpoint: () -> Unit,
): List<TextOutlineEntry> {
    val lengths = entries.map { it.endUtf16 - it.startUtf16 }
    val median = lengths.sorted().getOrElse(lengths.size / 2) { 0 }
    val tooLong = lengths.indices.filter { isTooLong(lengths[it], median) }
    if (tooLong.isEmpty()) return entries
    val normal = lengths.filter { it <= HUGE_SECTION_CHARS && !isTooLong(it, median) }.sorted()
    var pieceChars = maxOf(options.fallbackSectionChars, minOf(normal.getOrElse(normal.size / 2) { 0 }, PIECE_MAX_CHARS))
    var cuts = cutsOf(text, entries, tooLong, pieceChars, cancellationCheckpoint)
    while (entries.size + cuts.values.sumOf { it.size } > options.maximumEntries && pieceChars < text.length) {
        pieceChars = minOf(pieceChars.toLong() * 2, text.length.toLong()).toInt()
        cuts = cutsOf(text, entries, tooLong, pieceChars, cancellationCheckpoint)
    }
    return entries.flatMapIndexed { index, entry ->
        cuts[index]?.let { pieces(entry, it) } ?: listOf(if (index in tooLong && lengths[index] > HUGE_SECTION_CHARS) flaggedLong(entry) else entry)
    }
}

private fun isTooLong(length: Int, median: Int): Boolean =
    length > HUGE_SECTION_CHARS || (length > HUGE_SECTION_MINIMUM_CHARS && length > HUGE_SECTION_MEDIAN_FACTOR * median)

/** Whether a cut at [cut] makes a piece of [position] and what is left to [end] a piece too, not a few characters of either. */
private fun isUsableCut(position: Int, cut: Int, end: Int, pieceChars: Int): Boolean =
    cut in (position + pieceChars / 2) until (end - pieceChars / 2 + 1)

/** The starts of the pieces after the first of each section of [entries] at the indices [tooLong]. */
private fun cutsOf(
    text: CharSequence,
    entries: List<TextOutlineEntry>,
    tooLong: List<Int>,
    pieceChars: Int,
    cancellationCheckpoint: () -> Unit,
): Map<Int, List<Int>> {
    val cuts = HashMap<Int, List<Int>>()
    for (index in tooLong) {
        val starts = ArrayList<Int>()
        var position = entries[index].startUtf16
        val end = entries[index].endUtf16
        // A remainder under 1.5 pieces stays one piece, so no piece is tiny; the cut itself is checked below.
        while (end.toLong() - position >= pieceChars + pieceChars / 2L) {
            cancellationCheckpoint()
            val cut = cutAtParagraphBoundary(text, position + pieceChars, pieceChars / 2)
            // The cut is where the line boundary really is, which may be far on (a line of a hundred thousand characters): both
            // the piece before it and what is left after it must still be a piece, or the section keeps the length it has.
            if (!isUsableCut(position, cut, end, pieceChars)) break
            starts += cut
            position = cut
        }
        if (starts.isNotEmpty()) cuts[index] = starts
    }
    return cuts
}

/** A section that could not be cut stays as long as it is, and says so. */
private fun flaggedLong(entry: TextOutlineEntry): TextOutlineEntry =
    entry.copy(suspicions = entry.suspicions + TextOutlineSuspicion.VERY_LONG)

private fun pieces(entry: TextOutlineEntry, cuts: List<Int>): List<TextOutlineEntry> {
    val starts = listOf(entry.startUtf16) + cuts
    return starts.mapIndexed { index, start ->
        val end = starts.getOrNull(index + 1) ?: entry.endUtf16
        // A piece that is still too long (no line boundary near where it should end) keeps saying so.
        val stillLong = if (end - start > HUGE_SECTION_CHARS) setOf(TextOutlineSuspicion.VERY_LONG) else emptySet()
        when {
            index == 0 -> entry.copy(endUtf16 = end, suspicions = entry.suspicions - TextOutlineSuspicion.VERY_LONG + stillLong)
            entry.source == TextOutlineEntrySource.HEADING -> TextOutlineEntry(
                startUtf16 = start,
                endUtf16 = end,
                title = continuationTitle(entry.title, index + 1),
                level = TextOutlineLevel.CHAPTER,
                confidence = entry.confidence,
                source = TextOutlineEntrySource.HEADING,
                suspicions = stillLong,
            )
            else -> TextOutlineEntry(
                startUtf16 = start,
                endUtf16 = end,
                title = "",
                level = TextOutlineLevel.CHAPTER,
                confidence = 0.0,
                source = TextOutlineEntrySource.SIZE_FALLBACK,
                suspicions = stillLong,
            )
        }
    }
}

private const val MERGE_GAP_CHARS: Int = 40
private const val CONTENTS_MIN_ENTRIES: Int = 8
private const val INLINE_CONTENTS_MIN_ENTRIES: Int = 3
private const val CONTENTS_MAX_FIRST_INDEX: Int = 3
private const val CONTENTS_ENTRY_MAX_CHARS: Int = 80
private const val CONTENTS_EMPTY_PERCENT: Int = 80
private const val PERCENT: Int = 100
private const val PART_MARKER_MAX_CHARS: Int = 3
private const val HUGE_SECTION_CHARS: Int = 100_000
private const val HUGE_SECTION_MINIMUM_CHARS: Int = 60_000
private const val HUGE_SECTION_MEDIAN_FACTOR: Int = 20
private const val PIECE_MAX_CHARS: Int = 50_000
