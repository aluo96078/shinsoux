package dev.shinsou.kmp.content.acquisition

import dev.shinsou.kmp.content.blob.InMemoryContentBlobStore
import dev.shinsou.kmp.content.blob.ContentManifestOwner
import dev.shinsou.kmp.content.blob.ManifestAttachment
import dev.shinsou.kmp.domain.content.ContentManifest
import dev.shinsou.kmp.domain.content.ContentRepresentation
import dev.shinsou.kmp.domain.content.EpubSpineNavigation
import dev.shinsou.kmp.domain.model.AcquisitionOrigin
import dev.shinsou.kmp.domain.model.UnitKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Step 0 of docs/architecture/0009 section 3.7: can a chapter's EpubSpine keep only its part of the
 * spine and a package graph cut to what its documents need, and still be a valid package? And what
 * does that save over keeping every resource?
 */
class EpubSplitSpikeTest {
    private fun service(store: InMemoryContentBlobStore, entries: List<EpubArchiveEntry>) =
        EpubAcquisitionService(store, SyntheticEpub.extractor(entries))

    private fun request() = EpubAcquisitionRequest(SyntheticEpub.baseTarget(), "archive".encodeToByteArray())

    @Test
    fun aCutPackageGraphPassesPackageValidationAndKeepsOnlyWhatItsDocumentsNeed() {
        val book = SyntheticEpub(documents = 6, imageEvery = 1, extraImages = 3)
        val store = InMemoryContentBlobStore()
        val service = service(store, book.entries())
        val prepared = service.prepare(request())
        val split = assertNotNull(service.prepareSplit(prepared, SyntheticEpub::splitTarget))

        assertEquals(6, split.unitCount)
        // Every chapter's graph was cut (none fell back to the whole book) and validated by EpubPackage.init.
        assertEquals(6, split.prunedUnitCount)
        val result = service.publishSplit(split)
        val third = result.representations[2] as ContentRepresentation.EpubSpine
        val hrefs = third.packageGraph.resources.map { it.href }.toSet()

        assertEquals(listOf("OEBPS/Text/ch0002.xhtml"), third.documents.map { it.href })
        assertTrue("OEBPS/Images/img_2.png" in hrefs)
        assertTrue("OEBPS/Styles/style.css" in hrefs && "OEBPS/Styles/base.css" in hrefs && "OEBPS/Fonts/f.woff2" in hrefs)
        assertTrue("OEBPS/content.opf" in hrefs && "OEBPS/nav.xhtml" in hrefs && "META-INF/container.xml" in hrefs)
        // The documents, images and extras of other chapters are not in it.
        assertTrue(hrefs.none { "ch0001" in it || "ch0003" in it || "img_1" in it || "img_3" in it || "extra_" in it })
        // Navigation keeps only what leads into the chapter, and the manifest only what is kept.
        assertEquals(listOf("Chapter 3"), third.packageGraph.navigation.single().points.map { it.label })
        assertTrue(third.packageGraph.manifest.all { item -> item.resolvedHref in hrefs })
        // It is an ordinary EPUB spine to the reader.
        val navigation = EpubSpineNavigation(result.readingScopes[2], third)
        assertEquals(1, navigation.itemCount)
        assertEquals(0, navigation.indexOf(navigation.locatorAt(0)))
    }

    @Test
    fun theChaptersShareTheirBlobsByFixedIdAndNothingIsPublishedTwice() {
        val book = SyntheticEpub(documents = 5, imageEvery = 1)
        val store = InMemoryContentBlobStore()
        val service = service(store, book.entries())
        val prepared = service.prepare(request())
        val result = service.publishSplit(assertNotNull(service.prepareSplit(prepared, SyntheticEpub::splitTarget)))

        val perUnit = result.manifests.map { manifest -> manifest.referencedBlobs.map { it.blobId }.toSet() }
        val union = perUnit.flatten().toSet()
        // Each blob is published once however many chapters name it, and the chapters do share (the archive, css, nav).
        assertEquals(union.size, result.publishedBlobs.size)
        assertEquals(union.size, store.count)
        assertTrue(perUnit.sumOf { it.size } > union.size)
        val shared = perUnit.reduce { left, right -> left intersect right }
        assertTrue(shared.size >= 6, "archive, opf, nav, container, stylesheets and font are shared by every chapter")
        // Importing the same book again publishes nothing new.
        val again = service(store, book.entries())
        val repeat = again.publishSplit(assertNotNull(again.prepareSplit(again.prepare(request()), SyntheticEpub::splitTarget)))
        assertEquals(union.size, store.count)
        assertEquals(result.publishedBlobs.map { it.reference.blobId }, repeat.publishedBlobs.map { it.reference.blobId })
        assertEquals(AcquisitionOrigin.LocalEpub, result.acquisition.origin)
    }

    @Test
    fun metadataSizeOfACutGraphVersusEveryResourceOn200DocumentsAnd300Resources() {
        // 200 spine documents; 90 of them have an image; 8 more images nobody uses: 200 + 98 + css(2) + font + opf + nav + container + mimetype ~ 305.
        val book = SyntheticEpub(documents = 200, imageEvery = 2, extraImages = 0)
        val entries = book.entries()
        val store = InMemoryContentBlobStore()
        val service = service(store, entries)
        val prepared = service.prepare(request())
        val full = prepared.previewRepresentation
        val resourceCount = full.packageGraph.resources.size

        val single = EPUB_PERSISTENCE_JSON.encodeToString(
            ManifestAttachment.serializer(),
            ManifestAttachment(
                ContentManifestOwner(SyntheticEpub.KEY, "33333333-3333-4333-8333-333333333333", UnitKey(SyntheticEpub.KEY, "44444444-4444-4444-8444-444444444444")),
                ContentManifest(
                    manifestId = "55555555-5555-4555-8555-555555555555",
                    schemaVersion = ContentManifest.CURRENT_SCHEMA_VERSION,
                    contentRevision = 0,
                    representations = listOf(full),
                    declaredSizeBytes = full.packageGraph.resources.map { it.resource.blob }.plus(full.packageGraph.archive).distinctBy { it.blobId }.sumOf { it.byteSize },
                ),
            ),
        ).length.toLong()

        val split = assertNotNull(service.prepareSplit(prepared, SyntheticEpub::splitTarget))
        assertEquals(200, split.unitCount)
        assertEquals(200, split.prunedUnitCount)
        val cutTotal = split.metadataChars

        // The other option: every chapter keeps the full resource list and takes only its part of the spine.
        val owner = { unit: Int ->
            ContentManifestOwner(SyntheticEpub.KEY, "33333333-3333-4333-8333-333333333333", UnitKey(SyntheticEpub.KEY, "6666666${unit % 10}-6666-4666-8666-66666666666${unit % 10}"))
        }
        var fullListTotal = 0L
        for (index in 0 until 200) {
            val representation = ContentRepresentation.EpubSpine(
                representationId = "77777777-7777-4777-8777-777777777777",
                packageGraph = full.packageGraph,
                documents = listOf(full.documents[index]),
            )
            fullListTotal += EPUB_PERSISTENCE_JSON.encodeToString(
                ManifestAttachment.serializer(),
                ManifestAttachment(
                    owner(index),
                    ContentManifest(
                        manifestId = "55555555-5555-4555-8555-555555555555",
                        schemaVersion = ContentManifest.CURRENT_SCHEMA_VERSION,
                        contentRevision = 0,
                        representations = listOf(representation),
                        declaredSizeBytes = single.let { _ -> full.packageGraph.resources.map { it.resource.blob }.plus(full.packageGraph.archive).distinctBy { it.blobId }.sumOf { it.byteSize } },
                    ),
                ),
            ).length
        }
        println("EPUB-SPIKE spineDocuments=200 resources=$resourceCount")
        println("EPUB-SPIKE unsplit manifest chars=$single")
        println("EPUB-SPIKE split, cut graphs, 200 manifests total chars=$cutTotal (avg ${cutTotal / 200})")
        println("EPUB-SPIKE split, full resource list, 200 manifests total chars=$fullListTotal (avg ${fullListTotal / 200})")
        assertTrue(cutTotal < fullListTotal / 4, "cutting the graphs must save most of the metadata")
        assertTrue(cutTotal < 16_000_000L)
    }
}
