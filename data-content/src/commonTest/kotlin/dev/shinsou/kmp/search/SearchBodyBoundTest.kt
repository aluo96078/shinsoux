package dev.shinsou.kmp.search

import dev.shinsou.kmp.content.blob.BlobReadLease
import dev.shinsou.kmp.content.blob.ContentBlobStore
import dev.shinsou.kmp.content.blob.ContentBlobStoreException
import dev.shinsou.kmp.content.blob.InMemoryContentBlobStore
import dev.shinsou.kmp.crypto.Sha256
import dev.shinsou.kmp.domain.content.BlobRef
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Stage S5 of docs/architecture/0011: the search index holds one unit's text whole, and refuses a body over its bound unread. */
class SearchBodyBoundTest {
    private class UnopenableStore(private val delegate: InMemoryContentBlobStore = InMemoryContentBlobStore()) : ContentBlobStore by delegate {
        override val maximumBlobSizeBytes: Long = Long.MAX_VALUE
        var opened = 0
        override fun openRead(reference: BlobRef): BlobReadLease? {
            opened++
            error("The body must not be opened")
        }
    }

    private fun claiming(size: Long) = BlobRef(
        blobId = "22222222-2222-4222-8222-222222222222",
        schemaVersion = BlobRef.CURRENT_SCHEMA_VERSION,
        digestAlgorithm = BlobRef.SHA_256,
        plaintextDigest = Sha256.hex(ByteArray(0)),
        byteSize = size,
        mediaType = "text/plain",
    )

    @Test
    fun aBodyOverTheBoundIsRefusedWithoutBeingOpened() = runTest {
        val store = UnopenableStore()
        listOf(MAX_SEARCH_BODY_BYTES + 1, 3L * 1024 * 1024 * 1024).forEach { size ->
            val refused = assertFailsWith<ContentBlobStoreException.ReadBoundExceeded> { store.readCancellable(claiming(size)) }
            assertEquals(MAX_SEARCH_BODY_BYTES, refused.bound)
        }
        assertFailsWith<ContentBlobStoreException.ReadBoundExceeded> { store.readCancellable(claiming(100), boundBytes = 99) }
        assertEquals(0, store.opened)
    }

    @Test
    fun aBodyWithinTheBoundIsReadWhole() = runTest {
        val backing = InMemoryContentBlobStore()
        val body = "搜索正文".repeat(1000).encodeToByteArray()
        val reference = backing.put(body, "text/plain").reference
        assertContentEquals(body, backing.readCancellable(reference))
        assertFailsWith<ContentBlobStoreException.ReadBoundExceeded> { backing.readCancellable(reference, boundBytes = body.size - 1L) }
    }
}
