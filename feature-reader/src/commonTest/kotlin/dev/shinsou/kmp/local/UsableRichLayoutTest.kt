package dev.shinsou.kmp.local

import dev.shinsou.kmp.content.blob.InMemoryContentBlobStore
import dev.shinsou.kmp.crypto.Sha256
import dev.shinsou.kmp.domain.content.ContentRepresentation
import dev.shinsou.kmp.domain.content.RICH_LAYOUT_MEDIA_TYPE
import dev.shinsou.kmp.domain.content.ResourceRef
import dev.shinsou.kmp.domain.content.RichBlock
import dev.shinsou.kmp.domain.content.RichBlockKind
import dev.shinsou.kmp.domain.content.RichTextAttachment
import dev.shinsou.kmp.domain.content.RichTextLayout
import dev.shinsou.kmp.domain.content.RichTextLayoutCodec
import dev.shinsou.kmp.domain.content.TextBlock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** A chapter whose layout cannot be used is shown as plain text, not refused (docs/architecture/0010 section 3.4). */
class UsableRichLayoutTest {
    private val text = "Title\nBody text of the chapter.\n"
    private val store = InMemoryContentBlobStore()

    private fun representation(): ContentRepresentation.PlainText {
        val body = store.put(text.encodeToByteArray(), "text/plain").reference
        val layout = store.put("{}".encodeToByteArray(), RICH_LAYOUT_MEDIA_TYPE).reference
        return ContentRepresentation.PlainText(
            representationId = "11111111-1111-4111-8111-111111111111",
            resource = ResourceRef("text-resource", body),
            canonicalUtf16Length = text.length,
            blocks = listOf(TextBlock("block-0", 0, text.length)),
            rich = RichTextAttachment(1, ResourceRef("layout", layout)),
        )
    }

    private fun layoutOf(forText: String = text, length: Int = forText.length) = RichTextLayout(
        textUtf16Length = length,
        textSha256 = Sha256.hex(forText.encodeToByteArray()),
        blocks = listOf(RichBlock(0, 5, RichBlockKind.HEADING, level = 1), RichBlock(6, 31)),
    )

    @Test
    fun aLayoutOfTheChaptersOwnTextIsUsed() {
        val bytes = RichTextLayoutCodec.encode(layoutOf(), imageCount = 0)
        assertNotNull(usableRichLayout(representation(), text, bytes))
    }

    @Test
    fun aLayoutThatIsMissingCorruptOrOfAnotherTextIsNotUsed() {
        val representation = representation()
        assertNull(usableRichLayout(representation, text, null), "missing")
        assertNull(usableRichLayout(representation, text, "not json".encodeToByteArray()), "corrupt")
        // Another text of the same length, and a text of another length.
        val other = RichTextLayoutCodec.encode(layoutOf("Other\nBody text of the chapter.\n".padEnd(text.length)), imageCount = 0)
        assertNull(usableRichLayout(representation, text, other), "another text")
        assertNull(usableRichLayout(representation, text + "more", RichTextLayoutCodec.encode(layoutOf(), imageCount = 0)), "another length")
    }

    @Test
    fun aLayoutOfANewerSchemaIsNotUsedButItsTextIsStillRead() {
        val newer = """{"schema":2,"len":${text.length}}""".encodeToByteArray()
        assertNull(usableRichLayout(representation(), text, newer))
    }

    @Test
    fun aTextWithoutARichAttachmentHasNoLayout() {
        val plain = representation().copy(rich = null)
        assertNull(usableRichLayout(plain, text, RichTextLayoutCodec.encode(layoutOf(), imageCount = 0)))
        assertEquals(null, plain.rich)
    }
}
