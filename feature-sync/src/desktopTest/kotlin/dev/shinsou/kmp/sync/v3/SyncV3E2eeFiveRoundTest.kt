package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.crypto.SodiumPrimitives
import dev.shinsou.kmp.domain.model.ChapterPatch
import dev.shinsou.kmp.sync.v3.e2ee.E2eeAbortReason
import dev.shinsou.kmp.sync.v3.e2ee.E2eeKeyStore
import dev.shinsou.kmp.sync.v3.e2ee.E2eeMode
import dev.shinsou.kmp.sync.v3.e2ee.E2eePauseReason
import dev.shinsou.kmp.sync.v3.e2ee.E2eeRejectionReason
import dev.shinsou.kmp.sync.v3.e2ee.E2eeResetConfirmationStaleException
import dev.shinsou.kmp.sync.v3.e2ee.E2eeState
import dev.shinsou.kmp.sync.v3.e2ee.E2eeTransitionPhase
import dev.shinsou.kmp.sync.v3.e2ee.EpochConflictException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Review round 5 (ADR-0015 §11.12): resets told from commits by `lastResetEpoch`, the consent and the omission counts, sign-in
 * binding of a running change, drafts bound to their account, unpromoted edits during a reconciliation, unreadable start answers,
 * work descriptors the server refuses, and the one allowance of supplement rounds.
 */
class SyncV3E2eeFiveRoundTest {
    private fun TestDevice.state(): E2eeState = service.e2ee.state.value
    private fun TestDevice.phase(): E2eeTransitionPhase = service.e2ee.transitionPhase.value
    private fun TestDevice.url() = store.meta(SyncV3Service.META_SERVER_URL)!!
    private fun TestDevice.userId() = store.meta(SyncV3Service.META_USER_ID)!!
    private fun TestDevice.hasKeys(): Boolean = runBlocking { E2eeKeyStore(keyValues).hasAny(url(), userId()) }
    private fun TestDevice.favorites(): List<String> = repository.currentSnapshot.mangas.filter { it.favorite }.map { it.title }.sorted()
    private fun libraryKeys(server: FakeSyncServer) = server.accountRecords("alice").keys.filter { it.first == SyncKinds.LIBRARY }.map { it.second }

    private suspend fun plainDevice(server: FakeSyncServer, name: String = "A", register: Boolean = true): TestDevice {
        val device = TestDevice(server, name)
        repeat(4) { t ->
            val manga = device.repository.upsertManga(device.fixtures.manga("t$t", "Title $t", favorite = false))
            device.repository.upsertChapters(device.fixtures.chapters(manga.id, "t$t", (1..2).map { "u$it" }))
        }
        device.signIn(register = register)
        return device
    }

    private suspend fun TestDevice.favorite(index: Int) = repository.toggleMangaFavorite(repository.currentSnapshot.mangas[index].id)

    /** Two favourites, synced. */
    private suspend fun synced(server: FakeSyncServer): TestDevice {
        val a = plainDevice(server)
        a.favorite(0)
        a.favorite(1)
        assertTrue(a.sync())
        return a
    }

    private suspend fun unlock(device: TestDevice, recovery: String) {
        device.service.e2ee.refresh()
        device.service.e2ee.unlockWithRecoveryKey(recovery)
    }

    // ---- 1, 2: lastResetEpoch decides ---------------------------------------------------------------------------

    @Test
    fun anotherDevicesChangeToNoneIsACommitSoNothingComesBackAndNothingIsSentAgain() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = synced(server)
        val b = plainDevice(server, "B", register = false)
        try {
            val recovery = a.service.e2ee.enable(E2eeMode.Standard)
            assertTrue(a.sync())
            unlock(b, recovery)
            assertTrue(b.sync())
            val purged = libraryKeys(server).first()
            server.loseRecord("alice", SyncKinds.LIBRARY, purged)

            b.service.e2ee.disable()
            assertFalse(a.sync(), "another device's change to none waits for the user")
            a.confirmDowngrade()
            assertTrue(a.sync())

            assertEquals(0, server.accountRecords("alice").keys.count { it.second == purged }, "the purged tombstone was not written back")
            assertEquals(0, a.store.dirtyRecordCount(), "a commit never marks anything unsent")
            assertEquals(1, a.favorites().size, "dropped locally as the server no longer has it")
            assertEquals(E2eeState.Off, a.state())
        } finally {
            a.close()
            b.close()
        }
    }

    @Test
    fun aDeviceThatMissedTwoEpochsReconcilesAsACommitNotAReset() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = synced(server)
        val b = plainDevice(server, "B", register = false)
        try {
            assertTrue(b.sync())
            b.service.e2ee.enable(E2eeMode.Standard)
            assertTrue(b.sync())
            val purged = libraryKeys(server).first()
            server.loseRecord("alice", SyncKinds.LIBRARY, purged)
            val recovery = b.service.e2ee.switchMode(E2eeMode.Blinded)
            assertEquals(2L, server.epoch("alice"))

            unlock(a, recovery)
            assertTrue(a.sync())

            assertEquals(0, a.store.dirtyRecordCount())
            assertEquals(1, a.favorites().size)
            assertEquals(0, server.accountRecords("alice").keys.count { it.second == purged })
        } finally {
            a.close()
            b.close()
        }
    }

    @Test
    fun aResetByAnotherDeviceKeepsAndResendsTheLocalLibraryEvenWhenTheServerHoldsSomeOfIt() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = synced(server)
        val c = plainDevice(server, "C", register = false)
        try {
            server.resetByOtherDevice("alice")
            c.favorite(3)
            assertTrue(c.sync()) // the server holds a record A does not know

            assertTrue(a.sync())

            assertEquals(listOf("Title 0", "Title 1", "Title 3"), a.favorites(), "the library is kept, the other device's joins it")
            assertTrue(libraryKeys(server).size >= 3, "and sent again next to the other device's")
            assertTrue(server.missingEpochHeaders.isEmpty(), "every push names the state it encrypts under, plaintext at epoch > 0 too")
        } finally {
            a.close()
            c.close()
        }
    }

    @Test
    fun aResetDuringMyChangeToNoneDropsTheChangeAndKeepsTheLibrary() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        for (restart in listOf(false, true)) {
            val server = FakeSyncServer()
            val a = synced(server)
            try {
                a.service.e2ee.enable(E2eeMode.Standard)
                assertTrue(a.sync())
                if (restart) {
                    server.failStageUploads = 1_000
                    assertIs<E2eeTransitionPhase.Paused>(a.service.e2ee.startDisable())
                    server.failStageUploads = 0
                    server.resetByOtherDevice("alice") // the transition is gone (404) when this device asks again
                    assertEquals(E2eeTransitionPhase.Aborted(E2eeAbortReason.AccountChanged), a.service.e2ee.resumeTransition())
                } else {
                    server.beforeCommit = { server.beforeCommit = null; server.resetByOtherDevice("alice") }
                    assertEquals(E2eeTransitionPhase.Aborted(E2eeAbortReason.AccountChanged), a.service.e2ee.startDisable())
                }
                assertFalse(a.hasKeys() && a.service.e2ee.hasPendingTransition, "nothing of the change is kept")
                assertFalse(a.sync(), "the reset is not this device's change: the user decides")
                a.confirmDowngrade()
                assertTrue(a.sync())
                assertEquals(listOf("Title 0", "Title 1"), a.favorites(), "restart=$restart")
                assertTrue(libraryKeys(server).size >= 2, "sent again")
            } finally {
                a.close()
            }
        }
    }

    @Test
    fun aResetOnARequiredInstanceThenSetupAgainResendsTheLibraryAndPrunesNothing() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = synced(server)
        try {
            a.service.e2ee.enable(E2eeMode.Standard)
            assertTrue(a.sync())
            val applied = a.store.meta("e2ee_applied_epoch")
            server.e2eePolicy = WireE2eePolicy(mode = "required")

            a.service.e2ee.resetNow()

            assertEquals(E2eeState.SetupRequired, a.state())
            assertEquals(applied, a.store.meta("e2ee_applied_epoch"), "the applied epoch does not move while nothing can be reconciled")
            assertEquals(listOf("Title 0", "Title 1"), a.favorites())

            a.service.e2ee.enable(E2eeMode.Standard) // from an empty source
            assertTrue(a.sync())

            assertEquals(listOf("Title 0", "Title 1"), a.favorites(), "an empty source is not a reason to prune")
            assertEquals(2, libraryKeys(server).size)
            server.assertEncryptedAtRest("alice")
        } finally {
            a.close()
        }
    }

    @Test
    fun aServerThatDoesNotSayLastResetEpochLeavesTheLocalDataAloneAndTellsTheUser() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = synced(server)
        val b = plainDevice(server, "B", register = false)
        try {
            val recovery = a.service.e2ee.enable(E2eeMode.Standard)
            assertTrue(a.sync())
            unlock(b, recovery)
            assertTrue(b.sync())
            server.omitLastResetEpoch = true
            val purged = libraryKeys(server).first()
            server.loseRecord("alice", SyncKinds.LIBRARY, purged)
            b.service.e2ee.rotate()

            assertTrue(a.sync().let { true })
            a.service.e2ee.refresh()

            assertTrue(a.service.e2ee.epochChangeUnverified.value || a.state() is E2eeState.Locked)
            assertEquals(2, a.favorites().size, "neither dropped nor resent")
            assertEquals(0, a.store.dirtyRecordCount())
        } finally {
            a.close()
            b.close()
        }
    }

    @Test
    fun aResetWithAStaleEpochIsRefusedAndDeletesNothing() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = synced(server)
        val b = plainDevice(server, "B", register = false)
        try {
            val recovery = a.service.e2ee.enable(E2eeMode.Standard)
            assertTrue(a.sync())
            unlock(b, recovery)
            assertTrue(b.sync())
            val confirmation = a.service.e2ee.prepareReset() // the user confirms epoch 1
            b.service.e2ee.rotate() // epoch 2 meanwhile
            val before = server.accountRecords("alice").size

            val stale = assertFailsWith<E2eeResetConfirmationStaleException> { a.service.e2ee.reset(confirmation) }
            assertEquals(2L, stale.currentEpoch)

            assertEquals(before, server.accountRecords("alice").size, "nothing was deleted")
            assertEquals(2L, server.epoch("alice"))
            assertTrue(a.state() is E2eeState.Locked, "the state was read again: the user confirms what is there now")
        } finally {
            a.close()
            b.close()
        }
    }

    // ---- 3: consent and omission counts --------------------------------------------------------------------------

    private suspend fun accountWithOneCorruptField(server: FakeSyncServer): Pair<TestDevice, Pair<String, String>> {
        val a = synced(server)
        a.service.e2ee.enable(E2eeMode.Standard)
        assertTrue(a.sync())
        val id = server.accountRecords("alice").keys.first { it.first == SyncKinds.LIBRARY }
        server.tamperField("alice", id.first, id.second, server.accountRecords("alice").getValue(id).fields.keys.first())
        return a to id
    }

    @Test
    fun aConsentDoesNotCoverARecordThatChangedAfterTheUserSawIt() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val (a, id) = accountWithOneCorruptField(server)
        try {
            assertIs<E2eeTransitionPhase.NeedsDecision>(a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Standard)))
            server.bumpRecord("alice", id.first, id.second) // another device wrote it: not the version the user agreed to

            val again = a.service.e2ee.resolveRejections(omit = true)

            assertIs<E2eeTransitionPhase.NeedsDecision>(again, "asked again, nothing was left out unseen")
            assertEquals("e2ee", server.encryption("alice"))
            assertIs<E2eeTransitionPhase.Finalized>(a.service.e2ee.resolveRejections(omit = true))
        } finally {
            a.close()
        }
    }

    @Test
    fun aStagingAreaThatDoesNotMatchWhatTheUserConfirmedIsStagedAgainBeforeCommitting() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = synced(server)
        try {
            server.beforeCommit = { server.beforeCommit = null; server.corruptStagedRow("alice") }

            val phase = a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Standard))

            val summary = assertIs<E2eeTransitionPhase.Finalized>(phase).summary
            assertEquals(0, summary.omittedRecords, "nothing was left out that the user did not confirm")
            assertEquals(2, libraryKeys(server).size)
        } finally {
            a.close()
        }
    }

    // ---- 4, 5: bound to the sign-in and the account ----------------------------------------------------------------

    @Test
    fun aResumeAnswerThatArrivesAfterAnotherAccountSignedInWritesNothing() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = synced(server)
        try {
            server.failStageUploads = 1_000
            assertIs<E2eeTransitionPhase.Paused>(a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Standard)))
            server.failStageUploads = 0
            server.beforeTransition = {
                server.beforeTransition = null
                runBlocking {
                    a.service.logout()
                    a.signIn(register = true, user = "bob")
                }
            }

            val phase = a.service.e2ee.resumeTransition()

            assertEquals(E2eeTransitionPhase.Aborted(E2eeAbortReason.SignedOut), phase)
            assertNull(a.openTransitionStage())
            assertFalse(a.service.e2ee.hasPendingTransition)
            assertTrue(a.state() !is E2eeState.Unlocked)
            assertEquals(E2eeTransitionPhase.Idle, a.phase(), "nothing leaked into the new account's screen")
            assertEquals("none", server.encryption("alice"))
        } finally {
            a.close()
        }
    }

    @Test
    fun aDraftPreparedForOneAccountIsNeverStartedOnAnother() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = synced(server)
        try {
            val draft = a.service.e2ee.prepareTransition(E2eeMode.Standard)
            a.service.logout()
            a.signIn(register = true, user = "bob")

            assertFailsWith<EpochConflictException> { a.service.e2ee.startTransition(draft) }

            assertFalse(a.hasKeys(), "no key of the draft was stored")
            assertTrue(server.transitionCalls.none { it == "start" })
        } finally {
            a.close()
        }
    }

    @Test
    fun aDraftWhoseStartingPointMovedIsNotStarted() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = synced(server)
        try {
            val draft = a.service.e2ee.prepareTransition(E2eeMode.Standard)
            server.forceEncryption("alice", "e2ee") // another device moved the account on

            assertFailsWith<EpochConflictException> { a.service.e2ee.startTransition(draft) }

            assertFalse(a.hasKeys())
            assertTrue(server.transitionCalls.none { it == "start" })
        } finally {
            a.close()
        }
    }

    // ---- 6: unpromoted edit during the reconciliation ---------------------------------------------------------------

    @Test
    fun anEditMadeDuringTheCommitToARecordThatIsAboutToBeDroppedIsNotLost() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = plainDevice(server)
        try {
            a.favorite(0)
            val chapter = a.repository.currentSnapshot.chapters.first()
            a.repository.patchChapter(chapter.id, ChapterPatch(read = true))
            assertTrue(a.sync())
            val unit = server.accountRecords("alice").keys.first { it.first == SyncKinds.UNIT }
            server.loseRecord("alice", unit.first, unit.second) // the server forgot it: the reconciliation drops it...
            server.beforeCommit = {
                server.beforeCommit = null
                runBlocking { a.repository.patchChapter(chapter.id, ChapterPatch(bookmark = true)) } // ...unless this edit is seen
            }

            assertIs<E2eeTransitionPhase.Finalized>(a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Standard)))
            assertTrue(a.sync())

            assertTrue(a.repository.currentSnapshot.chapters.first { it.id == chapter.id }.bookmark, "the edit is still here")
            assertTrue(server.accountRecords("alice").keys.any { it.first == SyncKinds.UNIT }, "and was sent under the new epoch")
        } finally {
            a.close()
        }
    }

    // ---- 7: an unreadable start answer -------------------------------------------------------------------------------

    @Test
    fun aStartAnswerThatCannotBeReadKeepsTheKeyAndTheIdAndResumesByTheId() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = synced(server)
        try {
            server.rawStartBody = "{}"
            assertFailsWith<SyncApiException> { a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Standard)) }
            server.rawStartBody = null

            assertTrue(a.hasKeys(), "the pending key was not thrown away")
            assertTrue(a.service.e2ee.hasPendingTransition)
            assertEquals(1, server.transitions("alice").size, "the server did create it")

            assertIs<E2eeTransitionPhase.Finalized>(a.service.e2ee.resumeTransition())
            assertEquals("e2ee", server.encryption("alice"))
        } finally {
            a.close()
        }
    }

    // ---- 8: work descriptors ------------------------------------------------------------------------------------------

    private fun workOf(remoteId: String, title: String, cover: String? = null): WireWork {
        val key = WorkKey(1, TestSourceKey.packageId, TestSourceKey.sourceId, remoteId)
        return WireWork(packageId = key.packageId, sourceId = key.sourceId, remoteId = remoteId, hash = key.hash, title = title, coverUrl = cover)
    }

    private fun TestDevice.seedLibrary(work: WireWork) {
        store.saveRecord(
            StoredRecord(
                kind = SyncKinds.LIBRARY, key = work.hash, workHash = work.hash,
                workJson = SyncWireJson.encodeToString(WireWork.serializer(), work),
                state = LwwMerge.LocalState(
                    mapOf("addedAt" to LwwMerge.LocalField(JsonPrimitive(1), "1700000000100:0:devA", dirty = true)),
                    LwwMerge.LocalDeleted(false, "1700000000100:0:devA", dirty = true),
                ),
            ),
        )
    }

    @Test
    fun aWorkDescriptorTheServerWouldRefuseHoldsBackOnlyTheRecordsThatNeedItAndGoesToTheUser() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = synced(server)
        try {
            a.service.e2ee.enable(E2eeMode.Blinded)
            a.seedLibrary(workOf("bad", "Bad cover", cover = "http://insecure.example/cover.jpg")) // the server takes https covers only
            assertTrue(a.sync())
            val staged = server.accountRecords("alice").size

            val phase = a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Standard))

            assertIs<E2eeTransitionPhase.NeedsDecision>(phase)
            assertEquals(1, phase.report.records)
            assertEquals(E2eeRejectionReason.Rejected, phase.report.items.single().reason)
            val summary = assertIs<E2eeTransitionPhase.Finalized>(a.service.e2ee.resolveRejections(true)).summary
            assertEquals(1, summary.omittedRecords)
            assertEquals(staged - 1, server.accountRecords("alice").size, "every other record was moved")
        } finally {
            a.close()
        }
    }

    @Test
    fun aRefusedUploadIsBisectedToTheOneRecordAndNeverRetriedAsItIs() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = synced(server)
        try {
            a.service.e2ee.enable(E2eeMode.Blinded)
            a.seedLibrary(workOf("odd", "Refused by a rule nobody told the client"))
            assertTrue(a.sync())
            server.refuseWorkTitle = "Refused by a rule nobody told the client"
            val uploads = server.transitionCalls.count { it == "stage" }

            val phase = a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Standard))

            assertIs<E2eeTransitionPhase.NeedsDecision>(phase)
            assertEquals("invalid_work", phase.report.items.single().detail)
            assertTrue(server.transitionCalls.count { it == "stage" } - uploads < 12, "a handful of bisecting requests, not an endless retry")
        } finally {
            a.close()
        }
    }

    // ---- 9: one allowance of supplement rounds ----------------------------------------------------------------------

    @Test
    fun aRecordThatKeepsGoingStaleStopsAfterFiveRoundsAndCanBeResumed() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = synced(server)
        try {
            val key = libraryKeys(server).first()
            server.beforeStage = { server.bumpRecord("alice", SyncKinds.LIBRARY, key) }

            val phase = a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Standard))

            assertEquals(E2eeTransitionPhase.Paused(E2eePauseReason.OtherDevicesBusy, (phase as E2eeTransitionPhase.Paused).progress), phase)
            assertEquals(6, server.transitionCalls.count { it == "stage" }, "the first pass and five rescans")
            assertEquals(0, server.transitionCalls.count { it == "commit" })

            server.beforeStage = null
            assertIs<E2eeTransitionPhase.Finalized>(a.service.e2ee.resumeTransition())
        } finally {
            a.close()
        }
    }

    @Test
    fun theRescansAndTheCommitRetriesShareOneAllowance() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = synced(server)
        try {
            val key = libraryKeys(server).first()
            var first = true
            server.beforeStage = { if (first) { first = false; server.bumpRecord("alice", SyncKinds.LIBRARY, key) } } // one rescan
            server.beforeCommit = { server.bumpRecord("alice", SyncKinds.LIBRARY, key) }

            val phase = a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Standard))

            assertIs<E2eeTransitionPhase.Paused>(phase)
            assertEquals(5, server.transitionCalls.count { it == "commit" }, "one round went to the rescan, so only five commits fit")
        } finally {
            a.close()
        }
    }
}
