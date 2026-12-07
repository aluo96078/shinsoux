package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.concurrent.runCatchingCancellable
import dev.shinsou.kmp.logging.Log
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.KEY_ACCESS_TOKEN
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.KEY_REFRESH_TOKEN
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Removes what an invalidated sign-in left in the secure store, in the background and one batch after the other (ADR-0015 §11.17.5). A slot is owed until its
 * batch is done, and a new sign-in does not write into an owed slot, so a removal that finishes late never takes a new sign-in's credentials. What does not
 * finish is removed by the next start. [lock] is the session lock: [schedule], [owes] and [owesAny] are called under it, and the bookkeeping is changed under it.
 */
internal class InvalidatedCredentialsCleanup(
    private val secrets: SyncSecretStore,
    private val scope: CoroutineScope,
    private val lock: Mutex,
) {
    private val owed = HashSet<String>()
    private var job: Job? = null

    fun owes(slot: String): Boolean = slot in owed

    fun owesAny(): Boolean = owed.isNotEmpty()

    /** Under the session lock. */
    fun schedule(slots: List<String>) {
        owed += slots
        val previous = job
        job = scope.launch {
            previous?.join()
            delete(slots)
            // Batches run one after the other: only the last one to finish leaves nothing owed (an earlier one may share its slots with a later one).
            lock.withLock { if (job === coroutineContext[Job]) owed.clear() }
        }
    }

    /** Test seam: waits for the background removal. */
    suspend fun awaitForTest() {
        job?.join()
    }

    /**
     * The slots, plain copies and old keys of a sign-in that was invalidated: each on its own, up to a few tries (a key that was removed is not tried again).
     * Cancellation-proof: the commit has happened, the cleanup is not the caller's to abandon.
     */
    private suspend fun delete(slots: List<String>) = withContext(NonCancellable) {
        val keys = slots.map(SessionSlots::slotKey) + listOf(SessionSlots.SLOT_A, SessionSlots.SLOT_B).map(SessionSlots::plainKey) +
            listOf(KEY_ACCESS_TOKEN, KEY_REFRESH_TOKEN)
        // A total budget for the whole batch (the stores' waits are interruptible, so the deadline is kept); what is left is the next start's.
        val finished = withTimeoutOrNull(SyncSessionTokens.CLEANUP_BUDGET_MILLIS) {
            for (key in keys) {
                val removed = (1..SyncSessionTokens.DELETE_TRIES).any {
                    withTimeoutOrNull(SyncSessionTokens.KEY_CLEANUP_TIMEOUT_MILLIS) { runCatchingCancellable { secrets.remove(key) }.isSuccess } == true
                }
                if (!removed) Log.debug("Sync") { "Removing an invalidated credential failed; the next start does it" }
            }
            true
        }
        if (finished == null) Log.debug("Sync") { "The cleanup of the invalidated credentials ran out of its budget; the next start finishes it" }
    }
}
