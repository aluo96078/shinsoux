package dev.shinsou.kmp.content.blob

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Stage S5 of docs/architecture/0011: a store with a blob directory takes blobs larger than a ByteArray, and no reader that
 * holds a body in memory can be made to by one. `SHINSOU_PERF_LARGE=1` writes a real blob of over 2 GiB.
 */
class FileBackedLargeBlobTest {
    private val large = System.getProperty("shinsou.perf.large") == "true" || System.getenv("SHINSOU_PERF_LARGE") == "1"

    private inline fun <T> withStores(block: (files: SqlDriverContentBlobStore, inline: SqlDriverContentBlobStore, directory: java.nio.file.Path) -> T): T {
        val directory = Files.createTempDirectory("shinsou-large-blob")
        val filesDriver = JdbcSqliteDriver("jdbc:sqlite:${directory.resolve("files.sqlite")}")
        val inlineDriver = JdbcSqliteDriver("jdbc:sqlite:${directory.resolve("inline.sqlite")}")
        try {
            val files = SqlDriverContentBlobStore(filesDriver, blobDirectoryPath = directory.resolve("blobs").toString())
            val inline = SqlDriverContentBlobStore(inlineDriver)
            return block(files, inline, directory)
        } finally {
            filesDriver.close()
            inlineDriver.close()
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun theLimitFollowsWhereTheBodiesAre() {
        withStores { files, inline, _ ->
        assertEquals(SqlDriverContentBlobStore.FILE_BACKED_MAXIMUM_BLOB_SIZE_BYTES, files.maximumBlobSizeBytes)
        assertTrue(files.maximumBlobSizeBytes > Int.MAX_VALUE.toLong())
        assertEquals(InMemoryContentBlobStore.DEFAULT_MAXIMUM_BLOB_SIZE_BYTES, inline.maximumBlobSizeBytes)
        // A stage on files may be announced larger than a ByteArray; one in a SQLite column may not.
        files.beginStage(expectedSizeBytes = 3L * 1024 * 1024 * 1024).abort()
        assertFailsWith<ContentBlobStoreException.SizeLimitExceeded> { inline.beginStage(expectedSizeBytes = 3L * 1024 * 1024 * 1024) }
        }
    }

    @Test
    fun aStoreWithFilesStillRefusesWhatItWasToldNotToTake() {
        withStores { _, _, directory ->
        val driver = JdbcSqliteDriver("jdbc:sqlite:${directory.resolve("small.sqlite")}")
        try {
            val small = SqlDriverContentBlobStore(driver, blobDirectoryPath = directory.resolve("small-blobs").toString(), maximumBlobSizeBytes = 1024)
            assertFailsWith<ContentBlobStoreException.SizeLimitExceeded> { small.beginStage(expectedSizeBytes = 2048) }
        } finally {
            driver.close()
        }
        }
    }

    @Test
    fun aBlobOverAByteArrayIsWrittenVerifiedAndStreamedAndNeverReadIntoMemory() {
        if (!large) return
        withStores { files, _, _ ->
            val size = 2049L * 1024 * 1024
            val chunk = ByteArray(1024 * 1024) { (it % 253).toByte() }
            val stage = files.beginStage(size, "application/octet-stream")
            var written = 0L
            while (written < size) {
                stage.append(chunk)
                written += chunk.size
            }
            val receipt = files.publish(stage.seal())
            assertEquals(size, receipt.reference.byteSize)

            assertTrue(files.verify(receipt.reference), "verified by streaming, whatever its size")
            assertFailsWith<ContentBlobStoreException.ReadBoundExceeded> { files.read(receipt.reference) }
            assertFailsWith<ContentBlobStoreException.ReadBoundExceeded> { files.readBounded(receipt.reference, Int.MAX_VALUE.toLong()) }
            val lease = assertNotNull(files.openRead(receipt.reference))
            try {
                assertEquals(chunk.size, assertNotNull(lease.readChunk(chunk.size)).size)
            } finally {
                lease.close()
            }
        }
    }
}
