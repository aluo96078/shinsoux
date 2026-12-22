package dev.shinsou.kmp.plugin.browse

import dev.shinsou.kmp.data.ShinsouRepository
import dev.shinsou.kmp.domain.model.ChapterPatch
import dev.shinsou.kmp.domain.model.Manga
import dev.shinsou.kmp.domain.model.MangaPatch
import dev.shinsou.kmp.plugin.contracts.BrowseManga
import dev.shinsou.kmp.plugin.contracts.FilterList
import dev.shinsou.kmp.plugin.contracts.MangasPage
import dev.shinsou.kmp.plugin.contracts.Page
import dev.shinsou.kmp.plugin.contracts.SChapter
import dev.shinsou.kmp.plugin.contracts.SManga
import dev.shinsou.kmp.plugin.manager.PluginExecutionAdmissionMode
import dev.shinsou.kmp.plugin.manager.PluginManager
import dev.shinsou.kmp.plugin.model.ExtensionRepository
import dev.shinsou.kmp.plugin.model.PluginIndexEntry
import dev.shinsou.kmp.plugin.model.PluginRuntimePermission
import dev.shinsou.kmp.plugin.model.SourceIndexEntry
import dev.shinsou.kmp.plugin.network.PluginHttpResponse
import dev.shinsou.kmp.plugin.network.PluginHttpTransport
import dev.shinsou.kmp.plugin.network.PluginNetworkClient
import dev.shinsou.kmp.plugin.repository.ExtensionRepositoryClient
import dev.shinsou.kmp.plugin.runtime.ScriptPluginEnvironment
import dev.shinsou.kmp.plugin.runtime.ScriptPluginRuntime
import dev.shinsou.kmp.plugin.runtime.ScriptPluginRuntimeFactory
import dev.shinsou.kmp.plugin.storage.InMemoryPluginKeyValueStore
import dev.shinsou.kmp.plugin.storage.InMemoryPluginPackageStore
import dev.shinsou.kmp.plugin.storage.KeyValuePluginStorage
import dev.shinsou.kmp.plugin.storage.KeyValuePluginTrustStore
import dev.shinsou.kmp.plugin.trust.PluginVerifier
import dev.shinsou.kmp.plugin.trust.RepositoryTrustPolicies
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest

/** A title update asks its source without holding up the rest of the library. */
@OptIn(ExperimentalCoroutinesApi::class)
class RepositoryPluginCoordinatorLockingTest {
    /** A source whose chapter list waits for [gate], when one is set. */
    private class GatedRuntime : ScriptPluginRuntime {
        var gate: CompletableDeferred<Unit>? = null
        var listRequests = 0
        override val pluginId = "en.fixture"
        override val id = 77L
        override val name = "Fixture"
        override val lang = "en"
        override val baseUrl = "https://reader.example"
        override val supportsLatest = true
        override val supportsLogin = false
        override val headers = emptyMap<String, String>()
        override val recentLogs = emptyList<String>()

        override suspend fun getPopularManga(page: Int) = MangasPage(emptyList(), false)
        override suspend fun getSearchManga(page: Int, query: String, filters: FilterList) = MangasPage(emptyList(), false)
        override suspend fun getLatestUpdates(page: Int) = MangasPage(emptyList(), false)
        override suspend fun getFilterList(): FilterList = emptyList()
        override suspend fun getMangaDetails(manga: SManga): SManga = manga.copy(title = "Detailed")
        override suspend fun getChapterList(manga: SManga): List<SChapter> {
            listRequests++
            gate?.await()
            return listOf(
                SChapter("/chapter/1", "Chapter 1", chapterNumber = 1.0),
                SChapter("/chapter/2", "Chapter 2", chapterNumber = 2.0),
            )
        }
        override suspend fun getMigrationChapterList(manga: SManga) = getChapterList(manga)
        override suspend fun getPageList(chapter: SChapter): List<Page> = emptyList()
        override suspend fun login(username: String, password: String) = false
        override suspend fun logout() = Unit
        override suspend fun close() = Unit
    }

    private class Setup(
        val coordinator: RepositoryPluginCoordinator,
        val repository: ShinsouRepository,
        val manager: PluginManager,
        val source: GatedRuntime,
        val mangaId: Long,
        /** Where the updates run: started at once, and a failure stays with its own job. */
        val updates: CoroutineScope,
    )

    private suspend fun TestScope.setup(): Setup {
        val source = GatedRuntime()
        val keyValues = InMemoryPluginKeyValueStore()
        val storage = KeyValuePluginStorage(keyValues)
        val manager = PluginManager(
            repositoryClient = ExtensionRepositoryClient(
                HttpClient(MockEngine) {
                    engine { addHandler { respond("fixture", headers = headersOf(HttpHeaders.ContentType, "text/javascript")) } }
                },
                repositoryTrustPolicy = RepositoryTrustPolicies.UNSIGNED_DEVELOPER_COMPATIBILITY,
            ),
            packageStore = InMemoryPluginPackageStore(),
            verifier = PluginVerifier(KeyValuePluginTrustStore(keyValues)),
            runtimeFactory = ScriptPluginRuntimeFactory { _, _, _ -> source },
            environment = ScriptPluginEnvironment(
                PluginNetworkClient(PluginHttpTransport { PluginHttpResponse(200, ByteArray(0), emptyMap()) }, storage),
                storage,
            ),
            executionAdmissionMode = PluginExecutionAdmissionMode.UNSAFE_DEVELOPER_COMPATIBILITY,
            executionTierGate = null,
        )
        manager.install(
            ExtensionRepository("https://plugins.example", "Fixtures"),
            PluginIndexEntry(
                id = "en.fixture",
                name = "Fixture",
                version = "1.0.0",
                versionCode = 1,
                lang = "en",
                scriptUrl = "fixture.js",
                runtimePermissions = setOf(PluginRuntimePermission.EXECUTE_SCRIPT, PluginRuntimePermission.NETWORK),
                sources = listOf(SourceIndexEntry("Fixture", "en", source.id, source.baseUrl)),
            ),
        )
        val repository = ShinsouRepository()
        val coordinator = RepositoryPluginCoordinator(
            repository = repository,
            manager = manager,
            defaultDispatcher = UnconfinedTestDispatcher(testScheduler),
            now = { 100 },
        )
        val row = repository.upsertManga(Manga(source = source.id, url = "/title", title = "Seed", favorite = true))
        coordinator.refreshManga(row.id)
        val updates = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        return Setup(coordinator, repository, manager, source, row.id, updates)
    }

    private fun Setup.holdSource() = CompletableDeferred<Unit>().also { source.gate = it }

    @Test
    fun anotherTitleOpensWhileOneIsBeingRefreshed() = runTest {
        val setup = setup()
        val gate = setup.holdSource()
        val refresh = setup.updates.async { setup.coordinator.refreshManga(setup.mangaId) }
        val opened = setup.updates.async { setup.coordinator.resolve(BrowseManga(setup.source.id, "/new", "New")) }
        testScheduler.advanceUntilIdle()
        assertTrue(opened.isCompleted, "opening a new title does not wait for the source")
        assertFalse(refresh.isCompleted)
        gate.complete(Unit)
        refresh.await()
        assertNotNull(opened.await())
        setup.manager.close()
    }

    @Test
    fun whatTheUserChangedDuringTheRequestIsKept() = runTest {
        val setup = setup()
        val gate = setup.holdSource()
        val refresh = setup.updates.async { setup.coordinator.refreshManga(setup.mangaId) }
        val chapter = setup.repository.currentSnapshot.chapters.first()
        setup.repository.patchChapter(chapter.id, ChapterPatch(read = true, bookmark = true, lastPageRead = 4))
        setup.repository.patchManga(setup.mangaId, MangaPatch(favorite = false))
        gate.complete(Unit)
        refresh.await()
        val after = setup.repository.currentSnapshot
        assertFalse(after.mangas.single().favorite)
        val kept = after.chapters.single { it.id == chapter.id }
        assertTrue(kept.read)
        assertTrue(kept.bookmark)
        assertEquals(4, kept.lastPageRead)
        assertEquals(2, after.chapters.size)
        setup.manager.close()
    }

    @Test
    fun aTitleDeletedOrMovedDuringTheRequestIsNotWritten() = runTest {
        val setup = setup()
        var gate = setup.holdSource()
        val moved = setup.updates.async { setup.coordinator.refreshManga(setup.mangaId) }
        setup.repository.updateManga(setup.mangaId) { it.copy(url = "/elsewhere") }
        val before = setup.repository.currentSnapshot
        gate.complete(Unit)
        assertFailsWith<Exception> { moved.await() }
        assertEquals(before, setup.repository.currentSnapshot)

        gate = setup.holdSource()
        val deleted = setup.updates.async { setup.coordinator.refreshManga(setup.mangaId) }
        setup.repository.deleteManga(setup.mangaId)
        gate.complete(Unit)
        assertFailsWith<Exception> { deleted.await() }
        assertTrue(setup.repository.currentSnapshot.mangas.isEmpty())
        assertTrue(setup.repository.currentSnapshot.chapters.isEmpty())
        setup.manager.close()
    }

    @Test
    fun aSourceUninstalledDuringTheRequestWritesNothing() = runTest {
        val setup = setup()
        val gate = setup.holdSource()
        val refresh = setup.updates.async { setup.coordinator.refreshManga(setup.mangaId) }
        setup.manager.uninstall("en.fixture")
        val before = setup.repository.currentSnapshot
        gate.complete(Unit)
        assertFailsWith<IllegalStateException> { refresh.await() }
        assertEquals(before, setup.repository.currentSnapshot)
        setup.manager.close()
    }

    @Test
    fun updatesOfOneTitleRunOneAfterTheOther() = runTest {
        val setup = setup()
        val gate = setup.holdSource()
        val requests = setup.source.listRequests
        val first = setup.updates.async { setup.coordinator.refreshManga(setup.mangaId) }
        val second = setup.updates.async { setup.coordinator.refreshManga(setup.mangaId) }
        testScheduler.advanceUntilIdle()
        assertEquals(requests + 1, setup.source.listRequests)
        gate.complete(Unit)
        first.await()
        second.await()
        assertEquals(requests + 2, setup.source.listRequests)
        assertEquals(2, setup.repository.currentSnapshot.chapters.size)
        setup.manager.close()
    }

    @Test
    fun aMigrationDoesNotHoldUpOtherTitlesAndKeepsProgressMadeMeanwhile() = runTest {
        val setup = setup()
        val gate = setup.holdSource()
        val migration = setup.updates.async {
            setup.coordinator.migrate(setup.mangaId, BrowseManga(setup.source.id, "/other", "Other")) { commit -> commit() }
        }
        val opened = setup.updates.async { setup.coordinator.resolve(BrowseManga(setup.source.id, "/new", "New")) }
        testScheduler.advanceUntilIdle()
        assertTrue(opened.isCompleted)
        val chapter = setup.repository.currentSnapshot.chapters.first()
        setup.repository.patchChapter(chapter.id, ChapterPatch(read = true))
        gate.complete(Unit)
        migration.await()
        val after = setup.repository.currentSnapshot
        assertEquals("/other", after.mangas.single { it.id == setup.mangaId }.url)
        assertTrue(after.chapters.single { it.id == chapter.id }.read)
        setup.manager.close()
    }
}
