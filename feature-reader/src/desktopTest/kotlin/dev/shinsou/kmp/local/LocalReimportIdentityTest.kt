package dev.shinsou.kmp.local

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.shinsou.kmp.content.ContentFoundationRuntime
import dev.shinsou.kmp.content.acquisition.TextSplitChapter
import dev.shinsou.kmp.content.acquisition.TextSplitChapterKind
import dev.shinsou.kmp.content.acquisition.TextSplitPlan
import dev.shinsou.kmp.content.transaction.ContentCommitBatch
import dev.shinsou.kmp.content.transaction.ContentCommitSemantics
import dev.shinsou.kmp.content.transaction.ContentPublicationMutation
import dev.shinsou.kmp.content.transaction.ContentRightsGrantMutation
import dev.shinsou.kmp.content.transaction.ContentSyncMode
import dev.shinsou.kmp.content.transaction.LegacyOutboxDraft
import dev.shinsou.kmp.contract.ImportedDocument
import dev.shinsou.kmp.data.ShinsouRepository
import dev.shinsou.kmp.data.SnapshotChange
import dev.shinsou.kmp.data.SnapshotReplacementOrigin
import dev.shinsou.kmp.domain.model.AcquisitionAvailability
import dev.shinsou.kmp.domain.model.Publication
import dev.shinsou.kmp.rights.RightsGrant
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/**
 * Importing a TXT the library already holds is that title again (docs/reports/0013 section 9, finding 1): the plan it was stored
 * with is reused, whatever the detector reads in the text now, so a book restored without its body (a metadata-only backup) gets
 * its body back under its own identity, and no second book is made of the file.
 */
class LocalReimportIdentityTest {
    private val source = "Intro line\n\n第一章 起\nalpha body\n\n第二章 承\nbeta body\n\n第三章 合\ngamma body\n"

    private fun planOf(vararg markers: String): TextSplitPlan = TextSplitPlan(
        detectorVersion = 1,
        chapters = listOf(TextSplitChapter(0, "", TextSplitChapterKind.LEADING)) + markers.map { marker ->
            TextSplitChapter(source.indexOf(marker), marker, TextSplitChapterKind.HEADING)
        },
    )

    /** What the detector of the version that imported the book found. */
    private val oldPlan get() = planOf("第一章 起", "第二章 承", "第三章 合")

    /** What the detector of today finds in the same text: another cut. */
    private val newPlan get() = planOf("第一章 起", "第三章 合")

    private val document get() = ImportedDocument("story.txt", source.encodeToByteArray())

    private fun textsOf(plan: TextSplitPlan): List<String> = plan.chapters.mapIndexed { index, chapter ->
        source.substring(chapter.startUtf16, plan.chapters.getOrNull(index + 1)?.startUtf16 ?: source.length)
    }

    @Test
    fun aBookRestoredWithoutItsBodyGetsItBackWhenItsFileIsImportedAgain() = runTest {
        withFoundation { foundation ->
            val first = controller(foundation, oldPlan).prepare(document, splitByDefault = true)
            assertTrue(first.commit())
            val urls = first.content.chapters.map { it.chapterUrl }
            assertEquals(4, urls.size)
            val publication = foundation.publications.all().single()
            foundation.restoreWithoutBodies(publication, foundation.rightsGrants.all())
            urls.forEach { assertTrue(!controller(foundation, newPlan).isCommitted(it)) }

            // The detector of today would cut the text another way; the import goes by the plan the book was stored with.
            val again = controller(foundation, newPlan).prepare(document, splitByDefault = true)
            assertTrue(again.commit())
            again.abandon()

            assertEquals(urls, again.content.chapters.map { it.chapterUrl })
            assertEquals(1, foundation.publications.all().size, "no second book")
            assertEquals(publication.key, foundation.publications.all().single().key)
            val reading = controller(foundation, newPlan)
            textsOf(oldPlan).forEachIndexed { index, expected ->
                assertEquals(expected, assertNotNull(reading.load(urls[index])).canonicalText)
                assertTrue(reading.isCommitted(urls[index]))
            }
            assertEquals(AcquisitionAvailability.AVAILABLE, foundation.publications.all().single().acquisitions.single().availability)
        }
    }

    @Test
    fun aBookWithItsBodyIsKeptWhenItsFileIsImportedAgainAndTheDetectorChanged() = runTest {
        withFoundation { foundation ->
            val first = controller(foundation, oldPlan).prepare(document, splitByDefault = true)
            assertTrue(first.commit())
            val again = controller(foundation, newPlan).prepare(document, splitByDefault = true)
            assertTrue(again.commit())
            assertEquals(first.content.chapters.map { it.chapterUrl }, again.content.chapters.map { it.chapterUrl })
            assertEquals(1, foundation.publications.all().size)
        }
    }

    @Test
    fun theUsersOwnCutOfABookIsTheOneAnImportOfItsFileFinds() = runTest {
        withFoundation { foundation ->
            val mine = planOf("第二章 承").copy(userAdjusted = true)
            val first = controller(foundation, oldPlan).prepare(document, splitPlan = mine)
            assertTrue(first.commit())
            val again = controller(foundation, newPlan).prepare(document, splitByDefault = true)
            assertTrue(again.commit())
            assertEquals(first.content.chapters.map { it.chapterUrl }, again.content.chapters.map { it.chapterUrl })
            assertEquals(1, foundation.publications.all().size)
        }
    }

    @Test
    fun aFreshImportIsCutByTheDetectorAsBefore() = runTest {
        withFoundation { foundation ->
            val prepared = controller(foundation, newPlan).prepare(document, splitByDefault = true)
            assertTrue(prepared.commit())
            assertEquals(3, prepared.content.chapters.size)
            assertEquals(listOf("1", "第一章 起", "第三章 合"), prepared.content.chapters.map { it.title })
            assertEquals(newPlan.canonicalJson(), foundation.publications.all().single().acquisitions.single().splitPlanJson.let { json -> TextSplitPlan.fromCanonicalJson(json!!).withFileOrigin(null).canonicalJson() })
        }
    }

    @Test
    fun aTitleThatLeftTheLibraryIsImportedAgainWithTheCutOfToday() = runTest {
        withFoundation { foundation ->
            val first = controller(foundation, oldPlan).prepare(document, splitByDefault = true)
            assertTrue(first.commit())
            val again = controller(foundation, newPlan).prepare(document, splitByDefault = true, isInLibrary = { false })
            assertTrue(again.commit())
            assertNotEquals(first.content.chapters.map { it.chapterUrl }, again.content.chapters.map { it.chapterUrl })
            assertEquals(2, foundation.publications.all().size)
        }
    }

    @Test
    fun theQuestionAboutAFileTheLibraryHoldsOffersTheStoredCutAsTheDefault() = runTest {
        withFoundation { foundation ->
            val first = controller(foundation, oldPlan).prepare(document, splitByDefault = true)
            assertTrue(first.commit())
            val asked = runCatching {
                controller(foundation, newPlan).prepare(document, splitByDefault = true, splitRequest = LocalTextSplitRequest(ask = true))
            }.exceptionOrNull() as LocalTextSplitChoiceRequired
            assertEquals(oldPlan.chapters.map { it.startUtf16 }, asked.question.detected.map { it.startUtf16 })
        }
    }

    @Test
    fun aLargeTextRestoredWithoutItsBodyGetsItBackUnderItsOwnPlan() = runTest {
        // A text read in passes (the limit is lowered): the plan of the first import is not what the detector finds now.
        val large = (1..60).joinToString("") { chapter ->
            "第${chapter}章 標題\n" + "他走在回家的路上，想著今天發生的事情，心裡有些不安。".repeat(8) + "\n\n"
        }
        val bytes = large.encodeToByteArray()
        val starts = listOf(0, large.indexOf("第21章"), large.indexOf("第41章"))
        val chosen = TextSplitPlan(1, starts.mapIndexed { index, start -> TextSplitChapter(start, "部分${index + 1}", TextSplitChapterKind.HEADING) })
        withFoundation { foundation ->
            val controller = LocalTypedContentController(foundation, epubArchiveExtractor = null, nowEpochMillis = { 1 }, legacyTextLimitBytes = 64)
            val first = controller.prepare(ImportedDocument("long.txt", bytes), splitPlan = chosen)
            assertTrue(first.commit())
            val urls = first.content.chapters.map { it.chapterUrl }
            assertEquals(3, urls.size)
            val publication = foundation.publications.all().single()
            foundation.restoreWithoutBodies(publication, foundation.rightsGrants.all())
            urls.forEach { assertTrue(!controller.isCommitted(it)) }

            val again = controller.prepare(ImportedDocument("long.txt", bytes), splitByDefault = true)
            assertTrue(again.commit())
            again.abandon()
            assertEquals(urls, again.content.chapters.map { it.chapterUrl })
            assertEquals(1, foundation.publications.all().size)
            urls.forEach { assertTrue(controller.isCommitted(it)) }
            assertEquals(large, urls.joinToString("") { assertNotNull(assertNotNull(controller.load(it)).canonicalText) })
        }
    }

    @Test
    fun aFreshLargeImportIsCutByTheDetectorAsBefore() = runTest {
        val large = (1..60).joinToString("") { chapter ->
            "第${chapter}章 標題\n" + "他走在回家的路上，想著今天發生的事情，心裡有些不安。".repeat(8) + "\n\n"
        }
        withFoundation { foundation ->
            val controller = LocalTypedContentController(foundation, epubArchiveExtractor = null, nowEpochMillis = { 1 }, legacyTextLimitBytes = 64)
            val prepared = controller.prepare(ImportedDocument("long.txt", large.encodeToByteArray()), splitByDefault = true)
            assertTrue(prepared.commit())
            assertEquals(60, prepared.content.chapters.size)
        }
    }

    // ---- Round 2 (docs/reports/0013 section 9.C): H1, H2, and the large-text path ----

    private val crlfDocument get() = ImportedDocument("story.txt", source.replace("\n", "\r\n").encodeToByteArray())

    /** The answer a user gives to the preview of [question] without changing anything. */
    private fun confirmedUnedited(question: dev.shinsou.kmp.contract.LocalTextSplitQuestion): TextSplitPlan =
        TextSplitPlan.fromCanonicalJson(TextSplitEditor(question).view().plan().toLocalTextSplitChoice().planJson)

    @Test
    fun aPlanTheUserAdjustedStaysTheSameBookWhenThePreviewOfItsFileIsConfirmedWithoutAnEdit() = runTest {
        withFoundation { foundation ->
            val mine = planOf("第二章 承").copy(userAdjusted = true)
            val first = controller(foundation, oldPlan).prepare(document, splitPlan = mine)
            assertTrue(first.commit())

            val asked = runCatching {
                controller(foundation, newPlan).prepare(document, splitByDefault = true, splitRequest = LocalTextSplitRequest(ask = true))
            }.exceptionOrNull() as LocalTextSplitChoiceRequired
            val answer = confirmedUnedited(asked.question)
            assertEquals(mine.canonicalJson(), answer.withFileOrigin(null).canonicalJson(), "the stored plan, flag and all, not one rebuilt from the rows")
            assertTrue(answer.userAdjusted)

            val again = controller(foundation, newPlan).prepare(document, splitPlan = answer, splitByDefault = true)
            assertTrue(again.commit())
            assertEquals(1, foundation.publications.all().size, "still one book")
            assertEquals(first.content.chapters.map { it.chapterUrl }, again.content.chapters.map { it.chapterUrl })
        }
    }

    @Test
    fun anEditedPreviewOfAStoredPlanIsRebuiltAndIsTheUsersNewPlan() = runTest {
        withFoundation { foundation ->
            val first = controller(foundation, oldPlan).prepare(document, splitByDefault = true)
            assertTrue(first.commit())
            val asked = runCatching {
                controller(foundation, newPlan).prepare(document, splitByDefault = true, splitRequest = LocalTextSplitRequest(ask = true))
            }.exceptionOrNull() as LocalTextSplitChoiceRequired
            val editor = TextSplitEditor(asked.question)
            val edited = TextSplitPlan.fromCanonicalJson(editor.view(editor.view().withChecked(2, false)).plan().toLocalTextSplitChoice().planJson)
            assertTrue(edited.userAdjusted)
            assertNotEquals(oldPlan.digest(), edited.digest())
        }
    }

    @Test
    fun aLargeTextWhoseAdjustedPlanIsConfirmedWithoutAnEditIsTheSameBook() = runTest {
        val large = largeText()
        val starts = listOf(0, large.indexOf("第21章"), large.indexOf("第41章"))
        val mine = TextSplitPlan(1, starts.mapIndexed { index, start -> TextSplitChapter(start, "部分${index + 1}", TextSplitChapterKind.HEADING) }, userAdjusted = true)
        withFoundation { foundation ->
            val controller = largeController(foundation)
            val first = controller.prepare(ImportedDocument("long.txt", large.encodeToByteArray()), splitPlan = mine)
            assertTrue(first.commit())
            val asked = runCatching {
                controller.prepare(ImportedDocument("long.txt", large.encodeToByteArray()), splitByDefault = true, splitRequest = LocalTextSplitRequest(ask = true))
            }.exceptionOrNull() as LocalTextSplitChoiceRequired
            val answer = confirmedUnedited(asked.question)
            // The plan as the store holds it (a large text's plan is stored with the large-text rules applied), flag and all.
            assertEquals(foundation.publications.all().single().acquisitions.single().splitPlanJson.let { json -> TextSplitPlan.fromCanonicalJson(json!!).withFileOrigin(null).canonicalJson() }, answer.withFileOrigin(null).canonicalJson())
            assertTrue(answer.userAdjusted)
            val again = controller.prepare(ImportedDocument("long.txt", large.encodeToByteArray()), splitPlan = answer, splitByDefault = true)
            assertTrue(again.commit())
            assertEquals(1, foundation.publications.all().size)
            assertEquals(first.content.chapters.map { it.chapterUrl }, again.content.chapters.map { it.chapterUrl })
        }
    }

    /** The book of the file as the background conversion makes of it: under the id of the canonical text ([LocalTypedContentController.prepareResplit]). */
    private fun convertedBook(controller: LocalTypedContentController, of: Publication, plan: TextSplitPlan): PreparedTypedImport {
        val stored = assertNotNull(controller.storedTexts.read(of.key))
        return controller.prepareResplit(stored, plan)
    }

    @Test
    fun twoFilesThatDifferOnlyInLineEndingsEachKeepTheirOwnBookWhenImportedAgain() = runTest {
        withFoundation { foundation ->
            val lfBook = controller(foundation, oldPlan).prepare(document, splitPlan = oldPlan)
            assertTrue(lfBook.commit())
            // The LF file's book was converted: it also exists under the id of the canonical text, which both files share.
            val converted = convertedBook(controller(foundation, newPlan), foundation.publications.all().single(), newPlan)
            assertTrue(converted.commit())
            // The CRLF file has a book of its own, cut another way.
            val crlfPlan = planOf("第二章 承")
            val crlfBook = controller(foundation, newPlan).prepare(crlfDocument, splitPlan = crlfPlan)
            assertTrue(crlfBook.commit())
            val before = foundation.publications.all().size

            val crlfAgain = controller(foundation, newPlan).prepare(crlfDocument, splitByDefault = true)
            assertTrue(crlfAgain.commit())
            assertEquals(crlfBook.content.chapters.map { it.chapterUrl }, crlfAgain.content.chapters.map { it.chapterUrl }, "the CRLF file's own book")

            // An LF file is its own canonical text: its books are the one it was imported as and the converted one, never the CRLF file's.
            val lfAgain = controller(foundation, newPlan).prepare(document, splitByDefault = true)
            assertTrue(lfAgain.commit())
            val lfBooks = listOf(lfBook, converted).map { held -> held.content.chapters.map { it.chapterUrl } }
            assertTrue(lfAgain.content.chapters.map { it.chapterUrl } in lfBooks, "an LF book")
            assertNotEquals(crlfBook.content.chapters.map { it.chapterUrl }, lfAgain.content.chapters.map { it.chapterUrl })
            assertEquals(before, foundation.publications.all().size, "no book was made or lost")
        }
    }

    @Test
    fun aFileWhoseOwnBookIsNotThereFindsTheBookOfItsNormalisedTextAsBefore() = runTest {
        withFoundation { foundation ->
            val lfBook = controller(foundation, oldPlan).prepare(document, splitPlan = oldPlan)
            assertTrue(lfBook.commit())
            val converted = convertedBook(controller(foundation, newPlan), foundation.publications.all().single(), newPlan)
            assertTrue(converted.commit())
            // The CRLF file was never imported: the converted book stands for it.
            val crlf = controller(foundation, oldPlan).prepare(crlfDocument, splitByDefault = true)
            assertTrue(crlf.commit())
            assertEquals(converted.content.chapters.map { it.chapterUrl }, crlf.content.chapters.map { it.chapterUrl })
            assertEquals(2, foundation.publications.all().size)
        }
    }

    @Test
    fun aFileHeldUnderTwoPlansRefillsTheOneThatLacksItsBodyWhicheverItsKeyIs() = runTest {
        for (bodylessIsTheFirst in listOf(true, false)) {
            withFoundation { foundation ->
                val planA = planOf("第一章 起", "第二章 承", "第三章 合")
                val planB = planOf("第二章 承").copy(userAdjusted = true)
                val a = controller(foundation, planA).prepare(document, splitPlan = planA).also { assertTrue(it.commit()) }
                val b = controller(foundation, planA).prepare(document, splitPlan = planB).also { assertTrue(it.commit()) }
                val publications = foundation.publications.all()
                // A backup without bodies brought both; the user gives one of them its body back by importing it with its own plan.
                foundation.restoreWithoutBodies(publications.first(), foundation.rightsGrants.all(), others = publications.drop(1), bodiesLeft = false)
                val (bodyless, kept, keptPlan) = if (bodylessIsTheFirst) Triple(a, b, planB) else Triple(b, a, planA)
                val refilled = controller(foundation, planA).prepare(document, splitPlan = keptPlan).also { assertTrue(it.commit()) }
                assertEquals(kept.content.chapters.map { it.chapterUrl }, refilled.content.chapters.map { it.chapterUrl })
                val reading = controller(foundation, newPlan)
                assertTrue(kept.content.chapters.all { reading.isCommitted(it.chapterUrl) })
                assertTrue(bodyless.content.chapters.none { reading.isCommitted(it.chapterUrl) })

                val again = controller(foundation, newPlan).prepare(document, splitByDefault = true)
                assertTrue(again.commit())
                again.abandon()
                assertEquals(bodyless.content.chapters.map { it.chapterUrl }, again.content.chapters.map { it.chapterUrl }, "the title without its body is refilled")
                assertEquals(2, foundation.publications.all().size)
                assertTrue(bodyless.content.chapters.all { reading.isCommitted(it.chapterUrl) })
                assertTrue(kept.content.chapters.all { reading.isCommitted(it.chapterUrl) })
            }
        }
    }

    @Test
    fun aTitleThatLeftTheLibraryIsNotTheBaseOfAPlanTheUserConfirms() = runTest {
        withFoundation { foundation ->
            val lfBook = controller(foundation, oldPlan).prepare(document, splitPlan = oldPlan)
            assertTrue(lfBook.commit())
            val converted = convertedBook(controller(foundation, newPlan), foundation.publications.all().single(), newPlan)
            assertTrue(converted.commit())
            val before = foundation.publications.all().size

            // The converted book is in the library: the CRLF file's cut is that book.
            val inLibrary = controller(foundation, newPlan).prepare(crlfDocument, splitPlan = newPlan, splitByDefault = true)
            assertEquals(converted.content.chapters.map { it.chapterUrl }, inLibrary.content.chapters.map { it.chapterUrl })
            inLibrary.abandon()

            // It left the library: the file is a book of its own.
            val gone = controller(foundation, newPlan).prepare(crlfDocument, splitPlan = newPlan, splitByDefault = true, isInLibrary = { false })
            assertTrue(gone.commit())
            assertNotEquals(converted.content.chapters.map { it.chapterUrl }, gone.content.chapters.map { it.chapterUrl })
            assertEquals(before + 1, foundation.publications.all().size)
        }
    }

    @Test
    fun largeTextsThatDifferOnlyInLineEndingsAndTwoPlansOfOneFileKeepTheirOwnBooks() = runTest {
        val large = largeText()
        val lfBytes = large.encodeToByteArray()
        val crlfBytes = large.replace("\n", "\r\n").encodeToByteArray()
        fun plan(vararg chapters: Int) = TextSplitPlan(
            1,
            chapters.mapIndexed { index, n -> TextSplitChapter(if (n == 0) 0 else large.indexOf("第${n}章"), "部分${index + 1}", TextSplitChapterKind.HEADING) },
        )
        withFoundation { foundation ->
            val controller = largeController(foundation)
            val lf = controller.prepare(ImportedDocument("a.txt", lfBytes), splitPlan = plan(0, 21, 41)).also { assertTrue(it.commit()) }
            val crlf = controller.prepare(ImportedDocument("a.txt", crlfBytes), splitPlan = plan(0, 30)).also { assertTrue(it.commit()) }
            val lf2 = controller.prepare(ImportedDocument("a.txt", lfBytes), splitPlan = plan(0, 10, 20, 50)).also { assertTrue(it.commit()) }
            assertEquals(3, foundation.publications.all().size)

            val crlfAgain = controller.prepare(ImportedDocument("a.txt", crlfBytes), splitByDefault = true).also { assertTrue(it.commit()) }
            assertEquals(crlf.content.chapters.map { it.chapterUrl }, crlfAgain.content.chapters.map { it.chapterUrl })
            // The LF file is held under two plans: the lower key, as no title lacks its body.
            val lfAgain = controller.prepare(ImportedDocument("a.txt", lfBytes), splitByDefault = true).also { assertTrue(it.commit()) }
            assertTrue(lfAgain.content.chapters.map { it.chapterUrl } in listOf(lf, lf2).map { held -> held.content.chapters.map { it.chapterUrl } })
            assertEquals(3, foundation.publications.all().size, "no book was made")
        }
    }

    private fun largeText(): String = (1..60).joinToString("") { chapter ->
        "第${chapter}章 標題\n" + "他走在回家的路上，想著今天發生的事情，心裡有些不安。".repeat(8) + "\n\n"
    }

    private fun largeController(foundation: ContentFoundationRuntime) =
        LocalTypedContentController(foundation, epubArchiveExtractor = null, nowEpochMillis = { 1 }, legacyTextLimitBytes = 64)

    /** As a metadata-only backup restores [publication] (and keeps [others] as they are): its graph and rights, without the bodies. */
    // ---- round 3 review #3: the unsplit and the split titles of one source are ranked together ----

    /**
     * The file is held as the unsplit title and cut by [oldPlan]; a metadata-only restore brought both without their bodies, and the one that is not
     * in [lacking] was given its body back (by importing the file with its own plan).
     */
    private suspend fun withUnsplitAndSplit(
        lacking: Set<String>,
        block: suspend (foundation: ContentFoundationRuntime, full: PreparedTypedImport, split: PreparedTypedImport) -> Unit,
    ) = withFoundation { foundation ->
        val reader = controller(foundation, oldPlan)
        val full = reader.prepare(document).also { assertTrue(it.commit()) }
        val split = reader.prepare(document, splitPlan = oldPlan).also { assertTrue(it.commit()) }
        val publications = foundation.publications.all()
        foundation.restoreWithoutBodies(publications.first(), foundation.rightsGrants.all(), others = publications.drop(1), bodiesLeft = false)
        if ("unsplit" !in lacking) assertTrue(reader.prepare(document).commit())
        if ("split" !in lacking) assertTrue(reader.prepare(document, splitPlan = oldPlan).commit())
        block(foundation, full, split)
    }

    @Test
    fun aReadableUnsplitTitleDoesNotHideASplitTitleOfTheSameFileThatLacksItsBody() = runTest {
        withUnsplitAndSplit(lacking = setOf("split")) { foundation, full, split ->
            val reader = controller(foundation, oldPlan)
            val again = reader.prepare(document, splitByDefault = true).also { assertTrue(it.commit()) }
            assertEquals(split.content.chapters.map { it.chapterUrl }, again.content.chapters.map { it.chapterUrl }, "the split title is the one refilled")
            assertTrue(split.content.chapters.all { reader.isCommitted(it.chapterUrl) })
            assertTrue(full.content.chapters.all { reader.isCommitted(it.chapterUrl) })
            assertEquals(2, foundation.publications.all().size)
        }
    }

    @Test
    fun aReadableSplitTitleDoesNotHideTheUnsplitTitleOfTheSameFileThatLacksItsBody() = runTest {
        withUnsplitAndSplit(lacking = setOf("unsplit")) { foundation, full, split ->
            val reader = controller(foundation, oldPlan)
            val again = reader.prepare(document, splitByDefault = true).also { assertTrue(it.commit()) }
            assertEquals(full.content.chapters.map { it.chapterUrl }, again.content.chapters.map { it.chapterUrl }, "the unsplit title is the one refilled")
            assertTrue(full.content.chapters.all { reader.isCommitted(it.chapterUrl) })
            assertTrue(split.content.chapters.all { reader.isCommitted(it.chapterUrl) })
            assertEquals(2, foundation.publications.all().size)
        }
    }

    @Test
    fun withBothTitlesWithoutTheirBodiesTheLowestKeyIsRefilledFirstAndTheOtherNext() = runTest {
        withUnsplitAndSplit(lacking = setOf("unsplit", "split")) { foundation, full, split ->
            val reader = controller(foundation, oldPlan)
            val first = reader.prepare(document, splitByDefault = true).also { assertTrue(it.commit()) }
            val keys = foundation.publications.all().associate { it.acquisitions.single().units.size to it.key.value }
            val expected = if (keys.getValue(1) < keys.getValue(oldPlan.chapters.size)) full else split
            val other = if (expected === full) split else full
            assertEquals(expected.content.chapters.map { it.chapterUrl }, first.content.chapters.map { it.chapterUrl })
            assertTrue(other.content.chapters.none { reader.isCommitted(it.chapterUrl) })
            val second = reader.prepare(document, splitByDefault = true).also { assertTrue(it.commit()) }
            assertEquals(other.content.chapters.map { it.chapterUrl }, second.content.chapters.map { it.chapterUrl })
            assertTrue((full.content.chapters + split.content.chapters).all { reader.isCommitted(it.chapterUrl) })
        }
    }

    @Test
    fun withBothTitlesReadableTheUnsplitTitleIsKeptAsItWas() = runTest {
        withUnsplitAndSplit(lacking = setOf()) { foundation, full, _ ->
            val again = controller(foundation, oldPlan).prepare(document, splitByDefault = true).also { assertTrue(it.commit()) }
            assertEquals(full.content.chapters.map { it.chapterUrl }, again.content.chapters.map { it.chapterUrl })
        }
    }

    private suspend fun ContentFoundationRuntime.restoreWithoutBodies(
        publication: Publication,
        grants: List<RightsGrant>,
        others: List<Publication> = emptyList(),
        bodiesLeft: Boolean = true,
    ) {
        val repository = ShinsouRepository()
        repository.commitSnapshotMutationAtomically(
            repository.currentSnapshot,
            SnapshotReplacementOrigin.DIRECT,
            SnapshotChange.EDIT,
        ) { _, _, commitSyncJournal ->
            commitSyncJournal()
            transactions.commit(
                ContentCommitBatch<LegacyOutboxDraft>(
                    commitId = "test-restore-reimport-without-bodies",
                    publications = listOf(
                        ContentPublicationMutation(
                            publication.copy(
                                acquisitions = publication.acquisitions.map { it.copy(availability = AcquisitionAvailability.PARTIAL) },
                            ),
                        ),
                    ) + others.map { other ->
                        ContentPublicationMutation(
                            if (bodiesLeft) other else other.copy(acquisitions = other.acquisitions.map { it.copy(availability = AcquisitionAvailability.PARTIAL) }),
                        )
                    },
                    rightsGrants = grants.map(::ContentRightsGrantMutation),
                    semantics = ContentCommitSemantics.REPLACE_PORTABLE_GRAPH,
                ),
            )
        }
        replaceRuntimeRightsWithDurableState()
    }

    private fun controller(foundation: ContentFoundationRuntime, planner: TextSplitPlan) =
        LocalTypedContentController(foundation, epubArchiveExtractor = null, nowEpochMillis = { 1 }, defaultSplitPlanner = { _, _, _ -> planner })

    private suspend fun <T> withFoundation(block: suspend (ContentFoundationRuntime) -> T): T {
        val directory: Path = Files.createTempDirectory("shinsou-reimport")
        val driver = JdbcSqliteDriver("jdbc:sqlite:${directory.resolve("db.sqlite").toAbsolutePath()}")
        return try {
            val blobs = directory.resolve("blobs").also(Files::createDirectories)
            block(ContentFoundationRuntime(driver, blobs.toString(), syncModeProvider = { ContentSyncMode.V2_ACTIVE }))
        } finally {
            driver.close()
            directory.toFile().deleteRecursively()
        }
    }
}
