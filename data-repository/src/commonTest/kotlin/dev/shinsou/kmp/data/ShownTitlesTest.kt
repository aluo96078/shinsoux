package dev.shinsou.kmp.data

import dev.shinsou.kmp.domain.model.Category
import dev.shinsou.kmp.domain.model.History
import dev.shinsou.kmp.domain.model.DownloadQueueItem
import dev.shinsou.kmp.domain.model.ChapterPatch
import dev.shinsou.kmp.domain.model.Chapter
import dev.shinsou.kmp.domain.model.Manga
import dev.shinsou.kmp.domain.model.MangaCategory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/** A list on screen outlives the state it was computed from: ids are handed out again. */
class ShownTitlesTest {
    private fun library(url: String, title: String) = AppSnapshot(
        mangas = listOf(Manga(id = 1, source = 2, url = url, title = title, favorite = true)),
        chapters = listOf(Chapter(id = 1, mangaId = 1, name = "One", url = "$url/1")),
        categories = listOf(Category.Default, Category(id = 5, name = "Shelf", sort = 1)),
        mangaCategories = listOf(MangaCategory(1, Category.Default.id)),
    )

    @Test
    fun aListFromBeforeAReplacementIsNotReady() = runTest {
        val repository = ShinsouRepository(library("/a", "Old"))
        repository.libraryItems()
        assertNotNull(repository.readyLibraryItems())

        repository.replaceSnapshot(library("/b", "New"))

        assertNull(repository.readyLibraryItems())
        repository.libraryItems()
        assertEquals(listOf("New"), repository.readyLibraryItems()?.map { it.libraryManga.manga.title })
    }

    @Test
    fun aListComputedFromAnOldSnapshotAfterwardsIsNotReadyEither() = runTest {
        val repository = ShinsouRepository(library("/a", "Old"))
        val old = repository.currentSnapshot
        repository.replaceSnapshot(library("/b", "New"))

        repository.libraryItems(old)

        assertNull(repository.readyLibraryItems())
    }

    @Test
    fun anOrdinaryChangeKeepsTheLastListReady() = runTest {
        val repository = ShinsouRepository(library("/a", "Old"))
        val items = repository.libraryItems()
        repository.upsertManga(Manga(source = 2, url = "/c", title = "C", favorite = true))
        assertSame(items, repository.readyLibraryItems())
    }

    @Test
    fun theUpdatesNeverEmitTheReplacedListAgain() = runTest {
        val repository = ShinsouRepository(library("/a", "Old"))
        val worker = StandardTestDispatcher(testScheduler)
        val seen = mutableListOf<List<String>>()
        repository.replaceSnapshot(library("/b", "New"))
        val collecting = launch { repository.libraryItemsUpdates(worker).collect { list -> seen += list.map { it.libraryManga.manga.title } } }
        runCurrent()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(listOf("New")), seen)
        assertEquals("New", repository.libraryItemsUpdates(worker).first().single().libraryManga.manga.title)
        collecting.cancel()
    }

    @Test
    fun anActionOnAnOldRowSkipsTheTitleThatNowHasItsId() = runTest {
        val repository = ShinsouRepository(library("/a", "Old"))
        val shown = repository.currentSnapshot.mangas
        repository.replaceSnapshot(library("/b", "New"))
        val after = repository.currentSnapshot

        assertTrue(repository.unfavoriteShownTitles(shown).isEmpty())
        assertTrue(repository.markShownTitlesRead(shown).isEmpty())
        repository.setCategoriesOfShownTitles(shown, listOf(5L))

        assertSame(after, repository.currentSnapshot, "nothing was committed")
        assertTrue(repository.currentSnapshot.mangas.single().favorite)
        assertFalse(repository.currentSnapshot.chapters.single().read)
    }

    @Test
    fun anActionOnARowStillShownActsOnIt() = runTest {
        val repository = ShinsouRepository(library("/a", "Old"))
        val shown = repository.currentSnapshot.mangas
        // An ordinary change to the row leaves it the same title.
        repository.updateManga(1) { it.copy(notes = "seen") }

        repository.setCategoriesOfShownTitles(shown, listOf(5L))
        assertEquals(listOf(5L), repository.categoryIdsOfManga(1))
        assertEquals(setOf(1L), repository.markShownTitlesRead(shown))
        assertTrue(repository.currentSnapshot.chapters.single().read)
        assertEquals(listOf(1L), repository.unfavoriteShownTitles(shown).map { it.id })
        assertFalse(repository.currentSnapshot.mangas.single().favorite)
        assertEquals("seen", repository.currentSnapshot.mangas.single().notes)
    }

    @Test
    fun aShelfThatIsGoneMovesNothing() = runTest {
        val repository = ShinsouRepository(library("/a", "Old"))
        repository.setCategoriesOfShownTitles(repository.currentSnapshot.mangas, listOf(77L))
        assertEquals(listOf(Category.Default.id), repository.categoryIdsOfManga(1))
    }

    private fun queued(url: String) = library(url, url).copy(
        histories = listOf(History(id = 1, chapterId = 1, lastRead = 1)),
        downloadQueue = listOf(DownloadQueueItem(id = DownloadQueueItem.id(1, 1), mangaId = 1, chapterId = 1)),
    )

    @Test
    fun chapterAndDownloadWritesSkipAChapterThatNowHasTheShownIds() = runTest {
        val repository = ShinsouRepository(queued("/a"))
        val shown = repository.currentSnapshot.chaptersOfShownTitles(repository.currentSnapshot.mangas)
        val download = repository.currentSnapshot.downloadsOfShownChapters(shown).single()
        repository.replaceSnapshot(queued("/b"))

        assertEquals(emptySet(), repository.patchShownChapters(shown) { ChapterPatch(read = true) })
        repository.deleteShownHistory(shown.single())
        repository.removeShownDownload(download)

        assertFalse(repository.currentSnapshot.chapters.single().read)
        assertEquals(1, repository.currentSnapshot.histories.size)
        assertEquals(1, repository.currentSnapshot.downloadQueue.size)
    }

    @Test
    fun aTitleWithADownloadStaysWhenAskedTo() = runTest {
        val repository = ShinsouRepository(queued("/a"))

        assertEquals(emptyList(), repository.unfavoriteShownTitles(repository.currentSnapshot.mangas, keepDownloaded = true))
        assertTrue(repository.currentSnapshot.mangas.single().favorite)

        repository.removeShownDownload(ShownDownload("1_1", repository.currentSnapshot
            .chaptersOfShownTitles(repository.currentSnapshot.mangas).single().downloadIdentity))
        assertEquals(1, repository.unfavoriteShownTitles(repository.currentSnapshot.mangas, keepDownloaded = true).size)
    }
}
