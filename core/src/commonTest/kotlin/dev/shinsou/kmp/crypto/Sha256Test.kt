package dev.shinsou.kmp.crypto

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class Sha256Test {
    @Test
    fun matchesKnownAnswers() {
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", Sha256.hex(ByteArray(0)))
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            Sha256.hex("abc".encodeToByteArray()),
        )
        assertEquals(
            "248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1",
            Sha256.hex("abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq".encodeToByteArray()),
        )
    }

    @Test
    fun incrementalDigestEqualsOneShotAcrossPaddingBoundaries() {
        for (size in listOf(0, 1, 55, 56, 57, 63, 64, 65, 119, 120, 127, 128, 129, 1000)) {
            val input = ByteArray(size) { (it * 31 + 7).toByte() }
            val expected = Sha256.digest(input)
            for (piece in listOf(1, 3, 63, 64, 65, 500)) {
                val incremental = Sha256.Incremental()
                var at = 0
                while (at < size) {
                    val take = minOf(piece, size - at)
                    incremental.update(input, at, take)
                    at += take
                }
                assertContentEquals(expected, incremental.finish(), "size $size piece $piece")
            }
        }
    }

    @Test
    fun theDigestOfThePlatformEqualsTheOneInPlainKotlin() {
        // Sizes over the padding boundaries, a few blocks, and a few hundred KB, fed in pieces of every awkward size.
        for (size in listOf(0, 1, 55, 56, 63, 64, 65, 127, 128, 1000, 4096, 300_000)) {
            val input = ByteArray(size) { (it * 131 + it / 7).toByte() }
            val portable = Sha256.Portable().also { it.update(input) }.finish()
            assertContentEquals(portable, Sha256.digest(input), "size $size")
            for (piece in listOf(1, 61, 64, 65, 8192)) {
                val platform = Sha256.Incremental()
                val plain = Sha256.Portable()
                var at = 0
                while (at < size) {
                    val take = minOf(piece, size - at)
                    platform.update(input, at, take)
                    plain.update(input, at, take)
                    at += take
                }
                assertContentEquals(plain.finish(), platform.finish(), "size $size piece $piece")
            }
        }
    }
}
