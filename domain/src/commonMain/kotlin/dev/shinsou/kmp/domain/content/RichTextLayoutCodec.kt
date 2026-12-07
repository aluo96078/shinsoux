package dev.shinsou.kmp.domain.content

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject

/** What [RichTextLayoutCodec.decode] made of some bytes. */
public sealed interface RichLayoutDecoding {
    public class Decoded(public val layout: RichTextLayout) : RichLayoutDecoding

    /** A layout of a schema this version of the app does not read: the text is shown without its layout. */
    public class UnsupportedSchema(public val schema: Int) : RichLayoutDecoding

    /** Not a layout, or one that breaks a limit or an invariant. */
    public class Invalid(public val reason: String) : RichLayoutDecoding
}

/**
 * The canonical bytes of a [RichTextLayout] and their reading (docs/architecture/0010 section 3.2 and
 * 3.4). The encoding is compact JSON in the order the classes declare their fields, with defaults left
 * out, so the same layout is the same bytes (and the same blob id) on every platform. Both directions are
 * bounded: a layout is at most [MAX_LAYOUT_BYTES] and holds at most [MAX_BLOCKS], [MAX_SPANS] and
 * [MAX_OBJECTS] of what it counts; [validate] holds the invariants.
 */
public object RichTextLayoutCodec {
    public const val MAX_LAYOUT_BYTES: Int = 8 * 1024 * 1024
    public const val MAX_BLOCKS: Int = 100_000
    public const val MAX_SPANS: Int = 200_000
    public const val MAX_OBJECTS: Int = 10_000
    private const val MAX_LINKS: Int = 100_000
    private const val MAX_ANCHORS: Int = 100_000
    private const val MAX_ID_CHARS: Int = 512
    private const val MAX_URL_CHARS: Int = 2_048
    private const val SHA256_HEX_CHARS: Int = 64
    private const val MAX_HEADING_LEVEL: Int = 6
    /** The most characters of a span's text (a ruby reading, a note's target) a layout holds. */
    public const val MAX_SPAN_TEXT_CHARS: Int = 512

    /** The most characters of an anchor id a layout holds. */
    public const val MAX_ANCHOR_ID_CHARS: Int = 512

    /** The deepest list or quote nesting a block's level can say. */
    public const val MAX_BLOCK_LEVEL: Int = 64
    private const val OBJECT_CHAR: Char = '￼'

    private val json = Json {
        encodeDefaults = false
        explicitNulls = false
        ignoreUnknownKeys = false
    }

    /** The canonical bytes of [layout]; throws [IllegalArgumentException] when it is invalid or over the size limit. */
    public fun encode(layout: RichTextLayout, imageCount: Int = MAX_RICH_IMAGES): ByteArray {
        validate(layout, imageCount)
        val bytes = json.encodeToString(RichTextLayout.serializer(), layout).encodeToByteArray()
        require(bytes.size <= MAX_LAYOUT_BYTES) { "Rich layout is larger than $MAX_LAYOUT_BYTES bytes" }
        return bytes
    }

    /** The size [layout] would encode to, without checking it; for choosing how much of a layout to keep. */
    public fun encodedSize(layout: RichTextLayout): Int =
        json.encodeToString(RichTextLayout.serializer(), layout).encodeToByteArray().size

    public fun decode(bytes: ByteArray, imageCount: Int = MAX_RICH_IMAGES): RichLayoutDecoding {
        if (bytes.size > MAX_LAYOUT_BYTES) return RichLayoutDecoding.Invalid("Rich layout is too large")
        return try {
            val element = json.parseToJsonElement(bytes.decodeToString(throwOnInvalidSequence = true))
            val schema = ((element as? JsonObject)?.get("schema") as? JsonPrimitive)?.int
            when {
                schema == null -> RichLayoutDecoding.Invalid("Rich layout has no schema")
                schema != RichTextLayout.RICH_LAYOUT_SCHEMA_VERSION -> RichLayoutDecoding.UnsupportedSchema(schema)
                else -> {
                    val layout = json.decodeFromJsonElement(RichTextLayout.serializer(), element.jsonObject)
                    validate(layout, imageCount)
                    RichLayoutDecoding.Decoded(layout)
                }
            }
        } catch (failure: SerializationException) {
            RichLayoutDecoding.Invalid(failure.message ?: "Rich layout is not valid JSON")
        } catch (failure: IllegalArgumentException) {
            RichLayoutDecoding.Invalid(failure.message ?: "Rich layout is invalid")
        } catch (failure: CharacterCodingException) {
            RichLayoutDecoding.Invalid(failure.message ?: "Rich layout is not UTF-8")
        }
    }

    /**
     * Throws [IllegalArgumentException] unless [layout] is consistent: every offset inside the text, blocks
     * ordered and apart, every span inside one block, every reference to an existing element, and every
     * count within its limit. [imageCount] is how many pictures the unit has.
     */
    public fun validate(layout: RichTextLayout, imageCount: Int = MAX_RICH_IMAGES) {
        validateStructure(layout)
        require(layout.blocks.size <= MAX_BLOCKS && layout.spans.size <= MAX_SPANS && layout.objects.size <= MAX_OBJECTS) {
            "Rich layout has too many blocks, spans or objects"
        }
        require(layout.links.size <= MAX_LINKS && layout.anchors.size <= MAX_ANCHORS) { "Rich layout has too many links or anchors" }
        validateContents(layout, imageCount)
    }

    /**
     * [validate] for the layout of a whole book, which is cut into chapters before it is stored: every invariant holds, but
     * the counts are not held to the limits of one stored layout (a chapter's is: [validate], when the book is cut, and the
     * chapter that does not fit loses what it can, docs/architecture/0010 section 3.2).
     */
    public fun validateBook(layout: RichTextLayout, imageCount: Int = MAX_RICH_IMAGES) {
        validateStructure(layout)
        validateContents(layout, imageCount)
    }

    private fun validateStructure(layout: RichTextLayout) {
        require(layout.schema == RichTextLayout.RICH_LAYOUT_SCHEMA_VERSION) { "Unsupported rich layout schema" }
        require(layout.textUtf16Length >= 0) { "Rich layout text length is negative" }
        require(layout.textSha256.length == SHA256_HEX_CHARS && layout.textSha256.all { it in '0'..'9' || it in 'a'..'f' }) {
            "Rich layout text digest must be lowercase SHA-256 hex"
        }
    }

    private fun validateContents(layout: RichTextLayout, imageCount: Int) {
        validateBlocks(layout)
        validateSpans(layout)
        validateObjects(layout, imageCount)
        validateMarksAndTables(layout)
        validateTargets(layout)
    }

    private fun validateBlocks(layout: RichTextLayout) {
        var previousEnd = 0
        layout.blocks.forEach { block ->
            require(block.start >= previousEnd && block.end > block.start && block.end <= layout.textUtf16Length) {
                "Rich layout blocks must be ordered, apart and inside the text"
            }
            previousEnd = block.end
            require(block.kind != RichBlockKind.HEADING || block.level in 1..MAX_HEADING_LEVEL) { "Heading level is out of range" }
            require(block.level in 0..MAX_BLOCK_LEVEL && block.number >= 0) { "Block level or number is out of range" }
            require(block.indentSteps in 0..RichBlock.MAX_INDENT_STEPS) { "Block indent is out of range" }
            require(block.spaceBeforeSteps in 0..RichBlock.MAX_SPACE_STEPS && block.spaceAfterSteps in 0..RichBlock.MAX_SPACE_STEPS) {
                "Block spacing is out of range"
            }
            require(block.fontScaleSteps in RichBlock.MIN_FONT_SCALE_STEPS..RichBlock.MAX_FONT_SCALE_STEPS) {
                "Block font scale is out of range"
            }
        }
    }

    private fun validateSpans(layout: RichTextLayout) {
        var previousStart = 0
        layout.spans.forEach { span ->
            require(span.start >= previousStart && span.end > span.start) { "Rich layout spans must be sorted and not empty" }
            previousStart = span.start
            val block = requireNotNull(layout.blockAt(span.start)) { "A rich layout span must lie inside one block" }
            require(span.end <= block.end) { "A rich layout span must lie inside one block" }
            require(span.text == null || span.text.length <= MAX_SPAN_TEXT_CHARS) { "Span text is too long" }
            when (span.kind) {
                RichSpanKind.LINK, RichSpanKind.NOTE_REF ->
                    require(span.ref in layout.links.indices) { "A link span names no link" }
                RichSpanKind.RUBY -> require(!span.text.isNullOrEmpty()) { "A ruby span needs its reading" }
                RichSpanKind.EMPHASIS_MARK -> requireNotNull(span.emphasis) { "An emphasis mark needs its shape" }
                RichSpanKind.SMALL -> require(span.scaleSteps in RichBlock.MIN_FONT_SCALE_STEPS..RichBlock.MAX_FONT_SCALE_STEPS) {
                    "Span font scale is out of range"
                }
                else -> Unit
            }
        }
    }

    private fun validateObjects(layout: RichTextLayout, imageCount: Int) {
        var previous = -1
        layout.objects.forEach { obj ->
            require(obj.offset > previous && obj.offset < layout.textUtf16Length) { "Rich layout objects must be ordered and inside the text" }
            previous = obj.offset
            require(obj.widthPx >= 0 && obj.heightPx >= 0) { "Object size is negative" }
            require(obj.alt == null || obj.alt.length <= RichObject.MAX_ALT_CHARS) { "Object alt text is too long" }
            if (obj.kind == RichObjectKind.IMAGE) {
                require(obj.imageIndex in 0 until imageCount) { "An image object names no image" }
            }
        }
    }

    private fun validateMarksAndTables(layout: RichTextLayout) {
        var previous = 0
        layout.marks.forEach { mark ->
            require(mark.offset >= previous && mark.offset <= layout.textUtf16Length) { "Rich layout marks must be ordered and inside the text" }
            previous = mark.offset
        }
        layout.tables.forEach { table ->
            require(table.firstBlock in layout.blocks.indices && table.lastBlock in table.firstBlock until layout.blocks.size) {
                "A table names blocks that do not exist"
            }
            table.rows.forEach { row ->
                row.forEach { cell ->
                    require(cell.block == RichCell.NO_BLOCK || cell.block in table.firstBlock..table.lastBlock) {
                        "A table cell is outside its table"
                    }
                    require(cell.colSpan >= 1 && cell.rowSpan >= 1) { "A table cell spans nothing" }
                }
            }
        }
    }

    private fun validateTargets(layout: RichTextLayout) {
        layout.anchors.forEach { anchor ->
            require(anchor.id.isNotEmpty() && anchor.id.length <= MAX_ANCHOR_ID_CHARS) { "Anchor id is empty or too long" }
            require(anchor.offset in 0..layout.textUtf16Length) { "Anchor is outside the text" }
        }
        layout.links.forEach { link ->
            require(link.url == null || link.url.length <= MAX_URL_CHARS) { "Link address is too long" }
            require(link.offset >= 0 && (link.unitId == null || link.unitId.length <= MAX_ID_CHARS)) { "Link target is invalid" }
        }
    }

    /** The object characters of [text] and the layout's objects are the same: throws unless each object stands on one. */
    public fun requireObjectsOnObjectCharacters(layout: RichTextLayout, text: String) {
        require(layout.textUtf16Length == text.length) { "Rich layout is of a text of another length" }
        layout.objects.forEach { obj -> require(text[obj.offset] == OBJECT_CHAR) { "A layout object is not on an object character" } }
    }
}

/** The block of [this] layout that holds [offset] (binary search); null when no block does. */
public fun RichTextLayout.blockAt(offset: Int): RichBlock? {
    var low = 0
    var high = blocks.size - 1
    while (low <= high) {
        val mid = (low + high) ushr 1
        val block = blocks[mid]
        when {
            offset < block.start -> high = mid - 1
            offset >= block.end -> low = mid + 1
            else -> return block
        }
    }
    return null
}
