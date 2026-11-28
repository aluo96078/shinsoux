package dev.shinsou.kmp.local

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.shinsou.kmp.content.ContentFoundationRuntime
import dev.shinsou.kmp.content.acquisition.LargeTextRules
import dev.shinsou.kmp.content.acquisition.TEXT_OUTLINE_DETECTOR_VERSION
import dev.shinsou.kmp.content.acquisition.TextSplitChapter
import dev.shinsou.kmp.content.acquisition.TextSplitChapterKind
import dev.shinsou.kmp.content.acquisition.TextSplitPlan
import dev.shinsou.kmp.content.acquisition.isLargeTextPlanVersion
import dev.shinsou.kmp.content.transaction.ContentSyncMode
import dev.shinsou.kmp.contract.ImportedDocument
import dev.shinsou.kmp.domain.content.ContentRepresentation
import java.nio.file.Files
import java.nio.file.Path
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Stage S4 of docs/architecture/0011 on small synthetic texts (the limit the routing guards is lowered): what a large text
 * import leaves in the store, that an import that was interrupted is continued by the next one, that cancelling leaves
 * nothing but the blobs the next import takes up, and that duplicates are found without reading the book whole.
 */
class LocalLargeTextPublishTest {
    private val limit = 64L * 1024
    private val chapterCount = 36
    private val book: String = buildString {
        repeat(chapterCount) { chapter ->
            append("第").append(chapter + 1).append("章 题").append(chapter + 1).append('\n')
            repeat(40) { paragraph ->
                append("段落").append(chapter).append('-').append(paragraph).append("的内容，").append("字".repeat(20 + paragraph)).append("\n\n")
            }
        }
    }
    private val bytes = book.encodeToByteArray()

    /** A library on disk that can be opened again, as an app is after it was killed. */
    private class Lab : AutoCloseable {
        val directory: Path = Files.createTempDirectory("shinsou-large-publish")
        private val drivers = ArrayList<JdbcSqliteDriver>()

        fun open(legacyLimit: Long): Env {
            val driver = JdbcSqliteDriver("jdbc:sqlite:${directory.resolve("db.sqlite").toAbsolutePath()}").also(drivers::add)
            val blobs = directory.resolve("blobs").also(Files::createDirectories)
            val foundation = ContentFoundationRuntime(driver, blobs.toString(), syncModeProvider = { ContentSyncMode.V2_ACTIVE })
            val controller = LocalTypedContentController(
                foundation,
                epubArchiveExtractor = null,
                nowEpochMillis = { 1_700_000_000_000L },
                legacyTextLimitBytes = legacyLimit,
            )
            return Env(foundation, controller, blobs)
        }

        /** The app is killed: nothing is given up, the database file is let go and the next [open] starts from what is on disk. */
        fun kill() {
            drivers.forEach { it.close() }
            drivers.clear()
        }

        override fun close() {
            kill()
            directory.toFile().deleteRecursively()
        }
    }

    private class Env(val foundation: ContentFoundationRuntime, val controller: LocalTypedContentController, val blobs: Path) {
        val scratchEntries: List<String>
            get() = blobs.resolve("import-scratch").toFile().list()?.toList().orEmpty()

        /** Every file the blob store keeps, bodies and stages. */
        val blobFiles: Int
            get() = blobs.toFile().walkTopDown().count { it.isFile && !it.path.contains("import-scratch") }

        fun storedText(): String = storedUnits().joinToString("")

        fun storedUnits(): List<String> {
            val publication = foundation.publications.all().single()
            return publication.acquisitions.single().orderedUnits().map { unit ->
                val representation = unit.latestManifest!!.representations.single() as ContentRepresentation.PlainText
                foundation.blobStore.read(representation.resource.blob)!!.decodeToString()
            }
        }
    }

    private fun document(name: String = "story.txt") = ImportedDocument(name, bytes)

    /** A checkpoint that cancels once [chapters] chapters have been published. */
    private fun cancelAfter(env: Env, chapters: Int): () -> Unit = {
        if (env.foundation.blobStore.count >= chapters) throw CancellationException("cancelled")
    }

    @Test
    fun aLargeTextIsOneUnitPerChapterAndEachChapterOpensWithItsOwnBlocks() {
        Lab().use { lab ->
            val env = lab.open(limit)
            val prepared = env.controller.prepare(document())
            assertEquals(0, env.foundation.publications.all().size, "nothing is committed before the commit")
            assertTrue(prepared.content.chapters.size >= 10, "the chapters of the headings: ${prepared.content.chapters.size}")
            assertTrue(env.scratchEntries.isEmpty(), "the text's scratch files are gone once it is staged: ${env.scratchEntries}")
            assertTrue(prepared.commit())
            prepared.abandon()

            val content = prepared.content
            assertEquals(content.chapters.size, env.foundation.blobStore.count)
            assertEquals(0, env.foundation.blobStore.pendingReceiptCount)
            assertEquals(book, env.storedText())
            val publication = env.foundation.publications.all().single()
            val plan = TextSplitPlan.fromCanonicalJson(requireNotNull(publication.acquisitions.single().splitPlanJson))
            assertTrue(isLargeTextPlanVersion(plan.detectorVersion), "the plan records the large-text rules")
            assertEquals(content.chapters.size, plan.chapters.size)
            content.chapters.forEachIndexed { index, chapter ->
                assertTrue(env.controller.isCommitted(chapter.chapterUrl))
                val session = assertNotNull(env.controller.load(chapter.chapterUrl), "chapter $index opens")
                assertTrue(session.canonicalText.orEmpty().isNotEmpty())
                assertTrue(chapter.itemCount > 0, "chapter $index has blocks")
            }
            // The library lists the book again after a start, from the outline and a unit at a time.
            assertEquals(content.chapters.map { it.chapterUrl }, env.controller.legacyProjectionCandidates().single().chapters.map { it.chapterUrl })
        }
    }

    @Test
    fun aPositionInAChapterOfALargeTextIsAPositionTheReaderResolvesAgain() {
        Lab().use { lab ->
            val env = lab.open(limit)
            val prepared = env.controller.prepare(document())
            assertTrue(prepared.commit())
            prepared.abandon()
            val url = prepared.content.chapters[prepared.content.chapters.size / 2].chapterUrl
            val session = assertNotNull(env.controller.load(url))
            val navigation = session.content.navigation as dev.shinsou.kmp.domain.content.PlainTextNavigation
            // Every block has a locator that finds its block again: what reading progress and annotations are kept by.
            (0 until navigation.itemCount).forEach { index ->
                assertEquals(index, navigation.indexOf(navigation.locatorAt(index)))
            }
            val text = session.canonicalText.orEmpty()
            val middle = navigation.locatorForOffset(text.length / 2)
            assertTrue(navigation.indexOf(middle) != null)
            // The same chapter opened again (another session, as after a restart) gives the same block ids.
            val again = assertNotNull(env.controller.load(url)).content.navigation as dev.shinsou.kmp.domain.content.PlainTextNavigation
            assertEquals(navigation.representation.blocks.map { it.blockId }, again.representation.blocks.map { it.blockId })
        }
    }

    @Test
    fun theBlocksOfAChapterAreItsParagraphsAndLieInsideItsText() {
        Lab().use { lab ->
            val env = lab.open(limit)
            env.controller.prepare(document()).let { assertTrue(it.commit()); it.abandon() }
            val publication = env.foundation.publications.all().single()
            publication.acquisitions.single().orderedUnits().forEach { unit ->
                val representation = unit.latestManifest!!.representations.single() as ContentRepresentation.PlainText
                val text = env.foundation.blobStore.read(representation.resource.blob)!!.decodeToString()
                assertEquals(representation.canonicalUtf16Length, text.length)
                representation.blocks.forEach { block ->
                    assertTrue(block.startUtf16 in 0..block.endUtf16 && block.endUtf16 <= text.length)
                    assertTrue(text.substring(block.startUtf16, block.endUtf16).isNotBlank())
                }
                assertEquals(representation.blocks.map { it.blockId }.distinct().size, representation.blocks.size)
            }
        }
    }

    @Test
    fun anImportCancelledPartwayLeavesNoReceiptsAndNoScratchAndTheNextImportContinues() {
        Lab().use { lab ->
            val env = lab.open(limit)
            val failure = assertFailsWith<CancellationException> {
                env.controller.prepare(document(), cancellationCheckpoint = cancelAfter(env, 10))
            }
            assertNotNull(failure)
            assertEquals(0, env.foundation.blobStore.pendingReceiptCount, "the receipts are given up")
            assertTrue(env.scratchEntries.isEmpty(), "no scratch file: ${env.scratchEntries}")
            assertEquals(0, env.foundation.publications.all().size, "no book")
            assertEquals(10, env.foundation.blobStore.count, "the chapters published stay for the next import")

            val prepared = env.controller.prepare(document())
            assertTrue(prepared.commit())
            prepared.abandon()
            assertEquals(prepared.content.chapters.size, env.foundation.blobStore.count, "the first ten chapters were not published again")
            assertEquals(book, env.storedText())
        }
    }

    @Test
    fun anImportThatWasKilledPartwayIsContinuedByTheNextRunOfTheApp() {
        Lab().use { lab ->
            val first = lab.open(limit)
            assertFailsWith<CancellationException> {
                first.controller.prepare(document(), cancellationCheckpoint = cancelAfter(first, 14))
            }
            val filesAfterTheFirst = first.blobFiles
            // The process dies: nothing of this foundation is kept but what is on disk.
            lab.kill()

            val second = lab.open(limit)
            assertEquals(0, second.foundation.blobStore.pendingReceiptCount, "a receipt does not outlive its process")
            assertEquals(14, second.foundation.blobStore.count, "the published chapters are on disk")
            val prepared = second.controller.prepare(document())
            assertTrue(prepared.commit())
            prepared.abandon()
            assertEquals(prepared.content.chapters.size, second.foundation.blobStore.count)
            assertEquals(filesAfterTheFirst + prepared.content.chapters.size - 14, second.blobFiles, "only the missing chapters were written")
            assertEquals(book, second.storedText())
            assertTrue(second.scratchEntries.isEmpty())
        }
    }

    @Test
    fun theChaptersOfAnImportThatWasNeverContinuedAreCollectedByRecovery() {
        Lab().use { lab ->
            val env = lab.open(limit)
            assertFailsWith<CancellationException> {
                env.controller.prepare(document(), cancellationCheckpoint = cancelAfter(env, 8))
            }
            assertEquals(8, env.foundation.blobStore.count)
            // Recovery finds the orphans, then removes them on a later pass.
            val firstPass = env.foundation.recoverOrphanedBlobs(nowEpochMillis = System.currentTimeMillis() + 1, minimumAgeMillis = 0)
            val secondPass = env.foundation.recoverOrphanedBlobs(nowEpochMillis = System.currentTimeMillis() + 2, minimumAgeMillis = 0)
            assertEquals(8, firstPass.discoveredCount, "eight orphans found: $firstPass")
            assertEquals(8, secondPass.removedCount, "and removed on the next pass: $secondPass")
            assertEquals(0, env.foundation.blobStore.count, "and collected")
            assertEquals(0, env.blobFiles, "their files are gone")
        }
    }

    @Test
    fun theSameFileImportedAgainIsTheBookItIsAndWritesNothing() {
        Lab().use { lab ->
            val env = lab.open(limit)
            val first = env.controller.prepare(document())
            assertTrue(first.commit())
            first.abandon()
            val files = env.blobFiles
            val book1 = env.foundation.publications.all().single().key

            // Another name, the same bytes: the same book, found without staging it again.
            val second = env.controller.prepare(document("another name.txt"))
            assertEquals(first.content.chapters.map { it.chapterUrl }, second.content.chapters.map { it.chapterUrl })
            assertTrue(second.commit(), "it still has its bodies")
            second.abandon()
            assertEquals(files, env.blobFiles, "no chapter was written again")
            assertEquals(1, env.foundation.publications.all().size)
            assertEquals(book1, env.foundation.publications.all().single().key)
            assertTrue(env.scratchEntries.isEmpty())
        }
    }

    @Test
    fun aPlanOfOneChapterOfALargeTextIsStillOneUnitUnderItsOwnImportId() {
        Lab().use { lab ->
            val env = lab.open(limit)
            val one = TextSplitPlan(
                detectorVersion = TEXT_OUTLINE_DETECTOR_VERSION,
                chapters = listOf(TextSplitChapter(0, "All", TextSplitChapterKind.HEADING)),
            )
            // A chapter holds at most 8 MiB, so the text is cut anyway when it is longer; this one is shorter.
            assertTrue(bytes.size < LargeTextRules.MAX_CHAPTER_UTF8_BYTES)
            val prepared = env.controller.prepare(document(), splitPlan = one)
            assertTrue(prepared.commit())
            prepared.abandon()
            assertEquals(1, prepared.content.chapters.size)
            assertEquals(book, env.storedText())
            // It is not the book an in-memory import of the file makes: that has another key.
            val key = env.foundation.publications.all().single().key
            assertNotEquals(key, env.controller.publicationKeyFor("local-plain_text:sha256:" + dev.shinsou.kmp.crypto.Sha256.hex(bytes)))
        }
    }

    @Test
    fun aPlanTheUserMadeIsTheCutOfTheBook() {
        Lab().use { lab ->
            val env = lab.open(limit)
            val starts = listOf(0, book.indexOf("第10章 "), book.indexOf("第20章 "))
            val plan = TextSplitPlan(
                TEXT_OUTLINE_DETECTOR_VERSION,
                starts.mapIndexed { index, start -> TextSplitChapter(start, "part ${index + 1}", TextSplitChapterKind.HEADING) },
                userAdjusted = true,
            )
            val prepared = env.controller.prepare(document(), splitPlan = plan)
            assertTrue(prepared.commit())
            prepared.abandon()
            assertEquals(3, prepared.content.chapters.size)
            assertEquals(listOf("part 1", "part 2", "part 3"), prepared.content.chapters.map { it.title })
            assertEquals(listOf(book.substring(0, starts[1]), book.substring(starts[1], starts[2]), book.substring(starts[2])), env.storedUnits())
        }
    }

    @Test
    fun aFileUnderTheLimitStaysOnTheInMemoryPathAndWritesNoScratch() {
        Lab().use { lab ->
            val env = lab.open(Int.MAX_VALUE.toLong())
            val prepared = env.controller.prepare(document())
            assertTrue(prepared.commit())
            prepared.abandon()
            assertTrue(env.scratchEntries.isEmpty())
            // An unsplit text is one unit under the id of the file; no plan is in its import id.
            assertEquals(1, env.foundation.publications.all().single().units.size)
        }
    }
}
