package dev.shinsou.kmp.backup

import dev.shinsou.kmp.data.AppSnapshot
import dev.shinsou.kmp.data.ShinsouRepository
import dev.shinsou.kmp.domain.model.AdvancedSettings
import dev.shinsou.kmp.domain.model.AppSettings
import dev.shinsou.kmp.domain.model.Chapter
import dev.shinsou.kmp.domain.model.DownloadQueueItem
import dev.shinsou.kmp.domain.model.DownloadState
import dev.shinsou.kmp.domain.model.LibraryUpdate
import dev.shinsou.kmp.domain.model.Manga
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/** What a restore keeps of this device: the queue, the updates and the proxy credential. */
class RestoreDeviceStateTest {
    private fun library(mangaUrl: String, chapterOwner: Long = 1) = AppSnapshot(
        mangas = listOf(
            Manga(id = 1, source = 2, title = "A", url = mangaUrl),
            Manga(id = 2, source = 2, title = "B", url = "/b"),
        ),
        chapters = listOf(Chapter(id = 1, mangaId = chapterOwner, name = "One", url = "/c/1")),
    )

    private val local = library("/a").copy(
        updates = listOf(LibraryUpdate(1, 1, 5)),
        downloadQueue = listOf(
            DownloadQueueItem(id = DownloadQueueItem.id(1, 1), mangaId = 1, chapterId = 1, state = DownloadState.DOWNLOADED),
        ),
    )

    private fun restore(current: AppSnapshot, backup: AppSnapshot) =
        SnapshotBackupService.restore(current, SnapshotBackupService.create(backup, 1L)).snapshot

    @Test
    fun aChapterIdThatNowBelongsToAnotherTitleDoesNotFailTheRestore() {
        val restored = restore(local, library("/x", chapterOwner = 2))
        assertTrue(restored.downloadQueue.isEmpty())
        assertTrue(restored.updates.isEmpty())
    }

    @Test
    fun entriesNamingAnotherWorkUnderTheSameIdsAreDropped() {
        val restored = restore(local, library("/another"))
        assertTrue(restored.downloadQueue.isEmpty())
        assertTrue(restored.updates.isEmpty())
    }

    @Test
    fun entriesNamingTheSameChapterStay() {
        val restored = restore(local, library("/a"))
        assertEquals(local.downloadQueue, restored.downloadQueue)
        assertEquals(local.updates, restored.updates)
    }

    private fun proxied(url: String, key: String = "") = AppSnapshot(
        settings = AppSettings(advanced = AdvancedSettings(proxyEnabled = true, proxyWorkerUrl = url, proxyApiKey = key)),
    )

    @Test
    fun anotherProxyAddressDropsTheKeyAndTurnsTheProxyOff() = runTest {
        val current = proxied("https://mine.example", "local-secret")
        val file = SnapshotBackupService.encode(SnapshotBackupService.create(proxied("https://theirs.example"), 1L))
        val envelope = SnapshotBackupService.decode(file)
        val plain = ShinsouRepository(current).apply { importSnapshot(ShinsouRepository(envelope.snapshot).exportSnapshot()) }
        val wrapped = ShinsouRepository(current).apply { restoreBackup(envelope) }

        for (repository in listOf(plain, wrapped)) {
            val advanced = repository.currentSnapshot.settings.advanced
            assertEquals("https://theirs.example", advanced.proxyWorkerUrl)
            assertEquals("", advanced.proxyApiKey)
            assertFalse(advanced.proxyEnabled)
            assertTrue(repository.currentSnapshot.backupState.proxyReviewRequired)
        }
        // Turning it on again is the confirmation.
        plain.updateSettings { it.copy(advanced = it.advanced.copy(proxyEnabled = true)) }
        assertFalse(plain.currentSnapshot.backupState.proxyReviewRequired)
    }

    @Test
    fun aRestoredBlankProxyAddressAsksForNoConfirmation() = runTest {
        val repository = ShinsouRepository(proxied("https://mine.example", "local-secret"))
        repository.importSnapshot(ShinsouRepository(proxied("  ")).exportSnapshot())

        assertFalse(repository.currentSnapshot.backupState.proxyReviewRequired)
        assertEquals("", repository.currentSnapshot.settings.advanced.proxyApiKey)
    }

    @Test
    fun theSameProxyAddressKeepsTheKeyAndTheSwitch() = runTest {
        val repository = ShinsouRepository(proxied("https://mine.example", "local-secret"))
        repository.importSnapshot(ShinsouRepository(proxied("https://mine.example/")).exportSnapshot())
        val advanced = repository.currentSnapshot.settings.advanced
        assertEquals("local-secret", advanced.proxyApiKey)
        assertTrue(advanced.proxyEnabled)
        assertFalse(repository.currentSnapshot.backupState.proxyReviewRequired)
    }
}
