package dev.shinsou.kmp.desktop

import dev.shinsou.kmp.files.DesktopAppDirectories
import dev.shinsou.kmp.files.DesktopPlatform
import dev.shinsou.kmp.sync.v3.SecretProtection
import dev.shinsou.kmp.sync.v3.SecureRead
import dev.shinsou.kmp.sync.v3.SecureStorageUnavailableException
import dev.shinsou.kmp.sync.v3.SyncSecretStore
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.file.FileAlreadyExistsException
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom
import java.util.HexFormat
import java.util.concurrent.ConcurrentHashMap

/** macOS and Windows: the sync credentials go through the one [DesktopPluginKeyValueStore] of the data directory (master key in the Keychain or DPAPI). */
internal class DesktopSyncSecretStore(
    private val store: DesktopPluginKeyValueStore,
    private val ioDispatcher: CoroutineDispatcher,
) : SyncSecretStore {
    override val protection: SecretProtection = SecretProtection.Protected

    override suspend fun read(key: String): SecureRead = runInterruptible(ioDispatcher) { store.readSecret(key) }

    override suspend fun write(key: String, value: String): Unit = runInterruptible(ioDispatcher) { store.writeSecret(key, value) }

    override suspend fun remove(key: String): Unit = runInterruptible(ioDispatcher) { store.removeSecret(key) }
}

/** Which [SyncSecretStore] a desktop gets (ADR-0015 §11.15.6). */
internal object DesktopSyncSecrets {
    fun create(platform: DesktopPlatform, pluginStore: DesktopPluginKeyValueStore, directory: Path = DesktopAppDirectories.dataRoot): SyncSecretStore =
        when (platform) {
            DesktopPlatform.MAC_OS, DesktopPlatform.WINDOWS -> pluginStore.secrets()
            DesktopPlatform.LINUX, DesktopPlatform.OTHER -> PlainFileSyncSecretStore.forDirectory(directory.resolve("sync-credentials"))
        }
}

/**
 * Where there is no system store (Linux): the sync credentials in a file only the current user can read (directory 0700, file 0600, written through a
 * temporary file of its own and an atomic rename). One instance per path, a process lock and a file lock around every access (ADR-0015 §11.15.6).
 * End-to-end encryption does not store its key here ([SecretProtection.PlainFile]).
 */
internal class PlainFileSyncSecretStore private constructor(
    private val directory: Path,
    private val ioDispatcher: CoroutineDispatcher,
) : SyncSecretStore {
    override val protection: SecretProtection = SecretProtection.PlainFile

    private val lock = java.util.concurrent.locks.ReentrantLock()
    private val file = directory.resolve("credentials.json")
    private val serializer = MapSerializer(String.serializer(), String.serializer())
    private val random = SecureRandom()

    override suspend fun read(key: String): SecureRead = runInterruptible(ioDispatcher) {
        runCatching { locked { readLocked(key) } }.getOrElse { SecureRead.Unavailable("The credential file could not be read", it) }
    }

    private fun readLocked(key: String): SecureRead {
        val bytes = readVerified() ?: return SecureRead.Missing
        val decoded = decode(bytes)
        return when {
            decoded.values == null -> SecureRead.Corrupt("credentials.json cannot be decoded")
            else -> decoded.values[key]?.let(SecureRead::Present) ?: SecureRead.Missing
        }
    }

    override suspend fun write(key: String, value: String): Unit = change { it + (key to value) }

    override suspend fun remove(key: String): Unit = change { it - key }

    private suspend fun change(transform: (Map<String, String>) -> Map<String, String>): Unit = runInterruptible(ioDispatcher) {
        runCatching { locked { rewrite(transform) } }
            .onFailure { throw SecureStorageUnavailableException("The credential file could not be changed", it) }
    }

    private fun rewrite(transform: (Map<String, String>) -> Map<String, String>) {
        // A file that cannot be decoded holds nothing but sync credentials: it is replaced.
        // Only a file that is certainly corrupt (not UTF-8, not JSON) is replaced; an I/O failure while reading it propagates and nothing is written.
        // The same open-and-verify path as a read: a file that fails verification (type, owner, permissions) is not written either.
        val updated = transform(readVerified()?.let { decode(it).values }.orEmpty())
        val temporary = directory.resolve("credentials.json.${HexFormat.of().formatHex(ByteArray(TEMP_BYTES).also(random::nextBytes))}.tmp")
        try {
            // One call creates the file (it must not exist, no link is followed) with its 0600 attributes; the bytes are written until nothing is left.
            val attributes = runCatching { PosixFilePermissions.asFileAttribute(setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)) }.getOrNull()
            val options = setOf(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)
            val channel = if (attributes != null) Files.newByteChannel(temporary, options, attributes) else Files.newByteChannel(temporary, options)
            channel.use {
                val buffer = ByteBuffer.wrap(Json.encodeToString(serializer, updated).toByteArray(StandardCharsets.UTF_8))
                while (buffer.hasRemaining()) it.write(buffer)
                (it as? FileChannel)?.force(true)
            }
            // No non-atomic fallback: a file system that cannot move atomically leaves the old file as it is (unavailable).
            try {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (unsupported: AtomicMoveNotSupportedException) {
                throw java.io.IOException("The file system cannot replace the credential file atomically", unsupported)
            }
        } finally {
            // This attempt's temporary file never stays behind (after a successful move there is nothing to delete).
            runCatching { Files.deleteIfExists(temporary) }
        }
    }

    /** The file's content; [Decoded.values] is null only when the bytes are certainly corrupt. A read failure is thrown (an I/O error says nothing about the content). */
    private class Decoded(val values: Map<String, String>?)

    private fun decode(bytes: ByteArray): Decoded {
        val text = try {
            StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
            return Decoded(null)
        }
        return Decoded(runCatching { Json.decodeFromString(serializer, text) }.getOrNull())
    }

    /**
     * The one way the credential file is read (by a read and by a rewrite). **JVM limit:** there is no `openat` against a directory handle and no `fstat` on a
     * channel in the JDK, so the closest available is used: the file is opened without following links (`O_NOFOLLOW`), and its type, owner and permissions are
     * read from the path **before and after** the open and the file identity (`fileKey`, device and inode) must be the same both times, so what was verified
     * is the file that was opened; the directory holding it is verified the same way on every access ([prepareDirectory]), and a rewrite goes through a new
     * `O_EXCL` 0600 temporary file in that directory and an atomic rename. Only a file that is not there ([NoSuchFileException]) is missing (null); every other
     * failure, a failed verification included, is an `IOException` for the caller (unavailable, and no write).
     */
    private fun readVerified(): ByteArray? {
        // Only the first look can say "not there". A file that vanishes after it was seen (a path change while it is being opened) is a failure, never an empty start.
        val before = try {
            verifiedAttributes()
        } catch (_: java.nio.file.NoSuchFileException) {
            return null
        }
        try {
            narrow(file, directory = false)
            return Files.newByteChannel(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { channel ->
                val after = verifiedAttributes()
                if (before.fileKey() != after.fileKey()) throw java.io.IOException("The credential file changed while it was opened")
                val out = java.io.ByteArrayOutputStream()
                val buffer = ByteBuffer.allocate(READ_CHUNK)
                while (channel.read(buffer) >= 0) {
                    out.write(buffer.array(), 0, buffer.position())
                    buffer.clear()
                }
                out.toByteArray()
            }
        } catch (gone: java.nio.file.NoSuchFileException) {
            throw java.io.IOException("The credential file disappeared while it was being read", gone)
        }
    }

    /** Type (a plain file) and owner (this user) of the credential file, read without following links; anything else is an `IOException`. */
    private fun verifiedAttributes(): java.nio.file.attribute.BasicFileAttributes {
        val attributes = Files.readAttributes(file, java.nio.file.attribute.BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        if (!attributes.isRegularFile) throw java.io.IOException("The credential file is not a plain file")
        if (Files.getOwner(file, LinkOption.NOFOLLOW_LINKS).name != System.getProperty("user.name")) throw java.io.IOException("The credential file belongs to another user")
        return attributes
    }

    private fun <T> locked(block: () -> T): T = lock.within {
        prepareDirectory()
        val lockFile = directory.resolve("credentials.lock")
        createOwnerOnly(lockFile)
        FileChannel.open(lockFile, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS).use { channel -> channel.lockWithin().use { block() } }
    }

    /** Created 0700; an existing one must be a real directory of this user (never a link), and is narrowed to 0700. */
    private fun prepareDirectory() {
        if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
            Files.createDirectories(directory.parent)
            try {
                Files.createDirectory(directory, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
            } catch (_: FileAlreadyExistsException) {
                // Somebody (another process) made it first: it is validated like any existing one below.
            } catch (_: UnsupportedOperationException) {
                Files.createDirectory(directory)
            }
        }
        requireOwnDirectory()
        narrow(directory, directory = true)
    }

    private fun requireOwnDirectory() {
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) throw java.io.IOException("The credential directory is not a plain directory")
        // An owner that cannot be asked is not an owner that is fine: the failure propagates (unavailable), nothing is written.
        if (Files.getOwner(directory, LinkOption.NOFOLLOW_LINKS).name != System.getProperty("user.name")) {
            throw java.io.IOException("The credential directory belongs to another user")
        }
    }

    private fun narrow(path: Path, directory: Boolean) {
        // A file system without POSIX permissions has nothing to narrow; any other failure (chmod refused, I/O) propagates and nothing is written.
        try {
            val wanted = PosixFilePermissions.fromString(if (directory) "rwx------" else "rw-------")
            if (Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS) != wanted) Files.setPosixFilePermissions(path, wanted)
        } catch (_: UnsupportedOperationException) {
            // not POSIX
        }
    }

    /** Creates [path] owner-only; one that already exists (made by another process meanwhile) must be a plain file and is narrowed, not trusted. */
    private fun createOwnerOnly(path: Path) {
        try {
            Files.createFile(path, PosixFilePermissions.asFileAttribute(setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)))
        } catch (_: FileAlreadyExistsException) {
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw java.io.IOException("$path is not a plain file")
            narrow(path, directory = false)
        } catch (_: UnsupportedOperationException) {
            if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) Files.createFile(path)
        }
    }

    companion object {
        private val instances = ConcurrentHashMap<Path, PlainFileSyncSecretStore>()
        private const val TEMP_BYTES = 8
        private const val READ_CHUNK = 8 * 1024

        fun forDirectory(directory: Path, ioDispatcher: CoroutineDispatcher = Dispatchers.IO): PlainFileSyncSecretStore =
            instances.computeIfAbsent(directory.toAbsolutePath().normalize()) { PlainFileSyncSecretStore(it, ioDispatcher) }
    }
}
