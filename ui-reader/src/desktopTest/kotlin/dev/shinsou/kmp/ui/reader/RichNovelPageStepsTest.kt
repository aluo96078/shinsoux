package dev.shinsou.kmp.ui.reader

import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.sp
import dev.shinsou.kmp.domain.content.RichAlign
import dev.shinsou.kmp.domain.content.RichBlock
import dev.shinsou.kmp.domain.content.RichBlockKind
import dev.shinsou.kmp.domain.content.RichMark
import dev.shinsou.kmp.domain.content.RichMarkKind
import dev.shinsou.kmp.domain.content.RichObject
import dev.shinsou.kmp.domain.content.RichObjectKind
import dev.shinsou.kmp.domain.content.RichPlacement
import dev.shinsou.kmp.domain.content.RichSpan
import dev.shinsou.kmp.domain.content.RichSpanKind
import dev.shinsou.kmp.domain.content.RichTextLayout
import org.junit.Rule
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Laying a rich text out in pages (docs/architecture/0010 stage R4), with the desktop's real text measuring: every character is on
 * one page, a page is never taller than its height, and what is measured is what [RichNovelPage] draws.
 */
class RichNovelPageStepsTest {
    @get:Rule
    val rule = createComposeRule()

    private val prose = "他走在回家的路上，想著今天發生的事情，心裡有些不安，卻又說不出為什麼。"

    /** A text built line by line with its layout. */
    private class Book {
        val text = StringBuilder()
        val blocks = ArrayList<RichBlock>()
        val spans = ArrayList<RichSpan>()
        val objects = ArrayList<RichObject>()
        val marks = ArrayList<RichMark>()

        fun line(content: String, block: (Int, Int) -> RichBlock): Int {
            val start = text.length
            text.append(content).append('\n')
            blocks += block(start, start + content.length)
            return start
        }

        fun paragraph(content: String, align: RichAlign = RichAlign.START, indent: Int = 0, before: Int = 0, after: Int = 0) =
            line(content) { s, e -> RichBlock(s, e, align = align, indentSteps = indent, spaceBeforeSteps = before, spaceAfterSteps = after) }

        fun heading(content: String, level: Int = 1) = line(content) { s, e -> RichBlock(s, e, RichBlockKind.HEADING, level = level) }

        fun item(content: String, ordered: Boolean = false, number: Int = 0, depth: Int = 1) =
            line(content) { s, e -> RichBlock(s, e, RichBlockKind.LIST_ITEM, level = depth, ordered = ordered, number = number) }

        fun quote(content: String) = line(content) { s, e -> RichBlock(s, e, RichBlockKind.QUOTE, level = 1) }

        fun pre(content: String) = line(content) { s, e -> RichBlock(s, e, RichBlockKind.PRE) }

        fun picture(index: Int, placement: RichPlacement, width: Int = 800, height: Int = 600, kind: RichObjectKind = RichObjectKind.IMAGE): Int {
            val start = line("￼") { s, e -> RichBlock(s, e, RichBlockKind.OBJECT) }
            objects += RichObject(start, kind, if (kind == RichObjectKind.IMAGE) index else RichObject.NO_IMAGE, placement, width, height, "alt$index")
            return start
        }

        fun rule() { marks += RichMark(text.length, RichMarkKind.RULE) }

        fun pageBreak() { marks += RichMark(text.length, RichMarkKind.PAGE_BREAK) }

        fun span(start: Int, end: Int, kind: RichSpanKind, scale: Int = RichBlock.NORMAL_FONT_SCALE_STEPS) {
            spans += RichSpan(start, end, kind, scaleSteps = scale)
        }

        fun index(): RichLayoutIndex = RichLayoutIndex(
            RichTextLayout(
                textUtf16Length = text.length,
                textSha256 = "0".repeat(64),
                blocks = blocks,
                spans = spans.sortedWith(compareBy({ it.start }, { -it.end })),
                objects = objects,
                marks = marks,
            ),
        )
    }

    private class Env(val measurer: TextMeasurer, val density: Density) {
        val style = TextStyle(fontSize = 18.sp, lineHeight = 28.sp, letterSpacing = 0.12.sp)
        fun geometry(width: Int = 600, height: Int = 800): RichPageGeometry =
            RichPageGeometry(NovelPageGeometry(measurer, style, width, height), density)
    }

    private fun <T> withEnv(density: Float = 1f, body: (Env) -> T): T {
        var result: T? = null
        rule.setContent {
            val measurer = rememberTextMeasurer()
            val d = Density(density, LocalDensity.current.fontScale)
            result = remember { body(Env(measurer, d)) }
        }
        rule.waitForIdle()
        @Suppress("UNCHECKED_CAST")
        return result as T
    }

    private fun pagesOf(book: Book, geometry: RichPageGeometry): List<NovelVisualPage.Rich> {
        val text = book.text.toString()
        val pages = paginateRichNovelContent(text, book.index(), geometry)
        return pages.map { assertIs<NovelVisualPage.Rich>(it) }
    }

    private fun assertTiles(pages: List<NovelVisualPage>, length: Int) {
        assertEquals(0, pages.first().sourceStartUtf16)
        assertEquals(length, pages.last().sourceEndUtf16)
        pages.zipWithNext().forEach { (a, b) -> assertEquals(a.sourceEndUtf16, b.sourceStartUtf16, "pages meet") }
        pages.forEach { assertTrue(it.sourceStartUtf16 <= it.sourceEndUtf16) }
    }

    private fun mixedBook(): Book = Book().apply {
        heading("第一章　開始")
        repeat(30) { paragraph(prose.repeat(3), indent = 4) }
        picture(0, RichPlacement.PAGE, 1600, 2400)
        heading("第二章　插圖", 2)
        paragraph("前文。".repeat(10))
        picture(1, RichPlacement.BLOCK, 400, 200)
        item("第一項", ordered = true, number = 1)
        item("第二項", ordered = true, number = 2)
        item("子項目", depth = 2)
        quote(prose.repeat(2))
        rule()
        pre("  code line  ")
        pageBreak()
        paragraph("新的一頁。")
        repeat(10) { paragraph(prose.repeat(5), align = RichAlign.JUSTIFY) }
    }

    @Test
    fun everyCharacterIsOnOnePageAndThePagesTileTheText() {
        withEnv { env ->
            val book = mixedBook()
            val pages = pagesOf(book, env.geometry())
            assertTrue(pages.size > 8, "${pages.size} pages")
            assertTiles(pages, book.text.length)
            // Every non-space character lies in exactly one page's range, and a position's page holds it.
            val text = book.text.toString()
            text.indices.filter { !text[it].isWhitespace() }.forEach { offset ->
                val index = novelPageIndexForOffset(pages, offset)
                assertTrue(offset >= pages[index].sourceStartUtf16 && offset < pages[index].sourceEndUtf16, "offset $offset")
            }
        }
    }

    @Test
    fun aPageIsNeverTallerThanItsHeightAndWhatIsMeasuredIsWhatIsDrawn() {
        withEnv(density = 2f) { env ->
            val geometry = env.geometry(width = 720, height = 1000)
            pagesOf(mixedBook(), geometry).forEach { page ->
                val used = page.items.sumOf { it.gapBeforePx + itemHeight(it) }
                assertTrue(used <= geometry.pageHeightPx, "a page of $used px in ${geometry.pageHeightPx}")
                page.items.filterIsInstance<RichPageItem.TextRun>().forEach { run ->
                    // The text laid out again as the page draws it (the same style and the same width) is the height measured.
                    val again = env.measurer.measure(run.text, run.style, softWrap = true, constraints = Constraints(maxWidth = run.widthPx))
                    assertTrue(abs(again.size.height - run.heightPx) <= 1, "measured ${run.heightPx}, drawn ${again.size.height}")
                }
            }
        }
    }

    private fun itemHeight(item: RichPageItem): Int = when (item) {
        is RichPageItem.TextRun -> item.heightPx
        is RichPageItem.Picture -> item.slotHeightPx
        is RichPageItem.Placeholder -> item.heightPx
        is RichPageItem.Rule -> item.heightPx
        is RichPageItem.Table -> item.heightPx
    }

    @Test
    fun aParagraphLongerThanAPageContinuesOnTheNextOneWithoutItsIndentOrAGap() {
        withEnv { env ->
            val book = Book().apply {
                paragraph("開頭。")
                paragraph(prose.repeat(60), indent = 4, before = 2)
                paragraph("結尾。")
            }
            val pages = pagesOf(book, env.geometry())
            assertTrue(pages.size >= 3)
            val runs = pages.flatMap { it.items }.filterIsInstance<RichPageItem.TextRun>().filter { it.text.text != "開頭。" && it.text.text != "結尾。" }
            assertTrue(runs.size >= 3)
            assertEquals(prose.repeat(60), runs.joinToString("") { it.text.text })
            // The first fragment has the paragraph's indent and the gap before it; the others have neither.
            assertTrue(runs.first().style.textIndent!!.firstLine.value > 0f)
            assertTrue(runs.first().gapBeforePx > 0)
            runs.drop(1).forEach { run ->
                assertEquals(0f, run.style.textIndent?.firstLine?.value ?: 0f)
                assertEquals(0, run.gapBeforePx)
            }
            assertTiles(pages, book.text.length)
        }
    }

    @Test
    fun aHeadingIsLargerAndBoldAndAListItemHasItsMarkerAndAQuoteItsRule() {
        withEnv { env ->
            val book = Book().apply {
                heading("大標題", 1)
                heading("小標題", 3)
                paragraph("正文。")
                item("甲", ordered = true, number = 3)
                item("乙")
                item("丙", depth = 2)
                quote("引言")
                pre("fixed")
            }
            val runs = pagesOf(book, env.geometry()).single().items.filterIsInstance<RichPageItem.TextRun>()
            val sizes = runs.associate { it.text.text to it.style.fontSize.value }
            assertEquals(18f * 1.6f, sizes.getValue("大標題"), 0.01f)
            assertEquals(18f * 1.25f, sizes.getValue("小標題"), 0.01f)
            assertEquals(18f, sizes.getValue("正文。"), 0.01f)
            assertEquals(FontWeight.Bold, runs.first { it.text.text == "大標題" }.style.fontWeight)
            assertNull(runs.first { it.text.text == "正文。" }.style.fontWeight)
            assertEquals(listOf("3.", "•", "◦"), runs.mapNotNull { it.marker })
            assertTrue(runs.first { it.text.text == "引言" }.quoted)
            assertTrue(runs.first { it.text.text == "甲" }.leftPx > 0)
            assertTrue(runs.first { it.text.text == "fixed" }.style.fontFamily != null)
        }
    }

    @Test
    fun emphasisSuperscriptAndSizeAreSpansOfTheTextThatShowsThem() {
        withEnv { env ->
            val book = Book()
            val start = book.paragraph("粗體斜體上標小字")
            book.span(start, start + 2, RichSpanKind.STRONG)
            book.span(start + 2, start + 4, RichSpanKind.EMPHASIS)
            book.span(start + 4, start + 6, RichSpanKind.SUPERSCRIPT)
            book.span(start + 6, start + 8, RichSpanKind.SMALL, scale = 14)
            book.span(start, start + 8, RichSpanKind.RUBY)
            val run = pagesOf(book, env.geometry()).single().items.filterIsInstance<RichPageItem.TextRun>().single()
            val kinds = run.text.spanStyles.map { it.start to it.end }
            assertEquals(listOf(0 to 2, 2 to 4, 4 to 6, 6 to 8), kinds)
            assertEquals(FontWeight.Bold, run.text.spanStyles[0].item.fontWeight)
            assertNotNull(run.text.spanStyles[1].item.fontStyle)
            assertNotNull(run.text.spanStyles[2].item.baselineShift)
            assertEquals(18f * 0.7f, run.text.spanStyles[3].item.fontSize.value, 0.01f)
        }
    }

    @Test
    fun anAlignmentAndAnIndentAreTheBlocks() {
        withEnv { env ->
            val book = Book().apply {
                paragraph("置中", align = RichAlign.CENTER)
                paragraph("靠右", align = RichAlign.END)
                paragraph("兩端對齊的文字。".repeat(30), align = RichAlign.JUSTIFY, indent = 4)
            }
            val runs = pagesOf(book, env.geometry()).flatMap { it.items }.filterIsInstance<RichPageItem.TextRun>()
            assertEquals(TextAlign.Center, runs[0].style.textAlign)
            assertEquals(TextAlign.End, runs[1].style.textAlign)
            assertEquals(TextAlign.Justify, runs[2].style.textAlign)
            assertEquals(18f * 2f, runs[2].style.textIndent!!.firstLine.value, 0.01f)
        }
    }

    @Test
    fun aRuleIsDrawnAndAPageBreakStartsANewPage() {
        withEnv { env ->
            val book = Book().apply {
                paragraph("之前")
                rule()
                paragraph("之後")
                pageBreak()
                paragraph("下一頁")
            }
            val pages = pagesOf(book, env.geometry())
            assertEquals(2, pages.size)
            assertEquals(listOf("TextRun", "Rule", "TextRun"), pages[0].items.map { it::class.simpleName })
            assertEquals("下一頁", (pages[1].items.single() as RichPageItem.TextRun).text.text)
            assertEquals(book.text.indexOf("下一頁"), pages[1].sourceStartUtf16)
            assertTiles(pages, book.text.length)
        }
    }

    @Test
    fun aPlateHasAPageToItselfAndAPictureBetweenTheLinesWaitsForRoomOrFollowsTheText() {
        withEnv { env ->
            val geometry = env.geometry()
            val book = Book().apply {
                paragraph("在插圖之前。")
                picture(0, RichPlacement.PAGE, 1000, 1500)
                paragraph("在插圖之後。")
                picture(1, RichPlacement.BLOCK, 300, 100)
                picture(2, RichPlacement.BLOCK, 3000, 3000)
                picture(3, RichPlacement.BLOCK, 100, 100, RichObjectKind.VECTOR)
            }
            val pages = pagesOf(book, geometry)
            val plate = pages.first { it.fullPage }
            val picture = plate.items.single() as RichPageItem.Picture
            assertEquals(0, picture.imageIndex)
            assertEquals(geometry.pageHeightPx, picture.slotHeightPx)
            assertTrue(picture.widthPx <= geometry.columnPx && picture.heightPx <= geometry.pageHeightPx)
            assertEquals(book.text.indexOf("￼"), plate.sourceStartUtf16)
            // The text before and after it are on other pages; the small picture is among the text after it.
            assertTrue(pages.indexOf(plate) in 1 until pages.lastIndex)
            val after = pages[pages.indexOf(plate) + 1]
            assertTrue(after.items.any { it is RichPageItem.Picture && it.imageIndex == 1 && it.heightPx == 100 && it.slotHeightPx == 100 })
            // A picture that would be over 60 % of the page takes one, and a vector drawing is a placeholder box.
            assertTrue(pages.any { page -> page.fullPage && (page.items.single() as RichPageItem.Picture).imageIndex == 2 })
            assertTrue(pages.flatMap { it.items }.any { it is RichPageItem.Placeholder && it.kind == RichObjectKind.VECTOR })
            assertTiles(pages, book.text.length)
        }
    }

    @Test
    fun pictureSizesFollowTheColumnTheDensityAndThePage() {
        fun size(placement: RichPlacement, width: Int, height: Int, density: Float = 1f) =
            richPictureSize(RichObject(0, RichObjectKind.IMAGE, 0, placement, width, height), columnPx = 600, pageHeightPx = 800, density = density)
        // Small: its own size. Wider than the column: the column's width. Density turns picture pixels into screen pixels.
        assertEquals(300 to 100, size(RichPlacement.BLOCK, 300, 100).let { it.widthPx to it.heightPx })
        assertEquals(600 to 300, size(RichPlacement.BLOCK, 1200, 600).let { it.widthPx to it.heightPx })
        assertEquals(600 to 300, size(RichPlacement.BLOCK, 200, 100, density = 3f).let { it.widthPx to it.heightPx })
        // Taller than 60 % of the page: the page's.
        size(RichPlacement.BLOCK, 600, 600).also { assertTrue(it.fullPage); assertEquals(600, it.widthPx); assertEquals(600, it.heightPx) }
        size(RichPlacement.BLOCK, 300, 600).also { assertTrue(it.fullPage); assertEquals(400, it.widthPx); assertEquals(800, it.heightPx) }
        // A plate is fitted to the page, larger than it is.
        size(RichPlacement.PAGE, 100, 100).also { assertTrue(it.fullPage); assertEquals(600, it.widthPx); assertEquals(600, it.heightPx) }
        size(RichPlacement.PAGE, 100, 400).also { assertEquals(200, it.widthPx); assertEquals(800, it.heightPx) }
        // No size known: 4:3 of the column, and a plate fills the page.
        size(RichPlacement.BLOCK, 0, 0).also { assertEquals(600, it.widthPx); assertEquals(450, it.heightPx) }
    }

    @Test
    fun sectionsOfALongTextMeetAtTheirStartsAndEachIsLaidOutByItself() {
        withEnv { env ->
            val book = mixedBook()
            val index = book.index()
            val text = book.text.toString()
            val geometry = env.geometry()
            // Cut at line starts (as the reader's sections are), each section is laid out as if it began the text.
            val cuts = listOf(0, text.indexOf("第二章"), text.indexOf("新的一頁"), text.length)
            val sections = cuts.zipWithNext().map { (from, to) ->
                RichNovelPageSteps(text, index, from, to, geometry).also { it.stepToTheEnd() }.pages
            }
            sections.forEachIndexed { number, pages ->
                assertEquals(cuts[number], pages.first().sourceStartUtf16)
                assertEquals(cuts[number + 1], pages.last().sourceEndUtf16)
                pages.zipWithNext().forEach { (a, b) -> assertEquals(a.sourceEndUtf16, b.sourceStartUtf16) }
            }
            // Laying a section out twice gives the same pages.
            val again = RichNovelPageSteps(text, index, cuts[1], cuts[2], geometry).also { it.stepToTheEnd() }.pages
            assertEquals(sections[1].map { it.sourceStartUtf16 to it.sourceEndUtf16 }, again.map { it.sourceStartUtf16 to it.sourceEndUtf16 })
        }
    }

    @Test
    fun aSectionThatBeginsInsideABlockContinuesIt() {
        withEnv { env ->
            val book = Book().apply { paragraph(prose.repeat(40), indent = 4) }
            val text = book.text.toString()
            val cut = 300
            val pages = RichNovelPageSteps(text, book.index(), cut, text.length, env.geometry()).also { it.stepToTheEnd() }.pages
            val first = (pages.first() as NovelVisualPage.Rich).items.first() as RichPageItem.TextRun
            assertEquals(text.substring(cut, cut + 10), first.text.text.take(10))
            // The paragraph's own indent belongs to where it begins, which this section does not hold.
            assertEquals(0f, first.style.textIndent?.firstLine?.value ?: 0f)
            assertEquals(cut, pages.first().sourceStartUtf16)
        }
    }

    @Test
    fun aDamagedBlockOutsideTheSectionIsNeverLaidOut() {
        withEnv { env ->
            val book = Book().apply { paragraph("甲"); paragraph("乙"); paragraph("丙") }
            val text = book.text.toString()
            val steps = RichNovelPageSteps(text, book.index(), 2, 4, env.geometry())
            steps.stepToTheEnd()
            val runs = steps.pages.flatMap { (it as NovelVisualPage.Rich).items }.filterIsInstance<RichPageItem.TextRun>()
            assertEquals(listOf("乙"), runs.map { it.text.text })
        }
    }
}
