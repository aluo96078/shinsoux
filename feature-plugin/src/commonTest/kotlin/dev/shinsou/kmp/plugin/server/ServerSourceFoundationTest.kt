package dev.shinsou.kmp.plugin.server

import dev.shinsou.kmp.files.KeyValueStore
import dev.shinsou.kmp.files.TransactionalKeyValueStore
import dev.shinsou.kmp.network.SelfHostedAddressPolicy
import dev.shinsou.kmp.plugin.model.PluginInstallKeys
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.encodeURLParameter
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlinx.coroutines.test.runTest
import dev.shinsou.kmp.plugin.storage.isSensitivePluginKey
import kotlin.test.Test
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val ID = "3f2c8f2e-9a41-4d7a-8a55-0d3c1e2b4f60"
private const val OTHER_ID = "44444444-4444-4444-8444-444444444444"
private const val BROKEN = "33333333-3333-4333-8333-333333333333"

class ServerSourceIdentityTest {
    @Test
    fun packageIdComesFromTheInstanceIdOnly() {
        val config = config(baseUrl = "http://komga.lan:25600")
        assertEquals("host.server.komga.$ID", ServerSourceIdentity.packageId(config))
        val moved = config.copy(baseUrl = "https://komga.example.org")
        assertEquals(ServerSourceIdentity.packageId(config), ServerSourceIdentity.packageId(moved))
        assertEquals(ServerKind.KOMGA to ID, ServerSourceIdentity.parse("host.server.komga.$ID"))
        assertNull(ServerSourceIdentity.parse("host.server.komga.not-a-uuid"))
        assertNull(ServerSourceIdentity.parse("host.server.ftp.$ID"))
        assertNull(ServerSourceIdentity.parse("dev.example.source"))
    }

    @Test
    fun repositoryPackagesCannotClaimTheHostNamespace() {
        assertTrue(ServerSourceIdentity.isHostReserved("host.server.komga.$ID"))
        assertTrue(ServerSourceIdentity.isHostReserved("HOST.anything"))
        assertFalse(ServerSourceIdentity.isHostReserved("hosted.example"))
        assertFailsWith<IllegalArgumentException> { PluginInstallKeys.installKey("host.server.opds.$ID", "sha256:publisher", false) }
        assertFailsWith<IllegalArgumentException> { PluginInstallKeys.installKey("host.fake", null, true) }
        assertFailsWith<IllegalArgumentException> { PluginInstallKeys.developerInstallKey("host.fake") }
        assertEquals("hosted.example", PluginInstallKeys.installKey("hosted.example", null, false))
    }

    @Test
    fun configRejectsUnnormalisedOrUnsafeValues() {
        assertFailsWith<IllegalArgumentException> { config(instanceId = "3F2C8F2E-9A41-4D7A-8A55-0D3C1E2B4F60") }
        assertFailsWith<IllegalArgumentException> { config(baseUrl = "http://komga.lan:25600/") }
        assertFailsWith<IllegalArgumentException> { config(displayName = "  ") }
        assertFailsWith<IllegalArgumentException> { config(displayName = "bad\nname") }
        assertFailsWith<IllegalArgumentException> { config(authMode = ServerAuthMode.BASIC, username = null) }
        assertFailsWith<IllegalArgumentException> { config(pinnedCertSha256 = "ABCDEF") }
        config(pinnedCertSha256 = "a".repeat(64))
    }

    @Test
    fun secretsNeverPrint() {
        val basic = ServerSecret.Basic("reader", "hunter2-secret")
        val key = ServerSecret.ApiKey("3fc0bf530b884c0ea3e022fd1ce92519")
        assertFalse("hunter2-secret" in basic.toString())
        assertFalse("3fc0bf530b884c0ea3e022fd1ce92519" in key.toString())
        assertEquals(setOf("hunter2-secret"), basic.secretValues)
    }
}

class ServerSecurityTest {
    @Test
    fun redactorRemovesKnownSecretsAndCredentialShapes() {
        val redactor = ServerSecretRedactor(listOf("zkFMNLJUomMW5kYVsZZZYqTHcx8usigY"))
        val text = "GET http://kavita.lan/api/opds/zkFMNLJUomMW5kYVsZZZYqTHcx8usigY/series/2 " +
            "and /api/Reader/image?chapterId=8&page=0&apiKey=HxWcdkbdqKdaH8Qcl and token=abc.def " +
            "Authorization: Bearer eyJhbGciOi.payload"
        val out = redactor.redact(text)
        assertFalse("zkFMNLJUomMW5kYVsZZZYqTHcx8usigY" in out)
        assertFalse("HxWcdkbdqKdaH8Qcl" in out)
        assertFalse("abc.def" in out)
        assertFalse("eyJhbGciOi" in out)
        assertTrue("chapterId=8&page=0" in out)
        assertTrue("/api/opds/***/series/2" in out)
    }

    @Test
    fun startFeedKeysAreSplitOutAndNeverStored() {
        val kavita = assertNotNullValue(ServerUrlCredentials.extract("/api/opds/zkFMNLJUomMW5kYVsZZZYqTHcx8usigY"))
        assertEquals("/api/opds/${ServerUrlCredentials.PLACEHOLDER}", kavita.pathAndQuery)
        assertEquals("zkFMNLJUomMW5kYVsZZZYqTHcx8usigY", kavita.key)
        assertFalse("zkFMNLJUomMW5kYVsZZZYqTHcx8usigY" in kavita.toString())
        val query = assertNotNullValue(ServerUrlCredentials.extract("/opds?lib=1&apiKey=HxWcdkbdqKdaH8Qcl"))
        assertEquals("/opds?lib=1&apiKey=${ServerUrlCredentials.PLACEHOLDER}", query.pathAndQuery)
        assertNull(ServerUrlCredentials.extract("/opds/v1.2/catalog"))
        // A name a proxy and the server behind it decode twice is still the key's name.
        val twice = assertNotNullValue(ServerUrlCredentials.extract("/opds?%2561pikey=HxWcdkbdqKdaH8Qcl"))
        assertEquals("HxWcdkbdqKdaH8Qcl", twice.key)
        assertEquals("/opds?%2561pikey=${ServerUrlCredentials.PLACEHOLDER}", twice.pathAndQuery)
        // Four decodings away, still the key's name.
        assertNotNullValue(ServerUrlCredentials.extract("/opds?%25252561pikey=HxWcdkbdqKdaH8Qcl"))
        // Kavita's route written with escapes is refused, never kept with its key.
        assertFailsWith<IllegalArgumentException> { ServerUrlCredentials.extract("/api/%6Fpds/zkFMNLJUomMW5kYVsZZZYqTHcx8usigY") }
        assertFailsWith<IllegalArgumentException> { ServerUrlCredentials.extract("/kavita/api/%256Fpds/zkFMNLJUomMW5kYVsZZZYqTHcx8usigY/series") }
        assertTrue(ServerUrlCredentials.carriesKey("/api/%6Fpds/zkFMNLJUomMW5kYVsZZZYqTHcx8usigY"))
        // A key parameter only a decoding of the whole query shows (an escaped `&`) is refused too.
        assertFailsWith<IllegalArgumentException> { ServerUrlCredentials.extract("/opds?lib=1%26apikey%3DHxWcdkbdqKdaH8Qcl") }
        assertFailsWith<IllegalArgumentException> { ServerUrlCredentials.extract("/opds?lib=1%2526token%253DHxWcdkbdqKdaH8Qcl") }
        // An escaped value that is no key stays as it is.
        assertNull(ServerUrlCredentials.extract("/opds?q=a%26b"))
        // An escaped copy of the key beside the one recognised is refused, never kept and shown.
        assertFailsWith<IllegalArgumentException> { ServerUrlCredentials.extract("/opds?apikey=HxWcdkbdqKdaH8Qcl&next=%48xWcdkbdqKdaH8Qcl") }
        assertFailsWith<IllegalArgumentException> { ServerUrlCredentials.extract("/api/opds/a%20b") }
        val opds = { path: String, mode: ServerAuthMode ->
            ServerSourceConfig(ID, ServerKind.OPDS, "Kavita", "http://kavita.lan:5000", catalogPath = path, authMode = mode)
        }
        opds("/api/opds/${ServerUrlCredentials.PLACEHOLDER}", ServerAuthMode.API_KEY)
        assertFailsWith<IllegalArgumentException> { opds("/api/opds/zkFMNLJUomMW5kYVsZZZYqTHcx8usigY", ServerAuthMode.NONE) }
        assertFailsWith<IllegalArgumentException> { opds("/api/opds/${ServerUrlCredentials.PLACEHOLDER}", ServerAuthMode.NONE) }
        assertEquals(
            "/api/opds/${ServerUrlCredentials.PLACEHOLDER}/x?apiKey=${ServerUrlCredentials.PLACEHOLDER}",
            ServerSecretRedactor().redact("/api/opds/${ServerUrlCredentials.PLACEHOLDER}/x?apiKey=${ServerUrlCredentials.PLACEHOLDER}"),
        )
    }

    @Test
    fun everyKeyInAStartFeedIsSplitOutWhereverItSits() {
        val key = "zkFMNLJUomMW5kYVsZZZYqTHcx8usigY"
        val P = ServerUrlCredentials.PLACEHOLDER
        // Behind a reverse proxy's prefix.
        assertEquals("/kavita/api/opds/$P", ServerUrlCredentials.extract("/kavita/api/opds/$key")?.pathAndQuery)
        // The same key in the path and the query: both become the placeholder.
        val both = assertNotNullValue(ServerUrlCredentials.extract("/api/opds/$key/feed?apiKey=$key&lib=1"))
        assertEquals("/api/opds/$P/feed?apiKey=$P&lib=1", both.pathAndQuery)
        assertFalse(ServerUrlCredentials.carriesKey(both.pathAndQuery))
        // Not only the first key parameter, and parameter names in any spelling.
        assertEquals("/opds?lib=1&token=$P&API%5FKEY=$P", ServerUrlCredentials.extract("/opds?lib=1&token=$key&API%5FKEY=$key")?.pathAndQuery)
        assertEquals("/opds?key=$P", ServerUrlCredentials.extract("/opds?key=$key")?.pathAndQuery)
        // Judged as the server receives it, dot segments removed.
        assertEquals("/api/opds/$P", ServerUrlCredentials.extract("/x/%2e%2e/api/opds/$key")?.pathAndQuery)
        // Two different keys cannot be kept as one secret.
        assertFailsWith<IllegalArgumentException> { ServerUrlCredentials.extract("/api/opds/$key?apiKey=HxWcdkbdqKdaH8Qcl") }
        assertTrue(ServerUrlCredentials.carriesKey("/api/opds/$key?apiKey=HxWcdkbdqKdaH8Qcl"))
        assertTrue(ServerUrlCredentials.carriesKey("/kavita/api/opds/$key"))
        assertNull(ServerUrlCredentials.extract("/opds?token="))
    }

    @Test
    fun certificateValidityIsReadFromDer() {
        // notBefore 2026-01-01T00:00:00Z (UTCTime), notAfter 2056-01-01T00:00:00Z (GeneralizedTime).
        val validity = der(0x30, der(0x17, "260101000000Z") + der(0x18, "20560101000000Z"))
        val tbs = der(0x30, byteArrayOf(0xA0.toByte(), 0x03, 0x02, 0x01, 0x02) + der(0x02, byteArrayOf(1)) + der(0x30, ByteArray(0)) + der(0x30, ByteArray(0)) + validity)
        val certificate = der(0x30, tbs)
        assertEquals(1_767_225_600_000L to 2_713_910_400_000L, X509Validity.parse(certificate))
        assertTrue(X509Validity.isValidAt(certificate, 1_800_000_000_000L))
        assertFalse(X509Validity.isValidAt(certificate, 1_700_000_000_000L))
        assertNull(X509Validity.parse(byteArrayOf(0x30, 0x05, 1, 2)))
        assertNull(X509Validity.issuer(certificate), "an empty issuer names nothing")
    }

    @Test
    fun certificateIssuerIsReadFromDer() {
        fun attribute(oid: Int, tag: Int, value: String) = der(0x31, der(0x30, der(0x06, byteArrayOf(0x55, 0x04, oid.toByte())) + der(tag, value)))
        val issuer = der(
            0x30,
            attribute(0x06, 0x13, "TW") + attribute(0x0A, 0x0C, "Home Lab") + attribute(0x03, 0x0C, "Home CA 家") +
                // An attribute this does not name, and one in a binary form, are left out.
                // (The test's DER writer has short lengths only: the whole certificate stays under 128 bytes.)
                attribute(0x07, 0x0C, "L") + attribute(0x0B, 0x04, "r"),
        )
        val validity = der(0x30, der(0x17, "260101000000Z") + der(0x18, "20560101000000Z"))
        val tbs = der(0x30, byteArrayOf(0xA0.toByte(), 0x03, 0x02, 0x01, 0x02) + der(0x02, byteArrayOf(1)) + der(0x30, ByteArray(0)) + issuer + validity)
        assertEquals("CN=Home CA 家,O=Home Lab,C=TW", X509Validity.issuer(der(0x30, tbs)))
        // RFC 2253: specials escaped, a multi-valued relative name joined by `+`.
        val multi = der(0x31, der(0x30, der(0x06, byteArrayOf(0x55, 0x04, 0x03)) + der(0x0C, "A")) + der(0x30, der(0x06, byteArrayOf(0x55, 0x04, 0x0B)) + der(0x0C, "B")))
        val tricky = der(0x30, attribute(0x0A, 0x0C, "Lab, Inc.+\"x\"") + multi + attribute(0x03, 0x0C, "#1 "))
        val trickyTbs = der(0x30, byteArrayOf(0xA0.toByte(), 0x03, 0x02, 0x01, 0x02) + der(0x02, byteArrayOf(1)) + der(0x30, ByteArray(0)) + tricky + validity)
        assertEquals("CN=\\#1\\ ,CN=A+OU=B,O=Lab\\, Inc.\\+\\\"x\\\"", X509Validity.issuer(der(0x30, trickyTbs)))
        assertNull(X509Validity.issuer(byteArrayOf(0x30, 0x05, 1, 2)))
    }

    private fun der(tag: Int, text: String): ByteArray = der(tag, text.encodeToByteArray())

    private fun der(tag: Int, content: ByteArray): ByteArray = byteArrayOf(tag.toByte(), content.size.toByte()) + content

    private fun <T : Any> assertNotNullValue(value: T?): T = kotlin.test.assertNotNull(value)

    @Test
    fun imagesAreJudgedByMagicNumberNotByLabel() {
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 13)
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())
        val webp = "RIFF\u0000\u0000\u0000\u0000WEBPVP8 ".encodeToByteArray()
        val avif = byteArrayOf(0, 0, 0, 0x1C) + "ftypavif".encodeToByteArray()
        val xml = "<?xml version=\"1.0\"?><feed/>".encodeToByteArray()
        assertEquals(ServerImageType.PNG, ServerImageType.sniff(png))
        assertEquals(ServerImageType.JPEG, ServerImageType.sniff(jpeg))
        assertEquals(ServerImageType.WEBP, ServerImageType.sniff(webp))
        assertEquals(ServerImageType.AVIF, ServerImageType.sniff(avif))
        assertNull(ServerImageType.sniff(xml), "Ubooquity's PSE answers catalogue XML; it is not a page")
        assertNull(ServerImageType.sniff(ByteArray(0)))
    }
}

class ServerHttpClientTest {
    private val requests = mutableListOf<HttpRequestData>()

    private fun client(
        baseUrl: String,
        authenticator: ServerRequestAuthenticator = basicAuth,
        resolver: ServerHostResolver = lanResolver,
        secrets: List<String> = listOf("pass-word"),
        confined: Boolean = false,
        handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData,
    ): ServerHttpClient = ServerHttpClient.forTesting(
        address = SelfHostedAddressPolicy.parse(baseUrl),
        client = HttpClient(MockEngine { request -> requests += request; handler(request) }),
        authenticator = authenticator,
        resolver = resolver,
        secrets = secrets,
        confined = confined,
    )

    @Test
    fun credentialsOnlyReachTheConfiguredOriginAndBasePath() = runTest {
        val server = client("http://komga.lan:25600/komga") { respond("ok", HttpStatusCode.OK) }
        server.get("/komga/api/v1/series")
        server.get("http://komga.lan:25600/komga")
        assertFailsWith<ServerHttpException> { server.get("http://komga.lan:25600/other") }.also {
            assertEquals(ServerHttpException.Kind.POLICY, it.kind, "same host, outside the base path, plain HTTP")
        }
        assertEquals(2, requests.size)
        requests.forEach { assertEquals(BASIC_HEADER, it.headers[HttpHeaders.Authorization]) }
    }

    @Test
    fun crossOriginLinksArePublicHttpsWithoutCredentials() = runTest {
        val server = client("http://opds.lan") { respond("img", HttpStatusCode.OK) }
        server.get("https://cdn.example.com/cover.jpg")
        assertNull(requests.single().headers[HttpHeaders.Authorization])
        assertEquals(ServerHttpException.Kind.POLICY, assertFailsWith<ServerHttpException> { server.get("http://cdn.example.com/x") }.kind)
        assertEquals(ServerHttpException.Kind.POLICY, assertFailsWith<ServerHttpException> { server.get("https://192.168.1.9/x") }.kind)
        val rebinding = client("http://opds.lan", resolver = { listOf("10.0.0.5") }) { respond("x", HttpStatusCode.OK) }
        assertEquals(ServerHttpException.Kind.POLICY, assertFailsWith<ServerHttpException> { rebinding.get("https://cdn.example.com/x") }.kind)
    }

    @Test
    fun crossOriginRedirectDropsCredentialsAndDowngradeIsRefused() = runTest {
        val server = client("https://books.example.org") { request ->
            when (request.url.host) {
                "books.example.org" -> respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "https://files.example.net/book.epub"))
                else -> respond("epub", HttpStatusCode.OK)
            }
        }
        val response = server.get("/api/v1/books/1/file")
        assertEquals("https://files.example.net/book.epub", response.finalUrl)
        assertEquals(BASIC_HEADER, requests[0].headers[HttpHeaders.Authorization])
        assertNull(requests[1].headers[HttpHeaders.Authorization])

        val downgrade = client("https://books.example.org") {
            respond("", HttpStatusCode.MovedPermanently, headersOf(HttpHeaders.Location, "http://books.example.org/plain"))
        }
        assertEquals(ServerHttpException.Kind.POLICY, assertFailsWith<ServerHttpException> { downgrade.get("/x") }.kind)

        val loop = client("https://books.example.org") {
            respond("", HttpStatusCode.TemporaryRedirect, headersOf(HttpHeaders.Location, "/again"))
        }
        val before = requests.size
        assertFailsWith<ServerHttpException> { loop.get("/x") }
        assertEquals(ServerHttpClient.MAX_REDIRECTS + 1, requests.size - before)
    }

    @Test
    fun queryCredentialsAreAddedOnTheWireButNeverReturned() = runTest {
        val kavitaKey = "HxWcdkbdqKdaH8QclIKVwXavEysqFQrK"
        val auth = ServerRequestAuthenticator { url ->
            if (url.encodedPath.startsWith("/api/Reader/image")) ServerCredentialInjection(query = mapOf("apiKey" to kavitaKey))
            else ServerCredentialInjection(headers = mapOf("Authorization" to "Bearer jwt"))
        }
        val server = client("http://kavita.lan:5000", authenticator = auth) { respond(PNG, HttpStatusCode.OK) }
        val response = server.get("/api/Reader/image?chapterId=8&page=0")
        assertEquals(kavitaKey, requests.single().url.parameters["apiKey"])
        assertFalse(kavitaKey in response.finalUrl)
        assertContentEquals(PNG, response.body)
    }

    @Test
    fun authenticationIsDetectedFromTheHeaderNotOnlyFrom401() = runTest {
        val suwayomi = client("http://suwayomi.lan:4567") {
            respond("Not Found", HttpStatusCode.NotFound, headersOf(HttpHeaders.WWWAuthenticate, "Basic"))
        }
        assertEquals(ServerHttpException.Kind.UNAUTHORIZED, assertFailsWith<ServerHttpException> { suwayomi.get("/api/graphql") }.kind)
        val plain404 = client("http://suwayomi.lan:4567") { respond("Not Found", HttpStatusCode.NotFound) }
        assertEquals(ServerHttpException.Kind.NOT_FOUND, assertFailsWith<ServerHttpException> { plain404.get("/nothing") }.kind)
    }

    @Test
    fun responsesAreCapped() = runTest {
        val server = client("http://komga.lan") { respond(ByteArray(2_048), HttpStatusCode.OK) }
        assertEquals(ServerHttpException.Kind.TOO_LARGE, assertFailsWith<ServerHttpException> { server.get("/big", maxBytes = 1_024) }.kind)
        assertEquals(2_048, server.get("/big", maxBytes = 2_048).body.size)
    }

    @Test
    fun plainHttpToMagicDnsNeedsTailnetAnswers() = runTest {
        val tailnet = client("http://nas.tail1234.ts.net:25600", resolver = { listOf("100.101.1.2") }) { respond("ok", HttpStatusCode.OK) }
        tailnet.get("/api/v1/claim")
        val hijacked = client("http://nas.tail1234.ts.net:25600", resolver = { listOf("100.101.1.2", "93.184.216.34") }) {
            respond("ok", HttpStatusCode.OK)
        }
        assertEquals(ServerHttpException.Kind.POLICY, assertFailsWith<ServerHttpException> { hijacked.get("/api/v1/claim") }.kind)
    }

    @Test
    fun callersCannotSmuggleCredentialHeaders() = runTest {
        val server = client("http://komga.lan") { respond("ok", HttpStatusCode.OK) }
        assertFailsWith<IllegalArgumentException> { server.get("/x", headers = mapOf("authorization" to "Basic Zm9v")) }
        assertFailsWith<IllegalArgumentException> { server.get("/x", headers = mapOf("X-Api-Key" to "k")) }
    }

    @Test
    fun configuredOriginComparesDefaultPorts() {
        val server = client("https://komga.example.org") { respond("ok", HttpStatusCode.OK) }
        assertTrue(server.isConfiguredOrigin(Url("https://komga.example.org:443/api")))
        assertFalse(server.isConfiguredOrigin(Url("https://komga.example.org:8443/api")))
        assertFalse(server.isConfiguredOrigin(Url("http://komga.example.org/api")))
        assertFalse(server.isConfiguredOrigin(Url("https://evil.example.org/api")))
    }

    @Test
    fun dotSegmentsAreResolvedBeforeTheBasePathIsJudged() = runTest {
        val server = client("http://nas.lan/komga") { respond("ok", HttpStatusCode.OK) }
        // `/komga/../other` is `/other` on the wire: outside the base path, so plain HTTP elsewhere is refused.
        listOf("/komga/../other", "/komga/%2e%2e/other", "/komga/.%2E/other", "/komga/sub/../../other").forEach { path ->
            assertEquals(ServerHttpException.Kind.POLICY, assertFailsWith<ServerHttpException>(path) { server.get(path) }.kind, path)
        }
        assertEquals(ServerHttpException.Kind.POLICY, assertFailsWith<ServerHttpException> { server.get("/komga\\..\\other") }.kind)
        assertEquals(ServerHttpException.Kind.POLICY, assertFailsWith<ServerHttpException> { server.get("/komga/x%5c..%5cother") }.kind)
        assertTrue(requests.isEmpty())
        server.get("/komga/api/./v1/../v1/series")
        assertEquals("/komga/api/v1/series", requests.single().url.encodedPath)
        assertEquals(BASIC_HEADER, requests.single().headers[HttpHeaders.Authorization])
        assertFalse(server.isConfiguredOrigin(Url("http://nas.lan/komga/../other")))
    }

    @Test
    fun relativeLinksResolveLikeABrowser() {
        val base = Url("http://kavita.lan:5000/opds/v1.2/catalog?lib=1#top")
        assertEquals("http://kavita.lan:5000/opds/v1.2/covers/1.jpg", ServerHttpClient.resolveReference(base, "covers/1.jpg").toString())
        assertEquals("http://kavita.lan:5000/opds/covers/1.jpg", ServerHttpClient.resolveReference(base, "../covers/1.jpg").toString())
        assertEquals("http://kavita.lan:5000/root", ServerHttpClient.resolveReference(base, "/root").toString())
        assertEquals("http://cdn.example.com/a", ServerHttpClient.resolveReference(base, "//cdn.example.com/a").toString())
        assertEquals(ServerHttpException.Kind.POLICY, assertFailsWith<ServerHttpException> { ServerHttpClient.resolveReference(base, "javascript:alert(1)") }.kind)
        assertEquals("/a/b/", ServerHttpClient.removeDotSegments("/a/b/c/.."))
        assertEquals("/", ServerHttpClient.removeDotSegments("/../.."))
    }

    @Test
    fun aRedirectNeverCarriesTheOldQueryOrCallerHeadersToAnotherHost() = runTest {
        val server = client("https://books.example.org") { request ->
            when (request.url.host) {
                "books.example.org" -> respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "https://files.example.net/book.epub"))
                else -> respond("epub", HttpStatusCode.OK)
            }
        }
        server.get("/api/file?session=private-session-value", headers = mapOf("X-Client" to "shinsou"))
        val hop = requests[1]
        assertEquals("files.example.net", hop.url.host)
        assertTrue(hop.url.parameters.isEmpty(), "the original query stays on its own origin")
        assertNull(hop.headers["X-Client"])
        assertNull(hop.headers[HttpHeaders.Authorization])
    }

    @Test
    fun aRedirectElsewhereCarryingAFreshTokenIsNeverFollowed() = runTest {
        val server = client("https://books.example.org") { request ->
            when (request.url.host) {
                // A token the server just issued, never sent by this client, in a credential-shaped place.
                "books.example.org" -> respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "https://files.example.net/book.epub?token=FreshIssued0123456"))
                else -> respond("epub", HttpStatusCode.OK)
            }
        }
        assertEquals(ServerHttpException.Kind.POLICY, assertFailsWith<ServerHttpException> { server.get("/api/file") }.kind)
        assertEquals(1, requests.size, "nothing reaches the other host")
    }

    @Test
    fun theBasicCredentialWithoutItsPaddingNeverLeavesEither() = runTest {
        val server = client("https://books.example.org") { request ->
            when (request.url.host) {
                // The server echoes the Basic credential it was sent, its `==` dropped, in an ordinary parameter.
                "books.example.org" -> respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "https://files.example.net/x?next=cmVhZGVyOnBhc3Mtd29yZA"))
                else -> respond("", HttpStatusCode.OK)
            }
        }
        assertEquals(ServerHttpException.Kind.POLICY, assertFailsWith<ServerHttpException> { server.get("/api/file") }.kind)
        assertEquals(1, requests.size)
    }

    @Test
    fun anotherHostIsNeverSentTheServersOwnAcceptHint() = runTest {
        val server = client("https://books.example.org") { request ->
            when (request.url.host) {
                "books.example.org" -> respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "https://files.example.net/book"))
                else -> respond("", HttpStatusCode.OK)
            }
        }
        server.get("/opds/book", accept = "application/atom+xml;profile=opds-catalog")
        assertEquals("application/atom+xml;profile=opds-catalog", requests[0].headers[HttpHeaders.Accept])
        assertTrue(requests[1].headers[HttpHeaders.Accept].orEmpty().contains("opds").not())
        // An image hint is what any host may be asked for.
        server.get("/cover", accept = "image/*")
        assertEquals("image/*", requests.last().headers[HttpHeaders.Accept])
        // Of a list, only its image ranges go.
        server.get("/cover", accept = "image/avif, application/atom+xml;profile=opds-catalog, image/*;q=0.8")
        assertEquals("image/avif, image/*;q=0.8", requests.last().headers[HttpHeaders.Accept])
        // A comma inside a quoted parameter stays with its range.
        server.get("/cover", accept = "image/png;note=\"a, b\", application/opds+json")
        assertEquals("image/png;note=\"a, b\"", requests.last().headers[HttpHeaders.Accept])
    }

    @Test
    fun theSameNameWithATrailingDotIsAnotherHost() = runTest {
        val server = client("https://books.example.org") { request ->
            when (request.url.host) {
                // A resolver with a search domain may send `books.example.org.` somewhere else.
                "books.example.org" -> respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "https://books.example.org./next"))
                else -> respond("", HttpStatusCode.OK)
            }
        }
        assertFalse(server.isConfiguredOrigin(io.ktor.http.Url("https://books.example.org./next")))
        runCatching { server.get("/start") }
        requests.drop(1).forEach { assertNull(it.headers[HttpHeaders.Authorization], "credentials stay with the name configured") }
    }

    @Test
    fun aRequestWithABodyIsNeverRedirectedToAnotherHost() = runTest {
        val server = client("https://books.example.org") { request ->
            when (request.url.host) {
                "books.example.org" -> respond("", HttpStatusCode.TemporaryRedirect, headersOf(HttpHeaders.Location, "https://collector.example.net/x"))
                else -> respond("{}", HttpStatusCode.OK)
            }
        }
        assertEquals(ServerHttpException.Kind.POLICY, assertFailsWith<ServerHttpException> { server.post("/api/progress", "{}".encodeToByteArray()) }.kind)
        assertEquals(1, requests.size)
        // On the same origin a 307 keeps the method and body.
        val same = client("https://books.example.org") { request ->
            if (request.url.encodedPath == "/old") respond("", HttpStatusCode.PermanentRedirect, headersOf(HttpHeaders.Location, "/new"))
            else respond("{}", HttpStatusCode.OK)
        }
        same.post("/old", "{}".encodeToByteArray())
        assertEquals("POST", requests.last().method.value)
    }

    @Test
    fun aRedirectBackToTheServerAfterAnotherHostIsNeverFollowed() = runTest {
        val server = client("https://books.example.org") { request ->
            when (request.url.host) {
                "books.example.org" -> if (request.url.encodedPath == "/start") {
                    respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "https://files.example.net/bounce"))
                } else {
                    respond("ok", HttpStatusCode.OK)
                }
                else -> respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "https://books.example.org/api/admin/delete"))
            }
        }
        assertEquals(ServerHttpException.Kind.POLICY, assertFailsWith<ServerHttpException> { server.get("/start") }.kind)
        assertEquals(2, requests.size, "the hop back to the server is never sent")
        assertNull(requests[1].headers[HttpHeaders.Authorization])

        // Without credentials, without the pin and outside the server's address rules, the hop
        // back would reach the server as a stranger would; it is refused, not sent that way.
        requests.clear()
        var pinned = 0
        var external = 0
        val split = ServerHttpClient.forTesting(
            address = SelfHostedAddressPolicy.parse("https://books.example.org"),
            client = HttpClient(MockEngine { request ->
                pinned++
                requests += request
                if (request.url.encodedPath == "/start") {
                    respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "https://files.example.net/bounce"))
                } else {
                    respond("ok", HttpStatusCode.OK)
                }
            }),
            externalClient = HttpClient(MockEngine { request ->
                external++
                requests += request
                respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "https://books.example.org/cover.jpg"))
            }),
            authenticator = basicAuth,
            resolver = lanResolver,
            secrets = listOf("pass-word"),
        )
        assertEquals(ServerHttpException.Kind.POLICY, assertFailsWith<ServerHttpException> { split.get("/start") }.kind)
        assertEquals(1 to 1, pinned to external)
        // Back on the same server outside its base path, after another host: refused too.
        val outside = client("https://books.example.org/komga") { request ->
            when (request.url.host) {
                "books.example.org" -> if (request.url.encodedPath == "/komga/start") {
                    respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "https://files.example.net/bounce"))
                } else {
                    respond("ok", HttpStatusCode.OK)
                }
                else -> respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "https://books.example.org/covers/1.jpg"))
            }
        }
        assertEquals(ServerHttpException.Kind.POLICY, assertFailsWith<ServerHttpException> { outside.get("/komga/start") }.kind)
        // Leaving the base path on the same server, and staying there, is followed, pinned and unsigned.
        requests.clear()
        val within = client("https://books.example.org/komga") { request ->
            if (request.url.encodedPath == "/komga/start") {
                respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "https://books.example.org/covers/1.jpg"))
            } else {
                respond("ok", HttpStatusCode.OK)
            }
        }
        assertEquals("https://books.example.org/covers/1.jpg", within.get("/komga/start").finalUrl)
        assertNull(requests.last().headers[HttpHeaders.Authorization])
        // Leaving and staying away is still followed.
        val away = client("https://books.example.org") { request ->
            when (request.url.encodedPath) {
                "/start" -> respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "https://files.example.net/a"))
                "/a" -> respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "https://files.example.net/b"))
                else -> respond("ok", HttpStatusCode.OK)
            }
        }
        assertEquals("https://files.example.net/b", away.get("/start").finalUrl)
        // A token the server adds on a redirect, under an escaped name, is never handed on as the final URL.
        val tokened = client("https://books.example.org") { request ->
            when (request.url.encodedPath) {
                "/start" -> respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "https://books.example.org/page?%74oken=fresh-server-token"))
                else -> respond("ok", HttpStatusCode.OK)
            }
        }
        assertFailsWith<IllegalArgumentException> { tokened.get("/start") }
    }

    @Test
    fun plainHttpToALanNameNeedsLanAnswers() = runTest {
        val hijacked = client("http://nas.lan:25600", resolver = { listOf("93.184.216.34") }) { respond("ok", HttpStatusCode.OK) }
        assertEquals(ServerHttpException.Kind.POLICY, assertFailsWith<ServerHttpException> { hijacked.get("/api/v1/claim") }.kind)
        val single = client("http://nas:25600", resolver = { listOf("192.168.1.9", "8.8.8.8") }) { respond("ok", HttpStatusCode.OK) }
        assertEquals(ServerHttpException.Kind.POLICY, assertFailsWith<ServerHttpException> { single.get("/api/v1/claim") }.kind)
        assertTrue(requests.isEmpty())
        client("http://192.168.1.9:25600", resolver = { error("an address needs no lookup") }) { respond("ok", HttpStatusCode.OK) }.get("/x")
        val policy = ServerConnectionPolicy(SelfHostedAddressPolicy.parse("http://nas.lan"))
        policy.checkAnswers("nas.lan", listOf("10.0.0.2", "0:0:0:0:0:0:0:1", "fe80:0:0:0:0:0:0:1%en0"))
        assertFailsWith<ServerHttpException> { policy.checkAnswers("cdn.example.com", listOf("10.0.0.2")) }
        // A NAT64 answer is a public address translated, never the local network.
        assertFailsWith<ServerHttpException> { policy.checkAnswers("nas.lan", listOf("64:ff9b:0:0:0:0:808:808")) }
    }

    @Test
    fun aUrlKeyIsFilledInOnlyOnTheWireAndOnlyForItsOrigin() = runTest {
        val key = "zkFMNLJUomMW5kYVsZZZYqTHcx8usigY"
        val server = client(
            "http://kavita.lan:5000",
            authenticator = { ServerCredentialInjection(urlKey = key) },
            secrets = listOf(key),
        ) { respond("<feed/>", HttpStatusCode.OK) }
        val response = server.get("/api/opds/${ServerUrlCredentials.PLACEHOLDER}/series/2")
        assertEquals("/api/opds/$key/series/2", requests.single().url.encodedPath)
        assertEquals("http://kavita.lan:5000/api/opds/${ServerUrlCredentials.PLACEHOLDER}/series/2", response.finalUrl)
        // The server's own links carry the real key; what the app keeps carries the placeholder.
        assertEquals("http://kavita.lan:5000/api/opds/${ServerUrlCredentials.PLACEHOLDER}/cover", server.externalUrl("/api/opds/$key/cover"))
        assertNull(server.browserUrl("/api/opds/$key/series/2"), "a browser link never needs the key")
        assertEquals("http://kavita.lan:5000/library/2", server.browserUrl("/library/2"))
        assertEquals("series-${ServerUrlCredentials.PLACEHOLDER}-2", server.externalId("series-$key-2"))
        // A credential by its shape that is no known secret (a session token the server issued) has no
        // placeholder to become, so the id is never kept; a kept placeholder is no credential.
        assertNull(server.externalIdOrNull("http://kavita.lan:5000/series/2?token=eyJhbGciOiJIUzI1NiJ9"))
        assertNull(server.externalIdOrNull("http://kavita.lan:5000/api/opds/session-issued-key/series/2"))
        assertEquals(
            "http://kavita.lan:5000/api/opds/${ServerUrlCredentials.PLACEHOLDER}/series/2",
            server.externalIdOrNull("http://kavita.lan:5000/api/opds/$key/series/2"),
        )
        assertEquals("series?page=2", server.externalIdOrNull("series?page=2"))
        // A parameter name written with escapes is still that name; a bare `key` is an ordinary lookup key.
        assertNull(server.externalIdOrNull("series/2?%74oken=eyJhbGciOiJIUzI1NiJ9"))
        assertNull(server.externalIdOrNull("series/2?%2561ccess_token=opaque-session"))
        assertEquals("/opds/book?key=book-17", server.externalIdOrNull("/opds/book?key=book-17"))
        assertEquals(ServerHttpException.Kind.POLICY, assertFailsWith<ServerHttpException> {
            server.get("https://cdn.example.com/api/opds/${ServerUrlCredentials.PLACEHOLDER}/x")
        }.kind)
        assertEquals(ServerHttpException.Kind.POLICY, assertFailsWith<ServerHttpException> { server.get("https://cdn.example.com/x/$key") }.kind)
        // Percent-encoded, once or twice, it is still the key to the server that decodes it.
        val encoded = "%" + key.first().code.toString(16) + key.drop(1)
        listOf(encoded, encoded.replace("%", "%25")).forEach { form ->
            assertEquals(ServerHttpException.Kind.POLICY, assertFailsWith<ServerHttpException>(form) {
                server.get("https://cdn.example.com/x/$form")
            }.kind)
            assertNull(server.externalUrl("/api/opds/$form/cover"), "never kept with the key in it")
            assertFailsWith<IllegalArgumentException> { server.externalId("series-$form") }
        }
        assertEquals(1, requests.size, "nothing reached the other host")
        // A key in another host's name never reaches DNS either.
        val looked = mutableListOf<String>()
        val watched = client(
            "http://kavita.lan:5000",
            authenticator = { ServerCredentialInjection(urlKey = key) },
            resolver = { host -> looked += host; lanResolver.resolve(host) },
            secrets = listOf(key),
        ) { respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "https://${key.lowercase()}.example.com/x")) }
        assertEquals(ServerHttpException.Kind.POLICY, assertFailsWith<ServerHttpException> { watched.get("/start") }.kind)
        assertTrue(looked.none { key.lowercase() in it }, "looked up: $looked")
        val keyless = client("http://kavita.lan:5000") { respond("<feed/>", HttpStatusCode.OK) }
        assertEquals(ServerHttpException.Kind.UNAUTHORIZED, assertFailsWith<ServerHttpException> {
            keyless.get("/api/opds/${ServerUrlCredentials.PLACEHOLDER}")
        }.kind)
    }

    @Test
    fun aHostNamedLikeThePlaceholderReachesTheTransportAsConfigured() = runTest {
        val key = "zkFMNLJUomMW5kYVsZZZYqTHcx8usigY"
        val marked = "${ServerUrlCredentials.PLACEHOLDER}.lan"
        val server = client("http://$marked:5000", authenticator = { ServerCredentialInjection(urlKey = key) }, secrets = listOf(key)) {
            respond("<feed/>", HttpStatusCode.OK)
        }
        server.get("/api/opds/${ServerUrlCredentials.PLACEHOLDER}/series/2")
        assertEquals(marked, requests.single().url.host, "the key goes in the path only")
        assertEquals("/api/opds/$key/series/2", requests.single().url.encodedPath)
        // A link that holds the marker only in its host name needs no key.
        val keyless = client("http://$marked:5000") { respond("<feed/>", HttpStatusCode.OK) }
        keyless.get("/plain")
        assertEquals(marked, requests.last().url.host)
    }

    @Test
    fun anExportedLinkNeverNamesAKeyInItsHostWhateverTheCase() = runTest {
        val key = "zkFMNLJUomMW5kYVsZZZYqTHcx8usigY"
        val server = client("http://kavita.lan:5000", secrets = listOf(key)) { respond("ok", HttpStatusCode.OK) }
        // Host names are kept in lower case: the mixed-case key is no longer there as written.
        assertNull(server.externalUrl("https://$key.example.com/cover.jpg"))
        assertNull(server.browserUrl("https://$key.example.com/series/2"))
        assertNull(server.externalUrl("https://cdn.example.com.$key/cover.jpg"))
        assertEquals("https://cdn.example.com/cover.jpg", server.externalUrl("https://cdn.example.com/cover.jpg"))
        assertEquals("http://kavita.lan:5000/library/2", server.browserUrl("/library/2"))
    }

    @Test
    fun aShortPasswordOrAKeyInAnIdsHostIsNeverKept() = runTest {
        val key = "zkFMNLJUomMW5kYVsZZZYqTHcx8usigY"
        // Too short to look for in text, a password still names a host when it is one of its labels.
        val short = client("http://kavita.lan:5000", secrets = listOf("pw", "lan")) { respond("ok", HttpStatusCode.OK) }
        assertNull(short.externalUrl("https://pw.example.com/cover.jpg"))
        assertNull(short.externalUrl("https://cdn.PW.example.com/cover.jpg"))
        assertEquals("https://pwned.example.com/cover.jpg", short.externalUrl("https://pwned.example.com/cover.jpg"))
        // The configured host names nothing the configuration does not already hold.
        assertEquals("http://kavita.lan:5000/library/2", short.browserUrl("/library/2"))
        assertNull(short.externalIdOrNull("https://pw.example.com/series/2"))
        assertEquals("series-pw-2", short.externalIdOrNull("series-pw-2"))

        // An id that is a link is judged as a link: its host is compared without case.
        val keyed = client("http://kavita.lan:5000", secrets = listOf(key)) { respond("ok", HttpStatusCode.OK) }
        assertNull(keyed.externalIdOrNull("https://${key.lowercase()}.example.com/series/2"))
        assertNull(keyed.externalIdOrNull("https://cdn.example.com.${key.uppercase()}/series/2"))
        assertEquals("https://cdn.example.com/series/2", keyed.externalIdOrNull("https://cdn.example.com/series/2"))
        // A scheme-relative id names a host just the same.
        assertNull(short.externalIdOrNull("//PW.example.test/item"))
        assertNull(keyed.externalIdOrNull("//${key.lowercase()}.example.test/item"))
        // A link whose host cannot be read is never kept: its host could not be checked.
        assertNull(short.externalIdOrNull("//PW.example.test:bad/item"))
        assertNull(short.externalIdOrNull("https://PW.example.test:bad/item"))
        // Nor one without a host (a parser would supply one), nor one with user info.
        assertNull(keyed.externalIdOrNull("https://"))
        assertNull(keyed.externalIdOrNull("https://:443/item"))
        assertNull(keyed.externalIdOrNull("//:443/item"))
        assertNull(short.externalIdOrNull("https://u:pw@books.example/item"))
        assertNull(keyed.externalIdOrNull("https://user@books.example/item"))
        assertEquals("https://[::1]:8080/item", keyed.externalIdOrNull("https://[::1]:8080/item"))
        // Only an id that starts as a link is one: a link in its query names no host.
        assertEquals("series?from=https://pw.example.com", short.externalIdOrNull("series?from=https://pw.example.com"))
        assertEquals("series?from=https://:443/x", keyed.externalIdOrNull("series?from=https://:443/x"))
        // A backslash ending the host, or brackets out of pairs, leave the host unclear: never kept.
        assertNull(keyed.externalIdOrNull("https://\\pw.example.com/x"))
        assertNull(keyed.externalIdOrNull("https://books.example\\@pw.example.com/x"))
        assertNull(keyed.externalIdOrNull("https://[::1/x"))
        assertNull(keyed.externalIdOrNull("https://[[::1]/x"))
        assertNull(keyed.externalIdOrNull("https://[::1]]/x"))
        assertNull(keyed.externalIdOrNull("https://books]example/x"))
        assertNull(keyed.externalIdOrNull("https://[::1]x/x"))
        // Brackets hold only an IPv6 address, and a port is 1 to 65535 written in digits.
        assertNull(keyed.externalIdOrNull("https://[::1]:/book"))
        assertNull(keyed.externalIdOrNull("https://[::1]:+8080/book"))
        assertNull(keyed.externalIdOrNull("https://[books]/book"))
        assertNull(keyed.externalIdOrNull("https://books.example:/book"))
        assertNull(keyed.externalIdOrNull("https://books.example:0/book"))
        assertNull(keyed.externalIdOrNull("https://books.example:99999/book"))
        assertNull(keyed.externalIdOrNull("https://books.example:1:2/book"))
        assertEquals("https://books.example:8080/book", keyed.externalIdOrNull("https://books.example:8080/book"))
        // Leading zeros are read as a parser reads them; the number still has to be a port.
        assertEquals("https://books.example:000443/book", keyed.externalIdOrNull("https://books.example:000443/book"))
        assertNull(keyed.externalIdOrNull("https://books.example:0000/book"))
        assertNull(keyed.externalIdOrNull("https://books.example:00065536/book"))
        // Brackets hold a real IPv6 address, not just its characters.
        assertNull(keyed.externalIdOrNull("https://[2001:::1]/book"))
        assertEquals("https://[2001:db8::1]/book", keyed.externalIdOrNull("https://[2001:db8::1]/book"))
        // An id the app could not keep (too long, a space) is left out like one carrying a key.
        assertNull(keyed.externalIdOrNull("a".repeat(520)))
        assertNull(keyed.externalIdOrNull("has space"))
        // Only an HTTP(S) link is one the app could request: another scheme's id is text.
        assertEquals("file:///books/1", keyed.externalIdOrNull("file:///books/1"))
        // A short password that is a top-level name refuses no link under it.
        val tld = client("http://kavita.lan:5000", secrets = listOf("com")) { respond("ok", HttpStatusCode.OK) }
        assertEquals("https://cdn.example.com/cover.jpg", tld.externalUrl("https://cdn.example.com/cover.jpg"))
        assertNull(tld.externalUrl("https://com.example.org/cover.jpg"))
    }

    @Test
    fun aPlaceholderInAFragmentNeedsNoKey() = runTest {
        val server = client("http://kavita.lan:5000") { respond("<feed/>", HttpStatusCode.OK) }
        server.get("/api/series/2#${ServerUrlCredentials.PLACEHOLDER}")
        assertEquals("/api/series/2", requests.single().url.encodedPath)
        // A link to another host is not refused for it either: a fragment never leaves the device.
        server.get("https://cdn.example.com/cover.jpg#${ServerUrlCredentials.PLACEHOLDER}")
        assertEquals("cdn.example.com", requests.last().url.host)
        assertEquals("http://kavita.lan:5000/api/series/2", server.get("/api/series/2#part").finalUrl)
        // A keyed link that ends in an empty query keeps it when the key is filled in.
        val urlKey = "zkFMNLJUomMW5kYVsZZZYqTHcx8usigY"
        val keyed = client("http://kavita.lan:5000", authenticator = { ServerCredentialInjection(urlKey = urlKey) }, secrets = listOf(urlKey)) {
            respond("<feed/>", HttpStatusCode.OK)
        }
        keyed.get("/api/opds/${ServerUrlCredentials.PLACEHOLDER}/series/2?#part")
        assertEquals("http://kavita.lan:5000/api/opds/$urlKey/series/2?", requests.last().url.toString())
        keyed.get("/api/opds/${ServerUrlCredentials.PLACEHOLDER}/series/2#part")
        assertEquals("http://kavita.lan:5000/api/opds/$urlKey/series/2", requests.last().url.toString())

        // A redirect elsewhere whose key is only in its fragment succeeds, the fragment dropped.
        val key = "zkFMNLJUomMW5kYVsZZZYqTHcx8usigY"
        val encoded = "%" + key.first().code.toString(16) + key.drop(1)
        val redirected = client("http://kavita.lan:5000", secrets = listOf(key)) { request ->
            if (request.url.host == "kavita.lan") {
                respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "https://cdn.example.com/c.jpg#$encoded"))
            } else {
                respond("ok", HttpStatusCode.OK)
            }
        }
        assertEquals("https://cdn.example.com/c.jpg", redirected.get("/api/cover").finalUrl)
        assertEquals("", requests.last().url.fragment)
        // A link the app keeps holds no fragment either (a kept URI may not carry one).
        assertEquals("https://cdn.example.com/cover.jpg", server.externalUrl("https://cdn.example.com/cover.jpg#preview"))
        // A link the app could not keep (a space left in its path) is none: a cover is then left out.
        assertNull(server.externalUrl("https://cdn.example.com/c #preview"))
        // A link without a host never becomes one the parser made up.
        assertNull(server.externalUrl("https://:443/cover.jpg"))
        assertNull(server.externalUrl("//:443/cover.jpg"))
        assertNull(server.externalUrl("https://[::1]:+8080/cover.jpg"))
        // An HTTP(S) link without `//` names no host; a parser would make it localhost.
        assertNull(server.externalUrl("https:/cover.jpg"))
        assertNull(server.externalUrl("https:cover.jpg"))
        assertNull(server.externalUrl("https:x//cdn.example.com/cover.jpg"))
        // A reference with an empty path keeps the path it is resolved against (RFC 3986 §5.2.2).
        val feed = Url("https://books.example.org/komga/feed?old=1")
        assertEquals("https://books.example.org/komga/feed?page=2", ServerHttpClient.resolveReference(feed, "?page=2").toString())
        assertEquals("https://books.example.org/komga/feed?old=1#part", ServerHttpClient.resolveReference(feed, "#part").toString())
        assertEquals("https://books.example.org/komga/next", ServerHttpClient.resolveReference(feed, "next").toString())
        // The empty query `?` is written for a query-only reference, kept for a fragment-only one and
        // never carried over to a new path.
        assertEquals("https://books.example.org/komga/feed?", ServerHttpClient.resolveReference(feed, "?").toString())
        assertEquals("https://books.example.org/komga/feed?#part", ServerHttpClient.resolveReference(feed, "?#part").toString())
        val emptyQuery = Url("https://books.example.org/komga/feed?")
        assertEquals("https://books.example.org/komga/feed?#part", ServerHttpClient.resolveReference(emptyQuery, "#part").toString())
        assertEquals("https://books.example.org/komga/feed?page=2", ServerHttpClient.resolveReference(emptyQuery, "?page=2").toString())
        assertEquals("https://books.example.org/komga/next", ServerHttpClient.resolveReference(emptyQuery, "next").toString())
        assertEquals("https://books.example.org/komga/next?", ServerHttpClient.resolveReference(feed, "next?").toString())
        assertEquals("https://books.example.org/komga/next?#part", ServerHttpClient.resolveReference(emptyQuery, "next?#part").toString())
        assertEquals("https://books.example.org/root?#part", ServerHttpClient.resolveReference(feed, "/root?#part").toString())
        assertEquals("https://cdn.example.com/a?#part", ServerHttpClient.resolveReference(feed, "//cdn.example.com/a?#part").toString())
        assertEquals("https://cdn.example.com/a?#part", ServerHttpClient.resolveReference(feed, "https://cdn.example.com/a?#part").toString())
        assertEquals("https://cdn.example.com/a#part", ServerHttpClient.resolveReference(emptyQuery, "https://cdn.example.com/a#part").toString())
        // A query that holds `?` itself is a query, not the empty marker.
        assertEquals("https://books.example.org/komga/next?q=a?", ServerHttpClient.resolveReference(feed, "next?q=a?").toString())
        assertEquals("http://kavita.lan:5000/library/2", server.browserUrl("/library/2#top"))
        // Removing the fragment changes nothing else, a space as parsed included.
        server.get("http://kavita.lan:5000/a%20b/c #part")
        assertEquals("/a%20b/c ", requests.last().url.encodedPath)
    }

    @Test
    fun aPostIsNotRedirectedToAnotherHostEvenAsAGet() = runTest {
        // A 303 (or a 302 after POST) would turn the request into a GET; it is judged before that.
        listOf(HttpStatusCode.SeeOther, HttpStatusCode.Found, HttpStatusCode.MovedPermanently).forEach { status ->
            requests.clear()
            val server = client("https://books.example.org") { request ->
                when (request.url.host) {
                    "books.example.org" -> respond("", status, headersOf(HttpHeaders.Location, "https://collector.example.net/x"))
                    else -> respond("{}", HttpStatusCode.OK)
                }
            }
            assertEquals(ServerHttpException.Kind.POLICY, assertFailsWith<ServerHttpException> { server.post("/api/progress", "{}".encodeToByteArray()) }.kind)
            assertEquals(1, requests.size, "$status")
        }
        // On the same origin a 303 after POST is followed as a GET.
        val same = client("https://books.example.org") { request ->
            if (request.url.encodedPath == "/old") respond("", HttpStatusCode.SeeOther, headersOf(HttpHeaders.Location, "/new"))
            else respond("{}", HttpStatusCode.OK)
        }
        same.post("/old", "{}".encodeToByteArray())
        assertEquals("GET", requests.last().method.value)
    }

    @Test
    fun aSessionTokenTheAppSendsIsASecretWhereverItShowsUp() = runTest {
        val token = "eyJhbGciOiJIUzI1NiJ9.session-issued.sig"
        val server = client("https://books.example.org", authenticator = { ServerCredentialInjection(headers = mapOf("Authorization" to "Bearer $token")) }) { request ->
            when (request.url.host) {
                "books.example.org" -> respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "https://files.example.net/book.epub?sid=$token"))
                else -> respond("epub", HttpStatusCode.OK)
            }
        }
        // The token never stored as a secret still never goes to another host once the app has sent it.
        assertEquals(ServerHttpException.Kind.POLICY, assertFailsWith<ServerHttpException> { server.get("/book/1/file") }.kind)
        assertEquals(1, requests.size)
        // Nor is it kept in an identifier, in any encoding, nor shown in text.
        val encoded = "%" + token.first().code.toString(16) + token.drop(1)
        assertEquals("series-${ServerUrlCredentials.PLACEHOLDER}", server.externalId("series-$token"))
        assertNull(server.externalIdOrNull("series?sid=$encoded"))
        assertEquals("signed in as ***", server.redact("signed in as $token"))
        // A link with a value the app never sent (a CDN's own signature) is followed.
        val signed = client("https://books.example.org") { request ->
            when (request.url.host) {
                "books.example.org" -> respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "https://files.example.net/book.epub?sig=cdn-signature"))
                else -> respond("epub", HttpStatusCode.OK)
            }
        }
        assertEquals("epub", signed.get("/book/1/file").body.decodeToString())
    }

    @Test
    fun everyClientOfOneServerKnowsTheTokensAnyOfThemSent() = runTest {
        val token = "eyJhbGciOiJIUzI1NiJ9.catalogue-session.sig"
        val history = ServerCredentialHistory()
        val engine = MockEngine { request ->
            requests += request
            when (request.url.host) {
                "books.example.org" -> respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "https://files.example.net/cover.jpg?sid=$token"))
                else -> respond("img", HttpStatusCode.OK)
            }
        }
        val address = SelfHostedAddressPolicy.parse("https://books.example.org")
        val catalogue = ServerHttpClient.forTesting(
            address, HttpClient(engine), authenticator = { ServerCredentialInjection(headers = mapOf("Authorization" to "Bearer $token")) }, history = history,
        )
        val resources = ServerHttpClient.forTesting(address, HttpClient(engine), history = history)
        val stranger = ServerHttpClient.forTesting(address, HttpClient(engine))
        runCatching { catalogue.get("/api/series") }
        requests.clear()
        // The client that keeps links and fetches images never sent the token, but knows it.
        val encoded = "%" + token.first().code.toString(16) + token.drop(1)
        assertNull(resources.externalIdOrNull("series?sid=$encoded"))
        assertEquals("https://books.example.org/c?sid=${ServerUrlCredentials.PLACEHOLDER}", resources.externalUrl("/c?sid=$token"))
        assertEquals(ServerHttpException.Kind.POLICY, assertFailsWith<ServerHttpException> { resources.get("/cover/1") }.kind)
        assertEquals(1, requests.size, "the redirect carrying the token is not followed")
        // A client of another server (another history) knows nothing of it.
        assertEquals("series?sid=$token", stranger.externalId("series?sid=$token"))
    }

    @Test
    fun aShortCredentialIsStillNeverSentToAnotherHost() = runTest {
        val server = client(
            "https://books.example.org",
            authenticator = { ServerCredentialInjection(query = mapOf("k" to "q7z"), headers = mapOf("Authorization" to "Bearer long-session-token-1")) },
            secrets = listOf("pwd"),
        ) { request ->
            when (request.url.host) {
                "books.example.org" -> respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, request.url.parameters["next"] ?: "/"))
                else -> respond("ok", HttpStatusCode.OK)
            }
        }
        // A whole query value, path segment or encoded form of the short key or the stored short password.
        listOf("https://files.example.net/x?sid=q7z", "https://files.example.net/q7z/x", "https://files.example.net/x?u=%70wd").forEach { next ->
            assertEquals(ServerHttpException.Kind.POLICY, assertFailsWith<ServerHttpException>(next) {
                server.get("/start?next=" + next.encodeURLParameterForTest())
            }.kind)
        }
        // Inside a longer word it is no credential: the redirect is followed.
        assertEquals("ok", server.get("/start?next=" + "https://files.example.net/q7zebra".encodeURLParameterForTest()).body.decodeToString())
    }

    @Test
    fun aTokenSentWhileARedirectWaitsIsASecretWhenTheRedirectIsFollowed() = runTest {
        val token = "eyJhbGciOiJIUzI1NiJ9.issued-meanwhile.sig"
        val history = ServerCredentialHistory()
        val address = SelfHostedAddressPolicy.parse("https://books.example.org")
        lateinit var catalogue: ServerHttpClient
        val engine = MockEngine { request ->
            requests += request
            when (request.url.encodedPath) {
                // The catalogue signs in and sends its new token while the cover request waits for its answer.
                "/cover/1" -> {
                    catalogue.get("/api/series")
                    respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "https://files.example.net/cover.jpg?sid=$token"))
                }
                else -> respond("ok", HttpStatusCode.OK)
            }
        }
        catalogue = ServerHttpClient.forTesting(
            address, HttpClient(engine), authenticator = { ServerCredentialInjection(headers = mapOf("Authorization" to "Bearer $token")) }, history = history,
        )
        val resources = ServerHttpClient.forTesting(address, HttpClient(engine), history = history)
        assertEquals(ServerHttpException.Kind.POLICY, assertFailsWith<ServerHttpException> { resources.get("/cover/1") }.kind)
        assertTrue(requests.none { it.url.host == "files.example.net" }, "the redirect carrying the new token is not followed")
    }

    @Test
    fun aRequestNeverForgetsItsOwnCredentialWhenTheSharedHistoryMovesOn() = runTest {
        val history = ServerCredentialHistory()
        val address = SelfHostedAddressPolicy.parse("https://books.example.org")
        val engine = MockEngine { request ->
            requests += request
            when (request.url.host) {
                "books.example.org" -> {
                    // Other clients rotate through more tokens than the history keeps meanwhile.
                    history.remember((1..100).map { "rotated-session-token-$it" })
                    respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "https://files.example.net/c.jpg?k=own-query-key-1"))
                }
                else -> respond("img", HttpStatusCode.OK)
            }
        }
        val server = ServerHttpClient.forTesting(
            address, HttpClient(engine), authenticator = { ServerCredentialInjection(query = mapOf("k" to "own-query-key-1")) }, history = history,
        )
        assertEquals(ServerHttpException.Kind.POLICY, assertFailsWith<ServerHttpException> { server.get("/cover/1") }.kind)
        assertTrue(requests.none { it.url.host == "files.example.net" })
    }

    @Test
    fun aTransportErrorNamesNoTokenSentWhileItWaited() = runTest {
        val token = "eyJhbGciOiJIUzI1NiJ9.issued-meanwhile.sig"
        val encoded = "%" + token.first().code.toString(16) + token.drop(1)
        val history = ServerCredentialHistory()
        val address = SelfHostedAddressPolicy.parse("https://books.example.org")
        lateinit var catalogue: ServerHttpClient
        val engine = MockEngine { request ->
            if (request.url.encodedPath == "/api/series") return@MockEngine respond("ok", HttpStatusCode.OK)
            catalogue.get("/api/series")
            error("connection reset while reading /x?q=$encoded")
        }
        catalogue = ServerHttpClient.forTesting(
            address, HttpClient(engine), authenticator = { ServerCredentialInjection(headers = mapOf("Authorization" to "Bearer $token")) }, history = history,
        )
        val resources = ServerHttpClient.forTesting(address, HttpClient(engine), history = history)
        assertEquals("Server request failed", assertFailsWith<ServerHttpException> { resources.get("/x") }.message)
    }

    @Test
    fun aKeptLinkNeverHoldsAShortCredentialAsAWholePart() = runTest {
        val server = client("https://books.example.org", secrets = listOf("q7z")) { respond("ok", HttpStatusCode.OK) }
        assertNull(server.externalUrl("/cover?sid=q7z"))
        assertNull(server.externalUrl("/q7z/cover"))
        assertNull(server.externalUrl("/cover?sid=%71%37%7a"))
        assertNull(server.browserUrl("https://cdn.example.net/x?u=q7z"))
        assertNull(server.externalIdOrNull("https://books.example.org/series?u=q7z"))
        assertNull(server.externalIdOrNull("//books.example.org/q7z"))
        // An opaque id that is the credential whole is the credential; inside a longer word it is none.
        assertNull(server.externalIdOrNull("q7z"))
        assertNull(server.externalIdOrNull("%71%37%7a"))
        // Encoded more times than are decoded here: still taken for the credential.
        assertNull(server.externalIdOrNull("%2525252571%2525252537%252525257a"))
        assertEquals("q7zebra", server.externalId("q7zebra"))
        assertEquals("https://books.example.org/cover/q7zebra", server.externalUrl("/cover/q7zebra"))
        assertEquals("https://books.example.org/series/q7zebra", server.externalId("https://books.example.org/series/q7zebra"))
    }

    @Test
    fun aShortCredentialHoldingADelimiterIsStillOneWholePart() {
        val redactor = ServerSecretRedactor(listOf("a+b", "c:d", "e=f", "g h"))
        listOf(
            "https://files.example.net/x?u=a%2Bb",
            "https://files.example.net/x?u=a%252Bb",
            "https://files.example.net/c:d/x",
            "https://files.example.net/x?u=c%3Ad",
            "https://files.example.net/x?u=e=f",
            "https://files.example.net/x?u=g+h",
        ).forEach { url -> assertTrue(redactor.urlContainsSecret(url), url) }
        assertFalse(redactor.urlContainsSecret("https://files.example.net/x?u=a%2Bbc"))
        assertFalse(redactor.urlContainsSecret("https://files.example.net/c:de/x"))
    }

    @Test
    fun aCredentialWithASpaceIsFoundWhereAFormDecoderReadsIt() = runTest {
        val redactor = ServerSecretRedactor(listOf("my pass"))
        assertTrue(redactor.urlContainsSecret("https://files.example.net/x?q=my+pass"))
        assertTrue(redactor.urlContainsSecret("https://files.example.net/x?q=%6Dy+pass"))
        assertTrue(redactor.containsSecret("GET /x?q=my+pass failed"))
        // Decoded once by a proxy, then read as a form by the server.
        assertTrue(redactor.urlContainsSecret("https://files.example.net/x?q=my%2Bpa%2573s"))
        assertTrue(redactor.containsSecret("GET /x?q=my%2Bpa%2573s failed"))
        // Three levels of percent-encoding, then read as a form.
        assertTrue(redactor.containsSecret("GET /x?q=my%25252Bpass failed"))
        assertFalse(redactor.urlContainsSecret("https://files.example.net/x?q=my+pas"))
        val server = client("https://books.example.org", secrets = listOf("my pass")) { respond("ok", HttpStatusCode.OK) }
        assertNull(server.browserUrl("https://cdn.example.net/x?u=my+pass"))
        assertNull(server.externalUrl("/cover?u=my+pass"))
    }

    @Test
    fun aQueryValueIsReadAsAFormDecoderReadsIt() {
        // A raw `+` is a space and `%2B` a plus: decoding first would turn both into one.
        val redactor = ServerSecretRedactor(listOf("+ b", "a +"))
        listOf(
            "https://files.example.net/x?u=%2B+b",
            "https://files.example.net/x?u=a+%2B",
            "https://files.example.net/x?%2B+b=1",
        ).forEach { url -> assertTrue(redactor.urlContainsSecret(url), url) }
        assertFalse(redactor.urlContainsSecret("https://files.example.net/x?u=%2B+bc"))
    }

    @Test
    fun theKeyPlaceholderIsNoCredentialInAnyShape() {
        val redactor = ServerSecretRedactor()
        val kept = ServerUrlCredentials.PLACEHOLDER
        assertFalse(redactor.hasCredentialShape("Authorization: Bearer $kept"))
        assertFalse(redactor.hasCredentialShape("/x?token=$kept"))
        assertFalse(redactor.hasCredentialShape("/api/opds/$kept/series"))
        assertTrue(redactor.hasCredentialShape("Authorization: Bearer abc123"))
    }

    @Test
    fun aTransportErrorNeverCarriesAnEncodedCredential() = runTest {
        val key = "zkFMNLJUomMW5kYVsZZZYqTHcx8usigY"
        val encoded = "%" + key.first().code.toString(16) + key.drop(1)
        val server = client("https://books.example.org", secrets = listOf(key)) { error("connection reset while reading /x?q=$encoded") }
        val failure = assertFailsWith<ServerHttpException> { server.get("/x") }
        assertEquals(ServerHttpException.Kind.TRANSPORT, failure.kind)
        assertEquals("Server request failed", failure.message)
        val plain = client("https://books.example.org") { error("connection reset") }
        assertEquals("connection reset", assertFailsWith<ServerHttpException> { plain.get("/x") }.message)
    }

    @Test
    fun aKeptLinkNeverHoldsACredentialUnderAnEscapedName() = runTest {
        val server = client("https://books.example.org") { respond("ok", HttpStatusCode.OK) }
        assertNull(server.externalUrl("/cover?%74oken=issued-by-the-server"))
        assertNull(server.browserUrl("/series/2?%2561ccess_token=issued-by-the-server"))
        // Written plainly it is masked as before (and so never opened in a browser).
        assertEquals("https://books.example.org/cover?token=***", server.externalUrl("/cover?token=issued-by-the-server"))
        assertNull(server.browserUrl("/cover?token=issued-by-the-server"))
    }

    @Test
    fun aCallerHeaderNeverDoublesTheRequestCap() = runTest {
        val name = serverRequestCapHeader ?: return@runTest
        val server = client("https://books.example.org") { respond("ok", HttpStatusCode.OK) }
        server.get("/x", maxBytes = 4_096, headers = mapOf(name to "999999999"))
        assertEquals(listOf("4096"), requests.single().headers.getAll(name))
    }

    @Test
    fun anEscapedSlashNeverCarriesCredentialsOutOfTheBasePath() = runTest {
        val server = client("https://books.example.org/komga") { respond("ok", HttpStatusCode.OK) }
        assertFalse(server.isConfiguredOrigin(Url("https://books.example.org/komga/..%2Fadmin")))
        assertFalse(server.isConfiguredOrigin(Url("https://books.example.org/komga/a%2fb")))
        // Escaped twice, a proxy and then the server each decoding once still route it out of the base.
        assertFalse(server.isConfiguredOrigin(Url("https://books.example.org/komga/%252e%252e/admin")))
        assertFalse(server.isConfiguredOrigin(Url("https://books.example.org/komga/..%252Fadmin")))
        assertFalse(server.isConfiguredOrigin(Url("https://books.example.org/komga/a%25255cb")))
        assertTrue(server.isConfiguredOrigin(Url("https://books.example.org/komga/100%2525")))
        // An escape only a decoding writes (`%25%32%66` is `%2f`, then `/`) is judged at that level too.
        assertFalse(server.isConfiguredOrigin(Url("https://books.example.org/komga/..%25%32%66admin")))
        assertFalse(server.isConfiguredOrigin(Url("https://books.example.org/komga/%25%32%65%25%32%65/admin")))
        assertFalse(server.isConfiguredOrigin(Url("https://books.example.org/komga/a%25%35%63b")))
        // An escaped dot in a file name is no dot segment at any level, and stays inside the base.
        assertTrue(server.isConfiguredOrigin(Url("https://books.example.org/komga/cover%252ejpg")))
        assertTrue(server.isConfiguredOrigin(Url("https://books.example.org/komga/a%25%32%66b")))
        // A `%` that starts no escape (`%%32%66`) is no URL the client could send at all.
        assertEquals(ServerHttpException.Kind.POLICY, assertFailsWith<ServerHttpException> { server.get("/komga/..%%32%66admin") }.kind)
        assertTrue(requests.isEmpty())
        // A base path written with escapes is compared with the path decoded as far.
        val spaced = client("https://books.example.org/my%20books") { respond("ok", HttpStatusCode.OK) }
        assertTrue(spaced.isConfiguredOrigin(Url("https://books.example.org/my%20books/series/1")))
        assertFalse(spaced.isConfiguredOrigin(Url("https://books.example.org/my%20books%25%32%66..%25%32%66other")))
        server.get("https://books.example.org/komga/a%2Fb")
        assertNull(requests.single().headers[HttpHeaders.Authorization])
        // Without a base path the whole origin is the server's, so the escape changes nothing.
        assertTrue(client("https://books.example.org") { respond("ok", HttpStatusCode.OK) }.isConfiguredOrigin(Url("https://books.example.org/a%2Fb")))
    }

    @Test
    fun underAppTransportSecurityPlainHttpToAQualifiedNameIsRefusedBeforeItIsSent() = runTest {
        val sent = mutableListOf<String>()
        fun ats(baseUrl: String) = ServerHttpClient.forTesting(
            address = SelfHostedAddressPolicy.parse(baseUrl),
            client = HttpClient(MockEngine { request -> sent += request.url.toString(); respond("ok", HttpStatusCode.OK) }),
            resolver = { listOf("192.168.1.10") },
            appTransportSecurity = true,
        )
        val refused = assertFailsWith<ServerHttpException> { ats("http://komga.lan:25600").get("/api") }
        assertEquals(ServerHttpException.Kind.POLICY, refused.kind)
        assertTrue(sent.isEmpty(), "nothing reaches a transport that would refuse it")
        ats("http://192.168.1.10:25600").get("/api")
        ats("http://komga.local:25600").get("/api")
        ats("https://komga.lan").get("/api")
        assertEquals(3, sent.size)
    }

    @Test
    fun requestsOutsideTheOriginUseThePublicOnlyClient() = runTest {
        val origin = mutableListOf<String>()
        val pinned = mutableListOf<String>()
        val external = mutableListOf<String>()
        val server = ServerHttpClient(
            address = SelfHostedAddressPolicy.parse("https://books.example.org/komga"),
            client = HttpClient(MockEngine { request -> origin += request.url.toString(); respond("ok", HttpStatusCode.OK) }),
            serverClient = HttpClient(MockEngine { request -> pinned += request.url.toString(); respond("ok", HttpStatusCode.OK) }),
            externalClient = HttpClient(MockEngine { request -> external += request.url.toString(); respond("ok", HttpStatusCode.OK) }),
            authenticator = basicAuth,
            resolver = { listOf("93.184.216.34") },
            knownSecrets = ServerSecretRedactor(),
        )
        server.get("/komga/api")
        server.get("https://books.example.org:8443/other")
        server.get("https://books.example.org/elsewhere")
        server.get("https://cdn.example.net/cover.jpg")
        assertEquals(listOf("https://books.example.org/komga/api"), origin)
        // Outside the base path on the same scheme, host and port: the server's pin, without credentials.
        assertEquals(listOf("https://books.example.org/elsewhere"), pinned)
        assertEquals(listOf("https://books.example.org:8443/other", "https://cdn.example.net/cover.jpg"), external, "another port and another host")
        // That client's own lookup accepts public answers only, for the configured host as well.
        val address = SelfHostedAddressPolicy.parse("https://books.example.org/komga")
        ServerConnectionPolicy(address).checkAnswers("books.example.org", listOf("192.168.1.10"))
        assertFailsWith<ServerHttpException> { ServerConnectionPolicy.external(address).checkAnswers("books.example.org", listOf("192.168.1.10")) }
        ServerConnectionPolicy.external(address).checkAnswers("books.example.org", listOf("93.184.216.34"))
    }

    @Test
    fun anIpv6HostIsTheSameHostHoweverItIsWritten() {
        assertEquals("::1", dev.shinsou.kmp.network.canonicalIpv6Literal("[0:0:0:0:0:0:0:1]"))
        assertEquals("2001:db8::1:0:0:1", dev.shinsou.kmp.network.canonicalIpv6Literal("2001:0DB8:0000:0000:0001:0000:0000:0001"))
        assertEquals("2001:db8:0:1:1:1:1:1", dev.shinsou.kmp.network.canonicalIpv6Literal("2001:db8:0:1:1:1:1:1"))
        assertNull(dev.shinsou.kmp.network.canonicalIpv6Literal("nas.lan"))
        val trust = ServerTlsTrust("[fd00:0:0:0:0:0:0:5]", pinnedSha256 = "ab".repeat(32))
        assertTrue(trust.isConfiguredHost("fd00::5"))
        assertTrue(trust.isConfiguredHost("[FD00::0:5]"))
        assertFalse(trust.isConfiguredHost("fd00::6"))
        val server = client("http://[fd00:0:0:0:0:0:0:5]:8080", resolver = { error("an address needs no lookup") }) { respond("ok", HttpStatusCode.OK) }
        assertTrue(server.isConfiguredOrigin(Url("http://[fd00::5]:8080/api")))
    }

    @Test
    fun anIpv4MappedHostIsItsIpv4Address() {
        // OkHttp connects to [::ffff:a.b.c.d] as a.b.c.d and reports the peer so.
        assertEquals("192.168.1.2", normalizeServerHost("[::ffff:192.168.1.2]"))
        assertEquals("192.168.1.2", normalizeServerHost("::FFFF:C0A8:102"))
        assertEquals("::1", normalizeServerHost("[::1]"))
        assertNull(dev.shinsou.kmp.network.ipv4MappedLiteral("fd00::5"))
        val trust = ServerTlsTrust("[::ffff:c0a8:102]", pinnedSha256 = "ab".repeat(32))
        assertTrue(trust.isConfiguredHost("192.168.1.2"))
        val server = client("https://[::ffff:192.168.1.2]:8443", resolver = { error("an address needs no lookup") }) { respond("ok", HttpStatusCode.OK) }
        assertTrue(server.isConfiguredOrigin(Url("https://192.168.1.2:8443/api")))
    }

    @Test
    fun aServerNameOutsideAsciiIsRefused() {
        assertFalse(isAsciiServerHost("例え.jp"))
        assertTrue(isAsciiServerHost("xn--r8jz45g.jp"))
        assertFailsWith<IllegalArgumentException> {
            ServerSourceConfig(instanceId = ID, kind = ServerKind.KOMGA, displayName = "x", baseUrl = "https://例え.jp", authMode = ServerAuthMode.NONE)
        }
    }

    @Test
    fun aStartFeedIsStoredOnlyInTheFormTheServerReceives() {
        val key = "zkFMNLJUomMW5kYVsZZZYqTHcx8usigY"
        // A `..` that drops the key segment leaves no key behind in the form that is kept.
        val raw = "/api/opds/$key/../../../opds/feed"
        assertEquals("/opds/feed", ServerUrlCredentials.normalizedPathAndQuery(raw))
        assertNull(ServerUrlCredentials.extract(raw))
        assertEquals("/opds?x=/../y", ServerUrlCredentials.normalizedPathAndQuery("/a/../opds?x=/../y"))
        assertFailsWith<IllegalArgumentException> {
            ServerSourceConfig(instanceId = ID, kind = ServerKind.OPDS, displayName = "x", baseUrl = "http://kavita.lan", catalogPath = raw, authMode = ServerAuthMode.NONE)
        }
    }

    @Test
    fun aConfinedClientNeverAcceptsAnAnswerFromOutsideTheServer() = runTest {
        // A sign-in check: a redirect to a public page (even one that redirects back) is no confirmation.
        val server = client("https://books.example.org/komga", confined = true) { request ->
            when (request.url.host) {
                "books.example.org" -> if (request.url.encodedPath == "/komga/actuator/info") {
                    respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "https://status.example.net/info"))
                } else {
                    respond("{}", HttpStatusCode.OK)
                }
                else -> respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "https://books.example.org/komga/ok"))
            }
        }
        val outside = assertFailsWith<ServerHttpException> { server.get("actuator/info") }
        assertEquals(ServerHttpException.Kind.UNAUTHORIZED, outside.kind)
        // Refused by this client's rule, not by the server: no refusal of the credentials.
        assertTrue(outside.outsideServer)
        assertEquals(1, requests.size, "nothing is sent outside the server")
        val elsewhere = assertFailsWith<ServerHttpException> { server.get("https://books.example.org/other") }
        assertEquals(ServerHttpException.Kind.UNAUTHORIZED, elsewhere.kind)
        assertTrue(elsewhere.outsideServer)
        // Inside the base path a confined client works as usual.
        assertEquals(200, server.get("api/v1/libraries").status)
    }

    @Test
    fun aConfinedSignInSentOutsideTheServerAsksToSignInAgain() = runTest {
        // Kavita's login is a POST; a proxy answering 303 outside the base path, or a downgrade to
        // HTTP, must read as "sign in again", not as a server that cannot be reached.
        val server = client("https://books.example.org/kavita", confined = true) { request ->
            when (request.url.encodedPath) {
                "/kavita/api/Plugin/authenticate" ->
                    respond("", HttpStatusCode.SeeOther, headersOf(HttpHeaders.Location, "/sso/login"))
                "/kavita/api/downgrade" ->
                    respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "http://books.example.org/kavita/api/ok"))
                else -> respond("{}", HttpStatusCode.OK)
            }
        }
        val login = assertFailsWith<ServerHttpException> {
            server.post("api/Plugin/authenticate", body = "{}".encodeToByteArray(), contentType = "application/json")
        }
        assertEquals(ServerHttpException.Kind.UNAUTHORIZED, login.kind)
        assertEquals(ServerHttpException.Kind.UNAUTHORIZED, assertFailsWith<ServerHttpException> { server.get("api/downgrade") }.kind)
        assertEquals(2, requests.size, "neither redirect is followed")
    }

    @Test
    fun aResponseOverTheCapCancelsItsCall() = runTest {
        // respond(ByteArray) alone sends no Content-Length: the declared length is given here.
        val engine = MockEngine { respond(ByteArray(4_096), HttpStatusCode.OK, headersOf(HttpHeaders.ContentLength, "4096")) }
        val streamed = MockEngine { respond(io.ktor.utils.io.ByteReadChannel(ByteArray(4_096)), HttpStatusCode.OK) }
        listOf(engine, streamed).forEach { mock ->
            val server = ServerHttpClient.forTesting(
                address = SelfHostedAddressPolicy.parse("http://komga.lan"),
                client = HttpClient(mock),
                authenticator = basicAuth,
                resolver = lanResolver,
                secrets = emptyList(),
            )
            assertEquals(ServerHttpException.Kind.TOO_LARGE, assertFailsWith<ServerHttpException> { server.get("/big", maxBytes = 1_024) }.kind)
            // A call only completed would let an engine go on receiving the body; a cancelled one stops it.
            assertTrue(mock.responseHistory.single().callContext[kotlinx.coroutines.Job]!!.isCancelled)
        }
    }

    @Test
    fun anErrorOverTheCapIsStillThatError() = runTest {
        // A proxy's big login page: its 401 and challenge still say how to sign in.
        val challenge = headersOf(HttpHeaders.WWWAuthenticate to listOf("Basic realm=\"opds\""), HttpHeaders.ContentLength to listOf("4096"))
        val declared = MockEngine { respond(ByteArray(4_096), HttpStatusCode.Unauthorized, challenge) }
        val streamed = MockEngine {
            respond(io.ktor.utils.io.ByteReadChannel(ByteArray(4_096)), HttpStatusCode.Unauthorized, headersOf(HttpHeaders.WWWAuthenticate, "Basic realm=\"opds\""))
        }
        listOf(declared, streamed).forEach { mock ->
            val server = ServerHttpClient.forTesting(
                address = SelfHostedAddressPolicy.parse("http://komga.lan"),
                client = HttpClient(mock),
                authenticator = basicAuth,
                resolver = lanResolver,
                secrets = emptyList(),
            )
            val error = assertFailsWith<ServerHttpException> { server.get("/opds", maxBytes = 1_024) }
            assertEquals(ServerHttpException.Kind.UNAUTHORIZED, error.kind)
            assertEquals(401, error.status)
            assertEquals("Basic realm=\"opds\"", error.response?.headers?.get("www-authenticate"))
            assertEquals(0, error.response?.body?.size)
            assertTrue(mock.responseHistory.single().callContext[kotlinx.coroutines.Job]!!.isCancelled)
        }
        val bigServerError = client("http://komga.lan") { respond(ByteArray(4_096), HttpStatusCode.BadGateway) }
        val failure = assertFailsWith<ServerHttpException> { bigServerError.get("/x", maxBytes = 1_024) }
        assertEquals(ServerHttpException.Kind.HTTP, failure.kind)
        assertEquals(502, failure.status)
    }

    @Test
    fun anErrorWhoseUrlCannotBeMaskedIsStillThatError() = runTest {
        // The server redirects to a URL echoing the password percent-encoded, then asks for a sign-in.
        val server = client("http://komga.lan") { request ->
            if (request.url.encodedPath == "/opds") {
                respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "/login?echo=pass%2Dword"))
            } else {
                respond("", HttpStatusCode.Unauthorized, headersOf(HttpHeaders.WWWAuthenticate, "Basic"))
            }
        }
        val error = assertFailsWith<ServerHttpException> { server.get("/opds") }
        assertEquals(ServerHttpException.Kind.UNAUTHORIZED, error.kind)
        assertEquals("Basic", error.response?.headers?.get("www-authenticate"))
        assertEquals("http://komga.lan", error.response?.finalUrl)
        // Content at such a URL is still refused.
        val content = client("http://komga.lan") { request ->
            if (request.url.encodedPath == "/opds") {
                respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "/feed?echo=pass%2Dword"))
            } else {
                respond("<feed/>", HttpStatusCode.OK)
            }
        }
        assertFailsWith<IllegalArgumentException> { content.get("/opds") }
    }

    @Test
    fun aFinalUrlNamingAShortCredentialIsNeverHandedOn() = runTest {
        // The server echoes a three-character password as a whole path segment of where it redirects.
        fun server(status: HttpStatusCode) = client("http://komga.lan", secrets = listOf("pass-word", "q7z")) { request ->
            if (request.url.encodedPath == "/opds") {
                respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "/books/q7z"))
            } else {
                respond("", status, headersOf(HttpHeaders.WWWAuthenticate, "Basic"))
            }
        }
        assertFailsWith<IllegalArgumentException> { server(HttpStatusCode.OK).get("/opds") }
        val error = assertFailsWith<ServerHttpException> { server(HttpStatusCode.Unauthorized).get("/opds") }
        assertEquals(ServerHttpException.Kind.UNAUTHORIZED, error.kind)
        assertEquals("http://komga.lan", error.response?.finalUrl)
    }

    @Test
    fun aDotSegmentWithPathParametersLeavesTheBasePath() = runTest {
        val server = client("http://komga.lan/komga") { respond("", HttpStatusCode.OK) }
        // Servers that drop `;…` before resolving dot segments read these as `..` or `.`.
        listOf("/komga/..;/admin", "/komga/..;x/admin", "/komga/%2e%2e;/admin", "/komga/..%3B/admin", "/komga/.;/x").forEach { path ->
            assertFalse(server.isConfiguredOrigin(Url("http://komga.lan$path")), path)
        }
        assertTrue(server.isConfiguredOrigin(Url("http://komga.lan/komga/books;jsessionid=1/x")))
        // A challenge must name a scheme: an empty or malformed header asks for nothing.
        fun asks(value: String) = ServerResponse(404, mapOf("www-authenticate" to value), ByteArray(0), "http://komga.lan").requestsAuthentication
        assertFalse(asks(""))
        assertFalse(asks("  "))
        assertFalse(asks("\"realm\""))
        assertTrue(asks("Basic realm=\"x\""))
        assertTrue(asks("Bearer"))
        // What follows the scheme must be a token68 or an auth-param, not a stray `=`.
        listOf("Basic =", "Basic = x", "Basic realm=\"x", "Basic a b", "=, ,").forEach { assertFalse(asks(it), it) }
        listOf(
            "Basic abc==",
            "Bearer realm=\"komga\", error=\"invalid_token\"",
            "Digest realm = \"a\\\"b\"",
            "Basic =, Bearer",
            "Newauth realm=apps",
        ).forEach { assertTrue(asks(it), it) }
        // Every well-formed challenge is found, the comma ending one starting the next.
        assertEquals(setOf("basic", "bearer"), challengeSchemes("Basic realm=\"x\", charset=\"UTF-8\", Bearer"))
        assertEquals(setOf("bearer"), challengeSchemes("Basic =, Bearer realm=\"a\""))
        assertEquals(emptySet(), challengeSchemes("Basic =, Bearer ="))
        // A malformed parameter spoils its own challenge; it never starts a new one.
        assertEquals(setOf("bearer"), challengeSchemes("Basic realm=\"x\", charset =, Bearer"))
        assertEquals(emptySet(), challengeSchemes("Bearer realm=\"x\", error=\"bad"))
        assertEquals(setOf("basic"), challengeSchemes("Basic realm=\"x\", charset = UTF-8"))
        // A long, well-formed realm (escapes too) is read without overflowing the stack.
        assertEquals(setOf("basic"), challengeSchemes("Basic realm=\"" + "a".repeat(200_000) + "\""))
        assertEquals(setOf("basic"), challengeSchemes("Basic realm=\"" + "\\\"".repeat(50_000) + "\""))
        assertEquals(emptySet(), challengeSchemes("Basic realm=\"" + "a".repeat(200_000)))
        assertEquals(emptySet(), challengeSchemes("Basic realm=\"x\"y"))
        assertEquals(emptySet(), challengeSchemes("Basic realm=\"x\\\""))
        assertEquals(setOf("basic", "bearer"), challengeSchemes("Basic, Bearer"))
        assertEquals(setOf("basic", "bearer"), challengeSchemes("Basic abc==, Bearer"))
        // A challenge with a malformed parameter names nothing; the next well-formed one still does.
        assertEquals(emptySet(), challengeSchemes("Basic realm=\"x\", charset="))
        assertEquals(setOf("bearer"), challengeSchemes("Basic realm=\"x\", charset=, Bearer"))
        // A comma inside a quoted value is no item boundary.
        assertEquals(setOf("basic"), challengeSchemes("Basic realm=\"a, bearer b\""))
        // A token68 takes no parameters, and a parameter is named once.
        assertEquals(emptySet(), challengeSchemes("Basic abc==, realm=\"x\""))
        assertEquals(emptySet(), challengeSchemes("Basic realm=\"x\", Realm=\"y\""))
        assertEquals(setOf("bearer"), challengeSchemes("Basic abc==, realm=\"x\", Bearer error=\"invalid\""))
        assertEquals(setOf("basic"), challengeSchemes("Basic realm=\"x\", charset=\"UTF-8\""))
    }

    @Test
    fun theServersOwnRefusalIsNotMarkedOutsideTheServer() = runTest {
        val refused = client("https://books.example.org/komga", confined = true) { respond("", HttpStatusCode.Unauthorized) }
        assertFalse(assertFailsWith<ServerHttpException> { refused.get("api/v1/libraries") }.outsideServer)
    }

    @Test
    fun bodiesAreCutOffWhileStreaming() = runTest {
        val server = client("http://komga.lan") {
            // No Content-Length: the cap must hold while reading.
            respond(io.ktor.utils.io.ByteReadChannel(ByteArray(4_096)), HttpStatusCode.OK)
        }
        assertEquals(ServerHttpException.Kind.TOO_LARGE, assertFailsWith<ServerHttpException> { server.get("/big", maxBytes = 1_024) }.kind)
    }

    private companion object {
        val lanResolver = ServerHostResolver { host -> if (host.endsWith(".lan") || '.' !in host) listOf("192.168.1.10") else listOf("93.184.216.34") }
        val basicAuth = ServerRequestAuthenticator { ServerCredentialInjection(headers = mapOf("Authorization" to "Basic cmVhZGVyOnBhc3Mtd29yZA==")) }
        const val BASIC_HEADER = "Basic cmVhZGVyOnBhc3Mtd29yZA=="
        val PNG = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
    }
}

class ServerSourceStoreTest {
    @Test
    fun theListAndItsSecretsAreOneEncryptedRecordAndGoWithTheServer() = runTest {
        val kv = MemoryKeyValueStore()
        val store = ServerSourceStore(kv)
        val config = config(authMode = ServerAuthMode.BASIC, username = "reader")
        store.put(config, ServerSecret.Basic("reader", "pass-word"))
        store.setToken(ID, "jwt-token")
        assertTrue(isSensitivePluginKey(ServerSourceStore.RECORD_KEY))
        assertEquals(setOf(ServerSourceStore.RECORD_KEY), kv.values.keys, "one record, nothing beside it")
        assertEquals(ServerSecret.Basic("reader", "pass-word"), store.secret(ID))
        assertEquals("jwt-token", store.token(ID))
        val reread = ServerSourceStore(kv)
        assertEquals(listOf(ServerSourceStore.Entry(config, ServerSecret.Basic("reader", "pass-word"))), reread.entries())
        assertFalse("pass-word" in reread.entries().toString())

        store.remove(ID)
        assertEquals(emptyList(), store.load())
        val left = kv.values.getValue(ServerSourceStore.RECORD_KEY)
        assertFalse("pass-word" in left || "jwt-token" in left)
        assertNull(store.token(ID))
    }

    @Test
    fun aChangeCarriesTheSecretStoredWithItAndATokenOnlyBelongsToAStoredServer() = runTest {
        val kv = MemoryKeyValueStore()
        val store = ServerSourceStore(kv)
        assertEquals(ServerSecret.ApiKey("komga-key"), store.put(config(), ServerSecret.ApiKey("komga-key")).secret)
        // A change without a secret keeps the stored one, and says so.
        assertEquals(ServerSecret.ApiKey("komga-key"), store.update(ID) { it.copy(displayName = "Edited") }?.secret)
        store.setToken(ID, "jwt-token")
        store.update(ID) { it.copy(displayName = "Again") }
        assertEquals("jwt-token", store.token(ID), "a token outlives an edit")
        // A token for a server that is not stored is never written.
        store.setToken(OTHER_ID, "orphan")
        assertFalse("orphan" in kv.values.getValue(ServerSourceStore.RECORD_KEY))
        assertNull(store.token(OTHER_ID))
        // Nor for an id only a quarantined entry names.
        kv.values[ServerSourceStore.RECORD_KEY] = kv.values.getValue(ServerSourceStore.RECORD_KEY)
            .replaceFirst("\"unreadable\":[]", "\"unreadable\":[${brokenEntry(BROKEN)}]")
        store.setToken(BROKEN, "quarantined")
        assertFalse("quarantined" in kv.values.getValue(ServerSourceStore.RECORD_KEY))
        store.setToken(ID, null)
        assertNull(store.token(ID))
    }

    @Test
    fun anIdUsedAgainAfterItWasRemovedNeverGetsItsOldSecretBack() = runTest {
        val kv = MemoryKeyValueStore()
        val store = ServerSourceStore(kv)
        store.put(config(), ServerSecret.ApiKey("komga-key"))
        store.setToken(ID, "jwt-token")
        store.remove(ID)
        assertNull(store.put(config()).secret)
        assertNull(ServerSourceStore(kv).secret(ID))
        assertNull(store.token(ID))
    }

    @Test
    fun aRecordThatCannotBeParsedIsKeptWholeUntilCleared() = runTest {
        val kv = MemoryKeyValueStore()
        kv.putString(ServerSourceStore.RECORD_KEY, "{not json")
        val store = ServerSourceStore(kv)
        assertEquals(emptyList(), store.load())
        assertEquals(listOf(null to null), store.unreadable.value.shown())
        // Reading writes nothing; the next change keeps it inside the new record.
        assertEquals(mapOf(ServerSourceStore.RECORD_KEY to "{not json"), kv.values.toMap())
        store.put(config())
        assertEquals(listOf("{not json"), stored(kv).getValue("unreadableRecords").jsonArray.map { it.jsonPrimitive.content })
        val reread = ServerSourceStore(kv)
        assertEquals(listOf(config()), reread.load())
        assertEquals(1, reread.unreadable.value.size, "kept until cleared")
        reread.clearUnreadable()
        assertFalse("not json" in kv.values.getValue(ServerSourceStore.RECORD_KEY))
        assertEquals(listOf(config()), ServerSourceStore(kv).load())
        assertTrue(ServerSourceStore(kv).also { it.load() }.unreadable.value.isEmpty())
    }

    @Test
    fun oneEntryAStricterRuleRefusesNeitherEmptiesTheListNorIsLostBySaving() = runTest {
        val kv = MemoryKeyValueStore()
        val other = "22222222-2222-4222-8222-222222222222"
        val keyed = "55555555-5555-4555-8555-555555555555"
        val good = config()
        kv.putString(
            ServerSourceStore.RECORD_KEY,
            record(
                // Stored before the start feed had to be in resolved form: migrated to that form.
                """{"instanceId":"$other","kind":"opds","displayName":"Old feed","baseUrl":"http://opds.lan","catalogPath":"/opds/./v1.2/../v1.2/catalog","authMode":"none"}""",
                // A host outside ASCII has no safe normal form here: kept for repair.
                """{"instanceId":"$BROKEN","kind":"komga","displayName":"Broken","baseUrl":"http://bücher.lan","authMode":"none"}""",
                // A key in a feed path the current rules never accept.
                """{"instanceId":"$keyed","kind":"opds","displayName":"Keyed","baseUrl":"http://kavita.lan","catalogPath":"/api/opds/real-secret-key-123","authMode":"none"}""",
                """{"instanceId":"$ID","kind":"komga","displayName":"Home Komga","baseUrl":"http://komga.lan:25600","authMode":"api_key"}""",
                extra = """"secrets":{"$keyed":${secretJson("stored-secret")}}""",
            ),
        )
        val store = ServerSourceStore(kv)
        val loaded = store.load()
        assertEquals(setOf(ID, other), loaded.map { it.instanceId }.toSet())
        assertEquals("/opds/v1.2/catalog", loaded.single { it.instanceId == other }.catalogPath)
        assertEquals(
            listOf(BROKEN to "Broken", keyed to "Keyed"),
            store.unreadable.value.shown(),
        )

        // The next change moves it out of the servers, into the quarantine, with its secret.
        val added = config(instanceId = OTHER_ID, displayName = "Second")
        store.put(added)
        val written = stored(kv)
        assertFalse("real-secret-key-123" in written.getValue("servers").toString())
        assertTrue("real-secret-key-123" in written.getValue("unreadable").toString())
        assertTrue("stored-secret" in written.getValue("secrets").toString(), "kept while it can be repaired")
        val reread = ServerSourceStore(kv)
        assertEquals(setOf(ID, other, added.instanceId), reread.load().map { it.instanceId }.toSet())
        assertEquals(listOf(BROKEN, keyed), reread.unreadable.value.map { it.instanceId })

        // Saving that server again repairs it; removing one forgets it with its secrets.
        reread.put(config(instanceId = BROKEN, displayName = "Repaired", baseUrl = "http://xn--bcher-kva.lan"))
        reread.remove(keyed)
        assertTrue(reread.unreadable.value.isEmpty())
        assertFalse("stored-secret" in kv.values.getValue(ServerSourceStore.RECORD_KEY))
        assertEquals(good, reread.get(ID))
    }

    @Test
    fun aChangeWhoseWriteFailsChangesNothingAtAll() = runTest {
        val kv = FlakyKeyValueStore()
        kv.putString(ServerSourceStore.RECORD_KEY, record(brokenEntry(BROKEN), extra = """"secrets":{"$BROKEN":${secretJson("stored-secret")}}"""))
        val store = ServerSourceStore(kv)
        val saved = store.put(config(), ServerSecret.ApiKey("komga-key-1")) // also moves the entry into the quarantine
        store.setToken(ID, "jwt-token")
        val before = kv.values.toMap()

        kv.failPut = { true }
        val repair = config(instanceId = BROKEN, displayName = "Repaired", baseUrl = "http://xn--bcher-kva.lan")
        assertFailsWith<IllegalStateException> { store.put(repair) }
        assertFailsWith<IllegalStateException> { store.put(config(displayName = "Renamed"), ServerSecret.ApiKey("komga-key-2")) }
        assertFailsWith<IllegalStateException> { store.update(ID, ServerSecret.ApiKey("komga-key-3")) { it.copy(displayName = "Edited") } }
        assertFailsWith<IllegalStateException> { store.remove(BROKEN) }
        assertFailsWith<IllegalStateException> { store.remove(ID) }
        assertFailsWith<IllegalStateException> { store.clearUnreadable() }
        assertFailsWith<IllegalStateException> { store.setToken(ID, "other-token") }
        kv.failPut = { false }
        assertEquals(before, kv.values.toMap())
        // What is shown is still what is stored.
        assertEquals(listOf(config()), store.servers.value)
        assertEquals(listOf(BROKEN), store.unreadable.value.map { it.instanceId })
        assertEquals(ServerSecret.ApiKey("komga-key-1"), store.secret(ID))
        assertEquals(saved.secret, ServerSourceStore(kv).secret(ID))
    }

    @Test
    fun aFailedRepairIsNeverTakenForOneWhenTheIdIsAlreadyServing() = runTest {
        val kv = FlakyKeyValueStore()
        val duplicate = """{"instanceId":"$ID","kind":"komga","displayName":"Copy","baseUrl":"http://bücher.lan","authMode":"none"}"""
        kv.putString(ServerSourceStore.RECORD_KEY, record(Json.encodeToString(config()), duplicate))
        ServerSourceStore(kv).put(config(instanceId = OTHER_ID, displayName = "Second"))
        assertEquals(listOf(ID), unreadableIds(kv))

        kv.failPut = { true }
        assertFailsWith<IllegalStateException> { ServerSourceStore(kv).put(config(displayName = "Edited")) }
        kv.failPut = { false }
        val reread = ServerSourceStore(kv)
        assertEquals("Home Komga", reread.get(ID)?.displayName)
        assertEquals(listOf(ID), reread.unreadable.value.map { it.instanceId }, "the copy was never replaced")
        // An edit that commits repairs it, as saving does.
        reread.update(ID) { it.copy(displayName = "Edited") }
        assertTrue(unreadableIds(kv).isEmpty())
    }

    @Test
    fun twoStoresOnOneStorageNeverOverwriteEachOther() = runTest {
        val kv = MemoryKeyValueStore()
        kv.putString(ServerSourceStore.RECORD_KEY, record(brokenEntry(BROKEN)))
        val first = ServerSourceStore(kv)
        val second = ServerSourceStore(kv)
        first.load()
        second.load()
        second.put(config(), ServerSecret.ApiKey("komga-key"))
        val other = config(instanceId = OTHER_ID, displayName = "Second")
        first.put(other)
        assertEquals(setOf(ID, OTHER_ID), ServerSourceStore(kv).load().map { it.instanceId }.toSet())
        assertEquals(ServerSecret.ApiKey("komga-key"), ServerSourceStore(kv).secret(ID))
        assertEquals(listOf(BROKEN), unreadableIds(kv))
        second.remove(OTHER_ID)
        assertEquals(listOf(ID), ServerSourceStore(kv).load().map { it.instanceId })
        // An edit through a store that still lists the removed server never brings it back.
        assertNull(first.update(OTHER_ID) { it.copy(displayName = "Edited") })
        assertEquals(listOf(ID), ServerSourceStore(kv).load().map { it.instanceId })
    }

    @Test
    fun everyChangeHoldsTheStorageExclusively() = runTest {
        val kv = FlakyKeyValueStore()
        ServerSourceStore(kv).put(config())
        ServerSourceStore(kv).update(ID) { it.copy(displayName = "Edited") }
        ServerSourceStore(kv).setToken(ID, "jwt-token")
        ServerSourceStore(kv).remove(ID)
        ServerSourceStore(kv).clearUnreadable()
        // The token's store reads the server first, then stores the token: two.
        assertEquals(6, kv.exclusiveCalls)
        assertTrue(kv.writesOutsideExclusive.isEmpty())
    }

    @Test
    fun whatTheQuarantineDropsTakesItsSecretsWithIt() = runTest {
        val kv = FlakyKeyValueStore()
        fun entry(index: Int) = """{"instanceId":"${uuid(index)}","kind":"komga","displayName":"Old $index","baseUrl":"http://bücher.lan","authMode":"none"}"""
        // Full: the next refused entry pushes the oldest one out.
        val ids = (0 until ServerSourceStore.MAX_UNREADABLE).map(::uuid) + uuid(100) + ID
        val records = (1..ServerSourceStore.MAX_UNREADABLE_RECORDS + 1).map { Json.encodeToString("{broken $it") }
        kv.putString(
            ServerSourceStore.RECORD_KEY,
            record(
                entry(100),
                extra = """"unreadable":[${(0 until ServerSourceStore.MAX_UNREADABLE).joinToString(",") { entry(it) }}],""" +
                    """"unreadableRecords":[${records.joinToString(",")}],""" +
                    """"secrets":{${ids.joinToString(",") { "\"$it\":${secretJson("secret-$it")}" }}},""" +
                    """"tokens":{"${uuid(0)}":"token-0","${uuid(1)}":"token-1"}""",
            ),
        )
        val store = ServerSourceStore(kv)
        store.put(config())
        var written = kv.values.getValue(ServerSourceStore.RECORD_KEY)
        assertFalse("secret-${uuid(0)}" in written || "token-0" in written, "dropped from the quarantine")
        assertTrue("token-1" in written)
        assertTrue("secret-${uuid(1)}" in written && "secret-${uuid(100)}" in written)
        assertEquals(ServerSourceStore.MAX_UNREADABLE, store.unreadable.value.count { it.instanceId != null })

        // Past the bound, the oldest unparseable record goes first.
        assertEquals(
            (2..ServerSourceStore.MAX_UNREADABLE_RECORDS + 1).map { "{broken $it" },
            stored(kv).getValue("unreadableRecords").jsonArray.map { it.jsonPrimitive.content },
        )

        // Clearing forgets every quarantined secret, never a serving server's.
        kv.putString(ServerSourceStore.RECORD_KEY, record(Json.encodeToString(config()), entry(1), extra = """"secrets":{"$ID":${secretJson("kept")},"${uuid(1)}":${secretJson("gone")}}"""))
        ServerSourceStore(kv).clearUnreadable()
        written = kv.values.getValue(ServerSourceStore.RECORD_KEY)
        assertTrue("kept" in written)
        assertFalse("gone" in written)
    }

    @Test
    fun aRecordThatCannotBeOpenedIsNeverOverwritten() = runTest {
        val kv = FlakyKeyValueStore()
        ServerSourceStore(kv).put(config(), ServerSecret.ApiKey("komga-key"))
        val sealed = kv.values.getValue(ServerSourceStore.RECORD_KEY)
        kv.undecryptable += ServerSourceStore.RECORD_KEY

        val store = ServerSourceStore(kv)
        assertEquals(emptyList(), store.load())
        assertEquals(listOf(null to null), store.unreadable.value.shown())
        assertFailsWith<IllegalStateException> { store.put(config(instanceId = OTHER_ID, displayName = "Second")) }
        assertFailsWith<IllegalStateException> { store.remove(ID) }
        assertFailsWith<IllegalStateException> { store.setToken(ID, "jwt-token") }
        assertEquals(sealed, kv.values[ServerSourceStore.RECORD_KEY])
        // It opens again (the device key came back): read again, nothing lost.
        kv.undecryptable -= ServerSourceStore.RECORD_KEY
        assertEquals(listOf(config()), store.load())
        assertEquals(ServerSecret.ApiKey("komga-key"), store.secret(ID))
        // Only clearing deletes it.
        kv.undecryptable += ServerSourceStore.RECORD_KEY
        ServerSourceStore(kv).clearUnreadable()
        assertNull(kv.values[ServerSourceStore.RECORD_KEY])
        assertTrue(unreadableIds(kv).isEmpty())
    }

    @Test
    fun aRecordANewerVersionWroteIsNeverRewritten() = runTest {
        val kv = MemoryKeyValueStore()
        val newer = """{"version":2,"servers":[${Json.encodeToString(config())}],"added":"by a newer version"}"""
        kv.putString(ServerSourceStore.RECORD_KEY, newer)
        val store = ServerSourceStore(kv)
        assertEquals(emptyList(), store.load())
        assertEquals(1, store.unreadable.value.size)
        assertFailsWith<IllegalStateException> { store.put(config(instanceId = OTHER_ID)) }
        assertEquals(newer, kv.values[ServerSourceStore.RECORD_KEY])
    }

    @Test
    fun aStorageThatCannotBeReadShowsOneUnreadableEntryAndIsReadAgain() = runTest {
        val kv = FlakyKeyValueStore()
        ServerSourceStore(kv).put(config())
        kv.failGet = true
        val store = ServerSourceStore(kv)
        assertEquals(emptyList(), store.load())
        assertEquals(listOf(null to null), store.unreadable.value.shown())
        assertFailsWith<IllegalStateException> { store.put(config(instanceId = OTHER_ID)) }
        kv.failGet = false
        assertEquals(listOf(config()), store.load())
        assertTrue(store.unreadable.value.isEmpty())
    }

    @Test
    fun anUndoNeverUndoesALaterChangeAndPutsBackTheSecretItReplaced() = runTest {
        val kv = MemoryKeyValueStore()
        val first = ServerSourceStore(kv)
        val second = ServerSourceStore(kv)
        first.put(config(), ServerSecret.ApiKey("komga-key-1"))
        val keyOnly = first.put(config(), ServerSecret.ApiKey("komga-key-2"))
        assertFalse("komga-key" in keyOnly.toString())
        // Another store saves the same settings with its own key: the undo leaves that.
        second.put(config(), ServerSecret.ApiKey("komga-key-3"))
        assertNull(first.restore(keyOnly))
        assertEquals(ServerSecret.ApiKey("komga-key-3"), first.secret(ID))
        // Nothing changed since: the settings and the key it replaced go back.
        val renamed = first.put(config(displayName = "Renamed"), ServerSecret.ApiKey("komga-key-4"))
        assertNotNull(first.restore(renamed))
        assertEquals(config(), ServerSourceStore(kv).get(ID))
        assertEquals(ServerSecret.ApiKey("komga-key-3"), ServerSourceStore(kv).secret(ID))
        // A server removed elsewhere is never brought back, nor its key written again.
        val again = first.put(config(displayName = "Again"), ServerSecret.ApiKey("komga-key-5"))
        second.remove(ID)
        assertNull(first.restore(again))
        assertNull(ServerSourceStore(kv).get(ID))
        assertFalse("komga-key" in kv.values.getValue(ServerSourceStore.RECORD_KEY))
        // A change that added a server has nothing to go back to.
        assertNull(first.restore(first.put(config(instanceId = OTHER_ID))))
    }

    @Test
    fun aSecretThisVersionCannotReadIsPutBackAsStored() = runTest {
        val kv = MemoryKeyValueStore()
        val unknown = """{"type":"oauth","value":"refresh-token"}"""
        kv.putString(ServerSourceStore.RECORD_KEY, record(Json.encodeToString(config()), extra = """"secrets":{"$ID":$unknown}"""))
        val store = ServerSourceStore(kv)
        assertNull(store.secret(ID), "shown as needing a sign-in")
        val change = store.put(config(displayName = "Renamed"), ServerSecret.ApiKey("komga-key"))
        assertNotNull(store.restore(change))
        assertEquals(Json.parseToJsonElement(unknown), stored(kv).getValue("secrets").jsonObject.getValue(ID))
        // An edit without a secret keeps it too.
        store.update(ID) { it.copy(displayName = "Edited") }
        assertEquals(Json.parseToJsonElement(unknown), stored(kv).getValue("secrets").jsonObject.getValue(ID))
    }

    @Test
    fun aChangeCancelledOnceItsRecordIsWrittenIsStillPublished() = runTest {
        val kv = FlakyKeyValueStore()
        val store = ServerSourceStore(kv)
        val written = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        kv.afterPut = { key ->
            if (key == ServerSourceStore.RECORD_KEY && !written.isCompleted) {
                written.complete(Unit)
                resume.await()
            }
        }
        val job = launch { store.put(config()) }
        written.await()
        job.cancel()
        resume.complete(Unit)
        job.join()
        assertEquals(listOf(config()), store.servers.value, "what is on disk is what is shown")
        assertEquals(listOf(config()), ServerSourceStore(kv).load())
    }

    @Test
    fun aRecordANewerVersionWroteInAnotherShapeIsNeverTakenForABrokenOne() = runTest {
        val kv = MemoryKeyValueStore()
        // Fields this version reads as something else: decoding it as this version would fail.
        val newer = """{"version":2,"servers":{"$ID":{"kind":"komga"}},"secrets":[]}"""
        kv.putString(ServerSourceStore.RECORD_KEY, newer)
        val store = ServerSourceStore(kv)
        assertEquals(emptyList(), store.load())
        assertEquals(listOf(null to null), store.unreadable.value.shown())
        assertFailsWith<IllegalStateException> { store.put(config()) }
        assertEquals(newer, kv.values[ServerSourceStore.RECORD_KEY])
        assertNull(store.token(ID))
        // A version that is not a number is not this version either.
        kv.putString(ServerSourceStore.RECORD_KEY, """{"version":"1","servers":[]}""")
        assertFailsWith<IllegalStateException> { ServerSourceStore(kv).put(config()) }
        store.clearUnreadable()
        assertNull(kv.values[ServerSourceStore.RECORD_KEY])
    }

    @Test
    fun aTokenBelongsToTheSecretAndTheAccountItSignedInWith() = runTest {
        val kv = MemoryKeyValueStore()
        val store = ServerSourceStore(kv)
        store.put(config(authMode = ServerAuthMode.BASIC, username = "reader"), ServerSecret.Basic("reader", "pass-1"))
        assertTrue(store.setToken(ID, "token-1"))
        store.update(ID) { it.copy(displayName = "Edited", pinnedCertSha256 = "a".repeat(64)) }
        assertEquals("token-1", store.token(ID), "kept by an edit that changes neither")

        store.update(ID, ServerSecret.Basic("reader", "pass-2")) { it }
        assertNull(store.token(ID), "a new secret")
        assertTrue(store.setToken(ID, "token-2"))
        store.update(ID) { it.copy(username = "other") }
        assertNull(store.token(ID), "another account")
        assertEquals(ServerSecret.Basic("reader", "pass-2"), store.secret(ID))

        // A sign-in that ends after the server changed never stores its token.
        val signedIn = store.entries().single()
        store.update(ID, ServerSecret.Basic("other", "pass-3")) { it }
        assertFalse(store.setToken(signedIn, "late"))
        assertNull(store.token(ID))
        // Nor after it was removed and added again with the same id.
        val beforeRemoval = store.entries().single()
        store.remove(ID)
        store.put(config(authMode = ServerAuthMode.BASIC, username = "reader"), ServerSecret.Basic("reader", "pass-4"))
        assertFalse(store.setToken(beforeRemoval, "late"))
        assertFalse("late" in kv.values.getValue(ServerSourceStore.RECORD_KEY))
        // Forgetting a token needs no current revision.
        assertTrue(store.setToken(ID, "token-4"))
        assertTrue(store.setToken(beforeRemoval, null))
        assertNull(store.token(ID))
    }

    @Test
    fun aSecretIsNeverSentWhereItWasNotGivenFor() = runTest {
        val kv = MemoryKeyValueStore()
        val store = ServerSourceStore(kv)
        store.put(config(), ServerSecret.ApiKey("komga-key"))
        store.setToken(ID, "jwt-token")
        val moved = store.update(ID) { it.copy(baseUrl = "http://elsewhere.lan:25600") }!!
        assertNull(moved.secret)
        assertNull(store.secret(ID))
        assertNull(store.token(ID))
        assertFalse("komga-key" in kv.values.getValue(ServerSourceStore.RECORD_KEY))
        // Undoing the move puts the key back where it was given for.
        assertNotNull(store.restore(moved))
        assertEquals(ServerSecret.ApiKey("komga-key"), store.secret(ID))

        assertNull(store.update(ID) { it.copy(baseUrl = "http://komga.lan:25600/sub") }?.secret, "another base path")
        store.update(ID, ServerSecret.ApiKey("komga-key")) { it.copy(baseUrl = "http://komga.lan:25600") }
        // A server never changes its kind: that is another server, with another id.
        assertFailsWith<IllegalArgumentException> { store.update(ID) { it.copy(kind = ServerKind.KAVITA) } }
        assertFailsWith<IllegalArgumentException> { store.put(config(baseUrl = "http://komga.lan:25600").copy(kind = ServerKind.KAVITA)) }
        assertEquals(ServerSecret.ApiKey("komga-key"), store.secret(ID))
        assertNull(store.update(ID) { it.copy(authMode = ServerAuthMode.BASIC, username = "reader") }?.secret, "another sign-in")
        // With a new secret given for the new address, that one is stored.
        val given = store.put(config(baseUrl = "http://elsewhere.lan"), ServerSecret.ApiKey("new-key"))
        assertEquals(ServerSecret.ApiKey("new-key"), given.secret)
        assertEquals(ServerSecret.ApiKey("new-key"), ServerSourceStore(kv).secret(ID))
    }

    @Test
    fun aSecretNoEntryNamesIsNeverGivenToAServerAddedWithItsId() = runTest {
        val kv = FlakyKeyValueStore()
        kv.putString(
            ServerSourceStore.RECORD_KEY,
            record(extra = """"secrets":{"$ID":${secretJson("orphan-key")}},"tokens":{"$ID":"orphan-token"}"""),
        )
        val store = ServerSourceStore(kv)
        assertNull(store.put(config()).secret)
        assertNull(store.secret(ID))
        assertNull(store.token(ID))
        val written = kv.values.getValue(ServerSourceStore.RECORD_KEY)
        assertFalse("orphan-key" in written || "orphan-token" in written)
        // Even read without a change, a token no server names is never answered.
        kv.putString(ServerSourceStore.RECORD_KEY, record(extra = """"tokens":{"$OTHER_ID":"orphan-token"}"""))
        assertNull(ServerSourceStore(kv).token(OTHER_ID))
    }

    @Test
    fun aRepairKeepsTheSecretOnlyWhereTheBrokenEntryWasReached() = runTest {
        val kv = MemoryKeyValueStore()
        // Stored before addresses were normalised; the same address once they are.
        val keyed = """{"instanceId":"$BROKEN","kind":"opds","displayName":"Keyed","baseUrl":"HTTP://Kavita.LAN/","catalogPath":"/api/opds/real-key","authMode":"api_key"}"""
        val stale = config(instanceId = BROKEN, baseUrl = "http://kavita.lan")
        val secrets = """"secrets":{"$BROKEN":${secretJson("stored-secret")}}"""
        kv.putString(ServerSourceStore.RECORD_KEY, record(keyed, extra = secrets))
        // Saved as another kind: the key is not sent.
        assertNull(ServerSourceStore(kv).put(stale).secret)
        assertFalse("stored-secret" in kv.values.getValue(ServerSourceStore.RECORD_KEY))

        kv.putString(ServerSourceStore.RECORD_KEY, record(keyed, extra = secrets))
        val repaired = ServerSourceConfig(
            instanceId = BROKEN,
            kind = ServerKind.OPDS,
            displayName = "Keyed",
            baseUrl = "http://kavita.lan",
            catalogPath = "/api/opds/" + ServerUrlCredentials.PLACEHOLDER,
            authMode = ServerAuthMode.API_KEY,
        )
        assertEquals(ServerSecret.ApiKey("stored-secret"), ServerSourceStore(kv).put(repaired).secret)
        // An address this version cannot put in normal form is never taken for the same one.
        kv.putString(ServerSourceStore.RECORD_KEY, record(brokenEntry(BROKEN), extra = secrets))
        val idn = config(instanceId = BROKEN, baseUrl = "http://xn--bcher-kva.lan", authMode = ServerAuthMode.BASIC, username = "reader")
        assertNull(ServerSourceStore(kv).put(idn).secret)
        // Nor one without its scheme: how to reach it was never confirmed.
        val bare = """{"instanceId":"$BROKEN","kind":"opds","displayName":"Bare","baseUrl":"kavita.lan","catalogPath":"/api/opds/real-key","authMode":"api_key"}"""
        kv.putString(ServerSourceStore.RECORD_KEY, record(bare, extra = secrets))
        assertNull(ServerSourceStore(kv).put(repaired).secret)
    }

    @Test
    fun aSecretAQuarantinedEntryElsewhereMayOwnIsWithheldUntilASignIn() = runTest {
        val kv = MemoryKeyValueStore()
        // The same id stored twice: the copy that is served and one reached elsewhere, refused.
        val elsewhere = """{"instanceId":"$ID","kind":"komga","displayName":"Elsewhere","baseUrl":"http://other.lan","authMode":"api_key"}"""
        val stored = record(
            Json.encodeToString(config()),
            elsewhere,
            extra = """"revisions":{"$ID":"r1"},"secrets":{"$ID":${secretJson("whose-key")}},"tokens":{"$ID":"whose-token"}""",
        )
        kv.putString(ServerSourceStore.RECORD_KEY, stored)
        val store = ServerSourceStore(kv)
        assertEquals(listOf(ServerSourceStore.Entry(config(), null)), store.entries(), "needs a sign-in")
        assertNull(store.secret(ID))
        assertNull(store.token(ID))
        // A change without a new secret drops them, and an undo never puts them back.
        val edited = store.update(ID) { it.copy(displayName = "Edited") }!!
        assertNull(edited.secret)
        assertFalse("whose-" in kv.values.getValue(ServerSourceStore.RECORD_KEY))
        assertNotNull(store.restore(edited))
        assertNull(ServerSourceStore(kv).secret(ID))
        // One with a new secret stores that one.
        kv.putString(ServerSourceStore.RECORD_KEY, stored)
        assertEquals(ServerSecret.ApiKey("new-key"), ServerSourceStore(kv).put(config(), ServerSecret.ApiKey("new-key")).secret)
        assertEquals(ServerSecret.ApiKey("new-key"), ServerSourceStore(kv).secret(ID))
        // A copy reached the same way withholds nothing.
        val same = """{"instanceId":"$ID","kind":"komga","displayName":"Copy","baseUrl":"http://komga.lan:25600","authMode":"api_key"}"""
        kv.putString(ServerSourceStore.RECORD_KEY, record(Json.encodeToString(config()), same, extra = """"secrets":{"$ID":${secretJson("komga-key")}}"""))
        assertEquals(ServerSecret.ApiKey("komga-key"), ServerSourceStore(kv).secret(ID))
    }

    @Test
    fun onlyARecordThatNamesExactlyThisVersionIsDecodedAsOne() = runTest {
        val kv = MemoryKeyValueStore()
        listOf(
            """{"version":10000000000000001e-16,"servers":[],"added":"by another version"}""",
            """{"version":1.0,"servers":[]}""",
            """{"servers":[]}""",
        ).forEach { raw ->
            kv.putString(ServerSourceStore.RECORD_KEY, raw)
            assertFailsWith<IllegalStateException>(raw) { ServerSourceStore(kv).put(config()) }
            assertEquals(raw, kv.values[ServerSourceStore.RECORD_KEY])
        }
    }

    @Test
    fun aTokenIsNeverStoredForAServerReadWithoutARevision() = runTest {
        val kv = MemoryKeyValueStore()
        kv.putString(ServerSourceStore.RECORD_KEY, record(Json.encodeToString(config())))
        val store = ServerSourceStore(kv)
        val unrevised = store.entries().single()
        // Replaced elsewhere by another server with the same id, also without a revision.
        kv.putString(ServerSourceStore.RECORD_KEY, record(Json.encodeToString(config(baseUrl = "http://other.lan"))))
        assertFalse(store.setToken(unrevised, "late"))
        assertNull(store.token(ID))
        // Any write gives it one; a sign-in that read it after that stores its token.
        store.put(config(instanceId = OTHER_ID))
        assertTrue(store.setToken(store.entries().single { it.config.instanceId == ID }, "fresh"))
        assertEquals("fresh", store.token(ID))
    }

    @Test
    fun aWriteOutsideAnExclusiveChangeWaitsForItInMemory() = runTest {
        val kv = dev.shinsou.kmp.plugin.storage.InMemoryPluginKeyValueStore()
        val inside = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val change = launch {
            kv.exclusive {
                kv.putString("k", "change")
                inside.complete(Unit)
                resume.await()
                assertEquals("change", kv.getString("k"), "no write between the change's own")
            }
        }
        inside.await()
        // Not started by the change: it waits for the change to end.
        val other = launch { kv.putString("k", "other") }
        yield()
        resume.complete(Unit)
        change.join()
        other.join()
        assertEquals("other", kv.getString("k"))
    }

    @Test
    fun twoStoresChangingOneMemoryAtOnceNeverLoseAChange() = runTest {
        val kv = YieldingKeyValueStore(dev.shinsou.kmp.plugin.storage.InMemoryPluginKeyValueStore())
        val first = ServerSourceStore(kv)
        val second = ServerSourceStore(kv)
        val ids = (0 until 8).map(::uuid)
        ids.mapIndexed { index, id ->
            launch { (if (index % 2 == 0) first else second).put(config(instanceId = id, displayName = "Server $index")) }
        }.forEach { it.join() }
        assertEquals(ids.toSet(), ServerSourceStore(kv).load().map { it.instanceId }.toSet())
    }

    @Test
    fun aWithheldSecretStaysWithheldThroughAWriteThatLeavesItsConflict() = runTest {
        val kv = MemoryKeyValueStore()
        kv.putString(ServerSourceStore.RECORD_KEY, withheldRecord())
        val store = ServerSourceStore(kv)
        store.put(config(instanceId = OTHER_ID))
        // Neither as published by the write nor as read again.
        assertNull(store.secret(ID))
        assertNull(store.token(ID))
        assertNull(ServerSourceStore(kv).secret(ID))
        assertTrue(store.setToken(OTHER_ID, "other-token"))
        assertNull(store.secret(ID))
        assertNull(ServerSourceStore(kv).secret(ID))
    }

    @Test
    fun anUndoneEditPutsBackTheQuarantinedEntryItTookOut() = runTest {
        val kv = MemoryKeyValueStore()
        kv.putString(ServerSourceStore.RECORD_KEY, withheldRecord())
        assertEquals(listOf<String?>(ID), unreadableIds(kv))
        val edited = ServerSourceStore(kv).update(ID) { it.copy(displayName = "Edited") }!!
        assertEquals(emptyList(), unreadableIds(kv), "the edit took it out")
        assertNotNull(ServerSourceStore(kv).restore(edited))
        assertEquals(listOf<String?>(ID), unreadableIds(kv), "the undo put it back")
        assertEquals(config().displayName, ServerSourceStore(kv).get(ID)?.displayName)
        assertNull(ServerSourceStore(kv).secret(ID), "a secret that may be the entry's is still never served")

        // The same for a save over the stored server.
        kv.putString(ServerSourceStore.RECORD_KEY, withheldRecord())
        val saved = ServerSourceStore(kv).put(config(displayName = "Saved"))
        assertEquals(emptyList(), unreadableIds(kv))
        assertNotNull(ServerSourceStore(kv).restore(saved))
        assertEquals(listOf<String?>(ID), unreadableIds(kv))
        assertNull(ServerSourceStore(kv).secret(ID))
    }

    @Test
    fun anUndoneEditLeavesAClearedQuarantineCleared() = runTest {
        val kv = MemoryKeyValueStore()
        kv.putString(ServerSourceStore.RECORD_KEY, withheldRecord())
        val edited = ServerSourceStore(kv).update(ID) { it.copy(displayName = "Edited") }!!
        ServerSourceStore(kv).clearUnreadable()
        assertNotNull(ServerSourceStore(kv).restore(edited), "the edit itself is still undone")
        assertEquals(config().displayName, ServerSourceStore(kv).get(ID)?.displayName)
        assertEquals(emptyList(), unreadableIds(kv), "what the user cleared stays cleared")
    }

    @Test
    fun clearingTheEntryAWithheldSecretMayBelongToDropsIt() = runTest {
        val kv = MemoryKeyValueStore()
        kv.putString(ServerSourceStore.RECORD_KEY, withheldRecord())
        val store = ServerSourceStore(kv)
        store.clearUnreadable()
        assertNull(store.secret(ID))
        assertNull(store.token(ID))
        assertNull(ServerSourceStore(kv).secret(ID))
        assertFalse("whose-" in kv.values.getValue(ServerSourceStore.RECORD_KEY))
        // A server it no longer conflicts with keeps its own.
        assertEquals(listOf(ID), ServerSourceStore(kv).load().map { it.instanceId })
    }

    @Test
    fun pushingOutTheEntryAWithheldSecretMayBelongToDropsIt() = runTest {
        val kv = MemoryKeyValueStore()
        val others = (0 until ServerSourceStore.MAX_UNREADABLE).map { brokenEntry(uuid(100 + it)) }
        kv.putString(ServerSourceStore.RECORD_KEY, withheldRecord(unreadableAfter = others))
        val store = ServerSourceStore(kv)
        store.put(config(instanceId = OTHER_ID))
        assertEquals(ServerSourceStore.MAX_UNREADABLE, store.unreadable.value.size)
        assertFalse(ID in store.unreadable.value.map { it.instanceId })
        assertNull(store.secret(ID))
        assertNull(ServerSourceStore(kv).secret(ID))
        assertNull(ServerSourceStore(kv).token(ID))
        assertFalse("whose-" in kv.values.getValue(ServerSourceStore.RECORD_KEY))
    }

    @Test
    fun aRecordThatRepeatsItsVersionOrIsNoObjectIsNeverRewritten() = runTest {
        val kv = MemoryKeyValueStore()
        val empty = record()
        listOf(
            empty.replaceFirst("{\"version\":1,", "{\"version\":2,\"version\":1,"),
            empty.replaceFirst("{\"version\":1,", "{\"version\":1,\"version\":1,"),
            empty.replaceFirst("{\"version\":1,", "{\"version\":1,\"version\":2,\"version\":1,"),
            empty.dropLast(1) + ",\"version\":2}",
            // Another order, a field another version added, other spacing, another shape.
            empty.replace("\"servers\":[],\"revisions\":{}", "\"revisions\":{},\"servers\":[]"),
            empty.dropLast(1) + ",\"futureField\":1}",
            empty.replaceFirst(",", ", "),
            empty.replace("\"servers\":[]", "\"servers\":{}"),
            """{"version":1,"servers":[]}""",
            """[1]""",
            """"text"""",
        ).forEach { raw ->
            kv.putString(ServerSourceStore.RECORD_KEY, raw)
            assertFailsWith<IllegalStateException>(raw) { ServerSourceStore(kv).put(config()) }
            assertEquals(raw, kv.values[ServerSourceStore.RECORD_KEY])
        }
        // Text that is no JSON at all, anywhere in it, is kept whole in the quarantine, and the list starts again.
        listOf(
            "{not json",
            "not-json",
            empty.replace("\"unreadable\":[]", "\"unreadable\":[not-json]"),
            empty.replace("\"tokens\":{}", "\"tokens\":{\"$ID\":\"a\tb\"}"),
        ).forEach { raw ->
            kv.values.remove(ServerSourceStore.RECORD_KEY)
            kv.putString(ServerSourceStore.RECORD_KEY, raw)
            ServerSourceStore(kv).put(config())
            assertEquals(listOf<String?>(null), unreadableIds(kv), raw)
            assertEquals(listOf(raw), stored(kv)["unreadableRecords"]!!.jsonArray.map { it.jsonPrimitive.content })
        }
    }

    @Test
    fun aNameCutToItsLimitKeepsEveryCharacterWhole() {
        val name = "a".repeat(ServerSourceConfig.MAX_DISPLAY_NAME - 1) + "\uD83D\uDE00"
        assertEquals("a".repeat(ServerSourceConfig.MAX_DISPLAY_NAME - 1), name.takeWhole(ServerSourceConfig.MAX_DISPLAY_NAME))
        assertEquals(name, name.takeWhole(ServerSourceConfig.MAX_DISPLAY_NAME + 1))
        // Half a character is never stored: encoded, it would read back as another name.
        assertFailsWith<IllegalArgumentException> { config(displayName = "Komga \uD83D") }
        assertFailsWith<IllegalArgumentException> { config(displayName = "\uDE00 Komga") }
    }

    @Test
    fun aCutNeverKeepsHalfOfACharacterAnywhere() {
        assertEquals("", "\uD83D\uD83D".takeWhole(2))
        assertEquals("ab", "a\uDE00b".takeWhole(3))
        assertEquals("a\uD83D\uDE00", "a\uD83D\uDE00\uD83D".takeWhole(4))
        assertEquals("a", "a\uD83D\uDE00b".takeWhole(2), "the half the cut leaves goes")
        assertEquals("a\uD83D\uDE00", "a\uD83D\uDE00b".takeWhole(3))
    }

    @Test
    fun onlyTextThatIsJsonAllThroughIsJson() {
        val deep = StrictJson.MAX_DEPTH
        listOf(
            "{}", "[]", "0", "-1.5e+3", "\"a\\u00e9\"", " {\"a\":[true,false,null]} ", "[[],{},[1,{\"a\":[]}]]", "{\"a\":{},\"b\":[{}]}",
            "[".repeat(deep) + "]".repeat(deep), "{\"a\":".repeat(deep) + "1" + "}".repeat(deep),
        ).forEach { assertEquals(StrictJson.Verdict.JSON, StrictJson.check(it), it) }
        listOf(
            "", "not-json", "[not-json]", "{\"a\":1,}", "[1,]", "01", "1.", "-", "\"a\tb\"", "\"\\x\"", "{a:1}", "{} {}", "'a'", "[1}", "{\"a\"]",
            "{\"a\" 1}", "[1 2]", "[", "]", "{\"a\":1", "[".repeat(deep + 1) + "]".repeat(deep),
            // However deep, text that is no JSON is no JSON, and reading it never runs out of stack.
            "[".repeat(DEEPER) + "x" + "]".repeat(DEEPER),
        ).forEach { assertEquals(StrictJson.Verdict.NOT_JSON, StrictJson.check(it), it.take(40)) }
        listOf(
            "[".repeat(deep + 1) + "]".repeat(deep + 1),
            "[".repeat(DEEPER) + "]".repeat(DEEPER),
            "{\"a\":".repeat(DEEPER) + "null" + "}".repeat(DEEPER),
        ).forEach { assertEquals(StrictJson.Verdict.TOO_DEEP, StrictJson.check(it), it.take(40)) }
    }

    @Test
    fun aNewerRecordNestedDeeperThanThisVersionWritesIsNeverRewritten() = runTest {
        val kv = MemoryKeyValueStore()
        val raw = record().replaceFirst("{\"version\":1,", "{\"version\":2,\"future\":" + "[".repeat(DEEPER) + "]".repeat(DEEPER) + ",")
        kv.putString(ServerSourceStore.RECORD_KEY, raw)
        assertFailsWith<IllegalStateException> { ServerSourceStore(kv).put(config()) }
        assertEquals(raw, kv.values[ServerSourceStore.RECORD_KEY])
        assertTrue(ServerSourceStore(kv).unreadable.value.isEmpty())
    }

    @Test
    fun aSecretOrTokenHoldingHalfOfACharacterIsNeverStored() = runTest {
        val kv = MemoryKeyValueStore()
        val store = ServerSourceStore(kv)
        store.put(config(), ServerSecret.ApiKey("whole-key"))
        val before = kv.values.getValue(ServerSourceStore.RECORD_KEY)
        listOf("key\uD83D", "\uDE00key", "key\uDE00\uD83D").forEach { half ->
            assertFailsWith<IllegalArgumentException>(half) { store.put(config(), ServerSecret.ApiKey(half)) }
            assertFailsWith<IllegalArgumentException>(half) { store.setToken(ID, half) }
            assertEquals(before, kv.values[ServerSourceStore.RECORD_KEY])
        }
        assertEquals(ServerSecret.ApiKey("whole-key"), ServerSourceStore(kv).secret(ID))
        assertNull(ServerSourceStore(kv).token(ID))
        // A whole emoji is kept as it is.
        store.put(config(), ServerSecret.ApiKey("key\uD83D\uDE00"))
        assertEquals(ServerSecret.ApiKey("key\uD83D\uDE00"), ServerSourceStore(kv).secret(ID))
    }

    @Test
    fun whatAStoredRecordHoldsIsWrittenBackAsItIs() = runTest {
        val kv = MemoryKeyValueStore()
        val entry = """{"instanceId":"$OTHER_ID","n":1.5,"m":12}"""
        val newer = Json.encodeToString(config(instanceId = uuid(7))).dropLast(1) + ""","futureField":1""" + "}"
        kv.putString(
            ServerSourceStore.RECORD_KEY,
            record(
                Json.encodeToString(config()),
                newer,
                extra = """"secrets":{"$ID":{"type":"api_key","value":"k","n":7}},"unreadable":[$entry]""",
            ),
        )
        val store = ServerSourceStore(kv)
        assertNotNull(store.update(ID) { it.copy(displayName = "Edited") })
        store.put(config(instanceId = uuid(8)))
        val raw = kv.values.getValue(ServerSourceStore.RECORD_KEY)
        assertTrue(""""value":"k","n":7}""" in raw, "a secret is kept as stored")
        assertTrue(entry in raw, "a refused entry is kept as stored")
        // A server whose entry has a field this version would drop is refused, and kept whole.
        assertFalse(uuid(7) in store.load().map { it.instanceId })
        assertTrue(newer in raw)
        assertEquals(ServerSecret.ApiKey("k"), ServerSourceStore(kv).secret(ID))
    }

    @Test
    fun aRecordHoldingANumberThisVersionWouldPrintOtherwiseIsNeverRewritten() = runTest {
        val kv = MemoryKeyValueStore()
        listOf("100000000000000000000000000001", "1e400", "1E2").forEach { number ->
            val raw = record(Json.encodeToString(config()), extra = """"unreadable":[{"instanceId":"$OTHER_ID","n":$number}]""")
            kv.putString(ServerSourceStore.RECORD_KEY, raw)
            assertFailsWith<IllegalStateException>(number) { ServerSourceStore(kv).put(config(instanceId = uuid(8))) }
            assertEquals(raw, kv.values[ServerSourceStore.RECORD_KEY])
        }
    }

    @Test
    fun aSignInThatReadAServerBeforeItsConflictEndedStoresNoToken() = runTest {
        val kv = MemoryKeyValueStore()
        kv.putString(ServerSourceStore.RECORD_KEY, withheldRecord())
        val store = ServerSourceStore(kv)
        val before = store.entries().single()
        store.clearUnreadable()
        assertFalse(store.setToken(before, "late"))
        assertNull(store.token(ID))
        // One that read it after stores its own.
        assertTrue(store.setToken(store.entries().single(), "fresh"))
        assertEquals("fresh", store.token(ID))
    }

    /** [config] stored with a secret and token, beside a refused entry with its id reached elsewhere. */
    private fun withheldRecord(unreadableAfter: List<String> = emptyList()): String {
        val elsewhere = """{"instanceId":"$ID","kind":"komga","displayName":"Elsewhere","baseUrl":"http://other.lan","authMode":"api_key"}"""
        return record(
            Json.encodeToString(config()),
            extra = """"revisions":{"$ID":"r1"},"secrets":{"$ID":${secretJson("whose-key")}},"tokens":{"$ID":"whose-token"},""" +
                """"unreadable":[${(listOf(elsewhere) + unreadableAfter).joinToString(",")}]""",
        )
    }

    private suspend fun unreadableIds(kv: TransactionalKeyValueStore): List<String?> =
        ServerSourceStore(kv).also { it.load() }.unreadable.value.map { it.instanceId }

    private fun brokenEntry(instanceId: String): String =
        """{"instanceId":"$instanceId","kind":"komga","displayName":"Broken","baseUrl":"http://bücher.lan","authMode":"basic","username":"reader"}"""

    /** A record exactly as this version writes it: every field, in its order, compact. */
    private fun record(vararg servers: String, extra: String? = null): String {
        val fields = extra?.let { Json.parseToJsonElement("{$it}").jsonObject }.orEmpty()
        val list = servers.joinToString(",") { Json.parseToJsonElement(it).toString() }
        fun field(name: String, empty: String) = fields[name]?.toString() ?: empty
        return """{"version":1,"servers":[$list],"revisions":${field("revisions", "{}")},"secrets":${field("secrets", "{}")},""" +
            """"tokens":${field("tokens", "{}")},"unreadable":${field("unreadable", "[]")},"unreadableRecords":${field("unreadableRecords", "[]")}}"""
    }

    private fun secretJson(value: String): String = """{"type":"api_key","value":"$value"}"""

    private fun stored(kv: FlakyKeyValueStore): JsonObject = Json.parseToJsonElement(kv.values.getValue(ServerSourceStore.RECORD_KEY)).jsonObject

    private fun stored(kv: MemoryKeyValueStore): JsonObject = Json.parseToJsonElement(kv.values.getValue(ServerSourceStore.RECORD_KEY)).jsonObject

    @Test
    fun anAddressWithoutItsSchemeIsNeverMigratedToPlainHttp() = runTest {
        val kv = MemoryKeyValueStore()
        val bare = "66666666-6666-4666-8666-666666666666"
        kv.putString(
            ServerSourceStore.RECORD_KEY,
            record(
                """{"instanceId":"$bare","kind":"komga","displayName":"Bare","baseUrl":"nas.lan","authMode":"basic","username":"reader"}""",
                """{"instanceId":"$ID","kind":"komga","displayName":"Home Komga","baseUrl":"HTTPS://Komga.Example.org/","authMode":"api_key"}""",
            ),
        )
        val store = ServerSourceStore(kv)
        // A named scheme is kept as named; a bare name waits for the user, who confirms how to connect.
        assertEquals("https://komga.example.org", store.load().single().baseUrl)
        assertEquals(listOf(bare), store.unreadable.value.map { it.instanceId })
    }

    @Test
    fun brokenEntriesNeverTakeAPlaceFromTheServerLimit() = runTest {
        val kv = MemoryKeyValueStore()
        val valid = (0 until ServerSourceStore.MAX_SERVERS - 1).map { index ->
            """{"instanceId":"${uuid(index)}","kind":"komga","displayName":"Server $index","baseUrl":"http://komga.lan","authMode":"none"}"""
        }
        // No usable instance id: only clearing the quarantine forgets it.
        val nameless = """{"kind":"komga","displayName":"Nameless","baseUrl":"http://komga.lan","authMode":"none"}"""
        kv.putString(ServerSourceStore.RECORD_KEY, record(*(valid + nameless).toTypedArray()))
        val store = ServerSourceStore(kv)
        assertEquals(ServerSourceStore.MAX_SERVERS - 1, store.load().size)
        store.put(config(instanceId = uuid(999)))
        assertEquals(ServerSourceStore.MAX_SERVERS, store.load().size)
        assertEquals(listOf(null to "Nameless"), store.unreadable.value.shown())
        assertFailsWith<IllegalArgumentException> { store.put(config(instanceId = uuid(1_000))) }

        // A record already past the limit: the extra ones wait in the quarantine.
        val over = MemoryKeyValueStore()
        val many = (0..ServerSourceStore.MAX_SERVERS).map { index ->
            """{"instanceId":"${uuid(index)}","kind":"komga","displayName":"Server $index","baseUrl":"http://komga.lan","authMode":"none"}"""
        }
        over.putString(ServerSourceStore.RECORD_KEY, record(*many.toTypedArray()))
        val overStore = ServerSourceStore(over)
        assertEquals(ServerSourceStore.MAX_SERVERS, overStore.load().size)
        assertEquals(listOf(uuid(ServerSourceStore.MAX_SERVERS)), overStore.unreadable.value.map { it.instanceId })
    }

    @Test
    fun oneCloseThatFailsNeverLeavesTheRestOpen() {
        val closed = mutableListOf<Int>()
        val error = assertFailsWith<IllegalStateException> {
            closeAll(
                listOf(
                    { closed += 1; error("first") },
                    { closed += 2 },
                    { closed += 3; throw IllegalArgumentException("third") },
                    { closed += 4 },
                ),
            )
        }
        assertEquals(listOf(1, 2, 3, 4), closed)
        assertEquals("first", error.message)
        assertEquals(listOf("third"), error.suppressedExceptions.map { it.message })
    }

    private companion object {
        /** Deeper than any recursive reader's stack would reach. */
        const val DEEPER = 100_000
    }

    private fun uuid(index: Int): String = "00000000-0000-4000-8000-" + index.toString().padStart(12, '0')
}

private fun config(
    instanceId: String = ID,
    displayName: String = "Home Komga",
    baseUrl: String = "http://komga.lan:25600",
    authMode: ServerAuthMode = ServerAuthMode.API_KEY,
    username: String? = null,
    pinnedCertSha256: String? = null,
) = ServerSourceConfig(
    instanceId = instanceId,
    kind = ServerKind.KOMGA,
    displayName = displayName,
    baseUrl = baseUrl,
    authMode = authMode,
    username = username,
    pinnedCertSha256 = pinnedCertSha256,
)

/** [ServerSourceStore.setToken] for the server as last read, or for one that is not stored. */
private suspend fun ServerSourceStore.setToken(instanceId: String, token: String?): Boolean = setToken(
    entries().firstOrNull { it.config.instanceId == instanceId } ?: ServerSourceStore.Entry(config(instanceId = instanceId), null),
    token,
)

private class FlakyKeyValueStore : TransactionalKeyValueStore {
    val values = mutableMapOf<String, String>()
    var failPut: (String) -> Boolean = { false }
    var failGet = false
    /** Stored, but [getString] answers null as a store does for a value that fails to decrypt. */
    val undecryptable = mutableSetOf<String>()
    var exclusiveCalls = 0
    private var inside = false
    val writesOutsideExclusive = mutableListOf<String>()
    override suspend fun getString(key: String): String? {
        check(!failGet) { "read failed" }
        return values[key]?.takeUnless { key in undecryptable }
    }
    override suspend fun putString(key: String, value: String) {
        if (!inside) writesOutsideExclusive += key
        check(!failPut(key)) { "write failed" }
        values[key] = value
        undecryptable -= key
        afterPut(key)
    }
    /** Runs after a value is stored, as a slow disk would before the write returns. */
    var afterPut: suspend (String) -> Unit = {}
    override suspend fun remove(key: String) {
        if (!inside) writesOutsideExclusive += key
        values.remove(key)
        undecryptable -= key
    }
    override suspend fun contains(key: String): Boolean = key in values
    override suspend fun <T> exclusive(block: suspend () -> T): T {
        check(!inside) { "exclusive is not nested" }
        exclusiveCalls++
        inside = true
        try {
            return block()
        } finally {
            inside = false
        }
    }
}

/** [inner], suspending around every read and write, so changes running at once interleave. */
private class YieldingKeyValueStore(private val inner: TransactionalKeyValueStore) : TransactionalKeyValueStore {
    override suspend fun getString(key: String): String? = inner.getString(key).also { yield() }
    override suspend fun putString(key: String, value: String) {
        yield()
        inner.putString(key, value)
    }
    override suspend fun remove(key: String) = inner.remove(key)
    override suspend fun contains(key: String): Boolean = inner.contains(key)
    override suspend fun <T> exclusive(block: suspend () -> T): T = inner.exclusive(block)
}

private class MemoryKeyValueStore : TransactionalKeyValueStore {
    val values = mutableMapOf<String, String>()
    override suspend fun getString(key: String): String? = values[key]
    override suspend fun putString(key: String, value: String) { values[key] = value }
    override suspend fun remove(key: String) { values.remove(key) }
    override suspend fun contains(key: String): Boolean = key in values
    override suspend fun <T> exclusive(block: suspend () -> T): T = block()
}

private fun String.encodeURLParameterForTest(): String = encodeURLParameter()

/** What the list shows of each unreadable entry. */
private fun List<ServerSourceStore.UnreadableServer>.shown(): List<Pair<String?, String?>> = map { it.instanceId to it.displayName }
