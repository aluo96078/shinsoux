package dev.shinsou.kmp.ui.reader

import androidx.compose.ui.graphics.ImageBitmap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Decoding a tile of a strip with ImageIO and CoreGraphics on the simulator: real pictures, real pixels (docs/architecture/0010 section 3.7). */
class RichImageTileDecoderIosTest {
    private val band = 256

    private fun color(index: Int): Int =
        0xFF000000.toInt() or (((index * 53) and 0xFF) shl 16) or (((index * 97 + 40) and 0xFF) shl 8) or ((index * 31 + 90) and 0xFF)

    private fun crc(bytes: ByteArray): Int {
        var value = -1
        for (byte in bytes) {
            value = value xor (byte.toInt() and 0xFF)
            repeat(8) { value = if (value and 1 != 0) (value ushr 1) xor 0xEDB88320.toInt() else value ushr 1 }
        }
        return value.inv()
    }

    private fun int(value: Int) = byteArrayOf((value ushr 24).toByte(), (value ushr 16).toByte(), (value ushr 8).toByte(), value.toByte())

    private fun chunk(type: String, data: ByteArray): ByteArray {
        val body = type.encodeToByteArray() + data
        return int(data.size) + body + int(crc(body))
    }

    private val signature = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)

    /** A PNG of bands along its long edge, in stored (uncompressed) deflate blocks: small pictures only. */
    private fun pngOf(width: Int, height: Int): ByteArray {
        val tall = height >= width
        val rowLength = 1 + width * 3
        val raw = ByteArray(rowLength * height)
        for (y in 0 until height) {
            val base = y * rowLength
            for (x in 0 until width) {
                val c = color(if (tall) y / band else x / band)
                raw[base + 1 + x * 3] = (c shr 16).toByte()
                raw[base + 2 + x * 3] = (c shr 8).toByte()
                raw[base + 3 + x * 3] = c.toByte()
            }
        }
        var a = 1
        var b = 0
        for (byte in raw) {
            a = (a + (byte.toInt() and 0xFF)) % 65_521
            b = (b + a) % 65_521
        }
        val zlib = ArrayList<Byte>(raw.size + raw.size / 65_535 * 5 + 16)
        zlib += 0x78; zlib += 0x01
        var at = 0
        while (at < raw.size) {
            val length = minOf(65_535, raw.size - at)
            zlib += if (at + length >= raw.size) 1 else 0
            zlib += length.toByte(); zlib += (length shr 8).toByte()
            zlib += length.inv().toByte(); zlib += (length.inv() shr 8).toByte()
            for (i in at until at + length) zlib += raw[i]
            at += length
        }
        val adler = (b shl 16) or a
        int(adler).forEach { zlib += it }
        return signature + chunk("IHDR", int(width) + int(height) + byteArrayOf(8, 2, 0, 0, 0)) + chunk("IDAT", zlib.toByteArray()) + chunk("IEND", ByteArray(0))
    }

    /**
     * A valid grey PNG of [width] by [height], all of it zero: its deflate stream is a literal and then matches of 258 bytes at distance
     * one, so a 30,000 by 30,000 picture (900 MB of pixels) is a few MB: the shape of a bomb, with no pixels to hold.
     */
    private fun solidGrayPng(width: Int, height: Int): ByteArray {
        val total = height.toLong() * (1 + width)
        val out = ArrayList<Byte>()
        var current = 0
        var used = 0
        fun bit(value: Int) {
            current = current or (value shl used)
            if (++used == 8) { out += current.toByte(); current = 0; used = 0 }
        }
        fun code(value: Int, length: Int) { for (i in length - 1 downTo 0) bit((value shr i) and 1) }
        bit(1); bit(1); bit(0)
        code(0x30, 8)
        var left = total - 1
        while (left >= 258) { code(0xC5, 8); code(0, 5); left -= 258 }
        while (left > 0) { code(0x30, 8); left-- }
        code(0, 7)
        if (used > 0) out += current.toByte()
        val adler = (((total % 65_521).toInt()) shl 16) or 1
        val zlib = byteArrayOf(0x78, 0x01) + out.toByteArray() + int(adler)
        return signature + chunk("IHDR", int(width) + int(height) + byteArrayOf(8, 0, 0, 0, 0)) + chunk("IDAT", zlib) + chunk("IEND", ByteArray(0))
    }

    private fun pixel(image: ImageBitmap, x: Int, y: Int): Int {
        val buffer = IntArray(1)
        image.readPixels(buffer, startX = x, startY = y, width = 1, height = 1)
        return buffer[0]
    }

    private fun assertColor(expected: Int, actual: Int, tolerance: Int = 3) {
        listOf(16, 8, 0).forEach { shift ->
            val e = (expected shr shift) and 0xFF
            val a = (actual shr shift) and 0xFF
            assertTrue(kotlin.math.abs(e - a) <= tolerance, "channel $shift: expected $e, got $a")
        }
    }

    @Test
    fun aTileOfATallPictureHasTheColoursOfItsPartAndTheSizeAsked() {
        val bytes = pngOf(300, 12_000)
        val image = assertIs<RichImageDecoding.Decoded>(decodeRichImageTile(bytes, RichImageTile(0, 5_120, 300, 1_200, 240, 960))).image
        assertEquals(240 to 960, image.width to image.height)
        assertColor(color(20), pixel(image, 120, 5))
        assertColor(color(24), pixel(image, 120, 900))
        // The last rows of the picture.
        val last = assertIs<RichImageDecoding.Decoded>(decodeRichImageTile(bytes, RichImageTile(0, 10_800, 300, 1_200, 300, 1_200))).image
        assertColor(color(11_999 / band), pixel(last, 150, 1_195))
    }

    @Test
    fun aTileOfAWidePictureHasTheColoursOfItsPart() {
        val bytes = pngOf(12_000, 300)
        val image = assertIs<RichImageDecoding.Decoded>(decodeRichImageTile(bytes, RichImageTile(2_560, 0, 600, 300, 600, 300))).image
        assertEquals(600 to 300, image.width to image.height)
        assertColor(color(10), pixel(image, 5, 150))
        assertColor(color(12), pixel(image, 560, 150))
    }

    @Test
    fun aTileOutsideThePictureIsCutAndABombIsRefused() {
        val bytes = pngOf(300, 3_000)
        val cut = assertIs<RichImageDecoding.Decoded>(decodeRichImageTile(bytes, RichImageTile(0, 2_800, 300, 400, 300, 400))).image
        assertEquals(300 to 200, cut.width to cut.height)
        assertEquals(RichImageDecoding.Failed, decodeRichImageTile(bytes, RichImageTile(0, 3_000, 300, 100, 300, 100)))
        listOf(30_000 to 30_000, 16_384 to 50_000, 10_000 to 10_000).forEach { (w, h) ->
            assertEquals(RichImageDecoding.TooLarge, decodeRichImage(solidGrayPng(w, h), 512), "$w x $h")
            assertEquals(RichImageDecoding.TooLarge, decodeRichImageTile(solidGrayPng(w, h), RichImageTile(0, 0, 100, 100, 100, 100)), "$w x $h")
        }
        assertEquals(RichImageDecoding.Failed, decodeRichImageTile(ByteArray(0), RichImageTile(0, 0, 1, 1, 1, 1)))
        assertEquals(RichImageDecoding.Failed, decodeRichImageTile("not a picture".encodeToByteArray(), RichImageTile(0, 0, 1, 1, 1, 1)))
    }

    @Test
    fun aStripWithNoLayoutSizeIsDecodedWholeAndSmallButIsNoPlaceholder() {
        val image = assertIs<RichImageDecoding.Decoded>(decodeRichImage(pngOf(300, 12_000), 2_048)).image
        assertTrue(maxOf(image.width, image.height) in 1..2_048)
    }

    @Test
    fun aTileIsDrawnInBandsWithoutASeam() {
        // 4,000 wide: a tile of 1,200 rows is three bands of 1,000 rows (4,000,000 source pixels each); the colours are the same across them.
        val bytes = pngOf(4_000, 1_500)
        val image = assertIs<RichImageDecoding.Decoded>(decodeRichImageTile(bytes, RichImageTile(0, 0, 4_000, 1_500, 1_000, 375))).image
        assertEquals(1_000 to 375, image.width to image.height)
        val top = pixel(image, 10, 10)
        val bottom = pixel(image, 10, 360)
        assertColor(top, bottom, tolerance = 6)
    }

    @Test
    fun aTileOfA1440By60000PictureIsDecodedWhereTheWholeWasAPlaceholder() {
        // 86,400,000 pixels: over the 60,000,000 a page used to decode; now only the tile asked for is.
        val bytes = solidGrayPng(1_440, 60_000)
        val started = kotlin.time.TimeSource.Monotonic.markNow()
        val image = assertIs<RichImageDecoding.Decoded>(decodeRichImageTile(bytes, RichImageTile(0, 30_000, 1_440, 2_880, 1_000, 2_000))).image
        println("IOS_TILE 1440x60000 tile decoded in ${started.elapsedNow()}")
        assertEquals(1_000 to 2_000, image.width to image.height)
        assertColor(0xFF000000.toInt(), pixel(image, 500, 1_000), tolerance = 2)
    }
}
