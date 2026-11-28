package dev.shinsou.kmp.ui.settings

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.shinsou.kmp.backup.BackupBookWithoutText
import dev.shinsou.kmp.ui.i18n.LocalShinsouStrings
import dev.shinsou.kmp.ui.i18n.shinsouStringsFor
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * docs/architecture/0011 stage S8: what the user is told about an import that did not finish (the data it left, to continue or discard) and
 * about the books whose text a backup left out (which, how large, what to do).
 */
class ImportNoticesTest {
    @get:Rule
    val rule = createComposeRule()

    private val mib = 1024L * 1024

    private fun more(interrupted: Long, onDiscard: () -> Unit = {}, inProgress: Boolean = false) {
        rule.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalShinsouStrings provides shinsouStringsFor("zh-TW")) {
                    MoreScreen(
                        downloadCount = 0, lastBackupLabel = null, syncLabel = "", incognitoMode = false, downloadOnlyMode = false,
                        onOpen = {}, onImportLocal = { _, _ -> }, onIncognitoModeChange = {}, onDownloadOnlyModeChange = {},
                        localImportInProgress = inProgress,
                        interruptedImportBytes = interrupted,
                        onDiscardInterruptedImports = onDiscard,
                    )
                }
            }
        }
    }

    @Test
    fun anInterruptedImportsDataIsNamedWithItsSizeAndCanBeDiscardedAfterConfirming() {
        var discarded = 0
        more(interrupted = 1_610_612_736L, onDiscard = { discarded++ })
        rule.onNodeWithText("1.5 GiB", substring = true).assertExists()
        rule.onNodeWithText("從中斷處繼續", substring = true).assertExists()
        rule.onNodeWithTag("interrupted-import-discard").performClick()
        assertEquals(0, discarded, "asks first: the next import would start over")
        rule.onNodeWithTag("interrupted-import-confirm").performClick()
        assertEquals(1, discarded)
    }

    @Test
    fun nothingIsShownForNoDataForAFewBytesOrWhileAnImportRuns() {
        more(interrupted = 0)
        rule.onNodeWithTag("interrupted-import-card").assertDoesNotExistCompat()
    }

    @Test
    fun aFewBytesAreNotWorthACard() {
        more(interrupted = mib - 1)
        rule.onNodeWithTag("interrupted-import-card").assertDoesNotExistCompat()
    }

    @Test
    fun noCardWhileAnImportIsRunningItself() {
        more(interrupted = 5 * mib, inProgress = true)
        rule.onNodeWithTag("interrupted-import-card").assertDoesNotExistCompat()
    }

    private fun androidx.compose.ui.test.SemanticsNodeInteraction.assertDoesNotExistCompat() = assertDoesNotExist()

    private fun notice(books: List<BackupBookWithoutText>, moment: BooksWithoutTextMoment) {
        rule.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalShinsouStrings provides shinsouStringsFor("zh-TW")) {
                    BooksWithoutTextNotice(books, moment)
                }
            }
        }
    }

    @Test
    fun theBackupSaysWhichBooksHaveNoTextAndHowMuchOfItIsLeftOut() {
        notice(listOf(BackupBookWithoutText("巨著", 3L * 1024 * mib), BackupBookWithoutText("長篇", 700 * mib)), BooksWithoutTextMoment.CREATED)
        rule.onNodeWithText("有 2 本書的本文（合計 3.7 GiB）沒有收進這份備份", substring = true).assertExists()
        rule.onNodeWithText("巨著 (3.0 GiB)", substring = true).assertExists()
        rule.onNodeWithText("長篇 (700 MiB)", substring = true).assertExists()
        rule.onNodeWithText("重新匯入各書的原始檔案", substring = true).assertExists()
    }

    @Test
    fun aLongListNamesTheFirstFewAndCountsTheRest() {
        notice((1..11).map { BackupBookWithoutText("書$it", 10L * mib) }, BooksWithoutTextMoment.REVIEW)
        rule.onNodeWithText("書8 (10 MiB)", substring = true).assertExists()
        rule.onNodeWithText("書9 (10 MiB)", substring = true).assertDoesNotExist()
        rule.onNodeWithText("還有 3 本", substring = true).assertExists()
    }

    @Test
    fun afterARestoreTheBooksWithoutTextAreToldToBeImportedAgain() {
        notice(listOf(BackupBookWithoutText("巨著", mib)), BooksWithoutTextMoment.RESTORED)
        rule.onNodeWithText("有 1 本還原的書在此裝置上還沒有本文，請重新匯入它們的原始檔案才能閱讀。", substring = true).assertExists()
    }
}
