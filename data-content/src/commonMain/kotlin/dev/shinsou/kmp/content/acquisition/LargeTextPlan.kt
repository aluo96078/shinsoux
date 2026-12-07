package dev.shinsou.kmp.content.acquisition

import dev.shinsou.kmp.domain.content.MAX_CONTENT_METADATA_JSON_CHARS

/*
 * How a text too large for memory is cut into chapters (docs/architecture/0011 section 3.3, pass 3): the outline
 * detector and the split planner run over a [PagedText], with rules of their own that only a large text is
 * subject to. Those rules are frozen and versioned: a text imported again must make the same plan, or the
 * library would hold the book twice. Changing any value or step here is a new [LARGE_TEXT_RULES_VERSION].
 */

/**
 * The version of the large-text rules (see [LargeTextRules]). It is recorded in the plan by [detectorVersion][TextSplitPlan.detectorVersion]
 * (`rules * 1000 + TEXT_OUTLINE_DETECTOR_VERSION`), never in a field of its own, so that the JSON and the digest of
 * every plan of a text that is not large stay exactly what they were. Bumping it changes the plan digest of every
 * large text, so it only affects texts imported after the change.
 */
public const val LARGE_TEXT_RULES_VERSION: Int = 1

/** The values of the large-text rules at [LARGE_TEXT_RULES_VERSION]. */
public object LargeTextRules {
    /** More heading candidates than this make the text one without headings, cut by size. */
    public const val MAX_OUTLINE_CANDIDATES: Int = 200_000

    /** The shortest section, in characters, of a text without headings. */
    public const val MIN_FALLBACK_SECTION_CHARS: Int = 15_000

    /**
     * The section length of a text without headings is its length divided by this, rounded up (and at least
     * [MIN_FALLBACK_SECTION_CHARS]), so it has about this many sections: 8,000 chapters need about 3.3 million
     * of the 4 million characters a publication outline may take ([MAX_CONTENT_METADATA_JSON_CHARS]).
     */
    public const val TARGET_FALLBACK_SECTIONS: Int = 8_000

    /** The most UTF-8 bytes a chapter may have; a longer one is cut again (see [enforcingLargeTextRules]). */
    public const val MAX_CHAPTER_UTF8_BYTES: Int = 8 * 1024 * 1024

    /**
     * A plan whose outline is estimated ([TextSplitPlan.estimatedOutlineJsonChars]) at more than this is too large:
     * 85% of the store's limit, which leaves room for what the estimate leaves out. Sections are then made longer.
     */
    public const val MAX_OUTLINE_ESTIMATE_CHARS: Int = 3_400_000

    /**
     * The blocks of a whole book, divided among its chapters by length (rule 6, docs/architecture/0011 section 3.3): the
     * manifests of all chapters stay small enough for the commit to hold them (a text of a gigabyte has millions of paragraphs).
     * A block is then about 5,000 characters of a book of 300 million. A chapter has at least one.
     */
    public const val BLOCK_BUDGET: Int = 65_536

    /** Each retry of a plan that was too large cuts sections this many times longer. */
    public const val SECTION_GROWTH_FACTOR: Int = 2

    internal const val MAX_ATTEMPTS: Int = 24
}

/** [detectorVersion] with the large-text rules [rules] recorded in it. */
internal fun detectorVersionWithLargeRules(detectorVersion: Int, rules: Int = LARGE_TEXT_RULES_VERSION): Int =
    detectorVersion % LARGE_RULES_STRIDE + rules * LARGE_RULES_STRIDE

/** The large-text rules a plan of [detectorVersion] was made by; 0 for a plan of the old rules. */
internal fun largeTextRulesVersionOf(detectorVersion: Int): Int = detectorVersion / LARGE_RULES_STRIDE

/** The detector version of [detectorVersion] without the large-text rules in it. */
internal fun outlineDetectorVersionOf(detectorVersion: Int): Int = detectorVersion % LARGE_RULES_STRIDE

/** Whether a plan of this [detectorVersion] (or a question that carries it) is the plan of a large text. */
public fun isLargeTextPlanVersion(detectorVersion: Int): Boolean = largeTextRulesVersionOf(detectorVersion) > 0

private const val LARGE_RULES_STRIDE: Int = 1000

/** The detected [outline] of a large text and the [plan] cut from it (chapters that were too long are cut again, so the plan has more than the outline). */
public class LargeTextSplit(public val outline: TextOutline, public val plan: TextSplitPlan)

/** The section length of a text of [totalChars] characters without headings (rule 2). */
public fun largeTextFallbackSectionChars(totalChars: Int): Int =
    maxOf(
        LargeTextRules.MIN_FALLBACK_SECTION_CHARS.toLong(),
        (totalChars.toLong() + LargeTextRules.TARGET_FALLBACK_SECTIONS - 1) / LargeTextRules.TARGET_FALLBACK_SECTIONS,
    ).toInt()

/**
 * The section lengths the split preview of a large text offers for cutting it by size: the fallback length
 * ([largeTextFallbackSectionChars]) and two and four times it, so each makes at most about 8,000 sections.
 */
public fun largeTextSectionChoices(totalChars: Int): List<Int> {
    val base = largeTextFallbackSectionChars(totalChars)
    return listOf(base, base * 2, base * 4).distinct()
}

/**
 * The outline of a large [text] by the large-text rules: [detectTextOutline] with a heading candidate cap
 * (more candidates make it a text without headings) and sections of [sectionChars] when it has none.
 */
public fun detectLargeTextOutline(
    text: CharSequence,
    sectionChars: Int = largeTextFallbackSectionChars(text.length),
    cancellationCheckpoint: () -> Unit = {},
    /** The title of the book ([TextOutlineOptions.titleHint]). */
    titleHint: String? = null,
): TextOutline {
    val options = TextOutlineOptions(
        fallbackSectionChars = sectionChars,
        maximumCandidates = LargeTextRules.MAX_OUTLINE_CANDIDATES,
        titleHint = titleHint,
    )
    val outline = detectTextOutline(text, options, cancellationCheckpoint)
    return TextOutline(outline.entries, detectorVersionWithLargeRules(outline.detectorVersion))
}

/** The outline of [text] cut by size alone, sections of [sectionChars]. */
internal fun sizeOnlyLargeOutline(text: CharSequence, sectionChars: Int, cancellationCheckpoint: () -> Unit): TextOutline =
    TextOutline(
        sizeFallbackEntries(text, TextOutlineOptions(fallbackSectionChars = sectionChars), cancellationCheckpoint),
        detectorVersionWithLargeRules(TEXT_OUTLINE_DETECTOR_VERSION),
    )

/**
 * The default plan of a large [text] (the rules of [LARGE_TEXT_RULES_VERSION], all frozen):
 *
 * 1. the outline is detected as for any text, but more than [LargeTextRules.MAX_OUTLINE_CANDIDATES] heading
 *    candidates make it a text without headings;
 * 2. a text without headings is cut into sections of `max(15,000, ceil(length / 8,000))` characters, so that
 *    there are about 8,000 of them, never one chapter holding what the first sections left;
 * 3. a chapter of more than [LargeTextRules.MAX_CHAPTER_UTF8_BYTES] bytes is cut again, by [enforcingLargeTextRules];
 * 4. a plan that has too many chapters, or whose outline would not fit the store, is made again by size alone with
 *    sections twice as long, and again, until it fits. A large text is never one unit.
 *
 * Pure and deterministic in the text and the [titleHint] (the title of the book: [TextOutlineOptions.titleHint]); the text is read in blocks.
 * [cancellationCheckpoint] may throw.
 */
public fun largeTextSplit(text: CharSequence, cancellationCheckpoint: () -> Unit = {}, titleHint: String? = null): LargeTextSplit {
    var sectionChars = largeTextFallbackSectionChars(text.length)
    var outline = detectLargeTextOutline(text, sectionChars, cancellationCheckpoint, titleHint)
    repeat(LargeTextRules.MAX_ATTEMPTS) {
        val plan = TextSplitPlan.fromOutline(outline, text, titleHint)
        val chapters = ChapterCutter(text, cancellationCheckpoint).chaptersOf(plan)
        if (chapters.size <= MAX_TEXT_SPLIT_CHAPTERS) {
            val capped = TextSplitPlan(plan.detectorVersion, chapters, userAdjusted = false, titleHint = plan.titleHint)
            if (capped.estimatedOutlineJsonChars() <= LargeTextRules.MAX_OUTLINE_ESTIMATE_CHARS) {
                return LargeTextSplit(outline, capped)
            }
        }
        sectionChars = minOf(sectionChars.toLong() * LargeTextRules.SECTION_GROWTH_FACTOR, maxOf(text.length, 1).toLong()).toInt()
        outline = sizeOnlyLargeOutline(text, sectionChars, cancellationCheckpoint)
    }
    // Sections as long as the text leave only the chapters the byte limit makes, a few hundred.
    error("A large text could not be cut into a plan the library can store")
}

/**
 * This plan under the large-text rules for [text]: its detector version records them, and a chapter of more than
 * [LargeTextRules.MAX_CHAPTER_UTF8_BYTES] bytes is cut again, so a plan the user adjusted (merged chapters, a cut by size)
 * can never make a chapter the reader cannot hold. Cutting is idempotent. Throws [TextSplitTooLargeException] when
 * the plan has too many chapters, or an outline too large for the store, once the long chapters are cut.
 */
public fun TextSplitPlan.enforcingLargeTextRules(
    text: CharSequence,
    cancellationCheckpoint: () -> Unit = {},
): TextSplitPlan {
    val chapters = ChapterCutter(text, cancellationCheckpoint).chaptersOf(this)
    if (chapters.size > MAX_TEXT_SPLIT_CHAPTERS) {
        throw TextSplitTooLargeException(chapters.size.toLong() * UNIT_ESTIMATE_CHARS, MAX_CONTENT_METADATA_JSON_CHARS)
    }
    val enforced = TextSplitPlan(
        detectorVersion = detectorVersionWithLargeRules(detectorVersion, maxOf(largeTextRulesVersion, LARGE_TEXT_RULES_VERSION)),
        chapters = chapters,
        userAdjusted = userAdjusted,
        source = source,
        plannerVersion = plannerVersion,
        titleHint = titleHint,
    )
    val estimate = enforced.estimatedOutlineJsonChars()
    if (estimate > MAX_CONTENT_METADATA_JSON_CHARS) throw TextSplitTooLargeException(estimate, MAX_CONTENT_METADATA_JSON_CHARS)
    return enforced
}

private const val UNIT_ESTIMATE_CHARS: Long = 330L
private const val CUT_CHUNK_CHARS: Int = 64 * 1024
private const val ONE_BYTE_BELOW: Int = 0x80
private const val TWO_BYTES_BELOW: Int = 0x800

/** The UTF-8 bytes of [char]; the two halves of a surrogate pair count two each, four for the pair. */
internal fun utf8UnitsOf(char: Char): Int = when {
    char.code < ONE_BYTE_BELOW -> 1
    char.code < TWO_BYTES_BELOW || char.isSurrogate() -> 2
    else -> 3
}

/** The canonical UTF-8 bytes of `text[start, end)`, read in blocks. */
public fun utf8BytesOf(text: CharSequence, start: Int, end: Int, cancellationCheckpoint: () -> Unit = {}): Long {
    val buffer = CharArray(minOf(CUT_CHUNK_CHARS, maxOf(end - start, 1)))
    var bytes = 0L
    var position = start
    while (position < end) {
        cancellationCheckpoint()
        val count = minOf(buffer.size, end - position)
        text.readChars(position, buffer, count)
        for (index in 0 until count) bytes += utf8UnitsOf(buffer[index])
        position += count
    }
    return bytes
}

/**
 * Cuts the chapters of a plan that are longer than [LargeTextRules.MAX_CHAPTER_UTF8_BYTES] in one forward pass over
 * their text. A cut is made at the last line start that keeps the piece within the limit (a line is a paragraph
 * here), and, for a line that is longer than the limit by itself, at the last character that does, never between
 * the two halves of a surrogate pair. The pieces after the first of a chapter titled `T` are titled `T (2)`, `T (3)`
 * and so on (a blank title stays blank: such a piece is a part, and the parts of the plan are numbered again).
 */
private class ChapterCutter(private val text: CharSequence, private val cancellationCheckpoint: () -> Unit) {
    private val buffer = CharArray(CUT_CHUNK_CHARS)
    private val limit = LargeTextRules.MAX_CHAPTER_UTF8_BYTES.toLong()

    fun chaptersOf(plan: TextSplitPlan): List<TextSplitChapter> {
        val result = ArrayList<TextSplitChapter>(plan.chapters.size)
        var cutBlankTitle = false
        plan.chapters.forEachIndexed { index, chapter ->
            val end = plan.chapters.getOrNull(index + 1)?.startUtf16 ?: text.length
            result += chapter
            cutsOf(chapter.startUtf16, end).forEachIndexed { cutIndex, start ->
                if (chapter.title.isBlank()) cutBlankTitle = true
                result += continuationOf(chapter, start, cutIndex + 2)
            }
        }
        return if (cutBlankTitle) renumberedParts(result) else result
    }

    private fun continuationOf(chapter: TextSplitChapter, start: Int, number: Int): TextSplitChapter =
        if (chapter.title.isBlank()) {
            TextSplitChapter(startUtf16 = start, title = "", kind = TextSplitChapterKind.PART, partNumber = 1, volumeTitle = chapter.volumeTitle)
        } else {
            TextSplitChapter(
                startUtf16 = start,
                title = continuationTitle(chapter.title, number),
                kind = TextSplitChapterKind.HEADING,
                volumeTitle = chapter.volumeTitle,
            )
        }

    private fun renumberedParts(chapters: List<TextSplitChapter>): List<TextSplitChapter> {
        var parts = 0
        return chapters.map { if (it.kind == TextSplitChapterKind.PART) it.copy(partNumber = ++parts) else it }
    }

    /** The starts, inside `(start, end)`, of the pieces after the first that the chapter `[start, end)` is cut into. */
    @Suppress("CyclomaticComplexMethod", "NestedBlockDepth") // One forward pass with the state of the piece it is in.
    fun cutsOf(start: Int, end: Int): List<Int> {
        if ((end - start).toLong() * MAX_BYTES_PER_CHAR <= limit) return emptyList()
        val cuts = ArrayList<Int>()
        var cum = 0L
        var pieceStart = start
        var pieceStartCum = 0L
        var lineStart = -1
        var lineStartCum = 0L
        var highAt = -1
        var cumBeforeHigh = 0L
        var position = start
        while (position < end) {
            cancellationCheckpoint()
            val count = minOf(buffer.size, end - position)
            text.readChars(position, buffer, count)
            for (offset in 0 until count) {
                val char = buffer[offset]
                val index = position + offset
                val units = utf8UnitsOf(char)
                while (cum - pieceStartCum + units > limit) {
                    val cutAt: Int
                    val cutCum: Long
                    when {
                        lineStart > pieceStart -> { cutAt = lineStart; cutCum = lineStartCum }
                        char.isLowSurrogate() && highAt == index - 1 -> { cutAt = index - 1; cutCum = cumBeforeHigh }
                        else -> { cutAt = index; cutCum = cum }
                    }
                    cuts += cutAt
                    pieceStart = cutAt
                    pieceStartCum = cutCum
                    lineStart = -1
                }
                if (char.isHighSurrogate()) {
                    highAt = index
                    cumBeforeHigh = cum
                }
                cum += units
                if (char == '\n' && index + 1 < end) {
                    lineStart = index + 1
                    lineStartCum = cum
                }
            }
            position += count
        }
        return cuts
    }
}

private const val MAX_BYTES_PER_CHAR: Long = 3L

/** [base] with ` (number)` after it, the base shortened (never to half of a surrogate pair) so the whole fits a title. */
internal fun continuationTitle(base: String, number: Int): String {
    val suffix = " ($number)"
    val room = MAX_SPLIT_TITLE_CHARS - suffix.length
    if (base.length <= room) return base + suffix
    var head = base.take(room)
    if (head.isNotEmpty() && head.last().isHighSurrogate()) head = head.dropLast(1)
    return head.trimEnd() + suffix
}
