package dev.shinsou.kmp.backup

import dev.shinsou.kmp.app.epubEntries
import dev.shinsou.kmp.app.splitBookText
import dev.shinsou.kmp.app.splitTxt
import dev.shinsou.kmp.app.withLocalDevices
import dev.shinsou.kmp.annotation.ContentAnnotation
import dev.shinsou.kmp.annotation.ContentAnnotationKind
import dev.shinsou.kmp.content.acquisition.EpubSplitPlan
import dev.shinsou.kmp.content.acquisition.TextSplitChapter
import dev.shinsou.kmp.content.acquisition.TextSplitChapterKind
import dev.shinsou.kmp.content.acquisition.TextSplitPlan
import dev.shinsou.kmp.contract.LocalTextSplitChoice
import dev.shinsou.kmp.domain.content.EpubSpineNavigation
import dev.shinsou.kmp.domain.content.PlainTextNavigation
import dev.shinsou.kmp.domain.model.AcquisitionOrigin
import dev.shinsou.kmp.domain.model.Category
import dev.shinsou.kmp.domain.model.ChapterPatch
import dev.shinsou.kmp.domain.model.ReaderSettings
import dev.shinsou.kmp.domain.model.distinctBlobBytes
import dev.shinsou.kmp.domain.model.ReadingRange
import dev.shinsou.kmp.domain.model.TextQuote
import dev.shinsou.kmp.local.LocalTextMigrationResult
import dev.shinsou.kmp.local.LocalTypedProjectionRepairResult
import dev.shinsou.kmp.reader.buildReaderChapterNavigation
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import kotlinx.coroutines.test.runTest

/**
 * Stage S6 of docs/architecture/0009 (section 3.9): a backup of a library with split texts and split EPUBs
 * restores whole, starts up without duplicating or resurrecting anything, and a backup written by the
 * version before the split (single-unit titles, `publication/acquisition` title URLs) is converted
 * once it is restored.
 */
@OptIn(ExperimentalUuidApi::class)
class LocalSplitBackupRoundTripTest {
    /** What a cut into one chapter answers a split question with: the book stays one unit, as before the split. */
    private val keepWhole: suspend (dev.shinsou.kmp.contract.LocalTextSplitQuestion) -> LocalTextSplitChoice? = {
        LocalTextSplitChoice(
            TextSplitPlan(1, listOf(TextSplitChapter(0, "", TextSplitChapterKind.LEADING))).canonicalJson(),
        )
    }

    @Test
    fun aSplitTextAndASplitEpubComeBackWithTheirPlansChaptersAndEverythingAroundThem() = runTest {
        withLocalDevices { source, target ->
            val text = source.manager.importLocalDocuments(listOf(splitTxt("novel", splitBookText(4)))).single()
            val epub = source.manager.importLocalDocuments(listOf(source.epub("tale", epubEntries(6, mapOf(0 to "壹", 2 to "貳", 4 to "參"))))).single()
            val textRows = source.chaptersOf(text.mangaId)
            val epubRows = source.chaptersOf(epub.mangaId)
            assertEquals(5, textRows.size)
            assertEquals(3, epubRows.size)

            // Reading state of the two titles: flags, a bookmark, a position, a note and a shelf.
            source.repository.patchChapter(textRows[1].id, ChapterPatch(read = true))
            source.repository.patchChapter(textRows[2].id, ChapterPatch(bookmark = true))
            source.repository.patchChapter(epubRows[0].id, ChapterPatch(read = true, bookmark = true))
            val textSession = assertNotNull(source.manager.loadReaderChapter(text.mangaId, textRows[2].id).typedSession)
            val textNavigation = textSession.content.navigation as PlainTextNavigation
            val reading = textNavigation.locatorForOffset(5)
            source.repository.markChapterProgress(textRows[2].id, 1, false, readAt = 500, timeRead = 60, lastLocator = reading, lastPageCount = 4)
            val quote = TextQuote("第2章")
            source.foundation.annotations.put(
                ContentAnnotation(
                    schemaVersion = ContentAnnotation.CURRENT_SCHEMA_VERSION,
                    annotationId = Uuid.random().toString(),
                    kind = ContentAnnotationKind.NOTE,
                    range = ReadingRange(
                        start = textNavigation.locatorForOffset(0, quote = quote),
                        end = textNavigation.locatorForOffset(3),
                        quote = quote,
                    ),
                    body = "note on chapter two",
                    createdAtEpochMillis = 10,
                    updatedAtEpochMillis = 10,
                ),
            )
            val shelf = source.repository.upsertCategory(Category(name = "Shelf"))
            source.repository.setMangaCategories(text.mangaId, listOf(shelf.id))
            source.repository.setMangaCategories(epub.mangaId, listOf(shelf.id))

            target.restore(source.backup())

            // The library rows came back as they were: ids, flags, history and shelves.
            assertEquals(source.repository.currentSnapshot.mangas, target.repository.currentSnapshot.mangas)
            assertEquals(source.repository.currentSnapshot.chapters, target.repository.currentSnapshot.chapters)
            assertEquals(source.repository.currentSnapshot.histories, target.repository.currentSnapshot.histories)
            assertEquals(listOf(shelf.id), target.repository.categoryIdsOfManga(text.mangaId))
            assertEquals(listOf(shelf.id), target.repository.categoryIdsOfManga(epub.mangaId))
            assertEquals(1, target.foundation.annotations.list().size)

            // The plans survived, on the acquisition of each title.
            val textAcquisition = target.foundation.publications.all()
                .single { it.acquisitions.single().origin == AcquisitionOrigin.LocalText }.acquisitions.single()
            assertEquals(5, TextSplitPlan.fromCanonicalJson(requireNotNull(textAcquisition.splitPlanJson)).chapters.size)
            val epubAcquisition = target.foundation.publications.all().single { it.acquisitions.single().origin == AcquisitionOrigin.LocalEpub }.acquisitions.single()
            assertEquals(3, EpubSplitPlan.fromCanonicalJson(requireNotNull(epubAcquisition.splitPlanJson)).chapters.size)

            // Every chapter opens, and the reader walks from one to the next and back.
            val textManga = assertNotNull(target.repository.manga(text.mangaId))
            val epubManga = assertNotNull(target.repository.manga(epub.mangaId))
            target.chaptersOf(text.mangaId).forEach { row ->
                assertNotNull(target.manager.loadReaderChapter(text.mangaId, row.id).typedSession, row.name)
            }
            target.chaptersOf(epub.mangaId).forEach { row ->
                val session = assertNotNull(target.manager.loadReaderChapter(epub.mangaId, row.id).typedSession, row.name)
                assertTrue(session.content.navigation is EpubSpineNavigation)
            }
            val restoredText = target.repository.currentSnapshot.chapters.filter { it.mangaId == text.mangaId }
            val middle = buildReaderChapterNavigation(restoredText, textRows[2].id, textManga, ReaderSettings())
            assertEquals(textRows[1].id, middle.previous?.id)
            assertEquals(textRows[3].id, middle.next?.id)
            val restoredEpub = target.repository.currentSnapshot.chapters.filter { it.mangaId == epub.mangaId }
            val epubMiddle = buildReaderChapterNavigation(restoredEpub, epubRows[1].id, epubManga, ReaderSettings())
            assertEquals(epubRows[0].id, epubMiddle.previous?.id)
            assertEquals(epubRows[2].id, epubMiddle.next?.id)

            // The startup after the restore has nothing to repair and nothing to convert.
            assertEquals(LocalTypedProjectionRepairResult(0, 0, 0), target.manager.repairTypedContentLegacyProjection())
            assertEquals(LocalTextMigrationResult(), target.manager.migrateLocalTextBooks())
            assertEquals(2, target.foundation.publications.all().size)
            assertEquals(2, target.repository.currentSnapshot.mangas.size)
        }
    }

    /** Every chapter of a split EPUB references the one archive: the backup holds it once, and the bytes add up once. */
    @Test
    fun aSplitEpubBackupHoldsEachSharedBlobOnceAndItsBytesAreCountedOncePerBlob() = runTest {
        withLocalDevices { source, target ->
            source.manager.importLocalDocuments(listOf(source.epub("tale", epubEntries(6, mapOf(0 to "壹", 2 to "貳", 4 to "參")))))
            val publication = source.foundation.publications.all().single()
            val perChapterDeclared = publication.units.sumOf { requireNotNull(it.latestManifest?.declaredSizeBytes) }
            val distinct = publication.distinctBlobBytes()
            assertTrue(perChapterDeclared > distinct, "each of the three chapters declares the archive")

            val encoded = source.backup()
            val manifest = BackupV2BinaryCodec.decodeInspected(encoded).inspection.envelope.manifest
            val bodies = manifest.entries.filter { it.kind == BackupV2EntryKind.CONTENT_BLOB }
            assertEquals(bodies.size, bodies.map { it.path }.toSet().size)
            assertEquals(distinct, bodies.sumOf { it.byteSize }, "the archive holds each blob once")
            assertEquals(3, manifest.attachments.size, "one attachment per chapter, sharing the bodies")

            target.restore(encoded)
            assertEquals(distinct, target.foundation.publications.all().single().distinctBlobBytes())
            assertEquals(publication.units.size, target.foundation.publications.all().single().units.size)
        }
    }

    @Test
    fun aTitleThatWasConvertedBeforeTheBackupStaysRetiredAndIsNotConvertedOrProjectedAgain() = runTest {
        withLocalDevices { source, target ->
            // As before the split: one unit, kept whole at import.
            val old = source.manager.importLocalDocuments(listOf(splitTxt("novel", splitBookText(4))), chooseTextSplit = keepWhole).single()
            assertEquals(1, source.chaptersOf(old.mangaId).size)
            assertEquals(1, source.manager.migrateLocalTextBooks().converted)
            val replacement = source.repository.currentSnapshot.mangas.single { it.favorite }
            assertFalse(assertNotNull(source.repository.manga(old.mangaId)).favorite)

            target.restore(source.backup())

            assertEquals(source.repository.currentSnapshot.mangas, target.repository.currentSnapshot.mangas)
            assertEquals(2, target.foundation.publications.all().size, "both books are kept")
            assertEquals(LocalTypedProjectionRepairResult(0, 0, 0), target.manager.repairTypedContentLegacyProjection())
            // The device that restores has no record of the conversion but the retired title: that is the record.
            assertEquals(LocalTextMigrationResult(), target.manager.migrateLocalTextBooks())
            assertEquals(listOf(replacement.id), target.repository.currentSnapshot.mangas.filter { it.favorite }.map { it.id })
            assertFalse(assertNotNull(target.repository.manga(old.mangaId)).favorite)
            assertEquals(2, target.repository.currentSnapshot.mangas.size)
            assertEquals(2, target.foundation.publications.all().size)
            assertEquals(5, target.chaptersOf(replacement.id).size)
            assertEquals(1, target.chaptersOf(old.mangaId).size)
        }
    }

    @Test
    fun aBackupFromBeforeTheSplitRestoresAndTheConversionThenHandlesItsText() = runTest {
        withLocalDevices { source, target ->
            // What the version before wrote: a single unit, under a title URL with the acquisition in it.
            val oldText = source.manager.importLocalDocuments(listOf(splitTxt("novel", splitBookText(4))), chooseTextSplit = keepWhole).single()
            val manga = assertNotNull(source.repository.manga(oldText.mangaId))
            source.repository.upsertManga(manga.copy(url = source.chaptersOf(oldText.mangaId).first().url.substringBeforeLast('/')))
            val legacyUrl = source.repository.manga(oldText.mangaId)!!.url
            assertEquals(1, source.chaptersOf(oldText.mangaId).size)

            target.restore(source.backup())
            assertEquals(legacyUrl, target.repository.manga(oldText.mangaId)!!.url, "the legacy title URL came back as written")

            // The startup after the restore gives the old titles the publication URL, then converts the TXT.
            val repaired = target.manager.repairTypedContentLegacyProjection()
            assertEquals(1, repaired.mangaUrlsRewritten)
            assertEquals(1, target.manager.migrateLocalTextBooks().converted)
            val favorites = target.repository.currentSnapshot.mangas.filter { it.favorite }
            assertEquals(1, favorites.size, "only the converted text is in the library")
            assertFalse(assertNotNull(target.repository.manga(oldText.mangaId)).favorite)
            assertEquals(5, target.chaptersOf(favorites.single().id).size)
            // Run again: nothing more to do and nothing duplicated.
            assertEquals(LocalTypedProjectionRepairResult(0, 0, 0), target.manager.repairTypedContentLegacyProjection())
            assertEquals(LocalTextMigrationResult(), target.manager.migrateLocalTextBooks())
        }
    }
}
