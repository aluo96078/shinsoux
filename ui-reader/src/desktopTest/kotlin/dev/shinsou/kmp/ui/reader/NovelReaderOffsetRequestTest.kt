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
 * A jump to a text position (the table of contents) goes to the reader as a request, as the
 * slider's seek does, in a text measured whole and in a long one measured by sections, paged and
 * continuous: the reader reports a locator at the position and progress goes through the usual
 * locator callback.
 */
class NovelReaderOffsetRequestTest {
    @get:Rule
    val rule = createComposeRule()

    private val paragraph = "他走在回家的路上，想著今天發生的事情，心裡有些不安。".repeat(40)
    private fun book(chapters: Int): String =
        (1..chapters).joinToString("\n\n") { "第${it}章　標題$it\n\n$paragraph" } + "\n"

    private var requestedOffset by mutableStateOf<Int?>(null)
    private var requestSerial by mutableStateOf(0L)
    private var lastReported by mutableStateOf<Int?>(null)

    @Test
    fun shortTextPaged() = jumpIsReported(book(8), ReadingMode.PAGER_LTR, "第6章")

    @Test
    fun shortTextContinuous() = jumpIsReported(book(8), ReadingMode.WEBTOON, "第6章")

    @Test
    fun longTextPagedIntoAnUnmeasuredSection() = jumpIsReported(book(90), ReadingMode.PAGER_LTR, "第80章")

    @Test
    fun longTextContinuousIntoAnUnmeasuredSection() = jumpIsReported(book(90), ReadingMode.WEBTOON, "第80章")

    @Test
    fun longTextJumpAskedForBeforeTheFirstPagesExist() = jumpIsReported(book(90), ReadingMode.PAGER_LTR, "第80章", early = true)

    // A backward jump lands on the heading asked for, not on the end of its section, and a forward
    // jump to a heading in the middle of a section does not skip it.
    @Test
    fun longTextPagedBackwardIntoAnUnmeasuredSection() = jumpBackward(book(150), ReadingMode.PAGER_LTR, "第140章", "第10章")

    @Test
    fun longTextContinuousBackwardIntoAnUnmeasuredSection() = jumpBackward(book(150), ReadingMode.WEBTOON, "第140章", "第40章")

    @Test
    fun longTextPagedBackwardToAMiddleHeading() = jumpBackward(book(150), ReadingMode.PAGER_LTR, "第145章", "第75章")

    @Test
    fun longTextPagedForwardToAMiddleHeading() = jumpBackward(book(150), ReadingMode.PAGER_LTR, "第1章", "第77章")

    @Test
    fun longTextContinuousForwardToAMiddleHeading() = jumpBackward(book(150), ReadingMode.WEBTOON, "第1章", "第111章")

    /** Opens at [from], then jumps to [heading] once the reader reported its first page. */
    private fun jumpBackward(text: String, mode: ReadingMode, from: String, heading: String) {
        requestedOffset = null
        requestSerial = 0L
        lastReported = null
        val start = text.indexOf("\n$from") + 1
        val navigation = PlainTextNavigation(scope(), representation(text), text)
        rule.setContent {
            NovelReaderSurface(
                canonicalText = text,
                navigation = navigation,
                initialLocator = navigation.locatorForOffset(start),
                settings = ReaderSettings(readingMode = mode),
                initialVisualPageIndex = null,
                initialVisualPageCount = null,
                requestedPageIndex = null,
                pageRequestSerial = 0L,
                requestedOffsetUtf16 = requestedOffset,
                offsetRequestSerial = requestSerial,
                onPageChanged = { _, _ -> },
                onLocatorChanged = { locator, _, _ -> lastReported = (locator as ReadingLocator.Text).offset },
                onTapAction = {},
                modifier = Modifier.size(900.dp, 800.dp),
            )
        }
        rule.waitUntil(CiBudget.millis(20_000.0).toLong()) { lastReported != null }
        val target = text.indexOf("\n$heading") + 1
        assertTrue(target > 0)
        rule.runOnIdle {
            requestedOffset = target
            requestSerial = 1L
        }
        rule.waitUntil(CiBudget.millis(20_000.0).toLong()) { lastReported?.let { it in (target - PAGE_SLACK)..target } == true }
        // It stays there: a late publish of other sections does not move the reader off the heading.
        rule.waitForIdle()
        assertTrue(lastReported!! in (target - PAGE_SLACK)..target, "reported $lastReported for $target")
    }

    /** Waits for a report [accepted] takes; a timeout says what was reported, so a failure on a runner can be read. */
    private fun waitForReport(target: Int, accepted: (Int) -> Boolean) {
        try {
            rule.waitUntil(CiBudget.millis(20_000.0).toLong()) { lastReported?.let(accepted) == true }
        } catch (timeout: androidx.compose.ui.test.ComposeTimeoutException) {
            throw AssertionError("reported $lastReported for $target", timeout)
        }
    }

    private fun jumpIsReported(text: String, mode: ReadingMode, heading: String, early: Boolean = false) {
        requestedOffset = null
        requestSerial = 0L
        lastReported = null
        val navigation = PlainTextNavigation(scope(), representation(text), text)
        rule.setContent {
            NovelReaderSurface(
                canonicalText = text,
                navigation = navigation,
                initialLocator = navigation.locatorForOffset(0),
                settings = ReaderSettings(readingMode = mode),
                initialVisualPageIndex = null,
                initialVisualPageCount = null,
                requestedPageIndex = null,
                pageRequestSerial = 0L,
                requestedOffsetUtf16 = requestedOffset,
                offsetRequestSerial = requestSerial,
                onPageChanged = { _, _ -> },
                onLocatorChanged = { locator, _, _ -> lastReported = (locator as ReadingLocator.Text).offset },
                onTapAction = {},
                modifier = Modifier.size(900.dp, 800.dp),
            )
        }
        if (early) {
            // Asked for before the long text's first pages exist: that is where the reader opens.
            val early = text.indexOf("\n$heading") + 1
            rule.runOnIdle {
                requestedOffset = early
                requestSerial = 1L
            }
            waitForReport(early) { it in (early - PAGE_SLACK)..early }
            return
        }
        if (text.length > NOVEL_SECTIONED_TEXT_THRESHOLD) rule.waitUntil(CiBudget.millis(20_000.0).toLong()) { lastReported != null } else rule.waitForIdle()
        val target = text.indexOf("\n$heading") + 1
        assertTrue(target > 0)
        rule.runOnIdle {
            requestedOffset = target
            requestSerial = 1L
        }
        // The reader reports the page that holds the position (a long text's sections begin on a page).
        rule.waitUntil(CiBudget.millis(20_000.0).toLong()) { lastReported?.let { it in (target - PAGE_SLACK)..target } == true }
        // A second jump back works the same way.
        rule.runOnIdle {
            requestedOffset = 0
            requestSerial = 2L
        }
        rule.waitUntil(CiBudget.millis(20_000.0).toLong()) { lastReported == 0 }
    }

    private companion object {
        const val PAGE_SLACK = 1_200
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
