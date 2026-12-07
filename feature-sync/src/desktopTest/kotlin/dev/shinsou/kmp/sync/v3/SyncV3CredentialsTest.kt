package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.crypto.SodiumPrimitives
import dev.shinsou.kmp.sync.v3.e2ee.E2eeKeyStore
import dev.shinsou.kmp.sync.v3.e2ee.E2eeMode
import dev.shinsou.kmp.sync.v3.e2ee.E2eeUnsupportedStorageException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** ADR-0015 §11.15: credentials with three-state reads, the refresh rotation protocol, the cold start and the sign-out cleanup, the installation record. */
class SyncV3CredentialsTest {
    /** The device's service now reads and writes its credentials through a scripted store (a new service over the same disk). */
    private fun scripted(a: TestDevice) = ScriptedSyncSecretStore(KeyValueSyncSecretStore(a.keyValues)).also {
        a.secrets = it
        a.restart()
    }

    private fun slotKey(a: TestDevice) = SessionSlots.slotKey(checkNotNull(a.store.meta(SyncV3Service.META_SESSION_SLOT)))

    // ---- 11.15.1 three states ---------------------------------------------------------------------------------------------------------

    @Test
    fun anUnavailableActiveSlotAtStartKeepsTheSessionAndTheFirstRequestReadsAgain() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            val store = scripted(a)
            store.script(slotKey(a), SecureRead.Unavailable("keychain locked"))
            a.restart().start()

            assertEquals("1", a.store.meta(SyncV3Service.META_SIGNED_IN), "an unavailable store never expires the session")
            assertNotNull(a.store.meta(SyncV3Service.META_SESSION_SLOT))
            assertFalse(a.service.state.value.sessionExpired)
            assertTrue(a.sync(), "the first request reads the slot again")
        } finally {
            a.close()
        }
    }

    @Test
    fun aCorruptActiveSlotExpiresTheSessionAndKeepsLocalData() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            val favourites = a.favorites()
            val store = scripted(a)
            val key = slotKey(a) // the pointer is forgotten by the expiry
            store.script(key, SecureRead.Corrupt("the key is gone"))
            a.restart().start()

            assertTrue(a.service.state.value.sessionExpired)
            assertEquals(favourites, a.favorites(), "local data is kept")
            assertNull(a.keyValues.getString(key), "the corrupt slot was removed")
        } finally {
            a.close()
        }
    }

    @Test
    fun anUnavailableLegacyTokenIsKeptAndReportedAsTransient() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            val session = checkNotNull(a.storedSession())
            // The layout of an older build: two keys beside an expiry, no slot, no pointer.
            a.keyValues.putString(SyncV3Service.KEY_ACCESS_TOKEN, session.accessToken)
            a.keyValues.putString(SyncV3Service.KEY_REFRESH_TOKEN, session.refreshToken)
            a.store.setMeta(SyncV3Service.META_ACCESS_EXPIRES, session.accessExpiresAt.toString())
            a.store.setMeta(SyncV3Service.META_SESSION_SLOT, null)
            a.keyValues.remove(SessionSlots.slotKey(SessionSlots.SLOT_A))
            a.keyValues.remove(SessionSlots.slotKey(SessionSlots.SLOT_B))
            val store = scripted(a)
            store.script(SyncV3Service.KEY_REFRESH_TOKEN, SecureRead.Unavailable("locked"))
            a.restart().start()

            assertEquals("1", a.store.meta(SyncV3Service.META_SIGNED_IN))
            assertNotNull(a.keyValues.getString(SyncV3Service.KEY_REFRESH_TOKEN), "the old key stays")
            assertTrue(a.sync(), "the next request migrates it")
        } finally {
            a.close()
        }
    }

    @Test
    fun anUnavailableKeyStoreClosesTheE2eeGateWithoutResetOrALockedVerdict() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            a.service.e2ee.enable(E2eeMode.Standard)
            val epoch = server.epoch("alice")
            val store = scripted(a)
            store.script(E2eeKeyStore.KEY, SecureRead.Unavailable("keychain locked"))
            a.restart().start()

            val during = a.state()
            assertTrue(
                during !is dev.shinsou.kmp.sync.v3.e2ee.E2eeState.Off && during !is dev.shinsou.kmp.sync.v3.e2ee.E2eeState.Locked,
                "an unreadable keychain is neither 'no encryption' nor 'no key here': $during",
            )
            assertEquals(epoch, server.epoch("alice"), "nothing was reset or changed on the server")
            assertTrue(server.requests.none { it.endsWith("/e2ee/reset") })

            // The keychain opens again: the key is there, nothing was lost.
            a.restart().start()
            assertTrue(a.sync())
            assertEquals(dev.shinsou.kmp.sync.v3.e2ee.E2eeState.Unlocked(epoch, E2eeMode.Standard), a.state())
        } finally {
            a.close()
        }
    }

    // ---- 11.15.3 the installation record ----------------------------------------------------------------------------------------------

    private class FakeLegacy(var id: SecureRead = SecureRead.Missing, var secret: SecureRead = SecureRead.Missing) : LegacyInstallationSource {
        var cleared = false
        override suspend fun readId() = id
        override suspend fun readSecret() = secret
        override suspend fun clear() { cleared = true }
    }

    @Test
    fun anUnavailableLegacyValueWritesNothingAndThrows() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val secrets = ScriptedSyncSecretStore(KeyValueSyncSecretStore(InMemoryKeyValues()))
        val legacy = FakeLegacy(id = SecureRead.Present(SyncInstallationIds.generate()), secret = SecureRead.Unavailable("locked"))

        assertFailsWith<SecureStorageUnavailableException> { SyncInstallationStore(secrets, legacy).loadOrCreate() }

        assertTrue(secrets.ops.none { it.startsWith("write:") }, "the readable old identity is not replaced: ${secrets.ops}")
    }

    @Test
    fun anUnavailableRecordFailsTheSignInAndNothingIsSentWithoutAnId() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val keyValues = InMemoryKeyValues()
        val secrets = ScriptedSyncSecretStore(KeyValueSyncSecretStore(keyValues))
        secrets.script(SyncInstallationStore.RECORD, SecureRead.Unavailable("locked"))
        val a = TestDevice(server, "A", installationIds = SyncInstallationStore(secrets))
        try {
            val failure = a.service.login(SyncNetworkPolicy.parse(a.baseUrl), "alice", "password-123").exceptionOrNull()
            // An account has to exist first for the login to get that far; the failure comes from the record before any request is made.
            assertIs<SyncApiException>(failure)
            assertEquals("secure_storage", failure.code)
            assertTrue(server.requests.none { it.contains("/auth/") }, "no request without the installation was made")
        } finally {
            a.close()
        }
    }

    @Test
    fun aCorruptRecordIsRebuiltAndTheSecretMustDecodeTo32BytesCanonically() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val secrets = KeyValueSyncSecretStore(InMemoryKeyValues())
        secrets.write(SyncInstallationStore.RECORD, "{not json")
        val first = SyncInstallationStore(secrets).loadOrCreate()
        assertTrue(SyncInstallationIds.valid(first.id))
        assertEquals(first.secret, SyncInstallationStore(secrets).loadOrCreate().secret, "the rebuilt record is kept")

        val good = SyncInstallationIds.generateSecret()
        assertEquals(good, SyncInstallationIds.parseSecret(good))
        // 43 characters whose last character carries bits that are not zero: not the canonical encoding of 32 bytes.
        val lastIndex = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_".indexOf(good.last())
        val sloppy = good.dropLast(1) + "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"[lastIndex xor 1]
        assertNull(SyncInstallationIds.parseSecret(sloppy), "an extra bit in the last character")
        assertNull(SyncInstallationIds.parseSecret(good + "="))
        assertNull(SyncInstallationIds.parseSecret(good.dropLast(1)))
        assertNull(SyncInstallationIds.parseSecret(good + "A"))
        assertNull(SyncInstallationIds.parseSecret(good.dropLast(1) + "+"))
    }

    // ---- 11.15.4 the refresh protocol -------------------------------------------------------------------------------------------------

    @Test
    fun aFailedSlotWriteAfterARefreshNeverSendsTheRotatedTokenAgain() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            val store = scripted(a)
            store.failWrites(slotKey(a), 1)
            server.expireAccessTokens()
            assertTrue(a.sync(), "the refresh itself worked: the new tokens are in memory")
            assertEquals(1, server.refreshAttempts.size)

            server.expireAccessTokens()
            assertTrue(a.sync())

            assertEquals(2, server.refreshAttempts.size)
            assertNotEquals(server.refreshAttempts[0], server.refreshAttempts[1], "the second refresh presents the newer token, not the rotated one")
            assertEquals(server.refreshAttempts[1].removePrefix("refresh-").let { "refresh-$it" }, server.refreshAttempts[1])
            assertTrue(checkNotNull(a.storedRefreshToken()).startsWith("refresh-"), "the newest tokens were written when the store worked again")
        } finally {
            a.close()
        }
    }

    @Test
    fun aCallerCancelledDuringARefreshStillKeepsTheNewTokens() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            val before = checkNotNull(a.storedRefreshToken())
            val reached = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            server.beforeRefresh = { server.beforeRefresh = null; reached.complete(Unit); runBlocking { release.await() } }
            server.expireAccessTokens()
            val caller = launch(Dispatchers.Default) { a.service.listDevices() }
            reached.await()
            caller.cancel()
            release.complete(Unit)
            caller.join()
            // The refresh runs in the service's scope: it finishes and saves.
            val deadline = System.currentTimeMillis() + 5_000
            while (a.storedRefreshToken() == before && System.currentTimeMillis() < deadline) kotlinx.coroutines.delay(20)

            assertNotEquals(before, a.storedRefreshToken(), "the rotated token was saved although the caller was cancelled")
            assertTrue(a.sync())
            assertEquals(1, server.refreshAttempts.size, "and nobody had to refresh again")
        } finally {
            a.close()
        }
    }

    @Test
    fun aLostRefreshResponseIsRetriedOnceWithinTheGraceWindow() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = syncedAccount(server, InMemorySyncInstallationIdStore())
        try {
            server.dropRefreshResponses = 1
            server.expireAccessTokens()

            assertTrue(a.sync())

            assertEquals(2, server.refreshAttempts.size)
            assertEquals(server.refreshAttempts[0], server.refreshAttempts[1], "the same token, once more")
            assertTrue(a.service.state.value.signedIn)
        } finally {
            a.close()
        }
    }

    @Test
    fun theRefreshIsRepeatedAsOftenAsTheWindowAllowsAndASuccessEndsIt() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = syncedAccount(server, InMemorySyncInstallationIdStore())
        try {
            server.dropRefreshResponses = 2
            server.expireAccessTokens()

            assertTrue(a.sync())

            assertEquals(3, server.refreshAttempts.size, "two answers were lost, the third arrived")
            assertEquals(1, server.refreshAttempts.toSet().size, "always the same token")
            assertFalse(a.service.state.value.sessionExpired)
        } finally {
            a.close()
        }
    }

    @Test
    fun withoutAGraceValueFromTheServerNothingIsRepeated() = runBlocking<Unit> {
        val server = FakeSyncServer()
        server.attemptIdsSupported = false // an old server: the seventeenth round's rules
        server.refreshGraceMillis = 0 // the server says refreshGraceSeconds = 0 (an old server says nothing)
        val a = syncedAccount(server)
        try {
            server.dropRefreshResponses = 1
            server.expireAccessTokens()

            assertFalse(a.sync())

            assertEquals(1, server.refreshAttempts.size, "no repeat without a grace period")
        } finally {
            a.close()
        }
    }

    @Test
    fun everyRefreshCarriesTheInstallationSecretWhileAGracePeriodIsOffered() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val ids = InMemorySyncInstallationIdStore()
        val a = syncedAccount(server, ids)
        try {
            server.dropRefreshResponses = 1
            server.expireAccessTokens()

            assertTrue(a.sync())

            assertEquals(listOf(ids.secret, ids.secret), server.refreshSecrets)
        } finally {
            a.close()
        }
    }

    @Test
    fun aRateLimitedRefreshIsNotRetriedAndDoesNotExpire() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            server.rateLimitRefreshes = 1
            server.expireAccessTokens()

            assertFalse(a.sync())

            assertEquals(1, server.refreshAttempts.size)
            assertTrue(a.service.state.value.signedIn)
            // The rate limit is remembered: an immediate next try sends nothing and the valid token is not treated as expired.
            assertFalse(a.sync())
            assertEquals(1, server.refreshAttempts.size)
            assertFalse(a.service.state.value.sessionExpired)
        } finally {
            a.close()
        }
    }

    @Test
    fun aRestartWithAnUnknownRefreshOutcomeNeverRepeatsTheOldTokenAndExpiresTheSessionAndKeepsTheLibrary() = runBlocking<Unit> {
        val server = FakeSyncServer()
        server.attemptIdsSupported = false // an old server: the seventeenth round's rules
        var now = System.currentTimeMillis()
        server.nowMillis = { now }
        val a = syncedAccount(server, InMemorySyncInstallationIdStore())
        try {
            val favourites = a.favorites()
            val store = scripted(a)
            store.failWrites(slotKey(a), 100)
            server.expireAccessTokens()
            assertTrue(a.sync(), "refreshed; the slot still holds the old token")
            val old = checkNotNull(a.storedRefreshToken())
            assertEquals(old, server.refreshAttempts.single(), "the slot holds the token that was rotated")

            // The app is stopped here and starts again: the outcome of the earlier send is unknown and a restart cannot prove the grace period (§11.17.3), so the
            // old token is not presented again, however recent: a new sign-in is asked for, and the library stays.
            val sent = server.refreshAttempts.size
            a.restart().start()
            server.expireAccessTokens()
            assertFalse(a.sync())
            assertEquals(sent, server.refreshAttempts.size, "nothing was sent after the restart")
            assertTrue(a.service.state.value.sessionExpired, "a restart never repeats a refresh of unknown outcome")
            assertEquals(favourites, a.favorites(), "the library was not touched")
            val stale = old
            assertTrue(stale.startsWith("refresh-"))
        } finally {
            a.close()
        }
    }

    // ---- 11.15.5 cold start and sign-out ------------------------------------------------------------------------------------------------

    @Test
    fun withoutAUserIdStartRemovesOrphanSlotsLegacyKeysPlainCopiesAndKeys() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = TestDevice(server, "A")
        try {
            listOf("a", "b").forEach {
                a.keyValues.putString(SessionSlots.slotKey(it), "x")
                a.keyValues.putString(SessionSlots.plainKey(it), "x")
            }
            a.keyValues.putString(SyncV3Service.KEY_ACCESS_TOKEN, "x")
            a.keyValues.putString(SyncV3Service.KEY_REFRESH_TOKEN, "x")
            a.keyValues.putString(E2eeKeyStore.KEY, "{}")

            a.restart().start()

            val keys = listOf(SessionSlots.slotKey("a"), SessionSlots.slotKey("b"), SessionSlots.plainKey("a"), SessionSlots.plainKey("b"), SyncV3Service.KEY_ACCESS_TOKEN, SyncV3Service.KEY_REFRESH_TOKEN, E2eeKeyStore.KEY)
            assertEquals(emptyList(), keys.filter { a.keyValues.getString(it) != null })
        } finally {
            a.close()
        }
    }

    @Test
    fun withAUserIdStartRemovesTheInactiveSlotTheLegacyKeysAndOtherAccountsKeys() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            val active = checkNotNull(a.store.meta(SyncV3Service.META_SESSION_SLOT))
            val inactive = if (active == "a") "b" else "a"
            a.keyValues.putString(SessionSlots.slotKey(inactive), "garbage")
            a.keyValues.putString(SyncV3Service.KEY_REFRESH_TOKEN, "old")
            val keys = E2eeKeyStore(a.keyValues)
            keys.save("https://other.example", "someone-else", 1, ByteArray(32) { 1 })
            keys.save(a.url(), a.userId(), 1, ByteArray(32) { 2 })

            a.restart().start()

            assertNull(a.keyValues.getString(SessionSlots.slotKey(inactive)))
            assertNull(a.keyValues.getString(SyncV3Service.KEY_REFRESH_TOKEN))
            assertNotNull(a.keyValues.getString(SessionSlots.slotKey(active)))
            assertTrue(keys.hasAny(a.url(), a.userId()), "this account's key stays")
            assertFalse(keys.hasAny("https://other.example", "someone-else"), "another account's key is gone")
        } finally {
            a.close()
        }
    }

    @Test
    fun aPlainCopyOfAnotherSignInIsDroppedNotMoved() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            val active = checkNotNull(a.store.meta(SyncV3Service.META_SESSION_SLOT))
            val stale = StoredSession("some-other-login", "access", 0L, "refresh")
            a.keyValues.putString(SessionSlots.plainKey(active), SessionSlots.encode(stale))
            val secure = a.keyValues.getString(SessionSlots.slotKey(active))

            a.restart().start()

            assertNull(a.keyValues.getString(SessionSlots.plainKey(active)), "the plain copy is gone")
            assertEquals(secure, a.keyValues.getString(SessionSlots.slotKey(active)), "and it did not replace the secure slot")
        } finally {
            a.close()
        }
    }

    @Test
    fun aSignOutInterruptedAfterTheTransactionIsFinishedOnTheNextStartAndASignInWaitsForIt() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            val key = slotKey(a)
            val store = scripted(a)
            store.failRemoves(key, 100)
            a.service.logout()
            assertNull(a.store.meta(SyncV3Service.META_USER_ID), "the transaction was the commit point")
            assertNotNull(a.keyValues.getString(key), "the slot is still there")

            // While the cleanup is still owed and the store still cannot remove, a sign-in fails before it writes any slot.
            a.restart().start()
            val writesBefore = store.ops.count { it.startsWith("write:") }
            val failure = a.service.login(SyncNetworkPolicy.parse(a.baseUrl), "alice", "password-123").exceptionOrNull()
            assertTrue(failure is SyncSignInIncompleteException, "the sign-in failed: $failure")
            assertEquals(writesBefore, store.ops.count { it.startsWith("write:") }, "no slot was written")

            // The store works again: the next start removes what is left.
            store.failRemoves(key, 0)
            a.restart().start()
            assertNull(a.keyValues.getString(key))
            a.signIn()
            assertTrue(a.sync())
        } finally {
            a.close()
        }
    }

    // ---- 11.15.6 a store without system protection ----------------------------------------------------------------------------------------

    @Test
    fun theKeyStoreRefusesToSaveAnAmkInAPlainFileStoreAndTheStateTellsTheScreen() = runBlocking<Unit> {
        val plain = ScriptedSyncSecretStore(KeyValueSyncSecretStore(InMemoryKeyValues()), SecretProtection.PlainFile)
        assertFailsWith<E2eeUnsupportedStorageException> { E2eeKeyStore(plain).save("https://x", "u", 1, ByteArray(32)) }
        assertTrue(plain.ops.none { it.startsWith("write:") })

        val server = FakeSyncServer()
        val a = TestDevice(server, "A")
        try {
            a.secrets = plain
            a.restart()
            assertTrue(a.service.state.value.credentialsUnprotected, "the settings screen warns about the plain file")
            a.signIn(register = true)
            assertTrue(a.sync(), "sync works without encryption")
            assertFailsWith<Exception> { a.service.e2ee.enable(E2eeMode.Standard) }
        } finally {
            a.close()
        }
    }

    // ---- the server's rules for a repeat (the wire contract) -----------------------------------------------------------------------------

    @Test
    fun aRepeatWithoutTheRightSecretRevokesTheDeviceAndAMalformedSecretIs422() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val ids = InMemorySyncInstallationIdStore()
        val a = syncedAccount(server, ids)
        try {
            val api = SyncApi(server.client())
            val first = checkNotNull(a.storedRefreshToken())
            api.refresh(server.baseUrl, first) // a rotation: the child is not used yet, the grace period is open
            val tokens = api.refresh(server.baseUrl, first, ids.secret) // a repeat with the secret: the same child again
            assertEquals(60, tokens.refreshGraceSeconds)

            val malformed = runCatching { api.refresh(server.baseUrl, first, "") }.exceptionOrNull()
            assertEquals(422, (malformed as SyncApiException).status)

            val without = runCatching { api.refresh(server.baseUrl, first) }.exceptionOrNull() as SyncApiException
            assertEquals("refresh_token_reused", without.code, "no secret: an ordinary reuse")
            assertFalse(a.sync(), "and the device was revoked")
        } finally {
            a.close()
        }
    }
}
