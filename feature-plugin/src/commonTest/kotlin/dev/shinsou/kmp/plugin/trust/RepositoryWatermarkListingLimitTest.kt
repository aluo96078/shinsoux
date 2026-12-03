package dev.shinsou.kmp.plugin.trust

import dev.shinsou.kmp.crypto.Sha256
import dev.shinsou.kmp.plugin.storage.InMemoryPluginKeyValueStore
import dev.shinsou.kmp.plugin.storage.PluginJson
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class RepositoryWatermarkListingLimitTest {
    @Test
    fun aListingThatWouldExceedItsByteLimitStaysAsItIsAndTheScopeKeepsAdmitting() = runTest {
        val kv = InMemoryPluginKeyValueStore()
        val state = KeyValueRepositorySecurityStateStore(kv)
        val scope = "publisher:p"
        val type = RepositorySignedDocumentType.SIDECAR
        val limit = 1_024 * 1_024 // the store's MAX_LISTING_BYTES
        // Far fewer than MAX_LISTED_DOCUMENTS entries, but as close to the byte limit as they fit.
        fun ref(n: Int) = RepositoryDocumentRef(type.wireValue, "plugins/${n.toString().padStart(5, '0')}-" + "a".repeat(480))
        val entryBytes = PluginJson.encodeToString(ref(0)).encodeToByteArray().size
        // "[" + n entries joined by "," + "]" fits the limit.
        val count = (limit - 1) / (entryBytes + 1)
        val listing = List(count) { ref(it) }
        assertTrue(PluginJson.encodeToString(listing).encodeToByteArray().size <= limit)
        assertTrue(listing.size < 4_096, "below the store's MAX_LISTED_DOCUMENTS")
        val listingKey = "plugin.repository.security.v1.documents.${Sha256.hex(scope.encodeToByteArray())}"
        kv.putString(listingKey, PluginJson.encodeToString(listing))
        val longId = "plugins/overflow-" + "b".repeat(495)
        assertEquals(512, longId.length)
        // Precondition: listing this id would write a listing no later read accepts.
        assertTrue(
            PluginJson.encodeToString(listing + RepositoryDocumentRef(type.wireValue, longId)).encodeToByteArray().size > limit,
        )
        val digest = "0".repeat(64)

        state.admitDocument(scope, type, longId, 3, digest)

        // The listing was left as it was (still readable), and the watermark itself was written.
        assertEquals(listing, (state as RepositorySecurityStateRecovery).documentWatermarks(scope))
        assertFailsWith<RepositoryTrustException.Replay> { state.requireDocumentNotReplayed(scope, type, longId, 2, digest) }
        // Every other document of the scope is still admitted.
        state.admitDocument(scope, RepositorySignedDocumentType.INDEX, "index.json", 1, digest)
        state.admitDocument(scope, RepositorySignedDocumentType.PUBLISHER_KEY_ROTATION, "rotation", 1, digest)
        assertFailsWith<RepositoryTrustException.Replay> {
            state.requireDocumentNotReplayed(scope, RepositorySignedDocumentType.INDEX, "index.json", 0, digest)
        }
    }
}
