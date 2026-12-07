package dev.shinsou.kmp.ui

import androidx.compose.material3.Text
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.platform.testTag
import dev.shinsou.kmp.contract.ContentCallbacks
import dev.shinsou.kmp.contract.LocalBookTextAction
import dev.shinsou.kmp.contract.LocalEpubLayoutReason
import dev.shinsou.kmp.contract.LocalWorkKind
import dev.shinsou.kmp.ui.work.LocalWorkTracker
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Rule

/** docs/architecture/0011 stage S8: the page of a book looks at its flags again when a long work ends, without being reopened. */
class LocalBookFlagsTest {
    @get:Rule
    val rule = createComposeRule()

    private class Content : ContentCallbacks by ContentCallbacks.None {
        @Volatile var needsReimport = true
        @Volatile var blocker: LocalEpubLayoutReason? = LocalEpubLayoutReason.LARGE_BOOK
        @Volatile var action: LocalBookTextAction? = null
        var looks = 0
        override suspend fun localBookNeedsReimport(mangaId: Long): Boolean { looks++; return needsReimport }
        override suspend fun localRichTextBlocker(mangaId: Long) = blocker
        override suspend fun localBookTextAction(mangaId: Long) = action
        override suspend fun canResplitLocalText(mangaId: Long) = false
    }

    private fun show(content: Content, tracker: LocalWorkTracker, isLocal: Boolean = true) {
        rule.setContent {
            val flags = rememberLocalBookFlags(content, 1L, isLocal, Dispatchers.Default, tracker)
            Text("${flags.needsReimport}|${flags.richTextBlocker}|${flags.textAction}", androidx.compose.ui.Modifier.testTag("flags"))
        }
    }



    @Test
    fun theFlagsAreLookedAtAgainWhenAWorkEndsSoTheNoticeGoesWithoutReopeningThePage() {
        val content = Content()
        val tracker = LocalWorkTracker()
        show(content, tracker)
        rule.waitUntil(5_000) { rule.onAllNodesText() == "true|LARGE_BOOK|null" }

        // The user imports the original file again: the text is back, and the book can now be read as text.
        content.needsReimport = false
        content.blocker = null
        content.action = LocalBookTextAction.READ_AS_RICH_TEXT
        runBlocking { tracker.run(LocalWorkKind.IMPORT, "story.txt") { } }
        rule.waitUntil(5_000) { rule.onAllNodesText() == "false|null|READ_AS_RICH_TEXT" }
    }

    @Test
    fun aCancelledWorkAlsoMakesThePageLookAgain() {
        val content = Content()
        val tracker = LocalWorkTracker()
        show(content, tracker)
        rule.waitUntil(5_000) { content.looks >= 1 }
        val before = content.looks
        runCatching { runBlocking { tracker.run(LocalWorkKind.RESTORE, null) { error("failed restore") } } }
        rule.waitUntil(5_000) { content.looks > before }
    }

    @Test
    fun aTitleThatIsNotLocalHasNoFlagsAndIsNotAsked() {
        val content = Content()
        show(content, LocalWorkTracker(), isLocal = false)
        rule.waitForIdle()
        assertEquals(0, content.looks)
        assertEquals("false|null|null", rule.onAllNodesText())
    }

    private fun androidx.compose.ui.test.junit4.ComposeContentTestRule.onAllNodesText(): String =
        onNodeWithTag("flags").fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.Text].joinToString("") { it.text }
}
