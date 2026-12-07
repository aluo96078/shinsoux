package dev.shinsou.kmp.ui.reader

import dev.shinsou.kmp.domain.model.Chapter
import kotlin.test.Test
import kotlin.test.assertEquals

class ReaderChapterListOrderTest {
    private val chapters = (1..4).map { Chapter(id = it.toLong(), name = "Chapter $it") }

    @Test
    fun importedBooksListInReadingOrder() {
        assertEquals(listOf(1L, 2L, 3L, 4L), readerChapterListOrder(chapters, readingOrder = true).map(Chapter::id))
    }

    @Test
    fun sourceChaptersStayNewestFirst() {
        assertEquals(listOf(4L, 3L, 2L, 1L), readerChapterListOrder(chapters, readingOrder = false).map(Chapter::id))
    }
}
