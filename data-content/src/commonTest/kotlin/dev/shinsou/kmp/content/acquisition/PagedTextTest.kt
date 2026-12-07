package dev.shinsou.kmp.content.acquisition

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import okio.FileSystem
import okio.Path.Companion.toPath
import okio.buffer

class PagedTextTest {
    /** The character at [index] of the text these tests write: all different within a page, none a pair half. */
    private fun charAt(index: Int): Char = ('一'.code + (index * 7 + index / 65_536) % 20_000).toChar()

    private fun withTextFile(length: Int, block: (PagedText) -> Unit) {
        val directory = FileSystem.SYSTEM_TEMPORARY_DIRECTORY.resolve("shinsou-paged-${Random.nextLong().toULong()}".toPath())
        FileSystem.SYSTEM.createDirectories(directory)
        val path = directory.resolve("text.tmp")
        try {
            val sink = FileSystem.SYSTEM.sink(path).buffer()
            try {
                val piece = ByteArray(8192)
                var written = 0
                while (written < length) {
                    val count = minOf(piece.size / 2, length - written)
                    for (i in 0 until count) {
                        val code = charAt(written + i).code
                        piece[i * 2] = code.toByte()
                        piece[i * 2 + 1] = (code shr 8).toByte()
                    }
                    sink.write(piece, 0, count * 2)
                    written += count
                }
            } finally {
                sink.close()
            }
            val text = PagedText.open(FileSystem.SYSTEM, path, length)
            try {
                block(text)
            } finally {
                text.close()
            }
        } finally {
            FileSystem.SYSTEM.deleteRecursively(directory, mustExist = false)
        }
    }

    @Test
    fun itReadsCharactersSubstringsAcrossPagesAndTheEnd() {
        val length = PagedText.PAGE_CHARS * 3 + 17
        withTextFile(length) { text ->
            assertEquals(length, text.length)
            for (index in listOf(0, 1, 65_535, 65_536, 65_537, 131_071, 131_072, length - 1)) {
                assertEquals(charAt(index), text[index], "index $index")
            }
            val range = text.substring(65_000, 66_500)
            assertEquals((65_000 until 66_500).map(::charAt).joinToString(""), range)
            assertEquals((length - 5 until length).map(::charAt).joinToString(""), text.substring(length - 5, length))
            assertEquals("", text.substring(10, 10))
            assertEquals(text.substring(3, 9), text.subSequence(3, 9).toString())
            assertFailsWith<IndexOutOfBoundsException> { text[length] }
            assertFailsWith<IllegalArgumentException> { text.substring(5, length + 1) }
        }
    }

    @Test
    fun readingMorePagesThanItKeepsStillReadsEveryOneRight() {
        val length = PagedText.PAGE_CHARS * (PagedText.CACHED_PAGES + 6)
        withTextFile(length) { text ->
            // Forwards past the cache, then backwards, then a scatter: every page is evicted and read again.
            for (page in 0 until length / PagedText.PAGE_CHARS) {
                val index = page * PagedText.PAGE_CHARS + 3
                assertEquals(charAt(index), text[index])
            }
            for (page in (length / PagedText.PAGE_CHARS - 1) downTo 0) {
                val index = page * PagedText.PAGE_CHARS + 9
                assertEquals(charAt(index), text[index])
            }
            val random = Random(7)
            repeat(2000) {
                val index = random.nextInt(length)
                assertEquals(charAt(index), text[index], "scatter $index")
            }
        }
    }

    @Test
    fun aTextIsNeverMadeAStringByAccident() {
        withTextFile(PagedText.PAGE_CHARS * 2) { text ->
            assertFalse(text.toString().contains(charAt(0).toString()))
            assertTrue(text.toString().contains("length=${PagedText.PAGE_CHARS * 2}"))
        }
    }

    @Test
    fun aClosedTextAnswersNothingAndClosingTwiceIsFine() {
        var closed: PagedText? = null
        withTextFile(100) { text ->
            closed = text
            text.close()
            text.close()
        }
        assertFailsWith<IllegalStateException> { closed?.get(3) }
    }

    @Test
    fun aFileOfTheWrongLengthIsRefused() {
        val directory = FileSystem.SYSTEM_TEMPORARY_DIRECTORY.resolve("shinsou-paged-${Random.nextLong().toULong()}".toPath())
        FileSystem.SYSTEM.createDirectories(directory)
        try {
            val path = directory.resolve("text.tmp")
            FileSystem.SYSTEM.write(path) { write(ByteArray(10)) }
            assertFailsWith<okio.IOException> { PagedText.open(FileSystem.SYSTEM, path, 6) }
        } finally {
            FileSystem.SYSTEM.deleteRecursively(directory, mustExist = false)
        }
    }
}
