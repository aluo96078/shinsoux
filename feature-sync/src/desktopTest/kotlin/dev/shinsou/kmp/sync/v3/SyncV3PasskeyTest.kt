package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.crypto.SodiumPrimitives
import dev.shinsou.kmp.crypto.e2ee.Base64Url
import dev.shinsou.kmp.sync.v3.e2ee.E2eeMode
import dev.shinsou.kmp.sync.v3.e2ee.E2eeState
import dev.shinsou.kmp.sync.v3.e2ee.E2eeStateException
import dev.shinsou.kmp.sync.v3.e2ee.ReauthRequiredException
import dev.shinsou.kmp.sync.v3.passkey.PasskeyCancelledException
import dev.shinsou.kmp.sync.v3.passkey.PasskeyException
import dev.shinsou.kmp.sync.v3.passkey.PasskeyFailure
import dev.shinsou.kmp.sync.v3.passkey.PasskeyIntent
import dev.shinsou.kmp.sync.v3.e2ee.E2eeKeyStore
import io.ktor.http.Url
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** ADR-0015 §6.5、§6.6: Passkey sign-in, registration, adding, PRF unlock and reauth through the service. */
class SyncV3PasskeyTest {
    private val credential = byteArrayOf(9, 8, 7, 6)
    private val address get() = SyncNetworkPolicy.parse("http://127.0.0.1:8787")

    private fun TestDevice.state(): E2eeState = service.e2ee.state.value

    private fun TestDevice.wrapTypes(server: FakeSyncServer): List<String> = server.keyring("alice")?.wraps.orEmpty().map { it.type }

    /** alice, signed in on "A" (password), encryption on; a PRF wrap for [credential] with [kPrf]. */
    private suspend fun encryptedWithPrf(server: FakeSyncServer, kPrf: ByteArray): TestDevice {
        val a = TestDevice(server, "A")
        a.signIn(register = true)
        server.addPasskey("alice", "Pixel", credential)
        assertTrue(a.sync())
        a.service.e2ee.enable(E2eeMode.Standard)
        server.registerPrfCredential("alice", credential)
        a.service.e2ee.addPrfWrap(credential, kPrf, "Pixel")
        return a
    }

    private fun newDevice(server: FakeSyncServer, browser: FakePasskeyBrowser, name: String = "B") =
        TestDevice(server, name, passkeyAuthenticator = browser)

    // ---- sign in -------------------------------------------------------------------------------

    @Test
    fun theInstallationIdTravelsInTheDeviceParameterAndTheSecretInTheExchangeBodyAndTheServerClaimsTheDeviceByThem() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val seed = TestDevice(server, "A").also { it.signIn(register = true) }
        val browser = FakePasskeyBrowser(server)
        val ids = InMemorySyncInstallationIdStore()
        val b = TestDevice(server, "B", passkeyAuthenticator = browser, installationIds = ids)
        try {
            b.service.passkeys.signInWithPasskey(address).getOrThrow()

            val id = checkNotNull(ids.stored)
            val request = browser.requests.single()
            assertEquals(id, request.device.installationId)
            // The page reads it from `device` (base64url of a JSON object) and sends it on with its `/web/app-auth/complete`.
            val device = Url(request.urlFor("shinsou://auth/callback")).parameters["device"]!!
            val json = Json.parseToJsonElement(Base64Url.decode(device)!!.decodeToString()).jsonObject
            assertEquals(id, json["installationId"]?.jsonPrimitive?.content)
            // The secret is never in the URL (the page refuses it); it goes in the body of the token exchange, which the row claims below prove.
            assertTrue("installationSecret" !in json, "the /app-auth URL carries no secret")
            assertTrue(!(b.store.meta(SyncV3Service.META_SYNC_DEVICE_ID) ?: "").contains(id), "the server's own name for the device row says nothing about the installation")

            // The same installation signing in again with a passkey takes the same device row.
            val device1 = b.store.meta(SyncV3Service.META_DEVICE_ID)
            b.service.logout()
            b.service.passkeys.signInWithPasskey(address).getOrThrow()
            assertNotEquals(device1, b.store.meta(SyncV3Service.META_DEVICE_ID), "signed out: the row was revoked, a new one replaces it")
            val device2 = b.store.meta(SyncV3Service.META_DEVICE_ID)
            b.service.passkeys.signInWithPasskey(address).getOrThrow() // no sign-out in between
            assertEquals(device2, b.store.meta(SyncV3Service.META_DEVICE_ID), "the live row of the installation is claimed again")
        } finally {
            seed.close()
            b.close()
        }
    }

    @Test
    fun passkeySignInOpensTheHandOffWithPkceAndSignsIn() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val seed = TestDevice(server, "A").also { it.signIn(register = true) }
        val browser = FakePasskeyBrowser(server)
        val b = newDevice(server, browser)
        try {
            assertTrue(b.service.passkeys.passkeySupported)
            b.service.passkeys.signInWithPasskey(address).getOrThrow()

            assertTrue(b.service.state.value.signedIn)
            assertEquals("alice", b.service.state.value.username)
            val request = browser.requests.single()
            assertEquals(PasskeyIntent.Login, request.intent)
            assertEquals("http://127.0.0.1:8787/app-auth", request.authorizeUrl)
            assertNotNull(request.epk, "a login asks for the PRF result too")
            assertEquals("B", request.device.name)
            assertEquals("desktop", request.device.platform)
            assertTrue(b.sync(), "the session works")
            assertEquals(E2eeState.Off, b.state(), "the server said the account is not encrypted")
        } finally {
            seed.close()
            b.close()
        }
    }

    @Test
    fun passkeySignInUnlocksAnEncryptedAccountThroughThePrfResult() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val kPrf = SodiumPrimitives.randomBytes(32)
        val a = encryptedWithPrf(server, kPrf)
        val browser = FakePasskeyBrowser(server).also { it.kPrf = kPrf }
        val b = newDevice(server, browser)
        try {
            b.service.passkeys.signInWithPasskey(address).getOrThrow()
            assertEquals(E2eeState.Unlocked(1, E2eeMode.Standard), b.state(), "unlocked right after the sign-in")
            assertTrue(b.sync())
        } finally {
            a.close()
            b.close()
        }
    }

    @Test
    fun thePrfUnlockAfterSignInSurvivesTheCallerBeingCancelled() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val kPrf = SodiumPrimitives.randomBytes(32)
        val a = encryptedWithPrf(server, kPrf)
        val browser = FakePasskeyBrowser(server).also { it.kPrf = kPrf }
        val b = newDevice(server, browser)
        try {
            val reached = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            // The unlock is the only thing that writes the key: hold it there, the way a screen change would cut it off.
            b.keyValues.beforePut = { key ->
                if (key == E2eeKeyStore.KEY) {
                    reached.complete(Unit)
                    release.await()
                }
            }
            val caller = launch(Dispatchers.Default) { b.service.passkeys.signInWithPasskey(address) }
            reached.await()
            caller.cancelAndJoin() // the sign-in switched the screen: the UI coroutine is gone
            release.complete(Unit)
            withTimeout(10_000) { while (b.state() !is E2eeState.Unlocked) delay(20) }
            assertEquals(E2eeState.Unlocked(1, E2eeMode.Standard), b.state())
            assertTrue(b.sync())
        } finally {
            a.close()
            b.close()
        }
    }

    @Test
    fun thePrfUnlockIsOwnedByTheServiceBeforeTheSignedInStateIsPublished() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val kPrf = SodiumPrimitives.randomBytes(32)
        val a = encryptedWithPrf(server, kPrf)
        val browser = FakePasskeyBrowser(server).also { it.kPrf = kPrf }
        val b = newDevice(server, browser)
        try {
            val reached = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            b.keyValues.beforePut = { key ->
                if (key == E2eeKeyStore.KEY) {
                    reached.complete(Unit)
                    release.await()
                }
            }
            val caller = launch(Dispatchers.Default) { b.service.passkeys.signInWithPasskey(address) }
            // The screen goes away the moment the signed-in state is published.
            val watcher = launch(Dispatchers.Default) {
                b.service.state.first { it.signedIn }
                caller.cancel()
            }
            withTimeout(10_000) { reached.await() } // the unlock started although its caller is gone
            watcher.join()
            release.complete(Unit)
            withTimeout(10_000) { while (b.state() !is E2eeState.Unlocked) delay(20) }
            assertEquals(E2eeState.Unlocked(1, E2eeMode.Standard), b.state())
        } finally {
            a.close()
            b.close()
        }
    }

    @Test
    fun withoutAPrfResultTheEncryptedAccountStaysLocked() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = encryptedWithPrf(server, SodiumPrimitives.randomBytes(32))
        val browser = FakePasskeyBrowser(server)
        val b = newDevice(server, browser)
        try {
            b.service.passkeys.signInWithPasskey(address).getOrThrow()
            assertTrue(b.service.state.value.signedIn)
            assertIs<E2eeState.Locked>(b.service.e2ee.refresh())
        } finally {
            a.close()
            b.close()
        }
    }

    @Test
    fun aSealedPrfThatFailsTheChecksJustLeavesTheAccountLocked() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val kPrf = SodiumPrimitives.randomBytes(32)
        val a = encryptedWithPrf(server, kPrf)
        val browser = FakePasskeyBrowser(server)
        val b = newDevice(server, browser)
        try {
            // The seal names another credential than the answer does.
            browser.kPrf = kPrf
            browser.sealUnderOtherCredential = true
            b.service.passkeys.signInWithPasskey(address).getOrThrow()
            assertIs<E2eeState.Locked>(b.service.e2ee.refresh())
            b.service.logout()

            // A well-sealed but wrong key: the keyring's check refuses it.
            browser.sealUnderOtherCredential = false
            browser.kPrf = SodiumPrimitives.randomBytes(32)
            b.service.passkeys.signInWithPasskey(address).getOrThrow()
            assertTrue(b.service.state.value.signedIn)
            assertIs<E2eeState.Locked>(b.service.e2ee.refresh())
        } finally {
            a.close()
            b.close()
        }
    }

    @Test
    fun aCancelledBrowserIsACancellationAndNothingIsSignedIn() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val seed = TestDevice(server, "A").also { it.signIn(register = true) }
        val browser = FakePasskeyBrowser(server).also { it.cancel = true }
        val b = newDevice(server, browser)
        try {
            assertIs<PasskeyCancelledException>(b.service.passkeys.signInWithPasskey(address).exceptionOrNull())
            assertFalse(b.service.state.value.signedIn)
        } finally {
            seed.close()
            b.close()
        }
    }

    @Test
    fun aTamperedStateFailsTheSignIn() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val seed = TestDevice(server, "A").also { it.signIn(register = true) }
        val browser = FakePasskeyBrowser(server).also { it.tamperState = true }
        val b = newDevice(server, browser)
        try {
            val failure = assertIs<PasskeyException>(b.service.passkeys.signInWithPasskey(address).exceptionOrNull())
            assertEquals(PasskeyFailure.Protocol, failure.failure)
            assertFalse(b.service.state.value.signedIn)
            assertTrue(server.tokenExchanges.isEmpty(), "the code was never exchanged")
        } finally {
            seed.close()
            b.close()
        }
    }

    @Test
    fun registeringWithAPasskeyCreatesAPasswordlessAccount() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val browser = FakePasskeyBrowser(server, username = "newbie")
        val b = newDevice(server, browser)
        try {
            b.service.passkeys.registerWithPasskey(address).getOrThrow()
            assertTrue(b.service.state.value.signedIn)
            assertEquals("newbie", b.service.state.value.username)
            assertEquals(PasskeyIntent.Register, browser.requests.single().intent)
            assertFalse(server.hasPassword("newbie"))
            assertFalse(b.service.passkeys.account().getOrThrow().hasPassword)
        } finally {
            b.close()
        }
    }

    @Test
    fun aServerWithoutPasskeysFailsBeforeTheBrowserOpens() = runBlocking<Unit> {
        val server = FakeSyncServer().also { it.passkeysEnabled = false }
        val browser = FakePasskeyBrowser(server)
        val b = newDevice(server, browser)
        try {
            val failure = assertIs<SyncApiException>(b.service.passkeys.signInWithPasskey(address).exceptionOrNull())
            assertEquals("feature_disabled", failure.code)
            assertTrue(browser.requests.isEmpty())

            server.passkeysEnabled = true
            server.passwordlessEnabled = false
            assertEquals("feature_disabled", assertIs<SyncApiException>(b.service.passkeys.registerWithPasskey(address).exceptionOrNull()).code)
            assertTrue(browser.requests.isEmpty())
        } finally {
            b.close()
        }
    }

    @Test
    fun aDeviceWithoutAnAuthenticatorHasNoPasskeyButtons() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val plain = TestDevice(server, "plain")
        val unsupported = newDevice(server, FakePasskeyBrowser(server).also { it.supported = false }, "off")
        try {
            assertFalse(plain.service.passkeys.passkeySupported)
            assertFalse(unsupported.service.passkeys.passkeySupported)
            assertEquals(PasskeyFailure.Unavailable, assertIs<PasskeyException>(plain.service.passkeys.signInWithPasskey(address).exceptionOrNull()).failure)
        } finally {
            plain.close()
            unsupported.close()
        }
    }

    // ---- signed in: adding, PRF unlock, reauth -----------------------------------------------------

    @Test
    fun addingAPasskeyOnAnUnlockedAccountAlsoAddsItsPrfUnlock() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val browser = FakePasskeyBrowser(server)
        val a = TestDevice(server, "A", passkeyAuthenticator = browser).also { it.signIn(register = true) }
        val c = TestDevice(server, "C").also { it.signIn() }
        try {
            assertTrue(a.sync())
            a.service.e2ee.enable(E2eeMode.Standard)
            val kPrf = SodiumPrimitives.randomBytes(32)
            browser.kPrf = kPrf
            server.addPasskey("alice", "New key", credential)

            val result = a.service.passkeys.enrollPasskey().getOrThrow()
            assertEquals(Base64Url.encode(credential), result.credentialId)
            assertTrue(result.prfWrapped)
            assertTrue("prf" in a.wrapTypes(server))
            assertEquals("New key", a.service.e2ee.wraps().single { it.type == "prf" }.label, "labelled with the passkey's name")

            // Another device unlocks with that key.
            assertIs<E2eeState.Locked>(c.service.e2ee.refresh())
            c.service.e2ee.unlockWithPrf(credential, kPrf)
            assertIs<E2eeState.Unlocked>(c.state())
        } finally {
            a.close()
            c.close()
        }
    }

    @Test
    fun addingAPasskeyWithoutAPrfResultOnlyAddsThePasskey() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val browser = FakePasskeyBrowser(server)
        val a = TestDevice(server, "A", passkeyAuthenticator = browser).also { it.signIn(register = true) }
        try {
            assertTrue(a.sync())
            a.service.e2ee.enable(E2eeMode.Standard)
            val result = a.service.passkeys.enrollPasskey().getOrThrow()
            assertFalse(result.prfWrapped)
            assertEquals(listOf("recovery"), a.wrapTypes(server))
            assertEquals(PasskeyIntent.Enroll, browser.requests.single().intent)
        } finally {
            a.close()
        }
    }

    @Test
    fun addingAPasskeyOnAnAccountWithoutEncryptionSendsNoEpk() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val browser = FakePasskeyBrowser(server)
        val a = TestDevice(server, "A", passkeyAuthenticator = browser).also { it.signIn(register = true) }
        try {
            val result = a.service.passkeys.enrollPasskey().getOrThrow()
            assertFalse(result.prfWrapped)
            assertNull(browser.requests.single().epk)
        } finally {
            a.close()
        }
    }

    @Test
    fun enrollingAPrfUnlockNeedsAnUnlockedAccountAndAPrfResult() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val browser = FakePasskeyBrowser(server)
        val a = TestDevice(server, "A", passkeyAuthenticator = browser).also { it.signIn(register = true) }
        try {
            assertTrue(a.sync())
            // Encryption is off: nothing to wrap.
            assertIs<E2eeStateException>(a.service.passkeys.enrollPrfUnlock().exceptionOrNull())
            assertTrue(browser.requests.isEmpty())

            a.service.e2ee.enable(E2eeMode.Standard)
            server.addPasskey("alice", "Key", credential)
            // The authenticator gave no PRF result.
            assertEquals(PasskeyFailure.PrfUnavailable, assertIs<PasskeyException>(a.service.passkeys.enrollPrfUnlock().exceptionOrNull()).failure)

            browser.kPrf = SodiumPrimitives.randomBytes(32)
            // The browser used another passkey than the one asked for.
            assertEquals(PasskeyFailure.Protocol, assertIs<PasskeyException>(a.service.passkeys.enrollPrfUnlock("AAAA").exceptionOrNull()).failure)
            assertEquals(listOf("recovery"), a.wrapTypes(server))

            val result = a.service.passkeys.enrollPrfUnlock(Base64Url.encode(credential)).getOrThrow()
            assertTrue(result.prfWrapped)
            assertTrue("prf" in a.wrapTypes(server))
            assertEquals(PasskeyIntent.Prf, browser.requests.last().intent)
        } finally {
            a.close()
        }
    }

    @Test
    fun aLockedDeviceUnlocksWithThePasskeyHandOff() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val kPrf = SodiumPrimitives.randomBytes(32)
        val a = encryptedWithPrf(server, kPrf)
        val browser = FakePasskeyBrowser(server)
        val b = newDevice(server, browser).also { it.signIn() }
        try {
            assertIs<E2eeState.Locked>(b.service.e2ee.refresh())
            // No PRF result: the unlock fails and the device stays locked.
            assertEquals(PasskeyFailure.PrfUnavailable, assertIs<PasskeyException>(b.service.passkeys.unlockWithPasskey().exceptionOrNull()).failure)
            assertIs<E2eeState.Locked>(b.state())

            browser.kPrf = kPrf
            b.service.passkeys.unlockWithPasskey().getOrThrow()
            assertEquals(E2eeState.Unlocked(1, E2eeMode.Standard), b.state())
            // An unlocked account has nothing to unlock.
            assertIs<E2eeStateException>(b.service.passkeys.unlockWithPasskey().exceptionOrNull())
        } finally {
            a.close()
            b.close()
        }
    }

    @Test
    fun aPasskeyReauthMarksThisDeviceOnTheServer() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val browser = FakePasskeyBrowser(server)
        val a = TestDevice(server, "A", passkeyAuthenticator = browser).also { it.signIn(register = true) }
        try {
            assertTrue(server.reauthedDevices.isEmpty())
            a.service.passkeys.reauthWithPasskey().getOrThrow()
            assertEquals(1, server.reauthedDevices.size)
            assertEquals(PasskeyIntent.Reauth, browser.requests.single().intent)
            assertNull(browser.requests.single().epk)
        } finally {
            a.close()
        }
    }

    // ---- the list, the password -------------------------------------------------------------------

    @Test
    fun passkeysCanBeListedRenamedAndDeletedAndDeletingNeedsRecentReauth() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val kPrf = SodiumPrimitives.randomBytes(32)
        val a = encryptedWithPrf(server, kPrf)
        server.addPasskey("alice", "Second", byteArrayOf(5, 5), prfCapable = false)
        try {
            val list = a.service.passkeys.listPasskeys().getOrThrow()
            assertEquals(listOf("Pixel", "Second"), list.map { it.name })
            assertTrue(list.first().prfCapable)
            assertEquals(2, a.service.passkeys.account().getOrThrow().passkeyCount)

            assertEquals("Renamed", a.service.passkeys.renamePasskey(list.first().id, " Renamed ").getOrThrow().name)

            server.requireReauth = true
            assertIs<ReauthRequiredException>(a.service.passkeys.deletePasskey(list.first().id).exceptionOrNull())
            server.requireReauth = false
            assertTrue("prf" in a.wrapTypes(server))
            a.service.passkeys.deletePasskey(list.first().id).getOrThrow()
            assertEquals(listOf("Second"), a.service.passkeys.listPasskeys().getOrThrow().map { it.name })
            assertFalse("prf" in a.wrapTypes(server), "the server dropped the matching unlock")
            assertTrue(a.service.e2ee.wraps().none { it.type == "prf" }, "and the app re-read the keyring")
        } finally {
            a.close()
        }
    }

    @Test
    fun theLastLoginMethodCannotBeDeleted() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val browser = FakePasskeyBrowser(server, username = "solo")
        val b = newDevice(server, browser)
        try {
            b.service.passkeys.registerWithPasskey(address).getOrThrow()
            val only = server.addPasskey("solo", "Only", byteArrayOf(4))
            assertEquals("last_login_method", assertIs<SyncApiException>(b.service.passkeys.deletePasskey(only.id).exceptionOrNull()).code)
            assertEquals(1, server.passkeys("solo").size)
        } finally {
            b.close()
        }
    }

    @Test
    fun aPasswordCanBeChangedRemovedAndSetAgain() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = TestDevice(server, "A").also { it.signIn(register = true) }
        server.addPasskey("alice", "Key", byteArrayOf(3))
        try {
            assertTrue(a.service.passkeys.account().getOrThrow().hasPassword)
            assertEquals("invalid_credentials", assertIs<SyncApiException>(a.service.passkeys.setPassword("new-password-1", "wrong").exceptionOrNull()).code)
            a.service.passkeys.setPassword("new-password-1", "password-123").getOrThrow()

            server.requireReauth = true
            assertIs<ReauthRequiredException>(a.service.passkeys.removePassword().exceptionOrNull())
            server.requireReauth = false
            a.service.passkeys.removePassword().getOrThrow()
            assertFalse(server.hasPassword("alice"))
            assertFalse(a.service.passkeys.account().getOrThrow().hasPassword)

            a.service.passkeys.setPassword("another-password", null).getOrThrow()
            assertTrue(server.hasPassword("alice"))
        } finally {
            a.close()
        }
    }
}
