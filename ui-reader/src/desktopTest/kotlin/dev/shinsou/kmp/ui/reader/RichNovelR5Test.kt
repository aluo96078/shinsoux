package dev.shinsou.kmp.ui.reader

import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import dev.shinsou.kmp.domain.content.RichEmphasisStyle
import dev.shinsou.kmp.domain.content.RichSpanKind
import org.junit.Rule
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The reader's rich text features of docs/architecture/0010 stage R5, with the desktop's real text measuring: ruby and emphasis marks,
 * pictures in a line, tables across pages, links and notes.
 */
class RichNovelR5Test {
    @get:Rule
    val rule = createComposeRule()

    private fun geometry(env: VerticalTestEnv, width: Int = 600, height: Int = 800): RichPageGeometry =
        RichPageGeometry(NovelPageGeometry(env.measurer, env.style, width, height), env.density)

    private fun pagesOf(book: TestBook, geometry: RichPageGeometry): List<NovelVisualPage.Rich> =
        paginateRichNovelContent(book.text.toString(), book.index(), geometry).map { assertIs<NovelVisualPage.Rich>(it) }

    private fun assertTiles(pages: List<NovelVisualPage>, length: Int) {
        assertEquals(0, pages.first().sourceStartUtf16)
        assertEquals(length, pages.last().sourceEndUtf16)
        pages.zipWithNext().forEach { (a, b) -> assertEquals(a.sourceEndUtf16, b.sourceStartUtf16, "pages meet") }
    }

    private fun measured(env: VerticalTestEnv, run: RichPageItem.TextRun): TextLayoutResult = env.measurer.measure(
        run.text,
        run.style,
        softWrap = true,
        placeholders = run.run.placeholders,
        constraints = Constraints(maxWidth = run.widthPx),
    )

    // ---- ruby and emphasis marks ----

    @Test
    fun aLineWithRubyIsTallerAndIsMeasuredAsItIsDrawn() {
        rule.withVerticalEnv { env ->
            val plain = TestBook().apply { paragraph(TEST_PROSE.repeat(2)) }
            val ruby = TestBook().apply {
                val start = paragraph(TEST_PROSE.repeat(2))
                ruby(start + 2, start + 4, "かんじ")
                ruby(start + 20, start + 22, "どく")
            }
            val withoutRuby = pagesOf(plain, geometry(env)).single().items.filterIsInstance<RichPageItem.TextRun>().single()
            val withRuby = pagesOf(ruby, geometry(env)).single().items.filterIsInstance<RichPageItem.TextRun>().single()
            assertTrue(withRuby.heightPx > withoutRuby.heightPx, "${withRuby.heightPx} > ${withoutRuby.heightPx}")
            // The room above a line is half an em, and the line is that much taller than the text's.
            val extra = withRuby.style.lineHeight.value - withoutRuby.style.lineHeight.value
            assertEquals(0.5f * withRuby.style.fontSize.value, extra, 0.01f)
            // What was measured is what is laid out again with the style the page draws in.
            assertTrue(abs(measured(env, withRuby).size.height - withRuby.heightPx) <= 1)
            assertEquals(2, withRuby.run.rubies.size)
        }
    }

    @Test
    fun aParagraphWithoutRubyIsSetExactlyAsBefore() {
        rule.withVerticalEnv { env ->
            val book = TestBook().apply { repeat(20) { paragraph(TEST_PROSE.repeat(3), indent = 2) } }
            val run = pagesOf(book, geometry(env)).flatMap { it.items }.filterIsInstance<RichPageItem.TextRun>().first()
            // No extra line room and no line height style for text that carries no ruby or marks.
            assertEquals(env.style.lineHeight.value, run.style.lineHeight.value, 0.01f)
            assertNull(run.style.lineHeightStyle.takeIf { it != androidx.compose.ui.text.style.LineHeightStyle.Default })
            assertTrue(run.run.rubies.isEmpty() && run.run.emphases.isEmpty() && run.run.inlineImages.isEmpty())
        }
    }

    @Test
    fun aReadingIsSharedAmongTheLinesItsBaseTextRunsOver() {
        assertEquals(listOf("かんじ"), richRubySplit("かんじ", listOf(5)))
        assertEquals(listOf("かん", "じ"), richRubySplit("かんじ", listOf(2, 1)))
        val parts = richRubySplit("あいうえおか", listOf(1, 3, 2))
        assertEquals("あいうえおか", parts.joinToString(""))
        assertEquals(3, parts.size)
        // Every character is in one part, in order, however the weights fall.
        listOf(listOf(1, 1, 1, 1), listOf(10, 1), listOf(1, 10, 1)).forEach { weights ->
            assertEquals("よみがな", richRubySplit("よみがな", weights).joinToString(""))
        }
    }

    @Test
    fun rubyOverCharactersThatRunOntoTwoLinesIsDrawnOnBoth() {
        rule.withVerticalEnv { env ->
            val book = TestBook().apply {
                val start = paragraph("日".repeat(9) + "漢字漢字漢字" + "日".repeat(9))
                ruby(start + 9, start + 15, "かんじかんじ")
            }
            val run = pagesOf(book, geometry(env, width = 220)).flatMap { it.items }.filterIsInstance<RichPageItem.TextRun>().first()
            val layout = measured(env, run)
            val boxes = richRubyBoxes(layout, run.run.rubies)
            assertTrue(layout.lineCount >= 2)
            assertEquals(2, boxes.size, "a ruby on two lines is two ruby texts")
            assertEquals("かんじかんじ", boxes.joinToString("") { it.text })
            // The two lie on different lines, each at the top of its own.
            assertTrue(boxes[0].top < boxes[1].top)
        }
    }

    @Test
    fun emphasisMarksAreOverTheMarkedCharactersAndNotOverRuby() {
        rule.withVerticalEnv { env ->
            val book = TestBook().apply {
                val start = paragraph("傍点のある文章です。")
                emphasis(start, start + 4, RichEmphasisStyle.SESAME)
                ruby(start + 2, start + 3, "てん")
            }
            val run = pagesOf(book, geometry(env)).flatMap { it.items }.filterIsInstance<RichPageItem.TextRun>().single()
            val boxes = richEmphasisBoxes(measured(env, run), run.run)
            // Four characters are marked, one has a ruby: three marks, each of the sesame dot.
            assertEquals(3, boxes.size)
            assertTrue(boxes.all { it.text == "﹅" })
            assertEquals("﹆", richEmphasisGlyph(RichEmphasisStyle.SESAME, filled = false))
            // A line with marks makes room for them as a line with ruby does.
            assertTrue(run.style.lineHeight.value > env.style.lineHeight.value)
        }
    }

    // ---- pictures in a line ----

    @Test
    fun aPictureInALineIsOneEmBigAndTheLineKeepsItsCharacters() {
        rule.withVerticalEnv { env ->
            val book = TestBook().apply { inlinePicture("前の文字", "後の文字", imageIndex = 3) }
            val run = pagesOf(book, geometry(env)).flatMap { it.items }.filterIsInstance<RichPageItem.TextRun>().single()
            assertEquals("前の文字￼後の文字", run.text.text)
            assertEquals(1, run.run.inlineImages.size)
            assertEquals(3, run.run.inlineImages.single().imageIndex)
            assertEquals(1, run.run.placeholders.size)
            val placeholder = run.run.placeholders.single()
            assertEquals(run.style.fontSize, placeholder.item.width)
            assertEquals(run.style.fontSize, placeholder.item.height)
            assertEquals(4, placeholder.start)
            // Measured with the placeholder, as it is drawn.
            assertTrue(abs(measured(env, run).size.height - run.heightPx) <= 1)
        }
    }

    // ---- tables ----

    private fun gridRows(count: Int, columns: Int = 3): List<List<String>> =
        listOf(List(columns) { "見出し$it" }) + (1 until count).map { row -> List(columns) { column -> "項目${row}の$column" } }

    @Test
    fun aLongTableContinuesOnTheNextPageByRowsWithItsHeadingRepeated() {
        rule.withVerticalEnv { env ->
            val book = TestBook().apply {
                paragraph("表の前の文。")
                table(gridRows(40))
                paragraph("表の後の文。")
            }
            val geometry = geometry(env, width = 600, height = 300)
            val pages = pagesOf(book, geometry)
            assertTiles(pages, book.text.length)
            val tables = pages.flatMap { it.items }.filterIsInstance<RichPageItem.Table>()
            assertTrue(tables.size >= 3, "${tables.size} table fragments")
            assertTrue(tables.none { it.plan.cards })
            // Every fragment after the first begins with the heading again; the first one does not repeat anything.
            assertEquals(0, tables.first().repeatedHeaderRows)
            tables.drop(1).forEach { assertEquals(1, it.repeatedHeaderRows) }
            // Each row is on one page, once: the rows that are not repeats add up to the table.
            assertEquals(40, tables.sumOf { it.rows.size - it.repeatedHeaderRows })
            // A page is never taller than its height, and the table is no wider than the page.
            pages.forEach { page ->
                val used = page.items.sumOf { it.gapBeforePx + itemHeightOf(it) }
                assertTrue(used <= geometry.pageHeightPx, "a page of $used px")
            }
            tables.forEach { assertTrue(it.plan.widthPx <= geometry.columnPx) }
            // Every cell's text is in the page ranges, once.
            val ranges = pages.map { it.sourceStartUtf16 until it.sourceEndUtf16 }
            val text = book.text.toString()
            Regex("項目\\d+の\\d").findAll(text).forEach { found ->
                assertEquals(1, ranges.count { found.range.first in it }, found.value)
            }
        }
    }

    private fun itemHeightOf(item: RichPageItem): Int = when (item) {
        is RichPageItem.TextRun -> item.heightPx
        is RichPageItem.Picture -> item.slotHeightPx
        is RichPageItem.Placeholder -> item.heightPx
        is RichPageItem.Rule -> item.heightPx
        is RichPageItem.Table -> item.heightPx
    }

    @Test
    fun aTableThatIsTooWideOrTooComplexIsReadAsCardsOfHeadingAndContent() {
        rule.withVerticalEnv { env ->
            val wide = TestBook().apply { table(gridRows(4, columns = 9)) }
            val linear = TestBook().apply { table(gridRows(4, columns = 3), linear = true) }
            val narrow = TestBook().apply { table(gridRows(4, columns = 4)) }
            listOf(wide to 600, linear to 600, narrow to 200).forEach { (book, width) ->
                val pages = pagesOf(book, geometry(env, width = width))
                assertTiles(pages, book.text.length)
                val table = pages.flatMap { it.items }.filterIsInstance<RichPageItem.Table>().first()
                assertTrue(table.plan.cards)
                // One card for each row after the heading, each a cell of the page's width.
                assertEquals(3, table.plan.rows.size)
                table.plan.rows.forEach { assertEquals(1, it.cells.size) }
                assertTrue(table.plan.rows.first().cells.single().text.text.startsWith("見出し0：項目1の0"))
                assertTrue(table.plan.rows.first().cells.single().text.text.contains("\n見出し1：項目1の1"))
            }
        }
    }

    @Test
    fun aTableWhoseColumnsFitIsAGridAsWideAsItsContentAtMost() {
        rule.withVerticalEnv { env ->
            val book = TestBook().apply { table(gridRows(3, columns = 3)) }
            val table = pagesOf(book, geometry(env)).flatMap { it.items }.filterIsInstance<RichPageItem.Table>().single()
            assertFalse(table.plan.cards)
            assertEquals(3, table.rows.size)
            assertEquals(1, table.plan.headerRows)
            assertTrue(table.plan.widthPx in 1..600)
            // The cells of a row lie side by side from the left, and add up to the table's width.
            val cells = table.rows[1].cells
            assertEquals(listOf(0, 1, 2), cells.map { it.column })
            assertEquals(0, cells.first().xPx)
            assertEquals(table.plan.widthPx, cells.sumOf { it.widthPx })
            cells.zipWithNext().forEach { (a, b) -> assertEquals(a.xPx + a.widthPx, b.xPx) }
            assertTrue(table.rows.first().cells.all { it.header })
        }
    }

    @Test
    fun aTableCrossingTheEdgeOfASectionIsLaidOutAsTheLinesOfItsCells() {
        rule.withVerticalEnv { env ->
            val book = TestBook().apply {
                paragraph("前。")
                table(gridRows(3))
            }
            val text = book.text.toString()
            // A section that ends in the middle of the table: its cells are plain lines there.
            val cut = text.indexOf("項目2の0")
            val steps = RichNovelPageSteps(text, book.index(), 0, cut, geometry(env))
            steps.stepToTheEnd()
            val items = steps.pages.flatMap { (it as NovelVisualPage.Rich).items }
            assertTrue(items.none { it is RichPageItem.Table })
            assertTrue(items.any { it is RichPageItem.TextRun })
        }
    }

    // ---- links and notes ----

    @Test
    fun theLinkAtAnOffsetIsFoundAndAWebsiteLinkIsNot() {
        val book = TestBook().apply {
            val start = paragraph("参照は注1と外部のリンクです。")
            link(start + 3, start + 5, offset = 40, note = true)
            link(start + 2, start + 6, offset = 7, unitId = "other-unit")
            link(start + 8, start + 12, url = "https://example.invalid/")
        }
        val index = book.index()
        // The innermost link wins: the note reference inside the wider link.
        val note = assertNotNull(richLinkAt(index, 3))
        assertTrue(note.note)
        assertEquals(40, note.offset)
        val outer = assertNotNull(richLinkAt(index, 2))
        assertEquals("other-unit", outer.unitId)
        assertEquals(7, outer.offset)
        assertNull(richLinkAt(index, 9), "a link to another website is not opened")
        assertNull(richLinkAt(index, 0))
        assertNull(richLinkAt(index, 100))
    }

    @Test
    fun aNoteIsTheTextOfItsLine() {
        val book = TestBook().apply {
            paragraph("本文。")
            paragraph("注1　これは註腳の本文です。￼")
        }
        val text = book.text.toString()
        val offset = text.indexOf("注1")
        assertEquals("注1　これは註腳の本文です。", richNoteText(text, book.index(), offset))
        assertEquals("", richNoteText(text, book.index(), text.length + 50))
    }

    @Test
    fun aTapOnALinkIsFoundInTheRunAndOutsideItIsNot() {
        rule.withVerticalEnv { env ->
            val book = TestBook().apply {
                val start = paragraph("参照は注1と書いてあります。続きの文章がしばらく続きます。")
                link(start + 3, start + 5, offset = 99)
            }
            val index = book.index()
            val run = pagesOf(book, geometry(env)).flatMap { it.items }.filterIsInstance<RichPageItem.TextRun>().single()
            val layout = measured(env, run)
            val inside = layout.getBoundingBox(3).center
            val target = assertNotNull(richLinkInRun(layout, run, index, inside))
            assertEquals(99, target.offset)
            assertNull(richLinkInRun(layout, run, index, layout.getBoundingBox(10).center))
            // Past the end of the line is no character.
            assertNull(richLinkInRun(layout, run, index, Offset(layout.size.width - 1f, layout.getBoundingBox(0).center.y)))
        }
    }

    @Test
    fun aTapOnALinkIsTheLinksAndNoPageTurnWhileATapElsewhereIsThePages() {
        val book = TestBook().apply {
            val start = paragraph("参照は注1と書いてあります。続きの文章がしばらく続きます。")
            link(start + 3, start + 5, offset = 99)
        }
        var links = mutableListOf<RichLinkTarget>()
        var linkCenter = Offset.Zero
        val taps = mutableIntStateOf(0)
        rule.setContent {
            val measurer = androidx.compose.ui.text.rememberTextMeasurer()
            val density = LocalDensity.current
            val style = androidx.compose.ui.text.TextStyle(fontSize = androidx.compose.ui.unit.TextUnit(20f, androidx.compose.ui.unit.TextUnitType.Sp), lineHeight = androidx.compose.ui.unit.TextUnit(34f, androidx.compose.ui.unit.TextUnitType.Sp), color = NOVEL_READER_TEXT)
            val geometry = remember { RichPageGeometry(NovelPageGeometry(measurer, style, 600, 400), density) }
            val page = remember { paginateRichNovelContent(book.text.toString(), book.index(), geometry).single() as NovelVisualPage.Rich }
            val content = remember { RichNovelContent(book.layout(), emptyList()) { ByteArray(0) } }
            val run = page.items.filterIsInstance<RichPageItem.TextRun>().single()
            linkCenter = remember {
                measurer.measure(run.text, run.style, constraints = Constraints(maxWidth = run.widthPx)).getBoundingBox(3).center
            }
            CompositionLocalProvider(LocalRichNovelContent provides content, LocalRichLinkHandler provides { links += it }) {
                // The page's own tap zones, as the pagers have them around the page.
                Box(Modifier.size(600.dp, 400.dp).pointerInput(Unit) { detectTapGestures { taps.intValue++ } }) {
                    RichNovelPage(page, 600.dp)
                }
            }
        }
        rule.waitForIdle()
        rule.onRoot().performTouchInput { click(linkCenter) }
        rule.waitForIdle()
        assertEquals(1, links.size)
        assertEquals(99, links.single().offset)
        assertEquals(0, taps.intValue, "the page did not see a tap on a link")
        rule.onRoot().performTouchInput { click(Offset(300f, 300f)) }
        rule.waitForIdle()
        assertEquals(1, links.size)
        assertEquals(1, taps.intValue)
    }

    // ---- the existing kinds still draw ----

    @Test
    fun spansThatAreDrawnOverTheTextAreNotTextStyles() {
        val ruby = dev.shinsou.kmp.domain.content.RichSpan(0, 2, RichSpanKind.RUBY, text = "よみ")
        val link = dev.shinsou.kmp.domain.content.RichSpan(0, 2, RichSpanKind.LINK, ref = 0)
        val base = androidx.compose.ui.text.TextStyle()
        assertNull(richSpanStyle(ruby, base))
        assertEquals(androidx.compose.ui.text.style.TextDecoration.Underline, richSpanStyle(link, base)?.textDecoration)
    }
}
