package dev.shinsou.kmp.plugin.browse

import dev.shinsou.kmp.concurrent.runCatchingCancellable
import dev.shinsou.kmp.logging.Log
import dev.shinsou.kmp.domain.model.SourceKey
import dev.shinsou.kmp.plugin.v2.RemoteUnitV2
import dev.shinsou.kmp.domain.model.decodeExtensionLibraryPublicationUrl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import dev.shinsou.kmp.plugin.contracts.BrowseFilter
import dev.shinsou.kmp.plugin.contracts.BrowseManga
import dev.shinsou.kmp.plugin.contracts.BrowsePage
import dev.shinsou.kmp.plugin.contracts.BrowseSnapshot
import dev.shinsou.kmp.plugin.contracts.CatalogueSource
import dev.shinsou.kmp.plugin.contracts.PageRequestMetadata
import dev.shinsou.kmp.plugin.contracts.SManga
import dev.shinsou.kmp.plugin.contracts.Source
import dev.shinsou.kmp.plugin.contracts.SourceCatalog
import dev.shinsou.kmp.plugin.contracts.toPluginFilter
/** Upper bound on target chapter pages read while migrating one title. */
private const val MAX_MIGRATION_UNIT_PAGES: Int = 200

/** [SourceCatalog] of [PluginBrowseAdapter]: legacy-source browsing, thumbnails and title migration. */
internal class PluginSourceCatalog(
    private val shared: PluginBrowseState,
    deps: PluginBrowseDependencies,
    private val core: PluginBrowseCore,
    private val publications: PluginExtensionPublicationCatalog,
) : SourceCatalog {
    private val manager = deps.manager
    private val keyValueStore = deps.keyValueStore
    private val mangaResolver = deps.mangaResolver
    private val migrationHandler = deps.migrationHandler
    private val portableRepository = deps.portableRepository
    private val exactSourceRefreshInvalidations = deps.exactSourceRefreshInvalidations
    private val defaultDispatcher = deps.defaultDispatcher

    override val sourceRefreshInvalidations: StateFlow<Map<SourceKey, Long>> =
        exactSourceRefreshInvalidations.generations

    override val state: StateFlow<BrowseSnapshot> = shared.mutableState

    override suspend fun refresh(): Unit = shared.operationMutex.withLock {
        core.refreshLocked()
    }

    override suspend fun browseSource(
        sourceId: Long,
        query: String,
        page: Int,
        filters: List<BrowseFilter>?,
    ): BrowsePage = withContext(defaultDispatcher) {
        val source = manager.source(sourceId) ?: throw IllegalArgumentException("Unknown source: $sourceId")
        val enabled = keyValueStore.getString(core.sourceEnabledKey(sourceId))?.toBooleanStrictOrNull() ?: true
        check(enabled) { "Source '$sourceId' is disabled" }
        val pluginPage = (page.coerceAtLeast(1) - 1)
        val result = manager.withUserInteractionContext(sourceId) {
            if (query.isBlank() && filters == null) {
                source.getPopularManga(pluginPage)
            } else {
                source.getSearchManga(
                    pluginPage,
                    query,
                    filters?.map { it.toPluginFilter() } ?: source.getFilterList(),
                )
            }
        }
        BrowsePage(
            items = mapBrowseManga(source, result.mangas),
            hasNextPage = result.hasNextPage,
        )
    }

    override suspend fun browseSourceLatest(sourceId: Long, page: Int): BrowsePage =
        withContext(defaultDispatcher) {
        val source = manager.source(sourceId) ?: throw IllegalArgumentException("Unknown source: $sourceId")
        val enabled = keyValueStore.getString(core.sourceEnabledKey(sourceId))?.toBooleanStrictOrNull() ?: true
        check(enabled) { "Source '$sourceId' is disabled" }
        check(source.supportsLatest) { "Source '$sourceId' does not support latest updates" }
        val result = manager.withUserInteractionContext(sourceId) {
            source.getLatestUpdates(page.coerceAtLeast(1) - 1)
        }
        BrowsePage(
            items = mapBrowseManga(source, result.mangas),
            hasNextPage = result.hasNextPage,
        )
    }

    override suspend fun browseSourceFavorites(sourceId: Long, page: Int): BrowsePage =
        withContext(defaultDispatcher) {
            val source = manager.source(sourceId) ?: throw IllegalArgumentException("Unknown source: $sourceId")
            val enabled = keyValueStore.getString(core.sourceEnabledKey(sourceId))?.toBooleanStrictOrNull() ?: true
            check(enabled) { "Source '$sourceId' is disabled" }
            check(source.supportsFavorites) { "Source '$sourceId' does not support favorites" }
            val result = manager.withUserInteractionContext(sourceId) {
                source.getFavoriteManga(page.coerceAtLeast(1) - 1)
            }
            BrowsePage(
                items = mapBrowseManga(source, result.mangas),
                hasNextPage = result.hasNextPage,
            )
        }

    override fun isPluginSource(sourceId: Long): Boolean =
        sourceId in shared.sourceProjections || shared.v2SourceKeyFor(sourceId) != null

    override fun isPluginSource(sourceKey: SourceKey): Boolean =
        shared.mutableState.value.sources.any { it.sourceKey == sourceKey }

    override suspend fun loadPluginThumbnail(
        sourceId: Long,
        url: String,
        headers: Map<String, String>,
    ): ByteArray? {
        val sourceKey = shared.v2SourceKeyFor(sourceId)
        if (sourceKey != null) return loadPluginThumbnail(sourceKey, url, headers)
        val source = manager.source(sourceId) ?: return null
        val metadata = PageRequestMetadata.parse(url)
        val resolved = resolveSourceHttpUrl(source.baseUrl, metadata.cleanUrl) ?: return null
        val content = manager.contentNetworkForSource(sourceId) ?: return null
        return core.fetchPluginThumbnail(
            content = content,
            sourceId = sourceId,
            url = resolved,
            headers = metadata.headers + headers,
            referer = source.headers.header("Referer") ?: source.baseUrl,
        )
    }

    override suspend fun loadPluginThumbnail(
        sourceKey: SourceKey,
        url: String,
        headers: Map<String, String>,
    ): ByteArray? {
        val live = try {
            core.fetchExtensionThumbnailV2(sourceKey, url, headers)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            core.publicationCacheV2?.readCover(sourceKey, url)?.let { return it }
            throw error
        }
        if (live == null) return core.publicationCacheV2?.readCover(sourceKey, url)
        // A library cover kept for offline use follows the source when its artwork changes.
        core.publicationCacheV2?.let { cache ->
            if (cache.hasCover(sourceKey, url)) runCatchingCancellable { cache.writeCover(sourceKey, url, live) }
        }
        return live
    }

    override suspend fun resolveManga(item: BrowseManga): Long? {
        require(item.sourceKey == null) {
            "Extension v2 publications must use the exact details/unit/content workflow"
        }
        return mangaResolver.resolve(item)
    }

    override suspend fun migrateManga(mangaId: Long, target: BrowseManga) {
        // Checked when the migration starts and again, under operationMutex (which setSourceEnabled*
        // also takes), around the library write: a disable either finishes before the check, which
        // then refuses, or waits until the write is done. operationMutex is never held across the
        // network reads. Lock order: coordinator mutationMutex -> operationMutex -> repository mutex.
        requireMigrationTargetEnabled(target)
        if (target.sourceKey == null) {
            migrationHandler.migrate(mangaId, target) { commit ->
                shared.operationMutex.withLock {
                    requireMigrationTargetEnabled(target)
                    commit()
                }
            }
        } else {
            migrateExtensionPublicationV2(mangaId, target)
        }
        shared.operationMutex.withLock { core.rebuildSnapshot(errorMessage = null) }
    }

    private suspend fun requireMigrationTargetEnabled(target: BrowseManga) {
        val sourceKey = target.sourceKey
        val stored = if (sourceKey == null) {
            keyValueStore.getString(core.sourceEnabledKey(target.sourceId))
        } else {
            keyValueStore.getString(core.sourceEnabledV2Key(sourceKey))
        }
        check(stored?.toBooleanStrictOrNull() ?: true) { "The target source is disabled; nothing was changed" }
    }

    /**
     * Moves an extension-backed library title to another exact source publication: the same row
     * (categories, tracking, notes) is re-bound, and every chapter that has a counterpart keeps
     * its read mark, page and history under the target's unit identity.
     */
    private suspend fun migrateExtensionPublicationV2(mangaId: Long, target: BrowseManga) {
        val repository = checkNotNull(portableRepository) { "Library storage is unavailable" }
        val targetKey = requireNotNull(target.sourceKey)
        val targetRemoteId = requireNotNull(target.remotePublicationId) { "The target has no publication id" }
        val before = repository.currentSnapshot
        val manga = before.mangas.firstOrNull { it.id == mangaId }
            ?: throw IllegalArgumentException("Unknown manga: $mangaId")
        val current = decodeExtensionLibraryPublicationUrl(manga.url)
        require(manga.source == dev.shinsou.kmp.domain.model.LOCAL_SOURCE_ID && current != null) {
            "Only an extension-backed title can migrate to an extension source"
        }
        require(current.sourceKey != targetKey || current.remotePublicationId != targetRemoteId) {
            "The target is the title's current source publication"
        }
        // The runtime the chapters are read from. A package update or runtime reload between two
        // pages would make the next page come from a different version, and mixed pages must never
        // become a plan: every read and the commit require this same runtime.
        val pinnedTarget = checkNotNull(publications.extensionSourceV2(targetKey)) {
            "The target source is not installed; nothing was changed"
        }
        suspend fun requireSameTargetRuntime() {
            val live = publications.extensionSourceV2(targetKey)
            check(live != null && live.sameRuntimeAs(pinnedTarget)) {
                "The target source changed while its chapters were read; nothing was changed"
            }
        }
        val units = readEveryMigrationUnit { page ->
            publications.extensionMigrationUnitsV2(targetKey, targetRemoteId, page).also { requireSameTargetRuntime() }
        }
        check(units.isNotEmpty()) { "The target source returned no chapters" }
        val details = try {
            publications.extensionDetailsV2(targetKey, targetRemoteId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (logged: Throwable) {
            // the catalogue row the user picked still names and pictures the title
            Log.warn("Plugin", logged) {
                "Fetching extension details failed; falling back to the catalogue row"
            }
            null
        }
        requireSameTargetRuntime()
        val latest = repository.currentSnapshot
        val plan = dev.shinsou.kmp.plugin.v2.planExtensionLibraryMigrationV2(
            oldChapters = latest.chapters.filter { it.mangaId == mangaId },
            targetSourceKey = targetKey,
            targetRemotePublicationId = targetRemoteId,
            targetUnits = units,
        )
        val targetPublication = dev.shinsou.kmp.domain.model.extensionPublicationKey(targetKey, targetRemoteId)
        // The enabled/installed check and the write are one critical section against
        // setSourceEnabledV2 and uninstalls. The duplicate check is made by the repository inside
        // the same commit, so a row created after the plan (a typed-local row for the same title,
        // say) cannot slip in. Lock order: coordinator mutationMutex -> operationMutex ->
        // repository mutex.
        shared.operationMutex.withLock {
            requireMigrationTargetEnabled(target)
            // The target package may have been uninstalled while its chapters were read; the
            // stored enabled flag can still say true then.
            requireSameTargetRuntime()
            repository.rebindLibraryTitle(
                mangaId = mangaId,
                expectedUrl = manga.url,
                rewrittenChapters = plan.moved,
                removedChapterIds = plan.droppedChapterIds,
                isTargetDuplicate = { row ->
                    row.url == plan.libraryUrl ||
                        decodeExtensionLibraryPublicationUrl(row.url)?.publicationKey == targetPublication ||
                        dev.shinsou.kmp.domain.model.decodeTypedLocalPublicationUrl(row.url) == targetPublication
                },
                transform = { row ->
                    row.copy(
                        url = plan.libraryUrl,
                        title = details?.title?.takeIf(String::isNotBlank) ?: target.title,
                        thumbnailUrl = details?.thumbnailUrl ?: target.thumbnailUrl ?: row.thumbnailUrl,
                        author = details?.author ?: target.author,
                        artist = details?.artist ?: target.artist,
                        description = details?.description ?: target.description,
                        genre = details?.genre ?: target.genre,
                    )
                },
            )
        }
    }

    private fun mapBrowseManga(source: CatalogueSource, mangas: List<SManga>): List<BrowseManga> {
        val mapped = ArrayList<BrowseManga>(mangas.size)
        for (manga in mangas) mapped += manga.toBrowseManga(source)
        return mapped
    }

    private fun SManga.toBrowseManga(source: CatalogueSource): BrowseManga {
        val resolvedThumbnail = thumbnailUrl?.let { resolveSourceAsset(source.baseUrl, it) }
        return BrowseManga(
            sourceId = source.id,
            url = url,
            title = title,
            // Keep the source URL inert. The UI resolves it only through loadPluginThumbnail,
            // whose exact-source content policy strips cookies, authorization and proxy secrets.
            thumbnailUrl = resolvedThumbnail,
            thumbnailHeaders = emptyMap(),
            author = author ?: artist,
        )
    }

    private fun resolveSourceAsset(baseUrl: String, value: String): String = when {
        value.startsWith("https://") || value.startsWith("http://") -> value
        value.startsWith("//") -> baseUrl.substringBefore(':') + ":" + value
        value.startsWith('/') -> {
            val scheme = baseUrl.substringBefore("://", "https")
            val authority = baseUrl.substringAfter("://", baseUrl).substringBefore('/')
            "$scheme://$authority$value"
        }
        else -> baseUrl.trimEnd('/') + "/" + value.trimStart('/')
    }
}

/**
 * Every unit page of a migration target, or an error: an incomplete chapter list would read as
 * "no counterpart" and drop read chapters, so a scan that cannot finish changes nothing.
 *
 * The list is read twice and must come back the same: a chapter removed while numbered pages are
 * read shifts the later pages, so one chapter slips past unread without any page repeating. Any
 * change during either read makes the two lists differ.
 */
internal suspend fun readEveryMigrationUnit(
    fetch: suspend (Int) -> dev.shinsou.kmp.plugin.v2.PagedResultV2<dev.shinsou.kmp.plugin.v2.RemoteUnitV2>,
): List<dev.shinsou.kmp.plugin.v2.RemoteUnitV2> {
    val first = scanMigrationUnits(fetch)
    val second = scanMigrationUnits(fetch)
    // Everything the chapter matcher reads: a title or number changed between the reads would match
    // the old chapters against a list neither read fully saw.
    check(first.map { Triple(it.remoteId, it.title, it.number) } == second.map { Triple(it.remoteId, it.title, it.number) }) {
        "The target source's chapter list changed while it was read; nothing was changed"
    }
    return second
}

private suspend fun scanMigrationUnits(
    fetch: suspend (Int) -> dev.shinsou.kmp.plugin.v2.PagedResultV2<dev.shinsou.kmp.plugin.v2.RemoteUnitV2>,
): List<dev.shinsou.kmp.plugin.v2.RemoteUnitV2> {
    val units = mutableListOf<dev.shinsou.kmp.plugin.v2.RemoteUnitV2>()
    val seen = HashSet<String>()
    var page = 0
    while (true) {
        val result = fetch(page)
        // A unit seen on an earlier page means the pages moved while they were read (an offset
        // shifted): a unit may have slipped past unread, and its progress would be dropped.
        check(result.items.all { seen.add(it.remoteId) }) {
            "The target source listed a chapter twice while it was read; nothing was changed"
        }
        units += result.items
        // An empty page that says more follow would end the scan early.
        check(result.items.isNotEmpty() || !result.hasNextPage) {
            "The target source returned an empty chapter page before its last one; nothing was changed"
        }
        if (!result.hasNextPage) return units
        check(++page < MAX_MIGRATION_UNIT_PAGES) {
            "The target source lists more chapter pages than migration reads; nothing was changed"
        }
    }
}
