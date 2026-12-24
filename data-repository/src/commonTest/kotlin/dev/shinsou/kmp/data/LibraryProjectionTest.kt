package dev.shinsou.kmp.data

import dev.shinsou.kmp.domain.model.Category
import dev.shinsou.kmp.domain.model.Chapter
import dev.shinsou.kmp.domain.model.DownloadQueueItem
import dev.shinsou.kmp.domain.model.DownloadState
import dev.shinsou.kmp.domain.model.History
import dev.shinsou.kmp.domain.model.LibraryItem
import dev.shinsou.kmp.domain.model.LibraryManga
import dev.shinsou.kmp.domain.model.Manga
import dev.shinsou.kmp.domain.model.MangaCategory
import dev.shinsou.kmp.domain.model.Track
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/** The library list made in one pass, kept until its inputs change. */
@OptIn(ExperimentalCoroutinesApi::class)
class LibraryProjectionTest {
    /** The list as it was made before: every title searched all chapters and rebuilt the history index. */
    private fun quadratic(state: AppSnapshot): List<LibraryItem> {
        val downloads = state.downloadQueue.filter { it.state == DownloadState.DOWNLOADED }.groupingBy { it.mangaId }.eachCount()
        val trackers = state.tracks.groupBy { it.mangaId }
        return state.mangas.filter { it.favorite }.flatMap { manga ->
            val chapters = state.chapters.filter { it.mangaId == manga.id }
            val historyByChapter = state.histories.associateBy { it.chapterId }
            state.mangaCategories.filter { it.mangaId == manga.id }.map { it.categoryId }
                .ifEmpty { listOf(Category.Default.id) }
                .map { categoryId ->
                    LibraryManga(
                        manga = manga,
                        totalChapters = chapters.size,
                        readCount = chapters.count { it.read },
                        bookmarkCount = chapters.count { it.bookmark },
                        latestUpload = chapters.maxOfOrNull { it.dateUpload } ?: 0,
                        chapterFetchedAt = chapters.maxOfOrNull { it.dateFetch } ?: 0,
                        lastRead = chapters.maxOfOrNull { historyByChapter[it.id]?.lastRead ?: 0 } ?: 0,
                        category = categoryId,
                    )
                }
        }.map { item ->
            LibraryItem(
                libraryManga = item,
                downloadCount = downloads[item.manga.id]?.toLong() ?: 0,
                isLocal = item.manga.source == 0L,
                trackerIds = trackers[item.manga.id].orEmpty().mapTo(linkedSetOf()) { it.trackerId },
            )
        }
    }

    private fun randomSnapshot(seed: Int): AppSnapshot {
        val random = Random(seed)
        // Title 1 has no chapters; not every title is a favorite; values repeat so that sorts tie.
        val mangas = (1L..30L).map {
            Manga(id = it, source = it % 3, url = "/$it", title = "T${it % 7}", favorite = it == 1L || random.nextInt(5) > 0)
        }.shuffled(random)
        val chapters = (1L..300L).map {
            Chapter(
                id = it,
                mangaId = random.nextLong(2L, 31L),
                url = "/c$it",
                name = "c",
                read = random.nextBoolean(),
                bookmark = random.nextInt(6) == 0,
                dateUpload = random.nextLong(-3L, 4L),
                dateFetch = random.nextLong(-3L, 4L),
            )
        }.shuffled(random)
        return AppSnapshot(
            mangas = mangas,
            chapters = chapters,
            categories = listOf(Category.Default, Category(id = 1, name = "a", sort = 1), Category(id = 2, name = "b", sort = 2)),
            mangaCategories = mangas.flatMap { manga ->
                listOf(2L, 1L, 0L).filter { random.nextInt(3) == 0 }.map { MangaCategory(manga.id, it) }
            },
            histories = chapters.filter { random.nextBoolean() }.map {
                History(id = it.id, chapterId = it.id, lastRead = random.nextLong(-3L, 4L))
            },
            downloadQueue = chapters.take(80).map {
                DownloadQueueItem(
                    id = DownloadQueueItem.id(it.mangaId, it.id),
                    mangaId = it.mangaId,
                    chapterId = it.id,
                    state = if (random.nextBoolean()) DownloadState.DOWNLOADED else DownloadState.QUEUED,
                )
            },
            tracks = (1L..30L).flatMap { manga -> (1..3).filter { random.nextBoolean() }.map { Track(id = manga * 10 + it, mangaId = manga, trackerId = it) } },
        )
    }

    @Test
    fun theListIsWhatTheQuadraticOneWas() {
        repeat(50) { seed ->
            val repository = ShinsouRepository(randomSnapshot(seed))
            val expected = quadratic(repository.currentSnapshot)
            assertEquals(expected, repository.libraryItems(), "seed $seed")
            assertEquals(expected.map { it.libraryManga }, repository.library(), "seed $seed")
        }
    }

    @Test
    fun unchangedInputsAreNotRecomputed() = runTest {
        val repository = ShinsouRepository(randomSnapshot(1))
        val items = repository.libraryItems()
        repository.updateSettings { it.copy(library = it.library.copy(downloadOnly = true)) }
        assertSame(items, repository.libraryItems())
        assertSame(items, repository.readyLibraryItems())

        val chapter = repository.currentSnapshot.chapters.first { !it.read }
        repository.upsertChapter(chapter.copy(read = true))
        assertNotSame(items, repository.libraryItems())
        assertEquals(quadratic(repository.currentSnapshot), repository.libraryItems())
    }

    @Test
    fun anOlderEmptyListIsNotShownAsReady() = runTest {
        val repository = ShinsouRepository()
        assertNull(repository.readyLibraryItems(), "nothing computed yet is not an empty library")
        repository.libraryItems()
        repository.upsertManga(Manga(source = 1, url = "/a", title = "A", favorite = true))
        assertNull(repository.readyLibraryItems())
    }

    @Test
    fun updatesAreComputedOnTheirDispatcherAndEndWithTheLatest() = runTest {
        val repository = ShinsouRepository()
        val worker = StandardTestDispatcher(testScheduler)
        val seen = mutableListOf<List<String>>()
        val collecting = launch { repository.libraryItemsUpdates(worker).collect { list -> seen += list.map { it.libraryManga.manga.title } } }
        runCurrent()
        repository.upsertManga(Manga(source = 1, url = "/a", title = "A", favorite = true))
        repository.upsertManga(Manga(source = 1, url = "/b", title = "B", favorite = true))
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("A", "B"), seen.last())
        assertEquals(listOf("A", "B"), repository.libraryItemsUpdates(worker).first().map { it.libraryManga.manga.title })
        collecting.cancel()
    }
}
