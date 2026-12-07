package dev.shinsou.kmp.local

import dev.shinsou.kmp.content.acquisition.TextSplitChapter
import dev.shinsou.kmp.content.acquisition.RICH_OUTLINE_PLANNER_VERSION
import dev.shinsou.kmp.content.acquisition.TextSplitChapterKind
import dev.shinsou.kmp.content.acquisition.TextSplitPlan
import dev.shinsou.kmp.content.acquisition.TextSplitPlanSource
import dev.shinsou.kmp.content.acquisition.sanitizeSplitTitle
import dev.shinsou.kmp.contract.LocalTextSplitEntry
import dev.shinsou.kmp.contract.LocalTextSplitKind
import dev.shinsou.kmp.contract.LocalTextSplitQuestion
import dev.shinsou.kmp.contract.LocalTextSplitSource
import dev.shinsou.kmp.contract.LocalTextSplitSuspicion
import dev.shinsou.kmp.domain.content.MAX_CONTENT_METADATA_JSON_CHARS

/** How the split preview cuts the text before the user edits single chapters. */
public sealed interface TextSplitMode {
    /** The chapters the question's own [LocalTextSplitQuestion.source] found: the detector's for a TXT, the preferred source's for a rich EPUB. */
    public data object Detected : TextSplitMode

    /** The chapters another [source] makes of the text (one of [LocalTextSplitQuestion.alternatives]). */
    public data class FromSource(val source: LocalTextSplitSource) : TextSplitMode

    /** Sections of about [sectionChars] characters, cut at paragraph boundaries. */
    public data class BySize(val sectionChars: Int) : TextSplitMode

    /** The whole text as one chapter: no split. */
    public data object WholeBook : TextSplitMode
}

/**
 * What the user changed in the split preview, kept small: the mode, and per mode the indices of the
 * chapters that no longer start a chapter and the titles typed over the detected ones. It holds no
 * text and no plan; [TextSplitEditor.view] turns it into one. Indices are those of the rows of the
 * mode, so each mode keeps its own edits and switching back finds them again.
 */
public data class TextSplitEdits(
    val mode: TextSplitMode = TextSplitMode.Detected,
    private val uncheckedByMode: Map<TextSplitMode, Set<Int>> = emptyMap(),
    private val titlesByMode: Map<TextSplitMode, Map<Int, String>> = emptyMap(),
) {
    /** The rows of the current mode that are merged into the row before them. */
    public val unchecked: Set<Int> get() = uncheckedByMode[mode].orEmpty()

    /** The titles the user typed over the rows of the current mode, by row index. */
    public val titles: Map<Int, String> get() = titlesByMode[mode].orEmpty()

    public fun withMode(newMode: TextSplitMode): TextSplitEdits = copy(mode = newMode)

    /** Row [index] starts a chapter again ([checked]) or is merged into the previous one. The first row always starts one. */
    public fun withChecked(index: Int, checked: Boolean): TextSplitEdits =
        if (index <= 0) this else copy(uncheckedByMode = uncheckedByMode + (mode to if (checked) unchecked - index else unchecked + index))

    /** Row [index] is titled [title] (already cleaned), or its typed title is cleared when [title] is null. */
    internal fun withTitle(index: Int, title: String?): TextSplitEdits {
        val next = if (title == null) titles - index else titles + (index to title)
        return copy(titlesByMode = titlesByMode + (mode to next))
    }

    /** True when nothing was changed in the current mode (and it is one a planner made, not a cut by size). */
    internal val isUntouched: Boolean
        get() = (mode == TextSplitMode.Detected || mode is TextSplitMode.FromSource) && unchecked.isEmpty() && titles.isEmpty()
}

/** One row of the split preview list: a chapter the text could start here, merged away or not. */
public data class TextSplitRow(
    public val index: Int,
    public val startUtf16: Int,
    /** The title as it is now: typed, else detected. Blank for leading text and parts, which the UI names. */
    public val title: String,
    public val kind: LocalTextSplitKind,
    /** The number of a [LocalTextSplitKind.PART] row among the chapters, after merges. */
    public val partNumber: Int?,
    public val volumeTitle: String?,
    /** The characters of the chapter; for a row merged away, of its own section. */
    public val lengthChars: Int,
    /** The row starts a chapter. A merged row's text belongs to the chapter before it. */
    public val checked: Boolean,
    /** Whether the row may be unchecked: every row but the first. */
    public val canUncheck: Boolean,
    /** The user typed this title. */
    public val renamed: Boolean,
    public val suspicions: Set<LocalTextSplitSuspicion>,
    public val contextBefore: String,
    public val contextAfter: String,
)

/** The numbers above the list of the split preview. */
public data class TextSplitSummary(
    val chapterCount: Int,
    val shortestChars: Int,
    val medianChars: Int,
    val longestChars: Int,
    /** The chapters (rows that start one) with at least one suspicion. */
    val suspiciousCount: Int,
)

/**
 * The state of the split preview of a text as the pure function of the [question] and the user's
 * [TextSplitEdits]: it makes the [TextSplitPlan] the import commits and everything the preview shows.
 * Pure and deterministic; no platform or UI types, and it keeps no copy of the text.
 */
public class TextSplitEditor(public val question: LocalTextSplitQuestion) {
    /** The modes the preview offers, the detected one first. */
    public val modes: List<TextSplitMode> =
        listOf(TextSplitMode.Detected) +
            question.alternatives.map { TextSplitMode.FromSource(it.source) } +
            question.sizeSplits.map { TextSplitMode.BySize(it.sectionChars) } +
            TextSplitMode.WholeBook

    public fun view(edits: TextSplitEdits = TextSplitEdits()): TextSplitView = TextSplitView(this, edits)

    internal fun rowsOf(mode: TextSplitMode): List<LocalTextSplitEntry> = when (mode) {
        TextSplitMode.Detected -> question.detected
        is TextSplitMode.FromSource -> question.alternatives.firstOrNull { it.source == mode.source }?.entries
            ?: question.detected
        is TextSplitMode.BySize -> question.sizeSplits.firstOrNull { it.sectionChars == mode.sectionChars }
            ?.starts?.mapIndexed(::sizeEntry)
            ?: listOf(sizeEntry(0, 0))
        TextSplitMode.WholeBook -> listOf(sizeEntry(0, 0))
    }

    private fun sizeEntry(index: Int, start: Int) = LocalTextSplitEntry(
        startUtf16 = start,
        title = "",
        kind = LocalTextSplitKind.PART,
        partNumber = index + 1,
        volumeTitle = null,
        suspicions = emptySet(),
        contextBefore = "",
        contextAfter = "",
    )
}

/**
 * The [TextSplitEditor] question with [edits] applied. Cheap to make: it holds arrays of the size of
 * the rows (lengths, which rows start a chapter), never the text. Rows are made on demand
 * ([row]), so a list of 10,000 of them costs only what is shown.
 */
public class TextSplitView internal constructor(editor: TextSplitEditor, public val edits: TextSplitEdits) {
    private val rows: List<LocalTextSplitEntry> = editor.rowsOf(edits.mode)
    private val textLength: Int = editor.question.textLength
    private val detectorVersion: Int = editor.question.detectorVersion
    private val storedPlanJson: String? = editor.question.storedPlanJson
    private val titleHint: String? = editor.question.titleHint
    private val planSource: TextSplitPlanSource = when (val mode = edits.mode) {
        TextSplitMode.Detected -> editor.question.source.toPlanSource()
        is TextSplitMode.FromSource -> mode.source.toPlanSource()
        // A cut by size is no planner's: it is one plan whatever the text was read from.
        else -> TextSplitPlanSource.DETECTOR
    }
    private val checked = BooleanArray(rows.size) { it == 0 || it !in edits.unchecked }
    private val lengths = IntArray(rows.size)
    private val partNumbers = IntArray(rows.size)

    /** The number of rows of the list, merged ones included. */
    public val rowCount: Int get() = rows.size

    /** Whether the plan this makes differs from the detected one: the user changed something. */
    public val isAdjusted: Boolean = !edits.isUntouched

    public val summary: TextSplitSummary

    /** The indices of the rows with a suspicion, merged ones included, for the "only suspicious" filter. */
    public val suspiciousRows: List<Int>

    init {
        var chapterStart = 0
        var checkedCount = 0
        var parts = 0
        val renumber = edits.unchecked.isNotEmpty()
        val chapterLengths = ArrayList<Int>(rows.size)
        var suspiciousCount = 0
        for (index in rows.indices) {
            val next = rows.getOrNull(index + 1)?.startUtf16 ?: textLength
            val own = (next - rows[index].startUtf16).coerceAtLeast(0)
            lengths[index] = own
            if (checked[index]) {
                checkedCount++
                chapterStart = index
                chapterLengths += own
                if (rows[index].suspicions.isNotEmpty()) suspiciousCount++
                if (rows[index].kind == LocalTextSplitKind.PART && index !in edits.titles) parts++
            } else {
                // A merged row's text belongs to the chapter that heads it.
                lengths[chapterStart] += own
                chapterLengths[chapterLengths.lastIndex] += own
            }
            partNumbers[index] = if (renumber && checked[index]) parts else rows[index].partNumber ?: 0
        }
        // Lengths of the merged rows stay their own; those of chapter heads were grown above.
        val sorted = chapterLengths.sorted()
        summary = TextSplitSummary(
            chapterCount = checkedCount,
            shortestChars = sorted.firstOrNull() ?: 0,
            medianChars = sorted.medianOrZero(),
            longestChars = sorted.lastOrNull() ?: 0,
            suspiciousCount = suspiciousCount,
        )
        suspiciousRows = rows.indices.filter { rows[it].suspicions.isNotEmpty() }
    }

    public fun row(index: Int): TextSplitRow {
        val entry = rows[index]
        val typed = edits.titles[index]
        val numbered = typed == null && entry.kind == LocalTextSplitKind.PART
        return TextSplitRow(
            index = index,
            startUtf16 = entry.startUtf16,
            title = typed ?: entry.title,
            kind = if (typed != null) LocalTextSplitKind.HEADING else entry.kind,
            partNumber = partNumbers[index].takeIf { numbered && it > 0 },
            volumeTitle = entry.volumeTitle,
            lengthChars = lengths[index],
            checked = checked[index],
            canUncheck = index > 0,
            renamed = typed != null,
            suspicions = entry.suspicions,
            contextBefore = entry.contextBefore,
            contextAfter = entry.contextAfter,
        )
    }

    /** The edits of this view with row [index] merged into the previous one, or starting a chapter again. */
    public fun withChecked(index: Int, checked: Boolean): TextSplitEdits = edits.withChecked(index, checked)

    /**
     * The edits of this view with row [index] titled [title]. A title that is blank, or that the row
     * has by detection, clears the typed one: the row is then not renamed.
     */
    public fun withTitle(index: Int, title: String): TextSplitEdits {
        val cleaned = sanitizeSplitTitle(title)
        return edits.withTitle(index, cleaned.takeUnless { it.isEmpty() || it == rows[index].title })
    }

    /** The detected title of row [index] (blank for leading text and parts): what renaming it back to restores. */
    public fun detectedTitle(index: Int): String = rows[index].title

    /** The chapters this view starts: the plan the import commits. */
    public fun plan(): TextSplitPlan {
        // Nothing was changed of a plan the library holds: it is answered as it is, not rebuilt from the rows (its flags and digest stay).
        if (!isAdjusted && edits.mode == TextSplitMode.Detected) {
            storedPlanJson?.let { json -> runCatching { TextSplitPlan.fromCanonicalJson(json) }.getOrNull() }?.let { return it }
        }
        val chapters = ArrayList<TextSplitChapter>(summary.chapterCount)
        for (index in rows.indices) {
            if (!checked[index]) continue
            val entry = rows[index]
            val typed = edits.titles[index]
            chapters += when {
                typed != null -> TextSplitChapter(
                    startUtf16 = entry.startUtf16,
                    title = typed,
                    kind = TextSplitChapterKind.HEADING,
                    volumeTitle = entry.volumeTitle,
                )
                entry.kind == LocalTextSplitKind.HEADING -> TextSplitChapter(
                    startUtf16 = entry.startUtf16,
                    title = entry.title,
                    kind = TextSplitChapterKind.HEADING,
                    volumeTitle = entry.volumeTitle,
                )
                entry.kind == LocalTextSplitKind.LEADING -> TextSplitChapter(
                    startUtf16 = entry.startUtf16,
                    title = "",
                    kind = TextSplitChapterKind.LEADING,
                )
                else -> TextSplitChapter(
                    startUtf16 = entry.startUtf16,
                    title = "",
                    kind = TextSplitChapterKind.PART,
                    partNumber = partNumbers[index].takeIf { it > 0 } ?: (chapters.size + 1),
                    volumeTitle = entry.volumeTitle,
                )
            }
        }
        // The first chapter always starts at 0, whitespace before the first heading included.
        chapters[0] = chapters[0].copy(startUtf16 = 0)
        return TextSplitPlan(
            detectorVersion = detectorVersion,
            chapters = chapters,
            userAdjusted = isAdjusted,
            source = planSource,
            plannerVersion = if (planSource == TextSplitPlanSource.DETECTOR) 0 else RICH_OUTLINE_PLANNER_VERSION,
            titleHint = titleHint,
        )
    }

    /** The source the rows of the current mode come from: what the preview names the cut after. */
    public val source: LocalTextSplitSource = when (val mode = edits.mode) {
        TextSplitMode.Detected -> editor.question.source
        is TextSplitMode.FromSource -> mode.source
        else -> LocalTextSplitSource.DETECTOR
    }

    /** The estimated characters of metadata the store would keep for [plan]. */
    public fun storageEstimateChars(): Long = plan().estimatedOutlineJsonChars()

    /** Whether the content store cannot hold this split: the user should merge chapters or cut by size. */
    public fun exceedsStorage(): Boolean = storageEstimateChars() > MAX_CONTENT_METADATA_JSON_CHARS

    /** The limit [storageEstimateChars] is held to, in characters. */
    public val storageLimitChars: Int get() = MAX_CONTENT_METADATA_JSON_CHARS
}

private fun LocalTextSplitSource.toPlanSource(): TextSplitPlanSource = when (this) {
    LocalTextSplitSource.DETECTOR -> TextSplitPlanSource.DETECTOR
    LocalTextSplitSource.NAVIGATION -> TextSplitPlanSource.NAVIGATION
    LocalTextSplitSource.HEADINGS -> TextSplitPlanSource.HEADINGS
}

private fun List<Int>.medianOrZero(): Int = when {
    isEmpty() -> 0
    size % 2 == 1 -> this[size / 2]
    else -> ((this[size / 2 - 1].toLong() + this[size / 2]) / 2).toInt()
}
