package dev.shinsou.kmp.plugin

import kotlinx.coroutines.currentCoroutineContext
import dev.shinsou.kmp.plugin.storage.PluginSignInSession
import dev.shinsou.kmp.crypto.Sha256
import dev.shinsou.kmp.domain.content.ContentKind
import dev.shinsou.kmp.domain.model.SourceKey
import dev.shinsou.kmp.plugin.storage.SourceKeyPluginStorage
import dev.shinsou.kmp.files.KeyValueStore
import dev.shinsou.kmp.plugin.v2.BrowseOptionsSchemaV2
import dev.shinsou.kmp.plugin.v2.BrowseOptionsV2
import dev.shinsou.kmp.plugin.v2.ExtensionCapability
import dev.shinsou.kmp.plugin.v2.ExtensionImplementationApi
import dev.shinsou.kmp.plugin.v2.ExtensionPackageV2
import dev.shinsou.kmp.plugin.v2.ExtensionSourceV2
import dev.shinsou.kmp.plugin.v2.ImmutableExtensionPackageRuntimeV2
import dev.shinsou.kmp.plugin.v2.LoginCredentialsV2
import dev.shinsou.kmp.plugin.v2.LoginResultV2
import dev.shinsou.kmp.plugin.v2.PagedResultV2
import dev.shinsou.kmp.plugin.v2.PreferenceV2
import dev.shinsou.kmp.plugin.v2.RemotePublicationV2
import dev.shinsou.kmp.plugin.v2.RemoteUnitV2
import dev.shinsou.kmp.plugin.v2.SourceDescriptorV2
import dev.shinsou.kmp.plugin.v2.TextChunkStreamV2
import dev.shinsou.kmp.plugin.v2.UnitContentResultV2
import dev.shinsou.kmp.plugin.v2.WebChallengeUserAgentSourceV2
import dev.shinsou.kmp.plugin.events.KeyValuePluginEventGrantAdmission
import dev.shinsou.kmp.domain.model.PluginArtifactIdentity
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import dev.shinsou.kmp.contract.SourceLoginRequest
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import dev.shinsou.kmp.plugin.browse.PluginBrowseAdapter
import dev.shinsou.kmp.plugin.browse.PluginContentAdapter
import dev.shinsou.kmp.plugin.browse.PluginReaderChapterReference
import dev.shinsou.kmp.plugin.browse.PluginReaderChapterResolver
import dev.shinsou.kmp.plugin.contracts.BrowseFilter
import dev.shinsou.kmp.plugin.contracts.Filter
import dev.shinsou.kmp.plugin.contracts.FilterList
import dev.shinsou.kmp.plugin.contracts.LoginAttemptResult
import dev.shinsou.kmp.plugin.contracts.MangasPage
import dev.shinsou.kmp.plugin.contracts.Page
import dev.shinsou.kmp.plugin.contracts.PageRequestMetadata
import dev.shinsou.kmp.plugin.contracts.SChapter
import dev.shinsou.kmp.plugin.contracts.SManga
import dev.shinsou.kmp.plugin.contracts.SourcePreference
import dev.shinsou.kmp.plugin.contracts.SourceWebChallengeCapability
import dev.shinsou.kmp.plugin.manager.PluginExecutionAdmissionMode
import dev.shinsou.kmp.plugin.manager.PluginLoginRequestCoordinator
import dev.shinsou.kmp.plugin.manager.PluginManager
import dev.shinsou.kmp.plugin.manager.approveCurrentEventGrantReview
import dev.shinsou.kmp.plugin.model.ExtensionRepository
import dev.shinsou.kmp.plugin.model.InstalledPluginMetadata
import dev.shinsou.kmp.plugin.model.LegacyExtensionIndexEntry
import dev.shinsou.kmp.plugin.model.PluginIndexEntry
import dev.shinsou.kmp.plugin.model.PluginManifest
import dev.shinsou.kmp.plugin.model.PluginRuntimePermission
import dev.shinsou.kmp.plugin.model.SourceIndexEntry
import dev.shinsou.kmp.plugin.model.StoredPlugin
import dev.shinsou.kmp.plugin.network.ConfiguredPluginProxyResolver
import dev.shinsou.kmp.plugin.network.PerHostRequestGate
import dev.shinsou.kmp.plugin.network.PluginHostResolution
import dev.shinsou.kmp.plugin.network.PluginHostResolver
import dev.shinsou.kmp.plugin.network.PluginHttpRequest
import dev.shinsou.kmp.plugin.network.PluginHttpResponse
import dev.shinsou.kmp.plugin.network.PluginHttpTransport
import dev.shinsou.kmp.plugin.network.PluginNetworkClient
import dev.shinsou.kmp.plugin.network.PluginNetworkPolicy
import dev.shinsou.kmp.plugin.network.PluginProxyResolver
import dev.shinsou.kmp.plugin.network.PluginProxyRoute
import dev.shinsou.kmp.plugin.network.PluginRateLimit
import dev.shinsou.kmp.plugin.network.PluginRateLimitProvider
import dev.shinsou.kmp.plugin.network.PluginRequestBuilder
import dev.shinsou.kmp.plugin.network.PluginUserAgentProvider
import dev.shinsou.kmp.plugin.repository.ExtensionRepositoryClient
import dev.shinsou.kmp.plugin.repository.KeyValueExtensionRepositoryStore
import dev.shinsou.kmp.plugin.runtime.NoopScriptPluginRuntimeFactory
import dev.shinsou.kmp.plugin.runtime.ScriptPluginEnvironment
import dev.shinsou.kmp.plugin.runtime.ScriptPluginRuntime
import dev.shinsou.kmp.plugin.runtime.ScriptPluginRuntimeFactory
import dev.shinsou.kmp.plugin.storage.BILIMANGA_MANGA_SOURCE_ID
import dev.shinsou.kmp.plugin.storage.BoundPluginStorage
import dev.shinsou.kmp.plugin.storage.InMemoryPluginKeyValueStore
import dev.shinsou.kmp.plugin.storage.InMemoryPluginPackageStore
import dev.shinsou.kmp.plugin.storage.KeyValuePluginPackageStore
import dev.shinsou.kmp.plugin.storage.KeyValuePluginStorage
import dev.shinsou.kmp.plugin.storage.KeyValuePluginTrustStore
import dev.shinsou.kmp.plugin.storage.PluginCookie
import dev.shinsou.kmp.plugin.storage.PluginCredential
import dev.shinsou.kmp.plugin.storage.PluginJson
import dev.shinsou.kmp.plugin.storage.PluginPackageStore
import dev.shinsou.kmp.plugin.storage.PluginStorage
import dev.shinsou.kmp.plugin.storage.PluginTrustStore
import dev.shinsou.kmp.plugin.trust.PluginVerificationException
import dev.shinsou.kmp.plugin.trust.PluginVerifier
import dev.shinsou.kmp.plugin.trust.RepositoryTrustPolicies

@OptIn(ExtensionImplementationApi::class)
class PluginSubsystemTest {
    @Test
    fun repositoryFormatsDecodeStringAndNumericIds() {
        val native = PluginJson.decodeFromString<List<PluginIndexEntry>>(
            """[{"id":"all.example","name":"Example","version":"1.0.0","versionCode":1,
                "lang":"all","nsfw":0,"scriptUrl":"plugins/all.example.js","sources":[
                {"name":"One","lang":"all","id":6912170,"baseUrl":"https://one.example"},
                {"name":"Two","lang":"all","id":"9119537447562549661"}]}]""",
        )
        assertEquals(6_912_170L, native.single().sources?.first()?.id)
        assertEquals(9_119_537_447_562_549_661L, native.single().sources?.last()?.id)

        val legacy = PluginJson.decodeFromString<List<LegacyExtensionIndexEntry>>(
            """[{"name":"Tachiyomi: Test","pkg":"eu.test","apk":"test.apk","lang":"all",
                "code":12,"version":"1.4.12","nsfw":1,"sources":[{"name":"Test","lang":"en",
                "id":"2499283573021220255","baseUrl":"https://test.example"}]}]""",
        )
        assertEquals(2_499_283_573_021_220_255L, legacy.single().sources?.single()?.id)
    }

    @Test
    fun sha256AndTrustVerificationMatchKnownVectors() = runTest {
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            Sha256.hex("abc".encodeToByteArray()),
        )
        val kv = InMemoryPluginKeyValueStore()
        val verifier = PluginVerifier(KeyValuePluginTrustStore(kv))
        val bytes = "var source={};".encodeToByteArray()
        val hash = Sha256.hex(bytes)
        val manifest = PluginManifest("all.test", "Test", "1.2.3", 7, "all", script = "all.test.js", signature = hash)
        assertEquals(hash, verifier.verify(bytes, manifest).sha256)
        assertEquals(hash, verifier.verify(bytes, manifest.copy(signature = "")).sha256)
        assertFailsWith<PluginVerificationException.HashMismatch> {
            verifier.verify(bytes, manifest.copy(signature = "00".repeat(32)))
        }
        assertFailsWith<PluginVerificationException.UnsafeIdentifier> {
            verifier.verify(bytes, manifest.copy(id = "../escape"))
        }
    }

    @Test
    fun pluginIdentifiersAreSafeOnWindowsFilesystems() {
        listOf(
            "CON",
            "nul.js",
            "COM1.source",
            "bad:name",
            "bad*name",
            "trailing.",
            "trailing ",
            "control\u001fcharacter",
        ).forEach { value ->
            assertFailsWith<PluginVerificationException.UnsafeIdentifier>(value) {
                PluginVerifier.validateSafeFileComponent(value)
            }
        }

        PluginVerifier.validateSafeFileComponent("zh.bika")
        PluginVerifier.validateSafeFileName("all.example.js")
    }

    @Test
    fun keyValueStoresSurviveReconstructionAndKeepSourcesIsolated() = runTest {
        val kv = InMemoryPluginKeyValueStore()
        val first = KeyValuePluginStorage(kv)
        first.setPreference(1, "token", "one")
        first.setPreference(2, "token", "two")
        first.setCredential(1, PluginCredential("user", "pass"))
        first.setCookie(1, PluginCookie("sid", "abc", ".example.com"))

        val second = KeyValuePluginStorage(kv)
        assertEquals("one", second.getPreference(1, "token"))
        assertEquals("two", second.getPreference(2, "token"))
        assertEquals(PluginCredential("user", "pass"), second.getCredential(1))
        assertEquals("abc", second.getCookies(1).single().value)
        assertTrue(second.getCookies(2).isEmpty())
    }

    @Test
    fun aCookieDeletedByHandGoesInTheStepTheSessionMovesOn() = runTest {
        val storage = KeyValuePluginStorage(InMemoryPluginKeyValueStore())
        storage.setCookie(1, PluginCookie("sid", "a", ".example.com"))
        storage.setCookie(1, PluginCookie("keep", "b", "example.com"))
        val before = storage.cookieSession(1)
        val renewed = storage.renewCookieSessionDeleting(1, "sid", ".example.com")
        // One step: the session read back is the one returned, and the cookie is already gone in it.
        assertTrue(renewed != before)
        assertEquals(renewed, storage.cookieSession(1))
        assertEquals(listOf("keep"), storage.getCookies(1).map { it.name })
        // A response to a request begun before never writes it back.
        assertFalse(storage.setCookieInSession(1, before, PluginCookie("sid", "a", "example.com")))
        assertEquals(listOf("keep"), storage.getCookies(1).map { it.name })
    }

    @Test
    fun sourceCookieJarIsReadOncePerRequestAndSeesAnotherInstancesChange() = runTest {
        val persisted = InMemoryPluginKeyValueStore()
        val other = KeyValuePluginStorage(persisted)
        other.setCookie(42, PluginCookie("session", "value", "images.example"))
        val counting = CountingPluginKeyValueStore(persisted)
        val reconstructed = KeyValuePluginStorage(counting)

        // The stored text is read once per request (the platform stores keep it in memory); it is
        // decoded again only when it changed.
        repeat(20) {
            assertEquals("value", reconstructed.getCookies(42).single().value)
        }
        assertEquals(20, counting.reads["source.42.cookies"])

        // A sign-out by another instance is seen at the next request, never served from a cache.
        other.clearCookies(42)
        assertTrue(reconstructed.getCookies(42).isEmpty())
    }

    @Test
    fun repositoryClientPreservesExistingQueryWhenCacheBusting() = runTest {
        var requestedUrl = ""
        val engine = MockEngine { request ->
            requestedUrl = request.url.toString()
            respond(
                content = "plugin body",
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/javascript"),
            )
        }
        val client = ExtensionRepositoryClient(
            HttpClient(engine),
            cacheToken = { 42L },
            repositoryTrustPolicy = RepositoryTrustPolicies.UNSIGNED_DEVELOPER_COMPATIBILITY,
        )
        assertEquals(
            "plugin body",
            client.downloadPluginScript("https://repo.example", "plugins/test.js?v=1").decodeToString(),
        )
        assertTrue("v=1" in requestedUrl)
        assertTrue("_t=42" in requestedUrl)
        assertFalse("v=1?_t" in requestedUrl)
    }

    @Test
    fun managerInstallsAndReloadsFromPersistentPackageStore() = runTest {
        val script = "var source={baseUrl:'https://source.example'};"
        val engine = MockEngine { request ->
            assertTrue(request.url.encodedPath.endsWith("/plugins/all.test.js"))
            respond(script, HttpStatusCode.OK)
        }
        val kv = InMemoryPluginKeyValueStore()
        val storage = KeyValuePluginStorage(kv)
        val packageStore = KeyValuePluginPackageStore(kv)
        val verifier = PluginVerifier(KeyValuePluginTrustStore(kv))
        val network = PluginNetworkClient(
            transport = PluginHttpTransport { PluginHttpResponse(200, ByteArray(0), emptyMap()) },
            storage = storage,
            requestGate = PerHostRequestGate(PluginRateLimitProvider { PluginRateLimit(1, 0) }),
        )
        val manager = PluginManager(
            ExtensionRepositoryClient(
                HttpClient(engine),
                cacheToken = { 1L },
                repositoryTrustPolicy = RepositoryTrustPolicies.UNSIGNED_DEVELOPER_COMPATIBILITY,
            ),
            packageStore,
            verifier,
            NoopScriptPluginRuntimeFactory,
            ScriptPluginEnvironment(network, storage),
            executionTierGate = null,
        )
        val repository = ExtensionRepository("https://repo.example", "Repo")
        val entry = PluginIndexEntry(
            "all.test", "Test", "1.0.0", 1, "all", 0, "plugins/all.test.js",
            sources = listOf(SourceIndexEntry("Test", "all", 123L, "https://source.example")),
            runtimePermissions = PluginRuntimePermission.LEGACY_COMPATIBILITY,
        )
        manager.install(repository, entry)
        assertEquals(1, KeyValuePluginPackageStore(kv).list().size)

        val reloadedManager = PluginManager(
            ExtensionRepositoryClient(
                HttpClient(engine),
                repositoryTrustPolicy = RepositoryTrustPolicies.UNSIGNED_DEVELOPER_COMPATIBILITY,
            ),
            KeyValuePluginPackageStore(kv),
            verifier,
            NoopScriptPluginRuntimeFactory,
            ScriptPluginEnvironment(network, KeyValuePluginStorage(kv)),
            executionAdmissionMode = PluginExecutionAdmissionMode.UNSAFE_DEVELOPER_COMPATIBILITY,
            executionTierGate = null,
        )
        assertEquals(123L, reloadedManager.loadInstalled().single().id)
        reloadedManager.uninstall("all.test")
        assertTrue(KeyValuePluginPackageStore(kv).list().isEmpty())
    }

    @Test
    fun revokedSignedPackageRemainsInstalledButCannotReloadAfterRestart() = runTest {
        val scriptBytes = "var source={};".encodeToByteArray()
        val hash = Sha256.hex(scriptBytes)
        val manifest = PluginManifest(
            id = "all.signed",
            name = "Signed",
            version = "1.0.0",
            versionCode = 1,
            lang = "all",
            script = "all.signed.js",
            signature = hash,
            sources = listOf(SourceIndexEntry("Signed Source", "all", 101L, "https://signed.example")),
            runtimePermissions = PluginRuntimePermission.LEGACY_COMPATIBILITY,
        )
        val keyValues = InMemoryPluginKeyValueStore()
        val trustStore = KeyValuePluginTrustStore(keyValues)
        val packageStore = InMemoryPluginPackageStore()
        packageStore.put(
            StoredPlugin(
                InstalledPluginMetadata(manifest, "https://repo.example", hash),
                scriptBytes,
            ),
        )
        trustStore.trust(manifest.id, manifest.versionCode!!, hash)
        val firstFactory = RecordingRuntimeFactory()
        val firstManager = testPluginManager(packageStore, trustStore, keyValues, firstFactory)

        assertEquals(101L, firstManager.loadInstalled().single().id)
        val activeRuntime = assertNotNull(firstFactory.runtime)
        firstManager.setPluginTrusted(manifest.id, false)

        assertTrue(activeRuntime.closed)
        assertNull(firstManager.source(101L))
        assertTrue(firstManager.catalogueSources().isEmpty())
        assertEquals(manifest.id, firstManager.installedPlugins().single().manifest.id)

        val restartFactory = RecordingRuntimeFactory()
        val restartedManager = testPluginManager(packageStore, trustStore, keyValues, restartFactory)
        assertTrue(restartedManager.loadInstalled().isEmpty())
        assertNull(restartFactory.runtime)
        assertEquals(manifest.id, restartedManager.installedPlugins().single().manifest.id)
    }

    @Test
    fun corruptInstalledPackageDoesNotPreventTrustedPackageLoading() = runTest {
        val keyValues = InMemoryPluginKeyValueStore()
        val trustStore = KeyValuePluginTrustStore(keyValues)
        val packageStore = InMemoryPluginPackageStore()
        // A truncated executable must not be mistaken for a metadata-only legacy package.
        val badBytes = ByteArray(0)
        val badHash = Sha256.hex(badBytes)
        val badManifest = PluginManifest(
            id = "all.bad",
            name = "Bad",
            version = "1.0.0",
            versionCode = 1,
            lang = "all",
            script = "all.bad.js",
            signature = "00".repeat(32),
            sources = listOf(SourceIndexEntry("Bad Source", "all", 201L, "https://bad.example")),
        )
        val goodBytes = "var source={};".encodeToByteArray()
        val goodHash = Sha256.hex(goodBytes)
        val goodManifest = PluginManifest(
            id = "all.good",
            name = "Good",
            version = "1.0.0",
            versionCode = 1,
            lang = "all",
            script = "all.good.js",
            signature = goodHash,
            sources = listOf(SourceIndexEntry("Good Source", "all", 202L, "https://good.example")),
            runtimePermissions = PluginRuntimePermission.LEGACY_COMPATIBILITY,
        )
        packageStore.put(
            StoredPlugin(InstalledPluginMetadata(badManifest, null, badHash), badBytes),
        )
        packageStore.put(
            StoredPlugin(InstalledPluginMetadata(goodManifest, null, goodHash), goodBytes),
        )
        trustStore.trust(badManifest.id, badManifest.versionCode!!, badHash)
        trustStore.trust(goodManifest.id, goodManifest.versionCode!!, goodHash)
        val runtimeFactory = RecordingRuntimeFactory()
        val manager = testPluginManager(packageStore, trustStore, keyValues, runtimeFactory)

        assertEquals(listOf(202L), manager.loadInstalled().map { it.id })
        assertEquals(listOf("all.good"), runtimeFactory.createdPluginIds)
        assertEquals(setOf("all.bad", "all.good"), manager.installedPlugins().map { it.manifest.id }.toSet())
    }

    @Test
    fun requestBuilderSharesCookiesUaRefererAndProxySemantics() = runTest {
        val storage = KeyValuePluginStorage(InMemoryPluginKeyValueStore())
        storage.setCookie(7, PluginCookie("session", "abc", ".example.com"))
        var captured: PluginHttpRequest? = null
        val requestBuilder = PluginRequestBuilder(
            storage,
            userAgents = PluginUserAgentProvider { "sticky-agent" },
            proxyResolver = PluginProxyResolver { _, target ->
                PluginProxyRoute("https://proxy.example/?url=$target", mapOf("X-Proxy-Key" to "key"))
            },
            nowEpochMillis = { 1_000L },
        )
        val client = PluginNetworkClient(
            transport = PluginHttpTransport { request ->
                captured = request
                PluginHttpResponse(
                    200,
                    "ok".encodeToByteArray(),
                    mapOf("Set-Cookie" to listOf("next=xyz; Domain=.example.com; Path=/; Max-Age=60")),
                )
            },
            storage = storage,
            requestBuilder = requestBuilder,
            requestGate = PerHostRequestGate(PluginRateLimitProvider { PluginRateLimit(1, 0) }),
            nowEpochMillis = { 1_000L },
            policy = PluginNetworkPolicy(
                requestOrigins = setOf("https://api.example.com", "https://proxy.example"),
                credentialOrigins = setOf("https://api.example.com"),
                resolver = PluginHostResolver { listOf("93.184.216.34") },
                allowDeveloperUnpinnedTransport = true,
            ),
        )
        assertEquals("ok", client.get(7, "https://api.example.com/path", emptyMap(), referer = "https://example.com").bodyText())
        val request = assertNotNull(captured)
        assertEquals("session=abc", request.headers["Cookie"])
        assertEquals("sticky-agent", request.headers["User-Agent"])
        assertEquals("https://example.com", request.headers["Referer"])
        assertEquals("key", request.headers["X-Proxy-Key"])
        assertEquals("xyz", storage.getCookies(7).first { it.name == "next" }.value)
    }

    @Test
    fun browserBoundUserAgentOverridesPluginAndRequestHintsUntilCookiesAreCleared() = runTest {
        val storage = KeyValuePluginStorage(InMemoryPluginKeyValueStore())
        storage.setCookie(7, PluginCookie("cf_clearance", "verified", ".example.com"))
        storage.setWebChallengeUserAgent(7, "  WKWebView Native/1.0  ")
        val builder = PluginRequestBuilder(
            storage,
            userAgents = PluginUserAgentProvider { "fallback-agent" },
        )

        val verified = builder.build(
            sourceId = 7,
            request = PluginHttpRequest(
                "GET",
                "https://www.example.com/login",
                headers = mapOf("user-agent" to "request-agent"),
            ),
            sourceHeaders = mapOf("User-Agent" to "plugin-agent"),
        )
        assertEquals(
            "WKWebView Native/1.0",
            verified.transportRequest.headers.entries.single { it.key.equals("User-Agent", true) }.value,
        )

        storage.clearCookies(7)
        assertNull(storage.getWebChallengeUserAgent(7))
        val cleared = builder.build(
            sourceId = 7,
            request = PluginHttpRequest("GET", "https://www.example.com/login"),
            sourceHeaders = mapOf("User-Agent" to "plugin-agent"),
        )
        assertEquals("plugin-agent", cleared.transportRequest.headers["User-Agent"])
    }

    @Test
    fun pageFragmentSeparatesHeadersFromDescrambleMetadata() {
        val parsed = PageRequestMetadata.parse(
            "https://img.example/a.jpg#Referer=https%3A%2F%2Fsite.example%2F&" +
                "Shinsou-JM-Photo-Id=123",
        )
        assertEquals("https://img.example/a.jpg", parsed.cleanUrl)
        assertEquals("https://site.example/", parsed.headers["Referer"])
        assertEquals("123", parsed.metadata["Shinsou-JM-Photo-Id"])
    }

    @Test
    fun installingAnotherExtensionDoesNotReevaluateUnchangedSourceSettings() = runTest {
        val index = """[
            {"id":"all.first","name":"First","version":"1.0.0","versionCode":1,
             "lang":"all","runtimePermissions":["EXECUTE_SCRIPT","NETWORK","COOKIE_STORAGE","CREDENTIAL_ACCESS","LOGIN_PROMPT","FAVORITE_MUTATION","BROWSER_CHALLENGE"],"scriptUrl":"plugins/all.first.js","sources":[
             {"name":"First Source","lang":"all","id":101,"baseUrl":"https://first.example"}]},
            {"id":"all.second","name":"Second","version":"1.0.0","versionCode":1,
             "lang":"all","runtimePermissions":["EXECUTE_SCRIPT","NETWORK","COOKIE_STORAGE","CREDENTIAL_ACCESS","LOGIN_PROMPT","FAVORITE_MUTATION","BROWSER_CHALLENGE"],"scriptUrl":"plugins/all.second.js","sources":[
             {"name":"Second Source","lang":"all","id":202,"baseUrl":"https://second.example"}]}
        ]"""
        val engine = MockEngine { request ->
            when {
                request.url.encodedPath.endsWith("/repo.json") -> respond(
                    """{"meta":{"name":"Test Repository"}}""",
                    HttpStatusCode.OK,
                )
                request.url.encodedPath.endsWith("/index.json") -> respond(index, HttpStatusCode.OK)
                request.url.encodedPath.endsWith(".js") -> respond("var source={};", HttpStatusCode.OK)
                else -> respond("not found", HttpStatusCode.NotFound)
            }
        }
        val persisted = InMemoryPluginKeyValueStore()
        KeyValuePluginStorage(persisted).apply {
            setCredential(101L, PluginCredential("saved-user", "saved-password"))
            setCookie(101L, PluginCookie("saved-session", "saved-cookie", ".first.example"))
        }
        val kv = CountingPluginKeyValueStore(persisted)
        val storage = KeyValuePluginStorage(kv)
        val trust = KeyValuePluginTrustStore(kv)
        val runtimeFactory = RecordingRuntimeFactory()
        val repositoryClient = ExtensionRepositoryClient(
            HttpClient(engine),
            cacheToken = { 1L },
            repositoryTrustPolicy = RepositoryTrustPolicies.UNSIGNED_DEVELOPER_COMPATIBILITY,
        )
        val manager = PluginManager(
            repositoryClient = repositoryClient,
            packageStore = KeyValuePluginPackageStore(kv),
            verifier = PluginVerifier(trust),
            runtimeFactory = runtimeFactory,
            environment = ScriptPluginEnvironment(
                network = PluginNetworkClient(
                    PluginHttpTransport { PluginHttpResponse(200, ByteArray(0), emptyMap()) },
                    storage,
                    requestGate = PerHostRequestGate(PluginRateLimitProvider { PluginRateLimit(1, 0) }),
                ),
                storage = storage,
            ),
            executionAdmissionMode = PluginExecutionAdmissionMode.UNSAFE_DEVELOPER_COMPATIBILITY,
            executionTierGate = null,
        )
        val browse = PluginBrowseAdapter(
            manager = manager,
            repositoryClient = repositoryClient,
            repositoryStore = KeyValueExtensionRepositoryStore(kv).also {
                it.put(ExtensionRepository("https://repo.example", "Test Repository"))
            },
            pluginStorage = storage,
            keyValueStore = kv,
            trustStore = trust,
            packageSecurity = null,
        )

        browse.refresh()
        browse.installExtension("all.first")
        val first = assertNotNull(runtimeFactory.runtimes["all.first"])
        assertEquals(1, first.filterListRequests)
        assertEquals(1, first.preferenceDefinitionRequests)

        browse.installExtension("all.second")

        assertEquals(1, first.filterListRequests, "an unchanged JS runtime must reuse its UI projection")
        assertEquals(1, first.preferenceDefinitionRequests)
        val second = assertNotNull(runtimeFactory.runtimes["all.second"])
        assertEquals(1, second.filterListRequests, "the new runtime must still build complete settings")
        assertEquals(1, second.preferenceDefinitionRequests)
        assertEquals(setOf(101L, 202L), browse.state.value.sources.map { it.id }.toSet())
        assertEquals(0, kv.reads["source.101.credential.username"] ?: 0)
        assertEquals(0, kv.reads["source.101.credential.password"] ?: 0)
        assertEquals(0, kv.reads["source.101.cookies"] ?: 0)
    }

    @Test
    fun nonLoginSourceDoesNotExposeOrAcceptCredentials() = runTest {
        val index = """[{"id":"all.no-login","name":"No Login","version":"1.0.0","versionCode":1,
            "lang":"all","runtimePermissions":["EXECUTE_SCRIPT","NETWORK","COOKIE_STORAGE","CREDENTIAL_ACCESS","LOGIN_PROMPT","FAVORITE_MUTATION","BROWSER_CHALLENGE"],"scriptUrl":"plugins/all.no-login.js","sources":[
            {"name":"No Login Source","lang":"all","id":404,"baseUrl":"https://source.example"}]}]"""
        val engine = MockEngine { request ->
            when {
                request.url.encodedPath.endsWith("/repo.json") -> respond(
                    """{"meta":{"name":"Test Repository"}}""",
                    HttpStatusCode.OK,
                )
                request.url.encodedPath.endsWith("/index.json") -> respond(index, HttpStatusCode.OK)
                request.url.encodedPath.endsWith("/plugins/all.no-login.js") ->
                    respond("var source={};", HttpStatusCode.OK)
                else -> respond("not found", HttpStatusCode.NotFound)
            }
        }
        val kv = InMemoryPluginKeyValueStore()
        val storage = KeyValuePluginStorage(kv)
        val staleCredential = PluginCredential("stale-user", "stale-password")
        storage.setCredential(404L, staleCredential)
        storage.setCookie(404L, PluginCookie("stale-session", "stale-cookie", ".source.example"))
        val trust = KeyValuePluginTrustStore(kv)
        val repositoryClient = ExtensionRepositoryClient(
            HttpClient(engine),
            cacheToken = { 1L },
            repositoryTrustPolicy = RepositoryTrustPolicies.UNSIGNED_DEVELOPER_COMPATIBILITY,
        )
        val manager = PluginManager(
            repositoryClient = repositoryClient,
            packageStore = KeyValuePluginPackageStore(kv),
            verifier = PluginVerifier(trust),
            runtimeFactory = RecordingRuntimeFactory(supportsLogin = false),
            environment = ScriptPluginEnvironment(
                network = PluginNetworkClient(
                    PluginHttpTransport { PluginHttpResponse(200, ByteArray(0), emptyMap()) },
                    storage,
                    requestGate = PerHostRequestGate(PluginRateLimitProvider { PluginRateLimit(1, 0) }),
                ),
                storage = storage,
            ),
            executionAdmissionMode = PluginExecutionAdmissionMode.UNSAFE_DEVELOPER_COMPATIBILITY,
            executionTierGate = null,
        )
        val browse = PluginBrowseAdapter(
            manager = manager,
            repositoryClient = repositoryClient,
            repositoryStore = KeyValueExtensionRepositoryStore(kv).also {
                it.put(ExtensionRepository("https://repo.example", "Test Repository"))
            },
            pluginStorage = storage,
            keyValueStore = kv,
            trustStore = trust,
            packageSecurity = null,
        )

        browse.refresh()
        browse.installExtension("all.no-login")

        val source = browse.state.value.sources.single()
        assertFalse(source.supportsLogin)
        assertNull(source.credential, "stale secrets must not enter the UI snapshot")
        val rejected = browse.saveSourceCredentialsResult(source.id, "new-user", "new-password")
        assertFalse(rejected.succeeded)
        assertEquals(
            dev.shinsou.kmp.contract.SourceLoginFailureStage.PREPARE_SOURCE,
            rejected.failureStage,
        )
        assertEquals(staleCredential, storage.getCredential(404L), "unsupported writes must be rejected")
    }

    @Test
    fun uninstallUsesDisplayedIndexWithoutNetworkAndReusesUnchangedSourceProjection() = runTest {
        val index = """[
            {"id":"all.first","name":"First","version":"1.0.0","versionCode":1,
             "lang":"all","runtimePermissions":["EXECUTE_SCRIPT"],"scriptUrl":"plugins/all.first.js","sources":[
             {"name":"First Source","lang":"all","id":101,"baseUrl":"https://first.example"}]},
            {"id":"all.second","name":"Second","version":"1.0.0","versionCode":1,
             "lang":"all","runtimePermissions":["EXECUTE_SCRIPT"],"scriptUrl":"plugins/all.second.js","sources":[
             {"name":"Second Source","lang":"all","id":202,"baseUrl":"https://second.example"}]}
        ]"""
        var networkAllowed = true
        var requests = 0
        val engine = MockEngine { request ->
            requests++
            check(networkAllowed) { "Uninstall must not access the repository" }
            when {
                request.url.encodedPath.endsWith("/repo.json") -> respond("""{"meta":{"name":"Test"}}""")
                request.url.encodedPath.endsWith("/index.json") -> respond(index)
                request.url.encodedPath.endsWith(".js") -> respond("var source={};")
                else -> respond("not found", HttpStatusCode.NotFound)
            }
        }
        val keyValues = InMemoryPluginKeyValueStore()
        val storage = KeyValuePluginStorage(keyValues)
        val trust = KeyValuePluginTrustStore(keyValues)
        val client = ExtensionRepositoryClient(
            HttpClient(engine),
            cacheToken = { 1L },
            repositoryTrustPolicy = RepositoryTrustPolicies.UNSIGNED_DEVELOPER_COMPATIBILITY,
        )
        val factory = RecordingRuntimeFactory()
        val manager = PluginManager(
            client,
            InMemoryPluginPackageStore(),
            PluginVerifier(trust),
            factory,
            ScriptPluginEnvironment(
                PluginNetworkClient(PluginHttpTransport { PluginHttpResponse(200, ByteArray(0)) }, storage),
                storage,
            ),
            executionAdmissionMode = PluginExecutionAdmissionMode.UNSAFE_DEVELOPER_COMPATIBILITY,
            executionTierGate = null,
        )
        val browse = PluginBrowseAdapter(
            manager, client, KeyValueExtensionRepositoryStore(keyValues).also {
                it.put(ExtensionRepository("https://repo.example", "Test"))
            }, storage, keyValues, trust,
            packageSecurity = null,
        )

        browse.refresh()
        browse.installExtension("all.first")
        browse.installExtension("all.second")
        val second = assertNotNull(factory.runtimes["all.second"])
        val filtersBefore = second.filterListRequests
        val preferencesBefore = second.preferenceDefinitionRequests
        val requestsBefore = requests
        networkAllowed = false

        browse.uninstallExtension("all.first")

        assertEquals(requestsBefore, requests)
        assertFalse(browse.state.value.extensions.single { it.id == "all.first" }.installed)
        assertTrue(browse.state.value.extensions.single { it.id == "all.second" }.installed)
        assertEquals(setOf(202L), browse.state.value.sources.map { it.id }.toSet())
        assertEquals(filtersBefore, second.filterListRequests)
        assertEquals(preferencesBefore, second.preferenceDefinitionRequests)
    }

    @Test
    fun uiAdapterRequiresCloudflareCookieForStandaloneBiliMangaSource() = runTest {
        val keyValues = SessionAccessTrackingKeyValueStore()
        val storage = KeyValuePluginStorage(keyValues)
        val trust = KeyValuePluginTrustStore(keyValues)
        val http = HttpClient(MockEngine { error("Repository access is not expected") })
        val repositoryClient = ExtensionRepositoryClient(
            http,
            repositoryTrustPolicy = RepositoryTrustPolicies.UNSIGNED_DEVELOPER_COMPATIBILITY,
        )
        val manager = PluginManager(
            repositoryClient = repositoryClient,
            packageStore = InMemoryPluginPackageStore(),
            verifier = PluginVerifier(trust),
            runtimeFactory = NoopScriptPluginRuntimeFactory,
            environment = ScriptPluginEnvironment(
                network = PluginNetworkClient(
                    PluginHttpTransport { PluginHttpResponse(200, ByteArray(0), emptyMap()) },
                    storage,
                ),
                storage = storage,
            ),
            executionTierGate = null,
        )
        val sourceKey = SourceKey.fromLegacy("zh.bilimanga.manga", BILIMANGA_MANGA_SOURCE_ID)
        val descriptor = SourceDescriptorV2(
            sourceKey = sourceKey,
            displayName = "嗶哩漫畫",
            languageTag = "zh",
            supportedContentKinds = setOf(ContentKind.IMAGE_SEQUENCE),
            capabilities = setOf(ExtensionCapability.CONTENT, ExtensionCapability.LOGIN),
            baseUrl = "https://www.bilimanga.net",
        )
        manager.installExtensionRuntimeV2(
            ImmutableExtensionPackageRuntimeV2(
                ExtensionPackageV2(
                    contractVersion = 2,
                    packageId = sourceKey.packageId,
                    version = "1.0.0",
                    displayName = "嗶哩漫畫",
                    sources = listOf(descriptor),
                ),
                listOf(
                    FailingLoginExtensionSource(
                        descriptor = descriptor,
                        webChallengeUserAgent = null,
                        webChallengeUrl = "https://www.bilimanga.net/login.php",
                    ),
                ),
            ),
        )
        val browse = PluginBrowseAdapter(
            manager = manager,
            repositoryClient = repositoryClient,
            repositoryStore = KeyValueExtensionRepositoryStore(keyValues),
            pluginStorage = storage,
            keyValueStore = keyValues,
            trustStore = trust,
            packageSecurity = null,
        )

        try {
            browse.setPluginUiAvailable(true)
            val rejected = assertFailsWith<IllegalArgumentException> {
                browse.setSourceEnabledV2(sourceKey, true)
            }
            assertTrue(rejected.message!!.contains("No host-owned storage"))
            assertTrue(keyValues.accessedSessionKeys.isEmpty())
        } finally {
            manager.close()
            http.close()
        }
    }

    @Test
    fun uiAdapterImportsAllowlistedV2BrowserStorageWithoutCookies() = runTest {
        val keyValues = SessionAccessTrackingKeyValueStore()
        val storage = KeyValuePluginStorage(keyValues)
        val trust = KeyValuePluginTrustStore(keyValues)
        val http = HttpClient(MockEngine { error("Repository access is not expected") })
        val repositoryClient = ExtensionRepositoryClient(
            http,
            repositoryTrustPolicy = RepositoryTrustPolicies.UNSIGNED_DEVELOPER_COMPATIBILITY,
        )
        val manager = PluginManager(
            repositoryClient = repositoryClient,
            packageStore = InMemoryPluginPackageStore(),
            verifier = PluginVerifier(trust),
            runtimeFactory = NoopScriptPluginRuntimeFactory,
            environment = ScriptPluginEnvironment(
                network = PluginNetworkClient(
                    PluginHttpTransport { PluginHttpResponse(200, ByteArray(0), emptyMap()) },
                    storage,
                ),
                storage = storage,
            ),
            executionTierGate = null,
        )
        val sourceKey = SourceKey(2, "zh.bika", "8123456", 8_123_456L)
        val descriptor = SourceDescriptorV2(
            sourceKey = sourceKey,
            displayName = "哔咔漫画",
            languageTag = "zh",
            supportedContentKinds = setOf(ContentKind.IMAGE_SEQUENCE),
            capabilities = setOf(ExtensionCapability.CONTENT, ExtensionCapability.LOGIN),
            baseUrl = "https://manhuabika.com",
        )
        manager.installExtensionRuntimeV2(
            ImmutableExtensionPackageRuntimeV2(
                ExtensionPackageV2(
                    contractVersion = 2,
                    packageId = sourceKey.packageId,
                    version = "1.0.10",
                    displayName = "哔咔漫画",
                    sources = listOf(descriptor),
                ),
                listOf(
                    FailingLoginExtensionSource(
                        descriptor = descriptor,
                        webChallengeUserAgent = null,
                        webChallengeUrl = "https://manhuabika.com/",
                        webChallengeLocalStorageKeys = setOf("token", "nonce"),
                        requiredWebChallengeLocalStorageKeys = setOf("token", "nonce"),
                    ),
                ),
            ),
        )
        val browse = PluginBrowseAdapter(
            manager = manager,
            repositoryClient = repositoryClient,
            repositoryStore = KeyValueExtensionRepositoryStore(keyValues),
            pluginStorage = storage,
            keyValueStore = keyValues,
            trustStore = trust,
            requestBuilder = PluginRequestBuilder(storage, PluginUserAgentProvider { "android-webview-agent" }),
            packageSecurity = null,
        )

        try {
            browse.setPluginUiAvailable(true)
            val rejected = assertFailsWith<IllegalArgumentException> {
                browse.setSourceEnabledV2(sourceKey, true)
            }
            assertTrue(rejected.message!!.contains("No host-owned storage"))
            assertTrue(keyValues.accessedSessionKeys.isEmpty())
        } finally {
            manager.close()
            http.close()
        }
    }

    @Test
    fun uiAdapterRejectsCrossOriginV2WebChallengeUrl() = runTest {
        val keyValues = InMemoryPluginKeyValueStore()
        val storage = KeyValuePluginStorage(keyValues)
        val trust = KeyValuePluginTrustStore(keyValues)
        val http = HttpClient(MockEngine { error("Repository access is not expected") })
        val repositoryClient = ExtensionRepositoryClient(
            http,
            repositoryTrustPolicy = RepositoryTrustPolicies.UNSIGNED_DEVELOPER_COMPATIBILITY,
        )
        val manager = PluginManager(
            repositoryClient = repositoryClient,
            packageStore = InMemoryPluginPackageStore(),
            verifier = PluginVerifier(trust),
            runtimeFactory = NoopScriptPluginRuntimeFactory,
            environment = ScriptPluginEnvironment(
                network = PluginNetworkClient(
                    PluginHttpTransport { PluginHttpResponse(200, ByteArray(0), emptyMap()) },
                    storage,
                ),
                storage = storage,
            ),
            executionTierGate = null,
        )
        val sourceKey = SourceKey(2, "example.challenge", "example.challenge")
        val descriptor = SourceDescriptorV2(
            sourceKey = sourceKey,
            displayName = "Challenge fixture",
            languageTag = "en",
            supportedContentKinds = setOf(ContentKind.PLAIN_TEXT),
            capabilities = setOf(ExtensionCapability.CONTENT, ExtensionCapability.LOGIN),
            baseUrl = "https://source.example",
        )
        manager.installExtensionRuntimeV2(
            ImmutableExtensionPackageRuntimeV2(
                ExtensionPackageV2(
                    contractVersion = 2,
                    packageId = sourceKey.packageId,
                    version = "1.0.0",
                    displayName = "Challenge fixture",
                    sources = listOf(descriptor),
                ),
                listOf(
                    FailingLoginExtensionSource(
                        descriptor = descriptor,
                        webChallengeUserAgent = "fixture-agent",
                        webChallengeUrl = "https://evil.example/login.php",
                    ),
                ),
            ),
        )
        val browse = PluginBrowseAdapter(
            manager = manager,
            repositoryClient = repositoryClient,
            repositoryStore = KeyValueExtensionRepositoryStore(keyValues),
            pluginStorage = storage,
            keyValueStore = keyValues,
            trustStore = trust,
            packageSecurity = null,
        )

        try {
            browse.setPluginUiAvailable(true)
            browse.setSourceEnabledV2(sourceKey, true)
            val source = browse.state.value.sources.single { it.sourceKey == sourceKey }
            assertFailsWith<IllegalArgumentException> { browse.sourceWebChallenge(source.id) }
        } finally {
            manager.close()
            http.close()
        }
    }

    @Test
    fun genericBrowserChallengeRequiresPermissionBeforeReadingOrWritingSession() = runTest {
        val fixture = genericBrowserChallengeFixture(
            runtimePermissions = setOf(PluginRuntimePermission.EXECUTE_SCRIPT),
            browserSessionOrigins = setOf("https://source.example"),
        )
        try {
            fixture.manager.install(GENERIC_BROWSER_REPOSITORY, fixture.entry())
            fixture.manager.approveCurrentEventGrantReview(GENERIC_BROWSER_PLUGIN_ID, emptySet())
            fixture.browse.setPluginUiAvailable(true)

            assertFailsWith<IllegalArgumentException> {
                fixture.browse.sourceWebChallenge(GENERIC_BROWSER_SOURCE_ID)
            }
            assertFailsWith<IllegalArgumentException> {
                fixture.browse.importSourceWebChallengeSession(
                    sourceId = GENERIC_BROWSER_SOURCE_ID,
                    capability = SourceWebChallengeCapability(),
                    cookies = listOf(
                        dev.shinsou.kmp.contract.SourceCookie(
                            name = "session",
                            value = "blocked",
                            domain = "source.example",
                        ),
                    ),
                    userAgent = "fixture-agent",
                )
            }
            assertTrue(fixture.keyValues.accessedSessionKeys.isEmpty())
        } finally {
            fixture.manager.close()
            fixture.http.close()
        }
    }

    @Test
    fun genericBrowserChallengeRequiresDeclaredExactOrigin() = runTest {
        val emptyOrigins = genericBrowserChallengeFixture(
            runtimePermissions = setOf(
                PluginRuntimePermission.EXECUTE_SCRIPT,
                PluginRuntimePermission.BROWSER_CHALLENGE,
            ),
            browserSessionOrigins = emptySet(),
        )
        val crossOrigin = genericBrowserChallengeFixture(
            runtimePermissions = setOf(
                PluginRuntimePermission.EXECUTE_SCRIPT,
                PluginRuntimePermission.BROWSER_CHALLENGE,
            ),
            browserSessionOrigins = setOf("https://source.example"),
            challengeUrl = "https://evil.example/login",
        )
        try {
            emptyOrigins.manager.install(GENERIC_BROWSER_REPOSITORY, emptyOrigins.entry())
            emptyOrigins.manager.approveCurrentEventGrantReview(GENERIC_BROWSER_PLUGIN_ID, emptySet())
            emptyOrigins.browse.setPluginUiAvailable(true)
            assertFailsWith<IllegalArgumentException> {
                emptyOrigins.browse.sourceWebChallenge(GENERIC_BROWSER_SOURCE_ID)
            }

            crossOrigin.manager.install(GENERIC_BROWSER_REPOSITORY, crossOrigin.entry())
            crossOrigin.manager.approveCurrentEventGrantReview(GENERIC_BROWSER_PLUGIN_ID, emptySet())
            crossOrigin.browse.setPluginUiAvailable(true)
            assertFailsWith<IllegalArgumentException> {
                crossOrigin.browse.sourceWebChallenge(GENERIC_BROWSER_SOURCE_ID)
            }
        } finally {
            emptyOrigins.manager.close()
            emptyOrigins.http.close()
            crossOrigin.manager.close()
            crossOrigin.http.close()
        }
    }

    @Test
    fun browserChallengeCompatibilityIsLimitedToPreContractStoredMetadata() = runTest {
        val newInstall = genericBrowserChallengeFixture(
            runtimePermissions = null,
            browserSessionOrigins = setOf("https://source.example"),
        )
        assertFailsWith<IllegalArgumentException> {
            newInstall.manager.install(GENERIC_BROWSER_REPOSITORY, newInstall.entry())
        }
        assertTrue(newInstall.packageStore.list().isEmpty())

        val legacyAllowed = genericBrowserChallengeFixture(
            runtimePermissions = null,
            browserSessionOrigins = emptySet(),
            originPolicyVersion = null,
            legacyStorageMigrationAllowed = true,
        )
        val legacyDenied = genericBrowserChallengeFixture(
            runtimePermissions = null,
            browserSessionOrigins = emptySet(),
            originPolicyVersion = null,
            legacyStorageMigrationAllowed = false,
        )
        try {
            listOf(legacyAllowed, legacyDenied).forEach { fixture ->
                val bytes = GENERIC_BROWSER_SCRIPT.encodeToByteArray()
                val hash = Sha256.hex(bytes)
                fixture.packageStore.put(
                    StoredPlugin(
                        InstalledPluginMetadata(
                            manifest = fixture.manifest(),
                            repositoryBaseUrl = GENERIC_BROWSER_REPOSITORY.baseUrl,
                            installedSha256 = hash,
                            legacyTrustOnInstall = true,
                            legacyStorageMigrationAllowed = fixture.legacyStorageMigrationAllowed,
                        ),
                        bytes,
                    ),
                )
                fixture.manager.loadInstalled()
                assertFalse(fixture.manager.hasExecutionApproval(GENERIC_BROWSER_PLUGIN_ID))
                assertFailsWith<IllegalArgumentException> {
                    fixture.manager.approveCurrentEventGrantReview(GENERIC_BROWSER_PLUGIN_ID, emptySet())
                }
                assertNull(fixture.manager.source(GENERIC_BROWSER_SOURCE_ID))
            }
            assertFalse(legacyAllowed.manager.authorizeWebChallenge(GENERIC_BROWSER_SOURCE_ID))
            assertFalse(legacyDenied.manager.authorizeWebChallenge(GENERIC_BROWSER_SOURCE_ID))
        } finally {
            newInstall.manager.close()
            newInstall.http.close()
            legacyAllowed.manager.close()
            legacyAllowed.http.close()
            legacyDenied.manager.close()
            legacyDenied.http.close()
        }
    }

    @Test
    fun uiAdapterRefreshAndInstallBuildsSourceProjectionWithoutRefetchingIndex() = runTest {
        val fixture = uiAdapterFixture()
        val browse = fixture.browse

        browse.refresh()
        assertEquals(1, fixture.indexRequestCount())
        assertEquals("Test Repository", browse.state.value.repositories.single().name)
        assertFalse(browse.state.value.extensions.single().installed)
        browse.installExtension("all.test")
        fixture.manager.setPluginUiAvailable(true)
        assertEquals(1, fixture.indexRequestCount(), "install must reuse its fetched index when rebuilding UI state")
        assertTrue(browse.state.value.extensions.single().installed)
        assertTrue(browse.state.value.extensions.single().trusted)
        val sourceSettings = browse.state.value.sources.single()
        assertEquals("https://source.example", sourceSettings.baseUrl)
        assertTrue(sourceSettings.supportsLogin)
        assertEquals("zh-TW", sourceSettings.preferences.first { it.key == "language" }.value)
        assertEquals(
            listOf("zh-TW", "en"),
            sourceSettings.preferences.first { it.key == "language" }.choiceValues,
        )
        val proxyPreference = sourceSettings.preferences.first {
            it.key == ConfiguredPluginProxyResolver.SOURCE_PROXY_PREFERENCE
        }
        assertEquals("global", proxyPreference.value)
        assertEquals(
            listOf("Follow global", "Force enable", "Force disable"),
            proxyPreference.choices,
        )
        assertEquals(listOf("global", "on", "off"), proxyPreference.choiceValues)
        assertEquals(
            listOf(BrowseFilter.Select("Genre", listOf("All", "Action"), 0)),
            sourceSettings.filters,
        )
        // Legacy UI rows intentionally do not expose a SourceKey. Resolve the backing view
        // through the manager so the assertion still reads the host-derived exact namespace.
        assertNotNull(fixture.manager.storageForSource(123))
        assertFailsWith<IllegalArgumentException> {
            browse.sourceWebChallenge(123)
        }
    }

    @Test
    fun uiAdapterSaveSourcePreferencesPersistsLanguageAndRefreshesSnapshot() = runTest {
        val fixture = uiAdapterFixture()
        val browse = fixture.browse
        val sourceStorage = fixture.refreshAndInstallTestExtension()

        browse.saveSourcePreferences(123, mapOf("language" to "en", "show_nsfw" to "true"))
        assertEquals("en", sourceStorage.getPreference(123, "language"))
        assertEquals("en", browse.state.value.sources.single().preferences.first { it.key == "language" }.value)
    }

    @Test
    fun uiAdapterNormalizesSourceProxyPreferenceValues() = runTest {
        val fixture = uiAdapterFixture()
        val browse = fixture.browse
        val sourceStorage = fixture.refreshAndInstallTestExtension()

        browse.saveSourcePreferences(
            123,
            mapOf(ConfiguredPluginProxyResolver.SOURCE_PROXY_PREFERENCE to " ON "),
        )
        assertEquals(
            "on",
            sourceStorage.getPreference(123, ConfiguredPluginProxyResolver.SOURCE_PROXY_PREFERENCE),
        )
        assertEquals(
            "on",
            browse.state.value.sources.single().preferences.first {
                it.key == ConfiguredPluginProxyResolver.SOURCE_PROXY_PREFERENCE
            }.value,
        )
    }

    @Test
    fun uiAdapterLoginRequestFailureAndSuccessKeepCredentialStorageConsistent() = runTest {
        val fixture = uiAdapterFixture()
        val browse = fixture.browse
        val sourceStorage = fixture.refreshAndInstallTestExtension()
        val loginRequests = fixture.loginRequests

        assertTrue(loginRequests.request(123, "Test Source", "Account required"))
        assertEquals(
            listOf(SourceLoginRequest(123, "Test Source", "Account required")),
            browse.loginRequests.value,
        )
        val failedLogin = browse.saveSourceCredentialsResult(123, "alice", "wrong")
        assertFalse(failedLogin.succeeded)
        assertEquals("帳號或密碼錯誤", failedLogin.errorMessage)
        assertEquals(null, sourceStorage.getCredential(123))
        assertEquals(1, browse.loginRequests.value.size)
        assertTrue(browse.saveSourceCredentials(123, "alice", "secret"))
        assertEquals(PluginCredential("alice", "secret"), sourceStorage.getCredential(123))
        assertNull(browse.state.value.sources.single().credential)
        assertEquals("alice", browse.loadSourceSecrets(123).secrets.credential?.username)
        assertTrue(browse.loginRequests.value.isEmpty())
        assertTrue(loginRequests.request(123, "Test Source", null))
        browse.dismissSourceLoginRequest(123)
        assertTrue(browse.loginRequests.value.isEmpty())
    }

    @Test
    fun aCookieSetByHandStartsANewCookieSession() = runTest {
        val fixture = uiAdapterFixture()
        val sourceStorage = fixture.refreshAndInstallTestExtension()
        val before = sourceStorage.cookieSession(123)
        // A cookie-file import, perhaps of another account: a request begun before it never overwrites it.
        fixture.browse.setSourceCookie(123, dev.shinsou.kmp.contract.SourceCookie("sid", "account-b", ".source.example"))
        assertTrue(sourceStorage.cookieSession(123) != before)
        assertFalse(sourceStorage.setCookieInSession(123, before, PluginCookie("sid", "account-a", "source.example")))
        // Deleting one by hand moves the session on too: a response begun before never brings it back.
        val beforeDelete = sourceStorage.cookieSession(123)
        fixture.browse.deleteSourceCookie(123, "sid", ".source.example")
        assertTrue(sourceStorage.getCookies(123).none { it.name == "sid" })
        assertFalse(sourceStorage.setCookieInSession(123, beforeDelete, PluginCookie("sid", "account-b", "source.example")))
    }

    @Test
    fun aCookieSetByHandAndClearedBeforeItsSessionMovesOnIsNoSuccess() = runTest {
        var signOutBeforeMovingOn = true
        val fixture = uiAdapterFixture { storage ->
            // Another instance signs the source out just after the cookie was written.
            SignOutBeforeSessionMovesOn(storage, storage as SourceKeyPluginStorage) { signOutBeforeMovingOn }
        }
        val real = fixture.refreshAndInstallTestExtension()
        assertFailsWith<IllegalStateException> {
            fixture.browse.setSourceCookie(123, dev.shinsou.kmp.contract.SourceCookie("sid", "account-b", ".source.example"))
        }
        assertTrue(real.getCookies(123).isEmpty(), "the sign-out stays: ${real.getCookies(123)}")
        val keyValues = assertNotNull(fixture.keyValues)
        assertNull(keyValues.getString("source.123.signed-in"), "this edit never marks the source signed in")

        signOutBeforeMovingOn = false
        fixture.browse.setSourceCookie(123, dev.shinsou.kmp.contract.SourceCookie("sid", "account-b", ".source.example"))
        assertEquals(listOf("account-b"), real.getCookies(123).map { it.value })
        assertEquals("1", keyValues.getString("source.123.signed-in"))
    }

    @Test
    fun aSignInStartsANewCookieSessionAndKeepsTheJar() = runTest {
        val fixture = uiAdapterFixture()
        val browse = fixture.browse
        val sourceStorage = fixture.refreshAndInstallTestExtension()
        sourceStorage.setCookie(123, PluginCookie("sid", "account-a", "source.example"))
        val before = sourceStorage.cookieSession(123)
        // A request begun while the sign-in runs takes the session it is in.
        var during: String? = null
        fixture.runtimeFactory.duringLogin = { during = sourceStorage.cookieSession(123) }
        // Signing in as another account without signing out first: a request begun before it
        // (holding [before]) never sends, nor changes, what the sign-in stores.
        assertTrue(browse.saveSourceCredentials(123, "alice", "secret"))
        val signedIn = sourceStorage.cookieSession(123)
        assertTrue(signedIn != before)
        // Nor does one begun while it ran: the sign-in done, the session moved on again.
        assertNotNull(during)
        assertTrue(during != before && during != signedIn)
        assertFalse(sourceStorage.setCookieInSession(123, during!!, PluginCookie("sid", "refreshed-a", "source.example")))
        assertEquals(listOf("account-a"), sourceStorage.getCookies(123).map { it.value })
        assertFalse(sourceStorage.setCookieInSession(123, before, PluginCookie("sid", "stale", "source.example")))
        // A failed sign-in also starts one, and ends with another: what a request begun while it
        // ran holds is no session any more. The cookies stay.
        during = null
        assertFalse(browse.saveSourceCredentialsResult(123, "alice", "wrong").succeeded)
        assertTrue(sourceStorage.cookieSession(123) != signedIn)
        assertNotNull(during)
        assertFalse(sourceStorage.setCookieInSession(123, during!!, PluginCookie("sid", "half-signed-in", "source.example")))
        assertEquals(listOf("account-a"), sourceStorage.getCookies(123).map { it.value })
    }

    @Test
    fun anOlderSignInEndingNeverMovesANewerOnesSessionOn() = runTest {
        val fixture = uiAdapterFixture()
        val sourceStorage = fixture.refreshAndInstallTestExtension()
        // Another instance begins its own sign-in while this one waits for the source.
        var newer: String? = null
        fixture.runtimeFactory.duringLogin = { newer = sourceStorage.renewCookieSession(123) }
        assertFalse(fixture.browse.saveSourceCredentialsResult(123, "alice", "wrong").succeeded)
        // The older attempt ended without moving the newer one's session on: its login answer still stores.
        assertEquals(assertNotNull(newer), sourceStorage.cookieSession(123))
        assertTrue(sourceStorage.setCookieInSession(123, newer!!, PluginCookie("sid", "account-b", "source.example")))
    }

    @Test
    fun anOlderSignInFailingNeverRollsBackANewerOnesCredential() = runTest {
        val fixture = uiAdapterFixture()
        val sourceStorage = fixture.refreshAndInstallTestExtension()
        sourceStorage.setCredential(123, PluginCredential("before", "old"))
        // Another instance signs in (its session, its credential) while this attempt waits for the source.
        fixture.runtimeFactory.duringLogin = {
            val newer = sourceStorage.renewCookieSession(123)
            assertTrue(sourceStorage.setCredentialInCookieSession(123, newer, PluginCredential("bob", "right")))
        }
        assertFalse(fixture.browse.saveSourceCredentialsResult(123, "alice", "wrong").succeeded)
        // The refused older attempt puts nothing back over the newer sign-in's credential.
        assertEquals(PluginCredential("bob", "right"), sourceStorage.getCredential(123))
        // Nor does an older attempt the source accepts: its credential is never stored over the newer one,
        // and it is not reported signed in.
        fixture.runtimeFactory.duringLogin = {
            val newer = sourceStorage.renewCookieSession(123)
            assertTrue(sourceStorage.setCredentialInCookieSession(123, newer, PluginCredential("dave", "right")))
        }
        assertFalse(fixture.browse.saveSourceCredentialsResult(123, "alice", "secret").succeeded)
        assertEquals(PluginCredential("dave", "right"), sourceStorage.getCredential(123))
        // An attempt that still owns its session stores its credential.
        fixture.runtimeFactory.duringLogin = {}
        assertTrue(fixture.browse.saveSourceCredentialsResult(123, "alice", "secret").succeeded)
        assertEquals(PluginCredential("alice", "secret"), sourceStorage.getCredential(123))
    }

    @Test
    fun theSourceSignsInWithTheSessionItsAttemptOwns() = runTest {
        val fixture = uiAdapterFixture()
        val sourceStorage = fixture.refreshAndInstallTestExtension()
        var carried: String? = null
        var current: String? = null
        fixture.runtimeFactory.duringLogin = {
            carried = currentCoroutineContext()[PluginSignInSession]?.session
            current = sourceStorage.cookieSession(123)
        }
        assertTrue(fixture.browse.saveSourceCredentialsResult(123, "alice", "secret").succeeded)
        assertEquals(assertNotNull(current), carried, "the login runs with the session the attempt's opening renewal began")
    }

    @Test
    fun aSignInSupersededAsItEndsIsNoSuccess() = runTest {
        var supersede = true
        val fixture = uiAdapterFixture { storage ->
            // Another instance moves the session on just before this attempt's closing renewal.
            SignOutBeforeSessionMovesOn(storage, storage as SourceKeyPluginStorage) { supersede }
        }
        fixture.refreshAndInstallTestExtension()
        assertFalse(fixture.browse.saveSourceCredentialsResult(123, "alice", "secret").succeeded)
        supersede = false
        assertTrue(fixture.browse.saveSourceCredentialsResult(123, "alice", "secret").succeeded)
    }

    @Test
    fun aCredentialIsWrittenOnlyInItsOwnCookieSession() = runTest {
        val storage = KeyValuePluginStorage(InMemoryPluginKeyValueStore())
        val owned = storage.renewCookieSession(9)
        assertTrue(storage.setCredentialInCookieSession(9, owned, PluginCredential("a", "1")))
        val newer = storage.renewCookieSession(9)
        assertFalse(storage.setCredentialInCookieSession(9, owned, null))
        assertEquals(PluginCredential("a", "1"), storage.getCredential(9))
        assertTrue(storage.setCredentialInCookieSession(9, newer, null))
        assertNull(storage.getCredential(9))
        val exact = BoundPluginStorage(storage, SourceKey.fromLegacy("package.cred", 10L), allowLegacyMigration = true)
        val exactOwned = exact.renewCookieSession(10)
        exact.renewCookieSession(10)
        assertFalse(exact.setCredentialInCookieSession(10, exactOwned, PluginCredential("x", "y")))
        assertNull(exact.getCredential(10))
    }

    @Test
    fun aRefusedSignInPutsBackOnlyTheCredentialLastVerified() = runTest {
        val storage = KeyValuePluginStorage(InMemoryPluginKeyValueStore())
        storage.setCredential(9, PluginCredential("verified", "1"))
        // Attempt A stages what was typed; attempt B (another instance's) begins before A is answered.
        val a = storage.renewCookieSession(9)
        assertTrue(storage.stageCredentialInCookieSession(9, a, PluginCredential("typed-a", "?")))
        val b = storage.renewCookieSession(9)
        assertFalse(storage.stageCredentialInCookieSession(9, a, PluginCredential("late-a", "?")))
        assertTrue(storage.stageCredentialInCookieSession(9, b, PluginCredential("typed-b", "?")))
        assertEquals(PluginCredential("typed-b", "?"), storage.getCredential(9), "the source reads the staged one")
        assertEquals(PluginCredential("verified", "1"), storage.getVerifiedCredential(9), "the mark follows the verified one")
        // A superseded attempt takes nothing back; B, refused, puts back the verified one, never A's.
        assertFalse(storage.unstageCredentialInCookieSession(9, a))
        assertTrue(storage.unstageCredentialInCookieSession(9, b))
        assertEquals(PluginCredential("verified", "1"), storage.getCredential(9))
        // A verified write ends staging: nothing is put back over it.
        val c = storage.renewCookieSession(9)
        assertTrue(storage.stageCredentialInCookieSession(9, c, PluginCredential("typed-c", "?")))
        assertTrue(storage.setCredentialInCookieSession(9, c, PluginCredential("typed-c", "?")))
        assertFalse(storage.unstageCredentialInCookieSession(9, c), "nothing put back, so nothing to reconcile")
        assertEquals(PluginCredential("typed-c", "?"), storage.getCredential(9))
        // With no credential before, a refused one leaves none.
        val none = KeyValuePluginStorage(InMemoryPluginKeyValueStore())
        val d = none.renewCookieSession(9)
        assertTrue(none.stageCredentialInCookieSession(9, d, PluginCredential("typed-d", "?")))
        assertNull(none.getVerifiedCredential(9), "an attempt in progress is no sign-in")
        assertTrue(none.unstageCredentialInCookieSession(9, d))
        assertNull(none.getCredential(9))
        // A cookie-only change (another instance's) moves the session on: the refused attempt still
        // puts back the credential it staged over, and nothing once a newer attempt staged its own.
        val moved = KeyValuePluginStorage(InMemoryPluginKeyValueStore())
        moved.setCredential(9, PluginCredential("verified", "1"))
        val g = moved.renewCookieSession(9)
        assertTrue(moved.stageCredentialInCookieSession(9, g, PluginCredential("typed-g", "?")))
        moved.renewCookieSession(9)
        assertTrue(moved.unstageCredentialInCookieSession(9, g))
        assertEquals(PluginCredential("verified", "1"), moved.getCredential(9))
        val h = moved.renewCookieSession(9)
        assertTrue(moved.stageCredentialInCookieSession(9, h, PluginCredential("typed-h", "?")))
        val i = moved.renewCookieSession(9)
        assertTrue(moved.stageCredentialInCookieSession(9, i, PluginCredential("typed-i", "?")))
        assertFalse(moved.unstageCredentialInCookieSession(9, h))
        assertEquals(PluginCredential("typed-i", "?"), moved.getCredential(9))
        moved.renewCookieSession(9)
        assertTrue(moved.unstageCredentialInCookieSession(9, i))
        assertEquals(PluginCredential("verified", "1"), moved.getCredential(9))
        // The exact scope does the same, the legacy credential being the one a read would give.
        val shared = KeyValuePluginStorage(InMemoryPluginKeyValueStore())
        shared.setCredential(10, PluginCredential("legacy", "1"))
        val exact = BoundPluginStorage(shared, SourceKey.fromLegacy("package.cred", 10L), allowLegacyMigration = true)
        val e = exact.renewCookieSession(10)
        assertTrue(exact.stageCredentialInCookieSession(10, e, PluginCredential("typed-e", "?")))
        assertEquals(PluginCredential("legacy", "1"), exact.getVerifiedCredential(10))
        val f = exact.renewCookieSession(10)
        // Superseded before the newer attempt staged anything: e still puts back what it staged over.
        assertTrue(exact.unstageCredentialInCookieSession(10, e))
        assertEquals(PluginCredential("legacy", "1"), exact.getCredential(10))
        assertTrue(exact.stageCredentialInCookieSession(10, f, PluginCredential("typed-f", "?")))
        assertTrue(exact.unstageCredentialInCookieSession(10, f))
        assertEquals(PluginCredential("legacy", "1"), exact.getCredential(10))
        assertTrue(exact.stageCredentialInCookieSession(10, f, PluginCredential("typed-x", "?")))
        val afterCookieChange = exact.renewCookieSession(10)
        assertTrue(exact.unstageCredentialInCookieSession(10, f), "put back after a cookie-only renewal")
        assertEquals(PluginCredential("legacy", "1"), exact.getCredential(10))
        val f2 = afterCookieChange
        assertTrue(exact.stageCredentialInCookieSession(10, f2, PluginCredential("typed-g", "?")))
        assertTrue(exact.setCredentialInCookieSession(10, f2, PluginCredential("typed-g", "?")))
        assertFalse(exact.unstageCredentialInCookieSession(10, f2))
        assertEquals(PluginCredential("typed-g", "?"), exact.getCredential(10), "a verified one stays")
    }

    @Test
    fun anOlderSignInNeverTakesANewerOnesSignedInMark() = runTest {
        val fixture = uiAdapterFixture { storage ->
            // Another instance signs in as another account just after this attempt stored its credential.
            NewerSignInAfterCredentialStored(storage, storage as SourceKeyPluginStorage)
        }
        val real = fixture.refreshAndInstallTestExtension()
        val keyValues = assertNotNull(fixture.keyValues)
        assertFalse(fixture.browse.saveSourceCredentialsResult(123, "alice", "secret").succeeded)
        assertEquals(PluginCredential("bob", "newer"), real.getCredential(123))
        assertEquals("1", keyValues.getString("source.123.signed-in"), "the newer sign-in's mark stays")
    }

    @Test
    fun aSignOutNeverClearsASignInThatBeganAfterIt() = runTest {
        var signInDuringSignOut = false
        val fixture = uiAdapterFixture { storage ->
            NewerSignInAfterRenewal(storage, storage as SourceKeyPluginStorage) { signInDuringSignOut }
        }
        val real = fixture.refreshAndInstallTestExtension()
        val keyValues = assertNotNull(fixture.keyValues)
        assertTrue(fixture.browse.saveSourceCredentialsResult(123, "alice", "secret").succeeded)
        signInDuringSignOut = true
        // Not signed out: the caller is told, and reloads what is stored.
        assertFailsWith<IllegalStateException> { fixture.browse.logoutSource(123) }
        assertEquals(PluginCredential("bob", "newer"), real.getCredential(123), "the newer sign-in's credential stays")
        assertEquals("1", keyValues.getString("source.123.signed-in"))
        // The source signs out in the session the sign-out began.
        signInDuringSignOut = false
        var carried: String? = null
        var current: String? = null
        fixture.runtimeFactory.duringLogout = {
            carried = currentCoroutineContext()[PluginSignInSession]?.session
            current = real.cookieSession(123)
        }
        fixture.browse.logoutSource(123)
        assertEquals(assertNotNull(current), carried)
        // It ends with a new session: a request begun in the sign-out's (another instance's) stores nothing after it.
        assertTrue(real.cookieSession(123) != carried)
        assertFalse(real.setCookieInSession(123, carried!!, PluginCookie("sid", "account-a", "source.example")))
    }

    @Test
    fun aWithdrawnMarkComesBackForASignInThatLandedMeanwhile() = runTest {
        val fixture = uiAdapterFixture { storage ->
            SignOutThenNewerSignIn(storage, storage as SourceKeyPluginStorage)
        }
        val real = fixture.refreshAndInstallTestExtension()
        val keyValues = assertNotNull(fixture.keyValues)
        assertFalse(fixture.browse.saveSourceCredentialsResult(123, "alice", "secret").succeeded)
        assertEquals(PluginCredential("bob", "newer"), real.getCredential(123))
        assertEquals("1", keyValues.getString("source.123.signed-in"), "the newer sign-in is not shown signed out")
    }

    @Test
    fun aSignOutsMarkFollowsASignInThatLandsAsItIsWithdrawn() = runTest {
        val fixture = uiAdapterFixture { storage ->
            SignInAfterSignOutRead(storage, storage as SourceKeyPluginStorage)
        }
        val real = fixture.refreshAndInstallTestExtension()
        val keyValues = assertNotNull(fixture.keyValues)
        assertTrue(fixture.browse.saveSourceCredentialsResult(123, "alice", "secret").succeeded)
        fixture.browse.logoutSource(123)
        assertEquals(PluginCredential("bob", "newer"), real.getCredential(123))
        assertEquals("1", keyValues.getString("source.123.signed-in"), "the newer sign-in is not shown signed out")
    }

    @Test
    fun aSignOutNeverWithdrawsTheMarkOfABrowserSignInAfterIt() = runTest {
        var keyValues: PluginKeyValueStoreForTest? = null
        val fixture = uiAdapterFixture { storage ->
            BrowserSignInAfterClear(storage, storage as SourceKeyPluginStorage) { sourceId, real ->
                // A browser sign-in (cookies alone, another instance's): its own session, then its mark.
                real.renewCookieSession(sourceId)
                checkNotNull(keyValues).putString("source.$sourceId.signed-in", "1")
            }
        }
        val real = fixture.refreshAndInstallTestExtension()
        keyValues = PluginKeyValueStoreForTest(assertNotNull(fixture.keyValues))
        assertTrue(fixture.browse.saveSourceCredentialsResult(123, "alice", "secret").succeeded)
        // The newer sign-in began before the sign-out ended its session: the sign-out reports it did not finish.
        assertFailsWith<IllegalStateException> { fixture.browse.logoutSource(123) }
        assertNull(real.getCredential(123))
        assertEquals("1", assertNotNull(fixture.keyValues).getString("source.123.signed-in"), "the browser sign-in stays shown")
    }

    @Test
    fun aCancelledSignOutStillEndsItsSession() = runTest {
        val fixture = uiAdapterFixture()
        val real = fixture.refreshAndInstallTestExtension()
        assertTrue(fixture.browse.saveSourceCredentialsResult(123, "alice", "secret").succeeded)
        var during: String? = null
        val entered = kotlinx.coroutines.CompletableDeferred<Unit>()
        // The dialog closes while the source signs out.
        fixture.runtimeFactory.duringLogout = {
            during = real.cookieSession(123)
            entered.complete(Unit)
            kotlinx.coroutines.awaitCancellation()
        }
        val signOut = launch { fixture.browse.logoutSource(123) }
        entered.await()
        signOut.cancelAndJoin()
        assertTrue(real.cookieSession(123) != assertNotNull(during))
        assertFalse(real.setCookieInSession(123, during!!, PluginCookie("sid", "account-a", "source.example")))
    }

    @Test
    fun aSourceSignOutFailureStaysTheOneReportedWhenEndingTheSessionFailsToo() = runTest {
        var failRenewal = false
        val fixture = uiAdapterFixture { storage -> FailingSessionRenewal(storage, storage as SourceKeyPluginStorage) { failRenewal } }
        fixture.refreshAndInstallTestExtension()
        assertTrue(fixture.browse.saveSourceCredentialsResult(123, "alice", "secret").succeeded)
        fixture.runtimeFactory.duringLogout = {
            failRenewal = true
            throw IllegalStateException("the source could not sign out")
        }
        val failure = assertFailsWith<IllegalStateException> { fixture.browse.logoutSource(123) }
        assertEquals("the source could not sign out", failure.message)
        assertTrue(failure.suppressedExceptions.any { it.message == "storage could not renew" }, "the session failure is kept with it")
    }

    @Test
    fun aSourceSignOutFailureStaysTheOneReportedWhenClearingTheCredentialFailsToo() = runTest {
        var failClear = false
        val fixture = uiAdapterFixture { storage -> FailingCredentialClear(storage, storage as SourceKeyPluginStorage) { failClear } }
        val real = fixture.refreshAndInstallTestExtension()
        assertTrue(fixture.browse.saveSourceCredentialsResult(123, "alice", "secret").succeeded)
        val signedIn = real.cookieSession(123)
        fixture.runtimeFactory.duringLogout = {
            failClear = true
            throw IllegalStateException("the source could not sign out")
        }
        val failure = assertFailsWith<IllegalStateException> { fixture.browse.logoutSource(123) }
        assertEquals("the source could not sign out", failure.message)
        assertTrue(failure.suppressedExceptions.any { it.message == "storage could not clear" })
        assertTrue(real.cookieSession(123) != signedIn, "the session is ended all the same")
    }

    @Test
    fun aVerifiedCredentialStoredBeforeItsWriteFailedIsASignIn() = runTest {
        val fixture = uiAdapterFixture { storage -> CommitThenFail(storage, storage as SourceKeyPluginStorage) }
        val real = fixture.refreshAndInstallTestExtension()
        // Its time ran out after the record was committed: what is stored is what was verified.
        assertTrue(fixture.browse.saveSourceCredentialsResult(123, "alice", "secret").succeeded)
        assertEquals(PluginCredential("alice", "secret"), real.getCredential(123))
        assertEquals("1", assertNotNull(fixture.keyValues).getString("source.123.signed-in"))
    }

    @Test
    fun theSettingsShowAndMarkOnlyAVerifiedCredential() = runTest {
        val fixture = uiAdapterFixture()
        val real = fixture.refreshAndInstallTestExtension()
        // Another instance's sign-in is under way: what it typed is staged, not yet verified.
        val attempt = real.renewCookieSession(123)
        assertTrue(real.stageCredentialInCookieSession(123, attempt, PluginCredential("typed", "?")))
        val secrets = fixture.browse.loadSourceSecrets(123)
        assertNull(secrets.secrets.credential, "an attempt still under way is not shown")
        assertNull(assertNotNull(fixture.keyValues).getString("source.123.signed-in"), "nor marked signed in")
    }

    @Test
    fun aCookieEditKeepsItsOwnFailureWhenEndingTheSessionFailsToo() = runTest {
        var failing = false
        val fixture = uiAdapterFixture { storage -> FailingCookieEdit(storage, storage as SourceKeyPluginStorage) { failing } }
        fixture.refreshAndInstallTestExtension()
        failing = true
        val failure = assertFailsWith<IllegalStateException> {
            fixture.browse.setSourceCookie(123, dev.shinsou.kmp.contract.SourceCookie("sid", "account-b", ".source.example"))
        }
        assertEquals("storage could not store the cookie", failure.message)
        assertTrue(failure.suppressedExceptions.any { it.message == "storage could not renew" })
    }

    @Test
    fun aSignOutStartsANewCookieSession() = runTest {
        val fixture = uiAdapterFixture()
        val real = fixture.refreshAndInstallTestExtension()
        assertTrue(fixture.browse.saveSourceCredentialsResult(123, "alice", "secret").succeeded)
        val signedIn = real.cookieSession(123)
        fixture.browse.logoutSource(123)
        // A sign-in still under way (another instance's) can no longer store its credential.
        assertTrue(real.cookieSession(123) != signedIn)
        assertFalse(real.setCredentialInCookieSession(123, signedIn, PluginCredential("alice", "secret")))
        assertNull(real.getCredential(123))
    }

    @Test
    fun aSignInSignedOutAsItEndsLeavesNoSignedInMark() = runTest {
        var signOut = true
        val fixture = uiAdapterFixture { storage ->
            // Another instance signs the source out just after this attempt stored its credential.
            SignOutAfterCredentialStored(storage, storage as SourceKeyPluginStorage) { signOut }
        }
        val real = fixture.refreshAndInstallTestExtension()
        val keyValues = assertNotNull(fixture.keyValues)
        assertFalse(fixture.browse.saveSourceCredentialsResult(123, "alice", "secret").succeeded)
        assertNull(real.getCredential(123))
        assertNull(keyValues.getString("source.123.signed-in"), "the sign-out's mark stays")
        signOut = false
        assertTrue(fixture.browse.saveSourceCredentialsResult(123, "alice", "secret").succeeded)
        assertEquals("1", keyValues.getString("source.123.signed-in"))
    }

    @Test
    fun uiAdapterBrowseAndThumbnailLoadingUseScopedContentPlane() = runTest {
        val fixture = uiAdapterFixture()
        val browse = fixture.browse
        fixture.refreshAndInstallTestExtension()

        val result = browse.browseSource(123, page = 1)
        assertEquals(0, fixture.runtimeFactory.runtime?.popularPage)
        assertEquals("Fixture Manga", result.items.single().title)
        assertEquals("https://source.example/covers/one.jpg", result.items.single().thumbnailUrl)
        assertEquals(
            "fixture-image",
            assertNotNull(
                browse.loadPluginThumbnail(
                    sourceId = result.items.single().sourceId,
                    url = requireNotNull(result.items.single().thumbnailUrl),
                    headers = result.items.single().thumbnailHeaders,
                ),
            ).decodeToString(),
            "browse covers must pass through the source-scoped, credential-free content plane",
        )
        assertNull(
            browse.loadPluginThumbnail(
                sourceId = result.items.single().sourceId,
                url = "https://source.example/html-cover",
            ),
            "a successful HTML error page must not be handed to the cover image decoder",
        )
    }

    @Test
    fun uiAdapterLatestUpdatesUsePopularPageProjection() = runTest {
        val fixture = uiAdapterFixture()
        val browse = fixture.browse
        fixture.refreshAndInstallTestExtension()

        val latest = browse.browseSourceLatest(123, page = 2)
        assertEquals(1, fixture.runtimeFactory.runtime?.popularPage)
        assertEquals("Fixture Manga", latest.items.single().title)
    }

    @Test
    fun uiAdapterSearchForwardsQueryFiltersAndPage() = runTest {
        val fixture = uiAdapterFixture()
        val browse = fixture.browse
        fixture.refreshAndInstallTestExtension()

        val appliedFilters = listOf(BrowseFilter.Select("Genre", listOf("All", "Action"), 1))
        browse.browseSource(123, query = "needle", page = 3, filters = appliedFilters)
        assertEquals(2, fixture.runtimeFactory.runtime?.searchPage)
        assertEquals("needle", fixture.runtimeFactory.runtime?.searchQuery)
        assertEquals(
            listOf(Filter.Select("Genre", listOf("All", "Action"), 1)),
            fixture.runtimeFactory.runtime?.searchFilters,
        )
        browse.browseSource(123, query = "", page = 1, filters = appliedFilters)
        assertEquals("", fixture.runtimeFactory.runtime?.searchQuery)
        assertEquals(0, fixture.runtimeFactory.runtime?.searchPage)
    }

    @Test
    fun uiAdapterSourceCookieSignInKeepsReaderImagesLazy() = runTest {
        val fixture = uiAdapterFixture()
        val browse = fixture.browse
        fixture.refreshAndInstallTestExtension()

        browse.setSourceCookie(
            123,
            dev.shinsou.kmp.contract.SourceCookie("session", "abc", ".images.example"),
        )
        assertTrue(browse.state.value.sources.single().cookies.isEmpty())
        assertEquals("session", browse.loadSourceSecrets(123).secrets.cookies.single().name)
        // The sources list shows the sign-in without opening protected storage.
        assertTrue(browse.state.value.sources.single().signedIn)
        val content = PluginContentAdapter(
            manager = fixture.manager,
            chapterResolver = PluginReaderChapterResolver { _, _ ->
                PluginReaderChapterReference(123, SChapter("https://source.example/chapter/1", "Chapter 1"))
            },
            requestBuilder = PluginRequestBuilder(fixture.storage, PluginUserAgentProvider { "fixture-agent" }),
        )
        val reader = content.loadReaderChapter(10, 20)
        val pendingPage = reader.pages.single()
        // Remote plugin URLs stay inert until the host-owned, policy-checked lazy resolver runs.
        val page = assertNotNull(pendingPage.imageResolver).invoke()
        assertTrue(page.imageUrl.isEmpty())
        assertEquals("fixture-image", assertNotNull(page.imageBytes).decodeToString())
        assertEquals("https://source.example/chapter/1", reader.referer)
        assertTrue(page.headers.isEmpty())

        fixture.runtimeFactory.runtime?.viewerPage = true
        val viewerReader = content.loadReaderChapter(10, 20)
        assertEquals(
            null,
            fixture.runtimeFactory.runtime?.lastResolvedImagePage,
            "viewer URL resolution must remain lazy while the chapter opens",
        )
        val viewerPage = assertNotNull(viewerReader.pages.single().imageResolver).invoke()
        assertEquals("fixture-image", assertNotNull(viewerPage.imageBytes).decodeToString())
        assertEquals("/viewer/one", fixture.runtimeFactory.runtime?.lastResolvedImagePage)
    }

    @Test
    fun uiAdapterCookieMutationsOnlyAffectProtectedSecrets() = runTest {
        val fixture = uiAdapterFixture()
        val browse = fixture.browse
        fixture.refreshAndInstallTestExtension()
        browse.setSourceCookie(
            123,
            dev.shinsou.kmp.contract.SourceCookie("session", "abc", ".images.example"),
        )

        browse.deleteSourceCookie(123, "session", ".images.example")
        assertTrue(browse.loadSourceSecrets(123).secrets.cookies.isEmpty())
        browse.setSourceCookie(123, dev.shinsou.kmp.contract.SourceCookie("one", "1", ".source.example"))
        browse.setSourceCookie(123, dev.shinsou.kmp.contract.SourceCookie("two", "2", ".source.example"))
        assertEquals(
            listOf("one", "two"),
            browse.loadSourceSecrets(123).secrets.cookies.map { it.name },
        )
        assertFailsWith<IllegalArgumentException> {
            browse.sourceWebChallenge(123)
        }
        browse.clearSourceCookies(123)
        assertTrue(browse.loadSourceSecrets(123).secrets.cookies.isEmpty())
    }

    @Test
    fun uiAdapterLogoutClearsCredentialAndSignedInState() = runTest {
        val fixture = uiAdapterFixture()
        val browse = fixture.browse
        fixture.refreshAndInstallTestExtension()
        browse.saveSourceCredentials(123, "alice", "secret")

        browse.logoutSource(123)
        assertTrue(fixture.runtimeFactory.runtime?.loggedOut == true)
        assertFalse(browse.state.value.sources.single().signedIn)
        assertEquals(null, fixture.storage.getCredential(123))
        assertEquals(null, browse.loadSourceSecrets(123).secrets.credential)
    }

    @Test
    fun uiAdapterTrustRevocationClosesRuntimeUntilRetrusted() = runTest {
        val fixture = uiAdapterFixture()
        val browse = fixture.browse
        fixture.refreshAndInstallTestExtension()

        browse.setSourceEnabled(123, false)
        assertFalse(browse.state.value.sources.single().enabled)
        val activeRuntime = assertNotNull(fixture.runtimeFactory.runtime)
        browse.setExtensionTrusted("all.test", false)
        assertFalse(browse.state.value.extensions.single().trusted)
        assertTrue(browse.state.value.extensions.single().installed)
        assertTrue(browse.state.value.sources.isEmpty())
        assertTrue(activeRuntime.closed)
        assertNull(fixture.manager.source(123L))
        assertFailsWith<IllegalArgumentException> { browse.browseSource(123L, page = 1) }

        browse.setExtensionTrusted("all.test", true)
        assertTrue(browse.state.value.extensions.single().trusted)
        assertEquals(123L, browse.state.value.sources.single().id)
        assertTrue(fixture.runtimeFactory.runtime !== activeRuntime)

        browse.uninstallExtension("all.test")
        assertTrue(browse.state.value.sources.isEmpty())
    }
}

private class UiAdapterFixture(
    val manager: PluginManager,
    val browse: PluginBrowseAdapter,
    val storage: KeyValuePluginStorage,
    val runtimeFactory: RecordingRuntimeFactory,
    val loginRequests: PluginLoginRequestCoordinator,
    val indexRequestCount: () -> Int,
    val keyValues: InMemoryPluginKeyValueStore? = null,
)

private suspend fun uiAdapterFixture(wrapStorage: (PluginStorage) -> PluginStorage = { it }): UiAdapterFixture {
    val index = """[{"id":"all.test","name":"Test","version":"1.0.0","versionCode":1,
        "lang":"all","nsfw":0,"runtimePermissions":["EXECUTE_SCRIPT","NETWORK","COOKIE_STORAGE","CREDENTIAL_ACCESS","LOGIN_PROMPT","FAVORITE_MUTATION","BROWSER_CHALLENGE"],"scriptUrl":"plugins/all.test.js","sources":[
        {"name":"Test Source","lang":"all","id":123,"baseUrl":"https://source.example",
         "contentOrigins":["https://source.example","https://images.example"],"originPolicyVersion":1}]}]"""
    var indexRequestCount = 0
    val engine = MockEngine { request ->
        when {
            request.url.encodedPath.endsWith("/repo.json") -> respond(
                """{"meta":{"name":"Test Repository","website":"https://repo.example"}}""",
                HttpStatusCode.OK,
            )
            request.url.encodedPath.endsWith("/index.json") -> {
                indexRequestCount += 1
                respond(index, HttpStatusCode.OK)
            }
            request.url.encodedPath.endsWith("/plugins/all.test.js") -> respond("var source={};", HttpStatusCode.OK)
            else -> respond("not found", HttpStatusCode.NotFound)
        }
    }
    val kv = InMemoryPluginKeyValueStore()
    val storage = KeyValuePluginStorage(kv)
    val trust = KeyValuePluginTrustStore(kv)
    val runtimeFactory = RecordingRuntimeFactory(
        sourceHeaders = mapOf("User-Agent" to "source-specific-agent"),
    )
    val loginRequests = PluginLoginRequestCoordinator()
    val repositoryClient = ExtensionRepositoryClient(
        HttpClient(engine),
        cacheToken = { 1L },
        repositoryTrustPolicy = RepositoryTrustPolicies.UNSIGNED_DEVELOPER_COMPATIBILITY,
    )
    val manager = PluginManager(
        repositoryClient,
        KeyValuePluginPackageStore(kv),
        PluginVerifier(trust),
        runtimeFactory,
        ScriptPluginEnvironment(
            PluginNetworkClient(
                object : PluginHttpTransport {
                    override suspend fun execute(request: PluginHttpRequest): PluginHttpResponse =
                        if (request.url.endsWith("/html-cover")) {
                            PluginHttpResponse(
                                200,
                                "<html>upstream error</html>".encodeToByteArray(),
                                mapOf("Content-Type" to listOf("text/html")),
                            )
                        } else {
                            PluginHttpResponse(200, "fixture-image".encodeToByteArray(), emptyMap())
                        }

                    override suspend fun executeResolved(
                        request: PluginHttpRequest,
                        resolution: PluginHostResolution,
                    ): PluginHttpResponse = execute(request)
                },
                storage,
                requestGate = PerHostRequestGate(PluginRateLimitProvider { PluginRateLimit(1, 0) }),
                hostResolver = PluginHostResolver { listOf("93.184.216.34") },
            ),
            wrapStorage(storage),
            loginRequester = loginRequests,
        ),
        executionAdmissionMode = PluginExecutionAdmissionMode.UNSAFE_DEVELOPER_COMPATIBILITY,
        executionTierGate = null,
    )
    val browse = PluginBrowseAdapter(
        manager = manager,
        repositoryClient = repositoryClient,
        repositoryStore = KeyValueExtensionRepositoryStore(kv).also {
            it.put(ExtensionRepository("https://repo.example", "Test Repository"))
        },
        pluginStorage = storage,
        keyValueStore = kv,
        trustStore = trust,
        requestBuilder = PluginRequestBuilder(
            storage,
            userAgents = PluginUserAgentProvider { "challenge-agent" },
        ),
        loginRequestCoordinator = loginRequests,
        packageSecurity = null,
    )
    return UiAdapterFixture(
        manager = manager,
        browse = browse,
        storage = storage,
        runtimeFactory = runtimeFactory,
        loginRequests = loginRequests,
        indexRequestCount = { indexRequestCount },
        keyValues = kv,
    )
}

private suspend fun UiAdapterFixture.refreshAndInstallTestExtension(): PluginStorage {
    browse.refresh()
    browse.installExtension("all.test")
    manager.setPluginUiAvailable(true)
    return requireNotNull(manager.storageForSource(123))
}

private const val GENERIC_BROWSER_PLUGIN_ID = "all.browser-gate"
private const val GENERIC_BROWSER_SOURCE_ID = 8_701L
private const val GENERIC_BROWSER_SCRIPT = "var source = { browser: true };"
private val GENERIC_BROWSER_REPOSITORY = ExtensionRepository("https://repo.example", "Generic browser gate")

private data class GenericBrowserChallengeFixture(
    val manager: PluginManager,
    val browse: PluginBrowseAdapter,
    val packageStore: InMemoryPluginPackageStore,
    val keyValues: SessionAccessTrackingKeyValueStore,
    val http: HttpClient,
    val runtimePermissions: Set<PluginRuntimePermission>?,
    val browserSessionOrigins: Set<String>,
    val challengeUrl: String,
    val originPolicyVersion: Int?,
    val legacyStorageMigrationAllowed: Boolean,
) {
    fun entry(): PluginIndexEntry = PluginIndexEntry(
        id = GENERIC_BROWSER_PLUGIN_ID,
        name = "Generic browser gate fixture",
        version = "1.0.0",
        versionCode = 1,
        lang = "all",
        scriptUrl = "plugins/$GENERIC_BROWSER_PLUGIN_ID.js",
        sources = listOf(
            SourceIndexEntry(
                name = "Generic browser gate source",
                lang = "all",
                id = GENERIC_BROWSER_SOURCE_ID,
                baseUrl = "https://source.example",
                browserSessionOrigins = browserSessionOrigins,
                originPolicyVersion = originPolicyVersion,
            ),
        ),
        runtimePermissions = runtimePermissions,
    )

    fun manifest(): PluginManifest = PluginManifest(
        id = GENERIC_BROWSER_PLUGIN_ID,
        name = "Generic browser gate fixture",
        version = "1.0.0",
        versionCode = 1,
        lang = "all",
        script = "$GENERIC_BROWSER_PLUGIN_ID.js",
        signature = Sha256.hex(GENERIC_BROWSER_SCRIPT.encodeToByteArray()),
        sources = entry().sources,
        runtimePermissions = runtimePermissions,
    )
}

private suspend fun genericBrowserChallengeFixture(
    runtimePermissions: Set<PluginRuntimePermission>?,
    browserSessionOrigins: Set<String>,
    challengeUrl: String = "https://source.example/login",
    originPolicyVersion: Int? = 1,
    legacyStorageMigrationAllowed: Boolean = false,
): GenericBrowserChallengeFixture {
    val keyValues = SessionAccessTrackingKeyValueStore()
    val storage = KeyValuePluginStorage(keyValues)
    val packageStore = InMemoryPluginPackageStore()
    val trustStore = KeyValuePluginTrustStore(keyValues)
    val http = HttpClient(MockEngine { respond(GENERIC_BROWSER_SCRIPT) })
    val repositoryClient = ExtensionRepositoryClient(
        http,
        repositoryTrustPolicy = RepositoryTrustPolicies.UNSIGNED_DEVELOPER_COMPATIBILITY,
    )
    val manager = PluginManager(
        repositoryClient = repositoryClient,
        packageStore = packageStore,
        verifier = PluginVerifier(trustStore),
        runtimeFactory = RecordingRuntimeFactory(
            webChallengeUrl = challengeUrl,
            browserSessionOrigins = browserSessionOrigins,
        ),
        environment = ScriptPluginEnvironment(
            network = PluginNetworkClient(
                PluginHttpTransport { PluginHttpResponse(200, ByteArray(0)) },
                storage,
                requestGate = PerHostRequestGate(PluginRateLimitProvider { PluginRateLimit(1, 0) }),
            ),
            storage = storage,
        ),
        eventGrantAdmission = KeyValuePluginEventGrantAdmission(
            keyValues,
            dev.shinsou.kmp.plugin.events.MutablePluginSystemEventAuthorizer(),
        ),
        executionTierGate = null,
    )
    val browse = PluginBrowseAdapter(
        manager = manager,
        repositoryClient = repositoryClient,
        repositoryStore = KeyValueExtensionRepositoryStore(keyValues),
        pluginStorage = storage,
        keyValueStore = keyValues,
        trustStore = trustStore,
        requestBuilder = PluginRequestBuilder(
            storage,
            userAgents = PluginUserAgentProvider { "fixture-agent" },
        ),
        packageSecurity = null,
    )
    return GenericBrowserChallengeFixture(
        manager,
        browse,
        packageStore,
        keyValues,
        http,
        runtimePermissions,
        browserSessionOrigins,
        challengeUrl,
        originPolicyVersion,
        legacyStorageMigrationAllowed,
    )
}

private class RecordingRuntimeFactory(
    private val supportsLogin: Boolean = true,
    private val sourceHeaders: Map<String, String> = emptyMap(),
    private val webChallengeUrl: String? = null,
    private val browserSessionOrigins: Set<String> = emptySet(),
) : ScriptPluginRuntimeFactory {
    var runtime: RecordingRuntime? = null
    val createdPluginIds = mutableListOf<String>()
    /** Runs inside every sign-in of a runtime this factory makes, as a request of the plugin would. */
    var duringLogin: suspend () -> Unit = {}
    /** Runs inside every sign-out of a runtime this factory makes. */
    var duringLogout: suspend () -> Unit = {}
    val runtimes = mutableMapOf<String, RecordingRuntime>()

    override suspend fun create(
        script: String,
        manifest: PluginManifest,
        environment: ScriptPluginEnvironment,
    ): ScriptPluginRuntime = RecordingRuntime(
        manifest,
        supportsLogin,
        sourceHeaders,
        webChallengeUrl,
        browserSessionOrigins,
        duringLogin = { duringLogin() },
        duringLogout = { duringLogout() },
    ).also {
        runtime = it
        createdPluginIds += manifest.id
        runtimes[manifest.id] = it
    }
}

private class RecordingRuntime(
    manifest: PluginManifest,
    override val supportsLogin: Boolean,
    override val headers: Map<String, String>,
    override val webChallengeUrl: String? = null,
    override val browserSessionOrigins: Set<String> = emptySet(),
    private val duringLogin: suspend () -> Unit = {},
    private val duringLogout: suspend () -> Unit = {},
) : ScriptPluginRuntime {
    private val source = requireNotNull(manifest.sources?.firstOrNull())
    var popularPage: Int? = null
    var searchPage: Int? = null
    var searchQuery: String? = null
    var searchFilters: FilterList? = null
    var loggedOut: Boolean = false
    var closed: Boolean = false
    var filterListRequests: Int = 0
    var preferenceDefinitionRequests: Int = 0
    var viewerPage: Boolean = false
    var lastResolvedImagePage: String? = null

    override val pluginId: String = manifest.id
    override val id: Long = source.id
    override val name: String = source.name
    override val lang: String = source.lang
    override val baseUrl: String = source.baseUrl.orEmpty()
    override val supportsLatest: Boolean = true
    override val recentLogs: List<String> = emptyList()

    override suspend fun getPopularManga(page: Int): MangasPage {
        popularPage = page
        return MangasPage(
            listOf(SManga("/manga/one", "Fixture Manga", thumbnailUrl = "/covers/one.jpg")),
            hasNextPage = true,
        )
    }

    override suspend fun getSearchManga(page: Int, query: String, filters: FilterList): MangasPage {
        searchPage = page
        searchQuery = query
        searchFilters = filters
        return getPopularManga(page)
    }
    override suspend fun getLatestUpdates(page: Int): MangasPage = getPopularManga(page)
    override suspend fun getFilterList(): FilterList {
        filterListRequests += 1
        return listOf(Filter.Select("Genre", listOf("All", "Action"), 0))
    }
    override suspend fun getPreferenceDefinitions(): List<SourcePreference> {
        preferenceDefinitionRequests += 1
        return listOf(
            SourcePreference.Select(
                key = "language",
                title = "Language",
                entries = listOf("繁中", "English"),
                entryValues = listOf("zh-TW", "en"),
                defaultValue = "zh-TW",
            ),
            SourcePreference.Toggle(
                key = "show_nsfw",
                title = "Show NSFW",
                summary = "Display adult results",
                defaultValue = false,
            ),
        )
    }
    override suspend fun getMangaDetails(manga: SManga): SManga = manga
    override suspend fun getChapterList(manga: SManga): List<SChapter> = emptyList()
    override suspend fun getPageList(chapter: SChapter): List<Page> = if (viewerPage) {
        listOf(Page(0, url = "/viewer/one", imageUrl = null))
    } else {
        listOf(
            Page(
                0,
                imageUrl = "https://images.example/one.jpg#Referer=https%3A%2F%2Fsource.example%2F&" +
                    "Shinsou-JM-Photo-Id=123",
            ),
        )
    }
    override suspend fun resolveImageUrl(pageUrl: String): String {
        lastResolvedImagePage = pageUrl
        return "https://images.example/one.jpg#Referer=" +
            "https%3A%2F%2Fsource.example%2Fviewer%2Fone"
    }
    override suspend fun login(username: String, password: String): Boolean =
        username == "alice" && password == "secret"
    override suspend fun loginResult(username: String, password: String): LoginAttemptResult =
        duringLogin().let {
            LoginAttemptResult(
            loggedIn = login(username, password),
            errorMessage = if (password == "secret") null else "帳號或密碼錯誤",
            )
        }
    override suspend fun logout() {
        duringLogout()
        loggedOut = true
    }
    override suspend fun close() {
        closed = true
    }
}

@OptIn(ExtensionImplementationApi::class)
private class FailingLoginExtensionSource(
    override val descriptor: SourceDescriptorV2,
    override val webChallengeUserAgent: String?,
    override val webChallengeUrl: String? = null,
    override val webChallengeLocalStorageKeys: Set<String> = emptySet(),
    override val requiredWebChallengeLocalStorageKeys: Set<String> = emptySet(),
) : ExtensionSourceV2, WebChallengeUserAgentSourceV2 {
    override suspend fun browseOptions(): BrowseOptionsSchemaV2 = BrowseOptionsSchemaV2()
    override suspend fun search(query: String, page: Int): PagedResultV2<RemotePublicationV2> =
        PagedResultV2(emptyList(), false)
    override suspend fun latest(page: Int): PagedResultV2<RemotePublicationV2> = PagedResultV2(emptyList(), false)
    override suspend fun browse(options: BrowseOptionsV2, page: Int): PagedResultV2<RemotePublicationV2> =
        PagedResultV2(emptyList(), false)
    override suspend fun details(remotePublicationId: String): RemotePublicationV2 =
        RemotePublicationV2(remotePublicationId, "Fixture")
    override suspend fun units(remotePublicationId: String, page: Int): PagedResultV2<RemoteUnitV2> =
        PagedResultV2(emptyList(), false)
    override suspend fun content(remotePublicationId: String, remoteUnitId: String): UnitContentResultV2 =
        error("not used")
    override suspend fun openTextStream(streamId: String): TextChunkStreamV2 = error("not used")
    override suspend fun login(credentials: LoginCredentialsV2): LoginResultV2 =
        LoginResultV2(false, "帳號或密碼錯誤")
    override suspend fun logout(): Unit = Unit
    override suspend fun preferences(): List<PreferenceV2> = emptyList()
    override suspend fun favorite(remotePublicationId: String, favorite: Boolean): Unit = Unit
}

private fun testPluginManager(
    packageStore: PluginPackageStore,
    trustStore: PluginTrustStore,
    keyValues: KeyValueStore,
    runtimeFactory: ScriptPluginRuntimeFactory,
): PluginManager {
    val storage = KeyValuePluginStorage(keyValues)
    return PluginManager(
        repositoryClient = ExtensionRepositoryClient(
            HttpClient(MockEngine { error("Repository access is not expected in this test") }),
            repositoryTrustPolicy = RepositoryTrustPolicies.UNSIGNED_DEVELOPER_COMPATIBILITY,
        ),
        packageStore = packageStore,
        verifier = PluginVerifier(trustStore),
        runtimeFactory = runtimeFactory,
        environment = ScriptPluginEnvironment(
            network = PluginNetworkClient(
                transport = PluginHttpTransport { PluginHttpResponse(200, ByteArray(0), emptyMap()) },
                storage = storage,
                requestGate = PerHostRequestGate(PluginRateLimitProvider { PluginRateLimit(1, 0) }),
            ),
            storage = storage,
        ),
        executionAdmissionMode = PluginExecutionAdmissionMode.UNSAFE_DEVELOPER_COMPATIBILITY,
        executionTierGate = null,
    )
}

private class CountingPluginKeyValueStore(
    private val delegate: KeyValueStore,
) : KeyValueStore {
    val reads = mutableMapOf<String, Int>()

    override suspend fun getString(key: String): String? {
        reads[key] = (reads[key] ?: 0) + 1
        return delegate.getString(key)
    }

    override suspend fun putString(key: String, value: String) {
        delegate.putString(key, value)
    }

    override suspend fun remove(key: String) {
        delegate.remove(key)
    }
}

private class SessionAccessTrackingKeyValueStore : KeyValueStore {
    private val values = mutableMapOf<String, String>()
    val accessedSessionKeys = mutableSetOf<String>()

    override suspend fun getString(key: String): String? {
        record(key)
        return values[key]
    }

    override suspend fun putString(key: String, value: String) {
        record(key)
        values[key] = value
    }

    override suspend fun remove(key: String) {
        record(key)
        values.remove(key)
    }

    private fun record(key: String) {
        if ((key.startsWith("source.") || key.startsWith("source.v2.")) &&
            (".credential." in key || key.endsWith(".cookies") || ".webChallenge." in key)
        ) {
            accessedSessionKeys += key
        }
    }
}

private class NewerSignInAfterRenewal(
    private val real: PluginStorage,
    private val bindable: SourceKeyPluginStorage?,
    private val active: () -> Boolean,
) : PluginStorage by real, SourceKeyPluginStorage {
    override fun bindSource(sourceKey: SourceKey, allowLegacyMigration: Boolean): PluginStorage =
        NewerSignInAfterRenewal(checkNotNull(bindable).bindSource(sourceKey, allowLegacyMigration), null, active)

    // Another instance signs in just after this step's session began.
    override suspend fun renewCookieSession(sourceId: Long): String = real.renewCookieSession(sourceId).also {
        if (active()) {
            val newer = real.renewCookieSession(sourceId)
            real.setCredentialInCookieSession(sourceId, newer, PluginCredential("bob", "newer"))
        }
    }
}

/** The key-value store a wrapper writes the signed-in mark through, set once the fixture is built. */
private class PluginKeyValueStoreForTest(private val store: dev.shinsou.kmp.files.KeyValueStore) {
    suspend fun putString(key: String, value: String) = store.putString(key, value)
}

/** [onClear] runs once, just after a sign-out cleared the credential. */
private class BrowserSignInAfterClear(
    private val real: PluginStorage,
    private val bindable: SourceKeyPluginStorage?,
    private val state: BooleanArray = BooleanArray(1),
    private val onClear: suspend (Long, PluginStorage) -> Unit,
) : PluginStorage by real, SourceKeyPluginStorage {
    constructor(real: PluginStorage, bindable: SourceKeyPluginStorage?, onClear: suspend (Long, PluginStorage) -> Unit) :
        this(real, bindable, BooleanArray(1), onClear)

    override fun bindSource(sourceKey: SourceKey, allowLegacyMigration: Boolean): PluginStorage =
        BrowserSignInAfterClear(checkNotNull(bindable).bindSource(sourceKey, allowLegacyMigration), null, state, onClear)

    override suspend fun setCredentialInCookieSession(sourceId: Long, session: String, credential: PluginCredential?): Boolean =
        real.setCredentialInCookieSession(sourceId, session, credential).also { written ->
            if (written && credential == null && !state[0]) {
                state[0] = true
                onClear(sourceId, real)
            }
        }
}

/** Another instance signs in once a sign-out, having cleared the credential, read that back. */
private class SignInAfterSignOutRead(
    private val real: PluginStorage,
    private val bindable: SourceKeyPluginStorage?,
    private val state: BooleanArray = BooleanArray(1),
) : PluginStorage by real, SourceKeyPluginStorage {
    override fun bindSource(sourceKey: SourceKey, allowLegacyMigration: Boolean): PluginStorage =
        SignInAfterSignOutRead(checkNotNull(bindable).bindSource(sourceKey, allowLegacyMigration), null, state)

    override suspend fun setCredentialInCookieSession(sourceId: Long, session: String, credential: PluginCredential?): Boolean =
        real.setCredentialInCookieSession(sourceId, session, credential).also { written ->
            if (written && credential == null) state[0] = true
        }

    override suspend fun getCredential(sourceId: Long): PluginCredential? = real.getCredential(sourceId).also { afterRead(sourceId, it) }

    // The signed-in mark follows the verified credential: the same read, as the mark reads it.
    override suspend fun getVerifiedCredential(sourceId: Long): PluginCredential? =
        real.getVerifiedCredential(sourceId).also { afterRead(sourceId, it) }

    private suspend fun afterRead(sourceId: Long, read: PluginCredential?) {
        if (state[0] && read == null) {
            state[0] = false
            val newer = real.renewCookieSession(sourceId)
            real.setCredentialInCookieSession(sourceId, newer, PluginCredential("bob", "newer"))
        }
    }
}

/** Another instance signs out just after this attempt stored its credential; a third signs in once this one read that back. */
private class SignOutThenNewerSignIn(
    private val real: PluginStorage,
    private val bindable: SourceKeyPluginStorage?,
    private val state: BooleanArray = BooleanArray(1),
) : PluginStorage by real, SourceKeyPluginStorage {
    private var signedOut: Boolean
        get() = state[0]
        set(value) { state[0] = value }

    override fun bindSource(sourceKey: SourceKey, allowLegacyMigration: Boolean): PluginStorage =
        SignOutThenNewerSignIn(checkNotNull(bindable).bindSource(sourceKey, allowLegacyMigration), null, state)

    override suspend fun setCredentialInCookieSession(sourceId: Long, session: String, credential: PluginCredential?): Boolean =
        real.setCredentialInCookieSession(sourceId, session, credential).also { written ->
            if (written && credential?.username == "alice") {
                real.clearCredential(sourceId)
                signedOut = true
            }
        }

    override suspend fun getCredential(sourceId: Long): PluginCredential? = real.getCredential(sourceId).also { afterRead(sourceId, it) }

    override suspend fun getVerifiedCredential(sourceId: Long): PluginCredential? =
        real.getVerifiedCredential(sourceId).also { afterRead(sourceId, it) }

    private suspend fun afterRead(sourceId: Long, read: PluginCredential?) {
        if (signedOut && read == null) {
            signedOut = false
            val newer = real.renewCookieSession(sourceId)
            real.setCredentialInCookieSession(sourceId, newer, PluginCredential("bob", "newer"))
        }
    }
}

private class NewerSignInAfterCredentialStored(
    private val real: PluginStorage,
    private val bindable: SourceKeyPluginStorage?,
) : PluginStorage by real, SourceKeyPluginStorage {
    override fun bindSource(sourceKey: SourceKey, allowLegacyMigration: Boolean): PluginStorage =
        NewerSignInAfterCredentialStored(checkNotNull(bindable).bindSource(sourceKey, allowLegacyMigration), null)

    override suspend fun setCredentialInCookieSession(sourceId: Long, session: String, credential: PluginCredential?): Boolean =
        real.setCredentialInCookieSession(sourceId, session, credential).also { written ->
            if (written && credential != null && credential.username != "bob") {
                val newer = real.renewCookieSession(sourceId)
                real.setCredentialInCookieSession(sourceId, newer, PluginCredential("bob", "newer"))
            }
        }
}

private class SignOutAfterCredentialStored(
    private val real: PluginStorage,
    private val bindable: SourceKeyPluginStorage?,
    private val active: () -> Boolean,
) : PluginStorage by real, SourceKeyPluginStorage {
    override fun bindSource(sourceKey: SourceKey, allowLegacyMigration: Boolean): PluginStorage =
        SignOutAfterCredentialStored(checkNotNull(bindable).bindSource(sourceKey, allowLegacyMigration), null, active)

    override suspend fun setCredentialInCookieSession(sourceId: Long, session: String, credential: PluginCredential?): Boolean =
        real.setCredentialInCookieSession(sourceId, session, credential).also { written ->
            if (written && credential != null && active()) real.clearCredential(sourceId)
        }
}

private class FailingSessionRenewal(
    private val real: PluginStorage,
    private val bindable: SourceKeyPluginStorage?,
    private val failing: () -> Boolean,
) : PluginStorage by real, SourceKeyPluginStorage {
    override fun bindSource(sourceKey: SourceKey, allowLegacyMigration: Boolean): PluginStorage =
        FailingSessionRenewal(checkNotNull(bindable).bindSource(sourceKey, allowLegacyMigration), null, failing)

    override suspend fun renewCookieSessionIf(sourceId: Long, session: String): String? {
        check(!failing()) { "storage could not renew" }
        return real.renewCookieSessionIf(sourceId, session)
    }
}

private class FailingCredentialClear(
    private val real: PluginStorage,
    private val bindable: SourceKeyPluginStorage?,
    private val failing: () -> Boolean,
) : PluginStorage by real, SourceKeyPluginStorage {
    override fun bindSource(sourceKey: SourceKey, allowLegacyMigration: Boolean): PluginStorage =
        FailingCredentialClear(checkNotNull(bindable).bindSource(sourceKey, allowLegacyMigration), null, failing)

    override suspend fun setCredentialInCookieSession(sourceId: Long, session: String, credential: PluginCredential?): Boolean {
        check(credential != null || !failing()) { "storage could not clear" }
        return real.setCredentialInCookieSession(sourceId, session, credential)
    }
}

/** The verified write is committed, then reported failed (as one whose time ran out in its cleanup). */
private class CommitThenFail(
    private val real: PluginStorage,
    private val bindable: SourceKeyPluginStorage?,
) : PluginStorage by real, SourceKeyPluginStorage {
    override fun bindSource(sourceKey: SourceKey, allowLegacyMigration: Boolean): PluginStorage =
        CommitThenFail(checkNotNull(bindable).bindSource(sourceKey, allowLegacyMigration), null)

    override suspend fun setCredentialInCookieSession(sourceId: Long, session: String, credential: PluginCredential?): Boolean {
        val written = real.setCredentialInCookieSession(sourceId, session, credential)
        check(credential == null || !written) { "cleanup after the commit failed" }
        return written
    }
}

private class FailingCookieEdit(
    private val real: PluginStorage,
    private val bindable: SourceKeyPluginStorage?,
    private val failing: () -> Boolean,
) : PluginStorage by real, SourceKeyPluginStorage {
    override fun bindSource(sourceKey: SourceKey, allowLegacyMigration: Boolean): PluginStorage =
        FailingCookieEdit(checkNotNull(bindable).bindSource(sourceKey, allowLegacyMigration), null, failing)

    override suspend fun setCookieInSession(sourceId: Long, session: String, cookie: PluginCookie): Boolean {
        check(!failing()) { "storage could not store the cookie" }
        return real.setCookieInSession(sourceId, session, cookie)
    }

    override suspend fun renewCookieSessionIf(sourceId: Long, session: String): String? {
        check(!failing()) { "storage could not renew" }
        return real.renewCookieSessionIf(sourceId, session)
    }
}

private class SignOutBeforeSessionMovesOn(
    private val real: PluginStorage,
    private val bindable: SourceKeyPluginStorage?,
    private val active: () -> Boolean,
) : PluginStorage by real, SourceKeyPluginStorage {
    override fun bindSource(sourceKey: SourceKey, allowLegacyMigration: Boolean): PluginStorage =
        SignOutBeforeSessionMovesOn(checkNotNull(bindable).bindSource(sourceKey, allowLegacyMigration), null, active)

    override suspend fun renewCookieSessionIf(sourceId: Long, session: String): String? {
        if (active()) real.clearCookies(sourceId)
        return real.renewCookieSessionIf(sourceId, session)
    }
}
