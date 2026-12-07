package dev.shinsou.kmp.content.acquisition

/** A spine document of a test book: an XHTML page around [body]. */
internal fun xhtmlDocument(body: String, head: String = "<title>t</title>"): String =
    """<?xml version="1.0" encoding="utf-8"?><html xmlns="http://www.w3.org/1999/xhtml"><head>$head</head><body>$body</body></html>"""

/**
 * A book of [EpubTextBook] shape made of [documents] (the raw bytes of each spine document), with a
 * stylesheet, a navigation file and a font in its manifest and [extra] resources (resource to content).
 * The stylesheet `Styles/s.css` holds [css]; it is not linked from the documents unless they link it.
 */
internal fun textBook(
    documents: List<String>,
    extra: List<Pair<EpubTextResource, String>> = emptyList(),
    rightToLeft: Boolean = false,
    fixedLayout: Boolean = false,
    css: String = "p{margin:0}",
    binaries: List<Pair<EpubTextResource, ByteArray>> = emptyList(),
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
    files["Styles/s.css"] = css.encodeToByteArray()
    resources += EpubTextResource("ncx", "toc.ncx", "application/x-dtbncx+xml")
    resources += EpubTextResource("font", "Fonts/f.woff2", "font/woff2")
    extra.forEach { (resource, content) ->
        resources += resource
        files[resource.href] = content.encodeToByteArray()
    }
    binaries.forEach { (resource, bytes) ->
        resources += resource
        files[resource.href] = bytes
    }
    return EpubTextBook(resources, spine, rightToLeft, fixedLayout) { files[it] }
}

/** The one text a plain-text [book] reads as; fails the test when it is not plain text. */
internal fun plainTextOf(book: EpubTextBook): EpubTextAnalysis.PlainText =
    analyzeEpubAsPlainText(book) as? EpubTextAnalysis.PlainText
        ?: error("The book is not plain text")
