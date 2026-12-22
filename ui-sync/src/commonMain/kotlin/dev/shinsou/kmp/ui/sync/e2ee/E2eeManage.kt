package dev.shinsou.kmp.ui.sync.e2ee

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.shinsou.kmp.concurrent.runCatchingCancellable
import dev.shinsou.kmp.sync.v3.WireDisclosure
import dev.shinsou.kmp.sync.v3.e2ee.E2eeHandoffOffer
import dev.shinsou.kmp.sync.v3.e2ee.E2eeHandoffSession
import dev.shinsou.kmp.sync.v3.e2ee.E2eeManager
import dev.shinsou.kmp.sync.v3.e2ee.E2eeTransitionPhase
import dev.shinsou.kmp.sync.v3.e2ee.E2eeRecoveryDraft
import dev.shinsou.kmp.sync.v3.e2ee.E2eeResetConfirmation
import dev.shinsou.kmp.sync.v3.e2ee.E2eeResetConfirmationStaleException
import dev.shinsou.kmp.ui.i18n.LocalShinsouStrings
import dev.shinsou.kmp.ui.i18n.StringKey
import dev.shinsou.kmp.ui.i18n.text
import dev.shinsou.kmp.ui.sync.ErrorText
import dev.shinsou.kmp.ui.sync.userMessage

/** 設定或更換密語（已有密語時換掉）。 */
@Composable
internal fun SetPassphraseDialog(
    manager: E2eeManager,
    prompter: ReauthPrompter,
    replacing: Boolean,
    onChanged: () -> Unit,
    onDismiss: () -> Unit,
) {
    val strings = LocalShinsouStrings.current
    val task = rememberE2eeTask()
    var passphrase by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    val issue = passphraseIssue(passphrase, confirm)
    AlertDialog(
        onDismissRequest = { if (!task.busy) onDismiss() },
        title = { Text(strings.text(if (replacing) StringKey.E2EE_CHANGE_PASSPHRASE else StringKey.E2EE_SET_PASSPHRASE)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(strings.text(StringKey.E2EE_PASSPHRASE_EXPLAIN), style = MaterialTheme.typography.bodySmall)
                PassphraseFields(passphrase, confirm, { passphrase = it }, { confirm = it }, issue, enabled = !task.busy)
                if (task.busy) Text(strings.text(StringKey.E2EE_WORKING), style = MaterialTheme.typography.bodySmall)
                TaskStatus(task)
            }
        },
        confirmButton = {
            TextButton(
                enabled = !task.busy && passphrase.isNotEmpty() && issue == null,
                onClick = { task.launch(onSuccess = { onChanged(); onDismiss() }) { prompter.guarded { manager.addPassphrase(passphrase) } } },
            ) { Text(strings.save) }
        },
        dismissButton = { TextButton(enabled = !task.busy, onClick = onDismiss) { Text(strings.cancel) } },
    )
}

@Composable
internal fun RemovePassphraseDialog(manager: E2eeManager, prompter: ReauthPrompter, onChanged: () -> Unit, onDismiss: () -> Unit) {
    val strings = LocalShinsouStrings.current
    val task = rememberE2eeTask()
    AlertDialog(
        onDismissRequest = { if (!task.busy) onDismiss() },
        title = { Text(strings.text(StringKey.E2EE_REMOVE_PASSPHRASE)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(strings.text(StringKey.E2EE_REMOVE_PASSPHRASE_EXPLAIN), style = MaterialTheme.typography.bodyMedium)
                TaskStatus(task)
            }
        },
        confirmButton = {
            TextButton(
                enabled = !task.busy,
                onClick = { task.launch(onSuccess = { onChanged(); onDismiss() }) { prompter.guarded { manager.removePassphrase() } } },
            ) { Text(strings.remove) }
        },
        dismissButton = { TextButton(enabled = !task.busy, onClick = onDismiss) { Text(strings.cancel) } },
    )
}

/** 重新產生復原金鑰的步驟。 */
private enum class RegenerateStep { Warning, Show, Drill, Done }

/**
 * 重新產生復原金鑰，兩步驟（比照設定精靈）：先在本機產生並顯示新金鑰、讓使用者抄寫並抽驗，確認之後才一次送出
 * （必要時先近期驗證）替換 keyring 裡的復原 wrap；舊金鑰到那時才作廢。中途取消或關閉，什麼都不會改。
 */
@Composable
internal fun RegenerateRecoveryKeyDialog(
    manager: E2eeManager,
    prompter: ReauthPrompter,
    copySecret: (label: String, text: String) -> Boolean,
    onChanged: () -> Unit,
    onDismiss: () -> Unit,
) {
    val strings = LocalShinsouStrings.current
    val task = rememberE2eeTask()
    var step by remember { mutableStateOf(RegenerateStep.Warning) }
    var draft by remember { mutableStateOf<E2eeRecoveryDraft?>(null) }
    var written by remember { mutableStateOf(false) }
    var indexes by remember { mutableStateOf<List<Int>>(emptyList()) }
    val answers = remember { mutableStateListOf("", "") }
    val key = draft?.recoveryKey
    val groups = key?.let(::recoveryKeyGroups).orEmpty()
    AlertDialog(
        onDismissRequest = { if (!task.busy) onDismiss() },
        title = { Text(strings.text(StringKey.E2EE_REGENERATE_RECOVERY_KEY)) },
        text = {
            Column(
                Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                when (step) {
                    RegenerateStep.Warning -> Callout(strings.text(StringKey.E2EE_REGENERATE_WARNING), danger = true)
                    RegenerateStep.Show -> RecoveryKeyPanel(key.orEmpty(), copySecret, written) { written = it }
                    RegenerateStep.Drill -> DrillStep(groups, indexes, answers, enabled = !task.busy)
                    RegenerateStep.Done -> Text(strings.text(StringKey.E2EE_REGENERATE_DONE), style = MaterialTheme.typography.bodyMedium)
                }
                TaskStatus(task)
            }
        },
        confirmButton = {
            when (step) {
                RegenerateStep.Warning -> TextButton(
                    enabled = !task.busy,
                    onClick = { task.launch(onSuccess = { step = RegenerateStep.Show }) { draft = manager.prepareRecoveryKeyRegeneration() } },
                ) { Text(strings.text(StringKey.E2EE_REGENERATE)) }
                RegenerateStep.Show -> TextButton(
                    enabled = written,
                    onClick = {
                        indexes = drillIndexes(groups.size)
                        answers.fill("")
                        step = RegenerateStep.Drill
                    },
                ) { Text(strings.text(StringKey.NEXT)) }
                RegenerateStep.Drill -> TextButton(
                    enabled = !task.busy && drillPasses(groups, indexes, answers.toList()),
                    onClick = {
                        val pending = draft ?: return@TextButton
                        task.launch(onSuccess = { step = RegenerateStep.Done; onChanged() }) {
                            prompter.guarded { manager.commitRecoveryKeyRegeneration(pending) }
                        }
                    },
                ) { Text(strings.text(StringKey.E2EE_REGENERATE_REPLACE)) }
                RegenerateStep.Done -> TextButton(onClick = onDismiss) { Text(strings.done) }
            }
        },
        dismissButton = { if (step != RegenerateStep.Done) TextButton(enabled = !task.busy, onClick = onDismiss) { Text(strings.cancel) } },
    )
}

/** 關閉加密：伺服器之後讀得到明文，所以要明確勾選了解。 */
@Composable
internal fun DisableDialog(manager: E2eeManager, prompter: ReauthPrompter, onDismiss: () -> Unit) {
    val strings = LocalShinsouStrings.current
    val task = rememberE2eeTask()
    var understood by remember { mutableStateOf(false) }
    var started by remember { mutableStateOf(false) }
    // 上一次留下的結果先清掉。
    remember(manager) { manager.dismissTransitionResult() }
    val phase by manager.transitionPhase.collectAsState()
    val finished = phase is E2eeTransitionPhase.Finalized
    AlertDialog(
        onDismissRequest = { if (!task.busy) onDismiss() },
        title = { Text(strings.text(StringKey.E2EE_TURN_OFF)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!started) {
                    Callout(
                        strings.text(StringKey.E2EE_TURN_OFF_WARNING),
                        danger = true,
                        title = strings.text(StringKey.E2EE_SERVER_WILL_READ_YOUR_DATA),
                    )
                    LabeledCheckbox(understood, { understood = it }, strings.text(StringKey.E2EE_I_UNDERSTAND), enabled = !task.busy)
                } else {
                    if (task.busy) Text(strings.text(StringKey.E2EE_WIZARD_UPLOADING), style = MaterialTheme.typography.bodySmall)
                    TransitionPanel(manager, prompter, task, showDismiss = !finished, onFinished = onDismiss)
                }
                TaskStatus(task)
            }
        },
        confirmButton = {
            when {
                finished -> TextButton(onClick = { manager.dismissTransitionResult(); onDismiss() }) { Text(strings.done) }
                !started -> Button(
                    enabled = !task.busy && understood,
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError),
                    onClick = {
                        task.launch {
                            started = true
                            var done = false
                            try {
                                // 開始需要近期驗證；之後暫存、提交一路做到停下來（完成、需要決定、暫停或中止）。
                                prompter.guarded { manager.startDisable() }
                                done = true
                            } finally {
                                if (!done) started = false
                            }
                        }
                    },
                ) { Text(strings.text(StringKey.E2EE_TURN_OFF)) }
                else -> Unit
            }
        },
        dismissButton = { if (!finished) TextButton(enabled = !task.busy, onClick = onDismiss) { Text(strings.cancel) } },
    )
}

/** 要手動輸入這個字才能重設；刻意不翻譯，讓兩種語言都得打同樣的字。 */
internal const val RESET_CONFIRMATION_WORD: String = "RESET"

/**
 * 全部金鑰都遺失時重設：清掉伺服器上的同步資料，本機書庫不受影響。開啟時先讀一次帳號狀態並固定 epoch（[E2eeResetConfirmation]），
 * 畫面顯示「將清除 epoch N」，按下之後送的就是這個 epoch（近期驗證之後重試也是）；帳號在這段期間被改過時什麼都不會刪，要重新輸入確認。
 */
@Composable
internal fun ResetDialog(manager: E2eeManager, prompter: ReauthPrompter, onDismiss: () -> Unit) {
    val strings = LocalShinsouStrings.current
    val task = rememberE2eeTask()
    var typed by remember { mutableStateOf("") }
    var confirmation by remember { mutableStateOf<E2eeResetConfirmation?>(null) }
    var changedTo by remember { mutableStateOf<Long?>(null) }
    var attempt by remember { mutableStateOf(0) }
    var reconfirm by remember { mutableStateOf(false) }
    // 取得確認物件之前按鈕是停用的；每次要重新確認（帳號被改過）也重新讀一次。
    LaunchedEffect(attempt) {
        confirmation = null
        runCatchingCancellable { manager.prepareReset() }.fold(
            onSuccess = { confirmation = it },
            onFailure = { task.error = it.userMessage(strings) },
        )
    }
    AlertDialog(
        onDismissRequest = { if (!task.busy) onDismiss() },
        title = { Text(strings.text(StringKey.E2EE_RESET)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Callout(strings.text(StringKey.E2EE_RESET_WARNING), danger = true)
                confirmation?.let { Text(strings.text(StringKey.E2EE_RESET_EPOCH_X, it.fromEpoch), style = MaterialTheme.typography.bodyMedium) }
                changedTo?.let { Callout(strings.text(StringKey.E2EE_RESET_CHANGED_X, it), danger = true) }
                OutlinedTextField(
                    value = typed,
                    onValueChange = { typed = it },
                    label = { Text(strings.text(StringKey.E2EE_RESET_TYPE_X, RESET_CONFIRMATION_WORD)) },
                    singleLine = true,
                    enabled = !task.busy,
                    modifier = Modifier.fillMaxWidth(),
                )
                TaskStatus(task)
            }
        },
        confirmButton = {
            Button(
                enabled = !task.busy && confirmation != null && typed.trim() == RESET_CONFIRMATION_WORD,
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError),
                onClick = {
                    val confirmed = confirmation
                    if (confirmed != null) {
                        task.launch(onSuccess = { if (!reconfirm) onDismiss() }) {
                            reconfirm = false
                            try {
                                prompter.guarded { manager.reset(confirmed) }
                            } catch (stale: E2eeResetConfirmationStaleException) {
                                // Nothing was deleted: the user types the word again for what the account is now.
                                reconfirm = true
                                changedTo = stale.currentEpoch
                                typed = ""
                                attempt++
                            }
                        }
                    }
                },
            ) { Text(strings.text(StringKey.E2EE_RESET)) }
        },
        dismissButton = { TextButton(enabled = !task.busy, onClick = onDismiss) { Text(strings.cancel) } },
    )
}

/**
 * 其他裝置的解鎖請求：顯示請求的裝置與 6 位數比對碼，使用者確認和對方螢幕一致才核准。
 * 引擎沒有「拒絕」的伺服器動作，「拒絕」只是在這個畫面隱藏；請求過期後伺服器自己清掉。
 */
@Composable
internal fun HandoffApprovalsDialog(manager: E2eeManager, onChanged: (Int) -> Unit, onDismiss: () -> Unit) {
    val strings = LocalShinsouStrings.current
    val task = rememberE2eeTask()
    var offers by remember { mutableStateOf<List<E2eeHandoffOffer>?>(null) }
    val hidden = remember { mutableStateListOf<String>() }
    var reload by remember { mutableStateOf(0) }
    var loadError by remember { mutableStateOf<String?>(null) }
    // 使用者選了一個請求之後的這次比對。
    var session by remember { mutableStateOf<E2eeHandoffSession?>(null) }
    var finished by remember { mutableStateOf(false) }

    LaunchedEffect(reload) {
        runCatchingCancellable { manager.pendingHandoffs() }.fold(
            onSuccess = { offers = it; loadError = null; onChanged(it.count { offer -> offer.id !in hidden }) },
            onFailure = { loadError = it.userMessage(strings) },
        )
    }
    val visible = offers?.filter { it.id !in hidden }
    AlertDialog(
        onDismissRequest = { if (!task.busy) onDismiss() },
        title = { Text(strings.text(StringKey.E2EE_DEVICE_REQUESTS)) },
        text = {
            Column(
                Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                val current = session
                if (current != null) {
                    HandoffProgress(manager, current) { finished = true }
                } else {
                    Text(strings.text(StringKey.E2EE_APPROVAL_EXPLAIN), style = MaterialTheme.typography.bodySmall)
                    when {
                        visible == null && loadError == null -> CircularProgressIndicator(Modifier.heightIn(max = 24.dp))
                        visible != null && visible.isEmpty() -> Text(strings.text(StringKey.E2EE_NO_DEVICE_REQUESTS), style = MaterialTheme.typography.bodyMedium)
                    }
                    visible?.forEach { offer ->
                        HorizontalDivider()
                        Text(offer.deviceName, style = MaterialTheme.typography.titleSmall)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Button(
                                enabled = !task.busy,
                                onClick = { task.launch { finished = false; session = manager.respondHandoff(offer) } },
                            ) { Text(strings.text(StringKey.E2EE_HANDOFF_START_COMPARE)) }
                            OutlinedButton(enabled = !task.busy, onClick = { hidden += offer.id; onChanged(offers.orEmpty().count { it.id !in hidden }) }) {
                                Text(strings.text(StringKey.E2EE_REJECT))
                            }
                        }
                    }
                    ErrorText(loadError)
                }
                TaskStatus(task)
            }
        },
        confirmButton = {
            // 回到清單（並重新讀取）；比對進行中不提供，免得不小心取消。
            if (session == null || finished) {
                TextButton(enabled = !task.busy, onClick = { session = null; reload++ }) { Text(strings.refresh) }
            }
        },
        dismissButton = { TextButton(enabled = !task.busy, onClick = onDismiss) { Text(strings.close) } },
    )
}

/** 揭露紀錄（盲化帳號）：伺服器因分享或評論而得知的作品，可以撤回。 */
@Composable
internal fun DisclosuresDialog(manager: E2eeManager, onDismiss: () -> Unit) {
    val strings = LocalShinsouStrings.current
    val task = rememberE2eeTask()
    var items by remember { mutableStateOf<List<WireDisclosure>?>(null) }
    var reload by remember { mutableStateOf(0) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var ask by remember { mutableStateOf(!manager.disclosureAutoConfirm()) }
    var withdrawing by remember { mutableStateOf<WireDisclosure?>(null) }

    LaunchedEffect(reload) {
        runCatchingCancellable { manager.disclosures() }.fold(
            onSuccess = { items = it; loadError = null },
            onFailure = { loadError = it.userMessage(strings) },
        )
    }
    AlertDialog(
        onDismissRequest = { if (!task.busy) onDismiss() },
        title = { Text(strings.text(StringKey.E2EE_DISCLOSURES)) },
        text = {
            Column(
                Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(strings.text(StringKey.E2EE_DISCLOSURES_EXPLAIN), style = MaterialTheme.typography.bodySmall)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(strings.text(StringKey.E2EE_ASK_BEFORE_DISCLOSING), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    Switch(checked = ask, onCheckedChange = { ask = it; manager.setDisclosureAutoConfirm(!it) })
                }
                val shown = items
                when {
                    shown == null && loadError == null -> CircularProgressIndicator(Modifier.heightIn(max = 24.dp))
                    shown != null && shown.isEmpty() -> Text(strings.text(StringKey.E2EE_NO_DISCLOSURES), style = MaterialTheme.typography.bodyMedium)
                }
                shown?.forEach { item ->
                    HorizontalDivider()
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(item.work.title, style = MaterialTheme.typography.bodyLarge)
                            item.work.author?.takeIf { it.isNotBlank() }?.let {
                                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        TextButton(enabled = !task.busy, onClick = { withdrawing = item }) { Text(strings.text(StringKey.E2EE_WITHDRAW)) }
                    }
                }
                ErrorText(loadError)
                TaskStatus(task)
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(strings.close) } },
    )
    withdrawing?.let { item ->
        AlertDialog(
            onDismissRequest = { withdrawing = null },
            title = { Text(strings.text(StringKey.E2EE_WITHDRAW)) },
            text = { Text(strings.text(StringKey.E2EE_WITHDRAW_EXPLAIN_X, item.work.title)) },
            confirmButton = {
                TextButton(onClick = {
                    withdrawing = null
                    task.launch(onSuccess = { reload++ }) { manager.withdrawDisclosure(item.work.hash) }
                }) { Text(strings.text(StringKey.E2EE_WITHDRAW)) }
            },
            dismissButton = { TextButton(onClick = { withdrawing = null }) { Text(strings.cancel) } },
        )
    }
}
