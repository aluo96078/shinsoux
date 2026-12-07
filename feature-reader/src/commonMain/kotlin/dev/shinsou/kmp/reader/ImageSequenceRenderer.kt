package dev.shinsou.kmp.reader

import dev.shinsou.kmp.content.blob.readWithin
import dev.shinsou.kmp.content.blob.ContentBlobStore
import dev.shinsou.kmp.domain.content.ImageLayout
import dev.shinsou.kmp.domain.content.ImageSequenceNavigation
import dev.shinsou.kmp.domain.content.ImageTransform
import dev.shinsou.kmp.crypto.Sha256
import dev.shinsou.kmp.domain.model.ReaderImageTransform

/** One verified immutable image body loaded on demand for the unified reader. */
public class ImageRenderPage(
    public val resourceId: String,
    public val mediaType: String,
    public val layout: ImageLayout,
    public val transform: ImageTransform?,
    public val readerTransform: ReaderImageTransform?,
    bytes: ByteArray,
) {
    private val body = bytes.copyOf()

    public val bytes: ByteArray get() = body.copyOf()
    public val byteSize: Int get() = body.size
}

/** Reads one visible page of an image sequence, digest-checked, after the caller passed the DISPLAY gate. */
public interface ImageRenderPages {
    public fun load(navigation: ImageSequenceNavigation, index: Int): ImageRenderPage
}

/**
 * Lazy image adapter: opening an image publication does not hydrate the whole sequence. Each
 * visible page is read and digest-checked independently after the caller passes the DISPLAY gate.
 */
public class ImageRenderPageFactory(
    private val blobStore: ContentBlobStore,
) : ImageRenderPages {
    override fun load(navigation: ImageSequenceNavigation, index: Int): ImageRenderPage {
        require(index in 0 until navigation.itemCount) { "Image reader index is out of range" }
        val page = navigation.representation.pages[index]
        val reference = page.resource.blob
        val bytes = blobStore.readWithin(reference, MAX_IMAGE_PAGE_BYTES)
            ?: throw IllegalArgumentException("Image reader resource is unavailable: ${page.resourceId}")
        require(bytes.size.toLong() == reference.byteSize && Sha256.hex(bytes) == reference.plaintextDigest) {
            "Image reader resource failed integrity verification: ${page.resourceId}"
        }
        return ImageRenderPage(
            resourceId = page.resourceId,
            mediaType = page.resource.mediaType,
            layout = page.layout,
            transform = page.transform,
            readerTransform = page.transform?.toReaderTransform(),
            bytes = bytes,
        )
    }
}

/** A page of an image sequence is decoded whole: 64 MiB, what a page could be before stores took larger blobs (docs/architecture/0011 stage S5). */
internal const val MAX_IMAGE_PAGE_BYTES: Long = 64L * 1024 * 1024

private fun ImageTransform.toReaderTransform(): ReaderImageTransform? = when (transformId) {
    "identity" -> null
    "reverse_vertical_segments" -> ReaderImageTransform.ReverseVerticalSegments(
        requireNotNull(parameters["segmentCount"]?.toIntOrNull()) {
            "Reverse-segment image transform has no valid segment count"
        },
    )
    else -> error("Unsupported image transform: $transformId")
}
