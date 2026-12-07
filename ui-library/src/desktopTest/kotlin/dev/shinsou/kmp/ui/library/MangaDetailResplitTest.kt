package dev.shinsou.kmp.ui.library

import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.shinsou.kmp.domain.model.LOCAL_SOURCE_ID
import dev.shinsou.kmp.domain.model.Manga
import dev.shinsou.kmp.ui.i18n.StringKey
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertEquals

/** The detail page offers "re-split into chapters" (docs/architecture/0009 section 3.6) only where it is given the action. */
class MangaDetailResplitTest {
    @get:Rule
    val rule = createComposeRule()

    private fun detail(
        onResplit: (() -> Unit)?,
        onConvertToText: (() -> Unit)? = null,
        onUpgradeToRich: (() -> Unit)? = null,
        onRevertToEpub: (() -> Unit)? = null,
        convertToTextBlockedReason: String? = null,
        needsReimport: Boolean = false,
    ) {
        rule.setContent {
            MangaDetailScreen(
                manga = Manga(id = 1, source = LOCAL_SOURCE_ID, favorite = true, title = "Story", initialized = true),
                chapters = emptyList(),
                downloads = emptyList(),
                refreshingFromSource = false,
                wideLayout = false,
                selectedChapterIds = emptySet(),
                onSelectionChange = {},
                onBack = {},
                onToggleFavorite = {},
                onRefresh = {},
                onShare = {},
                onOpenWeb = {},
                onOpenTracking = {},
                onUpdateNotes = {},
                onChapterFlagsChange = {},
                onExcludedScanlatorsChange = {},
                onReadChapter = {},
                onMarkChaptersRead = { _, _ -> },
                onBookmarkChapters = { _, _ -> },
                onDownloadChapters = {},
                onDeleteChapters = {},
                onResplit = onResplit,
                onConvertToText = onConvertToText,
                onUpgradeToRich = onUpgradeToRich,
                onRevertToEpub = onRevertToEpub,
                convertToTextBlockedReason = convertToTextBlockedReason,
                needsReimport = needsReimport,
            )
        }
    }

    @Test
    fun aLocalTextTitleOffersTheActionInItsMenuAndRunsIt() {
        var resplit = 0
        detail(onResplit = { resplit++ })
        rule.onNodeWithText(StringKey.RESPLIT_CHAPTERS.english).assertDoesNotExist()
        rule.onNodeWithTag("detail-more").performClick()
        rule.onNodeWithText(StringKey.RESPLIT_CHAPTERS.english).performClick()
        assertEquals(1, resplit)
    }

    @Test
    fun anEpubOfPlainTextOffersReadingAsTextAloneAndRunsIt() {
        var converted = 0
        detail(onResplit = null, onConvertToText = { converted++ })
        rule.onNodeWithTag("detail-more").performClick()
        rule.onNodeWithText(StringKey.RESPLIT_CHAPTERS.english).assertDoesNotExist()
        rule.onNodeWithText(StringKey.READ_AS_TEXT.english).performClick()
        assertEquals(1, converted)
    }

    @Test
    fun aTitleThatCanDoBothHasBothEntries() {
        detail(onResplit = {}, onConvertToText = {})
        rule.onNodeWithTag("detail-more").performClick()
        rule.onNodeWithTag("detail-resplit").assertExists()
        rule.onNodeWithTag("detail-read-as-text").assertExists()
    }

    @Test
    fun anyOtherTitleHasNoSuchMenu() {
        detail(null)
        rule.onNodeWithTag("detail-more").assertDoesNotExist()
        rule.onNodeWithText(StringKey.RESPLIT_CHAPTERS.english).assertDoesNotExist()
    }

    @Test
    fun theMenuOffersWhatTheKindOfBookCanDoAndNothingElse() {
        // An EPUB: read as text. Plain text of an earlier version: upgrade. A rich text: back to the EPUB.
        var upgraded = 0
        detail(onResplit = null, onUpgradeToRich = { upgraded++ })
        rule.onNodeWithTag("detail-more").performClick()
        rule.onNodeWithTag("detail-read-as-text").assertDoesNotExist()
        rule.onNodeWithTag("detail-revert-to-epub").assertDoesNotExist()
        rule.onNodeWithText(StringKey.UPGRADE_TO_RICH_TEXT.english).performClick()
        assertEquals(1, upgraded)
    }

    @Test
    fun aRichTextOffersGoingBackToItsEpub() {
        var reverted = 0
        detail(onResplit = null, onRevertToEpub = { reverted++ })
        rule.onNodeWithTag("detail-more").performClick()
        rule.onNodeWithTag("detail-upgrade-to-rich").assertDoesNotExist()
        rule.onNodeWithTag("detail-read-as-text").assertDoesNotExist()
        rule.onNodeWithText(StringKey.REVERT_TO_EPUB_LAYOUT.english).performClick()
        assertEquals(1, reverted)
    }

    @Test
    fun aLargeEpubThatCannotBeReadAsTextShowsTheEntryDisabledWithWhy() {
        // docs/architecture/0011 stage S8: not offered optimistically and refused later; the entry is there, off, with its reason.
        var converted = 0
        detail(onResplit = null, onConvertToText = null, convertToTextBlockedReason = "The book is fixed-layout.")
        rule.onNodeWithTag("detail-more").performClick()
        rule.onNodeWithTag("detail-read-as-text").assertDoesNotExist()
        rule.onNodeWithTag("detail-read-as-text-unavailable").assertExists().assertIsNotEnabled()
        rule.onNodeWithText("The book is fixed-layout.").assertExists()
        rule.onNodeWithText(StringKey.EPUB_READ_AS_TEXT_UNAVAILABLE.english).assertExists()
        assertEquals(0, converted)
    }

    @Test
    fun aBookThatCanBeReadAsTextHasNoSuchNote() {
        detail(onResplit = null, onConvertToText = {}, convertToTextBlockedReason = null)
        rule.onNodeWithTag("detail-more").performClick()
        rule.onNodeWithTag("detail-read-as-text").assertExists()
        rule.onNodeWithTag("detail-read-as-text-unavailable").assertDoesNotExist()
    }

    @Test
    fun aBookWhoseTextABackupLeftOutSaysToImportItsFileAgain() {
        detail(onResplit = null, needsReimport = true)
        rule.onNodeWithTag("detail-needs-reimport").assertExists()
        rule.onNodeWithText(StringKey.BOOK_NEEDS_REIMPORT.english).assertExists()
    }

    @Test
    fun anOrdinaryBookHasNoReimportNotice() {
        detail(onResplit = null, needsReimport = false)
        rule.onNodeWithTag("detail-needs-reimport").assertDoesNotExist()
    }
}
