package dev.shinsou.kmp.crypto.e2ee

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Keyring 文件（spec §5）。伺服器視為不透明 JSON。 */
@Serializable
public data class Keyring(
    val v: Int = 1,
    val epoch: Long,
    val mode: String,
    val check: String,
    val wraps: List<KeyringWrap>,
) {
    public fun toJson(): String = KeyringJson.encodeToString(serializer(), this)

    public companion object {
        /**
         * 解析 keyring。KDF 參數超出規格範圍（或缺少）的 passphrase wrap 在這裡就丟棄：惡意 keyring
         * 不能靠極大的 `m`／`t` 讓 App 耗盡記憶體或時間；其餘 wrap 與整份 keyring 照常解析。
         */
        public fun fromJson(text: String): Keyring {
            val parsed = KeyringJson.decodeFromString(serializer(), text)
            return parsed.copy(wraps = parsed.wraps.filter { it.type != KeyringWrap.TYPE_PASSPHRASE || it.kdf?.isValid() == true })
        }
    }
}

@Serializable
public data class KeyringWrap(
    val type: String,
    val id: String,
    val nonce: String,
    val ct: String,
    val createdAt: String,
    val kdf: KeyringKdf? = null,
    val label: String? = null,
) {
    public companion object {
        public const val TYPE_PASSPHRASE: String = "passphrase"
    }
}

@Serializable
public data class KeyringKdf(
    val alg: String = ALG_ARGON2ID13,
    val t: Long,
    val m: Long,
    val p: Int = 1,
    val salt: String,
) {
    /**
     * 參數是否在規格（e2ee.md §5.2）範圍內：`argon2id13`、t 2..10、m 65536..1048576 KiB、p = 1、
     * salt 解碼後 16 bytes。
     */
    public fun isValid(): Boolean =
        alg == ALG_ARGON2ID13 && p == 1 && t in MIN_T..MAX_T && m in MIN_M_KIB..MAX_M_KIB &&
            Base64Url.decode(salt)?.size == SALT_BYTES

    public companion object {
        public const val ALG_ARGON2ID13: String = "argon2id13"
        public const val MIN_T: Long = 2
        public const val MAX_T: Long = 10
        public const val MIN_M_KIB: Long = 65_536
        public const val MAX_M_KIB: Long = 1_048_576
        public const val SALT_BYTES: Int = 16
    }
}

private val KeyringJson = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    encodeDefaults = true
}
