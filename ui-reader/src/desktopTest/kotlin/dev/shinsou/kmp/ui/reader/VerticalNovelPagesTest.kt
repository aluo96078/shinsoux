package dev.shinsou.kmp.ui.reader

import androidx.compose.ui.test.junit4.createComposeRule
import dev.shinsou.kmp.domain.content.RichAlign
import dev.shinsou.kmp.domain.content.RichBlock
import dev.shinsou.kmp.domain.content.RichBlockKind
import dev.shinsou.kmp.domain.content.RichEmphasisStyle
import dev.shinsou.kmp.domain.content.RichPlacement
import dev.shinsou.kmp.domain.content.RichSpanKind
import dev.shinsou.kmp.domain.content.RichWritingMode
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Vertical pages with the desktop's real text measuring (docs/architecture/0010 section 3.12.8): every character on exactly one
 * page, nothing outside its page, columns that do not overlap, tables and pictures on pages of their own, and where a tap lands.
 */
class VerticalNovelPagesTest {
    @get:Rule
    val rule = createComposeRule()

    private fun horizontal(env: VerticalTestEnv, width: Int, height: Int): RichPageGeometry =
        RichPageGeometry(NovelPageGeometry(env.measurer, env.style, width, height), env.density)

    private val sizes = listOf(
        Triple(16f, 360, 480),
        Triple(20f, 330, 700),
        Triple(28f, 520, 900),
        Triple(36f, 240, 400),
    )

    private fun plainCorpus(): List<String> = listOf(
        (1..40).joinToString("\n") { TEST_JAPANESE },
        "あ".repeat(900) + "\n" + "句読点なしの長い一行".repeat(60),
        (1..30).joinToString("\n") { "第${it}話　2026年${it}月のABC${it}、!? です。「」。" },
        "短い。\n\n\n間に空行。\n" + "。".repeat(30) + "\n" + "「".repeat(25),
        "Latin only text that has to be turned and broken at its spaces. ".repeat(40),
        "前の文\n![絵](https://example.invalid/a.png)\n後の文\n".repeat(3),
    )

    private fun richCorpus(): TestBook = TestBook().apply {
        heading("第一章　はじまり", 1)
        repeat(12) { paragraph(TEST_JAPANESE, indent = 2) }
        val start = paragraph("漢字にふりがなと傍点があります。第12話、2026年。", indent = 2)
        ruby(start + 0, start + 2, "かんじ")
        emphasis(start + 8, start + 10, RichEmphasisStyle.DOT)
        tcy(start + 14, start + 16)
        paragraph("署名", align = RichAlign.END)
        rule()
        item("一つ目", ordered = true, number = 1)
        item("二つ目の項目は少し長めの文章でもよいものです。", ordered = true, number = 2)
        quote(TEST_JAPANESE)
        table(listOf(listOf("名前", "値"), listOf("甲", "一"), listOf("乙", "二")))
        paragraph("表のあとの文。".repeat(20))
        pre("  code  ")
        paragraph("横書きの区画のあとの文。")
        picture(0, RichPlacement.PAGE, 800, 1200)
        pageBreak()
        paragraph("新しい頁の文。".repeat(30))
        inlinePicture("外字", "のある行。", 1)
        heading("第二章", 1)
        repeat(8) { paragraph(TEST_JAPANESE.repeat(2)) }
    }

    private fun assertTiles(pages: List<NovelVisualPage>, length: Int) {
        assertEquals(0, pages.first().sourceStartUtf16)
        assertEquals(length, pages.last().sourceEndUtf16)
        pages.zipWithNext().forEach { (a, b) -> assertEquals(a.sourceEndUtf16, b.sourceStartUtf16, "pages meet") }
        pages.forEach { assertTrue(it.sourceStartUtf16 <= it.sourceEndUtf16) }
    }

    /** How many glyphs of vertical pages cover each character of the text. */
    private fun coverage(pages: List<NovelVisualPage>, length: Int): IntArray {
        val counts = IntArray(length)
        pages.filterIsInstance<NovelVisualPage.Vertical>().forEach { page ->
            page.columns.flatMap { it.glyphs }.forEach { glyph ->
                for (at in glyph.sourceStart until glyph.sourceEnd) counts[at]++
            }
        }
        return counts
    }

    @Test
    fun everyCharacterOfAPlainTextIsOnOnePageWhateverTheSizes() {
        sizes.forEach { (em, width, height) ->
            val results = rule.withVerticalEnv(em = em) { env ->
                plainCorpus().map { text -> text to paginateVerticalPlain(text, env.metrics(width, height, em)) }
            }
            results.forEach { (text, pages) ->
                assertTiles(pages, text.length)
                // Markup the text is shown without (an image marker) is not set; every other character is in a glyph, once.
                val counts = coverage(pages, text.length)
                val images = Regex("!\\[[^\\]]*]\\([^)]*\\)").findAll(text).map { it.range }.toList()
                text.indices.filter { !text[it].isWhitespace() && images.none { range -> it in range } }.forEach { at ->
                    assertEquals(1, counts[at], "character $at of a text of ${text.length} at $em")
                }
                // The page that holds an offset says so.
                text.indices.filter { !text[it].isWhitespace() }.forEach { at ->
                    val page = pages[novelPageIndexForOffset(pages, at)]
                    assertTrue(at >= page.sourceStartUtf16 && at < page.sourceEndUtf16, "offset $at")
                }
            }
        }
    }

    @Test
    fun aSupplementaryTurnedCharacterWiderThanThePageDoesNotRecurseForever() {
        // U+1D400 (a surrogate pair) is turned; a page far shorter than it is wide must still set it as one unit.
        val text = "\uD835\uDC00\uD835\uDC01\uD835\uDC02\n"
        val pages = rule.withVerticalEnv(em = 40f) { env -> paginateVerticalPlain(text, env.metrics(200, 3, 40f)) }
        assertTiles(pages, text.length)
    }

    @Test
    fun everyCharacterOfARichTextIsOnOnePageWhateverTheSizes() {
        sizes.forEach { (em, width, height) ->
            rule.withVerticalEnv(em = em) { env ->
                val book = richCorpus()
                val text = book.text.toString()
                val pages = paginateVerticalRich(text, book.index(RichWritingMode.VERTICAL_RL), horizontal(env, width, height), env.metrics(width, height, em))
                assertTiles(pages, text.length)
                val counts = coverage(pages, text.length)
                // A character is on the page whose range holds it, and is in a vertical glyph once, or in a horizontal page not at all.
                text.indices.filter { !text[it].isWhitespace() }.forEach { at ->
                    val page = pages[novelPageIndexForOffset(pages, at)]
                    assertTrue(at >= page.sourceStartUtf16 && at < page.sourceEndUtf16, "offset $at")
                    when (page) {
                        is NovelVisualPage.Vertical -> assertEquals(1, counts[at], "character $at at $em")
                        else -> assertEquals(0, counts[at], "character $at at $em is on a horizontal page")
                    }
                }
            }
        }
    }

    @Test
    fun aTableCodeAndAPictureAreHorizontalPagesBetweenVerticalOnes() {
        rule.withVerticalEnv { env ->
            val book = richCorpus()
            val text = book.text.toString()
            val pages = paginateVerticalRich(text, book.index(RichWritingMode.VERTICAL_RL), horizontal(env, 330, 700), env.metrics(330, 700))
            val table = pages.first { page -> page is NovelVisualPage.Rich && page.items.any { it is RichPageItem.Table } }
            // The table has pages to itself: they hold nothing but the table's own range.
            assertTrue(table.sourceStartUtf16 <= text.indexOf("甲") && table.sourceEndUtf16 > text.indexOf("乙"))
            val tablePosition = pages.indexOf(table)
            assertIs<NovelVisualPage.Vertical>(pages[tablePosition - 1])
            assertTrue(pages.drop(tablePosition + 1).any { it is NovelVisualPage.Vertical }, "vertical goes on after it")
            assertTrue(pages.any { page -> page is NovelVisualPage.Rich && page.items.any { it is RichPageItem.TextRun && it.text.text.contains("code") } })
            assertTrue(pages.any { page -> page is NovelVisualPage.Rich && page.fullPage }, "a plate is a page of its own")
        }
    }

    @Test
    fun aForcedPageBreakBeginsANewPageAndARuleIsAColumn() {
        rule.withVerticalEnv { env ->
            val book = TestBook().apply {
                paragraph("前の段落です。")
                rule()
                paragraph("線のあとの段落です。")
                pageBreak()
                paragraph("次の頁です。")
            }
            val text = book.text.toString()
            val pages = paginateVerticalRich(text, book.index(RichWritingMode.VERTICAL_RL), horizontal(env, 400, 500), env.metrics(400, 500))
            assertEquals(2, pages.size)
            val first = assertIs<NovelVisualPage.Vertical>(pages[0])
            assertEquals(listOf(false, true, false), first.columns.map { it.rule })
            assertEquals(text.indexOf("次の頁"), pages[1].sourceStartUtf16)
            assertTiles(pages, text.length)
        }
    }

    @Test
    fun aTextFileWithAPictureMarkerHasAPageForThePicture() {
        rule.withVerticalEnv { env ->
            val text = "前の文です。\n![絵](https://example.invalid/a.png)\n後の文です。\n"
            val pages = paginateVerticalPlain(text, env.metrics(400, 500))
            assertEquals(listOf("vertical", "image", "vertical"), pages.map { novelPageKind(it) })
            val image = assertIs<NovelVisualPage.Image>(pages[1])
            assertEquals("https://example.invalid/a.png", image.url)
            assertTiles(pages, text.length)
        }
    }

    @Test
    fun noGlyphIsOutsideItsPageAndColumnsDoNotOverlap() {
        sizes.forEach { (em, width, height) ->
            rule.withVerticalEnv(em = em) { env ->
                val book = richCorpus()
                val pages = paginateVerticalRich(book.text.toString(), book.index(RichWritingMode.VERTICAL_RL), horizontal(env, width, height), env.metrics(width, height, em)) +
                    paginateVerticalPlain(plainCorpus()[0], env.metrics(width, height, em))
                pages.filterIsInstance<NovelVisualPage.Vertical>().forEach { page ->
                    assertEquals(width, page.widthPx)
                    page.columns.zipWithNext().forEach { (a, b) ->
                        // From right to left, each column wholly left of the one before it.
                        assertTrue(a.xRight - a.pitch >= b.xRight, "columns overlap")
                    }
                    page.columns.forEach { column ->
                        assertTrue(column.xRight <= width, "a column right of the page")
                        // A page with more than one column keeps all of them in it; one column wider than the page is alone.
                        if (page.columns.size > 1) assertTrue(column.xRight - column.pitch >= 0, "a column left of the page")
                        // Ruby and marks are in the column's own room at its right.
                        column.annotations.forEach { assertTrue(column.annotationRoom > 0) }
                        column.glyphs.forEach { glyph ->
                            val bottom = glyph.y + glyph.advance
                            // Only a hanging mark goes below the column, by at most an em, into the margin.
                            assertTrue(bottom <= height || glyph.hanging && bottom <= height + glyph.sizePx, "a glyph below the page")
                            assertTrue(glyph.y >= 0)
                        }
                        column.glyphs.zipWithNext().forEach { (a, b) -> assertTrue(b.y >= a.y + a.advance - 0) }
                    }
                }
            }
        }
    }

    @Test
    fun aTapFindsTheCharacterUnderItAndRectsCoverTheCharactersOfARange() {
        rule.withVerticalEnv { env ->
            val text = (1..8).joinToString("\n") { TEST_JAPANESE }
            val page = assertIs<NovelVisualPage.Vertical>(paginateVerticalPlain(text, env.metrics(330, 700)).first())
            page.columns.forEach { column ->
                column.glyphs.forEach { glyph ->
                    val x = column.centerX
                    val y = glyph.y + glyph.advance / 2f
                    assertEquals(glyph.sourceStart, page.offsetAt(x, y), "the glyph at ${glyph.y}")
                }
            }
            // Outside every column, below the last glyph and right of the first column there is no character.
            assertNull(page.offsetAt(page.columns.first().xRight + 5f, 10f))
            assertNull(page.offsetAt(page.columns.first().centerX, page.heightPx - 0.5f).takeIf { page.columns.first().glyphs.last().y + page.columns.first().glyphs.last().advance < page.heightPx - 1 })
            // The rectangles of a range are one for each column it is in, over the glyphs of the range.
            val firstColumn = page.columns.first()
            val a = firstColumn.glyphs[2]
            val b = firstColumn.glyphs[5]
            val rects = page.rectsFor(a.sourceStart, b.sourceEnd)
            assertEquals(1, rects.size)
            assertEquals(a.y.toFloat(), rects.single().top)
            assertEquals((b.y + b.advance).toFloat(), rects.single().bottom)
            assertEquals(firstColumn.xRight.toFloat(), rects.single().right)
            val across = page.rectsFor(firstColumn.sourceStart, page.columns[1].sourceEnd)
            assertEquals(2, across.size)
        }
    }

    @Test
    fun aLinkInVerticalTextIsFoundByTheCharacterAtTheTap() {
        rule.withVerticalEnv { env ->
            val book = TestBook().apply {
                val start = paragraph("参照は注1と書いてあります。")
                link(start + 3, start + 5, offset = 55)
            }
            val text = book.text.toString()
            val page = assertIs<NovelVisualPage.Vertical>(
                paginateVerticalRich(text, book.index(RichWritingMode.VERTICAL_RL), horizontal(env, 400, 500), env.metrics(400, 500)).first(),
            )
            val glyph = page.columns.first().glyphs.first { it.sourceStart == 3 }
            val offset = assertNotNull(page.offsetAt(page.columns.first().centerX, glyph.y + glyph.advance / 2f))
            assertEquals(55, assertNotNull(richLinkAt(book.index(), offset)).offset)
            assertTrue(glyph.style.link && glyph.style.underline)
            val other = page.columns.first().glyphs.first { it.sourceStart == 8 }
            assertNull(richLinkAt(book.index(), assertNotNull(page.offsetAt(page.columns.first().centerX, other.y + 1f))))
        }
    }

    @Test
    fun theWritingDirectionOfTheBookIsReadFromItsLayoutAndSwitchingKeepsTheOffsetOnAPage() {
        rule.withVerticalEnv { env ->
            val book = richCorpus()
            val text = book.text.toString()
            val rich = book.index(RichWritingMode.VERTICAL_RL)
            val horizontalPages = paginateRichNovelContent(text, rich, horizontal(env, 600, 800))
            val verticalPages = paginateVerticalRich(text, rich, horizontal(env, 330, 700), env.metrics(330, 700))
            // From horizontal to vertical and back: wherever the reader is, the page of the other layout that holds that offset holds it.
            horizontalPages.forEach { page ->
                val offset = page.sourceStartUtf16
                if (offset >= text.length) return@forEach
                val vertical = verticalPages[novelPageIndexForOffset(verticalPages, offset)]
                assertTrue(offset >= vertical.sourceStartUtf16 && offset < vertical.sourceEndUtf16 || text[offset].isWhitespace())
                val back = horizontalPages[novelPageIndexForOffset(horizontalPages, vertical.sourceStartUtf16)]
                assertTrue(vertical.sourceStartUtf16 >= back.sourceStartUtf16 && vertical.sourceStartUtf16 <= back.sourceEndUtf16)
                // The page the reader returns to is the one it left, or the one before it when the vertical page began earlier.
                assertTrue(back.sourceStartUtf16 <= offset)
            }
        }
    }

    @Test
    fun theHeadingAndFirstLineAreLaidOutAsTheLayoutSays() {
        rule.withVerticalEnv { env ->
            val book = TestBook().apply {
                heading("見出し", 1)
                paragraph("本文の段落です。", indent = 2, before = 2, after = 2)
                paragraph("署名", align = RichAlign.CENTER)
                item("項目", ordered = false)
                quote("引用の文です。")
            }
            val text = book.text.toString()
            val page = assertIs<NovelVisualPage.Vertical>(
                paginateVerticalRich(text, book.index(RichWritingMode.VERTICAL_RL), horizontal(env, 500, 500), env.metrics(500, 500)).single(),
            )
            val columns = page.columns
            assertEquals(5, columns.size)
            // The heading is bigger and bold; the paragraph's first column is indented and set off from its neighbours.
            assertTrue(columns[0].glyphs.first().sizePx > columns[1].glyphs.first().sizePx)
            assertTrue(columns[0].glyphs.first().style.bold)
            assertEquals(20, columns[1].glyphs.first().y, "two half-em steps of indent")
            assertTrue(columns[0].xRight - columns[0].pitch - columns[1].xRight >= 20)
            // A list item has its marker before its text, which is nowhere in the text; a quotation has its mark and is indented.
            assertEquals("•", columns[3].glyphs.first().text)
            assertEquals(columns[3].sourceStart, text.indexOf("項目"))
            assertTrue(columns[4].quoted && columns[4].headPx > 0)
            assertTrue(RichBlock(0, 1, RichBlockKind.PARAGRAPH).horizontalInVertical.not())
        }
    }

    @Test
    fun theGlyphCacheKeepsTheLayoutsOfTheCharactersAndForgetsTheOldestPastItsLimit() {
        rule.withVerticalEnv { env ->
            val cache = VerticalGlyphCache(env.measurer, env.style, capacity = 8)
            val first = cache.layout(VerticalGlyphKey("あ", 20), env.density)
            assertTrue(first === cache.layout(VerticalGlyphKey("あ", 20), env.density))
            assertTrue(first !== cache.layout(VerticalGlyphKey("あ", 20, bold = true), env.density))
            "いうえおかきくけこ".forEach { cache.layout(VerticalGlyphKey(it.toString(), 20), env.density) }
            assertEquals(8, cache.size)
        }
    }

    @Test
    fun theTextOfAColumnIsTheSourceOfAGlyphAtItsMeasuredWidthForARotatedRun() {
        rule.withVerticalEnv { env ->
            val pages = paginateVerticalPlain("あHelloあ", env.metrics(300, 400))
            val glyph = assertIs<NovelVisualPage.Vertical>(pages.single()).columns.single().glyphs.first { it.kind == VerticalGlyphKind.ROTATED }
            assertEquals("Hello", glyph.text)
            assertTrue(glyph.advance > 20 && glyph.advance < 5 * 20)
            // What the engine measured is what the measurer says of the run.
            val measured = env.measurer.measure("Hello", env.style.copy(lineHeight = androidx.compose.ui.unit.TextUnit.Unspecified, letterSpacing = androidx.compose.ui.unit.TextUnit.Unspecified), softWrap = false, maxLines = 1).size.width
            assertEquals(measured, glyph.advance)
        }
    }

    private fun novelPageKind(page: NovelVisualPage): String = when (page) {
        is NovelVisualPage.Vertical -> "vertical"
        is NovelVisualPage.Image -> "image"
        is NovelVisualPage.Rich -> "rich"
        is NovelVisualPage.Text -> "text"
        is NovelVisualPage.Pending -> "pending"
    }

    @Test
    fun spansOfTheLayoutThatAreNotDrawnVerticallyAreLeftOut() {
        rule.withVerticalEnv { env ->
            val book = TestBook().apply {
                val start = paragraph("コードと強調と小さな文字。")
                span(start, start + 3, RichSpanKind.CODE)
                span(start + 4, start + 6, RichSpanKind.STRONG)
                span(start + 7, start + 10, RichSpanKind.SMALL, scale = 14)
            }
            val text = book.text.toString()
            val page = assertIs<NovelVisualPage.Vertical>(
                paginateVerticalRich(text, book.index(RichWritingMode.VERTICAL_RL), horizontal(env, 400, 500), env.metrics(400, 500)).single(),
            )
            val glyphs = page.columns.single().glyphs
            assertTrue(glyphs[4].style.bold && glyphs[5].style.bold && !glyphs[6].style.bold)
            // A smaller span has smaller cells, and a smaller advance.
            assertEquals(14, glyphs[7].sizePx)
            assertEquals(14, glyphs[7].advance)
            assertEquals(20, glyphs[0].sizePx)
        }
    }
}
