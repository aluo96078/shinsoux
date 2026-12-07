package dev.shinsou.kmp.domain.content

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * The layout of a rich text (docs/architecture/0010 section 3.2): how the canonical text of a unit is
 * drawn. The text itself stays plain, one line per paragraph; this holds what plain text cannot (headings,
 * emphasis, ruby, pictures, tables, links) as ranges of the text, in UTF-16 offsets of the text.
 *
 * Every number is an integer or a fixed step (see the `…Steps` fields), and the encoding is canonical
 * ([RichTextLayoutCodec]), so one file is the same layout bytes on every platform and device.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
public data class RichTextLayout(
    /** Always written, so a reader can tell the schema before it reads anything else. */
    @EncodeDefault(EncodeDefault.Mode.ALWAYS)
    @SerialName("schema") val schema: Int = RICH_LAYOUT_SCHEMA_VERSION,
    /** UTF-16 length of the canonical text this describes. */
    @SerialName("len") val textUtf16Length: Int,
    /** Lowercase SHA-256 hex of the canonical text's UTF-8 bytes; a layout of another text is not used. */
    @SerialName("sha") val textSha256: String,
    @SerialName("wm") val writingMode: RichWritingMode = RichWritingMode.HORIZONTAL,
    /** One block per non-empty line of the text, in order, not overlapping. */
    @SerialName("b") val blocks: List<RichBlock> = emptyList(),
    /** Inline styles; each lies inside one block. Sorted by start, outer before inner. */
    @SerialName("sp") val spans: List<RichSpan> = emptyList(),
    @SerialName("ob") val objects: List<RichObject> = emptyList(),
    @SerialName("mk") val marks: List<RichMark> = emptyList(),
    @SerialName("tb") val tables: List<RichTable> = emptyList(),
    @SerialName("an") val anchors: List<RichAnchor> = emptyList(),
    @SerialName("ln") val links: List<RichLink> = emptyList(),
) {
    public companion object {
        /** The only layout schema this version of the app reads and writes. */
        public const val RICH_LAYOUT_SCHEMA_VERSION: Int = 1
    }
}

/** The direction a unit, or a whole book, is written in. */
@Serializable
public enum class RichWritingMode {
    HORIZONTAL,

    /** Columns from right to left, characters upright from the top (vertical-rl). */
    VERTICAL_RL,
}

@Serializable
public enum class RichAlign { START, CENTER, END, JUSTIFY }

@Serializable
public enum class RichBlockKind {
    PARAGRAPH,

    /** [RichBlock.level] is 1 to 6. */
    HEADING,

    /** [RichBlock.level] is the nesting depth (1 for the first level), [RichBlock.ordered] and [RichBlock.number] tell the marker. */
    LIST_ITEM,

    /** [RichBlock.level] is the nesting depth of the quotation. */
    QUOTE,
    PRE,
    TABLE_CELL,

    /** The body of a footnote. */
    NOTE,
    CAPTION,

    /** A line of one object character and nothing else. */
    OBJECT,
}

/**
 * One line of the text. [start] to [end] is the line without its `\n`. Sizes are fixed steps:
 * [indentSteps] and [spaceBeforeSteps], [spaceAfterSteps] count half-ems (at most [MAX_INDENT_STEPS]
 * and [MAX_SPACE_STEPS]), [fontScaleSteps] counts twentieths of the reader's font size.
 */
@Serializable
public data class RichBlock(
    @SerialName("s") val start: Int,
    @SerialName("e") val end: Int,
    @SerialName("k") val kind: RichBlockKind = RichBlockKind.PARAGRAPH,
    @SerialName("l") val level: Int = 0,
    @SerialName("o") val ordered: Boolean = false,
    @SerialName("n") val number: Int = 0,
    @SerialName("a") val align: RichAlign = RichAlign.START,
    @SerialName("i") val indentSteps: Int = 0,
    @SerialName("sb") val spaceBeforeSteps: Int = 0,
    @SerialName("sa") val spaceAfterSteps: Int = 0,
    @SerialName("fs") val fontScaleSteps: Int = NORMAL_FONT_SCALE_STEPS,
    @SerialName("bd") val bold: Boolean = false,
    @SerialName("it") val italic: Boolean = false,
    /** A horizontal block of a vertical document: drawn horizontally between the columns. */
    @SerialName("hv") val horizontalInVertical: Boolean = false,
) {
    public companion object {
        public const val NORMAL_FONT_SCALE_STEPS: Int = 20
        public const val MIN_FONT_SCALE_STEPS: Int = 14
        public const val MAX_FONT_SCALE_STEPS: Int = 40
        public const val MAX_INDENT_STEPS: Int = 16
        public const val MAX_SPACE_STEPS: Int = 8
    }
}

@Serializable
public enum class RichSpanKind {
    STRONG,
    EMPHASIS,
    UNDERLINE,
    STRIKE,
    SUPERSCRIPT,
    SUBSCRIPT,
    CODE,

    /** A size relative to the block: [RichSpan.scaleSteps] twentieths (smaller or larger than 20). */
    SMALL,

    /** Ruby over the text: its reading is [RichSpan.text]. */
    RUBY,

    /** A link; [RichSpan.ref] indexes [RichTextLayout.links]. */
    LINK,

    /** A note reference: [RichSpan.text] is the anchor id of the note, [RichSpan.ref] indexes [RichTextLayout.links]. */
    NOTE_REF,

    /** Upright digits (tate-chu-yoko) in a vertical text. */
    TCY,

    /** Emphasis dots over (or beside) the characters; [RichSpan.emphasis] is the shape. */
    EMPHASIS_MARK,
}

@Serializable
public enum class RichEmphasisStyle { SESAME, DOT, CIRCLE, TRIANGLE, DOUBLE_CIRCLE }

/** Text in `start`..`end` of one block styled by [kind]. */
@Serializable
public data class RichSpan(
    @SerialName("s") val start: Int,
    @SerialName("e") val end: Int,
    @SerialName("k") val kind: RichSpanKind,
    @SerialName("t") val text: String? = null,
    @SerialName("r") val ref: Int = -1,
    @SerialName("em") val emphasis: RichEmphasisStyle? = null,
    @SerialName("fl") val filled: Boolean = true,
    @SerialName("sc") val scaleSteps: Int = RichBlock.NORMAL_FONT_SCALE_STEPS,
)

@Serializable
public enum class RichObjectKind {
    /** A picture of the book; [RichObject.imageIndex] is its place in the unit's images. */
    IMAGE,

    /** A vector drawing the reader cannot draw: shown as a placeholder. */
    VECTOR,

    /** Audio, video or other interactive content: shown as a placeholder. */
    MEDIA,
}

@Serializable
public enum class RichPlacement {
    /** In the line, as tall as the text. */
    INLINE,

    /** On a line of its own, scaled to the width of the page. */
    BLOCK,

    /** A whole page (a cover, a plate). */
    PAGE,
}

/** An object standing for the one `U+FFFC` character at [offset]. */
@Serializable
public data class RichObject(
    @SerialName("o") val offset: Int,
    @SerialName("k") val kind: RichObjectKind = RichObjectKind.IMAGE,
    @SerialName("i") val imageIndex: Int = NO_IMAGE,
    @SerialName("p") val placement: RichPlacement = RichPlacement.BLOCK,
    /** Pixel size read from the picture's header; 0 when unknown. */
    @SerialName("w") val widthPx: Int = 0,
    @SerialName("h") val heightPx: Int = 0,
    @SerialName("al") val alt: String? = null,
    /** The picture's height was given in em (an inline glyph picture). */
    @SerialName("em") val heightInEm: Boolean = false,
) {
    public companion object {
        public const val NO_IMAGE: Int = -1
        public const val MAX_ALT_CHARS: Int = 512
    }
}

@Serializable
public enum class RichMarkKind { RULE, PAGE_BREAK }

/** A decoration with no character of its own, before the character at [offset]. */
@Serializable
public data class RichMark(
    @SerialName("o") val offset: Int,
    @SerialName("k") val kind: RichMarkKind,
)

/** A table whose cells are the blocks [firstBlock] to [lastBlock]. A [linear] table is read as cards, one per row. */
@Serializable
public data class RichTable(
    @SerialName("f") val firstBlock: Int,
    @SerialName("l") val lastBlock: Int,
    @SerialName("r") val rows: List<List<RichCell>>,
    @SerialName("ln") val linear: Boolean = false,
)

/** A cell: the block holding its text, or [NO_BLOCK] for an empty one. */
@Serializable
public data class RichCell(
    @SerialName("b") val block: Int = NO_BLOCK,
    @SerialName("cs") val colSpan: Int = 1,
    @SerialName("rs") val rowSpan: Int = 1,
    @SerialName("h") val header: Boolean = false,
) {
    public companion object {
        public const val NO_BLOCK: Int = -1
    }
}

/** A place in the text a link or a note reference can lead to. */
@Serializable
public data class RichAnchor(
    @SerialName("id") val id: String,
    @SerialName("o") val offset: Int,
)

/**
 * Where a link leads: another website ([url], which the reader shows but does not open), or a place
 * in the book at [offset] of the unit [unitId] (null: this unit).
 */
@Serializable
public data class RichLink(
    @SerialName("u") val url: String? = null,
    @SerialName("un") val unitId: String? = null,
    @SerialName("o") val offset: Int = 0,
)

/** Where the layout of a unit and its pictures are kept in its manifest (docs/architecture/0010 section 3.4). */
@Serializable
public data class RichTextAttachment(
    val layoutSchemaVersion: Int,
    /** The layout blob ([RICH_LAYOUT_MEDIA_TYPE]). */
    val layout: ResourceRef,
    /** The pictures the layout's objects name by index (image media types). */
    val images: List<ResourceRef> = emptyList(),
    /** The writing mode of the whole book, so a reader knows how to page before it has read the layout. */
    val writingMode: RichWritingMode = RichWritingMode.HORIZONTAL,
) {
    init { validate() }

    public fun validate() {
        require(layoutSchemaVersion >= 1) { "Rich layout schema version must be positive" }
        layout.validate()
        require(layout.mediaType == RICH_LAYOUT_MEDIA_TYPE) { "Rich layout blob must have the layout media type" }
        require(images.size <= MAX_RICH_IMAGES) { "Rich text has too many images" }
        images.forEach { image ->
            image.validate()
            require(image.mediaType.startsWith("image/")) { "Rich text images must be images" }
        }
        require(images.map(ResourceRef::id).distinct().size == images.size) { "Rich text image ids must be unique" }
    }
}

public const val RICH_LAYOUT_MEDIA_TYPE: String = "application/vnd.shinsou.rich-text-layout+json"
public const val MAX_RICH_IMAGES: Int = 10_000
