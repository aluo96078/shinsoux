package dev.shinsou.kmp.reader

import dev.shinsou.kmp.content.blob.BlobReadLease
import dev.shinsou.kmp.content.blob.ContentBlobStore
import dev.shinsou.kmp.content.blob.ContentBlobStoreException
import dev.shinsou.kmp.content.blob.InMemoryContentBlobStore
import dev.shinsou.kmp.content.blob.readWithin
import dev.shinsou.kmp.crypto.Sha256
import dev.shinsou.kmp.domain.content.BlobRef
import dev.shinsou.kmp.domain.content.ContentRepresentation
import dev.shinsou.kmp.domain.content.ImagePage
import dev.shinsou.kmp.domain.content.ImageSequenceNavigation
import dev.shinsou.kmp.domain.content.RICH_LAYOUT_MEDIA_TYPE
import dev.shinsou.kmp.domain.content.ResourceRef
import dev.shinsou.kmp.domain.content.RichTextAttachment
import dev.shinsou.kmp.domain.content.TextBlock
import dev.shinsou.kmp.domain.model.PublicationKey
import dev.shinsou.kmp.domain.model.ReadingScope
import dev.shinsou.kmp.domain.model.UnitKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * Stage S5 of docs/architecture/0011 (the caller audit): a reader that holds a body in memory meets a reference that claims more
 * than it holds (a store with files takes blobs of any size) and refuses it with an exception it owns, without opening the body.
 */
class OversizedBlobReadersTest {
    private val huge = 3L * 1024 * 1024 * 1024

    private fun claiming(size: Long, mediaType: String) = BlobRef(
        blobId = "22222222-2222-4222-8222-222222222222",
        schemaVersion = BlobRef.CURRENT_SCHEMA_VERSION,
        digestAlgorithm = BlobRef.SHA_256,
        plaintextDigest = Sha256.hex(ByteArray(0)),
        byteSize = size,
        mediaType = mediaType,
    )

    /** A store that takes any size and counts every body opened or read: none may be. */
    private class UnopenableStore(private val delegate: InMemoryContentBlobStore = InMemoryContentBlobStore()) : ContentBlobStore by delegate {
        override val maximumBlobSizeBytes: Long = Long.MAX_VALUE
        var touched = 0
        override fun openRead(reference: BlobRef): BlobReadLease? {
            touched++
            error("The body must not be opened")
        }

        override fun read(reference: BlobRef): ByteArray? {
            touched++
            error("The body must not be read")
        }
    }

    @Test
    fun anImageOfAPageOfARichTextOverItsBoundIsRefused() {
        val store = UnopenableStore()
        val text = InMemoryContentBlobStore().put("￼\n".encodeToByteArray(), "text/plain").reference
        val layout = InMemoryContentBlobStore().put("{}".encodeToByteArray(), RICH_LAYOUT_MEDIA_TYPE).reference
        val representation = ContentRepresentation.PlainText(
            representationId = "11111111-1111-4111-8111-111111111111",
            resource = ResourceRef("text-resource", text),
            canonicalUtf16Length = 2,
            blocks = listOf(TextBlock("block-0", 0, 2)),
            rich = RichTextAttachment(1, ResourceRef("layout", layout), listOf(ResourceRef("picture", claiming(huge, "image/png")))),
        )

        assertFailsWith<IllegalArgumentException> { TextImagePageFactory(store).load(representation, 0) }
        assertEquals(0, store.touched)
    }

    @Test
    fun aPageOfAnImageSequenceOverItsBoundIsRefused() {
        val store = UnopenableStore()
        val scope = ReadingScope(
            schemaVersion = ReadingScope.CURRENT_SCHEMA_VERSION,
            publicationId = PublicationKey("33333333-3333-4333-8333-333333333333"),
            acquisitionId = "44444444-4444-4444-8444-444444444444",
            unitId = UnitKey(PublicationKey("33333333-3333-4333-8333-333333333333"), "55555555-5555-4555-8555-555555555555"),
            contentRevision = 0,
        )
        val navigation = ImageSequenceNavigation(
            scope,
            ContentRepresentation.ImageSequence(
                representationId = "66666666-6666-4666-8666-666666666666",
                pages = listOf(ImagePage(ResourceRef("page-huge", claiming(huge, "image/png")))),
            ),
        )

        val refused = assertFailsWith<ContentBlobStoreException.ReadBoundExceeded> { ImageRenderPageFactory(store).load(navigation, 0) }
        assertEquals(huge, refused.actual)
        assertEquals(MAX_IMAGE_PAGE_BYTES, refused.bound)
        assertEquals(0, store.touched)
    }

    @Test
    fun theBoundOfAReaderIsItsOwnWhateverTheStoreTakes() {
        val store = UnopenableStore()
        assertFailsWith<ContentBlobStoreException.ReadBoundExceeded> { store.readWithin(claiming(9, "text/plain"), 8) }
        assertEquals(0, store.touched)
        val backing = InMemoryContentBlobStore()
        val small = backing.put("abc".encodeToByteArray()).reference
        assertEquals("abc", backing.readWithin(small, 3)?.decodeToString())
        assertFailsWith<ContentBlobStoreException.ReadBoundExceeded> { backing.readWithin(small, 2) }
    }
}
