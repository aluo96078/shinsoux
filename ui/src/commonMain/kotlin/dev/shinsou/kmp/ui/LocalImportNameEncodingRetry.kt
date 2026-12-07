package dev.shinsou.kmp.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dev.shinsou.kmp.ui.i18n.StringKey
import dev.shinsou.kmp.ui.work.LocalWorkTracker
import kotlinx.coroutines.CoroutineDispatcher

/** What to do about the request to read the names inside an archive as another code page ([LocalImportActivity.nameEncodingRetry]). */
internal enum class NameEncodingRetryStep {
    /** Nobody asked, the app is locked, or the picker for the request is already on its way. */
    NOTHING,

    /** Nothing else runs: open the picker now. */
    START,

    /** Another long work runs: the request is kept and the user is told it waits. */
    WAIT_AND_TELL,

    /** Waiting still (the user was told, or the import that showed the summary has not let go yet). */
    WAIT,
}

/** What the app is doing that decides the step for a request ([nameEncodingRetryStep]). */
internal data class NameEncodingRetryInputs(
    val requested: Boolean,
    val unlocked: Boolean,
    /** The picker for the request is already on its way. */
    val launching: Boolean,
    /** The import that showed the summary is still finishing. */
    val importRunning: Boolean,
    val otherWorkRunning: Boolean,
    /** The user was told the request waits. */
    val toldWaiting: Boolean,
)

/**
 * The step for a request, from what the app is doing. The request is never dropped here: only the picker starting lets it go
 * ([LocalImportActivity.takeNameEncodingRetry]), so a request made while another long work runs is still there when it ends.
 */
internal fun nameEncodingRetryStep(now: NameEncodingRetryInputs): NameEncodingRetryStep = when {
    !now.requested || !now.unlocked || now.launching -> NameEncodingRetryStep.NOTHING
    // The import that showed the summary is finishing: its own end is the moment, no word needed.
    now.importRunning -> NameEncodingRetryStep.WAIT
    now.otherWorkRunning -> if (now.toldWaiting) NameEncodingRetryStep.WAIT else NameEncodingRetryStep.WAIT_AND_TELL
    else -> NameEncodingRetryStep.START
}

/**
 * The request to read the names inside an archive as another code page, handled where the whole app is, not on the More page: the picker opens whichever
 * screen the user is on when the import that showed the summary has let go. The request is kept until the picker actually starts ([startLocalImport]'s
 * `onPickerStarting`); while another long work runs it waits, and the user is told once that it does.
 */
@Composable
internal fun LocalImportNameEncodingRetry(
    actions: UserActions,
    start: (encoding: dev.shinsou.kmp.contract.ZipNameEncoding, onPickerStarting: () -> Unit) -> Boolean,
    unlocked: Boolean,
) {
    val request = LocalImportActivity.nameEncodingRetry
    val importRunning = LocalImportActivity.running
    val launching = LocalImportActivity.nameEncodingRetryLaunching
    val otherWork by LocalWorkTracker.shared.state.collectAsState()
    var toldWaiting by remember { mutableStateOf(false) }
    LaunchedEffect(request, importRunning, launching, otherWork, unlocked) {
        if (request == null) toldWaiting = false
        var step = nameEncodingRetryStep(NameEncodingRetryInputs(request != null, unlocked, launching, importRunning, otherWork != null, toldWaiting))
        if (step == NameEncodingRetryStep.START) {
            val started = start(requireNotNull(request)) { LocalImportActivity.takeNameEncodingRetry() }
            if (started) LocalImportActivity.nameEncodingRetryLaunching = true
            // Something started between the look and the start: it waits as it would have.
            else step = if (toldWaiting) NameEncodingRetryStep.WAIT else NameEncodingRetryStep.WAIT_AND_TELL
        }
        if (step == NameEncodingRetryStep.WAIT_AND_TELL) {
            toldWaiting = true
            actions.showMessage(StringKey.IMPORT_NAME_ENCODING_WAITING)
        }
    }
}
