package dev.shinsou.kmp.download

import dev.shinsou.kmp.data.AppSnapshot
import dev.shinsou.kmp.data.DownloadIdentities
import dev.shinsou.kmp.domain.model.DownloadState
import dev.shinsou.kmp.files.AppFileSystem

private val CHAPTER_FILE = Regex("downloads/([0-9]{1,18})/([0-9]{1,18})/.+")

/**
 * Brings the downloaded files in step after [previous] became [next]. After a whole replacement
 * (reset, restore) every chapter folder that no longer holds the chapter its ids now name is
 * removed. After an edit, which keeps the ids, a title that moved to another source or URL takes
 * its downloads along.
 */
internal suspend fun reconcileDownloadFiles(
    fileSystem: AppFileSystem,
    previous: AppSnapshot,
    next: AppSnapshot,
    whole: Boolean,
) {
    val change = DownloadRows(previous, next)
    val folders = if (whole) {
        fileSystem.list("downloads").mapNotNullTo(linkedSetOf()) { path ->
            CHAPTER_FILE.matchEntire(path)?.destructured?.let { (manga, chapter) -> manga.toLong() to chapter.toLong() }
        }
    } else {
        change.rows.keys.filterTo(linkedSetOf()) { key ->
            key in change.oldRows && change.before.of(key.first, key.second) != change.after.of(key.first, key.second)
        }
    }
    folders.forEach { (mangaId, chapterId) ->
        val identity = DownloadCompletionManifests.identity(change.after, mangaId, chapterId)
        val manifest = DownloadCompletionManifests.stored(fileSystem, mangaId, chapterId)
        val keep = identity != null &&
            if (whole) change.survives(mangaId to chapterId, manifest, identity) else change.follows(mangaId to chapterId, manifest)
        when {
            keep && manifest != null && manifest.identity != identity ->
                DownloadCompletionManifests.stamp(fileSystem, mangaId, chapterId, manifest, checkNotNull(identity))
            !keep && whole -> fileSystem.deleteTree(DownloadCompletionManifests.directory(mangaId, chapterId))
        }
    }
}

private class DownloadRows(previous: AppSnapshot, next: AppSnapshot) {
    val before = DownloadIdentities(previous)
    val after = DownloadIdentities(next)
    val oldRows = previous.downloadQueue.associateBy { it.mangaId to it.chapterId }
    val rows = next.downloadQueue.associateBy { it.mangaId to it.chapterId }

    /** A whole replacement: whether the folder still is the chapter [identity] its ids name now. */
    fun survives(key: Pair<Long, Long>, manifest: DownloadCompletionManifest?, identity: String): Boolean =
        if (manifest?.identity != null) {
            manifest.identity == identity
        } else {
            // No identity recorded (an older build, or unfinished): only the queue can say.
            before.of(key.first, key.second) == after.of(key.first, key.second) && key in rows &&
                (manifest == null || rows[key]?.state == DownloadState.DOWNLOADED)
        }

    /** An edit: whether a finished download belonged to the row before it moved. */
    fun follows(key: Pair<Long, Long>, manifest: DownloadCompletionManifest?): Boolean = when {
        manifest == null -> false
        manifest.identity == null -> oldRows[key]?.state == DownloadState.DOWNLOADED
        else -> manifest.identity == DownloadCompletionManifests.identity(before, key.first, key.second) ||
            manifest.identity == DownloadCompletionManifests.identity(after, key.first, key.second)
    }
}
