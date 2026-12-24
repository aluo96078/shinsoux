package dev.shinsou.kmp.ui.sync.e2ee

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import dev.shinsou.kmp.concurrent.runCatchingCancellable
import dev.shinsou.kmp.sync.v3.e2ee.E2eeManager
import dev.shinsou.kmp.sync.v3.e2ee.E2eeMode
import dev.shinsou.kmp.sync.v3.passkey.PasskeyCancelledException
import dev.shinsou.kmp.ui.i18n.LocalShinsouStrings
import dev.shinsou.kmp.ui.i18n.ShinsouStrings
import dev.shinsou.kmp.ui.i18n.StringKey
import dev.shinsou.kmp.ui.i18n.text
import dev.shinsou.kmp.ui.sync.ErrorText
import dev.shinsou.kmp.ui.sync.userMessage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** 一個對話框裡的非同步動作：進行中、錯誤訊息（已轉成使用者看得懂的文字）。 */
@Stable
internal class E2eeTask(private val scope: CoroutineScope, private val strings: ShinsouStrings) {
    var busy by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)

    /** 執行 [block]；成功呼叫 [onSuccess]，失敗把例外轉成訊息放進 [error]。進行中再按一次會被忽略。 */
    fun launch(onSuccess: () -> Unit = {}, block: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            runCatchingCancellable { block() }.fold(
                onSuccess = { busy = false; onSuccess() },
                // 使用者自己關掉瀏覽器不算錯誤，回到原畫面即可。
                onFailure = { busy = false; error = if (it is PasskeyCancelledException) null else it.userMessage(strings) },
            )
        }
    }
}

@Composable
internal fun rememberE2eeTask(): E2eeTask {
    val scope = rememberCoroutineScope()
    val strings = LocalShinsouStrings.current
    return remember(scope, strings) { E2eeTask(scope, strings) }
}

/** 使用者在「需要重新驗證」對話框裡的選擇。 */
internal sealed interface ReauthAnswer {
    data class Password(val text: String) : ReauthAnswer
    data object Passkey : ReauthAnswer
}

/**
 * 伺服器回 `reauth_required` 時向使用者要密碼（或 Passkey）。[guarded] 包住敏感操作：
 * 第一次被拒就跳出對話框，驗證成功後自動重試。對話框本身由 [ReauthDialog] 畫出。
 */
@Stable
internal class ReauthPrompter(
    private val reauthWithPassword: suspend (String) -> Unit,
    private val passkey: E2eePasskeyHooks?,
) {
    constructor(manager: E2eeManager, passkey: E2eePasskeyHooks?) : this(manager::reauthWithPassword, passkey)

    var pending by mutableStateOf<CompletableDeferred<ReauthAnswer?>?>(null)
        private set

    /** 帳號有密碼才讓使用者輸入密碼；只用 Passkey 的帳號只能用 Passkey 確認。 */
    var passwordAllowed by mutableStateOf(true)
        private set
    val passkeySupported: Boolean get() = passkey?.supported == true

    suspend fun <T> guarded(operation: suspend () -> T): T = retryAfterReauth(::askAndVerify, operation)

    private suspend fun askAndVerify(): Boolean {
        val answer = CompletableDeferred<ReauthAnswer?>()
        passwordAllowed = !passkeySupported || runCatchingCancellable { passkey?.hasPassword() }.getOrNull() != false
        pending = answer
        try {
            when (val picked = answer.await()) {
                null -> return false
                is ReauthAnswer.Password -> reauthWithPassword(picked.text)
                ReauthAnswer.Passkey -> passkey?.reauthenticate()?.getOrThrow()
            }
            return true
        } finally {
            pending = null
        }
    }
}

@Composable
internal fun ReauthDialog(prompter: ReauthPrompter) {
    val strings = LocalShinsouStrings.current
    val request = prompter.pending ?: return
    var password by remember(request) { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = { request.complete(null) },
        title = { Text(strings.text(StringKey.E2EE_CONFIRM_IT_IS_YOU)) },
        text = {
            Column(Modifier.dialogBodyScroll(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(strings.text(StringKey.E2EE_REAUTH_EXPLAIN), style = MaterialTheme.typography.bodyMedium)
                if (prompter.passwordAllowed) {
                    OutlinedTextField(
                        value = password,
                        onValueChange = { password = it },
                        label = { Text(strings.text(StringKey.PASSWORD)) },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (prompter.passkeySupported && prompter.passwordAllowed) {
                    TextButton(onClick = { request.complete(ReauthAnswer.Passkey) }) { Text(strings.text(StringKey.E2EE_USE_A_PASSKEY_INSTEAD)) }
                }
            }
        },
        confirmButton = {
            if (prompter.passwordAllowed) {
                TextButton(enabled = password.isNotEmpty(), onClick = { request.complete(ReauthAnswer.Password(password)) }) {
                    Text(strings.text(StringKey.E2EE_CONFIRM))
                }
            } else {
                TextButton(onClick = { request.complete(ReauthAnswer.Passkey) }) { Text(strings.text(StringKey.PASSKEY_CONFIRM_WITH_PASSKEY)) }
            }
        },
        dismissButton = { TextButton(onClick = { request.complete(null) }) { Text(strings.cancel) } },
    )
}

/** 對話框內容可以捲動：手機橫放時高度不夠，放不下的按鈕與輸入欄要捲得到。 */
@Composable
internal fun Modifier.dialogBodyScroll(): Modifier = heightIn(max = 420.dp).verticalScroll(rememberScrollState())

/** 對話框底部的進行中指示與錯誤。 */
@Composable
internal fun TaskStatus(task: E2eeTask) {
    if (task.busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
    ErrorText(task.error)
}

@Composable
internal fun LabeledCheckbox(checked: Boolean, onCheckedChange: (Boolean) -> Unit, label: String, enabled: Boolean = true) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked = checked, onCheckedChange = onCheckedChange, enabled = enabled)
        Text(label, style = MaterialTheme.typography.bodyMedium)
    }
}

/** 醒目的提示區塊（風險說明、暫停同步）。 */
@Composable
internal fun Callout(text: String, danger: Boolean = false, title: String? = null) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = if (danger) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.secondaryContainer,
        contentColor = if (danger) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSecondaryContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (title != null) Text(title, style = MaterialTheme.typography.titleSmall)
            Text(text, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

internal fun modeLabel(strings: ShinsouStrings, mode: E2eeMode): String = when (mode) {
    E2eeMode.Standard -> strings.text(StringKey.E2EE_MODE_STANDARD)
    E2eeMode.Blinded -> strings.text(StringKey.E2EE_MODE_BLINDED)
}

internal fun modeDescription(strings: ShinsouStrings, mode: E2eeMode): String = when (mode) {
    E2eeMode.Standard -> strings.text(StringKey.E2EE_MODE_STANDARD_DESCRIPTION)
    E2eeMode.Blinded -> strings.text(StringKey.E2EE_MODE_BLINDED_DESCRIPTION)
}
