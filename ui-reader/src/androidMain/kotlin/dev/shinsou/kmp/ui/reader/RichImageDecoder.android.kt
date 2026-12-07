package dev.shinsou.kmp.ui.reader

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import android.content.ComponentCallbacks2
import android.content.res.Configuration
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext

internal actual val richImageCacheLimitBytes: Long = 48L * 1024 * 1024

/** `BitmapFactory`: the size from the header alone, then one decode that is already sampled down. */
internal actual fun decodeRichImage(bytes: ByteArray, targetLongEdge: Int): RichImageDecoding = when {
    bytes.isEmpty() -> RichImageDecoding.Failed
    bytes.size > RICH_IMAGE_MAX_BYTES -> RichImageDecoding.TooLarge
    else -> decodeSampled(bytes, targetLongEdge)
}

private fun decodeSampled(bytes: ByteArray, targetLongEdge: Int): RichImageDecoding {
    return try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val width = bounds.outWidth
        val height = bounds.outHeight
        when {
            width <= 0 || height <= 0 -> RichImageDecoding.Failed
            !richImageWithinBudget(width, height) -> RichImageDecoding.TooLarge
            else -> {
                val options = BitmapFactory.Options().apply {
                    inSampleSize = richImageSampleSize(width, height, targetLongEdge)
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                    ?.let { RichImageDecoding.Decoded(it.asImageBitmap()) }
                    ?: RichImageDecoding.Failed
            }
        }
    } catch (_: OutOfMemoryError) {
        RichImageDecoding.Failed
    } catch (_: RuntimeException) {
        RichImageDecoding.Failed
    }
}

/**
 * `BitmapRegionDecoder` (JPEG, PNG, WebP, and HEIF where the system has it): it decodes the rectangle of the tile at a sample size,
 * and never the rest of the picture; the bitmap is then scaled to the size asked for. For a format it cannot read (a GIF) the picture
 * is decoded whole, sampled so that it has at most [RICH_TILE_FALLBACK_FULL_PIXELS] pixels, when it is not already more than that.
 */
internal actual fun decodeRichImageTile(bytes: ByteArray, tile: RichImageTile): RichImageDecoding = when {
    bytes.isEmpty() -> RichImageDecoding.Failed
    bytes.size > RICH_IMAGE_MAX_BYTES -> RichImageDecoding.TooLarge
    else -> try {
        decodeRegion(bytes, tile)
    } catch (_: OutOfMemoryError) {
        RichImageDecoding.Failed
    } catch (_: RuntimeException) {
        RichImageDecoding.Failed
    }
}

@Suppress("ReturnCount") // A picture that cannot be read, is too large or lies outside the tile ends the attempt.
private fun decodeRegion(bytes: ByteArray, requested: RichImageTile): RichImageDecoding {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    val width = bounds.outWidth
    val height = bounds.outHeight
    if (width <= 0 || height <= 0) return RichImageDecoding.Failed
    if (!richImageWithinBudget(width, height)) return RichImageDecoding.TooLarge
    val clipped = requested.bounded().clippedTo(width, height) ?: return RichImageDecoding.Failed
    val tile = if (clipped === requested) clipped else clipped.copy(
        outWidth = (requested.outWidth.toLong() * clipped.srcWidth / requested.srcWidth).toInt().coerceAtLeast(1),
        outHeight = (requested.outHeight.toLong() * clipped.srcHeight / requested.srcHeight).toInt().coerceAtLeast(1),
    )
    val decoded = regionBitmap(bytes, tile) ?: wholeBitmap(bytes, width, height, tile)
    return decoded?.let { RichImageDecoding.Decoded(scaledTo(it, tile.outWidth, tile.outHeight).asImageBitmap()) }
        ?: if (width.toLong() * height > RICH_TILE_FALLBACK_FULL_PIXELS) RichImageDecoding.TooLarge else RichImageDecoding.Failed
}

private fun regionBitmap(bytes: ByteArray, tile: RichImageTile): Bitmap? {
    @Suppress("DEPRECATION") // The byte array overload is the one every level has.
    val decoder: BitmapRegionDecoder? = try {
        BitmapRegionDecoder.newInstance(bytes, 0, bytes.size, false)
    } catch (_: java.io.IOException) {
        null
    }
    if (decoder == null) return null
    try {
        val options = BitmapFactory.Options().apply {
            inSampleSize = richTileSample(tile.srcWidth, tile.srcHeight, tile.outWidth, tile.outHeight)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return decoder.decodeRegion(Rect(tile.srcX, tile.srcY, tile.srcX + tile.srcWidth, tile.srcY + tile.srcHeight), options)
    } finally {
        decoder.recycle()
    }
}

/** The tile cut out of a picture decoded whole and sampled, for a format with no region decoder; null when the picture is too large for that. */
@Suppress("ReturnCount") // A decode that fails, or a tile outside the picture, ends the attempt; what was decoded is let go after.
private fun wholeBitmap(bytes: ByteArray, width: Int, height: Int, tile: RichImageTile): Bitmap? {
    var sample = 1
    while ((width.toLong() / sample) * (height / sample) > RICH_TILE_FALLBACK_FULL_PIXELS) sample *= 2
    val whole = BitmapFactory.decodeByteArray(
        bytes, 0, bytes.size,
        BitmapFactory.Options().apply { inSampleSize = sample; inPreferredConfig = Bitmap.Config.ARGB_8888 },
    ) ?: return null
    var cut: Bitmap? = null
    try {
        val x = tile.srcX / sample
        val y = tile.srcY / sample
        val right = minOf(whole.width, (tile.srcX + tile.srcWidth + sample - 1) / sample)
        val bottom = minOf(whole.height, (tile.srcY + tile.srcHeight + sample - 1) / sample)
        if (right <= x || bottom <= y) return null
        cut = Bitmap.createBitmap(whole, x, y, right - x, bottom - y)
        return cut
    } finally {
        // Cutting all of a bitmap gives the bitmap itself.
        if (cut !== whole) whole.recycle()
    }
}

/** [bitmap] at [width] by [height]: itself when it is that size, else a scaled copy, and it is let go. */
private fun scaledTo(bitmap: Bitmap, width: Int, height: Int): Bitmap {
    if (bitmap.width == width && bitmap.height == height) return bitmap
    val scaled = Bitmap.createScaledBitmap(bitmap, width, height, true)
    if (scaled !== bitmap) bitmap.recycle()
    return scaled
}

/** `onTrimMemory` (always on the main thread) from "running moderate" up: the system wants memory back. */
@Composable
internal actual fun RichImageMemoryPressureEffect(onPressure: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val current by rememberUpdatedState(onPressure)
    DisposableEffect(context) {
        val callbacks = object : ComponentCallbacks2 {
            override fun onTrimMemory(level: Int) {
                if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE) current()
            }

            override fun onConfigurationChanged(newConfig: Configuration) = Unit

            override fun onLowMemory() = current()
        }
        context.registerComponentCallbacks(callbacks)
        onDispose { context.unregisterComponentCallbacks(callbacks) }
    }
}
