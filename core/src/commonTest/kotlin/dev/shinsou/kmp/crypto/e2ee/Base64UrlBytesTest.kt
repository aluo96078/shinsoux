package dev.shinsou.kmp.crypto.e2ee

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The byte forms of the codec (used so a key never becomes a `String`) say the same as the string forms. */
class Base64UrlBytesTest {
    @Test
    fun encodingIntoBytesMatchesTheStringForm() {
        for (size in 0..70) {
            val data = ByteArray(size) { (it * 37 - 90).toByte() }
            val expected = Base64Url.encode(data)
            val out = ByteArray(3 + Base64Url.encodedLength(data))
            Base64Url.encodeInto(data, out, 3)
            assertEquals(expected, out.decodeToString(3, out.size), "size $size")
            assertContentEquals(data, Base64Url.decodeAscii(out, 3, out.size), "size $size")
        }
    }

    @Test
    fun whatTheStringFormRefusesTheByteFormRefuses() {
        for (bad in listOf("A", "AAAAA", "AA=", "AB", "A|AA", "AAB", "Aé", "AAAA|")) {
            val bytes = bad.encodeToByteArray()
            assertEquals(Base64Url.decode(bad) == null, Base64Url.decodeAscii(bytes, 0, bytes.size) == null, bad)
        }
        assertNull(Base64Url.decodeAscii("AB".encodeToByteArray(), 0, 2), "non-canonical tail")
    }
}
