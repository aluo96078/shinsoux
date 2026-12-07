package dev.shinsou.kmp.network

import dev.shinsou.kmp.network.okhttp.OneShotRequestBody
import dev.shinsou.kmp.network.okhttp.configureRefreshOkHttp
import io.ktor.client.request.post
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import io.ktor.client.request.setBody
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** One send of the refresh state machine is exactly one POST on the wire: no repeat after a dropped connection, no redirect followed. */
class RefreshHttpClientTest {
    private class Wire(private val answer: (java.net.Socket) -> Unit) : AutoCloseable {
        val server = ServerSocket(0)
        val requests = CopyOnWriteArrayList<String>()
        private val worker = thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                runCatching {
                    val reader = socket.getInputStream().bufferedReader()
                    requests += reader.readLine().orEmpty()
                    drain(reader)
                    answer(socket)
                }
                runCatching { socket.close() }
            }
        }
        val url get() = "http://127.0.0.1:${server.localPort}/api/v1/auth/refresh"
        override fun close() { server.close(); worker.interrupt() }
    }

    @Test
    fun aDroppedConnectionIsNotRepeatedByTheTransport() = runBlocking<Unit> {
        Wire { /* closes without answering */ }.use { wire ->
            val client = createRefreshHttpClient()
            val failure = runCatching { client.post(wire.url) { setBody("{}") } }.exceptionOrNull()
            assertTrue(failure != null, "the request failed")
            Thread.sleep(300)
            assertEquals(1, wire.requests.size, "exactly one POST reached the server: ${wire.requests}")
            client.close()
        }
    }

    @Test
    fun aRedirectIsNotFollowed() = runBlocking<Unit> {
        Wire { socket ->
            socket.getOutputStream().write("HTTP/1.1 307 Temporary Redirect\r\nLocation: /elsewhere\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
        }.use { wire ->
            val client = createRefreshHttpClient()
            val response = client.post(wire.url) { setBody("{}") }
            assertEquals(HttpStatusCode.TemporaryRedirect, response.status)
            Thread.sleep(200)
            assertEquals(1, wire.requests.size)
            client.close()
        }
    }
}

/** The Android transport's OkHttp settings (compiled on the JVM): a `503` with `Retry-After: 0` and a dropped connection are one POST each. */
class RefreshOkHttpTest {
    private class Wire(private val answer: (java.net.Socket) -> Unit) : AutoCloseable {
        val server = ServerSocket(0)
        val requests = CopyOnWriteArrayList<String>()
        private val worker = thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                runCatching {
                    val reader = socket.getInputStream().bufferedReader()
                    requests += reader.readLine().orEmpty()
                    drain(reader)
                    answer(socket)
                }
                runCatching { socket.close() }
            }
        }
        val url get() = "http://127.0.0.1:${server.localPort}/api/v1/auth/refresh"
        override fun close() { server.close(); worker.interrupt() }
    }

    private fun client() = configureRefreshOkHttp(okhttp3.OkHttpClient.Builder()).build()

    private fun post(url: String) = okhttp3.Request.Builder().url(url)
        .post("{}".toRequestBody("application/json".toMediaType())).build()

    @Test
    fun a503WithRetryAfterZeroIsNotSentAgainAndTheRawAnswerComesBack() {
        Wire { socket ->
            socket.getOutputStream().write("HTTP/1.1 503 Service Unavailable\r\nRetry-After: 0\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
        }.use { wire ->
            val response = client().newCall(post(wire.url)).execute()
            assertEquals(503, response.code)
            response.close()
            Thread.sleep(300)
            assertEquals(1, wire.requests.size, "exactly one POST: ${wire.requests}")
        }
    }

    @Test
    fun aDroppedConnectionIsOnePostToo() {
        Wire { /* closes without answering */ }.use { wire ->
            val failure = runCatching { client().newCall(post(wire.url)).execute().close() }.exceptionOrNull()
            assertTrue(failure != null)
            Thread.sleep(300)
            assertEquals(1, wire.requests.size, "${wire.requests}")
        }
    }

    @Test
    fun theBodyIsOneShot() {
        val body = OneShotRequestBody("x".toRequestBody(null))
        assertTrue(body.isOneShot())
    }
}

/** Reads the rest of the request (headers and the body the client announced), so that closing the socket afterwards is not a reset of unread data. */
private fun drain(reader: java.io.BufferedReader) {
    var length = 0
    while (true) {
        val line = reader.readLine() ?: return
        if (line.isEmpty()) break
        if (line.startsWith("content-length:", ignoreCase = true)) length = line.substringAfter(':').trim().toIntOrNull() ?: 0
    }
    repeat(length) { if (reader.read() < 0) return }
}
