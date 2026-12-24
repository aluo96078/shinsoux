package dev.shinsou.kmp.ui.sync

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import dev.shinsou.kmp.sync.v3.SyncEncryption
import dev.shinsou.kmp.sync.v3.WirePasskey
import dev.shinsou.kmp.sync.v3.WireUser
import dev.shinsou.kmp.sync.v3.e2ee.E2eeState
import dev.shinsou.kmp.sync.v3.passkey.SyncPasskeyServices
import dev.shinsou.kmp.ui.i18n.LocalShinsouStrings
import dev.shinsou.kmp.ui.i18n.StringKey
import dev.shinsou.kmp.ui.i18n.text
import dev.shinsou.kmp.ui.sync.e2ee.Callout
import dev.shinsou.kmp.ui.sync.e2ee.E2eePasskeyHooks
import dev.shinsou.kmp.ui.sync.e2ee.E2eeTask
import dev.shinsou.kmp.ui.sync.e2ee.ReauthDialog
import dev.shinsou.kmp.ui.sync.e2ee.ReauthPrompter
import dev.shinsou.kmp.ui.sync.e2ee.dialogBodyScroll
import dev.shinsou.kmp.ui.sync.e2ee.rememberE2eeTask
import kotlinx.coroutines.flow.MutableStateFlow

/** 密碼至少幾個字元（伺服器的下限）。 */
internal const val MIN_PASSWORD_LENGTH = 8

private sealed interface PasskeyDialog {
    data object Add : PasskeyDialog
    data class Rename(val passkey: WirePasskey) : PasskeyDialog
    data class Delete(val passkey: WirePasskey) : PasskeyDialog
    data object SetPassword : PasskeyDialog
    data object ChangePassword : PasskeyDialog
    data object RemovePassword : PasskeyDialog
}

/** 卡片載入的內容：Passkey 清單與帳號（是否有密碼）。 */
private class PasskeyData(val list: List<WirePasskey>?, val user: WireUser?, val error: String?)

/** More → Sync → Passkey：清單、新增、改名、刪除，以及設定或移除密碼（ADR-0015 §6.6）。 */
@Composable
internal fun PasskeyCard(
    services: SyncPasskeyServices,
    encryption: SyncEncryption?,
    hooks: E2eePasskeyHooks?,
    passwordless: Boolean,
) {
    val strings = LocalShinsouStrings.current
    val task = rememberE2eeTask()
    var data by remember { mutableStateOf(PasskeyData(null, null, null)) }
    var notice by remember { mutableStateOf<String?>(null) }
    var dialog by remember { mutableStateOf<PasskeyDialog?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    val e2eeState by (encryption?.e2eeState ?: remember { MutableStateFlow<E2eeState>(E2eeState.Off) }).collectAsState()
    val prompter = remember(services, hooks) { ReauthPrompter({ services.reauthWithPassword(it).getOrThrow() }, hooks) }

    LaunchedEffect(reload) {
        val list = services.listPasskeys()
        data = PasskeyData(list.getOrNull(), services.account().getOrNull() ?: data.user, list.exceptionOrNull()?.userMessage(strings))
    }

    SyncCard {
        Text(strings.text(StringKey.PASSKEY_TITLE), style = MaterialTheme.typography.titleMedium)
        Text(strings.text(StringKey.PASSKEY_EXPLAIN), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (data.user?.hasPassword == false) Text(strings.text(StringKey.PASSKEY_ACCOUNT_HAS_NO_PASSWORD), style = MaterialTheme.typography.bodyMedium)
        PasskeyList(data.list, loading = data.error == null, onRename = { dialog = PasskeyDialog.Rename(it) }, onDelete = { dialog = PasskeyDialog.Delete(it) })
        PasskeyActionButtons(
            supported = services.passkeySupported,
            hasPassword = data.user?.hasPassword,
            canRemovePassword = passwordless && data.list?.isNotEmpty() == true,
            enabled = !task.busy,
            onOpen = { dialog = it },
        )
        if (task.busy) Text(strings.text(StringKey.PASSKEY_WAITING_FOR_BROWSER), style = MaterialTheme.typography.bodySmall)
        notice?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
        ErrorText(data.error ?: task.error)
    }

    val actions = remember(services, prompter, task, strings) {
        passkeyActions(services, prompter, task, reload = { reload++ }, notify = { key -> notice = key?.let { strings.text(it) } })
    }
    PasskeyDialogs(dialog, onClose = { dialog = null }, actions = actions, addUnlockNote = e2eeState is E2eeState.Unlocked)
    ReauthDialog(prompter)
}

@Composable
private fun PasskeyList(list: List<WirePasskey>?, loading: Boolean, onRename: (WirePasskey) -> Unit, onDelete: (WirePasskey) -> Unit) {
    val strings = LocalShinsouStrings.current
    if (list == null && loading) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
    if (list?.isEmpty() == true) Text(strings.text(StringKey.PASSKEY_NONE), style = MaterialTheme.typography.bodyMedium)
    list?.forEach { passkey -> PasskeyRow(passkey, onRename = { onRename(passkey) }, onDelete = { onDelete(passkey) }) }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PasskeyActionButtons(
    supported: Boolean,
    hasPassword: Boolean?,
    canRemovePassword: Boolean,
    enabled: Boolean,
    onOpen: (PasskeyDialog) -> Unit,
) {
    val strings = LocalShinsouStrings.current
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (supported) OutlinedButton(enabled = enabled, onClick = { onOpen(PasskeyDialog.Add) }) { Text(strings.text(StringKey.PASSKEY_ADD)) }
        when (hasPassword) {
            null -> Unit
            false -> OutlinedButton(enabled = enabled, onClick = { onOpen(PasskeyDialog.SetPassword) }) { Text(strings.text(StringKey.PASSKEY_SET_PASSWORD)) }
            true -> OutlinedButton(enabled = enabled, onClick = { onOpen(PasskeyDialog.ChangePassword) }) { Text(strings.text(StringKey.PASSKEY_CHANGE_PASSWORD)) }
        }
        if (hasPassword == true && canRemovePassword) {
            OutlinedButton(enabled = enabled, onClick = { onOpen(PasskeyDialog.RemovePassword) }) { Text(strings.text(StringKey.PASSKEY_REMOVE_PASSWORD)) }
        }
    }
}

/** 卡片上各個動作：交給卡片的任務執行，成功後重讀清單；[notify] 放成功的提示。 */
private fun passkeyActions(
    services: SyncPasskeyServices,
    prompter: ReauthPrompter,
    task: E2eeTask,
    reload: () -> Unit,
    notify: (StringKey?) -> Unit,
): PasskeyActions {
    fun run(success: StringKey? = null, block: suspend () -> Unit) {
        notify(null)
        task.launch(onSuccess = { reload(); success?.let(notify) }, block = block)
    }
    return PasskeyActions(
        add = {
            run {
                // 帳號已解鎖時，同一次交接也加入 PRF 解鎖。
                val result = services.enrollPasskey().getOrThrow()
                notify(if (result.prfWrapped) StringKey.PASSKEY_ADDED_WITH_UNLOCK else StringKey.PASSKEY_ADDED)
            }
        },
        rename = { passkey, name -> run { services.renamePasskey(passkey.id, name).getOrThrow() } },
        delete = { passkey -> run { prompter.guarded { services.deletePasskey(passkey.id).getOrThrow() } } },
        setPassword = { new, current ->
            run(StringKey.PASSKEY_PASSWORD_CHANGED) {
                // 有目前的密碼就直接改；沒有（只用 Passkey 的帳號）設第一個密碼要近期驗證。
                prompter.takeIf { current == null }?.guarded { services.setPassword(new, null).getOrThrow() }
                    ?: services.setPassword(new, current).getOrThrow()
            }
        },
        removePassword = { run { prompter.guarded { services.removePassword().getOrThrow() } } },
    )
}

@Composable
private fun PasskeyRow(passkey: WirePasskey, onRename: () -> Unit, onDelete: () -> Unit) {
    val strings = LocalShinsouStrings.current
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(passkey.name, style = MaterialTheme.typography.bodyLarge)
            Text(
                passkey.lastUsedAt?.let { strings.text(StringKey.PASSKEY_LAST_USED_X, formatTime(it)) } ?: strings.text(StringKey.PASSKEY_NEVER_USED),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                strings.text(if (passkey.prfCapable) StringKey.PASSKEY_CAN_UNLOCK_ENCRYPTION else StringKey.PASSKEY_CANNOT_UNLOCK_ENCRYPTION),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        IconButton(onClick = onRename) { Icon(Icons.Outlined.Edit, strings.text(StringKey.PASSKEY_RENAME)) }
        IconButton(onClick = onDelete) { Icon(Icons.Outlined.Delete, strings.text(StringKey.PASSKEY_DELETE)) }
    }
}

/** 卡片上各個動作。 */
private class PasskeyActions(
    val add: () -> Unit,
    val rename: (WirePasskey, String) -> Unit,
    val delete: (WirePasskey) -> Unit,
    val setPassword: (new: String, current: String?) -> Unit,
    val removePassword: () -> Unit,
)

@Composable
private fun PasskeyDialogs(dialog: PasskeyDialog?, onClose: () -> Unit, actions: PasskeyActions, addUnlockNote: Boolean) {
    val strings = LocalShinsouStrings.current
    when (dialog) {
        null -> Unit
        PasskeyDialog.Add -> ConfirmDialog(
            title = strings.text(StringKey.PASSKEY_ADD),
            confirm = strings.text(StringKey.PASSKEY_ADD),
            onClose = onClose,
            onConfirm = actions.add,
        ) {
            Text(strings.text(StringKey.PASSKEY_BROWSER_NOTE), style = MaterialTheme.typography.bodyMedium)
            // 加入 PRF 解鎖會把解鎖金鑰經過瀏覽器頁面：先說清楚要信任伺服器當下提供的網頁。
            if (addUnlockNote) Callout(strings.text(StringKey.E2EE_PRF_TRUST_NOTE))
        }
        is PasskeyDialog.Rename -> {
            var name by remember(dialog.passkey.id) { mutableStateOf(dialog.passkey.name) }
            ConfirmDialog(
                title = strings.text(StringKey.PASSKEY_RENAME),
                confirm = strings.save,
                enabled = name.isNotBlank(),
                onClose = onClose,
                onConfirm = { actions.rename(dialog.passkey, name) },
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it.take(MAX_PASSKEY_NAME) },
                    singleLine = true,
                    label = { Text(strings.text(StringKey.PASSKEY_NAME)) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        is PasskeyDialog.Delete -> ConfirmDialog(
            title = strings.text(StringKey.PASSKEY_DELETE),
            confirm = strings.remove,
            onClose = onClose,
            onConfirm = { actions.delete(dialog.passkey) },
        ) { Text(strings.text(StringKey.PASSKEY_DELETE_EXPLAIN_X, dialog.passkey.name), style = MaterialTheme.typography.bodyMedium) }
        PasskeyDialog.RemovePassword -> ConfirmDialog(
            title = strings.text(StringKey.PASSKEY_REMOVE_PASSWORD),
            confirm = strings.remove,
            onClose = onClose,
            onConfirm = actions.removePassword,
        ) { Text(strings.text(StringKey.PASSKEY_REMOVE_PASSWORD_EXPLAIN), style = MaterialTheme.typography.bodyMedium) }
        PasskeyDialog.SetPassword -> PasswordDialog(withCurrent = false, onClose = onClose, onSave = { new, _ -> actions.setPassword(new, null) })
        PasskeyDialog.ChangePassword -> PasswordDialog(withCurrent = true, onClose = onClose, onSave = actions.setPassword)
    }
}

private const val MAX_PASSKEY_NAME = 64

@Composable
private fun PasswordDialog(withCurrent: Boolean, onClose: () -> Unit, onSave: (new: String, current: String?) -> Unit) {
    val strings = LocalShinsouStrings.current
    var current by remember { mutableStateOf("") }
    var new by remember { mutableStateOf("") }
    ConfirmDialog(
        title = strings.text(if (withCurrent) StringKey.PASSKEY_CHANGE_PASSWORD else StringKey.PASSKEY_SET_PASSWORD),
        confirm = strings.save,
        enabled = new.length >= MIN_PASSWORD_LENGTH && (!withCurrent || current.isNotEmpty()),
        onClose = onClose,
        onConfirm = { onSave(new, current.takeIf { withCurrent }) },
    ) {
        if (withCurrent) {
            OutlinedTextField(
                value = current,
                onValueChange = { current = it },
                label = { Text(strings.text(StringKey.PASSKEY_CURRENT_PASSWORD)) },
                visualTransformation = PasswordVisualTransformation(),
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        OutlinedTextField(
            value = new,
            onValueChange = { new = it },
            label = { Text(strings.text(StringKey.PASSKEY_NEW_PASSWORD)) },
            supportingText = { Text(strings.text(StringKey.AT_LEAST_8_CHARACTERS)) },
            visualTransformation = PasswordVisualTransformation(),
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/** 按下確認就關閉對話框並交給卡片的任務執行；進行中與錯誤顯示在卡片上。 */
@Composable
private fun ConfirmDialog(
    title: String,
    confirm: String,
    onClose: () -> Unit,
    onConfirm: () -> Unit,
    enabled: Boolean = true,
    content: @Composable () -> Unit,
) {
    val strings = LocalShinsouStrings.current
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(title) },
        text = { Column(Modifier.dialogBodyScroll(), verticalArrangement = Arrangement.spacedBy(8.dp)) { content() } },
        confirmButton = { TextButton(enabled = enabled, onClick = { onClose(); onConfirm() }) { Text(confirm) } },
        dismissButton = { TextButton(onClick = onClose) { Text(strings.cancel) } },
    )
}
