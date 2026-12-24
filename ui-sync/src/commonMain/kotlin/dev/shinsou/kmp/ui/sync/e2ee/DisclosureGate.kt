package dev.shinsou.kmp.ui.sync.e2ee

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.shinsou.kmp.concurrent.runCatchingCancellable
import dev.shinsou.kmp.sync.v3.SyncApiException
import dev.shinsou.kmp.sync.v3.SyncEncryption
import dev.shinsou.kmp.sync.v3.e2ee.DisclosureRequiredException
import dev.shinsou.kmp.sync.v3.e2ee.E2eeManager
import dev.shinsou.kmp.sync.v3.e2ee.E2eePolicy
import dev.shinsou.kmp.sync.v3.e2ee.E2eeState
import dev.shinsou.kmp.ui.i18n.LocalShinsouStrings
import dev.shinsou.kmp.ui.i18n.StringKey
import dev.shinsou.kmp.ui.i18n.text
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** 使用者在揭露確認框裡的決定。 */
internal data class DisclosureDecision(val confirmed: Boolean, val dontAskAgain: Boolean)

/**
 * 盲化帳號分享或評論前，引擎會以 [DisclosureRequiredException] 擋下（ADR §5.7）。
 * [run] 先照原樣執行；被擋就跳出確認框，使用者同意後以 `confirmDisclosure = true` 重試，
 * 勾了「不再詢問」就存成這台裝置的偏好（之後引擎直接揭露，不再丟例外）。
 * 確認框本身由 [DisclosureDialog] 畫出。
 */
@Stable
internal class DisclosureGate(private val encryption: SyncEncryption?) {
    var pending by mutableStateOf<Pair<String, CompletableDeferred<DisclosureDecision>>?>(null)
        private set

    /** [title] 是作品名稱，顯示在確認框裡。使用者拒絕時回傳原本那個 [DisclosureRequiredException] 失敗。 */
    suspend fun <T> run(title: String, operation: suspend (confirmDisclosure: Boolean, stamp: Long?) -> Result<T>): Result<T> {
        // The sign-in the question is about: if another account signs in while the dialog is open, nothing is disclosed, remembered or sent for it.
        val manager = encryption?.e2ee
        val stamp = manager?.signInStamp()
        val first = operation(false, stamp)
        if (first.exceptionOrNull() !is DisclosureRequiredException) return first
        val answer = ask(title)
        return when {
            !answer.confirmed -> first
            manager != null && manager.signInStamp() != stamp ->
                Result.failure(SyncApiException(UNAUTHORIZED, "unauthorized", "The sign-in changed while the question was open"))
            else -> remembered(manager, stamp, answer).fold({ operation(true, stamp) }, { Result.failure(it) })
        }
    }

    /** "Do not ask again": written for the sign-in the question was asked under, and only while it is still the current one. */
    private suspend fun remembered(manager: E2eeManager?, stamp: Long?, answer: DisclosureDecision): Result<Unit> =
        if (answer.dontAskAgain && manager != null && stamp != null) {
            runCatchingCancellable { manager.setDisclosureAutoConfirm(true, stamp) }
        } else {
            Result.success(Unit)
        }

    private suspend fun ask(title: String): DisclosureDecision {
        val decision = CompletableDeferred<DisclosureDecision>()
        pending = title to decision
        try {
            return decision.await()
        } finally {
            pending = null
        }
    }
}

@Composable
internal fun rememberDisclosureGate(sync: Any?): DisclosureGate {
    val encryption = sync as? SyncEncryption
    return remember(encryption) { DisclosureGate(encryption) }
}

@Composable
internal fun DisclosureDialog(gate: DisclosureGate) {
    val strings = LocalShinsouStrings.current
    val (title, decision) = gate.pending ?: return
    var dontAsk by remember(decision) { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = { decision.complete(DisclosureDecision(confirmed = false, dontAskAgain = false)) },
        title = { Text(strings.text(StringKey.E2EE_DISCLOSE_TITLE)) },
        text = {
            Column(Modifier.dialogBodyScroll(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(strings.text(StringKey.E2EE_DISCLOSE_BODY_X, title), style = MaterialTheme.typography.bodyMedium)
                Text(
                    strings.text(StringKey.E2EE_DISCLOSE_WITHDRAW_NOTE),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                LabeledCheckbox(dontAsk, { dontAsk = it }, strings.text(StringKey.E2EE_DONT_ASK_AGAIN))
            }
        },
        confirmButton = {
            TextButton(onClick = { decision.complete(DisclosureDecision(confirmed = true, dontAskAgain = dontAsk)) }) {
                Text(strings.text(StringKey.E2EE_DISCLOSE_AND_CONTINUE))
            }
        },
        dismissButton = {
            TextButton(onClick = { decision.complete(DisclosureDecision(confirmed = false, dontAskAgain = false)) }) { Text(strings.cancel) }
        },
    )
}

private val NO_ENCRYPTION_STATE: StateFlow<E2eeState> = MutableStateFlow(E2eeState.Off)
private val NO_POLICY: StateFlow<E2eePolicy?> = MutableStateFlow(null)

/** 這個帳號在這個實例上不能分享或評論（盲化加密且 `social=disabled`）；不是加密帳號時恆為 false。 */
@Composable
internal fun rememberSocialDisabled(sync: Any?): Boolean {
    val encryption = sync as? SyncEncryption
    val state by (encryption?.e2eeState ?: NO_ENCRYPTION_STATE).collectAsState()
    val policy by (encryption?.e2ee?.policy ?: NO_POLICY).collectAsState()
    return socialDisabled(state, policy)
}

private const val UNAUTHORIZED = 401
