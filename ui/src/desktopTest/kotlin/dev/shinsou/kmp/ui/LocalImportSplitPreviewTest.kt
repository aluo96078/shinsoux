package dev.shinsou.kmp.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import dev.shinsou.kmp.content.acquisition.TextSplitPlan
import dev.shinsou.kmp.content.acquisition.TextSplitPlanSource
import dev.shinsou.kmp.contract.LocalEpubApproximation
import dev.shinsou.kmp.contract.LocalEpubApproximationKind
import dev.shinsou.kmp.contract.LocalEpubLayoutReason
import dev.shinsou.kmp.contract.LocalEpubReadingClass
import dev.shinsou.kmp.contract.LocalTextSizeSplit
import dev.shinsou.kmp.contract.LocalTextSplitAlternative
import dev.shinsou.kmp.contract.LocalTextSplitChoice
import dev.shinsou.kmp.contract.LocalTextSplitEntry
import dev.shinsou.kmp.contract.LocalTextSplitKind
import dev.shinsou.kmp.contract.LocalTextSplitQuestion
import dev.shinsou.kmp.contract.LocalTextSplitSource
import dev.shinsou.kmp.contract.LocalTextSplitSuspicion
import dev.shinsou.kmp.ui.i18n.LocalShinsouStrings
import dev.shinsou.kmp.ui.i18n.shinsouStringsFor
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import org.junit.Rule
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The import's split preview (docs/architecture/0009 section 3.5), without the dialog window around it. */
@OptIn(ExperimentalTestApi::class)
class LocalImportSplitPreviewTest {
    @get:Rule
    val rule = createComposeRule()

    private var confirmed: LocalTextSplitChoice? = null
    private var cancelled = false

    private fun entry(
        start: Int,
        title: String,
        suspicions: Set<LocalTextSplitSuspicion> = emptySet(),
        kind: LocalTextSplitKind = LocalTextSplitKind.HEADING,
        volume: String? = null,
    ) = LocalTextSplitEntry(start, title, kind, partNumber = null, volumeTitle = volume, suspicions, "前一行", "後一行")

    private val question = LocalTextSplitQuestion(
        documentName = "story.txt",
        textLength = 5_000,
        detected = listOf(
            entry(0, "第一章 起", volume = "第一卷"),
            entry(1_000, "第二章 承", volume = "第一卷"),
            entry(2_000, "第二章 重複", setOf(LocalTextSplitSuspicion.DUPLICATE, LocalTextSplitSuspicion.TOO_SHORT), volume = "第一卷"),
            entry(3_000, "第三章 轉", volume = "第一卷"),
            entry(4_000, "第四章 合", volume = "第一卷"),
        ),
        sizeSplits = listOf(LocalTextSizeSplit(10_000, listOf(0))),
        detectorVersion = 1,
    )

    private fun show(question: LocalTextSplitQuestion = this.question, estimateDispatcher: CoroutineDispatcher = Dispatchers.Default) {
        confirmed = null
        cancelled = false
        rule.setContent {
            CompositionLocalProvider(LocalShinsouStrings provides shinsouStringsFor("zh-TW")) {
                TextSplitPreview(question, onConfirm = { confirmed = it }, onCancel = { cancelled = true }, estimateDispatcher = estimateDispatcher)
            }
        }
    }

    /** A dispatcher that runs nothing until [release]: the estimate of the default plan stays pending for as long as a test needs. */
    private class HeldDispatcher : CoroutineDispatcher() {
        private val held = ConcurrentLinkedQueue<Pair<CoroutineContext, Runnable>>()

        @Volatile
        private var open = false

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (open) Dispatchers.Default.dispatch(context, block) else held.add(context to block)
        }

        fun release() {
            open = true
            while (true) {
                val (context, block) = held.poll() ?: break
                Dispatchers.Default.dispatch(context, block)
            }
        }
    }

    /** The import button is on once the plan shown has been estimated and fits (docs/reports/0013 section 9.N), or the EPUB layout is chosen. */
    private fun awaitImportEnabled() {
        rule.waitUntil(timeoutMillis = 10_000) { runCatching { rule.onNodeWithTag("split-import").assertIsEnabled() }.isSuccess }
    }

    private fun clickImport() {
        awaitImportEnabled()
        rule.onNodeWithTag("split-import").performClick()
    }

    private fun confirmedPlan(): TextSplitPlan = TextSplitPlan.fromCanonicalJson(assertNotNullChoice().planJson)

    private fun assertNotNullChoice(): LocalTextSplitChoice = confirmed ?: error("the preview did not confirm")

    @Test
    fun theDialogShowsTheChaptersAndASummaryAndConfirmingGivesTheDetectedPlan() {
        show()

        (0..2).forEach { rule.onNodeWithTag("split-row-$it").assertExists() }
        rule.onNodeWithText("共 5 章").assertExists()
        rule.onNodeWithText("第一卷 · 第一章 起").assertExists()
        rule.onNodeWithText("過短").assertExists()
        rule.onNodeWithText("重複").assertExists()
        rule.onNodeWithTag("split-check-0").assertIsNotEnabled()
        rule.onNodeWithTag("split-check-1").assertIsOn()

        clickImport()

        val plan = confirmedPlan()
        assertEquals(5, plan.chapters.size)
        assertEquals(false, plan.userAdjusted)
    }

    @Test
    fun theRestButtonIsOnlyOfferedInABatchAndAnswersWithTheDefaultPlanEvenAfterEdits() {
        show()
        rule.onNodeWithTag("split-apply-to-rest").assertDoesNotExist()

        show(question.copy(offersApplyToRest = true))
        rule.onNodeWithText("其餘都用自動分章").assertExists()
        // An edit on this book does not change what the button answers: it is the default plan.
        rule.onNodeWithTag("split-check-1").performClick()
        // The button waits for the estimate of the default plan.
        rule.waitUntil(timeoutMillis = 10_000) { runCatching { rule.onNodeWithTag("split-apply-to-rest").assertIsEnabled() }.isSuccess }
        rule.onNodeWithTag("split-apply-to-rest").performClick()

        val choice = assertNotNullChoice()
        assertTrue(choice.applyToRest)
        assertEquals(5, TextSplitPlan.fromCanonicalJson(choice.planJson).chapters.size)
    }

    /** Pending is not "fits": until the default plan has been estimated the button is off (docs/reports/0013 section 9.L). */
    @Test
    fun theRestButtonIsDisabledWhileTheDefaultPlanIsStillBeingEstimated() {
        val estimate = HeldDispatcher()
        show(question.copy(offersApplyToRest = true), estimate)

        rule.onNodeWithTag("split-apply-to-rest").assertIsNotEnabled()
        rule.onNodeWithTag("split-apply-to-rest").performClick()
        assertNull(confirmed, "a pending estimate does not answer for the rest")

        estimate.release()
        rule.waitUntil(timeoutMillis = 10_000) { runCatching { rule.onNodeWithTag("split-apply-to-rest").assertIsEnabled() }.isSuccess }
        rule.onNodeWithTag("split-apply-to-rest").performClick()
        assertTrue(assertNotNullChoice().applyToRest)
    }

    @Test
    fun anEpubOfPlainTextOffersTheTextByDefaultAndTheEpubLayoutOnRequest() {
        val epub = question.copy(documentName = "novel.epub", offersEpubLayout = true)
        show(epub)

        rule.onNodeWithTag("split-reading-choice").assertExists()
        rule.onNodeWithText("以文字閱讀（依章節標題分章）").assertExists()
        rule.onNodeWithText("保留 EPUB 排版").assertExists()
        // The text is the default: the chapters of its split are what the preview shows.
        rule.onNodeWithTag("split-row-0").assertExists()
        clickImport()
        assertEquals(false, assertNotNullChoice().keepEpubLayout)
        assertEquals(5, confirmedPlan().chapters.size)

        show(epub)
        rule.onNodeWithTag("split-reading-epub").performClick()
        // Keeping the layout leaves nothing to cut: the chapter list goes, the answer is the layout.
        assertEquals(0, rule.onAllNodesWithTag("split-row-0").fetchSemanticsNodes().size)
        awaitImportEnabled()
        clickImport()
        assertEquals(true, assertNotNullChoice().keepEpubLayout)

        show(epub)
        rule.onNodeWithTag("split-reading-epub").performClick()
        rule.onNodeWithTag("split-reading-text").performClick()
        rule.onNodeWithTag("split-row-0").assertExists()
    }

    @Test
    fun aTextFileIsNotOfferedTheEpubLayout() {
        show()

        assertEquals(0, rule.onAllNodesWithTag("split-reading-choice").fetchSemanticsNodes().size)
    }

    @Test
    fun uncheckingAChapterAndConfirmingGivesOneChapterLess() {
        show()

        rule.onNodeWithTag("split-check-3").performClick()
        rule.onNodeWithTag("split-check-3").assertIsOff()
        rule.onNodeWithText("共 4 章").assertExists()
        clickImport()

        val plan = confirmedPlan()
        assertEquals(4, plan.chapters.size)
        assertEquals(listOf(0, 1_000, 2_000, 4_000), plan.chapters.map { it.startUtf16 })
        assertTrue(plan.userAdjusted)
    }

    @Test
    fun aTitleIsRenamedInline() {
        show()

        rule.onNodeWithTag("split-title-1").performClick()
        rule.onNodeWithTag("split-rename-field").performTextClearance()
        rule.onNodeWithTag("split-rename-field").performTextInput("序幕")
        rule.onNodeWithTag("split-rename-done").performClick()
        rule.onNodeWithText("第一卷 · 序幕").assertExists()
        clickImport()

        assertEquals("序幕", confirmedPlan().chapters[1].title)
    }

    @Test
    fun theSuspiciousFilterShowsOnlyTheFlaggedChapters() {
        show()

        rule.onNodeWithTag("split-only-suspicious").performClick()

        assertEquals(1, rule.onAllNodesWithTag("split-row-2").fetchSemanticsNodes().size)
        assertEquals(0, rule.onAllNodesWithTag("split-row-1").fetchSemanticsNodes().size)
        assertEquals(0, rule.onAllNodesWithTag("split-row-3").fetchSemanticsNodes().size)
    }

    @Test
    fun theModeSwitchGivesTheWholeBookAsOneChapterAndResetGoesBack() {
        show()

        rule.onNodeWithTag("split-mode-whole").performClick()
        rule.onNodeWithText("共 1 章").assertExists()
        rule.onNodeWithTag("split-reset").performClick()
        rule.onNodeWithText("共 5 章").assertExists()
        rule.onNodeWithTag("split-mode-whole").performClick()
        clickImport()

        assertEquals(1, confirmedPlan().chapters.size)
    }

    @Test
    fun aRichBookShowsWhereItsChaptersComeFromAndSwitchesToAnotherSource() {
        show(
            question.copy(
                source = LocalTextSplitSource.NAVIGATION,
                alternatives = listOf(
                    LocalTextSplitAlternative(LocalTextSplitSource.HEADINGS, listOf(entry(0, "標題甲"), entry(2_500, "標題乙"))),
                    LocalTextSplitAlternative(LocalTextSplitSource.DETECTOR, listOf(entry(0, "偵測"))),
                ),
            ),
        )

        // The preferred source is the one selected, named after where it comes from.
        rule.onNodeWithText("依書籍目錄").assertExists()
        rule.onNodeWithText("共 5 章").assertExists()
        rule.onNodeWithTag("split-mode-source-headings").performClick()
        rule.onNodeWithText("共 2 章").assertExists()
        clickImport()

        val plan = confirmedPlan()
        assertEquals(TextSplitPlanSource.HEADINGS, plan.source)
        assertEquals(listOf("標題甲", "標題乙"), plan.chapters.map { it.title })
        assertEquals(false, plan.userAdjusted)
    }

    @Test
    fun aTextFileIsOnlyOfferedTheDetector() {
        show()
        rule.onNodeWithText("依偵測結果").assertExists()
        assertEquals(0, rule.onAllNodesWithTag("split-mode-source-headings").fetchSemanticsNodes().size)
    }

    @Test
    fun cancellingAnswersNothing() {
        show()

        rule.onNodeWithTag("split-cancel").performClick()

        assertTrue(cancelled)
        assertNull(confirmed)
    }

    @Test
    fun aSplitThatDoesNotFitTheStoreShowsAnErrorAndCannotBeImported() {
        val title = "章".repeat(200)
        val huge = LocalTextSplitQuestion(
            documentName = "huge.txt",
            textLength = 100_000,
            detected = (0 until 10_000).map { entry(it * 10, title) },
            sizeSplits = listOf(LocalTextSizeSplit(10_000, listOf(0))),
            detectorVersion = 1,
        )
        show(huge)

        // The size estimate runs off the UI thread.
        rule.waitUntil(timeoutMillis = 10_000) { rule.onAllNodesWithTag("split-too-large").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("split-too-large").assertExists()
        rule.onNodeWithTag("split-import").assertIsNotEnabled()
        // 10,000 chapters are in the list, but only the visible ones are composed.
        rule.onNodeWithTag("split-row-0").assertExists()
        assertTrue(rule.onAllNodesWithTag("split-list").fetchSemanticsNodes().isNotEmpty())

        rule.onNodeWithTag("split-mode-whole").performClick()
        rule.waitUntil(timeoutMillis = 10_000) { rule.onAllNodesWithTag("split-too-large").fetchSemanticsNodes().isEmpty() }
        assertEquals(0, rule.onAllNodesWithTag("split-too-large").fetchSemanticsNodes().size)
        awaitImportEnabled()
    }

    @Test
    fun theResplitPreviewStartsFromTheTitlesChaptersAndConfirmsWithItsOwnWords() {
        confirmed = null
        rule.setContent {
            CompositionLocalProvider(LocalShinsouStrings provides shinsouStringsFor("zh-TW")) {
                ResplitDialog(question, onConfirm = { confirmed = it }, onDismiss = { cancelled = true })
            }
        }

        rule.onNodeWithText("重新分章").assertExists()
        rule.onNodeWithText("匯入").assertDoesNotExist()
        rule.onNodeWithText("共 5 章").assertExists()
        clickImport()
        assertEquals(5, confirmedPlan().chapters.size)
    }

    private val epubQuestion = question.copy(
        documentName = "novel.epub",
        offersEpubLayout = true,
        readingClass = LocalEpubReadingClass.RICH,
        approximations = listOf(
            LocalEpubApproximation(LocalEpubApproximationKind.TABLE_GRID, 3),
            LocalEpubApproximation(LocalEpubApproximationKind.VECTOR_GRAPHIC, 2),
        ),
        verticalWriting = true,
    )

    @Test
    fun aRichEpubIsReadAsTextByDefaultWithItsApproximationsAndAVerticalNoteAndTheEpubIsOneTapAway() {
        show(epubQuestion)

        rule.onNodeWithTag("split-reading-choice").assertExists()
        rule.onNodeWithTag("split-approximations").assertExists()
        rule.onNodeWithTag("split-approx-table_grid").assertExists()
        rule.onNodeWithTag("split-approx-vector_graphic").assertExists()
        rule.onNodeWithText("3 個表格將以簡易格線呈現", substring = true).assertExists()
        rule.onNodeWithTag("split-vertical-note").assertExists()
        // The chapters of the preview are there, and confirming is the text version.
        rule.onNodeWithTag("split-list").assertExists()
        clickImport()
        assertEquals(false, assertNotNullChoice().keepEpubLayout)

        // Keeping the EPUB takes the approximations and the chapter list away.
        show(epubQuestion)
        rule.onNodeWithTag("split-reading-epub").performClick()
        assertEquals(0, rule.onAllNodesWithTag("split-approximations").fetchSemanticsNodes().size)
        assertEquals(0, rule.onAllNodesWithTag("split-vertical-note").fetchSemanticsNodes().size)
        assertEquals(0, rule.onAllNodesWithTag("split-list").fetchSemanticsNodes().size)
        clickImport()
        assertEquals(true, assertNotNullChoice().keepEpubLayout)
    }

    @Test
    fun readingAnEpubTheLibraryHoldsAsTextTellsWhatIsApproximateButHasNoEpubToKeep() {
        show(epubQuestion.copy(offersEpubLayout = false))

        assertEquals(0, rule.onAllNodesWithTag("split-reading-choice").fetchSemanticsNodes().size)
        rule.onNodeWithTag("split-approximations").assertExists()
        rule.onNodeWithTag("split-vertical-note").assertExists()
        rule.onNodeWithTag("split-list").assertExists()
    }

    @Test
    fun anEpubOfPlainTextHasNoApproximationsToList() {
        show(epubQuestion.copy(readingClass = LocalEpubReadingClass.TEXT, approximations = emptyList(), verticalWriting = false))

        rule.onNodeWithTag("split-reading-choice").assertExists()
        assertEquals(0, rule.onAllNodesWithTag("split-approximations").fetchSemanticsNodes().size)
        assertEquals(0, rule.onAllNodesWithTag("split-vertical-note").fetchSemanticsNodes().size)
        rule.onNodeWithTag("split-list").assertExists()
    }

    /** Runs its estimates until [hold]: the estimate of the first question finishes, the one of the question that replaces it does not. */
    private class SwitchableDispatcher : CoroutineDispatcher() {
        private val held = ConcurrentLinkedQueue<Pair<CoroutineContext, Runnable>>()

        @Volatile
        private var holding = false

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (holding) held.add(context to block) else Dispatchers.Default.dispatch(context, block)
        }

        fun hold() {
            holding = true
        }

        fun release() {
            holding = false
            while (true) {
                val (context, block) = held.poll() ?: break
                Dispatchers.Default.dispatch(context, block)
            }
        }
    }

    private var current by mutableStateOf(question)

    /** docs/reports/0013 section 9.M, 7: a question that replaces another in the same place has not been estimated: the last one's "fits" is not its. */
    @Test
    fun aQuestionThatReplacesAnotherDoesNotInheritItsEstimate() {
        val estimates = SwitchableDispatcher()
        current = question.copy(offersApplyToRest = true)
        rule.setContent {
            CompositionLocalProvider(LocalShinsouStrings provides shinsouStringsFor("zh-TW")) {
                TextSplitPreview(current, onConfirm = { confirmed = it }, onCancel = { cancelled = true }, estimateDispatcher = estimates)
            }
        }
        confirmed = null
        rule.waitUntil(timeoutMillis = 10_000) { runCatching { rule.onNodeWithTag("split-apply-to-rest").assertIsEnabled() }.isSuccess }

        estimates.hold()
        rule.runOnUiThread { current = question.copy(documentName = "next.txt", offersApplyToRest = true) }
        rule.waitForIdle()

        rule.onNodeWithTag("split-apply-to-rest").assertIsNotEnabled()
        rule.onNodeWithTag("split-apply-to-rest").performClick()
        assertNull(confirmed, "the next book's plan is not answered for on the strength of the last book's estimate")

        estimates.release()
        rule.waitUntil(timeoutMillis = 10_000) { runCatching { rule.onNodeWithTag("split-apply-to-rest").assertIsEnabled() }.isSuccess }
    }

    /** B: a question that replaces another has no estimate of its own yet: the button that confirms stays off until it has (never on the last one's). */
    @Test
    fun theImportButtonIsOffUntilTheQuestionThatReplacedAnotherHasBeenEstimated() {
        val estimates = SwitchableDispatcher()
        current = question
        rule.setContent {
            CompositionLocalProvider(LocalShinsouStrings provides shinsouStringsFor("zh-TW")) {
                TextSplitPreview(current, onConfirm = { confirmed = it }, onCancel = { cancelled = true }, estimateDispatcher = estimates)
            }
        }
        confirmed = null
        awaitImportEnabled()

        estimates.hold()
        rule.runOnUiThread { current = question.copy(documentName = "next.txt") }
        rule.waitForIdle()

        rule.onNodeWithTag("split-import").assertIsNotEnabled()
        rule.onNodeWithTag("split-import").performClick()
        assertNull(confirmed, "a plan that has not been checked is not confirmed")
        estimates.release()
        awaitImportEnabled()
    }

    /** B: an edit is not confirmed on the estimate of the plan before it, while the new one waits to be estimated. */
    @Test
    fun theImportButtonIsOffWhileAnEditAwaitsItsEstimate() {
        val estimates = SwitchableDispatcher()
        show(question, estimates)
        awaitImportEnabled()

        estimates.hold()
        rule.onNodeWithTag("split-check-1").performClick()
        rule.waitForIdle()

        rule.onNodeWithTag("split-import").assertIsNotEnabled()
        rule.onNodeWithTag("split-import").performClick()
        assertNull(confirmed)
        estimates.release()
        awaitImportEnabled()
        rule.onNodeWithTag("split-import").performClick()
        assertEquals(4, confirmedPlan().chapters.size)
    }

    /** B: the EPUB layout does not depend on the estimate of a plan that is not used. */
    @Test
    fun keepingTheEpubLayoutIsAvailableWhileThePlanIsStillBeingEstimated() {
        val estimate = HeldDispatcher()
        show(question.copy(offersEpubLayout = true), estimate)
        rule.onNodeWithTag("split-import").assertIsNotEnabled()

        rule.onNodeWithTag("split-reading-epub").performClick()

        rule.onNodeWithTag("split-import").assertIsEnabled()
        estimate.release()
    }

    /** 7: an estimate that throws is no crash: the buttons that need it stay off and the preview says why. */
    @Test
    fun anEstimateThatFailsDisablesTheButtonsAndSaysSo() {
        val broken = question.copy(
            documentName = "broken.txt",
            detected = listOf(entry(0, "第一章"), entry(3_000, "第二章"), entry(2_000, "第三章")),
            offersApplyToRest = true,
        )
        show(broken)

        rule.waitUntil(timeoutMillis = 10_000) { rule.onAllNodesWithTag("split-estimate-failed").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("split-import").assertIsNotEnabled()
        rule.onNodeWithTag("split-apply-to-rest").assertIsNotEnabled()
    }

    @Test
    fun theRestButtonIsDisabledWhileTheDefaultPlanDoesNotFitTheStore() {
        val title = "章".repeat(200)
        val huge = LocalTextSplitQuestion(
            documentName = "huge.txt",
            textLength = 100_000,
            detected = (0 until 10_000).map { entry(it * 10, title) },
            sizeSplits = listOf(LocalTextSizeSplit(10_000, listOf(0))),
            detectorVersion = 1,
            offersApplyToRest = true,
        )
        show(huge)

        rule.waitUntil(timeoutMillis = 10_000) { rule.onAllNodesWithTag("split-too-large").fetchSemanticsNodes().isNotEmpty() }
        // The user's own plan is too large, and so is the default one the button would answer with: it can not be pressed.
        rule.waitUntil(timeoutMillis = 10_000) { runCatching { rule.onNodeWithTag("split-apply-to-rest").assertIsNotEnabled() }.isSuccess }
        // Reading the book whole makes the user's plan fit; the default plan is not that, so the button stays off.
        rule.onNodeWithTag("split-mode-whole").performClick()
        rule.waitUntil(timeoutMillis = 10_000) { rule.onAllNodesWithTag("split-too-large").fetchSemanticsNodes().isEmpty() }
        awaitImportEnabled()
        rule.onNodeWithTag("split-apply-to-rest").assertIsNotEnabled()
    }

    @Test
    fun aBookThatNeedsItsLayoutOffersTheRestButtonInABatchAndAnswersWithTheLayout() {
        val layout = question.copy(
            documentName = "comic.epub",
            detected = emptyList(),
            sizeSplits = emptyList(),
            offersEpubLayout = true,
            readingClass = LocalEpubReadingClass.LAYOUT_REQUIRED,
            layoutReason = LocalEpubLayoutReason.IMAGE_DOMINANT,
        )
        show(layout)
        rule.onNodeWithTag("split-apply-to-rest").assertDoesNotExist()

        show(layout.copy(offersApplyToRest = true))
        rule.onNodeWithTag("layout-required-notice").assertExists()
        rule.onNodeWithTag("split-apply-to-rest").performClick()

        val choice = assertNotNullChoice()
        assertTrue(choice.keepEpubLayout)
        assertTrue(choice.applyToRest)
        assertEquals("", choice.planJson)
    }

    @Test
    fun aBookThatNeedsItsLayoutOnlyHasTheReasonAndTheEpub() {
        show(
            question.copy(
                documentName = "comic.epub",
                detected = emptyList(),
                sizeSplits = emptyList(),
                offersEpubLayout = true,
                readingClass = LocalEpubReadingClass.LAYOUT_REQUIRED,
                layoutReason = LocalEpubLayoutReason.IMAGE_DOMINANT,
            ),
        )

        rule.onNodeWithTag("layout-required-notice").assertExists()
        rule.onNodeWithTag("layout-reason-image_dominant").assertExists()
        rule.onNodeWithText("漫畫或繪本", substring = true).assertExists()
        assertEquals(0, rule.onAllNodesWithTag("split-reading-choice").fetchSemanticsNodes().size)
        assertEquals(0, rule.onAllNodesWithTag("split-list").fetchSemanticsNodes().size)
        rule.onNodeWithTag("layout-required-import").performClick()
        assertEquals(true, assertNotNullChoice().keepEpubLayout)
        assertEquals("", assertNotNullChoice().planJson)

        show(question.copy(detected = emptyList(), readingClass = LocalEpubReadingClass.LAYOUT_REQUIRED, layoutReason = LocalEpubLayoutReason.FIXED_LAYOUT))
        rule.onNodeWithTag("split-cancel").performClick()
        assertTrue(cancelled)
        assertNull(confirmed)
    }

    @Test
    fun thePlainTextOfTheSameFileTheLibraryHoldsIsOnlyUpgradedOnTheUsersWord() {
        show(question.copy(detected = emptyList(), sizeSplits = emptyList(), offersUpgrade = true))

        rule.onNodeWithTag("upgrade-notice").assertExists()
        assertEquals(0, rule.onAllNodesWithTag("split-list").fetchSemanticsNodes().size)
        assertEquals(0, rule.onAllNodesWithTag("split-reading-choice").fetchSemanticsNodes().size)
        rule.onNodeWithTag("upgrade-confirm").performClick()
        assertEquals(true, assertNotNullChoice().upgradeToRichText)
        assertEquals(false, assertNotNullChoice().keepEpubLayout)

        show(question.copy(detected = emptyList(), offersUpgrade = true))
        rule.onNodeWithTag("split-cancel").performClick()
        assertTrue(cancelled)
        assertNull(confirmed)
    }
}
