package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.crypto.SodiumPrimitives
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
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The twenty-first review (ADR-0015, "第二十一輪"): an unknown binding is not guessed, a damaged clock does not fail the page, the code exchange is the service's. */
class SyncV3TwentyFirstRoundTest {
    private val address = SyncNetworkPolicy.parse("http://127.0.0.1:8787")

    // ---- 1. an unknown binding -------------------------------------------------------------------------------------------------------------

    @Test
    fun anUnknownBindingWithALostSecretAndALostAnswerIsNotRepeatedNorRevokedAndAsksForANewSignIn() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val ids = InMemorySyncInstallationIdStore()
        val a = syncedAccount(server, ids) // the server holds a secret hash for the device
        try {
            a.store.setMeta(SyncV3Service.META_SIGNIN_INSTALLATION, null) // a sign-in from before the binding was written down
            ids.secret = null // and the secret is gone
            server.dropRefreshResponses = 1
            server.expireAccessTokens()

            assertFalse(a.sync())

            assertEquals(1, server.refreshAttempts.size, "the unknown outcome was not repeated")
            assertTrue(server.refreshCodes.isEmpty(), "nothing was reused: ${server.refreshCodes}")
            assertTrue(a.service.state.value.sessionExpired)
            assertTrue(a.service.state.value.sessionExpiredUnconfirmed)
        } finally {
            a.close()
        }
    }

    @Test
    fun anUnboundOldSignInKeepsItsCredentialsWhenAnInstallationRecordAppearsAndIsLostAgain() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = syncedAccount(server) // signed in without an installation
        try {
            a.store.setMeta(SyncV3Service.META_SIGNIN_INSTALLATION, null)
            val ids = InMemorySyncInstallationIdStore("0b1a7c0e-0000-4000-8000-000000000000", "S".repeat(43))
            a.installationIds = ids
            a.restart().start()
            server.expireAccessTokens()
            assertTrue(a.sync())

            ids.secret = null
            server.expireAccessTokens()
            assertTrue(a.sync(), "no record is no reason to clear the credentials")

            assertFalse(a.service.state.value.sessionExpired)
            assertNotNull(a.storedRefreshToken())
        } finally {
            a.close()
        }
    }

    // ---- 6. a damaged clock does not fail the page --------------------------------------------------------------------------------------------

    @Test
    fun aTombstoneWithAMissingOrMistypedClockLeavesTheRestOfThePageApplied() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = plainDevice(server, titles = 4)
        try {
            val good = "1700000000100:0:devA"
            val page = """{"records":[
                {"kind":"library","key":"missing","seq":1,"deleted":{"value":true}},
                {"kind":"library","key":"typed","seq":2,"deleted":{"value":true,"clock":12345}},
                {"kind":"library","key":"cleared","seq":3,"cleared":{"x":1}},
                {"kind":"category","key":"fine","seq":4,"fields":{"name":"Fine"},"clocks":{"name":"$good"}}
            ],"nextSince":4,"hasMore":false}"""
            val decoded = SyncWireJson.decodeFromString(WireChanges.serializer(), page)

            assertEquals(4, decoded.records.size, "the page decodes")
            assertTrue(a.sync())
            a.service.pullerForTest.ingest(decoded.records, null)

            assertEquals(3, a.store.clockUnverifiedCount(), "the three damaged records are unverified")
            assertNotNull(a.store.loadRecord(SyncKinds.CATEGORY, "fine"), "the record beside them was applied")
            assertNull(a.store.loadRecord(SyncKinds.LIBRARY, "missing"))
        } finally {
            a.close()
        }
    }

    // ---- 7. the code exchange belongs to the service's work -----------------------------------------------------------------------------------

    @Test
    fun aCallerCancelledWhileTheExchangeAnswerIsOnItsWayStillGetsTheSignInCommitted() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val seed = TestDevice(server, "A").also { it.signIn(register = true) }
        val browser = FakePasskeyBrowser(server)
        val b = TestDevice(server, "B", passkeyAuthenticator = browser, installationIds = InMemorySyncInstallationIdStore())
        try {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            // The server completes the exchange (the old session of nobody is replaced: this is the first sign-in), and its answer is held on the way.
            server.onResponse = { label ->
                if (label.contains("/auth/app/token")) {
                    server.onResponse = null
                    entered.complete(Unit)
                    runBlocking { release.await() }
                }
            }
            val caller = launch(Dispatchers.Default) { b.service.passkeys.signInWithPasskey(address) }
            withTimeout(15_000) { entered.await() }
            caller.cancel()
            caller.join()
            release.complete(Unit)

            withTimeout(15_000) { while (b.store.meta(SyncV3Service.META_SIGNED_IN) != "1") delay(20) }
            assertNotNull(b.storedRefreshToken(), "the tokens the server made were committed although the caller was cancelled")
            assertTrue(b.sync())
        } finally {
            server.onResponse = null
            seed.close()
            b.close()
        }
    }

    // ---- 22. a failure or a cancellation right after the slot is reserved releases it ---------------------------------------------------------

    @Test
    fun aFailureOrCancellationBeforeTheKeysExistReleasesTheSlotAndALaterPasskeySignInWorks() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val seed = TestDevice(server, "A").also { it.signIn(register = true) }
        val browser = FakePasskeyBrowser(server)
        val b = TestDevice(server, "B", passkeyAuthenticator = browser, installationIds = InMemorySyncInstallationIdStore())
        try {
            val passkeys = b.service.passkeys as SyncPasskeyClient

            // The crypto step throws.
            passkeys.beforeKeysForTest = { error("the crypto library did not start") }
            assertTrue(passkeys.signInWithPasskey(address).isFailure)

            // The caller is cancelled while that step waits.
            val entered = CompletableDeferred<Unit>()
            passkeys.beforeKeysForTest = {
                entered.complete(Unit)
                CompletableDeferred<Unit>().await()
            }
            val caller = launch(Dispatchers.Default) { passkeys.signInWithPasskey(address) }
            withTimeout(15_000) { entered.await() }
            caller.cancel()
            caller.join()

            // Neither left the slot reserved: a sign-in is not refused as "in progress".
            passkeys.beforeKeysForTest = null
            passkeys.signInWithPasskey(address).getOrThrow()
            assertTrue(b.service.state.value.signedIn)
        } finally {
            seed.close()
            b.close()
        }
    }
}
