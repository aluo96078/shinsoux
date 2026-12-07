package dev.shinsou.kmp.content.acquisition

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * docs/reports/0013 section 9.C (round 2 review): when the numbers of the headings may start again, and which names before a number
 * make a heading. A restart needs a reason (a table of contents right before it, or words that name a part with numbers of its own);
 * a name that only a space sets off from the number is a title of the book only when it repeats. Every text is made up.
 */
class TextOutlineRestartAndPrefixTest {
    private fun body(): String = "他走在回家的路上，想著今天發生的事情，心裡有些不安。".repeat(12)

    private fun book(vararg headings: String): String = headings.joinToString("\n\n") { "$it\n\n${body()}" }

    private fun headingTitles(text: String, title: String? = null): List<String> {
        val options = TextOutlineOptions(titleHint = title)
        val fromString = detectTextOutline(text, options)
        withPagedText(text) { paged -> assertEquals(fromString, detectTextOutline(paged, options)) }
        return fromString.entries.filter { it.source == TextOutlineEntrySource.HEADING }.map { it.title }
    }

    private fun chapterNumber(title: String): Int = Regex("第\\s*(\\d+)").find(title)!!.groupValues[1].toInt()

    // ---- restarts ----

    @Test
    fun aDescendingRunOfLinesInsideAChapterIsNotChapters() {
        for (shape in listOf<(Int) -> String>({ "第$it 章 標題$it" }, { "<第$it 章>" }, { "第$it 章 標題$it。" })) {
            val before = (1..37).map(shape)
            val after = (38..45).map(shape)
            val quoted = (4..6).joinToString("\n\n") { shape(it) }
            val text = book(*before.toTypedArray()) + "\n\n$quoted\n\n${body()}\n\n" + book(*after.toTypedArray())
            val titles = headingTitles(text)
            assertEquals((1..45).toList(), titles.map(::chapterNumber), titles.toString())
        }
    }

    @Test
    fun aTableOfContentsOfNineAndTwoChaptersKeepsBothChapters() {
        for (shape in listOf<(Int) -> String>({ "第$it 章 標題$it" }, { "<第$it 章 標題$it>" }, { "第$it 章 標題$it。" })) {
            val contents = (1..9).joinToString("\n") { shape(it) }
            val text = "書名\n\n目錄\n\n$contents\n\n" + book(shape(1), shape(2))
            val outline = detectTextOutline(text)
            val headings = outline.entries.filter { it.source == TextOutlineEntrySource.HEADING }
            assertEquals(listOf(1, 2), headings.map { chapterNumber(it.title) }, headings.map { it.title }.toString())
            val front = text.substring(outline.entries.first().startUtf16, outline.entries.first().endUtf16)
            assertTrue(front.contains("目錄") && front.contains(shape(9)))
        }
    }

    @Test
    fun aRestartThatNamesASideStoryStillCounts() {
        val text = book(*(1..12).map { "某書-第$it 話" }.toTypedArray()) + "\n\n" + book(*(1..4).map { "某書-外傳第$it 話" }.toTypedArray())
        assertEquals(16, headingTitles(text).size)
        val korean = book(*(1..12).map { "Chapter ${it}화" }.toTypedArray()) + "\n\n" + book(*(1..4).map { "Chapter 외전 ${it}화" }.toTypedArray())
        assertEquals(16, headingTitles(korean).size)
    }

    @Test
    fun aRestartWithoutAReasonInsideTheBookIsNotTaken() {
        val text = book(*(1..12).map { "某書-第$it 話" }.toTypedArray()) + "\n\n" + book(*(1..4).map { "某書-第$it 話" }.toTypedArray())
        assertEquals((1..12).map { "某書-第$it 話" }, headingTitles(text))
    }

    // ---- prefixes ----

    @Test
    fun aSentenceWithASpaceAfterItsFirstWordsIsNotAHeadingEvenFiveTimes() {
        val prose = (1..5).joinToString("\n\n") { "我讀完 第$it 章 才去吃飯。\n${body()}" }
        assertEquals(emptyList(), headingTitles(prose))
        val quoted = (1..5).joinToString("\n\n") { "「我讀完 第$it 章 才去吃飯。」\n${body()}" }
        assertEquals(emptyList(), headingTitles(quoted))
        val between = "第1章 開始\n\n${body()}\n\n我讀完 第2章 才去吃飯。\n\n${body()}\n\n第3章 結束\n\n${body()}"
        assertEquals(listOf("第1章 開始", "第3章 結束"), headingTitles(between))
    }

    @Test
    fun aNameSetOffByASpaceIsAPrefixOnlyWhenItRepeats() {
        // Three of them: not a name of the book. Four or more with the same name: it is.
        assertEquals(emptyList(), headingTitles(book("某書 第1章 標題", "某書 第2章 標題", "某書 第3章 標題")))
        assertEquals((1..4).map { "某書 第$it 章 標題" }, headingTitles(book(*(1..4).map { "某書 第$it 章 標題" }.toTypedArray())))
        // Four different names do not make a name that repeats.
        assertEquals(emptyList(), headingTitles(book("甲書 第1章 標題", "乙書 第2章 標題", "丙書 第3章 標題", "丁書 第4章 標題")))
    }

    @Test
    fun aNameThatRunsStraightIntoTheNumberIsAPrefixOnlyWhenItRepeats() {
        assertEquals((1..5).map { "某書第$it 集" }, headingTitles(book(*(1..5).map { "某書第$it 集" }.toTypedArray())))
        assertEquals(emptyList(), headingTitles(book("某書第1集", "某書第2集", "某書第3集")))
    }

    @Test
    fun aMarkedOffNameStaysAPrefixWithoutRepeating() {
        assertEquals((1..3).map { "某書：第$it 章" }, headingTitles(book(*(1..3).map { "某書：第$it 章" }.toTypedArray())))
        assertEquals((1..3).map { "《某書》第$it 章 標題" }, headingTitles(book(*(1..3).map { "《某書》第$it 章 標題。" }.toTypedArray())))
    }

    @Test
    fun aBookWhoseTitleIsWrittenADifferentWayInEveryHeadingStillHasItsHeadings() {
        // A name that does not repeat exactly but is on many headings (a machine translation of the title that varies), full stops and all.
        val names = listOf("某書", "某本書", "某一書", "這本書", "此書")
        val headings = (1..24).map { "${names[it % names.size]} 第$it 話 標題$it。" }
        // Lines that end in a full stop are headings only where the title of the book heads several of them (round 3 review #7): the title says it.
        assertEquals((1..24).toList(), headingTitles(book(*headings.toTypedArray()), "某本書").map(::chapterNumber))
        assertEquals(emptyList(), headingTitles(book(*headings.toTypedArray())), "without the title they are sentences, however many")
        // Few of them carry the title.
        assertEquals(emptyList(), headingTitles(book(*headings.take(5).toTypedArray()), "某本書"))
    }

    @Test
    fun aNameThatCountsItselfIsOneNameThatRepeats() {
        assertEquals((1..6).toList(), headingTitles(book(*(1..6).map { "$it.txt 外傳 第$it 話" }.toTypedArray())).map(::chapterNumber))
    }

    @Test
    fun aWordOnALineJustBeforeNamesTheRestart() {
        // `外傳` on its own line, a few lines of its contents, then the numbers start again.
        val main = book(*(1..12).map { "第$it 章 標題$it" }.toTypedArray())
        val extras = "外傳\n\n柔靜\n\n目錄\n\n" + book(*(1..4).map { "第$it 章 外標題$it" }.toTypedArray())
        assertEquals(4, headingTitles("$main\n\n$extras").count { it.contains("外標題") })
        // The same without the word is not a start again.
        val plain = book(*(1..4).map { "第$it 章 外標題$it" }.toTypedArray())
        assertEquals(0, headingTitles("$main\n\n柔靜\n\n目錄\n\n$plain").count { it.contains("外標題") })
    }

    @Test
    fun aSecondRunOfNumbersBesideTheChaptersIsNotAFallBack() {
        // Parts of a book (`第二幕`, `第三章`) between its chapters (`第14章`) count on their own.
        val lines = (1..30).flatMap { n ->
            listOfNotNull("第${n}章 標題$n", "第${listOf("", "一", "二", "三")[n / 10]}幕 篇名$n".takeIf { n % 10 == 5 && n in 10..30 })
        }
        val titles = headingTitles(book(*lines.toTypedArray()))
        assertEquals(30 + 2, titles.size, titles.toString())
    }

    @Test
    fun oneMisprintedNumberDoesNotTurnTheChaptersAfterItIntoAStartAgain() {
        val lines = (1..20).map { "第$it 章" } + "第2020章 手誤" + (22..40).map { "第$it 章" }
        val titles = headingTitles(book(*lines.toTypedArray()))
        assertTrue((22..40).all { n -> titles.any { it.contains("第$n 章") || it.contains("第${n}章") } }, titles.toString())
    }

    // ---- the book's own title, and what a restart names (docs/reports/0013 section 9.E, round 3 review #7) ----

    @Test
    fun aNameThatIsTheTitleOfTheBookIsEnoughForAHeadingEvenWhenItAppearsThreeTimes() {
        val text = book(*(1..3).map { "玻璃之城第${it}章" }.toTypedArray())
        assertEquals(emptyList(), headingTitles(text), "without the title there is no evidence")
        assertEquals(3, headingTitles(text, "玻璃之城").size)
        assertEquals(3, headingTitles(text, "《玻璃之城》(完結).").size, "marks and spacing of the title do not matter")
        assertEquals(emptyList(), headingTitles(text, "另一本書"), "the name of another book is no evidence")
    }

    @Test
    fun theTitleOfTheBookDoesNotMakeASentenceThatMentionsAChapterAHeading() {
        val sentences = (1..8).map { "我讀完 第${it}章 才去吃飯。" }.toTypedArray()
        assertEquals(emptyList(), headingTitles(book(*sentences), "測試書名"))
        assertEquals(emptyList(), headingTitles(book(*sentences)))
    }

    @Test
    fun aTitleWrittenALittleDifferentlyEachTimeIsTheBookEvenWhenALineEndsInAFullStop() {
        val names = listOf("冬城小囚犯", "冬城", "冬城小囚犯", "冬城小")
        val headings = names.mapIndexed { index, name -> "$name 第${index + 1}話。" }
        val text = book(*headings.toTypedArray())
        assertEquals(emptyList(), headingTitles(text))
        assertEquals(4, headingTitles(text, "冬城小囚犯-人工(含外傳)c").size)
    }

    @Test
    fun aSentenceWithTheWordForAVolumeInItDoesNotLetNumbersStartAgain() {
        for (cue in listOf("他拿起一本小說。這部作品一直很受歡迎。", "這一卷書的故事講完了。", "她是公司的部長，今天沒有來上班。")) {
            val before = (30..37).map { "第${it}章 正文章" }
            val after = (38..45).map { "第${it}章 正文章" }
            val quoted = (4..6).joinToString("\n\n") { "第${it}章 引用標題" }
            val text = book(*before.toTypedArray()) + "\n\n$cue\n\n" + quoted + "\n\n" + body() + "\n\n" + book(*after.toTypedArray())
            assertEquals((30..45).toList(), headingTitles(text).map(::chapterNumber), cue)
        }
    }

    @Test
    fun aLineThatIsTheNameOfAPartLetsNumbersStartAgain() {
        for (name in listOf("外傳", "【番外篇】", "《書名》外傳", "第二部", "卷二", "下卷", "外傳 一", "특별 에피소드")) {
            val before = (30..37).map { "第${it}章 正文章" }
            val side = (1..3).map { "第${it}章 外傳章" }
            val text = book(*before.toTypedArray()) + "\n\n$name\n\n" + book(*side.toTypedArray())
            val numbers = headingTitles(text).filter { Regex("第\\s*\\d+\\s*章").containsMatchIn(it) }.map(::chapterNumber)
            assertEquals((30..37).toList() + (1..3).toList(), numbers, name)
        }
    }

    @Test
    fun aNameThatSaysTheSameNumberAsTheHeadingMakesItAHeadingWithoutAnyTitle() {
        val headings = (1..3).map { "Ch. $it 某個標題 第 $it 章 5 月 $it 日 有一次在修煉時，父親說。" }
        assertEquals((1..3).toList(), headingTitles(book(*headings.toTypedArray())).map(::chapterNumber))
        // Another number in the name is no echo.
        val others = (1..3).map { "Ch. ${it + 7} 某個標題 第 $it 章 5 月 $it 日 有一次在修煉時，父親說。" }
        assertEquals(emptyList(), headingTitles(book(*others.toTypedArray())))
    }

    @Test
    fun aSentenceLineWithTheNameOfSeveralPlainHeadingsIsAHeadingToo() {
        // A heading with its first words glued on ends in a full stop; the name before the number is the one that heads other lines.
        val plain = (1..8).map { "冬堡的嬰兒囚犯大人 第$it 話" }
        val glued = "冬堡的嬰兒囚犯大人 第9 話 他走了過來。"
        val sentences = (1..8).map { "我讀完 第$it 章 才去吃飯。" }
        assertEquals((1..9).toList(), headingTitles(book(*plain.toTypedArray(), glued)).map(::chapterNumber), headingTitles(book(*plain.toTypedArray(), glued)).toString())
        assertEquals(emptyList(), headingTitles(book(*sentences.toTypedArray())))
    }

    // ---- round 4 review #7 (docs/reports/0013 section 9.G): the evidence is the line's own ----

    @Test
    fun threeHeadingsThatEndInAFullStopDoNotMakeEveryOtherSentenceThatMentionsAChapterAHeading() {
        val headings = (1..3).map { "玻璃之城第${it}章。" }
        val prose = (4..8).map { "我讀完 第${it}章 才去吃飯。" }
        val text = book(*(headings + prose).toTypedArray())
        // The three lines that begin with the book's title are headings; the five sentences that only mention a chapter number are not.
        assertEquals((1..3).map { "玻璃之城第${it}章" }, headingTitles(text, "玻璃之城"))
        assertEquals(emptyList(), headingTitles(text), "without the title there is no evidence at all")
        // Another way the title is written still is the title's, line by line (it shares characters of it; `我讀完` shares none).
        val variants = (1..3).map { "玻璃之城 第${it}章。" } + (4..5).map { "我讀完 第${it}章 才去吃飯。" } + "玻璃之城第6章。"
        assertEquals(listOf("玻璃之城 第1章", "玻璃之城 第2章", "玻璃之城 第3章", "玻璃之城第6章"), headingTitles(book(*variants.toTypedArray()), "玻璃之城"))
    }

    @Test
    fun aSentenceThatBeginsWithTheNameOfAPartDoesNotLetNumbersStartAgain() {
        for (cue in listOf("「番外篇還沒有寫完，請讀者耐心等候。」", "番外篇還沒有寫完，請讀者耐心等候。", "外傳的部分之後會補上，敬請期待。", "第二部分的內容，作者還在整理。")) {
            val before = (30..37).map { "第${it}章 正文章" }
            val after = (38..45).map { "第${it}章 正文章" }
            val quoted = (4..6).joinToString("\n\n") { "第${it}章 引用標題" }
            val text = book(*before.toTypedArray()) + "\n\n$cue\n\n" + quoted + "\n\n" + body() + "\n\n" + book(*after.toTypedArray())
            assertEquals((30..45).toList(), headingTitles(text).map(::chapterNumber), cue)
        }
    }

    @Test
    fun theNameOfAPartThatBeginsALineStillLetsNumbersStartAgainAsAName() {
        for (name in listOf("番外篇 一", "番外篇：初遇", "【番外篇】 日常", "外傳 1")) {
            val before = (30..37).map { "第${it}章 正文章" }
            val side = (1..3).map { "第${it}章 外傳章" }
            val text = book(*before.toTypedArray()) + "\n\n$name\n\n" + book(*side.toTypedArray())
            val numbers = headingTitles(text).filter { Regex("第\\s*\\d+\\s*章").containsMatchIn(it) }.map(::chapterNumber)
            assertEquals((30..37).toList() + (1..3).toList(), numbers, name)
        }
    }
}
