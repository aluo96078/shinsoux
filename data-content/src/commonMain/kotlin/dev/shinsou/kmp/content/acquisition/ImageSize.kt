package dev.shinsou.kmp.content.acquisition

/** The pixel size an image file declares in its header. */
internal class ImageSize(val width: Int, val height: Int)

/**
 * Reads the size of a PNG, JPEG, GIF or WebP from its header, without decoding anything
 * (docs/architecture/0010 section 3.2): a page can be measured before a picture is. Null when [bytes] is
 * none of those or its header is cut short or declares a size of zero.
 */
internal fun readImageSize(bytes: ByteArray): ImageSize? {
    val size = when {
        bytes.startsWith(PNG_SIGNATURE) -> pngSize(bytes)
        bytes.startsWith(JPEG_SIGNATURE) -> jpegSize(bytes)
        bytes.startsWith(GIF87) || bytes.startsWith(GIF89) -> gifSize(bytes)
        bytes.startsWith(RIFF) && bytes.size >= WEBP_FORM_END && bytes.matches(WEBP_FORM_START, WEBP) -> webpSize(bytes)
        else -> null
    }
    return size?.takeIf { it.width > 0 && it.height > 0 }
}

private fun pngSize(bytes: ByteArray): ImageSize? {
    if (bytes.size < PNG_IHDR_END || !bytes.matches(PNG_TYPE_AT, IHDR)) return null
    return ImageSize(bytes.bigEndianInt(PNG_WIDTH_AT), bytes.bigEndianInt(PNG_HEIGHT_AT))
}

private fun gifSize(bytes: ByteArray): ImageSize? {
    if (bytes.size < GIF_HEADER_END) return null
    return ImageSize(bytes.littleEndianShort(GIF_WIDTH_AT), bytes.littleEndianShort(GIF_WIDTH_AT + 2))
}

/** Walks the marker segments to the first start-of-frame, which holds the size. */
@Suppress("ReturnCount") // The walk ends wherever the header is cut short or has nothing more to give.
private fun jpegSize(bytes: ByteArray): ImageSize? {
    var index = 2
    while (index + 4 <= bytes.size) {
        if (bytes[index].toInt() and BYTE_MASK != JPEG_MARKER_PREFIX) return null
        var marker = bytes[index + 1].toInt() and BYTE_MASK
        while (marker == JPEG_MARKER_PREFIX && index + 2 < bytes.size) {
            index++
            marker = bytes[index + 1].toInt() and BYTE_MASK
        }
        index += 2
        val standalone = marker == JPEG_SOI || marker in JPEG_RST_FIRST..JPEG_RST_LAST || marker == JPEG_TEM
        if (!standalone) {
            if (index + 2 > bytes.size) return null
            val length = bytes.bigEndianShort(index)
            if (marker.isStartOfFrame()) {
                if (index + SOF_BODY_LENGTH > bytes.size) return null
                return ImageSize(bytes.bigEndianShort(index + SOF_WIDTH_AT), bytes.bigEndianShort(index + SOF_HEIGHT_AT))
            }
            if (marker == JPEG_SOS || marker == JPEG_EOI || length < 2) return null
            index += length
        }
    }
    return null
}

private fun Int.isStartOfFrame(): Boolean = this in JPEG_SOF_FIRST..JPEG_SOF_LAST && this != JPEG_DHT && this != JPEG_JPG && this != JPEG_DAC

private fun webpSize(bytes: ByteArray): ImageSize? {
    if (bytes.size < WEBP_CHUNK_BODY_AT) return null
    return when {
        bytes.matches(WEBP_FORM_END, VP8X) && bytes.size >= WEBP_CHUNK_BODY_AT + VP8X_BODY_LENGTH ->
            ImageSize(bytes.littleEndian24(WEBP_CHUNK_BODY_AT + VP8X_WIDTH_AT) + 1, bytes.littleEndian24(WEBP_CHUNK_BODY_AT + VP8X_HEIGHT_AT) + 1)
        bytes.matches(WEBP_FORM_END, VP8L) && bytes.size >= WEBP_CHUNK_BODY_AT + VP8L_BODY_LENGTH && bytes[WEBP_CHUNK_BODY_AT].toInt() and BYTE_MASK == VP8L_SIGNATURE -> {
            val bits = bytes.littleEndianInt(WEBP_CHUNK_BODY_AT + 1)
            ImageSize((bits and VP8L_DIMENSION_MASK) + 1, ((bits ushr VP8L_DIMENSION_BITS) and VP8L_DIMENSION_MASK) + 1)
        }
        bytes.matches(WEBP_FORM_END, VP8) && bytes.size >= WEBP_CHUNK_BODY_AT + VP8_BODY_LENGTH &&
            bytes.matches(WEBP_CHUNK_BODY_AT + VP8_START_CODE_AT, VP8_START_CODE) ->
            ImageSize(
                bytes.littleEndianShort(WEBP_CHUNK_BODY_AT + VP8_WIDTH_AT) and VP8_DIMENSION_MASK,
                bytes.littleEndianShort(WEBP_CHUNK_BODY_AT + VP8_WIDTH_AT + 2) and VP8_DIMENSION_MASK,
            )
        else -> null
    }
}

private fun ByteArray.startsWith(prefix: ByteArray): Boolean = size >= prefix.size && matches(0, prefix)

private fun ByteArray.matches(at: Int, expected: ByteArray): Boolean =
    at + expected.size <= size && expected.indices.all { this[at + it] == expected[it] }

private fun ByteArray.bigEndianInt(at: Int): Int =
    (this[at].toInt() and BYTE_MASK shl 24) or (this[at + 1].toInt() and BYTE_MASK shl 16) or
        (this[at + 2].toInt() and BYTE_MASK shl 8) or (this[at + 3].toInt() and BYTE_MASK)

private fun ByteArray.bigEndianShort(at: Int): Int = (this[at].toInt() and BYTE_MASK shl 8) or (this[at + 1].toInt() and BYTE_MASK)

private fun ByteArray.littleEndianShort(at: Int): Int = (this[at + 1].toInt() and BYTE_MASK shl 8) or (this[at].toInt() and BYTE_MASK)

private fun ByteArray.littleEndian24(at: Int): Int = littleEndianShort(at) or (this[at + 2].toInt() and BYTE_MASK shl 16)

private fun ByteArray.littleEndianInt(at: Int): Int = littleEndian24(at) or (this[at + 3].toInt() and BYTE_MASK shl 24)

private fun ascii(text: String): ByteArray = text.encodeToByteArray()

private val PNG_SIGNATURE = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
private val JPEG_SIGNATURE = byteArrayOf(0xFF.toByte(), 0xD8.toByte())
private val GIF87 = ascii("GIF87a")
private val GIF89 = ascii("GIF89a")
private val RIFF = ascii("RIFF")
private val WEBP = ascii("WEBP")
private val IHDR = ascii("IHDR")
private val VP8X = ascii("VP8X")
private val VP8L = ascii("VP8L")
private val VP8 = ascii("VP8 ")
private val VP8_START_CODE = byteArrayOf(0x9D.toByte(), 0x01, 0x2A)

private const val BYTE_MASK = 0xFF
private const val PNG_TYPE_AT = 12
private const val PNG_WIDTH_AT = 16
private const val PNG_HEIGHT_AT = 20
private const val PNG_IHDR_END = 24
private const val GIF_WIDTH_AT = 6
private const val GIF_HEADER_END = 10
private const val JPEG_MARKER_PREFIX = 0xFF
private const val JPEG_SOI = 0xD8
private const val JPEG_EOI = 0xD9
private const val JPEG_SOS = 0xDA
private const val JPEG_TEM = 0x01
private const val JPEG_RST_FIRST = 0xD0
private const val JPEG_RST_LAST = 0xD7
private const val JPEG_SOF_FIRST = 0xC0
private const val JPEG_SOF_LAST = 0xCF
private const val JPEG_DHT = 0xC4
private const val JPEG_JPG = 0xC8
private const val JPEG_DAC = 0xCC
private const val SOF_HEIGHT_AT = 3
private const val SOF_WIDTH_AT = 5
private const val SOF_BODY_LENGTH = 7
private const val WEBP_FORM_START = 8
private const val WEBP_FORM_END = 12
private const val WEBP_CHUNK_BODY_AT = 20
private const val VP8X_BODY_LENGTH = 10
private const val VP8X_WIDTH_AT = 4
private const val VP8X_HEIGHT_AT = 7
private const val VP8L_BODY_LENGTH = 5
private const val VP8L_SIGNATURE = 0x2F
private const val VP8L_DIMENSION_BITS = 14
private const val VP8L_DIMENSION_MASK = (1 shl VP8L_DIMENSION_BITS) - 1
private const val VP8_BODY_LENGTH = 10
private const val VP8_START_CODE_AT = 3
private const val VP8_WIDTH_AT = 6
private const val VP8_DIMENSION_MASK = 0x3FFF
