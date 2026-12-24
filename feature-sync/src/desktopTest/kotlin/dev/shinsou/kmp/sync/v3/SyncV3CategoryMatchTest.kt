package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.crypto.SodiumPrimitives
import dev.shinsou.kmp.domain.model.Category
import dev.shinsou.kmp.sync.v3.e2ee.E2eeMode
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** A device that signs in with categories of its own takes the account's category of the same name for them, instead of adding a second one. */
class SyncV3CategoryMatchTest {
    private fun TestDevice.names() = repository.currentSnapshot.categories.filter { it.id != Category.Default.id }.map { it.name }.sorted()

    private fun TestDevice.idOf(name: String) = repository.currentSnapshot.categories.single { it.name == name }.id

    private fun FakeSyncServer.liveCategories() =
        accountRecords("alice").filter { (key, state) -> key.first == SyncKinds.CATEGORY && key.second != "default" && state.deleted?.value != true }

    private suspend fun TestDevice.addTitle(remoteId: String, category: Long): Long {
        val manga = repository.upsertManga(fixtures.manga(remoteId, remoteId))
        if (!manga.favorite) repository.toggleMangaFavorite(manga.id)
        repository.setMangaCategories(manga.id, setOf(category))
        return manga.id
    }

    private fun TestDevice.titlesIn(name: String): Set<String> {
        val snapshot = repository.currentSnapshot
        val members = snapshot.mangaCategories.filter { it.categoryId == idOf(name) }.map { it.mangaId }
        return snapshot.mangas.filter { it.id in members }.mapTo(HashSet()) { it.title }
    }

    private suspend fun rounds(a: TestDevice, b: TestDevice) = repeat(3) {
        assertTrue(b.sync(), b.service.state.value.lastError.orEmpty())
        assertTrue(a.sync(), a.service.state.value.lastError.orEmpty())
    }

    @Test
    fun signingOutAndInAgainDoesNotAddTheCategoriesASecondTime() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = TestDevice(server, "A")
        val b = TestDevice(server, "B")
        try {
            a.signIn(register = true)
            a.addTitle("t1", a.repository.createCategory("Shelf").id)
            assertTrue(a.sync())
            b.signIn()
            rounds(a, b)
            repeat(2) {
                b.service.logout()
                b.signIn()
                rounds(a, b)
            }
            assertEquals(listOf("Shelf"), a.names())
            assertEquals(listOf("Shelf"), b.names())
            assertEquals(1, server.liveCategories().size)
            assertEquals(setOf("t1"), a.titlesIn("Shelf"))
            assertEquals(setOf("t1"), b.titlesIn("Shelf"))
        } finally {
            a.close()
            b.close()
        }
    }

    @Test
    fun aNewDeviceWithACategoryOfTheSameNameJoinsTheAccountsOne() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = TestDevice(server, "A")
        val b = TestDevice(server, "B")
        try {
            a.signIn(register = true)
            a.repository.createCategory("First")
            a.addTitle("t1", a.repository.createCategory("Shelf").id)
            assertTrue(a.sync())
            val key = assertNotNull(a.store.categoryUuid(a.idOf("Shelf")))
            b.addTitle("t2", b.repository.createCategory("shelf").id)
            b.repository.createCategory("Only here")
            b.signIn()
            rounds(a, b)
            assertEquals(key, b.store.categoryUuid(b.idOf("Shelf")), "one entity on the account")
            assertEquals(listOf("First", "Only here", "Shelf"), a.names())
            assertEquals(a.names(), b.names())
            assertEquals(setOf("t1", "t2"), a.titlesIn("Shelf"), "a title only the new device had goes up under the account's category")
            assertEquals(setOf("t1", "t2"), b.titlesIn("Shelf"))
        } finally {
            a.close()
            b.close()
        }
    }

    @Test
    fun nothingIsNamedBeforeTheFirstDownloadWorked() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = TestDevice(server, "A")
        val b = TestDevice(server, "B")
        try {
            a.signIn(register = true)
            a.repository.createCategory("Shelf")
            assertTrue(a.sync())
            val local = b.repository.createCategory("Shelf")
            b.signIn()
            server.failNextFullPullWith = 503
            assertFalse(b.sync(), "the first download failed")
            assertEquals(null, b.store.categoryUuid(local.id), "and the category waits for the next one")
            rounds(a, b)
            assertEquals(listOf("Shelf"), a.names())
            assertEquals(listOf("Shelf"), b.names())
        } finally {
            a.close()
            b.close()
        }
    }

    @Test
    fun anEncryptedAccountIsMatchedOnceItIsUnlocked() = listOf(E2eeMode.Standard, E2eeMode.Blinded).forEach { mode ->
        runBlocking<Unit> {
            SodiumPrimitives.initialize()
            val server = FakeSyncServer()
            val a = TestDevice(server, "A")
            val b = TestDevice(server, "B")
            try {
                a.signIn(register = true)
                a.addTitle("t1", a.repository.createCategory("Shelf").id)
                assertTrue(a.sync())
                val recovery = a.service.e2ee.enable(mode)
                assertTrue(a.sync())
                b.repository.createCategory("Shelf")
                b.signIn()
                assertFalse(b.sync(), "locked")
                server.failNextFullPullWith = 503
                b.service.e2ee.unlockWithRecoveryKey(recovery)
                b.sync()
                rounds(a, b)
                assertEquals(listOf("Shelf"), a.names(), "$mode")
                assertEquals(listOf("Shelf"), b.names(), "$mode")
                assertEquals(setOf("t1"), b.titlesIn("Shelf"))
                // Under blinded names the default category cannot be told apart here, so it is counted with it.
                assertEquals(if (mode == E2eeMode.Blinded) 2 else 1, server.liveCategories().size, "$mode")
            } finally {
                a.close()
                b.close()
            }
        }
    }

    @Test
    fun categoriesTheAccountHoldsTwiceStayTwoAndDoNotGrow() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = TestDevice(server, "A")
        val b = TestDevice(server, "B")
        try {
            a.signIn(register = true)
            b.signIn()
            assertTrue(a.sync())
            assertTrue(b.sync())
            // Both signed in, both offline: two entities, as before.
            a.repository.createCategory("Shelf")
            b.repository.createCategory("Shelf")
            assertTrue(a.sync())
            rounds(a, b)
            assertEquals(listOf("Shelf", "Shelf"), a.names())
            b.service.logout()
            b.signIn()
            rounds(a, b)
            assertEquals(listOf("Shelf", "Shelf"), a.names())
            assertEquals(listOf("Shelf", "Shelf"), b.names())
            val bound = b.repository.currentSnapshot.categories.filter { it.name == "Shelf" }.map { b.store.categoryUuid(it.id) }
            assertNotEquals(bound[0], bound[1])
        } finally {
            a.close()
            b.close()
        }
    }

    @Test
    fun aCategoryDeletedAndMadeAgainIsANewOne() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = TestDevice(server, "A")
        try {
            a.signIn(register = true)
            val old = a.repository.createCategory("Shelf")
            assertTrue(a.sync())
            val key = assertNotNull(a.store.categoryUuid(old.id))
            a.repository.deleteCategory(old.id)
            a.repository.createCategory("Shelf")
            assertTrue(a.sync())
            assertNotEquals(key, assertNotNull(a.store.categoryUuid(a.idOf("Shelf"))), "a removed record is not matched")
            assertEquals(1, server.liveCategories().size)
        } finally {
            a.close()
        }
    }

    /** A server from before the pull cursors that collected tombstones refuses the rest of a long download, so the account is never read to its end. */
    @Test
    fun aCategoryWaitsWhileTheAccountCannotBeReadToItsEnd() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = TestDevice(server, "A")
        val b = TestDevice(server, "B")
        try {
            a.signIn(register = true)
            repeat(6) { a.addTitle("t$it", Category.Default.id) }
            assertTrue(a.sync())
            a.repository.createCategory("Shelf") // past the first page
            assertTrue(a.sync())
            val local = b.repository.createCategory("Shelf")
            val mine = b.addTitle("mine", local.id)
            b.signIn()
            server.pageLimit = 3
            server.legacyFullPull = true
            server.legacyFloorServer = true
            server.pullCursorsEnabled = false
            server.raiseFloor("alice")

            assertFalse(b.sync(), "the server refused part of the account")
            assertEquals(null, b.store.categoryUuid(local.id), "no key is made for a category the unread part may hold")
            assertEquals(1, server.liveCategories().size)
            val sent = server.accountRecords("alice").entries.filter { it.key.first == SyncKinds.LIBRARY }.map { it.value }.filter { "categoryIds" !in it.fields }
            assertEquals(1, sent.size, "the title itself goes up, without saying which categories it is in")
            assertEquals(setOf("mine"), b.titlesIn("Shelf"))
            assertEquals(setOf("categoryIds"), b.store.dirtyFor(SyncKinds.LIBRARY, mangaRef(mine)).mapTo(HashSet()) { it.field }, "that waits")

            // The server is upgraded: the account is read whole, and what waited goes up.
            server.legacyFullPull = false
            server.legacyFloorServer = false
            server.pullCursorsEnabled = true
            server.pageLimit = Int.MAX_VALUE
            rounds(a, b)
            assertEquals(listOf("Shelf"), a.names())
            assertEquals(listOf("Shelf"), b.names())
            assertEquals(1, server.liveCategories().size)
            assertEquals(setOf("mine"), a.titlesIn("Shelf"))
            assertEquals(setOf("mine"), b.titlesIn("Shelf"))
            assertEquals(0, b.store.dirtyFor(SyncKinds.LIBRARY, mangaRef(mine)).size)
        } finally {
            a.close()
            b.close()
        }
    }

    @Test
    fun aRemovedCategoryIsNotMatchedByADeviceThatSignsInWithItsName() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = TestDevice(server, "A")
        val b = TestDevice(server, "B")
        try {
            a.signIn(register = true)
            val old = a.repository.createCategory("Shelf")
            assertTrue(a.sync())
            val key = assertNotNull(a.store.categoryUuid(old.id))
            a.repository.deleteCategory(old.id)
            assertTrue(a.sync())
            b.addTitle("t2", b.repository.createCategory("Shelf").id)
            b.signIn()
            rounds(a, b)
            assertNotEquals(key, b.store.categoryUuid(b.idOf("Shelf")))
            assertEquals(listOf("Shelf"), a.names())
            assertEquals(setOf("t2"), a.titlesIn("Shelf"))
        } finally {
            a.close()
            b.close()
        }
    }
}
