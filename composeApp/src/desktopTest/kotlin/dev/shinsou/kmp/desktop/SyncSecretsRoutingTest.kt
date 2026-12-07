package dev.shinsou.kmp.desktop

import dev.shinsou.kmp.files.KeyValueStore
import dev.shinsou.kmp.plugin.storage.isSensitivePluginKey
import dev.shinsou.kmp.sync.v3.SessionSlots
import dev.shinsou.kmp.sync.v3.SyncInstallationStore
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * ADR-0015 §11.14.1: what the platform key-value stores keep protected is decided by the key's name (`isSensitivePluginKey`). A store that tells plain
 * from secure shows where the session slots and the installation secret end up, on every platform (they all use that rule).
 */
class SyncSecretsRoutingTest {
    private class SplitStore : KeyValueStore {
        val plain = mutableMapOf<String, String>()
        val secure = mutableMapOf<String, String>()
        private fun target(key: String) = if (isSensitivePluginKey(key)) secure else plain
        override suspend fun getString(key: String): String? = target(key)[key]
        override suspend fun putString(key: String, value: String) { target(key)[key] = value }
        override suspend fun remove(key: String) { target(key).remove(key) }
    }

    @Test
    fun bothTokenSlotsAndTheInstallationSecretGoToTheSecureSideNeverToPlainText() = runBlocking<Unit> {
        val store = SplitStore()
        listOf("a", "b").forEach { store.putString(SessionSlots.slotKey(it), """{"refreshToken":"x"}""") }
        store.putString(SyncInstallationStore.RECORD, "secret")

        assertTrue(store.plain.isEmpty(), "nothing of a session or of the installation is in plain text: ${store.plain.keys}")
        assertEquals(3, store.secure.size)
    }
}
