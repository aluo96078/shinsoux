package dev.shinsou.kmp.ui

import dev.shinsou.kmp.concurrent.runCatchingCancellable
import dev.shinsou.kmp.contract.ContentCallbacks
import dev.shinsou.kmp.data.ShinsouRepository
import dev.shinsou.kmp.data.ShownChapter
import dev.shinsou.kmp.data.ShownDownload
import dev.shinsou.kmp.data.chaptersOfShownTitles
import dev.shinsou.kmp.data.chaptersStillShowing
import dev.shinsou.kmp.data.downloadsOfShownChapters
import dev.shinsou.kmp.data.rowsStillShowing
import dev.shinsou.kmp.domain.model.ChapterPatch
import dev.shinsou.kmp.domain.model.DownloadSettings
import dev.shinsou.kmp.domain.model.Manga
import dev.shinsou.kmp.download.downloadIdsToRemoveAfterMarkedRead

// What the screens ask of rows they show. A restore, reset or import hands the ids out again, so
// each action checks that the row still is the one shown and skips it otherwise. Work on several
// rows goes on past a row that fails; the failure is thrown at the end, for the snackbar.

/** How often titles that got a new download while leaving the library are cleared again. */
private const val DOWNLOAD_CLEAR_ROUNDS = 3

/** Runs [block] for every item; the first failure, with the others added to it. Cancellation is thrown at once. */
private suspend fun <T> failureOfEach(items: Collection<T>, block: suspend (T) -> Unit): Throwable? {
    var first: Throwable? = null
    items.forEach { item ->
        runCatchingCancellable { block(item) }.onFailure { failure ->
            val earlier = first
            if (earlier == null) first = failure else if (earlier !== failure) earlier.addSuppressed(failure)
        }
    }
    return first
}

private suspend fun removeDownloads(repository: ShinsouRepository, downloads: List<ShownDownload>): Throwable? =
    failureOfEach(downloads, repository::removeShownDownload)

/** What leaving the library did: the titles that left (as they were), and what kept others in it. */
internal class LibraryRemoval(val removed: List<Manga>, val failure: Throwable?)

/**
 * Takes [titles] out of the library, their downloads first: a title whose downloads cannot all be
 * removed stays, so that removing it again is the retry. A download queued meanwhile is removed
 * too; the title leaves in the commit that finds it without one.
 */
internal suspend fun removeFromLibraryWithDownloads(repository: ShinsouRepository, titles: List<Manga>): LibraryRemoval {
    var pending = repository.currentSnapshot.rowsStillShowing(titles)
    val removed = mutableListOf<Manga>()
    var failure: Throwable? = null
    var round = 0
    while (pending.isNotEmpty() && round++ < DOWNLOAD_CLEAR_ROUNDS) {
        val cleared = mutableListOf<Manga>()
        val failed = failureOfEach(pending) { manga ->
            val snapshot = repository.currentSnapshot
            val chapters = snapshot.chaptersOfShownTitles(listOf(manga))
            removeDownloads(repository, snapshot.downloadsOfShownChapters(chapters))?.let { throw it }
            cleared += manga
        }
        failure = failure ?: failed
        removed += repository.unfavoriteShownTitles(cleared, keepDownloaded = true)
        val gone = removed.mapTo(mutableSetOf()) { it.id }
        pending = repository.currentSnapshot.rowsStillShowing(cleared.filterNot { it.id in gone })
    }
    if (pending.isNotEmpty() && failure == null) {
        failure = IllegalStateException("New downloads kept arriving for a title being removed")
    }
    return LibraryRemoval(removed, failure)
}

/** Marks those of [shown] read or unread, then removes the downloads the settings say go with that. */
internal suspend fun markShownChaptersRead(
    repository: ShinsouRepository,
    settings: DownloadSettings,
    shown: List<ShownChapter>,
    read: Boolean,
) {
    val marked = repository.patchShownChapters(shown) { ChapterPatch(read = read) }
    val snapshot = repository.currentSnapshot
    val ids = downloadIdsToRemoveAfterMarkedRead(settings, snapshot.downloadQueue, marked, read).toSet()
    // Matched by what was shown, not by what has the ids now.
    val downloads = snapshot.downloadsOfShownChapters(shown).filter { it.itemId in ids }
    removeDownloads(repository, downloads)?.let { throw it }
}

/** [markShownChaptersRead] for every chapter of [titles]. */
internal suspend fun markShownTitlesRead(repository: ShinsouRepository, settings: DownloadSettings, titles: List<Manga>) {
    markShownChaptersRead(repository, settings, repository.currentSnapshot.chaptersOfShownTitles(titles), read = true)
}

/** Removes the downloads of those of [shown] that are still the chapters shown. */
internal suspend fun removeShownChapterDownloads(repository: ShinsouRepository, shown: List<ShownChapter>) {
    removeDownloads(repository, repository.currentSnapshot.downloadsOfShownChapters(shown))?.let { throw it }
}

/** Queues those of [shown] that are still the chapters shown; no replacement runs between the check and the write. */
internal suspend fun downloadShownChapters(
    repository: ShinsouRepository,
    content: ContentCallbacks,
    shown: List<ShownChapter>,
) {
    failureOfEach(shown) { item ->
        repository.holdingRows {
            if (repository.currentSnapshot.chaptersStillShowing(listOf(item)).isNotEmpty()) {
                content.enqueueDownload(item.manga.id, item.chapter.id)
            }
        }
    }?.let { throw it }
}

/** Turns the bookmark of each of [shown] to the other of what was shown. */
internal suspend fun toggleShownBookmarks(repository: ShinsouRepository, shown: List<ShownChapter>) {
    repository.patchShownChapters(shown) { ChapterPatch(bookmark = !it.bookmark) }
}

internal fun ShinsouRepository.stillShows(item: ShownChapter): Boolean =
    currentSnapshot.chaptersStillShowing(listOf(item)).isNotEmpty()

internal fun ShinsouRepository.stillShows(manga: Manga): Boolean =
    currentSnapshot.rowsStillShowing(listOf(manga)).isNotEmpty()
