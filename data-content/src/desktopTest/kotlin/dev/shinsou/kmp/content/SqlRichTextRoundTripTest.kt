package dev.shinsou.kmp.content

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.shinsou.kmp.content.acquisition.EpubAcquisitionRequest
import dev.shinsou.kmp.content.acquisition.EpubAcquisitionService
import dev.shinsou.kmp.content.acquisition.EpubReadingAnalysis
import dev.shinsou.kmp.content.acquisition.EpubArchiveExtractor
import dev.shinsou.kmp.content.acquisition.LocalAcquisitionTarget
import dev.shinsou.kmp.content.acquisition.RichEpubFixtures
import dev.shinsou.kmp.content.acquisition.SyntheticEpub
import dev.shinsou.kmp.content.acquisition.detectorSplitPlan
import dev.shinsou.kmp.content.acquisition.epubRichBaseImportId
import dev.shinsou.kmp.content.transaction.ContentSyncMode
import dev.shinsou.kmp.domain.content.ContentRepresentation
import dev.shinsou.kmp.domain.content.RichLayoutDecoding
import dev.shinsou.kmp.domain.content.RichTextLayoutCodec
import dev.shinsou.kmp.domain.model.PublicationKey
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** A rich book commits to the SQL content store, survives a restart and reads back with its layout and pictures (docs/architecture/0010 stage R2). */
class SqlRichTextRoundTripTest {
    @Test
    fun aRichBookIsCommittedAndReadBackWithItsAttachmentsAfterARestart() {
        val directory = Files.createTempDirectory("content-rich-text")
        try {
            fun open(): Pair<ContentFoundationRuntime, JdbcSqliteDriver> {
                val driver = JdbcSqliteDriver("jdbc:sqlite:${directory.resolve("content.sqlite")}")
                return ContentFoundationRuntime(
                    driver,
                    contentBlobDirectoryPath = directory.resolve("blobs").toString(),
                    syncModeProvider = { ContentSyncMode.INACTIVE },
                ) to driver
            }
            val (first, firstDriver) = open()
            val book = RichEpubFixtures.novelBook()
            val service = EpubAcquisitionService(first.blobStore, EpubArchiveExtractor { _, _ -> book.entries() })
            val prepared = service.prepare(EpubAcquisitionRequest(SyntheticEpub.baseTarget(), "archive".encodeToByteArray()))
            val rich = (service.analyzeForReading(prepared) as EpubReadingAnalysis.Readable).book
            val plan = rich.detectorSplitPlan()
            val id = plan.splitImportId(epubRichBaseImportId(prepared.archiveSha256))
            val target: LocalAcquisitionTarget = SyntheticEpub.baseTarget()
                .copy(publicationKey = PublicationKey("55555555-5555-4555-8555-555555555555"), stableImportId = id)
            val result = service.acquireRich(prepared, rich, plan, target)
            first.transactions.commit(PublicationUnitReadFixture.batch(result))
            firstDriver.close()

            val (reopened, driver) = open()
            val wanted = result.units[1]
            val read = assertNotNull(reopened.publications.findUnit(wanted.key))
            assertEquals(wanted, read.unit)
            val representation = assertNotNull(read.unit.latestManifest).representations.single() as ContentRepresentation.PlainText
            val attachment = assertNotNull(representation.rich)
            assertEquals(result.manifests[1], read.unit.latestManifest)
            val layout = assertIs<RichLayoutDecoding.Decoded>(
                RichTextLayoutCodec.decode(assertNotNull(reopened.blobStore.read(attachment.layout.blob)), attachment.images.size),
            ).layout
            assertEquals(representation.canonicalUtf16Length, layout.textUtf16Length)
            assertTrue(attachment.images.all { reopened.blobStore.contains(it.blob) })
            assertEquals(1, attachment.images.size)
            driver.close()
        } finally {
            directory.toFile().deleteRecursively()
        }
    }
}
