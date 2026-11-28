package dev.shinsou.kmp.ui.library

import dev.shinsou.kmp.ui.components.ShinsouLoadingIndicator
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Bookmark
import androidx.compose.material.icons.outlined.BookmarkBorder
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Translate
import androidx.compose.material.icons.outlined.FilterList
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.OpenInBrowser
import androidx.compose.material.icons.outlined.People
import androidx.compose.material.icons.outlined.SelectAll
import androidx.compose.material.icons.outlined.Send
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.Sort
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.shinsou.kmp.domain.model.Chapter
import dev.shinsou.kmp.domain.model.ChapterFilterState
import dev.shinsou.kmp.domain.model.DownloadQueueItem
import dev.shinsou.kmp.domain.model.DownloadState
import dev.shinsou.kmp.domain.model.Manga
import dev.shinsou.kmp.ui.components.CoverImage
import dev.shinsou.kmp.ui.components.EmptyState
import dev.shinsou.kmp.ui.components.HairlineDivider
import dev.shinsou.kmp.ui.i18n.LocalShinsouStrings
import dev.shinsou.kmp.ui.core.dismissKeyboardOnMobileBlankTap
import dev.shinsou.kmp.ui.i18n.StringKey
import dev.shinsou.kmp.ui.i18n.text
import dev.shinsou.kmp.ui.reader.readingProgressPageLabel

@Composable
public fun MangaDetailScreen(
    manga: Manga,
    chapters: List<Chapter>,
    downloads: List<DownloadQueueItem>,
    refreshingFromSource: Boolean,
    wideLayout: Boolean,
    selectedChapterIds: Set<Long>,
    onSelectionChange: (Set<Long>) -> Unit,
    onBack: () -> Unit,
    onToggleFavorite: () -> Unit,
    onRefresh: () -> Unit,
    onShare: () -> Unit,
    onShareWithUser: (() -> Unit)? = null,
    reviewsEntry: (@Composable () -> Unit)? = null,
    onOpenWeb: () -> Unit,
    onOpenTracking: () -> Unit,
    onUpdateNotes: (String) -> Unit,
    /** An edit of the title's stored chapter flags: applied to the value current when it is written. */
    onChapterFlagsChange: ((Long) -> Long) -> Unit,
    onExcludedScanlatorsChange: (Set<String>) -> Unit,
    onReadChapter: (Long) -> Unit,
    onMarkChaptersRead: (Set<Long>, Boolean) -> Unit,
    onBookmarkChapters: (Set<Long>, Boolean) -> Unit,
    onDownloadChapters: (Set<Long>) -> Unit,
    onDeleteChapters: (Set<Long>) -> Unit,
    modifier: Modifier = Modifier,
    loadCoverBytes: (suspend () -> ByteArray?)? = null,
    /** Queues the chapters for translation ahead of reading (ADR-0005); null hides it. */
    onTranslateChapters: ((Set<Long>) -> Unit)? = null,
    /** Where translating ahead stands for this title, shown above the chapters. */
    translationStatus: String? = null,
    /** Chapters with a stored translation, marked in the list. */
    translatedChapterIds: Set<Long> = emptySet(),
    /** Cuts a local TXT into other chapters (docs/architecture/0009 section 3.6); null where the title is not one. */
    onResplit: (() -> Unit)? = null,
    /** Reads an EPUB as rich text (docs/architecture/0010 section 3.11); null where the title is not an EPUB that can be. */
    onConvertToText: (() -> Unit)? = null,
    /** Upgrades the plain text an earlier version made of an EPUB to rich text (section 3.10); null for any other title. */
    onUpgradeToRich: (() -> Unit)? = null,
    /** Goes back from a rich text to the EPUB's layout (section 3.11); null for any other title. */
    onRevertToEpub: (() -> Unit)? = null,
    /** The chapters are being prepared for [onResplit] (the preview is not there yet): its menu item shows progress and does not repeat. */
    resplitBusy: Boolean = false,
    /**
     * Why a large EPUB cannot be read as rich text, known without reading it (docs/architecture/0011 stage S8): the menu then shows the entry
     * disabled, with this under it, rather than offering what would be refused. Null when [onConvertToText] decides.
     */
    convertToTextBlockedReason: String? = null,
    /** The text of this book is not on the device (a backup left it out): a notice says to import its original file again. */
    needsReimport: Boolean = false,
) {
    val strings = LocalShinsouStrings.current
    val excludedScanlators = manga.excludedScanlators
    val unreadFilter = manga.unreadFilter
    val bookmarkedFilter = manga.bookmarkedFilter
    val downloadedFilter = manga.downloadedFilter
    val sort = ChapterSortOption.fromFlag(manga.sorting)
    val descending = manga.sortDescending
    val downloadedChapterIds = remember(downloads) {
        downloads.filter { it.state == DownloadState.DOWNLOADED }.mapTo(hashSetOf()) { it.chapterId }
    }
    val availableScanlators = remember(chapters) {
        chapters.mapNotNull(Chapter::scanlator).filter(String::isNotBlank).distinct().sorted()
    }
    val visibleChapters = remember(
        chapters,
        downloadedChapterIds,
        excludedScanlators,
        unreadFilter,
        bookmarkedFilter,
        downloadedFilter,
        sort,
        descending,
    ) {
        chapters.asSequence()
            .filter { chapter -> chapter.scanlator?.takeIf(String::isNotBlank) !in excludedScanlators }
            .filter { unreadFilter.matches(it.read, positiveMatch = false) }
            .filter { bookmarkedFilter.matches(it.bookmark) }
            .filter { downloadedFilter.matches(it.id in downloadedChapterIds) }
            .sortedWith(sort.comparator(descending))
            .toList()
    }
    val duplicateIds = remember(visibleChapters) { duplicateChapterIds(visibleChapters) }
    val redundantDuplicateIds = remember(visibleChapters) { redundantDuplicateChapterIds(visibleChapters) }
    val continueChapter = remember(chapters) {
        val storyOrder = chapters.sortedWith(
            compareByDescending<Chapter> { it.sourceOrder }
                .thenBy { it.chapterNumber }
                .thenBy { it.id },
        )
        storyOrder.firstOrNull { !it.read && it.lastPageRead > 0 }
            ?: storyOrder.firstOrNull { !it.read }
            ?: storyOrder.lastOrNull()
    }
    val continueLabel = when {
        continueChapter == null -> null
        continueChapter.lastPageRead > 0 && !continueChapter.read -> strings.continueReading
        chapters.any { !it.read } -> strings.text(StringKey.START_READING)
        else -> strings.text(StringKey.READ_AGAIN)
    }
    // Only a partially read chapter is "last read"; the next unread chapter keeps the plain label.
    val continueDetail = continueChapter
        ?.takeIf { chapter -> !chapter.read && chapter.lastPageRead > 0 }
        ?.let { chapter ->
            strings.text(
                StringKey.LAST_READ_X,
                "${chapter.name} · ${readingProgressPageLabel(strings, chapter.lastPageRead, null)}",
            )
        }
    val allChapterIds = remember(chapters) { chapters.mapTo(linkedSetOf()) { it.id } }

    val chapterPane: @Composable () -> Unit = {
        ChapterPane(
            manga = manga,
            chapters = visibleChapters,
            allChapterCount = chapters.size,
            downloadedChapterIds = downloadedChapterIds,
            translatedChapterIds = translatedChapterIds,
            availableScanlators = availableScanlators,
            excludedScanlators = excludedScanlators,
            onExcludedScanlatorsChange = onExcludedScanlatorsChange,
            duplicateChapterIds = duplicateIds,
            redundantDuplicateChapterIds = redundantDuplicateIds,
            selectedChapterIds = selectedChapterIds,
            unreadFilter = unreadFilter,
            bookmarkedFilter = bookmarkedFilter,
            downloadedFilter = downloadedFilter,
            sort = sort,
            descending = descending,
            refreshingFromSource = refreshingFromSource,
            onUnreadFilterChange = { state ->
                onChapterFlagsChange { it.withBits(Manga.CHAPTER_UNREAD_MASK, state.unreadBits()) }
            },
            onBookmarkFilterChange = { state ->
                onChapterFlagsChange { it.withBits(Manga.CHAPTER_BOOKMARKED_MASK, state.bookmarkBits()) }
            },
            onDownloadFilterChange = { state ->
                onChapterFlagsChange { it.withBits(Manga.CHAPTER_DOWNLOADED_MASK, state.downloadBits()) }
            },
            onSortChange = { selectedSort ->
                onChapterFlagsChange { it.withBits(Manga.CHAPTER_SORTING_MASK, selectedSort.flag) }
            },
            onToggleSortDirection = {
                // Toggled from the stored direction, so two quick taps go there and back.
                onChapterFlagsChange { flags ->
                    val storedDescending = flags and Manga.CHAPTER_SORT_DIR_MASK == Manga.CHAPTER_SORT_DESC
                    flags.withBits(Manga.CHAPTER_SORT_DIR_MASK, if (storedDescending) Manga.CHAPTER_SORT_ASC else Manga.CHAPTER_SORT_DESC)
                }
            },
            onSelectionChange = onSelectionChange,
            onReadChapter = onReadChapter,
            onMarkChaptersRead = onMarkChaptersRead,
            onBookmarkChapters = onBookmarkChapters,
            onDownloadChapters = onDownloadChapters,
            onTranslateChapters = onTranslateChapters,
            translationStatus = translationStatus,
            onDeleteChapters = onDeleteChapters,
        )
    }

    if (wideLayout) {
        Row(modifier.fillMaxSize()) {
            MangaInfoPane(
                manga = manga,
                loadCoverBytes = loadCoverBytes,
                showBack = false,
                showClose = true,
                onBack = onBack,
                onToggleFavorite = onToggleFavorite,
                onRefresh = onRefresh,
                onShare = onShare,
                onShareWithUser = onShareWithUser,
                onResplit = onResplit,
                onConvertToText = onConvertToText,
                onUpgradeToRich = onUpgradeToRich,
                onRevertToEpub = onRevertToEpub,
                resplitBusy = resplitBusy,
                convertToTextBlockedReason = convertToTextBlockedReason,
                needsReimport = needsReimport,
                reviewsEntry = reviewsEntry,
                onOpenWeb = onOpenWeb,
                onOpenTracking = onOpenTracking,
                onUpdateNotes = onUpdateNotes,
                onDownloadAll = { onDownloadChapters(allChapterIds) },
                hasChapters = allChapterIds.isNotEmpty(),
                continueLabel = continueLabel,
                onContinueReading = continueChapter?.let { chapter -> { onReadChapter(chapter.id) } },
                continueDetail = continueDetail,
                refreshingFromSource = refreshingFromSource,
                scrollable = true,
                modifier = Modifier.width(330.dp).fillMaxHeight(),
            )
            VerticalDivider(Modifier.fillMaxHeight().width(1.dp))
            Box(Modifier.weight(1f).fillMaxHeight()) { chapterPane() }
        }
    } else {
        LazyColumn(
            modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = 96.dp),
        ) {
            item(key = "info") {
                MangaInfoPane(
                    manga = manga,
                    loadCoverBytes = loadCoverBytes,
                    showBack = true,
                    onBack = onBack,
                    onToggleFavorite = onToggleFavorite,
                    onRefresh = onRefresh,
                    onShare = onShare,
                    onShareWithUser = onShareWithUser,
                    onResplit = onResplit,
                    onConvertToText = onConvertToText,
                    onUpgradeToRich = onUpgradeToRich,
                    onRevertToEpub = onRevertToEpub,
                    resplitBusy = resplitBusy,
                    convertToTextBlockedReason = convertToTextBlockedReason,
                    needsReimport = needsReimport,
                    reviewsEntry = reviewsEntry,
                    onOpenWeb = onOpenWeb,
                    onOpenTracking = onOpenTracking,
                    onUpdateNotes = onUpdateNotes,
                    onDownloadAll = { onDownloadChapters(allChapterIds) },
                    hasChapters = allChapterIds.isNotEmpty(),
                    continueLabel = continueLabel,
                    onContinueReading = continueChapter?.let { chapter -> { onReadChapter(chapter.id) } },
                    continueDetail = continueDetail,
                    refreshingFromSource = refreshingFromSource,
                    scrollable = false,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            item(key = "chapters") {
                Box(Modifier.height((visibleChapters.size * 76 + 180).coerceAtMost(1200).dp)) { chapterPane() }
            }
        }
    }
}

@Composable
private fun MangaInfoPane(
    manga: Manga,
    loadCoverBytes: (suspend () -> ByteArray?)?,
    showBack: Boolean,
    showClose: Boolean = false,
    onBack: () -> Unit,
    onToggleFavorite: () -> Unit,
    onRefresh: () -> Unit,
    onShare: () -> Unit,
    onShareWithUser: (() -> Unit)? = null,
    onResplit: (() -> Unit)? = null,
    onConvertToText: (() -> Unit)? = null,
    onUpgradeToRich: (() -> Unit)? = null,
    onRevertToEpub: (() -> Unit)? = null,
    resplitBusy: Boolean = false,
    convertToTextBlockedReason: String? = null,
    needsReimport: Boolean = false,
    reviewsEntry: (@Composable () -> Unit)? = null,
    onOpenWeb: () -> Unit,
    onOpenTracking: () -> Unit,
    onUpdateNotes: (String) -> Unit,
    onDownloadAll: () -> Unit,
    hasChapters: Boolean,
    continueLabel: String?,
    onContinueReading: (() -> Unit)?,
    continueDetail: String? = null,
    refreshingFromSource: Boolean,
    scrollable: Boolean,
    modifier: Modifier = Modifier,
) {
    val strings = LocalShinsouStrings.current
    var editingNotes by remember(manga.id) { mutableStateOf(false) }
    var notesDraft by remember(manga.id, manga.notes) { mutableStateOf(manga.notes) }
    val contentModifier = modifier
        .padding(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 28.dp)
        .then(if (scrollable) Modifier.verticalScroll(rememberScrollState()) else Modifier)
    Column(
        contentModifier,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            if (showBack) {
                IconButton(onClick = onBack) { Icon(Icons.Outlined.ArrowBack, strings.text(StringKey.BACK)) }
            } else if (showClose) {
                IconButton(onClick = onBack) { Icon(Icons.Outlined.Close, strings.close) }
            }
            Spacer(Modifier.weight(1f))
            IconButton(onClick = onRefresh, enabled = !refreshingFromSource) {
                if (refreshingFromSource) {
                    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                } else {
                    Icon(Icons.Outlined.Refresh, strings.refresh)
                }
            }
            IconButton(onClick = onOpenWeb) { Icon(Icons.Outlined.OpenInBrowser, strings.text(StringKey.OPEN_ORIGINAL_PAGE)) }
            IconButton(onClick = onShare) { Icon(Icons.Outlined.Share, strings.share) }
            if (onShareWithUser != null) {
                IconButton(onClick = onShareWithUser) { Icon(Icons.Outlined.Send, strings.text(StringKey.SHARE_WITH_A_USER)) }
            }
            if (listOf(onResplit, onConvertToText, onUpgradeToRich, onRevertToEpub, convertToTextBlockedReason).any { it != null }) {
                var menuVisible by remember { mutableStateOf(false) }
                Box {
                    IconButton(onClick = { menuVisible = true }, modifier = Modifier.testTag("detail-more")) {
                        Icon(Icons.Outlined.MoreVert, strings.text(StringKey.MORE))
                    }
                    DropdownMenu(menuVisible, onDismissRequest = { menuVisible = false }) {
                        if (onResplit != null) {
                            ResplitMenuItem(StringKey.RESPLIT_CHAPTERS, resplitBusy, "detail-resplit") {
                                menuVisible = false
                                onResplit()
                            }
                        }
                        if (onConvertToText != null) {
                            ResplitMenuItem(StringKey.READ_AS_TEXT, resplitBusy, "detail-read-as-text") {
                                menuVisible = false
                                onConvertToText()
                            }
                        }
                        if (onConvertToText == null && convertToTextBlockedReason != null) {
                            // Not offered, and not hidden: the entry is there to say why it cannot be used.
                            DropdownMenuItem(
                                text = {
                                    Column {
                                        Text(strings.text(StringKey.EPUB_READ_AS_TEXT_UNAVAILABLE))
                                        Text(
                                            convertToTextBlockedReason,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                },
                                enabled = false,
                                onClick = {},
                                modifier = Modifier.testTag("detail-read-as-text-unavailable"),
                            )
                        }
                        if (onUpgradeToRich != null) {
                            ResplitMenuItem(StringKey.UPGRADE_TO_RICH_TEXT, resplitBusy, "detail-upgrade-to-rich") {
                                menuVisible = false
                                onUpgradeToRich()
                            }
                        }
                        if (onRevertToEpub != null) {
                            ResplitMenuItem(StringKey.REVERT_TO_EPUB_LAYOUT, resplitBusy, "detail-revert-to-epub") {
                                menuVisible = false
                                onRevertToEpub()
                            }
                        }
                    }
                }
            }
        }
        CoverImage(
            manga.title,
            manga.thumbnailUrl,
            modifier = Modifier.width(186.dp).aspectRatio(2f / 3f),
            loadBytes = loadCoverBytes,
        )
        Spacer(Modifier.height(18.dp))
        Text(
            manga.title,
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            manga.author ?: manga.artist ?: strings.text(StringKey.UNKNOWN_AUTHOR),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(14.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(9.dp)) {
            Button(onClick = onToggleFavorite) {
                Icon(
                    if (manga.favorite) Icons.Filled.Favorite else Icons.Outlined.FavoriteBorder,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(7.dp))
                Text(if (manga.favorite) strings.unfavorite else strings.favorite)
            }
            OutlinedButton(onClick = onOpenTracking) {
                Icon(Icons.Outlined.Sync, null, Modifier.size(18.dp))
                Spacer(Modifier.width(7.dp))
                Text(strings.text(StringKey.TRACK))
            }
        }
        if (hasChapters) {
            Spacer(Modifier.height(9.dp))
            OutlinedButton(
                onClick = onDownloadAll,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Outlined.Download, null, Modifier.size(18.dp))
                Spacer(Modifier.width(7.dp))
                Text(strings.text(StringKey.DOWNLOAD_ALL_CHAPTERS))
            }
        }
        if (continueLabel != null && onContinueReading != null) {
            Spacer(Modifier.height(9.dp))
            OutlinedButton(onClick = onContinueReading, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Filled.PlayArrow, null, Modifier.size(18.dp))
                Spacer(Modifier.width(7.dp))
                Text(continueLabel)
            }
            continueDetail?.let { detail ->
                Spacer(Modifier.height(5.dp))
                Text(
                    detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        if (needsReimport) {
            Spacer(Modifier.height(12.dp))
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.errorContainer,
                modifier = Modifier.fillMaxWidth().testTag("detail-needs-reimport"),
            ) {
                Text(
                    strings.text(StringKey.BOOK_NEEDS_REIMPORT),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.padding(12.dp),
                )
            }
        }
        Spacer(Modifier.height(18.dp))
        manga.genre?.takeIf { it.isNotEmpty() }?.let { genres ->
            LazyRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                items(genres) { genre -> AssistChip(onClick = {}, label = { Text(genre) }) }
            }
            Spacer(Modifier.height(14.dp))
        }
        Text(
            manga.description?.takeIf { it.isNotBlank() } ?: strings.text(StringKey.NO_DESCRIPTION_AVAILABLE),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.fillMaxWidth(),
        )
        if (reviewsEntry != null) {
            Spacer(Modifier.height(14.dp))
            reviewsEntry()
        }
        Spacer(Modifier.height(14.dp))
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.secondaryContainer,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(strings.text(StringKey.NOTES), style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                    IconButton(
                        onClick = {
                            notesDraft = manga.notes
                            editingNotes = true
                        },
                    ) { Icon(Icons.Outlined.Edit, strings.text(StringKey.EDIT_NOTES)) }
                }
                Text(
                    manga.notes.ifBlank { strings.text(StringKey.ADD_A_PRIVATE_NOTE_FOR_THIS_TITLE) },
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (manga.notes.isBlank()) MaterialTheme.colorScheme.onSurfaceVariant
                    else MaterialTheme.colorScheme.onSecondaryContainer,
                )
            }
        }
    }

    if (editingNotes) {
        AlertDialog(
            modifier = Modifier.dismissKeyboardOnMobileBlankTap(),
            onDismissRequest = { editingNotes = false },
            title = { Text(strings.text(StringKey.MANGA_NOTES)) },
            text = {
                OutlinedTextField(
                    value = notesDraft,
                    onValueChange = { notesDraft = it },
                    label = { Text(strings.text(StringKey.NOTES)) },
                    minLines = 4,
                    maxLines = 10,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        onUpdateNotes(notesDraft.trim())
                        editingNotes = false
                    },
                ) { Text(strings.save) }
            },
            dismissButton = { TextButton(onClick = { editingNotes = false }) { Text(strings.cancel) } },
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ChapterPane(
    manga: Manga,
    chapters: List<Chapter>,
    allChapterCount: Int,
    downloadedChapterIds: Set<Long>,
    translatedChapterIds: Set<Long> = emptySet(),
    availableScanlators: List<String>,
    excludedScanlators: Set<String>,
    onExcludedScanlatorsChange: (Set<String>) -> Unit,
    duplicateChapterIds: Set<Long>,
    redundantDuplicateChapterIds: Set<Long>,
    selectedChapterIds: Set<Long>,
    unreadFilter: ChapterFilterState,
    bookmarkedFilter: ChapterFilterState,
    downloadedFilter: ChapterFilterState,
    sort: ChapterSortOption,
    descending: Boolean,
    refreshingFromSource: Boolean,
    onUnreadFilterChange: (ChapterFilterState) -> Unit,
    onBookmarkFilterChange: (ChapterFilterState) -> Unit,
    onDownloadFilterChange: (ChapterFilterState) -> Unit,
    onSortChange: (ChapterSortOption) -> Unit,
    onToggleSortDirection: () -> Unit,
    onSelectionChange: (Set<Long>) -> Unit,
    onReadChapter: (Long) -> Unit,
    onMarkChaptersRead: (Set<Long>, Boolean) -> Unit,
    onBookmarkChapters: (Set<Long>, Boolean) -> Unit,
    onDownloadChapters: (Set<Long>) -> Unit,
    onDeleteChapters: (Set<Long>) -> Unit,
    onTranslateChapters: ((Set<Long>) -> Unit)? = null,
    translationStatus: String? = null,
) {
    val strings = LocalShinsouStrings.current
    var sortMenuVisible by remember { mutableStateOf(false) }
    var scanlatorFilterVisible by remember { mutableStateOf(false) }
    val selectedChapters = chapters.filter { it.id in selectedChapterIds }
    val markSelectedRead = selectedChapters.isEmpty() || selectedChapters.any { !it.read }
    val bookmarkSelected = selectedChapters.isEmpty() || selectedChapters.any { !it.bookmark }
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 14.dp, end = 14.dp, top = 14.dp, bottom = 96.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        stickyHeader {
            Surface(color = MaterialTheme.colorScheme.surface.copy(alpha = 0.98f)) {
                Column(Modifier.fillMaxWidth()) {
                    translationStatus?.let { status ->
                        Text(
                            status,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                        )
                    }
                    if (selectedChapterIds.isNotEmpty()) {
                        Row(
                            Modifier.fillMaxWidth().padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            IconButton(onClick = { onSelectionChange(emptySet()) }) {
                                Icon(Icons.Filled.Check, strings.done)
                            }
                            Text(
                                "${selectedChapterIds.size} ${strings.selected}",
                                style = MaterialTheme.typography.titleLarge,
                                modifier = Modifier.weight(1f),
                            )
                            IconButton(onClick = { onSelectionChange(chapters.mapTo(linkedSetOf()) { it.id }) }) {
                                Icon(Icons.Outlined.SelectAll, strings.text(StringKey.SELECT_ALL_VISIBLE_CHAPTERS))
                            }
                            IconButton(onClick = { onMarkChaptersRead(selectedChapterIds, markSelectedRead) }) {
                                Icon(
                                    Icons.Outlined.CheckCircle,
                                    if (markSelectedRead) strings.markRead else strings.markUnread,
                                )
                            }
                            IconButton(onClick = { onBookmarkChapters(selectedChapterIds, bookmarkSelected) }) {
                                Icon(
                                    if (bookmarkSelected) Icons.Outlined.Bookmark else Icons.Outlined.BookmarkBorder,
                                    if (bookmarkSelected) strings.text(StringKey.BOOKMARK) else strings.text(StringKey.REMOVE_BOOKMARKS),
                                )
                            }
                            IconButton(onClick = { onDownloadChapters(selectedChapterIds) }) {
                                Icon(Icons.Outlined.Download, strings.download)
                            }
                            onTranslateChapters?.let { translate ->
                                IconButton(onClick = { translate(selectedChapterIds) }) {
                                    Icon(Icons.Outlined.Translate, strings.text(StringKey.TRANSLATE_AHEAD))
                                }
                            }
                            IconButton(onClick = { onDeleteChapters(selectedChapterIds) }) {
                                Icon(Icons.Outlined.Delete, strings.delete, tint = MaterialTheme.colorScheme.error)
                            }
                        }
                    } else {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(strings.chapters, style = MaterialTheme.typography.headlineMedium)
                                Text(
                                    if (chapters.size == allChapterCount) {
                                        strings.text(StringKey.X_TOTAL, allChapterCount)
                                    } else {
                                        strings.text(StringKey.X_OF_X, chapters.size, allChapterCount)
                                    },
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            if (redundantDuplicateChapterIds.isNotEmpty()) {
                                IconButton(
                                    onClick = { onMarkChaptersRead(redundantDuplicateChapterIds, true) },
                                ) {
                                    Icon(
                                        Icons.Outlined.ContentCopy,
                                        strings.text(StringKey.MARK_DUPLICATE_CHAPTER_COPIES_READ),
                                        tint = MaterialTheme.colorScheme.tertiary,
                                    )
                                }
                            }
                            Box {
                                IconButton(onClick = { sortMenuVisible = true }) {
                                    Icon(Icons.Outlined.Sort, strings.text(StringKey.SORT_BY_X, strings.text(sort.label)))
                                }
                                DropdownMenu(sortMenuVisible, onDismissRequest = { sortMenuVisible = false }) {
                                    ChapterSortOption.entries.forEach { option ->
                                        DropdownMenuItem(
                                            text = { Text(strings.text(option.label)) },
                                            leadingIcon = if (option == sort) {
                                                { Icon(Icons.Filled.Check, null) }
                                            } else null,
                                            onClick = {
                                                onSortChange(option)
                                                sortMenuVisible = false
                                            },
                                        )
                                    }
                                    DropdownMenuItem(
                                        text = { Text(if (descending) strings.text(StringKey.DESCENDING) else strings.text(StringKey.ASCENDING)) },
                                        onClick = {
                                            onToggleSortDirection()
                                            sortMenuVisible = false
                                        },
                                    )
                                }
                            }
                        }
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                            item {
                                FilterChip(
                                    selected = unreadFilter != ChapterFilterState.DISABLED,
                                    onClick = { onUnreadFilterChange(unreadFilter.next()) },
                                    label = { Text(unreadFilter.label(strings.text(StringKey.UNREAD), strings.text(StringKey.READ))) },
                                )
                            }
                            item {
                                FilterChip(
                                    selected = bookmarkedFilter != ChapterFilterState.DISABLED,
                                    onClick = { onBookmarkFilterChange(bookmarkedFilter.next()) },
                                    label = { Text(bookmarkedFilter.label(strings.text(StringKey.BOOKMARKED), strings.text(StringKey.NOT_BOOKMARKED))) },
                                )
                            }
                            item {
                                FilterChip(
                                    selected = downloadedFilter != ChapterFilterState.DISABLED,
                                    onClick = { onDownloadFilterChange(downloadedFilter.next()) },
                                    label = { Text(downloadedFilter.label(strings.text(StringKey.DOWNLOADED), strings.text(StringKey.NOT_DOWNLOADED))) },
                                )
                            }
                            if (availableScanlators.isNotEmpty()) {
                                item {
                                    FilterChip(
                                        selected = excludedScanlators.isNotEmpty(),
                                        onClick = { scanlatorFilterVisible = true },
                                        label = {
                                            Text(
                                                if (excludedScanlators.isEmpty()) strings.text(StringKey.SCANLATORS)
                                                else strings.text(StringKey.X_HIDDEN, excludedScanlators.size),
                                            )
                                        },
                                        leadingIcon = { Icon(Icons.Outlined.People, null, Modifier.size(17.dp)) },
                                    )
                                }
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                    }
                }
            }
        }
        if (chapters.isEmpty() && refreshingFromSource) {
            item {
                Box(
                    Modifier.fillMaxWidth().height(180.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    ShinsouLoadingIndicator(indicatorModifier = Modifier.size(30.dp), strokeWidth = 3.dp)
                }
            }
        } else if (chapters.isEmpty()) {
            item {
                EmptyState(
                    title = strings.text(StringKey.NO_CHAPTERS),
                    message = strings.text(StringKey.REFRESH_THE_TITLE_OR_CHANGE_THE_CHAPTER),
                    icon = { Icon(Icons.Outlined.FilterList, null, Modifier.size(30.dp)) },
                )
            }
        } else {
            items(
                chapterPresentationItems(chapters),
                key = { entry ->
                    when (entry) {
                        is ChapterPresentationItem.ChapterRow -> "chapter-${entry.chapter.id}"
                        is ChapterPresentationItem.MissingRange -> "gap-${entry.position}"
                    }
                },
            ) { entry ->
                when (entry) {
                    is ChapterPresentationItem.MissingRange -> MissingChapterDivider(entry)
                    is ChapterPresentationItem.ChapterRow -> {
                        val chapter = entry.chapter
                        val selected = chapter.id in selectedChapterIds
                        Surface(
                            shape = RoundedCornerShape(11.dp),
                            color = if (selected) MaterialTheme.colorScheme.primaryContainer
                            else MaterialTheme.colorScheme.surfaceContainerLow,
                            modifier = Modifier.fillMaxWidth().combinedClickable(
                                onLongClick = { onSelectionChange(selectedChapterIds.toggle(chapter.id)) },
                                onClick = {
                                    if (selectedChapterIds.isNotEmpty()) {
                                        onSelectionChange(selectedChapterIds.toggle(chapter.id))
                                    } else {
                                        onReadChapter(chapter.id)
                                    }
                                },
                            ),
                        ) {
                            Row(
                                Modifier.padding(start = 13.dp, top = 10.dp, bottom = 10.dp, end = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(
                                            chapter.name,
                                            style = MaterialTheme.typography.titleMedium,
                                            fontWeight = if (chapter.read) FontWeight.Normal else FontWeight.SemiBold,
                                            color = if (chapter.read) MaterialTheme.colorScheme.onSurfaceVariant
                                            else MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f, fill = false),
                                        )
                                        if (chapter.id in duplicateChapterIds) {
                                            Spacer(Modifier.width(5.dp))
                                            Icon(
                                                Icons.Outlined.ContentCopy,
                                                strings.text(StringKey.DUPLICATE_CHAPTER_NUMBER),
                                                Modifier.size(15.dp),
                                                tint = MaterialTheme.colorScheme.tertiary,
                                            )
                                        }
                                    }
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        chapter.scanlator?.let {
                                            Text(
                                                it,
                                                style = MaterialTheme.typography.labelMedium,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                        if (chapter.lastPageRead > 0 && !chapter.read) {
                                            Text(strings.text(StringKey.PAGE_X, chapter.lastPageRead + 1), style = MaterialTheme.typography.labelMedium)
                                        }
                                    }
                                }
                                if (chapter.bookmark) Icon(Icons.Filled.Favorite, strings.text(StringKey.BOOKMARKED), Modifier.size(17.dp))
                                if (chapter.id in translatedChapterIds) {
                                    Icon(Icons.Outlined.Translate, strings.text(StringKey.TRANSLATED), Modifier.size(17.dp))
                                }
                                if (chapter.id in downloadedChapterIds) {
                                    Icon(Icons.Outlined.Download, strings.text(StringKey.DOWNLOADED), Modifier.size(17.dp))
                                }
                                IconButton(onClick = { onReadChapter(chapter.id) }) {
                                    Icon(Icons.Filled.PlayArrow, strings.text(StringKey.READ_X, chapter.name))
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (scanlatorFilterVisible) {
        AlertDialog(
            modifier = Modifier.dismissKeyboardOnMobileBlankTap(),
            onDismissRequest = { scanlatorFilterVisible = false },
            title = { Text(strings.text(StringKey.SCANLATORS)) },
            text = {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    items(availableScanlators, key = { it }) { scanlator ->
                        FilterChip(
                            selected = scanlator !in excludedScanlators,
                            onClick = {
                                onExcludedScanlatorsChange(
                                    if (scanlator in excludedScanlators) excludedScanlators - scanlator
                                    else excludedScanlators + scanlator,
                                )
                            },
                            label = { Text(scanlator, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            leadingIcon = {
                                Icon(
                                    if (scanlator in excludedScanlators) Icons.Outlined.People else Icons.Filled.Check,
                                    null,
                                    Modifier.size(17.dp),
                                )
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { scanlatorFilterVisible = false }) { Text(strings.done) }
            },
            dismissButton = {
                Row {
                    // Clearing every group lets the user then tick only the one they follow.
                    if (availableScanlators.any { it !in excludedScanlators }) {
                        TextButton(onClick = { onExcludedScanlatorsChange(availableScanlators.toSet()) }) {
                            Text(strings.text(StringKey.DESELECT_ALL))
                        }
                    }
                    if (excludedScanlators.isNotEmpty()) {
                        TextButton(onClick = { onExcludedScanlatorsChange(emptySet()) }) { Text(strings.text(StringKey.SHOW_ALL)) }
                    }
                }
            },
        )
    }
}

@Composable
private fun MissingChapterDivider(range: ChapterPresentationItem.MissingRange) {
    val strings = LocalShinsouStrings.current
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        HairlineDivider(Modifier.weight(1f))
        Icon(
            Icons.Outlined.WarningAmber,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.tertiary,
            modifier = Modifier.size(16.dp),
        )
        Text(
            missingChapterLabel(range.lowerExistingChapter, range.upperExistingChapter, strings),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.tertiary,
        )
        HairlineDivider(Modifier.weight(1f))
    }
}

private fun missingChapterLabel(
    lower: Double,
    upper: Double,
    strings: dev.shinsou.kmp.ui.i18n.ShinsouStrings,
): String {
    val start = formatChapterNumber(lower + 1.0)
    val end = formatChapterNumber(upper - 1.0)
    return if (start == end) strings.text(StringKey.MISSING_CH_X, start)
    else strings.text(StringKey.MISSING_CH_X_X, start, end)
}

private fun formatChapterNumber(number: Double): String =
    if (number % 1.0 == 0.0) number.toLong().toString() else number.toString()

private fun Set<Long>.toggle(id: Long): Set<Long> = if (id in this) this - id else this + id

internal enum class ChapterSortOption(val label: StringKey, val flag: Long) {
    Source(StringKey.SOURCE_ORDER, Manga.CHAPTER_SORTING_SOURCE),
    Number(StringKey.CHAPTER_NUMBER, Manga.CHAPTER_SORTING_NUMBER),
    UploadDate(StringKey.UPLOAD_DATE, Manga.CHAPTER_SORTING_UPLOAD_DATE),
    Alphabet(StringKey.ALPHABETICAL, Manga.CHAPTER_SORTING_ALPHABET),
    ;

    fun comparator(descending: Boolean): Comparator<Chapter> {
        val comparator = when (this) {
            Source -> compareBy<Chapter> { it.sourceOrder }.thenBy { it.chapterNumber }
            Number -> compareBy<Chapter> { it.chapterNumber }.thenBy { it.sourceOrder }
            UploadDate -> compareBy<Chapter> { it.dateUpload }.thenBy { it.sourceOrder }
            Alphabet -> compareBy<Chapter> { it.name.lowercase() }.thenBy { it.sourceOrder }
        }
        return if (descending) comparator.reversed() else comparator
    }

    companion object {
        fun fromFlag(flag: Long): ChapterSortOption = entries.firstOrNull { it.flag == flag } ?: Source
    }
}

private fun ChapterFilterState.matches(actual: Boolean, positiveMatch: Boolean = true): Boolean = when (this) {
    ChapterFilterState.DISABLED -> true
    ChapterFilterState.INCLUDE -> actual == positiveMatch
    ChapterFilterState.EXCLUDE -> actual != positiveMatch
}

private fun ChapterFilterState.next(): ChapterFilterState = when (this) {
    ChapterFilterState.DISABLED -> ChapterFilterState.INCLUDE
    ChapterFilterState.INCLUDE -> ChapterFilterState.EXCLUDE
    ChapterFilterState.EXCLUDE -> ChapterFilterState.DISABLED
}

private fun ChapterFilterState.label(included: String, excluded: String): String = when (this) {
    ChapterFilterState.DISABLED, ChapterFilterState.INCLUDE -> included
    ChapterFilterState.EXCLUDE -> excluded
}

private fun ChapterFilterState.unreadBits(): Long = when (this) {
    ChapterFilterState.DISABLED -> Manga.SHOW_ALL
    ChapterFilterState.INCLUDE -> Manga.CHAPTER_SHOW_UNREAD
    ChapterFilterState.EXCLUDE -> Manga.CHAPTER_SHOW_READ
}

private fun ChapterFilterState.downloadBits(): Long = when (this) {
    ChapterFilterState.DISABLED -> Manga.SHOW_ALL
    ChapterFilterState.INCLUDE -> Manga.CHAPTER_SHOW_DOWNLOADED
    ChapterFilterState.EXCLUDE -> Manga.CHAPTER_SHOW_NOT_DOWNLOADED
}

private fun ChapterFilterState.bookmarkBits(): Long = when (this) {
    ChapterFilterState.DISABLED -> Manga.SHOW_ALL
    ChapterFilterState.INCLUDE -> Manga.CHAPTER_SHOW_BOOKMARKED
    ChapterFilterState.EXCLUDE -> Manga.CHAPTER_SHOW_NOT_BOOKMARKED
}

private fun Long.withBits(mask: Long, value: Long): Long = (this and mask.inv()) or (value and mask)

/** A menu entry that starts a long conversion of the title: it shows progress and does not repeat while [busy]. */
@Composable
private fun ResplitMenuItem(label: StringKey, busy: Boolean, tag: String, onClick: () -> Unit) {
    val strings = LocalShinsouStrings.current
    DropdownMenuItem(
        text = { Text(strings.text(label)) },
        enabled = !busy,
        trailingIcon = if (busy) {
            { CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp) }
        } else {
            null
        },
        onClick = onClick,
        modifier = Modifier.testTag(tag),
    )
}
