package dev.shinsou.kmp.ui.sync.e2ee

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import dev.shinsou.kmp.sync.v3.e2ee.E2eeEnrollment
import dev.shinsou.kmp.sync.v3.e2ee.E2eeManager
import dev.shinsou.kmp.sync.v3.e2ee.E2eeMode
import dev.shinsou.kmp.sync.v3.e2ee.E2eeState
import dev.shinsou.kmp.sync.v3.e2ee.E2eeTransitionPhase
import dev.shinsou.kmp.ui.i18n.LocalShinsouStrings
import dev.shinsou.kmp.ui.i18n.StringKey
import dev.shinsou.kmp.ui.i18n.text

/**
 * 啟用、輪替與切換模式的精靈（ADR §5.6）：選加密等級與選用密語，備妥金鑰，
 * 顯示復原金鑰並抽驗兩組，最後才對伺服器提交並推送密文。
 * [options] 的 modes 已排除不允許（政策）與不需要（切換時的目前等級）的選項。
 */
@Composable
internal fun E2eeWizardDialog(
    purpose: WizardPurpose,
    manager: E2eeManager,
    options: E2eeEnableOptions,
    currentMode: E2eeMode?,
    prompter: ReauthPrompter,
    copySecret: (label: String, text: String) -> Boolean,
    encryptedStart: E2eeState.DowngradeSuspected?,
    onDismiss: () -> Unit,
) {
    val task = rememberE2eeTask()
    val wizard = remember { WizardState(if (purpose == WizardPurpose.Rotate) currentMode else options.default, encryptedStart) }
    // 上一次留下的結果（完成、中止）先清掉，不然一打開就直接跳到完成畫面。
    remember(manager) { manager.dismissTransitionResult() }
    val phase by manager.transitionPhase.collectAsState()
    // 轉換完成（包括使用者在決定畫面同意省略之後才完成的）：進入完成畫面。
    LaunchedEffect(phase) { if (phase is E2eeTransitionPhase.Finalized) wizard.step = WizardStep.Done }
    // 還沒完成就離開：清掉記憶體中的新金鑰（轉換自己的 pending 金鑰在安全儲存裡，之後可以繼續或放棄）。
    DisposableEffect(Unit) { onDispose { if (wizard.step != WizardStep.Done) wizard.enrollment?.discard() } }

    AlertDialog(
        onDismissRequest = { if (!task.busy) onDismiss() },
        title = { Text(wizardTitle(purpose)) },
        text = {
            Column(
                Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                WizardBody(purpose, options, wizard, copySecret, task, manager, prompter, onDismiss)
            }
        },
        confirmButton = { WizardConfirmButton(wizard, manager, prompter, task, onDismiss) },
        dismissButton = {
            if (wizard.step != WizardStep.Done) {
                TextButton(enabled = !task.busy, onClick = onDismiss) { Text(LocalShinsouStrings.current.cancel) }
            }
        },
    )
}

/** 精靈的畫面狀態：目前步驟與使用者的輸入。 */
@Stable
internal class WizardState(
    initialMode: E2eeMode?,
    /** 「直接啟用加密」：草稿從這個暫停狀態準備（null：一般的精靈）。 */
    val encryptedStart: E2eeState.DowngradeSuspected? = null,
) {
    var step by mutableStateOf(WizardStep.Configure)
    var mode by mutableStateOf(initialMode)
    var passphrase by mutableStateOf("")
    var confirm by mutableStateOf("")
    var enrollment by mutableStateOf<E2eeEnrollment?>(null)
    var written by mutableStateOf(false)
    var indexes by mutableStateOf<List<Int>>(emptyList())
    val answers = mutableStateListOf("", "")

    val issue: PassphraseIssue? get() = passphraseIssue(passphrase, confirm)
    val groups: List<String> get() = enrollment?.recoveryKey?.let(::recoveryKeyGroups).orEmpty()

    /** 抄寫確認之後進入抽驗。 */
    fun startDrill() {
        indexes = drillIndexes(groups.size)
        answers.fill("")
        step = WizardStep.Drill
    }
}

@Composable
private fun WizardBody(
    purpose: WizardPurpose,
    options: E2eeEnableOptions,
    wizard: WizardState,
    copySecret: (label: String, text: String) -> Boolean,
    task: E2eeTask,
    manager: E2eeManager,
    prompter: ReauthPrompter,
    onDismiss: () -> Unit,
) {
    val strings = LocalShinsouStrings.current
    when (wizard.step) {
        WizardStep.Configure -> ConfigureStep(
            purpose = purpose,
            options = options,
            mode = wizard.mode,
            onMode = { wizard.mode = it },
            passphrase = wizard.passphrase,
            confirm = wizard.confirm,
            onPassphrase = { wizard.passphrase = it },
            onConfirm = { wizard.confirm = it },
            issue = wizard.issue,
            enabled = !task.busy,
        )
        WizardStep.Recovery -> RecoveryKeyPanel(
            key = wizard.enrollment?.recoveryKey.orEmpty(),
            copySecret = copySecret,
            written = wizard.written,
            onWritten = { wizard.written = it },
        )
        WizardStep.Drill -> DrillStep(wizard.groups, wizard.indexes, wizard.answers, enabled = !task.busy)
        WizardStep.Transition -> {
            if (task.busy) Text(strings.text(StringKey.E2EE_WIZARD_UPLOADING), style = MaterialTheme.typography.bodySmall)
            TransitionPanel(manager, prompter, task, onFinished = onDismiss)
        }
        WizardStep.Done -> {
            Text(strings.text(StringKey.E2EE_WIZARD_DONE), style = MaterialTheme.typography.bodyMedium)
            TransitionPanel(manager, prompter, task, showDismiss = false)
        }
    }
    TaskStatus(task)
}

@Composable
private fun WizardConfirmButton(
    wizard: WizardState,
    manager: E2eeManager,
    prompter: ReauthPrompter,
    task: E2eeTask,
    onDismiss: () -> Unit,
) {
    val strings = LocalShinsouStrings.current
    when (wizard.step) {
        WizardStep.Configure -> TextButton(
            enabled = !task.busy && wizard.mode != null && wizard.issue == null,
            onClick = {
                val chosen = wizard.mode ?: return@TextButton
                task.launch(onSuccess = { wizard.step = WizardStep.Recovery }) {
                    wizard.enrollment?.discard()
                    val passphrase = wizard.passphrase.ifEmpty { null }
                    val start = wizard.encryptedStart
                    wizard.enrollment =
                        if (start == null) manager.prepareTransition(chosen, passphrase) else manager.prepareEncryptedStart(start, chosen, passphrase)
                }
            },
        ) { Text(strings.text(StringKey.NEXT)) }
        WizardStep.Recovery -> TextButton(enabled = wizard.written, onClick = wizard::startDrill) { Text(strings.text(StringKey.NEXT)) }
        WizardStep.Drill -> TextButton(
            enabled = !task.busy && drillPasses(wizard.groups, wizard.indexes, wizard.answers.toList()),
            onClick = {
                val pending = wizard.enrollment ?: return@TextButton
                task.launch {
                    wizard.step = WizardStep.Transition
                    var started = false
                    try {
                        // 開始需要近期驗證；之後暫存、提交、採用新金鑰一路做到停下來（完成、需要決定、暫停或中止）。
                        prompter.guarded { manager.startTransition(pending) }
                        started = true
                    } finally {
                        // 沒開始成：回到抽驗，錯誤顯示在下方，可以再按一次。
                        if (!started) wizard.step = WizardStep.Drill
                    }
                }
            },
        ) { Text(strings.text(StringKey.E2EE_WIZARD_ENCRYPT_NOW)) }
        // 暫存中：沒有確認按鈕。進度、需要使用者決定的內容與暫停都在內容裡處理。
        WizardStep.Transition -> Unit
        WizardStep.Done -> TextButton(onClick = { manager.dismissTransitionResult(); onDismiss() }) { Text(strings.done) }
    }
}

@Composable
private fun wizardTitle(purpose: WizardPurpose): String {
    val strings = LocalShinsouStrings.current
    return strings.text(
        when (purpose) {
            WizardPurpose.Enable -> StringKey.E2EE_TURN_ON
            WizardPurpose.Rotate -> StringKey.E2EE_ROTATE_KEY
            WizardPurpose.SwitchMode -> StringKey.E2EE_SWITCH_LEVEL
        },
    )
}

@Composable
private fun ConfigureStep(
    purpose: WizardPurpose,
    options: E2eeEnableOptions,
    mode: E2eeMode?,
    onMode: (E2eeMode) -> Unit,
    passphrase: String,
    confirm: String,
    onPassphrase: (String) -> Unit,
    onConfirm: (String) -> Unit,
    issue: PassphraseIssue?,
    enabled: Boolean,
) {
    val strings = LocalShinsouStrings.current
    when (purpose) {
        WizardPurpose.Enable -> Text(strings.text(StringKey.E2EE_WIZARD_INTRO), style = MaterialTheme.typography.bodyMedium)
        WizardPurpose.Rotate -> Callout(strings.text(StringKey.E2EE_ROTATE_WARNING), danger = true)
        WizardPurpose.SwitchMode -> Callout(strings.text(StringKey.E2EE_SWITCH_WARNING))
    }
    if (purpose == WizardPurpose.SwitchMode) {
        mode?.let { target ->
            Text(strings.text(StringKey.E2EE_SWITCH_TO_X, modeLabel(strings, target)), style = MaterialTheme.typography.titleSmall)
            Text(modeDescription(strings, target), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    } else if (purpose == WizardPurpose.Enable) {
        if (options.forced) {
            options.modes.firstOrNull()?.let { forced ->
                Callout(
                    modeLabel(strings, forced) + "\n" + modeDescription(strings, forced),
                    title = strings.text(StringKey.E2EE_REQUIRED_BY_SERVER),
                )
            }
        } else {
            Text(strings.text(StringKey.E2EE_CHOOSE_LEVEL), style = MaterialTheme.typography.titleSmall)
            options.modes.forEach { candidate ->
                Row(
                    Modifier.fillMaxWidth().selectable(selected = mode == candidate, enabled = enabled, role = Role.RadioButton) { onMode(candidate) },
                    verticalAlignment = Alignment.Top,
                ) {
                    RadioButton(selected = mode == candidate, onClick = null, enabled = enabled, modifier = Modifier.padding(top = 2.dp, end = 8.dp))
                    Column {
                        Text(
                            modeLabel(strings, candidate) + if (candidate == options.default) " · " + strings.text(StringKey.E2EE_RECOMMENDED) else "",
                            style = MaterialTheme.typography.bodyLarge,
                        )
                        Text(
                            modeDescription(strings, candidate),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
    Text(strings.text(StringKey.E2EE_PASSPHRASE_OPTIONAL), style = MaterialTheme.typography.titleSmall)
    Text(
        strings.text(StringKey.E2EE_PASSPHRASE_EXPLAIN),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    PassphraseFields(passphrase, confirm, onPassphrase, onConfirm, issue, enabled)
}

/** 密語與確認欄，附強度提示與錯誤（太短、兩次不一致）。 */
@Composable
internal fun PassphraseFields(
    passphrase: String,
    confirm: String,
    onPassphrase: (String) -> Unit,
    onConfirm: (String) -> Unit,
    issue: PassphraseIssue?,
    enabled: Boolean = true,
) {
    val strings = LocalShinsouStrings.current
    OutlinedTextField(
        value = passphrase,
        onValueChange = onPassphrase,
        label = { Text(strings.text(StringKey.E2EE_PASSPHRASE)) },
        visualTransformation = PasswordVisualTransformation(),
        singleLine = true,
        enabled = enabled,
        isError = issue == PassphraseIssue.TooShort,
        supportingText = {
            if (passphrase.isEmpty()) {
                Text(strings.text(StringKey.E2EE_PASSPHRASE_MIN_LENGTH, PASSPHRASE_MIN_LENGTH))
            } else {
                Text(
                    when {
                        issue == PassphraseIssue.TooShort -> strings.text(StringKey.E2EE_PASSPHRASE_MIN_LENGTH, PASSPHRASE_MIN_LENGTH)
                        else -> strengthLabel(passphraseStrength(passphrase))
                    },
                )
            }
        },
        modifier = Modifier.fillMaxWidth(),
    )
    if (passphrase.isNotEmpty()) {
        OutlinedTextField(
            value = confirm,
            onValueChange = onConfirm,
            label = { Text(strings.text(StringKey.E2EE_PASSPHRASE_CONFIRM)) },
            visualTransformation = PasswordVisualTransformation(),
            singleLine = true,
            enabled = enabled,
            isError = issue == PassphraseIssue.Mismatch,
            supportingText = if (issue == PassphraseIssue.Mismatch) {
                { Text(strings.text(StringKey.E2EE_PASSPHRASE_MISMATCH)) }
            } else {
                null
            },
            modifier = Modifier.fillMaxWidth(),
        )
        Text(strings.text(StringKey.E2EE_PASSPHRASE_CANNOT_BE_RESET), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun strengthLabel(strength: PassphraseStrength): String {
    val strings = LocalShinsouStrings.current
    return strings.text(
        when (strength) {
            PassphraseStrength.Weak -> StringKey.E2EE_STRENGTH_WEAK
            PassphraseStrength.Fair -> StringKey.E2EE_STRENGTH_FAIR
            PassphraseStrength.Strong -> StringKey.E2EE_STRENGTH_STRONG
        },
    )
}

/** 復原金鑰分組顯示、複製，以及「我已抄寫」的確認（精靈與重新產生共用）。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RecoveryKeyPanel(
    key: String,
    copySecret: (label: String, text: String) -> Boolean,
    written: Boolean,
    onWritten: (Boolean) -> Unit,
) {
    val strings = LocalShinsouStrings.current
    var copied by remember(key) { mutableStateOf<Boolean?>(null) }
    Text(strings.text(StringKey.E2EE_RECOVERY_KEY_TITLE), style = MaterialTheme.typography.titleSmall)
    Text(strings.text(StringKey.E2EE_RECOVERY_KEY_EXPLAIN), style = MaterialTheme.typography.bodyMedium)
    Surface(shape = RoundedCornerShape(8.dp), color = MaterialTheme.colorScheme.surfaceContainerHighest, modifier = Modifier.fillMaxWidth()) {
        FlowRow(
            Modifier.padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            recoveryKeyGroups(key).forEach { group ->
                Text(group, style = MaterialTheme.typography.titleMedium, fontFamily = FontFamily.Monospace)
            }
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = { copied = copySecret(strings.text(StringKey.E2EE_RECOVERY_KEY_TITLE), key) }) {
            Text(strings.text(StringKey.E2EE_COPY))
        }
        when (copied) {
            true -> Text(strings.text(StringKey.E2EE_COPIED), style = MaterialTheme.typography.bodySmall)
            false -> Text(strings.text(StringKey.E2EE_COPY_FAILED), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            null -> Unit
        }
    }
    LabeledCheckbox(written, onWritten, strings.text(StringKey.E2EE_I_WROTE_IT_DOWN))
}

@Composable
internal fun DrillStep(groups: List<String>, indexes: List<Int>, answers: MutableList<String>, enabled: Boolean) {
    val strings = LocalShinsouStrings.current
    Text(strings.text(StringKey.E2EE_DRILL_TITLE), style = MaterialTheme.typography.titleSmall)
    Text(strings.text(StringKey.E2EE_DRILL_EXPLAIN), style = MaterialTheme.typography.bodyMedium)
    indexes.forEachIndexed { i, groupIndex ->
        OutlinedTextField(
            value = answers.getOrElse(i) { "" },
            onValueChange = { answers[i] = it },
            label = { Text(strings.text(StringKey.E2EE_DRILL_GROUP_X, groupIndex + 1)) },
            singleLine = true,
            enabled = enabled,
            isError = answers[i].isNotEmpty() && normalizeGroup(answers[i]).length >= groups.getOrElse(groupIndex) { "" }.length &&
                normalizeGroup(answers[i]) != normalizeGroup(groups.getOrElse(groupIndex) { "" }),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}
