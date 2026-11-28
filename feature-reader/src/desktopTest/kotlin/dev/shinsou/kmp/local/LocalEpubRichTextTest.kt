package dev.shinsou.kmp.local

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.shinsou.kmp.annotation.ContentAnnotation
import dev.shinsou.kmp.annotation.ContentAnnotationKind
import dev.shinsou.kmp.content.ContentFoundationRuntime
import dev.shinsou.kmp.content.acquisition.DEFAULT_LOCAL_ACQUISITION_NAMESPACE
import dev.shinsou.kmp.content.acquisition.DecodedText
import dev.shinsou.kmp.content.acquisition.EpubAcquisitionRequest
import dev.shinsou.kmp.content.acquisition.EpubAcquisitionService
import dev.shinsou.kmp.content.acquisition.EpubArchiveEntry
import dev.shinsou.kmp.content.acquisition.EpubArchiveExtractor
import dev.shinsou.kmp.content.acquisition.EpubTextAnalysis
import dev.shinsou.kmp.content.acquisition.LocalAcquisitionTarget
import dev.shinsou.kmp.content.acquisition.LocalContentFormat
import dev.shinsou.kmp.content.acquisition.SourceTextEncoding
import dev.shinsou.kmp.content.acquisition.TextSplitChapter
import dev.shinsou.kmp.content.acquisition.TextSplitChapterKind
import dev.shinsou.kmp.content.acquisition.TextSplitPlan
import dev.shinsou.kmp.content.acquisition.TextSplitPlanSource
import dev.shinsou.kmp.content.acquisition.epubRichBaseImportId
import dev.shinsou.kmp.content.acquisition.epubTextBaseImportId
import dev.shinsou.kmp.content.transaction.ContentSyncMode
import dev.shinsou.kmp.contract.ImportedDocument
import dev.shinsou.kmp.contract.LocalBookTextAction
import dev.shinsou.kmp.contract.LocalEpubApproximationKind
import dev.shinsou.kmp.contract.LocalEpubLayoutReason
import dev.shinsou.kmp.contract.LocalEpubReadingClass
import dev.shinsou.kmp.contract.LocalImportResult
import dev.shinsou.kmp.contract.LocalTextSplitChoice
import dev.shinsou.kmp.contract.LocalTextSplitQuestion
import dev.shinsou.kmp.contract.LocalTextSplitSource
import dev.shinsou.kmp.crypto.Sha256
import dev.shinsou.kmp.data.ShinsouRepository
import dev.shinsou.kmp.domain.content.ContentRepresentation
import dev.shinsou.kmp.domain.content.EpubSpineNavigation
import dev.shinsou.kmp.domain.content.RichObjectKind
import dev.shinsou.kmp.domain.content.RichWritingMode
import dev.shinsou.kmp.domain.model.AcquisitionOrigin
import dev.shinsou.kmp.domain.model.ChapterPatch
import dev.shinsou.kmp.domain.model.Manga
import dev.shinsou.kmp.domain.model.PublicationKey
import dev.shinsou.kmp.domain.model.ReadingLocator
import dev.shinsou.kmp.domain.model.ReadingRange
import dev.shinsou.kmp.domain.model.Rfc9562UuidV5
import dev.shinsou.kmp.domain.model.TextQuote
import dev.shinsou.kmp.files.AppFileSystem
import dev.shinsou.kmp.files.KeyValueStore
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import kotlinx.coroutines.test.runTest

/**
 * Docs/architecture/0010 stages R6 and R7: an EPUB imports as a rich text book (the three shapes of the question, the
 * identity of the file, no duplicate), an EPUB the library holds converts to one with its reading state carried over, the
 * plain text of an earlier version upgrades exactly, and a rich text goes back to the EPUB.
 *
 * The same scenarios run twice (docs/architecture/0011 stage S7 and S5b): with the book held whole, and with every book treated as
 * larger than an EPUB was before stage S6, so that it is read a document at a time into files, published a chapter at a time and
 * converted, upgraded and taken back from those files. What is the same is asserted the same; what a large book does by its own rules
 * (its identity carries its plan, however many chapters) is asserted by [large].
 */
@OptIn(ExperimentalUuidApi::class)
abstract class EpubRichTextScenarios(private val large: Boolean) {
    /** A book of plain text: headings and paragraphs, no pictures; four spine documents, one chapter each. */
    private fun plainBook(documents: Int = 4) = SyntheticEpub(
        documents = documents,
        imageEvery = 0,
        navLabels = (0 until documents).associateWith { "第${it + 1}章" },
        body = { index ->
            "<h2>第${index + 1}章 標題${index + 1}</h2><p>Document $index</p>" +
                (0 until 30).joinToString("") { line -> "<p>內文 $index-$line ${"字".repeat(30)}</p>" }
        },
    )

    /** The same book with a picture in every document, a table, ruby and a picture inside a line of text. */
    private fun illustratedBook(documents: Int = 4) = SyntheticEpub(
        documents = documents,
        imageEvery = 1,
        navLabels = (0 until documents).associateWith { "第${it + 1}章" },
        body = { index ->
            "<h2>第${index + 1}章 標題${index + 1}</h2><p>Document $index</p>" +
                "<table><tr><td>甲</td><td>乙</td></tr></table><p><ruby>漢<rt>かん</rt></ruby>字</p>" +
                "<p>前半<img src=\"../Images/img_$index.png\" height=\"16\"/>後半</p>" +
                (0 until 30).joinToString("") { line -> "<p>內文 $index-$line ${"字".repeat(30)}</p>" }
        },
    )

    /**
     * A book of plain text with converter leftovers: a stray tag (`<Song up="">`) starts a line and another stands inside
     * one. The plain text drops them and the rich text writes them out as `<Song up>` and `<Mid x>`: characters only inserted.
     */
    private fun strayBook(documents: Int = 4) = SyntheticEpub(
        documents = documents,
        imageEvery = 0,
        navLabels = (0 until documents).associateWith { "第${it + 1}章" },
        body = { index ->
            "<h2>第${index + 1}章 標題${index + 1}</h2><p>Document $index</p>" +
                (0 until 30).joinToString("") { line ->
                    when (line) {
                        5 -> "<p><Song up=\"\">內文 $index-$line ${"字".repeat(30)}</Song></p>"
                        7 -> "<p>內文 $index-$line <Mid x=\"\">中間</Mid> ${"字".repeat(30)}</p>"
                        else -> "<p>內文 $index-$line ${"字".repeat(30)}</p>"
                    }
                }
        },
    )

    private fun fixedLayoutBook() = SyntheticEpub(documents = 4, imageEvery = 0, fixedLayout = true, body = { "<p>${"字".repeat(200)}</p>" })

    private fun comicBook() = SyntheticEpub(documents = 6, imageEvery = 1, navLabels = emptyMap(), body = { "" })

    private fun verticalBook() = SyntheticEpub(
        documents = 3,
        imageEvery = 0,
        language = "ja",
        pageProgression = "rtl",
        navLabels = (0 until 3).associateWith { "第${it + 1}章" },
        body = { index -> "<h2>第${index + 1}章</h2>" + (0 until 20).joinToString("") { "<p>日本語の本文です。${"字".repeat(40)}</p>" } },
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

    private class Env(val foundation: ContentFoundationRuntime, val repository: ShinsouRepository, val large: Boolean) {
        val books = HashMap<String, List<EpubArchiveEntry>>()
        /** How many times an archive was opened to be prepared (every entry hashed). */
        var extractions = 0
        val extractor = EpubArchiveExtractor { bytes, _ ->
            extractions++
            books.getValue(bytes.decodeToString().removePrefix("epub:"))
        }
        val controller = LocalTypedContentController(foundation, extractor, { 1_000 }, legacyEpubBytes = if (large) 1L else dev.shinsou.kmp.content.acquisition.LEGACY_EPUB_BODY_BYTES)
        val store = MemoryStore()

        fun add(name: String, book: SyntheticEpub): ImportedDocument {
            books[name] = book.entries()
            return ImportedDocument("$name.epub", "epub:$name".encodeToByteArray())
        }

        fun digestOf(name: String) = Sha256.hex("epub:$name".encodeToByteArray())

        fun manager() = LocalContentManager(
            repository,
            RichNoFiles(),
            contentFoundation = foundation,
            epubArchiveExtractor = extractor,
            chapterNaming = LocalChapterNaming(beginning = { "開頭" }, part = { "第${it}部分" }),
            migrationStore = store,
            legacyEpubBytes = if (large) 1L else dev.shinsou.kmp.content.acquisition.LEGACY_EPUB_BODY_BYTES,
        )

        fun chaptersOf(mangaId: Long) = repository.currentSnapshot.chapters.filter { it.mangaId == mangaId }.sortedBy { it.chapterNumber }

        fun origins() = foundation.publications.all().associate { it.key to it.acquisitions.single().origin }
    }

    private val acceptDefault: suspend (LocalTextSplitQuestion) -> LocalTextSplitChoice? =
        { question -> TextSplitEditor(question).view().plan().toLocalTextSplitChoice() }

    private val keepLayout: suspend (LocalTextSplitQuestion) -> LocalTextSplitChoice? =
        { _ -> LocalTextSplitChoice(planJson = "", keepEpubLayout = true) }

    private val upgrade: suspend (LocalTextSplitQuestion) -> LocalTextSplitChoice? =
        { _ -> LocalTextSplitChoice(planJson = "", upgradeToRichText = true) }

    private fun keyOf(importId: String) = PublicationKey(
        Rfc9562UuidV5.derive(DEFAULT_LOCAL_ACQUISITION_NAMESPACE, "shinsou-local-publication-v1:$importId"),
    )

    private fun keyOfFirstChapter(env: Env, mangaId: Long): PublicationKey =
        TypedLocalChapterReference.parse(env.chaptersOf(mangaId).first().url)!!.publicationKey

    // ---- R6: the import ----

    @Test
    fun anEpubOfPlainTextIsAskedAsTextAndImportsAsARichBookUnderTheIdentityOfItsFile() = runTest {
        withEnv { env ->
            val questions = mutableListOf<LocalTextSplitQuestion>()
            val imported = env.manager().importLocalDocuments(
                listOf(env.add("novel", plainBook())),
                chooseTextSplit = { question ->
                    questions += question
                    acceptDefault(question)
                },
            ).single()

            val question = questions.single()
            assertEquals(LocalEpubReadingClass.TEXT, question.readingClass)
            assertTrue(question.offersEpubLayout)
            assertTrue(question.approximations.isEmpty())
            assertFalse(question.verticalWriting)
            assertEquals(4, question.detected.size)
            assertEquals(listOf("第1章", "第2章", "第3章", "第4章"), env.chaptersOf(imported.mangaId).map { it.name })
            // A text book with layouts, whose identity is the rich one of the file's bytes with its plan.
            val publication = env.foundation.publications.all().single()
            assertEquals(AcquisitionOrigin.LocalText, publication.acquisitions.single().origin)
            val plan = TextSplitPlan.fromCanonicalJson(assertNotNull(publication.acquisitions.single().splitPlanJson))
            assertEquals(keyOf(plan.splitImportId(epubRichBaseImportId(env.digestOf("novel")))), publication.key)
            // A book read in parts is cut by the large-text rules, which its plan records; one held whole is cut as it always was.
            assertEquals(large, dev.shinsou.kmp.content.acquisition.isLargeTextPlanVersion(plan.detectorVersion))
            assertEquals("Synthetic Book", publication.title)
            val session = assertNotNull(env.controller.load(env.chaptersOf(imported.mangaId).first().url))
            assertNotNull(session.richLayout, "the chapter has its layout")
            assertFalse(imported.layoutDegraded)
        }
    }

    @Test
    fun aLargeBookIsPreparedOnceForItsQuestionItsPicturesAndItsPublication() = runTest {
        withEnv { env ->
            env.manager().importLocalDocuments(listOf(env.add("pictures", illustratedBook())), chooseTextSplit = acceptDefault).single()
            // A book held whole is read again for its pictures; one read in parts keeps what the probe made of it.
            assertEquals(if (large) 1 else 2, env.extractions)
        }
    }

    @Test
    fun aBookTheUserKeepsAsAnEpubIsNotPreparedAgain() = runTest {
        withEnv { env ->
            env.manager().importLocalDocuments(listOf(env.add("pictures", illustratedBook())), chooseTextSplit = keepLayout).single()
            // What the question prepared (every entry hashed, the package graph built) is what the import goes on from, whatever the size
            // (docs/architecture/0012: a book of thousands of chapters had that graph twice in memory otherwise).
            assertEquals(1, env.extractions)
        }
    }

    @Test
    fun anEpubWithPicturesTablesAndRubyIsAskedAsRichWithWhatItShowsApproximately() = runTest {
        withEnv { env ->
            val questions = mutableListOf<LocalTextSplitQuestion>()
            val imported = env.manager().importLocalDocuments(
                listOf(env.add("pictures", illustratedBook())),
                chooseTextSplit = { question ->
                    questions += question
                    acceptDefault(question)
                },
            ).single()

            val question = questions.single()
            assertEquals(LocalEpubReadingClass.RICH, question.readingClass)
            assertTrue(question.offersEpubLayout)
            assertEquals(4, question.approximations.single { it.kind == LocalEpubApproximationKind.TABLE_GRID }.count)
            // The pictures are in the book: each chapter lists its own, and its layout puts them on object characters.
            val rows = env.chaptersOf(imported.mangaId)
            assertEquals(4, rows.size)
            val chapter = TypedLocalChapterReference.parse(rows[1].url)!!
            val manifest = assertNotNull(env.foundation.publications.findUnit(chapter.unitKey)!!.unit.latestManifest)
            val representation = manifest.representations.single() as ContentRepresentation.PlainText
            assertTrue(assertNotNull(representation.rich).images.isNotEmpty())
            val layout = assertNotNull(env.controller.load(rows[1].url)!!.richLayout)
            assertTrue(layout.objects.any { it.kind == RichObjectKind.IMAGE })
        }
    }

    @Test
    fun aBookThatNeedsItsLayoutIsToldWhyAndImportsAsAnEpubOnlyWhenAsked() = runTest {
        withEnv { env ->
            val questions = mutableListOf<LocalTextSplitQuestion>()
            val manager = env.manager()
            val fixed = manager.importLocalDocuments(
                listOf(env.add("fixed", fixedLayoutBook())),
                chooseTextSplit = { question ->
                    questions += question
                    keepLayout(question)
                },
            ).single()
            val comic = manager.importLocalDocuments(
                listOf(env.add("comic", comicBook())),
                chooseTextSplit = { question ->
                    questions += question
                    keepLayout(question)
                },
            ).single()

            assertEquals(listOf(LocalEpubLayoutReason.FIXED_LAYOUT, LocalEpubLayoutReason.IMAGE_DOMINANT), questions.map { it.layoutReason })
            questions.forEach { question ->
                assertEquals(LocalEpubReadingClass.LAYOUT_REQUIRED, question.readingClass)
                assertTrue(question.detected.isEmpty(), "no chapters to cut: only the EPUB is offered")
            }
            assertTrue(env.origins().values.all { it == AcquisitionOrigin.LocalEpub })
            assertEquals(2, env.repository.library().size)
            // Told once: the title the library holds is kept without asking again.
            manager.importLocalDocuments(listOf(env.add("fixed", fixedLayoutBook())), chooseTextSplit = { error("asked again") })
            assertEquals(2, env.foundation.publications.all().size)
            assertNotEquals(fixed.mangaId, comic.mangaId)
        }
    }

    @Test
    fun cancellingTheNoticeOfABookThatNeedsItsLayoutImportsNothing() = runTest {
        withEnv { env ->
            val imported = env.manager().importLocalDocuments(listOf(env.add("fixed", fixedLayoutBook())), chooseTextSplit = { null })
            assertTrue(imported.isEmpty())
            assertTrue(env.foundation.publications.all().isEmpty())
        }
    }

    @Test
    fun anImportNobodyIsAskedAboutStaysAnEpub() = runTest {
        withEnv { env ->
            env.manager().importLocalDocuments(listOf(env.add("quiet", plainBook(documents = 5)), env.add("pictures", illustratedBook())))
            assertTrue(env.origins().values.all { it == AcquisitionOrigin.LocalEpub })
            assertEquals(2, env.foundation.publications.all().size)
        }
    }

    @Test
    fun keepingTheEpubLayoutImportsAnEpub() = runTest {
        withEnv { env ->
            val kept = env.manager().importLocalDocuments(listOf(env.add("novel", plainBook())), chooseTextSplit = keepLayout).single()
            assertEquals(AcquisitionOrigin.LocalEpub, env.foundation.publications.all().single().acquisitions.single().origin)
            assertEquals(4, env.chaptersOf(kept.mangaId).size, "cut by its navigation, as an EPUB is")
        }
    }

    @Test
    fun importingTheSameEpubAgainFindsTheBookEvenCutAnotherWayAndAsksNothing() = runTest {
        withEnv { env ->
            val manager = env.manager()
            val first = manager.importLocalDocuments(listOf(env.add("novel", illustratedBook())), chooseTextSplit = acceptDefault).single()
            val rows = env.chaptersOf(first.mangaId)
            env.repository.patchChapter(rows[1].id, ChapterPatch(read = true, bookmark = true))

            val again = manager.importLocalDocuments(listOf(env.add("novel", illustratedBook())), chooseTextSplit = { error("asked again") }).single()

            assertEquals(first.mangaId, again.mangaId)
            assertEquals(rows.map { it.id }, env.chaptersOf(again.mangaId).map { it.id })
            assertTrue(env.chaptersOf(again.mangaId)[1].read && env.chaptersOf(again.mangaId)[1].bookmark)
            assertEquals(1, env.foundation.publications.all().size)
            assertEquals(1, env.repository.library().size)
        }
    }

    @Test
    fun thePreviewOffersTheOtherSourcesAndTheBookIsCutByTheOneTheUserChose() = runTest {
        withEnv { env ->
            var sources: List<LocalTextSplitSource> = emptyList()
            val imported = env.manager().importLocalDocuments(
                listOf(env.add("novel", illustratedBook())),
                chooseTextSplit = { question ->
                    sources = listOf(question.source) + question.alternatives.map { it.source }
                    val editor = TextSplitEditor(question)
                    editor.view(TextSplitEdits().withMode(TextSplitMode.FromSource(LocalTextSplitSource.DETECTOR))).plan().toLocalTextSplitChoice()
                },
            ).single()

            assertEquals(LocalTextSplitSource.NAVIGATION, sources.first())
            assertTrue(LocalTextSplitSource.DETECTOR in sources)
            val publication = assertNotNull(env.foundation.publications.find(keyOfFirstChapter(env, imported.mangaId)))
            val stored = TextSplitPlan.fromCanonicalJson(assertNotNull(publication.acquisitions.single().splitPlanJson))
            assertEquals(TextSplitPlanSource.DETECTOR, stored.source)
        }
    }

    @Test
    fun aVerticalBookIsToldItIsShownVerticallyAndKeepsItsDirection() = runTest {
        withEnv { env ->
            val questions = mutableListOf<LocalTextSplitQuestion>()
            val imported = env.manager().importLocalDocuments(
                listOf(env.add("tate", verticalBook())),
                chooseTextSplit = { question ->
                    questions += question
                    acceptDefault(question)
                },
            ).single()

            assertTrue(questions.single().verticalWriting)
            assertNotEquals(LocalEpubReadingClass.LAYOUT_REQUIRED, questions.single().readingClass)
            val chapter = TypedLocalChapterReference.parse(env.chaptersOf(imported.mangaId).first().url)!!
            val representation = env.foundation.publications.findUnit(chapter.unitKey)!!.unit.latestManifest!!.representations.single() as ContentRepresentation.PlainText
            assertEquals(RichWritingMode.VERTICAL_RL, assertNotNull(representation.rich).writingMode)
            assertEquals(RichWritingMode.VERTICAL_RL, assertNotNull(env.controller.load(env.chaptersOf(imported.mangaId).first().url)!!.richLayout).writingMode)
        }
    }

    @Test
    fun aChapterWhoseLayoutDoesNotFitTheStoreIsReportedInTheImportResult() = runTest {
        withEnv { env ->
            // More styled runs in one chapter than a chapter's layout holds: it keeps its blocks and loses its styles.
            val crowded = SyntheticEpub(
                documents = 2,
                imageEvery = 0,
                navLabels = mapOf(0 to "一", 1 to "二"),
                body = { index ->
                    if (index == 0) "<h2>一</h2><p>${"<b>字</b>".repeat(210_000)}</p>" else "<h2>二</h2><p>${"字".repeat(500)}</p>"
                },
            )
            val imported = env.manager().importLocalDocuments(listOf(env.add("crowded", crowded)), chooseTextSplit = acceptDefault).single()

            assertTrue(imported.layoutDegraded)
            assertEquals(1, imported.layoutDegradedChapters)
            assertEquals(0, imported.layoutlessChapters)
            val layout = assertNotNull(env.controller.load(env.chaptersOf(imported.mangaId).first().url)!!.richLayout)
            assertTrue(layout.spans.isEmpty() && layout.blocks.isNotEmpty())
        }
    }

    // ---- R7: books the library holds ----

    private fun epubAnnotation(navigation: EpubSpineNavigation, quote: String, progression: Double = 0.0): ContentAnnotation = ContentAnnotation(
        schemaVersion = ContentAnnotation.CURRENT_SCHEMA_VERSION,
        annotationId = Uuid.random().toString(),
        kind = ContentAnnotationKind.NOTE,
        range = ReadingRange(
            start = navigation.locator(0, "epubcfi(/6/2!/4/2/1:0)", progression = progression),
            end = navigation.locator(0, "epubcfi(/6/2!/4/2/1:5)", progression = progression),
            quote = TextQuote(quote),
        ),
        body = "note on $quote",
        createdAtEpochMillis = 10,
        updatedAtEpochMillis = 10,
    )

    /** A library with the EPUB imported as an EPUB (its layout kept) and some reading state on it. */
    private suspend fun importedEpubWithState(env: Env, book: SyntheticEpub = illustratedBook()): Triple<Long, ContentAnnotation, ContentAnnotation> {
        val imported = env.manager().importLocalDocuments(listOf(env.add("novel", book)), chooseTextSplit = keepLayout).single()
        val rows = env.chaptersOf(imported.mangaId)
        env.repository.patchChapter(rows[0].id, ChapterPatch(read = true))
        val session = assertNotNull(env.controller.load(rows[2].url))
        val navigation = session.content.navigation as EpubSpineNavigation
        val reading = navigation.locator(0, "epubcfi(/6/2!/4/2/1:5)", progression = 0.5)
        env.repository.markChapterProgress(rows[2].id, 2, false, readAt = 900, timeRead = 77, lastLocator = reading, lastPageCount = 6)
        env.repository.patchChapter(rows[2].id, ChapterPatch(bookmark = true))
        val secondNavigation = assertNotNull(env.controller.load(rows[1].url)).content.navigation as EpubSpineNavigation
        // The note's text is "前半後半" in the EPUB; the rich text has a picture between the two.
        val found = epubAnnotation(secondNavigation, "前半後半")
        val lost = epubAnnotation(secondNavigation, "not in the book")
        env.foundation.annotations.put(found)
        env.foundation.annotations.put(lost)
        return Triple(imported.mangaId, found, lost)
    }

    @Test
    fun anEpubTitleIsConvertedToRichTextWithItsStateCarriedOverAndNoPictureCopied() = runTest {
        withEnv { env ->
            val (oldId, found, lost) = importedEpubWithState(env)
            val manager = env.manager()

            assertEquals(LocalBookTextAction.READ_AS_RICH_TEXT, manager.localBookTextAction(oldId))
            assertTrue(manager.canConvertLocalEpubToText(oldId))
            val question = assertNotNull(manager.localEpubTextSplitQuestion(oldId))
            assertFalse(question.offersEpubLayout, "the menu only converts")
            assertEquals(LocalEpubReadingClass.RICH, question.readingClass)
            assertEquals(4, question.detected.size)
            val blobsBefore = env.foundation.blobStore.count

            val result = assertNotNull(manager.convertLocalEpubToText(oldId, acceptDefault(question)!!))

            assertTrue(result.changed)
            assertEquals(4, result.chapterCount)
            // Four texts and four layouts are new; the pictures are the EPUB's own blobs.
            assertEquals(blobsBefore + 8, env.foundation.blobStore.count)
            assertFalse(assertNotNull(env.repository.manga(oldId)).favorite)
            val rows = env.chaptersOf(result.mangaId)
            assertEquals(listOf("第1章", "第2章", "第3章", "第4章"), rows.map { it.name })
            assertEquals(1, env.repository.library().size)
            assertEquals(listOf(true, false, false, false), rows.map { it.read })
            assertEquals(listOf(false, false, true, false), rows.map { it.bookmark })
            assertEquals(1, result.progressMapped)
            val history = assertNotNull(env.repository.currentSnapshot.histories.singleOrNull { it.chapterId == rows[2].id })
            val moved = history.lastLocator as ReadingLocator.Text
            val text = assertNotNull(manager.loadReaderChapter(result.mangaId, rows[2].id).typedSession).canonicalText!!
            assertTrue(moved.offset in 1 until text.length, "half way into the chapter: ${moved.offset} of ${text.length}")
            assertEquals(77, history.timeRead)
            // The note whose text is in the book moves, though a picture stands inside it; the other stays on the EPUB, untouched.
            assertEquals(1, result.annotationsMapped)
            assertEquals(1, result.annotationsUnmapped)
            val movedNote = assertNotNull(env.foundation.annotations.find(found.annotationId))
            assertNotEquals(found.scope, movedNote.scope)
            assertTrue(movedNote.range.start is ReadingLocator.Text)
            assertEquals("前半￼後半", movedNote.range.quote!!.exact)
            assertEquals(lost.scope, assertNotNull(env.foundation.annotations.find(lost.annotationId)).scope)
            // The EPUB stays in the content store; the rich text is another publication; nothing converts twice.
            assertEquals(2, env.foundation.publications.all().size)
            assertEquals(setOf(AcquisitionOrigin.LocalEpub, AcquisitionOrigin.LocalText), env.origins().values.toSet())
            assertFalse(manager.canConvertLocalEpubToText(result.mangaId))
            assertNull(manager.convertLocalEpubToText(result.mangaId, acceptDefault(question)!!))
        }
    }

    @Test
    fun onlyAnEpubThatCanBeReadAsTextHasTheAction() = runTest {
        withEnv { env ->
            val manager = env.manager()
            val fixed = manager.importLocalDocuments(listOf(env.add("fixed", fixedLayoutBook())), chooseTextSplit = keepLayout).single()
            val text = manager.importLocalDocuments(
                listOf(ImportedDocument("story.txt", "第1章 甲\n${"內文\n\n".repeat(80)}第2章 乙\n${"內文\n\n".repeat(80)}".encodeToByteArray())),
            ).single()
            val pictures = manager.importLocalDocuments(listOf(env.add("pictures", illustratedBook())), chooseTextSplit = keepLayout).single()

            assertNull(manager.localBookTextAction(fixed.mangaId))
            assertNull(manager.localBookTextAction(text.mangaId))
            assertEquals(LocalBookTextAction.READ_AS_RICH_TEXT, manager.localBookTextAction(pictures.mangaId))
            assertNull(manager.localEpubTextSplitQuestion(fixed.mangaId))
            val oneChapter = TextSplitPlan(0, listOf(TextSplitChapter(0, "", TextSplitChapterKind.LEADING)))
            assertNull(manager.convertLocalEpubToText(text.mangaId, LocalTextSplitChoice(oneChapter.canonicalJson())))
        }
    }

    @Test
    fun importingTheRichTextOfAnEpubTheLibraryHoldsConvertsThatTitleInsteadOfAddingOne() = runTest {
        withEnv { env ->
            val (oldId, found, _) = importedEpubWithState(env)

            val again = env.manager().importLocalDocuments(listOf(env.add("novel", illustratedBook())), chooseTextSplit = acceptDefault).single()

            assertNotEquals(oldId, again.mangaId)
            assertFalse(assertNotNull(env.repository.manga(oldId)).favorite)
            assertEquals(1, env.repository.library().size, "one title in the library: the rich text")
            assertEquals(2, env.foundation.publications.all().size)
            val rows = env.chaptersOf(again.mangaId)
            assertEquals(listOf(true, false, false, false), rows.map { it.read })
            assertEquals(listOf(false, false, true, false), rows.map { it.bookmark })
            assertTrue(assertNotNull(env.foundation.annotations.find(found.annotationId)).range.start is ReadingLocator.Text)
            // Asking again changes nothing.
            val third = env.manager().importLocalDocuments(listOf(env.add("novel", illustratedBook())), chooseTextSplit = acceptDefault).single()
            assertEquals(again.mangaId, third.mangaId)
            assertEquals(2, env.foundation.publications.all().size)
        }
    }

    @Test
    fun keepingTheLayoutOfAnEpubTheLibraryHoldsChangesNothing() = runTest {
        withEnv { env ->
            val (oldId, _, _) = importedEpubWithState(env)

            val again = env.manager().importLocalDocuments(listOf(env.add("novel", illustratedBook())), chooseTextSplit = keepLayout).single()

            assertEquals(oldId, again.mangaId)
            assertEquals(1, env.foundation.publications.all().size)
            assertTrue(assertNotNull(env.repository.manga(oldId)).favorite)
        }
    }

    @Test
    fun aConversionThatFailsBeforeTheEpubLeavesKeepsTheEpubAndItsNotesAndRunsAgain() = runTest {
        withEnv { env ->
            val (oldId, found, _) = importedEpubWithState(env)
            val manager = env.manager()
            val question = assertNotNull(manager.localEpubTextSplitQuestion(oldId))
            var writes = 0
            // The first write commits the rich text; the second would take the EPUB out of the library.
            val failing: suspend (suspend () -> Unit) -> Unit = { write ->
                if (++writes == 2) error("the library write failed")
                write()
            }

            assertFailsWith<IllegalStateException> { manager.convertLocalEpubToText(oldId, acceptDefault(question)!!, failing) }

            assertTrue(assertNotNull(env.repository.manga(oldId)).favorite)
            assertEquals(1, env.repository.library().size)
            assertEquals(found.scope, assertNotNull(env.foundation.annotations.find(found.annotationId)).scope, "the note is still the EPUB's")
            val result = assertNotNull(manager.convertLocalEpubToText(oldId, acceptDefault(question)!!))
            assertEquals(1, result.annotationsMapped)
            assertEquals(1, env.repository.library().size)
        }
    }

    /** docs/reports/0013 section 9.M, 1: the notes a conversion moved belong to the import it ran in: when a later book of it is cancelled, they go back to the EPUB. */
    @Test
    fun theNotesOfABookConvertedEarlierInAnImportGoBackToItsEpubWhenALaterBookIsCancelled() = runTest {
        withEnv { env ->
            val (oldId, found, _) = importedEpubWithState(env)
            val text = ImportedDocument("z.txt", LocalZipBooksImportTest.novel(3).encodeToByteArray())

            val imported = env.manager().importLocalDocuments(
                listOf(env.add("novel", illustratedBook()), text),
                chooseTextSplit = { question -> if (question.documentName == "z.txt") null else acceptDefault(question) },
            )

            assertEquals(emptyList(), imported, "the cancelled import reports nothing")
            assertTrue(assertNotNull(env.repository.manga(oldId)).favorite)
            assertEquals(listOf(oldId), env.repository.library().map { it.manga.id }, "the converted title was taken back")
            val note = assertNotNull(env.foundation.annotations.find(found.annotationId))
            assertEquals(found.scope, note.scope, "the note is the EPUB's again")
            assertEquals(found.range, note.range)
        }
    }

    /** 4: a failed conversion whose own rollback write fails once is not forgotten: the import that ends after it still takes the title back. */
    @Test
    fun aConversionWhoseRollbackWriteFailedOnceIsTakenBackByTheImportThatEndsAfterIt() = runTest {
        withEnv { env ->
            val (oldId, found, _) = importedEpubWithState(env)
            var writes = 0
            // 1: the rich text is written; 2: the EPUB would leave (fails); 3: the conversion takes the rich text back (fails too); 4: the import does.
            val failing: suspend (suspend () -> Unit) -> Unit = { write ->
                if (++writes == 2 || writes == 3) error("the library write failed")
                write()
            }

            assertFailsWith<IllegalStateException> {
                env.manager().importLocalDocuments(listOf(env.add("novel", illustratedBook())), writeLibrary = failing, chooseTextSplit = acceptDefault)
            }

            assertEquals(listOf(oldId), env.repository.library().map { it.manga.id }, "no rich text title is left beside the EPUB")
            assertEquals(found.scope, assertNotNull(env.foundation.annotations.find(found.annotationId)).scope)
        }
    }

    /** 4: what the user changed on the new title after the mapping wrote it is not taken back with the failed conversion: the rollback only takes a row exactly as the mapping left it. */
    @Test
    fun aRowTheUserEditedWhileAConversionFailedIsNotTakenBackWithIt() = runTest {
        withEnv { env ->
            val (oldId, _, _) = importedEpubWithState(env)
            var writes = 0
            val failing: suspend (suspend () -> Unit) -> Unit = { write ->
                if (++writes == 2) {
                    val converted = env.repository.library().map { it.manga.id }.first { it != oldId }
                    env.repository.updateManga(converted) { it.copy(notes = "mine") }
                    error("the library write failed")
                }
                write()
            }

            assertFailsWith<IllegalStateException> {
                env.manager().importLocalDocuments(listOf(env.add("novel", illustratedBook())), writeLibrary = failing, chooseTextSplit = acceptDefault)
            }

            val kept = env.repository.library().map { it.manga }.single { it.id != oldId }
            assertEquals("mine", kept.notes)
            assertTrue(kept.favorite, "the user's edit is kept, with the title it is on")
        }
    }

    // ---- R7: the plain text of an earlier version, and the way back ----

    /** The plain text an earlier version made of the book (no new import makes one), cut by [plan], put in the library. */
    private suspend fun plainTextOf(env: Env, manager: LocalContentManager, name: String, plan: TextSplitPlan?): LocalImportResult {
        val service = EpubAcquisitionService(env.foundation.blobStore, env.extractor)
        val target = LocalAcquisitionTarget(keyOf("probe"), "Synthetic Book", "probe", "Synthetic Book", 0, 1_000)
        val prepared = service.prepare(EpubAcquisitionRequest(target, "epub:$name".encodeToByteArray()))
        val text = assertIs<EpubTextAnalysis.PlainText>(service.analyzePlainText(prepared)).text
        val base = epubTextBaseImportId(env.digestOf(name))
        val input = LocalTypedContentController.StagingInput(
            document = null,
            format = LocalContentFormat.PLAIN_TEXT,
            digest = "",
            textBytes = ByteArray(0),
            resolvedText = ResolvedText(base, DecodedText(text, SourceTextEncoding.UTF_8, hadByteOrderMark = false), emptyList()),
            fileImportId = base,
            syncContentBodies = false,
            cancellationCheckpoint = {},
            titleOverride = "Synthetic Book",
        )
        val change = manager.importIntoLibrary(LibraryWrites({ it() }, mutableListOf())) { env.controller.stage(input, plan) }
        return checkNotNull(change.result)
    }

    private fun mergedPlan(env: Env, name: String): TextSplitPlan {
        // The user's cut: the first two chapters are one, and the last two are one.
        val text = (EpubAcquisitionService(env.foundation.blobStore, env.extractor)).let { service ->
            val target = LocalAcquisitionTarget(keyOf("probe"), "Synthetic Book", "probe", "Synthetic Book", 0, 1_000)
            val prepared = service.prepare(EpubAcquisitionRequest(target, "epub:$name".encodeToByteArray()))
            assertIs<EpubTextAnalysis.PlainText>(service.analyzePlainText(prepared)).text
        }
        val starts = listOf(0, text.indexOf("第3章 標題3"))
        return TextSplitPlan(
            detectorVersion = 1,
            chapters = listOf(
                TextSplitChapter(starts[0], "第一部", TextSplitChapterKind.HEADING),
                TextSplitChapter(starts[1], "第二部", TextSplitChapterKind.HEADING),
            ),
            userAdjusted = true,
        )
    }

    /** The chapter text the rows of a title hold, joined. */
    private fun textOf(env: Env, mangaId: Long): String = env.chaptersOf(mangaId).joinToString("") { row ->
        env.controller.load(row.url)!!.canonicalText!!
    }

    @Test
    fun thePlainTextOfAnEarlierVersionIsUpgradedExactlyKeepingTheUsersCut() = runTest {
        withEnv { env ->
            val manager = env.manager()
            // The EPUB stays in the content store (a conversion keeps it), out of the library.
            val epub = manager.importLocalDocuments(listOf(env.add("novel", strayBook())), chooseTextSplit = keepLayout).single()
            env.repository.toggleMangaFavorite(epub.mangaId)
            val plan = mergedPlan(env, "novel")
            val old = plainTextOf(env, manager, "novel", plan)
            val oldRows = env.chaptersOf(old.mangaId)
            assertEquals(2, oldRows.size)
            val oldText = textOf(env, old.mangaId)
            // The state: the first chapter is read, the reader is in the second one, which is bookmarked, and a note is in it.
            env.repository.patchChapter(oldRows[0].id, ChapterPatch(read = true))
            val oldSession = assertNotNull(env.controller.load(oldRows[1].url))
            val navigation = oldSession.content.navigation as dev.shinsou.kmp.domain.content.PlainTextNavigation
            val offsetInSecond = oldSession.canonicalText!!.indexOf("內文 3-5")
            assertTrue(offsetInSecond > 0)
            env.repository.markChapterProgress(oldRows[1].id, 0, false, readAt = 900, timeRead = 40, lastLocator = navigation.locatorForOffset(offsetInSecond, dev.shinsou.kmp.domain.model.TextDirection.FORWARD, null), lastPageCount = null)
            env.repository.patchChapter(oldRows[1].id, ChapterPatch(bookmark = true))
            // The note's text runs over the place where the rich text has a stray tag written out.
            val quote = "3-7 中間"
            val noteStart = oldSession.canonicalText!!.indexOf(quote)
            val note = ContentAnnotation(
                schemaVersion = ContentAnnotation.CURRENT_SCHEMA_VERSION,
                annotationId = Uuid.random().toString(),
                kind = ContentAnnotationKind.NOTE,
                range = ReadingRange(
                    start = navigation.locatorForOffset(noteStart, dev.shinsou.kmp.domain.model.TextDirection.FORWARD, null),
                    end = navigation.locatorForOffset(noteStart + quote.length, dev.shinsou.kmp.domain.model.TextDirection.FORWARD, null),
                    quote = TextQuote(quote),
                ),
                body = "note",
                createdAtEpochMillis = 10,
                updatedAtEpochMillis = 10,
            )
            env.foundation.annotations.put(note)
            val blobsBefore = env.foundation.blobStore.count

            assertEquals(LocalBookTextAction.UPGRADE_TO_RICH_TEXT, manager.localBookTextAction(old.mangaId))
            val result = assertNotNull(manager.upgradeLocalTextToRich(old.mangaId))

            assertTrue(result.changed)
            // The cut is the user's: two chapters, the same titles, the same adjustment, starting at the same lines.
            assertEquals(2, result.chapterCount)
            val rows = env.chaptersOf(result.mangaId)
            assertEquals(listOf("第一部", "第二部"), rows.map { it.name })
            val publication = assertNotNull(env.foundation.publications.find(keyOfFirstChapter(env, result.mangaId)))
            val stored = TextSplitPlan.fromCanonicalJson(assertNotNull(publication.acquisitions.single().splitPlanJson))
            assertTrue(stored.userAdjusted)
            assertEquals(listOf("第一部", "第二部"), stored.chapters.map { it.title })
            val newText = textOf(env, result.mangaId)
            // Characters were only inserted: without the stray tags written out the text is the old one.
            assertTrue(newText.length > oldText.length && "<Song up>" in newText && "<Mid x>" in newText)
            assertEquals(oldText, newText.replace("<Song up>", "").replace("<Mid x>", ""))
            // The old book is out of the library, one title is in, and no picture was copied.
            assertFalse(assertNotNull(env.repository.manga(old.mangaId)).favorite)
            assertEquals(1, env.repository.library().size)
            assertEquals(blobsBefore + 4, env.foundation.blobStore.count, "two texts and two layouts")
            assertEquals(0, result.annotationsUnmapped)
            // State, exactly: read, bookmark, the place, the note.
            assertEquals(listOf(true, false), rows.map { it.read })
            assertEquals(listOf(false, true), rows.map { it.bookmark })
            assertEquals(1, result.progressMapped)
            assertEquals(0, result.progressApproximated)
            val moved = assertNotNull(env.repository.currentSnapshot.histories.singleOrNull { it.chapterId == rows[1].id }).lastLocator as ReadingLocator.Text
            val secondText = env.controller.load(rows[1].url)!!.canonicalText!!
            assertTrue(secondText.startsWith("內文 3-5", moved.offset), "the very character: ${secondText.drop(moved.offset).take(10)}")
            assertEquals(1, result.annotationsMapped)
            val movedNote = assertNotNull(env.foundation.annotations.find(note.annotationId))
            val movedStart = movedNote.range.start as ReadingLocator.Text
            // Its quote is made again from the new text, in which the stray tag is written out between the words.
            assertEquals("3-7 <Mid x>中間", movedNote.range.quote!!.exact)
            assertTrue(secondText.startsWith(movedNote.range.quote!!.exact, movedStart.offset))
            // And it can be taken back: the EPUB it came from is in the store.
            assertEquals(LocalBookTextAction.BACK_TO_EPUB_LAYOUT, manager.localBookTextAction(result.mangaId))
        }
    }

    @Test
    fun theRichTextGoesBackToTheEpubItWasMadeOfWithItsPlaceAndMarksApproximately() = runTest {
        withEnv { env ->
            val (epubId, _, _) = importedEpubWithState(env)
            val manager = env.manager()
            val rich = assertNotNull(
                manager.convertLocalEpubToText(epubId, acceptDefault(assertNotNull(manager.localEpubTextSplitQuestion(epubId)))!!),
            )
            val richRows = env.chaptersOf(rich.mangaId)
            assertEquals(LocalBookTextAction.BACK_TO_EPUB_LAYOUT, manager.localBookTextAction(rich.mangaId))
            assertFalse(manager.canResplitLocalText(rich.mangaId), "a rich text keeps its layout: it is not cut again from its text")
            assertNull(manager.localTextSplitQuestion(rich.mangaId))
            // The reader moves on in chapter 4, and finishes chapter 2.
            env.repository.patchChapter(richRows[1].id, ChapterPatch(read = true))
            val last = assertNotNull(env.controller.load(richRows[3].url))
            val navigation = last.content.navigation as dev.shinsou.kmp.domain.content.PlainTextNavigation
            val offset = last.canonicalText!!.length / 2
            env.repository.markChapterProgress(
                richRows[3].id, 0, false, readAt = 2_000, timeRead = 5,
                lastLocator = navigation.locatorForOffset(offset, dev.shinsou.kmp.domain.model.TextDirection.FORWARD, null), lastPageCount = null,
            )

            val back = assertNotNull(manager.revertLocalRichToEpub(rich.mangaId))

            assertTrue(back.changed)
            assertEquals(epubId, back.mangaId, "the EPUB's own title is the library's again")
            assertTrue(assertNotNull(env.repository.manga(epubId)).favorite)
            assertFalse(assertNotNull(env.repository.manga(rich.mangaId)).favorite)
            assertEquals(1, env.repository.library().size)
            assertEquals(2, env.foundation.publications.all().size, "nothing is deleted")
            val rows = env.chaptersOf(back.mangaId)
            // Read: the chapters the rich text finished (the first, still marked from the EPUB, and the second).
            assertTrue(rows[0].read && rows[1].read)
            assertTrue(back.progressMapped >= 1)
            assertEquals(back.progressMapped, back.progressApproximated)
            val history = assertNotNull(env.repository.currentSnapshot.histories.firstOrNull { it.chapterId == rows[3].id })
            val place = history.lastLocator as ReadingLocator.Epub
            assertTrue((place.progression ?: 0.0) in 0.0..1.0)
            assertEquals(LocalBookTextAction.READ_AS_RICH_TEXT, manager.localBookTextAction(back.mangaId))
            // Going to rich text again finds the very rich text publication, with its note where it was left.
            val again = assertNotNull(
                manager.convertLocalEpubToText(back.mangaId, acceptDefault(assertNotNull(manager.localEpubTextSplitQuestion(back.mangaId)))!!),
            )
            assertEquals(rich.mangaId, again.mangaId)
            assertEquals(2, env.foundation.publications.all().size)
        }
    }

    @Test
    fun theLibraryHoldingThePlainTextOfTheFileOffersOnlyTheUpgradeAndNeverDoesItByItself() = runTest {
        withEnv { env ->
            val manager = env.manager()
            env.add("novel", plainBook())
            val old = plainTextOf(env, manager, "novel", null)
            val asked = mutableListOf<LocalTextSplitQuestion>()

            // Cancelling changes nothing.
            assertTrue(manager.importLocalDocuments(listOf(env.add("novel", plainBook())), chooseTextSplit = { question -> asked += question; null }).isEmpty())
            assertTrue(assertNotNull(env.repository.manga(old.mangaId)).favorite)
            assertEquals(1, env.foundation.publications.all().size)
            val question = asked.single()
            assertTrue(question.offersUpgrade)
            assertFalse(question.offersEpubLayout)
            assertTrue(question.detected.isEmpty())

            // The user's word upgrades it, with the file just picked as the source (the EPUB is not in the store).
            val upgraded = manager.importLocalDocuments(listOf(env.add("novel", plainBook())), chooseTextSplit = upgrade).single()

            assertNotEquals(old.mangaId, upgraded.mangaId)
            assertFalse(assertNotNull(env.repository.manga(old.mangaId)).favorite)
            assertEquals(1, env.repository.library().size)
            assertNotNull(env.controller.load(env.chaptersOf(upgraded.mangaId).first().url)!!.richLayout)
            // Importing it once more finds the rich text and asks nothing.
            val third = manager.importLocalDocuments(listOf(env.add("novel", plainBook())), chooseTextSplit = { error("asked again") }).single()
            assertEquals(upgraded.mangaId, third.mangaId)
        }
    }

    @Test
    fun noImportAndNoLaunchUpgradesPlainTextByItself() = runTest {
        withEnv { env ->
            val manager = env.manager()
            env.add("novel", plainBook())
            // Cut by the user, so that the background conversion of single-chapter texts has nothing to do with it.
            val old = plainTextOf(env, manager, "novel", mergedPlan(env, "novel"))
            // Not interactive: the file imports as an EPUB beside the plain text, which is left alone.
            manager.importLocalDocuments(listOf(env.add("novel", plainBook())))
            manager.migrateLocalTextBooks()
            manager.repairTypedContentLegacyProjection()
            assertTrue(assertNotNull(env.repository.manga(old.mangaId)).favorite)
            assertEquals(setOf(AcquisitionOrigin.LocalText, AcquisitionOrigin.LocalEpub), env.origins().values.toSet())
        }
    }

    @Test
    fun aRichTextIsNeverCutAgainFromItsTextByTheBackgroundConversion() = runTest {
        withEnv { env ->
            val manager = env.manager()
            // A whole-book cut of a book whose text the detector would cut into four.
            val imported = manager.importLocalDocuments(
                listOf(env.add("novel", plainBook())),
                chooseTextSplit = { question ->
                    TextSplitEditor(question).view(TextSplitEdits().withMode(TextSplitMode.WholeBook)).plan().toLocalTextSplitChoice()
                },
            ).single()
            assertEquals(1, env.chaptersOf(imported.mangaId).size)
            val key = keyOfFirstChapter(env, imported.mangaId)

            assertEquals(LocalTextMigrationResult(), manager.migrateLocalTextBooks())

            assertTrue(assertNotNull(env.repository.manga(imported.mangaId)).favorite)
            assertEquals(key, keyOfFirstChapter(env, imported.mangaId))
            assertEquals(1, env.foundation.publications.all().size)
        }
    }

    @Test
    fun richChaptersThatTogetherCoverAnEpubChapterMarkItReadWhenTheTextGoesBack() = runTest {
        withEnv { env ->
            val long = SyntheticEpub(
                documents = 4,
                imageEvery = 0,
                navLabels = (0 until 4).associateWith { "第${it + 1}章" },
                // The finest cut by size of a large book is one of its own (15,000 characters at least): its chapters are longer than that.
                body = { index -> (0 until if (large) 1_200 else 400).joinToString("") { line -> "<p>內文 $index-$line ${"字".repeat(20)}</p>" } },
            )
            val imported = env.manager().importLocalDocuments(listOf(env.add("novel", long)), chooseTextSplit = keepLayout).single()
            val manager = env.manager()
            val question = assertNotNull(manager.localEpubTextSplitQuestion(imported.mangaId))
            // Cut by size, the rich chapters are finer than the EPUB's four, and none of them covers a whole EPUB chapter alone.
            val sized = TextSplitEditor(question).view(TextSplitEdits().withMode(TextSplitMode.BySize(question.sizeSplits.minOf { it.sectionChars })))
            val rich = assertNotNull(manager.convertLocalEpubToText(imported.mangaId, sized.plan().toLocalTextSplitChoice()))
            val richRows = env.chaptersOf(rich.mangaId)
            assertTrue(richRows.size > 4, "finer than the EPUB's chapters: ${richRows.size}")
            richRows.forEach { env.repository.patchChapter(it.id, ChapterPatch(read = true)) }

            val back = assertNotNull(manager.revertLocalRichToEpub(rich.mangaId))

            assertEquals(imported.mangaId, back.mangaId)
            assertTrue(env.chaptersOf(back.mangaId).all { it.read }, "every EPUB chapter lies within chapters that were read")
        }
    }

    @Test
    fun aRichBookWhoseFirstChapterLostItsLayoutIsStillARichBook() = runTest {
        withEnv { env ->
            // The first chapter has more blocks than a stored layout holds: it is stored as plain text, the second keeps its layout.
            val crowded = SyntheticEpub(
                documents = 2,
                imageEvery = 0,
                navLabels = mapOf(0 to "一", 1 to "二"),
                body = { index ->
                    if (index == 0) "<h2>一</h2>" + "<p>字</p>".repeat(100_100) else "<h2>二</h2><p>${"字".repeat(500)}</p>"
                },
            )
            val manager = env.manager()
            val imported = manager.importLocalDocuments(listOf(env.add("crowded", crowded)), chooseTextSplit = acceptDefault).single()
            assertEquals(1, imported.layoutlessChapters)
            val rows = env.chaptersOf(imported.mangaId)
            val withoutLayout = env.controller.load(rows.first().url)!!
            assertNull(withoutLayout.richLayout)
            // It opens: its text is there, shown as plain text (docs/architecture/0012, problem 8: a chapter over what a layout holds is no failure).
            assertTrue(withoutLayout.canonicalText.orEmpty().length > 100_000, "the chapter has its text")
            assertNotNull(env.controller.load(rows.last().url)!!.richLayout)
            val key = keyOfFirstChapter(env, imported.mangaId)

            assertTrue(env.controller.storedTexts.hasRichUnit(key), "a later chapter has its layout")
            assertTrue(env.controller.isRichText(key))
            assertFalse(manager.canResplitLocalText(imported.mangaId))
            assertEquals(LocalTextMigrationResult(), manager.migrateLocalTextBooks())
            assertEquals(key, keyOfFirstChapter(env, imported.mangaId))
        }
    }

    private suspend fun <T> withEnv(block: suspend (Env) -> T): T {
        val directory = Files.createTempDirectory("shinsou-epub-rich")
        val driver = JdbcSqliteDriver("jdbc:sqlite:${directory.resolve("content.sqlite").toAbsolutePath()}")
        try {
            // A large book is kept in files of the import scratch directory, which needs a blob directory.
            val foundation = ContentFoundationRuntime(
                driver,
                contentBlobDirectoryPath = if (large) directory.resolve("content-blobs").toString() else null,
                syncModeProvider = { ContentSyncMode.V2_ACTIVE },
            )
            return block(Env(foundation, ShinsouRepository(), large)).also {
                // Nothing of a book read in parts is left on the disk when its import or conversion is over.
                if (large) assertEquals(0, directory.resolve("content-blobs/import-scratch").toFile().list()?.size ?: 0, "no scratch files")
            }
        } finally {
            driver.close()
            directory.toFile().deleteRecursively()
        }
    }
}

/** The scenarios with the book held whole: what was before docs/architecture/0011 stage S7. */
class LocalEpubRichTextTest : EpubRichTextScenarios(large = false)

/** The same scenarios with every book read a document at a time, kept on disk and published a chapter at a time. */
class LocalLargeEpubRichTextTest : EpubRichTextScenarios(large = true)

private class RichNoFiles : AppFileSystem {
    override suspend fun write(relativePath: String, bytes: ByteArray) = Unit
    override suspend fun read(relativePath: String): ByteArray? = null
    override suspend fun exists(relativePath: String): Boolean = false
    override suspend fun delete(relativePath: String): Boolean = false
    override suspend fun deleteTree(relativeDirectory: String): Boolean = false
    override suspend fun list(relativeDirectory: String): List<String> = emptyList()
    override fun uri(relativePath: String): String = "memory://$relativePath"
}
