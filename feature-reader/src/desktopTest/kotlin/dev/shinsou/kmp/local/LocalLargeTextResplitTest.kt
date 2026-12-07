package dev.shinsou.kmp.local

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.shinsou.kmp.annotation.ContentAnnotation
import dev.shinsou.kmp.annotation.ContentAnnotationKind
import dev.shinsou.kmp.content.ContentFoundationRuntime
import dev.shinsou.kmp.content.acquisition.LEGACY_TEXT_LIMIT_BYTES
import dev.shinsou.kmp.content.acquisition.TextSplitChapter
import dev.shinsou.kmp.content.acquisition.TextSplitChapterKind
import dev.shinsou.kmp.content.acquisition.TextSplitPlan
import dev.shinsou.kmp.content.acquisition.isLargeTextPlanVersion
import dev.shinsou.kmp.content.acquisition.largeTextSectionChoices
import dev.shinsou.kmp.content.transaction.ContentSyncMode
import dev.shinsou.kmp.contract.ImportedDocument
import dev.shinsou.kmp.contract.LocalResplitResult
import dev.shinsou.kmp.crypto.Sha256
import dev.shinsou.kmp.data.ShinsouRepository
import dev.shinsou.kmp.domain.content.ContentRepresentation
import dev.shinsou.kmp.domain.content.PlainTextNavigation
import dev.shinsou.kmp.domain.model.Chapter
import dev.shinsou.kmp.domain.model.ChapterPatch
import dev.shinsou.kmp.domain.model.ReadingLocator
import dev.shinsou.kmp.domain.model.ReadingRange
import dev.shinsou.kmp.domain.model.TextQuote
import java.nio.file.Files
import java.nio.file.Path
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

/**
 * Stage S5b (TXT part) of docs/architecture/0011: a text too large to hold is cut again from a stream of its chapters, and
 * everything the in-memory re-split does (the reading state carried over, annotations moved and given back, the old title retired)
 * it does the same. The limit that routes a text to the large import is lowered, so small synthetic books are the large ones.
 */
@OptIn(ExperimentalUuidApi::class)
class LocalLargeTextResplitTest {
    private val chapterCount = 24
    private val book: String = buildString {
        append("這是一段在第一章之前的說明文字，它沒有標題。\n\n")
        repeat(chapterCount) { index ->
            append("第").append(index + 1).append("章 標題").append(index + 1).append('\n')
            repeat(6) { line -> append("內文 ").append(index + 1).append('-').append(line).append("，").append("字".repeat(10 + line)).append("\n\n") }
        }
    }
    private val bytes = book.encodeToByteArray()

    /** A limit that makes the book large: under its size. */
    private val largeLimit = bytes.size / 4L

    private fun chapterStart(number: Int): Int = book.indexOf("第${number}章 標題$number\n")

    /** Chapters cut at the heading of every [every]-th chapter, from the start. */
    private fun mergedPlan(every: Int, alsoAt: List<Int> = emptyList()): TextSplitPlan = TextSplitPlan(
        detectorVersion = 1,
        chapters = (
            listOf(TextSplitChapter(0, "序", TextSplitChapterKind.LEADING)) +
                (1..chapterCount step every).map { number -> TextSplitChapter(chapterStart(number), "合${number}", TextSplitChapterKind.HEADING) } +
                alsoAt.map { start -> TextSplitChapter(start, "切$start", TextSplitChapterKind.HEADING) }
            ).sortedBy { it.startUtf16 },
        userAdjusted = true,
    )

    private class Lab(val manager: LocalContentManager, val repository: ShinsouRepository, val foundation: ContentFoundationRuntime, val controller: LocalTypedContentController, val blobs: Path) {
        val scratchEntries: List<String>
            get() = blobs.resolve("import-scratch").toFile().list()?.toList().orEmpty()

        fun rowsOf(mangaId: Long): List<Chapter> =
            repository.currentSnapshot.chapters.filter { it.mangaId == mangaId }.sortedBy { it.chapterNumber }

        /** The texts of the units of the only publication of the store whose key is [mangaId]'s, in reading order. */
        fun unitTexts(mangaId: Long): List<String> {
            val key = assertNotNull(TypedLocalChapterReference.parse(rowsOf(mangaId).first().url)).publicationKey
            val publication = assertNotNull(foundation.publications.find(key))
            return publication.acquisitions.single().orderedUnits().map { unit ->
                val representation = unit.latestManifest!!.representations.single() as ContentRepresentation.PlainText
                foundation.blobStore.read(representation.resource.blob)!!.decodeToString()
            }
        }

        fun readAt(chapter: Chapter, unitText: String, offset: Int, at: Long = 5_000, time: Long = 100) {
            val (scope, representation) = assertNotNull(controller.storedTexts.unitOf(chapter.url))
            val locator = PlainTextNavigation(scope, representation, unitText).locatorForOffset(offset)
            kotlinx.coroutines.runBlocking { repository.markChapterProgress(chapter.id, 3, false, at, time, locator, null) }
        }

        fun note(chapter: Chapter, unitText: String, start: Int, end: Int, body: String): ContentAnnotation {
            val (scope, representation) = assertNotNull(controller.storedTexts.unitOf(chapter.url))
            val navigation = PlainTextNavigation(scope, representation, unitText)
            val quote = TextQuote(unitText.substring(start, end), prefix = unitText.substring(maxOf(0, start - 4), start), suffix = unitText.substring(end, minOf(unitText.length, end + 4)))
            return ContentAnnotation(
                schemaVersion = ContentAnnotation.CURRENT_SCHEMA_VERSION,
                annotationId = Uuid.random().toString(),
                kind = ContentAnnotationKind.NOTE,
                range = ReadingRange(navigation.locatorForOffset(start, quote = quote), navigation.locatorForOffset(end), quote),
                body = body,
                createdAtEpochMillis = 10,
                updatedAtEpochMillis = 10,
            ).also { foundation.annotations.put(it) }
        }
    }

    private suspend fun withLab(legacyLimit: Long, block: suspend (Lab) -> Unit) {
        val directory = Files.createTempDirectory("shinsou-large-resplit")
        val driver = JdbcSqliteDriver("jdbc:sqlite:${directory.resolve("db.sqlite").toAbsolutePath()}")
        try {
            val blobs = directory.resolve("blobs").also(Files::createDirectories)
            val foundation = ContentFoundationRuntime(driver, blobs.toString(), syncModeProvider = { ContentSyncMode.V2_ACTIVE })
            val repository = ShinsouRepository()
            val manager = LocalContentManager(
                repository,
                PerfNoFiles(),
                contentFoundation = foundation,
                migrationStore = PerfMemoryStore(),
                now = { 1_700_000_000_000L },
                legacyTextLimitBytes = legacyLimit,
            )
            val controller = LocalTypedContentController(foundation, null, { 1_000 }, legacyTextLimitBytes = legacyLimit)
            block(Lab(manager, repository, foundation, controller, blobs))
        } finally {
            driver.close()
            directory.toFile().deleteRecursively()
        }
    }

    private suspend fun Lab.import(): Long = manager.importLocalDocuments(listOf(ImportedDocument("story.txt", bytes))).single().mangaId

    /** What a re-split makes of the reading state, in terms that do not depend on how the book is stored. */
    private data class Observed(
        val result: LocalResplitResult,
        val read: List<Boolean>,
        val bookmarks: List<Boolean>,
        val positionChapter: Int,
        val positionOffset: Int,
        val movedNoteChapter: Int,
        val movedNoteOffset: Int,
        val crossingNoteStaysOnOld: Boolean,
        val joined: String,
        val chapterTitles: List<String>,
        val oldTitleLeft: Boolean,
    )

    private suspend fun Lab.scenario(): Observed {
        val mangaId = import()
        val old = rowsOf(mangaId)
        val oldTexts = unitTexts(mangaId)
        assertEquals(chapterCount + 1, old.size)
        // Chapters 1 to 6 are read, chapter 3 is bookmarked, and the reader is in chapter 9.
        (1..6).forEach { repository.patchChapter(old[it].id, ChapterPatch(read = true)) }
        repository.patchChapter(old[3].id, ChapterPatch(bookmark = true))
        val position = oldTexts[9].indexOf("內文 9-2")
        readAt(old[9], oldTexts[9], position)
        // A note inside chapter 12 and one that runs from chapter 12 into 13.
        val inside = oldTexts[12].indexOf("內文 12-3").let { note(old[12], oldTexts[12], it, it + 6, "inside") }
        // The new cut also starts inside chapter 12, at its fourth paragraph: the second note runs over that border.
        val border = oldTexts[12].indexOf("內文 12-4")
        val crossing = note(old[12], oldTexts[12], border - 6, border + 6, "crossing")

        val plan = mergedPlan(4, alsoAt = listOf(chapterStart(12) + border))
        val result = assertNotNull(manager.resplitLocalText(mangaId, TextSplitPlanChoice.of(plan)))

        val rows = rowsOf(result.mangaId)
        val newTexts = unitTexts(result.mangaId)
        val history = repository.currentSnapshot.histories
        val positioned = rows.indexOfFirst { row -> history.any { it.chapterId == row.id } }
        val locator = history.single { it.chapterId == rows[positioned].id }.lastLocator as ReadingLocator.Text
        val moved = assertNotNull(foundation.annotations.find(inside.annotationId))
        val movedUnit = assertNotNull(rows.indexOfFirst { assertNotNull(controller.storedTexts.unitOf(it.url)).first == moved.scope }.takeIf { it >= 0 })
        val movedStart = assertNotNull(moved.range.start as? ReadingLocator.Text).offset
        assertEquals("inside", moved.body)
        return Observed(
            result = result,
            read = rows.map { it.read },
            bookmarks = rows.map { it.bookmark },
            positionChapter = positioned,
            positionOffset = locator.offset + newTexts.take(positioned).sumOf { it.length },
            movedNoteChapter = movedUnit,
            movedNoteOffset = movedStart + newTexts.take(movedUnit).sumOf { it.length },
            crossingNoteStaysOnOld = assertNotNull(foundation.annotations.find(crossing.annotationId)).scope == crossing.scope,
            joined = newTexts.joinToString(""),
            chapterTitles = rows.map { it.name },
            oldTitleLeft = !assertNotNull(repository.manga(mangaId)).favorite,
        )
    }

    @Test
    fun aLargeTextIsCutAgainAsASmallOneIsWithItsReadingStateCarriedOver() = runTest {
        val small = withLabResult(LEGACY_TEXT_LIMIT_BYTES) { it.scenario() }
        val large = withLabResult(largeLimit) { lab ->
            lab.scenario().also { assertTrue(lab.scratchEntries.isEmpty(), "the scratch files of the cut are gone: ${lab.scratchEntries}") }
        }

        assertEquals(book, large.joined)
        assertEquals(small.joined, large.joined)
        assertEquals(small.copy(result = small.result.copy(mangaId = 0)), large.copy(result = large.result.copy(mangaId = 0)))
        assertTrue(large.oldTitleLeft)
        assertEquals(1, large.result.annotationsMapped)
        assertEquals(1, large.result.annotationsUnmapped)
        assertTrue(large.crossingNoteStaysOnOld)
        assertEquals(1 + chapterCount / 4 + 1, large.result.chapterCount)
        // The reader is in the old chapter 9 at "內文 9-2": that text, in the merged chapter that holds it.
        assertEquals(book.indexOf("內文 9-2"), large.positionOffset)
        assertEquals(book.indexOf("內文 12-3"), large.movedNoteOffset)
    }

    private suspend fun <T> withLabResult(limit: Long, block: suspend (Lab) -> T): T {
        var out: T? = null
        withLab(limit) { out = block(it) }
        @Suppress("UNCHECKED_CAST")
        return out as T
    }

    @Test
    fun theCutBookIsALargeBookOfItsOwnAndCutAgainTheSameWayIsUnchanged() = runTest {
        withLab(largeLimit) { lab ->
            val mangaId = lab.import()
            val oldKey = assertNotNull(TypedLocalChapterReference.parse(lab.rowsOf(mangaId).first().url)).publicationKey
            assertTrue(lab.controller.storedTexts.isLargeText(oldKey))
            val plan = mergedPlan(6)

            val result = assertNotNull(lab.manager.resplitLocalText(mangaId, TextSplitPlanChoice.of(plan)))

            assertTrue(result.changed)
            val newKey = assertNotNull(TypedLocalChapterReference.parse(lab.rowsOf(result.mangaId).first().url)).publicationKey
            assertNotEquals(oldKey, newKey)
            assertTrue(lab.controller.storedTexts.isLargeText(newKey), "it is still a large text: its plan records the large-text rules")
            val stored = TextSplitPlan.fromCanonicalJson(assertNotNull(lab.controller.storedTexts.splitPlanJsonOf(newKey)))
            assertTrue(isLargeTextPlanVersion(stored.detectorVersion))
            assertEquals(plan.chapters.map { it.startUtf16 }, stored.chapters.map { it.startUtf16 })
            // Its identity is that of the text and the plan: the digest of the canonical text is the file's here (UTF-8, LF only).
            val digest = Sha256.hex(bytes)
            assertEquals(lab.controller.resplitPublicationKey(assertNotNull(lab.controller.storedTexts.read(newKey)).also { it.close() }, stored), newKey)
            assertEquals("local-plain_text:sha256:$digest", assertNotNull(lab.controller.storedTexts.read(newKey)).use { it.baseImportId })

            // The same cut again is no change, and writes nothing.
            val publications = lab.foundation.publications.all().size
            val again = assertNotNull(lab.manager.resplitLocalText(result.mangaId, TextSplitPlanChoice.of(plan)))
            assertFalse(again.changed)
            assertEquals(publications, lab.foundation.publications.all().size)
            assertTrue(lab.scratchEntries.isEmpty())
        }
    }

    @Test
    fun theStreamedDigestIsTheDigestOfTheWholeTextAndTheIdOfTheSmallBook() = runTest {
        // The same canonical text stored as one unit in memory and as chapters on disk: one base import id.
        val small = withLabResult(LEGACY_TEXT_LIMIT_BYTES) { lab ->
            val mangaId = lab.import()
            val key = assertNotNull(TypedLocalChapterReference.parse(lab.rowsOf(mangaId).first().url)).publicationKey
            val stored = assertNotNull(lab.controller.storedTexts.read(key))
            assertFalse(stored.isLarge)
            assertEquals(baseImportIdOfText(book), stored.baseImportId)
            stored.baseImportId
        }
        val large = withLabResult(largeLimit) { lab ->
            val mangaId = lab.import()
            val key = assertNotNull(TypedLocalChapterReference.parse(lab.rowsOf(mangaId).first().url)).publicationKey
            assertNotNull(lab.controller.storedTexts.read(key)).use { stored ->
                assertTrue(stored.isLarge)
                assertEquals(book.length, stored.text.length)
                assertEquals(book, stored.text.toString().let { _ -> (stored.text as dev.shinsou.kmp.content.acquisition.PagedText).substring(0, stored.text.length) })
                stored.baseImportId
            }
        }
        assertEquals(small, large)
        assertEquals("local-plain_text:sha256:${Sha256.hex(bytes)}", large)
    }

    @Test
    fun theQuestionOfALargeTextOffersTheLargeTextSizesAndTheCutItHas() = runTest {
        withLab(largeLimit) { lab ->
            val mangaId = lab.import()
            val question = assertNotNull(lab.manager.localTextSplitQuestion(mangaId))
            assertTrue(isLargeTextPlanVersion(question.detectorVersion))
            assertEquals(largeTextSectionChoices(book.length), question.sizeSplits.map { it.sectionChars })
            assertEquals(chapterCount + 1, question.detected.size)
            assertEquals(book.length, question.textLength)
            // Stage S8: the question keeps the text it read for the answer; dismissed, the scratch file goes (SplitSessionReuseTest has the rest).
            assertTrue(lab.scratchEntries.isNotEmpty(), "the question keeps the book for its answer")
            lab.manager.discardSplitQuestion(mangaId)
            assertTrue(lab.scratchEntries.isEmpty(), "the scratch file is gone with the dismissed question")
        }
    }

    @Test
    fun aCutThatDoesNotFitTheTextIsRefusedAndLeavesNothingBehind() = runTest {
        withLab(largeLimit) { lab ->
            val mangaId = lab.import()
            val outOfText = TextSplitPlan(
                detectorVersion = 1,
                chapters = listOf(TextSplitChapter(0, "a", TextSplitChapterKind.LEADING), TextSplitChapter(book.length + 10, "b", TextSplitChapterKind.HEADING)),
                userAdjusted = true,
            )
            assertFailsWith<LocalContentImportException> { lab.manager.resplitLocalText(mangaId, TextSplitPlanChoice.of(outOfText)) }
            assertEquals(1, lab.foundation.publications.all().size)
            assertTrue(lab.scratchEntries.isEmpty(), "the scratch file is deleted when the cut is refused")
            assertTrue(assertNotNull(lab.repository.manga(mangaId)).favorite)
        }
    }

    @Test
    fun aRunThatFailsBeforeTheOldTitleLeavesGivesItsAnnotationsBackAndTheNextRunFinishes() = runTest {
        withLab(largeLimit) { lab ->
            val mangaId = lab.import()
            val old = lab.rowsOf(mangaId)
            val texts = lab.unitTexts(mangaId)
            val start = texts[5].indexOf("內文 5-2")
            val note = lab.note(old[5], texts[5], start, start + 6, "note")
            var writes = 0
            // The first write commits the new title; the second would take the old one out of the library.
            val failing: suspend (suspend () -> Unit) -> Unit = { write ->
                if (++writes == 2) error("the library write failed")
                write()
            }

            assertFailsWith<IllegalStateException> { lab.manager.resplitLocalText(mangaId, TextSplitPlanChoice.of(mergedPlan(3)), failing) }

            assertEquals(note.scope, assertNotNull(lab.foundation.annotations.find(note.annotationId)).scope, "the note is still the old title's")
            assertTrue(assertNotNull(lab.repository.manga(mangaId)).favorite)
            assertTrue(lab.scratchEntries.isEmpty())
            val result = assertNotNull(lab.manager.resplitLocalText(mangaId, TextSplitPlanChoice.of(mergedPlan(3))))
            assertEquals(1, result.annotationsMapped)
        }
    }

    @Test
    fun aBookTooLargeToJoinIsReadByTheMaintenanceFlowsThatNeedAStringNowhere() = runTest {
        // The upgrade and the change back read the texts of EPUBs, which are never large; a large text is not offered to them.
        withLab(largeLimit) { lab ->
            val mangaId = lab.import()
            val key = assertNotNull(TypedLocalChapterReference.parse(lab.rowsOf(mangaId).first().url)).publicationKey
            assertNull(lab.controller.storedTexts.readInMemory(key))
            assertFalse(lab.controller.storedTexts.hasRichUnit(key))
            // The re-split of every unit (a text the readers hold whole) is bounded by the reader, not by the store.
            val bounded = LocalTypedContentController(lab.foundation, null, { 1_000 }, legacyTextLimitBytes = largeLimit, readBounds = LocalReadBounds(textUnitBytes = 64))
            val chapterUrl = lab.rowsOf(mangaId).first().url
            assertFailsWith<LocalContentUnavailableException> { bounded.load(chapterUrl) }
            assertNotNull(bounded.storedTexts.read(key)).use { stored -> assertEquals(book.length, stored.text.length) }
        }
    }

    @Test
    fun aTextUnitOverTheBoundOfAReaderIsUnavailableNotReadAndNotACrash() = runTest {
        // A text of the in-memory path: its unit is one body the readers hold whole, up to their bound.
        withLab(LEGACY_TEXT_LIMIT_BYTES) { lab ->
            val mangaId = lab.import()
            val url = lab.rowsOf(mangaId).first().url
            val key = assertNotNull(TypedLocalChapterReference.parse(url)).publicationKey
            val bounded = LocalTypedContentController(lab.foundation, null, { 1_000 }, readBounds = LocalReadBounds(textUnitBytes = 32))
            val refused = assertFailsWith<LocalContentUnavailableException> { bounded.load(url) }
            assertTrue(refused.message.orEmpty().contains("too large"), refused.message)
            assertFailsWith<LocalContentUnavailableException> { bounded.storedTexts.read(key) }
            // Within the bound both read it.
            val within = LocalTypedContentController(lab.foundation, null, { 1_000 }, readBounds = LocalReadBounds(textUnitBytes = bytes.size + 1L))
            assertNotNull(within.load(url))
            assertEquals(book, assertNotNull(within.storedTexts.read(key)).inMemoryText)
        }
    }
}

/** The answer to the question of a re-split: [plan] as the choice. */
private object TextSplitPlanChoice {
    fun of(plan: TextSplitPlan) = plan.toLocalTextSplitChoice()
}
