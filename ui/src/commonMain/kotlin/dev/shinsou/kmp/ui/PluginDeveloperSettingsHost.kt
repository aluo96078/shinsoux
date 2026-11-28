package dev.shinsou.kmp.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dev.shinsou.kmp.concurrent.runCatchingCancellable
import dev.shinsou.kmp.plugin.contracts.ExtensionTrust
import dev.shinsou.kmp.plugin.contracts.PluginDeveloperModeSettings
import dev.shinsou.kmp.ui.settings.PluginDeveloperSettingsControls
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

/**
 * The extension developer mode of Settings > Developer (ADR-0002 §8.1): the device-local state is
 * read from [trust] while the page is [active], and a change goes through the same calls the
 * Extensions page's package-security dialog made (they reload the `~dev` packages and the
 * repository trust). Null while the state is unknown or the app has no developer-mode store.
 */
@Composable
internal fun rememberPluginDeveloperControls(
    trust: ExtensionTrust,
    active: Boolean,
    workDispatcher: CoroutineDispatcher,
    actions: UserActions,
): PluginDeveloperSettingsControls? {
    var current by remember(trust) { mutableStateOf<PluginDeveloperModeSettings?>(null) }
    suspend fun reload() {
        // An unreadable state keeps the group hidden rather than showing a guess.
        current = runCatchingCancellable { withContext(workDispatcher) { trust.packageSecurity().developerMode } }.getOrNull()
    }
    LaunchedEffect(trust, active) { if (active) reload() }
    fun change(action: suspend ExtensionTrust.() -> Unit) = actions.onUi {
        try {
            withContext(workDispatcher) { trust.action() }
        } finally {
            // Also after a refused address: the editor then shows what is really saved.
            reload()
        }
    }
    return current?.let { developer ->
        PluginDeveloperSettingsControls(
            enabled = developer.enabled,
            lanHosts = developer.lanHosts,
            onEnabledChange = { on -> change { setPluginDeveloperMode(on) } },
            onLanHostsSave = { hosts -> change { setPluginDeveloperHosts(hosts) } },
        )
    }
}
