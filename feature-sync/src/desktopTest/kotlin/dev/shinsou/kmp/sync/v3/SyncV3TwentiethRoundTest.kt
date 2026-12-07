package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.crypto.SodiumPrimitives
import dev.shinsou.kmp.sync.v3.e2ee.E2eeMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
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

/** The twentieth review (ADR-0015, "第二十輪"): the attempt record's two questions, an upgraded sign-in, the passkey's reservation, the unverified keys. */
class SyncV3TwentiethRoundTest {
    private val address = SyncNetworkPolicy.parse("http://127.0.0.1:8787")

    private fun TestDevice.deviceId() = store.meta(SyncV3Service.META_SYNC_DEVICE_ID)

    // ---- 1. a back-off never erases that the token may have been rotated ------------------------------------------------------------------

    private suspend fun rotatedAnswerLostThenRateLimited(server: FakeSyncServer, a: TestDevice) {
        var requests = 0
        server.dropRefreshResponses = 1
        server.beforeRefresh = {
            // The first request is processed and its answer lost; the repeat is answered with 429 before anything is processed.
            if (++requests == 2) server.rateLimitRefreshes = 1
        }
        server.expireAccessTokens()
        assertFalse(a.sync())
        assertEquals(2, server.refreshAttempts.size, "the first (rotated, answer lost) and the repeat (429)")
    }

    @Test
    fun anOldServersRotatedTokenIsNeverPresentedAgainAfterARestartPastTheGraceEvenAfterA429() = runBlocking<Unit> {
        val server = FakeSyncServer()
        server.attemptIdsSupported = false
        var now = System.currentTimeMillis()
        server.nowMillis = { now }
        val a = syncedAccount(server, InMemorySyncInstallationIdStore())
        try {
            val device = a.deviceId()
            rotatedAnswerLostThenRateLimited(server, a)

            now += 5 * 60_000
            a.clockOffsetMillis = 5L * 60_000
            a.restart().start()
            server.expireAccessTokens()
            assertFalse(a.sync())

            assertEquals(2, server.refreshAttempts.size, "the old token was not sent again")
            assertTrue(a.service.state.value.sessionExpired)
            a.signIn(register = false)
            assertEquals(device, a.deviceId(), "the device was never revoked")
        } finally {
            a.close()
        }
    }

    @Test
    fun aNewServersRotatedTokenIsRepeatedWithTheSameIdentifierAfterA429AndARestartPastTheGrace() = runBlocking<Unit> {
        val server = FakeSyncServer()
        var now = System.currentTimeMillis()
        server.nowMillis = { now }
        val a = syncedAccount(server, InMemorySyncInstallationIdStore())
        try {
            val device = a.deviceId()
            rotatedAnswerLostThenRateLimited(server, a)

            now += 5 * 60_000
            a.clockOffsetMillis = 5L * 60_000
            a.restart().start()
            server.expireAccessTokens()
            assertFalse(a.sync())

            assertEquals(3, server.refreshAttempts.size, "the repeat went out")
            assertEquals(1, server.refreshAttemptIdsSeen.toSet().size, "with the same identifier: ${server.refreshAttemptIdsSeen}")
            assertEquals("refresh_retry_expired", server.refreshCodes.last())
            a.signIn(register = false)
            assertEquals(device, a.deviceId(), "the device was not revoked")
        } finally {
            a.close()
        }
    }

    // ---- 7. a refusal's wait is written down, and holds after a restart --------------------------------------------------------------------

    @Test
    fun aRefusedRefreshWaitsForItsBackOffAlsoAfterARestartAndThenKeepsItsIdentifier() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = syncedAccount(server, InMemorySyncInstallationIdStore())
        try {
            server.invalidRefreshes = 1
            server.expireAccessTokens()
            assertFalse(a.sync())
            val first = server.refreshAttemptIdsSeen.last()
            val record = checkNotNull(RefreshAttempt.parse(a.store.meta(SyncSessionTokens.META_REFRESH_ATTEMPT)))
            assertTrue(record.notBefore > System.currentTimeMillis(), "an explicit wait is written down")
            assertTrue(record.unprocessed, "and nothing was processed")

            a.restart().start()
            assertFalse(a.sync())
            assertEquals(1, server.refreshAttempts.size, "inside the wait nothing is sent")

            a.clockOffsetMillis = 40_000L
            assertTrue(a.sync())
            assertEquals(first, server.refreshAttemptIdsSeen.last())
        } finally {
            a.close()
        }
    }

    // ---- 2. an upgraded sign-in without a recorded binding ------------------------------------------------------------------------------------

    @Test
    fun anUpgradedSignInWithNoInstallationRecordRefreshesWithoutASecretAndKeepsItsCredentials() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = syncedAccount(server) // signed in by a build that sent no installation: the server holds no secret for the device
        try {
            // The data of the build before the binding was written down; and the platform's installation store, configured but empty.
            a.store.setMeta(SyncV3Service.META_SIGNIN_INSTALLATION, null)
            a.installationIds = SyncInstallationStore(KeyValueSyncSecretStore(InMemoryKeyValues()), NoLegacyInstallation)
            a.restart().start()
            server.expireAccessTokens()

            assertTrue(a.sync(), "the first refresh after the upgrade works")

            assertFalse(a.service.state.value.sessionExpired)
            assertNotNull(a.storedRefreshToken(), "the credentials are kept")
            assertNull(a.store.meta(SyncV3Service.META_SIGNIN_INSTALLATION), "the binding stays unknown: it is never guessed")
            assertEquals(listOf<String?>(null), server.refreshSecrets.takeLast(1))
        } finally {
            a.close()
        }
    }

    private object NoLegacyInstallation : LegacyInstallationSource {
        override suspend fun readId() = SecureRead.Missing
        override suspend fun readSecret() = SecureRead.Missing
        override suspend fun clear() {}
    }

    // ---- 3. the passkey sign-in's reservation belongs to the work that commits ---------------------------------------------------------------

    @Test
    fun aCancelledPasskeyCallerDoesNotReleaseTheSlotWhileTheCommitIsStillRunning() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val seed = TestDevice(server, "A").also { it.signIn(register = true) }
        val browser = FakePasskeyBrowser(server)
        val b = TestDevice(server, "B", passkeyAuthenticator = browser, installationIds = InMemorySyncInstallationIdStore())
        try {
            b.signIn(register = false)
            val generation = b.store.meta(SyncV3Service.META_LOGIN_GENERATION)
            // A cycle of the signed-in device is held: the commit of the next sign-in has to wait for the cycle lock (outside the session lock).
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            server.beforePage = {
                server.beforePage = null
                entered.complete(Unit)
                runBlocking { release.await() }
            }
            val cycle = launch(Dispatchers.Default) { b.sync() }
            withTimeout(15_000) { entered.await() }
            val caller = launch(Dispatchers.Default) { b.service.passkeys.signInWithPasskey(address) }
            withTimeout(15_000) { while (browser.requests.isEmpty()) delay(20) }
            delay(1_500) // the code is exchanged; the commit is waiting for the cycle lock
            caller.cancel()
            caller.join()

            // The commit goes on in the service's scope and its slot is still reserved: another sign-in is refused at once and the server is not asked.
            val logins = server.requests.count { it.contains("/auth/login") }
            val second = withTimeout(5_000) { b.service.login(address, "alice", "password-123") }
            assertTrue(second.isFailure, "the reservation is still held")
            assertEquals(logins, server.requests.count { it.contains("/auth/login") })

            release.complete(Unit)
            cycle.join()
            withTimeout(15_000) { while (b.store.meta(SyncV3Service.META_LOGIN_GENERATION) == generation) delay(20) }
            withTimeout(15_000) { while (b.service.login(address, "alice", "password-123").isFailure) delay(50) }
            assertTrue(b.service.state.value.signedIn)
        } finally {
            server.beforePage = null
            seed.close()
            b.close()
        }
    }

    // ---- 4-6. one policy for a clock that cannot be read -----------------------------------------------------------------------------------------

    @Test
    fun anUnappliedLiveRowIsNotProjectedWhileItsTombstoneCannotBeVerifiedAndItIsKeptFromPruning() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = plainDevice(server, titles = 4)
        val b = plainDevice(server, "B", register = false, titles = 4)
        try {
            a.favorite(0)
            assertTrue(a.sync())
            // B reads the live record (not projected yet), then the server's version becomes a tombstone whose clock cannot be read.
            b.service.pullerForTest.pullAll(fromZero = true, seen = HashSet())
            val key = server.accountRecords("alice").keys.first { it.first == SyncKinds.LIBRARY }
            server.deleteRecord("alice", key.first, key.second, "${System.currentTimeMillis() + 1_000}:0:devX")
            server.garbleClocksOf = key
            val seen = HashSet<String>()
            b.service.pullerForTest.pullAll(fromZero = true, seen = seen)

            b.service.pullerForTest.applyUnapplied(true)

            assertEquals(emptyList(), b.favorites(), "the old live row was not projected")
            assertEquals(1, b.store.clockUnverifiedCount())
            assertTrue("${key.first}\u0000${key.second}" in seen, "and the key was seen: absence is not judged")

            // A readable version comes: the key leaves the set and is judged again.
            server.garbleClocksOf = null
            b.service.pullerForTest.pullAll(fromZero = true, seen = HashSet())
            assertEquals(0, b.store.clockUnverifiedCount())
        } finally {
            a.close()
            b.close()
        }
    }

    @Test
    fun aPushReceiptWithAnUnreadableClockDoesNotHoldTheCycleInALoopAndOthersGoOn() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = plainDevice(server, titles = 4)
        try {
            server.garbleClocksOf = SyncKinds.LIBRARY to "*"
            server.damageReceipts = true
            a.favorite(0)
            val category = a.repository.createCategory("Other kinds still go")

            withTimeout(30_000) { a.sync() }

            assertTrue(a.store.clockUnverifiedCount() > 0, "the library record is unverified")
            assertTrue(server.accountRecords("alice").keys.any { it.first == SyncKinds.CATEGORY }, "the category was pushed: ${category.id}")
            assertTrue(a.store.dirtyRecordCount() > 0, "the unverified key keeps its pending edit")
        } finally {
            a.close()
        }
    }

    @Test
    fun anEncryptedNewRecordWithAnUnreadableFieldClockIsNotProjectedHalfWay() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = plainDevice(server, titles = 4)
        val b = plainDevice(server, "B", register = false, titles = 4)
        try {
            a.favorite(0)
            assertTrue(a.sync())
            val recovery = a.service.e2ee.enable(E2eeMode.Blinded)
            assertTrue(a.sync())
            b.service.e2ee.refresh()
            unlockWith(b, recovery)
            server.garbleClocksOf = SyncKinds.LIBRARY to "*"

            b.sync()

            assertEquals(emptyList(), b.favorites(), "nothing of the record was projected")
            assertEquals(emptyList(), b.store.recordKeys(SyncKinds.LIBRARY), "and no half of it was stored")
        } finally {
            a.close()
            b.close()
        }
    }
}
