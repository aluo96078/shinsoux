package dev.shinsou.kmp.ui

import androidx.compose.ui.test.junit4.createComposeRule
import dev.shinsou.kmp.data.AppSnapshot
import dev.shinsou.kmp.data.ShinsouRepository
import dev.shinsou.kmp.domain.model.LibraryItem
import dev.shinsou.kmp.domain.model.Manga
import kotlin.coroutines.CoroutineContext
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test

/** The library list is computed off the UI thread, and is not "empty" before it is known. */
class LibraryItemsStateTest {
    @get:Rule
    val compose = createComposeRule()

    /** Holds what is dispatched to it until [drain], as a busy background thread would. */
    private class HeldDispatcher : CoroutineDispatcher() {
        private val queue = ArrayDeque<Runnable>()

        override fun dispatch(context: CoroutineContext, block: Runnable) = synchronized(queue) { queue.addLast(block) }

        fun drain() {
            while (true) (synchronized(queue) { queue.removeFirstOrNull() } ?: return).run()
        }
    }

    @Test
    fun theListArrivesFromTheWorkDispatcher() {
        val repository = ShinsouRepository()
        runBlocking { repository.upsertManga(Manga(source = 1, url = "/a", title = "A", favorite = true)) }
        val worker = HeldDispatcher()
        var shown: List<LibraryItem>? = null
        compose.setContent { shown = rememberLibraryItems(repository, worker) }
        compose.waitForIdle()
        assertNull(shown, "nothing was computed on the UI thread, and no empty library is shown")

        worker.drain()
        compose.waitForIdle()
        assertEquals(listOf("A"), shown?.map { it.libraryManga.manga.title })
    }

    @Test
    fun anOrdinaryChangeKeepsTheListAndAReplacementDropsIt() {
        val repository = ShinsouRepository()
        runBlocking { repository.upsertManga(Manga(source = 1, url = "/a", title = "A", favorite = true)) }
        val worker = HeldDispatcher()
        var shown: List<LibraryItem>? = null
        compose.setContent { shown = rememberLibraryItems(repository, worker) }
        compose.waitForIdle()
        worker.drain()
        compose.waitForIdle()

        runBlocking { repository.upsertManga(Manga(source = 1, url = "/b", title = "B", favorite = true)) }
        compose.waitForIdle()
        assertEquals(listOf("A"), shown?.map { it.libraryManga.manga.title }, "the last list stays while the next is computed")
        worker.drain()
        compose.waitForIdle()
        assertEquals(2, shown?.size)

        val restored = AppSnapshot(mangas = listOf(Manga(id = 1, source = 1, url = "/c", title = "C", favorite = true)))
        runBlocking { repository.replaceSnapshot(restored) }
        compose.waitForIdle()
        assertNull(shown, "the rows of before the restore are gone at once")
        worker.drain()
        compose.waitForIdle()
        assertEquals(listOf("C"), shown?.map { it.libraryManga.manga.title })
    }
}
