package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.sync.v3.e2ee.E2eeHooks

/** Runs a block under the sync cycle's lock, off the caller's dispatcher (how [SyncV3Service] takes its cycle mutex). */
internal interface CycleLocker {
    suspend fun <T> locked(block: suspend () -> T): T

    /** Whether the lock is held (by anyone): a guard for what must only be done under it, not an ownership check. */
    fun isLocked(): Boolean
}

/** What the encryption lifecycle ([dev.shinsou.kmp.sync.v3.e2ee.E2eeManager]) needs from the sync cycle, as [SyncV3Service] provides it. */
@Suppress("LongParameterList") // One parameter per thing the encryption lifecycle needs from the cycle, the repository gate included.
internal class SyncE2eeHooks(
    private val locker: CycleLocker,
    private val puller: SyncPuller,
    override val clocks: SyncClockKeeper,
    private val wait: suspend (Long) -> Unit,
    private val publisher: SyncStatePublisher,
    private val mayLeave: suspend (Set<String>) -> Set<String>,
    private val detached: (suspend () -> Unit) -> Unit,
    private val syncRequest: () -> Unit,
) : E2eeHooks {
    override fun launchDetached(block: suspend () -> Unit) = detached(block)

    override suspend fun repositoriesMayLeave(urls: Set<String>): Set<String> = mayLeave(urls)

    override suspend fun <T> withCycleLock(block: suspend () -> T): T = locker.locked(block)

    override fun holdsCycleLock(): Boolean = locker.isLocked()

    override val reconcileOps: ReconcileOps get() = puller

    override fun requestSync() = syncRequest()

    override suspend fun pause(millis: Long) = wait(millis)

    override fun publishState() = publisher.publishState()

    /** Set by the service once it exists: schedules a cycle at a time, bound to the sign-in it was asked under. */
    @kotlin.concurrent.Volatile var scheduler: ((Long) -> Unit)? = null

    override fun scheduleAt(atMillis: Long) {
        scheduler?.invoke(atMillis)
    }
}
