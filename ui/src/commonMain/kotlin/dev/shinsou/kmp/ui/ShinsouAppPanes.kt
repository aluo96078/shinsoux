package dev.shinsou.kmp.ui

import androidx.compose.runtime.key
import dev.shinsou.kmp.data.rowsStillShowing
import dev.shinsou.kmp.data.ShownChapter
import dev.shinsou.kmp.data.chaptersOfShownTitles
import dev.shinsou.kmp.backup.withBackupStatus
import dev.shinsou.kmp.concurrent.runCatchingCancellable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.testTag
import dev.shinsou.kmp.contract.LocalBatchImportLog
import dev.shinsou.kmp.contract.LocalImportResult
import dev.shinsou.kmp.contract.ZipNameEncoding
import dev.shinsou.kmp.contract.LocalImportFailure
import dev.shinsou.kmp.contract.PickedDocument
import dev.shinsou.kmp.contract.LocalBookTextAction
import dev.shinsou.kmp.contract.LocalEpubLayoutReason
import dev.shinsou.kmp.contract.LocalTextSplitQuestion
import dev.shinsou.kmp.domain.model.LOCAL_SOURCE_ID
import dev.shinsou.kmp.ui.components.ShinsouLoadingIndicator
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Book
import androidx.compose.material.icons.outlined.Book
import androidx.compose.material.icons.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlin.coroutines.ContinuationInterceptor
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.shinsou.kmp.backup.AutoBackupEntry
import dev.shinsou.kmp.backup.AutoBackupService
import dev.shinsou.kmp.backup.BackupV2ArchiveSource
import dev.shinsou.kmp.backup.DEFAULT_MAX_ARCHIVE_BYTES
import dev.shinsou.kmp.data.AppSnapshot
import dev.shinsou.kmp.data.ShinsouRepository
import dev.shinsou.kmp.backup.SnapshotBackupService
import dev.shinsou.kmp.backup.createBackupEnvelope
import dev.shinsou.kmp.backup.restoreBackup
import dev.shinsou.kmp.backup.withTranslations
import dev.shinsou.kmp.domain.model.BackupStatus
import dev.shinsou.kmp.domain.model.Category
import dev.shinsou.kmp.domain.model.ChapterPatch
import dev.shinsou.kmp.domain.model.MainSection
import dev.shinsou.kmp.domain.model.Manga
import dev.shinsou.kmp.domain.model.MangaPatch
import dev.shinsou.kmp.domain.model.shouldAskForCategoriesOnFavorite
import dev.shinsou.kmp.local.LOCAL_CONTENT_EXTENSIONS
import dev.shinsou.kmp.local.LOCAL_IMPORTED_DOCUMENT_LIMITS
import dev.shinsou.kmp.domain.model.decodeTypedLocalPublicationUrl
import dev.shinsou.kmp.logging.Log
import dev.shinsou.kmp.backup.shuyue.ShuYueBackupV1Limits
import dev.shinsou.kmp.domain.model.ReadingLocator
import dev.shinsou.kmp.plugin.v2.RemotePublicationV2
import dev.shinsou.kmp.domain.model.decodeExtensionLibraryPublicationUrl
import dev.shinsou.kmp.ui.components.EmptyState
import dev.shinsou.kmp.ui.components.CoverImage
import dev.shinsou.kmp.ui.components.LocalPluginImageLoader
import dev.shinsou.kmp.ui.components.ScreenHeader
import dev.shinsou.kmp.ui.i18n.LocalShinsouStrings
import dev.shinsou.kmp.ui.i18n.StringKey
import dev.shinsou.kmp.ui.i18n.text
import dev.shinsou.kmp.ui.settings.AboutScreen
import dev.shinsou.kmp.ui.settings.BackupScreen
import dev.shinsou.kmp.ui.browse.BrowseBackNavigation
import dev.shinsou.kmp.ui.browse.BrowseHost
import dev.shinsou.kmp.ui.browse.BrowseScreen
import dev.shinsou.kmp.ui.browse.BrowseSourceFilters
import dev.shinsou.kmp.ui.browse.ExtensionLibraryHost
import dev.shinsou.kmp.ui.browse.ExtensionReaderHost
import dev.shinsou.kmp.ui.browse.ExtensionReaderProgressSink
import dev.shinsou.kmp.ui.browse.MAX_COOKIE_FILE_BYTES
import dev.shinsou.kmp.ui.sync.ReviewsEntry
import dev.shinsou.kmp.ui.sync.ShareWithUserDialog
import dev.shinsou.kmp.ui.library.CategoryPickerDialog
import dev.shinsou.kmp.ui.settings.ContentBackupV2Screen
import dev.shinsou.kmp.ui.settings.DownloadsScreen
import dev.shinsou.kmp.ui.library.HistoryScreen
import dev.shinsou.kmp.ui.library.LibraryScreen
import dev.shinsou.kmp.ui.library.MangaDetailScreen
import dev.shinsou.kmp.ui.settings.MoreDestination
import dev.shinsou.kmp.ui.settings.SyncScreen
import dev.shinsou.kmp.ui.settings.syncSummary
import dev.shinsou.kmp.ui.settings.LocalLibraryReplacement
import dev.shinsou.kmp.ui.settings.MoreScreen
import dev.shinsou.kmp.ui.settings.SettingsScreen
import dev.shinsou.kmp.ui.settings.ShuYueMigrationScreen
import dev.shinsou.kmp.ui.browse.SourceLoginDialog
import dev.shinsou.kmp.ui.settings.StatisticsScreen
import dev.shinsou.kmp.ui.translation.TranslationScreen
import dev.shinsou.kmp.ui.library.TrackingSheet
import dev.shinsou.kmp.ui.library.UpdatesScreen
import dev.aluo.shinsoux.generated.resources.Res
import dev.aluo.shinsoux.generated.resources.shinsou_icon
import kotlin.time.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.painterResource
import dev.shinsou.kmp.plugin.contracts.BrowseManga
import dev.shinsou.kmp.plugin.contracts.ContentAcquisition
import dev.shinsou.kmp.contract.ContentCallbacks
import dev.shinsou.kmp.plugin.contracts.ExtensionLibraryBinding
import dev.shinsou.kmp.plugin.contracts.ExtensionPublicationCatalog
import dev.shinsou.kmp.contract.ImportedDocument
import dev.shinsou.kmp.contract.ImportedDocumentLimits
import dev.shinsou.kmp.ui.work.formatWorkBytes
import dev.shinsou.kmp.ui.work.LocalWorkTracker
import dev.shinsou.kmp.ui.work.LocalWorkResult
import dev.shinsou.kmp.contract.LocalWorkKind
import dev.shinsou.kmp.plugin.contracts.SourceAuth
import dev.shinsou.kmp.plugin.contracts.SourceCatalog
import dev.shinsou.kmp.contract.SourceLoginRequest
import dev.shinsou.kmp.plugin.contracts.SourceWebSession
import dev.shinsou.kmp.ui.reader.ReaderVolumeKeyRouter
import dev.shinsou.kmp.ui.library.continueChapter
import dev.shinsou.kmp.ui.library.continueReadingOf
import dev.shinsou.kmp.ui.library.extensionBindingOf
import dev.shinsou.kmp.ui.library.libraryContentType
import dev.shinsou.kmp.ui.library.rememberLibraryContinueReading
import dev.shinsou.kmp.ui.settings.PlatformSecurityCapabilities

// R4-4 (docs/architecture/0006): moved out of ShinsouApp.kt without changing it.

/**
 * Browse state changes during every extension refresh/install. Subscribe only while the login
 * prompt is visible so those updates do not invalidate the entire application composition.
 */
@Composable
internal fun PendingSourceLoginDialog(
    request: SourceLoginRequest,
    catalog: SourceCatalog,
    auth: SourceAuth,
    webSession: SourceWebSession,
) {
    val browseSnapshot by catalog.state.collectAsState()
    val source = request.exactTarget?.sourceKey?.let { exactKey ->
        browseSnapshot.sources.firstOrNull { it.sourceKey == exactKey }
            ?: exactKey.legacyLongId?.let { legacyId ->
                browseSnapshot.sources.firstOrNull { it.sourceKey == null && it.id == legacyId }
            }
    } ?: browseSnapshot.sources.firstOrNull { it.id == request.sourceId }
    if (source?.supportsLogin == true) {
        SourceLoginDialog(
            request = request,
            source = source,
            auth = auth,
            webSession = webSession,
        )
    } else {
        // A queued request can outlive an uninstall, capability change, or source refresh. Never
        // turn such a stale request into a credential dialog.
        LaunchedEffect(request) {
            request.eventId?.let(auth::dismissSourceLoginEvent)
                ?: auth.dismissSourceLoginRequest(request.sourceId)
        }
    }
}

/** What the Browse section reports to the shell, and its extension reader's progress. */
internal data class BrowseSectionHooks(
    val navigation: BrowseBackNavigation,
    val onBackAvailabilityChanged: (Boolean) -> Unit,
    val onParentDismissed: () -> Unit,
    val onReaderVisibilityChanged: (Boolean) -> Unit,
    val onReaderOpening: () -> Unit,
    val onReaderProgress: ExtensionReaderProgressSink,
    val onReaderProgressFlushed: suspend () -> Unit,
    val volumeKeyRouter: ReaderVolumeKeyRouter,
    val library: ExtensionLibraryHost,
)

@Composable
internal fun SectionPane(
    section: MainSection,
    snapshot: AppSnapshot,
    repository: ShinsouRepository,
    appServices: ShinsouAppServices,
    compactChrome: Boolean,
    selectedCategoryId: Long,
    onCategorySelected: (Long) -> Unit,
    selectedLibraryIds: Set<Long>,
    onLibrarySelectionChange: (Set<Long>) -> Unit,
    onOpenManga: (Long) -> Unit,
    onOpenBrowseManga: (BrowseManga) -> Unit,
    onReadChapter: (Long, Long) -> Unit,
    /** Opens a library extension title's page and its chapter (by the source's id) in the reader. */
    onContinueExtensionUnit: (Long, String) -> Unit,
    onOpenMore: (MoreDestination) -> Unit,
    onLibraryTitlesRemoved: (Set<Long>) -> Unit,
    browse: BrowseSectionHooks,
    actions: UserActions,
    workDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    val pluginImages = LocalPluginImageLoader.current
    // Exact extension bindings of typed local rows live in the content store: read off the UI
    // thread, and used by the covers below once known.
    val typedBindings = rememberTypedLocalBindings(
        snapshot,
        library = appServices.browse,
        acquisition = appServices.browse,
        backup = appServices.portableContentBackupV2,
        workDispatcher = workDispatcher,
        active = section != MainSection.BROWSE && section != MainSection.MORE,
    )
    val loadCover: (Manga) -> (suspend () -> ByteArray?)? = { manga -> pluginImages.libraryCover(manga, typedBindings) }
    AnimatedContent(
        targetState = section,
        modifier = Modifier.fillMaxSize(),
        transitionSpec = {
            androidx.compose.animation.fadeIn(tween(140)) togetherWith
                androidx.compose.animation.fadeOut(tween(100))
        },
        label = "main-section",
    ) { current ->
        when (current) {
            MainSection.LIBRARY -> {
                val browseSnapshot by appServices.browse.state.collectAsState()
                val extensionSourceTypes = remember(browseSnapshot.sources) {
                    browseSnapshot.sources.mapNotNull { source ->
                        source.sourceKey?.let { it to source.contentType }
                    }.toMap()
                }
                val legacySourceTypes = remember(browseSnapshot.sources) {
                    browseSnapshot.sources.asSequence()
                        .filter { it.sourceKey == null }
                        .associate { it.id to it.contentType }
                }
                // Follows the repository, not the shell's snapshot: a download finishing or going
                // leaves the latter as it was (DownloadQueueObservation).
                val allLibraryItems = rememberLibraryItems(repository, workDispatcher)
                if (allLibraryItems == null) {
                    LibraryItemsPending()
                    return@AnimatedContent
                }
                val downloadOnly = snapshot.settings.library.downloadOnly
                val libraryItems = remember(allLibraryItems, downloadOnly) {
                    if (downloadOnly) allLibraryItems.filter { it.downloadCount > 0 } else allLibraryItems
                }
                // The title read last on any device, where its reading goes on.
                val continueReading = rememberLibraryContinueReading(
                    snapshot = snapshot,
                    libraryItems = libraryItems,
                    typedBindings = typedBindings,
                    sync = appServices.sync,
                    browse = appServices.browse,
                    workDispatcher = workDispatcher,
                )
                val continueScope = rememberCoroutineScope()
                // The rows acted on are the ones shown here: an id alone may name another title by
                // the time the action runs.
                val shownTitles: (Set<Long>) -> List<Manga> = { ids ->
                    allLibraryItems.filter { it.id in ids }.map { it.libraryManga.manga }
                }
                val stillShown: (Long) -> Boolean = { id ->
                    repository.currentSnapshot.rowsStillShowing(shownTitles(setOf(id))).isNotEmpty()
                }
                // Dialogs opened over the list go with a restore, reset or import.
                val replacement by repository.wholeReplacementRevision.collectAsState()
                val strings = LocalShinsouStrings.current
                val typedPublicationKinds = rememberTypedPublicationKinds(snapshot, appServices.contentFeatures, workDispatcher)
                val legacyExtensionBindings = typedBindings
                val waitingSources = appServices.sync?.state?.collectAsState()?.value?.missingSources.orEmpty()
                key(replacement) {
                    LibraryScreen(
                        items = libraryItems,
                        contentTypes = remember(
                            snapshot.revision,
                            libraryItems,
                            extensionSourceTypes,
                            legacySourceTypes,
                            typedPublicationKinds,
                            legacyExtensionBindings,
                        ) {
                            libraryItems.associate { item ->
                                item.id to libraryContentType(
                                    manga = item.libraryManga.manga,
                                    extensionSourceTypes = extensionSourceTypes,
                                    legacySourceTypes = legacySourceTypes,
                                    legacyExtensionBinding = legacyExtensionBindings::get,
                                    typedPublicationKinds = typedPublicationKinds::get,
                                )
                            }
                        },
                        categories = snapshot.categories.sortedBy { it.sort },
                        settings = snapshot.settings.library,
                        selectedCategoryId = selectedCategoryId,
                        selectedMangaIds = selectedLibraryIds,
                        compactChrome = compactChrome,
                        onCategorySelected = onCategorySelected,
                        onCreateCategory = { name ->
                            actions.committed { repository.createCategory(name) }
                        },
                        onRenameCategory = { category, name ->
                            actions.committed { repository.renameCategory(category.id, name) }
                        },
                        onDeleteCategory = { categoryId -> actions.inStores { repository.deleteCategory(categoryId) } },
                        onReorderCategories = { ids ->
                            actions.inStores { repository.reorderCategories(listOf(Category.Default.id) + ids) }
                        },
                        onSelectionChange = onLibrarySelectionChange,
                        onSettingsChange = { edit ->
                            actions.editSettings(repository) { it.copy(library = edit(it.library)) }
                        },
                        waitingSources = waitingSources,
                        onOpenWaitingSources = { onOpenMore(MoreDestination.Sync) },
                        onOpenManga = { mangaId -> if (stillShown(mangaId)) onOpenManga(mangaId) },
                        onContinueReading = { mangaId ->
                            if (!stillShown(mangaId)) return@LibraryScreen
                            val item = libraryItems.firstOrNull { it.id == mangaId }
                            if (item == null || extensionBindingOf(item.libraryManga.manga, typedBindings) == null) {
                                continueChapter(snapshot, mangaId)?.let { onReadChapter(mangaId, it.id) }
                            } else {
                                // An extension title continues through its page, as its own button
                                // does: the chapter may be one only another device has read.
                                continueScope.launch {
                                    val unitId = continueReading?.takeIf { it.item.id == mangaId }?.extensionUnitId
                                        ?: runCatchingCancellable {
                                            withContext(workDispatcher) {
                                                continueReadingOf(item, snapshot, typedBindings, appServices.browse, strings)
                                            }
                                        }.onFailure { Log.warn("Library", it) { "Reading the chapter to continue failed" } }
                                            .getOrNull()?.extensionUnitId
                                    if (!stillShown(mangaId)) return@launch
                                    if (unitId != null) onContinueExtensionUnit(mangaId, unitId) else onOpenManga(mangaId)
                                }
                            }
                        },
                        continueReading = continueReading,
                        onRefresh = {
                            val ids = snapshot.mangas.filter { it.favorite }.mapTo(linkedSetOf()) { it.id }
                            actions.inStores { appServices.content.refreshLibrary(ids) }
                        },
                        onMarkSelectedRead = { ids ->
                            val titles = shownTitles(ids)
                            actions.inStores { markShownTitlesRead(repository, snapshot.settings.downloads, titles) }
                        },
                        onMoveSelected = { ids, categoryIds ->
                            val titles = shownTitles(ids)
                            actions.inStores { repository.setCategoriesOfShownTitles(titles, categoryIds) }
                        },
                        onDeleteSelected = { ids ->
                            val titles = shownTitles(ids)
                            onLibraryTitlesRemoved(repository.currentSnapshot.rowsStillShowing(titles).mapTo(linkedSetOf()) { it.id })
                            actions.inStores { removeTitles(repository, appServices, titles, workDispatcher) }
                        },
                        loadCoverBytes = loadCover,
                    )
                }
            }
            MainSection.UPDATES -> UpdatesPane(snapshot, repository, appServices, actions, onOpenManga, onReadChapter, loadCover)
            MainSection.HISTORY -> HistoryPane(snapshot, repository, actions, onOpenManga, onReadChapter, loadCover)
            MainSection.BROWSE -> BrowseScreen(
                callbacks = appServices.browse,
                sync = appServices.sync,
                filters = BrowseSourceFilters(
                    showNsfw = snapshot.settings.browse.showNsfwSources,
                    enabledLanguages = snapshot.settings.browse.enabledLanguages,
                    pinnedSourceIds = snapshot.settings.browse.pinnedSourceIds,
                    pinnedSourceKeys = snapshot.settings.browse.pinnedSourceKeys,
                ),
                host = BrowseHost(
                    onOpenManga = onOpenBrowseManga,
                    onSourcePinnedChange = { sourceId, pinned ->
                        actions.inStores {
                            repository.updateSettings { settings ->
                                val pinnedIds = if (pinned) {
                                    settings.browse.pinnedSourceIds + sourceId
                                } else {
                                    settings.browse.pinnedSourceIds - sourceId
                                }
                                settings.copy(browse = settings.browse.copy(pinnedSourceIds = pinnedIds))
                            }
                        }
                    },
                    onSourcePinnedKeyChange = { sourceKey, pinned ->
                        actions.inStores {
                            repository.updateSettings { settings ->
                                val pinnedKeys = if (pinned) {
                                    settings.browse.pinnedSourceKeys + sourceKey
                                } else {
                                    settings.browse.pinnedSourceKeys - sourceKey
                                }
                                settings.copy(browse = settings.browse.copy(pinnedSourceKeys = pinnedKeys))
                            }
                        }
                    },
                    onImportDocument = { acceptedExtensions ->
                        appServices.importDocument(
                            acceptedExtensions = acceptedExtensions,
                            limits = ImportedDocumentLimits(MAX_COOKIE_FILE_BYTES.toLong()),
                        )
                    },
                    onBackAvailabilityChanged = browse.onBackAvailabilityChanged,
                    onParentDismissed = browse.onParentDismissed,
                    onReaderVisibilityChanged = browse.onReaderVisibilityChanged,
                    onReaderOpening = browse.onReaderOpening,
                ),
                reader = ExtensionReaderHost(
                    contentFeatures = appServices.contentFeatures,
                    readerSettings = snapshot.settings.reader,
                    onReaderSettingsChange = { edit ->
                        actions.editSettings(repository) { it.copy(reader = edit(it.reader)) }
                    },
                    copyText = appServices::copyText,
                    openExternalUrl = appServices::openExternalUrl,
                    shareText = appServices::shareText,
                    onReaderProgress = browse.onReaderProgress,
                    onReaderProgressFlushed = browse.onReaderProgressFlushed,
                    volumeKeyRouter = browse.volumeKeyRouter,
                    library = browse.library,
                    workDispatcher = workDispatcher,
                ),
                navigation = browse.navigation,
            )
            MainSection.MORE -> {
                // What an import that did not finish left in the store (docs/architecture/0011 section 3.8): looked at when this screen is
                // shown and each time a work ends, since a cancelled import is what leaves it.
                val running by LocalWorkTracker.shared.state.collectAsState()
                var interruptedBytes by remember { mutableStateOf(0L) }
                LaunchedEffect(running == null) {
                    if (running == null) {
                        interruptedBytes = runCatchingCancellable { withContext(workDispatcher) { appServices.content.interruptedImportBytes() } }
                            .onFailure { Log.warn("Library", it) { "Looking for the data of an unfinished import failed" } }
                            .getOrDefault(0L)
                    }
                }
                MoreScreen(
                downloadCount = pendingDownloadCount(repository, appServices.browse),
                lastBackupLabel = snapshot.backupState.lastFileName,
                syncLabel = syncSummary(appServices.sync),
                incognitoMode = snapshot.settings.security.incognitoMode,
                downloadOnlyMode = snapshot.settings.library.downloadOnly,
                onOpen = onOpenMore,
                localImportInProgress = LocalImportActivity.running || running != null,
                interruptedImportBytes = interruptedBytes,
                onDiscardInterruptedImports = {
                    actions.onUi {
                        val freed = withContext(workDispatcher) { appServices.content.discardInterruptedImports() }
                        interruptedBytes = 0L
                        actions.showMessage(StringKey.INTERRUPTED_IMPORT_DISCARDED, formatWorkBytes(freed))
                    }
                },
                onImportLocal = { syncContentBodies, chooseTextEncoding ->
                    startLocalImport(syncContentBodies, chooseTextEncoding, ZipNameEncoding.AUTO, actions, appServices, workDispatcher, onOpenManga)
                },
                onIncognitoModeChange = { enabled ->
                    actions.inStores {
                        repository.updateSettings { settings ->
                            settings.copy(security = settings.security.copy(incognitoMode = enabled))
                        }
                    }
                },
                onDownloadOnlyModeChange = { enabled ->
                    actions.inStores {
                        repository.updateSettings { settings ->
                            settings.copy(library = settings.library.copy(downloadOnly = enabled))
                        }
                    }
                },
                )
            }
        }
    }
}

/** The Updates page; every action is for the rows it shows ([ShownChapter]). */
@Composable
private fun UpdatesPane(
    snapshot: AppSnapshot,
    repository: ShinsouRepository,
    appServices: ShinsouAppServices,
    actions: UserActions,
    onOpenManga: (Long) -> Unit,
    onReadChapter: (Long, Long) -> Unit,
    loadCover: (Manga) -> (suspend () -> ByteArray?)?,
) {
    val updates = remember(snapshot.revision) { repository.recentUpdates() }
    val replacement by repository.wholeReplacementRevision.collectAsState()
    val shown: (Set<Long>) -> List<ShownChapter> = { ids ->
        updates.filter { it.chapter.id in ids }.map { ShownChapter(it.manga, it.chapter) }
    }
    UpdatesScreen(
        updates = updates,
        allManga = snapshot.mangas,
        allChapters = snapshot.chapters,
        replacement = replacement,
        onRefresh = {
            actions.inStores {
                appServices.content.refreshLibrary(snapshot.mangas.filter { it.favorite }.mapTo(linkedSetOf()) { it.id })
            }
        },
        onOpenManga = { mangaId ->
            if (snapshot.mangas.any { it.id == mangaId && repository.stillShows(it) }) onOpenManga(mangaId)
        },
        onReadChapter = { mangaId, chapterId ->
            if (shown(setOf(chapterId)).any(repository::stillShows)) onReadChapter(mangaId, chapterId)
        },
        onDownloadChapter = { _, chapterId ->
            val rows = shown(setOf(chapterId))
            actions.inStores { downloadShownChapters(repository, appServices.content, rows) }
        },
        onMarkChaptersRead = { chapterIds, read ->
            val rows = shown(chapterIds)
            actions.inStores { markShownChaptersRead(repository, snapshot.settings.downloads, rows, read) }
        },
        onDownloadChapters = { chapterIds ->
            val rows = shown(chapterIds)
            actions.inStores { downloadShownChapters(repository, appServices.content, rows) }
        },
        onDeleteChapterDownloads = { chapterIds ->
            val rows = shown(chapterIds)
            actions.inStores { removeShownChapterDownloads(repository, rows) }
        },
        onToggleChapterBookmarks = { chapterIds ->
            val rows = shown(chapterIds)
            actions.inStores { toggleShownBookmarks(repository, rows) }
        },
        loadCoverBytes = loadCover,
    )
}

/** The History page; every action is for the rows it shows. */
@Composable
private fun HistoryPane(
    snapshot: AppSnapshot,
    repository: ShinsouRepository,
    actions: UserActions,
    onOpenManga: (Long) -> Unit,
    onReadChapter: (Long, Long) -> Unit,
    loadCover: (Manga) -> (suspend () -> ByteArray?)?,
) {
    val history = remember(snapshot.revision) { repository.history() }
    val replacement by repository.wholeReplacementRevision.collectAsState()
    val shown: (Long) -> ShownChapter? = { chapterId ->
        history.firstOrNull { it.chapter.id == chapterId }?.let { ShownChapter(it.manga, it.chapter) }
    }
    HistoryScreen(
        history = history,
        replacement = replacement,
        onOpenManga = { mangaId ->
            if (history.any { it.manga.id == mangaId && repository.stillShows(it.manga) }) onOpenManga(mangaId)
        },
        onResumeChapter = { mangaId, chapterId ->
            if (shown(chapterId)?.let(repository::stillShows) == true) onReadChapter(mangaId, chapterId)
        },
        onDeleteChapterHistory = { chapterId ->
            shown(chapterId)?.let { row -> actions.inStores { repository.deleteShownHistory(row) } }
        },
        onClearHistory = { actions.inStores { repository.clearHistory() } },
        loadCoverBytes = loadCover,
    )
}

@Composable
internal fun PendingMangaDetailPane(
    item: BrowseManga,
    onBack: () -> Unit,
) {
    val strings = LocalShinsouStrings.current
    Column(Modifier.fillMaxSize()) {
        ScreenHeader(
            title = item.title,
            subtitle = strings.text(StringKey.LOADING_TITLE_DETAILS),
            leading = {
                androidx.compose.material3.IconButton(onClick = onBack) {
                    Icon(Icons.Outlined.ArrowBack, strings.text(StringKey.BACK))
                }
            },
        )
        Box(
            Modifier
                .fillMaxSize()
                .padding(24.dp),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                CoverImage(
                    title = item.title,
                    url = item.thumbnailUrl,
                    headers = item.thumbnailHeaders,
                    modifier = Modifier.width(160.dp).aspectRatio(2f / 3f),
                    sourceId = item.sourceId,
                    sourceKey = item.sourceKey,
                )
                ShinsouLoadingIndicator(indicatorModifier = Modifier.size(30.dp), strokeWidth = 3.dp)
                Text(
                    strings.text(StringKey.LOADING_TITLE_DETAILS),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
internal fun DetailPane(
    mangaId: Long,
    snapshot: AppSnapshot,
    repository: ShinsouRepository,
    appServices: ShinsouAppServices,
    wideLayout: Boolean,
    systemBackRequest: Long = 0L,
    onNestedBackAvailabilityChanged: (Boolean) -> Unit = {},
    selectedChapterIds: Set<Long>,
    onSelectionChange: (Set<Long>) -> Unit,
    onBack: () -> Unit,
    onRead: (Long, Long) -> Unit,
    actions: UserActions,
    workDispatcher: CoroutineDispatcher = Dispatchers.Default,
    /**
     * Closes [mangaId]'s page once its unfavorite is stored; the user may have opened another
     * title meanwhile, which stays open.
     */
    onUnfavorited: () -> Unit = onBack,
    /** The title was replaced by another one (a local text cut into other chapters): shows [Long], the new title. */
    onReplaced: (Long) -> Unit = {},
) {
    val pluginImages = LocalPluginImageLoader.current
    val strings = LocalShinsouStrings.current
    val scope = rememberCoroutineScope()
    var trackingSheetVisible by remember(mangaId) { mutableStateOf(false) }
    var categoryPickerVisible by remember(mangaId) { mutableStateOf(false) }
    var shareWithUserVisible by remember(mangaId) { mutableStateOf(false) }
    var handledSystemBackRequest by remember(mangaId) { mutableStateOf(systemBackRequest) }
    val nestedBackAvailable = trackingSheetVisible || categoryPickerVisible
    val currentBackCallback = rememberUpdatedState(onBack)
    val currentNestedBackCallback = rememberUpdatedState(onNestedBackAvailabilityChanged)
    LaunchedEffect(nestedBackAvailable) {
        currentNestedBackCallback.value(nestedBackAvailable)
    }
    DisposableEffect(mangaId) {
        onDispose { currentNestedBackCallback.value(false) }
    }
    LaunchedEffect(systemBackRequest) {
        if (systemBackRequest == handledSystemBackRequest) return@LaunchedEffect
        handledSystemBackRequest = systemBackRequest
        when {
            trackingSheetVisible -> trackingSheetVisible = false
            categoryPickerVisible -> categoryPickerVisible = false
            else -> currentBackCallback.value()
        }
    }
    val manga = snapshot.mangas.firstOrNull { it.id == mangaId }
    if (manga == null) {
        EmptyState(
            strings.text(StringKey.TITLE_NOT_FOUND),
            strings.text(StringKey.THIS_TITLE_MAY_HAVE_BEEN_REMOVED),
            icon = { Icon(Icons.Outlined.Book, null) },
        )
        return
    }
    val chapters = snapshot.chapters.filter { it.mangaId == mangaId }
    val downloads = rememberDownloadQueue(repository).value.filter { it.mangaId == mangaId }
    val coverBinding = rememberExtensionBinding(manga.url, appServices.browse, workDispatcher)
    var refreshingFromSource by remember(mangaId) {
        mutableStateOf(!manga.initialized || chapters.isEmpty())
    }
    fun refreshFromSource() {
        if (refreshingFromSource) return
        refreshingFromSource = true
        actions.onUi {
            try {
                actions.stores { appServices.content.refreshManga(manga.id) }
            } finally {
                refreshingFromSource = false
            }
        }
    }
    LaunchedEffect(mangaId) {
        if (!manga.initialized || chapters.isEmpty()) {
            // The seed detail surface must be committed before extension startup, HTTP and HTML
            // parsing begin. Remote execution itself is dispatched away from Main by the source
            // runtime/coordinator, so the shell and its progress feedback remain responsive.
            withFrameNanos { }
            // This starts true so the very first detail frame already contains progress UI.
            // Clear and immediately re-enter through the guarded action to launch the request.
            refreshingFromSource = false
            refreshFromSource()
        } else if (manga.favorite) {
            // Library titles show their stored details and chapters at once, then pick up source
            // changes quietly on every visit; offline the stored copy simply stays.
            try {
                withContext(workDispatcher) { appServices.content.refreshManga(manga.id) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (logged: Throwable) {
                Log.warn("Library", logged) { "Refreshing the stored title details failed; keeping the stored copy" }
            }
        }
    }
    fun withOriginalUrl(action: (String) -> Unit) {
        scope.launch {
            val resolved = runCatchingCancellable {
                withContext(workDispatcher) { appServices.content.resolveMangaOriginalUrl(manga.id) }
            }
                .onFailure { Log.warn("Library", it) { "Resolving the original web address failed; using the stored one" } }
                .getOrNull()
                ?: manga.url.takeIf { it.startsWith("https://") || it.startsWith("http://") }
            resolved?.let(action)
        }
    }
    // Sharing needs a signed-in account on a server that offers it, and a title the server can know.
    val sync = appServices.sync
    // Reviews need a server that offers them and a title with a portable identity. The row itself
    // loads lazily and hides when the server does not know the work (unless it is in the library).
    val workHashes = rememberSyncWorkHashes(manga, sync, workDispatcher)
    val shareWorkHash = workHashes.share
    val reviewsWorkHash = workHashes.reviews
    // ADR-0005: page-reader chapters translated ahead of reading, through the app-wide queue.
    val mangaTranslation = appServices.mangaTranslation
    val textTranslation = appServices.contentFeatures?.translation
    val prefetchGroup = remember(manga.source, manga.url) { dev.shinsou.kmp.ui.reader.mangaPrefetchGroup(manga) }
    // a work with no settings is translated ahead as it would start by itself in the reader
    val prefetchAppLanguage = dev.shinsou.kmp.ui.i18n.LocalAppLanguage.current
    val prefetchWorkLanguage = rememberSourceLanguage(appServices.browse, manga.source)
    val prefetchEntries by (textTranslation?.prefetch?.entries ?: remember { kotlinx.coroutines.flow.MutableStateFlow(emptyList()) }).collectAsState()
    val mangaPrefetch = remember(prefetchEntries, prefetchGroup) { prefetchEntries.filter { it.group == prefetchGroup } }
    val translationStatus = if (mangaPrefetch.isEmpty()) null else {
        val done = mangaPrefetch.count { it.state == dev.shinsou.kmp.translation.PrefetchState.DONE }
        val failed = mangaPrefetch.count { it.state == dev.shinsou.kmp.translation.PrefetchState.FAILED }
        val running = mangaPrefetch.firstOrNull { it.state == dev.shinsou.kmp.translation.PrefetchState.RUNNING }
        buildString {
            append(strings.text(StringKey.TRANSLATING_AHEAD_X_OF_X_CHAPTERS_DONE, done, mangaPrefetch.size))
            if (running != null) append(" · ").append(running.title)
            if (failed > 0) append(" · ").append(strings.text(StringKey.X_FAILED, failed))
        }
    }
    // Chapters with a stored translation (read translated, or translated ahead), as the list marks them.
    val finishedMangaPrefetch = mangaPrefetch.count { it.state == dev.shinsou.kmp.translation.PrefetchState.DONE }
    var translatedChapterIds by remember(manga.id) { mutableStateOf<Set<Long>>(emptySet()) }
    LaunchedEffect(textTranslation, mangaTranslation, chapters, finishedMangaPrefetch) {
        if (textTranslation == null || mangaTranslation == null || chapters.isEmpty()) return@LaunchedEffect
        val keys = runCatchingCancellable {
            withContext(workDispatcher) { textTranslation.storage.translatedChapterKeys(dev.shinsou.kmp.ui.reader.mangaWorkKey(manga)) }
        }
            .onFailure { Log.warn("Translation", it) { "Reading the translated chapter list failed" } }
            .getOrDefault(emptySet())
        translatedChapterIds = if (keys.isEmpty()) emptySet() else chapters.filter { dev.shinsou.kmp.ui.reader.mangaChapterKey(it) in keys }.mapTo(hashSetOf()) { it.id }
    }
    // What the menu of a local book offers (re-split, read as rich text and why not, upgrade, back to the EPUB) and whether its text is on the
    // device (docs/architecture/0010, 0011 stage S8): looked at again each time a long work ends, so the page is right without being reopened.
    val bookFlags = rememberLocalBookFlags(appServices.content, mangaId, manga.source == LOCAL_SOURCE_ID, workDispatcher)
    val canResplit = bookFlags.canResplit
    val textAction = bookFlags.textAction
    val richTextBlocker = bookFlags.richTextBlocker
    val needsReimport = bookFlags.needsReimport
    val canConvertToText = textAction == LocalBookTextAction.READ_AS_RICH_TEXT && richTextBlocker == null
    var confirming by remember(mangaId) { mutableStateOf<LocalBookTextAction?>(null) }
    var resplitQuestion by remember(mangaId) { mutableStateOf<LocalTextSplitQuestion?>(null) }
    var convertQuestion by remember(mangaId) { mutableStateOf<LocalTextSplitQuestion?>(null) }
    var resplitting by remember(mangaId) { mutableStateOf(false) }
    // Leaving the page gives back what a question about this book kept for its answer (the large book read into a scratch file).
    val contentForDiscard = rememberUpdatedState(appServices.content)
    DisposableEffect(mangaId) {
        onDispose {
            if (resplitQuestion != null || convertQuestion != null) {
                actions.onUi { withContext(workDispatcher) { contentForDiscard.value.discardSplitQuestion(mangaId) } }
            }
        }
    }
    // A maintenance of the book runs as a long work: its card shows the stage and a cancel button after a second (docs/architecture/0011
    // stage S8). A cancel (or the system's stop) ends it without a result, and the user is told; nothing is changed by it.
    suspend fun <T> maintainResult(kind: LocalWorkKind, block: suspend () -> T): LocalWorkResult<T> =
        LocalWorkTracker.shared.run(kind, manga.title) { withContext(workDispatcher) { block() } }.also { outcome ->
            when (outcome) {
                is LocalWorkResult.Completed -> Unit
                LocalWorkResult.Cancelled -> actions.showMessage(StringKey.WORK_CANCELLED)
                LocalWorkResult.StoppedBySystem -> actions.showMessage(StringKey.WORK_STOPPED_BY_SYSTEM)
            }
        }
    suspend fun <T> maintain(kind: LocalWorkKind, block: suspend () -> T): T? =
        (maintainResult(kind, block) as? LocalWorkResult.Completed)?.value
    MangaDetailScreen(
        manga = manga,
        chapters = chapters,
        downloads = downloads,
        onResplit = if (canResplit) {
            {
                // The question is built from the whole text and the EPUB cut takes a while: no second run starts meanwhile.
                if (!resplitting && !LocalWorkTracker.shared.isRunning) {
                    resplitting = true
                    actions.onUi {
                        try {
                            val asked = maintainResult(LocalWorkKind.RESPLIT) { appServices.content.localTextSplitQuestion(mangaId) }
                            val question = (asked as? LocalWorkResult.Completed)?.value
                            if (asked !is LocalWorkResult.Completed) {
                                // Cancelled (or stopped): nothing more is done, and the user was told.
                            } else if (question != null) {
                                resplitQuestion = question
                            } else {
                                // An EPUB imported as one unit is cut by its navigation: there is nothing to choose, so nothing to ask.
                                val result = maintain(LocalWorkKind.RESPLIT) {
                                    appServices.content.resplitLocalEpub(
                                        mangaId = manga.id,
                                        writeLibrary = { write -> actions.stores { write() } },
                                    )
                                }
                                if (result != null && result.changed) onReplaced(result.mangaId)
                            }
                        } finally {
                            resplitting = false
                        }
                    }
                }
            }
        } else {
            null
        },
        onConvertToText = if (canConvertToText) {
            {
                // The question is built from the whole text of the book: no second run starts meanwhile.
                if (!resplitting && !LocalWorkTracker.shared.isRunning) {
                    resplitting = true
                    actions.onUi {
                        try {
                            convertQuestion = maintain(LocalWorkKind.READ_AS_RICH_TEXT) { appServices.content.localEpubTextSplitQuestion(mangaId) }
                        } finally {
                            resplitting = false
                        }
                    }
                }
            }
        } else {
            null
        },
        onUpgradeToRich = if (textAction == LocalBookTextAction.UPGRADE_TO_RICH_TEXT) {
            { if (!resplitting && !LocalWorkTracker.shared.isRunning) confirming = LocalBookTextAction.UPGRADE_TO_RICH_TEXT }
        } else {
            null
        },
        onRevertToEpub = if (textAction == LocalBookTextAction.BACK_TO_EPUB_LAYOUT) {
            { if (!resplitting && !LocalWorkTracker.shared.isRunning) confirming = LocalBookTextAction.BACK_TO_EPUB_LAYOUT }
        } else {
            null
        },
        resplitBusy = resplitting,
        convertToTextBlockedReason = richTextBlocker?.let { strings.text(it.label()) },
        needsReimport = needsReimport,
        translationStatus = translationStatus,
        translatedChapterIds = translatedChapterIds,
        onTranslateChapters = if (mangaTranslation != null && textTranslation != null) {
            { ids ->
                val sourceName: String? = null
                val jobs = chapters.filter { it.id in ids }.map { chapter ->
                    dev.shinsou.kmp.ui.reader.mangaPrefetchJob(
                        manga = mangaTranslation,
                        translation = textTranslation,
                        work = manga,
                        chapter = chapter,
                        labels = dev.shinsou.kmp.translation.TranslationLabels(manga.title, chapter.name, sourceName),
                        loadPages = { appServices.content.loadReaderChapter(manga.id, chapter.id).pages },
                        workLanguage = prefetchWorkLanguage, appLanguage = prefetchAppLanguage,
                    )
                }
                onSelectionChange(emptySet())
                scope.launch { textTranslation.prefetch.enqueue(jobs) }
            }
        } else {
            null
        },
        refreshingFromSource = refreshingFromSource || resplitting,
        wideLayout = wideLayout,
        selectedChapterIds = selectedChapterIds,
        onSelectionChange = onSelectionChange,
        onBack = onBack,
        onToggleFavorite = {
            actions.onUi {
                if (repository.currentSnapshot.mangas.any { it.id == manga.id && it.favorite }) {
                    // Downloads first: a title whose downloads stay is still in the library, to try again.
                    val removal = actions.stores { removeFromLibraryWithDownloads(repository, listOf(manga)) }
                    removal.failure?.let { throw it }
                    if (removal.removed.isNotEmpty()) {
                        categoryPickerVisible = false
                        onUnfavorited()
                    }
                } else {
                    actions.stores { repository.toggleMangaFavorite(manga.id) }
                    val current = repository.currentSnapshot
                    if (shouldAskForCategoriesOnFavorite(
                            configuredCategoryId = current.settings.library.defaultCategoryId,
                            availableCategoryIds = current.categories.map { it.id },
                        )
                    ) {
                        categoryPickerVisible = true
                    }
                }
            }
        },
        onRefresh = ::refreshFromSource,
        onShare = { withOriginalUrl { appServices.shareText(manga.title, it) } },
        onShareWithUser = if (shareWorkHash != null) ({ shareWithUserVisible = true }) else null,
        reviewsEntry = if (sync != null && reviewsWorkHash != null) ({
            ReviewsEntry(sync, reviewsWorkHash, manga.title, manga.favorite)
        }) else null,
        onOpenWeb = { withOriginalUrl(appServices::openExternalUrl) },
        onOpenTracking = {
            if (appServices.tracking != null) {
                trackingSheetVisible = true
            } else {
                snapshot.tracks.firstOrNull { it.mangaId == manga.id }?.remoteUrl?.takeIf { it.isNotBlank() }
                    ?.let(appServices::openExternalUrl)
            }
        },
        onUpdateNotes = { notes -> actions.inStores { repository.patchManga(manga.id, MangaPatch(notes = notes)) } },
        onChapterFlagsChange = { edit ->
            // Applied inside the write to the flags stored then: two quick changes both stay.
            actions.inStores { repository.updateManga(manga.id) { stored -> stored.copy(chapterFlags = edit(stored.chapterFlags)) } }
        },
        onExcludedScanlatorsChange = { excluded ->
            actions.inStores { repository.patchManga(manga.id, MangaPatch(excludedScanlators = excluded)) }
        },
        onReadChapter = { onRead(manga.id, it) },
        onMarkChaptersRead = { ids, read ->
            val shown = snapshot.chaptersOfShownTitles(listOf(manga)).filter { it.chapter.id in ids }
            actions.inStores { markShownChaptersRead(repository, snapshot.settings.downloads, shown, read) }
        },
        onBookmarkChapters = { ids, bookmark ->
            actions.inStores { ids.forEach { repository.patchChapter(it, ChapterPatch(bookmark = bookmark)) } }
        },
        onDownloadChapters = { ids ->
            actions.inStores { ids.forEach { appServices.content.enqueueDownload(manga.id, it) } }
        },
        onDeleteChapters = { ids ->
            actions.inStores {
                repository.currentSnapshot.downloadQueue.filter { it.chapterId in ids }.forEach {
                    appServices.content.removeDownload(it.id)
                }
            }
        },
        loadCoverBytes = coverBinding?.let { pluginImages.load(it.sourceKey, manga.thumbnailUrl) }
            ?: pluginImages.load(manga.source, manga.thumbnailUrl),
    )

    resplitQuestion?.let { question ->
        ResplitDialog(
            question = question,
            onDismiss = {
                resplitQuestion = null
                actions.onUi { withContext(workDispatcher) { appServices.content.discardSplitQuestion(mangaId) } }
            },
            onConfirm = { choice ->
                resplitQuestion = null
                resplitting = true
                actions.onUi {
                    try {
                        val result = maintain(LocalWorkKind.RESPLIT) {
                            appServices.content.resplitLocalText(
                                mangaId = manga.id,
                                choice = choice,
                                writeLibrary = { write -> actions.stores { write() } },
                            )
                        }
                        // The title was replaced by another one: its page is shown instead of this one.
                        if (result != null && result.changed) onReplaced(result.mangaId)
                    } finally {
                        resplitting = false
                    }
                }
            },
        )
    }

    convertQuestion?.let { question ->
        ResplitDialog(
            question = question,
            onDismiss = {
                convertQuestion = null
                actions.onUi { withContext(workDispatcher) { appServices.content.discardSplitQuestion(mangaId) } }
            },
            onConfirm = { choice ->
                convertQuestion = null
                resplitting = true
                actions.onUi {
                    try {
                        val result = maintain(LocalWorkKind.READ_AS_RICH_TEXT) {
                            appServices.content.convertLocalEpubToText(
                                mangaId = manga.id,
                                choice = choice,
                                writeLibrary = { write -> actions.stores { write() } },
                            )
                        }
                        // The EPUB left the library for its text: that title's page is shown instead of this one.
                        if (result != null && result.changed) onReplaced(result.mangaId)
                    } finally {
                        resplitting = false
                    }
                }
            },
            intro = strings.text(StringKey.READ_AS_TEXT_INTRO, question.documentName),
            confirmLabel = strings.text(StringKey.READ_AS_TEXT_CONFIRM),
        )
    }

    confirming?.let { action ->
        val upgrade = action == LocalBookTextAction.UPGRADE_TO_RICH_TEXT
        AlertDialog(
            onDismissRequest = { confirming = null },
            title = { Text(strings.text(if (upgrade) StringKey.UPGRADE_TO_RICH_TEXT else StringKey.REVERT_TO_EPUB_LAYOUT)) },
            text = { Text(strings.text(if (upgrade) StringKey.UPGRADE_TO_RICH_TEXT_INTRO else StringKey.REVERT_TO_EPUB_LAYOUT_INTRO, manga.title)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirming = null
                        resplitting = true
                        actions.onUi {
                            try {
                                val result = maintain(if (upgrade) LocalWorkKind.UPGRADE_TO_RICH_TEXT else LocalWorkKind.BACK_TO_EPUB_LAYOUT) {
                                    val write: suspend (suspend () -> Unit) -> Unit = { write -> actions.stores { write() } }
                                    if (upgrade) {
                                        appServices.content.upgradeLocalTextToRich(manga.id, write)
                                    } else {
                                        appServices.content.revertLocalRichToEpub(manga.id, write)
                                    }
                                }
                                // The title was replaced by another one: its page is shown instead of this one.
                                if (result != null && result.changed) onReplaced(result.mangaId)
                            } finally {
                                resplitting = false
                            }
                        }
                    },
                    modifier = Modifier.testTag("confirm-text-action"),
                ) { Text(strings.text(if (upgrade) StringKey.UPGRADE_TO_RICH_TEXT else StringKey.REVERT_TO_EPUB_LAYOUT)) }
            },
            dismissButton = { TextButton(onClick = { confirming = null }) { Text(strings.text(StringKey.CANCEL)) } },
        )
    }

    if (categoryPickerVisible) {
        CategoryPickerDialog(
            categories = snapshot.categories,
            selectedCategoryIds = repository.categoriesForManga(manga.id).mapTo(linkedSetOf()) { it.id },
            title = strings.text(StringKey.SET_CATEGORIES),
            onDismiss = {
                // The title was already added. Cancelling keeps it safely in Default, matching the
                // original mobile flow instead of leaving favorite/category state inconsistent.
                categoryPickerVisible = false
            },
            onConfirm = { categoryIds ->
                actions.onUi {
                    actions.stores { repository.setMangaCategories(manga.id, categoryIds) }
                    categoryPickerVisible = false
                }
            },
        )
    }

    if (shareWithUserVisible && sync != null && shareWorkHash != null) {
        ShareWithUserDialog(
            sync = sync,
            workHash = shareWorkHash,
            title = manga.title,
            onDismiss = { shareWithUserVisible = false },
        )
    }

    val tracking = appServices.tracking
    if (trackingSheetVisible && tracking != null) {
        TrackingSheet(
            manga = manga,
            tracks = snapshot.tracks.filter { it.mangaId == manga.id },
            coordinator = tracking,
            onOpenExternalUrl = appServices::openExternalUrl,
            onDismiss = { trackingSheetVisible = false },
        )
    }
}

/** Takes [titles] out of the library with their downloads ([removeFromLibraryWithDownloads]). */
private suspend fun removeTitles(
    repository: ShinsouRepository,
    appServices: ShinsouAppServices,
    titles: List<Manga>,
    workDispatcher: CoroutineDispatcher,
) {
    val removal = removeFromLibraryWithDownloads(repository, titles)
    withContext(workDispatcher) {
        forgetExtensionTitles(appServices.browse, appServices.browse, appServices.browse, removal.removed)
    }
    removal.failure?.let { throw it }
}

/** Novel titles leaving the library also leave the download queue and the offline copy. */
private suspend fun forgetExtensionTitles(
    library: ExtensionLibraryBinding,
    acquisition: ContentAcquisition,
    publications: ExtensionPublicationCatalog,
    mangas: List<Manga>,
) {
    mangas.forEach { manga ->
        val binding = decodeExtensionLibraryPublicationUrl(manga.url)
            ?: decodeTypedLocalPublicationUrl(manga.url)?.let(library::extensionLibraryBindingV2)
            ?: return@forEach
        runCatchingCancellable {
            acquisition.removeExtensionPublicationDownloadsV2(binding.sourceKey, binding.remotePublicationId)
        }.onFailure { Log.warn("Library", it) { "Removing downloads of a title leaving the library failed" } }
        runCatchingCancellable {
            acquisition.purgeExtensionPublicationContentV2(binding.sourceKey, binding.remotePublicationId)
        }.onFailure { Log.warn("Library", it) { "Purging the offline copy of a title leaving the library failed" } }
        runCatchingCancellable {
            publications.forgetCachedExtensionPublicationV2(binding.sourceKey, binding.remotePublicationId)
        }.onFailure { Log.warn("Library", it) { "Forgetting the cached details of a title leaving the library failed" } }
    }
}

/** Screens that keep their own inner page and take back presses for it first. */
private val NESTED_MORE_DESTINATIONS = setOf(MoreDestination.Settings, MoreDestination.Translation)

@Composable
internal fun MoreDestinationPane(
    destination: MoreDestination,
    snapshot: AppSnapshot,
    repository: ShinsouRepository,
    appServices: ShinsouAppServices,
    securityCapabilities: PlatformSecurityCapabilities,
    autoBackupService: AutoBackupService?,
    wideLayout: Boolean,
    downloadsPaused: Boolean,
    onDownloadsPausedChange: (Boolean) -> Unit,
    onOpenDestination: (MoreDestination) -> Unit,
    systemBackRequest: Long = 0L,
    backGestureProgress: Float = 0f,
    onNestedBackAvailabilityChanged: (Boolean) -> Unit = {},
    onBack: () -> Unit,
    actions: UserActions,
    workDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    val strings = LocalShinsouStrings.current
    var automaticBackups by remember(autoBackupService) {
        mutableStateOf<List<AutoBackupEntry>>(emptyList())
    }
    var settingsNestedBackAvailable by remember(destination) { mutableStateOf(false) }
    var handledSystemBackRequest by remember(destination) { mutableStateOf(systemBackRequest) }
    var openedDownloadWork by remember(destination) { mutableStateOf<String?>(null) }
    val nestedBackAvailable = (destination in NESTED_MORE_DESTINATIONS && settingsNestedBackAvailable) ||
        (destination == MoreDestination.Downloads && openedDownloadWork != null)
    val currentNestedBackCallback = rememberUpdatedState(onNestedBackAvailabilityChanged)
    LaunchedEffect(nestedBackAvailable) {
        currentNestedBackCallback.value(nestedBackAvailable)
    }
    DisposableEffect(destination) {
        onDispose { currentNestedBackCallback.value(false) }
    }
    LaunchedEffect(destination, autoBackupService, snapshot.backupState.lastBackupAt) {
        if (destination == MoreDestination.Backup && autoBackupService != null) {
            automaticBackups = autoBackupService.listBackups()
        }
    }
    LaunchedEffect(systemBackRequest) {
        if (systemBackRequest == handledSystemBackRequest) return@LaunchedEffect
        handledSystemBackRequest = systemBackRequest
        // SettingsScreen owns its detail route and consumes the same request when a
        // section is open.  Do not let this parent observe the transient state change
        // and pop the whole More destination in the same frame; that briefly reveals
        // the parent screen during a return gesture.
        when {
            destination in NESTED_MORE_DESTINATIONS -> Unit
            // Back from one title's chapters returns to the title list first.
            destination == MoreDestination.Downloads && openedDownloadWork != null -> openedDownloadWork = null
            else -> onBack()
        }
    }

    val extensionDownloads by appServices.browse.extensionDownloadsV2.collectAsState()
    // Read only by the Downloads page: the other pages do not recompose on its ticks.
    val downloadQueue = rememberDownloadQueue(repository)
    var backgroundDownloadsRestricted by remember(destination) { mutableStateOf(false) }
    if (destination == MoreDestination.Downloads) {
        // Re-checked while the screen is open, so returning from the system setting updates it.
        LaunchedEffect(appServices) {
            while (true) {
                backgroundDownloadsRestricted = appServices.backgroundDownloadsRestricted()
                kotlinx.coroutines.delay(2_000)
            }
        }
    }
    when (destination) {
        MoreDestination.Downloads -> DownloadsScreen(
            replacement = repository.wholeReplacementRevision.collectAsState().value,
            queue = downloadQueue.value.filter { it.visibleInQueue },
            extensionQueue = extensionDownloads,
            openedWorkKey = openedDownloadWork,
            onOpenWork = { openedDownloadWork = it },
            backgroundRestricted = backgroundDownloadsRestricted,
            onLiftBackgroundRestriction = appServices::openBackgroundDownloadSettings,
            onRetryExtension = { id -> actions.inStores { appServices.browse.retryExtensionDownloadV2(id) } },
            onRemoveExtension = { id -> actions.inStores { appServices.browse.removeExtensionDownloadV2(id) } },
            mangaById = snapshot.mangas.associateBy { it.id },
            chapterById = snapshot.chapters.associateBy { it.id },
            paused = downloadsPaused,
            onBack = onBack,
            onPauseChange = { paused ->
                onDownloadsPausedChange(paused)
                actions.inStores {
                    appServices.content.pauseDownloads(paused)
                    appServices.browse.pauseExtensionDownloadsV2(paused)
                }
            },
            onRetry = { id ->
                actions.inStores { appServices.content.retryDownload(id) }
            },
            onRemove = { actions.inStores { appServices.content.removeDownload(it) } },
            onRemoveUnfinished = { actions.inStores { appServices.content.removeUnfinishedDownload(it) } },
            onMove = { id, delta ->
                val ordered = repository.currentSnapshot.downloadQueue
                    .filter { it.visibleInQueue }
                    .sortedBy { it.position }
                    .map { it.id }
                    .toMutableList()
                val current = ordered.indexOf(id)
                // The queue is read live: the row may have gone since the page was drawn.
                if (current < 0) return@DownloadsScreen
                val target = (current + delta).coerceIn(0, ordered.lastIndex)
                if (target != current) {
                    ordered.removeAt(current)
                    ordered.add(target, id)
                    actions.inStores { appServices.content.reorderDownloads(ordered) }
                }
            },
            onClearCompleted = {
                actions.inStores {
                    appServices.content.clearCompletedDownloads()
                    appServices.browse.clearCompletedExtensionDownloadsV2()
                }
            },
        )
        MoreDestination.Statistics -> when (val library = rememberLibraryItems(repository, workDispatcher)) {
            null -> LibraryItemsPending()
            else -> StatisticsScreen(
                library = library,
                chapters = snapshot.chapters,
                tracks = snapshot.tracks,
                categories = snapshot.categories,
                onBack = onBack,
            )
        }
        MoreDestination.Translation -> TranslationScreen(
            translation = appServices.contentFeatures?.translation,
            wideLayout = wideLayout,
            systemBackRequest = systemBackRequest,
            backGestureProgress = if (settingsNestedBackAvailable) backGestureProgress else 0f,
            onBackAvailabilityChanged = { settingsNestedBackAvailable = it },
            onBack = onBack,
        )
        MoreDestination.Settings -> CompositionLocalProvider(
            LocalLibraryReplacement provides repository.wholeReplacementRevision.collectAsState().value,
        ) {
            SettingsScreen(
                settings = snapshot.settings,
                proxyReviewRequired = snapshot.backupState.proxyReviewRequired,
                categories = snapshot.categories.sortedBy { it.sort },
                securityCapabilities = securityCapabilities,
                wideLayout = wideLayout,
                systemBackRequest = systemBackRequest,
                backGestureProgress = if (settingsNestedBackAvailable) backGestureProgress else 0f,
                onBackAvailabilityChanged = { settingsNestedBackAvailable = it },
                onBack = onBack,
                onChange = { edit -> actions.editSettings(repository, edit) },
                onCreateCategory = { name ->
                    actions.committed { repository.createCategory(name) }
                },
                onRenameCategory = { category, name ->
                    actions.committed { repository.renameCategory(category.id, name) }
                },
                onDeleteCategory = { categoryId -> actions.inStores { repository.deleteCategory(categoryId) } },
                onReorderCategories = { ids ->
                    actions.inStores { repository.reorderCategories(listOf(Category.Default.id) + ids) }
                },
                authenticate = appServices::authenticate,
                pluginDeveloper = rememberPluginDeveloperControls(
                    trust = appServices.browse,
                    active = destination == MoreDestination.Settings,
                    workDispatcher = workDispatcher,
                    actions = actions,
                ),
            )
        }
        MoreDestination.Backup -> {
            val backupTranslations = remember(appServices) {
                appServices.contentFeatures?.translation?.let { dev.shinsou.kmp.translation.ReaderTranslationBackups(it) }
            }
            BackupScreen(
                replacement = repository.wholeReplacementRevision.collectAsState().value,
            state = snapshot.backupState,
            automaticBackups = automaticBackups,
            onBack = onBack,
            onCreate = {
                actions.onUi {
                    val createdAt = Clock.System.now().toEpochMilliseconds()
                    val name = "shinsou_$createdAt.shinsoubackup"
                    // Only the status fields are written, to the state current then: an option the
                    // user just changed (paid translations) is neither undone nor exported against.
                    repository.withBackupStatus(BackupStatus.CREATING, strings.text(StringKey.BACKUP_WAS_INTERRUPTED)) {
                        val payload = actions.stores {
                            SnapshotBackupService.encode(
                                repository.createBackupEnvelope(createdAt, appVersion = dev.shinsou.kmp.buildinfo.SHINSOU_APP_VERSION)
                                    .withTranslations(backupTranslations, repository.currentSnapshot.backupState),
                            )
                        }
                        // The platform's save dialog belongs to the UI thread.
                        val saved = appServices.exportDocument(name, payload)
                        actions.stores {
                            repository.updateBackupState { current ->
                                current.copy(
                                    status = if (saved) BackupStatus.COMPLETED else BackupStatus.FAILED,
                                    lastBackupAt = if (saved) Clock.System.now().toEpochMilliseconds() else current.lastBackupAt,
                                    lastFileName = if (saved) name else current.lastFileName,
                                    errorMessage = if (saved) null else strings.text(StringKey.BACKUP_EXPORT_WAS_CANCELLED),
                                )
                            }
                        }
                    }
                }
            },
            onRestore = {
                actions.onUi {
                    val document = appServices.importDocument(setOf("json", "shinsoubackup")) ?: return@onUi
                    actions.stores {
                    val reviewedBefore = repository.currentSnapshot.backupState.proxyReviewRequired
                    repository.withBackupStatus(BackupStatus.RESTORING, strings.text(StringKey.RESTORE_WAS_INTERRUPTED)) {
                    val encoded = document.contents.decodeToString()
                    // A format probe: a file that is not a backup envelope is imported as a plain snapshot.
                    val envelope = runCatchingCancellable { SnapshotBackupService.decode(encoded) }.getOrNull()
                    if (envelope != null) {
                        repository.restoreBackup(
                            envelope = envelope,
                            restoredAt = Clock.System.now().toEpochMilliseconds(),
                        )
                        envelope.translations?.let { backup -> backupTranslations?.restore(backup) }
                    } else {
                        repository.importSnapshot(encoded)
                    }
                    repository.updateBackupState {
                        it.copy(
                            status = BackupStatus.COMPLETED,
                            lastRestoreAt = Clock.System.now().toEpochMilliseconds(),
                            lastFileName = document.name,
                        )
                    }
                    }
                    if (!reviewedBefore && repository.currentSnapshot.backupState.proxyReviewRequired) {
                        actions.showMessage(StringKey.RESTORE_DISABLED_THE_PROXY)
                    }
                    }
                }
            },
            onAutomaticChange = { enabled ->
                actions.inStores { repository.updateBackupState { it.copy(automaticEnabled = enabled) } }
            },
            translationOptionsVisible = backupTranslations != null,
            onIncludePaidTranslationsChange = { include ->
                actions.inStores { repository.updateBackupState { it.copy(includePaidTranslations = include) } }
            },
            onIncludeFreeTranslationsChange = { include ->
                actions.inStores { repository.updateBackupState { it.copy(includeFreeTranslations = include) } }
            },
            onIntervalChange = { intervalHours ->
                actions.inStores { repository.updateBackupState { it.copy(intervalHours = intervalHours.coerceAtLeast(1)) } }
            },
            onRetentionChange = { retainedCount ->
                actions.onUi {
                    val retained = actions.stores {
                        repository.updateBackupState { it.copy(retainedBackupCount = retainedCount.coerceAtLeast(1)) }
                        autoBackupService?.enforceRetention()
                    }
                    if (retained != null) automaticBackups = retained
                }
            },
            onCreateAutomatic = {
                actions.onUi {
                    if (autoBackupService != null) {
                        automaticBackups = actions.stores {
                            autoBackupService.createNow()
                            autoBackupService.listBackups()
                        }
                    }
                }
            },
            onRefreshAutomatic = {
                actions.onUi {
                    if (autoBackupService != null) {
                        automaticBackups = actions.stores { autoBackupService.listBackups() }
                    }
                }
            },
            onRestoreAutomatic = { backup ->
                actions.onUi {
                    if (autoBackupService != null) {
                        val reviewedBefore = repository.currentSnapshot.backupState.proxyReviewRequired
                        automaticBackups = actions.stores {
                            autoBackupService.restore(backup.fileName)
                            autoBackupService.listBackups()
                        }
                        if (!reviewedBefore && repository.currentSnapshot.backupState.proxyReviewRequired) {
                            actions.showMessage(StringKey.RESTORE_DISABLED_THE_PROXY)
                        }
                    }
                }
            },
            onReset = { actions.inStores { repository.reset() } },
            onDeleteAutomatic = { backup ->
                actions.onUi {
                    if (autoBackupService != null) {
                        automaticBackups = actions.stores {
                            autoBackupService.delete(backup.fileName)
                            autoBackupService.listBackups()
                        }
                    }
                }
            },
        )
        }
        MoreDestination.ContentBackupV2 -> {
            val controller = appServices.portableContentBackupV2
            if (controller == null) {
                PortabilityUnavailablePane(
                    title = strings.text(StringKey.CONTENT_BACKUP_V2),
                    message = strings.text(
                        StringKey.CONTENT_BACKUP_IS_UNAVAILABLE_UNTIL_THE_SHARED,
                    ),
                    onBack = onBack,
                )
            } else {
                ContentBackupV2Screen(
                    controller = controller,
                    onChooseRestoreArchive = {
                        actions.onUi {
                            val document = appServices.importDocument(
                                acceptedExtensions = setOf("shinsou2"),
                                limits = ImportedDocumentLimits(
                                    maxBytesPerFile = DEFAULT_MAX_ARCHIVE_BYTES,
                                    randomAccessExtensions = setOf("shinsou2"),
                                ),
                            ) ?: return@onUi
                            // The controller owns the document once it is handed over; until then,
                            // a cancelled hop to the store queue must not leave the file open.
                            var handedOver = false
                            try {
                                actions.stores {
                                    handedOver = true
                                    controller.inspectForRestore(
                                        object : BackupV2ArchiveSource {
                                            override val byteSize: Long get() = document.byteSize
                                            override fun read(offset: Long, byteCount: Int): ByteArray =
                                                document.source.read(offset, byteCount)
                                            override fun close() = document.close()
                                        },
                                    )
                                }
                            } finally {
                                if (!handedOver) document.close()
                            }
                        }
                    },
                    onExportReady = { artifact ->
                        // The platform's save dialog belongs to the UI thread.
                        actions.onUi {
                            appServices.exportBinaryDocument(
                                artifact.suggestedFileName,
                                artifact,
                            )
                        }
                    },
                    onOpenShuYueMigration = {
                        onOpenDestination(MoreDestination.ShuYueMigration)
                    },
                    onBack = onBack,
                )
            }
        }
        MoreDestination.ShuYueMigration -> {
            val controller = appServices.shuYueMigration
            if (controller == null) {
                PortabilityUnavailablePane(
                    title = strings.text(StringKey.IMPORT_FROM_SHUYUE),
                    message = strings.text(
                        StringKey.SHUYUE_MIGRATION_IS_UNAVAILABLE_UNTIL_THE_SHARED,
                    ),
                    onBack = onBack,
                )
            } else {
                ShuYueMigrationScreen(
                    controller = controller,
                    onChooseBackup = {
                        actions.onUi {
                            val document = appServices.importDocument(
                                acceptedExtensions = setOf("json"),
                                limits = ImportedDocumentLimits(
                                    ShuYueBackupV1Limits.Default.maxRawBytes.toLong(),
                                ),
                            ) ?: return@onUi
                            actions.stores { controller.inspect(document.contents) }
                        }
                    },
                    onBack = onBack,
                )
            }
        }
        MoreDestination.Sync -> SyncScreen(
            appServices.sync,
            appServices::copyText,
            onBack,
            copySecret = appServices::copySecret,
            kinds = snapshot.settings.sync.kinds,
            onKindsChange = { edit ->
                actions.editSettings(repository) { it.copy(sync = it.sync.copy(kinds = edit(it.sync.kinds))) }
            },
        )
        MoreDestination.About -> AboutScreen(shinsouIconPainter(), onBack, appServices::openExternalUrl)
    }
}

@Composable
private fun PortabilityUnavailablePane(
    title: String,
    message: String,
    onBack: () -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        ScreenHeader(
            title = title,
            leading = {
                androidx.compose.material3.IconButton(onClick = onBack) {
                    Icon(Icons.Outlined.ArrowBack, LocalShinsouStrings.current.text(StringKey.BACK))
                }
            },
        )
        EmptyState(
            title = LocalShinsouStrings.current.text(StringKey.UNAVAILABLE),
            message = message,
            icon = { Icon(Icons.Outlined.Lock, null) },
        )
    }
}

@Composable
internal fun DesktopSidebar(
    selected: MainSection,
    onSelect: (MainSection) -> Unit,
    downloadCount: Int,
    modifier: Modifier = Modifier,
) {
    val strings = LocalShinsouStrings.current
    Surface(
        modifier = modifier,
        color = MaterialTheme.colorScheme.surfaceContainerLow.copy(alpha = 0.96f),
    ) {
        Column(Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 14.dp)) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Image(
                    painter = painterResource(Res.drawable.shinsou_icon),
                    contentDescription = "Shinsou X",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.size(34.dp).clip(RoundedCornerShape(10.dp)),
                )
                Spacer(Modifier.width(10.dp))
                Column {
                    Text("Shinsou X", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                    Text(strings.library, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Spacer(Modifier.size(12.dp))
            navigationItems(strings).forEach { item ->
                val active = selected == item.section
                Surface(
                    onClick = { onSelect(item.section) },
                    shape = RoundedCornerShape(9.dp),
                    color = if (active) MaterialTheme.colorScheme.secondaryContainer else androidx.compose.ui.graphics.Color.Transparent,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                ) {
                    Row(
                        Modifier.padding(horizontal = 11.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Icon(
                            if (active) item.selectedIcon else item.icon,
                            null,
                            Modifier.size(19.dp),
                            tint = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            item.label,
                            style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (item.section == MainSection.MORE && downloadCount > 0) {
                            Surface(shape = RoundedCornerShape(8.dp), color = MaterialTheme.colorScheme.primary) {
                                Text(
                                    downloadCount.coerceAtMost(99).toString(),
                                    color = MaterialTheme.colorScheme.onPrimary,
                                    style = MaterialTheme.typography.labelSmall,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                )
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.weight(1f))
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))
            Text(
                "Shinsou X ${dev.shinsou.kmp.buildinfo.SHINSOU_APP_VERSION}",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(11.dp),
            )
        }
    }
}

/**
 * Whether the picked [documents] are imported as a batch: more than one file, or a ZIP (which may hold any number of books) or a CBZ, whose names the user
 * can have read as another code page from the summary, which only a batch has.
 */
internal fun isBatchImport(documents: List<ImportedDocument>): Boolean =
    documents.size > 1 || documents.singleOrNull()?.name?.substringAfterLast('.', "")?.lowercase() in BATCH_SINGLE_EXTENSIONS

private val BATCH_SINGLE_EXTENSIONS: Set<String> = setOf("zip", "cbz")

/**
 * Picks the files to import and imports them; [zipNameEncoding] is how the names inside a ZIP are read (the user can change it from the summary). Nothing starts
 * while an import or another long work runs (false is returned and nothing was asked of the user); [onPickerStarting] runs on the UI thread just before the picker
 * opens, which is when a request that asked for this (the re-read of the names from the summary) is let go.
 */
@Suppress("LongParameterList") // The services and options a picked import needs; the same arguments the import has everywhere else.
internal fun startLocalImport(
    syncContentBodies: Boolean,
    chooseTextEncoding: Boolean,
    zipNameEncoding: ZipNameEncoding,
    actions: UserActions,
    appServices: ShinsouAppServices,
    workDispatcher: CoroutineDispatcher,
    onOpenManga: (Long) -> Unit,
    onPickerStarting: () -> Unit = {},
): Boolean {
    if (LocalImportActivity.running || LocalWorkTracker.shared.isRunning) return false
    // What a retry from the summary (another code page for the names) keeps of this import's options.
    LocalImportActivity.rememberImportOptions(syncContentBodies, chooseTextEncoding)
    actions.onUi {
        LocalImportActivity.track {
            onPickerStarting()
            // File by file: one that cannot be read (over its size limit...) does not take the others with it.
            val picked = appServices.pickLocalFileResults(
                acceptedExtensions = LOCAL_CONTENT_EXTENSIONS,
                limits = LOCAL_IMPORTED_DOCUMENT_LIMITS,
            )
            importPicked(picked, syncContentBodies, chooseTextEncoding, zipNameEncoding, actions, appServices, workDispatcher, onOpenManga)
        }
    }
    return true
}

/** The documents of what the picker returned that are to be imported; null when there is nothing to import (what is to be told was told here). */
private fun documentsToImport(picked: List<PickedDocument>): List<ImportedDocument>? {
    val documents = picked.filterIsInstance<PickedDocument.Read>().map(PickedDocument.Read::document)
    val rejected = picked.filterIsInstance<PickedDocument.Rejected>()
    // One file that cannot be read is told as it always was (its failure is the import's).
    if (picked.size == 1 && !LocalWorkTracker.shared.isRunning) rejected.firstOrNull()?.let { throw it.error }
    return when {
        picked.isEmpty() -> null
        LocalWorkTracker.shared.isRunning -> {
            // Another long work started while the picker was open: the files are let go, and the user picks again.
            documents.forEach(ImportedDocument::close)
            null
        }
        documents.isEmpty() -> {
            LocalImportActivity.showSummary(LocalBatchImportLog().also { log -> rejected.forEach { log.recordFailed(LocalImportFailure(it.name, it.error)) } })
            null
        }
        else -> documents
    }
}

/** What is done with the files the picker returned: told, imported as a batch, or imported as the one file they are. */
@Suppress("LongParameterList") // The services and options of a picked import.
private suspend fun importPicked(
    picked: List<PickedDocument>,
    syncContentBodies: Boolean,
    chooseTextEncoding: Boolean,
    zipNameEncoding: ZipNameEncoding,
    actions: UserActions,
    appServices: ShinsouAppServices,
    workDispatcher: CoroutineDispatcher,
    onOpenManga: (Long) -> Unit,
) {
    val documents = documentsToImport(picked) ?: return
    val rejected = picked.filterIsInstance<PickedDocument.Rejected>()
    // Parsing runs beside the serial store queue: a large import takes long enough that every library, settings and progress write queued behind it would stall.
    // Its library writes still join the queue, and each title's content commit is part of its write, so a reset or restore cannot run between them.
    val ui = checkNotNull(currentCoroutineContext()[ContinuationInterceptor])
    // Several files, or a ZIP (which may hold several books), are a batch (docs/architecture/0011 section 8): one work
    // in which each book is imported by itself and a summary follows. One file is imported as it always was.
    if (picked.size > 1 || isBatchImport(documents)) {
        importBatch(documents, rejected, syncContentBodies, chooseTextEncoding, zipNameEncoding, ui, workDispatcher, actions, appServices, onOpenManga)
    } else {
        importOne(documents, syncContentBodies, chooseTextEncoding, ui, workDispatcher, actions, appServices, onOpenManga)
    }
}

/** Imports the one file picked, as it always was: its questions are asked, and the title is opened. */
@Suppress("LongParameterList") // The services and options of a picked import.
private suspend fun importOne(
    documents: List<ImportedDocument>,
    syncContentBodies: Boolean,
    chooseTextEncoding: Boolean,
    ui: ContinuationInterceptor,
    workDispatcher: CoroutineDispatcher,
    actions: UserActions,
    appServices: ShinsouAppServices,
    onOpenManga: (Long) -> Unit,
) {
    val outcome = LocalWorkTracker.shared.run(LocalWorkKind.IMPORT, documents.first().name) {
        handOverPickedDocuments(documents, workDispatcher) {
            appServices.content.importLocalDocuments(
                documents = documents,
                syncContentBodies = syncContentBodies,
                writeLibrary = { write -> actions.stores { write() } },
                chooseTextEncoding = { question -> withContext(ui) { LocalImportActivity.chooseTextEncoding(question) } },
                alwaysChooseTextEncoding = chooseTextEncoding,
                chooseTextSplit = { question -> withContext(ui) { LocalImportActivity.chooseTextSplit(question) } },
            )
        }
    }
    when (outcome) {
        is LocalWorkResult.Completed -> {
            outcome.value.firstOrNull()?.let { onOpenManga(it.mangaId) }
            if (outcome.resumedChapters > 0) actions.showMessage(StringKey.WORK_DONE_RESUMED, outcome.resumedChapters)
        }
        LocalWorkResult.Cancelled -> actions.showMessage(StringKey.WORK_CANCELLED_IMPORT)
        LocalWorkResult.StoppedBySystem -> actions.showMessage(StringKey.WORK_STOPPED_BY_SYSTEM)
    }
}

/**
 * Imports [documents] as one tracked work: each book one after another, shown as "book i of N" with its own progress. Each TXT and EPUB is asked
 * about as in a single import (the split preview, which in a batch also offers "the rest automatically"); cancelling that preview skips only that book.
 * It ends with the summary of the books imported, failed and skipped; a book that fails does not stop the others, and cancelling keeps the books already done.
 */
@Suppress("LongParameterList") // What the single-file import below it is given too: the services, the dispatchers and where to go next.
private suspend fun importBatch(
    documents: List<ImportedDocument>,
    rejected: List<PickedDocument.Rejected>,
    syncContentBodies: Boolean,
    chooseTextEncoding: Boolean,
    zipNameEncoding: ZipNameEncoding,
    ui: ContinuationInterceptor,
    workDispatcher: CoroutineDispatcher,
    actions: UserActions,
    appServices: ShinsouAppServices,
    onOpenManga: (Long) -> Unit,
) {
    // The files the picker could not read are failures of this batch, told in its summary with the reason of each.
    val log = LocalBatchImportLog().also { log -> rejected.forEach { log.recordFailed(LocalImportFailure(it.name, it.error)) } }
    val outcome = LocalWorkTracker.shared.run(LocalWorkKind.IMPORT, documents.first().name) {
        handOverPickedDocuments(documents, workDispatcher) {
            appServices.content.importLocalBatch(
                documents = documents,
                log = log,
                syncContentBodies = syncContentBodies,
                writeLibrary = { write -> actions.stores { write() } },
                chooseTextEncoding = { question -> withContext(ui) { LocalImportActivity.chooseTextEncoding(question) } },
                alwaysChooseTextEncoding = chooseTextEncoding,
                zipNameEncoding = zipNameEncoding,
                chooseTextSplit = { question -> withContext(ui) { LocalImportActivity.chooseTextSplit(question) } },
            )
        }
    }
    showBatchOutcome(outcome, log, actions, onOpenManga)
}

/**
 * The book a batch opens at once: the only one, when nothing is to be told. Not when the names inside its archive were read by a guessed legacy code
 * page ([LocalBatchImportLog.guessedNames]): the summary, which lets the user change the code page, is shown instead.
 */
internal fun soleBookToOpen(log: LocalBatchImportLog): LocalImportResult? =
    log.imported.singleOrNull()?.takeIf { log.failed.isEmpty() && log.skipped.isEmpty() && !log.guessedNames }

/** What the user is told when a batch import ends: the book itself when it is the only one and nothing went wrong, else the summary, and how it ended. */
private fun <T> showBatchOutcome(outcome: LocalWorkResult<T>, log: LocalBatchImportLog, actions: UserActions, onOpenManga: (Long) -> Unit) {
    val onlyBook = soleBookToOpen(log)
    when (outcome) {
        is LocalWorkResult.Completed -> {
            if (onlyBook != null) {
                onOpenManga(onlyBook.mangaId)
                // Names that were not flagged as UTF-8 may have been read as the wrong code page even when they read plausibly: the way to read them as another one stays.
                if (log.legacyNames) actions.showMessageWithAction(StringKey.IMPORT_NAME_ENCODING_NOTICE, StringKey.IMPORT_NAME_ENCODING_ACTION) { LocalImportActivity.showSummary(log) }
            } else if (log.total > 0 || log.skipped.isNotEmpty() || log.failed.isNotEmpty()) {
                LocalImportActivity.showSummary(log)
            }
            if (outcome.resumedChapters > 0) actions.showMessage(StringKey.WORK_DONE_RESUMED, outcome.resumedChapters)
        }
        LocalWorkResult.Cancelled -> {
            // The books done stay in the library: the message says how many, and what went wrong with the others is still told.
            if (log.imported.isEmpty()) actions.showMessage(StringKey.WORK_CANCELLED_IMPORT) else actions.showMessage(StringKey.WORK_CANCELLED_IMPORT_BATCH, log.imported.size)
            if (log.failed.isNotEmpty()) LocalImportActivity.showSummary(log)
        }
        LocalWorkResult.StoppedBySystem -> {
            actions.showMessage(StringKey.WORK_STOPPED_BY_SYSTEM)
            if (log.imported.isNotEmpty() || log.failed.isNotEmpty()) LocalImportActivity.showSummary(log)
        }
    }
}
