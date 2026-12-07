package dev.shinsou.kmp.content.acquisition

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import okio.FileSystem
import okio.Path.Companion.toPath
import okio.buffer

/** A text of [length] characters made on demand, so a text of hundreds of megabytes costs no memory. */
internal class VirtualText(override val length: Int, private val charAt: (Int) -> Char) : CharSequence {
    override fun get(index: Int): Char = charAt(index)
    override fun subSequence(startIndex: Int, endIndex: Int): CharSequence =
        buildString { for (i in startIndex until endIndex) append(charAt(i)) }
    override fun toString(): String = "VirtualText($length)"
}

/** Runs [block] with the characters of [text] in a [PagedText]. */
internal fun <T> withPagedText(text: String, block: (PagedText) -> T): T {
    val directory = FileSystem.SYSTEM_TEMPORARY_DIRECTORY.resolve("shinsou-plan-${Random.nextLong().toULong()}".toPath())
    FileSystem.SYSTEM.createDirectories(directory)
    val path = directory.resolve("text.tmp")
    try {
        val sink = FileSystem.SYSTEM.sink(path).buffer()
        try {
            for (char in text) {
                sink.writeByte(char.code and 0xff)
                sink.writeByte(char.code shr 8)
            }
        } finally {
            sink.close()
        }
        val paged = PagedText.open(FileSystem.SYSTEM, path, text.length)
        try {
            return block(paged)
        } finally {
            paged.close()
        }
    } finally {
        FileSystem.SYSTEM.deleteRecursively(directory, mustExist = false)
    }
}

class LargeTextPlanTest {
    private val body = "他走在回家的路上，想著今天發生的事情，心裡有些不安。".repeat(12)

    private fun book(vararg headings: String): String = headings.joinToString("\n\n") { "$it\n\n$body" }

    private val corpus: List<Pair<String, String>> = listOf(
        "volumes" to book("第一卷　起", "第一章　開端", "第二章　相遇", "第二卷　承", "第一章　歸來", "第二章　重逢"),
        "specials" to book("楔子", "第一章　起", "第二章　承", "番外一", "尾聲", "後記"),
        "inline-volumes" to book("第一卷 起 第1章 甲", "第一卷 起 第2章 乙", "第二卷 承 第3章 丙", "第5章 戊"),
        "markdown" to book("# Book One", "## Chapter 1", "## Chapter 2") + "\n\n```\n# not a heading\n```\n\n## Chapter 3\n\n$body",
        "bare-numbers" to book("1", "2", "3", "4", "5", "6"),
        "leading-text" to "前情提要的一些文字。\n\n" + book("第一章　開始", "第二章　繼續"),
        "out-of-order" to book("第1章　a", "第2章　b", "第2章　c", "第5章　d", "第3章　e"),
        "size-fallback" to (1..400).joinToString("\n\n") { "沒有章節標題的一個段落".repeat(10) },
        "no-trailing-newline" to "第一章 a\n\n$body\n\n第二章 b\n\n$body",
        "blank" to "  \n\n ",
        "surrogates" to "😀".repeat(40_000) + "\n" + "第一章 x\n\n$body",
    )

    @Test
    fun aPagedTextGivesTheSameOutlinePlanAndDigestAsTheString() {
        for ((name, text) in corpus) {
            val outline = detectTextOutline(text)
            val plan = TextSplitPlan.fromOutline(outline, text)
            withPagedText(text) { paged ->
                val pagedOutline = detectTextOutline(paged)
                assertEquals(outline, pagedOutline, name)
                val pagedPlan = TextSplitPlan.fromOutline(pagedOutline, paged)
                assertEquals(plan, pagedPlan, name)
                assertEquals(plan.digest(), pagedPlan.digest(), name)
                pagedPlan.validateAgainst(paged)
                assertEquals(textSizeSectionStarts(text, 1_000), textSizeSectionStarts(paged, 1_000), name)
            }
        }
    }

    @Test
    fun theLargeRulesGiveTheSameSplitForAStringAndAPagedTextAndRecordTheirVersion() {
        for ((name, text) in corpus) {
            if (text.isBlank()) continue
            val split = largeTextSplit(text)
            withPagedText(text) { paged ->
                val pagedSplit = largeTextSplit(paged)
                assertEquals(split.outline, pagedSplit.outline, name)
                assertEquals(split.plan.digest(), pagedSplit.plan.digest(), name)
            }
            assertEquals(LARGE_TEXT_RULES_VERSION, split.plan.largeTextRulesVersion, name)
            assertTrue(isLargeTextPlanVersion(split.plan.detectorVersion), name)
        }
    }

    @Test
    fun aPlanOfTheOldRulesIsUntouched() {
        for ((name, text) in corpus) {
            val plan = TextSplitPlan.fromOutline(detectTextOutline(text), text)
            assertEquals(TEXT_OUTLINE_DETECTOR_VERSION, plan.detectorVersion, name)
            assertEquals(0, plan.largeTextRulesVersion, name)
            assertFalse("rules" in plan.canonicalJson().lowercase(), name)
            assertTrue(plan.canonicalJson().startsWith("{\"detectorVersion\":$TEXT_OUTLINE_DETECTOR_VERSION,"), name)
        }
        // The rules version is carried by the detector version field, the one every version of the app reads.
        val large = largeTextSplit(corpus.first().second).plan
        assertEquals(LARGE_TEXT_RULES_VERSION * 1000 + TEXT_OUTLINE_DETECTOR_VERSION, large.detectorVersion)
        assertEquals(large, TextSplitPlan.fromCanonicalJson(large.canonicalJson()))
    }

    @Test
    fun aLargeTextWithHeadingsKeepsItsChapters() {
        val text = corpus.first { it.first == "specials" }.second
        val old = TextSplitPlan.fromOutline(detectTextOutline(text), text)
        val large = largeTextSplit(text).plan
        assertEquals(old.chapters, large.chapters)
    }

    @Test
    fun theFallbackSectionLengthGrowsWithTheText() {
        assertEquals(15_000, largeTextFallbackSectionChars(0))
        assertEquals(15_000, largeTextFallbackSectionChars(120_000_000))
        assertEquals(15_001, largeTextFallbackSectionChars(120_000_001))
        assertEquals(268_436, largeTextFallbackSectionChars(Int.MAX_VALUE))
        // The longest text a plan can describe has at most about 8,000 sections.
        assertTrue(Int.MAX_VALUE / largeTextFallbackSectionChars(Int.MAX_VALUE) <= LargeTextRules.TARGET_FALLBACK_SECTIONS)
        assertEquals(listOf(15_000, 30_000, 60_000), largeTextSectionChoices(1))
    }

    @Test
    fun aTextWithoutHeadingsIsCutIntoAtMostAboutEightThousandSections() {
        // 20 million characters: 2,500 characters would be 8,000 sections, but never under 15,000.
        val lines = VirtualText(20_000_000) { if (it % 40 == 39) '\n' else '字' }
        val plan = largeTextSplit(lines).plan
        assertTrue(plan.chapters.size in 1_000..LargeTextRules.TARGET_FALLBACK_SECTIONS, "${plan.chapters.size}")
        assertTrue(plan.chapters.all { it.kind == TextSplitChapterKind.PART })
        assertTrue(plan.estimatedOutlineJsonChars() <= LargeTextRules.MAX_OUTLINE_ESTIMATE_CHARS)
        plan.validateAgainst(lines)
    }

    @Test
    fun moreHeadingCandidatesThanTheCapMakeATextWithoutHeadings() {
        val text = buildString { for (n in 1..200_001) append("第").append(n).append("章 甲\n\n") }
        val large = largeTextSplit(text)
        assertTrue(large.outline.entries.all { it.source == TextOutlineEntrySource.SIZE_FALLBACK }, "large")
        assertTrue(large.plan.chapters.all { it.kind == TextSplitChapterKind.PART }, "plan")
        // The same text under the old rules keeps its headings (capped to 10,000 entries).
        val old = detectTextOutline(text)
        assertTrue(old.entries.size in 2..10_000 && old.entries.any { it.source == TextOutlineEntrySource.HEADING }, "old ${old.entries.size}")
    }

    @Test
    fun aPlanTooLargeForTheStoreIsMadeAgainWithLongerSectionsNeverOneUnit() {
        val title = "很長的標題".repeat(24)
        val text = buildString { for (n in 1..9_000) append("第").append(n).append("章 ").append(title).append("\n\n").append(body).append("\n\n") }
        val old = TextSplitPlan.fromOutline(detectTextOutline(text), text)
        assertTrue(old.estimatedOutlineJsonChars() > LargeTextRules.MAX_OUTLINE_ESTIMATE_CHARS)
        val large = largeTextSplit(text).plan
        assertTrue(large.chapters.size >= 2)
        assertTrue(large.estimatedOutlineJsonChars() <= LargeTextRules.MAX_OUTLINE_ESTIMATE_CHARS)
        assertTrue(large.chapters.size <= MAX_TEXT_SPLIT_CHAPTERS)
    }

    @Test
    fun aChapterOverTheByteLimitIsCutAtParagraphBoundaries() {
        // One heading, then lines of 100 CJK characters (300 bytes + newline): 20 million characters, 60 MB.
        val total = 20_000_000
        val text = VirtualText(total) { index ->
            when {
                index < 6 -> "第一章 甲\n"[index]
                index % 101 == 100 -> '\n'
                else -> '字'
            }
        }
        val plan = largeTextSplit(text).plan
        assertTrue(plan.chapters.size >= 8, "${plan.chapters.size}")
        plan.validateAgainst(text)
        val starts = plan.chapters.map { it.startUtf16 } + total
        plan.chapters.forEachIndexed { index, chapter ->
            assertTrue(utf8BytesOf(text, starts[index], starts[index + 1]) <= LargeTextRules.MAX_CHAPTER_UTF8_BYTES, "chapter $index")
            if (index > 0) assertEquals('\n', text[chapter.startUtf16 - 1], "paragraph boundary $index")
        }
        assertEquals("第一章 甲", plan.chapters[0].title)
        assertEquals("第一章 甲 (2)", plan.chapters[1].title)
        assertEquals("第一章 甲 (3)", plan.chapters[2].title)
        assertTrue(plan.chapters.drop(1).all { it.kind == TextSplitChapterKind.HEADING })
    }

    @Test
    fun aSingleGiantLineIsCutAtCharactersNeverInsideASurrogatePair() {
        // 7 million emoji, 4 bytes each: 28 MB with no line break, headed by a title line.
        val pairs = 7_000_000
        val total = 8 + pairs * 2
        val head = "第一章 甲\n"
        val text = VirtualText(total) { index ->
            when {
                index < head.length -> head[index]
                (index - head.length) % 2 == 0 -> '\uD83D'
                else -> '\uDE00'
            }
        }
        val plan = largeTextSplit(text).plan
        assertTrue(plan.chapters.size >= 4, "${plan.chapters.size}")
        plan.validateAgainst(text)
        val starts = plan.chapters.map { it.startUtf16 } + total
        plan.chapters.forEachIndexed { index, chapter ->
            assertFalse(text.splitsSurrogatePair(chapter.startUtf16), "pair split at ${chapter.startUtf16}")
            assertTrue(utf8BytesOf(text, starts[index], starts[index + 1]) <= LargeTextRules.MAX_CHAPTER_UTF8_BYTES)
        }
    }

    @Test
    fun aValidationRefusesAMidLineStartOnlyForTheOldRules() {
        val text = "第一章 甲\nabcdefghij\n"
        val old = TextSplitPlan(
            TEXT_OUTLINE_DETECTOR_VERSION,
            listOf(
                TextSplitChapter(0, "第一章 甲", TextSplitChapterKind.HEADING),
                TextSplitChapter(8, "x", TextSplitChapterKind.HEADING),
            ),
        )
        assertFailsWith<IllegalArgumentException> { old.validateAgainst(text) }
        old.copy(detectorVersion = detectorVersionWithLargeRules(TEXT_OUTLINE_DETECTOR_VERSION)).validateAgainst(text)
    }

    @Test
    fun cuttingAUserPlanIsIdempotentAndTooManyChaptersAreTooLarge() {
        val total = 20_000_000
        val text = VirtualText(total) { if (it % 101 == 100) '\n' else '字' }
        val user = TextSplitPlan(TEXT_OUTLINE_DETECTOR_VERSION, listOf(TextSplitChapter(0, "", TextSplitChapterKind.LEADING)), userAdjusted = true)
        val once = user.enforcingLargeTextRules(text)
        assertTrue(once.chapters.size >= 8)
        assertTrue(once.userAdjusted)
        assertEquals(once, once.enforcingLargeTextRules(text))
        assertEquals(LARGE_TEXT_RULES_VERSION, once.largeTextRulesVersion)
        assertEquals(TextSplitChapterKind.LEADING, once.chapters[0].kind)
        assertEquals((1 until once.chapters.size).toList(), once.chapters.drop(1).map { it.partNumber })
    }
}
