package dev.shinsou.kmp.content.blob

import dev.shinsou.kmp.domain.content.BlobRef
import okio.FileSystem
import okio.ForwardingFileSystem
import okio.Path
import okio.Source
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A blob file is hashed at most once per process while its size and modification time are unchanged
 * (docs/architecture/0011 §6.1, 0012 problem 7), and any change to the file is still caught.
 */
class VerifiedBlobFingerprintTest {
    private class CountingFileSystem : ForwardingFileSystem(FileSystem.SYSTEM) {
        var objectReads = 0
        override fun source(file: Path): Source {
            if (file.name.endsWith(".blob")) objectReads++
            return super.source(file)
        }
    }

    private val uuid = "11111111-2222-4333-8444-555555555555"
    private val oldTime = FileTime.fromMillis(System.currentTimeMillis() - 60_000L)

    private inline fun withFiles(
        capacity: Int = 16,
        block: (files: AppPrivateContentBlobFiles, fs: CountingFileSystem, objects: java.nio.file.Path) -> Unit,
    ) {
        val directory = Files.createTempDirectory("shinsou-verified-blob")
        try {
            val fs = CountingFileSystem()
            block(
                AppPrivateContentBlobFiles(directory.toString(), fs, verified = VerifiedBlobFingerprints(capacity)),
                fs,
                directory.resolve("objects"),
            )
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    private fun AppPrivateContentBlobFiles.write(body: ByteArray): Pair<BlobRef, String> {
        val stage = beginStage(body.size.toLong(), "application/octet-stream", 1L shl 20)
        stage.append(body)
        val pending = stage.seal(null) { uuid }
        val reference = pending.reference
        return reference to publish(reference, pending)
    }

    private fun blobFile(objects: java.nio.file.Path, name: String): java.nio.file.Path = objects.resolve(name)

    @Test
    fun aBlobWrittenByThisProcessIsNeverHashedAgain() = withFiles { files, fs, _ ->
        val (reference, name) = files.write(ByteArray(10_000) { (it % 251).toByte() })
        repeat(5) { assertTrue(files.verify(reference, name)) }
        assertEquals(0, fs.objectReads)
    }

    @Test
    fun aFileFoundOnDiskIsHashedOnceWhenOldEnoughAndEveryTimeWhenFresh() = withFiles { files, fs, objects ->
        val body = ByteArray(5_000) { (it % 97).toByte() }
        val (reference, name) = files.write(body)
        // A second adapter over the same directory knows nothing: the first verification hashes.
        val other = AppPrivateContentBlobFiles(objects.parent.toString(), fs)
        Files.setLastModifiedTime(blobFile(objects, name), oldTime)
        assertTrue(other.verify(reference, name))
        assertEquals(1, fs.objectReads)
        assertTrue(other.verify(reference, name))
        assertEquals(1, fs.objectReads)
        // A file modified within the last two seconds is racy: never remembered.
        Files.setLastModifiedTime(blobFile(objects, name), FileTime.fromMillis(System.currentTimeMillis()))
        val third = AppPrivateContentBlobFiles(objects.parent.toString(), fs)
        assertTrue(third.verify(reference, name))
        assertTrue(third.verify(reference, name))
        assertEquals(3, fs.objectReads)
    }

    @Test
    fun aVerifiedFileWhoseContentChangesIsHashedAgainAndRefused() = withFiles { files, fs, objects ->
        val body = ByteArray(5_000) { (it % 97).toByte() }
        val (reference, name) = files.write(body)
        assertTrue(files.verify(reference, name))
        // Same size, one byte different, and a different modification time.
        Files.write(blobFile(objects, name), body.copyOf().also { it[10] = 99 })
        Files.setLastModifiedTime(blobFile(objects, name), oldTime)
        assertFalse(files.verify(reference, name))
        assertEquals(1, fs.objectReads)
        // And it stays refused (the entry was dropped).
        assertFalse(files.verify(reference, name))
        assertEquals(2, fs.objectReads)
    }

    @Test
    fun aVerifiedFileWhoseSizeChangesIsRefusedWithoutBeingTrusted() = withFiles { files, _, objects ->
        val body = ByteArray(5_000) { (it % 97).toByte() }
        val (reference, name) = files.write(body)
        assertTrue(files.verify(reference, name))
        Files.write(blobFile(objects, name), body.copyOf(4_999))
        assertFalse(files.verify(reference, name))
        assertEquals(null, files.read(reference, name))
        assertEquals(null, files.openRead(reference, name))
    }

    @Test
    fun aVerifiedFileWhoseModificationTimeChangesIsHashedAgain() = withFiles { files, fs, objects ->
        val body = ByteArray(5_000) { (it % 97).toByte() }
        val (reference, name) = files.write(body)
        assertTrue(files.verify(reference, name))
        Files.setLastModifiedTime(blobFile(objects, name), oldTime)
        assertTrue(files.verify(reference, name))
        assertEquals(1, fs.objectReads)
        assertTrue(files.verify(reference, name))
        assertEquals(1, fs.objectReads)
    }

    @Test
    fun aDeletedAndRewrittenBlobIsNotTrustedFromTheOldEntry() = withFiles { files, fs, objects ->
        val body = ByteArray(5_000) { (it % 97).toByte() }
        val (reference, name) = files.write(body)
        assertTrue(files.verify(reference, name))
        files.delete(reference, name)
        assertFalse(files.verify(reference, name))
        // The same name written with other bytes (an external replacement): hashed, refused.
        Files.write(blobFile(objects, name), ByteArray(5_000) { 7 })
        assertFalse(files.verify(reference, name))
        assertEquals(1, fs.objectReads)
    }

    @Test
    fun theRandomAccessLeaseAlwaysHashesAndThenLetsTheCommitSkipIt() = withFiles { files, fs, objects ->
        val body = ByteArray(5_000) { (it % 97).toByte() }
        val (reference, name) = files.write(body)
        Files.setLastModifiedTime(blobFile(objects, name), oldTime)
        files.openRandomRead(reference, name)!!.close()
        assertEquals(0, fs.objectReads) // read through its own handle, not the counted source
        // Tamper after the lease verified: the lease path must hash again and refuse.
        Files.write(blobFile(objects, name), body.copyOf().also { it[1] = 3 })
        Files.setLastModifiedTime(blobFile(objects, name), oldTime)
        assertEquals(null, files.openRandomRead(reference, name))
        assertFalse(files.verify(reference, name))
    }

    @Test
    fun theRememberedSetIsBoundedAndLeastRecentlyUsedGoesFirst() {
        val cache = VerifiedBlobFingerprints(capacity = 3)
        listOf("a", "b", "c").forEach { cache.record(it, "d", 1L, 10L) }
        assertTrue(cache.isVerified("a", "d", 1L, 10L)) // a is now the most recent
        cache.record("d", "d", 1L, 10L) // evicts b
        assertEquals(3, cache.size)
        assertFalse(cache.isVerified("b", "d", 1L, 10L))
        assertTrue(cache.isVerified("a", "d", 1L, 10L))
        assertTrue(cache.isVerified("c", "d", 1L, 10L))
        assertTrue(cache.isVerified("d", "d", 1L, 10L))
        repeat(1_000) { cache.record("k$it", "d", 1L, 10L) }
        assertEquals(3, cache.size)
        assertFailsWith<IllegalArgumentException> { VerifiedBlobFingerprints(0) }
    }

    @Test
    fun aPlatformWithoutModificationTimesNeverCaches() {
        val cache = VerifiedBlobFingerprints()
        cache.record("a", "d", 1L, null)
        assertEquals(0, cache.size)
        assertFalse(cache.isVerified("a", "d", 1L, null))
        cache.record("a", "d", 1L, 5L)
        assertFalse(cache.isVerified("a", "e", 1L, 5L)) // another digest
        assertFalse(cache.isVerified("a", "d", 2L, 5L)) // another size
        assertFalse(cache.isVerified("a", "d", 1L, 6L)) // another time
    }
}
