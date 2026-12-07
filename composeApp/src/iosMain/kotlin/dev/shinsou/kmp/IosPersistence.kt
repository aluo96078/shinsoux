package dev.shinsou.kmp

import dev.shinsou.kmp.concurrent.runCatchingCancellable
import dev.shinsou.kmp.data.AppSnapshot
import dev.shinsou.kmp.data.ShinsouRepository
import dev.shinsou.kmp.data.SnapshotFile
import dev.shinsou.kmp.data.WHOLE_JSON_SWITCH_FILE
import dev.shinsou.kmp.logging.Log
import dev.shinsou.kmp.plugin.storage.PluginJson
import dev.shinsou.kmp.sync.v3.SecretProtection
import dev.shinsou.kmp.sync.v3.SecureRead
import dev.shinsou.kmp.sync.v3.SecureStorageUnavailableException
import dev.shinsou.kmp.sync.v3.SyncSecretStore
import dev.shinsou.kmp.sync.v3.e2ee.SecureStorageCapability
import dev.shinsou.kmp.sync.v3.e2ee.SecureStorageStatus
import dev.shinsou.kmp.files.KeyValueStore
import dev.shinsou.kmp.plugin.storage.allowsIosKeychainPlaintextFallback
import dev.shinsou.kmp.plugin.storage.isSensitivePluginKey
import dev.shinsou.kmp.plugin.storage.migrateLegacySensitivePluginValues
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.COpaquePointerVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.set
import kotlinx.cinterop.value
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlin.experimental.ExperimentalNativeApi
import kotlin.text.CharacterCodingException
import platform.CoreFoundation.CFDictionaryCreate
import platform.CoreFoundation.CFTypeRefVar
import platform.CoreFoundation.kCFAllocatorDefault
import platform.CoreFoundation.kCFBooleanTrue
import platform.CoreFoundation.kCFTypeDictionaryKeyCallBacks
import platform.CoreFoundation.kCFTypeDictionaryValueCallBacks
import platform.Foundation.CFBridgingRelease
import platform.Foundation.CFBridgingRetain
import platform.Foundation.NSApplicationSupportDirectory
import platform.Foundation.NSData
import platform.Foundation.NSDate
import platform.Foundation.NSFileManager
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSString
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.NSUserDomainMask
import platform.Foundation.create
import platform.Foundation.dataUsingEncoding
import platform.Foundation.dataWithContentsOfFile
import platform.Foundation.timeIntervalSince1970
import platform.Foundation.writeToFile
import platform.Security.SecItemAdd
import platform.Security.SecItemCopyMatching
import platform.Security.SecItemDelete
import platform.Security.SecItemUpdate
import platform.Security.kSecAttrAccessible
import platform.Security.kSecAttrAccessibleAfterFirstUnlock
import platform.Security.kSecAttrAccount
import platform.Security.kSecAttrService
import platform.Security.kSecClass
import platform.Security.kSecClassGenericPassword
import platform.Security.kSecMatchLimit
import platform.Security.kSecMatchLimitOne
import platform.Security.kSecReturnData
import platform.Security.kSecValueData
import platform.Security.errSecItemNotFound
import platform.darwin.OSStatus
import kotlin.native.Platform

/** Durable iOS snapshot storage. Foundation's atomic write replaces the file as one transaction. */
@OptIn(ExperimentalForeignApi::class)
internal object IosSnapshotPersistence : SnapshotFile {
    private const val FILE_NAME = "shinsou-state.json"

    /**
     * The saved state; null when there is none, or it could not be decoded and was quarantined:
     * the caller tells a fresh install from a lost JSON by the hot state it finds (C3).
     */
    fun load(): AppSnapshot? {
        val encoded = try {
            readUtf8(IosApplicationPaths.file(FILE_NAME))
        } catch (error: InvalidPersistedUtf8Exception) {
            Log.warnKindOnly("Storage", error) { "Saved app state was not valid UTF-8; quarantining it and starting empty" }
            quarantineCorruptSnapshot()
            null
        } ?: return null
        return try {
            ShinsouRepository.decodeSnapshot(encoded)
        } catch (logged: Exception) {
            // Validation and serialization failures indicate an unusable snapshot. Do not treat
            // VM/runtime failures (for example OOM) as corruption and move valid user data away.
            Log.warn("Storage", logged) { "Saved app state could not be decoded; quarantining it and starting empty" }
            quarantineCorruptSnapshot()
            null
        }
    }

    override fun save(json: String) {
        writeUtf8(IosApplicationPaths.file(FILE_NAME), json)
    }

    /**
     * C3 (docs/architecture/0007 §6.3.5): `shinsou-state.json<suffix>`, left out of device backups.
     * Foundation's atomic write goes through a temporary file, so a copy cut short is never there
     * under its name.
     */
    override fun keepCopy(suffix: String, replace: Boolean): Boolean {
        val source = IosApplicationPaths.file(FILE_NAME)
        val copy = IosApplicationPaths.file(FILE_NAME + suffix)
        val manager = NSFileManager.defaultManager
        if ((!replace && manager.fileExistsAtPath(copy)) || !manager.fileExistsAtPath(source)) return true
        val data = NSData.dataWithContentsOfFile(source)
        val copied = data != null && data.writeToFile(copy, atomically = true)
        if (copied) {
            platform.Foundation.NSURL.fileURLWithPath(copy)
                .setResourceValue(true, forKey = platform.Foundation.NSURLIsExcludedFromBackupKey, error = null)
        } else {
            Log.warn("Storage") { "Copying the app state to $FILE_NAME$suffix failed" }
        }
        return copied
    }

    /** The C3 off-switch: a file named [WHOLE_JSON_SWITCH_FILE] beside the state file. */
    fun wholeJsonRequested(): Boolean =
        NSFileManager.defaultManager.fileExistsAtPath(IosApplicationPaths.file(WHOLE_JSON_SWITCH_FILE))

    private fun quarantineCorruptSnapshot() {
        quarantineCorruptFile(
            source = IosApplicationPaths.file(FILE_NAME),
            destinationPrefix = "shinsou-state",
        )
    }
}

/**
 * File-backed plugin state with Keychain routing for credentials, cookies, OAuth tokens and secrets.
 * Existing sensitive values in the plain store are migrated to Keychain on first access.
 */
@OptIn(ExperimentalForeignApi::class)
public class IosPluginKeyValueStore : KeyValueStore {
    override suspend fun getString(key: String): String? = IosPluginState.mutex.withLock {
        ensureSensitiveValuesMigratedLocked()
        if (!isSensitivePluginKey(key) || IosPluginState.keychainUnavailable) {
            return@withLock plainValuesLocked()[key]
        }
        try {
            secureValueLocked(key)
        } catch (error: Throwable) {
            if (!markKeychainUnavailable(error)) throw error
            plainValuesLocked()[key]
        }
    }

    override suspend fun putString(key: String, value: String): Unit = IosPluginState.mutex.withLock {
        // A cancelled UI request must not split the Keychain mutation, cache publication and
        // legacy-file cleanup into different observable states.
        withContext(NonCancellable) {
            ensureSensitiveValuesMigratedLocked()
            val current = plainValuesLocked()
            if (isSensitivePluginKey(key)) {
                if (!IosPluginState.keychainUnavailable) {
                    try {
                        writeSecureValueLocked(key, value)
                        if (key in current) persistPlainValuesLocked(current - key)
                        return@withContext
                    } catch (error: Throwable) {
                        if (!markKeychainUnavailable(error)) throw error
                    }
                }
                // See the IosPluginState.keychainUnavailable comment below. This is intentionally
                // a graceful fallback for unsigned simulator/debug builds, not the release path.
                if (current[key] != value) persistPlainValuesLocked(current + (key to value))
            } else {
                if (current[key] != value) persistPlainValuesLocked(current + (key to value))
                if (!IosPluginState.keychainUnavailable) {
                    try {
                        deleteSecureValueLocked(key)
                    } catch (error: Throwable) {
                        if (!markKeychainUnavailable(error)) throw error
                    }
                }
            }
        }
    }

    override suspend fun remove(key: String): Unit = IosPluginState.mutex.withLock {
        withContext(NonCancellable) {
            ensureSensitiveValuesMigratedLocked()
            if (!IosPluginState.keychainUnavailable) {
                try {
                    deleteSecureValueLocked(key)
                } catch (error: Throwable) {
                    if (!markKeychainUnavailable(error)) throw error
                }
            }
            val current = plainValuesLocked()
            if (key in current) persistPlainValuesLocked(current - key)
        }
    }

    /** A present null entry is the process-level sentinel for a confirmed missing Keychain item. */
    private suspend fun secureValueLocked(key: String): String? {
        val cached = IosPluginState.secureValues
        if (key in cached) return cached[key]

        // Publish the result (including a miss) before returning to a possibly cancelled caller.
        return withContext(NonCancellable + Dispatchers.Default) {
            val value = IosKeychain.get(key)
            IosPluginState.secureValues = IosPluginState.secureValues + (key to value)
            value
        }
    }

    private suspend fun writeSecureValueLocked(key: String, value: String) {
        val cached = IosPluginState.secureValues
        if (key in cached && cached[key] == value) return
        onStorageDispatcher { IosKeychain.set(key, value) }
        IosPluginState.secureValues = IosPluginState.secureValues + (key to value)
    }

    private suspend fun deleteSecureValueLocked(key: String) {
        val cached = IosPluginState.secureValues
        if (key in cached && cached[key] == null) return
        onStorageDispatcher { IosKeychain.delete(key) }
        IosPluginState.secureValues = IosPluginState.secureValues + (key to null)
    }

    /**
     * Loads and decodes the plain store once per process. Cache snapshots are immutable and every
     * access is guarded by [IosPluginState.mutex], so dispatcher hops never expose a mutable native
     * collection across workers.
     */
    private suspend fun plainValuesLocked(): Map<String, String> {
        IosPluginState.plainValues?.let { return it }
        val loaded: Map<String, String> = onStorageDispatcher {
            val encoded = try {
                readUtf8(IosPluginState.statePath)
            } catch (error: InvalidPersistedUtf8Exception) {
                Log.warnKindOnly("Storage", error) { "Saved plugin state was not valid UTF-8; quarantining it" }
                quarantineCorruptFile(IosPluginState.statePath, "plugin-state")
                null
            }
            if (encoded == null) {
                emptyMap()
            } else {
                try {
                    PluginJson.decodeFromString(IosPluginState.serializer, encoded)
                } catch (logged: Exception) {
                    // Keep the original bytes recoverable. Returning an empty map without moving
                    // them would let the next ordinary preference write erase the only copy.
                    Log.warn("Storage", logged) { "Saved plugin state could not be decoded; quarantining it" }
                    quarantineCorruptFile(IosPluginState.statePath, "plugin-state")
                    emptyMap()
                }
            }
        }.toMap()
        IosPluginState.plainValues = loaded
        return loaded
    }

    /** Writes before publishing the new cache snapshot, preserving the store's atomic semantics. */
    private suspend fun persistPlainValuesLocked(values: Map<String, String>) {
        val snapshot = values.toMap()
        // A cancelled UI operation must not leave a successfully replaced file paired with the
        // previous in-memory snapshot. Publish both sides of the commit in one non-cancellable hop.
        withContext(NonCancellable + Dispatchers.Default) {
            val encoded = PluginJson.encodeToString(IosPluginState.serializer, snapshot)
            writeUtf8(IosPluginState.statePath, encoded)
            IosPluginState.plainValues = snapshot
        }
    }

    /**
     * Sweeps the complete legacy file on the first store operation. The original file is rewritten
     * only after every sensitive Keychain value is present and has been verified by a read-back.
     */
    private suspend fun ensureSensitiveValuesMigratedLocked() {
        if (IosPluginState.sensitiveMigrationChecked) return
        // Migration may write several Keychain entries and then rewrite the plain snapshot. Once
        // it starts, finish that transaction even if the initiating screen leaves composition.
        withContext(NonCancellable) {
            val original = plainValuesLocked()
            if (IosPluginState.keychainUnavailable) {
                IosPluginState.sensitiveMigrationChecked = true
                return@withContext
            }
            val migration = try {
                onStorageDispatcher {
                    val migratedSecureValues = mutableMapOf<String, String?>()
                    val remaining = migrateLegacySensitivePluginValues(
                        plainValues = original,
                        readSecure = { key ->
                            IosKeychain.get(key).also { migratedSecureValues[key] = it }
                        },
                        writeSecure = IosKeychain::set,
                    )
                    remaining to migratedSecureValues.toMap()
                }
            } catch (error: Throwable) {
                if (!markKeychainUnavailable(error)) throw error
                // Do not rewrite the legacy file after a partial migration. Keeping the original
                // values allows the file-backed fallback above to continue serving the app.
                IosPluginState.sensitiveMigrationChecked = true
                return@withContext
            }
            val (remaining, migratedSecureValues) = migration
            if (remaining != original) persistPlainValuesLocked(remaining)
            // Every migration read is now authoritative, including confirmed missing entries.
            IosPluginState.secureValues = IosPluginState.secureValues + migratedSecureValues
            IosPluginState.sensitiveMigrationChecked = true
        }
    }

    @OptIn(ExperimentalNativeApi::class)
    private fun markKeychainUnavailable(error: Throwable): Boolean {
        if (error !is IosKeychainException || error.status != ERR_SEC_MISSING_ENTITLEMENT) return false
        if (!allowsIosKeychainPlaintextFallback(isIosSimulatorBuild, Platform.isDebugBinary)) {
            return false
        }
        IosPluginState.keychainUnavailable = true
        return true
    }
}

/**
 * Whether E2EE keys may be kept here (ADR-0015 §4.1): only while the Keychain works. An unsigned
 * simulator or debug build falls back to the plain file, which [IosPluginKeyValueStore] records in
 * [IosPluginState.keychainUnavailable]; a key must not end up there.
 */
internal class IosSecureStorageCapability(private val store: KeyValueStore) : SecureStorageCapability {
    override suspend fun status(): SecureStorageStatus {
        // A sensitive key makes the store try the Keychain; a failure there sets the flag (or throws).
        val probed = runCatching {
            store.putString(PROBE_KEY, "1")
            store.remove(PROBE_KEY)
        }
        return when {
            // A probe that failed says nothing about what the Keychain can do (locked, not yet unlocked since boot): the question is asked again.
            probed.isFailure -> SecureStorageStatus.Unavailable("The iOS Keychain could not be used just now")
            IosPluginState.keychainUnavailable -> SecureStorageStatus.Unsupported("The iOS Keychain is not available in this build")
            else -> SecureStorageStatus.Supported
        }
    }

    private companion object {
        const val PROBE_KEY = "sync.v3.e2ee.credential.probe"
    }
}

/**
 * The sync credentials on iOS (ADR-0015 §11.15.1): the Keychain items of [IosPluginKeyValueStore] (same service, account = key; raw UTF-8 bytes), read
 * with three outcomes (`errSecItemNotFound` is missing, `errSecDecode` is corrupt, every other status is unavailable). Where the Keychain has no
 * entitlement (an unsigned simulator or debug build) the plugin store's plain file is used, as it always did, and [protection] says so.
 */
internal class IosSyncSecretStore(
    private val keychain: IosSyncKeychainApi = SecurityFrameworkIosSyncKeychainApi(service = PLUGIN_SERVICE),
    private val fallback: KeyValueStore = IosPluginKeyValueStore(),
) : SyncSecretStore {
    override val protection: SecretProtection
        get() = if (IosPluginState.keychainUnavailable) SecretProtection.PlainFile else SecretProtection.Protected

    override suspend fun read(key: String): SecureRead {
        if (!isSensitivePluginKey(key) || IosPluginState.keychainUnavailable) return plainRead(key)
        return when (val result = withContext(Dispatchers.Default) { keychain.read(key) }) {
            is IosSyncKeychainReadResult.Value -> strictUtf8(result.bytes)
            // An older build kept it in the plain file until the first access moved it: the plugin store does that move.
            IosSyncKeychainReadResult.Missing -> plainRead(key)
            is IosSyncKeychainReadResult.Corrupt -> SecureRead.Corrupt("Keychain status ${result.status}")
            is IosSyncKeychainReadResult.Unavailable ->
                if (fallsBack(result.status)) plainRead(key) else SecureRead.Unavailable("Keychain status ${result.status}")
        }
    }

    override suspend fun write(key: String, value: String) {
        if (IosPluginState.keychainUnavailable) return fallbackWrite(key, value)
        when (val result = withContext(Dispatchers.Default) { keychain.write(key, value.encodeToByteArray()) }) {
            IosSyncKeychainMutationResult.Success -> Unit
            is IosSyncKeychainMutationResult.Unavailable ->
                if (fallsBack(result.status)) fallbackWrite(key, value) else throw SecureStorageUnavailableException("Keychain status ${result.status}")
            is IosSyncKeychainMutationResult.Corrupt -> throw SecureStorageUnavailableException("Keychain status ${result.status}")
        }
    }

    override suspend fun remove(key: String) {
        if (!IosPluginState.keychainUnavailable) {
            val status = when (val result = withContext(Dispatchers.Default) { keychain.delete(key) }) {
                IosSyncKeychainMutationResult.Success -> null
                is IosSyncKeychainMutationResult.Unavailable -> result.status.takeUnless(::fallsBack)
                is IosSyncKeychainMutationResult.Corrupt -> result.status
            }
            if (status != null) throw SecureStorageUnavailableException("Keychain status $status")
        }
        runCatchingCancellable { fallback.remove(key) }
            .onFailure { if (IosPluginState.keychainUnavailable) throw SecureStorageUnavailableException("The plain state could not be changed", it) }
    }

    private suspend fun plainRead(key: String): SecureRead = runCatchingCancellable { fallback.getString(key) }
        .fold({ value -> value?.let(SecureRead::Present) ?: SecureRead.Missing }, { SecureRead.Unavailable("The plugin state could not be read", it) })

    private suspend fun fallbackWrite(key: String, value: String) {
        runCatchingCancellable { fallback.putString(key, value) }
            .onFailure { throw SecureStorageUnavailableException("The plugin state could not be written", it) }
    }

    /** The missing entitlement of an unsigned simulator or debug build: the plain file, as the plugin store does. */
    private fun fallsBack(status: OSStatus): Boolean = iosKeychainFallsBack(status)

    internal companion object {
        const val PLUGIN_SERVICE = "dev.aluo.shinsoux.plugin-state"
    }
}

/** The bytes of a Keychain item as text: invalid UTF-8 is corrupt (it can never be read again), not a value with replacement characters. */
internal fun strictUtf8(bytes: ByteArray): SecureRead = try {
    SecureRead.Present(bytes.decodeToString(throwOnInvalidSequence = true))
} catch (failure: CharacterCodingException) {
    SecureRead.Corrupt("The stored value is not valid UTF-8", failure)
}

/**
 * The one decision for "the Keychain has no entitlement here" (an unsigned simulator or debug build): then everything that would use the Keychain uses the
 * plain file instead, and the state says so ([IosPluginState.keychainUnavailable]). Used by the credentials, the installation record and its older sources.
 */
@OptIn(ExperimentalNativeApi::class)
internal fun iosKeychainFallsBack(status: OSStatus): Boolean {
    if (status != ERR_SEC_MISSING_ENTITLEMENT || !allowsIosKeychainPlaintextFallback(isIosSimulatorBuild, Platform.isDebugBinary)) return false
    IosPluginState.keychainUnavailable = true
    return true
}

/** Shared by every adapter instance so reopening a composition cannot reparse the package store. */
private object IosPluginState {
    val mutex = Mutex()
    val serializer = MapSerializer(String.serializer(), String.serializer())
    val statePath: String by lazy { IosApplicationPaths.file("plugin-state.json") }
    var plainValues: Map<String, String>? = null
    // Null values are deliberate cached misses. containsKey() distinguishes them from not loaded.
    var secureValues: Map<String, String?> = emptyMap()
    var sensitiveMigrationChecked: Boolean = false

    // Simulator debug builds may not have an application-identifier entitlement. In that
    // environment Security.framework returns errSecMissingEntitlement (-34018) for every
    // Keychain operation. The compile-time target + debug-binary gate in markKeychainUnavailable
    // keeps the compatibility store unreachable from every device or release binary.
    var keychainUnavailable: Boolean = false
}

private suspend inline fun <T> onStorageDispatcher(crossinline block: () -> T): T =
    withContext(Dispatchers.Default) { block() }

@OptIn(ExperimentalForeignApi::class)
private object IosApplicationPaths {
    private val directory: String by lazy {
        val support = NSSearchPathForDirectoriesInDomains(
            NSApplicationSupportDirectory,
            NSUserDomainMask,
            true,
        ).firstOrNull() as? String ?: error("Application Support directory is unavailable")
        val path = "$support/Shinsou"
        check(
            NSFileManager.defaultManager.createDirectoryAtPath(
                path,
                withIntermediateDirectories = true,
                attributes = null,
                error = null,
            ),
        ) { "Unable to create the Shinsou X application support directory" }
        path
    }

    fun file(name: String): String = "$directory/$name"
}

@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
private fun readUtf8(path: String): String? {
    val data = NSData.dataWithContentsOfFile(path) ?: run {
        if (NSFileManager.defaultManager.fileExistsAtPath(path)) {
            error("Unable to read persisted data: $path")
        }
        return null
    }
    @Suppress("CAST_NEVER_SUCCEEDS")
    return NSString.create(data, NSUTF8StringEncoding) as? String
        ?: throw InvalidPersistedUtf8Exception(path)
}

private class InvalidPersistedUtf8Exception(path: String) :
    IllegalStateException("Persisted data is not valid UTF-8: $path")

@OptIn(ExperimentalForeignApi::class)
private fun quarantineCorruptFile(source: String, destinationPrefix: String) {
    val manager = NSFileManager.defaultManager
    if (!manager.fileExistsAtPath(source)) return
    val timestamp = (NSDate().timeIntervalSince1970 * 1_000.0).toLong()
    check(
        manager.moveItemAtPath(
            source,
            toPath = IosApplicationPaths.file("$destinationPrefix.corrupt-$timestamp.json"),
            error = null,
        ),
    ) { "Unable to quarantine corrupt persisted data: $source" }
}

@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
private fun writeUtf8(path: String, value: String) {
    val data = NSString.create(string = value).dataUsingEncoding(NSUTF8StringEncoding)
        ?: error("Unable to encode persisted Shinsou X data")
    check(data.writeToFile(path, atomically = true)) { "Unable to persist Shinsou X data" }
}

@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
private object IosKeychain {
    private const val SERVICE = "dev.aluo.shinsoux.plugin-state"
    private const val ERR_SEC_SUCCESS: OSStatus = 0

    fun set(account: String, value: String) {
        val data = NSString.create(string = value).dataUsingEncoding(NSUTF8StringEncoding)
            ?: error("Unable to encode Keychain value")
        val serviceRef = CFBridgingRetain(NSString.create(string = SERVICE))
        val accountRef = CFBridgingRetain(NSString.create(string = account))
        val dataRef = CFBridgingRetain(data)
        try {
            memScoped {
                val identity = dictionary(
                    keys = arrayOf(kSecClass, kSecAttrService, kSecAttrAccount),
                    values = arrayOf(kSecClassGenericPassword, serviceRef, accountRef),
                )
                val update = dictionary(
                    keys = arrayOf(kSecValueData, kSecAttrAccessible),
                    values = arrayOf(dataRef, kSecAttrAccessibleAfterFirstUnlock),
                )
                val updateStatus = try {
                    SecItemUpdate(identity, update)
                } finally {
                    CFBridgingRelease(update)
                    CFBridgingRelease(identity)
                }
                if (updateStatus == ERR_SEC_SUCCESS) {
                    return@memScoped
                }
                requireStatus(updateStatus, "update", allowNotFound = true)

                val insert = dictionary(
                    keys = arrayOf(
                        kSecClass,
                        kSecAttrService,
                        kSecAttrAccount,
                        kSecValueData,
                        kSecAttrAccessible,
                    ),
                    values = arrayOf(
                        kSecClassGenericPassword,
                        serviceRef,
                        accountRef,
                        dataRef,
                        kSecAttrAccessibleAfterFirstUnlock,
                    ),
                )
                val status = try {
                    SecItemAdd(insert, null)
                } finally {
                    CFBridgingRelease(insert)
                }
                requireStatus(status, "write")
            }
        } finally {
            CFBridgingRelease(serviceRef)
            CFBridgingRelease(accountRef)
            CFBridgingRelease(dataRef)
        }
    }

    fun get(account: String): String? {
        val serviceRef = CFBridgingRetain(NSString.create(string = SERVICE))
        val accountRef = CFBridgingRetain(NSString.create(string = account))
        try {
            return memScoped {
                val result = alloc<CFTypeRefVar>()
                val query = dictionary(
                    keys = arrayOf(kSecClass, kSecAttrService, kSecAttrAccount, kSecReturnData, kSecMatchLimit),
                    values = arrayOf(kSecClassGenericPassword, serviceRef, accountRef, kCFBooleanTrue, kSecMatchLimitOne),
                )
                val status = try {
                    SecItemCopyMatching(query, result.ptr)
                } finally {
                    CFBridgingRelease(query)
                }
                if (status == errSecItemNotFound) return@memScoped null
                requireStatus(status, "read")
                val resultValue = result.value ?: error("Keychain read returned no value")
                val data = CFBridgingRelease(resultValue) as? NSData
                    ?: error("Keychain read returned an invalid value")
                @Suppress("CAST_NEVER_SUCCEEDS")
                NSString.create(data, NSUTF8StringEncoding) as? String
                    ?: error("Keychain value is not valid UTF-8")
            }
        } finally {
            CFBridgingRelease(serviceRef)
            CFBridgingRelease(accountRef)
        }
    }

    fun delete(account: String) {
        val serviceRef = CFBridgingRetain(NSString.create(string = SERVICE))
        val accountRef = CFBridgingRetain(NSString.create(string = account))
        try {
            memScoped {
                val query = dictionary(
                    keys = arrayOf(kSecClass, kSecAttrService, kSecAttrAccount),
                    values = arrayOf(kSecClassGenericPassword, serviceRef, accountRef),
                )
                val status = try {
                    SecItemDelete(query)
                } finally {
                    CFBridgingRelease(query)
                }
                requireStatus(status, "delete", allowNotFound = true)
            }
        } finally {
            CFBridgingRelease(serviceRef)
            CFBridgingRelease(accountRef)
        }
    }

    private fun kotlinx.cinterop.MemScope.dictionary(
        keys: Array<*>,
        values: Array<*>,
    ): platform.CoreFoundation.CFDictionaryRef? {
        val keyPointers = allocArray<COpaquePointerVar>(keys.size)
        val valuePointers = allocArray<COpaquePointerVar>(values.size)
        for (index in keys.indices) {
            keyPointers[index] = keys[index] as kotlinx.cinterop.COpaquePointer?
            valuePointers[index] = values[index] as kotlinx.cinterop.COpaquePointer?
        }
        return CFDictionaryCreate(
            kCFAllocatorDefault,
            keyPointers,
            valuePointers,
            keys.size.convert(),
            kCFTypeDictionaryKeyCallBacks.ptr,
            kCFTypeDictionaryValueCallBacks.ptr,
        )
    }

    private fun requireStatus(status: OSStatus, operation: String, allowNotFound: Boolean = false) {
        if (status == ERR_SEC_SUCCESS || (allowNotFound && status == errSecItemNotFound)) return
        throw IosKeychainException(status, operation)
    }
}

private class IosKeychainException(
    val status: OSStatus,
    operation: String,
) : IllegalStateException("Keychain $operation failed with status $status")

private const val ERR_SEC_MISSING_ENTITLEMENT: OSStatus = -34018

/**
 * Where offline translation models are kept (ADR-0004): beside the app's data, so the system does
 * not purge them like a cache, but left out of device backups, since they are large and can be
 * downloaded again.
 */
@OptIn(ExperimentalForeignApi::class)
internal fun iosTranslationModelDirectory(): String {
    val path = IosApplicationPaths.file("translation-models")
    NSFileManager.defaultManager.createDirectoryAtPath(path, withIntermediateDirectories = true, attributes = null, error = null)
    platform.Foundation.NSURL.fileURLWithPath(path, isDirectory = true)
        .setResourceValue(true, forKey = platform.Foundation.NSURLIsExcludedFromBackupKey, error = null)
    return path
}
