package dev.shinsou.kmp.ui.reader

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Very long pictures (strips) are admitted by their shape, set to the column, and decoded a tile at a time (docs/architecture/0010 section 3.7). */
class RichImageStripTest {
    @Test
    fun aStripIsWithinTheBudgetAndABombIsNot() {
        // The strips of the stress plan (IMG-03, IMG-04) and a webtoon of a real length.
        assertTrue(richImageWithinBudget(1_080, 30_000))
        assertTrue(richImageWithinBudget(1_440, 60_000))
        assertTrue(richImageWithinBudget(30_000, 1_080))
        assertTrue(richImageWithinBudget(800, 100_000))
        // What fitted before still does, and what was over the limit still is, when it is no strip.
        assertTrue(richImageWithinBudget(7_000, 8_500))
        assertFalse(richImageWithinBudget(10_000, 10_000))
        assertFalse(richImageWithinBudget(15_360, 8_640))
        // A header of a few bytes that declares a huge picture, in any shape.
        assertFalse(richImageWithinBudget(30_000, 30_000))
        assertFalse(richImageWithinBudget(16_385, 65_535))
        assertFalse(richImageWithinBudget(16_384, 50_000))
        assertFalse(richImageWithinBudget(100, 5_000_000))
        assertFalse(richImageWithinBudget(100_000, 100_000))
        assertFalse(richImageWithinBudget(Int.MAX_VALUE, Int.MAX_VALUE))
        assertFalse(richImageWithinBudget(0, 100))
        assertFalse(richImageWithinBudget(-1, 100))
    }

    @Test
    fun aTilesSampleKeepsItAtLeastAsLargeAsItIsShownAndItsSizeIsBounded() {
        assertEquals(1, richTileSample(1_440, 2_900, 1_000, 2_000))
        assertEquals(2, richTileSample(2_160, 4_000, 1_000, 2_000))
        assertEquals(4, richTileSample(4_320, 8_000, 1_000, 2_000))
        assertEquals(1, richTileSample(100, 100, 400, 400))
        listOf(1_440 to 2_900, 3_000 to 6_000, 9_000 to 1_000).forEach { (w, h) ->
            val sample = richTileSample(w, h, 1_000, 500)
            assertTrue(w / sample >= minOf(1_000, w) || sample == 1)
        }
        val big = RichImageTile(0, 0, 4_000, 8_000, 3_000, 6_000).bounded()
        assertTrue(big.outWidth.toLong() * big.outHeight <= RICH_TILE_MAX_PIXELS)
        assertEquals(3_000.0 / 6_000, big.outWidth.toDouble() / big.outHeight, 0.01)
        val small = RichImageTile(0, 0, 1_000, 2_000, 1_000, 2_000)
        assertEquals(small, small.bounded())
        val long = RichImageTile(0, 0, 40_000, 100, 40_000, 100).bounded()
        assertTrue(maxOf(long.outWidth, long.outHeight) <= RICH_TILE_MAX_EDGE)
    }

    @Test
    fun aTileOutsideThePictureIsCutToItOrNothing() {
        val tile = RichImageTile(0, 900, 100, 300, 100, 300)
        assertEquals(RichImageTile(0, 900, 100, 100, 100, 300), tile.clippedTo(100, 1_000))
        assertNull(tile.clippedTo(100, 900))
        assertNull(RichImageTile(200, 0, 50, 50, 50, 50).clippedTo(100, 100))
        assertEquals(tile, tile.clippedTo(100, 1_200))
    }

    private fun slicesOf(plan: RichStripPlan, page: Int): List<List<RichStripSlice>> {
        val pages = ArrayList<List<RichStripSlice>>()
        var cursor = 0
        while (cursor < plan.length) {
            val onPage = ArrayList<RichStripSlice>()
            var used = 0
            while (cursor < plan.length) {
                val slice = plan.sliceAt(cursor, page - used, page) ?: break
                onPage += slice
                used += slice.heightPx
                cursor = if (plan.tall) slice.tile.srcY + slice.tile.srcHeight else slice.tile.srcX + slice.tile.srcWidth
            }
            assertTrue(onPage.isNotEmpty())
            pages += onPage
        }
        return pages
    }

    @Test
    fun aTallStripIsSetToTheColumnsWidthInSlicesThatTileItAndFillThePages() {
        val plan = assertNotNull(richStripPlan(1_080, 30_000, columnPx = 1_000, pageHeightPx = 2_000))
        assertTrue(plan.tall)
        val pages = slicesOf(plan, 2_000)
        val slices = pages.flatten()
        // The slices follow one another without a gap or an overlap, and their sizes add up to the picture as drawn.
        assertEquals(0, slices.first().tile.srcY)
        slices.zipWithNext { a, b -> assertEquals(a.tile.srcY + a.tile.srcHeight, b.tile.srcY) }
        assertEquals(30_000, slices.last().tile.srcY + slices.last().tile.srcHeight)
        assertTrue(slices.last().last && slices.dropLast(1).none { it.last })
        assertEquals(30_000 * 1_000.0 / 1_080, slices.sumOf { it.heightPx }.toDouble(), 1.0)
        // Each is as wide as the column (never the 74 px of a strip fitted to a page), and a page is never over its height.
        assertTrue(slices.all { it.widthPx == 1_000 && it.tile.srcWidth == 1_080 && it.tile.outWidth == 1_000 })
        assertTrue(pages.all { page -> page.sumOf { it.heightPx } <= 2_000 })
        assertTrue(pages.dropLast(1).all { page -> page.sumOf { it.heightPx } >= 2_000 - 2 })
        // What one slice decodes is bounded, however long the picture is.
        assertTrue(slices.all { it.tile.bounded().outWidth.toLong() * it.tile.bounded().outHeight <= RICH_TILE_MAX_PIXELS })
        assertTrue(pages.size in 14..15, "${pages.size} pages")
    }

    @Test
    fun aPanoramaIsSetInRowsAsWideAsTheColumn() {
        val plan = assertNotNull(richStripPlan(30_000, 1_080, columnPx = 1_000, pageHeightPx = 2_000))
        assertFalse(plan.tall)
        val pages = slicesOf(plan, 2_000)
        val slices = pages.flatten()
        assertEquals(0, slices.first().tile.srcX)
        slices.zipWithNext { a, b -> assertEquals(a.tile.srcX + a.tile.srcWidth, b.tile.srcX) }
        assertEquals(30_000, slices.last().tile.srcX + slices.last().tile.srcWidth)
        // A row is as high as the column is wide (the page's height at most), as wide as the column but for the last one.
        assertTrue(slices.all { it.heightPx == 1_000 && it.tile.srcHeight == 1_080 })
        assertTrue(slices.dropLast(1).all { it.widthPx == 1_000 })
        assertTrue(slices.last().widthPx <= 1_000)
        assertEquals(2, pages.first().size)
        assertTrue(slices.size >= 28)
    }

    @Test
    fun aPictureThatIsNoStripIsSetAsBeforeAndABombHasNoPlan() {
        // An ordinary picture, a banner, a plate that is a little tall, and a size not known.
        assertNull(richStripPlan(4_000, 3_000, 1_000, 2_000))
        assertNull(richStripPlan(3_000, 500, 1_000, 2_000))
        assertNull(richStripPlan(1_000, 3_000, 1_000, 2_000))
        assertNull(richStripPlan(1_080, 3_500, 1_000, 2_000))
        assertNull(richStripPlan(0, 0, 1_000, 2_000))
        // Over the budget: the picture is too large and is not planned.
        assertNull(richStripPlan(30_000, 30_000, 1_000, 2_000))
        assertNull(richStripPlan(1_000, 500_000, 1_000, 2_000))
        // Over two pages high at the column's width: a strip.
        assertNotNull(richStripPlan(1_000, 4_100, 1_000, 2_000))
        assertNotNull(richStripPlan(1_000, 60_000, 1_000, 2_000))
    }
}
