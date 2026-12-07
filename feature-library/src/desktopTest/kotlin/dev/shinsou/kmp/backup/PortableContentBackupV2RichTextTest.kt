package dev.shinsou.kmp.backup

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.shinsou.kmp.content.ContentFoundationRuntime
import dev.shinsou.kmp.content.access.ContentOperationGate
import dev.shinsou.kmp.content.access.HostContentBodyOfflineStoreAuthorizer
import dev.shinsou.kmp.content.acquisition.EpubAcquisitionRequest
import dev.shinsou.kmp.content.acquisition.EpubAcquisitionService
import dev.shinsou.kmp.content.acquisition.EpubArchiveEntry
import dev.shinsou.kmp.content.acquisition.EpubArchiveExtractor
import dev.shinsou.kmp.content.acquisition.EpubReadingAnalysis
import dev.shinsou.kmp.content.acquisition.LocalAcquisitionTarget
import dev.shinsou.kmp.content.acquisition.detectorSplitPlan
import dev.shinsou.kmp.content.acquisition.epubRichBaseImportId
import dev.shinsou.kmp.content.blob.InMemoryContentBlobStore
import dev.shinsou.kmp.content.transaction.ContentSyncMode
import dev.shinsou.kmp.data.AppSnapshot
import dev.shinsou.kmp.data.ShinsouRepository
import dev.shinsou.kmp.domain.content.ContentRepresentation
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
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * Docs/architecture/0010 stage R2: the layout and picture blobs of a rich book are referenced by its manifests, so a backup takes them
 * with the book and a restore gives the manifests back unchanged and every blob readable, without extracting anything again.
 */
class PortableContentBackupV2RichTextTest {
    private fun epub(): List<EpubArchiveEntry> {
        val list = ArrayList<EpubArchiveEntry>()
        fun add(path: String, bytes: ByteArray) {
            list += EpubArchiveEntry(path, bytes, compressedSizeBytes = bytes.size.toLong().coerceAtLeast(1))
        }
        add("mimetype", "application/epub+zip".encodeToByteArray())
        add(
            "META-INF/container.xml",
            ("<container xmlns=\"urn:oasis:names:tc:opendocument:xmlns:container\" version=\"1.0\"><rootfiles>" +
                "<rootfile full-path=\"OEBPS/content.opf\" media-type=\"application/oebps-package+xml\"/></rootfiles></container>").encodeToByteArray(),
        )
        add(
            "OEBPS/content.opf",
            buildString {
                append("<package xmlns=\"http://www.idpf.org/2007/opf\" unique-identifier=\"id\" version=\"3.0\">")
                append("<metadata xmlns:dc=\"http://purl.org/dc/elements/1.1/\"><dc:identifier id=\"id\">urn:uuid:rich</dc:identifier>")
                append("<dc:title>Rich</dc:title><dc:language>en</dc:language></metadata><manifest>")
                append("<item id=\"i0\" href=\"Images/p0.png\" media-type=\"image/png\"/><item id=\"i1\" href=\"Images/p1.png\" media-type=\"image/png\"/>")
                for (index in 0..1) append("<item id=\"d$index\" href=\"Text/c$index.xhtml\" media-type=\"application/xhtml+xml\"/>")
                append("</manifest><spine><itemref idref=\"d0\"/><itemref idref=\"d1\"/></spine></package>")
            }.encodeToByteArray(),
        )
        for (index in 0..1) {
            add("OEBPS/Images/p$index.png", byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, index.toByte(), 1, 2, 3))
            add(
                "OEBPS/Text/c$index.xhtml",
                ("<html xmlns=\"http://www.w3.org/1999/xhtml\"><head><title>c</title></head><body><h1>第${index + 1}章 標題</h1>" +
                    (1..8).joinToString("") { "<p>他走在回家的路上，想著今天發生的事情，心裡有些不安。<b>$index-$it</b></p>" } +
                    "<p><img src=\"../Images/p$index.png\" alt=\"插圖\"/></p></body></html>").encodeToByteArray(),
            )
        }
        return list
    }

    private fun grantFor(publication: dev.shinsou.kmp.domain.model.Publication) = RightsGrant(
        schemaVersion = RightsGrant.CURRENT_SCHEMA_VERSION,
        grantId = RightsGrantRef(GRANT),
        scope = RightsScope(publication.key, publication.acquisitions.single().id),
        provenance = RightsProvenance.HostPolicy("rich-test"),
        protectionScheme = ProtectionScheme.None,
        validFromEpochMillis = 0,
        validUntilEpochMillis = null,
        allowedOperations = ContentOperation.entries.toSet(),
    )

    @Test
    fun aRichBookComesBackFromABackupWithItsManifestsAndEveryBlob() = runBlocking {
        val source = InMemoryContentBlobStore()
        val service = EpubAcquisitionService(source, EpubArchiveExtractor { _, _ -> epub() })
        val prepared = service.prepare(EpubAcquisitionRequest(LocalAcquisitionTarget(PublicationKey(PUBLICATION), "Rich", "local-epub:sha256:rich"), "archive".encodeToByteArray()))
        val rich = (service.analyzeForReading(prepared) as EpubReadingAnalysis.Readable).book
        val plan = rich.detectorSplitPlan()
        assertEquals(2, plan.chapters.size)
        val target = LocalAcquisitionTarget(
            publicationKey = PublicationKey(PUBLICATION),
            publicationTitle = "Rich",
            stableImportId = plan.splitImportId(epubRichBaseImportId(prepared.archiveSha256)),
            acquiredAtEpochMillis = 100,
        )
        val result = service.acquireRich(prepared, rich, plan, target)
        val publication = result.publicationDraft.let { draft ->
            draft.copy(acquisitions = draft.acquisitions.map { it.copy(rightsGrantRef = RightsGrantRef(GRANT)) })
        }
        val state = BackupV2PortableState(
            legacySnapshot = AppSnapshot(),
            publications = listOf(publication),
            rightsGrants = listOf(grantFor(publication)),
        )
        val created = PortableContentBackupV2Service.create(
            state = state,
            candidates = BackupV2AttachmentCandidate.allOf(listOf(publication)),
            blobStore = source,
            operationGate = AllowAll,
            createdAtEpochMillis = 10,
        )
        assertTrue(created.envelope.manifest.omittedAttachments.isEmpty())
        val encoded = BackupV2BinaryCodec.encode(created.archive)
        val decoded = BackupV2BinaryCodec.decodeInspected(encoded)

        val database = Files.createTempFile("shinsou-backup-rich", ".sqlite")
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
            val restore = coordinator.restore(decoded.inspection, encoded)
            val expectedBlobs = result.manifests.flatMap { it.referencedBlobs }.distinctBy { it.blobId }
            assertEquals(expectedBlobs.size, restore.contentBlobCount)
            result.units.forEach { unit ->
                val restored = assertNotNull(foundation.publications.findUnit(unit.key)).unit
                assertEquals(unit, restored)
                val representation = restored.latestManifest!!.representations.single() as ContentRepresentation.PlainText
                val attachment = assertNotNull(representation.rich)
                assertTrue(foundation.blobStore.contains(attachment.layout.blob))
                assertTrue(attachment.images.isNotEmpty() && attachment.images.all { foundation.blobStore.contains(it.blob) })
                assertEquals(source.read(attachment.layout.blob)!!.toList(), foundation.blobStore.read(attachment.layout.blob)!!.toList())
            }
            foundation.close()
        } finally {
            driver.close()
            Files.deleteIfExists(database)
        }
    }

    private object AllowAll : ContentOperationGate {
        override fun decide(request: ContentAccessRequest, operation: ContentOperation): RightsDecision = RightsDecision.ALLOW
        override fun requireAllowed(request: ContentAccessRequest, operation: ContentOperation) = Unit
        override fun <T> execute(request: ContentAccessRequest, operation: ContentOperation, block: () -> T): T = block()
        override suspend fun <T> executeSuspending(request: ContentAccessRequest, operation: ContentOperation, block: suspend () -> T): T = block()
    }

    private companion object {
        const val PUBLICATION = "20000000-0000-5000-8000-0000000000a1"
        const val GRANT = "20000000-0000-5000-8000-0000000000a2"
    }
}
