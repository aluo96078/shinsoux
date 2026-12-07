package dev.shinsou.kmp.ui.reader

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * An EPUB that cannot be shown leaves a blank page, which sends no tap to bring the toolbar back: the
 * panel that replaces it must itself offer the way out and a retry.
 */
@OptIn(ExperimentalTestApi::class)
class EpubLoadFailurePanelTest {
    @get:Rule
    val rule = createComposeRule()

    @Test
    fun theReasonIsShownWithRetryAndCloseThatEachCallBack() {
        var retried = 0
        var closed = 0
        rule.setContent {
            MaterialTheme { EpubLoadFailurePanel("The EPUB resources could not be opened.", { retried++ }, { closed++ }) }
        }

        rule.onNodeWithText("The EPUB resources could not be opened.").assertExists()
        rule.onNodeWithTag("epub-failure-retry").performClick()
        assertEquals(1 to 0, retried to closed)
        rule.onNodeWithTag("epub-failure-close").performClick()
        assertEquals(1 to 1, retried to closed)
    }
}
