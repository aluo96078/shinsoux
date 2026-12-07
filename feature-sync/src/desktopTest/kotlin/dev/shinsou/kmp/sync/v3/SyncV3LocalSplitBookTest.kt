package dev.shinsou.kmp.sync.v3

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
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Stage S6 of docs/architecture/0009 (section 3.8): a local book that is split into chapters is one work
 * (`local:<publication uuid>`) whose reading position is kept by the uuid of the chapter it is in;
 * a title the library retired (a converted text's earlier version) stops being a library entry.
 */
class SyncV3LocalSplitBookTest {
    private val firstBook = PublicationKey("11111111-1111-4111-8111-111111111111")
    private val secondBook = PublicationKey("44444444-4444-4444-8444-444444444444")
    private val acquisitionId = "22222222-2222-4222-8222-222222222222"

    private fun unitKey(book: PublicationKey, index: Int) =
        UnitKey(book, "33333333-3333-4333-8333-33333333333$index")

    /** A split text of [count] chapters registered with [device]'s publications; returns its manga and chapter rows. */
    private suspend fun TestDevice.addSplitText(book: PublicationKey, title: String, count: Int): Pair<Manga, List<Chapter>> {
        fixtures.publications[book] = Publication(
            key = book,
            title = title,
            acquisitions = listOf(
                Acquisition(
                    id = acquisitionId,
                    origin = AcquisitionOrigin.LocalText,
                    units = (0 until count).map { PublicationUnit(unitKey(book, it), "Chapter ${it + 1}", ordinal = it) },
                ),
            ),
        )
        val manga = repository.upsertManga(
            Manga(source = 0, favorite = true, url = encodeTypedLocalPublicationUrl(book), title = title, initialized = true),
        )
        val chapters = repository.upsertChapters(
            (0 until count).map { index ->
                Chapter(
                    mangaId = manga.id,
                    url = encodeTypedLocalChapterUrl(book, acquisitionId, unitKey(book, index)),
                    name = "Chapter ${index + 1}",
                    chapterNumber = index + 1.0,
                    sourceOrder = count - 1 - index,
                )
            },
        )
        return manga to chapters.sortedBy { it.chapterNumber }
    }

    private suspend fun TestDevice.read(chapter: Chapter, lastRead: Long) {
        val scope = assertNotNull(identity.scopeFor(chapter))
        val locator = ReadingLocator.Text(
            schemaVersion = scope.schemaVersion,
            scope = scope,
            resourceId = "body",
            blockId = "b0",
            offset = 5,
        )
        repository.markChapterProgress(chapter.id, 1, false, readAt = lastRead, timeRead = 10, lastLocator = locator, lastPageCount = 4)
        repository.recordHistory(chapter.id, lastRead = lastRead)
    }

    @Test
    fun aSplitLocalBookIsOneLibraryRecordAndItsPositionIsKeptByTheUuidOfTheChapterReadLast() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val device = TestDevice(server, "A")
        try {
            val (manga, chapters) = device.addSplitText(firstBook, "Long novel", 5)
            val work = assertIs<SyncedWork.Local>(assertNotNull(device.identity.workOf(manga)))
            assertEquals("local:${firstBook.value}", work.recordKey)
            // Every chapter has its own unit uuid inside the one work.
            val remoteIds = chapters.map { assertNotNull(device.identity.unitRemoteId(manga, work, it)) }
            assertEquals(5, remoteIds.toSet().size)
            assertEquals(chapters.map { typedUnit(it).value }, remoteIds)

            device.read(chapters[2], lastRead = 1_700_000_100_000)
            device.signIn(register = true)
            assertTrue(device.sync())

            val records = server.accountRecords("alice")
            val library = assertNotNull(records[SyncKinds.LIBRARY to work.recordKey], "one record for the whole book")
            assertTrue(library.isLive)
            assertEquals(JsonPrimitive("Long novel"), library.fields.getValue("title").value)
            assertEquals(1, records.keys.count { it.first == SyncKinds.LIBRARY })
            assertEquals(0, records.keys.count { it.first == SyncKinds.UNIT }, "a local book's chapters have no unit records")
            val progress = assertNotNull(records[SyncKinds.PROGRESS to work.recordKey])
            assertEquals(JsonPrimitive(remoteIds[2]), progress.fields.getValue("unitRemoteId").value, "reading chapter 3")
            assertEquals(JsonPrimitive(remoteIds[2]), records.getValue(SyncKinds.HISTORY to work.recordKey).fields.getValue("unitRemoteId").value)

            // Reading on in chapter 5 moves the one position to that chapter.
            device.read(chapters[4], lastRead = 1_700_000_200_000)
            assertTrue(device.sync())
            val moved = server.accountRecords("alice")
            assertEquals(JsonPrimitive(remoteIds[4]), moved.getValue(SyncKinds.PROGRESS to work.recordKey).fields.getValue("unitRemoteId").value)
            assertEquals(1, moved.keys.count { it.first == SyncKinds.LIBRARY })
            assertEquals(0, device.store.dirtyRefCount())
        } finally {
            device.close()
        }
    }

    @Test
    fun aRetiredTitleLeavesTheAccountsLibraryWhileItsReplacementJoinsIt() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val device = TestDevice(server, "A")
        try {
            // As the conversion leaves them: the old single-chapter title, then its chapters as a title of their own.
            val (old, oldRows) = device.addSplitText(firstBook, "Novel", 1)
            device.read(oldRows.single(), lastRead = 1_700_000_100_000)
            device.signIn(register = true)
            assertTrue(device.sync())
            assertTrue(server.accountRecords("alice").getValue(SyncKinds.LIBRARY to "local:${firstBook.value}").isLive)

            val (replacement, _) = device.addSplitText(secondBook, "Novel", 4)
            device.repository.toggleMangaFavorite(old.id)
            assertFalse(device.repository.manga(old.id)!!.favorite)
            assertTrue(replacement.favorite)
            assertTrue(device.sync())

            val records = server.accountRecords("alice")
            assertFalse(records.getValue(SyncKinds.LIBRARY to "local:${firstBook.value}").isLive, "the retired title is no library entry")
            assertTrue(records.getValue(SyncKinds.LIBRARY to "local:${secondBook.value}").isLive)
            assertEquals(0, device.store.dirtyRefCount())
        } finally {
            device.close()
        }
    }

    private fun typedUnit(chapter: Chapter): UnitKey = dev.shinsou.kmp.domain.model.typedLocalChapterUnitKey(chapter.url)!!
}
