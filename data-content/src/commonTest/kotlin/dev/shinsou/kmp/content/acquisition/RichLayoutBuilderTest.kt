package dev.shinsou.kmp.content.acquisition

import dev.shinsou.kmp.domain.content.RichAlign
import dev.shinsou.kmp.domain.content.RichBlockKind
import dev.shinsou.kmp.domain.content.RichEmphasisStyle
import dev.shinsou.kmp.domain.content.RichMarkKind
import dev.shinsou.kmp.domain.content.RichSpanKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What the rich reading makes of each element and style (docs/architecture/0010 section 3.2, stage R1). */
class RichLayoutBuilderTest {
    @Test
    fun paragraphsAndHeadingsAreBlocksWithTheirKinds() {
        val book = richOf("<h1>Title</h1><p>one</p><h3>Sub</h3><p>two</p><div>loose</div>")
        assertEquals("Title\n\none\n\nSub\n\ntwo\nloose\n", book.text)
        assertEquals(
            listOf(RichBlockKind.HEADING to 1, RichBlockKind.PARAGRAPH to 0, RichBlockKind.HEADING to 3, RichBlockKind.PARAGRAPH to 0, RichBlockKind.PARAGRAPH to 0),
            book.layout.blocks.map { it.kind to it.level },
        )
        assertEquals(listOf("Title", "one", "Sub", "two", "loose"), book.layout.blocks.map(book::textOf))
    }

    @Test
    fun theStylesheetSetsAlignmentIndentSpacingScaleAndWeightOfABlock() {
        val book = richOf(
            "<p class=\"c\">centred</p><p class=\"i\">indented</p><p class=\"big\">big</p><p class=\"small\">small</p><p class=\"b\">bold</p><p class=\"it\">italic</p>",
            css = ".c{text-align:center}.i{text-indent:2em;margin-top:1em;margin-bottom:0.5em}.big{font-size:150%}.small{font-size:smaller}" +
                ".b{font-weight:700}.it{font-style:italic}",
        )
        val blocks = book.layout.blocks
        assertEquals(RichAlign.CENTER, blocks[0].align)
        assertEquals(4, blocks[1].indentSteps)
        assertEquals(2, blocks[1].spaceBeforeSteps)
        assertEquals(1, blocks[1].spaceAfterSteps)
        assertEquals(30, blocks[2].fontScaleSteps)
        assertEquals(17, blocks[3].fontScaleSteps)
        assertTrue(blocks[4].bold)
        assertTrue(blocks[5].italic)
        assertEquals(RichAlign.START, blocks[1].align)
    }

    @Test
    fun theCascadeOrdersByImportanceSpecificityAndPosition() {
        val book = richOf(
            "<div class=\"x\"><p id=\"a\" class=\"k\">1</p><p class=\"k\">2</p><p class=\"k\" style=\"text-align:end\">3</p><p>4</p></div>",
            css = "p{text-align:left}.k{text-align:center}#a{text-align:right}div p.k{text-align:justify}.x > p{text-align:center !important}",
        )
        // The important child rule wins over everything but an inline style; an id is stronger than classes.
        assertEquals(
            listOf(RichAlign.CENTER, RichAlign.CENTER, RichAlign.CENTER, RichAlign.CENTER),
            book.layout.blocks.map { it.align },
        )
        val plain = richOf(
            "<div class=\"x\"><p id=\"a\" class=\"k\">1</p><p class=\"k\">2</p><p class=\"k\" style=\"text-align:end\">3</p><p>4</p></div>",
            css = "p{text-align:left}.k{text-align:center}#a{text-align:right}div p.k{text-align:justify}",
        )
        assertEquals(
            listOf(RichAlign.END, RichAlign.JUSTIFY, RichAlign.END, RichAlign.START),
            plain.layout.blocks.map { it.align },
        )
        // `#a` (id) is stronger than `div p.k` (one type, one class, one type) in the first block only when the id rule wins.
        val sameSpecificity = richOf("<p class=\"a b\">x</p>", css = ".a{text-align:right}.b{text-align:center}")
        assertEquals(RichAlign.CENTER, sameSpecificity.layout.blocks.single().align)
    }

    @Test
    fun anImportedStylesheetIsReadBeforeTheOneThatImportsIt() {
        val book = extractedBook(
            listOf(xhtmlDocument("<p>a</p>", "<link rel=\"stylesheet\" href=\"../Styles/s.css\"/>")),
            css = "@import url(\"base.css\");p{text-align:center}",
            extra = listOf(EpubTextResource("b", "Styles/base.css", "text/css") to "p{text-align:right;font-weight:bold}"),
        )
        val block = book.layout.blocks.single()
        assertEquals(RichAlign.CENTER, block.align)
        assertTrue(block.bold)
    }

    @Test
    fun aRuleThatCannotBeReadIsDroppedAndTheOthersStay() {
        val book = richOf(
            "<p class=\"a\">x</p><p class=\"c\">y</p>",
            css = ".a[data-x=1]{text-align:right}.c:first-child{text-align:right}p{text-align:center}@media print{p{text-align:right}}@font-face{font-family:F}.zz{",
        )
        assertEquals(listOf(RichAlign.CENTER, RichAlign.CENTER), book.layout.blocks.map { it.align })
    }

    @Test
    fun inlineElementsAreSpansOverTheirText() {
        val book = richOf(
            "<p>plain <b>bold</b> <i>italic</i> <u>under</u> <s>strike</s> x<sup>2</sup> y<sub>i</sub> <code>mono</code> <small>tiny</small> <span class=\"w\">wide</span></p>",
            css = ".w{font-weight:bold;font-style:italic}",
        )
        assertEquals(listOf("bold", "wide"), book.spanTexts(RichSpanKind.STRONG))
        assertEquals(listOf("italic", "wide"), book.spanTexts(RichSpanKind.EMPHASIS))
        assertEquals(listOf("under"), book.spanTexts(RichSpanKind.UNDERLINE))
        assertEquals(listOf("strike"), book.spanTexts(RichSpanKind.STRIKE))
        assertEquals(listOf("2"), book.spanTexts(RichSpanKind.SUPERSCRIPT))
        assertEquals(listOf("i"), book.spanTexts(RichSpanKind.SUBSCRIPT))
        assertEquals(listOf("mono"), book.spanTexts(RichSpanKind.CODE))
        assertEquals(listOf("tiny"), book.spanTexts(RichSpanKind.SMALL))
        assertEquals(17, book.spansOf(RichSpanKind.SMALL).single().scaleSteps)
        // Outer spans come before the ones inside them.
        val nested = richOf("<p><b>one <i>two</i> three</b></p>")
        assertEquals(listOf(RichSpanKind.STRONG, RichSpanKind.EMPHASIS), nested.layout.spans.map { it.kind })
    }

    @Test
    fun aBoldBlockHasNoSpanForItsBoldChildAndASpanNeverLeavesItsLine() {
        val bold = richOf("<p class=\"b\">all <b>bold</b></p>", css = ".b{font-weight:bold}")
        assertTrue(bold.layout.blocks.single().bold)
        assertTrue(bold.spansOf(RichSpanKind.STRONG).isEmpty())
        // A span over a line break is one span on each line.
        val broken = richOf("<p><i>first<br/>second</i> third</p>")
        assertEquals("first\nsecond third\n", broken.text)
        assertEquals(listOf("first", "second"), broken.spanTexts(RichSpanKind.EMPHASIS))
        // A span over two paragraphs is one span in each of them.
        val across = richOf("<span class=\"u\"><p>one</p><p>two</p></span>", css = ".u{text-decoration:underline}")
        assertEquals(listOf("one", "two"), across.spanTexts(RichSpanKind.UNDERLINE))
    }

    @Test
    fun listsNumberTheirItemsAndKeepTheirDepth() {
        val book = richOf(
            "<ul><li>a</li><li>b<ul><li>c</li></ul></li></ul><ol start=\"3\"><li>d</li><li value=\"9\">e</li><li>f</li></ol>",
        )
        val items = book.layout.blocks.filter { it.kind == RichBlockKind.LIST_ITEM }
        assertEquals(listOf("a", "b", "c", "d", "e", "f"), items.map(book::textOf))
        assertEquals(listOf(1, 1, 2, 1, 1, 1), items.map { it.level })
        assertEquals(listOf(false, false, false, true, true, true), items.map { it.ordered })
        assertEquals(listOf(3, 9, 10), items.filter { it.ordered }.map { it.number })
    }

    @Test
    fun quotesPreAndRulesAndPageBreaks() {
        val book = richOf(
            "<blockquote><p>q1</p><blockquote><p>q2</p></blockquote></blockquote><pre>l1\n  l2</pre><hr/><p style=\"page-break-before:always\">after</p>",
        )
        assertEquals(listOf("q1", "q2", "l1", "l2", "after"), book.layout.blocks.map(book::textOf))
        assertEquals(
            listOf(RichBlockKind.QUOTE to 1, RichBlockKind.QUOTE to 2, RichBlockKind.PRE to 0, RichBlockKind.PRE to 0, RichBlockKind.PARAGRAPH to 0),
            book.layout.blocks.map { it.kind to it.level },
        )
        assertEquals(listOf(RichMarkKind.RULE, RichMarkKind.PAGE_BREAK), book.layout.marks.map { it.kind })
        // Both marks are before "after", the start of its line.
        assertEquals(book.text.indexOf("after"), book.layout.marks.last().offset)
    }

    @Test
    fun rubyKeepsOnlyTheBaseInTheTextAndTheReadingInTheSpan() {
        val book = richOf(
            "<p><ruby>漢字<rp>(</rp><rt>かんじ</rt><rp>)</rp></ruby>を<ruby><rb>東</rb><rb>京</rb><rt>とう</rt><rt>きょう</rt></ruby>と<ruby>空<rt>そら</rt>港<rt>こう</rt></ruby></p>",
            language = "ja",
        )
        assertEquals("漢字を東京と空港\n", book.text)
        val ruby = book.spansOf(RichSpanKind.RUBY)
        assertEquals(listOf("漢字", "東", "京", "空", "港"), ruby.map { book.text.substring(it.start, it.end) })
        assertEquals(listOf("かんじ", "とう", "きょう", "そら", "こう"), ruby.map { it.text })
    }

    @Test
    fun verticalMarkupIsNotedAsSpans() {
        val book = richOf(
            "<p>第<span class=\"t\">12</span>話　<span class=\"e\">強調</span><span class=\"o\">開</span><span class=\"tcy\">34</span></p>",
            css = ".t{text-combine-upright:all}.e{-epub-text-emphasis-style:filled sesame}.o{text-emphasis:open circle}",
        )
        assertEquals(listOf("12", "34"), book.spanTexts(RichSpanKind.TCY))
        val marks = book.spansOf(RichSpanKind.EMPHASIS_MARK)
        assertEquals(listOf("強調", "開"), marks.map { book.text.substring(it.start, it.end) })
        assertEquals(listOf(RichEmphasisStyle.SESAME, RichEmphasisStyle.CIRCLE), marks.map { it.emphasis })
        assertEquals(listOf(true, false), marks.map { it.filled })
        val prefixed = richOf(
            "<p><span class=\"a\">a</span><span class=\"b\">b</span></p>",
            css = ".a{-webkit-text-combine:horizontal}.b{-epub-text-combine:horizontal}",
        )
        assertEquals(listOf("a", "b"), prefixed.spanTexts(RichSpanKind.TCY))
    }

    @Test
    fun strayTagsAreRestoredAsTextAndRealUnknownElementsAreNot() {
        val book = richOf(
            "<p>She hummed <New moon=\"\">softly</New> all day.</p><p><Shine up_=\"\">Tonight</Shine></p><p>real <custom data-x=\"1\">element</custom> end</p>",
        )
        assertEquals("She hummed <New moon>softly all day.\n<Shine up_>Tonight\nreal element end\n", book.text)
        assertEquals(2, book.restoredTags)
        // The restored text is not counted as text of the plain-text reading.
        assertEquals("She hummed softly all day.\nTonight\nreal element end\n", book.projectedText)
    }

    @Test
    fun thePictureOfALineAloneIsABlockAndOneInATextLineIsInline() {
        val png = RichEpubFixtures.png(800, 600)
        val book = richOf(
            "<p>text</p><p><img src=\"../Images/a.png\" alt=\"A figure\"/></p><p>in <img src=\"../Images/a.png\"/> line</p>" +
                "<p>glyph <img src=\"../Images/a.png\" style=\"height:1em\"/></p><p><img src=\"../Images/gone.png\"/></p>",
            binaries = listOf(EpubTextResource("a", "Images/a.png", "image/png") to png),
        )
        assertEquals("text\n￼\nin ￼ line\nglyph ￼\n", book.text)
        assertEquals(1, book.images.size)
        assertEquals(listOf("Images/a.png", "image/png"), listOf(book.images[0].href, book.images[0].mediaType))
        assertEquals(listOf(0, 0, 0), book.layout.objects.map { it.imageIndex })
        assertEquals(RichBlockKind.OBJECT, book.layout.blocks[1].kind)
        assertEquals("A figure", book.layout.objects[0].alt)
        assertNull(book.layout.objects[1].alt)
    }
}
