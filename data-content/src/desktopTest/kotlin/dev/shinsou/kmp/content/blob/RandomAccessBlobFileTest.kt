package dev.shinsou.kmp.content.blob

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.shinsou.kmp.domain.content.BlobRef
import java.nio.file.Files
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A blob on files is verified once when a random-access lease opens, then read at any offset from the open file
 * (docs/architecture/0011 stage S6, the open issue 2 of stage S5: `openRead` hashed the whole body each time it was opened).
 */
class RandomAccessBlobFileTest {
    private inline fun withStore(block: (store: SqlDriverContentBlobStore, blobs: java.nio.file.Path) -> Unit) {
        val directory = Files.createTempDirectory("shinsou-random-blob")
        val driver = JdbcSqliteDriver("jdbc:sqlite:${directory.resolve("blobs.sqlite")}")
        try {
            block(SqlDriverContentBlobStore(driver, blobDirectoryPath = directory.resolve("blobs").toString()), directory.resolve("blobs"))
        } finally {
            driver.close()
            directory.toFile().deleteRecursively()
        }
    }

    private fun SqlDriverContentBlobStore.publish(bytes: ByteArray): BlobRef = put(bytes).reference

    @Test
    fun anyRangeIsReadFromTheOpenLeaseAndTheRangesOutsideTheBodyAreRefused(): Unit = withStore { store, _ ->
        val body = ByteArray(3 * 65_536 + 123).also(Random(5)::nextBytes)
        val reference = store.publish(body)
        val lease = assertNotNull(store.openRandomAccess(reference))
        try {
            assertEquals(body.size.toLong(), lease.byteSize)
            listOf(0 to 0, 0 to 1, 0 to body.size, 100 to 5_000, body.size - 1 to 1, body.size to 0, 65_535 to 65_537).forEach { (offset, count) ->
                assertContentEquals(body.copyOfRange(offset, offset + count), lease.readAt(offset.toLong(), count), "$offset+$count")
            }
            assertFailsWith<IllegalArgumentException> { lease.readAt(body.size - 1L, 2) }
            assertFailsWith<IllegalArgumentException> { lease.readAt(-1, 1) }
            assertFailsWith<IllegalArgumentException> { lease.readAt(0, -1) }
            // The sequential view of the same lease reads the same body.
            val sequential = java.io.ByteArrayOutputStream()
            while (true) sequential.write(lease.readChunk(50_000) ?: break)
            assertContentEquals(body, sequential.toByteArray())
        } finally {
            lease.close()
            lease.close()
        }
        assertTrue(lease.isClosed)
        assertFailsWith<ContentBlobStoreException.InvalidStage> { lease.readAt(0, 1) }
    }

    @Test
    fun aBodyThatIsNotWhatItsReferenceSaysIsRefusedWhenTheLeaseOpensAndNeverReadFrom(): Unit = withStore { store, blobs ->
        val body = ByteArray(10_000) { (it % 200).toByte() }
        val reference = store.publish(body)
        val file = Files.list(blobs.resolve("objects")).use { it.toList().single { path -> path.toString().endsWith(".blob") } }
        // The same size, one byte different: the digest no longer matches.
        Files.write(file, body.copyOf().also { it[5_000] = 1 })
        assertFailsWith<ContentBlobStoreException.CorruptBlob> { store.openRandomAccess(reference) }
        // Another size.
        Files.write(file, body.copyOf(9_999))
        assertFailsWith<ContentBlobStoreException.CorruptBlob> { store.openRandomAccess(reference) }
    }

    @Test
    fun aMissingBlobIsNull(): Unit = withStore { store, _ ->
        val reference = InMemoryContentBlobStore().put(ByteArray(10) { 1 }).reference
        assertNull(store.openRandomAccess(reference))
    }

    @Test
    fun theFileIsOpenedOnceForAnyNumberOfReads() {
        val directory = Files.createTempDirectory("shinsou-random-count")
        val driver = JdbcSqliteDriver("jdbc:sqlite:${directory.resolve("blobs.sqlite")}")
        try {
            val counting = CountingFileSystem()
            val files = AppPrivateContentBlobFiles(directory.resolve("blobs").toString(), counting)
            val body = ByteArray(200_000).also(Random(1)::nextBytes)
            val reference = BlobRef(
                blobId = "11111111-1111-4111-8111-111111111111",
                schemaVersion = BlobRef.CURRENT_SCHEMA_VERSION,
                digestAlgorithm = BlobRef.SHA_256,
                plaintextDigest = dev.shinsou.kmp.crypto.Sha256.hex(body),
                byteSize = body.size.toLong(),
                mediaType = "application/octet-stream",
            )
            files.publish(reference, body)
            counting.reset()
            val handle = assertNotNull(files.openRandomRead(reference, files.canonicalOpaqueName(reference)))
            repeat(500) { index -> assertContentEquals(body.copyOfRange(index, index + 100), handle.readAt(index.toLong(), 100)) }
            handle.close()
            assertEquals(1, counting.opened, "one open file for the verification and every read")
            assertEquals(0, counting.sources, "no second pass over the file")
        } finally {
            driver.close()
            directory.toFile().deleteRecursively()
        }
    }

    private class CountingFileSystem : okio.ForwardingFileSystem(okio.FileSystem.SYSTEM) {
        var opened = 0
        var sources = 0
        fun reset() {
            opened = 0
            sources = 0
        }

        override fun openReadOnly(file: okio.Path): okio.FileHandle = super.openReadOnly(file).also { opened++ }
        override fun source(file: okio.Path): okio.Source = super.source(file).also { sources++ }
    }
}
