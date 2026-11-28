package dev.shinsou.kmp.content.acquisition

import dev.shinsou.kmp.content.blob.InMemoryContentBlobStore
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** What an EPUB larger than the size that was read whole before stage S6 may and may not be (docs/architecture/0011 stage S6). */
class EpubLargeArchiveRulesTest {
    private val book = SyntheticEpub(documents = 6, navLabels = mapOf(0 to "One", 2 to "Two", 4 to "Three"))

    private fun archive(extra: Map<String, ByteArray> = emptyMap()): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            (book.entries().map { it.path to it.bytes } + extra.toList()).forEach { (path, bytes) ->
                zip.putNextEntry(ZipEntry(path))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return output.toByteArray()
    }

    private fun service(policy: EpubAcquisitionPolicy = EpubAcquisitionPolicy(), store: InMemoryContentBlobStore = InMemoryContentBlobStore()) =
        EpubAcquisitionService(store, BoundedEpubArchiveExtractor(), policy = policy)

    private fun request(bytes: ByteArray) = EpubAcquisitionRequest(SyntheticEpub.baseTarget(), bytes)

    @Test
    fun aBookOverWhatMayBeReadAsTextIsToldToBeReadInItsOwnLayoutAndNothingOfItIsRead() {
        val bytes = archive()
        val large = service(EpubAcquisitionPolicy(legacyBodyBytes = 1_000))
        val preparedLarge = large.prepare(request(bytes))
        assertEquals(EpubLayoutRequirement.LARGE_BOOK, assertIs<EpubReadingAnalysis.LayoutRequired>(large.analyzeForReading(preparedLarge)).reason)
        assertEquals(EpubTextRejection.TOO_LARGE, assertIs<EpubTextAnalysis.Rich>(large.analyzePlainText(preparedLarge)).reason)
        // Within the limit the book is judged as before.
        val small = service()
        val analysis = small.analyzeForReading(small.prepare(request(bytes)))
        assertTrue(analysis !is EpubReadingAnalysis.LayoutRequired || analysis.reason != EpubLayoutRequirement.LARGE_BOOK, "$analysis")
    }

    @Test
    fun aBookThatExpandsToMoreThanTheTotalOfBeforeIsNotReadAsText() {
        // Entries of 40 KB in an archive under 64 KiB: each within the limit, together 800 KB over eight times it.
        val text = SyntheticEpub(documents = 20, body = { index -> "<p>$index " + "lorem ipsum dolor sit amet ".repeat(1_500) + "</p>" })
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            text.entries().forEach { entry ->
                zip.putNextEntry(ZipEntry(entry.path))
                zip.write(entry.bytes)
                zip.closeEntry()
            }
        }
        val bytes = output.toByteArray()
        val limits = EpubArchiveLimits(maximumCompressionRatio = 100_000.0)
        val policy = EpubAcquisitionPolicy(archiveLimits = limits, legacyBodyBytes = 64 * 1024)
        assertTrue(bytes.size < 64 * 1024, "the archive is ${bytes.size} bytes")
        val service = service(policy)
        val prepared = service.prepare(request(bytes))
        assertTrue(prepared.entries.none { it.byteSize > 64 * 1024 })
        assertTrue(prepared.entries.sumOf { it.byteSize } > 8L * 64 * 1024)
        assertEquals(EpubLayoutRequirement.LARGE_BOOK, assertIs<EpubReadingAnalysis.LayoutRequired>(service.analyzeForReading(prepared)).reason)
    }

    @Test
    fun inspectingABookGivesWhatPreparingDoesWithoutHashingAnEntry() {
        val bytes = archive()
        val service = service()
        val prepared = service.prepare(request(bytes))
        val inspection = service.inspect(request(bytes))
        assertEquals(prepared.metadata, inspection.metadata)
        assertEquals(service.navigationSplitPlan(prepared), inspection.navigationSplitPlan)
    }

    @Test
    fun aStylesheetIsReadWholeAsLargeAsItCouldBeBeforeButNoLargerThanAnXmlPartInALargeBook() {
        // The sheet the book's manifest names is about 6 MB, of text that does not compress away.
        val sheet = (0 until 400_000).joinToString("") { "x$it{y:${it * 7919 % 1009}}\n" }
        val styled = SyntheticEpub(documents = 2, css = sheet)
        val bytes = ByteArrayOutputStream().also { out ->
            ZipOutputStream(out).use { zip ->
                styled.entries().forEach { entry ->
                    zip.putNextEntry(ZipEntry(entry.path))
                    zip.write(entry.bytes)
                    zip.closeEntry()
                }
            }
        }.toByteArray()
        // A book of the old size reads it; a larger one (its limit lowered here) refuses it as it would an XML part of that size.
        service().prepare(EpubAcquisitionRequest(SyntheticEpub.baseTarget(), bytes))
        assertFailsWith<EpubAcquisitionException.InvalidPackage> {
            service(EpubAcquisitionPolicy(legacyBodyBytes = 1_000)).prepare(EpubAcquisitionRequest(SyntheticEpub.baseTarget(), bytes))
        }
    }

    @Test
    fun aBodyLargerThanTheStoreOrThePolicyTakesIsRefusedBeforeAnythingIsPublished() {
        val bytes = archive()
        val store = InMemoryContentBlobStore()
        assertFailsWith<EpubAcquisitionException.InvalidArchive> {
            service(EpubAcquisitionPolicy(maximumBodyBytes = 1_000), store).prepare(request(bytes))
        }
        assertEquals(0, store.count)
    }
}
