package dev.shinsou.kmp.ui

import dev.shinsou.kmp.contract.ChapterPageProvider
import dev.shinsou.kmp.contract.ContentCallbacks
import dev.shinsou.kmp.contract.DownloadPage
import dev.shinsou.kmp.contract.DownloadPageFetcher
import dev.shinsou.kmp.contract.DownloadedPage
import dev.shinsou.kmp.data.AppSnapshot
import dev.shinsou.kmp.data.ShinsouRepository
import dev.shinsou.kmp.data.ShownChapter
import dev.shinsou.kmp.data.chaptersOfShownTitles
import dev.shinsou.kmp.domain.model.Chapter
import dev.shinsou.kmp.domain.model.DownloadQueueItem
import dev.shinsou.kmp.domain.model.DownloadSettings
import dev.shinsou.kmp.domain.model.DownloadState
import dev.shinsou.kmp.domain.model.History
import dev.shinsou.kmp.domain.model.Manga
import dev.shinsou.kmp.download.DownloadManager
import dev.shinsou.kmp.files.AppFileSystem
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/** What the screens ask of rows they show: downloads go with their titles, and reused ids are left alone. */
class ShownRowActionsTest {
    private class Files : AppFileSystem {
        val data = ConcurrentHashMap<String, ByteArray>()
        var beforeDelete: suspend (String) -> Unit = {}
        override suspend fun write(relativePath: String, bytes: ByteArray) { data[relativePath] = bytes }
        override suspend fun read(relativePath: String) = data[relativePath]
        override suspend fun exists(relativePath: String) = data.containsKey(relativePath)
        override suspend fun delete(relativePath: String) = data.remove(relativePath) != null
        override suspend fun deleteTree(relativeDirectory: String): Boolean {
            beforeDelete(relativeDirectory)
            return data.keys.removeAll { it.startsWith("$relativeDirectory/") }
        }
        override suspend fun list(relativeDirectory: String) = data.keys.filter { it.startsWith("$relativeDirectory/") }
        override fun uri(relativePath: String) = "memory://$relativePath"
    }

    private fun library(prefix: String, downloaded: Boolean = true) = AppSnapshot(
        mangas = (1L..2L).map { Manga(id = it, source = 2, title = "$prefix$it", url = "/$prefix$it", favorite = true) },
        chapters = (1L..3L).map { id ->
            val manga = if (id == 3L) 2L else 1L
            Chapter(id = id, mangaId = manga, name = "$id", url = "/$prefix$manga/$id")
        },
        histories = listOf(History(id = 1, chapterId = 1, lastRead = 10)),
        downloadQueue = if (downloaded) listOf(entry(1, 1), entry(1, 2), entry(2, 3)) else emptyList(),
    )

    private fun entry(mangaId: Long, chapterId: Long) = DownloadQueueItem(
        id = DownloadQueueItem.id(mangaId, chapterId),
        mangaId = mangaId,
        chapterId = chapterId,
        position = chapterId.toInt(),
        state = DownloadState.DOWNLOADED,
    )

    private val files = Files()
    private var manager: DownloadManager? = null

    private fun repository(snapshot: AppSnapshot): ShinsouRepository {
        val repository = ShinsouRepository(snapshot)
        snapshot.downloadQueue.forEach { files.data["downloads/${it.mangaId}/${it.chapterId}/page-0.png"] = byteArrayOf(1) }
        manager = DownloadManager(
            repository,
            files,
            ChapterPageProvider { _, _ -> listOf(DownloadPage(0, "p")) },
            DownloadPageFetcher { DownloadedPage(byteArrayOf(1), "image/png") },
        )
        return repository
    }

    @AfterTest
    fun close() = runBlocking { manager?.close() ?: Unit }

    private fun ShinsouRepository.queue() = currentSnapshot.downloadQueue.map { it.id }.toSet()
    private fun ShinsouRepository.favorites() = currentSnapshot.mangas.filter { it.favorite }.map { it.id }.toSet()

    private fun failOn(directory: String) {
        files.beforeDelete = { if (it == directory) error("disk says no") }
    }

    @Test
    fun aTitleWhoseDownloadStaysIsStillInTheLibraryAndRemovingAgainRetries() = runBlocking {
        val repository = repository(library("a"))
        failOn("downloads/1/1")

        val first = removeFromLibraryWithDownloads(repository, repository.currentSnapshot.mangas)

        assertEquals("disk says no", first.failure?.message)
        assertEquals(listOf(2L), first.removed.map { it.id })
        assertEquals(setOf(1L), repository.favorites())
        assertEquals(setOf("1_1"), repository.queue(), "the other download of the same title still went")

        files.beforeDelete = {}
        val second = removeFromLibraryWithDownloads(repository, repository.currentSnapshot.mangas.filter { it.favorite })

        assertNull(second.failure)
        assertEquals(emptySet(), repository.favorites())
        assertEquals(emptySet(), repository.queue())
        assertTrue(files.data.isEmpty())
    }

    @Test
    fun aReplacementDuringTheRemovalLeavesTheReusedIdsAlone() = runBlocking {
        val repository = repository(library("a"))
        var restore: Job? = null
        files.beforeDelete = {
            // Queued behind this removal; it commits before the next one.
            if (restore == null) restore = launch(start = CoroutineStart.UNDISPATCHED) { repository.replaceSnapshot(library("b")) }
        }

        val removal = removeFromLibraryWithDownloads(repository, listOf(repository.currentSnapshot.mangas.first()))
        restore?.join()

        assertNull(removal.failure)
        assertEquals(emptyList(), removal.removed)
        assertEquals(setOf("1_1", "1_2", "2_3"), repository.queue(), "the restored library's downloads stay")
        assertEquals(setOf(1L, 2L), repository.favorites())
    }

    @Test
    fun aDownloadQueuedDuringTheRemovalGoesWithTheTitle() = runBlocking {
        val repository = repository(library("a").copy(downloadQueue = listOf(entry(1, 1))))
        var queued = false
        files.beforeDelete = {
            if (!queued) {
                queued = true
                repository.enqueueDownload(1, 2)
            }
        }

        val removal = removeFromLibraryWithDownloads(repository, listOf(repository.currentSnapshot.mangas.first()))

        assertNull(removal.failure)
        assertEquals(listOf(1L), removal.removed.map { it.id })
        assertEquals(emptySet(), repository.queue())
    }

    @Test
    fun cancellingTheRemovalStopsItAtOnce() = runBlocking {
        val repository = repository(library("a"))
        val started = CompletableDeferred<Unit>()
        var deletions = 0
        files.beforeDelete = {
            deletions++
            started.complete(Unit)
            awaitCancellation()
        }
        var finished = false
        val removing = launch {
            removeFromLibraryWithDownloads(repository, repository.currentSnapshot.mangas)
            finished = true
        }
        started.await()
        removing.cancelAndJoin()

        assertTrue(!finished)
        assertEquals(1, deletions, "no further download is touched")
        assertEquals(setOf(1L, 2L), repository.favorites())
    }

    private val removeAfterRead = DownloadSettings(deleteAfterReading = true, removeAfterMarkedRead = true)

    @Test
    fun oneDownloadThatCannotBeRemovedAfterMarkingReadDoesNotKeepTheOthers() = runBlocking {
        val repository = repository(library("a"))
        failOn("downloads/1/1")

        assertFailsWith<IllegalStateException> {
            markShownTitlesRead(repository, removeAfterRead, repository.currentSnapshot.mangas)
        }
        assertTrue(repository.currentSnapshot.chapters.all { it.read })
        assertEquals(setOf("1_1"), repository.queue())

        files.beforeDelete = {}
        markShownTitlesRead(repository, removeAfterRead, repository.currentSnapshot.mangas)
        assertEquals(emptySet(), repository.queue())
    }

    @Test
    fun actionsOnRowsShownBeforeAReplacementDoNothing() = runBlocking {
        val repository = repository(library("a"))
        val shown = repository.currentSnapshot.chaptersOfShownTitles(repository.currentSnapshot.mangas)
        repository.replaceSnapshot(library("b"))
        val after = repository.currentSnapshot
        val content = RecordingContent()

        markShownChaptersRead(repository, removeAfterRead, shown, read = true)
        toggleShownBookmarks(repository, shown)
        removeShownChapterDownloads(repository, shown)
        downloadShownChapters(repository, content, shown)
        repository.deleteShownHistory(shown.first())
        val removal = removeFromLibraryWithDownloads(repository, shown.map { it.manga }.distinct())

        assertEquals(after.chapters, repository.currentSnapshot.chapters)
        assertEquals(after.histories, repository.currentSnapshot.histories)
        assertEquals(after.downloadQueue, repository.currentSnapshot.downloadQueue)
        assertEquals(emptyList(), content.enqueued)
        assertEquals(emptyList(), removal.removed)
        assertTrue(shown.none(repository::stillShows))
        assertTrue(shown.none { repository.stillShows(it.manga) })
    }

    @Test
    fun actionsOnRowsStillShownAct() = runBlocking {
        val repository = repository(library("a"))
        val row = repository.currentSnapshot.chaptersOfShownTitles(repository.currentSnapshot.mangas).first()
        val content = RecordingContent()

        toggleShownBookmarks(repository, listOf(row))
        downloadShownChapters(repository, content, listOf(row))
        removeShownChapterDownloads(repository, listOf(row))
        repository.deleteShownHistory(row)

        assertTrue(repository.currentSnapshot.chapters.first().bookmark)
        assertEquals(listOf(row.manga.id to row.chapter.id), content.enqueued)
        assertEquals(setOf("1_2", "2_3"), repository.queue())
        assertTrue(repository.currentSnapshot.histories.isEmpty())
        assertTrue(repository.stillShows(row))
    }

    @Test
    fun oneChapterThatCannotBeQueuedDoesNotKeepTheOthers() = runBlocking {
        val repository = repository(library("a", downloaded = false))
        val rows: List<ShownChapter> = repository.currentSnapshot.chaptersOfShownTitles(repository.currentSnapshot.mangas)
        val content = RecordingContent(failing = 1L)

        assertFailsWith<IllegalStateException> { downloadShownChapters(repository, content, rows) }

        assertEquals(listOf(1L to 2L, 2L to 3L), content.enqueued)
    }

    private class RecordingContent(private val failing: Long? = null) : ContentCallbacks by ContentCallbacks.None {
        val enqueued = mutableListOf<Pair<Long, Long>>()
        override suspend fun enqueueDownload(mangaId: Long, chapterId: Long) {
            check(chapterId != failing) { "cannot queue" }
            enqueued += mangaId to chapterId
        }
    }
}
