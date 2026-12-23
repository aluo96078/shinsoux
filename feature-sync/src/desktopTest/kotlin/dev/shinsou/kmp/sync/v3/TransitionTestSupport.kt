package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.sync.v3.e2ee.E2eeKeyStore
import dev.shinsou.kmp.sync.v3.e2ee.E2eeState
import dev.shinsou.kmp.sync.v3.e2ee.E2eeTransitionPhase
import kotlin.test.assertIs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive

// What the transition tests of ADR-0015 §11.13 share: devices with a library, the journal and the keys as the tests look at them, and a
// way to "stop the app" at a chosen request.

internal fun TestDevice.state(): E2eeState = service.e2ee.state.value

internal fun TestDevice.phase(): E2eeTransitionPhase = service.e2ee.transitionPhase.value

internal fun TestDevice.url(): String = store.meta(SyncV3Service.META_SERVER_URL)!!

internal fun TestDevice.userId(): String = store.meta(SyncV3Service.META_USER_ID)!!

internal fun TestDevice.keyStore() = E2eeKeyStore(keyValues)

/** The epochs this device holds an active key for (the keys themselves never leave the store). */
internal fun TestDevice.activeEpochs(): Set<Long> = runBlocking { keyStore().activeEpochs(url(), userId()) }

/** The transitions this device holds a pending key for (id to epoch). */
internal fun TestDevice.pendingKeys(): Map<String, Long> = runBlocking { keyStore().pendingEpochs(url(), userId()) }

internal fun TestDevice.hasAnyKey(): Boolean = runBlocking { keyStore().hasAny(url(), userId()) }

internal fun TestDevice.favorites(): List<String> = repository.currentSnapshot.mangas.filter { it.favorite }.map { it.title }.sorted()

/** The id of this device's unfinished transition (null: none). */
internal fun TestDevice.openTransitionId(): String? =
    store.meta(SyncV3Service.META_USER_ID)?.let { user ->
        store.journalQueries.openTransition(store.meta(SyncV3Service.META_SERVER_URL).orEmpty(), user).executeAsList().firstOrNull()?.id
    }

/** A reconciliation that is owed (meta `sync.reconcile`, ADR-0015 §11.14.3) to the epoch this device has applied: what a 410 for a stale cursor leaves. */
internal fun TestDevice.oweReconciliation(reason: ReconcileReason = ReconcileReason.None) {
    val applied = store.meta(dev.shinsou.kmp.sync.v3.e2ee.E2eeRuntime.META_APPLIED_EPOCH)?.toLongOrNull() ?: 0L
    val due = ReconcileDue(url(), userId(), applied, applied, reason, emptyList(), null, emptyList(), 0L)
    store.setMeta(ReconcileMeta.KEY, SyncWireJson.encodeToString(ReconcileDue.serializer(), due))
}

/** The reconciliation this device still owes (null: none). */
internal fun TestDevice.reconciliationDue(): ReconcileDue? =
    store.meta(ReconcileMeta.KEY)?.let { SyncWireJson.decodeFromString(ReconcileDue.serializer(), it) }

internal fun TestDevice.localOnly(): Set<Pair<String, String>> = store.localOnlyKeys()

internal fun TestDevice.consentCount(): Int =
    journalRows().keys.sumOf { id -> store.journalQueries.consentsOf(id).executeAsList().size }

internal fun TestDevice.omissionRows(): List<Pair<String, String>> =
    journalRows().keys.flatMap { id -> store.journalQueries.omissionsOf(id).executeAsList().map { it.status to it.scope } }

internal fun libraryKeys(server: FakeSyncServer, user: String = "alice"): List<String> =
    server.accountRecords(user).keys.filter { it.first == SyncKinds.LIBRARY }.map { it.second }

internal fun workOf(remoteId: String, title: String, cover: String? = null): WireWork {
    val key = WorkKey(1, TestSourceKey.packageId, TestSourceKey.sourceId, remoteId)
    return WireWork(packageId = key.packageId, sourceId = key.sourceId, remoteId = remoteId, hash = key.hash, title = title, coverUrl = cover)
}

/** A library record that exists only in the sync tables (no title in the library), as if another device had added it. */
internal fun TestDevice.seedLibrary(work: WireWork, clock: String = "1700000000100:0:devA") {
    store.saveRecord(
        StoredRecord(
            kind = SyncKinds.LIBRARY, key = work.hash, workHash = work.hash,
            workJson = SyncWireJson.encodeToString(WireWork.serializer(), work),
            state = LwwMerge.LocalState(
                mapOf("addedAt" to LwwMerge.LocalField(JsonPrimitive(1), clock, dirty = true)),
                LwwMerge.LocalDeleted(false, clock, dirty = true),
            ),
        ),
    )
}

/** A device with [titles] titles in the library (none favourite), signed in. */
internal suspend fun plainDevice(
    server: FakeSyncServer,
    name: String = "A",
    register: Boolean = true,
    titles: Int = 4,
    installationIds: SyncInstallationIdStore = SyncInstallationIdStore.None,
    transitionTimings: dev.shinsou.kmp.sync.v3.e2ee.TransitionTimings = dev.shinsou.kmp.sync.v3.e2ee.TransitionTimings(),
): TestDevice {
    val device = TestDevice(server, name, installationIds = installationIds, transitionTimings = transitionTimings)
    repeat(titles) { t ->
        val manga = device.repository.upsertManga(device.fixtures.manga("t$t", "Title $t", favorite = false))
        device.repository.upsertChapters(device.fixtures.chapters(manga.id, "t$t", (1..2).map { "u$it" }))
    }
    device.signIn(register = register)
    device.untilSignInHasReadTheState()
    return device
}

/**
 * A sign-in reads the account's encryption state in the background. Waited for, or that read comes in the middle of what the test does
 * next: it takes an answer the test arranged, or sees the account in a state it was only in for a moment.
 */
private suspend fun TestDevice.untilSignInHasReadTheState() {
    withTimeout(20_000) { service.e2ee.state.first { it != E2eeState.Unknown } }
}

internal suspend fun TestDevice.favorite(index: Int) = repository.toggleMangaFavorite(repository.currentSnapshot.mangas[index].id)

/** Two favourites, synced. */
internal suspend fun syncedAccount(
    server: FakeSyncServer,
    installationIds: SyncInstallationIdStore = SyncInstallationIdStore.None,
    transitionTimings: dev.shinsou.kmp.sync.v3.e2ee.TransitionTimings = dev.shinsou.kmp.sync.v3.e2ee.TransitionTimings(),
): TestDevice {
    val a = plainDevice(server, installationIds = installationIds, transitionTimings = transitionTimings)
    a.favorite(0)
    a.favorite(1)
    check(a.sync())
    return a
}

internal suspend fun unlockWith(device: TestDevice, recovery: String) {
    device.service.e2ee.refresh()
    device.service.e2ee.unlockWithRecoveryKey(recovery)
}

/**
 * "The app is stopped" at the request for which [matches] says true: the work [operation] runs in is cancelled while that request is
 * on its way (the server still applies it unless [applied] is false: it then answers 503, as if the request never got there), and
 * this returns once the work is gone. The caller then starts the app again ([TestDevice.restart]).
 */
internal suspend fun CoroutineScope.stopAppDuring(
    server: FakeSyncServer,
    applied: Boolean = true,
    matches: (String) -> Boolean,
    operation: suspend () -> Unit,
) {
    val reached = CompletableDeferred<Unit>()
    val proceed = CompletableDeferred<Unit>()
    val handled = CompletableDeferred<Unit>()
    server.onRequest = { label ->
        if (matches(label) && reached.complete(Unit)) {
            server.onRequest = null
            server.onResponse = { answered -> if (answered == label) handled.complete(Unit) }
            if (!applied) server.failTransitionRequests = 1
            runBlocking { proceed.await() }
        }
    }
    val work: Job = launch(Dispatchers.Default) { runCatching { operation() } }
    reached.await()
    work.cancel()
    proceed.complete(Unit)
    work.join()
    // The work does not wait for the request it gave up: what the server does with it is done before the app starts again.
    withTimeout(20_000) { handled.await() }
    server.onResponse = null
    server.onRequest = null
}

internal fun transitionRequest(label: String, suffix: String? = null): Boolean =
    "/me/e2ee/transitions" in label && (suffix == null || label.endsWith(suffix))

/**
 * A download of the whole account that is still owed (merge of ADR-0015 and 0017): an owed reconciliation, or a full pull with its
 * position kept. Stands in for 0017's `sync.resync` marker, which the reconcile obligation replaced.
 */
internal fun TestDevice.resyncOwed(): Boolean =
    store.meta(ReconcileMeta.KEY) != null || store.meta(SyncV3Service.META_FULL_PULL) != null

/** A prune that is journaled and not finished: ADR-0015's two-phase run (meta `prune.run`), or a row 0017's journal left (the merge settles those). */
internal fun TestDevice.pruneJournaled(): Boolean =
    store.prunePendings().isNotEmpty() || store.meta(PruneLog.META_PRUNE_RUN) != null

/** The user says "I turned encryption off (or down) on another device": what the app now asks before it follows a weaker level. */
internal suspend fun TestDevice.confirmDowngrade(): E2eeState =
    service.e2ee.confirmDowngrade(assertIs<E2eeState.DowngradeSuspected>(service.e2ee.refresh()))
