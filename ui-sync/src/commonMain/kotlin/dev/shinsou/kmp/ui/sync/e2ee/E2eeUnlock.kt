package dev.shinsou.kmp.ui.sync.e2ee

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import dev.shinsou.kmp.concurrent.runCatchingCancellable
import dev.shinsou.kmp.crypto.e2ee.Base64Url
import dev.shinsou.kmp.sync.v3.e2ee.E2eeHandoffRequest
import dev.shinsou.kmp.sync.v3.e2ee.E2eeHandoffStatus
import dev.shinsou.kmp.sync.v3.e2ee.E2eeManager
import dev.shinsou.kmp.sync.v3.e2ee.E2eeWrapInfo
import dev.shinsou.kmp.ui.i18n.LocalShinsouStrings
import dev.shinsou.kmp.ui.i18n.StringKey
import dev.shinsou.kmp.ui.i18n.text
import dev.shinsou.kmp.ui.sync.ErrorText
import dev.shinsou.kmp.ui.sync.userMessage
import kotlinx.coroutines.delay

/** 用復原金鑰解鎖。格式寬容：大小寫、空格與連字號都可以，O／I／L 會當成 0／1／1。 */
@Composable
internal fun RecoveryKeyUnlockDialog(manager: E2eeManager, onDismiss: () -> Unit) {
    val strings = LocalShinsouStrings.current
    val task = rememberE2eeTask()
    var text by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = { if (!task.busy) onDismiss() },
        title = { Text(strings.text(StringKey.E2EE_UNLOCK_WITH_RECOVERY_KEY)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(strings.text(StringKey.E2EE_UNLOCK_RECOVERY_EXPLAIN), style = MaterialTheme.typography.bodyMedium)
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    label = { Text(strings.text(StringKey.E2EE_RECOVERY_KEY_TITLE)) },
                    placeholder = { Text("XXXXX-XXXXX-XXXXX-…") },
                    textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                    minLines = 2,
                    maxLines = 4,
                    enabled = !task.busy,
                    modifier = Modifier.fillMaxWidth(),
                )
                TaskStatus(task)
            }
        },
        confirmButton = {
            TextButton(
                enabled = !task.busy && text.isNotBlank(),
                onClick = { task.launch(onSuccess = onDismiss) { manager.unlockWithRecoveryKey(text) } },
            ) { Text(strings.text(StringKey.E2EE_UNLOCK)) }
        },
        dismissButton = { TextButton(enabled = !task.busy, onClick = onDismiss) { Text(strings.cancel) } },
    )
}

@Composable
internal fun PassphraseUnlockDialog(manager: E2eeManager, onDismiss: () -> Unit) {
    val strings = LocalShinsouStrings.current
    val task = rememberE2eeTask()
    var passphrase by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = { if (!task.busy) onDismiss() },
        title = { Text(strings.text(StringKey.E2EE_UNLOCK_WITH_PASSPHRASE)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = passphrase,
                    onValueChange = { passphrase = it },
                    label = { Text(strings.text(StringKey.E2EE_PASSPHRASE)) },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    enabled = !task.busy,
                    modifier = Modifier.fillMaxWidth(),
                )
                // 密語走 Argon2id，要等一下。
                if (task.busy) Text(strings.text(StringKey.E2EE_UNLOCKING), style = MaterialTheme.typography.bodySmall)
                TaskStatus(task)
            }
        },
        confirmButton = {
            TextButton(
                enabled = !task.busy && passphrase.isNotEmpty(),
                onClick = { task.launch(onSuccess = onDismiss) { manager.unlockWithPassphrase(passphrase) } },
            ) { Text(strings.text(StringKey.E2EE_UNLOCK)) }
        },
        dismissButton = { TextButton(enabled = !task.busy, onClick = onDismiss) { Text(strings.cancel) } },
    )
}

/** 用 Passkey 解鎖：動作本身由 K2 的 [E2eePasskeyHooks] 完成。 */
@Composable
internal fun PasskeyUnlockDialog(manager: E2eeManager, hooks: E2eePasskeyHooks, onDismiss: () -> Unit) {
    val strings = LocalShinsouStrings.current
    val task = rememberE2eeTask()
    LaunchedEffect(Unit) { task.launch(onSuccess = onDismiss) { hooks.unlock(manager).getOrThrow() } }
    AlertDialog(
        onDismissRequest = { if (!task.busy) onDismiss() },
        title = { Text(strings.text(StringKey.E2EE_UNLOCK_WITH_PASSKEY)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(strings.text(StringKey.E2EE_PASSKEY_TRUST_NOTE), style = MaterialTheme.typography.bodySmall)
                TaskStatus(task)
            }
        },
        confirmButton = {
            if (!task.busy) {
                TextButton(onClick = { task.launch(onSuccess = onDismiss) { hooks.unlock(manager).getOrThrow() } }) { Text(strings.retry) }
            }
        },
        dismissButton = { TextButton(enabled = !task.busy, onClick = onDismiss) { Text(strings.cancel) } },
    )
}

/** 已解鎖時加入 Passkey 解鎖：先說明要信任伺服器當下提供的網頁（ADR §3），按下開始才開瀏覽器。 */
@Composable
internal fun AddPasskeyUnlockDialog(
    manager: E2eeManager,
    hooks: E2eePasskeyHooks,
    prompter: ReauthPrompter,
    onChanged: () -> Unit,
    onDismiss: () -> Unit,
) {
    val strings = LocalShinsouStrings.current
    val task = rememberE2eeTask()
    var done by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = { if (!task.busy) onDismiss() },
        title = { Text(strings.text(StringKey.PASSKEY_ADD_UNLOCK)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(strings.text(StringKey.PASSKEY_ADD_UNLOCK_EXPLAIN), style = MaterialTheme.typography.bodyMedium)
                Callout(strings.text(StringKey.E2EE_PRF_TRUST_NOTE))
                if (task.busy) Text(strings.text(StringKey.PASSKEY_WAITING_FOR_BROWSER), style = MaterialTheme.typography.bodySmall)
                if (done) Text(strings.text(StringKey.PASSKEY_UNLOCK_ADDED), style = MaterialTheme.typography.bodyMedium)
                TaskStatus(task)
            }
        },
        confirmButton = {
            if (done) {
                TextButton(onClick = onDismiss) { Text(strings.done) }
            } else {
                TextButton(
                    enabled = !task.busy,
                    onClick = { task.launch(onSuccess = { done = true; onChanged() }) { prompter.guarded { hooks.addUnlock(manager).getOrThrow() } } },
                ) { Text(strings.text(StringKey.PASSKEY_ADD_UNLOCK)) }
            }
        },
        dismissButton = { if (!done) TextButton(enabled = !task.busy, onClick = onDismiss) { Text(strings.cancel) } },
    )
}

/** 移除一把 Passkey 的解鎖（只移除 keyring 裡的 wrap，Passkey 本身還在）。 */
@Composable
internal fun RemovePasskeyUnlockDialog(
    manager: E2eeManager,
    prompter: ReauthPrompter,
    wrap: E2eeWrapInfo,
    onChanged: () -> Unit,
    onDismiss: () -> Unit,
) {
    val strings = LocalShinsouStrings.current
    val task = rememberE2eeTask()
    AlertDialog(
        onDismissRequest = { if (!task.busy) onDismiss() },
        title = { Text(strings.text(StringKey.E2EE_WRAP_PASSKEY_X, wrap.label?.takeIf { it.isNotBlank() } ?: wrap.id.take(PREVIEW_LENGTH))) },
        text = { TaskStatus(task) },
        confirmButton = {
            TextButton(
                enabled = !task.busy,
                onClick = {
                    task.launch(onSuccess = { onChanged(); onDismiss() }) {
                        val credentialId = Base64Url.decode(wrap.id) ?: error("Unreadable passkey id")
                        prompter.guarded { manager.removePrfWrap(credentialId) }
                    }
                },
            ) { Text(strings.remove) }
        },
        dismissButton = { TextButton(enabled = !task.busy, onClick = onDismiss) { Text(strings.cancel) } },
    )
}

private const val PREVIEW_LENGTH = 6
private const val HANDOFF_POLL_MILLIS = 2_000L

/** 新裝置要求舊裝置轉移金鑰：顯示 6 位數比對碼，輪詢直到舊裝置核准或請求過期。 */
@Composable
internal fun HandoffRequestDialog(manager: E2eeManager, onDismiss: () -> Unit) {
    val strings = LocalShinsouStrings.current
    var attempt by remember { mutableStateOf(0) }
    var request by remember { mutableStateOf<E2eeHandoffRequest?>(null) }
    var expired by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    // 發出請求；失敗時停下來讓使用者按「重試」。
    LaunchedEffect(attempt) {
        request = null
        expired = false
        error = null
        runCatchingCancellable { manager.requestHandoff() }.fold(
            onSuccess = { request = it },
            onFailure = { error = it.userMessage(strings) },
        )
    }
    // 離開畫面（含重新請求）就清掉這個請求的一次性私鑰。
    DisposableEffect(request) {
        val captured = request // the object this effect was created for, not whatever `request` holds at dispose time
        onDispose { captured?.close() }
    }
    // 輪詢信箱：核准後 checkHandoff 會驗證並解鎖，狀態隨之變成 Unlocked，卡片自己換畫面。
    LaunchedEffect(request) {
        val pending = request ?: return@LaunchedEffect
        while (true) {
            delay(HANDOFF_POLL_MILLIS)
            val status = runCatchingCancellable { manager.checkHandoff(pending) }
            val value = status.getOrNull()
            // Delivered, expired or failed: the one-time key is not needed any more (closing twice is fine).
            when {
                value == E2eeHandoffStatus.Unlocked -> { pending.close(); onDismiss(); return@LaunchedEffect }
                value == E2eeHandoffStatus.Expired -> { pending.close(); expired = true; return@LaunchedEffect }
                status.isFailure -> { pending.close(); error = status.exceptionOrNull()?.userMessage(strings); return@LaunchedEffect }
            }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(strings.text(StringKey.E2EE_TRANSFER_FROM_ANOTHER_DEVICE)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                val current = request
                if (current != null && !expired && error == null) {
                    Text(strings.text(StringKey.E2EE_HANDOFF_STEPS), style = MaterialTheme.typography.bodyMedium)
                    Text(
                        formatSas(current.sas),
                        style = MaterialTheme.typography.displayMedium,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                    )
                    WaitingForApproval()
                } else if (expired) {
                    Text(strings.text(StringKey.E2EE_HANDOFF_EXPIRED), style = MaterialTheme.typography.bodyMedium)
                } else if (error == null) {
                    CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                }
                ErrorText(error)
            }
        },
        confirmButton = {
            if (expired || error != null) TextButton(onClick = { attempt++ }) { Text(strings.text(StringKey.E2EE_HANDOFF_TRY_AGAIN)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(strings.cancel) } },
    )
}

@Composable
private fun WaitingForApproval() {
    val strings = LocalShinsouStrings.current
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
        Text(strings.text(StringKey.E2EE_HANDOFF_WAITING), style = MaterialTheme.typography.bodySmall)
    }
}
