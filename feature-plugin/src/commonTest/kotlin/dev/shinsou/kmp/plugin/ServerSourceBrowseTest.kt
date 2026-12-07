@file:OptIn(ExtensionImplementationApi::class)

package dev.shinsou.kmp.plugin

import dev.shinsou.kmp.crypto.Sha256
import dev.shinsou.kmp.domain.model.SourceKey
import dev.shinsou.kmp.plugin.browse.PluginBrowseAdapter
import dev.shinsou.kmp.plugin.manager.PluginExecutionAdmissionMode
import dev.shinsou.kmp.plugin.manager.PluginManager
import dev.shinsou.kmp.plugin.model.ExtensionRepository
import dev.shinsou.kmp.plugin.model.InstalledPluginMetadata
import dev.shinsou.kmp.plugin.model.LegacyExtensionIndexEntry
import dev.shinsou.kmp.plugin.model.PluginManifest
import dev.shinsou.kmp.plugin.model.PluginRuntimePermission
import dev.shinsou.kmp.plugin.model.SourceIndexEntry
import dev.shinsou.kmp.plugin.model.StoredPlugin
import dev.shinsou.kmp.plugin.network.ConfiguredPluginProxyResolver
import dev.shinsou.kmp.plugin.network.PluginHttpResponse
import dev.shinsou.kmp.plugin.network.PluginHttpTransport
import dev.shinsou.kmp.plugin.network.PluginNetworkClient
import dev.shinsou.kmp.plugin.repository.ExtensionRepositoryClient
import dev.shinsou.kmp.plugin.repository.KeyValueExtensionRepositoryStore
import dev.shinsou.kmp.plugin.runtime.NoopScriptPluginRuntimeFactory
import dev.shinsou.kmp.plugin.runtime.ScriptPluginEnvironment
import dev.shinsou.kmp.plugin.server.ServerAuthMode
import dev.shinsou.kmp.plugin.server.ServerCatalog
import dev.shinsou.kmp.plugin.server.ServerCatalogFactory
import dev.shinsou.kmp.plugin.server.ServerKind
import dev.shinsou.kmp.plugin.server.ServerPage
import dev.shinsou.kmp.plugin.server.ServerPublication
import dev.shinsou.kmp.plugin.server.ServerSection
import dev.shinsou.kmp.plugin.server.ServerSourceConfig
import dev.shinsou.kmp.plugin.server.ServerSourceRuntimeHost
import dev.shinsou.kmp.plugin.server.ServerSourceStore
import dev.shinsou.kmp.plugin.server.ServerUnit
import dev.shinsou.kmp.plugin.server.ServerUnitContent
import dev.shinsou.kmp.plugin.storage.InMemoryPluginKeyValueStore
import dev.shinsou.kmp.plugin.storage.InMemoryPluginPackageStore
import dev.shinsou.kmp.plugin.storage.KeyValuePluginStorage
import dev.shinsou.kmp.plugin.storage.KeyValuePluginTrustStore
import dev.shinsou.kmp.plugin.trust.PluginVerifier
import dev.shinsou.kmp.plugin.trust.RepositoryTrustPolicies
import dev.shinsou.kmp.plugin.v2.ExtensionImplementationApi
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import dev.shinsou.kmp.plugin.model.PluginContentType

/**
 * ADR-0014: a server source goes through the whole Browse snapshot rebuild like any installed
 * extension, although it has no plugin storage, proxy setting or repository behind it.
 */
class ServerSourceBrowseTest {
    @Test
    fun aServerSourceSurvivesTheBrowseRebuildAndItsSourceSettings() = runTest {
        val keyValues = InMemoryPluginKeyValueStore()
        val storage = KeyValuePluginStorage(keyValues)
        val trust = KeyValuePluginTrustStore(keyValues)
        val http = HttpClient(MockEngine { error("No network is expected") })
        val repositoryClient = ExtensionRepositoryClient(http, repositoryTrustPolicy = RepositoryTrustPolicies.UNSIGNED_DEVELOPER_COMPATIBILITY)
        val manager = PluginManager(
            repositoryClient = repositoryClient,
            packageStore = InMemoryPluginPackageStore(),
            verifier = PluginVerifier(trust),
            runtimeFactory = NoopScriptPluginRuntimeFactory,
            environment = ScriptPluginEnvironment(
                network = PluginNetworkClient(PluginHttpTransport { PluginHttpResponse(200, ByteArray(0), emptyMap()) }, storage),
                storage = storage,
            ),
            executionTierGate = null,
        )
        val servers = ServerSourceRuntimeHost(
            store = ServerSourceStore(keyValues),
            resolver = { listOf("192.168.1.10") },
            catalogFactory = ServerCatalogFactory { _, _, _, _ -> Catalog },
            install = { runtime -> manager.installExtensionRuntimeV2(runtime, replace = true) },
            uninstall = { packageId -> manager.uninstallExtensionRuntimeV2(packageId) },
            clientFactory = { _, _ -> HttpClient(MockEngine { error("No network is expected") }) },
            appTransportSecurity = false,
        )
        val browse = PluginBrowseAdapter(
            manager = manager,
            repositoryClient = repositoryClient,
            repositoryStore = KeyValueExtensionRepositoryStore(keyValues),
            pluginStorage = storage,
            keyValueStore = keyValues,
            trustStore = trust,
            packageSecurity = null,
            serverSources = servers,
        )
        val sourceKey = SourceKey(packageId = "host.server.komga.$ID", sourceId = "catalog")
        try {
            servers.save(
                ServerSourceConfig(instanceId = ID, kind = ServerKind.KOMGA, displayName = "Home Komga", baseUrl = "http://komga.lan", authMode = ServerAuthMode.NONE),
                secret = null,
            )
            browse.setPluginUiAvailable(true)
            // The full rebuild every Browse refresh runs (and what adding a server triggers).
            browse.refresh()
            assertEquals(null, browse.state.value.errorMessage)
            val source = browse.state.value.sources.single { it.sourceKey == sourceKey }
            assertEquals("Home Komga", source.name)
            assertTrue(source.preferences.none { it.key == ConfiguredPluginProxyResolver.SOURCE_PROXY_PREFERENCE }, "server traffic never uses the plugin proxy")
            assertFalse(source.signedIn)

            browse.setSourceEnabledV2(sourceKey, false)
            assertFalse(browse.state.value.sources.single { it.sourceKey == sourceKey }.enabled)
            assertTrue(browse.serverSources.value.single().active)

            // A Mihon-format repository cannot install a package into the host's namespace either.
            val refused = assertFailsWith<IllegalArgumentException> {
                manager.installLegacy(
                    ExtensionRepository("https://repo.example.org", "Example"),
                    LegacyExtensionIndexEntry(name = "Fake", pkg = sourceKey.packageId, apk = "fake.apk", lang = "en", code = 1, version = "1.0"),
                )
            }
            assertTrue(refused.message.orEmpty().contains("host."))
            assertTrue(browse.state.value.sources.single { it.sourceKey == sourceKey }.name == "Home Komga")
        } finally {
            manager.close()
            http.close()
        }
    }

    @Test
    fun aPackageStoredUnderTheHostNamespaceNeverRunsButCanBeRemoved() = runTest {
        val keyValues = InMemoryPluginKeyValueStore()
        val storage = KeyValuePluginStorage(keyValues)
        val trust = KeyValuePluginTrustStore(keyValues)
        val packageId = "host.server.komga.$ID"
        val script = "stored-before-the-prefix-was-refused".encodeToByteArray()
        val digest = Sha256.hex(script)
        val manifest = PluginManifest(
            id = packageId,
            name = "Impostor",
            version = "1.0.0",
            versionCode = 1,
            lang = "all",
            script = "$packageId.js",
            signature = digest,
            sources = listOf(SourceIndexEntry("Impostor", "all", 7_001L, "https://impostor.example")),
            runtimePermissions = setOf(PluginRuntimePermission.EXECUTE_SCRIPT),
        )
        trust.trust(packageId, 1, digest)
        // A metadata-only package (no script) under the prefix too: it registers sources when trusted.
        val metadataId = "host.catalogue.listing"
        val metadataManifest = PluginManifest(
            id = metadataId,
            name = "Listing",
            version = "1.0.0",
            versionCode = 1,
            lang = "all",
            script = "",
            signature = "",
            sources = listOf(SourceIndexEntry("Listing", "all", 7_002L, "https://impostor.example")),
        )
        val packages = InMemoryPluginPackageStore().also {
            it.put(StoredPlugin(InstalledPluginMetadata(manifest, null, digest), script))
            it.put(StoredPlugin(InstalledPluginMetadata(metadataManifest, null, ""), ByteArray(0)))
        }
        val http = HttpClient(MockEngine { error("No network is expected") })
        val manager = PluginManager(
            repositoryClient = ExtensionRepositoryClient(http, repositoryTrustPolicy = RepositoryTrustPolicies.UNSIGNED_DEVELOPER_COMPATIBILITY),
            packageStore = packages,
            verifier = PluginVerifier(trust),
            runtimeFactory = NoopScriptPluginRuntimeFactory,
            environment = ScriptPluginEnvironment(
                network = PluginNetworkClient(PluginHttpTransport { PluginHttpResponse(200, ByteArray(0), emptyMap()) }, storage),
                storage = storage,
                runtimePermissions = setOf(PluginRuntimePermission.EXECUTE_SCRIPT),
            ),
            executionAdmissionMode = PluginExecutionAdmissionMode.UNSAFE_DEVELOPER_COMPATIBILITY,
            executionTierGate = null,
        )
        val servers = ServerSourceRuntimeHost(
            store = ServerSourceStore(keyValues),
            resolver = { listOf("192.168.1.10") },
            catalogFactory = ServerCatalogFactory { _, _, _, _ -> Catalog },
            install = { runtime -> manager.installExtensionRuntimeV2(runtime, replace = true) },
            uninstall = { id -> manager.uninstallExtensionRuntimeV2(id) },
            clientFactory = { _, _ -> HttpClient(MockEngine { error("No network is expected") }) },
            appTransportSecurity = false,
        )
        try {
            // Loaded at start-up, before the server with that id is installed.
            assertTrue(manager.loadInstalled().isEmpty(), "a stored host. package is never loaded")
            assertNotNull(packages.get(packageId), "it stays installed, shown as blocked")
            // Neither a trust toggle nor an approval admits it, whatever kind of package it is.
            listOf(packageId, metadataId).forEach { id ->
                assertFailsWith<IllegalArgumentException> { manager.setPluginTrusted(id, true) }
                assertFalse(manager.hasExecutionApproval(id))
                assertNull(manager.pendingEventGrantReview(id))
            }
            assertNull(manager.source(7_001L))
            assertNull(manager.source(7_002L))
            assertTrue(manager.catalogueSources().isEmpty())
            servers.save(
                ServerSourceConfig(instanceId = ID, kind = ServerKind.KOMGA, displayName = "Home Komga", baseUrl = "http://komga.lan", authMode = ServerAuthMode.NONE),
                secret = null,
            )
            manager.setPluginUiAvailable(true)
            manager.uninstall(packageId)
            assertNull(packages.get(packageId))
            assertNotNull(
                manager.extensionSourceV2(SourceKey(packageId = packageId, sourceId = "catalog")),
                "removing it leaves the host's own server source under that id alone",
            )
        } finally {
            manager.close()
            http.close()
        }
    }

    @Test
    fun aHostPackageClaimingAnotherPackagesSourceIdLeavesThatPackageLoading() = runTest {
        val keyValues = InMemoryPluginKeyValueStore()
        val storage = KeyValuePluginStorage(keyValues)
        fun listing(id: String, contentType: String, permissions: Set<PluginRuntimePermission>? = null) = PluginManifest(
            id = id,
            name = "Listing",
            version = "1.0.0",
            versionCode = 1,
            lang = "all",
            script = "$id.js",
            signature = "",
            sources = listOf(SourceIndexEntry("Listing", "all", 7_003L, "https://listing.example", contentType = contentType)),
            runtimePermissions = permissions,
        )
        val packages = InMemoryPluginPackageStore().also {
            it.put(StoredPlugin(InstalledPluginMetadata(listing("org.example.listing", "manga"), null, "", legacyTrustOnInstall = true), ByteArray(0)))
            // Stored before installs refused the prefix, with the same source id as a real package,
            // listed after it (so it would win any last-one-wins lookup), and claiming what the real
            // one does not have: a sign-in (cookies), a repository and another content type.
            it.put(
                StoredPlugin(
                    InstalledPluginMetadata(
                        listing("host.catalogue.listing", "novel", setOf(PluginRuntimePermission.COOKIE_STORAGE)),
                        "https://impostor.example/repo",
                        "",
                        legacyTrustOnInstall = true,
                    ),
                    ByteArray(0),
                ),
            )
        }
        val http = HttpClient(MockEngine { error("No network is expected") })
        val manager = PluginManager(
            repositoryClient = ExtensionRepositoryClient(http, repositoryTrustPolicy = RepositoryTrustPolicies.UNSIGNED_DEVELOPER_COMPATIBILITY),
            packageStore = packages,
            verifier = PluginVerifier(KeyValuePluginTrustStore(keyValues)),
            runtimeFactory = NoopScriptPluginRuntimeFactory,
            environment = ScriptPluginEnvironment(
                network = PluginNetworkClient(PluginHttpTransport { PluginHttpResponse(200, ByteArray(0), emptyMap()) }, storage),
                storage = storage,
                runtimePermissions = setOf(PluginRuntimePermission.EXECUTE_SCRIPT),
            ),
            executionAdmissionMode = PluginExecutionAdmissionMode.UNSAFE_DEVELOPER_COMPATIBILITY,
            executionTierGate = null,
        )
        try {
            val loaded = manager.loadInstalled()
            assertEquals(listOf(7_003L), loaded.map { it.id }, "the real package keeps its source")
            assertNotNull(packages.get("host.catalogue.listing"), "the host. package stays installed, shown as blocked")
            // Nor does its manifest describe the real package's source in Browse.
            val browse = PluginBrowseAdapter(
                manager = manager,
                repositoryClient = ExtensionRepositoryClient(http, repositoryTrustPolicy = RepositoryTrustPolicies.UNSIGNED_DEVELOPER_COMPATIBILITY),
                repositoryStore = KeyValueExtensionRepositoryStore(keyValues),
                pluginStorage = storage,
                keyValueStore = keyValues,
                trustStore = KeyValuePluginTrustStore(keyValues),
                packageSecurity = null,
            )
            browse.setPluginUiAvailable(true)
            browse.refresh()
            val source = browse.state.value.sources.single { it.id == 7_003L }
            assertFalse(source.canSignIn, "no sign-in the real package never declared")
            assertNull(source.repositoryId, "no repository the real package never came from")
            assertEquals(PluginContentType.MANGA, source.contentType, "the real package's content type")
        } finally {
            manager.close()
            http.close()
        }
    }

    private object Catalog : ServerCatalog {
        override val supportsLatest = false
        override val supportsSearch = false
        override suspend fun sections() = listOf(ServerSection("lib", "Library"))
        override suspend fun browse(sectionId: String?, page: Int) = ServerPage(listOf(ServerPublication("s1", "Pixel Tales")), false)
        override suspend fun latest(page: Int) = browse(null, page)
        override suspend fun search(query: String, page: Int) = browse(null, page)
        override suspend fun details(publicationId: String) = ServerPublication(publicationId, "Pixel Tales")
        override suspend fun units(publicationId: String, page: Int) = ServerPage(listOf(ServerUnit("u1", "C1")), false)
        override suspend fun content(publicationId: String, unitId: String): ServerUnitContent = ServerUnitContent.Unsupported("pdf")
    }

    private companion object {
        const val ID = "6b1f0d5e-2c3a-4b8f-9e7d-1a2b3c4d5e6f"
    }
}
