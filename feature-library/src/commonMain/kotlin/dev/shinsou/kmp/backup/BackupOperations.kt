package dev.shinsou.kmp.backup

import dev.shinsou.kmp.concurrent.runCatchingCancellable
import dev.shinsou.kmp.data.ShinsouRepository
import dev.shinsou.kmp.domain.model.BackupStatus
import dev.shinsou.kmp.logging.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * Runs a manual backup or restore under status [running]. Any way out other than a normal return,
 * cancellation included, records FAILED, so the screen never stays "creating" or "restoring".
 */
// The cancellation catch records "interrupted" under NonCancellable before it rethrows.
@Suppress("SuspendFunSwallowedCancellation")
public suspend fun <T> ShinsouRepository.withBackupStatus(
    running: BackupStatus,
    failureMessage: String,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
    block: suspend () -> T,
): T {
    return try {
        // The status writes leave the caller's thread; [block] stays on it (a save dialog needs the UI one).
        withContext(dispatcher) { updateBackupState { it.copy(status = running, errorMessage = null) } }
        block()
    } catch (cancelled: CancellationException) {
        markBackupFailed(failureMessage, dispatcher)
        throw cancelled
    } catch (@Suppress("TooGenericExceptionCaught") error: Throwable) {
        // Whatever it was, it is rethrown: the status is all this adds.
        markBackupFailed(error.message ?: failureMessage, dispatcher)
        throw error
    }
}

/** At startup nothing is running yet: a status left "creating" or "restoring" was interrupted. */
public suspend fun ShinsouRepository.failInterruptedBackup(message: String) {
    updateBackupState {
        if (it.status == BackupStatus.CREATING || it.status == BackupStatus.RESTORING) {
            it.copy(status = BackupStatus.FAILED, errorMessage = message)
        } else {
            it
        }
    }
}

private suspend fun ShinsouRepository.markBackupFailed(message: String, dispatcher: CoroutineDispatcher) {
    withContext(NonCancellable + dispatcher) {
        runCatchingCancellable { updateBackupState { it.copy(status = BackupStatus.FAILED, errorMessage = message) } }
            .onFailure { Log.warn("Backup", it) { "Recording the backup failure state failed" } }
    }
}
