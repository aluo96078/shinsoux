package dev.shinsou.kmp.ui.reader

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The decoded pictures of rich texts are kept by the bytes they take (docs/architecture/0010 section 3.7). */
class RichImageSizingTest {
    @Test
    fun theDecodeEdgeIsTheNext256AndNeverOver2048() {
        assertEquals(256, richImageDecodeEdge(1))
        assertEquals(256, richImageDecodeEdge(256))
        assertEquals(512, richImageDecodeEdge(257))
        assertEquals(1_024, richImageDecodeEdge(1_000))
        assertEquals(RICH_IMAGE_MAX_LONG_EDGE, richImageDecodeEdge(5_000))
    }

    @Test
    fun theSampleSizeKeepsTheLongestEdgeAtLeastTheTarget() {
        assertEquals(1, richImageSampleSize(1_000, 800, 2_048))
        assertEquals(4, richImageSampleSize(4_000, 3_000, 512))
        assertEquals(1, richImageSampleSize(900, 600, 512))
        assertEquals(8, richImageSampleSize(6_000, 4_000, 700).also { assertTrue(6_000 / it >= 700) })
        // A target over the longest edge a page decodes is held to it.
        assertEquals(2, richImageSampleSize(5_000, 3_000, 9_999))
    }
}
