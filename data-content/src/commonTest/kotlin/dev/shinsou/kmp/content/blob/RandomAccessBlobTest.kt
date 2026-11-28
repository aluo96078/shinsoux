package dev.shinsou.kmp.content.blob

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** The random-access lease of a store that holds its bodies in memory, and the default a wrapper store gets (docs/architecture/0011 stage S6). */
class RandomAccessBlobTest {
    private val body = ByteArray(70_000) { (it * 31 % 251).toByte() }

    @Test
    fun theInMemoryStoreGivesALeaseOverAVerifiedCopy() {
        val store = InMemoryContentBlobStore()
        val reference = store.put(body).reference
        val lease = assertNotNull(store.openRandomAccess(reference))
        assertEquals(body.size.toLong(), lease.byteSize)
        assertContentEquals(body.copyOfRange(60_000, 60_100), lease.readAt(60_000, 100))
        assertContentEquals(ByteArray(0), lease.readAt(body.size.toLong(), 0))
        assertFailsWith<IllegalArgumentException> { lease.readAt(body.size - 10L, 11) }
        lease.close()
        assertFailsWith<ContentBlobStoreException.InvalidStage> { lease.readAt(0, 1) }
    }

    @Test
    fun theDefaultLeaseTakesAHugeChunkRequestAfterASmallOneWithoutOverflowing() {
        val lease = ByteArrayRandomAccessLease(InMemoryContentBlobStore().put(body).reference, body)
        assertEquals(10, lease.readChunk(10)!!.size)
        assertEquals(body.size - 10, lease.readChunk(Int.MAX_VALUE)!!.size)
        assertNull(lease.readChunk(Int.MAX_VALUE))
    }

    @Test
    fun aMissingBlobIsNull() {
        val store = InMemoryContentBlobStore()
        val reference = store.put(body).reference
        val other = InMemoryContentBlobStore()
        assertNull(other.openRandomAccess(reference))
    }

    @Test
    fun aStoreWithoutOwnSupportGetsTheBoundedDefault() {
        val backing = InMemoryContentBlobStore()
        val reference = backing.put(body).reference
        val store = object : ContentBlobStore by backing {
            override fun openRandomAccess(reference: dev.shinsou.kmp.domain.content.BlobRef): RandomAccessBlobReadLease? =
                ByteArrayRandomAccessLease(reference, readBounded(reference, 1_000_000)!!)
        }
        val lease = assertNotNull(store.openRandomAccess(reference))
        assertContentEquals(body.copyOfRange(10, 20), lease.readAt(10, 10))
        val chunks = ByteSink()
        while (true) chunks.bytes(lease.readChunk(30_000) ?: break)
        assertContentEquals(body, chunks.toByteArray())
    }

    private class ByteSink {
        private var bytes = ByteArray(0)
        fun bytes(value: ByteArray) {
            bytes += value
        }
        fun toByteArray(): ByteArray = bytes
    }
}
