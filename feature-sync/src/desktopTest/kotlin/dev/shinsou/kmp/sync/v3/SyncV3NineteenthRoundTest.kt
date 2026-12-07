package dev.shinsou.kmp.sync.v3

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The nineteenth review (ADR-0015, "第十九輪"): the installation secret, unverifiable removals, resumed scans, a held slot, refused catch-ups, back-off. */
class SyncV3NineteenthRoundTest {
    private fun TestDevice.deviceId() = store.meta(SyncV3Service.META_SYNC_DEVICE_ID)

    // ---- 1. the installation secret does not depend on the grace period ----------------------------------------------------------------------

    @Test
    fun aBoundDeviceOnAServerWithNoGraceSendsItsSecretAndALostAnswerDoesNotRevokeIt() = runBlocking<Unit> {
        val server = FakeSyncServer()
        server.refreshGraceMillis = 0
        val a = syncedAccount(server, InMemorySyncInstallationIdStore())
        try {
            val device = a.deviceId()
            server.dropRefreshResponses = 1
            server.expireAccessTokens()

            assertFalse(a.sync())

            assertTrue(server.refreshSecrets.isNotEmpty() && server.refreshSecrets.all { it != null }, "every send carried the secret: ${server.refreshSecrets}")
            assertEquals(listOf("refresh_retry_expired"), server.refreshCodes, "the repeat was refused without revoking")
            a.signIn(register = false)
            assertEquals(device, a.deviceId(), "the device was not revoked")
        } finally {
            a.close()
        }
    }

    // ---- 2. a removal that cannot be verified is unknown, not alive --------------------------------------------------------------------------

    @Test
    fun aTombstoneWithAGarbledClockNeverAddsALocalTitleToTheLibraryAndNeverDeletesIt() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = plainDevice(server, titles = 4)
        val b = plainDevice(server, "B", register = false, titles = 4)
        try {
            a.favorite(0)
            assertTrue(a.sync())
            val key = server.accountRecords("alice").keys.first { it.first == SyncKinds.LIBRARY }
            server.deleteRecord("alice", key.first, key.second, "${System.currentTimeMillis() + 1_000}:0:devX")
            server.garbleClocksOf = key
            assertEquals(emptyList(), b.favorites())

            b.sync()

            assertEquals(emptyList(), b.favorites(), "the unverifiable removal did not turn into a favourite")
            assertEquals(4, b.repository.currentSnapshot.mangas.size, "and nothing was deleted")
            val seen = HashSet<String>()
            b.service.pullerForTest.pullAll(fromZero = true, seen = seen)
            assertTrue("${key.first}\u0000${key.second}" in seen, "the key was seen: a reconciliation does not prune it ($seen)")
            assertEquals(4, b.repository.currentSnapshot.mangas.size)
        } finally {
            a.close()
            b.close()
        }
    }

    // ---- 3. an old resumed position carries no scan evidence ----------------------------------------------------------------------------------

    @Test
    fun aResumedPositionOfTheOldFormatIsRescannedFromZeroAndTheFloorStaysUntrustedWhileAClockIsUnreadable() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = plainDevice(server, titles = 4)
        try {
            repeat(3) { a.favorite(it) }
            assertTrue(a.sync())
            a.store.establishAcknowledgedFloor()
            a.store.markAcknowledgedFloorUntrusted()
            server.garbleClocksOf = server.accountRecords("alice").keys.first { it.first == SyncKinds.LIBRARY }
            // A position written before scan evidence was kept (v2): the catch-up from the newest row, where nothing is left to read.
            val newest = server.newestRecordSeqForTest()
            a.store.setMeta(
                SyncV3Service.META_FULL_PULL,
                """{"phase":"catchup","since":$newest,"cursor":null,"epoch":0,"v":2,"legacy":false}""",
            )
            server.pullRequests.clear()

            a.service.pullerForTest.pullAll(fromZero = true, seen = HashSet(), resume = true)

            assertTrue(server.pullRequests.first().startsWith("since=0"), "rescanned from zero: ${server.pullRequests}")
            assertTrue(a.store.acknowledgedFloorUntrusted(), "the unreadable clock keeps the floor untrusted")
        } finally {
            a.close()
        }
    }

    // ---- 4. a sign-in holds its slot before the server is asked --------------------------------------------------------------------------------

    @Test
    fun aSecondSignInWithNoWritableSlotNeverReachesTheServerAndTheFirstSignInStillSyncs() = runBlocking<Unit> {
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
            server.dropRefreshResponses = 3
            server.expireAccessTokens()
            assertFalse(a.sync())
            assertFalse(a.sync())
            withTimeout(10_000) { entered.await() }
            withTimeout(10_000) { a.signIn(register = false) } // the first new sign-in takes the free slot
            val logins = server.requests.count { it.contains("/auth/login") }

            val failure = runCatching { withTimeout(5_000) { a.signIn(register = false) } }.exceptionOrNull()

            assertNotNull(failure, "no slot is free")
            assertEquals(logins, server.requests.count { it.contains("/auth/login") }, "the server was not asked")
            assertTrue(a.sync(), "the first sign-in is intact")
            release.complete(Unit)
            a.service.sessionTokensForTest.awaitCleanupForTest()
        } finally {
            a.close()
        }
    }

    // ---- 5. a refused catch-up inside the reconciliation of beforeSync -------------------------------------------------------------------------------

    @Test
    fun aCatchUpRefusedInsideTheReconciliationMakesTheCycleAFailedOne() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = plainDevice(server, titles = 4)
        try {
            repeat(3) { a.favorite(it) }
            assertTrue(a.sync())
            server.legacyFullPull = true
            server.pullCursorsEnabled = false
            server.raiseFloorBeyondNewest("alice")
            a.store.setMeta(SyncV3Service.META_CURSOR, "0")
            a.oweReconciliation(ReconcileReason.KeepAll)
            // After the first refusal the server serves everything again: only the reconciliation (inside beforeSync) meets the 410.
            server.onResponse = { if (server.goneCount > 0) server.lowerFloorForTest() }

            assertFalse(a.sync(), "the refusal belongs to this round")
        } finally {
            server.onResponse = null
            a.close()
        }
    }

    // ---- 6. the identifier of a parent token survives a 429 ------------------------------------------------------------------------------------------

    @Test
    fun aRateLimitedFirstRefreshKeepsItsIdentifierAndWaitsForTheBackOffAfterARestart() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = syncedAccount(server, InMemorySyncInstallationIdStore())
        try {
            server.rateLimitRefreshes = 1
            server.expireAccessTokens()
            assertFalse(a.sync())
            val first = server.refreshAttemptIdsSeen.last()
            assertNotNull(first)
            assertEquals(1, server.refreshAttempts.size)

            // A restart forgets the in-memory limit; the record still says not before: nothing is sent.
            a.restart().start()
            assertFalse(a.sync())
            assertEquals(1, server.refreshAttempts.size, "still inside the back-off: nothing was sent")

            a.clockOffsetMillis = 40_000L
            assertTrue(a.sync())

            assertEquals(2, server.refreshAttempts.size)
            assertEquals(first, server.refreshAttemptIdsSeen.last(), "the same identifier before and after the back-off")
            assertNull(a.store.meta(SyncSessionTokens.META_REFRESH_ATTEMPT).takeIf { RefreshAttempt.parse(it)?.unprocessed == true }, "and the record is not stuck on unprocessed")
        } finally {
            a.close()
        }
    }
}
