package dev.shinsou.kmp.download

import dev.shinsou.kmp.contract.ChapterPageProvider
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.CoroutineExceptionHandler
import dev.shinsou.kmp.data.SnapshotChange
import dev.shinsou.kmp.data.DownloadIdentities
import dev.shinsou.kmp.data.DownloadChangeBarrier
import dev.shinsou.kmp.data.AppSnapshot
import dev.shinsou.kmp.concurrent.runCatchingCancellable
import dev.shinsou.kmp.contract.DownloadPageFetcher
import dev.shinsou.kmp.data.ShinsouRepository
import dev.shinsou.kmp.domain.model.DownloadQueueItem
import dev.shinsou.kmp.domain.model.DownloadState
import dev.shinsou.kmp.files.AppFileSystem
import dev.shinsou.kmp.logging.Log
import dev.shinsou.kmp.crypto.Sha256
import dev.shinsou.kmp.domain.model.sourceFailureMarker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.withContext
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlin.time.Clock

/** Persistent, resumable chapter queue shared by all targets. */
public class DownloadManager(
    private val repository: ShinsouRepository,
    private val fileSystem: AppFileSystem,
    private val pageProvider: ChapterPageProvider,
    private val pageFetcher: DownloadPageFetcher,
    defaultDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val now: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    private val scopeJob = SupervisorJob()
    /** The last line of defence: a failure nothing below caught is logged, not thrown at the process. */
    private val scope = CoroutineScope(
        scopeJob + defaultDispatcher + CoroutineExceptionHandler { _, error ->
            Log.warn("Download", error) { "A download task failed unexpectedly" }
        },
    )
    /** Held while the rows downloads hang on are replaced, so nothing else touches queue files meanwhile. */
    private val changeMutex = Mutex()
    /** Set (under [schedulerMutex]) while a change is committed: no worker may start. */
    private var changing = false
    private val schedulerMutex = Mutex()
    private val progressMutex = Mutex()
    private val active = linkedMapOf<String, Job>()
    /** Entries being removed; the scheduler must not start them while their files are deleted. */
    private val removing = linkedMapOf<String, CompletableDeferred<Unit>>()
    private val globallyPaused = MutableStateFlow(false)
    private var pauseLoaded = false

    /** Whether the user paused the whole queue; it stays paused across restarts. */
    public val paused: StateFlow<Boolean> = globallyPaused.asStateFlow()

    private val barrier = object : DownloadChangeBarrier {
        override suspend fun <T : Any> around(
            requested: AppSnapshot?,
            mangaId: Long?,
            change: SnapshotChange,
            commit: suspend () -> T?,
        ): T? = changeAround(requested, mangaId, change, commit)

        override suspend fun <T> holding(block: suspend () -> T): T = changeMutex.withLock { block() }

        override suspend fun removeShown(itemId: String, identity: String): Unit =
            removeEntry(itemId, keepIfDownloaded = false, expected = identity)
    }

    init {
        repository.downloadBarrier = barrier
        scope.launch { schedulerMutex.withLock { loadPauseLocked() } }
    }

    private suspend fun loadPauseLocked() {
        if (pauseLoaded) return
        runCatchingCancellable { fileSystem.exists(PAUSED_PATH) }
            .onSuccess { globallyPaused.value = it; pauseLoaded = true }
            .onFailure { Log.warn("Download", it) { "Reading whether downloads are paused failed" } }
    }

    private suspend fun savePause(paused: Boolean) {
        runCatchingCancellable {
            if (paused) fileSystem.write(PAUSED_PATH, byteArrayOf(1)) else fileSystem.delete(PAUSED_PATH)
        }.onFailure { Log.warn("Download", it) { "Saving whether downloads are paused failed" } }
    }

    public suspend fun restoreQueue() {
        try {
            repository.currentSnapshot.downloadQueue.forEach { item ->
                try {
                    // Read again under the lock: the queue may have been replaced since.
                    changeMutex.withLock {
                        repository.currentSnapshot.downloadQueue.firstOrNull { it.id == item.id }
                            ?.let { restoreItem(it) }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (logged: Exception) {
                    // A file that cannot be read right now says nothing about the download: leave
                    // this entry as it is, and keep restoring the rest of the queue.
                    Log.warn("Download", logged) { "Restoring a queued download failed; leaving the entry for a later attempt" }
                }
            }
        } finally {
            schedule()
        }
    }

    private suspend fun restoreItem(item: DownloadQueueItem) {
        val identity = identityOf(item.mangaId, item.chapterId) ?: return
        val trusted = item.state == DownloadState.DOWNLOADED
        val completed = DownloadCompletionManifests
            .readPresent(fileSystem, item.mangaId, item.chapterId, identity, trusted)
            ?: if (trusted && item.totalPages > 0 && item.downloadedPages == item.totalPages) {
                DownloadCompletionManifests.readValidOrMigrateLegacy(
                    fileSystem,
                    item.mangaId,
                    item.chapterId,
                    item.totalPages,
                    identity,
                )
            } else {
                DownloadCompletionManifests.readValid(fileSystem, item.mangaId, item.chapterId, identity, trusted)
            }
        when {
            completed != null && item.state != DownloadState.DOWNLOADED -> {
                repository.setDownloadStateIfPresent(
                    item.id,
                    DownloadState.DOWNLOADED,
                    progress = 1.0,
                    downloadedPages = completed.pageCount,
                    totalPages = completed.pageCount,
                    updatedAt = now(),
                )
            }
            completed == null && item.state == DownloadState.DOWNLOADED -> {
                // A stale marker or a missing page must not leave the queue permanently
                // claiming that unreadable bytes are available offline.
                repository.setDownloadStateIfPresent(
                    item.id,
                    DownloadState.QUEUED,
                    progress = 0.0,
                    downloadedPages = 0,
                    totalPages = 0,
                    updatedAt = now(),
                )
            }
            item.state == DownloadState.DOWNLOADING -> {
                repository.setDownloadStateIfPresent(item.id, DownloadState.QUEUED, updatedAt = now())
            }
        }
    }

    public suspend fun enqueue(mangaId: Long, chapterId: Long): DownloadQueueItem {
        val item = repository.enqueueDownload(mangaId, chapterId, queuedAt = now())
        if (item.state == DownloadState.ERROR || item.state == DownloadState.PAUSED) {
            repository.setDownloadState(item.id, DownloadState.QUEUED, updatedAt = now())
        }
        schedule()
        return repository.currentSnapshot.downloadQueue.first { it.id == item.id }
    }

    public suspend fun retry(itemId: String) {
        repository.setDownloadState(
            itemId,
            DownloadState.QUEUED,
            progress = 0.0,
            downloadedPages = 0,
            totalPages = 0,
            updatedAt = now(),
        )
        schedule()
    }

    public suspend fun pause(itemId: String) {
        // Workers stay in [active] until they have stopped (they remove themselves), so a
        // concurrent removal always finds and waits for them.
        schedulerMutex.withLock { active[itemId] }?.cancelAndJoin()
        repository.setDownloadState(itemId, DownloadState.PAUSED, updatedAt = now())
        schedule()
    }

    public suspend fun resume(itemId: String) {
        repository.setDownloadState(itemId, DownloadState.QUEUED, updatedAt = now())
        schedule()
    }

    public suspend fun pauseAll(paused: Boolean) {
        val running = schedulerMutex.withLock {
            globallyPaused.value = paused
            pauseLoaded = true
            savePause(paused)
            if (paused) active.values.toList() else emptyList()
        }
        if (paused) {
            running.forEach { it.cancelAndJoin() }
            repository.currentSnapshot.downloadQueue
                .filter { it.state == DownloadState.DOWNLOADING || it.state == DownloadState.QUEUED }
                .forEach { item ->
                    repository.setDownloadStateIfPresent(item.id, DownloadState.PAUSED, updatedAt = now())
            }
        } else {
            repository.currentSnapshot.downloadQueue
                .filter { it.state == DownloadState.PAUSED }
                .forEach { repository.setDownloadStateIfPresent(it.id, DownloadState.QUEUED, updatedAt = now()) }
            schedule()
        }
    }

    /**
     * A pause the system asked for: exactly [ids] (saved by the caller beforehand) stop. The
     * global pause is left alone, so a pause the user chose is never lifted by recovery.
     */
    public suspend fun pauseForSystem(ids: Set<String>) {
        // Waiting entries are paused under the scheduler lock so none of them starts meanwhile.
        val running = schedulerMutex.withLock {
            repository.currentSnapshot.downloadQueue
                .filter { it.id in ids && it.state == DownloadState.QUEUED && it.id !in active }
                .forEach { repository.setDownloadStateIfPresent(it.id, DownloadState.PAUSED, updatedAt = now()) }
            ids.mapNotNull { active[it] }
        }
        // Running ones are stopped first; otherwise a progress update could overwrite PAUSED.
        running.forEach { it.cancelAndJoin() }
        repository.currentSnapshot.downloadQueue
            .filter { it.id in ids && (it.state == DownloadState.DOWNLOADING || it.state == DownloadState.QUEUED) }
            .forEach { repository.setDownloadStateIfPresent(it.id, DownloadState.PAUSED, updatedAt = now()) }
    }

    /** Undoes [pauseForSystem] for [ids] (null: every paused entry); entries the user paused stay. */
    public suspend fun resumeAfterSystem(ids: Set<String>?) {
        repository.currentSnapshot.downloadQueue
            .filter { it.state == DownloadState.PAUSED && (ids == null || it.id in ids) }
            .forEach { repository.setDownloadStateIfPresent(it.id, DownloadState.QUEUED, updatedAt = now()) }
        schedule()
    }

    public suspend fun remove(itemId: String): Unit = removeEntry(itemId, keepIfDownloaded = false)

    /**
     * Bulk removal of waiting or failed chapters. The running download is stopped first, and its
     * state is read only after it has fully stopped, so a chapter that finished in the meantime
     * keeps its files and queue entry.
     */
    public suspend fun removeUnfinished(itemId: String): Unit = removeEntry(itemId, keepIfDownloaded = true)

    /** With [expected], only the entry that is still that chapter is touched (its worker included). */
    private suspend fun removeEntry(itemId: String, keepIfDownloaded: Boolean, expected: String? = null) {
        val done = CompletableDeferred<Unit>()
        // A second removal of the same entry waits for the first (and shares its outcome)
        // instead of racing it.
        val (owner, running) = schedulerMutex.withLock {
            removing[itemId]?.let { return@withLock it to null }
            // Another chapter has these ids now: its worker is not ours to stop.
            if (!stillNames(itemId, expected)) return@withLock null to null
            removing[itemId] = done
            done to active[itemId]
        }
        if (owner !== done) {
            owner?.await()
            // The other removal may have meant another chapter: look again.
            if (owner != null && expected != null) removeEntry(itemId, keepIfDownloaded, expected)
            return
        }
        var failure: Throwable? = null
        // Rethrows unchanged; the catch only records the failure for the finally block.
        @Suppress("SuspendFunSwallowedCancellation") try {
            running?.cancelAndJoin()
            changeMutex.withLock {
                val item = repository.currentSnapshot.downloadQueue.firstOrNull { it.id == itemId }
                    ?: return@withLock
                if (keepIfDownloaded && item.state == DownloadState.DOWNLOADED) return@withLock
                // Held with the lock a replacement needs: the ids cannot change hands until the files are gone.
                if (!stillNames(itemId, expected)) return@withLock
                deleteFiles(item)
                repository.removeDownload(itemId)
            }
        } catch (error: Throwable) {
            failure = error
            throw error
        } finally {
            // Must run even when this caller is cancelled, or the entry stays reserved for good.
            withContext(NonCancellable) {
                // A cancelled caller stops joining early; the worker must be gone before another
                // removal or download may touch this chapter's files.
                running?.join()
                // The entry stayed (its files could not be deleted, or it is another chapter by
                // now) and its worker was stopped: it must not be left "downloading".
                if (running != null) requeueStopped(itemId)
                schedulerMutex.withLock { removing.remove(itemId) }
                failure?.let(done::completeExceptionally) ?: done.complete(Unit)
                schedule()
            }
        }
    }

    /** Whether the entry [itemId] is still the chapter [expected]; always true without an expectation. */
    private fun stillNames(itemId: String, expected: String?): Boolean {
        if (expected == null) return true
        return repository.currentSnapshot.downloadQueue
            .any { it.id == itemId && identities().of(it.mangaId, it.chapterId) == expected }
    }

    private suspend fun deleteFiles(item: DownloadQueueItem) {
        val directory = directory(item.mangaId, item.chapterId)
        // Android and iOS report a failure by the result; "false" also means there was nothing to delete.
        check(fileSystem.deleteTree(directory) || fileSystem.list(directory).isEmpty()) {
            "Downloaded files could not be deleted"
        }
    }

    private suspend fun requeueStopped(itemId: String) {
        runCatchingCancellable {
            if (repository.currentSnapshot.downloadQueue.any { it.id == itemId && it.state == DownloadState.DOWNLOADING }) {
                repository.setDownloadStateIfPresent(itemId, DownloadState.QUEUED, updatedAt = now())
            }
        }.onFailure { Log.warn("Download", it) { "Requeueing a download that was not removed failed" } }
    }

    /**
     * Start-up no longer reads every page, so a truncated or corrupted page is found when the
     * chapter is opened. The entry must not keep claiming the chapter is available offline (it
     * could then never be downloaded again without deleting it by hand): download it again.
     */
    internal suspend fun requeueBrokenDownload(mangaId: Long, chapterId: Long) {
        val item = repository.currentSnapshot.downloadQueue.firstOrNull {
            it.mangaId == mangaId && it.chapterId == chapterId && it.state == DownloadState.DOWNLOADED
        } ?: return
        // Back into the visible queue first ("Clear completed" hides finished entries): a hidden
        // entry gets no background keep-alive, and its failure would not show up for a retry.
        repository.enqueueDownload(mangaId, chapterId, queuedAt = now())
        repository.setDownloadState(
            item.id,
            DownloadState.QUEUED,
            progress = 0.0,
            downloadedPages = 0,
            totalPages = 0,
            updatedAt = now(),
        )
        schedule()
    }

    public suspend fun downloadedPages(mangaId: Long, chapterId: Long): List<String> {
        val identity = identityOf(mangaId, chapterId) ?: return emptyList()
        val trusted = repository.currentSnapshot.downloadQueue.any {
            it.mangaId == mangaId && it.chapterId == chapterId && it.state == DownloadState.DOWNLOADED
        }
        return DownloadCompletionManifests.readValid(fileSystem, mangaId, chapterId, identity, trusted)
            ?.pages
            ?.sortedBy { it.index }
            ?.map { fileSystem.uri("${directory(mangaId, chapterId)}/${it.fileName}") }
            .orEmpty()
    }

    /** Indexed once per library version: queue updates leave the title and chapter lists as they are. */
    @kotlin.concurrent.Volatile
    private var indexed: IndexedLibrary? = null

    private class IndexedLibrary(val snapshot: AppSnapshot) {
        val identities = DownloadIdentities(snapshot)
    }

    private fun identities(): DownloadIdentities {
        val snapshot = repository.currentSnapshot
        val library = indexed?.takeIf {
            it.snapshot.mangas === snapshot.mangas && it.snapshot.chapters === snapshot.chapters
        } ?: IndexedLibrary(snapshot).also { indexed = it }
        return library.identities
    }

    private fun identityOf(mangaId: Long, chapterId: Long): String? =
        DownloadCompletionManifests.identity(identities(), mangaId, chapterId)

    /**
     * Suspends until every currently queued download has reached a terminal or paused state.
     * This is also useful for platform shutdown and deterministic background-work tests.
     */
    public suspend fun awaitIdle() {
        while (true) {
            // Nothing starts while the library is being replaced: wait that out instead of spinning.
            if (schedulerMutex.withLock { changing }) changeMutex.withLock {}
            val jobs = schedulerMutex.withLock { active.values.toList() }
            if (jobs.isNotEmpty()) {
                jobs.joinAll()
                continue
            }

            // An entry being removed is never started, so it is not work to wait for.
            val beingRemoved = schedulerMutex.withLock { removing.keys.toSet() }
            val hasQueuedWork = repository.currentSnapshot.downloadQueue.any {
                it.state == DownloadState.QUEUED && it.id !in beingRemoved
            }
            if (globallyPaused.value || !hasQueuedWork) return
            schedule()
        }
    }

    public suspend fun close() {
        if (repository.downloadBarrier === barrier) repository.downloadBarrier = null
        scopeJob.cancelAndJoin()
    }

    /**
     * Stops the workers [commit] pulls the rows out from under, commits, and only after it succeeded
     * tidies the files. Workers never take [changeMutex], so joining them under it cannot deadlock.
     */
    private suspend fun <T : Any> changeAround(
        requested: AppSnapshot?,
        mangaId: Long?,
        change: SnapshotChange,
        commit: suspend () -> T?,
    ): T? = changeMutex.withLock {
        val previous = repository.currentSnapshot
        val whole = change == SnapshotChange.WHOLE_REPLACEMENT
        var stopped = emptySet<String>()
        try {
            val running = schedulerMutex.withLock {
                changing = true
                val before = DownloadIdentities(previous)
                val after = requested?.let(::DownloadIdentities)
                val affected = previous.downloadQueue.filter { item ->
                    when {
                        whole -> true
                        after == null -> item.mangaId == mangaId
                        else -> before.of(item.mangaId, item.chapterId) != after.of(item.mangaId, item.chapterId)
                    }
                }.mapTo(mutableSetOf()) { it.id }
                // A whole replacement also stops a worker whose entry is already gone.
                active.filterKeys { whole || it in affected }.toMap()
            }
            stopped = running.keys
            running.values.forEach { it.cancelAndJoin() }
            val result = commit()
            if (result != null) {
                withContext(NonCancellable) {
                    runCatchingCancellable { reconcileDownloadFiles(fileSystem, previous, repository.currentSnapshot, whole) }
                        .onFailure { Log.warn("Download", it) { "Tidying downloads after a library change failed" } }
                }
            }
            result
        } finally {
            withContext(NonCancellable) {
                // The stopped workers left their entries "downloading"; so can a replacement that
                // was planned while one was still running.
                val interrupted = schedulerMutex.withLock {
                    repository.currentSnapshot.downloadQueue.filter {
                        it.state == DownloadState.DOWNLOADING && (whole || it.id in stopped) && it.id !in active
                    }
                }
                // A failed write must not leave the queue closed; the next launch requeues such entries.
                runCatchingCancellable {
                    interrupted.forEach {
                        repository.setDownloadStateIfPresent(it.id, DownloadState.QUEUED, updatedAt = now())
                    }
                }.onFailure { Log.warn("Download", it) { "Requeueing interrupted downloads failed" } }
                schedulerMutex.withLock { changing = false }
                schedule()
            }
        }
    }

    private suspend fun schedule(): Unit {
        schedulerMutex.withLock {
            loadPauseLocked()
            if (globallyPaused.value || changing) return
            val limit = repository.currentSnapshot.settings.downloads.parallelDownloads.coerceIn(1, 10)
            val available = limit - active.size
            if (available <= 0) return
            val candidates = repository.currentSnapshot.downloadQueue
                .asSequence()
                .filter { it.state == DownloadState.QUEUED && it.id !in active && it.id !in removing }
                .sortedBy { it.position }
                .take(available)
                .toList()
            candidates.forEach { item ->
                // ATOMIC: the body (and its finally) always runs, even for a worker cancelled before
                // it was dispatched; otherwise that worker would hold its [active] slot for good.
                active[item.id] = scope.launch(start = CoroutineStart.ATOMIC) {
                    try {
                        download(item)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Throwable) {
                        repository.setDownloadStateIfPresent(
                            item.id,
                            DownloadState.ERROR,
                            updatedAt = now(),
                            errorMessage = error.sourceFailureMarker() ?: error.message ?: "Download failed",
                        )
                    } finally {
                        // Also when cancelled: an entry left in [active] could never run again.
                        withContext(NonCancellable) {
                            schedulerMutex.withLock { active.remove(item.id) }
                            schedule()
                        }
                    }
                }
            }
        }
    }

    private suspend fun download(item: DownloadQueueItem) {
        // No such chapter any more: its entry is gone with it.
        identityOf(item.mangaId, item.chapterId)?.let { download(item, it) }
    }

    private suspend fun download(item: DownloadQueueItem, identity: String) {
        repository.setDownloadStateIfPresent(item.id, DownloadState.DOWNLOADING, updatedAt = now()) ?: return
        val pages = pageProvider.pages(item.mangaId, item.chapterId).sortedBy { it.index }
        require(pages.isNotEmpty()) { "Chapter returned no pages" }
        require(pages.map { it.index }.toSet().size == pages.size) { "Chapter returned duplicate page indexes" }
        require(pages.all { it.index >= 0 }) { "Chapter returned a negative page index" }
        // Downloads restart from a clean directory. Otherwise a failed older attempt can leave
        // enough page files for the reader to mistake a partial or changed chapter for complete.
        fileSystem.deleteTree(directory(item.mangaId, item.chapterId))
        repository.setDownloadStateIfPresent(
            item.id,
            DownloadState.DOWNLOADING,
            totalPages = pages.size,
            downloadedPages = 0,
            progress = 0.0,
            updatedAt = now(),
        )

        var completed = 0
        val completedPages = mutableListOf<DownloadCompletionPage>()
        val semaphore = Semaphore(
            repository.currentSnapshot.settings.downloads.parallelPages.coerceIn(1, 15),
        )
        coroutineScope {
            pages.map { page ->
                async {
                semaphore.withPermit {
                    val downloaded = pageFetcher.fetch(page)
                    require(downloaded.bytes.isNotEmpty()) { "Page ${page.index + 1} returned no data" }
                    val pageStem = "${directory(item.mangaId, item.chapterId)}/page-${page.index}"
                    val path = "$pageStem.${extension(downloaded.contentType, page.url)}"
                    val sidecarPath = "$pageStem.transform"
                    // Image decoding/encoding is platform-specific. Persist the deterministic
                    // operation beside raw bytes so offline Coil applies exactly the online path.
                    page.imageTransform?.let { fileSystem.write(sidecarPath, it.encodeSidecar()) }
                        ?: fileSystem.delete(sidecarPath)
                    fileSystem.write(path, downloaded.bytes)
                    progressMutex.withLock {
                        completedPages += DownloadCompletionPage(
                            index = page.index,
                            fileName = path.substringAfterLast('/'),
                            transformFileName = page.imageTransform?.let { sidecarPath.substringAfterLast('/') },
                            byteSize = downloaded.bytes.size.toLong(),
                            plaintextDigest = Sha256.hex(downloaded.bytes),
                        )
                        completed += 1
                        repository.setDownloadStateIfPresent(
                            item.id,
                            DownloadState.DOWNLOADING,
                            progress = completed.toDouble() / pages.size,
                            downloadedPages = completed,
                            totalPages = pages.size,
                            updatedAt = now(),
                        )
                    }
                }
                }
            }.awaitAll()
        }

        // Removed or re-pointed without a replacement (a deleted title): what was fetched is not it.
        if (identityOf(item.mangaId, item.chapterId) != identity) {
            repository.setDownloadStateIfPresent(item.id, DownloadState.QUEUED, updatedAt = now())
            return
        }
        DownloadCompletionManifests.publish(
            fileSystem = fileSystem,
            mangaId = item.mangaId,
            chapterId = item.chapterId,
            pages = completedPages,
            identity = identity,
        )
        repository.setDownloadStateIfPresent(
            item.id,
            DownloadState.DOWNLOADED,
            progress = 1.0,
            downloadedPages = pages.size,
            totalPages = pages.size,
            updatedAt = now(),
        )
    }

    private fun directory(mangaId: Long, chapterId: Long): String =
        DownloadCompletionManifests.directory(mangaId, chapterId)

    private fun extension(contentType: String?, url: String): String {
        val mime = contentType?.substringBefore(';')?.trim()?.lowercase()
        return when (mime) {
            "image/png" -> "png"
            "image/webp" -> "webp"
            "image/gif" -> "gif"
            "image/avif" -> "avif"
            "image/jpeg", "image/jpg" -> "jpg"
            else -> url.substringBefore('?').substringAfterLast('.', "jpg")
                .lowercase().takeIf { it in setOf("jpg", "jpeg", "png", "webp", "gif", "avif") } ?: "jpg"
        }
    }

    private companion object {
        const val PAUSED_PATH = "downloads/queue-paused"
    }
}
