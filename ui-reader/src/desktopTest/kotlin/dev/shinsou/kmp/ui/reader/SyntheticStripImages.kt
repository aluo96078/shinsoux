package dev.shinsou.kmp.ui.reader

import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam

/** The colour of band [band] of a synthetic strip: 256-row bands, each its own flat colour, so a tile's place in the picture can be read back from its pixels. */
internal fun stripBandColor(band: Int): Int = 0xFF000000.toInt() or (((band * 53) and 0xFF) shl 16) or (((band * 97 + 40) and 0xFF) shl 8) or ((band * 31 + 90) and 0xFF)

/** The band of a row of a tall strip, or of a column of a wide one. */
internal const val STRIP_BAND = 256

/**
 * A PNG of [width] by [height] pixels made row by row (never a whole bitmap in memory, so 1440 by 60,000 costs little):
 * the colour of each pixel is [stripBandColor] of its band along the long axis.
 */
internal fun syntheticStripPng(width: Int, height: Int): ByteArray {
    val out = ByteArrayOutputStream()
    out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
    fun int(value: Int) = byteArrayOf((value ushr 24).toByte(), (value ushr 16).toByte(), (value ushr 8).toByte(), value.toByte())
    fun chunk(type: String, data: ByteArray) {
        out.write(int(data.size))
        val body = type.encodeToByteArray() + data
        out.write(body)
        out.write(int(CRC32().apply { update(body) }.value.toInt()))
    }
    chunk("IHDR", int(width) + int(height) + byteArrayOf(8, 2, 0, 0, 0))
    val raw = ByteArrayOutputStream()
    DeflaterOutputStream(raw, Deflater(Deflater.BEST_SPEED)).use { deflated ->
        val tall = height >= width
        val row = ByteArray(1 + width * 3)
        for (y in 0 until height) {
            if (tall || y == 0) {
                for (x in 0 until width) {
                    val color = stripBandColor(if (tall) y / STRIP_BAND else x / STRIP_BAND)
                    row[1 + x * 3] = (color shr 16).toByte()
                    row[2 + x * 3] = (color shr 8).toByte()
                    row[3 + x * 3] = color.toByte()
                }
            }
            deflated.write(row)
        }
    }
    chunk("IDAT", raw.toByteArray())
    chunk("IEND", ByteArray(0))
    return out.toByteArray()
}

/** A JPEG (grey when [grey], which a 1440 by 60,000 one can afford) of the same bands; bands are in luminance for grey. */
internal fun syntheticStripJpeg(width: Int, height: Int, grey: Boolean = false): ByteArray {
    val image = BufferedImage(width, height, if (grey) BufferedImage.TYPE_BYTE_GRAY else BufferedImage.TYPE_3BYTE_BGR)
    val tall = height >= width
    val rows = IntArray(width)
    for (y in 0 until height) {
        for (x in 0 until width) rows[x] = stripBandColor(if (tall) y / STRIP_BAND else x / STRIP_BAND)
        image.setRGB(0, y, width, 1, rows, 0, width)
        if (!tall) break
    }
    if (!tall) for (y in 1 until height) image.setRGB(0, y, width, 1, rows, 0, width)
    val writer = ImageIO.getImageWritersByFormatName("jpeg").next()
    val out = ByteArrayOutputStream()
    ImageIO.createImageOutputStream(out).use { stream ->
        writer.output = stream
        val params = writer.defaultWriteParam.apply {
            compressionMode = ImageWriteParam.MODE_EXPLICIT
            compressionQuality = 0.9f
        }
        writer.write(null, IIOImage(image, null, null), params)
    }
    writer.dispose()
    return out.toByteArray()
}
