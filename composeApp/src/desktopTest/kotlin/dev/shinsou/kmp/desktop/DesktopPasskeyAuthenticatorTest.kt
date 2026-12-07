package dev.shinsou.kmp.desktop

import dev.shinsou.kmp.sync.v3.passkey.PasskeyAuthRequest
import dev.shinsou.kmp.sync.v3.passkey.PasskeyCancelledException
import dev.shinsou.kmp.sync.v3.passkey.PasskeyDevice
import dev.shinsou.kmp.sync.v3.passkey.PasskeyException
import dev.shinsou.kmp.sync.v3.passkey.PasskeyFailure
import dev.shinsou.kmp.sync.v3.passkey.PasskeyIntent
import io.ktor.http.Url
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** ADR-0015 §6.6: the desktop hand-off's one-shot loopback listener, against a real socket. */
class DesktopPasskeyAuthenticatorTest {
    private val request = PasskeyAuthRequest(
        authorizeUrl = "https://sync.example.com/app-auth",
        intent = PasskeyIntent.Login,
        device = PasskeyDevice("Desk", "desktop", "1.0"),
        codeChallenge = "c".repeat(43),
        state = "the-state",
        epk = null,
    )

    /** The "browser": records the URL it was told to open and then calls the listener back with [paths]. */
    private class Browser(private val visits: (redirectUri: String) -> List<String>) : (String) -> Boolean {
        @Volatile var openedUrl: String? = null
        @Volatile var redirectUri: String? = null
        val answers = mutableListOf<Pair<Int, String>>()

        override fun invoke(url: String): Boolean {
            openedUrl = url
            val redirect = Url(url).parameters["redirect_uri"].orEmpty()
            redirectUri = redirect
            thread(isDaemon = true) {
                Thread.sleep(50)
                visits(redirect).forEach { path ->
                    val connection = URI(redirect.substringBefore("/callback") + path).toURL().openConnection() as HttpURLConnection
                    val status = connection.responseCode
                    val body = (if (status < 400) connection.inputStream else connection.errorStream)?.readBytes()?.decodeToString().orEmpty()
                    synchronized(answers) { answers += status to body }
                }
            }
            return true
        }
    }

    private fun portOpen(redirectUri: String): Boolean {
        val port = Url(redirectUri).port
        return try {
            Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 500) }
            true
        } catch (ignored: java.io.IOException) {
            false
        }
    }

    @Test
    fun aCallbackWithTheStateYieldsTheCodeAndClosesTheListener() = runBlocking<Unit> {
        val browser = Browser { listOf("/callback?code=abc123&state=the-state") }
        val result = DesktopPasskeyAuthenticator(openBrowser = browser).authorize(request)

        assertEquals("abc123", result.code)
        assertEquals("the-state", result.state)
        val redirect = browser.redirectUri.orEmpty()
        assertEquals(redirect, result.redirectUri)
        assertTrue(Regex("^http://127\\.0\\.0\\.1:[0-9]{4,5}/callback$").matches(redirect), redirect)
        assertTrue(Url(redirect).port >= 1024, "the server's whitelist needs 1024-65535")
        val url = Url(browser.openedUrl.orEmpty())
        assertEquals("/app-auth", url.encodedPath)
        assertEquals("login", url.parameters["intent"])
        assertEquals("the-state", url.parameters["state"])
        Thread.sleep(150)
        synchronized(browser.answers) {
            assertEquals(200, browser.answers.single().first)
            assertTrue("可以關閉此頁" in browser.answers.single().second)
        }
        assertFalse(portOpen(redirect), "single-shot: the listener is closed")
    }

    @Test
    fun strayRequestsAndAWrongStateAreIgnoredWhileWaiting() = runBlocking<Unit> {
        val browser = Browser { listOf("/favicon.ico", "/callback?code=evil&state=wrong", "/callback?code=good&state=the-state") }
        val result = DesktopPasskeyAuthenticator(openBrowser = browser).authorize(request)
        assertEquals("good", result.code)
        Thread.sleep(150)
        synchronized(browser.answers) { assertEquals(listOf(404, 400, 200), browser.answers.map { it.first }) }
    }

    @Test
    fun anErrorCallbackIsACancellation() = runBlocking<Unit> {
        val browser = Browser { listOf("/callback?error=access_denied&state=the-state") }
        assertFailsWith<PasskeyCancelledException> { DesktopPasskeyAuthenticator(openBrowser = browser).authorize(request) }
        assertFalse(portOpen(browser.redirectUri.orEmpty()))
    }

    @Test
    fun noCallbackTimesOutAndClosesTheListener() = runBlocking<Unit> {
        val browser = Browser { emptyList() }
        val failure = assertFailsWith<PasskeyException> {
            DesktopPasskeyAuthenticator(openBrowser = browser, timeoutMillis = 400).authorize(request)
        }
        assertEquals(PasskeyFailure.Timeout, failure.failure)
        assertFalse(portOpen(browser.redirectUri.orEmpty()))
    }

    @Test
    fun cancellingTheCallerClosesTheListener() = runBlocking<Unit> {
        val browser = Browser { emptyList() }
        val job = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            DesktopPasskeyAuthenticator(openBrowser = browser).authorize(request)
        }
        withContext(Dispatchers.IO) { while (browser.redirectUri == null) Thread.sleep(10) }
        assertTrue(portOpen(browser.redirectUri.orEmpty()), "waiting")
        job.cancelAndJoin()
        assertFalse(portOpen(browser.redirectUri.orEmpty()))
    }

    @Test
    fun aSlowConnectionCannotOutliveTheOverallDeadline() = runBlocking<Unit> {
        // 單連線期限（5 秒）遠長於整體期限（600ms）：慢連線的讀取期限須被整體期限截斷，
        // 且整體期限過後才送完的合法回呼不得被接受。
        val slow = Scripted { port ->
            Socket("127.0.0.1", port).use { socket ->
                socket.getOutputStream().apply { write("GET /callback?code=late".toByteArray()); flush() }
                Thread.sleep(1_200)
                runCatching {
                    socket.getOutputStream().apply { write("&state=the-state HTTP/1.1\r\n\r\n".toByteArray()); flush() }
                }
            }
        }
        val started = System.nanoTime()
        val failure = assertFailsWith<PasskeyException> {
            DesktopPasskeyAuthenticator(openBrowser = slow, timeoutMillis = 600, clientTimeoutMillis = 5_000).authorize(request)
        }
        assertEquals(PasskeyFailure.Timeout, failure.failure)
        assertTrue((System.nanoTime() - started) / 1_000_000 < 1_100, "逾時應在整體期限附近，而不是等單連線期限")
        assertFalse(portOpen(slow.redirectUri.orEmpty()))
    }

    @Test
    fun aBrowserThatCannotOpenIsUnavailable() = runBlocking<Unit> {
        var opened: String? = null
        val failure = assertFailsWith<PasskeyException> {
            DesktopPasskeyAuthenticator(openBrowser = { opened = it; false }).authorize(request)
        }
        assertEquals(PasskeyFailure.Unavailable, failure.failure)
        assertFalse(portOpen(Url(opened.orEmpty()).parameters["redirect_uri"].orEmpty()))
    }

    @Test
    fun supportFollowsTheSystemBrowser() {
        assertTrue(DesktopPasskeyAuthenticator(canOpenBrowser = { true }).supported)
        assertFalse(DesktopPasskeyAuthenticator(canOpenBrowser = { false }).supported)
    }

    // ---- 強化：請求行上限、讀取期限、精確比對、壞的 percent-encoding ----

    /** 「瀏覽器」：先照 [script] 對監聽埠做事，最後再正常打一次 [GOOD]。 */
    private class Scripted(private val script: (port: Int) -> Unit) : (String) -> Boolean {
        @Volatile var redirectUri: String? = null

        override fun invoke(url: String): Boolean {
            val redirect = Url(url).parameters["redirect_uri"].orEmpty()
            redirectUri = redirect
            thread(isDaemon = true) {
                Thread.sleep(50)
                script(Url(redirect).port)
                URI(redirect.substringBefore("/callback") + GOOD).toURL().openConnection().getInputStream().readBytes()
            }
            return true
        }
    }

    /** 送出 [raw]（可分段、可不送完），讀回狀態行；對方不回應或重設連線回傳 null。 */
    private fun rawStatus(port: Int, raw: String, keepOpen: Boolean = false): String? = runCatching {
        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 3_000
            socket.getOutputStream().apply { write(raw.toByteArray(Charsets.ISO_8859_1)); flush() }
            if (keepOpen) return@runCatching null
            socket.getInputStream().bufferedReader(Charsets.ISO_8859_1).readLine()
        }
    }.getOrNull()

    @Test
    fun anOversizedRequestLineIsRejectedAndTheRealCallbackStillWorks() = runBlocking<Unit> {
        var status: String? = null
        val browser = Scripted { port ->
            status = rawStatus(port, "GET /callback?junk=" + "a".repeat(20_000) + " HTTP/1.1\r\n\r\n")
        }
        val result = DesktopPasskeyAuthenticator(openBrowser = browser).authorize(request)
        assertEquals("good", result.code)
        assertTrue(status.orEmpty().contains("414"), "got $status")
    }

    @Test
    fun aRequestLineAtTheLimitIsStillRead() = runBlocking<Unit> {
        val padding = "a".repeat(DesktopPasskeyAuthenticator.MAX_REQUEST_LINE_BYTES - "GET /callback?x= HTTP/1.1".length - 1) // 含結尾 \r
        var status: String? = null
        val browser = Scripted { port -> status = rawStatus(port, "GET /callback?x=$padding HTTP/1.1\r\n\r\n") }
        DesktopPasskeyAuthenticator(openBrowser = browser).authorize(request)
        assertTrue(status.orEmpty().contains("400"), "state missing -> 400, not 414: $status")
    }

    @Test
    fun aConnectionThatNeverFinishesDoesNotBlockTheRealCallback() = runBlocking<Unit> {
        val held = mutableListOf<Socket>()
        val browser = Scripted { port ->
            // 一個什麼都不送、一個只送半行，都不關閉。
            held += Socket("127.0.0.1", port)
            held += Socket("127.0.0.1", port).also { it.getOutputStream().apply { write("GET /callback?code=ev".toByteArray()); flush() } }
        }
        try {
            val result = DesktopPasskeyAuthenticator(openBrowser = browser, clientTimeoutMillis = 300).authorize(request)
            assertEquals("good", result.code)
        } finally {
            held.forEach { runCatching { it.close() } }
        }
    }

    @Test
    fun aDripFeedingConnectionIsCutOffByTheTotalDeadline() = runBlocking<Unit> {
        val browser = Scripted { port ->
            Socket("127.0.0.1", port).use { socket ->
                // 每 100ms 送一個位元組、永遠不送換行：每次讀取都不逾時，只有總期限能擋。
                runCatching { repeat(40) { socket.getOutputStream().apply { write('a'.code); flush() }; Thread.sleep(100) } }
            }
        }
        val started = System.nanoTime()
        val result = DesktopPasskeyAuthenticator(openBrowser = browser, clientTimeoutMillis = 400).authorize(request)
        assertEquals("good", result.code)
        assertTrue((System.nanoTime() - started) / 1_000_000 < 3_000, "the drip feeder was cut off at the total deadline")
    }

    @Test
    fun badPercentEncodingGets400AndTheFlowKeepsWaiting() = runBlocking<Unit> {
        val statuses = mutableListOf<String?>()
        val browser = Scripted { port ->
            for (bad in listOf("%zz", "%", "%4")) {
                statuses += rawStatus(port, "GET /callback?code=$bad&state=the-state HTTP/1.1\r\n\r\n")
            }
            statuses += rawStatus(port, "GET /callback?state=%GG&code=x HTTP/1.1\r\n\r\n")
        }
        val result = DesktopPasskeyAuthenticator(openBrowser = browser).authorize(request)
        assertEquals("good", result.code)
        assertEquals(4, statuses.size)
        statuses.forEach { assertTrue(it.orEmpty().contains("400"), "$statuses") }
    }

    @Test
    fun invalidUtf8PercentEncodingGets400AndTheFlowKeepsWaiting() = runBlocking<Unit> {
        val statuses = mutableListOf<String?>()
        val browser = Scripted { port ->
            statuses += rawStatus(port, "GET /callback?code=%ff%fe&state=the-state HTTP/1.1\r\n\r\n")
            statuses += rawStatus(port, "GET /callback?state=the-state&code=%c3%28 HTTP/1.1\r\n\r\n")
        }
        val result = DesktopPasskeyAuthenticator(openBrowser = browser).authorize(request)
        assertEquals("good", result.code)
        assertEquals(2, statuses.size)
        statuses.forEach { assertTrue(it.orEmpty().contains("400"), "$statuses") }
    }

    @Test
    fun aSlowOversizedConnectionDoesNotHoldUpTheRealCallback() = runBlocking<Unit> {
        val browser = Scripted { port ->
            // 先送超長請求行觸發 414，之後每 100ms 滴一個位元組：只有絕對期限能讓清理結束。
            // 滴送在另一條執行緒，腳本本身立刻結束、接著送正確回呼。
            thread(isDaemon = true) {
                Socket("127.0.0.1", port).use { socket ->
                    runCatching {
                        socket.getOutputStream().apply { write(("GET /callback?junk=" + "a".repeat(20_000)).toByteArray()); flush() }
                        repeat(60) { socket.getOutputStream().apply { write('a'.code); flush() }; Thread.sleep(100) }
                    }
                }
            }
            Thread.sleep(100)
        }
        val started = System.nanoTime()
        val result = DesktopPasskeyAuthenticator(openBrowser = browser).authorize(request)
        assertEquals("good", result.code)
        assertTrue((System.nanoTime() - started) / 1_000_000 < 4_000, "the 414 drain was cut off at its deadline")
    }

    @Test
    fun onlyAnExactGetCallbackCanFinishTheFlow() = runBlocking<Unit> {
        val query = "code=evil&state=the-state"
        val cases = mapOf(
            "POST /callback?$query HTTP/1.1" to "405",
            "PUT /callback?$query HTTP/1.1" to "405",
            "GET /callbackx?$query HTTP/1.1" to "404",
            "GET /callback/?$query HTTP/1.1" to "404",
            "GET /Callback?$query HTTP/1.1" to "404",
            "GET /other/callback?$query HTTP/1.1" to "404",
            "GET //callback?$query HTTP/1.1" to "404",
            "get /callback?$query HTTP/1.1" to "405",
            "GET /callback?$query" to "400",
            "GARBAGE" to "400",
        )
        val statuses = mutableMapOf<String, String?>()
        val browser = Scripted { port -> cases.keys.forEach { line -> statuses[line] = rawStatus(port, "$line\r\n\r\n") } }
        val result = DesktopPasskeyAuthenticator(openBrowser = browser).authorize(request)
        assertEquals("good", result.code, "none of the lookalikes ended the flow")
        cases.forEach { (line, expected) -> assertTrue(statuses[line].orEmpty().contains(expected), "$line -> ${statuses[line]}") }
    }

    private companion object {
        const val GOOD = "/callback?code=good&state=the-state"
    }
}
