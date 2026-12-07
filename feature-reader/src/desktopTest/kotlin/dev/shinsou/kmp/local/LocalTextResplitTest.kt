package dev.shinsou.kmp.local

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.shinsou.kmp.annotation.ContentAnnotation
import dev.shinsou.kmp.annotation.ContentAnnotationKind
import dev.shinsou.kmp.content.ContentFoundationRuntime
import dev.shinsou.kmp.content.acquisition.TextSplitChapter
import dev.shinsou.kmp.content.acquisition.TextSplitChapterKind
import dev.shinsou.kmp.content.acquisition.TextSplitPlan
import dev.shinsou.kmp.content.acquisition.detectTextOutline
import dev.shinsou.kmp.content.transaction.ContentSyncMode
import dev.shinsou.kmp.contract.ImportedDocument
import dev.shinsou.kmp.data.ShinsouRepository
import dev.shinsou.kmp.domain.content.PlainTextNavigation
import dev.shinsou.kmp.domain.model.Category
import dev.shinsou.kmp.domain.model.Chapter
import dev.shinsou.kmp.domain.model.ChapterPatch
import dev.shinsou.kmp.domain.model.LOCAL_SOURCE_ID
import dev.shinsou.kmp.domain.model.Manga
import dev.shinsou.kmp.domain.model.ReadingLocator
import dev.shinsou.kmp.domain.model.ReadingRange
import dev.shinsou.kmp.domain.model.TextQuote
import dev.shinsou.kmp.files.AppFileSystem
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import kotlinx.coroutines.test.runTest

/** Stage S4 of docs/architecture/0009: a local TXT title replaced by its text cut another way, state carried over. */
@OptIn(ExperimentalUuidApi::class)
class LocalTextResplitTest {
    private fun book(chapters: Int, bodyLines: Int = 6): String = buildString {
        append("這是一段在第一章之前的說明文字，它沒有標題。\n\n")
        repeat(chapters) { index ->
            append("第").append(index + 1).append("章 標題").append(index + 1).append('\n')
            repeat(bodyLines) { line -> append("內文 ").append(index + 1).append('-').append(line).append("\n\n") }
        }
    }

    private fun txt(text: String) = ImportedDocument("story.txt", text.encodeToByteArray())

    private fun detected(text: String): TextSplitPlan = TextSplitPlan.fromOutline(detectTextOutline(text), text)

    /** The start of chapter [number] (1-based) of [book]. */
    private fun chapterStart(text: String, number: Int): Int = text.indexOf("第${number}章 標題$number\n")

    /** A plan that starts chapters at [starts] (the first one is moved to 0). */
    private fun planAt(text: String, vararg starts: Int): TextSplitPlan = TextSplitPlan(
        detectorVersion = 1,
        chapters = starts.mapIndexed { index, start ->
            TextSplitChapter(if (index == 0) 0 else start, "段${index + 1}", TextSplitChapterKind.HEADING)
        },
        userAdjusted = true,
    )

    private class Fixture(
        val manager: LocalContentManager,
        val repository: ShinsouRepository,
        val foundation: ContentFoundationRuntime,
        val controller: LocalTypedContentController,
    )

    private class OldTitle(val manga: Manga, val chapter: Chapter, val text: String)

    /** A title as the version before this stage made it: one unit, in the library. */
    private suspend fun Fixture.oldSingle(text: String): OldTitle {
        val prepared = controller.prepare(txt(text))
        assertTrue(prepared.commit())
        val content = prepared.content
        val manga = repository.upsertManga(
            Manga(source = LOCAL_SOURCE_ID, favorite = true, url = typedMangaUrl(content.chapterUrl), title = content.title, initialized = true),
        )
        val chapter = repository.upsertChapter(
            Chapter(mangaId = manga.id, url = content.chapterUrl, name = content.title, chapterNumber = 1.0, sourceOrder = 0),
        )
        return OldTitle(manga, chapter, text)
    }

    private fun Fixture.rowsOf(mangaId: Long): List<Chapter> =
        repository.currentSnapshot.chapters.filter { it.mangaId == mangaId }.sortedBy { it.chapterNumber }

    /** A reading position at [offset] of the text of [chapterUrl], whose text is [unitText]. */
    private fun Fixture.positionAt(chapterUrl: String, unitText: String, offset: Int): ReadingLocator.Text {
        val (scope, representation) = assertNotNull(controller.storedTexts.unitOf(chapterUrl))
        return PlainTextNavigation(scope, representation, unitText).locatorForOffset(offset)
    }

    private fun Fixture.readAt(chapter: Chapter, unitText: String, offset: Int, at: Long = 5_000, time: Long = 100) {
        val locator = positionAt(chapter.url, unitText, offset)
        kotlinx.coroutines.runBlocking { repository.markChapterProgress(chapter.id, 3, false, at, time, locator, null) }
    }

    private fun historyOf(fixture: Fixture, chapter: Chapter) =
        fixture.repository.currentSnapshot.histories.firstOrNull { it.chapterId == chapter.id }

    @Test
    fun aSingleUnitTitleBecomesAChapterTitleWithItsStateMapped() = runTest {
        withFixture { fixture ->
            val text = book(5)
            val old = fixture.oldSingle(text)
            val shelf = fixture.repository.upsertCategory(Category(name = "Shelf"))
            fixture.repository.setMangaCategories(old.manga.id, listOf(shelf.id))
            val plan = detected(text)
            val x = text.indexOf("內文 3-2")
            fixture.readAt(old.chapter, text, x)
            fixture.repository.patchChapter(old.chapter.id, ChapterPatch(bookmark = true))

            val result = assertNotNull(fixture.manager.resplitLocalText(old.manga.id, plan.toLocalTextSplitChoice()))

            assertTrue(result.changed)
            assertNotEquals(old.manga.id, result.mangaId)
            assertEquals(6, result.chapterCount)
            assertEquals(1, result.progressMapped)
            assertEquals(0, result.progressUnmapped)
            assertEquals(3, result.chaptersMarkedRead)
            assertEquals(1, result.bookmarksMapped)
            val rows = fixture.rowsOf(result.mangaId)
            assertEquals(6, rows.size)
            // Chapters entirely before the position are read; the one it is in and the later ones are not.
            assertEquals(listOf(true, true, true, false, false, false), rows.map { it.read })
            // The bookmark is on the chapter the position is in.
            assertEquals(listOf(false, false, false, true, false, false), rows.map { it.bookmark })
            val history = assertNotNull(historyOf(fixture, rows[3]))
            assertEquals(5_000, history.lastRead)
            assertEquals(100, history.timeRead)
            val locator = assertIs<ReadingLocator.Text>(history.lastLocator)
            val start3 = plan.chapters[3].startUtf16
            assertEquals(x - start3, locator.offset, "the offset is inside the new chapter")
            val unit = assertNotNull(fixture.controller.storedTexts.unitOf(rows[3].url))
            assertEquals(unit.first.unitId, locator.scope.unitId)
            assertTrue(unit.second.blocks.any { it.blockId == locator.blockId }, "its block is one of the new chapter's")
            assertTrue(rows.filterIndexed { index, _ -> index != 3 }.all { historyOf(fixture, it) == null })
            // The reader opens the chapter at that place.
            val session = assertNotNull(fixture.manager.loadReaderChapter(result.mangaId, rows[3].id).typedSession)
            assertTrue(assertNotNull(session.canonicalText).startsWith("第3章"))

            // The old title leaves the library; the shelf went with the reading.
            assertFalse(assertNotNull(fixture.repository.manga(old.manga.id)).favorite)
            assertTrue(assertNotNull(fixture.repository.manga(result.mangaId)).favorite)
            assertEquals(listOf(shelf.id), fixture.repository.categoryIdsOfManga(result.mangaId))
            assertEquals(1, fixture.repository.library().size)

            // Startup repair neither brings the old title back nor adds anything.
            assertEquals(LocalTypedProjectionRepairResult(0, 0, 0), fixture.manager.repairTypedContentLegacyProjection())
            assertFalse(assertNotNull(fixture.repository.manga(old.manga.id)).favorite)
            assertEquals(2, fixture.repository.currentSnapshot.mangas.size)
        }
    }

    @Test
    fun aFullyReadSingleUnitTitleMakesEveryNewChapterRead() = runTest {
        withFixture { fixture ->
            val text = book(3)
            val old = fixture.oldSingle(text)
            fixture.repository.patchChapter(old.chapter.id, ChapterPatch(read = true))

            val result = assertNotNull(fixture.manager.resplitLocalText(old.manga.id, detected(text).toLocalTextSplitChoice()))

            assertEquals(4, result.chaptersMarkedRead)
            assertTrue(fixture.rowsOf(result.mangaId).all { it.read })
            assertEquals(0, result.progressMapped, "it had no position")
        }
    }

    @Test
    fun aSingleUnitTitleWithoutAPositionHasNoChapterRead() = runTest {
        withFixture { fixture ->
            val text = book(3)
            val old = fixture.oldSingle(text)

            val result = assertNotNull(fixture.manager.resplitLocalText(old.manga.id, detected(text).toLocalTextSplitChoice()))

            assertTrue(fixture.rowsOf(result.mangaId).none { it.read })
            assertTrue(fixture.repository.currentSnapshot.histories.isEmpty())
        }
    }

    @Test
    fun aSplitTitleCutAnotherWayReadsAChapterWhenEveryOldChapterItOverlapsIsRead() = runTest {
        withFixture { fixture ->
            val text = book(5)
            val imported = fixture.manager.importLocalDocuments(listOf(txt(text))).single()
            val old = fixture.rowsOf(imported.mangaId)
            assertEquals(6, old.size)
            // Old chapters 1 and 2 are read, 3 is read, 4 is not; chapter 1 is bookmarked, and 4 has a position.
            listOf(1, 2, 3).forEach { fixture.repository.patchChapter(old[it].id, ChapterPatch(read = true)) }
            fixture.repository.patchChapter(old[1].id, ChapterPatch(bookmark = true))
            fixture.repository.patchChapter(old[4].id, ChapterPatch(bookmark = true))
            val unit4 = text.substring(chapterStart(text, 4), chapterStart(text, 5))
            val inside4 = unit4.indexOf("內文 4-3")
            fixture.readAt(old[4], unit4, inside4)
            // A position on old chapter 1 as well, older.
            val unit1 = text.substring(chapterStart(text, 1), chapterStart(text, 2))
            fixture.readAt(old[1], unit1, unit1.indexOf("內文 1-1"), at = 2_000, time = 7)

            // Chapters 1-2 become one, 3-5 become one; the leading text stays alone.
            val plan = planAt(text, 0, chapterStart(text, 1), chapterStart(text, 3))
            val result = assertNotNull(fixture.manager.resplitLocalText(imported.mangaId, plan.toLocalTextSplitChoice()))

            val rows = fixture.rowsOf(result.mangaId)
            assertEquals(3, rows.size)
            // Leading text overlaps only old 0 (unread); [1,3) overlaps old 1 and 2 (read); [3,end) overlaps 3 (read), 4 and 5 (unread).
            assertEquals(listOf(false, true, false), rows.map { it.read })
            assertEquals(1, result.chaptersMarkedRead)
            // The bookmark of old chapter 1 (it has a position) lands where that position does; old 4's likewise.
            assertEquals(listOf(false, true, true), rows.map { it.bookmark })
            assertEquals(2, result.progressMapped)
            val first = assertIs<ReadingLocator.Text>(assertNotNull(historyOf(fixture, rows[1])).lastLocator)
            assertEquals(chapterStart(text, 1).let { unit1.indexOf("內文 1-1") }, first.offset, "chapter 1 is at the start of the merged chapter")
            val last = assertIs<ReadingLocator.Text>(assertNotNull(historyOf(fixture, rows[2])).lastLocator)
            assertEquals(chapterStart(text, 4) - chapterStart(text, 3) + inside4, last.offset)
            assertEquals(7, assertNotNull(historyOf(fixture, rows[1])).timeRead)
            assertFalse(assertNotNull(fixture.repository.manga(imported.mangaId)).favorite)
            assertEquals(2, fixture.foundation.publications.all().size)
        }
    }

    @Test
    fun aSplitTitleMadeOneChapterKeepsItsTextAndItsReadState() = runTest {
        withFixture { fixture ->
            val text = book(3)
            val imported = fixture.manager.importLocalDocuments(listOf(txt(text))).single()
            fixture.rowsOf(imported.mangaId).forEach { fixture.repository.patchChapter(it.id, ChapterPatch(read = true)) }

            val whole = TextSplitPlan(1, listOf(TextSplitChapter(0, "", TextSplitChapterKind.LEADING)))
            val result = assertNotNull(fixture.manager.resplitLocalText(imported.mangaId, whole.toLocalTextSplitChoice()))

            assertTrue(result.changed)
            assertEquals(1, result.chapterCount)
            val row = fixture.rowsOf(result.mangaId).single()
            assertTrue(row.read)
            val session = assertNotNull(fixture.manager.loadReaderChapter(result.mangaId, row.id).typedSession)
            assertEquals(text, session.canonicalText, "the chapter texts joined are the book's text")
            assertEquals(null, fixture.foundation.publications.all().first { it.units.size == 1 }.acquisitions.single().splitPlanJson)
            // And back to the chapters: the whole-book title is the one the first cut came from, replaced again.
            val again = assertNotNull(fixture.manager.resplitLocalText(result.mangaId, detected(text).toLocalTextSplitChoice()))
            assertEquals(imported.mangaId, again.mangaId, "the first cut's title comes back")
            assertTrue(assertNotNull(fixture.repository.manga(imported.mangaId)).favorite)
            assertFalse(assertNotNull(fixture.repository.manga(result.mangaId)).favorite)
        }
    }

    @Test
    fun theTextOfAStoredTitleIsItsUnitsJoinedAndCheckedAgainstItsPlan() = runTest {
        withFixture { fixture ->
            val text = book(4)
            val imported = fixture.manager.importLocalDocuments(listOf(txt(text))).single()
            val key = assertNotNull(TypedLocalChapterReference.parse(fixture.rowsOf(imported.mangaId).first().url)).publicationKey
            val stored = assertNotNull(fixture.controller.storedTexts.read(key))
            assertEquals(text, stored.text)
            assertEquals(5, stored.units.size)
            assertEquals(0, stored.units.first().startUtf16)
            assertEquals(text.length, stored.units.last().endUtf16)
            assertTrue(stored.units.zipWithNext().all { (left, right) -> left.endUtf16 == right.startUtf16 })

            val single = fixture.oldSingle(book(2))
            val singleKey = assertNotNull(TypedLocalChapterReference.parse(single.chapter.url)).publicationKey
            assertEquals(book(2), assertNotNull(fixture.controller.storedTexts.read(singleKey)).text)
        }
    }

    @Test
    fun unitsThatAreNotTheChaptersOfTheirPlanFailTheConcatenationCheck() {
        val plan = planAt("x", 0, 10, 25)
        requireUnitsMatchPlan(plan, listOf(10, 15, 7))
        requireUnitsMatchPlan(null, listOf(42))
        assertFailsWith<LocalContentUnavailableException> { requireUnitsMatchPlan(plan, listOf(10, 14, 7)) }
        assertFailsWith<LocalContentUnavailableException> { requireUnitsMatchPlan(plan, listOf(10, 15)) }
        assertFailsWith<LocalContentUnavailableException> { requireUnitsMatchPlan(plan, listOf(10, 15, 0)) }
        assertFailsWith<LocalContentUnavailableException> { requireUnitsMatchPlan(null, listOf(10, 15)) }
    }

    @Test
    fun theSameCutAgainIsNothingToDo() = runTest {
        withFixture { fixture ->
            val text = book(3)
            val imported = fixture.manager.importLocalDocuments(listOf(txt(text))).single()
            // The cut it has, as the user's own (only the detector's flag differs).
            val same = detected(text).copy(userAdjusted = true)

            val result = assertNotNull(fixture.manager.resplitLocalText(imported.mangaId, same.toLocalTextSplitChoice()))

            assertFalse(result.changed)
            assertEquals(imported.mangaId, result.mangaId)
            assertEquals(1, fixture.foundation.publications.all().size)
            assertEquals(1, fixture.repository.currentSnapshot.mangas.size)

            val single = fixture.oldSingle(book(2))
            val whole = TextSplitPlan(1, listOf(TextSplitChapter(0, "", TextSplitChapterKind.LEADING)))
            assertFalse(assertNotNull(fixture.manager.resplitLocalText(single.manga.id, whole.toLocalTextSplitChoice())).changed)
        }
    }

    @Test
    fun runningTheSameCutTwiceDoesNotDuplicateAnythingOrCountTimeTwice() = runTest {
        withFixture { fixture ->
            val text = book(4)
            val old = fixture.oldSingle(text)
            val plan = detected(text)
            fixture.readAt(old.chapter, text, text.indexOf("內文 2-1"))
            val first = assertNotNull(fixture.manager.resplitLocalText(old.manga.id, plan.toLocalTextSplitChoice()))
            val before = fixture.repository.currentSnapshot

            // The old title is run again (an earlier run could have stopped before its end).
            val second = assertNotNull(fixture.manager.resplitLocalText(old.manga.id, plan.toLocalTextSplitChoice()))

            assertEquals(first.mangaId, second.mangaId)
            assertEquals(2, fixture.foundation.publications.all().size)
            assertEquals(2, fixture.repository.currentSnapshot.mangas.size)
            assertEquals(5, fixture.rowsOf(first.mangaId).size)
            assertEquals(before.chapters.sortedBy { it.id }, fixture.repository.currentSnapshot.chapters.sortedBy { it.id })
            assertEquals(before.histories, fixture.repository.currentSnapshot.histories, "time read is not added again")
            assertEquals(1, fixture.repository.library().size)
        }
    }

    @Test
    fun aRunThatStoppedBeforeTheOldTitleLeftIsFinishedByRunningAgain() = runTest {
        withFixture { fixture ->
            val text = book(4)
            val old = fixture.oldSingle(text)
            val shelf = fixture.repository.upsertCategory(Category(name = "Shelf"))
            fixture.repository.setMangaCategories(old.manga.id, listOf(shelf.id))
            fixture.readAt(old.chapter, text, text.indexOf("內文 3-1"))
            val choice = detected(text).toLocalTextSplitChoice()
            var writes = 0

            // The process dies after the new title is committed and its rows and state are written.
            assertFailsWith<IllegalStateException> {
                fixture.manager.resplitLocalText(old.manga.id, choice, writeLibrary = { write ->
                    if (++writes >= 2) throw IllegalStateException("process death") else write()
                })
            }
            assertTrue(assertNotNull(fixture.repository.manga(old.manga.id)).favorite, "the old title is still there")
            assertEquals(2, fixture.repository.library().size)

            val result = assertNotNull(fixture.manager.resplitLocalText(old.manga.id, choice))

            assertFalse(assertNotNull(fixture.repository.manga(old.manga.id)).favorite)
            assertEquals(1, fixture.repository.library().size)
            assertEquals(2, fixture.repository.currentSnapshot.mangas.size, "no second copy of the new title")
            assertEquals(listOf(shelf.id), fixture.repository.categoryIdsOfManga(result.mangaId))
            assertEquals(listOf(true, true, true, false, false), fixture.rowsOf(result.mangaId).map { it.read })
            val newIds = fixture.rowsOf(result.mangaId).map { it.id }.toSet()
            assertEquals(1, fixture.repository.currentSnapshot.histories.count { it.chapterId in newIds })
        }
    }

    @Test
    fun aNewTitleCommittedButNeverProjectedIsCompletedByRunningAgain() = runTest {
        withFixture { fixture ->
            val text = book(3)
            val old = fixture.oldSingle(text)
            val plan = detected(text)
            fixture.readAt(old.chapter, text, text.indexOf("內文 2-1"))
            // Only the content commit happened.
            val stored = assertNotNull(fixture.controller.storedTexts.read(assertNotNull(TypedLocalChapterReference.parse(old.chapter.url)).publicationKey))
            assertTrue(fixture.controller.prepareResplit(stored, plan).commit())
            assertEquals(2, fixture.foundation.publications.all().size)
            assertEquals(1, fixture.repository.currentSnapshot.mangas.size)

            val result = assertNotNull(fixture.manager.resplitLocalText(old.manga.id, plan.toLocalTextSplitChoice()))

            assertEquals(2, fixture.foundation.publications.all().size, "the committed title is the one used")
            assertEquals(2, fixture.repository.currentSnapshot.mangas.size)
            assertEquals(4, fixture.rowsOf(result.mangaId).size)
            assertTrue(fixture.rowsOf(result.mangaId)[1].read)
            assertFalse(assertNotNull(fixture.repository.manga(old.manga.id)).favorite)
        }
    }

    @Test
    fun annotationsInsideOneNewChapterMoveToItAndTheOthersStayOnTheOldTitle() = runTest {
        withFixture { fixture ->
            val text = book(4)
            val old = fixture.oldSingle(text)
            val (oldScope, oldRepresentation) = assertNotNull(fixture.controller.storedTexts.unitOf(old.chapter.url))
            val navigation = PlainTextNavigation(oldScope, oldRepresentation, text)
            fun annotation(start: Int, end: Int, body: String): ContentAnnotation {
                val exact = text.substring(start, end)
                val quote = TextQuote(exact, prefix = text.substring(maxOf(0, start - 6), start), suffix = text.substring(end, minOf(text.length, end + 6)))
                return ContentAnnotation(
                    schemaVersion = ContentAnnotation.CURRENT_SCHEMA_VERSION,
                    annotationId = Uuid.random().toString(),
                    kind = ContentAnnotationKind.NOTE,
                    range = ReadingRange(
                        start = navigation.locatorForOffset(start, quote = quote),
                        end = navigation.locatorForOffset(end),
                        quote = quote,
                    ),
                    body = body,
                    createdAtEpochMillis = 10,
                    updatedAtEpochMillis = 10,
                )
            }
            // One inside chapter 3, one that starts in chapter 2 and ends in chapter 3.
            val inside = text.indexOf("內文 3-2").let { annotation(it, it + 6, "inside") }
            val crossing = annotation(chapterStart(text, 3) - 8, chapterStart(text, 3) + 8, "crossing")
            fixture.foundation.annotations.put(inside)
            fixture.foundation.annotations.put(crossing)

            val plan = detected(text)
            val result = assertNotNull(fixture.manager.resplitLocalText(old.manga.id, plan.toLocalTextSplitChoice()))

            assertEquals(1, result.annotationsMapped)
            assertEquals(1, result.annotationsUnmapped)
            val moved = assertNotNull(fixture.foundation.annotations.find(inside.annotationId))
            val newRows = fixture.rowsOf(result.mangaId)
            val (newScope, _) = assertNotNull(fixture.controller.storedTexts.unitOf(newRows[3].url))
            assertEquals(newScope, moved.scope)
            val chapterText = text.substring(chapterStart(text, 3), chapterStart(text, 4))
            val start = assertIs<ReadingLocator.Text>(moved.range.start)
            assertEquals(text.indexOf("內文 3-2") - chapterStart(text, 3), start.offset)
            assertEquals(start.offset, moved.range.quote?.findIn(chapterText))
            assertEquals("inside", moved.body)
            moved.validate()
            assertEquals(oldScope, assertNotNull(fixture.foundation.annotations.find(crossing.annotationId)).scope)
        }
    }

    @Test
    fun aQuoteIsCutToWhatTheChapterHasAndItsOccurrenceCountedThere() {
        val chapter = "ab cd ab cd ab"
        val quote = TextQuote(exact = "ab", prefix = "xx ab cd ", suffix = " cd", occurrence = 1)
        // The quote's context reached over the chapter's start: it is cut to what the chapter has there.
        val adapted = assertNotNull(adaptQuote(quote, chapter, 6))
        assertEquals("ab cd ", adapted.prefix)
        assertEquals(" cd", adapted.suffix)
        assertEquals(6, adapted.findIn(chapter))
        // At the very start there is no prefix left.
        val atStart = assertNotNull(adaptQuote(TextQuote("ab", prefix = "zz", suffix = " cd", occurrence = 3), chapter, 0))
        assertEquals("", atStart.prefix)
        assertEquals(0, atStart.findIn(chapter))
        assertNull(adaptQuote(quote, chapter, 3), "the text there is not the quote's")
    }

    @Test
    fun aTitleThatIsNotATextCannotBeCutAgain() = runTest {
        withFixture { fixture ->
            val image = fixture.manager.importLocalDocuments(listOf(ImportedDocument("page.png", ByteArray(64) { 1 }))).single()
            assertFalse(fixture.manager.canResplitLocalText(image.mangaId))
            assertNull(fixture.manager.localTextSplitQuestion(image.mangaId))
            val whole = TextSplitPlan(1, listOf(TextSplitChapter(0, "", TextSplitChapterKind.LEADING)))
            assertNull(fixture.manager.resplitLocalText(image.mangaId, whole.toLocalTextSplitChoice()))

            val text = fixture.manager.importLocalDocuments(listOf(txt(book(3)))).single()
            assertTrue(fixture.manager.canResplitLocalText(text.mangaId))
            val question = assertNotNull(fixture.manager.localTextSplitQuestion(text.mangaId))
            assertEquals(4, question.detected.size, "prefilled with the chapters the title has")
        }
    }

    @Test
    fun theQuestionOfAnUnsplitTitleHasTheDetectedChapters() = runTest {
        withFixture { fixture ->
            val old = fixture.oldSingle(book(5))
            val question = assertNotNull(fixture.manager.localTextSplitQuestion(old.manga.id))
            assertEquals(6, question.detected.size)
            assertEquals(old.manga.title, question.documentName)
        }
    }

    @Test
    fun aRunThatFailsBeforeTheOldTitleLeavesGivesItsAnnotationsBack() = runTest {
        withFixture { fixture ->
            val text = book(4)
            val old = fixture.oldSingle(text)
            val (oldScope, oldRepresentation) = assertNotNull(fixture.controller.storedTexts.unitOf(old.chapter.url))
            val navigation = PlainTextNavigation(oldScope, oldRepresentation, text)
            val start = text.indexOf("內文 3-2")
            val end = start + 6
            val quote = TextQuote(text.substring(start, end), prefix = text.substring(start - 6, start), suffix = text.substring(end, end + 6))
            val note = ContentAnnotation(
                schemaVersion = ContentAnnotation.CURRENT_SCHEMA_VERSION,
                annotationId = Uuid.random().toString(),
                kind = ContentAnnotationKind.NOTE,
                range = ReadingRange(navigation.locatorForOffset(start, quote = quote), navigation.locatorForOffset(end), quote),
                body = "note",
                createdAtEpochMillis = 10,
                updatedAtEpochMillis = 10,
            )
            fixture.foundation.annotations.put(note)
            var writes = 0
            // The first write commits the new title; the second would take the old one out of the library.
            val failing: suspend (suspend () -> Unit) -> Unit = { write ->
                if (++writes == 2) error("the library write failed")
                write()
            }
            val choice = detected(text).toLocalTextSplitChoice()

            assertFailsWith<IllegalStateException> { fixture.manager.resplitLocalText(old.manga.id, choice, failing) }

            val kept = assertNotNull(fixture.foundation.annotations.find(note.annotationId))
            assertEquals(note.scope, kept.scope, "the note is still the old title's")
            assertEquals(note.range, kept.range)
            assertTrue(assertNotNull(fixture.repository.manga(old.manga.id)).favorite)
            assertEquals(1, fixture.repository.library().size)
            // The next run moves it as if the first had not happened.
            val result = assertNotNull(fixture.manager.resplitLocalText(old.manga.id, choice))
            assertEquals(1, result.annotationsMapped)
            assertNotEquals(note.scope, assertNotNull(fixture.foundation.annotations.find(note.annotationId)).scope)
        }
    }

    @Test
    fun theFlagsAreWrittenOverTheRowsAsTheReadingPositionLeftThem() = runTest {
        withFixture { fixture ->
            val text = book(5)
            val old = fixture.oldSingle(text)
            val x = text.indexOf("內文 3-2")
            fixture.readAt(old.chapter, text, x)
            fixture.repository.patchChapter(old.chapter.id, ChapterPatch(bookmark = true))
            val plan = detected(text)
            // The new title as an interrupted earlier run left it: rows with a stale page.
            val oldKey = assertNotNull(TypedLocalChapterReference.parse(old.chapter.url)).publicationKey
            val source = assertNotNull(fixture.controller.storedTexts.read(oldKey))
            val prepared = fixture.controller.prepareResplit(source, plan)
            assertTrue(prepared.commit())
            val content = prepared.content
            val newManga = fixture.repository.upsertManga(
                Manga(source = LOCAL_SOURCE_ID, favorite = true, url = typedMangaUrl(content.chapterUrl), title = content.title, initialized = true),
            )
            content.chapters.forEachIndexed { index, chapter ->
                fixture.repository.upsertChapter(
                    Chapter(mangaId = newManga.id, url = chapter.chapterUrl, name = chapter.title, chapterNumber = index + 1.0, sourceOrder = index, lastPageRead = 4),
                )
            }
            val change = LibraryChange(null, newManga, 0, content = content)

            LocalTextStateMapper(fixture.repository, fixture.controller, { 1_000 }).map(old.manga, source, change, plan)

            val rows = fixture.rowsOf(newManga.id)
            // The chapter holding the position was reset, and the flags written next did not bring the stale page back.
            assertEquals(0, rows[3].lastPageRead)
            assertTrue(rows[3].bookmark)
            assertTrue(rows[0].read)
        }
    }

    private fun <T : Any> assertIs(value: Any?): T {
        @Suppress("UNCHECKED_CAST")
        return value as T
    }

    private suspend fun withFixture(block: suspend (Fixture) -> Unit) {
        val database = Files.createTempFile("shinsou-resplit", ".sqlite")
        val driver = JdbcSqliteDriver("jdbc:sqlite:${database.toAbsolutePath()}")
        try {
            val foundation = ContentFoundationRuntime(driver, syncModeProvider = { ContentSyncMode.V2_ACTIVE })
            val repository = ShinsouRepository()
            val manager = LocalContentManager(repository, ResplitNoFiles(), contentFoundation = foundation)
            block(Fixture(manager, repository, foundation, LocalTypedContentController(foundation, null, { 1_000 })))
        } finally {
            driver.close()
            Files.deleteIfExists(database)
        }
    }
}

private class ResplitNoFiles : AppFileSystem {
    override suspend fun write(relativePath: String, bytes: ByteArray) = Unit
    override suspend fun read(relativePath: String): ByteArray? = null
    override suspend fun exists(relativePath: String): Boolean = false
    override suspend fun delete(relativePath: String): Boolean = false
    override suspend fun deleteTree(relativeDirectory: String): Boolean = false
    override suspend fun list(relativeDirectory: String): List<String> = emptyList()
    override fun uri(relativePath: String): String = "memory://$relativePath"
}
