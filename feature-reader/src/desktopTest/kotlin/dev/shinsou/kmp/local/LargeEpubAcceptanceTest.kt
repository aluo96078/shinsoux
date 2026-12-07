package dev.shinsou.kmp.local

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.shinsou.kmp.content.ContentFoundationRuntime
import dev.shinsou.kmp.content.acquisition.BoundedEpubArchiveExtractor
import dev.shinsou.kmp.content.transaction.ContentSyncMode
import dev.shinsou.kmp.contract.ImportedDocument
import dev.shinsou.kmp.contract.LocalEpubLayoutReason
import dev.shinsou.kmp.contract.LocalTextSplitChoice
import dev.shinsou.kmp.contract.LocalTextSplitQuestion
import dev.shinsou.kmp.data.ShinsouRepository
import dev.shinsou.kmp.domain.content.ContentRepresentation
import dev.shinsou.kmp.domain.content.EpubSpineNavigation
import dev.shinsou.kmp.reader.EpubPublicationResourceResolver
import dev.shinsou.kmp.reader.EpubRenderMemoryPolicy
import dev.shinsou.kmp.reader.EpubRenderRequestFactory
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * Stage S6 of docs/architecture/0011: an EPUB of any size imports in the memory of a phone, as an EPUB (its own layout), and opens in the EPUB
 * reader. The book is [SyntheticBigEpubSource]: STORED entries that do not compress and DEFLATE entries that do, a ZIP64 archive,
 * a document per chapter naming one big entry or two.
 *
 * With `SHINSOU_PERF_LARGE=1` and `SHINSOU_PERF_HEAP=96m` (the build passes it as `-Xmx`) the archive is of `SHINSOU_PERF_S6_MIB` MiB
 * (2900 by default: an archive of about 3 GiB): about 70% STORED entries and the rest DEFLATE entries that expand to about three times their size. Without them
 * (every CI run) the archive is a few MiB and what the rich text may be is lowered to one, so the same path runs in a second.
 */
class LargeEpubAcceptanceTest {
    private val large = System.getProperty("shinsou.perf.large") == "true" || System.getenv("SHINSOU_PERF_LARGE") == "1"
    private val totalMib: Long = if (large) System.getenv("SHINSOU_PERF_S6_MIB")?.toLongOrNull() ?: 2900L else 8L
    private val zip64: Boolean = System.getenv("SHINSOU_PERF_S6_ZIP64") != "0"

    private fun book(): SyntheticBigEpubSource {
        val storedEntries = if (large) 4 else 2
        val deflatedEntries = 2
        val storedBytes = totalMib * MIB * 70 / 100 / storedEntries
        // About a third of the archive's share of deflated bodies is what they compress to; prose of 200 glyphs compresses about threefold.
        val deflatedBytes = (totalMib * MIB * 25 / 100 * 3 / deflatedEntries / MIB).coerceAtLeast(1) * MIB
        return SyntheticBigEpubSource(storedEntries, storedBytes, deflatedEntries, deflatedBytes, textDocuments = 24, zip64 = zip64, seed = 6)
    }

    @Test
    fun aBigEpubImportsAsAnEpubAndItsChaptersOpenInTheReader() {
        val source = book()
        val directory = Files.createTempDirectory("shinsou-large-s6")
        val driver = JdbcSqliteDriver("jdbc:sqlite:${directory.resolve("content.sqlite").toAbsolutePath()}")
        val report = PerfReport("S6 EPUB archive ${source.byteSize / MIB} MiB (zip64=$zip64), ${source.entryCount} entries", REPORT_FILE)
        try {
            val foundation = ContentFoundationRuntime(
                driver,
                contentBlobDirectoryPath = directory.resolve("content-blobs").toString(),
                syncModeProvider = { ContentSyncMode.V2_ACTIVE },
            )
            val repository = ShinsouRepository()
            val manager = LocalContentManager(
                repository,
                PerfNoFiles(),
                contentFoundation = foundation,
                epubArchiveExtractor = BoundedEpubArchiveExtractor(),
                migrationStore = PerfMemoryStore(),
                legacyEpubBytes = if (large) dev.shinsou.kmp.content.acquisition.LEGACY_EPUB_BODY_BYTES else MIB,
            )
            report.note("max heap: ${Runtime.getRuntime().maxMemory() / MIB} MB; large=$large; archive bytes: ${source.byteSize}")
            System.gc()
            report.resetPeak()
            var question: LocalTextSplitQuestion? = null
            val started = System.nanoTime()
            val result = runBlocking {
                manager.importLocalDocuments(
                    listOf(ImportedDocument("big.epub", source)),
                    // The app tells the user the book is read in its own layout, who takes it as it is.
                    chooseTextSplit = { asked ->
                        question = asked
                        LocalTextSplitChoice(planJson = "", keepEpubLayout = true)
                    },
                ).single()
            }
            val importMillis = (System.nanoTime() - started) / 1_000_000
            report.record("import (probe, digest pass, publish, commit)", importMillis)
            report.note("import peak sampled heap: ${report.peakUsedBytes / MIB} MB")
            // The book is read as text a document at a time (docs/architecture/0011 stage S7) and the user, asked, keeps its layout.
            assertNotNull(question)

            val blobBytes = sizeOf(directory.resolve("content-blobs"))
            report.note("blobs: ${foundation.blobStore.count}; blob directory ${blobBytes / MIB} MB (archive ${source.byteSize / MIB} MB kept)")
            val chapters = repository.currentSnapshot.chapters.filter { it.mangaId == result.mangaId }.sortedBy { it.chapterNumber }
            assertEquals(24, chapters.size)
            assertEquals(source.entryCount + 1, foundation.blobStore.count, "the archive and one blob per entry")
            assertEquals(0, foundation.blobStore.pendingReceiptCount)
            assertEquals(0, directory.resolve("content-blobs/import-scratch").toFile().list()?.size ?: 0, "no scratch files")

            // The archive kept is the archive picked, byte for byte.
            val archive = foundation.publications.all().single().acquisitions.single().units.first().latestManifest!!
                .representations.single().let { it as ContentRepresentation.EpubSpine }.packageGraph.archive
            assertEquals(source.byteSize, archive.byteSize)
            assertEquals(sha256Of(source), archive.plaintextDigest)
            report.resetPeak()
            report.step("verify the kept archive (streamed)") { assertTrue(foundation.blobStore.verify(archive)) }
            report.note("verify peak sampled heap: ${report.peakUsedBytes / MIB} MB")

            // Open every kind of chapter in the EPUB reader's path: its document, and a big resource it names, refused in bounds.
            val bigEntries = source.bigEntryCount
            report.resetPeak()
            val refusals = report.step("open chapters in the EPUB reader") {
                // The chapters that name a big entry, and the last.
                (0 until bigEntries + 1).map { if (it == bigEntries) 23 else it }.map { index -> runBlocking { openChapter(manager, foundation, result.mangaId, chapters[index].id, index) } }
            }
            report.note("reader peak sampled heap: ${report.peakUsedBytes / MIB} MB; big resources refused in bounds: ${refusals.sum()}")
            assertEquals(bigEntries, refusals.sum(), "every big entry a chapter names is refused, not read")
        } finally {
            report.finish()
            driver.close()
            directory.toFile().deleteRecursively()
        }
    }

    /** Opens chapter [index]: its document is rendered, and each resource it names that is larger than a response may be is refused with a bound, not read. */
    private suspend fun openChapter(
        manager: LocalContentManager,
        foundation: ContentFoundationRuntime,
        mangaId: Long,
        chapterId: Long,
        index: Int,
    ): Int {
        val session = assertNotNull(manager.loadReaderChapter(mangaId, chapterId).typedSession)
        val navigation = session.content.navigation as EpubSpineNavigation
        val request = EpubRenderRequestFactory(foundation.blobStore).create(navigation = navigation, documentIndex = 0)
        // A response is at most 32 MiB in the app; the small CI archive lowers it to 1 MiB so the same refusal is exercised.
        val policy = if (large) EpubRenderMemoryPolicy() else EpubRenderMemoryPolicy(MIB.toInt(), MIB.toInt(), MIB.toInt(), 512 * 1024)
        val resolver = EpubPublicationResourceResolver(request, policy)
        val document = assertNotNull(resolver.resolve(request.documentUrl)).bytes.decodeToString()
        assertTrue("第${index + 1}章" in document, "the chapter $index document is its own")
        var refused = 0
        request.publisherResources.filter { it.href.contains("/Media/") || it.href.contains("/Data/") }.forEach { resource ->
            val size = navigation.representation.packageGraph.resources.single { it.href == resource.href }.resource.blob.byteSize
            if (size > resolver.memoryPolicy.maximumResolvedResourceBytes) {
                assertFailsWith<IllegalArgumentException>(resource.href) { resolver.resolve(request.publicationRootUrl + resource.href) }
                refused++
            }
        }
        return refused
    }

    private fun sha256Of(source: SyntheticBigEpubSource): String {
        val digest = MessageDigest.getInstance("SHA-256")
        var offset = 0L
        while (offset < source.byteSize) {
            val count = minOf(1L shl 20, source.byteSize - offset).toInt()
            digest.update(source.read(offset, count))
            offset += count
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun sizeOf(path: Path): Long = if (!Files.exists(path)) 0 else Files.walk(path).use { stream ->
        stream.filter { Files.isRegularFile(it) }.mapToLong { Files.size(it) }.sum()
    }

    private companion object {
        const val MIB = 1024L * 1024L
        const val REPORT_FILE = "0011-perf.txt"
    }
}
