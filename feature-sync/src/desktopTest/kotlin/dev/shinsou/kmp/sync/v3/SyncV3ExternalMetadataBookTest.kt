package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.domain.content.BlobRef
import dev.shinsou.kmp.domain.content.ContentManifest
import dev.shinsou.kmp.domain.content.ExternalEpubSpine
import dev.shinsou.kmp.domain.content.ExternalEpubSpineMetadata
import dev.shinsou.kmp.domain.model.Acquisition
import dev.shinsou.kmp.domain.model.AcquisitionOrigin
import dev.shinsou.kmp.domain.model.Chapter
import dev.shinsou.kmp.domain.model.Manga
import dev.shinsou.kmp.domain.model.Publication
import dev.shinsou.kmp.domain.model.PublicationKey
import dev.shinsou.kmp.domain.model.PublicationUnit
import dev.shinsou.kmp.domain.model.ReadingLocator
import dev.shinsou.kmp.domain.model.UnitKey
import dev.shinsou.kmp.domain.model.encodeTypedLocalChapterUrl
import dev.shinsou.kmp.domain.model.encodeTypedLocalPublicationUrl
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * docs/architecture/0011 section 6.2: sync never carries manifests (its records are a work's identity, its library state and positions by
 * unit uuid), so a book whose chapters keep their metadata in blobs syncs as any split EPUB: one work, a novel, its position kept by the
 * uuid of the chapter, in records of the same shape an app of before reads and writes.
 */
class SyncV3ExternalMetadataBookTest {
    private val book = PublicationKey("55555555-5555-4555-8555-555555555555")
    private val acquisitionId = "66666666-6666-4666-8666-666666666666"

    private fun unitKey(index: Int) = UnitKey(book, "77777777-7777-4777-8777-77777777777$index")

    private fun blob(seed: Int, mediaType: String, size: Long = 100) = BlobRef(
        blobId = "88888888-8888-4888-8888-${seed.toString().padStart(12, '0')}",
        schemaVersion = BlobRef.CURRENT_SCHEMA_VERSION,
        digestAlgorithm = BlobRef.SHA_256,
        plaintextDigest = seed.toString(16).padStart(64, '0'),
        byteSize = size,
        mediaType = mediaType,
    )

    /** The stored manifest of a chapter of a book whose metadata is in blobs: what sync reads of it is its kind and revision. */
    private fun stubManifest(index: Int): ContentManifest {
        val stub = ExternalEpubSpine(
            representationId = "99999999-9999-4999-8999-99999999999$index",
            archive = blob(1, "application/epub+zip"),
            metadata = blob(100 + index, ExternalEpubSpineMetadata.MEDIA_TYPE),
            resources = listOf(blob(200 + index, "application/xhtml+xml")),
            documentCount = 1,
            resourceCount = 1,
        )
        return ContentManifest(
            manifestId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa$index",
            schemaVersion = ContentManifest.CURRENT_SCHEMA_VERSION,
            contentRevision = 0,
            representations = listOf(stub),
        )
    }

    private suspend fun TestDevice.addBook(count: Int): Pair<Manga, List<Chapter>> {
        fixtures.publications[book] = Publication(
            key = book,
            title = "Very long EPUB",
            acquisitions = listOf(
                Acquisition(
                    id = acquisitionId,
                    origin = AcquisitionOrigin.LocalEpub,
                    units = (0 until count).map { PublicationUnit(unitKey(it), "Chapter ${it + 1}", listOf(stubManifest(it)), ordinal = it) },
                ),
            ),
        )
        val manga = repository.upsertManga(
            Manga(source = 0, favorite = true, url = encodeTypedLocalPublicationUrl(book), title = "Very long EPUB", initialized = true),
        )
        val chapters = repository.upsertChapters(
            (0 until count).map { index ->
                Chapter(
                    mangaId = manga.id,
                    url = encodeTypedLocalChapterUrl(book, acquisitionId, unitKey(index)),
                    name = "Chapter ${index + 1}",
                    chapterNumber = index + 1.0,
                    sourceOrder = count - 1 - index,
                )
            },
        )
        return manga to chapters.sortedBy { it.chapterNumber }
    }

    @Test
    fun aBookWithMetadataInBlobsSyncsAsOneNovelWithItsPositionByChapterInRecordsOfTheSameShape() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val device = TestDevice(server, "A")
        try {
            val (manga, chapters) = device.addBook(4)
            val work = assertIs<SyncedWork.Local>(assertNotNull(device.identity.workOf(manga)))
            // The kind comes from the stub (an EPUB spine), not from metadata that would have to be read.
            assertEquals("novel", device.identity.contentKindOf(manga, work))
            val scope = assertNotNull(device.identity.scopeFor(chapters[2]))
            assertEquals(unitKey(2), scope.unitId)
            val locator = ReadingLocator.Epub(
                schemaVersion = scope.schemaVersion,
                scope = scope,
                resourceId = "resource-1",
                resourceHref = "OEBPS/Text/c2.xhtml",
                cfi = "epubcfi(/6/4!/4/2)",
                progression = 0.5,
            )
            device.repository.markChapterProgress(chapters[2].id, 3, false, readAt = 1_700_000_100_000, timeRead = 10, lastLocator = locator, lastPageCount = 9)
            device.repository.recordHistory(chapters[2].id, lastRead = 1_700_000_100_000)
            device.signIn(register = true)
            assertTrue(device.sync())

            val records = server.accountRecords("alice")
            val library = assertNotNull(records[SyncKinds.LIBRARY to work.recordKey])
            assertEquals(JsonPrimitive("novel"), library.fields.getValue("contentKind").value)
            val progress = assertNotNull(records[SyncKinds.PROGRESS to work.recordKey])
            assertEquals(JsonPrimitive(unitKey(2).value), progress.fields.getValue("unitRemoteId").value)
            // What travels is the record as the wire has always had it: it encodes and decodes with the wire's own serializer, unchanged.
            val wire = WireRecord(kind = SyncKinds.PROGRESS, key = work.recordKey, fields = kotlinx.serialization.json.JsonObject(progress.fields.mapValues { it.value.value }),
                clocks = progress.fields.mapValues { it.value.clock })
            val json = SyncWireJson.encodeToString(WireRecord.serializer(), wire)
            assertEquals(wire, SyncWireJson.decodeFromString(WireRecord.serializer(), json))
            assertTrue("manifest" !in json && "metadata" !in json, json)
            assertEquals(0, device.store.dirtyRefCount())
        } finally {
            device.close()
        }
    }

    @Test
    fun aSecondDeviceThatHasTheBookTakesThePositionByTheUuidOfTheChapter() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val first = TestDevice(server, "A")
        val second = TestDevice(server, "B")
        try {
            val (_, chapters) = first.addBook(3)
            val scope = assertNotNull(first.identity.scopeFor(chapters[1]))
            val locator = ReadingLocator.Epub(scope.schemaVersion, scope, "resource-1", "OEBPS/Text/c1.xhtml", "epubcfi(/6/4!/4/2)", progression = 0.25)
            first.repository.markChapterProgress(chapters[1].id, 2, false, readAt = 1_700_000_100_000, timeRead = 10, lastLocator = locator, lastPageCount = 5)
            first.repository.recordHistory(chapters[1].id, lastRead = 1_700_000_100_000)
            first.signIn(register = true)
            assertTrue(first.sync())

            val (_, theirs) = second.addBook(3)
            second.signIn(register = false)
            assertTrue(second.sync())
            val history = second.repository.currentSnapshot.histories.maxByOrNull { it.lastRead }
            assertEquals(theirs[1].id, history?.chapterId, "the position is the chapter of the same uuid")
        } finally {
            first.close()
            second.close()
        }
    }
}
