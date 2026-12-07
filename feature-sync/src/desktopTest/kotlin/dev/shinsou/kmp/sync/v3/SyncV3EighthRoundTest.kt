package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.crypto.SodiumPrimitives
import dev.shinsou.kmp.sync.v3.e2ee.E2eeMode
import dev.shinsou.kmp.sync.v3.e2ee.E2eeState
import dev.shinsou.kmp.sync.v3.e2ee.E2eeTransitionPhase
import dev.shinsou.kmp.sync.v3.e2ee.TransitionJournal
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.system.measureTimeMillis
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The eighth review (ADR-0015 §11.14, "第八輪複審"): the secure slots, the stream's session, late answers, and the installation secret. */
class SyncV3EighthRoundTest {
    private class Unavailable : RuntimeException("the secure store is unavailable")

    // ---- the installation secret (server contract) ---------------------------------------------------------------------------------

    private suspend fun register(server: FakeSyncServer, user: String, device: WireDeviceInfo) =
        SyncApi(server.client()).register(server.baseUrl, WireRegisterRequest(user, "password-123", null, null, null, device))

    private suspend fun login(server: FakeSyncServer, user: String, device: WireDeviceInfo) =
        SyncApi(server.client()).login(server.baseUrl, WireLoginRequest(user, "password-123", device))

    @Test
    fun anInstallationIsClaimedOnlyWithItsSecretAndADeletedDeviceIsNeverRestored() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val id = SyncInstallationIds.generate()
        val secret = SyncInstallationIds.generateSecret()
        val device = WireDeviceInfo("A", "desktop", "t", id, secret)
        val first = register(server, "erin", device)

        val again = login(server, "erin", device)
        assertEquals(first.device.id, again.device.id, "the same user, id and secret: the same device row")
        assertEquals(first.device.syncDeviceId, again.device.syncDeviceId)

        val otherSecret = login(server, "erin", device.copy(installationSecret = SyncInstallationIds.generateSecret()))
        assertNotEquals(first.device.id, otherSecret.device.id, "a secret that does not match is a new device")
        val withoutSecret = login(server, "erin", device.copy(installationSecret = null))
        assertNotEquals(first.device.id, withoutSecret.device.id, "an id without a secret is a new installation, not an error")

        // The server's own name for a device row: `<platform>-<12 hex>`, nothing to derive from the installation.
        assertTrue(Regex("^desktop-[0-9a-f]{12}$").matches(first.device.syncDeviceId), first.device.syncDeviceId)
        assertFalse(first.device.syncDeviceId.contains(id))

        // Signed out (deleted): even with the right secret the row is replaced by a new one.
        SyncApi(server.client()).logout(server.baseUrl, again.accessToken)
        val after = login(server, "erin", device)
        assertNotEquals(first.device.id, after.device.id)
    }

    @Test
    fun aSecretThatIsGivenButMalformedIsRefusedWith422AndAnIdThatIsNotAUuidWith400() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val id = SyncInstallationIds.generate()
        val badSecret = runCatching { register(server, "fay", WireDeviceInfo("A", "desktop", "t", id, "short")) }.exceptionOrNull()
        assertEquals(422, (badSecret as SyncApiException).status)
        val badId = runCatching { register(server, "gus", WireDeviceInfo("A", "desktop", "t", "nope", SyncInstallationIds.generateSecret())) }.exceptionOrNull()
        assertEquals(400, (badId as SyncApiException).status)
    }

    // ---- 1. the token slots are secrets for every platform store --------------------------------------------------------------------

    @Test
    fun aPlainCopyOfASlotIsMovedToTheSecureKeyAndThenRemoved() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            val slot = checkNotNull(a.store.meta(SyncV3Service.META_SESSION_SLOT))
            val json = checkNotNull(a.keyValues.getString(SessionSlots.slotKey(slot)))
            // What an earlier build left: the same content under the plain key, nothing under the secure one.
            a.keyValues.putString("sync.v3.session.$slot", json)
            a.keyValues.remove(SessionSlots.slotKey(slot))

            a.restart().start()

            assertNull(a.keyValues.getString("sync.v3.session.$slot"), "the plain copy is gone")
            assertEquals(json, a.keyValues.getString(SessionSlots.slotKey(slot)))
            assertTrue(a.sync())
        } finally {
            a.close()
        }
    }

    @Test
    fun aSecureStoreThatCannotBeReadForAMomentDoesNotExpireTheSession() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            a.keyValues.beforeGet = { key -> if (key.startsWith("sync.v3.session.")) throw Unavailable() }

            a.restart().start()
            assertFalse(a.sync(), "the cycle fails (transient)")
            assertFalse(a.service.state.value.sessionExpired, "the session is not expired by a store that is unavailable")
            assertNotNull(a.store.meta(SyncV3Service.META_SESSION_SLOT))

            a.keyValues.beforeGet = null
            assertTrue(a.sync(), "read again once the store answers")
            assertEquals(2, a.favorites().size)
        } finally {
            a.close()
        }
    }

    // ---- 2. one view of the session for the stream ---------------------------------------------------------------------------------

    private fun routedClient(vararg servers: FakeSyncServer) = HttpClient(
        MockEngine { request ->
            servers.first { it.baseUrl.substringAfter("://").substringBefore(':') == request.url.host }.engine.execute(request)
        },
    )

    @Test
    fun theSessionViewIsOneSignInsUrlAndTokenAndARequestPreparedForAnEarlierOneIsNotSent() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val first = FakeSyncServer("http://127.0.0.1:8787")
        val second = FakeSyncServer("http://127.0.0.2:8787")
        val device = TestDevice(first.baseUrl, "A", routedClient(first, second))
        try {
            device.signIn(register = true)
            val tokens = device.service.sessionTokensForTest
            val before = tokens.currentGeneration
            val inside = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            device.keyValues.beforePut = { key -> if (key.startsWith("sync.v3.session.")) { inside.complete(Unit); release.await() } }
            val signingIn = launch(Dispatchers.Default) {
                device.service.register(SyncNetworkPolicy.parse(second.baseUrl), "bob", "password-123", null, null, null).getOrThrow()
            }
            withTimeout(10_000) { inside.await() }
            val view = async(Dispatchers.Default) { tokens.session() }
            delay(150)
            device.keyValues.beforePut = null
            release.complete(Unit)
            signingIn.join()

            val seen = view.await()
            assertEquals(second.baseUrl, seen.serverUrl, "the URL and the token are of the same sign-in")
            assertTrue(seen.accessToken in second.issuedAccessTokens)
            assertNotEquals(before, seen.generation)
            // What the stream of the earlier sign-in would still deliver, and a request prepared under it, are refused.
            val refused = runCatching { tokens.withGeneration(before) { _, _ -> error("not sent") } }.exceptionOrNull()
            assertEquals(401, (refused as SyncApiException).status)
        } finally {
            device.close()
        }
    }

    // ---- 3. a late answer of a sign-out does not clear the account that signed in meanwhile -------------------------------------------

    @Test
    fun aLateAnswerOfASignOutDoesNotClearTheNextAccountsState() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            val reached = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            server.onRequest = { label ->
                if (label == "POST /api/v1/auth/logout") {
                    server.onRequest = null
                    reached.complete(Unit)
                    runBlocking { release.await() }
                }
            }
            val loggingOut = launch(Dispatchers.Default) { a.service.logout() }
            withTimeout(10_000) { reached.await() }
            a.signIn(register = true, user = "bob") // another account signs in while the sign-out answer is on its way
            release.complete(Unit)
            loggingOut.join()

            assertEquals("account-bob", a.userId(), "bob is still signed in")
            assertTrue(a.service.state.value.signedIn)
            assertTrue(a.sync())
        } finally {
            a.close()
        }
    }

    // ---- 4. a migrated commit that the account moved past -------------------------------------------------------------------------

    @Test
    fun aCommitCoveredByAnObligationThatReachedAFurtherEpochIsStillFinishedWithIt() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            a.service.e2ee.enable(E2eeMode.Standard)
            // The row of epoch 1 waits in `rebasing` (what a migrated commit leaves) while the account is at epoch 2 now.
            val id = "t-migrated"
            a.store.journalQueries.putTransition(
                id, a.url(), a.userId(), a.store.meta(SyncV3Service.META_DEVICE_ID).orEmpty(), "none", "e2ee", 0, 1, null, 0,
                "rebasing", 0, 0, null, null, null, 1, 1, "missing", 0,
            )
            val journal = TransitionJournal(a.store, a.service.sessionTokensForTest) { 1L }
            val due = ReconcileDue(
                a.url(), a.userId(), 0, 2, ReconcileReason.CommitKeepUnseen, emptyList(), null,
                listOf(OwnCommit(id, 0, 1, "missing")), 0L,
            )

            journal.finishOwn(due)

            assertEquals("done", a.journalRows()[id], "released with the obligation, so it no longer blocks the next change")
        } finally {
            a.close()
        }
    }

    // ---- 5. a link added after the candidates were chosen ---------------------------------------------------------------------------

    @Test
    fun aTitleMovedIntoACategoryAfterThePruneChoseItsCandidatesKeepsTheCategory() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            val category = a.repository.createCategory("Late")
            val first = a.repository.currentSnapshot.mangas.first { it.favorite }.id
            val second = a.repository.currentSnapshot.mangas.last { it.favorite }.id
            a.repository.setMangaCategories(first, listOf(category.id))
            assertTrue(a.sync())
            server.purgeRecord("alice", SyncKinds.CATEGORY, checkNotNull(a.store.categoryUuid(category.id)))
            a.oweReconciliation(ReconcileReason.None)
            // The user moves another title into it between the choice of the candidates and the projection.
            a.service.pullerForTest.pruneFault = { point ->
                if (point == PrunePoint.AfterMark) {
                    a.service.pullerForTest.pruneFault = null
                    runBlocking { a.repository.setMangaCategories(second, listOf(category.id)) }
                }
            }

            a.sync()

            assertTrue(a.repository.currentSnapshot.categories.any { it.id == category.id }, "the category was not removed")
            assertTrue(a.repository.currentSnapshot.mangaCategories.any { it.mangaId == second && it.categoryId == category.id })
        } finally {
            a.close()
        }
    }

    // ---- G.3: signing in as another account while the commit's part A is slow ---------------------------------------------------------

    @Test
    fun anotherAccountSigningInDuringTheSlowPartWritesNothingForItAndTheOldWorkStops() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            val reached = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            server.onRequest = { label ->
                if (label.startsWith("GET") && "/transitions/" in label && !label.endsWith("/source") && !reached.isCompleted) {
                    reached.complete(Unit)
                    runBlocking { release.await() }
                }
            }
            val running = async(Dispatchers.Default) { a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Standard)) }
            withTimeout(15_000) { reached.await() }

            val elapsed = measureTimeMillis { a.signIn(register = true, user = "bob") }
            release.complete(Unit)
            server.onRequest = null
            running.await()

            assertTrue(elapsed < 1_500, "the sign-in did not wait ($elapsed ms)")
            assertEquals("account-bob", a.userId())
            assertTrue(a.journalRows().isEmpty(), "nothing of alice's change is in bob's tables")
            assertTrue(a.pendingKeys().isEmpty())
            assertEquals(E2eeState.Off, a.service.e2ee.refresh())
            assertEquals(0, server.transitions("alice").count { it.state == "committed" }, "alice's change was never committed")
        } finally {
            a.close()
        }
    }

    // ---- H.2: an abort and a sign-in of the same device ---------------------------------------------------------------------------------

    @Test
    fun anAbortThatWaitsForTheKeyRemovalAndASignInOfTheSameDeviceLeaveOneConsistentState() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server, InMemorySyncInstallationIdStore())
        try {
            server.failStageUploads = 1_000
            assertIs<E2eeTransitionPhase.Paused>(a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Standard)))
            server.failStageUploads = 0
            val id = checkNotNull(a.openTransitionId())
            val reached = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            a.keyValues.beforeRemove = { key ->
                if (key == "sync.v3.e2ee.credential.amk" && !reached.isCompleted) {
                    reached.complete(Unit)
                    release.await()
                }
            }
            val aborting = launch(Dispatchers.Default) { a.service.e2ee.abortTransition(id) }
            withTimeout(10_000) { reached.await() }
            val signingIn = launch(Dispatchers.Default) { a.signIn(register = false) } // the same device signs in again meanwhile
            delay(200)
            a.keyValues.beforeRemove = null
            release.complete(Unit)
            aborting.join()
            signingIn.join()

            assertTrue(a.journalRows().isEmpty(), "the row is gone once, by the work that held the lock")
            assertTrue(a.pendingKeys().isEmpty())
            assertEquals(0, server.transitions("alice").count { it.state == "staging" })
        } finally {
            a.keyValues.beforeRemove = null
            a.close()
        }
    }

    // ---- phase B: a commit that was not applied ------------------------------------------------------------------------------------------

    @Test
    fun aCommitThatTheServerRefusedBeforeApplyingIsSentAgainAfterThePartAAnswersStagingAndEndsCommittedOnce() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            server.failNextCommits = 1

            val phase = a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Standard))

            assertIs<E2eeTransitionPhase.Finalized>(phase)
            assertEquals(2, server.transitionCalls.count { it == "commit" }, "refused once, then applied")
            assertEquals(1, server.transitions("alice").count { it.state == "committed" })
            assertNull(a.openTransitionStage())
        } finally {
            a.close()
        }
    }
}
