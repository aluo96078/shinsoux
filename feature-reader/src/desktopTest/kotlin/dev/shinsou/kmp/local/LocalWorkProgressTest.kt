package dev.shinsou.kmp.local

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.shinsou.kmp.content.ContentFoundationRuntime
import dev.shinsou.kmp.content.acquisition.EpubArchiveEntry
import dev.shinsou.kmp.content.acquisition.EpubArchiveExtractor
import dev.shinsou.kmp.content.transaction.ContentSyncMode
import dev.shinsou.kmp.contract.ImportedDocument
import dev.shinsou.kmp.contract.LocalEpubLayoutReason
import dev.shinsou.kmp.contract.LocalTextSplitChoice
import dev.shinsou.kmp.contract.LocalTextSplitQuestion
import dev.shinsou.kmp.contract.LocalWorkPhase
import dev.shinsou.kmp.contract.LocalWorkProgress
import dev.shinsou.kmp.contract.LocalWorkReporter
import dev.shinsou.kmp.contract.LocalWorkReporterContext
import dev.shinsou.kmp.contract.LocalWorkUnit
import dev.shinsou.kmp.data.ShinsouRepository
import dev.shinsou.kmp.domain.content.ContentRepresentation
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext

/**
 * docs/architecture/0011 stage S8 at the core: an import and the maintenance of a book report where they are (the stage, the bytes read, the
 * chapters written) to whoever listens; a cancel leaves the library as it was and the chapters it had written for the next import of the
 * same file to take over, which the work says it does; the data an interrupted import left can be given up; the menu is told what cannot
 * be done before it is offered.
 */
class LocalWorkProgressTest {
    private val han = "的一是不了人我在有他这中大来上国个到说们为子和你地出道也时年得就那要下以生会自着去之过家学对可她里后小么心多天而能好都然没日于起还发成事只作当想看文无开手十用主行方又如前所本见经头面公同三已老从动两长知民样现分将外但身些与高意进把法此实回二理美点月明其种声全工己话儿者向情部正名定女问力机给等几很业最间新什打便位因重被走电四第门相次东政海口使教西再平真听世气信北少关并内加化由却代军产入先山五太水万市"
    private val lines = buildString {
        repeat(600) { line ->
            append("第").append(line + 1).append("章 ")
            repeat(20 + line % 17) { index -> append(han[(line * 31 + index * 7) % han.length]) }
            append(if (line % 3 == 0) "\r\n" else "\n")
        }
    }
    private val story = lines.encodeToByteArray()

    private class Env(
        val manager: LocalContentManager,
        val foundation: ContentFoundationRuntime,
        val repository: ShinsouRepository,
        val blobDirectory: Path,
        val books: HashMap<String, List<EpubArchiveEntry>>,
    ) {
        val scratchEntries: List<String> get() = blobDirectory.resolve("import-scratch").toFile().list()?.toList().orEmpty()
        fun storedText(): String = foundation.publications.all().single().acquisitions.single().orderedUnits().joinToString("") { unit ->
            val representation = unit.latestManifest!!.representations.single() as ContentRepresentation.PlainText
            foundation.blobStore.read(representation.resource.blob)!!.decodeToString()
        }
        fun add(name: String, book: SyntheticEpub): ImportedDocument {
            books[name] = book.entries()
            return ImportedDocument("$name.epub", "epub:$name".encodeToByteArray())
        }
    }

    private suspend fun <T> withManager(legacyTextLimit: Long? = null, legacyEpubBytes: Long? = null, block: suspend (Env) -> T): T {
        val directory = Files.createTempDirectory("shinsou-s8")
        val driver = JdbcSqliteDriver("jdbc:sqlite:${directory.resolve("db.sqlite").toAbsolutePath()}")
        try {
            val blobs = directory.resolve("blobs").also(Files::createDirectories)
            val foundation = ContentFoundationRuntime(driver, blobs.toString(), syncModeProvider = { ContentSyncMode.V2_ACTIVE })
            val repository = ShinsouRepository()
            val books = HashMap<String, List<EpubArchiveEntry>>()
            val manager = LocalContentManager(
                repository,
                PerfNoFiles(),
                contentFoundation = foundation,
                epubArchiveExtractor = EpubArchiveExtractor { bytes, _ -> books.getValue(bytes.decodeToString().removePrefix("epub:")) },
                migrationStore = PerfMemoryStore(),
                now = { 1_700_000_000_000L },
                legacyTextLimitBytes = legacyTextLimit ?: dev.shinsou.kmp.content.acquisition.LEGACY_TEXT_LIMIT_BYTES,
                legacyEpubBytes = legacyEpubBytes ?: dev.shinsou.kmp.content.acquisition.LEGACY_EPUB_BODY_BYTES,
            )
            return block(Env(manager, foundation, repository, blobs, books))
        } finally {
            driver.close()
            directory.toFile().deleteRecursively()
        }
    }

    private class Recorder(private val onProgress: (LocalWorkProgress) -> Unit = {}) : LocalWorkReporter {
        val seen = CopyOnWriteArrayList<LocalWorkProgress>()
        override fun report(progress: LocalWorkProgress) {
            seen += progress
            onProgress(progress)
        }
        val phases: List<LocalWorkPhase> get() = seen.map { it.phase }.distinct()
    }

    private suspend fun Env.importReporting(recorder: Recorder, name: String = "story.txt", bytes: ByteArray = story) =
        withContext(LocalWorkReporterContext(recorder)) { manager.importLocalDocuments(listOf(ImportedDocument(name, bytes))) }

    // ---- progress ----

    @Test
    fun aLargeTextImportReportsEachStageWithBytesThenChapters() = runTest {
        withManager(legacyTextLimit = story.size / 2L) { env ->
            val recorder = Recorder()
            env.importReporting(recorder)

            // The stages come in the order the passes run.
            val order = listOf(
                LocalWorkPhase.READING_FILE, LocalWorkPhase.DECODING_TEXT, LocalWorkPhase.FINDING_CHAPTERS,
                LocalWorkPhase.SAVING_CHAPTERS, LocalWorkPhase.FINISHING,
            )
            assertEquals(order, recorder.phases.filter { it in order })
            // The reading and the decoding count the bytes of the file, up to all of them.
            listOf(LocalWorkPhase.READING_FILE, LocalWorkPhase.DECODING_TEXT).forEach { phase ->
                val steps = recorder.seen.filter { it.phase == phase && it.unit == LocalWorkUnit.BYTES }
                assertTrue(steps.isNotEmpty(), "$phase reports bytes")
                assertEquals(story.size.toLong(), steps.first().total)
                assertEquals(story.size.toLong(), steps.maxOf { it.done }, "$phase reaches the end of the file")
                assertEquals(steps.map { it.done }, steps.map { it.done }.sorted(), "$phase never goes back")
            }
            // The chapters count up to all of them.
            val chapters = recorder.seen.filter { it.phase == LocalWorkPhase.SAVING_CHAPTERS && it.unit == LocalWorkUnit.CHAPTERS }
            assertTrue(chapters.size > 10)
            assertEquals(chapters.first().total, chapters.last().done)
            assertEquals(0, chapters.maxOf { it.resumedChapters }, "a first import continues nothing")
        }
    }

    @Test
    fun anImportOfASmallTextStillReportsWithoutAnyExtraWork() = runTest {
        withManager { env ->
            val recorder = Recorder()
            env.importReporting(recorder, bytes = "Chapter 1\n\nText".encodeToByteArray())
            assertTrue(LocalWorkPhase.READING_FILE in recorder.phases)
            assertTrue(LocalWorkPhase.FINISHING in recorder.phases)
            assertEquals(1, env.foundation.publications.all().size)
        }
    }

    @Test
    fun anImportThatNobodyListensToWorksAsItAlwaysDid() = runTest {
        withManager(legacyTextLimit = story.size / 2L) { env ->
            env.manager.importLocalDocuments(listOf(ImportedDocument("story.txt", story)))
            assertEquals(lines.replace("\r\n", "\n"), env.storedText())
        }
    }

    // ---- cancel and continue ----

    private suspend fun Env.importUntilCancelledAt(chapters: Long): Recorder {
        val holder = AtomicReference<Job?>(null)
        val cancelled = AtomicBoolean(false)
        val recorder = Recorder { progress ->
            if (progress.phase == LocalWorkPhase.SAVING_CHAPTERS && progress.done >= chapters && cancelled.compareAndSet(false, true)) {
                holder.get()?.cancel(CancellationException("The user cancelled the import"))
            }
        }
        val job = kotlinx.coroutines.CoroutineScope(Dispatchers.Default).launch {
            withContext(LocalWorkReporterContext(recorder)) {
                manager.importLocalDocuments(listOf(ImportedDocument("story.txt", story)))
            }
        }
        holder.set(job)
        job.join()
        assertTrue(cancelled.get(), "the import got far enough to be cancelled")
        assertTrue(job.isCancelled)
        return recorder
    }

    @Test
    fun aCancelledImportLeavesTheLibraryAsItWasAndKeepsItsChaptersForTheNextImportOfTheFile() = runTest {
        withManager(legacyTextLimit = story.size / 2L) { env ->
            env.importUntilCancelledAt(chapters = 120)

            assertEquals(emptyList(), env.foundation.publications.all(), "no title is committed")
            assertTrue(env.repository.currentSnapshot.chapters.isEmpty(), "no row is written")
            assertEquals(0, env.foundation.blobStore.pendingReceiptCount, "no receipt is left")
            assertTrue(env.scratchEntries.isEmpty(), "the scratch files are gone: ${env.scratchEntries}")
            assertTrue(env.manager.interruptedImportBytes() > 0, "what it wrote is kept, and the user can see how much")

            // The same file again goes on from there, and says so.
            val recorder = Recorder()
            env.importReporting(recorder)
            val resumed = recorder.seen.maxOf { it.resumedChapters }
            assertTrue(resumed >= 100, "continued from the chapters of the first import: $resumed")
            assertEquals(lines.replace("\r\n", "\n"), env.storedText())
            assertEquals(0L, env.manager.interruptedImportBytes(), "the chapters belong to the book now")
        }
    }

    @Test
    fun theDataOfAnInterruptedImportCanBeGivenUpAndTheNextImportThenStartsOver() = runTest {
        withManager(legacyTextLimit = story.size / 2L) { env ->
            env.importUntilCancelledAt(chapters = 60)
            val kept = env.manager.interruptedImportBytes()
            assertTrue(kept > 0)

            assertEquals(kept, env.manager.discardInterruptedImports(), "it frees what it said it kept")
            assertEquals(0L, env.manager.interruptedImportBytes())
            assertEquals(0, env.foundation.blobStore.count, "nothing of the unfinished import is left")

            val recorder = Recorder()
            env.importReporting(recorder)
            assertEquals(0, recorder.seen.maxOf { it.resumedChapters }, "it starts from the beginning")
            assertEquals(lines.replace("\r\n", "\n"), env.storedText())
        }
    }

    @Test
    fun discardingNeverTouchesTheChaptersOfABookInTheLibrary() = runTest {
        withManager(legacyTextLimit = story.size / 2L) { env ->
            env.manager.importLocalDocuments(listOf(ImportedDocument("story.txt", story)))
            val before = env.foundation.blobStore.count
            assertEquals(0L, env.manager.interruptedImportBytes())
            assertEquals(0L, env.manager.discardInterruptedImports())
            assertEquals(before, env.foundation.blobStore.count)
            assertEquals(lines.replace("\r\n", "\n"), env.storedText())
        }
    }

    // ---- menu ----

    @Test
    fun theOneChapterChoiceOfALargeTextIsToldNotToBeOne() = runTest {
        withManager(legacyTextLimit = story.size / 2L) { env ->
            val asked = mutableListOf<LocalTextSplitQuestion>()
            env.manager.importLocalDocuments(
                listOf(ImportedDocument("story.txt", story)),
                chooseTextSplit = { question ->
                    asked += question
                    TextSplitEditor(question).view().plan().toLocalTextSplitChoice()
                },
            )
            assertTrue(asked.single().largeText)
        }
        withManager { env ->
            val asked = mutableListOf<LocalTextSplitQuestion>()
            env.manager.importLocalDocuments(
                listOf(ImportedDocument("story.txt", story)),
                chooseTextSplit = { question ->
                    asked += question
                    TextSplitEditor(question).view().plan().toLocalTextSplitChoice()
                },
            )
            assertFalse(asked.single().largeText, "a text that is read whole can still be one chapter")
        }
    }

    private val keepLayout: suspend (LocalTextSplitQuestion) -> LocalTextSplitChoice? =
        { _ -> LocalTextSplitChoice(planJson = "", keepEpubLayout = true) }

    @Test
    fun aLargeFixedLayoutEpubIsNotOfferedReadingAsTextAndSaysWhy() = runTest {
        // legacyEpubBytes = 1: every EPUB is a large one.
        withManager(legacyEpubBytes = 1L) { env ->
            val imported = env.manager.importLocalDocuments(
                listOf(env.add("fixed", SyntheticEpub(documents = 3, imageEvery = 1, fixedLayout = true))),
                chooseTextSplit = keepLayout,
            ).single()
            assertEquals(LocalEpubLayoutReason.FIXED_LAYOUT, env.manager.localRichTextBlocker(imported.mangaId))
        }
    }

    @Test
    fun aLargeEpubThatCanBeReadAsTextHasNoBlockerAndAnEpubThatIsNotLargeNeverHasOne() = runTest {
        withManager(legacyEpubBytes = 1L) { env ->
            val imported = env.manager.importLocalDocuments(
                listOf(env.add("plain", SyntheticEpub(documents = 3, imageEvery = 0))),
                chooseTextSplit = keepLayout,
            ).single()
            assertNull(env.manager.localRichTextBlocker(imported.mangaId))
        }
        withManager { env ->
            val imported = env.manager.importLocalDocuments(
                listOf(env.add("fixed", SyntheticEpub(documents = 3, imageEvery = 1, fixedLayout = true))),
                chooseTextSplit = keepLayout,
            ).single()
            assertNull(env.manager.localRichTextBlocker(imported.mangaId), "a small book is judged by reading it, as before")
        }
    }

    @Test
    fun theQuestionAboutReadingALargeEpubAsTextKeepsItsReadingForTheAnswerAndTheDismissalDeletesIt() = runTest {
        withManager(legacyEpubBytes = 1L) { env ->
            val id = env.manager.importLocalDocuments(
                listOf(env.add("plain", SyntheticEpub(documents = 3, imageEvery = 0))),
                chooseTextSplit = keepLayout,
            ).single().mangaId
            val scratchBefore = env.scratchEntries
            assertNotNull(env.manager.localEpubTextSplitQuestion(id))
            assertTrue(env.scratchEntries.size > scratchBefore.size, "the book read as text is kept on disk for the answer")
            env.manager.discardSplitQuestion(id)
            assertEquals(scratchBefore, env.scratchEntries)

            // The answer takes what the question kept, converts, and leaves nothing on disk.
            val question = assertNotNull(env.manager.localEpubTextSplitQuestion(id))
            assertTrue(env.scratchEntries.size > scratchBefore.size)
            val converted = env.manager.convertLocalEpubToText(id, TextSplitEditor(question).view().plan().toLocalTextSplitChoice())
            assertTrue(assertNotNull(converted).changed)
            assertEquals(scratchBefore, env.scratchEntries)
        }
    }

    @Test
    fun aBookThatIsNotAnEpubHasNoBlockerAndNoReimportNotice() = runTest {
        withManager { env ->
            val imported = env.manager.importLocalDocuments(listOf(ImportedDocument("story.txt", story))).single()
            assertNull(env.manager.localRichTextBlocker(imported.mangaId))
            assertFalse(env.manager.localBookNeedsReimport(imported.mangaId))
            assertNotNull(env.repository.manga(imported.mangaId))
        }
    }
}
