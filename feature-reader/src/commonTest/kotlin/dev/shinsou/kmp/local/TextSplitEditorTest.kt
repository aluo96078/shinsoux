package dev.shinsou.kmp.local

import dev.shinsou.kmp.content.acquisition.RICH_OUTLINE_PLANNER_VERSION
import dev.shinsou.kmp.content.acquisition.TextSplitChapterKind
import dev.shinsou.kmp.content.acquisition.TextSplitPlan
import dev.shinsou.kmp.content.acquisition.TextSplitPlanSource
import dev.shinsou.kmp.content.acquisition.detectTextOutline
import dev.shinsou.kmp.contract.LocalTextSizeSplit
import dev.shinsou.kmp.contract.LocalTextSplitAlternative
import dev.shinsou.kmp.contract.LocalTextSplitEntry
import dev.shinsou.kmp.contract.LocalTextSplitKind
import dev.shinsou.kmp.contract.LocalTextSplitQuestion
import dev.shinsou.kmp.contract.LocalTextSplitSource
import dev.shinsou.kmp.contract.LocalTextSplitSuspicion
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** The pure plan editor behind the split preview (docs/architecture/0009 section 3.5). */
class TextSplitEditorTest {
    private fun body(chars: Int = 400): String = "這是內文。".repeat(chars / 5)

    private fun novel(chapters: Int, numbers: List<Int> = (1..chapters).toList()): String = buildString {
        numbers.forEach { number ->
            append("第").append(number).append("章 標題").append(number).append("\n\n")
            append(body()).append("\n\n")
        }
    }

    private fun questionOf(text: String, name: String = "story.txt"): LocalTextSplitQuestion {
        val outline = detectTextOutline(text)
        val plan = TextSplitPlan.fromOutline(outline, text)
        return buildTextSplitQuestion(name, text, DetectedSplit(outline, plan), previousPlanTooLarge = false, cancellationCheckpoint = {})
    }

    @Test
    fun anUntouchedPreviewMakesTheDefaultPlanAndIsNotAdjusted() {
        val text = "前言一段說明。\n\n" + novel(5)
        val outline = detectTextOutline(text)
        val view = TextSplitEditor(questionOf(text)).view()

        assertEquals(TextSplitPlan.fromOutline(outline, text), view.plan())
        assertFalse(view.plan().userAdjusted)
        assertFalse(view.isAdjusted)
        assertEquals(6, view.summary.chapterCount)
        assertEquals(TextSplitChapterKind.LEADING, view.plan().chapters.first().kind)
    }

    @Test
    fun uncheckingAChapterMergesItIntoThePreviousOne() {
        val text = novel(5)
        val editor = TextSplitEditor(questionOf(text))
        val untouched = editor.view()
        val starts = untouched.plan().chapters.map { it.startUtf16 }

        val view = editor.view(untouched.withChecked(2, false))

        assertEquals(4, view.summary.chapterCount)
        assertEquals(starts - starts[2], view.plan().chapters.map { it.startUtf16 })
        assertFalse(view.row(2).checked)
        assertEquals(untouched.row(1).lengthChars + untouched.row(2).lengthChars, view.row(1).lengthChars)
        view.plan().validateAgainst(text)
        // Checking it again restores the plan.
        assertEquals(untouched.plan(), editor.view(view.withChecked(2, true)).plan())
    }

    @Test
    fun theFirstChapterCannotBeUnchecked() {
        val editor = TextSplitEditor(questionOf(novel(3)))
        val view = editor.view()

        assertFalse(view.row(0).canUncheck)
        assertTrue(view.row(1).canUncheck)
        val attempted = view.withChecked(0, false)
        assertEquals(view.edits, attempted)
        assertTrue(editor.view(attempted).row(0).checked)
        assertEquals(0, editor.view(attempted).plan().chapters.first().startUtf16)
    }

    @Test
    fun renamingATitleChangesThePlanAndRenamingItBackClearsIt() {
        val editor = TextSplitEditor(questionOf(novel(3)))
        val view = editor.view()
        val detected = view.row(1).title

        val renamedEdits = view.withTitle(1, "  序幕\n決戰 ")
        val renamed = editor.view(renamedEdits)
        assertEquals("序幕 決戰", renamed.row(1).title)
        assertTrue(renamed.row(1).renamed)
        assertEquals("序幕 決戰", renamed.plan().chapters[1].title)
        assertEquals(TextSplitChapterKind.HEADING, renamed.plan().chapters[1].kind)
        assertTrue(renamed.plan().userAdjusted)

        val restored = editor.view(renamed.withTitle(1, detected))
        assertFalse(restored.row(1).renamed)
        assertFalse(restored.isAdjusted)
        assertEquals(view.plan(), restored.plan())
        // A blank title clears too.
        assertFalse(editor.view(renamed.withTitle(1, "   ")).row(1).renamed)
    }

    @Test
    fun aNamedLeadingOrPartChapterBecomesAHeading() {
        val text = "前言。\n\n" + novel(2)
        val view = TextSplitEditor(questionOf(text)).view()
        assertEquals(LocalTextSplitKind.LEADING, view.row(0).kind)

        val renamed = TextSplitEditor(questionOf(text)).view(view.withTitle(0, "序"))

        assertEquals(LocalTextSplitKind.HEADING, renamed.row(0).kind)
        assertEquals(TextSplitChapterKind.HEADING, renamed.plan().chapters[0].kind)
        assertEquals("序", renamed.plan().chapters[0].title)
    }

    @Test
    fun aVolumeIsKeptAsThePrefixOfItsChapters() {
        val text = buildString {
            append("第一卷 起源\n\n")
            repeat(3) { n -> append("第").append(n + 1).append("章 標題").append(n + 1).append("\n\n").append(body()).append("\n\n") }
            append("第二卷 風起\n\n")
            repeat(3) { n -> append("第").append(n + 4).append("章 標題").append(n + 4).append("\n\n").append(body()).append("\n\n") }
        }
        val view = TextSplitEditor(questionOf(text)).view()

        val volumes = (0 until view.rowCount).map { view.row(it).volumeTitle }
        assertTrue(volumes.any { it == "第一卷 起源" }, "volumes: $volumes")
        assertTrue(volumes.any { it == "第二卷 風起" }, "volumes: $volumes")
        // The prefix survives into the plan, which is what the library names the chapters by.
        assertEquals(volumes, view.plan().chapters.map { it.volumeTitle })
        assertEquals(TextSplitPlan.fromOutline(detectTextOutline(text), text), view.plan())
    }

    @Test
    fun sizeSplitsCutAtParagraphBoundaries() {
        val text = buildString { repeat(1500) { n -> append("第 ").append(n).append(" 段，").append("沒有標題的文字。".repeat(10)).append("\n\n") } }
        val question = questionOf(text)
        val editor = TextSplitEditor(question)

        TEXT_SPLIT_SECTION_CHARS.forEach { chars ->
            val view = editor.view(TextSplitEdits().withMode(TextSplitMode.BySize(chars)))
            val plan = view.plan()
            assertTrue(plan.chapters.size >= 2, "$chars: ${plan.chapters.size} sections")
            plan.chapters.drop(1).forEach { chapter ->
                val start = chapter.startUtf16
                assertEquals('\n', text[start - 1], "a section starts on a line start")
                assertEquals('\n', text[start - 2], "after a blank line, at a paragraph boundary")
            }
            assertTrue(plan.chapters.all { it.kind == TextSplitChapterKind.PART })
            assertEquals((1..plan.chapters.size).toList(), plan.chapters.map { it.partNumber })
            assertTrue(plan.userAdjusted)
            plan.validateAgainst(text)
            assertTrue(view.summary.longestChars <= chars * 2, "no section is much past the requested length")
        }
    }

    @Test
    fun uncheckingAPartRenumbersTheOthers() {
        val text = buildString { repeat(400) { n -> append("第 ").append(n).append(" 段，").append("沒有標題的文字。".repeat(10)).append("\n\n") } }
        val editor = TextSplitEditor(questionOf(text))
        val sized = editor.view(TextSplitEdits().withMode(TextSplitMode.BySize(10_000)))
        val count = sized.rowCount
        assertTrue(count >= 4)

        val view = editor.view(sized.withChecked(1, false))

        assertEquals(count - 1, view.plan().chapters.size)
        assertEquals((1 until count).toList(), view.plan().chapters.map { it.partNumber })
        assertEquals(2, view.row(2).partNumber, "the list shows the number after the merge")
    }

    @Test
    fun theWholeBookIsOneChapter() {
        val text = novel(4)
        val editor = TextSplitEditor(questionOf(text))
        val view = editor.view(TextSplitEdits().withMode(TextSplitMode.WholeBook))

        assertEquals(1, view.plan().chapters.size)
        assertEquals(0, view.plan().chapters.single().startUtf16)
        assertEquals(1, view.summary.chapterCount)
        assertEquals(text.length, view.summary.longestChars)
        assertTrue(view.plan().userAdjusted)
        view.plan().validateAgainst(text)
    }

    @Test
    fun theAdjustedFlagFollowsWhatTheUserChanged() {
        val editor = TextSplitEditor(questionOf(novel(4)))
        val untouched = editor.view()
        assertFalse(untouched.plan().userAdjusted)

        assertTrue(editor.view(untouched.withChecked(2, false)).plan().userAdjusted)
        assertTrue(editor.view(untouched.withTitle(1, "新標題")).plan().userAdjusted)
        assertTrue(editor.view(untouched.edits.withMode(TextSplitMode.BySize(20_000))).plan().userAdjusted)
        // Edits of another mode do not count in this one, and coming back finds them.
        val sizeThenBack = editor.view(untouched.withChecked(1, false).withMode(TextSplitMode.WholeBook).withMode(TextSplitMode.Detected))
        assertTrue(sizeThenBack.plan().userAdjusted)
        assertFalse(editor.view(untouched.edits.withMode(TextSplitMode.WholeBook).withMode(TextSplitMode.Detected)).plan().userAdjusted)
        // The flag is part of the plan's identity.
        assertNotEquals(untouched.plan().digest(), editor.view(untouched.withChecked(2, false)).plan().digest())
    }

    @Test
    fun plansAreDeterministicWhateverTheOrderOfTheEdits() {
        val editor = TextSplitEditor(questionOf(novel(8)))
        val base = editor.view()

        val one = editor.view(base.withChecked(3, false).let { editor.view(it).withChecked(5, false) }.let { editor.view(it).withTitle(2, "二") })
        val two = editor.view(base.withTitle(2, "二").let { editor.view(it).withChecked(5, false) }.let { editor.view(it).withChecked(3, false) })

        assertEquals(one.plan(), two.plan())
        assertEquals(one.plan().canonicalJson(), two.plan().canonicalJson())
        assertEquals(one.plan().digest(), editor.view(one.edits).plan().digest())
    }

    @Test
    fun theSuspiciousFilterListsTheFlaggedRowsEvenWhenTheyAreMerged() {
        // Chapter 5 comes twice: the second is a duplicate number.
        val text = novel(6, numbers = listOf(1, 2, 3, 4, 5, 5, 6))
        val editor = TextSplitEditor(questionOf(text))
        val view = editor.view()

        val flagged = view.suspiciousRows
        assertTrue(flagged.isNotEmpty(), "the repeated number is flagged")
        flagged.forEach { assertTrue(view.row(it).suspicions.isNotEmpty()) }
        assertEquals(flagged.size, view.summary.suspiciousCount)
        flagged.forEach { assertTrue((0 until view.rowCount).contains(it)) }

        val merged = editor.view(view.withChecked(flagged.first(), false))
        assertEquals(flagged, merged.suspiciousRows, "a merged row stays in the filter so it can be checked again")
        assertEquals(flagged.size - 1, merged.summary.suspiciousCount, "but it no longer counts as a chapter")
    }

    @Test
    fun theSummaryHasTheShortestMedianAndLongestChapter() {
        val view = TextSplitEditor(syntheticQuestion(listOf(0, 10, 40, 100, 300), textLength = 1000)).view()
        // Lengths 10, 30, 60, 200, 700 (the first row runs from 0).
        assertEquals(TextSplitSummary(5, 10, 60, 700, 0), view.summary)
        // Merging the 30 into the 10 leaves 40, 60, 200, 700: an even count has the mean of the middle two.
        val editor = TextSplitEditor(syntheticQuestion(listOf(0, 10, 40, 100, 300), 1000))
        val merged = editor.view(editor.view().withChecked(1, false))
        assertEquals(TextSplitSummary(4, 40, 130, 700, 0), merged.summary)
    }

    @Test
    fun aPlanTooBigForTheStoreIsDetectedBeforeImportAndMergingFixesIt() {
        val longTitle = "章".repeat(200)
        val starts = (0 until 10_000).map { it * 10 }
        val question = syntheticQuestion(starts, textLength = 100_000, title = { longTitle })
        val editor = TextSplitEditor(question)

        val view = editor.view()
        assertTrue(view.exceedsStorage(), "estimate ${view.storageEstimateChars()} of ${view.storageLimitChars}")
        // 10,000 rows build and answer in a blink: nothing is copied per row until it is asked for.
        assertEquals(10_000, view.rowCount)
        assertEquals(10_000, view.summary.chapterCount)

        var edits = view.edits
        (1 until 10_000 step 2).forEach { edits = editor.view(edits).withChecked(it, false) }
        val merged = editor.view(edits)
        assertEquals(5_000, merged.summary.chapterCount)
        assertFalse(merged.exceedsStorage())
    }

    @Test
    fun theQuestionHoldsContextAroundEachHeadingButNotTheText() {
        val text = "序言最後一行文字。\n\n第1章 開始\n\n" + body() + "\n\n第2章 繼續\n\n" + body() + "\n"
        val question = questionOf(text)

        val second = question.detected.single { it.title == "第2章 繼續" }
        assertTrue(second.contextBefore.endsWith("這是內文。"))
        assertTrue(second.contextBefore.length <= 24)
        assertTrue(second.contextAfter.startsWith("這是內文。"))
        assertTrue(second.contextAfter.length <= 32)
        assertEquals(text.length, question.textLength)
        assertEquals(TEXT_SPLIT_SECTION_CHARS, question.sizeSplits.map { it.sectionChars })
        assertTrue(question.detected.none { it.contextAfter.contains('\n') || it.contextBefore.contains('\n') })
    }

    @Test
    fun theViewIsADeterministicFunctionOfItsInputs() {
        val editor = TextSplitEditor(questionOf(novel(5)))
        val edits = editor.view().withChecked(2, false)
        val first = editor.view(edits)
        val second = TextSplitEditor(editor.question).view(edits)

        assertContentEquals(first.plan().chapters, second.plan().chapters)
        assertEquals(first.summary, second.summary)
        assertEquals(editor.modes, TextSplitEditor(editor.question).modes)
    }

    @Test
    fun aQuestionWithSeveralSourcesOffersThemAsModesAndMakesPlansOfTheChosenOne() {
        val base = syntheticQuestion(listOf(0, 1_000, 2_000, 3_000), textLength = 4_000)
        val headings = syntheticQuestion(listOf(0, 2_000), textLength = 4_000) { "H$it" }.detected
        val question = base.copy(
            source = LocalTextSplitSource.NAVIGATION,
            alternatives = listOf(LocalTextSplitAlternative(LocalTextSplitSource.HEADINGS, headings)),
        )
        val editor = TextSplitEditor(question)

        assertEquals(
            listOf(TextSplitMode.Detected, TextSplitMode.FromSource(LocalTextSplitSource.HEADINGS), TextSplitMode.BySize(10_000), TextSplitMode.WholeBook),
            editor.modes,
        )
        // The detected rows are the preferred source's, and its plan says so.
        val preferred = editor.view().plan()
        assertEquals(TextSplitPlanSource.NAVIGATION, preferred.source)
        assertEquals(RICH_OUTLINE_PLANNER_VERSION, preferred.plannerVersion)
        assertEquals(4, preferred.chapters.size)
        assertEquals(LocalTextSplitSource.NAVIGATION, editor.view().source)
        // Switching the source is choosing another plan the planner made, not adjusting one.
        val switched = editor.view(TextSplitEdits().withMode(TextSplitMode.FromSource(LocalTextSplitSource.HEADINGS)))
        assertEquals(listOf("H0", "H1"), switched.plan().chapters.map { it.title })
        assertEquals(TextSplitPlanSource.HEADINGS, switched.plan().source)
        assertFalse(switched.plan().userAdjusted)
        assertEquals(2, switched.summary.chapterCount)
        // Edits are kept per mode, and renaming a row of the switched source makes the plan an adjusted one of that source.
        val renamed = editor.view(switched.withTitle(1, "My title")).plan()
        assertTrue(renamed.userAdjusted)
        assertEquals(TextSplitPlanSource.HEADINGS, renamed.source)
        assertEquals(listOf("H0", "My title"), renamed.chapters.map { it.title })
        // A cut by size or the whole book is no planner's plan.
        assertEquals(TextSplitPlanSource.DETECTOR, editor.view(TextSplitEdits().withMode(TextSplitMode.WholeBook)).plan().source)
        assertEquals(0, editor.view(TextSplitEdits().withMode(TextSplitMode.WholeBook)).plan().plannerVersion)
        // The plans of the sources are different publications.
        assertNotEquals(preferred.digest(), switched.plan().digest())
    }

    @Test
    fun aTxtQuestionIsTheDetectorsAndItsPlanIsWhatItAlwaysWas() {
        val text = novel(3)
        val view = TextSplitEditor(questionOf(text)).view()
        assertEquals(LocalTextSplitSource.DETECTOR, view.source)
        assertEquals(TextSplitPlanSource.DETECTOR, view.plan().source)
        assertEquals(0, view.plan().plannerVersion)
        assertFalse("source" in view.plan().canonicalJson())
        assertEquals(listOf(TextSplitMode.Detected, TextSplitMode.BySize(10_000), TextSplitMode.BySize(20_000), TextSplitMode.BySize(50_000), TextSplitMode.WholeBook), TextSplitEditor(questionOf(text)).modes)
    }

    private fun syntheticQuestion(
        starts: List<Int>,
        textLength: Int,
        title: (Int) -> String = { "第${it + 1}章" },
    ) = LocalTextSplitQuestion(
        documentName = "synthetic.txt",
        textLength = textLength,
        detected = starts.mapIndexed { index, start ->
            LocalTextSplitEntry(
                startUtf16 = start,
                title = title(index),
                kind = LocalTextSplitKind.HEADING,
                partNumber = null,
                volumeTitle = null,
                suspicions = emptySet<LocalTextSplitSuspicion>(),
                contextBefore = "",
                contextAfter = "",
            )
        },
        sizeSplits = listOf(LocalTextSizeSplit(10_000, listOf(0))),
        detectorVersion = 1,
    )
}
