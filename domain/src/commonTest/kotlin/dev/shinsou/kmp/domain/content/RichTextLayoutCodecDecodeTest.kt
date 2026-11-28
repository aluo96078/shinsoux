package dev.shinsou.kmp.domain.content

import kotlin.test.Test
import kotlin.test.assertIs

class RichTextLayoutCodecDecodeTest {
    @Test
    fun bytesThatAreNotUtf8AreAnInvalidLayoutNotAnException() {
        listOf(
            byteArrayOf(0xC3.toByte(), 0x28),
            byteArrayOf('{'.code.toByte(), 0xFF.toByte(), 0xFE.toByte(), '}'.code.toByte()),
            byteArrayOf(0xE2.toByte(), 0x82.toByte()),
        ).forEach { bytes -> assertIs<RichLayoutDecoding.Invalid>(RichTextLayoutCodec.decode(bytes)) }
    }
}
