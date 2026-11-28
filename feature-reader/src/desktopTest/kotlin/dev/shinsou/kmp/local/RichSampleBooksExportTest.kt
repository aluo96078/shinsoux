package dev.shinsou.kmp.local

import dev.shinsou.kmp.content.acquisition.BoundedEpubArchiveExtractor
import dev.shinsou.kmp.content.ContentFoundationRuntime
import dev.shinsou.kmp.content.acquisition.ByteArrayEpubArchiveSource
import dev.shinsou.kmp.content.acquisition.EpubAcquisitionRequest
import dev.shinsou.kmp.content.acquisition.EpubAcquisitionService
import dev.shinsou.kmp.content.acquisition.EpubArchiveEntry
import dev.shinsou.kmp.content.acquisition.EpubReadingAnalysis
import dev.shinsou.kmp.content.acquisition.EpubReadingClass
import dev.shinsou.kmp.content.acquisition.LocalAcquisitionTarget
import dev.shinsou.kmp.content.transaction.ContentSyncMode
import dev.shinsou.kmp.domain.content.RichWritingMode
import dev.shinsou.kmp.domain.model.PublicationKey
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Random
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import dev.shinsou.kmp.contract.ImportedDocument
import dev.shinsou.kmp.data.ShinsouRepository

/**
 * Writes the sample books of the device acceptance of docs/architecture/0010 stage R8 (section "實機驗收清單") when
 * `SHINSOU_EXPORT_SAMPLE_DIR` names a folder; does nothing otherwise, so it costs nothing in a normal run.
 * Real EPUB files (zip), made up for the purpose from nothing but generated text and generated pictures that decode:
 *
 *  - `rich-baseline-horizontal.epub`: 450 chapters, each with 3 plates of 1,600 x 2,400 (about 40 KB each: the content store refuses an
 *    EPUB over 64 MiB, so this is as large as one can be), 2 million characters;
 *  - `rich-vertical-ja.epub`: 450 vertical chapters (Japanese, `ppd=rtl`) with ruby, one plate each;
 *  - `rich-text-only-2000.epub`: 2,000 chapters of plain text, no picture.
 *
 *     SHINSOU_EXPORT_SAMPLE_DIR=/tmp/rich-samples ./gradlew :feature-reader:cleanDesktopTest :feature-reader:desktopTest --tests '*RichSampleBooksExportTest*'
 */
class RichSampleBooksExportTest {
    @Test
    fun writesTheSampleBooksOfTheDeviceAcceptance() {
        val directory = System.getenv("SHINSOU_EXPORT_SAMPLE_DIR")?.takeIf { it.isNotBlank() }?.let(::File) ?: return
        directory.mkdirs()
        val plates = List(DISTINCT_PLATES) { plate(it) }
        println("sample plates: ${plates.size} JPEGs of $PLATE_WIDTH x $PLATE_HEIGHT, ${plates.map { it.size }.average().toLong() / 1024} KB each")

        write(File(directory, "rich-baseline-horizontal.epub"), baseline(horizontal = true).entries(), plates)
        write(File(directory, "rich-vertical-ja.epub"), baseline(horizontal = false).entries(), plates)
        write(File(directory, "rich-text-only-2000.epub"), textOnly().entries(), plates)

        // What the app's own reader of archives (the one an import uses) and its judgement make of them.
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        try {
            val foundation = ContentFoundationRuntime(driver, syncModeProvider = { ContentSyncMode.V2_ACTIVE })
            val service = EpubAcquisitionService(foundation.blobStore, BoundedEpubArchiveExtractor())
            val target = LocalAcquisitionTarget(PublicationKey("44444444-4444-4444-8444-444444444444"), "Sample", "sample", "Sample", 0, 1_000)
            val expected = mapOf(
                "rich-baseline-horizontal.epub" to Triple(EpubReadingClass.RICH, CHAPTERS, RichWritingMode.HORIZONTAL),
                "rich-vertical-ja.epub" to Triple(EpubReadingClass.RICH, CHAPTERS, RichWritingMode.VERTICAL_RL),
                "rich-text-only-2000.epub" to Triple(EpubReadingClass.TEXT, TEXT_CHAPTERS, RichWritingMode.HORIZONTAL),
            )
            for (file in directory.listFiles { candidate -> candidate.extension == "epub" }.orEmpty().sortedBy { it.name }) {
                val started = System.nanoTime()
                val prepared = service.prepare(EpubAcquisitionRequest(target, ByteArrayEpubArchiveSource(file.readBytes())))
                val readable = assertIs<EpubReadingAnalysis.Readable>(service.analyzeForReading(prepared))
                val plan = service.richOutlinePlans(prepared, readable.book).defaultPlan
                println("${file.name}: ${file.length() / (1024 * 1024)} MB, ${readable.readingClass}, ${plan.chapters.size} chapters from ${plan.source}, ${readable.book.images.size} pictures, ${(System.nanoTime() - started) / 1_000_000} ms to read, judge and plan")
                val (readingClass, chapters, mode) = expected.getValue(file.name)
                assertEquals(readingClass, readable.readingClass)
                assertEquals(chapters, plan.chapters.size)
                assertEquals(mode, readable.book.writingMode)
            }
        } finally {
            driver.close()
        }
        // An import of the largest of them as the app makes it: its extractor, a content store with its bodies in files.
        importAndOpen(File(directory, "rich-baseline-horizontal.epub"))
    }

    private fun importAndOpen(file: File) = runBlocking {
        val folder = Files.createTempDirectory("shinsou-rich-sample")
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        try {
            val foundation = ContentFoundationRuntime(
                driver,
                contentBlobDirectoryPath = folder.resolve("blobs").toAbsolutePath().toString(),
                syncModeProvider = { ContentSyncMode.V2_ACTIVE },
            )
            val repository = ShinsouRepository()
            val extractor = BoundedEpubArchiveExtractor()
            val manager = LocalContentManager(
                repository,
                PerfNoFiles(),
                contentFoundation = foundation,
                epubArchiveExtractor = extractor,
                chapterNaming = LocalChapterNaming(beginning = { "開頭" }, part = { "第${it}部分" }),
                migrationStore = PerfMemoryStore(),
            )
            val started = System.nanoTime()
            val imported = manager.importLocalDocuments(
                listOf(ImportedDocument(file.name, file.readBytes())),
                chooseTextSplit = { question -> TextSplitEditor(question).view().plan().toLocalTextSplitChoice() },
            ).single()
            val importMillis = (System.nanoTime() - started) / 1_000_000
            val rows = repository.currentSnapshot.chapters.filter { it.mangaId == imported.mangaId }.sortedBy { it.chapterNumber }
            val controller = LocalTypedContentController(foundation, extractor, { 1_000 })
            val opens = rows.map { row ->
                val opened = System.nanoTime()
                assertNotNull(controller.load(row.url)?.richLayout)
                (System.nanoTime() - opened) / 1_000_000.0
            }.sorted()
            println("${file.name} imported by the app's own way: $importMillis ms for ${rows.size} chapters; opening a chapter: median %.2f ms, slowest %.2f ms".format(opens[opens.size / 2], opens.last()))
        } finally {
            driver.close()
            folder.toFile().deleteRecursively()
        }
    }

    private fun prose(seed: Int, length: Int, japanese: Boolean): String = buildString(length) {
        for (position in 0 until length) {
            append(
                when {
                    position % 40 == 39 -> '。'
                    position % 14 == 13 -> if (japanese) '、' else '，'
                    japanese -> (0x3041 + (seed * 7 + position * 13) % 80).toChar()
                    else -> (0x4E00 + (seed * 31 + position * 7 + position / 13) % 3_000).toChar()
                },
            )
        }
    }

    /** 450 chapters of 30 paragraphs; horizontal ones have 3 plates each, vertical ones 1 and a ruby and a table now and then. */
    private fun baseline(horizontal: Boolean): SyntheticEpub = SyntheticEpub(
        documents = CHAPTERS,
        imageEvery = 1,
        extraImages = if (horizontal) CHAPTERS * 2 else 0,
        title = if (horizontal) "Rich Baseline (sample)" else "Rich Vertical (sample)",
        navLabels = (0 until CHAPTERS).associateWith { "第${it + 1}章" },
        language = if (horizontal) "zh" else "ja",
        pageProgression = if (horizontal) null else "rtl",
        body = { index ->
            buildString {
                append("<h2>第${index + 1}章</h2>")
                for (line in 0 until 30) {
                    if (line == 0 && !horizontal) {
                        append("<p><ruby>漢字<rt>かんじ</rt></ruby>の本文です。第${index + 1}話、${2000 + index % 100}年。")
                        append(prose(index, 100, japanese = true)).append("</p>")
                    } else {
                        append("<p>").append(prose(index * 97 + line, 145, japanese = !horizontal)).append("</p>")
                    }
                    if (horizontal && (line == 10 || line == 20)) {
                        append("<p><img src=\"../Images/extra_${index * 2 + line / 20}.png\" alt=\"plate\"/></p>")
                    }
                    if (!horizontal && index % 50 == 0 && line == 15) {
                        append("<table><tr><th>名前</th><th>値</th></tr><tr><td>甲</td><td>一</td></tr></table>")
                    }
                }
            }
        },
    )

    private fun textOnly() = SyntheticEpub(
        documents = TEXT_CHAPTERS,
        imageEvery = 0,
        title = "Rich Text Only (sample)",
        navLabels = (0 until TEXT_CHAPTERS).associateWith { "第${it + 1}章" },
        body = { index ->
            "<h2>第${index + 1}章</h2>" + (0 until 8).joinToString("") { "<p>${prose(index * 97 + it, 120, japanese = false)}</p>" }
        },
    )

    /** The files of [entries] as a zip, the pictures under `Images/` replaced by the [plates] (each made different by a few bytes after its end). */
    private fun write(file: File, entries: List<EpubArchiveEntry>, plates: List<ByteArray>) {
        var picture = 0
        ZipOutputStream(file.outputStream().buffered()).use { zip ->
            for (entry in entries) {
                val bytes = if (entry.path.startsWith("OEBPS/Images/")) {
                    val number = picture++
                    plates[number % plates.size] + byteArrayOf((number shr 24).toByte(), (number shr 16).toByte(), (number shr 8).toByte(), number.toByte())
                } else {
                    entry.bytes
                }
                val stored = entry.path == "mimetype" || entry.path.startsWith("OEBPS/Images/")
                val zipEntry = ZipEntry(entry.path)
                if (stored) {
                    zipEntry.method = ZipEntry.STORED
                    zipEntry.size = bytes.size.toLong()
                    zipEntry.crc = CRC32().apply { update(bytes) }.value
                } else {
                    zipEntry.method = ZipEntry.DEFLATED
                }
                zip.putNextEntry(zipEntry)
                zip.write(bytes)
                zip.closeEntry()
            }
        }
    }

    /** A picture of 1,600 x 2,400 (shapes on a gradient, in grey) as a JPEG of about 40 KB: small enough for 1,350 of them to stay under the 64 MiB the content store takes an archive of. */
    private fun plate(seed: Int): ByteArray {
        val random = Random(seed.toLong())
        val image = BufferedImage(PLATE_WIDTH, PLATE_HEIGHT, BufferedImage.TYPE_BYTE_GRAY)
        val graphics = image.createGraphics()
        graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        graphics.paint = java.awt.GradientPaint(0f, 0f, java.awt.Color(random.nextInt(0xFFFFFF)), PLATE_WIDTH.toFloat(), PLATE_HEIGHT.toFloat(), java.awt.Color(random.nextInt(0xFFFFFF)))
        graphics.fillRect(0, 0, PLATE_WIDTH, PLATE_HEIGHT)
        repeat(PLATE_SHAPES) {
            graphics.color = java.awt.Color(random.nextInt(0xFFFFFF))
            graphics.fillOval(random.nextInt(PLATE_WIDTH), random.nextInt(PLATE_HEIGHT), 20 + random.nextInt(300), 20 + random.nextInt(300))
        }
        graphics.dispose()
        repeat(PLATE_GRAIN) { image.setRGB(random.nextInt(PLATE_WIDTH), random.nextInt(PLATE_HEIGHT), random.nextInt(0xFFFFFF)) }
        var last = ByteArray(0)
        for (quality in listOf(0.7f, 0.6f, 0.5f, 0.4f, 0.3f, 0.2f, 0.1f, 0.05f)) {
            last = jpeg(image, quality)
            if (last.size <= TARGET_PLATE_BYTES) break
        }
        return last
    }

    private fun jpeg(image: BufferedImage, quality: Float): ByteArray {
        val writer = ImageIO.getImageWritersByFormatName("jpeg").next()
        val output = ByteArrayOutputStream()
        ImageIO.createImageOutputStream(output).use { stream ->
            writer.output = stream
            val parameters = writer.defaultWriteParam.apply {
                compressionMode = ImageWriteParam.MODE_EXPLICIT
                compressionQuality = quality
            }
            writer.write(null, IIOImage(image, null, null), parameters)
        }
        writer.dispose()
        return output.toByteArray()
    }

    private companion object {
        const val CHAPTERS = 450
        const val TEXT_CHAPTERS = 2_000
        const val DISTINCT_PLATES = 8
        const val PLATE_WIDTH = 1_600
        const val PLATE_HEIGHT = 2_400
        const val PLATE_SHAPES = 6
        const val PLATE_GRAIN = 0
        const val TARGET_PLATE_BYTES = 42_000
    }
}
