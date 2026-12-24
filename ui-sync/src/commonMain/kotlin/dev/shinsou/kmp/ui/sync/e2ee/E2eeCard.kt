package dev.shinsou.kmp.ui.sync.e2ee

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.unit.dp
import dev.shinsou.kmp.concurrent.runCatchingCancellable
import dev.shinsou.kmp.sync.v3.SyncEncryption
import dev.shinsou.kmp.sync.v3.e2ee.E2eeManager
import dev.shinsou.kmp.sync.v3.e2ee.E2eeMode
import dev.shinsou.kmp.sync.v3.e2ee.E2eePolicy
import dev.shinsou.kmp.sync.v3.e2ee.E2eeState
import dev.shinsou.kmp.sync.v3.e2ee.E2eeWrapInfo
import dev.shinsou.kmp.ui.i18n.LocalShinsouStrings
import dev.shinsou.kmp.ui.i18n.StringKey
import dev.shinsou.kmp.ui.i18n.text
import dev.shinsou.kmp.ui.sync.SyncCard
import kotlinx.coroutines.delay

/** 卡片開啟時要打開的對話框。 */
private sealed interface E2eeDialog {
    data class Wizard(val purpose: WizardPurpose, val target: E2eeMode? = null, val encryptedStart: EncryptedStart? = null) : E2eeDialog
    data object RecoveryUnlock : E2eeDialog
    data object PassphraseUnlock : E2eeDialog
    data object PasskeyUnlock : E2eeDialog
    data object AddPasskeyUnlock : E2eeDialog
    data class RemovePasskeyUnlock(val wrap: E2eeWrapInfo) : E2eeDialog
    data object Handoff : E2eeDialog
    data class SetPassphrase(val replacing: Boolean) : E2eeDialog
    data object RemovePassphrase : E2eeDialog
    data object RegenerateRecoveryKey : E2eeDialog
    data object Approvals : E2eeDialog
    data object Disclosures : E2eeDialog
    data object Disable : E2eeDialog
    data object Reset : E2eeDialog
}

private const val APPROVAL_POLL_MILLIS = 10_000L

/** More → Sync → 端對端加密：依 [SyncEncryption.e2eeState] 顯示說明、解鎖方式與管理動作（ADR §6.6）。 */
@Composable
internal fun E2eeCard(encryption: SyncEncryption, copySecret: (label: String, text: String) -> Boolean) {
    val strings = LocalShinsouStrings.current
    val manager = encryption.e2ee
    val state by encryption.e2eeState.collectAsState()
    val policy by manager.policy.collectAsState()
    val passkey = LocalE2eePasskeyHooks.current
    val model = cardModel(state, policy, passkeyAvailable = passkey?.supported == true)
    var dialog by remember { mutableStateOf<E2eeDialog?>(null) }
    // 動過 keyring 之後要重新讀 wrap 清單。
    var wrapsTick by remember { mutableIntStateOf(0) }
    var pendingApprovals by remember { mutableIntStateOf(0) }
    val prompter = remember(manager, passkey) { ReauthPrompter(manager, passkey) }

    // 打開頁面就向伺服器確認一次：政策與狀態都可能在別處改過。
    LaunchedEffect(manager) { runCatchingCancellable { manager.refresh() } }
    PollPendingApprovals(manager, active = model is E2eeCardModel.Unlocked) { pendingApprovals = it }

    val transitionTask = rememberE2eeTask()
    val phase by manager.transitionPhase.collectAsState()
    val active by manager.activeTransition.collectAsState()
    val pendingId by manager.pendingTransition.collectAsState()
    val unverified by manager.epochChangeUnverified.collectAsState()
    SyncCard {
        Text(strings.text(StringKey.E2EE_TITLE), style = MaterialTheme.typography.titleMedium)
        // 轉換的提示：精靈或關閉對話框開著時，它們自己畫轉換的進度，卡片上不重複。
        if (dialog == null) {
            TransitionBannerView(transitionBanner(phase, active, pendingId != null), manager, prompter, transitionTask)
        }
        if (unverified) Callout(strings.text(StringKey.E2EE_EPOCH_UNVERIFIED))
        when (model) {
            is E2eeCardModel.Off -> OffBody(model) { dialog = E2eeDialog.Wizard(WizardPurpose.Enable) }
            is E2eeCardModel.SetupRequired -> SetupRequiredBody { dialog = E2eeDialog.Wizard(WizardPurpose.Enable) }
            is E2eeCardModel.Locked -> LockedBody(model, onOpen = { dialog = it }, passkeyHooks = passkey)
            is E2eeCardModel.Unlocked -> UnlockedBody(
                model = model,
                wraps = remember(wrapsTick, model) { manager.wraps() },
                pendingApprovals = pendingApprovals,
                passkeyHooks = passkey,
                onOpen = { dialog = it },
            )
            E2eeCardModel.Unknown -> UnknownBody()
            is E2eeCardModel.Unsupported -> UnsupportedBody(model.reason)
            is E2eeCardModel.DowngradeSuspected -> DowngradeSuspectedBody(manager, model.seen, pendingId != null) {
                dialog = E2eeDialog.Wizard(WizardPurpose.Enable, encryptedStart = it)
            }
        }
    }

    val open = dialog
    if (open != null) {
        E2eeDialogHost(
            open = open,
            encryption = encryption,
            policy = policy,
            passkey = passkey,
            prompter = prompter,
            copySecret = copySecret,
            onClose = { dialog = null },
            onKeyringChanged = { wrapsTick++ },
            onApprovals = { pendingApprovals = it },
        )
    }
    ReauthDialog(prompter)
}

/** 卡片上方的轉換提示（[transitionBanner]）。 */
@Composable
private fun TransitionBannerView(banner: TransitionBanner?, manager: E2eeManager, prompter: ReauthPrompter, task: E2eeTask) {
    when (banner) {
        null -> Unit
        TransitionBanner.Own -> {
            TransitionPanel(manager, prompter, task)
            TaskStatus(task)
        }
        is TransitionBanner.Foreign -> ForeignTransitionNotice(banner.info, task) { task.launch { manager.abortTransition(banner.info.id) } }
        is TransitionBanner.Unattended -> UnattendedTransitionNotice(
            canResume = banner.canResume,
            task = task,
            onResume = { task.launch { prompter.guarded { manager.resumeTransition() } } },
            onAbort = { task.launch { (banner.info?.id ?: manager.pendingTransition.value)?.let { manager.abortTransition(it) } } },
        )
    }
}

/** 已解鎖時定期看有沒有新裝置要求解鎖。 */
@Composable
private fun PollPendingApprovals(manager: E2eeManager, active: Boolean, onCount: (Int) -> Unit) {
    LaunchedEffect(manager, active) {
        while (active) {
            runCatchingCancellable { manager.pendingHandoffs() }.onSuccess { onCount(it.size) }
            delay(APPROVAL_POLL_MILLIS)
        }
        onCount(0)
    }
}

@Composable
private fun WizardHost(
    open: E2eeDialog.Wizard,
    manager: E2eeManager,
    policy: E2eePolicy?,
    currentMode: E2eeMode?,
    prompter: ReauthPrompter,
    copySecret: (label: String, text: String) -> Boolean,
    onDismiss: () -> Unit,
) {
    val options = when (open.purpose) {
        WizardPurpose.Enable -> open.encryptedStart?.let { encryptedStartOptions(it.modes) } ?: enableOptions(policy)
        WizardPurpose.Rotate -> enableOptions(policy).copy(modes = emptyList())
        WizardPurpose.SwitchMode -> E2eeEnableOptions(listOfNotNull(open.target), open.target)
    }
    E2eeWizardDialog(open.purpose, manager, options, currentMode, prompter, copySecret, open.encryptedStart?.seen, onDismiss)
}

@Composable
private fun E2eeDialogHost(
    open: E2eeDialog,
    encryption: SyncEncryption,
    policy: E2eePolicy?,
    passkey: E2eePasskeyHooks?,
    prompter: ReauthPrompter,
    copySecret: (label: String, text: String) -> Boolean,
    onClose: () -> Unit,
    onKeyringChanged: () -> Unit,
    onApprovals: (Int) -> Unit,
) {
    val manager = encryption.e2ee
    val state by encryption.e2eeState.collectAsState()
    when (open) {
        is E2eeDialog.Wizard -> WizardHost(open, manager, policy, (state as? E2eeState.Unlocked)?.mode, prompter, copySecret) {
            onClose()
            onKeyringChanged()
        }
        E2eeDialog.RecoveryUnlock -> RecoveryKeyUnlockDialog(manager, onClose)
        E2eeDialog.PassphraseUnlock -> PassphraseUnlockDialog(manager, onClose)
        E2eeDialog.PasskeyUnlock, E2eeDialog.AddPasskeyUnlock, is E2eeDialog.RemovePasskeyUnlock ->
            PasskeyDialogHost(open, manager, passkey, prompter, onKeyringChanged, onClose)
        E2eeDialog.Handoff -> HandoffRequestDialog(manager, onClose)
        is E2eeDialog.SetPassphrase -> SetPassphraseDialog(manager, prompter, open.replacing, onChanged = onKeyringChanged, onDismiss = onClose)
        E2eeDialog.RemovePassphrase -> RemovePassphraseDialog(manager, prompter, onChanged = onKeyringChanged, onDismiss = onClose)
        E2eeDialog.RegenerateRecoveryKey -> RegenerateRecoveryKeyDialog(manager, prompter, copySecret, onChanged = onKeyringChanged, onDismiss = onClose)
        E2eeDialog.Approvals -> HandoffApprovalsDialog(manager, onChanged = onApprovals, onDismiss = onClose)
        E2eeDialog.Disclosures -> DisclosuresDialog(manager, onClose)
        E2eeDialog.Disable -> DisableDialog(manager, prompter, onClose)
        E2eeDialog.Reset -> ResetDialog(manager, prompter, onClose)
    }
}

/** Passkey 解鎖相關的三個對話框（沒有 Passkey 元件的平台不會打開它們）。 */
@Composable
private fun PasskeyDialogHost(
    open: E2eeDialog,
    manager: E2eeManager,
    passkey: E2eePasskeyHooks?,
    prompter: ReauthPrompter,
    onKeyringChanged: () -> Unit,
    onClose: () -> Unit,
) {
    when {
        open is E2eeDialog.RemovePasskeyUnlock -> RemovePasskeyUnlockDialog(manager, prompter, open.wrap, onChanged = onKeyringChanged, onDismiss = onClose)
        passkey == null -> Unit
        open == E2eeDialog.AddPasskeyUnlock -> AddPasskeyUnlockDialog(manager, passkey, prompter, onChanged = onKeyringChanged, onDismiss = onClose)
        else -> PasskeyUnlockDialog(manager, passkey, onClose)
    }
}

@Composable
private fun Hint(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun OffBody(model: E2eeCardModel.Off, onEnable: () -> Unit) {
    val strings = LocalShinsouStrings.current
    Text(strings.text(StringKey.E2EE_OFF_SUMMARY), style = MaterialTheme.typography.bodyMedium)
    Text(strings.text(StringKey.E2EE_OFF_PROTECTS), style = MaterialTheme.typography.bodyMedium)
    Hint(strings.text(StringKey.E2EE_BLINDED_NOTE))
    Hint(strings.text(StringKey.E2EE_METADATA_NOTE))
    if (model.canEnable) {
        Button(onClick = onEnable) { Text(strings.text(StringKey.E2EE_TURN_ON)) }
    } else {
        Callout(strings.text(StringKey.E2EE_DISABLED_BY_SERVER))
    }
}

@Composable
private fun SetupRequiredBody(onSetup: () -> Unit) {
    val strings = LocalShinsouStrings.current
    Callout(
        strings.text(StringKey.E2EE_SETUP_REQUIRED_BODY),
        danger = true,
        title = strings.text(StringKey.E2EE_SETUP_REQUIRED_TITLE),
    )
    Hint(strings.text(StringKey.E2EE_METADATA_NOTE))
    Button(onClick = onSetup) { Text(strings.text(StringKey.E2EE_SET_UP_NOW)) }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LockedBody(model: E2eeCardModel.Locked, onOpen: (E2eeDialog) -> Unit, passkeyHooks: E2eePasskeyHooks?) {
    val strings = LocalShinsouStrings.current
    Callout(
        strings.text(StringKey.E2EE_LOCKED_BODY_X_X, modeLabel(strings, model.mode), model.epoch),
        danger = false,
        title = strings.text(StringKey.E2EE_LOCKED_TITLE),
    )
    Text(strings.text(StringKey.E2EE_UNLOCK_OPTIONS), style = MaterialTheme.typography.titleSmall)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Button(onClick = { onOpen(E2eeDialog.RecoveryUnlock) }) { Text(strings.text(StringKey.E2EE_UNLOCK_WITH_RECOVERY_KEY)) }
        if (model.unlocks.passphrase) {
            OutlinedButton(onClick = { onOpen(E2eeDialog.PassphraseUnlock) }) { Text(strings.text(StringKey.E2EE_UNLOCK_WITH_PASSPHRASE)) }
        }
        if (model.unlocks.passkey && passkeyHooks != null) {
            OutlinedButton(onClick = { onOpen(E2eeDialog.PasskeyUnlock) }) { Text(strings.text(StringKey.E2EE_UNLOCK_WITH_PASSKEY)) }
        }
        OutlinedButton(onClick = { onOpen(E2eeDialog.Handoff) }) { Text(strings.text(StringKey.E2EE_TRANSFER_FROM_ANOTHER_DEVICE)) }
    }
    Hint(strings.text(StringKey.E2EE_LOCKED_LIBRARY_NOTE))
    TextButton(onClick = { onOpen(E2eeDialog.Reset) }) {
        Text(strings.text(StringKey.E2EE_LOST_EVERYTHING), color = MaterialTheme.colorScheme.error)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun UnlockedBody(
    model: E2eeCardModel.Unlocked,
    wraps: List<E2eeWrapInfo>,
    pendingApprovals: Int,
    passkeyHooks: E2eePasskeyHooks?,
    onOpen: (E2eeDialog) -> Unit,
) {
    val strings = LocalShinsouStrings.current
    InfoLine(strings.text(StringKey.E2EE_LEVEL), modeLabel(strings, model.mode))
    Hint(modeDescription(strings, model.mode))
    InfoLine(strings.text(StringKey.E2EE_KEY_EPOCH), model.epoch.toString())

    if (pendingApprovals > 0) {
        Callout(
            strings.text(StringKey.E2EE_DEVICE_REQUESTS_PENDING_X, pendingApprovals),
            title = strings.text(StringKey.E2EE_DEVICE_REQUESTS),
        )
        Button(onClick = { onOpen(E2eeDialog.Approvals) }) { Text(strings.text(StringKey.E2EE_REVIEW_REQUESTS)) }
    }

    HorizontalDivider()
    Text(strings.text(StringKey.E2EE_UNLOCK_METHODS), style = MaterialTheme.typography.titleSmall)
    sortedWraps(wraps).forEach { wrap ->
        WrapRow(wrap, onRemove = if (wrapKind(wrap) == WrapKind.Passkey) ({ onOpen(E2eeDialog.RemovePasskeyUnlock(wrap)) }) else null)
    }
    if (wraps.isEmpty()) Hint(strings.text(StringKey.E2EE_NO_UNLOCK_METHODS))
    val hasPassphrase = hasWrap(wraps, WrapKind.Passphrase)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        OutlinedButton(onClick = { onOpen(E2eeDialog.SetPassphrase(replacing = hasPassphrase)) }) {
            Text(strings.text(if (hasPassphrase) StringKey.E2EE_CHANGE_PASSPHRASE else StringKey.E2EE_SET_PASSPHRASE))
        }
        if (hasPassphrase) {
            OutlinedButton(onClick = { onOpen(E2eeDialog.RemovePassphrase) }) { Text(strings.text(StringKey.E2EE_REMOVE_PASSPHRASE)) }
        }
        if (passkeyHooks?.supported == true) {
            OutlinedButton(onClick = { onOpen(E2eeDialog.AddPasskeyUnlock) }) { Text(strings.text(StringKey.PASSKEY_ADD_UNLOCK)) }
        }
        OutlinedButton(onClick = { onOpen(E2eeDialog.RegenerateRecoveryKey) }) { Text(strings.text(StringKey.E2EE_REGENERATE_RECOVERY_KEY)) }
        OutlinedButton(onClick = { onOpen(E2eeDialog.Approvals) }) { Text(strings.text(StringKey.E2EE_DEVICE_REQUESTS)) }
    }
    Hint(strings.text(StringKey.E2EE_PRF_TRUST_NOTE))

    HorizontalDivider()
    Text(strings.text(StringKey.E2EE_ADVANCED), style = MaterialTheme.typography.titleSmall)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        model.switchTargets.forEach { target ->
            OutlinedButton(onClick = { onOpen(E2eeDialog.Wizard(WizardPurpose.SwitchMode, target)) }) {
                Text(strings.text(StringKey.E2EE_SWITCH_TO_X, modeLabel(strings, target)))
            }
        }
        OutlinedButton(onClick = { onOpen(E2eeDialog.Wizard(WizardPurpose.Rotate)) }) { Text(strings.text(StringKey.E2EE_ROTATE_KEY)) }
        if (model.mode == E2eeMode.Blinded) {
            OutlinedButton(onClick = { onOpen(E2eeDialog.Disclosures) }) { Text(strings.text(StringKey.E2EE_DISCLOSURES)) }
        }
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (model.canDisable) {
            TextButton(onClick = { onOpen(E2eeDialog.Disable) }) {
                Text(strings.text(StringKey.E2EE_TURN_OFF), color = MaterialTheme.colorScheme.error)
            }
        } else {
            Hint(strings.text(StringKey.E2EE_REQUIRED_BY_SERVER_CANNOT_TURN_OFF))
        }
        TextButton(onClick = { onOpen(E2eeDialog.Reset) }) {
            Text(strings.text(StringKey.E2EE_RESET), color = MaterialTheme.colorScheme.error)
        }
    }
}

@Composable
private fun UnknownBody() {
    val strings = LocalShinsouStrings.current
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
        Text(strings.text(StringKey.E2EE_STATE_UNKNOWN), style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun UnsupportedBody(reason: String) {
    val strings = LocalShinsouStrings.current
    Callout(
        strings.text(StringKey.E2EE_UNSUPPORTED_BODY),
        title = strings.text(StringKey.E2EE_UNSUPPORTED_TITLE),
    )
    Hint(strings.text(StringKey.E2EE_UNSUPPORTED_REASON_X, reason))
    Hint(strings.text(StringKey.E2EE_UNSUPPORTED_ELSEWHERE))
}

/** 「直接啟用加密」：暫停狀態與可選的等級。 */
private data class EncryptedStart(val seen: E2eeState.DowngradeSuspected, val modes: Set<E2eeMode>)

/**
 * 主要動作是維持暫停；接受較弱的保護是次要動作，而且要再確認一次。可以直接為這個帳號啟用加密時（[E2eeManager.encryptedStartModes]），
 * 那才是主要動作（仍維持暫停直到新金鑰採用）。
 */
@Composable
private fun DowngradeSuspectedBody(
    manager: E2eeManager,
    seen: E2eeState.DowngradeSuspected,
    changePending: Boolean,
    onEncrypt: (EncryptedStart) -> Unit,
) {
    val strings = LocalShinsouStrings.current
    val task = rememberE2eeTask()
    var kept by remember(seen) { mutableStateOf(false) }
    // 綁定使用者打開確認框時看到的狀態：之後變了，確認會被拒絕。
    var confirming by remember { mutableStateOf<E2eeState.DowngradeSuspected?>(null) }
    DowngradeCallout(seen)
    var modes by remember(seen) { mutableStateOf(emptySet<E2eeMode>()) }
    LaunchedEffect(manager, seen) { runCatchingCancellable { manager.encryptedStartModes(seen) }.onSuccess { modes = it } }
    // A change this device already started is finished or dropped from the notice above, not started again.
    val canEncrypt = modes.isNotEmpty() && !changePending
    if (canEncrypt) {
        Button(onClick = { onEncrypt(EncryptedStart(seen, modes)) }) { Text(strings.text(StringKey.E2EE_OTHER_ACCOUNT_ENCRYPT)) }
        OutlinedButton(onClick = { kept = true }) { Text(strings.text(StringKey.E2EE_DOWNGRADE_KEEP)) }
    } else {
        Button(onClick = { kept = true }) { Text(strings.text(StringKey.E2EE_DOWNGRADE_KEEP)) }
    }
    if (kept) Hint(strings.text(StringKey.E2EE_DOWNGRADE_KEPT))
    TextButton(enabled = !task.busy, onClick = { confirming = seen }) {
        val accept = when {
            canEncrypt -> StringKey.E2EE_OTHER_ACCOUNT_PLAIN
            seen.fromOtherAccount -> StringKey.E2EE_OTHER_ACCOUNT_ACCEPT
            else -> StringKey.E2EE_DOWNGRADE_ACCEPT
        }
        Text(strings.text(accept), color = MaterialTheme.colorScheme.error)
    }
    TaskStatus(task)
    confirming?.let { shown ->
        ConfirmDowngradeDialog(
            shown,
            onDismiss = { confirming = null },
            onConfirm = {
                confirming = null
                task.launch { manager.confirmDowngrade(shown) }
            },
        )
    }
}

/** 發生了什麼：自己帳號的降級，或沿用了同伺服器其他帳號的保護。 */
@Composable
private fun DowngradeCallout(seen: E2eeState.DowngradeSuspected) {
    val strings = LocalShinsouStrings.current
    val recorded = modeLabel(strings, seen.recorded)
    val reported = seen.reported?.let { modeLabel(strings, it) } ?: strings.text(StringKey.E2EE_DOWNGRADE_NONE)
    Callout(
        when {
            !seen.fromOtherAccount -> strings.text(StringKey.E2EE_DOWNGRADE_BODY_X_X, recorded, reported)
            seen.reported == null -> strings.text(StringKey.E2EE_OTHER_ACCOUNT_BODY)
            else -> strings.text(StringKey.E2EE_OTHER_ACCOUNT_WEAKER_BODY_X_X, recorded, reported)
        },
        danger = true,
        title = strings.text(if (seen.fromOtherAccount) StringKey.E2EE_OTHER_ACCOUNT_TITLE else StringKey.E2EE_DOWNGRADE_TITLE),
    )
}

@Composable
private fun ConfirmDowngradeDialog(shown: E2eeState.DowngradeSuspected, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    val strings = LocalShinsouStrings.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(strings.text(StringKey.E2EE_DOWNGRADE_CONFIRM_TITLE)) },
        text = {
            val body = if (shown.fromOtherAccount) StringKey.E2EE_OTHER_ACCOUNT_CONFIRM_BODY_X else StringKey.E2EE_DOWNGRADE_CONFIRM_BODY_X
            Text(strings.text(body, shown.reported?.let { modeLabel(strings, it) } ?: strings.text(StringKey.E2EE_DOWNGRADE_NONE)))
        },
        confirmButton = {
            TextButton(onClick = onConfirm) { Text(strings.text(StringKey.E2EE_DOWNGRADE_CONFIRM), color = MaterialTheme.colorScheme.error) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(strings.cancel) } },
    )
}

@Composable
private fun InfoLine(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Text(value, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun WrapRow(wrap: E2eeWrapInfo, onRemove: (() -> Unit)?) {
    val strings = LocalShinsouStrings.current
    val name = when (wrapKind(wrap)) {
        WrapKind.Recovery -> strings.text(StringKey.E2EE_WRAP_RECOVERY)
        WrapKind.Passphrase -> strings.text(StringKey.E2EE_PASSPHRASE)
        WrapKind.Passkey -> strings.text(StringKey.E2EE_WRAP_PASSKEY_X, wrap.label?.takeIf { it.isNotBlank() } ?: wrap.id.take(WRAP_ID_PREVIEW))
        WrapKind.Other -> wrap.type
    }
    // createdAt 是 ISO 8601；只顯示日期。
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(name, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Text(wrap.createdAt.take(ISO_DATE_LENGTH), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (onRemove != null) TextButton(onClick = onRemove) { Text(strings.remove) }
    }
}

private const val ISO_DATE_LENGTH = 10
private const val WRAP_ID_PREVIEW = 6
