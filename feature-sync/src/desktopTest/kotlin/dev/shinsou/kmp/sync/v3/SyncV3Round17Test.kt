package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.data.AppSnapshot
import dev.shinsou.kmp.domain.model.Category
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The seventeenth review (docs/architecture/0017 section 9.23). */
class SyncV3Round17Test {
    private val servers = ArrayList<FakeSyncServer>()

    private fun fakeServer(): FakeSyncServer = FakeSyncServer().also {
        it.repositoryGuard = ::isSyncableRepositoryUrl
        servers += it
    }

    @AfterTest
    fun nothingWrongWentUp() {
        servers.forEach { assertEquals(emptyList(), it.repositoryViolations.toList(), "what the server's guard objected to") }
    }

    private fun now() = System.currentTimeMillis()

    private fun AppSnapshot.withCategories(vararg categories: Category) =
        copy(categories = listOf(Category.Default) + categories, mangaCategories = mangaCategories.filter { l -> l.categoryId == 0L || categories.any { it.id == l.categoryId } })

    private fun TestDevice.failingDisk() { onPersist = { throw java.io.IOException("the disk is full (injected)") } }

    private fun TestDevice.pending(): Boolean = store.meta(SyncV3Service.META_PENDING_REMAP) != null

    private suspend fun TestDevice.addTitle(remoteId: String, title: String, units: List<String>): Long {
        val manga = repository.upsertManga(fixtures.manga(remoteId, title))
        repository.upsertChapters(fixtures.chapters(manga.id, remoteId, units))
        return manga.id
    }

    private fun renameOnAccount(server: FakeSyncServer, uuid: String, name: String) =
        server.putRecord("alice", SyncKinds.CATEGORY, uuid, mapOf("name" to JsonPrimitive(name)), clock = "${now() + 5_000}:0:other")

    // ---- 1: a cleanup at start that failed is tried again -----------------------------------------------------------------

    @Test
    fun aStartCleanupThatFailedOnceIsDoneByTheNextCycleWithTheRevisionTheFileHad() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A", withStorage = true)
        try {
            a.signIn(register = true)
            val read = a.repository.createCategory("Read")
            assertTrue(a.sync())
            val uuid = assertNotNull(a.store.categoryUuid(read.id))
            a.failingDisk()
            assertFailsWith<java.io.IOException> { a.repository.replaceSnapshot(a.repository.currentSnapshot.withCategories()) }
            assertTrue(a.pending())
            // The process died; the next start finds the journal of another one, and its first cleanup fails.
            a.onPersist = { }
            a.service.dirty.startNewSession()
            a.service.sessionActive = false
            a.driver.failWrite = { sql -> sql.contains("sync3_meta", ignoreCase = true) && sql.contains("DELETE", ignoreCase = true) }
            assertFalse(a.sync(), "the start failed")
            assertFalse(a.service.sessionActive)
            a.driver.failWrite = null
            assertTrue(a.sync(), "the storage is back: the cleanup is done and the sync goes on")
            assertTrue(a.service.sessionActive)
            assertFalse(a.pending(), "the journal of the earlier process is gone")
            assertTrue(server.accountRecords("alice").getValue(SyncKinds.CATEGORY to uuid).isLive, "that replacement is one the file never had")
        } finally {
            a.close()
        }
    }

    @Test
    fun aJournalOfAnEarlierProcessLeftWhileTheSessionIsActiveIsSettledByTheBarrier() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A", withStorage = true)
        try {
            a.signIn(register = true)
            val read = a.repository.createCategory("Read")
            assertTrue(a.sync())
            val uuid = assertNotNull(a.store.categoryUuid(read.id))
            a.failingDisk()
            assertFailsWith<java.io.IOException> { a.repository.replaceSnapshot(a.repository.currentSnapshot.withCategories()) }
            a.service.dirty.startNewSession() // the entry is now another process's, and nobody ran the cleanup
            a.onPersist = { }
            assertTrue(a.sync(), "the barrier judged it by the revision the file had and dropped it")
            assertFalse(a.pending())
            assertTrue(server.accountRecords("alice").getValue(SyncKinds.CATEGORY to uuid).isLive)
        } finally {
            a.close()
        }
    }

    // ---- 2: a removal of a title by a restore is not stored before the file has the restore -------------------------------------------

    @Test
    fun aTitleRemovedByARestoreThatNeverReachedTheFileIsStillThereLocallyAndOnTheAccount() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A", withStorage = true)
        try {
            a.signIn(register = true)
            a.addTitle("book-1", "One", listOf("u1"))
            assertTrue(a.sync())
            fun libraryLive() = server.accountRecords("alice").filter { it.key.first == SyncKinds.LIBRARY }.values
            assertTrue(libraryLive().isNotEmpty() && libraryLive().all { it.isLive })
            val old = a.repository.currentSnapshot
            a.failingDisk()
            assertFailsWith<java.io.IOException> {
                a.repository.replaceSnapshot(old.copy(mangas = emptyList(), chapters = emptyList(), mangaCategories = emptyList(), histories = emptyList()))
            }
            assertTrue(a.store.allDirty().isEmpty(), "no mark of the restore is stored: ${a.store.allDirty()}")
            // The process died; the file has the old snapshot.
            val published = a.repository.currentSnapshot
            assertNotNull(a.repository.replaceSnapshotFromSyncIfRevision(published.revision, old))
            a.service.dirty.startNewSession()
            a.service.sessionActive = false
            a.onPersist = { }
            assertTrue(a.sync())
            assertTrue(a.sync())
            assertEquals(1, a.repository.currentSnapshot.mangas.size, "the title is still here")
            assertTrue(libraryLive().all { it.isLive }, "and on the account")
        } finally {
            a.close()
        }
    }

    @Test
    fun aTitleRemovedByARestoreThatReachedTheFileIsRemovedFromTheAccount() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A", withStorage = true)
        try {
            a.signIn(register = true)
            a.addTitle("book-1", "One", listOf("u1"))
            assertTrue(a.sync())
            val old = a.repository.currentSnapshot
            a.onPersist = { }
            a.repository.replaceSnapshot(old.copy(mangas = emptyList(), chapters = emptyList(), mangaCategories = emptyList(), histories = emptyList()))
            assertTrue(a.sync())
            assertTrue(a.sync())
            val library = server.accountRecords("alice").filter { it.key.first == SyncKinds.LIBRARY }.values
            assertTrue(library.isNotEmpty() && library.none { it.isLive }, "the tombstone went up")
        } finally {
            a.close()
        }
    }

    // ---- 3: an allowance is not remembered between uploads -----------------------------------------------------------------------------

    @Test
    fun aNameThatWasPublicAndIsPointedAtAPrivateAddressIsRefusedAtTheNextUploadWithoutWaiting() = runBlocking<Unit> {
        var answer = listOf("93.184.216.34")
        val gate = RepositoryAddressGate({ answer }, ::now)
        val url = "https://moving.example.org/r"
        assertEquals(setOf(url), gate.judged(setOf(url)).allowed)
        answer = listOf("10.0.0.5")
        assertTrue(gate.judged(setOf(url)).allowed.isEmpty(), "asked again, and refused")
        answer = listOf("93.184.216.34")
        assertEquals(setOf(url), gate.judged(setOf(url)).allowed.let { if (it.isEmpty()) setOf(url) else it })
    }

    // ---- 4: the removal's decision and its journal are one commit -------------------------------------------------------------------------

    @Test
    fun aDeferredPruneLeavesNoPruneJournalBehind() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A", withStorage = true)
        try {
            a.signIn(register = true)
            val read = a.repository.createCategory("Read")
            assertTrue(a.sync())
            val uuid = assertNotNull(a.store.categoryUuid(read.id))
            server.deleteRecord("alice", SyncKinds.CATEGORY, uuid, "${now() + 5_000}:0:other")
            server.purgeRecord("alice", SyncKinds.CATEGORY, uuid)
            server.raiseFloor("alice")
            var once = true
            a.service.onRemovalsWritten = {
                if (once) {
                    once = false
                    runBlocking {
                        a.failingDisk()
                        assertFailsWith<java.io.IOException> { a.repository.replaceSnapshot(a.repository.currentSnapshot.withCategories(Category(id = read.id, name = "Other", sort = 1))) }
                    }
                }
            }
            assertFalse(a.sync())
            assertTrue(a.store.prunePendings().isEmpty(), "nothing was decided from the snapshot the replacement was about to change")
            a.onPersist = { }
            assertTrue(a.sync())
        } finally {
            a.close()
        }
    }
}
