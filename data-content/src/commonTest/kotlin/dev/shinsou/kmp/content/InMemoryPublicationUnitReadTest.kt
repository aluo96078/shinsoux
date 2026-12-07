package dev.shinsou.kmp.content

import dev.shinsou.kmp.content.blob.InMemoryContentBlobStore
import dev.shinsou.kmp.content.transaction.ContentSyncMode
import dev.shinsou.kmp.content.transaction.InMemorySharedContentTransactionStore
import dev.shinsou.kmp.content.transaction.LegacyOutboxDraftAdapter
import dev.shinsou.kmp.domain.model.PublicationKey
import dev.shinsou.kmp.domain.model.UnitKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The contract of [PublicationStore.findUnit] on the in-memory store; the SQL store has the same test. */
class InMemoryPublicationUnitReadTest {
    @Test
    fun oneUnitComesWithItsManifestsAndTheBodyFreeOutline() {
        val blobs = InMemoryContentBlobStore()
        val store = InMemorySharedContentTransactionStore(blobs, LegacyOutboxDraftAdapter) { ContentSyncMode.INACTIVE }
        val result = PublicationUnitReadFixture.acquire(blobs)
        store.commit(PublicationUnitReadFixture.batch(result))

        val wanted = result.units[1]
        val read = assertNotNull(store.findPublicationUnit(wanted.key))
        assertEquals(wanted, read.unit)
        assertEquals(result.manifests[1], read.unit.latestManifest)
        assertEquals(result.acquisition.id, read.acquisition.id)
        assertEquals(result.acquisition.splitPlanJson, read.acquisition.splitPlanJson)
        // The outline lists every unit, and no manifest.
        assertEquals(result.units.map { it.key }, read.outline.units.map { it.key })
        assertTrue(read.outline.units.all { it.manifestRevisions.isEmpty() })
        assertTrue(read.acquisition.units.all { it.manifestRevisions.isEmpty() })
        assertEquals(result.publicationDraft.key, read.outline.key)
    }

    @Test
    fun anUnknownUnitOrPublicationIsNull() {
        val blobs = InMemoryContentBlobStore()
        val store = InMemorySharedContentTransactionStore(blobs, LegacyOutboxDraftAdapter) { ContentSyncMode.INACTIVE }
        val result = PublicationUnitReadFixture.acquire(blobs)
        store.commit(PublicationUnitReadFixture.batch(result))
        val key = result.publicationDraft.key

        assertNull(store.findPublicationUnit(UnitKey(key, "99999999-9999-4999-8999-999999999999")))
        val other = PublicationKey("44444444-4444-4444-8444-444444444444")
        assertNull(store.findPublicationUnit(UnitKey(other, result.units[0].key.value)))
    }
}
