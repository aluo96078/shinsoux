package dev.shinsou.kmp.ui.reader

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp
import kotlin.math.max
import kotlin.math.roundToInt

/** How many glyph layouts are kept (docs/architecture/0010 section 3.12.6): about a book's common characters. */
/**
 * How many glyph layouts the cache keeps: about 2.6 KB each on the desktop, so a full cache is under the 8 MB of docs/architecture/0010
 * section 5 (4,096 of them were 10 MB), and over the 2,000 or so characters a book of Japanese keeps coming back to.
 */
internal const val VERTICAL_GLYPH_CACHE_SIZE: Int = 3_072

/** What a glyph layout is made from: the character or run, its size in pixels, its weight and slant, and whether the font's `vert` feature is on. */
internal data class VerticalGlyphKey(val text: String, val sizePx: Int, val bold: Boolean = false, val italic: Boolean = false, val vert: Boolean = false)

/**
 * The layouts of the glyphs of vertical text, kept by what they are drawn from (the character or run, its size and weight), so a page
 * of a few hundred glyphs is a few hundred lookups. It is made for one style and one density and thrown away with them.
 */
internal class VerticalGlyphCache(
    private val measurer: TextMeasurer,
    private val textStyle: TextStyle,
    private val capacity: Int = VERTICAL_GLYPH_CACHE_SIZE,
) {
    private val entries = LinkedHashMap<VerticalGlyphKey, TextLayoutResult>()

    val size: Int get() = entries.size

    fun layout(key: VerticalGlyphKey, density: Density): TextLayoutResult {
        entries.remove(key)?.let { kept ->
            entries[key] = kept
            return kept
        }
        val made = measurer.measure(
            text = AnnotatedString(key.text),
            style = textStyle.copy(
                fontSize = with(density) { key.sizePx.toFloat().toSp() },
                lineHeight = TextUnit.Unspecified,
                letterSpacing = 0.sp,
                fontWeight = if (key.bold) FontWeight.Bold else textStyle.fontWeight,
                fontStyle = if (key.italic) FontStyle.Italic else textStyle.fontStyle,
                textIndent = null,
                fontFeatureSettings = if (key.vert) "vert" else textStyle.fontFeatureSettings,
            ),
            overflow = TextOverflow.Clip,
            softWrap = false,
            maxLines = 1,
            constraints = Constraints(),
        )
        entries[key] = made
        if (entries.size > capacity) entries.remove(entries.keys.first())
        return made
    }
}

/** The glyph cache the pages of one reader surface share, so one budget covers them all; null outside a surface. */
internal val LocalVerticalGlyphCache = compositionLocalOf<VerticalGlyphCache?> { null }

/** One [VerticalGlyphCache] for [textStyle] at the current density, kept for as long as they stay the same. */
@Composable
internal fun rememberVerticalGlyphCache(textStyle: TextStyle): VerticalGlyphCache {
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer(cacheSize = 16)
    return remember(measurer, textStyle, density) { VerticalGlyphCache(measurer, textStyle) }
}

/**
 * What the pages of one reader surface share: the rich content and link handler they are of, one glyph cache for all of them (one
 * budget, one hit rate), and the decoded pictures, which are kept for as long as a surface is in composition.
 */
@Composable
internal fun ReaderSurfaceProviders(
    content: RichNovelContent?,
    onLink: ((RichLinkTarget) -> Unit)?,
    textStyle: TextStyle,
    pages: @Composable () -> Unit,
) {
    RichImageCacheLifetime()
    val glyphCache = rememberVerticalGlyphCache(textStyle)
    CompositionLocalProvider(
        LocalRichNovelContent provides content,
        LocalRichLinkHandler provides onLink,
        LocalVerticalGlyphCache provides glyphCache,
        content = pages,
    )
}

/** Where, in a cell [cell] tall whose middle is at [center], the top of a line of text goes for the middle of its glyphs to be there. */
private fun TextLayoutResult.topFor(center: Float, cell: Int): Float = center + cell * BASELINE_BELOW_CENTER - firstBaseline

/** In a font's em box the ideograph's middle is this far (in ems) above the baseline. */
private const val BASELINE_BELOW_CENTER = 0.38f

/**
 * One page of vertical text (docs/architecture/0010 section 3.12.6): the glyphs are where the pagination put them, so drawing
 * a page is reading the model. A tap on a link goes to the link before the page's tap zones see it.
 */
@Composable
internal fun VerticalNovelPage(page: NovelVisualPage.Vertical, textStyle: TextStyle, modifier: Modifier = Modifier) {
    // The reader surface's cache, shared by all its pages; one of its own only where there is no surface (a lone page).
    val cache = LocalVerticalGlyphCache.current ?: rememberVerticalGlyphCache(textStyle)
    val content = LocalRichNovelContent.current
    val onLink = LocalRichLinkHandler.current
    Box(
        modifier
            .fixedSizePx(page.widthPx, page.heightPx)
            .drawBehind { drawVerticalPage(page, cache, textStyle.color) }
            .verticalLinkTaps(page, content?.index, onLink),
    ) {
        page.columns.forEach { column ->
            column.glyphs.filter { it.kind == VerticalGlyphKind.OBJECT }.forEach { glyph ->
                Box(
                    Modifier
                        .offset { IntOffset((column.centerX - glyph.advance / 2f).roundToInt(), glyph.y) }
                        .fixedSizePx(glyph.advance, glyph.advance),
                ) {
                    RichInlinePicture(RichInlineImage(0, glyph.imageIndex, glyph.declaredPixels), glyph.advance)
                }
            }
        }
    }
}

private fun Modifier.verticalLinkTaps(
    page: NovelVisualPage.Vertical,
    index: RichLayoutIndex?,
    onLink: ((RichLinkTarget) -> Unit)?,
): Modifier {
    if (index == null || onLink == null) return this
    return pointerInput(page, index, onLink) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            val target = page.offsetAt(down.position.x, down.position.y)?.let { richLinkAt(index, it) } ?: return@awaitEachGesture
            down.consume()
            val up = waitForUpOrCancellation()
            if (up != null) {
                up.consume()
                onLink(target)
            }
        }
    }
}

/** Draws [page]: every glyph where it was placed, then the ruby and marks, the lines under and through text, the rules. */
internal fun DrawScope.drawVerticalPage(page: NovelVisualPage.Vertical, cache: VerticalGlyphCache, color: androidx.compose.ui.graphics.Color) {
    page.columns.forEach { column ->
        when {
            column.rule -> drawColumnRule(column, page.heightPx, color)
            else -> {
                if (column.quoted) drawQuoteHead(column, color)
                column.glyphs.forEach { glyph -> drawGlyph(glyph, column, cache) }
                column.annotations.forEach { annotation -> drawAnnotation(annotation, column, cache) }
                drawLines(column, color)
            }
        }
    }
}

private const val RULE_SHARE = 3

private fun DrawScope.drawColumnRule(column: VerticalColumn, height: Int, color: androidx.compose.ui.graphics.Color) {
    val x = column.centerX
    drawLine(color.copy(alpha = RULE_ALPHA), Offset(x, height / RULE_SHARE.toFloat()), Offset(x, height * (RULE_SHARE - 1) / RULE_SHARE.toFloat()), strokeWidth = 1f)
}

private fun DrawScope.drawQuoteHead(column: VerticalColumn, color: androidx.compose.ui.graphics.Color) {
    val y = column.headPx / 2f
    val half = column.glyphs.firstOrNull()?.sizePx?.div(2f) ?: return
    drawLine(color.copy(alpha = RULE_ALPHA), Offset(column.centerX - half, y), Offset(column.centerX + half, y), strokeWidth = 2f)
}

private const val RULE_ALPHA = 0.6f

private fun DrawScope.drawGlyph(glyph: VerticalGlyph, column: VerticalColumn, cache: VerticalGlyphCache) {
    if (glyph.kind == VerticalGlyphKind.SPACE || glyph.kind == VerticalGlyphKind.OBJECT || glyph.text.isEmpty()) return
    val size = glyph.sizePx
    var cx = column.centerX + glyph.shiftXEm * size
    val cy = glyph.y + glyph.advance / 2f + glyph.shiftYEm * size
    // Above and below the line, as small as it is, on the side of the cell the shift says.
    cx += glyph.style.shift * size * SHIFT_EM
    val rotated = glyph.kind == VerticalGlyphKind.ROTATED
    val layout = cache.layout(VerticalGlyphKey(glyph.text, size, glyph.style.bold, glyph.style.italic && rotated, glyph.kind == VerticalGlyphKind.FEATURED), this)
    val topLeft = Offset(cx - layout.size.width / 2f, layout.topFor(cy, size))
    when (glyph.kind) {
        VerticalGlyphKind.ROTATED -> rotate(degrees = 90f, pivot = Offset(cx, cy)) { drawText(layout, topLeft = topLeft) }
        VerticalGlyphKind.COMBINED -> scale(glyph.scaleX, 1f, pivot = Offset(cx, cy)) { drawText(layout, topLeft = topLeft) }
        else -> drawText(layout, topLeft = topLeft)
    }
}

private const val SHIFT_EM = 0.25f

/** Ruby, a character to a cell half the size, upright, down the right of the glyphs it reads; or an emphasis mark by each glyph. */
private fun DrawScope.drawAnnotation(annotation: VerticalAnnotation, column: VerticalColumn, cache: VerticalGlyphCache) {
    val size = column.annotationRoom.coerceAtLeast(1)
    val x = column.xRight - column.annotationRoom / 2f
    if (annotation.kind == VerticalAnnotationKind.EMPHASIS) {
        val layout = cache.layout(VerticalGlyphKey(annotation.text, size), this)
        val cy = annotation.y + annotation.length / 2f
        drawText(layout, topLeft = Offset(x - layout.size.width / 2f, layout.topFor(cy, size)))
        return
    }
    val characters = annotation.text.codePointsAsStrings()
    val total = characters.size * size
    val start = annotation.y + (annotation.length - total) / 2f
    characters.forEachIndexed { position, character ->
        val layout = cache.layout(VerticalGlyphKey(character, size), this)
        val cy = start + (position + 0.5f) * size
        drawText(layout, topLeft = Offset(x - layout.size.width / 2f, layout.topFor(cy, size)))
    }
}

private fun String.codePointsAsStrings(): List<String> {
    val parts = ArrayList<String>(length)
    var at = 0
    while (at < length) {
        val next = if (this[at].isHighSurrogate() && at + 1 < length) at + 2 else at + 1
        parts += substring(at, next)
        at = next
    }
    return parts
}

/** Underlines (on the right of the column), strikethroughs (through it): one line for each run of glyphs that have them. */
private fun DrawScope.drawLines(column: VerticalColumn, color: androidx.compose.ui.graphics.Color) {
    var from: VerticalGlyph? = null
    var last: VerticalGlyph? = null
    fun flush(kindStrike: Boolean) {
        val first = from ?: return
        val end = last ?: return
        val size = max(first.sizePx, 1)
        val x = if (kindStrike) column.centerX else column.centerX + size * UNDERLINE_OFFSET_EM
        drawLine(color, Offset(x, first.y.toFloat()), Offset(x, (end.y + end.advance).toFloat()), strokeWidth = max(1f, size / UNDERLINE_STROKE_DIVISOR))
        from = null
        last = null
    }
    for (strike in booleanArrayOf(false, true)) {
        for (glyph in column.glyphs) {
            val has = if (strike) glyph.style.strike else glyph.style.underline
            if (has) {
                if (from == null) from = glyph
                last = glyph
            } else {
                flush(strike)
            }
        }
        flush(strike)
    }
}

private const val UNDERLINE_OFFSET_EM = 0.55f
private const val UNDERLINE_STROKE_DIVISOR = 16f
