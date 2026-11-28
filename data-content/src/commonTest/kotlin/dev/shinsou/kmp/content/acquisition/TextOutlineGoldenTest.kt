package dev.shinsou.kmp.content.acquisition

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Detector v1 is frozen: chapter splits derive unit identities from the outline
 * (docs/architecture/0009-local-content-chapter-split.md), so what [detectTextOutline] returns for
 * a given text must not change. A change to this golden output is a change of the detector and
 * needs [TEXT_OUTLINE_DETECTOR_VERSION] bumped in the same change.
 *
 * Note: v1 was finalized on 2026-11-24, before any release, so the inline-volume and annotation corpora were added without a bump.
 * The fixes of docs/reports/0013 (2026-11-27) did not change this output either, and were made without a bump on purpose: see
 * [TEXT_OUTLINE_DETECTOR_VERSION]. What they do is tested in TextOutlineWornHeadingsTest.
 */
class TextOutlineGoldenTest {
    private fun body(): String = "他走在回家的路上，想著今天發生的事情，心裡有些不安。".repeat(12)

    private fun book(vararg headings: String): String = headings.joinToString("\n\n") { "$it\n\n${body()}" }

    private val corpus: List<Pair<String, String>> = listOf(
        "web-novel-volumes" to book(
            "第一卷　起", "第一章　開端", "第二章　相遇", "第三章　離別",
            "第二卷　承", "第一章　歸來", "第二章　重逢", "第三章　抉擇",
        ),
        "specials" to book("楔子", "第一章　起", "第二章　承", "第三章　轉", "番外一", "番外篇 2", "尾聲", "後記"),
        "arabic-spaced" to book("第 1 章 開端", "第 2 章 相遇", "第3章　師兄，請留步", "第4章　歸來"),
        "japanese" to book("プロローグ", "第十二話　再會", "第十三話　旅立ち", "第十四話　海へ"),
        "korean-chapters" to book("제1장 시작", "제2장 만남", "제3장 이별"),
        "korean-episodes" to book("1화", "2화", "3화"),
        "english" to book("Prologue", "Chapter One", "CHAPTER 2: The Road", "Chapter 3: Hello, World", "Epilogue"),
        "english-parts" to book("Part I", "Chapter 1", "Chapter 2", "Part II", "Chapter 1"),
        "markdown" to book("# Book One", "## Chapter 1", "## Chapter 2") +
            "\n\n```\n# not a heading\n```\n\n## Chapter 3\n\n${body()}",
        "bare-numbers" to book("1", "2", "3", "4", "5", "6"),
        "prose-lines" to "第一章　開始\n\n${body()}\n\n第一回合他就輸了。\n\n${body()}\n\n" +
            "第二天他去了公司總部\n\n${body()}\n\n第三次見面時，她的臉紅了，像一篇\n\n${body()}",
        "leading-text" to "前情提要的一些文字。\n\n" + book("第一章　開始", "第二章　繼續"),
        "out-of-order" to book("第1章　a", "第2章　b", "第2章　c", "第5章　d", "第3章　e"),
        "inline-volumes" to book(
            "第一卷 起 第1章 甲", "第一卷 起 第2章 乙", "第二卷 承 第3章 丙", "第二卷 第4章 丁", "第5章 戊",
        ),
        "annotations-and-marks" to book(
            "第1章 甲（第二更，求月票）", "第2章 乙！", "第3章 丙？（第三更！）", "第4章 丁……", "第五章－－九章（縮改）",
            "第6章 己【求票，求推薦】",
        ),
        "short-fallback" to "只是一小段文字。\n\n沒有標題。",
        "size-fallback" to (1..40).joinToString("\n\n") { "沒有章節標題的一個段落".repeat(10) },
    )

    private fun serialize(outline: TextOutline): String = outline.entries.joinToString("\n") { entry ->
        val level = if (entry.level == TextOutlineLevel.VOLUME) "V" else "C"
        val source = when (entry.source) {
            TextOutlineEntrySource.HEADING -> "H"
            TextOutlineEntrySource.SIZE_FALLBACK -> "F"
            TextOutlineEntrySource.LEADING_TEXT -> "L"
        }
        val suspicions = entry.suspicions.map { it.name }.sorted().joinToString(",")
        val volume = entry.volumeTitle?.let { "[$it]" } ?: ""
        "${entry.startUtf16}-${entry.endUtf16}|$level|$source|$volume${entry.title}|$suspicions"
    }

    @Test
    fun detectorV1OutputIsFrozen() {
        assertEquals(1, TEXT_OUTLINE_DETECTOR_VERSION)
        val actual = corpus.joinToString("\n") { (name, text) ->
            "## $name v${detectTextOutline(text).detectorVersion}\n" + serialize(detectTextOutline(text))
        }
        assertEquals(EXPECTED.trim(), actual)
    }

    private companion object {
        const val EXPECTED: String = """
## web-novel-volumes v1
0-321|V|H|第一卷　起|
321-643|C|H|第一章　開端|
643-965|C|H|第二章　相遇|
965-1287|C|H|第三章　離別|
1287-1608|V|H|第二卷　承|
1608-1930|C|H|第一章　歸來|
1930-2252|C|H|第二章　重逢|
2252-2572|C|H|第三章　抉擇|
## specials v1
0-318|C|H|楔子|
318-639|C|H|第一章　起|
639-960|C|H|第二章　承|
960-1281|C|H|第三章　轉|
1281-1600|C|H|番外一|
1600-1921|C|H|番外篇 2|
1921-2239|C|H|尾聲|
2239-2555|C|H|後記|
## arabic-spaced v1
0-324|C|H|第 1 章 開端|
324-648|C|H|第 2 章 相遇|
648-974|C|H|第3章　師兄，請留步|
974-1294|C|H|第4章　歸來|
## japanese v1
0-321|C|H|プロローグ|
321-644|C|H|第十二話　再會|
644-968|C|H|第十三話　旅立ち|
968-1289|C|H|第十四話　海へ|
## korean-chapters v1
0-322|C|H|제1장 시작|
322-644|C|H|제2장 만남|
644-964|C|H|제3장 이별|
## korean-episodes v1
0-318|C|H|1화|
318-636|C|H|2화|
636-952|C|H|3화|
## english v1
0-324|C|H|Prologue|
324-651|C|H|Chapter One|
651-986|C|H|CHAPTER 2: The Road|
986-1325|C|H|Chapter 3: Hello, World|
1325-1647|C|H|Epilogue|
## english-parts v1
0-322|V|H|Part I|
322-647|C|H|Chapter 1|
647-972|C|H|Chapter 2|
972-1295|V|H|Part II|
1295-1618|C|H|Chapter 1|
## markdown v1
0-326|V|H|Book One|
326-654|C|H|Chapter 1|
654-1007|C|H|Chapter 2|
1007-1333|C|H|Chapter 3|
## bare-numbers v1
0-317|C|H|1|
317-634|C|H|2|
634-951|C|H|3|
951-1268|C|H|4|
1268-1585|C|H|5|
1585-1900|C|H|6|
## prose-lines v1
0-1303|C|H|第一章　開始|
## leading-text v1
0-12|C|L||
12-334|C|H|第一章　開始|
334-654|C|H|第二章　繼續|
## out-of-order v1
0-321|C|H|第1章　a|
321-642|C|H|第2章　b|
642-963|C|H|第2章　c|DUPLICATE_NUMBER,NUMBER_OUT_OF_ORDER
963-1284|C|H|第5章　d|
1284-1603|C|H|第3章　e|NUMBER_OUT_OF_ORDER
## inline-volumes v1
0-327|C|H|[第一卷 起]第1章 甲|
327-654|C|H|[第一卷 起]第2章 乙|
654-981|C|H|[第二卷 承]第3章 丙|
981-1306|C|H|[第二卷]第4章 丁|
1306-1625|C|H|第5章 戊|
## annotations-and-marks v1
0-330|C|H|第1章 甲（第二更，求月票）|
330-652|C|H|第2章 乙！|
652-980|C|H|第3章 丙？（第三更！）|
980-1303|C|H|第4章 丁……|
1303-1630|C|H|第五章－－九章（縮改）|
1630-1957|C|H|第6章 己【求票，求推薦】|
## short-fallback v1
0-15|C|F||
## size-fallback v1
0-4478|C|F||
"""
    }
}
