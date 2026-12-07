package dev.shinsou.kmp.plugin.server

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * "Test connection" against the live P0 testbed (tools/server-source-testbed). Runs only with
 * SHINSOU_SERVER_TESTBED pointing at the credentials.json that provision.py wrote.
 */
class ServerProbeLiveTestbedTest {
    private val credentials: JsonObject? = System.getenv("SHINSOU_SERVER_TESTBED")
        ?.let(::File)?.takeIf(File::isFile)?.readText()?.let { Json.parseToJsonElement(it).jsonObject }

    private val probe = ServerProbe(resolver = { listOf("127.0.0.1") })

    private fun value(server: String, key: String): String = credentials!!.getValue(server).jsonObject.getValue(key).jsonPrimitive.content

    @Test
    fun realServersAreDetectedAndSignedIn() = runBlocking<Unit> {
        if (credentials == null) return@runBlocking
        val komga = assertIs<ServerProbeResult.Ready>(probe.probe(ServerProbeRequest(value("komga", "baseUrl"), secret = ServerSecret.ApiKey(value("komga", "apiKey")))))
        assertEquals(ServerKind.KOMGA, komga.kind)
        val kavita = assertIs<ServerProbeResult.Ready>(probe.probe(ServerProbeRequest(value("kavita", "baseUrl"), secret = ServerSecret.ApiKey(value("kavita", "apiKey")))))
        assertEquals(ServerKind.KAVITA, kavita.kind)
        val suwayomi = assertIs<ServerProbeResult.Ready>(
            probe.probe(ServerProbeRequest(value("suwayomi", "baseUrl"), secret = ServerSecret.Basic(value("suwayomi", "username"), value("suwayomi", "password")), allowCleartextPassword = true)),
        )
        assertEquals(ServerKind.SUWAYOMI, suwayomi.kind)
        val stump = assertIs<ServerProbeResult.Ready>(
            probe.probe(ServerProbeRequest(value("stump", "baseUrl") + "/opds/v1.2/catalog", secret = ServerSecret.Basic(value("stump", "username"), value("stump", "password")), allowCleartextPassword = true)),
        )
        assertEquals(ServerKind.OPDS, stump.kind)
        val codex = assertIs<ServerProbeResult.Ready>(probe.probe(ServerProbeRequest(value("codex", "baseUrl") + "/opds/v1.2/")))
        assertEquals("/opds/v1.2/", codex.catalogPath)
        assertEquals(ServerProbeResult.NeedsCredentials(ServerKind.KOMGA, null), probe.probe(ServerProbeRequest(value("komga", "baseUrl"))))
    }
}
