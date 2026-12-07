package dev.shinsou.kmp.ui.reader

import androidx.compose.ui.graphics.ImageBitmap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** The decoded pictures of rich texts are kept by the bytes they take (docs/architecture/0010 section 3.7). */
class RichImageCacheTest {
    private fun picture(width: Int, height: Int): ImageBitmap = ImageBitmap(width, height)

    @Test
    fun theLeastRecentlyUsedPictureGoesFirstWhenThePicturesAreOverTheLimit() {
        // 100 x 100 x 4 = 40,000 bytes each.
        val cache = RichImageCache(limitBytes = 100_000)
        val a = RichImageKey("a", 256)
        val b = RichImageKey("b", 256)
        val c = RichImageKey("c", 256)
        cache.put(a, picture(100, 100))
        cache.put(b, picture(100, 100))
        // a is used again, so b is the oldest.
        assertNotNull(cache[a])
        cache.put(c, picture(100, 100))

        assertNotNull(cache[a])
        assertNull(cache[b])
        assertNotNull(cache[c])
        assertEquals(2, cache.count)
        assertEquals(80_000L, cache.sizeBytes)
    }

    @Test
    fun aPictureOverTheLimitByItselfIsKeptForThePageShowingItAndGoesWithTheNext() {
        val cache = RichImageCache(limitBytes = 10_000)
        val big = RichImageKey("big", 256)
        cache.put(big, picture(100, 100))
        assertNotNull(cache[big])
        assertEquals(1, cache.count)

        val small = RichImageKey("small", 256)
        cache.put(small, picture(10, 10))
        assertNull(cache[big])
        assertNotNull(cache[small])
        assertEquals(400L, cache.sizeBytes)
    }

    @Test
    fun aPictureDecodedAtAnotherSizeIsAnotherEntryAndAReplacedOneIsCountedOnce() {
        val cache = RichImageCache(limitBytes = 1_000_000)
        cache.put(RichImageKey("a", 256), picture(10, 10))
        cache.put(RichImageKey("a", 512), picture(20, 20))
        assertEquals(2, cache.count)
        cache.put(RichImageKey("a", 512), picture(30, 30))
        assertEquals(2, cache.count)
        assertEquals(10 * 10 * 4L + 30 * 30 * 4L, cache.sizeBytes)
        cache.clear()
        assertEquals(0L, cache.sizeBytes)
        assertEquals(0, cache.count)
    }
}
