package dev.shinsou.kmp.app

/**
 * Passkey 瀏覽器交接導回 App 的連結（`shinsou://auth/callback?code=…&state=…`）的驗證，
 * 不依賴 Android：Activity 先用它完整驗證，通過才把畫面交給主畫面（ADR-0015 §6.6）。
 *
 * 只接受 `shinsou://auth/callback` 的階層式網址（`shinsou:auth/callback` 這類 opaque 形式、
 * 多一段路徑、userinfo、埠號都拒絕），且 `state` 必須等於進行中請求的 state。
 */
internal object PasskeyCallbackLink {
    private const val PREFIX = "shinsou://auth/callback"

    /** 驗證通過的回呼內容。 */
    internal sealed interface Parsed {
        data class Code(val code: String) : Parsed
        data object Cancelled : Parsed
        data object NoCode : Parsed
    }

    /** 無效（scheme/host/path 不符、非階層式、壞的 percent-encoding、state 不符、沒有進行中的請求）回傳 null。 */
    fun parse(uri: String?, expectedState: String?): Parsed? {
        val params = uri?.takeIf { expectedState != null }?.let(::queryOf)?.let(::decode)
        if (params == null || params["state"] != expectedState) return null
        val code = params["code"]
        return when {
            code != null -> Parsed.Code(code)
            params["error"] != null -> Parsed.Cancelled
            else -> Parsed.NoCode
        }
    }

    /** `shinsou://auth/callback` 之後的查詢字串；前綴不符、或 path 之後不是結尾／`?`／`#`（`/callbackx`、`/callback/`）回傳 null。 */
    private fun queryOf(uri: String): String? {
        if (!uri.startsWith(PREFIX)) return null
        val rest = uri.substring(PREFIX.length)
        return when {
            rest.isEmpty() || rest[0] == '#' -> ""
            rest[0] == '?' -> rest.substring(1).substringBefore('#')
            else -> null
        }
    }

    private fun decode(query: String): Map<String, String>? {
        val out = HashMap<String, String>()
        for (pair in query.split('&')) {
            val index = pair.indexOf('=')
            if (index <= 0) continue
            val key = percentDecode(pair.substring(0, index))
            val value = percentDecode(pair.substring(index + 1))
            // 同名參數重複：不知道該信哪一個，直接視為無效。
            if (key == null || value == null || out.put(key, value) != null) return null
        }
        return out
    }

    /** `application/x-www-form-urlencoded` 解碼（`+` 是空白）；`%` 後不是兩位十六進位或結果不是合法 UTF-8 回傳 null。 */
    private fun percentDecode(text: String): String? {
        var bytes = ByteArray(0)
        var i = 0
        while (i < text.length) {
            when (text[i]) {
                '%' -> {
                    val hi = text.getOrNull(i + 1)?.digitToIntOrNull(HEX)
                    val lo = text.getOrNull(i + 2)?.digitToIntOrNull(HEX)
                    if (hi == null || lo == null) return null
                    bytes += (hi * HEX + lo).toByte()
                    i += 3
                }
                '+' -> { bytes += ' '.code.toByte(); i++ }
                else -> {
                    // 一整段字面字元一起編碼，補充平面字元（代理對）才不會被拆開。
                    var end = i
                    while (end < text.length && text[end] != '%' && text[end] != '+') end++
                    bytes += text.substring(i, end).encodeToByteArray()
                    i = end
                }
            }
        }
        return runCatching { bytes.decodeToString(throwOnInvalidSequence = true) }.getOrNull()
    }

    private const val HEX = 16
}
