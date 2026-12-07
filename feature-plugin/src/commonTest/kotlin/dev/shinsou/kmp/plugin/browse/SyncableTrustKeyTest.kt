package dev.shinsou.kmp.plugin.browse

import dev.shinsou.kmp.plugin.repository.ExtensionRepositoryClient
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Which stored repository spellings may go to the account, and under which trust key. */
class SyncableTrustKeyTest {
    private val client = ExtensionRepositoryClient(HttpClient(MockEngine { respond("") }))
    private val developerClient = ExtensionRepositoryClient(HttpClient(MockEngine { respond("") }), allowInsecureDeveloperHttp = true)

    @Test
    fun everySpellingOfAnHttpsRepositoryIsKeyedAsTrustIsKeyed() {
        val key = syncableTrustKeyOf("https://repo.example", client)
        assertEquals("https://repo.example", key)
        listOf(
            "https://repo.example/",
            "https://repo.example/index.json",
            "https://repo.example/index.min.json?v=2",
            "https://repo.example/repo.json",
            "HTTPS://repo.example/",
            "  https://repo.example  ",
        ).forEach { assertEquals(key, syncableTrustKeyOf(it, client), it) }
    }

    @Test
    fun httpIsNeverSyncableEvenWhereDeveloperHttpIsAllowed() {
        assertNull(syncableTrustKeyOf("http://192.168.1.5:8080/repo", client))
        assertNull(syncableTrustKeyOf("http://localhost:9000", developerClient))
        assertNull(syncableTrustKeyOf("HTTP://repo.example/index.json", developerClient))
    }

    @Test
    fun anInvalidUrlIsNotSyncable() {
        assertNull(syncableTrustKeyOf("https://", client))
        assertNull(syncableTrustKeyOf("https://repo.example/%zz", client))
        assertNull(syncableTrustKeyOf("file:///etc/passwd", client))
    }
}
