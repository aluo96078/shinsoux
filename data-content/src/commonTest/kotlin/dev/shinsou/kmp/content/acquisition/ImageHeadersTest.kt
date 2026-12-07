package dev.shinsou.kmp.content.acquisition

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The size of a picture is read from its header, never decoded (docs/architecture/0010 section 3.2). */
class ImageHeadersTest {
    private fun size(bytes: ByteArray) = readImageSize(bytes)?.let { it.width to it.height }

    @Test
    fun theSizeOfEachFormatIsReadFromItsHeader() {
        assertEquals(1600 to 2400, size(RichEpubFixtures.png(1600, 2400)))
        assertEquals(1200 to 1800, size(RichEpubFixtures.jpeg(1200, 1800)))
        assertEquals(32 to 48, size(RichEpubFixtures.gif(32, 48)))
        assertEquals(4000 to 6000, size(RichEpubFixtures.webp(4000, 6000)))
        // A huge declared size costs a few bytes: nothing is decoded.
        assertEquals(60000 to 40000, size(RichEpubFixtures.png(60000, 40000)))
    }

    @Test
    fun aJpegWithMarkersBeforeItsFrameIsWalked() {
        val comment = byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0, 6, 1, 2, 3, 4)
        val jpeg = RichEpubFixtures.jpeg(640, 480)
        val withComment = jpeg.copyOfRange(0, 2) + comment + jpeg.copyOfRange(2, jpeg.size)
        assertEquals(640 to 480, size(withComment))
    }

    @Test
    fun anythingElseOrCutShortHasNoSize() {
        assertNull(size(ByteArray(0)))
        assertNull(size("not an image at all".encodeToByteArray()))
        assertNull(size(RichEpubFixtures.png(10, 10).copyOfRange(0, 20)))
        assertNull(size(RichEpubFixtures.jpeg(10, 10).copyOfRange(0, 8)))
        assertNull(size(RichEpubFixtures.gif(10, 10).copyOfRange(0, 8)))
        assertNull(size(RichEpubFixtures.png(0, 10)))
        assertNull(size(RichEpubFixtures.webp(10, 10).copyOfRange(0, 24)))
    }
}
