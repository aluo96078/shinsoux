package dev.shinsou.kmp.local

import dev.shinsou.kmp.content.acquisition.RichOutlinePlans
import dev.shinsou.kmp.content.acquisition.TextSplitChapterKind
import dev.shinsou.kmp.content.acquisition.TextSplitPlan
import dev.shinsou.kmp.content.acquisition.TextSplitPlanSource
import dev.shinsou.kmp.content.acquisition.indexOfChar
import dev.shinsou.kmp.content.acquisition.largeTextSectionChoices
import dev.shinsou.kmp.content.acquisition.textSizeSectionStarts
import dev.shinsou.kmp.content.acquisition.readText
import dev.shinsou.kmp.contract.LocalTextSizeSplit
import dev.shinsou.kmp.contract.LocalTextSplitAlternative
import dev.shinsou.kmp.contract.LocalTextSplitEntry
import dev.shinsou.kmp.contract.LocalTextSplitKind
import dev.shinsou.kmp.contract.LocalTextSplitQuestion
import dev.shinsou.kmp.contract.LocalTextSplitSource
import dev.shinsou.kmp.contract.LocalTextSplitSuspicion

/**
 * The question for a rich EPUB ([plans] of its canonical [text], docs/architecture/0010 section 3.8): the preferred plan's
 * chapters are the detected ones and the other plans' are alternatives to switch to in the preview. Holds no copy of the
 * text, as [buildTextSplitQuestion] does not.
 */
@Suppress("LongParameterList") // What the question is built from; the last is only for a large book.
internal fun buildRichTextSplitQuestion(
    documentName: String,
    text: CharSequence,
    plans: RichOutlinePlans,
    previousPlanTooLarge: Boolean,
    cancellationCheckpoint: () -> Unit,
    large: Boolean = false,
): LocalTextSplitQuestion {
    val default = plans.defaultPlan
    return LocalTextSplitQuestion(
        documentName = documentName,
        textLength = text.length,
        detected = richEntriesOf(default, text, cancellationCheckpoint),
        // A book too large to hold is offered the section lengths of a large text, each about 8,000 sections at most.
        sizeSplits = (if (large) largeTextSectionChoices(text.length) else TEXT_SPLIT_SECTION_CHARS).map { chars ->
            LocalTextSizeSplit(chars, textSizeSectionStarts(text, chars, cancellationCheckpoint))
        },
        detectorVersion = default.detectorVersion,
        previousPlanTooLarge = previousPlanTooLarge,
        largeText = large,
        source = default.source.toLocal(),
        alternatives = plans.plans.filter { it !== default }.map { plan ->
            LocalTextSplitAlternative(plan.source.toLocal(), richEntriesOf(plan, text, cancellationCheckpoint))
        },
    )
}

private fun richEntriesOf(plan: TextSplitPlan, text: CharSequence, checkpoint: () -> Unit): List<LocalTextSplitEntry> {
    val lengths = plan.chapters.indices.map { index ->
        (plan.chapters.getOrNull(index + 1)?.startUtf16 ?: text.length) - plan.chapters[index].startUtf16
    }
    val median = lengths.sorted().let { if (it.isEmpty()) 0 else it[it.size / 2] }
    return plan.chapters.mapIndexed { index, chapter ->
        if (index % QUESTION_CHECKPOINT_CHAPTERS == 0) checkpoint()
        val suspicions = LinkedHashSet<LocalTextSplitSuspicion>()
        if (index > 0 && lengths[index] < RICH_SHORT_CHAPTER_CHARS) suspicions += LocalTextSplitSuspicion.TOO_SHORT
        if (lengths[index] > RICH_LONG_CHAPTER_FACTOR * median && lengths[index] > RICH_LONG_CHAPTER_CHARS) {
            suspicions += LocalTextSplitSuspicion.TOO_LONG
        }
        LocalTextSplitEntry(
            startUtf16 = chapter.startUtf16,
            title = chapter.title,
            kind = chapter.kind.toLocalKind(),
            partNumber = chapter.partNumber,
            volumeTitle = chapter.volumeTitle,
            suspicions = suspicions,
            contextBefore = "",
            contextAfter = text.contextAfter(chapter.startUtf16, chapter.kind == TextSplitChapterKind.HEADING),
        )
    }
}

/** The first line of text after a chapter's heading (or at its start), bounded and without picture characters. */
private fun CharSequence.contextAfter(start: Int, skipHeading: Boolean): String {
    var at = start.coerceAtMost(length)
    if (skipHeading) {
        val end = indexOfChar('\n', at)
        at = if (end < 0) length else end + 1
    }
    val limit = (at + RICH_CONTEXT_SCAN_CHARS).coerceAtMost(length)
    while (at < limit && (this[at].isWhitespace() || this[at] == '￼')) at++
    var end = at
    while (end < limit && this[end] != '\n' && end - at < RICH_CONTEXT_CHARS) end++
    var line = readText(at, end).replace('￼', ' ').trim()
    if (line.isNotEmpty() && line.last().isHighSurrogate()) line = line.dropLast(1)
    return line.map { if (it.isISOControl()) ' ' else it }.joinToString("")
}

private fun TextSplitChapterKind.toLocalKind(): LocalTextSplitKind = when (this) {
    TextSplitChapterKind.HEADING -> LocalTextSplitKind.HEADING
    TextSplitChapterKind.LEADING -> LocalTextSplitKind.LEADING
    TextSplitChapterKind.PART -> LocalTextSplitKind.PART
}

private fun TextSplitPlanSource.toLocal(): LocalTextSplitSource = when (this) {
    TextSplitPlanSource.DETECTOR -> LocalTextSplitSource.DETECTOR
    TextSplitPlanSource.NAVIGATION -> LocalTextSplitSource.NAVIGATION
    TextSplitPlanSource.HEADINGS -> LocalTextSplitSource.HEADINGS
}

private const val QUESTION_CHECKPOINT_CHAPTERS: Int = 1024
private const val RICH_SHORT_CHAPTER_CHARS: Int = 200
private const val RICH_LONG_CHAPTER_FACTOR: Int = 8
private const val RICH_LONG_CHAPTER_CHARS: Int = 30_000
private const val RICH_CONTEXT_SCAN_CHARS: Int = 400
private const val RICH_CONTEXT_CHARS: Int = 32
