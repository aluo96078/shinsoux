package dev.shinsou.kmp.content.acquisition

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * The plain-text reading of an EPUB is frozen (docs/architecture/0010 section 3.3, stage R0): the text
 * of a book is the identity of its `epub-text-v1` split plan, so what [analyzeEpubAsPlainText] reads
 * from a given book must not change however the scanner behind it is restructured. A change to a golden
 * value here is a change of that identity and needs a new import-id prefix, not an edit of the golden.
 */
class EpubPlainTextGoldenTest {
    private class Golden(val text: String, val documents: List<IntRange>)

    private val prose = "他走在回家的路上，想著今天發生的事情，心裡有些不安。"

    private val goldens: Map<String, Golden> = mapOf(
        "paragraphs-headings-entities" to Golden("第一章 開始\n\n　　他說：“你好” & 再見。\nsecond line continues\nthird\nfourth\n\n第二章\n\none\ntwo\nquoted\n", listOf(0..59, 59..80)),
        "head-script-style-comment-cdata" to Golden("kept 中文&unknown; <raw>\nafter\n", listOf(0..29)),
        "sloppy-html" to Golden("one\ntwo\nthree\nfour\n", listOf(0..19)),
        "preformatted" to Golden("line one\nline two\nline three\nafter pre\n", listOf(0..39)),
        "dangling-images" to Golden("one\ntwo\nthree\n", listOf(0..8, 8..14)),
        "cover-page" to Golden("One\n\ntext\n", listOf(0..0, 0..10)),
        "cover-in-manifest" to Golden("x\n", listOf(0..2)),
        "all-heading-levels" to Golden("H1\n\na\n\nH2\n\nH3\n\nb\n\nH4\n\nH5\n\nH6\n\nc\nd\n", listOf(0..17, 17..34)),
        "inline-formatting-is-text" to Golden("plain bold italic em strong under strike span2i\n", listOf(0..48)),
        "lists-quotes-definitions" to Golden("alpha\nnested\nbeta\none\ntwo\nterm\nmeaning\nq1\nq2\n", listOf(0..45)),
        "whitespace-and-controls" to Golden("tab nbsp x end\ncontrolchars\n　　full width indent\ncrlf line two\nsplit here\n", listOf(0..48, 48..73)),
        "br-runs-and-empty-blocks" to Golden("a\nb\ndeep\n", listOf(0..9)),
        "sectioning-and-figures" to Golden("Title\n\nbody\naside\ncaption\nlink\nend\n", listOf(0..35)),
        "odd-markup" to Golden("a < b and c > d &amp; e & f\nx <3 y\nunclosed bold\nnext\ndoc two raw <b>x</b> tail\n", listOf(0..54, 54..80)),
        // The song titles of a converted web novel: `<New moon="">` is read as an element, so its words are lost.
        "pseudo-tags-are-lost" to Golden("sing along now\nthe song\nafter\n", listOf(0..30)),
        "mixed-languages" to Golden("Chapter 1\n\nThe quick brown fox.\n日本語の文章です。「これは」引用。\n한국어 문장입니다.\n", listOf(0..61)),
        "long-chapters" to Golden(
            (1..3).joinToString("\n") { n -> "第${n}章\n\n" + (1..6).joinToString("") { "$prose\n" } },
            listOf(0..167, 167..335, 335..503),
        ),
        "vertical-writing-horizontal-tb" to Golden("x\n", listOf(0..2)),
    )

    @Test
    fun everyCorpusBookHasItsGolden() {
        assertEquals(EpubS10Corpus.books.map { it.first }, goldens.keys.toList())
    }

    @Test
    fun theTextAndTheDocumentRangesOfEveryBookAreFrozen() {
        EpubS10Corpus.books.forEach { (name, book) ->
            val golden = goldens.getValue(name)
            val result = assertIs<EpubTextAnalysis.PlainText>(analyzeEpubAsPlainText(book), name)
            assertEquals(golden.text, result.text, name)
            assertEquals(golden.documents, result.documents.map { it.startUtf16..it.endUtf16 }, name)
        }
    }

    @Test
    fun theVerdictsOnRichBooksAreFrozen() {
        val picture = EpubTextResource("pic", "Images/a.png", "image/png") to "png"
        val bodies = linkedMapOf(
            "<p>x</p><p><img src=\"../Images/a.png\"/></p>" to EpubTextRejection.IMAGE,
            "<p>x</p><p><img src=\"data:image/png;base64,AAAA\"/></p>" to EpubTextRejection.IMAGE,
            "<p>x</p><svg xmlns=\"http://www.w3.org/2000/svg\"><image xlink:href=\"../Images/a.png\"/></svg>" to EpubTextRejection.IMAGE,
            "<p>x</p><svg xmlns=\"http://www.w3.org/2000/svg\"><circle/></svg>" to EpubTextRejection.IMAGE,
            "<p>x</p><video src=\"v.mp4\"></video>" to EpubTextRejection.MEDIA,
            "<p>x</p><audio src=\"v.mp3\"></audio>" to EpubTextRejection.MEDIA,
            "<p>x</p><object data=\"o\"></object>" to EpubTextRejection.EMBEDDED_OBJECT,
            "<p>x</p><iframe src=\"o\"></iframe>" to EpubTextRejection.EMBEDDED_OBJECT,
            "<p>x</p><canvas></canvas>" to EpubTextRejection.EMBEDDED_OBJECT,
            "<p>x</p><math><mi>x</mi></math>" to EpubTextRejection.MATH,
            "<p>x</p><table><tr><td>a</td></tr></table>" to EpubTextRejection.TABLE,
            "<p><ruby>漢<rt>han</rt></ruby></p>" to EpubTextRejection.RUBY,
            "<p style=\"writing-mode: vertical-rl\">x</p>" to EpubTextRejection.VERTICAL_WRITING,
        )
        bodies.forEach { (body, expected) ->
            val book = textBook(listOf(xhtmlDocument("<p>cover text</p>"), xhtmlDocument(body)), extra = listOf(picture))
            assertEquals(expected, assertIs<EpubTextAnalysis.Rich>(analyzeEpubAsPlainText(book), body).reason, body)
        }
        assertEquals(EpubTextRejection.RIGHT_TO_LEFT, rejectionOf(textBook(listOf(xhtmlDocument("<p>x</p>")), rightToLeft = true)))
        assertEquals(EpubTextRejection.FIXED_LAYOUT, rejectionOf(textBook(listOf(xhtmlDocument("<p>x</p>")), fixedLayout = true)))
        val vertical = textBook(
            listOf(xhtmlDocument("<p>x</p>")),
            extra = listOf(EpubTextResource("v", "Styles/v.css", "text/css") to "body { -epub-writing-mode : vertical-rl; }"),
        )
        assertEquals(EpubTextRejection.VERTICAL_WRITING, rejectionOf(vertical))
        assertEquals(EpubTextRejection.EMPTY, rejectionOf(textBook(listOf(xhtmlDocument("<p>  </p>")))))
    }

    private fun rejectionOf(book: EpubTextBook): EpubTextRejection =
        assertIs<EpubTextAnalysis.Rich>(analyzeEpubAsPlainText(book)).reason
}
