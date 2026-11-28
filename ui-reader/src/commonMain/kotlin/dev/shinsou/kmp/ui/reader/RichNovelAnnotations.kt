package dev.shinsou.kmp.ui.reader

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp
import dev.shinsou.kmp.domain.content.RichEmphasisStyle

/** The size of ruby and of emphasis marks, relative to the text they are over (docs/architecture/0010 section 3.6). */
internal const val RICH_RUBY_SCALE: Float = 0.5f

/** Text of [text] drawn centred on [centerX], its top at [top], in the size [fontSize]: where a line of a ruby or an emphasis mark goes. */
internal class RichAnnotationBox(val centerX: Float, val top: Float, val text: String)

/**
 * The reading [reading] of a ruby shared among [weights] parts (the characters of the base text that lie on each line), in
 * proportion to them: every character of the reading is in exactly one part, and the parts are in order.
 */
internal fun richRubySplit(reading: String, weights: List<Int>): List<String> {
    if (weights.size <= 1) return listOf(reading)
    val total = weights.sum().coerceAtLeast(1)
    val parts = ArrayList<String>(weights.size)
    var taken = 0
    var cumulative = 0
    weights.forEach { weight ->
        cumulative += weight
        val upTo = (reading.length.toLong() * cumulative / total).toInt().coerceIn(taken, reading.length)
        parts += reading.substring(taken, upTo)
        taken = upTo
    }
    return parts
}

/** One line's part of a ruby: the characters [start] to [end] of the run, on [line]. */
private class RubyLinePart(val line: Int, val start: Int, val end: Int)

private fun rubyLineParts(layout: TextLayoutResult, mark: RichRubyMark): List<RubyLinePart> {
    val last = layout.getLineForOffset((mark.end - 1).coerceAtLeast(mark.start))
    val first = layout.getLineForOffset(mark.start)
    return (first..last).mapNotNull { line ->
        val start = maxOf(mark.start, layout.getLineStart(line))
        val end = minOf(mark.end, layout.getLineEnd(line, visibleEnd = true))
        if (end > start) RubyLinePart(line, start, end) else null
    }
}

/**
 * Where each ruby of the run is drawn: over the characters it belongs to, centred on them, at the top of their line, where the
 * line's extra height ([richAnnotatedLineStyle]) leaves room. A ruby over characters that run onto more lines is shared among them.
 */
internal fun richRubyBoxes(layout: TextLayoutResult, rubies: List<RichRubyMark>): List<RichAnnotationBox> = rubies.flatMap { mark ->
    val parts = rubyLineParts(layout, mark)
    val readings = richRubySplit(mark.reading, parts.map { it.end - it.start })
    parts.mapIndexedNotNull { position, part ->
        val reading = readings[position]
        if (reading.isEmpty()) return@mapIndexedNotNull null
        val left = layout.getBoundingBox(part.start).left
        val right = layout.getBoundingBox(part.end - 1).right
        RichAnnotationBox((left + right) / 2f, layout.getLineTop(part.line), reading)
    }
}

/** The character a mark of [style] is drawn as. */
internal fun richEmphasisGlyph(style: RichEmphasisStyle, filled: Boolean): String = when (style) {
    RichEmphasisStyle.SESAME -> if (filled) "﹅" else "﹆"
    RichEmphasisStyle.DOT -> if (filled) "•" else "◦"
    RichEmphasisStyle.CIRCLE -> if (filled) "●" else "○"
    RichEmphasisStyle.TRIANGLE -> if (filled) "▲" else "△"
    RichEmphasisStyle.DOUBLE_CIRCLE -> if (filled) "◉" else "◎"
}

/**
 * Where the emphasis marks of the run are drawn: one over each character (not a space) of the marked text, centred on it at the top
 * of its line, where a ruby goes, so a character under a ruby has no mark (the ruby comes first).
 */
internal fun richEmphasisBoxes(layout: TextLayoutResult, run: RichRun): List<RichAnnotationBox> = run.emphases.flatMap { mark ->
    val glyph = richEmphasisGlyph(mark.style, mark.filled)
    (mark.start until mark.end.coerceAtMost(layout.layoutInput.text.length)).mapNotNull { at ->
        val character = layout.layoutInput.text[at]
        if (character.isWhitespace() || run.rubies.any { at >= it.start && at < it.end }) return@mapNotNull null
        val box = layout.getBoundingBox(at)
        RichAnnotationBox((box.left + box.right) / 2f, layout.getLineTop(layout.getLineForOffset(at)), glyph)
    }
}

/** The style ruby and emphasis marks over text set in [text] are drawn in: [RICH_RUBY_SCALE] of its size, in the text's colour. */
internal fun richAnnotationStyle(text: TextStyle): TextStyle = text.copy(
    fontSize = (text.fontSize.value * RICH_RUBY_SCALE).sp,
    lineHeight = TextUnit.Unspecified,
    letterSpacing = 0.sp,
    textAlign = TextAlign.Center,
    textIndent = null,
)

/** Draws the ruby and the emphasis marks of [run] over the text laid out as [layout]. */
internal fun DrawScope.drawRichAnnotations(layout: TextLayoutResult, run: RichRun, style: TextStyle, measurer: TextMeasurer) {
    if (run.rubies.isEmpty() && run.emphases.isEmpty()) return
    val small = richAnnotationStyle(style)
    (richRubyBoxes(layout, run.rubies) + richEmphasisBoxes(layout, run)).forEach { box ->
        val measured = measurer.measure(box.text, small)
        drawText(measured, topLeft = Offset(box.centerX - measured.size.width / 2f, box.top))
    }
}
