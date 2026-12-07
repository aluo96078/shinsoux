package dev.shinsou.kmp.ui.reader

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import dev.shinsou.kmp.domain.content.BlobRef
import dev.shinsou.kmp.domain.content.ContentRepresentation
import dev.shinsou.kmp.domain.content.PlainTextNavigation
import dev.shinsou.kmp.domain.content.ResourceRef
import dev.shinsou.kmp.domain.content.TextBlock
import dev.shinsou.kmp.domain.model.NovelWritingModePreference
import dev.shinsou.kmp.domain.model.PublicationKey
import dev.shinsou.kmp.domain.model.ReaderSettings
import dev.shinsou.kmp.domain.model.ReadingLocator
import dev.shinsou.kmp.domain.model.ReadingMode
import dev.shinsou.kmp.domain.model.ReadingScope
import dev.shinsou.kmp.domain.model.UnitKey
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The reader's surface showing vertical text end to end on the desktop (docs/architecture/0010 stage R5b): a text file set vertically
 * pages, scrolls sideways and takes a jump to a position, switching the writing direction keeps the reader where it was.
 */
class VerticalNovelSurfaceTest {
    @get:Rule
    val rule = createComposeRule()

    private var requestedOffset by mutableStateOf<Int?>(null)
    private var requestSerial by mutableStateOf(0L)
    private var lastReported by mutableStateOf<Int?>(null)
    private var reportedCount by mutableStateOf(0)
    private var preference by mutableStateOf(NovelWritingModePreference.VERTICAL)

    private val paragraph = "他走在回家的路上、想著今天發生的事情、心裡有些不安。「第12話」２０２６年。".repeat(30)
    private fun book(chapters: Int): String =
        (1..chapters).joinToString("\n\n") { "第${it}章　標題$it\n\n$paragraph" } + "\n"

    private fun show(text: String, mode: ReadingMode, start: Int = 0, bookVertical: Boolean = false) {
        val navigation = PlainTextNavigation(scope(), representation(text), text)
        rule.setContent {
            NovelReaderSurface(
                canonicalText = text,
                navigation = navigation,
                initialLocator = navigation.locatorForOffset(start),
                settings = ReaderSettings(readingMode = mode, novelWritingMode = preference, novelMaxWidthDp = narrowestHorizontalWidthDp),
                initialVisualPageIndex = null,
                initialVisualPageCount = null,
                requestedPageIndex = null,
                pageRequestSerial = 0L,
                requestedOffsetUtf16 = requestedOffset,
                offsetRequestSerial = requestSerial,
                bookVertical = bookVertical,
                onPageChanged = { _, count -> reportedCount = count },
                onLocatorChanged = { locator, _, _ -> lastReported = (locator as ReadingLocator.Text).offset },
                onTapAction = {},
                modifier = Modifier.size(900.dp, 800.dp),
            )
        }
    }

    // Horizontal text is no wider than this (the smallest reading width there is) while vertical pages take the whole 900 dp: the two
    // paginations of one text then differ by a margin no font's metrics can close (equal-sized glyphs fill equal areas, so with the
    // same width the counts would depend on the platform's CJK font).
    private val narrowestHorizontalWidthDp = 480f

    private fun reset() {
        requestedOffset = null
        requestSerial = 0L
        lastReported = null
        reportedCount = 0
        preference = NovelWritingModePreference.VERTICAL
    }

    private fun jumpIsReported(text: String, mode: ReadingMode, heading: String) {
        reset()
        show(text, mode)
        if (text.length > NOVEL_SECTIONED_TEXT_THRESHOLD) rule.waitUntil(CiBudget.millis(20_000.0).toLong()) { lastReported != null } else rule.waitForIdle()
        val target = text.indexOf("\n$heading") + 1
        assertTrue(target > 0)
        rule.runOnIdle {
            requestedOffset = target
            requestSerial = 1L
        }
        rule.waitUntil(CiBudget.millis(20_000.0).toLong()) { lastReported?.let { it in (target - PAGE_SLACK)..target } == true }
        rule.runOnIdle {
            requestedOffset = 0
            requestSerial = 2L
        }
        rule.waitUntil(CiBudget.millis(20_000.0).toLong()) { lastReported == 0 }
    }

    @Test
    fun aShortTextFilePagedVertically() = jumpIsReported(book(8), ReadingMode.PAGER_LTR, "第6章")

    @Test
    fun aShortTextFileScrolledSideways() = jumpIsReported(book(8), ReadingMode.WEBTOON, "第6章")

    @Test
    fun aLongTextFilePagedVerticallyIntoAnUnmeasuredSection() = jumpIsReported(book(60), ReadingMode.PAGER_RTL, "第50章")

    @Test
    fun aLongTextFileScrolledSidewaysIntoAnUnmeasuredSection() = jumpIsReported(book(60), ReadingMode.CONTINUOUS_VERTICAL, "第50章")

    @Test
    fun theBooksOwnDirectionIsFollowedAndTheSettingOverridesIt() {
        // "Follow the book" on a book that is vertical makes vertical pages, which are wider than the horizontal text and so fewer.
        reset()
        preference = NovelWritingModePreference.FOLLOW_BOOK
        val text = book(8)
        show(text, ReadingMode.PAGER_LTR, bookVertical = true)
        rule.waitUntil(CiBudget.millis(20_000.0).toLong()) { reportedCount > 0 }
        val verticalCount = reportedCount
        // Set horizontally, the same text has a different number of pages.
        rule.runOnIdle { preference = NovelWritingModePreference.HORIZONTAL }
        rule.waitUntil(CiBudget.millis(20_000.0).toLong()) { reportedCount != verticalCount }
        assertTrue(reportedCount > verticalCount, "horizontal text of 480 dp has more pages than vertical text of 900 dp ($reportedCount > $verticalCount)")
    }

    @Test
    fun switchingTheWritingDirectionKeepsTheReaderWhereItWas() {
        reset()
        preference = NovelWritingModePreference.HORIZONTAL
        val text = book(4)
        val start = text.indexOf("\n第3章") + 1
        show(text, ReadingMode.PAGER_LTR, start = start)
        rule.waitUntil(CiBudget.millis(20_000.0).toLong()) { lastReported != null }
        val horizontalPosition = lastReported!!
        assertTrue(horizontalPosition in (start - PAGE_SLACK)..start, "opened at $horizontalPosition for $start")
        // To vertical and back: the reader is on the page that holds the place it was at.
        rule.runOnIdle {
            lastReported = null
            preference = NovelWritingModePreference.VERTICAL
        }
        rule.waitUntil(CiBudget.millis(20_000.0).toLong()) { lastReported != null }
        val verticalPosition = lastReported!!
        assertTrue(verticalPosition in (start - PAGE_SLACK)..start, "vertical at $verticalPosition for $start")
        rule.runOnIdle {
            lastReported = null
            preference = NovelWritingModePreference.HORIZONTAL
        }
        rule.waitUntil(CiBudget.millis(20_000.0).toLong()) { lastReported != null }
        assertTrue(lastReported!! in (start - 2 * PAGE_SLACK)..start, "back at $lastReported for $start")
    }

    private companion object {
        const val PAGE_SLACK = 1_500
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
