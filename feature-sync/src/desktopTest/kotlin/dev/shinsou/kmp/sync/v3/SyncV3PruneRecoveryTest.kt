package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.crypto.SodiumPrimitives
import dev.shinsou.kmp.sync.v3.e2ee.E2eeMode
import dev.shinsou.kmp.sync.v3.e2ee.E2eeState
import dev.shinsou.kmp.sync.v3.e2ee.E2eeTransitionPhase
import dev.shinsou.kmp.sync.v3.e2ee.E2eeTransitionSummary
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * ADR-0015 §11.13.4 and §11.13.5: a reconciliation that is stopped between its two phases is finished or rolled back before anything
 * else reads the sync tables (H3), a removal does not take a title that has an edit nobody has promoted yet (H2), and the records the
 * user agreed to leave out of a change stay on the device (M10).
 */
class SyncV3PruneRecoveryTest {
    private class StoppedException : RuntimeException("the app was stopped here")

    /** An account of two favourites whose first library record the server has already forgotten (a purged tombstone). */
    private suspend fun accountWithAForgottenRecord(server: FakeSyncServer): Pair<TestDevice, String> {
        val a = syncedAccount(server)
        val forgotten = libraryKeys(server).first()
        server.loseRecord("alice", SyncKinds.LIBRARY, forgotten)
        return a to forgotten
    }

    /** "The app stops" the first time the prune reaches [point] (only once: a later cycle of the same, old, service must not stop again). */
    private fun TestDevice.stopAt(point: PrunePoint) {
        requestedSyncs = true // the app that starts again finishes the job with a sync of its own; the one that stopped asks for none
        var stopped = false
        service.pullerForTest.pruneFault = {
            if (it == point && !stopped) {
                stopped = true
                throw StoppedException()
            }
        }
    }

    private suspend fun TestDevice.untilStageIsClear() = withTimeout(20_000) { while (openTransitionStage() != null) delay(20) }

    private fun TestDevice.isFavorite(hash: String): Boolean =
        repository.currentSnapshot.mangas.any { it.favorite && it.url.contains(hash.substringBefore('/')) }

    // ---- H3: the reconciliation is interrupted ----------------------------------------------------------------------

    @Test
    fun aPruneStoppedAfterItsFirstPhaseIsRolledBackBeforeAnythingReadsTheTablesAndThenDoneAgain() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val (a, forgotten) = accountWithAForgottenRecord(server)
        try {
            a.stopAt(PrunePoint.AfterMark)
            assertIs<E2eeTransitionPhase.Finalized>(a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Standard)))
            // The record is the temporary tombstone, its original is in the prune log, the library is not yet touched.
            assertEquals(true, a.store.loadRecord(SyncKinds.LIBRARY, forgotten)?.state?.deleted?.value)
            assertNotNull(a.store.meta("prune.run"))
            assertEquals(2, a.favorites().size)
            assertEquals("rebasing", a.openTransitionStage())

            a.restart().start()
            a.untilStageIsClear()

            assertNull(a.store.meta("prune.run"))
            assertEquals(1, a.favorites().size, "then the reconciliation was done properly: the server had forgotten it")
            assertNull(a.store.loadRecord(SyncKinds.LIBRARY, forgotten))
            assertEquals(0, a.store.dirtyRecordCount())
            assertEquals(0, server.accountRecords("alice").count { it.key.second == forgotten }, "no removal was pushed")
        } finally {
            a.close()
        }
    }

    @Test
    fun aPruneStoppedAfterItsProjectionIsFinishedForwardAndNothingIsPushed() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val (a, forgotten) = accountWithAForgottenRecord(server)
        try {
            a.stopAt(PrunePoint.AfterProjection)
            assertIs<E2eeTransitionPhase.Finalized>(a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Standard)))
            assertEquals(1, a.favorites().size, "the removal was projected")
            assertNotNull(a.store.meta("prune.run"))

            a.restart().start()
            a.untilStageIsClear()

            assertNull(a.store.meta("prune.run"))
            assertNull(a.store.loadRecord(SyncKinds.LIBRARY, forgotten), "finished forward")
            assertEquals(1, a.favorites().size)
            assertEquals(0, server.accountRecords("alice").count { it.key.second == forgotten })
        } finally {
            a.close()
        }
    }

    @Test
    fun aPruneStoppedInTheMiddleOfItsProjectionEndsInTheSameStateAsOneThatWasNot() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val (a, forgotten) = accountWithAForgottenRecord(server)
        try {
            a.stopAt(PrunePoint.AfterChunk(1))
            assertIs<E2eeTransitionPhase.Finalized>(a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Standard)))

            a.restart().start()
            a.untilStageIsClear()

            assertNull(a.store.meta("prune.run"))
            assertNull(a.store.loadRecord(SyncKinds.LIBRARY, forgotten))
            assertEquals(1, a.favorites().size)
            assertEquals(0, server.accountRecords("alice").count { it.key.second == forgotten })
            assertTrue(a.sync())
            assertEquals(E2eeState.Unlocked(1, E2eeMode.Standard), a.state())
        } finally {
            a.close()
        }
    }

    @Test
    fun aResetAfterAnInterruptedPruneNeverSendsTheTemporaryTombstoneBack() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val (a, forgotten) = accountWithAForgottenRecord(server)
        try {
            a.stopAt(PrunePoint.AfterMark)
            assertIs<E2eeTransitionPhase.Finalized>(a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Standard)))
            server.resetByOtherDevice("alice") // while this device was stopped: the server's data is gone

            a.restart().start()
            assertFalse(a.sync())
            a.confirmDowngrade()
            assertTrue(a.sync())

            val sent = server.accountRecords("alice")[SyncKinds.LIBRARY to forgotten]
            assertNotNull(sent, "the record that the prune had marked is sent again as it was")
            assertTrue(sent.deleted?.value != true, "not as a removal")
            assertEquals(2, a.favorites().size)
            assertEquals(2, libraryKeys(server).size)
        } finally {
            a.close()
        }
    }

    // ---- H2: a title with an edit that nobody promoted yet ----------------------------------------------------------

    @Test
    fun aTitleMovedToAnotherCategoryWhileTheReconciliationRunsIsNotRemovedFromTheLibrary() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val (a, forgotten) = accountWithAForgottenRecord(server)
        try {
            val mangaId = a.repository.currentSnapshot.mangas.first { it.favorite }.id
            // The user moves the title while the reconciliation runs: the edit is observed but not yet in a record.
            a.service.pullerForTest.pruneFault = { point ->
                if (point == PrunePoint.AfterMark) {
                    a.service.pullerForTest.pruneFault = null
                    runBlocking {
                        val category = a.repository.createCategory("Moved")
                        a.repository.setMangaCategories(mangaId, listOf(category.id))
                    }
                }
            }

            assertIs<E2eeTransitionPhase.Finalized>(a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Standard)))

            assertEquals(2, a.favorites().size, "the title is still in the library")
            assertNotNull(a.store.loadRecord(SyncKinds.LIBRARY, forgotten), "its record is back, the removal did not happen")
            assertTrue(a.sync())
            assertNotNull(server.accountRecords("alice")[SyncKinds.LIBRARY to forgotten], "and the move went to the account")
            assertEquals(2, a.favorites().size)
        } finally {
            a.close()
        }
    }

    // ---- M10: the records the user agreed to leave out stay on this device ----------------------------------------------

    private suspend fun accountWithAnOmittedTitle(server: FakeSyncServer): Pair<TestDevice, String> {
        val a = syncedAccount(server)
        a.service.e2ee.enable(E2eeMode.Blinded)
        assertTrue(a.sync())
        val hash = workOf("t0", "x").hash
        server.refuseWorkTitle = "Title 0" // a rule the app does not know: that one record cannot move to standard
        assertIs<E2eeTransitionPhase.NeedsDecision>(a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Standard)))
        val finished = a.service.e2ee.resolveRejections(omit = true)
        assertEquals(E2eeTransitionPhase.Finalized(E2eeTransitionSummary(1, 0, 0)), finished)
        server.refuseWorkTitle = null
        assertEquals(setOf(SyncKinds.LIBRARY to hash), a.localOnly())
        assertFalse(libraryKeys(server).contains(hash))
        return a to hash
    }

    @Test
    fun anOmittedRecordStaysThroughReconciliationsAnEpochChangeAndAnotherChangeUntilTheServerHasItAgain() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val (a, hash) = accountWithAnOmittedTitle(server)
        val b = plainDevice(server, "B", register = false)
        try {
            assertEquals(2, a.favorites().size)
            assertTrue(a.sync())
            assertNotNull(a.store.loadRecord(SyncKinds.LIBRARY, hash))

            server.raiseFloor("alice") // a 410 at the same epoch: everything is pulled again and what the server lacks is dropped
            assertTrue(a.sync())
            assertNotNull(a.store.loadRecord(SyncKinds.LIBRARY, hash), "kept: the user chose to leave it out of the account, not to delete it")
            assertEquals(2, a.favorites().size)
            assertEquals(0, a.store.dirtyRecordCount())

            val recovery = a.service.e2ee.rotate() // another change: its source has no such record either
            assertNotNull(a.store.loadRecord(SyncKinds.LIBRARY, hash))
            assertEquals(setOf(SyncKinds.LIBRARY to hash), a.localOnly())
            assertEquals(2, a.favorites().size)

            // Another device sends the same title: the account has it again, it is an ordinary record from here on.
            unlockWith(b, recovery)
            b.favorite(0)
            assertTrue(b.sync())
            assertTrue(libraryKeys(server).contains(hash))
            assertTrue(a.sync())
            assertTrue(a.localOnly().isEmpty())
        } finally {
            a.close()
            b.close()
        }
    }

    @Test
    fun editingAnOmittedTitleSendsItWholeAndStopsKeepingItBack() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val (a, hash) = accountWithAnOmittedTitle(server)
        try {
            a.favorite(0) // the user removes it from the library: an edit to a record kept only here

            assertTrue(a.sync())

            assertTrue(a.localOnly().isEmpty())
            val sent = server.accountRecords("alice")[SyncKinds.LIBRARY to hash]
            assertNotNull(sent, "sent as a whole, the removal with it")
            assertEquals(true, sent.deleted?.value)
        } finally {
            a.close()
        }
    }

    @Test
    fun aResetSendsTheOmittedTitleWithEverythingElseAndEmptiesTheTable() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val (a, hash) = accountWithAnOmittedTitle(server)
        try {
            a.service.e2ee.resetNow()
            assertTrue(a.localOnly().isEmpty())

            assertTrue(a.sync())

            assertEquals(2, libraryKeys(server).size)
            assertTrue(libraryKeys(server).contains(hash))
            assertEquals("none", server.encryption("alice"))
        } finally {
            a.close()
        }
    }
}
