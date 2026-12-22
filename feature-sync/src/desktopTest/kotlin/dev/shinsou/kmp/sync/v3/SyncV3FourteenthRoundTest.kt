package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.crypto.SodiumPrimitives
import dev.shinsou.kmp.sync.v3.e2ee.E2eeMode
import dev.shinsou.kmp.sync.v3.e2ee.E2eeSyncPausedException
import dev.shinsou.kmp.sync.v3.e2ee.SyncCipher
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive

/** The thirteenth review (ADR-0015, "第十四輪"): the retry goes through the cycle, absence needs a safe range, holds are released by the prune, the clocks. */
class SyncV3FourteenthRoundTest {
    private class Deferred(val server: FakeSyncServer, val a: TestDevice, val recovery: String, val lostKey: String, val unidentifiedWire: String)

    /** The same account as in [SyncV3DeferredHoldTest]: one record the server lost, one live record nobody can identify. */
    private suspend fun deferred(): Deferred {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = TestDevice(server, "A")
        repeat(4) { t ->
            val manga = a.repository.upsertManga(a.fixtures.manga("t$t", "Title $t", favorite = false))
            a.repository.upsertChapters(a.fixtures.chapters(manga.id, "t$t", listOf("u1")))
        }
        a.signIn(register = true)
        repeat(3) { a.favorite(it) }
        check(a.sync())
        val recovery = a.service.e2ee.enable(E2eeMode.Blinded)
        check(a.sync())
        val local = a.store.recordKeys(SyncKinds.LIBRARY)
        val wireOf = local.associateWith { checkNotNull(a.store.remoteKey(SyncKinds.LIBRARY, it)).remoteKey }
        server.tamperField("alice", SyncKinds.LIBRARY, wireOf.getValue(local[1]), SyncCipher.IDENT_FIELD)
        server.loseRecord("alice", SyncKinds.LIBRARY, wireOf.getValue(local[2]))
        a.store.clearRemoteKeys()
        a.oweReconciliation(ReconcileReason.Commit)
        a.sync()
        check(a.store.unconfirmedCount() == 1)
        return Deferred(server, a, recovery, local[2], wireOf.getValue(local[1]))
    }

    // ---- 1. the retry goes through the cycle's own fresh state ---------------------------------------------------------------------------------

    @Test
    fun aRetryAfterAnotherDeviceResetNeverDeletesTheCleanRowsAndTheyArePushedAgain() = runBlocking<Unit> {
        val d = deferred()
        val b = TestDevice(d.server, "B")
        try {
            val favourites = d.a.favorites()
            // Another device that holds the key resets the account while this one is waiting.
            b.signIn()
            b.service.e2ee.refresh()
            unlockWith(b, d.recovery)
            b.service.e2ee.resetNow()
            assertEquals("none", d.server.encryption("alice"))
            assertTrue(libraryKeys(d.server).isEmpty(), "the reset emptied the account")

            // "重新核對": the state is read again under the cycle's lock, the reset is seen, and nothing is judged absent.
            assertFailsWith<E2eeSyncPausedException> { d.a.service.e2ee.retryReconcile() }
            assertEquals(favourites, d.a.favorites(), "nothing happens before the user says so")
            d.a.confirmDowngrade()
            d.a.service.e2ee.retryReconcile()

            assertEquals(favourites, d.a.favorites(), "no clean row was deleted")
            assertEquals(0, d.a.store.unconfirmedCount())
            // Confirming already asked for a sync in the background, so what is still unsent here is not certain; what the server ends up with is.
            assertTrue(d.a.sync())
            assertTrue(libraryKeys(d.server).size >= favourites.size, "every row was pushed again")
        } finally {
            d.a.close()
            b.close()
        }
    }

    // ---- 3. an old server that cannot give a range safe for absence ------------------------------------------------------------------------

    private suspend fun plainAccount(server: FakeSyncServer): TestDevice {
        val a = plainDevice(server, titles = 6)
        repeat(5) { a.favorite(it) }
        check(a.sync())
        server.pageLimit = 3
        return a
    }

    @Test
    fun aLegacyServerWithoutACursorIsPagedAndTheLocalRowsAreKept() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = plainAccount(server)
        try {
            val favourites = a.favorites()
            server.pullCursorsEnabled = false
            server.loseRecord("alice", SyncKinds.LIBRARY, libraryKeys(server).first()) // the server lost one: absence must not be taken as a deletion
            server.pullRequests.clear()
            a.oweReconciliation(ReconcileReason.Commit)

            a.sync()

            assertTrue(server.pullRequests.size >= 3, "it paged: ${server.pullRequests}")
            assertTrue(server.pullRequests.none { it.contains("pull=pc") || it.contains("pull=e") }, "no cursor was ever sent: ${server.pullRequests}")
            assertEquals(favourites, a.favorites(), "the local rows stay")
            assertNotNull(a.reconciliationDue(), "and the obligation stays")
            assertTrue(a.store.meta(META_DEFERRED)?.contains("incomplete_range") == true)
        } finally {
            a.close()
        }
    }

    @Test
    fun aLastLiveRecordBelowTheFloorMakesTheCatchUp410AndNothingIsJudgedAbsent() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = plainAccount(server)
        try {
            val favourites = a.favorites()
            server.legacyFullPull = true
            server.pullCursorsEnabled = false
            // The newest record goes away with its tombstone: the account's seq is above every record that is left, and the floor follows it.
            val newest = server.accountRecords("alice").keys.maxBy { key -> server.recordSeqForTest("alice", key) }
            server.loseRecord("alice", newest.first, newest.second)
            server.raiseFloor("alice")
            a.oweReconciliation(ReconcileReason.Commit)

            a.sync()

            assertEquals(favourites, a.favorites(), "nothing was pruned")
            assertNotNull(a.reconciliationDue())
        } finally {
            a.close()
        }
    }

    // ---- 4. holds are released by the prune that commits ----------------------------------------------------------------------------------

    @Test
    fun aPruneInterruptedBeforeAndDuringKeepsTheHoldsAndTheObligation() = runBlocking<Unit> {
        val d = deferred()
        try {
            d.server.loseRecord("alice", SyncKinds.LIBRARY, d.unidentifiedWire) // nothing unidentifiable is left: the next round prunes

            // Before: the pull fails.
            d.server.beforePage = { throw java.io.IOException("the connection dropped") }
            runCatching { d.a.service.e2ee.retryReconcile() }
            d.server.beforePage = null
            assertEquals(1, d.a.store.unconfirmedCount(), "the hold is still there")
            assertNotNull(d.a.reconciliationDue())

            // During: the app stops between the provisional tombstones and their projection.
            d.a.service.pullerForTest.pruneFault = { point -> if (point == PrunePoint.AfterMark) throw IllegalStateException("stopped") }
            runCatching { d.a.service.e2ee.retryReconcile() }
            d.a.service.pullerForTest.pruneFault = null
            assertEquals(1, d.a.store.unconfirmedCount(), "the hold is not released until the prune commits")
            assertNotNull(d.a.reconciliationDue())

            // The prune runs to its end: the rows are pruned and the hold goes with the commit.
            assertTrue(d.a.service.e2ee.retryReconcile())
            assertEquals(0, d.a.store.unconfirmedCount())
            assertNull(d.a.reconciliationDue())
            assertEquals(1, d.a.favorites().size, "the two rows the server no longer has are gone")
        } finally {
            d.a.close()
        }
    }

    @Test
    fun aRemovalWithNoLocalTargetIsClosedOutAndTheReconciliationCompletes() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            val clock = "1700000000100:0:devA"
            a.store.saveRecord(
                StoredRecord(
                    kind = SyncKinds.HISTORY, key = "ab".repeat(32), workHash = null,
                    state = LwwMerge.LocalState(
                        mapOf("lastReadAt" to LwwMerge.LocalField(JsonPrimitive(1), clock, dirty = false)),
                        LwwMerge.LocalDeleted(false, clock, dirty = false),
                    ),
                ),
            )
            a.oweReconciliation(ReconcileReason.Commit)

            assertTrue(a.sync())

            assertNull(a.reconciliationDue(), "the reconciliation completed")
            assertNull(a.store.loadRecord(SyncKinds.HISTORY, "ab".repeat(32)), "the provisional tombstone of a title that is not here was closed out")
        } finally {
            a.close()
        }
    }

    // ---- 5. the retry time ------------------------------------------------------------------------------------------------------------------

    @Test
    fun aDeferralSchedulesACycleAtItsRetryTimeAndASameEpoch410WakesItAtOnce() = runBlocking<Unit> {
        val d = deferred()
        try {
            val deferral = checkNotNull(d.a.store.meta(META_DEFERRED)).let { SyncWireJson.decodeFromString(Deferral.serializer(), it) }
            assertEquals(1, deferral.attempts)
            assertTrue(deferral.retryAt in d.a.service.scheduledForTest, "a cycle is scheduled for the retry time: ${d.a.service.scheduledForTest}")

            // The cursor falls below the floor (the same epoch): the 410 ends the wait and the backoff starts over.
            d.a.store.setMeta(SyncV3Service.META_CURSOR, "1")
            d.server.raiseFloor("alice")
            d.server.pullRequests.clear()
            d.a.sync()

            assertTrue(d.server.pullRequests.any { it == "since=0 pull=-" }, "it ran at once: ${d.server.pullRequests}")
            assertEquals(1, SyncWireJson.decodeFromString(Deferral.serializer(), checkNotNull(d.a.store.meta(META_DEFERRED))).attempts, "and the backoff began again")
        } finally {
            d.a.close()
        }
    }

    // ---- 6. a clock that counts the time the device sleeps ----------------------------------------------------------------------------------

    @Test
    fun aMonotonicClockThatJumpsAcrossASleepStopsARepeatAndRequiresANewSignIn() = runBlocking<Unit> {
        val server = FakeSyncServer()
        server.attemptIdsSupported = false // an old server: the seventeenth round's rules
        var now = 1_000L
        val a = TestDevice(server, "A").also { it.monotonic = { now } }
        a.installationIds = InMemorySyncInstallationIdStore()
        a.restart() // the service reads both when it is built
        try {
            a.seedFourteenTitles()
            a.signIn(register = true)
            a.favorite(0)
            assertTrue(a.sync())
            // The first answer is lost, and the device sleeps for a minute before the repeat could go out (the grace period is 60 s).
            server.dropRefreshResponses = 1
            server.beforeRefresh = { server.beforeRefresh = null; now += 60_000 }
            server.expireAccessTokens()

            assertFalse(a.sync())

            assertEquals(1, server.refreshAttempts.size, "no repeat after the sleep")
            assertTrue(a.service.state.value.sessionExpired)
        } finally {
            a.close()
        }
    }

    @Test
    fun aFrozenMonotonicClockCannotHideAWallClockThatMovedPastTheGrace() = runBlocking<Unit> {
        val server = FakeSyncServer()
        server.attemptIdsSupported = false // an old server: the seventeenth round's rules
        val a = TestDevice(server, "A").also { it.monotonic = { 5_000L } } // the monotonic clock does not move (a desktop that slept)
        a.installationIds = InMemorySyncInstallationIdStore()
        a.restart()
        try {
            a.seedFourteenTitles()
            a.signIn(register = true)
            a.favorite(0)
            assertTrue(a.sync())
            // The first answer is lost and the wall clock (the server's too) is a minute on before the repeat could go out.
            server.dropRefreshResponses = 1
            server.beforeRefresh = { server.beforeRefresh = null; a.clockOffsetMillis = 60_000L }
            server.expireAccessTokens()

            assertFalse(a.sync())

            assertEquals(1, server.refreshAttempts.size, "no second POST")
            assertTrue(a.service.state.value.sessionExpired)
        } finally {
            a.close()
        }
    }

    @Test
    fun aLegacyServers410WithoutAnEpochKeepsTheRowsAndTheCycleGoesOnToPushAndProject() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = plainDevice(server, titles = 6)
        try {
            repeat(4) { a.favorite(it) }
            assertTrue(a.sync())
            val favourites = a.favorites()
            server.pageLimit = 3
            server.legacyFullPull = true // an old server: 410 without an epoch, no checkpoint
            server.legacyFloorServer = true // nor the `full` parameter of docs/architecture/0017: the floor check stands for every page
            server.pullCursorsEnabled = false
            server.raiseFloor("alice")
            a.store.setMeta(SyncV3Service.META_CURSOR, "1") // the cursor is below the floor: the incremental pull meets the 410
            a.favorite(4) // a local edit that has to go up in this very cycle

            // The cycle goes on to push and project, but it does not end as a success: the server refused part of the range (§11.18.4).
            assertFalse(a.sync(), "the cycle ends as a failed one: ${a.service.state.value.lastError} ${server.pullRequests.takeLast(6)} ${server.goneReasons}")

            assertEquals(favourites + a.favorites().filter { it !in favourites }, a.favorites(), "no local row was pruned")
            assertTrue(a.favorites().size >= 5)
            assertTrue(libraryKeys(server).size >= 5, "the new title was uploaded")
            assertNotNull(a.reconciliationDue(), "the obligation stays")
            assertTrue(a.store.meta(META_DEFERRED)?.contains("incomplete_range") == true, "and waits for its backoff")
            assertEquals(0, a.store.dirtyRecordCount(), "everything pending went up")
        } finally {
            a.close()
        }
    }

    @Test
    fun aRestartSchedulesThePersistedRetryTimeAgain() = runBlocking<Unit> {
        val d = deferred()
        try {
            val retryAt = SyncWireJson.decodeFromString(Deferral.serializer(), checkNotNull(d.a.store.meta(META_DEFERRED))).retryAt

            d.a.restart().start()

            assertTrue(retryAt in d.a.service.scheduledForTest, "the wait goes on after a restart: ${d.a.service.scheduledForTest}")
        } finally {
            d.a.close()
        }
    }

    @Test
    fun aPruneWithARolledBackRemovalIsNotReportedCompleteAndTheNoticeStays() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            val category = a.repository.createCategory("Late")
            val first = a.repository.currentSnapshot.mangas.first { it.favorite }.id
            val second = a.repository.currentSnapshot.mangas.last { it.favorite }.id
            a.repository.setMangaCategories(first, listOf(category.id))
            assertTrue(a.sync())
            server.loseRecord("alice", SyncKinds.CATEGORY, checkNotNull(a.store.categoryUuid(category.id)))
            a.oweReconciliation(ReconcileReason.None)
            // A title is put into the category after the prune chose its candidates: that removal is rolled back.
            a.service.pullerForTest.pruneFault = { point ->
                if (point == PrunePoint.AfterMark) {
                    a.service.pullerForTest.pruneFault = null
                    runBlocking { a.repository.setMangaCategories(second, listOf(category.id)) }
                }
            }
            val mark = a.service.e2ee.retryReconcile()

            assertFalse(mark, "not reported as completed")
            assertNotNull(a.reconciliationDue(), "the obligation stays")
            assertTrue(a.store.meta(META_DEFERRED)?.contains("incomplete_prune") == true, "and so does the notice")
        } finally {
            a.close()
        }
    }

    private suspend fun TestDevice.seedFourteenTitles() {
        repeat(3) { t ->
            val manga = repository.upsertManga(fixtures.manga("t$t", "Title $t", favorite = false))
            repository.upsertChapters(fixtures.chapters(manga.id, "t$t", listOf("u1")))
        }
    }

    // ---- the sixteenth review ---------------------------------------------------------------------------------------------------------------

    @Test
    fun anOverdueRetryTimeDoesNotLetACycleRunBeforeTheEncryptionStateIsRestored() = runBlocking<Unit> {
        val d = deferred()
        try {
            val overdue = SyncWireJson.decodeFromString(Deferral.serializer(), checkNotNull(d.a.store.meta(META_DEFERRED))).copy(retryAt = 0L)
            d.a.store.setMeta(META_DEFERRED, SyncWireJson.encodeToString(Deferral.serializer(), overdue))
            val release = kotlinx.coroutines.CompletableDeferred<Unit>()
            // The restore reads the key: it is held there.
            d.a.keyValues.beforeGet = { key -> if (key == dev.shinsou.kmp.sync.v3.e2ee.E2eeKeyStore.KEY) release.await() }
            d.a.restart()
            d.server.pullRequests.clear()

            val starting = launch(kotlinx.coroutines.Dispatchers.Default) { d.a.service.start() }
            kotlinx.coroutines.delay(300)
            val cycle = launch(kotlinx.coroutines.Dispatchers.Default) { d.a.service.syncQueued() }
            kotlinx.coroutines.delay(600)
            assertTrue(d.server.pullRequests.isEmpty(), "no cycle ran before the restore: ${d.server.pullRequests}")

            d.a.keyValues.beforeGet = null
            release.complete(Unit)
            starting.join()
            cycle.join()
            assertTrue(d.server.pullRequests.isNotEmpty(), "and after it the cycle ran")
        } finally {
            d.a.close()
        }
    }

    @Test
    fun aRetryCycleThatDefersAgainIsNotCancelledByItsOwnNewTimer() = runBlocking<Unit> {
        val d = deferred()
        try {
            val overdue = SyncWireJson.decodeFromString(Deferral.serializer(), checkNotNull(d.a.store.meta(META_DEFERRED))).copy(retryAt = 0L)
            d.a.store.setMeta(META_DEFERRED, SyncWireJson.encodeToString(Deferral.serializer(), overdue))

            d.a.restart().start() // the overdue retry time is scheduled: the timer fires at once and runs the cycle

            val deadline = System.currentTimeMillis() + 10_000
            while (System.currentTimeMillis() < deadline &&
                (d.a.store.meta(META_DEFERRED)?.let { SyncWireJson.decodeFromString(Deferral.serializer(), it).attempts } ?: 0) < 2
            ) kotlinx.coroutines.delay(50)
            // The cycle and the new timer it asked for are both finished before anything is asserted: a self-cancelled cycle would not have got here.
            while (System.currentTimeMillis() < deadline && (d.a.service.scheduledForTest.size < 2 || d.a.service.state.value.syncing)) kotlinx.coroutines.delay(50)
            assertTrue(d.a.service.scheduledForTest.size >= 2, "the second deferral scheduled its retry: ${d.a.service.scheduledForTest}")
            assertFalse(d.a.service.state.value.syncing, "the cycle ended")
            assertEquals(2, SyncWireJson.decodeFromString(Deferral.serializer(), checkNotNull(d.a.store.meta(META_DEFERRED))).attempts, "the cycle ran to its end")
            assertEquals(1, d.a.store.unconfirmedCount())
        } finally {
            d.a.close()
        }
    }

    @Test
    fun anIncompleteLegacyScanNeverWritesAStaleCursorAndThePushStillGoesThroughInTwoRounds() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = plainDevice(server, titles = 6)
        val b = plainDevice(server, "B", register = false, titles = 6)
        try {
            repeat(4) { a.favorite(it) }
            assertTrue(a.sync())
            // The first batch reads everything in one page; the catch-up from its last row (one below the floor) is refused with a 410.
            server.legacyFullPull = true
            server.pullCursorsEnabled = false
            server.raiseFloorBeyondNewest("alice")
            val gone = server.goneCount
            a.store.setMeta(SyncV3Service.META_CURSOR, "0")

            // Round 1: a local edit.
            a.favorite(4)
            assertFalse(a.sync(), "the refused catch-up makes the cycle a failed one, after it pushed")
            assertTrue(server.goneCount > gone, "the request after the last page received the 410")
            assertTrue(libraryKeys(server).size >= 5, "round 1 uploaded")

            // Round 2: another local edit, and a remote record that sits on a later page.
            b.favorite(5)
            b.sync()
            val category = a.repository.createCategory("Second round")
            a.repository.setMangaCategories(a.repository.currentSnapshot.mangas.first { it.favorite }.id, listOf(category.id))
            a.sync()
            assertTrue(server.accountRecords("alice").keys.any { it.first == SyncKinds.CATEGORY && it.second == checkNotNull(a.store.categoryUuid(category.id)) })

            val cursor = a.store.meta(SyncV3Service.META_CURSOR)?.toLong() ?: 0L
            assertTrue(cursor == 0L || cursor >= server.floorForTest(), "no cursor below the floor was ever written: $cursor (floor ${server.floorForTest()})")
            assertFalse(a.service.state.value.sessionExpired)
        } finally {
            a.close()
            b.close()
        }
    }

    @Test
    fun anIncompleteScanDoesNotEstablishTheClockFloorOrRestampEdits() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = plainDevice(server, titles = 6)
        try {
            repeat(4) { a.favorite(it) }
            assertTrue(a.sync())
            // The device's clock ran ahead (an edit made while its time was two days on), and its time is back now: a rebase would be wanted.
            a.clockOffsetMillis = 2L * 24 * 60 * 60_000
            a.favorite(4)
            assertTrue(a.sync())
            a.clockOffsetMillis = 0L
            server.pageLimit = 3
            server.legacyFullPull = true
            server.pullCursorsEnabled = false
            server.raiseFloor("alice")
            a.store.setMeta(SyncV3Service.META_CURSOR, "0")
            a.favorite(5)

            a.sync()

            assertFalse(a.store.acknowledgedFloorEstablished(), "an incomplete scan establishes no floor")
        } finally {
            a.close()
        }
    }

    @Test
    fun aDeviceThatSleepsBetweenThePermitAndTheTransportDoesNotPresentTheOldTokenAfterItsGrace() = runBlocking<Unit> {
        val server = FakeSyncServer()
        server.attemptIdsSupported = false // an old server: the seventeenth round's rules
        var now = 1_000L
        val a = TestDevice(server, "A").also { it.monotonic = { now } }
        a.installationIds = InMemorySyncInstallationIdStore()
        a.restart()
        try {
            a.seedFourteenTitles()
            a.signIn(register = true)
            a.favorite(0)
            assertTrue(a.sync())
            server.dropRefreshResponses = 1
            // While the first (lost) request is handled, the next send is set to find the device asleep for a minute right before the transport.
            server.beforeRefresh = {
                server.beforeRefresh = null
                a.service.sessionTokensForTest.beforeTransportForTest = {
                    a.service.sessionTokensForTest.beforeTransportForTest = null
                    now += 60_000
                }
            }
            server.expireAccessTokens()

            assertFalse(a.sync())

            assertEquals(1, server.refreshAttempts.size, "the repeat was never sent")
            assertTrue(a.service.state.value.sessionExpired)
        } finally {
            a.close()
        }
    }

    // ---- 11. the fake server's own rules -----------------------------------------------------------------------------------------------------

    @Test
    fun theFakeServerJudgesTheHandoffEndpointsInTheOrderOfTheRealOne() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = syncedAccount(server) // encryption is off
        try {
            val api = SyncApi(server.client())
            val token = checkNotNull(a.storedAccessToken())
            val badKey = runCatching { api.createHandoff(server.baseUrl, token, "short") }.exceptionOrNull() as SyncApiException
            assertEquals(422, badKey.status, "the commitment is judged before e2ee_not_enabled")
            val notEnabled = runCatching { api.createHandoff(server.baseUrl, token, dev.shinsou.kmp.crypto.e2ee.Base64Url.encode(ByteArray(32) { 1 })) }.exceptionOrNull()
            assertEquals("e2ee_not_enabled", (notEnabled as SyncApiException).code)
            val poll = runCatching { api.getHandoff(server.baseUrl, token, "not-a-uuid") }.exceptionOrNull() as SyncApiException
            assertEquals(404, poll.status, "the id in the path is parsed first")
            // Only creating checks that encryption is on: the others answer as usual (an unknown mailbox is not found, the list is empty).
            val unknown = runCatching { api.getHandoff(server.baseUrl, token, java.util.UUID.randomUUID().toString()) }.exceptionOrNull()
            assertEquals(404, (unknown as SyncApiException).status)
            assertTrue(api.listHandoffs(server.baseUrl, token).isEmpty())
            val deliver = runCatching { api.deliverHandoff(server.baseUrl, token, "not-a-uuid", "x") }.exceptionOrNull() as SyncApiException
            assertEquals(404, deliver.status)
        } finally {
            a.close()
        }
    }
}

/** The fifteenth review: a refused record is matched to its result by the position in the request, not by the kind and key the answer echoes. */
class SyncV3PushByPositionTest {
    @Test
    fun aRefusedRecordIsFoundByItsPositionEvenWhenTheAnswerEchoesGarbledKeys() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = plainDevice(server)
        try {
            a.favorite(0)
            server.mangleResultKeys = true // the keys in the answer do not match what was sent
            server.unknownKinds += SyncKinds.LIBRARY // the server refuses library records as `rejected:invalid_record`

            a.sync()

            val library = a.store.recordKeys(SyncKinds.LIBRARY).map { checkNotNull(a.store.loadRecord(SyncKinds.LIBRARY, it)) }
            assertTrue(library.isNotEmpty() && library.all { it.rejectReason == "invalid_record" }, "the library record is the refused one: ${library.map { it.rejectReason }}")
            val others = a.store.recordKeys(SyncKinds.UNIT).map { checkNotNull(a.store.loadRecord(SyncKinds.UNIT, it)) }
            assertTrue(others.none { it.rejectReason != null }, "and no other record was taken for it")
        } finally {
            a.close()
        }
    }
}
