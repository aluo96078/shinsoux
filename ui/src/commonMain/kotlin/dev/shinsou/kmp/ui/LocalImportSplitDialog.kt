package dev.shinsou.kmp.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.shinsou.kmp.concurrent.runCatchingCancellable
import dev.shinsou.kmp.contract.LocalEpubApproximation
import dev.shinsou.kmp.contract.LocalEpubApproximationKind
import dev.shinsou.kmp.contract.LocalEpubLayoutReason
import dev.shinsou.kmp.contract.LocalEpubReadingClass
import dev.shinsou.kmp.contract.LocalTextSplitChoice
import dev.shinsou.kmp.contract.LocalTextSplitKind
import dev.shinsou.kmp.contract.LocalTextSplitQuestion
import dev.shinsou.kmp.contract.LocalTextSplitSource
import dev.shinsou.kmp.contract.LocalTextSplitSuspicion
import dev.shinsou.kmp.local.TextSplitEdits
import dev.shinsou.kmp.local.TextSplitEditor
import dev.shinsou.kmp.local.TextSplitMode
import dev.shinsou.kmp.local.TextSplitRow
import dev.shinsou.kmp.local.TextSplitView
import dev.shinsou.kmp.local.toLocalTextSplitChoice
import dev.shinsou.kmp.ui.i18n.LocalShinsouStrings
import dev.shinsou.kmp.ui.i18n.ShinsouStrings
import dev.shinsou.kmp.ui.i18n.StringKey
import dev.shinsou.kmp.ui.i18n.text

/**
 * Shows how a TXT would be split into chapters and lets the user adjust it before anything is
 * imported; its answer ends the import's question ([LocalImportActivity.chooseTextSplit]).
 */
@Composable
internal fun LocalImportSplitDialog(shown: Boolean) {
    val pending = LocalImportActivity.splitQuestion?.takeIf { shown } ?: return
    // Leaving the dialog any other way than Import cancels the whole import.
    SplitPreviewDialog(onDismiss = { pending.answer(null) }) {
        TextSplitPreview(
            question = pending.question,
            onConfirm = pending::answer,
            onCancel = { pending.answer(null) },
        )
    }
}

/**
 * The split preview of a title already in the library ("re-split", docs/architecture/0009 section 3.6),
 * started from the chapters it has. Cancelling or leaving the dialog changes nothing.
 */
@Composable
internal fun ResplitDialog(
    question: LocalTextSplitQuestion,
    onConfirm: (LocalTextSplitChoice) -> Unit,
    onDismiss: () -> Unit,
    /** What the text under the title says; the re-split's by default. */
    intro: String? = null,
    /** The confirm button's label; the re-split's by default. */
    confirmLabel: String? = null,
) {
    val strings = LocalShinsouStrings.current
    SplitPreviewDialog(onDismiss = onDismiss) {
        TextSplitPreview(
            question = question,
            onConfirm = onConfirm,
            onCancel = onDismiss,
            intro = intro ?: strings.text(StringKey.RESPLIT_INTRO, question.documentName),
            confirmLabel = confirmLabel ?: strings.text(StringKey.RESPLIT_CONFIRM),
        )
    }
}

/** The window around a split preview: the full screen on a phone, a sheet on a wide one. */
@Composable
private fun SplitPreviewDialog(onDismiss: () -> Unit, content: @Composable () -> Unit) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            val wide = maxWidth > SPLIT_DIALOG_WIDE_WIDTH
            Surface(
                modifier = if (wide) {
                    Modifier.widthIn(max = SPLIT_DIALOG_MAX_WIDTH).fillMaxHeight(SPLIT_DIALOG_WIDE_HEIGHT_FRACTION)
                } else {
                    Modifier.fillMaxSize()
                },
                shape = if (wide) RoundedCornerShape(20.dp) else RoundedCornerShape(0.dp),
                tonalElevation = 6.dp,
            ) {
                content()
            }
        }
    }
}

/**
 * What an import (or a conversion) asks about a book, in the shape the question has (docs/architecture/0010 section 3.9): the
 * chapter preview of a TXT, an EPUB of plain text or an EPUB of rich text ([ChapterSplitPreview], which for an EPUB also
 * offers keeping its layout); the reason a book has to keep its EPUB layout, which is all it can be imported as
 * ([LayoutRequiredNotice]); or the upgrade of the plain text of this very file the library holds ([UpgradeNotice]).
 */
@Composable
internal fun TextSplitPreview(
    question: LocalTextSplitQuestion,
    onConfirm: (LocalTextSplitChoice) -> Unit,
    onCancel: () -> Unit,
    /** What the text under the title says; the import's by default. */
    intro: String? = null,
    /** The confirm button's label; "Import" by default. */
    confirmLabel: String? = null,
    /** Where the plan's size is estimated: never the UI thread. */
    estimateDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    when {
        question.offersUpgrade -> UpgradeNotice(question, onConfirm, onCancel)
        question.readingClass == LocalEpubReadingClass.LAYOUT_REQUIRED -> LayoutRequiredNotice(question, onConfirm, onCancel)
        else -> ChapterSplitPreview(question, onConfirm, onCancel, intro, confirmLabel, estimateDispatcher)
    }
}

/**
 * The split preview: a summary, the mode, the chapter list and the buttons. Edits are state of
 * this composable alone ([TextSplitEdits] holds indices and titles, no text); the plan is made by
 * [TextSplitView] when the user confirms.
 */
@Composable
private fun ChapterSplitPreview(
    question: LocalTextSplitQuestion,
    onConfirm: (LocalTextSplitChoice) -> Unit,
    onCancel: () -> Unit,
    intro: String?,
    confirmLabel: String?,
    estimateDispatcher: CoroutineDispatcher,
) {
    val strings = LocalShinsouStrings.current
    val editor = remember(question) { TextSplitEditor(question) }
    var edits by remember(question) { mutableStateOf(TextSplitEdits()) }
    var onlySuspicious by remember(question) { mutableStateOf(false) }
    var renaming by remember(question) { mutableStateOf<Int?>(null) }
    // An EPUB of plain text may stay an EPUB: the answer then is the layout, and the plan below is not used.
    var keepEpubLayout by remember(question) { mutableStateOf(false) }
    val view = remember(editor, edits) { editor.view(edits) }
    val estimates = rememberSizeEstimates(editor, view, estimateDispatcher)
    val tooLarge = estimates.check == SizeCheck.TOO_LARGE
    val estimateFailed = estimates.check == SizeCheck.FAILED
    val defaultFits = estimates.defaultFits
    // The filter only makes sense while something is suspicious in this mode.
    val filtering = onlySuspicious && view.suspiciousRows.isNotEmpty()
    val shownCount = if (filtering) view.suspiciousRows.size else view.rowCount
    Column(Modifier.fillMaxSize().testTag("split-preview")) {
        Column(Modifier.padding(start = 20.dp, end = 20.dp, top = 18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(strings.text(StringKey.SPLIT_PREVIEW_TITLE), style = MaterialTheme.typography.titleLarge)
            Text(
                intro ?: strings.text(StringKey.SPLIT_PREVIEW_INTRO, question.documentName),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (question.offersEpubLayout) {
                EpubReadingChoice(question, keepEpubLayout, strings) { keepEpubLayout = it }
            } else {
                // Reading an EPUB the library holds as text: there is no EPUB to keep, but what is approximate is told all the same.
                RichReadingNotes(question, strings)
            }
            if (!keepEpubLayout) {
                SplitPlanControls(
                    question = question,
                    editor = editor,
                    edits = edits,
                    view = view,
                    tooLarge = tooLarge,
                    estimateFailed = estimateFailed,
                    onlySuspicious = onlySuspicious,
                    onOnlySuspicious = { onlySuspicious = it },
                    onEdits = { changed ->
                        edits = changed
                        renaming = null
                    },
                )
            }
        }
        HorizontalDivider(Modifier.padding(top = 8.dp))
        if (keepEpubLayout) {
            Spacer(Modifier.weight(1f))
        } else {
            SplitChapterList(view, filtering, shownCount, renaming, strings, Modifier.weight(1f)) { action ->
                when (action) {
                    is SplitListAction.Toggle -> edits = view.withChecked(action.index, action.checked)
                    is SplitListAction.StartRename -> renaming = action.index
                    is SplitListAction.Rename -> {
                        edits = view.withTitle(action.index, action.title)
                        renaming = null
                    }
                    SplitListAction.CancelRename -> renaming = null
                }
            }
        }
        HorizontalDivider()
        ApplyToRestRow(question.offersApplyToRest, enabled = defaultFits == true) {
            runCatching { editor.view(TextSplitEdits()).plan().toLocalTextSplitChoice().copy(applyToRest = true) }.getOrNull()?.let(onConfirm)
        }
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            TextButton(onClick = { edits = TextSplitEdits(); renaming = null }, modifier = Modifier.testTag("split-reset")) {
                Text(strings.text(StringKey.RESET))
            }
            Spacer(Modifier.weight(1f))
            TextButton(onClick = onCancel, modifier = Modifier.testTag("split-cancel")) {
                Text(strings.text(StringKey.CANCEL))
            }
            Button(
                onClick = { confirmed(view, keepEpubLayout, onConfirm) },
                // Only a plan that has been estimated and fits is confirmed; keeping the EPUB's layout uses no plan.
                enabled = keepEpubLayout || estimates.check == SizeCheck.FITS,
                modifier = Modifier.testTag("split-import"),
            ) {
                Text(confirmLabel ?: strings.text(StringKey.IMPORT))
            }
        }
    }
}

/** The batch's extra answer: this book by its default plan (what Reset shows), and the books after it by theirs, unasked. On a row of its own: the label is long. */
@Composable
private fun ApplyToRestRow(offered: Boolean, enabled: Boolean = true, onApply: () -> Unit) {
    if (!offered) return
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.End) {
        TextButton(onClick = onApply, enabled = enabled, modifier = Modifier.testTag("split-apply-to-rest")) {
            Text(LocalShinsouStrings.current.text(StringKey.SPLIT_APPLY_TO_REST))
        }
    }
}

/** The summary, the mode, the filter and the size warning of the split preview. */
@Composable
private fun SplitPlanControls(
    question: LocalTextSplitQuestion,
    editor: TextSplitEditor,
    edits: TextSplitEdits,
    view: TextSplitView,
    tooLarge: Boolean,
    estimateFailed: Boolean,
    onlySuspicious: Boolean,
    onOnlySuspicious: (Boolean) -> Unit,
    onEdits: (TextSplitEdits) -> Unit,
) {
    val strings = LocalShinsouStrings.current
    SplitSummary(view, strings)
    SplitModes(editor, edits, strings, onEdits)
    if (view.suspiciousRows.isNotEmpty()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Switch(
                checked = onlySuspicious,
                onCheckedChange = onOnlySuspicious,
                modifier = Modifier.testTag("split-only-suspicious"),
            )
            Spacer(Modifier.width(10.dp))
            Text(strings.text(StringKey.SPLIT_ONLY_SUSPICIOUS), style = MaterialTheme.typography.bodyMedium)
        }
    }
    if (estimateFailed) {
        Text(
            strings.text(StringKey.SPLIT_ESTIMATE_FAILED),
            color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.testTag("split-estimate-failed"),
        )
    } else if (tooLarge || question.previousPlanTooLarge && !view.isAdjusted) {
        Text(
            if (tooLarge) {
                strings.text(StringKey.SPLIT_TOO_LARGE, view.storageEstimateChars(), view.storageLimitChars)
            } else {
                strings.text(StringKey.SPLIT_PREVIOUS_TOO_LARGE)
            },
            color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.testTag("split-too-large"),
        )
    }
}

/** What the preview knows of the sizes of its plans: whether the one shown fits the store ([check]), and whether the default one does ([defaultFits]; null while not known). */
private class SizeEstimates(val check: SizeCheck, val defaultFits: Boolean?)

/**
 * Estimates the plan shown ([view]) and the default plan of [editor] off the UI thread, and not on every keystroke of a burst of edits. A plan
 * that turns out too large between two checks is refused by the import itself, which asks again. The estimates belong to this question's editor: the
 * question that takes the place of another (the next book of a batch) starts with none (nothing is known, and the buttons that need an estimate stay off), and an estimate
 * that fails (anything but a cancellation) is [SizeCheck.FAILED], not an exception in the composition. "The rest automatically" imports the book by its
 * default plan, which the user's edits do not touch: it is offered only while that plan clearly fits the library; a plan that turns out too large at the store
 * anyway is asked again, and decides nothing for the rest (LocalTextImportQuestions).
 */
@Composable
private fun rememberSizeEstimates(editor: TextSplitEditor, view: TextSplitView, estimateDispatcher: CoroutineDispatcher): SizeEstimates {
    var checkedOnce by remember(editor) { mutableStateOf(false) }
    // An estimate is of the plan it was made for: the one that is shown has none until its own is in (while the edits rest, say), and nothing is
    // confirmed on the estimate of the plan before it.
    val estimated = remember(editor) { mutableStateOf<Pair<TextSplitView, SizeCheck>?>(null) }
    LaunchedEffect(view) {
        // The first estimate of a preview is not held back; the ones after an edit wait for the next edit.
        if (checkedOnce) delay(STORAGE_CHECK_DEBOUNCE_MS)
        val check = estimatedOff(estimateDispatcher) { view.exceedsStorage() }
            ?.let { tooLarge -> if (tooLarge) SizeCheck.TOO_LARGE else SizeCheck.FITS } ?: SizeCheck.FAILED
        estimated.value = view to check
        checkedOnce = true
    }
    val defaultFits = remember(editor) { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(editor) {
        defaultFits.value = estimatedOff(estimateDispatcher) { !editor.view(TextSplitEdits()).exceedsStorage() } ?: false
    }
    return SizeEstimates(estimated.value?.takeIf { (estimatedView, _) -> estimatedView === view }?.second ?: SizeCheck.PENDING, defaultFits.value)
}

/** Confirms the plan of [view] (or the EPUB's layout); a plan that can not be made is not confirmed (the estimate says so as well). */
private fun confirmed(view: TextSplitView, keepEpubLayout: Boolean, onConfirm: (LocalTextSplitChoice) -> Unit) {
    val plan = runCatching { view.plan().toLocalTextSplitChoice() }.getOrNull()
    val choice = if (keepEpubLayout) (plan ?: LocalTextSplitChoice(planJson = "")).copy(keepEpubLayout = true) else plan
    if (choice != null) onConfirm(choice)
}

/** What is known of whether the plan shown fits the store: nothing yet, that it does, that it does not, or that the estimate failed. */
private enum class SizeCheck { PENDING, FITS, TOO_LARGE, FAILED }

/** [block] run on [dispatcher]; null when it threw anything but a cancellation (the estimate of a plan the preview can not make). */
private suspend fun <T : Any> estimatedOff(dispatcher: CoroutineDispatcher, block: () -> T): T? =
    runCatchingCancellable { withContext(dispatcher) { block() } }.getOrNull()

/** What the user did in the chapter list of the split preview. */
private sealed interface SplitListAction {
    class Toggle(val index: Int, val checked: Boolean) : SplitListAction
    class StartRename(val index: Int) : SplitListAction
    class Rename(val index: Int, val title: String) : SplitListAction
    data object CancelRename : SplitListAction
}

/** The chapter rows of the split preview. */
@Composable
private fun SplitChapterList(
    view: TextSplitView,
    filtering: Boolean,
    shownCount: Int,
    renaming: Int?,
    strings: ShinsouStrings,
    modifier: Modifier,
    onAction: (SplitListAction) -> Unit,
) {
    val listState = rememberLazyListState()
    LazyColumn(
        modifier.fillMaxWidth().testTag("split-list"),
        state = listState,
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
    ) {
        items(count = shownCount, key = { position -> rowIndexAt(view, filtering, position) }) { position ->
            val index = rowIndexAt(view, filtering, position)
            SplitRowItem(
                row = view.row(index),
                strings = strings,
                renaming = renaming == index,
                onToggle = { checked -> onAction(SplitListAction.Toggle(index, checked)) },
                onStartRename = { onAction(SplitListAction.StartRename(index)) },
                onRename = { title -> onAction(SplitListAction.Rename(index, title)) },
                onCancelRename = { onAction(SplitListAction.CancelRename) },
            )
            HorizontalDivider()
        }
    }
}

/**
 * How an EPUB is read (docs/architecture/0010 section 3.9): as text, cut into chapters (the default, which the preview below
 * shows) and, for a book with pictures, tables and the like, with what is shown only approximately and, for a vertical
 * book, that it is shown vertically; or as the EPUB it is.
 */
@Composable
private fun EpubReadingChoice(question: LocalTextSplitQuestion, keepLayout: Boolean, strings: ShinsouStrings, onChange: (Boolean) -> Unit) {
    val rich = question.readingClass == LocalEpubReadingClass.RICH
    Column(verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.testTag("split-reading-choice")) {
        Text(
            strings.text(if (rich) StringKey.EPUB_RICH_CHOICE_INTRO else StringKey.EPUB_TEXT_CHOICE_INTRO, question.documentName),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = !keepLayout,
                onClick = { onChange(false) },
                label = { Text(strings.text(StringKey.EPUB_READ_AS_TEXT)) },
                modifier = Modifier.testTag("split-reading-text"),
            )
            FilterChip(
                selected = keepLayout,
                onClick = { onChange(true) },
                label = { Text(strings.text(StringKey.EPUB_KEEP_LAYOUT)) },
                modifier = Modifier.testTag("split-reading-epub"),
            )
        }
        if (!keepLayout) RichReadingNotes(question, strings)
    }
}

/** What reading a book as rich text does to it: that it is shown vertically, and what is shown only approximately. */
@Composable
private fun RichReadingNotes(question: LocalTextSplitQuestion, strings: ShinsouStrings) {
    if (question.verticalWriting) {
        Text(
            strings.text(StringKey.EPUB_VERTICAL_NOTE),
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.testTag("split-vertical-note"),
        )
    }
    if (question.approximations.isNotEmpty()) ApproximationList(question.approximations, strings)
}

/** What a rich text shows only approximately, one line for each kind. */
@Composable
private fun ApproximationList(approximations: List<LocalEpubApproximation>, strings: ShinsouStrings) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp), modifier = Modifier.testTag("split-approximations")) {
        Text(strings.text(StringKey.EPUB_APPROX_HEADER), style = MaterialTheme.typography.labelLarge)
        approximations.forEach { approximation ->
            Text(
                "• " + strings.text(approximation.kind.label(), approximation.count),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.testTag("split-approx-${approximation.kind.name.lowercase()}"),
            )
        }
    }
}

private fun LocalEpubApproximationKind.label(): StringKey = when (this) {
    LocalEpubApproximationKind.TABLE_GRID -> StringKey.EPUB_APPROX_TABLE_GRID
    LocalEpubApproximationKind.TABLE_CARDS -> StringKey.EPUB_APPROX_TABLE_CARDS
    LocalEpubApproximationKind.VECTOR_GRAPHIC -> StringKey.EPUB_APPROX_VECTOR_GRAPHIC
    LocalEpubApproximationKind.MEDIA_PLACEHOLDER -> StringKey.EPUB_APPROX_MEDIA_PLACEHOLDER
    LocalEpubApproximationKind.MATH_AS_TEXT -> StringKey.EPUB_APPROX_MATH_AS_TEXT
    LocalEpubApproximationKind.INLINE_PICTURE_DROPPED -> StringKey.EPUB_APPROX_INLINE_PICTURE_DROPPED
    LocalEpubApproximationKind.VERTICAL_LEFT_TO_RIGHT -> StringKey.EPUB_APPROX_VERTICAL_LTR
    LocalEpubApproximationKind.HORIZONTAL_BLOCK_IN_VERTICAL -> StringKey.EPUB_APPROX_HORIZONTAL_IN_VERTICAL
    LocalEpubApproximationKind.VERTICAL_BLOCK_IN_HORIZONTAL -> StringKey.EPUB_APPROX_VERTICAL_IN_HORIZONTAL
    LocalEpubApproximationKind.BIDIRECTIONAL_TEXT -> StringKey.EPUB_APPROX_BIDIRECTIONAL
}

internal fun LocalEpubLayoutReason.label(): StringKey = when (this) {
    LocalEpubLayoutReason.FIXED_LAYOUT -> StringKey.EPUB_LAYOUT_REASON_FIXED_LAYOUT
    LocalEpubLayoutReason.IMAGE_DOMINANT -> StringKey.EPUB_LAYOUT_REASON_IMAGE_DOMINANT
    LocalEpubLayoutReason.MEDIA_DOMINANT -> StringKey.EPUB_LAYOUT_REASON_MEDIA_DOMINANT
    LocalEpubLayoutReason.SCRIPTED -> StringKey.EPUB_LAYOUT_REASON_SCRIPTED
    LocalEpubLayoutReason.UNREADABLE_DOCUMENT -> StringKey.EPUB_LAYOUT_REASON_UNREADABLE_DOCUMENT
    LocalEpubLayoutReason.EMPTY -> StringKey.EPUB_LAYOUT_REASON_EMPTY
    LocalEpubLayoutReason.TOO_LARGE -> StringKey.EPUB_LAYOUT_REASON_TOO_LARGE
    LocalEpubLayoutReason.EXTRACTION_FAILED -> StringKey.EPUB_LAYOUT_REASON_EXTRACTION_FAILED
    LocalEpubLayoutReason.LARGE_BOOK -> StringKey.EPUB_LAYOUT_REASON_LARGE_BOOK
}

/**
 * A book that has to be read in its own EPUB layout (docs/architecture/0010 section 3.9): no text version is offered, only
 * the reason and the EPUB; leaving the dialog cancels the import.
 */
@Composable
private fun LayoutRequiredNotice(question: LocalTextSplitQuestion, onConfirm: (LocalTextSplitChoice) -> Unit, onCancel: () -> Unit) {
    val strings = LocalShinsouStrings.current
    Column(Modifier.fillMaxSize().testTag("layout-required-notice")) {
        Column(
            Modifier.weight(1f).padding(start = 20.dp, end = 20.dp, top = 18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(strings.text(StringKey.EPUB_LAYOUT_REQUIRED_TITLE), style = MaterialTheme.typography.titleLarge)
            Text(strings.text(StringKey.EPUB_LAYOUT_REQUIRED_INTRO, question.documentName), style = MaterialTheme.typography.bodyMedium)
            question.layoutReason?.let { reason ->
                Text(
                    strings.text(reason.label()),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("layout-reason-${reason.name.lowercase()}"),
                )
            }
        }
        // In a batch the user may answer for the rest at once: this book keeps its layout, and the books after it by their default way.
        NoticeButtons(
            strings.text(StringKey.EPUB_IMPORT_AS_EPUB),
            "layout-required-import",
            onCancel,
            above = {
                ApplyToRestRow(question.offersApplyToRest) { onConfirm(LocalTextSplitChoice(planJson = "", keepEpubLayout = true, applyToRest = true)) }
            },
        ) {
            onConfirm(LocalTextSplitChoice(planJson = "", keepEpubLayout = true))
        }
    }
}

/**
 * The library holds the plain text an earlier version made of this very file (docs/architecture/0010 section 3.10): the user
 * upgrades it to rich text, or cancels; nothing is upgraded without this answer.
 */
@Composable
private fun UpgradeNotice(question: LocalTextSplitQuestion, onConfirm: (LocalTextSplitChoice) -> Unit, onCancel: () -> Unit) {
    val strings = LocalShinsouStrings.current
    Column(Modifier.fillMaxSize().testTag("upgrade-notice")) {
        Column(
            Modifier.weight(1f).padding(start = 20.dp, end = 20.dp, top = 18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(strings.text(StringKey.EPUB_UPGRADE_TITLE), style = MaterialTheme.typography.titleLarge)
            Text(strings.text(StringKey.EPUB_UPGRADE_INTRO, question.documentName), style = MaterialTheme.typography.bodyMedium)
        }
        NoticeButtons(strings.text(StringKey.EPUB_UPGRADE_CONFIRM), "upgrade-confirm", onCancel) {
            onConfirm(LocalTextSplitChoice(planJson = "", upgradeToRichText = true))
        }
    }
}

@Composable
private fun NoticeButtons(
    confirmLabel: String,
    confirmTag: String,
    onCancel: () -> Unit,
    above: @Composable () -> Unit = {},
    onConfirm: () -> Unit,
) {
    val strings = LocalShinsouStrings.current
    HorizontalDivider()
    above()
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Spacer(Modifier.weight(1f))
        TextButton(onClick = onCancel, modifier = Modifier.testTag("split-cancel")) { Text(strings.text(StringKey.CANCEL)) }
        Button(onClick = onConfirm, modifier = Modifier.testTag(confirmTag)) { Text(confirmLabel) }
    }
}

/** The row of the list shown at [position]: the position itself, or the one of the suspicious rows there. */
private fun rowIndexAt(view: TextSplitView, filtering: Boolean, position: Int): Int =
    if (filtering) view.suspiciousRows[position] else position

@Composable
private fun SplitSummary(view: TextSplitView, strings: ShinsouStrings) {
    val summary = view.summary
    Column(Modifier.testTag("split-summary"), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            strings.text(StringKey.SPLIT_SUMMARY_CHAPTERS, summary.chapterCount),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
        )
        Text(
            strings.text(StringKey.SPLIT_SUMMARY_LENGTHS, summary.shortestChars, summary.medianChars, summary.longestChars),
            style = MaterialTheme.typography.bodySmall,
        )
        Text(
            strings.text(StringKey.SPLIT_SUMMARY_SUSPICIOUS, summary.suspiciousCount),
            style = MaterialTheme.typography.bodySmall,
            color = if (summary.suspiciousCount > 0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** The three ways to cut the text, and for the cut by length, how long a section is. */
@Composable
private fun SplitModes(
    editor: TextSplitEditor,
    edits: TextSplitEdits,
    strings: ShinsouStrings,
    onChange: (TextSplitEdits) -> Unit,
) {
    val sizes = editor.modes.filterIsInstance<TextSplitMode.BySize>()
    val sources = editor.modes.filterIsInstance<TextSplitMode.FromSource>()
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            // The chapters the import would use, named after where they come from (the detector for a TXT).
            FilterChip(
                selected = edits.mode == TextSplitMode.Detected,
                onClick = { onChange(edits.withMode(TextSplitMode.Detected)) },
                label = { Text(strings.text(splitSourceLabel(editor.question.source))) },
                modifier = Modifier.testTag("split-mode-detected"),
            )
            // The other sources that can cut the same book, to switch to.
            sources.forEach { alternative ->
                FilterChip(
                    selected = edits.mode == alternative,
                    onClick = { onChange(edits.withMode(alternative)) },
                    label = { Text(strings.text(splitSourceLabel(alternative.source))) },
                    modifier = Modifier.testTag("split-mode-source-${alternative.source.name.lowercase()}"),
                )
            }
            if (sizes.isNotEmpty()) {
                FilterChip(
                    selected = edits.mode is TextSplitMode.BySize,
                    onClick = { if (edits.mode !is TextSplitMode.BySize) onChange(edits.withMode(sizes.first())) },
                    label = { Text(strings.text(StringKey.SPLIT_MODE_BY_LENGTH)) },
                    modifier = Modifier.testTag("split-mode-size"),
                )
            }
            FilterChip(
                selected = edits.mode == TextSplitMode.WholeBook,
                onClick = { onChange(edits.withMode(TextSplitMode.WholeBook)) },
                // A text too large to hold is never one chapter (docs/architecture/0011 stage S8): the choice is cut by size alone.
                label = { Text(strings.text(if (editor.question.largeText) StringKey.SPLIT_MODE_BY_SIZE_ONLY else StringKey.SPLIT_MODE_WHOLE)) },
                modifier = Modifier.testTag("split-mode-whole"),
            )
        }
        if (editor.question.largeText) {
            Text(
                strings.text(StringKey.SPLIT_LARGE_NOTE),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("split-large-note"),
            )
        }
        if (edits.mode is TextSplitMode.BySize) {
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                sizes.forEach { size ->
                    FilterChip(
                        selected = edits.mode == size,
                        onClick = { onChange(edits.withMode(size)) },
                        label = { Text(sectionLabel(size.sectionChars, strings)) },
                        modifier = Modifier.testTag("split-size-${size.sectionChars}"),
                    )
                }
            }
        }
    }
}

private fun splitSourceLabel(source: LocalTextSplitSource): StringKey = when (source) {
    LocalTextSplitSource.DETECTOR -> StringKey.SPLIT_MODE_DETECTED
    LocalTextSplitSource.NAVIGATION -> StringKey.SPLIT_SOURCE_NAVIGATION
    LocalTextSplitSource.HEADINGS -> StringKey.SPLIT_SOURCE_HEADINGS
}

private fun sectionLabel(sectionChars: Int, strings: ShinsouStrings): String = strings.text(
    when (sectionChars) {
        SECTION_10K -> StringKey.SPLIT_SIZE_10K
        SECTION_20K -> StringKey.SPLIT_SIZE_20K
        else -> StringKey.SPLIT_SIZE_50K
    },
)

@Composable
private fun SplitRowItem(
    row: TextSplitRow,
    strings: ShinsouStrings,
    renaming: Boolean,
    onToggle: (Boolean) -> Unit,
    onStartRename: () -> Unit,
    onRename: (String) -> Unit,
    onCancelRename: () -> Unit,
) {
    val dimmed = if (row.checked) 1f else MERGED_ROW_ALPHA
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp).testTag("split-row-${row.index}"),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        if (renaming) {
            RenameField(row.title, strings, onRename, onCancelRename)
        } else {
            Text(
                row.displayTitle(strings),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = dimmed),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth().clickable(onClick = onStartRename).testTag("split-title-${row.index}"),
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(
                checked = row.checked,
                onCheckedChange = onToggle,
                enabled = row.canUncheck,
                modifier = Modifier.testTag("split-check-${row.index}"),
            )
            Text(strings.text(StringKey.SPLIT_MARK_CHAPTER_START), style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.weight(1f))
            Text(
                strings.text(StringKey.SPLIT_CHARS_X, row.lengthChars),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (row.suspicions.isNotEmpty()) {
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                LocalTextSplitSuspicion.entries.filter { it in row.suspicions }.forEach { suspicion ->
                    SuspicionTag(strings.text(suspicion.label()))
                }
            }
        }
        val before = row.contextBefore
        val after = row.contextAfter
        if (before.isNotEmpty() || after.isNotEmpty()) {
            Text(
                listOf(before.takeIf(String::isNotEmpty)?.let { "…$it" }, after.takeIf(String::isNotEmpty)?.let { "↳ $it" })
                    .filterNotNull().joinToString("\n"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = dimmed),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun RenameField(title: String, strings: ShinsouStrings, onRename: (String) -> Unit, onCancel: () -> Unit) {
    var text by remember { mutableStateOf(title) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    Row(verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(
            value = text,
            onValueChange = { text = it },
            label = { Text(strings.text(StringKey.SPLIT_CHAPTER_TITLE)) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { onRename(text) }),
            modifier = Modifier.weight(1f).focusRequester(focus).testTag("split-rename-field"),
        )
        IconButton(onClick = { onRename(text) }, modifier = Modifier.testTag("split-rename-done")) {
            Icon(Icons.Default.Check, contentDescription = strings.text(StringKey.DONE))
        }
        TextButton(onClick = onCancel) { Text(strings.text(StringKey.CANCEL)) }
    }
}

@Composable
private fun SuspicionTag(label: String) {
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
    ) {
        Box(Modifier.padding(horizontal = 8.dp, vertical = 2.dp)) {
            Text(label, style = MaterialTheme.typography.labelSmall)
        }
    }
}

private fun LocalTextSplitSuspicion.label(): StringKey = when (this) {
    LocalTextSplitSuspicion.OUT_OF_ORDER -> StringKey.SPLIT_FLAG_OUT_OF_ORDER
    LocalTextSplitSuspicion.DUPLICATE -> StringKey.SPLIT_FLAG_DUPLICATE
    LocalTextSplitSuspicion.TOO_SHORT -> StringKey.SPLIT_FLAG_TOO_SHORT
    LocalTextSplitSuspicion.TOO_LONG -> StringKey.SPLIT_FLAG_TOO_LONG
    LocalTextSplitSuspicion.LOW_CONFIDENCE -> StringKey.SPLIT_FLAG_LOW_CONFIDENCE
}

/** The row's name: its heading with its volume (`volume · chapter`), else the library's name for leading text or a part. */
private fun TextSplitRow.displayTitle(strings: ShinsouStrings): String = when (kind) {
    LocalTextSplitKind.HEADING -> volumeTitle?.takeIf(String::isNotBlank)?.let { "$it · $title" } ?: title
    LocalTextSplitKind.LEADING -> strings.text(StringKey.TOC_BEGINNING)
    LocalTextSplitKind.PART -> strings.text(StringKey.TOC_PART_X, partNumber ?: (index + 1))
}

private val SPLIT_DIALOG_WIDE_WIDTH = 720.dp
private val SPLIT_DIALOG_MAX_WIDTH = 760.dp
private const val SPLIT_DIALOG_WIDE_HEIGHT_FRACTION = 0.92f
private const val MERGED_ROW_ALPHA = 0.5f
private const val SECTION_10K = 10_000
private const val SECTION_20K = 20_000

/** How long the edits of the split preview rest before the size of the plan is estimated again. */
private const val STORAGE_CHECK_DEBOUNCE_MS: Long = 150L
