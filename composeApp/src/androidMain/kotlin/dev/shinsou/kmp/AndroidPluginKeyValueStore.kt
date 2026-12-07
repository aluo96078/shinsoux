package dev.shinsou.kmp

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import dev.shinsou.kmp.logging.Log
import dev.shinsou.kmp.files.TransactionLock
import dev.shinsou.kmp.files.TransactionalKeyValueStore
import dev.shinsou.kmp.files.isWholeText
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
 *
 * One process opens this state. [exclusive] holds [LOCK], which every store instance shares and
 * every single read or write takes too, so another store in this process never writes between an
 * exclusive change's read and its write. Coroutines an exclusive change starts hold it too and may
 * run at once, so each single read or write (a failed commit's revert included) also holds
 * [SINGLE], whole.
 */
internal class AndroidPluginKeyValueStore(context: Context) : TransactionalKeyValueStore {
    private val preferences = context.getSharedPreferences("shinsou-plugin-state", Context.MODE_PRIVATE)
    private val migrationLock = Any()
    @Volatile
    private var migrationChecked = false

    /**
     * A read that tells missing, corrupt and unavailable apart; it never makes a new Keystore key (a missing one is [SecureRead.Corrupt]).
     * Like every single read or write it holds [LOCK] and [SINGLE], so it cannot fall inside an exclusive change.
     */
    suspend fun readSecret(key: String): SecureRead = single {
        runCatching {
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
    }

    suspend fun writeSecret(key: String, value: String) = secretChange { check(preferences.edit().putString(key, ENCRYPTED_PREFIX + encrypt(value)).commit()) { "commit failed" } }

    suspend fun removeSecret(key: String) = secretChange { check(preferences.edit().remove(key).commit()) { "commit failed" } }

    private suspend fun secretChange(block: () -> Unit) {
        single {
            runCatching {
                ensureSensitiveValuesMigrated()
                block()
            }.onFailure { throw SecureStorageUnavailableException("The Android credential store could not be changed", it) }
        }
    }

    override suspend fun getString(key: String): String? = single {
        ensureSensitiveValuesMigrated()
        val stored = preferences.getString(key, null)
        when {
            // Half of a character cannot be stored as it is: unreadable, so absent ([withoutBroken]).
            stored == null || !stored.isWholeText() -> null
            !isSensitivePluginKey(key) -> stored
            stored.startsWith(ENCRYPTED_PREFIX) ->
                // Nothing here suspends, so no cancellation is caught.
                runCatching { decrypt(stored.removePrefix(ENCRYPTED_PREFIX)) }
                    .onFailure { Log.warn("Storage", it) { "Decrypting a stored extension value failed" } }
                    .getOrNull()
            else -> {
                commitOrRevert(key, "Unable to persist encrypted plugin value") { putString(key, ENCRYPTED_PREFIX + encrypt(stored)) }
                stored
            }
        }
    }

    override suspend fun putString(key: String, value: String): Unit = single {
        ensureSensitiveValuesMigrated()
        // Every commit writes the whole file, which would replace such a half: it is never stored.
        require(value.isWholeText()) { "Plugin values cannot hold half of a character" }
        val stored = if (isSensitivePluginKey(key)) ENCRYPTED_PREFIX + encrypt(value) else value
        commitOrRevert(key, "Unable to persist plugin value") { putString(key, stored) }
    }

    /**
     * A value that fails to decrypt is still stored: [getString] answers null for it, this true.
     * One holding half of a character is not: the next commit removes it ([withoutBroken]).
     */
    override suspend fun contains(key: String): Boolean = single {
        // Not a string (the migration marker) is stored as it is.
        preferences.contains(key) && runCatching { preferences.getString(key, null) }.getOrNull()?.isWholeText() != false
    }

    override suspend fun remove(key: String): Unit = single {
        ensureSensitiveValuesMigrated()
        commitOrRevert(key, "Unable to remove plugin value") { remove(key) }
    }

    override suspend fun <T> exclusive(block: suspend () -> T): T = LOCK.withLock(block)

    private suspend fun <T> single(block: () -> T): T = LOCK.withLock { synchronized(SINGLE, block) }

    /**
     * Commits one change to [key]. SharedPreferences takes a change into memory before it writes the
     * file, so when the write fails the value read back would be one that is not stored: the
     * previous value is put back in memory before the failure is reported.
     */
    private fun commitOrRevert(key: String, failure: String, change: SharedPreferences.Editor.() -> Unit) {
        val previous = (preferences.all[key] as? String)?.takeIf { it.isWholeText() }
        if (preferences.edit().withoutBroken().apply(change).commit()) return
        preferences.edit().apply { if (previous == null) remove(key) else putString(key, previous) }.commit()
        error(failure)
    }

    /**
     * Encrypts every legacy sensitive entry once, including values not touched in this session. It
     * counts as done only once the encrypted values and the marker are on disk: when the commit
     * fails, the legacy values and the missing marker are put back in memory too, so the next
     * access migrates again instead of reading a marker that is not stored.
     */
    private fun ensureSensitiveValuesMigrated() {
        if (migrationChecked) return
        synchronized(migrationLock) {
            if (migrationChecked) return
            if (preferences.getBoolean(MIGRATION_MARKER, false)) {
                migrationChecked = true
                return
            }
            val legacy = preferences.all.mapNotNull { (key, raw) ->
                (raw as? String)?.takeIf { isSensitivePluginKey(key) && !it.startsWith(ENCRYPTED_PREFIX) && it.isWholeText() }?.let { key to it }
            }
            val editor = preferences.edit().withoutBroken()
            legacy.forEach { (key, value) -> editor.putString(key, ENCRYPTED_PREFIX + encrypt(value)) }
            editor.putBoolean(MIGRATION_MARKER, true)
            if (!editor.commit()) {
                preferences.edit().apply {
                    legacy.forEach { (key, value) -> putString(key, value) }
                    remove(MIGRATION_MARKER)
                }.commit()
                error("Unable to complete plugin secret migration")
            }
            migrationChecked = true
        }
    }

    /**
     * Adds to this edit the removal of every value holding half of a character written as two (an
     * emoji): one written by an older version, which reads as absent. Every commit writes the whole
     * file from memory, which would store such a half replaced by another character, so no commit
     * is made without these removals. They stay removed in memory when the commit fails, which
     * changes no read, and the next commit that succeeds takes them to disk: nothing is pending.
     */
    private fun SharedPreferences.Editor.withoutBroken(): SharedPreferences.Editor = apply {
        val broken = preferences.all.filterValues { it is String && !it.isWholeText() }.keys
        if (broken.isNotEmpty()) {
            Log.warn("Storage") { "Dropping ${broken.size} stored plugin value(s) that cannot be stored as they are" }
            broken.forEach(::remove)
        }
    }

    private fun encrypt(value: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        // Strict: half of a character is refused, never replaced by another one.
        val encrypted = cipher.doFinal(value.encodeToByteArray(0, value.length, throwOnInvalidSequence = true))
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

        /** Every instance opens the same preferences file, so they share one lock. */
        private val LOCK = TransactionLock()

        /** Held for the whole of each single read or write, which never suspends. */
        private val SINGLE = Any()
        private const val KEY_ALIAS = "dev.aluo.shinsoux.plugin-secrets"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val ENCRYPTED_PREFIX = "enc:v1:"
        const val MIGRATION_MARKER = "plugin.secrets.migration.v1"
    }
}
