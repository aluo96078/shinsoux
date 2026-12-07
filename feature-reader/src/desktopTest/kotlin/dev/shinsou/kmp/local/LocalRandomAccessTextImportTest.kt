package dev.shinsou.kmp.local

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.shinsou.kmp.content.ContentFoundationRuntime
import dev.shinsou.kmp.content.transaction.ContentSyncMode
import dev.shinsou.kmp.contract.ImportedDocument
import dev.shinsou.kmp.contract.ImportedDocumentSource
import dev.shinsou.kmp.data.ShinsouRepository
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/**
 * Stage S1 of docs/architecture/0011: a TXT is picked like an EPUB, as a random-access source that is
 * read in chunks, and is the same book it was when the picker read it into memory.
 */
class LocalRandomAccessTextImportTest {
    private val text = buildString {
        repeat(60) { chapter ->
            append("第").append(chapter + 1).append("章 標題").append(chapter + 1).append('\n')
            repeat(40) { line -> append("內文 ").append(chapter + 1).append('-').append(line).append(" 的一是不了人我在有他這\n") }
        }
    }.encodeToByteArray()

    /** A source over [bytes] that records what is asked of it. */
    private class CountingSource(private val bytes: ByteArray) : ImportedDocumentSource {
        override val byteSize: Long get() = bytes.size.toLong()
        val covered = BooleanArray(bytes.size)
        var largestRead = 0
        val closed = AtomicBoolean(false)

        override fun read(offset: Long, byteCount: Int): ByteArray {
            largestRead = maxOf(largestRead, byteCount)
            for (index in offset.toInt() until offset.toInt() + byteCount) covered[index] = true
            return bytes.copyOfRange(offset.toInt(), offset.toInt() + byteCount)
        }

        override fun close() {
            closed.set(true)
        }
    }

    private suspend fun <T> withManager(block: suspend (LocalContentManager, ContentFoundationRuntime) -> T): T {
        val database = Files.createTempFile("shinsou-random-access-txt", ".sqlite")
        val driver = JdbcSqliteDriver("jdbc:sqlite:${database.toAbsolutePath()}")
        try {
            val foundation = ContentFoundationRuntime(driver, syncModeProvider = { ContentSyncMode.V2_ACTIVE })
            val manager = LocalContentManager(
                ShinsouRepository(),
                PerfNoFiles(),
                contentFoundation = foundation,
                migrationStore = PerfMemoryStore(),
            )
            return block(manager, foundation)
        } finally {
            driver.close()
            Files.deleteIfExists(database)
        }
    }

    @Test
    fun theLocalLimitsPickATextWithRandomAccessAndRaiseOnlyItsCap() {
        val limits = LOCAL_IMPORTED_DOCUMENT_LIMITS
        assertTrue(limits.prefersRandomAccess("story.txt"))
        assertTrue(limits.prefersRandomAccess("Story.TXT"))
        assertTrue(limits.prefersRandomAccess("book.epub"))
        assertFalse(limits.prefersRandomAccess("page.jpg"))
        // A CBZ and a ZIP are read through their central directory, a page at a time (docs/architecture/0011 section 8.2), and keep the 512 MiB limit a CBZ had.
        assertTrue(limits.prefersRandomAccess("volume.cbz"))
        assertEquals(LOCAL_IMPORT_MAX_BYTES, limits.maxBytesFor("volume.cbz"))
        // S2 raises the cap of a TXT, which is no longer read into memory; the others are what they were.
        assertEquals(LOCAL_TEXT_MAX_BYTES, limits.maxBytesFor("story.txt"))
        assertEquals(LOCAL_EPUB_MAX_BYTES, limits.maxBytesFor("book.epub"))
        assertEquals(LOCAL_PAGE_MAX_BYTES, limits.maxBytesFor("page.jpg"))
    }

    @Test
    fun aTextIsReadFromItsSourceInChunksAndClosedAfterwards() = runTest {
        withManager { manager, foundation ->
            val source = CountingSource(text)
            manager.importLocalDocuments(listOf(ImportedDocument("story.txt", source))).single()

            assertTrue(source.covered.all { it }, "every byte of the file was read")
            assertTrue(source.largestRead <= 1024 * 1024, "no read asked for the whole file at once: ${source.largestRead}")
            assertTrue(source.closed.get(), "the import closes what it was given")
            assertEquals(1, foundation.publications.all().size)
        }
    }

    @Test
    fun aTextFromASourceIsTheSameBookAsTheSameBytesInMemory() = runTest {
        withManager { manager, foundation ->
            val fromSource = manager.importLocalDocuments(listOf(ImportedDocument("story.txt", CountingSource(text)))).single()
            val publication = foundation.publications.all().single()

            val fromBytes = manager.importLocalDocuments(listOf(ImportedDocument("story.txt", text))).single()

            assertEquals(publication, foundation.publications.all().single(), "the same file is the same publication")
            assertEquals(fromSource.mangaId, fromBytes.mangaId)
        }
    }
}
