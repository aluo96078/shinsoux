package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.crypto.SodiumPrimitives
import dev.shinsou.kmp.sync.v3.e2ee.E2eeAbortReason
import dev.shinsou.kmp.sync.v3.e2ee.E2eeKeyStore
import dev.shinsou.kmp.sync.v3.e2ee.E2eeLimits
import dev.shinsou.kmp.sync.v3.e2ee.E2eeMode
import dev.shinsou.kmp.sync.v3.e2ee.E2eePauseReason
import dev.shinsou.kmp.sync.v3.e2ee.E2eeRejectionReason
import dev.shinsou.kmp.sync.v3.e2ee.E2eeState
import dev.shinsou.kmp.sync.v3.e2ee.E2eeTransitionNeedsDecisionException
import dev.shinsou.kmp.sync.v3.e2ee.E2eeTransitionPhase
import dev.shinsou.kmp.sync.v3.e2ee.OmittedMismatchException
import dev.shinsou.kmp.sync.v3.e2ee.ReauthRequiredException
import dev.shinsou.kmp.sync.v3.e2ee.TransitionInProgressException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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

/**
 * The staged transition (ADR-0015 §11, e2ee.md §10.3) end to end against the in-process server: every direction, a lost answer and
 * a restart, other devices writing while it stages, what needs the user's decision, expiry and aborting, and the local writes that
 * must survive.
 */
class SyncV3E2eeTransitionTest {
    private val titles = 4
    private val clock = "1700000000100:0:devA"

    private fun TestDevice.state(): E2eeState = service.e2ee.state.value
    private fun TestDevice.phase(): E2eeTransitionPhase = service.e2ee.transitionPhase.value
    private fun TestDevice.url() = store.meta(SyncV3Service.META_SERVER_URL)!!
    private fun TestDevice.userId() = store.meta(SyncV3Service.META_USER_ID)!!
    private fun TestDevice.keyStore() = E2eeKeyStore(keyValues)
    private fun TestDevice.hasKeys(): Boolean = runBlocking { keyStore().hasAny(url(), userId()) }
    private fun TestDevice.pendingKey() = runBlocking {
        keyStore().pendingEpochs(url(), userId()).keys.firstOrNull()?.let { keyStore().loadPending(url(), userId(), it) }
    }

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

    private fun TestDevice.favorites(): List<String> = repository.currentSnapshot.mangas.filter { it.favorite }.map { it.title }.sorted()

    private fun libraryKeys(server: FakeSyncServer) = server.accountRecords("alice").keys.filter { it.first == SyncKinds.LIBRARY }.map { it.second }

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

    private suspend fun TestDevice.finalized(phase: E2eeTransitionPhase): E2eeTransitionPhase.Finalized = assertIs(phase)

    private fun TestDevice.commits(server: FakeSyncServer) = server.transitionCalls.count { it == "commit" }

    /** A with two favourites, synced. */
    private suspend fun syncedAccount(server: FakeSyncServer): TestDevice {
        val a = plainDevice(server)
        a.favorite(0)
        a.favorite(1)
        assertTrue(a.sync())
        return a
    }

    // ---- the four directions and a rotation ---------------------------------------------------------------------

    @Test
    fun noneToStandardToBlindedToStandardToNoneKeepsEveryRecordAndNothingIsEverWiped() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            val view = a.favorites()
            val count = server.accountRecords("alice").size
            assertTrue(count >= 2)

            a.service.e2ee.enable(E2eeMode.Standard)
            assertEquals(E2eeState.Unlocked(1, E2eeMode.Standard), a.state())
            assertEquals(count, server.accountRecords("alice").size, "a faithful copy: nothing added, nothing lost")
            server.assertEncryptedAtRest("alice")

            a.service.e2ee.switchMode(E2eeMode.Blinded)
            assertEquals(E2eeState.Unlocked(2, E2eeMode.Blinded), a.state())
            assertEquals(count, server.accountRecords("alice").size)
            server.assertEncryptedAtRest("alice")
            assertTrue(libraryKeys(server).all { it.startsWith("b") && it.length == 65 }, "the keys are blinded")

            a.service.e2ee.switchMode(E2eeMode.Standard)
            assertEquals(E2eeState.Unlocked(3, E2eeMode.Standard), a.state())
            assertEquals(count, server.accountRecords("alice").size)
            assertTrue(libraryKeys(server).none { it.startsWith("b") && it.length == 65 }, "standard keys again")

            a.service.e2ee.rotate()
            assertEquals(E2eeState.Unlocked(4, E2eeMode.Standard), a.state())
            server.assertEncryptedAtRest("alice")

            a.service.e2ee.disable()
            assertEquals(E2eeState.Off, a.state())
            assertEquals("none", server.encryption("alice"))
            assertEquals(5L, server.epoch("alice"))
            assertEquals(count, server.accountRecords("alice").size)

            assertTrue(a.sync())
            assertEquals(view, a.favorites(), "the library never changed")
            assertEquals(0, a.store.dirtyRecordCount(), "nothing was marked dirty to be sent again")
            assertFalse(a.hasKeys(), "turning encryption off forgets every key")
            assertNull(a.openTransitionStage())
            assertEquals(0, server.transitions("alice").count { it.state == "staging" })
        } finally {
            a.close()
        }
    }

    @Test
    fun blindedStagingNeverShowsTheServerATitleOrAStandardKey() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            val standardKeys = libraryKeys(server)
            a.service.e2ee.enable(E2eeMode.Blinded)

            assertTrue(server.stageBodies.isNotEmpty())
            for (body in server.stageBodies) {
                val request = SyncWireJson.decodeFromString(WireStageRequest.serializer(), body)
                assertTrue(request.works.isEmpty(), "no work descriptors")
                assertFalse("Title" in body, "no title in a blinded staging upload")
                for (record in request.records) {
                    // `source` names the old (standard) key, which the server already holds; everything new is blinded.
                    assertTrue(Regex("^b[0-9a-f]{64}$").matches(record.key.orEmpty()), "a blinded key")
                    assertTrue(record.key !in standardKeys)
                    assertNull(record.work)
                    assertNull(record.unitRemoteId)
                }
            }
            server.assertEncryptedAtRest("alice")
        } finally {
            a.close()
        }
    }

    // ---- recovery: the id and the key are written down first ---------------------------------------------------------

    @Test
    fun theIdAndTheNewKeyAreStoredBeforeTheServerIsCalled() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            var storedBeforeStart: String? = null
            server.beforeTransition = {
                if (storedBeforeStart == null) storedBeforeStart = a.pendingKey()?.id
            }
            val enrollment = a.service.e2ee.prepareTransition(E2eeMode.Standard)
            assertIs<E2eeTransitionPhase.Finalized>(a.service.e2ee.startTransition(enrollment))

            assertNotNull(storedBeforeStart, "the pending key was already in secure storage for the very first request")
            assertEquals(server.transitions("alice").single().id, storedBeforeStart)
        } finally {
            a.close()
        }
    }

    @Test
    fun aLostCommitAnswerIsRecoveredByTheIdAfterARestartAndTheKeyIsAdopted() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            server.loseNextCommitResponse = true
            server.afterCommit = { server.transitionDown = true } // the server applied it, and nothing answers from now on

            val phase = a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Standard))

            assertEquals(E2eeTransitionPhase.Paused(E2eePauseReason.Network, phase.let { (it as E2eeTransitionPhase.Paused).progress }), phase)
            assertEquals("e2ee", server.encryption("alice"), "the server committed")
            assertEquals(E2eeState.Off, a.state(), "this device does not know yet")
            assertNotNull(a.pendingKey(), "the new key waits in secure storage")
            assertTrue(a.service.e2ee.hasPendingTransition)

            server.transitionDown = false
            server.afterCommit = null
            a.restart().start() // the app is started again: the unfinished change goes on by itself

            withTimeout(10_000) { while (a.state() != E2eeState.Unlocked(1, E2eeMode.Standard) || a.openTransitionStage() != null) delay(20) }
            assertIs<E2eeTransitionPhase.Finalized>(a.phase())
            assertNull(a.openTransitionStage())
            assertNull(a.pendingKey(), "adopted as the active key")
            assertTrue(a.sync())
            server.assertEncryptedAtRest("alice")
        } finally {
            a.close()
        }
    }

    @Test
    fun aLostStartAnswerIsConfirmedWithTheSameIdAndAStartTheServerNeverSawIsSentAgain() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            server.loseNextStartResponse = true // created on the server, answer lost
            assertFailsWith<SyncApiException> { a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Standard)) }
            assertEquals(1, server.transitions("alice").size)
            assertTrue(a.service.e2ee.hasPendingTransition)
            assertIs<E2eeTransitionPhase.Finalized>(a.service.e2ee.resumeTransition())
            assertEquals(1, server.transitions("alice").size, "the same transition, not a second one")
            assertEquals("e2ee", server.encryption("alice"))
            a.service.e2ee.resetNow()

            server.dropNextStart = true // never reached the server
            assertFailsWith<SyncApiException> { a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Standard)) }
            assertTrue(server.transitions("alice").isEmpty())
            assertIs<E2eeTransitionPhase.Finalized>(a.service.e2ee.resumeTransition())
            assertEquals("e2ee", server.encryption("alice"))
        } finally {
            a.close()
        }
    }

    @Test
    fun aStagingThatStopsOnTheNetworkResumesAfterARestartFromTheServersStagingArea() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            server.failStageUploads = 1_000
            val phase = a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Standard))
            assertIs<E2eeTransitionPhase.Paused>(phase)
            assertEquals(5, server.transitionCalls.count { it == "stage" }, "tried, backed off, gave up")
            assertEquals("none", server.encryption("alice"), "the old data was never touched")
            assertTrue(a.sync(), "this device keeps syncing the old way meanwhile")

            server.failStageUploads = 0
            a.restart().start()
            withTimeout(10_000) { while (a.state() != E2eeState.Unlocked(1, E2eeMode.Standard)) delay(20) }
            server.assertEncryptedAtRest("alice")
        } finally {
            a.close()
        }
    }

    @Test
    fun anExpiredReauthenticationLeavesNothingBehindAndTheSameEnrollmentWorksAfterwards() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            val enrollment = a.service.e2ee.prepareTransition(E2eeMode.Standard)
            server.requireReauth = true
            assertFailsWith<ReauthRequiredException> { a.service.e2ee.startTransition(enrollment) }
            assertFalse(a.hasKeys(), "no key or id kept for a start that never happened")
            assertNull(a.openTransitionStage())
            assertEquals(E2eeState.Off, a.state())

            server.requireReauth = false
            assertIs<E2eeTransitionPhase.Finalized>(a.service.e2ee.startTransition(enrollment))
            assertEquals("e2ee", server.encryption("alice"))
        } finally {
            a.close()
        }
    }

    // ---- other devices write while it stages ---------------------------------------------------------------------

    @Test
    fun aPushByAnotherDeviceDuringStagingIsStagedAgainAndCommitSucceeds() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        val b = plainDevice(server, "B", register = false)
        try {
            assertTrue(b.sync())
            var pushed = false
            server.beforeCommit = {
                if (!pushed) {
                    pushed = true
                    runBlocking {
                        b.favorite(2)
                        assertTrue(b.sync())
                    }
                }
            }

            assertIs<E2eeTransitionPhase.Finalized>(a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Standard)))

            assertEquals(2, a.commits(server), "refused as incomplete once, then accepted")
            assertEquals(3, libraryKeys(server).size, "B's record made it too")
            server.assertEncryptedAtRest("alice")
            assertTrue(a.sync())
            assertEquals(3, a.favorites().size)
        } finally {
            a.close()
            b.close()
        }
    }

    @Test
    fun anotherDeviceThatKeepsWritingStopsTheCommitAfterFiveRetriesAndItResumesLater() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            val key = libraryKeys(server).first()
            server.beforeCommit = { server.bumpRecord("alice", SyncKinds.LIBRARY, key) }

            val phase = a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Standard))

            assertIs<E2eeTransitionPhase.Paused>(phase)
            assertEquals(E2eePauseReason.OtherDevicesBusy, phase.reason)
            assertEquals(6, a.commits(server), "the first try and five retries")
            assertEquals("none", server.encryption("alice"))
            assertTrue(a.service.e2ee.hasPendingTransition)

            server.beforeCommit = null
            assertIs<E2eeTransitionPhase.Finalized>(a.service.e2ee.resumeTransition())
            assertEquals("e2ee", server.encryption("alice"))
        } finally {
            a.close()
        }
    }

    @Test
    fun aStagedRecordThatBecameStaleBeforeItsUploadIsReadAgain() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            val key = libraryKeys(server).first()
            var first = true
            server.beforeStage = { if (first) { first = false; server.bumpRecord("alice", SyncKinds.LIBRARY, key) } }

            assertIs<E2eeTransitionPhase.Finalized>(a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Standard)))

            assertTrue(server.transitionCalls.count { it == "stage" } >= 2, "the stale one went up again")
            server.assertEncryptedAtRest("alice")
        } finally {
            a.close()
        }
    }

    // ---- what needs the user ------------------------------------------------------------------------------------------

    @Test
    fun anUndecryptableFieldIsReportedAndOnlyOmittedWithTheUsersConsent() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            a.service.e2ee.enable(E2eeMode.Standard)
            assertTrue(a.sync())
            val (kind, key) = server.accountRecords("alice").keys.first { it.first == SyncKinds.LIBRARY }
            val field = server.accountRecords("alice").getValue(kind to key).fields.keys.first()
            server.tamperField("alice", kind, key, field)

            val phase = a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Standard))

            assertIs<E2eeTransitionPhase.NeedsDecision>(phase)
            val item = phase.report.items.single()
            assertEquals(E2eeRejectionReason.Undecryptable, item.reason)
            assertEquals(listOf(field), item.fields)
            assertEquals(E2eeState.Unlocked(1, E2eeMode.Standard), a.state(), "nothing changed")
            assertEquals(1L, server.epoch("alice"))
            assertEquals(null, server.accountRecords("alice").getValue(kind to key).fields[field]?.let { null }, "still the corrupt value")

            val done = a.service.e2ee.resolveRejections(omit = true)

            val summary = assertIs<E2eeTransitionPhase.Finalized>(done).summary
            assertEquals(1, summary.omittedFields)
            assertEquals(0, summary.omittedRecords)
            assertEquals(E2eeState.Unlocked(2, E2eeMode.Standard), a.state())
            assertFalse(field in server.accountRecords("alice").getValue(kind to key).fields, "the unreadable field is not in the new epoch")
            assertTrue(a.sync())
            server.assertEncryptedAtRest("alice")
        } finally {
            a.close()
        }
    }

    @Test
    fun decliningTheOmissionAbortsAndLeavesTheOldDataAlone() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            a.service.e2ee.enable(E2eeMode.Standard)
            assertTrue(a.sync())
            val (kind, key) = server.accountRecords("alice").keys.first { it.first == SyncKinds.LIBRARY }
            server.tamperField("alice", kind, key, server.accountRecords("alice").getValue(kind to key).fields.keys.first())
            val before = server.accountRecords("alice").size

            assertIs<E2eeTransitionPhase.NeedsDecision>(a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Blinded)))
            val after = a.service.e2ee.resolveRejections(omit = false)

            assertEquals(E2eeTransitionPhase.Aborted(E2eeAbortReason.UserAborted), after)
            assertEquals(E2eeState.Unlocked(1, E2eeMode.Standard), a.state())
            assertEquals("aborted", server.transitions("alice").single { it.to == "e2ee_blinded" }.state)
            assertEquals(before, server.accountRecords("alice").size)
            assertNull(a.pendingKey(), "the discarded transition's key is gone")
            assertTrue(a.sync())
            server.assertEncryptedAtRest("alice")
        } finally {
            a.close()
        }
    }

    @Test
    fun aWholeRecordThatCannotBeIdentifiedNeedsConsentAndOneThisDeviceHoldsIsFoundAnyway() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            a.service.e2ee.enable(E2eeMode.Blinded)
            assertTrue(a.sync())
            // A record this device holds, corrupted on the server, and whose remembered remote key is gone: still found by its blinded key.
            val (kind, wireKey) = server.accountRecords("alice").keys.first { it.first == SyncKinds.LIBRARY }
            server.tamperField("alice", kind, wireKey, "ident")
            a.store.clearRemoteKeys()
            // A record nobody here knows (another device's) whose ident is garbage: needs the user.
            server.injectBlindedRecord("alice", SyncKinds.LIBRARY, "b" + "1".repeat(64), "1700000000999:0:other")
            val count = server.accountRecords("alice").size

            val phase = a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Standard))

            assertIs<E2eeTransitionPhase.NeedsDecision>(phase)
            assertEquals(1, phase.report.records, "only the one nobody can identify")
            assertEquals(E2eeRejectionReason.Undecryptable, phase.report.items.single().reason)
            val summary = assertIs<E2eeTransitionPhase.Finalized>(a.service.e2ee.resolveRejections(true)).summary
            assertEquals(1, summary.omittedRecords)
            assertEquals(0, summary.autoOmittedTombstones, "this one needed the user")
            assertEquals(count - 1, server.accountRecords("alice").size)
            assertEquals(2, a.favorites().size, "the library of this device is untouched")
        } finally {
            a.close()
        }
    }

    @Test
    fun aRecordOverTheTargetsLimitIsReportedAndKeptLocallyWhenOmitted() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            a.service.e2ee.enable(E2eeMode.Standard)
            val work = workOf("mid", "Mid")
            // Fits once encrypted (< 131072) but not as plaintext (> 16384).
            a.seedRecord(
                SyncKinds.LIBRARY, work.hash,
                mapOf("categoryIds" to JsonArray(List(600) { JsonPrimitive("00000000-0000-4000-8000-%012d".format(it)) })), work, dirty = true,
            )
            assertTrue(a.sync())
            assertTrue(work.hash in libraryKeys(server))

            val phase = a.service.e2ee.startDisable()

            assertIs<E2eeTransitionPhase.NeedsDecision>(phase)
            assertEquals(E2eeRejectionReason.TooLarge, phase.report.items.single().reason)
            assertEquals("e2ee", server.encryption("alice"), "nothing was changed")

            val summary = assertIs<E2eeTransitionPhase.Finalized>(a.service.e2ee.resolveRejections(true)).summary
            assertEquals(1, summary.omittedRecords)
            assertEquals(E2eeState.Off, a.state())
            assertFalse(work.hash in libraryKeys(server), "left out of the plaintext account")
            assertNotNull(a.store.loadRecord(SyncKinds.LIBRARY, work.hash), "still on this device: omitting never deletes the local copy")
        } finally {
            a.close()
        }
    }

    @Test
    fun aBlindedTombstoneWithoutIdentIsOmittedWithoutAskingAndTheCompletionSaysSo() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            a.service.e2ee.enable(E2eeMode.Blinded)
            server.injectBlindedTombstone("alice", SyncKinds.LIBRARY, "b" + "0".repeat(64), "1700000000999:0:other")
            val count = server.accountRecords("alice").size

            val phase = a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Standard))

            val summary = assertIs<E2eeTransitionPhase.Finalized>(phase).summary
            assertEquals(1, summary.omittedRecords)
            assertEquals(1, summary.autoOmittedTombstones)
            assertEquals(count - 1, server.accountRecords("alice").size)
        } finally {
            a.close()
        }
    }

    @Test
    fun confirmingOtherOmissionCountsThanTheStagingAreaHoldsIsRefusedWithTheRealOnes() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            a.service.e2ee.enable(E2eeMode.Standard)
            assertTrue(a.sync())
            val (kind, key) = server.accountRecords("alice").keys.first { it.first == SyncKinds.LIBRARY }
            server.tamperField("alice", kind, key, server.accountRecords("alice").getValue(kind to key).fields.keys.first())
            assertIs<E2eeTransitionPhase.NeedsDecision>(a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Standard)))
            val api = SyncApi(server.client())
            val token = a.storedAccessToken()!!
            val id = server.stagingTransition("alice")!!.id
            var refused: OmittedMismatchException? = null
            // The moment the commit comes (everything staged), another confirmation with wrong numbers arrives first.
            server.beforeCommit = {
                server.beforeCommit = null
                refused = runCatching { runBlocking { api.commitTransition(a.url(), token, id, 7, 7) } }.exceptionOrNull() as? OmittedMismatchException
            }

            assertIs<E2eeTransitionPhase.Finalized>(a.service.e2ee.resolveRejections(omit = true))

            val seen = assertNotNull(refused)
            assertEquals(0, seen.omitted)
            assertEquals(1, seen.omittedFields, "the one field the user agreed to leave out")
        } finally {
            a.close()
        }
    }

    // ---- quota, expiry and aborting --------------------------------------------------------------------------------------

    @Test
    fun aFullStagingAreaAbortsTheTransitionAndTheAccountStaysAsItWas() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            server.stagingMaxBytes = 10

            val phase = a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Standard))

            assertEquals(E2eeTransitionPhase.Aborted(E2eeAbortReason.StagingFull), phase)
            assertEquals("aborted", server.transitions("alice").single().state)
            assertEquals("none", server.encryption("alice"))
            assertFalse(a.hasKeys())
            assertEquals(E2eeState.Off, a.state())

            server.stagingMaxBytes = 1L shl 30
            a.service.e2ee.enable(E2eeMode.Standard)
            assertEquals("e2ee", server.encryption("alice"))
        } finally {
            a.close()
        }
    }

    @Test
    fun aTransitionAbortedOrExpiredElsewhereDiscardsThePendingKeyAndTheOldDataIsUntouched() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        for (expire in listOf(false, true)) {
            val server = FakeSyncServer()
            val a = syncedAccount(server)
            try {
                val before = server.accountRecords("alice").size
                server.beforeCommit = {
                    server.beforeCommit = null
                    if (expire) server.expireTransition("alice") else server.abortStagingTransition("alice")
                }

                val phase = a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Standard))

                assertEquals(
                    E2eeTransitionPhase.Aborted(if (expire) E2eeAbortReason.Expired else E2eeAbortReason.ClosedElsewhere), phase,
                )
                assertNull(a.pendingKey(), "the new key is discarded")
                assertNull(a.openTransitionStage())
                assertEquals(E2eeState.Off, a.state())
                assertEquals(before, server.accountRecords("alice").size)
                assertTrue(a.sync(), "plain sync goes on")
            } finally {
                a.close()
            }
        }
    }

    @Test
    fun aTransitionThatIsGoneAfterARestartIsDiscardedWithoutTouchingTheOldData() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            server.failStageUploads = 1_000
            assertIs<E2eeTransitionPhase.Paused>(a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Standard)))
            server.failStageUploads = 0
            server.abortStagingTransition("alice") // another device aborted it while this one was away

            assertEquals(E2eeTransitionPhase.Aborted(E2eeAbortReason.ClosedElsewhere), a.service.e2ee.resumeTransition())
            assertNull(a.pendingKey())
            assertFalse(a.service.e2ee.hasPendingTransition)
        } finally {
            a.close()
        }
    }

    @Test
    fun aTransitionAnotherDeviceStartedIsShownAndAnyDeviceCanAbortIt() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            val id = server.startForeignTransition("alice")
            a.service.e2ee.refresh()

            val shown = assertNotNull(a.service.e2ee.activeTransition.value)
            assertEquals(id, shown.id)
            assertFalse(shown.own)
            assertEquals("Other phone", shown.deviceName)
            assertTrue(a.sync(), "this device keeps syncing while the other one stages")
            val refused = assertFailsWith<TransitionInProgressException> {
                a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Standard))
            }
            assertEquals(id, refused.transition?.id)
            assertFalse(a.hasKeys(), "a refused start leaves nothing behind")

            a.service.e2ee.abortTransition(id)

            assertNull(a.service.e2ee.activeTransition.value)
            assertEquals("aborted", server.transitions("alice").single { it.id == id }.state)
            a.service.e2ee.enable(E2eeMode.Standard)
            assertEquals("e2ee", server.encryption("alice"))
        } finally {
            a.close()
        }
    }

    // ---- what a local write and another device's offline write do ----------------------------------------------------------

    @Test
    fun aLocalEditMadeWhileStagingIsSentUnderTheNewEpochAndAnOfflineEditOfAnotherDeviceToo() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        val b = plainDevice(server, "B", register = false)
        try {
            assertTrue(b.sync())
            b.favorite(3) // B's edit stays local (not synced) while A changes the encryption
            server.beforeCommit = {
                server.beforeCommit = null
                runBlocking { a.favorite(2) } // and so does A's, right before the commit
            }
            var recovery = ""

            val enrollment = a.service.e2ee.prepareTransition(E2eeMode.Standard)
            recovery = enrollment.recoveryKey
            assertIs<E2eeTransitionPhase.Finalized>(a.service.e2ee.startTransition(enrollment))
            assertTrue(a.sync())
            assertEquals(listOf("Title 0", "Title 1", "Title 2"), a.favorites())
            assertEquals(3, libraryKeys(server).size, "A's edit went up under the new epoch")

            // B hits the new epoch, unlocks, and its offline edit is sent too.
            b.service.e2ee.refresh()
            b.service.e2ee.unlockWithRecoveryKey(recovery)
            assertTrue(b.sync())
            assertTrue(a.sync())
            assertEquals(4, libraryKeys(server).size)
            assertEquals(a.favorites(), b.favorites())
            assertEquals(4, a.favorites().size)
            server.assertEncryptedAtRest("alice")
        } finally {
            a.close()
            b.close()
        }
    }

    @Test
    fun aTombstoneTheServerPurgedDoesNotComeBackAndIsDroppedOnEveryDevice() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        val b = plainDevice(server, "B", register = false)
        try {
            assertTrue(b.sync())
            assertEquals(listOf("Title 0", "Title 1"), b.favorites())
            // Title 0's record is gone from the server (purged); both devices still hold it, unedited.
            val purged = libraryKeys(server).first { key -> server.accountRecords("alice").getValue(SyncKinds.LIBRARY to key).fields.isNotEmpty() }
            server.purgeRecord("alice", SyncKinds.LIBRARY, purged)
            val recovery = a.service.e2ee.prepareTransition(E2eeMode.Standard).also { assertIs<E2eeTransitionPhase.Finalized>(a.service.e2ee.startTransition(it)) }.recoveryKey

            assertFalse(purged in libraryKeys(server), "not written back from the staged copy")
            assertTrue(a.sync())
            assertFalse(purged in libraryKeys(server), "and not by the initiator's reconciliation either")
            assertEquals(1, a.favorites().size, "the initiator dropped what the server no longer has")

            b.service.e2ee.refresh()
            b.service.e2ee.unlockWithRecoveryKey(recovery)
            assertTrue(b.sync())
            assertEquals(1, b.favorites().size, "and so did the other device")
            assertFalse(purged in libraryKeys(server))
        } finally {
            a.close()
            b.close()
        }
    }

    // ---- identity ------------------------------------------------------------------------------------------------------

    @Test
    fun signingOutWhileStagingStopsTheRunnerAndLeavesNoKeyBehind() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            var first = true
            server.beforeStage = {
                if (first) {
                    first = false
                    runBlocking { a.service.logout() }
                }
            }

            val phase = a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Standard))

            assertEquals(E2eeTransitionPhase.Aborted(E2eeAbortReason.SignedOut), phase)
            val calls = server.transitionCalls.size
            delay(100)
            assertEquals(calls, server.transitionCalls.size, "no request after the sign-out")
            assertFalse(a.service.e2ee.hasPendingTransition)
            assertEquals("none", server.encryption("alice"))
        } finally {
            a.close()
        }
    }

    // ---- a required instance --------------------------------------------------------------------------------------------

    @Test
    fun anAccountWaitingForSetupMovesItsDataThroughTheSourceEndpointAndSyncIsRefusedMeanwhile() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        val b = plainDevice(server, "B", register = false)
        try {
            assertTrue(b.sync())
            b.favorite(2)
            assertTrue(b.sync()) // data this device never pulled
            server.e2eePolicy = WireE2eePolicy(mode = "required")

            assertEquals(E2eeState.SetupRequired, a.service.e2ee.refresh())
            assertFalse(a.sync(), "the account has to set encryption up first: the pull is refused too (409 e2ee_setup_required)")

            a.service.e2ee.enable(E2eeMode.Standard)

            assertTrue(server.transitionCalls.contains("source"))
            assertEquals(3, libraryKeys(server).size, "B's record, which A never had, came along")
            server.assertEncryptedAtRest("alice")
            assertTrue(a.sync())
            assertEquals(3, a.favorites().size)
        } finally {
            a.close()
            b.close()
        }
    }

    // ---- limits ---------------------------------------------------------------------------------------------------------

    @Test
    fun theClientSideSizeEstimateCountsTheCharactersGoEscapes() {
        val plain = mapOf("a" to JsonPrimitive("x".repeat(100)))
        val escaped = mapOf("a" to JsonPrimitive("<".repeat(100)))
        assertEquals(E2eeLimits.jsonBytes(plain) + 500, E2eeLimits.jsonBytes(escaped), "each of < > & is six bytes in the server's JSON")
        assertTrue(E2eeLimits.exceeds(mapOf("a" to JsonPrimitive("&".repeat(3_000))), encrypted = false), "3000 ampersands are 18000 bytes there")
        assertFalse(E2eeLimits.exceeds(mapOf("a" to JsonPrimitive("x".repeat(3_000))), encrypted = false))
    }
}
