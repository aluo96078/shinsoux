package dev.shinsou.kmp.local

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.shinsou.kmp.content.ContentFoundationRuntime
import dev.shinsou.kmp.content.acquisition.BoundedEpubArchiveExtractor
import dev.shinsou.kmp.content.acquisition.LEGACY_EPUB_BODY_BYTES
import dev.shinsou.kmp.content.acquisition.LargeTextRules
import dev.shinsou.kmp.content.acquisition.isLargeTextPlanVersion
import dev.shinsou.kmp.content.transaction.ContentSyncMode
import dev.shinsou.kmp.contract.ImportedDocument
import dev.shinsou.kmp.contract.LocalTextSplitChoice
import dev.shinsou.kmp.data.ShinsouRepository
import dev.shinsou.kmp.domain.content.RichObjectKind
import dev.shinsou.kmp.domain.content.RichWritingMode
import dev.shinsou.kmp.domain.model.AcquisitionOrigin
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * Stage S7 and the EPUB part of stage S5b of docs/architecture/0011: an EPUB larger than a phone's memory imports as rich text,
 * chapter by chapter, and its chapters open; a large EPUB of the library is converted to rich text and taken back to its layout.
 * The books are [SyntheticEpubSource]s, which exist only as a function of the offset: a chapter of text and a picture each.
 *
 * With `SHINSOU_PERF_LARGE=1` and `SHINSOU_PERF_HEAP=128m` (the build passes it as `-Xmx`) the books are `SHINSOU_PERF_S7_CHAPTERS`
 * chapters (460 by default) of `SHINSOU_PERF_S7_IMAGE_KIB` KiB pictures (2,400 by default): over a gibibyte; one written
 * horizontally, one vertically. Without them (every CI run) they are a dozen chapters of a few hundred KiB and what an EPUB may be to
 * be read in memory is lowered to 1 MiB, so the same path runs in a second.
 */
class LargeRichEpubAcceptanceTest {
    private val large = System.getProperty("shinsou.perf.large") == "true" || System.getenv("SHINSOU_PERF_LARGE") == "1"
    private val chapterCount: Int = if (large) System.getenv("SHINSOU_PERF_S7_CHAPTERS")?.toIntOrNull() ?: 460 else 12
    private val imageBytes: Int = if (large) (System.getenv("SHINSOU_PERF_S7_IMAGE_KIB")?.toIntOrNull() ?: 2_400) * 1024 else 200_000
    private val textBytes: Int = if (large) 60_000 else 30_000

    private fun book(vertical: Boolean) = SyntheticEpubSource(
        textDocuments = chapterCount,
        textBytesPerDocument = textBytes,
        images = chapterCount,
        imageBytes = imageBytes,
        seed = if (vertical) 72 else 71,
        vertical = vertical,
    )

    private class Env(val directory: Path, val foundation: ContentFoundationRuntime, val repository: ShinsouRepository, val manager: LocalContentManager)

    private fun withEnv(label: String, block: (Env, PerfReport) -> Unit) {
        val directory = Files.createTempDirectory("shinsou-large-s7")
        val driver = JdbcSqliteDriver("jdbc:sqlite:${directory.resolve("content.sqlite").toAbsolutePath()}")
        val report = PerfReport("S7 $label", REPORT_FILE)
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
                legacyEpubBytes = if (large) LEGACY_EPUB_BODY_BYTES else MIB,
            )
            report.note("max heap: ${Runtime.getRuntime().maxMemory() / MIB} MB; large=$large; chapters $chapterCount, pictures ${imageBytes / 1024} KiB")
            block(Env(directory, foundation, repository, manager), report)
        } finally {
            report.finish()
            driver.close()
            directory.toFile().deleteRecursively()
        }
    }

    private val acceptDefault: suspend (dev.shinsou.kmp.contract.LocalTextSplitQuestion) -> LocalTextSplitChoice? =
        { question -> TextSplitEditor(question).view().plan().toLocalTextSplitChoice() }

    @Test
    fun aLargeHorizontalBookImportsAsRichTextAndItsChaptersOpen() = withEnv("horizontal rich EPUB import") { env, report ->
        importAndOpen(env, report, book(vertical = false), RichWritingMode.HORIZONTAL)
    }

    @Test
    fun aLargeVerticalBookImportsAsRichTextAndItsChaptersOpen() = withEnv("vertical rich EPUB import") { env, report ->
        importAndOpen(env, report, book(vertical = true), RichWritingMode.VERTICAL_RL)
    }

    private fun importAndOpen(env: Env, report: PerfReport, source: SyntheticEpubSource, mode: RichWritingMode) {
        report.note("archive ${source.byteSize / MIB} MiB")
        System.gc()
        report.resetPeak()
        val started = System.nanoTime()
        val result = runBlocking {
            env.manager.importLocalDocuments(listOf(ImportedDocument("big.epub", source)), chooseTextSplit = acceptDefault).single()
        }
        report.record("import as rich text (probe, passes, publish, commit)", (System.nanoTime() - started) / 1_000_000)
        report.note("import peak sampled heap: ${report.peakUsedBytes / MIB} MB")
        val outline = env.foundation.publications.allOutlines().single()
        val acquisition = outline.acquisitions.single()
        assertEquals(AcquisitionOrigin.LocalText, acquisition.origin)
        val plan = dev.shinsou.kmp.content.acquisition.TextSplitPlan.fromCanonicalJson(assertNotNull(acquisition.splitPlanJson))
        assertTrue(isLargeTextPlanVersion(plan.detectorVersion), "cut by the large-text rules")
        val chapters = env.repository.currentSnapshot.chapters.filter { it.mangaId == result.mangaId }.sortedBy { it.chapterNumber }
        report.note("chapters: ${chapters.size}; blobs: ${env.foundation.blobStore.count}; blob directory ${sizeOf(env.directory.resolve("content-blobs")) / MIB} MB")
        assertEquals(chapterCount, chapters.size, "a chapter for each document of the navigation")
        assertEquals(0, env.foundation.blobStore.pendingReceiptCount)
        assertEquals(0, env.directory.resolve("content-blobs/import-scratch").toFile().list()?.size ?: 0, "the files of the book are gone")

        // The first, a middle and the last chapter open with their layout and their picture.
        val controller = LocalTypedContentController(env.foundation, epubArchiveExtractor = null, nowEpochMillis = { 1 })
        report.resetPeak()
        val opened = report.step("open first, middle and last chapter") {
            listOf(0, chapters.size / 2, chapters.size - 1).map { index ->
                val session = assertNotNull(controller.load(chapters[index].url), "chapter $index opens")
                val layout = assertNotNull(session.richLayout, "chapter $index has its layout")
                assertEquals(mode, layout.writingMode)
                assertTrue(layout.objects.any { it.kind == RichObjectKind.IMAGE }, "chapter $index shows its picture")
                assertTrue(session.canonicalText.orEmpty().length <= LargeTextRules.MAX_CHAPTER_UTF8_BYTES)
                session.canonicalText.orEmpty().length
            }
        }
        report.note("chapter sizes (chars): $opened; open peak sampled heap: ${report.peakUsedBytes / MIB} MB")
    }

    @Test
    fun aLargeEpubOfTheLibraryIsConvertedToRichTextAndTakenBackToItsLayout() = withEnv("rich EPUB conversion and revert") { env, report ->
        val source = book(vertical = false)
        report.note("archive ${source.byteSize / MIB} MiB")
        val epub = runBlocking {
            env.manager.importLocalDocuments(listOf(ImportedDocument("big.epub", source)), chooseTextSplit = { LocalTextSplitChoice(planJson = "", keepEpubLayout = true) }).single()
        }
        assertEquals(AcquisitionOrigin.LocalEpub, env.foundation.publications.all().single().acquisitions.single().origin)
        System.gc()
        report.resetPeak()
        val question = report.step("question for reading the EPUB as rich text") { runBlocking { assertNotNull(env.manager.localEpubTextSplitQuestion(epub.mangaId)) } }
        report.note("question peak sampled heap: ${report.peakUsedBytes / MIB} MB; ${question.detected.size} chapters offered")
        assertTrue(isLargeTextPlanVersion(question.detectorVersion))

        report.resetPeak()
        val rich = report.step("convert the EPUB to rich text") {
            runBlocking { assertNotNull(env.manager.convertLocalEpubToText(epub.mangaId, acceptDefault(question)!!)) }
        }
        report.note("conversion peak sampled heap: ${report.peakUsedBytes / MIB} MB; ${rich.chapterCount} chapters, blob directory ${sizeOf(env.directory.resolve("content-blobs")) / MIB} MB")
        assertEquals(chapterCount, rich.chapterCount)
        assertEquals(0, env.directory.resolve("content-blobs/import-scratch").toFile().list()?.size ?: 0, "the files of the book are gone")

        report.resetPeak()
        val back = report.step("take the rich text back to the EPUB") { runBlocking { assertNotNull(env.manager.revertLocalRichToEpub(rich.mangaId)) } }
        report.note("revert peak sampled heap: ${report.peakUsedBytes / MIB} MB")
        assertEquals(epub.mangaId, back.mangaId)
        assertEquals(0, env.directory.resolve("content-blobs/import-scratch").toFile().list()?.size ?: 0, "the files of the text are gone")
    }

    private fun sizeOf(path: Path): Long = if (!Files.exists(path)) 0 else Files.walk(path).use { stream ->
        stream.filter { Files.isRegularFile(it) }.mapToLong { Files.size(it) }.sum()
    }

    private companion object {
        const val MIB = 1024L * 1024L
        const val REPORT_FILE = "0011-perf.txt"
    }
}
