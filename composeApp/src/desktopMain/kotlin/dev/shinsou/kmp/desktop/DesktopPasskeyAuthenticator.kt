package dev.shinsou.kmp.desktop

import dev.shinsou.kmp.sync.v3.passkey.AuthCodeResult
import dev.shinsou.kmp.sync.v3.passkey.PasskeyAuthRequest
import dev.shinsou.kmp.sync.v3.passkey.PasskeyAuthenticator
import dev.shinsou.kmp.sync.v3.passkey.PasskeyCancelledException
import dev.shinsou.kmp.sync.v3.passkey.PasskeyException
import dev.shinsou.kmp.sync.v3.passkey.PasskeyFailure
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI

/**
 * Passkey 的瀏覽器交接（桌面，ADR-0015 §6.6、RFC 8252）：在 127.0.0.1 開一個隨機埠的一次性 HTTP
 * 監聽，`redirect_uri` 為 `http://127.0.0.1:<port>/callback`，用系統瀏覽器開啟 `/app-auth`，
 * 收到帶 `code` 與正確 `state` 的回呼後立刻關閉監聽。最多等 [timeoutMillis]（預設 5 分鐘）。
 *
 * 用純 `java.net.ServerSocket` 而不是 `com.sun.net.httpserver`：打包後的執行環境不必多帶一個 JDK 模組。
 */
internal class DesktopPasskeyAuthenticator(
    private val openBrowser: (String) -> Boolean = ::openInSystemBrowser,
    private val timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS,
    private val canOpenBrowser: () -> Boolean = ::systemBrowserAvailable,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clientTimeoutMillis: Long = CLIENT_TIMEOUT_MILLIS,
) : PasskeyAuthenticator {
    override val supported: Boolean get() = canOpenBrowser()

    override suspend fun authorize(request: PasskeyAuthRequest): AuthCodeResult = withContext(ioDispatcher) {
        // 只綁迴路介面：區網上的其他機器連不到。
        ServerSocket(0, BACKLOG, InetAddress.getByName(LOOPBACK)).use { server ->
            server.soTimeout = POLL_MILLIS
            val redirectUri = "http://$LOOPBACK:${server.localPort}$CALLBACK_PATH"
            if (!openBrowser(request.urlFor(redirectUri))) {
                throw PasskeyException(PasskeyFailure.Unavailable, "The system browser could not be opened")
            }
            val deadline = System.nanoTime() + timeoutMillis * NANOS_PER_MILLI
            waitForCallback(server, request.state, redirectUri, deadline)
        }
    }

    /** 一直接受連線直到收到正確的回呼、取消或逾時；監聽用輪詢，才能隨時回應協程的取消。 */
    private suspend fun waitForCallback(server: ServerSocket, state: String, redirectUri: String, deadline: Long): AuthCodeResult {
        while (true) {
            currentCoroutineContext().ensureActive()
            if (expired(deadline)) throw timeout()
            val client = acceptOrNull(server) ?: continue
            val result = client.use { answer(it, state, redirectUri, deadline) }
            // 慢速連線讀完時整體期限可能已到：逾時就不接受這個結果。
            if (result != null) {
                if (expired(deadline)) throw timeout()
                return result
            }
        }
    }

    private fun expired(deadline: Long): Boolean = System.nanoTime() - deadline >= 0

    private fun timeout() = PasskeyException(PasskeyFailure.Timeout, "The browser did not answer in time")

    private fun acceptOrNull(server: ServerSocket): Socket? = try {
        server.accept()
    } catch (ignored: SocketTimeoutException) {
        null // 輪詢的空檔：回去檢查取消與逾時
    }

    /** 回答一個連線；回呼成功回傳結果，其他請求（favicon、state 不對、壞請求）回應後回 null 繼續等。 */
    private fun answer(client: Socket, state: String, redirectUri: String, deadline: Long): AuthCodeResult? =
        when (val read = readRequestLine(client, deadline)) {
        RequestLine.Unreadable -> null
        RequestLine.TooLong -> null.also { rejectOversized(client) }
        is RequestLine.Line -> route(client, read.text, state, redirectUri)
    }

    private fun route(client: Socket, line: String, state: String, redirectUri: String): AuthCodeResult? {
        val parts = line.split(' ')
        val target = parts.getOrElse(1) { "" }
        // method 與 path 都要精確相等：`/callbackx`、`/callback/`、`POST /callback` 都不是回呼。
        return when {
            parts.size != REQUEST_LINE_PARTS || !parts[2].startsWith("HTTP/") -> null.also { respond(client, BAD_REQUEST, "") }
            target.substringBefore('?') != CALLBACK_PATH -> null.also { respond(client, NOT_FOUND, "") }
            parts[0] != "GET" -> null.also { respond(client, METHOD_NOT_ALLOWED, "") }
            else -> callback(client, target.substringAfter('?', ""), state, redirectUri)
        }
    }

    private fun callback(client: Socket, rawQuery: String, state: String, redirectUri: String): AuthCodeResult? {
        // 壞的 percent-encoding 回 400 並繼續等正確的回呼，不讓例外中止整個流程。
        val query = runCatching { parseQuery(rawQuery) }.getOrNull()
        return when {
            query == null -> null.also { respond(client, BAD_REQUEST, "") }
            query["state"] != state -> null.also { respond(client, BAD_REQUEST, "") }
            else -> finish(client, query, state, redirectUri)
        }
    }

    private sealed interface RequestLine {
        data class Line(val text: String) : RequestLine
        data object TooLong : RequestLine
        data object Unreadable : RequestLine
    }

    /**
     * 讀請求行（到 `\n` 為止，最多 [MAX_REQUEST_LINE_BYTES]）。整個連線有總期限 [clientTimeoutMillis]，
     * 且不得晚於整體流程期限 [flowDeadline]（取較早者），一個位元組一個位元組慢慢送的連線也撐不過它。
     */
    private fun readRequestLine(client: Socket, flowDeadline: Long): RequestLine {
        val clientDeadline = System.nanoTime() + clientTimeoutMillis * NANOS_PER_MILLI
        val deadline = if (flowDeadline - clientDeadline < 0) flowDeadline else clientDeadline
        val buffer = java.io.ByteArrayOutputStream()
        return try {
            val input = client.getInputStream()
            var result: RequestLine? = null
            while (result == null) {
                val remainingMillis = (deadline - System.nanoTime()) / NANOS_PER_MILLI
                client.soTimeout = remainingMillis.coerceAtLeast(1).toInt()
                val next = if (remainingMillis <= 0) -1 else input.read()
                result = when {
                    next < 0 -> RequestLine.Unreadable
                    next == '\n'.code -> RequestLine.Line(buffer.toString(Charsets.ISO_8859_1).trimEnd('\r'))
                    buffer.size() >= MAX_REQUEST_LINE_BYTES -> RequestLine.TooLong
                    else -> null.also { buffer.write(next) }
                }
            }
            result
        } catch (ignored: java.io.IOException) {
            RequestLine.Unreadable // 逾時或斷線
        }
    }

    /**
     * 回 414 後把還沒讀的資料讀掉再關，避免 RST 讓瀏覽器收不到回應。
     * 有兩個上限、先到者為準：位元組數 [MAX_DRAIN_BYTES] 與絕對期限 [DRAIN_DEADLINE_MILLIS]，
     * 慢速滴送資料的連線拖不住後面的正確回呼。
     */
    private fun rejectOversized(client: Socket) {
        respond(client, URI_TOO_LONG, "")
        runCatching {
            client.shutdownOutput()
            val deadline = System.nanoTime() + DRAIN_DEADLINE_MILLIS * NANOS_PER_MILLI
            val input = client.getInputStream()
            val scratch = ByteArray(DRAIN_CHUNK)
            var left = MAX_DRAIN_BYTES
            var n = 0
            while (left > 0 && n >= 0) {
                val remainingMillis = (deadline - System.nanoTime()) / NANOS_PER_MILLI
                // 單次讀取逾時不得超過剩餘期限；期限到了就結束。
                client.soTimeout = minOf(remainingMillis, DRAIN_TIMEOUT_MILLIS.toLong()).toInt().coerceAtLeast(1)
                n = if (remainingMillis <= 0) -1 else input.read(scratch)
                left -= n.coerceAtLeast(0)
            }
        }
    }

    private fun finish(client: Socket, query: Map<String, String>, state: String, redirectUri: String): AuthCodeResult {
        val code = query["code"]
        return when {
            code != null -> {
                respond(client, OK, page("完成，可以關閉此頁", "已回到 Shinsou X。"))
                AuthCodeResult(code, state, redirectUri)
            }
            query["error"] != null -> {
                respond(client, OK, page("已取消", "可以關閉此頁。"))
                throw PasskeyCancelledException()
            }
            else -> {
                respond(client, BAD_REQUEST, "")
                throw PasskeyException(PasskeyFailure.Protocol, "The callback carried no code")
            }
        }
    }

    private fun respond(client: Socket, status: String, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 $status\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${bytes.size}\r\n" +
            "Cache-Control: no-store\r\nReferrer-Policy: no-referrer\r\nConnection: close\r\n\r\n"
        runCatching {
            client.getOutputStream().apply {
                write(head.toByteArray(Charsets.ISO_8859_1))
                write(bytes)
                flush()
            }
        }
    }

    private fun page(title: String, detail: String): String =
        "<!doctype html><html lang=\"zh-Hant\"><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width\">" +
            "<title>$title</title></head><body style=\"font-family:sans-serif;text-align:center;margin-top:20vh\">" +
            "<h1>$title</h1><p>$detail</p></body></html>"

    private fun parseQuery(query: String): Map<String, String> = query.split('&').mapNotNull { pair ->
        val index = pair.indexOf('=')
        if (index <= 0) null else percentDecode(pair.substring(0, index)) to percentDecode(pair.substring(index + 1))
    }.toMap()

    /**
     * `application/x-www-form-urlencoded` 嚴格解碼（`+` 是空白），比照 PasskeyCallbackLink：
     * `%` 後不是兩位十六進位、或結果不是合法 UTF-8（例如 `%ff%fe`）就丟例外，呼叫端回 400。
     */
    private fun percentDecode(text: String): String {
        val bytes = java.io.ByteArrayOutputStream()
        var i = 0
        while (i < text.length) {
            when (text[i]) {
                '%' -> {
                    val hi = text.getOrNull(i + 1)?.digitToIntOrNull(HEX)
                    val lo = text.getOrNull(i + 2)?.digitToIntOrNull(HEX)
                    require(hi != null && lo != null) { "Bad percent-encoding" }
                    bytes.write(hi * HEX + lo)
                    i += 3
                }
                '+' -> { bytes.write(' '.code); i++ }
                else -> {
                    // 一整段字面字元一起編碼，補充平面字元（代理對）才不會被拆開。
                    var end = i
                    while (end < text.length && text[end] != '%' && text[end] != '+') end++
                    bytes.write(text.substring(i, end).toByteArray(Charsets.UTF_8))
                    i = end
                }
            }
        }
        // REPORT：非法位元組序列丟 CharacterCodingException，而不是換成替代字元。
        return Charsets.UTF_8.newDecoder()
            .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
            .decode(java.nio.ByteBuffer.wrap(bytes.toByteArray()))
            .toString()
    }

    internal companion object {
        const val DEFAULT_TIMEOUT_MILLIS = 5 * 60_000L
        private const val LOOPBACK = "127.0.0.1"
        private const val CALLBACK_PATH = "/callback"
        private const val POLL_MILLIS = 250
        /** 單一連線送完請求行的總期限。 */
        const val CLIENT_TIMEOUT_MILLIS = 2_000L

        /** 請求行（`GET /callback?… HTTP/1.1`，含結尾的 `\r`）的長度上限。 */
        const val MAX_REQUEST_LINE_BYTES = 8 * 1024
        private const val REQUEST_LINE_PARTS = 3

        /** 佇列要容得下幾個卡住的連線，正確的回呼連線才不會因為 backlog 滿了被丟掉。 */
        private const val BACKLOG = 16
        private const val DRAIN_TIMEOUT_MILLIS = 200

        /** 414 後清理剩餘資料的絕對期限。 */
        const val DRAIN_DEADLINE_MILLIS = 1_000L
        private const val HEX = 16
        private const val DRAIN_CHUNK = 4096
        private const val MAX_DRAIN_BYTES = 64 * 1024
        private const val NANOS_PER_MILLI = 1_000_000L
        private const val OK = "200 OK"
        private const val BAD_REQUEST = "400 Bad Request"
        private const val NOT_FOUND = "404 Not Found"
        private const val METHOD_NOT_ALLOWED = "405 Method Not Allowed"
        private const val URI_TOO_LONG = "414 URI Too Long"
    }
}

private fun systemBrowserAvailable(): Boolean = runCatching {
    java.awt.Desktop.isDesktopSupported() && java.awt.Desktop.getDesktop().isSupported(java.awt.Desktop.Action.BROWSE)
}.getOrDefault(false)

private fun openInSystemBrowser(url: String): Boolean = runCatching {
    java.awt.Desktop.getDesktop().browse(URI(url))
    true
}.getOrDefault(false)
