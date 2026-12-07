package dev.shinsou.kmp.local

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.shinsou.kmp.content.ContentFoundationRuntime
import dev.shinsou.kmp.content.acquisition.DecodedText
import dev.shinsou.kmp.content.acquisition.EpubAcquisitionRequest
import dev.shinsou.kmp.content.acquisition.EpubAcquisitionService
import dev.shinsou.kmp.content.acquisition.EpubArchiveEntry
import dev.shinsou.kmp.content.acquisition.EpubArchiveExtractor
import dev.shinsou.kmp.content.acquisition.EpubReadingAnalysis
import dev.shinsou.kmp.content.acquisition.EpubReadingClass
import dev.shinsou.kmp.content.acquisition.EpubTextAnalysis
import dev.shinsou.kmp.content.acquisition.LocalAcquisitionTarget
import dev.shinsou.kmp.content.acquisition.LocalContentFormat
import dev.shinsou.kmp.content.acquisition.SourceTextEncoding
import dev.shinsou.kmp.content.acquisition.TextSplitPlan
import dev.shinsou.kmp.content.acquisition.detectTextOutline
import dev.shinsou.kmp.content.acquisition.epubRichBaseImportId
import dev.shinsou.kmp.content.acquisition.epubTextBaseImportId
import dev.shinsou.kmp.content.transaction.ContentSyncMode
import dev.shinsou.kmp.contract.ImportedDocument
import dev.shinsou.kmp.contract.LocalTextSplitChoice
import dev.shinsou.kmp.contract.LocalTextSplitQuestion
import dev.shinsou.kmp.crypto.Sha256
import dev.shinsou.kmp.data.ShinsouRepository
import dev.shinsou.kmp.domain.content.RichObjectKind
import dev.shinsou.kmp.domain.content.RichTextLayoutCodec
import dev.shinsou.kmp.domain.content.RichWritingMode
import dev.shinsou.kmp.domain.model.PublicationKey
import java.nio.file.Files
import java.util.zip.CRC32
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * Stage R8 of docs/architecture/0010, the part a desktop JVM can measure: what a book of hundreds of chapters and
 * over a thousand pictures costs to look at, import and open, against the budgets of section 5.
 *
 * Small by default (45 chapters of 3 pictures, 200 text chapters) so it is cheap in CI; the full size (the baseline of section 5: 450 chapters,
 * 1,350 pictures of 300 KB, 2 million characters, and a text book of 2,000 chapters) runs with `SHINSOU_PERF_FULL=1` (or
 * `-Dshinsou.perf.full=true`), and wants a heap of its own (`SHINSOU_PERF_HEAP=520m`: the archive, about 400 MB, is in memory as
 * an import holds it, so that heap is the archive and about 100 MB; an import that needs more fails by running out of it, which
 * is the check of the budget of section 5, the archive and 64 MB, to the accuracy of that margin; `SHINSOU_PERF_HEAP=256m` is a
 * phone's heap for the default size). Every run prints its timings and the sampled heap peak (which counts garbage not yet
 * collected) and appends them to `build/reports/0010-perf.txt`. The pictures are made by program (a valid header of the declared size, then filler of the
 * size of a real picture); no real book is used.
 */
class EpubRichScalePerfTest {
    private val full = scalePerfFull()
    private val chapters = if (full) 450 else 45
    private val pictureBytes = if (full) 300_000 else 30_000
    private val textChapters = if (full) 2_000 else 200

    // ---- the books ----

    /** About [length] characters of CJK text that differs from chapter to chapter, with stops and commas. */
    private fun prose(seed: Int, length: Int): String = buildString(length) {
        for (position in 0 until length) {
            append(
                when {
                    position % 45 == 44 -> '。'
                    position % 15 == 14 -> '，'
                    else -> GLYPHS[(seed * 31 + position * 7 + position / 13) % GLYPHS.length]
                },
            )
        }
    }

    /** A chapter: a heading and paragraphs, and [extraPictures] pictures of their own spread between the paragraphs (the document adds one more of its own at its end). */
    private fun chapterBody(index: Int, paragraphs: Int, paragraphChars: Int, extraPictures: Int): String = buildString {
        append("<h2>第${index + 1}章 標題${index + 1}</h2>")
        for (line in 0 until paragraphs) {
            append("<p>").append(prose(index * 97 + line, paragraphChars)).append("</p>")
            for (extra in 0 until extraPictures) {
                if (line == (extra + 1) * paragraphs / (extraPictures + 1)) {
                    append("<p><img src=\"../Images/extra_${index * extraPictures + extra}.png\" alt=\"p\"/></p>")
                }
            }
        }
    }

    /** The baseline of section 5: [chapters] chapters of about 4,400 characters, each with 3 pictures, or with none ([twin]: the same book without them). */
    private fun illustrated(twin: Boolean = false, vertical: Boolean = false): SyntheticEpub {
        val pictures = if (twin) 0 else if (vertical) 1 else 3
        return SyntheticEpub(
            documents = chapters,
            imageEvery = if (pictures > 0) 1 else 0,
            extraImages = if (pictures > 1) chapters * (pictures - 1) else 0,
            navLabels = (0 until chapters).associateWith { "第${it + 1}章" },
            language = if (vertical) "ja" else "zh",
            pageProgression = if (vertical) "rtl" else null,
            body = { index -> chapterBody(index, paragraphs = 30, paragraphChars = 145, extraPictures = (pictures - 1).coerceAtLeast(0)) },
        )
    }

    /** A book of [textChapters] chapters of about 1,000 characters (2 million in all at full size) and no picture. */
    private fun textOnly() = SyntheticEpub(
        documents = textChapters,
        imageEvery = 0,
        navLabels = (0 until textChapters).associateWith { "第${it + 1}章" },
        body = { index -> chapterBody(index, paragraphs = 8, paragraphChars = 120, extraPictures = 0) },
    )

    // ---- the tests ----

    @Test
    fun theBaselineBookOfIllustratedChaptersStaysInItsBudgets() {
        val result = measure("baseline: $chapters chapters x 3 pictures", illustrated(), illustrated(twin = true), EpubReadingClass.RICH, RichWritingMode.HORIZONTAL)
        assertEquals(chapters * 3, result.pictures)
        result.assertBudgets(pictureBlobs = chapters * 3)
    }

    @Test
    fun aBookOfManyChaptersOfPlainTextIsNoWorseThanItWasAsPlainText() {
        val result = measure("text only: $textChapters chapters", textOnly(), null, EpubReadingClass.TEXT, RichWritingMode.HORIZONTAL, pictured = false, compareToS10 = true)
        assertEquals(0, result.pictures)
        result.assertBudgets(pictureBlobs = 0)
        // Not slower than the plain text it replaces (budget: 1.5 times, with 2 ms for each blob it writes besides). Extracting it
        // costs more than the plain text did (the layout, the stylesheets), which section 5 bounds by its 3 s, not by a ratio.
        if (full) {
            assertTrue(
                result.importMillis <= result.s10ImportMillis * 3 / 2 + 2 * result.blobs,
                "import ${result.importMillis} ms against plain text ${result.s10ImportMillis} ms with ${result.blobs} blobs",
            )
        }
    }

    @Test
    fun aVerticalBookIsExtractedImportedAndOpenedInTheSameBudgets() {
        val result = measure("vertical: $chapters chapters x 1 picture", illustrated(vertical = true), null, EpubReadingClass.RICH, RichWritingMode.VERTICAL_RL, compareToS10 = false)
        assertEquals(chapters, result.pictures)
        result.assertBudgets(pictureBlobs = chapters)
    }

    // ---- measuring ----

    private class Result(
        val pictures: Int,
        val blobs: Int,
        val archiveBytes: Long,
        val extractMillis: Long,
        val importMillis: Long,
        val s10ImportMillis: Long,
        val s10ExtractMillis: Long,
        val openMedianMillis: Double,
        val openP95Millis: Double,
        val layoutMedianBytes: Int,
        val layoutMaxBytes: Int,
        val importPeakOverBaselineBytes: Long,
        val extractPeakOverBaselineBytes: Long,
        val compared: Boolean,
        val chapterCount: Int,
        /** Whether this is the full size ([scalePerfFull]), the one the budgets of section 5 are about. */
        val full: Boolean,
    ) {
        fun assertBudgets(pictureBlobs: Int) {
            // Nothing at either size takes more than this, however busy the machine.
            assertTrue(importMillis <= CiBudget.millis(CEILING_MILLIS), "the import took $importMillis ms")
            assertTrue(extractMillis <= CiBudget.millis(EXTRACT_BUDGET_MILLIS), "probe and extraction took $extractMillis ms (budget $EXTRACT_BUDGET_MILLIS)")
            // The ratio to plain text is a measure of a book big enough for the blobs to be what an import costs; the small default
            // size runs in milliseconds, where a loaded machine or a cold JIT moves either side by more than the ratio.
            if (compared && full) {
                assertTrue(
                    importMillis <= s10ImportMillis * 3 / 2 + 2 * blobs,
                    "import $importMillis ms against plain text $s10ImportMillis ms with $blobs blobs",
                )
            }
            assertTrue(openMedianMillis <= OPEN_BUDGET_MILLIS, "opening a chapter took $openMedianMillis ms at the median (budget $OPEN_BUDGET_MILLIS)")
            assertTrue(layoutMedianBytes <= LAYOUT_BUDGET_BYTES, "a layout blob is $layoutMedianBytes bytes at the median (budget $LAYOUT_BUDGET_BYTES)")
            assertTrue(layoutMaxBytes <= MAX_LAYOUT_BYTES, "the largest layout blob is $layoutMaxBytes bytes")
            // Pictures, one text and one layout for each chapter; the book, never its archive, is stored.
            assertTrue(blobs <= pictureBlobs + 2 * chapterCount + EXTRA_BLOBS, "$blobs blobs for $pictureBlobs pictures and $chapterCount chapters")
        }
    }

    private fun measure(
        label: String,
        book: SyntheticEpub,
        twin: SyntheticEpub?,
        expectedClass: EpubReadingClass,
        expectedMode: RichWritingMode,
        pictured: Boolean = true,
        compareToS10: Boolean = twin != null,
    ): Result = runBlocking {
        val report = PerfReport(label, "0010-perf.txt")
        val entries = withPictures(book.entries(), if (pictured) pictureBytes else 0)
        val archiveBytes = entries.sumOf { it.byteSize }
        settle()
        val baseline = usedHeap()
        report.note("archive: ${archiveBytes / MB} MB in ${entries.size} entries; heap before: ${baseline / MB} MB; max heap ${Runtime.getRuntime().maxMemory() / MB} MB")

        // The probe of an import, step by step (nothing is written).
        val parts = withEnv { env ->
            val service = EpubAcquisitionService(env.foundation.blobStore, env.extractor)
            val target = LocalAcquisitionTarget(PROBE_KEY, "Perf", "probe", "Perf", 0, 1_000)
            env.books["book"] = entries
            report.resetPeak()
            val started = System.nanoTime()
            val prepared = report.step("prepare (parse the package)") { service.prepare(EpubAcquisitionRequest(target, "epub:book".encodeToByteArray())) }
            val analysis = report.step("classify and extract (analyzeForReading)") { service.analyzeForReading(prepared) }
            val readable = assertIs<EpubReadingAnalysis.Readable>(analysis)
            val plans = report.step("plan the chapters (richOutlinePlans)") { service.richOutlinePlans(prepared, readable.book) }
            val extract = (System.nanoTime() - started) / NANOS_PER_MILLI
            report.record("probe + extraction, in all", extract)
            // What the probe's results keep alive (the prepared archive, the book and the plans): what an import holds while its question is asked.
            settle()
            report.note("held after the probe (prepared archive, book, plans): ${(usedHeap() - baseline) / MB} MB over the archive")
            // What publishing costs, without the library: the bodies of the blobs and the manifests, as the commit is handed them.
            val publishPlan = plans.defaultPlan
            val publishTarget = target.copy(stableImportId = publishPlan.splitImportId(epubRichBaseImportId(prepared.archiveSha256)))
            report.step("publish the blobs and manifests (acquireRich)") { service.acquireRich(prepared, readable.book, publishPlan, publishTarget) }
            assertEquals(expectedClass, readable.readingClass)
            report.note("book: ${readable.book.text.length} chars, ${readable.book.images.size} pictures, plan ${plans.defaultPlan.chapters.size} chapters from ${plans.defaultPlan.source}")
            Probe(extract, readable.book.images.size, plans.defaultPlan.chapters.size, report.peakUsedBytes - baseline)
        }
        report.note("probe peak over the archive: ${parts.peakOverBaseline / MB} MB")

        // The import as the user makes it, and the reading of what it made.
        val imported = withEnv { env ->
            env.books["book"] = entries
            val manager = env.manager()
            var questioned = 0L
            var question: LocalTextSplitQuestion? = null
            report.resetPeak()
            val started = System.nanoTime()
            val result = manager.importLocalDocuments(
                listOf(ImportedDocument("book.epub", "epub:book".encodeToByteArray())),
                chooseTextSplit = { asked ->
                    questioned = System.nanoTime()
                    question = asked
                    acceptDefault(asked)
                },
            ).single()
            val finished = System.nanoTime()
            val peak = report.peakUsedBytes - baseline
            report.record("import: the question appears after", (questioned - started) / NANOS_PER_MILLI)
            report.record("import: commit after the question", (finished - questioned) / NANOS_PER_MILLI)
            val importMillis = (finished - started) / NANOS_PER_MILLI
            report.record("import, in all", importMillis)
            val blobs = env.blobCount()
            report.note("blobs: $blobs (${blobs - parts.pictures - 2 * parts.chapters} besides the pictures and one text and one layout for each chapter); import peak over the archive: ${peak / MB} MB")
            assertEquals(expectedClass.name, question!!.readingClass?.name)

            val rows = env.chaptersOf(result.mangaId)
            assertEquals(parts.chapters, rows.size)
            val opens = ArrayList<Double>(rows.size)
            val layouts = ArrayList<Int>(rows.size)
            for ((position, row) in rows.withIndex()) {
                val opened = System.nanoTime()
                val session = assertNotNull(env.controller.load(row.url))
                opens += (System.nanoTime() - opened) / 1_000_000.0
                val layout = assertNotNull(session.richLayout, "chapter $position has its layout")
                assertEquals(expectedMode, layout.writingMode)
                layouts += RichTextLayoutCodec.encodedSize(layout)
                if (pictured && position % 50 == 0) {
                    assertTrue(layout.objects.any { it.kind == RichObjectKind.IMAGE }, "chapter $position shows its pictures")
                }
            }
            opens.sort()
            layouts.sort()
            report.note(
                "open a chapter (%d chapters): median %.2f ms, p95 %.2f ms, slowest %.2f ms".format(
                    rows.size, opens[opens.size / 2], opens[(opens.size * 95 / 100).coerceAtMost(opens.size - 1)], opens.last(),
                ),
            )
            report.note("layout blob: median ${layouts[layouts.size / 2]} bytes, largest ${layouts.last()} bytes")
            Imported(
                importMillis, blobs, peak, opens[opens.size / 2], opens[(opens.size * 95 / 100).coerceAtMost(opens.size - 1)],
                layouts[layouts.size / 2], layouts.last(),
            )
        }

        // The plain text of an earlier version, the same book without its pictures, for comparison.
        var s10Import = 0L
        var s10Extract = 0L
        if (compareToS10) {
            val twinEntries = withPictures((twin ?: book).entries(), 0)
            withEnv { env ->
                env.books["twin"] = twinEntries
                val manager = env.manager()
                val service = EpubAcquisitionService(env.foundation.blobStore, env.extractor)
                val target = LocalAcquisitionTarget(PROBE_KEY, "Perf", "probe", "Perf", 0, 1_000)
                val started = System.nanoTime()
                val prepared = service.prepare(EpubAcquisitionRequest(target, "epub:twin".encodeToByteArray()))
                val text = assertIs<EpubTextAnalysis.PlainText>(service.analyzePlainText(prepared)).text
                s10Extract = (System.nanoTime() - started) / NANOS_PER_MILLI
                val plan = TextSplitPlan.fromOutline(detectTextOutline(text), text)
                val base = epubTextBaseImportId(Sha256.hex("epub:twin".encodeToByteArray()))
                val input = LocalTypedContentController.StagingInput(
                    document = null,
                    format = LocalContentFormat.PLAIN_TEXT,
                    digest = "",
                    textBytes = ByteArray(0),
                    resolvedText = ResolvedText(base, DecodedText(text, SourceTextEncoding.UTF_8, hadByteOrderMark = false), emptyList()),
                    fileImportId = base,
                    syncContentBodies = false,
                    cancellationCheckpoint = {},
                    titleOverride = "Perf",
                )
                manager.importIntoLibrary(LibraryWrites({ it() }, mutableListOf())) { env.controller.stage(input, plan) }
                s10Import = (System.nanoTime() - started) / NANOS_PER_MILLI
                report.record("same book as plain text (no pictures): probe", s10Extract)
                report.record("same book as plain text (no pictures): import in all", s10Import)
                report.note("plain text: ${env.blobCount()} blobs")
            }
        }
        report.finish()
        Result(
            pictures = parts.pictures,
            blobs = imported.blobs,
            archiveBytes = archiveBytes,
            extractMillis = parts.extractMillis,
            importMillis = imported.importMillis,
            s10ImportMillis = s10Import,
            s10ExtractMillis = s10Extract,
            openMedianMillis = imported.openMedian,
            openP95Millis = imported.openP95,
            layoutMedianBytes = imported.layoutMedian,
            layoutMaxBytes = imported.layoutMax,
            importPeakOverBaselineBytes = imported.peakOverBaseline,
            extractPeakOverBaselineBytes = parts.peakOverBaseline,
            compared = compareToS10,
            chapterCount = parts.chapters,
            full = full,
        )
    }

    private class Probe(val extractMillis: Long, val pictures: Int, val chapters: Int, val peakOverBaseline: Long)

    private class Imported(
        val importMillis: Long,
        val blobs: Int,
        val peakOverBaseline: Long,
        val openMedian: Double,
        val openP95: Double,
        val layoutMedian: Int,
        val layoutMax: Int,
    )

    private val acceptDefault: suspend (LocalTextSplitQuestion) -> LocalTextSplitChoice? =
        { question -> TextSplitEditor(question).view().plan().toLocalTextSplitChoice() }

    /** [entries] with the files under `Images/` replaced by pictures of [bytes] bytes (as made up by [perfPng]) when [bytes] is over 0. */
    private fun withPictures(entries: List<EpubArchiveEntry>, bytes: Int): List<EpubArchiveEntry> {
        var seed = 0
        return entries.map { entry ->
            if (bytes > 0 && entry.path.startsWith("OEBPS/Images/")) {
                EpubArchiveEntry(entry.path, perfPng(PICTURE_WIDTH, PICTURE_HEIGHT, bytes, seed++), bytes.toLong())
            } else {
                entry
            }
        }
    }

    private fun settle() {
        repeat(3) {
            System.gc()
            Thread.sleep(50)
        }
    }

    private fun usedHeap(): Long = Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }

    private class Env(val foundation: ContentFoundationRuntime, val repository: ShinsouRepository, val driver: SqlDriver) {
        val books = HashMap<String, List<EpubArchiveEntry>>()
        val extractor = EpubArchiveExtractor { bytes, _ -> books.getValue(bytes.decodeToString().removePrefix("epub:")) }
        val controller = LocalTypedContentController(foundation, extractor, { 1_000 })
        private val store = PerfMemoryStore()

        fun manager() = LocalContentManager(
            repository,
            PerfNoFiles(),
            contentFoundation = foundation,
            epubArchiveExtractor = extractor,
            chapterNaming = LocalChapterNaming(beginning = { "開頭" }, part = { "第${it}部分" }),
            migrationStore = store,
        )

        fun chaptersOf(mangaId: Long) = repository.currentSnapshot.chapters.filter { it.mangaId == mangaId }.sortedBy { it.chapterNumber }

        fun blobCount(): Int = driver.executeQuery(
            null,
            "SELECT COUNT(*) FROM content_blobs",
            { cursor -> QueryResult.Value(if (cursor.next().value) cursor.getLong(0)!!.toInt() else 0) },
            0,
        ).value
    }

    private suspend fun <T> withEnv(block: suspend (Env) -> T): T {
        val directory = Files.createTempDirectory("shinsou-rich-scale")
        // One connection that stays open, as an app's driver keeps it (a driver on a file opens and closes one for each statement, which
        // is most of what a blob costs there); the bodies of the blobs are files, as an app keeps them.
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        try {
            val foundation = ContentFoundationRuntime(
                driver,
                contentBlobDirectoryPath = directory.resolve("blobs").toAbsolutePath().toString(),
                syncModeProvider = { ContentSyncMode.V2_ACTIVE },
            )
            return block(Env(foundation, ShinsouRepository(), driver))
        } finally {
            driver.close()
            directory.toFile().deleteRecursively()
        }
    }

    private companion object {
        const val MB = 1024L * 1024L

        const val NANOS_PER_MILLI = 1_000_000L
        const val PICTURE_WIDTH = 1_600
        const val PICTURE_HEIGHT = 2_400

        /** Section 5: judging and extracting, without writing, on a desktop. */
        const val EXTRACT_BUDGET_MILLIS = 3_000L
        const val OPEN_BUDGET_MILLIS = 30.0
        const val CEILING_MILLIS = 60_000L
        const val LAYOUT_BUDGET_BYTES = 32 * 1024
        const val MAX_LAYOUT_BYTES = 8 * 1024 * 1024

        /** Blobs besides the pictures and the texts and layouts of the chapters (the book's own, covers and the like). */
        const val EXTRA_BLOBS = 16

        val PROBE_KEY = PublicationKey("33333333-3333-4333-8333-333333333333")

        val GLYPHS: String = (0 until 200).map { (0x4E00 + it * 17).toChar() }.joinToString("")
    }
}

/**
 * A PNG that declares [width] by [height] and is [totalBytes] long: the signature, a valid `IHDR`, then a private ancillary chunk
 * of seeded filler (which does not compress, as a photograph does not) and `IEND`. Readers of the header (the import) see a
 * picture of the declared size; the pixels are not there, so it is for byte counts and headers, not for decoding.
 */
internal fun perfPng(width: Int, height: Int, totalBytes: Int, seed: Int): ByteArray {
    val header = ByteArray(13)
    writeInt(header, 0, width)
    writeInt(header, 4, height)
    header[8] = 8
    header[9] = 2
    val signature = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
    val ihdr = pngChunk("IHDR", header)
    val iend = pngChunk("IEND", ByteArray(0))
    val fillerLength = (totalBytes - signature.size - ihdr.size - iend.size - CHUNK_OVERHEAD).coerceAtLeast(0)
    val filler = ByteArray(fillerLength).also { Random(seed).nextBytes(it) }
    return signature + ihdr + pngChunk("prVt", filler) + iend
}

private const val CHUNK_OVERHEAD = 12

private fun pngChunk(type: String, data: ByteArray): ByteArray {
    val body = type.encodeToByteArray() + data
    val length = ByteArray(4).also { writeInt(it, 0, data.size) }
    val crc = CRC32().apply { update(body) }.value.toInt()
    val checksum = ByteArray(4).also { writeInt(it, 0, crc) }
    return length + body + checksum
}

private fun writeInt(into: ByteArray, at: Int, value: Int) {
    into[at] = (value shr 24).toByte()
    into[at + 1] = (value shr 16).toByte()
    into[at + 2] = (value shr 8).toByte()
    into[at + 3] = value.toByte()
}
