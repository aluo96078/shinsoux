package dev.shinsou.kmp.reader

import dev.shinsou.kmp.content.blob.readWithin
import dev.shinsou.kmp.content.blob.ContentBlobStore
import dev.shinsou.kmp.crypto.Sha256
import dev.shinsou.kmp.domain.content.ContentRepresentation

/** One verified picture of a rich text chapter (docs/architecture/0010 section 3.6), loaded on demand. */
public class TextImagePage(
    public val resourceId: String,
    public val mediaType: String,
    bytes: ByteArray,
) {
    private val body = bytes.copyOf()

    public val bytes: ByteArray get() = body.copyOf()
    public val byteSize: Int get() = body.size
}

/** Reads one picture of a rich text, digest-checked, after the caller passed the DISPLAY gate. */
public interface TextImagePages {
    /** The picture [imageIndex] of [representation]'s rich attachment (the index a layout's object names). */
    public fun load(representation: ContentRepresentation.PlainText, imageIndex: Int): TextImagePage
}

/**
 * Lazy picture adapter of rich texts: a chapter's pictures are read one at a time as the reader shows them, each
 * checked against the digest its manifest declares, so a chapter of many pictures never holds them all.
 */
public class TextImagePageFactory(private val blobStore: ContentBlobStore) : TextImagePages {
    override fun load(representation: ContentRepresentation.PlainText, imageIndex: Int): TextImagePage {
        val images = requireNotNull(representation.rich) { "This text has no pictures" }.images
        require(imageIndex in images.indices) { "Text picture index is out of range" }
        val resource = images[imageIndex]
        val reference = resource.blob
        require(reference.byteSize <= MAX_TEXT_IMAGE_BYTES) { "Text picture is too large to show: ${resource.id}" }
        val bytes = blobStore.readWithin(reference, MAX_TEXT_IMAGE_BYTES)
            ?: throw IllegalArgumentException("Text picture is unavailable: ${resource.id}")
        require(bytes.size.toLong() == reference.byteSize && Sha256.hex(bytes) == reference.plaintextDigest) {
            "Text picture failed integrity verification: ${resource.id}"
        }
        return TextImagePage(resource.id, resource.mediaType, bytes)
    }

    public companion object {
        /** A picture whose compressed body is larger than this is not decoded in the page (docs/architecture/0010 section 3.7). */
        public const val MAX_TEXT_IMAGE_BYTES: Long = 32L * 1024 * 1024
    }
}
