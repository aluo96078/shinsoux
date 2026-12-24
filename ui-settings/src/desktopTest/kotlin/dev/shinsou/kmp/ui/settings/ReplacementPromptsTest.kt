package dev.shinsou.kmp.ui.settings

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import dev.shinsou.kmp.backup.AutoBackupEntry
import dev.shinsou.kmp.domain.model.AppSettings
import dev.shinsou.kmp.domain.model.Category
import dev.shinsou.kmp.domain.model.BackupState
import dev.shinsou.kmp.domain.model.DownloadQueueItem
import dev.shinsou.kmp.domain.model.DownloadState
import dev.shinsou.kmp.ui.i18n.LocalShinsouStrings
import dev.shinsou.kmp.ui.i18n.shinsouStringsFor
import org.junit.Rule
import org.junit.Test

/** Prompts about what the library held close when a restore, reset or import replaced it. */
class ReplacementPromptsTest {
    @get:Rule
    val rule = createComposeRule()

    private var replacement by mutableStateOf(0L)

    private fun show(content: @androidx.compose.runtime.Composable () -> Unit) {
        rule.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalShinsouStrings provides shinsouStringsFor("en"), content = content)
            }
        }
    }

    private fun backups() = show {
        BackupScreen(
            state = BackupState(),
            onBack = {},
            onCreate = {},
            onRestore = {},
            onAutomaticChange = {},
            onReset = {},
            automaticBackups = listOf(AutoBackupEntry("one.json", 1)),
            replacement = replacement,
        )
    }

    private fun click(description: String) {
        rule.onNode(hasScrollToNodeAction()).performScrollToNode(hasContentDescription(description))
        rule.onNodeWithContentDescription(description).performClick()
    }

    @Test
    fun theRestorePromptCloses() {
        backups()
        click("Restore one.json")
        rule.onNodeWithText("Restore automatic backup?").assertExists()

        replacement = 2
        rule.onNodeWithText("Restore automatic backup?").assertDoesNotExist()
    }

    @Test
    fun theDeletePromptCloses() {
        backups()
        click("Delete one.json")
        rule.onNodeWithText("Delete automatic backup?").assertExists()

        replacement = 2
        rule.onNodeWithText("Delete automatic backup?").assertDoesNotExist()
    }

    /** Confirmed after the restore it was opened before, it would erase what was just restored. */
    @Test
    fun theResetPromptCloses() {
        backups()
        rule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Reset data"))
        rule.onNodeWithText("Reset data").performClick()
        rule.onNodeWithText("Reset this device?").assertExists()

        replacement = 2
        rule.onNodeWithText("Reset this device?").assertDoesNotExist()
    }

    private fun downloads(state: DownloadState) = show {
        DownloadsScreen(
            queue = listOf(DownloadQueueItem(id = "1:1", mangaId = 1, chapterId = 1, state = state)),
            mangaById = emptyMap(),
            chapterById = emptyMap(),
            paused = false,
            onBack = {},
            onPauseChange = {},
            onRetry = {},
            onRemove = {},
            onMove = { _, _ -> },
            onClearCompleted = {},
            replacement = replacement,
        )
    }

    @Test
    fun theClearCompletedPromptCloses() {
        downloads(DownloadState.DOWNLOADED)
        rule.onNodeWithContentDescription("More actions").performClick()
        rule.onNodeWithText("Clear completed").performClick()
        rule.onNodeWithText("Clear completed downloads?").assertExists()

        replacement = 2
        rule.onNodeWithText("Clear completed downloads?").assertDoesNotExist()
    }

    @Test
    fun thePendingRemovalOfDownloadsCloses() {
        downloads(DownloadState.ERROR)
        rule.onNodeWithContentDescription("More actions").performClick()
        rule.onNodeWithText("Remove failed").performClick()
        rule.onNodeWithText("Remove 1 items from the queue?").assertExists()

        replacement = 2
        rule.onNodeWithText("Remove 1 items from the queue?").assertDoesNotExist()
    }

    @Test
    fun theCategoryPromptsClose() {
        show {
            CompositionLocalProvider(LocalLibraryReplacement provides replacement) {
                SettingsScreen(
                    settings = AppSettings(),
                    categories = listOf(Category(id = 5, name = "Shelf", sort = 1)),
                    onBack = {},
                    onChange = {},
                    onCreateCategory = { true },
                    onRenameCategory = { _, _ -> true },
                    onDeleteCategory = {},
                    onReorderCategories = {},
                    authenticate = { true },
                    wideLayout = true,
                )
            }
        }
        rule.onAllNodesWithText("Library").onFirst().performClick()
        rule.onNodeWithContentDescription("Delete Shelf").performScrollTo().performClick()
        rule.onNodeWithText("Delete Shelf?").assertExists()
        replacement = 2
        rule.onNodeWithText("Delete Shelf?").assertDoesNotExist()

        rule.onNodeWithContentDescription("Rename Shelf").performScrollTo().performClick()
        rule.onNodeWithText("Rename category").assertExists()
        replacement = 3
        rule.onNodeWithText("Rename category").assertDoesNotExist()
    }
}
