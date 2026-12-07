package dev.shinsou.kmp.local

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.shinsou.kmp.content.ContentFoundationRuntime
import dev.shinsou.kmp.content.acquisition.MAX_SPLIT_TITLE_CHARS
import dev.shinsou.kmp.content.acquisition.MAX_TEXT_SPLIT_CHAPTERS
import dev.shinsou.kmp.content.acquisition.TextSplitChapter
import dev.shinsou.kmp.content.acquisition.TextSplitChapterKind
import dev.shinsou.kmp.content.acquisition.TextSplitPlan
import dev.shinsou.kmp.content.acquisition.TextSplitTooLargeException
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
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class LocalTypedContentControllerSplitTest {
    private val source = "Intro line\n\n第一章 起\nalpha body\n\n第二章 承\nbeta body\n\n第三章 合\ngamma body\n"

    private fun planOf(vararg markers: String, volume: String? = null): TextSplitPlan = TextSplitPlan(
        detectorVersion = 1,
        chapters = listOf(TextSplitChapter(0, "", TextSplitChapterKind.LEADING)) + markers.map { marker ->
            TextSplitChapter(source.indexOf(marker), marker, TextSplitChapterKind.HEADING, volumeTitle = volume)
        },
    )

    private val document get() = ImportedDocument("story.txt", source.encodeToByteArray())

    private fun chapterTexts(plan: TextSplitPlan): List<String> = plan.chapters.mapIndexed { index, chapter ->
        source.substring(chapter.startUtf16, plan.chapters.getOrNull(index + 1)?.startUtf16 ?: source.length)
    }

    @Test
    fun aPlanImportCommitsOneUnitPerChapterAndEachLoadsItsText() = runTest {
        withFoundation { foundation ->
            val controller = controller(foundation)
            val plan = planOf("第一章 起", "第二章 承", "第三章 合", volume = "卷一")
            val prepared = controller.prepare(document, splitPlan = plan)
            assertTrue(prepared.commit())

            val content = prepared.content
            assertEquals(4, content.chapters.size)
            assertEquals(content.chapters.first().chapterUrl, content.chapterUrl, "chapterUrl is the first chapter")
            assertEquals(listOf(0, 1, 2, 3), content.chapters.map { it.ordinal })
            // The blank title of the leading text is its number until S2 names it.
            assertEquals(listOf("1", "第一章 起", "第二章 承", "第三章 合"), content.chapters.map { it.title })
            assertEquals(
                listOf(TextSplitChapterKind.LEADING, TextSplitChapterKind.HEADING, TextSplitChapterKind.HEADING, TextSplitChapterKind.HEADING),
                content.chapters.map { it.kind },
            )
            assertEquals(listOf(null, "卷一", "卷一", "卷一"), content.chapters.map { it.volumeTitle })
            assertEquals(content.chapters.first().itemCount, content.itemCount)

            val publication = foundation.publications.all().single()
            assertEquals(1, publication.acquisitions.size)
            assertEquals(4, publication.units.size)
            assertEquals(plan.canonicalJson(), publication.acquisitions.single().splitPlanJson.let { json -> TextSplitPlan.fromCanonicalJson(json!!).withFileOrigin(null).canonicalJson() })
            chapterTexts(plan).forEachIndexed { index, expected ->
                val session = assertNotNull(controller.load(content.chapters[index].chapterUrl))
                assertEquals(expected, session.canonicalText)
                assertTrue(controller.isCommitted(content.chapters[index].chapterUrl))
            }
            // One grant of the acquisition covers every unit.
            assertEquals(1, foundation.rightsGrants.all().size)
            assertEquals(0, foundation.blobStore.pendingReceiptCount)
            assertEquals(4, foundation.blobStore.count)
        }
    }

    @Test
    fun aPlanImportSurvivesARestart() = runTest {
        val database = Files.createTempFile("shinsou-split-restart", ".sqlite")
        val blobs = Files.createTempDirectory("shinsou-split-restart-blobs")
        val plan = planOf("第一章 起", "第二章 承")
        val urls: List<String>
        try {
            JdbcSqliteDriver("jdbc:sqlite:${database.toAbsolutePath()}").let { driver ->
                val foundation = ContentFoundationRuntime(driver, blobs.toString(), { ContentSyncMode.V2_ACTIVE })
                val prepared = controller(foundation).prepare(document, splitPlan = plan)
                assertTrue(prepared.commit())
                urls = prepared.content.chapters.map { it.chapterUrl }
                driver.close()
            }
            JdbcSqliteDriver("jdbc:sqlite:${database.toAbsolutePath()}").let { driver ->
                val foundation = ContentFoundationRuntime(driver, blobs.toString(), { ContentSyncMode.V2_ACTIVE })
                val controller = controller(foundation)
                chapterTexts(plan).forEachIndexed { index, expected ->
                    assertEquals(expected, assertNotNull(controller.load(urls[index])).canonicalText)
                }
                val candidate = controller.legacyProjectionCandidates().single()
                assertEquals(urls, candidate.chapters.map { it.chapterUrl })
                assertEquals(urls.first(), candidate.chapterUrl)
                driver.close()
            }
        } finally {
            Files.deleteIfExists(database)
            blobs.toFile().deleteRecursively()
        }
    }

    @Test
    fun theSameFileAndPlanOnAFreshFoundationGiveTheSameKeyAndUnitIds() = runTest {
        val plan = planOf("第一章 起", "第二章 承", "第三章 合")
        val first = withFoundation { foundation ->
            val prepared = controller(foundation).prepare(document, splitPlan = plan)
            assertTrue(prepared.commit())
            foundation.publications.all().single().let { it.key to it.units.map { unit -> unit.key } }
        }
        val second = withFoundation { foundation ->
            val prepared = controller(foundation).prepare(document, splitPlan = plan)
            assertTrue(prepared.commit())
            foundation.publications.all().single().let { it.key to it.units.map { unit -> unit.key } }
        }
        assertEquals(first, second)
    }

    @Test
    fun importingTheSameFileAndPlanAgainIsIdempotent() = runTest {
        withFoundation { foundation ->
            val controller = controller(foundation)
            val plan = planOf("第一章 起", "第二章 承")
            val first = controller.prepare(document, splitPlan = plan)
            assertTrue(first.commit())
            val before = foundation.publications.all()
            val blobCount = foundation.blobStore.count

            val again = controller.prepare(document, splitPlan = plan)
            assertEquals(first.content.chapters, again.content.chapters)
            assertTrue(again.commit())
            again.abandon()

            assertEquals(before, foundation.publications.all())
            assertEquals(blobCount, foundation.blobStore.count)
            assertEquals(0, foundation.blobStore.pendingReceiptCount)
        }
    }

    @Test
    fun anotherPlanOfTheSameFileIsAnotherPublication() = runTest {
        withFoundation { foundation ->
            val controller = controller(foundation)
            val three = controller.prepare(document, splitPlan = planOf("第一章 起", "第二章 承"))
            val two = controller.prepare(document, splitPlan = planOf("第一章 起"))
            assertNotEquals(three.content.chapterUrl.substringBeforeLast('/'), two.content.chapterUrl.substringBeforeLast('/'))
            three.abandon()
            two.abandon()
        }
    }

    @Test
    fun twoPlansSharingAChapterBothCommitIntoOneStoreAndLoadAllTheirUnits() = runTest {
        withFoundation { foundation ->
            val controller = controller(foundation)
            val planA = planOf("第一章 起", "第二章 承", "第三章 合")
            val planB = planOf("第一章 起", "第三章 合")
            val a = controller.prepare(document, splitPlan = planA)
            assertTrue(a.commit())
            val b = controller.prepare(document, splitPlan = planB)
            assertTrue(b.commit())

            assertEquals(2, foundation.publications.all().size)
            assertEquals(4, a.content.chapters.size)
            assertEquals(3, b.content.chapters.size)
            chapterTexts(planA).forEachIndexed { i, expected ->
                assertEquals(expected, assertNotNull(controller.load(a.content.chapters[i].chapterUrl)).canonicalText)
            }
            chapterTexts(planB).forEachIndexed { i, expected ->
                assertEquals(expected, assertNotNull(controller.load(b.content.chapters[i].chapterUrl)).canonicalText)
            }
            val ids = (a.content.chapters + b.content.chapters).map { it.chapterUrl.substringAfterLast('/') }
            assertEquals(ids.size, ids.distinct().size, "no unit id is shared by the two books")
            a.abandon()
            b.abandon()
        }
    }

    @Test
    fun withoutAPlanTheImportIsTheSingleUnitOfBefore() = runTest {
        withFoundation { foundation ->
            val controller = controller(foundation)
            val plain = controller.prepare(document)
            assertTrue(plain.commit())

            assertEquals(1, plain.content.chapters.size)
            assertEquals(plain.content.chapterUrl, plain.content.chapters.single().chapterUrl)
            assertNull(plain.content.chapters.single().kind)
            val publication = foundation.publications.all().single()
            assertNull(publication.acquisitions.single().splitPlanJson)
            assertEquals(1, publication.units.size)
            assertEquals(source, assertNotNull(controller.load(plain.content.chapterUrl)).canonicalText)
        }
    }

    @Test
    fun aPlanOfOneChapterKeepsTheBookAndUnitOfTheUnsplitImport() = runTest {
        val onePlan = TextSplitPlan(1, listOf(TextSplitChapter(0, "", TextSplitChapterKind.LEADING)), userAdjusted = true)
        val plain = withFoundation { foundation ->
            controller(foundation).prepare(document).also { it.commit() }.content.chapterUrl
        }
        val withOne = withFoundation { foundation ->
            controller(foundation).prepare(document, splitPlan = onePlan).also { it.commit() }.content.chapterUrl
        }
        assertEquals(plain, withOne)
    }

    @Test
    fun anAbandonedSplitImportGivesUpEveryReceiptAndItsProvisionalGrant() = runTest {
        withFoundation { foundation ->
            val controller = controller(foundation)
            val before = foundation.rightsAuthority.policyRevision
            val prepared = controller.prepare(document, splitPlan = planOf("第一章 起", "第二章 承"))
            assertEquals(3, foundation.blobStore.pendingReceiptCount)

            prepared.abandon()

            assertEquals(0, foundation.blobStore.pendingReceiptCount)
            assertTrue(foundation.publications.all().isEmpty())
            assertTrue(foundation.rightsGrants.all().isEmpty())
            assertEquals(before + 2, foundation.rightsAuthority.policyRevision, "admitted, then revoked")
        }
    }

    @Test
    fun aPlanTooBigForTheStoreFailsBeforeAnyWriteAndKeepsNoGrant() = runTest {
        withFoundation { foundation ->
            val chapterSource = buildString { repeat(MAX_TEXT_SPLIT_CHAPTERS) { append("c").append(it).append('\n') } }
            var offset = 0
            val plan = TextSplitPlan(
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
            val revision = foundation.rightsAuthority.policyRevision
            assertFailsWith<TextSplitTooLargeException> {
                controller(foundation).prepare(ImportedDocument("big.txt", chapterSource.encodeToByteArray()), splitPlan = plan)
            }
            assertEquals(0, foundation.blobStore.count)
            assertEquals(0, foundation.blobStore.pendingReceiptCount)
            assertTrue(foundation.publications.all().isEmpty())
            assertEquals(revision + 2, foundation.rightsAuthority.policyRevision, "the provisional grant was withdrawn")
        }
    }

    @Test
    fun aPlanIsRefusedForAnEpub() = runTest {
        withFoundation { foundation ->
            assertFailsWith<IllegalArgumentException> {
                controller(foundation).prepare(ImportedDocument("book.epub", ByteArray(8) { 1 }), splitPlan = planOf("第一章 起"))
            }
        }
    }

    @Test
    fun aSplitTitleRestoredWithoutItsBodiesGetsThemAllBackFromTheSameFile() = runTest {
        withFoundation { foundation ->
            val controller = controller(foundation)
            val plan = planOf("第一章 起", "第二章 承")
            val first = controller.prepare(document, splitPlan = plan)
            assertTrue(first.commit())
            val publication = foundation.publications.all().single()
            foundation.restoreWithoutBodies(publication, foundation.rightsGrants.all())
            first.content.chapters.forEach { assertTrue(!controller.isCommitted(it.chapterUrl)) }

            val again = controller.prepare(document, splitPlan = plan)
            assertTrue(again.commit())
            // The staged bodies were copied under the restored blobs; the import ends and gives its own up.
            again.abandon()

            chapterTexts(plan).forEachIndexed { index, expected ->
                assertEquals(expected, assertNotNull(controller.load(first.content.chapters[index].chapterUrl)).canonicalText)
                assertTrue(controller.isCommitted(first.content.chapters[index].chapterUrl))
            }
            assertEquals(AcquisitionAvailability.AVAILABLE, foundation.publications.all().single().acquisitions.single().availability)
            assertEquals(0, foundation.blobStore.pendingReceiptCount)
        }
    }

    @Test
    fun aMissingUnitOrPublicationIsReportedAsUnavailable() = runTest {
        withFoundation { foundation ->
            val controller = controller(foundation)
            val prepared = controller.prepare(document, splitPlan = planOf("第一章 起"))
            assertTrue(prepared.commit())
            val url = prepared.content.chapters[1].chapterUrl
            val parts = url.split('/')
            // Same publication and acquisition, another unit.
            val otherUnit = (parts.dropLast(1) + "99999999-9999-4999-8999-999999999999").joinToString("/")
            assertFailsWith<LocalContentUnavailableException> { controller.load(otherUnit) }
            assertTrue(!controller.isCommitted(otherUnit))
            assertNull(controller.load("local://other"))
        }
    }

    /** As a metadata-only backup restores [publication]: its graph and rights, without the bodies. */
    private suspend fun ContentFoundationRuntime.restoreWithoutBodies(publication: Publication, grants: List<RightsGrant>) {
        val repository = ShinsouRepository()
        repository.commitSnapshotMutationAtomically(
            repository.currentSnapshot,
            SnapshotReplacementOrigin.DIRECT,
            SnapshotChange.EDIT,
        ) { _, _, commitSyncJournal ->
            commitSyncJournal()
            transactions.commit(
                ContentCommitBatch<LegacyOutboxDraft>(
                    commitId = "test-restore-split-without-bodies",
                    publications = listOf(
                        ContentPublicationMutation(
                            publication.copy(
                                acquisitions = publication.acquisitions.map { it.copy(availability = AcquisitionAvailability.PARTIAL) },
                            ),
                        ),
                    ),
                    rightsGrants = grants.map(::ContentRightsGrantMutation),
                    semantics = ContentCommitSemantics.REPLACE_PORTABLE_GRAPH,
                ),
            )
        }
        replaceRuntimeRightsWithDurableState()
    }

    private fun controller(foundation: ContentFoundationRuntime) =
        LocalTypedContentController(foundation, epubArchiveExtractor = null, nowEpochMillis = { 1 })

    private suspend fun <T> withFoundation(block: suspend (ContentFoundationRuntime) -> T): T {
        val database: Path = Files.createTempFile("shinsou-split", ".sqlite")
        val driver = JdbcSqliteDriver("jdbc:sqlite:${database.toAbsolutePath()}")
        return try {
            block(ContentFoundationRuntime(driver, syncModeProvider = { ContentSyncMode.V2_ACTIVE }))
        } finally {
            driver.close()
            Files.deleteIfExists(database)
        }
    }
}
