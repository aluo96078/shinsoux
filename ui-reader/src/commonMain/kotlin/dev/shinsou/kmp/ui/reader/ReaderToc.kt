package dev.shinsou.kmp.ui.reader

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.shinsou.kmp.content.acquisition.TextOutline
import dev.shinsou.kmp.content.acquisition.TextOutlineEntrySource
import dev.shinsou.kmp.content.acquisition.TextOutlineLevel
import dev.shinsou.kmp.content.acquisition.TextOutlineOptions
import dev.shinsou.kmp.content.acquisition.detectTextOutline
import dev.shinsou.kmp.domain.content.ContentRepresentation
import dev.shinsou.kmp.domain.content.EpubPackageNavigationKind
import dev.shinsou.kmp.domain.content.EpubPackageNavigationPoint
import dev.shinsou.kmp.domain.content.EpubSpineNavigation
import dev.shinsou.kmp.domain.content.UnifiedReaderContent
import dev.shinsou.kmp.domain.content.UnifiedReaderNavigation
import dev.shinsou.kmp.domain.model.ReadingLocator
import dev.shinsou.kmp.ui.core.dismissKeyboardOnMobileBlankTap
import dev.shinsou.kmp.ui.i18n.LocalShinsouStrings
import dev.shinsou.kmp.ui.i18n.StringKey
import dev.shinsou.kmp.ui.i18n.text
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

// The reader's in-document table of contents ("目錄"): the headings of an imported plain text
// (found by [detectTextOutline]) or the navigation points of an EPUB package. It sits beside the
// library chapter list, which lists the publication's chapters, and only moves the reader.

/** What a table of contents entry stands for; decides how it is labelled. */
internal enum class ReaderTocKind {
    /** A heading of the document; [ReaderTocItem.title] is its text. */
    HEADING,

    /** The text before the first heading. */
    LEADING,

    /** A section of a text that has no headings; numbered by [ReaderTocItem.partNumber]. */
    PART,
}

/** Where selecting an entry takes the reader. */
internal sealed interface ReaderTocTarget {
    /** Where the entry begins: a text offset or a spine index, the unit [currentTocIndex] compares in. */
    val startPosition: Int

    /** A UTF-16 offset in a plain text's canonical text. */
    data class TextOffset(val offsetUtf16: Int) : ReaderTocTarget {
        override val startPosition: Int get() = offsetUtf16
    }

    /**
     * An EPUB spine document. [fragment] is the id inside it the publisher's entry points at; the
     * reader has no way to scroll to a fragment, so a jump goes to the start of the document (and
     * entries of one document are collapsed, see [epubTocItems]).
     */
    data class SpineDocument(val index: Int, val fragment: String?) : ReaderTocTarget {
        override val startPosition: Int get() = index
    }
}

/**
 * One entry of the table of contents. [title] is null for [ReaderTocKind.LEADING] and
 * [ReaderTocKind.PART], which the UI labels itself; [level] is 0 for a volume and 1 for a chapter.
 */
internal data class ReaderTocItem(
    val id: String,
    val title: String?,
    val kind: ReaderTocKind,
    val partNumber: Int?,
    val level: Int,
    val target: ReaderTocTarget,
)

/** A table of contents of fewer entries than this is not offered: it would only point at the whole text. */
private const val MINIMUM_TOC_ITEMS: Int = 2

/** The entries of [outline] in reading order; empty when it has fewer than two entries. */
internal fun textTocItems(outline: TextOutline): List<ReaderTocItem> {
    if (outline.entries.size < MINIMUM_TOC_ITEMS) return emptyList()
    var parts = 0
    return outline.entries.mapIndexed { index, entry ->
        val kind = when (entry.source) {
            TextOutlineEntrySource.HEADING -> ReaderTocKind.HEADING
            TextOutlineEntrySource.LEADING_TEXT -> ReaderTocKind.LEADING
            TextOutlineEntrySource.SIZE_FALLBACK -> ReaderTocKind.PART
        }
        ReaderTocItem(
            id = "text-$index",
            title = entry.title.takeIf { kind == ReaderTocKind.HEADING },
            kind = kind,
            partNumber = if (kind == ReaderTocKind.PART) ++parts else null,
            level = if (entry.level == TextOutlineLevel.VOLUME) 0 else 1,
            target = ReaderTocTarget.TextOffset(entry.startUtf16),
        )
    }
}

/**
 * The navigation points of [representation]'s package as entries, in the publisher's order: those of
 * the EPUB 3 navigation document, or of the NCX when there is none (or none of its points is in the
 * spine, or too small). A point whose resource is not a spine document, or that has no label, is left
 * out, and points into one spine document collapse to the first of them, in spine order. The
 * persisted navigation is flat, so every entry is level 1. Empty when no document yields two entries.
 */
internal fun epubTocItems(representation: ContentRepresentation.EpubSpine): List<ReaderTocItem> {
    val spineIndexByResource = HashMap<String, Int>()
    representation.documents.forEachIndexed { index, document ->
        spineIndexByResource.getOrPut(document.resourceId) { index }
    }
    val documents = representation.packageGraph.navigation
    val ordered = documents.filter { it.kind == EpubPackageNavigationKind.EPUB3_NAV } +
        documents.filter { it.kind == EpubPackageNavigationKind.NCX }
    for (document in ordered) {
        val items = collapseToSpineDocuments(document.points.mapNotNull { point -> point.toTocItem(spineIndexByResource) })
        // A navigation document that is too small to offer is not the end: the next one may be richer.
        if (items.size >= MINIMUM_TOC_ITEMS) return items
    }
    return emptyList()
}

/**
 * One entry per spine document, in reading order, labelled by the first point (in navigation order)
 * that points into it. Points that differ only in their fragment are intentionally not split: the
 * reader opens documents by locator and cannot scroll to an anchor, so such entries would all land
 * at the document's start. Splitting them waits for anchor navigation.
 */
private fun collapseToSpineDocuments(points: List<ReaderTocItem>): List<ReaderTocItem> =
    points.distinctBy { it.target.startPosition }
        .sortedBy { it.target.startPosition }
        .mapIndexed { index, item -> item.copy(id = "epub-$index") }

private fun EpubPackageNavigationPoint.toTocItem(spineIndexByResource: Map<String, Int>): ReaderTocItem? {
    val spineIndex = resourceId?.let(spineIndexByResource::get)
    val title = label.trim().takeIf(String::isNotEmpty)
    return if (spineIndex == null || title == null) {
        null
    } else {
        ReaderTocItem(
            id = "",
            title = title,
            kind = ReaderTocKind.HEADING,
            partNumber = null,
            level = 1,
            target = ReaderTocTarget.SpineDocument(spineIndex, fragment?.takeIf(String::isNotBlank)),
        )
    }
}

/**
 * The entry the reader is in at [position] (a text offset, or an EPUB spine index): the one that
 * begins last at or before it, or the first of several that begin at the same place. Null before
 * the first entry.
 */
internal fun currentTocIndex(items: List<ReaderTocItem>, position: Int?): Int? {
    if (position == null) return null
    var best: Int? = null
    var bestStart = Int.MIN_VALUE
    items.forEachIndexed { index, item ->
        val start = item.target.startPosition
        if (start <= position && start > bestStart) {
            best = index
            bestStart = start
        }
    }
    return best
}

/**
 * An explicit pick in the table of contents, which the entry highlighted follows until the reader
 * moves on. The paged reader reports the start of the page it lands on, and a heading may sit in
 * the middle of that page: the page's start would highlight the entry before the one picked.
 * [firstReported] is the first position the reader reported after the pick (the landing page's).
 *
 * A pick whose target is on the page already shown makes the reader report nothing, so the next
 * report may be an ordinary page turn. [previous] is the position reported before the pick (null
 * when there was none); [exactLanding] is true for a target in a unit that is reported whole (an
 * EPUB spine document), where the landing report is the target itself.
 */
internal data class TocJumpOverride(
    val target: Int,
    val firstReported: Int? = null,
    val previous: Int? = null,
    val exactLanding: Boolean = false,
)

/**
 * Whether [reported] can be the reader landing on the pick: the start of the page holding the target,
 * so at or before it, and, when the target is not before where the reader was, not before that either.
 */
private fun TocJumpOverride.mayLandAt(reported: Int): Boolean = when {
    exactLanding -> reported == target
    previous != null && previous <= target -> reported in previous..target
    else -> reported <= target
}

/**
 * The override after the reader reported [reported] (null when the report has no position): kept
 * while reports stay at the first one after the pick, dropped by the first one that differs
 * (the reader has moved away from the destination). Reports of the position before the pick are
 * not the landing: they are waited past; a first report that cannot be the landing page of the
 * target (a page turn after a pick of the page already shown) drops the pick at once.
 */
internal fun nextTocJumpOverride(override: TocJumpOverride?, reported: Int?): TocJumpOverride? = when {
    override == null || reported == null -> override
    override.firstReported == null -> when {
        reported == override.previous -> override
        override.mayLandAt(reported) -> override.copy(firstReported = reported)
        else -> null
    }
    reported != override.firstReported -> null
    else -> override
}

/** The position the table of contents shows the reader at: an explicit pick, else what was reported. */
internal fun tocHighlightPosition(override: TocJumpOverride?, reported: Int?): Int? = override?.target ?: reported

/** The position of [locator] in the unit of the targets of [navigation]'s entries; null when it has none. */
internal fun tocPositionOf(locator: ReadingLocator?, navigation: UnifiedReaderNavigation): Int? = when {
    locator is ReadingLocator.Text -> locator.offset
    locator is ReadingLocator.Epub && navigation is EpubSpineNavigation -> navigation.indexOf(locator)
    else -> null
}

/**
 * The table of contents of [content], or null while it is being found or when there is none worth
 * offering. A text's outline is detected off the main thread, once for as long as the text stays:
 * a closed and reopened sheet reads the result kept here.
 */
@Composable
internal fun rememberReaderTocItems(
    content: UnifiedReaderContent?,
    canonicalText: String?,
    workDispatcher: CoroutineDispatcher = Dispatchers.Default,
    /** The title of the book ([dev.shinsou.kmp.content.acquisition.TextOutlineOptions.titleHint]), so its contents are the chapters it is cut into. */
    titleHint: String? = null,
): List<ReaderTocItem>? {
    val representation = content?.representation
    val epubItems = remember(representation) {
        (representation as? ContentRepresentation.EpubSpine)?.let(::epubTocItems)
    }
    val textItems: State<List<ReaderTocItem>?>? = if (representation is ContentRepresentation.PlainText && canonicalText != null) {
        produceState<List<ReaderTocItem>?>(null, representation.representationId, canonicalText, titleHint) {
            // The previous text's entries must not stay while this one's outline is being found.
            value = null
            value = withContext(workDispatcher) {
                textTocItems(detectTextOutline(canonicalText, TextOutlineOptions(titleHint = titleHint), cancellationCheckpoint = { ensureActive() }))
            }
        }
    } else {
        null
    }
    return (epubItems ?: textItems?.value)?.takeIf { it.size >= MINIMUM_TOC_ITEMS }
}

/** The label of [item]: its heading, or "Beginning" / "Part n" for the entries that have none. */
@Composable
private fun tocLabel(item: ReaderTocItem): String {
    val strings = LocalShinsouStrings.current
    return when (item.kind) {
        ReaderTocKind.HEADING -> item.title.orEmpty()
        ReaderTocKind.LEADING -> strings.text(StringKey.TOC_BEGINNING)
        ReaderTocKind.PART -> strings.text(StringKey.TOC_PART_X, item.partNumber ?: 1)
    }
}

/**
 * The table of contents as a sheet, in story order. The entry [currentIndex] is highlighted and in
 * view when the sheet opens; chapters are indented under the volume they follow.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ReaderTocSheet(
    items: List<ReaderTocItem>,
    currentIndex: Int?,
    onSelect: (ReaderTocItem) -> Unit,
    onDismiss: () -> Unit,
) {
    val strings = LocalShinsouStrings.current
    val listState = rememberLazyListState(
        initialFirstVisibleItemIndex = ((currentIndex ?: 0) - 1).coerceAtLeast(0),
    )
    // An entry is indented once a volume has come before it.
    val indented = remember(items) {
        var volumeSeen = false
        items.map { item ->
            if (item.level == 0) volumeSeen = true
            volumeSeen && item.level > 0
        }
    }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        modifier = Modifier.dismissKeyboardOnMobileBlankTap().testTag("reader-toc-sheet"),
    ) {
        Column(Modifier.fillMaxWidth()) {
            Text(
                strings.text(StringKey.TABLE_OF_CONTENTS),
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(horizontal = 22.dp, vertical = 10.dp),
            )
            LazyColumn(
                Modifier.fillMaxWidth(),
                state = listState,
                contentPadding = androidx.compose.foundation.layout.PaddingValues(vertical = 10.dp),
            ) {
                itemsIndexed(items, key = { _, item -> item.id }) { index, item ->
                    val current = index == currentIndex
                    TextButton(
                        onClick = { onSelect(item) },
                        modifier = Modifier.fillMaxWidth().testTag("reader-toc-item-$index")
                            .semantics { selected = current },
                    ) {
                        Row(
                            Modifier.fillMaxWidth().padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (indented[index]) Spacer(Modifier.width(20.dp))
                            Text(
                                tocLabel(item),
                                modifier = Modifier.weight(1f),
                                textAlign = TextAlign.Start,
                                color = if (current) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                                fontWeight = if (current || item.level == 0) FontWeight.Bold else FontWeight.Normal,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                item { Spacer(Modifier.height(24.dp)) }
            }
        }
    }
}
