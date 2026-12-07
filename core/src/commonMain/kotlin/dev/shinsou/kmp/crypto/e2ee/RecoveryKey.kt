package dev.shinsou.kmp.crypto.e2ee

import dev.shinsou.kmp.crypto.SodiumPrimitives

/** 復原金鑰的顯示與解析（spec §6）：32 bytes + 2 bytes 檢查碼 -> Crockford Base32，55 字元，11 組。 */
public object RecoveryKey {
    private const val ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
    private const val KEY_BYTES = 32
    private const val CHECKSUM_BYTES = 2
    private const val CHARS = 55
    private const val GROUP = 5

    public fun generate(): ByteArray = SodiumPrimitives.randomBytes(KEY_BYTES)

    /** 顯示用字串：`XXXXX-XXXXX-…`。 */
    public fun encode(rk: ByteArray): String {
        require(rk.size == KEY_BYTES) { "Recovery key must be 32 bytes" }
        val check = checksum(rk)
        val data = rk + check
        try {
            val out = StringBuilder()
            var acc = 0
            var bits = 0
            for (b in data) {
                acc = (acc shl 8) or (b.toInt() and 0xFF)
                bits += 8
                while (bits >= 5) {
                    bits -= 5
                    out.append(ALPHABET[acc shr bits and 31])
                }
                acc = acc and ((1 shl bits) - 1)
            }
            if (bits > 0) out.append(ALPHABET[(acc shl (5 - bits)) and 31])
            return out.chunked(GROUP).joinToString("-")
        } finally {
            // 工作用的中間緩衝（含金鑰副本）離開前清零；呼叫端傳入的 rk 不動。
            data.fill(0)
            check.fill(0)
        }
    }

    /** 解析使用者輸入；格式錯誤或檢查碼不符回傳 null（呼叫端提示「可能抄錯了」）。 */
    public fun parse(text: String): ByteArray? {
        // 先檢查原始輸入：只允許 ASCII 英數、空白與 `-`。不能先轉大寫再檢查，否則全形字、
        // 土耳其 ı、Kelvin sign（K）這類轉換後變成 ASCII 的字元會被誤收（spec §6：任何非 ASCII 都拒絕）。
        val data = text.takeIf { it.all(::isAllowedInput) }?.let { decodeBase32(normalize(it)) } ?: return null
        val rk = data.copyOfRange(0, KEY_BYTES)
        val given = data.copyOfRange(KEY_BYTES, data.size)
        var expected: ByteArray? = null
        try {
            expected = checksum(rk)
            val ok = SodiumPrimitives.constantTimeEquals(given, expected)
            return if (ok) rk else null.also { rk.fill(0) }
        } finally {
            // 解碼的中間緩衝一律清零；回傳給呼叫端的 rk 是獨立副本，不受影響。
            data.fill(0)
            given.fill(0)
            expected?.fill(0)
        }
    }

    private fun isAllowedInput(c: Char): Boolean =
        c in '0'..'9' || c in 'A'..'Z' || c in 'a'..'z' || c == '-' || c == ' ' || c == '\t' || c == '\n' || c == '\r'

    /** 去掉空白與連字號、轉大寫，並把容易看錯的字母（O、I、L）換成 Crockford 的對應數字。 */
    private fun normalize(text: String): String = buildString {
        for (c in text) {
            if (c.isWhitespace() || c == '-') continue
            append(
                when (val u = c.uppercaseChar()) {
                    'O' -> '0'
                    'I', 'L' -> '1'
                    else -> u
                },
            )
        }
    }

    private fun decodeBase32(chars: String): ByteArray? {
        val values = chars.map { ALPHABET.indexOf(it) }
        return if (chars.length == CHARS && values.none { it < 0 }) packBits(values) else null
    }

    /** 5 位元一組併回位元組；尾端補位必須為 0，確保編碼唯一。 */
    private fun packBits(values: List<Int>): ByteArray? {
        val data = ByteArray(KEY_BYTES + CHECKSUM_BYTES)
        var acc = 0
        var bits = 0
        var o = 0
        for (v in values) {
            acc = (acc shl 5) or v
            bits += 5
            if (bits >= 8) {
                bits -= 8
                data[o++] = (acc shr bits and 0xFF).toByte()
                acc = acc and ((1 shl bits) - 1)
            }
        }
        if (acc == 0) return data
        // 補位非 0：陣列已含部分金鑰位元，清零後才回傳失敗，不留殘值。
        data.fill(0)
        return null
    }

    private fun checksum(rk: ByteArray): ByteArray {
        val input = "shx-rk/v1|${Base64Url.encode(rk)}".encodeToByteArray()
        val hash = SodiumPrimitives.genericHash(null, input)
        try {
            return hash.copyOfRange(0, CHECKSUM_BYTES)
        } finally {
            input.fill(0)
            hash.fill(0)
        }
    }
}
