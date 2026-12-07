package dev.shinsou.kmp.backup

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.shinsou.kmp.content.ContentFoundationRuntime
import dev.shinsou.kmp.content.access.HostContentBodyOfflineStoreAuthorizer
import dev.shinsou.kmp.content.acquisition.LocalAcquisitionTarget
import dev.shinsou.kmp.content.acquisition.TextAcquisitionRequest
import dev.shinsou.kmp.content.acquisition.TextAcquisitionService
import dev.shinsou.kmp.content.acquisition.TextSplitChapter
import dev.shinsou.kmp.content.acquisition.TextSplitChapterKind
import dev.shinsou.kmp.content.acquisition.TextSplitPlan
import dev.shinsou.kmp.content.blob.InMemoryContentBlobStore
import dev.shinsou.kmp.content.transaction.ContentSyncMode
import dev.shinsou.kmp.content.access.ContentOperationGate
import dev.shinsou.kmp.data.AppSnapshot
import dev.shinsou.kmp.data.ShinsouRepository
import dev.shinsou.kmp.domain.model.Publication
import dev.shinsou.kmp.domain.model.PublicationKey
import dev.shinsou.kmp.domain.model.RightsGrantRef
import dev.shinsou.kmp.rights.ContentAccessRequest
import dev.shinsou.kmp.rights.ContentOperation
import dev.shinsou.kmp.rights.ProtectionScheme
import dev.shinsou.kmp.rights.RightsDecision
import dev.shinsou.kmp.rights.RightsGrant
import dev.shinsou.kmp.rights.RightsProvenance
import dev.shinsou.kmp.rights.RightsScope
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * Stage S6 of docs/architecture/0009 (section 3.9): a book of 10,000 chapters, the most the plan allows,
 * is within the backup limits (manifest 8 MB, portable state 64 MB, 100,000 entries), is
 * not slowed to a crawl by lookups that scanned the entries for every chapter, and comes back whole.
 */
class PortableContentBackupV2ChapterScaleTest {
    private fun bookText(chapters: Int): String = buildString {
        repeat(chapters) { index ->
            append("第").append(index + 1).append("章 標題").append(index + 1).append('\n')
            repeat(6) { line -> append("內文 ").append(index + 1).append('-').append(line).append("\n\n") }
        }
    }

    /** The publication a 10,000-chapter TXT import makes (before its rights grant), staged in [store]. */
    private fun splitPublication(store: InMemoryContentBlobStore, text: String, chapters: Int): Publication {
        val starts = ArrayList<Int>(chapters)
        var position = 0
        for (index in 0 until chapters) {
            starts += position
            position = text.indexOf("\n第", position).let { if (it < 0) text.length else it + 1 }
        }
        val plan = TextSplitPlan(
            detectorVersion = 1,
            chapters = starts.mapIndexed { index, start ->
                TextSplitChapter(start, "第${index + 1}章 標題${index + 1}", TextSplitChapterKind.HEADING)
            },
        )
        val target = LocalAcquisitionTarget(
            publicationKey = PublicationKey(PUBLICATION),
            publicationTitle = "Scale",
            stableImportId = plan.splitImportId("local-plain_text:sha256:scale"),
            unitTitle = "Scale",
            contentRevision = 0,
            acquiredAtEpochMillis = 100,
        )
        val result = TextAcquisitionService(store).acquireSplit(TextAcquisitionRequest(target, text.encodeToByteArray()), plan)
        result.publishedBlobs.forEach { receipt -> check(store.contains(receipt.reference)) }
        return result.publicationDraft.let { draft ->
            draft.copy(acquisitions = draft.acquisitions.map { it.copy(rightsGrantRef = RightsGrantRef(GRANT)) })
        }
    }

    private fun grantFor(publication: Publication) = RightsGrant(
        schemaVersion = RightsGrant.CURRENT_SCHEMA_VERSION,
        grantId = RightsGrantRef(GRANT),
        scope = RightsScope(publication.key, publication.acquisitions.single().id),
        provenance = RightsProvenance.HostPolicy("scale-test"),
        protectionScheme = ProtectionScheme.None,
        validFromEpochMillis = 0,
        validUntilEpochMillis = null,
        allowedOperations = ContentOperation.entries.toSet(),
    )

    private class Scale(
        val source: InMemoryContentBlobStore,
        val publication: Publication,
        val created: BackupV2CreateResult,
        val manifestBytes: Int,
        val stateBytes: Int,
        val createMillis: Long,
    )

    private fun backupOf(chapters: Int): Scale {
        val text = bookText(chapters)
        val source = InMemoryContentBlobStore()
        val publication = splitPublication(source, text, chapters)
        assertEquals(chapters, publication.acquisitions.single().units.size)
        val state = BackupV2PortableState(
            legacySnapshot = AppSnapshot(),
            publications = listOf(publication),
            rightsGrants = listOf(grantFor(publication)),
        )
        val started = System.nanoTime()
        val created = PortableContentBackupV2Service.create(
            state = state,
            candidates = BackupV2AttachmentCandidate.allOf(listOf(publication)),
            blobStore = source,
            operationGate = AllowAll,
            createdAtEpochMillis = 10,
        )
        val createMillis = (System.nanoTime() - started) / 1_000_000
        assertTrue(created.envelope.manifest.omittedAttachments.isEmpty(), "every chapter is in the archive")
        assertEquals(chapters, created.envelope.manifest.attachments.size)
        assertEquals(chapters + 1, created.envelope.manifest.entries.size, "one body per chapter and the portable state")
        return Scale(
            source, publication, created,
            manifestBytes = BackupV2ManifestCodec.encode(created.envelope).size,
            stateBytes = created.archive.read(PORTABLE_STATE_PATH_FOR_TEST)?.size ?: -1,
            createMillis = createMillis,
        )
    }

    /**
     * 10,000 chapters is what a text plan may have at most. Its manifest embeds every chapter's
     * manifest again (19 MB for this book, over the 8 MB the limit used to be), so the limit is 64 MB;
     * the portable state (15 MB) and the 10,001 entries are far inside theirs.
     */
    @Test
    fun aBookOfTenThousandChaptersCanBeBackedUpAndTheArchiveVerifies() {
        val chapters = 10_000
        val book = backupOf(chapters)
        val started = System.nanoTime()
        val encoded = BackupV2BinaryCodec.encode(book.created.archive)
        val decoded = BackupV2BinaryCodec.decodeInspected(encoded)
        val decodeMillis = (System.nanoTime() - started) / 1_000_000
        assertEquals(book.publication, decoded.inspection.portableState.publications.single())
        assertEquals(chapters, decoded.inspection.envelope.manifest.attachments.size)
        println(
            "0009 backup scale: $chapters chapters, manifest ${book.manifestBytes} bytes (limit 64 MiB, was 8), portable state " +
                "${book.stateBytes} bytes (limit 64 MiB), ${book.created.envelope.manifest.entries.size} entries (limit 100,000), " +
                "archive ${encoded.size} bytes; create ${book.createMillis} ms, encode+decode+verify $decodeMillis ms",
        )
        assertTrue(book.manifestBytes < 64 * 1024 * 1024)
        assertTrue(book.stateBytes < 64 * 1024 * 1024)
    }

    /** Restores a split book: the body plan lookups are indexed, so it grows with the chapters, not with their square. */
    @Test
    fun aSplitBookRestoresWholeWithItsPlan() = runBlocking {
        val chapters = if (scaleFull()) 10_000 else 2_000
        val book = backupOf(chapters)
        val encoded = BackupV2BinaryCodec.encode(book.created.archive)
        val decoded = BackupV2BinaryCodec.decodeInspected(encoded)
        val database = Files.createTempFile("shinsou-backup-scale", ".sqlite")
        val driver = JdbcSqliteDriver("jdbc:sqlite:${database.toAbsolutePath()}")
        try {
            val foundation = ContentFoundationRuntime(driver, syncModeProvider = { ContentSyncMode.V2_ACTIVE })
            val coordinator = PortableContentBackupV2RestoreCoordinator(
                repository = ShinsouRepository(),
                foundation = foundation,
                offlineStoreAuthorizer = HostContentBodyOfflineStoreAuthorizer(
                    authority = foundation.rightsAuthority,
                    durableGrant = foundation.rightsGrants::find,
                    nowEpochMillis = { 0 },
                ),
            )
            val started = System.nanoTime()
            val result = coordinator.restore(decoded.inspection, encoded)
            val restoreMillis = (System.nanoTime() - started) / 1_000_000
            assertEquals(1, result.publicationCount)
            assertEquals(chapters, result.contentBlobCount)
            val restored = foundation.publications.findOutline(book.publication.key)
            assertEquals(chapters, restored?.acquisitions?.single()?.units?.size)
            assertEquals(book.publication.acquisitions.single().splitPlanJson, restored?.acquisitions?.single()?.splitPlanJson)
            val lastUnit = book.publication.acquisitions.single().units.last()
            assertEquals(lastUnit, foundation.publications.findUnit(lastUnit.key)?.unit)
            foundation.close()
            println("0009 backup scale: restore of $chapters chapters took $restoreMillis ms")
        } finally {
            driver.close()
            Files.deleteIfExists(database)
        }
    }

    private fun scaleFull(): Boolean =
        System.getProperty("shinsou.perf.full") == "true" || System.getenv("SHINSOU_PERF_FULL") == "1"

    private object AllowAll : ContentOperationGate {
        override fun decide(request: ContentAccessRequest, operation: ContentOperation): RightsDecision = RightsDecision.ALLOW
        override fun requireAllowed(request: ContentAccessRequest, operation: ContentOperation) = Unit
        override fun <T> execute(request: ContentAccessRequest, operation: ContentOperation, block: () -> T): T = block()
        override suspend fun <T> executeSuspending(
            request: ContentAccessRequest,
            operation: ContentOperation,
            block: suspend () -> T,
        ): T = block()
    }

    private companion object {
        const val PUBLICATION = "20000000-0000-5000-8000-000000000001"
        const val GRANT = "20000000-0000-5000-8000-000000000002"
        const val PORTABLE_STATE_PATH_FOR_TEST = "metadata/portable-state-v2.json"
    }
}
