package dev.shinsou.kmp.content.acquisition

import dev.shinsou.kmp.content.blob.InMemoryContentBlobStore
import dev.shinsou.kmp.domain.content.ContentRepresentation
import dev.shinsou.kmp.domain.content.RICH_LAYOUT_MEDIA_TYPE
import dev.shinsou.kmp.domain.content.RichLayoutDecoding
import dev.shinsou.kmp.domain.content.RichSpanKind
import dev.shinsou.kmp.domain.content.RichTextLayoutCodec
import dev.shinsou.kmp.domain.content.distinctBlobBytes
import dev.shinsou.kmp.domain.model.PublicationKey
import dev.shinsou.kmp.domain.model.Rfc9562UuidV5
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Storing a rich book (docs/architecture/0010 stage R2): chapters with a layout and pictures, sharing pictures with the EPUB version. */
class RichTextAcquisitionTest {
    private class Prepared(val store: InMemoryContentBlobStore, val service: EpubAcquisitionService, val prepared: PreparedEpubAcquisition)

    private fun prepare(book: SyntheticEpub, store: InMemoryContentBlobStore = InMemoryContentBlobStore()): Prepared {
        val service = EpubAcquisitionService(store, SyntheticEpub.extractor(book.entries()))
        return Prepared(store, service, service.prepare(EpubAcquisitionRequest(SyntheticEpub.baseTarget(), "archive".encodeToByteArray())))
    }

    private fun Prepared.rich(): RichBook = (service.analyzeForReading(prepared) as EpubReadingAnalysis.Readable).book

    private fun Prepared.target(plan: TextSplitPlan): LocalAcquisitionTarget {
        val id = plan.splitImportId(epubRichBaseImportId(prepared.archiveSha256))
        val key = PublicationKey(Rfc9562UuidV5.derive(DEFAULT_LOCAL_ACQUISITION_NAMESPACE, "synthetic-rich-test:$id"))
        return SyntheticEpub.baseTarget().copy(publicationKey = key, stableImportId = id)
    }

    private fun plain(result: ContentAcquisitionResult<*>, unit: Int) = result.representations[unit] as ContentRepresentation.PlainText

    @Test
    fun aRichBookIsOneUnitPerChapterWithItsTextItsLayoutAndItsPictures() {
        val p = prepare(RichEpubFixtures.novelBook())
        val book = p.rich()
        val plan = book.detectorSplitPlan()
        assertEquals(4, plan.chapters.size)
        val result = p.service.acquireRich(p.prepared, book, plan, p.target(plan))

        assertEquals(4, result.units.size)
        val texts = result.units.indices.map { index ->
            val representation = plain(result, index)
            val rich = assertNotNull(representation.rich, "chapter $index")
            assertEquals(book.writingMode, rich.writingMode)
            assertEquals(RICH_LAYOUT_MEDIA_TYPE, rich.layout.mediaType)
            val chapterText = p.store.read(representation.resource.blob)!!.decodeToString()
            assertEquals(representation.canonicalUtf16Length, chapterText.length)
            // The layout blob is the one the chapter's text is described by, and its objects are on object characters.
            val layout = assertIs<RichLayoutDecoding.Decoded>(RichTextLayoutCodec.decode(p.store.read(rich.layout.blob)!!, rich.images.size)).layout
            assertEquals(utf8Sha256Hex(chapterText), layout.textSha256)
            RichTextLayoutCodec.requireObjectsOnObjectCharacters(layout, chapterText)
            chapterText
        }
        assertEquals(book.text, texts.joinToString(""))
        // The cover is the first chapter's first page and the plate belongs to the second chapter.
        val first = plain(result, 0).rich!!
        val second = plain(result, 1).rich!!
        assertEquals(1, first.images.size)
        assertEquals(1, second.images.size)
        assertEquals(listOf(true, true), listOf(plain(result, 2).rich!!.images.isEmpty(), plain(result, 3).rich!!.images.isEmpty()))
        // Each chapter declares what its own blobs add up to, the shared ones once.
        result.manifests.forEach { manifest ->
            assertEquals(manifest.referencedBlobs.distinctBy { it.blobId }.sumOf { it.byteSize }, manifest.declaredSizeBytes)
        }
        assertEquals(result.publishedBlobs.sumOf { it.reference.byteSize }, result.manifests.distinctBlobBytes())
    }

    @Test
    fun theBookSharesItsPicturesWithTheEpubVersionOfTheSameFile() {
        val p = prepare(RichEpubFixtures.novelBook())
        val epub = p.service.publish(p.prepared)
        val afterEpub = p.store.count
        val book = p.rich()
        val plan = book.detectorSplitPlan()
        val result = p.service.acquireRich(p.prepared, book, plan, p.target(plan))

        // Only the text and the layout of each chapter are new; not a picture is stored again.
        assertEquals(afterEpub + 2 * result.units.size, p.store.count)
        val epubResources = (epub.representation as ContentRepresentation.EpubSpine).packageGraph.resources.associateBy { it.id }
        result.representations.map { it as ContentRepresentation.PlainText }.flatMap { it.rich!!.images }.forEach { image ->
            val shared = assertNotNull(epubResources[image.id], "the EPUB version has the resource")
            assertEquals(shared.resource.blob, image.blob)
        }
        // Another identity from the EPUB version and from the plain-text version of the file.
        assertTrue(result.acquisition.id != epub.acquisition.id)
        assertTrue(p.target(plan).stableImportId.startsWith(EPUB_RICH_IMPORT_ID_PREFIX))
    }

    @Test
    fun aLinkToAnotherChapterNamesItsUnitAndThePlaceInIt() {
        val p = prepare(RichEpubFixtures.novelBook())
        val book = p.rich()
        val plan = book.detectorSplitPlan()
        val result = p.service.acquireRich(p.prepared, book, plan, p.target(plan))
        val last = plain(result, 3).rich!!
        val layout = (RichTextLayoutCodec.decode(p.store.read(last.layout.blob)!!, last.images.size) as RichLayoutDecoding.Decoded).layout
        val link = layout.spans.single { it.kind == RichSpanKind.LINK }
        val target = layout.links[link.ref]
        assertEquals(result.units[0].key.value, target.unitId)
        val firstText = p.store.read(plain(result, 0).resource.blob)!!.decodeToString()
        assertEquals("開始", firstText.substring(target.offset).substringBefore('\n'))
        // A link inside a chapter has no unit.
        assertNull(layout.links.firstOrNull { it.url != null })
    }

    @Test
    fun theSameFileGivesTheSameIdentitiesAndBytesOnAnotherDevice() {
        fun run(): ContentAcquisitionResult<TextAcquisitionMetadata> {
            val p = prepare(RichEpubFixtures.novelBook())
            val book = p.rich()
            val plan = book.detectorSplitPlan()
            return p.service.acquireRich(p.prepared, book, plan, p.target(plan))
        }
        val first = run()
        val second = run()
        assertEquals(first.units.map { it.key }, second.units.map { it.key })
        assertEquals(first.manifests.map { it.manifestId }, second.manifests.map { it.manifestId })
        assertEquals(first.manifests, second.manifests)
        assertEquals(first.publicationDraft, second.publicationDraft)
    }

    @Test
    fun aBookOfOneChapterIsOneUnitWithTheIdentitiesOfAnUnsplitImport() {
        val p = prepare(RichEpubFixtures.illustratedBook())
        val book = p.rich()
        val plan = TextSplitPlan(1, listOf(TextSplitChapter(0, "", TextSplitChapterKind.LEADING)))
        val target = p.target(plan)
        assertEquals(epubRichBaseImportId(p.prepared.archiveSha256), target.stableImportId)
        val result = p.service.acquireRich(p.prepared, book, plan, target)
        assertEquals(1, result.units.size)
        assertNull(result.acquisition.splitPlanJson)
        val rich = assertNotNull(plain(result, 0).rich)
        assertEquals(book.images.size, rich.images.size)
        assertEquals(book.text, p.store.read(plain(result, 0).resource.blob)!!.decodeToString())
        val layout = (RichTextLayoutCodec.decode(p.store.read(rich.layout.blob)!!, rich.images.size) as RichLayoutDecoding.Decoded).layout
        assertEquals(book.layout.blocks, layout.blocks)
        assertEquals(book.layout.objects, layout.objects)
    }

    @Test
    fun aTargetOfAnotherIdentityIsRefusedAndNothingIsWritten() {
        val p = prepare(RichEpubFixtures.novelBook())
        val book = p.rich()
        val plan = book.detectorSplitPlan()
        val before = p.store.count
        val wrong = SyntheticEpub.baseTarget().copy(stableImportId = plan.splitImportId("local-epub:sha256:synthetic"))
        runCatching { p.service.acquireRich(p.prepared, book, plan, wrong) }.let { assertTrue(it.isFailure) }
        assertEquals(before, p.store.count)
    }

    @Test
    fun theOfflineStoreIsAskedOnceForTheTextTheLayoutsAndThePicturesTogether() {
        val asked = ArrayList<Long>()
        val store = InMemoryContentBlobStore()
        val book = RichEpubFixtures.novelBook()
        val service = EpubAcquisitionService(store, SyntheticEpub.extractor(book.entries()), authorizeOfflineStore = { asked += it })
        val prepared = service.prepare(EpubAcquisitionRequest(SyntheticEpub.baseTarget(), "archive".encodeToByteArray()))
        asked.clear()
        val rich = (service.analyzeForReading(prepared) as EpubReadingAnalysis.Readable).book
        val plan = rich.detectorSplitPlan()
        val result = service.acquireRich(prepared, rich, plan, Prepared(store, service, prepared).target(plan))
        assertEquals(listOf(result.manifests.distinctBlobBytes()), asked)
    }

    @Test
    fun aChapterWhoseStylesAreMoreThanALayoutHoldsKeepsItsBlocksAndIsCounted() {
        // 210,000 styled runs in one chapter: the book reads (its layout is cut into chapters), the chapter loses its spans.
        val p = prepare(
            SyntheticEpub(
                documents = 2,
                imageEvery = 0,
                navLabels = mapOf(0 to "一", 1 to "二"),
                body = { index -> if (index == 0) "<h2>一</h2><p>${"<b>字</b>".repeat(210_000)}</p>" else "<h2>二</h2><p>${"字".repeat(500)}</p>" },
            ),
        )
        val book = p.rich()
        val plan = book.detectorSplitPlan().let { detected ->
            if (detected.chapters.size >= 2) detected else TextSplitPlan(0, listOf(TextSplitChapter(0, "一", TextSplitChapterKind.HEADING), TextSplitChapter(book.text.indexOf("二"), "二", TextSplitChapterKind.HEADING)))
        }
        val result = p.service.acquireRich(p.prepared, book, plan, p.target(plan))

        val metadata = result.metadata
        assertEquals(1, metadata.layoutDegradedChapters)
        assertEquals(0, metadata.layoutlessChapters)
        val first = assertNotNull(plain(result, 0).rich)
        val layout = assertIs<RichLayoutDecoding.Decoded>(RichTextLayoutCodec.decode(p.store.read(first.layout.blob)!!, first.images.size)).layout
        assertTrue(layout.spans.isEmpty() && layout.blocks.isNotEmpty())
        // The other chapter is whole.
        val second = assertNotNull(plain(result, 1).rich)
        assertTrue(assertIs<RichLayoutDecoding.Decoded>(RichTextLayoutCodec.decode(p.store.read(second.layout.blob)!!, second.images.size)).layout.blocks.isNotEmpty())
    }

    @Test
    fun aBookWhosePicturesTheStoreHoldsAlreadyIsPublishedWithoutTheirBytes() {
        // The EPUB version is published first; the rich text claims its blobs and is given no way to read the pictures.
        val p = prepare(RichEpubFixtures.novelBook())
        p.service.publish(p.prepared)
        val book = p.rich()
        val plan = book.detectorSplitPlan()
        val before = p.store.count
        val withoutBytes = RichPackagePictures(p.service.picturesOf(p.prepared).resources) { null }

        val result = p.service.acquireRich(p.prepared.archiveSha256, withoutBytes, book, plan, p.target(plan))

        assertEquals(book.text, result.metadata.canonicalText)
        // Only the texts and layouts of the chapters are new blobs.
        assertEquals(before + plan.chapters.size * 2, p.store.count)
    }
}
