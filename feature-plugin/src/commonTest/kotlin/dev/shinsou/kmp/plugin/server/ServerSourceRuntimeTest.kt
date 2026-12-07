@file:OptIn(ExtensionImplementationApi::class)

package dev.shinsou.kmp.plugin.server

import dev.shinsou.kmp.plugin.browse.secretToSave
import dev.shinsou.kmp.plugin.contracts.NewServerSource
import dev.shinsou.kmp.domain.content.ImageProgression
import dev.shinsou.kmp.domain.model.SourceKey
import dev.shinsou.kmp.files.KeyValueStore
import dev.shinsou.kmp.files.TransactionalKeyValueStore
import dev.shinsou.kmp.network.SelfHostedAddressPolicy
import dev.shinsou.kmp.plugin.model.PluginInstallKeys
import dev.shinsou.kmp.plugin.v2.BrowseFilterV2
import dev.shinsou.kmp.plugin.v2.BrowseOptionsV2
import dev.shinsou.kmp.plugin.v2.ExtensionFetchedResourceV2
import dev.shinsou.kmp.plugin.v2.ExtensionImplementationApi
import dev.shinsou.kmp.plugin.v2.ExtensionPackageRuntimeV2
import dev.shinsou.kmp.plugin.v2.ExtensionResourceFetcherV2
import dev.shinsou.kmp.plugin.v2.ExtensionRuntimeRegistryV2
import dev.shinsou.kmp.plugin.v2.HttpMethodV2
import dev.shinsou.kmp.plugin.v2.RemoteRequestPlanV2
import dev.shinsou.kmp.plugin.v2.UnitContentPayload
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.HttpClientEngineConfig
import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val SERVER_ID = "6b1f0d5e-2c3a-4b8f-9e7d-1a2b3c4d5e6f"
private const val OTHER_SERVER_ID = "7c2e1f6a-3d4b-4c9a-8f8e-2b3c4d5e6f70"
private const val THIRD_SERVER_ID = "8d3f2a7b-4e5c-4dab-9a9f-3c4d5e6f7081"
private const val MANY_PAGES = 20_000
private val PNG_BYTES = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3)

class ServerSourceRuntimeTest {
    private val requests = mutableListOf<HttpRequestData>()
    private val installed = mutableListOf<ExtensionPackageRuntimeV2>()
    private val uninstalled = mutableListOf<String>()
    private val registry = ExtensionRuntimeRegistryV2()

    private val engine = MockEngine { request ->
            requests += request
            when (request.url.encodedPath) {
                "/page/0" -> respond(PNG_BYTES, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "image/jpeg"))
                "/not-an-image" -> respond("<feed/>", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/xml"))
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
    private val clients = mutableListOf<HttpClient>()
    private val clientFactory = { _: ServerConnectionPolicy, _: ServerTlsTrust ->
        HttpClient(engine) { followRedirects = false }.also { clients += it }
    }

    /** The trust of each origin client built, in order. */
    private val trusts = mutableListOf<ServerTlsTrust>()
    /** The trust of each client for everything outside the origin, in order. */
    private val externalTrusts = mutableListOf<ServerTlsTrust>()

    private fun host(
        kv: TransactionalKeyValueStore = MemoryStore(),
        factory: ServerCatalogFactory = FakeFactory,
        beforeInstall: suspend () -> Unit = {},
        beforeUninstall: suspend () -> Unit = {},
        makeClient: (ServerConnectionPolicy, ServerTlsTrust) -> HttpClient = clientFactory,
    ) = ServerSourceRuntimeHost(
        store = ServerSourceStore(kv),
        resolver = { listOf("192.168.1.10") },
        catalogFactory = factory,
        install = { runtime -> beforeInstall(); installed += runtime; registry.install(runtime, replace = true) },
        uninstall = { packageId -> beforeUninstall(); uninstalled += packageId; registry.uninstall(packageId) },
        clientFactory = { policy, trust ->
            if (policy.forConfiguredOrigin) trusts += trust else externalTrusts += trust
            makeClient(policy, trust)
        },
        // The fixtures use `.lan` names over HTTP; the iOS refusal of those is tested on its own.
        appTransportSecurity = false,
    )

    private val config = ServerSourceConfig(
        instanceId = SERVER_ID,
        kind = ServerKind.KOMGA,
        displayName = "Home Komga",
        baseUrl = "http://komga.lan",
        authMode = ServerAuthMode.API_KEY,
    )

    private val sourceKey = SourceKey(packageId = "host.server.komga.$SERVER_ID", sourceId = "catalog")

    @Test
    fun aServerMovesToANewAddressKeepingItsIdButNotItsOldCredential() = runTest {
        val host = host()
        host.save(config, ServerSecret.ApiKey("komga-api-key-1"))
        val shown = config.shown()
        // Moved without a credential given again: the old key never goes to the new endpoint.
        host.relocate(shown, null) { it.copy(baseUrl = "http://192.168.1.20", authMode = ServerAuthMode.NONE) }
        val moved = assertNotNull(host.store.stored(SERVER_ID))
        assertEquals("http://192.168.1.20", moved.config.baseUrl)
        assertEquals(config.displayName, moved.config.displayName, "the same server, its id and name kept")
        assertNull(moved.secret)
        // The dialog was opened for the server at its old address: it is no longer that one.
        assertFailsWith<ServerSignInStaleException> {
            host.relocate(shown, ServerSecret.ApiKey("komga-api-key-2")) { it.copy(baseUrl = "https://komga.example.org") }
        }
        assertEquals("http://192.168.1.20", assertNotNull(host.store.stored(SERVER_ID)).config.baseUrl)
        // With the credential its test confirmed at the new address.
        host.relocate(moved.config.shown(), ServerSecret.ApiKey("komga-api-key-2")) {
            it.copy(baseUrl = "http://komga.local", authMode = ServerAuthMode.API_KEY)
        }
        assertEquals(ServerSecret.ApiKey("komga-api-key-2"), assertNotNull(host.store.stored(SERVER_ID)).secret)
        // Renamed (another instance) while the dialog was open: its old name is never written back.
        val beforeRename = assertNotNull(host.store.stored(SERVER_ID)).config.shown()
        host.update(SERVER_ID) { it.copy(displayName = "Renamed elsewhere") }
        assertFailsWith<ServerSignInStaleException> { host.relocate(beforeRename, null) { it.copy(baseUrl = "http://10.0.0.3", displayName = "Home Komga") } }
        assertEquals("Renamed elsewhere", assertNotNull(host.store.stored(SERVER_ID)).config.displayName)
        // Removed meanwhile: nothing is stored.
        val last = assertNotNull(host.store.stored(SERVER_ID)).config.shown()
        host.remove(SERVER_ID)
        assertFailsWith<ServerSignInStaleException> { host.relocate(last, null) { it.copy(baseUrl = "http://10.0.0.2") } }
        assertNull(host.store.stored(SERVER_ID))
    }

    @Test
    fun clearingUnreadableServersKeepsTheReadableOnesRunning() = runTest {
        val kv = MemoryStore()
        val host = host(kv = kv)
        host.save(config, ServerSecret.ApiKey("komga-api-key-1"))
        val broken = "33333333-3333-4333-8333-333333333333"
        val record = kv.values.getValue(ServerSourceStore.RECORD_KEY)
        assertTrue("\"unreadable\":[]" in record, record.take(80))
        kv.values[ServerSourceStore.RECORD_KEY] = record.replaceFirst(
            "\"unreadable\":[]",
            """"unreadable":[{"instanceId":"$broken","kind":"komga","displayName":"Broken","baseUrl":"http://bücher.lan","authMode":"basic","username":"reader"}]""",
        )
        host.store.reload()
        assertEquals(listOf(broken), host.store.unreadable.value.map { it.instanceId })
        val shown = host.store.unreadable.value

        // Another process replaces the record with one this version cannot read before the user
        // confirms: the confirmation was for one entry, so nothing is deleted.
        val replaced = kv.values.getValue(ServerSourceStore.RECORD_KEY)
        kv.values[ServerSourceStore.RECORD_KEY] = "{not json"
        assertFailsWith<IllegalStateException> { host.clearUnreadable(shown) }
        assertEquals("{not json", kv.values[ServerSourceStore.RECORD_KEY], "the record it did not confirm is kept")
        kv.values[ServerSourceStore.RECORD_KEY] = replaced
        host.store.reload()
        // Nor when the entry is replaced by another that looks the same (same id and name).
        kv.values[ServerSourceStore.RECORD_KEY] = replaced.replace("http://bücher.lan", "http://andere.lan")
        host.store.reload()
        assertEquals(shown.map { it.instanceId to it.displayName }, host.store.unreadable.value.map { it.instanceId to it.displayName })
        assertFailsWith<IllegalStateException> { host.clearUnreadable(shown) }
        assertTrue("andere.lan" in kv.values.getValue(ServerSourceStore.RECORD_KEY))
        kv.values[ServerSourceStore.RECORD_KEY] = replaced
        host.store.reload()

        host.clearUnreadable(shown)

        assertTrue(host.store.unreadable.value.isEmpty())
        assertFalse(broken in kv.values.getValue(ServerSourceStore.RECORD_KEY))
        assertEquals(listOf(SERVER_ID), host.summaries.value.map { it.instanceId })
        assertTrue(host.summaries.value.single().active, "the readable server still runs")
        assertEquals(ServerSecret.ApiKey("komga-api-key-1"), ServerSourceStore(kv).secret(SERVER_ID))
    }

    @Test
    fun signingInAgainKeepsTheWorkingCredentialsUntilTheServerConfirmsNewOnes() = runTest {
        val kv = MemoryStore()
        var confirms = false
        val signIn = MockEngine { request ->
            requests += request
            when {
                request.url.encodedPath == "/api/v1/libraries" && confirms && request.headers[HttpHeaders.Authorization] != null -> respond("[]", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                request.url.encodedPath == "/api/v1/libraries" -> respond("", HttpStatusCode.Unauthorized)
                request.url.encodedPath == "/actuator/info" && confirms ->
                    respond("""{"build":{"version":"1.11.0"}}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                request.url.encodedPath == "/actuator/info" -> respond("", HttpStatusCode.Unauthorized)
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        val host = host(kv = kv, makeClient = { _, _ -> HttpClient(signIn) { followRedirects = false } })
        host.save(config, ServerSecret.ApiKey("komga-api-key-1"))
        // Refused by the server: the key that works stays.
        assertEquals(ServerHttpException.Kind.UNAUTHORIZED, assertFailsWith<ServerHttpException> {
            host.signIn(config.shown(), ServerSecret.Basic("reader", "wrong-password"), allowCleartextPassword = true)
        }.kind)
        assertEquals(ServerSecret.ApiKey("komga-api-key-1"), ServerSourceStore(kv).secret(SERVER_ID))
        assertEquals(ServerAuthMode.API_KEY, ServerSourceStore(kv).get(SERVER_ID)?.authMode)
        // Confirmed: the new credentials replace the old ones.
        confirms = true
        host.signIn(config.shown(), ServerSecret.Basic("reader", "pass-word"), allowCleartextPassword = true)
        assertEquals(ServerSecret.Basic("reader", "pass-word"), ServerSourceStore(kv).secret(SERVER_ID))
        assertEquals(ServerAuthMode.BASIC, ServerSourceStore(kv).get(SERVER_ID)?.authMode)
        assertEquals("reader", ServerSourceStore(kv).get(SERVER_ID)?.username)
    }

    @Test
    fun signingInAgainIsForTheServerTheDialogShowedWithTheConsentGivenForIt() = runTest {
        val kv = MemoryStore()
        val host = host(kv = kv)
        host.save(config, ServerSecret.ApiKey("komga-api-key-1"))
        val before = requests.size
        // The stored server moved (another device's restore, an edit) after the dialog opened.
        listOf(
            config.copy(baseUrl = "https://komga.example.com"),
            config.copy(pinnedCertSha256 = "a".repeat(64)),
            config.copy(authMode = ServerAuthMode.BASIC, username = "reader"),
        ).forEach { stale ->
            assertFailsWith<IllegalArgumentException> {
                host.signIn(stale.shown(), ServerSecret.ApiKey("komga-api-key-2"), allowCleartextPassword = true)
            }
        }
        // A password over plain HTTP the user did not agree to send.
        assertFailsWith<IllegalArgumentException> {
            host.signIn(config.shown(), ServerSecret.Basic("reader", "pass-word"), allowCleartextPassword = false)
        }
        assertEquals(before, requests.size, "nothing is sent for a server other than the one shown, nor without consent")
        assertEquals(ServerSecret.ApiKey("komga-api-key-1"), ServerSourceStore(kv).secret(SERVER_ID))
    }

    @Test
    fun aServerRemovedWhileSigningInIsAFailedSignIn() = runTest {
        val kv = MemoryStore()
        lateinit var host: ServerSourceRuntimeHost
        val signIn = MockEngine { request ->
            if (request.url.encodedPath == "/api/v1/libraries") return@MockEngine (if (request.headers["X-API-Key"] != null || request.headers[HttpHeaders.Authorization] != null) respond("[]", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json")) else respond("", HttpStatusCode.Unauthorized))
            if (request.url.encodedPath == "/actuator/info") {
                host.remove(SERVER_ID)
                respond("""{"build":{"version":"1.11.0"}}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
            } else {
                respond("", HttpStatusCode.NotFound)
            }
        }
        host = host(kv = kv, makeClient = { _, _ -> HttpClient(signIn) { followRedirects = false } })
        host.save(config, ServerSecret.ApiKey("komga-api-key-1"))
        assertFailsWith<ServerSignInStaleException> { host.signIn(config.shown(), ServerSecret.ApiKey("komga-api-key-2"), allowCleartextPassword = false) }
        assertTrue(host.summaries.value.isEmpty(), "the list no longer shows the removed server")
        assertNull(ServerSourceStore(kv).get(SERVER_ID))
    }

    @Test
    fun aSignInRefusedWhileAnotherProcessRemovesTheServerReportsTheRemoval() = runTest {
        val kv = MemoryStore()
        var removeOnRequest = false
        val signIn = MockEngine {
            if (removeOnRequest) {
                removeOnRequest = false
                // Another process removes it; the server then refuses what it no longer serves.
                ServerSourceStore(kv).remove(SERVER_ID)
            }
            respond("", HttpStatusCode.Unauthorized)
        }
        val host = host(kv = kv, makeClient = { _, _ -> HttpClient(signIn) { followRedirects = false } })
        host.save(config, ServerSecret.ApiKey("komga-api-key-1"))
        removeOnRequest = true
        assertFailsWith<ServerSignInStaleException> {
            host.signIn(config.shown(), ServerSecret.ApiKey("komga-api-key-2"), allowCleartextPassword = false)
        }
        assertTrue(host.summaries.value.isEmpty(), "the list no longer shows the removed server")
        // Nor does it still serve here.
        assertNull(registry.source(sourceKey))
    }

    @Test
    fun aSignInRefusedWhileAServerWithoutARevisionIsRemovedReportsTheRemoval() = runTest {
        val kv = MemoryStore()
        val json = kotlinx.serialization.json.Json { encodeDefaults = true }
        // Stored by an older version, without revisions.
        kv.values[ServerSourceStore.RECORD_KEY] =
            """{"version":1,"servers":[${json.encodeToString(ServerSourceConfig.serializer(), config)}],"revisions":{},""" +
            """"secrets":{"$SERVER_ID":{"type":"api_key","value":"komga-api-key-1"}},"tokens":{},"unreadable":[],"unreadableRecords":[]}"""
        var removeOnRequest = false
        val signIn = MockEngine {
            if (removeOnRequest) {
                removeOnRequest = false
                ServerSourceStore(kv).remove(SERVER_ID)
            }
            respond("", HttpStatusCode.Unauthorized)
        }
        val host = host(kv = kv, makeClient = { _, _ -> HttpClient(signIn) { followRedirects = false } })
        host.start()
        assertNull(ServerSourceStore(kv).stored(SERVER_ID)?.revision, "stored without a revision")
        removeOnRequest = true
        assertFailsWith<ServerSignInStaleException> {
            host.signIn(config.shown(), ServerSecret.ApiKey("komga-api-key-2"), allowCleartextPassword = false)
        }
    }

    @Test
    fun aCatalogueThatAsksForASignInWithA403CanBeSignedInToAgain() = runTest {
        val kv = MemoryStore()
        val opds = config.copy(kind = ServerKind.OPDS, baseUrl = "http://komga.lan", catalogPath = "/opds/v1.2/catalog", authMode = ServerAuthMode.BASIC, username = "reader")
        val feed = """<feed xmlns="http://www.w3.org/2005/Atom"><title>Library</title></feed>"""
        var challenge = true
        var page = false
        val signIn = MockEngine { request ->
            requests += request
            val signedIn = request.headers[HttpHeaders.Authorization] != null
            when {
                request.url.encodedPath != "/opds/v1.2/catalog" -> respond("", HttpStatusCode.NotFound)
                signedIn -> respond(feed, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/atom+xml"))
                // A 403 that names the scheme asks for a sign-in, as detection read it; one that names none refuses.
                // A login page served with a challenge asks for a sign-in as well, as detection reads it.
                page -> respond("<html>sign in</html>", HttpStatusCode.OK, headersOf(HttpHeaders.WWWAuthenticate, "Basic realm=\"opds\""))
                challenge -> respond("", HttpStatusCode.Forbidden, headersOf(HttpHeaders.WWWAuthenticate, "Basic realm=\"opds\""))
                else -> respond("", HttpStatusCode.Forbidden)
            }
        }
        val host = host(kv = kv, makeClient = { _, _ -> HttpClient(signIn) { followRedirects = false } })
        host.save(opds, ServerSecret.Basic("reader", "old-password"))
        host.signIn(opds.shown(), ServerSecret.Basic("reader", "new-password"), allowCleartextPassword = true)
        assertEquals(ServerSecret.Basic("reader", "new-password"), ServerSourceStore(kv).secret(SERVER_ID))
        page = true
        host.signIn(opds.shown(), ServerSecret.Basic("reader", "page-password"), allowCleartextPassword = true)
        assertEquals(ServerSecret.Basic("reader", "page-password"), ServerSourceStore(kv).secret(SERVER_ID))
        page = false
        challenge = false
        assertFails { host.signIn(opds.shown(), ServerSecret.Basic("reader", "third-password"), allowCleartextPassword = true) }
        assertEquals(ServerSecret.Basic("reader", "page-password"), ServerSourceStore(kv).secret(SERVER_ID))
    }

    @Test
    fun aCatalogueThatOpensWithoutSigningInCannotConfirmANewPassword() = runTest {
        val kv = MemoryStore()
        var open = true
        val opds = config.copy(kind = ServerKind.OPDS, baseUrl = "http://komga.lan", catalogPath = "/opds/v1.2/catalog", authMode = ServerAuthMode.BASIC, username = "reader")
        val feed = """<feed xmlns="http://www.w3.org/2005/Atom"><title>Library</title></feed>"""
        val signIn = MockEngine { request ->
            requests += request
            val signedIn = request.headers[HttpHeaders.Authorization] != null
            when {
                request.url.encodedPath != "/opds/v1.2/catalog" -> respond("", HttpStatusCode.NotFound)
                // Served to anyone: any password "works".
                open || signedIn -> respond(feed, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/atom+xml"))
                else -> respond("", HttpStatusCode.Unauthorized, headersOf(HttpHeaders.WWWAuthenticate, "Basic realm=\"opds\""))
            }
        }
        val host = host(kv = kv, makeClient = { _, _ -> HttpClient(signIn) { followRedirects = false } })
        host.save(opds, ServerSecret.Basic("reader", "old-password"))
        assertFailsWith<ServerSignInUnverifiableException> {
            host.signIn(opds.shown(), ServerSecret.Basic("reader", "wrong-password"), allowCleartextPassword = true)
        }
        assertEquals(ServerSecret.Basic("reader", "old-password"), ServerSourceStore(kv).secret(SERVER_ID))
        // A feed that asks for a sign-in confirms one.
        open = false
        host.signIn(opds.shown(), ServerSecret.Basic("reader", "new-password"), allowCleartextPassword = true)
        assertEquals(ServerSecret.Basic("reader", "new-password"), ServerSourceStore(kv).secret(SERVER_ID))
    }

    @Test
    fun aStartFeedThatOpensWithAnyKeyCannotConfirmANewOne() = runTest {
        val kv = MemoryStore()
        var open = true
        var redirecting = false
        val known = setOf("OldKeyValue123456", "NewKeyValue123456")
        val feed = """<feed xmlns="http://www.w3.org/2005/Atom"><title>Library</title></feed>"""
        val opds = config.copy(
            kind = ServerKind.OPDS,
            baseUrl = "http://kavita.lan:5000",
            catalogPath = "/api/opds/${ServerUrlCredentials.PLACEHOLDER}",
            authMode = ServerAuthMode.API_KEY,
        )
        val engine = MockEngine { request ->
            requests += request
            val key = request.url.encodedPath.removePrefix("/api/opds/")
            when {
                !request.url.encodedPath.startsWith("/api/opds/") -> respond("", HttpStatusCode.NotFound)
                // Its key check off for now: any key opens the feed.
                open || key in known -> respond(feed, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/atom+xml"))
                // A proxy answering the unknown key with a redirect refuses nothing.
                redirecting -> respond("", HttpStatusCode.Found)
                else -> respond("", HttpStatusCode.Unauthorized)
            }
        }
        val host = host(kv = kv, makeClient = { _, _ -> HttpClient(engine) { followRedirects = false } })
        host.save(opds, ServerSecret.ApiKey("OldKeyValue123456"))
        assertFailsWith<ServerSignInUnverifiableException> {
            host.signIn(opds.shown(), ServerSecret.ApiKey("WrongKeyValue1234"), allowCleartextPassword = false)
        }
        assertEquals(ServerSecret.ApiKey("OldKeyValue123456"), ServerSourceStore(kv).secret(SERVER_ID))
        open = false
        redirecting = true
        assertFails { host.signIn(opds.shown(), ServerSecret.ApiKey("NewKeyValue123456"), allowCleartextPassword = false) }
        assertEquals(ServerSecret.ApiKey("OldKeyValue123456"), ServerSourceStore(kv).secret(SERVER_ID))
        redirecting = false
        // Once the feed refuses keys it does not know, a new one is confirmed.
        host.signIn(opds.shown(), ServerSecret.ApiKey("NewKeyValue123456"), allowCleartextPassword = false)
        assertEquals(ServerSecret.ApiKey("NewKeyValue123456"), ServerSourceStore(kv).secret(SERVER_ID))
    }

    @Test
    fun aSuwayomiWithItsSignInTurnedOffCannotConfirmANewPassword() = runTest {
        val kv = MemoryStore()
        var open = true
        val suwayomi = config.copy(kind = ServerKind.SUWAYOMI, baseUrl = "http://suwayomi.lan", authMode = ServerAuthMode.BASIC, username = "reader")
        val about = """{"data":{"aboutServer":{"name":"Suwayomi-Server","version":"v2.1.1867"}}}"""
        val signIn = MockEngine { request ->
            requests += request
            val signedIn = request.headers[HttpHeaders.Authorization] != null
            when {
                request.url.encodedPath != "/api/graphql" -> respond("", HttpStatusCode.NotFound)
                // Sign-in turned off: it names itself to anyone, so any password "works".
                open || signedIn -> respond(about, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                else -> respond("", HttpStatusCode.Unauthorized, headersOf(HttpHeaders.WWWAuthenticate, "Basic realm=\"suwayomi\""))
            }
        }
        val host = host(kv = kv, makeClient = { _, _ -> HttpClient(signIn) { followRedirects = false } })
        host.save(suwayomi, ServerSecret.Basic("reader", "old-password"))
        assertFailsWith<ServerSignInUnverifiableException> {
            host.signIn(suwayomi.shown(), ServerSecret.Basic("reader", "wrong-password"), allowCleartextPassword = true)
        }
        assertEquals(ServerSecret.Basic("reader", "old-password"), ServerSourceStore(kv).secret(SERVER_ID))
        // Once it asks for a sign-in again, the sign-in is confirmed.
        open = false
        host.signIn(suwayomi.shown(), ServerSecret.Basic("reader", "new-password"), allowCleartextPassword = true)
        assertEquals(ServerSecret.Basic("reader", "new-password"), ServerSourceStore(kv).secret(SERVER_ID))
    }

    @Test
    fun aSignInNeverSendsCredentialsItsAddressRepeats() = runTest {
        val kv = MemoryStore()
        val host = host(kv = kv)
        val named = config.copy(baseUrl = "http://komga-key-new-12345.lan")
        host.save(named, ServerSecret.ApiKey("komga-api-key-1"))
        val before = requests.size
        assertFailsWith<IllegalArgumentException> {
            host.signIn(named.shown(), ServerSecret.ApiKey("Komga-Key-New-12345"), allowCleartextPassword = false)
        }
        assertEquals(before, requests.size, "nothing is sent, DNS included")
    }

    @Test
    fun aDisabledServerIsNeverSignedInTo() = runTest {
        val kv = MemoryStore()
        val host = host(kv = kv)
        val disabled = config.copy(enabled = false)
        host.save(disabled, ServerSecret.ApiKey("komga-api-key-1"))
        val before = requests.size
        assertFailsWith<IllegalArgumentException> {
            host.signIn(disabled.shown(), ServerSecret.ApiKey("komga-api-key-2"), allowCleartextPassword = false)
        }
        assertEquals(before, requests.size, "nothing is sent for a server that makes no connection")
        assertEquals(ServerSecret.ApiKey("komga-api-key-1"), ServerSourceStore(kv).secret(SERVER_ID))
    }

    @Test
    fun aSignInStoppedByARotatedCertificateShowsItToConfirm() = runTest {
        val kv = MemoryStore()
        val rotated = ServerCertificate("cd".repeat(32), "CN=komga-new", "CN=komga-new", null, null)
        var rotatedNow = false
        val engine = { trust: ServerTlsTrust ->
            HttpClient(
                MockEngine { request ->
                    if (rotatedNow && trust.pinnedSha256 != rotated.sha256) {
                        trust.recordRejected(rotated)
                        error("certificate refused")
                    }
                    requests += request
                    when (request.url.encodedPath) {
                        "/api/v1/libraries" -> (if (request.headers["X-API-Key"] != null || request.headers[HttpHeaders.Authorization] != null) respond("[]", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json")) else respond("", HttpStatusCode.Unauthorized))
                        "/actuator/info" -> respond("""{"build":{"version":"1.11.0"}}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                        else -> respond("", HttpStatusCode.NotFound)
                    }
                },
            ) { followRedirects = false }
        }
        val host = host(kv = kv, makeClient = { _, trust -> engine(trust) })
        val pinned = config.copy(baseUrl = "https://komga.example.org", pinnedCertSha256 = "ab".repeat(32))
        host.save(pinned, ServerSecret.ApiKey("komga-api-key-1"))
        // Another process renamed it meanwhile: the row this host shows is of the earlier revision.
        ServerSourceStore(kv).update(SERVER_ID) { it.copy(displayName = "Renamed elsewhere") }
        // The server's certificate is rotated; the sign-in is the first connection to meet it.
        rotatedNow = true
        assertFailsWith<ServerSignInCertificateException> {
            host.signIn(pinned.shown(), ServerSecret.ApiKey("komga-api-key-2"), allowCleartextPassword = false)
        }
        assertEquals(ServerSecret.ApiKey("komga-api-key-1"), ServerSourceStore(kv).secret(SERVER_ID), "nothing was stored")
        assertEquals(rotated, host.summaries.value.single().rejectedCertificate)
        // Confirmed, the sign-in goes through over the new pin.
        host.trustCertificate(SERVER_ID, rotated.sha256, pinned.kind, pinned.baseUrl)
        val repinned = assertNotNull(ServerSourceStore(kv).get(SERVER_ID))
        assertEquals(rotated.sha256, repinned.pinnedCertSha256)
        host.signIn(repinned.shown(), ServerSecret.ApiKey("komga-api-key-2"), allowCleartextPassword = false)
        assertEquals(ServerSecret.ApiKey("komga-api-key-2"), ServerSourceStore(kv).secret(SERVER_ID))
    }

    @Test
    fun signingInAgainAsksTheServerAsStoredNowNotAsLastRead() = runTest {
        val kv = MemoryStore()
        val host = host(kv = kv)
        host.save(config, ServerSecret.ApiKey("komga-api-key-1"))
        // Another process moved the server; this one has not read the record since.
        ServerSourceStore(kv).update(SERVER_ID) { it.copy(baseUrl = "https://komga.example.com") }
        val before = requests.size
        assertFailsWith<ServerSignInStaleException> {
            host.signIn(config.shown(), ServerSecret.ApiKey("komga-api-key-2"), allowCleartextPassword = true)
        }
        assertEquals(before, requests.size, "the new key is never sent to the address the dialog showed but is no longer stored")
        // The list shows the server as stored now, so the dialog opens again for it.
        assertEquals("https://komga.example.com", host.summaries.value.single().baseUrl)
        // The move took the old key away (a new origin never gets it); the new one was not stored either.
        assertNull(ServerSourceStore(kv).secret(SERVER_ID))
    }

    @Test
    fun anyChangeStoredWhileSigningInRefusesTheSignIn() = runTest {
        val kv = MemoryStore()
        val signIn = MockEngine { request ->
            if (request.url.encodedPath == "/api/v1/libraries") return@MockEngine (if (request.headers["X-API-Key"] != null || request.headers[HttpHeaders.Authorization] != null) respond("[]", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json")) else respond("", HttpStatusCode.Unauthorized))
            if (request.url.encodedPath == "/actuator/info") {
                // Stored by another process while the server is asked.
                ServerSourceStore(kv).update(SERVER_ID) { it.copy(displayName = "Renamed") }
                respond("""{"build":{"version":"1.11.0"}}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
            } else {
                respond("", HttpStatusCode.NotFound)
            }
        }
        val host = host(kv = kv, makeClient = { _, _ -> HttpClient(signIn) { followRedirects = false } })
        host.save(config, ServerSecret.ApiKey("komga-api-key-1"))
        assertFailsWith<ServerSignInStaleException> {
            host.signIn(config.shown(), ServerSecret.ApiKey("komga-api-key-2"), allowCleartextPassword = true)
        }
        assertEquals(ServerSecret.ApiKey("komga-api-key-1"), ServerSourceStore(kv).secret(SERVER_ID))
        assertEquals("Renamed", ServerSourceStore(kv).get(SERVER_ID)?.displayName)
        assertEquals("Renamed", host.summaries.value.single().displayName)
    }

    @Test
    fun onlyACatalogueThatAsksForASignInCanConfirmOne() = runTest {
        val kv = MemoryStore()
        val opds = config.copy(kind = ServerKind.OPDS, baseUrl = "http://komga.lan", catalogPath = "/opds/v1.2/catalog", authMode = ServerAuthMode.BASIC, username = "reader")
        val feed = """<feed xmlns="http://www.w3.org/2005/Atom"><title>Library</title></feed>"""
        var anonymous = Triple(HttpStatusCode.Unauthorized, "", headersOf())
        var servedWithPassword = feed
        val signIn = MockEngine { request ->
            when {
                request.url.encodedPath != "/opds/v1.2/catalog" -> respond("", HttpStatusCode.NotFound)
                // Any password is served the feed, as a public one would be once the server is back.
                request.headers[HttpHeaders.Authorization] != null ->
                    respond(servedWithPassword, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/atom+xml"))
                else -> respond(anonymous.second, anonymous.first, anonymous.third)
            }
        }
        val host = host(kv = kv, makeClient = { _, _ -> HttpClient(signIn) { followRedirects = false } })
        host.save(opds, ServerSecret.Basic("reader", "old-password"))
        // A restart, a refusal that asks for nothing, a page that is not the feed: none says a sign-in is needed.
        listOf(
            Triple(HttpStatusCode.ServiceUnavailable, "", headersOf()),
            Triple(HttpStatusCode.Forbidden, "", headersOf()),
            Triple(HttpStatusCode.NotFound, "", headersOf()),
            Triple(HttpStatusCode.OK, "<html>Maintenance</html>", headersOf(HttpHeaders.ContentType, "text/html")),
            // Sent elsewhere: a login page off the server is no answer from it.
            Triple(HttpStatusCode.Found, "", headersOf(HttpHeaders.Location, "https://login.example.com/")),
        ).forEach { answer ->
            anonymous = answer
            assertFailsWith<ServerHttpException> {
                host.signIn(opds.shown(), ServerSecret.Basic("reader", "wrong-password"), allowCleartextPassword = true)
            }
            assertEquals(ServerSecret.Basic("reader", "old-password"), ServerSourceStore(kv).secret(SERVER_ID))
        }
        // Asked for a sign-in, but what answers the password is a page quoting a feed, not the feed.
        anonymous = Triple(HttpStatusCode.Unauthorized, "", headersOf())
        servedWithPassword = """<html><!-- $feed --><body>Welcome</body></html>"""
        assertFailsWith<ServerHttpException> {
            host.signIn(opds.shown(), ServerSecret.Basic("reader", "wrong-password"), allowCleartextPassword = true)
        }
        assertEquals(ServerSecret.Basic("reader", "old-password"), ServerSourceStore(kv).secret(SERVER_ID))
        servedWithPassword = feed
        // A 404 that asks for credentials, as Suwayomi answers, does.
        anonymous = Triple(HttpStatusCode.NotFound, "", headersOf(HttpHeaders.WWWAuthenticate, "Basic realm=\"opds\""))
        host.signIn(opds.shown(), ServerSecret.Basic("reader", "new-password"), allowCleartextPassword = true)
        assertEquals(ServerSecret.Basic("reader", "new-password"), ServerSourceStore(kv).secret(SERVER_ID))
    }

    @Test
    fun aCatalogueThatOpensWithoutSigningInIsAddedWithoutThePassword() = runTest {
        val feed = """<feed xmlns="http://www.w3.org/2005/Atom"><title>Library</title></feed>"""
        val engine = MockEngine { request ->
            requests += request
            if (request.url.encodedPath == "/opds") {
                respond(feed, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/atom+xml"))
            } else {
                respond("", HttpStatusCode.NotFound)
            }
        }
        val host = host(makeClient = { _, _ -> HttpClient(engine) { followRedirects = false } })
        val password = ServerSecret.Basic("reader", "any-password")
        val ready = assertIs<ServerProbeResult.Ready>(
            host.probe(ServerProbeRequest("http://komga.lan/opds", kind = ServerKind.OPDS, secret = password, allowCleartextPassword = true)),
        )
        assertTrue(ready.opensWithoutSignIn)
        assertFalse(ready.cleartextPassword, "no password was sent")
        assertTrue(requests.none { it.headers[HttpHeaders.Authorization] != null }, "the password is never sent to a catalogue that accepts any")
        assertNull(NewServerSource("Library", ready, password).secretToSave())
        assertEquals(password, NewServerSource("Library", ready.copy(opensWithoutSignIn = false), password).secretToSave())
    }

    @Test
    fun aSuwayomiThatOpensWithoutSigningInIsAddedWithoutTheCredentials() = runTest {
        val about = """{"data":{"aboutServer":{"name":"Suwayomi-Server","version":"v2.1.1867"}}}"""
        val engine = MockEngine { request ->
            requests += request
            if (request.url.encodedPath == "/api/graphql") {
                respond(about, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
            } else {
                respond("", HttpStatusCode.NotFound)
            }
        }
        val host = host(makeClient = { _, _ -> HttpClient(engine) { followRedirects = false } })
        val password = ServerSecret.Basic("reader", "any-password")
        val ready = assertIs<ServerProbeResult.Ready>(
            host.probe(ServerProbeRequest("http://suwayomi.lan", kind = ServerKind.SUWAYOMI, secret = password, allowCleartextPassword = true)),
        )
        assertTrue(ready.opensWithoutSignIn)
        assertTrue(requests.none { it.headers[HttpHeaders.Authorization] != null }, "the password is never sent to a server that accepts any")
        assertNull(NewServerSource("Suwayomi", ready, password).secretToSave())
        // Suwayomi never sends an API key: one is never saved for it, open or not.
        val key = host.probe(ServerProbeRequest("http://suwayomi.lan", kind = ServerKind.SUWAYOMI, secret = ServerSecret.ApiKey("suwayomi-key-0123")))
        assertEquals(ServerProbeResult.NeedsCredentials(ServerKind.SUWAYOMI, null), key)
    }

    @Test
    fun aServerKindOnlySignsInTheWaysItSupports() = runTest {
        val kv = MemoryStore()
        val host = host(kv = kv)
        val kavita = config.copy(kind = ServerKind.KAVITA, baseUrl = "http://kavita.lan:5000", displayName = "Kavita")
        host.save(kavita, ServerSecret.ApiKey("kavita-api-key-1"))
        val before = requests.size
        assertFailsWith<IllegalArgumentException> {
            host.signIn(kavita.shown(), ServerSecret.Basic("reader", "pass-word"), allowCleartextPassword = true)
        }
        assertEquals(before, requests.size, "a scheme the kind does not take is refused before anything is sent")
        assertEquals(ServerSecret.ApiKey("kavita-api-key-1"), ServerSourceStore(kv).secret(SERVER_ID))
        assertEquals(setOf(ServerAuthMode.API_KEY), ServerKind.KAVITA.signInModes(ServerAuthMode.API_KEY))
        assertEquals(setOf(ServerAuthMode.BASIC), ServerKind.SUWAYOMI.signInModes(ServerAuthMode.NONE))
        assertEquals(setOf(ServerAuthMode.BASIC, ServerAuthMode.API_KEY), ServerKind.KOMGA.signInModes(ServerAuthMode.BASIC))
        assertEquals(setOf(ServerAuthMode.API_KEY), ServerKind.OPDS.signInModes(ServerAuthMode.API_KEY))
        assertEquals(setOf(ServerAuthMode.BASIC), ServerKind.OPDS.signInModes(ServerAuthMode.NONE))
        assertFalse(ServerKind.OPDS.accepts(ServerSecret.ApiKey("has space key"), ServerAuthMode.API_KEY))
        assertTrue(ServerKind.OPDS.accepts(ServerSecret.ApiKey("url-safe-key-1"), ServerAuthMode.API_KEY))
    }

    @Test
    fun aSavedServerIsAdmittedByTheRealRegistryWithItsProjectedId() = runTest {
        host().save(config, ServerSecret.ApiKey("komga-api-key-1"))
        val runtime = installed.single()
        val source = runtime.descriptor.sources.single()
        assertEquals(sourceKey, source.sourceKey)
        assertEquals(PluginInstallKeys.projectedSourceId(sourceKey.packageId, "catalog"), source.sourceKey.legacyLongId)
        assertEquals("Home Komga", source.displayName)
        assertNotNull(registry.source(sourceKey), "the host-native runtime passes the production registry's validation")
    }

    @Test
    fun browseSectionsLatestAndContentMapOntoTheV2Contract() = runTest {
        host().save(config, null)
        val facade = assertNotNull(registry.source(sourceKey))
        val filters = facade.getFilterList()
        val section = filters.single() as BrowseFilterV2.Select
        assertEquals(listOf("Manga", "Books"), section.values)

        val second = facade.browse(BrowseOptionsV2(filters = listOf(section.copy(state = 1))), page = 0)
        assertEquals(listOf("books-1"), second.items.map { it.remoteId })
        assertEquals("Sample Chronicle", second.items.single().title, "control characters and padding are cleaned")

        val content = facade.content("manga-1", "unit-1")
        val pages = (content.representations.single() as UnitContentPayload.ImageSequence)
        assertEquals(ImageProgression.RIGHT_TO_LEFT, pages.progression)
        pages.pages.forEach { page ->
            assertEquals("image/*", page.mediaType)
            assertTrue(page.request.headerHints.getValue("accept").startsWith("image/"))
            assertFalse("key" in page.request.effectiveUri, "page plans never carry credentials")
        }
    }

    @Test
    fun unsupportedFormatsFailWithATypedError() = runTest {
        host().save(config, null)
        val facade = assertNotNull(registry.source(sourceKey))
        assertEquals("pdf", assertFailsWith<ServerUnsupportedContentException> { facade.content("manga-1", "pdf-unit") }.format)
    }

    @Test
    fun serverResourcesUseTheServerClientAndAreJudgedByMagicNumber() = runTest {
        val host = host()
        host.save(config, ServerSecret.ApiKey("komga-api-key-1"))
        val fetcher = host.routing { _, _ -> error("server sources must not reach the plugin content plane") }
        val page = fetcher.fetch(sourceKey, imagePlan("http://komga.lan/page/0"))
        assertEquals("image/png", page.mediaType, "PNG bytes labelled image/jpeg are stored as PNG")
        assertContentEquals(PNG_BYTES, page.copyBytes())
        assertEquals("komga-api-key-1", requests.single().headers["X-API-Key"])

        assertFailsWith<ServerHttpException> { fetcher.fetch(sourceKey, imagePlan("http://komga.lan/not-an-image")) }
        assertNull(host.thumbnail(sourceKey, "http://komga.lan/not-an-image"), "covers are best effort")
    }

    @Test
    fun otherSourcesKeepTheirFetcher() = runTest {
        val other = SourceKey(packageId = "dev.example.source", sourceId = "1")
        var delegated = false
        val fetcher = host().routing(ExtensionResourceFetcherV2 { _, _ -> delegated = true; ExtensionFetchedResourceV2(PNG_BYTES, "image/png") })
        fetcher.fetch(other, imagePlan("https://example.com/a.png"))
        assertTrue(delegated)
        assertTrue(requests.isEmpty())
    }

    @Test
    fun aSavedServerNeverChangesItsKind() = runTest {
        val host = host()
        host.save(config, ServerSecret.ApiKey("komga-api-key-1"))
        // Another kind is another package: saving it under the same id would leave the old one installed.
        assertFailsWith<IllegalArgumentException> { host.save(config.copy(kind = ServerKind.KAVITA), null) }
        assertEquals(listOf(sourceKey), installed.map { it.descriptor.sources.single().sourceKey })
        assertTrue(uninstalled.isEmpty())
        assertNotNull(registry.source(sourceKey))
        assertEquals(ServerKind.KOMGA, host.summaries.value.single().kind)
    }

    @Test
    fun aServerRemovedElsewhereStillKeepsTheKindItRunsAs() = runTest {
        val kv = MemoryStore()
        val host = host(kv)
        host.save(config, ServerSecret.ApiKey("komga-api-key-1"))
        // Another process removes it; this one still runs it.
        ServerSourceStore(kv).remove(SERVER_ID)
        assertFailsWith<IllegalArgumentException> { host.save(config.copy(kind = ServerKind.KAVITA), null) }
        assertEquals(listOf(sourceKey), installed.map { it.descriptor.sources.single().sourceKey })
        assertTrue(uninstalled.isEmpty())
        assertNotNull(registry.source(sourceKey))
        assertTrue(ServerSourceStore(kv).load().isEmpty(), "nothing was saved")
    }

    @Test
    fun aServerRemovedOrDisabledElsewhereStopsServingOnceTheListIsReadAgain() = runTest {
        val kv = MemoryStore()
        val host = host(kv)
        val other = config.copy(instanceId = OTHER_SERVER_ID, displayName = "Other")
        host.save(config, ServerSecret.ApiKey("komga-api-key-1"))
        host.save(other, ServerSecret.ApiKey("komga-api-key-2"))
        val removedClients = clients.toList().take(2)
        // Another process removes the first and disables the second; this one reads the list again.
        ServerSourceStore(kv).remove(SERVER_ID)
        ServerSourceStore(kv).put(other.copy(enabled = false))
        // A change to a third server reads the list again.
        host.save(config.copy(instanceId = THIRD_SERVER_ID, displayName = "Third"), null)
        assertEquals(setOf(sourceKey.packageId, "host.server.komga.$OTHER_SERVER_ID"), uninstalled.toSet())
        assertNull(registry.source(sourceKey))
        assertNull(host.clientFor(sourceKey))
        assertTrue(removedClients.all { it.isClosed() }, "its clients are closed")
        assertFalse(host.summaries.value.single { it.instanceId == OTHER_SERVER_ID }.active)
    }

    @Test
    fun aBrowseRefreshStopsAServerRemovedElsewhere() = runTest {
        val kv = MemoryStore()
        val host = host(kv)
        host.save(config, ServerSecret.ApiKey("komga-api-key-1"))
        ServerSourceStore(kv).remove(SERVER_ID)
        host.refresh()
        assertEquals(listOf(sourceKey.packageId), uninstalled)
        assertNull(host.clientFor(sourceKey))
        assertTrue(host.summaries.value.isEmpty())
    }

    @Test
    fun aServerChangedElsewhereStartsAgainWithItsStoredSettings() = runTest {
        val kv = MemoryStore()
        val host = host(kv)
        host.save(config, ServerSecret.ApiKey("komga-api-key-1"))
        val old = clients.toList()
        // Another process signs in again with a new key; the address stays.
        ServerSourceStore(kv).put(config, ServerSecret.ApiKey("komga-api-key-2"))
        host.refresh()
        assertEquals(2, installed.size, "started again")
        assertTrue(old.all { it.isClosed() }, "the clients made for the old key are closed")
        host.routing { _, _ -> error("unused") }.fetch(sourceKey, imagePlan("http://komga.lan/page/0"))
        assertEquals("komga-api-key-2", requests.last().headers["X-API-Key"])
        // Nothing changed since: nothing starts again.
        host.refresh()
        assertEquals(2, installed.size)
    }

    @Test
    fun aServerThatCannotStartWithSettingsStoredElsewhereStops() = runTest {
        val kv = MemoryStore()
        var failInstall = false
        val host = host(kv, beforeInstall = { check(!failInstall) { "install refused" } })
        host.save(config, ServerSecret.ApiKey("komga-api-key-1"))
        ServerSourceStore(kv).put(config.copy(baseUrl = "http://komga2.lan"), ServerSecret.ApiKey("komga-api-key-2"))
        failInstall = true
        host.refresh()
        // Never left serving with the old address and key.
        assertEquals(listOf(sourceKey.packageId), uninstalled)
        assertNull(host.clientFor(sourceKey))
        assertNull(registry.source(sourceKey))
        // Once it can start (the outage is over), the next refresh starts it with what is stored.
        failInstall = false
        host.refresh()
        assertTrue(host.summaries.value.single().active)
        assertNotNull(registry.source(sourceKey))
    }

    @Test
    fun aRefreshCancelledWhileOneServerStartsAgainStopsTheOthersStillOnOldSettings() = runTest {
        val kv = MemoryStore()
        val third = config.copy(instanceId = THIRD_SERVER_ID, displayName = "Third")
        val thirdKey = SourceKey(packageId = "host.server.komga.$THIRD_SERVER_ID", sourceId = "catalog")
        val entered = CompletableDeferred<Unit>()
        val hangs = ServerCatalogFactory { started, _, _, _ ->
            if (started.baseUrl == "http://komga2.lan") {
                entered.complete(Unit)
                awaitCancellation()
            }
            FakeCatalog
        }
        val host = host(kv, factory = hangs)
        host.save(config, ServerSecret.ApiKey("komga-api-key-1"))
        host.save(third, ServerSecret.ApiKey("komga-api-key-3"))
        // Another process gives both a new address and key; the first to start again hangs.
        val other = ServerSourceStore(kv)
        other.put(config.copy(baseUrl = "http://komga2.lan"), ServerSecret.ApiKey("komga-api-key-2"))
        other.put(third.copy(baseUrl = "http://komga2.lan"), ServerSecret.ApiKey("komga-api-key-4"))
        val refresh = launch { host.refresh() }
        entered.await()
        refresh.cancel()
        refresh.join()
        // Neither is left serving with its old address and key.
        assertNull(host.clientFor(sourceKey))
        assertNull(host.clientFor(thirdKey))
        assertEquals(setOf(sourceKey.packageId, thirdKey.packageId), uninstalled.toSet())
    }

    @Test
    fun aServerStoredAgainWithTheSameSettingsStillShowsWhatItRefuses() = runTest {
        val kv = MemoryStore()
        val host = host(kv)
        val secure = config.copy(baseUrl = "https://komga.example.org")
        host.save(secure, ServerSecret.ApiKey("komga-api-key-1"))
        val before = installed.size
        val earlier = ServerCertificate("cd".repeat(32), "CN=earlier", "CN=earlier", null, null)
        trusts.last().recordRejected(earlier)
        // Another process stores the same settings and key again: only the revision is new (it
        // may be one removed and added back), so it starts again, and what it refused before is gone.
        ServerSourceStore(kv).put(secure, ServerSecret.ApiKey("komga-api-key-1"))
        host.refresh()
        assertEquals(before + 1, installed.size)
        assertNull(host.summaries.value.single().rejectedCertificate)
        // What the new connection refuses is shown, and can be confirmed for the server stored now.
        val certificate = ServerCertificate("ef".repeat(32), "CN=new", "CN=new", null, null)
        trusts.last().recordRejected(certificate)
        assertEquals(certificate, host.summaries.value.single().rejectedCertificate)
        host.trustCertificate(SERVER_ID, certificate.sha256, secure.kind, secure.baseUrl)
        assertEquals(certificate.sha256, ServerSourceStore(kv).get(SERVER_ID)?.pinnedCertSha256)
    }

    @Test
    fun aServerStoredAgainWithTheSameSettingsThatCannotStartStops() = runTest {
        val kv = MemoryStore()
        var failInstall = false
        val host = host(kv, beforeInstall = { check(!failInstall) { "install refused" } })
        host.save(config, ServerSecret.ApiKey("komga-api-key-1"))
        // Removed and added back elsewhere with the same settings: the one running is not that one.
        ServerSourceStore(kv).put(config, ServerSecret.ApiKey("komga-api-key-1"))
        failInstall = true
        host.refresh()
        assertEquals(listOf(sourceKey.packageId), uninstalled)
        assertNull(host.clientFor(sourceKey))
    }

    @Test
    fun aNewRuntimeNeverFetchesWithThePreviousCredentials() = runTest {
        val kv = MemoryStore()
        var failInstall = false
        var asked: kotlinx.coroutines.Deferred<ServerHttpClient?>? = null
        lateinit var host: ServerSourceRuntimeHost
        host = host(kv, beforeInstall = {
            // A page is fetched while the new runtime is being installed.
            asked = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { host.clientFor(sourceKey) }
            check(!failInstall) { "install refused" }
        })
        host.save(config, ServerSecret.ApiKey("komga-api-key-1"))
        val first = host.clientFor(sourceKey)
        host.save(config, ServerSecret.ApiKey("komga-api-key-2"))
        // It waited for the switch: the client of the runtime serving after it, never the previous one.
        val during = asked!!.await()
        assertNotNull(during)
        assertTrue(during !== first)
        assertTrue(during === host.clientFor(sourceKey))
        // A failed install: the one still serving, with its own runtime.
        failInstall = true
        assertFails { host.save(config, ServerSecret.ApiKey("komga-api-key-3")) }
        assertTrue(asked!!.await() === during)
        assertTrue(during === host.clientFor(sourceKey))
    }

    @Test
    fun aRetryThatFailsBeforeTheHandshakeKeepsTheCertificateStillToConfirm() = runTest {
        val kv = MemoryStore()
        val certificate = ServerCertificate("ab".repeat(32), "CN=komga2", "CN=komga2", null, null)
        val moved = config.copy(baseUrl = "https://komga2.example.org")
        var refuse = false
        var offline = false
        val signsIn = ServerCatalogFactory { started, _, _, _ ->
            if (started.baseUrl == moved.baseUrl) {
                if (offline) error("unreachable")
                if (refuse) {
                    trusts.last().recordRejected(certificate)
                    error("certificate refused")
                }
            }
            FakeCatalog
        }
        val host = host(kv, factory = signsIn)
        host.save(config.copy(baseUrl = "https://komga.example.org"), null)
        ServerSourceStore(kv).put(moved, null)
        refuse = true
        host.refresh()
        assertEquals(certificate, host.summaries.value.single().rejectedCertificate)
        // The next refresh tries again and fails before any certificate is seen.
        offline = true
        host.refresh()
        assertEquals(certificate, host.summaries.value.single().rejectedCertificate)
        offline = false
        refuse = false
        host.trustCertificate(SERVER_ID, certificate.sha256, moved.kind, moved.baseUrl)
        assertTrue(host.summaries.value.single().active)
    }

    @Test
    fun aServerThatNeverRanIsNotUninstalled() = runTest {
        val kv = MemoryStore()
        // No catalogue for this kind in this build: nothing is installed, so nothing is uninstalled
        // (an uninstall also ends every browser sign-in in progress).
        val host = host(kv, factory = ServerCatalogFactory { _, _, _, _ -> null })
        host.save(config, ServerSecret.ApiKey("komga-api-key-1"))
        host.update(SERVER_ID) { it.copy(displayName = "Renamed") }
        host.remove(SERVER_ID)
        assertTrue(uninstalled.isEmpty())
    }

    @Test
    fun aServerMovedElsewhereToAnAddressThatRefusesItsCertificateStillShowsIt() = runTest {
        val kv = MemoryStore()
        val certificate = ServerCertificate("ab".repeat(32), "CN=komga2", "CN=komga2", null, null)
        val moved = config.copy(baseUrl = "https://komga2.example.org")
        var refuse = false
        val signsIn = ServerCatalogFactory { started, _, _, _ ->
            if (refuse && started.baseUrl == moved.baseUrl) {
                trusts.last().recordRejected(certificate)
                error("certificate refused")
            }
            FakeCatalog
        }
        val host = host(kv, factory = signsIn)
        host.save(config.copy(baseUrl = "https://komga.example.org"), null)
        ServerSourceStore(kv).put(moved, null)
        refuse = true
        host.refresh()
        val summary = host.summaries.value.single()
        assertFalse(summary.active)
        assertNull(host.clientFor(sourceKey), "never left serving at the old address")
        // Stopping the old runtime keeps what the new address showed, so it can be confirmed.
        assertEquals(certificate, summary.rejectedCertificate)
        refuse = false
        host.trustCertificate(SERVER_ID, certificate.sha256, moved.kind, moved.baseUrl)
        assertTrue(host.summaries.value.single().active)
    }

    @Test
    fun aRefreshCancelledWhileAServerStartsAgainStopsItsOldRuntime() = runTest {
        val kv = MemoryStore()
        val moved = config.copy(baseUrl = "http://komga2.lan")
        val entered = CompletableDeferred<Unit>()
        val hangs = ServerCatalogFactory { started, _, _, _ ->
            if (started.baseUrl == moved.baseUrl) {
                entered.complete(Unit)
                awaitCancellation()
            }
            FakeCatalog
        }
        val host = host(kv, factory = hangs)
        host.save(config, ServerSecret.ApiKey("komga-api-key-1"))
        ServerSourceStore(kv).put(moved, ServerSecret.ApiKey("komga-api-key-2"))
        val refresh = launch { host.refresh() }
        entered.await()
        refresh.cancel()
        refresh.join()
        assertTrue(refresh.isCancelled)
        // The runtime started with the old address and key is gone, cancelled or not.
        assertEquals(listOf(sourceKey.packageId), uninstalled)
        assertNull(host.clientFor(sourceKey))
        assertNull(registry.source(sourceKey))
    }

    @Test
    fun aRecordThatDoesNotParseStopsNoServer() = runTest {
        val kv = MemoryStore()
        val host = host(kv)
        host.save(config, ServerSecret.ApiKey("komga-api-key-1"))
        kv.values[ServerSourceStore.RECORD_KEY] = "{not json"
        host.refresh()
        assertTrue(uninstalled.isEmpty())
        assertNotNull(host.clientFor(sourceKey))
    }

    @Test
    fun aRecordThatCannotBeOpenedStopsNoServer() = runTest {
        val kv = MemoryStore()
        val host = host(kv)
        host.save(config, ServerSecret.ApiKey("komga-api-key-1"))
        // Another (newer) version writes a record this one cannot open.
        kv.putString(ServerSourceStore.RECORD_KEY, "{\"version\":999}")
        assertFails { host.update(SERVER_ID) { it.copy(displayName = "Renamed") } }
        assertTrue(uninstalled.isEmpty())
        assertNotNull(host.clientFor(sourceKey))
    }

    @Test
    fun aServerReplacedElsewhereByAnotherKindIsNeverEditedIntoIt() = runTest {
        val kv = MemoryStore()
        val host = host(kv)
        host.save(config, ServerSecret.ApiKey("komga-api-key-1"))
        // Another process removes it and adds another kind with the same id.
        val other = ServerSourceStore(kv)
        other.remove(SERVER_ID)
        other.put(config.copy(kind = ServerKind.KAVITA, displayName = "Kavita"))
        assertFailsWith<IllegalArgumentException> { host.update(SERVER_ID) { it.copy(displayName = "Renamed") } }
        assertEquals(listOf(sourceKey), installed.map { it.descriptor.sources.single().sourceKey })
        // The list read since no longer stores that Komga: it stops serving here too.
        assertEquals(listOf(sourceKey.packageId), uninstalled)
        assertNull(registry.source(sourceKey))
        assertEquals("Kavita", ServerSourceStore(kv).get(SERVER_ID)?.displayName, "nothing was written")
        // What the list shows is the stored Kavita, which does not run here.
        val summary = host.summaries.value.single()
        assertEquals(ServerKind.KAVITA, summary.kind)
        assertFalse(summary.active)
        assertNull(summary.rejectedCertificate)
        // The Komga still running here refuses a certificate: the Kavita never shows it.
        trusts.last().recordRejected(ServerCertificate("ab".repeat(32), "CN=komga", "CN=komga", null, null))
        assertNull(host.summaries.value.single().rejectedCertificate)
    }

    @Test
    fun aCertificateTheReplacedConnectionRefusedIsNeverShown() = runTest {
        val host = host()
        host.save(config.copy(baseUrl = "https://komga.example.org"), null)
        val old = trusts.last()
        host.save(config.copy(baseUrl = "https://komga.example.net"), null)
        assertTrue(trusts.last() !== old)
        old.recordRejected(ServerCertificate("ab".repeat(32), "CN=old", "CN=old", null, null))
        assertNull(host.summaries.value.single().rejectedCertificate)
        val certificate = ServerCertificate("cd".repeat(32), "CN=komga", "CN=komga", null, null)
        trusts.last().recordRejected(certificate)
        assertEquals(certificate, host.summaries.value.single().rejectedCertificate)
        // Once it is taken down, nothing it refused is shown either.
        host.save(config.copy(baseUrl = "https://komga.example.net", enabled = false), null)
        trusts.last().recordRejected(ServerCertificate("ef".repeat(32), "CN=late", "CN=late", null, null))
        assertNull(host.summaries.value.single().rejectedCertificate)
    }

    @Test
    fun aCertificateSeenAtOneAddressIsNeverShownOrPinnedForAnother() = runTest {
        val kv = MemoryStore()
        val host = host(kv)
        val first = config.copy(baseUrl = "https://komga.example.org")
        host.save(first, null)
        val certificate = ServerCertificate("ab".repeat(32), "CN=first", "CN=first", null, null)
        trusts.last().recordRejected(certificate)
        assertEquals(certificate, host.summaries.value.single().rejectedCertificate)
        // Another process moves it to another address; an unrelated save here reads the list again.
        ServerSourceStore(kv).update(SERVER_ID) { it.copy(baseUrl = "https://komga.example.net") }
        host.save(config.copy(instanceId = OTHER_SERVER_ID, displayName = "Other"), null)
        val moved = host.summaries.value.single { it.instanceId == SERVER_ID }
        // It starts again at the new address: what the old connection refused is not its.
        assertTrue(moved.active, "what runs is the server at the new address")
        assertNull(moved.rejectedCertificate)
        // Confirming what was shown for the old address never pins it for the new one.
        assertFailsWith<IllegalArgumentException> { host.trustCertificate(SERVER_ID, certificate.sha256, first.kind, first.baseUrl) }
        assertNull(ServerSourceStore(kv).get(SERVER_ID)?.pinnedCertSha256)
        // A refusal the old connection reports later is not shown either.
        trusts.first().recordRejected(ServerCertificate("cd".repeat(32), "CN=late", "CN=late", null, null))
        assertNull(host.summaries.value.single { it.instanceId == SERVER_ID }.rejectedCertificate)
    }

    @Test
    fun aCertificateRefusedWhileActivatingCanStillBeConfirmed() = runTest {
        val kv = MemoryStore()
        var refuse = true
        val certificate = ServerCertificate("ab".repeat(32), "CN=komga", "CN=komga", null, null)
        // A protocol that signs in while activating, refused by the server's certificate.
        val signsIn = ServerCatalogFactory { _, _, _, _ ->
            if (refuse) {
                trusts.last().recordRejected(certificate)
                error("certificate refused")
            }
            FakeCatalog
        }
        val host = host(kv, factory = signsIn)
        val secure = config.copy(baseUrl = "https://komga.example.org")
        assertFailsWith<IllegalStateException> { host.save(secure, null) }
        val summary = host.summaries.value.single()
        assertFalse(summary.active)
        assertEquals(certificate, summary.rejectedCertificate)
        refuse = false
        host.trustCertificate(SERVER_ID, certificate.sha256, secure.kind, secure.baseUrl)
        assertTrue(host.summaries.value.single().active)
        assertNull(host.summaries.value.single().rejectedCertificate)
        // Started again, it is the same: one failing start still shows what it refused.
        refuse = true
        val again = host(kv, factory = signsIn)
        again.start()
        assertEquals(certificate, again.summaries.value.single().rejectedCertificate)
    }

    @Test
    fun theClientForOtherUrlsNeverSharesThePinOrThePrompt() = runTest {
        val host = host()
        val pinned = config.copy(baseUrl = "https://books.example.org", pinnedCertSha256 = "ab".repeat(32))
        host.save(pinned, null)
        val external = externalTrusts.last()
        assertTrue(external !== trusts.last())
        assertNull(external.pinnedSha256, "the same host on another port gets the system's verdict")
        // The same scheme, host and port outside the base path keeps the pin, never the prompt.
        val sameServer = externalTrusts[externalTrusts.size - 2]
        assertEquals("ab".repeat(32), sameServer.pinnedSha256)
        sameServer.recordRejected(ServerCertificate("ef".repeat(32), "CN=outside", "CN=outside", null, null))
        assertNull(host.summaries.value.single().rejectedCertificate)
        external.recordRejected(ServerCertificate("cd".repeat(32), "CN=other-port", "CN=other-port", null, null))
        assertNull(host.summaries.value.single().rejectedCertificate)
    }

    @Test
    fun aFailedEnableLeavesNoPromptOnTheDisabledServer() = runTest {
        val kv = MemoryStore()
        var refuse = false
        val certificate = ServerCertificate("ab".repeat(32), "CN=komga", "CN=komga", null, null)
        val signsIn = ServerCatalogFactory { _, _, _, _ ->
            if (refuse) {
                trusts.last().recordRejected(certificate)
                error("certificate refused")
            }
            FakeCatalog
        }
        val host = host(kv, factory = signsIn)
        val secure = config.copy(baseUrl = "https://komga.example.org", enabled = false)
        host.save(secure, null)
        refuse = true
        assertFailsWith<IllegalStateException> { host.update(SERVER_ID) { it.copy(enabled = true) } }
        val summary = host.summaries.value.single()
        assertFalse(summary.enabled, "the enable was rolled back")
        assertNull(summary.rejectedCertificate)
        assertFailsWith<IllegalArgumentException> { host.trustCertificate(SERVER_ID, certificate.sha256, secure.kind, secure.baseUrl) }
        assertNull(ServerSourceStore(kv).get(SERVER_ID)?.pinnedCertSha256)
    }

    @Test
    fun aServerRemovedAndAddedBackElsewhereBetweenTwoReadsForgetsWhatItsAttemptRefused() = runTest {
        val kv = MemoryStore()
        val certificate = ServerCertificate("ab".repeat(32), "CN=komga", "CN=komga", null, null)
        var refuse = true
        val signsIn = ServerCatalogFactory { scoped, _, _, _ ->
            if (refuse && scoped.instanceId == SERVER_ID) {
                trusts.last().recordRejected(certificate)
                error("certificate refused")
            }
            FakeCatalog
        }
        val host = host(kv, factory = signsIn)
        val secure = config.copy(baseUrl = "https://komga.example.org")
        assertFailsWith<IllegalStateException> { host.save(secure, null) }
        refuse = false
        // Removed and added back elsewhere, same id, kind and address, before this host reads the list again.
        ServerSourceStore(kv).remove(SERVER_ID)
        ServerSourceStore(kv).put(secure)
        // Confirmed before the list is read again: the store transaction sees another revision.
        assertFailsWith<IllegalArgumentException> { host.trustCertificate(SERVER_ID, certificate.sha256, secure.kind, secure.baseUrl) }
        assertNull(ServerSourceStore(kv).get(SERVER_ID)?.pinnedCertSha256)
        host.save(config.copy(instanceId = OTHER_SERVER_ID, displayName = "Other"), null)
        assertNull(host.summaries.value.single { it.instanceId == SERVER_ID }.rejectedCertificate)
    }

    @Test
    fun aPromptOfTheRunningConnectionIsNeverPinnedForAServerAddedBackElsewhere() = runTest {
        val kv = MemoryStore()
        val host = host(kv)
        val secure = config.copy(baseUrl = "https://komga.example.org")
        host.save(secure, null)
        val certificate = ServerCertificate("ab".repeat(32), "CN=komga", "CN=komga", null, null)
        trusts.last().recordRejected(certificate)
        assertEquals(certificate, host.summaries.value.single().rejectedCertificate)
        // Removed and added back elsewhere, same id, kind and address; this host still runs the old one.
        ServerSourceStore(kv).remove(SERVER_ID)
        ServerSourceStore(kv).put(secure)
        assertFailsWith<IllegalArgumentException> { host.trustCertificate(SERVER_ID, certificate.sha256, secure.kind, secure.baseUrl) }
        assertNull(ServerSourceStore(kv).get(SERVER_ID)?.pinnedCertSha256)
        host.save(config.copy(instanceId = OTHER_SERVER_ID, displayName = "Other"), null)
        assertNull(host.summaries.value.single { it.instanceId == SERVER_ID }.rejectedCertificate)
    }

    @Test
    fun aFailedRetryThatRefusedNothingKeepsWhatTheEarlierAttemptRefused() = runTest {
        val kv = MemoryStore()
        val certificate = ServerCertificate("ab".repeat(32), "CN=komga", "CN=komga", null, null)
        var mode = "refuse"
        val factory = ServerCatalogFactory { _, _, _, _ ->
            when (mode) {
                "refuse" -> {
                    trusts.last().recordRejected(certificate)
                    error("certificate refused")
                }
                "fail" -> error("failed before connecting")
                else -> FakeCatalog
            }
        }
        val host = host(kv, factory = factory)
        val secure = config.copy(baseUrl = "https://komga.example.org")
        assertFailsWith<IllegalStateException> { host.save(secure, null) }
        assertEquals(certificate, host.summaries.value.single().rejectedCertificate)
        mode = "fail"
        assertFailsWith<IllegalStateException> { host.update(SERVER_ID) { it.copy(displayName = "Renamed") } }
        assertEquals(secure.displayName, host.summaries.value.single().displayName, "the edit was undone")
        assertEquals(certificate, host.summaries.value.single().rejectedCertificate, "the earlier refusal is still shown")
        mode = "serve"
        host.trustCertificate(SERVER_ID, certificate.sha256, secure.kind, secure.baseUrl)
        assertTrue(host.summaries.value.single().active)
    }

    @Test
    fun aFailedDisableKeepsWhatTheServerRefused() = runTest {
        val kv = MemoryStore()
        val certificate = ServerCertificate("ab".repeat(32), "CN=komga", "CN=komga", null, null)
        var refuse = true
        val factory = ServerCatalogFactory { _, _, _, _ ->
            if (refuse) {
                trusts.last().recordRejected(certificate)
                error("certificate refused")
            }
            FakeCatalog
        }
        var uninstallFails = false
        val host = host(kv, factory = factory, beforeUninstall = { if (uninstallFails) error("uninstall failed") })
        val secure = config.copy(baseUrl = "https://komga.example.org")
        refuse = false
        host.save(secure, null)
        // The running connection refuses the certificate the server shows now.
        trusts.last().recordRejected(certificate)
        uninstallFails = true
        // A disable makes no attempt of its own; undone, the server shows what it refused before.
        assertFailsWith<IllegalStateException> { host.update(SERVER_ID) { it.copy(enabled = false) } }
        uninstallFails = false
        assertTrue(ServerSourceStore(kv).get(SERVER_ID)?.enabled == true, "the disable was undone")
        assertEquals(certificate, host.summaries.value.single().rejectedCertificate)
        host.trustCertificate(SERVER_ID, certificate.sha256, secure.kind, secure.baseUrl)
        assertEquals(certificate.sha256, ServerSourceStore(kv).get(SERVER_ID)?.pinnedCertSha256)
        assertTrue(host.summaries.value.single().active)
    }

    @Test
    fun aClientThatFailsToBuildIsTheErrorReportedThoughCleanupFails() {
        val trust = ServerTlsTrust(config.address.host, pinnedSha256 = null)
        for (failing in 1..2) {
            var built = 0
            val error = assertFailsWith<IllegalStateException> {
                ServerPlatformClients.create(config.address, trust) { _, _ ->
                    if (built++ < failing) HttpClient(CloseFailingEngineFactory(engine)) { followRedirects = false } else error("build failed")
                }
            }
            assertEquals("build failed", error.message, "client $failing: never the cleanup's error instead")
            // Ktor reports a failed engine close wrapped; the cause is the engine's own error.
            val cleanup = error.suppressedExceptions.single()
            assertEquals("close failed", rootCause(cleanup).message)
            assertEquals(List(failing - 1) { "close failed" }, cleanup.suppressedExceptions.map { rootCause(it).message })
        }
    }

    @Test
    fun anIdThatWouldKeepACredentialIsLeftOutOfItsPageAlone() = runTest {
        val key = "zkFMNLJUomMW5kYVsZZZYqTHcx8usigY"
        // Percent-encoded, the key cannot be replaced by its placeholder as written.
        val encoded = "%" + key.first().code.toString(16) + key.drop(1)
        val catalog = object : ServerCatalog by FakeCatalog {
            override suspend fun latest(page: Int) = browse(null, page)
            override suspend fun browse(sectionId: String?, page: Int) = ServerPage(
                listOf(ServerPublication("bad-$encoded", "Bad"), ServerPublication("good-1", "Good"), ServerPublication("keyed-$key", "Keyed")),
                hasNextPage = true,
            )
            override suspend fun units(publicationId: String, page: Int) =
                ServerPage(listOf(ServerUnit("u-$encoded", "Bad"), ServerUnit("u-1", "C1")), hasNextPage = true)
        }
        val urls = ServerHttpClient.forTesting(
            address = SelfHostedAddressPolicy.parse(config.baseUrl),
            client = HttpClient(engine),
            authenticator = { ServerCredentialInjection() },
            resolver = { listOf("192.168.1.10") },
            secrets = listOf(key),
        )
        val source = ServerExtensionSourceV2(serverPackageDescriptor(config, catalog).sources.single(), catalog, urls)

        val titles = source.latest(0)
        assertEquals(listOf("good-1", "keyed-${ServerUrlCredentials.PLACEHOLDER}"), titles.items.map { it.remoteId })
        assertTrue(titles.hasNextPage, "the pages after it are still reached")
        val units = source.units("good-1", 0)
        assertEquals(listOf("u-1"), units.items.map { it.remoteId })
        assertTrue(units.hasNextPage)
        // Asked for by itself, it is a typed refusal.
        val refused = assertFailsWith<ServerHttpException> { source.details("bad-$encoded") }
        assertEquals(ServerHttpException.Kind.POLICY, refused.kind)
        assertEquals("good-1", source.details("good-1").remoteId)
    }

    @Test
    fun serverTextNeverKeepsACredentialItsCleaningJoins() = runTest {
        val key = "zkFMNLJUomMW5kYVsZZZYqTHcx8usigY"
        // Split by a control character or a run of spaces, the key is not found as received; cleaning joins it again.
        val split = key.take(10) + "\u0000" + key.drop(10)
        val spaced = "hunter  two"
        // Split by half a character, which the length cut would otherwise drop after the check.
        val halved = key.take(10) + "\uD800" + key.drop(10)
        val catalog = object : ServerCatalog by FakeCatalog {
            override suspend fun latest(page: Int) = browse(null, page)
            override suspend fun browse(sectionId: String?, page: Int) = ServerPage(
                listOf(
                    ServerPublication("p-1", "Title $split", description = "About $split", author = "By hunter \t two", artist = halved),
                    ServerPublication("p-2", "Plain", description = "  kept\u0007 text "),
                ),
                hasNextPage = false,
            )
        }
        val urls = ServerHttpClient.forTesting(
            address = SelfHostedAddressPolicy.parse(config.baseUrl),
            client = HttpClient(engine),
            authenticator = { ServerCredentialInjection() },
            resolver = { listOf("192.168.1.10") },
            secrets = listOf(key, spaced.replace("  ", " ")),
        )
        val source = ServerExtensionSourceV2(serverPackageDescriptor(config, catalog).sources.single(), catalog, urls)
        val items = source.latest(0).items
        val kept = items.flatMap { listOfNotNull(it.title, it.description, it.author, it.artist) }
        assertTrue(kept.none { key in it || "hunter two" in it }, kept.toString())
        assertEquals("kept text", items.last().description)
        assertEquals("Plain", items.last().title)
    }

    @Test
    fun aPageWhoseEveryEntryIsLeftOutNeverEndsTheListing() = runTest {
        val key = "zkFMNLJUomMW5kYVsZZZYqTHcx8usigY"
        val encoded = "%" + key.first().code.toString(16) + key.drop(1)
        val fetched = mutableListOf<Int>()
        val searched = mutableListOf<Int>()
        val catalog = object : ServerCatalog by FakeCatalog {
            override suspend fun latest(page: Int) = browse(null, page)
            override suspend fun browse(sectionId: String?, page: Int): ServerPage<ServerPublication> {
                fetched += page
                return when (page) {
                    0, 1 -> ServerPage(listOf(ServerPublication("bad-$page-$encoded", "Bad")), hasNextPage = true)
                    2 -> ServerPage(listOf(ServerPublication("good-2", "Good")), hasNextPage = true)
                    else -> ServerPage(listOf(ServerPublication("good-$page", "Good")), hasNextPage = false)
                }
            }
            override suspend fun units(publicationId: String, page: Int) = when (page) {
                0 -> ServerPage(listOf(ServerUnit("u-$encoded", "Bad")), hasNextPage = true)
                else -> ServerPage(listOf(ServerUnit("u-$page", "C$page")), hasNextPage = false)
            }
            override suspend fun search(query: String, page: Int): ServerPage<ServerPublication> {
                searched += page
                return ServerPage(listOf(ServerPublication("bad-$page-$encoded", "Bad")), hasNextPage = page < 50)
            }
        }
        val urls = ServerHttpClient.forTesting(
            address = SelfHostedAddressPolicy.parse(config.baseUrl),
            client = HttpClient(engine),
            authenticator = { ServerCredentialInjection() },
            resolver = { listOf("192.168.1.10") },
            secrets = listOf(key),
        )
        val source = ServerExtensionSourceV2(serverPackageDescriptor(config, catalog).sources.single(), catalog, urls)

        val first = source.latest(0)
        assertEquals(listOf("good-2"), first.items.map { it.remoteId })
        assertTrue(first.hasNextPage)
        // The next page goes on from where the first one ended, never back over it.
        val second = source.latest(1)
        assertEquals(listOf("good-3"), second.items.map { it.remoteId })
        assertFalse(second.hasNextPage)
        assertEquals(listOf(0, 1, 2, 3), fetched)
        // Asking for a page again (a retry) reads the same server pages, never back over earlier ones.
        assertEquals(listOf("good-3"), source.latest(1).items.map { it.remoteId })
        assertEquals(listOf(0, 1, 2, 3, 3), fetched)
        // Asking for the first page again starts afresh.
        assertEquals(listOf("good-2"), source.latest(0).items.map { it.remoteId })

        assertEquals(listOf("u-1"), source.units("good-2", 0).items.map { it.remoteId })
        // A server whose every page is left out is read a bounded number of pages, then refused:
        // an empty page that says more follow would read as the end of the listing.
        assertEquals(ServerHttpException.Kind.HTTP, assertFailsWith<ServerHttpException> { source.search("x", 0) }.kind)
        assertEquals(9, searched.size, "the first page and at most eight after it: $searched")
    }

    @Test
    fun aRetriedPageNeverMovesThePagesAfterIt() = runTest {
        val key = "zkFMNLJUomMW5kYVsZZZYqTHcx8usigY"
        val encoded = "%" + key.first().code.toString(16) + key.drop(1)
        var bad = setOf(1)
        val fetched = mutableListOf<Int>()
        val catalog = object : ServerCatalog by FakeCatalog {
            override suspend fun latest(page: Int): ServerPage<ServerPublication> {
                fetched += page
                val id = if (page in bad) "bad-$encoded" else "good-$page"
                return ServerPage(listOf(ServerPublication(id, "T$page")), hasNextPage = page < MANY_PAGES)
            }
            override suspend fun search(query: String, page: Int) =
                ServerPage(listOf(ServerPublication("found-$page", "F")), hasNextPage = true)
        }
        val urls = ServerHttpClient.forTesting(
            address = SelfHostedAddressPolicy.parse(config.baseUrl),
            client = HttpClient(engine),
            authenticator = { ServerCredentialInjection() },
            resolver = { listOf("192.168.1.10") },
            secrets = listOf(key),
        )
        val descriptor = serverPackageDescriptor(config, catalog).sources.single()
        val source = ServerExtensionSourceV2(descriptor, catalog, urls)

        assertEquals(listOf("good-0"), source.latest(0).items.map { it.remoteId })
        assertEquals(listOf("good-2"), source.latest(1).items.map { it.remoteId }, "server page 1 is skipped")
        // Server page 1 now has something to show: a retry of page 1 shows it, and page 2 still
        // starts after what page 1 showed the first time, never over it again.
        bad = emptySet()
        assertEquals(listOf("good-1"), source.latest(1).items.map { it.remoteId })
        assertEquals(listOf("good-3"), source.latest(2).items.map { it.remoteId })

        // Read over from the first page, a listing that skipped a page is never reused: no page is
        // passed over (a migration reads every chapter there is).
        assertEquals(listOf("good-0"), source.latest(0).items.map { it.remoteId })
        assertEquals(listOf("good-1"), source.latest(1).items.map { it.remoteId })
        assertEquals(listOf("good-2"), source.latest(2).items.map { it.remoteId }, "server page 2 is read")

        // That one never skipped: read over, it is kept, and a page that is now all left out never
        // reads into the range the next page starts at.
        bad = setOf(1, 2)
        assertEquals(listOf("good-0"), source.latest(0).items.map { it.remoteId }, "the same first page keeps the listing")
        val before = fetched.size
        assertEquals(ServerHttpException.Kind.HTTP, assertFailsWith<ServerHttpException> { source.latest(1) }.kind)
        assertEquals(listOf(1), fetched.drop(before), "server page 2 is page 2's: $fetched")
        bad = emptySet()

        // Another reader starting the same listing over leaves one already under way undisturbed.
        val reader = ServerExtensionSourceV2(descriptor, catalog, urls)
        reader.latest(0)
        reader.latest(1)
        reader.latest(0)
        assertEquals(listOf("good-2"), reader.latest(2).items.map { it.remoteId })

        // A later page of a listing never started here is refused, never guessed.
        val fresh = ServerExtensionSourceV2(descriptor, catalog, urls)
        assertEquals(ServerHttpException.Kind.HTTP, assertFailsWith<ServerHttpException> { fresh.latest(3) }.kind)
        assertEquals(ServerHttpException.Kind.HTTP, assertFailsWith<ServerHttpException> { fresh.units("good-0", 1) }.kind)
        // Nor one whose listing was dropped for newer ones.
        fresh.latest(0)
        fresh.latest(1)
        repeat(64) { fresh.search("q$it", 0) }
        assertEquals(ServerHttpException.Kind.HTTP, assertFailsWith<ServerHttpException> { fresh.latest(2) }.kind)
        // Nor a page past the most one listing remembers.
        fresh.latest(0)
        for (page in 1 until 10_000) fresh.latest(page)
        assertEquals(ServerHttpException.Kind.HTTP, assertFailsWith<ServerHttpException> { fresh.latest(10_000) }.kind)
    }

    @Test
    fun aMigrationReadsEveryServerPageOrNothing() = runTest {
        val key = "zkFMNLJUomMW5kYVsZZZYqTHcx8usigY"
        val encoded = "%" + key.first().code.toString(16) + key.drop(1)
        var bad = setOf(0)
        val catalog = object : ServerCatalog by FakeCatalog {
            override suspend fun units(publicationId: String, page: Int): ServerPage<ServerUnit> {
                val units = listOf(ServerUnit("u-$page", "C$page")) +
                    if (page in bad) listOf(ServerUnit("u-$page-$encoded", "Bad")) else emptyList()
                return ServerPage(units, hasNextPage = page < 2)
            }
        }
        val urls = ServerHttpClient.forTesting(
            address = SelfHostedAddressPolicy.parse(config.baseUrl),
            client = HttpClient(engine),
            authenticator = { ServerCredentialInjection() },
            resolver = { listOf("192.168.1.10") },
            secrets = listOf(key),
        )
        val source = ServerExtensionSourceV2(serverPackageDescriptor(config, catalog).sources.single(), catalog, urls)

        // Browsing leaves the unit out; a migration refuses the page instead of losing its progress.
        assertEquals(listOf("u-0"), source.units("p", 0).items.map { it.remoteId })
        assertEquals(ServerHttpException.Kind.POLICY, assertFailsWith<ServerHttpException> { source.migrationUnits("p", 0) }.kind)
        // A migration reads the server's own pages, whatever the app's reading of the listing recorded.
        bad = emptySet()
        assertEquals(listOf("u-1"), source.migrationUnits("p", 1).items.map { it.remoteId })
        assertEquals(listOf("u-2"), source.migrationUnits("p", 2).items.map { it.remoteId })
    }

    @Test
    fun serverTextNeverKeepsTheServersKey() = runTest {
        val key = "zkFMNLJUomMW5kYVsZZZYqTHcx8usigY"
        val encoded = "%" + key.first().code.toString(16) + key.drop(1)
        val catalog = object : ServerCatalog by FakeCatalog {
            override suspend fun details(publicationId: String): ServerPublication = ServerPublication(
                id = publicationId,
                title = "Feed https://books.example.org/opds?apikey=$key",
                author = "by $key",
                description = "Read it at https://books.example.org/api/opds/$key/series/1",
                genres = listOf("tag-$key", "fine"),
                artist = "encoded $encoded",
                status = "token=$key",
            )
            override suspend fun sections(): List<ServerSection> = listOf(
                ServerSection("s-1", "Shelf $encoded"),
                ServerSection("s-2", " Completed "),
            )
            override suspend fun content(publicationId: String, unitId: String): ServerUnitContent =
                ServerUnitContent.Unsupported(if (unitId == "u-1") "pdf" else "key=$key")
            override suspend fun units(publicationId: String, page: Int): ServerPage<ServerUnit> =
                ServerPage(listOf(ServerUnit("u-1", "Chapter $key")), hasNextPage = false)
        }
        val urls = ServerHttpClient.forTesting(
            address = SelfHostedAddressPolicy.parse(config.baseUrl),
            client = HttpClient(engine),
            authenticator = { ServerCredentialInjection() },
            resolver = { listOf("192.168.1.10") },
            secrets = listOf(key),
        )
        val source = ServerExtensionSourceV2(serverPackageDescriptor(config, catalog).sources.single(), catalog, urls)

        val details = source.details("p")
        val kept = listOfNotNull(details.title, details.author, details.description) + details.genre.orEmpty() +
            source.units("p", 0).items.map { it.title }
        kept.forEach { assertFalse(key in it, it) }
        assertTrue(details.description!!.contains("/api/opds/"), "the rest of the text stays")
        assertEquals(listOf("tag-***", "fine"), details.genre)
        assertEquals("Chapter ***", source.units("p", 0).items.single().title)
        // A key that masking cannot reach leaves the field out rather than kept.
        assertNull(details.artist)
        // A status is one of the known few; a section without a title it may keep is named by place.
        assertNull(details.status)
        val section = assertIs<BrowseFilterV2.Select>(source.browseOptions().filters.single())
        assertEquals(listOf("Section 1", "Completed"), section.values)
        // A format the server names is reported from a fixed list, never as the server wrote it.
        assertEquals("pdf", assertFailsWith<ServerUnsupportedContentException> { source.content("p", "u-1") }.format)
        assertEquals("unknown", assertFailsWith<ServerUnsupportedContentException> { source.content("p", "u-2") }.format)
    }

    @Test
    fun aPageIsNamedByItsPlaceNeverByTheIdTheServerGaveIt() = runTest {
        val key = "zkFMNLJUomMW5kYVsZZZYqTHcx8usigY"
        val catalog = object : ServerCatalog by FakeCatalog {
            override suspend fun content(publicationId: String, unitId: String): ServerUnitContent = ServerUnitContent.Pages(
                listOf(ServerPageImage("page?token=$key", "http://komga.lan/page/0"), ServerPageImage(key, "http://komga.lan/page/1")),
            )
        }
        val urls = ServerHttpClient.forTesting(
            address = SelfHostedAddressPolicy.parse(config.baseUrl),
            client = HttpClient(engine),
            authenticator = { ServerCredentialInjection() },
            resolver = { listOf("192.168.1.10") },
            secrets = listOf(key),
        )
        val source = ServerExtensionSourceV2(serverPackageDescriptor(config, catalog).sources.single(), catalog, urls)
        val pages = assertIs<UnitContentPayload.ImageSequence>(source.content("p", "u").representations.single()).pages
        assertEquals(listOf("page-0", "page-1"), pages.map { it.resourceId })
    }

    @Test
    fun requestsOfOneListingRunOneAtATime() = runTest {
        val key = "zkFMNLJUomMW5kYVsZZZYqTHcx8usigY"
        val encoded = "%" + key.first().code.toString(16) + key.drop(1)
        val pageOne = CompletableDeferred<Unit>()
        var pageOneCalls = 0
        val pageTwo = CompletableDeferred<Unit>()
        val catalog = object : ServerCatalog by FakeCatalog {
            override suspend fun latest(page: Int): ServerPage<ServerPublication> {
                if (page == 1) {
                    // The first read waits, then shows something; one after it finds all left out.
                    if (++pageOneCalls == 1) {
                        pageOne.await()
                        return ServerPage(listOf(ServerPublication("good-1", "T1")), hasNextPage = true)
                    }
                    return ServerPage(listOf(ServerPublication("bad-$encoded", "T1")), hasNextPage = true)
                }
                if (page == 2) pageTwo.await()
                return ServerPage(listOf(ServerPublication("good-$page", "T$page")), hasNextPage = true)
            }
            override suspend fun search(query: String, page: Int) =
                ServerPage(listOf(ServerPublication("found-$page", "F")), hasNextPage = true)
        }
        val urls = ServerHttpClient.forTesting(
            address = SelfHostedAddressPolicy.parse(config.baseUrl),
            client = HttpClient(engine),
            authenticator = { ServerCredentialInjection() },
            resolver = { listOf("192.168.1.10") },
            secrets = listOf(key),
        )
        val source = ServerExtensionSourceV2(serverPackageDescriptor(config, catalog).sources.single(), catalog, urls)
        source.latest(0)

        // Two requests of page 1 at once: the second reads only after the first recorded where page
        // 2 starts, so it never runs on into page 2's entries.
        val first = async { source.latest(1) }
        val second = async { runCatching { source.latest(1) } }
        testScheduler.runCurrent()
        pageOne.complete(Unit)
        assertEquals(listOf("good-1"), first.await().items.map { it.remoteId })
        val refused = second.await().exceptionOrNull()
        assertTrue(refused is ServerHttpException && refused.kind == ServerHttpException.Kind.HTTP, "$refused")

        // A listing dropped while its page is read cannot say where the next page starts.
        val reading = async { runCatching { source.latest(2) } }
        testScheduler.runCurrent()
        repeat(64) { source.search("q$it", 0) }
        pageTwo.complete(Unit)
        val dropped = reading.await().exceptionOrNull()
        assertTrue(dropped is ServerHttpException && dropped.kind == ServerHttpException.Kind.HTTP, "$dropped")
    }

    @Test
    fun aFailedActivationReportsItsOwnErrorThoughItsClientsFailToClose() = runTest {
        val closeFails = { _: ServerConnectionPolicy, _: ServerTlsTrust ->
            HttpClient(CloseFailingEngineFactory(engine)) { followRedirects = false }
        }
        // The catalogue cannot be built.
        val failingCatalog = host(factory = { _, _, _, _ -> error("catalog failed") }, makeClient = closeFails)
        val catalogError = assertFailsWith<IllegalStateException> { failingCatalog.save(config, null) }
        assertEquals("catalog failed", catalogError.message, "never the cleanup's error instead")
        assertEquals("close failed", rootCause(catalogError.suppressedExceptions.single()).message)

        // The runtime cannot be installed.
        val failingInstall = host(beforeInstall = { error("install failed") }, makeClient = closeFails)
        val installError = assertFailsWith<IllegalStateException> { failingInstall.save(config, null) }
        assertEquals("install failed", installError.message, "never the cleanup's error instead")
        // Thrown across a coroutine boundary, the error may reach here as a recovered copy of the one thrown.
        val thrown = rootCause(installError)
        assertEquals("install failed", thrown.message)
        assertEquals("close failed", rootCause(thrown.suppressedExceptions.single()).message)
    }

    @Test
    fun aCertificateRefusedByAFailedEditStaysConfirmableOnTheServerItRestored() = runTest {
        val kv = MemoryStore()
        val certificate = ServerCertificate("ab".repeat(32), "CN=komga", "CN=komga", null, null)
        var refuse = false
        val signsIn = ServerCatalogFactory { _, _, _, _ ->
            if (refuse) {
                trusts.last().recordRejected(certificate)
                error("certificate refused")
            }
            FakeCatalog
        }
        val host = host(kv, factory = signsIn)
        val secure = config.copy(baseUrl = "https://komga.example.org")
        host.save(secure, null)
        refuse = true
        assertFailsWith<IllegalStateException> { host.update(SERVER_ID) { it.copy(displayName = "Renamed") } }
        val restored = host.summaries.value.single()
        assertEquals(secure.displayName, restored.displayName, "the edit was undone")
        assertEquals(certificate, restored.rejectedCertificate)
        refuse = false
        host.trustCertificate(SERVER_ID, certificate.sha256, secure.kind, secure.baseUrl)
        assertEquals(certificate.sha256, ServerSourceStore(kv).get(SERVER_ID)?.pinnedCertSha256)
    }

    @Test
    fun onlyTheCertificateAConnectionRefusedIsPinned() = runTest {
        val kv = MemoryStore()
        val host = host(kv)
        val secure = config.copy(baseUrl = "https://komga.example.org")
        host.save(secure, null)
        // Nothing refused yet: there is nothing to confirm.
        assertFailsWith<IllegalArgumentException> { host.trustCertificate(SERVER_ID, "ab".repeat(32), secure.kind, secure.baseUrl) }
        trusts.last().recordRejected(ServerCertificate("ab".repeat(32), "CN=first", "CN=first", null, null))
        // Another certificate was refused since the one confirmed was shown: the confirmation is stale.
        trusts.last().recordRejected(ServerCertificate("cd".repeat(32), "CN=second", "CN=second", null, null))
        assertFailsWith<IllegalArgumentException> { host.trustCertificate(SERVER_ID, "ab".repeat(32), secure.kind, secure.baseUrl) }
        assertNull(ServerSourceStore(kv).get(SERVER_ID)?.pinnedCertSha256)
        host.trustCertificate(SERVER_ID, "CD".repeat(32), secure.kind, secure.baseUrl)
        assertEquals("cd".repeat(32), ServerSourceStore(kv).get(SERVER_ID)?.pinnedCertSha256)
    }

    @Test
    fun aServerRemovedElsewhereForgetsWhatItsAttemptRefused() = runTest {
        val kv = MemoryStore()
        val certificate = ServerCertificate("ab".repeat(32), "CN=komga", "CN=komga", null, null)
        var refuse = true
        val signsIn = ServerCatalogFactory { scoped, _, _, _ ->
            if (refuse && scoped.instanceId == SERVER_ID) {
                trusts.last().recordRejected(certificate)
                error("certificate refused")
            }
            FakeCatalog
        }
        val host = host(kv, factory = signsIn)
        val secure = config.copy(baseUrl = "https://komga.example.org")
        assertFailsWith<IllegalStateException> { host.save(secure, null) }
        assertEquals(certificate, host.summaries.value.single().rejectedCertificate)
        refuse = false
        // Removed elsewhere, then the same server is added again elsewhere: what the old attempt refused is gone.
        ServerSourceStore(kv).remove(SERVER_ID)
        host.save(config.copy(instanceId = OTHER_SERVER_ID, displayName = "Other"), null)
        ServerSourceStore(kv).put(secure)
        host.save(config.copy(instanceId = OTHER_SERVER_ID, displayName = "Other again"), null)
        assertNull(host.summaries.value.single { it.instanceId == SERVER_ID }.rejectedCertificate)
    }

    @Test
    fun closingLeavesNoCertificatePrompt() = runTest {
        val host = host()
        host.save(config.copy(baseUrl = "https://komga.example.org"), null)
        trusts.last().recordRejected(ServerCertificate("ab".repeat(32), "CN=komga", "CN=komga", null, null))
        host.close()
        val summary = host.summaries.value.single()
        assertFalse(summary.active)
        assertNull(summary.rejectedCertificate)
        trusts.last().recordRejected(ServerCertificate("cd".repeat(32), "CN=late", "CN=late", null, null))
        assertNull(host.summaries.value.single().rejectedCertificate)
    }

    @Test
    fun aKeyAQuarantinedEntryMayOwnIsNeverSentAfterAnotherServerIsSaved() = runTest {
        val kv = MemoryStore()
        val json = kotlinx.serialization.json.Json { encodeDefaults = true }
        val elsewhere = """{"instanceId":"$SERVER_ID","kind":"komga","displayName":"Elsewhere","baseUrl":"http://other.lan","authMode":"api_key"}"""
        kv.values[ServerSourceStore.RECORD_KEY] =
            """{"version":1,"servers":[${json.encodeToString(ServerSourceConfig.serializer(), config)}],"revisions":{},""" +
            """"secrets":{"$SERVER_ID":{"type":"api_key","value":"whose-key"}},"tokens":{},"unreadable":[$elsewhere],"unreadableRecords":[]}"""
        val host = host(kv)
        // An unrelated save first: the list it publishes still withholds the key.
        host.save(config.copy(instanceId = OTHER_SERVER_ID, displayName = "Other"), null)
        host.start()
        assertTrue(host.summaries.value.single { it.instanceId == SERVER_ID }.needsSignIn)
        host.routing { _, _ -> error("unused") }.fetch(sourceKey, imagePlan("http://komga.lan/page/0"))
        assertNull(requests.last().headers["X-API-Key"])
    }

    @Test
    fun disablingOrRemovingUninstallsAndForgetsSecrets() = runTest {
        val kv = MemoryStore()
        val host = host(kv)
        host.save(config, ServerSecret.ApiKey("komga-api-key-1"))
        host.save(config.copy(enabled = false), null)
        assertNull(registry.source(sourceKey))
        assertNull(host.clientFor(sourceKey))

        host.save(config, null)
        assertNotNull(host.clientFor(sourceKey))
        host.remove(SERVER_ID)
        assertNull(registry.source(sourceKey))
        assertNoKeyStored(kv)
        assertEquals(listOf(sourceKey.packageId, sourceKey.packageId), uninstalled)
    }

    @Test
    fun startInstallsSavedServersAndSkipsUnavailableProtocols() = runTest {
        val kv = MemoryStore()
        host(kv).save(config, null)
        installed.clear()
        host(kv, ServerCatalogFactory.None).start()
        assertTrue(installed.isEmpty(), "a protocol without a client is not installed")
        host(kv).start()
        assertEquals(1, installed.size)
    }

    @Test
    fun aFailedInstallLeavesNothingLiveAndClosesItsClient() = runTest {
        val host = host(beforeInstall = { error("registry refused") })
        assertFailsWith<IllegalStateException> { host.save(config, null) }
        assertNull(host.clientFor(sourceKey))
        assertFalse(host.summaries.value.single().active, "the list never shows a server that is not installed")
        assertEquals(3, clients.size, "a server owns an origin client, a pinned public-only one for its other paths and a public-only one")
        assertTrue(clients.all { it.isClosed() })
    }

    @Test
    fun aFailedUpdateKeepsTheSettingsOfTheRuntimeStillServing() = runTest {
        var refuse = false
        val kv = MemoryStore()
        val host = host(kv, beforeInstall = { if (refuse) error("registry refused") })
        host.save(config, ServerSecret.ApiKey("komga-api-key-1"))
        refuse = true
        assertFailsWith<IllegalStateException> {
            host.update(SERVER_ID, ServerSecret.ApiKey("komga-api-key-2")) { it.copy(displayName = "Renamed", pinnedCertSha256 = "ab".repeat(32)) }
        }
        // The previous runtime keeps serving, so the stored server and its secret are the previous ones too.
        assertEquals(config, host.store.get(SERVER_ID))
        assertEquals(ServerSecret.ApiKey("komga-api-key-1"), host.store.secret(SERVER_ID))
        assertEquals("Home Komga", host.summaries.value.single().displayName)
        assertTrue(host.summaries.value.single().active)
        assertNotNull(host.clientFor(sourceKey))
        // A certificate the running connection refused, confirmed: its install fails too, and the pin goes back.
        trusts.first().recordRejected(ServerCertificate("cd".repeat(32), "CN=komga", "CN=komga", null, null))
        assertFailsWith<IllegalStateException> { host.trustCertificate(SERVER_ID, "cd".repeat(32), config.kind, config.baseUrl) }
        assertNull(host.store.get(SERVER_ID)?.pinnedCertSha256)
    }

    @Test
    fun aSecretThatCannotBeStoredPutsTheSettingsBackToo() = runTest {
        val kv = MemoryStore()
        val host = host(kv)
        host.save(config, ServerSecret.ApiKey("komga-api-key-1"))
        kv.refuse = { key -> key == ServerSourceStore.RECORD_KEY }
        assertFailsWith<IllegalStateException> {
            host.update(SERVER_ID, ServerSecret.ApiKey("komga-api-key-2")) { it.copy(displayName = "Renamed") }
        }
        kv.refuse = { false }
        assertEquals(config, host.store.get(SERVER_ID), "the settings go back with the secret that could not be stored")
        assertEquals(ServerSecret.ApiKey("komga-api-key-1"), host.store.secret(SERVER_ID))
        assertTrue(host.summaries.value.single().active)
    }

    @Test
    fun aDisableThatCannotUninstallKeepsTheServerServingWithOpenClients() = runTest {
        var refuse = false
        val host = host(beforeUninstall = { if (refuse) error("registry refused") })
        host.save(config, null)
        refuse = true
        assertFailsWith<IllegalStateException> { host.save(config.copy(enabled = false), null) }
        assertEquals(config, host.store.get(SERVER_ID))
        assertNotNull(registry.source(sourceKey))
        assertNotNull(host.clientFor(sourceKey))
        assertTrue(clients.none { it.isClosed() }, "the runtime still installed keeps its clients")
    }

    @Test
    fun aCancelledDisableStillFinishesAsOneStep() = runTest {
        val gate = CompletableDeferred<Unit>()
        var hold = false
        val host = host(beforeUninstall = { if (hold) gate.await() })
        host.save(config, null)
        hold = true
        val disabling = launch { host.save(config.copy(enabled = false), null) }
        testScheduler.runCurrent()
        disabling.cancel()
        gate.complete(Unit)
        disabling.join()
        // Uninstalled, forgotten and closed together; the stored settings match what runs.
        assertNull(registry.source(sourceKey))
        assertNull(host.clientFor(sourceKey))
        assertTrue(clients.all { it.isClosed() })
        assertFalse(assertNotNull(host.store.get(SERVER_ID)).enabled)
        assertFalse(host.summaries.value.single().active)
    }

    @Test
    fun closingTheHostClosesEveryServerClient() = runTest {
        val host = host()
        host.save(config, null)
        host.close()
        assertTrue(clients.all { it.isClosed() })
        assertNull(host.clientFor(sourceKey))
        assertFalse(host.summaries.value.single().active)
    }

    @Test
    fun aChangeCancelledJustBeforeInstallingClosesTheClientsItBuilt() = runTest {
        // Cancelled once the catalogue is built, before the registry sees it.
        val cancelling = ServerCatalogFactory { config, secret, store, connect ->
            FakeFactory.create(config, secret, store, connect).also { currentCoroutineContext().job.cancel() }
        }
        val host = host(factory = cancelling)
        launch { host.save(config, null) }.join()
        assertTrue(clients.isNotEmpty())
        assertTrue(clients.all { it.isClosed() }, "no client outlives a change that never installed")
        assertTrue(installed.isEmpty())
        assertNull(host.clientFor(sourceKey))
    }

    @Test
    fun closingWaitsForARunningSaveAndRefusesEveryLaterOne() = runTest {
        val gate = CompletableDeferred<Unit>()
        val host = host(beforeInstall = { gate.await() })
        val saving = launch { host.save(config, null) }
        testScheduler.runCurrent()
        val closing = launch { host.close() }
        testScheduler.runCurrent()
        assertFalse(closing.isCompleted, "close waits for the save that is installing")
        gate.complete(Unit)
        saving.join()
        closing.join()
        // The runtime it installed is in the registry, which closes after the host; its clients
        // are closed and the host no longer serves it.
        assertTrue(clients.all { it.isClosed() })
        assertNull(host.clientFor(sourceKey))
        val installedBefore = installed.size
        assertFailsWith<IllegalStateException> { host.save(config.copy(displayName = "Later"), null) }
        assertFailsWith<IllegalStateException> { host.remove(SERVER_ID) }
        host.start()
        assertEquals(installedBefore, installed.size, "nothing is installed after close")
    }

    @Test
    fun anOldClientThatFailsToCloseNeverUndoesTheChange() = runTest {
        val kv = MemoryStore()
        // The first server's clients fail to close; the ones that replace it close normally.
        var built = 0
        val host = host(kv = kv) { policy, trust ->
            if (built++ < 2) HttpClient(CloseFailingEngineFactory(engine)) { followRedirects = false } else clientFactory(policy, trust)
        }
        host.save(config, null)
        host.save(config.copy(displayName = "Renamed"), null)
        assertEquals("Renamed", ServerSourceStore(kv).get(SERVER_ID)?.displayName, "the saved settings match what runs")
        assertEquals("Renamed", installed.last().descriptor.sources.single().displayName)
        assertNotNull(host.clientFor(sourceKey))
        host.remove(SERVER_ID)
        assertNull(ServerSourceStore(kv).get(SERVER_ID), "removed even though a client failed to close")
    }

    @Test
    fun aRemovalTheListNeverRecordedLeavesTheServerServing() = runTest {
        val kv = MemoryStore()
        val host = host(kv = kv)
        host.save(config, ServerSecret.ApiKey("komga-api-key-1"))
        kv.refuse = { it == ServerSourceStore.RECORD_KEY }
        assertFailsWith<IllegalStateException> { host.remove(SERVER_ID) }
        kv.refuse = { false }
        assertTrue(uninstalled.isEmpty(), "still installed")
        assertNotNull(host.clientFor(sourceKey))
        assertTrue(host.summaries.value.single().active)
        assertNotNull(ServerSourceStore(kv).get(SERVER_ID))
        assertEquals(ServerSecret.ApiKey("komga-api-key-1"), ServerSourceStore(kv).secret(SERVER_ID))
    }

    @Test
    fun aServerRunsWithTheSecretSavedWithItsSettings() = runTest {
        val kv = MemoryStore()
        val other = ServerSourceStore(kv)
        val host = host(kv = kv)
        host.save(config, ServerSecret.ApiKey("komga-api-key-1"))
        // Another process saves its own key right after this save's write, before the server starts.
        var once = true
        kv.afterPut = {
            if (once) {
                once = false
                other.put(config, ServerSecret.ApiKey("komga-api-key-3"))
            }
        }
        host.save(config.copy(displayName = "Renamed"), ServerSecret.ApiKey("komga-api-key-2"))
        kv.afterPut = {}
        host.routing { _, _ -> error("unused") }.fetch(sourceKey, imagePlan("http://komga.lan/page/0"))
        assertEquals("komga-api-key-2", requests.last().headers["X-API-Key"], "never another save's key with these settings")
    }

    @Test
    fun aSummaryNeedsASignInExactlyWhenNoSecretIsStoredWithTheServer() = runTest {
        val kv = MemoryStore()
        val host = host(kv = kv)
        host.save(config, null)
        assertTrue(host.summaries.value.single().needsSignIn)
        host.update(SERVER_ID, ServerSecret.ApiKey("komga-api-key-1")) { it }
        assertFalse(host.summaries.value.single().needsSignIn)
        val restarted = host(kv = kv)
        restarted.start()
        assertFalse(restarted.summaries.value.single().needsSignIn)
        // And it starts with that secret.
        restarted.routing { _, _ -> error("unused") }.fetch(sourceKey, imagePlan("http://komga.lan/page/0"))
        assertEquals("komga-api-key-1", requests.last().headers["X-API-Key"])
    }

    private fun assertNoKeyStored(kv: MemoryStore) {
        assertFalse("komga-api-key" in kv.values[ServerSourceStore.RECORD_KEY].orEmpty())
    }

    @Test
    fun anEditNeverBringsBackAServerRemovedElsewhere() = runTest {
        val kv = MemoryStore()
        val host = host(kv = kv)
        host.save(config, null)
        // Another process removes it; this host still has it in its last read.
        ServerSourceStore(kv).remove(SERVER_ID)
        host.update(SERVER_ID) { it.copy(displayName = "Edited") }
        host.trustCertificate(SERVER_ID, "AB".repeat(32), config.kind, config.baseUrl)
        assertNull(ServerSourceStore(kv).get(SERVER_ID))
    }

    @Test
    fun aRollbackNeverUndoesAnotherProcesssSave() = runTest {
        val kv = MemoryStore()
        val other = ServerSourceStore(kv)
        var once = true
        val host = host(kv = kv, beforeInstall = {
            // While installing the edit, another process saves its own version; then the install fails.
            if (once) {
                once = false
            } else {
                other.put(config.copy(displayName = "Saved elsewhere"))
                error("install failed")
            }
        })
        host.save(config, null)
        assertFailsWith<IllegalStateException> { host.save(config.copy(displayName = "Edited"), null) }
        assertEquals("Saved elsewhere", ServerSourceStore(kv).get(SERVER_ID)?.displayName)
    }

    @Test
    fun aRollbackNeverUndoesAKeyAnotherProcessSavedWithTheSameSettings() = runTest {
        val kv = MemoryStore()
        val other = ServerSourceStore(kv)
        var once = true
        val host = host(kv = kv, beforeInstall = {
            // While installing a new key, another process saves the same settings with its own key.
            if (once) {
                once = false
            } else {
                other.put(config, ServerSecret.ApiKey("komga-key-elsewhere"))
                error("install failed")
            }
        })
        host.save(config, ServerSecret.ApiKey("komga-api-key-1"))
        assertFailsWith<IllegalStateException> { host.save(config, ServerSecret.ApiKey("komga-api-key-2")) }
        assertEquals(ServerSecret.ApiKey("komga-key-elsewhere"), ServerSourceStore(kv).secret(SERVER_ID))
    }

    @Test
    fun aKeyIsNeverWrittenBackForAServerRemovedElsewhere() = runTest {
        val kv = MemoryStore()
        val other = ServerSourceStore(kv)
        var once = true
        val host = host(kv = kv, beforeInstall = {
            if (once) {
                once = false
            } else {
                other.remove(SERVER_ID)
                error("install failed")
            }
        })
        host.save(config, ServerSecret.ApiKey("komga-api-key-1"))
        assertFailsWith<IllegalStateException> { host.save(config.copy(displayName = "Edited"), ServerSecret.ApiKey("komga-api-key-2")) }
        assertNull(ServerSourceStore(kv).get(SERVER_ID))
        assertNoKeyStored(kv)
    }

    @Test
    fun replacingOrRemovingAServerClosesItsClient() = runTest {
        val host = host()
        host.save(config, null)
        host.save(config.copy(displayName = "Renamed"), null)
        assertEquals(listOf(true, true, true, false, false, false), clients.map { it.isClosed() })
        host.remove(SERVER_ID)
        assertTrue(clients.all { it.isClosed() })
    }

    @Test
    fun aRemovalIsNeverUndoneByASaveThatStartedFirst() = runTest {
        val gate = CompletableDeferred<Unit>()
        val kv = MemoryStore()
        val host = host(kv, beforeInstall = { gate.await() })
        val saving = launch { host.save(config, ServerSecret.ApiKey("komga-api-key-1")) }
        testScheduler.runCurrent()
        val removing = launch { host.remove(SERVER_ID) }
        testScheduler.runCurrent()
        gate.complete(Unit)
        saving.join()
        removing.join()
        assertNull(registry.source(sourceKey))
        assertNull(host.clientFor(sourceKey))
        assertEquals(emptyList(), host.store.load())
        assertNoKeyStored(kv)
        assertTrue(host.summaries.value.isEmpty())
    }

    @Test
    fun aRefusedCertificateIsShownAndCanBeTrusted() = runTest {
        val host = host()
        val secure = config.copy(baseUrl = "https://komga.example.org")
        host.save(secure, null)
        val certificate = ServerCertificate("ab".repeat(32), "CN=komga", "CN=komga", null, null)
        trusts.last().recordRejected(certificate)
        assertEquals(certificate, host.summaries.value.single().rejectedCertificate)
        host.trustCertificate(SERVER_ID, certificate.sha256, secure.kind, secure.baseUrl)
        assertEquals(certificate.sha256, host.store.get(SERVER_ID)?.pinnedCertSha256)
        assertEquals(certificate.sha256, trusts.last().pinnedSha256)
        assertNull(host.summaries.value.single().rejectedCertificate)
    }

    @Test
    fun linksLeaveTheSourceWithTheirKeyReplaced() = runTest {
        val key = "zkFMNLJUomMW5kYVsZZZYqTHcx8usigY"
        val opds = ServerSourceConfig(
            instanceId = SERVER_ID,
            kind = ServerKind.OPDS,
            displayName = "Kavita OPDS",
            baseUrl = "http://kavita.lan:5000",
            catalogPath = "/api/opds/${ServerUrlCredentials.PLACEHOLDER}",
            authMode = ServerAuthMode.API_KEY,
        )
        val keyed = object : ServerCatalog by FakeCatalog {
            override suspend fun browse(sectionId: String?, page: Int) = ServerPage(
                listOf(
                    ServerPublication(
                        id = "/api/opds/$key/series/2",
                        title = "Pixel Tales",
                        thumbnailUrl = "/api/opds/$key/image?seriesId=2",
                        webUrl = "/api/opds/$key/series/2",
                    ),
                ),
                false,
            )
            override suspend fun units(publicationId: String, page: Int) =
                ServerPage(listOf(ServerUnit("u1", "C1", webUrl = "http://kavita.lan:5000/library/1/series/2")), false)
            override suspend fun content(publicationId: String, unitId: String): ServerUnitContent =
                ServerUnitContent.Pages(listOf(ServerPageImage("0", "/api/opds/$key/page/0"), ServerPageImage("1", "javascript:alert(1)")))
        }
        val host = host(factory = { _, _, _, _ -> keyed })
        host.save(opds, ServerSecret.ApiKey(key))
        val facade = assertNotNull(registry.source(SourceKey(packageId = "host.server.opds.$SERVER_ID", sourceId = "catalog")))
        val publication = facade.browse(BrowseOptionsV2(), 0).items.single()
        listOf(publication.remoteId, publication.thumbnailUrl.orEmpty()).forEach { kept ->
            assertFalse(key in kept, kept)
            assertTrue(ServerUrlCredentials.PLACEHOLDER in kept, kept)
        }
        assertNull(publication.url, "a browser link that needs the key is dropped")
        assertEquals("http://kavita.lan:5000/library/1/series/2", facade.units(publication.remoteId, 0).items.single().url)
        assertEquals(ServerHttpException.Kind.POLICY, assertFailsWith<ServerHttpException> { facade.content(publication.remoteId, "u1") }.kind)
    }

    private fun HttpClient.isClosed(): Boolean = coroutineContext[Job]?.isActive == false

    private fun imagePlan(url: String) = RemoteRequestPlanV2(
        method = HttpMethodV2.GET,
        url = url,
        headerHints = mapOf("accept" to ServerExtensionSourceV2.IMAGE_ACCEPT),
    )

    private object FakeFactory : ServerCatalogFactory {
        override suspend fun create(
            config: ServerSourceConfig,
            secret: ServerSecret?,
            store: ServerSourceStore,
            connect: (ServerRequestAuthenticator) -> ServerHttpClient,
        ): ServerCatalog = FakeCatalog
    }

    private object FakeCatalog : ServerCatalog {
        override val supportsLatest = true
        override val supportsSearch = true
        override suspend fun sections() = listOf(ServerSection("lib-manga", "Manga"), ServerSection("lib-books", "Books"))
        override suspend fun browse(sectionId: String?, page: Int) = when (sectionId) {
            "lib-books" -> ServerPage(listOf(ServerPublication("books-1", "  Sample\u0007 Chronicle ")), false)
            else -> ServerPage(listOf(ServerPublication("manga-1", "Pixel Tales")), false)
        }
        override suspend fun latest(page: Int) = browse(null, page)
        override suspend fun search(query: String, page: Int) = browse(null, page)
        override suspend fun details(publicationId: String) = ServerPublication(publicationId, "Pixel Tales")
        override suspend fun units(publicationId: String, page: Int) = ServerPage(listOf(ServerUnit("unit-1", "C1")), false)
        override suspend fun content(publicationId: String, unitId: String): ServerUnitContent = when (unitId) {
            "pdf-unit" -> ServerUnitContent.Unsupported("pdf")
            else -> ServerUnitContent.Pages(
                pages = (0..2).map { ServerPageImage("$it", "http://komga.lan/page/$it") },
                progression = ImageProgression.RIGHT_TO_LEFT,
            )
        }
    }
}

/** The server as the list shows it, for the sign-in dialog. */
private fun ServerSourceConfig.shown() = dev.shinsou.kmp.plugin.contracts.ServerSourceSummary(
    instanceId = instanceId,
    kind = kind,
    displayName = displayName,
    baseUrl = baseUrl,
    catalogPath = catalogPath,
    authMode = authMode,
    username = username,
    pinnedCertSha256 = pinnedCertSha256,
    groupSeries = groupSeries,
    enabled = enabled,
    insecure = address.insecureLan,
    active = true,
    needsSignIn = false,
)

private class MemoryStore : TransactionalKeyValueStore {
    val values = mutableMapOf<String, String>()
    /** Keys whose writes fail, standing in for a storage error. */
    var refuse: (String) -> Boolean = { false }
    override suspend fun getString(key: String): String? = values[key]
    override suspend fun putString(key: String, value: String) {
        check(!refuse(key)) { "storage refused $key" }
        values[key] = value
        afterPut(key)
    }
    /** Runs after a value is stored, as another process writing right after would. */
    var afterPut: suspend (String) -> Unit = {}
    override suspend fun remove(key: String) {
        values.remove(key)
    }
    override suspend fun contains(key: String): Boolean = key in values
    override suspend fun <T> exclusive(block: suspend () -> T): T = block()
}

private fun rootCause(error: Throwable): Throwable = generateSequence(error) { it.cause }.last()

/** An engine that refuses to close, so the client it belongs to throws from close(). */
private class CloseFailingEngineFactory(private val delegate: HttpClientEngine) : HttpClientEngineFactory<HttpClientEngineConfig> {
    override fun create(block: HttpClientEngineConfig.() -> Unit): HttpClientEngine =
        object : HttpClientEngine by delegate {
            override fun close() = error("close failed")
        }
}
