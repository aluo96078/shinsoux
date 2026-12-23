package dev.shinsou.kmp.download

import dev.shinsou.kmp.backup.SnapshotBackupService
import dev.shinsou.kmp.backup.restoreBackup
import dev.shinsou.kmp.contract.ChapterPageProvider
import dev.shinsou.kmp.contract.DownloadPage
import dev.shinsou.kmp.contract.DownloadPageFetcher
import dev.shinsou.kmp.contract.DownloadedPage
import dev.shinsou.kmp.data.AppSnapshot
import dev.shinsou.kmp.data.DownloadIdentities
import dev.shinsou.kmp.data.ShownDownload
import dev.shinsou.kmp.data.ShinsouRepository
import dev.shinsou.kmp.data.SnapshotMutationObserver
import dev.shinsou.kmp.data.SnapshotReplacementGuard
import dev.shinsou.kmp.domain.model.Chapter
import dev.shinsou.kmp.domain.model.DownloadState
import dev.shinsou.kmp.domain.model.Manga
import dev.shinsou.kmp.files.AppFileSystem
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** Downloads while the library rows they hang on are reset, restored or moved. */
class DownloadLibraryChangeTest {
    private val uncaught = CopyOnWriteArrayList<Throwable>()
    private var previousHandler: Thread.UncaughtExceptionHandler? = null

    @BeforeTest
    fun watchUncaught() {
        previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, error -> uncaught += error }
    }

    @AfterTest
    fun restoreHandler() {
        Thread.setDefaultUncaughtExceptionHandler(previousHandler)
        assertEquals(emptyList(), uncaught.toList())
    }

    private class Files : AppFileSystem {
        val data = ConcurrentHashMap<String, ByteArray>()
        override suspend fun write(relativePath: String, bytes: ByteArray) { data[relativePath] = bytes }
        override suspend fun read(relativePath: String) = data[relativePath]
        override suspend fun exists(relativePath: String) = data.containsKey(relativePath)
        override suspend fun delete(relativePath: String) = data.remove(relativePath) != null
        override suspend fun deleteTree(relativeDirectory: String): Boolean =
            data.keys.removeAll { it.startsWith("$relativeDirectory/") }
        override suspend fun list(relativeDirectory: String) = data.keys.filter { it.startsWith("$relativeDirectory/") }
        override fun uri(relativePath: String) = "memory://$relativePath"
        fun pages(mangaId: Long, chapterId: Long) = data.keys.filter { it.startsWith("downloads/$mangaId/$chapterId/") }
    }

    private fun library(url: String = "/a") = AppSnapshot(
        mangas = listOf(Manga(id = 1, source = 2, title = "A", url = url, favorite = true)),
        chapters = listOf(
            Chapter(id = 1, mangaId = 1, name = "One", url = "$url/1"),
            Chapter(id = 2, mangaId = 1, name = "Two", url = "$url/2"),
        ),
    )

    private fun manager(
        repository: ShinsouRepository,
        files: Files,
        fetch: suspend () -> Unit = {},
    ) = DownloadManager(
        repository,
        files,
        ChapterPageProvider { _, _ -> listOf(DownloadPage(0, "p")) },
        DownloadPageFetcher { fetch(); DownloadedPage(byteArrayOf(1), "image/png") },
    )

    private suspend fun DownloadManager.finish(chapterId: Long) {
        enqueue(1, chapterId)
        withTimeout(5_000) { awaitIdle() }
    }

    private suspend fun resetWhile(change: suspend (ShinsouRepository) -> Unit) {
        val repository = ShinsouRepository(library())
        val files = Files()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val manager = manager(repository, files) { started.complete(Unit); release.await() }
        manager.enqueue(1, 1)
        withTimeout(5_000) { started.await() }
        change(repository)
        release.complete(Unit)
        withTimeout(5_000) { manager.awaitIdle() }
        manager.close()
        assertTrue(repository.currentSnapshot.downloadQueue.isEmpty())
    }

    @Test
    fun resetDuringADownloadStopsItQuietly() = runBlocking { resetWhile { it.reset() } }

    @Test
    fun deletingTheTitleDuringADownloadRaisesNothing() = runBlocking { resetWhile { it.deleteManga(1) } }

    @Test
    fun aMigrationThatDropsTheChapterBeingDownloadedStopsItFirst() = runBlocking {
        resetWhile { it.replaceMangaWithChapters(1, 2, { manga -> manga.copy(source = 3) }, emptyList(), listOf(1L, 2L)) }
    }

    @Test
    fun aRefreshThatMovesTheTitleToAnotherUrlStopsTheDownloadFirst() = runBlocking {
        val repository = ShinsouRepository(library())
        val files = Files()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var fetches = 0
        var stopped = false
        val manager = manager(repository, files) {
            if (fetches++ == 0) {
                started.complete(Unit)
                try {
                    release.await()
                } catch (cancelled: CancellationException) {
                    stopped = true
                    throw cancelled
                }
            }
        }
        manager.enqueue(1, 1)
        withTimeout(5_000) { started.await() }

        // The first fetch is never released: the refresh must cancel it, not let it finish.
        withTimeout(5_000) {
            repository.mergeFetchedManga(1, 2, "/a", { it.copy(url = "/moved") }) { current ->
                current.map { it.copy(url = "/moved${it.url}") }
            }
        }
        assertTrue(stopped, "the download under the old address was stopped before the title moved")
        release.complete(Unit)
        withTimeout(5_000) { manager.awaitIdle() }

        assertEquals(2, fetches, "the download started over under the new address")
        assertEquals(DownloadState.DOWNLOADED, repository.currentSnapshot.downloadQueue.single().state)
        assertEquals(1, manager.downloadedPages(1, 1).size)
        manager.close()
    }

    @Test
    fun aFailedRequeueAfterAChangeDoesNotLeaveTheQueueClosed() = runBlocking {
        val repository = ShinsouRepository(library())
        val files = Files()
        val started = CompletableDeferred<Unit>()
        var fetches = 0
        val manager = manager(repository, files) {
            if (fetches++ == 0) {
                started.complete(Unit)
                CompletableDeferred<Unit>().await()
            }
        }
        manager.enqueue(1, 1)
        withTimeout(5_000) { started.await() }
        var refused = 0
        repository.setMutationObserver(
            SnapshotMutationObserver { previous, next, _ ->
                val requeue = previous.downloadQueue.any { it.state == DownloadState.DOWNLOADING } &&
                    next.downloadQueue.any { it.state == DownloadState.QUEUED }
                if (requeue && refused++ == 0) error("disk full")
            },
        )

        repository.replaceMangaWithChapters(1, 2, { it.copy(url = "/moved") }, repository.currentSnapshot.chapters, emptyList())
        assertEquals(1, refused, "the write that reopens the entry failed")

        manager.enqueue(1, 2)
        withTimeout(5_000) { manager.awaitIdle() }
        assertEquals(1, manager.downloadedPages(1, 2).size)
        manager.close()
    }

    @Test
    fun resetDeletesTheDownloadedFiles() = runBlocking {
        val repository = ShinsouRepository(library())
        val files = Files()
        val manager = manager(repository, files)
        manager.finish(1)
        repository.reset()
        assertEquals(emptyList(), files.pages(1, 1))
        manager.close()
    }

    @Test
    fun anotherTitleGivenTheSameIdsDoesNotReadTheOldPages() = runBlocking {
        val repository = ShinsouRepository(library())
        val files = Files()
        val manager = manager(repository, files)
        manager.finish(1)
        // Not a replacement: the files stay, and only the recorded identity tells the titles apart.
        repository.deleteManga(1)
        val manga = repository.upsertManga(Manga(source = 9, url = "/b", title = "B"))
        val chapter = repository.upsertChapter(Chapter(mangaId = manga.id, url = "/b/1", name = "B1"))
        assertEquals(1L to 1L, manga.id to chapter.id)
        assertEquals(emptyList(), manager.downloadedPages(manga.id, chapter.id))
        assertEquals(emptyList(), DownloadManagerChapterDownloads(manager, repository, files).downloadedChapter(1, 1).pages)
        manager.close()
    }

    @Test
    fun restoringAnotherLibraryRemovesTheMarkAndFilesAndKeepsMatchingOnes() = runBlocking {
        val repository = ShinsouRepository(library())
        val files = Files()
        val manager = manager(repository, files)
        manager.finish(1)
        manager.finish(2)
        val other = library().let { it.copy(chapters = listOf(it.chapters[0], it.chapters[1].copy(url = "/elsewhere"))) }

        repository.restoreBackup(SnapshotBackupService.create(other, 1L))

        assertEquals(listOf(1L), repository.currentSnapshot.downloadQueue.map { it.chapterId })
        assertEquals(1, manager.downloadedPages(1, 1).size)
        assertEquals(emptyList(), files.pages(1, 2))
        manager.close()
    }

    @Test
    fun aRefusedRestoreDeletesNothingAndTheDownloadGoesOn() = runBlocking {
        val repository = ShinsouRepository(library())
        val files = Files()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var block = false
        val manager = manager(repository, files) { if (block) { started.complete(Unit); release.await() } }
        manager.finish(1)
        block = true
        manager.enqueue(1, 2)
        withTimeout(5_000) { started.await() }
        repository.setSnapshotReplacementGuard(SnapshotReplacementGuard { _, _, _ -> error("refused") })

        assertFails { repository.reset() }

        block = false
        release.complete(Unit)
        withTimeout(5_000) { manager.awaitIdle() }
        assertEquals(1, manager.downloadedPages(1, 1).size)
        assertEquals(1, manager.downloadedPages(1, 2).size)
        assertTrue(repository.currentSnapshot.downloadQueue.all { it.state == DownloadState.DOWNLOADED })
        manager.close()
    }

    @Test
    fun movingATitleToAnotherSourceKeepsItsDownloads() = runBlocking {
        val repository = ShinsouRepository(library())
        val files = Files()
        val manager = manager(repository, files)
        manager.finish(1)
        val chapters = repository.currentSnapshot.chapters.map { it.copy(url = "/moved${it.url}") }

        repository.replaceMangaWithChapters(1, 2, { it.copy(source = 3, url = "/moved") }, chapters, emptyList())

        assertEquals(1, manager.downloadedPages(1, 1).size)
        manager.close()
    }

    private fun Files.forgetIdentity() {
        val path = "downloads/1/1/completion-v1.json"
        val text = data.getValue(path).decodeToString()
        val stripped = text.replace(Regex(",\\s*\"identity\":\\s*\"[0-9a-f]+\""), "")
        assertTrue(stripped != text)
        data[path] = stripped.encodeToByteArray()
    }

    @Test
    fun aDownloadFromAnOlderVersionIsKeptOnlyWhenTheQueueVouchesForIt() = runBlocking {
        val repository = ShinsouRepository(library())
        val files = Files()
        val manager = manager(repository, files)
        manager.finish(1)
        files.forgetIdentity()

        manager.restoreQueue()
        assertEquals(DownloadState.DOWNLOADED, repository.currentSnapshot.downloadQueue.single().state)
        assertTrue("identity" in files.data.getValue("downloads/1/1/completion-v1.json").decodeToString())

        files.forgetIdentity()
        repository.removeDownload(repository.currentSnapshot.downloadQueue.single().id)
        assertEquals(emptyList(), manager.downloadedPages(1, 1))
        manager.close()
    }

    @Test
    fun whatIsAddedWhileEverythingIsPausedIsNotBackgroundWorkUntilResumed() = runBlocking {
        val repository = ShinsouRepository(library())
        val files = Files()
        val first = manager(repository, files)
        first.pauseAll(true)
        first.enqueue(1, 1)
        assertNull(first.status(repository))
        first.close()

        val fetches = AtomicInteger() // two chapters are fetched at once
        val release = CompletableDeferred<Unit>()
        val second = manager(repository, files) { fetches.incrementAndGet(); release.await() }
        second.enqueue(1, 2)
        assertTrue(second.paused.value)
        assertNull(second.status(repository))
        // A single entry retried while everything is paused waits too.
        second.retry(repository.currentSnapshot.downloadQueue.first().id)
        assertNull(second.status(repository))
        assertEquals(0, fetches.get())

        second.pauseAll(false)
        assertEquals(2, second.status(repository)?.total)
        release.complete(Unit)
        withTimeout(5_000) { second.awaitIdle() }
        assertEquals(2, fetches.get())
        second.close()
    }

    private fun DownloadManager.status(repository: ShinsouRepository) =
        backgroundDownloadStatus(repository.currentSnapshot, emptyList(), mangaPaused = paused.value)

    @Test
    fun pausingEverythingLastsAcrossARestartAndNewEntriesWait() = runBlocking {
        val repository = ShinsouRepository(library())
        val files = Files()
        val first = manager(repository, files)
        first.pauseAll(true)
        first.close()

        var fetches = 0
        val second = manager(repository, files) { fetches++ }
        second.enqueue(1, 1)
        withTimeout(5_000) { second.awaitIdle() }
        assertTrue(second.paused.value)
        assertEquals(0, fetches)
        assertEquals(DownloadState.QUEUED, repository.currentSnapshot.downloadQueue.single().state)

        second.pauseAll(false)
        withTimeout(5_000) { second.awaitIdle() }
        assertTrue(!second.paused.value)
        assertEquals(1, fetches)
        second.close()
    }

    @Test
    fun removingAChapterThatLostItsIdsLeavesTheRunningDownloadAlone() = runBlocking {
        val repository = ShinsouRepository(library("/b"))
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var stopped = false
        val manager = manager(repository, Files()) {
            started.complete(Unit)
            try {
                release.await()
            } catch (cancelled: CancellationException) {
                stopped = true
                throw cancelled
            }
        }
        manager.enqueue(1, 1)
        withTimeout(5_000) { started.await() }
        val before = library("/a")

        repository.removeShownDownload(
            ShownDownload("1_1", DownloadIdentities.identity(before.mangas.single(), before.chapters.first())),
        )

        assertTrue(!stopped)
        release.complete(Unit)
        withTimeout(5_000) { manager.awaitIdle() }
        assertEquals(DownloadState.DOWNLOADED, repository.currentSnapshot.downloadQueue.single().state)
        manager.close()
    }

    @Test
    fun filesThatCouldNotBeDeletedKeepTheEntry() = runBlocking {
        val repository = ShinsouRepository(library())
        val files = Files()
        var stuck = true
        // Android and iOS answer a failed delete with false instead of throwing.
        val system = object : AppFileSystem by files {
            override suspend fun deleteTree(relativeDirectory: String): Boolean =
                if (stuck) false else files.deleteTree(relativeDirectory)
        }
        val manager = DownloadManager(
            repository,
            system,
            ChapterPageProvider { _, _ -> listOf(DownloadPage(0, "p")) },
            DownloadPageFetcher { DownloadedPage(byteArrayOf(1), "image/png") },
        )
        manager.finish(1)

        assertFails { manager.remove("1_1") }
        assertEquals(listOf("1_1"), repository.currentSnapshot.downloadQueue.map { it.id })

        stuck = false
        manager.remove("1_1")
        assertTrue(repository.currentSnapshot.downloadQueue.isEmpty())
        assertTrue(files.pages(1, 1).isEmpty())
        manager.close()
    }
}
