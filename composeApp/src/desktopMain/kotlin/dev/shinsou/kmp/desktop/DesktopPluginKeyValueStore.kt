package dev.shinsou.kmp.desktop

import dev.shinsou.kmp.logging.Log
import dev.shinsou.kmp.plugin.storage.PluginJson
import dev.shinsou.kmp.files.KeyValueStore
import dev.shinsou.kmp.plugin.storage.isSensitivePluginKey
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermission
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom
import java.util.HexFormat
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.AEADBadTagException
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import dev.shinsou.kmp.files.DesktopAppDirectories
import dev.shinsou.kmp.sync.v3.SecureRead
import dev.shinsou.kmp.sync.v3.SecureStorageUnavailableException
import dev.shinsou.kmp.sync.v3.SyncSecretStore

/**
 * Atomic, owner-only desktop persistence with AES-GCM protection for credential/token values. One instance per directory ([forDirectory]): the plugins,
 * the sync credentials and the ShuYue migration all go through the same lock and the same cache (ADR-0015 §11.15.2); a read-modify-write also holds a
 * file lock, so a second process cannot interleave.
 */
internal class DesktopPluginKeyValueStore private constructor(
    private val directory: Path,
    private val masterKeyStore: DesktopMasterKeyStore,
    private val secureRandom: SecureRandom,
    private val ioDispatcher: CoroutineDispatcher,
) : KeyValueStore {
    private val lock = java.util.concurrent.locks.ReentrantLock()
    private val stateFile = directory.resolve("plugin-state.json")
    private val keyFile = directory.resolve("plugin-secrets.key")
    private val temporaryKeyFile = directory.resolve("plugin-secrets.key.tmp")
    private val serializer = MapSerializer(String.serializer(), String.serializer())
    private var cachedMasterKey: ByteArray? = null

    /** The sync credentials' view of this store: three-state reads (ADR-0015 §11.15.1); the same instance, lock and cache. */
    fun secrets(): SyncSecretStore = DesktopSyncSecretStore(this, ioDispatcher)

    /** The lock of this process and, while it runs, of every process: a read or a read-modify-write is never interleaved. */
    private fun <T> locked(block: () -> T): T = lock.within {
        Files.createDirectories(directory)
        setOwnerOnly(directory, directory = true)
        val lockFile = directory.resolve("plugin-state.lock")
        if (!Files.exists(lockFile)) createOwnerOnly(lockFile)
        FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
            channel.lockWithin().use { block() }
        }
    }

    /** A read that tells missing, corrupt and unavailable apart; the master key is never created on this path. */
    fun readSecret(key: String): SecureRead = runCatching {
        locked {
            val values = readState()
            val value = values[key] ?: return@locked SecureRead.Missing
            if (!isSensitivePluginKey(key)) return@locked SecureRead.Present(value)
            if (!value.startsWith(ENCRYPTED_PREFIX)) {
                // A plain value of a sensitive key (an older build): protected now, best effort; it is the value either way.
                runCatching { writeState(values + (key to (ENCRYPTED_PREFIX + encrypt(value, masterKey(values))))) }
                return@locked SecureRead.Present(value)
            }
            val masterKey = resolveMasterKey(values, create = false) ?: return@locked SecureRead.Corrupt("The master key of the encrypted values is gone")
            SecureRead.Present(decrypt(value.removePrefix(ENCRYPTED_PREFIX), masterKey))
        }
    }.getOrElse(::classifyReadFailure)

    fun writeSecret(key: String, value: String) = secretWrite { putSync(key, value) }

    fun removeSecret(key: String) = secretWrite { removeSync(key) }

    private fun secretWrite(block: () -> Unit) {
        runCatching { locked(block) }
            .onFailure { throw SecureStorageUnavailableException("The desktop credential store could not be changed", it) }
    }

    private fun putSync(key: String, value: String) {
        val values = readState().toMutableMap()
        values[key] = if (isSensitivePluginKey(key)) ENCRYPTED_PREFIX + encrypt(value, masterKey(values)) else value
        writeState(values)
    }

    private fun removeSync(key: String) {
        val values = readState().toMutableMap()
        if (values.remove(key) != null) writeState(values)
    }

    override suspend fun getString(key: String): String? = runInterruptible(ioDispatcher) {
        locked {
            val values = readState()
            val value = values[key] ?: return@locked null
            if (!isSensitivePluginKey(key)) return@locked value
            if (value.startsWith(ENCRYPTED_PREFIX)) {
                val masterKey = masterKey(values)
                return@locked runCatching {
                    decrypt(value.removePrefix(ENCRYPTED_PREFIX), masterKey)
                }.onFailure { Log.warn("Storage", it) { "Decrypting a stored extension value failed" } }.getOrNull()
            }
            writeState(values + (key to (ENCRYPTED_PREFIX + encrypt(value, masterKey(values)))))
            value
        }
    }

    override suspend fun putString(key: String, value: String): Unit = runInterruptible(ioDispatcher) { locked { putSync(key, value) } }

    override suspend fun remove(key: String): Unit = runInterruptible(ioDispatcher) { locked { removeSync(key) } }

    private fun readState(): Map<String, String> {
        if (!Files.exists(stateFile)) return emptyMap()
        return runCatching {
            PluginJson.decodeFromString(serializer, Files.readString(stateFile, StandardCharsets.UTF_8))
        }.getOrElse { error ->
            throw IllegalStateException("Desktop plugin state could not be decoded safely.", error)
        }
    }

    private fun writeState(values: Map<String, String>) {
        Files.createDirectories(directory)
        setOwnerOnly(directory, directory = true)
        // A name of its own per write, created owner-only (a fixed name could be a planted link, and two writers would share it).
        val temporary = directory.resolve("plugin-state.json.${HexFormat.of().formatHex(ByteArray(TEMP_BYTES).also(secureRandom::nextBytes))}.tmp")
        createOwnerOnly(temporary)
        Files.writeString(temporary, PluginJson.encodeToString(serializer, values), StandardCharsets.UTF_8)
        moveAtomically(temporary, stateFile)
        setOwnerOnly(stateFile, directory = false)
    }

    private fun encrypt(value: String, masterKey: ByteArray): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(masterKey, "AES"))
        val ciphertext = cipher.doFinal(value.encodeToByteArray())
        val payload = ByteArray(1 + cipher.iv.size + ciphertext.size)
        payload[0] = cipher.iv.size.toByte()
        cipher.iv.copyInto(payload, 1)
        ciphertext.copyInto(payload, 1 + cipher.iv.size)
        return Base64.getEncoder().encodeToString(payload)
    }

    private fun decrypt(value: String, masterKey: ByteArray): String {
        val payload = Base64.getDecoder().decode(value)
        require(payload.isNotEmpty())
        val ivSize = payload[0].toInt() and 0xff
        require(ivSize in 12..32 && payload.size > 1 + ivSize)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(masterKey, "AES"),
            GCMParameterSpec(128, payload.copyOfRange(1, 1 + ivSize)),
        )
        return cipher.doFinal(payload.copyOfRange(1 + ivSize, payload.size)).decodeToString()
    }

    /** [create]: false on the read path, which never makes a new master key (a missing one is an answer, [SecureRead.Corrupt]); null then. */
    private fun masterKey(state: Map<String, String>): ByteArray = checkNotNull(resolveMasterKey(state, create = true))

    private fun resolveMasterKey(state: Map<String, String>, create: Boolean): ByteArray? {
        cachedMasterKey?.let { return it }
        val legacyKey = readLegacyMasterKey()
        val keychainKey = masterKeyStore.read()?.also(::requireValidMasterKey)
        val resolved = when {
            legacyKey != null -> migrateLegacyMasterKey(legacyKey, keychainKey, state)
            keychainKey != null -> keychainKey
            create -> ByteArray(MASTER_KEY_BYTES).also(secureRandom::nextBytes).also(::persistAndVerifyMasterKey)
            else -> null
        }
        return resolved?.also {
            requireValidMasterKey(it)
            cachedMasterKey = it
        }
    }

    private fun readLegacyMasterKey(): ByteArray? {
        val source = when {
            Files.exists(keyFile, LinkOption.NOFOLLOW_LINKS) -> keyFile
            Files.exists(temporaryKeyFile, LinkOption.NOFOLLOW_LINKS) -> temporaryKeyFile
            else -> return null
        }
        check(Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)) {
            "Refusing to follow a non-regular legacy desktop key file."
        }
        return runCatching {
            Base64.getDecoder().decode(Files.readString(source, StandardCharsets.US_ASCII).trim())
        }.getOrElse { error ->
            throw IllegalStateException("Legacy desktop master key could not be decoded.", error)
        }.also(::requireValidMasterKey)
    }

    private fun migrateLegacyMasterKey(
        legacyKey: ByteArray,
        keychainKey: ByteArray?,
        state: Map<String, String>,
    ): ByteArray {
        val encryptedValues = state.values
            .filter { it.startsWith(ENCRYPTED_PREFIX) }
            .map { it.removePrefix(ENCRYPTED_PREFIX) }
        val legacyDecryptsState = decryptsAll(encryptedValues, legacyKey)
        val keychainDecryptsState = keychainKey?.let { decryptsAll(encryptedValues, it) } == true

        val resolved = when {
            legacyDecryptsState -> {
                if (keychainKey == null || !keychainKey.contentEquals(legacyKey)) {
                    persistAndVerifyMasterKey(legacyKey)
                }
                legacyKey
            }

            keychainKey != null && keychainDecryptsState -> keychainKey
            else -> error("Neither the legacy file nor protected credential store can decrypt desktop plugin secrets.")
        }

        check(decryptsAll(encryptedValues, resolved)) {
            "Desktop plugin secrets were not decryptable after protected-store migration."
        }
        deleteLegacyMasterKeyFiles()
        return resolved
    }

    private fun persistAndVerifyMasterKey(masterKey: ByteArray) {
        requireValidMasterKey(masterKey)
        masterKeyStore.write(masterKey)
        val persisted = masterKeyStore.read()
        check(persisted != null && persisted.contentEquals(masterKey)) {
            "The protected credential store did not return the desktop master key after writing it."
        }
    }

    private fun decryptsAll(encryptedValues: List<String>, masterKey: ByteArray): Boolean =
        // A probe: whether this key opens every value; a value it cannot open answers false.
        encryptedValues.all { value -> runCatching { decrypt(value, masterKey) }.isSuccess }

    private fun requireValidMasterKey(masterKey: ByteArray) {
        require(masterKey.size == MASTER_KEY_BYTES) { "Desktop master key must be 256 bits." }
    }

    private fun deleteLegacyMasterKeyFiles() {
        Files.deleteIfExists(keyFile)
        Files.deleteIfExists(temporaryKeyFile)
    }

    private fun moveAtomically(source: Path, target: Path) {
        try {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            // Atomic moves are optional on this file system; a plain replace is enough.
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun createOwnerOnly(path: Path) {
        try {
            Files.createFile(path, PosixFilePermissions.asFileAttribute(setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)))
        } catch (_: UnsupportedOperationException) {
            Files.createFile(path)
        }
    }

    private fun setOwnerOnly(path: Path, directory: Boolean) {
        // File systems without POSIX permissions (Windows) cannot do this; the file stays as created.
        runCatching {
            Files.setPosixFilePermissions(
                path,
                if (directory) {
                    setOf(
                        PosixFilePermission.OWNER_READ,
                        PosixFilePermission.OWNER_WRITE,
                        PosixFilePermission.OWNER_EXECUTE,
                    )
                } else {
                    setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)
                },
            )
        }
    }

    companion object {
        private val instances = ConcurrentHashMap<Path, DesktopPluginKeyValueStore>()

        /** The one store of [directory]: the same path (normalized) is always the same instance. */
        fun forDirectory(
            directory: Path = DesktopAppDirectories.dataRoot,
            ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        ): DesktopPluginKeyValueStore = instances.computeIfAbsent(directory.toAbsolutePath().normalize()) { path ->
            DesktopPluginKeyValueStore(path, DesktopMasterKeyStoreFactory.create(path), SecureRandom(), ioDispatcher)
        }

        /** A store outside the registry, for tests (always over a temporary directory). */
        fun createForTest(
            directory: Path,
            masterKeyStore: DesktopMasterKeyStore = DesktopMasterKeyStoreFactory.create(directory),
            secureRandom: SecureRandom = SecureRandom(),
            ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        ): DesktopPluginKeyValueStore = DesktopPluginKeyValueStore(directory, masterKeyStore, secureRandom, ioDispatcher)

        /** What a failure while reading a credential means (ADR-0015 §11.15.1): a value that can never be read again is corrupt, anything else may pass. */
        fun classifyReadFailure(failure: Throwable): SecureRead = when {
            failure is AEADBadTagException || failure is javax.crypto.BadPaddingException || failure is IllegalArgumentException ->
                SecureRead.Corrupt("The stored value cannot be decrypted or decoded", failure)
            else -> SecureRead.Unavailable("The desktop credential store could not be read", failure)
        }

        private const val TEMP_BYTES = 8
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val ENCRYPTED_PREFIX = "enc:v1:"
        const val MASTER_KEY_BYTES = 32
    }
}
