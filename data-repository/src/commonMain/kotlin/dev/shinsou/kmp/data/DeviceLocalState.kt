package dev.shinsou.kmp.data

import dev.shinsou.kmp.domain.model.BackupStatus
import dev.shinsou.kmp.domain.model.Chapter
import dev.shinsou.kmp.domain.model.Manga

/**
 * What a chapter is, independent of its numeric ids (a reset or a restore hands those out again):
 * the source, the title's URL and the chapter's URL. A row without a URL falls back to its name.
 * Built once per snapshot so that checking a whole queue does not scan the library per entry.
 */
public class DownloadIdentities(snapshot: AppSnapshot) {
    private val mangas by lazy { snapshot.mangas.associateBy { it.id } }
    private val chapters by lazy { snapshot.chapters.associateBy { it.id } }

    /** Null when the snapshot has no such chapter of that title. */
    public fun of(mangaId: Long, chapterId: Long): String? = mangas[mangaId]?.let { manga ->
        chapters[chapterId]?.takeIf { it.mangaId == mangaId }?.let { chapter ->
            identity(manga, chapter)
        }
    }

    public companion object {
        /** The identity of [chapter] of [manga], from rows held outside a snapshot (a screen's). */
        public fun identity(manga: Manga, chapter: Chapter): String =
            listOf(manga.source.toString(), manga.url.ifBlank { manga.title }, chapter.url.ifBlank { chapter.name })
                .joinToString("\u0000")
    }
}

/**
 * [this] is about to replace [current] on this device (a restore or an import). What describes this
 * device stays: the download queue (only entries still naming the same chapter, since those are the
 * files on disk), the library updates (same rule), and the proxy credential, which only follows the
 * Worker address it was entered for.
 */
public fun AppSnapshot.keepingDeviceState(current: AppSnapshot): AppSnapshot {
    val before = DownloadIdentities(current)
    val after = DownloadIdentities(this)
    fun sameChapter(mangaId: Long, chapterId: Long): Boolean =
        after.of(mangaId, chapterId).let { it != null && it == before.of(mangaId, chapterId) }

    val local = current.settings.advanced
    val proxyChanged = settings.advanced.proxyWorkerUrl.proxyAddress() != local.proxyWorkerUrl.proxyAddress()
    val advanced = settings.advanced.copy(
        proxyApiKey = if (proxyChanged) "" else local.proxyApiKey,
        proxyEnabled = settings.advanced.proxyEnabled && !proxyChanged,
    )
    val status = backupState.status.takeUnless { it == BackupStatus.CREATING || it == BackupStatus.RESTORING }
    return copy(
        settings = settings.copy(advanced = advanced),
        backupState = backupState.copy(
            status = status ?: BackupStatus.IDLE,
            // Without an address there is nothing to confirm.
            proxyReviewRequired = settings.advanced.proxyWorkerUrl.isNotBlank() &&
                (proxyChanged || current.backupState.proxyReviewRequired),
        ),
        updates = current.updates.filter { sameChapter(it.mangaId, it.chapterId) },
        downloadQueue = current.downloadQueue.filter { sameChapter(it.mangaId, it.chapterId) },
    )
}

internal fun String.proxyAddress(): String = trim().trimEnd('/')

/**
 * Stops the downloads a change would pull the rows out from under, runs [around]'s commit, then
 * tidies the downloaded files. The repository calls it before taking its own lock.
 */
public interface DownloadChangeBarrier {
    /**
     * [requested] is the snapshot about to be published, or null when only title [mangaId] changes.
     * [commit] returns null when it published nothing.
     */
    public suspend fun <T : Any> around(
        requested: AppSnapshot?,
        mangaId: Long?,
        change: SnapshotChange,
        commit: suspend () -> T?,
    ): T?

    /** Runs [block] while no change guarded by [around] can commit; [block] must not start one. */
    public suspend fun <T> holding(block: suspend () -> T): T

    /**
     * Removes the queue entry [itemId] and its files, only while it still is the chapter [identity]
     * ([DownloadIdentities]); otherwise nothing happens. Throws when the files cannot be deleted.
     */
    public suspend fun removeShown(itemId: String, identity: String)
}
