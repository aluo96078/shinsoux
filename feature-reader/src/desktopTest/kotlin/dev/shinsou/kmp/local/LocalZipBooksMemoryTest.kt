package dev.shinsou.kmp.local

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.shinsou.kmp.content.ContentFoundationRuntime
import dev.shinsou.kmp.content.acquisition.BoundedEpubArchiveExtractor
import dev.shinsou.kmp.content.transaction.ContentSyncMode
import dev.shinsou.kmp.contract.ImportedDocument
import dev.shinsou.kmp.contract.LocalBatchImportLog
import dev.shinsou.kmp.contract.LocalWorkReporter
import dev.shinsou.kmp.contract.LocalWorkReporterContext
import dev.shinsou.kmp.data.ShinsouRepository
import dev.shinsou.kmp.files.DesktopAppFileSystem
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

/**
 * docs/architecture/0011 section 8: a ZIP of several large TXT files is unpacked and imported a book at a time without holding the archive or a
 * book in memory. The archive is a file made here (never an array), of `SHINSOU_PERF_ZIP_MIB` MiB of text per book (24 by default); run with
 * `SHINSOU_PERF_HEAP=128m` (the build passes it as `-Xmx`) to prove it in the memory of a phone.
 */
class LocalZipBooksMemoryTest {
    private companion object {
        /** What the books of a batch may have left held beyond the first: far under the text of one book (16 MiB for 24 MiB of CJK text). */
        const val RETAINED_PER_BATCH_MIB: Long = 10
    }

    private fun liveHeapMib(): Long = (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) / (1024 * 1024)

    private val bookMib: Int = System.getenv("SHINSOU_PERF_ZIP_MIB")?.toIntOrNull() ?: 24

    @Test
    fun aZipOfSeveralLargeTextsImportsAtASmallHeap() {
        val directory = Files.createTempDirectory("shinsou-zip-memory")
        val archive = directory.resolve("books.zip").toFile()
        writeArchive(archive, books = 3, bookMib = bookMib)
        val source = StressFileSource(archive)
        val driver = JdbcSqliteDriver("jdbc:sqlite:${directory.resolve("content.sqlite").toAbsolutePath()}")
        try {
            val foundation = ContentFoundationRuntime(
                driver,
                contentBlobDirectoryPath = directory.resolve("content-blobs").toString(),
                syncModeProvider = { ContentSyncMode.V2_ACTIVE },
            )
            val repository = ShinsouRepository()
            val manager = LocalContentManager(
                repository,
                DesktopAppFileSystem(directory.resolve("files")),
                contentFoundation = foundation,
                epubArchiveExtractor = BoundedEpubArchiveExtractor(),
                migrationStore = PerfMemoryStore(),
            )
            val log = LocalBatchImportLog()
            runBlocking { manager.importLocalBatch(listOf(ImportedDocument("large.zip", source)), log) }

            assertEquals(emptyList(), log.failed.map { it.name + ": " + it.error.message })
            assertEquals(3, log.imported.size)
            log.imported.forEach { book ->
                val chapters = repository.currentSnapshot.chapters.filter { it.mangaId == book.mangaId }.sortedBy { it.chapterNumber }
                assertTrue(chapters.size > 1, "${book.title}: ${chapters.size} chapters")
                listOf(chapters.first(), chapters[chapters.size / 2], chapters.last()).forEach { chapter ->
                    assertNotNull(runBlocking { manager.loadReaderChapter(book.mangaId, chapter.id) }.typedSession)
                }
            }
            assertEquals(emptyList(), directory.resolve("content-blobs/import-scratch").toFile().listFiles().orEmpty().toList())
            println("ZIPMEM maxHeap=${Runtime.getRuntime().maxMemory() / (1024 * 1024)}m zip=${archive.length() / (1024 * 1024)}MiB books=${log.imported.size}")
        } finally {
            driver.close()
            source.close()
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun severalLargeTextsPickedTogetherImportAtASmallHeap() {
        val directory = Files.createTempDirectory("shinsou-batch-memory")
        val sources = (1..3).map { book ->
            val file = directory.resolve("第${book}部.txt").toFile()
            file.outputStream().buffered().use { out -> writeText(out, book, bookMib) }
            StressFileSource(file)
        }
        val driver = JdbcSqliteDriver("jdbc:sqlite:${directory.resolve("content.sqlite").toAbsolutePath()}")
        try {
            val foundation = ContentFoundationRuntime(
                driver,
                contentBlobDirectoryPath = directory.resolve("content-blobs").toString(),
                syncModeProvider = { ContentSyncMode.V2_ACTIVE },
            )
            val manager = LocalContentManager(
                ShinsouRepository(),
                DesktopAppFileSystem(directory.resolve("files")),
                contentFoundation = foundation,
                epubArchiveExtractor = BoundedEpubArchiveExtractor(),
                migrationStore = PerfMemoryStore(),
            )
            val log = LocalBatchImportLog()
            // What is still held when a book begins, after the books before it are done and the heap is collected: it does not grow with them.
            val liveBeforeBook = mutableListOf<Long>()
            var lastIndex = 0
            val reporter = LocalWorkReporter { progress ->
                if (progress.batchIndex != lastIndex) {
                    lastIndex = progress.batchIndex
                    repeat(2) { System.gc() }
                    liveBeforeBook += liveHeapMib()
                }
            }
            runBlocking { withContext(LocalWorkReporterContext(reporter)) { manager.importLocalBatch(sources.mapIndexed { index, source -> ImportedDocument("第${index + 1}部.txt", source) }, log) } }
            assertEquals(emptyList(), log.failed.map { it.name + ": " + it.error.message })
            assertEquals(3, log.imported.size)
            // The decoded text of a book (some 16 MiB here) was once kept by the import that finished with it, until the next book was done too.
            assertEquals(3, liveBeforeBook.size)
            assertTrue(liveBeforeBook.drop(1).all { it - liveBeforeBook.first() < RETAINED_PER_BATCH_MIB }, "live heap before each book (MiB): $liveBeforeBook")
        } finally {
            driver.close()
            sources.forEach { it.close() }
            directory.toFile().deleteRecursively()
        }
    }

    /**
     * The pages of a comic ZIP are expanded from the archive one at a time, where they are hashed and where they are published: a comic of
     * more than the whole heap imports at `-Xmx128m` (before, the archive was read whole twice and every page held in memory).
     */
    @Test
    fun aComicArchiveLargerThanTheHeapImportsPageByPageAtASmallHeap() = comicLargerThanTheHeap("comic.zip", viaBatch = true)

    /** The same for a CBZ picked on its own (the single-file import, which a CBZ always took): it is read through its directory, not held whole. */
    @Test
    fun aCbzLargerThanTheHeapImportsPageByPageThroughTheSingleFileAndTheBatchImport() {
        comicLargerThanTheHeap("comic.cbz", viaBatch = false)
        comicLargerThanTheHeap("comic.cbz", viaBatch = true)
    }

    private fun comicLargerThanTheHeap(fileName: String, viaBatch: Boolean) {
        val directory = Files.createTempDirectory("shinsou-comic-memory")
        val archive = directory.resolve(fileName).toFile()
        val pages = 24
        val pageMib = 8
        ZipOutputStream(archive.outputStream().buffered()).use { zip ->
            zip.setLevel(0) // pictures do not compress; stored blocks keep the writing quick
            val random = Random(99)
            repeat(pages) { page ->
                zip.putNextEntry(ZipEntry("vol/${(page + 1).toString().padStart(3, '0')}.jpg"))
                val slice = ByteArray(1024 * 1024)
                repeat(pageMib) {
                    random.nextBytes(slice)
                    zip.write(slice)
                }
                zip.closeEntry()
            }
        }
        val source = StressFileSource(archive)
        val driver = JdbcSqliteDriver("jdbc:sqlite:${directory.resolve("content.sqlite").toAbsolutePath()}")
        try {
            val foundation = ContentFoundationRuntime(
                driver,
                contentBlobDirectoryPath = directory.resolve("content-blobs").toString(),
                syncModeProvider = { ContentSyncMode.V2_ACTIVE },
            )
            val repository = ShinsouRepository()
            val manager = LocalContentManager(
                repository,
                DesktopAppFileSystem(directory.resolve("files")),
                contentFoundation = foundation,
                epubArchiveExtractor = BoundedEpubArchiveExtractor(),
                migrationStore = PerfMemoryStore(),
            )
            val log = LocalBatchImportLog()
            val counts = if (viaBatch) {
                runBlocking { manager.importLocalBatch(listOf(ImportedDocument(fileName, source)), log) }
                assertEquals(emptyList(), log.failed.map { it.name + ": " + it.error.message })
                log.imported.map { it.pageCount }
            } else {
                runBlocking { manager.importLocalDocuments(listOf(ImportedDocument(fileName, source))) }.map { it.pageCount }
            }
            assertEquals(listOf(pages), counts)
            assertEquals(emptyList(), directory.resolve("content-blobs/import-scratch").toFile().listFiles().orEmpty().toList())
            println("COMICMEM maxHeap=${Runtime.getRuntime().maxMemory() / (1024 * 1024)}m archive=${archive.length() / (1024 * 1024)}MiB pages=$pages")
        } finally {
            driver.close()
            source.close()
            directory.toFile().deleteRecursively()
        }
    }

    private fun writeText(out: java.io.OutputStream, book: Int, bookMib: Int) {
        val random = Random(book + 7)
        var written = 0L
        var chapter = 0
        val limit = bookMib.toLong() * 1024 * 1024
        while (written < limit) {
            chapter += 1
            val text = buildString {
                append("第").append(chapter).append("章 標題").append(chapter).append("\n\n")
                repeat(12_000) { append((0x4E00 + random.nextInt(3000)).toChar()) }
                append("\n\n")
            }.encodeToByteArray()
            out.write(text)
            written += text.size
        }
    }

    /** A ZIP on disk of [books] TXT files of [bookMib] MiB each, written in slices; chapters of about 12,000 characters (a real novel: 19 MiB is some 600 chapters), text a deflater can only halve. */
    private fun writeArchive(target: File, books: Int, bookMib: Int) {
        ZipOutputStream(target.outputStream().buffered()).use { zip ->
            repeat(books) { book ->
                zip.putNextEntry(ZipEntry("卷${book + 1}/第${book + 1}部.txt"))
                writeText(zip, book + 1, bookMib)
                zip.closeEntry()
            }
        }
    }
}
