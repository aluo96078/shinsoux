package dev.shinsou.kmp.domain.content

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Stage R2 of docs/architecture/0010: the rich attachment of a plain text, its layout codec and the compatibility of what is stored. */
class RichTextManifestTest {
    /** The settings the content store encodes manifests with (SqlDriverContentTransactionStore). */
    private val storeJson = Json {
        encodeDefaults = true
        ignoreUnknownKeys = false
    }

    private fun blob(id: Int, size: Long, type: String) = BlobRef(
        blobId = "00000000-0000-4000-8000-" + id.toString().padStart(12, '0'),
        schemaVersion = 1,
        digestAlgorithm = "SHA-256",
        plaintextDigest = id.toString(16).padStart(64, '0'),
        byteSize = size,
        mediaType = type,
    )

    private fun text(rich: RichTextAttachment? = null) = ContentRepresentation.PlainText(
        representationId = "11111111-1111-4111-8111-111111111111",
        resource = ResourceRef("resource-text", blob(1, 10, "text/plain")),
        canonicalUtf16Length = 10,
        sourceEncoding = "UTF-8",
        blocks = listOf(TextBlock("block-1", 0, 10)),
        rich = rich,
    )

    private fun attachment() = RichTextAttachment(
        layoutSchemaVersion = 1,
        layout = ResourceRef("resource-layout", blob(2, 30, RICH_LAYOUT_MEDIA_TYPE)),
        images = listOf(ResourceRef("resource-image", blob(3, 500, "image/png"))),
        writingMode = RichWritingMode.VERTICAL_RL,
    )

    private fun manifest(representation: ContentRepresentation.PlainText, declared: Long?) = ContentManifest(
        manifestId = "22222222-2222-4222-8222-222222222222",
        schemaVersion = 1,
        contentRevision = 0,
        representations = listOf(representation),
        declaredSizeBytes = declared,
    )

    @Test
    fun aPlainTextWithoutRichIsStoredExactlyAsItAlwaysWas() {
        val json = storeJson.encodeToString(ContentManifest.serializer(), manifest(text(), declared = 10))
        assertFalse("rich" in json)
        // The bytes of a manifest written before rich text existed.
        val legacy = "{\"manifestId\":\"22222222-2222-4222-8222-222222222222\",\"schemaVersion\":1,\"contentRevision\":0," +
            "\"representations\":[{\"type\":\"plain_text\",\"representationId\":\"11111111-1111-4111-8111-111111111111\"," +
            "\"resource\":{\"id\":\"resource-text\",\"blob\":{\"blobId\":\"00000000-0000-4000-8000-000000000001\",\"schemaVersion\":1," +
            "\"digestAlgorithm\":\"SHA-256\",\"plaintextDigest\":\"0000000000000000000000000000000000000000000000000000000000000001\"," +
            "\"byteSize\":10,\"mediaType\":\"text/plain\"},\"mediaType\":\"text/plain\"},\"canonicalUtf16Length\":10," +
            "\"sourceEncoding\":\"UTF-8\",\"blocks\":[{\"blockId\":\"block-1\",\"startUtf16\":0,\"endUtf16\":10}]}]," +
            "\"resources\":[],\"declaredSizeBytes\":10}"
        assertEquals(legacy, json)
        assertEquals(manifest(text(), 10), storeJson.decodeFromString(ContentManifest.serializer(), legacy))
    }

    @Test
    fun aRichAttachmentRoundTripsAndItsBlobsAreTheManifestsBlobs() {
        val rich = text(attachment())
        val manifest = manifest(rich, declared = 10 + 30 + 500)
        val json = storeJson.encodeToString(ContentManifest.serializer(), manifest)
        assertTrue("\"rich\"" in json)
        assertEquals(manifest, storeJson.decodeFromString(ContentManifest.serializer(), json))
        assertEquals(listOf("text/plain", RICH_LAYOUT_MEDIA_TYPE, "image/png"), manifest.referencedBlobs.map { it.mediaType })
        assertEquals(manifest, manifest.deepImmutableSnapshot())
        assertEquals(RichWritingMode.VERTICAL_RL, rich.rich?.writingMode)
    }

    @Test
    fun theDeclaredSizeCountsTheRichBlobsAndTheyShareLikeAnyBlob() {
        assertFailsWith<IllegalArgumentException> { manifest(text(attachment()), declared = 10) }
        // The same picture named twice by blob is counted once.
        val twice = attachment().copy(
            images = listOf(
                ResourceRef("resource-image", blob(3, 500, "image/png")),
                ResourceRef("resource-image-2", blob(3, 500, "image/png")),
            ),
        )
        assertEquals(540L, manifest(text(twice), declared = 540).declaredSizeBytes)
    }

    @Test
    fun anAttachmentNeedsALayoutBlobAndImageBlobsOfTheirTypes() {
        assertFailsWith<IllegalArgumentException> { attachment().copy(layout = ResourceRef("r", blob(2, 1, "application/json"))) }
        assertFailsWith<IllegalArgumentException> { attachment().copy(images = listOf(ResourceRef("r", blob(3, 1, "text/plain")))) }
        assertFailsWith<IllegalArgumentException> { attachment().copy(layoutSchemaVersion = 0) }
        // Resource ids stay unique across the manifest.
        assertFailsWith<IllegalArgumentException> {
            manifest(text(attachment().copy(layout = ResourceRef("resource-text", blob(2, 30, RICH_LAYOUT_MEDIA_TYPE)))), declared = null)
        }
    }

    private fun layout(): RichTextLayout {
        val text = "Title\nbody ￼\n"
        return RichTextLayout(
            textUtf16Length = text.length,
            textSha256 = "a".repeat(64),
            blocks = listOf(
                RichBlock(0, 5, RichBlockKind.HEADING, level = 1),
                RichBlock(6, 12, RichBlockKind.PARAGRAPH, align = RichAlign.CENTER, indentSteps = 2),
            ),
            spans = listOf(RichSpan(6, 10, RichSpanKind.STRONG), RichSpan(6, 8, RichSpanKind.LINK, ref = 0)),
            objects = listOf(RichObject(11, imageIndex = 0, placement = RichPlacement.INLINE, widthPx = 10, heightPx = 10)),
            marks = listOf(RichMark(6, RichMarkKind.RULE)),
            links = listOf(RichLink(offset = 0)),
            anchors = listOf(RichAnchor("0#n1", 0)),
        )
    }

    @Test
    fun theLayoutEncodesToTheSameCompactBytesAndDecodesBack() {
        val bytes = RichTextLayoutCodec.encode(layout(), imageCount = 1)
        assertContentEquals(bytes, RichTextLayoutCodec.encode(layout(), imageCount = 1))
        val json = bytes.decodeToString()
        assertTrue(json.startsWith("{\"schema\":1,\"len\":13,"), json)
        assertFalse("\"a\":\"START\"" in json, "defaults are left out")
        val decoded = assertIs<RichLayoutDecoding.Decoded>(RichTextLayoutCodec.decode(bytes, imageCount = 1))
        assertEquals(layout(), decoded.layout)
        RichTextLayoutCodec.requireObjectsOnObjectCharacters(layout(), "Title\nbody ￼\n")
    }

    @Test
    fun aLayoutOfANewerSchemaOrBrokenOrInconsistentIsNotUsed() {
        assertIs<RichLayoutDecoding.UnsupportedSchema>(RichTextLayoutCodec.decode("{\"schema\":2,\"len\":1}".encodeToByteArray()))
        assertIs<RichLayoutDecoding.Invalid>(RichTextLayoutCodec.decode("not json".encodeToByteArray()))
        assertIs<RichLayoutDecoding.Invalid>(RichTextLayoutCodec.decode("{\"len\":1}".encodeToByteArray()))
        assertIs<RichLayoutDecoding.Invalid>(RichTextLayoutCodec.decode(ByteArray(RichTextLayoutCodec.MAX_LAYOUT_BYTES + 1)))
        val broken = listOf(
            layout().copy(blocks = listOf(RichBlock(0, 99))),
            layout().copy(blocks = listOf(RichBlock(0, 5), RichBlock(3, 6))),
            layout().copy(spans = listOf(RichSpan(3, 10, RichSpanKind.STRONG))),
            layout().copy(spans = listOf(RichSpan(6, 8, RichSpanKind.LINK, ref = 4))),
            layout().copy(objects = listOf(RichObject(11, imageIndex = 3))),
            layout().copy(textSha256 = "xyz"),
            layout().copy(blocks = listOf(RichBlock(0, 5, RichBlockKind.HEADING, level = 7))),
            layout().copy(tables = listOf(RichTable(0, 5, emptyList()))),
        )
        broken.forEach { assertFailsWith<IllegalArgumentException> { RichTextLayoutCodec.encode(it, imageCount = 1) } }
        assertFailsWith<IllegalArgumentException> {
            RichTextLayoutCodec.requireObjectsOnObjectCharacters(layout(), "Title\nbody X\n")
        }
    }

    @Test
    fun theLayoutOfAWholeBookMayHoldMoreThanOneStoredLayoutDoesAndIsHeldToTheOtherInvariants() {
        // A book of more paragraphs than a stored layout holds: it is cut into chapters before it is stored.
        val lines = RichTextLayoutCodec.MAX_BLOCKS + 1
        val book = RichTextLayout(
            textUtf16Length = lines * 2,
            textSha256 = "0".repeat(64),
            blocks = (0 until lines).map { RichBlock(it * 2, it * 2 + 1) },
        )
        RichTextLayoutCodec.validateBook(book)
        assertFailsWith<IllegalArgumentException> { RichTextLayoutCodec.validate(book) }
        // The other invariants still hold: a block outside the text is no layout.
        assertFailsWith<IllegalArgumentException> {
            RichTextLayoutCodec.validateBook(book.copy(blocks = book.blocks + RichBlock(lines * 2, lines * 2 + 1)))
        }
    }
}
