package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.crypto.SodiumPrimitives
import dev.shinsou.kmp.crypto.e2ee.Base64Url
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The twelfth review: the refresh attempt record, the order of a send, the installation record, cold start, and the hand-off mailbox. */
class SyncV3ThirteenthRoundTest {
    private fun scripted(a: TestDevice) = ScriptedSyncSecretStore(KeyValueSyncSecretStore(a.keyValues)).also {
        a.secrets = it
        a.restart()
    }

    private fun slotKey(a: TestDevice) = SessionSlots.slotKey(checkNotNull(a.store.meta(SyncV3Service.META_SESSION_SLOT)))

    @Test
    fun aCrashBetweenTheServerAnswerAndTheWriteKeepsTheAttemptAndTheRestartRequiresANewSignIn() = runBlocking<Unit> {
        val server = FakeSyncServer()
        server.attemptIdsSupported = false // an old server: the seventeenth round's rules
        val a = syncedAccount(server, InMemorySyncInstallationIdStore())
        try {
            val store = scripted(a)
            store.failWrites(slotKey(a), 1000)
            server.expireAccessTokens()
            assertTrue(a.sync(), "the child is in memory only")
            assertNotNull(a.store.meta(SyncSessionTokens.META_REFRESH_ATTEMPT), "the attempt stays until the child is in the secure slot")
            val first = server.refreshAttempts.single()

            // The process dies here: memory is gone, the slot still holds the old token. After a restart the outcome cannot be proven to be inside the grace
            // period (§11.17.3), so the old token is not presented again: a new sign-in is asked for.
            a.restart().start()
            store.failWrites(slotKey(a), 0)
            server.expireAccessTokens()
            assertFalse(a.sync())

            assertEquals(listOf(first), server.refreshAttempts, "nothing was sent again after the restart")
            assertTrue(a.service.state.value.sessionExpired)
            assertNull(a.store.meta(SyncSessionTokens.META_REFRESH_ATTEMPT))
        } finally {
            a.close()
        }
    }

    @Test
    fun withoutAGracePeriodAnUnknownOutcomeRequiresANewSignInInsteadOfResending() = runBlocking<Unit> {
        val server = FakeSyncServer()
        server.attemptIdsSupported = false // an old server: the seventeenth round's rules
        server.refreshGraceMillis = 0
        val a = syncedAccount(server)
        try {
            server.dropRefreshResponses = 1
            server.expireAccessTokens()
            assertFalse(a.sync())
            assertNotNull(a.store.meta(SyncSessionTokens.META_REFRESH_ATTEMPT))

            assertFalse(a.sync())

            assertEquals(1, server.refreshAttempts.size, "nothing was sent again")
            assertTrue(a.service.state.value.sessionExpired)
        } finally {
            a.close()
        }
    }

    @Test
    fun noNewRotationStartsWhileTheChildTokenIsNotSaved() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            val store = scripted(a)
            store.failWrites(slotKey(a), 1000)
            server.expireAccessTokens()
            assertTrue(a.sync())
            assertEquals(1, server.refreshAttempts.size)

            server.expireAccessTokens()
            assertFalse(a.sync())

            assertEquals(1, server.refreshAttempts.size, "the unsaved child was not rotated again")
            assertTrue(a.service.state.value.signedIn)
            assertTrue(a.service.state.value.credentialsUnsaved)
        } finally {
            a.close()
        }
    }

    @Test
    fun aMissingInstallationRecordRequiresANewSignInAndNeverMakesANewSecret() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val ids = InMemorySyncInstallationIdStore()
        val a = syncedAccount(server, ids)
        try {
            ids.id = null
            ids.secret = null
            a.restart().start()
            server.expireAccessTokens()

            assertFalse(a.sync())

            assertEquals(0, server.refreshAttempts.size, "nothing was sent without the secret")
            assertNull(ids.id, "and no new record was made on the refresh path")
            assertTrue(a.service.state.value.sessionExpired)
        } finally {
            a.close()
        }
    }

    @Test
    fun aPresentButUndecodableSlotWithAnUndeterminedPlainCopyKeepsTheLoginAndTheOrphansGoAnyway() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            val active = checkNotNull(a.store.meta(SyncV3Service.META_SESSION_SLOT))
            val inactive = if (active == "a") "b" else "a"
            a.keyValues.putString(SessionSlots.slotKey(inactive), "garbage")
            val store = scripted(a)
            store.script(SessionSlots.slotKey(active), SecureRead.Present("not json"))
            store.script(SessionSlots.plainKey(active), SecureRead.Unavailable("locked"))
            a.restart().start()

            assertEquals("1", a.store.meta(SyncV3Service.META_SIGNED_IN))
            assertFalse(a.service.state.value.sessionExpired)
            assertNull(a.keyValues.getString(SessionSlots.slotKey(inactive)), "the orphan was cleaned although adopting the slot was undetermined")
        } finally {
            a.close()
        }
    }

    @Test
    fun theHandoffMailboxExpiresByTheSameClockEverywhereAndAnInvalidSealedPayloadIs422() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        var now = System.currentTimeMillis()
        server.nowMillis = { now }
        val a = syncedAccount(server)
        val b = TestDevice(server, "B")
        try {
            a.service.e2ee.enable(dev.shinsou.kmp.sync.v3.e2ee.E2eeMode.Standard)
            b.signIn()
            val api = SyncApi(server.client())
            val bToken = checkNotNull(b.storedAccessToken())
            val aToken = checkNotNull(a.storedAccessToken())
            val created = api.createHandoff(server.baseUrl, bToken, Base64Url.encode(ByteArray(32) { 1 }))
            val offer = api.listHandoffs(server.baseUrl, aToken).single()
            assertEquals(now, (offer.createdAt as kotlinx.serialization.json.JsonPrimitive).content.toLong())
            assertEquals(now + 600_000, (offer.expiresAt as kotlinx.serialization.json.JsonPrimitive).content.toLong())

            val bad = runCatching { api.deliverHandoff(server.baseUrl, aToken, created.id, Base64Url.encode(ByteArray(10))) }.exceptionOrNull()
            assertEquals(422, (bad as SyncApiException).status)

            // A valid id that names nothing: the payload is judged first (422); a malformed id is a 404 before that.
            val nothing = java.util.UUID.randomUUID().toString()
            assertEquals(422, (runCatching { api.deliverHandoff(server.baseUrl, aToken, nothing, Base64Url.encode(ByteArray(10))) }.exceptionOrNull() as SyncApiException).status)
            assertEquals(404, (runCatching { api.deliverHandoff(server.baseUrl, aToken, "not-a-uuid", Base64Url.encode(ByteArray(10))) }.exceptionOrNull() as SyncApiException).status)

            now += 600_001
            assertTrue(api.listHandoffs(server.baseUrl, aToken).isEmpty(), "expired: not listed")
            assertEquals("expired", api.pollHandoff(server.baseUrl, bToken, created.id).status)
            val late = runCatching { api.deliverHandoff(server.baseUrl, aToken, created.id, Base64Url.encode(ByteArray(60))) }.exceptionOrNull()
            assertEquals(404, (late as SyncApiException).status)
            // An expired mailbox does not count against the quota of three.
            repeat(3) { api.createHandoff(server.baseUrl, bToken, Base64Url.encode(ByteArray(32) { 2 })) }
        } finally {
            a.close()
            b.close()
        }
    }

    // ---- the thirteenth review (part A) ----------------------------------------------------------------------------------------------------------

    @Test
    fun anExpiryCommitsFirstAndAStartAfterACrashRefusesAndRemovesTheLeftoverSlot() = runBlocking<Unit> {
        val server = FakeSyncServer()
        server.refreshGraceMillis = 0
        val a = syncedAccount(server)
        try {
            val store = scripted(a)
            val key = slotKey(a)
            val before = checkNotNull(a.keyValues.getString(key))
            store.failRemoves(key, 1000) // the deletion never finishes: the process "dies" after the commit
            server.dropRefreshResponses = 1
            server.expireAccessTokens()
            assertFalse(a.sync())
            assertFalse(a.sync())

            assertEquals("0", a.store.meta(SyncV3Service.META_SIGNED_IN), "committed first")
            assertNull(a.store.meta(SyncV3Service.META_SESSION_SLOT))
            assertNull(a.store.meta(SyncSessionTokens.META_REFRESH_ATTEMPT))
            assertNotNull(a.keyValues.getString(key), "the slot is still there: only the commit happened")

            // Start again with the slot still in the store: it is refused (and a copy put back by hand is refused too), then removed.
            a.keyValues.putString(SessionSlots.slotKey("a"), before)
            store.failRemoves(key, 0)
            a.restart().start()
            assertTrue(a.service.listDevices().isFailure, "no token is served from a leftover slot")
            assertNull(a.keyValues.getString(SessionSlots.slotKey("a")))
            assertNull(a.keyValues.getString(key))
            assertTrue(a.service.state.value.sessionExpired || !a.service.state.value.signedIn)
        } finally {
            a.close()
        }
    }

    @Test
    fun afterARestartNoWallClockStepMakesARepeatWhateverTheClockSays() = runBlocking<Unit> {
        // The elapsed time cannot be rebuilt from a persisted wall clock (§11.17.3): a clock set back (which makes it look short) and one that moved on
        // inside the window both end the same way: nothing is sent, a new sign-in is asked for.
        for (offset in listOf(20_000L, -3_600_000L)) {
            val server = FakeSyncServer()
            server.attemptIdsSupported = false // an old server: the seventeenth round's rules
            val a = syncedAccount(server, InMemorySyncInstallationIdStore())
            try {
                val store = scripted(a)
                store.failWrites(slotKey(a), 1000)
                server.expireAccessTokens()
                assertTrue(a.sync())
                val sent = server.refreshAttempts.size
                a.restart().start()
                store.failWrites(slotKey(a), 0)
                a.clockOffsetMillis = offset
                server.expireAccessTokens()
                assertFalse(a.sync())
                assertEquals(sent, server.refreshAttempts.size, "offset $offset: nothing was sent")
                assertTrue(a.service.state.value.sessionExpired)
            } finally {
                a.close()
            }
        }
    }

    private class FakeLegacy(val id: String?, val secret: String?) : LegacyInstallationSource {
        var cleared = false
        override suspend fun readId() = id?.let(SecureRead::Present) ?: SecureRead.Missing
        override suspend fun readSecret() = secret?.let(SecureRead::Present) ?: SecureRead.Missing
        override suspend fun clear() { cleared = true }
    }

    @Test
    fun aSessionOfTheTwoKeyFormatKeepsItsInstallationAcrossTheUpgradeAndNothingValidRequiresASignIn() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val ids = InMemorySyncInstallationIdStore()
        val a = syncedAccount(server, ids)
        try {
            val id = checkNotNull(ids.id)
            val secret = checkNotNull(ids.secret)
            // The upgraded app: no record yet, the old id and secret are where the previous round put them.
            val legacy = FakeLegacy(id, secret)
            val record = SyncInstallationStore(KeyValueSyncSecretStore(InMemoryKeyValues()), legacy)
            a.installationIds = record
            a.store.setMeta(SyncV3Service.META_SIGNIN_INSTALLATION, null)
            a.restart().start()
            server.expireAccessTokens()

            assertTrue(a.sync())

            assertEquals(secret, server.refreshSecrets.last(), "the very same secret was presented")
            assertEquals(id, record.existing()?.id)
            assertTrue(legacy.cleared)

            // Nothing valid anywhere: no new secret is made, and the credentials are not cleared for lack of one (§11.21): the refresh goes without a secret.
            val empty = SyncInstallationStore(KeyValueSyncSecretStore(InMemoryKeyValues()), FakeLegacy(null, null))
            a.installationIds = empty
            a.restart().start()
            val sent = server.refreshAttempts.size
            server.expireAccessTokens()
            assertTrue(a.sync())
            assertEquals(sent + 1, server.refreshAttempts.size)
            assertNull(empty.existing(), "no secret was made")
            assertFalse(a.service.state.value.sessionExpired)
        } finally {
            a.close()
        }
    }
}
