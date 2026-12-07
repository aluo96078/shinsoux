package dev.shinsou.kmp.content.acquisition

/**
 * Builders of synthetic EPUBs for the rich-text reading tests (docs/architecture/0010 stage R0):
 * images made by program (a header of the declared size and nothing else, so a "huge" picture costs
 * a few bytes), and one book for each kind of typesetting the reading is to handle. No real book is
 * used or copied.
 */
internal object RichEpubFixtures {
    // ---- Images: a valid header with the declared size, no pixel data ----

    fun png(width: Int, height: Int): ByteArray {
        val header = ByteArray(PNG_HEADER_LENGTH)
        writeInt(header, 0, width)
        writeInt(header, 4, height)
        header[8] = 8 // bit depth
        header[9] = 2 // truecolour
        return PNG_SIGNATURE + pngChunk("IHDR", header) + pngChunk("IEND", ByteArray(0))
    }

    fun jpeg(width: Int, height: Int): ByteArray {
        val frame = byteArrayOf(
            0xFF.toByte(), 0xC0.toByte(), 0, 17, 8,
            (height shr 8).toByte(), height.toByte(), (width shr 8).toByte(), width.toByte(),
            3, 1, 0x22, 0, 2, 0x11, 1, 3, 0x11, 1,
        )
        val app0 = byteArrayOf(0xFF.toByte(), 0xE0.toByte(), 0, 16, 'J'.code.toByte(), 'F'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), 0, 1, 1, 0, 0, 1, 0, 1, 0, 0)
        return byteArrayOf(0xFF.toByte(), 0xD8.toByte()) + app0 + frame + byteArrayOf(0xFF.toByte(), 0xD9.toByte())
    }

    fun gif(width: Int, height: Int): ByteArray = "GIF89a".encodeToByteArray() +
        byteArrayOf(width.toByte(), (width shr 8).toByte(), height.toByte(), (height shr 8).toByte(), 0, 0, 0) +
        byteArrayOf(0x3B)

    /** A WebP of the extended (VP8X) form: the canvas size is 24 bits each. */
    fun webp(width: Int, height: Int): ByteArray {
        val payload = ByteArray(VP8X_PAYLOAD_LENGTH)
        payload[4] = (width - 1).toByte()
        payload[5] = ((width - 1) shr 8).toByte()
        payload[6] = ((width - 1) shr 16).toByte()
        payload[7] = (height - 1).toByte()
        payload[8] = ((height - 1) shr 8).toByte()
        payload[9] = ((height - 1) shr 16).toByte()
        val chunk = "VP8X".encodeToByteArray() + littleEndian(payload.size) + payload
        return "RIFF".encodeToByteArray() + littleEndian(chunk.size + 4) + "WEBP".encodeToByteArray() + chunk
    }

    private fun littleEndian(value: Int): ByteArray =
        byteArrayOf(value.toByte(), (value shr 8).toByte(), (value shr 16).toByte(), (value shr 24).toByte())

    private fun pngChunk(type: String, data: ByteArray): ByteArray {
        val body = type.encodeToByteArray() + data
        val length = ByteArray(4).also { writeInt(it, 0, data.size) }
        val crc = ByteArray(4).also { writeInt(it, 0, crc32(body)) }
        return length + body + crc
    }

    private fun writeInt(into: ByteArray, at: Int, value: Int) {
        into[at] = (value shr 24).toByte()
        into[at + 1] = (value shr 16).toByte()
        into[at + 2] = (value shr 8).toByte()
        into[at + 3] = value.toByte()
    }

    private fun crc32(bytes: ByteArray): Int {
        var crc = -1
        for (byte in bytes) {
            crc = crc xor (byte.toInt() and 0xFF)
            repeat(8) { crc = if (crc and 1 != 0) (crc ushr 1) xor CRC_POLYNOMIAL else crc ushr 1 }
        }
        return crc.inv()
    }

    private val PNG_SIGNATURE = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
    private const val PNG_HEADER_LENGTH = 13
    private const val VP8X_PAYLOAD_LENGTH = 10
    private const val CRC_POLYNOMIAL = 0xEDB88320.toInt()

    // ---- Books ----

    private fun prose(index: Int) = "第${index + 1}章的內容。" + "他走在回家的路上，想著今天發生的事情。".repeat(4)

    /** Text with pictures: a cover, a full-page illustration, a block picture and an inline one. */
    fun illustratedBook(): SyntheticEpub = SyntheticEpub(
        documents = 3,
        imageEvery = 0,
        navLabels = emptyMap(),
        binaryFiles = linkedMapOf(
            "Images/cover.png" to png(1600, 2400),
            "Images/plate.jpg" to jpeg(1200, 1800),
            "Images/figure.png" to png(800, 600),
            "Images/gaiji.gif" to gif(32, 32),
        ),
        coverImage = "Images/cover.png",
        body = { index ->
            when (index) {
                0 -> "<div><img src=\"../Images/plate.jpg\" alt=\"plate\"/></div>"
                1 -> "<h1>Chapter</h1><p>${prose(1)}</p><p><img src=\"../Images/figure.png\" alt=\"figure\"/></p><p>text <img src=\"../Images/gaiji.gif\" alt=\"x\" style=\"height:1em\"/> more</p>"
                else -> "<p>${prose(2)}</p>"
            }
        },
    )

    /** A table with a header row, one with merged cells, and a second table nested in a cell. */
    fun tableBook(): SyntheticEpub = SyntheticEpub(
        documents = 1,
        imageEvery = 0,
        navLabels = emptyMap(),
        body = {
            "<p>before</p><table><caption>Scores</caption><thead><tr><th>Name</th><th>Score</th></tr></thead>" +
                "<tbody><tr><td>Ann</td><td>9</td></tr><tr><td>Bob</td><td>7</td></tr></tbody></table>" +
                "<table><tr><td colspan=\"2\">merged</td></tr><tr><td>a</td><td><table><tr><td>inner</td></tr></table></td></tr></table><p>after</p>"
        },
    )

    fun rubyBook(): SyntheticEpub = SyntheticEpub(
        documents = 1,
        imageEvery = 0,
        navLabels = emptyMap(),
        language = "ja",
        body = {
            "<p><ruby>漢字<rp>(</rp><rt>かんじ</rt><rp>)</rp></ruby>を読む。<ruby><rb>東</rb><rb>京</rb><rt>とう</rt><rt>きょう</rt></ruby></p>"
        },
    )

    fun listBook(): SyntheticEpub = SyntheticEpub(
        documents = 1,
        imageEvery = 0,
        navLabels = emptyMap(),
        body = {
            "<ul><li>one</li><li>two<ul><li>nested</li></ul></li></ul><ol><li>first</li><li>second</li></ol>" +
                "<blockquote><p>quoted</p></blockquote><hr/><pre>code  line\n  second</pre>"
        },
    )

    /** A note reference, its footnote in the same document and one in another document. */
    fun footnoteBook(): SyntheticEpub = SyntheticEpub(
        documents = 2,
        imageEvery = 0,
        navLabels = emptyMap(),
        htmlAttributes = " xmlns:epub=\"http://www.idpf.org/2007/ops\"",
        body = { index ->
            if (index == 0) {
                "<p>Claim<a epub:type=\"noteref\" href=\"#n1\">1</a> and another<a epub:type=\"noteref\" href=\"ch0001.xhtml#n2\">2</a>.</p>" +
                    "<aside epub:type=\"footnote\" id=\"n1\"><p>First note.</p></aside><p id=\"end\">tail <a href=\"ch0001.xhtml\">next</a> <a href=\"http://example.com/\">web</a></p>"
            } else {
                "<aside epub:type=\"footnote\" id=\"n2\"><p>Second note.</p></aside><p>second doc</p>"
            }
        },
    )

    /** Styles from a stylesheet (two levels of selectors and an import) and from style attributes. */
    fun styledBook(): SyntheticEpub = SyntheticEpub(
        documents = 1,
        imageEvery = 0,
        navLabels = emptyMap(),
        css = ".c{text-align:center;font-weight:bold}.ind{text-indent:2em;margin-top:1em}div p.deep{font-style:italic}#u{text-decoration:underline}.big{font-size:150%}p.pb{page-break-before:always}",
        body = {
            "<p class=\"c\">centered</p><p class=\"ind\">indented</p><div><p class=\"deep\">deep</p></div>" +
                "<p id=\"u\">under</p><p class=\"big\">big</p><p class=\"pb\">page</p><p style=\"text-align:right\">right</p>"
        },
    )

    /** A vertical book in the form [variant] names: `html`, `body`, `prefixed`, `ppd` (rtl and the language), `ppd-arabic`, `mixed`, `horizontal-island`. */
    fun verticalBook(variant: String): SyntheticEpub = when (variant) {
        "html" -> vertical(css = "html{writing-mode:vertical-rl}")
        "body" -> vertical(css = "body{writing-mode:tb-rl}")
        "prefixed" -> vertical(css = "html{-epub-writing-mode:vertical-rl;-webkit-writing-mode:vertical-rl}")
        "ppd" -> vertical(css = "", pageProgression = "rtl", language = "ja")
        "ppd-arabic" -> vertical(css = "", pageProgression = "rtl", language = "ar")
        "ppd-horizontal" -> vertical(css = "html{writing-mode:horizontal-tb}", pageProgression = "rtl", language = "ja")
        "lr" -> vertical(css = "html{writing-mode:vertical-lr}")
        "island" -> vertical(
            css = "html{writing-mode:vertical-rl}.h{writing-mode:horizontal-tb}.tcy{text-combine-upright:all}.em{text-emphasis-style:filled sesame}",
            body = "<p>第<span class=\"tcy\">12</span>話　<span class=\"em\">強調</span>する</p><p class=\"h\">Copyright 2026</p>",
        )
        "mixed" -> SyntheticEpub(
            documents = 3,
            imageEvery = 0,
            navLabels = emptyMap(),
            language = "ja",
            css = ".v{writing-mode:vertical-rl}",
            htmlAttributes = "",
            bodyAttributes = "",
            body = { index -> if (index == 1) "<div class=\"v\"><p>${"縦書き".repeat(30)}</p></div>" else "<p>${"横".repeat(10)}</p>" },
        )
        else -> error("Unknown vertical variant $variant")
    }

    private fun vertical(
        css: String,
        pageProgression: String? = null,
        language: String = "ja",
        body: String = "<p>縦書きの文章です。</p>",
    ) = SyntheticEpub(
        documents = 2,
        imageEvery = 0,
        navLabels = emptyMap(),
        language = language,
        pageProgression = pageProgression,
        css = css,
        body = { body },
    )

    fun fixedLayoutBook(): SyntheticEpub = SyntheticEpub(
        documents = 3,
        imageEvery = 0,
        navLabels = emptyMap(),
        extraMetadata = "<meta property=\"rendition:layout\">pre-paginated</meta>",
        body = { "<p>page</p>" },
    )

    /** A comic: every document is one picture, almost no text. */
    fun mangaBook(pages: Int = 10): SyntheticEpub = SyntheticEpub(
        documents = pages,
        imageEvery = 0,
        navLabels = emptyMap(),
        binaryFiles = (0 until pages).associate { "Images/p$it.jpg" to jpeg(1200, 1700) },
        body = { index -> "<div><img src=\"../Images/p$index.jpg\" alt=\"\"/></div>" },
    )

    /**
     * A novel of [chapters] chapters, a document each, that the outline detector cuts at its headings: a cover, an illustration in
     * the second chapter shared by name with a note, bold text, and a link from the last chapter back to the first.
     */
    fun novelBook(chapters: Int = 4): SyntheticEpub = SyntheticEpub(
        documents = chapters,
        imageEvery = 0,
        navLabels = emptyMap(),
        binaryFiles = linkedMapOf(
            "Images/cover.png" to png(1000, 1500),
            "Images/plate.png" to png(900, 600),
        ),
        coverImage = "Images/cover.png",
        body = { index ->
            val prose = (1..8).joinToString("") { "<p>${prose(index)} <b>第${index + 1}-$it</b></p>" }
            val extra = when (index) {
                0 -> "<p id=\"start\">開始</p>"
                1 -> "<p><img src=\"../Images/plate.png\" alt=\"plate\"/></p>"
                chapters - 1 -> "<p><a href=\"ch0000.xhtml#start\">回到開頭</a></p>"
                else -> ""
            }
            "<h1>第${index + 1}章 標題${index + 1}</h1>$prose$extra"
        },
    )

    /** A book with the song titles a converter turned into elements, among ordinary text. */
    fun pseudoTagBook(): SyntheticEpub = SyntheticEpub(
        documents = 1,
        imageEvery = 0,
        navLabels = emptyMap(),
        body = {
            "<p>She hummed <New moon=\"\">softly</New> all day.</p><p><Shine up_=\"\">Tonight</Shine></p>" +
                "<p>real <custom data-x=\"1\">element</custom> and <My2 a=\"\" b=\"\">pair</My2></p>"
        },
    )
}
