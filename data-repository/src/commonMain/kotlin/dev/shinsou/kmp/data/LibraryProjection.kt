package dev.shinsou.kmp.data

import dev.shinsou.kmp.domain.model.Category
import dev.shinsou.kmp.domain.model.Chapter
import dev.shinsou.kmp.domain.model.DownloadState
import dev.shinsou.kmp.domain.model.History
import dev.shinsou.kmp.domain.model.LibraryItem
import dev.shinsou.kmp.domain.model.LibraryManga
import dev.shinsou.kmp.domain.model.Manga
import dev.shinsou.kmp.domain.model.MangaCategory
import dev.shinsou.kmp.domain.model.Track

/** What a title's chapters add up to in the library list. */
private class ChapterTotals {
    var total = 0
    var read = 0
    var bookmarks = 0
    var latestUpload = Long.MIN_VALUE
    var fetchedAt = Long.MIN_VALUE
    var lastRead = Long.MIN_VALUE

    fun add(chapter: Chapter, readAt: Long) {
        total++
        if (chapter.read) read++
        if (chapter.bookmark) bookmarks++
        latestUpload = maxOf(latestUpload, chapter.dateUpload)
        fetchedAt = maxOf(fetchedAt, chapter.dateFetch)
        lastRead = maxOf(lastRead, readAt)
    }
}

/** One row per favorite title and category, in one pass over the chapters, history and links. */
internal fun AppSnapshot.libraryRows(): List<LibraryManga> {
    val favorites = mangas.filter { it.favorite }
    val totals = HashMap<Long, ChapterTotals>(favorites.size * 2)
    favorites.forEach { totals[it.id] = ChapterTotals() }
    val readAt = HashMap<Long, Long>(histories.size * 2)
    histories.forEach { readAt[it.chapterId] = it.lastRead }
    chapters.forEach { chapter -> totals[chapter.mangaId]?.add(chapter, readAt[chapter.id] ?: 0L) }
    val categoriesByManga = mangaCategories.groupBy({ it.mangaId }, { it.categoryId })
    return favorites.flatMap { manga ->
        val own = totals.getValue(manga.id)
        val empty = own.total == 0
        (categoriesByManga[manga.id] ?: listOf(Category.Default.id)).map { categoryId ->
            LibraryManga(
                manga = manga,
                totalChapters = own.total,
                readCount = own.read,
                bookmarkCount = own.bookmarks,
                latestUpload = if (empty) 0 else own.latestUpload,
                chapterFetchedAt = if (empty) 0 else own.fetchedAt,
                lastRead = if (empty) 0 else own.lastRead,
                category = categoryId,
            )
        }
    }
}

/**
 * Everything the library list is made from. Snapshots are immutable and a change copies only the
 * lists it touches, so the lists are compared by reference; of the download queue only the number
 * of downloaded chapters per title counts, so a download's progress changes nothing.
 */
internal class LibraryInputs(snapshot: AppSnapshot) {
    private val mangas: List<Manga> = snapshot.mangas
    private val chapters: List<Chapter> = snapshot.chapters
    private val histories: List<History> = snapshot.histories
    private val links: List<MangaCategory> = snapshot.mangaCategories
    private val tracks: List<Track> = snapshot.tracks
    val downloads: Map<Long, Int> = snapshot.downloadQueue.asSequence()
        .filter { it.state == DownloadState.DOWNLOADED }
        .groupingBy { it.mangaId }
        .eachCount()

    fun sameAs(other: LibraryInputs): Boolean = mangas === other.mangas && chapters === other.chapters &&
        histories === other.histories && links === other.links && tracks === other.tracks && downloads == other.downloads
}

internal fun AppSnapshot.buildLibraryItems(downloads: Map<Long, Int>): List<LibraryItem> {
    val trackers = tracks.groupBy { it.mangaId }
    return libraryRows().map { item ->
        LibraryItem(
            libraryManga = item,
            downloadCount = downloads[item.manga.id]?.toLong() ?: 0,
            isLocal = item.manga.source == 0L,
            trackerIds = trackers[item.manga.id].orEmpty().mapTo(linkedSetOf()) { it.trackerId },
        )
    }
}
