package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.crypto.SodiumPrimitives
import dev.shinsou.kmp.sync.v3.e2ee.MAX_SPLIT_REQUESTS
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * ADR-0015 §11.14 items 8 and 10: what an ordinary push does with a batch the server refuses as a whole, with descriptors it would refuse, and
 * with answers whose keys were cleaned; and a category that a title was just put into is not removed under that association.
 */
class SyncV3PushLocatingTest {
    private suspend fun TestDevice.seedMany(prefix: String, count: Int): List<String> =
        (0 until count).map { i -> workOf("$prefix$i", "Title $prefix$i").also(::seedLibrary).hash }

    @Test
    fun theAnswerIsReadByPositionNotByTheKeyItEchoes() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer().also { it.mangleResultKeys = true }
        val a = plainDevice(server)
        try {
            val hashes = a.seedMany("m", 5)

            assertTrue(a.sync())

            assertEquals(0, a.store.dirtyRecordCount(), "every record was settled by its place in the answer")
            hashes.forEach { assertNull(a.store.loadRecord(SyncKinds.LIBRARY, it)?.rejectReason, "not parked as 'no_result'") }
            assertEquals(5, libraryKeys(server).count { it in hashes })
        } finally {
            a.close()
        }
    }

    @Test
    fun aDescriptorTheServersRulesRefuseIsParkedAtOnceAndTheRestOfTheBatchGoesOut() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = plainDevice(server)
        try {
            val good = a.seedMany("g", 3)
            val bad = workOf("long", "x".repeat(600)).also(a::seedLibrary).hash
            val pushes = server.pushCount

            assertTrue(a.sync())

            assertEquals("invalid_work", a.store.loadRecord(SyncKinds.LIBRARY, bad)?.rejectReason)
            assertEquals(3, libraryKeys(server).count { it in good })
            assertTrue(server.pushCount - pushes <= 2, "no request was spent finding it: ${server.pushCount - pushes}")
        } finally {
            a.close()
        }
    }

    @Test
    fun aBatchRefusedAsAWholeIsBisectedUntilTheCulpritIsAloneAndOnlyItIsParked() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = plainDevice(server)
        try {
            val hashes = a.seedMany("b", 60)
            val culprit = hashes[17]
            server.refusePushOfKeys = setOf(culprit)

            assertTrue(a.sync())

            assertEquals("invalid_record", a.store.loadRecord(SyncKinds.LIBRARY, culprit)?.rejectReason)
            assertEquals(59, libraryKeys(server).count { it in hashes })
            assertTrue(a.store.pushDeferred().isEmpty(), "everything was located within the budget")
            assertNotNull(a.store.loadRecord(SyncKinds.LIBRARY, culprit), "the record itself is kept")
        } finally {
            a.close()
        }
    }

    @Test
    fun culpritsThatOutnumberTheBudgetAreDeferredAndEveryLaterCycleGoesForwardWithoutParkingAnInnocentRecord() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = plainDevice(server)
        try {
            val hashes = a.seedMany("c", 200)
            val culprits = hashes.filterIndexed { index, _ -> index % 3 == 0 }.toSet()
            server.refusePushOfKeys = culprits
            var cycles = 0
            var seenDeferred = false
            while (cycles < 12) {
                cycles++
                val before = server.pushCount
                a.sync()
                assertTrue(server.pushCount - before <= 2 * (MAX_SPLIT_REQUESTS + 2) + 4, "bounded per cycle: ${server.pushCount - before}")
                if (a.store.pushDeferred().isNotEmpty()) seenDeferred = true
                if (a.store.pushableRecords(10, System.currentTimeMillis(), { null }).isEmpty() && a.store.pushDeferred().isEmpty()) break
            }

            assertTrue(seenDeferred, "the budget did run out at some point")
            assertTrue(cycles < 12, "converged after $cycles cycles")
            val parked = hashes.filter { a.store.loadRecord(SyncKinds.LIBRARY, it)?.rejectReason != null }.toSet()
            assertEquals(culprits, parked, "exactly the culprits are parked")
            assertEquals(hashes.size - culprits.size, libraryKeys(server).count { it in hashes })
        } finally {
            a.close()
        }
    }

    // ---- item 8: a category a title was just put into ---------------------------------------------------------------------

    private suspend fun accountWithACategoryTheServerForgot(server: FakeSyncServer): Triple<TestDevice, Long, Long> {
        val a = syncedAccount(server)
        val category = a.repository.createCategory("Reading")
        val first = a.repository.currentSnapshot.mangas.first { it.favorite }.id
        val second = a.repository.currentSnapshot.mangas.last { it.favorite }.id
        a.repository.setMangaCategories(first, listOf(category.id))
        assertTrue(a.sync())
        server.purgeRecord("alice", SyncKinds.CATEGORY, checkNotNull(a.store.categoryUuid(category.id)))
        return Triple(a, category.id, second)
    }

    @Test
    fun aCategoryTheServerForgotButAnotherTitleWasJustPutIntoIsKeptAndGoesOutAgainWithThatLink() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val (a, categoryId, second) = accountWithACategoryTheServerForgot(server)
        try {
            val uuid = checkNotNull(a.store.categoryUuid(categoryId))
            // The user moves another title into it; the edit is not pushed yet when the reconciliation prunes.
            a.repository.setMangaCategories(second, listOf(categoryId))
            a.oweReconciliation(ReconcileReason.None)

            assertTrue(a.sync())

            assertTrue(a.repository.currentSnapshot.categories.any { it.id == categoryId }, "the category was not removed")
            assertTrue(a.repository.currentSnapshot.mangaCategories.any { it.mangaId == second && it.categoryId == categoryId }, "nor the new link")
            assertNotNull(server.accountRecords("alice")[SyncKinds.CATEGORY to uuid], "it went out again")
        } finally {
            a.close()
        }
    }

    @Test
    fun withoutANewLinkTheForgottenCategoryIsPrunedAsBefore() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val (a, categoryId, _) = accountWithACategoryTheServerForgot(server)
        try {
            a.oweReconciliation(ReconcileReason.None)

            assertTrue(a.sync())

            assertTrue(a.repository.currentSnapshot.categories.none { it.id == categoryId }, "removed: the server forgot it and nothing new refers to it")
        } finally {
            a.close()
        }
    }
}
