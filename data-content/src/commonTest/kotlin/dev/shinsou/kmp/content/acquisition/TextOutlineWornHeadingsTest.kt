package dev.shinsou.kmp.content.acquisition

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The shapes of heading that real web-novel files have (docs/reports/0013): a closing full stop, a bracket pair, a mark or a name
 * before the number, Latin keywords with CJK units, Korean units, zero-width characters, doubled headings, scene numbers, a table of
 * contents, a gap in the numbering, parts of a chapter, and chapters too long to read. Every text here is made up. The negative
 * cases matter as much as the positive ones: body sentences that begin like a heading must stay body text.
 */
class TextOutlineWornHeadingsTest {
    private fun body(): String = "他走在回家的路上，想著今天發生的事情，心裡有些不安。".repeat(12)

    private fun book(vararg headings: String): String = headings.joinToString("\n\n") { "$it\n\n${body()}" }

    private fun headingEntries(text: String, options: TextOutlineOptions = TextOutlineOptions()): List<TextOutlineEntry> =
        detectTextOutline(text, options).entries.filter { it.source == TextOutlineEntrySource.HEADING }

    private fun titles(text: String): List<String> = headingEntries(text).map { it.title }

    private fun numbered(count: Int, shape: (Int) -> String): String = book(*(1..count).map(shape).toTypedArray())

    // ---- 4.1 a closing full stop ----

    @Test
    fun aClosingFullStopDoesNotKeepAHeadingOutWhenManyHeadingsHaveOne() {
        assertEquals((1..6).map { "第${it}章" }, titles(numbered(6) { "第${it}章。" }))
        assertEquals((1..5).map { "第${it}章 標題$it" }, titles(numbered(5) { "第${it}章 標題$it。" }))
        // Before a trailing note, and when some headings have no full stop.
        assertEquals(
            listOf("第1章 甲 (1)", "第2章 乙", "第3章 丙(2)", "第4章 丁"),
            titles(book("第1章 甲。 (1)", "第2章 乙", "第3章 丙。(2)", "第4章 丁。")),
        )
    }

    @Test
    fun aSentenceThatBeginsLikeAHeadingIsStillNotOne() {
        val text = book("第1章　a", "第2章　b", "第3章　c") + "\n\n第一回合他就輸了。\n\n${body()}\n\n第二章的內容很簡單。\n\n${body()}\n\n" +
            "第一幕結束後，她離開了。\n\n${body()}"
        assertEquals(listOf("第1章　a", "第2章　b", "第3章　c"), titles(text))
        // A lone line with a full stop has no cluster of its own: it is a sentence.
        val lone = book("第1章　a", "第2章　b", "第3章　c") + "\n\n第一章 他說了。\n\n${body()}"
        assertEquals(listOf("第1章　a", "第2章　b", "第3章　c"), titles(lone))
        // Two full stops are never a heading, nor is a title glued to the unit.
        assertNull(TextOutlineDecorations.parse("第1章 他說了。他走了。"))
        assertNull(TextOutlineDecorations.parse("第1章他說了這句話。"))
        // Speech in quotes is not looked at.
        assertNull(TextOutlineDecorations.parse("「第三章。」"))
        assertNull(TextOutlineDecorations.parse("“第三章 他說了。”"))
    }

    @Test
    fun aStrayFullStopLineOutOfSequenceIsNotAHeadingEvenInACluster() {
        val text = numbered(5) { "第${it}章 標題。" } + "\n\n第99章 他說了。\n\n${body()}"
        assertEquals((1..5).map { "第${it}章 標題" }, titles(text))
    }

    // ---- 4.2 worn headings ----

    @Test
    fun aBracketPairAroundTheHeadingIsLookedThrough() {
        assertEquals((1..4).map { "第${it}話" }, titles(numbered(4) { "<第${it}話>" }))
        assertEquals((1..4).map { "第${it}章 標題" }, titles(numbered(4) { "【第${it}章 標題】" }))
        assertEquals((1..4).map { "第${it} 集" }, titles(numbered(4) { "“第${it} 集”" }))
        // A mix of plain and bracketed headings is one run of chapters.
        assertEquals(listOf("第1章", "第2章", "第3章", "第4章"), titles(book("第1章", "<第2章>", "第3章", "＜第4章＞")))
    }

    @Test
    fun aMachineTranslationThatChangesTheUnitIsOneRunOfChapters() {
        val units = listOf("話", "章", "節", "話", "章", "節")
        val text = book(*(1..6).map { "<第$it${units[it - 1]}>" }.toTypedArray())
        assertEquals((1..6).map { "第$it${units[it - 1]}" }, titles(text))
    }

    @Test
    fun aBracketPairNeedsAClusterOfItsOwn() {
        assertEquals(listOf("第1章　a", "第2章　b"), titles(book("第1章　a", "第2章　b", "<第12話>")))
        assertEquals(emptyList(), titles(book("「你好嗎？」", "（第三更）", "<他說>")))
    }

    @Test
    fun aMarkBeforeTheHeadingIsLookedThrough() {
        assertEquals((1..4).map { "第${it}集" }, titles(numbered(4) { "＃第${it}集" }))
        assertEquals((1..4).map { "第${it}章 標題" }, titles(numbered(4) { "♪第${it}章 標題" }))
        assertEquals((1..4).map { "第${it}話" }, titles(numbered(4) { "-第${it}話" }))
    }

    @Test
    fun aNameBeforeTheNumberIsLookedThrough() {
        assertEquals((1..5).map { "《某書》第${it}章 標題" }, titles(numbered(5) { "《某書》第${it}章 標題" }))
        assertEquals((1..5).map { "某書第${it}集" }, titles(numbered(5) { "某書第${it}集" }))
        assertEquals((1..5).map { "某章名-第${it}話" }, titles(numbered(5) { "某章名-第${it}話" }))
        assertEquals((1..5).map { "某書 第 $it 話" }, titles(numbered(5) { "某書 第 $it 話" }))
        assertEquals((1..5).map { "절대회귀 ${it}화" }, titles(numbered(5) { "절대회귀 ${it}화" }))
        assertEquals((1..4).map { "Chapter 標題 ${it}화" }, titles(numbered(4) { "Chapter 標題 ${it}화" }))
    }

    @Test
    fun aSentenceThatMentionsAChapterIsNotAHeadingWithAName() {
        val text = book("第1章　a", "第2章　b", "第3章　c") + "\n\n我讀完第3章 重新開始\n\n${body()}\n\n他說第一章他不懂\n\n${body()}"
        assertEquals(listOf("第1章　a", "第2章　b", "第3章　c"), titles(text))
        // A name before a number with no cluster behind it is not a heading.
        assertEquals(emptyList(), titles(book("某書第1集", "另一書第2話")))
        // Sentence marks in the name make it a sentence.
        assertNull(TextOutlineDecorations.parse("他說了，真的第1章 標題"))
        // A title glued to the unit is a sentence.
        assertNull(TextOutlineDecorations.parse("某書第1章他說了這句話"))
    }

    @Test
    fun chapterFollowedByAFullStopAndATitleIsAHeadingInACluster() {
        assertEquals((1..4).map { "Chapter. 標題$it" }, titles(book(*(1..4).map { "♪Chapter. 標題$it" }.toTypedArray())))
        assertEquals(emptyList(), titles(book("Chapter. 標題", "Chapter. 另一個")))
    }

    // ---- 4.4 Latin keyword with a CJK unit, zero-width characters ----

    @Test
    fun chapterWithACjkUnitIsAHeading() {
        assertNotNull(TextOutlinePatterns.parse("Chapter 12話"))
        assertNotNull(TextOutlinePatterns.parse("Chapter 12화"))
        assertNotNull(TextOutlinePatterns.parse("CHAPTER 3章 標題"))
        assertNotNull(TextOutlinePatterns.parse("Chapter 2장. 신 받을 팔자"))
        assertEquals(12, TextOutlinePatterns.parse("Chapter 12화. 標題")?.number)
        assertEquals((1..5).map { "Chapter ${it}화" }, titles(numbered(5) { "Chapter ${it}화" }))
        // A title glued to the unit is not one.
        assertNull(TextOutlinePatterns.parse("Chapter 12話標題"))
        assertNull(TextOutlinePatterns.parse("Chapter 12abc"))
    }

    @Test
    fun zeroWidthCharactersAreBlank() {
        assertEquals((1..4).map { "Chapter 00$it" }, titles(numbered(4) { "Chapter 00$it​" }))
        assertEquals((1..4).map { "第${it}章 標題" }, titles(numbered(4) { "﻿第${it}章 標題⁠" }))
        // Inside the line, too: `第 1 章` with a zero-width character after the number.
        assertEquals((1..4).map { "第${it}章" }, titles(numbered(4) { "第${it}​章" }))
        // A line of nothing but zero-width characters is a blank line: it ends nothing and starts nothing.
        val text = "第1章　a\n\n${body()}\n​\n第2章　b\n\n${body()}\n\n﻿\n\n第3章　c\n\n${body()}"
        assertEquals(listOf("第1章　a", "第2章　b", "第3章　c"), titles(text))
    }

    // ---- 4.6 Korean ----

    @Test
    fun koreanUnitsAreHeadings() {
        assertEquals((1..4).map { "${it}장" }, titles(numbered(4) { "${it}장" }))
        assertEquals((1..4).map { "${it}회" }, titles(numbered(4) { "${it}회" }))
        assertEquals((1..4).map { "제${it}회 제목입니다" }, titles(numbered(4) { "제${it}회 제목입니다" }))
        assertEquals((1..4).map { "${it}막. 제목" }, titles(numbered(4) { "${it}막. 제목" }))
        assertEquals((1..4).map { "제${it}회 제목" }, titles(numbered(4) { "제${it}회 제목。" }))
        assertNotNull(TextOutlinePatterns.parse("제3장 시작"))
        // A unit that starts a word is a sentence.
        assertNull(TextOutlinePatterns.parse("3장의 카드는 이미"))
        assertNull(TextOutlinePatterns.parse("3회의"))
    }

    // ---- 4.5 doubled headings and scene numbers ----

    @Test
    fun aHeadingFollowedByItsNumberIsOneChapter() {
        val text = (1..8).joinToString("\n\n") { "第${it}章\n\n$it.\n\n${body()}" }
        assertEquals((1..8).map { "第${it}章" }, titles(text))
    }

    @Test
    fun aHeadingSaidTwiceIsOneChapterAndKeepsTheLongerTitle() {
        val twice = (1..6).joinToString("\n\n") { "<第${it}章>\n第${it}章 標題$it\n\n${body()}" }
        val entries = headingEntries(twice)
        assertEquals((1..6).map { "第${it}章 標題$it" }, entries.map { it.title })
        // The section starts at the first of the two lines.
        entries.forEach { assertTrue(twice.startsWith("<第", it.startUtf16), it.title) }
        // The same title on two lines.
        val same = (1..6).joinToString("\n\n") { "第${it}章 標題$it\n第${it}章 標題$it\n\n${body()}" }
        assertEquals((1..6).map { "第${it}章 標題$it" }, titles(same))
        assertTrue(headingEntries(same).all { it.suspicions.isEmpty() })
    }

    @Test
    fun aHeadingFollowedByTheSameWithAName() {
        // `第166章` and then `書名 第167章` with nothing between: one chapter, titled by the longer line, starting at the first.
        val text = (1..6).joinToString("\n\n") { "第$it 章\n\n某書名 第${it + 1}章\n\n${body()}" }
        val entries = headingEntries(text)
        assertEquals((1..6).map { "某書名 第${it + 1}章" }, entries.map { it.title })
        entries.forEach { assertTrue(text.startsWith("第", it.startUtf16), it.title) }
    }

    @Test
    fun twoChaptersWithNothingBetweenThemAndDifferentNumbersStayTwoChapters() {
        assertEquals(listOf("第1章　a", "第2章　b", "第3章　c"), titles("第1章　a\n\n第2章　b\n\n第3章　c\n\n${body()}"))
    }

    @Test
    fun sceneNumbersBetweenNamedHeadingsAreNotChapters() {
        val scene = "場景裡的一小段文字，很短很短的一段。".repeat(5)
        val text = (1..6).joinToString("\n\n") { chapter ->
            "第${chapter}話\n\n" + (1..30).joinToString("\n\n") { "$it\n\n$scene" }
        }
        assertEquals((1..6).map { "第${it}話" }, titles(text))
    }

    @Test
    fun bareNumbersWithLongSectionsAreStillChapters() {
        val long = "他走在回家的路上，想著今天發生的事情，心裡有些不安。".repeat(40)
        val text = (1..8).joinToString("\n\n") { "$it\n\n$long" }
        assertEquals((1..8).map { "$it" }, titles(text))
    }

    // ---- 4.7 a table of contents at the front ----

    @Test
    fun aTableOfContentsAtTheFrontIsNoChapters() {
        val contents = (1..12).joinToString("\n") { "第${it}章 標題$it" }
        val text = "書名\n\n目錄\n\n$contents\n\n" + (1..12).joinToString("\n\n") { "第${it}章 標題$it\n\n${body()}" }
        val outline = detectTextOutline(text)
        assertEquals((1..12).map { "第${it}章 標題$it" }, outline.entries.filter { it.source == TextOutlineEntrySource.HEADING }.map { it.title })
        // What came before the first real chapter is text before it, table of contents included.
        assertEquals(TextOutlineEntrySource.LEADING_TEXT, outline.entries.first().source)
        assertTrue(text.substring(outline.entries.first().startUtf16, outline.entries.first().endUtf16).contains("目錄"))
        assertTrue(outline.entries.drop(1).none { TextOutlineSuspicion.DUPLICATE_NUMBER in it.suspicions })
    }

    @Test
    fun aTableOfContentsBetweenChaptersIsNoChapters() {
        // A book of volumes that lists the chapters of a volume before them.
        val first = (1..4).joinToString("\n\n") { "第${it}章 標題$it\n\n${body()}" }
        val contents = (5..9).joinToString("\n\n\n") { "第${it}章" }
        val second = (5..9).joinToString("\n\n") { "第${it}章 標題$it\n\n${body()}" }
        val text = "$first\n\n目錄\n\n$contents\n\n$second"
        assertEquals((1..9).map { "第${it}章 標題$it" }, titles(text))
        // The list stays with the chapter before it.
        val fourth = headingEntries(text).first { it.title.startsWith("第4章") }
        assertTrue(text.substring(fourth.startUtf16, fourth.endUtf16).contains("目錄"))
    }

    @Test
    fun twoEmptyHeadingsBeforeTheSameNumberAreNotATableOfContents() {
        val text = book("第1章 a", "第2章 b") + "\n\n第3章\n\n第4章\n\n" + book("第3章 c", "第4章 d")
        assertEquals(6, headingEntries(text).size)
    }

    @Test
    fun shortChaptersThatNeverStartAgainAreNotATableOfContents() {
        val text = (1..12).joinToString("\n\n") { "第${it}章 標題$it\n\n短短的一段。" } + "\n\n第13章 後面\n\n${body()}"
        assertEquals(13, headingEntries(text).size)
    }

    // ---- 4.8 a gap in the numbers ----

    @Test
    fun aGapInTheNumbersDoesNotKeepEveryLaterHeadingOut() {
        val numbers = (1..12) + (20..40)
        val text = book(*numbers.map { "第${it}章 標題" }.toTypedArray())
        assertEquals(numbers.size, headingEntries(text).size)
        // A lone jump is still doubted: it is flagged, or not taken at all.
        val lone = headingEntries(book("第1章 a", "第2章 b", "第3章 c", "第88章 d", "第4章 e"))
        assertTrue(lone.firstOrNull { it.title.startsWith("第88") }?.suspicions?.isNotEmpty() ?: true)
    }

    // ---- 4.9 parts of a chapter ----

    @Test
    fun partsOfOneChapterAreNotSuspected() {
        val text = book("第1章 標題(1)", "第1章 標題(2)", "第1章 標題(3)", "第2章 下一章(1)", "第2章 下一章（2）", "第3章 完")
        val entries = headingEntries(text)
        assertEquals(6, entries.size)
        assertTrue(entries.all { it.suspicions.isEmpty() }, entries.map { it.suspicions }.toString())
        // A repeated number without a part marker is still suspected.
        val plain = headingEntries(book("第1章 a", "第2章 b", "第2章 c", "第3章 d"))
        assertTrue(TextOutlineSuspicion.DUPLICATE_NUMBER in plain[2].suspicions)
    }

    // ---- 4.3 chapters too long to read ----

    private fun assertTiles(text: String, entries: List<TextOutlineEntry>) {
        assertEquals(0, entries.first().startUtf16)
        assertEquals(text.length, entries.last().endUtf16)
        entries.zipWithNext().forEach { (left, right) -> assertEquals(left.endUtf16, right.startUtf16) }
        entries.drop(1).forEach { assertEquals('\n', text[it.startUtf16 - 1], "a section starts at a line start") }
    }

    private fun longText(paragraphs: Int): String = (1..paragraphs).joinToString("\n\n") { "第 $it 段：" + "沒有標題的一個長段落，".repeat(20) }

    @Test
    fun aSectionOfMoreThanOneHundredThousandCharactersIsCutBySize() {
        val text = "第1章　開始\n\n" + longText(1_500)
        assertTrue(text.length > 300_000)
        val outline = detectTextOutline(text)
        assertTiles(text, outline.entries)
        assertTrue(outline.entries.size > 10)
        assertEquals("第1章　開始", outline.entries.first().title)
        assertEquals((2..outline.entries.size).map { "第1章　開始 ($it)" }, outline.entries.drop(1).map { it.title })
        assertTrue(outline.entries.all { it.source == TextOutlineEntrySource.HEADING && it.level == TextOutlineLevel.CHAPTER })
        assertTrue(outline.entries.all { it.endUtf16 - it.startUtf16 <= 45_000 }, outline.entries.map { it.endUtf16 - it.startUtf16 }.toString())
        // The plan of it is valid and has many chapters: one heading in a big book still gets a split.
        val plan = TextSplitPlan.fromOutline(outline, text)
        plan.validateAgainst(text)
        assertEquals(outline.entries.size, plan.chapters.size)
        assertTrue(plan.chapters.all { it.kind == TextSplitChapterKind.HEADING })
    }

    @Test
    fun aLongSectionBetweenOrdinaryChaptersIsCutAndTheOthersAreNot() {
        val text = book("第1章　a", "第2章　b") + "\n\n第3章　c\n\n" + longText(1_200) + "\n\n" + book("第4章　d", "第5章　e")
        val entries = detectTextOutline(text).entries
        assertTiles(text, entries)
        assertEquals(listOf("第1章　a", "第2章　b"), entries.take(2).map { it.title })
        assertTrue(entries.any { it.title == "第3章　c (2)" })
        assertEquals(listOf("第4章　d", "第5章　e"), entries.takeLast(2).map { it.title })
        assertTrue(entries.none { TextOutlineSuspicion.VERY_LONG in it.suspicions })
    }

    @Test
    fun theTextBeforeTheFirstHeadingIsCutIntoPartsWithoutTitles() {
        val text = longText(1_200) + "\n\n" + book("第1章　a", "第2章　b")
        val outline = detectTextOutline(text)
        assertTiles(text, outline.entries)
        assertEquals(TextOutlineEntrySource.LEADING_TEXT, outline.entries.first().source)
        val parts = outline.entries.filter { it.source == TextOutlineEntrySource.SIZE_FALLBACK }
        assertTrue(parts.isNotEmpty() && parts.all { it.title.isEmpty() })
        assertEquals(listOf("第1章　a", "第2章　b"), outline.entries.filter { it.source == TextOutlineEntrySource.HEADING }.map { it.title })
        val plan = TextSplitPlan.fromOutline(outline, text)
        plan.validateAgainst(text)
        assertEquals((1..parts.size).toList(), plan.chapters.filter { it.kind == TextSplitChapterKind.PART }.map { it.partNumber })
    }

    @Test
    fun aSectionThatIsLongButNotTooLongIsLeftAlone() {
        val text = book("第1章　a", "第2章　b") + "\n\n第3章　c\n\n" + longText(150)
        assertTrue(text.length in 30_000..99_000, text.length.toString())
        assertEquals(listOf("第1章　a", "第2章　b", "第3章　c"), titles(text))
    }

    @Test
    fun cuttingALongSectionNeverMakesMoreEntriesThanAllowed() {
        val text = "第1章　開始\n\n" + longText(2_000)
        val outline = detectTextOutline(text, TextOutlineOptions(maximumEntries = 6))
        assertTrue(outline.entries.size in 2..6, outline.entries.size.toString())
        assertTiles(text, outline.entries)
    }

    @Test
    fun aLongSectionWithoutLineBreaksStaysOneSection() {
        val text = "第1章　開始\n\n" + "沒有換行的一個很長的段落".repeat(20_000)
        assertEquals(1, detectTextOutline(text).entries.size)
    }

    @Test
    fun theCutIsTheSameForAStringAndForPagedText() {
        val text = "第1章　開始\n\n" + longText(1_300)
        assertEquals(detectTextOutline(text), withPagedText(text) { detectTextOutline(it) })
    }

    @Test
    fun detectionStaysDeterministic() {
        val text = "序章\n\n${body()}\n\n" + numbered(30) { "<第${it}話>" } + "\n\n第31話\n\n" + longText(1_000)
        assertEquals(detectTextOutline(text), detectTextOutline(text))
        assertFalse(detectTextOutline(text).entries.isEmpty())
    }

    // ---- round 1 review: interactions of the worn shapes with the table of contents, prose, merging and cutting ----

    /** The outline of [text] read as a string and as a [PagedText]: the same, which is what the large-text path relies on. */
    private fun outlineOfBoth(text: String, options: TextOutlineOptions = TextOutlineOptions()): TextOutline {
        val fromString = detectTextOutline(text, options)
        withPagedText(text) { paged -> assertEquals(fromString, detectTextOutline(paged, options)) }
        return fromString
    }

    private fun headingTitles(text: String): List<String> =
        outlineOfBoth(text).entries.filter { it.source == TextOutlineEntrySource.HEADING }.map { it.title }

    private fun contentsLines(count: Int, shape: (Int) -> String): String = (1..count).joinToString("\n") { shape(it) }

    @Test
    fun aShortWornContentsBeforeTheSameWornHeadingsIsNoChapters() {
        for (shape in listOf<(Int) -> String>({ "<第$it 章 目錄$it>" }, { "第$it 章 目錄$it。" }, { "【第$it 章 目錄$it】" })) {
            val text = "書名\n\n目錄\n\n${contentsLines(9, shape)}\n\n" + (1..9).joinToString("\n\n") { "${shape(it)}\n\n${body()}" }
            val outline = outlineOfBoth(text)
            val headings = outline.entries.filter { it.source == TextOutlineEntrySource.HEADING }
            assertEquals(9, headings.size, headings.map { it.title }.toString())
            assertEquals(TextOutlineEntrySource.LEADING_TEXT, outline.entries.first().source)
            val front = text.substring(outline.entries.first().startUtf16, outline.entries.first().endUtf16)
            assertTrue(front.contains("目錄") && front.contains(shape(9)))
            // Every body chapter starts at its own line, after the contents.
            headings.forEach { assertTrue(it.startUtf16 >= front.length) }
            assertTrue(headings.none { TextOutlineSuspicion.DUPLICATE_NUMBER in it.suspicions || TextOutlineSuspicion.NUMBER_OUT_OF_ORDER in it.suspicions })
        }
    }

    @Test
    fun aContentsOfPlainHeadingsAndAWornBodyOrTheOtherWayRound() {
        val worn = { n: Int -> "<第$n 章 目錄$n>" }
        val plain = { n: Int -> "第$n 章 目錄$n" }
        val a = "目錄\n\n${contentsLines(9, plain)}\n\n" + (1..9).joinToString("\n\n") { "${worn(it)}\n\n${body()}" }
        assertEquals((1..9).map { "第$it 章 目錄$it" }, headingTitles(a))
        val b = "目錄\n\n${contentsLines(9, worn)}\n\n" + (1..9).joinToString("\n\n") { "${plain(it)}\n\n${body()}" }
        assertEquals((1..9).map { "第$it 章 目錄$it" }, headingTitles(b))
    }

    @Test
    fun aWornRunThatCountsBackFromAHigherNumberWithoutContentsIsStillDoubted() {
        // Chapters 1..9 with body, then a restart of 1..3 with body: not a contents (no empty run), so the old rule holds.
        val text = book(*(1..9).map { "<第$it 章>" }.toTypedArray()) + "\n\n" + book("<第1章>", "<第2章>", "<第3章>")
        assertTrue(headingTitles(text).size in 9..12)
    }

    @Test
    fun proseThatMentionsAChapterAtTheStartOfParagraphsIsNotAHeading() {
        // One sentence, same shape, numbers 1..5: still body text.
        val prose = (1..5).joinToString("\n\n") { "我讀完第$it 章 才去吃飯。\n${body()}" }
        assertEquals(emptyList(), headingTitles(prose))
        val sentenceBetween = "第1章 開始\n\n${body()}\n\n我讀完第2章 才去吃飯。\n\n${body()}\n\n第3章 結束\n\n${body()}"
        assertEquals(listOf("第1章 開始", "第3章 結束"), headingTitles(sentenceBetween))
        val quoted = "第1章 開始\n\n${body()}\n\n「我讀完第2章 才去吃飯。」\n\n${body()}\n\n第3章 結束\n\n${body()}"
        assertEquals(listOf("第1章 開始", "第3章 結束"), headingTitles(quoted))
        val quotedMany = (1..5).joinToString("\n\n") { "「我讀完第$it 章 才去吃飯。」\n${body()}" }
        assertEquals(emptyList(), headingTitles(quotedMany))
        val plainSentence = (1..5).joinToString("\n\n") { "我讀完第$it 章 才去吃飯\n${body()}" }
        assertEquals(emptyList(), headingTitles(plainSentence))
    }

    @Test
    fun aPrefixThatIsATitleOrSeparatedStillMakesAHeading() {
        assertEquals((1..5).map { "《某書》第$it 章 標題" }, headingTitles(numbered(5) { "《某書》第$it 章 標題" }))
        assertEquals((1..5).map { "【某書】第$it 章 標題" }, headingTitles(numbered(5) { "【某書】第$it 章 標題" }))
        assertEquals((1..5).map { "某章名-第$it 話" }, headingTitles(numbered(5) { "某章名-第$it 話" }))
        assertEquals((1..5).map { "某書：第$it 章" }, headingTitles(numbered(5) { "某書：第$it 章" }))
        assertEquals((1..5).map { "某書/第 $it 章 標題" }, headingTitles(numbered(5) { "某書/第 $it 章 標題" }))
        assertEquals((1..5).map { "某書第 $it 話-副題" }, headingTitles(numbered(5) { "某書第 $it 話-副題" }))
        assertEquals((1..5).map { "【某書名 第0$it 話 一小時前】" }, headingTitles(numbered(5) { "【某書名 第0$it 話 一小時前】" }))
        // The closing full stop and the quotes keep their own conditions.
        assertEquals((1..5).map { "《某書》第$it 章 標題" }, headingTitles(numbered(5) { "《某書》第$it 章 標題。" }))
        // A name that is a sentence is not a prefix.
        assertEquals(emptyList(), headingTitles(numbered(5) { "我讀完第$it 章 才去吃飯" }))
    }

    @Test
    fun twoChaptersWithOneSentenceBetweenThemKeepBothBoundaries() {
        val text = "<第1章>\n\n他回頭看了一眼。\n\n<第2章>\n\n${body()}\n\n<第3章>\n\n${body()}\n\n<第4章>\n\n${body()}"
        assertEquals((1..4).map { "第$it 章".replace(" ", "") }, headingTitles(text))
        val plain = "第1章\n\n他回頭看了一眼。\n\n第2章\n\n${body()}\n\n第3章\n\n${body()}"
        assertEquals(listOf("第1章", "第2章", "第3章"), headingTitles(plain))
    }

    @Test
    fun aBareNumberOneOffRightAfterAHeadingIsItsFaultyCopyButTwoListedNumbersAreNot() {
        // `第198章` and then `197` with nothing between: one chapter (a faulty copy of the number).
        val copy = (1..6).joinToString("\n\n") { "第${it + 1}章\n\n$it\n\n${body()}" }
        assertEquals((2..7).map { "第${it}章" }, headingTitles(copy))
        // The same with a sentence between them are two chapters.
        val apart = (1..6).joinToString("\n\n") { "第${it}章\n\n他回頭看了一眼。\n\n${it + 1}\n\n${body()}" }
        assertTrue(headingTitles(apart).size >= 6)
    }

    @Test
    fun differentPartsOfAChapterKeepTheirBoundaryEvenWhenShort() {
        val text = "第1章 燈 (1)\n\n很短的一句話。\n\n第1章 燈 (2)\n\n${body()}\n\n第2章 影\n\n${body()}\n\n第3章 光\n\n${body()}"
        assertEquals(listOf("第1章 燈 (1)", "第1章 燈 (2)", "第2章 影", "第3章 光"), headingTitles(text))
    }

    @Test
    fun aHeadingCopiedRightAfterItselfWithAnotherWordingOrItsFirstPartIsOneChapter() {
        // Nothing between the two lines: the same number is the same chapter, the titles worded either way.
        val reworded = (1..6).joinToString("\n\n") { "第$it 章 - 委託爭奪戰\n\n第$it 章 爭奪戰\n\n${body()}" }
        assertEquals((1..6).map { "第$it 章 - 委託爭奪戰" }, headingTitles(reworded))
        // A heading and its own first part right after it.
        val firstPart = (1..6).joinToString("\n\n") { "第$it 章\n\n第$it 章 後記 (1)\n\n${body()}" }
        assertEquals((1..6).map { "第$it 章 後記 (1)" }, headingTitles(firstPart))
        // But a sentence and then the second part are two sections.
        val secondPart = "第1章 後記\n\n他回頭看了一眼。\n\n第1章 後記 (2)\n\n${body()}\n\n第2章 下\n\n${body()}\n\n第3章 終\n\n${body()}"
        assertEquals(listOf("第1章 後記", "第1章 後記 (2)", "第2章 下", "第3章 終"), headingTitles(secondPart))
    }

    @Test
    fun aWordOnItsOwnBesideAWornHeadingAndAFaultyBareNumberAreTheSameChapter() {
        val text = (1..5).joinToString("\n\n") { "<第$it 章>\n\n外傳\n\n${body()}" }
        assertEquals(5, headingEntries(text).size)
        // A bare number far off (a typo of the chapter number) right after a plain heading is its copy.
        val typo = (1..6).joinToString("\n\n") { "第${it}章\n\n${it + 700}\n\n${body()}" }
        assertEquals((1..6).map { "第${it}章" }, headingTitles(typo))
    }

    @Test
    fun theSameNumberAndTitleSaidTwiceIsStillMerged() {
        val text = (1..6).joinToString("\n\n") { "<第${it}章>\n\n第${it}章 標題$it\n\n${body()}" }
        assertEquals((1..6).map { "第${it}章 標題$it" }, headingTitles(text))
    }

    @Test
    fun anOversizeLineLeavesNoTinyTailAndKeepsTheFlagWhenNothingFitsToCut() {
        val huge = "他走在回家的路上".repeat(15_000)
        val text = "第1章 開始\n\n$huge\n\n1\n2\n3\n4\n5\n6\n7\n8\n9\n\n第2章 下一章\n\n${body()}\n\n第3章 再下一章\n\n${body()}"
        val outline = outlineOfBoth(text)
        val sizes = outline.entries.map { it.endUtf16 - it.startUtf16 }
        assertTrue(sizes.all { it >= 150 }, sizes.toString())
        assertEquals(3, outline.entries.count { it.source == TextOutlineEntrySource.HEADING && !it.title.endsWith(")") })
        assertTrue(TextOutlineSuspicion.VERY_LONG in outline.entries.first().suspicions || outline.entries.first().endUtf16 < text.indexOf("第2章 下一章"))
    }

    @Test
    fun everyPieceOfACutLongSectionIsAtLeastHalfAPiece() {
        val text = "第1章　開始\n\n" + longText(1_300) + "\n\n第2章　結束\n\n${body()}\n\n第3章　完\n\n${body()}"
        val outline = outlineOfBoth(text)
        val sizes = outline.entries.map { it.endUtf16 - it.startUtf16 }
        assertTrue(sizes.dropLast(2).all { it >= 7_500 }, sizes.toString())
    }

}
