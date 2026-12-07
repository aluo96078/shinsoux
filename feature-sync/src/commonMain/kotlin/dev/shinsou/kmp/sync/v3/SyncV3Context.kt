package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.data.ShinsouRepository
import dev.shinsou.kmp.sync.v3.e2ee.E2eeRuntime
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.META_CURSOR
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.META_SERVER_URL
import kotlin.time.TimeSource

private val monotonicOrigin = TimeSource.Monotonic.markNow()

/**
 * The fixed dependencies every collaborator of [SyncV3Service] reads. It holds no mutable state of
 * its own: the sync tables are owned by [store], the library by [repository].
 */
@Suppress("LongParameterList") // The collaborators every part of a cycle shares.
internal class SyncV3Context(
    val repository: ShinsouRepository,
    val store: SyncV3Store,
    val identity: SyncIdentityResolver,
    val api: SyncApi,
    val nowMillis: () -> Long,
    /** This device's E2EE state; the push and pull paths ask it what they may send and read. */
    val e2ee: E2eeRuntime = E2eeRuntime(),
    /** The identity of a repository under every spelling of its URL; see [SyncV3Service]. */
    val repositoryIdentityOf: (String) -> String? = ::defaultRepositoryIdentity,
) {
    /** A clock that only goes forward (never the device's wall clock): how long ago something happened (ADR-0015 §11.15.4); a test replaces it. */
    var monotonicMillis: () -> Long = { monotonicOrigin.elapsedNow().inWholeMilliseconds }

    /** Whether the credentials are in a plain file (see [SecretProtection.PlainFile]); asked every time the state is published (iOS can fall back at run time). */
    var credentialsUnprotected: () -> Boolean = { false }

    /** What the gate last decided per address, for the count of what waits. */
    val gateMemory: RepositoryGateMemory = RepositoryGateMemory()

    val baseUrl: String get() = store.meta(META_SERVER_URL) ?: error("Not signed in")
    val cursor: Long get() = store.meta(META_CURSOR)?.toLongOrNull() ?: 0L

    /**
     * The `since` of a push. A server that cannot give a range for the reconciliation that is still owed (an old one, [META_DEFERRED] says `incomplete_*`) may
     * also have a stale cursor below its floor, which it refuses for ever; it accepts `0`.
     */
    val pushSince: Long get() = if (store.meta(META_DEFERRED)?.contains("incomplete_") == true) 0L else cursor

    /** The kinds this device sends and applies; the others keep their pending work untouched. */
    fun enabledKinds(): Set<String> = SyncKinds.enabled(repository.currentSnapshot.settings.sync.kinds)

    /** The kinds switched off here, for the store's counters and queries. */
    fun disabledKinds(): Set<String> = SyncKinds.ALL.toSet() - enabledKinds()

    /** Edits waiting to go up; the repositories count what [planRepository] would send, as the push does (I7). */
    fun pendingLocalCount(): Int {
        val off = disabledKinds()
        return store.dirtyRefCount(off) + store.dirtyRecordCount(off) - store.refusedPackageCount(gateMemory.refusedUrls(), off) +
            store.pendingRepositoryCount(nowMillis, off)
    }
}
