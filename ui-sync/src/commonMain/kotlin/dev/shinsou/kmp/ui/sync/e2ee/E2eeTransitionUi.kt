package dev.shinsou.kmp.ui.sync.e2ee

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.shinsou.kmp.sync.v3.e2ee.E2eeAbortReason
import dev.shinsou.kmp.sync.v3.e2ee.E2eeManager
import dev.shinsou.kmp.sync.v3.e2ee.E2eePauseReason
import dev.shinsou.kmp.sync.v3.e2ee.E2eeRejectedItem
import dev.shinsou.kmp.sync.v3.e2ee.E2eeRejectionReport
import dev.shinsou.kmp.sync.v3.e2ee.E2eeTransitionInfo
import dev.shinsou.kmp.sync.v3.e2ee.E2eeTransitionPhase
import dev.shinsou.kmp.sync.v3.e2ee.E2eeTransitionSummary
import dev.shinsou.kmp.ui.i18n.LocalShinsouStrings
import dev.shinsou.kmp.ui.i18n.ShinsouStrings
import dev.shinsou.kmp.ui.i18n.StringKey
import dev.shinsou.kmp.ui.i18n.text

// 切換加密設定的暫存提交轉換的畫面（ADR-0015 §11.5）：進度、需要使用者決定的內容、暫停與結果，
// 以及另一台裝置發起的轉換的提示。精靈、關閉加密的對話框與卡片上方的提示共用 [TransitionPanel]。

/** 最多列出幾筆將被省略的項目；其餘只算數量。 */
private const val LISTED_ITEMS = 8

/** 鍵的簡短顯示（盲化鍵是 65 個字元的雜湊）。 */
private const val KEY_PREVIEW = 10

/**
 * 這台裝置的轉換目前階段的畫面。動作（同意省略、放棄、繼續）都放進 [task]，所以它的進行中與錯誤顯示在呼叫端的對話框或卡片裡。
 * [onFinished] 在使用者按下結果的「知道了」之後呼叫（結果已經由 [E2eeManager.dismissTransitionResult] 清掉）；
 * 呼叫端自己有結束按鈕時（[showDismiss] 為 false）不畫這個按鈕。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TransitionPanel(manager: E2eeManager, prompter: ReauthPrompter, task: E2eeTask, showDismiss: Boolean = true, onFinished: () -> Unit = {}) {
    val strings = LocalShinsouStrings.current
    val phase by manager.transitionPhase.collectAsState()
    when (val current = phase) {
        E2eeTransitionPhase.Idle -> Unit
        E2eeTransitionPhase.Starting -> Spinner(strings.text(StringKey.E2EE_TRANSITION_STARTING))
        is E2eeTransitionPhase.Staging -> StagingProgress(current)
        E2eeTransitionPhase.Committing -> Spinner(strings.text(StringKey.E2EE_TRANSITION_COMMITTING))
        E2eeTransitionPhase.Aborting -> Spinner(strings.text(StringKey.E2EE_TRANSITION_CANCEL))
        is E2eeTransitionPhase.NeedsDecision -> DecisionPanel(
            report = current.report,
            busy = task.busy,
            onOmit = { task.launch { manager.resolveRejections(omit = true) } },
            onCancel = { task.launch { manager.resolveRejections(omit = false) } },
        )
        is E2eeTransitionPhase.Paused -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Callout(pausedText(strings, current.reason), danger = false)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                // A change started in an earlier sign-in cannot be continued from this one (ADR-0015 §11.14.6): only cancelled.
                if (current.reason != E2eePauseReason.DeviceChanged) {
                    Button(enabled = !task.busy, onClick = { task.launch { prompter.guarded { manager.resumeTransition() } } }) {
                        Text(strings.text(StringKey.E2EE_TRANSITION_RESUME))
                    }
                }
                OutlinedButton(enabled = !task.busy, onClick = { task.launch { manager.pendingTransition.value?.let { manager.abortTransition(it) } } }) {
                    Text(strings.text(StringKey.E2EE_TRANSITION_CANCEL))
                }
            }
        }
        is E2eeTransitionPhase.Aborted -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Callout(abortedText(strings, current.reason), danger = false)
            if (showDismiss) OutlinedButton(onClick = { manager.dismissTransitionResult(); onFinished() }) { Text(strings.text(StringKey.E2EE_TRANSITION_DISMISS)) }
        }
        is E2eeTransitionPhase.Finalized -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Callout(finishedText(strings, current.summary), danger = false)
            if (showDismiss) OutlinedButton(onClick = { manager.dismissTransitionResult(); onFinished() }) { Text(strings.text(StringKey.E2EE_TRANSITION_DISMISS)) }
        }
    }
}

@Composable
private fun Spinner(text: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
        Text(text, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun StagingProgress(staging: E2eeTransitionPhase.Staging) {
    val strings = LocalShinsouStrings.current
    val progress = staging.progress
    val fraction = progressFraction(progress)
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (progress == null) {
            Spinner(strings.text(StringKey.E2EE_TRANSITION_STARTING))
        } else {
            Text(strings.text(StringKey.E2EE_TRANSITION_STAGING_X_X, progress.done, progress.sourceRecords), style = MaterialTheme.typography.bodyMedium)
            if (fraction != null) {
                LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
            } else {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
        }
        Text(strings.text(StringKey.E2EE_TRANSITION_STAGING_NOTE), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/**
 * 有紀錄搬不過去（D1）：列出數量、原因與前幾筆，說明後果，要使用者勾選同意才能省略並繼續；也可以取消（什麼都不會改變）。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DecisionPanel(report: E2eeRejectionReport, busy: Boolean, onOmit: () -> Unit, onCancel: () -> Unit) {
    val strings = LocalShinsouStrings.current
    val counts = rejectionCounts(report)
    var agreed by remember(report) { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Callout(
            strings.text(StringKey.E2EE_TRANSITION_DECISION_BODY_X_X, counts.records, counts.fields),
            danger = true,
            title = strings.text(StringKey.E2EE_TRANSITION_DECISION_TITLE),
        )
        if (counts.undecryptable > 0) Reason(strings.text(StringKey.E2EE_TRANSITION_REASON_UNDECRYPTABLE_X, counts.undecryptable))
        if (counts.tooLarge > 0) Reason(strings.text(StringKey.E2EE_TRANSITION_REASON_TOO_LARGE_X, counts.tooLarge))
        if (counts.other > 0) Reason(strings.text(StringKey.E2EE_TRANSITION_REASON_OTHER_X, counts.other))
        report.items.take(LISTED_ITEMS).forEach { Reason(itemLabel(it)) }
        if (report.items.size > LISTED_ITEMS) Reason("… +${report.items.size - LISTED_ITEMS}")
        Text(strings.text(StringKey.E2EE_TRANSITION_DECISION_CONSEQUENCE), style = MaterialTheme.typography.bodySmall)
        LabeledCheckbox(agreed, { agreed = it }, strings.text(StringKey.E2EE_TRANSITION_DECISION_AGREE), enabled = !busy)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Button(enabled = agreed && !busy, onClick = onOmit) { Text(strings.text(StringKey.E2EE_TRANSITION_OMIT_AND_CONTINUE)) }
            OutlinedButton(enabled = !busy, onClick = onCancel) { Text(strings.text(StringKey.E2EE_TRANSITION_CANCEL)) }
        }
    }
}

@Composable
private fun Reason(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

/** 清單上的一項：種類、鍵的開頭，只省略部分欄位時列出欄位名稱。 */
internal fun itemLabel(item: E2eeRejectedItem): String {
    val key = (item.localKey ?: item.key).take(KEY_PREVIEW)
    val fields = if (item.fields.isEmpty()) "" else " (" + item.fields.joinToString(", ") + ")"
    return "· ${item.kind} $key…$fields"
}

/**
 * 另一台裝置發起的轉換（D8）：說明同步照常進行，並讓使用者中止它（不需要重新驗證）。
 */
@Composable
internal fun ForeignTransitionNotice(info: E2eeTransitionInfo, task: E2eeTask, onAbort: () -> Unit) {
    val strings = LocalShinsouStrings.current
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Callout(strings.text(StringKey.E2EE_TRANSITION_OTHER_DEVICE_X, info.deviceName.ifBlank { "?" }))
        OutlinedButton(enabled = !task.busy, onClick = onAbort) { Text(strings.text(StringKey.E2EE_TRANSITION_ABORT_OTHER)) }
        TaskStatus(task)
    }
}

/** 這台裝置上次沒做完的轉換（重新啟動之後）：繼續、或放棄。沒有金鑰就只能放棄。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun UnattendedTransitionNotice(canResume: Boolean, task: E2eeTask, onResume: () -> Unit, onAbort: () -> Unit) {
    val strings = LocalShinsouStrings.current
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Callout(strings.text(StringKey.E2EE_TRANSITION_UNFINISHED))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (canResume) Button(enabled = !task.busy, onClick = onResume) { Text(strings.text(StringKey.E2EE_TRANSITION_RESUME)) }
            OutlinedButton(enabled = !task.busy, onClick = onAbort) { Text(strings.text(StringKey.E2EE_TRANSITION_CANCEL)) }
        }
        TaskStatus(task)
    }
}

internal fun pausedText(strings: ShinsouStrings, reason: E2eePauseReason): String = strings.text(
    when (reason) {
        E2eePauseReason.Network -> StringKey.E2EE_TRANSITION_PAUSED_NETWORK
        E2eePauseReason.OtherDevicesBusy -> StringKey.E2EE_TRANSITION_PAUSED_BUSY
        E2eePauseReason.Interrupted -> StringKey.E2EE_TRANSITION_PAUSED_INTERRUPTED
        E2eePauseReason.SignedOut -> StringKey.E2EE_TRANSITION_PAUSED_SIGNED_OUT
        E2eePauseReason.ReauthRequired -> StringKey.E2EE_TRANSITION_PAUSED_REAUTH
        E2eePauseReason.DeviceChanged -> StringKey.E2EE_TRANSITION_PAUSED_DEVICE_CHANGED
    },
)

internal fun abortedText(strings: ShinsouStrings, reason: E2eeAbortReason): String = strings.text(
    when (reason) {
        E2eeAbortReason.UserAborted -> StringKey.E2EE_TRANSITION_ABORTED_USER
        E2eeAbortReason.ClosedElsewhere, E2eeAbortReason.Expired -> StringKey.E2EE_TRANSITION_ABORTED_ELSEWHERE
        E2eeAbortReason.AccountChanged -> StringKey.E2EE_TRANSITION_ABORTED_ACCOUNT_CHANGED
        E2eeAbortReason.Superseded -> StringKey.E2EE_TRANSITION_ABORTED_SUPERSEDED
        E2eeAbortReason.SignedOut -> StringKey.E2EE_TRANSITION_ABORTED_SIGNED_OUT
        E2eeAbortReason.StagingFull -> StringKey.E2EE_TRANSITION_ABORTED_STAGING_FULL
        E2eeAbortReason.KeyLost -> StringKey.E2EE_TRANSITION_ABORTED_KEY_LOST
        E2eeAbortReason.Refused -> StringKey.E2EE_TRANSITION_ABORTED_REFUSED
    },
)

/** 完成時的說明：省略了多少（D1 同意的）與自動省略的盲化墓碑數（D7）。 */
internal fun finishedText(strings: ShinsouStrings, summary: E2eeTransitionSummary): String = buildString {
    append(strings.text(StringKey.E2EE_TRANSITION_DONE))
    if (summary.omittedRecords - summary.autoOmittedTombstones > 0 || summary.omittedFields > 0) {
        append('\n').append(
            strings.text(
                StringKey.E2EE_TRANSITION_DONE_OMITTED_X_X,
                (summary.omittedRecords - summary.autoOmittedTombstones).coerceAtLeast(0),
                summary.omittedFields,
            ),
        )
    }
    if (summary.autoOmittedTombstones > 0) append('\n').append(strings.text(StringKey.E2EE_TRANSITION_DONE_AUTO_X, summary.autoOmittedTombstones))
}
