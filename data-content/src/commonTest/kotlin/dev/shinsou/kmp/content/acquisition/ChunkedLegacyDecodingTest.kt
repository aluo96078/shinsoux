package dev.shinsou.kmp.content.acquisition

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The legacy Chinese decoders of a platform, fed a chunk at a time, give what the whole byte array
 * gives: the same text, or both refuse it. On the JVM that is a `CharsetDecoder`; on iOS it is the
 * boundary scanner and `NSString` decoding each piece, which only these tests (run on the
 * simulator) can vouch for.
 */
class ChunkedLegacyDecodingTest {
    private val encodings = listOf(SourceTextEncoding.GB18030, SourceTextEncoding.BIG5)
    private val chunkSizes = listOf(1, 2, 3, 4, 5, 6, 7, 11, 64, 4096)

    private fun whole(bytes: ByteArray, encoding: SourceTextEncoding): String? = platformDecodeLegacyText(bytes, encoding)

    private fun chunked(decoder: TextChunkDecoder, bytes: ByteArray, chunk: Int): String? {
        val out = StringBuilder()
        var position = 0
        while (position < bytes.size) {
            val count = minOf(chunk, bytes.size - position)
            if (!decoder.feed(bytes, position, count, position + count >= bytes.size, out)) return null
            position += count
        }
        return out.toString()
    }

    private fun decoders(encoding: SourceTextEncoding): List<Pair<String, () -> TextChunkDecoder>> = listOf(
        "platform" to { assertNotNull(createLegacyChunkDecoder(encoding)) },
        "scanning" to { ScanningLegacyChunkDecoder(encoding) },
    )

    private fun assertChunkedEqualsWhole(bytes: ByteArray, encoding: SourceTextEncoding, label: String) {
        val expected = whole(bytes, encoding)
        for ((name, make) in decoders(encoding)) {
            for (chunk in chunkSizes) {
                assertEquals(expected, chunked(make(), bytes, chunk), "$label / ${encoding.canonicalName} / $name / chunk $chunk")
            }
        }
    }

    @Test
    fun validTextsDecodeTheSameInAnyChunking() {
        assertChunkedEqualsWhole(LargeTextCorpus.gb18030Lines(120), SourceTextEncoding.GB18030, "gb18030 corpus")
        assertChunkedEqualsWhole(LargeTextCorpus.big5Lines(120), SourceTextEncoding.BIG5, "big5 corpus")
        for (encoding in encodings) {
            assertChunkedEqualsWhole(LargeTextCorpus.ascii("plain ascii\r\n"), encoding, "ascii")
        }
    }

    @Test
    fun theCorpusIsValidWhereItShouldBeSoTheComparisonsAreNotBothNull() {
        assertNotNull(whole(LargeTextCorpus.gb18030Lines(40), SourceTextEncoding.GB18030))
        assertNotNull(whole(LargeTextCorpus.big5Lines(40), SourceTextEncoding.BIG5))
        assertNotNull(whole(LargeTextCorpus.gbSupplementary(5) + LargeTextCorpus.ascii("a"), SourceTextEncoding.GB18030))
    }

    @Test
    fun aFourByteCharacterCutAnywhereDecodesWhole() {
        val bytes = LargeTextCorpus.ascii("a") + LargeTextCorpus.gbSupplementary(1234) + LargeTextCorpus.gbChar(5) + LargeTextCorpus.ascii("b")
        assertChunkedEqualsWhole(bytes, SourceTextEncoding.GB18030, "four-byte")
    }

    @Test
    fun everyByteInEveryPositionOfAPairIsTreatedAlike() {
        for (encoding in encodings) {
            for (lead in 0x80..0xff) {
                assertChunkedEqualsWhole(byteArrayOf(lead.toByte()), encoding, "lone lead ${lead.toString(16)}")
                for (trail in listOf(0x00, 0x30, 0x39, 0x3a, 0x40, 0x7e, 0x7f, 0x80, 0xa1, 0xfe, 0xff)) {
                    assertChunkedEqualsWhole(
                        byteArrayOf(0x41, lead.toByte(), trail.toByte(), 0x42, 0x0a),
                        encoding,
                        "pair ${lead.toString(16)} ${trail.toString(16)}",
                    )
                }
            }
        }
    }

    @Test
    fun randomStructuredBytesAgreeWithTheWholeDecoding() {
        var state = 12345L
        fun next(bound: Int): Int {
            state = state * 6364136223846793005L + 1442695040888963407L
            return ((state ushr 33) % bound).toInt()
        }
        for (encoding in encodings) {
            repeat(300) { sample ->
                val length = 1 + next(40)
                val bytes = ByteArray(length) {
                    when (next(10)) {
                        in 0..3 -> (0x20 + next(0x5f)).toByte()
                        in 4..7 -> (0x81 + next(0x7e)).toByte()
                        8 -> (0x30 + next(10)).toByte()
                        else -> (0x40 + next(0xbf)).toByte()
                    }
                }
                assertChunkedEqualsWhole(bytes, encoding, "random $sample")
            }
        }
    }

    @Test
    fun anUnfinishedCharacterAtTheEndOfTheFileIsInvalid() {
        for (encoding in encodings) {
            val bytes = LargeTextCorpus.ascii("ab") + byteArrayOf(0xb0.toByte())
            assertNull(whole(bytes, encoding), "whole")
            for ((name, make) in decoders(encoding)) {
                assertNull(chunked(make(), bytes, 2), "$name ${encoding.canonicalName}")
            }
        }
    }

    @Test
    fun theUtf8AndUtf16DecodersDecodeTheSameInAnyChunking() {
        val text = LargeTextCorpus.hanText(80)
        val utf8 = text.encodeToByteArray()
        val utf16 = LargeTextCorpus.utf16(text, littleEndian = true, withByteOrderMark = false)
        for (chunk in chunkSizes) {
            assertEquals(text, chunked(Utf8ChunkDecoder(), utf8, chunk), "utf-8 chunk $chunk")
            assertEquals(text, chunked(Utf16ChunkDecoder(littleEndian = true), utf16, chunk), "utf-16 chunk $chunk")
        }
        val broken = (text + "的").encodeToByteArray().let { it.copyOf(it.size - 1) }
        for (chunk in chunkSizes) {
            val decoder = Utf8ChunkDecoder()
            assertNull(chunked(decoder, broken, chunk), "truncated utf-8 chunk $chunk")
            assertTrue(decoder.failure != null)
        }
    }
}
