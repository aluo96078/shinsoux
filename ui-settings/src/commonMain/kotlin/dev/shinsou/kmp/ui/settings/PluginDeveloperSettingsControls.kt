package dev.shinsou.kmp.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.shinsou.kmp.ui.core.LocalAppUnlocked
import dev.shinsou.kmp.ui.i18n.LocalShinsouStrings
import dev.shinsou.kmp.ui.i18n.StringKey
import dev.shinsou.kmp.ui.i18n.text

/**
 * The extension (plugin) developer mode as the Developer settings page shows it (ADR-0002 §8.1).
 * The shell owns the device-local store behind it: [onEnabledChange] and [onLanHostsSave] are the
 * calls the Extensions page's package-security dialog used to make, and a refused address reaches
 * the user through the shell's failure message.
 */
public class PluginDeveloperSettingsControls(
    public val enabled: Boolean,
    /** The saved private-network addresses of the development server, besides this device itself. */
    public val lanHosts: List<String>,
    public val onEnabledChange: (Boolean) -> Unit,
    public val onLanHostsSave: (List<String>) -> Unit,
)

/** The "Extensions" group of the Developer page: the extension developer mode and its server addresses. */
internal fun LazyListScope.pluginDeveloperGroup(controls: PluginDeveloperSettingsControls) {
    item("plugin-developer-title") { PluginDeveloperGroupTitle() }
    item("plugin-developer-mode") { PluginDeveloperModeToggle(controls) }
    if (controls.enabled) {
        item("plugin-developer-hosts") { PluginDeveloperHostsEditor(controls) }
    }
}

@Composable
private fun PluginDeveloperGroupTitle() {
    Text(
        LocalShinsouStrings.current.text(StringKey.EXTENSIONS),
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 4.dp, top = 14.dp, bottom = 2.dp),
    )
}

@Composable
private fun PluginDeveloperModeToggle(controls: PluginDeveloperSettingsControls) {
    val strings = LocalShinsouStrings.current
    // Like the dialogs that grant things, it changes nothing while the app is locked.
    ToggleSetting(
        title = strings.text(StringKey.EXTENSION_DEVELOPER_MODE),
        summary = strings.text(StringKey.LOAD_UNSIGNED_PLUGINS_FROM_A_DEVELOPMENT_SERVER),
        checked = controls.enabled,
        enabled = LocalAppUnlocked.current,
        onCheckedChange = controls.onEnabledChange,
    )
}

@Composable
private fun PluginDeveloperHostsEditor(controls: PluginDeveloperSettingsControls) {
    val strings = LocalShinsouStrings.current
    var hosts by remember(controls.lanHosts) { mutableStateOf(controls.lanHosts.joinToString("\n")) }
    Column {
        OutlinedTextField(
            value = hosts,
            onValueChange = { hosts = it },
            label = { Text(strings.text(StringKey.DEVELOPMENT_SERVER_ADDRESSES)) },
            supportingText = { Text(strings.text(StringKey.PRIVATE_NETWORK_ADDRESSES_ONE_PER_LINE_FOR)) },
            minLines = 2,
            enabled = LocalAppUnlocked.current,
            modifier = Modifier.fillMaxWidth(),
        )
        TextButton(
            enabled = LocalAppUnlocked.current,
            onClick = { controls.onLanHostsSave(hosts.lines().map(String::trim).filter(String::isNotEmpty)) },
        ) { Text(strings.text(StringKey.SAVE_ADDRESSES)) }
    }
}
