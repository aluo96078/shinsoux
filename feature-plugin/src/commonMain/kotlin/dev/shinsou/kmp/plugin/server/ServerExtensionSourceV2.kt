@file:OptIn(ExtensionImplementationApi::class)

package dev.shinsou.kmp.plugin.server

import dev.shinsou.kmp.domain.content.ContentKind
import dev.shinsou.kmp.domain.model.SourceKey
import dev.shinsou.kmp.plugin.model.PluginInstallKeys
import dev.shinsou.kmp.plugin.v2.BrowseFilterListV2
import dev.shinsou.kmp.plugin.v2.BrowseFilterV2
import dev.shinsou.kmp.plugin.v2.BrowseOptionsSchemaV2
import dev.shinsou.kmp.plugin.v2.BrowseOptionsV2
import dev.shinsou.kmp.plugin.v2.ExtensionCapability
import dev.shinsou.kmp.plugin.v2.ExtensionImplementationApi
import dev.shinsou.kmp.plugin.v2.ExtensionPackageRuntimeV2
import dev.shinsou.kmp.plugin.v2.ExtensionPackageV2
import dev.shinsou.kmp.plugin.v2.ExtensionSourceV2
import dev.shinsou.kmp.plugin.v2.HttpMethodV2
import dev.shinsou.kmp.plugin.v2.ImagePageV2
import dev.shinsou.kmp.plugin.v2.ImmutableExtensionPackageRuntimeV2
import dev.shinsou.kmp.plugin.v2.LoginCredentialsV2
import dev.shinsou.kmp.plugin.v2.LoginResultV2
import dev.shinsou.kmp.plugin.v2.MAX_PAGE_ITEMS
import dev.shinsou.kmp.plugin.v2.PagedResultV2
import dev.shinsou.kmp.plugin.v2.PreferenceV2
import dev.shinsou.kmp.plugin.v2.RemotePublicationV2
import dev.shinsou.kmp.plugin.v2.RemoteRequestPlanV2
import dev.shinsou.kmp.plugin.v2.RemoteUnitV2
import dev.shinsou.kmp.plugin.v2.SourceDescriptorV2
import dev.shinsou.kmp.plugin.v2.TextChunkStreamV2
import dev.shinsou.kmp.plugin.v2.UnitContentPayload
import dev.shinsou.kmp.plugin.v2.UnitContentResultV2
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** The v2 source key of a server (ADR-0014 §4); [SourceKey.legacyLongId] uses the shared projection. */
internal fun serverSourceKey(config: ServerSourceConfig): SourceKey {
    val packageId = ServerSourceIdentity.packageId(config)
    return SourceKey(
        packageId = packageId,
        sourceId = ServerSourceIdentity.SOURCE_ID,
        legacyLongId = PluginInstallKeys.projectedSourceId(packageId, ServerSourceIdentity.SOURCE_ID),
    )
}

/** The package and its one source for [config]; image pages only until P2 adds whole files. */
internal fun serverPackageDescriptor(config: ServerSourceConfig, catalog: ServerCatalog): ExtensionPackageV2 {
    val capabilities = buildSet {
        add(ExtensionCapability.CATALOGUE)
        add(ExtensionCapability.BROWSE)
        add(ExtensionCapability.METADATA)
        add(ExtensionCapability.UNITS)
        add(ExtensionCapability.CONTENT)
        if (catalog.supportsLatest) add(ExtensionCapability.LATEST)
        if (catalog.supportsSearch) add(ExtensionCapability.SEARCH)
    }
    val source = SourceDescriptorV2(
        sourceKey = serverSourceKey(config),
        displayName = config.displayName,
        languageTag = "all",
        supportedContentKinds = setOf(ContentKind.IMAGE_SEQUENCE),
        capabilities = capabilities,
        baseUrl = config.baseUrl,
    )
    return ExtensionPackageV2(
        contractVersion = ExtensionPackageV2.CURRENT_CONTRACT_VERSION,
        packageId = source.sourceKey.packageId,
        version = SERVER_RUNTIME_VERSION,
        displayName = config.displayName,
        sources = listOf(source),
        capabilities = capabilities,
        supportedContentKinds = source.supportedContentKinds,
    )
}

/**
 * A host-owned runtime for one server; installed with `PluginManager.installExtensionRuntimeV2`.
 * [urls] is the server's client, which judges every URL the source hands to the app.
 */
internal fun serverPackageRuntime(config: ServerSourceConfig, catalog: ServerCatalog, urls: ServerHttpClient): ExtensionPackageRuntimeV2 {
    val descriptor = serverPackageDescriptor(config, catalog)
    return ImmutableExtensionPackageRuntimeV2(descriptor, listOf(ServerExtensionSourceV2(descriptor.sources.single(), catalog, urls)))
}

/**
 * Maps a [ServerCatalog] onto [ExtensionSourceV2] (ADR-0014 §3). Server strings are cleaned and
 * bounded before the v2 contract validates them again; page images are declared with the image
 * wildcard type so the fetcher's magic-number judgement decides the stored type (ADR-0014 §6.2.1).
 *
 * Every URL and identifier leaving here is kept by the app (library rows, download queues, "open
 * in browser"), so none may carry a credential: [urls] swaps a URL key for its placeholder (put
 * back only on the wire), drops cover links it could not request, refuses page links it could
 * not request, and keeps browser links only when they work without a credential.
 */
internal class ServerExtensionSourceV2(
    override val descriptor: SourceDescriptorV2,
    private val catalog: ServerCatalog,
    private val urls: ServerHttpClient,
) : ExtensionSourceV2 {
    private val sourceKey: SourceKey get() = descriptor.sourceKey

    /**
     * Per listing, the server page each of its pages starts from, once a page all of whose
     * entries were left out was skipped over: the app asks for pages one after another and stops
     * at an empty one, so each listing page is the next server page that has anything to show.
     * Asking for the first page starts a new [PagedListing]; a request of an older one records
     * nothing in it.
     */
    private val listings = LinkedHashMap<String, PagedListing>()
    private val listingsLock = Mutex()

    /** Per listing being read, its lock and how many requests hold or wait for it (under [listingsLock]). */
    private val readers = HashMap<String, Pair<Mutex, Int>>()

    private class PagedListing {
        /** Listing page to the server page it starts from; a later page not here cannot be read. */
        val starts = HashMap<Int, Int>()

        /** Whether every page starts at its own number: nothing was ever skipped. */
        fun neverSkipped(): Boolean = starts.all { (page, start) -> page == start }

        /** Keeps the first start recorded for [page], within [MAX_PAGES_PER_LISTING] pages. */
        fun record(page: Int, start: Int) {
            if (page !in starts && starts.size < MAX_PAGES_PER_LISTING) starts[page] = start
        }
    }

    override suspend fun browseOptions(): BrowseOptionsSchemaV2 = BrowseOptionsSchemaV2(filters = sectionFilters())

    override suspend fun getFilterList(): BrowseFilterListV2 = sectionFilters()

    override suspend fun search(query: String, page: Int): PagedResultV2<RemotePublicationV2> =
        query.trim().takeWhole(MAX_QUERY_LENGTH).let { cleaned ->
            skippingEmptyPages("search:$cleaned", page) { catalog.search(cleaned, it).toV2() }
        }

    override suspend fun latest(page: Int): PagedResultV2<RemotePublicationV2> =
        skippingEmptyPages("latest", page) { catalog.latest(it).toV2() }

    override suspend fun browse(options: BrowseOptionsV2, page: Int): PagedResultV2<RemotePublicationV2> {
        val sections = catalog.sections().take(MAX_SECTIONS)
        val selected = options.filters.filterIsInstance<BrowseFilterV2.Select>()
            .firstOrNull { it.name == SECTION_FILTER }
            ?.state
            ?.let(sections::getOrNull)
            ?: sections.firstOrNull()
        return skippingEmptyPages("browse:${selected?.id}", page) { catalog.browse(selected?.id, it).toV2() }
    }

    override suspend fun details(remotePublicationId: String): RemotePublicationV2 =
        catalog.details(remotePublicationId).toV2OrNull() ?: throw refusedId()

    override suspend fun units(remotePublicationId: String, page: Int): PagedResultV2<RemoteUnitV2> =
        skippingEmptyPages("units:$remotePublicationId", page) { serverUnits(remotePublicationId, it) }

    /**
     * The server's own unit page [page], never mapped past a skipped page nor shared with the app's
     * reading of the listing, and refused whole if any unit on it could not be kept: a migration
     * that missed a unit would drop its reading progress.
     */
    override suspend fun migrationUnits(remotePublicationId: String, page: Int): PagedResultV2<RemoteUnitV2> {
        val result = catalog.units(remotePublicationId, page)
        require(result.items.size <= MAX_PAGE_ITEMS) { "Server returned too many units in one page" }
        return PagedResultV2(result.items.map { it.toV2OrNull() ?: throw refusedId() }, result.hasNextPage)
    }

    private suspend fun serverUnits(remotePublicationId: String, page: Int): PagedResultV2<RemoteUnitV2> {
        val result = catalog.units(remotePublicationId, page)
        require(result.items.size <= MAX_PAGE_ITEMS) { "Server returned too many units in one page" }
        // A unit whose id the app may not keep is left out, never the page (nor the pages after it).
        return PagedResultV2(result.items.mapNotNull { it.toV2OrNull() }, result.hasNextPage)
    }

    private fun ServerUnit.toV2OrNull(): RemoteUnitV2? = urls.externalIdOrNull(id)?.let { remoteId ->
        RemoteUnitV2(remoteId, text(title).ifEmpty { remoteId }, webUrl?.let(urls::browserUrl))
    }

    @Suppress("ThrowsCount") // one typed error per content the reader cannot take
    override suspend fun content(remotePublicationId: String, remoteUnitId: String): UnitContentResultV2 {
        val payload = when (val content = catalog.content(remotePublicationId, remoteUnitId)) {
            is ServerUnitContent.Pages -> imageSequence(remoteUnitId, content)
            // The format is named from a fixed list: server text could carry a credential into a saved error.
            is ServerUnitContent.Unsupported -> throw ServerUnsupportedContentException(
                content.format.trim().lowercase().takeIf { it in KNOWN_FORMATS } ?: "unknown",
            )
            // ADR-0014 P2: whole EPUB/CBZ/text files go through the server archive cache.
            is ServerUnitContent.Epub -> throw ServerUnsupportedContentException("epub")
            is ServerUnitContent.ComicArchive -> throw ServerUnsupportedContentException("cbz")
            is ServerUnitContent.PlainText -> throw ServerUnsupportedContentException("txt")
        }
        return UnitContentResultV2(
            schemaVersion = ExtensionPackageV2.CURRENT_CONTRACT_VERSION,
            sourceKey = sourceKey,
            remotePublicationId = remotePublicationId,
            remoteUnitId = remoteUnitId,
            representations = listOf(payload),
        )
    }

    override suspend fun openTextStream(streamId: String): TextChunkStreamV2 =
        throw UnsupportedOperationException("Server sources do not stream text")

    // Server sign-in is the host's add-server flow (ADR-0014 §9), not the plugin login contract.
    override suspend fun login(credentials: LoginCredentialsV2): LoginResultV2 =
        throw UnsupportedOperationException("Server sources sign in from server settings")

    override suspend fun logout(): Unit = throw UnsupportedOperationException("Server sources sign out from server settings")

    override suspend fun preferences(): List<PreferenceV2> = emptyList()

    override suspend fun favorite(remotePublicationId: String, favorite: Boolean): Unit =
        throw UnsupportedOperationException("Server lists are read-only (ADR-0014 §6.7)")

    private suspend fun sectionFilters(): List<BrowseFilterV2> {
        val sections = catalog.sections().take(MAX_SECTIONS)
        if (sections.size < 2) return emptyList()
        return listOf(BrowseFilterV2.Select(SECTION_FILTER, sections.mapIndexed { index, section -> text(section.title).ifEmpty { "Section ${index + 1}" } }, state = 0))
    }

    private fun imageSequence(remoteUnitId: String, content: ServerUnitContent.Pages): UnitContentPayload.ImageSequence {
        require(content.pages.isNotEmpty()) { "The server returned no pages" }
        require(content.pages.size <= MAX_PAGES) { "The server returned too many pages" }
        return UnitContentPayload.ImageSequence(
            schemaVersion = ExtensionPackageV2.CURRENT_CONTRACT_VERSION,
            representationId = "pages",
            sourceKey = sourceKey,
            remoteUnitId = remoteUnitId,
            pages = content.pages.mapIndexed { index, page ->
                ImagePageV2(
                    // The host's own page number: a server's page id may carry a key, and is kept nowhere.
                    resourceId = "page-$index",
                    request = RemoteRequestPlanV2(
                        method = HttpMethodV2.GET,
                        url = urls.externalUrl(page.url) ?: throw ServerHttpException(
                            ServerHttpException.Kind.POLICY,
                            "The server returned a page link that cannot be fetched",
                        ),
                        headerHints = mapOf("accept" to IMAGE_ACCEPT),
                        maxResponseBytes = MAX_PAGE_BYTES,
                    ),
                    mediaType = "image/*",
                )
            },
            progression = content.progression,
        )
    }

    /**
     * [fetch]es listing page [page] from the server page it maps to, then — while what comes back
     * is empty only because its entries were left out and the server has more — the pages after
     * it, at most [MAX_SKIPPED_PAGES] of them. An empty page that says more follow is never
     * returned (the app would read it as the end): running out of pages to skip is an error.
     *
     * Where each page starts is remembered once and never rewritten, so asking for a page again (a
     * retry) reads the same server pages, never into the range the next page already starts at,
     * and the pages after it keep theirs. Asking for the first page starts afresh, unless it ends
     * where the listing's first page already did and the listing never skipped a page (so each of
     * its pages is the server page of that number, as a fresh reading would find): another reader
     * of the same listing then goes on undisturbed, and a reader that would now skip runs into the
     * next page's start and is refused, never past a page. Requests of one listing run one at a
     * time, each reading what the one before it recorded. A later page whose start is no longer
     * known (its listing was dropped, or holds [MAX_PAGES_PER_LISTING] pages), or whose listing is
     * dropped while it is read, is refused rather than guessed: guessing could show entries twice.
     */
    private suspend fun <T> skippingEmptyPages(
        listing: String,
        page: Int,
        fetch: suspend (Int) -> PagedResultV2<T>,
    ): PagedResultV2<T> = oneAtATime(listing) { readListingPage(listing, page, fetch) }

    private suspend fun <R> oneAtATime(listing: String, block: suspend () -> R): R {
        val lock = listingsLock.withLock {
            val (lock, holders) = readers[listing] ?: (Mutex() to 0)
            readers[listing] = lock to holders + 1
            lock
        }
        try {
            return lock.withLock { block() }
        } finally {
            withContext(NonCancellable) {
                listingsLock.withLock {
                    val (held, holders) = readers.getValue(listing)
                    if (holders == 1) readers.remove(listing) else readers[listing] = held to holders - 1
                }
            }
        }
    }

    private suspend fun <T> readListingPage(
        listing: String,
        page: Int,
        fetch: suspend (Int) -> PagedResultV2<T>,
    ): PagedResultV2<T> {
        // Null for the first page: the listing it starts is only known once it has been read.
        val known = if (page <= 0) null else listingsLock.withLock { continuationLocked(listing, page) }
        val start = known?.second ?: page
        val successor = known?.third
        var serverPage = start
        var skipped = 0
        while (true) {
            val result = fetch(serverPage)
            if (result.items.isNotEmpty() || !result.hasNextPage) {
                listingsLock.withLock { recordLocked(listing, known?.first, page, start, serverPage + 1) }
                return result
            }
            if (serverPage + 1 == successor) throw staleListing()
            if (skipped == MAX_SKIPPED_PAGES) {
                throw ServerHttpException(ServerHttpException.Kind.HTTP, "Too many server pages in a row had nothing to show")
            }
            serverPage++
            skipped++
        }
    }

    /** [listing], where [page] starts and where the page after it does (if known); refused when [page]'s start is not known. */
    private fun continuationLocked(listing: String, page: Int): Triple<PagedListing, Int, Int?> {
        val paged = listings[listing] ?: throw staleListing()
        val start = paged.starts[page] ?: throw staleListing()
        keepLocked(listing, paged)
        return Triple(paged, start, paged.starts[page + 1])
    }

    /** Records where [page] and the page after it start; [paged] is null for a first page. */
    private fun recordLocked(listing: String, paged: PagedListing?, page: Int, start: Int, next: Int) {
        val target = if (paged != null) {
            // A listing dropped while its page was read cannot say where the next page starts.
            paged.takeIf { listings[listing] === it } ?: throw staleListing()
        } else {
            listings[listing]?.takeIf {
                it.neverSkipped() && it.starts[page] == start && it.starts[page + 1] == next
            } ?: PagedListing()
        }
        target.record(page, start)
        target.record(page + 1, next)
        keepLocked(listing, target)
    }

    /** Makes [paged] the most recently used [listing], dropping the least recently used past [MAX_PAGED_LISTINGS]. */
    private fun keepLocked(listing: String, paged: PagedListing) {
        listings.remove(listing)
        listings[listing] = paged
        if (listings.size > MAX_PAGED_LISTINGS) listings.remove(listings.keys.first())
    }

    private fun ServerPage<ServerPublication>.toV2(): PagedResultV2<RemotePublicationV2> {
        require(items.size <= MAX_PAGE_ITEMS) { "Server returned too many titles in one page" }
        // A title whose id the app may not keep is left out, never the page (nor the pages after it).
        return PagedResultV2(items.mapNotNull { it.toV2OrNull() }, hasNextPage)
    }

    private fun staleListing(): ServerHttpException =
        ServerHttpException(ServerHttpException.Kind.HTTP, "This list is out of date: reload it from the first page")

    private fun refusedId(): ServerHttpException =
        ServerHttpException(ServerHttpException.Kind.POLICY, "The server returned an identifier that would keep a credential")

    /**
     * Server text as the app keeps it (cached, synced, shown): cleaned, with this server's
     * credentials masked before the length cut can split one; empty when one cannot be masked. The
     * text is checked as cleaned, the text that is kept: dropping a control character, a run of
     * spaces or half a character can join a credential split by one (`pass\u0000word`). The length cut
     * after it only clips the end.
     */
    private fun text(value: String): String = urls.displayText(normalized(value))?.takeWhole(MAX_TEXT).orEmpty()

    private fun ServerPublication.toV2OrNull(): RemotePublicationV2? = urls.externalIdOrNull(id)?.let { remoteId -> toV2(remoteId) }

    private fun ServerPublication.toV2(remoteId: String): RemotePublicationV2 = RemotePublicationV2(
        remoteId = remoteId,
        title = text(title).ifEmpty { remoteId },
        url = webUrl?.let(urls::browserUrl),
        thumbnailUrl = thumbnailUrl?.let(urls::externalUrl),
        author = author?.let(::text)?.ifEmpty { null },
        artist = artist?.let(::text)?.ifEmpty { null },
        description = description?.let(::text)?.ifEmpty { null },
        genre = genres.map(::text).filter(String::isNotEmpty).distinct().take(MAX_GENRES).ifEmpty { null },
        status = status?.trim()?.lowercase()?.takeIf { it in STATUSES },
    )

    companion object {
        const val SECTION_FILTER: String = "Section"
        const val IMAGE_ACCEPT: String = "image/avif,image/webp,image/png,image/jpeg,image/*;q=0.8"
        const val MAX_PAGES: Int = 10_000
        const val MAX_PAGE_BYTES: Long = 64L * 1_024 * 1_024
        private const val MAX_SECTIONS = 100
        private const val MAX_SKIPPED_PAGES = 8
        private const val MAX_PAGED_LISTINGS = 64
        private const val MAX_PAGES_PER_LISTING = 10_000
        private const val MAX_GENRES = 64
        private val STATUSES = setOf("ongoing", "completed", "hiatus", "cancelled")
        private val KNOWN_FORMATS = setOf("pdf", "epub", "cbz", "cbr", "cb7", "cbt", "zip", "rar", "7z", "txt", "mobi", "azw3", "djvu", "html")
        private const val MAX_QUERY_LENGTH = 256
        private const val MAX_TEXT = 512

        /** Drops control characters, collapses whitespace and bounds the length the contract allows. */
        fun clean(value: String): String = normalized(value).takeWhole(MAX_TEXT)

        /** [clean] without the length cut. */
        private fun normalized(value: String): String =
            value.withoutLoneHalves().filterNot(Char::isISOControl).replace(WHITESPACE, " ").trim()

        private val WHITESPACE = Regex("\\s+")
    }
}

internal const val SERVER_RUNTIME_VERSION: String = "1"
