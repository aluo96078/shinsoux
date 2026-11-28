package dev.shinsou.kmp.content.acquisition

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class EpubPlainTextTest {
    private fun xhtml(body: String, head: String = "<title>t</title>") =
        """<?xml version="1.0" encoding="utf-8"?><html xmlns="http://www.w3.org/1999/xhtml"><head>$head</head><body>$body</body></html>"""

    private fun book(
        documents: List<String>,
        extra: List<Pair<EpubTextResource, String>> = emptyList(),
        rightToLeft: Boolean = false,
        fixedLayout: Boolean = false,
    ): EpubTextBook {
        val files = LinkedHashMap<String, ByteArray>()
        val resources = ArrayList<EpubTextResource>()
        val spine = ArrayList<String>()
        documents.forEachIndexed { index, body ->
            val href = "Text/d$index.xhtml"
            files[href] = body.encodeToByteArray()
            resources += EpubTextResource("d$index", href, "application/xhtml+xml")
            spine += href
        }
        resources += EpubTextResource("css", "Styles/s.css", "text/css")
        files["Styles/s.css"] = "p{margin:0}".encodeToByteArray()
        resources += EpubTextResource("ncx", "toc.ncx", "application/x-dtbncx+xml")
        resources += EpubTextResource("font", "Fonts/f.woff2", "font/woff2")
        extra.forEach { (resource, content) ->
            resources += resource
            files[resource.href] = content.encodeToByteArray()
        }
        return EpubTextBook(resources, spine, rightToLeft, fixedLayout) { files[it] }
    }

    private fun plain(book: EpubTextBook) = assertIs<EpubTextAnalysis.PlainText>(analyzeEpubAsPlainText(book))

    private fun rejection(book: EpubTextBook) = assertIs<EpubTextAnalysis.Rich>(analyzeEpubAsPlainText(book)).reason

    @Test
    fun paragraphsBecomeLinesHeadingsGetBlankLinesAndEntitiesAreDecoded() {
        val result = plain(
            book(
                listOf(
                    xhtml("<h1>第一章 開始</h1><p>　　他說：&ldquo;你好&rdquo;&nbsp;&amp; 再見。</p><p>second   line\n continues</p><br/><div>third<br/>fourth</div>"),
                    xhtml("<h2 class='x'>第二章</h2><ul><li>one</li><li>two</li></ul><blockquote><p>quoted</p></blockquote>"),
                ),
            ),
        )
        assertEquals(
            "第一章 開始\n\n　　他說：“你好” & 再見。\nsecond line continues\nthird\nfourth\n\n第二章\n\none\ntwo\nquoted\n",
            result.text,
        )
        // Each spine document has its range, the second starting where the first ends.
        assertEquals(listOf(0, 1), result.documents.map { it.spineIndex })
        assertEquals(result.documents[0].endUtf16, result.documents[1].startUtf16)
        assertEquals(result.text.length, result.documents[1].endUtf16)
        assertTrue(result.text.none { it == '\r' })
    }

    @Test
    fun headScriptStyleCommentsAndCdataAreHandled() {
        val result = plain(
            book(
                listOf(
                    xhtml(
                        "<script>var a = '<p>no</p>';</script><style>p{color:red}</style><!-- <p>hidden</p> --><p>kept &#x4E2D;&#25991;&unknown; <![CDATA[<raw>]]></p><a id=\"x\"/><p>after</p>",
                        head = "<title>Title Text</title><meta charset=\"utf-8\"/><script src=\"x.js\"/>",
                    ),
                ),
            ),
        )
        assertEquals("kept 中文&unknown; <raw>\nafter\n", result.text)
    }

    @Test
    fun sloppyHtmlWithoutClosingTagsStillReads() {
        val result = plain(book(listOf("<html><body><p>one<p>two<br>three<div>four</body></html>")))
        assertEquals("one\ntwo\nthree\nfour\n", result.text)
    }

    @Test
    fun preformattedTextKeepsItsLines() {
        val result = plain(book(listOf(xhtml("<pre>line one\n  line two\n\nline three</pre>"))))
        assertEquals("line one\nline two\nline three\n", result.text)
    }

    @Test
    fun richElementsInTheSpineAreRejected() {
        mapOf(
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
        ).forEach { (body, expected) ->
            // A second document keeps the offending one away from the cover-page exception.
            val picture = EpubTextResource("pic", "Images/a.png", "image/png") to "png"
            assertEquals(expected, rejection(book(listOf(xhtml("<p>cover text</p>"), xhtml(body)), extra = listOf(picture))), body)
        }
    }

    @Test
    fun anImageThatPointsNowhereShowsNothingAndDoesNotMakeTheBookRich() {
        // As calibre leaves the pictures of a web novel: a source that is text, a lone "?", a remote address.
        val result = plain(
            book(
                listOf(
                    xhtml("<p>one</p><img src=\"早上查了榜單，我們的排名升了好多\" alt=\"\" class=\"c\"/><p>two</p>"),
                    xhtml("<p>three</p><img src=\"?\" alt=\"\"/><img src=\"http://example.invalid/x.png\"/><img/>"),
                ),
            ),
        )
        assertEquals("one\ntwo\nthree\n", result.text)
    }

    @Test
    fun layoutAndStylesheetsDecideSpecialTypesetting() {
        assertEquals(EpubTextRejection.RIGHT_TO_LEFT, rejection(book(listOf(xhtml("<p>x</p>")), rightToLeft = true)))
        assertEquals(EpubTextRejection.FIXED_LAYOUT, rejection(book(listOf(xhtml("<p>x</p>")), fixedLayout = true)))
        val vertical = book(
            listOf(xhtml("<p>x</p>")),
            extra = listOf(EpubTextResource("v", "Styles/v.css", "text/css") to "body { -epub-writing-mode : vertical-rl; }"),
        )
        assertEquals(EpubTextRejection.VERTICAL_WRITING, rejection(vertical))
        val styleBlock = book(listOf(xhtml("<p>x</p>", head = "<style>html{writing-mode:tb-rl}</style>")))
        assertEquals(EpubTextRejection.VERTICAL_WRITING, rejection(styleBlock))
        // Horizontal writing and other CSS are fine.
        val horizontal = book(
            listOf(xhtml("<p>x</p>")),
            extra = listOf(EpubTextResource("h", "Styles/h.css", "text/css") to "body { writing-mode: horizontal-tb; }"),
        )
        plain(horizontal)
    }

    @Test
    fun manifestImagesAndMediaDecideUnlessTheyAreACover() {
        val image = EpubTextResource("pic", "Images/pic.png", "image/png")
        assertEquals(EpubTextRejection.MEDIA_RESOURCE, rejection(book(listOf(xhtml("<p>x</p>")), extra = listOf(image to "png"))))
        val audio = EpubTextResource("a", "Audio/a.mp3", "audio/mpeg")
        assertEquals(EpubTextRejection.MEDIA_RESOURCE, rejection(book(listOf(xhtml("<p>x</p>")), extra = listOf(audio to "mp3"))))
        val overlay = EpubTextResource("o", "o.smil", "application/smil+xml")
        assertEquals(EpubTextRejection.MEDIA_RESOURCE, rejection(book(listOf(xhtml("<p>x</p>")), extra = listOf(overlay to "<smil/>"))))
        // A cover named by the manifest or by its file name, in no spine document, is not kept but does not matter.
        val byProperty = EpubTextResource("i1", "Images/front.jpg", "image/jpeg", setOf("cover-image"))
        val byName = EpubTextResource("i2", "Images/Cover.jpg", "image/jpeg")
        plain(book(listOf(xhtml("<p>x</p>")), extra = listOf(byProperty to "j")))
        plain(book(listOf(xhtml("<p>x</p>")), extra = listOf(byName to "j")))
    }

    @Test
    fun aBareCoverPageAsTheFirstDocumentIsTolerated() {
        val cover = EpubTextResource("c", "Images/jacket.jpg", "image/jpeg")
        val coverPage = xhtml("<div><img src=\"../Images/jacket.jpg\" alt=\"\"/></div>")
        val result = plain(book(listOf(coverPage, xhtml("<h1>One</h1><p>text</p>")), extra = listOf(cover to "j")))
        assertEquals("One\n\ntext\n", result.text)
        // The cover page has an empty range.
        assertEquals(0, result.documents[0].startUtf16)
        assertEquals(0, result.documents[0].endUtf16)
        // Not as the second document, with text next to it, nor with a second picture.
        assertEquals(EpubTextRejection.IMAGE, rejection(book(listOf(xhtml("<p>a</p>"), coverPage), extra = listOf(cover to "j"))))
        assertEquals(
            EpubTextRejection.IMAGE,
            rejection(book(listOf(xhtml("<p>caption</p><img src=\"../Images/jacket.jpg\"/>"), xhtml("<p>x</p>")), extra = listOf(cover to "j"))),
        )
        assertEquals(
            EpubTextRejection.IMAGE,
            rejection(book(listOf(xhtml("<img src=\"../Images/jacket.jpg\"/><img src=\"../Images/jacket.jpg\"/>"), xhtml("<p>x</p>")), extra = listOf(cover to "j"))),
        )
    }

    @Test
    fun anEmptyOrUnreadableBookIsRejected() {
        assertEquals(EpubTextRejection.EMPTY, rejection(book(listOf(xhtml("<p>  </p>")))))
        val missing = EpubTextBook(
            resources = listOf(EpubTextResource("d", "d.xhtml", "application/xhtml+xml")),
            spineHrefs = listOf("d.xhtml"),
            rightToLeft = false,
            fixedLayout = false,
            read = { null },
        )
        assertEquals(EpubTextRejection.UNREADABLE_DOCUMENT, rejection(missing))
        val notMarkup = EpubTextBook(
            resources = listOf(EpubTextResource("d", "d.svg", "image/svg+xml")),
            spineHrefs = listOf("d.svg"),
            rightToLeft = false,
            fixedLayout = false,
            read = { "<svg/>".encodeToByteArray() },
        )
        assertEquals(EpubTextRejection.UNREADABLE_DOCUMENT, rejection(notMarkup))
    }

    @Test
    fun theTextIsDeterministicAndHasTheIdentityOfItsFile() {
        val documents = listOf(xhtml("<h1>A</h1><p>x</p>"), xhtml("<p>y</p>"))
        assertEquals(plain(book(documents)).text, plain(book(documents)).text)
        assertEquals("epub-text-v1:abc", epubTextBaseImportId("abc"))
    }

    @Test
    fun entityDecodingHandlesNumericNamedAndMalformedReferences() {
        assertEquals("a & b < c > d \" e ' f", decodeHtmlEntities("a &amp; b &lt; c &gt; d &quot; e &apos; f"))
        assertEquals("—…😀", decodeHtmlEntities("&mdash;&hellip;&#x1F600;"))
        assertEquals("&#0; &#xD800; &bogus; & &amp", decodeHtmlEntities("&#0; &#xD800; &bogus; & &amp"))
    }
}
