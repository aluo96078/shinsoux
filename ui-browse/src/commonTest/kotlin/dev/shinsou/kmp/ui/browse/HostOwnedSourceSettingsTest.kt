package dev.shinsou.kmp.ui.browse

import dev.shinsou.kmp.domain.model.SourceKey
import dev.shinsou.kmp.plugin.contracts.BrowseSource
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HostOwnedSourceSettingsTest {
    @Test
    fun aServerSourceNeverOffersThePluginSettings() {
        val server = BrowseSource(
            id = 1,
            name = "Home Komga",
            language = "all",
            baseUrl = "http://komga.lan",
            supportsLogin = true,
            sourceKey = SourceKey(packageId = "host.server.komga.11111111-1111-4111-8111-111111111111", sourceId = "catalog"),
        )
        assertTrue(isHostOwnedSource(server))
        assertFalse(pluginSettingsAvailable(server), "no cookies, browser sign-in or preferences for a host-owned source")

        val plugin = server.copy(sourceKey = SourceKey(packageId = "example.plugin", sourceId = "catalog"))
        assertFalse(isHostOwnedSource(plugin))
        assertTrue(pluginSettingsAvailable(plugin))
    }
}
