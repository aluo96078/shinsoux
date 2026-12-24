@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package dev.shinsou.kmp.data

import dev.shinsou.kmp.domain.model.AppSettings
import dev.shinsou.kmp.domain.model.BackupState
import dev.shinsou.kmp.domain.model.Category
import dev.shinsou.kmp.domain.model.Chapter
import dev.shinsou.kmp.domain.model.ChapterPatch
import dev.shinsou.kmp.domain.model.DownloadQueueItem
import dev.shinsou.kmp.domain.model.DownloadState
import dev.shinsou.kmp.domain.model.ExtensionRepo
import dev.shinsou.kmp.domain.model.History
import dev.shinsou.kmp.domain.model.HistoryItem
import dev.shinsou.kmp.domain.model.LibraryItem
import dev.shinsou.kmp.domain.model.LibraryManga
import dev.shinsou.kmp.domain.model.LibraryUpdate
import dev.shinsou.kmp.domain.model.Manga
import dev.shinsou.kmp.domain.model.MangaCategory
import dev.shinsou.kmp.domain.model.MangaPatch
import dev.shinsou.kmp.domain.model.Track
import dev.shinsou.kmp.domain.model.TrackerAccountState
import dev.shinsou.kmp.domain.model.UpdateItem
import dev.shinsou.kmp.domain.model.applying
import dev.shinsou.kmp.domain.model.normalizeMangaCategorySelection
import dev.shinsou.kmp.domain.model.ReadingLocator
import dev.shinsou.kmp.persistence.HotRows
import dev.shinsou.kmp.persistence.SnapshotStorage
import dev.shinsou.kmp.persistence.WholeJsonSnapshotStorage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Clock

/**
 * Shared state repository used by every platform.
 *
 * Mutations commit to [snapshot] immediately. When a [SnapshotStorage] is present, a single
 * background writer validates and encodes the latest state after a short coalescing window.
 * Intermediate states are deliberately coalesced, while [flushPersistence] provides an explicit
 * durability boundary for lifecycle transitions and orderly shutdown.
 */
public class ShinsouRepository(
    initial: AppSnapshot = AppSnapshot(),
    storage: SnapshotStorage? = null,
    /** Where the background writer encodes and writes snapshots (a test's dispatcher in tests). */
    persistenceDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    /** Every write replaces the whole snapshot JSON through [persist] ([WholeJsonSnapshotStorage]). */
    public constructor(
        initial: AppSnapshot = AppSnapshot(),
        persist: ((String) -> Unit)?,
    ) : this(initial, persist?.let(::WholeJsonSnapshotStorage))

    private val mutex = Mutex()
    private val mutableSnapshot = MutableStateFlow(initial.withRequiredDefaults().validate())
    private var persistenceClosed = false
    private var mutationObserver: SnapshotMutationObserver? = null
    private var replacementGuard: SnapshotReplacementGuard? = null

    private val replacements = kotlin.concurrent.atomics.AtomicLong(0L)

    private val wholeReplacement = MutableStateFlow(0L)

    /**
     * The revision the last restore, reset or import was published at (0: none). Set just before that
     * snapshot is published: whatever was derived from an older one may name rows that now are others.
     */
    public val wholeReplacementRevision: StateFlow<Long> = wholeReplacement.asStateFlow()

    private class LibraryMemo(val inputs: LibraryInputs, val items: List<LibraryItem>, val revision: Long)

    private val libraryMemo = kotlin.concurrent.atomics.AtomicReference<LibraryMemo?>(null)

    /** Set by the download manager; every change that can re-point or drop downloads goes through it. */
    @kotlin.concurrent.Volatile
    public var downloadBarrier: DownloadChangeBarrier? = null

    private suspend fun <T : Any> guardingDownloads(
        requested: AppSnapshot?,
        mangaId: Long?,
        change: SnapshotChange,
        commit: suspend () -> T?,
    ): T? {
        val barrier = downloadBarrier ?: return commit()
        return barrier.around(requested, mangaId, change, commit)
    }

    /**
     * How many times the whole snapshot was replaced (a backup restore, a sync catch-up). A
     * replacement can give a row's id and URL to another title, so a caller that remembers a row
     * it wrote checks this before it undoes that row.
     */
    public val snapshotReplacementCount: Long get() = replacements.load()
    private val persistence = storage?.let {
        SnapshotPersistenceWorker(
            initial = mutableSnapshot.value,
            storage = it,
            current = { mutableSnapshot.value },
            dispatcher = persistenceDispatcher,
            durable = { written -> mutationObserver?.afterDurable(written) },
        )
    }

    public val snapshot: StateFlow<AppSnapshot> = mutableSnapshot.asStateFlow()
    public val currentSnapshot: AppSnapshot get() = snapshot.value

    /** Most recent asynchronous persistence error. A successful write clears it. */
    public val persistenceFailure: StateFlow<Throwable?>
        get() = persistence?.failure ?: NO_PERSISTENCE_FAILURE

    public fun exportSnapshot(): String = AppSnapshotJson.encode(snapshot.value)

    /** Restores a plain snapshot file; what belongs to this device stays ([keepingDeviceState]). */
    public suspend fun importSnapshot(encoded: String): AppSnapshot =
        replaceSnapshot(decodeSnapshot(encoded).keepingDeviceState(currentSnapshot))

    /** Explicit bulk replacement whose synced portion must be published to every v2 device. */
    internal suspend fun importSnapshotAcrossSyncedDevices(encoded: String): AppSnapshot =
        replaceSnapshotAcrossSyncedDevices(decodeSnapshot(encoded).keepingDeviceState(currentSnapshot))

    public suspend fun replaceSnapshot(imported: AppSnapshot): AppSnapshot = replaceSnapshot(
        imported = imported,
        notifyMutationObserver = true,
        origin = SnapshotReplacementOrigin.DIRECT,
        change = SnapshotChange.WHOLE_REPLACEMENT,
    )

    /**
     * Explicit restore/reset path for Cloudflare v2. The observer first commits a selection-aware
     * mutation/tombstone diff and durable drafts; only then may the replacement become visible.
     */
    internal suspend fun replaceSnapshotAcrossSyncedDevices(imported: AppSnapshot): AppSnapshot = replaceSnapshot(
        imported = imported,
        notifyMutationObserver = true,
        origin = SnapshotReplacementOrigin.SYNCHRONIZED_BULK,
        change = SnapshotChange.WHOLE_REPLACEMENT,
    )

    /**
     * Installs the v2 local-first transaction boundary. The observer runs while the repository
     * mutex is held and before a new projection becomes visible or is queued for persistence.
     * Consequently, a failed replica/outbox commit cannot leave an unsynchronised domain write.
     */
    public suspend fun setMutationObserver(observer: SnapshotMutationObserver?): Unit = mutex.withLock {
        ensurePersistenceOpen()
        mutationObserver = observer
    }

    public suspend fun setSnapshotReplacementGuard(guard: SnapshotReplacementGuard?): Unit = mutex.withLock {
        ensurePersistenceOpen()
        replacementGuard = guard
    }

    /** Installs/removes both halves without exposing a window where bulk replacement can bypass sync. */
    public suspend fun configureSyncMutationBoundary(
        observer: SnapshotMutationObserver?,
        guard: SnapshotReplacementGuard?,
    ): Unit = mutex.withLock {
        ensurePersistenceOpen()
        mutationObserver = observer
        replacementGuard = guard
    }

    /**
     * Publishes a projection materialised by the sync replica without feeding it back into the
     * local mutation/outbox path. This is the only replacement entry point remote catch-up and
     * checkpoint installation should use.
     */
    internal suspend fun replaceSnapshotFromSync(imported: AppSnapshot): AppSnapshot = replaceSnapshot(
        imported = imported,
        notifyMutationObserver = false,
        origin = SnapshotReplacementOrigin.SYNC_MATERIALIZER,
        change = SnapshotChange.EDIT,
    )

    private suspend fun replaceSnapshot(
        imported: AppSnapshot,
        notifyMutationObserver: Boolean,
        origin: SnapshotReplacementOrigin,
        change: SnapshotChange,
    ): AppSnapshot = checkNotNull(
        guardingDownloads(imported, null, change) { publishReplacement(imported, notifyMutationObserver, origin, change) },
    )

    private suspend fun publishReplacement(
        imported: AppSnapshot,
        notifyMutationObserver: Boolean,
        origin: SnapshotReplacementOrigin,
        change: SnapshotChange,
    ): AppSnapshot = mutex.withLock {
        ensurePersistenceOpen()
        val current = mutableSnapshot.value
        replacementGuard?.beforeReplace(origin, current, imported)
        if (origin == SnapshotReplacementOrigin.SYNCHRONIZED_BULK && mutationObserver == null) {
            throw IllegalStateException("Cloudflare bulk replacement requires an installed sync mutation observer")
        }
        val next = imported.withRequiredDefaults()
            .keepingHighWaterOf(current)
            .copy(revision = nextRevision(current.revision, imported.revision))
            .validate()
        if (notifyMutationObserver) mutationObserver?.beforeCommit(current, next, change)
        replacements.addAndFetch(1L)
        announceWholeReplacement(next, change)
        mutableSnapshot.value = next
        persistence?.enqueue(next)
        if (notifyMutationObserver) mutationObserver?.afterCommit(current, next, change)
        // A whole replacement is on disk before it is reported done: what the observer wrote about it (bindings moved to other ids)
        // must not get ahead of the snapshot a restart would read.
        if (change == SnapshotChange.WHOLE_REPLACEMENT) {
            persistence?.flush(next, false)
        }
        if (notifyMutationObserver) durableWithoutStorage(next)
        next
    }

    /** Optimistic replacement so a concurrent local edit is never overwritten; [change] says what the ids of the rows in [imported] mean. */
    public suspend fun replaceSnapshotIfRevision(expectedRevision: Long, imported: AppSnapshot, change: SnapshotChange): AppSnapshot? =
        replaceSnapshotIfRevision(
            expectedRevision,
            imported,
            origin = SnapshotReplacementOrigin.DIRECT,
            change = change,
        )

    /**
     * Remote replica projection CAS that cannot feed materialized fields back into the outbox. [onPublish] runs inside the
     * repository's critical section, after the revision is checked and before the snapshot is published (a failure publishes
     * nothing): what must change together with the snapshot (the bindings of the rows it created) is written there.
     */
    public suspend fun replaceSnapshotFromSyncIfRevision(
        expectedRevision: Long,
        imported: AppSnapshot,
        onPublish: suspend () -> Unit = {},
    ): AppSnapshot? = replaceSnapshotIfRevision(
        expectedRevision = expectedRevision,
        imported = imported,
        origin = SnapshotReplacementOrigin.SYNC_MATERIALIZER,
        change = SnapshotChange.EDIT,
        onPublish = onPublish,
    )

    /**
     * Publishes legacy rows derived from the already-durable typed content authority. This CAS
     * intentionally bypasses [mutationObserver]: the enclosing content transaction (or a restored
     * portable graph) already owns the corresponding sync events, so observing this compatibility
     * projection would emit a second, lossy Manga/Chapter mutation stream.
     */
    public suspend fun materializeContentAuthorityProjectionIfRevision(
        expectedRevision: Long,
        requested: AppSnapshot,
    ): AppSnapshot? = replaceSnapshotIfRevision(
        expectedRevision = expectedRevision,
        imported = requested,
        origin = SnapshotReplacementOrigin.CONTENT_AUTHORITY_MATERIALIZER,
        change = SnapshotChange.EDIT,
    )

    private suspend fun replaceSnapshotIfRevision(
        expectedRevision: Long,
        imported: AppSnapshot,
        origin: SnapshotReplacementOrigin,
        change: SnapshotChange,
        onPublish: suspend () -> Unit = {},
    ): AppSnapshot? = guardingDownloads(imported, null, change) {
        publishReplacementIfRevision(expectedRevision, imported, origin, change, onPublish)
    }

    private suspend fun publishReplacementIfRevision(
        expectedRevision: Long,
        imported: AppSnapshot,
        origin: SnapshotReplacementOrigin,
        change: SnapshotChange,
        onPublish: suspend () -> Unit,
    ): AppSnapshot? = mutex.withLock {
        ensurePersistenceOpen()
        val current = mutableSnapshot.value
        if (current.revision != expectedRevision) return@withLock null
        replacementGuard?.beforeReplace(origin, current, imported)
        if (origin == SnapshotReplacementOrigin.SYNCHRONIZED_BULK && mutationObserver == null) {
            throw IllegalStateException("Cloudflare bulk replacement requires an installed sync mutation observer")
        }
        val next = imported.withRequiredDefaults()
            .keepingHighWaterOf(current)
            .copy(revision = nextRevision(current.revision, imported.revision))
            .validate()
        // Only a replacement that does not come from the sync is seen by the observer.
        val notifyMutationObserver = origin == SnapshotReplacementOrigin.DIRECT
        if (notifyMutationObserver) mutationObserver?.beforeCommit(current, next, change)
        onPublish()
        replacements.addAndFetch(1L)
        announceWholeReplacement(next, change)
        mutableSnapshot.value = next
        persistence?.enqueue(next)
        if (notifyMutationObserver) mutationObserver?.afterCommit(current, next, change)
        if (change == SnapshotChange.WHOLE_REPLACEMENT) {
            persistence?.flush(next, false)
        }
        if (notifyMutationObserver) durableWithoutStorage(next)
        next
    }

    private fun announceWholeReplacement(next: AppSnapshot, change: SnapshotChange) {
        if (change == SnapshotChange.WHOLE_REPLACEMENT) wholeReplacement.value = next.revision
    }

    public suspend fun reset(): AppSnapshot = replaceSnapshot(AppSnapshot())

    internal suspend fun resetAcrossSyncedDevices(): AppSnapshot = replaceSnapshotAcrossSyncedDevices(AppSnapshot())

    /**
     * Persist the latest state before returning. This bypasses the debounce and propagates a disk
     * failure to the caller. Mutations that begin after this method captures the state belong to a
     * subsequent flush.
     *
     * When the storage keeps the hot rows apart (C3), a flush writes them and, only if the cold
     * part changed, the JSON; [wholeSnapshot] (the lifecycle flush on going to the background)
     * also rewrites the JSON with every hot field, which is what an older version or Android's
     * backup of the file would read.
     */
    public suspend fun flushPersistence(wholeSnapshot: Boolean = false) {
        persistence?.flush(mutableSnapshot.value, wholeSnapshot)
    }

    /** Flush the latest state, the whole JSON included, and stop this repository's background writer. */
    public suspend fun closePersistence(): Unit = withContext(NonCancellable) {
        mutex.withLock {
            if (persistenceClosed) return@withLock
            // Keep mutation publication, the final snapshot capture, and channel closure in one
            // repository critical section. Otherwise a revision can enqueue during close and be
            // discarded when the worker is cancelled immediately afterwards.
            try {
                persistence?.close(mutableSnapshot.value)
            } finally {
                persistenceClosed = true
            }
        }
    }

    public suspend fun upsertManga(manga: Manga): Manga {
        val existing = currentSnapshot.mangas.firstOrNull { it.id == manga.id }
        return if (existing != null && existing.movesTo(manga)) {
            changingTitle(manga.id) { state -> upsertMangaIn(state, manga) }
        } else {
            mutate { state -> upsertMangaIn(state, manga) }
        }
    }

    /** Whether [next] names another source or URL, which is what downloaded files are matched by. */
    private fun Manga.movesTo(next: Manga): Boolean = source != next.source || url != next.url

    private suspend fun <T : Any> changingTitle(mangaId: Long, block: (AppSnapshot) -> Mutation<T>): T =
        checkNotNull(guardingDownloads(null, mangaId, SnapshotChange.EDIT) { mutate(block) })

    private fun upsertMangaIn(state: AppSnapshot, manga: Manga): Mutation<Manga> {
        val existingIndex = when {
            manga.id > 0 -> state.mangas.indexOfFirst { it.id == manga.id }
            manga.url.isNotBlank() -> state.mangas.indexOfFirst { it.source == manga.source && it.url == manga.url }
            else -> -1
        }
        val resolved = manga.copy(
            id = when {
                existingIndex >= 0 -> state.mangas[existingIndex].id
                manga.id > 0 -> manga.id
                else -> nextId(state.mangas.map { it.id })
            },
        )
        val mangas = state.mangas.toMutableList().apply {
            if (existingIndex >= 0) this[existingIndex] = resolved else add(resolved)
        }
        var links = state.mangaCategories
        if (!resolved.favorite) {
            links = links.filterNot { it.mangaId == resolved.id }
        } else if (links.none { it.mangaId == resolved.id }) {
            links = links + MangaCategory(resolved.id, state.defaultFavoriteCategoryId())
        }
        return Mutation(state.copy(mangas = mangas, mangaCategories = links), resolved)
    }

    /**
     * Writes a title and one chapter of it in one commit, for rows that point to content stored
     * elsewhere (a local import). [commitContent] makes that content durable and runs under this
     * repository's lock, just before the rows are published. A backup restore replaces the content
     * and the snapshot under the same lock, so it cannot fall between a title's content and its
     * rows. When [commitContent] answers false nothing is written and the result is null. A chapter
     * written over one of the same URL keeps its read and bookmark flags and its last page read.
     * [commitContent] must not call this repository.
     */
    public suspend fun upsertMangaWithChapterAfter(
        manga: Manga,
        chapter: (mangaId: Long) -> Chapter,
        commitContent: () -> Boolean,
    ): MangaWithChapterWrite? = upsertMangaWithChaptersAfter(manga, { mangaId -> listOf(chapter(mangaId)) }, commitContent)
        ?.let { written ->
            MangaWithChapterWrite(written.before, written.manga, written.chapters.single(), written.replacementCount)
        }

    /**
     * [upsertMangaWithChapterAfter] for a title of several chapters (a split local text): the title
     * and every chapter of [chapters] are written in the one commit, under the same condition
     * ([commitContent]) and with the same replacement count. The chapters are matched to the rows
     * of the title by URL (an id they carry is used only when it is free) and written with indexed lookups and one list rebuild, so a title
     * of ten thousand chapters costs one pass. A chapter written over one of the same URL keeps its
     * read and bookmark flags and its last page read; a row of the title that [chapters] does not
     * name is left as it is. A [manga] with an id replaces the row of that id (the title of an older
     * URL form), otherwise the row of its source and URL.
     */
    public suspend fun upsertMangaWithChaptersAfter(
        manga: Manga,
        chapters: (mangaId: Long) -> List<Chapter>,
        commitContent: () -> Boolean,
    ): MangaWithChaptersWrite? = mutateIf { state ->
        val before = state.mangas.firstOrNull {
            if (manga.id > 0) it.id == manga.id else it.source == manga.source && it.url == manga.url
        }
        // The rows are resolved first: a row that cannot be written must not leave content behind.
        val written = upsertMangaIn(state, manga)
        val fresh = chapters(written.result.id)
        val chaptersWritten = upsertChaptersOfMangaIn(written.snapshot, written.result.id, fresh)
        if (!commitContent()) return@mutateIf null
        Mutation(
            chaptersWritten.snapshot,
            MangaWithChaptersWrite(before, written.result, chaptersWritten.result, replacements.load()),
        )
    }

    /**
     * Writes [fresh], chapters of the title [mangaId], over its rows of the same URL (which keep
     * their id, read and bookmark flags and last page read) or as new rows; one pass over the
     * snapshot's chapters whatever the count.
     */
    private fun upsertChaptersOfMangaIn(state: AppSnapshot, mangaId: Long, fresh: List<Chapter>): Mutation<List<Chapter>> {
        requireManga(state, mangaId)
        val existingByUrl = HashMap<String, Int>()
        val usedIds = HashSet<Long>()
        var highestId = 0L
        state.chapters.forEachIndexed { index, chapter ->
            if (chapter.id > highestId) highestId = chapter.id
            usedIds += chapter.id
            if (chapter.mangaId == mangaId && chapter.url.isNotBlank()) existingByUrl[chapter.url] = index
        }
        val rows = state.chapters.toMutableList()
        val seenUrls = HashMap<String, Int>()
        var nextChapterId = highestId + 1L
        val resolved = ArrayList<Chapter>(fresh.size)
        fresh.forEach { chapter ->
            if (chapter.mangaId != mangaId) throw RepositoryConstraintException("Chapter belongs to another title")
            validateChapter(chapter)
            // Imported again, a chapter keeps where its reader was: a rollback of the import keeps it too.
            val index = seenUrls[chapter.url] ?: existingByUrl[chapter.url]
            val existing = index?.let(rows::get)
            val item = when {
                existing != null -> chapter.copy(
                    id = existing.id,
                    read = existing.read,
                    bookmark = existing.bookmark,
                    lastPageRead = existing.lastPageRead,
                )
                chapter.id > 0 && usedIds.add(chapter.id) -> chapter
                else -> chapter.copy(id = nextChapterId++).also { usedIds += it.id }
            }
            if (index != null) {
                rows[index] = item
            } else {
                rows += item
                if (item.url.isNotBlank()) seenUrls[item.url] = rows.lastIndex
            }
            resolved += item
        }
        val histories = state.histories.fittingPages(resolved.associate { it.id to it.lastPageRead })
        return Mutation(state.copy(chapters = rows, histories = histories), resolved)
    }

    /**
     * Deletes [expected] (with its chapters, history and links, as [deleteManga]) only while the
     * row is still exactly [expected] and the snapshot was not replaced since [replacementCount].
     * Checked and deleted under one lock, so a replacement cannot give the id to another title in
     * between. False when nothing was deleted.
     */
    public suspend fun deleteMangaIf(expected: Manga, replacementCount: Long): Boolean = mutateIf { state ->
        state.takeIf { owns(it, expected, replacementCount) }
            ?.let { Mutation(it.withoutManga(expected.id), true) }
    } ?: false

    /**
     * Puts [with] in the place of [expected], under the same check as [deleteMangaIf]. A favorite
     * title also gets [categoryIds] back (those that still exist): taking a title out of the
     * library drops its category links, and the row alone would return it to the default category.
     * With [expectedCategoryIds], the links are put back only while they are still those: moving a
     * title to another shelf changes its links and not its row, and that edit is kept.
     */
    public suspend fun replaceMangaIf(
        expected: Manga,
        replacementCount: Long,
        with: Manga,
        categoryIds: List<Long> = emptyList(),
        expectedCategoryIds: Collection<Long>? = null,
    ): Boolean = mutateIf { state ->
        if (!owns(state, expected, replacementCount)) return@mutateIf null
        val replaced = replaceMangaAt(state, state.mangas.indexOfFirst { it.id == expected.id }, with)
        val known = state.categories.mapTo(mutableSetOf()) { it.id }
        val restored = categoryIds.filter { it in known }.distinct()
        val linksKept = expectedCategoryIds != null && state.categoryIdsOf(expected.id) != expectedCategoryIds.toSet()
        val snapshot = if (!with.favorite || restored.isEmpty() || linksKept) {
            replaced.snapshot
        } else {
            replaced.snapshot.copy(
                mangaCategories = replaced.snapshot.mangaCategories.filterNot { it.mangaId == expected.id } +
                    restored.map { MangaCategory(expected.id, it) },
            )
        }
        Mutation(snapshot, true)
    } ?: false

    /**
     * Takes [expected] out of the library as [toggleMangaFavorite] does, under the same check as
     * [deleteMangaIf]. With [replacedBy], the title that takes its place, it also leaves the library
     * only while that title is still in it: one snapshot replacement (a backup restore) can bring
     * [expected] back without its replacement, and it must then keep its place and its category
     * links. [replacementCount] is then the count when [replacedBy] was written. [replacedBy] takes
     * over the category links [expected] loses, in the same commit: it takes its place in the
     * library, so it is shelved where [expected] was. The row as it was left, or null when nothing
     * changed. [replacedByWasInLibrary]: [replacedBy] was in the library before it replaced
     * [expected], so all its links are the user's and it keeps them, the one to the default
     * category too; a title just added has that one only because it had no other.
     */
    public suspend fun unfavoriteMangaIf(
        expected: Manga,
        replacementCount: Long,
        modifiedAt: Long,
        replacedBy: Manga? = null,
        replacedByWasInLibrary: Boolean = false,
    ): Manga? = mutateIf { state ->
        val replaced = replacedBy == null || state.mangas.any { it.isInLibraryAs(replacedBy) }
        if (!expected.favorite || !replaced || !owns(state, expected, replacementCount)) return@mutateIf null
        val carried = replacedBy?.let {
            state.withCategoryLinksCarried(from = expected.id, to = it.id, keepOwn = replacedByWasInLibrary)
        } ?: state
        replaceMangaAt(
            carried,
            carried.mangas.indexOfFirst { it.id == expected.id },
            expected.copy(favorite = false).withFavoriteMutationMetadata(expected, modifiedAt),
        )
    }

    /**
     * Gives the title [to] the category links of [from] as well as its own; a link to the default
     * category that [to] got only by being added just now gives way to them (unless [keepOwn]:
     * it was the user's choice), and Default stays exclusive of named categories
     * ([normalizeMangaCategorySelection]).
     */
    private fun AppSnapshot.withCategoryLinksCarried(from: Long, to: Long, keepOwn: Boolean): AppSnapshot {
        val carried = mangaCategories.filter { it.mangaId == from }.map { it.categoryId }
        if (carried.isEmpty() || from == to) return this
        val own = mangaCategories.filter { it.mangaId == to }.map { it.categoryId }
            .takeUnless { !keepOwn && it == listOf(defaultFavoriteCategoryId()) }.orEmpty()
        // Default is never one shelf among others: a named one replaces it.
        val links = normalizeMangaCategorySelection(own + carried).map { MangaCategory(to, it) }
        return copy(mangaCategories = mangaCategories.filterNot { it.mangaId == to } + links)
    }

    /**
     * Gives the favorite title [mangaId] the category links [with] (those that still exist) while
     * its links are still [expected] and the snapshot was not replaced since [replacementCount]:
     * an import undoing the links it changed keeps a shelf edit made since. False when nothing changed.
     */
    public suspend fun replaceCategoryLinksIf(
        mangaId: Long,
        replacementCount: Long,
        expected: Collection<Long>,
        with: Collection<Long>,
    ): Boolean = mutateIf { state ->
        val favorite = state.mangas.any { it.id == mangaId && it.favorite }
        val unchanged = replacements.load() == replacementCount && state.categoryIdsOf(mangaId) == expected.toSet()
        if (!favorite || !unchanged) return@mutateIf null
        val known = state.categories.mapTo(mutableSetOf()) { it.id }
        val links = normalizeMangaCategorySelection(with.filter { it in known }).map { MangaCategory(mangaId, it) }
        Mutation(state.copy(mangaCategories = state.mangaCategories.filterNot { it.mangaId == mangaId } + links), true)
    } ?: false

    private fun AppSnapshot.categoryIdsOf(mangaId: Long): Set<Long> =
        mangaCategories.filter { it.mangaId == mangaId }.mapTo(mutableSetOf()) { it.categoryId }

    /** The same title as [other] (its id, source and URL), in the library; its other fields may differ. */
    private fun Manga.isInLibraryAs(other: Manga): Boolean =
        favorite && id == other.id && source == other.source && url == other.url

    private fun owns(state: AppSnapshot, expected: Manga, replacementCount: Long): Boolean =
        replacements.load() == replacementCount && state.mangas.any { it == expected }

    /** The category links of a title, as stored: empty for one that only has the default. */
    public fun categoryIdsOfManga(mangaId: Long): List<Long> =
        snapshot.value.mangaCategories.filter { it.mangaId == mangaId }.map { it.categoryId }

    public suspend fun patchManga(
        mangaId: Long,
        patch: MangaPatch,
        modifiedAt: Long = Clock.System.now().toEpochMilliseconds(),
    ): Manga = mutate { state ->
        val index = state.mangas.indexOfFirst { it.id == mangaId }
        if (index < 0) missing("Manga", mangaId)
        val current = state.mangas[index]
        val patched = current.applying(patch)
        val updated = if (patch.favorite != null && patched.favorite != current.favorite) {
            patched.withFavoriteMutationMetadata(current, modifiedAt)
        } else {
            patched
        }
        replaceMangaAt(state, index, updated)
    }

    /** Apply a read-modify-write manga update while holding the repository mutex. */
    public suspend fun updateManga(mangaId: Long, transform: (Manga) -> Manga): Manga {
        val block = { state: AppSnapshot ->
            val index = state.mangas.indexOfFirst { it.id == mangaId }
            if (index < 0) missing("Manga", mangaId)
            val current = state.mangas[index]
            replaceMangaAt(state, index, transform(current).copy(id = current.id))
        }
        val before = currentSnapshot.mangas.firstOrNull { it.id == mangaId }
        return if (before != null && before.movesTo(transform(before))) changingTitle(mangaId, block) else mutate(block)
    }

    /**
     * Toggle library membership atomically so rapid input and an in-flight source refresh cannot
     * both decide from the same stale UI snapshot. Conflict metadata changes in the same commit.
     */
    public suspend fun toggleMangaFavorite(
        mangaId: Long,
        modifiedAt: Long = Clock.System.now().toEpochMilliseconds(),
    ): Manga = mutate { state ->
        val index = state.mangas.indexOfFirst { it.id == mangaId }
        if (index < 0) missing("Manga", mangaId)
        val current = state.mangas[index]
        val updated = current.copy(favorite = !current.favorite)
            .withFavoriteMutationMetadata(current, modifiedAt)
        replaceMangaAt(state, index, updated)
    }

    public suspend fun deleteManga(mangaId: Long) {
        mutate { state ->
            if (state.mangas.none { it.id == mangaId }) missing("Manga", mangaId)
            Mutation(state.withoutManga(mangaId), Unit)
        }
    }

    private fun AppSnapshot.withoutManga(mangaId: Long): AppSnapshot {
        val chapterIds = chapters.filter { it.mangaId == mangaId }.mapTo(mutableSetOf()) { it.id }
        return copy(
            mangas = mangas.filterNot { it.id == mangaId },
            chapters = chapters.filterNot { it.mangaId == mangaId },
            mangaCategories = mangaCategories.filterNot { it.mangaId == mangaId },
            histories = histories.filterNot { it.chapterId in chapterIds },
            updates = updates.filterNot { it.mangaId == mangaId || it.chapterId in chapterIds },
            downloadQueue = downloadQueue.filterNot { it.mangaId == mangaId || it.chapterId in chapterIds },
            tracks = tracks.filterNot { it.mangaId == mangaId },
        )
    }

    public suspend fun upsertChapter(chapter: Chapter): Chapter = mutate { state -> upsertChapterIn(state, chapter) }

    private fun upsertChapterIn(state: AppSnapshot, chapter: Chapter): Mutation<Chapter> {
        requireManga(state, chapter.mangaId)
        validateChapter(chapter)
        val existingIndex = when {
            chapter.id > 0 -> state.chapters.indexOfFirst { it.id == chapter.id }
            chapter.url.isNotBlank() -> state.chapters.indexOfFirst { it.mangaId == chapter.mangaId && it.url == chapter.url }
            else -> -1
        }
        val resolved = chapter.copy(
            id = when {
                existingIndex >= 0 -> state.chapters[existingIndex].id
                chapter.id > 0 -> chapter.id
                else -> nextId(state.chapters.map { it.id })
            },
        )
        val chapters = state.chapters.toMutableList().apply {
            if (existingIndex >= 0) this[existingIndex] = resolved else add(resolved)
        }
        val histories = state.histories.fittingPages(mapOf(resolved.id to resolved.lastPageRead))
        return Mutation(state.copy(chapters = chapters, histories = histories), resolved)
    }

    /** Writes [chapters] in one commit; matched by id, else by title and URL, with indexed lookups (a title can have thousands). */
    public suspend fun upsertChapters(chapters: List<Chapter>): List<Chapter> = mutate { state ->
        upsertChaptersIn(state, chapters)
    }

    /**
     * Moves a title to another source in one commit: the row is rewritten by [transform], [chapters]
     * are upserted and [removedChapterIds] (with their history, updates and queued downloads) go,
     * or nothing changes. [expectedSource] guards against the row having moved meanwhile. Reading
     * progress of [chapters] that already exist is taken from the stored rows, not from the plan.
     * Callers that also hold a coordinator or operation lock take it before this repository's mutex.
     */
    public suspend fun replaceMangaWithChapters(
        mangaId: Long,
        expectedSource: Long,
        transform: (Manga) -> Manga,
        chapters: List<Chapter>,
        removedChapterIds: Collection<Long>,
    ): Manga = changingTitle(mangaId) { state ->
        val index = state.mangas.indexOfFirst { it.id == mangaId }
        if (index < 0) missing("Manga", mangaId)
        val current = state.mangas[index]
        if (current.source != expectedSource) {
            throw RepositoryConstraintException("Manga $mangaId changed while it was being migrated")
        }
        val removed = removedChapterIds.toSet()
        val ownedIds = state.chapters.asSequence().filter { it.mangaId == mangaId }.mapTo(mutableSetOf()) { it.id }
        val existing = state.chapters.mapTo(mutableSetOf()) { it.id }
        removed.firstOrNull { it !in existing }?.let { missing("Chapter", it) }
        // The plan was made from an earlier snapshot: every row it removes or keeps by id must
        // still belong to this title, or the chapter list changed under it.
        removed.firstOrNull { it !in ownedIds }?.let {
            throw RepositoryConstraintException("Chapter $it no longer belongs to manga $mangaId")
        }
        val keptIds = chapters.filter { it.id > 0 }.map { it.id }
        keptIds.firstOrNull { it !in ownedIds }?.let {
            throw RepositoryConstraintException("Chapter $it no longer belongs to manga $mangaId")
        }
        if (keptIds.toSet().size != keptIds.size || keptIds.any { it in removed }) {
            throw RepositoryConstraintException("The chapter plan names a chapter twice")
        }
        chapters.firstOrNull { it.mangaId != mangaId }?.let {
            throw RepositoryConstraintException("A planned chapter belongs to another manga")
        }
        // Only the plan's ids update an existing row. A chapter without an id is new: it gets a
        // fresh id here, so it can never take over a row that is about to be removed just because
        // both use the same URL.
        var freshId = nextId(existing)
        val planned = chapters.map { if (it.id > 0) it else it.copy(id = freshId++) }
        val rebound = replaceMangaAt(state, index, transform(current).copy(id = current.id))
        // The chapters were planned from an earlier snapshot: progress written since then (read
        // mark, page, bookmark) is kept from the rows as they are now, never from the plan.
        val currentById = state.chapters.filter { it.mangaId == mangaId }.associateBy { it.id }
        val upserted = upsertChaptersIn(rebound.snapshot, planned.map { it.withCurrentProgress(currentById[it.id]) })
        val next = upserted.snapshot
        Mutation(
            next.copy(
                chapters = next.chapters.filterNot { it.id in removed },
                histories = next.histories.filterNot { it.chapterId in removed },
                updates = next.updates.filterNot { it.chapterId in removed },
                downloadQueue = next.downloadQueue.filterNot { it.chapterId in removed },
            ),
            rebound.result,
        )
    }

    /**
     * Writes what a source answered for a title, in one commit over the rows as they are now:
     * [transform] rewrites the title's row and [chapters] is given its current chapters, so reading
     * progress, bookmarks and library membership changed while the source was being asked are kept.
     * Refused when the title is gone or no longer has [expectedSource] and [expectedUrl].
     */
    public suspend fun mergeFetchedManga(
        mangaId: Long,
        expectedSource: Long,
        expectedUrl: String,
        transform: (Manga) -> Manga,
        chapters: (current: List<Chapter>) -> List<Chapter>,
    ): Pair<Manga, List<Chapter>> {
        val block = { state: AppSnapshot ->
            val index = state.mangas.indexOfFirst { it.id == mangaId }
            if (index < 0) missing("Manga", mangaId)
            val current = state.mangas[index]
            if (current.source != expectedSource || current.url != expectedUrl) {
                throw RepositoryConstraintException("Manga $mangaId changed while it was being refreshed")
            }
            val rebound = replaceMangaAt(state, index, transform(current).copy(id = current.id))
            val upserted = upsertChaptersIn(rebound.snapshot, chapters(state.chapters.filter { it.mangaId == mangaId }))
            Mutation(upserted.snapshot, rebound.result to upserted.result)
        }
        // An answer that moves the title to another URL takes its downloads along, as in [updateManga].
        val before = currentSnapshot.mangas.firstOrNull { it.id == mangaId }
        return if (before != null && before.movesTo(transform(before))) changingTitle(mangaId, block) else mutate(block)
    }

    private fun upsertChaptersIn(state: AppSnapshot, chapters: List<Chapter>): Mutation<List<Chapter>> {
        val mangaIds = state.mangas.mapTo(mutableSetOf()) { it.id }
        chapters.forEach {
            if (it.mangaId !in mangaIds) missing("Manga", it.mangaId)
            validateChapter(it)
        }
        val mutable = state.chapters.toMutableList()
        val indexById = HashMap<Long, Int>(mutable.size * 2)
        val indexByUrl = HashMap<Pair<Long, String>, Int>(mutable.size * 2)
        mutable.forEachIndexed { index, chapter ->
            indexById[chapter.id] = index
            if (chapter.url.isNotBlank() && (chapter.mangaId to chapter.url) !in indexByUrl) indexByUrl[chapter.mangaId to chapter.url] = index
        }
        var next = nextId(indexById.keys)
        val resolved = chapters.map { chapter ->
            val index = when {
                chapter.id > 0 -> indexById[chapter.id]
                chapter.url.isNotBlank() -> indexByUrl[chapter.mangaId to chapter.url]
                else -> null
            }
            val item = chapter.copy(
                id = when {
                    index != null -> mutable[index].id
                    chapter.id > 0 -> chapter.id
                    else -> next++
                },
            )
            if (index != null) {
                mutable[index] = item
            } else {
                mutable += item
                indexById[item.id] = mutable.lastIndex
            }
            if (item.url.isNotBlank()) indexByUrl[item.mangaId to item.url] = indexById.getValue(item.id)
            item
        }
        val histories = state.histories.fittingPages(resolved.associate { it.id to it.lastPageRead })
        return Mutation(state.copy(chapters = mutable, histories = histories), resolved)
    }

    public suspend fun patchChapter(chapterId: Long, patch: ChapterPatch): Chapter = mutate { state ->
        val index = state.chapters.indexOfFirst { it.id == chapterId }
        if (index < 0) missing("Chapter", chapterId)
        val updated = state.chapters[index].applying(patch)
        validateChapter(updated)
        Mutation(
            state.copy(
                chapters = state.chapters.toMutableList().apply { this[index] = updated },
                histories = state.histories.fittingPages(mapOf(chapterId to updated.lastPageRead)),
            ),
            updated,
        )
    }

    public suspend fun deleteChapter(chapterId: Long) {
        mutate { state ->
            if (state.chapters.none { it.id == chapterId }) missing("Chapter", chapterId)
            Mutation(
                state.copy(
                    chapters = state.chapters.filterNot { it.id == chapterId },
                    histories = state.histories.filterNot { it.chapterId == chapterId },
                    updates = state.updates.filterNot { it.chapterId == chapterId },
                    downloadQueue = state.downloadQueue.filterNot { it.chapterId == chapterId },
                ),
                Unit,
            )
        }
    }

    /** Create a custom category with an atomically assigned ID and display order. */
    public suspend fun createCategory(name: String): Category = mutate { state ->
        val normalizedName = name.trim()
        if (normalizedName.isEmpty()) throw RepositoryConstraintException("Category name cannot be blank")
        if (state.categories.any { it.name.trim().equals(normalizedName, ignoreCase = true) }) {
            throw RepositoryConstraintException("Category '$normalizedName' already exists")
        }

        val resolved = Category(
            id = state.nextCategoryId(),
            name = normalizedName,
            sort = (state.categories.maxOfOrNull { it.sort } ?: -1) + 1,
        )
        Mutation(state.copy(categories = state.categories + resolved), resolved)
    }

    public suspend fun upsertCategory(category: Category): Category = mutate { state ->
        val normalizedName = category.name.trim()
        if (normalizedName.isEmpty()) throw RepositoryConstraintException("Category name cannot be blank")
        if (category.id < Category.Default.id) {
            throw RepositoryConstraintException("Custom category IDs must be positive")
        }
        val defaultUpdate = category.id == Category.Default.id && normalizedName == Category.Default.name
        val updatedId = when {
            defaultUpdate -> Category.Default.id
            category.id > 0 -> category.id
            else -> null
        }
        if (state.categories.any {
                it.id != updatedId && it.name.trim().equals(normalizedName, ignoreCase = true)
            }
        ) {
            throw RepositoryConstraintException("Category '$normalizedName' already exists")
        }

        val normalized = category.copy(name = normalizedName)
        val existingIndex = if (defaultUpdate || normalized.id > 0) {
            state.categories.indexOfFirst { it.id == normalized.id }
        } else {
            -1
        }
        val resolved = normalized.copy(
            id = when {
                defaultUpdate -> Category.Default.id
                existingIndex >= 0 -> state.categories[existingIndex].id
                normalized.id > 0 -> normalized.id
                else -> state.nextCategoryId()
            },
        )
        val categories = state.categories.toMutableList().apply {
            if (existingIndex >= 0) this[existingIndex] = resolved else add(resolved)
        }
        Mutation(state.copy(categories = categories), resolved)
    }

    /** Rename an existing custom category without changing its order, flags, or identity. */
    public suspend fun renameCategory(categoryId: Long, name: String): Category = mutate { state ->
        if (categoryId == Category.Default.id) {
            throw RepositoryConstraintException("The default category cannot be renamed")
        }
        val index = state.categories.indexOfFirst { it.id == categoryId }
        if (index < 0) missing("Category", categoryId)
        val normalizedName = name.trim()
        if (normalizedName.isEmpty()) throw RepositoryConstraintException("Category name cannot be blank")
        if (state.categories.any {
                it.id != categoryId && it.name.trim().equals(normalizedName, ignoreCase = true)
            }
        ) {
            throw RepositoryConstraintException("Category '$normalizedName' already exists")
        }

        val renamed = state.categories[index].copy(name = normalizedName)
        val categories = state.categories.toMutableList().apply { this[index] = renamed }
        Mutation(state.copy(categories = categories), renamed)
    }

    public suspend fun deleteCategory(categoryId: Long) {
        if (categoryId == Category.Default.id) throw RepositoryConstraintException("The default category cannot be deleted")
        mutate { state ->
            if (state.categories.none { it.id == categoryId }) missing("Category", categoryId)
            val affectedMangas = state.mangaCategories.filter { it.categoryId == categoryId }.mapTo(mutableSetOf()) { it.mangaId }
            val links = state.mangaCategories.filterNot { it.categoryId == categoryId }.toMutableList()
            affectedMangas.forEach { mangaId ->
                if (links.none { it.mangaId == mangaId }) links += MangaCategory(mangaId, Category.Default.id)
            }
            Mutation(
                state.copy(
                    categories = state.categories.filterNot { it.id == categoryId },
                    mangaCategories = links,
                    settings = if (state.settings.library.defaultCategoryId == categoryId) {
                        state.settings.copy(library = state.settings.library.copy(defaultCategoryId = Category.Default.id))
                    } else {
                        state.settings
                    },
                ),
                Unit,
            )
        }
    }

    public suspend fun reorderCategories(categoryIds: List<Long>) {
        mutate { state ->
            val existingIds = state.categories.mapTo(mutableSetOf()) { it.id }
            if (!existingIds.containsAll(categoryIds)) throw RepositoryConstraintException("Cannot reorder unknown categories")
            val completeOrder = (categoryIds + state.categories.map { it.id }).distinct()
            val sortById = completeOrder.withIndex().associate { it.value to it.index }
            Mutation(state.copy(categories = state.categories.map { it.copy(sort = sortById.getValue(it.id)) }), Unit)
        }
    }

    public suspend fun setMangaCategories(mangaId: Long, categoryIds: Collection<Long>) {
        mutate { state ->
            requireManga(state, mangaId)
            val normalizedIds = normalizeMangaCategorySelection(categoryIds)
            val known = state.categories.mapTo(mutableSetOf()) { it.id }
            val unknown = normalizedIds.firstOrNull { it !in known }
            if (unknown != null) missing("Category", unknown)
            Mutation(state.withCategoriesOf(setOf(mangaId), normalizedIds), Unit)
        }
    }

    /** Puts every title of [mangaIds] on the shelves [categoryIds], in the shelves' display order. */
    private fun AppSnapshot.withCategoriesOf(mangaIds: Set<Long>, categoryIds: Collection<Long>): AppSnapshot {
        val categoryOrder = categories
            .sortedWith(compareBy<Category> { it.sort }.thenBy { it.id })
            .mapIndexed { index, category -> category.id to index }
            .toMap()
        val resolvedIds = categoryIds.sortedWith(compareBy<Long> { categoryOrder[it] ?: Int.MAX_VALUE }.thenBy { it })
        val retained = mangaCategories.filterNot { it.mangaId in mangaIds }
        val added = mangaIds.flatMap { mangaId -> resolvedIds.map { MangaCategory(mangaId, it) } }
        return copy(mangaCategories = retained + added)
    }

    // What a list shown on screen asks for. Its rows may be of an older state, and ids are handed
    // out again after a replacement: each call acts only on the rows that still are the titles shown
    // ([rowsStillShowing]), decided in the same commit, and skips the others without failing.

    /** [setMangaCategories] for [displayed]; nothing changes when one of [categoryIds] is gone. */
    public suspend fun setCategoriesOfShownTitles(displayed: Collection<Manga>, categoryIds: Collection<Long>) {
        mutateIf { state ->
            val ids = state.rowsStillShowing(displayed).mapTo(linkedSetOf()) { it.id }
            val wanted = normalizeMangaCategorySelection(categoryIds)
            val known = state.categories.mapTo(mutableSetOf()) { it.id }
            if (ids.isEmpty() || !known.containsAll(wanted)) return@mutateIf null
            Mutation(state.withCategoriesOf(ids, wanted), Unit)
        }
    }

    /**
     * Takes [displayed] out of the library; the rows it acted on, as they were before. With
     * [keepDownloaded], a title that has a queued or finished download stays in it.
     */
    public suspend fun unfavoriteShownTitles(
        displayed: Collection<Manga>,
        modifiedAt: Long = Clock.System.now().toEpochMilliseconds(),
        keepDownloaded: Boolean = false,
    ): List<Manga> = mutateIf { state ->
        val downloaded = if (keepDownloaded) state.downloadQueue.mapTo(mutableSetOf()) { it.mangaId } else emptySet<Long>()
        val shown = state.rowsStillShowing(displayed).filterNot { it.id in downloaded }
        if (shown.isEmpty()) return@mutateIf null
        val next = shown.fold(state) { acc, current ->
            val updated = if (current.favorite) {
                current.copy(favorite = false).withFavoriteMutationMetadata(current, modifiedAt)
            } else {
                current
            }
            replaceMangaAt(acc, acc.mangas.indexOfFirst { it.id == current.id }, updated).snapshot
        }
        Mutation(next, shown)
    }.orEmpty()

    /** Marks every chapter of [displayed] read; the ids of those chapters. */
    public suspend fun markShownTitlesRead(displayed: Collection<Manga>): Set<Long> = mutateIf { state ->
        val mangaIds = state.rowsStillShowing(displayed).mapTo(mutableSetOf()) { it.id }
        val patch = ChapterPatch(read = true)
        val changed = state.chapters.filter { it.mangaId in mangaIds }.associate { it.id to it.applying(patch) }
        if (changed.isEmpty()) return@mutateIf null
        changed.values.forEach(::validateChapter)
        val next = state.copy(
            chapters = state.chapters.map { changed[it.id] ?: it },
            histories = state.histories.fittingPages(changed.mapValues { it.value.lastPageRead }),
        )
        Mutation(next, changed.keys.toSet())
    }.orEmpty()

    /** Patches those of [shown] that are still the rows shown, each by what it showed; their ids. */
    public suspend fun patchShownChapters(shown: Collection<ShownChapter>, patch: (Chapter) -> ChapterPatch): Set<Long> =
        mutateIf { state ->
            val patches = state.chaptersStillShowing(shown).associate { it.chapter.id to patch(it.chapter) }
            val changed = state.chapters.mapNotNull { chapter -> patches[chapter.id]?.let { chapter.applying(it) } }
                .associateBy { it.id }
            if (changed.isEmpty()) return@mutateIf null
            changed.values.forEach(::validateChapter)
            val next = state.copy(
                chapters = state.chapters.map { changed[it.id] ?: it },
                histories = state.histories.fittingPages(changed.mapValues { it.value.lastPageRead }),
            )
            Mutation(next, changed.keys.toSet())
        }.orEmpty()

    /** [deleteHistory] of [shown], unless its id names another chapter by now. */
    public suspend fun deleteShownHistory(shown: ShownChapter) {
        mutateIf { state ->
            if (state.chaptersStillShowing(listOf(shown)).isEmpty()) return@mutateIf null
            Mutation(state.copy(histories = state.histories.filterNot { it.chapterId == shown.chapter.id }), Unit)
        }
    }

    public suspend fun recordHistory(chapterId: Long, lastRead: Long, timeRead: Long = 0): History = mutate { state ->
        requireChapter(state, chapterId)
        if (timeRead < 0) throw RepositoryConstraintException("Reading time cannot be negative")
        val index = state.histories.indexOfFirst { it.chapterId == chapterId }
        val resolved = if (index >= 0) {
            state.histories[index].copy(
                lastRead = lastRead,
                timeRead = accumulatedReadingTime(state.histories[index].timeRead, timeRead),
            )
        } else {
            History(id = nextId(state.histories.map { it.id }), chapterId = chapterId, lastRead = lastRead, timeRead = timeRead)
        }
        val histories = state.histories.toMutableList().apply {
            if (index >= 0) this[index] = resolved else add(resolved)
        }
        Mutation(state.copy(histories = histories), resolved)
    }

    public suspend fun markChapterProgress(
        chapterId: Long,
        lastPageRead: Int,
        read: Boolean,
        readAt: Long,
        timeRead: Long = 0,
        lastLocator: ReadingLocator? = null,
        lastPageCount: Int? = null,
    ): Chapter = mutate { state ->
        val chapterIndex = state.chapters.indexOfFirst { it.id == chapterId }
        if (chapterIndex < 0) missing("Chapter", chapterId)
        if (lastPageRead < 0 || timeRead < 0 || lastPageCount != null && lastPageCount <= lastPageRead) {
            throw RepositoryConstraintException("Reading progress cannot be negative or outside its page count")
        }
        val currentChapter = state.chapters[chapterIndex]
        val historyIndex = state.histories.indexOfFirst { it.chapterId == chapterId }
        val currentHistory = state.histories.getOrNull(historyIndex)
        // A page callback records its observation time before any reporter or disk work. If an
        // older suspended callback resumes later, preserve the newer local page/history instead
        // of letting coroutine completion order rewrite the user's final position.
        val stale = currentHistory != null && readAt < currentHistory.lastRead
        // Reader progress is monotonic with respect to completion. Moving back a page after
        // reaching the end (or a late coroutine write) must not silently mark a chapter unread;
        // explicit unread actions continue to use patchChapter.
        val updatedChapter = currentChapter.copy(
            lastPageRead = if (stale) currentChapter.lastPageRead else lastPageRead,
            read = currentChapter.read || read,
        )
        val history = if (historyIndex >= 0) {
            requireNotNull(currentHistory).copy(
                lastRead = if (stale) currentHistory.lastRead else readAt,
                timeRead = if (stale) {
                    currentHistory.timeRead
                } else {
                    accumulatedReadingTime(currentHistory.timeRead, timeRead)
                },
                lastLocator = if (stale) currentHistory.lastLocator else lastLocator ?: currentHistory.lastLocator,
                // A renderer can report its page before the freshly reflowed page count. Keep an
                // older count only while it still contains the new page; otherwise clear the
                // stale rendition hint instead of rejecting the newer position at validation.
                lastPageCount = if (stale) {
                    currentHistory.lastPageCount
                } else {
                    lastPageCount ?: currentHistory.lastPageCount?.takeIf { lastPageRead < it }
                },
            )
        } else {
            History(
                id = nextId(state.histories.map { it.id }),
                chapterId = chapterId,
                lastRead = readAt,
                timeRead = timeRead,
                lastLocator = lastLocator,
                lastPageCount = lastPageCount,
            )
        }
        // Every other history of the chapter (there may be several) keeps a page count that holds
        // the new page, or none: a hot write is not validated whole (C3).
        val histories = state.histories.toMutableList().apply {
            if (historyIndex >= 0) this[historyIndex] = history else add(history)
        }.fittingPages(mapOf(chapterId to updatedChapter.lastPageRead))
        Mutation(
            state.copy(
                chapters = state.chapters.toMutableList().apply { this[chapterIndex] = updatedChapter },
                histories = histories,
            ),
            updatedChapter,
        )
    }

    internal suspend fun deleteHistoryByManga(mangaId: Long) {
        mutate { state ->
            requireManga(state, mangaId)
            val chapterIds = state.chapters.filter { it.mangaId == mangaId }.mapTo(mutableSetOf()) { it.id }
            Mutation(state.copy(histories = state.histories.filterNot { it.chapterId in chapterIds }), Unit)
        }
    }

    public suspend fun deleteHistory(chapterId: Long) {
        mutate { state ->
            Mutation(state.copy(histories = state.histories.filterNot { it.chapterId == chapterId }), Unit)
        }
    }

    public suspend fun clearHistory() {
        mutate { state -> Mutation(state.copy(histories = emptyList()), Unit) }
    }

    public suspend fun upsertUpdate(update: LibraryUpdate): LibraryUpdate = mutate { state ->
        val chapter = requireChapter(state, update.chapterId)
        if (chapter.mangaId != update.mangaId) throw RepositoryConstraintException("Update manga/chapter relationship does not match")
        val index = state.updates.indexOfFirst { it.chapterId == update.chapterId }
        val updates = state.updates.toMutableList().apply {
            if (index >= 0) this[index] = update else add(update)
        }
        Mutation(state.copy(updates = updates), update)
    }

    internal suspend fun removeUpdate(chapterId: Long) {
        mutate { state -> Mutation(state.copy(updates = state.updates.filterNot { it.chapterId == chapterId }), Unit) }
    }

    public suspend fun enqueueDownload(mangaId: Long, chapterId: Long, queuedAt: Long = 0): DownloadQueueItem = mutate { state ->
        requireManga(state, mangaId)
        val chapter = requireChapter(state, chapterId)
        if (chapter.mangaId != mangaId) throw RepositoryConstraintException("Download manga/chapter relationship does not match")
        val id = DownloadQueueItem.id(mangaId, chapterId)
        val existing = state.downloadQueue.firstOrNull { it.id == id }
        if (existing != null) {
            if (existing.visibleInQueue) {
                Mutation(state, existing)
            } else {
                val restored = existing.copy(
                    visibleInQueue = true,
                    position = (state.downloadQueue.filter { it.visibleInQueue }.maxOfOrNull { it.position } ?: -1) + 1,
                )
                Mutation(
                    state.copy(downloadQueue = state.downloadQueue.map { if (it.id == id) restored else it }),
                    restored,
                )
            }
        } else {
            val item = DownloadQueueItem(
                id = id,
                mangaId = mangaId,
                chapterId = chapterId,
                position = (state.downloadQueue.maxOfOrNull { it.position } ?: -1) + 1,
                queuedAt = queuedAt,
                updatedAt = queuedAt,
            )
            Mutation(state.copy(downloadQueue = state.downloadQueue + item), item)
        }
    }

    internal suspend fun upsertDownload(item: DownloadQueueItem): DownloadQueueItem = mutate { state ->
        requireManga(state, item.mangaId)
        val chapter = requireChapter(state, item.chapterId)
        if (chapter.mangaId != item.mangaId) throw RepositoryConstraintException("Download manga/chapter relationship does not match")
        if (item.id != DownloadQueueItem.id(item.mangaId, item.chapterId)) {
            throw RepositoryConstraintException("Download id does not match its manga and chapter")
        }
        validateDownload(item)
        val index = state.downloadQueue.indexOfFirst { it.id == item.id }
        val downloads = state.downloadQueue.toMutableList().apply {
            if (index >= 0) this[index] = item else add(item)
        }
        Mutation(state.copy(downloadQueue = downloads), item)
    }

    public suspend fun setDownloadState(
        id: String,
        state: DownloadState,
        progress: Double? = null,
        downloadedPages: Int? = null,
        totalPages: Int? = null,
        updatedAt: Long = 0,
        errorMessage: String? = null,
    ): DownloadQueueItem = mutate { snapshot ->
        downloadStateMutation(snapshot, id, state, progress, downloadedPages, totalPages, updatedAt, errorMessage)
    }

    /**
     * [setDownloadState] for work that outlived its entry (a download worker): an entry that is
     * gone (reset, restored over, removed) is left alone and null is returned.
     */
    @Suppress("LongParameterList") // The parameters of [setDownloadState].
    public suspend fun setDownloadStateIfPresent(
        id: String,
        state: DownloadState,
        progress: Double? = null,
        downloadedPages: Int? = null,
        totalPages: Int? = null,
        updatedAt: Long = 0,
        errorMessage: String? = null,
    ): DownloadQueueItem? = mutateIf { snapshot ->
        if (snapshot.downloadQueue.none { it.id == id }) return@mutateIf null
        downloadStateMutation(snapshot, id, state, progress, downloadedPages, totalPages, updatedAt, errorMessage)
    }

    @Suppress("LongParameterList") // The parameters of [setDownloadState].
    private fun downloadStateMutation(
        snapshot: AppSnapshot,
        id: String,
        state: DownloadState,
        progress: Double?,
        downloadedPages: Int?,
        totalPages: Int?,
        updatedAt: Long,
        errorMessage: String?,
    ): Mutation<DownloadQueueItem> {
        val index = snapshot.downloadQueue.indexOfFirst { it.id == id }
        if (index < 0) throw RepositoryConstraintException("Download $id does not exist")
        val current = snapshot.downloadQueue[index]
        val updated = current.copy(
            state = state,
            progress = progress ?: current.progress,
            downloadedPages = downloadedPages ?: current.downloadedPages,
            totalPages = totalPages ?: current.totalPages,
            updatedAt = updatedAt,
            errorMessage = if (state == DownloadState.ERROR) errorMessage else null,
        )
        validateDownload(updated)
        return Mutation(snapshot.copy(downloadQueue = snapshot.downloadQueue.toMutableList().apply { this[index] = updated }), updated)
    }

    public suspend fun removeDownload(id: String) {
        mutate { state -> Mutation(state.copy(downloadQueue = state.downloadQueue.filterNot { it.id == id }), Unit) }
    }

    /** Runs [block] while no restore, reset or import can hand the ids out again; [block] must not do so itself. */
    public suspend fun <T> holdingRows(block: suspend () -> T): T {
        val barrier = downloadBarrier ?: return block()
        return barrier.holding(block)
    }

    /**
     * Removes [download], files included, only while its entry is still that chapter. Without a
     * download manager there are no files, and the entry is checked and dropped in one commit.
     */
    public suspend fun removeShownDownload(download: ShownDownload) {
        val barrier = downloadBarrier
        if (barrier != null) {
            barrier.removeShown(download.itemId, download.identity)
            return
        }
        mutateIf { state ->
            val identities = DownloadIdentities(state)
            val item = state.downloadQueue.firstOrNull {
                it.id == download.itemId && identities.of(it.mangaId, it.chapterId) == download.identity
            } ?: return@mutateIf null
            Mutation(state.copy(downloadQueue = state.downloadQueue - item), Unit)
        }
    }

    public suspend fun reorderDownloads(orderedIds: List<String>) {
        mutate { state ->
            val known = state.downloadQueue.mapTo(mutableSetOf()) { it.id }
            if (orderedIds.any { it !in known }) throw RepositoryConstraintException("Cannot reorder unknown downloads")
            val completeOrder = (orderedIds + state.downloadQueue.sortedBy { it.position }.map { it.id }).distinct()
            val positions = completeOrder.withIndex().associate { it.value to it.index }
            Mutation(state.copy(downloadQueue = state.downloadQueue.map { it.copy(position = positions.getValue(it.id)) }), Unit)
        }
    }

    public suspend fun clearCompletedDownloads() {
        mutate { state ->
            Mutation(
                state.copy(
                    downloadQueue = state.downloadQueue.map { item ->
                        if (item.state == DownloadState.DOWNLOADED) item.copy(visibleInQueue = false) else item
                    },
                ),
                Unit,
            )
        }
    }

    public suspend fun upsertTrack(track: Track): Track = mutate { state ->
        requireManga(state, track.mangaId)
        val index = when {
            track.id > 0 -> state.tracks.indexOfFirst { it.id == track.id }
            else -> state.tracks.indexOfFirst { it.mangaId == track.mangaId && it.trackerId == track.trackerId }
        }
        val resolved = track.copy(
            id = when {
                index >= 0 -> state.tracks[index].id
                track.id > 0 -> track.id
                else -> nextId(state.tracks.map { it.id })
            },
        )
        if (state.tracks.any {
                it.id != resolved.id && it.mangaId == resolved.mangaId && it.trackerId == resolved.trackerId
            }
        ) {
            throw RepositoryConstraintException("Manga already has a link for tracker ${resolved.trackerId}")
        }
        val tracks = state.tracks.toMutableList().apply { if (index >= 0) this[index] = resolved else add(resolved) }
        Mutation(state.copy(tracks = tracks), resolved)
    }

    public suspend fun deleteTrack(mangaId: Long, trackerId: Int) {
        mutate { state ->
            Mutation(state.copy(tracks = state.tracks.filterNot { it.mangaId == mangaId && it.trackerId == trackerId }), Unit)
        }
    }

    public suspend fun upsertTrackerAccount(account: TrackerAccountState): TrackerAccountState = mutate { state ->
        val index = state.trackerAccounts.indexOfFirst { it.trackerId == account.trackerId }
        val accounts = state.trackerAccounts.toMutableList().apply {
            if (index >= 0) this[index] = account else add(account)
        }
        Mutation(state.copy(trackerAccounts = accounts), account)
    }

    internal suspend fun deleteTrackerAccount(trackerId: Int) {
        mutate { state ->
            Mutation(state.copy(trackerAccounts = state.trackerAccounts.filterNot { it.trackerId == trackerId }), Unit)
        }
    }

    public suspend fun upsertExtensionRepository(repository: ExtensionRepo): ExtensionRepo = mutate { state ->
        val index = state.extensionRepositories.indexOfFirst { it.baseUrl == repository.baseUrl }
        val repositories = state.extensionRepositories.toMutableList().apply {
            if (index >= 0) this[index] = repository else add(repository)
        }
        Mutation(state.copy(extensionRepositories = repositories), repository)
    }

    public suspend fun deleteExtensionRepository(baseUrl: String) {
        mutate { state ->
            Mutation(state.copy(extensionRepositories = state.extensionRepositories.filterNot { it.baseUrl == baseUrl }), Unit)
        }
    }

    internal suspend fun setSettings(settings: AppSettings): AppSettings = mutate { state ->
        validateSettings(settings)
        Mutation(state.copy(settings = settings), settings)
    }

    public suspend fun updateSettings(transform: (AppSettings) -> AppSettings): AppSettings = mutate { state ->
        val updated = transform(state.settings)
        validateSettings(updated)
        // Turning the proxy on or giving it another address confirms what a restore brought.
        val confirmed = updated.advanced.proxyEnabled != state.settings.advanced.proxyEnabled ||
            updated.advanced.proxyWorkerUrl != state.settings.advanced.proxyWorkerUrl
        val backupState = if (confirmed) state.backupState.copy(proxyReviewRequired = false) else state.backupState
        Mutation(state.copy(settings = updated, backupState = backupState), updated)
    }

    /**
     * Puts the proxy key kept in the protected store back into the settings, only while the settings
     * still name the Worker [address] and hold [replacing] (both as read before the store was), and,
     * for a key not recorded as that address's ([boundToAddress]), no restored address awaits
     * confirmation. False when a change in between made the key not theirs.
     */
    public suspend fun adoptStoredProxyKey(address: String, key: String, replacing: String, boundToAddress: Boolean): Boolean =
        mutateIf { state ->
            val advanced = state.settings.advanced
            val unchanged = advanced.proxyWorkerUrl.proxyAddress() == address && advanced.proxyApiKey == replacing
            if (!unchanged || (!boundToAddress && state.backupState.proxyReviewRequired)) return@mutateIf null
            val settings = state.settings.copy(advanced = advanced.copy(proxyApiKey = key))
            validateSettings(settings)
            Mutation(state.copy(settings = settings), true)
        } ?: false

    public suspend fun setBackupState(backupState: BackupState): BackupState = mutate { state ->
        validateBackupState(backupState)
        Mutation(state.copy(backupState = backupState), backupState)
    }

    /** Read-modify-write of the backup state under the repository lock: a field edit keeps the others current. */
    public suspend fun updateBackupState(transform: (BackupState) -> BackupState): BackupState = mutate { state ->
        val updated = transform(state.backupState)
        validateBackupState(updated)
        Mutation(state.copy(backupState = updated), updated)
    }

    public fun manga(mangaId: Long): Manga? = snapshot.value.mangas.firstOrNull { it.id == mangaId }

    public fun manga(sourceId: Long, url: String): Manga? = snapshot.value.mangas.firstOrNull { it.source == sourceId && it.url == url }

    public fun chapter(chapterId: Long): Chapter? = snapshot.value.chapters.firstOrNull { it.id == chapterId }

    internal fun chaptersForManga(mangaId: Long): List<Chapter> = snapshot.value.chapters.filter { it.mangaId == mangaId }

    public fun categoriesForManga(mangaId: Long): List<Category> {
        val state = snapshot.value
        val ids = state.mangaCategories.filter { it.mangaId == mangaId }.mapTo(mutableSetOf()) { it.categoryId }
            .ifEmpty { mutableSetOf(Category.Default.id) }
        return state.categories.filter { it.id in ids }.sortedBy { it.sort }
    }

    public fun tracksForManga(mangaId: Long): List<Track> = snapshot.value.tracks.filter { it.mangaId == mangaId }

    internal fun downloadsForManga(mangaId: Long): List<DownloadQueueItem> = snapshot.value.downloadQueue
        .filter { it.mangaId == mangaId }
        .sortedBy { it.position }

    public fun library(): List<LibraryManga> = snapshot.value.libraryRows()

    /**
     * The library list of [of]. The last result is kept: asked again for the same titles, chapters,
     * history, categories, trackers and downloaded chapters it is returned as is, so a change of
     * anything else costs nothing. Linear in the size of the snapshot; a screen calls it off the UI
     * thread ([libraryItemsUpdates]).
     */
    public fun libraryItems(of: AppSnapshot = snapshot.value): List<LibraryItem> {
        val inputs = LibraryInputs(of)
        libraryMemo.load()?.takeIf { it.inputs.sameAs(inputs) }?.let { memo ->
            if (of.revision > memo.revision) libraryMemo.store(LibraryMemo(inputs, memo.items, of.revision))
            return memo.items
        }
        return of.buildLibraryItems(inputs.downloads).also { libraryMemo.store(LibraryMemo(inputs, it, of.revision)) }
    }

    /**
     * What a screen may show before [libraryItemsUpdates] answers, without computing: the last
     * list, unless it is an empty one of an older state (an empty library must not flash) or one from
     * before the last restore, reset or import.
     */
    public fun readyLibraryItems(): List<LibraryItem>? {
        val memo = libraryMemo.load()?.takeIf { it.revision >= wholeReplacement.value } ?: return null
        return memo.items.takeIf { it.isNotEmpty() || memo.inputs.sameAs(LibraryInputs(snapshot.value)) }
    }

    /**
     * The library list as it changes, computed on [dispatcher] one snapshot at a time (those that
     * arrive meanwhile are skipped but the latest), so an older result never follows a newer one.
     */
    public fun libraryItemsUpdates(dispatcher: CoroutineDispatcher = Dispatchers.Default): Flow<List<LibraryItem>> =
        snapshot.filter { it.revision >= wholeReplacement.value }.map { libraryItems(it) }.distinctUntilChanged { old, new -> old === new }
            .flowOn(dispatcher).conflate()

    public fun history(query: String = ""): List<HistoryItem> {
        val state = snapshot.value
        val normalized = query.trim().lowercase()
        val mangaById = state.mangas.associateBy { it.id }
        val chapterById = state.chapters.associateBy { it.id }
        return state.histories.mapNotNull { history ->
            val chapter = chapterById[history.chapterId] ?: return@mapNotNull null
            val manga = mangaById[chapter.mangaId] ?: return@mapNotNull null
            if (normalized.isNotEmpty() && !manga.title.lowercase().contains(normalized) &&
                !chapter.name.lowercase().contains(normalized)
            ) {
                return@mapNotNull null
            }
            HistoryItem(manga, chapter, history.lastRead, history.timeRead)
        }.sortedByDescending { it.lastRead }
    }

    public fun recentUpdates(limit: Int = Int.MAX_VALUE): List<UpdateItem> {
        if (limit <= 0) return emptyList()
        val state = snapshot.value
        val mangaById = state.mangas.associateBy { it.id }
        val chapterById = state.chapters.associateBy { it.id }
        return state.updates.sortedByDescending { it.discoveredAt }.asSequence().mapNotNull { update ->
            val manga = mangaById[update.mangaId] ?: return@mapNotNull null
            val chapter = chapterById[update.chapterId] ?: return@mapNotNull null
            UpdateItem(manga, chapter, update.discoveredAt)
        }.take(limit).toList()
    }

    public companion object {
        public fun decodeSnapshot(encoded: String): AppSnapshot = AppSnapshotJson.decode(encoded)
        internal fun encodeSnapshot(snapshot: AppSnapshot): String = AppSnapshotJson.encode(snapshot.withRequiredDefaults().validate())
    }

    /**
     * Commits a host-coordinated portable-state mutation without using the legacy direct snapshot
     * replacement path.
     *
     * The host callback owns the enclosing durable transaction and must invoke [commitSyncJournal]
     * inside it. The repository projection is published, and queued for persistence, only after
     * that transaction returns successfully. This is the boundary used by content-backup v2 so a
     * failed body/annotation/content-outbox write cannot expose a partially restored AppSnapshot.
     * The callback must not perform network I/O while its durable transaction is open.
     */
    public suspend fun <T> commitSnapshotMutationAtomically(
        requested: AppSnapshot,
        origin: SnapshotReplacementOrigin,
        change: SnapshotChange,
        hostCommit: suspend (
            previous: AppSnapshot,
            next: AppSnapshot,
            commitSyncJournal: suspend () -> Unit,
        ) -> T,
    ): AtomicSnapshotMutationResult<T> = checkNotNull(
        guardingDownloads(requested, null, change) { publishHostCommit(requested, origin, change, hostCommit) },
    )

    private suspend fun <T> publishHostCommit(
        requested: AppSnapshot,
        origin: SnapshotReplacementOrigin,
        change: SnapshotChange,
        hostCommit: suspend (
            previous: AppSnapshot,
            next: AppSnapshot,
            commitSyncJournal: suspend () -> Unit,
        ) -> T,
    ): AtomicSnapshotMutationResult<T> = mutex.withLock {
        ensurePersistenceOpen()
        val previous = mutableSnapshot.value
        replacementGuard?.beforeReplace(origin, previous, requested)
        if (origin == SnapshotReplacementOrigin.SYNCHRONIZED_BULK && mutationObserver == null) {
            throw IllegalStateException(
                "Cloudflare bulk mutation requires an installed sync mutation observer",
            )
        }
        val next = requested.withRequiredDefaults()
            .keepingHighWaterOf(previous)
            .copy(revision = nextRevision(previous.revision, requested.revision))
            .validate()
        var journalCommitted = false
        val result = try {
            // C3-5 (docs/architecture/0007 §6.3.4): the hot rows are written inside the host's
            // transaction too, so a restore that fails later rolls them back with everything else.
            joinHostTransaction(persistence) { writeHotRows ->
                hostCommit(previous, next) {
                    check(!journalCommitted) { "The sync journal callback may be committed only once" }
                    mutationObserver?.beforeAtomicHostCommit(previous, next, change)
                    writeHotRows(next)
                    journalCommitted = true
                }
            }
        } catch (failure: Throwable) {
            if (journalCommitted) {
                try {
                    mutationObserver?.afterAtomicHostRollback(previous, next)
                } catch (rollbackFailure: Throwable) {
                    failure.addSuppressed(rollbackFailure)
                }
            }
            throw failure
        }
        check(journalCommitted) { "The host transaction did not commit the sync journal boundary" }
        replacements.addAndFetch(1L)
        announceWholeReplacement(next, change)
        mutableSnapshot.value = next
        persistence?.enqueue(next)
        mutationObserver?.afterCommit(previous, next, change)
        durableWithoutStorage(next)
        // The host transaction made the hot rows and the journal durable, and a start after a stop replays the restore from
        // them, so a file that cannot be written now is the writer's to retry (its failure is published), not the restore's.
        if (change == SnapshotChange.WHOLE_REPLACEMENT) {
            try {
                persistence?.flush(next, false)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Reported through persistenceFailure by the worker.
            }
        }
        AtomicSnapshotMutationResult(snapshot = next, result = result)
    }

    /**
     * Re-binds one library title to another source in a single commit: the row, its rewritten
     * chapters and the chapters without a counterpart change together or not at all. The plan was
     * made from an earlier snapshot, so it is refused when the row's URL or its chapter set has
     * changed since ([expectedUrl], and [rewrittenChapters] plus [removedChapterIds] must be
     * exactly the title's chapters). Reading progress written since the plan was made (read mark,
     * page, bookmark) is kept from the stored rows instead of the planned values.
     *
     * [isTargetDuplicate] is asked, inside the same commit, about every other row of the target's
     * source; one that answers true refuses the re-bind. That makes "the target is already in the
     * library" atomic with the write, including for URL formats the row equality below cannot see.
     * Lock order for callers: coordinator mutex, then operation mutex, then this repository's mutex.
     */
    @Suppress("LongParameterList", "CyclomaticComplexMethod") // One atomic commit: the plan, the snapshot it was made from, every check.
    public suspend fun rebindLibraryTitle(
        mangaId: Long,
        expectedUrl: String,
        transform: (Manga) -> Manga,
        rewrittenChapters: List<Chapter>,
        removedChapterIds: Collection<Long>,
        isTargetDuplicate: (Manga) -> Boolean = { false },
    ): Manga = changingTitle(mangaId) { state ->
        val index = state.mangas.indexOfFirst { it.id == mangaId }
        if (index < 0) missing("Manga", mangaId)
        val current = state.mangas[index]
        if (current.url != expectedUrl) {
            throw RepositoryConstraintException("Manga $mangaId changed while it was being migrated")
        }
        val removed = removedChapterIds.toSet()
        val rewritten = rewrittenChapters.associateBy { it.id }
        if (rewritten.size != rewrittenChapters.size || rewritten.keys.any { it in removed }) {
            throw RepositoryConstraintException("A migrated chapter is planned twice")
        }
        val existing = state.chapters.filter { it.mangaId == mangaId }.mapTo(mutableSetOf()) { it.id }
        if (existing != rewritten.keys + removed) {
            throw RepositoryConstraintException("The chapters of manga $mangaId changed while it was being migrated")
        }
        rewrittenChapters.forEach { chapter ->
            if (chapter.mangaId != mangaId) throw RepositoryConstraintException("Chapter ${chapter.id} belongs to another manga")
            validateChapter(chapter)
        }
        val updated = transform(current).copy(id = current.id)
        val takenByAnother = { other: Manga ->
            other.id != mangaId && other.source == updated.source && (other.url == updated.url || isTargetDuplicate(other))
        }
        if (state.mangas.any(takenByAnother)) {
            throw RepositoryConstraintException("The migration target is already in the library")
        }
        val rebound = replaceMangaAt(state, index, updated)
        val currentById = state.chapters.filter { it.mangaId == mangaId }.associateBy { it.id }
        val merged = rewritten.mapValues { (id, chapter) -> chapter.withCurrentProgress(currentById[id]) }
        val chapters = rebound.snapshot.chapters.mapNotNull { chapter ->
            if (chapter.id in removed) null else merged[chapter.id] ?: chapter
        }
        if (chapters.filter { it.mangaId == mangaId }.map { it.url }.let { it.size != it.toSet().size }) {
            throw RepositoryConstraintException("Two migrated chapters share one URL")
        }
        Mutation(
            rebound.snapshot.copy(
                chapters = chapters,
                histories = rebound.snapshot.histories.filterNot { it.chapterId in removed }
                    .fittingPages(merged.mapValues { it.value.lastPageRead }),
                updates = rebound.snapshot.updates.filterNot { it.chapterId in removed },
                downloadQueue = rebound.snapshot.downloadQueue.filterNot { it.chapterId in removed },
            ),
            rebound.result,
        )
    }

    /** [this], a planned chapter, with the reading progress of its stored row [current] (null: none yet). */
    private fun Chapter.withCurrentProgress(current: Chapter?): Chapter =
        if (current == null) this else copy(
            read = current.read,
            bookmark = current.bookmark,
            lastPageRead = current.lastPageRead,
            version = maxOf(version, current.version),
            lastModifiedAt = maxOf(lastModifiedAt, current.lastModifiedAt),
        )

    private fun replaceMangaAt(
        state: AppSnapshot,
        index: Int,
        updated: Manga,
    ): Mutation<Manga> {
        val mangaId = state.mangas[index].id
        val resolved = updated.copy(id = mangaId)
        val mangas = state.mangas.toMutableList().apply { this[index] = resolved }
        var links = state.mangaCategories
        if (!resolved.favorite) {
            links = links.filterNot { it.mangaId == mangaId }
        } else if (links.none { it.mangaId == mangaId }) {
            links = links + MangaCategory(mangaId, state.defaultFavoriteCategoryId())
        }
        return Mutation(state.copy(mangas = mangas, mangaCategories = links), resolved)
    }

    private suspend fun <T> mutate(block: (AppSnapshot) -> Mutation<T>): T = mutex.withLock {
        ensurePersistenceOpen()
        val current = mutableSnapshot.value
        commit(current, block(current))
    }

    /** [mutate] for a conditional write: a null [block] result commits nothing and answers null. */
    private suspend fun <T : Any> mutateIf(block: (AppSnapshot) -> Mutation<T>?): T? = mutex.withLock {
        ensurePersistenceOpen()
        val current = mutableSnapshot.value
        block(current)?.let { commit(current, it) }
    }

    /** Publishes [mutation] over [current]; the caller holds [mutex]. */
    private suspend fun <T> commit(current: AppSnapshot, mutation: Mutation<T>): T {
        val next = mutation.snapshot.withRequiredDefaults()
            .copy(revision = nextRevision(current.revision, mutation.snapshot.revision))
        mutationObserver?.beforeCommit(current, next, SnapshotChange.EDIT)
        mutableSnapshot.value = next
        persistence?.enqueue(next)
        mutationObserver?.afterCommit(current, next, SnapshotChange.EDIT)
        durableWithoutStorage(next)
        return mutation.result
    }

    /** A repository with no storage has nothing to wait for: what it published is as durable as it will get. */
    private suspend fun durableWithoutStorage(next: AppSnapshot) {
        if (persistence == null) mutationObserver?.afterDurable(next)
    }

    /**
     * The revision of the snapshot this repository was opened with, which is what the file held: a record an observer kept for a
     * revision above it names a snapshot that never got there. Revisions only go up, also across restarts (the revision is written
     * with the rows).
     */
    public val openedRevision: Long = mutableSnapshot.value.revision

    private data class Mutation<T>(val snapshot: AppSnapshot, val result: T)

    private fun ensurePersistenceOpen() {
        check(!persistenceClosed) { "Repository persistence is closed" }
    }
}

/** What [ShinsouRepository.upsertMangaWithChapterAfter] wrote; [before] is the title's row before it. */
public data class MangaWithChapterWrite(
    val before: Manga?,
    val manga: Manga,
    val chapter: Chapter,
    /** [ShinsouRepository.snapshotReplacementCount] when the rows were written. */
    val replacementCount: Long,
)

/** What [ShinsouRepository.upsertMangaWithChaptersAfter] wrote; [chapters] are in the order given. */
public data class MangaWithChaptersWrite(
    val before: Manga?,
    val manga: Manga,
    val chapters: List<Chapter>,
    /** [ShinsouRepository.snapshotReplacementCount] when the rows were written. */
    val replacementCount: Long,
)

public data class AtomicSnapshotMutationResult<T>(
    val snapshot: AppSnapshot,
    val result: T,
)

/**
 * Hook that lets a host persist its own durable state (the sync dirty set, a restore journal)
 * atomically with a local [AppSnapshot] change, before the new snapshot is published. Implementations must be idempotent and
 * must not call back into this repository while [beforeCommit] is running.
 */
public fun interface SnapshotMutationObserver {
    public suspend fun beforeCommit(previous: AppSnapshot, next: AppSnapshot, change: SnapshotChange)

    /**
     * Joins a host-owned durable transaction. Implementations that normally switch dispatchers
     * must override this callback and remain on the enclosing SQLDelight transaction context.
     */
    public suspend fun beforeAtomicHostCommit(previous: AppSnapshot, next: AppSnapshot, change: SnapshotChange): Unit =
        beforeCommit(previous, next, change)

    /**
     * Runs after [next] is published (and, for [beforeAtomicHostCommit], after the host transaction committed), inside the
     * repository's critical section; a failure here is the observer's own to handle.
     */
    public suspend fun afterCommit(previous: AppSnapshot, next: AppSnapshot, change: SnapshotChange): Unit = Unit

    /**
     * Runs once [durable] (or a newer snapshot) is on disk, whichever writer put it there: the immediate flush of a replacement, the
     * background writer after a failure, an explicit [ShinsouRepository.flushPersistence], the checkpoint, the close (a
     * repository with no storage calls it as it publishes). It is called again for every
     * later write, so an observer must take it as "everything up to [AppSnapshot.revision] is durable", not as an event. Not called
     * when the write failed. An observer that fails here keeps what it holds for the next call.
     */
    public suspend fun afterDurable(durable: AppSnapshot): Unit = Unit

    /**
     * Reconciles observer-owned memory after [beforeAtomicHostCommit] joined a host SQLite
     * transaction that subsequently rolled back. Ordinary repository mutations never need this
     * callback.
     */
    public suspend fun afterAtomicHostRollback(previous: AppSnapshot, next: AppSnapshot): Unit = Unit
}

/**
 * What the ids in a replacement stand for. An [EDIT] keeps them (a row with an id is the row it was); a [WHOLE_REPLACEMENT]
 * (a restored backup, an import, a reset) does not: id 7 may be another category now. Every entry that replaces or commits a
 * snapshot says which, with no default, so none can lose it on the way to the observer.
 */
public enum class SnapshotChange { EDIT, WHOLE_REPLACEMENT }

/** Identifies the only replacement paths that may cross the v2 synchronization boundary. */
public enum class SnapshotReplacementOrigin {
    /** Legacy import/restore/reset. A Cloudflare-ready guard must reject this path. */
    DIRECT,

    /** User explicitly chose to publish a bulk diff/tombstones to every synced device. */
    SYNCHRONIZED_BULK,

    /** Projection produced from the already-authoritative local replica. */
    SYNC_MATERIALIZER,

    /** Legacy compatibility rows derived from the durable typed content graph. */
    CONTENT_AUTHORITY_MATERIALIZER,
}

public fun interface SnapshotReplacementGuard {
    public suspend fun beforeReplace(
        origin: SnapshotReplacementOrigin,
        previous: AppSnapshot,
        requested: AppSnapshot,
    )
}

private val NO_PERSISTENCE_FAILURE: StateFlow<Throwable?> = MutableStateFlow(null).asStateFlow()

private suspend fun <T> joinHostTransaction(
    persistence: SnapshotPersistenceWorker?,
    block: suspend (writeHotRows: (AppSnapshot) -> Unit) -> T,
): T = persistence?.joiningHostTransaction(block) ?: block {}

/**
 * Latest-wins persistence worker. The conflated channel prevents a burst of reader/download
 * progress updates from retaining multiple multi-megabyte snapshots. Disk writes are serialized
 * with explicit flushes, and revision checks prevent an older delayed write from overwriting a
 * newer flushed state.
 *
 * C3-3 (docs/architecture/0007 §6.3.3): when the storage keeps the hot rows apart, a change of hot
 * rows only (a page turn, a downloaded page) writes just those rows; the JSON is encoded and
 * written, after a whole validate(), only when the cold part changed, on a whole flush, or when the
 * storage asks for a refresh.
 */
private class SnapshotPersistenceWorker(
    initial: AppSnapshot,
    private val storage: SnapshotStorage,
    /** The repository's latest snapshot, for a checkpoint the writer starts on its own. */
    private val current: () -> AppSnapshot,
    /** Where snapshots are encoded and written. */
    private val dispatcher: CoroutineDispatcher,
    /** Told when the background writer got a snapshot onto disk (after a failure, a retry that succeeds). */
    private val durable: suspend (AppSnapshot) -> Unit = {},
) {
    private val scopeJob: Job = SupervisorJob()
    private val scope = CoroutineScope(scopeJob + dispatcher)
    private val updates = Channel<AppSnapshot>(Channel.CONFLATED)
    private val writeMutex = Mutex()
    private val mutableFailure = MutableStateFlow<Throwable?>(null)

    /** The revision written last, as far as it needed writing. */
    private var writtenRevision = initial.revision

    /** The snapshot whose rows the storage keeps apart; null when unknown (a write failed half-way). */
    private var hotRows: AppSnapshot? = initial

    /**
     * A snapshot whose cold part is that of the JSON on disk; null when unknown (a write failed
     * half-way): the next write is then the whole JSON with every row, a consistent baseline.
     */
    private var jsonCold: AppSnapshot? = initial

    /** The revision of the snapshot whose JSON, hot fields included, is on disk. */
    private var jsonRevision: Long = storage.revisionOnDisk ?: initial.revision

    /** The whole write the writer scheduled on its own while the JSON is behind the rows. */
    private var checkpoint: Job? = null

    val failure: StateFlow<Throwable?> = mutableFailure.asStateFlow()

    init {
        launchPersistenceLoop()
        // Hot rows written in an earlier run that no JSON has yet (C3): an Android backup or an
        // older version reads the JSON alone, so it is written whole soon, not at the next change.
        if (storage.keepsHotApart && jsonRevision < initial.revision) scheduleCheckpoint(atOpen = true)
    }

    fun enqueue(snapshot: AppSnapshot) {
        updates.trySend(snapshot).getOrThrow()
    }

    suspend fun flush(snapshot: AppSnapshot, wholeSnapshot: Boolean) {
        try {
            persistIfNewer(snapshot, wholeSnapshot)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            mutableFailure.value = error
            throw error
        }
    }

    suspend fun close(snapshot: AppSnapshot) {
        // Closing is itself the final durability boundary. Once teardown starts, caller
        // cancellation must not cancel the flush and then terminate the only retrying writer.
        withContext(NonCancellable) {
            try {
                flush(snapshot, wholeSnapshot = true)
            } finally {
                updates.close()
                scopeJob.cancelAndJoin()
            }
        }
    }

    /**
     * C3-5: runs [block] with the writer held, handing it a function that writes a snapshot's hot
     * rows on the caller's thread, inside the SQL transaction the caller has open. Those rows are
     * taken as written only once [block] returns; when it throws, its transaction rolled back.
     */
    suspend fun <T> joiningHostTransaction(block: suspend (writeHotRows: (AppSnapshot) -> Unit) -> T): T =
        writeMutex.withLock {
            if (!storage.keepsHotApart) return@withLock block {}
            var joined: AppSnapshot? = null
            var committed = false
            try {
                block { next ->
                    // A cold part the JSON on disk does not have (a restore) is recorded with the
                    // rows: a process death before the next whole write must not pair the rows with
                    // the older JSON.
                    val cold = jsonCold
                    val json = if (cold == null || coldChanged(cold, next)) encodeJson(next) else null
                    storage.writeInHostTransaction(next.revision, json, hotRowsFor(next))
                    joined = next
                }.also { committed = true }
            } finally {
                storage.hostTransactionEnded(committed && joined != null)
                // When the host failed, its transaction rolled back as far as anyone knows: the
                // next write puts every row in place rather than trusting either state.
                if (joined != null) hotRows = if (committed) joined else null
            }
        }

    private fun launchPersistenceLoop() {
        scope.launch {
            for (first in updates) {
                val latest = awaitDebouncedSnapshot(first, updates)
                try {
                    persistIfNewer(latest, wholeSnapshot = false)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Throwable) {
                    // Keep the worker alive. A later mutation or explicit lifecycle flush retries
                    // with the newest complete snapshot and exposes the failure through [failure].
                    mutableFailure.value = error
                }
            }
        }
    }

    private suspend fun persistIfNewer(snapshot: AppSnapshot, wholeSnapshot: Boolean) = withContext(dispatcher) {
        writeMutex.withLock {
            writeIfNewer(snapshot, wholeSnapshot)
            // Every writer comes through here (the immediate flush, the background writer, an explicit flush, the checkpoint, the close),
            // and one that finds the snapshot written already is as good: it is on disk when this returns, whoever put it there.
            announceDurable(snapshot)
        }
    }

    /** Told to the observer; one that fails keeps what it holds for the next write (it is not a failure of the file). */
    private suspend fun announceDurable(snapshot: AppSnapshot) {
        try {
            durable(snapshot)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // The observer reports its own failure and tries again at the next durable snapshot.
        }
    }

    private fun writeIfNewer(snapshot: AppSnapshot, wholeSnapshot: Boolean) {
        if (alreadyWritten(snapshot, wholeSnapshot)) return
        val split = storage.keepsHotApart
        val cold = jsonCold
        val writeJson = !split || wholeSnapshot || cold == null || coldChanged(cold, snapshot) || storage.jsonRefreshDue()
        // Written even when only the revision moved: it is recorded with the rows, so a restart
        // never hands out a revision again.
        write(snapshot, writeJson, if (split) hotRowsFor(snapshot) else HotRows.Unchanged)
        writtenRevision = snapshot.revision
        mutableFailure.value = null
        if (split && jsonRevision < snapshot.revision) scheduleCheckpoint(atOpen = false)
    }

    /**
     * Writes the whole JSON after the storage's delay unless one is scheduled already: hot rows are
     * then never more than that delay ahead of the JSON, even when no change follows them.
     */
    private fun scheduleCheckpoint(atOpen: Boolean) {
        if (checkpoint?.isActive == true) return
        val after = storage.jsonCheckpointDelay(atOpen) ?: return
        checkpoint = scope.launch {
            delay(after)
            try {
                persistIfNewer(current(), wholeSnapshot = true)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                // As the loop does: the next write or flush retries, the failure is exposed.
                mutableFailure.value = error
            }
        }
    }

    /** Whether [snapshot] has nothing left to write (a [wholeSnapshot] flush still wants its JSON). */
    private fun alreadyWritten(snapshot: AppSnapshot, wholeSnapshot: Boolean): Boolean {
        // Older than the rows a host transaction already wrote (C3-5): its snapshot is queued next.
        val behindRows = (hotRows?.revision ?: 0L) > snapshot.revision
        val jsonBehind = wholeSnapshot && jsonRevision != snapshot.revision
        return when {
            behindRows || snapshot.revision < writtenRevision -> true
            snapshot.revision == writtenRevision -> !jsonBehind
            else -> false
        }
    }

    private fun write(snapshot: AppSnapshot, writeJson: Boolean, hot: HotRows) {
        // validate() runs on the whole snapshot only when it is written whole; the hot rows were
        // checked one by one when they were changed.
        val json = if (writeJson) encodeJson(snapshot) else null
        var written = false
        try {
            storage.write(snapshot.revision, json, hot)
            written = true
        } finally {
            // A write that failed may have failed half-way (the JSON written, its commit not): the
            // next one writes the whole JSON and puts every row in place, under a new pairing.
            if (storage.keepsHotApart) {
                hotRows = if (written) snapshot else null
                if (!written) jsonCold = null
            }
        }
        if (json != null) {
            jsonCold = snapshot
            jsonRevision = snapshot.revision
        }
    }

    /** [snapshot] encoded whole, after a whole validate(), with the marker of the storage's next JSON. */
    private fun encodeJson(snapshot: AppSnapshot): String =
        AppSnapshotJson.encode(snapshot.withHotStateMarker(storage.jsonMarker).validate())

    /** The rows to write so the storage holds [snapshot]'s. */
    private fun hotRowsFor(snapshot: AppSnapshot): HotRows {
        val written = hotRows ?: return HotRows.All(snapshot.hotState())
        val delta = hotDelta(written, snapshot)
        return if (delta.isEmpty) HotRows.Unchanged else HotRows.Changed(delta)
    }
}

/**
 * Wait for a quiet window instead of rewriting a multi-megabyte snapshot every fixed 350 ms
 * throughout continuous reader/download progress. The maximum latency still bounds foreground
 * data loss if a process terminates before a quiet window arrives. Nested coroutine timeouts make
 * both boundaries use the caller's scheduler, which also keeps the policy deterministically tested.
 */
internal suspend fun awaitDebouncedSnapshot(
    first: AppSnapshot,
    updates: ReceiveChannel<AppSnapshot>,
    quietMillis: Long = PERSISTENCE_DEBOUNCE_MILLIS,
    maximumLatencyMillis: Long = MAX_PERSISTENCE_LATENCY_MILLIS,
): AppSnapshot {
    var latest = first
    withTimeoutOrNull(maximumLatencyMillis) persistenceWindow@{
        while (true) {
            val newer = withTimeoutOrNull(quietMillis) {
                updates.receiveCatching().getOrNull()
            } ?: return@persistenceWindow
            if (newer.revision > latest.revision) latest = newer
        }
    }
    return latest
}

private const val PERSISTENCE_DEBOUNCE_MILLIS = 350L
private const val MAX_PERSISTENCE_LATENCY_MILLIS = 2_000L

private fun Manga.withFavoriteMutationMetadata(previous: Manga, modifiedAt: Long): Manga {
    val timestamp = maxOf(
        modifiedAt,
        previous.lastModifiedAt,
        previous.favoriteModifiedAt ?: Long.MIN_VALUE,
    )
    return copy(
        lastModifiedAt = timestamp,
        favoriteModifiedAt = timestamp,
        version = previous.version + 1,
    )
}

internal class RepositoryConstraintException(message: String) : IllegalArgumentException(message)

private fun AppSnapshot.defaultFavoriteCategoryId(): Long {
    val configured = settings.library.defaultCategoryId
    return configured.takeIf { id -> categories.any { it.id == id } } ?: Category.Default.id
}

private fun nextId(ids: Collection<Long>): Long = (ids.asSequence().filter { it > 0 }.maxOrNull() ?: 0L) + 1L

private fun nextRevision(current: Long, proposed: Long): Long {
    if (current < 0L || proposed < 0L || current >= Long.MAX_VALUE - 1L || proposed >= Long.MAX_VALUE - 1L) {
        throw RepositoryConstraintException("Snapshot revision is outside the supported range")
    }
    val next = maxOf(current + 1L, proposed)
    if (next >= Long.MAX_VALUE - 1L) {
        throw RepositoryConstraintException("Snapshot revision is outside the supported range")
    }
    return next
}

private fun validateChapter(chapter: Chapter) {
    if (chapter.lastPageRead < 0) throw RepositoryConstraintException("Chapter page index cannot be negative")
}

private fun accumulatedReadingTime(current: Long, added: Long): Long {
    if (current < 0L || added < 0L || current > Long.MAX_VALUE - added) {
        throw RepositoryConstraintException("Reading time overflowed")
    }
    return current + added
}

private fun validateDownload(item: DownloadQueueItem) {
    if (item.progress !in 0.0..1.0) {
        throw RepositoryConstraintException("Download progress must be between 0 and 1")
    }
    if (item.downloadedPages < 0 || item.totalPages < 0) {
        throw RepositoryConstraintException("Download page counts cannot be negative")
    }
    if (item.downloadedPages > item.totalPages && item.totalPages != 0) {
        throw RepositoryConstraintException("Downloaded pages cannot exceed total pages")
    }
}

private fun validateSettings(settings: AppSettings) {
    if (settings.library.portraitColumns <= 0 || settings.library.landscapeColumns <= 0) {
        throw RepositoryConstraintException("Library columns must be positive")
    }
    if (settings.downloads.parallelDownloads <= 0 || settings.downloads.parallelPages <= 0) {
        throw RepositoryConstraintException("Parallel download counts must be positive")
    }
}

private fun validateBackupState(state: BackupState) {
    if (state.intervalHours <= 0) throw RepositoryConstraintException("Backup interval must be positive")
    if (state.retainedBackupCount < 0) throw RepositoryConstraintException("Retained backup count cannot be negative")
}

private fun requireManga(state: AppSnapshot, mangaId: Long): Manga =
    state.mangas.firstOrNull { it.id == mangaId } ?: missing("Manga", mangaId)

private fun requireChapter(state: AppSnapshot, chapterId: Long): Chapter =
    state.chapters.firstOrNull { it.id == chapterId } ?: missing("Chapter", chapterId)

private fun missing(type: String, id: Any): Nothing = throw RepositoryConstraintException("$type $id does not exist")
