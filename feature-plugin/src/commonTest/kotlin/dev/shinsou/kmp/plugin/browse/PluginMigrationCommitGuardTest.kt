@file:OptIn(ExtensionImplementationApi::class)

package dev.shinsou.kmp.plugin.browse

import dev.shinsou.kmp.data.ShinsouRepository
import dev.shinsou.kmp.domain.content.ContentKind
import dev.shinsou.kmp.domain.model.Chapter
import dev.shinsou.kmp.domain.model.ChapterPatch
import dev.shinsou.kmp.domain.model.LOCAL_SOURCE_ID
import dev.shinsou.kmp.domain.model.Manga
import dev.shinsou.kmp.domain.model.SourceKey
import dev.shinsou.kmp.domain.model.encodeExtensionLibraryPublicationUrl
import dev.shinsou.kmp.domain.model.encodeTypedLocalPublicationUrl
import dev.shinsou.kmp.domain.model.extensionPublicationKey
import dev.shinsou.kmp.plugin.contracts.BrowseManga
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
import dev.shinsou.kmp.plugin.model.sourceKeyFor
import dev.shinsou.kmp.plugin.network.PluginHttpResponse
import dev.shinsou.kmp.plugin.network.PluginHttpTransport
import dev.shinsou.kmp.plugin.network.PluginNetworkClient
import dev.shinsou.kmp.plugin.repository.ExtensionRepositoryClient
import dev.shinsou.kmp.plugin.repository.KeyValueExtensionRepositoryStore
import dev.shinsou.kmp.files.KeyValueStore
import dev.shinsou.kmp.plugin.runtime.ScriptPluginEnvironment
import dev.shinsou.kmp.plugin.runtime.ScriptPluginRuntime
import dev.shinsou.kmp.plugin.runtime.ScriptPluginRuntimeFactory
import dev.shinsou.kmp.plugin.storage.InMemoryPluginKeyValueStore
import dev.shinsou.kmp.plugin.storage.InMemoryPluginPackageStore
import dev.shinsou.kmp.plugin.storage.KeyValuePluginStorage
import dev.shinsou.kmp.plugin.storage.KeyValuePluginTrustStore
import dev.shinsou.kmp.plugin.trust.PluginVerifier
import dev.shinsou.kmp.plugin.trust.RepositoryTrustPolicies
import dev.shinsou.kmp.plugin.v2.BrowseOptionsSchemaV2
import dev.shinsou.kmp.plugin.v2.BrowseOptionsV2
import dev.shinsou.kmp.plugin.v2.ExtensionBrowseContentGatewayV2
import dev.shinsou.kmp.plugin.v2.ExtensionCapability
import dev.shinsou.kmp.plugin.v2.ExtensionImplementationApi
import dev.shinsou.kmp.plugin.v2.ExtensionSourceResolverV2
import dev.shinsou.kmp.plugin.v2.ExtensionSourceV2
import dev.shinsou.kmp.plugin.v2.HostExtensionSourceV2
import dev.shinsou.kmp.plugin.v2.LoginCredentialsV2
import dev.shinsou.kmp.plugin.v2.LoginResultV2
import dev.shinsou.kmp.plugin.v2.PagedResultV2
import dev.shinsou.kmp.plugin.v2.PreferenceV2
import dev.shinsou.kmp.plugin.v2.RemotePublicationV2
import dev.shinsou.kmp.plugin.v2.RemoteUnitV2
import dev.shinsou.kmp.plugin.v2.SourceDescriptorV2
import dev.shinsou.kmp.plugin.v2.TextChunkStreamV2
import dev.shinsou.kmp.plugin.v2.UnitContentResultV2
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

/** The commit of a title migration: what may change between the network reads and the library write. */
class PluginMigrationCommitGuardTest {
    private val targetKey = SourceKey(2, "fixture.target", "t")
    private val oldKey = SourceKey(2, "fixture.old", "o")

    private class V2Fixture(val sourceKey: SourceKey) : ExtensionSourceV2 {
        var onDetails: suspend () -> Unit = {}
        var pages = 1
        var afterUnitsPage: (Int) -> Unit = {}
        override val descriptor = SourceDescriptorV2(
            sourceKey = sourceKey,
            displayName = "Fixture",
            languageTag = "en",
            supportedContentKinds = setOf(ContentKind.PLAIN_TEXT),
            capabilities = setOf(
                ExtensionCapability.BROWSE,
                ExtensionCapability.METADATA,
                ExtensionCapability.UNITS,
                ExtensionCapability.CONTENT,
            ),
            baseUrl = "https://fixture.example",
        )

        override suspend fun browseOptions(): BrowseOptionsSchemaV2 = BrowseOptionsSchemaV2()
        override suspend fun search(query: String, page: Int): PagedResultV2<RemotePublicationV2> = error("n/a")
        override suspend fun latest(page: Int): PagedResultV2<RemotePublicationV2> = error("n/a")
        override suspend fun browse(options: BrowseOptionsV2, page: Int): PagedResultV2<RemotePublicationV2> =
            error("n/a")

        override suspend fun details(remotePublicationId: String): RemotePublicationV2 {
            onDetails()
            return RemotePublicationV2(remotePublicationId, "Target title")
        }

        override suspend fun units(remotePublicationId: String, page: Int): PagedResultV2<RemoteUnitV2> {
            val items = if (page == 0) listOf(RemoteUnitV2("u1", "Chapter 1")) else listOf(RemoteUnitV2("u2", "Chapter 2"))
            val result = if (pages == 1) {
                PagedResultV2(listOf(RemoteUnitV2("u1", "Chapter 1"), RemoteUnitV2("u2", "Chapter 2")), false)
            } else {
                PagedResultV2(items, page + 1 < pages)
            }
            afterUnitsPage(page)
            return result
        }

        override suspend fun content(remotePublicationId: String, remoteUnitId: String): UnitContentResultV2 =
            error("n/a")

        override suspend fun openTextStream(streamId: String): TextChunkStreamV2 = error("n/a")
        override suspend fun login(credentials: LoginCredentialsV2): LoginResultV2 = error("n/a")
        override suspend fun logout(): Unit = error("n/a")
        override suspend fun preferences(): List<PreferenceV2> = error("n/a")
        override suspend fun favorite(remotePublicationId: String, favorite: Boolean): Unit = error("n/a")
    }

    private class V2Setup(
        val adapter: PluginBrowseAdapter,
        val repository: ShinsouRepository,
        val fixture: V2Fixture,
        val installed: BooleanArray,
        val mangaId: Long,
        val chapterIds: List<Long>,
        val client: HttpClient,
        val kv: HookedKeyValueStore,
        /** The package is updated: the same source key now resolves to a new runtime. */
        val replaceTargetRuntime: () -> Unit,
    )

    private suspend fun v2Setup(): V2Setup {
        val kv = HookedKeyValueStore(InMemoryPluginKeyValueStore())
        val client = HttpClient(MockEngine { respond("[]") })
        val repositoryClient = ExtensionRepositoryClient(
            client,
            cacheToken = { 1L },
            repositoryTrustPolicy = RepositoryTrustPolicies.UNSIGNED_DEVELOPER_COMPATIBILITY,
        )
        val storage = KeyValuePluginStorage(kv)
        val trustStore = KeyValuePluginTrustStore(kv)
        val manager = PluginManager(
            repositoryClient = repositoryClient,
            packageStore = InMemoryPluginPackageStore(),
            verifier = PluginVerifier(trustStore),
            runtimeFactory = dev.shinsou.kmp.plugin.runtime.NoopScriptPluginRuntimeFactory,
            environment = ScriptPluginEnvironment(
                network = PluginNetworkClient(
                    transport = PluginHttpTransport { PluginHttpResponse(200, ByteArray(0), emptyMap()) },
                    storage = storage,
                ),
                storage = storage,
            ),
            executionTierGate = null,
        )
        val fixture = V2Fixture(targetKey)
        val hosts = arrayOf(HostExtensionSourceV2(fixture.descriptor, fixture))
        val installed = booleanArrayOf(true)
        val repository = ShinsouRepository()
        val row = repository.upsertManga(
            Manga(
                source = LOCAL_SOURCE_ID,
                url = encodeExtensionLibraryPublicationUrl(oldKey, "old-book"),
                title = "Old title",
                favorite = true,
            ),
        )
        val chapters = repository.upsertChapters(
            listOf(
                Chapter(mangaId = row.id, url = "x/1", name = "Chapter 1", read = false, lastPageRead = 2),
                Chapter(mangaId = row.id, url = "x/2", name = "Chapter 2"),
            ),
        )
        val adapter = PluginBrowseAdapter(
            manager = manager,
            repositoryClient = repositoryClient,
            repositoryStore = KeyValueExtensionRepositoryStore(kv),
            pluginStorage = storage,
            keyValueStore = kv,
            trustStore = trustStore,
            portableRepository = repository,
            extensionGatewayV2 = ExtensionBrowseContentGatewayV2(
                ExtensionSourceResolverV2 { key -> hosts[0].takeIf { installed[0] && key == targetKey } },
            ),
            packageSecurity = null,
            defaultDispatcher = Dispatchers.Default,
        )
        return V2Setup(adapter, repository, fixture, installed, row.id, chapters.map { it.id }, client, kv) {
            val replacement = V2Fixture(targetKey)
            hosts[0] = HostExtensionSourceV2(replacement.descriptor, replacement)
        }
    }

    private fun v2Target() = BrowseManga(
        sourceId = 1L,
        url = "/t",
        title = "T",
        sourceKey = targetKey,
        remotePublicationId = "new-book",
    )

    @Test
    fun v2MigrationRebindsTheRowAndKeepsProgress() = runTest {
        val setup = v2Setup()
        try {
            setup.adapter.migrateManga(setup.mangaId, v2Target())
            val snapshot = setup.repository.currentSnapshot
            assertEquals(
                encodeExtensionLibraryPublicationUrl(targetKey, "new-book"),
                snapshot.mangas.single { it.id == setup.mangaId }.url,
            )
            assertEquals(2, snapshot.chapters.single { it.id == setup.chapterIds[0] }.lastPageRead)
        } finally { setup.client.close() }
    }

    @Test
    fun v2TargetUninstalledBetweenFetchAndCommitWritesNothing() = runTest {
        val setup = v2Setup()
        try {
            val before = setup.repository.currentSnapshot
            // The package goes away while the target details are being read; the enabled flag stays.
            setup.fixture.onDetails = { setup.installed[0] = false }
            assertFailsWith<IllegalStateException> { setup.adapter.migrateManga(setup.mangaId, v2Target()) }
            assertEquals(before.mangas, setup.repository.currentSnapshot.mangas)
            assertEquals(before.chapters, setup.repository.currentSnapshot.chapters)
        } finally { setup.client.close() }
    }

    @Test
    fun v2TargetUpdatedBetweenChapterPagesWritesNothing() = runTest {
        val setup = v2Setup()
        try {
            val before = setup.repository.currentSnapshot
            // The first page is read from one runtime; the package is updated before the second page.
            setup.fixture.pages = 2
            setup.fixture.afterUnitsPage = { page -> if (page == 0) setup.replaceTargetRuntime() }
            val error = assertFailsWith<IllegalStateException> { setup.adapter.migrateManga(setup.mangaId, v2Target()) }
            assertTrue(error.message.orEmpty().contains("changed"), error.message)
            assertEquals(before.mangas, setup.repository.currentSnapshot.mangas)
            assertEquals(before.chapters, setup.repository.currentSnapshot.chapters)
        } finally { setup.client.close() }
    }

    @Test
    fun v2TargetUpdatedBeforeTheCommitWritesNothing() = runTest {
        val setup = v2Setup()
        try {
            val before = setup.repository.currentSnapshot
            setup.fixture.onDetails = { setup.replaceTargetRuntime() }
            assertFailsWith<IllegalStateException> { setup.adapter.migrateManga(setup.mangaId, v2Target()) }
            assertEquals(before.mangas, setup.repository.currentSnapshot.mangas)
            assertEquals(before.chapters, setup.repository.currentSnapshot.chapters)
        } finally { setup.client.close() }
    }

    @Test
    fun v2TypedLocalDuplicateCreatedBetweenPlanAndCommitRefusesTheRebind() = runTest {
        val setup = v2Setup()
        try {
            // A reader creates the typed-local row of the same title while the plan is being made.
            setup.fixture.onDetails = {
                setup.repository.upsertManga(
                    Manga(
                        source = LOCAL_SOURCE_ID,
                        url = encodeTypedLocalPublicationUrl(extensionPublicationKey(targetKey, "new-book")),
                        title = "Typed duplicate",
                        favorite = true,
                    ),
                )
            }
            assertFailsWith<Exception> { setup.adapter.migrateManga(setup.mangaId, v2Target()) }
            val snapshot = setup.repository.currentSnapshot
            assertEquals(
                encodeExtensionLibraryPublicationUrl(oldKey, "old-book"),
                snapshot.mangas.single { it.id == setup.mangaId }.url,
                "the title keeps its source",
            )
            assertEquals(2, snapshot.mangas.size, "one row per title; nothing was added or merged")
        } finally { setup.client.close() }
    }

    @Test
    fun v2ProgressWrittenBetweenPlanAndCommitIsKept() = runTest {
        val setup = v2Setup()
        try {
            setup.fixture.onDetails = {
                setup.repository.patchChapter(
                    setup.chapterIds[0],
                    ChapterPatch(read = true, bookmark = true, lastPageRead = 9),
                )
            }
            setup.adapter.migrateManga(setup.mangaId, v2Target())
            val chapter = setup.repository.currentSnapshot.chapters.single { it.id == setup.chapterIds[0] }
            assertTrue(chapter.url.startsWith("local://typed/"), "the chapter moved to the target identity")
            assertEquals(9, chapter.lastPageRead)
            assertTrue(chapter.read)
            assertTrue(chapter.bookmark)
        } finally { setup.client.close() }
    }

    /**
     * Runs [action] once, inside the commit's critical section (operationMutex), after the plan was
     * built from its snapshot: the library write re-checks that the target is enabled, which is the
     * last read of the stored enabled flag before the rebind.
     */
    private fun V2Setup.afterPlanBeforeCommit(action: suspend () -> Unit) {
        var reads = 0
        kv.beforeRead = { key ->
            if (key.startsWith("source.v2.") && key.endsWith(".enabled") && ++reads == 2) {
                kv.beforeRead = null
                action()
            }
        }
    }

    @Test
    fun v2ProgressWrittenAfterThePlanButBeforeTheCommitIsKept() = runTest {
        val setup = v2Setup()
        try {
            var injected = false
            setup.afterPlanBeforeCommit {
                setup.repository.patchChapter(
                    setup.chapterIds[0],
                    ChapterPatch(read = true, bookmark = true, lastPageRead = 9),
                )
                injected = true
            }
            setup.adapter.migrateManga(setup.mangaId, v2Target())
            assertTrue(injected, "the progress was written after the plan and before the commit")
            val chapter = setup.repository.currentSnapshot.chapters.single { it.id == setup.chapterIds[0] }
            assertTrue(chapter.url.startsWith("local://typed/"), "the chapter moved to the target identity")
            assertEquals(9, chapter.lastPageRead)
            assertTrue(chapter.read)
            assertTrue(chapter.bookmark)
        } finally { setup.client.close() }
    }

    @Test
    fun v2TypedLocalDuplicateCreatedAfterThePlanButBeforeTheCommitRefusesTheRebind() = runTest {
        val setup = v2Setup()
        try {
            var injected = false
            setup.afterPlanBeforeCommit {
                setup.repository.upsertManga(
                    Manga(
                        source = LOCAL_SOURCE_ID,
                        url = encodeTypedLocalPublicationUrl(extensionPublicationKey(targetKey, "new-book")),
                        title = "Typed duplicate",
                        favorite = true,
                    ),
                )
                injected = true
            }
            assertFailsWith<Exception> { setup.adapter.migrateManga(setup.mangaId, v2Target()) }
            assertTrue(injected, "the duplicate appeared after the plan and before the commit")
            val snapshot = setup.repository.currentSnapshot
            assertEquals(
                encodeExtensionLibraryPublicationUrl(oldKey, "old-book"),
                snapshot.mangas.single { it.id == setup.mangaId }.url,
                "the title keeps its source",
            )
            assertEquals(2, snapshot.mangas.size, "one row per title; nothing was added or merged")
        } finally { setup.client.close() }
    }

    @Test
    fun v2TargetUpdatedAfterThePlanButBeforeTheCommitWritesNothing() = runTest {
        val setup = v2Setup()
        try {
            val before = setup.repository.currentSnapshot
            var injected = false
            setup.afterPlanBeforeCommit {
                setup.replaceTargetRuntime()
                injected = true
            }
            val error = assertFailsWith<IllegalStateException> { setup.adapter.migrateManga(setup.mangaId, v2Target()) }
            assertTrue(injected)
            assertTrue(error.message.orEmpty().contains("changed"), error.message)
            assertEquals(before.mangas, setup.repository.currentSnapshot.mangas)
            assertEquals(before.chapters, setup.repository.currentSnapshot.chapters)
        } finally { setup.client.close() }
    }

    // ---- v2 through the production PluginManager -> LegacyMangaPackageRuntimeV2 path ----

    private class FormalSetup(
        val adapter: PluginBrowseAdapter,
        val manager: PluginManager,
        val repository: ShinsouRepository,
        val first: LegacyRuntime,
        val second: LegacyRuntime,
        val mangaId: Long,
        val chapterIds: List<Long>,
        val target: BrowseManga,
        val targetKey: SourceKey,
        /** The package is updated: the very same source key now resolves to the second runtime. */
        val updatePackage: suspend () -> Unit,
    )

    /**
     * A legacy script package installed by the production [PluginManager]; the v2 gateway is the
     * default one (`manager.extensionSourceV2`), so every lookup rebuilds a fresh
     * LegacyMangaExtensionSourceV2 wrapper around the live runtime.
     */
    private suspend fun formalSetup(pages: List<List<SChapter>>): FormalSetup {
        val first = LegacyRuntime().apply { this.pages = pages }
        val second = LegacyRuntime().apply { this.pages = pages }
        var current = first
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
            runtimeFactory = ScriptPluginRuntimeFactory { _, _, _ -> current },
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
        suspend fun install(versionCode: Int) = manager.install(
            ExtensionRepository("https://plugins.example", "Fixtures"),
            PluginIndexEntry(
                id = "en.fixture",
                name = "Fixture",
                version = "1.0.$versionCode",
                versionCode = versionCode,
                lang = "en",
                scriptUrl = "fixture.js",
                runtimePermissions = setOf(PluginRuntimePermission.EXECUTE_SCRIPT, PluginRuntimePermission.NETWORK),
                sources = listOf(SourceIndexEntry("Fixture", "en", first.id, first.baseUrl)),
            ),
        )
        install(1)
        val sourceKey = sourceKeyFor("en.fixture", first.id)
        val repository = ShinsouRepository()
        val row = repository.upsertManga(
            Manga(
                source = LOCAL_SOURCE_ID,
                url = encodeExtensionLibraryPublicationUrl(oldKey, "old-book"),
                title = "Old title",
                favorite = true,
            ),
        )
        val chapters = repository.upsertChapters(
            listOf(
                Chapter(mangaId = row.id, url = "x/1", name = "Chapter 1", read = false, lastPageRead = 2),
                Chapter(mangaId = row.id, url = "x/2", name = "Chapter 2"),
            ),
        )
        val adapter = PluginBrowseAdapter(
            manager = manager,
            repositoryClient = repositoryClient,
            repositoryStore = KeyValueExtensionRepositoryStore(kv),
            pluginStorage = storage,
            keyValueStore = kv,
            trustStore = trustStore,
            portableRepository = repository,
            packageSecurity = null,
            defaultDispatcher = Dispatchers.Default,
        )
        val target = BrowseManga(
            sourceId = first.id,
            url = "/t",
            title = "T",
            sourceKey = sourceKey,
            remotePublicationId = "new-book",
        )
        return FormalSetup(
            adapter, manager, repository, first, second, row.id, chapters.map { it.id }, target, sourceKey,
        ) {
            current = second
            install(2)
        }
    }

    private fun twoChapterPages() = listOf(
        listOf(SChapter("/n/1", "Chapter 1", dateUpload = 1, chapterNumber = 1.0)),
        listOf(SChapter("/n/2", "Chapter 2", dateUpload = 2, chapterNumber = 2.0)),
    )

    @Test
    fun v2MultiPageMigrationThroughTheProductionRuntimeIsNotMistakenForAChange() = runTest {
        val setup = formalSetup(twoChapterPages())
        // Every lookup rebuilds the wrapper, yet they front one live runtime.
        val a = assertNotNull(setup.manager.extensionSourceV2(setup.targetKey))
        val b = assertNotNull(setup.manager.extensionSourceV2(setup.targetKey))
        assertNotSame(a, b, "the production path rebuilds its wrapper on each lookup")
        assertTrue(a.sameRuntimeAs(b))

        setup.adapter.migrateManga(setup.mangaId, setup.target)

        // A migration reads the whole list twice and requires the two reads to agree (readEveryMigrationUnit).
        assertEquals(listOf(0, 1, 0, 1), setup.first.pageCalls, "both chapter pages were read, twice, from the one runtime")
        val snapshot = setup.repository.currentSnapshot
        assertEquals(
            encodeExtensionLibraryPublicationUrl(setup.targetKey, "new-book"),
            snapshot.mangas.single { it.id == setup.mangaId }.url,
        )
        val moved = snapshot.chapters.filter { it.mangaId == setup.mangaId }
        assertEquals(2, moved.size, "chapters from both pages found their counterpart")
        assertTrue(moved.all { it.url.startsWith("local://typed/") })
        assertEquals(2, snapshot.chapters.single { it.id == setup.chapterIds[0] }.lastPageRead)
    }

    @Test
    fun v2PackageUpdatedBetweenChapterPagesThroughTheProductionRuntimeWritesNothing() = runTest {
        val setup = formalSetup(twoChapterPages())
        val before = setup.repository.currentSnapshot
        // The first page is read from the first runtime; the package is then updated, so the next
        // lookup fronts a different runtime object behind a freshly built wrapper.
        setup.first.afterChapterPage = { page -> if (page == 0) setup.updatePackage() }

        val error = assertFailsWith<IllegalStateException> { setup.adapter.migrateManga(setup.mangaId, setup.target) }

        assertTrue(error.message.orEmpty().contains("changed"), error.message)
        assertEquals(listOf(0), setup.first.pageCalls)
        assertTrue(setup.second.pageCalls.isEmpty(), "no page was mixed in from the updated runtime")
        assertEquals(before.mangas, setup.repository.currentSnapshot.mangas)
        assertEquals(before.chapters, setup.repository.currentSnapshot.chapters)
    }

    // ---- legacy ----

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

    private class LegacySetup(
        val coordinator: RepositoryPluginCoordinator,
        val manager: PluginManager,
        val repository: ShinsouRepository,
        val runtime: LegacyRuntime,
        val mangaId: Long,
        val chapterIds: List<Long>,
    )

    private suspend fun legacySetup(): LegacySetup {
        val runtime = LegacyRuntime()
        val kv = InMemoryPluginKeyValueStore()
        val storage = KeyValuePluginStorage(kv)
        val repositoryClient = ExtensionRepositoryClient(
            HttpClient(MockEngine) {
                engine { addHandler { respond("fixture", headers = headersOf(HttpHeaders.ContentType, "text/javascript")) } }
            },
            repositoryTrustPolicy = RepositoryTrustPolicies.UNSIGNED_DEVELOPER_COMPATIBILITY,
        )
        val manager = PluginManager(
            repositoryClient = repositoryClient,
            packageStore = InMemoryPluginPackageStore(),
            verifier = PluginVerifier(KeyValuePluginTrustStore(kv)),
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
                version = "1.0.0",
                versionCode = 1,
                lang = "en",
                scriptUrl = "fixture.js",
                runtimePermissions = setOf(PluginRuntimePermission.EXECUTE_SCRIPT, PluginRuntimePermission.NETWORK),
                sources = listOf(SourceIndexEntry("Fixture", "en", runtime.id, runtime.baseUrl)),
            ),
        )
        val repository = ShinsouRepository()
        val row = repository.upsertManga(Manga(source = 5, url = "/old", title = "Old", favorite = true))
        val chapters = repository.upsertChapters(
            listOf(
                Chapter(mangaId = row.id, url = "/o/1", name = "Chapter 1", chapterNumber = 1.0, lastPageRead = 2),
                Chapter(mangaId = row.id, url = "/o/2", name = "Chapter 2", chapterNumber = 2.0),
            ),
        )
        val coordinator = RepositoryPluginCoordinator(repository, manager, now = { 100 })
        return LegacySetup(coordinator, manager, repository, runtime, row.id, chapters.map { it.id })
    }

    @Test
    fun legacyMigrationKeepsProgressWrittenBetweenPlanAndCommit() = runTest {
        val setup = legacySetup()
        setup.runtime.onChapterList = {
            // The reader moves on while the target chapters are read.
            setup.repository.patchChapter(
                setup.chapterIds[0],
                ChapterPatch(read = true, bookmark = true, lastPageRead = 9),
            )
        }
        val target = BrowseManga(sourceId = 77, url = "/new", title = "T")
        // The plan is made from the snapshot taken before the chapter list is read.
        setup.coordinator.migrate(setup.mangaId, target) { commit -> commit() }
        val chapter = setup.repository.currentSnapshot.chapters.single { it.id == setup.chapterIds[0] }
        assertEquals("/n/1", chapter.url)
        assertEquals(9, chapter.lastPageRead)
        assertTrue(chapter.read)
        assertTrue(chapter.bookmark)
    }

    @Test
    fun legacyTargetUninstalledBetweenFetchAndCommitWritesNothing() = runTest {
        val setup = legacySetup()
        val before = setup.repository.currentSnapshot
        setup.runtime.onChapterList = { setup.manager.uninstall("en.fixture") }
        val target = BrowseManga(sourceId = 77, url = "/new", title = "T")
        assertFailsWith<IllegalStateException> {
            setup.coordinator.migrate(setup.mangaId, target) { commit -> commit() }
        }
        assertEquals(before.mangas, setup.repository.currentSnapshot.mangas)
        assertEquals(before.chapters, setup.repository.currentSnapshot.chapters)
    }

    @Test
    fun legacyMigrationKeepsATargetChapterThatSharesAUrlWithARemovedOne() = runTest {
        val setup = legacySetup()
        // Different chapter numbers (no counterpart), but the very same URLs as the old rows.
        setup.runtime.remoteChapters = listOf(
            SChapter("/o/1", "Prologue", dateUpload = 1, chapterNumber = 7.0),
            SChapter("/o/2", "Epilogue", dateUpload = 2, chapterNumber = 8.0),
        )
        val target = BrowseManga(sourceId = 77, url = "/new", title = "T")
        setup.coordinator.migrate(setup.mangaId, target) { commit -> commit() }
        val chapters = setup.repository.currentSnapshot.chapters.filter { it.mangaId == setup.mangaId }
        assertEquals(setOf(7.0, 8.0), chapters.mapTo(mutableSetOf()) { it.chapterNumber })
        assertEquals(setOf("/o/1", "/o/2"), chapters.mapTo(mutableSetOf()) { it.url })
        assertTrue(chapters.none { it.id in setup.chapterIds }, "new chapters take new ids, not the removed rows' ids")
    }
}

/** Reads can be observed (and acted on) before they are answered. */
class HookedKeyValueStore(private val delegate: KeyValueStore) : KeyValueStore {
    var beforeRead: (suspend (String) -> Unit)? = null
    override suspend fun getString(key: String): String? {
        beforeRead?.invoke(key)
        return delegate.getString(key)
    }
    override suspend fun putString(key: String, value: String) = delegate.putString(key, value)
    override suspend fun remove(key: String) = delegate.remove(key)
}
