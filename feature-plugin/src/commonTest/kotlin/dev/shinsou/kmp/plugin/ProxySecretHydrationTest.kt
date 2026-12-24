package dev.shinsou.kmp.plugin

import dev.shinsou.kmp.data.AppSnapshot
import dev.shinsou.kmp.data.ShinsouRepository
import dev.shinsou.kmp.domain.model.AdvancedSettings
import dev.shinsou.kmp.domain.model.AppSettings
import dev.shinsou.kmp.files.AppFileSystem
import dev.shinsou.kmp.files.TransactionalKeyValueStore
import dev.shinsou.kmp.plugin.browser.PluginBrowserSessionTransport
import dev.shinsou.kmp.plugin.network.PluginUserAgentProvider
import dev.shinsou.kmp.plugin.runtime.NoopScriptPluginRuntimeFactory
import dev.shinsou.kmp.plugin.storage.InMemoryPluginKeyValueStore
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/** Start-up puts the stored proxy key back only for the Worker address it was entered for. */
class ProxySecretHydrationTest {
    private class HookedStore(private val inner: InMemoryPluginKeyValueStore = InMemoryPluginKeyValueStore()) :
        TransactionalKeyValueStore by inner {
        var onSecretRead: (suspend () -> Unit)? = null

        override suspend fun getString(key: String): String? {
            val value = inner.getString(key)
            if (key == SECRET) onSecretRead?.also { onSecretRead = null }?.invoke()
            return value
        }
    }

    private object NoFiles : AppFileSystem {
        override suspend fun write(relativePath: String, bytes: ByteArray) = Unit
        override suspend fun read(relativePath: String): ByteArray? = null
        override suspend fun exists(relativePath: String) = false
        override suspend fun delete(relativePath: String) = false
        override suspend fun deleteTree(relativeDirectory: String) = false
        override suspend fun list(relativeDirectory: String): List<String> = emptyList()
        override fun uri(relativePath: String) = "memory://$relativePath"
    }

    private fun library(url: String, key: String = "") = AppSnapshot(
        settings = AppSettings(advanced = AdvancedSettings(proxyEnabled = true, proxyWorkerUrl = url, proxyApiKey = key)),
    )

    private suspend fun ShinsouRepository.restore(url: String) =
        importSnapshot(ShinsouRepository(library(url)).exportSnapshot())

    private suspend fun TestScope.hydrate(repository: ShinsouRepository, store: HookedStore) {
        PluginSubsystem.create(
            repository = repository,
            platform = PluginSubsystem.PlatformInputs(
                httpClient = HttpClient(MockEngine { respond("") }),
                keyValueStore = store,
                fileSystem = NoFiles,
                runtimeFactory = NoopScriptPluginRuntimeFactory,
                browserSessionTransport = PluginBrowserSessionTransport.Unavailable,
                browserUserAgentProvider = PluginUserAgentProvider { "test" },
            ),
            contentFoundation = null,
            backgroundScope = backgroundScope,
            defaultDispatcher = StandardTestDispatcher(testScheduler),
        ).hydrateProxySecret()
        runCurrent()
    }

    private fun ShinsouRepository.key() = currentSnapshot.settings.advanced.proxyApiKey

    @Test
    fun anUpgradeKeepsTheKeyAndRecordsItsAddress() = runTest {
        val repository = ShinsouRepository(library("https://mine.example/"))
        val store = HookedStore().apply { putString(SECRET, "local") }

        hydrate(repository, store)

        assertEquals("local", repository.key())
        assertEquals("local", store.getString(SECRET))
        assertEquals("https://mine.example", store.getString(URL))
    }

    @Test
    fun aKeyStillInTheSettingsMovesToTheProtectedStore() = runTest {
        val repository = ShinsouRepository(library("https://mine.example", "legacy"))
        val store = HookedStore()

        hydrate(repository, store)

        assertEquals("legacy", repository.key())
        assertEquals("legacy", store.getString(SECRET))
        assertEquals("https://mine.example", store.getString(URL))
    }

    @Test
    fun anOrdinaryStartLoadsTheKeyOfItsAddressEvenWhileConfirmationIsPending() = runTest {
        val repository = ShinsouRepository(library("https://mine.example"))
        repository.restore("https://theirs.example")
        val store = HookedStore().apply {
            putString(SECRET, "typed-after-restore")
            putString(URL, "https://theirs.example")
        }

        hydrate(repository, store)

        assertEquals("typed-after-restore", repository.key())
        assertTrue(repository.currentSnapshot.backupState.proxyReviewRequired)
        assertEquals("typed-after-restore", store.getString(SECRET))
    }

    @Test
    fun aKeyRecordedForAnotherAddressIsDropped() = runTest {
        val repository = ShinsouRepository(library("https://other.example"))
        val store = HookedStore().apply {
            putString(SECRET, "local")
            putString(URL, "https://mine.example")
        }

        hydrate(repository, store)

        assertEquals("", repository.key())
        assertNull(store.getString(SECRET))
        assertNull(store.getString(URL))
    }

    @Test
    fun aRestoreBeforeAnUpgradeLoadedTheKeyNeverReceivesIt() = runTest {
        val repository = ShinsouRepository(library("https://mine.example"))
        repository.restore("https://theirs.example")
        val store = HookedStore().apply { putString(SECRET, "local") }

        hydrate(repository, store)

        assertEquals("", repository.key())
        assertNull(store.getString(SECRET))
        assertNull(store.getString(URL))
    }

    @Test
    fun aKeyWithoutARecordedAddressIsDroppedWhenNoAddressIsSet() = runTest {
        // What restoring a backup without an address left behind in an older version.
        val repository = ShinsouRepository(library("https://mine.example"))
        repository.restore("")
        val store = HookedStore().apply { putString(SECRET, "local") }

        hydrate(repository, store)

        assertEquals("", repository.key())
        assertNull(store.getString(SECRET))
        assertNull(store.getString(URL))
    }

    @Test
    fun aKeyEnteredBeforeItsAddressIsKept() = runTest {
        val repository = ShinsouRepository(library(""))
        val store = HookedStore().apply {
            putString(SECRET, "local")
            putString(URL, "")
        }

        hydrate(repository, store)

        assertEquals("local", repository.key())
        assertEquals("local", store.getString(SECRET))
    }

    @Test
    fun aRestoreWhileTheKeyIsBeingLoadedNeverReceivesIt() = runTest {
        val repository = ShinsouRepository(library("https://mine.example"))
        val store = HookedStore().apply { putString(SECRET, "local") }
        store.onSecretRead = { repository.restore("https://theirs.example") }

        hydrate(repository, store)

        assertEquals("https://theirs.example", repository.currentSnapshot.settings.advanced.proxyWorkerUrl)
        assertEquals("", repository.key())
        assertNull(store.getString(SECRET))
        assertNull(store.getString(URL))
    }

    @Test
    fun aRestoreOfTheSameAddressWhileLoadingKeepsTheKey() = runTest {
        val repository = ShinsouRepository(library("https://mine.example"))
        val store = HookedStore().apply { putString(SECRET, "local") }
        store.onSecretRead = { repository.restore("https://mine.example") }

        hydrate(repository, store)

        assertEquals("local", repository.key())
        assertEquals("local", store.getString(SECRET))
    }

    private companion object {
        const val SECRET = "network.proxy.secret"
        const val URL = "network.proxy.secret.url"
    }
}
