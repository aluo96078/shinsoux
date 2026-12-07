package dev.shinsou.kmp.crypto.e2ee

import dev.shinsou.kmp.crypto.SodiumKeyPair
import dev.shinsou.kmp.crypto.SodiumPrimitives

/** 欄位信封解析結果（spec §4）。 */
public class FieldEnvelope(public val epoch: Long, public val nonce: ByteArray, public val ciphertext: ByteArray)

/** wrap 的 nonce 與密文。 */
public class WrapBlob(public val nonce: ByteArray, public val ciphertext: ByteArray)

/** 欄位信封綁定的附加資料（spec §4）：換掉任何一項都解不開，防止把值搬到別的帳號、記錄、欄位或時鐘。 */
public data class FieldAd(
    val userId: String,
    val kind: String,
    val key: String,
    val fieldName: String,
    val clock: String,
)

/** wrap 綁定的附加資料（spec §5）：帳號、epoch、wrap 種類與 id。 */
public data class WrapAd(val userId: String, val epoch: Long, val type: String, val id: String)

/** 裝置轉移要綁定的帳號與 epoch；[expectedCheck] 不為 null 時另以 §5.1 驗證 AMK。 */
public data class HandoffBinding(val userId: String, val epoch: Long, val expectedCheck: String? = null)

/**
 * E2EE v1 位元組層級實作（docs/spec/e2ee.md）。呼叫前須先 [SodiumPrimitives.initialize]。
 * 所有金鑰皆為 32 bytes；回傳的金鑰由呼叫端負責在用完後 [SodiumPrimitives.destroy]。
 */
public object E2ee {
    public const val KEY_BYTES: Int = 32
    public const val NONCE_BYTES: Int = 24
    public const val WRAP_TYPE_RECOVERY: String = "recovery"
    public const val WRAP_TYPE_PASSPHRASE: String = "passphrase"
    public const val WRAP_TYPE_PRF: String = "prf"

    private const val CHECK_BYTES = 16
    private const val FIELD_PREFIX = "e1."
    private const val KIB = 1024L
    private const val SAS_MOD = 1_000_000L
    private val envelopeRegex = Regex("^e1\\.([1-9][0-9]{0,9})\\.([A-Za-z0-9_-]{55,})$")

    // ---- §1 子金鑰 ----

    public fun subkey(key: ByteArray, ctx: String, id: Long): ByteArray {
        require(key.size == KEY_BYTES) { "Key must be 32 bytes" }
        return SodiumPrimitives.genericHash(key, "shx-kdf/v1|$ctx|$id".encodeToByteArray())
    }

    public fun fieldKey(amk: ByteArray): ByteArray = subkey(amk, "field", 1)
    public fun indexKey(amk: ByteArray): ByteArray = subkey(amk, "index", 1)
    public fun checkKey(amk: ByteArray): ByteArray = subkey(amk, "check", 1)
    public fun recoveryWrapKey(recoveryKey: ByteArray): ByteArray = subkey(recoveryKey, "recovery", 1)
    public fun prfKey(prfOutput: ByteArray): ByteArray = subkey(prfOutput, "prf", 1)

    // ---- §3 盲化記錄鍵 ----

    public fun blindKey(kIndex: ByteArray, kind: String, standardKey: String): String {
        val digest = SodiumPrimitives.genericHash(kIndex, "shx-key/v1|$kind|$standardKey".encodeToByteArray())
        return "b" + hex(digest)
    }

    // ---- §4 欄位信封 ----

    private fun fieldAdBytes(ad: FieldAd): ByteArray =
        "shx-field/v1|${ad.userId}|${ad.kind}|${ad.key}|${ad.fieldName}|${ad.clock}".encodeToByteArray()

    /** 以隨機 nonce 加密欄位；[plaintextJson] 是欄位值的 JSON 文字。 */
    public fun sealField(kField: ByteArray, epoch: Long, ad: FieldAd, plaintextJson: String): String =
        sealField(kField, epoch, ad, plaintextJson, SodiumPrimitives.randomBytes(NONCE_BYTES))

    /** 固定 nonce 的版本，僅供測試向量使用；正式流程不得重複使用 nonce。 */
    internal fun sealField(kField: ByteArray, epoch: Long, ad: FieldAd, plaintextJson: String, nonce: ByteArray): String {
        require(epoch > 0) { "epoch must be positive" }
        val ct = SodiumPrimitives.aeadXChaChaEncrypt(kField, nonce, plaintextJson.encodeToByteArray(), fieldAdBytes(ad))
        return FIELD_PREFIX + epoch + "." + Base64Url.encode(nonce + ct)
    }

    /** 解析信封並套用伺服器同款格式檢查；非法回傳 null。 */
    public fun parseEnvelope(value: String): FieldEnvelope? {
        val match = envelopeRegex.matchEntire(value)
        val epoch = match?.groupValues?.get(1)?.toLongOrNull()
        val raw = match?.groupValues?.get(2)?.let(Base64Url::decode)
        return if (epoch == null || raw == null || raw.size < NONCE_BYTES + TAG_BYTES + 1) {
            null
        } else {
            FieldEnvelope(epoch, raw.copyOfRange(0, NONCE_BYTES), raw.copyOfRange(NONCE_BYTES, raw.size))
        }
    }

    /** 解開欄位；任何失敗（格式、epoch 不符、tag 錯）都回傳 null，呼叫端只捨棄該欄位。 */
    public fun openField(kField: ByteArray, currentEpoch: Long, ad: FieldAd, envelope: String): String? {
        val parsed = parseEnvelope(envelope)?.takeIf { it.epoch == currentEpoch }
        val plain = parsed?.let { SodiumPrimitives.aeadXChaChaDecrypt(kField, it.nonce, it.ciphertext, fieldAdBytes(ad)) }
        return plain?.let(::decodeUtf8AndWipe)
    }

    /** 嚴格 UTF-8 解碼，並在解碼後抹除明文位元組；非法序列回傳 null。 */
    private fun decodeUtf8AndWipe(plain: ByteArray): String? = try {
        plain.decodeToString(throwOnInvalidSequence = true)
    } catch (_: CharacterCodingException) {
        null
    } finally {
        SodiumPrimitives.destroy(plain)
    }

    // ---- §5 Keyring ----

    public fun check(amk: ByteArray, userId: String, epoch: Long): String {
        val kCheck = checkKey(amk)
        try {
            val full = SodiumPrimitives.genericHash(kCheck, "shx-check/v1|$userId|$epoch".encodeToByteArray())
            return Base64Url.encode(full.copyOfRange(0, CHECK_BYTES))
        } finally {
            SodiumPrimitives.destroy(kCheck)
        }
    }

    private fun wrapAdBytes(ad: WrapAd): ByteArray =
        "shx-wrap/v1|${ad.userId}|${ad.epoch}|${ad.type}|${ad.id}".encodeToByteArray()

    public fun wrap(kWrap: ByteArray, amk: ByteArray, ad: WrapAd): WrapBlob =
        wrap(kWrap, amk, ad, SodiumPrimitives.randomBytes(NONCE_BYTES))

    /** 固定 nonce 的版本，僅供測試向量使用。 */
    internal fun wrap(kWrap: ByteArray, amk: ByteArray, ad: WrapAd, nonce: ByteArray): WrapBlob {
        require(amk.size == KEY_BYTES) { "AMK must be 32 bytes" }
        return WrapBlob(nonce, SodiumPrimitives.aeadXChaChaEncrypt(kWrap, nonce, amk, wrapAdBytes(ad)))
    }

    /** 解開 wrap 取得 AMK（尚未驗證 check）；失敗回傳 null。 */
    public fun unwrap(kWrap: ByteArray, nonce: ByteArray, ciphertext: ByteArray, ad: WrapAd): ByteArray? {
        val amk = SodiumPrimitives.aeadXChaChaDecrypt(kWrap, nonce, ciphertext, wrapAdBytes(ad))
        return if (amk != null && amk.size == KEY_BYTES) {
            amk
        } else {
            amk?.let(SodiumPrimitives::destroy)
            null
        }
    }

    /** 解鎖：unwrap 成功且重新計算的 check 與 keyring 相同才回傳 AMK。 */
    public fun unlock(kWrap: ByteArray, wrap: KeyringWrap, userId: String, keyring: Keyring): ByteArray? {
        val nonce = Base64Url.decode(wrap.nonce)
        val ct = Base64Url.decode(wrap.ct)
        val amk = if (nonce != null && ct != null) {
            unwrap(kWrap, nonce, ct, WrapAd(userId, keyring.epoch, wrap.type, wrap.id))
        } else {
            null
        }
        return amk?.takeIf { checkMatches(it, userId, keyring.epoch, keyring.check) }
            ?: null.also { amk?.let(SodiumPrimitives::destroy) }
    }

    /** 重新計算 AMK 的 check，與 [expected] 以常數時間比對。 */
    private fun checkMatches(amk: ByteArray, userId: String, epoch: Long, expected: String): Boolean =
        SodiumPrimitives.constantTimeEquals(check(amk, userId, epoch).encodeToByteArray(), expected.encodeToByteArray())

    /** 密語 wrap 金鑰：NFC(密語) 的 UTF-8 + Argon2id13；參數以 wrap 內記錄為準。 */
    public fun passphraseKey(passphrase: String, kdf: KeyringKdf): ByteArray {
        // 先擋超出規格範圍的參數（t 2..10、m 64 MiB..1 GiB 等），惡意 keyring 才無法耗盡記憶體。
        require(kdf.isValid()) { "KDF parameters are outside the allowed range" }
        val salt = requireNotNull(Base64Url.decode(kdf.salt))
        val password = normalizeNfc(passphrase).encodeToByteArray()
        try {
            return SodiumPrimitives.pwhashArgon2id13(
                password = password,
                salt = salt,
                opslimit = kdf.t,
                memlimitBytes = (kdf.m * KIB).toInt(),
                outLen = KEY_BYTES,
            )
        } finally {
            SodiumPrimitives.destroy(password)
        }
    }

    // ---- §7 PRF Passkey ----

    /** WebAuthn `prf.eval.first` 輸入：SHA-256("shinsou-e2ee-prf-v1|" + b64u(userHandle))。 */
    public fun prfSalt(webauthnUserHandle: ByteArray): ByteArray =
        SodiumPrimitives.sha256("shinsou-e2ee-prf-v1|${Base64Url.encode(webauthnUserHandle)}".encodeToByteArray())

    /** 網頁交接：封裝 K_prf 給 App 的一次性公鑰（測試與網頁對照用）。 */
    public fun sealPrf(credentialId: ByteArray, kPrf: ByteArray, epk: ByteArray): String =
        Base64Url.encode(
            SodiumPrimitives.boxSeal(
                "shx-prf/v1|${Base64Url.encode(credentialId)}|${Base64Url.encode(kPrf)}".encodeToByteArray(),
                epk,
            ),
        )

    /** 解開 sealedPrf，回傳 K_prf；前綴、credentialId 不符或任何失敗回傳 null。 */
    public fun openSealedPrf(sealed: String, epk: ByteArray, esk: ByteArray, expectedCredentialId: ByteArray): ByteArray? {
        val plain = Base64Url.decode(sealed)?.let { SodiumPrimitives.boxSealOpen(it, epk, esk) } ?: return null
        return try {
            parsePrf(plain.decodeToString(), expectedCredentialId)
        } finally {
            SodiumPrimitives.destroy(plain)
        }
    }

    private fun parsePrf(text: String, expectedCredentialId: ByteArray): ByteArray? {
        val parts = text.split('|')
        val credentialId = parts.getOrNull(1)?.let(Base64Url::decode)
        val kPrf = parts.getOrNull(2)?.let(Base64Url::decode)
        val credentialMatches = credentialId != null && SodiumPrimitives.constantTimeEquals(credentialId, expectedCredentialId)
        return kPrf?.takeIf { parts.size == 3 && parts[0] == "shx-prf/v1" && credentialMatches && it.size == KEY_BYTES }
    }

    // ---- §8 裝置轉移 ----

    /** 6 位數 SAS：兩台裝置各自由新裝置公鑰計算。 */
    public fun sas(npk: ByteArray): String {
        val h = SodiumPrimitives.genericHash(null, "shx-sas/v1|${Base64Url.encode(npk)}".encodeToByteArray())
        val n = (h[0].toLong() and 0xFF shl 24) or (h[1].toLong() and 0xFF shl 16) or
            (h[2].toLong() and 0xFF shl 8) or (h[3].toLong() and 0xFF)
        return (n % SAS_MOD).toString().padStart(SAS_DIGITS, '0')
    }

    public fun newDeviceKeyPair(): SodiumKeyPair = SodiumPrimitives.x25519KeyPair()

    public fun sealHandoff(userId: String, epoch: Long, amk: ByteArray, npk: ByteArray): String =
        Base64Url.encode(
            SodiumPrimitives.boxSeal(
                "shx-handoff/v1|$userId|$epoch|${Base64Url.encode(amk)}".encodeToByteArray(),
                npk,
            ),
        )

    /**
     * 新裝置解開交接：檢查前綴、userId、epoch；若 [binding] 帶 `expectedCheck` 另以 §5.1 驗證 AMK。
     * 任何失敗回傳 null。
     */
    public fun openHandoff(sealed: String, npk: ByteArray, nsk: ByteArray, binding: HandoffBinding): ByteArray? {
        val plain = Base64Url.decode(sealed)?.let { SodiumPrimitives.boxSealOpen(it, npk, nsk) } ?: return null
        return try {
            parseHandoff(plain.decodeToString(), binding)
        } finally {
            SodiumPrimitives.destroy(plain)
        }
    }

    private fun parseHandoff(text: String, binding: HandoffBinding): ByteArray? {
        val parts = text.split('|')
        val amk = parts.getOrNull(3)?.let(Base64Url::decode)?.takeIf { it.size == KEY_BYTES }
        val bound = parts.size == 4 && parts[0] == "shx-handoff/v1" && parts[1] == binding.userId && parts[2] == binding.epoch.toString()
        val checked = binding.expectedCheck == null ||
            (amk != null && checkMatches(amk, binding.userId, binding.epoch, binding.expectedCheck))
        val accepted = amk != null && bound && checked
        if (!accepted) amk?.let(SodiumPrimitives::destroy)
        return amk.takeIf { accepted }
    }

    internal fun hex(bytes: ByteArray): String {
        val digits = "0123456789abcdef"
        val out = StringBuilder(bytes.size * 2)
        for (b in bytes) out.append(digits[b.toInt() shr 4 and 15]).append(digits[b.toInt() and 15])
        return out.toString()
    }

    private const val TAG_BYTES = 16
    private const val SAS_DIGITS = 6
}
