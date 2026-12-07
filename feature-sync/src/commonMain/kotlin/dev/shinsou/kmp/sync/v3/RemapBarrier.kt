package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.concurrent.SynchronousLock
import dev.shinsou.kmp.concurrent.withLock
import dev.shinsou.kmp.data.ShinsouRepository
import dev.shinsou.kmp.logging.Log
import kotlin.concurrent.Volatile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The barrier of docs/architecture/0017 section 9.22. While the journal of a whole replacement is not empty the snapshot in memory is
 * not the one on disk, and nothing of a sync cycle may build on it: [stillWaiting] first helps the replacement forward (the file
 * written, the journal applied; a journal whose transaction failed last time is tried again), and a cycle for which it answers true
 * does nothing at all and is tried again by itself ([defer]) with a growing wait.
 */
internal class RemapBarrier(
    private val repository: ShinsouRepository,
    private val store: SyncV3Store,
    private val dirty: SyncDirtyTracker,
    private val scope: CoroutineScope,
    private val runCycle: suspend () -> Unit,
) {
    /** The waits between tries, the last one repeated. */
    @Volatile var retryMillis: List<Long> = listOf(2_000L, 5_000L, 15_000L, 60_000L, 300_000L)

    private val lock = SynchronousLock()
    private var job: Job? = null
    @Volatile private var step = 0

    suspend fun stillWaiting(): Boolean {
        if (store.meta(SyncV3Service.META_PENDING_REMAP) == null) return false
        // Taken before the flush: what the flush makes durable is this revision or a newer one, never an older one.
        val revision = repository.currentSnapshot.revision
        val flushed = try {
            repository.flushPersistence()
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (logged: Exception) {
            Log.warn("Sync", logged) { "The library could not be written while a replacement waits for it" }
            false
        }
        if (flushed) dirty.applyDurable(revision)
        return store.meta(SyncV3Service.META_PENDING_REMAP) != null
    }

    /** A cycle that did nothing is tried again, a step later each time, one try waiting at a time. */
    fun defer() {
        val wait = retryMillis[step.coerceAtMost(retryMillis.size - 1)]
        step++
        lock.withLock {
            if (job?.isActive != true) {
                job = scope.launch {
                    delay(wait)
                    lock.withLock { job = null }
                    runCycle()
                }
            }
        }
    }

    /** A cycle ran: the next deferral starts from the shortest wait again. */
    fun proceeded() {
        step = 0
    }

    fun cancel() {
        lock.withLock { job?.cancel(); job = null }
    }
}
