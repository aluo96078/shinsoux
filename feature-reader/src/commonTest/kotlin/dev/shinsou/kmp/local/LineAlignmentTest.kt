package dev.shinsou.kmp.local

import dev.shinsou.kmp.content.acquisition.TextSplitChapter
import dev.shinsou.kmp.content.acquisition.TextSplitChapterKind
import dev.shinsou.kmp.content.acquisition.TextSplitPlan
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The way back for an upgrade whose old text is not the new text without what was inserted (docs/architecture/0010 section 3.10). */
class LineAlignmentTest {
    private val old = "第一章\n甲乙丙\n丁戊己\n第二章\n庚辛壬\n"

    /** The new text has picture lines and a line the old one lacks, and keeps the others in order. */
    private val new = "￼\n第一章\n甲乙丙\n新增的一行\n丁戊己\n￼\n第二章\n庚辛壬\n"

    @Test
    fun aLineTheNewTextKeepsIsFoundWherePicturesAndNewLinesAreBetween() {
        val alignment = LineAlignment(old, new)
        // Each old line start maps to the start of the same line in the new text, and the characters inside a line keep their place.
        assertEquals(new.indexOf("第一章"), alignment.forward(old.indexOf("第一章")))
        assertEquals(new.indexOf("甲乙丙") + 1, alignment.forward(old.indexOf("甲乙丙") + 1))
        assertEquals(new.indexOf("丁戊己") + 2, alignment.forward(old.indexOf("丁戊己") + 2))
        assertEquals(new.indexOf("第二章"), alignment.forward(old.indexOf("第二章")))
        assertEquals(new.indexOf("庚辛壬"), alignment.forward(old.indexOf("庚辛壬")))
    }

    @Test
    fun theMappingNeverGoesBackwardAndNeverLeavesTheText() {
        val alignment = LineAlignment(old, new)
        var previous = 0
        for (offset in 0..old.length) {
            val mapped = alignment.forward(offset)
            assertTrue(mapped >= previous && mapped <= new.length, "offset $offset -> $mapped")
            previous = mapped
        }
    }

    @Test
    fun aCutIsMappedToTheLinesItStartedAt() {
        val alignment = LineAlignment(old, new)
        val plan = TextSplitPlan(
            detectorVersion = 1,
            chapters = listOf(
                TextSplitChapter(0, "第一章", TextSplitChapterKind.HEADING),
                TextSplitChapter(old.indexOf("第二章"), "第二章", TextSplitChapterKind.HEADING),
            ),
            userAdjusted = true,
        )

        val mapped = mappedPlan(plan, new, OffsetTranslation(new, alignment::forward))

        assertEquals(listOf(0, new.indexOf("第二章")), mapped.chapters.map { it.startUtf16 })
        assertEquals(listOf("第一章", "第二章"), mapped.chapters.map { it.title })
        assertTrue(mapped.userAdjusted)
    }

    @Test
    fun aCutAtTheEndOfTheTextStartsNoChapter() {
        val text = "第一章\n甲乙丙\n"
        val plan = TextSplitPlan(
            detectorVersion = 1,
            chapters = listOf(
                TextSplitChapter(0, "第一章", TextSplitChapterKind.HEADING),
                TextSplitChapter(text.length, "空", TextSplitChapterKind.HEADING),
            ),
            userAdjusted = false,
        )

        val mapped = mappedPlan(plan, text, OffsetTranslation(text) { it })

        assertEquals(listOf(0), mapped.chapters.map { it.startUtf16 })
        mapped.validateAgainst(text)
    }
}
