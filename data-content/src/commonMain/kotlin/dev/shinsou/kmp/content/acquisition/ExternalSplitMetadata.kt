package dev.shinsou.kmp.content.acquisition

import dev.shinsou.kmp.domain.content.BlobRef

/**
 * The metadata blobs of a split EPUB whose chapters keep their package graphs in blobs (docs/architecture/0011 section 6.2): the
 * reference of each chapter's blob, in chapter order, and how to make its bytes again ([bytesOf]), which is how they are published
 * without holding the metadata of every chapter at once.
 */
internal class ExternalSplitMetadata(
    val blobs: List<BlobRef>,
    bytesOf: (chapterIndex: Int) -> ByteArray,
) {
    private var make: ((chapterIndex: Int) -> ByteArray)? = bytesOf

    /** The bytes of the metadata blob of chapter [chapterIndex], made again; [IllegalStateException] once [release]d. */
    fun bytesOf(chapterIndex: Int): ByteArray = checkNotNull(make) { "The metadata of the chapters was released" }(chapterIndex)

    /** Lets go of what makes the bytes (the package graph of the whole book and its indexes) once every metadata blob is in the store. */
    fun release() {
        make = null
    }
}
