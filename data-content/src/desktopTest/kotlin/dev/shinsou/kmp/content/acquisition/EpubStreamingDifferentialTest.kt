package dev.shinsou.kmp.content.acquisition

import dev.shinsou.kmp.content.blob.InMemoryContentBlobStore
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Random
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * An EPUB of 64 MiB or less imports exactly as it did before the archive was streamed (docs/architecture/0011 stage S6): the same
 * ids, publication, manifests and blobs. The reference is the earlier way, an extractor that expands every entry into memory
 * (`java.util.zip.ZipFile`, as the entries of the compatibility constructor are); the subject is [BoundedEpubArchiveExtractor],
 * which streams every body from the archive and publishes it slice by slice.
 */
class EpubStreamingDifferentialTest {
    private fun archiveOf(book: SyntheticEpub, deflate: Boolean = true, directories: Boolean = false): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            val entries = book.entries()
            entries.sortedBy { if (it.path == "mimetype") 0 else 1 }.forEach { entry ->
                val bytes = entry.bytes
                val zipEntry = ZipEntry(entry.path)
                if (!deflate || entry.path == "mimetype") {
                    zipEntry.method = ZipEntry.STORED
                    zipEntry.size = bytes.size.toLong()
                    zipEntry.compressedSize = bytes.size.toLong()
                    zipEntry.crc = CRC32().also { it.update(bytes) }.value
                }
                zip.putNextEntry(zipEntry)
                zip.write(bytes)
                zip.closeEntry()
            }
            if (directories) {
                listOf("META-INF/", "OEBPS/", "OEBPS/Text/").forEach { directory ->
                    zip.putNextEntry(ZipEntry(directory))
                    zip.closeEntry()
                }
            }
        }
        return output.toByteArray()
    }

    /** The earlier way: every entry expanded by the JDK into a held array. */
    private val inMemoryExtractor = object : EpubArchiveExtractor {
        override fun extract(archiveBytes: ByteArray, limits: EpubArchiveLimits): List<EpubArchiveEntry> {
            val file = File.createTempFile("shinsou-differential", ".zip")
            try {
                file.writeBytes(archiveBytes)
                ZipFile(file).use { zip ->
                    return zip.entries().asSequence().filterNot { it.isDirectory }.map { entry ->
                        EpubArchiveEntry(entry.name, zip.getInputStream(entry).readBytes(), entry.compressedSize)
                    }.sortedBy(EpubArchiveEntry::path).toList()
                }
            } finally {
                file.delete()
            }
        }
    }

    private fun compare(book: SyntheticEpub, archive: ByteArray, split: Boolean) {
        val request = { EpubAcquisitionRequest(SyntheticEpub.baseTarget(), archive) }
        val referenceStore = InMemoryContentBlobStore()
        val streamedStore = InMemoryContentBlobStore()
        val reference = EpubAcquisitionService(referenceStore, inMemoryExtractor)
        val streamed = EpubAcquisitionService(streamedStore, BoundedEpubArchiveExtractor())
        val expected = if (split) reference.acquireSplit(request(), SyntheticEpub::splitTarget) else reference.acquire(request())
        val actual = if (split) streamed.acquireSplit(request(), SyntheticEpub::splitTarget) else streamed.acquire(request())

        assertEquals(expected.publicationDraft, actual.publicationDraft)
        assertEquals(expected.metadata, actual.metadata)
        assertEquals(expected.publishedBlobs.map { it.reference }, actual.publishedBlobs.map { it.reference })
        assertEquals(referenceStore.count, streamedStore.count)
        expected.publishedBlobs.forEach { receipt ->
            assertContentEquals(
                referenceStore.readBounded(receipt.reference, Long.MAX_VALUE.coerceAtMost(Int.MAX_VALUE.toLong())),
                streamedStore.readBounded(receipt.reference, Int.MAX_VALUE.toLong()),
                receipt.reference.blobId,
            )
        }
        assertTrue(expected.publishedBlobs.isNotEmpty())
    }

    private fun book(documents: Int, images: Int = 3) = SyntheticEpub(
        documents = documents,
        navLabels = (0 until documents step 2).associateWith { "Chapter ${it + 1}" },
        binaryFiles = (0 until images).associate { "Images/p$it.png" to ByteArray(20_000 + it * 777).also(Random(it.toLong())::nextBytes) },
        body = { index -> "<p>Document $index</p><p>${"text ".repeat(900 + index * 37)}</p>" },
    )

    @Test
    fun aDeflatedEpubImportsAsItDidWhenEveryEntryWasHeld() {
        val book = book(documents = 8)
        compare(book, archiveOf(book), split = false)
        compare(book, archiveOf(book), split = true)
    }

    @Test
    fun aStoredEpubWithDirectoryEntriesImportsTheSame() {
        val book = book(documents = 5)
        compare(book, archiveOf(book, deflate = false, directories = true), split = true)
    }

    @Test
    fun anEpubWithEmptyAndTinyEntriesImportsTheSame() {
        val book = SyntheticEpub(
            documents = 3,
            binaryFiles = mapOf("Images/empty.png" to ByteArray(0), "Images/one.png" to byteArrayOf(1)),
            extraFiles = mapOf("notes.txt" to ""),
        )
        compare(book, archiveOf(book), split = false)
    }
}
