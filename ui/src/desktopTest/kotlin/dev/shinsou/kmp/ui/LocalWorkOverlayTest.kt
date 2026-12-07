package dev.shinsou.kmp.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import dev.shinsou.kmp.contract.LocalWorkKind
import dev.shinsou.kmp.contract.LocalWorkPhase
import dev.shinsou.kmp.contract.LocalWorkProgress
import dev.shinsou.kmp.contract.LocalWorkProgressSession
import dev.shinsou.kmp.contract.LocalWorkUnit
import dev.shinsou.kmp.contract.localWorkReporter
import dev.shinsou.kmp.ui.i18n.LocalShinsouStrings
import dev.shinsou.kmp.ui.i18n.shinsouStringsFor
import dev.shinsou.kmp.ui.work.LocalWorkResult
import dev.shinsou.kmp.ui.work.LocalWorkState
import dev.shinsou.kmp.ui.work.LocalWorkTracker
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import org.junit.Rule

/** docs/architecture/0011 stage S8: the card of a long work shows its stage and progress, waits a second, and cancels. */
class LocalWorkOverlayTest {
    @get:Rule
    val rule = createComposeRule()

    private val work = LocalWorkState(
        id = 1, kind = LocalWorkKind.IMPORT, name = "故事.txt",
        progress = LocalWorkProgress(LocalWorkPhase.SAVING_CHAPTERS, LocalWorkUnit.CHAPTERS, 5, 8, resumedChapters = 3),
        startedAtEpochMillis = 0, cancellable = true,
    )

    private fun card(work: LocalWorkState, hosting: LongWorkHosting, onCancel: () -> Unit = {}) {
        rule.setContent {
            CompositionLocalProvider(LocalShinsouStrings provides shinsouStringsFor("zh-TW")) {
                LocalWorkCard(work, hosting, onCancel)
            }
        }
    }

    @Test
    fun theCardNamesTheWorkTheStageHowFarItIsAndThatItContinuesAnEarlierImport() {
        card(work, LongWorkHosting.PLAIN)
        rule.onNodeWithTag("local-work-title").assertTextEquals("正在匯入「故事.txt」")
        rule.onNodeWithTag("local-work-phase").assertTextEquals("儲存章節 · 第 5 / 8 章")
        rule.onNodeWithTag("local-work-resumed").assertTextEquals("接續上次未完成的匯入（已有 3 章先存好了）。")
        rule.onNodeWithTag("local-work-hosting-note").assertDoesNotExist()
    }

    @Test
    fun anImportThatContinuesNothingHasNoContinueLine() {
        card(work.copy(progress = work.progress.copy(resumedChapters = 0)), LongWorkHosting.PLAIN)
        rule.onNodeWithTag("local-work-resumed").assertDoesNotExist()
    }

    @Test
    fun whatThePlatformDoesIsToldOnTheCard() {
        card(work, LongWorkHosting.NEEDS_FOREGROUND)
        rule.onNodeWithTag("local-work-hosting-note").assertTextContains("保持在前景", substring = true)
    }

    @Test
    fun anAndroidImportSaysItKeepsGoingWhenTheUserLeaves() {
        card(work, LongWorkHosting.CONTINUES_IN_BACKGROUND)
        rule.onNodeWithTag("local-work-hosting-note").assertTextContains("離開 App 後仍會繼續", substring = true)
    }

    @Test
    fun theCancelButtonAsksToCancelAndIsOffOnceItWasPressed() {
        var cancelled = 0
        card(work, LongWorkHosting.PLAIN) { cancelled++ }
        rule.onNodeWithTag("local-work-cancel").assertIsEnabled().performClick()
        assertEquals(1, cancelled)
        card(work.copy(cancelRequested = true), LongWorkHosting.PLAIN)
        rule.onNodeWithTag("local-work-cancel").assertIsNotEnabled()
    }

    @Test
    fun aWorkThatCannotBeCancelledHasNoCancelButton() {
        card(work.copy(kind = LocalWorkKind.RESTORE, cancellable = false), LongWorkHosting.PLAIN)
        rule.onNodeWithTag("local-work-cancel").assertDoesNotExist()
        rule.onNodeWithTag("local-work-cannot-cancel").assertTextEquals("目前是最後一步，已無法取消。")
    }

    @Test
    fun theOverlayShowsNothingForAShortWorkAndTheCardForALongOneAndItsButtonCancelsTheWork() {
        val tracker = LocalWorkTracker()
        rule.setContent {
            CompositionLocalProvider(LocalShinsouStrings provides shinsouStringsFor("zh-TW")) {
                LocalWorkOverlay(LongWorkHosting.PLAIN, tracker = tracker, showAfterMillis = 400L)
            }
        }
        val scope = CoroutineScope(Dispatchers.Default)
        // A short work: over before the card would show.
        runBlocking { tracker.run(LocalWorkKind.IMPORT, "small.txt") { kotlinx.coroutines.delay(50) } }
        rule.waitForIdle()
        rule.onNodeWithTag("local-work-card").assertDoesNotExist()

        // A long one: the card shows after the delay, with the progress the work reports.
        val started = CompletableDeferred<Unit>()
        val result = scope.async {
            tracker.run(LocalWorkKind.IMPORT, "big.txt") {
                val session = LocalWorkProgressSession(currentCoroutineContext().localWorkReporter())
                session.phase(LocalWorkPhase.READING_FILE, LocalWorkUnit.BYTES, 3L * 1024 * 1024 * 1024)
                session.advance(1_610_612_736L)
                started.complete(Unit)
                awaitCancellation()
            }
        }
        runBlocking { started.await() }
        rule.onNodeWithTag("local-work-card").assertDoesNotExist()
        rule.waitUntil(5_000) { rule.onAllNodesWithTagCount("local-work-card") == 1 }
        rule.onNodeWithTag("local-work-phase").assertTextEquals("讀取檔案 · 1.5 GiB / 3.0 GiB")
        rule.onNodeWithTag("local-work-cancel").performClick()
        assertEquals(LocalWorkResult.Cancelled, runBlocking { result.await() })
        rule.waitUntil(5_000) { rule.onAllNodesWithTagCount("local-work-card") == 0 }
        assertTrue(!tracker.isRunning)
    }

    private fun androidx.compose.ui.test.junit4.ComposeContentTestRule.onAllNodesWithTagCount(tag: String): Int =
        onAllNodes(androidx.compose.ui.test.hasTestTag(tag)).fetchSemanticsNodes().size
}
