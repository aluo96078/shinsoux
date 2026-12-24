package dev.shinsou.kmp.desktop

import dev.shinsou.kmp.files.DesktopPlatform
import dev.shinsou.kmp.sync.v3.SecretProtection
import dev.shinsou.kmp.sync.v3.SecureRead
import dev.shinsou.kmp.sync.v3.SessionSlots
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import javax.crypto.AEADBadTagException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** ADR-0015 §11.15.1, §11.15.2 and §11.15.6 on the desktop. */
class DesktopSyncSecretsTest {
    /** Whether files here have an owner and permissions as on Linux, the only platform that gets a [PlainFileSyncSecretStore]. */
    private val ownerOnlyFiles = "posix" in java.nio.file.FileSystems.getDefault().supportedFileAttributeViews()

    private fun assumeOwnerOnlyFiles() = org.junit.Assume.assumeTrue("no POSIX permissions here", ownerOnlyFiles)

    @Test
    fun forDirectoryReturnsOneInstancePerNormalizedPath() {
        val directory = Files.createTempDirectory("one-store")
        val first = DesktopPluginKeyValueStore.forDirectory(directory)
        val same = DesktopPluginKeyValueStore.forDirectory(directory.resolve("..").resolve(directory.fileName).normalize())
        val other = DesktopPluginKeyValueStore.forDirectory(Files.createTempDirectory("other-store"))

        assertSame(first, same)
        assertNotSame(first, other)
    }

    @Test
    fun aReadFailureIsClassifiedAsCorruptOrUnavailable() {
        assertIs<SecureRead.Corrupt>(DesktopPluginKeyValueStore.classifyReadFailure(AEADBadTagException()))
        assertIs<SecureRead.Corrupt>(DesktopPluginKeyValueStore.classifyReadFailure(IllegalArgumentException("base64")))
        assertIs<SecureRead.Unavailable>(DesktopPluginKeyValueStore.classifyReadFailure(java.io.IOException("disk")))
        assertIs<SecureRead.Unavailable>(DesktopPluginKeyValueStore.classifyReadFailure(IllegalStateException("keychain locked")))
    }

    @Test
    fun pluginAndSyncWritersInterleavedNeverLoseAKey() = runBlocking<Unit> {
        val directory = Files.createTempDirectory("interleaved")
        val store = DesktopPluginKeyValueStore.forDirectory(directory)
        val secrets = DesktopSyncSecrets.create(DesktopPlatform.MAC_OS, store, directory)
        // The test machine has no keychain: the master key store answers from memory through the test constructor instead.
        val isolated = DesktopPluginKeyValueStore.createForTest(Files.createTempDirectory("isolated"), InMemoryMasterKeyStore())
        val sync = isolated.secrets()

        listOf(
            async(Dispatchers.Default) { repeat(100) { isolated.putString("plugin.key.$it", "v$it") } },
            async(Dispatchers.Default) { repeat(100) { sync.write(SessionSlots.slotKey("a") + ".$it", "s$it") } },
        ).awaitAll()

        repeat(100) {
            assertEquals("v$it", isolated.getString("plugin.key.$it"))
            assertEquals("s$it", (sync.read(SessionSlots.slotKey("a") + ".$it") as SecureRead.Present).value)
        }
        assertEquals(SecretProtection.Protected, secrets.protection)
    }

    @Test
    fun writesUseAUniqueTemporaryFileCreatedOwnerOnlyAndLeaveNoneBehind() = runBlocking<Unit> {
        val directory = Files.createTempDirectory("temp-files")
        val store = DesktopPluginKeyValueStore.createForTest(directory, InMemoryMasterKeyStore())
        repeat(5) { store.putString("plain.$it", "x") }

        Files.list(directory).use { entries -> assertTrue(entries.noneMatch { it.fileName.toString().endsWith(".tmp") }) }
        // Windows has no such permissions; what is secret there is encrypted with a key that DPAPI protects.
        if (!ownerOnlyFiles) return@runBlocking
        val permissions = PosixFilePermissions.toString(Files.getPosixFilePermissions(directory.resolve("plugin-state.json")))
        assertEquals("rw-------", permissions)
    }

    // ---- the plain file of a platform without a system store -----------------------------------------------------------------------

    @Test
    fun plainFileStoreCreatesItsDirectory0700AndFile0600AndIsMarkedPlain() = runBlocking<Unit> {
        assumeOwnerOnlyFiles()
        val directory = Files.createTempDirectory("plain").resolve("sync-credentials")
        val store = PlainFileSyncSecretStore.forDirectory(directory)
        assertEquals(SecretProtection.PlainFile, store.protection)

        store.write("sync.v3.session.token.a", "token")

        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(directory)))
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(directory.resolve("credentials.json"))))
        assertEquals("token", (store.read("sync.v3.session.token.a") as SecureRead.Present).value)
        assertIs<SecureRead.Missing>(store.read("nothing"))
        store.remove("sync.v3.session.token.a")
        assertIs<SecureRead.Missing>(store.read("sync.v3.session.token.a"))
    }

    @Test
    fun plainFileStoreRefusesASymlinkedDirectory() = runBlocking<Unit> {
        assumeOwnerOnlyFiles()
        val parent = Files.createTempDirectory("linked")
        val target = Files.createDirectory(parent.resolve("elsewhere"))
        val link = Files.createSymbolicLink(parent.resolve("sync-credentials"), target)
        val store = PlainFileSyncSecretStore.forDirectory(link)

        assertIs<SecureRead.Unavailable>(store.read("anything"), "a link in place of the directory is not followed")
        val refused = runCatching { store.write("k", "v") }
        assertTrue(refused.isFailure)
        assertTrue(Files.list(target).use { it.count() } == 0L, "nothing was written through the link")
    }

    @Test
    fun plainFileStoreWidenedPermissionsAreNarrowedBeforeReading() = runBlocking<Unit> {
        assumeOwnerOnlyFiles()
        val directory = Files.createTempDirectory("widened").resolve("sync-credentials")
        val store = PlainFileSyncSecretStore.forDirectory(directory)
        store.write("k", "v")
        Files.setPosixFilePermissions(directory.resolve("credentials.json"), PosixFilePermissions.fromString("rw-r--r--"))

        assertEquals("v", (store.read("k") as SecureRead.Present).value)

        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(directory.resolve("credentials.json"))))
    }

    @Test
    fun aCorruptCredentialFileReadsAsCorruptAndIsReplacedByTheNextWrite() = runBlocking<Unit> {
        assumeOwnerOnlyFiles()
        val directory = Files.createTempDirectory("corrupt").resolve("sync-credentials")
        val store = PlainFileSyncSecretStore.forDirectory(directory)
        store.write("k", "v")
        Files.writeString(directory.resolve("credentials.json"), "{not json")

        assertIs<SecureRead.Corrupt>(store.read("k"))
        store.write("k2", "v2")
        assertEquals("v2", (store.read("k2") as SecureRead.Present).value)
    }

    @Test
    fun theDesktopPicksAPlainFileOnlyWhereThereIsNoSystemStore() {
        val directory = Files.createTempDirectory("choice")
        val store = DesktopPluginKeyValueStore.createForTest(directory, InMemoryMasterKeyStore())

        assertEquals(SecretProtection.Protected, DesktopSyncSecrets.create(DesktopPlatform.MAC_OS, store, directory).protection)
        assertEquals(SecretProtection.Protected, DesktopSyncSecrets.create(DesktopPlatform.WINDOWS, store, directory).protection)
        assertEquals(SecretProtection.PlainFile, DesktopSyncSecrets.create(DesktopPlatform.LINUX, store, directory).protection)
        assertEquals(SecretProtection.PlainFile, DesktopSyncSecrets.create(DesktopPlatform.OTHER, store, directory).protection)
    }

    @Test
    fun everyPlatformKeepsOneProcessPerDataDirectoryExceptAStartupProbe() {
        // A probe's own data directory is validated first, and a second launch on it hands over (the lock is per directory).
        val root = Files.createTempDirectory("probe-root").resolve("data")
        validateProbeDataRoot(root)
        val first = assertIs<DesktopSingleInstance.Companion.Launch.Primary>(DesktopSingleInstance.acquire(root, emptyList()))
        try {
            assertIs<DesktopSingleInstance.Companion.Launch.HandedOff>(DesktopSingleInstance.acquire(root, listOf("x")))
            // A directory that already holds app data is not a probe root (the production directory is refused by this alone).
            assertTrue(runCatching { validateProbeDataRoot(root) }.isFailure, "not empty")
        } finally {
            first.instance.close()
        }
        // The root has to be given and absolute.
        assertTrue(runCatching { requireProbeRoot(null) }.isFailure)
        assertTrue(runCatching { requireProbeRoot("relative/dir") }.isFailure)
        assertEquals(root.parent.toRealPath().resolve("data"), requireProbeRoot(root.toString()), "resolved to its real path")
        val file = Files.createTempFile("probe", ".txt")
        assertTrue(runCatching { validateProbeDataRoot(file) }.isFailure, "a file is not a data directory")
    }

    // ---- fault injection on the plain file (the tenth review, item 3) ------------------------------------------------------------------

    @Test
    fun anUnreadableFileIsUnavailableAndIsNeverOverwritten() = runBlocking<Unit> {
        assumeOwnerOnlyFiles()
        val directory = Files.createTempDirectory("unreadable").resolve("sync-credentials")
        val store = PlainFileSyncSecretStore.forDirectory(directory)
        store.write("k", "v")
        val file = directory.resolve("credentials.json")
        val before = Files.readAllBytes(file)
        // A directory where the file is: reading it fails with an I/O error, which says nothing about the content.
        Files.delete(file)
        Files.createDirectory(file)

        assertIs<SecureRead.Unavailable>(store.read("k"))
        assertTrue(runCatching { store.write("k2", "v2") }.isFailure, "a failed read never turns into a rewrite")
        assertTrue(Files.isDirectory(file))
        assertTrue(before.isNotEmpty())
    }

    @Test
    fun aSymlinkedCredentialFileIsRefusedForReadsAndWritesAndAMissingOneIsMissing() = runBlocking<Unit> {
        assumeOwnerOnlyFiles()
        val directory = Files.createTempDirectory("linked-file").resolve("sync-credentials")
        val store = PlainFileSyncSecretStore.forDirectory(directory)
        assertIs<SecureRead.Missing>(store.read("k"), "only a file that is not there is missing")
        store.write("k", "v")
        val target = Files.createTempFile("elsewhere", ".json")
        Files.writeString(target, "{}")
        Files.delete(directory.resolve("credentials.json"))
        Files.createSymbolicLink(directory.resolve("credentials.json"), target)

        assertIs<SecureRead.Unavailable>(store.read("k"))
        assertTrue(runCatching { store.write("k", "w") }.isFailure, "verification failed: no write either")
        assertEquals("{}", Files.readString(target), "nothing was written through the link")
    }

    @Test
    fun aCancelledWaitForALockedCredentialFileEndsAtOnceAndNotAfterTheLockWait() = runBlocking<Unit> {
        assumeOwnerOnlyFiles()
        val directory = Files.createTempDirectory("held-lock").resolve("sync-credentials")
        val store = PlainFileSyncSecretStore.forDirectory(directory)
        store.write("k", "v")
        // Another holder of the file lock (here another channel of this process: the wait polls for it).
        java.nio.channels.FileChannel.open(directory.resolve("credentials.lock"), java.nio.file.StandardOpenOption.WRITE).use { channel ->
            channel.lock().use {
                val started = System.nanoTime()
                val result = kotlinx.coroutines.withTimeoutOrNull(500) { store.read("k") }
                val tookMillis = (System.nanoTime() - started) / 1_000_000

                assertEquals(null, result, "the read did not get through while the lock was held elsewhere")
                assertTrue(tookMillis < 5_000, "and the wait was ended by the cancellation, not by the 10 s lock wait: $tookMillis ms")
            }
        }
    }

    @Test
    fun bytesThatAreNotUtf8AreCorruptAndOnlyThenReplaced() = runBlocking<Unit> {
        assumeOwnerOnlyFiles()
        val directory = Files.createTempDirectory("not-utf8").resolve("sync-credentials")
        val store = PlainFileSyncSecretStore.forDirectory(directory)
        store.write("k", "v")
        Files.write(directory.resolve("credentials.json"), byteArrayOf(0x7B, 0xC3.toByte(), 0x28, 0x7D))

        assertIs<SecureRead.Corrupt>(store.read("k"))
        store.write("k", "again")
        assertEquals("again", (store.read("k") as SecureRead.Present).value)
    }

    @Test
    fun aDirectoryOfAnotherKindOrALockFileThatAlreadyExistsIsRevalidatedNotTrusted() = runBlocking<Unit> {
        assumeOwnerOnlyFiles()
        val parent = Files.createTempDirectory("revalidate")
        val directory = parent.resolve("sync-credentials")
        // Made by another process meanwhile, with permissions too wide: it is the same directory after validation, narrowed to 0700.
        Files.createDirectory(directory)
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwxr-xr-x"))
        Files.createFile(directory.resolve("credentials.lock"))
        val store = PlainFileSyncSecretStore.forDirectory(directory)

        store.write("k", "v")

        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(directory)))
        assertEquals("v", (store.read("k") as SecureRead.Present).value)
        // A lock file that is not a plain file is refused.
        val other = parent.resolve("other")
        Files.createDirectory(other)
        Files.createDirectory(other.resolve("credentials.lock"))
        assertTrue(runCatching { PlainFileSyncSecretStore.forDirectory(other).write("k", "v") }.isFailure)
    }
}

/** A master key store that keeps the key in memory, for tests on a machine without a keychain. */
private class InMemoryMasterKeyStore : DesktopMasterKeyStore {
    private var key: ByteArray? = null
    override fun read(): ByteArray? = key
    override fun write(value: ByteArray) { key = value }
}
