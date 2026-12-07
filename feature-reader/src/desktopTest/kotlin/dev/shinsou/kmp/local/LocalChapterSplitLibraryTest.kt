package dev.shinsou.kmp.local

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.shinsou.kmp.content.ContentFoundationRuntime
import dev.shinsou.kmp.content.acquisition.MAX_SPLIT_TITLE_CHARS
import dev.shinsou.kmp.content.acquisition.MAX_TEXT_SPLIT_CHAPTERS
import dev.shinsou.kmp.content.acquisition.TextSplitChapter
import dev.shinsou.kmp.content.acquisition.TextSplitChapterKind
import dev.shinsou.kmp.content.acquisition.TextSplitPlan
import dev.shinsou.kmp.content.transaction.ContentSyncMode
import dev.shinsou.kmp.contract.ImportedDocument
import dev.shinsou.kmp.contract.LocalTextEncoding
import dev.shinsou.kmp.data.ShinsouRepository
import dev.shinsou.kmp.domain.model.Category
import dev.shinsou.kmp.domain.model.Chapter
import dev.shinsou.kmp.domain.model.ChapterPatch
import dev.shinsou.kmp.domain.model.LOCAL_SOURCE_ID
import dev.shinsou.kmp.domain.model.Manga
import dev.shinsou.kmp.domain.model.encodeTypedLocalPublicationUrl
import dev.shinsou.kmp.files.AppFileSystem
import dev.shinsou.kmp.domain.model.ReaderSettings
import dev.shinsou.kmp.reader.buildReaderChapterNavigation
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/** Stage S2 of docs/architecture/0009: a TXT imported through the manager is a book of many library chapters. */
class LocalChapterSplitLibraryTest {
    private fun book(chapters: Int, bodyLines: Int = 6): String = buildString {
        append("這是一段在第一章之前的說明文字，它沒有標題。\n\n")
        repeat(chapters) { index ->
            append("第").append(index + 1).append("章 標題").append(index + 1).append('\n')
            repeat(bodyLines) { line -> append("內文 ").append(index + 1).append('-').append(line).append("\n\n") }
        }
    }

    private fun txt(name: String, text: String) = ImportedDocument(name, text.encodeToByteArray())

    private val naming = LocalChapterNaming(beginning = { "開頭" }, part = { "第${it}部分" })

    @Test
    fun anImportedChapterTextIsOneTitleWithAChapterPerUnit() = runTest(timeout = CiBudget.testTimeout) {
        withManager(naming) { manager, repository, foundation ->
            val imported = manager.importLocalDocuments(listOf(txt("story.txt", book(4)))).single()

            val publication = foundation.publications.all().single()
            val units = publication.acquisitions.single().units.sortedBy { it.ordinal }
            // The leading text and four chapters.
            assertEquals(5, units.size)
            val manga = assertNotNull(repository.manga(imported.mangaId))
            assertEquals(encodeTypedLocalPublicationUrl(publication.key), manga.url, "the title URL names the publication only")
            assertEquals(1, repository.currentSnapshot.mangas.size)

            val chapters = repository.currentSnapshot.chapters.filter { it.mangaId == manga.id }
            assertEquals(5, chapters.size)
            val inReadingOrder = chapters.sortedBy { it.chapterNumber }
            assertEquals(listOf(1.0, 2.0, 3.0, 4.0, 5.0), inReadingOrder.map { it.chapterNumber })
            // sourceOrder counts from the newest chapter, as every extension title does.
            assertEquals(listOf(4, 3, 2, 1, 0), inReadingOrder.map { it.sourceOrder })
            assertEquals(
                listOf("開頭", "第1章 標題1", "第2章 標題2", "第3章 標題3", "第4章 標題4"),
                inReadingOrder.map { it.name },
            )
            val acquisitionId = publication.acquisitions.single().id
            assertEquals(
                units.map { unit ->
                    "local://typed/v1/${publication.key.value}/$acquisitionId/${unit.key.value}"
                },
                inReadingOrder.map { it.url },
            )
            assertEquals(inReadingOrder.first().id, imported.chapterId, "the result names the first chapter")
            assertEquals(1, repository.library().size)
        }
    }

    @Test
    fun theReaderOpensEachChapterAndWalksFromOneToTheNext() = runTest(timeout = CiBudget.testTimeout) {
        withManager(naming) { manager, repository, _ ->
            val imported = manager.importLocalDocuments(listOf(txt("story.txt", book(3)))).single()
            val manga = assertNotNull(repository.manga(imported.mangaId))
            val chapters = repository.currentSnapshot.chapters.filter { it.mangaId == manga.id }
            val inReadingOrder = chapters.sortedBy { it.chapterNumber }

            inReadingOrder.drop(1).forEachIndexed { index, chapter ->
                val session = assertNotNull(manager.loadReaderChapter(manga.id, chapter.id).typedSession)
                val text = assertNotNull(session.canonicalText)
                assertTrue(text.startsWith("第${index + 1}章"), "chapter ${chapter.name} holds its own text")
                assertFalse("第${index + 2}章" in text, "and not the next one's")
            }

            val first = inReadingOrder.first()
            val second = inReadingOrder[1]
            val last = inReadingOrder.last()
            val fromFirst = buildReaderChapterNavigation(chapters, first.id, manga, ReaderSettings())
            assertEquals(null, fromFirst.previous)
            assertEquals(second.id, fromFirst.next?.id)
            val fromSecond = buildReaderChapterNavigation(chapters, second.id, manga, ReaderSettings())
            assertEquals(first.id, fromSecond.previous?.id)
            assertEquals(inReadingOrder[2].id, fromSecond.next?.id)
            val fromLast = buildReaderChapterNavigation(chapters, last.id, manga, ReaderSettings())
            assertEquals(null, fromLast.next)
            assertEquals(inReadingOrder.map { it.id }, fromLast.storyOrder.map { it.id })
        }
    }

    @Test
    fun reimportingASplitTextIsIdempotentAndKeepsEachChaptersState() = runTest(timeout = CiBudget.testTimeout) {
        withManager(naming) { manager, repository, foundation ->
            val document = txt("story.txt", book(3))
            val imported = manager.importLocalDocuments(listOf(document)).single()
            val before = repository.currentSnapshot.chapters.filter { it.mangaId == imported.mangaId }.sortedBy { it.chapterNumber }
            repository.patchChapter(before[2].id, ChapterPatch(read = true, bookmark = true, lastPageRead = 5))
            repository.patchChapter(before[3].id, ChapterPatch(lastPageRead = 2))

            val again = manager.importLocalDocuments(listOf(txt("story.txt", book(3)))).single()

            assertEquals(imported.mangaId, again.mangaId)
            assertEquals(1, foundation.publications.all().size)
            assertEquals(1, repository.currentSnapshot.mangas.size)
            val after = repository.currentSnapshot.chapters.filter { it.mangaId == imported.mangaId }.sortedBy { it.chapterNumber }
            assertEquals(before.map { it.id }, after.map { it.id }, "the same rows")
            assertEquals(Triple(true, true, 5), Triple(after[2].read, after[2].bookmark, after[2].lastPageRead))
            assertEquals(2, after[3].lastPageRead)
            assertEquals(false, after[1].read)
        }
    }

    @Test
    fun aTextAnEarlierVersionImportedAsOneUnitStaysOneUnitWhenImportedAgain() = runTest(timeout = CiBudget.testTimeout) {
        withManager(naming) { manager, repository, foundation ->
            val text = book(3)
            val old = importAsEarlierVersionDid(foundation, repository, txt("story.txt", text))
            repository.patchChapter(old.chapter.id, ChapterPatch(read = true, lastPageRead = 4))

            val again = manager.importLocalDocuments(listOf(txt("story.txt", text))).single()

            assertEquals(old.manga.id, again.mangaId, "the same title")
            assertEquals(old.chapter.id, again.chapterId)
            assertEquals(1, foundation.publications.all().size, "no split copy next to it")
            assertEquals(1, repository.currentSnapshot.mangas.size)
            val chapters = repository.currentSnapshot.chapters.filter { it.mangaId == old.manga.id }
            assertEquals(1, chapters.size)
            assertEquals(Pair(true, 4), Pair(chapters.single().read, chapters.single().lastPageRead))
            assertEquals(
                encodeTypedLocalPublicationUrl(foundation.publications.all().single().key),
                repository.manga(old.manga.id)?.url,
                "the old URL form is brought to the publication one",
            )
        }
    }

    @Test
    fun aPlanTooBigForTheStoreImportsTheTextAsOneUnitAndSaysSo() = runTest(timeout = CiBudget.testTimeout) {
        withFoundation { foundation ->
            val bigPlanText = buildString { repeat(MAX_TEXT_SPLIT_CHAPTERS) { append("c").append(it).append('\n') } }
            var offset = 0
            val tooBig = TextSplitPlan(
                1,
                (0 until MAX_TEXT_SPLIT_CHAPTERS).map { index ->
                    TextSplitChapter(
                        offset,
                        "t".repeat(MAX_SPLIT_TITLE_CHARS),
                        TextSplitChapterKind.HEADING,
                        volumeTitle = "v".repeat(MAX_SPLIT_TITLE_CHARS),
                    ).also { offset += "c$index\n".length }
                },
            )
            val controller = LocalTypedContentController(
                foundation,
                epubArchiveExtractor = null,
                nowEpochMillis = { 1 },
                defaultSplitPlanner = { _, _, _ -> tooBig },
            )
            val prepared = controller.prepare(txt("big.txt", bigPlanText), splitByDefault = true)
            assertTrue(prepared.commit())

            assertEquals(1, prepared.content.chapters.size)
            val publication = foundation.publications.all().single()
            assertEquals(1, publication.units.size)
            assertEquals(null, publication.acquisitions.single().splitPlanJson)
            assertEquals(0, foundation.blobStore.pendingReceiptCount)
        }
    }

    @Test
    fun startupRepairBringsBackEveryChapterOfASplitTextAndNothingElse() = runTest(timeout = CiBudget.testTimeout) {
        withManager(naming) { manager, repository, _ ->
            val imported = manager.importLocalDocuments(listOf(txt("story.txt", book(4)))).single()
            val chapters = repository.currentSnapshot.chapters.filter { it.mangaId == imported.mangaId }.sortedBy { it.chapterNumber }
            repository.patchChapter(chapters[1].id, ChapterPatch(read = true))
            // A crash between the content commit and the rows: some chapters are gone.
            repository.deleteChapter(chapters[3].id)
            repository.deleteChapter(chapters[4].id)

            val repaired = manager.repairTypedContentLegacyProjection()

            assertEquals(LocalTypedProjectionRepairResult(0, 2, 0), repaired)
            val after = repository.currentSnapshot.chapters.filter { it.mangaId == imported.mangaId }.sortedBy { it.chapterNumber }
            assertEquals(chapters.map { it.url }, after.map { it.url })
            assertEquals(chapters.map { it.name }, after.map { it.name })
            assertEquals(chapters.map { it.sourceOrder }, after.map { it.sourceOrder })
            assertEquals(listOf(chapters[0].id, chapters[1].id, chapters[2].id), after.take(3).map { it.id })
            assertTrue(after[1].read, "a row that was there is not touched")
            assertEquals(LocalTypedProjectionRepairResult(0, 0, 0), manager.repairTypedContentLegacyProjection())

            // The whole title gone: a title and all its chapters come back.
            repository.deleteManga(imported.mangaId)
            val restored = manager.repairTypedContentLegacyProjection()
            assertEquals(LocalTypedProjectionRepairResult(1, 5, 0), restored)
            val newManga = repository.currentSnapshot.mangas.single()
            assertEquals(5, repository.currentSnapshot.chapters.count { it.mangaId == newManga.id })
        }
    }

    @Test
    fun startupRepairRewritesTheOldTitleUrlKeepingItsIdAndEverythingOnIt() = runTest(timeout = CiBudget.testTimeout) {
        withManager(naming) { manager, repository, foundation ->
            val old = importAsEarlierVersionDid(foundation, repository, txt("story.txt", book(3)))
            val shelf = repository.upsertCategory(Category(name = "Shelf"))
            repository.setMangaCategories(old.manga.id, listOf(shelf.id))
            repository.patchChapter(old.chapter.id, ChapterPatch(read = true, bookmark = true, lastPageRead = 9))
            val publicationUrl = encodeTypedLocalPublicationUrl(foundation.publications.all().single().key)

            val repaired = manager.repairTypedContentLegacyProjection()

            assertEquals(LocalTypedProjectionRepairResult(0, 0, 1), repaired)
            val manga = assertNotNull(repository.manga(old.manga.id))
            assertEquals(publicationUrl, manga.url)
            assertTrue(manga.favorite)
            assertEquals(listOf(shelf.id), repository.categoryIdsOfManga(manga.id))
            val chapter = assertNotNull(repository.chapter(old.chapter.id))
            assertEquals(Triple(true, true, 9), Triple(chapter.read, chapter.bookmark, chapter.lastPageRead))
            assertEquals(1, repository.currentSnapshot.mangas.size)
            assertEquals(1, repository.currentSnapshot.chapters.size)
            // The title opens as before.
            assertNotNull(manager.loadReaderChapter(manga.id, chapter.id).typedSession)
            assertEquals(LocalTypedProjectionRepairResult(0, 0, 0), manager.repairTypedContentLegacyProjection())
        }
    }

    @Test
    fun aSplitReadingReplacesAnotherReadingOfTheSameFileAndTheOtherWayAround() = runTest(timeout = CiBudget.testTimeout) {
        withManager(naming) { manager, repository, foundation ->
            val bytes = book(3).toByteArray(charset("Big5"))
            val big5 = manager.importLocalDocuments(
                listOf(ImportedDocument("a.txt", bytes)),
                chooseTextEncoding = { LocalTextEncoding.BIG5 },
                alwaysChooseTextEncoding = true,
            ).single()
            assertEquals(4, repository.currentSnapshot.chapters.count { it.mangaId == big5.mangaId })
            val shelf = repository.upsertCategory(Category(name = "Shelf"))
            repository.setMangaCategories(big5.mangaId, listOf(shelf.id))

            // Read the other way, the split title of the first reading leaves the library for it.
            val gb = manager.importLocalDocuments(
                listOf(ImportedDocument("a.txt", bytes)),
                chooseTextEncoding = { LocalTextEncoding.GB18030 },
                alwaysChooseTextEncoding = true,
            ).single()
            assertTrue(gb.mangaId != big5.mangaId)
            assertFalse(assertNotNull(repository.manga(big5.mangaId)).favorite)
            assertTrue(assertNotNull(repository.manga(gb.mangaId)).favorite)
            assertEquals(listOf(shelf.id), repository.categoryIdsOfManga(gb.mangaId), "the shelf moved to the new reading")
            assertEquals(4, repository.currentSnapshot.chapters.count { it.mangaId == big5.mangaId }, "the old rows stay")

            // And back: the second reading is a split title too, replaced by the first again.
            val back = manager.importLocalDocuments(
                listOf(ImportedDocument("a.txt", bytes)),
                chooseTextEncoding = { LocalTextEncoding.BIG5 },
                alwaysChooseTextEncoding = true,
            ).single()
            assertEquals(big5.mangaId, back.mangaId)
            assertTrue(assertNotNull(repository.manga(big5.mangaId)).favorite)
            assertFalse(assertNotNull(repository.manga(gb.mangaId)).favorite)
            assertEquals(2, foundation.publications.all().size)
        }
    }

    @Test
    fun aSplitTextReplacesAnUnsplitReadingAndTheOtherWayAround() = runTest(timeout = CiBudget.testTimeout) {
        withManager(naming) { manager, repository, foundation ->
            val bytes = book(3).toByteArray(charset("Big5"))
            // An earlier version imported the file, read the wrong way, as one unit.
            val controller = LocalTypedContentController(foundation, null, { 1 })
            val wrong = controller.prepare(
                ImportedDocument("a.txt", bytes),
                textEncoding = LocalTextEncodingRequest(LocalTextEncoding.GB18030),
            )
            assertTrue(wrong.commit())
            val wrongManga = repository.upsertManga(
                Manga(source = LOCAL_SOURCE_ID, url = typedMangaUrl(wrong.content.chapterUrl), title = "a", favorite = true),
            )
            repository.upsertChapter(Chapter(mangaId = wrongManga.id, url = wrong.content.chapterUrl, name = "a"))

            val fixed = manager.importLocalDocuments(
                listOf(ImportedDocument("a.txt", bytes)),
                chooseTextEncoding = { LocalTextEncoding.BIG5 },
                alwaysChooseTextEncoding = true,
            ).single()

            assertEquals(4, repository.currentSnapshot.chapters.count { it.mangaId == fixed.mangaId })
            assertFalse(assertNotNull(repository.manga(wrongManga.id)).favorite, "the unsplit reading leaves the library")
        }
    }

    @Test
    fun theChaptersOfASplitBookAreNamedByTheirKind() {
        fun chapter(kind: TextSplitChapterKind?, title: String, volume: String? = null, part: Int? = null) =
            LocalTypedChapter("local://x", title, volume, 6, kind, part, 1)

        assertEquals("Book", chapter(null, "Book").displayName("Book", naming))
        assertEquals("第三章", chapter(TextSplitChapterKind.HEADING, "第三章").displayName("Book", naming))
        assertEquals("卷一 · 第三章", chapter(TextSplitChapterKind.HEADING, "第三章", "卷一").displayName("Book", naming))
        assertEquals("開頭", chapter(TextSplitChapterKind.LEADING, "1").displayName("Book", naming))
        assertEquals("第4部分", chapter(TextSplitChapterKind.PART, "7", part = 4).displayName("Book", naming))
        assertEquals("Beginning", chapter(TextSplitChapterKind.LEADING, "1").displayName("Book", LocalChapterNaming.English))
        assertEquals("Part 4", chapter(TextSplitChapterKind.PART, "7", part = 4).displayName("Book", LocalChapterNaming.English))
    }

    @Test
    fun aTextOfTwoThousandChaptersIsImportedAndRestoredInReasonableTime() = runTest(timeout = CiBudget.testTimeout) {
        withManager(naming) { manager, repository, _ ->
            val started = System.nanoTime()
            val imported = manager.importLocalDocuments(listOf(txt("long.txt", book(2_000, bodyLines = 2)))).single()
            val importMillis = (System.nanoTime() - started) / 1_000_000
            val chapters = repository.currentSnapshot.chapters.filter { it.mangaId == imported.mangaId }
            assertEquals(2_001, chapters.size)
            assertEquals(2_001, chapters.map { it.sourceOrder }.distinct().size)

            repository.deleteManga(imported.mangaId)
            val repairStarted = System.nanoTime()
            assertEquals(LocalTypedProjectionRepairResult(1, 2_001, 0), manager.repairTypedContentLegacyProjection())
            val repairMillis = (System.nanoTime() - repairStarted) / 1_000_000
            assertTrue(importMillis < CiBudget.millis(60_000), "importing took $importMillis ms")
            assertTrue(repairMillis < CiBudget.millis(10_000), "repairing took $repairMillis ms")
        }
    }

    /** A title as the version before stage S2 wrote it: one unit, and a title URL that ends with the acquisition. */
    private suspend fun importAsEarlierVersionDid(
        foundation: ContentFoundationRuntime,
        repository: ShinsouRepository,
        document: ImportedDocument,
    ): EarlierTitle {
        val prepared = LocalTypedContentController(foundation, null, { 1_000 }).prepare(document)
        assertTrue(prepared.commit())
        val content = prepared.content
        val manga = repository.upsertManga(
            Manga(
                source = LOCAL_SOURCE_ID,
                favorite = true,
                url = legacyTypedMangaUrl(content.chapterUrl),
                title = content.title,
                initialized = true,
            ),
        )
        val chapter = repository.upsertChapter(
            Chapter(mangaId = manga.id, url = content.chapterUrl, name = content.title, chapterNumber = 1.0, sourceOrder = 0),
        )
        return EarlierTitle(manga, chapter)
    }

    private class EarlierTitle(val manga: Manga, val chapter: Chapter)

    private suspend fun withManager(
        naming: LocalChapterNaming,
        block: suspend (LocalContentManager, ShinsouRepository, ContentFoundationRuntime) -> Unit,
    ) = withFoundation { foundation ->
        val repository = ShinsouRepository()
        block(
            LocalContentManager(repository, NoFiles(), contentFoundation = foundation, chapterNaming = naming),
            repository,
            foundation,
        )
    }

    private suspend fun withFoundation(block: suspend (ContentFoundationRuntime) -> Unit) {
        val database = Files.createTempFile("shinsou-split-library", ".sqlite")
        val driver = JdbcSqliteDriver("jdbc:sqlite:${database.toAbsolutePath()}")
        try {
            block(ContentFoundationRuntime(driver, syncModeProvider = { ContentSyncMode.V2_ACTIVE }))
        } finally {
            driver.close()
            Files.deleteIfExists(database)
        }
    }
}

private class NoFiles : AppFileSystem {
    override suspend fun write(relativePath: String, bytes: ByteArray) = Unit
    override suspend fun read(relativePath: String): ByteArray? = null
    override suspend fun exists(relativePath: String): Boolean = false
    override suspend fun delete(relativePath: String): Boolean = false
    override suspend fun deleteTree(relativeDirectory: String): Boolean = false
    override suspend fun list(relativeDirectory: String): List<String> = emptyList()
    override fun uri(relativePath: String): String = "memory://$relativePath"
}
