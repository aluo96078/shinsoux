package dev.shinsou.kmp.content.acquisition

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * docs/architecture/0012, problem 5: a document decoded as its bytes come, in slices of any size, is the document [StrictTextDecoder] makes of
 * the whole array: the same text (a byte-order mark picks UTF-8, UTF-16 or is refused as UTF-32; CR and CRLF are LF, a CR and an LF in two slices
 * too; an encoding named in the markup is not looked at), and the same refusals (a sequence cut short, an invalid one, a NUL, half a surrogate pair).
 */
class StreamedDocumentDecoderTest {
    private fun wholeText(bytes: ByteArray): String? = try {
        StrictTextDecoder.decode(bytes).text
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun streamedText(bytes: ByteArray, sliceSizes: Random?, fixed: Int): String? {
        val out = StringBuilder()
        val decoder = StreamedDocumentDecoder({}) { chars, count -> out.appendRange(chars, 0, count) }
        return try {
            var at = 0
            while (at < bytes.size) {
                val size = (sliceSizes?.nextInt(1, 12) ?: fixed).coerceAtMost(bytes.size - at)
                // The slice sits inside a larger array, so that an offset is exercised too.
                val padded = ByteArray(size + 6)
                bytes.copyInto(padded, 3, at, at + size)
                decoder.feed(padded, 3, size)
                at += size
            }
            decoder.finish()
            out.toString()
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun assertSame(bytes: ByteArray, label: String) {
        val expected = wholeText(bytes)
        listOf(1, 2, 3, 4, 5, 7, 64, 1024).forEach { slice ->
            assertEquals(expected, streamedText(bytes, null, slice), "$label by $slice")
        }
        repeat(5) { assertEquals(expected, streamedText(bytes, Random(it), 0), "$label random $it") }
    }

    private fun utf16(text: String, littleEndian: Boolean, bom: Boolean): ByteArray {
        val out = ArrayList<Byte>()
        if (bom) {
            if (littleEndian) listOf(0xFF, 0xFE) else listOf(0xFE, 0xFF)
        } else {
            emptyList()
        }.forEach { out += it.toByte() }
        for (char in text) {
            val low = (char.code and 0xFF).toByte()
            val high = (char.code shr 8).toByte()
            if (littleEndian) {
                out += low
                out += high
            } else {
                out += high
                out += low
            }
        }
        return out.toByteArray()
    }

    private val samples = listOf(
        "",
        "plain ascii",
        "日本語のテキスト\n二行目",
        "mixed é ü 😀 𠀀 text",
        "line1\r\nline2\rline3\n\nline4\r\r\nend\r",
        "\r\n\r\n",
        "<?xml version=\"1.0\" encoding=\"gbk\"?><html><body><p>x</p></body></html>",
        "<?xml version=\"1.0\" encoding=\"UTF-16\"?>é",
        "﻿with an inner mark",
    )

    @Test
    fun everySampleInEveryEncodingIsDecodedAsItIsWhole() {
        val utf8Bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        samples.forEachIndexed { index, text ->
            val utf8 = text.encodeToByteArray()
            assertSame(utf8, "utf-8 $index")
            assertSame(utf8Bom + utf8, "utf-8 bom $index")
            assertSame(utf16(text, littleEndian = true, bom = true), "utf-16le $index")
            assertSame(utf16(text, littleEndian = false, bom = true), "utf-16be $index")
            assertSame(utf16(text, littleEndian = true, bom = false), "utf-16le without a mark $index")
        }
        assertNotNull(wholeText("x".encodeToByteArray()))
    }

    @Test
    fun theDocumentsThatAreRefusedAreRefusedWhenTheyComeInSlicesToo() {
        val invalid = listOf(
            byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x00, 0x00, 0x41, 0x00, 0x00, 0x00),
            byteArrayOf(0x00, 0x00, 0xFE.toByte(), 0xFF.toByte(), 0x00, 0x00, 0x00, 0x41),
            byteArrayOf(0x41, 0x80.toByte(), 0x42),
            byteArrayOf(0x41, 0xC3.toByte()),
            byteArrayOf(0xE3.toByte(), 0x81.toByte()),
            byteArrayOf(0xF0.toByte(), 0x9F.toByte(), 0x98.toByte()),
            byteArrayOf(0xC0.toByte(), 0x80.toByte()),
            byteArrayOf(0xED.toByte(), 0xA0.toByte(), 0x80.toByte()),
            byteArrayOf(0x41, 0x00, 0x42),
            byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x41),
            byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x00, 0xD8.toByte(), 0x41, 0x00),
            byteArrayOf(0xFE.toByte(), 0xFF.toByte(), 0xDC.toByte(), 0x00),
            byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x00, 0xD8.toByte()),
        )
        invalid.forEachIndexed { index, bytes ->
            assertNull(wholeText(bytes), "the whole document $index is refused")
            assertSame(bytes, "invalid $index")
        }
    }

    @Test
    fun randomBytesAreDecodedOrRefusedAsTheyAreWhole() {
        val random = Random(1125)
        repeat(3_000) { round ->
            val size = random.nextInt(0, 40)
            val bytes = ByteArray(size) {
                when (random.nextInt(5)) {
                    0 -> random.nextInt(0x20, 0x7F).toByte()
                    1 -> (0xC2 + random.nextInt(0x20)).toByte()
                    2 -> (0x80 + random.nextInt(0x40)).toByte()
                    3 -> listOf(0xEF, 0xBB, 0xBF, 0xFF, 0xFE, 0x00, 0x0D, 0x0A).random(random).toByte()
                    else -> random.nextInt(256).toByte()
                }
            }
            assertSame(bytes, "round $round")
        }
    }
}
