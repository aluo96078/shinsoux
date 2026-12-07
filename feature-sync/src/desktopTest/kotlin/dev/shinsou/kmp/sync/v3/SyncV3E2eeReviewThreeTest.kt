package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.crypto.SodiumPrimitives
import dev.shinsou.kmp.domain.model.SyncKindSettings
import dev.shinsou.kmp.sync.v3.e2ee.E2eeKeyStore
import dev.shinsou.kmp.sync.v3.e2ee.E2eeLimits
import dev.shinsou.kmp.sync.v3.e2ee.E2eeMode
import dev.shinsou.kmp.sync.v3.e2ee.E2eeState
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Review round 3 (docs/architecture/0015): limits, the staged copy of every kind, sessions and accepts. */
class SyncV3E2eeReviewThreeTest {
    private val titles = 4
    private val clock = "1700000000100:0:devA"

    private fun TestDevice.state(): E2eeState = service.e2ee.state.value
    private fun TestDevice.url() = store.meta(SyncV3Service.META_SERVER_URL)!!
    private fun TestDevice.userId() = store.meta(SyncV3Service.META_USER_ID)!!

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

    private fun workOf(remoteId: String, title: String): WireWork {
        val key = WorkKey(1, TestSourceKey.packageId, TestSourceKey.sourceId, remoteId)
        return WireWork(packageId = key.packageId, sourceId = key.sourceId, remoteId = remoteId, hash = key.hash, title = title)
    }

    private fun TestDevice.seedRecord(kind: String, key: String, fields: Map<String, JsonElement>, work: WireWork? = null, dirty: Boolean = false) {
        store.saveRecord(
            StoredRecord(
                kind = kind, key = key, workHash = work?.hash,
                workJson = work?.let { SyncWireJson.encodeToString(WireWork.serializer(), it) },
                state = LwwMerge.LocalState(
                    fields.mapValues { LwwMerge.LocalField(it.value, clock, dirty = dirty) },
                    LwwMerge.LocalDeleted(false, clock, dirty = dirty),
                ),
            ),
        )
    }

    // ---- K1: limits -----------------------------------------------------------------------------------

    @Test
    fun theLimitsFollowTheServerSpec() {
        val names = (1..65).associate { "f$it" to JsonPrimitive(1) }
        assertFalse(E2eeLimits.exceeds(names.entries.take(64).associate { it.key to it.value }, encrypted = true))
        assertTrue(E2eeLimits.exceeds(names, encrypted = true), "65 fields")
        assertFalse(
            E2eeLimits.exceeds(names.entries.take(64).associate { it.key to it.value } + ("ident" to JsonPrimitive("x")), encrypted = true),
            "ident does not count as a field",
        )
        assertTrue(E2eeLimits.exceeds(mapOf("a" to JsonPrimitive("x")), encrypted = true, identPlainBytes = 49_153))
        assertFalse(E2eeLimits.exceeds(mapOf("a" to JsonPrimitive("x")), encrypted = true, identPlainBytes = 49_152))
        assertTrue(E2eeLimits.exceeds(mapOf("a" to JsonPrimitive("x".repeat(131_100))), encrypted = true))
        assertTrue(E2eeLimits.exceeds(mapOf("a" to JsonPrimitive("x".repeat(16_400))), encrypted = false))
        assertFalse(E2eeLimits.exceeds(mapOf("a" to JsonPrimitive("x".repeat(16_000))), encrypted = false))
    }

    @Test
    fun aRecordTooLargeForTheServerIsParkedAtPushAndTheOthersStillGoOut() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = plainDevice(server)
        try {
            assertTrue(a.sync())
            a.service.e2ee.enable(E2eeMode.Standard)
            val big = workOf("big", "Big")
            a.seedRecord(SyncKinds.LIBRARY, big.hash, mapOf("categoryIds" to JsonArray(List(5_000) { JsonPrimitive("00000000-0000-4000-8000-%012d".format(it)) })), big, dirty = true)
            a.repository.toggleMangaFavorite(a.repository.currentSnapshot.mangas.first().id)
            val pushes = server.pushBodies.size

            assertTrue(a.sync())

            assertTrue(server.pushBodies.size > pushes, "the other records went out")
            assertEquals("too_large", a.store.loadRecord(SyncKinds.LIBRARY, big.hash)?.rejectReason)
            assertTrue(server.pushBodies.none { big.hash in it }, "the oversized record never reached the server")
        } finally {
            a.close()
        }
    }

    // ---- the staged copy covers every kind ------------------------------------------------------------------

    @Test
    fun aKindThatIsSwitchedOffIsMovedToo() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = plainDevice(server)
        try {
            assertTrue(a.sync())
            a.seedRecord(SyncKinds.CATEGORY, "00000000-0000-4000-8000-000000000001", mapOf("name" to JsonPrimitive("Reading"), "order" to JsonPrimitive(1)), dirty = true)
            assertTrue(a.sync())
            a.repository.updateSettings { it.copy(sync = it.sync.copy(kinds = SyncKindSettings(categories = false))) }
            a.service.kindsChanged()
            assertTrue(server.accountRecords("alice").keys.any { it.first == SyncKinds.CATEGORY })

            a.service.e2ee.enable(E2eeMode.Standard)

            assertTrue(server.accountRecords("alice").keys.any { it.first == SyncKinds.CATEGORY }, "the switch only says what is shown here")
            server.assertEncryptedAtRest("alice")
            assertNull(a.openTransitionStage(), "the transition is over")
        } finally {
            a.close()
        }
    }

    @Test
    fun resyncPrunesRecordsOfEveryKindEvenWhenTheKindIsOff() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = plainDevice(server)
        try {
            assertTrue(a.sync())
            a.seedRecord(SyncKinds.CATEGORY, "00000000-0000-4000-8000-000000000002", mapOf("name" to JsonPrimitive("Old"), "order" to JsonPrimitive(1)))
            a.repository.updateSettings { it.copy(sync = it.sync.copy(kinds = SyncKindSettings(categories = false))) }
            a.service.kindsChanged()
            // The server forgot it (a purged tombstone): a resync must not keep it around to be sent back later.
            a.oweReconciliation(ReconcileReason.None)
            assertTrue(a.sync())
            assertNull(a.store.loadRecord(SyncKinds.CATEGORY, "00000000-0000-4000-8000-000000000002"))
            assertNull(a.reconciliationDue(), "the obligation is done")
        } finally {
            a.close()
        }
    }

    // ---- H3 gap -----------------------------------------------------------------------------------------------

    @Test
    fun aNegativeOrRegressedEpochPausesSyncAndKeepsTheKey() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = plainDevice(server)
        try {
            assertTrue(a.sync())
            a.service.e2ee.enable(E2eeMode.Standard)
            assertTrue(a.sync())
            for (body in listOf("""{"encryption":"none","epoch":-1}""", """{"encryption":"none","epoch":0}""")) {
                server.rawE2eeStatusBody = body
                assertFailsWith<SyncApiException>(body) { a.service.e2ee.refresh() }
                assertEquals(E2eeState.Unknown, a.state(), body)
                assertTrue(E2eeKeyStore(a.keyValues).hasAny(a.url(), a.userId()), "the key is not deleted: $body")
            }
            server.rawE2eeStatusBody = null
            assertEquals(E2eeState.Unlocked(1, E2eeMode.Standard), a.service.e2ee.refresh())
        } finally {
            a.close()
        }
    }

    // ---- reset ------------------------------------------------------------------------------------------------

    @Test
    fun aFailureAfterTheResetAnswerLeavesTheStateUnknownNotStuck() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = plainDevice(server)
        try {
            assertTrue(a.sync())
            a.service.e2ee.enable(E2eeMode.Standard)
            val confirmation = a.service.e2ee.prepareReset()
            // The read that follows the reset answer fails (set when the answer goes out: no other read can take it).
            server.onResponse = { if (it.endsWith("/reset")) server.failE2eeStatusReads = 1 }
            assertFailsWith<SyncApiException> { a.service.e2ee.reset(confirmation) }
            server.onResponse = null
            assertEquals(E2eeState.Unknown, a.state())
            assertEquals(E2eeState.Off, a.service.e2ee.refresh())
        } finally {
            a.close()
        }
    }

    // ---- sessions ---------------------------------------------------------------------------------------------

    @Test
    fun aRequestRejectedUnderAnEarlierSignInNeverBorrowsTheNewSessionsToken() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = plainDevice(server)
        try {
            val tokens = a.service.sessionTokensForTest
            val (token, generation) = tokens.tokenWithGeneration()
            a.service.logout()
            a.signIn(register = false)
            val failure = assertFailsWith<SyncApiException> { tokens.forceRefresh(token, generation) }
            assertEquals(401, failure.status)
            val (fresh, newGeneration) = tokens.tokenWithGeneration()
            assertTrue(newGeneration != generation)
            assertEquals(fresh, tokens.tokenWithGeneration().first, "the new session's token is still its own")
        } finally {
            a.close()
        }
    }

    @Test
    fun aRefusedWebSocketHandshakeKeepsItsStatus() = runBlocking<Unit> {
        // A real handshake refusal through Ktor's WebSockets plugin (a mock engine answering the upgrade with 401 / 503).
        for (status in listOf(HttpStatusCode.Unauthorized, HttpStatusCode.ServiceUnavailable)) {
            val http = HttpClient(MockEngine { respond("", status) })
            val failure = assertFailsWith<SyncApiException> { SyncApi(http).stream("http://127.0.0.1:8787", "token") { } }
            assertEquals(status.value, failure.status, "the handshake status survives: ${failure.cause}")
            assertEquals(status == HttpStatusCode.Unauthorized, failure.isUnauthorized)
        }
        assertEquals(401, SyncApi.handshakeStatus(IllegalStateException("expected status code 101 but was 401")))
        assertNull(SyncApi.handshakeStatus(RuntimeException("connection reset")))
    }

    // ---- accepted shares --------------------------------------------------------------------------------------

    @Test
    fun anAcceptWhoseRequestWasLostIsWrittenDownFirstAndRetriedByTheNextCycle() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = plainDevice(server)
        try {
            a.repository.toggleMangaFavorite(a.repository.currentSnapshot.mangas.first().id)
            assertTrue(a.sync())
            a.service.e2ee.enable(E2eeMode.Standard)
            val work = workOf("t3", "Title 3")
            server.addShare("alice", "share-7", work)
            server.failNextAccept = true

            assertTrue(a.service.acceptShare("share-7").isFailure)
            assertNotNull(a.store.meta("pending_accepts"), "written down before it was sent")

            assertTrue(a.sync())
            assertNull(a.store.meta("pending_accepts"))
            assertTrue(a.repository.currentSnapshot.mangas.first { it.title == "Title 3" }.favorite)
            server.assertEncryptedAtRest("alice")
        } finally {
            a.close()
        }
    }

    @Test
    fun anAcceptAnsweredAfterAnotherAccountSignedInIsNotWrittenIntoItsTables() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = plainDevice(server)
        try {
            a.repository.toggleMangaFavorite(a.repository.currentSnapshot.mangas.first().id)
            assertTrue(a.sync())
            a.service.e2ee.enable(E2eeMode.Standard)
            val work = workOf("t3", "Title 3")
            server.addShare("alice", "share-8", work)
            val reached = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            server.onAccept = {
                server.onAccept = null
                reached.complete(Unit)
                runBlocking { release.await() }
            }
            val accept = launch(Dispatchers.Default) { a.service.acceptShare("share-8") }
            reached.await()
            // While the answer is on its way, another account takes over this device.
            a.service.logout()
            a.signIn(register = true, user = "bob")
            release.complete(Unit)
            accept.join()

            assertEquals("bob", a.service.state.value.username)
            assertNull(a.store.loadRecord(SyncKinds.LIBRARY, work.hash), "nothing of alice's accept in bob's tables")
            assertNull(a.store.meta("pending_accepts"), "and nothing pending for it either")
        } finally {
            a.close()
        }
    }
}
