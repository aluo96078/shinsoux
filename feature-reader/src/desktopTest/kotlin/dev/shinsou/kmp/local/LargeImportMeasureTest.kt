package dev.shinsou.kmp.local

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.shinsou.kmp.content.ContentFoundationRuntime
import dev.shinsou.kmp.content.acquisition.BoundedEpubArchiveExtractor
import dev.shinsou.kmp.content.transaction.ContentSyncMode
import dev.shinsou.kmp.contract.ImportedDocument
import dev.shinsou.kmp.contract.ImportedDocumentSource
import dev.shinsou.kmp.data.ShinsouRepository
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * Stage S0 of docs/architecture/0011: the peak heap of an import of the largest TXT and EPUB the app takes today.
 *
 * The documents are synthetic sources ([SyntheticTextSource], [SyntheticEpubSource]) that exist only as a function of the
 * offset, so the size of the file costs the test nothing but the import's own memory. By default the documents are
 * small (a 2 MiB text, a book of about 8 MiB), which keeps the harness itself tested in CI. The large-import tag is
 * `SHINSOU_PERF_LARGE=1` (or `-Dshinsou.perf.large=true`): the documents are then of the size of the current limits
 * (`SHINSOU_PERF_LARGE_MIB`, 64 by default), and the heap is the test JVM's: `SHINSOU_PERF_HEAP=256m` is a phone's
 * (the build passes it as `-Xmx`); `SHINSOU_PERF_LARGE_TEXT_PERCENT` is the share of the book that is text; the import answers the split question as the app does unless `SHINSOU_PERF_LARGE_ASK=0`; `SHINSOU_PERF_LARGE_ENCODING` (`UTF8`, `GB18030`, `BIG5`) is the text's. Every run prints its outcome and sampled heap peak (which counts garbage not yet
 * collected, so it is an upper bound) and appends them to `build/reports/0011-perf.txt`.
 *
 * Whether the import succeeds is a measurement, not an assertion, until a stage claims it:
 * `SHINSOU_PERF_LARGE_EXPECT=success` makes a failed import fail the test. The later stages' acceptance tests
 * (a 2 GB text in `-Xmx96m`, a 3 GB book in `-Xmx128m`) are built on these sources and set that variable.
 */
class LargeImportMeasureTest {
    private val large = System.getProperty("shinsou.perf.large") == "true" || System.getenv("SHINSOU_PERF_LARGE") == "1"
    private val mib: Long = if (large) (System.getenv("SHINSOU_PERF_LARGE_MIB")?.toLongOrNull() ?: 64L) else 2L
    private val encoding = System.getenv("SHINSOU_PERF_LARGE_ENCODING")?.let { SyntheticTextEncoding.valueOf(it) } ?: SyntheticTextEncoding.UTF8
    /** The share of the book's bytes that is text (the rest is pictures): `SHINSOU_PERF_LARGE_TEXT_PERCENT`. */
    private val textPercent = System.getenv("SHINSOU_PERF_LARGE_TEXT_PERCENT")?.toIntOrNull()?.coerceIn(1, 95) ?: 40

    /** The app asks which chapters to cut (the preview of 0009) and takes the default; `SHINSOU_PERF_LARGE_ASK=0` imports without asking. */
    private val ask = System.getenv("SHINSOU_PERF_LARGE_ASK") != "0"
    private val expectSuccess = System.getenv("SHINSOU_PERF_LARGE_EXPECT") == "success"

    private class Outcome(val succeeded: Boolean, val description: String)

    @Test
    fun theLargestTextTheAppTakesTodayImports() {
        // A TXT of exactly the limit (the cap is inclusive); a chapter heading every 32 KiB.
        val source = SyntheticTextSource(seed = 11, byteSize = mib * MIB, encoding = encoding, headingEvery = 8)
        val report = PerfReport("TXT $mib MiB, $encoding, ${source.chapterCount} chapters", REPORT_FILE)
        report.note("max heap: ${Runtime.getRuntime().maxMemory() / MIB} MB; large=$large; asks for the split: $ask")
        val outcome = measureImport(report, "story.txt", source) { repository, imported ->
            "chapters in the library: ${repository.currentSnapshot.chapters.count { it.mangaId == imported }}"
        }
        report.finish()
        if (expectSuccess) assertTrue(outcome.succeeded, outcome.description)
    }

    @Test
    fun theLargestBookTheAppTakesTodayImports() {
        val textBytesPerDocument = if (large) 160 * 1024 else 20 * 1024
        val imageBytes = if (large) 1024 * 1024 else 100 * 1024
        // By default about 40% of the archive is text, the rest pictures (which do not compress and are only published).
        val documents = (mib * MIB * textPercent / 100 / textBytesPerDocument).toInt().coerceAtLeast(8)
        val images = ((mib * MIB - documents.toLong() * textBytesPerDocument - 64 * 1024) / imageBytes).toInt().coerceAtLeast(2)
        val source = SyntheticEpubSource(documents, textBytesPerDocument, images, imageBytes, seed = 12)
        val report = PerfReport("EPUB ${source.byteSize / MIB} MiB archive, $documents text documents, $images pictures", REPORT_FILE)
        report.note("max heap: ${Runtime.getRuntime().maxMemory() / MIB} MB; large=$large; archive bytes: ${source.byteSize}; asks for the split: $ask; text share: $textPercent%")
        val outcome = measureImport(report, "novel.epub", source) { repository, imported ->
            "chapters in the library: ${repository.currentSnapshot.chapters.count { it.mangaId == imported }}"
        }
        report.finish()
        if (expectSuccess) assertTrue(outcome.succeeded, outcome.description)
    }

    /** Imports [source] as [name] into a fresh store with a blob directory (as the app has), and notes what it cost. */
    private fun measureImport(
        report: PerfReport,
        name: String,
        source: ImportedDocumentSource,
        describe: (ShinsouRepository, Long) -> String,
    ): Outcome {
        val directory = Files.createTempDirectory("shinsou-large-import")
        val database = directory.resolve("content.sqlite")
        val driver = JdbcSqliteDriver("jdbc:sqlite:${database.toAbsolutePath()}")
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
                epubArchiveExtractor = BoundedEpubArchiveExtractor(),
                migrationStore = PerfMemoryStore(),
            )
            System.gc()
            report.resetPeak()
            val started = System.nanoTime()
            val result = try {
                runBlocking {
                    manager.importLocalDocuments(
                        listOf(ImportedDocument(name, source)),
                        chooseTextSplit = if (ask) { question -> TextSplitEditor(question).view().plan().toLocalTextSplitChoice() } else null,
                    ).single()
                }
            } catch (failure: Throwable) {
                // An OutOfMemoryError is the measurement here; anything else is too, and is named.
                report.record("import FAILED (${failure::class.simpleName})", (System.nanoTime() - started) / 1_000_000)
                report.note("failure: ${failure::class.qualifiedName}: ${failure.message?.take(200)}")
                return Outcome(false, "the import failed with ${failure::class.simpleName}")
            }
            report.record("import", (System.nanoTime() - started) / 1_000_000)
            val text = describe(repository, result.mangaId)
            report.note(text)
            report.note("blob count: ${foundation.blobStore.count}; blob directory: ${sizeOf(directory.resolve("content-blobs")) / MIB} MB")
            return Outcome(true, text)
        } finally {
            driver.close()
            directory.toFile().deleteRecursively()
        }
    }

    private fun sizeOf(path: Path): Long = if (!Files.exists(path)) 0 else Files.walk(path).use { stream ->
        stream.filter { Files.isRegularFile(it) }.mapToLong { Files.size(it) }.sum()
    }

    @Test
    fun theHarnessSeesAnImportThatFitsItsHeap() {
        // The assertion of the harness itself: with the default (small) documents an import succeeds and is measured.
        if (large) return
        val source = SyntheticTextSource(seed = 1, byteSize = 512 * 1024, headingEvery = 4)
        val report = PerfReport("harness check", REPORT_FILE)
        val outcome = measureImport(report, "check.txt", source) { repository, imported ->
            val chapters = repository.currentSnapshot.chapters.count { it.mangaId == imported }
            assertEquals(source.chapterCount.coerceAtLeast(1), chapters.coerceAtLeast(1))
            "chapters: $chapters"
        }
        report.finish()
        assertTrue(outcome.succeeded, outcome.description)
    }

    private companion object {
        const val MIB = 1024L * 1024L
        const val REPORT_FILE = "0011-perf.txt"
    }
}
