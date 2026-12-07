package dev.shinsou.kmp.content.acquisition

import dev.shinsou.kmp.content.blob.ContentManifestOwner
import dev.shinsou.kmp.content.blob.InMemoryContentBlobStore
import dev.shinsou.kmp.content.blob.ManifestAttachment
import dev.shinsou.kmp.content.readExternalSpine
import dev.shinsou.kmp.content.resolveExternalMetadata
import dev.shinsou.kmp.domain.content.ContentManifest
import dev.shinsou.kmp.domain.content.ContentRepresentation
import dev.shinsou.kmp.domain.content.ExternalEpubSpine
import dev.shinsou.kmp.domain.content.ExternalEpubSpineMetadata
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json

/** docs/architecture/0011 section 6.2: a split EPUB whose chapters keep their package graphs in metadata blobs. */
class EpubExternalMetadataTest {
    private val small = EpubSplitBudget(maximumRowChars = 20_000, maximumTotalChars = 20_000)
    private val json = Json { encodeDefaults = true; explicitNulls = true }

    private fun book() = SyntheticEpub(documents = 40, imageEvery = 1, navLabels = (0 until 40).associateWith { "Chapter ${it + 1}" })

    private fun service(budget: EpubSplitBudget, store: InMemoryContentBlobStore, entries: List<EpubArchiveEntry> = book().entries()) =
        EpubAcquisitionService(store, SyntheticEpub.extractor(entries), splitBudget = budget)

    private fun request() = EpubAcquisitionRequest(SyntheticEpub.baseTarget(), "archive".encodeToByteArray())

    private fun ContentAcquisitionResult<*>.stubs(): List<ExternalEpubSpine> = representations.map { it as ExternalEpubSpine }

    @Test
    fun theChaptersOfABookOverItsRowsKeepTheSpinesTheInlineWayWouldHaveStoredInBlobs() {
        val store = InMemoryContentBlobStore()
        val external = service(small, store).acquireSplit(request(), SyntheticEpub::splitTarget)
        // The same book with rows large enough: the same plan, the same targets, every spine inline.
        val inline = service(EpubSplitBudget(), InMemoryContentBlobStore()).acquireSplit(request(), SyntheticEpub::splitTarget)

        assertEquals(40, external.units.size)
        assertEquals(inline.units.map { it.key }, external.units.map { it.key })
        assertEquals(inline.manifests.map { it.manifestId }, external.manifests.map { it.manifestId })
        val spines = inline.representations.map { it as ContentRepresentation.EpubSpine }
        external.stubs().forEachIndexed { index, stub ->
            // What is read back is exactly the spine the row would have held.
            assertEquals(spines[index], store.readExternalSpine(stub))
            assertEquals(spines[index].documents.size, stub.documentCount)
            assertEquals(spines[index].packageGraph.resources.size, stub.resourceCount)
            assertEquals(ExternalEpubSpineMetadata.resourceBlobsOf(spines[index]), stub.resources)
        }
        // Every blob of a chapter (and its metadata blob) is in its manifest's graph, so the attachment covers what the chapter needs.
        external.manifests.forEachIndexed { index, manifest ->
            val spineBlobs = (listOf(spines[index].packageGraph.archive) + spines[index].packageGraph.resources.map { it.resource.blob }).toSet()
            assertEquals(spineBlobs + external.stubs()[index].metadata, manifest.referencedBlobs.toSet())
            assertEquals(manifest.referencedBlobs.sumOf { it.byteSize }, manifest.declaredSizeBytes)
        }
        assertEquals(external.manifests.flatMap { it.referencedBlobs }.map { it.blobId }.toSet(), external.publishedBlobs.map { it.reference.blobId }.toSet())
    }

    @Test
    fun aStoredRowIsSmallAndTheResolvedManifestIsTheInlineOne() {
        val store = InMemoryContentBlobStore()
        val external = service(small, store).acquireSplit(request(), SyntheticEpub::splitTarget)
        val inline = service(EpubSplitBudget(), InMemoryContentBlobStore()).acquireSplit(request(), SyntheticEpub::splitTarget)
        val acquisition = external.acquisition
        external.units.zip(external.manifests).forEachIndexed { index, (unit, manifest) ->
            val owner = ContentManifestOwner(external.publicationDraft.key, acquisition.id, unit.key)
            val row = json.encodeToString(ManifestAttachment.serializer(), ManifestAttachment(owner, manifest)).length
            assertTrue(row <= 20_000, "row of $row characters")
            val resolved = assertNotNull(store.resolveExternalMetadata(manifest))
            assertEquals(inline.manifests[index].representations, resolved.representations)
            assertFalse(resolved.hasExternalMetadata)
        }
    }

    @Test
    fun theSameFileGivesTheSameMetadataBlobsSoAnInterruptedImportGoesOn() {
        val first = service(small, InMemoryContentBlobStore()).acquireSplit(request(), SyntheticEpub::splitTarget)
        val again = service(small, InMemoryContentBlobStore()).acquireSplit(request(), SyntheticEpub::splitTarget)
        assertEquals(first.stubs().map { it.metadata }, again.stubs().map { it.metadata })
        assertEquals(first.manifests, again.manifests)
    }

    @Test
    fun metadataOfAnotherStubOrOfAnotherFormatIsRefusedNotMisread() {
        val store = InMemoryContentBlobStore()
        val stubs = service(small, store).acquireSplit(request(), SyntheticEpub::splitTarget).stubs()
        val bytes = assertNotNull(store.readWithin(stubs[0]))
        assertFailsWith<IllegalArgumentException> { ExternalEpubSpineMetadata.decode(bytes, stubs[1]) }
        val newer = bytes.decodeToString().replace("\"version\":1", "\"version\":2").encodeToByteArray()
        val refused = assertFailsWith<IllegalArgumentException> { ExternalEpubSpineMetadata.decode(newer, stubs[0]) }
        assertTrue("format 2" in refused.message.orEmpty(), refused.message)
        // A newer format of the stub itself is refused when it is decoded.
        val stubJson = json.encodeToString(ContentManifest.serializer(), ContentManifest(
            manifestId = "2f8f6c9b-7f8e-4a3a-9c1d-5a0b6c7d8e9f",
            schemaVersion = 1,
            contentRevision = 0,
            representations = listOf(stubs[0]),
        )).replace("\"metadataFormat\":1", "\"metadataFormat\":2")
        assertFailsWith<IllegalArgumentException> { json.decodeFromString(ContentManifest.serializer(), stubJson) }
    }

    @Test
    fun aMissingMetadataBlobLeavesTheUnitUnreadableNotEmpty() {
        val stubs = service(small, InMemoryContentBlobStore()).acquireSplit(request(), SyntheticEpub::splitTarget).stubs()
        assertNull(InMemoryContentBlobStore().readExternalSpine(stubs[0]))
    }

    @Test
    fun aBookTheRowsHoldStaysInline() {
        val split = service(EpubSplitBudget(), InMemoryContentBlobStore()).acquireSplit(request(), SyntheticEpub::splitTarget)
        assertTrue(split.representations.all { it is ContentRepresentation.EpubSpine })
        assertTrue(split.manifests.none { it.hasExternalMetadata })
    }

    @Test
    fun aChapterOverARowEvenAsAStubIsCutByItsDocuments() {
        // One navigation point: one chapter of forty documents, whose stub alone is over a row of 6,000 characters.
        val book = SyntheticEpub(documents = 40, imageEvery = 1, navLabels = mapOf(0 to "All"))
        val store = InMemoryContentBlobStore()
        val split = service(EpubSplitBudget(maximumRowChars = 6_000, maximumTotalChars = 6_000), store, book.entries())
            .acquireSplit(request(), SyntheticEpub::splitTarget)
        assertTrue(split.units.size > 1, "${split.units.size} units")
        assertEquals(40, split.stubs().sumOf { it.documentCount })
    }

    private fun InMemoryContentBlobStore.readWithin(stub: ExternalEpubSpine): ByteArray? = read(stub.metadata)
}
