package dev.shinsou.kmp.local

import dev.shinsou.kmp.content.acquisition.TextOutline
import dev.shinsou.kmp.content.acquisition.TextOutlineEntry
import dev.shinsou.kmp.content.acquisition.TextOutlineSuspicion
import dev.shinsou.kmp.content.acquisition.TextSplitChapterKind
import dev.shinsou.kmp.content.acquisition.TextSplitPlan
import dev.shinsou.kmp.content.acquisition.isLargeTextPlanVersion
import dev.shinsou.kmp.content.acquisition.largeTextSectionChoices
import dev.shinsou.kmp.content.acquisition.textSizeSectionStarts
import dev.shinsou.kmp.content.acquisition.readText
import dev.shinsou.kmp.content.acquisition.indexOfChar
import dev.shinsou.kmp.contract.LocalTextSizeSplit
import dev.shinsou.kmp.contract.LocalTextSplitChoice
import dev.shinsou.kmp.contract.LocalTextSplitEntry
import dev.shinsou.kmp.contract.LocalTextSplitKind
import dev.shinsou.kmp.contract.LocalTextSplitQuestion
import dev.shinsou.kmp.contract.LocalTextSplitSuspicion

/** The section lengths (in characters) a user can cut a text by in the split preview. */
public val TEXT_SPLIT_SECTION_CHARS: List<Int> = listOf(10_000, 20_000, 50_000)

/** The plan as the answer to a [LocalTextSplitQuestion]. */
public fun TextSplitPlan.toLocalTextSplitChoice(): LocalTextSplitChoice = LocalTextSplitChoice(canonicalJson())

/**
 * The chapters detected in a text: its [outline] and the [plan] cut from it. A [stored] plan is the one the library holds for the file
 * (docs/reports/0013 section 9.C): the question carries it as it is, so that confirming it unedited imports exactly it.
 */
internal class DetectedSplit(val outline: TextOutline, val plan: TextSplitPlan, val stored: Boolean = false)

/**
 * The question for a text whose [detected] chapters (plan and outline, both of [text]) the user may adjust: one entry
 * per chapter of the plan, with the flags of the outline entry that heads it and a few characters
 * around it, and the text cut by each [TEXT_SPLIT_SECTION_CHARS]. Holds no copy of the text.
 */
internal fun buildTextSplitQuestion(
    documentName: String,
    text: CharSequence,
    detected: DetectedSplit,
    previousPlanTooLarge: Boolean,
    cancellationCheckpoint: () -> Unit,
): LocalTextSplitQuestion {
    val large = isLargeTextPlanVersion(detected.plan.detectorVersion)
    val sectionLengths = if (large) largeTextSectionChoices(text.length) else TEXT_SPLIT_SECTION_CHARS
    val plan = detected.plan
    val entries = detected.outline.entries
    var cursor = 0
    val chapters = plan.chapters.mapIndexed { index, chapter ->
        if (index % QUESTION_CHECKPOINT_CHAPTERS == 0) cancellationCheckpoint()
        val end = plan.chapters.getOrNull(index + 1)?.startUtf16 ?: Int.MAX_VALUE
        // The outline entry that heads the chapter is the last one in it: a volume heading carried
        // into the chapter after it comes first.
        var heading: TextOutlineEntry? = null
        while (cursor < entries.size && entries[cursor].startUtf16 < end) heading = entries[cursor++]
        val anchor = heading?.startUtf16?.coerceAtLeast(chapter.startUtf16) ?: chapter.startUtf16
        val isHeading = chapter.kind == TextSplitChapterKind.HEADING
        LocalTextSplitEntry(
            startUtf16 = chapter.startUtf16,
            title = chapter.title,
            kind = chapter.kind.toLocal(),
            partNumber = chapter.partNumber,
            volumeTitle = chapter.volumeTitle,
            suspicions = heading?.suspicions.orEmpty().mapTo(LinkedHashSet()) { it.toLocal() },
            contextBefore = text.lineBefore(anchor),
            contextAfter = if (isHeading) text.lineAfterHeading(anchor) else text.firstLineFrom(anchor),
        )
    }
    return LocalTextSplitQuestion(
        documentName = documentName,
        textLength = text.length,
        detected = chapters,
        sizeSplits = sectionLengths.map { chars ->
            LocalTextSizeSplit(chars, textSizeSectionStarts(text, chars, cancellationCheckpoint))
        },
        detectorVersion = plan.detectorVersion,
        previousPlanTooLarge = previousPlanTooLarge,
        largeText = large,
        storedPlanJson = if (detected.stored) plan.canonicalJson() else null,
        titleHint = plan.titleHint,
    )
}

private fun TextSplitChapterKind.toLocal(): LocalTextSplitKind = when (this) {
    TextSplitChapterKind.HEADING -> LocalTextSplitKind.HEADING
    TextSplitChapterKind.LEADING -> LocalTextSplitKind.LEADING
    TextSplitChapterKind.PART -> LocalTextSplitKind.PART
}

private fun TextOutlineSuspicion.toLocal(): LocalTextSplitSuspicion = when (this) {
    TextOutlineSuspicion.NUMBER_OUT_OF_ORDER -> LocalTextSplitSuspicion.OUT_OF_ORDER
    TextOutlineSuspicion.DUPLICATE_NUMBER -> LocalTextSplitSuspicion.DUPLICATE
    TextOutlineSuspicion.VERY_SHORT -> LocalTextSplitSuspicion.TOO_SHORT
    TextOutlineSuspicion.VERY_LONG -> LocalTextSplitSuspicion.TOO_LONG
    TextOutlineSuspicion.LOW_CONFIDENCE -> LocalTextSplitSuspicion.LOW_CONFIDENCE
}

/** The tail of the last non-blank line before [position], bounded: where the user sees what precedes a heading. */
private fun CharSequence.lineBefore(position: Int): String {
    var end = position.coerceAtMost(length)
    val floor = (end - CONTEXT_SCAN_CHARS).coerceAtLeast(0)
    while (end > floor && this[end - 1].isWhitespace()) end--
    if (end <= floor) return ""
    var start = end
    while (start > floor && this[start - 1] != '\n' && end - start < CONTEXT_BEFORE_CHARS) start--
    return readText(start, end).contextText()
}

/** The first non-blank line after the heading line at [position], bounded. */
private fun CharSequence.lineAfterHeading(position: Int): String {
    val limit = (position + CONTEXT_SCAN_CHARS).coerceAtMost(length)
    val headingEnd = indexOfChar('\n', position).let { if (it < 0 || it >= limit) return "" else it }
    return firstLineFrom(headingEnd + 1, limit)
}

/** The first non-blank line at or after [from], bounded. */
private fun CharSequence.firstLineFrom(from: Int, limit: Int = (from + CONTEXT_SCAN_CHARS).coerceAtMost(length)): String {
    var start = from.coerceAtMost(length)
    while (start < limit && this[start].isWhitespace()) start++
    if (start >= limit) return ""
    var end = start
    while (end < limit && this[end] != '\n' && end - start < CONTEXT_AFTER_CHARS) end++
    return readText(start, end).contextText()
}

/** A context snippet on one line, never ending on half of a surrogate pair. */
private fun String.contextText(): String {
    val oneLine = map { if (it.isISOControl()) ' ' else it }.joinToString("").trim()
    return when {
        oneLine.isEmpty() -> ""
        oneLine.first().isLowSurrogate() -> oneLine.drop(1)
        oneLine.last().isHighSurrogate() -> oneLine.dropLast(1)
        else -> oneLine
    }
}

private const val QUESTION_CHECKPOINT_CHAPTERS: Int = 1024
private const val CONTEXT_BEFORE_CHARS: Int = 24
private const val CONTEXT_AFTER_CHARS: Int = 32
private const val CONTEXT_SCAN_CHARS: Int = 400
