package dev.shinsou.kmp.sync.v3.e2ee

import dev.shinsou.kmp.crypto.SodiumPrimitives
import dev.shinsou.kmp.crypto.e2ee.Base64Url
import dev.shinsou.kmp.crypto.e2ee.E2ee
import dev.shinsou.kmp.crypto.e2ee.KeyringKdf
import dev.shinsou.kmp.crypto.e2ee.KeyringWrap
import dev.shinsou.kmp.crypto.e2ee.WrapAd
import kotlin.time.Instant

/** 產生 keyring 的 wrap（復原金鑰、密語、PRF）：用 [kdfParams] 做密語的 Argon2id，時間取自 [nowMillis]。不持有任何金鑰。 */
internal class E2eeWraps(private val nowMillis: () -> Long, private val kdfParams: PassphraseKdfParams) {
    fun passphraseWrap(passphrase: String, amk: ByteArray, userId: String, epoch: Long): KeyringWrap {
        val kdf = KeyringKdf(t = kdfParams.t, m = kdfParams.m, p = 1, salt = Base64Url.encode(SodiumPrimitives.randomBytes(SALT_BYTES)))
        val key = E2ee.passphraseKey(passphrase, kdf)
        try {
            return wrapWith(key, amk, userId, epoch, E2ee.WRAP_TYPE_PASSPHRASE, newWrapId(), kdf, null)
        } finally {
            SodiumPrimitives.destroy(key)
        }
    }

    @Suppress("LongParameterList") // 一個 wrap 的全部欄位。
    fun wrapWith(
        kWrap: ByteArray,
        amk: ByteArray,
        userId: String,
        epoch: Long,
        type: String,
        id: String,
        kdf: KeyringKdf?,
        label: String?,
    ): KeyringWrap {
        val blob = E2ee.wrap(kWrap, amk, WrapAd(userId, epoch, type, id))
        return KeyringWrap(
            type = type,
            id = id,
            nonce = Base64Url.encode(blob.nonce),
            ct = Base64Url.encode(blob.ciphertext),
            createdAt = Instant.fromEpochMilliseconds(nowMillis()).toString(),
            kdf = kdf,
            label = label,
        )
    }

    fun newWrapId(): String = Base64Url.encode(SodiumPrimitives.randomBytes(WRAP_ID_BYTES))

    private companion object {
        const val WRAP_ID_BYTES = 8
        const val SALT_BYTES = 16
    }
}
