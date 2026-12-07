package dev.shinsou.kmp.local

import dev.shinsou.kmp.content.acquisition.EpubAcquisitionRequest
import dev.shinsou.kmp.content.acquisition.EpubAcquisitionService
import dev.shinsou.kmp.content.acquisition.EpubReadingAnalysis
import dev.shinsou.kmp.content.acquisition.TextSplitPlanSource
import dev.shinsou.kmp.content.blob.InMemoryContentBlobStore
import dev.shinsou.kmp.contract.LocalTextSplitKind
import dev.shinsou.kmp.contract.LocalTextSplitSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The split question of a rich EPUB (docs/architecture/0010 stage R3): the preferred source's chapters, the others to switch to. */
class RichTextSplitQuestionTest {
    private fun prose(chars: Int) = (1..chars / 10 + 1).joinToString("") { "<p>這是內文，很長的一句。</p>" }

    private fun questionOf(book: SyntheticEpub) = run {
        val service = EpubAcquisitionService(InMemoryContentBlobStore(), SyntheticEpub.extractor(book.entries()))
        val prepared = service.prepare(EpubAcquisitionRequest(SyntheticEpub.baseTarget(), "archive".encodeToByteArray()))
        val rich = assertIs<EpubReadingAnalysis.Readable>(service.analyzeForReading(prepared)).book
        val plans = service.richOutlinePlans(prepared, rich)
        plans to buildRichTextSplitQuestion("book.epub", rich.text, plans, previousPlanTooLarge = false, cancellationCheckpoint = {})
    }

    @Test
    fun theQuestionOffersTheNavigationFirstAndTheOtherSourcesToSwitchTo() {
        val (plans, question) = questionOf(SyntheticEpub(documents = 4, imageEvery = 0, body = { "<h1>H$it</h1>${prose(1_500)}" }))

        assertEquals(LocalTextSplitSource.NAVIGATION, question.source)
        assertEquals(listOf("Chapter 1", "Chapter 2", "Chapter 3", "Chapter 4"), question.detected.map { it.title })
        assertTrue(question.detected.all { it.kind == LocalTextSplitKind.HEADING })
        assertEquals(listOf(LocalTextSplitSource.HEADINGS, LocalTextSplitSource.DETECTOR), question.alternatives.map { it.source })
        assertEquals(question.detected.map { it.startUtf16 }, plans.defaultPlan.chapters.map { it.startUtf16 })
        // Each chapter has a line of its text after the heading for the user to judge it by.
        assertTrue(question.detected.all { it.contextAfter.isNotBlank() })

        // The plan of the untouched preview is the planner's own, and the one of another source is another plan.
        val editor = TextSplitEditor(question)
        assertEquals(plans.defaultPlan, editor.view().plan())
        val headings = editor.view(TextSplitEdits().withMode(TextSplitMode.FromSource(LocalTextSplitSource.HEADINGS))).plan()
        assertEquals(plans.planFor(TextSplitPlanSource.HEADINGS), headings)
        assertFalse(headings.userAdjusted)
    }

    @Test
    fun aBookTheNavigationAndTheHeadingsCannotCutIsAskedAboutAsTheDetectors() {
        val (_, question) = questionOf(SyntheticEpub(documents = 3, imageEvery = 0, navLabels = emptyMap(), body = { "<p>短</p>" }))
        assertEquals(LocalTextSplitSource.DETECTOR, question.source)
        assertTrue(question.alternatives.isEmpty())
    }
}
