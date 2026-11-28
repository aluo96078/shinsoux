package dev.shinsou.kmp.content.acquisition

import dev.shinsou.kmp.content.blob.InMemoryContentBlobStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** What real EPUB packages do that the first synthetic ones did not (docs/reports/0013 sections 4.10 and 8). */
class EpubRealWorldPackagesTest {
    private fun prose(chars: Int, seed: String = "他走在回家的路上，想著今天發生的事情。") =
        (1..chars / seed.length + 1).joinToString("") { "<p>$seed</p>" }

    private fun serviceOf(entries: List<EpubArchiveEntry>) =
        EpubAcquisitionService(InMemoryContentBlobStore(), SyntheticEpub.extractor(entries))

    /** The package of [book] with its `dc:identifier` changed by [edit]. */
    private fun withIdentifier(book: SyntheticEpub, edit: (String) -> String): List<EpubArchiveEntry> =
        book.entries().map { entry ->
            if (entry.path != "OEBPS/content.opf") {
                entry
            } else {
                val bytes = edit(entry.bytes.decodeToString()).encodeToByteArray()
                EpubArchiveEntry(entry.path, bytes, compressedSizeBytes = bytes.size.toLong())
            }
        }

    private val identifierElement = """<dc:identifier id="id">urn:uuid:synthetic</dc:identifier>"""

    @Test
    fun aPackageWhoseUniqueIdentifierIsNotThereIsStillABook() {
        val book = SyntheticEpub(documents = 3, imageEvery = 0, body = { "<h1>H$it</h1>${prose(1_500)}" })
        // The package names `id` as its unique identifier and has no dc:identifier at all.
        val service = serviceOf(withIdentifier(book) { it.replace(identifierElement, "") })
        val prepared = service.prepare(EpubAcquisitionRequest(SyntheticEpub.baseTarget(), "archive".encodeToByteArray()))
        assertEquals(null, prepared.metadata.uniqueIdentifier)
        assertEquals("id", prepared.metadata.uniqueIdentifierIdRef)
        assertIs<EpubReadingAnalysis.Readable>(service.analyzeForReading(prepared))
    }

    @Test
    fun anotherIdentifierStandsInForTheOneThePackageNamesAndLacks() {
        val book = SyntheticEpub(documents = 2, imageEvery = 0, body = { "<h1>H$it</h1>${prose(1_500)}" })
        val other = """<dc:identifier id="other">isbn:123</dc:identifier>"""
        val service = serviceOf(withIdentifier(book) { it.replace(identifierElement, other) })
        val prepared = service.prepare(EpubAcquisitionRequest(SyntheticEpub.baseTarget(), "archive".encodeToByteArray()))
        assertEquals("isbn:123", prepared.metadata.uniqueIdentifier)
    }

    @Test
    fun anIdentifierThePackageNamesIsStillTheOneUsed() {
        val book = SyntheticEpub(documents = 2, imageEvery = 0, body = { "<h1>H$it</h1>${prose(1_500)}" })
        val extra = """$identifierElement<dc:identifier id="other">isbn:123</dc:identifier>"""
        val service = serviceOf(withIdentifier(book) { it.replace(identifierElement, extra) })
        val prepared = service.prepare(EpubAcquisitionRequest(SyntheticEpub.baseTarget(), "archive".encodeToByteArray()))
        assertEquals("urn:uuid:synthetic", prepared.metadata.uniqueIdentifier)
    }

    private fun plansOf(book: SyntheticEpub): RichOutlinePlans {
        val service = serviceOf(book.entries())
        val prepared = service.prepare(EpubAcquisitionRequest(SyntheticEpub.baseTarget(), "archive".encodeToByteArray()))
        val rich = assertIs<EpubReadingAnalysis.Readable>(service.analyzeForReading(prepared)).book
        return service.richOutlinePlans(prepared, rich)
    }

    /** Two spine documents of 30 `Chapter N` headings each, more than 100,000 characters per document, and a navigation of just the two. */
    private fun fewHugeNavigationBook(headingTag: String) = SyntheticEpub(
        documents = 2,
        imageEvery = 0,
        body = { document -> (1..30).joinToString("") { "<$headingTag>Chapter ${document * 30 + it}</$headingTag>${prose(3_600)}" } },
    )

    @Test
    fun aNavigationOfFewHugeChaptersGivesWayToTheDetectorsChapters() {
        val plans = plansOf(fewHugeNavigationBook("p"))
        assertEquals(TextSplitPlanSource.DETECTOR, plans.defaultPlan.source)
        assertTrue(plans.defaultPlan.chapters.size >= 60, plans.defaultPlan.chapters.size.toString())
        // The navigation is still offered, after it.
        assertEquals(TextSplitPlanSource.NAVIGATION, plans.plans.last().source)
        assertEquals(2, plans.planFor(TextSplitPlanSource.NAVIGATION)!!.chapters.size)
    }

    @Test
    fun aNavigationOfFewChaptersGivesWayToGoodHeadingsToo() {
        val plans = plansOf(fewHugeNavigationBook("h2"))
        assertNotEquals(TextSplitPlanSource.NAVIGATION, plans.defaultPlan.source)
        assertEquals(TextSplitPlanSource.NAVIGATION, plans.plans.last().source)
    }

    @Test
    fun aNavigationThatMatchesTheBookStaysTheDefault() {
        val plans = plansOf(SyntheticEpub(documents = 5, imageEvery = 0, body = { "<h1>H$it</h1>${prose(1_500)}" }))
        assertEquals(TextSplitPlanSource.NAVIGATION, plans.defaultPlan.source)
    }

    @Test
    fun aHugeNavigationWithoutHeadingsInTheTextStaysTheDefault() {
        // 120,000 characters per document and no heading lines: the detector has only pieces cut by size, which are not chapters it found.
        val plans = plansOf(SyntheticEpub(documents = 2, imageEvery = 0, body = { prose(120_000) }))
        assertEquals(TextSplitPlanSource.NAVIGATION, plans.defaultPlan.source)
    }
}
