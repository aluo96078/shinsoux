package dev.shinsou.kmp.app

import dev.shinsou.kmp.concurrent.runCatchingCancellable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Passes the installed packages on to the sync (docs/architecture/0017 section 9.26). A list that cannot be read is not an event that is
 * over: the flow that reports it will not say the same thing twice, so the read is tried again here, after 2, 5, 15 and 60 seconds and then
 * every 5 minutes, until it works; the newest event replaces a retry that is waiting. What is read is handed to [deliver] (which keeps
 * the list and marks it, and does not throw).
 */
internal class InstalledPackagesRelay<T>(
    private val scope: CoroutineScope,
    private val read: suspend () -> T,
    private val deliver: (T) -> Unit,
    private val backoffMillis: List<Long> = listOf(2_000L, 5_000L, 15_000L, 60_000L, 300_000L),
) {
    private var retry: Job? = null

    /** Counts the events: a read that finishes after a newer event arrived is of an older list and is not delivered. */
    private var generation = 0L

    /**
     * The installed packages changed (or the first list is wanted): the retry of an earlier event is stopped, and waited for if it is in a
     * read that cannot be interrupted, before the list is read again; on a failure, keep trying. [scope] is the collector's own, so the
     * retry ends with it.
     */
    suspend fun changed() {
        val mine = ++generation
        retry?.cancelAndJoin()
        retry = null
        if (!attempt(mine)) {
            retry = scope.launch {
                var step = 0
                while (true) {
                    delay(backoffMillis[minOf(step++, backoffMillis.lastIndex)])
                    if (attempt(mine)) break
                }
            }
        }
    }

    private suspend fun attempt(mine: Long): Boolean = runCatchingCancellable {
        val list = read()
        if (mine == generation) deliver(list)
    }.isSuccess
}
