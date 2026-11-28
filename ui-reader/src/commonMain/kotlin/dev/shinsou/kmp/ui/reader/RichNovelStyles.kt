package dev.shinsou.kmp.ui.reader

import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.BaselineShift
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextIndent
import androidx.compose.ui.unit.sp
import dev.shinsou.kmp.domain.content.RichAlign
import dev.shinsou.kmp.domain.content.RichBlock
import dev.shinsou.kmp.domain.content.RichBlockKind
import dev.shinsou.kmp.domain.content.RichEmphasisStyle
import dev.shinsou.kmp.domain.content.RichObject
import dev.shinsou.kmp.domain.content.RichObjectKind
import dev.shinsou.kmp.domain.content.RichSpan
import dev.shinsou.kmp.domain.content.RichSpanKind

/** The factor a heading of level 1 to 6 is set larger than the text by, before the style of its own (docs/architecture/0010 section 3.2). */
internal val RICH_HEADING_SCALES: FloatArray = floatArrayOf(1.6f, 1.4f, 1.25f, 1.15f, 1.05f, 1.0f)

/** What stands in the text drawn for an object character that is in a line of text (an inline picture, not yet drawn). */
internal const val RICH_INLINE_OBJECT_MARK: Char = '▣'

/** The room, in ems, a list item's marker has before the text, and a quotation's text is set in from its rule. */
internal const val RICH_INDENT_EM: Float = 1.5f

internal const val RICH_HEADING_SPACE_BEFORE_EM: Float = 1.0f
internal const val RICH_HEADING_SPACE_AFTER_EM: Float = 0.5f

private const val SPACE_STEP_EM = 0.5f
private const val OBJECT_CHAR: Char = '\uFFFC'
private const val SUPERSCRIPT_SIZE = 0.75f

/** The size of a block's text relative to the reader's: its own style, times its heading level's. */
internal fun richBlockScale(block: RichBlock): Float {
    val own = block.fontScaleSteps.toFloat() / RichBlock.NORMAL_FONT_SCALE_STEPS
    val heading = if (block.kind == RichBlockKind.HEADING) RICH_HEADING_SCALES[(block.level - 1).coerceIn(0, RICH_HEADING_SCALES.lastIndex)] else 1f
    return own * heading
}

/** The room before [block] in ems: what its style says, and for a heading at least a heading's. */
internal fun richSpaceBeforeEm(block: RichBlock): Float {
    val declared = block.spaceBeforeSteps * SPACE_STEP_EM
    return if (block.kind == RichBlockKind.HEADING) maxOf(declared, RICH_HEADING_SPACE_BEFORE_EM) else declared
}

/** The room after [block] in ems. */
internal fun richSpaceAfterEm(block: RichBlock): Float {
    val declared = block.spaceAfterSteps * SPACE_STEP_EM
    return if (block.kind == RichBlockKind.HEADING) maxOf(declared, RICH_HEADING_SPACE_AFTER_EM) else declared
}

/** The ems a block's text is set in from the left of the column: a list item's depth, a quotation's. */
internal fun richIndentEm(block: RichBlock): Float = when (block.kind) {
    RichBlockKind.LIST_ITEM, RichBlockKind.QUOTE -> block.level.coerceAtLeast(1) * RICH_INDENT_EM
    else -> 0f
}

/**
 * The style [block] is set in, from the reader's [base] one: the size of its level and style, a heading's weight, the
 * block's own bold and italic, the alignment, and, for the first lines of its text only ([firstLine]), the indent.
 */
internal fun richBlockStyle(base: TextStyle, block: RichBlock, firstLine: Boolean, annotated: Boolean = false): TextStyle {
    val scale = richBlockScale(block)
    var style = base.copy(
        fontSize = base.fontSize * scale,
        lineHeight = base.lineHeight * scale,
        textAlign = block.align.toTextAlign(),
        textIndent = if (firstLine && block.indentSteps > 0) TextIndent(firstLine = base.fontSize * (block.indentSteps * SPACE_STEP_EM)) else TextIndent.None,
    )
    if (block.kind == RichBlockKind.HEADING || block.bold) style = style.copy(fontWeight = FontWeight.Bold)
    if (block.italic) style = style.copy(fontStyle = FontStyle.Italic)
    if (block.kind == RichBlockKind.PRE) style = style.copy(fontFamily = FontFamily.Monospace)
    if (annotated) style = richAnnotatedLineStyle(style)
    return style
}

/** The share of an em a line makes room for above its text when it carries ruby or emphasis marks (docs/architecture/0010 section 3.6). */
internal const val RICH_ANNOTATION_ROOM_EM: Float = 0.5f

/**
 * [style] with a line made [RICH_ANNOTATION_ROOM_EM] taller, the extra room above the text (the lines' glyphs sit at the foot of
 * the line), where [drawRichAnnotations] draws ruby and emphasis marks. What measures a paragraph and what draws it use this
 * one style, so they agree on its height.
 */
internal fun richAnnotatedLineStyle(style: TextStyle): TextStyle = style.copy(
    lineHeight = (style.lineHeight.value + style.fontSize.value * RICH_ANNOTATION_ROOM_EM).sp,
    lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Bottom, LineHeightStyle.Trim.None),
)

/** Whether any of the spans of block [blockIndex] is ruby or emphasis marks, which a line makes room above itself for. */
internal fun richBlockHasAnnotations(index: RichLayoutIndex, blockIndex: Int): Boolean =
    index.spansOf(blockIndex).any { index.layout.spans[it].kind.let { kind -> kind == RichSpanKind.RUBY || kind == RichSpanKind.EMPHASIS_MARK } }

private fun RichAlign.toTextAlign(): TextAlign = when (this) {
    RichAlign.START -> TextAlign.Start
    RichAlign.CENTER -> TextAlign.Center
    RichAlign.END -> TextAlign.End
    RichAlign.JUSTIFY -> TextAlign.Justify
}

/** The marker drawn before a list item: its number, or a bullet for its depth. */
internal fun richListMarker(block: RichBlock): String = when {
    block.ordered && block.number > 0 -> "${block.number}."
    block.level <= 1 -> "•"
    block.level == 2 -> "◦"
    else -> "▪"
}

/** The part [from] to [to] of the text that block number [blockIndex] of the layout holds. */
internal class RichTextRange(val blockIndex: Int, val from: Int, val to: Int)

/** The id of the inline content standing for the picture [imageIndex] in a line of text. */
internal fun richInlineImageId(imageIndex: Int): String = "rich-image:$imageIndex"

/** A picture in a line of text, at [offset] of the run. */
internal class RichInlineImage(val offset: Int, val imageIndex: Int, val declaredPixels: Long)

/** Ruby over [start] to [end] of a run. */
internal class RichRubyMark(val start: Int, val end: Int, val reading: String)

/** Emphasis marks over [start] to [end] of a run. */
internal class RichEmphasisMark(val start: Int, val end: Int, val style: RichEmphasisStyle, val filled: Boolean)

/**
 * What a run of text of one block is drawn from: the characters with their styles, the pictures standing in them (measured
 * with [placeholders], drawn as inline content), and the ruby and emphasis marks that are drawn over them.
 */
internal class RichRun(
    val text: AnnotatedString,
    val placeholders: List<AnnotatedString.Range<Placeholder>>,
    val inlineImages: List<RichInlineImage>,
    val rubies: List<RichRubyMark>,
    val emphases: List<RichEmphasisMark>,
)

/**
 * The run of [range] (a part of one block of [index]): the characters to draw, with the spans of the block that touch the range,
 * as far as they reach into it. Object characters are marked (a picture in the line is inline content of the size of the text;
 * another object, a ▣), not removed, so every offset of the text is an offset of the result.
 */
internal fun richRun(
    text: String,
    index: RichLayoutIndex,
    range: RichTextRange,
    style: TextStyle,
): RichRun {
    val inline = InlinePictures()
    val rubies = ArrayList<RichRubyMark>()
    val emphases = ArrayList<RichEmphasisMark>()
    val annotated = buildAnnotatedString {
        appendRunText(text, index, range, style, inline)
        for (spanIndex in index.spansOf(range.blockIndex)) {
            val span = index.layout.spans[spanIndex]
            val start = maxOf(span.start, range.from) - range.from
            val end = minOf(span.end, range.to) - range.from
            if (end > start) {
                richSpanStyle(span, style)?.let { addStyle(it, start, end) }
                richMarkOf(span, start, end, rubies, emphases)
            }
        }
    }
    return RichRun(annotated, inline.placeholders, inline.images, rubies, emphases)
}

/** The pictures in the line of text being built: the room each is measured with, and which each is. */
private class InlinePictures {
    val placeholders = ArrayList<AnnotatedString.Range<Placeholder>>()
    val images = ArrayList<RichInlineImage>()
}

/** Takes the ruby or emphasis marks of [span] (over [start] to [end] of the run) into [rubies] and [emphases]; any other kind is nothing to take. */
private fun richMarkOf(span: RichSpan, start: Int, end: Int, rubies: MutableList<RichRubyMark>, emphases: MutableList<RichEmphasisMark>) {
    when (span.kind) {
        RichSpanKind.RUBY -> span.text?.takeIf { it.isNotBlank() }?.let { rubies += RichRubyMark(start, end, it) }
        RichSpanKind.EMPHASIS_MARK -> emphases += RichEmphasisMark(start, end, span.emphasis ?: RichEmphasisStyle.SESAME, span.filled)
        else -> Unit
    }
}

/**
 * Appends the characters of [range], an object character as inline content of the size of the text when it is a picture of the
 * layout (noting it in [placeholders] and [images]), else as the mark for one.
 */
private fun AnnotatedString.Builder.appendRunText(
    text: String,
    index: RichLayoutIndex,
    range: RichTextRange,
    style: TextStyle,
    inline: InlinePictures,
) {
    var cursor = range.from
    while (cursor < range.to) {
        val objectAt = text.indexOf(OBJECT_CHAR, cursor).takeIf { it in cursor until range.to } ?: range.to
        append(horizontalPunctuation(text.substring(cursor, objectAt)))
        if (objectAt < range.to) appendObject(index.objectAt(objectAt), style, inline)
        cursor = objectAt + 1
    }
}

private fun AnnotatedString.Builder.appendObject(
    picture: RichObject?,
    style: TextStyle,
    inline: InlinePictures,
) {
    if (picture == null || picture.kind != RichObjectKind.IMAGE) {
        append(RICH_INLINE_OBJECT_MARK)
        return
    }
    val at = length
    appendInlineContent(richInlineImageId(picture.imageIndex), OBJECT_CHAR.toString())
    inline.placeholders += AnnotatedString.Range(Placeholder(style.fontSize, style.fontSize, PlaceholderVerticalAlign.TextCenter), at, at + 1)
    inline.images += RichInlineImage(at, picture.imageIndex, picture.widthPx.toLong() * picture.heightPx)
}

/** How a span is drawn as text style; null for the kinds that are drawn over the text (ruby, emphasis marks) or only set vertically (tate-chu-yoko). */
internal fun richSpanStyle(span: RichSpan, block: TextStyle): SpanStyle? = when (span.kind) {
    RichSpanKind.STRONG -> SpanStyle(fontWeight = FontWeight.Bold)
    RichSpanKind.EMPHASIS -> SpanStyle(fontStyle = FontStyle.Italic)
    RichSpanKind.UNDERLINE -> SpanStyle(textDecoration = TextDecoration.Underline)
    RichSpanKind.STRIKE -> SpanStyle(textDecoration = TextDecoration.LineThrough)
    RichSpanKind.SUPERSCRIPT -> SpanStyle(baselineShift = BaselineShift.Superscript, fontSize = block.fontSize * SUPERSCRIPT_SIZE)
    RichSpanKind.SUBSCRIPT -> SpanStyle(baselineShift = BaselineShift.Subscript, fontSize = block.fontSize * SUPERSCRIPT_SIZE)
    RichSpanKind.CODE -> SpanStyle(fontFamily = FontFamily.Monospace)
    RichSpanKind.SMALL -> SpanStyle(fontSize = block.fontSize * (span.scaleSteps.toFloat() / RichBlock.NORMAL_FONT_SCALE_STEPS))
    RichSpanKind.LINK, RichSpanKind.NOTE_REF -> SpanStyle(textDecoration = TextDecoration.Underline)
    RichSpanKind.RUBY,
    RichSpanKind.TCY,
    RichSpanKind.EMPHASIS_MARK,
    -> null
}
