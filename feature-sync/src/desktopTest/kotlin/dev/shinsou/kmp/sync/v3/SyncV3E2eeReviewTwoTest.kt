package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.crypto.SodiumPrimitives
import dev.shinsou.kmp.crypto.e2ee.Base64Url
import dev.shinsou.kmp.crypto.e2ee.Keyring
import dev.shinsou.kmp.sync.v3.e2ee.E2eeKeyStore
import dev.shinsou.kmp.sync.v3.e2ee.E2eeMode
import dev.shinsou.kmp.sync.v3.e2ee.E2eeState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Review round 2 (docs/architecture/0015): catch-up on required instances, strict status parsing, size preflight, and the rest. */
class SyncV3E2eeReviewTwoTest {
    private val titles = 4

    private fun TestDevice.state(): E2eeState = service.e2ee.state.value

    private suspend fun TestDevice.seedTitles() {
        repeat(titles) { t ->
            val manga = repository.upsertManga(fixtures.manga("t$t", "Title $t", favorite = false))
            repository.upsertChapters(fixtures.chapters(manga.id, "t$t", (1..2).map { "u$it" }))
        }
    }

    private suspend fun plainDevice(server: FakeSyncServer, name: String = "A", register: Boolean = true): TestDevice {
        val device = TestDevice(server, name)
        device.seedTitles()
        device.signIn(register = register)
        return device
    }

    private suspend fun TestDevice.favorite(index: Int) {
        repository.toggleMangaFavorite(repository.currentSnapshot.mangas[index].id)
    }

    private fun libraryKeys(server: FakeSyncServer) = server.accountRecords("alice").keys.filter { it.first == SyncKinds.LIBRARY }.map { it.second }

    private fun workOf(remoteId: String, title: String): WireWork {
        val key = WorkKey(1, TestSourceKey.packageId, TestSourceKey.sourceId, remoteId)
        return WireWork(packageId = key.packageId, sourceId = key.sourceId, remoteId = remoteId, hash = key.hash, title = title)
    }

    private fun TestDevice.keyStore() = E2eeKeyStore(keyValues)
    private fun TestDevice.url() = store.meta(SyncV3Service.META_SERVER_URL)!!
    private fun TestDevice.userId() = store.meta(SyncV3Service.META_USER_ID)!!

    // ---- H3: a status body is only trusted whole -------------------------------------------------------------

    @Test
    fun anUnreadableStatusPausesSyncAndNeverDeletesTheKeys() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = plainDevice(server)
        try {
            a.favorite(0)
            assertTrue(a.sync())
            a.service.e2ee.enable(E2eeMode.Standard)
            assertTrue(a.sync())
            val real = server.keyring("alice")!!
            val keyring = SyncWireJson.encodeToString(Keyring.serializer(), real)
            val pushes = server.pushBodies.size
            val bodies = listOf(
                "{}",
                """{"encryption":"none"}""",
                """{"epoch":1}""",
                """{"encryption":"e2ee","epoch":1}""",
                """{"encryption":"e2ee_blinded","epoch":1,"keyring":$keyring}""",
                """{"encryption":"e2ee","epoch":2,"keyring":$keyring}""",
                """{"encryption":"none","epoch":0,"keyring":$keyring}""",
            )
            for (body in bodies) {
                server.rawE2eeStatusBody = body
                assertFailsWith<SyncApiException>(body) { a.service.e2ee.refresh() }
                assertEquals(E2eeState.Unknown, a.state(), body)
                assertTrue(a.keyStore().hasAny(a.url(), a.userId()), "the key survives: $body")
                a.favorite(2)
                assertFalse(a.sync(), body)
                a.favorite(2)
                assertEquals(pushes, server.pushBodies.size, "nothing is sent: $body")
            }
            server.rawE2eeStatusBody = null
            assertEquals(E2eeState.Unlocked(1, E2eeMode.Standard), a.service.e2ee.refresh(), "the keys were untouched")
        } finally {
            a.close()
        }
    }

    // ---- reset cancelled ------------------------------------------------------------------------------------------

    @Test
    fun aCancelledResetLeavesTheStateUnknownUntilTheServerIsRead() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = plainDevice(server)
        try {
            a.favorite(0)
            assertTrue(a.sync())
            a.service.e2ee.enable(E2eeMode.Standard)
            // Cancelled once the server has done it, before its answer is read.
            val job = launch(Dispatchers.Default, CoroutineStart.LAZY) { a.service.e2ee.resetNow() }
            server.onResponse = { label ->
                if (label.endsWith("/me/e2ee/reset")) {
                    server.onResponse = null
                    job.cancel()
                }
            }
            job.join()

            assertTrue(job.isCancelled)
            assertNotEquals(E2eeState.Unlocked(1, E2eeMode.Standard), a.state(), "the old state is not trusted after a cancelled reset")
            assertEquals(E2eeState.Off, a.service.e2ee.refresh(), "the next read shows what the server did")
        } finally {
            a.close()
        }
    }

    @Test
    fun aCancelledResetThatTheServerDoesAfterTheNextReadIsConfirmedByTheUser() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = plainDevice(server)
        val mayGoOn = CompletableDeferred<Unit>()
        val done = CompletableDeferred<Unit>()
        try {
            a.favorite(0)
            assertTrue(a.sync())
            a.service.e2ee.enable(E2eeMode.Standard)
            // Cancelled while the request waits at the server.
            val job = launch(Dispatchers.Default, CoroutineStart.LAZY) { a.service.e2ee.resetNow() }
            server.beforeReset = {
                server.beforeReset = null
                job.cancel()
                runBlocking { mayGoOn.await() }
            }
            server.onResponse = { label -> if (label.endsWith("/me/e2ee/reset")) done.complete(Unit) }
            job.join()

            assertEquals(E2eeState.Unlocked(1, E2eeMode.Standard), a.service.e2ee.refresh(), "nothing was reset yet")
            mayGoOn.complete(Unit)
            withTimeout(20_000) { done.await() }

            assertEquals("none", server.encryption("alice"))
            // The read above said that nothing was reset, so the request no longer vouches for a weaker state (ADR-0015 §3.1): the user is asked.
            val seen = assertIs<E2eeState.DowngradeSuspected>(a.service.e2ee.refresh())
            assertEquals(E2eeState.Off, a.service.e2ee.confirmDowngrade(seen))
            assertTrue(a.sync())
        } finally {
            mayGoOn.complete(Unit)
            a.close()
        }
    }

    // ---- recovery wraps, passkey wraps, handoff ------------------------------------------------------------------

    @Test
    fun aSecondRecoveryWrapStillUnlocksWhenTheFirstDoesNotMatch() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = plainDevice(server)
        val b = TestDevice(server, "B")
        try {
            a.favorite(0)
            assertTrue(a.sync())
            val recovery = a.service.e2ee.enable(E2eeMode.Standard)
            val real = server.keyring("alice")!!
            val junk = real.wraps.first().copy(
                id = Base64Url.encode(SodiumPrimitives.randomBytes(8)),
                nonce = Base64Url.encode(SodiumPrimitives.randomBytes(24)),
                ct = Base64Url.encode(SodiumPrimitives.randomBytes(48)),
            )
            server.replaceKeyring("alice", real.copy(wraps = listOf(junk) + real.wraps))
            b.seedTitles()
            b.signIn()

            b.service.e2ee.unlockWithRecoveryKey(recovery)

            assertIs<E2eeState.Unlocked>(b.state(), "the shared key was not wiped after the first, wrong, wrap")
        } finally {
            a.close()
            b.close()
        }
    }

    @Test
    fun addingAnAlreadyWrappedPasskeyChangesNothingAndNeedsNoReauth() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = plainDevice(server)
        try {
            a.favorite(0)
            assertTrue(a.sync())
            a.service.e2ee.enable(E2eeMode.Standard)
            val credential = byteArrayOf(5, 5, 5, 5)
            server.registerPrfCredential("alice", credential)
            val kPrf = SodiumPrimitives.randomBytes(32)
            a.service.e2ee.addPrfWrap(credential, kPrf, "key")
            val version = server.keyringVersion("alice")

            server.requireReauth = true
            a.service.e2ee.addPrfWrap(credential, kPrf, "key") // already there: done, nothing asked of the server
            assertEquals(version, server.keyringVersion("alice"))

            server.requireReauth = false
            a.service.e2ee.addPrfWrap(credential, kPrf, "key", replace = true)
            assertEquals(version + 1, server.keyringVersion("alice"), "an explicit replace does change it")
        } finally {
            a.close()
        }
    }

    @Test
    fun closingAHandoffRequestWipesItsOneTimePrivateKey() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = plainDevice(server)
        val b = TestDevice(server, "B")
        try {
            a.favorite(0)
            assertTrue(a.sync())
            a.service.e2ee.enable(E2eeMode.Standard)
            b.seedTitles()
            b.signIn()
            val request = b.service.e2ee.requestHandoff()
            assertTrue(request.keys.privateKey.any { it != 0.toByte() })
            request.close()
            assertTrue(request.keys.privateKey.all { it == 0.toByte() })
            request.close() // twice is fine
        } finally {
            a.close()
            b.close()
        }
    }

    // ---- accepted shares ---------------------------------------------------------------------------------------------

    @Test
    fun anAcceptanceMadeWhileLockedStaysPendingAndNeverOverwritesAnExistingLibraryRecord() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = plainDevice(server)
        val b = TestDevice(server, "B")
        try {
            a.favorite(2) // Title 2 is in the account's library already
            assertTrue(a.sync())
            val recovery = a.service.e2ee.enable(E2eeMode.Standard)
            assertTrue(a.sync())
            val work = workOf("t2", "Title 2")
            val existing = server.accountRecords("alice").getValue(SyncKinds.LIBRARY to work.hash)
            b.seedTitles()
            b.signIn()
            server.addShare("alice", "share-1", work)

            b.service.acceptShare("share-1").getOrThrow()
            assertFalse(b.sync(), "locked: the cycle is paused")
            assertNotNull(b.store.meta("pending_accepts"), "the acceptance is remembered")
            assertNull(b.store.loadRecord(SyncKinds.LIBRARY, work.hash), "nothing was written from a local guess")

            b.service.e2ee.unlockWithRecoveryKey(recovery)
            assertTrue(b.sync())
            assertNull(b.store.meta("pending_accepts"), "completed after the pull")
            val after = server.accountRecords("alice").getValue(SyncKinds.LIBRARY to work.hash)
            assertEquals(existing.fields["addedAt"], after.fields["addedAt"], "the account's own record was not rewritten")
            assertEquals(existing.fields["categoryIds"], after.fields["categoryIds"])
            assertTrue(b.repository.currentSnapshot.mangas.first { it.title == "Title 2" }.favorite)
        } finally {
            a.close()
            b.close()
        }
    }

    @Test
    fun acceptingAgainAfterALostAnswerStillAddsTheTitle() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = plainDevice(server)
        try {
            a.favorite(0)
            assertTrue(a.sync())
            a.service.e2ee.enable(E2eeMode.Standard)
            val work = workOf("t3", "Title 3")
            server.addShare("alice", "share-9", work)
            server.acceptDirectly("alice", "share-9") // the server accepted; the answer never reached the app

            a.service.acceptShare("share-9").getOrThrow() // the retry the share list offers

            assertTrue(a.sync())
            assertTrue(a.repository.currentSnapshot.mangas.first { it.title == "Title 3" }.favorite)
            server.assertEncryptedAtRest("alice")
        } finally {
            a.close()
        }
    }
}
