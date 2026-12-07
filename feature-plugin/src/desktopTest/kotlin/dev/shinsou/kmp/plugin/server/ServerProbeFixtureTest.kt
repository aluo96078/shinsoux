package dev.shinsou.kmp.plugin.server

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * "Test connection" replayed against the P0 fixtures (fixtures/server-source, recorded from real
 * Komga 1.30.2, Kavita 0.9.1.4, Suwayomi v2.4, Codex 2.8.1 and Stump with record_fixtures.py).
 */
class ServerProbeFixtureTest {
    private val requests = mutableListOf<HttpRequestData>()
    private val engine = replayEngine()
    private val probe = ServerProbe(resolver = { listOf("192.168.1.10") }, clientFactory = { _, _ -> HttpClient(engine) { followRedirects = false } })

    @Test
    fun onlyADocumentWhoseRootIsAFeedIsOne() {
        val atom = "http://www.w3.org/2005/Atom"
        listOf(
            """<feed xmlns="$atom"><title>x</title></feed>""",
            """<?xml version="1.0"?><!-- served by Stump --><!DOCTYPE feed><feed xmlns:dc="urn:dc" xmlns='$atom'/>""",
            """<atom:feed xmlns:atom="$atom"><atom:title>x</atom:title></atom:feed>""",
            // A `>` inside a quoted value ends no tag.
            """<feed title="a > b" xmlns="$atom"/>""",
            // A value's character references read as XML reads them.
            """<feed xmlns="&#104;ttp://www.w3.org/2005/&#x41;tom" title="a &amp; b&#9;&#x1F600;"/>""",
            // Leading zeros are XML too, however many.
            """<feed xmlns="$atom" title="&#0000065;&#x00000041;&#x00000010FFFF;"/>""",
            """{"metadata":{"title":"x"},"navigation":[]}""",
        ).forEach { body -> assertTrue(ServerProbe.isOpdsDocument(body.encodeToByteArray()), body) }
        // A feed in UTF-16 (with a byte order mark, or without one in either byte order) is still a feed.
        val utf16 = """<?xml version="1.0" encoding="UTF-16"?><feed xmlns="$atom"><title>x</title></feed>"""
        assertTrue(ServerProbe.isOpdsDocument(byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + utf16.toByteArray(Charsets.UTF_16BE)))
        assertTrue(ServerProbe.isOpdsDocument(utf16.toByteArray(Charsets.UTF_16LE)))
        assertTrue(ServerProbe.isOpdsDocument(utf16.toByteArray(Charsets.UTF_16BE)))
        // An OPDS 2 feed that starts with a UTF-8 byte order mark is still one.
        assertTrue(ServerProbe.isOpdsDocument(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + """{"metadata":{"title":"x"},"navigation":[]}""".encodeToByteArray()))
        listOf(
            // A page quoting a feed, in a comment or as text, is no feed.
            """<html><!-- <feed xmlns="$atom"> --><body>Sign in</body></html>""",
            """<!DOCTYPE html><html><pre>&lt;feed&gt;</pre><feed xmlns="$atom"/></html>""",
            // The Atom namespace declared for another prefix than the root's.
            """<feed xmlns:atom="$atom"><title>x</title></feed>""",
            """<feeds xmlns="$atom"/>""",
            // Another attribute's value that reads like the declaration is no declaration.
            """<feed xmlns="urn:other" data-x=' xmlns="$atom"'/>""",
            """<feed xmlns="urn:other" xmlns="$atom"/>""",
            // Attributes need space between them.
            """<feed xmlns:dc="urn:dc"xmlns="$atom"/>""",
            "<feed xmlns=\"$atom\"",
            // A `<` is not allowed in a value, nor an unknown or malformed reference.
            """<feed title="a < b" xmlns="$atom"/>""",
            """<feed xmlns="$atom" title="&nbsp;"/>""",
            """<feed xmlns="$atom" title="a & b"/>""",
            """<feed xmlns="$atom" title="&#0;"/>""",
            """<feed xmlns="$atom" title="&#xD800;"/>""",
            // Nor any other character XML does not allow, nor a reference with a sign.
            """<feed xmlns="$atom" title="&#1;"/>""",
            """<feed xmlns="$atom" title="&#xFFFE;"/>""",
            """<feed xmlns="$atom" title="&#x+41;"/>""",
            // Past U+10FFFF with its zeros taken away, or too many digits to be a character at all.
            """<feed xmlns="$atom" title="&#x00110000;"/>""",
            """<feed xmlns="$atom" title="&#99999999999;"/>""",
            """{"metadata":"x","navigation":[]}""",
            """{"metadata":{},"navigation":"x"}""",
        ).forEach { body -> assertFalse(ServerProbe.isOpdsDocument(body.encodeToByteArray()), body) }
    }

    @Test
    fun aVersionThatEchoesTheKeyOrIsNoVersionIsNeverShown() = runBlocking {
        val key = "komga-key-0123456789"
        var version = "1.30.2"
        val echoing = MockEngine { request ->
            when (request.url.encodedPath) {
                "/api/v1/claim" -> respond("""{"isClaimed":true}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                "/api/v1/libraries" -> (if (request.headers["X-API-Key"] != null || request.headers[HttpHeaders.Authorization] != null) respond("[]", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json")) else respond("", HttpStatusCode.Unauthorized))
                "/actuator/info" -> respond("""{"build":{"version":"$version"}}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        val echoProbe = ServerProbe(resolver = { listOf("192.168.1.10") }, clientFactory = { _, _ -> HttpClient(echoing) { followRedirects = false } })
        suspend fun shown() = assertIs<ServerProbeResult.Ready>(
            echoProbe.probe(ServerProbeRequest("http://komga.fixture.lan", ServerKind.KOMGA, ServerSecret.ApiKey(key))),
        ).serverVersion
        assertEquals("1.30.2", shown())
        version = "1.30.2-$key"
        assertNull(shown(), "a version holding the key")
        version = "<b>1.30</b>"
        assertNull(shown(), "not a version number")
        version = "1." + "9".repeat(64)
        assertNull(shown(), "too long")
        assertEquals("v2.1.1867", ServerProbe.shownVersion(" v2.1.1867 ", null))
        assertEquals("0.9.1.4-beta+build.7", ServerProbe.shownVersion("0.9.1.4-beta+build.7", ServerSecret.ApiKey(key)))
        // A password too short for the redactor to look for in text is still never shown in a version.
        assertNull(ServerProbe.shownVersion("1.30.2-ab7", ServerSecret.Basic("reader", "ab7")))
        assertNull(ServerProbe.shownVersion("2.0-a+b", ServerSecret.Basic("reader", "a b")), "a form's `+` for a space")
        assertEquals("1.30.2", ServerProbe.shownVersion("1.30.2", ServerSecret.Basic("reader", "ab7")))
        // The Basic credential as it went on the wire ("reader:pass-word1" in Base64 ends in `=`; a version drops it).
        val sent = kotlin.io.encoding.Base64.encode("reader:pass-word1".encodeToByteArray())
        assertTrue(sent.endsWith("="))
        assertNull(ServerProbe.shownVersion("1.0-${sent.trimEnd('=')}", ServerSecret.Basic("reader", "pass-word1")))
    }

    @Test
    fun underAppTransportSecurityAQualifiedNameOverHttpIsRefusedWithItsOwnReason() = runBlocking {
        val ats = ServerProbe(
            resolver = { listOf("192.168.1.10") },
            clientFactory = { _, _ -> HttpClient(engine) { followRedirects = false } },
            appTransportSecurity = true,
        )
        val refused = assertIs<ServerProbeResult.Failed>(ats.probe(ServerProbeRequest("http://komga.fixture.lan")))
        assertEquals(ServerProbeResult.Failed.Reason.PLAIN_HTTP_BLOCKED_ON_DEVICE, refused.reason)
        assertTrue(requests.isEmpty(), "refused before any request")
        // Typed without a scheme it is HTTP too, and refused the same way.
        assertEquals(ServerProbeResult.Failed.Reason.PLAIN_HTTP_BLOCKED_ON_DEVICE, assertIs<ServerProbeResult.Failed>(ats.probe(ServerProbeRequest("komga.fixture.lan"))).reason)
        // Not on a platform without it.
        assertEquals(ServerProbeResult.NeedsCredentials(ServerKind.KOMGA, null), probe.probe(ServerProbeRequest("http://komga.fixture.lan")))
    }

    @Test
    fun komgaIsDetectedAndSignsInWithAnApiKey() = runBlocking {
        assertEquals(ServerProbeResult.NeedsCredentials(ServerKind.KOMGA, null), probe.probe(ServerProbeRequest("http://komga.fixture.lan")))
        requests.forEach { assertNull(it.headers["X-API-Key"], "detection sends no credentials") }
        val ready = assertIs<ServerProbeResult.Ready>(
            probe.probe(ServerProbeRequest("komga.fixture.lan", secret = ServerSecret.ApiKey("komga-key-0123"))),
        )
        assertEquals(ServerKind.KOMGA, ready.kind)
        assertEquals("1.30.2", ready.serverVersion)
        assertEquals("http://komga.fixture.lan", ready.baseUrl)
        assertTrue(ready.insecure)
        assertFalse(ready.cleartextPassword, "an API key is not a password")
        assertEquals("komga-key-0123", requests.last().headers["X-API-Key"])
    }

    @Test
    fun kavitaIsDetectedAndItsKeyTravelsOnlyInTheQuery() = runBlocking {
        assertEquals(ServerProbeResult.NeedsCredentials(ServerKind.KAVITA, null), probe.probe(ServerProbeRequest("http://kavita.fixture.lan")))
        val ready = assertIs<ServerProbeResult.Ready>(
            probe.probe(ServerProbeRequest("http://kavita.fixture.lan", ServerKind.KAVITA, ServerSecret.ApiKey("kavita-key-0123"))),
        )
        assertEquals("0.9.1.4", ready.serverVersion)
        val exchange = requests.last()
        assertEquals("kavita-key-0123", exchange.url.parameters["apiKey"])
        assertNull(exchange.headers[HttpHeaders.Authorization])
    }

    @Test
    fun suwayomiIsDetectedFromA404Challenge() = runBlocking {
        assertEquals(ServerProbeResult.NeedsCredentials(ServerKind.SUWAYOMI, null), probe.probe(ServerProbeRequest("http://suwayomi.fixture.lan")))
        val ready = assertIs<ServerProbeResult.Ready>(
            probe.probe(ServerProbeRequest("http://suwayomi.fixture.lan", secret = ServerSecret.Basic("fixture", "fixture-pass"), allowCleartextPassword = true)),
        )
        assertEquals(ServerKind.SUWAYOMI, ready.kind)
        assertEquals("v2.4.2373", ready.serverVersion)
        assertTrue(ready.cleartextPassword, "Basic over plain HTTP is flagged")
    }

    @Test
    fun aChosenSuwayomiBehindAProxyIsConfirmedBySigningIn() = runBlocking {
        var named = "Suwayomi-Server"
        var anonymousStatus = HttpStatusCode.Unauthorized
        var signedInQueries = 0
        val proxied = MockEngine { request ->
            val signedIn = request.headers[HttpHeaders.Authorization] != null
            if (signedIn && request.url.encodedPath == "/api/graphql") signedInQueries++
            when {
                request.url.encodedPath != "/api/graphql" -> respond("", HttpStatusCode.NotFound)
                // The proxy answers for it: a plain 401, its own Server header, its own scheme offered first.
                !signedIn -> respond(
                    "",
                    anonymousStatus,
                    headersOf(HttpHeaders.WWWAuthenticate to listOf("Bearer realm=\"sso\"", "Basic realm=\"proxy\""), HttpHeaders.Server to listOf("nginx")),
                )
                else -> respond("""{"data":{"aboutServer":{"name":"$named","version":"v2.1.1867"}}}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
            }
        }
        val proxyProbe = ServerProbe(resolver = { listOf("192.168.1.10") }, clientFactory = { _, _ -> HttpClient(proxied) { followRedirects = false } })
        val request = ServerProbeRequest("http://books.fixture.lan", ServerKind.SUWAYOMI, ServerSecret.Basic("fixture", "fixture-pass"), allowCleartextPassword = true)
        val ready = assertIs<ServerProbeResult.Ready>(proxyProbe.probe(request))
        assertEquals(ServerKind.SUWAYOMI, ready.kind)
        assertEquals("v2.1.1867", ready.serverVersion)
        assertEquals(1, signedInQueries, "one answer confirms the name and gives the version")
        assertEquals(
            ServerProbeResult.NeedsCredentials(ServerKind.SUWAYOMI, null),
            proxyProbe.probe(ServerProbeRequest("http://books.fixture.lan", ServerKind.SUWAYOMI)),
        )
        // A Basic header on a status that asks for nothing is no challenge.
        anonymousStatus = HttpStatusCode.Forbidden
        assertTrue(proxyProbe.probe(ServerProbeRequest("http://books.fixture.lan", ServerKind.SUWAYOMI)) !is ServerProbeResult.NeedsCredentials)
        anonymousStatus = HttpStatusCode.Unauthorized
        // Signed in, it must still name itself Suwayomi.
        named = "Something-Else"
        assertTrue(runCatching { proxyProbe.probe(request) }.getOrNull() !is ServerProbeResult.Ready)
    }

    @Test
    fun aProtocolProbeSentElsewhereDoesNotStopTheOthers() = runBlocking {
        val feed = """<feed xmlns="http://www.w3.org/2005/Atom"><title>Library</title></feed>"""
        var graphqlAsked = 0
        val proxied = MockEngine { request ->
            when {
                // The proxy sends the unrelated GraphQL probe (wherever it is asked) to an outside sign-in page.
                request.url.encodedPath.endsWith("/api/graphql") -> {
                    graphqlAsked++
                    respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "https://sso.example.net/login?token=Handoff0123456789"))
                }
                request.url.encodedPath == "/opds" -> respond(feed, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/atom+xml"))
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        val proxyProbe = ServerProbe(resolver = { listOf("192.168.1.10") }, clientFactory = { _, _ -> HttpClient(proxied) { followRedirects = false } })
        val ready = assertIs<ServerProbeResult.Ready>(proxyProbe.probe(ServerProbeRequest("http://books.fixture.lan/opds")))
        assertEquals(ServerKind.OPDS, ready.kind)
        assertEquals(1, graphqlAsked, "the GraphQL probe was asked, and refused, before the feed was tried")
        // With nothing else answering, the refusal is what is reported.
        val blocked = assertIs<ServerProbeResult.Failed>(proxyProbe.probe(ServerProbeRequest("http://books.fixture.lan/")))
        assertEquals(ServerProbeResult.Failed.Reason.POLICY, blocked.reason)
    }

    @Test
    fun kavitaIsDetectedWhateverOrderItsChallengesComeIn() = runBlocking {
        val proxied = MockEngine { request ->
            when (request.url.encodedPath) {
                "/api/health" -> respond("Ok", HttpStatusCode.OK)
                // A proxy offers its own Basic sign-in before Kavita's Bearer.
                "/api/Library/libraries" -> respond("", HttpStatusCode.Unauthorized, headersOf(HttpHeaders.WWWAuthenticate, listOf("Basic realm=\"proxy\"", "Bearer")))
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        val proxyProbe = ServerProbe(resolver = { listOf("192.168.1.10") }, clientFactory = { _, _ -> HttpClient(proxied) { followRedirects = false } })
        assertEquals(ServerProbeResult.NeedsCredentials(ServerKind.KAVITA, null), proxyProbe.probe(ServerProbeRequest("http://books.fixture.lan", ServerKind.KAVITA)))
    }

    @Test
    fun aBasicUsernameWithAColonIsNeverSent(): Unit = runBlocking {
        var asked = 0
        val counting = MockEngine { asked += 1; respond("", HttpStatusCode.NotFound) }
        val probe = ServerProbe(resolver = { listOf("192.168.1.10") }, clientFactory = { _, _ -> HttpClient(counting) { followRedirects = false } })
        val refused = assertIs<ServerProbeResult.Failed>(
            probe.probe(ServerProbeRequest("https://books.fixture.lan", ServerKind.KOMGA, ServerSecret.Basic("alice:dev", "secret-pass"))),
        )
        assertEquals(ServerProbeResult.Failed.Reason.POLICY, refused.reason)
        assertEquals(ServerProbeResult.Failed.Policy.USERNAME_COLON, refused.policy)
        assertEquals(0, asked, "nothing is sent for it")
        assertFailsWith<IllegalArgumentException> { standardAuthenticator(ServerSecret.Basic("alice:dev", "secret-pass")) }
    }

    @Test
    fun aKavitaThatStatesNoVersionIsRefusedLikeAnOldOne(): Unit = runBlocking {
        val unstated = MockEngine { request ->
            val keyed = request.url.parameters["apiKey"] != null || request.headers[HttpHeaders.Authorization] != null
            when (request.url.encodedPath) {
                "/api/health" -> respond("Ok", HttpStatusCode.OK)
                "/api/Library/libraries" -> if (keyed) {
                    respond("[]", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                } else {
                    respond("", HttpStatusCode.Unauthorized, headersOf(HttpHeaders.WWWAuthenticate, "Bearer"))
                }
                "/api/Plugin/authenticate" -> respond(
                    """{"username":"fixture","token":"jwt-token-0123456789"}""",
                    HttpStatusCode.OK,
                    headersOf(HttpHeaders.ContentType, "application/json"),
                )
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        val probe = ServerProbe(resolver = { listOf("192.168.1.10") }, clientFactory = { _, _ -> HttpClient(unstated) { followRedirects = false } })
        val refused = assertIs<ServerProbeResult.Failed>(
            probe.probe(ServerProbeRequest("http://books.fixture.lan", ServerKind.KAVITA, ServerSecret.ApiKey("kavita-key-0123"))),
        )
        assertEquals(ServerProbeResult.Failed.Reason.UNSUPPORTED_VERSION, refused.reason)
        assertEquals("?", refused.serverVersion)
    }

    @Test
    fun anOldKavitaIsRefusedWithItsVersionsApart(): Unit = runBlocking {
        val old = MockEngine { request ->
            val keyed = request.url.parameters["apiKey"] != null || request.headers[HttpHeaders.Authorization] != null
            when (request.url.encodedPath) {
                "/api/health" -> respond("Ok", HttpStatusCode.OK)
                "/api/Library/libraries" -> if (keyed) {
                    respond("[]", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                } else {
                    respond("", HttpStatusCode.Unauthorized, headersOf(HttpHeaders.WWWAuthenticate, "Bearer"))
                }
                "/api/Plugin/authenticate" -> respond(
                    """{"username":"fixture","token":"jwt-token-0123456789","kavitaVersion":"0.8.6.2"}""",
                    HttpStatusCode.OK,
                    headersOf(HttpHeaders.ContentType, "application/json"),
                )
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        val probe = ServerProbe(resolver = { listOf("192.168.1.10") }, clientFactory = { _, _ -> HttpClient(old) { followRedirects = false } })
        val refused = assertIs<ServerProbeResult.Failed>(
            probe.probe(ServerProbeRequest("http://books.fixture.lan", ServerKind.KAVITA, ServerSecret.ApiKey("kavita-key-0123"))),
        )
        assertEquals(ServerProbeResult.Failed.Reason.UNSUPPORTED_VERSION, refused.reason)
        // Each version its own argument of the localized sentence, no English around them.
        assertEquals("0.8.6.2", refused.serverVersion)
        assertEquals(ServerProbe.MIN_KAVITA, refused.minimumVersion)
    }

    @Test
    fun aMalformedBearerChallengeIsNoKavita(): Unit = runBlocking {
        val malformed = MockEngine { request ->
            when (request.url.encodedPath) {
                "/api/health" -> respond("Ok", HttpStatusCode.OK)
                "/api/Library/libraries" -> respond("", HttpStatusCode.Unauthorized, headersOf(HttpHeaders.WWWAuthenticate, "Bearer ="))
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        val probe = ServerProbe(resolver = { listOf("192.168.1.10") }, clientFactory = { _, _ -> HttpClient(malformed) { followRedirects = false } })
        assertIs<ServerProbeResult.Failed>(probe.probe(ServerProbeRequest("http://books.fixture.lan", ServerKind.KAVITA)))
    }

    @Test
    fun anAddressRepeatingThePasswordIsNeverStored() = runBlocking {
        var asked = 0
        val guarded = MockEngine { request ->
            asked++
            if (request.url.encodedPath == "/opds") {
                respond("", HttpStatusCode.Unauthorized, headersOf(HttpHeaders.WWWAuthenticate, "Basic realm=\"opds\""))
            } else {
                respond("", HttpStatusCode.NotFound)
            }
        }
        val opdsProbe = ServerProbe(resolver = { listOf("192.168.1.10") }, clientFactory = { _, _ -> HttpClient(guarded) { followRedirects = false } })
        val request = ServerProbeRequest(
            "http://books.fixture.lan/opds?user=reader&password=pass-word1234",
            ServerKind.OPDS,
            ServerSecret.Basic("reader", "pass-word1234"),
            allowCleartextPassword = true,
        )
        val refused = assertIs<ServerProbeResult.Failed>(opdsProbe.probe(request))
        assertEquals(ServerProbeResult.Failed.Reason.INVALID_ADDRESS, refused.reason)
        assertEquals(0, asked, "refused before anything is sent: the password never reaches a request line")
        // Also where a key field holds it: split out as a key, it would be put back on the wire.
        val inKeyField = request.copy(address = "http://books.fixture.lan/opds?apikey=pass-word1234")
        assertEquals(ServerProbeResult.Failed.Reason.INVALID_ADDRESS, assertIs<ServerProbeResult.Failed>(opdsProbe.probe(inKeyField)).reason)
        assertEquals(0, asked)
        // Nor in the host name, which name resolution would see first.
        val inHost = request.copy(address = "http://pass-word1234.fixture.lan/opds")
        assertEquals(ServerProbeResult.Failed.Reason.INVALID_ADDRESS, assertIs<ServerProbeResult.Failed>(opdsProbe.probe(inHost)).reason)
        assertEquals(0, asked)
        // Any case, a short one as a whole label, and an API key too.
        val mixedCase = request.copy(address = "http://books.fixture.lan/opds", secret = ServerSecret.Basic("reader", "PassWord1234"))
        assertEquals(ServerProbeResult.Failed.Reason.INVALID_ADDRESS, assertIs<ServerProbeResult.Failed>(opdsProbe.probe(mixedCase.copy(address = "http://password1234.fixture.lan/opds"))).reason)
        assertEquals(ServerProbeResult.Failed.Reason.INVALID_ADDRESS, assertIs<ServerProbeResult.Failed>(opdsProbe.probe(request.copy(address = "http://abc.fixture.lan/opds", secret = ServerSecret.Basic("reader", "abc")))).reason)
        assertEquals(ServerProbeResult.Failed.Reason.INVALID_ADDRESS, assertIs<ServerProbeResult.Failed>(opdsProbe.probe(ServerProbeRequest("http://kavitakey12345.fixture.lan", ServerKind.KOMGA, ServerSecret.ApiKey("KavitaKey12345")))).reason)
        assertEquals(0, asked)
        // A host written with escapes is refused: a transport would look up its decoded name.
        assertEquals(ServerProbeResult.Failed.Reason.INVALID_ADDRESS, assertIs<ServerProbeResult.Failed>(opdsProbe.probe(ServerProbeRequest("http://%70ass-word1234.fixture.lan", ServerKind.KOMGA))).reason)
        assertEquals(0, asked)
        // Kavita reporting a `v`-prefixed or suffixed version is judged by its numbers.
        assertTrue(ServerProbe.isSupportedKavita("v1.0.0"))
        assertTrue(ServerProbe.isSupportedKavita("0.9.1.4-beta"))
        assertFalse(ServerProbe.isSupportedKavita("v0.8.9"))
        // A core that is not all numbers cannot be told new enough.
        assertFalse(ServerProbe.isSupportedKavita("v0.9.unknown"))
        assertFalse(ServerProbe.isSupportedKavita("9.x"))
        assertFalse(ServerProbe.isSupportedKavita("1.99999999999"), "a part too large to read")
        assertFalse(ServerProbe.isSupportedKavita(""))
        assertTrue(ServerProbe.isSupportedKavita("v1.0.0-beta+build.7"))
        assertTrue(ServerProbe.isSupportedKavita("1"))
    }

    @Test
    fun aCertificateRefusedAsTheSignInIsCheckedCanBeConfirmed() = runBlocking {
        val rotated = ServerCertificate("ef".repeat(32), "CN=komga", "CN=komga", null, null)
        val probe = ServerProbe(resolver = { listOf("192.168.1.10") }, clientFactory = { _, trust ->
            HttpClient(MockEngine { request ->
                when (request.url.encodedPath) {
                    "/api/v1/claim" -> respond("""{"isClaimed":true}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                    // The certificate rotates between detection and the signed-in check.
                    "/api/v1/libraries" -> {
                        trust.recordRejected(rotated)
                        error("certificate refused")
                    }
                    else -> respond("", HttpStatusCode.NotFound)
                }
            }) { followRedirects = false }
        })
        val outcome = probe.probe(ServerProbeRequest("https://komga.example.org", ServerKind.KOMGA, ServerSecret.ApiKey("komga-key-0123")))
        assertEquals(ServerProbeResult.UntrustedCertificate(rotated), outcome)
    }

    @Test
    fun aStartFeedThatOpensWithAnyKeyIsNeverAddedWithOne() = runBlocking {
        val feed = """<feed xmlns="http://www.w3.org/2005/Atom"><title>Library</title></feed>"""
        val open = MockEngine { request ->
            if (request.url.encodedPath.startsWith("/api/opds/")) respond(feed, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/atom+xml"))
            else respond("", HttpStatusCode.NotFound)
        }
        val probe = ServerProbe(resolver = { listOf("192.168.1.10") }, clientFactory = { _, _ -> HttpClient(open) { followRedirects = false } })
        val outcome = assertIs<ServerProbeResult.Failed>(probe.probe(ServerProbeRequest("http://kavita.fixture.lan/api/opds/MistypedKey123456")))
        assertEquals(ServerProbeResult.Failed.Reason.POLICY, outcome.reason)
        // Nor one that answers an unknown key with a login page: that shows no check either.
        val loginPage = MockEngine { request ->
            val key = request.url.encodedPath.removePrefix("/api/opds/")
            when {
                !request.url.encodedPath.startsWith("/api/opds/") -> respond("", HttpStatusCode.NotFound)
                key == "RealKeyValue12345" -> respond(feed, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/atom+xml"))
                else -> respond("<html>Sign in</html>", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/html"))
            }
        }
        val pageProbe = ServerProbe(resolver = { listOf("192.168.1.10") }, clientFactory = { _, _ -> HttpClient(loginPage) { followRedirects = false } })
        val page = assertIs<ServerProbeResult.Failed>(pageProbe.probe(ServerProbeRequest("http://kavita.fixture.lan/api/opds/RealKeyValue12345")))
        assertEquals(ServerProbeResult.Failed.Reason.POLICY, page.reason)
    }

    @Test
    fun anOpdsFeedServedOnlyToReadersIsDetected() = runBlocking {
        val feed = """<feed xmlns="http://www.w3.org/2005/Atom"><title>Library</title></feed>"""
        val negotiating = MockEngine { request ->
            val accept = request.headers[HttpHeaders.Accept].orEmpty()
            when {
                request.url.encodedPath != "/opds" -> respond("", HttpStatusCode.NotFound)
                "atom+xml" in accept -> respond(feed, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/atom+xml"))
                else -> respond("<html><body>Library</body></html>", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/html"))
            }
        }
        val opdsProbe = ServerProbe(resolver = { listOf("192.168.1.10") }, clientFactory = { _, _ -> HttpClient(negotiating) { followRedirects = false } })
        val ready = assertIs<ServerProbeResult.Ready>(opdsProbe.probe(ServerProbeRequest("http://books.fixture.lan/opds", ServerKind.OPDS)))
        assertEquals("/opds", ready.catalogPath)
        // A start feed too long to store is not reported ready, so it is never saved half-way.
        val long = "/opds?" + "x".repeat(ServerSourceConfig.MAX_CATALOG_PATH)
        val tooLong = assertIs<ServerProbeResult.Failed>(opdsProbe.probe(ServerProbeRequest("http://books.fixture.lan$long", ServerKind.OPDS)))
        assertEquals(ServerProbeResult.Failed.Reason.INVALID_ADDRESS, tooLong.reason)
    }

    @Test
    fun opdsCataloguesAreJudgedByShapeAndScopedToTheirOrigin() = runBlocking {
        // The Codex fixture was recorded signed in, so the replay challenges an anonymous request.
        val codex = assertIs<ServerProbeResult.Ready>(
            probe.probe(ServerProbeRequest("http://codex.fixture.lan/opds/v1.2/", secret = ServerSecret.Basic("fixture", "fixture-pass"), allowCleartextPassword = true)),
        )
        assertEquals(ServerKind.OPDS, codex.kind)
        assertEquals("http://codex.fixture.lan", codex.baseUrl)
        assertEquals("/opds/v1.2/", codex.catalogPath, "the trailing slash of the start feed is kept")

        assertEquals(
            ServerProbeResult.NeedsCredentials(ServerKind.OPDS, null),
            probe.probe(ServerProbeRequest("http://stump.fixture.lan/opds/v1.2/catalog")),
        )
        val stump = assertIs<ServerProbeResult.Ready>(
            probe.probe(
                ServerProbeRequest("http://stump.fixture.lan/opds/v1.2/catalog", ServerKind.OPDS, ServerSecret.Basic("fixture", "fixture-pass"), allowCleartextPassword = true),
            ),
        )
        assertEquals("/opds/v1.2/catalog", stump.catalogPath)
    }

    @Test
    fun aPasswordIsNeverSentInClearTextWithoutConsent() = runBlocking {
        val request = ServerProbeRequest("http://suwayomi.fixture.lan", secret = ServerSecret.Basic("fixture", "fixture-pass"))
        assertTrue(request.sendsPasswordInClearText)
        assertEquals(ServerProbeResult.Failed.Reason.CLEARTEXT_PASSWORD, assertIs<ServerProbeResult.Failed>(probe.probe(request)).reason)
        assertTrue(requests.isEmpty(), "refused before anything is sent")
        assertFalse(ServerProbeRequest("https://suwayomi.example.org", secret = ServerSecret.Basic("a", "b")).sendsPasswordInClearText)
        assertFalse(ServerProbeRequest("http://komga.fixture.lan", secret = ServerSecret.ApiKey("komga-key-0123")).sendsPasswordInClearText)
        // A start feed carrying its key in the address sends it whatever sign-in is chosen.
        assertTrue(ServerProbeRequest("http://kavita.fixture.lan/api/opds/OpdsKeyValue12345").sendsKeyInClearText)
        assertFalse(ServerProbeRequest("http://kavita.fixture.lan/opds").sendsKeyInClearText)
        assertFalse(ServerProbeRequest("https://kavita.example.org/api/opds/OpdsKeyValue12345").sendsKeyInClearText)
        // An API key over HTTP is warned about too (no consent asked); over HTTPS it is not.
        assertTrue(ServerProbeRequest("http://komga.fixture.lan", secret = ServerSecret.ApiKey("komga-key-0123")).sendsKeyInClearText)
        assertFalse(ServerProbeRequest("https://komga.example.org", secret = ServerSecret.ApiKey("komga-key-0123")).sendsKeyInClearText)
        assertFalse(ServerProbeRequest("http://komga.fixture.lan", secret = ServerSecret.Basic("a", "b")).sendsKeyInClearText)
    }

    @Test
    fun aKavitaOpdsUrlKeepsItsKeyOutOfTheConfiguration() = runBlocking<Unit> {
        val ready = assertIs<ServerProbeResult.Ready>(probe.probe(ServerProbeRequest("http://kavita.fixture.lan/api/opds/KAVITA_OPDS_KEY")))
        assertEquals(ServerKind.OPDS, ready.kind)
        assertEquals("/api/opds/${ServerUrlCredentials.PLACEHOLDER}", ready.catalogPath)
        assertEquals(ServerSecret.ApiKey("KAVITA_OPDS_KEY"), ready.urlKey)
        assertFalse("KAVITA_OPDS_KEY" in ready.toString())
        assertEquals("/api/opds/KAVITA_OPDS_KEY", requests.last().url.encodedPath, "the key is put back on the wire")
        // What the add-server flow saves from it passes the configuration's own checks.
        ServerSourceConfig(
            instanceId = "6b1f0d5e-2c3a-4b8f-9e7d-1a2b3c4d5e6f",
            kind = ready.kind,
            displayName = "Kavita",
            baseUrl = ready.baseUrl,
            catalogPath = ready.catalogPath,
            authMode = ServerAuthMode.API_KEY,
        )
    }

    @Test
    fun aSignInIsOnlyConfirmedByTheServersOwnAnswer() = runBlocking {
        // A reverse proxy in front of Kavita or Komga answering 200 with its own page is not a sign-in.
        val proxied = ServerProbe(
            resolver = { listOf("192.168.1.10") },
            clientFactory = { _, _ ->
                HttpClient(
                    MockEngine { request ->
                        when (request.url.encodedPath) {
                            "/api/health" -> respond("Ok", HttpStatusCode.OK)
                            "/api/Library/libraries" -> respond("", HttpStatusCode.Unauthorized, headersOf(HttpHeaders.WWWAuthenticate, "Bearer"))
                            else -> respond("<html>sign in</html>", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/html"))
                        }
                    },
                ) { followRedirects = false }
            },
        )
        assertEquals(
            ServerProbeResult.NeedsCredentials(ServerKind.KAVITA, null),
            proxied.probe(ServerProbeRequest("http://kavita.fixture.lan", ServerKind.KAVITA, ServerSecret.ApiKey("kavita-key-0123"))),
        )
    }

    @Test
    fun komgaSignInNeedsItsBuildVersion() = runBlocking {
        fun komga(info: String) = ServerProbe(
            resolver = { listOf("192.168.1.10") },
            clientFactory = { _, _ ->
                HttpClient(
                    MockEngine { request ->
                        when (request.url.encodedPath) {
                            "/api/v1/claim" -> respond("{\"isClaimed\":true}", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                            "/api/v1/libraries" -> (if (request.headers["X-API-Key"] != null || request.headers[HttpHeaders.Authorization] != null) respond("[]", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json")) else respond("", HttpStatusCode.Unauthorized))
                            "/actuator/info" -> respond(info, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                            else -> respond("", HttpStatusCode.NotFound)
                        }
                    },
                ) { followRedirects = false }
            },
        )
        val request = ServerProbeRequest("http://komga.fixture.lan", ServerKind.KOMGA, ServerSecret.ApiKey("komga-key-0123"))
        // Signed in by its libraries; a build it does not name (a proxy keeping it) is shown as unknown.
        listOf("{\"build\":{}}", "{\"build\":{\"version\":\"\"}}", "{\"build\":{\"version\":7}}", "{}", "<html/>").forEach { info ->
            assertNull(assertIs<ServerProbeResult.Ready>(komga(info).probe(request), info).serverVersion, info)
        }
        assertEquals("1.21.2", (komga("{\"build\":{\"version\":\"1.21.2\"}}").probe(request) as ServerProbeResult.Ready).serverVersion)
    }

    @Test
    fun anOpenBuildInfoNeverConfirmsAKomgaSignIn() = runBlocking {
        // Its build info is open to anyone; its libraries refuse this key.
        var libraries = "401"
        // What a request without credentials is answered; null: as one with them.
        var anonymous: String? = "401"
        val open = MockEngine { request ->
            when (request.url.encodedPath) {
                "/api/v1/claim" -> respond("{\"isClaimed\":true}", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                "/actuator/info" -> respond("{\"build\":{\"version\":\"1.21.2\"}}", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                "/api/v1/libraries" -> when (anonymous?.takeIf { request.headers["X-API-Key"] == null } ?: libraries) {
                    "401" -> respond("", HttpStatusCode.Unauthorized)
                    "503" -> respond("", HttpStatusCode.ServiceUnavailable)
                    "404" -> respond("", HttpStatusCode.NotFound)
                    "outside" -> respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "https://sso.example.net/login"))
                    "bad-utf8" -> respond(byteArrayOf('['.code.toByte(), '"'.code.toByte(), 0xC3.toByte(), '"'.code.toByte(), ']'.code.toByte()), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                    else -> respond(libraries, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                }
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        val probe = ServerProbe(resolver = { listOf("192.168.1.10") }, clientFactory = { _, _ -> HttpClient(open) { followRedirects = false } })
        val request = ServerProbeRequest("http://komga.fixture.lan", ServerKind.KOMGA, ServerSecret.ApiKey("wrong-key-0123"))
        assertEquals(ServerProbeResult.NeedsCredentials(ServerKind.KOMGA, null), probe.probe(request))
        // Libraries a proxy serves to anyone (a cache) confirm no credential.
        libraries = "[]"
        anonymous = null
        assertEquals(ServerProbeResult.Failed.Policy.SIGN_IN_UNVERIFIABLE, assertIs<ServerProbeResult.Failed>(probe.probe(request)).policy)
        // Nor does any other answer than a sign-in asked for: a page, or a moment's outage.
        anonymous = "<html>login</html>"
        assertEquals(ServerProbeResult.Failed.Reason.POLICY, assertIs<ServerProbeResult.Failed>(probe.probe(request)).reason)
        anonymous = "404"
        assertEquals(ServerProbeResult.Failed.Reason.POLICY, assertIs<ServerProbeResult.Failed>(probe.probe(request)).reason)
        // Refused here (sent outside the server), not by the server: no sign-in asked for either.
        anonymous = "outside"
        assertEquals(ServerProbeResult.Failed.Reason.POLICY, assertIs<ServerProbeResult.Failed>(probe.probe(request)).reason)
        anonymous = "503"
        assertTrue(runCatching { probe.probe(request) }.getOrNull() !is ServerProbeResult.Ready, "a proxy's outage then its cached list is no sign-in")
        anonymous = "401"
        // A page that only a lenient parser reads as a list is no list.
        libraries = "[unavailable]"
        assertEquals(ServerProbeResult.NeedsCredentials(ServerKind.KOMGA, null), probe.probe(request))
        // A proxy's list of error strings, or of objects that are no library, is no list of libraries.
        libraries = "[\"invalid credentials\"]"
        assertEquals(ServerProbeResult.NeedsCredentials(ServerKind.KOMGA, null), probe.probe(request))
        libraries = "[{\"error\":\"invalid credentials\"}]"
        assertEquals(ServerProbeResult.NeedsCredentials(ServerKind.KOMGA, null), probe.probe(request))
        libraries = "[{\"id\":7,\"name\":\"Books\"}]"
        assertEquals(ServerProbeResult.NeedsCredentials(ServerKind.KOMGA, null), probe.probe(request))
        libraries = "[{\"id\":\"0SBN8MQM61Y7M\",\"name\":\"Books\"}]"
        assertIs<ServerProbeResult.Ready>(probe.probe(request))
        // A server error is not a refused credential.
        // Bytes that are no UTF-8 inside a name are no Komga answer, never one with them replaced.
        libraries = "bad-utf8"
        assertEquals(ServerProbeResult.NeedsCredentials(ServerKind.KOMGA, null), probe.probe(request))
        libraries = "503"
        assertTrue(runCatching { probe.probe(request) }.let { it.isFailure || it.getOrNull() !is ServerProbeResult.NeedsCredentials })
    }

    @Test
    fun aSignInAnsweredFromOutsideTheServerIsNoSignIn() = runBlocking<Unit> {
        // A proxy that sends the check to a public page: the page may well look right.
        val atom = "<feed xmlns=\"http://www.w3.org/2005/Atom\"><title>Public</title></feed>"
        val probe = ServerProbe(
            resolver = { host -> if (host.endsWith(".lan")) listOf("192.168.1.10") else listOf("93.184.216.34") },
            clientFactory = { _, _ ->
                HttpClient(
                    MockEngine { request ->
                        val authorized = request.headers.contains(HttpHeaders.Authorization) || request.headers.contains("X-API-Key")
                        when {
                            request.url.host == "status.example.net" -> when (request.url.encodedPath) {
                                "/info" -> respond("{\"build\":{\"version\":\"9.9.9\"}}", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                                else -> respond(atom, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/atom+xml"))
                            }
                            request.url.encodedPath == "/api/v1/claim" ->
                                respond("{\"isClaimed\":true}", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                            request.url.encodedPath == "/actuator/info" ->
                                respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "https://status.example.net/info"))
                            request.url.encodedPath == "/api/v1/libraries" && !authorized -> respond("", HttpStatusCode.Unauthorized)
                            request.url.encodedPath == "/api/v1/libraries" ->
                                respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "https://status.example.net/libraries"))
                            request.url.encodedPath == "/opds" && !authorized ->
                                respond("", HttpStatusCode.Unauthorized, headersOf(HttpHeaders.WWWAuthenticate, "Basic realm=\"opds\""))
                            request.url.encodedPath == "/opds" ->
                                respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "https://status.example.net/feed"))
                            else -> respond("", HttpStatusCode.NotFound)
                        }
                    },
                ) { followRedirects = false }
            },
        )
        assertEquals(
            ServerProbeResult.NeedsCredentials(ServerKind.KOMGA, null),
            probe.probe(ServerProbeRequest("http://komga.fixture.lan", ServerKind.KOMGA, ServerSecret.ApiKey("komga-key-0123"))),
        )
        assertEquals(
            ServerProbeResult.NeedsCredentials(ServerKind.OPDS, null),
            probe.probe(
                ServerProbeRequest("http://opds.fixture.lan/opds", ServerKind.OPDS, ServerSecret.Basic("reader", "pass-word"), allowCleartextPassword = true),
            ),
        )
    }

    @Test
    fun aKeyThatADotSegmentDropsIsNeverKept() = runBlocking<Unit> {
        val key = "zkFMNLJUomMW5kYVsZZZYqTHcx8usigY"
        val atom = "<feed xmlns=\"http://www.w3.org/2005/Atom\"><title>Books</title></feed>"
        val probe = ServerProbe(
            resolver = { listOf("192.168.1.10") },
            clientFactory = { _, _ ->
                HttpClient(
                    MockEngine { request ->
                        if (request.url.encodedPath == "/opds/feed") respond(atom, HttpStatusCode.OK) else respond("", HttpStatusCode.NotFound)
                    },
                ) { followRedirects = false }
            },
        )
        val ready = probe.probe(ServerProbeRequest("http://kavita.fixture.lan/api/opds/$key/../../../opds/feed", ServerKind.OPDS))
        ready as ServerProbeResult.Ready
        assertEquals("/opds/feed", ready.catalogPath)
        assertNull(ready.urlKey)
        // What the probe found is what can be saved.
        ServerSourceConfig(
            instanceId = "3f2c8f2e-9a41-4d7a-8a55-0d3c1e2b4f60",
            kind = ready.kind,
            displayName = "Books",
            baseUrl = ready.baseUrl,
            catalogPath = ready.catalogPath,
            authMode = ServerAuthMode.NONE,
        )
    }

    @Test
    fun aServerNameOutsideAsciiAsksForItsXnForm() = runBlocking<Unit> {
        val probe = ServerProbe(resolver = { error("never resolved") }, clientFactory = { _, _ -> error("never connected") })
        val failed = probe.probe(ServerProbeRequest("https://例え.jp/opds")) as ServerProbeResult.Failed
        assertEquals(ServerProbeResult.Failed.Reason.INVALID_ADDRESS, failed.reason)
    }

    @Test
    fun startFeedPathIsKeptAsTyped() {
        assertEquals("/opds/v1.2/", ServerProbe.rawPathAndQuery("http://codex.lan/opds/v1.2/"))
        assertEquals("/opds?lib=1", ServerProbe.rawPathAndQuery("https://h/opds?lib=1#frag"))
        assertEquals("/?q=1", ServerProbe.rawPathAndQuery("h:8080?q=1"))
        assertEquals("/", ServerProbe.rawPathAndQuery("nas:2202"))
        // A `?` or `/` inside the fragment starts no path or query: the fragment never reaches the server.
        assertEquals("/", ServerProbe.rawPathAndQuery("https://books.example#notes?view=grid"))
        assertEquals("/", ServerProbe.rawPathAndQuery("https://books.example#a/b"))
        assertEquals("/opds", ServerProbe.rawPathAndQuery("https://books.example/opds#x?y=1"))
    }

    @Test
    fun documentsAreRecognisedRegardlessOfContentType() {
        listOf("kavita/opds-root.body", "stump/opds1-catalog.body", "codex/opds1-root.body", "komga/opds2-catalog.body", "ubooquity/opds-root.body")
            .forEach { assertTrue(ServerProbe.isOpdsDocument(fixture(it).readBytes()), it) }
        assertFalse(ServerProbe.isOpdsDocument(fixture("komga/series.body").readBytes()))
        assertFalse(ServerProbe.isOpdsDocument("<html><body>feed</body></html>".encodeToByteArray()))
    }

    @Test
    fun versionsAndAddressesAreChecked() = runBlocking {
        assertTrue(ServerProbe.isSupportedKavita("0.9.1.4"))
        assertFalse(ServerProbe.isSupportedKavita("0.8.6.2"))
        assertEquals(ServerProbeResult.Failed.Reason.INSECURE_PUBLIC_HOST, (probe.probe(ServerProbeRequest("http://books.example.org")) as ServerProbeResult.Failed).reason)
        assertEquals(ServerProbeResult.Failed.Reason.INVALID_ADDRESS, (probe.probe(ServerProbeRequest("ftp://nas")) as ServerProbeResult.Failed).reason)
        assertEquals(ServerProbeResult.Failed.Reason.NOT_A_SUPPORTED_SERVER, (probe.probe(ServerProbeRequest("http://nothing.fixture.lan")) as ServerProbeResult.Failed).reason)
    }

    private fun replayEngine(): MockEngine {
        val exchanges = File(FIXTURES).listFiles().orEmpty().filter { it.isDirectory }.flatMap { server ->
            val index = Json.parseToJsonElement(File(server, "index.json").readText()).jsonObject
            val host = index.getValue("host").jsonPrimitive.content.removePrefix("http://")
            index.getValue("exchanges").jsonArray.map { it.jsonObject }.map { exchange ->
                Recorded(
                    host = host,
                    method = exchange.getValue("method").jsonPrimitive.content,
                    path = exchange.getValue("path").jsonPrimitive.content.substringBefore('?'),
                    authenticated = exchange.getValue("auth").jsonPrimitive.content != "none",
                    status = exchange.getValue("status").jsonPrimitive.int,
                    headers = exchange.getValue("headers").jsonObject.mapValues { it.value.jsonPrimitive.content },
                    body = exchange["body"]?.jsonPrimitive?.content?.let { File(server, it).readBytes() } ?: ByteArray(0),
                )
            }
        }
        return MockEngine { request ->
                requests += request
                val authenticated = request.headers[HttpHeaders.Authorization] != null || request.headers["X-API-Key"] != null ||
                    request.url.parameters["apiKey"] != null
                val candidates = exchanges.filter { it.host == request.url.host && it.method == request.method.value && it.path == request.url.encodedPath }
                val match = candidates.firstOrNull { it.authenticated == authenticated } ?: candidates.firstOrNull()
                when {
                    match == null -> respond("", HttpStatusCode.NotFound)
                    match.authenticated && !authenticated ->
                        respond("", HttpStatusCode.Unauthorized, headersOf(HttpHeaders.WWWAuthenticate, "Basic realm=\"fixture\""))
                    else -> respond(
                        match.body,
                        HttpStatusCode.fromValue(match.status),
                        io.ktor.http.Headers.build {
                            match.headers.filterKeys { it != "content-length" }.forEach { (name, value) -> append(name, value) }
                        },
                    )
                }
            }
    }

    private class Recorded(
        val host: String,
        val method: String,
        val path: String,
        val authenticated: Boolean,
        val status: Int,
        val headers: Map<String, String>,
        val body: ByteArray,
    )

    private fun fixture(path: String) = File(FIXTURES, path)

    private companion object {
        // Gradle runs this module's tests in feature-plugin/.
        const val FIXTURES = "../fixtures/server-source"
    }
}
