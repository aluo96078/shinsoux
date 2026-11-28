package dev.shinsou.kmp.content.acquisition

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

class TextOutlineTest {
    private fun body(): String = "他走在回家的路上，想著今天發生的事情，心裡有些不安。".repeat(12)

    private fun book(vararg headings: String, blankAfterHeading: Boolean = true): String {
        val gap = if (blankAfterHeading) "\n\n" else "\n"
        return headings.joinToString("\n\n") { "$it$gap${body()}" }
    }

    private fun headingEntries(outline: TextOutline): List<TextOutlineEntry> =
        outline.entries.filter { it.source == TextOutlineEntrySource.HEADING }

    private fun titles(text: String): List<String> = headingEntries(detectTextOutline(text)).map { it.title }

    private fun assertWellFormed(text: String, outline: TextOutline) {
        assertTrue(outline.entries.isNotEmpty())
        assertEquals(text.length, outline.entries.last().endUtf16)
        outline.entries.zipWithNext().forEach { (left, right) ->
            assertTrue(left.startUtf16 < left.endUtf16)
            assertEquals(left.endUtf16, right.startUtf16)
        }
    }

    @Test
    fun traditionalWebnovelWithArabicNumbers() {
        val text = book("第1章　開端", "第2章　相遇", "第3章　離別", "第4章　歸來")
        val outline = detectTextOutline(text)
        assertEquals(listOf("第1章　開端", "第2章　相遇", "第3章　離別", "第4章　歸來"), headingEntries(outline).map { it.title })
        assertTrue(headingEntries(outline).all { it.suspicions.isEmpty() && it.level == TextOutlineLevel.CHAPTER })
        assertWellFormed(text, outline)
    }

    @Test
    fun simplifiedWebnovelWithChineseNumeralsAndNoBlankLineAfterHeading() {
        val text = book("第一章　开端", "第二章　相遇", "第三章　离别", blankAfterHeading = false)
        assertEquals(listOf("第一章　开端", "第二章　相遇", "第三章　离别"), titles(text))
    }

    @Test
    fun compoundChineseNumerals() {
        val hundreds = book("第一百零二章　甲", "第一百零三章　乙", "第一百零四章　丙")
        assertEquals(3, titles(hundreds).size)
        assertTrue(headingEntries(detectTextOutline(hundreds)).all { it.suspicions.isEmpty() })
        val thousands = book("第一千九百九十九章　甲", "第兩千章　乙", "第二千零一章　丙")
        assertEquals(3, titles(thousands).size)
        assertTrue(headingEntries(detectTextOutline(thousands)).all { it.suspicions.isEmpty() })
    }

    @Test
    fun proseLinesAreNotHeadingsEvenBetweenBlankLines() {
        val text = "第一章　開始\n\n${body()}\n\n第一回合他就輸了。\n\n${body()}\n\n" +
            "第二天他去了公司總部\n\n${body()}\n\n第三次見面時，她的臉紅了，像一篇\n\n${body()}"
        assertEquals(listOf("第一章　開始"), titles(text))
    }

    @Test
    fun textWithOnlyProseLikeLinesHasNoHeadings() {
        val text = "第一回合他就輸了。\n\n${body()}\n\n第二天他去了公司總部\n\n${body()}"
        val outline = detectTextOutline(text)
        assertTrue(outline.entries.none { it.source == TextOutlineEntrySource.HEADING })
    }

    @Test
    fun specialSectionsAreRecognized() {
        val text = book("楔子", "第一章　起", "第二章　承", "第三章　轉", "番外一", "尾聲", "後記")
        assertEquals(listOf("楔子", "第一章　起", "第二章　承", "第三章　轉", "番外一", "尾聲", "後記"), titles(text))
        assertEquals(listOf("序章"), titles(book("序章", "第一章　起")).take(1))
        assertTrue("番外 2：外篇" in titles(book("第一章　起", "第二章　承", "番外 2：外篇")))
    }

    @Test
    fun volumesAndChaptersAndNumberRestart() {
        val text = book(
            "第一卷　起", "第一章　a", "第二章　b", "第三章　c",
            "第二卷　承", "第一章　d", "第二章　e", "第三章　f",
        )
        val entries = headingEntries(detectTextOutline(text))
        assertEquals(
            listOf(
                TextOutlineLevel.VOLUME, TextOutlineLevel.CHAPTER, TextOutlineLevel.CHAPTER, TextOutlineLevel.CHAPTER,
                TextOutlineLevel.VOLUME, TextOutlineLevel.CHAPTER, TextOutlineLevel.CHAPTER, TextOutlineLevel.CHAPTER,
            ),
            entries.map { it.level },
        )
        assertTrue(
            entries.none {
                TextOutlineSuspicion.NUMBER_OUT_OF_ORDER in it.suspicions ||
                    TextOutlineSuspicion.DUPLICATE_NUMBER in it.suspicions
            },
        )
    }

    @Test
    fun japaneseHeadings() {
        val text = book("プロローグ", "第十二話　再會", "第十三話　旅立ち", "第十四話　海へ")
        assertEquals(listOf("プロローグ", "第十二話　再會", "第十三話　旅立ち", "第十四話　海へ"), titles(text))
    }

    @Test
    fun koreanHeadings() {
        assertEquals(listOf("제1장 시작", "제2장 만남", "제3장 이별"), titles(book("제1장 시작", "제2장 만남", "제3장 이별")))
        assertEquals(listOf("1화", "2화", "3화"), titles(book("1화", "2화", "3화")))
    }

    @Test
    fun englishHeadings() {
        val text = book("Prologue", "Chapter One", "CHAPTER 2: The Road", "Chapter Three", "Epilogue")
        assertEquals(listOf("Prologue", "Chapter One", "CHAPTER 2: The Road", "Chapter Three", "Epilogue"), titles(text))
        val parts = headingEntries(detectTextOutline(book("Part I", "Chapter 1", "Chapter 2", "Part II", "Chapter 1")))
        assertEquals(
            listOf(
                TextOutlineLevel.VOLUME, TextOutlineLevel.CHAPTER, TextOutlineLevel.CHAPTER,
                TextOutlineLevel.VOLUME, TextOutlineLevel.CHAPTER,
            ),
            parts.map { it.level },
        )
        assertTrue(parts.none { TextOutlineSuspicion.NUMBER_OUT_OF_ORDER in it.suspicions })
    }

    @Test
    fun englishProseIsNotAHeading() {
        val text = "Chapter 3 was the hardest part of the book to write.\n\n${body()}\n\nBook of Days\n\n${body()}"
        assertTrue(headingEntries(detectTextOutline(text)).isEmpty())
    }

    @Test
    fun markdownHeadingsByDepth() {
        val nested = headingEntries(detectTextOutline(book("# Book One", "## Chapter 1", "## Chapter 2")))
        assertEquals(listOf("Book One", "Chapter 1", "Chapter 2"), nested.map { it.title })
        assertEquals(
            listOf(TextOutlineLevel.VOLUME, TextOutlineLevel.CHAPTER, TextOutlineLevel.CHAPTER),
            nested.map { it.level },
        )
        val flat = headingEntries(detectTextOutline(book("## One", "## Two")))
        assertTrue(flat.all { it.level == TextOutlineLevel.CHAPTER })
    }

    @Test
    fun bareNumberClusterIsAcceptedButSingleNumberIsNot() {
        val text = book("1", "2", "3", "4", "5", "6")
        assertEquals(listOf("1", "2", "3", "4", "5", "6"), titles(text))
        assertTrue(titles("他說了很多。\n\n3\n\n然後他走了。").isEmpty())
        assertTrue(titles(book("2024", "3")).isEmpty())
    }

    @Test
    fun outOfSequenceHeadingIsFlaggedOrDemoted() {
        val headings = (1..5).map { "第${it}章　正文$it" } + "第3章　插入" + (6..10).map { "第${it}章　正文$it" }
        val entries = headingEntries(detectTextOutline(book(*headings.toTypedArray())))
        val stray = entries.single { it.title == "第3章　插入" }
        val others = entries.filter { it !== stray }
        assertTrue(
            TextOutlineSuspicion.NUMBER_OUT_OF_ORDER in stray.suspicions ||
                stray.confidence < others.minOf { it.confidence },
        )
        assertTrue(stray.confidence < others.minOf { it.confidence })
        assertTrue(others.none { TextOutlineSuspicion.NUMBER_OUT_OF_ORDER in it.suspicions && it.title != "第4章　正文4" })
    }

    @Test
    fun duplicateNumberIsFlagged() {
        val entries = headingEntries(detectTextOutline(book("第1章　a", "第2章　b", "第2章　c", "第3章　d")))
        assertTrue(TextOutlineSuspicion.DUPLICATE_NUMBER in entries[2].suspicions)
    }

    @Test
    fun veryShortChapterIsFlaggedAndVeryLongIsFlagged() {
        val shortText = "第1章　a\n\n${body()}\n\n第2章　b\n\n短\n\n第3章　c\n\n${body()}"
        val short = headingEntries(detectTextOutline(shortText))
        assertEquals(3, short.size)
        assertTrue(TextOutlineSuspicion.VERY_SHORT in short[1].suspicions)
        val longText = book("第1章　a", "第2章　b", "第3章　c") + "\n\n第4章　d\n\n" + "長長長長\n".repeat(10_000)
        val long = headingEntries(detectTextOutline(longText))
        assertTrue(TextOutlineSuspicion.VERY_LONG in long.last().suspicions)
    }

    @Test
    fun noHeadingsGivesParagraphAlignedSizeSections() {
        val paragraph = "沒有章節標題的一個段落".repeat(10)
        val text = (1..60).joinToString("\n\n") { paragraph }
        val outline = detectTextOutline(text, TextOutlineOptions(fallbackSectionChars = 1000))
        assertTrue(outline.entries.size > 1)
        assertTrue(outline.entries.all { it.source == TextOutlineEntrySource.SIZE_FALLBACK && it.title.isEmpty() })
        outline.entries.drop(1).forEach {
            assertEquals('\n', text[it.startUtf16 - 1])
            assertEquals('\n', text[it.startUtf16 - 2])
            assertTrue(it.endUtf16 - it.startUtf16 >= 1000 || it.endUtf16 == text.length)
        }
        assertWellFormed(text, outline)
    }

    @Test
    fun shortTextWithoutHeadingsIsOneFallbackEntry() {
        val text = "只是一小段文字。\n\n沒有標題。"
        val outline = detectTextOutline(text)
        assertEquals(1, outline.entries.size)
        assertEquals(TextOutlineEntrySource.SIZE_FALLBACK, outline.entries.single().source)
        assertEquals(0, outline.entries.single().startUtf16)
        assertEquals(text.length, outline.entries.single().endUtf16)
    }

    @Test
    fun emptyAndBlankTextHaveNoEntries() {
        assertTrue(detectTextOutline("").entries.isEmpty())
        assertTrue(detectTextOutline(" \n\n ").entries.isEmpty())
        assertEquals(TEXT_OUTLINE_DETECTOR_VERSION, detectTextOutline("").detectorVersion)
    }

    @Test
    fun leadingTextBeforeFirstHeadingGetsItsOwnEntry() {
        val text = "前情提要的一些文字。\n\n" + book("第一章　開始", "第二章　繼續")
        val outline = detectTextOutline(text)
        val first = outline.entries.first()
        assertEquals(TextOutlineEntrySource.LEADING_TEXT, first.source)
        assertEquals("", first.title)
        assertEquals(0, first.startUtf16)
        assertEquals(text.indexOf("第一章"), first.endUtf16)
        assertEquals(3, outline.entries.size)
        assertWellFormed(text, outline)
    }

    @Test
    fun maximumEntriesKeepsTheOutlineWithinTheCap() {
        val text = "前言文字。\n\n" + book(*(1..20).map { "第${it}章　x" }.toTypedArray())
        val outline = detectTextOutline(text, TextOutlineOptions(maximumEntries = 5))
        assertTrue(outline.entries.size <= 5)
        assertWellFormed(text, outline)
    }

    @Test
    fun outputIsOrderedContiguousAndDeterministic() {
        val text = book("序章", "第一卷　起", "第1章　a", "第2章　b", "後記")
        val first = detectTextOutline(text)
        assertEquals(first, detectTextOutline(text))
        assertWellFormed(text, first)
    }

    @Test
    fun cancellationCheckpointIsCalled() {
        var calls = 0
        detectTextOutline(book("第一章", "第二章"), cancellationCheckpoint = { calls++ })
        assertTrue(calls > 0)
    }

    @Test
    fun cjkNumeralParser() {
        assertEquals(103, CjkNumerals.parse("一百零三"))
        assertEquals(12, CjkNumerals.parse("十二"))
        assertEquals(20, CjkNumerals.parse("二十"))
        assertEquals(25, CjkNumerals.parse("二十五"))
        assertEquals(99, CjkNumerals.parse("九十九"))
        assertEquals(2000, CjkNumerals.parse("兩千"))
        assertEquals(1005, CjkNumerals.parse("一千零五"))
        assertEquals(12_000, CjkNumerals.parse("一萬二千"))
        assertEquals(103, CjkNumerals.parse("一〇三"))
        assertEquals(123, CjkNumerals.parse("壹佰貳拾叁"))
        assertEquals(0, CjkNumerals.parse("零"))
        assertEquals(7, CjkNumerals.parse("七"))
        assertEquals(102, CjkNumerals.parse("一百二"))
        assertNull(CjkNumerals.parse(""))
        assertNull(CjkNumerals.parse("二三十"))
        assertNull(CjkNumerals.parse("百"))
        assertNull(CjkNumerals.parse("abc"))
    }

    @Test
    fun romanNumeralParser() {
        assertEquals(4, TextOutlinePatterns.romanToInt("IV"))
        assertEquals(14, TextOutlinePatterns.romanToInt("xiv"))
        assertNull(TextOutlinePatterns.romanToInt("IIV"))
        assertNull(TextOutlinePatterns.romanToInt("of"))
    }

    @Test
    fun longCanonicalRomanNumeralsAreRead() {
        assertEquals(188, TextOutlinePatterns.romanToInt("CLXXXVIII"))
        assertEquals(3888, TextOutlinePatterns.romanToInt("MMMDCCCLXXXVIII"))
        assertEquals(3999, TextOutlinePatterns.romanToInt("MMMCMXCIX"))
        assertNull(TextOutlinePatterns.romanToInt("IIII"))
        assertNull(TextOutlinePatterns.romanToInt("VV"))
        assertNull(TextOutlinePatterns.romanToInt("MMMMMMMMMMMMMMMM"))
        assertEquals(188, TextOutlinePatterns.parse("Chapter CLXXXVIII")?.number)
    }

    @Test
    fun paddedBareNumberSequenceStaysOneCluster() {
        val twelve = (1..12).map { it.toString().padStart(2, '0') }
        assertEquals(twelve, titles(book(*twelve.toTypedArray())))
        val hundreds = (1..15).map { it.toString().padStart(3, '0') }
        assertEquals(hundreds, titles(book(*hundreds.toTypedArray())))
        val plain = (1..12).map(Int::toString)
        assertEquals(plain, titles(book(*plain.toTypedArray())))
    }

    @Test
    fun headingLikeLinesInsideCodeFencesAreIgnored() {
        val fenced = "第1章　開端\n\n${body()}\n\n```\n第2章　不是標題\n```\n\n第3章　相遇\n\n${body()}\n\n" +
            "~~~~\n第4章　也不是\n~~~\n第5章　仍在圍欄內\n~~~~\n\n第6章　離別\n\n${body()}"
        // Fences are honoured in Markdown-like text: here the caller knows it is Markdown.
        val hinted = detectTextOutline(fenced, TextOutlineOptions(markdownHint = true))
        assertEquals(listOf("第1章　開端", "第3章　相遇", "第6章　離別"), headingEntries(hinted).map { it.title })
        // A shorter closing run does not end the block; a different character does not either.
        val nested = "# 一\n\n${body()}\n\n````\n```\n# 假\n```\n# 還是假\n````\n\n# 二\n\n${body()}"
        assertEquals(listOf("一", "二"), titles(nested))
    }

    @Test
    fun unclosedFenceHidesTheRestOnlyInMarkdown() {
        val markdown = "# 一\n\n${body()}\n\n```\n# 代碼裡的標題\n\n${body()}"
        assertEquals(listOf("一"), titles(markdown))
        // A stray fence in a webnovel must not hide the chapters after it.
        val webnovel = "第1章　甲\n\n```\n${body()}\n\n第2章　乙\n\n${body()}\n\n第3章　丙\n\n${body()}"
        assertEquals(listOf("第1章　甲", "第2章　乙", "第3章　丙"), titles(webnovel))
    }

    @Test
    fun recognizersRejectWordsThatBeginWithAUnit() {
        listOf("第一回合他就輸了", "第三部分析了這個問題", "第二集合完畢", "第一章程序員", "第一話說到這裡").forEach {
            assertNull(TextOutlinePatterns.parse(it), it)
        }
        assertTrue(TextOutlinePatterns.parse("第十二話 再會") != null)
        assertTrue(TextOutlinePatterns.parse("第十二話再會") != null)
    }

    @Test
    fun scorerPenalizesSentencePunctuationAndRewardsRegularClusters() {
        val scorer = TextOutlineScorer()
        val base = TextOutlineFeatures(
            kind = TextOutlineHeadingKind.CJK_NUMBERED,
            blankBefore = true,
            blankAfter = true,
            lengthChars = 8,
            endsWithStrongPunctuation = false,
            endsWithMildPunctuation = false,
            tailCommas = 0,
            directTitle = false,
            clusterRegular = false,
            clusterSize = 1,
            continuity = 0.0,
        )
        val plain = scorer.confidence(base)
        assertTrue(plain in 0.0..1.0)
        val strong = scorer.confidence(base.copy(endsWithStrongPunctuation = true))
        val mild = scorer.confidence(base.copy(endsWithMildPunctuation = true))
        assertTrue(strong < mild && mild < plain)
        assertTrue(scorer.confidence(base.copy(clusterRegular = true, clusterSize = 10)) > plain)
        assertTrue(scorer.confidence(base.copy(continuity = -1.0)) < plain)
        assertFalse(scorer.confidence(base.copy(kind = TextOutlineHeadingKind.BARE_NUMBER)) > plain)
        assertTrue(scorer.confidence(base.copy(tailCommas = 1)) < plain)
        assertTrue(scorer.confidence(base.copy(tailCommas = 3)) < scorer.confidence(base.copy(tailCommas = 1)))
    }

    @Test
    fun thousandsOfDecoratedTildeLinesAreNotFencesAndCostNothing() {
        val decoration = "~~~求月票~~~"
        val text = book("第1章　甲", "第2章　乙") + "\n\n" + (1..3_000).joinToString("\n") { decoration } + "\n\n" +
            book("第3章　丙", "第4章　丁")
        val started = TimeSource.Monotonic.markNow()
        assertEquals(listOf("第1章　甲", "第2章　乙", "第3章　丙", "第4章　丁"), titles(text))
        assertTrue(started.elapsedNow() < 10.seconds, "took ${started.elapsedNow()}")
        // Also inside a Markdown text: decorated lines are no fence there either.
        val markdown = "# 一\n\n${body()}\n\n" + (1..3_000).joinToString("\n") { decoration } + "\n\n# 二\n\n${body()}"
        assertEquals(listOf("一", "二"), titles(markdown))
    }

    @Test
    fun pairedBareTildeSeparatorsInANovelKeepEveryChapter() {
        val separator = "~~~~~~"
        val text = "第1章　甲\n\n${body()}\n\n$separator\n\n${body()}\n\n第2章　乙\n\n${body()}\n\n$separator\n\n" +
            "第3章　丙\n\n${body()}\n\n第4章　丁\n\n${body()}"
        assertEquals(listOf("第1章　甲", "第2章　乙", "第3章　丙", "第4章　丁"), titles(text))
    }

    @Test
    fun aCodeFenceInAMarkdownDocumentStillHidesItsHeadingLikeLines() {
        val text = "# 標題\n\n${body()}\n\n```kotlin\n# comment\nval a = 1\n```\n\n## 下一節\n\n${body()}\n\n" +
            "~~~\n# 另一個註解\n~~~\n\n## 最後\n\n${body()}"
        assertEquals(listOf("標題", "下一節", "最後"), titles(text))
    }

    @Test
    fun fencesAreHonouredInATextTheCallerKnowsIsMarkdown() {
        val text = "```\n第1章　不是標題\n```\n\n${body()}\n\n第2章　甲\n\n${body()}\n\n第3章　乙\n\n${body()}"
        assertEquals(listOf("第1章　不是標題", "第2章　甲", "第3章　乙"), titles(text))
        val hinted = headingEntries(detectTextOutline(text, TextOutlineOptions(markdownHint = true))).map { it.title }
        assertEquals(listOf("第2章　甲", "第3章　乙"), hinted)
    }

    @Test
    fun aBacktickLineWithABacktickInItsInfoStringIsNotAFence() {
        val text = "# 一\n\n${body()}\n\n```inline``` 之後\n\n# 二\n\n${body()}"
        assertEquals(listOf("一", "二"), titles(text))
    }

    @Test
    fun fenceChecksStayWithinTheirLine() {
        // Many fence-like opening lines in a Markdown text with one huge line at the end: nothing
        // looks past its own line for a backtick.
        val lines = (1..20_000).joinToString("\n") { "```kt" }
        val huge = "`".repeat(3) + "a".repeat(3_000_000)
        val text = "# 一\n\n${body()}\n\n# 二\n\n${body()}\n\n$huge"
        val started = TimeSource.Monotonic.markNow()
        assertEquals(listOf("一", "二"), titles(text))
        // The 120,000 characters of fence lines are one section too long to be a chapter: cut by size into `二 (2)`, `二 (3)`...
        assertEquals(
            listOf("一", "二"),
            titles("# 一\n\n${body()}\n\n# 二\n\n${body()}\n\n$lines").filterNot { Regex(""" \(\d+\)$""").containsMatchIn(it) },
        )
        assertTrue(started.elapsedNow() < 10.seconds, "took ${started.elapsedNow()}")
    }

    @Test
    fun commasAfterTheSeparatorDoNotRejectATitle() {
        listOf("第12章 師兄，請留步", "第100章 你好，世界", "Chapter 3: Hello, World", "第5章　他說，好").forEach {
            assertTrue(TextOutlinePatterns.parse(it) != null, it)
        }
        val text = book("第11章 甲", "第12章 師兄，請留步", "第13章 你好，世界", "第14章 乙")
        assertEquals(4, titles(text).size)
        assertEquals(listOf("Chapter 1", "Chapter 2: Hello, World", "Chapter 3"), titles(book("Chapter 1", "Chapter 2: Hello, World", "Chapter 3")))
    }

    @Test
    fun proseWithCommasIsStillNotAHeading() {
        // The earlier false positives, and why each is rejected: no unit after the number (第二天, 第三次),
        // or a word that begins with the unit (第一回合).
        listOf("第一回合他就輸了。", "第二天他去了公司總部", "第三次見面時，她的臉紅了，像一篇").forEach {
            assertNull(TextOutlinePatterns.parse(it), it)
        }
        assertNull(TextOutlinePatterns.parse("第12章 他說，我不去了。"))
        assertTrue(TextOutlinePatterns.parse("第50章 他說，我不去了，你們去吧，我累了，真的不想再走了，你們自己去吧") != null)
        assertNull(TextOutlinePatterns.parse("第12章 他說；我不去了"))
        // A separated sentence of several commas is parsed, but scores below a real title.
        val sentence = "第50章 他說，我不去了，你們去吧，我累了，真的不想再走了，你們自己去吧"
        val text = book("第1章　甲", "第2章　乙", "第3章　丙") + "\n\n$sentence\n\n${body()}"
        assertFalse(sentence in titles(text))
    }

    @Test
    fun spacesAroundTheNumberOfAChapterHeadingAreAccepted() {
        assertEquals(1, TextOutlinePatterns.parse("第 1 章 開端")?.number)
        assertEquals(12, TextOutlinePatterns.parse("第　十二　章")?.number)
        assertEquals(12, TextOutlinePatterns.parse("第  十二  章　再會")?.number)
        assertEquals(TextOutlineLevel.VOLUME, TextOutlinePatterns.parse("第 二 卷")?.level)
        assertNull(TextOutlinePatterns.parse("第   1章"))
        assertNull(TextOutlinePatterns.parse("第 1   章"))
        assertNull(TextOutlinePatterns.parse("第 一 回合他就輸了"))
        assertEquals(
            listOf("第 1 章 開端", "第 2 章 相遇", "第 3 章 離別"),
            titles(book("第 1 章 開端", "第 2 章 相遇", "第 3 章 離別")),
        )
    }

    @Test
    fun sideStoryMayCarryANumber() {
        val parsed = listOf("番外篇一", "番外篇 2", "番外篇", "番外 3", "番外一").map { TextOutlinePatterns.parse(it) }
        assertTrue(parsed.all { it != null })
        assertTrue(parsed.all { it!!.kind == TextOutlineHeadingKind.SPECIAL })
        assertEquals(
            listOf("第一章　起", "第二章　承", "番外篇一", "番外篇 2"),
            titles(book("第一章　起", "第二章　承", "番外篇一", "番外篇 2")),
        )
    }

    @Test
    fun aVolumeAndChapterOnOneLineIsAChapterThatNamesItsVolume() {
        val parsed = TextOutlinePatterns.parse("第七卷 山海經 第661章 眉兒")!!
        assertEquals(TextOutlineLevel.CHAPTER, parsed.level)
        assertEquals(661, parsed.number)
        assertEquals("第661章 眉兒", parsed.title)
        assertEquals("第七卷 山海經", parsed.volumeTitle)
        assertEquals(TextOutlinePatterns.parse("第1章 a")!!.signature, parsed.signature)
        // Without a volume name, without spaces, and with other volume and chapter units.
        assertEquals("第二卷", TextOutlinePatterns.parse("第二卷 第5章 乙")?.volumeTitle)
        assertEquals("第三篇初探", TextOutlinePatterns.parse("第三篇初探第12回 丙")?.volumeTitle)
        assertEquals(12, TextOutlinePatterns.parse("第三篇初探第12回 丙")?.number)
        assertEquals("第四部：星海", TextOutlinePatterns.parse("第四部：星海：第7章 丁")?.volumeTitle)
        // A plain volume, and a volume followed by something that is no chapter, stay volumes.
        assertEquals(TextOutlineLevel.VOLUME, TextOutlinePatterns.parse("第七卷 山海經")?.level)
        assertNull(TextOutlinePatterns.parse("第七卷 山海經")?.volumeTitle)
        assertNull(TextOutlinePatterns.parse("第七卷 山海經 第三天")?.volumeTitle)
        assertNull(TextOutlinePatterns.parse("第一卷入第二章的故事，很長。")?.volumeTitle)
    }

    @Test
    fun inlineVolumeChaptersCountUpWithoutSuspicionsAndMakeNoVolumeEntry() {
        val text = book(
            "第一卷 起 第1章 甲", "第一卷 起 第2章 乙", "第一卷 承 第3章 丙", "第二卷 轉 第4章 丁", "第二卷 轉 第5章 戊",
        )
        val entries = headingEntries(detectTextOutline(text))
        assertEquals(listOf("第1章 甲", "第2章 乙", "第3章 丙", "第4章 丁", "第5章 戊"), entries.map { it.title })
        assertEquals(listOf("第一卷 起", "第一卷 起", "第一卷 承", "第二卷 轉", "第二卷 轉"), entries.map { it.volumeTitle })
        assertTrue(entries.all { it.level == TextOutlineLevel.CHAPTER && it.suspicions.isEmpty() })
    }

    @Test
    fun chapterNumbersMayRestartWhenTheInlineVolumeChanges() {
        val text = book("第一卷 起 第1章 甲", "第一卷 起 第2章 乙", "第一卷 起 第3章 丙", "第二卷 承 第1章 丁", "第二卷 承 第2章 戊")
        val entries = headingEntries(detectTextOutline(text))
        assertEquals(5, entries.size)
        assertTrue(entries.all { it.suspicions.isEmpty() })
    }

    @Test
    fun titlesEndingWithExclamationQuestionOrEllipsisAreHeadingsInACluster() {
        val titles = listOf("第1章 許木！", "第2章 師兄？", "第3章 天道？", "第4章 “誰，也不能離去！”", "第5章 結束……", "第6章 完")
        assertEquals(titles, titles(book(*titles.toTypedArray())))
        assertEquals(titles, titles(book(*titles.toTypedArray(), blankAfterHeading = false)))
        // A closing sentence mark or a dangling comma is still a sentence.
        listOf("第1章 他說了。", "第1章 他說；").forEach { assertNull(TextOutlinePatterns.parse(it), it) }
        val prose = "第7章 他說，我不去，你們去，我累了，不想走！"
        assertFalse(prose in titles(book(*titles.toTypedArray(), prose)))
    }

    @Test
    fun gluedAndCommaProseWithSentenceMarksStaysRejected() {
        listOf(
            "第三章，我會繼續寫，但不敢保證，不敢承諾會寫完，我很累，我盡力，大家見諒。",
            "第938章“殺”清水一聲咆哮，整個人一衝而出，全身紅光瀰漫…",
            "第一章送上，還有2章，莫急。:",
            "第12章此人身穿黑衣，看起來約四旬左右，面色陰沉，眼中露出輕蔑，在其眉心上，赫然有一個印。",
        ).forEach { assertNull(TextOutlinePatterns.parse(it), it) }
        // A short glued title may end with an exclamation mark.
        assertEquals(1548, TextOutlinePatterns.parse("第1548章王林餘威！")?.number)
    }

    @Test
    fun trailingBracketedNotesAreIgnoredWhenJudgingAHeading() {
        listOf(
            "第683章 驚退千葵子（第三更，求月票）",
            "第344章 還記得巨富么（第三更，求月票。）",
            "第704章 一世輪回，結束……（第四更！）",
            "第668章 四年前之因 （第二更）",
            "第9章 甲【求票，求推薦，求收藏，拜託了】",
            "第10章 乙(加更,謝謝大家,感謝支持)",
            "第11章 丙[第一更，求月票]",
        ).forEach { line ->
            val parsed = TextOutlinePatterns.parse(line)
            assertTrue(parsed != null, line)
            assertEquals(line, parsed.title)
            assertTrue(parsed.annotationLength > 0 && parsed.titleTail.none { it in "（）()【】[]更票" }, line)
        }
        val lines = listOf("第1章 甲（第二更，求月票）", "第2章 乙！（第三更，求月票。）", "第3章 丙（第四更！）")
        assertEquals(lines, titles(book(*lines.toTypedArray())))
        // A note does not excuse prose before it.
        assertNull(TextOutlinePatterns.parse("第5章 他說了。（第二更）"))
    }

    @Test
    fun rangeHeadingsWithFullwidthDashesAreChapters() {
        assertEquals(52, TextOutlinePatterns.parse("第五十二章－－六十一章（縮改）")?.number)
        assertEquals(64, TextOutlinePatterns.parse("第六十四章－－－七十章（縮改）")?.number)
        assertEquals(1, TextOutlinePatterns.parse("第1章——十章 甲")?.number)
        assertEquals(3, TextOutlinePatterns.parse("第3章–5章")?.number)
        val lines = listOf("第三章 丙", "第四章－－十章（縮改）", "第十一章 戊")
        assertEquals(lines, titles(book(*lines.toTypedArray())))
    }

    @Test
    fun twoNumbersInOneHeadingCountAsTheFirst() {
        assertEquals(979, TextOutlinePatterns.parse("第979、980章 甲（二合一）")?.number)
        assertEquals(979, TextOutlinePatterns.parse("第979、980章")?.number)
        assertEquals(TextOutlineLevel.CHAPTER, TextOutlinePatterns.parse("第九、十章 乙")?.level)
        assertNull(TextOutlinePatterns.parse("第979、章 甲"))
    }

    @Test
    fun aLargeNovelOutlineStaysFast() {
        val chapter = "他走在回家的路上，想著今天發生的事情，心裡有些不安。".repeat(20)
        val text = StringBuilder()
        for (number in 1..2000) {
            val volume = (number - 1) / 200 + 1
            text.append("第${volume}卷 名字 第${number}章 標題${number}！（第二更，求月票）\n").append(chapter).append("\n\n")
        }
        val started = TimeSource.Monotonic.markNow()
        val entries = headingEntries(detectTextOutline(text.toString()))
        assertEquals(2000, entries.size)
        assertTrue(entries.all { it.suspicions.isEmpty() })
        assertTrue(started.elapsedNow() < 5.seconds, "took ${started.elapsedNow()}")
    }

    @Test
    fun legacyDetectorStaysFrozen() {
        // The block layout and the reader's pagination depend on the old detector exactly as it is,
        // including its false positives; the display outline is detectTextOutline, not this.
        val text = "第一章 開始\n正文\n第一回合他就輸了。\n正文"
        assertEquals(listOf(0, text.indexOf("第一回合")), textChapterHeadingStarts(text))
    }
}
