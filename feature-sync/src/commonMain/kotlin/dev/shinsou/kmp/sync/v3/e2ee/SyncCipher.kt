package dev.shinsou.kmp.sync.v3.e2ee

import dev.shinsou.kmp.crypto.SodiumPrimitives
import dev.shinsou.kmp.crypto.e2ee.E2ee
import dev.shinsou.kmp.crypto.e2ee.FieldAd
import dev.shinsou.kmp.sync.v3.SyncWireJson
import dev.shinsou.kmp.sync.v3.WireWork
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** 解開一筆記錄後的欄位：明文欄位，以及解不開而捨棄的欄位名稱。 */
internal class OpenedFields(val fields: Map<String, JsonElement>, val corrupt: List<String>)

/** `ident` 欄位的明文（e2ee.md §4.1）。 */
@Serializable
internal data class Ident(
    val v: Int = 1,
    val key: String,
    val work: WireWork? = null,
    val unitRemoteId: String? = null,
)

/**
 * 一個 epoch 的欄位加解密與記錄鍵盲化，由 AMK 衍生（e2ee.md §1、§3、§4）。
 * 持有的子金鑰在 [close] 時清除；AMK 本身由 [E2eeKeyStore] 與呼叫端管理。
 */
internal class SyncCipher(
    amk: ByteArray,
    val userId: String,
    val epoch: Long,
    val mode: E2eeMode,
) {
    private val amkCopy = amk.copyOf()
    private val kField = E2ee.fieldKey(amk)
    private val kIndex = E2ee.indexKey(amk)

    val blinded: Boolean get() = mode == E2eeMode.Blinded

    /** 給裝置轉移用；呼叫端用完不得保留。 */
    fun amkBytes(): ByteArray = amkCopy.copyOf()

    /** 線上實際送出的記錄鍵：盲化模式下是盲化鍵，否則是標準鍵。 */
    fun wireKey(kind: String, standardKey: String): String =
        if (blinded) E2ee.blindKey(kIndex, kind, standardKey) else standardKey

    /** 把欄位值全部加密成信封字串（`deleted` 與 `cleared` 暫存器不在其中）。 */
    fun sealFields(
        kind: String,
        wireKey: String,
        fields: Map<String, JsonElement>,
        clocks: Map<String, String>,
    ): Map<String, JsonElement> = fields.mapValues { (name, value) ->
        val clock = clocks.getValue(name)
        JsonPrimitive(E2ee.sealField(kField, epoch, FieldAd(userId, kind, wireKey, name, clock), value.toString()))
    }

    /** 解開欄位；解不開（非字串、epoch 不符、tag 錯、不是合法 JSON）的欄位只捨棄該欄位。 */
    fun openFields(kind: String, wireKey: String, fields: JsonObject, clocks: Map<String, String>): OpenedFields {
        val opened = LinkedHashMap<String, JsonElement>()
        val corrupt = ArrayList<String>()
        for ((name, value) in fields) {
            val clock = clocks[name]
            val envelope = (value as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            val plain = if (clock == null || envelope == null) {
                null
            } else {
                E2ee.openField(kField, epoch, FieldAd(userId, kind, wireKey, name, clock), envelope)
            }
            val element = plain?.let { runCatching { SyncWireJson.parseToJsonElement(it) }.getOrNull() }
            if (element == null) corrupt += name else opened[name] = element
        }
        return OpenedFields(opened, corrupt)
    }

    /** 盲化記錄的 `ident` 欄位值。 */
    fun sealIdent(kind: String, wireKey: String, ident: Ident, clock: String): String {
        val json = SyncWireJson.encodeToString(Ident.serializer(), ident)
        return E2ee.sealField(kField, epoch, FieldAd(userId, kind, wireKey, IDENT_FIELD, clock), json)
    }

    /** 解開 `ident`；解不開、版本不是 1，或標準鍵與線上鍵對不上都回傳 null。 */
    fun openIdent(kind: String, wireKey: String, envelope: String, clock: String): Ident? {
        val plain = E2ee.openField(kField, epoch, FieldAd(userId, kind, wireKey, IDENT_FIELD, clock), envelope)
        val ident = plain?.let { runCatching { SyncWireJson.decodeFromString(Ident.serializer(), it) }.getOrNull() }
        return ident?.takeIf { it.v == 1 && wireKey(kind, it.key) == wireKey }
    }

    fun close() {
        SodiumPrimitives.destroy(kField)
        SodiumPrimitives.destroy(kIndex)
        SodiumPrimitives.destroy(amkCopy)
    }

    companion object {
        const val IDENT_FIELD: String = "ident"
    }
}
