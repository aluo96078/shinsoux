package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.crypto.SodiumPrimitives
import dev.shinsou.kmp.data.AppSnapshot
import dev.shinsou.kmp.data.AppSnapshotJson
import dev.shinsou.kmp.sync.v3.e2ee.E2eeMode
import dev.shinsou.kmp.sync.v3.e2ee.E2eeTransitionPhase
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.util.concurrent.CountDownLatch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * ADR-0015 §11.14.4 and §11.14.12 D: the library's snapshot and the sync tables are two stores. A projection writes an intent, then the
 * library (with a marker), waits for it to reach the disk, and only then commits `setApplied`; a restart finishes forward what the disk shows.
 * These tests open a real persisted library (the snapshot JSON in a file and, in C3 mode, the hot rows in SQLite) and kill the app at every
 * point, without `closePersistence`, then start again from what is on disk.
 */
class SyncV3SnapshotDurabilityTest {
    private class StoppedException : RuntimeException("the app was stopped here")

    private val points = listOf("AfterIntent", "AfterPublish(not written)", "AfterPublish(written)", "AfterFlush", "AfterCommit")

    /** A server holding [titles] favourites (device B), and device A with a real persisted library, signed in and not yet synced. */
    private suspend fun accountForA(server: FakeSyncServer, persistence: TestLibraryPersistence, titles: Int = 3): Pair<TestDevice, TestDevice> {
        val b = plainDevice(server, "B", titles = titles)
        repeat(titles) { b.favorite(it) }
        check(b.sync())
        val a = TestDevice(server, "A", libraryPersistence = persistence)
        a.signIn(register = false)
        return a to b
    }

    private fun TestDevice.libraryHashes(): Set<String> =
        repository.currentSnapshot.mangas.filter { it.favorite }.mapNotNull { identity.workOf(it)?.recordKey }.toSet()

    /** Live library records that the sync tables call projected. */
    private fun TestDevice.appliedLibraryRecords(): Set<String> =
        store.liveRecords(SyncKinds.LIBRARY).filterNot { it.unapplied }.map { it.key }.toSet()

    private fun TestDevice.intentRows(): Int = store.journalQueries.applyIntents { _, _, _, _, _ -> 1 }.executeAsList().size

    /** The invariant a restart must give: nothing is called projected that the library on disk does not have. */
    private fun TestDevice.assertProjectionAndLibraryAgree(case: String) {
        val applied = appliedLibraryRecords()
        val library = libraryHashes()
        assertTrue(library.containsAll(applied), "$case: applied $applied but the library has $library")
    }

    private fun TestDevice.stopAt(point: String, stopped: java.util.concurrent.atomic.AtomicBoolean = java.util.concurrent.atomic.AtomicBoolean(false)) {
        service.pullerForTest.applyFault = { at ->
            val name = when (at) {
                is ApplyPoint.AfterIntent -> "AfterIntent"
                is ApplyPoint.AfterPublish -> if (point.startsWith("AfterPublish")) point else "AfterPublish"
                is ApplyPoint.AfterFlush -> "AfterFlush"
                is ApplyPoint.AfterCommit -> "AfterCommit"
            }
            if (at.chunkNumber() == 1 && name == point && stopped.compareAndSet(false, true)) {
                if (point == "AfterPublish(written)") {
                    // The background writer is given the time to put that revision on the disk before the app dies.
                    runBlocking { withTimeout(10_000) { while (libraryPersistenceSaved() != repository.currentSnapshot.revision) delay(5) } }
                }
                throw StoppedException()
            }
        }
    }

    private fun ApplyPoint.chunkNumber(): Int = when (this) {
        is ApplyPoint.AfterIntent -> n
        is ApplyPoint.AfterPublish -> n
        is ApplyPoint.AfterFlush -> n
        is ApplyPoint.AfterCommit -> n
    }

    private var currentPersistence: TestLibraryPersistence? = null
    private fun libraryPersistenceSaved(): Long? = currentPersistence?.snapshotFile?.saved?.lastOrNull()

    // ---- 1. an ordinary projection, killed at every point -------------------------------------------------------------------------

    private fun projectionKilledAt(point: String, hot: Boolean) = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val persistence = TestLibraryPersistence(hot = hot).also { currentPersistence = it }
        val (a, b) = accountForA(server, persistence)
        val case = "$point/${if (hot) "C3" else "whole JSON"}"
        try {
            if (point == "AfterPublish(not written)") persistence.snapshotFile.hold = CountDownLatch(1)
            a.stopAt(point)
            assertFalse(a.sync(), "$case: the cycle stopped")

            a.crashAndReopen().start()
            currentPersistence = persistence

            a.assertProjectionAndLibraryAgree(case)
            when (point) {
                "AfterPublish(written)", "AfterFlush", "AfterCommit" ->
                    assertEquals(3, a.libraryHashes().size, "$case: the projection had reached the disk, so it is there after the start")
                else -> assertEquals(0, a.libraryHashes().size, "$case: it had not reached the disk, so the records are projected again")
            }
            assertTrue(a.sync(), case)
            assertEquals(3, a.libraryHashes().size, case)
            assertEquals(0, a.store.unappliedCount(), "$case: everything is projected in the end")
            assertEquals(0, a.intentRows(), "$case: no intent is left once a cycle ran")
            a.assertProjectionAndLibraryAgree("$case, later")
        } finally {
            a.close()
            b.close()
        }
    }

    @Test
    fun aProjectionKilledAtEachPointEndsConsistentInC3Mode() {
        points.forEach { projectionKilledAt(it, hot = true) }
    }

    @Test
    fun aProjectionKilledAtEachPointEndsConsistentWithTheWholeJsonWrittenEveryTime() {
        points.forEach { projectionKilledAt(it, hot = false) }
    }

    // ---- 2. a prune, killed at every point ------------------------------------------------------------------------------------------

    private fun pruneKilledAt(point: String, hot: Boolean) = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val persistence = TestLibraryPersistence(hot = hot).also { currentPersistence = it }
        val (a, b) = accountForA(server, persistence)
        val case = "prune $point/${if (hot) "C3" else "whole JSON"}"
        try {
            assertTrue(a.sync())
            assertEquals(3, a.libraryHashes().size)
            // The server forgot one title (a purged tombstone); an obligation of the same epoch is owed, so this device prunes what it lost.
            val forgotten = libraryKeys(server).first()
            server.loseRecord("alice", SyncKinds.LIBRARY, forgotten)
            a.oweReconciliation(ReconcileReason.None)
            if (point == "AfterPublish(not written)") persistence.snapshotFile.hold = CountDownLatch(1)
            a.stopAt(point)
            assertFalse(a.sync(), "$case: the cycle stopped")

            a.crashAndReopen().start()
            currentPersistence = persistence
            a.assertProjectionAndLibraryAgree(case)
            assertTrue(a.sync(), case)
            assertEquals(0, a.intentRows(), "$case: no intent is left once a cycle ran")

            assertEquals(2, a.libraryHashes().size, "$case: the removal is in the end the same whatever the point")
            assertNull(a.store.loadRecord(SyncKinds.LIBRARY, forgotten), case)
            assertNull(a.store.meta("prune.run"), case)
            assertNull(a.reconciliationDue(), case)
            assertEquals(0, a.store.dirtyRecordCount(), "$case: nothing was pushed for the removal")
            assertEquals(0, server.accountRecords("alice").count { it.key.second == forgotten }, case)
        } finally {
            a.close()
            b.close()
        }
    }

    @Test
    fun aPruneKilledAtEachPointOfItsProjectionEndsTheSameInC3Mode() {
        points.forEach { pruneKilledAt(it, hot = true) }
    }

    @Test
    fun aPruneKilledAtEachPointOfItsProjectionEndsTheSameWithTheWholeJson() {
        points.forEach { pruneKilledAt(it, hot = false) }
    }

    // ---- 4. the disk refuses the library ------------------------------------------------------------------------------------------------

    @Test
    fun aLibraryThatCannotBeFlushedFailsTheCycleAndKeepsTheIntentsUntilTheNextFlushSucceeds() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val persistence = TestLibraryPersistence()
        val (a, b) = accountForA(server, persistence)
        try {
            persistence.snapshotFile.failSaves = true

            assertFalse(a.sync(), "the flush failed: the cycle fails")
            assertTrue(a.intentRows() > 0, "the intents are kept")
            assertTrue(a.appliedLibraryRecords().isEmpty(), "setApplied never got ahead of the disk")

            persistence.snapshotFile.failSaves = false
            assertTrue(a.sync())

            assertEquals(0, a.intentRows())
            assertEquals(3, a.libraryHashes().size)
            assertEquals(0, a.store.unappliedCount())
        } finally {
            a.close()
            b.close()
        }
    }

    // ---- 5. a local edit while the projection runs -----------------------------------------------------------------------------------------

    @Test
    fun aLocalEditDuringTheProjectionMakesItRecomputeAndTheMarkerIsOnlyInTheSnapshotThatWon() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val persistence = TestLibraryPersistence()
        val (a, b) = accountForA(server, persistence)
        try {
            var edited = false
            a.service.pullerForTest.applyFault = { at ->
                if (at is ApplyPoint.AfterIntent && !edited) {
                    edited = true
                    // The user edits between the intent and the publication: the compare-and-swap loses and the chunk is computed again.
                    runBlocking { a.repository.createCategory("While projecting") }
                }
            }

            assertTrue(a.sync())
            a.service.pullerForTest.applyFault = null

            assertTrue(edited)
            assertEquals(3, a.libraryHashes().size)
            assertTrue(a.repository.currentSnapshot.categories.any { it.name == "While projecting" }, "the edit was not overwritten")
            a.repository.flushPersistence()
            val onDisk = AppSnapshotJson.format.decodeFromString(AppSnapshot.serializer(), File(persistence.directoryForTest(), "shinsou-state.json").readText())
            val markers = onDisk.contentAuthorityProjectionMarkers.filter { it.startsWith(SYNC_APPLY_MARKER_PREFIX) }
            assertEquals(1, markers.size, "one marker, the latest")
            assertEquals(0, a.intentRows())
        } finally {
            a.close()
            b.close()
        }
    }

    // ---- 6. the second phase of a prune and what happened since --------------------------------------------------------------------------------

    @Test
    fun theSecondPhaseKeepsAProjectedTombstoneWithAnEditMadeSinceAndRollsBackOneThatWasNotProjected() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            val keys = a.store.recordKeys(SyncKinds.LIBRARY)
            val (projected, notProjected) = keys.first() to keys.last()
            val log = PruneLog(a.store) { }
            val records = listOf(projected, notProjected).map { checkNotNull(a.store.loadRecord(SyncKinds.LIBRARY, it)) }
            val run = PruneRun("run", a.url(), a.userId(), 0, "none", 0L)
            log.begin(run, records.mapIndexed { index, record -> record to "1700000000${index}00:0:devPrune" }, emptyList())
            // The first one was projected (the library follows the removal) and then edited by the user; the second never was.
            a.store.setApplied(SyncKinds.LIBRARY, projected, null)
            val tombstone = checkNotNull(a.store.loadRecord(SyncKinds.LIBRARY, projected))
            a.store.saveRecord(
                tombstone.copy(
                    state = tombstone.state.copy(
                        fields = mapOf("addedAt" to LwwMerge.LocalField(JsonPrimitive(7), "1700000009999:0:devUser", dirty = true)),
                    ),
                ),
            )

            log.finish("run")

            val kept = checkNotNull(a.store.loadRecord(SyncKinds.LIBRARY, projected))
            assertEquals(true, kept.state.deleted?.value, "the projected removal stays (the library already shows it)")
            assertTrue(kept.state.hasDirty(), "with the edit made since, which goes out with the next push")
            val rolledBack = checkNotNull(a.store.loadRecord(SyncKinds.LIBRARY, notProjected))
            assertTrue(rolledBack.unapplied, "the one that was not projected is the original again, projected later")
            assertEquals(false, rolledBack.state.deleted?.value)
        } finally {
            a.close()
        }
    }

    // ---- 8. signing out with intents left ---------------------------------------------------------------------------------------------------

    @Test
    fun signingOutWithIntentsLeftFinishesThemFirstAndThenClearsTheTable() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val persistence = TestLibraryPersistence().also { currentPersistence = it }
        val (a, b) = accountForA(server, persistence)
        try {
            a.stopAt("AfterFlush")
            assertFalse(a.sync())
            assertTrue(a.intentRows() > 0, "the library reached the disk, the SQLite part did not commit")

            a.service.logout()

            assertEquals(0, a.intentRows(), "finished, then cleared with the rest")
            assertEquals(3, a.libraryHashes().size, "the library on the device stays")
        } finally {
            a.close()
            b.close()
        }
    }

    @Test
    fun signingOutWhenTheLibraryCannotBeFlushedStillClearsTheAccountsTables() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val persistence = TestLibraryPersistence().also { currentPersistence = it }
        val (a, b) = accountForA(server, persistence)
        try {
            persistence.snapshotFile.failSaves = true
            assertFalse(a.sync())
            assertTrue(a.intentRows() > 0)

            a.service.logout()

            assertEquals(0, a.intentRows(), "the tables of the account being removed are cleared even so")
            assertNull(a.store.meta(SyncV3Service.META_USER_ID))
        } finally {
            persistence.snapshotFile.failSaves = false
            a.close()
            b.close()
        }
    }

    // ---- 7. a reconciliation after an encryption change on a real library ------------------------------------------------------------------------

    @Test
    fun anInterruptedReconciliationAfterAChangeOnARealLibraryEndsWithTheRemovalAndTheRowFinished() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val persistence = TestLibraryPersistence().also { currentPersistence = it }
        val a = TestDevice(server, "A", libraryPersistence = persistence)
        try {
            repeat(3) { t ->
                val manga = a.repository.upsertManga(a.fixtures.manga("t$t", "Title $t", favorite = false))
                a.repository.upsertChapters(a.fixtures.chapters(manga.id, "t$t", listOf("u1")))
            }
            a.signIn(register = true)
            repeat(3) { a.favorite(it) }
            assertTrue(a.sync())
            server.loseRecord("alice", SyncKinds.LIBRARY, libraryKeys(server).first())
            a.stopAt("AfterPublish(written)")
            currentPersistence = persistence
            a.service.pullerForTest.pruneFault = null

            val phase = a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Standard))
            assertIs<E2eeTransitionPhase.Finalized>(phase)
            assertNotNull(a.reconciliationDue(), "the prune did not finish")

            a.requestedSyncs = true // the app that starts again finishes it with a sync of its own
            a.crashAndReopen().start()
            withTimeout(20_000) { while (a.openTransitionStage() != null) delay(20) }

            assertNull(a.reconciliationDue())
            assertNull(a.store.meta("prune.run"))
            assertEquals(2, a.libraryHashes().size)
            a.assertProjectionAndLibraryAgree("after the change")
        } finally {
            a.close()
        }
    }
}
