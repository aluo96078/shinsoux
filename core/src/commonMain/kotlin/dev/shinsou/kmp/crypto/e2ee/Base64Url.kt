package dev.shinsou.kmp.crypto.e2ee

/**
 * base64url，不補 `=`（RFC 4648 §5；docs/spec/e2ee.md §0）。
 * 解碼為嚴格模式：拒絕補位、非字母表字元，以及尾端非零的多餘位元（非 canonical）。
 */
public object Base64Url {
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
    private val reverse = IntArray(128) { -1 }.also { table ->
        ALPHABET.forEachIndexed { index, char -> table[char.code] = index }
    }

    public fun encode(data: ByteArray): String {
        val out = StringBuilder((data.size * 4 + 2) / 3)
        var index = 0
        while (index + 3 <= data.size) {
            val n = (data[index].toInt() and 0xFF shl 16) or
                (data[index + 1].toInt() and 0xFF shl 8) or (data[index + 2].toInt() and 0xFF)
            out.append(ALPHABET[n shr 18 and 63]).append(ALPHABET[n shr 12 and 63])
                .append(ALPHABET[n shr 6 and 63]).append(ALPHABET[n and 63])
            index += 3
        }
        when (data.size - index) {
            1 -> {
                val n = data[index].toInt() and 0xFF shl 16
                out.append(ALPHABET[n shr 18 and 63]).append(ALPHABET[n shr 12 and 63])
            }
            2 -> {
                val n = (data[index].toInt() and 0xFF shl 16) or (data[index + 1].toInt() and 0xFF shl 8)
                out.append(ALPHABET[n shr 18 and 63]).append(ALPHABET[n shr 12 and 63]).append(ALPHABET[n shr 6 and 63])
            }
        }
        return out.toString()
    }

    /** [data] 的編碼長度（字元數）。 */
    internal fun encodedLength(data: ByteArray): Int = (data.size * 4 + 2) / 3

    /** [encode] 的 ASCII 位元組版本，直接寫進 [out]（從 [offset] 起）：秘密值不經過無法清除的 `String`。 */
    internal fun encodeInto(data: ByteArray, out: ByteArray, offset: Int) {
        var acc = 0
        var bits = 0
        var o = offset
        for (byte in data) {
            acc = (acc shl 8) or (byte.toInt() and 0xFF)
            bits += 8
            while (bits >= 6) {
                bits -= 6
                out[o++] = ALPHABET[acc shr bits and 63].code.toByte()
            }
            acc = acc and ((1 shl bits) - 1)
        }
        if (bits > 0) out[o] = ALPHABET[acc shl (6 - bits) and 63].code.toByte()
    }

    /** [decode] 讀 [ascii] 的 `[from, to)`：不建立 `String` 或其他中介副本，規則相同（無效回傳 null，此時已清掉部分結果）。 */
    internal fun decodeAscii(ascii: ByteArray, from: Int, to: Int): ByteArray? {
        val length = to - from
        if (length % 4 == 1) return null
        val out = ByteArray(length * 6 / 8)
        var acc = 0
        var bits = 0
        var o = 0
        var valid = true
        for (i in from until to) {
            val code = ascii[i].toInt()
            val v = if (code >= 0 && code < reverse.size) reverse[code] else -1
            valid = valid && v >= 0
            acc = (acc shl 6) or (v and 63)
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out[o++] = (acc shr bits and 0xFF).toByte()
                acc = acc and ((1 shl bits) - 1)
            }
        }
        val canonical = valid && acc == 0
        if (!canonical) out.fill(0)
        return out.takeIf { canonical }
    }

    /** 無效輸入回傳 null。 */
    public fun decode(text: String): ByteArray? {
        val values = if (text.length % 4 == 1) null else sextets(text)
        return values?.let(::pack)
    }

    /** 每個字元對應的 6 位元值；有不在字母表內的字元回傳 null。 */
    private fun sextets(text: String): IntArray? {
        val values = IntArray(text.length)
        for (i in text.indices) {
            val code = text[i].code
            val v = if (code < reverse.size) reverse[code] else -1
            if (v < 0) return null
            values[i] = v
        }
        return values
    }

    /** 6 位元一組併回位元組；剩餘位元必須為 0，確保編碼唯一。 */
    private fun pack(values: IntArray): ByteArray? {
        val out = ByteArray(values.size * 6 / 8)
        var acc = 0
        var bits = 0
        var o = 0
        for (v in values) {
            acc = (acc shl 6) or v
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out[o++] = (acc shr bits and 0xFF).toByte()
                acc = acc and ((1 shl bits) - 1)
            }
        }
        return if (acc == 0) out else null
    }
}
