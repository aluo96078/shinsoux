package dev.shinsou.kmp.sync.v3.e2ee

import dev.shinsou.kmp.sync.v3.SyncWireJson
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * 紀錄大小的上限。數值來自伺服器規格 `docs/spec/e2ee.md`（第三輪：K1）；集中在這一處，其他程式都引用這裡。
 * 規格改了數值只需要改這裡。
 *
 * 伺服器才是權威（e2ee.md §4.2）：這裡只用在一般 push 之前，為了提早把過大的紀錄停放起來而不送出，所以估計偏保守
 * （伺服器的 Go 序列化會把 `<`、`>`、`&`、U+2028、U+2029 跳脫成 6 個位元組，這裡一律照 6 算）。
 * 切換加密設定的轉換**不**預檢：暫存上傳逐筆由伺服器驗證並回 `rejected:too_large`（ADR-0015 §11.2 問題 5）。
 * 只有 `ident` 明文的上限（[MAX_IDENT_PLAINTEXT_BYTES]）是用戶端的義務，轉換也會檢查它。
 */
internal object E2eeLimits {
    /** 加密帳號：一筆紀錄的 `fields`（含盲化的 `ident` 信封）編碼成 JSON 後的位元組上限。 */
    const val MAX_ENCRYPTED_FIELDS_BYTES: Int = 131_072

    /** 欄數上限，不計入 `ident`。加密與明文都適用。 */
    const val MAX_FIELDS: Int = 64

    /** 盲化 `ident` 的明文（緊湊 JSON、UTF-8、含跳脫）位元組上限。 */
    const val MAX_IDENT_PLAINTEXT_BYTES: Int = 49_152

    /** 明文帳號（關閉加密時回填的內容）：一筆紀錄 `fields` 的位元組上限。 */
    const val MAX_PLAINTEXT_FIELDS_BYTES: Int = 16_384

    /** JSON 的位元組數，保守估計：Go 會跳脫的字元（`<`、`>`、`&`、U+2028、U+2029）每個多算 5 個位元組（6 − 其 UTF-8 長度的最小值 1）。 */
    fun jsonBytes(fields: Map<String, JsonElement>): Int {
        val text = SyncWireJson.encodeToString(JsonObject.serializer(), JsonObject(fields))
        return text.encodeToByteArray().size + text.count { it == '<' || it == '>' || it == '&' } * ESCAPE_EXTRA +
            text.count { it == LINE_SEPARATOR || it == PARAGRAPH_SEPARATOR } * SEPARATOR_ESCAPE_EXTRA
    }

    private const val ESCAPE_EXTRA: Int = 5
    private const val SEPARATOR_ESCAPE_EXTRA: Int = 3 // U+2028 and U+2029 are 3 bytes in UTF-8, 6 once escaped
    private const val LINE_SEPARATOR: Char = '\u2028'
    private const val PARAGRAPH_SEPARATOR: Char = '\u2029'

    /**
     * 要上傳的一筆紀錄是否超過伺服器上限。[encrypted] 為 true 時 [fields] 是密文（含 `ident` 信封）、[identPlainBytes] 是
     * ident 明文的位元組數（非盲化為 0）；為 false 時 [fields] 是明文。
     */
    fun exceeds(fields: Map<String, JsonElement>, encrypted: Boolean, identPlainBytes: Int = 0): Boolean {
        val count = fields.keys.count { it != "ident" }
        val limit = if (encrypted) MAX_ENCRYPTED_FIELDS_BYTES else MAX_PLAINTEXT_FIELDS_BYTES
        return count > MAX_FIELDS || identPlainBytes > MAX_IDENT_PLAINTEXT_BYTES || jsonBytes(fields) > limit
    }
}
