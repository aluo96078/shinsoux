package dev.shinsou.kmp.ui.reader

import androidx.compose.ui.graphics.toComposeImageBitmap
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import javax.imageio.ImageIO
import javax.imageio.stream.ImageInputStreamImpl
import org.jetbrains.skia.Image as SkiaImage

internal actual val richImageCacheLimitBytes: Long = 96L * 1024 * 1024

/**
 * `ImageIO` with source subsampling, which decodes a PNG, JPEG or GIF at a fraction of its size without the full-size
 * pixels ever existing; Skia for what ImageIO does not read (WebP, a CMYK JPEG), scaled down after it is decoded.
 */
internal actual fun decodeRichImage(bytes: ByteArray, targetLongEdge: Int): RichImageDecoding = when {
    bytes.isEmpty() -> RichImageDecoding.Failed
    bytes.size > RICH_IMAGE_MAX_BYTES -> RichImageDecoding.TooLarge
    else -> try {
        subsampled(bytes, targetLongEdge) ?: viaSkia(bytes, targetLongEdge)
    } catch (_: OutOfMemoryError) {
        RichImageDecoding.Failed
    } catch (_: RuntimeException) {
        RichImageDecoding.Failed
    } catch (_: java.io.IOException) {
        RichImageDecoding.Failed
    }
}

@Suppress("ReturnCount") // A reader that cannot read the picture, or a picture that is too large, ends the attempt.
private fun subsampled(bytes: ByteArray, targetLongEdge: Int): RichImageDecoding? {
    ImageIO.createImageInputStream(ByteArrayInputStream(bytes)).use { input ->
        val readers = ImageIO.getImageReaders(input)
        if (!readers.hasNext()) return null
        val reader = readers.next()
        try {
            reader.setInput(input, true, true)
            val width = reader.getWidth(0)
            val height = reader.getHeight(0)
            if (width <= 0 || height <= 0) return null
            if (!richImageWithinBudget(width, height)) return RichImageDecoding.TooLarge
            val sample = richImageSampleSize(width, height, targetLongEdge)
            val parameters = reader.defaultReadParam.apply { setSourceSubsampling(sample, sample, 0, 0) }
            return RichImageDecoding.Decoded(reader.read(0, parameters).toComposeImageBitmap())
        } catch (_: java.io.IOException) {
            return null
        } finally {
            reader.dispose()
        }
    }
}

@Suppress("ReturnCount") // A picture that cannot be read or is too large ends the attempt; small ones are not scaled.
private fun viaSkia(bytes: ByteArray, targetLongEdge: Int): RichImageDecoding {
    val image = SkiaImage.makeFromEncoded(bytes)
    try {
        if (image.width <= 0 || image.height <= 0) return RichImageDecoding.Failed
        if (image.width.toLong() * image.height > RICH_IMAGE_MAX_PIXELS) return RichImageDecoding.TooLarge
        val longEdge = maxOf(image.width, image.height)
        val target = targetLongEdge.coerceIn(1, RICH_IMAGE_MAX_LONG_EDGE)
        if (longEdge <= target) return RichImageDecoding.Decoded(image.toComposeImageBitmap())
        val scale = target.toFloat() / longEdge
        val width = (image.width * scale).toInt().coerceAtLeast(1)
        val height = (image.height * scale).toInt().coerceAtLeast(1)
        val surface = org.jetbrains.skia.Surface.makeRasterN32Premul(width, height)
        try {
            surface.canvas.drawImageRect(
                image,
                org.jetbrains.skia.Rect.makeWH(image.width.toFloat(), image.height.toFloat()),
                org.jetbrains.skia.Rect.makeWH(width.toFloat(), height.toFloat()),
                org.jetbrains.skia.SamplingMode.LINEAR,
                null,
                true,
            )
            return surface.makeImageSnapshot().use { RichImageDecoding.Decoded(it.toComposeImageBitmap()) }
        } finally {
            surface.close()
        }
    } finally {
        image.close()
    }
}

/**
 * A tile of a picture: `ImageIO` reads the source region of it, subsampled, so only the rows of the tile are decoded (a JPEG
 * skips the rest, a PNG inflates through it a row at a time); it is then scaled to the size asked for. What `ImageIO` does not
 * read (WebP, a CMYK JPEG) goes through Skia, which decodes it whole: for a picture of at most [RICH_TILE_FALLBACK_FULL_PIXELS] pixels.
 */
internal actual fun decodeRichImageTile(bytes: ByteArray, tile: RichImageTile): RichImageDecoding = when {
    bytes.isEmpty() -> RichImageDecoding.Failed
    bytes.size > RICH_IMAGE_MAX_BYTES -> RichImageDecoding.TooLarge
    else -> try {
        tiled(bytes, tile) ?: tileViaSkia(bytes, tile)
    } catch (_: OutOfMemoryError) {
        RichImageDecoding.Failed
    } catch (_: RuntimeException) {
        RichImageDecoding.Failed
    } catch (_: java.io.IOException) {
        RichImageDecoding.Failed
    }
}

/** The picture's bytes read in place, with no copy of them (an `ImageIO` stream over a byte array would cache one). */
private class BytesImageInputStream(private val bytes: ByteArray) : ImageInputStreamImpl() {
    override fun read(): Int {
        bitOffset = 0
        if (streamPos >= bytes.size) return -1
        return bytes[(streamPos++).toInt()].toInt() and 0xFF
    }

    @Suppress("ReturnCount") // The end of the bytes, nothing asked for and what is read are three answers.
    override fun read(into: ByteArray, off: Int, len: Int): Int {
        bitOffset = 0
        if (len == 0) return 0
        if (streamPos >= bytes.size) return -1
        val count = minOf(len.toLong(), bytes.size - streamPos).toInt()
        System.arraycopy(bytes, streamPos.toInt(), into, off, count)
        streamPos += count
        return count
    }

    override fun length(): Long = bytes.size.toLong()
}

/** [tile] cut to a picture of [width] by [height], its size asked for kept in proportion; null when none of it is inside. */
@Suppress("ReturnCount") // Nothing inside, or all of it inside, ends the cutting early.
private fun RichImageTile.cutTo(width: Int, height: Int): RichImageTile? {
    val cut = clippedTo(width, height) ?: return null
    if (cut === this) return this
    return cut.copy(
        outWidth = (outWidth.toLong() * cut.srcWidth / srcWidth).toInt().coerceAtLeast(1),
        outHeight = (outHeight.toLong() * cut.srcHeight / srcHeight).toInt().coerceAtLeast(1),
    )
}

@Suppress("ReturnCount") // A reader that cannot read the picture, or a picture that is too large, ends the attempt.
private fun tiled(bytes: ByteArray, requested: RichImageTile): RichImageDecoding? {
    BytesImageInputStream(bytes).use { input ->
        val readers = ImageIO.getImageReaders(input)
        if (!readers.hasNext()) return null
        val reader = readers.next()
        try {
            reader.setInput(input, true, true)
            val width = reader.getWidth(0)
            val height = reader.getHeight(0)
            if (width <= 0 || height <= 0) return null
            if (!richImageWithinBudget(width, height)) return RichImageDecoding.TooLarge
            val tile = requested.bounded().cutTo(width, height) ?: return RichImageDecoding.Failed
            val sample = richTileSample(tile.srcWidth, tile.srcHeight, tile.outWidth, tile.outHeight)
            val parameters = reader.defaultReadParam.apply {
                sourceRegion = Rectangle(tile.srcX, tile.srcY, tile.srcWidth, tile.srcHeight)
                setSourceSubsampling(sample, sample, 0, 0)
            }
            return RichImageDecoding.Decoded(scaledTo(reader.read(0, parameters), tile.outWidth, tile.outHeight).toComposeImageBitmap())
        } catch (_: java.io.IOException) {
            return null
        } finally {
            reader.dispose()
        }
    }
}

/** [image] at [width] by [height]: itself when it is that size, else drawn smoothly into one (it is under twice as large, a sampled one). */
private fun scaledTo(image: BufferedImage, width: Int, height: Int): BufferedImage {
    if (image.width == width && image.height == height) return image
    val scaled = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
    val graphics = scaled.createGraphics()
    try {
        graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
        graphics.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
        graphics.drawImage(image, 0, 0, width, height, null)
    } finally {
        graphics.dispose()
    }
    return scaled
}

@Suppress("ReturnCount") // A picture that cannot be read or is too large ends the attempt.
private fun tileViaSkia(bytes: ByteArray, requested: RichImageTile): RichImageDecoding {
    val image = SkiaImage.makeFromEncoded(bytes)
    try {
        if (image.width <= 0 || image.height <= 0) return RichImageDecoding.Failed
        if (image.width.toLong() * image.height > RICH_TILE_FALLBACK_FULL_PIXELS) return RichImageDecoding.TooLarge
        val tile = requested.bounded().cutTo(image.width, image.height) ?: return RichImageDecoding.Failed
        val surface = org.jetbrains.skia.Surface.makeRasterN32Premul(tile.outWidth, tile.outHeight)
        try {
            surface.canvas.drawImageRect(
                image,
                org.jetbrains.skia.Rect.makeXYWH(tile.srcX.toFloat(), tile.srcY.toFloat(), tile.srcWidth.toFloat(), tile.srcHeight.toFloat()),
                org.jetbrains.skia.Rect.makeWH(tile.outWidth.toFloat(), tile.outHeight.toFloat()),
                org.jetbrains.skia.SamplingMode.LINEAR,
                null,
                true,
            )
            return surface.makeImageSnapshot().use { RichImageDecoding.Decoded(it.toComposeImageBitmap()) }
        } finally {
            surface.close()
        }
    } finally {
        image.close()
    }
}

/** A desktop heap is told nothing about memory pressure; the cache is emptied with the last reader surface. */
@androidx.compose.runtime.Composable
internal actual fun RichImageMemoryPressureEffect(onPressure: () -> Unit) = Unit
