package dev.shinsou.kmp.ui.reader

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.graphics.asComposeImageBitmap
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.interpretCPointer
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.cinterop.IntVar
import kotlinx.coroutines.CancellationException
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.ImageInfo
import platform.CoreFoundation.CFDataCreate
import platform.CoreFoundation.CFDictionaryAddValue
import platform.CoreFoundation.CFDictionaryCreateMutable
import platform.CoreFoundation.CFDictionaryGetValue
import platform.CoreFoundation.CFDictionaryRef
import platform.CoreFoundation.CFNumberCreate
import platform.CoreFoundation.CFNumberGetValue
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.CFStringRef
import platform.CoreFoundation.kCFBooleanTrue
import platform.CoreFoundation.kCFTypeDictionaryKeyCallBacks
import platform.CoreFoundation.kCFTypeDictionaryValueCallBacks
import platform.CoreFoundation.kCFNumberIntType
import platform.CoreGraphics.CGBitmapContextCreate
import platform.CoreGraphics.CGColorSpaceCreateDeviceRGB
import platform.CoreGraphics.CGColorSpaceRelease
import platform.CoreGraphics.CGContextDrawImage
import platform.CoreGraphics.CGContextRef
import platform.CoreGraphics.CGContextRelease
import platform.CoreGraphics.CGImageAlphaInfo
import platform.CoreGraphics.CGContextSetInterpolationQuality
import platform.CoreGraphics.CGImageCreateWithImageInRect
import platform.CoreGraphics.CGImageGetHeight
import platform.CoreGraphics.kCGInterpolationHigh
import platform.CoreFoundation.kCFBooleanFalse
import platform.ImageIO.CGImageSourceCreateImageAtIndex
import platform.ImageIO.kCGImageSourceShouldCache
import platform.CoreGraphics.CGImageGetWidth
import platform.CoreGraphics.CGImageRef
import platform.CoreGraphics.CGImageRelease
import platform.CoreGraphics.CGRectMake
import platform.ImageIO.CGImageSourceCopyPropertiesAtIndex
import platform.ImageIO.CGImageSourceCreateThumbnailAtIndex
import platform.ImageIO.CGImageSourceCreateWithData
import platform.ImageIO.CGImageSourceRef
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.UIKit.UIApplicationDidReceiveMemoryWarningNotification
import platform.ImageIO.kCGImagePropertyPixelHeight
import platform.ImageIO.kCGImagePropertyPixelWidth
import platform.ImageIO.kCGImageSourceCreateThumbnailFromImageAlways
import platform.ImageIO.kCGImageSourceCreateThumbnailWithTransform
import platform.ImageIO.kCGImageSourceShouldCacheImmediately
import platform.ImageIO.kCGImageSourceThumbnailMaxPixelSize

internal actual val richImageCacheLimitBytes: Long = 96L * 1024 * 1024

/**
 * ImageIO's thumbnail decoder (`CGImageSourceCreateThumbnailAtIndex`): the picture is decoded at the size asked for,
 * the full-size pixels never exist; they are then drawn into RGBA pixels that Skia shows as a Compose bitmap. Never throws
 * for a bad picture (no memory for it included).
 */
internal actual fun decodeRichImage(bytes: ByteArray, targetLongEdge: Int): RichImageDecoding = try {
    decodeChecked(bytes, targetLongEdge)
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: OutOfMemoryError) {
    RichImageDecoding.Failed
} catch (@Suppress("TooGenericExceptionCaught") _: Exception) { // The contract is that a bad picture never throws.
    RichImageDecoding.Failed
}

@OptIn(ExperimentalForeignApi::class)
@Suppress("ReturnCount")
private fun decodeChecked(bytes: ByteArray, targetLongEdge: Int): RichImageDecoding {
    if (bytes.isEmpty()) return RichImageDecoding.Failed
    if (bytes.size > RICH_IMAGE_MAX_BYTES) return RichImageDecoding.TooLarge
    val data = bytes.usePinned { CFDataCreate(null, it.addressOf(0).reinterpret(), bytes.size.convert()) }
        ?: return RichImageDecoding.Failed
    try {
        val source = CGImageSourceCreateWithData(data, null) ?: return RichImageDecoding.Failed
        try {
            val properties = CGImageSourceCopyPropertiesAtIndex(source, 0u, null) ?: return RichImageDecoding.Failed
            val width: Int
            val height: Int
            try {
                width = properties.intValue(kCGImagePropertyPixelWidth)
                height = properties.intValue(kCGImagePropertyPixelHeight)
            } finally {
                CFRelease(properties)
            }
            if (width <= 0 || height <= 0) return RichImageDecoding.Failed
            if (!richImageWithinBudget(width, height)) return RichImageDecoding.TooLarge
            return thumbnailOf(source, targetLongEdge)
        } finally {
            CFRelease(source)
        }
    } finally {
        CFRelease(data)
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun thumbnailOf(source: CGImageSourceRef, targetLongEdge: Int): RichImageDecoding {
    val thumbnail = createThumbnail(source, targetLongEdge) ?: return RichImageDecoding.Failed
    try {
        val width = CGImageGetWidth(thumbnail).toInt()
        val height = CGImageGetHeight(thumbnail).toInt()
        return drawnAsBitmap(width, height) { context ->
            CGContextDrawImage(context, CGRectMake(0.0, 0.0, width.toDouble(), height.toDouble()), thumbnail)
        }
    } finally {
        CGImageRelease(thumbnail)
    }
}

/** The thumbnail ImageIO decodes at [targetLongEdge] (never the full-size pixels); null when it makes none. */
@OptIn(ExperimentalForeignApi::class)
@Suppress("ReturnCount") // A Core Foundation object that cannot be made ends the attempt; what was made is released after.
private fun createThumbnail(source: CGImageSourceRef, targetLongEdge: Int): CGImageRef? = memScoped {
    val edge = alloc<IntVar>().apply { value = targetLongEdge.coerceIn(1, RICH_IMAGE_MAX_LONG_EDGE) }
    val number = CFNumberCreate(null, kCFNumberIntType, edge.ptr) ?: return@memScoped null
    try {
        // The callbacks make the dictionary retain its keys and values and compare them as Core Foundation objects, as ImageIO reads them.
        val options = CFDictionaryCreateMutable(null, 4, kCFTypeDictionaryKeyCallBacks.ptr, kCFTypeDictionaryValueCallBacks.ptr)
            ?: return@memScoped null
        try {
            CFDictionaryAddValue(options, kCGImageSourceCreateThumbnailFromImageAlways, kCFBooleanTrue)
            CFDictionaryAddValue(options, kCGImageSourceCreateThumbnailWithTransform, kCFBooleanTrue)
            CFDictionaryAddValue(options, kCGImageSourceShouldCacheImmediately, kCFBooleanTrue)
            CFDictionaryAddValue(options, kCGImageSourceThumbnailMaxPixelSize, number)
            CGImageSourceCreateThumbnailAtIndex(source, 0u, options)
        } finally {
            CFRelease(options)
        }
    } finally {
        CFRelease(number)
    }
}

/** What [draw] draws into the pixels of a Skia bitmap [width] by [height], which are allocated once and stay the bitmap's own. */
@OptIn(ExperimentalForeignApi::class)
@Suppress("ReturnCount") // A bitmap or context that cannot be made ends the attempt; what was made is released after.
private fun drawnAsBitmap(width: Int, height: Int, draw: (CGContextRef) -> Unit): RichImageDecoding {
    if (width <= 0 || height <= 0) return RichImageDecoding.Failed
    val bitmap = Bitmap()
    var kept = false
    try {
        bitmap.allocPixels(ImageInfo(width, height, ColorType.RGBA_8888, ColorAlphaType.PREMUL))
        val pixmap = bitmap.peekPixels() ?: return RichImageDecoding.Failed
        // With no address CoreGraphics would draw into a buffer of its own, and the bitmap would stay blank.
        val pixels = interpretCPointer<ByteVar>(pixmap.addr) ?: return RichImageDecoding.Failed
        val space = CGColorSpaceCreateDeviceRGB() ?: return RichImageDecoding.Failed
        try {
            val context = CGBitmapContextCreate(
                pixels,
                width.convert(),
                height.convert(),
                8u,
                pixmap.rowBytes.convert(),
                space,
                CGImageAlphaInfo.kCGImageAlphaPremultipliedLast.value,
            ) ?: return RichImageDecoding.Failed
            try {
                CGContextSetInterpolationQuality(context, kCGInterpolationHigh)
                draw(context)
            } finally {
                CGContextRelease(context)
            }
        } finally {
            CGColorSpaceRelease(space)
        }
        kept = true
        return RichImageDecoding.Decoded(bitmap.asComposeImageBitmap())
    } finally {
        if (!kept) bitmap.close()
    }
}

/**
 * A tile of a picture: ImageIO makes the picture's `CGImage` without decoding it (no cache), a sub-image of the tile's rectangle
 * shares its data, and drawing it into the tile's bitmap decodes what is drawn, and no more of the picture. It is drawn in bands of
 * at most [TILE_BAND_PIXELS] source pixels, so a tile cut from a picture much larger than it is shown never has more than a band decoded
 * at once. (The sub-image is drawn as it is stored: an EXIF orientation is not applied, as it is not for a strip.)
 */
internal actual fun decodeRichImageTile(bytes: ByteArray, tile: RichImageTile): RichImageDecoding = try {
    tileChecked(bytes, tile)
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: OutOfMemoryError) {
    RichImageDecoding.Failed
} catch (@Suppress("TooGenericExceptionCaught") _: Exception) { // The contract is that a bad picture never throws.
    RichImageDecoding.Failed
}

private const val TILE_BAND_PIXELS = 4_000_000L

@OptIn(ExperimentalForeignApi::class)
@Suppress("ReturnCount")
private fun tileChecked(bytes: ByteArray, requested: RichImageTile): RichImageDecoding {
    if (bytes.isEmpty()) return RichImageDecoding.Failed
    if (bytes.size > RICH_IMAGE_MAX_BYTES) return RichImageDecoding.TooLarge
    val data = bytes.usePinned { CFDataCreate(null, it.addressOf(0).reinterpret(), bytes.size.convert()) }
        ?: return RichImageDecoding.Failed
    try {
        val source = CGImageSourceCreateWithData(data, null) ?: return RichImageDecoding.Failed
        try {
            val properties = CGImageSourceCopyPropertiesAtIndex(source, 0u, null) ?: return RichImageDecoding.Failed
            val width: Int
            val height: Int
            try {
                width = properties.intValue(kCGImagePropertyPixelWidth)
                height = properties.intValue(kCGImagePropertyPixelHeight)
            } finally {
                CFRelease(properties)
            }
            if (width <= 0 || height <= 0) return RichImageDecoding.Failed
            if (!richImageWithinBudget(width, height)) return RichImageDecoding.TooLarge
            val bounded = requested.bounded()
            val tile = bounded.clippedTo(width, height) ?: return RichImageDecoding.Failed
            val outWidth = (bounded.outWidth.toLong() * tile.srcWidth / bounded.srcWidth).toInt().coerceAtLeast(1)
            val outHeight = (bounded.outHeight.toLong() * tile.srcHeight / bounded.srcHeight).toInt().coerceAtLeast(1)
            return drawnTile(source, tile.copy(outWidth = outWidth, outHeight = outHeight))
        } finally {
            CFRelease(source)
        }
    } finally {
        CFRelease(data)
    }
}

@OptIn(ExperimentalForeignApi::class)
@Suppress("ReturnCount") // An image that cannot be made ends the attempt; what was made is released after.
private fun drawnTile(source: CGImageSourceRef, tile: RichImageTile): RichImageDecoding {
    val options = CFDictionaryCreateMutable(null, 1, kCFTypeDictionaryKeyCallBacks.ptr, kCFTypeDictionaryValueCallBacks.ptr)
        ?: return RichImageDecoding.Failed
    val image: CGImageRef
    try {
        CFDictionaryAddValue(options, kCGImageSourceShouldCache, kCFBooleanFalse)
        image = CGImageSourceCreateImageAtIndex(source, 0u, options) ?: return RichImageDecoding.Failed
    } finally {
        CFRelease(options)
    }
    try {
        val bandRows = (TILE_BAND_PIXELS / tile.srcWidth).toInt().coerceAtLeast(1)
        return drawnAsBitmap(tile.outWidth, tile.outHeight) { context ->
            var row = 0
            while (row < tile.srcHeight) {
                val rows = minOf(bandRows, tile.srcHeight - row)
                val band = CGImageCreateWithImageInRect(
                    image,
                    CGRectMake(tile.srcX.toDouble(), (tile.srcY + row).toDouble(), tile.srcWidth.toDouble(), rows.toDouble()),
                )
                if (band != null) {
                    try {
                        // The rows of the tile that this band is, counted from the top as the bitmap is; CoreGraphics counts from the bottom.
                        val top = (row.toLong() * tile.outHeight / tile.srcHeight).toInt()
                        val bottom = if (row + rows >= tile.srcHeight) tile.outHeight else ((row + rows).toLong() * tile.outHeight / tile.srcHeight).toInt()
                        CGContextDrawImage(
                            context,
                            CGRectMake(0.0, (tile.outHeight - bottom).toDouble(), tile.outWidth.toDouble(), (bottom - top).toDouble()),
                            band,
                        )
                    } finally {
                        CGImageRelease(band)
                    }
                }
                row += rows
            }
        }
    } finally {
        CGImageRelease(image)
    }
}

/** The number a ImageIO properties dictionary holds under [key]; 0 when there is none. */
@OptIn(ExperimentalForeignApi::class)
private fun CFDictionaryRef.intValue(key: CFStringRef?): Int = memScoped {
    val value = CFDictionaryGetValue(this@intValue, key) ?: return@memScoped 0
    val out = alloc<IntVar>()
    if (CFNumberGetValue(value.reinterpret(), kCFNumberIntType, out.ptr)) out.value else 0
}

private const val BYTES_PER_PIXEL = 4

/** The system's memory warning (posted on the main queue): the pictures are let go. */
@Composable
internal actual fun RichImageMemoryPressureEffect(onPressure: () -> Unit) {
    val current by rememberUpdatedState(onPressure)
    DisposableEffect(Unit) {
        val observer = NSNotificationCenter.defaultCenter.addObserverForName(
            name = UIApplicationDidReceiveMemoryWarningNotification,
            `object` = null,
            queue = NSOperationQueue.mainQueue,
        ) { _ -> current() }
        onDispose { NSNotificationCenter.defaultCenter.removeObserver(observer) }
    }
}
