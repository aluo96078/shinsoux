package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.crypto.SodiumPrimitives
import dev.shinsou.kmp.sync.v3.e2ee.E2eeAbortReason
import dev.shinsou.kmp.sync.v3.e2ee.E2eeMode
import dev.shinsou.kmp.sync.v3.e2ee.E2eePauseReason
import dev.shinsou.kmp.sync.v3.e2ee.E2eeRuntime
import dev.shinsou.kmp.sync.v3.e2ee.E2eeState
import dev.shinsou.kmp.sync.v3.e2ee.E2eeTransitionPhase
import dev.shinsou.kmp.sync.v3.e2ee.TransitionTimings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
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
import kotlin.system.measureTimeMillis

/**
 * ADR-0015 §11.14.12 B, C, F, G and H: what the seventh review found, one scenario at a time. Each case asserts the library, the sync tables,
 * the keys, the journal row, the reconciliation that is owed and what the server holds.
 */
class SyncV3E2eeSevenRoundTest {
    // ---- the reconciliation's judgement (pure) ----------------------------------------------------------------------------------

    private fun judge(
        appliedFrom: Long,
        target: Long,
        observations: List<EpochObservation> = emptyList(),
        own: OwnCommit? = null,
        previous: ReconcileReason? = null,
        unverified: Boolean = false,
    ) = ReconcileJudge.judge(EpochSpan(appliedFrom, target), observations, own, previous, unverified)

    @Test
    fun theJudgementAppliesItsRulesInOrderAndAResetIsNeverUndone() {
        // 1. a reset that was judged stays one, whatever else is known.
        assertEquals(ReconcileReason.Reset, judge(2, 4, listOf(EpochObservation(4, 0, "status")), previous = ReconcileReason.Reset))
        // 2. the same epoch: none, or keep_all while an earlier change is still undecided.
        assertEquals(ReconcileReason.None, judge(3, 3))
        assertEquals(ReconcileReason.KeepAll, judge(3, 3, unverified = true))
        assertEquals(ReconcileReason.Commit, judge(3, 3, previous = ReconcileReason.Commit))
        // 3. an observation at or after the target that names a later reset is a reset.
        assertEquals(ReconcileReason.Reset, judge(2, 4, listOf(EpochObservation(4, 3, "gone"))))
        // An observation before the target cannot rule out a reset in between: it is not used.
        assertEquals(ReconcileReason.KeepAll, judge(2, 4, listOf(EpochObservation(3, 0, "status"))))
        // 4. observations that say no reset since `appliedFrom`: a commit.
        assertEquals(ReconcileReason.Commit, judge(2, 4, listOf(EpochObservation(4, 2, "status"))))
        assertEquals(ReconcileReason.CommitKeepUnseen, judge(1, 2, listOf(EpochObservation(2, 0, "status")), OwnCommit("t", 1, 2, "missing")))
        // 5. nothing usable: this device's own commit from `appliedFrom` to the target, else keep everything.
        assertEquals(ReconcileReason.Commit, judge(1, 2, emptyList(), OwnCommit("t", 1, 2)))
        assertEquals(ReconcileReason.CommitKeepUnseen, judge(1, 2, emptyList(), OwnCommit("t", 1, 2, "partial")))
        assertEquals(ReconcileReason.KeepAll, judge(1, 3, emptyList(), OwnCommit("t", 1, 2)))
        assertEquals(ReconcileReason.KeepAll, judge(1, 2, listOf(EpochObservation(2, null, "status"))))
    }

    // ---- B. a commit whose answer got lost, against the sync cycle ---------------------------------------------------------------

    /**
     * Blinded encryption (so that a change shows the server the works), the title `Title 0` cannot move (a rule the app does not know); the user
     * agrees to leave it out; the commit is applied by the server (the account is at [to], epoch 2) and its answer is lost, so the row stays in
     * `committing`. Returns the title's record key.
     */
    private suspend fun lostCommitWithAnOmission(server: FakeSyncServer, a: TestDevice, to: E2eeMode?): String {
        a.service.e2ee.enable(E2eeMode.Blinded)
        assertTrue(a.sync())
        val hash = workOf("t0", "x").hash
        server.refuseWorkTitle = "Title 0"
        val needs = if (to == null) a.service.e2ee.startDisable() else a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(to))
        assertIs<E2eeTransitionPhase.NeedsDecision>(needs)
        server.loseNextCommitResponse = true
        server.afterCommit = { server.transitionDown = true }
        assertIs<E2eeTransitionPhase.Paused>(a.service.e2ee.resolveRejections(omit = true))
        server.afterCommit = null
        server.transitionDown = false
        server.refuseWorkTitle = null
        assertEquals("committing", a.openTransitionStage())
        return hash
    }

    @Test
    fun aSyncCycleThatGetsTheLockFirstSettlesALostChangeToNoneAndKeepsWhatTheUserLeftOut() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            val hash = lostCommitWithAnOmission(server, a, to = null)
            assertEquals("none", server.encryption("alice"))

            assertTrue(a.sync())

            assertEquals(setOf(SyncKinds.LIBRARY to hash), a.localOnly(), "what the user left out is kept on this device")
            assertNotNull(a.store.loadRecord(SyncKinds.LIBRARY, hash), "and was not pruned as something the server lost")
            assertEquals(2, a.favorites().size)
            assertIs<E2eeTransitionPhase.Finalized>(a.phase())
            assertNull(a.openTransitionStage())
            assertNull(a.reconciliationDue())
            assertEquals("2", a.store.meta(E2eeRuntime.META_APPLIED_EPOCH))
            assertEquals(E2eeState.Off, a.state())
        } finally {
            a.close()
        }
    }

    @Test
    fun withoutLastResetEpochALostChangeToNoneCannotBeToldFromAResetSoNothingIsPrunedAndResumeSettlesIt() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            val hash = lostCommitWithAnOmission(server, a, to = null)
            server.omitLastResetEpoch = true

            assertTrue(a.sync())

            assertEquals("committing", a.openTransitionStage(), "the row is not touched: it cannot be told from a reset")
            assertNotNull(a.store.unverified(), "undecided")
            assertNotNull(a.store.loadRecord(SyncKinds.LIBRARY, hash))
            assertEquals(2, a.favorites().size)

            // The server knows this transition committed: resume settles it, and what was left out becomes a record kept only here.
            assertIs<E2eeTransitionPhase.Finalized>(a.service.e2ee.resumeTransition())
            assertEquals(setOf(SyncKinds.LIBRARY to hash), a.localOnly())
            assertNotNull(a.store.loadRecord(SyncKinds.LIBRARY, hash))
            assertNull(a.openTransitionStage())
            assertNull(a.store.unverified())
            assertNull(a.reconciliationDue())
            assertEquals(2, a.favorites().size)
        } finally {
            a.close()
        }
    }

    @Test
    fun aLostChangeThatTheAccountMovedPastIsSupersededAndWhatWasLeftOutIsKept() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        val b = plainDevice(server, "B", register = false)
        try {
            val hash = lostCommitWithAnOmission(server, a, to = E2eeMode.Standard)
            // Another device moved the account on (epoch 3) before this one reads it.
            server.forceEncryption("alice", "e2ee")

            // Blinded was confirmed here and the account reads standard at another epoch than this device's own change: the user confirms.
            a.confirmDowngrade()

            assertEquals(E2eeTransitionPhase.Aborted(E2eeAbortReason.Superseded), a.phase())
            assertEquals(setOf(SyncKinds.LIBRARY to hash), a.localOnly(), "kept, the change may have taken it out of the server")
            assertNotNull(a.store.loadRecord(SyncKinds.LIBRARY, hash))
            assertNull(a.openTransitionStage())
        } finally {
            a.close()
            b.close()
        }
    }

    @Test
    fun aCommitThatWasWrittenDownButWhoseStateCouldNotBeReadProtectsWhatWasLeftOutFromALaterGone() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            a.service.e2ee.enable(E2eeMode.Blinded)
            assertTrue(a.sync())
            val hash = workOf("t0", "x").hash
            server.refuseWorkTitle = "Title 0"
            assertIs<E2eeTransitionPhase.NeedsDecision>(a.service.e2ee.startDisable())
            // The commit goes through and its 200 arrives, but the read of the account's state right after it fails.
            server.afterCommit = { server.failE2eeStatusReads = 1_000 }
            val phase = a.service.e2ee.resolveRejections(omit = true)
            server.afterCommit = null
            server.refuseWorkTitle = null
            assertIs<E2eeTransitionPhase.Paused>(phase)
            assertEquals("committed", a.openTransitionStage(), "the answer was written down before anything else was asked")
            assertEquals(setOf(SyncKinds.LIBRARY to hash), a.localOnly(), "so what was left out is already a record kept on this device")

            // The next cycle meets a 410 for the same epoch (an old cursor): nothing that was left out is pruned.
            server.failE2eeStatusReads = 0
            val other = server.accountRecords("alice").keys.first { it.first == SyncKinds.LIBRARY && it.second != hash }
            server.deleteRecord("alice", other.first, other.second, "1700000000999:0:devZ")
            server.raiseFloor("alice")
            assertTrue(a.sync())

            assertNotNull(a.store.loadRecord(SyncKinds.LIBRARY, hash), "the record the user left out is not pruned")
            assertEquals(setOf(SyncKinds.LIBRARY to hash), a.localOnly())
            assertNull(a.openTransitionStage())
        } finally {
            a.close()
        }
    }

    @Test
    fun aNoneReconciliationThatIsRunWhileARowIsOpenNeverPrunesWhatItsLedgerLeftOut() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            a.service.e2ee.enable(E2eeMode.Blinded)
            assertTrue(a.sync())
            val hash = workOf("t0", "x").hash
            server.refuseWorkTitle = "Title 0"
            assertIs<E2eeTransitionPhase.NeedsDecision>(a.service.e2ee.startDisable())
            // Stopped before the commit: the ledger has the record, the row is open (still at the old epoch).
            server.failTransitionRequests = 1_000
            assertIs<E2eeTransitionPhase.Paused>(a.service.e2ee.resolveRejections(omit = true))
            server.failTransitionRequests = 0
            server.refuseWorkTitle = null
            // The server has forgotten the record (a purge), and a reconciliation of the same epoch is owed.
            server.loseRecord("alice", SyncKinds.LIBRARY, hash)
            a.oweReconciliation(ReconcileReason.None)

            assertTrue(a.sync())

            assertNotNull(a.store.loadRecord(SyncKinds.LIBRARY, hash), "protected by the ledger of the unfinished row")
            assertNull(a.reconciliationDue())
            assertNotNull(a.openTransitionStage(), "the row is still open: nothing finished it")
        } finally {
            a.close()
        }
    }

    @Test
    fun anAbortAskedWhileACommitMayHaveGoneThroughKeepsTheStageAndEndsFinalizedWhenItDid() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            a.service.e2ee.enable(E2eeMode.Standard)
            assertTrue(a.sync())
            server.loseNextCommitResponse = true
            server.afterCommit = { server.transitionDown = true }
            assertIs<E2eeTransitionPhase.Paused>(a.service.e2ee.startDisable())
            server.afterCommit = null
            server.transitionDown = false
            val id = checkNotNull(a.openTransitionId())
            assertEquals("committing", a.openTransitionStage())

            a.service.e2ee.abortTransition(id)

            assertIs<E2eeTransitionPhase.Finalized>(a.phase(), "the commit had gone through: nothing to abort")
            assertEquals(E2eeState.Off, a.state())
            assertNull(a.openTransitionStage())
            assertEquals("none", server.encryption("alice"))
        } finally {
            a.close()
        }
    }

    // ---- C. a 410 around a reset ----------------------------------------------------------------------------------------------

    /** a at epoch 2 (applied), the account then reset to 3 and turned on again at 4 by another device; the key of 4 is unlocked on a. */
    private suspend fun accountResetAndEnabledAgain(server: FakeSyncServer): Pair<TestDevice, TestDevice> {
        val a = syncedAccount(server)
        // No sync the unlock asks for runs behind the test's back: the epoch this device has applied stays where the scenario puts it.
        a.service.requestedSyncsPausedForTest = true
        a.service.e2ee.enable(E2eeMode.Standard)
        a.service.e2ee.rotate()
        assertTrue(a.sync())
        assertEquals("2", a.store.meta(E2eeRuntime.META_APPLIED_EPOCH))
        server.resetByOtherDevice("alice")
        val c = plainDevice(server, "C", register = false)
        assertTrue(c.sync())
        val recovery = c.service.e2ee.enable(E2eeMode.Standard)
        assertEquals(4L, server.epoch("alice"))
        unlockWith(a, recovery)
        return a to c
    }

    @Test
    fun aGoneAnswerBetweenAResetAndALaterChangeIsOneResetReconciliationNothingPrunedAndEverythingSentAgain() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val (a, c) = accountResetAndEnabledAgain(server)
        try {
            // A record that is only a removal register (a clean tombstone): a reset must not lose it either.
            val tombstone = a.store.recordKeys(SyncKinds.LIBRARY).first()
            val before = a.store.loadRecord(SyncKinds.LIBRARY, tombstone)
            assertNotNull(before)
            val outcomes = a.service.e2ee.handleGone(GoneEvidence(epoch = 4, lastResetEpoch = 3))

            assertEquals(listOf(ReconcileOutcome(ReconcileReason.Reset, 4)), outcomes)
            assertNull(a.reconciliationDue())
            assertEquals("4", a.store.meta(E2eeRuntime.META_APPLIED_EPOCH))
            assertEquals(2, a.favorites().size, "nothing was pruned")
            assertNotNull(a.store.loadRecord(SyncKinds.LIBRARY, tombstone), "the record is still there")
            assertTrue(a.store.dirtyRecordCount() > 0, "and it goes out again")
            assertTrue(a.sync())
            assertEquals(2, libraryKeys(server).size)
        } finally {
            a.close()
            c.close()
        }
    }

    @Test
    fun aGoneAnswerThatIsNewerThanTheStateReadIsTheEvidenceThatDecidesItAsAReset() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val (a, c) = accountResetAndEnabledAgain(server)
        try {
            server.omitLastResetEpoch = true // the state read says nothing about a reset ...

            val outcomes = a.service.e2ee.handleGone(GoneEvidence(epoch = 4, lastResetEpoch = 3)) // ... the 410 does

            assertEquals(ReconcileReason.Reset, outcomes.single().reason)
            assertNull(a.store.unverified())
            assertEquals(2, a.favorites().size)
        } finally {
            a.close()
            c.close()
        }
    }

    @Test
    fun aResetThatWasJudgedStaysOneEvenWhenLaterStatesDoNotSayWhy() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            assertTrue(a.sync())
            a.oweReconciliation(ReconcileReason.Reset)
            server.omitLastResetEpoch = true // nothing the server says now tells why the epoch moved
            // What the server holds is gone (a reset): everything must go out again.
            server.loseRecord("alice", SyncKinds.LIBRARY, libraryKeys(server).first())

            assertTrue(a.sync())

            assertNull(a.reconciliationDue(), "done")
            assertEquals(0, a.store.dirtyRecordCount(), "everything was sent again")
            assertEquals(2, a.favorites().size)
            assertEquals(2, libraryKeys(server).size)
        } finally {
            a.close()
        }
    }

    @Test
    fun aGoneAnswerForAnOldCursorOfTheSameEpochPrunesAndWhileAnEarlierChangeIsUndecidedKeepsEverything() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            val forgotten = libraryKeys(server).first()
            server.loseRecord("alice", SyncKinds.LIBRARY, forgotten)
            server.raiseFloor("alice")
            a.favorite(2) // something to push, so the cycle reaches the pull of the old cursor
            a.store.setMeta("cursor", "1")

            assertTrue(a.sync())

            assertEquals(1 + 1, a.favorites().size, "what the server forgot is pruned (the third was added)")
            assertNull(a.reconciliationDue())

            // The same, but an earlier epoch change is undecided: nothing is pruned.
            val other = libraryKeys(server).first()
            server.loseRecord("alice", SyncKinds.LIBRARY, other)
            a.store.setUnverified(UnverifiedRange(a.url(), a.userId(), 0, 0, 0))
            val judged = a.service.e2ee.handleGone(GoneEvidence(epoch = 0, lastResetEpoch = null))
            assertEquals(ReconcileReason.KeepAll, judged.single().reason)
            assertEquals(2, a.favorites().size)
        } finally {
            a.close()
        }
    }

    @Test
    fun aPruneStoppedBeforeItsSecondPhaseIsFinishedForwardWithTheObligationAndTheAppliedEpoch() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            server.loseRecord("alice", SyncKinds.LIBRARY, libraryKeys(server).first())
            a.service.requestedSyncsPausedForTest = true
            a.service.pullerForTest.pruneFault = { if (it == PrunePoint.AfterProjection) throw IllegalStateException("stopped") }
            assertIs<E2eeTransitionPhase.Finalized>(a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Standard)))
            assertNotNull(a.reconciliationDue(), "the obligation is still written down")
            assertEquals("rebasing", a.openTransitionStage())

            a.restart().start()
            withTimeout(15_000) { while (a.openTransitionStage() != null) delay(20) }

            assertNull(a.reconciliationDue(), "completed in the transaction of the second phase")
            assertEquals("1", a.store.meta(E2eeRuntime.META_APPLIED_EPOCH))
            assertEquals(1, a.favorites().size)
        } finally {
            a.close()
        }
    }

    // ---- F. signing in again against the server's real semantics ----------------------------------------------------------------

    private suspend fun pausedWhileStaging(server: FakeSyncServer, a: TestDevice): String {
        server.failStageUploads = 1_000
        assertIs<E2eeTransitionPhase.Paused>(a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Standard)))
        server.failStageUploads = 0
        return checkNotNull(a.openTransitionId())
    }

    @Test
    fun theSameInstallationSigningInAgainKeepsItsDeviceAndItsTransitionGoesOnToTheEnd() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server, InMemorySyncInstallationIdStore())
        try {
            val device = a.store.meta(SyncV3Service.META_DEVICE_ID)
            val id = pausedWhileStaging(server, a)

            a.signIn(register = false) // the session expired; no sign-out in between

            assertEquals(device, a.store.meta(SyncV3Service.META_DEVICE_ID), "the same device row")
            assertNotNull(server.stagingTransition("alice"))
            assertIs<E2eeTransitionPhase.Finalized>(a.service.e2ee.resumeTransition())
            assertEquals(E2eeState.Unlocked(1, E2eeMode.Standard), a.state())
            assertEquals(1, server.transitions("alice").size)
            assertEquals(id, server.transitions("alice").single().id)
        } finally {
            a.close()
        }
    }

    @Test
    fun aDeviceDeletedFromAnotherDeviceIsNotClaimedAgainSoItsStagingTransitionIsGoneAndDropped() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server, InMemorySyncInstallationIdStore())
        val b = plainDevice(server, "B", register = false)
        try {
            val device = checkNotNull(a.store.meta(SyncV3Service.META_DEVICE_ID))
            pausedWhileStaging(server, a)
            b.service.signOutDevice(device, isCurrent = false).getOrThrow()
            assertFalse(a.sync())
            assertTrue(a.service.state.value.sessionExpired)
            assertEquals(2, a.favorites().size, "the data stays")

            a.signIn(register = false)

            assertNotEquals(device, a.store.meta(SyncV3Service.META_DEVICE_ID), "a new row: the deleted one is never claimed again")
            assertTrue(server.transitions("alice").isEmpty(), "the old row took its staging transition with it")
            // The journal's row is the old device's: the server says 404, the account is still at its from-epoch, the transition was staging: dropped.
            assertEquals(E2eeTransitionPhase.Aborted(E2eeAbortReason.ClosedElsewhere), a.service.e2ee.resumeTransition())
            assertTrue(a.pendingKeys().isEmpty())
            assertTrue(a.journalRows().isEmpty())
            assertIs<E2eeTransitionPhase.Finalized>(a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Standard)))
        } finally {
            a.close()
            b.close()
        }
    }

    @Test
    fun aStartThatNeverReachedTheServerIsSentAgainByTheNewDeviceAndOwnedByIt() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server, InMemorySyncInstallationIdStore())
        val b = plainDevice(server, "B", register = false)
        try {
            val oldDevice = checkNotNull(a.store.meta(SyncV3Service.META_DEVICE_ID))
            server.dropNextStart = true
            runCatching { a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Standard)) }
            assertEquals("starting", a.openTransitionStage())
            b.service.signOutDevice(oldDevice, isCurrent = false).getOrThrow()
            a.sync()
            a.signIn(register = false)
            val newDevice = checkNotNull(a.store.meta(SyncV3Service.META_DEVICE_ID))
            assertNotEquals(oldDevice, newDevice)

            val phase = a.service.e2ee.resumeTransition()

            assertIs<E2eeTransitionPhase.Finalized>(phase)
            val row = server.transitions("alice").single()
            assertEquals(newDevice, row.deviceId, "the new device is the one that started it, as far as the server knows")
        } finally {
            a.close()
            b.close()
        }
    }

    @Test
    fun withoutAnInstallationIdTheTransitionOfAnEarlierSignInCanOnlyBeCancelledAndNothingIsUploaded() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            val oldDevice = a.store.meta(SyncV3Service.META_DEVICE_ID)
            val id = pausedWhileStaging(server, a)
            val uploads = server.transitionCalls.count { it == "stage" || it == "commit" }

            a.signIn(register = false)
            assertNotEquals(oldDevice, a.store.meta(SyncV3Service.META_DEVICE_ID), "a new device row")
            val phase = a.service.e2ee.resumeTransition()

            assertEquals(E2eeTransitionPhase.Paused(E2eePauseReason.DeviceChanged), phase)
            assertEquals(uploads, server.transitionCalls.count { it == "stage" || it == "commit" }, "nothing was uploaded or committed from this sign-in")
            assertEquals(oldDevice, a.journalOwner(id), "the row still belongs to the device that started it")

            a.service.e2ee.abortTransition(id)

            assertTrue(a.journalRows().isEmpty())
            assertTrue(a.pendingKeys().isEmpty())
            assertEquals(0, server.transitions("alice").count { it.state == "staging" })
            assertIs<E2eeTransitionPhase.Finalized>(a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Standard)))
        } finally {
            a.close()
        }
    }

    @Test
    fun aChangeOfAnEarlierSignInThatTheServerCommittedIsFinishedAutomaticallyWithTheKeptKey() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            server.loseNextCommitResponse = true
            server.afterCommit = { server.transitionDown = true }
            assertIs<E2eeTransitionPhase.Paused>(a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Standard)))
            server.afterCommit = null
            server.transitionDown = false

            a.signIn(register = false)
            // The state read that follows the sign-in (or the resume, whichever comes first) finishes it with the key that was kept.
            a.service.e2ee.resumeTransition()
            withTimeout(10_000) { while (a.openTransitionStage() != null) delay(20) }

            assertIs<E2eeTransitionPhase.Finalized>(a.phase())
            assertEquals(E2eeState.Unlocked(1, E2eeMode.Standard), a.service.e2ee.refresh())
            assertTrue(a.pendingKeys().isEmpty())
        } finally {
            a.close()
        }
    }

    @Test
    fun aServerThatIgnoresTheInstallationIdBehavesAsWithoutOne() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer().also { it.ignoresInstallationId = true }
        val a = syncedAccount(server, InMemorySyncInstallationIdStore())
        try {
            val oldDevice = a.store.meta(SyncV3Service.META_DEVICE_ID)
            pausedWhileStaging(server, a)

            a.signIn(register = false)

            assertNotEquals(oldDevice, a.store.meta(SyncV3Service.META_DEVICE_ID))
            assertEquals(E2eeTransitionPhase.Paused(E2eePauseReason.DeviceChanged), a.service.e2ee.resumeTransition())
        } finally {
            a.close()
        }
    }

    @Test
    fun anotherAccountSigningInClearsTheJournalAndTheInstallationIdSurvivesSigningOutAndClearing() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val ids = InMemorySyncInstallationIdStore()
        val a = syncedAccount(server, ids)
        try {
            pausedWhileStaging(server, a)
            val id = checkNotNull(ids.stored)
            assertTrue(SyncInstallationIds.valid(id))

            a.service.logout()
            assertEquals(id, ids.stored, "signing out does not touch it")
            a.signIn(register = true, user = "bob")

            assertTrue(a.journalRows().isEmpty(), "another account: the journal was cleared with the rest")
            assertEquals(id, ids.stored)
            val sent = server.requests.count { it == "POST /api/v1/auth/register" }
            assertTrue(sent >= 1)
            // A malformed stored value is replaced, not sent.
            val secret = ids.secret
            ids.id = "not-a-uuid"
            val replaced = ids.loadOrCreate()
            assertTrue(SyncInstallationIds.valid(replaced.id))
            assertTrue(replaced.secret != secret, "id and secret are made again together: a new installation")
            // The secret lost with the id kept: the same.
            val kept = replaced.id
            ids.secret = null
            assertTrue(ids.loadOrCreate().id != kept)
        } finally {
            a.close()
        }
    }

    @Test
    fun anInstallationIdThatIsNotAUuidIsRefusedAndTheServerAnswersBadRequest() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val api = SyncApi(server.client())
        val failure = runCatching {
            api.register(server.baseUrl, WireRegisterRequest("dora", "password-123", null, null, null, WireDeviceInfo("D", "desktop", "t", "not-a-uuid")))
        }.exceptionOrNull()
        assertEquals(400, (failure as SyncApiException).status)
        assertEquals("bad_request", failure.code)
    }

    private fun TestDevice.journalOwner(id: String): String? = store.journalQueries.transitionById(id).executeAsList().firstOrNull()?.device_id

    // ---- G. a commit does not hold the sign-in for long ----------------------------------------------------------------------------

    @Test
    fun aSlowLookAtTheTransitionBeforeTheCommitDoesNotHoldTheSignInAndTheNewSignInFinishesTheJob() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server, InMemorySyncInstallationIdStore())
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

            val elapsed = measureTimeMillis { a.signIn(register = false) }

            assertTrue(elapsed < 1_500, "the sign-in did not wait for the slow look ($elapsed ms)")
            release.complete(Unit)
            server.onRequest = null
            running.await()
            // The old work stopped without writing; the new sign-in's resume goes on from the journal and commits once.
            assertIs<E2eeTransitionPhase.Finalized>(a.service.e2ee.resumeTransition() ?: a.phase())
            assertEquals(1, server.transitionCalls.count { it == "commit" })
            assertEquals(E2eeState.Unlocked(1, E2eeMode.Standard), a.state())
        } finally {
            a.close()
        }
    }

    @Test
    fun aCommitThatNeverAnswersHoldsTheLockOnlyForItsBudgetAndTheJournalStaysAtCommittingUntilResumeSettlesIt() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server, transitionTimings = TransitionTimings(lockedRequestMillis = 400, commitLockBudgetMillis = 800))
        try {
            // The server applies the commit, but its answer takes much longer than the lock budget.
            server.onResponse = { label ->
                if (label.startsWith("POST") && label.endsWith("/commit")) {
                    server.onResponse = null
                    Thread.sleep(2_500)
                }
            }
            val running = async(Dispatchers.Default) { a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Standard)) }
            withTimeout(15_000) { while (server.transitionCalls.count { it == "commit" } == 0) delay(10) }
            val elapsed = measureTimeMillis { a.sync() }

            assertTrue(elapsed < 2_500, "a cycle was held for at most the lock budget plus its own work ($elapsed ms)")
            val phase = running.await()
            // Either way the answer is not believed from the one that never came: the server is asked again and says it was committed.
            assertTrue(phase is E2eeTransitionPhase.Finalized || phase is E2eeTransitionPhase.Paused, "$phase")
            a.service.e2ee.resumeTransition()
            withTimeout(10_000) { while (a.openTransitionStage() != null) delay(20) }
            assertEquals(E2eeState.Unlocked(1, E2eeMode.Standard), a.service.e2ee.refresh())
            assertEquals(1, server.transitionCalls.count { it == "commit" }, "committed once")
        } finally {
            a.close()
        }
    }

    // ---- H. checks and writes under the lock ---------------------------------------------------------------------------------------

    @Test
    fun aRowThatIsCommittedOrBeingReconciledIsNeverDiscardedAndOnlyAnOwnedOpenOneIs() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            a.service.e2ee.enable(E2eeMode.Standard)
            server.afterCommit = { server.failE2eeStatusReads = 1_000 }
            assertIs<E2eeTransitionPhase.Paused>(a.service.e2ee.startDisable())
            server.afterCommit = null
            assertEquals("committed", a.openTransitionStage())
            val id = checkNotNull(a.openTransitionId())
            val journal = dev.shinsou.kmp.sync.v3.e2ee.TransitionJournal(a.store, a.service.sessionTokensForTest) { 0L }
            val row = checkNotNull(journal.load(id))
            val binding = SyncBinding(row.serverUrl, row.userId, row.deviceId, a.service.sessionTokensForTest.currentGeneration, a.store.meta(SyncV3Service.META_LOGIN_GENERATION).orEmpty(), id, row.deviceId)
            val everyStage = dev.shinsou.kmp.sync.v3.e2ee.TransitionStage.entries.toSet()

            assertFalse(journal.discard(binding, everyStage - dev.shinsou.kmp.sync.v3.e2ee.TransitionStage.Committed - dev.shinsou.kmp.sync.v3.e2ee.TransitionStage.Rebasing), "not in an allowed stage")
            assertFalse(journal.discard(binding.copy(ownerDeviceId = "someone-else"), everyStage), "not the owner")
            assertFalse(journal.discard(binding.copy(generation = binding.generation + 1), everyStage), "not this sign-in")
            assertNotNull(journal.load(id), "still there")
            server.failE2eeStatusReads = 0
        } finally {
            a.close()
        }
    }
}
