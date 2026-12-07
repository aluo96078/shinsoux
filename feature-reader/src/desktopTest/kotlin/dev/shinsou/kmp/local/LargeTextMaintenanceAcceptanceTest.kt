package dev.shinsou.kmp.local

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.shinsou.kmp.content.ContentFoundationRuntime
import dev.shinsou.kmp.content.acquisition.LEGACY_TEXT_LIMIT_BYTES
import dev.shinsou.kmp.content.acquisition.LargeTextRules
import dev.shinsou.kmp.content.transaction.ContentSyncMode
import dev.shinsou.kmp.contract.ImportedDocument
import dev.shinsou.kmp.contract.ImportedDocumentSource
import dev.shinsou.kmp.crypto.Sha256
import dev.shinsou.kmp.data.ShinsouRepository
import dev.shinsou.kmp.domain.model.PublicationKey
import java.nio.file.Files
import java.nio.file.Path
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * Stages S5 and S5b (TXT) of docs/architecture/0011 at the scale of the acceptance, in the memory of a phone.
 *
 * With `SHINSOU_PERF_LARGE=1` the texts are large; without it (every CI run) they are a few MiB and the limit that routes a text to
 * the large import is lowered to one, so the same paths run in seconds.
 *
 * - The re-split ([aLargeTextIsCutAgainInTheMemoryOfAPhone]): a UTF-8 text of `SHINSOU_PERF_S5B_UTF8_MIB` MiB (1536 by default) is
 *   imported, read in, cut by size and replaced by the new cut with the heap `SHINSOU_PERF_HEAP=96m`.
 * - Opening a chapter ([aChapterOfAHugeBookOpensInSixtyFourMebibytes]): with `SHINSOU_PERF_KEEP_DIR` set the book of
 *   `SHINSOU_PERF_S5_GBK_MIB` MiB (3072) is imported into that directory by one run (`SHINSOU_PERF_HEAP=96m`) and its chapters are
 *   opened by the next (`SHINSOU_PERF_HEAP=64m`), which finds the directory made.
 */
class LargeTextMaintenanceAcceptanceTest {
    private val large = System.getProperty("shinsou.perf.large") == "true" || System.getenv("SHINSOU_PERF_LARGE") == "1"
    private val utf8Mib: Long = if (large) System.getenv("SHINSOU_PERF_S5B_UTF8_MIB")?.toLongOrNull() ?: 1536L else 6L
    private val gbkMib: Long = if (large) System.getenv("SHINSOU_PERF_S5_GBK_MIB")?.toLongOrNull() ?: 3072L else 6L
    private val keepDirectory: Path? = System.getenv("SHINSOU_PERF_KEEP_DIR")?.takeIf { large && it.isNotBlank() }?.let { Path.of(it) }

    private class Library(val directory: Path, val driver: JdbcSqliteDriver) {
        val foundation = ContentFoundationRuntime(
            driver,
            contentBlobDirectoryPath = directory.resolve("content-blobs").toString(),
            syncModeProvider = { ContentSyncMode.V2_ACTIVE },
        )
        val repository = ShinsouRepository()
    }

    private fun library(directory: Path): Library =
        Library(directory, JdbcSqliteDriver("jdbc:sqlite:${directory.resolve("content.sqlite").toAbsolutePath()}"))

    private fun Library.manager(): LocalContentManager = LocalContentManager(
        repository,
        PerfNoFiles(),
        contentFoundation = foundation,
        migrationStore = PerfMemoryStore(),
        now = { 1_700_000_000_000L },
        legacyTextLimitBytes = if (large) LEGACY_TEXT_LIMIT_BYTES else MIB,
    )

    private fun Library.controller() = LocalTypedContentController(foundation, null, { 1 })

    private fun Library.chapterUrls(): List<String> = foundation.publications.allOutlines().maxByOrNull { it.title.length }!!.let { outline ->
        outline.acquisitions.single().orderedUnits().map { unit -> TypedLocalChapterReference(outline.key, outline.acquisitions.single().id, unit.key).encode() }
    }

    private fun sha256Of(source: ImportedDocumentSource): String {
        val hash = Sha256.Incremental()
        var offset = 0L
        while (offset < source.byteSize) {
            val count = minOf(1024L * 1024, source.byteSize - offset).toInt()
            hash.update(source.read(offset, count))
            offset += count
        }
        return hash.finish().joinToString("") { it.toUByte().toString(16).padStart(2, '0') }
    }

    @Test
    fun aLargeTextIsCutAgainInTheMemoryOfAPhone() {
        val records = utf8Mib * MIB / RECORD_BYTES
        val headingEvery = (records / TARGET_CHAPTERS).toInt().coerceAtLeast(2)
        val source = SyntheticTextSource(seed = 41, byteSize = utf8Mib * MIB, encoding = SyntheticTextEncoding.UTF8, headingEvery = headingEvery)
        val directory = Files.createTempDirectory("shinsou-large-s5b")
        val report = PerfReport("S5b TXT re-split: UTF-8, $utf8Mib MiB (heading every $headingEvery records)", REPORT_FILE)
        val lib = library(directory)
        try {
            val manager = lib.manager()
            report.note("max heap: ${Runtime.getRuntime().maxMemory() / MIB} MB; large=$large; text ${source.byteSize / MIB} MiB")
            val expectedDigest = report.step("digest of the file") { sha256Of(source) }
            val imported = report.step("import") {
                runBlocking {
                    manager.importLocalDocuments(
                        listOf(ImportedDocument("novel.txt", source)),
                        chooseTextSplit = { question -> TextSplitEditor(question).view().plan().toLocalTextSplitChoice() },
                    ).single()
                }
            }
            val oldRows = lib.repository.currentSnapshot.chapters.filter { it.mangaId == imported.mangaId }.sortedBy { it.chapterNumber }
            report.note("imported: ${oldRows.size} chapters")
            val oldKey = assertNotNull(TypedLocalChapterReference.parse(oldRows.first().url)).publicationKey

            // Reading state to carry over: the reader is in a middle chapter, and the first chapters are read.
            val middle = oldRows.size / 2
            val controller = lib.controller()
            val oldUnitTexts = { index: Int -> oldChapterText(lib, oldRows[index].url) }
            val middleText = oldUnitTexts(middle)
            val offsetInMiddle = middleText.length / 3
            val (scope, representation) = assertNotNull(controller.storedTexts.unitOf(oldRows[middle].url))
            val locator = dev.shinsou.kmp.domain.content.PlainTextNavigation(scope, representation, middleText).locatorForOffset(offsetInMiddle)
            runBlocking {
                lib.repository.markChapterProgress(oldRows[middle].id, 3, false, 5_000, 100, locator, null)
                oldRows.take(middle / 2).forEach { lib.repository.patchChapter(it.id, dev.shinsou.kmp.domain.model.ChapterPatch(read = true)) }
            }
            val absoluteOld = representationStart(lib, oldRows, middle) + offsetInMiddle

            System.gc()
            report.resetPeak()
            val question = report.step("question (the text read back, outline of the large rules)") {
                runBlocking { assertNotNull(manager.localTextSplitQuestion(imported.mangaId)) }
            }
            report.note("question peak sampled heap: ${report.peakUsedBytes / MIB} MB; ${question.detected.size} chapters, size splits ${question.sizeSplits.map { it.sectionChars to it.starts.size }}")
            // Stage S8: the question keeps the text it read for the answer; SHINSOU_PERF_NO_SPLIT_REUSE=1 gives it up, to measure what that saves.
            if (System.getenv("SHINSOU_PERF_NO_SPLIT_REUSE") == "1") runBlocking { manager.discardSplitQuestion(imported.mangaId) }
            val size = question.sizeSplits[1]
            val plan = TextSplitEditor(question).view(TextSplitEdits(mode = TextSplitMode.BySize(size.sectionChars))).plan()
            assertTrue(plan.chapters.size >= 2)

            System.gc()
            report.resetPeak()
            val result = report.step("re-split") {
                runBlocking { assertNotNull(manager.resplitLocalText(imported.mangaId, plan.toLocalTextSplitChoice())) }
            }
            report.note("re-split peak sampled heap: ${report.peakUsedBytes / MIB} MB; ${result.chapterCount} chapters; progress mapped ${result.progressMapped}; read ${result.chaptersMarkedRead}")
            assertTrue(result.changed)
            assertTrue(result.chapterCount >= 2)
            assertEquals(1, result.progressMapped)
            assertEquals(0, directory.resolve("content-blobs/import-scratch").toFile().list()?.size ?: 0, "the scratch files are gone")
            assertTrue(!assertNotNull(lib.repository.manga(imported.mangaId)).favorite, "the old title left the library")

            // The new book is the same text: its digest (streamed again) is the file's, and the position is where it was.
            val newRows = lib.repository.currentSnapshot.chapters.filter { it.mangaId == result.mangaId }.sortedBy { it.chapterNumber }
            val newKey = assertNotNull(TypedLocalChapterReference.parse(newRows.first().url)).publicationKey
            assertNotEquals(oldKey, newKey)
            val digest = report.step("digest of the new book, streamed from its chapters") {
                assertNotNull(controller.storedTexts.read(newKey)).use { it.canonicalSha256Hex }
            }
            assertEquals(expectedDigest, digest)
            val positioned = lib.repository.currentSnapshot.histories.single { history -> newRows.any { it.id == history.chapterId } }
            val positionedIndex = newRows.indexOfFirst { it.id == positioned.chapterId }
            val newStart = newRows.take(positionedIndex).sumOf { row -> oldChapterText(lib, row.url).length }
            assertEquals(absoluteOld, newStart + (positioned.lastLocator as dev.shinsou.kmp.domain.model.ReadingLocator.Text).offset)
            report.note("final peak sampled heap: ${report.peakUsedBytes / MIB} MB")
        } finally {
            report.finish()
            lib.driver.close()
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun aChapterOfAHugeBookOpensInSixtyFourMebibytes() {
        val keep = keepDirectory
        val directory = keep ?: Files.createTempDirectory("shinsou-large-s5")
        val made = Files.exists(directory.resolve("content.sqlite"))
        Files.createDirectories(directory)
        val report = PerfReport("S5 open a chapter: GBK without headings, $gbkMib MiB (kept: ${keep != null}, made: $made)", REPORT_FILE)
        val lib = library(directory)
        try {
            report.note("max heap: ${Runtime.getRuntime().maxMemory() / MIB} MB; large=$large")
            if (!made) {
                val source = SyntheticTextSource(seed = 51, byteSize = gbkMib * MIB, encoding = SyntheticTextEncoding.GB18030, headingEvery = 0, crlf = true)
                System.gc()
                report.resetPeak()
                report.step("import") {
                    runBlocking {
                        lib.manager().importLocalDocuments(
                            listOf(ImportedDocument("huge.txt", source)),
                            chooseTextSplit = { question -> TextSplitEditor(question).view().plan().toLocalTextSplitChoice() },
                        )
                    }
                }
                report.note("import peak sampled heap: ${report.peakUsedBytes / MIB} MB; blob directory ${sizeOf(directory.resolve("content-blobs")) / MIB} MB")
            }
            if (keep != null && !made) return
            val controller = lib.controller()
            val urls = lib.chapterUrls()
            report.note("chapters: ${urls.size}; blob directory ${sizeOf(directory.resolve("content-blobs")) / MIB} MB")
            assertTrue(urls.size >= 2)
            System.gc()
            report.resetPeak()
            val random = Random(5)
            val picks = (listOf(0, urls.size / 2, urls.size - 1) + List(30) { random.nextInt(urls.size) }).distinct()
            val longest = report.step("open ${picks.size} chapters, first, middle, last and random ones") {
                picks.maxOf { index ->
                    val session = assertNotNull(controller.load(urls[index]), "chapter $index opens")
                    session.canonicalText.orEmpty().also { assertTrue(it.isNotEmpty()) }.length
                }
            }
            report.note("longest opened: $longest chars; open peak sampled heap: ${report.peakUsedBytes / MIB} MB")
            assertTrue(longest <= LargeTextRules.MAX_CHAPTER_UTF8_BYTES)
            // The unit of the whole is never read whole by the one who opens a chapter: the book is bigger than the heap.
            assertTrue(gbkMib * MIB > Runtime.getRuntime().maxMemory() || !large)
        } finally {
            report.finish()
            lib.driver.close()
            if (keep == null) directory.toFile().deleteRecursively()
        }
    }

    private fun oldChapterText(lib: Library, chapterUrl: String): String {
        val reference = assertNotNull(TypedLocalChapterReference.parse(chapterUrl))
        val unit = assertNotNull(lib.foundation.publications.findUnit(reference.unitKey)).unit
        val representation = unit.latestManifest!!.representations.single() as dev.shinsou.kmp.domain.content.ContentRepresentation.PlainText
        return lib.foundation.blobStore.read(representation.resource.blob)!!.decodeToString()
    }

    private fun representationStart(lib: Library, rows: List<dev.shinsou.kmp.domain.model.Chapter>, index: Int): Int =
        rows.take(index).sumOf { oldChapterText(lib, it.url).length }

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
