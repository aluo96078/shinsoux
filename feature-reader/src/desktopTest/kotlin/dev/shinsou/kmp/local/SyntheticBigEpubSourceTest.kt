package dev.shinsou.kmp.local

import java.io.File
import java.util.zip.ZipFile
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The big synthetic EPUB is a real archive: the JDK's zip reader takes every entry, STORED and DEFLATE, and finds the right CRC (docs/architecture/0011 stage S6). */
class SyntheticBigEpubSourceTest {
    @Test
    fun theArchiveIsValidClassicOrZip64() {
        listOf(false, true).forEach { zip64 ->
            val source = SyntheticBigEpubSource(storedEntries = 2, storedEntryBytes = 3_000_000, deflatedEntries = 2, deflatedEntryBytes = 5L * (1 shl 20), textDocuments = 4, zip64 = zip64)
            val file = File.createTempFile("shinsou-big-epub", ".zip")
            try {
                file.outputStream().use { out ->
                    var offset = 0L
                    while (offset < source.byteSize) {
                        val count = minOf(1L shl 20, source.byteSize - offset).toInt()
                        out.write(source.read(offset, count))
                        offset += count
                    }
                }
                ZipFile(file).use { zip ->
                    val entries = zip.entries().toList()
                    assertEquals(source.entryCount, entries.size)
                    entries.forEach { entry ->
                        // Reading to the end checks the size and the CRC-32 of the entry (ZipFile throws on a mismatch).
                        var total = 0L
                        zip.getInputStream(entry).use { stream ->
                            val buffer = ByteArray(1 shl 16)
                            while (true) {
                                val count = stream.read(buffer)
                                if (count < 0) break
                                total += count
                            }
                        }
                        assertEquals(entry.size, total, entry.name)
                    }
                    assertTrue(entries.any { it.method == java.util.zip.ZipEntry.DEFLATED && it.size == 5L * (1 shl 20) })
                    assertEquals("application/epub+zip", zip.getInputStream(zip.getEntry("mimetype")).readBytes().decodeToString())
                }
                // A read at any offset is the same bytes as the file.
                val bytes = file.readBytes()
                listOf(0L, 1_234_567L, source.byteSize - 100).forEach { offset ->
                    assertContentEquals(bytes.copyOfRange(offset.toInt(), offset.toInt() + 90), source.read(offset, 90))
                }
            } finally {
                file.delete()
            }
        }
    }
}
