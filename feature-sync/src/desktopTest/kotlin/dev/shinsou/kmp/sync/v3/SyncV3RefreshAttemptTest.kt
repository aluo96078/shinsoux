package dev.shinsou.kmp.sync.v3

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** ADR-0015 §11.15.10: the refresh attempt identifier (the eighteenth round's design change). */
class SyncV3RefreshAttemptTest {
    private val idFormat = Regex("^[A-Za-z0-9_-]{43}$")

    private fun scripted(a: TestDevice) = ScriptedSyncSecretStore(KeyValueSyncSecretStore(a.keyValues)).also {
        a.secrets = it
        a.restart()
    }

    private fun slotKey(a: TestDevice) = SessionSlots.slotKey(checkNotNull(a.store.meta(SyncV3Service.META_SESSION_SLOT)))

    private fun TestDevice.deviceId() = store.meta(SyncV3Service.META_SYNC_DEVICE_ID)

    @Test
    fun aRestartWithAnUnknownOutcomeRepeatsWithTheSameAttemptAndSucceedsWithinTheGrace() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = syncedAccount(server, InMemorySyncInstallationIdStore())
        try {
            // Every send of the first call is processed and its answer lost: the outcome stays unknown.
            server.dropRefreshResponses = 3
            server.expireAccessTokens()
            assertFalse(a.sync())
            assertNotNull(a.store.meta(SyncSessionTokens.META_REFRESH_ATTEMPT))
            val sent = server.refreshAttempts.size

            a.restart().start()
            server.expireAccessTokens()
            assertTrue(a.sync(), "after the restart the same attempt is repeated and the grace period answers it")

            assertTrue(server.refreshAttempts.size > sent, "a repeat was sent after the restart")
            assertEquals(1, server.refreshAttemptIdsSeen.toSet().size, "with one and the same identifier: ${server.refreshAttemptIdsSeen}")
            assertFalse(a.service.state.value.sessionExpired)
        } finally {
            a.close()
        }
    }

    @Test
    fun aRepeatPastTheGraceIsRefreshRetryExpiredTheDeviceStaysAndSigningInAgainKeepsTheDeviceId() = runBlocking<Unit> {
        val server = FakeSyncServer()
        var now = System.currentTimeMillis()
        server.nowMillis = { now }
        val a = syncedAccount(server, InMemorySyncInstallationIdStore())
        try {
            val device = a.deviceId()
            server.dropRefreshResponses = 3
            server.expireAccessTokens()
            assertFalse(a.sync())
            now += 5 * 60_000 // far past the grace period

            a.restart().start()
            server.expireAccessTokens()
            assertFalse(a.sync())

            assertTrue(a.service.state.value.sessionExpired)
            assertTrue(a.service.state.value.sessionExpiredUnconfirmed, "the screen says the outcome could not be confirmed")
            assertEquals("refresh_retry_expired", server.refreshCodes.last())
            assertNull(a.store.meta(SyncSessionTokens.META_REFRESH_ATTEMPT))

            a.signIn(register = false)
            assertEquals(device, a.deviceId(), "the device was not revoked: signing in claims the same device")
            assertFalse(a.service.state.value.sessionExpiredUnconfirmed)
        } finally {
            a.close()
        }
    }

    @Test
    fun aLateDuplicateOfAnAttemptAfterTheChildWasUsedLeavesTheSessionAlone() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = syncedAccount(server, InMemorySyncInstallationIdStore())
        try {
            val before = server.refreshAttempts.size
            server.expireAccessTokens()
            assertTrue(a.sync()) // refresh of the parent
            server.expireAccessTokens()
            assertTrue(a.sync()) // the child is used: it is refreshed in turn
            assertEquals(before + 2, server.refreshAttempts.size)

            // The first request of the parent arrives again, late.
            server.deliverLate(afterMillis = 10 * 60_000L, index = before)

            assertTrue(server.lateDeliveries.last().startsWith("401 refresh_retry_expired"), server.lateDeliveries.toString())
            assertTrue(a.sync(), "the session is untouched")
            assertFalse(a.service.state.value.sessionExpired)
            assertEquals(1, a.service.listDevices().getOrThrow().size, "and the device was not revoked")
        } finally {
            a.close()
        }
    }

    @Test
    fun theAttemptIdIsStableAcrossRepeatsAndRestartsAndNewAfterASuccess() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = syncedAccount(server, InMemorySyncInstallationIdStore())
        try {
            server.dropRefreshResponses = 3
            server.expireAccessTokens()
            assertFalse(a.sync())
            a.restart().start()
            server.expireAccessTokens()
            assertTrue(a.sync())
            val first = server.refreshAttemptIdsSeen.toSet()
            assertEquals(1, first.size, "repeats and the restart keep the identifier: ${server.refreshAttemptIdsSeen}")
            assertTrue(first.all { it != null && idFormat.matches(it) }, "32 random bytes, base64url: $first")

            // The next parent token (the child) has an identifier of its own.
            server.expireAccessTokens()
            assertTrue(a.sync())
            val next = server.refreshAttemptIdsSeen.last()
            assertNotEquals(first.single(), next)
            assertTrue(next != null && idFormat.matches(next))
        } finally {
            a.close()
        }
    }

    @Test
    fun anAttemptRecordForAnotherTokenIsDiscarded() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = syncedAccount(server, InMemorySyncInstallationIdStore())
        try {
            val stale = RefreshAttempt("0".repeat(64), "S".repeat(43), a.store.meta(SyncV3Service.META_LOGIN_GENERATION).orEmpty(), 1L, 1L)
            a.store.setMeta(SyncSessionTokens.META_REFRESH_ATTEMPT, RefreshAttempt.encode(stale))
            server.expireAccessTokens()

            assertTrue(a.sync())

            assertNotEquals(stale.attemptId, server.refreshAttemptIdsSeen.last(), "the stale record's identifier was not used")
            assertFalse(a.service.state.value.sessionExpired)
        } finally {
            a.close()
        }
    }

    @Test
    fun withoutServerSupportTheRoundSeventeenRulesApply() = runBlocking<Unit> {
        val server = FakeSyncServer()
        server.attemptIdsSupported = false
        val a = syncedAccount(server, InMemorySyncInstallationIdStore())
        try {
            val store = scripted(a)
            store.failWrites(slotKey(a), 1000)
            server.expireAccessTokens()
            assertTrue(a.sync(), "the child is in memory only")
            assertNotNull(server.refreshAttemptIdsSeen.last(), "the identifier is sent anyway (the old server ignores it)")
            val sent = server.refreshAttempts.size

            a.restart().start()
            store.failWrites(slotKey(a), 0)
            server.expireAccessTokens()
            assertFalse(a.sync())

            assertEquals(sent, server.refreshAttempts.size, "nothing was sent after the restart")
            assertTrue(a.service.state.value.sessionExpired)
        } finally {
            a.close()
        }
    }

    @Test
    fun anAttackerWhoRotatedFirstStillRevokesTheDevice() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = syncedAccount(server, InMemorySyncInstallationIdStore())
        try {
            val device = a.deviceId()
            val parent = checkNotNull(a.storedRefreshToken())
            // Someone with the token (and not the installation) rotates it with an identifier of their own, then uses the child.
            val api = SyncApi(server.client())
            val child = api.refresh(server.baseUrl, parent, null, "A".repeat(43))
            api.refresh(server.baseUrl, child.refreshToken, null, "B".repeat(43))

            server.expireAccessTokens()
            assertFalse(a.sync())

            assertTrue(a.service.state.value.sessionExpired)
            assertFalse(a.service.state.value.sessionExpiredUnconfirmed, "this is a reuse: the server revoked the device")
            a.signIn(register = false)
            assertNotEquals(device, a.deviceId(), "the device was revoked: signing in makes a new one")
        } finally {
            a.close()
        }
    }

    @Test
    fun noRepeatIsSentWhenTheInstallationSecretIsUnavailable() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = syncedAccount(server, InMemorySyncInstallationIdStore())
        try {
            server.dropRefreshResponses = 3
            server.expireAccessTokens()
            assertFalse(a.sync())
            a.restart().start()
            val sent = server.refreshAttempts.size
            (a.installationIds as InMemorySyncInstallationIdStore).failNext = true
            server.expireAccessTokens()

            assertFalse(a.sync())

            assertEquals(sent, server.refreshAttempts.size, "the record cannot be read: nothing is sent")
            assertFalse(a.service.state.value.sessionExpired, "and the sign-in is not given up")
            assertTrue(a.sync(), "the next try, with the store readable, repeats and succeeds")
        } finally {
            a.close()
        }
    }

    @Test
    fun theAttemptRecordIsWrittenBeforeTheFirstSendAndAFailedWriteSendsNothing() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = syncedAccount(server, InMemorySyncInstallationIdStore())
        try {
            var seen: RefreshAttempt? = null
            server.beforeRefresh = { seen = RefreshAttempt.parse(a.store.meta(SyncSessionTokens.META_REFRESH_ATTEMPT)) }
            server.expireAccessTokens()
            assertTrue(a.sync())
            val record = assertNotNull(seen, "the record was in the database when the request arrived")
            assertEquals(record.attemptId, server.refreshAttemptIdsSeen.last())
            assertEquals(RefreshAttempt.hashOf(checkNotNull(server.refreshAttempts.last())), record.tokenHash)

            // The write fails: nothing is sent.
            a.driver.execute(null, "CREATE TRIGGER no_attempt BEFORE INSERT ON sync3_meta WHEN NEW.k = 'refresh.attempt' BEGIN SELECT RAISE(ABORT, 'disk full'); END", 0)
            val sent = server.refreshAttempts.size
            server.expireAccessTokens()
            assertFalse(a.sync())
            assertEquals(sent, server.refreshAttempts.size, "no refresh was sent")
            assertFalse(a.service.state.value.sessionExpired)

            a.driver.execute(null, "DROP TRIGGER no_attempt", 0)
            assertTrue(a.sync(), "and the write works again")
        } finally {
            a.close()
        }
    }
}
