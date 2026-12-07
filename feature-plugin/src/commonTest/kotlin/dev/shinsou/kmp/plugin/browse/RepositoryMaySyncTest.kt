package dev.shinsou.kmp.plugin.browse

import dev.shinsou.kmp.crypto.SodiumPrimitives
import dev.shinsou.kmp.plugin.repository.ExtensionRepositoryClient
import dev.shinsou.kmp.plugin.storage.InMemoryPluginKeyValueStore
import dev.shinsou.kmp.plugin.trust.KeyValueRepositorySecurityStateStore
import dev.shinsou.kmp.plugin.trust.PublisherTrustStore
import dev.shinsou.kmp.plugin.trust.publisherRoot
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * What the account may carry of a pinned repository, through the real key normalization and the real publisher
 * store: the address that is uploaded is the one written, so a spelling the trust layer reduces to the pinned key
 * (and so finds pinned) is still not uploaded.
 */
class RepositoryMaySyncTest {
    private val client = ExtensionRepositoryClient(HttpClient(MockEngine { respond("") }))

    private suspend fun maySync(url: String, client: ExtensionRepositoryClient, store: PublisherTrustStore): Boolean =
        url in repositoriesMaySync(setOf(url), client, store)

    private suspend fun pinned(base: String): PublisherTrustStore {
        SodiumPrimitives.initialize()
        val keyValues = InMemoryPluginKeyValueStore()
        val store = PublisherTrustStore(keyValues, KeyValueRepositorySecurityStateStore(keyValues))
        store.trustRepository(base, publisherRoot(SodiumPrimitives.generateEd25519KeyPair()))
        return store
    }

    @Test
    fun aSpellingTheTrustLayerReducesToThePinnedKeyIsNotUploaded() = runTest {
        val store = pinned("https://repo.example")
        assertTrue(maySync("https://repo.example", client, store))
        assertTrue(maySync("HTTPS://repo.example", client, store), "the scheme in any case is the same address")
        listOf(
            "https://repo.example/index.json?token=private",
            "https://repo.example/index.json",
            "https://repo.example/index.min.json?v=2",
            "https://repo.example/repo.json",
            "https://repo.example/",
            "  https://repo.example",
        ).forEach {
            assertEquals("https://repo.example", syncableTrustKeyOf(it, client), "the trust layer finds $it pinned")
            assertFalse(maySync(it, client, store), "but $it is not uploaded as written")
        }
    }

    @Test
    fun anAddressThatIsNotPinnedOrNotHttpsOrNotAValidKeyIsNotUploaded() = runTest {
        val store = pinned("https://repo.example")
        assertFalse(maySync("https://other.example", client, store), "not pinned")
        assertFalse(maySync("http://repo.example", client, store))
        assertFalse(maySync("https://repo.example/?token=x", client, store))
        assertFalse(maySync("https://repo.example#top", client, store))
    }

    @Test
    fun manyAddressesAreJudgedTogetherByOneSnapshotOfThePins() = runTest {
        val store = pinned("https://repo.example")
        val urls = setOf(
            "https://repo.example",
            "https://repo.example/index.json?token=private",
            "https://other.example",
            "http://repo.example",
        )
        assertEquals(setOf("https://repo.example"), repositoriesMaySync(urls, client, store))
        assertEquals(emptySet(), repositoriesMaySync(emptySet(), client, store))
    }
}
