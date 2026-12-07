package dev.shinsou.kmp.desktop

import dev.shinsou.kmp.logging.Log
import dev.shinsou.kmp.plugin.storage.PluginJson
import dev.shinsou.kmp.files.TransactionalKeyValueStore
import dev.shinsou.kmp.files.isWholeText
import dev.shinsou.kmp.plugin.storage.isSensitivePluginKey
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom
import java.util.HexFormat
import javax.crypto.AEADBadTagException
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException
import dev.shinsou.kmp.sync.v3.SecureRead
import dev.shinsou.kmp.sync.v3.SecureStorageUnavailableException
import dev.shinsou.kmp.sync.v3.SyncSecretStore
import dev.shinsou.kmp.files.DesktopAppDirectories

/**
 * Atomic, owner-only desktop persistence with AES-GCM protection for credential/token values. The app uses one instance per directory ([forDirectory]):
 * the plugins, the sync credentials and the ShuYue migration share its master-key cache (ADR-0015 §11.15.2). Every read and write, the credential ones
 * included, holds the state lock of the directory (a mutex of this process and an OS lock against other processes), so none can race another.
 */
internal class DesktopPluginKeyValueStore(
    private val directory: Path = DesktopAppDirectories.dataRoot,
    private val masterKeyStore: DesktopMasterKeyStore = DesktopMasterKeyStoreFactory.create(directory),
    private val secureRandom: SecureRandom = SecureRandom(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : TransactionalKeyValueStore {
    private val stateFile = directory.resolve("plugin-state.json")
    private val keyFile = directory.resolve("plugin-secrets.key")
    private val temporaryKeyFile = directory.resolve("plugin-secrets.key.tmp")
    private val serializer = MapSerializer(String.serializer(), String.serializer())
    private var cachedMasterKey: ByteArray? = null
    @Volatile
    private var cachedLockFile: Path? = null

    /** The sync credentials' view of this store: three-state reads (ADR-0015 §11.15.1); the same instance, state lock and cache. */
    fun secrets(): SyncSecretStore = DesktopSyncSecretStore(this)

    /** A read that tells missing, corrupt and unavailable apart; the master key is never created on this path. */
    @Suppress("SuspendFunSwallowedCancellation") // a CancellationException is rethrown below
    suspend fun readSecret(key: String): SecureRead = runCatching {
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
    }.getOrElse { failure -> if (failure is CancellationException) throw failure else classifyReadFailure(failure) }

    suspend fun writeSecret(key: String, value: String) = secretWrite { putSync(key, value) }

    suspend fun removeSecret(key: String) = secretWrite { removeSync(key) }

    @Suppress("SuspendFunSwallowedCancellation") // a CancellationException is rethrown below
    private suspend fun secretWrite(block: () -> Unit) {
        runCatching { locked(block) }.onFailure { failure ->
            if (failure is CancellationException) throw failure
            throw SecureStorageUnavailableException("The desktop credential store could not be changed", failure)
        }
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

    override suspend fun getString(key: String): String? = locked {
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

    override suspend fun putString(key: String, value: String): Unit = locked { putSync(key, value) }

    override suspend fun remove(key: String): Unit = locked { removeSync(key) }

    override suspend fun contains(key: String): Boolean = locked { key in readState() }

    override suspend fun <T> exclusive(block: suspend () -> T): T = withStateLock { block() }

    /**
     * Every read-modify-write of the state file holds [withStateLock], so two app processes (or
     * two stores on one directory) never lose each other's writes to different keys. Inside an
     * [exclusive] change, coroutines it started may run here at once: the monitor shared by every
     * store on the directory still keeps each read-modify-write whole. Once started it runs to the
     * end and reports what it did, so a value already on disk is never reported as lost to a
     * cancellation.
     */
    private suspend fun <T> locked(block: () -> T): T = withStateLock { lockFile ->
        val monitor = PROCESS_MONITORS.computeIfAbsent(lockFile) { Any() }
        withContext(NonCancellable) { withContext(ioDispatcher) { synchronized(monitor, block) } }
    }

    /**
     * Holds the state file exclusively: a mutex shared by every store on the same directory in this
     * process, then an OS lock on the lock file against other processes (the OS lock alone cannot
     * exclude this process: a second lock from the same JVM fails instead of waiting). Both are
     * keyed by the directory's real path, so two spellings of it (a symbolic link) share them.
     * Reentrant for the coroutine holding it and those it starts, while it holds it, also when another store's lock
     * was taken in between, so [exclusive] can read and write through this store. When its block
     * ends, the holder releases it only once no section that reentered is still running (one may
     * still nest until then), and none enters after that (a context kept past the release waits
     * like any other caller), so a section that reentered must never wait for its holder to end.
     * Locks of
     * several directories are only ever taken in the order of their lock files' paths: taking one
     * that sorts before a lock already held fails at once, where two callers taking the same two
     * in opposite orders would wait for each other forever.
     */
    private suspend fun <T> withStateLock(block: suspend (lockFile: Path) -> T): T {
        val lockFile = lockFile()
        val held = currentCoroutineContext()[HeldStateLocks]?.holds.orEmpty()
        val hold = held.firstOrNull { it.path == lockFile }
        if (hold != null && hold.enter()) {
            try {
                return block(lockFile)
            } finally {
                hold.exit()
            }
        }
        // Only holds not yet released count: a context kept past a release waits like any other caller.
        val holding = held.filter { it.path != lockFile && it.isActive() }
        check(holding.all { it.path < lockFile }) { "State locks of several directories must be taken in path order" }
        val mutex = PROCESS_LOCKS.computeIfAbsent(lockFile) { Mutex() }
        return mutex.withLock {
            var channel: FileChannel? = null
            try {
                // Runs to the end even when cancelled, so the channel holding the lock is always
                // known here and closed below: a lock left behind would fail every later call.
                withContext(NonCancellable + ioDispatcher) {
                    Files.createDirectories(directory)
                    setOwnerOnly(directory, directory = true)
                    val opened = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE)
                    channel = opened
                    setOwnerOnly(lockFile, directory = false)
                    opened.lock()
                }
                val own = StateHold(lockFile)
                try {
                    withContext(HeldStateLocks(holding + own)) { block(lockFile) }
                } finally {
                    withContext(NonCancellable) { own.release() }
                }
            } finally {
                // Closing the channel releases the OS lock.
                channel?.let { open -> withContext(NonCancellable + ioDispatcher) { open.close() } }
            }
        }
    }

    private suspend fun lockFile(): Path = cachedLockFile ?: withContext(NonCancellable + ioDispatcher) {
        Files.createDirectories(directory)
        setOwnerOnly(directory, directory = true)
        directory.toRealPath().resolve(LOCK_FILE_NAME)
    }.also { cachedLockFile = it }

    /** One acquisition of the state lock on [path]: counts the sections running through it. */
    private class StateHold(val path: Path) {
        private var active = true
        private var releasing = false
        private var entered = 0
        private val drained = CompletableDeferred<Unit>()

        /** Whether a section may reenter: until [release] has seen every section end. */
        @Synchronized
        fun enter(): Boolean {
            if (active) entered++
            return active
        }

        @Synchronized
        fun exit() {
            entered--
            if (releasing && entered == 0) {
                active = false
                drained.complete(Unit)
            }
        }

        @Synchronized
        fun isActive(): Boolean = active

        /** Ends the hold once no section runs through it; sections may still nest until then. */
        suspend fun release() {
            val done = synchronized(this) {
                releasing = true
                if (entered == 0) active = false
                entered == 0
            }
            if (!done) drained.await()
        }
    }

    /** The state locks the current coroutine holds; inherited by the coroutines it starts. */
    private class HeldStateLocks(val holds: List<StateHold>) : AbstractCoroutineContextElement(HeldStateLocks) {
        companion object Key : CoroutineContext.Key<HeldStateLocks>
    }

    /**
     * The stored values. One holding half of a character written as two (an emoji, escaped in the
     * file) cannot be stored as it is: it is unreadable, read as absent, and gone with the next write,
     * so it never blocks one or comes back as another value.
     */
    private fun readState(): Map<String, String> {
        if (!Files.exists(stateFile)) return emptyMap()
        val values = runCatching {
            PluginJson.decodeFromString(serializer, Files.readString(stateFile, StandardCharsets.UTF_8))
        }.getOrElse { error ->
            throw IllegalStateException("Desktop plugin state could not be decoded safely.", error)
        }
        val whole = values.filterValues(String::isWholeText)
        if (whole.size != values.size) Log.warn("Storage") { "Dropping ${values.size - whole.size} stored plugin value(s) that cannot be stored as they are" }
        return whole
    }

    private fun writeState(values: Map<String, String>) {
        Files.createDirectories(directory)
        setOwnerOnly(directory, directory = true)
        // A name of its own per write, created owner-only (a fixed name could be a planted link).
        val temporary = directory.resolve("plugin-state.json.${HexFormat.of().formatHex(ByteArray(TEMP_BYTES).also(secureRandom::nextBytes))}.tmp")
        createOwnerOnly(temporary)
        Files.writeString(temporary, PluginJson.encodeToString(serializer, values), StandardCharsets.UTF_8)
        moveAtomically(temporary, stateFile)
        setOwnerOnly(stateFile, directory = false)
    }

    private fun encrypt(value: String, masterKey: ByteArray): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(masterKey, "AES"))
        // Strict: half of a character is refused, never replaced by another one.
        val ciphertext = cipher.doFinal(value.encodeToByteArray(0, value.length, throwOnInvalidSequence = true))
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

    /**
     * Replaces [target] with [source] in one step. A file system without atomic moves fails the
     * write instead: a plain replace can leave no state file at all when it stops half way, and
     * the state file holds every extension's data. The old file is kept as it was.
     */
    private fun moveAtomically(source: Path, target: Path) {
        try {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (error: AtomicMoveNotSupportedException) {
            Files.deleteIfExists(source)
            throw IllegalStateException("This file system cannot replace the plugin state file atomically.", error)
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

        /** The one store of [directory] for the app: the same path (normalized) is always the same instance. */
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

        /** One mutex per lock file, shared by every store in this process. */
        private val PROCESS_LOCKS = ConcurrentHashMap<Path, Mutex>()
        /** One monitor per lock file: each read-modify-write of the state file holds it. */
        private val PROCESS_MONITORS = ConcurrentHashMap<Path, Any>()
        private const val LOCK_FILE_NAME = "plugin-state.lock"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val ENCRYPTED_PREFIX = "enc:v1:"
        const val MASTER_KEY_BYTES = 32
    }
}
