package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.crypto.SodiumPrimitives
import dev.shinsou.kmp.sync.v3.e2ee.E2eeMode
import dev.shinsou.kmp.sync.v3.e2ee.SyncCipher
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The seventeenth review (ADR-0015, "第十七輪"): the full pull from zero, the clock floor, restarts and refresh, lifecycle, cleanup, the retry timer. */
class SyncV3SeventeenthRoundTest {
    private fun TestDevice.libraryFavourites() = repository.currentSnapshot.mangas.filter { it.favorite }.map { it.title }.sorted()

    // ---- 1. a pull from zero never writes a cursor the server will refuse -----------------------------------------------------------------

    @Test
    fun aLegacyLastPageNeverWritesACursorBelowTheFloorAndTheNextRoundStillPullsTheNewRecord() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = plainDevice(server, titles = 6)
        try {
            repeat(4) { a.favorite(it) }
            assertTrue(a.sync())
            // An old server (no snapshot, no cursor); its newest tombstone was collected: the floor is one above the newest live row (500 live rows, floor 501).
            server.legacyFullPull = true
            server.pullCursorsEnabled = false
            server.pageLimit = 3
            server.raiseFloorBeyondNewest("alice")
            a.store.setMeta(SyncV3Service.META_CURSOR, "0")

            a.sync()

            val cursor = a.store.meta(SyncV3Service.META_CURSOR)?.toLong() ?: 0L
            assertTrue(cursor == 0L || cursor >= server.floorForTest(), "the last page's position was not written: $cursor (floor ${server.floorForTest()})")
            assertEquals(0L, cursor, "an unconfirmed position stays unwritten")

            // A newer record (the 501st) reaches the server; the next round must still read it.
            val key = server.accountRecords("alice").keys.first { it.first == SyncKinds.LIBRARY }
            server.deleteRecord("alice", key.first, key.second, "${System.currentTimeMillis() + 60_000}:0:devB")
            server.pageLimit = Int.MAX_VALUE
            a.sync()

            assertFalse(a.service.state.value.sessionExpired)
            assertEquals(3, a.libraryFavourites().size, "the newer record was pulled in the next round")
        } finally {
            a.close()
        }
    }

    @Test
    fun aPullFromZeroOnAServerThatServesTheCatchUpWritesTheCursorOnlyAfterIt() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = plainDevice(server, titles = 4)
        try {
            repeat(3) { a.favorite(it) }
            assertTrue(a.sync())
            server.legacyFullPull = true
            server.pullCursorsEnabled = false
            a.store.setMeta(SyncV3Service.META_CURSOR, "0")
            server.pullRequests.clear()

            assertTrue(a.sync())

            // The last page's position was asked for as a catch-up request (it answered, no 410) before it was kept.
            assertTrue(server.pullRequests.count { it.startsWith("since=") } >= 2, "page and catch-up: ${server.pullRequests}")
            assertTrue((a.store.meta(SyncV3Service.META_CURSOR)?.toLong() ?: 0L) > 0L)
        } finally {
            a.close()
        }
    }

    // ---- 2. the clock floor counts every clock the server states --------------------------------------------------------------------------

    @Test
    fun aBlindedRecordThatCannotBeOpenedStillRaisesTheClockFloor() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = TestDevice(server, "A")
        repeat(4) { t ->
            val manga = a.repository.upsertManga(a.fixtures.manga("t$t", "Title $t", favorite = false))
            a.repository.upsertChapters(a.fixtures.chapters(manga.id, "t$t", listOf("u1")))
        }
        try {
            a.signIn(register = true)
            a.favorite(0)
            assertTrue(a.sync())
            a.service.e2ee.enable(E2eeMode.Blinded)
            assertTrue(a.sync())
            // The newest edit of the account carries the highest clock, and its record cannot be named any more (ident damaged, no local mapping).
            a.clockOffsetMillis = 120_000
            a.favorite(1)
            assertTrue(a.sync())
            a.clockOffsetMillis = 0
            fun millisOf(clock: String) = clock.substringBefore(':').toLong()
            val local = a.store.recordKeys(SyncKinds.LIBRARY)
            val newest = local.maxBy { key -> checkNotNull(a.store.loadRecord(SyncKinds.LIBRARY, key)).state.fields.values.maxOf { millisOf(it.clock) } }
            val wire = checkNotNull(a.store.remoteKey(SyncKinds.LIBRARY, newest)).remoteKey
            val stated = server.accountRecords("alice").getValue(SyncKinds.LIBRARY to wire).fields.values.maxOf { millisOf(it.clock) }
            server.tamperField("alice", SyncKinds.LIBRARY, wire, SyncCipher.IDENT_FIELD)
            a.store.clearRemoteKeys()
            a.store.setMeta("ack_floor", null)
            a.store.setMeta("ack_floor_complete", null)

            a.service.pullerForTest.pullAll(fromZero = true, seen = HashSet())

            val floor = checkNotNull(a.store.acknowledgedClockFloor())
            assertTrue(floor.first >= stated, "the floor ${floor.first} covers the clock the skipped record states ($stated)")
        } finally {
            a.close()
        }
    }

    @Test
    fun aRecordWhoseClockCannotBeReadLeavesTheFloorIncompleteAndTheClockAndEditsAlone() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = plainDevice(server, titles = 5)
        try {
            repeat(3) { a.favorite(it) }
            assertTrue(a.sync())
            // An edit made while the device's time was two days on (its clock is far ahead of real time now), not yet pushed.
            a.clockOffsetMillis = 2L * 24 * 60 * 60_000
            a.favorite(3)
            a.clockOffsetMillis = 0L
            val before = a.store.allDirty().map { it.clock }.toSet()
            assertTrue(before.isNotEmpty())
            // The server states a record without the clock of one of its fields.
            server.omitClockOf = server.accountRecords("alice").keys.first { it.first == SyncKinds.LIBRARY }
            a.store.setMeta("ack_floor_complete", null)

            a.sync()

            assertTrue(a.store.acknowledgedFloorUntrusted(), "the unreadable clock marks the floor as incomplete")
            assertFalse(a.store.acknowledgedFloorEstablished(), "no floor is established over it")
            // The edits were not given new clocks (the server may refuse them for now: that is the same as before this device's time was corrected).
            val kinds = listOf(SyncKinds.LIBRARY, SyncKinds.UNIT, SyncKinds.PROGRESS, SyncKinds.HISTORY, SyncKinds.CATEGORY)
            val kept = kinds.flatMap { kind ->
                a.store.recordKeys(kind).flatMap { key -> checkNotNull(a.store.loadRecord(kind, key)).state.let { st -> st.fields.values.map { it.clock } + listOfNotNull(st.deleted?.clock, st.cleared) } }
            }.toSet()
            assertTrue(kept.containsAll(before), "the pending edits keep their clocks: $before in $kept")
        } finally {
            a.close()
        }
    }

    // ---- 3. a restart never repeats a refresh of unknown outcome; the deadline is checked at the transport -------------------------------

    @Test
    fun aDeadlinePassingAfterTheLastLookButBeforeTheEngineStopsTheRepeat() = runBlocking<Unit> {
        val server = FakeSyncServer()
        server.attemptIdsSupported = false // an old server: the seventeenth round's rules
        var now = 1_000L
        val a = TestDevice(server, "A").also { it.monotonic = { now } }
        a.installationIds = InMemorySyncInstallationIdStore()
        a.restart()
        try {
            repeat(3) { t ->
                val manga = a.repository.upsertManga(a.fixtures.manga("t$t", "Title $t", favorite = false))
                a.repository.upsertChapters(a.fixtures.chapters(manga.id, "t$t", listOf("u1")))
            }
            a.signIn(register = true)
            a.favorite(0)
            assertTrue(a.sync())
            server.dropRefreshResponses = 1
            // The first (lost) request is handled; the repeat then passes the last look in the service and stalls in the HTTP client's queue for a minute.
            server.beforeRefresh = {
                server.beforeRefresh = null
                server.beforeEngineRefresh = {
                    server.beforeEngineRefresh = null
                    now += 60_000
                }
            }
            server.expireAccessTokens()

            assertFalse(a.sync())

            assertEquals(1, server.refreshAttempts.size, "the repeat never reached the server")
            assertTrue(a.service.state.value.sessionExpired)
        } finally {
            a.close()
        }
    }

    // ---- 4. lifecycle edges are one critical section ------------------------------------------------------------------------------------

    @Test
    fun anOlderBackgroundEdgeArrivingLateNeverWritesBackgroundOverANewerForeground() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            a.service.onBackground(5)
            a.service.onForeground(6)
            assertTrue(a.service.inForeground)

            a.service.onBackground(5)
            a.service.prepareBackground(5)

            assertTrue(a.service.inForeground, "the late edge of sequence 5 changed nothing")
        } finally {
            a.close()
        }
    }

    @Test
    fun edgesRacingOnManyThreadsEndInTheStateOfTheNewestSequence() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            repeat(5) { round ->
                val base = round * 100L
                val sequences = (1L..41L).shuffled()
                withContext(Dispatchers.Default) {
                    sequences.map { seq ->
                        async {
                            // Odd sequences: foreground; even: background; the newest (41) is a foreground edge.
                            if (seq % 2L == 1L) a.service.onForeground(base + seq) else a.service.onBackground(base + seq)
                        }
                    }.awaitAll()
                }
                assertTrue(a.service.inForeground, "round $round: the newest edge (a foreground) decides")
            }
        } finally {
            a.close()
        }
    }

    // ---- 5. a stuck cleanup never holds the sign-in lock or takes the new credentials ----------------------------------------------------------

    @Test
    fun aStuckCleanupOfAnExpiredSignInNeitherBlocksANewSignInNorDeletesItsCredentials() = runBlocking<Unit> {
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
            assertEquals("0", a.store.meta(SyncV3Service.META_SIGNED_IN))
            withTimeout(10_000) { entered.await() }

            // The removal of the dead slot hangs; a sign-in goes through anyway (it is not behind the removal) and writes somewhere else.
            withTimeout(10_000) { a.signIn(register = false) }
            val newSlot = SessionSlots.slotKey(checkNotNull(a.store.meta(SyncV3Service.META_SESSION_SLOT)))
            assertTrue(newSlot != oldSlot, "the new sign-in does not write into the slot that is being removed")

            release.complete(Unit)
            a.service.sessionTokensForTest.awaitCleanupForTest()
            assertNotNull(a.keyValues.getString(newSlot), "the late removal did not take the new sign-in's credentials")
            assertNull(a.keyValues.getString(oldSlot), "the dead slot is gone")
            assertTrue(a.sync(), "and the new sign-in works")
        } finally {
            a.close()
        }
    }

    // ---- 6. a timer's cycle that fails for now is scheduled again ----------------------------------------------------------------------------

    @Test
    fun aTimerCycleThatFailsTransientlyWhileTheReconciliationIsStillOwedSchedulesTheNextTry() = runBlocking<Unit> {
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
            assertTrue(a.service.scheduledForTest.last() > System.currentTimeMillis(), "after a backoff, not at once")
            assertNotNull(a.reconciliationDue(), "the obligation is still owed")
        } finally {
            server.beforePage = null
            a.close()
        }
    }
}
