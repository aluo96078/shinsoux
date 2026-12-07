package dev.shinsou.kmp.sync.v3

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The eighteenth review (ADR-0015, "第十八輪"): malformed clocks, an interrupted scan, the refused catch-up, cleanup ownership, the retry timer, queued lifecycle cycles. */
class SyncV3EighteenthRoundTest {
    private fun TestDevice.recordClocks(): List<String> =
        listOf(SyncKinds.LIBRARY, SyncKinds.UNIT, SyncKinds.PROGRESS, SyncKinds.HISTORY, SyncKinds.CATEGORY).flatMap { kind ->
            store.recordKeys(kind).flatMap { key ->
                checkNotNull(store.loadRecord(kind, key)).state.let { st -> st.fields.values.map { it.clock } + listOfNotNull(st.deleted?.clock, st.cleared) }
            }
        }

    private fun isReadable(clock: String) = runCatching { SyncClock.parse(clock) }.isSuccess

    // ---- 1. a malformed clock never gets into the merge ----------------------------------------------------------------------------------

    @Test
    fun aMalformedClockFromTheServerIsNotAppliedAndTheLocalStateAndEditingStayUsable() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = plainDevice(server, titles = 4)
        try {
            a.favorite(0)
            a.favorite(1)
            assertTrue(a.sync())
            val key = server.accountRecords("alice").keys.first { it.first == SyncKinds.LIBRARY }
            val before = checkNotNull(a.store.loadRecord(key.first, key.second)).state
            // The clock is not merely missing: it is a string that is not a clock (also on the removal register and floor, when there are any).
            server.garbleClocksOf = key

            withTimeout(20_000) { a.service.pullerForTest.pullAll(fromZero = true, seen = HashSet()) }

            assertTrue(a.recordClocks().all(::isReadable), "no malformed clock reached the database: ${a.recordClocks().filterNot(::isReadable)}")
            assertEquals(before, checkNotNull(a.store.loadRecord(key.first, key.second)).state, "what the server said wrongly did not change the local record")
            assertTrue(a.store.acknowledgedFloorUntrusted(), "and the floor is marked as not covering the account")

            // The user edits the same title: the promotion before the pull must not fail, and the edit goes out.
            a.favorite(0)
            assertTrue(withTimeout(20_000) { a.sync() }, "editing the field after it met a malformed clock still syncs")
        } finally {
            a.close()
        }
    }

    @Test
    fun aMalformedClockThatIsAlreadyStoredNeverMakesPromotionFailForGood() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = plainDevice(server, titles = 4)
        try {
            a.favorite(0)
            assertTrue(a.sync())
            val key = a.store.recordKeys(SyncKinds.LIBRARY).first()
            val stored = checkNotNull(a.store.loadRecord(SyncKinds.LIBRARY, key))
            // Data written by an earlier version, before clocks were checked.
            val broken = stored.copy(
                state = stored.state.copy(
                    fields = stored.state.fields.mapValues { it.value.copy(clock = "9:x:broken") },
                    deleted = stored.state.deleted?.copy(clock = "garbage"),
                    cleared = "garbage".takeIf { stored.state.cleared != null },
                ),
            )
            a.store.saveRecord(broken)

            a.favorite(0)

            assertTrue(a.sync(), "the edit is promoted over the unreadable clocks")
            assertTrue(a.recordClocks().all(::isReadable), "and the record carries readable clocks again: ${a.recordClocks().filterNot(::isReadable)}")
        } finally {
            a.close()
        }
    }

    // ---- 2. an interrupted full pull never gives the floor back its trust -----------------------------------------------------------------

    @Test
    fun aFullPullThatStopsHalfWayLeavesTheFloorUntrustedAndTheEditsAloneUntilAFullScanReadsEveryClock() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = plainDevice(server, titles = 6)
        try {
            repeat(4) { a.favorite(it) }
            assertTrue(a.sync())
            a.store.establishAcknowledgedFloor() // an earlier complete scan established it
            // An incremental pull met a record without a readable clock: the floor is not trusted any more.
            a.store.markAcknowledgedFloorUntrusted()
            // The device's time ran ahead for one edit, and is right again: a rebase is wanted.
            a.clockOffsetMillis = 2L * 24 * 60 * 60_000
            a.favorite(4)
            a.clockOffsetMillis = 0L
            val before = a.store.allDirty().map { it.clock }.toSet()
            assertTrue(before.isNotEmpty())
            // The rebase's full pull is cut off at its second page.
            server.pageLimit = 2
            var started = false
            var pages = 0
            server.beforePage = { since ->
                if (since == 0L) started = true
                if (started && ++pages == 2) throw java.io.IOException("The connection broke")
            }

            assertFalse(a.sync())

            assertTrue(a.store.acknowledgedFloorUntrusted(), "the interrupted scan did not give the trust back")
            assertTrue(a.recordClocks().toSet().containsAll(before), "no edit was restamped under the floor that is still untrusted")

            // The next cycle reads everything, every clock is readable: trust returns and the clock is corrected.
            server.beforePage = null
            server.pageLimit = Int.MAX_VALUE
            a.sync()
            assertFalse(a.store.acknowledgedFloorUntrusted(), "a complete scan with readable clocks restores the trust")
        } finally {
            a.close()
        }
    }

    @Test
    fun aCompleteScanThatMeetsAnUnreadableClockDoesNotRestoreTheTrust() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = plainDevice(server, titles = 4)
        try {
            repeat(3) { a.favorite(it) }
            assertTrue(a.sync())
            server.garbleClocksOf = server.accountRecords("alice").keys.first { it.first == SyncKinds.LIBRARY }

            a.service.pullerForTest.pullAll(fromZero = true, seen = HashSet())

            assertTrue(a.store.acknowledgedFloorUntrusted(), "the scan finished but one clock could not be read")
        } finally {
            a.close()
        }
    }

    // ---- 4. a refused catch-up is not a success --------------------------------------------------------------------------------------------

    @Test
    fun aCatchUpThatTheOldServerRefusesKeepsTheObligationAndTheCycleIsNotASuccess() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = plainDevice(server, titles = 4)
        try {
            repeat(3) { a.favorite(it) }
            assertTrue(a.sync())
            // An old server: no snapshot, no cursor. The first batch reads everything in one page, and the page after it (the catch-up from the last row) is refused:
            // the floor is one above the newest live row.
            server.legacyFullPull = true
            server.pullCursorsEnabled = false
            server.raiseFloorBeyondNewest("alice")
            a.store.setMeta(SyncV3Service.META_CURSOR, "0")
            a.oweReconciliation(ReconcileReason.KeepAll)
            val gone = server.goneCount
            server.pullRequests.clear()

            assertFalse(a.sync(), "a cycle whose catch-up was refused is not recorded as a success")

            assertTrue(server.goneCount > gone, "the request after the last page received the 410: ${server.pullRequests}")
            val newest = server.newestRecordSeqForTest()
            assertTrue(server.pullRequests.any { it == "since=$newest pull=-" }, "the catch-up from the last row: ${server.pullRequests}")
            assertNotNull(a.reconciliationDue(), "the obligation is kept")
            assertEquals(0L, a.store.meta(SyncV3Service.META_CURSOR)?.toLong() ?: 0L, "and no cursor was written")
        } finally {
            a.close()
        }
    }

    // ---- 5. a second sign-in never sweeps what the background removal owns -------------------------------------------------------------------

    @Test
    fun aSecondSignInWhileTheFirstExpiredSlotIsStillBeingRemovedNeitherHangsNorLosesCredentials() = runBlocking<Unit> {
        val server = FakeSyncServer()
        server.refreshGraceMillis = 0
        val a = syncedAccount(server, InMemorySyncInstallationIdStore())
        try {
            val oldSlot = SessionSlots.slotKey(checkNotNull(a.store.meta(SyncV3Service.META_SESSION_SLOT)))
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            a.keyValues.beforeRemove = { key ->
                if (key == oldSlot) {
                    entered.complete(Unit)
                    release.await()
                }
            }
            server.dropRefreshResponses = 1
            server.expireAccessTokens()
            assertFalse(a.sync())
            assertFalse(a.sync())
            withTimeout(10_000) { entered.await() }

            // The first new sign-in goes to the other slot.
            withTimeout(10_000) { a.signIn(register = false) }
            val firstSlot = SessionSlots.slotKey(checkNotNull(a.store.meta(SyncV3Service.META_SESSION_SLOT)))
            assertTrue(firstSlot != oldSlot)

            // A second sign-in finds no slot it may write to (the other one is still owed): it fails for now at once; it neither waits for the removal nor removes it.
            val failure = runCatching { withTimeout(5_000) { a.signIn(register = false) } }.exceptionOrNull()
            assertNotNull(failure, "no slot is free while the removal is running")
            assertFalse(failure is TimeoutCancellationException, "and it did not wait for the stuck removal")
            assertNotNull(a.keyValues.getString(firstSlot), "the credentials of the current sign-in are intact")

            release.complete(Unit)
            a.service.sessionTokensForTest.awaitCleanupForTest()
            assertNull(a.keyValues.getString(oldSlot))

            withTimeout(10_000) { a.signIn(register = false) }
            val last = SessionSlots.slotKey(checkNotNull(a.store.meta(SyncV3Service.META_SESSION_SLOT)))
            assertNotNull(a.keyValues.getString(last), "a later sign-in works and keeps its credentials")
            assertTrue(a.sync())
        } finally {
            a.close()
        }
    }

    // ---- 6. the retry timer ---------------------------------------------------------------------------------------------------------------------

    @Test
    fun theTimerThatIsScheduledAfterATransientFailureActuallyRunsAndCompletesTheObligation() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            a.oweReconciliation(ReconcileReason.None)
            a.store.setMeta(META_DEFERRED, SyncWireJson.encodeToString(Deferral.serializer(), Deferral("test", 0L, 1, 0L)))
            server.beforePage = { throw java.io.IOException("The server is down") }

            a.restart().start() // the overdue retry time is scheduled; the timer's cycle fails at its first request

            val deadline = System.currentTimeMillis() + 10_000
            while (System.currentTimeMillis() < deadline && a.service.scheduledForTest.size < 2) delay(50)
            assertTrue(a.service.scheduledForTest.size >= 2, "the failed cycle scheduled the next try: ${a.service.scheduledForTest}")
            val next = a.service.scheduledForTest.last()
            assertTrue(next >= (a.e2eeRetryAt() ?: 0L), "the time installed is not older than the persisted retry time")

            // The server is back: the timer that was installed runs its cycle and the obligation is done.
            server.beforePage = null
            val finish = System.currentTimeMillis() + 15_000
            while (System.currentTimeMillis() < finish && a.reconciliationDue() != null) delay(100)
            assertNull(a.reconciliationDue(), "the second timer ran and finished the reconciliation")
        } finally {
            server.beforePage = null
            a.close()
        }
    }

    private fun TestDevice.e2eeRetryAt(): Long? = service.e2ee.persistedRetryAt()

    // ---- 7. a superseded lifecycle edge does not start a queued cycle -------------------------------------------------------------------------

    @Test
    fun aForegroundCycleQueuedBehindAnotherIsNotRunWhenAnEdgeReplacedItMeanwhile() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var pages = 0
            server.beforePage = {
                pages++
                if (pages == 1) {
                    entered.complete(Unit)
                    runBlocking { release.await() }
                }
            }
            // A cycle is running (stalled in its first request); the foreground edge queues its own behind it.
            val first = launch(Dispatchers.Default) { a.sync() }
            withTimeout(10_000) { entered.await() }
            a.service.onForeground(10)
            // Before the first cycle ends, a newer edge replaces the foreground.
            a.service.prepareBackground(11)

            release.complete(Unit)
            first.join()
            delay(1_000)

            assertEquals(1, pages, "only the running cycle read the server: the queued one saw its edge replaced and did not run")
            assertFalse(a.service.inForeground)
        } finally {
            server.beforePage = null
            a.close()
        }
    }
}
