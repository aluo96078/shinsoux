package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.crypto.SodiumPrimitives
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** ADR-0015 §11.16.3 and §11.16.8: the full pull is a snapshot plus a catch-up; absence is judged only after both. */
class SyncV3FullPullSnapshotTest {
    /** An account with [favourites] favourite titles, synced, a small page size, and a clock the test can move. */
    private suspend fun account(server: FakeSyncServer, favourites: Int = 5): TestDevice {
        val a = plainDevice(server, titles = favourites + 1)
        repeat(favourites) { a.favorite(it) }
        check(a.sync())
        server.pageLimit = 3
        return a
    }

    private fun firstLibraryKeySent(server: FakeSyncServer): String? =
        server.pulledRecords.firstOrNull { it.startsWith("${SyncKinds.LIBRARY}:") }?.removePrefix("${SyncKinds.LIBRARY}:")?.substringBeforeLast('@')

    private fun pullStarts(server: FakeSyncServer) = server.pullRequests.count { it == "since=0 pull=-" }

    @Test
    fun aRecordDeletedDuringTheFullPullIsPrunedAfterTheCatchUp() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = account(server)
        try {
            val before = a.favorites().size
            server.pulledRecords.clear()
            server.pullRequests.clear()
            var done = false
            server.beforePage = { since ->
                val key = firstLibraryKeySent(server)
                if (since > 0 && !done && key != null) {
                    done = true
                    server.deleteRecord("alice", SyncKinds.LIBRARY, key, "${System.currentTimeMillis() + 5_000}:0:other")
                }
            }
            a.oweReconciliation(ReconcileReason.Commit)

            assertTrue(a.sync())

            assertTrue(done, "the other device deleted a record that page 1 had already sent")
            assertEquals(before - 1, a.favorites().size, "the catch-up delivered the tombstone")
            assertNull(a.store.meta(SyncV3Service.META_FULL_PULL))
            assertEquals(1, pullStarts(server), server.pullRequests.toString())
        } finally {
            a.close()
        }
    }

    @Test
    fun aTombstoneCollectedBeforeTheCatchUpReadsItMakesTheCatchUp410AndThePullStartsOver() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = account(server)
        try {
            val before = a.favorites().size
            server.pulledRecords.clear()
            server.pullRequests.clear()
            var done = false
            server.beforePage = { since ->
                val key = firstLibraryKeySent(server)
                if (since > 0 && !done && key != null) {
                    done = true
                    server.deleteRecord("alice", SyncKinds.LIBRARY, key, "${System.currentTimeMillis() + 5_000}:0:other")
                    server.gcTombstones("alice", 0)
                }
            }
            a.oweReconciliation(ReconcileReason.Commit)

            assertTrue(a.sync())

            assertEquals(listOf("floor"), server.goneReasons, "the catch-up started below the floor")
            assertEquals(2, pullStarts(server), "restarts == 1")
            assertEquals(before - 1, a.favorites().size, "after the restart the record is not in `seen` and is pruned")
        } finally {
            a.close()
        }
    }

    @Test
    fun collectingOldTombstonesDuringTheSnapshotDoesNotStopIt() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = account(server)
        try {
            val key = libraryKeys(server).first()
            server.deleteRecord("alice", SyncKinds.LIBRARY, key, "${System.currentTimeMillis() + 5_000}:0:other")
            val before = a.favorites().size
            var done = false
            server.beforePage = { since ->
                if (since > 0 && !done) {
                    done = true
                    server.gcTombstones("alice", 0) // the old tombstone goes while the snapshot is read
                }
            }
            a.oweReconciliation(ReconcileReason.Commit)

            assertTrue(a.sync())

            assertTrue(done)
            assertTrue(server.goneReasons.isEmpty(), "a snapshot page never meets the floor: ${server.goneReasons}")
            assertEquals(before - 1, a.favorites().size, "the record whose tombstone was collected is not in `seen` and is pruned")
        } finally {
            a.close()
        }
    }

    @Test
    fun aRecordChangedDuringTheSnapshotArrivesInTheCatchUpAndIsSeen() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = account(server)
        try {
            val before = a.favorites()
            val last = libraryKeys(server).last()
            server.pulledRecords.clear()
            server.pullRequests.clear()
            var done = false
            server.beforePage = { since ->
                if (since > 0 && !done) {
                    done = true
                    server.bumpRecord("alice", SyncKinds.LIBRARY, last) // its seq moves above the snapshot's bound
                }
            }
            a.oweReconciliation(ReconcileReason.Commit)

            assertTrue(a.sync())

            assertTrue(done)
            assertEquals(before, a.favorites(), "it was seen (in the catch-up), so it was not pruned")
            assertTrue(server.pulledRecords.any { it.startsWith("${SyncKinds.LIBRARY}:$last@") })
        } finally {
            a.close()
        }
    }

    @Test
    fun afterAFullPullWhoseNewestRecordsWereCollectedTheNextIncrementalPullIsNot410() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = account(server)
        try {
            val newest = libraryKeys(server).last()
            server.deleteRecord("alice", SyncKinds.LIBRARY, newest, "${System.currentTimeMillis() + 5_000}:0:other")
            server.gcTombstones("alice", 0)
            a.oweReconciliation(ReconcileReason.Commit)

            assertTrue(a.sync())
            val cursor = a.store.meta(SyncV3Service.META_CURSOR)?.toLong()
            server.goneReasons.clear()
            assertTrue(a.sync())

            assertEquals(server.checkpointForTest(), cursor, "the watermark is the snapshot's checkpoint, not the last record's seq")
            assertTrue(server.goneReasons.isEmpty(), "the next incremental pull is not 410: ${server.goneReasons}")
        } finally {
            a.close()
        }
    }

    @Test
    fun aCursorReplayedWithAnotherSinceOrFromAnotherDeviceIs400AndThePullStartsOver() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = account(server)
        val b = TestDevice(server, "B")
        try {
            b.signIn()
            val api = SyncApi(server.client())
            val aToken = checkNotNull(a.storedAccessToken())
            val bToken = checkNotNull(b.storedAccessToken())
            val first = api.changes(server.baseUrl, aToken, 0, "none:0")
            val cursor = checkNotNull(first.pullCursor)
            val other = runCatching { api.changes(server.baseUrl, aToken, first.nextSince + 1, "none:0", cursor) }.exceptionOrNull()
            assertEquals("pull_cursor_invalid", (other as SyncApiException).code)
            val foreign = runCatching { api.changes(server.baseUrl, bToken, first.nextSince, "none:0", cursor) }.exceptionOrNull()
            assertEquals(400, (foreign as SyncApiException).status)

            // The same replay as a resumed position of the app: the pull starts over and finishes.
            a.store.setMeta(SyncV3Service.META_FULL_PULL, """{"v":3,"phase":"snapshot","since":${first.nextSince + 1},"cursor":"$cursor","epoch":0}""")
            server.pullRequests.clear()
            a.oweReconciliation(ReconcileReason.KeepAll)
            assertTrue(a.sync())
            assertTrue(pullStarts(server) >= 1)
            assertNull(a.store.meta(SyncV3Service.META_FULL_PULL))
        } finally {
            a.close()
            b.close()
        }
    }

    @Test
    fun aResumedFullPullWithAnExpiredCursorClearsItsPositionAndSeenAndStartsFromZero() = runBlocking<Unit> {
        val server = FakeSyncServer()
        var now = System.currentTimeMillis()
        server.nowMillis = { now }
        val a = account(server)
        try {
            val api = SyncApi(server.client())
            val first = api.changes(server.baseUrl, checkNotNull(a.storedAccessToken()), 0, "none:0")
            a.store.setMeta(SyncV3Service.META_FULL_PULL, """{"v":3,"phase":"snapshot","since":${first.nextSince},"cursor":"${first.pullCursor}","epoch":0}""")
            now += 2 * 3_600_000L
            server.pullRequests.clear()
            a.oweReconciliation(ReconcileReason.KeepAll)

            assertTrue(a.sync())

            assertTrue("pull_expired" in server.goneReasons, server.goneReasons.toString())
            assertNull(a.store.meta(SyncV3Service.META_FULL_PULL), "no position is left behind")
            assertEquals(1, pullStarts(server), "it began again from zero")
        } finally {
            a.close()
        }
    }

    @Test
    fun aSameEpoch410DuringTheCatchUpRestartsTheWholePull() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = account(server)
        try {
            server.raiseFloor("alice")
            a.store.setMeta(SyncV3Service.META_FULL_PULL, """{"v":3,"phase":"catchup","since":1,"epoch":0}""")
            server.pullRequests.clear()
            a.oweReconciliation(ReconcileReason.KeepAll)

            assertTrue(a.sync())

            assertEquals(listOf("floor"), server.goneReasons)
            assertEquals(1, pullStarts(server))
            assertNull(a.store.meta(SyncV3Service.META_FULL_PULL))
        } finally {
            a.close()
        }
    }

    @Test
    fun anEpochChangeDuringTheFullPullDropsThePosition() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = account(server)
        try {
            var calls = 0
            // Another device turns encryption on while the snapshot is being read: the next page is refused with 409 e2ee_state_mismatch.
            server.beforePage = { since -> if (since > 0 && ++calls == 1) server.forceEncryption("alice", "e2ee") }
            a.oweReconciliation(ReconcileReason.KeepAll)

            a.sync()

            assertTrue(calls >= 1)
            assertNull(a.store.meta(SyncV3Service.META_FULL_PULL), "the position is not kept across an epoch change")
        } finally {
            a.close()
        }
    }

    @Test
    fun aFullPullStoppedInTheCatchUpResumesTheCatchUpForANonDestructiveReconcile() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = account(server)
        try {
            a.store.setMeta(SyncV3Service.META_FULL_PULL, """{"v":3,"phase":"catchup","since":2,"epoch":0}""")
            server.pullRequests.clear()
            a.oweReconciliation(ReconcileReason.KeepAll)

            assertTrue(a.sync())

            assertEquals("since=2 pull=-", server.pullRequests.first(), "it went on from where it was")
        } finally {
            a.close()
        }
    }

    @Test
    fun aDestructiveReconcileStartsOverFromZeroAfterARestart() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = account(server)
        try {
            a.store.setMeta(SyncV3Service.META_FULL_PULL, """{"v":3,"phase":"catchup","since":2,"epoch":0}""")
            server.pullRequests.clear()
            a.oweReconciliation(ReconcileReason.Commit)

            assertTrue(a.sync())

            assertEquals("since=0 pull=-", server.pullRequests.first(), "the `seen` set is not persisted, so it starts over")
        } finally {
            a.close()
        }
    }

    @Test
    fun anOldFormatOfThePositionIsDropped() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = account(server)
        try {
            a.store.setMeta(SyncV3Service.META_FULL_PULL, "pc-1|2")
            server.pullRequests.clear()
            a.oweReconciliation(ReconcileReason.KeepAll)

            assertTrue(a.sync())

            assertEquals("since=0 pull=-", server.pullRequests.first())
        } finally {
            a.close()
        }
    }

    @Test
    fun withoutAPullCheckpointTheLastNextSinceIsTheCheckpoint() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = account(server)
        try {
            server.legacyFullPull = true
            a.oweReconciliation(ReconcileReason.KeepAll)

            assertTrue(a.sync())

            val newest = server.newestRecordSeqForTest()
            assertEquals(newest, a.store.meta(SyncV3Service.META_CURSOR)?.toLong(), "the last page's nextSince")
            assertFalse(a.service.state.value.sessionExpired)
            assertNotNull(a.store.meta(SyncV3Service.META_CURSOR))
            assertNotEquals(0L, newest)
        } finally {
            a.close()
        }
    }

    @Test
    fun aCursorOfAnEarlierSessionOfTheSameDeviceIs400() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        // A fixed installation: signing in again takes the same device row over, in a session of its own.
        val a = plainDevice(server, installationIds = InMemorySyncInstallationIdStore())
        try {
            repeat(4) { a.favorite(it) }
            assertTrue(a.sync())
            server.pageLimit = 3
            val api = SyncApi(server.client())
            val first = api.changes(server.baseUrl, checkNotNull(a.storedAccessToken()), 0, "none:0")
            val cursor = checkNotNull(first.pullCursor)

            a.signIn() // the same device, a new session (the old tokens end)

            val replay = runCatching { api.changes(server.baseUrl, checkNotNull(a.storedAccessToken()), first.nextSince, "none:0", cursor) }.exceptionOrNull()
            assertEquals("pull_cursor_invalid", (replay as SyncApiException).code)
        } finally {
            a.close()
        }
    }
}
