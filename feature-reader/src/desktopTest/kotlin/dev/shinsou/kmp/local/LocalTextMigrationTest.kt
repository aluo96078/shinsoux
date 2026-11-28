package dev.shinsou.kmp.local

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.shinsou.kmp.content.ContentFoundationRuntime
import dev.shinsou.kmp.content.acquisition.MAX_SPLIT_TITLE_CHARS
import dev.shinsou.kmp.content.acquisition.MAX_TEXT_SPLIT_CHAPTERS
import dev.shinsou.kmp.content.acquisition.TextSplitChapter
import dev.shinsou.kmp.content.acquisition.TextSplitChapterKind
import dev.shinsou.kmp.content.acquisition.TextSplitPlan
import dev.shinsou.kmp.content.acquisition.TextSplitPlanSource
import dev.shinsou.kmp.content.acquisition.detectTextOutline
import dev.shinsou.kmp.content.transaction.ContentSyncMode
import dev.shinsou.kmp.contract.ImportedDocument
import dev.shinsou.kmp.contract.LocalTextSplitChoice
import dev.shinsou.kmp.data.ShinsouRepository
import dev.shinsou.kmp.domain.model.Chapter
import dev.shinsou.kmp.domain.model.LOCAL_SOURCE_ID
import dev.shinsou.kmp.domain.model.Manga
import dev.shinsou.kmp.files.KeyValueStore
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest

/** Stage S4 of docs/architecture/0009: the background conversion of titles an earlier version imported as one unit. */
class LocalTextMigrationTest {
    private fun book(chapters: Int): String = buildString {
        append("這是一段在第一章之前的說明文字，它沒有標題。\n\n")
        repeat(chapters) { index ->
            append("第").append(index + 1).append("章 標題").append(index + 1).append('\n')
            repeat(6) { line -> append("內文 ").append(index + 1).append('-').append(line).append("\n\n") }
        }
    }

    private fun txt(text: String) = ImportedDocument("story.txt", text.encodeToByteArray())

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
        val controller: LocalTypedContentController,
        val store: MemoryStore,
    ) {
        fun manager(
            attempts: Int = DEFAULT_MAX_MIGRATION_ATTEMPTS,
            planner: (String, String, () -> Unit) -> TextSplitPlan = ::detectedSplitPlan,
        ) = LocalContentManager(
            repository,
            MigrationNoFiles(),
            contentFoundation = foundation,
            migrationStore = store,
            maxMigrationAttempts = attempts,
            migrationPlanner = planner,
        )

        suspend fun oldSingle(name: String, text: String): Manga {
            val prepared = controller.prepare(ImportedDocument("$name.txt", text.encodeToByteArray()))
            assertTrue(prepared.commit())
            val content = prepared.content
            val manga = repository.upsertManga(
                Manga(source = LOCAL_SOURCE_ID, favorite = true, url = typedMangaUrl(content.chapterUrl), title = name, initialized = true),
            )
            repository.upsertChapter(Chapter(mangaId = manga.id, url = content.chapterUrl, name = name, chapterNumber = 1.0, sourceOrder = 0))
            return manga
        }

        fun chaptersOf(mangaId: Long) = repository.currentSnapshot.chapters.filter { it.mangaId == mangaId }
    }

    @Test
    fun anOldSingleUnitTextBecomesChaptersAndOneChapterTextsAndImagesAreLeftAlone() = runTest {
        withEnv { env ->
            val manager = env.manager()
            val chapters = env.oldSingle("long", book(4))
            val plain = env.oldSingle("plain", "just a few words\n\nand some more\n")
            val image = manager.importLocalDocuments(listOf(ImportedDocument("page.png", ByteArray(64) { 1 }))).single()
            // A split title imported by this version is not converted either.
            val split = manager.importLocalDocuments(listOf(txt(book(3)))).single()

            val first = manager.migrateLocalTextBooks()

            assertEquals(LocalTextMigrationResult(converted = 1, notNeeded = 1), first)
            assertEquals(1, manager.convertedTitles.value)
            assertFalse(assertNotNull(env.repository.manga(chapters.id)).favorite)
            val replacement = env.repository.currentSnapshot.mangas.single { it.favorite && it.title == "long" }
            assertEquals(5, env.chaptersOf(replacement.id).size)
            assertEquals(1, env.chaptersOf(plain.id).size)
            assertTrue(assertNotNull(env.repository.manga(plain.id)).favorite)
            assertTrue(assertNotNull(env.repository.manga(image.mangaId)).favorite)
            assertEquals(4, env.chaptersOf(split.mangaId).size)
            assertEquals(1, env.foundation.publications.all().count { it.title == "plain" })

            // The next pass has nothing left to do, and does not read the one-chapter text again.
            assertEquals(LocalTextMigrationResult(), manager.migrateLocalTextBooks())
            manager.acknowledgeConvertedTitles()
            assertEquals(0, manager.convertedTitles.value)
            // Startup repair does not bring the replaced title back.
            assertEquals(LocalTypedProjectionRepairResult(0, 0, 0), manager.repairTypedContentLegacyProjection())
            assertFalse(assertNotNull(env.repository.manga(chapters.id)).favorite)
        }
    }

    @Test
    fun aFailingTitleIsTriedAgainOnTheNextLaunchesThenGivenUpAndStaysReadable() = runTest {
        withEnv { env ->
            val old = env.oldSingle("long", book(3))
            val failing: (String, String, () -> Unit) -> TextSplitPlan = { _, _, _ -> error("detector failed") }

            // Each launch is a manager of its own over the same store: the attempts are kept between them.
            val results = (1..4).map {
                env.manager(planner = failing).migrateLocalTextBooks()
            }

            assertEquals(listOf(1, 1, 1, 0), results.map { it.failed })
            assertEquals(0, results.sumOf { it.converted })
            assertTrue(assertNotNull(env.repository.manga(old.id)).favorite, "the old title stays")
            val session = env.manager().loadReaderChapter(old.id, env.chaptersOf(old.id).single().id).typedSession
            assertNotNull(session, "and stays readable")
            // Given up: even a working detector does not try it again.
            assertEquals(LocalTextMigrationResult(), env.manager().migrateLocalTextBooks())
            assertTrue(assertNotNull(env.repository.manga(old.id)).favorite)
        }
    }

    @Test
    fun aTitleOpenInTheReaderWaitsForTheNextPass() = runTest {
        withEnv { env ->
            val manager = env.manager()
            val old = env.oldSingle("long", book(3))
            manager.setOpenTitles { setOf(old.id) }

            assertEquals(LocalTextMigrationResult(deferred = 1), manager.migrateLocalTextBooks())
            assertTrue(assertNotNull(env.repository.manga(old.id)).favorite)
            assertEquals(0, manager.convertedTitles.value)

            manager.setOpenTitles { emptySet() }
            assertEquals(1, manager.migrateLocalTextBooks().converted)
            assertFalse(assertNotNull(env.repository.manga(old.id)).favorite)
        }
    }

    @Test
    fun aPlanTooBigForTheStoreFallsBackToTheSmallestLengthCutThatFits() = runTest {
        withEnv { env ->
            val text = buildString { repeat(MAX_TEXT_SPLIT_CHAPTERS) { append("c").append(it).append("\n\n") } }
            val starts = ArrayList<Int>()
            var offset = 0
            repeat(MAX_TEXT_SPLIT_CHAPTERS) { index ->
                starts += offset
                offset += "c$index\n\n".length
            }
            val tooBig = TextSplitPlan(
                1,
                starts.map { start ->
                    TextSplitChapter(
                        start,
                        "t".repeat(MAX_SPLIT_TITLE_CHARS),
                        TextSplitChapterKind.HEADING,
                        volumeTitle = "v".repeat(MAX_SPLIT_TITLE_CHARS),
                    )
                },
            )
            val manager = env.manager(planner = { _, _, _ -> tooBig })
            val old = env.oldSingle("big", text)

            val result = manager.migrateLocalTextBooks()

            assertEquals(1, result.converted)
            val replacement = env.repository.currentSnapshot.mangas.single { it.favorite }
            assertTrue(replacement.id != old.id)
            val rows = env.chaptersOf(replacement.id)
            assertTrue(rows.size in 2 until 100, "cut by length, not by the 10,000 headings: ${rows.size}")
            assertFalse(assertNotNull(env.repository.manga(old.id)).favorite)
        }
    }

    @Test
    fun theConversionRunsWhileAnImportWaitsForTheUserAndNeitherLosesItsWork() = runBlocking {
        withEnvBlocking { env ->
            val manager = env.manager()
            val old = env.oldSingle("long", book(3))
            val imported = book(2).replace("標題", "另一本")
            val asked = CompletableDeferred<Unit>()
            val answer = CompletableDeferred<Unit>()
            val plan = TextSplitPlan.fromOutline(detectTextOutline(imported), imported)
            val import = async(Dispatchers.Default) {
                manager.importLocalDocuments(
                    listOf(ImportedDocument("other.txt", imported.encodeToByteArray())),
                    chooseTextSplit = {
                        asked.complete(Unit)
                        answer.await()
                        LocalTextSplitChoice(plan.canonicalJson())
                    },
                )
            }
            asked.await()
            // The import does not hold the library lock while the user decides (docs/reports/0013 section 9.K): the conversion goes through meanwhile.
            val migration = async(Dispatchers.Default) { manager.migrateLocalTextBooks() }
            val converted = kotlinx.coroutines.withTimeout(30_000) { migration.await() }
            assertFalse(assertNotNull(env.repository.manga(old.id)).favorite)
            assertFalse(import.isCompleted, "the import still waits for the user")

            answer.complete(Unit)
            val importResults = import.await()

            assertEquals(1, importResults.size)
            assertEquals(1, converted.converted)
            assertEquals(2, env.repository.library().size, "the imported title and the converted one")
            assertFalse(assertNotNull(env.repository.manga(old.id)).favorite)
        }
    }

    /** The title is closed when the pass picks it and open from the [opensAt]th time the pass asks. */
    private suspend fun aTitleOpenedMeanwhileIsLeftAlone(opensAt: Int) {
        withEnv { env ->
            val manager = env.manager()
            val old = env.oldSingle("long", book(3))
            var asks = 0
            manager.setOpenTitles { if (++asks >= opensAt) setOf(old.id) else emptySet() }

            val first = manager.migrateLocalTextBooks()

            assertEquals(LocalTextMigrationResult(deferred = 1), first, "no failure, so no attempt is spent")
            assertTrue(assertNotNull(env.repository.manga(old.id)).favorite)
            assertEquals(1, env.repository.library().size, "the new title was taken back")
            manager.setOpenTitles { emptySet() }
            assertEquals(LocalTextMigrationResult(converted = 1), manager.migrateLocalTextBooks())
            assertFalse(assertNotNull(env.repository.manga(old.id)).favorite)
        }
    }

    @Test
    fun aTitleOpenedWhileTheDetectorRanIsNotConvertedUnderTheReader() = runTest { aTitleOpenedMeanwhileIsLeftAlone(opensAt = 3) }

    @Test
    fun aTitleOpenedJustBeforeTheOldOneLeavesIsNotConvertedUnderTheReader() = runTest { aTitleOpenedMeanwhileIsLeftAlone(opensAt = 4) }

    @Test
    fun theConversionWritesTheLibraryWhereTheShellsStoreActionsRun() = runBlocking {
        withEnvBlocking { env ->
            val manager = env.manager()
            env.oldSingle("long", book(3))
            val release = java.util.concurrent.CountDownLatch(1)
            val holding = CompletableDeferred<Unit>()
            // A store action of the shell that is in the middle of its write.
            val storeAction = launch(manager.libraryWriteDispatcher) {
                holding.complete(Unit)
                release.await()
            }
            holding.await()

            val migration = async(Dispatchers.Default) { manager.migrateLocalTextBooks() }
            delay(500)
            assertFalse(migration.isCompleted, "its library writes queue behind the store action")

            release.countDown()
            storeAction.join()
            assertEquals(1, migration.await().converted)
        }
    }

    @Test
    fun importingTheFileOfAConvertedTitleAgainDoesNotBringTheOldTitleBack() = runTest {
        withEnv { env ->
            val manager = env.manager()
            val text = book(3)
            val old = env.oldSingle("story", text)
            assertEquals(1, manager.migrateLocalTextBooks().converted)
            val replacement = env.repository.currentSnapshot.mangas.single { it.favorite }

            val imported = manager.importLocalDocuments(listOf(txt(text))).single()

            assertFalse(assertNotNull(env.repository.manga(old.id)).favorite, "the single-chapter title stays gone")
            assertEquals(1, env.repository.library().size, "no second copy of the book")
            assertEquals(replacement.id, imported.mangaId)
            assertEquals(4, env.chaptersOf(imported.mangaId).size)
        }
    }

    @Test
    fun importingAFileWithCrlfLineEndingsAfterItsTitleWasConvertedFindsTheConvertedTitle() = runTest {
        withEnv { env ->
            val manager = env.manager()
            // The converted title is made from the canonical text (LF), whose digest is not the file's: the file is CRLF.
            val bytes = book(3).replace("\n", "\r\n").encodeToByteArray()
            val prepared = env.controller.prepare(ImportedDocument("story.txt", bytes))
            assertTrue(prepared.commit())
            val old = repository(env, prepared.content, "story")
            assertEquals(1, manager.migrateLocalTextBooks().converted)
            val replacement = env.repository.currentSnapshot.mangas.single { it.favorite }
            val readChapter = env.chaptersOf(replacement.id).first()
            env.repository.upsertChapter(readChapter.copy(read = true))

            val imported = manager.importLocalDocuments(listOf(ImportedDocument("story.txt", bytes))).single()

            assertEquals(replacement.id, imported.mangaId, "the same book, not a second copy")
            assertEquals(1, env.repository.library().size)
            assertFalse(assertNotNull(env.repository.manga(old.id)).favorite)
            assertEquals(1, env.foundation.publications.all().count { it.units.size == 4 }, "one publication of the chapters")
            assertTrue(env.chaptersOf(replacement.id).single { it.id == readChapter.id }.read, "its reading state is kept")
        }
    }

    @Test
    fun theFileOfAnImportedSplitTitleIsStillFoundByItsOwnIdentity() = runTest {
        withEnv { env ->
            val manager = env.manager()
            val bytes = book(3).replace("\n", "\r\n").encodeToByteArray()
            val first = manager.importLocalDocuments(listOf(ImportedDocument("story.txt", bytes))).single()
            val second = manager.importLocalDocuments(listOf(ImportedDocument("story.txt", bytes))).single()
            assertEquals(first.mangaId, second.mangaId)
            assertEquals(1, env.foundation.publications.all().size)
        }
    }

    private suspend fun repository(env: Env, content: LocalTypedImport, name: String): Manga {
        val manga = env.repository.upsertManga(
            Manga(source = LOCAL_SOURCE_ID, favorite = true, url = typedMangaUrl(content.chapterUrl), title = name, initialized = true),
        )
        env.repository.upsertChapter(Chapter(mangaId = manga.id, url = content.chapterUrl, name = name, chapterNumber = 1.0, sourceOrder = 0))
        return manga
    }

    @Test
    fun aCutTheBooksOwnNavigationMadeIsNotRedoneByANewerDetectorButADetectorsIs() = runTest {
        withEnv { env ->
            val manager = env.manager()
            // Each cut has one chapter fewer than the detector finds now, and was made by an older detector (version 0).
            fun staleCut(text: String, source: TextSplitPlanSource): TextSplitPlan {
                val current = detectedSplitPlan(text, "") {}
                return TextSplitPlan(
                    detectorVersion = 0,
                    chapters = current.chapters.dropLast(1),
                    source = source,
                    plannerVersion = if (source == TextSplitPlanSource.DETECTOR) 0 else 1,
                )
            }
            suspend fun import(text: String, plan: TextSplitPlan) = manager.importLocalDocuments(
                listOf(txt(text)),
                chooseTextSplit = { LocalTextSplitChoice(plan.canonicalJson()) },
            ).single()
            val byDetector = import(book(4), staleCut(book(4), TextSplitPlanSource.DETECTOR))
            val byNavigation = import(book(5), staleCut(book(5), TextSplitPlanSource.NAVIGATION))

            val result = manager.migrateLocalTextBooks()

            assertEquals(1, result.converted)
            assertFalse(assertNotNull(env.repository.manga(byDetector.mangaId)).favorite, "the detector's cut is redone")
            assertTrue(assertNotNull(env.repository.manga(byNavigation.mangaId)).favorite, "the book's own cut is left alone")
            assertEquals(LocalTextMigrationResult(), manager.migrateLocalTextBooks())
        }
    }

    @Test
    fun theRecordOfATitleSurvivesBeingWrittenAndRead() {
        val entry = LocalTextMigrationEntry(LocalTextMigrationEntry.State.NOT_NEEDED, 2, 7)
        assertEquals(entry, LocalTextMigrationEntry.decode(entry.encode()))
        assertEquals(LocalTextMigrationEntry(), LocalTextMigrationEntry.decode(null))
        assertEquals(LocalTextMigrationEntry(), LocalTextMigrationEntry.decode("garbage"))
        // Not needed under another detector is looked at again; given up is not.
        assertFalse(entry.isSettled(8))
        assertTrue(entry.isSettled(7))
        assertTrue(LocalTextMigrationEntry(LocalTextMigrationEntry.State.GAVE_UP).isSettled(99))
        assertFalse(LocalTextMigrationEntry(attempts = 2).isSettled(1))
    }

    private suspend fun withEnv(block: suspend (Env) -> Unit) {
        val database = Files.createTempFile("shinsou-migration", ".sqlite")
        val driver = JdbcSqliteDriver("jdbc:sqlite:${database.toAbsolutePath()}")
        try {
            val foundation = ContentFoundationRuntime(driver, syncModeProvider = { ContentSyncMode.V2_ACTIVE })
            block(Env(foundation, ShinsouRepository(), LocalTypedContentController(foundation, null, { 1_000 }), MemoryStore()))
        } finally {
            driver.close()
            Files.deleteIfExists(database)
        }
    }

    private suspend fun withEnvBlocking(block: suspend (Env) -> Unit) = withEnv(block)
}

private class MigrationNoFiles : dev.shinsou.kmp.files.AppFileSystem {
    override suspend fun write(relativePath: String, bytes: ByteArray) = Unit
    override suspend fun read(relativePath: String): ByteArray? = null
    override suspend fun exists(relativePath: String): Boolean = false
    override suspend fun delete(relativePath: String): Boolean = false
    override suspend fun deleteTree(relativeDirectory: String): Boolean = false
    override suspend fun list(relativeDirectory: String): List<String> = emptyList()
    override fun uri(relativePath: String): String = "memory://$relativePath"
}
