package dev.shinsou.kmp.content.acquisition

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class TextSplitPlanTest {
    private fun heading(start: Int, end: Int, title: String, level: TextOutlineLevel = TextOutlineLevel.CHAPTER) =
        TextOutlineEntry(start, end, title, level, 0.9, TextOutlineEntrySource.HEADING, emptySet())

    private fun chapter(start: Int, title: String = "T$start", kind: TextSplitChapterKind = TextSplitChapterKind.HEADING) =
        TextSplitChapter(start, title, kind, partNumber = if (kind == TextSplitChapterKind.PART) 1 else null)

    private val text = "第一章 A\nbody one\n第二章 B\nbody two\n"

    @Test
    fun aPlanMustBeNonEmptyStartAtZeroAndAscendStrictly() {
        assertFailsWith<IllegalArgumentException> { TextSplitPlan(1, emptyList()) }
        assertFailsWith<IllegalArgumentException> { TextSplitPlan(1, listOf(chapter(3))) }
        assertFailsWith<IllegalArgumentException> { TextSplitPlan(1, listOf(chapter(0), chapter(5), chapter(5))) }
        assertFailsWith<IllegalArgumentException> { TextSplitPlan(1, listOf(chapter(0), chapter(9), chapter(5))) }
        assertFailsWith<IllegalArgumentException> {
            TextSplitPlan(1, List(MAX_TEXT_SPLIT_CHAPTERS + 1) { chapter(it) })
        }
        TextSplitPlan(1, List(MAX_TEXT_SPLIT_CHAPTERS) { chapter(it) })
    }

    @Test
    fun titlesAreBoundedPrintableAndBlankOnlyForLeadingAndParts() {
        assertFailsWith<IllegalArgumentException> { TextSplitChapter(0, "a\nb", TextSplitChapterKind.HEADING) }
        assertFailsWith<IllegalArgumentException> { TextSplitChapter(0, "x".repeat(MAX_SPLIT_TITLE_CHARS + 1), TextSplitChapterKind.HEADING) }
        assertFailsWith<IllegalArgumentException> { TextSplitChapter(0, "  ", TextSplitChapterKind.HEADING) }
        assertFailsWith<IllegalArgumentException> { TextSplitChapter(0, "", TextSplitChapterKind.PART) } // no number
        assertFailsWith<IllegalArgumentException> { TextSplitChapter(0, "", TextSplitChapterKind.LEADING, partNumber = 1) }
        assertFailsWith<IllegalArgumentException> { TextSplitChapter(0, "a", TextSplitChapterKind.HEADING, volumeTitle = " ") }
        TextSplitChapter(0, "", TextSplitChapterKind.LEADING)
        TextSplitChapter(0, "", TextSplitChapterKind.PART, partNumber = 3)
        TextSplitChapter(0, "x".repeat(MAX_SPLIT_TITLE_CHARS), TextSplitChapterKind.HEADING)
    }

    @Test
    fun aPlanIsCheckedAgainstTheTextItCuts() {
        val ok = TextSplitPlan(1, listOf(chapter(0), chapter(text.indexOf("第二章"))))
        ok.validateAgainst(text)

        assertFailsWith<IllegalArgumentException> {
            TextSplitPlan(1, listOf(chapter(0), chapter(text.length))).validateAgainst(text)
        }
        assertFailsWith<IllegalArgumentException> {
            TextSplitPlan(1, listOf(chapter(0), chapter(text.length + 4))).validateAgainst(text)
        }
        // Not on a line start.
        assertFailsWith<IllegalArgumentException> {
            TextSplitPlan(1, listOf(chapter(0), chapter(3))).validateAgainst(text)
        }
        assertFailsWith<IllegalArgumentException> { ok.validateAgainst(text, maximumChapters = 1) }
        // An empty text still has its one chapter.
        TextSplitPlan(1, listOf(chapter(0, "", TextSplitChapterKind.LEADING))).validateAgainst("")
    }

    @Test
    fun canonicalJsonAndDigestAreStable() {
        val plan = TextSplitPlan(
            detectorVersion = 1,
            chapters = listOf(
                TextSplitChapter(0, "", TextSplitChapterKind.LEADING),
                TextSplitChapter(10, "第一章", TextSplitChapterKind.HEADING, volumeTitle = "第一卷"),
                TextSplitChapter(20, "", TextSplitChapterKind.PART, partNumber = 2),
            ),
            userAdjusted = true,
        )
        // Pinned: a change of this string changes the identity of every split book.
        assertEquals(
            """{"detectorVersion":1,"chapters":[{"startUtf16":0,"title":"","kind":"LEADING"},""" +
                """{"startUtf16":10,"title":"第一章","kind":"HEADING","volumeTitle":"第一卷"},""" +
                """{"startUtf16":20,"title":"","kind":"PART","partNumber":2}],"userAdjusted":true}""",
            plan.canonicalJson(),
        )
        assertEquals(plan.digest(), plan.copy().digest())
        assertEquals(64, plan.digest().length)
        assertEquals(plan, TextSplitPlan.fromCanonicalJson(plan.canonicalJson()))
        assertNotEquals(plan.digest(), plan.copy(userAdjusted = false).digest())
        assertNotEquals(plan.digest(), plan.copy(detectorVersion = 2).digest())
        assertFailsWith<IllegalArgumentException> { TextSplitPlan.fromCanonicalJson("{") }
    }

    @Test
    fun theImportIdIncludesThePlanOnlyForARealSplit() {
        val one = TextSplitPlan(1, listOf(chapter(0)))
        val two = TextSplitPlan(1, listOf(chapter(0), chapter(5)))
        assertEquals("base", one.splitImportId("base"))
        assertEquals("base#split-v1:${two.digest()}", two.splitImportId("base"))
        assertEquals("base", TextSplitPlan.baseImportId(two.splitImportId("base")))
        assertEquals("base", TextSplitPlan.baseImportId("base"))
    }

    @Test
    fun anOutlineWithLeadingTextMakesALeadingChapter() {
        val outline = TextOutline(
            listOf(
                TextOutlineEntry(0, 5, "", TextOutlineLevel.CHAPTER, 1.0, TextOutlineEntrySource.LEADING_TEXT, emptySet()),
                heading(5, 20, "第一章"),
                heading(20, 40, "第二章"),
            ),
            detectorVersion = 1,
        )
        val plan = TextSplitPlan.fromOutline(outline, "x".repeat(40))
        assertEquals(
            listOf(
                TextSplitChapter(0, "", TextSplitChapterKind.LEADING),
                TextSplitChapter(5, "第一章", TextSplitChapterKind.HEADING),
                TextSplitChapter(20, "第二章", TextSplitChapterKind.HEADING),
            ),
            plan.chapters,
        )
        assertEquals(1, plan.detectorVersion)
        assertEquals(false, plan.userAdjusted)
    }

    @Test
    fun sizeFallbackSectionsBecomeNumberedParts() {
        val fallback = (0 until 3).map { index ->
            TextOutlineEntry(index * 10, index * 10 + 10, "", TextOutlineLevel.CHAPTER, 0.0, TextOutlineEntrySource.SIZE_FALLBACK, emptySet())
        }
        val plan = TextSplitPlan.fromOutline(TextOutline(fallback, 1), "x".repeat(30))
        assertEquals(listOf(0, 10, 20), plan.chapters.map { it.startUtf16 })
        assertEquals(List(3) { TextSplitChapterKind.PART }, plan.chapters.map { it.kind })
        assertEquals(listOf(1, 2, 3), plan.chapters.map { it.partNumber })
        assertTrue(plan.chapters.all { it.title.isEmpty() })
    }

    @Test
    fun aVolumeHeadingDirectlyBeforeAChapterIsNotAChapterButNamesTheVolume() {
        //                       0         1         2         3
        val volumeText = "第一卷 起\n\n第一章 a\nxxxx\n第二章 b\nyyyy\n第二卷 承\n第三章 c\nzzzz\n"
        val v1 = volumeText.indexOf("第一卷")
        val c1 = volumeText.indexOf("第一章")
        val c2 = volumeText.indexOf("第二章")
        val v2 = volumeText.indexOf("第二卷")
        val c3 = volumeText.indexOf("第三章")
        val outline = TextOutline(
            listOf(
                heading(v1, c1, "第一卷 起", TextOutlineLevel.VOLUME),
                heading(c1, c2, "第一章 a"),
                heading(c2, v2, "第二章 b"),
                heading(v2, c3, "第二卷 承", TextOutlineLevel.VOLUME),
                heading(c3, volumeText.length, "第三章 c"),
            ),
            1,
        )
        val plan = TextSplitPlan.fromOutline(outline, volumeText)
        assertEquals(
            listOf(
                // The chapter takes over the text of the volume heading: the chapters still tile the text.
                TextSplitChapter(0, "第一章 a", TextSplitChapterKind.HEADING, volumeTitle = "第一卷 起"),
                TextSplitChapter(c2, "第二章 b", TextSplitChapterKind.HEADING, volumeTitle = "第一卷 起"),
                TextSplitChapter(v2, "第三章 c", TextSplitChapterKind.HEADING, volumeTitle = "第二卷 承"),
            ),
            plan.chapters,
        )
        plan.validateAgainst(volumeText)
    }

    @Test
    fun aVolumeWithTextBeforeItsFirstChapterIsAChapterOfItsOwn() {
        val volumeText = "第一卷 起\n序言 xxxxxxxx\n第一章 a\nxxxx\n"
        val c1 = volumeText.indexOf("第一章")
        val outline = TextOutline(
            listOf(
                heading(0, c1, "第一卷 起", TextOutlineLevel.VOLUME),
                heading(c1, volumeText.length, "第一章 a"),
            ),
            1,
        )
        val plan = TextSplitPlan.fromOutline(outline, volumeText)
        assertEquals(
            listOf(
                TextSplitChapter(0, "第一卷 起", TextSplitChapterKind.HEADING, volumeTitle = "第一卷 起"),
                TextSplitChapter(c1, "第一章 a", TextSplitChapterKind.HEADING, volumeTitle = "第一卷 起"),
            ),
            plan.chapters,
        )
    }

    @Test
    fun anOutlineOfAtMostOneEntryMakesASingleChapterPlan() {
        val none = TextSplitPlan.fromOutline(TextOutline(emptyList(), 1), "   ")
        assertEquals(listOf(TextSplitChapter(0, "", TextSplitChapterKind.LEADING)), none.chapters)

        val onlyHeading = TextSplitPlan.fromOutline(TextOutline(listOf(heading(4, 30, "第一章")), 1), "   \n" + "x".repeat(26))
        assertEquals(listOf(TextSplitChapter(0, "第一章", TextSplitChapterKind.HEADING)), onlyHeading.chapters)

        val onlyPart = TextSplitPlan.fromOutline(
            TextOutline(
                listOf(TextOutlineEntry(0, 9, "", TextOutlineLevel.CHAPTER, 0.0, TextOutlineEntrySource.SIZE_FALLBACK, emptySet())),
                1,
            ),
            "x".repeat(9),
        )
        assertEquals(listOf(TextSplitChapter(0, "", TextSplitChapterKind.PART, partNumber = 1)), onlyPart.chapters)
    }

    @Test
    fun theDetectorsOwnOutlineMakesAValidPlanThatTilesTheText() {
        val novel = buildString {
            append("这是一段并不是标题的开场白，它讲述了故事发生之前的一些背景，并且足够长。\n\n")
            repeat(6) { index ->
                append("第").append(index + 1).append("章 标题").append(index + 1).append("\n\n")
                append("正文".repeat(120)).append("\n\n")
            }
        }
        val plan = TextSplitPlan.fromOutline(detectTextOutline(novel), novel)
        plan.validateAgainst(novel)
        assertTrue(plan.chapters.size >= 2)
        assertEquals(TextSplitChapterKind.LEADING, plan.chapters.first().kind)
        assertEquals(TEXT_OUTLINE_DETECTOR_VERSION, plan.detectorVersion)
    }

    @Test
    fun anInlineVolumeTitleAppliesToItsChapterAndTheFollowingOnes() {
        val inlineText = "第一章 a\nxxxx\n第二章 b\nyyyy\n第三章 c\nzzzz\n第四章 d\nwwww\n"
        val c2 = inlineText.indexOf("第二章")
        val c3 = inlineText.indexOf("第三章")
        val c4 = inlineText.indexOf("第四章")
        fun inline(start: Int, end: Int, title: String, volume: String?) =
            TextOutlineEntry(start, end, title, TextOutlineLevel.CHAPTER, 0.9, TextOutlineEntrySource.HEADING, emptySet(), volume)
        val outline = TextOutline(
            listOf(
                heading(0, c2, "第一章 a"),
                inline(c2, c3, "第二章 b", "第一卷 起"),
                heading(c3, c4, "第三章 c"),
                inline(c4, inlineText.length, "第四章 d", "第二卷 承"),
            ),
            1,
        )
        val plan = TextSplitPlan.fromOutline(outline, inlineText)
        assertEquals(
            listOf(
                TextSplitChapter(0, "第一章 a", TextSplitChapterKind.HEADING),
                TextSplitChapter(c2, "第二章 b", TextSplitChapterKind.HEADING, volumeTitle = "第一卷 起"),
                TextSplitChapter(c3, "第三章 c", TextSplitChapterKind.HEADING, volumeTitle = "第一卷 起"),
                TextSplitChapter(c4, "第四章 d", TextSplitChapterKind.HEADING, volumeTitle = "第二卷 承"),
            ),
            plan.chapters,
        )
        plan.validateAgainst(inlineText)
    }

    @Test
    fun anInlineVolumeReplacesTheVolumeOfAnEarlierVolumeHeading() {
        val volumeText = "第一卷 起\n\n第一章 a\nxxxx\n第五卷 山 第二章 b\nyyyy\n"
        val c1 = volumeText.indexOf("第一章")
        val c2 = volumeText.indexOf("第五卷")
        val outline = TextOutline(
            listOf(
                heading(0, c1, "第一卷 起", TextOutlineLevel.VOLUME),
                heading(c1, c2, "第一章 a"),
                TextOutlineEntry(
                    c2, volumeText.length, "第二章 b", TextOutlineLevel.CHAPTER, 0.9,
                    TextOutlineEntrySource.HEADING, emptySet(), "第五卷 山",
                ),
            ),
            1,
        )
        val plan = TextSplitPlan.fromOutline(outline, volumeText)
        assertEquals(listOf("第一卷 起", "第五卷 山"), plan.chapters.map { it.volumeTitle })
        assertEquals(listOf("第一章 a", "第二章 b"), plan.chapters.map { it.title })
    }

    @Test
    fun detectedInlineVolumesFlowThroughToThePlan() {
        val body = "正文正文正文正文".repeat(40)
        val detected = "第一卷 起 第1章 甲\n$body\n\n第一卷 起 第2章 乙\n$body\n\n第二卷 承 第3章 丙\n$body\n"
        val plan = TextSplitPlan.fromOutline(detectTextOutline(detected), detected)
        assertEquals(listOf("第1章 甲", "第2章 乙", "第3章 丙"), plan.chapters.map { it.title })
        assertEquals(listOf("第一卷 起", "第一卷 起", "第二卷 承"), plan.chapters.map { it.volumeTitle })
    }
}
