package dev.shinsou.kmp.content.blob

import dev.shinsou.kmp.domain.content.BlobRef

/**
 * A read lease on one immutable blob that is verified once, when it is opened, and then read at any offset
 * without hashing again (docs/architecture/0011 stage S6). [ContentBlobStore.openRead] hashes the whole body each time it
 * is opened, which is what an 8 MiB chapter costs nothing for and a 3 GB EPUB archive cannot pay for every entry it
 * reads: a reader of the archive opens one of these and reads the entries it wants from it. What was verified is the
 * body the lease reads: the store keeps the verified file (or bytes) open, so the body cannot change under the lease.
 */
public interface RandomAccessBlobReadLease : BlobReadLease {
    /** The size of the body, as its reference declares. */
    public val byteSize: Long

    /** Exactly [byteCount] bytes from [offset]; an offset or count outside the body is an [IllegalArgumentException]. */
    public fun readAt(offset: Long, byteCount: Int): ByteArray
}

/** A verified body of a store, read at any offset ([ContentBlobDurability.openRandomRead]). */
internal interface DurableContentBlobRandomHandle {
    val byteSize: Long
    fun readAt(offset: Long, byteCount: Int): ByteArray
    fun close()
}

internal class ByteArrayRandomHandle(private val bytes: ByteArray) : DurableContentBlobRandomHandle {
    override val byteSize: Long get() = bytes.size.toLong()

    override fun readAt(offset: Long, byteCount: Int): ByteArray {
        requireRange(offset, byteCount, byteSize)
        return bytes.copyOfRange(offset.toInt(), offset.toInt() + byteCount)
    }

    override fun close(): Unit = Unit
}

internal fun requireRange(offset: Long, byteCount: Int, byteSize: Long) {
    require(offset >= 0 && byteCount >= 0 && offset <= byteSize && byteCount.toLong() <= byteSize - offset) {
        "A blob read is outside the body"
    }
}

/** The lease [ContentBlobStore.openRandomAccess] gives a store that has nothing better: the body, which is at most 64 MiB, held. */
internal class ByteArrayRandomAccessLease(
    override val reference: BlobRef,
    private val bytes: ByteArray,
) : RandomAccessBlobReadLease {
    private var closed = false
    private var position = 0

    override val byteSize: Long get() = bytes.size.toLong()
    override val isPinned: Boolean get() = !closed
    override val isClosed: Boolean get() = closed

    override fun readAt(offset: Long, byteCount: Int): ByteArray {
        if (closed) throw ContentBlobStoreException.InvalidStage("Reader is closed")
        requireRange(offset, byteCount, byteSize)
        return bytes.copyOfRange(offset.toInt(), offset.toInt() + byteCount)
    }

    override fun readChunk(maxBytes: Int): ByteArray? {
        if (closed) throw ContentBlobStoreException.InvalidStage("Reader is closed")
        require(maxBytes > 0) { "Read chunk size must be positive" }
        if (position >= bytes.size) return null
        val end = if (maxBytes >= bytes.size - position) bytes.size else position + maxBytes
        return bytes.copyOfRange(position, end).also { position = end }
    }

    override fun pin(): BlobReadLease = this

    override fun close() {
        closed = true
    }
}
