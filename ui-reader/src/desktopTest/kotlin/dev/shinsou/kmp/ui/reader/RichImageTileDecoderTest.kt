package dev.shinsou.kmp.ui.reader

import androidx.compose.ui.graphics.toAwtImage
import java.io.ByteArrayOutputStream
import java.util.zip.CRC32
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Decoding a tile of a strip with the desktop's ImageIO: real pictures, real pixels (docs/architecture/0010 section 3.7). */
class RichImageTileDecoderTest {
    private fun decoded(result: RichImageDecoding) = assertIs<RichImageDecoding.Decoded>(result).image

    private fun pixel(image: androidx.compose.ui.graphics.ImageBitmap, x: Int, y: Int): Int = image.toAwtImage().getRGB(x, y)

    private fun close(expected: Int, actual: Int, tolerance: Int) {
        listOf(16, 8, 0).forEach { shift ->
            val a = (expected shr shift) and 0xFF
            val b = (actual shr shift) and 0xFF
            assertTrue(kotlin.math.abs(a - b) <= tolerance, "channel at $shift: expected $a, got $b")
        }
    }

    @Test
    fun aTallPngIsDecodedATileAtATimeAtTheColumnsWidthAndTheTilesAreThePartsOfIt() {
        // 1440 by 60,000: the picture the page showed as a placeholder; each tile is the size of the column, never the long edge capped at 2,048.
        val bytes = syntheticStripPng(1_440, 60_000)
        val tile = RichImageTile(0, 12_800, 1_440, 2_880, 1_000, 2_000)
        val image = decoded(decodeRichImageTile(bytes, tile))
        assertEquals(1_000 to 2_000, image.width to image.height)
        // Rows 12,800.. are band 50 (256 rows each) for the first 256 rows, then band 51 and so on.
        close(stripBandColor(50), pixel(image, 500, 10), 0)
        close(stripBandColor(51), pixel(image, 500, 300), 0)
        close(stripBandColor(61), pixel(image, 500, 1_990), 0)
        // The tile at the very end of the picture.
        val last = decoded(decodeRichImageTile(bytes, RichImageTile(0, 57_120, 1_440, 2_880, 1_000, 2_000)))
        close(stripBandColor(59_999 / STRIP_BAND), pixel(last, 500, 1_999), 0)
    }

    @Test
    fun aTallJpegTileHasTheColoursOfItsPartOfThePicture() {
        val bytes = syntheticStripJpeg(1_080, 30_000)
        val image = decoded(decodeRichImageTile(bytes, RichImageTile(0, 25_600, 1_080, 2_160, 1_000, 2_000)))
        assertEquals(1_000 to 2_000, image.width to image.height)
        close(stripBandColor(100), pixel(image, 500, 20), 14)
        close(stripBandColor(104), pixel(image, 500, 1_100), 14)
    }

    @Test
    fun aPanoramaIsDecodedARowAtATime() {
        val png = syntheticStripPng(30_000, 1_080)
        // The 12th row of a column's width: columns 11,000.. .
        val image = decoded(decodeRichImageTile(png, RichImageTile(11_000, 0, 1_080, 1_080, 1_000, 1_000)))
        assertEquals(1_000 to 1_000, image.width to image.height)
        close(stripBandColor(11_000 / STRIP_BAND), pixel(image, 5, 500), 0)
        close(stripBandColor(12_069 / STRIP_BAND), pixel(image, 990, 500), 0)
        val jpeg = syntheticStripJpeg(30_000, 1_080)
        val fromJpeg = decoded(decodeRichImageTile(jpeg, RichImageTile(29_000, 0, 1_000, 1_080, 925, 1_000)))
        close(stripBandColor(29_500 / STRIP_BAND), pixel(fromJpeg, 450, 500), 14)
    }

    @Test
    fun theDecodedSizeOfATileNeverFollowsThePicturesLength() {
        listOf(syntheticStripPng(1_440, 60_000), syntheticStripPng(1_080, 30_000)).forEach { bytes ->
            val image = decoded(decodeRichImageTile(bytes, RichImageTile(0, 0, 1_080, 2_160, 1_000, 2_000)))
            assertEquals(1_000 * 2_000, image.width * image.height)
        }
        // A tile asked for more than the budget is decoded smaller, in proportion.
        val huge = decoded(decodeRichImageTile(syntheticStripPng(1_440, 60_000), RichImageTile(0, 0, 1_440, 8_000, 3_000, 8_000)))
        assertTrue(huge.width.toLong() * huge.height <= RICH_TILE_MAX_PIXELS)
        assertEquals(3_000.0 / 8_000, huge.width.toDouble() / huge.height, 0.01)
    }

    @Test
    fun aTileThatSticksOutOfThePictureIsCutToItAndOneOutsideFails() {
        val bytes = syntheticStripPng(400, 1_000)
        val image = decoded(decodeRichImageTile(bytes, RichImageTile(0, 800, 400, 400, 400, 400)))
        assertEquals(400 to 200, image.width to image.height)
        assertEquals(RichImageDecoding.Failed, decodeRichImageTile(bytes, RichImageTile(0, 1_000, 400, 100, 400, 100)))
    }

    @Test
    fun aBombIsStillRefusedAndNeverDecoded() {
        // 30,000 by 30,000 declared in a PNG header of a few dozen bytes; and a strip declaring more than a strip may.
        listOf(30_000 to 30_000, 16_384 to 50_000, 10_000 to 10_000, 100 to 5_000_000).forEach { (width, height) ->
            val bomb = pngHeader(width, height)
            assertEquals(RichImageDecoding.TooLarge, decodeRichImage(bomb, 512), "$width x $height")
            assertEquals(RichImageDecoding.TooLarge, decodeRichImageTile(bomb, RichImageTile(0, 0, 100, 100, 100, 100)), "$width x $height")
        }
        assertEquals(RichImageDecoding.TooLarge, decodeRichImageTile(ByteArray((RICH_IMAGE_MAX_BYTES + 1).toInt()), RichImageTile(0, 0, 1, 1, 1, 1)))
        assertEquals(RichImageDecoding.Failed, decodeRichImageTile(ByteArray(0), RichImageTile(0, 0, 1, 1, 1, 1)))
        assertEquals(RichImageDecoding.Failed, decodeRichImageTile("not a picture at all".encodeToByteArray(), RichImageTile(0, 0, 1, 1, 1, 1)))
    }

    @Test
    fun aTruncatedStripNeverThrows() {
        val whole = syntheticStripPng(600, 4_000)
        listOf(whole.size / 2, whole.size / 4, 40, 8).forEach { keep ->
            val result = decodeRichImageTile(whole.copyOf(keep), RichImageTile(0, 1_000, 600, 1_000, 600, 1_000))
            assertTrue(result is RichImageDecoding.Failed || result is RichImageDecoding.Decoded, "cut to $keep")
        }
    }

    @Test
    fun aStripThatTheWholePathDecodesIsSmallButNoPlaceholder() {
        // A picture with no size known to the layout goes the whole-picture way: it is shown, sampled to the long edge asked for.
        listOf(syntheticStripPng(1_440, 60_000), syntheticStripPng(30_000, 1_080)).forEach { bytes ->
            val image = decoded(decodeRichImage(bytes, 2_048))
            assertTrue(maxOf(image.width, image.height) in 2_048..4_096)
        }
    }

    @Test
    fun anOrdinaryPictureIsDecodedAsItWas() {
        val png = ByteArrayOutputStream().also { out ->
            val image = java.awt.image.BufferedImage(4_000, 3_000, java.awt.image.BufferedImage.TYPE_INT_RGB)
            check(ImageIO.write(image, "png", out))
        }.toByteArray()
        val decoded = decoded(decodeRichImage(png, 512))
        assertEquals(4.0 / 3, decoded.width.toDouble() / decoded.height, 0.02)
        assertTrue(maxOf(decoded.width, decoded.height) in 512..1_000)
    }

    /** The head of a PNG that declares [width] by [height]: a header and the start of the data, no pixels. */
    private fun pngHeader(width: Int, height: Int): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        fun int(value: Int) = byteArrayOf((value ushr 24).toByte(), (value ushr 16).toByte(), (value ushr 8).toByte(), value.toByte())
        fun chunk(type: String, data: ByteArray) {
            out.write(int(data.size))
            val body = type.encodeToByteArray() + data
            out.write(body)
            out.write(int(CRC32().apply { update(body) }.value.toInt()))
        }
        chunk("IHDR", int(width) + int(height) + byteArrayOf(8, 2, 0, 0, 0))
        chunk("IDAT", byteArrayOf(0x78, 0x01))
        return out.toByteArray()
    }
}
