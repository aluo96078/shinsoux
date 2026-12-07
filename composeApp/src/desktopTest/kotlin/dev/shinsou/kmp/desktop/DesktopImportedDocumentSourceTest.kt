package dev.shinsou.kmp.desktop

import dev.shinsou.kmp.contract.ImportedDocumentReadException
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class DesktopImportedDocumentSourceTest {
    private val directory: Path = Files.createTempDirectory("shinsou-desktop-source")
    private val payload = ByteArray(300_000) { (it * 31 % 251).toByte() }

    @AfterTest
    fun cleanUp() {
        directory.toFile().deleteRecursively()
    }

    private fun file(bytes: ByteArray = payload): Path = Files.write(directory.resolve("story.txt"), bytes)

    @Test
    fun readsAnyRangeOfTheFile() {
        val source = DesktopPathImportedDocumentSource(file(), payload.size.toLong())
        try {
            assertContentEquals(payload.copyOfRange(0, 100), source.read(0, 100))
            assertContentEquals(payload.copyOfRange(150_000, 214_000), source.read(150_000, 64_000))
            assertContentEquals(payload.copyOfRange(299_990, 300_000), source.read(299_990, 10))
            assertContentEquals(ByteArray(0), source.read(300_000, 0))
        } finally {
            source.close()
        }
    }

    @Test
    fun aReadOutsideTheFileIsRefused() {
        val source = DesktopPathImportedDocumentSource(file(), payload.size.toLong())
        try {
            assertFailsWith<IllegalArgumentException> { source.read(299_999, 2) }
            assertFailsWith<IllegalArgumentException> { source.read(-1, 1) }
        } finally {
            source.close()
        }
    }

    @Test
    fun holdsOneChannelForTheWholeImport() {
        val path = file()
        val source = DesktopPathImportedDocumentSource(path, payload.size.toLong())
        try {
            assertContentEquals(payload.copyOfRange(0, 10), source.read(0, 10))
            // A file that cannot be removed while open (Windows) says nothing about the source.
            val removed = try { Files.delete(path); true } catch (_: IOException) { false }
            if (!removed) return
            // The path is gone, so only the channel opened by the first read can serve these.
            repeat(20) { index ->
                val offset = index * 10_000L
                assertContentEquals(payload.copyOfRange(offset.toInt(), offset.toInt() + 5_000), source.read(offset, 5_000))
            }
        } finally {
            source.close()
        }
    }

    @Test
    fun aFileThatShrankOrGrewAfterTheCheckIsNoticedOnTheNextRead() {
        val path = file()
        val source = DesktopPathImportedDocumentSource(path, payload.size.toLong())
        try {
            source.read(0, 10)
            Files.write(path, ByteArray(10), StandardOpenOption.APPEND)
            val grown = assertFailsWith<ImportedDocumentReadException> { source.read(0, 10) }
            assertTrue("changed" in grown.message.orEmpty(), grown.message)
        } finally {
            source.close()
        }
        val shrinking = DesktopPathImportedDocumentSource(file(), payload.size.toLong())
        try {
            shrinking.read(0, 10)
            java.nio.channels.FileChannel.open(directory.resolve("story.txt"), StandardOpenOption.WRITE)
                .use { it.truncate(1_000) }
            assertFailsWith<ImportedDocumentReadException> { shrinking.read(2_000, 10) }
        } finally {
            shrinking.close()
        }
    }

    @Test
    fun aFileReplacedByOneOfAnotherSizeBeforeTheFirstReadIsRefused() {
        val source = DesktopPathImportedDocumentSource(file(), payload.size.toLong() + 5)
        try {
            assertFailsWith<ImportedDocumentReadException> { source.read(0, 10) }
        } finally {
            source.close()
        }
    }

    @Test
    fun aFileThatIsGoneBeforeTheFirstReadIsRefused() {
        val path = file()
        val source = DesktopPathImportedDocumentSource(path, payload.size.toLong())
        Files.delete(path)
        assertFailsWith<ImportedDocumentReadException> { source.read(0, 10) }
        source.close()
    }

    @Test
    fun closingReleasesTheChannelAndIsIdempotentAndAReadAfterItOpensTheFileAgain() {
        val path = file()
        val source = DesktopPathImportedDocumentSource(path, payload.size.toLong())
        source.close() // never opened
        source.read(0, 10)
        source.close()
        source.close()
        val removed = try { Files.delete(path); true } catch (_: IOException) { false }
        if (removed) {
            // The channel was released with close: the file is gone and nothing can be read.
            assertFailsWith<ImportedDocumentReadException> { source.read(0, 10) }
        } else {
            assertContentEquals(payload.copyOfRange(0, 10), source.read(0, 10))
            source.close()
        }
    }
}
