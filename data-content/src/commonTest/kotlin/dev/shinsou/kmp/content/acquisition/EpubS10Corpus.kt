package dev.shinsou.kmp.content.acquisition

/**
 * The books the plain-text reading of an EPUB (S10, docs/architecture/0009 section 3.10) is frozen on.
 * They are all plain text, so [analyzeEpubAsPlainText] reads each as text; the rich reading
 * (docs/architecture/0010) must project to exactly that text ([RichProjectionInvariantTest]).
 */
internal object EpubS10Corpus {
    private val prose = "他走在回家的路上，想著今天發生的事情，心裡有些不安。"

    val books: List<Pair<String, EpubTextBook>> = listOf(
        "paragraphs-headings-entities" to textBook(
            listOf(
                xhtmlDocument(
                    "<h1>第一章 開始</h1><p>　　他說：&ldquo;你好&rdquo;&nbsp;&amp; 再見。</p><p>second   line\n continues</p><br/><div>third<br/>fourth</div>",
                ),
                xhtmlDocument("<h2 class='x'>第二章</h2><ul><li>one</li><li>two</li></ul><blockquote><p>quoted</p></blockquote>"),
            ),
        ),
        "head-script-style-comment-cdata" to textBook(
            listOf(
                xhtmlDocument(
                    "<script>var a = '<p>no</p>';</script><style>p{color:red}</style><!-- <p>hidden</p> --><p>kept &#x4E2D;&#25991;&unknown; <![CDATA[<raw>]]></p><a id=\"x\"/><p>after</p>",
                    head = "<title>Title Text</title><meta charset=\"utf-8\"/><script src=\"x.js\"/>",
                ),
            ),
        ),
        "sloppy-html" to textBook(listOf("<html><body><p>one<p>two<br>three<div>four</body></html>")),
        "preformatted" to textBook(listOf(xhtmlDocument("<pre>line one\n  line two\n\nline three</pre><p>after pre</p>"))),
        "dangling-images" to textBook(
            listOf(
                xhtmlDocument("<p>one</p><img src=\"早上查了榜單，我們的排名升了好多\" alt=\"\" class=\"c\"/><p>two</p>"),
                xhtmlDocument("<p>three</p><img src=\"?\" alt=\"\"/><img src=\"http://example.invalid/x.png\"/><img/>"),
            ),
        ),
        "cover-page" to textBook(
            listOf(
                xhtmlDocument("<div><img src=\"../Images/jacket.jpg\" alt=\"\"/></div>"),
                xhtmlDocument("<h1>One</h1><p>text</p>"),
            ),
            extra = listOf(EpubTextResource("c", "Images/jacket.jpg", "image/jpeg") to "j"),
        ),
        "cover-in-manifest" to textBook(
            listOf(xhtmlDocument("<p>x</p>")),
            extra = listOf(EpubTextResource("i1", "Images/front.jpg", "image/jpeg", setOf("cover-image")) to "j"),
        ),
        "all-heading-levels" to textBook(
            listOf(
                xhtmlDocument("<h1>H1</h1><p>a</p><h2>H2</h2><h3>H3</h3><p>b</p>"),
                xhtmlDocument("<h4>H4</h4><h5>H5</h5><h6>H6</h6><p>c</p><p>d</p>"),
            ),
        ),
        "inline-formatting-is-text" to textBook(
            listOf(
                xhtmlDocument("<p>plain <b>bold</b> <i>italic</i> <em>em</em> <strong>strong</strong> <u>under</u> <s>strike</s> <span class=\"k\">span</span><sup>2</sup><sub>i</sub></p>"),
            ),
        ),
        "lists-quotes-definitions" to textBook(
            listOf(
                xhtmlDocument("<ul><li>alpha<ul><li>nested</li></ul></li><li>beta</li></ul><ol><li>one</li><li>two</li></ol><dl><dt>term</dt><dd>meaning</dd></dl><blockquote>q1<blockquote>q2</blockquote></blockquote>"),
            ),
        ),
        "whitespace-and-controls" to textBook(
            listOf(
                xhtmlDocument("<p>\t tab nbsp&#160;x &#9; end </p><p>\u0001control\u007F\u0085chars</p><p>　　full width indent</p><p>   </p><p>&#x20;</p>"),
                "<html><body><p>crlf\r\nline two</p><p>split\rhere</p></body></html>",
            ),
        ),
        "br-runs-and-empty-blocks" to textBook(
            listOf(xhtmlDocument("<p>a<br/><br/><br/>b</p><div></div><p></p><div><div><p>deep</p></div></div>")),
        ),
        "sectioning-and-figures" to textBook(
            listOf(
                xhtmlDocument("<section><header><h1>Title</h1></header><article><p>body</p><aside>aside</aside></article><figure><figcaption>caption</figcaption></figure><nav><a href=\"x\">link</a></nav><hr/><footer>end</footer></section>"),
            ),
        ),
        "odd-markup" to textBook(
            listOf(
                xhtmlDocument("<p>a < b and c &gt; d &amp;amp; e & f</p><p>x <3 y</p><p>unclosed <b>bold<p>next</p>"),
                "<html><body><p>doc two<![CDATA[ raw <b>x</b> ]]>tail</p><script>unterminated",
            ),
        ),
        "pseudo-tags-are-lost" to textBook(
            listOf(
                xhtmlDocument("<p>sing <New moon=\"\">along</New> now</p><p><Shine up_=\"\">the song</Shine></p><p>after</p>"),
            ),
        ),
        "mixed-languages" to textBook(
            listOf(
                xhtmlDocument("<h2>Chapter 1</h2><p>The quick brown fox.</p><p>日本語の文章です。「これは」引用。</p><p>한국어 문장입니다.</p>"),
            ),
        ),
        "long-chapters" to textBook(
            (1..3).map { n -> xhtmlDocument("<h1>第${n}章</h1>" + (1..6).joinToString("") { "<p>$prose</p>" }) },
        ),
        "vertical-writing-horizontal-tb" to textBook(
            listOf(xhtmlDocument("<p>x</p>")),
            extra = listOf(EpubTextResource("h", "Styles/h.css", "text/css") to "body { writing-mode: horizontal-tb; }"),
        ),
    )
}
