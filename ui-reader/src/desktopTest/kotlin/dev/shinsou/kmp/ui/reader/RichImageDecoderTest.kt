package dev.shinsou.kmp.ui.reader

import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.util.zip.CRC32
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Decoding a picture of a rich text for a page, down-sampled as it is decoded (docs/architecture/0010 section 3.7). */
class RichImageDecoderTest {
    private fun encoded(format: String, width: Int, height: Int): ByteArray {
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        for (y in 0 until height step 7) for (x in 0 until width step 7) image.setRGB(x, y, (x * 31 + y * 17) and 0xFFFFFF)
        return ByteArrayOutputStream().also { check(ImageIO.write(image, format, it)) }.toByteArray()
    }

    @Test
    fun aLargePictureIsDecodedSmallerThanItsFullSizeButNotSmallerThanAsked() {
        listOf("png", "jpg").forEach { format ->
            val decoded = assertIs<RichImageDecoding.Decoded>(decodeRichImage(encoded(format, 4_000, 3_000), targetLongEdge = 512), format)
            val longEdge = maxOf(decoded.image.width, decoded.image.height)
            assertTrue(longEdge in 512..1_000, "$format decoded to $longEdge")
            // The proportions are kept.
            assertEquals(4.0 / 3, decoded.image.width.toDouble() / decoded.image.height, 0.02)
        }
    }

    @Test
    fun aPictureSmallerThanAskedForIsNotEnlarged() {
        val decoded = assertIs<RichImageDecoding.Decoded>(decodeRichImage(encoded("png", 300, 200), targetLongEdge = 2_048))
        assertEquals(300 to 200, decoded.image.width to decoded.image.height)
    }

    @Test
    fun aBodyOverTheLimitAndAHeaderOverThePixelLimitAreTooLargeAndTheRestIsFailed() {
        assertEquals(RichImageDecoding.TooLarge, decodeRichImage(ByteArray((RICH_IMAGE_MAX_BYTES + 1).toInt()), 512))
        assertEquals(RichImageDecoding.TooLarge, decodeRichImage(pngHeader(10_000, 10_000), 512))
        assertEquals(RichImageDecoding.Failed, decodeRichImage(ByteArray(0), 512))
        assertEquals(RichImageDecoding.Failed, decodeRichImage("not a picture at all".encodeToByteArray(), 512))
    }

    @Test
    fun aTruncatedPictureNeverThrows() {
        listOf("png", "jpg").forEach { format ->
            val whole = encoded(format, 1_200, 900)
            listOf(whole.size / 2, whole.size / 4, 40, 8).forEach { keep ->
                val result = decodeRichImage(whole.copyOf(keep), targetLongEdge = 512)
                assertTrue(result is RichImageDecoding.Failed || result is RichImageDecoding.Decoded, "$format cut to $keep")
            }
        }
    }

    /** The head of a PNG that declares [width] by [height]: a header and the start of the data, no pixels. */
    private fun pngHeader(width: Int, height: Int): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        fun chunk(type: String, data: ByteArray) {
            val length = data.size
            out.write(byteArrayOf((length ushr 24).toByte(), (length ushr 16).toByte(), (length ushr 8).toByte(), length.toByte()))
            val body = type.encodeToByteArray() + data
            out.write(body)
            val crc = CRC32().apply { update(body) }.value.toInt()
            out.write(byteArrayOf((crc ushr 24).toByte(), (crc ushr 16).toByte(), (crc ushr 8).toByte(), crc.toByte()))
        }
        fun int(value: Int) = byteArrayOf((value ushr 24).toByte(), (value ushr 16).toByte(), (value ushr 8).toByte(), value.toByte())
        chunk("IHDR", int(width) + int(height) + byteArrayOf(8, 2, 0, 0, 0))
        chunk("IDAT", byteArrayOf(0x78, 0x01))
        return out.toByteArray()
    }
}
