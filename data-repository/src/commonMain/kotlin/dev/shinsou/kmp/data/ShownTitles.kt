package dev.shinsou.kmp.data

import dev.shinsou.kmp.domain.model.Chapter
import dev.shinsou.kmp.domain.model.DownloadQueueItem
import dev.shinsou.kmp.domain.model.Manga

/**
 * The rows of this snapshot that still are the titles [displayed] on screen: the same id, source and
 * URL (a row without a URL falls back to its title). A reset or a restore hands the ids out again.
 */
public fun AppSnapshot.rowsStillShowing(displayed: Collection<Manga>): List<Manga> {
    val shown = displayed.associate { it.id to it.identityInList() }
    return mangas.filter { shown[it.id] == it.identityInList() }
}

private fun Manga.identityInList(): Pair<Long, String> = source to url.ifBlank { title }

/** A chapter as a screen showed it, with its title. */
public data class ShownChapter(val manga: Manga, val chapter: Chapter) {
    /** What its download is matched by ([DownloadIdentities]). */
    public val downloadIdentity: String get() = DownloadIdentities.identity(manga, chapter)

    public val downloadId: String get() = DownloadQueueItem.id(manga.id, chapter.id)
}

/** A download as it was asked to be removed: its queue entry and the chapter it was then. */
public data class ShownDownload(val itemId: String, val identity: String)

/** Those of [shown] that still are the chapters of this snapshot: the same title, id and chapter URL (or name). */
public fun AppSnapshot.chaptersStillShowing(shown: Collection<ShownChapter>): List<ShownChapter> {
    val titles = rowsStillShowing(shown.map { it.manga }.distinctBy { it.id }).mapTo(mutableSetOf()) { it.id }
    val chapters = chapters.associateBy { it.id }
    return shown.filter { item ->
        val current = chapters[item.chapter.id]
        item.manga.id in titles && current?.mangaId == item.manga.id &&
            current.url.ifBlank { current.name } == item.chapter.url.ifBlank { item.chapter.name }
    }
}

/** The chapters of [titles], those of them that are still the rows shown. */
public fun AppSnapshot.chaptersOfShownTitles(titles: Collection<Manga>): List<ShownChapter> {
    val shown = rowsStillShowing(titles).associateBy { it.id }
    return chapters.mapNotNull { chapter -> shown[chapter.mangaId]?.let { ShownChapter(it, chapter) } }
}

/** The queued downloads of [shown], each with the chapter it is meant to be. */
public fun AppSnapshot.downloadsOfShownChapters(shown: Collection<ShownChapter>): List<ShownDownload> {
    val identities = shown.associate { it.downloadId to it.downloadIdentity }
    return downloadQueue.mapNotNull { item -> identities[item.id]?.let { ShownDownload(item.id, it) } }
}
