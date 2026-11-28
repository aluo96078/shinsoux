package dev.shinsou.kmp.local

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.shinsou.kmp.content.ContentFoundationRuntime
import dev.shinsou.kmp.content.acquisition.TextSplitChapter
import dev.shinsou.kmp.content.acquisition.TextSplitChapterKind
import dev.shinsou.kmp.content.acquisition.TextSplitPlan
import dev.shinsou.kmp.content.transaction.ContentSyncMode
import dev.shinsou.kmp.contract.ImportedDocument
import dev.shinsou.kmp.contract.LocalTextEncoding
import dev.shinsou.kmp.contract.LocalTextSplitChoice
import dev.shinsou.kmp.contract.LocalTextSplitQuestion
import dev.shinsou.kmp.data.ShinsouRepository
import dev.shinsou.kmp.files.AppFileSystem
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/** Stage S3 of docs/architecture/0009: the split preview is a question the import asks before it writes anything. */
class LocalTextSplitPreviewFlowTest {
    private fun book(chapters: Int, bodyLines: Int = 6): String = buildString {
        append("這是一段在第一章之前的說明文字，它沒有標題。\n\n")
        repeat(chapters) { index ->
            append("第").append(index + 1).append("章 標題").append(index + 1).append('\n')
            repeat(bodyLines) { line -> append("內文 ").append(index + 1).append('-').append(line).append("\n\n") }
        }
    }

    private fun txt(name: String, text: String) = ImportedDocument(name, text.encodeToByteArray())

    private val naming = LocalChapterNaming(beginning = { "開頭" }, part = { "第${it}部分" })

    private fun editedChoice(question: LocalTextSplitQuestion, uncheck: Int, rename: Pair<Int, String>): LocalTextSplitChoice {
        val editor = TextSplitEditor(question)
        var view = editor.view()
        view = editor.view(view.withChecked(uncheck, false))
        view = editor.view(view.withTitle(rename.first, rename.second))
        return view.plan().toLocalTextSplitChoice()
    }

    @Test
    fun aTextWithChaptersAsksBeforeWritingAndTheDefaultAnswerMakesTheDefaultBook() = runTest {
        withManager { manager, repository, foundation ->
            val questions = mutableListOf<LocalTextSplitQuestion>()
            val writtenWhenAsked = mutableListOf<Int>()
            val imported = manager.importLocalDocuments(
                listOf(txt("story.txt", book(4))),
                chooseTextSplit = { question ->
                    questions += question
                    writtenWhenAsked += foundation.publications.all().size + foundation.blobStore.count +
                        foundation.rightsGrants.all().size + repository.currentSnapshot.mangas.size
                    TextSplitEditor(question).view().plan().toLocalTextSplitChoice()
                },
            ).single()

            val question = questions.single()
            assertEquals("story.txt", question.documentName)
            // The leading text and four chapters, and nothing written yet.
            assertEquals(5, question.detected.size)
            assertEquals(listOf(0), writtenWhenAsked)
            val chapters = repository.currentSnapshot.chapters.filter { it.mangaId == imported.mangaId }.sortedBy { it.chapterNumber }
            assertEquals(listOf("開頭", "第1章 標題1", "第2章 標題2", "第3章 標題3", "第4章 標題4"), chapters.map { it.name })

            // Answering with the default plan is the same book the non-interactive import makes.
            withManager { plain, _, plainFoundation ->
                plain.importLocalDocuments(listOf(txt("story.txt", book(4))))
                assertEquals(plainFoundation.publications.all().single().key, foundation.publications.all().single().key)
            }
        }
    }

    @Test
    fun anEditedPlanIsExactlyWhatIsCommitted() = runTest {
        withManager { manager, repository, foundation ->
            var sent: TextSplitPlan? = null
            val imported = manager.importLocalDocuments(
                listOf(txt("story.txt", book(4))),
                chooseTextSplit = { question ->
                    // Merge chapter 3 (row 3) into chapter 2, and title chapter 1 (row 1).
                    editedChoice(question, uncheck = 3, rename = 1 to "序幕").also { sent = TextSplitPlan.fromCanonicalJson(it.planJson) }
                },
            ).single()

            val plan = assertNotNull(sent)
            assertTrue(plan.userAdjusted)
            assertEquals(4, plan.chapters.size)
            val publication = foundation.publications.all().single()
            assertEquals(plan.canonicalJson(), publication.acquisitions.single().splitPlanJson.let { json -> TextSplitPlan.fromCanonicalJson(json!!).withFileOrigin(null).canonicalJson() })
            val units = publication.acquisitions.single().units.sortedBy { it.ordinal }
            assertEquals(4, units.size)
            val chapters = repository.currentSnapshot.chapters.filter { it.mangaId == imported.mangaId }.sortedBy { it.chapterNumber }
            assertEquals(listOf("開頭", "序幕", "第2章 標題2", "第4章 標題4"), chapters.map { it.name })
            // The merged chapter's text is in the one before it.
            val session = assertNotNull(manager.loadReaderChapter(imported.mangaId, chapters[2].id).typedSession)
            val text = assertNotNull(session.canonicalText)
            assertTrue(text.startsWith("第2章") && "第3章 標題3" in text && "第4章" !in text)
        }
    }

    @Test
    fun cancellingLeavesNothingBehind() = runTest {
        withManager { manager, repository, foundation ->
            val revision = foundation.rightsAuthority.policyRevision
            val imported = manager.importLocalDocuments(
                listOf(txt("story.txt", book(4))),
                chooseTextSplit = { null },
            )

            assertTrue(imported.isEmpty())
            assertTrue(foundation.publications.all().isEmpty())
            assertEquals(0, foundation.blobStore.count)
            assertEquals(0, foundation.blobStore.pendingReceiptCount)
            assertTrue(foundation.rightsGrants.all().isEmpty())
            assertTrue(repository.currentSnapshot.mangas.isEmpty())
            assertTrue(repository.currentSnapshot.chapters.isEmpty())
            // The policy revision never moved: no grant was admitted, let alone revoked.
            assertEquals(revision, foundation.rightsAuthority.policyRevision)
        }
    }

    @Test
    fun cancellingTheSecondFileTakesTheFirstFilesLibraryRowsBackToo() = runTest {
        withManager { manager, repository, _ ->
            var asked = 0
            val imported = manager.importLocalDocuments(
                listOf(txt("a.txt", book(3)), txt("b.txt", book(5))),
                chooseTextSplit = { question ->
                    if (++asked == 1) TextSplitEditor(question).view().plan().toLocalTextSplitChoice() else null
                },
            )

            assertEquals(2, asked)
            assertTrue(imported.isEmpty())
            assertTrue(repository.library().isEmpty(), "nothing of this import stays in the library")
        }
    }

    @Test
    fun theEncodingIsAskedFirstThenTheSplit() = runTest {
        withManager { manager, repository, _ ->
            val events = mutableListOf<String>()
            val imported = manager.importLocalDocuments(
                listOf(ImportedDocument("big5.txt", book(3).toByteArray(charset("Big5")))),
                chooseTextEncoding = { events += "encoding"; LocalTextEncoding.BIG5 },
                alwaysChooseTextEncoding = true,
                chooseTextSplit = { question ->
                    events += "split"
                    // The chapters were read in the encoding the user chose.
                    assertEquals("第1章 標題1", question.detected[1].title)
                    TextSplitEditor(question).view().plan().toLocalTextSplitChoice()
                },
            ).single()

            assertEquals(listOf("encoding", "split"), events)
            assertEquals(4, repository.currentSnapshot.chapters.count { it.mangaId == imported.mangaId })
        }
    }

    @Test
    fun aReadingTheUserCutByHandIsReplacedWhenTheFileIsReadAnotherWay() = runTest {
        withManager { manager, repository, foundation ->
            val bytes = ImportedDocument("a.txt", book(4).toByteArray(charset("Big5")))
            val big5 = manager.importLocalDocuments(
                listOf(bytes),
                chooseTextEncoding = { LocalTextEncoding.BIG5 },
                alwaysChooseTextEncoding = true,
                // Not the detector's cut: a chapter unchecked and another renamed.
                chooseTextSplit = { question -> editedChoice(question, uncheck = 2, rename = 1 to "我的章") },
            ).single()
            assertTrue(foundation.publications.all().single().acquisitions.single().splitPlanJson!!.contains("\"userAdjusted\":true"))

            val gb = manager.importLocalDocuments(
                listOf(ImportedDocument("a.txt", book(4).toByteArray(charset("Big5")))),
                chooseTextEncoding = { LocalTextEncoding.GB18030 },
                alwaysChooseTextEncoding = true,
            ).single()

            assertTrue(gb.mangaId != big5.mangaId)
            assertFalse(assertNotNull(repository.manga(big5.mangaId)).favorite, "the hand-cut reading leaves the library")
            assertTrue(assertNotNull(repository.manga(gb.mangaId)).favorite)
            assertEquals(1, repository.library().size)
        }
    }

    @Test
    fun skippingTheEncodingNeverAsksTheSplit() = runTest {
        withManager { manager, repository, _ ->
            var splitAsked = false
            val imported = manager.importLocalDocuments(
                listOf(ImportedDocument("big5.txt", book(3).toByteArray(charset("Big5")))),
                chooseTextEncoding = { null },
                alwaysChooseTextEncoding = true,
                chooseTextSplit = { splitAsked = true; null },
            )

            assertTrue(imported.isEmpty())
            assertFalse(splitAsked)
            assertTrue(repository.currentSnapshot.mangas.isEmpty())
        }
    }

    @Test
    fun aTextOfOneChapterImportsWithoutAsking() = runTest {
        withManager { manager, repository, foundation ->
            var asked = false
            val imported = manager.importLocalDocuments(
                listOf(txt("short.txt", "只有一小段沒有章節標題的文字。\n\n再一段。\n")),
                chooseTextSplit = { asked = true; null },
            ).single()

            assertFalse(asked)
            assertEquals(1, foundation.publications.all().single().units.size)
            assertEquals(1, repository.currentSnapshot.chapters.count { it.mangaId == imported.mangaId })
        }
    }

    @Test
    fun withoutAnAskerTheTextIsSplitByDefaultAsSyncAndRestoreWantIt() = runTest {
        withManager { manager, repository, _ ->
            val imported = manager.importLocalDocuments(listOf(txt("story.txt", book(4)))).single()

            assertEquals(5, repository.currentSnapshot.chapters.count { it.mangaId == imported.mangaId })
        }
    }

    @Test
    fun aSplitThatDoesNotFitTheStoreIsAskedAgainWithTheReason() = runTest {
        // 10,000 long titles are over what a publication outline may hold.
        val lines = 10_000
        val text = buildString {
            append("第1章 開始\n")
            repeat(lines) { append("行\n") }
            append("第2章 繼續\n").append("內文。\n".repeat(100))
            append("第3章 結束\n").append("內文。\n".repeat(100))
        }
        val lineStarts = text.indices.filter { it == 0 || text[it - 1] == '\n' }.take(lines)
        val huge = TextSplitPlan(
            detectorVersion = 1,
            chapters = lineStarts.map { TextSplitChapter(it, "章".repeat(200), TextSplitChapterKind.HEADING) },
            userAdjusted = true,
        )
        withManager { manager, repository, foundation ->
            val asked = mutableListOf<LocalTextSplitQuestion>()
            val imported = manager.importLocalDocuments(
                listOf(txt("story.txt", text)),
                chooseTextSplit = { question ->
                    asked += question
                    if (asked.size == 1) {
                        huge.toLocalTextSplitChoice()
                    } else {
                        TextSplitEditor(question).let { it.view(TextSplitEdits().withMode(TextSplitMode.WholeBook)) }
                            .plan().toLocalTextSplitChoice()
                    }
                },
            ).single()

            assertEquals(listOf(false, true), asked.map { it.previousPlanTooLarge })
            assertEquals(0, foundation.blobStore.pendingReceiptCount)
            assertEquals(1, foundation.publications.all().single().units.size, "the whole book, as the user then chose")
            assertEquals(1, repository.currentSnapshot.chapters.count { it.mangaId == imported.mangaId })
        }
    }

    @Test
    fun aPlanThatIsNotValidFailsTheImportWithoutWritingAnything() = runTest {
        withManager { manager, repository, foundation ->
            assertFailsWith<LocalContentImportException> {
                manager.importLocalDocuments(
                    listOf(txt("story.txt", book(3))),
                    chooseTextSplit = { LocalTextSplitChoice("not json") },
                )
            }
            assertTrue(foundation.publications.all().isEmpty())
            assertEquals(0, foundation.blobStore.count)
            assertTrue(repository.currentSnapshot.mangas.isEmpty())
        }
    }

    @Test
    fun theDecodedTextIsKeptFromTheQuestionToItsAnswer() = runTest {
        withFoundation { foundation ->
            val controller = LocalTypedContentController(foundation, null, { 1 })
            val document = txt("story.txt", book(3))
            val cache = LocalResolvedTextCache()

            val asked = assertFailsWith<LocalTextSplitChoiceRequired> {
                controller.prepare(document, splitByDefault = true, splitRequest = LocalTextSplitRequest(ask = true, textCache = cache))
            }
            assertEquals(1, cache.resolutions)
            assertEquals(0, foundation.blobStore.count, "nothing was staged to ask")
            assertEquals(0, foundation.blobStore.pendingReceiptCount)
            assertTrue(foundation.rightsGrants.all().isEmpty())

            val plan = TextSplitEditor(asked.question).view().plan()
            val prepared = controller.prepare(
                document,
                splitPlan = plan,
                splitByDefault = true,
                splitRequest = LocalTextSplitRequest(textCache = cache),
            )
            assertTrue(prepared.commit())
            assertEquals(1, cache.resolutions, "the answer did not decode again")
            assertEquals(4, prepared.content.chapters.size)
        }
    }

    private suspend fun withManager(
        block: suspend (LocalContentManager, ShinsouRepository, ContentFoundationRuntime) -> Unit,
    ) = withFoundation { foundation ->
        val repository = ShinsouRepository()
        block(
            LocalContentManager(repository, PreviewNoFiles(), contentFoundation = foundation, chapterNaming = naming),
            repository,
            foundation,
        )
    }

    private suspend fun withFoundation(block: suspend (ContentFoundationRuntime) -> Unit) {
        val database = Files.createTempFile("shinsou-split-preview", ".sqlite")
        val driver = JdbcSqliteDriver("jdbc:sqlite:${database.toAbsolutePath()}")
        try {
            block(ContentFoundationRuntime(driver, syncModeProvider = { ContentSyncMode.V2_ACTIVE }))
        } finally {
            driver.close()
            Files.deleteIfExists(database)
        }
    }
}

private class PreviewNoFiles : AppFileSystem {
    override suspend fun write(relativePath: String, bytes: ByteArray) = Unit
    override suspend fun read(relativePath: String): ByteArray? = null
    override suspend fun exists(relativePath: String): Boolean = false
    override suspend fun delete(relativePath: String): Boolean = false
    override suspend fun deleteTree(relativeDirectory: String): Boolean = false
    override suspend fun list(relativeDirectory: String): List<String> = emptyList()
    override fun uri(relativePath: String): String = "memory://$relativePath"
}
