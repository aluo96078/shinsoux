package dev.shinsou.kmp.ui.library

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import dev.shinsou.kmp.domain.model.Chapter
import dev.shinsou.kmp.domain.model.HistoryItem
import dev.shinsou.kmp.domain.model.Manga
import dev.shinsou.kmp.domain.model.UpdateItem
import dev.shinsou.kmp.ui.i18n.LocalShinsouStrings
import dev.shinsou.kmp.ui.i18n.shinsouStringsFor
import org.junit.Rule
import org.junit.Test

/** A restore, reset or import takes the selection and the open prompt of the activity pages with it. */
class ActivityReplacementTest {
    @get:Rule
    val rule = createComposeRule()

    private val manga = Manga(id = 1, source = 1, url = "/a", title = "Title A")
    private val chapter = Chapter(id = 1, mangaId = 1, url = "/a/1", name = "Chapter 1")
    private var replacement by mutableStateOf(0L)

    @Test
    fun theUpdatesSelectionGoesWithAReplacementOnly() {
        var updates by mutableStateOf(listOf(UpdateItem(manga, chapter, 1)))
        rule.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalShinsouStrings provides shinsouStringsFor("en")) {
                    UpdatesScreen(
                        updates = updates,
                        onRefresh = {},
                        onOpenManga = {},
                        onReadChapter = { _, _ -> },
                        onDownloadChapter = { _, _ -> },
                        replacement = replacement,
                    )
                }
            }
        }
        rule.onNodeWithText("Title A").performTouchInput { longClick() }
        rule.onNodeWithText("1 selected").assertExists()

        updates = listOf(UpdateItem(manga.copy(), chapter.copy(read = true), 1))
        rule.onNodeWithText("1 selected").assertExists()

        replacement = 2
        rule.onNodeWithText("1 selected").assertDoesNotExist()
    }

    @Test
    fun theClearHistoryPromptGoesWithAReplacement() {
        rule.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalShinsouStrings provides shinsouStringsFor("en")) {
                    HistoryScreen(
                        history = listOf(HistoryItem(manga, chapter, 1, 0)),
                        onOpenManga = {},
                        onResumeChapter = { _, _ -> },
                        onDeleteChapterHistory = {},
                        onClearHistory = {},
                        replacement = replacement,
                    )
                }
            }
        }
        rule.onNodeWithContentDescription("Clear history").performClick()
        rule.onNodeWithText("Clear reading history?").assertExists()

        replacement = 2
        rule.onNodeWithText("Clear reading history?").assertDoesNotExist()
    }
}
