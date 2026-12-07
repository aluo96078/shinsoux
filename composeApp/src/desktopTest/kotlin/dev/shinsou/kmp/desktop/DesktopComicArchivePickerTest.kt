package dev.shinsou.kmp.desktop

import dev.shinsou.kmp.contract.ImportedDocumentTooLargeException
import dev.shinsou.kmp.contract.PickedDocument
import dev.shinsou.kmp.contract.requireImportedDocumentSize
import dev.shinsou.kmp.files.DesktopPlatform
import dev.shinsou.kmp.local.LOCAL_IMPORTED_DOCUMENT_LIMITS
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * docs/architecture/0011 section 8.2: a `.cbz` (and a `.zip`) is picked as a random-access source, never read into memory whole, and keeps its size limit. Run it in a
 * small heap (`SHINSOU_PERF_HEAP=128m`) to see the point: the archive of the test is larger than the heap.
 */
class DesktopComicArchivePickerTest {
    private val services = DesktopAppServices(closeApplication = {}, platform = DesktopPlatform.WINDOWS)

    @Test
    fun aCbzLargerThanTheHeapIsPickedWithoutBeingReadIntoMemory() {
        val directory = Files.createTempDirectory("shinsou-pick-cbz")
        try {
            val archive = directory.resolve("volume.CBZ")
            ZipOutputStream(Files.newOutputStream(archive).buffered()).use { zip ->
                zip.setLevel(0)
                val random = Random(5)
                val slice = ByteArray(1024 * 1024)
                repeat(24) { page ->
                    zip.putNextEntry(ZipEntry("${(page + 1).toString().padStart(3, '0')}.jpg"))
                    repeat(8) {
                        random.nextBytes(slice)
                        zip.write(slice)
                    }
                    zip.closeEntry()
                }
            }
            val zip = directory.resolve("volume.zip").also { Files.copy(archive, it) }

            val results = services.readPickedFiles(listOf(archive, zip), LOCAL_IMPORTED_DOCUMENT_LIMITS)

            assertEquals(listOf(true, true), results.map { it is PickedDocument.Read })
            results.forEach { picked ->
                val document = (picked as PickedDocument.Read).document
                assertTrue(document.source is DesktopPathImportedDocumentSource, "${document.name} is read through its file, not held")
                assertEquals(Files.size(archive), document.byteSize)
                // Its end record is there to be read where the directory is, without the rest.
                assertEquals(0x50, document.source.read(document.byteSize - 22, 22)[0].toInt())
                document.close()
            }
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun theCbzKeepsItsSizeLimitAndDoesNotCountTowardWhatTheBatchHoldsInMemory() {
        assertTrue(LOCAL_IMPORTED_DOCUMENT_LIMITS.prefersRandomAccess("a.cbz"))
        assertTrue(LOCAL_IMPORTED_DOCUMENT_LIMITS.prefersRandomAccess("a.zip"))
        assertEquals(512L * 1024 * 1024, LOCAL_IMPORTED_DOCUMENT_LIMITS.maxBytesFor("a.cbz"))
        assertEquals(0L, LOCAL_IMPORTED_DOCUMENT_LIMITS.acceptedBytes("a.cbz", 400L * 1024 * 1024))
        requireImportedDocumentSize("a.cbz", 512L * 1024 * 1024, LOCAL_IMPORTED_DOCUMENT_LIMITS, 0)
        assertFailsWith<ImportedDocumentTooLargeException> { requireImportedDocumentSize("a.cbz", 512L * 1024 * 1024 + 1, LOCAL_IMPORTED_DOCUMENT_LIMITS, 0) }
    }
}
