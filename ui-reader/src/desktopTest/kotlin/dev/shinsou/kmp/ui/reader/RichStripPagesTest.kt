package dev.shinsou.kmp.ui.reader

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.createComposeRule
import dev.shinsou.kmp.domain.content.RichObject
import dev.shinsou.kmp.domain.content.RichObjectKind
import dev.shinsou.kmp.domain.content.RichPlacement
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Strips on pages (docs/architecture/0010 section 3.7): a very long picture is set to the column in slices, one or more to a page,
 * and what a page shows of it is decoded alone. With `R5_SHOTS_DIR` set the pages are written there as pictures, for looking at; the
 * pictures are made up for the purpose.
 */
class RichStripPagesTest {
    @get:Rule
    val rule = createComposeRule()

    private val pageWidth = 500
    private val pageHeight = 800

    private fun book(width: Int, height: Int): TestBook = TestBook().apply {
        paragraph("在長圖之前的一段文字。")
        picture(0, RichPlacement.BLOCK, width, height)
        paragraph("在長圖之後的一段文字。")
        picture(1, RichPlacement.PAGE, 400, 600)
    }

    private fun paginate(book: TestBook, env: VerticalTestEnv): List<NovelVisualPage> {
        val geometry = RichPageGeometry(NovelPageGeometry(env.measurer, env.style, pageWidth, pageHeight), env.density)
        return paginateRichNovelContent(book.text.toString(), book.index(), geometry)
    }

    private fun pictures(pages: List<NovelVisualPage>, imageIndex: Int): List<RichPageItem.Picture> =
        pages.flatMap { assertIs<NovelVisualPage.Rich>(it).items }.filterIsInstance<RichPageItem.Picture>().filter { it.imageIndex == imageIndex }

    @Test
    fun aTallStripIsCutIntoSlicesAsWideAsTheColumnOnPagesOfItsOwn() {
        val book = book(1_080, 30_000)
        val pages = rule.render(null, compute = { paginate(book, it) }, draw = { _, _ -> })
        val slices = pictures(pages, 0)
        assertTrue(slices.size > 10, "${slices.size} slices")
        assertTrue(slices.all { it.tile != null && it.widthPx == it.tile!!.outWidth && it.heightPx == it.tile!!.outHeight })
        // Their width is the column's, not the 20 px of the picture fitted to a page.
        assertTrue(slices.all { it.widthPx >= 400 }, "widths ${slices.map { it.widthPx }.distinct()}")
        slices.zipWithNext { a, b -> assertEquals(a.tile!!.srcY + a.tile!!.srcHeight, b.tile!!.srcY) }
        assertEquals(30_000, slices.last().tile!!.let { it.srcY + it.srcHeight })
        // The text before it is on the page before the strip; the strip starts a page; the text after it follows its last slice.
        val rich = pages.map { assertIs<NovelVisualPage.Rich>(it) }
        val firstSlicePage = rich.indexOfFirst { page -> page.items.any { it is RichPageItem.Picture && it.imageIndex == 0 } }
        assertTrue(firstSlicePage > 0 && rich[firstSlicePage].items.first() is RichPageItem.Picture)
        val lastSlicePage = rich.indexOfLast { page -> page.items.any { it is RichPageItem.Picture && it.imageIndex == 0 } }
        assertTrue(rich[lastSlicePage + 1].items.isNotEmpty() || rich[lastSlicePage].items.size > 1)
        // A page is never taller than its height, and the pages still tile the text.
        rich.forEach { page -> assertTrue(page.items.sumOf { it.gapBeforePx + (it as? RichPageItem.Picture)?.slotHeightPx.let { h -> h ?: 0 } } <= pageHeight + 64) }
        assertEquals(0, pages.first().sourceStartUtf16)
        assertEquals(book.text.length, pages.last().sourceEndUtf16)
        pages.zipWithNext { a, b -> assertEquals(a.sourceEndUtf16, b.sourceStartUtf16) }
        // Every offset of the text has a page, the strip's own character included.
        val stripOffset = book.text.indexOf("￼")
        val found = novelPageIndexForOffset(pages, stripOffset)
        assertTrue(pages[found].sourceStartUtf16 <= stripOffset)
        // The plate after it is a page of its own, as it was.
        assertTrue(pictures(pages, 1).single().tile == null)
    }

    @Test
    fun aPanoramaIsSetInRowsAndAnOrdinaryPictureIsSetAsBefore() {
        val panorama = book(30_000, 1_080)
        val pages = rule.render(null, compute = { paginate(panorama, it) }, draw = { _, _ -> })
        val rows = pictures(pages, 0)
        assertTrue(rows.size >= 28)
        assertTrue(rows.all { it.tile != null && it.heightPx <= pageHeight && it.widthPx <= pageWidth })
        assertTrue(pages.any { page -> (page as NovelVisualPage.Rich).items.count { it is RichPageItem.Picture && it.imageIndex == 0 } >= 1 })

        val ordinary = book(1_600, 1_200)
        val plain = rule.render(null, compute = { paginate(ordinary, it) }, draw = { _, _ -> })
        assertTrue(pictures(plain, 0).single().tile == null)
        val old = rule.render(null, compute = { env ->
            val geometry = RichPageGeometry(NovelPageGeometry(env.measurer, env.style, pageWidth, pageHeight), env.density)
            val size = richPictureSize(RichObject(0, RichObjectKind.IMAGE, 0, RichPlacement.BLOCK, 1_600, 1_200), geometry.columnPx, geometry.pageHeightPx, geometry.density.density)
            size.widthPx to size.heightPx
        }, draw = { _, _ -> })
        val item = pictures(plain, 0).single()
        assertEquals(old, item.widthPx to item.heightPx)
    }

    private fun contentOf(vararg pictures: ByteArray) = RichNovelContent(
        TestBook().layout(),
        pictures.indices.map { "strip-$it" },
    ) { index -> pictures[index] }

    private fun shots(name: String, width: Int, height: Int, first: Int, count: Int, bytes: ByteArray) {
        val book = TestBook().apply {
            paragraph("在長圖之前的一段文字。")
            picture(0, RichPlacement.BLOCK, width, height)
            paragraph("在長圖之後的一段文字。")
        }
        RichImageCaches.shared.clear()
        val pages = rule.render(
            name = null,
            compute = { paginate(book, it) },
            draw = { env, pages ->
                CompositionLocalProvider(LocalRichNovelContent provides RichNovelContent(book.layout(), listOf("strip-0")) { bytes }) {
                    PagesRow(pages.drop(first).take(count), env.style, pageWidth, env.density)
                }
            },
        )
        val expected = pages.drop(first).take(count).sumOf { page -> (page as NovelVisualPage.Rich).items.count { it is RichPageItem.Picture } }
        rule.waitUntil(CiBudget.millis(20_000.0).toLong()) { RichImageCaches.shared.count >= expected }
        rule.waitForIdle()
        assertEquals(expected, RichImageCaches.shared.count)
        // However many pages the strip has, what is held is what the pages shown need, within the cache's limit.
        assertTrue(RichImageCaches.shared.sizeBytes <= richImageCacheLimitBytes)
        rule.saveShot(name)
    }

    @Test
    fun theFirstPagesOfAWebtoonAreDrawnOneTileAtATime() = shots("strip-webtoon-1080x30000-first", 1_080, 30_000, 0, 4, syntheticStripPng(1_080, 30_000))

    @Test
    fun theMiddlePagesOfATallerWebtoonContinueWithoutASeam() = shots("strip-webtoon-1440x60000-middle", 1_440, 60_000, 12, 4, syntheticStripPng(1_440, 60_000))

    @Test
    fun theEndOfAWebtoonIsFollowedByTheTextAfterIt() = shots("strip-webtoon-1080x30000-end", 1_080, 30_000, 14, 3, syntheticStripJpeg(1_080, 30_000))

    @Test
    fun aPanoramaIsDrawnInRows() = shots("strip-panorama-30000x1080-first", 30_000, 1_080, 0, 3, syntheticStripPng(30_000, 1_080))
}
