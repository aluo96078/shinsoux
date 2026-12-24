package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.crypto.SodiumPrimitives
import dev.shinsou.kmp.crypto.e2ee.Base64Url
import dev.shinsou.kmp.crypto.e2ee.Keyring
import dev.shinsou.kmp.sync.v3.e2ee.E2eeAbortReason
import dev.shinsou.kmp.sync.v3.e2ee.E2eeMode
import dev.shinsou.kmp.sync.v3.e2ee.E2eeResetConfirmationStaleException
import dev.shinsou.kmp.sync.v3.e2ee.E2eeState
import dev.shinsou.kmp.sync.v3.e2ee.E2eeTransitionPhase
import dev.shinsou.kmp.sync.v3.e2ee.ReauthRequiredException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * ADR-0015 §11.13.6 to §11.13.9: what a transition does to the keys when the account moved on (H4), the reset the user confirmed
 * (H5), a transition the server no longer has, thirty days later or after a reset (M9), the epoch evidence that is still owed (M11),
 * and the records that stay only on this device (M10).
 */
class SyncV3E2eeSettleTest {
    /** A transition whose commit the server applied and whose answer never came: paused on the network, the row in `committing`. */
    private suspend fun lostCommit(server: FakeSyncServer, a: TestDevice, start: suspend () -> E2eeTransitionPhase?): E2eeTransitionPhase.Paused {
        server.loseNextCommitResponse = true
        server.afterCommit = { server.transitionDown = true }
        val phase = start()
        server.afterCommit = null
        server.transitionDown = false
        assertEquals("committing", a.openTransitionStage())
        return assertIs(phase)
    }

    // ---- H4: the account moved on while an old answer was on its way ------------------------------------------------

    @Test
    fun aLateCommittedAnswerForAnOldChangeToNoneNeverTouchesTheKeyOfTheNewerEpoch() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        val b = plainDevice(server, "B", register = false)
        try {
            a.service.e2ee.enable(E2eeMode.Standard)
            assertTrue(a.sync())
            lostCommit(server, a) { a.service.e2ee.startDisable() } // the server is at none, epoch 2
            val oldChange = a.openTransitionId()!!
            assertEquals("none", server.encryption("alice"))
            // Another device turns encryption on again (epoch 3); this one unlocks it before the old answer is read.
            assertTrue(b.sync())
            val recovery = b.service.e2ee.enable(E2eeMode.Standard)
            unlockWith(a, recovery)
            assertEquals(E2eeState.Unlocked(3, E2eeMode.Standard), a.state())
            val seen = mutableListOf<E2eeState>()
            val watch = launch(Dispatchers.Default) { a.service.e2ee.state.collect { seen += it } }

            // The state read that unlocked epoch 3 already settled the old change (ADR-0015 §11.14.2(b)): it is Superseded there, before anything
            // reconciles; resuming finds nothing open.
            val phase = a.service.e2ee.resumeTransition()

            watch.cancel()
            assertNull(phase)
            assertEquals(E2eeTransitionPhase.Aborted(E2eeAbortReason.Superseded), a.phase())
            assertEquals(E2eeState.Unlocked(3, E2eeMode.Standard), a.state())
            assertEquals(setOf(3L), a.activeEpochs(), "the key of epoch 3 is still there")
            assertFalse(seen.any { it == E2eeState.Off }, "no state of the old change was published")
            assertTrue(a.pendingKeys().isEmpty())
            assertEquals("done", a.journalRows().getValue(oldChange))
            assertTrue(a.sync())
            server.assertEncryptedAtRest("alice")
        } finally {
            a.close()
            b.close()
        }
    }

    // ---- H5: the reset the user confirmed -------------------------------------------------------------------------

    @Test
    fun aResetRetriedAfterReauthenticationSendsTheConfirmedEpochAndDeletesNothingWhenTheAccountMovedOn() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        val b = plainDevice(server, "B", register = false)
        try {
            a.service.e2ee.enable(E2eeMode.Standard)
            a.service.e2ee.rotate()
            val recovery = a.service.e2ee.rotate()
            assertEquals(3L, server.epoch("alice"))
            assertTrue(a.sync())
            unlockWith(b, recovery)
            val confirmation = a.service.e2ee.prepareReset()
            assertEquals(3L, confirmation.fromEpoch)
            val records = server.accountRecords("alice").size

            server.requireReauth = true
            assertFailsWith<ReauthRequiredException> { a.service.e2ee.reset(confirmation) }
            server.requireReauth = false
            b.service.e2ee.rotate() // epoch 4 while the user was re-authenticating

            assertFailsWith<E2eeResetConfirmationStaleException> { a.service.e2ee.reset(confirmation) }

            assertEquals(listOf(3L, 3L), server.resetRequests, "both attempts said what the user confirmed")
            assertEquals(4L, server.epoch("alice"))
            assertEquals(records, server.accountRecords("alice").size, "nothing was deleted")
            assertTrue(a.state() is E2eeState.Locked, "the state was read again: the user confirms what is there now")
            // A new confirmation is for the new epoch.
            assertEquals(4L, a.service.e2ee.prepareReset().fromEpoch)
        } finally {
            a.close()
            b.close()
        }
    }

    @Test
    fun aResetWhoseAnswerWasLostIsPressedAgainWithTheSameEpochAndTheServerAnswersWithTheSavedResult() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            a.service.e2ee.enable(E2eeMode.Standard)
            val confirmation = a.service.e2ee.prepareReset()
            server.loseResponse = { it.endsWith("/reset") }
            assertFailsWith<SyncApiException> { a.service.e2ee.reset(confirmation) }
            assertEquals(E2eeState.Unknown, a.state())
            assertEquals("none", server.encryption("alice"))
            server.loseResponse = null
            server.requireReauth = true // a repeat of a reset that went through is not asked to re-authenticate

            a.service.e2ee.reset(confirmation)

            assertEquals(listOf(1L, 1L), server.resetRequests)
            assertEquals(2L, server.epoch("alice"))
            assertEquals(E2eeState.Off, a.state())
            assertFalse(a.hasAnyKey())
            assertEquals(2, a.favorites().size, "the library on the device is not touched")
        } finally {
            a.close()
        }
    }

    @Test
    fun aResetConfirmationDoesNotSurviveAnotherSignInAndSendsNothing() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            a.service.e2ee.enable(E2eeMode.Standard)
            val confirmation = a.service.e2ee.prepareReset()
            a.signIn(register = false) // the same account signs in again: another sign-in

            assertFailsWith<E2eeResetConfirmationStaleException> { a.service.e2ee.reset(confirmation) }

            assertTrue(server.resetRequests.isEmpty())
            assertEquals("e2ee", server.encryption("alice"))
        } finally {
            a.close()
        }
    }

    // ---- M9, 30 days later: the server no longer has the transition ------------------------------------------------

    @Test
    fun aCommittedChangeWhoseObjectWasPurgedIsAdoptedWhenTheUserGivesUpOnIt() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            lostCommit(server, a) { a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Standard)) }
            val id = a.openTransitionId()!!
            server.purgeClosedTransitions("alice")

            a.service.e2ee.abortTransition(id)

            assertEquals(E2eeState.Unlocked(1, E2eeMode.Standard), a.state(), "adopted, not thrown away with its key")
            assertIs<E2eeTransitionPhase.Finalized>(a.phase())
            assertTrue(a.pendingKeys().isEmpty())
            assertEquals(setOf(1L), a.activeEpochs())
            assertEquals("done", a.journalRows().values.single())
            assertTrue(a.sync())
            server.assertEncryptedAtRest("alice")
        } finally {
            a.close()
        }
    }

    @Test
    fun aChangeToNoneWhoseObjectWasPurgedIsAdoptedWhenTheServerSaysItWasNotAReset() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            a.service.e2ee.enable(E2eeMode.Standard)
            lostCommit(server, a) { a.service.e2ee.startDisable() }
            val id = a.openTransitionId()!!
            server.purgeClosedTransitions("alice")

            a.service.e2ee.abortTransition(id)

            assertEquals(E2eeState.Off, a.state())
            assertIs<E2eeTransitionPhase.Finalized>(a.phase())
            assertTrue(a.activeEpochs().isEmpty())
            assertEquals(2, a.favorites().size)
        } finally {
            a.close()
        }
    }

    @Test
    fun aChangeToNoneWhoseObjectWasPurgedAndWhoseServerDoesNotSayLastResetEpochIsDroppedAndTheEpochIsLeftUnverified() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            a.service.e2ee.enable(E2eeMode.Standard)
            lostCommit(server, a) { a.service.e2ee.startDisable() }
            val id = a.openTransitionId()!!
            server.purgeClosedTransitions("alice")
            server.omitLastResetEpoch = true

            a.service.e2ee.abortTransition(id)

            assertTrue(a.journalRows().values.all { it == "done" }, "dropped: there is no key to protect")
            assertNull(a.openTransitionStage())
            assertEquals(E2eeTransitionPhase.Aborted(E2eeAbortReason.ClosedElsewhere), a.phase())
            assertTrue(a.sync())
            assertNotNull(a.store.unverified(), "a reset cannot be ruled out")
            assertEquals("1", a.store.meta("e2ee_applied_epoch"), "the applied epoch did not move")
            assertTrue(a.service.e2ee.epochChangeUnverified.value)
        } finally {
            a.close()
        }
    }

    @Test
    fun aResumeThatFindsNoTransitionAdoptsWhenTheCheckMatchesAndDropsWhenItDoesNot() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            lostCommit(server, a) { a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Standard)) }
            server.purgeClosedTransitions("alice")
            assertIs<E2eeTransitionPhase.Finalized>(a.service.e2ee.resumeTransition(), "the check is the new key's: adopted")
            assertEquals(E2eeState.Unlocked(1, E2eeMode.Standard), a.state())

            // The same, but the account's keyring at that epoch is not made from this device's new key.
            val server2 = FakeSyncServer()
            val c = syncedAccount(server2)
            try {
                lostCommit(server2, c) { c.service.e2ee.startTransition(c.service.e2ee.prepareTransition(E2eeMode.Standard)) }
                server2.purgeClosedTransitions("alice")
                server2.replaceKeyring("alice", Keyring(epoch = 1, mode = "e2ee", check = Base64Url.encode(ByteArray(16) { 5 }), wraps = emptyList()))

                val phase = c.service.e2ee.resumeTransition()

                assertIs<E2eeTransitionPhase.Aborted>(phase)
                assertTrue(c.pendingKeys().isEmpty(), "dropped, nothing adopted")
                assertTrue(c.activeEpochs().isEmpty())
                assertTrue(c.service.e2ee.refresh() is E2eeState.Locked, "no key for the account's epoch here")
            } finally {
                c.close()
            }
        } finally {
            a.close()
        }
    }

    @Test
    fun aCommitThirtyDaysAgoIsAcceptedWhenTheNewKeyIsAlreadyTheActiveOneHere() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            lostCommit(server, a) { a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Standard)) }
            val id = a.pendingKeys().keys.single()
            // The key was unlocked here by other means (the recovery key): active at the epoch, no pending key any more.
            val pending = a.keyStore().loadPending(a.url(), a.userId(), id)!!
            a.keyStore().save(a.url(), a.userId(), 1, pending.amk)
            a.keyStore().discardPending(a.url(), a.userId(), id)
            server.purgeClosedTransitions("alice")

            assertIs<E2eeTransitionPhase.Finalized>(a.service.e2ee.resumeTransition())

            assertEquals(E2eeState.Unlocked(1, E2eeMode.Standard), a.state())
            assertEquals(setOf(1L), a.activeEpochs())
        } finally {
            a.close()
        }
    }

    // ---- a device that was offline over several epochs and a reset ------------------------------------------------

    @Test
    fun aDeviceThatMissedACommitAResetAndALaterSetupReconcilesAsAResetAndResendsItsLibrary() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        val b = plainDevice(server, "B", register = false)
        try {
            a.service.e2ee.enable(E2eeMode.Standard)
            val recovery2 = a.service.e2ee.rotate()
            assertTrue(a.sync()) // applied epoch 2; now offline
            unlockWith(b, recovery2)
            b.service.e2ee.rotate() // epoch 3
            server.resetByOtherDevice("alice") // epoch 4, none
            b.confirmDowngrade()
            val recovery5 = b.service.e2ee.enable(E2eeMode.Standard) // epoch 5, empty
            assertEquals(5L, server.epoch("alice"))

            unlockWith(a, recovery5)
            assertTrue(a.sync())

            assertEquals(2, libraryKeys(server).size, "the library came back to the account")
            assertEquals(2, a.favorites().size)
            assertEquals("5", a.store.meta("e2ee_applied_epoch"))
            assertNull(a.store.unverified())
            assertEquals(setOf(5L), a.activeEpochs())
        } finally {
            a.close()
            b.close()
        }
    }

    @Test
    fun aCommitOfMineThatTheResetDeletedIsSupersededNotAdoptedAndTheKeysOfLaterEpochsAreNeverDeleted() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        val b = plainDevice(server, "B", register = false)
        try {
            a.service.e2ee.enable(E2eeMode.Standard) // epoch 1
            lostCommit(server, a) { a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Standard)) } // epoch 2 applied
            assertEquals(2L, server.epoch("alice"))
            server.resetByOtherDevice("alice") // epoch 3: the transition object is gone
            assertTrue(b.sync())
            val recovery = b.service.e2ee.enable(E2eeMode.Standard) // epoch 4

            a.restart().start()
            withTimeout(10_000) { while (a.openTransitionStage() != null || a.state() !is E2eeState.Locked) delay(20) }

            assertEquals(E2eeTransitionPhase.Aborted(E2eeAbortReason.Superseded), a.phase())
            assertTrue(a.pendingKeys().isEmpty(), "the new key of the superseded change is dropped")
            assertEquals(4L, (a.state() as E2eeState.Locked).epoch)
            unlockWith(a, recovery)
            assertTrue(a.sync())
            assertEquals(setOf(4L), a.activeEpochs())
            assertEquals(2, libraryKeys(server).size, "the library was sent again (a reset)")
        } finally {
            a.close()
            b.close()
        }
    }

    @Test
    fun aChangeStillStagingWhenAResetDeletedItIsDroppedWithoutBeingAdopted() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            server.failStageUploads = 1_000
            assertIs<E2eeTransitionPhase.Paused>(a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Standard)))
            server.failStageUploads = 0
            server.resetByOtherDevice("alice") // epoch 1, none, lastResetEpoch 1: the transition and its staging area are gone

            val phase = a.service.e2ee.resumeTransition()

            assertEquals(E2eeTransitionPhase.Aborted(E2eeAbortReason.AccountChanged), phase)
            assertTrue(a.pendingKeys().isEmpty())
            assertTrue(a.journalRows().isEmpty())
            assertTrue(a.sync())
            assertEquals(2, libraryKeys(server).size, "a reset: everything is sent again")
        } finally {
            a.close()
        }
    }

    // ---- M11: epoch evidence that is still owed -------------------------------------------------------------------------

    /** B is a plain device that holds the account's library; A turns encryption on while the server does not say `lastResetEpoch`. */
    private suspend fun undecided(server: FakeSyncServer, a: TestDevice, b: TestDevice) {
        assertTrue(b.sync())
        server.omitLastResetEpoch = true
        val recovery = a.service.e2ee.enable(E2eeMode.Standard)
        unlockWith(b, recovery)
        assertTrue(b.sync())
    }

    @Test
    fun withoutLastResetEpochNothingIsPrunedOrResentTheWarningSurvivesARestartAndTheEvidenceDecidesLater() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        val b = plainDevice(server, "B", register = false)
        try {
            assertTrue(b.sync())
            assertEquals(2, b.favorites().size)
            undecided(server, a, b)

            assertNotNull(b.store.unverified(), "no evidence either way: owed")
            assertEquals(null, b.store.meta("e2ee_applied_epoch"), "the applied epoch did not move")
            assertTrue(b.service.e2ee.epochChangeUnverified.value)
            b.restart().start()
            assertTrue(b.service.e2ee.epochChangeUnverified.value, "still shown after a restart")

            // A 410 for a cursor that is too old, the epoch the same: nothing is pruned while it is undecided.
            server.loseRecord("alice", SyncKinds.LIBRARY, libraryKeys(server).first())
            server.raiseFloor("alice")
            assertTrue(b.sync())
            assertEquals(2, b.favorites().size)
            assertEquals(0, b.store.dirtyRecordCount(), "nothing was marked unsent")

            // The server starts to say: no reset in between (a commit): the pruning happens now.
            server.omitLastResetEpoch = false
            assertTrue(b.sync())
            assertNull(b.store.unverified())
            assertFalse(b.service.e2ee.epochChangeUnverified.value)
            assertEquals("1", b.store.meta("e2ee_applied_epoch"))
            assertEquals(1, b.favorites().size, "what the server forgot is gone: it was a commit")
        } finally {
            a.close()
            b.close()
        }
    }

    @Test
    fun evidenceThatAResetHappenedWhileItWasUndecidedSendsTheWholeLibraryAgain() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        val b = plainDevice(server, "B", register = false)
        try {
            assertTrue(b.sync())
            undecided(server, a, b)
            assertNotNull(b.store.unverified())

            server.omitLastResetEpoch = false
            server.resetByOtherDevice("alice") // the server now says: a reset, after the last epoch this device decided

            assertFalse(b.sync())
            b.confirmDowngrade()
            assertTrue(b.sync())

            assertNull(b.store.unverified())
            assertFalse(b.service.e2ee.epochChangeUnverified.value)
            assertEquals(2, b.favorites().size, "the library on the device is not touched")
            assertEquals(2, libraryKeys(server).size, "and all of it went back to the account")
            assertEquals("2", b.store.meta("e2ee_applied_epoch"))
        } finally {
            a.close()
            b.close()
        }
    }
}
