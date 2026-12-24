package dev.shinsou.kmp.ui.reader

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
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
import dev.shinsou.kmp.translation.ChapterTranslation
import dev.shinsou.kmp.translation.TranslatedSegment
import dev.shinsou.kmp.translation.TranslationDisplayMode
import dev.shinsou.kmp.translation.TranslationDisplayText
import java.util.concurrent.LinkedBlockingQueue
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import org.junit.Rule

/**
 * A jump to a text position is acted on exactly once in a long text, whose first pages come a moment
 * after it is opened: not lost when it arrives together with them, and not repeated when another text
 * (a translation) takes the place of the one it was made in.
 */
class NovelReaderJumpTimingTest {
    @get:Rule
    val rule = createComposeRule()

    /** Holds the search for the sections until the test runs it. */
    private class HeldDispatcher : CoroutineDispatcher() {
        val held = LinkedBlockingQueue<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) = held.put(block)
    }

    private val paragraph = "他走在回家的路上，想著今天發生的事情，心裡有些不安。".repeat(40)
    private val text = (1..90).joinToString("\n\n") { "第${it}章　標題$it\n\n$paragraph" } + "\n"
    private val navigation = PlainTextNavigation(scope(), representation(), text)

    private var anchor by mutableStateOf<ReadingLocator>(navigation.locatorForOffset(0))
    private var display by mutableStateOf<TranslationDisplayText?>(null)
    private var requestedOffset by mutableStateOf<Int?>(null)
    private var requestSerial by mutableStateOf(0L)
    @Volatile private var lastReported: Int? = null

    private fun chapter(number: Int) = text.indexOf("\n第${number}章") + 1

    private fun show(mode: ReadingMode, dispatcher: CoroutineDispatcher = Dispatchers.Default) = rule.setContent {
        CompositionLocalProvider(LocalNovelWorkDispatcher provides dispatcher) {
            NovelReaderSurface(
                canonicalText = text,
                navigation = navigation,
                initialLocator = anchor,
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
                display = display,
                modifier = Modifier.size(900.dp, 800.dp),
            )
        }
    }

    private fun jumpTo(offset: Int) {
        requestedOffset = offset
        requestSerial += 1
    }

    private fun awaitReportNear(target: Int) {
        rule.waitUntil(CiBudget.millis(20_000.0).toLong()) { lastReported != null }
        rule.waitForIdle()
        try {
            rule.waitUntil(CiBudget.millis(5_000.0).toLong()) { lastReported!! in (target - PAGE_SLACK)..target }
        } catch (timeout: androidx.compose.ui.test.ComposeTimeoutException) {
            throw AssertionError("reported $lastReported for $target", timeout)
        }
    }

    /** The jump and the sections reach the reader in one composition. */
    private fun jumpTogetherWithTheSections(mode: ReadingMode) {
        val held = HeldDispatcher()
        show(mode, held)
        rule.waitUntil(CiBudget.millis(20_000.0).toLong()) { held.held.isNotEmpty() }
        rule.runOnIdle {
            held.held.take().run()
            jumpTo(chapter(80))
        }
        awaitReportNear(chapter(80))
    }

    @Test
    fun aJumpTogetherWithTheFirstPagesIsNotLostPaged() = jumpTogetherWithTheSections(ReadingMode.PAGER_LTR)

    @Test
    fun aJumpTogetherWithTheFirstPagesIsNotLostContinuous() = jumpTogetherWithTheSections(ReadingMode.WEBTOON)

    @Test
    fun aJumpWhileTheSectionsAreStillBeingFoundIsWhereTheReaderOpens() {
        val held = HeldDispatcher()
        show(ReadingMode.PAGER_LTR, held)
        rule.waitUntil(CiBudget.millis(20_000.0).toLong()) { held.held.isNotEmpty() }
        rule.runOnIdle { jumpTo(chapter(80)) }
        rule.waitForIdle()
        held.held.take().run()
        awaitReportNear(chapter(80))
    }

    private fun translated(): TranslationDisplayText {
        val lines = text.split('\n')
        val segments = lines.map { TranslatedSegment(it, if (it.isEmpty()) null else it + "譯") }
        return TranslationDisplayText.build(text, ChapterTranslation(segments, 0, lines.size), TranslationDisplayMode.TRANSLATION)!!
    }

    /** The shell passes the reader's position along with the other text; an earlier jump must not win over it. */
    @Test
    fun switchingToATranslationKeepsThePositionReachedAfterAJump() {
        val translation = translated()
        show(ReadingMode.PAGER_LTR)
        rule.waitUntil(CiBudget.millis(20_000.0).toLong()) { lastReported != null }
        rule.runOnIdle { jumpTo(chapter(40)) }
        awaitReportNear(chapter(40))

        rule.runOnIdle {
            lastReported = null
            anchor = navigation.locatorForOffset(chapter(80))
            display = translation
        }
        awaitReportNear(chapter(80))

        // A jump in the translation works, and going back to the original keeps what was reached.
        rule.runOnIdle { jumpTo(chapter(20)) }
        awaitReportNear(chapter(20))
        rule.runOnIdle {
            lastReported = null
            anchor = navigation.locatorForOffset(chapter(60))
            display = null
        }
        awaitReportNear(chapter(60))
    }

    /**
     * The translation arrives [frames] frames after the jump, before the reader reported it: the shell
     * still passes the position from before the jump, and the jump must win over it.
     */
    private fun translationArrivesBeforeTheJumpIsReported(frames: Int, mode: ReadingMode) {
        val translation = translated()
        show(mode)
        rule.waitUntil(CiBudget.millis(20_000.0).toLong()) { lastReported != null }
        rule.waitForIdle()
        rule.mainClock.autoAdvance = false
        rule.runOnUiThread { jumpTo(chapter(80)) }
        repeat(frames) { rule.mainClock.advanceTimeByFrame() }
        rule.runOnUiThread {
            anchor = navigation.locatorForOffset(lastReported!!)
            lastReported = null
            display = translation
        }
        rule.mainClock.autoAdvance = true
        awaitReportNear(chapter(80))
    }

    @Test
    fun aTranslationOneFrameAfterAJumpKeepsTheJumpContinuous() =
        translationArrivesBeforeTheJumpIsReported(1, ReadingMode.WEBTOON)

    @Test
    fun aTranslationTwoFramesAfterAJumpKeepsTheJumpContinuous() =
        translationArrivesBeforeTheJumpIsReported(2, ReadingMode.WEBTOON)

    @Test
    fun aTranslationThreeFramesAfterAJumpKeepsTheJumpContinuous() =
        translationArrivesBeforeTheJumpIsReported(3, ReadingMode.WEBTOON)

    @Test
    fun aTranslationOneFrameAfterAJumpKeepsTheJumpPaged() =
        translationArrivesBeforeTheJumpIsReported(1, ReadingMode.PAGER_LTR)

    private companion object {
        const val PAGE_SLACK = 1_200
    }

    private fun representation() = ContentRepresentation.PlainText(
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
