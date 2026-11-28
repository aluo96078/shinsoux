package dev.shinsou.kmp.content.acquisition

import dev.shinsou.kmp.content.blob.InMemoryContentBlobStore
import dev.shinsou.kmp.domain.content.ContentRepresentation
import dev.shinsou.kmp.domain.content.distinctBlobBytes
import dev.shinsou.kmp.domain.model.AcquisitionOrigin
import dev.shinsou.kmp.domain.model.distinctBlobBytes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Importing an EPUB as one unit per chapter (docs/architecture/0009 section 3.7). */
class EpubSplitAcquisitionTest {
    private fun service(book: SyntheticEpub, store: InMemoryContentBlobStore, budget: EpubSplitBudget = EpubSplitBudget()) =
        EpubAcquisitionService(store, SyntheticEpub.extractor(book.entries()), splitBudget = budget)

    private fun request() = EpubAcquisitionRequest(SyntheticEpub.baseTarget(), "archive".encodeToByteArray())

    private fun spine(result: dev.shinsou.kmp.content.acquisition.ContentAcquisitionResult<*>, unit: Int) =
        result.representations[unit] as ContentRepresentation.EpubSpine

    @Test
    fun aSplitIsOneUnitPerChapterUnderThePlanAndItsImportId() {
        val book = SyntheticEpub(documents = 6, navLabels = mapOf(0 to "One", 2 to "Two", 4 to "Three"))
        val result = service(book, InMemoryContentBlobStore()).acquireSplit(request(), SyntheticEpub::splitTarget)

        assertEquals(3, result.units.size)
        assertEquals(listOf(0, 1, 2), result.units.map { it.ordinal })
        assertEquals(listOf("One", "Two", "Three"), result.units.map { it.title })
        assertEquals(AcquisitionOrigin.LocalEpub, result.acquisition.origin)
        val plan = EpubSplitPlan.fromCanonicalJson(requireNotNull(result.acquisition.splitPlanJson))
        assertEquals(listOf(0..1, 2..3, 4..5), plan.chapters.map { it.firstSpineIndex..it.lastSpineIndexInclusive })
        assertEquals(SyntheticEpub.splitTarget(plan).publicationKey, result.publicationDraft.key)
        // Each chapter's spine is its documents, in the book's order.
        assertEquals(listOf("OEBPS/Text/ch0000.xhtml", "OEBPS/Text/ch0001.xhtml"), spine(result, 0).documents.map { it.href })
        assertEquals(listOf("OEBPS/Text/ch0004.xhtml", "OEBPS/Text/ch0005.xhtml"), spine(result, 2).documents.map { it.href })
        // Identities are unique across the chapters, spine documents included.
        assertEquals(3, result.units.map { it.key }.distinct().size)
        assertEquals(3, result.manifests.map { it.manifestId }.distinct().size)
        assertEquals(6, result.representations.flatMap { (it as ContentRepresentation.EpubSpine).documents.map { d -> d.id } }.distinct().size)
        // The declared size is what the manifest's own blobs add up to.
        result.manifests.forEach { manifest ->
            assertEquals(manifest.referencedBlobs.sumOf { it.byteSize }, manifest.declaredSizeBytes)
        }
    }

    @Test
    fun theChaptersShareBlobsWithEachOtherAndWithTheUnsplitBook() {
        val book = SyntheticEpub(documents = 4)
        val store = InMemoryContentBlobStore()
        val unsplit = service(book, store).acquire(request())
        val blobCount = store.count
        val split = service(book, store).acquireSplit(request(), SyntheticEpub::splitTarget)

        // Not one body is published again: the split's blobs are the ones the unsplit book has.
        assertEquals(blobCount, store.count)
        val unsplitIds = unsplit.manifest.referencedBlobs.map { it.blobId }.toSet()
        assertTrue(split.manifests.flatMap { it.referencedBlobs }.all { it.blobId in unsplitIds })
        assertEquals(split.manifests.flatMap { it.referencedBlobs }.map { it.blobId }.toSet().size, split.publishedBlobs.size)
        // The resources keep their identity, so a chapter's resources are the book's.
        val unsplitResources = (unsplit.representation as ContentRepresentation.EpubSpine).packageGraph.resources.associate { it.href to it.id }
        spine(split, 1).packageGraph.resources.forEach { assertEquals(unsplitResources.getValue(it.href), it.id) }
    }

    /**
     * Every chapter references the whole archive and the shared resources, so each declares them: a
     * sum of the declared sizes counts them once per chapter (docs/architecture/0009 section 5).
     */
    @Test
    fun theBytesOfASplitBookAreCountedOncePerBlobAndTheOfflineStoreIsAskedForThatTotal() {
        val book = SyntheticEpub(documents = 6, navLabels = mapOf(0 to "One", 2 to "Two", 4 to "Three"))
        val asked = ArrayList<Long>()
        val result = EpubAcquisitionService(
            InMemoryContentBlobStore(),
            SyntheticEpub.extractor(book.entries()),
            authorizeOfflineStore = { asked += it },
        ).acquireSplit(request(), SyntheticEpub::splitTarget)

        val declaredPerChapter = result.manifests.sumOf { requireNotNull(it.declaredSizeBytes) }
        val distinct = result.manifests.distinctBlobBytes()
        assertTrue(declaredPerChapter > distinct, "the archive is declared by each of the three chapters")
        assertEquals(result.publishedBlobs.sumOf { it.reference.byteSize }, distinct, "what the store holds")
        assertEquals(distinct, result.publicationDraft.distinctBlobBytes())
        assertEquals(listOf(distinct), asked, "asked once, for the total of the distinct blobs")
        // One chapter alone is its own blobs: nothing is subtracted for a single manifest.
        assertEquals(result.manifests[0].declaredSizeBytes, listOf(result.manifests[0]).distinctBlobBytes())
    }

    @Test
    fun theSameBookCutTheSameWayHasTheSameIdentitiesOnAnotherDeviceAndAnotherCutHasOthers() {
        val book = SyntheticEpub(documents = 6)
        val first = service(book, InMemoryContentBlobStore()).acquireSplit(request(), SyntheticEpub::splitTarget)
        val second = service(book, InMemoryContentBlobStore()).acquireSplit(request(), SyntheticEpub::splitTarget)

        assertEquals(first.units.map { it.key }, second.units.map { it.key })
        assertEquals(first.manifests.map { it.manifestId }, second.manifests.map { it.manifestId })
        assertEquals(first.acquisition.id, second.acquisition.id)
        assertEquals(first.representations.map { it.representationId }, second.representations.map { it.representationId })
        assertEquals(
            first.representations.flatMap { (it as ContentRepresentation.EpubSpine).documents.map { d -> d.id } },
            second.representations.flatMap { (it as ContentRepresentation.EpubSpine).documents.map { d -> d.id } },
        )

        val relabelled = SyntheticEpub(documents = 6, navLabels = (0 until 6).associateWith { "Renamed ${it + 1}" })
        val other = service(relabelled, InMemoryContentBlobStore()).acquireSplit(request(), SyntheticEpub::splitTarget)
        assertNotEquals(first.publicationDraft.key, other.publicationDraft.key)
        assertTrue(first.units.map { it.key.value }.intersect(other.units.map { it.key.value }.toSet()).isEmpty())
    }

    @Test
    fun aBookWithFewerThanTwoChaptersIsTheSingleUnitItAlwaysWas() {
        val book = SyntheticEpub(documents = 2, navLabels = emptyMap())
        val result = service(book, InMemoryContentBlobStore()).acquireSplit(request(), SyntheticEpub::splitTarget)

        assertEquals(1, result.units.size)
        assertNull(result.acquisition.splitPlanJson)
        assertEquals(SyntheticEpub.KEY, result.publicationDraft.key)
        assertEquals(2, spine(result, 0).documents.size)
    }

    @Test
    fun aPlanThatDoesNotFitIsCutDownByJoiningChaptersAndAHugeRowFallsBackToOneUnit() {
        val book = SyntheticEpub(documents = 8)
        val measured = service(book, InMemoryContentBlobStore())
            .let { service -> service.prepareSplit(service.prepare(request()), SyntheticEpub::splitTarget) }
        val full = assertNotNull(measured)
        assertEquals(8, full.unitCount)

        // Room for about half of the metadata: neighbouring chapters are joined until it fits.
        val tight = service(book, InMemoryContentBlobStore(), EpubSplitBudget(maximumTotalChars = full.metadataChars / 2))
        val joined = assertNotNull(tight.prepareSplit(tight.prepare(request()), SyntheticEpub::splitTarget))
        assertTrue(joined.unitCount in 2 until 8, "joined to ${joined.unitCount} chapters")
        assertTrue(joined.metadataChars <= full.metadataChars / 2)
        assertEquals(8, joined.plan.spineSize)
        // The joined plan is its own book: its publication key is the one of that plan.
        assertEquals(SyntheticEpub.splitTarget(joined.plan).publicationKey, joined.target.publicationKey)
        val published = tight.publishSplit(joined)
        assertEquals(joined.unitCount, published.units.size)

        // A row bigger than the store takes cannot be helped by joining: the book stays one unit.
        val tiny = service(book, InMemoryContentBlobStore(), EpubSplitBudget(maximumRowChars = 200))
        assertNull(tiny.prepareSplit(tiny.prepare(request()), SyntheticEpub::splitTarget))
        // Room for nothing at all: down to one chapter, which is no split.
        val none = service(book, InMemoryContentBlobStore(), EpubSplitBudget(maximumTotalChars = 1))
        assertNull(none.prepareSplit(none.prepare(request()), SyntheticEpub::splitTarget))
    }

    @Test
    fun aChapterTakesWhatItsDocumentsReachButNotWhatLinksLeadToOtherDocuments() {
        val book = SyntheticEpub(
            documents = 3,
            imageEvery = 0,
            extraImages = 4,
            extraMarkup = { index ->
                when (index) {
                    // A link to another chapter's document, an inline style and a srcset image.
                    0 -> """<a href="ch0001.xhtml#x">next</a><div style="background:url('../Images/extra_0.png')"></div>"""
                    1 -> """<img srcset="../Images/extra_1.png 1x, ../Images/extra_2.png 2x" src="../Images/extra_1.png"/>"""
                    else -> """<svg xmlns="http://www.w3.org/2000/svg" xmlns:xlink="http://www.w3.org/1999/xlink"><image xlink:href="../Images/extra_3.png"/></svg>"""
                }
            },
        )
        val result = service(book, InMemoryContentBlobStore()).acquireSplit(request(), SyntheticEpub::splitTarget)
        val hrefs = { unit: Int -> spine(result, unit).packageGraph.resources.map { it.href }.toSet() }

        assertTrue("OEBPS/Images/extra_0.png" in hrefs(0))
        assertFalse("OEBPS/Text/ch0001.xhtml" in hrefs(0), "a link leads to a document of another chapter; it needs nothing of it")
        assertTrue("OEBPS/Images/extra_1.png" in hrefs(1) && "OEBPS/Images/extra_2.png" in hrefs(1))
        assertTrue("OEBPS/Images/extra_3.png" in hrefs(2))
        assertFalse("OEBPS/Images/extra_0.png" in hrefs(1) || "OEBPS/Images/extra_3.png" in hrefs(0))
    }

    @Test
    fun aChapterKeepsTheFallbackAndTheMediaOverlayOfTheItemsItHolds() {
        val book = SyntheticEpub(
            documents = 3,
            imageEvery = 0,
            extraImages = 3,
            itemAttributes = { index ->
                when (index) {
                    0 -> """ fallback="x0" media-overlay="ov0""""
                    else -> ""
                }
            },
            extraManifest = """<item id="ov0" href="Text/ov0.smil" media-type="application/smil+xml"/>""",
            extraFiles = mapOf(
                "Text/ov0.smil" to """<smil xmlns="http://www.w3.org/ns/SMIL"><body><par><text src="ch0000.xhtml#a"/><audio src="../Images/extra_1.png"/></par></body></smil>""",
            ),
        )
        val result = service(book, InMemoryContentBlobStore()).acquireSplit(request(), SyntheticEpub::splitTarget)
        val graph = { unit: Int -> spine(result, unit).packageGraph }
        val hrefs = { unit: Int -> graph(unit).resources.map { it.href }.toSet() }

        assertTrue("OEBPS/Images/extra_0.png" in hrefs(0), "the fallback of a kept item")
        assertTrue("OEBPS/Text/ov0.smil" in hrefs(0), "the media overlay of a kept item")
        assertTrue("OEBPS/Images/extra_1.png" in hrefs(0), "what the overlay reaches")
        assertEquals("x0", graph(0).manifest.single { it.manifestIdRef == "d0" }.fallbackIdRef)
        assertEquals("ov0", graph(0).manifest.single { it.manifestIdRef == "d0" }.mediaOverlayIdRef)
        assertFalse("OEBPS/Images/extra_0.png" in hrefs(1) || "OEBPS/Text/ov0.smil" in hrefs(1))
    }

    @Test
    fun aSrcsetCandidateEndsAtAnyWhitespace() {
        val book = SyntheticEpub(
            documents = 2,
            imageEvery = 0,
            extraImages = 3,
            extraMarkup = { index ->
                if (index == 0) """<img srcset="../Images/extra_0.png&#9;1x,&#10;../Images/extra_1.png&#10;2x" src="../Images/extra_2.png"/>""" else ""
            },
        )
        val result = service(book, InMemoryContentBlobStore()).acquireSplit(request(), SyntheticEpub::splitTarget)
        val hrefs = spine(result, 0).packageGraph.resources.map { it.href }.toSet()

        assertTrue("OEBPS/Images/extra_0.png" in hrefs && "OEBPS/Images/extra_1.png" in hrefs && "OEBPS/Images/extra_2.png" in hrefs)
    }

    @Test
    fun aDocumentTheClosureCannotReadMakesThatChapterKeepEveryResource() {
        val book = SyntheticEpub(documents = 3, body = { index -> if (index == 1) "<p>unclosed" else "<p>fine</p>" })
        val service = service(book, InMemoryContentBlobStore())
        val prepared = service.prepare(request())
        val split = assertNotNull(service.prepareSplit(prepared, SyntheticEpub::splitTarget))

        assertEquals(2, split.prunedUnitCount)
        val result = service.publishSplit(split)
        // The chapter of the unreadable document has the whole book's resources; the others are cut.
        assertEquals(prepared.previewRepresentation.packageGraph.resources.size, spine(result, 1).packageGraph.resources.size)
        assertTrue(spine(result, 0).packageGraph.resources.size < spine(result, 1).packageGraph.resources.size)
    }

    @Test
    fun aFailedPublishGivesBackWhatItPublished() {
        val book = SyntheticEpub(documents = 4)
        val store = InMemoryContentBlobStore()
        val service = EpubAcquisitionService(store, SyntheticEpub.extractor(book.entries()))
        val split = assertNotNull(service.prepareSplit(service.prepare(request()), SyntheticEpub::splitTarget))
        var calls = 0
        val failure = runCatching {
            service.publishSplit(split) { calls++; error("not allowed") }
        }.exceptionOrNull()

        assertNotNull(failure)
        assertEquals(1, calls)
        assertEquals(0, store.count, "nothing was published when the offline store was refused")
        assertEquals(0, store.pendingReceiptCount)
    }
}
