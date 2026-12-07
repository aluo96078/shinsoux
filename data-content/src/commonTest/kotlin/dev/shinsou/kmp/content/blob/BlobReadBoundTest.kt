package dev.shinsou.kmp.content.blob

import dev.shinsou.kmp.crypto.Sha256
import dev.shinsou.kmp.domain.content.BlobRef
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Stage S5 of docs/architecture/0011: reading a blob into memory is bounded by the reader, whatever the store takes. A
 * reference that claims more than the reader holds is refused before the body is touched (a store that opened it would fail the
 * test), and verifying streams.
 */
class BlobReadBoundTest {
    /** A reference to a body of [size] bytes that no store has: reading it into memory must fail before anything is looked up. */
    private fun claiming(size: Long) = BlobRef(
        blobId = "22222222-2222-4222-8222-222222222222",
        schemaVersion = BlobRef.CURRENT_SCHEMA_VERSION,
        digestAlgorithm = BlobRef.SHA_256,
        plaintextDigest = Sha256.hex(ByteArray(0)),
        byteSize = size,
        mediaType = "text/plain",
    )

    /** A store that takes any size and fails when a body is opened: what the bound must keep a reader from doing. */
    private class UnopenableStore(private val delegate: InMemoryContentBlobStore) : ContentBlobStore by delegate {
        override val maximumBlobSizeBytes: Long = Long.MAX_VALUE
        var opened = 0
        override fun openRead(reference: BlobRef): BlobReadLease? {
            opened++
            error("The body must not be opened")
        }
    }

    private fun store() = InMemoryContentBlobStore()

    @Test
    fun aBodyOverTheBoundIsRefusedWithoutBeingOpened() {
        val store = UnopenableStore(InMemoryContentBlobStore())
        listOf(MAX_IN_MEMORY_BLOB_READ_BYTES + 1, Int.MAX_VALUE.toLong() + 1, 3L * 1024 * 1024 * 1024, 1L shl 40).forEach { size ->
            val refused = assertFailsWith<ContentBlobStoreException.ReadBoundExceeded>("read of $size bytes") { store.read(claiming(size)) }
            assertEquals(size, refused.actual)
            assertEquals(MAX_IN_MEMORY_BLOB_READ_BYTES, refused.bound)
            assertFailsWith<ContentBlobStoreException.ReadBoundExceeded> { store.readBounded(claiming(size), 1024) }
        }
        assertEquals(0, store.opened)
    }

    @Test
    fun theBoundIsTheCallersEvenWhenTheStoreTakesMore() {
        val store = UnopenableStore(InMemoryContentBlobStore())
        assertFailsWith<ContentBlobStoreException.ReadBoundExceeded> { store.readBounded(claiming(2049), 2048) }
        // A bound beyond what a ByteArray holds is a programming error, not a way to ask for a larger body.
        assertFailsWith<IllegalArgumentException> { store.readBounded(claiming(10), Int.MAX_VALUE.toLong() + 1) }
        assertEquals(0, store.opened)
    }

    @Test
    fun aBodyWithinTheBoundIsReadWhole() {
        val bytes = ByteArray(300_000) { (it * 31).toByte() }
        val blobs = store()
        val receipt = blobs.put(bytes)
        assertContentEquals(bytes, blobs.read(receipt.reference))
        assertContentEquals(bytes, blobs.readBounded(receipt.reference, bytes.size.toLong()))
        // Exactly the bound is within it; one byte under is not.
        assertFailsWith<ContentBlobStoreException.ReadBoundExceeded> { blobs.readBounded(receipt.reference, bytes.size - 1L) }
        assertNull(blobs.readBounded(claiming(5), 10))
    }

    @Test
    fun verifyStreamsAndTellsAGoodBodyFromABadOne() {
        val bytes = ByteArray(5 * 1024 * 1024 + 17) { (it % 251).toByte() }
        val blobs = store()
        val receipt = blobs.put(bytes)
        assertTrue(blobs.verify(receipt.reference))
        assertFalse(blobs.verify(claiming(7)), "a body that is not there is not verified")
    }

    @Test
    fun theLimitOfAStoreWithoutFilesStaysWhatAByteArrayHolds() {
        val blobs = InMemoryContentBlobStore(maximumBlobSizeBytes = Int.MAX_VALUE.toLong() + 1L)
        // A store may be given more than a ByteArray holds (a store with files takes it); a stage held in memory still cannot.
        assertFailsWith<ContentBlobStoreException.SizeLimitExceeded> { blobs.beginStage(expectedSizeBytes = Int.MAX_VALUE.toLong() + 1L) }
        blobs.beginStage(expectedSizeBytes = 16).abort()
    }
}
