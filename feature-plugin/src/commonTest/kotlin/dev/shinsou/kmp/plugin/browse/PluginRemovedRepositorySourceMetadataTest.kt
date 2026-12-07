package dev.shinsou.kmp.plugin.browse

import dev.shinsou.kmp.data.ShinsouRepository
import dev.shinsou.kmp.plugin.contracts.ChapterListPage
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
import dev.shinsou.kmp.plugin.repository.KeyValueExtensionRepositoryStore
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** What an installed legacy script source keeps showing after its repository is gone. */
class PluginRemovedRepositorySourceMetadataTest {
    @Test
    fun anInstalledLegacySourceKeepsItsNsfwFlagAndIconAfterItsRepositoryIsRemoved() = runTest {
        val runtime = LegacyRuntime()
        val kv = InMemoryPluginKeyValueStore()
        val storage = KeyValuePluginStorage(kv)
        val trustStore = KeyValuePluginTrustStore(kv)
        val repositoryClient = ExtensionRepositoryClient(
            HttpClient(MockEngine) {
                engine { addHandler { respond("fixture", headers = headersOf(HttpHeaders.ContentType, "text/javascript")) } }
            },
            repositoryTrustPolicy = RepositoryTrustPolicies.UNSIGNED_DEVELOPER_COMPATIBILITY,
        )
        val manager = PluginManager(
            repositoryClient = repositoryClient,
            packageStore = InMemoryPluginPackageStore(),
            verifier = PluginVerifier(trustStore),
            runtimeFactory = ScriptPluginRuntimeFactory { _, _, _ -> runtime },
            environment = ScriptPluginEnvironment(
                PluginNetworkClient(
                    transport = PluginHttpTransport { PluginHttpResponse(200, ByteArray(0), emptyMap()) },
                    storage = storage,
                ),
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
                version = "1.0.1",
                versionCode = 1,
                lang = "en",
                nsfw = 1,
                scriptUrl = "fixture.js",
                runtimePermissions = setOf(PluginRuntimePermission.EXECUTE_SCRIPT, PluginRuntimePermission.NETWORK),
                sources = listOf(SourceIndexEntry("Fixture", "en", runtime.id, runtime.baseUrl)),
            ),
        )
        val adapter = PluginBrowseAdapter(
            manager = manager,
            repositoryClient = repositoryClient,
            repositoryStore = KeyValueExtensionRepositoryStore(kv),
            pluginStorage = storage,
            keyValueStore = kv,
            trustStore = trustStore,
            portableRepository = ShinsouRepository(),
            packageSecurity = null,
            defaultDispatcher = Dispatchers.Default,
        )

        adapter.removeRepository("https://plugins.example")
        // A rebuild without a refresh: the shared descriptors of the removed repository are gone.
        adapter.setSourceEnabled(runtime.id, true)

        val source = assertNotNull(adapter.state.value.sources.firstOrNull { it.id == runtime.id }, "the installed source is listed")
        assertTrue(source.isNsfw, "the NSFW flag of the installed package survives")
        assertNotNull(source.iconUrl, "the icon survives")
    }

    private class LegacyRuntime : ScriptPluginRuntime {
        var onChapterList: suspend () -> Unit = {}
        var remoteChapters: List<SChapter> = listOf(
            SChapter("/n/1", "Chapter 1", dateUpload = 1, chapterNumber = 1.0),
            SChapter("/n/2", "Chapter 2", dateUpload = 2, chapterNumber = 2.0),
        )
        /** When set, the source pages its own chapter list (one page per call). */
        var pages: List<List<SChapter>>? = null
        val pageCalls = mutableListOf<Int>()
        var afterChapterPage: suspend (Int) -> Unit = {}
        override suspend fun getChapterListPage(manga: SManga, page: Int): ChapterListPage? {
            val all = pages ?: return null
            pageCalls += page
            val result = ChapterListPage(all[page], page + 1 < all.size)
            afterChapterPage(page)
            return result
        }
        override val pluginId: String = "en.fixture"
        override val id: Long = 77
        override val name: String = "Fixture"
        override val lang: String = "en"
        override val baseUrl: String = "https://reader.example"
        override val supportsLatest: Boolean = false
        override val supportsLogin: Boolean = false
        override val headers: Map<String, String> = emptyMap()
        override val recentLogs: List<String> = emptyList()

        override suspend fun getPopularManga(page: Int): MangasPage = MangasPage(emptyList(), false)
        override suspend fun getSearchManga(page: Int, query: String, filters: FilterList): MangasPage =
            MangasPage(emptyList(), false)
        override suspend fun getLatestUpdates(page: Int): MangasPage = MangasPage(emptyList(), false)
        override suspend fun getFilterList(): FilterList = emptyList()
        override suspend fun getMangaDetails(manga: SManga): SManga = manga.copy(title = "Detailed", initialized = true)
        override suspend fun getChapterList(manga: SManga): List<SChapter> {
            onChapterList()
            return remoteChapters
        }
        override suspend fun getPageList(chapter: SChapter): List<Page> = emptyList()
        override suspend fun login(username: String, password: String): Boolean = false
        override suspend fun logout() = Unit
        override suspend fun close() = Unit
    }
}
