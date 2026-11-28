package dev.shinsou.kmp.backup

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.shinsou.kmp.annotation.ContentAnnotation
import dev.shinsou.kmp.annotation.ContentAnnotationKind
import dev.shinsou.kmp.content.ContentFoundationRuntime
import dev.shinsou.kmp.content.access.ContentOperationGate
import dev.shinsou.kmp.content.access.HostContentBodyOfflineStoreAuthorizer
import dev.shinsou.kmp.content.acquisition.EpubAcquisitionRequest
import dev.shinsou.kmp.content.acquisition.EpubAcquisitionService
import dev.shinsou.kmp.content.acquisition.EpubArchiveEntry
import dev.shinsou.kmp.content.acquisition.EpubArchiveExtractor
import dev.shinsou.kmp.content.acquisition.EpubSplitBudget
import dev.shinsou.kmp.content.acquisition.LocalAcquisitionTarget
import dev.shinsou.kmp.content.blob.InMemoryContentBlobStore
import dev.shinsou.kmp.content.readExternalSpine
import dev.shinsou.kmp.content.transaction.ContentSyncMode
import dev.shinsou.kmp.data.AppSnapshot
import dev.shinsou.kmp.data.ShinsouRepository
import dev.shinsou.kmp.domain.content.ExternalEpubSpine
import dev.shinsou.kmp.domain.model.Chapter
import dev.shinsou.kmp.domain.model.History
import dev.shinsou.kmp.domain.model.Manga
import dev.shinsou.kmp.domain.model.Publication
import dev.shinsou.kmp.domain.model.PublicationKey
import dev.shinsou.kmp.domain.model.ReadingLocator
import dev.shinsou.kmp.domain.model.ReadingRange
import dev.shinsou.kmp.domain.model.ReadingScope
import dev.shinsou.kmp.domain.model.RightsGrantRef
import dev.shinsou.kmp.domain.model.Rfc9562UuidV5
import dev.shinsou.kmp.domain.model.TextQuote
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
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * docs/architecture/0011 section 6.2: a library with a book whose chapters keep their metadata in blobs is backed up in parts (format 3),
 * comes back with its content, progress, bookmarks and annotations, and is refused by an app that reads only format 2 by its container;
 * a library without one is backed up in format 2, as before.
 */
class PortableContentBackupV3Test {
    private val documents = 40

    private fun epub(): List<EpubArchiveEntry> {
        val list = ArrayList<EpubArchiveEntry>()
        fun add(path: String, text: String) {
            val bytes = text.encodeToByteArray()
            list += EpubArchiveEntry(path, bytes, compressedSizeBytes = bytes.size.toLong().coerceAtLeast(1))
        }
        add("mimetype", "application/epub+zip")
        add(
            "META-INF/container.xml",
            "<container xmlns=\"urn:oasis:names:tc:opendocument:xmlns:container\" version=\"1.0\"><rootfiles>" +
                "<rootfile full-path=\"OEBPS/content.opf\" media-type=\"application/oebps-package+xml\"/></rootfiles></container>",
        )
        add(
            "OEBPS/content.opf",
            buildString {
                append("<package xmlns=\"http://www.idpf.org/2007/opf\" unique-identifier=\"id\" version=\"3.0\">")
                append("<metadata xmlns:dc=\"http://purl.org/dc/elements/1.1/\"><dc:identifier id=\"id\">urn:uuid:segmented</dc:identifier>")
                append("<dc:title>Segmented</dc:title><dc:language>zh</dc:language></metadata><manifest>")
                append("<item id=\"nav\" href=\"nav.xhtml\" media-type=\"application/xhtml+xml\" properties=\"nav\"/>")
                for (index in 0 until documents) {
                    append("<item id=\"d$index\" href=\"Text/c$index.xhtml\" media-type=\"application/xhtml+xml\"/>")
                    append("<item id=\"i$index\" href=\"Images/p$index.png\" media-type=\"image/png\"/>")
                }
                append("</manifest><spine>")
                for (index in 0 until documents) append("<itemref idref=\"d$index\"/>")
                append("</spine></package>")
            },
        )
        add(
            "OEBPS/nav.xhtml",
            "<html xmlns=\"http://www.w3.org/1999/xhtml\" xmlns:epub=\"http://www.idpf.org/2007/ops\"><body><nav epub:type=\"toc\"><ol>" +
                (0 until documents).joinToString("") { "<li><a href=\"Text/c$it.xhtml\">第${it + 1}章</a></li>" } + "</ol></nav></body></html>",
        )
        for (index in 0 until documents) {
            list += EpubArchiveEntry("OEBPS/Images/p$index.png", byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, index.toByte()), 5)
            add(
                "OEBPS/Text/c$index.xhtml",
                "<html xmlns=\"http://www.w3.org/1999/xhtml\"><head><title>c</title></head><body><h1>第${index + 1}章</h1>" +
                    "<p>合成的內文，第 $index 份文件。</p><p><img src=\"../Images/p$index.png\" alt=\"圖\"/></p></body></html>",
            )
        }
        return list
    }

    /** A publication of [documents] chapters whose metadata is kept in blobs (the rows are made small, so a small book is one), staged in [store]. */
    private fun externalBook(store: InMemoryContentBlobStore): Publication {
        val service = EpubAcquisitionService(store, EpubArchiveExtractor { _, _ -> epub() }, splitBudget = EpubSplitBudget(20_000, 20_000))
        val base = LocalAcquisitionTarget(PublicationKey(PUBLICATION), "Segmented", BASE_IMPORT_ID, acquiredAtEpochMillis = 100)
        val prepared = service.prepare(EpubAcquisitionRequest(base, "archive".encodeToByteArray()))
        assertTrue(prepared.externalMetadata)
        val split = assertNotNull(service.prepareSplit(prepared, targetFor = { plan ->
            base.copy(publicationKey = PublicationKey(Rfc9562UuidV5.derive(NAMESPACE, plan.splitImportId(BASE_IMPORT_ID))), stableImportId = plan.splitImportId(BASE_IMPORT_ID))
        }))
        val result = service.publishSplit(split)
        return result.publicationDraft.let { draft ->
            draft.copy(acquisitions = draft.acquisitions.map { it.copy(rightsGrantRef = RightsGrantRef(GRANT)) })
        }.also { publication ->
            assertTrue(publication.units.all { unit -> unit.manifestRevisions.single().representations.single() is ExternalEpubSpine })
        }
    }

    private fun grantFor(publication: Publication) = RightsGrant(
        schemaVersion = RightsGrant.CURRENT_SCHEMA_VERSION,
        grantId = RightsGrantRef(GRANT),
        scope = RightsScope(publication.key, publication.acquisitions.single().id),
        provenance = RightsProvenance.HostPolicy("segmented-test"),
        protectionScheme = ProtectionScheme.None,
        validFromEpochMillis = 0,
        validUntilEpochMillis = null,
        allowedOperations = ContentOperation.entries.toSet(),
    )

    /** The state of a library of [publication], with progress, a bookmark, a history row and an annotation of its fourth chapter. */
    private fun stateOf(publication: Publication): BackupV2PortableState {
        val acquisition = publication.acquisitions.single()
        val unit = acquisition.units[3]
        val scope = ReadingScope(ReadingScope.CURRENT_SCHEMA_VERSION, publication.key, acquisition.id, unit.key, 0)
        val quote = TextQuote(exact = "合成", prefix = "", suffix = "的內文")
        val annotation = ContentAnnotation(
            schemaVersion = ContentAnnotation.CURRENT_SCHEMA_VERSION,
            annotationId = ANNOTATION,
            kind = ContentAnnotationKind.NOTE,
            range = ReadingRange(
                start = ReadingLocator.Text(scope.schemaVersion, scope, "body", "paragraph-0", 0, quote = quote),
                end = ReadingLocator.Text(scope.schemaVersion, scope, "body", "paragraph-0", 2),
                quote = quote,
            ),
            body = "第四章的註解",
            createdAtEpochMillis = 1,
            updatedAtEpochMillis = 1,
        )
        val chapters = acquisition.units.mapIndexed { index, chapter ->
            Chapter(
                id = 10L + index, mangaId = 1, url = "typed:${chapter.key.value}", name = chapter.title,
                read = index < 3, bookmark = index == 3, lastPageRead = if (index == 3) 7 else 0, chapterNumber = index + 1.0,
            )
        }
        return BackupV2PortableState(
            legacySnapshot = AppSnapshot(
                mangas = listOf(Manga(id = 1, source = 0, url = "typed:${publication.key.value}", title = "Segmented", favorite = true)),
                chapters = chapters,
                histories = listOf(History(id = 1, chapterId = 13, lastRead = 1_000, timeRead = 60_000)),
            ),
            publications = listOf(publication),
            annotations = listOf(annotation),
            rightsGrants = listOf(grantFor(publication)),
        )
    }

    private fun backupOf(state: BackupV2PortableState, store: InMemoryContentBlobStore): BackupV2CreateResult = PortableContentBackupV2Service.create(
        state = state,
        candidates = BackupV2AttachmentCandidate.allOf(state.publications),
        blobStore = store,
        operationGate = AllowAll,
        createdAtEpochMillis = 10,
    )

    @Test
    fun aBookWithMetadataInBlobsIsBackedUpInPartsAndComesBackWithItsProgressBookmarksAndAnnotations() = runBlocking {
        val source = InMemoryContentBlobStore()
        val publication = externalBook(source)
        val state = stateOf(publication)
        val created = backupOf(state, source)

        val paths = created.archive.paths
        assertTrue(PortableContentBackupV3.MANIFEST_PATH in paths && "manifest.json" !in paths, "$paths")
        assertTrue(paths.any { it.startsWith("metadata/units/") } && paths.any { it.startsWith("index/entries-") }, "$paths")
        // The state part holds the outline only: no manifest is in it.
        val stateJson = assertNotNull(created.archive.read(PORTABLE_STATE_V3_PATH)).decodeToString()
        assertFalse("manifestRevisions\":[{" in stateJson)
        assertTrue(created.envelope.manifest.omittedAttachments.isEmpty())

        val encoded = BackupV2BinaryCodec.encode(created.archive)
        // The container is version 2: an app that reads only version 1 refuses it before it reads anything ("container version is unsupported").
        assertEquals(2, java.nio.ByteBuffer.wrap(encoded, 8, 4).int)
        val decoded = BackupV2BinaryCodec.decodeInspected(encoded)
        assertEquals(state.publications, decoded.inspection.portableState.publications)
        assertEquals(state.annotations, decoded.inspection.portableState.annotations)
        assertEquals(SHINSOU_CONTENT_BACKUP_SEGMENTED_FORMAT_VERSION, decoded.inspection.envelope.manifest.formatVersion)

        val database = Files.createTempFile("shinsou-backup-segmented", ".sqlite")
        val driver = JdbcSqliteDriver("jdbc:sqlite:${database.toAbsolutePath()}")
        try {
            val repository = ShinsouRepository()
            val foundation = ContentFoundationRuntime(driver, syncModeProvider = { ContentSyncMode.V2_ACTIVE })
            val coordinator = PortableContentBackupV2RestoreCoordinator(
                repository = repository,
                foundation = foundation,
                offlineStoreAuthorizer = HostContentBodyOfflineStoreAuthorizer(
                    authority = foundation.rightsAuthority,
                    durableGrant = foundation.rightsGrants::find,
                    nowEpochMillis = { 0 },
                ),
            )
            val restore = coordinator.restore(decoded.inspection, encoded)
            val expectedBlobs = publication.units.flatMap { it.manifestRevisions.single().referencedBlobs }.distinctBy { it.blobId }
            assertEquals(expectedBlobs.size, restore.contentBlobCount)
            publication.units.forEach { unit ->
                val restored = assertNotNull(foundation.publications.findUnit(unit.key)).unit
                assertEquals(unit, restored)
                val stub = restored.latestManifest!!.representations.single() as ExternalEpubSpine
                // Its metadata reads back from the restored store, and every body it names is there with the same bytes.
                val spine = assertNotNull(foundation.blobStore.readExternalSpine(stub))
                assertEquals(source.read(stub.metadata)!!.toList(), foundation.blobStore.read(stub.metadata)!!.toList())
                spine.packageGraph.resources.forEach { resource ->
                    assertEquals(source.read(resource.resource.blob)!!.toList(), foundation.blobStore.read(resource.resource.blob)!!.toList())
                }
            }
            assertEquals(state.legacySnapshot.chapters, repository.currentSnapshot.chapters)
            assertEquals(state.legacySnapshot.histories, repository.currentSnapshot.histories)
            assertEquals(state.annotations, foundation.annotations.list(includeTombstones = true))
            assertEquals(6L, schemaFormat(driver), "the restored database is marked for the format that reads it")
            foundation.close()
        } finally {
            driver.close()
            Files.deleteIfExists(database)
        }
    }

    @Test
    fun aLibraryWithoutMetadataInBlobsIsBackedUpInFormatTwoAsBefore() {
        val store = InMemoryContentBlobStore()
        val service = EpubAcquisitionService(store, EpubArchiveExtractor { _, _ -> epub() })
        val base = LocalAcquisitionTarget(PublicationKey(PUBLICATION), "Whole", BASE_IMPORT_ID, acquiredAtEpochMillis = 100)
        val result = service.acquire(EpubAcquisitionRequest(base, "archive".encodeToByteArray()))
        val publication = result.publicationDraft.let { draft ->
            draft.copy(acquisitions = draft.acquisitions.map { it.copy(rightsGrantRef = RightsGrantRef(GRANT)) })
        }
        val created = backupOf(BackupV2PortableState(legacySnapshot = AppSnapshot(), publications = listOf(publication), rightsGrants = listOf(grantFor(publication))), store)
        assertTrue("manifest.json" in created.archive.paths && PortableContentBackupV3.MANIFEST_PATH !in created.archive.paths)
        val encoded = BackupV2BinaryCodec.encode(created.archive)
        assertEquals(1, java.nio.ByteBuffer.wrap(encoded, 8, 4).int)
        assertEquals(SHINSOU_CONTENT_BACKUP_FORMAT_VERSION, BackupV2BinaryCodec.decodeInspected(encoded).inspection.envelope.manifest.formatVersion)
    }

    @Test
    fun aPartThatIsNotWhatTheManifestSaysIsRefused() {
        val source = InMemoryContentBlobStore()
        val created = backupOf(stateOf(externalBook(source)), source)
        val encoded = BackupV2BinaryCodec.encode(created.archive)
        // One byte of the first unit part changed: its checksum no longer matches.
        val text = encoded.decodeToString(throwOnInvalidSequence = false)
        val at = text.indexOf("{\"units\":[")
        assertTrue(at > 0)
        val tampered = encoded.copyOf().also { it[at + 20] = (it[at + 20] + 1).toByte() }
        assertFailsWith<BackupFormatException> { BackupV2BinaryCodec.decodeInspected(tampered) }
    }

    private fun schemaFormat(driver: JdbcSqliteDriver): Long = driver.executeQuery(
        null,
        "SELECT format_version FROM content_transaction_schema WHERE singleton_id = 1",
        { cursor -> QueryResult.Value(if (cursor.next().value) cursor.getLong(0) ?: -1L else -1L) },
        0,
    ).value

    private object AllowAll : ContentOperationGate {
        override fun decide(request: ContentAccessRequest, operation: ContentOperation): RightsDecision = RightsDecision.ALLOW
        override fun requireAllowed(request: ContentAccessRequest, operation: ContentOperation) = Unit
        override fun <T> execute(request: ContentAccessRequest, operation: ContentOperation, block: () -> T): T = block()
        override suspend fun <T> executeSuspending(request: ContentAccessRequest, operation: ContentOperation, block: suspend () -> T): T = block()
    }

    private companion object {
        const val PUBLICATION = "20000000-0000-5000-8000-0000000000b1"
        const val GRANT = "20000000-0000-5000-8000-0000000000b2"
        const val ANNOTATION = "20000000-0000-5000-8000-0000000000b3"
        const val BASE_IMPORT_ID = "local-epub:sha256:segmented"
        val NAMESPACE = dev.shinsou.kmp.domain.model.MigrationNamespaceId("20000000-0000-5000-8000-0000000000b4")
    }
}
