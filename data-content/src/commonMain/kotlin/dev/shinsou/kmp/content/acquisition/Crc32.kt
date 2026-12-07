package dev.shinsou.kmp.content.acquisition

/** An incremental CRC-32 (the ZIP and PNG polynomial, reflected): [update] with any slicing, then read [value]. */
internal class Crc32 {
    private var state: Int = -1

    /** The CRC-32 of the bytes given so far, as an unsigned 32-bit value. */
    val value: Long get() = (state.inv().toLong()) and MASK

    fun update(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset) {
        require(offset >= 0 && length >= 0 && length <= bytes.size - offset) { "CRC-32 range is invalid" }
        var crc = state
        val table = TABLE
        var index = offset
        val end = offset + length
        while (index < end) {
            crc = table[(crc xor bytes[index].toInt()) and 0xff] xor (crc ushr 8)
            index++
        }
        state = crc
    }

    private companion object {
        const val MASK: Long = 0xffffffffL
        val TABLE: IntArray = IntArray(256) { index ->
            var value = index
            repeat(8) { value = if ((value and 1) != 0) (value ushr 1) xor -306674912 else value ushr 1 }
            value
        }
    }
}
