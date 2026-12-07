package dev.shinsou.kmp.ui.reader

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.sp
import dev.shinsou.kmp.domain.content.RichPlacement
import dev.shinsou.kmp.domain.content.RichWritingMode
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.Random
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.TimeSource

/**
 * Stage R8 of docs/architecture/0010, the part a desktop JVM can measure of the reading budgets of section 5: how long a chapter
 * of the baseline book (about 4,400 characters and three plates of 1,600 x 2,400) takes to set in pages and to show its first
 * page, horizontally and vertically; what the first drawing of a vertical page costs; how much the glyph cache holds; and that
 * the cache of decoded pictures keeps to its limit (48 MB on Android, 96 MB elsewhere) while a whole book of pictures is read
 * through it, in a heap as small as a phone's (`SHINSOU_PERF_HEAP=256m`).
 *
 * Small by default (45 chapters) so it is cheap in CI; the full size (450 chapters, 1,350 pictures) runs with `SHINSOU_PERF_FULL=1`
 * (or `-Dshinsou.perf.full=true`). Every run prints its numbers and appends them to `build/reports/0010-ui-perf.txt`. Only text and
 * pictures made up for the purpose are used.
 */
class RichReadingPerfTest {
    @get:Rule
    val rule = createComposeRule()

    private val full = System.getProperty("shinsou.perf.full") == "true" || System.getenv("SHINSOU_PERF_FULL") == "1"
    private val chapters = if (full) 450 else 45

    // ---- the chapter ----

    /** About [length] characters of Japanese-looking text that differs by [seed]. */
    private fun prose(seed: Int, length: Int): String = buildString(length) {
        for (position in 0 until length) {
            append(
                when {
                    position % 40 == 39 -> '。'
                    position % 14 == 13 -> '、'
                    else -> (0x3041 + (seed * 7 + position * 13) % 80).toChar()
                },
            )
        }
    }

    /** One chapter of the baseline book: a heading, 30 paragraphs of 145 characters, and three plates between them. */
    private fun chapter(seed: Int): TestBook = TestBook().apply {
        heading("第${seed + 1}章", 1)
        for (line in 0 until PARAGRAPHS) {
            paragraph(prose(seed * 97 + line, PARAGRAPH_CHARS), indent = 1)
            if (line % (PARAGRAPHS / PLATES) == PARAGRAPHS / PLATES - 1) picture(seed * PLATES + line / (PARAGRAPHS / PLATES), RichPlacement.PAGE, 1_600, 2_400)
        }
    }

    /**
     * Runs [body] once in a composition with the desktop's real text measuring and no cache in the measurer, so that a run measures
     * the text each time (the measurer's own cache of its last few layouts would make a repeated run cheaper than a first one).
     */
    private fun <T> uncachedEnv(body: (VerticalTestEnv) -> T): T {
        var result: T? = null
        rule.setContent {
            val resolver = LocalFontFamilyResolver.current
            val density = Density(1f, LocalDensity.current.fontScale)
            val measurer = remember { TextMeasurer(resolver, density, LayoutDirection.Ltr, cacheSize = 0) }
            val style = TextStyle(fontSize = EM.sp, lineHeight = (EM * 1.7f).sp, color = NOVEL_READER_TEXT)
            result = remember { body(VerticalTestEnv(measurer, density, style)) }
        }
        rule.waitForIdle()
        @Suppress("UNCHECKED_CAST")
        return result as T
    }

    // ---- measuring ----

    private class Timings(val median: Double, val best: Double)

    private fun timings(runs: Int, warmup: Int, body: () -> Unit): Timings {
        repeat(warmup) { body() }
        val times = ArrayList<Double>(runs)
        repeat(runs) {
            val started = TimeSource.Monotonic.markNow()
            body()
            times += started.elapsedNow().inWholeMicroseconds / 1000.0
        }
        val sorted = times.sorted()
        return Timings(sorted[sorted.size / 2], sorted.first())
    }

    private class Report(private val title: String) {
        private val lines = ArrayList<String>()
        fun note(text: String) {
            lines += text
        }

        fun finish() {
            val text = buildString {
                appendLine("== $title ==")
                lines.forEach(::appendLine)
            }
            println(text)
            val target = Path.of("build", "reports", "0010-ui-perf.txt")
            Files.createDirectories(target.parent)
            Files.writeString(target, text, StandardOpenOption.CREATE, StandardOpenOption.APPEND)
        }
    }

    // ---- pagination and first page ----

    @Test
    fun aChapterIsSetInPagesAndShowsItsFirstPageInTheBudgets() {
        val report = Report("pagination of a chapter of the baseline book ($PARAGRAPHS x $PARAGRAPH_CHARS characters, $PLATES plates)")
        val book = chapter(0)
        val text = book.text.toString()
        val horizontalIndex = book.index()
        val verticalIndex = book.index(RichWritingMode.VERTICAL_RL)
        val numbers = uncachedEnv { env ->
            val geometry = RichPageGeometry(NovelPageGeometry(env.measurer, env.style, PAGE_WIDTH, PAGE_HEIGHT), env.density)
            val plain = NovelPageGeometry(env.measurer, env.style, PAGE_WIDTH, PAGE_HEIGHT)
            val metrics = env.metrics(width = PAGE_WIDTH, height = PAGE_HEIGHT, em = EM)
            val horizontalPages = paginateRichNovelContent(text, horizontalIndex, geometry)
            val verticalPages = paginateVerticalRich(text, verticalIndex, geometry, metrics)

            val horizontalAll = timings(RUNS, WARMUP) { paginateRichNovelContent(text, horizontalIndex, geometry) }
            val verticalAll = timings(RUNS, WARMUP) { paginateVerticalRich(text, verticalIndex, geometry, metrics) }
            val plainAll = timings(RUNS, WARMUP) { paginateNovelContent(text, plain) }
            // The first page appears when its steps are made and taken once; the text of a long chapter is not laid out beyond it.
            val horizontalFirst = timings(RUNS, WARMUP) { RichNovelPageSteps(text, horizontalIndex, 0, text.length, geometry).step() }
            val plainFirst = timings(RUNS, WARMUP) { MeasuredNovelPageSteps(text, 0, plain, quickBreaks = true).step() }
            val verticalFirst = timings(RUNS, WARMUP) { VerticalRichPageSteps(text, verticalIndex, 0, text.length, geometry, metrics).step() }
            Numbers(
                horizontalPages.size, verticalPages.size, horizontalAll, verticalAll, plainAll, horizontalFirst, plainFirst, verticalFirst,
            )
        }
        report.note("pages: ${numbers.horizontalPages} horizontal, ${numbers.verticalPages} vertical (${text.length} characters)")
        report.note("whole chapter, median (best): horizontal rich %.1f (%.1f) ms, vertical rich %.1f (%.1f) ms, plain text %.1f (%.1f) ms".format(
            numbers.horizontalAll.median, numbers.horizontalAll.best, numbers.verticalAll.median, numbers.verticalAll.best,
            numbers.plainAll.median, numbers.plainAll.best,
        ))
        report.note("first page, median (best): horizontal rich %.1f (%.1f) ms, plain text %.1f (%.1f) ms, vertical rich %.1f (%.1f) ms".format(
            numbers.horizontalFirst.median, numbers.horizontalFirst.best, numbers.plainFirst.median, numbers.plainFirst.best,
            numbers.verticalFirst.median, numbers.verticalFirst.best,
        ))
        report.finish()
        // Section 5: the first page of a rich chapter is within 50 ms of the same length of plain text, and a vertical one of the horizontal one.
        assertTrue(numbers.horizontalFirst.median - numbers.plainFirst.median <= CiBudget.millis(FIRST_PAGE_MARGIN_MILLIS), "the first rich page came ${numbers.horizontalFirst.median - numbers.plainFirst.median} ms after the plain one")
        assertTrue(numbers.verticalFirst.median - numbers.horizontalFirst.median <= CiBudget.millis(FIRST_PAGE_MARGIN_MILLIS), "the first vertical page came ${numbers.verticalFirst.median - numbers.horizontalFirst.median} ms after the horizontal one")
        // A chapter of 10,000 characters takes 20 ms to set in vertical pages; this one has fewer.
        assertTrue(numbers.verticalAll.best <= CiBudget.millis(VERTICAL_CHAPTER_MILLIS) * (if (full) 1 else 3), "a vertical chapter took ${numbers.verticalAll.best} ms at best")
    }

    private class Numbers(
        val horizontalPages: Int,
        val verticalPages: Int,
        val horizontalAll: Timings,
        val verticalAll: Timings,
        val plainAll: Timings,
        val horizontalFirst: Timings,
        val plainFirst: Timings,
        val verticalFirst: Timings,
    )

    // ---- the first drawing of a vertical page, and the glyph cache ----

    @Test
    fun theFirstDrawingOfAVerticalPageAndTheGlyphCacheAreInTheirBudgets() {
        val report = Report("vertical page drawing and the glyph cache")
        val book = chapter(1)
        val text = book.text.toString()
        val index = book.index(RichWritingMode.VERTICAL_RL)
        val numbers = uncachedEnv { env ->
            val geometry = RichPageGeometry(NovelPageGeometry(env.measurer, env.style, PAGE_WIDTH, PAGE_HEIGHT), env.density)
            val metrics = env.metrics(width = PAGE_WIDTH, height = PAGE_HEIGHT, em = EM)
            val pages = paginateVerticalRich(text, index, geometry, metrics)
            val page = pages.filterIsInstance<NovelVisualPage.Vertical>().first()
            val glyphs = page.columns.sumOf { it.glyphs.size }
            val target = ImageBitmap(page.widthPx, page.heightPx)
            val scope = CanvasDrawScope()
            fun draw(cache: VerticalGlyphCache) {
                scope.draw(env.density, LayoutDirection.Ltr, Canvas(target), Size(page.widthPx.toFloat(), page.heightPx.toFloat())) {
                    drawVerticalPage(page, cache, Color.Black)
                }
            }
            // Cold: a cache of nothing, as when the page is first drawn after the font, size or theme changed.
            val cold = timings(RUNS, WARMUP) { draw(VerticalGlyphCache(env.measurer, env.style)) }
            // Warm: the cache has the page's glyphs, as when the page is drawn again.
            val warmCache = VerticalGlyphCache(env.measurer, env.style).also { draw(it) }
            val warm = timings(RUNS, WARMUP) { draw(warmCache) }

            // What a full cache holds: 4,096 different glyphs at the page's size.
            val before = settledHeap()
            val full = VerticalGlyphCache(env.measurer, env.style)
            for (code in 0 until VERTICAL_GLYPH_CACHE_SIZE) {
                full.layout(VerticalGlyphKey((0x4E00 + code).toChar().toString(), metrics.emPx.toInt()), env.density)
            }
            val after = settledHeap()
            check(full.size == VERTICAL_GLYPH_CACHE_SIZE)
            DrawNumbers(glyphs, cold, warm, after - before)
        }
        report.note("first page: ${numbers.glyphs} glyphs; first drawing (cold glyph cache), median (best): %.2f (%.2f) ms; drawn again (warm) %.2f (%.2f) ms".format(
            numbers.cold.median, numbers.cold.best, numbers.warm.median, numbers.warm.best,
        ))
        report.note("a full glyph cache ($VERTICAL_GLYPH_CACHE_SIZE entries): about ${numbers.cacheBytes / MB} MB (${numbers.cacheBytes / VERTICAL_GLYPH_CACHE_SIZE} bytes each)")
        report.finish()
        // The budget is 8 ms (the report has it: 4.6 ms at best on a quiet machine); the whole suite runs in parallel, so the assertion has twice that at the full size and four times at the default one.
        assertTrue(numbers.cold.best <= CiBudget.millis(FIRST_DRAW_MILLIS) * (if (full) 2 else 4), "the first drawing took ${numbers.cold.best} ms at best (budget $FIRST_DRAW_MILLIS)")
        assertTrue(numbers.cacheBytes <= GLYPH_CACHE_BYTES, "a full glyph cache holds ${numbers.cacheBytes / MB} MB (budget ${GLYPH_CACHE_BYTES / MB} MB)")
    }

    private class DrawNumbers(val glyphs: Int, val cold: Timings, val warm: Timings, val cacheBytes: Long)

    // ---- the cache of decoded pictures, and the heap ----

    /** A picture of 1,600 x 2,400 that looks like a scan: a gradient with shapes and grain, as a JPEG of about the size of a real plate. */
    private fun plate(seed: Int): ByteArray {
        val random = Random(seed.toLong())
        val image = BufferedImage(PLATE_WIDTH, PLATE_HEIGHT, BufferedImage.TYPE_INT_RGB)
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
        val writer = ImageIO.getImageWritersByFormatName("jpeg").next()
        val output = ByteArrayOutputStream()
        ImageIO.createImageOutputStream(output).use { stream ->
            writer.output = stream
            val parameters = writer.defaultWriteParam.apply {
                compressionMode = ImageWriteParam.MODE_EXPLICIT
                compressionQuality = PLATE_QUALITY
            }
            writer.write(null, IIOImage(image, null, null), parameters)
        }
        writer.dispose()
        return output.toByteArray()
    }

    @Test
    fun theCacheOfDecodedPicturesKeepsToItsLimitWhileAWholeBookOfPicturesIsRead() {
        val report = Report("picture cache: $chapters chapters x $PLATES plates read through caches of the limits of Android (48 MB) and iOS or the desktop (96 MB)")
        assertEquals(96L * MB, richImageCacheLimitBytes, "the desktop's limit")
        val plates = List(DISTINCT_PLATES) { plate(it) }
        val peak = PeakHeap()
        report.note("plates: ${plates.size} distinct JPEGs of $PLATE_WIDTH x $PLATE_HEIGHT, ${plates.map { it.size }.average().toLong() / 1024} KB each; max heap ${Runtime.getRuntime().maxMemory() / MB} MB")

        val edge = richImageDecodeEdge(PLATE_HEIGHT)
        val decodeMillis = ArrayList<Double>()
        val bytesEach = decodedBytesOf(plates[0], edge)
        report.note("a plate decodes at long edge $edge to $bytesEach bytes (${bytesEach / MB} MB)")

        val limits = listOf(ANDROID_LIMIT, IOS_LIMIT)
        val caches = limits.map { RichImageCache(it) }
        val worstSize = LongArray(limits.size)
        val worstCount = IntArray(limits.size)
        val misses = IntArray(limits.size)
        var backHits = 0
        var backMisses = 0
        val total = chapters * PLATES
        // The few pictures decoded last, shared by the caches (both ask for the same next picture at the same moment).
        val recent = object : LinkedHashMap<RichImageKey, ImageBitmap>(RECENT, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<RichImageKey, ImageBitmap>?): Boolean = size > RECENT
        }
        fun keyOf(position: Int) = RichImageKey("plate-$position", edge)
        fun show(position: Int, cacheIndex: Int): Boolean {
            val key = keyOf(position)
            val cache = caches[cacheIndex]
            if (cache[key] != null) return true
            misses[cacheIndex]++
            val bitmap = recent.getOrPut(key) {
                val started = TimeSource.Monotonic.markNow()
                val decoded = assertIs<RichImageDecoding.Decoded>(decodeRichImage(plates[position % plates.size], edge))
                decodeMillis += started.elapsedNow().inWholeMicroseconds / 1000.0
                decoded.image
            }
            cache.put(key, bitmap)
            return false
        }
        // Reading forward: the page of a picture shows it, and the pages either side keep theirs ready.
        for (position in 0 until total) {
            for (cacheIndex in caches.indices) {
                for (shown in (position - 1)..(position + 1)) if (shown in 0 until total) show(shown, cacheIndex)
                worstSize[cacheIndex] = maxOf(worstSize[cacheIndex], caches[cacheIndex].sizeBytes)
                worstCount[cacheIndex] = maxOf(worstCount[cacheIndex], caches[cacheIndex].count)
                assertTrue(
                    caches[cacheIndex].sizeBytes <= limits[cacheIndex],
                    "the cache of ${limits[cacheIndex] / MB} MB held ${caches[cacheIndex].sizeBytes / MB} MB at picture $position",
                )
            }
        }
        // Turning back one page shows the picture just left, which the cache still has.
        for (cacheIndex in caches.indices) {
            val position = total - 1
            if (show(position - 1, cacheIndex)) backHits++ else backMisses++
        }
        report.note(
            "decoding: ${decodeMillis.size} pictures, median %.1f ms, slowest %.1f ms (budgets of a phone: Android 60 ms, iOS 40 ms)".format(
                decodeMillis.sorted()[decodeMillis.size / 2], decodeMillis.max(),
            ),
        )
        limits.forEachIndexed { index, limit ->
            report.note("cache ${limit / MB} MB: never more than ${worstSize[index] / MB} MB (${worstSize[index]} bytes) in ${worstCount[index]} pictures; ${misses[index]} decodes for $total pictures")
        }
        report.note("turning back one page: $backHits of ${limits.size} caches still had the picture")
        report.note("peak sampled heap: ${peak.stop() / MB} MB (max heap ${Runtime.getRuntime().maxMemory() / MB} MB)")
        report.finish()
        // A plate takes ${bytesEach} bytes; three of them are the most a page shows with its neighbours, and fit the smaller cache when they are 16 MB or less.
        assertTrue(bytesEach * 3 <= ANDROID_LIMIT, "three plates of $bytesEach bytes do not fit the smaller cache")
        assertEquals(limits.size, backHits, "the picture of the page just left is still cached")
        assertTrue(worstCount[0] <= ANDROID_LIMIT / bytesEach && worstCount[1] <= IOS_LIMIT / bytesEach)
    }

    private fun decodedBytesOf(bytes: ByteArray, edge: Int): Long {
        val decoded = assertIs<RichImageDecoding.Decoded>(decodeRichImage(bytes, edge)).image
        return decoded.width.toLong() * decoded.height * BYTES_PER_PIXEL
    }

    /** Samples the heap in use while the test runs; [stop] gives the most it saw. Garbage not yet collected counts. */
    private class PeakHeap {
        @Volatile
        private var peak = 0L

        @Volatile
        private var running = true
        private val sampler = Thread {
            val runtime = Runtime.getRuntime()
            while (running) {
                peak = maxOf(peak, runtime.totalMemory() - runtime.freeMemory())
                Thread.sleep(10)
            }
        }.apply {
            isDaemon = true
            start()
        }

        fun stop(): Long {
            running = false
            sampler.join()
            return peak
        }
    }

    private fun settledHeap(): Long {
        repeat(3) {
            System.gc()
            Thread.sleep(30)
        }
        return Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }
    }

    private companion object {
        const val MB = 1024L * 1024L
        const val EM = 40f
        const val PAGE_WIDTH = 1_000
        const val PAGE_HEIGHT = 1_800
        const val PARAGRAPHS = 30
        const val PARAGRAPH_CHARS = 145
        const val PLATES = 3
        const val WARMUP = 20
        const val RUNS = 31
        const val FIRST_PAGE_MARGIN_MILLIS = 50.0
        const val VERTICAL_CHAPTER_MILLIS = 20.0
        const val FIRST_DRAW_MILLIS = 8.0
        const val GLYPH_CACHE_BYTES = 8L * MB
        const val ANDROID_LIMIT = 48L * MB
        const val IOS_LIMIT = 96L * MB
        const val PLATE_WIDTH = 1_600
        const val PLATE_HEIGHT = 2_400
        const val PLATE_SHAPES = 400
        const val PLATE_GRAIN = 60_000
        const val PLATE_QUALITY = 0.6f
        const val DISTINCT_PLATES = 8
        const val RECENT = 8
        const val BYTES_PER_PIXEL = 4
    }
}
