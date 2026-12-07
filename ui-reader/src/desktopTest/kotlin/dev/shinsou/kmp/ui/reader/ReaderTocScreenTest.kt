package dev.shinsou.kmp.ui.reader

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.shinsou.kmp.domain.content.BlobRef
import dev.shinsou.kmp.domain.content.ContentRepresentation
import dev.shinsou.kmp.domain.content.PlainTextNavigation
import dev.shinsou.kmp.domain.content.ResourceRef
import dev.shinsou.kmp.domain.content.TextBlock
import dev.shinsou.kmp.domain.content.UnifiedReaderContent
import dev.shinsou.kmp.domain.model.Chapter
import dev.shinsou.kmp.domain.model.Manga
import dev.shinsou.kmp.domain.model.PublicationKey
import dev.shinsou.kmp.domain.model.ReaderSettings
import dev.shinsou.kmp.domain.model.ReadingScope
import dev.shinsou.kmp.domain.model.UnitKey
import dev.shinsou.kmp.reader.ReaderTapAction
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The reader's table of contents button and sheet, with the reader surface itself stood in for. */
@OptIn(ExperimentalTestApi::class)
class ReaderTocScreenTest {
    @get:Rule
    val rule = createComposeRule()

    private val body = "正文。".repeat(120)
    private val multiChapterText = "第一章 起\n\n$body\n\n第二章 承\n\n$body\n\n第三章 合\n\n$body\n"
    private val singleChapterText = "第一章 起\n\n$body\n"

    @Test
    fun aMultiChapterTextOffersTheTableOfContentsAndAPickJumpsTheReader() {
        show(multiChapterText)
        showControls()
        rule.waitUntil(CiBudget.millis(10_000.0).toLong()) { rule.onAllNodesWithTagCount("reader-toc-button") > 0 }

        rule.onNodeWithTag("reader-toc-button").performClick()
        rule.waitUntil(CiBudget.millis(5_000.0).toLong()) { rule.onAllNodesWithTagCount("reader-toc-item-2") > 0 }
        rule.onNodeWithText("第一章 起").assertExists()
        rule.onNodeWithText("第三章 合").assertExists()

        rule.onNodeWithTag("reader-toc-item-1").performClick()
        rule.waitUntil(CiBudget.millis(5_000.0).toLong()) { jumps.isNotEmpty() }
        assertEquals(listOf(1L to multiChapterText.indexOf("第二章 承")), jumps)
        // the sheet is dismissed by the pick
        rule.waitUntil(CiBudget.millis(5_000.0).toLong()) { rule.onAllNodesWithTagCount("reader-toc-sheet") == 0 }
    }

    @Test
    fun aPickInTheMiddleOfAPageStaysHighlightedUntilTheReaderMovesAway() {
        show(multiChapterText)
        showControls()
        rule.waitUntil(CiBudget.millis(10_000.0).toLong()) { rule.onAllNodesWithTagCount("reader-toc-button") > 0 }
        val second = multiChapterText.indexOf("第二章 承")

        rule.onNodeWithTag("reader-toc-button").performClick()
        rule.waitUntil(CiBudget.millis(5_000.0).toLong()) { rule.onAllNodesWithTagCount("reader-toc-item-1") > 0 }
        rule.onNodeWithTag("reader-toc-item-1").performClick()
        // The paged reader lands on the page that holds the heading and reports that page's start,
        // which lies in the first chapter.
        rule.waitUntil(CiBudget.millis(5_000.0).toLong()) { jumps.isNotEmpty() }
        rule.runOnIdle { reportedOffset = second - 5 }
        rule.waitForIdle()
        rule.waitUntil(CiBudget.millis(5_000.0).toLong()) { rule.onAllNodesWithTagCount("reader-toc-sheet") == 0 }

        reopenSheet()
        rule.onNodeWithTag("reader-toc-item-1").assertIsSelected()
        rule.onNodeWithTag("reader-toc-item-0").assertIsNotSelected()

        // The reader then moves on: the report differs from the landing one, and it is what shows.
        rule.runOnIdle { reportedOffset = second + 40 }
        rule.waitForIdle()
        rule.onNodeWithTag("reader-toc-item-1").assertIsSelected()
        rule.runOnIdle { reportedOffset = 3 }
        rule.waitForIdle()
        rule.onNodeWithTag("reader-toc-item-0").assertIsSelected()
    }

    @Test
    fun theReaderTakesFocusBackWhenTheTableOfContentsCloses() {
        show(multiChapterText)
        showControls()
        rule.waitUntil(CiBudget.millis(10_000.0).toLong()) { rule.onAllNodesWithTagCount("reader-toc-button") > 0 }
        rule.onNodeWithTag("reader-toc-button").performClick()
        rule.waitUntil(CiBudget.millis(5_000.0).toLong()) { rule.onAllNodesWithTagCount("reader-toc-item-1") > 0 }
        rule.onNodeWithTag("reader-toc-item-1").performClick()
        rule.waitUntil(CiBudget.millis(5_000.0).toLong()) { rule.onAllNodesWithTagCount("reader-toc-sheet") == 0 }
        rule.waitForIdle()
        // Smoke test: a desktop test window gives a modal sheet no focus tree of its own, so this holds
        // without the sheet's key in the focus effect too; the key is what matters on iPadOS and desktop.
        // The reader's root, which hardware paging and Escape need focused, holds focus again.
        rule.waitUntil(CiBudget.millis(5_000.0).toLong()) { rule.onAllNodes(isFocused()).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun reopenSheet() {
        // A pick leaves the controls as they were; toggle them only when they are hidden.
        if (rule.onAllNodesWithTagCount("reader-toc-button") == 0) showControls()
        rule.waitUntil(CiBudget.millis(5_000.0).toLong()) { rule.onAllNodesWithTagCount("reader-toc-button") > 0 }
        rule.onNodeWithTag("reader-toc-button").performClick()
        rule.waitUntil(CiBudget.millis(5_000.0).toLong()) { rule.onAllNodesWithTagCount("reader-toc-item-1") > 0 }
    }

    @Test
    fun aTextWithOneHeadingOffersNoTableOfContents() {
        show(singleChapterText)
        showControls()
        // Nothing to wait for: give the outline, which is found off the main thread, time to arrive.
        Thread.sleep(500)
        rule.waitForIdle()
        assertEquals(0, rule.onAllNodesWithTagCount("reader-toc-button"))
        assertTrue(rule.onAllNodesWithTagCount("reader-fake") > 0)
    }

    private val jumps = ArrayList<Pair<Long, Int>>()
    private var reportedOffset by mutableStateOf<Int?>(null)

    private fun androidx.compose.ui.test.junit4.ComposeContentTestRule.onAllNodesWithTagCount(tag: String): Int =
        onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().size

    private fun showControls() {
        rule.onNodeWithTag("reader-fake").performClick()
        rule.waitForIdle()
    }

    private fun show(text: String) {
        jumps.clear()
        reportedOffset = null
        val navigation = PlainTextNavigation(scope(), representation(text), text)
        val content = UnifiedReaderContent(navigation)
        val chapter = Chapter(id = 11, mangaId = 1, url = "/book/1", name = "Book")
        rule.setContent {
            ReaderScreen(
                content = ReaderScreenContent(
                    manga = Manga(id = 1, source = 7, url = "/book"),
                    chapter = chapter,
                    pages = emptyList(),
                    loading = false,
                    errorMessage = null,
                    inLibrary = false,
                    chapters = listOf(chapter),
                    previousChapter = null,
                    nextChapter = null,
                ),
                session = ReaderScreenSession(id = "s1"),
                settings = ReaderSettings(),
                callbacks = ReaderScreenCallbacks(
                    onClose = {},
                    onRetry = {},
                    onOpenWeb = null,
                    onSettingsChange = {},
                    onPositionChanged = {},
                    onToggleFavorite = {},
                    onPreviousChapter = {},
                    onNextChapter = {},
                    onChapterSelected = {},
                ),
                unified = UnifiedReaderSlot(
                    content = content,
                    canonicalText = text,
                    renderer = { _, modifier, renderState, _, _, _, onTap ->
                        if (renderState.tocJumpSerial > 0L) {
                            val jump = renderState.tocJumpSerial to checkNotNull(renderState.tocJumpPosition)
                            if (jump !in jumps) jumps += jump
                        }
                        LaunchedEffect(reportedOffset) {
                            reportedOffset?.let { renderState.onLocatorObserved(navigation.locatorForOffset(it)) }
                        }
                        Box(
                            modifier.fillMaxSize().testTag("reader-fake").clickable { onTap(ReaderTapAction.TOGGLE_CHROME) },
                        ) { Text("reader") }
                    },
                ),
            )
        }
    }

    private fun representation(text: String) = ContentRepresentation.PlainText(
        representationId = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
        resource = ResourceRef(
            "text-body",
            BlobRef(
                blobId = "33333333-3333-4333-8333-333333333333",
                schemaVersion = BlobRef.CURRENT_SCHEMA_VERSION,
                digestAlgorithm = BlobRef.SHA_256,
                plaintextDigest = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
                byteSize = 0,
                mediaType = "text/plain",
            ),
        ),
        canonicalUtf16Length = text.length,
        blocks = listOf(TextBlock("whole", 0, text.length)),
    )

    private fun scope(): ReadingScope {
        val publication = PublicationKey("88888888-8888-4888-8888-888888888888")
        return ReadingScope(
            schemaVersion = ReadingScope.CURRENT_SCHEMA_VERSION,
            publicationId = publication,
            acquisitionId = "99999999-9999-4999-8999-999999999999",
            unitId = UnitKey(publication, "dddddddd-dddd-4ddd-8ddd-dddddddddddd"),
            contentRevision = 7,
        )
    }
}
