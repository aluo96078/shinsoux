package dev.shinsou.kmp.local

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.shinsou.kmp.content.ContentFoundationRuntime
import dev.shinsou.kmp.content.acquisition.BoundedEpubArchiveExtractor
import dev.shinsou.kmp.content.acquisition.DecodedText
import dev.shinsou.kmp.content.acquisition.LocalContentFormat
import dev.shinsou.kmp.content.acquisition.SourceTextEncoding
import dev.shinsou.kmp.content.acquisition.TextSplitChapter
import dev.shinsou.kmp.content.acquisition.TextSplitChapterKind
import dev.shinsou.kmp.content.acquisition.TextSplitPlan
import dev.shinsou.kmp.content.acquisition.epubTextBaseImportId
import dev.shinsou.kmp.content.transaction.ContentCommitBatch
import dev.shinsou.kmp.content.transaction.ContentCommitSemantics
import dev.shinsou.kmp.content.transaction.ContentPublicationMutation
import dev.shinsou.kmp.content.transaction.ContentRightsGrantMutation
import dev.shinsou.kmp.content.transaction.ContentSyncMode
import dev.shinsou.kmp.content.transaction.LegacyOutboxDraft
import dev.shinsou.kmp.contract.LocalEpubReadingClass
import dev.shinsou.kmp.crypto.Sha256
import dev.shinsou.kmp.data.SnapshotChange
import dev.shinsou.kmp.data.SnapshotReplacementOrigin
import dev.shinsou.kmp.domain.model.AcquisitionAvailability
import java.io.ByteArrayOutputStream
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import dev.shinsou.kmp.contract.LocalTextEncoding
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import dev.shinsou.kmp.contract.ImportedDocument
import dev.shinsou.kmp.contract.LocalBatchImportLog
import dev.shinsou.kmp.contract.LocalImportSkipReason
import dev.shinsou.kmp.contract.LocalTextSplitChoice
import dev.shinsou.kmp.contract.LocalTextSplitQuestion
import dev.shinsou.kmp.data.ShinsouRepository
import dev.shinsou.kmp.domain.model.AcquisitionOrigin
import dev.shinsou.kmp.files.DesktopAppFileSystem
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/**
 * docs/architecture/0011 section 8.11: a batch asks about the split of each TXT and EPUB as a single import does, one after another; "the rest
 * automatically" stops the questions (an EPUB still becomes rich text); cancelling a preview skips only that book. Synthetic content only.
 */
class LocalBatchSplitQuestionsTest {
    private class Env(
        val manager: LocalContentManager,
        val repository: ShinsouRepository,
        val foundation: ContentFoundationRuntime,
        val driver: JdbcSqliteDriver,
        val root: java.nio.file.Path,
    )

    private suspend fun <T> withEnv(
        legacyTextLimitBytes: Long? = null,
        /** False: the content store keeps its blobs in the database and has no scratch directory ([ContentFoundationRuntime.importScratch]). */
        blobDirectory: Boolean = true,
        syncedSources: () -> List<dev.shinsou.kmp.content.acquisition.SyncedLocalSource> = { emptyList() },
        block: suspend (Env) -> T,
    ): T {
        val root = Files.createTempDirectory("shinsou-batch-split")
        val driver = JdbcSqliteDriver("jdbc:sqlite:${root.resolve("content.sqlite").toAbsolutePath()}")
        try {
            val foundation = ContentFoundationRuntime(
                driver,
                contentBlobDirectoryPath = if (blobDirectory) root.resolve("content-blobs").toString() else null,
                syncModeProvider = { ContentSyncMode.V2_ACTIVE },
            )
            val repository = ShinsouRepository()
            val manager = LocalContentManager(
                repository,
                DesktopAppFileSystem(root.resolve("files")),
                contentFoundation = foundation,
                epubArchiveExtractor = BoundedEpubArchiveExtractor(),
                chapterNaming = LocalChapterNaming(beginning = { "開頭" }, part = { "第${it}部分" }),
                legacyTextLimitBytes = legacyTextLimitBytes ?: dev.shinsou.kmp.content.acquisition.LEGACY_TEXT_LIMIT_BYTES,
                syncedSources = syncedSources,
            )
            return block(Env(manager, repository, foundation, driver, root))
        } finally {
            driver.close()
            root.toFile().deleteRecursively()
        }
    }

    private fun accept(question: LocalTextSplitQuestion): LocalTextSplitChoice = TextSplitEditor(question).view().plan().toLocalTextSplitChoice()

    private fun txt(name: String, seed: Int) = ImportedDocument(name, LocalZipBooksImportTest.novel(seed).encodeToByteArray())

    private fun epub(name: String, seed: Int) = ImportedDocument(name, LocalZipBooksImportTest.epub("書$seed", seed, chapters = 4))

    private suspend fun Env.batch(
        vararg documents: ImportedDocument,
        choose: (suspend (LocalTextSplitQuestion) -> LocalTextSplitChoice?)?,
    ): LocalBatchImportLog = LocalBatchImportLog().also { manager.importLocalBatch(documents.toList(), it, chooseTextSplit = choose) }

    private fun Env.origins() = foundation.publications.all().map { it.acquisitions.single().origin }

    @Test
    fun twoTextsAndAnEpubAreAskedInOrderAndTheQuestionsOfABatchOfferTheRest() = runTest {
        withEnv { env ->
            val asked = mutableListOf<LocalTextSplitQuestion>()
            val log = env.batch(txt("a1.txt", 1), txt("a2.txt", 2), epub("b.epub", 3)) { question ->
                asked += question
                accept(question)
            }

            assertEquals(3, asked.size)
            assertEquals(listOf("a1", "a2"), asked.take(2).map { it.documentName.removeSuffix(".txt") })
            assertTrue(asked.all { it.offersApplyToRest })
            assertTrue(asked[2].offersEpubLayout, "the EPUB is offered as text")
            assertEquals(3, log.imported.size)
            // The EPUB was imported as rich text (a text book), the TXTs as texts.
            assertEquals(listOf(AcquisitionOrigin.LocalText), env.origins().distinct())
        }
    }

    @Test
    fun theRestAutomaticallyStopsTheQuestionsAndTheLaterEpubIsStillRichText() = runTest {
        withEnv { env ->
            var asked = 0
            val log = env.batch(txt("a1.txt", 1), txt("a2.txt", 2), epub("b.epub", 3), txt("c.txt", 4)) { question ->
                asked++
                accept(question).copy(applyToRest = true)
            }

            assertEquals(1, asked)
            assertEquals(4, log.imported.size)
            assertEquals(emptyList(), log.failed.map { it.name to it.error.message })
            // The EPUB of the rest is rich text, not an EPUB in its layout, and the TXTs of the rest are cut by their chapters.
            assertEquals(listOf(AcquisitionOrigin.LocalText), env.origins().distinct())
            val second = log.imported.first { it.title == "a2" }
            assertTrue(env.repository.currentSnapshot.chapters.count { it.mangaId == second.mangaId } > 1)
        }
    }

    @Test
    fun cancellingOnePreviewSkipsOnlyThatBook() = runTest {
        withEnv { env ->
            val log = env.batch(txt("a1.txt", 1), txt("a2.txt", 2), txt("a3.txt", 3)) { question ->
                if (question.documentName == "a2.txt") null else accept(question)
            }

            assertEquals(listOf("a1", "a3"), log.imported.map { it.title }.sorted())
            assertEquals(listOf("a2.txt" to LocalImportSkipReason.USER_SKIPPED), log.skipped.map { it.name to it.reason })
            assertEquals(emptyList(), log.failed)
            assertEquals(2, env.repository.library().size)
            assertEquals(2, env.foundation.publications.all().size)
        }
    }

    @Test
    fun theBooksInsideAZipAreAskedToo() = runTest {
        withEnv { env ->
            val archive = LocalZipBooksImportTest.zip(
                "x/一.txt" to LocalZipBooksImportTest.novel(1).encodeToByteArray(),
                "x/二.epub" to LocalZipBooksImportTest.epub("書二", 2, chapters = 4),
            )
            val asked = mutableListOf<String>()
            val log = env.batch(ImportedDocument("包.zip", archive)) { question ->
                asked += question.documentName
                accept(question)
            }

            assertEquals(2, asked.size)
            assertEquals(2, log.imported.size)
            assertEquals(listOf(AcquisitionOrigin.LocalText), env.origins().distinct())
        }
    }

    @Test
    fun withoutAnAskerABatchStaysAsItWas() = runTest {
        withEnv { env ->
            val log = env.batch(txt("a1.txt", 1), epub("b.epub", 3), choose = null)

            assertEquals(2, log.imported.size)
            assertEquals(setOf(AcquisitionOrigin.LocalText, AcquisitionOrigin.LocalEpub), env.origins().toSet())
        }
    }

    @Test
    fun aBookTheLibraryHoldsIsReusedUnaskedAndNotDuplicated() = runTest {
        withEnv { env ->
            val book = LocalZipBooksImportTest.epub("書三", 3, chapters = 4)
            val text = LocalZipBooksImportTest.novel(1).encodeToByteArray()
            val first = env.batch(ImportedDocument("a.txt", text), ImportedDocument("b.epub", book)) { accept(it) }
            val publications = env.foundation.publications.all().size

            val asked = mutableListOf<String>()
            val second = env.batch(ImportedDocument("a.txt", text), ImportedDocument("b.epub", book)) { question ->
                asked += question.documentName
                accept(question)
            }

            assertEquals(emptyList(), asked)
            assertEquals(publications, env.foundation.publications.all().size)
            assertEquals(2, env.repository.library().size)
            assertEquals(first.imported.map { it.mangaId }.sorted(), second.imported.map { it.mangaId }.sorted())
        }
    }

    @Test
    fun aSingleImportKeepsCancellingTheWholeImport() = runTest {
        withEnv { env ->
            val imported = env.manager.importLocalDocuments(listOf(txt("a1.txt", 1)), chooseTextSplit = { null })

            assertTrue(imported.isEmpty())
            assertTrue(env.foundation.publications.all().isEmpty())
        }
    }

    // ---- Review fixes (docs/reports/0013 section 9.K) ----

    /** The default plan the user applied to the rest does not fit the store: that book is asked again, and the rest is not decided yet (review #1). */
    @Test
    fun aRestAnswerWhoseDefaultPlanDoesNotFitDecidesNothingUntilTheBookIsIn() = runTest {
        withEnv { env ->
            val lines = 10_000
            val text = buildString {
                append("第1章 開始\n")
                repeat(lines) { append("行\n") }
                append("第2章 繼續\n").append("內文。\n".repeat(100))
            }
            val lineStarts = text.indices.filter { it == 0 || text[it - 1] == '\n' }.take(lines)
            val huge = TextSplitPlan(1, lineStarts.map { TextSplitChapter(it, "章".repeat(200), TextSplitChapterKind.HEADING) }, userAdjusted = true)
            val asked = mutableListOf<Pair<String, Boolean>>()
            val log = env.batch(ImportedDocument("a1.txt", text.encodeToByteArray()), txt("a2.txt", 2), txt("a3.txt", 3)) { question ->
                asked += question.documentName to question.previousPlanTooLarge
                when (asked.size) {
                    1 -> huge.toLocalTextSplitChoice().copy(applyToRest = true)
                    // The same book again: the user reads it whole, and does not say the rest.
                    2 -> TextSplitEditor(question).let { it.view(TextSplitEdits().withMode(TextSplitMode.WholeBook)) }.plan().toLocalTextSplitChoice()
                    else -> accept(question).copy(applyToRest = true)
                }
            }

            assertEquals(listOf("a1.txt" to false, "a1.txt" to true, "a2.txt" to false), asked)
            assertEquals(emptyList(), log.failed.map { it.name to it.error.message })
            assertEquals(3, log.imported.size, "the third book is the rest: imported unasked")
            val first = log.imported.first { it.title == "a1" }
            assertEquals(1, env.repository.currentSnapshot.chapters.count { it.mangaId == first.mangaId }, "the whole book, as the user then chose")
        }
    }

    /** A book of the batch that has to keep its layout offers the rest too, and the later EPUB that can be read as text is then rich text unasked (review #4). */
    @Test
    fun aLayoutRequiredEpubCanAnswerForTheRestAndTheNextConvertibleEpubIsRichTextUnasked() = runTest {
        withEnv { env ->
            val asked = mutableListOf<LocalTextSplitQuestion>()
            val log = env.batch(ImportedDocument("a.epub", fixedLayoutEpub("固定", 1)), epub("b.epub", 2)) { question ->
                asked += question
                LocalTextSplitChoice(planJson = "", keepEpubLayout = true, applyToRest = true)
            }

            assertEquals(1, asked.size)
            assertEquals(LocalEpubReadingClass.LAYOUT_REQUIRED, asked.single().readingClass)
            assertTrue(asked.single().offersApplyToRest)
            assertEquals(emptyList(), log.failed.map { it.name to it.error.message })
            assertEquals(2, log.imported.size)
            assertEquals(setOf(AcquisitionOrigin.LocalEpub, AcquisitionOrigin.LocalText), env.origins().toSet())
        }
    }

    /** While the user is asked, the import lock is free: another import goes through, and the book is still imported after the answer (review #3). */
    @Test
    fun theImportLockIsFreeWhileABatchQuestionIsPending() = runTest {
        withEnv { env ->
            var otherImported = 0
            val log = env.batch(txt("a1.txt", 1), txt("a2.txt", 2)) { question ->
                if (question.documentName == "a1.txt") {
                    // Would wait for ever on the lock if the batch held it while it waits for this answer.
                    withContext(Dispatchers.Default) {
                        withTimeout(30.seconds) { otherImported = env.manager.importLocalDocuments(listOf(txt("x.txt", 9))).size }
                    }
                }
                accept(question)
            }

            assertEquals(1, otherImported)
            assertEquals(emptyList(), log.failed.map { it.name to it.error.message })
            assertEquals(listOf("a1", "a2"), log.imported.map { it.title }.sorted())
            assertEquals(3, env.repository.library().size)
        }
    }

    @Test
    fun theImportLockIsFreeWhileASingleImportQuestionIsPending() = runTest {
        withEnv { env ->
            var otherImported = 0
            val imported = env.manager.importLocalDocuments(listOf(txt("a1.txt", 1)), chooseTextSplit = { question ->
                withContext(Dispatchers.Default) {
                    withTimeout(30.seconds) { otherImported = env.manager.importLocalDocuments(listOf(txt("x.txt", 9))).size }
                }
                accept(question)
            })

            assertEquals(1, otherImported)
            assertEquals(1, imported.size)
            assertEquals(2, env.repository.library().size)
        }
    }

    // The plain text of an earlier version whose body is lost (review #2).

    private val epubBytes = LocalZipBooksImportTest.epub("外傳", 5, chapters = 4)

    /** The plain text an earlier version made of [epubBytes] (its identity is that of the file), restored as a metadata-only backup does: no body. */
    private suspend fun Env.holdBodilessPlainText(bytes: ByteArray = epubBytes) {
        stagePlainTextOf(bytes)
        restoreWithoutBodies()
    }

    /** The plain text an earlier version made of the EPUB [bytes], in the library with its body. */
    private suspend fun Env.stagePlainTextOf(bytes: ByteArray) {
        val controller = LocalTypedContentController(foundation, BoundedEpubArchiveExtractor(), { 1 })
        val base = epubTextBaseImportId(Sha256.hex(bytes))
        val body = "第1章 起\n" + "內文。\n".repeat(50) + "第2章 承\n" + "內文。\n".repeat(50)
        val input = LocalTypedContentController.StagingInput(
            document = null,
            format = LocalContentFormat.PLAIN_TEXT,
            digest = "",
            textBytes = ByteArray(0),
            resolvedText = ResolvedText(base, DecodedText(body, SourceTextEncoding.UTF_8, hadByteOrderMark = false), emptyList()),
            fileImportId = base,
            syncContentBodies = false,
            cancellationCheckpoint = {},
            titleOverride = "外傳",
        )
        manager.importIntoLibrary(LibraryWrites({ it() }, mutableListOf())) { controller.stage(input, null) }
    }

    /** What a restore of a metadata-only backup does: every title the store holds stays, without its body. */
    private suspend fun Env.restoreWithoutBodies() {
        val publications = foundation.publications.all()
        val grants = foundation.rightsGrants.all()
        val journal = ShinsouRepository()
        journal.commitSnapshotMutationAtomically(journal.currentSnapshot, SnapshotReplacementOrigin.DIRECT, SnapshotChange.EDIT) { _, _, commitSyncJournal ->
            commitSyncJournal()
            foundation.transactions.commit(
                ContentCommitBatch<LegacyOutboxDraft>(
                    commitId = "test-restore-plain-text-without-body",
                    publications = publications.map { publication ->
                        ContentPublicationMutation(publication.copy(acquisitions = publication.acquisitions.map { it.copy(availability = AcquisitionAvailability.PARTIAL) }))
                    },
                    rightsGrants = grants.map(::ContentRightsGrantMutation),
                    semantics = ContentCommitSemantics.REPLACE_PORTABLE_GRAPH,
                ),
            )
        }
        foundation.replaceRuntimeRightsWithDurableState()
    }

    private fun reasonOf(error: Throwable) = (error as? LocalContentImportException)?.reason

    @Test
    fun aBatchRefusesTheFileWhoseOnlyTitleIsAPlainTextWithoutItsBodyAndGoesOn() = runTest {
        withEnv { env ->
            env.holdBodilessPlainText()
            val publications = env.foundation.publications.all()
            assertEquals(listOf(AcquisitionAvailability.PARTIAL), publications.map { it.acquisitions.single().availability })

            val asked = mutableListOf<String>()
            val log = env.batch(txt("a1.txt", 1), ImportedDocument("b.epub", epubBytes), txt("c.txt", 3)) { question ->
                asked += question.documentName
                // The first answer is for the rest: the refused book must not be upgraded or made again by it.
                accept(question).copy(applyToRest = question.documentName == "a1.txt")
            }

            assertEquals(listOf("a1.txt"), asked)
            assertEquals(listOf("b.epub"), log.failed.map { it.name })
            assertEquals(LocalImportFailureReason.HELD_BODY_MISSING, reasonOf(log.failed.single().error))
            assertEquals(listOf("a1", "c"), log.imported.map { it.title }.sorted())
            // The bodiless title is still alone for the file: no second title, no upgrade.
            assertEquals(publications.size + 2, env.foundation.publications.all().size)
            assertEquals(1, env.foundation.publications.all().count { it.key == publications.single().key })
            assertEquals(AcquisitionAvailability.PARTIAL, env.foundation.publications.find(publications.single().key)!!.acquisitions.single().availability)
        }
    }

    @Test
    fun aBatchWithNobodyToAskAndASingleImportRefuseItToo() = runTest {
        withEnv { env ->
            env.holdBodilessPlainText()
            val count = env.foundation.publications.all().size

            val log = env.batch(ImportedDocument("b.epub", epubBytes), choose = null)
            assertEquals(LocalImportFailureReason.HELD_BODY_MISSING, reasonOf(log.failed.single().error))

            val failure = assertFailsWith<LocalContentImportException> {
                env.manager.importLocalDocuments(listOf(ImportedDocument("b.epub", epubBytes)), chooseTextSplit = { accept(it) })
            }
            assertEquals(LocalImportFailureReason.HELD_BODY_MISSING, failure.reason)
            assertEquals(count, env.foundation.publications.all().size)
        }
    }

    // ---- docs/reports/0013 section 9.L ----

    /** The default plan with its second chapter merged into the first: another plan than the one a plain "Import" answers. */
    private fun mergedPlan(question: LocalTextSplitQuestion): LocalTextSplitChoice {
        val editor = TextSplitEditor(question)
        return editor.view(editor.view(TextSplitEdits()).withChecked(1, false)).plan().toLocalTextSplitChoice()
    }

    /** Runs [block] on another thread while the import that waits for an answer holds no lock: another import, a restore. */
    private suspend fun <T> whileAsked(block: suspend () -> T): T = withContext(Dispatchers.Default) { withTimeout(30.seconds) { block() } }

    private suspend fun assertOneTitleOfTheFile(env: Env, mangaIds: List<Long>) {
        assertEquals(1, env.foundation.publications.all().size, "no second title was made of the file")
        assertEquals(1, env.repository.library().size)
        assertEquals(env.repository.library().single().manga.id, mangaIds.single())
    }

    /** 1: another import of the same TXT, cut another way, finishes while a single import's preview is open: the answer is asked again against it, and no second title is made. */
    @Test
    fun aSingleImportAskedWhileAnotherImportMadeTheSameTextIsAskedAgainAndMakesNoSecondTitle() = runTest {
        withEnv { env ->
            val asked = mutableListOf<LocalTextSplitQuestion>()
            val imported = env.manager.importLocalDocuments(listOf(txt("a.txt", 1)), chooseTextSplit = { question ->
                asked += question
                if (asked.size == 1) {
                    whileAsked { env.manager.importLocalDocuments(listOf(txt("a.txt", 1)), chooseTextSplit = { mergedPlan(it) }) }
                }
                accept(question)
            })

            assertEquals(2, asked.size, "the first answer was given against a library that no longer is")
            assertNull(asked[0].storedPlanJson)
            assertNotNull(asked[1].storedPlanJson, "the second question offers the title the other import made")
            assertOneTitleOfTheFile(env, imported.map { it.mangaId })
        }
    }

    @Test
    fun aBatchReusesTheTitleAnotherImportMadeOfTheSameTextWhileItWasAskedWithoutAskingAgain() = runTest {
        withEnv { env ->
            val asked = mutableListOf<String>()
            val log = env.batch(txt("a.txt", 1)) { question ->
                asked += question.documentName
                if (asked.size == 1) {
                    whileAsked { env.manager.importLocalDocuments(listOf(txt("a.txt", 1)), chooseTextSplit = { mergedPlan(it) }) }
                }
                accept(question)
            }

            assertEquals(listOf("a.txt"), asked, "the title the library holds now is the answer")
            assertEquals(emptyList(), log.failed.map { it.name to it.error.message })
            assertOneTitleOfTheFile(env, log.imported.map { it.mangaId })
        }
    }

    @Test
    fun theSameHoldsForATextTooLargeToHold() = runTest {
        withEnv(legacyTextLimitBytes = 2_000) { env ->
            val asked = mutableListOf<LocalTextSplitQuestion>()
            val imported = env.manager.importLocalDocuments(listOf(txt("a.txt", 1)), chooseTextSplit = { question ->
                asked += question
                if (asked.size == 1) {
                    assertTrue(question.largeText, "the text takes the large route")
                    whileAsked { env.manager.importLocalDocuments(listOf(txt("a.txt", 1)), chooseTextSplit = { mergedPlan(it) }) }
                }
                accept(question)
            })

            assertEquals(2, asked.size)
            assertOneTitleOfTheFile(env, imported.map { it.mangaId })
        }
    }

    /** 1, EPUB: a rich title brought back without its body while the question was open is given its body by its own plan, not made again by the plan answered. */
    @Test
    fun aRichTitleRestoredWithoutItsBodyWhileTheQuestionWaitsIsRefilledNotMadeAgain() = runTest {
        withEnv { env ->
            val asked = mutableListOf<LocalTextSplitQuestion>()
            val imported = env.manager.importLocalDocuments(listOf(ImportedDocument("b.epub", epubBytes)), chooseTextSplit = { question ->
                asked += question
                if (asked.size == 1) {
                    whileAsked {
                        env.manager.importLocalDocuments(listOf(ImportedDocument("b.epub", epubBytes)), chooseTextSplit = { mergedPlan(it) })
                        env.restoreWithoutBodies()
                    }
                }
                accept(question)
            })

            assertEquals(1, asked.size, "the title held now is refilled by its own plan: nobody is asked about it")
            assertEquals(listOf(AcquisitionAvailability.AVAILABLE), env.foundation.publications.all().map { it.acquisitions.single().availability })
            assertOneTitleOfTheFile(env, imported.map { it.mangaId })
        }
    }

    /** 2: a held EPUB converted to rich text whose plan does not fit is taken back alone: the TXT an earlier file of the same import wrote stays. */
    @Test
    fun aConversionWhosePlanDoesNotFitLeavesTheTextAnEarlierFileOfTheImportWrote() = runTest {
        withEnv { env ->
            val book = paragraphEpub("長篇", 7, paragraphs = 12_000)
            env.manager.importLocalDocuments(listOf(ImportedDocument("b.epub", book)), chooseTextSplit = { LocalTextSplitChoice("", keepEpubLayout = true) })
            assertEquals(listOf(AcquisitionOrigin.LocalEpub), env.origins())
            val huge = env.hugePlanOf(book)

            val asked = mutableListOf<Pair<String, Boolean>>()
            val imported = env.manager.importLocalDocuments(listOf(txt("a.txt", 1), ImportedDocument("b.epub", book)), chooseTextSplit = { question ->
                asked += question.documentName to question.previousPlanTooLarge
                if (question.documentName == "b.epub" && !question.previousPlanTooLarge) huge else accept(question)
            })

            assertEquals(listOf("a.txt" to false, "b.epub" to false, "b.epub" to true), asked)
            assertEquals(listOf("a", "長篇"), env.repository.library().map { it.manga.title }.sorted(), "the text stays, and the EPUB became rich text")
            assertEquals(listOf("a", "長篇"), imported.map { it.title }.sorted(), "and both are reported")
        }
    }

    @Test
    fun anImportThatFailsForGoodTakesBackEverythingItWroteAndTheEpubStaysAsItWas() = runTest {
        withEnv { env ->
            val book = paragraphEpub("長篇", 7, paragraphs = 12_000)
            env.manager.importLocalDocuments(listOf(ImportedDocument("b.epub", book)), chooseTextSplit = { LocalTextSplitChoice("", keepEpubLayout = true) })
            val huge = env.hugePlanOf(book)

            val failure = assertFailsWith<LocalContentImportException> {
                env.manager.importLocalDocuments(listOf(txt("a.txt", 1), ImportedDocument("b.epub", book)), chooseTextSplit = { question ->
                    if (question.documentName == "b.epub") huge else accept(question)
                })
            }

            assertEquals(LocalImportFailureReason.FILE_TOO_LARGE, failure.reason)
            assertEquals(listOf("長篇"), env.repository.library().map { it.manga.title }, "the text was rolled back with the rest, the EPUB is as it was")
            assertEquals(1, env.repository.library().count { it.manga.favorite })
        }
    }

    /** The plan of the rich text of [book] that cuts it at every line and does not fit the library. */
    private fun Env.hugePlanOf(book: ByteArray): LocalTextSplitChoice {
        val controller = LocalTypedContentController(foundation, BoundedEpubArchiveExtractor(), { 1 })
        val document = ImportedDocument("b.epub", book)
        val probe = controller.probes.probe(EpubProbeSource(document.asEpubArchiveSource {}, Sha256.hex(book), "x", "b") {})
        val text = (probe.analysis as dev.shinsou.kmp.content.acquisition.EpubReadingAnalysis.Readable).book.text
        val starts = text.indices.filter { (it == 0 || text[it - 1] == '\n') && text[it] != '\n' }
        return TextSplitPlan(1, starts.take(dev.shinsou.kmp.content.acquisition.MAX_TEXT_SPLIT_CHAPTERS).mapIndexed { index, start ->
            TextSplitChapter(if (index == 0) 0 else start, "章".repeat(200), TextSplitChapterKind.HEADING)
        }, userAdjusted = true).toLocalTextSplitChoice()
    }

    /** 3(a): a book that has to keep its layout is not offered it (and imported as a second title) when the library holds only a plain text of an earlier version, without its body. */
    @Test
    fun aLayoutRequiredEpubWhoseOnlyHeldVersionIsABodilessPlainTextIsRefusedBeforeTheLayoutPrompt() = runTest {
        withEnv { env ->
            val scripted = scriptedEpub("腳本", 6)
            // Control: without that text the very same book is asked about as one that needs its layout.
            val control = mutableListOf<LocalTextSplitQuestion>()
            withEnv { fresh ->
                fresh.manager.importLocalDocuments(listOf(ImportedDocument("s.epub", scripted)), chooseTextSplit = { question ->
                    control += question
                    LocalTextSplitChoice("", keepEpubLayout = true)
                })
            }
            assertEquals(LocalEpubReadingClass.LAYOUT_REQUIRED, control.single().readingClass)

            env.holdBodilessPlainText(scripted)
            val count = env.foundation.publications.all().size
            val asked = mutableListOf<String>()
            val failure = assertFailsWith<LocalContentImportException> {
                env.manager.importLocalDocuments(listOf(ImportedDocument("s.epub", scripted)), chooseTextSplit = { question ->
                    asked += question.documentName
                    LocalTextSplitChoice("", keepEpubLayout = true)
                })
            }

            assertEquals(LocalImportFailureReason.HELD_BODY_MISSING, failure.reason)
            assertEquals(emptyList(), asked, "nobody is asked before the file is refused")
            assertEquals(count, env.foundation.publications.all().size, "no second title beside the bodiless text")
        }
    }

    /** The EPUB [epubBytes] held as a rich text and as the plain text of an earlier version, both restored without their body. */
    private suspend fun Env.holdBodilessRichAndPlainText() {
        manager.importLocalDocuments(listOf(ImportedDocument("b.epub", epubBytes)), chooseTextSplit = { accept(it) })
        stagePlainTextOf(epubBytes)
        restoreWithoutBodies()
        assertEquals(listOf(AcquisitionAvailability.PARTIAL, AcquisitionAvailability.PARTIAL), foundation.publications.all().map { it.acquisitions.single().availability })
    }

    /** One of the two gets its body, the refillable rich text; the plain text of an earlier version stays as it is, and nothing new is made. */
    private fun Env.assertOnlyTheRichTextWasRefilled(held: Int) {
        val titles = foundation.publications.all()
        assertEquals(held, titles.size)
        assertEquals(listOf(AcquisitionAvailability.AVAILABLE, AcquisitionAvailability.PARTIAL), titles.map { it.acquisitions.single().availability }.sortedBy { it.name })
        val plainKey = LocalTypedContentController(foundation, null, { 1 }).publicationKeyFor(epubTextBaseImportId(Sha256.hex(epubBytes)))
        val plain = foundation.publications.find(plainKey)
        assertEquals(AcquisitionAvailability.PARTIAL, plain!!.acquisitions.single().availability)
    }

    /** 3(b), batch: a bodiless plain text beside a bodiless, refillable rich text is not a reason to refuse: the rich text is given its body by its own plan. */
    @Test
    fun aBatchRefillsTheRichTextOfAFileThatIsAlsoHeldAsABodilessPlainText() = runTest {
        withEnv { env ->
            env.holdBodilessRichAndPlainText()
            val asked = mutableListOf<String>()
            val log = env.batch(ImportedDocument("b.epub", epubBytes)) { question ->
                asked += question.documentName
                accept(question)
            }

            assertEquals(emptyList(), log.failed.map { it.name to it.error.message })
            assertEquals(emptyList(), asked)
            assertEquals(1, log.imported.size)
            env.assertOnlyTheRichTextWasRefilled(held = 2)
        }
    }

    @Test
    fun aSingleImportRefillsTheRichTextOfAFileThatIsAlsoHeldAsABodilessPlainTextWithoutAskingOrUpgrading() = runTest {
        withEnv { env ->
            env.holdBodilessRichAndPlainText()
            val asked = mutableListOf<String>()
            val imported = env.manager.importLocalDocuments(listOf(ImportedDocument("b.epub", epubBytes)), chooseTextSplit = { question ->
                asked += question.documentName
                accept(question)
            })

            assertEquals(emptyList(), asked)
            assertEquals(1, imported.size)
            env.assertOnlyTheRichTextWasRefilled(held = 2)
        }
    }

    /** 4: the rest flag of a book that failed after its write decides nothing: the next book is asked. */
    @Test
    fun aBookThatFailsWhileItsOldReadingIsRemovedDoesNotAnswerForTheRest() = runTest {
        withEnv { env ->
            val big5 = big5Book(1)
            // The first reading of a1 is the wrong one; the batch then reads it right, which replaces it.
            env.manager.importLocalDocuments(
                listOf(ImportedDocument("a1.txt", big5)),
                chooseTextEncoding = { LocalTextEncoding.GB18030 },
                alwaysChooseTextEncoding = true,
            )
            assertEquals(1, env.repository.library().size)

            val asked = mutableListOf<String>()
            var writes = 0
            val log = LocalBatchImportLog()
            env.manager.importLocalBatch(
                listOf(ImportedDocument("a1.txt", big5), ImportedDocument("a2.txt", big5Book(2))),
                log,
                // The first write is the new title of a1 in the other reading, the second takes the old reading out of the library: it fails.
                writeLibrary = { write -> if (++writes == 2) error("the old reading could not be removed") else write() },
                chooseTextEncoding = { LocalTextEncoding.BIG5 },
                alwaysChooseTextEncoding = true,
                chooseTextSplit = { question ->
                    asked += question.documentName
                    accept(question).copy(applyToRest = true)
                },
            )

            assertEquals(listOf("a1.txt"), log.failed.map { it.name })
            assertEquals(listOf("a1.txt", "a2.txt"), asked, "the failed book decided nothing for the rest: a2 is asked")
            // a1's new reading was taken back with the failure: the library still holds the one title it held.
            assertEquals(listOf("a1", "a2"), env.repository.library().map { it.manga.title }.sorted())
        }
    }

    // ---- docs/reports/0013 section 9.M (third review round) ----

    /** 6: "the rest automatically" given with an answer that went stale while it was given decides nothing: the next book is asked. */
    @Test
    fun aRestAnswerThatWentStaleWhileItWasGivenDoesNotSkipTheNextBook() = runTest {
        withEnv { env ->
            val asked = mutableListOf<String>()
            val log = env.batch(txt("a1.txt", 1), txt("a2.txt", 2)) { question ->
                asked += question.documentName
                if (asked.size == 1) {
                    whileAsked { env.manager.importLocalDocuments(listOf(txt("a1.txt", 1)), chooseTextSplit = { mergedPlan(it) }) }
                    accept(question).copy(applyToRest = true)
                } else {
                    accept(question)
                }
            }

            assertEquals(emptyList(), log.failed.map { it.name to it.error.message })
            assertEquals(listOf("a1.txt", "a2.txt"), asked, "the answer for the rest went stale: a2 is asked")
        }
    }

    /** 3: an EPUB answered "keep the layout" against a library another import changed meanwhile is not told, afterwards, that the book needs its layout. */
    @Test
    fun aLayoutAnswerThatWentStaleDoesNotMakeTheNextAttemptThinkTheBookNeedsItsLayout() = runTest {
        withEnv { env ->
            val asked = mutableListOf<LocalTextSplitQuestion>()
            val imported = env.manager.importLocalDocuments(listOf(ImportedDocument("b.epub", epubBytes)), chooseTextSplit = { question ->
                asked += question
                if (asked.size == 1) {
                    whileAsked { env.manager.importLocalDocuments(listOf(ImportedDocument("b.epub", epubBytes)), chooseTextSplit = { accept(it) }) }
                }
                LocalTextSplitChoice("", keepEpubLayout = true)
            })

            assertEquals(listOf(false), asked.map { it.readingClass == LocalEpubReadingClass.LAYOUT_REQUIRED }, "the rich text the other import made is the answer: nothing says the book needs its layout")
            assertEquals(1, imported.size)
            assertEquals(listOf(AcquisitionOrigin.LocalText), env.origins(), "no EPUB layout beside the rich text")
        }
    }

    /** A TXT whose first two chapters are GB18030 and last two Big5: either reading of it finds two chapters, so each reading is a split title of its own. */
    private fun mixedBook(seed: Int): ByteArray {
        fun part(charset: String, chapters: IntRange, title: String) = chapters.joinToString("") { chapter ->
            "第${chapter}章 $title$seed\n" + "body line $chapter of the book $seed, plain words only.\n".repeat(40)
        }.toByteArray(charset(charset))
        val bytes = part("GB18030", 1..2, "标题") + part("Big5", 3..4, "標題")
        // Both readings must be valid, or the decoder falls back to the other one and the two readings are one.
        listOf("GB18030", "Big5").forEach { name ->
            charset(name).newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT).decode(java.nio.ByteBuffer.wrap(bytes))
        }
        return bytes
    }

    private suspend fun Env.importMixedBook(
        encoding: LocalTextEncoding,
        bytes: ByteArray,
        asked: MutableList<LocalTextSplitQuestion> = mutableListOf(),
        answer: (LocalTextSplitQuestion) -> LocalTextSplitChoice = ::accept,
    ) =
        manager.importLocalDocuments(
            listOf(ImportedDocument("m.txt", bytes)),
            chooseTextEncoding = { encoding },
            alwaysChooseTextEncoding = true,
            chooseTextSplit = { question ->
                asked += question
                answer(question)
            },
        )

    /** 2: the same file held as a split title in one encoding, read in the other and the split confirmed: the answer's retry still replaces the old reading. */
    @Test
    fun confirmingTheSplitOfAnotherEncodingStillReplacesTheSplitTitleOfTheFirstOne() = runTest {
        withEnv { env ->
            val bytes = mixedBook(1)
            env.importMixedBook(LocalTextEncoding.GB18030, bytes)
            assertEquals(1, env.repository.library().size)
            assertTrue(env.repository.currentSnapshot.chapters.size > 1, "the first reading is a split title")

            val asked = mutableListOf<LocalTextSplitQuestion>()
            val imported = env.importMixedBook(LocalTextEncoding.BIG5, bytes, asked)

            assertEquals(1, asked.size)
            assertEquals(1, imported.size)
            assertEquals(listOf(imported.single().mangaId), env.repository.library().map { it.manga.id }, "only the new reading is in the library")
        }
    }

    /** 2 (large text): the same on the large route, which shares the lookup. */
    @Test
    fun theSameHoldsForALargeText() = runTest {
        withEnv(legacyTextLimitBytes = 2_000) { env ->
            val bytes = mixedBook(2)
            env.importMixedBook(LocalTextEncoding.GB18030, bytes)
            assertEquals(1, env.repository.library().size)

            val asked = mutableListOf<LocalTextSplitQuestion>()
            val imported = env.importMixedBook(LocalTextEncoding.BIG5, bytes, asked)

            assertEquals(1, asked.size)
            assertTrue(asked.single().largeText)
            assertEquals(listOf(imported.single().mangaId), env.repository.library().map { it.manga.id })
        }
    }

    /** 2: the body of the title the answer was given against is restored away while the question is open: that is another state, and the answer is asked again. */
    @Test
    fun aHeldTextWhoseBodyWasLostWhileTheQuestionWaitsIsAskedAgainAndRefilledNotMadeAgain() = runTest {
        withEnv { env ->
            env.manager.importLocalDocuments(listOf(txt("a.txt", 1)), chooseTextSplit = { accept(it) })
            val asked = mutableListOf<LocalTextSplitQuestion>()
            val imported = env.manager.importLocalDocuments(listOf(txt("a.txt", 1)), chooseTextSplit = { question ->
                asked += question
                if (asked.size == 1) whileAsked { env.restoreWithoutBodies() }
                if (asked.size == 1) mergedPlan(question) else accept(question)
            })

            assertEquals(2, asked.size, "the answer was given against a title that had its body")
            assertEquals(1, imported.size)
            assertEquals(listOf(AcquisitionAvailability.AVAILABLE), env.foundation.publications.all().map { it.acquisitions.single().availability })
        }
    }

    /** 5(b): the plain text of an earlier version (with its body) beside a rich text that lost its body: the rich text is refilled, the upgrade is not offered. */
    @Test
    fun aRichTextWithoutItsBodyIsRefilledWithoutOfferingTheUpgradeOfThePlainTextBesideIt() = runTest {
        withEnv { env ->
            env.manager.importLocalDocuments(listOf(ImportedDocument("b.epub", epubBytes)), chooseTextSplit = { accept(it) })
            env.restoreWithoutBodies()
            env.stagePlainTextOf(epubBytes)
            assertEquals(listOf(AcquisitionAvailability.AVAILABLE, AcquisitionAvailability.PARTIAL), env.foundation.publications.all().map { it.acquisitions.single().availability }.sortedBy { it.name })

            val asked = mutableListOf<LocalTextSplitQuestion>()
            val imported = env.manager.importLocalDocuments(listOf(ImportedDocument("b.epub", epubBytes)), chooseTextSplit = { question ->
                asked += question
                null
            })

            assertEquals(emptyList(), asked.map { it.offersUpgrade to it.documentName }, "nobody is asked: the rich text is refilled by its own plan")
            assertEquals(1, imported.size)
            assertEquals(listOf(AcquisitionAvailability.AVAILABLE, AcquisitionAvailability.AVAILABLE), env.foundation.publications.all().map { it.acquisitions.single().availability })
            assertEquals(2, env.foundation.publications.all().size)
        }
    }

    /** 5(a): a bodiless rich text that can not be read as text just now (no room for its working files) is not given a layout title beside it: the book fails, with its reason. */
    @Test
    fun aBatchThatCannotReadTheBodilessRichTextNowFailsTheBookInsteadOfMakingALayoutTitle() = runTest {
        withEnv { env ->
            env.manager.importLocalDocuments(listOf(ImportedDocument("b.epub", epubBytes)), chooseTextSplit = { accept(it) })
            env.restoreWithoutBodies()
            val count = env.foundation.publications.all().size

            // The same library seen by a device whose scratch space is not there: a book over the legacy size is then read in its layout only.
            val noScratch = ContentFoundationRuntime(env.driver, contentBlobDirectoryPath = null, syncModeProvider = { ContentSyncMode.V2_ACTIVE })
            val tight = LocalContentManager(
                env.repository,
                DesktopAppFileSystem(env.root.resolve("files-tight")),
                contentFoundation = noScratch,
                epubArchiveExtractor = BoundedEpubArchiveExtractor(),
                chapterNaming = LocalChapterNaming(beginning = { "開頭" }, part = { "第${it}部分" }),
                legacyEpubBytes = 1L,
            )
            val log = LocalBatchImportLog().also { tight.importLocalBatch(listOf(ImportedDocument("b.epub", epubBytes)), it, chooseTextSplit = { question -> accept(question) }) }

            assertEquals(listOf("b.epub"), log.failed.map { it.name })
            assertEquals(LocalImportFailureReason.INSUFFICIENT_STORAGE, reasonOf(log.failed.single().error))
            assertEquals(count, env.foundation.publications.all().size, "no second title beside the bodiless rich text")
            assertEquals(emptyList(), log.imported)
        }
    }

    /** 5(c): an EPUB layout held without its body, cut by a plan adjusted to fit the store, is refilled by that plan, not made again by the navigation's. */
    @Test
    fun aLayoutHeldWithoutItsBodyIsRefilledByThePlanItIsStoredWith() = runTest {
        withEnv { env ->
            val book = LocalZipBooksImportTest.epub("長", 9, chapters = 8)
            val tight = LocalContentManager(
                env.repository,
                DesktopAppFileSystem(env.root.resolve("files-tight-budget")),
                contentFoundation = env.foundation,
                epubArchiveExtractor = BoundedEpubArchiveExtractor(),
                chapterNaming = LocalChapterNaming(beginning = { "開頭" }, part = { "第${it}部分" }),
                epubSplitBudget = dev.shinsou.kmp.content.acquisition.EpubSplitBudget(maximumTotalChars = 30_000),
            )
            tight.importLocalDocuments(listOf(ImportedDocument("b.epub", book)), chooseTextSplit = { LocalTextSplitChoice("", keepEpubLayout = true) })
            val held = env.foundation.publications.all().single()
            val storedPlan = dev.shinsou.kmp.content.acquisition.EpubSplitPlan.fromCanonicalJson(checkNotNull(held.acquisitions.single().splitPlanJson))
            assertTrue(storedPlan.chapters.size in 2..7, "the plan was cut down to fit: ${storedPlan.chapters.size} chapters of 8")
            env.restoreWithoutBodies()

            val log = env.batch(ImportedDocument("b.epub", book), choose = { accept(it) })

            assertEquals(emptyList(), log.failed.map { it.name to it.error.message })
            assertEquals(listOf(held.key), env.foundation.publications.all().map { it.key }, "no second title beside the held one")
            assertEquals(AcquisitionAvailability.AVAILABLE, env.foundation.publications.find(held.key)!!.acquisitions.single().availability)
        }
    }

    // ---- docs/reports/0013 section 9.N (fourth review round) ----

    /** A device without scratch space for its working files, over the same library: a book over the legacy size is read in its layout only. */
    private fun Env.otherManager(legacyEpubBytes: Long = 1L, budget: dev.shinsou.kmp.content.acquisition.EpubSplitBudget = dev.shinsou.kmp.content.acquisition.EpubSplitBudget(), scratch: Boolean = false, name: String = "other"): LocalContentManager {
        val foundationOf = if (scratch) foundation else ContentFoundationRuntime(driver, contentBlobDirectoryPath = null, syncModeProvider = { ContentSyncMode.V2_ACTIVE })
        return LocalContentManager(
            repository,
            DesktopAppFileSystem(root.resolve("files-$name")),
            contentFoundation = foundationOf,
            epubArchiveExtractor = BoundedEpubArchiveExtractor(),
            chapterNaming = LocalChapterNaming(beginning = { "開頭" }, part = { "第${it}部分" }),
            legacyEpubBytes = legacyEpubBytes,
            epubSplitBudget = budget,
        )
    }

    /** The EPUB [bytes] held in its layout as the one unit an earlier version made of it, with its body, in the library. */
    private suspend fun Env.stageLayoutOf(bytes: ByteArray) {
        val controller = LocalTypedContentController(foundation, BoundedEpubArchiveExtractor(), { 1 })
        val document = ImportedDocument("b.epub", bytes)
        val digest = Sha256.hex(bytes)
        val input = EpubStagingInput(EpubProbeSource(document.asEpubArchiveSource {}, digest, "local-epub:sha256:$digest", "外傳") {}, syncContentBodies = false, document = document)
        manager.importIntoLibrary(LibraryWrites({ it() }, mutableListOf())) { controller.stageEpub(input, splitByChapters = false, keptUnsplit = null) }
    }

    /** A: a rich text without its body that can not be read now does not fail a book the library also holds as an intact layout: that one is the title. */
    @Test
    fun aBodilessRichTextThatCannotBeReadNowDoesNotFailAFileTheLibraryAlsoHoldsAsAnIntactLayout() = runTest {
        withEnv(blobDirectory = false) { env ->
            env.manager.importLocalDocuments(listOf(ImportedDocument("b.epub", epubBytes)), chooseTextSplit = { accept(it) })
            env.restoreWithoutBodies()
            env.stageLayoutOf(epubBytes)
            val count = env.foundation.publications.all().size
            assertEquals(2, count)

            val log = LocalBatchImportLog().also { env.otherManager(scratch = true).importLocalBatch(listOf(ImportedDocument("b.epub", epubBytes)), it, chooseTextSplit = { question -> accept(question) }) }

            assertEquals(emptyList(), log.failed.map { it.name to it.error.message })
            assertEquals(1, log.imported.size)
            assertEquals(count, env.foundation.publications.all().size, "the layout the library holds is the title: nothing new")
        }
    }

    /** A, bodiless layout: with the rich text and the layout both without bodies, the layout (readable now) is given its body, not the book failed. */
    @Test
    fun aBodilessRichTextThatCannotBeReadNowLeavesABodilessLayoutOfTheFileToBeRefilled() = runTest {
        withEnv(blobDirectory = false) { env ->
            env.manager.importLocalDocuments(listOf(ImportedDocument("b.epub", epubBytes)), chooseTextSplit = { accept(it) })
            env.stageLayoutOf(epubBytes)
            env.restoreWithoutBodies()
            val keys = env.foundation.publications.all().map { it.key }

            val log = LocalBatchImportLog().also { env.otherManager(scratch = true).importLocalBatch(listOf(ImportedDocument("b.epub", epubBytes)), it, chooseTextSplit = { question -> accept(question) }) }

            assertEquals(emptyList(), log.failed.map { it.name to it.error.message })
            assertEquals(keys.toSet(), env.foundation.publications.all().map { it.key }.toSet(), "nothing new beside the held versions")
        }
    }

    private fun Env.txtBase(bytes: ByteArray) = "local-plain_text:sha256:${Sha256.hex(bytes)}"

    private fun Env.keyOf(importId: String) = LocalTypedContentController(foundation, null, { 1 }).publicationKeyFor(importId)

    /** The detected plan with its first chapter renamed: another plan of the same number of chapters, which is a split title of its own. */
    private fun renamedPlan(question: LocalTextSplitQuestion): LocalTextSplitChoice {
        val editor = TextSplitEditor(question)
        return editor.view(editor.view(TextSplitEdits()).withTitle(0, "改名")).plan().toLocalTextSplitChoice()
    }

    /** C: a title the detail page cut again is found by the text it was cut from, not only by the file: read in the other encoding, the file still replaces it. */
    @Test
    fun aTitleCutAgainOnTheDetailPageIsStillReplacedWhenTheFileIsReadInAnotherEncoding() = runTest {
        withEnv { env ->
            val bytes = mixedBook(3)
            val first = env.importMixedBook(LocalTextEncoding.GB18030, bytes).single()
            val question = assertNotNull(env.manager.localTextSplitQuestion(first.mangaId))
            val again = assertNotNull(env.manager.resplitLocalText(first.mangaId, renamedPlan(question)))
            assertEquals(listOf(again.mangaId), env.repository.library().map { it.manga.id }, "the cut again is the only title")

            val imported = env.importMixedBook(LocalTextEncoding.BIG5, bytes)

            assertEquals(listOf(imported.single().mangaId), env.repository.library().map { it.manga.id }, "only the new reading is in the library")
        }
    }

    /** C: several cuts of the one old reading are all replaced, not only the first the lookup finds. */
    @Test
    fun everyCutOfTheOldReadingIsReplacedNotOnlyTheFirst() = runTest {
        withEnv { env ->
            val bytes = mixedBook(4)
            val first = env.importMixedBook(LocalTextEncoding.GB18030, bytes).single()
            val question = assertNotNull(env.manager.localTextSplitQuestion(first.mangaId))
            assertNotNull(env.manager.resplitLocalText(first.mangaId, renamedPlan(question)))
            // The same file, cut yet another way, is a title of its own beside the second.
            env.importMixedBook(LocalTextEncoding.GB18030, bytes, answer = { question ->
                val editor = TextSplitEditor(question)
                editor.view(editor.view(TextSplitEdits()).withTitle(1, "又改")).plan().toLocalTextSplitChoice()
            })
            assertTrue(env.repository.library().size >= 2, "two cuts of the one reading are held: ${env.repository.library().size}")

            val imported = env.importMixedBook(LocalTextEncoding.BIG5, bytes)

            assertEquals(listOf(imported.single().mangaId), env.repository.library().map { it.manga.id })
        }
    }

    /** 1 (fifth review): a book of the very same text that is another file is not "the other reading of this file": it stays in the library. */
    @Test
    fun aBookWhoseTextIsTheSameByChanceButWhichIsAnotherFileIsNotReplacedByAnotherReading() = runTest {
        withEnv { env ->
            val text = (1..4).joinToString("") { chapter -> "第${chapter}章 標題\n" + "內文在這裡繼續，還沒有結束。\n".repeat(30) }
            val utf8 = ImportedDocument("a1.txt", text.encodeToByteArray())
            env.manager.importLocalDocuments(listOf(utf8), chooseTextSplit = { accept(it) })
            assertEquals(listOf("a1"), env.repository.library().map { it.manga.title })

            // Another file whose bytes in Big5 read as that very text; the user reads it as GB18030.
            val other = ImportedDocument("a2.txt", text.toByteArray(charset("Big5")))
            env.manager.importLocalDocuments(
                listOf(other),
                chooseTextEncoding = { LocalTextEncoding.GB18030 },
                alwaysChooseTextEncoding = true,
                chooseTextSplit = { accept(it) },
            )

            assertEquals(listOf("a1", "a2"), env.repository.library().map { it.manga.title }.sorted(), "the independent book is still in the library")
        }
    }

    /** 3 (fifth review): a title hint that goes from none to the text "null" is a change of what sync says. */
    @Test
    fun aTitleHintThatGoesFromNoneToTheTextNullMakesTheAnswerStale() = runTest {
        val bytes = LocalZipBooksImportTest.novel(1).encodeToByteArray()
        var hint: String? = null
        lateinit var envRef: Env
        withEnv(syncedSources = { listOf(relatedSource(envRef, bytes, hint)) }) { env ->
            envRef = env
            val asked = mutableListOf<LocalTextSplitQuestion>()
            val imported = env.manager.importLocalDocuments(listOf(ImportedDocument("a.txt", bytes)), chooseTextSplit = { question ->
                asked += question
                hint = "null"
                accept(question)
            })

            assertEquals(2, asked.size)
            assertEquals(1, imported.size)
        }
    }

    /** D: a held layout cut by a plan the store budget adjusted is the title a confirmed rich text converts, though no navigation key says so: it leaves the library. */
    @Test
    fun aHeldLayoutCutByAnAdjustedPlanIsConvertedWhenTheRichTextIsConfirmed() = runTest {
        withEnv { env ->
            val book = LocalZipBooksImportTest.epub("長", 9, chapters = 8)
            val tight = env.otherManager(budget = dev.shinsou.kmp.content.acquisition.EpubSplitBudget(maximumTotalChars = 30_000), scratch = true, legacyEpubBytes = dev.shinsou.kmp.content.acquisition.LEGACY_EPUB_BODY_BYTES, name = "tight")
            tight.importLocalDocuments(listOf(ImportedDocument("b.epub", book)), chooseTextSplit = { LocalTextSplitChoice("", keepEpubLayout = true) })
            val oldId = env.repository.library().single().manga.id

            val imported = env.manager.importLocalDocuments(listOf(ImportedDocument("b.epub", book)), chooseTextSplit = { accept(it) })

            assertEquals(1, imported.size)
            assertEquals(listOf(imported.single().mangaId), env.repository.library().map { it.manga.id }, "the EPUB was converted: it left the library")
            assertEquals(false, env.repository.manga(oldId)?.favorite)
        }
    }

    /** D: a refill whose plan the store budget adjusts again fails the book with its reason: it would make another title beside the held one. */
    @Test
    fun aRefillThatWouldMakeAnotherTitleFailsTheBookInsteadOfMakingIt() = runTest {
        withEnv { env ->
            val book = LocalZipBooksImportTest.epub("長", 9, chapters = 8)
            val roomy = env.otherManager(budget = dev.shinsou.kmp.content.acquisition.EpubSplitBudget(maximumTotalChars = 30_000), scratch = true, legacyEpubBytes = dev.shinsou.kmp.content.acquisition.LEGACY_EPUB_BODY_BYTES, name = "roomy")
            roomy.importLocalDocuments(listOf(ImportedDocument("b.epub", book)), chooseTextSplit = { LocalTextSplitChoice("", keepEpubLayout = true) })
            env.restoreWithoutBodies()
            val keys = env.foundation.publications.all().map { it.key }
            val tighter = env.otherManager(budget = dev.shinsou.kmp.content.acquisition.EpubSplitBudget(maximumTotalChars = 9_000), scratch = true, legacyEpubBytes = dev.shinsou.kmp.content.acquisition.LEGACY_EPUB_BODY_BYTES, name = "tighter")

            val log = LocalBatchImportLog().also { tighter.importLocalBatch(listOf(ImportedDocument("b.epub", book)), it, chooseTextSplit = { question -> accept(question) }) }

            assertEquals(listOf("b.epub"), log.failed.map { it.name })
            assertEquals(LocalImportFailureReason.HELD_PLAN_CHANGED, reasonOf(log.failed.single().error))
            assertEquals(keys, env.foundation.publications.all().map { it.key }, "no other title beside the held one")
        }
    }

    private fun relatedSource(env: Env, bytes: ByteArray, hint: String?, digest: String = "ab".repeat(32)) = dev.shinsou.kmp.content.acquisition.SyncedLocalSource(
        publicationKey = env.keyOf(env.txtBase(bytes) + "#split-v1:" + digest),
        titleHint = hint,
        planJson = null,
        planDigest = digest,
    )

    /** E: sync news about other books, however often it comes while the preview is open, does not make the answer stale. */
    @Test
    fun syncNewsAboutOtherBooksDoesNotMakeThePreviewAnswerStale() = runTest {
        var sources = emptyList<dev.shinsou.kmp.content.acquisition.SyncedLocalSource>()
        withEnv(syncedSources = { sources }) { env ->
            val asked = mutableListOf<LocalTextSplitQuestion>()
            val imported = env.manager.importLocalDocuments(listOf(txt("a.txt", 1)), chooseTextSplit = { question ->
                asked += question
                // Another, unrelated local book of the account turns up in the list each time the preview is answered.
                sources = sources + dev.shinsou.kmp.content.acquisition.SyncedLocalSource(env.keyOf("local-plain_text:sha256:other-${sources.size}"), null, null, null)
                accept(question)
            })

            assertEquals(1, asked.size, "nothing about this book changed")
            assertEquals(1, imported.size)
        }
    }

    /** E: what sync says about this very book changes (same key, its title hint): the answer was given against the old news, and is asked again. */
    @Test
    fun aChangeInWhatSyncSaysAboutThisBookMakesTheAnswerStale() = runTest {
        val bytes = LocalZipBooksImportTest.novel(1).encodeToByteArray()
        var hint = "A"
        lateinit var envRef: Env
        withEnv(syncedSources = { listOf(relatedSource(envRef, bytes, hint)) }) { env ->
            envRef = env
            val asked = mutableListOf<LocalTextSplitQuestion>()
            val imported = env.manager.importLocalDocuments(listOf(ImportedDocument("a.txt", bytes)), chooseTextSplit = { question ->
                asked += question
                hint = "B"
                accept(question)
            })

            assertEquals(2, asked.size, "the news about this book changed while the first answer was given")
            assertEquals(1, imported.size)
        }
    }

    /** Four chapters in Big5: read the other way (GB18030) it is a book of its own, so each reading is a title of its own. */
    private fun big5Book(seed: Int): ByteArray = (1..4).joinToString("") { chapter ->
        "第${chapter}章 標題$seed\n" + "內文在這裡繼續，還沒有結束$seed。\n".repeat(20)
    }.toByteArray(charset("Big5"))

    /** [bytes] (an EPUB) with each of its entries replaced by [edit]'s result. */
    private fun edited(bytes: ByteArray, edit: (name: String, content: String) -> String): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { out ->
            ZipInputStream(bytes.inputStream()).use { input ->
                while (true) {
                    val entry = input.nextEntry ?: break
                    val content = input.readBytes().let { if (entry.name == "mimetype") it else edit(entry.name, it.decodeToString()).encodeToByteArray() }
                    val copy = ZipEntry(entry.name)
                    if (entry.name == "mimetype") {
                        copy.method = ZipEntry.STORED
                        copy.size = content.size.toLong()
                        copy.compressedSize = content.size.toLong()
                        copy.crc = CRC32().also { it.update(content) }.value
                    }
                    out.putNextEntry(copy)
                    out.write(content)
                    out.closeEntry()
                }
            }
        }
        return output.toByteArray()
    }

    /** An EPUB whose every document is declared scripted: most of its spine is, so it can only be read in its layout. */
    private fun scriptedEpub(title: String, seed: Int): ByteArray = edited(LocalZipBooksImportTest.epub(title, seed, chapters = 4)) { name, content ->
        if (name == "OEBPS/content.opf") content.replace(Regex("""<item id="c(\d+)" """), """<item properties="scripted" id="c$1" """) else content
    }

    /** [count] paragraphs of a few characters each, not so alike that the archive compresses past what an import accepts. */
    private fun paragraphsOf(seed: Int, count: Int): String {
        val random = kotlin.random.Random(seed)
        return buildString { repeat(count) { append("<p>").append(String(CharArray(8) { (0x4E00 + random.nextInt(3000)).toChar() })).append("</p>") } }
    }

    /** An EPUB of one chapter of [paragraphs] short paragraphs: a book with as many lines. */
    private fun paragraphEpub(title: String, seed: Int, paragraphs: Int): ByteArray = edited(LocalZipBooksImportTest.epub(title, seed, chapters = 1)) { name, content ->
        if (name == "OEBPS/c1.xhtml") {
            """<?xml version="1.0" encoding="utf-8"?><html xmlns="http://www.w3.org/1999/xhtml"><head><title>1</title></head><body><h1>第1章</h1>${paragraphsOf(seed, paragraphs)}</body></html>"""
        } else {
            content
        }
    }

    /** [LocalZipBooksImportTest.epub] with a pre-paginated package: it can only be read in its layout. */
    private fun fixedLayoutEpub(title: String, seed: Int): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { out ->
            ZipInputStream(LocalZipBooksImportTest.epub(title, seed, chapters = 4).inputStream()).use { input ->
                while (true) {
                    val entry = input.nextEntry ?: break
                    var bytes = input.readBytes()
                    if (entry.name == "OEBPS/content.opf") {
                        bytes = bytes.decodeToString().replace("</metadata>", """<meta property="rendition:layout">pre-paginated</meta></metadata>""").encodeToByteArray()
                    }
                    val copy = ZipEntry(entry.name)
                    if (entry.name == "mimetype") {
                        copy.method = ZipEntry.STORED
                        copy.size = bytes.size.toLong()
                        copy.compressedSize = bytes.size.toLong()
                        copy.crc = CRC32().also { it.update(bytes) }.value
                    }
                    out.putNextEntry(copy)
                    out.write(bytes)
                    out.closeEntry()
                }
            }
        }
        return output.toByteArray()
    }
}
