package dev.shinsou.kmp.local

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.shinsou.kmp.content.ContentFoundationRuntime
import dev.shinsou.kmp.content.acquisition.LargeTextRules
import dev.shinsou.kmp.content.acquisition.MAX_TEXT_SPLIT_CHAPTERS
import dev.shinsou.kmp.content.transaction.ContentSyncMode
import dev.shinsou.kmp.contract.ImportedDocument
import dev.shinsou.kmp.contract.ImportedDocumentSource
import dev.shinsou.kmp.data.ShinsouRepository
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * Stage S4 of docs/architecture/0011: a text of any size imports end to end in the memory of a phone, and any chapter of
 * it then opens. The texts are synthetic sources that exist only as a function of the offset ([SyntheticTextSource]).
 *
 * With `SHINSOU_PERF_LARGE=1` and `SHINSOU_PERF_HEAP=96m` (the build passes it as `-Xmx`) the texts are the acceptance
 * ones: a GBK text without headings of `SHINSOU_PERF_S4_GBK_MIB` MiB (2048 by default), and a UTF-8 text of
 * `SHINSOU_PERF_S4_UTF8_MIB` MiB (1536) with about 8,000 chapters; each must import through the app's own manager, with
 * the question about the split answered as the app answers it, and its first, a middle and its last chapter open.
 * Without them (every CI run) the texts are a few MiB and the limit the routing guards is lowered to one, so the same
 * path is run in a second.
 */
class LargeTextImportAcceptanceTest {
    private val large = System.getProperty("shinsou.perf.large") == "true" || System.getenv("SHINSOU_PERF_LARGE") == "1"
    private val gbkMib: Long = if (large) System.getenv("SHINSOU_PERF_S4_GBK_MIB")?.toLongOrNull() ?: 2048L else 6L
    private val utf8Mib: Long = if (large) System.getenv("SHINSOU_PERF_S4_UTF8_MIB")?.toLongOrNull() ?: 1536L else 6L

    private class Outcome(val chapters: Int, val millis: Long)

    @Test
    fun aGbkTextWithoutHeadingsImportsAndItsChaptersOpen() {
        val source = SyntheticTextSource(seed = 31, byteSize = gbkMib * MIB, encoding = SyntheticTextEncoding.GB18030, headingEvery = 0, crlf = true)
        val outcome = importAndOpen("GBK without headings, $gbkMib MiB", "novel.txt", source)
        // No headings: cut by size into at most 8,000 sections (a text of a few MiB into as many as its length allows).
        assertTrue(outcome.chapters in 2..MAX_TEXT_SPLIT_CHAPTERS, "${outcome.chapters} chapters")
    }

    @Test
    fun aUtf8TextOfEightThousandChaptersImportsAndItsChaptersOpen() {
        // A chapter heading every `headingEvery` records of 4 KiB: about 8,000 chapters of the whole text when it is a gigabyte and a half.
        val records = utf8Mib * MIB / RECORD_BYTES
        val headingEvery = (records / TARGET_CHAPTERS).toInt().coerceAtLeast(2)
        val source = SyntheticTextSource(seed = 32, byteSize = utf8Mib * MIB, encoding = SyntheticTextEncoding.UTF8, headingEvery = headingEvery)
        val outcome = importAndOpen("UTF-8 with headings, $utf8Mib MiB (heading every $headingEvery records)", "novel.txt", source)
        assertTrue(outcome.chapters >= source.chapterCount / 2, "${outcome.chapters} chapters of about ${source.chapterCount} headings")
        assertTrue(outcome.chapters <= MAX_TEXT_SPLIT_CHAPTERS)
    }

    private fun importAndOpen(scenario: String, name: String, source: ImportedDocumentSource): Outcome {
        val directory = Files.createTempDirectory("shinsou-large-s4")
        val driver = JdbcSqliteDriver("jdbc:sqlite:${directory.resolve("content.sqlite").toAbsolutePath()}")
        val report = PerfReport("S4 $scenario", REPORT_FILE)
        try {
            val foundation = ContentFoundationRuntime(
                driver,
                contentBlobDirectoryPath = directory.resolve("content-blobs").toString(),
                syncModeProvider = { ContentSyncMode.V2_ACTIVE },
            )
            val repository = ShinsouRepository()
            val manager = LocalContentManager(
                repository,
                PerfNoFiles(),
                contentFoundation = foundation,
                migrationStore = PerfMemoryStore(),
                legacyTextLimitBytes = if (large) dev.shinsou.kmp.content.acquisition.LEGACY_TEXT_LIMIT_BYTES else MIB,
            )
            report.note("max heap: ${Runtime.getRuntime().maxMemory() / MIB} MB; large=$large; text ${source.byteSize / MIB} MiB")
            System.gc()
            report.resetPeak()
            val started = System.nanoTime()
            val result = runBlocking {
                manager.importLocalDocuments(
                    listOf(ImportedDocument(name, source)),
                    // The app asks how to cut the text and takes the detected cut.
                    chooseTextSplit = { question -> TextSplitEditor(question).view().plan().toLocalTextSplitChoice() },
                ).single()
            }
            val importMillis = (System.nanoTime() - started) / 1_000_000
            report.record("import (passes 1 to 4 and the commit)", importMillis)
            report.note("import peak sampled heap: ${report.peakUsedBytes / MIB} MB")

            val chapters = repository.currentSnapshot.chapters.filter { it.mangaId == result.mangaId }.sortedBy { it.url }
            report.note("chapters in the library: ${chapters.size}; blobs: ${foundation.blobStore.count}; blob directory ${sizeOf(directory.resolve("content-blobs")) / MIB} MB")
            assertTrue(chapters.size >= 2)
            assertEquals(chapters.size, foundation.blobStore.count, "one blob per chapter")
            assertEquals(0, foundation.blobStore.pendingReceiptCount)
            assertEquals(0, directory.resolve("content-blobs/import-scratch").toFile().list()?.size ?: 0, "the scratch files are gone")

            // Open the first, a middle and the last chapter with the heap of the import, nothing else held.
            val controller = LocalTypedContentController(foundation, epubArchiveExtractor = null, nowEpochMillis = { 1 })
            val urls = foundation.publications.allOutlines().single().let { outline ->
                outline.acquisitions.single().orderedUnits().map { unit ->
                    TypedLocalChapterReference(outline.key, outline.acquisitions.single().id, unit.key).encode()
                }
            }
            assertEquals(chapters.size, urls.size)
            report.resetPeak()
            val opened = report.step("open first, middle and last chapter") {
                listOf(0, urls.size / 2, urls.size - 1).map { index ->
                    val session = assertNotNull(controller.load(urls[index]), "chapter $index opens")
                    assertTrue(session.canonicalText.orEmpty().isNotEmpty())
                    session.canonicalText.orEmpty().length
                }
            }
            report.note("chapter sizes (chars) of the three opened: $opened; open peak sampled heap: ${report.peakUsedBytes / MIB} MB")
            assertTrue(opened.all { it <= LargeTextRules.MAX_CHAPTER_UTF8_BYTES })
            return Outcome(chapters.size, importMillis)
        } finally {
            report.finish()
            driver.close()
            directory.toFile().deleteRecursively()
        }
    }

    private fun sizeOf(path: Path): Long = if (!Files.exists(path)) 0 else Files.walk(path).use { stream ->
        stream.filter { Files.isRegularFile(it) }.mapToLong { Files.size(it) }.sum()
    }

    private companion object {
        const val MIB = 1024L * 1024L
        const val RECORD_BYTES = 4096L
        const val TARGET_CHAPTERS = 8_000L
        const val REPORT_FILE = "0011-perf.txt"
    }
}
