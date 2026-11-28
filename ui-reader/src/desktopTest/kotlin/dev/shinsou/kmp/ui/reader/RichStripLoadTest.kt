package dev.shinsou.kmp.ui.reader

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Loading the tiles of a strip through the page's cache (docs/architecture/0010 section 3.7): kept by the bytes they take, let go with the last surface. */
class RichStripLoadTest {
    private val strip = syntheticStripPng(1_440, 60_000)

    private fun content(bytes: ByteArray, reads: MutableList<Int> = ArrayList()) =
        RichNovelContent(TestBook().layout(), listOf("webtoon")) { index -> reads += index; bytes }

    private fun request(content: RichNovelContent, tile: RichImageTile, declaredPixels: Long = 1_440L * 60_000): RichPictureRequest =
        RichPictureRequest(content, 0, RichImageKey("webtoon", 0, tile.bounded()), declaredPixels)

    @Test
    fun aTileOfAPictureThatWasAPlaceholderIsLoadedAndKeptByItsOwnKey() = runBlocking {
        val cache = RichImageCache(limitBytes = 48L * 1024 * 1024)
        val first = request(content(strip), RichImageTile(0, 0, 1_440, 2_880, 1_000, 2_000))
        val ready = assertIs<RichPictureState.Ready>(loadRichPicture(first, cache, Dispatchers.Default))
        assertEquals(1_000 to 2_000, ready.image.width to ready.image.height)
        // Asked again, it comes from the cache: the picture is not read or decoded a second time.
        val reads = ArrayList<Int>()
        val again = request(content(strip, reads), RichImageTile(0, 0, 1_440, 2_880, 1_000, 2_000))
        assertSame(ready.image, assertIs<RichPictureState.Ready>(loadRichPicture(again, cache, Dispatchers.Default)).image)
        assertTrue(reads.isEmpty())
        // The next tile is another entry; the picture as a whole (no tile) is another again.
        loadRichPicture(request(content(strip), RichImageTile(0, 2_880, 1_440, 2_880, 1_000, 2_000)), cache, Dispatchers.Default)
        assertEquals(2, cache.count)
        assertNotNull(cache[first.key])
        assertNull(cache[RichImageKey("webtoon", 0)])
    }

    @Test
    fun theTilesHeldNeverPassTheLimitHoweverManyArePaged() = runBlocking {
        // 1000 x 2000 x 4 bytes = 8 MB a tile: a 20 MB cache holds two, however long the strip is.
        val cache = RichImageCache(limitBytes = 20L * 1024 * 1024)
        val content = content(strip)
        for (page in 0 until 20) {
            val tile = RichImageTile(0, page * 2_880, 1_440, 2_880, 1_000, 2_000)
            assertIs<RichPictureState.Ready>(loadRichPicture(request(content, tile), cache, Dispatchers.Default))
            assertTrue(cache.sizeBytes <= 20L * 1024 * 1024, "held ${cache.sizeBytes}")
        }
        assertEquals(2, cache.count)
    }

    @Test
    fun aHeaderDeclaringMoreThanAnyStripMayIsNotReadAtAll() = runBlocking {
        val cache = RichImageCache()
        val reads = ArrayList<Int>()
        val tile = RichImageTile(0, 0, 100, 100, 100, 100)
        val result = loadRichPicture(request(content(strip, reads), tile, declaredPixels = 30_000L * 30_000), cache, Dispatchers.Default)
        assertEquals(RichPictureState.TooLarge, result)
        assertTrue(reads.isEmpty())
        // The decoder itself says no to a 30,000 by 30,000 header the layout did not know the size of.
        assertEquals(RichImageDecoding.TooLarge, decodeRichImageTile(pngOf(30_000, 30_000), tile))
    }

    @Test
    fun theSharedCacheHoldsTilesWhileASurfaceIsOnScreenAndLetsThemGoWithTheLastOne() = runBlocking {
        RichImageCaches.shared.clear()
        RichImageCaches.acquire()
        RichImageCaches.acquire()
        val content = content(strip)
        listOf(0, 1, 2).forEach { page ->
            val tile = RichImageTile(0, page * 2_880, 1_440, 2_880, 1_000, 2_000)
            assertIs<RichPictureState.Ready>(loadRichPicture(request(content, tile)))
        }
        assertEquals(3, RichImageCaches.shared.count)
        RichImageCaches.release()
        assertEquals(3, RichImageCaches.shared.count)
        RichImageCaches.release()
        assertEquals(0, RichImageCaches.shared.count)
        assertEquals(0L, RichImageCaches.shared.sizeBytes)
    }

    private fun pngOf(width: Int, height: Int): ByteArray = java.io.ByteArrayOutputStream().also { out ->
        fun int(value: Int) = byteArrayOf((value ushr 24).toByte(), (value ushr 16).toByte(), (value ushr 8).toByte(), value.toByte())
        fun chunk(type: String, data: ByteArray) {
            out.write(int(data.size))
            val body = type.encodeToByteArray() + data
            out.write(body)
            out.write(int(java.util.zip.CRC32().apply { update(body) }.value.toInt()))
        }
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        chunk("IHDR", int(width) + int(height) + byteArrayOf(8, 2, 0, 0, 0))
        chunk("IDAT", byteArrayOf(0x78, 0x01))
    }.toByteArray()

    @Test
    fun aPictureStoredOverTheByteLimitIsTooLargeWithoutBeingRead(): Unit = runBlocking {
        val reads = ArrayList<Int>()
        val oversized = RichNovelContent(TestBook().layout(), listOf("webtoon"), listOf(RICH_IMAGE_MAX_BYTES + 1)) { index ->
            reads += index
            error("an oversized picture must not be read")
        }
        val request = RichPictureRequest(oversized, 0, RichImageKey("webtoon", 2_048), declaredPixels = 1_080L * 30_000)
        assertIs<RichPictureState.TooLarge>(loadRichPicture(request, RichImageCache(limitBytes = 1L shl 20), Dispatchers.Default))
        assertTrue(reads.isEmpty())
        // At the limit it is read and decoded as before.
        val atLimit = RichNovelContent(TestBook().layout(), listOf("webtoon"), listOf(RICH_IMAGE_MAX_BYTES)) { strip }
        val tile = RichImageTile(0, 0, 1_440, 2_880, 1_000, 2_000)
        val tileRequest = RichPictureRequest(atLimit, 0, RichImageKey("webtoon", 0, tile.bounded()), 1_440L * 60_000)
        assertIs<RichPictureState.Ready>(loadRichPicture(tileRequest, RichImageCache(limitBytes = 48L * 1024 * 1024), Dispatchers.Default))
    }
}
