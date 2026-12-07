package dev.shinsou.kmp.content.acquisition

import dev.shinsou.kmp.content.blob.InMemoryContentBlobStore
import dev.shinsou.kmp.domain.content.ContentRepresentation
import dev.shinsou.kmp.domain.content.MAX_STORABLE_TEXT_BLOCKS
import dev.shinsou.kmp.domain.model.PublicationKey
import kotlinx.coroutines.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Stage S4 of docs/architecture/0011: a text too large to hold is published a chapter at a time. Everything here runs on
 * small synthetic texts through [TextAcquisitionService.acquireLargeSplit], whatever the size of the text is to the caller.
 */
class LargeTextAcquisitionTest {
    private val base = "local-plain_text:sha256:large-fixture"

    /** [chapters] chapters, each a heading and [paragraphs] one-line paragraphs, on a line start. */
    private fun book(chapters: Int, paragraphs: Int): String = buildString {
        repeat(chapters) { chapter ->
            append("第").append(chapter + 1).append("章 题").append(chapter + 1).append('\n')
            repeat(paragraphs) { paragraph -> append("段落").append(chapter).append('-').append(paragraph).append("的内容\n\n") }
        }
    }

    private fun planOf(text: String, chapters: Int): TextSplitPlan = TextSplitPlan(
        detectorVersion = detectorVersionWithLargeRules(TEXT_OUTLINE_DETECTOR_VERSION),
        chapters = (0 until chapters).map { index ->
            TextSplitChapter(text.indexOf("第${index + 1}章 "), "第${index + 1}章 题${index + 1}", TextSplitChapterKind.HEADING)
        },
    )

    private fun targetFor(plan: TextSplitPlan) = LocalAcquisitionTarget(
        publicationKey = PublicationKey("22222222-2222-4222-8222-222222222222"),
        publicationTitle = "Book",
        stableImportId = plan.largeImportId(base),
        unitTitle = "Book",
        contentRevision = 0,
        acquiredAtEpochMillis = 100,
    )

    private fun service(store: InMemoryContentBlobStore, checkpoint: () -> Unit = {}, asked: MutableList<Long>? = null) =
        TextAcquisitionService(store, authorizeOfflineStore = { asked?.add(it) }, cancellationCheckpoint = checkpoint)

    private fun acquire(
        text: String,
        plan: TextSplitPlan,
        store: InMemoryContentBlobStore,
        checkpoint: () -> Unit = {},
        progress: (Int, Int) -> Unit = { _, _ -> },
        asked: MutableList<Long>? = null,
    ) = service(store, checkpoint, asked).acquireLargeSplit(targetFor(plan), text, SourceTextEncoding.UTF_8, false, plan, progress)

    @Test
    fun theChaptersAreOneBlobEachAndTheirTextsJoinToTheText() {
        val text = book(chapters = 12, paragraphs = 30)
        val plan = planOf(text, 12)
        val store = InMemoryContentBlobStore()
        val asked = ArrayList<Long>()
        val result = acquire(text, plan, store, asked = asked)

        assertEquals(12, result.units.size)
        assertEquals(12, store.count)
        assertEquals(12, result.publishedBlobs.size)
        assertEquals(listOf(text.encodeToByteArray().size.toLong()), asked, "the bodies are authorized once, for their total")
        val bodies = result.representations.map { representation ->
            val plain = representation as ContentRepresentation.PlainText
            val body = requireNotNull(store.read(plain.resource.blob)).decodeToString()
            assertEquals(plain.canonicalUtf16Length, body.length)
            body
        }
        assertEquals(text, bodies.joinToString(""))
        assertEquals(12, result.units.map { it.key }.distinct().size)
        assertEquals(plan, result.metadata.splitPlan)
        assertEquals(12, result.metadata.publishedChapters)
        assertEquals(0, result.metadata.reusedChapters)
        assertTrue(result.acquisition.splitPlanJson == plan.canonicalJson())
    }

    @Test
    fun theBlocksOfAWholeBookStayWithinTheBudgetSharedOutByLength() {
        // 20 chapters of 10,000 paragraphs: 200,000 paragraphs, three times the budget.
        val text = book(chapters = 20, paragraphs = 10_000)
        val plan = planOf(text, 20)
        val result = acquire(text, plan, InMemoryContentBlobStore())

        val blocksOf = result.representations.map { (it as ContentRepresentation.PlainText).blocks }
        val total = blocksOf.sumOf { it.size }
        assertTrue(total <= LargeTextRules.BLOCK_BUDGET, "the book has $total blocks")
        assertTrue(total > LargeTextRules.BLOCK_BUDGET / 2, "and most of the budget is used: $total")
        assertEquals(total, result.metadata.blockCount)
        blocksOf.forEach { blocks ->
            assertTrue(blocks.isNotEmpty() && blocks.size <= MAX_STORABLE_TEXT_BLOCKS)
            // Ordered, disjoint, from the first paragraph to the last.
            blocks.zipWithNext().forEach { (left, right) -> assertTrue(left.endUtf16 <= right.startUtf16) }
            assertEquals(blocks.size, blocks.map { it.blockId }.distinct().size, "block ids are unique in a chapter")
        }
        // The chapters are about as long as each other, so have about the same share (paragraphs are merged a whole number to a block).
        assertTrue(blocksOf.minOf { it.size } > LargeTextRules.BLOCK_BUDGET / 20 / 2)
    }

    @Test
    fun aLongerChapterGetsMoreOfTheBudgetAndEveryChapterGetsAtLeastOneBlock() {
        assertEquals(1, largeBlockCap(chapterChars = 1, totalChars = Int.MAX_VALUE))
        assertEquals(MAX_STORABLE_TEXT_BLOCKS, largeBlockCap(chapterChars = 10, totalChars = 10), "the whole budget in one chapter is no more than a manifest stores")
        assertTrue(largeBlockCap(chapterChars = 400, totalChars = 1_000) > largeBlockCap(chapterChars = 100, totalChars = 1_000))
        // A chapter's own headings do not cut its blocks: 40 headings in a chapter that may have 8 blocks is no failure.
        val heady = (0 until 40).joinToString("") { "第${it + 1}章 假标题\n正文$it\n\n" }
        assertEquals(8, largeBlockRanges(heady, 8) {}.size)
    }

    @Test
    fun aPlanOfOneChapterIsStillABookOfItsPlanNotAnUnsplitText() {
        val text = book(chapters = 1, paragraphs = 5)
        val plan = planOf(text, 1)
        assertNotEquals(base, plan.largeImportId(base))
        assertEquals(base, plan.splitImportId(base), "an in-memory single chapter keeps the import id of the file")
        val result = acquire(text, plan, InMemoryContentBlobStore())
        assertEquals(1, result.units.size)
        assertFailsWith<IllegalArgumentException> {
            // The target of a text under the id of the file itself is not one of a large text.
            service(InMemoryContentBlobStore()).acquireLargeSplit(
                targetFor(plan).copy(stableImportId = base),
                text,
                SourceTextEncoding.UTF_8,
                false,
                plan,
            )
        }
    }

    @Test
    fun aChapterOverTheByteLimitIsRefusedBeforeAnythingIsWritten() {
        val body = "字".repeat(LargeTextRules.MAX_CHAPTER_UTF8_BYTES / 3 + 10)
        val text = "第1章 一\n$body\n"
        val plan = planOf(text, 1)
        val store = InMemoryContentBlobStore()
        assertFailsWith<IllegalArgumentException> { acquire(text, plan, store) }
        assertEquals(0, store.count)
    }

    @Test
    fun anImportThatWasInterruptedIsContinuedNotStartedOver() {
        val text = book(chapters = 10, paragraphs = 20)
        val plan = planOf(text, 10)
        val store = InMemoryContentBlobStore()
        // The first import is cancelled once six chapters are published.
        assertFailsWith<CancellationException> {
            acquire(text, plan, store, progress = { done, _ -> if (done == 6) throw CancellationException("cancelled") })
        }
        assertEquals(6, store.count, "the chapters published stay, as blobs nobody holds")
        assertEquals(0, store.pendingReceiptCount, "the receipts are given up")

        val resumed = acquire(text, plan, store)
        assertEquals(6, resumed.metadata.reusedChapters)
        assertEquals(4, resumed.metadata.publishedChapters)
        assertEquals(10, store.count, "no chapter is in the store twice")

        // The book is what an import that was never interrupted makes.
        val fresh = acquire(text, plan, InMemoryContentBlobStore())
        assertEquals(fresh.publicationDraft, resumed.publicationDraft)
    }

    @Test
    fun anInterruptedImportOfAnotherTextOrPlanDoesNotLendItsChapters() {
        val text = book(chapters = 6, paragraphs = 10)
        val plan = planOf(text, 6)
        val store = InMemoryContentBlobStore()
        assertFailsWith<CancellationException> {
            acquire(text, plan, store, progress = { done, _ -> if (done == 3) throw CancellationException("cancelled") })
        }
        // Another import id (another file, another plan) has other blob ids: nothing is claimed.
        val other = service(store).acquireLargeSplit(
            targetFor(plan).copy(stableImportId = plan.largeImportId("local-plain_text:sha256:another-file")),
            text,
            SourceTextEncoding.UTF_8,
            false,
            plan,
        )
        assertEquals(0, other.metadata.reusedChapters)
        assertEquals(3 + 6, store.count)
    }

    @Test
    fun cancellationInsideAChapterGivesUpTheReceiptsAndLeavesNoStage() {
        val text = book(chapters = 8, paragraphs = 40)
        val plan = planOf(text, 8)
        val store = InMemoryContentBlobStore()
        var calls = 0
        assertFailsWith<CancellationException> {
            acquire(text, plan, store, checkpoint = { if (++calls == 700) throw CancellationException("cancelled") })
        }
        assertEquals(0, store.pendingReceiptCount)
        assertEquals(0, store.liveStageCount, "no stage is left open")
    }

    @Test
    fun theWholeGraphIsCheckedBeforeAnyBlobIsWritten() {
        val text = book(chapters = 3, paragraphs = 3)
        val plan = planOf(text, 3)
        val store = InMemoryContentBlobStore()
        // A plan with a chapter that starts outside the text is invalid before the first write.
        val invalid = TextSplitPlan(
            plan.detectorVersion,
            plan.chapters + TextSplitChapter(text.length + 10, "x", TextSplitChapterKind.HEADING),
        )
        assertFailsWith<IllegalArgumentException> { acquire(text, invalid, store) }
        assertEquals(0, store.count)
        // A refusal by the offline store policy is before the first write too.
        assertFailsWith<IllegalStateException> {
            TextAcquisitionService(store, authorizeOfflineStore = { error("not allowed") })
                .acquireLargeSplit(targetFor(plan), text, SourceTextEncoding.UTF_8, false, plan)
        }
        assertEquals(0, store.count)
    }
}
