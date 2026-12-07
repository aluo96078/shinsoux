package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.data.AppSnapshot
import dev.shinsou.kmp.domain.model.Category
import dev.shinsou.kmp.domain.model.ExtensionRepo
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

/** The repository intents of a replacement wait for the file too (docs/architecture/0017 section 9.23). */
class SyncV3Round18Test {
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

    private val repoUrl = "https://plugins.example.org/repo"

    private fun withR() = AppSnapshot(extensionRepositories = listOf(ExtensionRepo(baseUrl = repoUrl, name = "R", signingKeyFingerprint = "ab12")))

    private fun liveRepositories(server: FakeSyncServer) =
        server.accountRecords("alice").filter { it.key.first == SyncKinds.REPOSITORY && it.value.isLive }.keys.map { it.second }

    @Test
    fun aRepositoryRemovedByARestoreThatNeverReachedTheFileIsNotRemovedFromTheAccount() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A", initial = withR(), withStorage = true)
        try {
            a.signIn(register = true)
            assertTrue(a.sync())
            assertEquals(listOf(repoUrl), liveRepositories(server))
            val old = a.repository.currentSnapshot
            val before = a.store.repoIntent(repoUrl)
            a.failingDisk()
            assertFailsWith<java.io.IOException> { a.repository.replaceSnapshot(old.copy(extensionRepositories = emptyList())) }
            assertEquals(before, a.store.repoIntent(repoUrl), "the intent is as it was: the restore is only in the journal")
            val published = a.repository.currentSnapshot
            assertNotNull(a.repository.replaceSnapshotFromSyncIfRevision(published.revision, old)) // the file has the old snapshot
            a.service.dirty.startNewSession()
            a.service.sessionActive = false
            a.onPersist = { }
            assertTrue(a.sync())
            assertTrue(a.sync())
            assertEquals(before, a.store.repoIntent(repoUrl))
            assertEquals(listOf(repoUrl), liveRepositories(server), "and the account still has it")
            assertEquals(1, a.repository.currentSnapshot.extensionRepositories.size)
        } finally {
            a.close()
        }
    }

    @Test
    fun aRepositoryRemovedByARestoreThatReachedTheFileIsLeftByTheDeviceButKeptOnTheAccount() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A", initial = withR(), withStorage = true)
        try {
            a.signIn(register = true)
            assertTrue(a.sync())
            a.onPersist = { }
            a.repository.replaceSnapshot(a.repository.currentSnapshot.copy(extensionRepositories = emptyList()))
            assertEquals(RepoWant.None, a.store.repoIntent(repoUrl)?.want, "applied once the file had it")
            assertTrue(a.sync())
            assertTrue(a.repository.currentSnapshot.extensionRepositories.isEmpty())
            assertEquals(listOf(repoUrl), liveRepositories(server), "deleting it on this device does not remove it from the account (section 2.3)")
        } finally {
            a.close()
        }
    }

    @Test
    fun aRepositoryAddedByARestoreIsAnIntentOnlyOnceTheFileHasIt() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A", withStorage = true)
        try {
            a.signIn(register = true)
            assertTrue(a.sync())
            a.failingDisk()
            assertFailsWith<java.io.IOException> { a.repository.replaceSnapshot(a.repository.currentSnapshot.copy(extensionRepositories = withR().extensionRepositories)) }
            assertNull(a.store.repoIntent(repoUrl), "no wish before the file has the restore")
            a.onPersist = { }
            a.repository.flushPersistence()
            assertEquals(RepoWant.Live, a.store.repoIntent(repoUrl)?.want)
        } finally {
            a.close()
        }
    }
}
