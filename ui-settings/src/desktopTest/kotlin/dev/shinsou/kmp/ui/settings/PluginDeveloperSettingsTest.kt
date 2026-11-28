package dev.shinsou.kmp.ui.settings

import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import dev.shinsou.kmp.ui.core.LocalAppUnlocked
import dev.shinsou.kmp.ui.i18n.StringKey
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertEquals

/** The extension developer mode on the Developer settings page (moved from the package-security dialog). */
@OptIn(ExperimentalTestApi::class)
class PluginDeveloperSettingsTest {
    @get:Rule
    val rule = createComposeRule()

    private fun show(controls: PluginDeveloperSettingsControls, unlocked: Boolean = true) {
        rule.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalAppUnlocked provides unlocked) {
                    LazyColumn { pluginDeveloperGroup(controls) }
                }
            }
        }
    }

    private fun text(key: StringKey) = key.english

    @Test
    fun theSwitchOffShowsNoAddressEditorAndTurnsTheModeOn() {
        val changes = mutableListOf<Boolean>()
        show(PluginDeveloperSettingsControls(false, emptyList(), { changes += it }, {}))

        rule.onNodeWithText(text(StringKey.EXTENSION_DEVELOPER_MODE)).assertExists()
        rule.onNodeWithText(text(StringKey.LOAD_UNSIGNED_PLUGINS_FROM_A_DEVELOPMENT_SERVER)).assertExists()
        rule.onNodeWithText(text(StringKey.SAVE_ADDRESSES)).assertDoesNotExist()
        rule.onNode(isToggleable()).performClick()
        assertEquals(listOf(true), changes)
    }

    @Test
    fun theAddressEditorIsOfferedOnlyWhileOnAndSavesTheTrimmedLines() {
        val saved = mutableListOf<List<String>>()
        show(PluginDeveloperSettingsControls(true, listOf("192.168.1.20"), {}, { saved += it }))

        rule.onNodeWithText(text(StringKey.DEVELOPMENT_SERVER_ADDRESSES)).assertExists()
        rule.onNodeWithText("192.168.1.20").performTextReplacement(" 10.0.0.5 \n\n192.168.1.20 ")
        rule.onNodeWithText(text(StringKey.SAVE_ADDRESSES)).performClick()
        assertEquals(listOf(listOf("10.0.0.5", "192.168.1.20")), saved)
    }

    @Test
    fun nothingCanBeChangedWhileTheAppIsLocked() {
        show(PluginDeveloperSettingsControls(true, emptyList(), {}, {}), unlocked = false)

        rule.onNode(isToggleable()).assertIsNotEnabled()
        rule.onNodeWithText(text(StringKey.SAVE_ADDRESSES)).assertIsNotEnabled()
    }

    @Test
    fun theSaveButtonIsEnabledWhileUnlocked() {
        show(PluginDeveloperSettingsControls(true, emptyList(), {}, {}))

        rule.onNodeWithText(text(StringKey.SAVE_ADDRESSES)).assertIsEnabled()
    }
}
