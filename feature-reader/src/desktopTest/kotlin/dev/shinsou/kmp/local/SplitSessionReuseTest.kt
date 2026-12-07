package dev.shinsou.kmp.local

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.shinsou.kmp.content.ContentFoundationRuntime
import dev.shinsou.kmp.content.acquisition.TextSplitChapter
import dev.shinsou.kmp.content.acquisition.TextSplitChapterKind
import dev.shinsou.kmp.content.acquisition.TextSplitPlan
import dev.shinsou.kmp.content.transaction.ContentSyncMode
import dev.shinsou.kmp.contract.ImportedDocument
import dev.shinsou.kmp.contract.LocalTextSplitChoice
import dev.shinsou.kmp.data.ShinsouRepository
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking

/**
 * docs/architecture/0011 stage S8: the question about cutting a large book again keeps what it read for the answer, so the answer does not
 * read the book through a second time; the keeping ends when the answer takes it, the question is dismissed, another is asked or time runs
 * out, and what the answer makes is byte for byte what it makes from a fresh read.
 */
class SplitSessionReuseTest {
    private val book: String = buildString {
        append("前言文字，沒有標題。\n\n")
        repeat(24) { index ->
            append("第").append(index + 1).append("章 標題").append(index + 1).append('\n')
            repeat(6) { line -> append("內文 ").append(index + 1).append('-').append(line).append("，").append("字".repeat(10 + line)).append("\n\n") }
        }
    }
    private val bytes = book.encodeToByteArray()

    private class Lab(val manager: LocalContentManager, val foundation: ContentFoundationRuntime, val blobs: Path) {
        val scratchEntries: List<String> get() = blobs.resolve("import-scratch").toFile().list()?.toList().orEmpty()

        /** Everything that identifies the stored book but the random ids of blobs and grants. */
        fun stored(): List<String> = foundation.publications.all().map { it.toString().replace(Regex("(blobId|rightsGrantRef|RightsGrantRef)=[0-9a-f-]+|RightsGrantRef\\(value=[0-9a-f-]+\\)"), "*") }.sorted()
    }

    private suspend fun <T> withLab(timeout: Long = 600_000, block: suspend (Lab) -> T): T {
        val directory = Files.createTempDirectory("shinsou-split-session")
        val driver = JdbcSqliteDriver("jdbc:sqlite:${directory.resolve("db.sqlite").toAbsolutePath()}")
        try {
            val blobs = directory.resolve("blobs").also(Files::createDirectories)
            val foundation = ContentFoundationRuntime(driver, blobs.toString(), syncModeProvider = { ContentSyncMode.V2_ACTIVE })
            val manager = LocalContentManager(
                ShinsouRepository(), PerfNoFiles(), contentFoundation = foundation, migrationStore = PerfMemoryStore(),
                now = { 1_700_000_000_000L }, legacyTextLimitBytes = bytes.size / 4L, splitSessionTimeoutMillis = timeout,
            )
            return block(Lab(manager, foundation, blobs))
        } finally {
            driver.close()
            directory.toFile().deleteRecursively()
        }
    }

    private fun mergedPlan(): LocalTextSplitChoice = TextSplitPlan(
        detectorVersion = 1,
        chapters = listOf(TextSplitChapter(0, "序", TextSplitChapterKind.LEADING)) +
            (1..24 step 4).map { n -> TextSplitChapter(book.indexOf("第${n}章 標題$n\n"), "合$n", TextSplitChapterKind.HEADING) },
        userAdjusted = true,
    ).toLocalTextSplitChoice()

    private suspend fun Lab.import(): Long = manager.importLocalDocuments(listOf(ImportedDocument("story.txt", bytes))).single().mangaId

    @Test
    fun theAnswerCutsFromWhatTheQuestionKeptAndMakesTheSameBookAsAFreshRead() = runBlocking {
        val withQuestion = withLab { lab ->
            val id = lab.import()
            assertNotNull(lab.manager.localTextSplitQuestion(id))
            assertTrue(lab.scratchEntries.isNotEmpty(), "the question keeps the book it read")
            val result = assertNotNull(lab.manager.resplitLocalText(id, mergedPlan()))
            assertTrue(result.changed)
            assertEquals(emptyList(), lab.scratchEntries, "the answer takes it and deletes it")
            lab.stored()
        }
        val fresh = withLab { lab ->
            val id = lab.import()
            assertTrue(assertNotNull(lab.manager.resplitLocalText(id, mergedPlan())).changed)
            lab.stored()
        }
        assertEquals(fresh, withQuestion, "the same publication, plan and chapters")
    }

    @Test
    fun aQuestionThatIsDismissedGivesItsScratchFileBack() = runBlocking {
        withLab { lab ->
            val id = lab.import()
            lab.manager.localTextSplitQuestion(id)
            assertTrue(lab.scratchEntries.isNotEmpty())
            lab.manager.discardSplitQuestion(id)
            assertEquals(emptyList(), lab.scratchEntries)
            // Nothing kept: the answer reads the book itself, as before, and gets the same result.
            assertTrue(assertNotNull(lab.manager.resplitLocalText(id, mergedPlan())).changed)
            assertEquals(emptyList(), lab.scratchEntries)
        }
    }

    @Test
    fun aSecondQuestionReplacesTheFirstAndOnlyOneBookIsKept() = runBlocking {
        withLab { lab ->
            val id = lab.import()
            lab.manager.localTextSplitQuestion(id)
            val first = lab.scratchEntries
            lab.manager.localTextSplitQuestion(id)
            assertEquals(first.size, lab.scratchEntries.size, "the first was closed when the second was kept")
            lab.manager.discardSplitQuestion(id)
            assertEquals(emptyList(), lab.scratchEntries)
        }
    }

    @Test
    fun aQuestionLeftUnansweredReleasesItsFileWhenTheTimeIsUp() = runBlocking {
        withLab(timeout = 150) { lab ->
            val id = lab.import()
            lab.manager.localTextSplitQuestion(id)
            assertTrue(lab.scratchEntries.isNotEmpty())
            repeat(50) { if (lab.scratchEntries.isNotEmpty()) delay(100) }
            assertEquals(emptyList(), lab.scratchEntries)
            assertTrue(assertNotNull(lab.manager.resplitLocalText(id, mergedPlan())).changed, "the answer still works, from a fresh read")
        }
    }

    @Test
    fun anAnswerThatCutsNothingNewStillClosesWhatWasKept() = runBlocking {
        withLab { lab ->
            val id = lab.import()
            val question = assertNotNull(lab.manager.localTextSplitQuestion(id))
            val current = TextSplitEditor(question).view().plan().toLocalTextSplitChoice()
            lab.manager.resplitLocalText(id, current)
            assertEquals(emptyList(), lab.scratchEntries)
        }
    }

    @Test
    fun aQuestionAboutASmallBookKeepsNothing() = runBlocking {
        val small = "Chapter 1\n\nText".encodeToByteArray()
        val directory = Files.createTempDirectory("shinsou-split-session-small")
        val driver = JdbcSqliteDriver("jdbc:sqlite:${directory.resolve("db.sqlite").toAbsolutePath()}")
        try {
            val blobs = directory.resolve("blobs").also(Files::createDirectories)
            val foundation = ContentFoundationRuntime(driver, blobs.toString(), syncModeProvider = { ContentSyncMode.V2_ACTIVE })
            val manager = LocalContentManager(ShinsouRepository(), PerfNoFiles(), contentFoundation = foundation, migrationStore = PerfMemoryStore())
            val id = manager.importLocalDocuments(listOf(ImportedDocument("s.txt", small))).single().mangaId
            manager.localTextSplitQuestion(id)
            assertEquals(emptyList(), blobs.resolve("import-scratch").toFile().list()?.toList().orEmpty())
        } finally {
            driver.close()
            directory.toFile().deleteRecursively()
        }
    }
}
