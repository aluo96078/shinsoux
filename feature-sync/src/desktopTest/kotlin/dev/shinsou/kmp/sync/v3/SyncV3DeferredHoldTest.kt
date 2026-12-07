package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.crypto.SodiumPrimitives
import dev.shinsou.kmp.sync.v3.e2ee.E2eeMode
import dev.shinsou.kmp.sync.v3.e2ee.SyncCipher
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** ADR-0015 §11.16.4 and §11.16.8: a deferred reconciliation holds what it could not confirm for one round, and nothing for good. */
class SyncV3DeferredHoldTest {
    private class Scenario(val server: FakeSyncServer, val a: TestDevice, val recovery: String, val heldKey: String, val unidentifiedWire: String)

    /**
     * A blinded account with three favourites. The server lost the record of the third (another device deleted it and the tombstone was collected), and the
     * `ident` of the second no longer opens (a live record this device cannot identify): a reconciliation of the commit cannot tell, so it is deferred.
     */
    private suspend fun scenario(): Scenario {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = TestDevice(server, "A")
        repeat(4) { t ->
            val manga = a.repository.upsertManga(a.fixtures.manga("t$t", "Title $t", favorite = false))
            a.repository.upsertChapters(a.fixtures.chapters(manga.id, "t$t", listOf("u1")))
        }
        a.signIn(register = true)
        repeat(3) { a.favorite(it) }
        check(a.sync())
        val recovery = a.service.e2ee.enable(E2eeMode.Blinded)
        check(a.sync())
        val keys = server.accountRecords("alice").keys.filter { it.first == SyncKinds.LIBRARY }.map { it.second }
        val local = a.store.recordKeys(SyncKinds.LIBRARY)
        // Which wire key is which local record: the device remembers the pairs it sent.
        val wireOf = local.associateWith { checkNotNull(a.store.remoteKey(SyncKinds.LIBRARY, it)).remoteKey }
        val unidentifiable = local[1]
        val lost = local[2]
        server.tamperField("alice", SyncKinds.LIBRARY, wireOf.getValue(unidentifiable), SyncCipher.IDENT_FIELD)
        server.purgeRecord("alice", SyncKinds.LIBRARY, wireOf.getValue(lost))
        a.store.clearRemoteKeys()
        assertTrue(keys.size >= 3)
        a.oweReconciliation(ReconcileReason.Commit)
        return Scenario(server, a, recovery, lost, wireOf.getValue(unidentifiable))
    }

    @Test
    fun aDeferredReconcileHoldsUnseenRecordsWithoutProjectingOrPushingThem() = runBlocking<Unit> {
        val s = scenario()
        try {
            val favourites = s.a.favorites()
            val pushes = s.server.pushBodies.size

            s.a.sync()

            assertNotNull(s.a.store.meta(META_DEFERRED))
            assertEquals(1, s.a.store.unconfirmedCount(), "the record the server did not send is held")
            assertTrue(s.a.store.isUnconfirmed(SyncKinds.LIBRARY, s.heldKey))
            assertEquals(1, s.a.service.state.value.unconfirmedCount)
            assertEquals(favourites, s.a.favorites(), "nothing was removed")
            assertEquals(pushes, s.server.pushBodies.size, "and nothing was uploaded for it")
            assertTrue(s.a.store.localOnlyKeys().none { it.second == s.heldKey }, "it is not kept for good either")
        } finally {
            s.a.close()
        }
    }

    @Test
    fun anUnappliedHeldRecordIsNotProjected() = runBlocking<Unit> {
        val s = scenario()
        try {
            s.a.sync()
            val record = checkNotNull(s.a.store.loadRecord(SyncKinds.LIBRARY, s.heldKey))
            s.a.store.saveRecord(record.copy(unapplied = true))

            s.a.service.pullerForTest.applyUnapplied(force = true)

            val after = checkNotNull(s.a.store.loadRecord(SyncKinds.LIBRARY, s.heldKey))
            assertTrue(after.unapplied, "it stays unapplied")
            assertEquals("unconfirmed", after.pendingReason)
        } finally {
            s.a.close()
        }
    }

    @Test
    fun aHeldRecordTheServerSendsIsReleasedAndProjected() = runBlocking<Unit> {
        val s = scenario()
        try {
            s.a.sync()
            assertEquals(1, s.a.store.unconfirmedCount())
            // Another device that has the title too writes it: the server has the record again, and the next pull confirms it here.
            val b = TestDevice(s.server, "B")
            try {
                repeat(4) { t ->
                    val manga = b.repository.upsertManga(b.fixtures.manga("t$t", "Title $t", favorite = false))
                    b.repository.upsertChapters(b.fixtures.chapters(manga.id, "t$t", listOf("u1")))
                }
                b.signIn()
                b.service.e2ee.refresh()
                unlockWith(b, s.recovery)
                b.repository.toggleMangaFavorite(titleOf(b, s.heldKey))
                assertTrue(b.sync())
            } finally {
                b.close()
            }

            assertTrue(s.a.sync())

            assertEquals(0, s.a.store.unconfirmedCount(), "the server's copy confirmed it")
        } finally {
            s.a.close()
        }
    }

    @Test
    fun editingAHeldRecordReleasesItAndPushesOnlyTheEdit() = runBlocking<Unit> {
        val s = scenario()
        try {
            s.a.sync()
            val category = s.a.repository.createCategory("Held")
            s.a.repository.setMangaCategories(titleOf(s.a, s.heldKey), listOf(category.id))
            val before = libraryRecordFieldNames(s.server)

            assertTrue(s.a.sync())

            assertFalse(s.a.store.isUnconfirmed(SyncKinds.LIBRARY, s.heldKey), "an edit un-holds it")
            val added = libraryRecordFieldNames(s.server) - before
            assertEquals(1, added.size, "its record is on the server again")
            assertTrue("addedAt" !in added.single(), "only the changed fields were sent: ${added.single()}")
        } finally {
            s.a.close()
        }
    }

    /** The title whose library record is [key] (the work hash). */
    private fun titleOf(device: TestDevice, key: String): Long {
        val index = (0..3).first { WorkKey(1, TestSourceKey.packageId, TestSourceKey.sourceId, "t$it").hash == key }
        return device.repository.currentSnapshot.mangas.first { it.title == "Title $index" }.id
    }

    private fun libraryRecordFieldNames(server: FakeSyncServer): List<Set<String>> =
        server.accountRecords("alice").filterKeys { it.first == SyncKinds.LIBRARY }.values.map { it.fields.keys }

    @Test
    fun theNextCompleteReconcilePrunesHeldRecordsTheServerNoLongerHas() = runBlocking<Unit> {
        val s = scenario()
        try {
            val before = s.a.favorites().size
            s.a.sync()
            assertEquals(1, s.a.store.unconfirmedCount())
            // The record nobody can identify is gone from the server too: the next round is not deferred.
            s.server.purgeRecord("alice", SyncKinds.LIBRARY, s.unidentifiedWire)

            assertTrue(s.a.service.e2ee.retryReconcile())

            assertEquals(0, s.a.store.unconfirmedCount())
            assertNull(s.a.store.meta(META_DEFERRED))
            assertEquals(before - 2, s.a.favorites().size, "both records the server no longer has are pruned")
        } finally {
            s.a.close()
        }
    }

    @Test
    fun aCommittedTransitionFinishesWhileDeferredAndTheNextTransitionCanStart() = runBlocking<Unit> {
        val s = scenario()
        try {
            s.a.sync()
            assertNotNull(s.a.store.meta(META_DEFERRED))
            assertTrue(s.a.journalRows().values.none { it == "rebasing" })

            s.a.service.e2ee.rotate()

            assertTrue(s.a.journalRows().values.none { it == "rebasing" })
        } finally {
            s.a.close()
        }
    }

    @Test
    fun aDeferredReconcileWaitsForItsRetryTimeButRunsAtOnceOnANewEpoch() = runBlocking<Unit> {
        val s = scenario()
        try {
            s.a.sync()
            val first = checkNotNull(deferral(s.a))
            assertEquals(1, first.attempts)
            s.server.pullRequests.clear()

            s.a.sync()
            assertTrue(s.server.pullRequests.none { it == "since=0 pull=-" }, "it waits: ${s.server.pullRequests}")

            // The retry time passes (15 minutes): it runs again, and the next wait doubles.
            s.a.clockOffsetMillis = 16 * 60_000L
            s.a.sync()
            assertEquals(2, checkNotNull(deferral(s.a)).attempts)
            assertTrue(s.server.pullRequests.any { it == "since=0 pull=-" })

            // A new epoch of the account (this device's own commit) ends the wait at once.
            s.a.clockOffsetMillis = 0
            s.server.pullRequests.clear()
            s.a.service.e2ee.rotate()
            assertTrue(s.server.pullRequests.any { it == "since=0 pull=-" }, "an own commit runs it now: ${s.server.pullRequests}")
        } finally {
            s.a.close()
        }
    }

    private fun deferral(a: TestDevice): Deferral? =
        a.store.meta(META_DEFERRED)?.let { dev.shinsou.kmp.sync.v3.SyncWireJson.decodeFromString(Deferral.serializer(), it) }

    @Test
    fun migrationMovesDeferredLocalOnlyRowsToUnconfirmed() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            val key = a.store.recordKeys(SyncKinds.LIBRARY).first()
            a.store.addLocalOnly(LocalOnlyEntry(SyncKinds.LIBRARY, key, "t", 3, "deferred", 1234))
            val other = a.store.recordKeys(SyncKinds.LIBRARY).last()
            a.store.addLocalOnly(LocalOnlyEntry(SyncKinds.LIBRARY, other, "t", 3, "omitted", 1234))

            UnconfirmedMigration.apply(a.driver)

            assertTrue(a.store.isUnconfirmed(SyncKinds.LIBRARY, key))
            assertFalse(a.store.isLocalOnly(SyncKinds.LIBRARY, key), "removed from the ones kept for good")
            assertTrue(a.store.isLocalOnly(SyncKinds.LIBRARY, other), "what was kept for another reason stays")
        } finally {
            a.close()
        }
    }

    @Test
    fun theSettingsShowTheHeldCountAndRetryRunsTheReconcileNow() = runBlocking<Unit> {
        val s = scenario()
        try {
            s.a.sync()
            assertEquals(1, s.a.service.state.value.unconfirmedCount)
            assertNotNull(s.a.service.state.value.reconcileDeferred)
            s.server.pullRequests.clear()

            // "重新核對": it runs now, without waiting for the retry time; still deferred (nothing changed), the count is recomputed.
            s.a.service.e2ee.retryReconcile()
            s.a.sync()

            assertTrue(s.server.pullRequests.any { it == "since=0 pull=-" })
            assertEquals(2, checkNotNull(deferral(s.a)).attempts)
            assertEquals(1, s.a.service.state.value.unconfirmedCount)
        } finally {
            s.a.close()
        }
    }
}
