package dev.shinsou.kmp.content.acquisition

import dev.shinsou.kmp.content.blob.ImportScratchDirectory
import dev.shinsou.kmp.content.blob.InMemoryContentBlobStore
import dev.shinsou.kmp.domain.content.ContentRepresentation
import dev.shinsou.kmp.domain.model.PublicationKey
import dev.shinsou.kmp.domain.model.Rfc9562UuidV5
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import okio.FileSystem
import okio.Path.Companion.toPath

/**
 * Stage S7 of docs/architecture/0011, the publication: the chapters of a rich book read in parts are published as the chapters of the
 * book read whole are (the same text, the same layout, the same pictures, shared with its EPUB version), a chapter at a time under
 * identities derived from the import, so an import that was interrupted is continued.
 */
class LargeRichAcquisitionTest {
    private class Both(
        val store: InMemoryContentBlobStore,
        val service: EpubAcquisitionService,
        val prepared: PreparedEpubAcquisition,
    )

    private fun withScratch(block: (ImportScratchDirectory) -> Unit) {
        val directory = FileSystem.SYSTEM_TEMPORARY_DIRECTORY.resolve("shinsou-large-rich-publish-${Random.nextLong().toULong()}".toPath())
        try {
            block(ImportScratchDirectory(directory.toString()))
        } finally {
            FileSystem.SYSTEM.deleteRecursively(directory, mustExist = false)
        }
    }

    private fun prepare(book: SyntheticEpub, checkpoint: () -> Unit = {}): Both {
        val store = InMemoryContentBlobStore()
        val service = EpubAcquisitionService(store, SyntheticEpub.extractor(book.entries()))
        return Both(store, service, service.prepare(EpubAcquisitionRequest(SyntheticEpub.baseTarget(), "archive".encodeToByteArray())))
    }

    private fun targetOf(id: String) = SyntheticEpub.baseTarget().copy(
        publicationKey = PublicationKey(Rfc9562UuidV5.derive(DEFAULT_LOCAL_ACQUISITION_NAMESPACE, "synthetic-large-rich-test:$id")),
        stableImportId = id,
    )

    private fun ContentAcquisitionResult<*>.plainOf(unit: Int) = representations[unit] as ContentRepresentation.PlainText

    @Test
    fun theChaptersAreThoseOfTheBookReadWholeWithTheirTextLayoutAndPictures() = withScratch { directory ->
        listOf(RichEpubFixtures.novelBook(), RichEpubFixtures.illustratedBook(), RichEpubFixtures.footnoteBook(), RichEpubFixtures.verticalBook("island")).forEach { fixture ->
            val whole = prepare(fixture)
            val parts = prepare(fixture)
            val rich = assertIs<EpubReadingAnalysis.Readable>(whole.service.analyzeForReading(whole.prepared)).book
            val session = directory.openSession()
            val large = assertIs<EpubReadingAnalysis.ReadableLarge>(parts.service.analyzeLargeForReading(parts.prepared, session)).book
            try {
                // The same chapters (the plan of the navigation; one chapter for a book that has not two).
                val plan = whole.service.richOutlinePlans(whole.prepared, rich).defaultPlan
                val largePlan = parts.service.richOutlinePlans(parts.prepared, large).defaultPlan
                assertEquals(plan.chapters.map { it.startUtf16 }, largePlan.chapters.map { it.startUtf16 })
                val expected = whole.service.acquireRich(whole.prepared, rich, plan, targetOf(plan.splitImportId(epubRichBaseImportId(whole.prepared.archiveSha256))))
                val base = epubRichBaseImportId(parts.prepared.archiveSha256)
                val actual = parts.service.acquireLargeRich(
                    parts.prepared.archiveSha256, parts.service.picturesOf(parts.prepared), large, largePlan, targetOf(largePlan.largeImportId(base)),
                )

                assertEquals(expected.units.size, actual.units.size)
                assertEquals(0, actual.metadata.layoutDegradedChapters + actual.metadata.layoutlessChapters)
                expected.units.indices.forEach { index ->
                    val left = expected.plainOf(index)
                    val right = actual.plainOf(index)
                    assertEquals(left.canonicalUtf16Length, right.canonicalUtf16Length)
                    assertEquals(whole.store.read(left.resource.blob)!!.decodeToString(), parts.store.read(right.resource.blob)!!.decodeToString(), "text of chapter $index")
                    val leftRich = assertNotNull(left.rich)
                    val rightRich = assertNotNull(right.rich)
                    // The units a link leads to are named by identities of the book's own import.
                    fun layoutOf(bytes: ByteArray) = bytes.decodeToString().replace(Regex("\"un\":\"[^\"]*\""), "\"un\":\"U\"")
                    assertEquals(layoutOf(whole.store.read(leftRich.layout.blob)!!), layoutOf(parts.store.read(rightRich.layout.blob)!!), "layout of chapter $index")
                    assertEquals(leftRich.images.map { it.id }, rightRich.images.map { it.id })
                    assertEquals(leftRich.images.map { it.blob.plaintextDigest }, rightRich.images.map { it.blob.plaintextDigest })
                    assertEquals(leftRich.writingMode, rightRich.writingMode)
                }
            } finally {
                large.close()
                session.close()
            }
        }
    }

    @Test
    fun aPictureIsStoredOnceWhateverBookItIsPublishedWithAndAnInterruptedImportIsContinued() = withScratch { directory ->
        val fixture = RichEpubFixtures.novelBook(chapters = 6)
        val parts = prepare(fixture)
        val epub = parts.service.publish(parts.prepared)
        val afterEpub = parts.store.count
        val pendingBefore = parts.store.pendingReceiptCount
        val session = directory.openSession()
        val large = assertIs<EpubReadingAnalysis.ReadableLarge>(parts.service.analyzeLargeForReading(parts.prepared, session)).book
        try {
            val plan = parts.service.richOutlinePlans(parts.prepared, large).defaultPlan
            val base = epubRichBaseImportId(parts.prepared.archiveSha256)
            val target = targetOf(plan.largeImportId(base))
            val pictures = parts.service.picturesOf(parts.prepared)
            // The import is stopped after three chapters.
            assertFailsWith<IllegalStateException> {
                parts.service.acquireLargeRich(parts.prepared.archiveSha256, pictures, large, plan, target, progress = { done, _ -> if (done == 3) error("stopped") })
            }
            assertEquals(pendingBefore, parts.store.pendingReceiptCount, "what was staged is given up")
            val kept = parts.store.count - afterEpub
            assertTrue(kept > 0, "the chapters it published stay in the store")

            val again = parts.service.acquireLargeRich(parts.prepared.archiveSha256, pictures, large, plan, target)
            assertTrue(again.metadata.reusedChapters > 0, "the chapters of the first try are claimed")
            assertEquals(plan.chapters.size, again.metadata.reusedChapters + again.metadata.publishedChapters)
            // Nothing is stored twice: the text and layout of each chapter, and not a picture beside those of the EPUB version.
            assertEquals(afterEpub + 2 * plan.chapters.size, parts.store.count)
            val resources = (epub.representation as ContentRepresentation.EpubSpine).packageGraph.resources.associateBy { it.id }
            again.representations.map { it as ContentRepresentation.PlainText }.flatMap { it.rich!!.images }.forEach { image ->
                assertEquals(resources.getValue(image.id).resource.blob, image.blob)
            }

            // The same file and plan is the same book: the identities do not change between the tries.
            val third = parts.service.acquireLargeRich(parts.prepared.archiveSha256, pictures, large, plan, target)
            assertEquals(again.manifests.map { it.manifestId }, third.manifests.map { it.manifestId })
            assertEquals(plan.chapters.size, third.metadata.reusedChapters)
        } finally {
            large.close()
            session.close()
        }
    }

    @Test
    fun aTargetThatIsNotTheIdOfTheFileAndItsPlanIsRefused() = withScratch { directory ->
        val parts = prepare(RichEpubFixtures.novelBook())
        val session = directory.openSession()
        val large = assertIs<EpubReadingAnalysis.ReadableLarge>(parts.service.analyzeLargeForReading(parts.prepared, session)).book
        try {
            val plan = parts.service.richOutlinePlans(parts.prepared, large).defaultPlan
            assertFailsWith<IllegalArgumentException> {
                parts.service.acquireLargeRich(parts.prepared.archiveSha256, parts.service.picturesOf(parts.prepared), large, plan, targetOf("another-id"))
            }
        } finally {
            large.close()
            session.close()
        }
    }
}
