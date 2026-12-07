package dev.shinsou.kmp.plugin.browse

import dev.shinsou.kmp.crypto.Sha256
import dev.shinsou.kmp.crypto.SodiumPrimitives
import dev.shinsou.kmp.domain.model.SourceKey
import dev.shinsou.kmp.plugin.contracts.BrowseManga
import dev.shinsou.kmp.plugin.network.PluginHostResolution
import dev.shinsou.kmp.plugin.network.PluginHostResolver
import dev.shinsou.kmp.plugin.network.PluginHttpRequest
import dev.shinsou.kmp.plugin.trust.KeyValueRepositorySecurityStateStore
import dev.shinsou.kmp.plugin.trust.LocalPluginBlocklist
import dev.shinsou.kmp.plugin.trust.PluginPackageSecurity
import dev.shinsou.kmp.plugin.trust.PublisherRepositoryTrustPolicy
import dev.shinsou.kmp.plugin.trust.PublisherRevocationStore
import dev.shinsou.kmp.plugin.trust.PublisherTrustStore
import dev.shinsou.kmp.plugin.trust.publisherRoot
import dev.shinsou.kmp.plugin.trust.signedRevocations
import dev.shinsou.kmp.contract.AccountRepository
import dev.shinsou.kmp.contract.AccountRepositoryDirectory
import dev.shinsou.kmp.data.ShinsouRepository
import dev.shinsou.kmp.domain.model.ExtensionRepo
import dev.shinsou.kmp.files.KeyValueStore
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import dev.shinsou.kmp.plugin.manager.PluginManager
import dev.shinsou.kmp.plugin.model.ExtensionRepository
import dev.shinsou.kmp.plugin.model.InstalledPluginMetadata
import dev.shinsou.kmp.plugin.model.PluginManifest
import dev.shinsou.kmp.plugin.model.SourceIndexEntry
import dev.shinsou.kmp.plugin.model.StoredPlugin
import dev.shinsou.kmp.plugin.storage.InMemoryPluginPackageStore
import dev.shinsou.kmp.plugin.storage.PluginPackageStore
import dev.shinsou.kmp.plugin.network.PluginHttpResponse
import dev.shinsou.kmp.plugin.network.PluginHttpTransport
import dev.shinsou.kmp.plugin.network.PluginNetworkClient
import dev.shinsou.kmp.plugin.repository.ExtensionRepositoryClient
import dev.shinsou.kmp.plugin.repository.ExtensionRepositoryStore
import dev.shinsou.kmp.plugin.repository.KeyValueExtensionRepositoryStore
import dev.shinsou.kmp.plugin.runtime.NoopScriptPluginRuntimeFactory
import dev.shinsou.kmp.plugin.runtime.ScriptPluginEnvironment
import dev.shinsou.kmp.plugin.storage.InMemoryPluginKeyValueStore
import dev.shinsou.kmp.plugin.storage.KeyValuePluginPackageStore
import dev.shinsou.kmp.plugin.storage.KeyValuePluginStorage
import dev.shinsou.kmp.plugin.storage.KeyValuePluginTrustStore
import dev.shinsou.kmp.plugin.trust.PluginVerifier
import dev.shinsou.kmp.plugin.trust.RepositoryTrustPolicies
import dev.shinsou.kmp.plugin.trust.RepositoryTrustDecision
import dev.shinsou.kmp.plugin.trust.RepositoryTrustException
import dev.shinsou.kmp.plugin.trust.RepositoryTrustPolicy

class PluginBrowseRepositoryReconciliationTest {
    @Test
    fun freshInstallAndRefreshNeverSeedOrContactARepository() = runTest {
        val kv = InMemoryPluginKeyValueStore()
        val store = KeyValueExtensionRepositoryStore(kv)
        val portable = ShinsouRepository()
        val requested = CompletableDeferred<Unit>()
        val harness = createHarness(kv, store, portable, indexRequestStarted = requested)
        try {
            repeat(2) { harness.adapter.refresh() }
            assertTrue(portable.currentSnapshot.extensionRepositories.isEmpty())
            assertTrue(store.list().isEmpty())
            assertTrue(harness.adapter.state.value.repositories.isEmpty())
            assertFalse(requested.isCompleted)
        } finally { harness.client.close() }
    }

    @Test
    fun removalSkipsUnrelatedRemoteRefresh() = runTest {
        val kv = InMemoryPluginKeyValueStore()
        val store = KeyValueExtensionRepositoryStore(kv)
        val portable = ShinsouRepository()
        val requested = CompletableDeferred<Unit>()
        store.put(ExtensionRepository("https://remove.example", "Remove"))
        store.put(ExtensionRepository("https://offline.example", "Offline"))
        val harness = createHarness(kv, store, portable, indexRequestStarted = requested)
        try {
            harness.adapter.removeRepository("https://remove.example")
            assertEquals(listOf("https://offline.example"), store.list().map { it.baseUrl })
            assertEquals(listOf("https://offline.example"), portable.currentSnapshot.extensionRepositories.map { it.baseUrl })
            assertFalse(requested.isCompleted)
            assertEquals(null, harness.adapter.state.value.errorMessage)
            harness.adapter.removeRepository("https://offline.example")
            assertTrue(store.list().isEmpty())
        } finally { harness.client.close() }
    }

    @Test
    fun deletionAfterRefreshFailureDoesNotRetryNetworkAndSurvivesRestart() = runTest {
        val kv = InMemoryPluginKeyValueStore()
        val store = KeyValueExtensionRepositoryStore(kv)
        val portable = ShinsouRepository()
        store.put(ExtensionRepository("https://broken.example", "Broken"))
        var calls = 0
        val harness = createHarness(kv, store, portable, onIndexRequest = {
            calls++
            error("Repository unavailable")
        })
        try {
            runCatching { harness.adapter.refresh() }
            val before = calls
            assertTrue(before > 0)
            harness.adapter.removeRepository("https://broken.example")
            assertEquals(before, calls)
            assertTrue(harness.adapter.state.value.repositories.isEmpty())
            assertEquals(null, harness.adapter.state.value.errorMessage)
            val restarted = createHarness(kv, store, portable, onIndexRequest = { error("Must stay offline") })
            try {
                restarted.adapter.refresh()
                assertTrue(restarted.adapter.state.value.repositories.isEmpty())
            } finally { restarted.client.close() }
        } finally { harness.client.close() }
    }

    @Test
    fun aRemovedRepositoryDoesNotKeepItsKeyChangedFlagWhenReAdded() = runTest {
        val kv = InMemoryPluginKeyValueStore()
        val store = KeyValueExtensionRepositoryStore(kv)
        val url = "https://rotated.example"
        store.put(ExtensionRepository(url, "Rotated"))
        var calls = 0
        val harness = createHarness(kv, store, ShinsouRepository(), onIndexRequest = {
            calls++
            throw dev.shinsou.kmp.plugin.trust.RepositoryTrustException.KeyRotatedDuringFetch()
        })
        try {
            runCatching { harness.adapter.refresh() }
            assertTrue(
                harness.adapter.state.value.repositories.single { it.url == url }.signingKeyChangedDuringRefresh,
                "the failed refresh is flagged as a key change",
            )
            harness.adapter.removeRepository(url)
            // The same URL comes back (sync or restore) with no refresh at all in between: only a
            // snapshot rebuild runs, so nothing but the removal itself can have cleared the flag.
            store.put(ExtensionRepository(url, "Rotated"))
            harness.adapter.migrateManga(1L, BrowseManga(sourceId = 42L, url = "/t", title = "T"))
            val readded = harness.adapter.state.value.repositories.single { it.url == url }
            assertFalse(
                readded.signingKeyChangedDuringRefresh,
                "the old verdict does not outlive the repository",
            )
        } finally { harness.client.close() }
    }

    @Test
    fun addAndRemoveRepositoriesMutatePortableSnapshotAndKvMirror() = runTest {
        val kv = InMemoryPluginKeyValueStore()
        val store = KeyValueExtensionRepositoryStore(kv)
        val portable = ShinsouRepository()
        val harness = createHarness(kv, store, portable)

        try {
            harness.adapter.addRepository("https://added.example/index.json")

            val added = ExtensionRepo(
                baseUrl = "https://added.example",
                name = "added.example repository",
                website = "https://added.example/site",
            )
            assertEquals(listOf(added), portable.currentSnapshot.extensionRepositories)
            assertEquals(listOf(added.baseUrl), store.list().map { it.baseUrl })
            assertEquals(listOf(added.baseUrl), harness.adapter.state.value.repositories.map { it.id })

            harness.adapter.removeRepository(added.baseUrl)
            harness.adapter.refresh()

            assertTrue(portable.currentSnapshot.extensionRepositories.isEmpty())
            assertTrue(store.list().isEmpty())
            assertTrue(harness.adapter.state.value.repositories.isEmpty())
        } finally {
            harness.client.close()
        }
    }

    @Test
    fun restoredSnapshotReplacesStaleKvAfterOneTimeLegacyMigration() = runTest {
        val kv = InMemoryPluginKeyValueStore()
        val store = KeyValueExtensionRepositoryStore(kv)
        val stale = ExtensionRepository(
            baseUrl = "https://stale.example",
            name = "Legacy repository",
            website = "https://stale.example/site",
        )
        store.put(stale)
        store.select(stale.baseUrl)
        val portable = ShinsouRepository()
        val harness = createHarness(kv, store, portable)

        try {
            harness.adapter.refresh()
            assertEquals(
                listOf(stale.baseUrl),
                portable.currentSnapshot.extensionRepositories.map { it.baseUrl },
            )

            val restored = ExtensionRepo(
                baseUrl = "https://restored.example",
                name = "Restored repository",
                shortName = "Restored",
                website = "https://restored.example/site",
                signingKeyFingerprint = "restored-fingerprint",
            )
            portable.replaceSnapshot(
                portable.currentSnapshot.copy(extensionRepositories = listOf(restored)),
            )

            harness.adapter.refresh()

            assertEquals(listOf(restored), portable.currentSnapshot.extensionRepositories)
            assertEquals(
                listOf(
                    ExtensionRepository(
                        baseUrl = restored.baseUrl,
                        name = restored.name,
                        shortName = restored.shortName,
                        website = restored.website,
                        signingKeyFingerprint = restored.signingKeyFingerprint,
                    ),
                ),
                store.list(),
            )
            assertEquals(listOf(restored.baseUrl), harness.adapter.state.value.repositories.map { it.id })
            assertEquals(null, store.selected())
        } finally {
            harness.client.close()
        }
    }

    @Test
    fun cancelledRefreshClearsRefreshingFlag() = runTest {
        val kv = InMemoryPluginKeyValueStore()
        val indexRequestStarted = CompletableDeferred<Unit>()
        val indexResponseGate = CompletableDeferred<Unit>()
        val configuredStore = KeyValueExtensionRepositoryStore(kv).also {
            it.put(ExtensionRepository("https://default.example", "Configured"))
        }
        val harness = createHarness(
            kv = kv,
            store = configuredStore,
            portable = ShinsouRepository(),
            indexRequestStarted = indexRequestStarted,
            indexResponseGate = indexResponseGate,
        )

        try {
            val refresh = launch { harness.adapter.refresh() }
            indexRequestStarted.await()
            assertTrue(harness.adapter.state.value.isRefreshing)

            refresh.cancelAndJoin()

            assertFalse(harness.adapter.state.value.isRefreshing)
        } finally {
            harness.client.close()
        }
    }

    @Test
    fun accountSuggestionsExcludeLocalAndDismissedRepositoriesAndFollowTheAccount() = runTest {
        val kv = InMemoryPluginKeyValueStore()
        val store = KeyValueExtensionRepositoryStore(kv)
        val portable = ShinsouRepository()
        val directory = FakeDirectory(
            listOf(
                AccountRepository("https://one.example", "One"),
                AccountRepository("https://two.example", "Two", "ab12"),
                AccountRepository("https://three.example", "Three"),
            ),
        )
        val harness = createHarness(kv, store, portable, accountRepositories = directory, suggestionScope = backgroundScope)

        try {
            runCurrent()
            assertEquals(3, harness.adapter.state.value.repositorySuggestions.size)

            // Already on this device: not a suggestion (also when typed with an index.json suffix).
            harness.adapter.addRepository("https://one.example/index.json")
            assertEquals(listOf("https://two.example", "https://three.example"), harness.adapter.state.value.repositorySuggestions.map { it.url })
            assertEquals("ab12", harness.adapter.state.value.repositorySuggestions.first().signingFingerprint)

            harness.adapter.dismissRepositorySuggestion("https://two.example")
            assertEquals(listOf("https://three.example"), harness.adapter.state.value.repositorySuggestions.map { it.url })
            harness.adapter.refresh()
            assertEquals(listOf("https://three.example"), harness.adapter.state.value.repositorySuggestions.map { it.url })

            // A new account repository shows up without a refresh.
            directory.flow.value = directory.flow.value + AccountRepository("https://four.example", "Four")
            runCurrent()
            assertEquals(
                listOf("https://three.example", "https://four.example"),
                harness.adapter.state.value.repositorySuggestions.map { it.url },
            )

            // Deleting a repository here dismisses it; adding it on purpose lifts the dismissal.
            harness.adapter.removeRepository("https://one.example")
            assertEquals(
                listOf("https://three.example", "https://four.example"),
                harness.adapter.state.value.repositorySuggestions.map { it.url },
            )
            assertTrue(directory.forgotten.isEmpty(), "a plain delete stays on this device")
            harness.adapter.addRepository("https://two.example")
            harness.adapter.removeRepository("https://two.example")
            harness.adapter.addRepository("https://one.example")
            harness.adapter.removeRepository("https://one.example")
            harness.adapter.addRepository("https://one.example")
            assertFalse("https://one.example" in harness.adapter.state.value.repositorySuggestions.map { it.url })
            harness.adapter.removeRepository("https://one.example")
            assertFalse("https://one.example" in harness.adapter.state.value.repositorySuggestions.map { it.url })
        } finally {
            harness.client.close()
        }
    }

    @Test
    fun theRemovalFromTheAccountIsMadeDurableInOneStepBeforeTheLocalDeletion() = runTest {
        val kv = InMemoryPluginKeyValueStore()
        val store = KeyValueExtensionRepositoryStore(kv)
        val portable = ShinsouRepository()
        val directory = FakeDirectory(emptyList())
        val harness = createHarness(kv, store, portable, accountRepositories = directory)

        try {
            harness.adapter.addRepository("https://added.example")
            var presentWhenForgotten = false
            directory.onForgetAll = { presentWhenForgotten = portable.currentSnapshot.extensionRepositories.isNotEmpty() }
            harness.adapter.removeRepository("https://added.example", fromAccount = true)
            assertTrue(presentWhenForgotten, "the account's removal was written while the repository was still here")
            assertEquals(1, directory.batches.size, "every spelling in one step")
            assertTrue(portable.currentSnapshot.extensionRepositories.isEmpty())
        } finally {
            harness.client.close()
        }
    }

    @Test
    fun aStopRightAfterTheAccountRemovalLeavesTheRepositoryHereToBeRemovedAgain() = runTest {
        val kv = InMemoryPluginKeyValueStore()
        val store = KeyValueExtensionRepositoryStore(kv)
        val portable = ShinsouRepository()
        val directory = FakeDirectory(emptyList())
        val harness = createHarness(kv, store, portable, accountRepositories = directory)

        try {
            harness.adapter.addRepository("https://added.example")
            // The step that wrote the removal is the last one that ran: the local deletion never did.
            directory.onForgetAll = { directory.onForgetAll = null }
            val failing = object : dev.shinsou.kmp.contract.AccountRepositoryDirectory by directory {
                override suspend fun forgetAll(urls: Collection<String>, identity: String) {
                    directory.forgetAll(urls, identity)
                    throw IllegalStateException("the app stopped")
                }
            }
            val stopped = createHarness(kv, store, portable, accountRepositories = failing)
            try {
                assertFailsWith<IllegalStateException> { stopped.adapter.removeRepository("https://added.example", fromAccount = true) }
            } finally {
                stopped.client.close()
            }
            assertTrue(portable.currentSnapshot.extensionRepositories.isNotEmpty(), "still here, with its removal on the account wished for")
            harness.adapter.removeRepository("https://added.example", fromAccount = true)
            assertTrue(portable.currentSnapshot.extensionRepositories.isEmpty(), "pressing again completes it")
        } finally {
            harness.client.close()
        }
    }

    @Test
    fun removingFromTheAccountForgetsTheRepository() = runTest {
        val kv = InMemoryPluginKeyValueStore()
        val store = KeyValueExtensionRepositoryStore(kv)
        val portable = ShinsouRepository()
        val directory = FakeDirectory(emptyList())
        val harness = createHarness(kv, store, portable, accountRepositories = directory)

        try {
            harness.adapter.addRepository("https://added.example")
            harness.adapter.removeRepository("https://added.example", fromAccount = true)
            assertEquals(listOf("https://added.example"), directory.forgotten)
            assertTrue(portable.currentSnapshot.extensionRepositories.isEmpty())
        } finally {
            harness.client.close()
        }
    }

    @Test
    fun removingARepositoryDoesNotLetItsStaleUpdateBadgeComeBackOnTheNextRebuild() = runTest {
        val kv = InMemoryPluginKeyValueStore()
        val store = KeyValueExtensionRepositoryStore(kv)
        val packages = InMemoryPluginPackageStore()
        val hash = "a".repeat(64)
        packages.put(
            dev.shinsou.kmp.plugin.model.StoredPlugin(
                dev.shinsou.kmp.plugin.model.InstalledPluginMetadata(
                    dev.shinsou.kmp.plugin.model.PluginManifest(
                        id = "alive.pkg", name = "Alive", version = "0.9.0", versionCode = 0, lang = "all",
                        script = "alive.pkg.js", signature = hash,
                    ),
                    "https://one.example", hash,
                ),
                "var source = {};".encodeToByteArray(),
            ),
        )
        val harness = createHarness(
            kv, store, ShinsouRepository(), packageStore = packages,
            indexBody = { """[{"name":"Alive","pkg":"alive.pkg","apk":"alive.apk","lang":"all","code":1,"version":"1.0.0"}]""" },
        )

        try {
            harness.adapter.addRepository("https://one.example")
            assertTrue(harness.adapter.state.value.extensions.single { it.id == "alive.pkg" }.updateAvailable, "the fixture offers an update")

            harness.adapter.removeRepository("https://one.example")
            // A rebuild (no refresh: that would rebuild the repository descriptors) merges the
            // installed descriptors with the ones the removal left in the shared map.
            harness.adapter.setSourceEnabled(1L, true)
            val extension = harness.adapter.state.value.extensions.single { it.id == "alive.pkg" }
            assertTrue(extension.installed)
            assertFalse(extension.updateAvailable, "the removed repository's update is not offered any more")
        } finally {
            harness.client.close()
        }
    }

    @Test
    fun anUpperCaseSchemeOnTheAccountIsTheRepositoryKeptOrDismissedHere() = runTest {
        val kv = InMemoryPluginKeyValueStore()
        val store = KeyValueExtensionRepositoryStore(kv)
        val portable = ShinsouRepository()
        val directory = FakeDirectory(
            listOf(AccountRepository("HTTPS://one.example", "One"), AccountRepository("HTTPS://two.example", "Two")),
        )
        val harness = createHarness(kv, store, portable, accountRepositories = directory, suggestionScope = backgroundScope)

        try {
            runCurrent()
            assertEquals(2, harness.adapter.state.value.repositorySuggestions.size)
            harness.adapter.addRepository("https://one.example")
            harness.adapter.refresh()
            runCurrent()
            assertEquals(listOf("HTTPS://two.example"), harness.adapter.state.value.repositorySuggestions.map { it.url }, "kept here: not suggested")
            harness.adapter.removeRepository("https://one.example", fromAccount = false)
            harness.adapter.dismissRepositorySuggestion("https://two.example")
            harness.adapter.refresh()
            runCurrent()
            assertTrue(directory.forgotten.isEmpty(), "removed here only: ${directory.forgotten}")
            assertTrue(harness.adapter.state.value.repositorySuggestions.isEmpty(), "neither comes back as a suggestion")
        } finally {
            harness.client.close()
        }
    }

    @Test
    fun removingARestoredSpellingDismissesAndForgetsItsTrustKeyToo() = runTest {
        val kv = InMemoryPluginKeyValueStore()
        val store = KeyValueExtensionRepositoryStore(kv)
        val portable = ShinsouRepository()
        val directory = FakeDirectory(listOf(AccountRepository("https://one.example", "One")))
        val harness = createHarness(kv, store, portable, accountRepositories = directory, suggestionScope = backgroundScope)

        try {
            runCurrent()
            assertEquals(1, harness.adapter.state.value.repositorySuggestions.size)
            harness.adapter.addRepository("https://one.example")
            harness.adapter.removeRepository("HTTPS://one.example/", fromAccount = true)
            harness.adapter.refresh()
            runCurrent()
            assertTrue("https://one.example" in directory.forgotten, "the account's (lower-case) key is forgotten: ${directory.forgotten}")
            assertTrue(harness.adapter.state.value.repositorySuggestions.isEmpty(), "it does not come back as a suggestion")
        } finally {
            harness.client.close()
        }
    }

    @Test
    fun removingFromTheAccountForgetsTheSpellingTheAccountHoldsToo() = runTest {
        val kv = InMemoryPluginKeyValueStore()
        val store = KeyValueExtensionRepositoryStore(kv)
        val portable = ShinsouRepository()
        val directory = FakeDirectory(
            listOf(
                AccountRepository("https://one.example/index.json", "One"),
                AccountRepository("https://one.example/", "One"),
                AccountRepository("https://other.example", "Other"),
            ),
        )
        val harness = createHarness(kv, store, portable, accountRepositories = directory)

        try {
            harness.adapter.addRepository("https://one.example")
            harness.adapter.removeRepository("https://one.example", fromAccount = true)
            assertTrue("https://one.example/index.json" in directory.forgotten, "as written on the account: ${directory.forgotten}")
            assertTrue("https://one.example/" in directory.forgotten, "with its trailing slash: ${directory.forgotten}")
            assertTrue("https://one.example" in directory.forgotten, "normalized: ${directory.forgotten}")
            assertFalse(directory.forgotten.any { it.contains("other.example") }, "another repository is left alone")
        } finally {
            harness.client.close()
        }
    }

    @Test
    fun removingFromTheAccountForgetsTheLocalSpellingsTheListingDoesNotShow() = runTest {
        val kv = InMemoryPluginKeyValueStore()
        val store = KeyValueExtensionRepositoryStore(kv)
        store.put(ExtensionRepository("https://one.example/", "One"))
        // The account listing leaves out spellings an earlier version uploaded (an upper-case
        // scheme, "…/index.json"): the removal still tombstones them by their local spellings.
        val directory = FakeDirectory(emptyList())
        val harness = createHarness(kv, store, ShinsouRepository(), accountRepositories = directory)

        try {
            harness.adapter.removeRepository("HTTPS://one.example/index.json", fromAccount = true)
            assertTrue("HTTPS://one.example/index.json" in directory.forgotten, "as removed: ${directory.forgotten}")
            assertTrue("https://one.example/" in directory.forgotten, "as stored: ${directory.forgotten}")
            assertTrue("https://one.example" in directory.forgotten, "normalized: ${directory.forgotten}")
        } finally {
            harness.client.close()
        }
    }

    @Test
    fun oneFailingRepositoryDoesNotHideTheOthersAndShowsItsOwnError() = runTest {
        val kv = InMemoryPluginKeyValueStore()
        val store = KeyValueExtensionRepositoryStore(kv)
        store.put(ExtensionRepository("https://dead.example", "Dead"))
        store.put(ExtensionRepository("https://alive.example", "Alive"))
        var deadHealthy = false
        val harness = createHarness(kv, store, ShinsouRepository(), indexBody = { host ->
            if (host == "alive.example" || deadHealthy) LEGACY_INDEX else null
        })
        try {
            harness.adapter.refresh()
            val state = harness.adapter.state.value
            assertEquals(listOf("alive.pkg"), state.extensions.map { it.id })
            assertEquals(null, state.errorMessage)
            val byUrl = state.repositories.associateBy { it.url }
            assertEquals(null, byUrl.getValue("https://alive.example").refreshError)
            assertTrue(byUrl.getValue("https://dead.example").refreshError != null)

            // Later success clears the error, on the same adapter.
            deadHealthy = true
            harness.adapter.refresh()
            assertTrue(harness.adapter.state.value.repositories.all { it.refreshError == null })
        } finally { harness.client.close() }
    }

    @Test
    fun aStalledRepositoryListedFirstTimesOutAloneAndTheOthersPublish() = runTest {
        assertStalledRepositoryIsIsolated(listOf("slow", "a", "b"))
    }

    @Test
    fun aStalledRepositoryListedLastTimesOutAloneAndTheOthersPublish() = runTest {
        assertStalledRepositoryIsIsolated(listOf("a", "b", "slow"))
    }

    private suspend fun TestScope.assertStalledRepositoryIsIsolated(order: List<String>) {
        val kv = InMemoryPluginKeyValueStore()
        val store = KeyValueExtensionRepositoryStore(kv)
        order.forEach { store.put(ExtensionRepository("https://$it.example", it)) }
        val harness = createHarness(
            kv, store, ShinsouRepository(),
            defaultDispatcher = StandardTestDispatcher(testScheduler),
            hangingHosts = setOf("slow.example"),
            indexBody = { host -> legacyIndex("${host.substringBefore('.')}.pkg") },
        )
        try {
            harness.adapter.refresh()
            val state = harness.adapter.state.value
            // The healthy repositories are visible although the stalled one never answered.
            assertEquals(listOf("a.pkg", "b.pkg"), state.extensions.map { it.id }.sorted())
            val byUrl = state.repositories.associateBy { it.url }
            assertEquals(null, byUrl.getValue("https://a.example").refreshError)
            assertEquals(null, byUrl.getValue("https://b.example").refreshError)
            assertTrue(byUrl.getValue("https://slow.example").refreshError.orEmpty().contains("did not respond"))
            // Concurrent: the deadline is paid once, not once per repository.
            assertTrue(testScheduler.currentTime in 8_000L..8_100L, "virtual time ${testScheduler.currentTime}")
        } finally { harness.client.close() }
    }

    @Test
    fun externalCancellationOfARefreshPropagatesInsteadOfBecomingARepositoryError() = runTest {
        val kv = InMemoryPluginKeyValueStore()
        val store = KeyValueExtensionRepositoryStore(kv)
        store.put(ExtensionRepository("https://slow.example", "slow"))
        store.put(ExtensionRepository("https://a.example", "a"))
        val harness = createHarness(
            kv, store, ShinsouRepository(),
            defaultDispatcher = StandardTestDispatcher(testScheduler),
            hangingHosts = setOf("slow.example"),
            indexBody = { host -> legacyIndex("${host.substringBefore('.')}.pkg") },
        )
        try {
            val job = launch { harness.adapter.refresh() }
            testScheduler.advanceTimeBy(1_000L)
            runCurrent()
            assertTrue(job.isActive)
            job.cancelAndJoin()
            assertTrue(job.isCancelled)
            assertTrue(harness.adapter.state.value.repositories.none { it.refreshError.orEmpty().contains("did not respond") })
        } finally { harness.client.close() }
    }

    @Test
    fun selectingOneRepositoryStillSyncsEveryConfiguredRepositorysPublisherDocuments() = runTest {
        val kv = InMemoryPluginKeyValueStore()
        val store = KeyValueExtensionRepositoryStore(kv)
        val state = KeyValueRepositorySecurityStateStore(kv)
        val publishers = PublisherTrustStore(kv, state)
        val revocations = PublisherRevocationStore(kv, publishers, state)
        val blocklist = LocalPluginBlocklist(kv)
        SodiumPrimitives.initialize()
        val key = SodiumPrimitives.generateEd25519KeyPair()
        publishers.trustRepository("https://a.example", publisherRoot(key))
        store.put(ExtensionRepository("https://a.example", "A"))
        store.put(ExtensionRepository("https://b.example", "B"))
        store.select("https://b.example")
        val requested = mutableListOf<String>()
        val http = HttpClient(
            MockEngine { request ->
                requested += request.url.toString()
                if (request.url.encodedPath.endsWith("/index.json") || request.url.encodedPath.endsWith("/index.min.json")) {
                    respond(legacyIndex("b.pkg"), HttpStatusCode.OK)
                } else respond("not found", HttpStatusCode.NotFound)
            },
        )
        val repositoryClient = ExtensionRepositoryClient(
            http,
            cacheToken = { 1L },
            repositoryTrustPolicy = PublisherRepositoryTrustPolicy(
                publishers, blocklist, RepositoryTrustPolicies.UNSIGNED_DEVELOPER_COMPATIBILITY,
            ),
            repositorySecurityState = state,
            repositoryHostResolver = PluginHostResolver { listOf("93.184.216.34") },
            repositoryTransport = object : PluginHttpTransport {
                override suspend fun execute(request: PluginHttpRequest): PluginHttpResponse = error("resolved transport only")
                override suspend fun executeResolved(request: PluginHttpRequest, resolution: PluginHostResolution): PluginHttpResponse {
                    requested += request.url
                    // A's documents fail: that must neither surface as an error nor fail B's refresh.
                    error("A is unreachable")
                }
            },
        )
        val storage = KeyValuePluginStorage(kv)
        val trustStore = KeyValuePluginTrustStore(kv)
        val manager = PluginManager(
            repositoryClient = repositoryClient,
            packageStore = KeyValuePluginPackageStore(kv),
            verifier = PluginVerifier(trustStore),
            runtimeFactory = NoopScriptPluginRuntimeFactory,
            environment = ScriptPluginEnvironment(
                network = PluginNetworkClient(
                    transport = PluginHttpTransport { PluginHttpResponse(200, ByteArray(0), emptyMap()) },
                    storage = storage,
                ),
                storage = storage,
            ),
            executionTierGate = null,
        )
        val adapter = PluginBrowseAdapter(
            manager = manager,
            repositoryClient = repositoryClient,
            repositoryStore = store,
            pluginStorage = storage,
            keyValueStore = kv,
            trustStore = trustStore,
            packageSecurity = PluginPackageSecurity(publishers, revocations, blocklist, repositoryClient),
        )
        try {
            adapter.refresh()
            assertTrue(
                requested.any { it.startsWith("https://a.example/") && PublisherTrustStore.ROTATION_DOCUMENT_ID in it },
                "A's rotation document was requested: $requested",
            )
            assertEquals(listOf("b.pkg"), adapter.state.value.extensions.map { it.id })
            assertEquals(null, adapter.state.value.repositories.single { it.url == "https://a.example" }.refreshError)
            assertEquals(null, adapter.state.value.errorMessage)
        } finally { http.close() }
    }

    @Test
    fun withoutABackgroundScopeAStoredWithdrawalIsShownEvenWhenTheRestOfTheSyncFails() = runTest {
        val kv = InMemoryPluginKeyValueStore()
        val store = KeyValueExtensionRepositoryStore(kv)
        val state = KeyValueRepositorySecurityStateStore(kv)
        val publishers = PublisherTrustStore(kv, state)
        val revocations = PublisherRevocationStore(kv, publishers, state)
        val blocklist = LocalPluginBlocklist(kv)
        SodiumPrimitives.initialize()
        val key = SodiumPrimitives.generateEd25519KeyPair()
        val publisher = publishers.trustRepository("https://b.example", publisherRoot(key)).publisherId
        store.put(ExtensionRepository("https://a.example", "A"))
        store.put(ExtensionRepository("https://b.example", "B"))
        store.select("https://a.example")
        val artifact = "a".repeat(64)
        val withdrawals = signedRevocations(key, "https://b.example", publisher, listOf(artifact), expiresAt = 9_999_999_999L).toString()
        // The snapshot's repository suggestions are re-read on every rebuild when nothing watches the
        // account: a change made while the sync runs only shows up if the snapshot is rebuilt afterwards.
        val directory = FakeDirectory(emptyList())
        val requested = mutableListOf<String>()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val http = HttpClient(MockEngine(MockEngineConfig().apply {
            this.dispatcher = dispatcher
            addHandler { request ->
                if (request.url.encodedPath.endsWith("/index.json") || request.url.encodedPath.endsWith("/index.min.json")) {
                    respond(legacyIndex("a.pkg"), HttpStatusCode.OK)
                } else respond("not found", HttpStatusCode.NotFound)
            }
        }))
        val repositoryClient = ExtensionRepositoryClient(
            http,
            cacheToken = { 1L },
            repositoryTrustPolicy = PublisherRepositoryTrustPolicy(
                publishers, blocklist, RepositoryTrustPolicies.UNSIGNED_DEVELOPER_COMPATIBILITY,
            ),
            repositorySecurityState = state,
            repositoryHostResolver = PluginHostResolver { listOf("93.184.216.34") },
            repositoryTransport = object : PluginHttpTransport {
                override suspend fun execute(request: PluginHttpRequest): PluginHttpResponse = error("resolved transport only")
                override suspend fun executeResolved(request: PluginHttpRequest, resolution: PluginHostResolution): PluginHttpResponse {
                    requested += request.url
                    return when {
                        // The rotation never arrives: the sync of B will fail after its withdrawals.
                        PublisherTrustStore.ROTATION_DOCUMENT_ID in request.url -> awaitCancellation()
                        PublisherRevocationStore.REVOCATIONS_DOCUMENT_ID in request.url -> {
                            directory.flow.value = listOf(AccountRepository("https://new.example", "New"))
                            PluginHttpResponse(200, withdrawals.encodeToByteArray())
                        }
                        else -> PluginHttpResponse(404, ByteArray(0))
                    }
                }
            },
        )
        val storage = KeyValuePluginStorage(kv)
        val trustStore = KeyValuePluginTrustStore(kv)
        val manager = PluginManager(
            repositoryClient = repositoryClient,
            packageStore = KeyValuePluginPackageStore(kv),
            verifier = PluginVerifier(trustStore),
            runtimeFactory = NoopScriptPluginRuntimeFactory,
            environment = ScriptPluginEnvironment(
                network = PluginNetworkClient(
                    transport = PluginHttpTransport { PluginHttpResponse(200, ByteArray(0), emptyMap()) },
                    storage = storage,
                ),
                storage = storage,
            ),
            executionTierGate = null,
        )
        // No suggestionScope: no background scope, so the sync of B runs inline inside the refresh.
        val adapter = PluginBrowseAdapter(
            manager = manager,
            repositoryClient = repositoryClient,
            repositoryStore = store,
            pluginStorage = storage,
            keyValueStore = kv,
            trustStore = trustStore,
            packageSecurity = PluginPackageSecurity(publishers, revocations, blocklist, repositoryClient),
            accountRepositories = directory,
            defaultDispatcher = dispatcher,
        )
        try {
            adapter.refresh()
            assertTrue(requested.any { it.startsWith("https://b.example/") && PublisherTrustStore.ROTATION_DOCUMENT_ID in it }, "$requested")
            assertTrue(requested.none { PublisherTrustStore.KEY_REVOKED_DOCUMENT_ID in it }, "$requested")
            // The withdrawal was stored although the sync of B then failed ...
            assertTrue(artifact in revocations.revocations(publisher).toString(), "withdrawal stored")
            // ... and the snapshot was rebuilt after it, not left as it was before the sync.
            assertEquals(listOf("https://new.example"), adapter.state.value.repositorySuggestions.map { it.url })
            assertEquals(null, adapter.state.value.errorMessage)
        } finally { http.close() }
    }

    @Test
    fun anIndexThatParsesButCannotBeListedFailsOnlyItsOwnRepository() = runTest {
        val kv = InMemoryPluginKeyValueStore()
        val store = KeyValueExtensionRepositoryStore(kv)
        store.put(ExtensionRepository("https://bad-icon.example", "Bad icon"))
        store.put(ExtensionRepository("https://alive.example", "Alive"))
        val harness = createHarness(kv, store, ShinsouRepository(), indexBody = { host ->
            if (host == "alive.example") LEGACY_INDEX
            // A string the index check accepts, but an asset path the client refuses to resolve.
            else """[{"id":"bad.pkg","name":"Bad","version":"1.0.0","versionCode":1,"lang":"all",
                "scriptUrl":"plugins/bad.pkg.js","iconUrl":"../escape.png",
                "sources":[{"name":"Bad","lang":"all","id":77}]}]"""
        })
        try {
            harness.adapter.refresh()
            val state = harness.adapter.state.value
            assertEquals(listOf("alive.pkg"), state.extensions.map { it.id })
            assertEquals(null, state.errorMessage)
            val byUrl = state.repositories.associateBy { it.url }
            assertEquals(null, byUrl.getValue("https://alive.example").refreshError)
            assertTrue(byUrl.getValue("https://bad-icon.example").refreshError != null)
        } finally { harness.client.close() }
    }

    @Test
    fun aStalledPublisherDocumentDoesNotSkipTheOnesAfterItNorDelayTheSelectedIndex() = runTest {
        val kv = InMemoryPluginKeyValueStore()
        val store = KeyValueExtensionRepositoryStore(kv)
        val state = KeyValueRepositorySecurityStateStore(kv)
        val publishers = PublisherTrustStore(kv, state)
        val revocations = PublisherRevocationStore(kv, publishers, state)
        val blocklist = LocalPluginBlocklist(kv)
        SodiumPrimitives.initialize()
        // Five trusted, not selected repositories whose rotation documents never answer.
        val others = (1..5).map { "https://other$it.example" }
        others.forEach { url ->
            publishers.trustRepository(url, publisherRoot(SodiumPrimitives.generateEd25519KeyPair()))
            store.put(ExtensionRepository(url, url))
        }
        store.put(ExtensionRepository("https://b.example", "B"))
        store.select("https://b.example")
        val requested = mutableListOf<String>()
        var indexAt = -1L
        val dispatcher = StandardTestDispatcher(testScheduler)
        val http = HttpClient(
            MockEngine(MockEngineConfig().apply {
                this.dispatcher = dispatcher
                addHandler { request ->
                    if (request.url.encodedPath.endsWith("/index.json") || request.url.encodedPath.endsWith("/index.min.json")) {
                        indexAt = testScheduler.currentTime
                        respond(legacyIndex("b.pkg"), HttpStatusCode.OK)
                    } else respond("not found", HttpStatusCode.NotFound)
                }
            }),
        )
        val repositoryClient = ExtensionRepositoryClient(
            http,
            cacheToken = { 1L },
            repositoryTrustPolicy = PublisherRepositoryTrustPolicy(
                publishers, blocklist, RepositoryTrustPolicies.UNSIGNED_DEVELOPER_COMPATIBILITY,
            ),
            repositorySecurityState = state,
            repositoryHostResolver = PluginHostResolver { listOf("93.184.216.34") },
            repositoryTransport = object : PluginHttpTransport {
                override suspend fun execute(request: PluginHttpRequest): PluginHttpResponse = error("resolved transport only")
                override suspend fun executeResolved(request: PluginHttpRequest, resolution: PluginHostResolution): PluginHttpResponse {
                    requested += request.url
                    if (PublisherTrustStore.ROTATION_DOCUMENT_ID in request.url) awaitCancellation()
                    return PluginHttpResponse(404, ByteArray(0), emptyMap())
                }
            },
        )
        val storage = KeyValuePluginStorage(kv)
        val trustStore = KeyValuePluginTrustStore(kv)
        val manager = PluginManager(
            repositoryClient = repositoryClient,
            packageStore = KeyValuePluginPackageStore(kv),
            verifier = PluginVerifier(trustStore),
            runtimeFactory = NoopScriptPluginRuntimeFactory,
            environment = ScriptPluginEnvironment(
                network = PluginNetworkClient(
                    transport = PluginHttpTransport { PluginHttpResponse(200, ByteArray(0), emptyMap()) },
                    storage = storage,
                ),
                storage = storage,
            ),
            executionTierGate = null,
        )
        val adapter = PluginBrowseAdapter(
            manager = manager,
            repositoryClient = repositoryClient,
            repositoryStore = store,
            pluginStorage = storage,
            keyValueStore = kv,
            trustStore = trustStore,
            packageSecurity = PluginPackageSecurity(publishers, revocations, blocklist, repositoryClient),
            suggestionScope = backgroundScope,
            defaultDispatcher = dispatcher,
        )
        try {
            adapter.refresh()
            // The selected repository is fetched at once, and the refresh returns (releasing the
            // browse lock) without waiting for the others' stalled documents.
            assertEquals(0L, indexAt)
            assertEquals(0L, testScheduler.currentTime)
            assertEquals(listOf("b.pkg"), adapter.state.value.extensions.map { it.id })
            adapter.awaitPublisherDocumentSync()
            // Each stalled rotation times out alone; the withdrawals after it are still asked for, the
            // key revocation is not (it might be the old key's, verifiable only after the rotation).
            others.forEach { url ->
                assertTrue(
                    requested.any { it.startsWith("$url/") && PublisherRevocationStore.REVOCATIONS_DOCUMENT_ID in it },
                    "$url withdrawals were requested: $requested",
                )
                assertTrue(
                    requested.none { it.startsWith("$url/") && PublisherTrustStore.KEY_REVOKED_DOCUMENT_ID in it },
                    "$url key revocation was skipped: $requested",
                )
            }
            // Repositories that were not refreshed get no error row from their documents.
            assertTrue(adapter.state.value.repositories.all { it.refreshError == null })
        } finally { http.close() }
    }

    @Test
    fun aSelectedRepositoryWhoseRotationDoesNotArriveIsNotAdmittedThisTime() = runTest {
        val kv = InMemoryPluginKeyValueStore()
        val store = KeyValueExtensionRepositoryStore(kv)
        val state = KeyValueRepositorySecurityStateStore(kv)
        val publishers = PublisherTrustStore(kv, state)
        val revocations = PublisherRevocationStore(kv, publishers, state)
        val blocklist = LocalPluginBlocklist(kv)
        SodiumPrimitives.initialize()
        publishers.trustRepository("https://a.example", publisherRoot(SodiumPrimitives.generateEd25519KeyPair()))
        store.put(ExtensionRepository("https://a.example", "A"))
        store.select("https://a.example")
        val requested = mutableListOf<String>()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val http = HttpClient(MockEngine(MockEngineConfig().apply {
            this.dispatcher = dispatcher
            addHandler { request -> requested += request.url.toString(); respond("not found", HttpStatusCode.NotFound) }
        }))
        val repositoryClient = ExtensionRepositoryClient(
            http,
            cacheToken = { 1L },
            repositoryTrustPolicy = PublisherRepositoryTrustPolicy(
                publishers, blocklist, RepositoryTrustPolicies.UNSIGNED_DEVELOPER_COMPATIBILITY,
            ),
            repositorySecurityState = state,
            repositoryHostResolver = PluginHostResolver { listOf("93.184.216.34") },
            repositoryTransport = object : PluginHttpTransport {
                override suspend fun execute(request: PluginHttpRequest): PluginHttpResponse = error("resolved transport only")
                override suspend fun executeResolved(request: PluginHttpRequest, resolution: PluginHostResolution): PluginHttpResponse {
                    requested += request.url
                    if (PublisherTrustStore.ROTATION_DOCUMENT_ID in request.url) awaitCancellation()
                    return PluginHttpResponse(404, ByteArray(0), emptyMap())
                }
            },
        )
        val storage = KeyValuePluginStorage(kv)
        val trustStore = KeyValuePluginTrustStore(kv)
        val manager = PluginManager(
            repositoryClient = repositoryClient,
            packageStore = KeyValuePluginPackageStore(kv),
            verifier = PluginVerifier(trustStore),
            runtimeFactory = NoopScriptPluginRuntimeFactory,
            environment = ScriptPluginEnvironment(
                network = PluginNetworkClient(
                    transport = PluginHttpTransport { PluginHttpResponse(200, ByteArray(0), emptyMap()) },
                    storage = storage,
                ),
                storage = storage,
            ),
            executionTierGate = null,
        )
        val adapter = PluginBrowseAdapter(
            manager = manager,
            repositoryClient = repositoryClient,
            repositoryStore = store,
            pluginStorage = storage,
            keyValueStore = kv,
            trustStore = trustStore,
            packageSecurity = PluginPackageSecurity(publishers, revocations, blocklist, repositoryClient),
            defaultDispatcher = dispatcher,
        )
        try {
            assertTrue(runCatching { adapter.refresh() }.isFailure)
            // No index is fetched under a key that may already be replaced.
            assertTrue(requested.none { it.contains("index") }, "$requested")
            val error = adapter.state.value.repositories.single().refreshError.orEmpty()
            assertTrue(error.contains("did not respond") && error.contains(PublisherTrustStore.ROTATION_DOCUMENT_ID), error)
        } finally { http.close() }
    }

    @Test
    fun refreshingAnotherRepositoryKeepsThePublisherTrustPromptOfTheFirst() = runTest {
        val kv = InMemoryPluginKeyValueStore()
        val store = KeyValueExtensionRepositoryStore(kv)
        store.put(ExtensionRepository("https://a.example", "A"))
        store.put(ExtensionRepository("https://b.example", "B"))
        // A now publishes under a publisher this device has not trusted yet.
        val trustPolicy = RepositoryTrustPolicy { url ->
            if (url.contains("a.example")) throw RepositoryTrustException.UntrustedRepository(url)
            RepositoryTrustDecision.UnsignedDeveloperCompatibility
        }
        val harness = createHarness(kv, store, ShinsouRepository(), indexBody = { LEGACY_INDEX }, trustPolicy = trustPolicy)
        try {
            harness.adapter.refresh()
            assertTrue(harness.adapter.state.value.repositories.single { it.url == "https://a.example" }.needsPublisherTrust)
            store.select("https://b.example")
            harness.adapter.refresh()
            val byUrl = harness.adapter.state.value.repositories.associateBy { it.url }
            assertTrue(byUrl.getValue("https://a.example").needsPublisherTrust)
            assertEquals(false, byUrl.getValue("https://b.example").needsPublisherTrust)
        } finally { harness.client.close() }
    }

    @Test
    fun aRemovedRepositoryDoesNotBringItsOldErrorBackWhenAddedAgain() = runTest {
        val kv = InMemoryPluginKeyValueStore()
        val store = KeyValueExtensionRepositoryStore(kv)
        store.put(ExtensionRepository("https://dead.example", "Dead"))
        store.put(ExtensionRepository("https://alive.example", "Alive"))
        val harness = createHarness(kv, store, ShinsouRepository(), indexBody = { host ->
            if (host == "alive.example") LEGACY_INDEX else null
        })
        try {
            harness.adapter.refresh()
            assertTrue(
                harness.adapter.state.value.repositories.single { it.url == "https://dead.example" }.refreshError != null,
            )
            harness.adapter.removeRepository("https://dead.example")
            assertTrue(harness.adapter.state.value.repositories.none { it.url == "https://dead.example" })
            harness.adapter.addRepository("https://dead.example")
            val readded = harness.adapter.state.value.repositories.singleOrNull { it.url == "https://dead.example" }
            assertEquals(null, readded?.refreshError)
        } finally { harness.client.close() }
    }

    @Test
    fun aSingleSelectedFailingRepositoryStillReportsItsError() = runTest {
        val kv = InMemoryPluginKeyValueStore()
        val store = KeyValueExtensionRepositoryStore(kv)
        store.put(ExtensionRepository("https://dead.example", "Dead"))
        val harness = createHarness(kv, store, ShinsouRepository(), indexBody = { null })
        try {
            assertTrue(runCatching { harness.adapter.refresh() }.isFailure)
            assertTrue(harness.adapter.state.value.errorMessage != null)
        } finally { harness.client.close() }
    }

    @Test
    fun installedPackagesAreListedOnColdStartEvenWhenEveryRepositoryFails() = runTest {
        val kv = InMemoryPluginKeyValueStore()
        val store = KeyValueExtensionRepositoryStore(kv)
        store.put(ExtensionRepository("https://dead.example", "Dead"))
        store.put(ExtensionRepository("https://dead2.example", "Dead 2"))
        val packages = InMemoryPluginPackageStore()
        val bytes = "// script".encodeToByteArray()
        val manifest = PluginManifest(
            id = "local.pkg", name = "Local", version = "1.0.0", versionCode = 1, lang = "all",
            script = "local.js", signature = "sig",
            sources = listOf(SourceIndexEntry("Local", "all", 5L, "https://local.example")),
        )
        packages.put(StoredPlugin(InstalledPluginMetadata(manifest, "https://dead.example", "hash", legacyTrustOnInstall = true), bytes))
        val harness = createHarness(kv, store, ShinsouRepository(), packageStore = packages, indexBody = { null })
        try {
            runCatching { harness.adapter.refresh() }
            val row = harness.adapter.state.value.extensions.single { it.id == "local.pkg" }
            assertTrue(row.installed)
            assertEquals("https://dead.example", row.repositoryId)
            assertTrue(harness.adapter.state.value.repositories.all { it.refreshError != null })
        } finally { harness.client.close() }
    }

    @Test
    fun formerBundledSeedIsRemovedOnceAndTheFlagIsWritten() = runTest {
        val kv = InMemoryPluginKeyValueStore()
        val store = KeyValueExtensionRepositoryStore(kv)
        val portable = ShinsouRepository()
        val seed = "https://raw.githubusercontent.com/aluo96078/shinsou_plugin/master"
        val userAdded = "https://raw.githubusercontent.com/aluo96078/shinsou_plugin/refs/heads/master"
        portable.replaceSnapshot(
            portable.currentSnapshot.copy(
                extensionRepositories = listOf(ExtensionRepo(seed, "Seed"), ExtensionRepo(userAdded, "Mine")),
            ),
        )
        kv.putString("plugin.repositories.portable-migration.v1", "true")
        val harness = createHarness(kv, store, portable, indexBody = { LEGACY_INDEX })
        try {
            harness.adapter.refresh()
            assertEquals(listOf(userAdded), portable.currentSnapshot.extensionRepositories.map { it.baseUrl })
            assertEquals("true", kv.getString("plugin.repositories.remove-bundled-seed.v1"))

            // Re-adding the same URL on purpose survives later refreshes: the cleanup is one-time.
            harness.adapter.addRepository(seed)
            harness.adapter.refresh()
            assertTrue(portable.currentSnapshot.extensionRepositories.any { it.baseUrl == seed })
        } finally { harness.client.close() }
    }

    @Test
    fun aMigrationToADisabledSourceIsRefusedBeforeTheHandlerRuns() = runTest {
        val kv = InMemoryPluginKeyValueStore()
        val store = KeyValueExtensionRepositoryStore(kv)
        var handlerCalls = 0
        val harness = createHarness(kv, store, ShinsouRepository(), migrationHandler = { _, _, _ -> handlerCalls++ })
        try {
            val target = BrowseManga(sourceId = 42L, url = "/t", title = "T")
            kv.putString("source.42.enabled", "false")
            assertFailsWith<IllegalStateException> { harness.adapter.migrateManga(1L, target) }
            assertEquals(0, handlerCalls, "nothing is migrated to a disabled source")

            // The exact v2 source is judged by its own key.
            val sourceKey = SourceKey(2, "all.pkg~0123456789abcdef", "42")
            val v2Target = BrowseManga(sourceId = 1L, url = "/t", title = "T", sourceKey = sourceKey, remotePublicationId = "r")
            kv.putString("source.v2.${Sha256.hex(sourceKey.canonicalId.encodeToByteArray())}.enabled", "false")
            assertFailsWith<IllegalStateException> { harness.adapter.migrateManga(1L, v2Target) }

            // Enabled again: the migration goes through.
            kv.putString("source.42.enabled", "true")
            harness.adapter.migrateManga(1L, target)
            assertEquals(1, handlerCalls)
        } finally { harness.client.close() }
    }

    @Test
    fun aSourceDisabledWhileTheMigrationRunsStopsItBeforeTheLibraryIsWritten() = runTest {
        val kv = InMemoryPluginKeyValueStore()
        val store = KeyValueExtensionRepositoryStore(kv)
        var written = false
        val harness = createHarness(kv, store, ShinsouRepository(), migrationHandler = { _, _, guardCommit ->
            // The user disables the target while the title is being matched.
            kv.putString("source.42.enabled", "false")
            guardCommit { written = true }
        })
        try {
            val target = BrowseManga(sourceId = 42L, url = "/t", title = "T")
            assertFailsWith<IllegalStateException> { harness.adapter.migrateManga(1L, target) }
            assertFalse(written, "the write inside the guard never ran")
        } finally { harness.client.close() }
    }

    @Test
    fun aDisableCompletingWhileTheMigrationWaitsToCommitWritesNothing() = runTest {
        val kv = InMemoryPluginKeyValueStore()
        val store = KeyValueExtensionRepositoryStore(kv)
        val atCommit = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var written = false
        val harness = createHarness(kv, store, ShinsouRepository(), migrationHandler = { _, _, guardCommit ->
            atCommit.complete(Unit)
            release.await() // between the target reads and the commit
            guardCommit { written = true }
        })
        try {
            val target = BrowseManga(sourceId = 42L, url = "/t", title = "T")
            val migration = async { runCatching { harness.adapter.migrateManga(1L, target) } }
            atCommit.await()
            // The disable goes through while the migration has not reached its commit yet.
            kv.putString(
                "source.42.enabled",
                "false",
            )
            release.complete(Unit)
            assertTrue(migration.await().exceptionOrNull() is IllegalStateException)
            assertFalse(written, "nothing is written once the disable finished")
        } finally { harness.client.close() }
    }

    @Test
    fun aDisableArrivingDuringTheCommitWaitsForIt() = runTest(UnconfinedTestDispatcher()) {
        val kv = InMemoryPluginKeyValueStore()
        val store = KeyValueExtensionRepositoryStore(kv)
        val inCommit = CompletableDeferred<Unit>()
        val finishCommit = CompletableDeferred<Unit>()
        var committed = false
        val harness = createHarness(kv, store, ShinsouRepository(), migrationHandler = { _, _, guardCommit ->
            guardCommit {
                inCommit.complete(Unit)
                finishCommit.await()
                committed = true
            }
        })
        try {
            val target = BrowseManga(sourceId = 42L, url = "/t", title = "T")
            val migration = launch { harness.adapter.migrateManga(1L, target) }
            inCommit.await()
            val disable = launch { runCatching { harness.adapter.setSourceEnabled(42L, false) } }
            runCurrent()
            assertTrue(disable.isActive, "the flag write waits for the commit")
            assertFalse(kv.getString("source.42.enabled") == "false")
            finishCommit.complete(Unit)
            migration.join()
            disable.join()
            assertTrue(committed)
        } finally { harness.client.close() }
    }

    private fun createHarness(
        kv: KeyValueStore,
        store: ExtensionRepositoryStore,
        portable: ShinsouRepository,
        indexRequestStarted: CompletableDeferred<Unit>? = null,
        indexResponseGate: CompletableDeferred<Unit>? = null,
        onIndexRequest: () -> Unit = {},
        accountRepositories: AccountRepositoryDirectory? = null,
        suggestionScope: CoroutineScope? = null,
        packageStore: PluginPackageStore? = null,
        /** Index body per host; null answers 404. */
        indexBody: ((String) -> String?)? = null,
        /** Hosts whose index request never answers. */
        hangingHosts: Set<String> = emptySet(),
        /** Runs the browse code (and its deadlines) and the mock network on this dispatcher; null for the real ones. */
        defaultDispatcher: CoroutineDispatcher? = null,
        trustPolicy: RepositoryTrustPolicy = RepositoryTrustPolicies.UNSIGNED_DEVELOPER_COMPATIBILITY,
        migrationHandler: PluginMigrationHandler = PluginMigrationHandler.None,
        migrationProvider: PluginMigrationProvider = PluginMigrationProvider.None,
    ): Harness {
        val client = HttpClient(
            MockEngine(MockEngineConfig().apply {
                defaultDispatcher?.let { dispatcher = it }
                addHandler { request ->
                when {
                    request.url.encodedPath.endsWith("/repo.json") -> respond(
                        content = """{"meta":{"name":"${request.url.host} repository","website":"https://${request.url.host}/site"}}""",
                        status = HttpStatusCode.OK,
                    )

                    request.url.encodedPath.endsWith("/index.json") || request.url.encodedPath.endsWith("/index.min.json") -> {
                        onIndexRequest()
                        indexRequestStarted?.complete(Unit)
                        indexResponseGate?.await()
                        if (request.url.host in hangingHosts) awaitCancellation()
                        if (indexBody == null) respond("[]", HttpStatusCode.OK)
                        else indexBody(request.url.host)?.let { respond(it, HttpStatusCode.OK) }
                            ?: respond("not found", HttpStatusCode.NotFound)
                    }
                    else -> respond("not found", HttpStatusCode.NotFound)
                }
                }
            }),
        )
        val repositoryClient = ExtensionRepositoryClient(
            client,
            cacheToken = { 1L },
            repositoryTrustPolicy = trustPolicy,
        )
        val storage = KeyValuePluginStorage(kv)
        val trustStore = KeyValuePluginTrustStore(kv)
        val manager = PluginManager(
            repositoryClient = repositoryClient,
            packageStore = packageStore ?: KeyValuePluginPackageStore(kv),
            verifier = PluginVerifier(trustStore),
            runtimeFactory = NoopScriptPluginRuntimeFactory,
            environment = ScriptPluginEnvironment(
                network = PluginNetworkClient(
                    transport = PluginHttpTransport { PluginHttpResponse(200, ByteArray(0), emptyMap()) },
                    storage = storage,
                ),
                storage = storage,
            ),
            executionTierGate = null,
        )
        return Harness(
            client = client,
            adapter = PluginBrowseAdapter(
                manager = manager,
                repositoryClient = repositoryClient,
                repositoryStore = store,
                pluginStorage = storage,
                keyValueStore = kv,
                trustStore = trustStore,
                portableRepository = portable,
                migrationHandler = migrationHandler,
                migrationProvider = migrationProvider,
                accountRepositories = accountRepositories,
                suggestionScope = suggestionScope,
                packageSecurity = null,
                defaultDispatcher = defaultDispatcher ?: Dispatchers.Default,
            ),
        )
    }

    private companion object {
        fun legacyIndex(pkg: String) =
            """[{"name":"$pkg","pkg":"$pkg","apk":"$pkg.apk","lang":"all","code":1,"version":"1.0.0"}]"""

        const val LEGACY_INDEX =
            """[{"name":"Alive","pkg":"alive.pkg","apk":"alive.apk","lang":"all","code":1,"version":"1.0.0"}]"""
    }

    private class FakeDirectory(initial: List<AccountRepository>) : AccountRepositoryDirectory {
        val flow = MutableStateFlow(initial)
        val forgotten = mutableListOf<String>()
        override val repositories: StateFlow<List<AccountRepository>> = flow

        override suspend fun forget(url: String) {
            forgotten += url
        }

        /** What [forgetAll] was asked, one entry per call: the removal from the account is one step. */
        val batches = mutableListOf<List<String>>()
        var onForgetAll: (() -> Unit)? = null

        override suspend fun forgetAll(urls: Collection<String>, identity: String) {
            onForgetAll?.invoke()
            fun norm(u: String) = u.trim().substringBefore('?').trimEnd('/').removeSuffix("/index.json").trimEnd('/').lowercase()
            val all = (urls + repositories.value.map { it.url }.filter { norm(it) == norm(identity) }).distinct()
            batches += all
            forgotten += all
        }
    }

    private data class Harness(
        val client: HttpClient,
        val adapter: PluginBrowseAdapter,
    )
}
