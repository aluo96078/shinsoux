package dev.shinsou.kmp.download

import dev.shinsou.kmp.concurrent.runCatchingCancellable
import dev.shinsou.kmp.data.AppSnapshot
import dev.shinsou.kmp.domain.model.DownloadState
import dev.shinsou.kmp.files.AppFileSystem
import dev.shinsou.kmp.logging.Log
import dev.shinsou.kmp.domain.model.ExtensionDownloadEntryV2
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Progress of the manga and novel queues together, as a platform keep-alive shows it. */
public data class BackgroundDownloadStatus(
    val done: Int,
    val total: Int,
    val current: String?,
    /** One entry per title with chapters still waiting, the one downloading now first. */
    val works: List<BackgroundDownloadWork> = emptyList(),
)

/** One title's share of [BackgroundDownloadStatus]; [chapter] is the one downloading now, if any. */
public data class BackgroundDownloadWork(
    val title: String,
    val done: Int,
    val total: Int,
    val chapter: String?,
)

/**
 * Null when no chapter is queued or downloading, so nothing needs the process kept alive. What
 * waits in a queue that is paused as a whole ([mangaPaused], [novelsPaused]) is not queued work:
 * it starts only when the user resumes that queue.
 */
public fun backgroundDownloadStatus(
    snapshot: AppSnapshot,
    novels: List<ExtensionDownloadEntryV2>,
    mangaPaused: Boolean = false,
    novelsPaused: Boolean = false,
): BackgroundDownloadStatus? {
    val manga = snapshot.downloadQueue.filter { it.visibleInQueue && !(mangaPaused && it.state == DownloadState.QUEUED) }
    val waitingNovels = novels.filterNot { novelsPaused && it.state == DownloadState.QUEUED }
    val pending = manga.count { it.state.pending() } + waitingNovels.count { it.state.pending() }
    if (pending == 0) return null
    val done = manga.count { it.state == DownloadState.DOWNLOADED } +
        waitingNovels.count { it.state == DownloadState.DOWNLOADED }
    val current = manga.firstOrNull { it.state == DownloadState.DOWNLOADING }?.let { item ->
        val title = snapshot.mangas.firstOrNull { it.id == item.mangaId }?.title
        val chapter = snapshot.chapters.firstOrNull { it.id == item.chapterId }?.name
        listOfNotNull(title, chapter).joinToString(" · ").ifEmpty { null }
    } ?: waitingNovels.firstOrNull { it.state == DownloadState.DOWNLOADING }
        ?.let { "${it.publicationTitle} · ${it.unitTitle}" }

    // Only what the queue names: the library can be far larger than the queue.
    val queuedMangaIds = manga.mapTo(HashSet()) { it.mangaId }
    val activeChapterIds = manga.filter { it.state == DownloadState.DOWNLOADING }.mapTo(HashSet()) { it.chapterId }
    val mangaTitles = snapshot.mangas.filter { it.id in queuedMangaIds }.associate { it.id to it.title }
    val chapterNames = if (activeChapterIds.isEmpty()) {
        emptyMap()
    } else {
        snapshot.chapters.filter { it.id in activeChapterIds }.associate { it.id to it.name }
    }
    val works = buildList {
        manga.groupBy { it.mangaId }.forEach { (mangaId, items) ->
            val downloading = items.firstOrNull { it.state == DownloadState.DOWNLOADING }
            add(
                WorkTally(
                    title = mangaTitles[mangaId] ?: mangaId.toString(),
                    states = items.map { it.state },
                    chapter = downloading?.let { chapterNames[it.chapterId] },
                ),
            )
        }
        waitingNovels.groupBy { it.sourceKey to it.remotePublicationId }.forEach { (_, items) ->
            add(
                WorkTally(
                    title = items.first().publicationTitle,
                    states = items.map { it.state },
                    chapter = items.firstOrNull { it.state == DownloadState.DOWNLOADING }?.unitTitle,
                ),
            )
        }
    }
        .filter { tally -> tally.states.any { it.pending() } }
        // Stable: titles keep their queue order, with the ones downloading now on top.
        .sortedByDescending { tally -> tally.states.any { it == DownloadState.DOWNLOADING } }
        .map { tally ->
            val workDone = tally.states.count { it == DownloadState.DOWNLOADED }
            BackgroundDownloadWork(
                title = tally.title.forDisplay(),
                done = workDone,
                total = workDone + tally.states.count { it.pending() },
                chapter = tally.chapter?.forDisplay(),
            )
        }
    return BackgroundDownloadStatus(
        done = done,
        total = done + pending,
        current = current?.forDisplay(MAX_DISPLAY_CHARS * 2),
        works = works,
    )
}

/** Names come from sources; a notification or tray line has a size budget. */
private const val MAX_DISPLAY_CHARS = 60

private fun String.forDisplay(limit: Int = MAX_DISPLAY_CHARS): String {
    val line = replace(Regex("\\s+"), " ").trim()
    return if (line.length <= limit) line else line.take(limit - 1).trimEnd() + "…"
}

private class WorkTally(val title: String, val states: List<DownloadState>, val chapter: String?)

private fun DownloadState.pending() = this == DownloadState.QUEUED || this == DownloadState.DOWNLOADING

private fun DownloadState.pendingIn(queuePaused: Boolean) = pending() && !(queuePaused && this == DownloadState.QUEUED)

/**
 * Both download queues as one piece of background work, shared by every platform. A platform
 * keeps the process alive while [status] is non-null and calls [suspendForSystem] when the OS is
 * about to stop it. The entries that were waiting or running are paused and saved by id, so
 * [resumeAfterSystem] (on the next foreground or launch, even after the process was killed)
 * restarts exactly those and leaves entries the user paused alone.
 *
 * The pause callbacks stop exactly the given entries, which are on disk in the mark first; the
 * resume callbacks queue the given entries again, or every paused entry (null) after a damaged mark.
 */
public class BackgroundDownloadCoordinator(
    private val snapshot: StateFlow<AppSnapshot>,
    private val novels: StateFlow<List<ExtensionDownloadEntryV2>>,
    private val mangaPaused: StateFlow<Boolean>,
    private val novelsPaused: StateFlow<Boolean>,
    private val pauseManga: suspend (Set<String>) -> Unit,
    private val resumeManga: suspend (Set<String>?) -> Unit,
    private val pauseNovels: suspend (Set<String>) -> Unit,
    private val resumeNovels: suspend (Set<String>?) -> Unit,
    private val fileSystem: AppFileSystem?,
    scope: CoroutineScope,
) {
    private val transitions = Mutex()
    private var pausedBySystem: SystemPausedQueues? = null
    /** Counts system stops in this process; a resume prepared before one yields to it. */
    private var stops = 0L

    /** The novel queue loads asynchronously at startup; a stop before that is applied once it has. */
    private var novelsRestored = false
    private var stopBeforeNovelsRestored = false

    /** For [resumeAfterSystem]: a resume prepared at this point yields to any later stop. */
    public suspend fun stopCount(): Long = transitions.withLock { stops }

    /**
     * Computed straight from the queues, with no buffered value in between: right after
     * [resumeAfterSystem] its first value already reflects the resumed work.
     */
    public val liveStatus: Flow<BackgroundDownloadStatus?> =
        combine(snapshot, novels, mangaPaused, novelsPaused, ::backgroundDownloadStatus).distinctUntilChanged()

    /** Read straight from the queues now; for decisions that must not see a stale [status]. */
    public fun currentStatus(): BackgroundDownloadStatus? =
        backgroundDownloadStatus(snapshot.value, novels.value, mangaPaused.value, novelsPaused.value)

    public val status: StateFlow<BackgroundDownloadStatus?> =
        combine(snapshot, novels, mangaPaused, novelsPaused, ::backgroundDownloadStatus)
            .stateIn(scope, SharingStarted.Eagerly, currentStatus())

    /**
     * Pauses the queues that still have work because the system is about to stop the app.
     * [stillApplies] is checked once the transition lock is held, so a return to the foreground
     * that won the race is not undone.
     */
    public suspend fun suspendForSystem(stillApplies: () -> Boolean = { true }): Unit = transitions.withLock {
        if (!stillApplies()) return@withLock
        // Counted even with nothing pending right now (startup may not have restored the queues
        // yet): a startup or foreground resume prepared before this stop must still yield to it.
        stops++
        if (!novelsRestored) stopBeforeNovelsRestored = true
        pauseRunningLocked()
    }

    /**
     * Called once the novel queue has loaded and before its downloads may start. A system stop
     * that came while it was still loading could not pause it then, so it is applied now.
     */
    public suspend fun novelQueueRestored(): Unit = transitions.withLock {
        novelsRestored = true
        if (!stopBeforeNovelsRestored) return@withLock
        stopBeforeNovelsRestored = false
        pauseRunningLocked()
    }

    private suspend fun pauseRunningLocked() {
        val current = loadPausedBySystem() ?: return
        val manga = snapshot.value.downloadQueue
            .filter { it.visibleInQueue && it.state.pendingIn(mangaPaused.value) }
            .mapTo(mutableSetOf()) { it.id }
        val novel = novels.value.filter { it.state.pendingIn(novelsPaused.value) }.mapTo(mutableSetOf()) { it.id }
        if (manga.isEmpty() && novel.isEmpty()) return
        val marked = current.copy(manga = current.manga + manga, novels = current.novels + novel)
        // Saved before pausing, and only these entries are paused: whatever is paused is always
        // in the mark, even if the process dies right after. If it cannot be saved, nothing is
        // paused; a frozen download simply restarts on launch.
        if (!savePausedBySystem(marked)) return
        if (manga.isNotEmpty()) {
            runCatchingCancellable { pauseManga(manga) }.rethrowCancellation()
                .onFailure { Log.warn("Download", it) { "Pausing the manga download queue for a system stop failed" } }
        }
        if (novel.isNotEmpty()) {
            runCatchingCancellable { pauseNovels(novel) }.rethrowCancellation()
                .onFailure { Log.warn("Download", it) { "Pausing the novel download queue for a system stop failed" } }
        }
    }

    /**
     * Resumes only the queues [suspendForSystem] paused; safe to call on every foreground and
     * launch. Each mark is cleared only after its queue resumed, so a failure is retried next time.
     */
    public suspend fun resumeAfterSystem(unlessStoppedSince: Long? = null): Unit = transitions.withLock {
        // The system stopped the work again after the caller began (startup still hydrating
        // when the job was stopped): leave it to the next foreground or job run.
        if (unlessStoppedSince != null && stops != unlessStoppedSince) return@withLock
        // A newer run wants the work back, including a stop still waiting for the novel queue.
        stopBeforeNovelsRestored = false
        var paused = loadPausedBySystem() ?: return@withLock
        if (paused.everything) {
            val manga = runCatchingCancellable { resumeManga(null) }.rethrowCancellation()
                .onFailure { Log.warn("Download", it) { "Resuming the manga download queue after a system stop failed" } }.isSuccess
            val novel = runCatchingCancellable { resumeNovels(null) }.rethrowCancellation()
                .onFailure { Log.warn("Download", it) { "Resuming the novel download queue after a system stop failed" } }.isSuccess
            if (manga && novel) savePausedBySystem(SystemPausedQueues())
            return@withLock
        }
        if (paused.manga.isNotEmpty() &&
            runCatchingCancellable { resumeManga(paused.manga) }.rethrowCancellation()
                .onFailure { Log.warn("Download", it) { "Resuming paused manga downloads after a system stop failed" } }.isSuccess
        ) {
            paused = paused.copy(manga = emptySet())
            savePausedBySystem(paused)
        }
        if (paused.novels.isNotEmpty() &&
            runCatchingCancellable { resumeNovels(paused.novels) }.rethrowCancellation()
                .onFailure { Log.warn("Download", it) { "Resuming paused novel downloads after a system stop failed" } }.isSuccess
        ) {
            paused = paused.copy(novels = emptySet())
            savePausedBySystem(paused)
        }
    }

    /**
     * True when a system stop left entries paused that [resumeAfterSystem] would restart, so a
     * platform knows to ask for a later background run. An unreadable mark counts as work.
     */
    public suspend fun hasSystemPausedWork(): Boolean = transitions.withLock {
        val paused = loadPausedBySystem() ?: return@withLock true
        paused.everything || paused.manga.isNotEmpty() || paused.novels.isNotEmpty()
    }

    /** Null when the saved state cannot be read right now; it is read again next time. */
    private suspend fun loadPausedBySystem(): SystemPausedQueues? {
        pausedBySystem?.let { return it }
        val files = fileSystem ?: return SystemPausedQueues().also { pausedBySystem = it }
        val bytes = runCatchingCancellable { files.read(PATH) }.rethrowCancellation()
            .onFailure { Log.warn("Download", it) { "Reading the system-paused download marks failed; trying again later" } }
            .getOrElse { return null }
        // Some platforms (iOS NSData) answer an unreadable file the same as a missing one.
        if (bytes == null &&
            runCatchingCancellable { files.exists(PATH) }.rethrowCancellation()
                .onFailure { Log.warn("Download", it) { "Checking for the system-paused download marks failed; trying again later" } }
                .getOrDefault(true)
        ) {
            return null
        }
        val stored = when (bytes) {
            null -> SystemPausedQueues()
            // A damaged mark must not strand a queue paused for good; resuming both is the safe side.
            else -> runCatchingCancellable { json.decodeFromString(SystemPausedQueues.serializer(), bytes.decodeToString()) }
                .getOrElse {
                    Log.warn("Download", it) { "The system-paused download marks were damaged; resuming everything" }
                    SystemPausedQueues(everything = true)
                }
        }
        return stored.also { pausedBySystem = it }
    }

    /** The in-memory copy follows only a successful write, so memory never claims more than disk. */
    private suspend fun savePausedBySystem(value: SystemPausedQueues): Boolean {
        val files = fileSystem
        if (files != null) {
            val written = runCatchingCancellable {
                files.write(PATH, json.encodeToString(SystemPausedQueues.serializer(), value).encodeToByteArray())
            }.rethrowCancellation()
                .onFailure { Log.warn("Download", it) { "Saving the system-paused download marks failed" } }
            if (written.isFailure) return false
        }
        pausedBySystem = value
        return true
    }

    private companion object {
        const val PATH = "downloads/system-paused.json"
        val json = Json { ignoreUnknownKeys = true }
    }
}

/** Queue entry ids a system pause stopped, per queue. */
@Serializable
private data class SystemPausedQueues(
    val manga: Set<String> = emptySet(),
    val novels: Set<String> = emptySet(),
    /** Read from a damaged mark: every paused entry is resumed rather than any left stranded. */
    val everything: Boolean = false,
)

private fun <T> Result<T>.rethrowCancellation(): Result<T> =
    onFailure { if (it is CancellationException) throw it }
