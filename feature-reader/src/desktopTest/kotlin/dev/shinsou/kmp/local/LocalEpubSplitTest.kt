package dev.shinsou.kmp.local

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.shinsou.kmp.annotation.ContentAnnotation
import dev.shinsou.kmp.annotation.ContentAnnotationKind
import dev.shinsou.kmp.content.ContentFoundationRuntime
import dev.shinsou.kmp.content.acquisition.EpubArchiveEntry
import dev.shinsou.kmp.content.acquisition.EpubArchiveExtractor
import dev.shinsou.kmp.content.acquisition.EpubSplitPlan
import dev.shinsou.kmp.content.transaction.ContentSyncMode
import dev.shinsou.kmp.contract.ImportedDocument
import dev.shinsou.kmp.data.ShinsouRepository
import dev.shinsou.kmp.domain.content.EpubSpineNavigation
import dev.shinsou.kmp.domain.model.Chapter
import dev.shinsou.kmp.domain.model.ChapterPatch
import dev.shinsou.kmp.domain.model.LOCAL_SOURCE_ID
import dev.shinsou.kmp.domain.model.Manga
import dev.shinsou.kmp.domain.model.ReaderSettings
import dev.shinsou.kmp.domain.model.ReadingLocator
import dev.shinsou.kmp.domain.model.ReadingRange
import dev.shinsou.kmp.domain.model.TextQuote
import dev.shinsou.kmp.files.AppFileSystem
import dev.shinsou.kmp.files.KeyValueStore
import dev.shinsou.kmp.reader.buildReaderChapterNavigation
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import kotlinx.coroutines.test.runTest

/** Stage S5 of docs/architecture/0009: EPUB imports are books of chapters, and earlier unsplit ones are converted. */
@OptIn(ExperimentalUuidApi::class)
class LocalEpubSplitTest {
    private val naming = LocalChapterNaming(beginning = { "開頭" }, part = { "第${it}部分" })

    private val chaptered = SyntheticEpub(
        documents = 6,
        navLabels = mapOf(0 to "第一章", 2 to "第二章", 4 to "第三章"),
    )

    private class MemoryStore : KeyValueStore {
        val values = HashMap<String, String>()
        override suspend fun getString(key: String): String? = values[key]
        override suspend fun putString(key: String, value: String) {
            values[key] = value
        }
        override suspend fun remove(key: String) {
            values.remove(key)
        }
    }

    private class Env(
        val foundation: ContentFoundationRuntime,
        val repository: ShinsouRepository,
        val books: MutableMap<String, List<EpubArchiveEntry>>,
        val naming: LocalChapterNaming,
    ) {
        val store = MemoryStore()
        var failExtraction = false
        private val extractor = EpubArchiveExtractor { bytes, _ ->
            check(!failExtraction) { "extraction failed" }
            books.getValue(bytes.decodeToString().removePrefix("epub:"))
        }
        val controller = LocalTypedContentController(foundation, extractor, { 1_000 })

        fun add(name: String, book: SyntheticEpub): ImportedDocument {
            books[name] = book.entries()
            return ImportedDocument("$name.epub", "epub:$name".encodeToByteArray())
        }

        fun manager(maxAutoConversionEpubBytes: Long = DEFAULT_MAX_AUTO_CONVERSION_EPUB_BYTES) = LocalContentManager(
            repository,
            EpubNoFiles(),
            contentFoundation = foundation,
            epubArchiveExtractor = extractor,
            chapterNaming = naming,
            migrationStore = store,
            maxAutoConversionEpubBytes = maxAutoConversionEpubBytes,
        )

        /** A title as the version before the split wrote it: one unit, and a row of its own. */
        suspend fun oldSingle(name: String, book: SyntheticEpub): Manga {
            val prepared = controller.prepare(add(name, book))
            assertTrue(prepared.commit())
            val content = prepared.content
            val manga = repository.upsertManga(
                Manga(source = LOCAL_SOURCE_ID, favorite = true, url = typedMangaUrl(content.chapterUrl), title = content.title, initialized = true),
            )
            repository.upsertChapter(Chapter(mangaId = manga.id, url = content.chapterUrl, name = content.title, chapterNumber = 1.0, sourceOrder = 0))
            return manga
        }

        fun chaptersOf(mangaId: Long) = repository.currentSnapshot.chapters.filter { it.mangaId == mangaId }.sortedBy { it.chapterNumber }
    }

    @Test
    fun anImportedEpubIsOneTitleWithAChapterPerNavigationEntryAndEachOpens() = runTest {
        withEnv { env ->
            val manager = env.manager()
            val imported = manager.importLocalDocuments(listOf(env.add("novel", chaptered))).single()

            val rows = env.chaptersOf(imported.mangaId)
            assertEquals(listOf("第一章", "第二章", "第三章"), rows.map { it.name })
            assertEquals(listOf(1.0, 2.0, 3.0), rows.map { it.chapterNumber })
            assertEquals(listOf(2, 1, 0), rows.map { it.sourceOrder }, "counted from the newest chapter, as for any title")
            assertEquals(1, env.foundation.publications.all().size)
            assertEquals(3, env.foundation.publications.all().single().acquisitions.single().units.size)
            assertEquals(1, env.repository.library().size)
            rows.forEachIndexed { index, row ->
                val session = assertNotNull(manager.loadReaderChapter(imported.mangaId, row.id).typedSession)
                val navigation = session.content.navigation as EpubSpineNavigation
                assertEquals(2, navigation.itemCount)
                assertEquals("OEBPS/Text/ch${(index * 2).toString().padStart(4, '0')}.xhtml", navigation.representation.documents.first().href)
            }
        }
    }

    @Test
    fun theReaderWalksFromOneChapterOfAnEpubToTheNextInReadingOrder() = runTest {
        withEnv { env ->
            val imported = env.manager().importLocalDocuments(listOf(env.add("novel", chaptered))).single()
            val manga = assertNotNull(env.repository.manga(imported.mangaId))
            val chapters = env.repository.currentSnapshot.chapters.filter { it.mangaId == manga.id }
            val inReadingOrder = chapters.sortedBy { it.chapterNumber }

            val fromFirst = buildReaderChapterNavigation(chapters, inReadingOrder[0].id, manga, ReaderSettings())
            assertNull(fromFirst.previous)
            assertEquals(inReadingOrder[1].id, fromFirst.next?.id)
            val fromSecond = buildReaderChapterNavigation(chapters, inReadingOrder[1].id, manga, ReaderSettings())
            assertEquals(inReadingOrder[0].id, fromSecond.previous?.id)
            assertEquals(inReadingOrder[2].id, fromSecond.next?.id)
            assertNull(buildReaderChapterNavigation(chapters, inReadingOrder[2].id, manga, ReaderSettings()).next)
            assertEquals(inReadingOrder.map { it.id }, fromSecond.storyOrder.map { it.id })
        }
    }

    @Test
    fun aLeadingChapterAndNamelessPartsAreNamedByTheApp() = runTest {
        withEnv { env ->
            val manager = env.manager()
            val leading = manager.importLocalDocuments(
                listOf(env.add("lead", SyntheticEpub(documents = 4, navLabels = mapOf(2 to "Main", 3 to "End")))),
            ).single()
            assertEquals(listOf("開頭", "Main", "End"), env.chaptersOf(leading.mangaId).map { it.name })

            val parts = manager.importLocalDocuments(
                listOf(env.add("parts", SyntheticEpub(documents = 4, navLabels = emptyMap()))),
            ).single()
            assertEquals(listOf("第1部分", "第2部分", "第3部分", "第4部分"), env.chaptersOf(parts.mangaId).map { it.name })
        }
    }

    @Test
    fun aBookWithNothingToCutByStaysOneChapter() = runTest {
        withEnv { env ->
            val imported = env.manager().importLocalDocuments(listOf(env.add("short", SyntheticEpub(documents = 1)))).single()

            assertEquals(1, env.chaptersOf(imported.mangaId).size)
            assertNull(env.foundation.publications.all().single().acquisitions.single().splitPlanJson)
        }
    }

    @Test
    fun anUnsplitEpubInTheStoreStaysAsItIsWhenItsFileIsImportedAgain() = runTest {
        withEnv { env ->
            val old = env.oldSingle("novel", chaptered)

            val again = env.manager().importLocalDocuments(listOf(env.add("novel", chaptered))).single()

            assertEquals(old.id, again.mangaId)
            assertEquals(1, env.chaptersOf(again.mangaId).size)
            assertEquals(1, env.foundation.publications.all().size, "no second publication was staged")
        }
    }

    @Test
    fun anEpubOverTheSizeTheBackgroundConversionReadsStaysOneChapterAndIsNotTriedAgain() = runTest {
        withEnv { env ->
            val old = env.oldSingle("novel", chaptered)
            val archiveBytes = "epub:novel".length.toLong()

            // The archive is bigger than the manager is willing to hold in the background.
            val tooLarge = env.manager(maxAutoConversionEpubBytes = archiveBytes - 1).migrateLocalTextBooks()
            assertEquals(LocalTextMigrationResult(notNeeded = 1), tooLarge)
            assertTrue(assertNotNull(env.repository.manga(old.id)).favorite)
            assertEquals(1, env.chaptersOf(old.id).size)
            assertEquals(LocalTextMigrationResult(), env.manager().migrateLocalTextBooks(), "recorded: not tried again")
        }
    }

    @Test
    fun theSameFileImportedOnAnotherDeviceGetsTheSameTitleAndChapterIdentities() = runTest {
        val first = withEnv { env ->
            val imported = env.manager().importLocalDocuments(listOf(env.add("novel", chaptered))).single()
            env.repository.manga(imported.mangaId)!!.url to env.chaptersOf(imported.mangaId).map { it.url }
        }
        val second = withEnv { env ->
            val imported = env.manager().importLocalDocuments(listOf(env.add("novel", chaptered))).single()
            env.repository.manga(imported.mangaId)!!.url to env.chaptersOf(imported.mangaId).map { it.url }
        }

        assertEquals(first, second)
    }

    @Test
    fun reimportingASplitEpubChangesNothing() = runTest {
        withEnv { env ->
            val manager = env.manager()
            val imported = manager.importLocalDocuments(listOf(env.add("novel", chaptered))).single()
            val rows = env.chaptersOf(imported.mangaId)
            env.repository.patchChapter(rows[1].id, ChapterPatch(read = true, bookmark = true))

            val again = manager.importLocalDocuments(listOf(env.add("novel", chaptered))).single()

            assertEquals(imported.mangaId, again.mangaId)
            assertEquals(rows.map { it.id }, env.chaptersOf(again.mangaId).map { it.id })
            assertTrue(env.chaptersOf(again.mangaId)[1].read && env.chaptersOf(again.mangaId)[1].bookmark)
            assertEquals(1, env.foundation.publications.all().size)
        }
    }

    @Test
    fun anOldUnsplitEpubBecomesChaptersWithItsProgressReadFlagsBookmarkAndNotesCarriedOver() = runTest {
        withEnv { env ->
            val old = env.oldSingle("novel", chaptered)
            val oldRow = env.chaptersOf(old.id).single()
            val oldSession = assertNotNull(env.controller.load(oldRow.url))
            val oldNavigation = oldSession.content.navigation as EpubSpineNavigation
            // Reading in spine document 3, 40% through it, on its second visual page of seven.
            val reading = oldNavigation.locator(3, "epubcfi(/6/8!/4/2/1:5)", progression = 0.4, offsetHint = 5)
            env.repository.markChapterProgress(oldRow.id, 1, false, readAt = 500, timeRead = 60, lastLocator = reading, lastPageCount = 7)
            env.repository.patchChapter(oldRow.id, ChapterPatch(bookmark = true))
            val inside = annotation(oldNavigation, 3, 3)
            val first = annotation(oldNavigation, 0, 0)
            val crossing = annotation(oldNavigation, 1, 5)
            listOf(inside, first, crossing).forEach { env.foundation.annotations.put(it) }

            val manager = env.manager()
            val result = manager.migrateLocalTextBooks()

            assertEquals(LocalTextMigrationResult(converted = 1), result)
            assertFalse(assertNotNull(env.repository.manga(old.id)).favorite)
            val replacement = env.repository.currentSnapshot.mangas.single { it.favorite }
            val rows = env.chaptersOf(replacement.id)
            assertEquals(listOf("第一章", "第二章", "第三章"), rows.map { it.name })
            // Document 3 is the second document of the second chapter.
            val session = assertNotNull(manager.loadReaderChapter(replacement.id, rows[1].id).typedSession)
            val navigation = session.content.navigation as EpubSpineNavigation
            val history = assertNotNull(env.repository.currentSnapshot.histories.singleOrNull { it.chapterId == rows[1].id })
            val moved = history.lastLocator as ReadingLocator.Epub
            assertEquals(1, navigation.indexOf(moved), "the position is in the chapter's own spine")
            assertEquals(navigation.scope, moved.scope)
            assertEquals("epubcfi(/6/4!/4/2/1:5)", moved.cfi, "the spine step of the CFI is the document's place in the chapter")
            assertEquals(0.4, moved.progression)
            assertEquals(5, moved.offsetHint)
            assertEquals(60, history.timeRead)
            assertEquals(1, env.chaptersOf(replacement.id)[1].lastPageRead, "rows=${env.chaptersOf(replacement.id).map { it.lastPageRead }} hist=${env.repository.currentSnapshot.histories}")
            assertEquals(7, history.lastPageCount)
            assertNull(env.repository.currentSnapshot.histories.firstOrNull { it.chapterId == rows[0].id })
            // The chapter before the reading position is read, and the bookmark is on the chapter being read.
            assertEquals(listOf(true, false, false), rows.map { it.read })
            assertEquals(listOf(false, true, false), rows.map { it.bookmark })
            // Notes inside one chapter move to it; the one that crosses chapters stays on the old title.
            val movedInside = assertNotNull(env.foundation.annotations.find(inside.annotationId))
            assertEquals(navigation.scope, movedInside.scope)
            assertEquals("epubcfi(/6/4!/4/2/1:0)", (movedInside.range.start as ReadingLocator.Epub).cfi)
            val movedFirst = assertNotNull(env.foundation.annotations.find(first.annotationId))
            assertEquals("epubcfi(/6/2!/4/2/1:0)", (movedFirst.range.start as ReadingLocator.Epub).cfi)
            assertTrue(movedFirst.scope != oldNavigation.scope)
            assertEquals(oldNavigation.scope, assertNotNull(env.foundation.annotations.find(crossing.annotationId)).scope)

            // Another pass has nothing left to do; the replaced title stays out of the library.
            assertEquals(LocalTextMigrationResult(), manager.migrateLocalTextBooks())
            assertEquals(LocalTypedProjectionRepairResult(0, 0, 0), manager.repairTypedContentLegacyProjection())
            assertFalse(assertNotNull(env.repository.manga(old.id)).favorite)
        }
    }

    @Test
    fun theConversionCoversEpubsAndTextsInOnePassAndLeavesOneChapterBooksAlone() = runTest {
        withEnv { env ->
            val epub = env.oldSingle("novel", chaptered)
            val single = env.oldSingle("short", SyntheticEpub(documents = 1))
            val text = run {
                val prepared = env.controller.prepare(
                    ImportedDocument("story.txt", buildString {
                        repeat(3) { index -> append("第").append(index + 1).append("章 標題\n").append("內文\n\n".repeat(6)) }
                    }.encodeToByteArray()),
                )
                assertTrue(prepared.commit())
                val manga = env.repository.upsertManga(
                    Manga(source = LOCAL_SOURCE_ID, favorite = true, url = typedMangaUrl(prepared.content.chapterUrl), title = "story", initialized = true),
                )
                env.repository.upsertChapter(Chapter(mangaId = manga.id, url = prepared.content.chapterUrl, name = "story", chapterNumber = 1.0, sourceOrder = 0))
                manga
            }

            val manager = env.manager()
            assertEquals(LocalTextMigrationResult(converted = 2, notNeeded = 1), manager.migrateLocalTextBooks())

            assertFalse(assertNotNull(env.repository.manga(epub.id)).favorite)
            assertFalse(assertNotNull(env.repository.manga(text.id)).favorite)
            assertTrue(assertNotNull(env.repository.manga(single.id)).favorite)
            assertEquals(LocalTextMigrationResult(), manager.migrateLocalTextBooks())
        }
    }

    @Test
    fun aPositionWhoseCfiIsNotOfTheBooksFormIsPutAtTheStartOfItsDocument() = runTest {
        withEnv { env ->
            val old = env.oldSingle("novel", chaptered)
            val oldRow = env.chaptersOf(old.id).single()
            val navigation = env.controller.load(oldRow.url)!!.content.navigation as EpubSpineNavigation
            // The CFI names spine step 2 while the locator's document is the fourth: not a CFI this book makes.
            val odd = navigation.locator(3, "epubcfi(/6/2!/4/1:0)", progression = 0.9)
            env.repository.markChapterProgress(oldRow.id, 3, false, readAt = 700, lastLocator = odd, lastPageCount = 9)

            val result = assertNotNull(env.manager().resplitLocalEpub(old.id))

            assertEquals(3, result.chapterCount)
            assertEquals(1, result.progressMapped)
            assertEquals(1, result.progressApproximated)
            val rows = env.chaptersOf(result.mangaId)
            val history = env.repository.currentSnapshot.histories.single { it.chapterId == rows[1].id }
            val locator = history.lastLocator as ReadingLocator.Epub
            assertEquals("epubcfi(/6/4!/4/1:0)", locator.cfi)
            assertEquals(0.0, locator.progression)
            assertEquals(0, rows[1].lastPageRead)
            assertNull(history.lastPageCount)
        }
    }

    @Test
    fun theDetailScreenOffersTheConversionOnlyToAnUnsplitEpubWithChapters() = runTest {
        withEnv { env ->
            val manager = env.manager()
            val unsplit = env.oldSingle("novel", chaptered)
            val single = env.oldSingle("short", SyntheticEpub(documents = 1))
            val image = manager.importLocalDocuments(listOf(ImportedDocument("page.png", ByteArray(64) { 1 }))).single()

            assertTrue(manager.canResplitLocalText(unsplit.id))
            assertFalse(manager.canResplitLocalText(single.id))
            assertFalse(manager.canResplitLocalText(image.mangaId))
            assertNull(manager.localTextSplitQuestion(unsplit.id), "there is nothing to choose")
            assertNull(manager.resplitLocalEpub(single.id))
            assertNull(manager.resplitLocalEpub(image.mangaId))

            val result = assertNotNull(manager.resplitLocalEpub(unsplit.id))
            assertTrue(result.changed)
            assertEquals(3, result.chapterCount)
            assertFalse(assertNotNull(env.repository.manga(unsplit.id)).favorite)
            assertFalse(manager.canResplitLocalText(result.mangaId), "a split title is not cut again")
            assertNull(manager.resplitLocalEpub(result.mangaId))
        }
    }

    @Test
    fun aFailedConversionLeavesTheOldTitleAndIsTriedAgain() = runTest {
        withEnv { env ->
            val old = env.oldSingle("novel", chaptered)
            env.failExtraction = true

            val failed = env.manager().migrateLocalTextBooks()

            assertEquals(1, failed.failed)
            assertTrue(assertNotNull(env.repository.manga(old.id)).favorite)
            assertEquals(1, env.repository.library().size)
            env.failExtraction = false
            assertEquals(1, env.manager().migrateLocalTextBooks().converted)
        }
    }

    @Test
    fun aConversionThatFailsBeforeTheOldTitleLeavesGivesItsNotesBack() = runTest {
        withEnv { env ->
            val old = env.oldSingle("novel", chaptered)
            val oldRow = env.chaptersOf(old.id).single()
            val oldNavigation = assertNotNull(env.controller.load(oldRow.url)).content.navigation as EpubSpineNavigation
            val inside = annotation(oldNavigation, 3, 3)
            env.foundation.annotations.put(inside)
            var writes = 0
            // The first write commits the new title; the second would take the old one out of the library.
            val failing: suspend (suspend () -> Unit) -> Unit = { write ->
                if (++writes == 2) error("the library write failed")
                write()
            }

            assertFailsWith<IllegalStateException> { env.manager().resplitLocalEpub(old.id, failing) }

            val kept = assertNotNull(env.foundation.annotations.find(inside.annotationId))
            assertEquals(inside.scope, kept.scope, "the note is still the old title's")
            assertEquals(inside.range, kept.range)
            assertTrue(assertNotNull(env.repository.manga(old.id)).favorite)
            assertEquals(1, env.repository.library().size)
            // And the next run moves it, as if the first had not happened.
            val result = assertNotNull(env.manager().resplitLocalEpub(old.id))
            assertEquals(1, result.annotationsMapped)
        }
    }

    @Test
    fun theNavigationPlanTheMigrationUsesIsTheOneANewImportGets() = runTest {
        withEnv { env ->
            val old = env.oldSingle("novel", chaptered)
            val key = TypedLocalChapterReference.parse(env.chaptersOf(old.id).single().url)!!.publicationKey
            val source = assertNotNull(env.controller.storedEpubs.read(key))
            val fromStored = env.controller.storedEpubs.navigationPlanOf(source)

            val imported = env.manager().importLocalDocuments(listOf(env.add("other", chaptered))).single()
            val newKey = TypedLocalChapterReference.parse(env.chaptersOf(imported.mangaId).first().url)!!.publicationKey

            assertEquals(fromStored.chapters, env.controller.storedEpubs.planOf(newKey)!!.chapters)
            assertEquals(EpubSplitPlan.fromCanonicalJson(fromStored.canonicalJson()), fromStored)
        }
    }

    private fun annotation(navigation: EpubSpineNavigation, startDocument: Int, endDocument: Int): ContentAnnotation {
        fun cfi(document: Int, offset: Int) = "epubcfi(/6/${(document + 1) * 2}!/4/2/1:$offset)"
        return ContentAnnotation(
            schemaVersion = ContentAnnotation.CURRENT_SCHEMA_VERSION,
            annotationId = Uuid.random().toString(),
            kind = ContentAnnotationKind.NOTE,
            range = ReadingRange(
                start = navigation.locator(startDocument, cfi(startDocument, 0)),
                end = navigation.locator(endDocument, cfi(endDocument, 4)),
                quote = TextQuote("Document $startDocument"),
            ),
            body = "note $startDocument-$endDocument",
            createdAtEpochMillis = 10,
            updatedAtEpochMillis = 10,
        )
    }

    private suspend fun <T> withEnv(block: suspend (Env) -> T): T {
        val database = Files.createTempFile("shinsou-epub-split", ".sqlite")
        val driver = JdbcSqliteDriver("jdbc:sqlite:${database.toAbsolutePath()}")
        try {
            val foundation = ContentFoundationRuntime(driver, syncModeProvider = { ContentSyncMode.V2_ACTIVE })
            return block(Env(foundation, ShinsouRepository(), HashMap(), naming))
        } finally {
            driver.close()
            Files.deleteIfExists(database)
        }
    }
}

private class EpubNoFiles : AppFileSystem {
    override suspend fun write(relativePath: String, bytes: ByteArray) = Unit
    override suspend fun read(relativePath: String): ByteArray? = null
    override suspend fun exists(relativePath: String): Boolean = false
    override suspend fun delete(relativePath: String): Boolean = false
    override suspend fun deleteTree(relativeDirectory: String): Boolean = false
    override suspend fun list(relativeDirectory: String): List<String> = emptyList()
    override fun uri(relativePath: String): String = "memory://$relativePath"
}
