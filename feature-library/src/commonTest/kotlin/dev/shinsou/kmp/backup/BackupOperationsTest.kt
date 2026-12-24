package dev.shinsou.kmp.backup

import dev.shinsou.kmp.data.ShinsouRepository
import dev.shinsou.kmp.domain.model.BackupState
import dev.shinsou.kmp.domain.model.BackupStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest

class BackupOperationsTest {
    @Test
    fun aFailedImportDoesNotStayRestoring() = runTest {
        val repository = ShinsouRepository()
        assertFailsWith<IllegalStateException> {
            repository.withBackupStatus(BackupStatus.RESTORING, "interrupted") { error("not a backup") }
        }
        assertEquals(BackupStatus.FAILED, repository.currentSnapshot.backupState.status)
        assertEquals("not a backup", repository.currentSnapshot.backupState.errorMessage)
    }

    @Test
    fun aCancelledBackupDoesNotStayCreating() = runTest {
        val repository = ShinsouRepository()
        val started = CompletableDeferred<Unit>()
        val running = launch {
            repository.withBackupStatus(BackupStatus.CREATING, "interrupted") {
                started.complete(Unit)
                awaitCancellation()
            }
        }
        started.await()
        running.cancelAndJoin()
        assertEquals(BackupStatus.FAILED, repository.currentSnapshot.backupState.status)
        assertEquals("interrupted", repository.currentSnapshot.backupState.errorMessage)
    }

    @Test
    fun startupFailsAStatusLeftMidOperationAndNothingElse() = runTest {
        for (left in BackupStatus.entries) {
            val repository = ShinsouRepository()
            repository.setBackupState(BackupState(status = left))
            repository.failInterruptedBackup("interrupted")
            val interrupted = left == BackupStatus.CREATING || left == BackupStatus.RESTORING
            assertEquals(if (interrupted) BackupStatus.FAILED else left, repository.currentSnapshot.backupState.status)
        }
    }
}
