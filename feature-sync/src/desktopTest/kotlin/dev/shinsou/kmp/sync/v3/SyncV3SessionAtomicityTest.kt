package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.crypto.SodiumPrimitives
import dev.shinsou.kmp.sync.v3.e2ee.E2eeMode
import dev.shinsou.kmp.sync.v3.e2ee.E2eeState
import dev.shinsou.kmp.sync.v3.passkey.AuthCodeResult
import dev.shinsou.kmp.sync.v3.passkey.PasskeyAuthRequest
import dev.shinsou.kmp.sync.v3.passkey.PasskeyAuthenticator
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * ADR-0015 §11.14.1 and §11.14.12 A: signing in is one commit point (the SQLite transaction that writes the identity and the token slot
 * pointer together). Every step before it changes nothing that is in effect; every step after it is memory and best-effort cleanup.
 */
class SyncV3SessionAtomicityTest {
    private class StoppedException : RuntimeException("the app was stopped here")

    private fun slotWrite(key: String) = key.startsWith("sync.v3.session.")

    /** The device is signed in as alice with two synced favourites; [installationIds] gives it a stable id when set. */
    private suspend fun alice(server: FakeSyncServer, installationIds: SyncInstallationIdStore = SyncInstallationIdStore.None) =
        syncedAccount(server, installationIds)

    private suspend fun TestDevice.assertAliceIsStillSignedInWithHerData(server: FakeSyncServer, slot: String?, generation: Long, case: String) {
        assertEquals("account-alice", userId(), case)
        assertEquals(slot, store.meta(SyncV3Service.META_SESSION_SLOT), "$case: the pointer did not move")
        assertEquals(generation, service.sessionTokensForTest.currentGeneration, "$case: the generation did not move")
        assertEquals(2, favorites().size, case)
        assertTrue(store.recordKeys(SyncKinds.LIBRARY).isNotEmpty(), "$case: alice's sync data was not cleared")
        assertTrue(server.requests.isNotEmpty())
    }

    // ---- 1-2. the token slot write fails, or the caller is cancelled right after it ------------------------------------------------

    @Test
    fun aSlotWriteThatFailsLeavesTheOldIdentityAndTokensInEffect() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = alice(server)
        try {
            val slot = a.store.meta(SyncV3Service.META_SESSION_SLOT)
            val generation = a.service.sessionTokensForTest.currentGeneration
            a.keyValues.beforePut = { key -> if (slotWrite(key)) throw StoppedException() }

            val failure = runCatching { a.signIn(register = true, user = "bob") }.exceptionOrNull()
            a.keyValues.beforePut = null

            assertIs<SyncSignInIncompleteException>(failure)
            a.assertAliceIsStillSignedInWithHerData(server, slot, generation, "failed write")
            a.favorite(2)
            assertTrue(a.sync(), "alice's session still works")
        } finally {
            a.close()
        }
    }

    @Test
    fun aCallerCancelledRightAfterTheSlotWriteChangesNothingAndASecondSignInSucceeds() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = alice(server)
        try {
            val slot = a.store.meta(SyncV3Service.META_SESSION_SLOT)
            val generation = a.service.sessionTokensForTest.currentGeneration
            // The write itself went through (the secure store may or may not have completed it): the caller is cancelled right after.
            var caller: kotlinx.coroutines.Job? = null
            a.keyValues.afterPut = { key -> if (slotWrite(key)) caller?.cancel() }
            caller = launch(Dispatchers.Default) { a.signIn(register = true, user = "bob") }
            caller.join()
            a.keyValues.afterPut = null

            assertTrue(caller.isCancelled)

            a.assertAliceIsStillSignedInWithHerData(server, slot, generation, "cancelled")
            assertTrue(a.sync())
            // The half-written slot is overwritten by the next sign-in (bob exists on the server by now).
            a.signIn(register = false, user = "bob")
            assertEquals("account-bob", a.userId())
            assertTrue(a.sync())
        } finally {
            a.close()
        }
    }

    // ---- 3. the process ends after the slot write -------------------------------------------------------------------------------

    @Test
    fun aProcessEndingAfterTheSlotWriteRestartsWithAliceAndHerOwnTokens() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = alice(server)
        try {
            val slot = a.store.meta(SyncV3Service.META_SESSION_SLOT)
            val aliceAccess = a.storedAccessToken()
            a.keyValues.afterPut = { key -> if (slotWrite(key)) throw StoppedException() }
            runCatching { a.signIn(register = true, user = "bob") }
            a.keyValues.afterPut = null

            // "The process ended": a new service over the same database and secure store.
            a.restart().start()

            assertEquals("account-alice", a.userId())
            assertEquals(slot, a.store.meta(SyncV3Service.META_SESSION_SLOT))
            assertEquals(aliceAccess, a.storedAccessToken())
            a.favorite(2)
            assertTrue(a.sync(), "alice's old identity goes with alice's old tokens")
        } finally {
            a.close()
        }
    }

    // ---- 4. the identity transaction fails -------------------------------------------------------------------------------------

    @Test
    fun anIdentityWriteThatFailsAfterTheClearRollsBackWholeAndTheOldTokensStay() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = alice(server)
        try {
            val slot = a.store.meta(SyncV3Service.META_SESSION_SLOT)
            val generation = a.service.sessionTokensForTest.currentGeneration
            // bob signs in: his data replaces alice's (clearAll), then the identity is written; the last identity write fails.
            a.driver.execute(
                null,
                "CREATE TRIGGER fail_login_generation BEFORE INSERT ON sync3_meta WHEN NEW.k = 'login_generation' BEGIN SELECT RAISE(ABORT, 'the disk failed'); END",
                0,
            )

            val failure = runCatching { a.signIn(register = true, user = "bob") }.exceptionOrNull()
            a.driver.execute(null, "DROP TRIGGER fail_login_generation", 0)

            assertIs<SyncSignInIncompleteException>(failure)
            a.assertAliceIsStillSignedInWithHerData(server, slot, generation, "identity failed")
            assertTrue(a.sync())
        } finally {
            a.close()
        }
    }

    // ---- 5. the app ends after the commit ------------------------------------------------------------------------------------

    @Test
    fun anAppEndingAfterTheCommitStartsAgainWithTheNewAccountAndTheNewTokens() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = alice(server)
        try {
            val before = a.store.meta(SyncV3Service.META_SESSION_SLOT)
            a.signIn(register = true, user = "bob")
            val after = a.store.meta(SyncV3Service.META_SESSION_SLOT)
            assertNotEquals(before, after, "the pointer moved to the other slot")
            val bobAccess = a.storedAccessToken()

            // Whatever memory had or had not switched to, a restart reads only what is on disk.
            a.restart().start()

            assertEquals("account-bob", a.userId())
            assertEquals(bobAccess, a.storedAccessToken())
            assertTrue(a.sync())
            assertNull(a.keyValues.getString(SessionSlots.slotKey(before!!)), "alice's slot was removed")
        } finally {
            a.close()
        }
    }

    // ---- 6. what runs after the commit cannot undo it -----------------------------------------------------------------------

    @Test
    fun anAfterCommitStepThatFailsDoesNotUndoTheSignIn() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = alice(server)
        try {
            val tokens = a.service.sessionTokensForTest
            val generation = tokens.currentGeneration
            val fresh = SyncApi(server.client()).login(server.baseUrl, WireLoginRequest("alice", "password-123", WireDeviceInfo("A2", "desktop")))
            val address = SyncNetworkPolicy.parse(server.baseUrl)

            tokens.replaceSession(
                fresh,
                commitIdentity = { key -> a.store.writeSignInIdentity(address, fresh, key) },
                afterCommit = { throw StoppedException() },
            )

            assertEquals(generation + 1, tokens.currentGeneration)
            assertEquals(fresh.accessToken, tokens.cachedAccessToken)
            assertEquals(fresh.device.id, a.store.meta(SyncV3Service.META_DEVICE_ID), "the new identity is in effect")
            assertEquals(fresh.accessToken, a.storedAccessToken())
        } finally {
            a.close()
        }
    }

    // ---- 7. the old slot cannot be removed -----------------------------------------------------------------------------------

    @Test
    fun anOldSlotThatCouldNotBeRemovedIsClearedAtTheNextStart() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = alice(server)
        try {
            val old = a.store.meta(SyncV3Service.META_SESSION_SLOT)!!
            a.keyValues.beforeRemove = { key -> if (slotWrite(key)) throw StoppedException() }
            a.signIn(register = true, user = "bob")
            a.keyValues.beforeRemove = null
            assertNotNull(a.keyValues.getString(SessionSlots.slotKey(old)), "the removal failed: alice's old tokens are still there")

            a.restart().start()

            assertNull(a.keyValues.getString(SessionSlots.slotKey(old)), "removed when the app started")
            assertTrue(a.sync())
        } finally {
            a.close()
        }
    }

    // ---- 8. tokens an older build kept ---------------------------------------------------------------------------------------

    @Test
    fun anOlderBuildsTokensMoveIntoSlotAAndOnTheNextRunAgainTheResultIsTheSame() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = alice(server)
        try {
            val session = checkNotNull(a.storedSession())
            // The layout of an older build: two keys beside an expiry in the sync tables, no slot, no pointer.
            a.keyValues.putString(SyncV3Service.KEY_ACCESS_TOKEN, session.accessToken)
            a.keyValues.putString(SyncV3Service.KEY_REFRESH_TOKEN, session.refreshToken)
            a.store.setMeta(SyncV3Service.META_ACCESS_EXPIRES, session.accessExpiresAt.toString())
            a.store.setMeta(SyncV3Service.META_SESSION_SLOT, null)
            a.keyValues.remove(SessionSlots.slotKey("a"))
            a.keyValues.remove(SessionSlots.slotKey("b"))

            // The conversion is stopped after the slot was written (before the pointer and the removal of the old keys), then run again.
            a.keyValues.afterPut = { key -> if (slotWrite(key)) throw StoppedException() }
            a.restart().start()
            a.keyValues.afterPut = null
            a.restart().start()

            assertTrue(a.sync(), "the first request works")
            assertEquals("a", a.store.meta(SyncV3Service.META_SESSION_SLOT))
            assertEquals(session.refreshToken, a.storedSession()?.refreshToken, "the refresh token came along")
            assertEquals(session.accessToken, a.storedSession()?.accessToken)
            assertNull(a.keyValues.getString(SyncV3Service.KEY_ACCESS_TOKEN))
            assertNull(a.keyValues.getString(SyncV3Service.KEY_REFRESH_TOKEN))
            assertNull(a.store.meta(SyncV3Service.META_ACCESS_EXPIRES))
            assertEquals(a.store.meta(SyncV3Service.META_LOGIN_GENERATION), a.storedSession()?.sessionKey)
        } finally {
            a.close()
        }
    }

    // ---- 9. a slot that is not this sign-in's ------------------------------------------------------------------------------------

    @Test
    fun aSlotWhoseSessionKeyIsNotTheSignInsIsNeverUsedAndTheSessionExpiresWithTheDataKept() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = alice(server)
        try {
            a.store.setMeta(SyncV3Service.META_LOGIN_GENERATION, "another-sign-in")

            a.restart().start()

            assertTrue(a.service.state.value.sessionExpired)
            assertFalse(a.service.state.value.signedIn)
            assertFalse(a.sync())
            assertEquals(2, a.favorites().size, "the local data is kept")
            assertTrue(a.store.recordKeys(SyncKinds.LIBRARY).isNotEmpty())
        } finally {
            a.close()
        }
    }

    // ---- 10. the server already ended the old session --------------------------------------------------------------------------

    @Test
    fun aSameInstallationSignInThatFailsToCommitLeavesTheOldTokensDeadOnTheServerAndAskForANewSignIn() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = alice(server, InMemorySyncInstallationIdStore())
        try {
            a.keyValues.beforePut = { key -> if (slotWrite(key)) throw StoppedException() }
            val failure = runCatching { a.signIn(register = false) }.exceptionOrNull()
            a.keyValues.beforePut = null
            assertIs<SyncSignInIncompleteException>(failure)

            // The server gave the installation a new session and ended the old one: the old tokens answer 401, then the refresh fails too.
            assertFalse(a.sync())
            assertTrue(a.service.state.value.sessionExpired)
            assertEquals(2, a.favorites().size, "the local data is kept")
            // And signing in again works, as the same device.
            a.signIn(register = false)
            assertTrue(a.sync())
        } finally {
            a.close()
        }
    }

    // ---- 11. a request prepared for one sign-in is never sent under another -------------------------------------------------------------

    private fun routedClient(vararg servers: FakeSyncServer) = HttpClient(
        MockEngine { request ->
            val host = request.url.host
            servers.first { it.baseUrl.substringAfter("://").substringBefore(':') == host }.engine.execute(request)
        },
    )

    @Test
    fun aPasskeyListWaitingForTheTokenLockIsSentToTheServerOfTheSignInItWasReadUnderWithItsOwnToken() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val first = FakeSyncServer("http://127.0.0.1:8787")
        val second = FakeSyncServer("http://127.0.0.2:8787")
        val device = TestDevice(first.baseUrl, "A", routedClient(first, second))
        try {
            device.signIn(register = true)
            val address = SyncNetworkPolicy.parse(second.baseUrl)
            val inside = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            device.keyValues.beforePut = { key ->
                if (slotWrite(key)) {
                    inside.complete(Unit)
                    release.await()
                }
            }
            val signingIn = launch(Dispatchers.Default) { device.service.register(address, "bob", "password-123", null, null, null).getOrThrow() }
            withTimeout(10_000) { inside.await() }
            // The listing waits for the token lock that the sign-in holds.
            val listing = async(Dispatchers.Default) { device.service.passkeys.listPasskeys() }
            delay(150)
            device.keyValues.beforePut = null
            release.complete(Unit)
            signingIn.join()
            listing.await()

            val sentToFirst = first.authorizations.filter { it.first.endsWith("/me/passkeys") }
            assertTrue(sentToFirst.isEmpty(), "never to the old server: $sentToFirst")
            val sentToSecond = second.authorizations.filter { it.first.endsWith("/me/passkeys") }
            assertEquals(1, sentToSecond.size)
            assertTrue(sentToSecond.single().second!!.removePrefix("Bearer ") in second.issuedAccessTokens, "with the token of the sign-in whose server it went to")
        } finally {
            device.close()
        }
    }

    // ---- 12. the key from a passkey belongs to the sign-in that got it ------------------------------------------------------------------

    @Test
    fun aKeyFromAPasskeySignInOfAnEarlierSignInDoesNotUnlockTheNextOneAndIsWiped() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val credential = byteArrayOf(9, 8, 7, 6)
        val kPrf = SodiumPrimitives.randomBytes(32)
        val a = TestDevice(server, "A").also { it.signIn(register = true) }
        val c = TestDevice(server, "C").also { it.signIn() }
        try {
            assertTrue(a.sync())
            a.service.e2ee.enable(E2eeMode.Standard)
            server.addPasskey("alice", "Pixel", credential)
            server.registerPrfCredential("alice", credential)
            a.service.e2ee.addPrfWrap(credential, kPrf, "Pixel")
            assertIs<E2eeState.Locked>(c.service.e2ee.refresh())
            // The key arrives for the sign-in c had; before it is used, c signs in again (a new sign-in of the same account).
            val binding = c.service.e2ee.captureBinding()
            c.service.logout()
            c.signIn()
            assertIs<E2eeState.Locked>(c.service.e2ee.refresh())

            val failure = assertFailsWith<SyncApiException> { c.service.e2ee.unlockWithPrf(binding, credential, kPrf) }

            assertEquals(401, failure.status)
            assertIs<E2eeState.Locked>(c.state(), "the account of the new sign-in is not unlocked by the old sign-in's key")
            assertFalse(c.hasAnyKey())
            // The same key with the sign-in's own binding does unlock.
            c.service.e2ee.unlockWithPrf(c.service.e2ee.captureBinding(), credential, kPrf)
            assertIs<E2eeState.Unlocked>(c.state())
        } finally {
            a.close()
            c.close()
        }
    }

    @Test
    fun aPrfEnrolmentWhoseAccountChangedInTheBrowserWritesNothingToTheOtherAccountsKeyring() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val credential = byteArrayOf(9, 8, 7, 6)
        val browser = FakePasskeyBrowser(server).also { it.kPrf = SodiumPrimitives.randomBytes(32) }
        lateinit var device: TestDevice
        val authenticator = object : PasskeyAuthenticator {
            override val supported: Boolean = true

            override suspend fun authorize(request: PasskeyAuthRequest): AuthCodeResult {
                val result = browser.authorize(request)
                device.service.logout()
                device.signIn(register = true, user = "bob")
                device.service.e2ee.enable(E2eeMode.Standard)
                return result
            }
        }
        device = TestDevice(server, "A", passkeyAuthenticator = authenticator).also { it.signIn(register = true) }
        try {
            assertTrue(device.sync())
            device.service.e2ee.enable(E2eeMode.Standard)
            server.addPasskey("alice", "Pixel", credential)
            val bobBefore = { runCatching { server.keyringVersion("bob") }.getOrDefault(-1) }

            val outcome = device.service.passkeys.enrollPrfUnlock(null)

            assertTrue(outcome.isFailure, "the hand-off was for alice's sign-in")
            assertEquals("account-bob", device.userId())
            assertTrue("prf" !in server.keyring("bob")?.wraps.orEmpty().map { it.type }, "nothing was written into bob's keyring")
            assertTrue(server.tokenExchanges.isEmpty(), "no exchange went out under bob's token")
            assertTrue(bobBefore() >= 0)
        } finally {
            device.close()
        }
    }
}
