package dev.shinsou.kmp

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import dev.shinsou.kmp.concurrent.runCatchingCancellable
import dev.shinsou.kmp.logging.Log
import dev.shinsou.kmp.files.KeyValueStore
import dev.shinsou.kmp.plugin.storage.isSensitivePluginKey
import android.security.keystore.KeyPermanentlyInvalidatedException
import dev.shinsou.kmp.sync.v3.SecureRead
import dev.shinsou.kmp.sync.v3.SecureStorageUnavailableException
import java.security.KeyStore
import java.security.UnrecoverableKeyException
import javax.crypto.AEADBadTagException
import javax.crypto.BadPaddingException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * SharedPreferences-backed plugin state. Credentials and tokens are encrypted by a non-exportable
 * Android Keystore AES key; manifests, scripts, preferences and trust hashes remain plain JSON.
 */
internal class AndroidPluginKeyValueStore(context: Context) : KeyValueStore {
    private val preferences = context.getSharedPreferences("shinsou-plugin-state", Context.MODE_PRIVATE)
    private val migrationLock = Any()
    @Volatile
    private var migrationChecked = false

    /** A read that tells missing, corrupt and unavailable apart; it never makes a new Keystore key (a missing one is [SecureRead.Corrupt]). */
    fun readSecret(key: String): SecureRead = runCatching {
        ensureSensitiveValuesMigrated()
        val stored = preferences.getString(key, null)
        when {
            stored == null -> SecureRead.Missing
            !isSensitivePluginKey(key) -> SecureRead.Present(stored)
            stored.startsWith(ENCRYPTED_PREFIX) -> SecureRead.Present(decrypt(stored.removePrefix(ENCRYPTED_PREFIX), createKey = false))
            else -> {
                // A plain value of a sensitive key (an older build): protected now, best effort.
                runCatching { preferences.edit().putString(key, ENCRYPTED_PREFIX + encrypt(stored)).commit() }
                SecureRead.Present(stored)
            }
        }
    }.getOrElse(::classifyReadFailure)

    fun writeSecret(key: String, value: String) = secretChange { check(preferences.edit().putString(key, ENCRYPTED_PREFIX + encrypt(value)).commit()) { "commit failed" } }

    fun removeSecret(key: String) = secretChange { check(preferences.edit().remove(key).commit()) { "commit failed" } }

    private fun secretChange(block: () -> Unit) {
        runCatching {
            ensureSensitiveValuesMigrated()
            block()
        }.onFailure { throw SecureStorageUnavailableException("The Android credential store could not be changed", it) }
    }

    override suspend fun getString(key: String): String? {
        ensureSensitiveValuesMigrated()
        val stored = preferences.getString(key, null) ?: return null
        if (!isSensitivePluginKey(key)) return stored
        if (stored.startsWith(ENCRYPTED_PREFIX)) {
            return runCatchingCancellable { decrypt(stored.removePrefix(ENCRYPTED_PREFIX)) }
                .onFailure { Log.warn("Storage", it) { "Decrypting a stored extension value failed" } }
                .getOrNull()
        }
        check(preferences.edit().putString(key, ENCRYPTED_PREFIX + encrypt(stored)).commit()) {
            "Unable to persist encrypted plugin value"
        }
        return stored
    }

    override suspend fun putString(key: String, value: String) {
        ensureSensitiveValuesMigrated()
        val stored = if (isSensitivePluginKey(key)) ENCRYPTED_PREFIX + encrypt(value) else value
        check(preferences.edit().putString(key, stored).commit()) { "Unable to persist plugin value" }
    }

    override suspend fun remove(key: String) {
        ensureSensitiveValuesMigrated()
        check(preferences.edit().remove(key).commit()) { "Unable to remove plugin value" }
    }

    /** Encrypts every legacy sensitive entry once, including values not touched in this session. */
    private fun ensureSensitiveValuesMigrated() {
        if (migrationChecked) return
        synchronized(migrationLock) {
            if (migrationChecked) return
            if (preferences.getBoolean(MIGRATION_MARKER, false)) {
                migrationChecked = true
                return
            }
            val editor = preferences.edit()
            preferences.all.forEach { (key, raw) ->
                val value = raw as? String ?: return@forEach
                if (isSensitivePluginKey(key) && !value.startsWith(ENCRYPTED_PREFIX)) {
                    editor.putString(key, ENCRYPTED_PREFIX + encrypt(value))
                }
            }
            editor.putBoolean(MIGRATION_MARKER, true)
            check(editor.commit()) { "Unable to complete plugin secret migration" }
            migrationChecked = true
        }
    }

    private fun encrypt(value: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val encrypted = cipher.doFinal(value.encodeToByteArray())
        val payload = ByteArray(1 + cipher.iv.size + encrypted.size)
        payload[0] = cipher.iv.size.toByte()
        cipher.iv.copyInto(payload, 1)
        encrypted.copyInto(payload, 1 + cipher.iv.size)
        return Base64.encodeToString(payload, Base64.NO_WRAP)
    }

    private fun decrypt(encoded: String, createKey: Boolean = true): String {
        val payload = Base64.decode(encoded, Base64.NO_WRAP)
        // An empty payload (nothing after the prefix) is corrupt, checked before the first byte is read.
        require(payload.isNotEmpty()) { "The stored value is empty" }
        val ivSize = payload[0].toInt() and 0xff
        require(ivSize in 12..32 && payload.size > 1 + ivSize)
        val iv = payload.copyOfRange(1, 1 + ivSize)
        val encrypted = payload.copyOfRange(1 + ivSize, payload.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, secretKey(createKey), GCMParameterSpec(128, iv))
        return cipher.doFinal(encrypted).decodeToString()
    }

    private fun secretKey(create: Boolean = true): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        // Ciphertext without its key is gone for good: reading never makes a new key (only a write does).
        if (!create) throw MissingKeystoreKeyException()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(
                KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build(),
            )
            generateKey()
        }
    }

    private class MissingKeystoreKeyException : IllegalStateException("The Keystore key of the stored values is gone")

    companion object {
        /** What a failure while reading a credential means (ADR-0015 §11.15.1): a value that can never be read again is corrupt, anything else may pass. */
        fun classifyReadFailure(failure: Throwable): SecureRead = when (failure) {
            is MissingKeystoreKeyException, is KeyPermanentlyInvalidatedException, is AEADBadTagException, is BadPaddingException,
            is UnrecoverableKeyException, is IllegalArgumentException, is IndexOutOfBoundsException,
            -> SecureRead.Corrupt("The stored value cannot be decrypted or decoded", failure)
            else -> SecureRead.Unavailable("The Android credential store could not be read", failure)
        }

        private const val KEY_ALIAS = "dev.aluo.shinsoux.plugin-secrets"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val ENCRYPTED_PREFIX = "enc:v1:"
        const val MIGRATION_MARKER = "plugin.secrets.migration.v1"
    }
}
