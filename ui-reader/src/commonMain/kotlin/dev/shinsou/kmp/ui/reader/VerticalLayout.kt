package dev.shinsou.kmp.ui.reader

import dev.shinsou.kmp.domain.content.RichAlign
import dev.shinsou.kmp.domain.content.RichBlock
import dev.shinsou.kmp.domain.content.RichEmphasisStyle
import dev.shinsou.kmp.domain.content.RichSpanKind

/** How a glyph of vertical text is drawn. */
internal enum class VerticalGlyphKind {
    /** Upright, centred in its cell. */
    UPRIGHT,

    /** Turned a quarter turn clockwise; a run of Latin letters is one glyph. */
    ROTATED,

    /** Digits or marks side by side in one cell (tate-chu-yoko), squeezed if need be. */
    COMBINED,

    /** The vertical presentation form of a punctuation mark, upright. */
    SUBSTITUTED,

    /** A picture standing in the line (an external character), one cell big. */
    OBJECT,

    /** Blank room (a space); nothing is drawn. */
    SPACE,

    /** Upright, drawn with the font's `vert` feature, which picks the vertical shape and place of a mark (the font strategy). */
    FEATURED,
}

/**
 * How the marks that have a vertical shape are drawn (docs/architecture/0010 section 3.12.3): as the presentation forms of Unicode
 * (U+FE10 to U+FE44), as the horizontal character with the font's `vert` feature, or as the horizontal character moved and turned.
 */
internal enum class VerticalPunctuationStrategy { PRESENTATION_FORMS, FONT_VERT_FEATURE, GEOMETRY }

/** What a glyph is drawn with besides its shape. */
internal data class VerticalGlyphStyle(
    val bold: Boolean = false,
    val italic: Boolean = false,
    val underline: Boolean = false,
    val strike: Boolean = false,
    /** Part of a link: drawn underlined, and a tap on it goes to the link. */
    val link: Boolean = false,
    /** -1 below the line, 1 above it, 0 on it. */
    val shift: Int = 0,
)

/**
 * A character, or the characters set together as one, placed in a column: [y] from the top of the column and [advance] along it.
 * [sizePx] is the size of the em of the glyph. [sourceStart] to [sourceEnd] is the part of the text it stands for.
 */
@Suppress("LongParameterList") // One placed glyph: what it is, where it is, how it is drawn and what part of the text it stands for.
internal class VerticalGlyph(
    val kind: VerticalGlyphKind,
    val text: String,
    val y: Int,
    val advance: Int,
    val sizePx: Int,
    val style: VerticalGlyphStyle,
    val sourceStart: Int,
    val sourceEnd: Int,
    /** A stop or comma that hangs below the end of a full column. */
    val hanging: Boolean = false,
    /** The picture of an [VerticalGlyphKind.OBJECT]. */
    val imageIndex: Int = -1,
    val declaredPixels: Long = 0,
    /** Where the glyph is drawn from the middle of its cell, in ems of its size (for a stop whose form is not the vertical one). */
    val shiftXEm: Float = 0f,
    val shiftYEm: Float = 0f,
    /** The horizontal squeeze of a [VerticalGlyphKind.COMBINED] glyph. */
    val scaleX: Float = 1f,
)

internal enum class VerticalAnnotationKind { RUBY, EMPHASIS }

/** Ruby or an emphasis mark beside the glyphs from [y], [length] along the column; [text] is the reading, or the mark. */
internal class VerticalAnnotation(val kind: VerticalAnnotationKind, val y: Int, val length: Int, val text: String)

/**
 * A column of vertical text, [pitch] wide (including [annotationRoom], the room at its right that ruby and marks are drawn in), its right
 * edge [xRight] from the left of the page. A [rule] is a vertical line and has no glyphs. A [quoted] column has the quotation's rule
 * at its head.
 */
@Suppress("LongParameterList") // One column: its place, its glyphs, what is drawn beside them and the part of the text it holds.
internal class VerticalColumn(
    val xRight: Int,
    val pitch: Int,
    val annotationRoom: Int,
    val glyphs: List<VerticalGlyph>,
    val annotations: List<VerticalAnnotation>,
    val sourceStart: Int,
    val sourceEnd: Int,
    val rule: Boolean = false,
    val quoted: Boolean = false,
    /** What of the column's length is left blank at its head: an indent, the room of a quotation. */
    val headPx: Int = 0,
) {
    /** The x the middle of the glyph cells is at. */
    val centerX: Float get() = xRight - annotationRoom - (pitch - annotationRoom) / 2f

    fun placedAt(x: Int): VerticalColumn = VerticalColumn(
        x, pitch, annotationRoom, glyphs, annotations, sourceStart, sourceEnd, rule, quoted, headPx,
    )
}

/** The measures a vertical text is laid out in (docs/architecture/0010 section 3.12.3). */
internal class VerticalMetrics(
    /** The pixels of one em of the reader's text. */
    val emPx: Float,
    /** The column pitch is the em times this. */
    val lineHeightMultiplier: Float,
    val pageWidthPx: Int,
    val pageHeightPx: Int,
    val strategy: VerticalPunctuationStrategy = VerticalPunctuationStrategy.PRESENTATION_FORMS,
    /** The width of [text] set on one line in [sizePx], what a run of turned letters or of combined digits takes. */
    val runWidth: (text: String, sizePx: Int, bold: Boolean, italic: Boolean) -> Int,
) {
    fun px(em: Float): Int = (em * emPx + HALF).toInt()

    private companion object {
        const val HALF = 0.5f
    }
}

/** A span of a paragraph, in indexes of the paragraph's text. */
@Suppress("LongParameterList") // One span of the layout in the terms of a paragraph.
internal class VerticalSpan(
    val start: Int,
    val end: Int,
    val kind: RichSpanKind,
    val text: String? = null,
    val emphasis: RichEmphasisStyle? = null,
    val filled: Boolean = true,
    val scaleSteps: Int = RichBlock.NORMAL_FONT_SCALE_STEPS,
)

/**
 * One paragraph to set: the part [from] to [to] of [text], and how. [sourceOf] says the offset of the chapter's text of an index
 * of [text] (the text shown is not always the chapter's: markup is taken out of it), [blockSource] where an empty paragraph is.
 */
@Suppress("LongParameterList") // One paragraph to set: its text and every property of its block.
internal class VerticalParagraph(
    val text: CharSequence,
    val from: Int,
    val to: Int,
    val sourceOf: (Int) -> Int,
    val sizeScale: Float = 1f,
    val bold: Boolean = false,
    val italic: Boolean = false,
    val align: RichAlign = RichAlign.START,
    val firstIndentEm: Float = 0f,
    val blockIndentEm: Float = 0f,
    val spaceBeforeEm: Float = 0f,
    val spaceAfterEm: Float = 0f,
    val spans: List<VerticalSpan> = emptyList(),
    /** A list marker set before the text, which is nowhere in it. */
    val marker: String? = null,
    val quoted: Boolean = false,
    /** The picture an object character at an index of the text stands for; -1 (or null) when it is none. */
    val imageAt: ((Int) -> Int)? = null,
    val imagePixels: ((Int) -> Long)? = null,
)

/** The columns of a paragraph, and the room before and after them. */
internal class ParagraphColumns(val columns: List<VerticalColumn>, val gapBeforePx: Int, val gapAfterPx: Int)

private const val MAX_PUSHED = 2
private const val SPACE_ADVANCE_EM = 0.3f
private const val ANNOTATION_ROOM_EM = 0.5f
private const val SUBSCRIPT_SCALE = 0.75f
private const val STOP_SHIFT_EM = 0.5f

/** One thing set in a column, before it has a place. */
@Suppress("LongParameterList") // One thing set in a column: what it is, how big, how it breaks and what it is drawn as.
internal class VerticalUnit(
    val kind: VerticalGlyphKind,
    val text: String,
    val advance: Int,
    val sizePx: Int,
    val style: VerticalGlyphStyle,
    val textStart: Int,
    val textEnd: Int,
    val sourceStart: Int,
    val sourceEnd: Int,
    val noStart: Boolean = false,
    val noEnd: Boolean = false,
    val mayHang: Boolean = false,
    val imageIndex: Int = -1,
    val declaredPixels: Long = 0,
    val shiftXEm: Float = 0f,
    val shiftYEm: Float = 0f,
    val scaleX: Float = 1f,
)

private const val FLAG_BOLD = 1
private const val FLAG_ITALIC = 2
private const val FLAG_UNDERLINE = 4
private const val FLAG_STRIKE = 8
private const val FLAG_LINK = 16
private const val FLAG_SUPER = 32
private const val FLAG_SUB = 64
private const val FLAG_TCY = 128

/** What the spans say of each character of the paragraph, as flags and a size in steps. */
private class CharacterStyles(paragraph: VerticalParagraph) {
    val flags = IntArray(paragraph.to - paragraph.from)
    val scaleSteps = IntArray(paragraph.to - paragraph.from) { RichBlock.NORMAL_FONT_SCALE_STEPS }

    init {
        val base = (if (paragraph.bold) FLAG_BOLD else 0) or (if (paragraph.italic) FLAG_ITALIC else 0)
        if (base != 0) flags.fill(base)
        for (span in paragraph.spans) {
            val flag = when (span.kind) {
                RichSpanKind.STRONG -> FLAG_BOLD
                RichSpanKind.EMPHASIS -> FLAG_ITALIC
                RichSpanKind.UNDERLINE -> FLAG_UNDERLINE
                RichSpanKind.STRIKE -> FLAG_STRIKE
                RichSpanKind.LINK, RichSpanKind.NOTE_REF -> FLAG_LINK
                RichSpanKind.SUPERSCRIPT -> FLAG_SUPER
                RichSpanKind.SUBSCRIPT -> FLAG_SUB
                RichSpanKind.TCY -> FLAG_TCY
                else -> 0
            }
            val from = maxOf(span.start, paragraph.from) - paragraph.from
            val to = minOf(span.end, paragraph.to) - paragraph.from
            for (at in from until to) {
                flags[at] = flags[at] or flag
                if (span.kind == RichSpanKind.SMALL) scaleSteps[at] = span.scaleSteps
            }
        }
    }
}

private fun styleOfFlags(flags: Int): VerticalGlyphStyle = VerticalGlyphStyle(
    bold = flags and FLAG_BOLD != 0,
    italic = flags and FLAG_ITALIC != 0,
    underline = flags and FLAG_UNDERLINE != 0 || flags and FLAG_LINK != 0,
    strike = flags and FLAG_STRIKE != 0,
    link = flags and FLAG_LINK != 0,
    shift = when {
        flags and FLAG_SUPER != 0 -> 1
        flags and FLAG_SUB != 0 -> -1
        else -> 0
    },
)

private fun CharSequence.codePointAtIndex(index: Int): Int {
    val high = this[index]
    if (high.isHighSurrogate() && index + 1 < length && this[index + 1].isLowSurrogate()) {
        return 0x10000 + ((high.code - 0xD800) shl 10) + (this[index + 1].code - 0xDC00)
    }
    return high.code
}

private fun lengthOf(codePoint: Int): Int = if (codePoint >= 0x10000) 2 else 1

/** Sets the text of paragraphs in columns (docs/architecture/0010 section 3.12.3). */
internal class VerticalFlow(private val metrics: VerticalMetrics) {
    /** The columns [paragraph] is set in. A paragraph with nothing in it has none. */
    fun columnsOf(paragraph: VerticalParagraph): ParagraphColumns {
        val size = (metrics.emPx * paragraph.sizeScale + HALF).toInt().coerceAtLeast(1)
        val units = VerticalUnits(paragraph, metrics, size).build()
        val gapBefore = metrics.px(paragraph.spaceBeforeEm)
        val gapAfter = metrics.px(paragraph.spaceAfterEm)
        if (units.isEmpty()) return ParagraphColumns(emptyList(), gapBefore, gapAfter)
        val blockHead = (paragraph.blockIndentEm * size + HALF).toInt()
        val firstHead = blockHead + (paragraph.firstIndentEm * size + HALF).toInt()
        val length = metrics.pageHeightPx
        val slices = slice(units) { column -> (length - if (column == 0) firstHead else blockHead).coerceAtLeast(size) }
        val annotations = annotationsOf(paragraph, units)
        val columns = slices.mapIndexed { column, slice ->
            buildColumn(paragraph, units, slice, if (column == 0) firstHead else blockHead, size, annotations, slices)
        }
        return ParagraphColumns(columns, gapBefore, gapAfter)
    }

    /** The units [first] until [end] of a column, and whether its last unit hangs below the end. */
    internal class Slice(val first: Int, val end: Int, val hangs: Boolean)

    /**
     * Cuts [units] into columns, each as long as [capacity] of its number says, with no column that begins with a mark that may not
     * begin one, or ends with one that may not end one (docs/architecture/0010 section 3.12.3): the last unit of a column is moved to the
     * next one, up to twice; a stop or comma that would begin a column, when that cannot be mended, hangs below the end of the last.
     */
    internal fun slice(units: List<VerticalUnit>, capacity: (column: Int) -> Int): List<Slice> {
        val slices = ArrayList<Slice>()
        var first = 0
        var column = 0
        while (first < units.size) {
            val cap = capacity(column)
            var end = first
            var used = 0
            while (end < units.size && used + units[end].advance <= cap) {
                used += units[end].advance
                end++
            }
            if (end == first) end = first + 1
            var hangs = false
            if (end < units.size) {
                val cut = columnCut(units, first, end)
                when {
                    cut != NO_CUT -> end = cut
                    units[end].mayHang && used + units[end].advance <= cap + units[end].sizePx -> {
                        end++
                        hangs = true
                    }
                }
            }
            slices += Slice(first, end, hangs)
            first = end
            column++
        }
        return slices
    }

    /**
     * Where a column that would take the units [first] until [end] is cut instead so that the next one does not begin with a mark that may
     * not begin one nor this one end with one that may not end one: the last units are moved to the next column, at most [MAX_PUSHED].
     * [NO_CUT] when that cannot be made right.
     */
    private fun columnCut(units: List<VerticalUnit>, first: Int, end: Int): Int {
        var cut = end
        var pushed = 0
        while (cut - first > 1 && pushed < MAX_PUSHED && units.cutIsWrongAt(cut)) {
            cut--
            pushed++
        }
        return if (units.cutIsWrongAt(cut)) NO_CUT else cut
    }

    private fun List<VerticalUnit>.cutIsWrongAt(cut: Int): Boolean = this[cut].noStart || this[cut - 1].noEnd

    private class RubyOrMark(val kind: VerticalAnnotationKind, val first: Int, val last: Int, val text: String)

    /** The ruby and the marks of [paragraph] as the units they cover. */
    private fun annotationsOf(paragraph: VerticalParagraph, units: List<VerticalUnit>): List<RubyOrMark> {
        val found = paragraph.spans
            .filter { it.kind == RichSpanKind.RUBY || it.kind == RichSpanKind.EMPHASIS_MARK }
            .flatMap { span ->
                val first = firstUnitAtOrAfter(units, span.start)
                val last = firstUnitAtOrAfter(units, span.end) - 1
                when {
                    last < first -> emptyList()
                    span.kind == RichSpanKind.RUBY ->
                        listOfNotNull(span.text?.takeIf { it.isNotBlank() }?.let { RubyOrMark(VerticalAnnotationKind.RUBY, first, last, it) })
                    else -> {
                        val mark = richEmphasisGlyph(span.emphasis ?: RichEmphasisStyle.SESAME, span.filled)
                        (first..last).map { RubyOrMark(VerticalAnnotationKind.EMPHASIS, it, it, mark) }
                    }
                }
            }
        // A character under a ruby has no mark: the ruby comes first.
        val rubies = found.filter { it.kind == VerticalAnnotationKind.RUBY }
        return found.filter { it.kind == VerticalAnnotationKind.RUBY || rubies.none { ruby -> it.first in ruby.first..ruby.last } }
    }

    private fun firstUnitAtOrAfter(units: List<VerticalUnit>, textIndex: Int): Int {
        var low = 0
        var high = units.size
        while (low < high) {
            val middle = (low + high) ushr 1
            if (units[middle].textStart >= textIndex) high = middle else low = middle + 1
        }
        return low
    }

    @Suppress("LongParameterList") // One column: what it is cut from, how it is set and what is drawn beside it.
    private fun buildColumn(
        paragraph: VerticalParagraph,
        units: List<VerticalUnit>,
        slice: Slice,
        head: Int,
        size: Int,
        annotations: List<RubyOrMark>,
        slices: List<Slice>,
    ): VerticalColumn {
        val used = (slice.first until slice.end).sumOf { units[it].advance }
        val room = metrics.pageHeightPx - head
        val offset = when (paragraph.align) {
            RichAlign.CENTER -> ((room - used) / 2).coerceAtLeast(0)
            RichAlign.END -> (room - used).coerceAtLeast(0)
            else -> 0
        }
        var y = head + offset
        val glyphs = ArrayList<VerticalGlyph>(slice.end - slice.first)
        val tops = IntArray(slice.end - slice.first)
        for (index in slice.first until slice.end) {
            val unit = units[index]
            tops[index - slice.first] = y
            glyphs += VerticalGlyph(
                kind = unit.kind, text = unit.text, y = y, advance = unit.advance, sizePx = unit.sizePx, style = unit.style,
                sourceStart = unit.sourceStart, sourceEnd = unit.sourceEnd,
                hanging = slice.hangs && index == slice.end - 1,
                imageIndex = unit.imageIndex, declaredPixels = unit.declaredPixels,
                shiftXEm = unit.shiftXEm, shiftYEm = unit.shiftYEm, scaleX = unit.scaleX,
            )
            y += unit.advance
        }
        val drawn = ArrayList<VerticalAnnotation>()
        for (annotation in annotations) {
            val first = maxOf(annotation.first, slice.first)
            val last = minOf(annotation.last, slice.end - 1)
            if (last < first) continue
            val top = tops[first - slice.first]
            val length = tops[last - slice.first] + units[last].advance - top
            val text = if (annotation.kind == VerticalAnnotationKind.RUBY) rubyPartOf(annotation, first, last, slices) else annotation.text
            if (text.isNotEmpty()) drawn += VerticalAnnotation(annotation.kind, top, length, text)
        }
        val room2 = if (drawn.isEmpty()) 0 else (size * ANNOTATION_ROOM_EM + HALF).toInt()
        val pitch = (size * metrics.lineHeightMultiplier + HALF).toInt().coerceAtLeast(1) + room2
        val sourceEnd = units[slice.end - 1].sourceEnd
        return VerticalColumn(
            xRight = 0,
            pitch = pitch,
            annotationRoom = room2,
            glyphs = glyphs,
            annotations = drawn,
            sourceStart = units[slice.first].sourceStart,
            sourceEnd = sourceEnd,
            quoted = paragraph.quoted,
            headPx = head,
        )
    }

    /** The part of a ruby's reading that is for the units [first] to [last] of its column, when it runs over several columns. */
    private fun rubyPartOf(ruby: RubyOrMark, first: Int, last: Int, slices: List<Slice>): String {
        val parts = slices.mapNotNull { slice ->
            val from = maxOf(ruby.first, slice.first)
            val to = minOf(ruby.last, slice.end - 1)
            if (to >= from) Triple(slice, from, to) else null
        }
        if (parts.size <= 1) return ruby.text
        val readings = richRubySplit(ruby.text, parts.map { (_, from, to) -> to - from + 1 })
        val position = parts.indexOfFirst { (_, from, to) -> from == first && to == last }
        return readings.getOrElse(position) { "" }
    }

    /** A column of a vertical line (the rule between sections), [pitch] wide. */
    fun ruleColumn(sourceOffset: Int, size: Int = metrics.emPx.toInt()): VerticalColumn {
        val pitch = (size * metrics.lineHeightMultiplier + HALF).toInt().coerceAtLeast(1)
        return VerticalColumn(0, pitch, 0, emptyList(), emptyList(), sourceOffset, sourceOffset, rule = true)
    }

    private companion object {
        const val HALF = 0.5f
        const val NO_CUT = -1
    }

    /** Turns the text of a paragraph into the units it is set in. */
    private class VerticalUnits(
        private val paragraph: VerticalParagraph,
        private val metrics: VerticalMetrics,
        private val size: Int,
    ) {
        private val text = paragraph.text
        private val styles = CharacterStyles(paragraph)
        private val units = ArrayList<VerticalUnit>()

        private fun flagsAt(index: Int): Int = styles.flags[index - paragraph.from]

        private fun sizeAt(index: Int): Int {
            val flags = flagsAt(index)
            var scale = styles.scaleSteps[index - paragraph.from].toFloat() / RichBlock.NORMAL_FONT_SCALE_STEPS
            if (flags and (FLAG_SUPER or FLAG_SUB) != 0) scale *= SUBSCRIPT_SCALE
            return (size * scale + HALF).toInt().coerceAtLeast(1)
        }

        fun build(): List<VerticalUnit> {
            paragraph.marker?.let { addMarker(it) }
            var index = paragraph.from
            while (index < paragraph.to) {
                index = addAt(index)
            }
            return units
        }

        private fun addMarker(marker: String) {
            val start = paragraph.sourceOf(paragraph.from)
            marker.forEach { character ->
                units += VerticalUnit(
                    VerticalGlyphKind.UPRIGHT, character.toString(), size, size, VerticalGlyphStyle(), paragraph.from, paragraph.from, start, start,
                )
            }
        }

        /** Sets what begins at [index] and returns where what is left begins. */
        private fun addAt(index: Int): Int {
            val codePoint = text.codePointAtIndex(index)
            var end = index + lengthOf(codePoint)
            while (end < paragraph.to && isClusterExtender(text.codePointAtIndex(end))) end += lengthOf(text.codePointAtIndex(end))
            end = minOf(end, paragraph.to)
            return when {
                flagsAt(index) and FLAG_TCY != 0 -> addCombinedSpan(index)
                codePoint == '\n'.code || codePoint == '\r'.code -> end
                codePoint == OBJECT_CODE -> addObject(index).let { end }
                codePoint == ' '.code || codePoint == '\t'.code -> addSpace(index).let { end }
                verticalOrientationOf(codePoint) == VerticalOrientation.ROTATED -> addTurnedWord(index)
                else -> addSingle(index, end, codePoint).let { end }
            }
        }

        private fun source(from: Int, to: Int) = paragraph.sourceOf(from) to paragraph.sourceOf(to)

        private fun add(unit: VerticalUnit) {
            units += unit
        }

        private fun addSpace(index: Int) {
            val (start, end) = source(index, index + 1)
            val flags = flagsAt(index)
            add(
                VerticalUnit(
                    VerticalGlyphKind.SPACE, " ", (size * SPACE_ADVANCE_EM + HALF).toInt().coerceAtLeast(1), size,
                    styleOfFlags(flags), index, index + 1, start, end,
                ),
            )
        }

        private fun addObject(index: Int) {
            val (start, end) = source(index, index + 1)
            val image = paragraph.imageAt?.invoke(index) ?: -1
            val unitSize = sizeAt(index)
            val flags = flagsAt(index)
            if (image >= 0) {
                add(
                    VerticalUnit(
                        VerticalGlyphKind.OBJECT, "", unitSize, unitSize, styleOfFlags(flags), index, index + 1, start, end,
                        imageIndex = image, declaredPixels = paragraph.imagePixels?.invoke(index) ?: 0,
                    ),
                )
            } else {
                add(
                    VerticalUnit(
                        VerticalGlyphKind.UPRIGHT, RICH_INLINE_OBJECT_MARK.toString(), unitSize, unitSize, styleOfFlags(flags),
                        index, index + 1, start, end,
                    ),
                )
            }
        }

        /** A span the layout marks as tate-chu-yoko: combined into one cell when it is short, else it is turned. */
        private fun addCombinedSpan(index: Int): Int {
            var end = index
            while (end < paragraph.to && flagsAt(end) and FLAG_TCY != 0) end++
            val piece = text.subSequence(index, end).toString()
            if (piece.length <= TCY_SPAN_MAX_CHARS) {
                addCombined(index, end, piece)
            } else {
                addRotatedRun(index, end, piece)
            }
            return end
        }

        private fun addCombined(from: Int, to: Int, piece: String) {
            val flags = flagsAt(from)
            val unitSize = sizeAt(from)
            val width = metrics.runWidth(piece, unitSize, flags and FLAG_BOLD != 0, false)
            val scale = tateChuYokoScale(width, unitSize)
            val (start, end) = source(from, to)
            if (scale == null) {
                addRotatedRun(from, to, piece)
                return
            }
            add(
                VerticalUnit(
                    VerticalGlyphKind.COMBINED, piece, unitSize, unitSize, styleOfFlags(flags), from, to, start, end, scaleX = scale,
                ),
            )
        }

        private fun addRotatedRun(from: Int, to: Int, piece: String) {
            val flags = flagsAt(from)
            val unitSize = sizeAt(from)
            val width = metrics.runWidth(piece, unitSize, flags and FLAG_BOLD != 0, flags and FLAG_ITALIC != 0).coerceAtLeast(1)
            // A single code point (one char, or a surrogate pair) cannot be split further, however wide it is.
            val single = from + lengthOf(text.codePointAtIndex(from)) >= to
            if (width <= metrics.pageHeightPx || single) {
                val (start, end) = source(from, to)
                add(
                    VerticalUnit(
                        VerticalGlyphKind.ROTATED, piece, width, unitSize, styleOfFlags(flags), from, to, start, end,
                    ),
                )
                return
            }
            // Longer than a column is: set a character at a time.
            var at = from
            while (at < to) {
                val next = minOf(to, at + lengthOf(text.codePointAtIndex(at)))
                addRotatedRun(at, next, text.subSequence(at, next).toString())
                at = next
            }
        }

        /** Whether the character at [index] goes on a word of turned characters whose style flags are [flags]. */
        private fun continuesTurnedWord(index: Int, flags: Int): Boolean {
            val codePoint = text.codePointAtIndex(index)
            val isBlank = codePoint == ' '.code || codePoint == '\t'.code
            val sameStyle = flagsAt(index) == flags && flagsAt(index) and FLAG_TCY == 0
            return !isBlank && verticalOrientationOf(codePoint) == VerticalOrientation.ROTATED && sameStyle
        }

        /** A word of turned characters: the digits of it may be combined, the rest is turned as one. */
        private fun addTurnedWord(index: Int): Int {
            val flags = flagsAt(index)
            var end = index
            while (end < paragraph.to && continuesTurnedWord(end, flags)) end += lengthOf(text.codePointAtIndex(end))
            end = minOf(end, paragraph.to)
            val word = text.subSequence(index, end).toString()
            var offset = 0
            for (piece in asciiPieces(word)) {
                val from = index + offset
                val to = from + piece.text.length
                when (piece.setting) {
                    VerticalRunSetting.COMBINED -> addCombined(from, to, piece.text)
                    VerticalRunSetting.UPRIGHT -> addUprightRun(from, to, piece.text)
                    VerticalRunSetting.ROTATED -> addRotatedRun(from, to, piece.text)
                }
                offset += piece.text.length
            }
            return end
        }

        private fun addUprightRun(from: Int, to: Int, piece: String) {
            val flags = flagsAt(from)
            val unitSize = sizeAt(from)
            val (start, end) = source(from, to)
            add(VerticalUnit(VerticalGlyphKind.UPRIGHT, piece, unitSize, unitSize, styleOfFlags(flags), from, to, start, end))
        }

        private fun addSingle(index: Int, end: Int, codePoint: Int) {
            val flags = flagsAt(index)
            val unitSize = sizeAt(index)
            val (start, sourceEnd) = source(index, end)
            val orientation = verticalOrientationOf(codePoint)
            val style = styleOfFlags(flags)
            val piece = text.subSequence(index, end).toString()
            val noStart = verticalNoStart(codePoint)
            val noEnd = verticalNoEnd(codePoint)
            val hang = verticalMayHang(codePoint)
            val form = VerticalPunctuation.drawnForm(codePoint)
            val variant = orientation == VerticalOrientation.ROTATED_VARIANT || orientation == VerticalOrientation.UPRIGHT_VARIANT
            val unit = when {
                form != null && metrics.strategy == VerticalPunctuationStrategy.PRESENTATION_FORMS -> VerticalUnit(
                    VerticalGlyphKind.SUBSTITUTED, form.toChar().toString(), unitSize, unitSize, style, index, end, start, sourceEnd,
                    noStart, noEnd, hang,
                )
                variant && metrics.strategy == VerticalPunctuationStrategy.FONT_VERT_FEATURE -> VerticalUnit(
                    VerticalGlyphKind.FEATURED, piece, unitSize, unitSize, style, index, end, start, sourceEnd, noStart, noEnd, hang,
                )
                orientation == VerticalOrientation.ROTATED_VARIANT -> VerticalUnit(
                    VerticalGlyphKind.ROTATED, piece, unitSize, unitSize, style, index, end, start, sourceEnd, noStart, noEnd, hang,
                )
                // A stop or comma with no vertical form is moved to the upper right of its cell, where the vertical one stands.
                orientation == VerticalOrientation.UPRIGHT_VARIANT && hang -> VerticalUnit(
                    VerticalGlyphKind.UPRIGHT, piece, unitSize, unitSize, style, index, end, start, sourceEnd, noStart, noEnd, hang,
                    shiftXEm = STOP_SHIFT_EM, shiftYEm = -STOP_SHIFT_EM,
                )
                else -> VerticalUnit(
                    VerticalGlyphKind.UPRIGHT, piece, unitSize, unitSize, style, index, end, start, sourceEnd, noStart, noEnd, hang,
                )
            }
            add(unit)
        }
    }
}

private const val OBJECT_CODE = 0xFFFC

/** A run of ASCII characters of a word and how it is set. */
internal class AsciiPiece(val text: String, val setting: VerticalRunSetting)

private fun Char.isAsciiAlphanumeric(): Boolean = this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9'

private fun Char.isAsciiSign(): Boolean = this == '!' || this == '?'

/**
 * The end of the piece of [word] that begins at [at]: a number or word of letters and digits (a `.` or `,` between two digits is part of
 * it), a string of `!` and `?`, or a string of anything else.
 */
private fun pieceEnd(word: String, at: Int): Int {
    val first = word[at]
    var end = at + 1
    when {
        first.isAsciiAlphanumeric() -> while (end < word.length && (word[end].isAsciiAlphanumeric() || word.isDecimalSeparator(end, at))) end++
        first.isAsciiSign() -> while (end < word.length && word[end].isAsciiSign()) end++
        else -> while (end < word.length && !word[end].isAsciiAlphanumeric() && !word[end].isAsciiSign()) end++
    }
    return end
}

/**
 * The word [word] of characters that are turned, cut into the pieces that are set one way: the digits that stand alone (tate-chu-yoko or
 * upright), the pairs of `!` and `?`, and the rest, which is turned and is kept together.
 */
internal fun asciiPieces(word: String): List<AsciiPiece> {
    val pieces = ArrayList<AsciiPiece>()
    var at = 0
    while (at < word.length) {
        val end = pieceEnd(word, at)
        val run = word.substring(at, end)
        val standsAlone = word[at].isAsciiAlphanumeric() || word[at].isAsciiSign()
        val setting = if (standsAlone) verticalRunSetting(run) else VerticalRunSetting.ROTATED
        val previous = pieces.lastOrNull()
        if (previous != null && previous.setting == VerticalRunSetting.ROTATED && setting == VerticalRunSetting.ROTATED) {
            pieces[pieces.lastIndex] = AsciiPiece(previous.text + run, VerticalRunSetting.ROTATED)
        } else {
            pieces += AsciiPiece(run, setting)
        }
        at = end
    }
    return pieces
}

/** Whether the `.` or `,` at [at] stands between two digits of the number that began at [start] (3.14 is one number, set turned). */
private fun String.isDecimalSeparator(at: Int, start: Int): Boolean {
    val separator = this[at] == '.' || this[at] == ','
    return separator && at > start && at + 1 < length && this[at - 1] in '0'..'9' && this[at + 1] in '0'..'9'
}
