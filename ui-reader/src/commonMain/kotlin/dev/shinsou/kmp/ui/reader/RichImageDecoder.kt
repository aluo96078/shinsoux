package dev.shinsou.kmp.ui.reader

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.graphics.ImageBitmap

/** What decoding a picture of a rich text for a page came to (docs/architecture/0010 section 3.7). */
internal sealed interface RichImageDecoding {
    /** The picture, decoded down to at most about the size asked for. */
    class Decoded(val image: ImageBitmap) : RichImageDecoding

    /** Larger than a page decodes: its body is over [RICH_IMAGE_MAX_BYTES], or its header declares more than [richImageWithinBudget] allows. */
    data object TooLarge : RichImageDecoding

    /** Not a picture this platform can decode (a format it lacks, a damaged file, no memory for it). */
    data object Failed : RichImageDecoding
}

/** The longest edge of the pixels a page decodes a picture to. */
internal const val RICH_IMAGE_MAX_LONG_EDGE: Int = 2_048

/** The most pixels a picture may declare and still be decoded in a page. */
internal const val RICH_IMAGE_MAX_PIXELS: Long = 60_000_000L

/** The most bytes a picture may have and still be decoded in a page. */
internal const val RICH_IMAGE_MAX_BYTES: Long = 32L * 1024 * 1024

/**
 * Decodes [bytes] (PNG, JPEG, GIF's first frame, WebP, and what the platform adds) for a page, down-sampled while it is
 * decoded, never to the full size first, so that its longest edge is at least [targetLongEdge] (at most
 * [RICH_IMAGE_MAX_LONG_EDGE]) where the picture is that large, and as small as the sampling allows. Blocking and heavy:
 * call it off the main thread. Never throws for a bad picture: that is [RichImageDecoding.Failed].
 */
internal expect fun decodeRichImage(bytes: ByteArray, targetLongEdge: Int): RichImageDecoding

/**
 * Decodes [tile] of the picture [bytes] is: the part of it the tile names, to [RichImageTile.outWidth] by [RichImageTile.outHeight]
 * (both within [RichImageTile.bounded]), without the rest of the picture ever being decoded where the platform can read a part
 * of it (Android's region decoder, ImageIO's source region, CoreGraphics' sub-image); where it cannot, the picture is decoded whole
 * only if it has at most [RICH_TILE_FALLBACK_FULL_PIXELS] pixels, sampled, and is [RichImageDecoding.TooLarge] otherwise. A tile
 * partly outside the picture is cut to it. Blocking and heavy: call it off the main thread. Never throws for a bad picture.
 */
internal expect fun decodeRichImageTile(bytes: ByteArray, tile: RichImageTile): RichImageDecoding

/** How many bytes of decoded pictures the reader keeps: 48 MB on Android, where a heap may be 256 MB, and 96 MB elsewhere. */
internal expect val richImageCacheLimitBytes: Long

/**
 * The decoded pictures of rich texts the reader has on its pages, kept by the bytes they take, least recently used out
 * first, so a long chapter of plates never holds more than [limitBytes] (docs/architecture/0010 section 3.7). A page
 * shows its picture and the two next to it at most, which the limit is sized for. Used on the composing thread only.
 */
internal class RichImageCache(private val limitBytes: Long = richImageCacheLimitBytes) {
    private val entries = LinkedHashMap<RichImageKey, ImageBitmap>()
    private var totalBytes = 0L

    val sizeBytes: Long get() = totalBytes
    val count: Int get() = entries.size

    /** The picture of [key], now the most recently used; null when it is not kept. */
    operator fun get(key: RichImageKey): ImageBitmap? {
        val found = entries.remove(key) ?: return null
        entries[key] = found
        return found
    }

    /** Keeps [image] as [key], and lets the least recently used go until the pictures fit [limitBytes] again. */
    fun put(key: RichImageKey, image: ImageBitmap) {
        entries.remove(key)?.let { totalBytes -= it.byteCount() }
        entries[key] = image
        totalBytes += image.byteCount()
        val oldest = entries.entries.iterator()
        // The picture just added stays even when it alone is over the limit: the page showing it needs it.
        while (totalBytes > limitBytes && entries.size > 1 && oldest.hasNext()) {
            val eldest = oldest.next()
            if (eldest.key == key) continue
            totalBytes -= eldest.value.byteCount()
            oldest.remove()
        }
    }

    fun clear() {
        entries.clear()
        totalBytes = 0L
    }

    private fun ImageBitmap.byteCount(): Long = width.toLong() * height * BYTES_PER_PIXEL

    private companion object {
        const val BYTES_PER_PIXEL = 4
    }
}

/** A decoded picture of a rich text: the resource it comes from, and the size band it was decoded for, or the [tile] of it. */
internal data class RichImageKey(val resourceKey: String, val longEdge: Int, val tile: RichImageTile? = null)

/** The longest edge to decode a picture shown [displayLongEdgePixels] long to: the next 256, at most [RICH_IMAGE_MAX_LONG_EDGE]. */
internal fun richImageDecodeEdge(displayLongEdgePixels: Int): Int {
    val band = 256
    return (((displayLongEdgePixels.coerceAtLeast(1) + band - 1) / band) * band).coerceIn(band, RICH_IMAGE_MAX_LONG_EDGE)
}

/** The largest power of two to sample a picture of [width] by [height] by that keeps its longest edge at least [targetLongEdge] (never below 1). */
internal fun richImageSampleSize(width: Int, height: Int, targetLongEdge: Int): Int {
    val target = targetLongEdge.coerceIn(1, RICH_IMAGE_MAX_LONG_EDGE)
    var sample = 1
    while (maxOf(width, height) / (sample * 2) >= target) sample *= 2
    return sample
}

/**
 * The cache the reader's pages share. Like the cache, used on the main (composing) thread only: reader surfaces
 * [acquire] it as they enter composition and [release] it as they leave, and the last one out empties it.
 */
internal object RichImageCaches {
    val shared: RichImageCache = RichImageCache()
    private var surfaces = 0

    fun acquire() {
        surfaces++
    }

    fun release() {
        surfaces = (surfaces - 1).coerceAtLeast(0)
        if (surfaces == 0) shared.clear()
    }
}

/** Reports to [onPressure] when the system is short of memory, for as long as this is in composition (main thread). */
@Composable
internal expect fun RichImageMemoryPressureEffect(onPressure: () -> Unit)

/**
 * Keeps the decoded pictures only while a reader surface is on screen (docs/architecture/0010 section 5): they are let go
 * with the last surface, and whenever the system asks for memory back.
 */
@Composable
internal fun RichImageCacheLifetime() {
    DisposableEffect(Unit) {
        RichImageCaches.acquire()
        onDispose { RichImageCaches.release() }
    }
    RichImageMemoryPressureEffect { RichImageCaches.shared.clear() }
}
