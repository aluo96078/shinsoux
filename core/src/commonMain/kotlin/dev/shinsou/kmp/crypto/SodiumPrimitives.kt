@file:OptIn(ExperimentalUnsignedTypes::class)

package dev.shinsou.kmp.crypto

import com.ionspin.kotlin.crypto.aead.AuthenticatedEncryptionWithAssociatedData
import com.ionspin.kotlin.crypto.box.Box
import com.ionspin.kotlin.crypto.generichash.GenericHash
import com.ionspin.kotlin.crypto.hash.Hash
import com.ionspin.kotlin.crypto.scalarmult.ScalarMultiplication
import com.ionspin.kotlin.crypto.util.LibsodiumRandom
import com.ionspin.kotlin.crypto.signature.Signature
import com.ionspin.kotlin.crypto.util.Base64Variants
import com.ionspin.kotlin.crypto.util.LibsodiumUtil
import kotlin.concurrent.Volatile
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Raw key pair used at the crypto boundary. Private bytes must only enter protected storage. */
public data class SodiumKeyPair(
    val publicKey: ByteArray,
    val privateKey: ByteArray,
)

/**
 * Reviewed libsodium primitives shared by Android, iOS, macOS, and Windows/JVM; they verify the
 * signatures of plugin repositories and publishers.
 *
 * Initialization is explicit because the JVM binding extracts and loads a native library. No
 * operation silently falls back to a weaker or plaintext implementation.
 */
public object SodiumPrimitives {
    private val initializationMutex = Mutex()
    @Volatile
    private var initialized = false

    public suspend fun initialize() {
        if (initialized) return
        initializationMutex.withLock {
            if (initialized) return
            initializePlatformLibsodium()
            initialized = true
        }
    }

    public fun sha256(value: ByteArray): ByteArray {
        requireReady()
        return Hash.sha256(value.asUByteArray()).asByteArray().copyOf()
    }

    public fun generateEd25519KeyPair(): SodiumKeyPair {
        requireReady()
        val pair = Signature.keypair()
        return SodiumKeyPair(
            publicKey = pair.publicKey.asByteArray().copyOf(),
            privateKey = pair.secretKey.asByteArray().copyOf(),
        )
    }

    public fun signEd25519(message: ByteArray, privateKey: ByteArray): ByteArray {
        requireReady()
        require(privateKey.size == ED25519_PRIVATE_KEY_BYTES) { "Invalid Ed25519 private key" }
        return Signature.detached(message.asUByteArray(), privateKey.asUByteArray()).asByteArray().copyOf()
    }

    public fun verifyEd25519(message: ByteArray, signature: ByteArray, publicKey: ByteArray): Boolean {
        requireReady()
        if (signature.size != ED25519_SIGNATURE_BYTES || publicKey.size != ED25519_PUBLIC_KEY_BYTES) return false
        // libsodium signals a bad signature by throwing; that is the expected "invalid" answer.
        return runCatching {
            Signature.verifyDetached(
                signature.asUByteArray(),
                message.asUByteArray(),
                publicKey.asUByteArray(),
            )
        }.isSuccess
    }

    public fun constantTimeEquals(first: ByteArray, second: ByteArray): Boolean {
        requireReady()
        if (first.size != second.size) return false
        return LibsodiumUtil.memcmp(first.asUByteArray(), second.asUByteArray())
    }

    public fun base64UrlEncode(value: ByteArray): String {
        requireReady()
        return LibsodiumUtil.toBase64(value.asUByteArray(), Base64Variants.URLSAFE_NO_PADDING)
    }

    // ---- E2EE 原語（docs/spec/e2ee.md）----

    /** CSPRNG 產生 [size] bytes（libsodium randombytes_buf）。 */
    public fun randomBytes(size: Int): ByteArray {
        requireReady()
        require(size >= 0) { "size must not be negative" }
        if (size == 0) return ByteArray(0)
        return LibsodiumRandom.buf(size).asByteArray().copyOf()
    }

    /** XChaCha20-Poly1305-IETF 加密；回傳 密文 || 16-byte tag。nonce 由呼叫端提供（24 bytes）。 */
    public fun aeadXChaChaEncrypt(
        key: ByteArray,
        nonce: ByteArray,
        plaintext: ByteArray,
        associatedData: ByteArray,
    ): ByteArray {
        requireReady()
        require(key.size == AEAD_KEY_BYTES) { "Invalid AEAD key size" }
        require(nonce.size == AEAD_NONCE_BYTES) { "Invalid AEAD nonce size" }
        return AuthenticatedEncryptionWithAssociatedData.xChaCha20Poly1305IetfEncrypt(
            plaintext.asUByteArray(),
            associatedData.asUByteArray(),
            nonce.asUByteArray(),
            key.asUByteArray(),
        ).asByteArray().copyOf()
    }

    /** XChaCha20-Poly1305-IETF 解密；驗證失敗或輸入長度不合時回傳 null。 */
    public fun aeadXChaChaDecrypt(
        key: ByteArray,
        nonce: ByteArray,
        ciphertextAndTag: ByteArray,
        associatedData: ByteArray,
    ): ByteArray? {
        requireReady()
        if (key.size != AEAD_KEY_BYTES || nonce.size != AEAD_NONCE_BYTES || ciphertextAndTag.size < AEAD_TAG_BYTES) {
            return null
        }
        // libsodium 以例外表示驗證失敗；這是預期中的「無效」答案。
        return runCatching {
            AuthenticatedEncryptionWithAssociatedData.xChaCha20Poly1305IetfDecrypt(
                ciphertextAndTag.asUByteArray(),
                associatedData.asUByteArray(),
                nonce.asUByteArray(),
                key.asUByteArray(),
            ).asByteArray().copyOf()
        }.getOrNull()
    }

    /** BLAKE2b（crypto_generichash）；[key] 為 null 時是一般雜湊。 */
    public fun genericHash(key: ByteArray?, message: ByteArray, outLen: Int = GENERIC_HASH_BYTES): ByteArray {
        requireReady()
        require(outLen in GENERIC_HASH_MIN_BYTES..GENERIC_HASH_MAX_BYTES) { "Invalid hash length" }
        require(key == null || key.size in GENERIC_HASH_MIN_KEY_BYTES..GENERIC_HASH_MAX_KEY_BYTES) {
            "Invalid hash key length"
        }
        return GenericHash.genericHash(
            message.asUByteArray(),
            outLen,
            (key ?: ByteArray(0)).asUByteArray(),
        ).asByteArray().copyOf()
    }

    /**
     * Argon2id v1.3（crypto_pwhash）。[password] 是（已 NFC 正規化的）UTF-8 位元組，
     * 由平台層直接餵給 libsodium（綁定的 String 版會截斷非 ASCII 密碼，見 [platformPwhashArgon2id13]）。
     */
    public fun pwhashArgon2id13(
        password: ByteArray,
        salt: ByteArray,
        opslimit: Long,
        memlimitBytes: Int,
        outLen: Int,
    ): ByteArray {
        requireReady()
        require(salt.size == PWHASH_SALT_BYTES) { "Invalid pwhash salt size" }
        require(opslimit > 0 && memlimitBytes > 0 && outLen >= PWHASH_MIN_OUT_BYTES) { "Invalid pwhash parameters" }
        return platformPwhashArgon2id13(password, salt, opslimit, memlimitBytes, outLen)
    }

    /** X25519 金鑰對；私鑰以 scalarmult_base 對應公鑰，兩者皆 32 bytes。 */
    public fun x25519KeyPair(): SodiumKeyPair {
        requireReady()
        val secret = LibsodiumRandom.buf(X25519_KEY_BYTES)
        val derived = ScalarMultiplication.scalarMultiplicationBase(secret)
        val pair = SodiumKeyPair(
            publicKey = derived.asByteArray().copyOf(),
            privateKey = secret.asByteArray().copyOf(),
        )
        LibsodiumUtil.memzero(secret)
        return pair
    }

    /** crypto_box_seal：以 [recipientPublicKey] 匿名封裝；輸出長度 = 訊息 + 48。 */
    public fun boxSeal(message: ByteArray, recipientPublicKey: ByteArray): ByteArray {
        requireReady()
        require(recipientPublicKey.size == X25519_KEY_BYTES) { "Invalid X25519 public key" }
        return Box.seal(message.asUByteArray(), recipientPublicKey.asUByteArray()).asByteArray().copyOf()
    }

    /** crypto_box_seal_open；失敗（或金鑰/長度不合）回傳 null。 */
    public fun boxSealOpen(sealed: ByteArray, publicKey: ByteArray, privateKey: ByteArray): ByteArray? {
        requireReady()
        if (publicKey.size != X25519_KEY_BYTES || privateKey.size != X25519_KEY_BYTES ||
            sealed.size < BOX_SEAL_BYTES
        ) {
            return null
        }
        return runCatching {
            Box.sealOpen(sealed.asUByteArray(), publicKey.asUByteArray(), privateKey.asUByteArray())
                .asByteArray().copyOf()
        }.getOrNull()
    }

    /** crypto_box_easy：有寄件者驗證的公鑰加密；輸出長度 = 訊息 + 16。[nonce] 24 bytes，同一對金鑰不可重複使用。 */
    public fun boxEasy(message: ByteArray, nonce: ByteArray, recipientPublicKey: ByteArray, senderPrivateKey: ByteArray): ByteArray {
        requireReady()
        require(nonce.size == BOX_NONCE_BYTES) { "Invalid box nonce size" }
        require(recipientPublicKey.size == X25519_KEY_BYTES && senderPrivateKey.size == X25519_KEY_BYTES) { "Invalid X25519 key" }
        return Box.easy(message.asUByteArray(), nonce.asUByteArray(), recipientPublicKey.asUByteArray(), senderPrivateKey.asUByteArray())
            .asByteArray().copyOf()
    }

    /** crypto_box_open_easy；驗證失敗（或金鑰/長度不合）回傳 null。 */
    public fun boxOpenEasy(ciphertext: ByteArray, nonce: ByteArray, senderPublicKey: ByteArray, recipientPrivateKey: ByteArray): ByteArray? {
        requireReady()
        val keysFit = senderPublicKey.size == X25519_KEY_BYTES && recipientPrivateKey.size == X25519_KEY_BYTES
        if (!keysFit || nonce.size != BOX_NONCE_BYTES || ciphertext.size < BOX_MAC_BYTES) return null
        return runCatching {
            val opened = Box.openEasy(ciphertext.asUByteArray(), nonce.asUByteArray(), senderPublicKey.asUByteArray(), recipientPrivateKey.asUByteArray())
            // The caller gets (and wipes) the only copy left in this process; the binding's own array is wiped here.
            opened.asByteArray().copyOf().also { LibsodiumUtil.memzero(opened) }
        }.getOrNull()
    }

    public fun destroy(value: ByteArray) {
        if (value.isEmpty()) return
        if (initialized) LibsodiumUtil.memzero(value.asUByteArray()) else value.fill(0)
    }

    private fun requireReady() {
        check(initialized) { "Cryptography has not been initialised" }
    }

    private const val AEAD_KEY_BYTES = 32
    private const val AEAD_NONCE_BYTES = 24
    private const val AEAD_TAG_BYTES = 16
    private const val GENERIC_HASH_BYTES = 32
    private const val GENERIC_HASH_MIN_BYTES = 16
    private const val GENERIC_HASH_MAX_BYTES = 64
    private const val GENERIC_HASH_MIN_KEY_BYTES = 16
    private const val GENERIC_HASH_MAX_KEY_BYTES = 64
    private const val PWHASH_SALT_BYTES = 16
    private const val PWHASH_MIN_OUT_BYTES = 16
    private const val X25519_KEY_BYTES = 32
    private const val BOX_SEAL_BYTES = 48
    private const val BOX_NONCE_BYTES = 24
    private const val BOX_MAC_BYTES = 16
    private const val ED25519_PUBLIC_KEY_BYTES = 32
    private const val ED25519_PRIVATE_KEY_BYTES = 64
    private const val ED25519_SIGNATURE_BYTES = 64
}
