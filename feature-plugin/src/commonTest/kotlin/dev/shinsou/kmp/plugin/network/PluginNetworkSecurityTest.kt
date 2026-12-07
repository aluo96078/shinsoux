package dev.shinsou.kmp.plugin.network

import dev.shinsou.kmp.plugin.model.PluginRuntimePermission
import dev.shinsou.kmp.plugin.storage.PermissionFilteredPluginStorage
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import dev.shinsou.kmp.plugin.storage.InMemoryPluginKeyValueStore
import dev.shinsou.kmp.plugin.storage.KeyValuePluginStorage
import dev.shinsou.kmp.plugin.storage.MAX_COOKIES_PER_SOURCE
import dev.shinsou.kmp.plugin.storage.PluginCookie
import dev.shinsou.kmp.plugin.storage.PluginStorage

class PluginNetworkSecurityTest {
    @Test
    fun networkClientStillUsesResolvedTransport() = runTest {
        var ordinaryCalls = 0
        var resolvedCalls = 0
        var received: PluginHostResolution? = null
        val transport = object : PluginHttpTransport {
            override suspend fun execute(request: PluginHttpRequest): PluginHttpResponse {
                ordinaryCalls++
                return PluginHttpResponse(200, ByteArray(0))
            }

            override suspend fun executeResolved(
                request: PluginHttpRequest,
                resolution: PluginHostResolution,
            ): PluginHttpResponse {
                resolvedCalls++
                received = resolution
                return PluginHttpResponse(200, ByteArray(0))
            }
        }
        val storage = KeyValuePluginStorage(InMemoryPluginKeyValueStore())
        PluginNetworkClient(
            transport = transport,
            storage = storage,
            policy = PluginNetworkPolicy(requestOrigins = setOf("https://api.example")),
            hostResolver = PluginHostResolver { listOf("93.184.216.34") },
        ).execute(
            1,
            PluginHttpRequest("GET", "https://api.example/item"),
        )

        assertEquals(0, ordinaryCalls)
        assertEquals(1, resolvedCalls)
        assertEquals("api.example", received?.host)
        assertEquals(listOf("93.184.216.34"), received?.addresses)
    }

    @Test
    fun pluginClientCloneCanDisableKtOrAutomaticRedirects() = runTest {
        var requests = 0
        val engine = MockEngine { request ->
            requests++
            if (request.url.encodedPath == "/start") {
                respond(
                    content = "redirect",
                    status = HttpStatusCode.Found,
                    headers = headersOf(HttpHeaders.Location, "https://redirect.example/final"),
                )
            } else {
                respond("final", HttpStatusCode.OK)
            }
        }
        val shared = HttpClient(engine) { followRedirects = true }
        val noRedirects = shared.config { followRedirects = false }
        try {
            val response = KtorPluginHttpTransport(noRedirects).execute(
                PluginHttpRequest("GET", "https://redirect.example/start"),
            )

            assertEquals(302, response.status)
            assertEquals(1, requests)
        } finally {
            noRedirects.close()
            shared.close()
        }
    }

    @Test
    fun crossOriginRedirectRebuildsCookiesAndDropsSensitiveHeaders() = runTest {
        val storage = KeyValuePluginStorage(InMemoryPluginKeyValueStore())
        storage.setCookie(7, PluginCookie("sid", "origin-only", "origin.example"))
        val requests = mutableListOf<PluginHttpRequest>()
        val client = client(storage) { request ->
            requests += request
            if (request.url.startsWith("https://origin.example")) {
                PluginHttpResponse(302, ByteArray(0), mapOf("Location" to listOf("https://evil.example/final")))
            } else {
                PluginHttpResponse(200, "ok".encodeToByteArray())
            }
        }

        val response = client.execute(
            sourceId = 7,
            request = PluginHttpRequest("GET", "https://origin.example/start"),
            sourceHeaders = mapOf(
                "Authorization" to "Bearer source-secret",
                "X-Api-Key" to "source-secret",
                "Accept" to "image/*",
            ),
        )

        assertEquals("ok", response.bodyText())
        assertEquals("sid=origin-only", requests[0].headers["Cookie"])
        assertEquals("Bearer source-secret", requests[0].headers["Authorization"])
        assertFalse(requests[1].headers.keys.any { it.equals("Cookie", ignoreCase = true) })
        assertFalse(requests[1].headers.keys.any { it.equals("Authorization", ignoreCase = true) })
        assertFalse(requests[1].headers.keys.any { it.equals("X-Api-Key", ignoreCase = true) })
        // Cross-origin redirects intentionally drop all caller headers, including Referer and
        // otherwise harmless metadata, to avoid leaking source context to an untrusted origin.
        assertFalse(requests[1].headers.containsKey("Accept"))
    }

    @Test
    fun intermediateSetCookieIsAvailableOnTheNextSameOriginHop() = runTest {
        val storage = KeyValuePluginStorage(InMemoryPluginKeyValueStore())
        val requests = mutableListOf<PluginHttpRequest>()
        val client = client(storage) { request ->
            requests += request
            if (request.url.endsWith("/start")) {
                PluginHttpResponse(
                    302,
                    ByteArray(0),
                    mapOf(
                        "Location" to listOf("/final"),
                        "Set-Cookie" to listOf("session=redirected; Path=/; HttpOnly"),
                    ),
                )
            } else {
                PluginHttpResponse(200, ByteArray(0))
            }
        }

        client.execute(3, PluginHttpRequest("GET", "https://same.example/start"))

        assertEquals(2, requests.size)
        assertEquals("session=redirected", requests[1].headers["Cookie"])
        assertEquals("redirected", storage.getCookies(3).single().value)
    }

    @Test
    fun requestOnlySubdomainCannotPlantCookieForCredentialParent() = runTest {
        val storage = KeyValuePluginStorage(InMemoryPluginKeyValueStore())
        val client = PluginNetworkClient(
            transport = object : PluginHttpTransport {
                override suspend fun execute(request: PluginHttpRequest): PluginHttpResponse =
                    error("resolved transport expected")

                override suspend fun executeResolved(
                    request: PluginHttpRequest,
                    resolution: PluginHostResolution,
                ): PluginHttpResponse = PluginHttpResponse(
                    200,
                    ByteArray(0),
                    mapOf("Set-Cookie" to listOf("sid=attacker; Domain=api.example; Path=/; Secure")),
                )
            },
            storage = storage,
            policy = PluginNetworkPolicy(
                requestOrigins = setOf("https://evil.api.example", "https://api.example"),
                credentialOrigins = setOf("https://api.example"),
            ),
            hostResolver = PluginHostResolver { listOf("93.184.216.34") },
        )

        client.execute(7, PluginHttpRequest("GET", "https://evil.api.example/plant"))

        assertTrue(storage.getCookies(7).isEmpty())
    }

    @Test
    fun httpsRedirectCannotDowngradeToPlainHttp() = runTest {
        val client = client(KeyValuePluginStorage(InMemoryPluginKeyValueStore())) {
            PluginHttpResponse(302, ByteArray(0), mapOf("Location" to listOf("http://site.example/plain")))
        }

        val error = assertFailsWith<IllegalArgumentException> {
            client.execute(1, PluginHttpRequest("GET", "https://site.example/secure"))
        }

        assertTrue(error.message.orEmpty().contains("HTTPS"))
    }

    @Test
    fun aResponseThatArrivesAfterASignOutNeverRestoresTheSession() = runTest {
        val storage = KeyValuePluginStorage(InMemoryPluginKeyValueStore())
        storage.setCookie(9, PluginCookie("sid", "signed-in", "cookie.example"))
        storage.setCookie(9, PluginCookie("keep", "1", "cookie.example"))
        var signOutWhileInFlight = true
        val sentCookies = mutableListOf<String?>()
        val client = client(storage) { request ->
            sentCookies += request.headers.entries.firstOrNull { it.key.equals("Cookie", ignoreCase = true) }?.value
            // The user clears the cookies while this request waits for its response.
            if (signOutWhileInFlight) storage.clearCookies(9)
            PluginHttpResponse(
                200,
                ByteArray(0),
                mapOf(
                    "Set-Cookie" to listOf(
                        "sid=refreshed; Path=/",
                        "keep=; Path=/; Expires=Thu, 01 Jan 1970 00:00:00 GMT",
                        "extra=planted; Path=/",
                    ),
                ),
            )
        }

        // The response's cookies belong to the session that was cleared: the request fails rather
        // than report done what the jar never kept.
        assertFailsWith<PluginCookieSessionChangedException> { client.execute(9, PluginHttpRequest("GET", "https://cookie.example/refresh")) }

        assertTrue(sentCookies.single().orEmpty().contains("sid=signed-in"), "the request left signed in")
        assertTrue(storage.getCookies(9).isEmpty(), "the cleared session stays cleared: ${storage.getCookies(9)}")

        // A request sent after the sign-out stores its cookies as usual.
        signOutWhileInFlight = false
        client.execute(9, PluginHttpRequest("GET", "https://cookie.example/login"))
        assertEquals(setOf("sid", "extra"), storage.getCookies(9).map { it.name }.toSet())
    }

    @Test
    fun aSignInsClientSendsAndStoresOnlyInTheSessionItsSignInOpened() = runTest {
        val storage = KeyValuePluginStorage(InMemoryPluginKeyValueStore())
        val owned = storage.renewCookieSession(9)
        // A newer sign-in (another instance's) began and stored its account's cookie.
        val newer = storage.renewCookieSession(9)
        assertTrue(storage.setCookieInSession(9, newer, PluginCookie("sid", "account-b", "cookie.example")))
        val sent = mutableListOf<String>()
        val client = client(storage) { request ->
            sent += request.url
            PluginHttpResponse(200, ByteArray(0), mapOf("Set-Cookie" to listOf("sid=account-a; Path=/")))
        }
        // The older sign-in's request is never sent with the newer account's cookie, nor writes its jar.
        assertFailsWith<PluginCookieSessionChangedException> {
            client.pinnedToCookieSession(owned).execute(9, PluginHttpRequest("POST", "https://cookie.example/login"))
        }
        assertTrue(sent.isEmpty(), "nothing was sent: $sent")
        assertEquals(listOf("account-b"), storage.getCookies(9).map { it.value })
        // Pinned to the session that is current, it sends and stores as usual.
        client.pinnedToCookieSession(newer).execute(9, PluginHttpRequest("POST", "https://cookie.example/login"))
        assertEquals(listOf("account-a"), storage.getCookies(9).map { it.value })
        // The policy and storage copies keep the pin.
        assertFailsWith<PluginCookieSessionChangedException> {
            client.pinnedToCookieSession(owned).scopedToCredentialOriginsOnly()
                .execute(9, PluginHttpRequest("POST", "https://cookie.example/login"))
        }
        assertFailsWith<PluginCookieSessionChangedException> {
            client.pinnedToCookieSession(owned).scopedToStorage(storage)
                .execute(9, PluginHttpRequest("POST", "https://cookie.example/login"))
        }
        assertEquals(listOf("account-a"), storage.getCookies(9).map { it.value })
        // A plugin without COOKIE_STORAGE is held to the pin too: its sign-in request is never sent once superseded.
        val networkOnly = PermissionFilteredPluginStorage(storage, setOf(PluginRuntimePermission.NETWORK))
        val noCookies = client(networkOnly) { request ->
            sent += request.url
            PluginHttpResponse(200, ByteArray(0))
        }
        sent.clear()
        assertFailsWith<PluginCookieSessionChangedException> {
            noCookies.pinnedToCookieSession(owned).execute(9, PluginHttpRequest("POST", "https://cookie.example/login"))
        }
        assertTrue(sent.isEmpty(), "nothing was sent: $sent")
        noCookies.pinnedToCookieSession(newer).execute(9, PluginHttpRequest("POST", "https://cookie.example/login"))
        assertEquals(1, sent.size)
        // Nor to an origin it may send no credentials to: a superseded sign-in or sign-out sends nothing more.
        sent.clear()
        assertFailsWith<PluginCookieSessionChangedException> {
            client.pinnedToCookieSession(owned).execute(9, PluginHttpRequest("GET", "https://evil.example/"))
        }
        assertFailsWith<PluginCookieSessionChangedException> {
            noCookies.pinnedToCookieSession(owned).execute(9, PluginHttpRequest("GET", "https://evil.example/"))
        }
        assertTrue(sent.isEmpty(), "nothing was sent: $sent")
        client.pinnedToCookieSession(newer).execute(9, PluginHttpRequest("GET", "https://evil.example/"))
        client.execute(9, PluginHttpRequest("GET", "https://evil.example/"))
        assertEquals(2, sent.size)
        // A client that sends no credentials at all is held to its pin too.
        val withoutCredentials = client(storage, credentialsEnabled = false) { request ->
            sent += request.url
            PluginHttpResponse(200, ByteArray(0))
        }
        sent.clear()
        assertFailsWith<PluginCookieSessionChangedException> {
            withoutCredentials.pinnedToCookieSession(owned).execute(9, PluginHttpRequest("GET", "https://cookie.example/"))
        }
        assertTrue(sent.isEmpty(), "nothing was sent: $sent")
    }

    @Test
    fun aLoginAnswerWhoseCookieANewerSessionRefusedIsNoSuccess() = runTest {
        val storage = KeyValuePluginStorage(InMemoryPluginKeyValueStore())
        var renewWhileInFlight = true
        val client = client(storage) {
            // Another sign-in begins (a new session, the jar kept) while this login waits for its answer.
            if (renewWhileInFlight) storage.renewCookieSession(9)
            PluginHttpResponse(200, ByteArray(0), mapOf("Set-Cookie" to listOf("sid=account; Path=/")))
        }

        assertFailsWith<PluginCookieSessionChangedException> { client.execute(9, PluginHttpRequest("POST", "https://cookie.example/login")) }
        assertTrue(storage.getCookies(9).isEmpty(), "the refused cookie is not kept: ${storage.getCookies(9)}")

        // A login answered in the session it was sent in succeeds and keeps its cookie.
        renewWhileInFlight = false
        assertEquals(200, client.execute(9, PluginHttpRequest("POST", "https://cookie.example/login")).status)
        assertEquals(listOf("account"), storage.getCookies(9).map { it.value })
    }

    @Test
    fun aRedirectFollowedAfterASignOutNeverRestoresTheSession() = runTest {
        val storage = KeyValuePluginStorage(InMemoryPluginKeyValueStore())
        storage.setCookie(9, PluginCookie("sid", "signed-in", "cookie.example"))
        val client = client(storage) { request ->
            if (request.url.endsWith("/start")) {
                // The user clears the cookies while the first hop waits for its response.
                storage.clearCookies(9)
                PluginHttpResponse(302, ByteArray(0), mapOf("Location" to listOf("/landing")))
            } else {
                PluginHttpResponse(200, ByteArray(0), mapOf("Set-Cookie" to listOf("sid=restored; Path=/")))
            }
        }

        // The redirect is not followed in the new session.
        assertFailsWith<IllegalStateException> { client.execute(9, PluginHttpRequest("GET", "https://cookie.example/start")) }

        assertTrue(storage.getCookies(9).isEmpty(), "no hop of a request sent before the clear writes: ${storage.getCookies(9)}")
    }

    @Test
    fun aRedirectNeverReplaysARequestWithAnotherAccountsCookies() = runTest {
        val storage = KeyValuePluginStorage(InMemoryPluginKeyValueStore())
        storage.setCookie(9, PluginCookie("sid", "account-a", "cookie.example"))
        val hops = mutableListOf<PluginHttpRequest>()
        val client = client(storage) { request ->
            hops += request
            // Account A signs out and account B signs in while A's POST waits for its 307.
            storage.clearCookies(9)
            storage.setCookie(9, PluginCookie("sid", "account-b", "cookie.example"))
            PluginHttpResponse(307, ByteArray(0), mapOf("Location" to listOf("/confirm")))
        }

        assertFailsWith<IllegalStateException> {
            client.execute(9, PluginHttpRequest("POST", "https://cookie.example/transfer", body = "amount=1".encodeToByteArray()))
        }
        assertEquals(1, hops.size, "A's body is never sent again, least of all with B's cookies")
    }

    @Test
    fun aSignOutWhileARedirectReadsTheJarStopsThatHop() = runTest {
        val real = KeyValuePluginStorage(InMemoryPluginKeyValueStore())
        real.setCookie(9, PluginCookie("sid", "account-a", "cookie.example"))
        var armed = false
        val storage = object : PluginStorage by real {
            override suspend fun getCookies(sourceId: Long): List<PluginCookie> {
                // Account A signs out and B signs in just as the redirect hop reads the jar.
                if (armed) {
                    armed = false
                    real.clearCookies(9)
                    real.setCookie(9, PluginCookie("sid", "account-b", "cookie.example"))
                }
                return real.getCookies(sourceId)
            }
        }
        val hops = mutableListOf<PluginHttpRequest>()
        val client = client(storage) { request ->
            hops += request
            armed = hops.size == 1
            if (hops.size == 1) PluginHttpResponse(307, ByteArray(0), mapOf("Location" to listOf("/confirm"))) else PluginHttpResponse(200, ByteArray(0), emptyMap())
        }

        assertFailsWith<IllegalStateException> {
            client.execute(9, PluginHttpRequest("POST", "https://cookie.example/transfer", body = "amount=1".encodeToByteArray()))
        }
        assertEquals(1, hops.size, "the hop that read B's cookies is never sent")
    }

    @Test
    fun aSignOutWhileARedirectWaitsForTheRateLimitStopsThatHop() = runTest {
        val storage = KeyValuePluginStorage(InMemoryPluginKeyValueStore())
        storage.setCookie(9, PluginCookie("sid", "account-a", "cookie.example"))
        // The redirect hop waits for the host's rate limit; account A signs out and B signs in meanwhile.
        val gate = PerHostRequestGate(
            PluginRateLimitProvider { PluginRateLimit(1, 1_000L) },
            nowEpochMillis = { 1_000L },
            delayMillis = {
                storage.clearCookies(9)
                storage.setCookie(9, PluginCookie("sid", "account-b", "cookie.example"))
            },
        )
        val hops = mutableListOf<PluginHttpRequest>()
        val client = client(storage, gate = gate) { request ->
            hops += request
            if (hops.size == 1) PluginHttpResponse(307, ByteArray(0), mapOf("Location" to listOf("/confirm"))) else PluginHttpResponse(200, ByteArray(0), emptyMap())
        }

        assertFailsWith<IllegalStateException> {
            client.execute(9, PluginHttpRequest("POST", "https://cookie.example/transfer", body = "amount=1".encodeToByteArray()))
        }
        assertEquals(1, hops.size, "the hop queued across the sign-out is never sent")
    }

    @Test
    fun aSignInWhileTheFirstHopResolvesStopsIt() = runTest {
        val storage = KeyValuePluginStorage(InMemoryPluginKeyValueStore())
        storage.setCookie(9, PluginCookie("sid", "account-a", "cookie.example"))
        val sent = mutableListOf<PluginHttpRequest>()
        val client = PluginNetworkClient(
            transport = object : PluginHttpTransport {
                override suspend fun execute(request: PluginHttpRequest) = PluginHttpResponse(200, ByteArray(0), emptyMap()).also { sent += request }
                override suspend fun executeResolved(request: PluginHttpRequest, resolution: PluginHostResolution) = execute(request)
            },
            storage = storage,
            requestBuilder = PluginRequestBuilder(storage, nowEpochMillis = { 1_000L }),
            requestGate = PerHostRequestGate(PluginRateLimitProvider { PluginRateLimit(1, 0) }),
            nowEpochMillis = { 1_000L },
            policy = PluginNetworkPolicy(requestOrigins = setOf("https://cookie.example"), credentialOrigins = setOf("https://cookie.example")),
            // Account B signs in (without signing A out) while the host of A's request is looked up.
            hostResolver = PluginHostResolver {
                storage.renewCookieSession(9)
                storage.setCookie(9, PluginCookie("sid", "account-b", "cookie.example"))
                listOf("93.184.216.34")
            },
        )
        assertFailsWith<IllegalStateException> {
            client.execute(9, PluginHttpRequest("POST", "https://cookie.example/transfer", body = "amount=1".encodeToByteArray()))
        }
        assertTrue(sent.isEmpty(), "A's request is never sent with B's cookies")
        assertEquals(listOf("account-b"), storage.getCookies(9).map { it.value }, "the sign-in keeps the jar")
    }

    @Test
    fun aHopStoppedByASignInNeverCountsAgainstTheHost() = runTest {
        val storage = KeyValuePluginStorage(InMemoryPluginKeyValueStore())
        storage.setCookie(9, PluginCookie("sid", "account-a", "cookie.example"))
        var signInDuringLookup = true
        val sent = mutableListOf<PluginHttpRequest>()
        val client = PluginNetworkClient(
            transport = object : PluginHttpTransport {
                override suspend fun execute(request: PluginHttpRequest) = PluginHttpResponse(200, ByteArray(0), emptyMap()).also { sent += request }
                override suspend fun executeResolved(request: PluginHttpRequest, resolution: PluginHostResolution) = execute(request)
            },
            storage = storage,
            requestBuilder = PluginRequestBuilder(storage, nowEpochMillis = { 1_000L }),
            requestGate = PerHostRequestGate(PluginRateLimitProvider { PluginRateLimit(1, 0) }),
            nowEpochMillis = { 1_000L },
            policy = PluginNetworkPolicy(requestOrigins = setOf("https://cookie.example"), credentialOrigins = setOf("https://cookie.example")),
            hostResolver = PluginHostResolver {
                if (signInDuringLookup) storage.renewCookieSession(9)
                listOf("93.184.216.34")
            },
            // One failure is enough to hold the host back.
            failureBackoff = PluginSourceFailureBackoff(threshold = 1, nowEpochMillis = { 1_000L }),
        )
        assertFailsWith<IllegalStateException> { client.execute(9, PluginHttpRequest("GET", "https://cookie.example/page")) }
        signInDuringLookup = false
        // The host was never asked, so it is not held back: the next request goes through.
        assertEquals(200, client.execute(9, PluginHttpRequest("GET", "https://cookie.example/page")).status)
        assertEquals(1, sent.size)
    }

    @Test
    fun anUnreadableSessionMarkerIsNoSessionAnythingHolds() = runTest {
        val values = InMemoryPluginKeyValueStore()
        // A marker that is stored but no longer decrypts reads as null, as the desktop store does.
        var unreadable = false
        val store = object : dev.shinsou.kmp.files.TransactionalKeyValueStore by values {
            override suspend fun getString(key: String): String? =
                if (unreadable && key.startsWith("cookieSession.")) null else values.getString(key)
        }
        val storage = KeyValuePluginStorage(store)
        val stale = storage.cookieSession(9)
        assertEquals("", stale, "none stored yet")
        storage.clearCookies(9)
        unreadable = true
        // A response that captured the original (empty) session never passes against an unreadable one.
        assertFalse(storage.setCookieInSession(9, stale, PluginCookie("sid", "stale", "cookie.example")))
        assertTrue(storage.getCookies(9).isEmpty())
    }

    @Test
    fun aCookieStoreThatCannotBeReadNeverCountsAgainstTheHost() = runTest {
        val real = KeyValuePluginStorage(InMemoryPluginKeyValueStore())
        real.setCookie(9, PluginCookie("sid", "account-a", "cookie.example"))
        var reads = 0
        var failOnRead = 2
        val storage = object : PluginStorage by real {
            override suspend fun cookieSession(sourceId: Long): String {
                reads++
                // The check made as the hop is sent fails: the store cannot be read just then.
                if (reads == failOnRead) error("cookie store unavailable")
                return real.cookieSession(sourceId)
            }
        }
        val sent = mutableListOf<PluginHttpRequest>()
        val client = PluginNetworkClient(
            transport = object : PluginHttpTransport {
                override suspend fun execute(request: PluginHttpRequest) = PluginHttpResponse(200, ByteArray(0), emptyMap()).also { sent += request }
                override suspend fun executeResolved(request: PluginHttpRequest, resolution: PluginHostResolution) = execute(request)
            },
            storage = storage,
            requestBuilder = PluginRequestBuilder(storage, nowEpochMillis = { 1_000L }),
            requestGate = PerHostRequestGate(PluginRateLimitProvider { PluginRateLimit(1, 0) }),
            nowEpochMillis = { 1_000L },
            policy = PluginNetworkPolicy(requestOrigins = setOf("https://cookie.example"), credentialOrigins = setOf("https://cookie.example")),
            hostResolver = PluginHostResolver { listOf("93.184.216.34") },
            failureBackoff = PluginSourceFailureBackoff(threshold = 1, nowEpochMillis = { 1_000L }),
        )
        assertFailsWith<IllegalStateException> { client.execute(9, PluginHttpRequest("GET", "https://cookie.example/page")) }
        assertTrue(sent.isEmpty())
        failOnRead = -1
        assertEquals(200, client.execute(9, PluginHttpRequest("GET", "https://cookie.example/page")).status, "the host is not held back")
    }

    @Test
    fun aSignOutWhileTheFirstHopResolvesStopsIt() = runTest {
        val storage = KeyValuePluginStorage(InMemoryPluginKeyValueStore())
        storage.setCookie(9, PluginCookie("sid", "account-a", "cookie.example"))
        val sent = mutableListOf<PluginHttpRequest>()
        val client = PluginNetworkClient(
            transport = object : PluginHttpTransport {
                override suspend fun execute(request: PluginHttpRequest) = PluginHttpResponse(200, ByteArray(0), emptyMap()).also { sent += request }
                override suspend fun executeResolved(request: PluginHttpRequest, resolution: PluginHostResolution) = execute(request)
            },
            storage = storage,
            requestBuilder = PluginRequestBuilder(storage, nowEpochMillis = { 1_000L }),
            requestGate = PerHostRequestGate(PluginRateLimitProvider { PluginRateLimit(1, 0) }),
            nowEpochMillis = { 1_000L },
            policy = PluginNetworkPolicy(requestOrigins = setOf("https://cookie.example"), credentialOrigins = setOf("https://cookie.example")),
            // Account A signs out and B signs in while the host of A's request is looked up.
            hostResolver = PluginHostResolver {
                storage.clearCookies(9)
                storage.setCookie(9, PluginCookie("sid", "account-b", "cookie.example"))
                listOf("93.184.216.34")
            },
        )
        assertFailsWith<IllegalStateException> {
            client.execute(9, PluginHttpRequest("POST", "https://cookie.example/transfer", body = "amount=1".encodeToByteArray()))
        }
        assertTrue(sent.isEmpty(), "A's request is never sent with B's cookies")
    }

    @Test
    fun aPolicyThatSendsNoCredentialsNeverTouchesTheCookieSession() = runTest {
        val storage = object : PluginStorage by KeyValuePluginStorage(InMemoryPluginKeyValueStore()) {
            override suspend fun cookieSession(sourceId: Long): String = error("cookie storage unavailable")
        }
        val client = PluginNetworkClient(
            transport = object : PluginHttpTransport {
                override suspend fun execute(request: PluginHttpRequest) =
                    PluginHttpResponse(200, ByteArray(0), mapOf("Set-Cookie" to listOf("sid=x; Path=/")))
                override suspend fun executeResolved(request: PluginHttpRequest, resolution: PluginHostResolution) = execute(request)
            },
            storage = storage,
            requestBuilder = PluginRequestBuilder(storage, nowEpochMillis = { 1_000L }),
            requestGate = PerHostRequestGate(PluginRateLimitProvider { PluginRateLimit(1, 0) }),
            nowEpochMillis = { 1_000L },
            policy = PluginNetworkPolicy(requestOrigins = setOf("https://cookie.example"), credentialOrigins = emptySet()),
            hostResolver = PluginHostResolver { listOf("93.184.216.34") },
        )
        assertEquals(200, client.execute(9, PluginHttpRequest("GET", "https://cookie.example/page")).status)
    }

    @Test
    fun aFullJarsCleanupAfterASignOutLeavesTheNewSessionAlone() = runTest {
        val real = KeyValuePluginStorage(InMemoryPluginKeyValueStore())
        repeat(MAX_COOKIES_PER_SOURCE) { real.setCookie(9, PluginCookie("c$it", "1", "cookie.example")) }
        // The user signs out, and the new session stores a cookie that soon expires, just as this
        // response's cookie found the jar full and its cleanup begins.
        val signOutAtCleanup: suspend () -> Unit = {
            real.clearCookies(9)
            real.setCookie(9, PluginCookie("short", "1", "cookie.example", expiresAtEpochMillis = 500L))
        }
        val storage = object : PluginStorage by real {
            override suspend fun deleteExpiredCookies(sourceId: Long, nowEpochMillis: Long) {
                signOutAtCleanup()
                real.deleteExpiredCookies(sourceId, nowEpochMillis)
            }
            override suspend fun deleteExpiredCookiesInSession(sourceId: Long, session: String, nowEpochMillis: Long): Boolean {
                signOutAtCleanup()
                return real.deleteExpiredCookiesInSession(sourceId, session, nowEpochMillis)
            }
        }
        val client = client(storage) {
            PluginHttpResponse(200, ByteArray(0), mapOf("Set-Cookie" to listOf("one-more=1; Path=/")))
        }
        assertFailsWith<PluginCookieSessionChangedException> { client.execute(9, PluginHttpRequest("GET", "https://cookie.example/page")) }
        assertEquals(listOf("short"), real.getCookies(9).map { it.name }, "the new session's jar is left as it is")
    }

    @Test
    fun expiresDeletionTargetsOnlyTheMatchingCookiePath() = runTest {
        val storage = KeyValuePluginStorage(InMemoryPluginKeyValueStore())
        storage.setCookie(9, PluginCookie("sid", "root", "accounts.example", path = "/"))
        storage.setCookie(9, PluginCookie("sid", "account", "accounts.example", path = "/account"))
        val client = client(storage, now = 1_700_000_000_000L) {
            PluginHttpResponse(
                200,
                ByteArray(0),
                mapOf(
                    "Set-Cookie" to listOf(
                        "sid=; Path=/account; Expires=Thu, 01 Jan 1970 00:00:00 GMT",
                    ),
                ),
            )
        }

        client.execute(9, PluginHttpRequest("GET", "https://accounts.example/account/logout"))

        val remaining = storage.getCookies(9).single()
        assertEquals("root", remaining.value)
        assertEquals("/", remaining.path)
    }

    @Test
    fun maxAgeOverridesExpiresAndSaturatesWithoutOverflow() = runTest {
        val now = 1_700_000_000_000L
        val storage = KeyValuePluginStorage(InMemoryPluginKeyValueStore())
        storage.setCookie(4, PluginCookie("logout", "old", "cookie.example"))
        var responseHeaders = mapOf(
            "Set-Cookie" to listOf(
                "logout=gone; Expires=Wed, 01 Jan 2099 00:00:00 GMT; Max-Age=0",
                "long_lived=yes; Max-Age=999999999999999999999999999999999999",
            ),
        )
        val client = client(storage, now) { PluginHttpResponse(200, ByteArray(0), responseHeaders) }

        client.execute(4, PluginHttpRequest("GET", "https://cookie.example/path"))

        assertFalse(storage.getCookies(4).any { it.name == "logout" })
        assertEquals(Long.MAX_VALUE, assertNotNull(storage.getCookies(4).single { it.name == "long_lived" }.expiresAtEpochMillis))
    }

    @Test
    fun invalidOrPublicSuffixDomainsAreRejectedInsteadOfBecomingHostOnly() = runTest {
        suspend fun cookiesAfter(host: String, domain: String): List<PluginCookie> {
            val storage = KeyValuePluginStorage(InMemoryPluginKeyValueStore())
            val client = client(storage) {
                PluginHttpResponse(200, ByteArray(0), mapOf("Set-Cookie" to listOf("sid=x; Domain=$domain")))
            }
            client.execute(1, PluginHttpRequest("GET", "https://$host/path"))
            return storage.getCookies(1)
        }

        assertTrue(cookiesAfter("shop.example.com", "com").isEmpty())
        assertTrue(cookiesAfter("shop.co.uk", "co.uk").isEmpty())
        assertTrue(cookiesAfter("shop.example.com", "other.example").isEmpty())
        assertTrue(cookiesAfter("shop.example.com", "example.com.").isEmpty())
    }

    @Test
    fun longerCookiePathsAreSentBeforeShorterPaths() = runTest {
        val storage = KeyValuePluginStorage(InMemoryPluginKeyValueStore())
        storage.setCookie(2, PluginCookie("sid", "root", "paths.example", path = "/"))
        storage.setCookie(2, PluginCookie("sid", "account", "paths.example", path = "/account"))
        var captured: PluginHttpRequest? = null
        val client = client(storage) { request ->
            captured = request
            PluginHttpResponse(200, ByteArray(0))
        }

        client.execute(2, PluginHttpRequest("GET", "https://paths.example/account/profile"))

        assertEquals("sid=account; sid=root", assertNotNull(captured).headers["Cookie"])
    }

    @Test
    fun explicitCookieNameOverridesThePersistedJarWithoutDuplication() = runTest {
        val storage = KeyValuePluginStorage(InMemoryPluginKeyValueStore())
        storage.setCookie(12, PluginCookie("night", "stored", "cookie.example"))
        storage.setCookie(12, PluginCookie("cf_clearance", "clearance", "cookie.example"))

        val built = PluginRequestBuilder(storage).build(
            sourceId = 12,
            request = PluginHttpRequest(
                method = "GET",
                url = "https://cookie.example/reader",
                headers = mapOf("Cookie" to "night=1"),
            ),
        )

        assertEquals("night=1; cf_clearance=clearance", built.transportRequest.headers["Cookie"])
    }

    @Test
    fun requestBuilderNeverForwardsUriFragmentsToTransportOrProxy() = runTest {
        val storage = KeyValuePluginStorage(InMemoryPluginKeyValueStore())
        var routedTarget: String? = null
        val builder = PluginRequestBuilder(
            storage = storage,
            proxyResolver = PluginProxyResolver { _, targetUrl ->
                routedTarget = targetUrl
                PluginProxyRoute("https://proxy.example/fetch")
            },
        )

        val built = builder.build(
            sourceId = 5,
            request = PluginHttpRequest(
                "GET",
                "https://images.example/page.jpg?token=one#Referer=https%3A%2F%2Fsite.example%2F",
            ),
        )

        assertEquals("https://images.example/page.jpg?token=one", built.originalUrl.toString())
        assertEquals("https://images.example/page.jpg?token=one", routedTarget)
        assertEquals("https://proxy.example/fetch", built.transportRequest.url)
    }

    @Test
    fun oversizedResponseHeadersAreRejectedBeforePluginProcessing() = runTest {
        val client = client(KeyValuePluginStorage(InMemoryPluginKeyValueStore())) {
            PluginHttpResponse(
                200,
                ByteArray(0),
                mapOf("X-Attacker" to listOf("x".repeat(PLUGIN_NETWORK_MAX_RESPONSE_HEADER_VALUE_BYTES + 1))),
            )
        }

        assertFailsWith<IllegalArgumentException> {
            client.execute(1, PluginHttpRequest("GET", "https://site.example/resource"))
        }
    }

    @Test
    fun responseHeaderAndCookieCountsAreBounded() = runTest {
        val storage = KeyValuePluginStorage(InMemoryPluginKeyValueStore())
        var headers = (0..PLUGIN_NETWORK_MAX_RESPONSE_HEADER_FIELDS).associate { index ->
            "X-Test-$index" to listOf("value")
        }
        val client = client(storage) { PluginHttpResponse(200, ByteArray(0), headers) }

        assertFailsWith<IllegalArgumentException> {
            client.execute(1, PluginHttpRequest("GET", "https://site.example/resource"))
        }

        headers = mapOf(
            "Set-Cookie" to (0..PLUGIN_NETWORK_MAX_SET_COOKIE_HEADERS).map { index ->
                "cookie$index=value; Path=/"
            },
        )
        assertFailsWith<IllegalArgumentException> {
            client.execute(1, PluginHttpRequest("GET", "https://site.example/resource"))
        }
        assertTrue(storage.getCookies(1).isEmpty())
    }

    @Test
    fun contentLengthMustBeUniqueAndCanonical() {
        assertEquals(
            17L,
            mapOf("content-length" to listOf("17")).pluginDeclaredContentLength(),
        )
        listOf(
            listOf("17", "18"),
            listOf(""),
            listOf("+17"),
            listOf("-1"),
            listOf("17, 17"),
            listOf("18446744073709551616"),
        ).forEach { values ->
            assertFailsWith<IllegalArgumentException>(values.toString()) {
                mapOf("Content-Length" to values).pluginDeclaredContentLength()
            }
        }
    }

    @Test
    fun contentEncodingMustBeUniqueAndSupported() {
        assertEquals("gzip", mapOf("Content-Encoding" to listOf(" GZip ")).pluginContentEncoding())
        listOf(
            listOf("gzip", "identity"),
            listOf("gzip, br"),
            listOf("attacker-defined"),
        ).forEach { values ->
            assertFailsWith<IllegalArgumentException>(values.toString()) {
                mapOf("Content-Encoding" to values).pluginContentEncoding()
            }
        }
    }

    @Test
    fun ambiguousOrOversizedRedirectLocationIsRejected() = runTest {
        var headers = mapOf("Location" to listOf("/one", "/two"))
        val client = client(KeyValuePluginStorage(InMemoryPluginKeyValueStore())) {
            PluginHttpResponse(302, ByteArray(0), headers)
        }

        assertFailsWith<IllegalArgumentException> {
            client.execute(1, PluginHttpRequest("GET", "https://site.example/start"))
        }

        headers = mapOf(
            "Location" to listOf("/" + "a".repeat(PLUGIN_NETWORK_MAX_REDIRECT_LOCATION_BYTES)),
        )
        assertFailsWith<IllegalArgumentException> {
            client.execute(1, PluginHttpRequest("GET", "https://site.example/start"))
        }
    }

    @Test
    fun setCookieAttributeFanoutIsRejectedBeforeSplitting() = runTest {
        val storage = KeyValuePluginStorage(InMemoryPluginKeyValueStore())
        val excessiveAttributes = buildString {
            append("sid=value")
            repeat(33) { append("; ignored").append(it) }
        }
        val client = client(storage) {
            PluginHttpResponse(200, ByteArray(0), mapOf("Set-Cookie" to listOf(excessiveAttributes)))
        }

        client.execute(1, PluginHttpRequest("GET", "https://site.example/resource"))

        assertTrue(storage.getCookies(1).isEmpty())
    }

    @Test
    fun policyResponseBudgetReachesEveryRedirectHop() = runTest {
        val seenLimits = mutableListOf<Int>()
        val storage = KeyValuePluginStorage(InMemoryPluginKeyValueStore())
        val transport = object : PluginHttpTransport {
            override suspend fun execute(request: PluginHttpRequest): PluginHttpResponse =
                error("resolved transport expected")

            override suspend fun executeResolved(
                request: PluginHttpRequest,
                resolution: PluginHostResolution,
            ): PluginHttpResponse {
                seenLimits += request.maxResponseBytes
                return if (seenLimits.size == 1) {
                    PluginHttpResponse(302, ByteArray(0), mapOf("Location" to listOf("/final")))
                } else {
                    PluginHttpResponse(200, "ok".encodeToByteArray())
                }
            }
        }
        val client = PluginNetworkClient(
            transport = transport,
            storage = storage,
            policy = PluginNetworkPolicy(
                requestOrigins = setOf("https://site.example"),
                maxResponseBytes = 1_024,
            ),
            hostResolver = PluginHostResolver { listOf("93.184.216.34") },
        )

        assertEquals(
            "ok",
            client.execute(
                1,
                PluginHttpRequest(
                    "GET",
                    "https://site.example/start",
                    maxResponseBytes = 127,
                ),
            ).bodyText(),
        )
        assertEquals(listOf(127, 127), seenLimits)
    }

    @Test
    fun policyNarrowsRequestBudgetBeforeCustomTransport() = runTest {
        var seenLimit = 0
        val storage = KeyValuePluginStorage(InMemoryPluginKeyValueStore())
        val client = PluginNetworkClient(
            transport = object : PluginHttpTransport {
                override suspend fun execute(request: PluginHttpRequest): PluginHttpResponse =
                    error("resolved transport expected")

                override suspend fun executeResolved(
                    request: PluginHttpRequest,
                    resolution: PluginHostResolution,
                ): PluginHttpResponse {
                    seenLimit = request.maxResponseBytes
                    return PluginHttpResponse(200, ByteArray(request.maxResponseBytes + 1))
                }
            },
            storage = storage,
            policy = PluginNetworkPolicy(
                requestOrigins = setOf("https://site.example"),
                maxResponseBytes = 64,
            ),
            hostResolver = PluginHostResolver { listOf("93.184.216.34") },
        )

        assertFailsWith<IllegalArgumentException> {
            client.execute(1, PluginHttpRequest("GET", "https://site.example/resource"))
        }
        assertEquals(64, seenLimit)
    }

    private fun client(
        storage: PluginStorage,
        now: Long = 1_000L,
        gate: PerHostRequestGate = PerHostRequestGate(PluginRateLimitProvider { PluginRateLimit(1, 0) }),
        credentialsEnabled: Boolean = true,
        transport: suspend (PluginHttpRequest) -> PluginHttpResponse,
    ): PluginNetworkClient = PluginNetworkClient(
        credentialsEnabled = credentialsEnabled,
        transport = object : PluginHttpTransport {
            override suspend fun execute(request: PluginHttpRequest): PluginHttpResponse = transport(request)

            override suspend fun executeResolved(
                request: PluginHttpRequest,
                resolution: PluginHostResolution,
            ): PluginHttpResponse = transport(request)
        },
        storage = storage,
        requestBuilder = PluginRequestBuilder(storage, nowEpochMillis = { now }),
        requestGate = gate,
        nowEpochMillis = { now },
        policy = PluginNetworkPolicy(
            requestOrigins = setOf(
                "https://origin.example",
                "https://evil.example",
                "https://same.example",
                "https://site.example",
                "https://accounts.example",
                "https://cookie.example",
                "https://paths.example",
                "https://shop.example.com",
                "https://shop.co.uk",
            ),
            credentialOrigins = setOf(
                "https://origin.example",
                "https://same.example",
                "https://site.example",
                "https://accounts.example",
                "https://cookie.example",
                "https://paths.example",
            ),
        ),
        hostResolver = PluginHostResolver { listOf("93.184.216.34") },
    )
}
