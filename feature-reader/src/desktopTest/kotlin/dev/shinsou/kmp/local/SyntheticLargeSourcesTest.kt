package dev.shinsou.kmp.local

import dev.shinsou.kmp.contract.ImportedDocumentSource
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.util.zip.CRC32
import java.util.zip.ZipFile
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** Stage S0 of docs/architecture/0011: the synthetic sources are what the measurements assume they are. */
class SyntheticLargeSourcesTest {
    private fun ImportedDocumentSource.readAll(chunk: Int = 7_777): ByteArray {
        val out = ByteArray(Math.toIntExact(byteSize))
        var offset = 0
        while (offset < out.size) {
            val count = minOf(chunk, out.size - offset)
            read(offset.toLong(), count).copyInto(out, offset)
            offset += count
        }
        return out
    }

    private fun decodeStrictly(bytes: ByteArray, encoding: SyntheticTextEncoding): String =
        encoding.charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()

    @Test
    fun aTextIsTheSameWhateverTheChunksItIsReadIn() {
        val size = 4096L * 7 + 321
        val whole = SyntheticTextSource(seed = 3, byteSize = size, headingEvery = 2).readAll(chunk = Int.MAX_VALUE.coerceAtMost(size.toInt()))
        assertEquals(size, whole.size.toLong())
        assertContentEquals(whole, SyntheticTextSource(seed = 3, byteSize = size, headingEvery = 2).readAll(chunk = 1000))
        assertContentEquals(whole, SyntheticTextSource(seed = 3, byteSize = size, headingEvery = 2).readAll(chunk = 4096))
        // A range read first, with nothing read before it, is what the whole read has there.
        val source = SyntheticTextSource(seed = 3, byteSize = size, headingEvery = 2)
        assertContentEquals(whole.copyOfRange(20_000, 22_000), source.read(20_000, 2_000))
        assertContentEquals(ByteArray(0), source.read(size, 0))
        assertFailsWith<IllegalArgumentException> { source.read(size - 1, 2) }
    }

    @Test
    fun aSeedGivesAnotherTextAndTheSameSeedTheSameOne() {
        val a = SyntheticTextSource(seed = 1, byteSize = 20_000).readAll()
        assertContentEquals(a, SyntheticTextSource(seed = 1, byteSize = 20_000).readAll())
        assertTrue(!a.contentEquals(SyntheticTextSource(seed = 2, byteSize = 20_000).readAll()))
    }

    @Test
    fun everyEncodingDecodesStrictlyAndKeepsItsHeadings() {
        val size = 4096L * 12 + 100
        val texts = SyntheticTextEncoding.entries.associateWith { encoding ->
            val source = SyntheticTextSource(seed = 5, byteSize = size, encoding = encoding, headingEvery = 3)
            val bytes = source.readAll()
            assertEquals(size, bytes.size.toLong())
            val text = decodeStrictly(bytes, encoding)
            assertTrue('\u0000' !in text && '\r' !in text, "no NUL and no CR in an LF text")
            assertTrue(text.endsWith("\n"))
            val headings = text.lines().filter { Regex("第\\d+章 標題\\d+").matches(it) }
            assertEquals(source.chapterCount, headings.size, encoding.name)
            assertEquals(5, source.chapterCount, "13 records, a chapter every 3: ${encoding.name}")
            assertEquals("第1章 標題1", headings.first())
            assertEquals("第5章 標題5", headings.last())
            text
        }
        // Records are a fixed number of bytes, so an encoding with fewer bytes a character holds more of them.
        assertEquals(3, texts.size)
    }

    @Test
    fun theBytesPerCharacterDifferByEncoding() {
        val size = 40_960L
        val utf8 = SyntheticTextSource(seed = 5, byteSize = size, encoding = SyntheticTextEncoding.UTF8).readAll()
        val gb = SyntheticTextSource(seed = 5, byteSize = size, encoding = SyntheticTextEncoding.GB18030).readAll()
        val utf8Chars = decodeStrictly(utf8, SyntheticTextEncoding.UTF8).length
        val gbChars = decodeStrictly(gb, SyntheticTextEncoding.GB18030).length
        assertTrue(gbChars > utf8Chars, "two bytes a character hold more of them than three do: $gbChars vs $utf8Chars")
    }

    @Test
    fun aCrlfTextBreaksEveryLineWithBothBytes() {
        val bytes = SyntheticTextSource(seed = 9, byteSize = 4096L * 4 + 5, headingEvery = 1, crlf = true).readAll()
        val text = bytes.decodeToString()
        assertTrue('\n' in text)
        for (index in text.indices) {
            if (text[index] == '\n') assertEquals('\r', text[index - 1], "at $index")
            if (text[index] == '\r') assertEquals('\n', text[index + 1], "at $index")
        }
        assertTrue('\u0000' !in text)
    }

    @Test
    fun aTextCanBeAnySizeEvenOneShorterThanALineBreak() {
        for (size in listOf(0L, 1L, 2L, 3L, 255L, 4097L)) {
            val bytes = SyntheticTextSource(seed = 1, byteSize = size, crlf = true, recordBytes = 4096).readAll()
            assertEquals(size, bytes.size.toLong())
            assertTrue(bytes.none { it == 0.toByte() }, "size $size")
        }
    }

    // ---- the book ----

    private fun book(): SyntheticEpubSource = SyntheticEpubSource(textDocuments = 5, textBytesPerDocument = 6_000, images = 2, imageBytes = 3_000, seed = 4)

    @Test
    fun theBookIsAValidArchiveWhoseEntriesCheckOut() {
        val source = book()
        val file = Files.createTempFile("synthetic-epub", ".epub")
        try {
            Files.write(file, source.readAll())
            assertEquals(source.byteSize, Files.size(file))
            ZipFile(file.toFile()).use { zip ->
                val names = zip.entries().asSequence().map { it.name }.toList()
                assertEquals("mimetype", names.first())
                assertEquals(4 + 5 + 2, names.size)
                for (entry in zip.entries()) {
                    val bytes = zip.getInputStream(entry).use { it.readBytes() }
                    assertEquals(entry.size, bytes.size.toLong(), entry.name)
                    assertEquals(entry.crc, CRC32().also { it.update(bytes) }.value, entry.name)
                    assertEquals(java.util.zip.ZipEntry.STORED, entry.method)
                }
                val opf = zip.getInputStream(zip.getEntry("OEBPS/content.opf")).use { it.readBytes() }.decodeToString()
                assertEquals(5, Regex("<itemref ").findAll(opf).count())
                val document = zip.getInputStream(zip.getEntry("OEBPS/Text/ch00002.xhtml")).use { it.readBytes() }
                assertTrue(document.size >= 6_000, "about the declared text size: ${document.size}")
                assertTrue(document.decodeToString().contains("第3章 標題3"))
            }
        } finally {
            Files.deleteIfExists(file)
        }
    }

    @Test
    fun theBookIsTheSameWhateverTheChunksItIsReadIn() {
        val whole = book().readAll(chunk = 1_000_000)
        assertContentEquals(whole, book().readAll(chunk = 1))
        assertContentEquals(whole, book().readAll(chunk = 4_093))
        val source = book()
        assertContentEquals(whole.copyOfRange(9_000, 15_000), source.read(9_000, 6_000))
        assertContentEquals(whole.copyOfRange(whole.size - 30, whole.size), source.read(source.byteSize - 30, 30))
        assertNotEquals(0, whole.size)
    }
}
