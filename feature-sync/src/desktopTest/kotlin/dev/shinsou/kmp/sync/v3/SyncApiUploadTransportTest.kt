package dev.shinsou.kmp.sync.v3

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Uploads whose content passed the repository gate go out on the single-send transport (docs/architecture/0017): the ordinary client may repeat
 * a request on a failed connection (OkHttp on Android), which would send a body again after the gate's answer may have changed.
 */
class SyncApiUploadTransportTest {
    private val ordinary = mutableListOf<String>()
    private val singleSend = mutableListOf<String>()

    private fun api() = SyncApi(
        HttpClient(MockEngine { request -> ordinary += request.url.encodedPath; respond("{}", HttpStatusCode.OK) }),
        HttpClient(MockEngine { request -> singleSend += request.url.encodedPath; respond(RESPONSE, HttpStatusCode.OK) }),
    )

    @Test
    fun aPushGoesOutOnTheSingleSendTransport() = runBlocking {
        runCatching { api().push("http://sync.test", "token", WirePushRequest("batch-1", 0, emptyList(), emptyList()), "none:0") }
        assertEquals(listOf("/api/v1/sync/push"), singleSend)
        assertEquals(emptyList(), ordinary)
    }

    @Test
    fun stagedTransitionRecordsGoOutOnTheSingleSendTransport() = runBlocking {
        runCatching { api().stageRecords("http://sync.test", "token", "t-1", WireStageRequest(emptyList(), emptyList())) }
        assertEquals(listOf("/api/v1/me/e2ee/transitions/t-1/records"), singleSend)
        assertEquals(emptyList(), ordinary)
    }

    private companion object {
        // Only the transport chosen is under test; whether this body decodes does not matter.
        const val RESPONSE = "{}"
    }
}
