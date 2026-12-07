package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.crypto.SodiumPrimitives
import dev.shinsou.kmp.sync.v3.e2ee.E2eeMode
import dev.shinsou.kmp.sync.v3.e2ee.E2eePauseReason
import dev.shinsou.kmp.sync.v3.e2ee.E2eeState
import dev.shinsou.kmp.sync.v3.e2ee.E2eeTransitionPhase
import dev.shinsou.kmp.sync.v3.e2ee.E2eeTransitionSummary
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The sixth review round (ADR-0015 §11.13.13): the transition's journal, the consents and the omission ledger that outlive the app,
 * the identity every step is bound to, the reset confirmation, the verdict on a transition the server no longer has, the epoch evidence
 * that is still owed, and the records kept only on this device. Every case looks at the library, the sync records, the keys (active and
 * pending), the journal and what the server holds.
 */
class SyncV3E2eeSixRoundTest {
    private suspend fun TestDevice.untilState(expected: E2eeState) = withTimeout(10_000) { while (state() != expected) delay(20) }

    private suspend fun TestDevice.untilStage(stage: String?) = withTimeout(10_000) { while (openTransitionStage() != stage) delay(20) }

    private suspend fun TestDevice.untilFinalized() = withTimeout(10_000) { while (phase() !is E2eeTransitionPhase.Finalized || openTransitionStage() != null) delay(20) }

    private fun TestDevice.transitionId(): String = journalRows().keys.single()

    // ---- 1. the app is stopped at each stage and started again --------------------------------------------------------

    @Test
    fun aPendingKeyThatNeverGotAJournalRowIsKeptAtStartAndDroppedOnlyWhenTheServersStateIsRead() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            // The app stopped between saving the new key and writing the journal row: the start was never sent.
            a.keyStore().savePending(a.url(), a.userId(), "orphan-id", 1, ByteArray(32) { 7 })
            assertEquals(mapOf("orphan-id" to 1L), a.pendingKeys())

            a.restart().start()

            // At start nothing is judged: the keyring in memory is empty on a cold start (ADR-0015 §11.14.5(b)).
            assertEquals(mapOf("orphan-id" to 1L), a.pendingKeys(), "no pending key is deleted at start")

            a.service.e2ee.refresh() // the authoritative state of the same account: the account is at epoch 0, the key never reached the server
            assertTrue(a.pendingKeys().isEmpty(), "the key of a start that never happened is not kept")
            assertTrue(a.journalRows().isEmpty())
            assertTrue(server.transitions("alice").isEmpty())
        } finally {
            a.close()
        }
    }

    @Test
    fun aStartThatNeverReachedTheServerIsSentAgainWithTheSameIdAfterARestart() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            server.dropNextStart = true // the request is lost on the way
            assertFailsWith<SyncApiException> { a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Standard)) }
            val id = a.transitionId()
            assertEquals("starting", a.openTransitionStage())
            assertTrue(server.transitions("alice").isEmpty())
            assertEquals(setOf(id), a.pendingKeys().keys)

            a.restart().start()

            a.untilFinalized()
            assertEquals(listOf(id), server.transitions("alice").map { it.id }, "the same id, one transition")
            assertEquals(1, server.transitionCalls.count { it == "commit" })
            assertTrue(a.pendingKeys().isEmpty())
            assertEquals(setOf(1L), a.activeEpochs())
            server.assertEncryptedAtRest("alice")
        } finally {
            a.close()
        }
    }

    @Test
    fun aStartTheServerAppliedWhoseAnswerWasLostContinuesWithTheSameIdAfterARestart() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            server.loseNextStartResponse = true
            assertFailsWith<SyncApiException> { a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Standard)) }
            val id = a.transitionId()
            assertEquals(listOf(id), server.transitions("alice").map { it.id })

            a.restart().start()

            a.untilState(E2eeState.Unlocked(1, E2eeMode.Standard))
            assertEquals(1, server.transitions("alice").size)
            assertEquals("e2ee", server.encryption("alice"))
        } finally {
            a.close()
        }
    }

    @Test
    fun aBatchThatWasInFlightWhenTheAppStoppedIsSettledFromTheJournalAndTheCountsAddUp() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = accountWithCorruptFields(server, 2)
        try {
            val phase = a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Standard)) // a rotation: epoch 1 to 2
            assertIs<E2eeTransitionPhase.NeedsDecision>(phase)
            assertEquals(2, phase.report.items.size)
            assertEquals("needs_decision", a.openTransitionStage())

            // The user agrees; the app stops while the upload with the left-out records is on its way, and the server applies it.
            stopAppDuring(server, matches = { it.startsWith("POST") && it.endsWith("/records") }) {
                a.service.e2ee.resolveRejections(omit = true)
            }
            assertEquals(2, a.consentCount(), "the consents are on disk")
            assertTrue(a.omissionRows().any { it.first == "intent" }, "the batch is in the journal as an intent")

            a.restart().start()

            a.untilFinalized()
            // Nobody was asked again; the server holds the staged omissions once.
            assertEquals(E2eeTransitionPhase.Finalized(E2eeTransitionSummary(0, 2, 0)), a.phase())
            assertEquals(E2eeState.Unlocked(2, E2eeMode.Standard), a.state())
            assertEquals(setOf(2L), a.activeEpochs())
            assertTrue(a.pendingKeys().isEmpty())
        } finally {
            a.close()
        }
    }

    @Test
    fun aBatchThatNeverReachedTheServerIsStagedAgainFromTheConsentsWithoutAskingAgain() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = accountWithCorruptFields(server, 2)
        try {
            assertIs<E2eeTransitionPhase.NeedsDecision>(a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Standard)))
            stopAppDuring(server, applied = false, matches = { it.startsWith("POST") && it.endsWith("/records") }) {
                a.service.e2ee.resolveRejections(omit = true)
            }
            assertTrue(a.omissionRows().any { it.first == "intent" }, "the batch never got an answer")

            a.restart().start()

            a.untilFinalized()
            assertEquals(E2eeTransitionPhase.Finalized(E2eeTransitionSummary(0, 2, 0)), a.phase(), "asked once, never again")
            assertEquals(E2eeState.Unlocked(2, E2eeMode.Standard), a.state())
        } finally {
            a.close()
        }
    }

    @Test
    fun aCommitTheServerAppliedIsAdoptedOnceAfterARestartAndTheLedgerIsCorrect() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = accountWithCorruptFields(server, 1)
        try {
            val commitsBefore = server.transitionCalls.count { it == "commit" }
            assertIs<E2eeTransitionPhase.NeedsDecision>(a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Standard)))
            stopAppDuring(server, matches = { it.endsWith("/commit") }) { a.service.e2ee.resolveRejections(omit = true) }
            assertEquals(2L, server.epoch("alice"), "the commit was applied")
            assertEquals(E2eeState.Unlocked(1, E2eeMode.Standard), a.state(), "this device does not know yet")
            assertEquals(1, a.pendingKeys().size)

            a.restart().start()

            a.untilFinalized()
            assertEquals(E2eeState.Unlocked(2, E2eeMode.Standard), a.state())
            assertEquals(commitsBefore + 1, server.transitionCalls.count { it == "commit" }, "committed once")
            assertEquals(E2eeTransitionPhase.Finalized(E2eeTransitionSummary(0, 1, 0)), a.phase())
            assertTrue(a.pendingKeys().isEmpty())
            assertEquals(setOf(2L), a.activeEpochs())
        } finally {
            a.close()
        }
    }

    @Test
    fun aCommitThatNeverReachedTheServerIsSentOnceAfterARestart() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            stopAppDuring(server, applied = false, matches = { it.endsWith("/commit") }) {
                a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Standard))
            }
            assertEquals("none", server.encryption("alice"))
            assertEquals("committing", a.openTransitionStage())

            a.restart().start()

            a.untilState(E2eeState.Unlocked(1, E2eeMode.Standard))
            assertEquals(1, server.transitions("alice").size)
            server.assertEncryptedAtRest("alice")
        } finally {
            a.close()
        }
    }

    @Test
    fun theAppStoppedBeforeTheNewKeyWasPromotedAdoptsItAfterARestart() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            // The commit is answered; the app stops right where the new key would become the active one.
            a.keyValues.beforePut = { key -> if (key == "sync.v3.e2ee.credential.amk" && server.encryption("alice") == "e2ee") throw StoppedException() }
            assertFailsWith<StoppedException> { a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Standard)) }
            a.keyValues.beforePut = null
            assertEquals("e2ee", server.encryption("alice"))
            assertEquals("committed", a.openTransitionStage())
            assertEquals(1, a.pendingKeys().size, "the key is still pending")

            a.restart().start()

            a.untilState(E2eeState.Unlocked(1, E2eeMode.Standard))
            assertTrue(a.pendingKeys().isEmpty())
            assertEquals(setOf(1L), a.activeEpochs())
            assertEquals(1, server.transitionCalls.count { it == "commit" })
        } finally {
            a.close()
        }
    }

    @Test
    fun theAppStoppedRightAfterTheNewKeyWasPromotedFinishesAfterARestart() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            var promotions = 0
            a.keyValues.afterPut = { key ->
                // The first write of the key map after the commit is the promotion (the pending key was written before the commit).
                if (key == "sync.v3.e2ee.credential.amk" && server.encryption("alice") == "e2ee" && ++promotions == 1) throw StoppedException()
            }
            assertFailsWith<StoppedException> { a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Standard)) }
            a.keyValues.afterPut = null
            assertEquals(setOf(1L), a.activeEpochs(), "the key is the active one already")
            assertTrue(a.pendingKeys().isEmpty())
            assertEquals("committed", a.openTransitionStage(), "the rest was not written")
            assertNull(a.store.meta("e2ee_enc"))

            a.restart().start()

            a.untilState(E2eeState.Unlocked(1, E2eeMode.Standard))
            a.untilStage(null)
            assertEquals(setOf(1L), a.activeEpochs())
            assertEquals("e2ee", a.store.meta("e2ee_enc"))
            assertTrue(a.sync())
            server.assertEncryptedAtRest("alice")
        } finally {
            a.close()
        }
    }

    @Test
    fun anAbortWhoseAnswerWasLostIsSentAgainAfterARestartAndTheServerAnswersTheSame() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            server.failStageUploads = 1_000
            assertIs<E2eeTransitionPhase.Paused>(a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Standard)))
            val id = a.transitionId()
            server.failStageUploads = 0
            server.loseResponse = { it.startsWith("DELETE") }

            a.service.e2ee.abortTransition(id) // the answer never comes: the row waits in `aborting`, the phase says so
            assertEquals(E2eeTransitionPhase.Paused(E2eePauseReason.Network), a.phase())
            assertEquals("aborting", a.openTransitionStage())
            assertEquals("aborted", server.transitions("alice").single().state, "the server did abort it")
            server.loseResponse = null

            a.restart().start()

            a.untilStage(null)
            assertTrue(a.pendingKeys().isEmpty())
            assertEquals(E2eeState.Off, a.service.e2ee.refresh())
            assertEquals("none", server.encryption("alice"))
            assertTrue(server.transitionCalls.count { it == "abort" } >= 2, "sent again; the server answers the same")
            assertEquals("aborted", server.transitions("alice").single().state)
        } finally {
            a.close()
        }
    }

    @Test
    fun aFinishedTransitionStillShowsItsResultAfterARestartUntilItIsDismissed() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            assertIs<E2eeTransitionPhase.Finalized>(a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Standard)))
            assertEquals(1, a.journalRows().size)
            assertEquals(null, a.openTransitionStage(), "finished: no longer an open row")

            a.restart().start()

            assertIs<E2eeTransitionPhase.Finalized>(a.phase())
            assertEquals(1, a.journalRows().size)
            a.service.e2ee.dismissTransitionResult()
            assertEquals(E2eeTransitionPhase.Idle, a.phase())
            assertTrue(a.journalRows().isEmpty())
        } finally {
            a.close()
        }
    }

    // ---- helpers for the cases above -------------------------------------------------------------------------------

    private class StoppedException : RuntimeException("the app was stopped here")

    /** An encrypted (standard) account whose first [count] library records have a field nobody can open; a change to a new epoch asks about them. */
    private suspend fun accountWithCorruptFields(server: FakeSyncServer, count: Int): TestDevice {
        val a = syncedAccount(server)
        a.service.e2ee.enable(E2eeMode.Standard)
        assertTrue(a.sync())
        val ids = server.accountRecords("alice").keys.filter { it.first == SyncKinds.LIBRARY }
        assertTrue(ids.size >= count)
        ids.take(count).forEach { id ->
            server.tamperField("alice", id.first, id.second, server.accountRecords("alice").getValue(id).fields.keys.first())
        }
        return a
    }
}
