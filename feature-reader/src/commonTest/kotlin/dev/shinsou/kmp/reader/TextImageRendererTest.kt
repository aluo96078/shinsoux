package dev.shinsou.kmp.reader

import dev.shinsou.kmp.content.blob.ContentBlobStore
import dev.shinsou.kmp.content.blob.InMemoryContentBlobStore
import dev.shinsou.kmp.crypto.Sha256
import dev.shinsou.kmp.domain.content.BlobRef
import dev.shinsou.kmp.domain.content.ContentRepresentation
import dev.shinsou.kmp.domain.content.RICH_LAYOUT_MEDIA_TYPE
import dev.shinsou.kmp.domain.content.ResourceRef
import dev.shinsou.kmp.domain.content.RichTextAttachment
import dev.shinsou.kmp.domain.content.TextBlock
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** The pictures of a rich text chapter are read one at a time and checked (docs/architecture/0010 section 3.6). */
class TextImageRendererTest {
    private fun representation(store: ContentBlobStore, vararg images: ResourceRef): ContentRepresentation.PlainText {
        val text = store.put("￼\n".encodeToByteArray(), "text/plain").reference
        val layout = store.put("{}".encodeToByteArray(), RICH_LAYOUT_MEDIA_TYPE).reference
        return ContentRepresentation.PlainText(
            representationId = "11111111-1111-4111-8111-111111111111",
            resource = ResourceRef("text-resource", text),
            canonicalUtf16Length = 2,
            blocks = listOf(TextBlock("block-0", 0, 2)),
            rich = RichTextAttachment(1, ResourceRef("layout", layout), images.toList()),
        )
    }

    @Test
    fun aPictureIsReadByItsIndexAndCheckedAgainstItsDigest() {
        val store = InMemoryContentBlobStore()
        val first = store.put(byteArrayOf(1, 2, 3), "image/png").reference
        val second = store.put(byteArrayOf(4, 5), "image/jpeg").reference
        val representation = representation(store, ResourceRef("first", first), ResourceRef("second", second))

        val loaded = TextImagePageFactory(store).load(representation, 1)

        assertEquals("second", loaded.resourceId)
        assertEquals("image/jpeg", loaded.mediaType)
        assertContentEquals(byteArrayOf(4, 5), loaded.bytes)
        // The page keeps its own copy of the bytes.
        loaded.bytes[0] = 0
        assertContentEquals(byteArrayOf(4, 5), loaded.bytes)
    }

    @Test
    fun aPictureThatIsNotWhatItsManifestDeclaresIsNotShown() {
        val backing = InMemoryContentBlobStore()
        val expected = backing.put("trusted".encodeToByteArray(), "image/png").reference
        val tampering = object : ContentBlobStore by backing {
            override fun read(reference: BlobRef): ByteArray? =
                if (reference.blobId == expected.blobId) "altered".encodeToByteArray() else backing.read(reference)
        }
        val representation = representation(backing, ResourceRef("tampered", expected))

        val failure = assertFailsWith<IllegalArgumentException> { TextImagePageFactory(tampering).load(representation, 0) }
        assertEquals("Text picture failed integrity verification: tampered", failure.message)
        assertEquals(Sha256.hex("trusted".encodeToByteArray()), expected.plaintextDigest)
    }

    @Test
    fun anIndexOutsideThePicturesAndAnOversizedPictureAreRefused() {
        val store = InMemoryContentBlobStore()
        val only = store.put(byteArrayOf(1), "image/png").reference
        val representation = representation(store, ResourceRef("only", only))
        assertFailsWith<IllegalArgumentException> { TextImagePageFactory(store).load(representation, 1) }
        assertFailsWith<IllegalArgumentException> { TextImagePageFactory(store).load(representation, -1) }

        val huge = BlobRef(
            blobId = only.blobId,
            schemaVersion = only.schemaVersion,
            digestAlgorithm = only.digestAlgorithm,
            plaintextDigest = only.plaintextDigest,
            byteSize = TextImagePageFactory.MAX_TEXT_IMAGE_BYTES + 1,
            mediaType = "image/png",
        )
        val failure = assertFailsWith<IllegalArgumentException> {
            TextImagePageFactory(store).load(representation(store, ResourceRef("huge", huge)), 0)
        }
        assertEquals("Text picture is too large to show: huge", failure.message)
    }
}
