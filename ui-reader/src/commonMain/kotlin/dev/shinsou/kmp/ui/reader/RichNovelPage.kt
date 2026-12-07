package dev.shinsou.kmp.ui.reader

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.foundation.layout.offset
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.shinsou.kmp.domain.content.RichObjectKind
import dev.shinsou.kmp.ui.i18n.LocalShinsouStrings
import dev.shinsou.kmp.ui.i18n.StringKey
import dev.shinsou.kmp.ui.i18n.text
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * One page of a rich text (docs/architecture/0010 section 3.6): its items from the top down at the sizes the pagination
 * measured them, in the same style and width, so nothing is cut at the foot of the page. Not selectable, like the plain page.
 */
@Composable
internal fun RichNovelPage(page: NovelVisualPage.Rich, columnWidth: Dp, modifier: Modifier = Modifier) {
    val density = LocalDensity.current
    val columnPx = with(density) { columnWidth.roundToPx() }
    Box(modifier, contentAlignment = Alignment.TopCenter) {
        Column(Modifier.fixedWidthPx(columnPx)) {
            page.items.forEach { item ->
                if (item.gapBeforePx > 0) Spacer(Modifier.height(with(density) { item.gapBeforePx.toDp() }))
                when (item) {
                    is RichPageItem.TextRun -> RichTextRun(item, columnPx, density)
                    is RichPageItem.Picture -> RichPicture(item, columnPx)
                    is RichPageItem.Placeholder -> RichPlaceholder(item, columnPx)
                    is RichPageItem.Rule -> RichRule(item, columnPx)
                    is RichPageItem.Table -> RichTableItem(item)
                }
            }
        }
    }
}

/** What a tap on a link or a note reference of a page does; null where the page is not one a link can lead from. */
internal val LocalRichLinkHandler = compositionLocalOf<((RichLinkTarget) -> Unit)?> { null }

@Composable
private fun RichTextRun(item: RichPageItem.TextRun, columnPx: Int, density: Density) {
    val content = LocalRichNovelContent.current
    val onLink = LocalRichLinkHandler.current
    val measurer = rememberTextMeasurer()
    var layout by remember(item) { mutableStateOf<TextLayoutResult?>(null) }
    val inline = rememberInlineImages(item, content)
    Row(Modifier.fixedWidthPx(columnPx)) {
        if (item.leftPx > 0) {
            Box(Modifier.fixedWidthPx(item.leftPx), contentAlignment = Alignment.TopEnd) {
                item.marker?.let { marker ->
                    BasicText(
                        text = marker,
                        style = item.style.copy(textAlign = TextAlign.End),
                        modifier = Modifier.padding(end = with(density) { (item.style.fontSize.toPx() * MARKER_GAP_EM).toDp() }),
                    )
                }
            }
        }
        BasicText(
            text = item.text,
            style = item.style,
            inlineContent = inline,
            onTextLayout = { layout = it },
            modifier = Modifier
                .fixedWidthPx(item.widthPx)
                .drawBehind {
                    // A quotation's rule stands in the room left of its text.
                    if (item.quoted) {
                        val bar = QUOTE_BAR_DP.dp.toPx()
                        drawRect(NOVEL_READER_TEXT.copy(alpha = QUOTE_BAR_ALPHA), Offset(-bar * 2, 0f), Size(bar, size.height))
                    }
                    layout?.let { drawRichAnnotations(it, item.run, item.style, measurer) }
                }
                .richLinkTaps(item, content?.index, onLink) { layout },
        )
    }
}

/** The inline content of the pictures in a run of text: each is a picture the size of the text. */
@Composable
private fun rememberInlineImages(item: RichPageItem.TextRun, content: RichNovelContent?): Map<String, InlineTextContent> {
    val density = LocalDensity.current
    return remember(item, content, density) {
        item.run.inlineImages.associate { picture ->
            richInlineImageId(picture.imageIndex) to InlineTextContent(
                Placeholder(item.style.fontSize, item.style.fontSize, PlaceholderVerticalAlign.TextCenter),
            ) { RichInlinePicture(picture, with(density) { item.style.fontSize.toPx().toInt() }) }
        }
    }
}

/** A picture in a line of text: shown when it is decoded, and nothing where it is not yet or cannot be. */
@Composable
internal fun RichInlinePicture(picture: RichInlineImage, sizePx: Int) {
    val content = LocalRichNovelContent.current
    val edge = richImageDecodeEdge(sizePx.coerceAtLeast(1) * 2)
    val key = content?.imageKeys?.getOrNull(picture.imageIndex)?.let { RichImageKey(it, edge) }
    val loaded by produceState<RichPictureState>(RichPictureState.Loading, content, key) {
        value = if (content == null || key == null) {
            RichPictureState.Failed
        } else {
            loadRichPicture(RichPictureRequest(content, picture.imageIndex, key, picture.declaredPixels))
        }
    }
    (loaded as? RichPictureState.Ready)?.let { Image(it.image, contentDescription = null, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize()) }
}

/**
 * A tap on a link or a note reference of the run is the link's, and no page turn: the press is taken when it lands on one, so the
 * page's own tap zones do not see it, and it is a link tap when the finger comes up where it went down. A press elsewhere is left alone.
 */
private fun Modifier.richLinkTaps(
    item: RichPageItem.TextRun,
    index: RichLayoutIndex?,
    onLink: ((RichLinkTarget) -> Unit)?,
    layout: () -> TextLayoutResult?,
): Modifier {
    if (index == null || onLink == null) return this
    return pointerInput(item, index, onLink) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            val target = layout()?.let { richLinkInRun(it, item, index, down.position) } ?: return@awaitEachGesture
            down.consume()
            val up = waitForUpOrCancellation()
            if (up != null) {
                up.consume()
                onLink(target)
            }
        }
    }
}

/** The link under [position] of a run laid out as [layout]; null where the position is not on a character that is a link's. */
internal fun richLinkInRun(layout: TextLayoutResult, item: RichPageItem.TextRun, index: RichLayoutIndex, position: Offset): RichLinkTarget? {
    val at = layout.getOffsetForPosition(position)
    return intArrayOf(at, at - 1).asSequence()
        .filter { it in 0 until item.text.length && layout.getBoundingBox(it).contains(position) }
        .firstNotNullOfOrNull { richLinkAt(index, item.sourceStart + it) }
}

@Composable
private fun RichTableItem(item: RichPageItem.Table) {
    val density = LocalDensity.current
    val plan = item.plan
    val lineColor = NOVEL_READER_TEXT.copy(alpha = TABLE_LINE_ALPHA)
    Column(Modifier.fixedWidthPx(plan.widthPx)) {
        item.rows.forEach { row ->
            Box(Modifier.fixedSizePx(plan.widthPx, row.heightPx)) {
                row.cells.forEach { cell ->
                    Box(
                        Modifier
                            .offset { IntOffset(cell.xPx, 0) }
                            .fixedSizePx(cell.widthPx, row.heightPx)
                            .then(if (cell.header) Modifier.background(NOVEL_READER_TEXT.copy(alpha = TABLE_HEADER_ALPHA)) else Modifier)
                            .border(with(density) { 1.toDp() }, lineColor),
                    ) {
                        BasicText(
                            text = cell.text,
                            style = cell.style,
                            modifier = Modifier
                                .offset { IntOffset(plan.paddingPx, plan.paddingPx) }
                                .fixedWidthPx(cell.textWidthPx),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun RichRule(item: RichPageItem.Rule, columnPx: Int) {
    Box(Modifier.fixedSizePx(columnPx, item.heightPx), contentAlignment = Alignment.Center) {
        Box(Modifier.fixedWidthPx(columnPx / 2).height(1.dp).background(NOVEL_READER_TEXT.copy(alpha = RULE_ALPHA)))
    }
}

@Composable
private fun RichPlaceholder(item: RichPageItem.Placeholder, columnPx: Int) {
    val strings = LocalShinsouStrings.current
    val message = strings.text(
        if (item.kind == RichObjectKind.VECTOR) StringKey.READER_RICH_VECTOR_PLACEHOLDER else StringKey.READER_RICH_MEDIA_PLACEHOLDER,
    )
    Box(
        Modifier.fixedSizePx(columnPx, item.heightPx).background(NOVEL_READER_TEXT.copy(alpha = PLACEHOLDER_ALPHA)),
        contentAlignment = Alignment.Center,
    ) {
        Text(message, color = NOVEL_READER_TEXT, textAlign = TextAlign.Center, modifier = Modifier.padding(horizontal = 16.dp))
    }
}

/** A picture of the chapter: shown when it is decoded, a button to try again when it could not be, and full screen on a tap. */
@Composable
private fun RichPicture(item: RichPageItem.Picture, columnPx: Int) {
    val content = LocalRichNovelContent.current
    val strings = LocalShinsouStrings.current
    val scope = rememberCoroutineScope()
    var retry by remember(item.imageIndex, content) { mutableIntStateOf(0) }
    var viewing by remember(item.imageIndex, content) { mutableStateOf<ByteArray?>(null) }
    val resourceKey = content?.imageKeys?.getOrNull(item.imageIndex)
    // A slice of a strip is decoded as the tile of the picture it shows, and no more of it; the others as a whole, to the size they are drawn.
    val key = resourceKey?.let {
        val tile = item.tile?.copy(outWidth = item.widthPx, outHeight = item.heightPx)?.bounded()
        RichImageKey(it, if (tile == null) richImageDecodeEdge(maxOf(item.widthPx, item.heightPx)) else 0, tile)
    }
    val loaded by produceState<RichPictureState>(RichPictureState.Loading, content, key, retry) {
        value = if (content == null || key == null) {
            RichPictureState.Failed
        } else {
            loadRichPicture(RichPictureRequest(content, item.imageIndex, key, item.declaredPixels))
        }
    }
    Box(Modifier.fixedSizePx(columnPx, item.slotHeightPx), contentAlignment = Alignment.Center) {
        Box(Modifier.fixedSizePx(item.widthPx, item.heightPx), contentAlignment = Alignment.Center) {
            when (val state = loaded) {
                RichPictureState.Loading -> Unit
                is RichPictureState.Ready -> Image(
                    bitmap = state.image,
                    contentDescription = item.alt?.ifBlank { null },
                    contentScale = ContentScale.Fit,
                    // A tap opens the picture full screen to zoom or save; swiping still turns the page.
                    // A slice of a strip has no full-screen view: the viewer decodes a picture whole.
                    modifier = Modifier.fillMaxSize().pointerInput(content, item.imageIndex, item.tile) {
                        if (item.tile == null) {
                            detectTapGestures(onTap = {
                                if (content != null) scope.launch { viewing = bytesOfRichPicture(content, item.imageIndex) }
                            })
                        }
                    },
                )
                RichPictureState.TooLarge -> Text(
                    strings.text(StringKey.READER_RICH_IMAGE_TOO_LARGE),
                    color = NOVEL_READER_TEXT,
                    textAlign = TextAlign.Center,
                )
                RichPictureState.Failed -> TextButton(onClick = { retry++ }) {
                    Text(strings.text(StringKey.READER_RICH_IMAGE_FAILED), color = NOVEL_READER_TEXT, textAlign = TextAlign.Center)
                }
            }
        }
    }
    viewing?.let { bytes ->
        dev.shinsou.kmp.ui.components.ImageViewerDialog(
            bytes = bytes,
            suggestedName = dev.shinsou.kmp.ui.components.imageFileNameFor(resourceKey.orEmpty(), fallbackStem = "illustration"),
            contentDescription = item.alt?.ifBlank { null },
            onDismiss = { viewing = null },
        )
    }
}

/** Where a picture of a page is. */
internal sealed interface RichPictureState {
    data object Loading : RichPictureState
    class Ready(val image: ImageBitmap) : RichPictureState
    data object TooLarge : RichPictureState
    data object Failed : RichPictureState
}

/**
 * The picture [request] asks for, decoded for its size: from [cache] when it is there, else its bytes are read (through
 * the rights gate) and decoded off the main thread and then kept; a tile of a strip is decoded as that part alone. One whose declared
 * size is over every limit is not decoded at all.
 */
internal suspend fun loadRichPicture(
    request: RichPictureRequest,
    cache: RichImageCache = RichImageCaches.shared,
    workDispatcher: CoroutineDispatcher = Dispatchers.Default,
): RichPictureState {
    val kept = cache[request.key]
    return when {
        kept != null -> RichPictureState.Ready(kept)
        // The decoder reads the header and decides within the strip budget; one that declares more than any strip may is not read at all.
        request.declaredPixels > RICH_STRIP_MAX_PIXELS -> RichPictureState.TooLarge
        // One whose stored body is over the byte limit would only be refused when read: it is too large, not a failure to retry.
        request.content.isImageTooLarge(request.imageIndex) -> RichPictureState.TooLarge
        else -> decodeRichPicture(request, cache, workDispatcher)
    }
}

/** The picture at [imageIndex] of [content], to be decoded for [key]'s size; its header declared [declaredPixels] pixels. */
internal class RichPictureRequest(
    val content: RichNovelContent,
    val imageIndex: Int,
    val key: RichImageKey,
    val declaredPixels: Long,
)

private suspend fun decodeRichPicture(
    request: RichPictureRequest,
    cache: RichImageCache,
    workDispatcher: CoroutineDispatcher,
): RichPictureState = try {
    val decoding = withContext(workDispatcher) {
        val bytes = request.content.loadImage(request.imageIndex)
        val tile = request.key.tile
        if (tile == null) decodeRichImage(bytes, request.key.longEdge) else decodeRichImageTile(bytes, tile)
    }
    when (decoding) {
        is RichImageDecoding.Decoded -> RichPictureState.Ready(decoding.image).also { cache.put(request.key, decoding.image) }
        RichImageDecoding.TooLarge -> RichPictureState.TooLarge
        RichImageDecoding.Failed -> RichPictureState.Failed
    }
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    // A picture that cannot be read (a rights denial, a missing or corrupt blob) is a picture that cannot be shown.
    RichPictureState.Failed
}

/** The bytes of a picture to show it full screen; null when they cannot be read. */
private suspend fun bytesOfRichPicture(content: RichNovelContent, imageIndex: Int): ByteArray? = try {
    content.loadImage(imageIndex)
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    null
}

/** Laid out [px] pixels wide, whatever room the parent has: the width the pagination measured the text at. */
internal fun Modifier.fixedWidthPx(px: Int): Modifier = layout { measurable, constraints ->
    val placeable = measurable.measure(Constraints(px, px, constraints.minHeight, constraints.maxHeight))
    layout(px, placeable.height) { placeable.place(0, 0) }
}

internal fun Modifier.fixedSizePx(width: Int, height: Int): Modifier = layout { measurable, _ ->
    val placeable = measurable.measure(Constraints.fixed(width, height))
    layout(width, height) { placeable.place(0, 0) }
}

private const val MARKER_GAP_EM = 0.35f
private const val QUOTE_BAR_DP = 2f
private const val QUOTE_BAR_ALPHA = 0.6f
private const val RULE_ALPHA = 0.5f
private const val PLACEHOLDER_ALPHA = 0.08f
private const val TABLE_LINE_ALPHA = 0.4f
private const val TABLE_HEADER_ALPHA = 0.1f
