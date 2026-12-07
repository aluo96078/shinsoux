package dev.shinsou.kmp.ui.reader

import kotlin.math.ceil
import kotlin.math.roundToInt

// Strips: the very long pictures (a webtoon, a panorama) of a rich text. A page shows them in tiles, each decoded for the
// part of the picture it shows, so what is decoded never depends on how long the picture is (docs/architecture/0010 section 3.7).

/** The shortest edge a strip may declare (a header that declares 30,000 by 30,000 is a bomb, whatever its aspect). */
internal const val RICH_STRIP_MAX_SHORT_EDGE: Int = 16_384

/** The longest edge a strip may declare. */
internal const val RICH_STRIP_MAX_LONG_EDGE: Int = 262_144

/** The most pixels a strip may declare; it is only ever decoded a tile at a time, so this bounds time, not memory. */
internal const val RICH_STRIP_MAX_PIXELS: Long = 400_000_000L

/** A picture whose long edge is at least this many times its short edge gets the strip budget instead of [RICH_IMAGE_MAX_PIXELS]. */
internal const val RICH_STRIP_MIN_ASPECT: Int = 4

/** A wide picture at least this many times as wide as it is high is a panorama, set in rows (a narrower one is shrunk to the column). */
internal const val RICH_PANORAMA_MIN_ASPECT: Int = 10

/** The most pixels one tile is decoded to (16 MB at four bytes a pixel); a tile asked for more is decoded smaller. */
internal const val RICH_TILE_MAX_PIXELS: Long = 4_000_000L

/** The longest edge of a tile. */
internal const val RICH_TILE_MAX_EDGE: Int = 4_096

/** The most pixels the whole of a picture may have for a platform that cannot read a part of it (it is decoded whole then, and sampled). */
internal const val RICH_TILE_FALLBACK_FULL_PIXELS: Long = 40_000_000L

/**
 * Whether a picture that declares [width] by [height] may be decoded at all: within [RICH_IMAGE_MAX_PIXELS], or a strip
 * within the strip limits (short edge, long edge and pixels each bounded, so a header declaring 30,000 by 30,000 never is).
 */
@Suppress("ReturnCount") // A shape that is not a strip ends the question at the first limit it passes or breaks.
internal fun richImageWithinBudget(width: Int, height: Int): Boolean {
    if (width <= 0 || height <= 0) return false
    val pixels = width.toLong() * height
    if (pixels <= RICH_IMAGE_MAX_PIXELS) return true
    val short = minOf(width, height)
    val long = maxOf(width, height)
    return long.toLong() >= short.toLong() * RICH_STRIP_MIN_ASPECT &&
        short <= RICH_STRIP_MAX_SHORT_EDGE && long <= RICH_STRIP_MAX_LONG_EDGE && pixels <= RICH_STRIP_MAX_PIXELS
}

/** A part of a picture, [srcWidth] by [srcHeight] pixels of it from ([srcX], [srcY]), to be decoded to [outWidth] by [outHeight]. */
internal data class RichImageTile(
    val srcX: Int,
    val srcY: Int,
    val srcWidth: Int,
    val srcHeight: Int,
    val outWidth: Int,
    val outHeight: Int,
) {
    /** This tile asked for no more than [RICH_TILE_MAX_PIXELS] pixels and [RICH_TILE_MAX_EDGE] along an edge, in the same proportions. */
    fun bounded(): RichImageTile {
        var scale = 1.0
        if (outWidth.toLong() * outHeight > RICH_TILE_MAX_PIXELS) scale = minOf(scale, kotlin.math.sqrt(RICH_TILE_MAX_PIXELS.toDouble() / (outWidth.toLong() * outHeight)))
        scale = minOf(scale, RICH_TILE_MAX_EDGE.toDouble() / maxOf(outWidth, outHeight))
        if (scale >= 1.0) return this
        return copy(outWidth = (outWidth * scale).toInt().coerceAtLeast(1), outHeight = (outHeight * scale).toInt().coerceAtLeast(1))
    }
}

/**
 * The largest power of two to sample a tile of [srcWidth] by [srcHeight] by that keeps it at least [outWidth] by [outHeight]
 * (never below 1): what is decoded is then under four times what is shown.
 */
internal fun richTileSample(srcWidth: Int, srcHeight: Int, outWidth: Int, outHeight: Int): Int {
    var sample = 1
    while (sample < MAX_SAMPLE && fitsAfterSampling(srcWidth, srcHeight, outWidth, outHeight, sample * 2)) sample *= 2
    return sample
}

private const val MAX_SAMPLE = 1 shl 16

private fun fitsAfterSampling(srcWidth: Int, srcHeight: Int, outWidth: Int, outHeight: Int, sample: Int): Boolean =
    srcWidth / sample >= outWidth && srcHeight / sample >= outHeight

/** [tile] cut to a picture of [width] by [height]; null when nothing of it is inside. */
@Suppress("ReturnCount") // Nothing inside, or all of it inside, ends the cutting early.
internal fun RichImageTile.clippedTo(width: Int, height: Int): RichImageTile? {
    val x = srcX.coerceAtLeast(0)
    val y = srcY.coerceAtLeast(0)
    val right = minOf(srcX.toLong() + srcWidth, width.toLong()).toInt()
    val bottom = minOf(srcY.toLong() + srcHeight, height.toLong()).toInt()
    if (right <= x || bottom <= y) return null
    val cut = copy(srcX = x, srcY = y, srcWidth = right - x, srcHeight = bottom - y)
    return if (cut == this) this else cut
}

/** One tile of a strip as a page shows it: the part of the picture, how big it is drawn, and whether it is the strip's last. */
internal class RichStripSlice(val tile: RichImageTile, val widthPx: Int, val heightPx: Int, val last: Boolean)

/**
 * How a strip is set on pages: a tall one (a webtoon) is scaled to the column's width and cut into slices as high as the room
 * on a page; a panorama is scaled so that its height is [crossPx], and cut into rows as wide as the column. The scale is what
 * is drawn per pixel of the picture, so the slices of a strip never differ by more than a pixel from the whole of it.
 */
internal class RichStripPlan(
    val tall: Boolean,
    val sourceWidth: Int,
    val sourceHeight: Int,
    val scale: Float,
    private val columnPx: Int,
) {
    /** The pixels of the picture along its long edge. */
    val length: Int get() = if (tall) sourceHeight else sourceWidth

    private fun displayAt(offset: Int): Int = (offset * scale).roundToInt()

    /**
     * The slice that starts at [cursor] along the long edge and takes at most [roomPx] of the page; null when not even a pixel
     * fits. A slice drawn alone on a page ([roomPx] the page) is never null.
     */
    fun sliceAt(cursor: Int, roomPx: Int, pageHeightPx: Int): RichStripSlice? {
        if (cursor >= length) return null
        return if (tall) tallSlice(cursor, roomPx, pageHeightPx) else rowSlice(cursor, roomPx)
    }

    private fun tallSlice(cursor: Int, roomPx: Int, pageHeightPx: Int): RichStripSlice? {
        val top = displayAt(cursor)
        var end = minOf(sourceHeight.toLong(), ((top + roomPx) / scale).toLong() + 1).toInt()
        while (end > cursor && displayAt(end) - top > roomPx) end--
        if (end <= cursor) {
            if (roomPx < pageHeightPx) return null
            end = cursor + 1
        }
        val tile = RichImageTile(0, cursor, sourceWidth, end - cursor, columnPx, (displayAt(end) - top).coerceAtLeast(1))
        return RichStripSlice(tile, columnPx, tile.outHeight, last = end == sourceHeight)
    }

    private fun rowSlice(cursor: Int, roomPx: Int): RichStripSlice? {
        val height = displayAt(sourceHeight).coerceAtLeast(1)
        if (height > roomPx) return null
        val left = displayAt(cursor)
        var end = minOf(sourceWidth.toLong(), cursor + ceil(columnPx / scale).toLong()).toInt()
        // The row ends on the pixel that makes it the column's width, or the picture's end.
        while (end > cursor + 1 && displayAt(end) - left > columnPx) end--
        val tile = RichImageTile(cursor, 0, end - cursor, sourceHeight, (displayAt(end) - left).coerceAtLeast(1), height)
        return RichStripSlice(tile, tile.outWidth, height, last = end == sourceWidth)
    }
}

/**
 * The plan for a picture of [width] by [height] on a page whose column is [columnPx] wide and [pageHeightPx] high, or null when it
 * is no strip and is set as any picture is. A tall picture is a strip when, as wide as the column, it is over two pages high; a
 * wide one when it is [RICH_PANORAMA_MIN_ASPECT] times as wide as high (shrunk to the column it would be a line). An unknown
 * size, or one over the budget ([richImageWithinBudget]), is no strip.
 */
@Suppress("ReturnCount") // A picture that is no strip ends the question; tall and wide are the two shapes of one.
internal fun richStripPlan(width: Int, height: Int, columnPx: Int, pageHeightPx: Int): RichStripPlan? {
    if (minOf(width, height, columnPx, pageHeightPx) <= 0 || !richImageWithinBudget(width, height)) return null
    if (height >= width) {
        val scale = columnPx.toFloat() / width
        return if (height * scale > 2f * pageHeightPx) RichStripPlan(true, width, height, scale, columnPx) else null
    }
    if (width.toLong() < height.toLong() * RICH_PANORAMA_MIN_ASPECT) return null
    // The row is as high as the column is wide, but never more than a page.
    return RichStripPlan(false, width, height, minOf(columnPx, pageHeightPx).toFloat() / height, columnPx)
}
