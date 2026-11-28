package dev.shinsou.kmp.reader

import dev.shinsou.kmp.domain.content.BlobRef
import dev.shinsou.kmp.domain.content.ContentRepresentation
import dev.shinsou.kmp.domain.content.EpubPackage
import dev.shinsou.kmp.domain.content.EpubResource
import dev.shinsou.kmp.domain.content.EpubSpineDocument
import dev.shinsou.kmp.domain.content.EpubSpineNavigation
import dev.shinsou.kmp.domain.content.ResourceRef
import dev.shinsou.kmp.domain.model.PublicationKey
import dev.shinsou.kmp.domain.model.ReadingScope
import dev.shinsou.kmp.domain.model.UnitKey
import dev.shinsou.kmp.local.SyntheticEpub
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * docs/reports/0012, second round, item 1: the semantic extraction that reads a document as a stream ([EpubSemanticStreamExtraction]) makes
 * of every document what the extraction that built a tree of it ([ReferenceEpubSemanticExtractor], the old one, kept as the oracle) made: the same
 * [EpubSemanticDocument] (text, every block with its id, range and CFI), or both refuse it. The documents are the books of the other
 * tests (including the vertical ones), hand-made edge cases and thousands of random ones, in every encoding the decoder takes and cut into
 * slices of every size (so that a slice ends inside a tag, an entity, a character or a comment).
 */
class EpubSemanticStreamEquivalenceTest {
    private fun emptyBlob(mediaType: String): BlobRef = BlobRef(
        blobId = "66666666-6666-4666-8666-666666666666",
        schemaVersion = BlobRef.CURRENT_SCHEMA_VERSION,
        digestAlgorithm = BlobRef.SHA_256,
        plaintextDigest = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
        byteSize = 0,
        mediaType = mediaType,
    )

    /** A spine of six documents, so that the CFI step of a document (its index) is tried too. */
    private val navigation: EpubSpineNavigation = run {
        val publication = PublicationKey("11111111-1111-4111-8111-111111111111")
        val unit = UnitKey(publication, "22222222-2222-4222-8222-222222222222")
        val scope = ReadingScope(
            schemaVersion = ReadingScope.CURRENT_SCHEMA_VERSION,
            publicationId = publication,
            acquisitionId = "33333333-3333-4333-8333-333333333333",
            unitId = unit,
            contentRevision = 1,
        )
        val packageResource = EpubResource("package", "OPS/package.opf", ResourceRef("package", emptyBlob("application/oebps-package+xml")))
        val chapters = (0 until 6).map { EpubResource("chapter$it", "OPS/chapter$it.xhtml", ResourceRef("chapter$it", emptyBlob("application/xhtml+xml"))) }
        EpubSpineNavigation(
            scope,
            ContentRepresentation.EpubSpine(
                representationId = "44444444-4444-4444-8444-444444444444",
                packageGraph = EpubPackage(
                    archive = emptyBlob("application/epub+zip"),
                    packageDocumentId = packageResource.id,
                    resources = listOf(packageResource) + chapters,
                ),
                documents = chapters.map { EpubSpineDocument("spine-${it.id}", it.href, it.id) },
            ),
        )
    }

    private sealed interface Outcome {
        class Read(val document: EpubSemanticDocument) : Outcome

        class Refused(val message: String?) : Outcome
    }

    private fun oracle(bytes: ByteArray, index: Int): Outcome = try {
        Outcome.Read(ReferenceEpubSemanticExtractor.extract(navigation, index, bytes))
    } catch (refused: IllegalArgumentException) {
        Outcome.Refused(refused.message)
    }

    private fun streamed(bytes: ByteArray, index: Int, slice: Int): Outcome = try {
        val extraction = EpubSemanticStreamExtraction(navigation, index, bytes.size, {})
        var offset = 0
        while (offset < bytes.size) {
            val count = minOf(slice, bytes.size - offset)
            extraction.feed(bytes, offset, count)
            offset += count
        }
        Outcome.Read(extraction.finish())
    } catch (refused: IllegalArgumentException) {
        Outcome.Refused(refused.message)
    }

    private fun assertSame(label: String, expected: Outcome, actual: Outcome) {
        when (expected) {
            is Outcome.Read -> {
                val read = actual as? Outcome.Read ?: throw AssertionError("$label: read by the oracle, refused by the stream (${(actual as Outcome.Refused).message})")
                assertEquals(expected.document.canonicalText, read.document.canonicalText, "$label: text")
                assertEquals(expected.document.blocks, read.document.blocks, "$label: blocks")
                assertEquals(expected.document, read.document, label)
            }
            is Outcome.Refused ->
                assertTrue(actual is Outcome.Refused, "$label: refused by the oracle (${expected.message}), read by the stream")
        }
    }

    private val slices = intArrayOf(Int.MAX_VALUE, 1, 2, 3, 5, 7, 64, 1_000, 4_096)

    /** For documents of megabytes: a slice of one byte would be millions of calls. */
    private val bigSlices = intArrayOf(Int.MAX_VALUE, 4_096)

    /** Compares the document in every slicing. Returns whether the oracle read it. */
    private fun compare(label: String, bytes: ByteArray, index: Int = 0, slices: IntArray = this.slices): Boolean {
        val expected = oracle(bytes, index)
        for (slice in slices) assertSame("$label slice $slice", expected, streamed(bytes, index, slice))
        // The public entry point cuts it in slices of its own.
        assertSame("$label public", expected, try {
            Outcome.Read(EpubSemanticExtractor.extract(navigation, index, bytes))
        } catch (refused: IllegalArgumentException) {
            Outcome.Refused(refused.message)
        })
        return expected is Outcome.Read
    }

    private fun xhtml(body: String, head: String = "<head><title>t</title></head>", prolog: String = "") =
        "$prolog<html xmlns=\"http://www.w3.org/1999/xhtml\">$head<body>$body</body></html>"

    // ---- documents of books ----

    private val samples: List<Pair<String, String>> = listOf(
        "prose" to xhtml("<h1>第1章 標題</h1><p>他走在回家的路上，想著今天發生的事情。</p><p>第二段 <b>bold</b> 與 <i>italic</i> 文字。</p>"),
        "table" to xhtml("<p>before</p><table><caption>Scores</caption><thead><tr><th>Name</th><th>Score</th></tr></thead><tbody><tr><td>Ann</td><td>9</td></tr></tbody></table><p>after</p>"),
        "ruby" to xhtml("<p><ruby>漢字<rp>(</rp><rt>かんじ</rt><rp>)</rp></ruby>を読む。<ruby><rb>東</rb><rb>京</rb><rt>とう</rt><rt>きょう</rt></ruby></p>"),
        "lists" to xhtml("<ul><li>one</li><li>two<ul><li>nested</li></ul></li></ul><ol><li>first</li></ol><blockquote><p>quoted</p></blockquote><hr/><pre>code  line\n  second</pre>"),
        "pseudo tags" to xhtml("<p>She hummed <New moon=\"\">softly</New> all day.</p><p><Shine up_=\"\">Tonight</Shine></p><p>real <custom data-x=\"1\">element</custom></p>"),
        "vertical html" to xhtml("<p>縦書きの文章です。</p>", head = "<head><style>html{writing-mode:vertical-rl}</style></head>"),
        "vertical body" to xhtml("<p>縦書きの文章です。</p>", head = "<head><style>body{writing-mode:tb-rl}</style></head>"),
        "vertical prefixed" to xhtml("<p>縦書きの文章です。</p>", head = "<head><style>html{-epub-writing-mode:vertical-rl;-webkit-writing-mode:vertical-rl}</style></head>"),
        "vertical lr" to xhtml("<p>縦書きの文章です。</p>", head = "<head><style>html{writing-mode:vertical-lr}</style></head>"),
        "vertical island" to xhtml(
            "<p>第<span class=\"tcy\">12</span>話　<span class=\"em\">強調</span>する</p><p class=\"h\">Copyright 2026</p>",
            head = "<head><style>html{writing-mode:vertical-rl}.h{writing-mode:horizontal-tb}.tcy{text-combine-upright:all}</style></head>",
        ),
        "vertical mixed" to xhtml("<div class=\"v\"><p>${"縦書き".repeat(30)}</p></div><p>${"横".repeat(10)}</p>"),
        "fragments and links" to xhtml("<p id=\"start\">開始</p><p><a href=\"ch0000.xhtml#start\">回到開頭</a></p><div><p>x</p>tail</div>"),
        "illustration" to xhtml("<div><img src=\"../Images/plate.jpg\" alt=\"plate\"/></div><h1>Chapter</h1><p>text <img src=\"../Images/gaiji.gif\" alt=\"x\" style=\"height:1em\"/> more</p>"),
        "hidden parts" to xhtml("<p>shown</p><script>hidden()</script><style>p{}</style><noscript>no</noscript><template><p>t</p></template><object><p>o</p></object><iframe><p>i</p></iframe><p>again</p>"),
        "text between blocks" to xhtml("loose <p>para</p> tail <div>d<span>s</span>e</div>"),
        "entities" to xhtml("<p>a&amp;b &lt;c&gt; &quot;d&quot; &apos;e&apos; &#x4e00;&#19968; &#128512; end</p>"),
        "unknown entity" to xhtml("<p>a &nbsp; b</p>"),
        "cdata and comments" to xhtml("<p>a<!-- c -->b<![CDATA[ <c> ]]>d<?pi x?>e</p><p><![CDATA[only]]></p>"),
        "blank nodes" to xhtml("<p> </p><p>\n</p><p>　</p><p>x</p>"),
        "crlf" to "<html><body><p>a\r\nb\rc\n</p>\r\n<p>d</p></body></html>",
        "no body" to "<html><head><title>t</title></head></html>",
        "empty body" to xhtml(""),
        "two bodies" to "<html><body><p>one</p></body><body><p>two</p></body></html>",
        "body in body" to xhtml("<body><p>inner</p></body>"),
        "html in body" to xhtml("<html><p>x</p></html>"),
        "wrong root" to "<svg><body><p>x</p></body></svg>",
        "upper case" to "<HTML><BODY><P>A</P><DIV>B</DIV></BODY></HTML>",
        "prefixed" to "<x:html xmlns:x=\"http://www.w3.org/1999/xhtml\"><x:body><x:p>a</x:p></x:body></x:html>",
        "text outside" to "<html><body><p>a</p></body></html>junk",
        "second root" to "<html><body><p>a</p></body></html><html/>",
        "mismatched" to "<html><body><p>a</body></html>",
        "unclosed" to "<html><body><p>a</p>",
        "stray lt" to "<html><body><p>a < b</p></body></html>",
        "attribute with gt" to "<html><body><p title=\"a>b\">x</p><p title='<'>y</p></body></html>",
        "doctype" to xhtml("<p>a</p>", prolog = "<!DOCTYPE html>\n"),
        "doctype public" to xhtml(
            "<p>a</p>",
            prolog = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<!DOCTYPE html PUBLIC \"-//W3C//DTD XHTML 1.1//EN\" \"http://www.w3.org/TR/xhtml11/DTD/xhtml11.dtd\">\n",
        ),
        "doctype lower" to xhtml("<p>a</p>", prolog = "<!doctype html>"),
        "doctype subset" to xhtml("<p>a</p>", prolog = "<!DOCTYPE html [<!ENTITY x \"y\">]>"),
        "doctype unterminated" to "<!DOCTYPE html<html><body><p>a</p></body></html>",
        "doctype root mismatch" to xhtml("<p>a</p>", prolog = "<!DOCTYPE foo>"),
        "doctype after decl" to xhtml("<p>a</p>", prolog = "  <?xml version=\"1.0\"?>  <!DOCTYPE html>"),
        "doctype after comment" to xhtml("<p>a</p>", prolog = "<!-- c --><!DOCTYPE html>"),
        "doctype in cdata" to xhtml("<p><![CDATA[ <!DOCTYPE html> ]]>x</p>", prolog = "<?xml version=\"1.0\"?>"),
        "doctype in comment" to xhtml("<p>a</p><!-- <!DOCTYPE html> -->", prolog = "<?xml version=\"1.0\"?>"),
        "doctype in text" to xhtml("<p>a &lt;!DOCTYPE html&gt;</p>"),
        "second doctype" to xhtml("<p>a</p>", prolog = "<!DOCTYPE html><!DOCTYPE html>"),
        "decl utf8" to xhtml("<p>a</p>", prolog = "<?xml version=\"1.0\" encoding=\"utf-8\"?>"),
        "decl utf16" to xhtml("<p>a</p>", prolog = "<?xml version='1.0' encoding='UTF-16'?>"),
        "decl latin" to xhtml("<p>a</p>", prolog = "<?xml version=\"1.0\" encoding=\"ISO-8859-1\"?>"),
        "decl gt in value" to xhtml("<p>a</p>", prolog = "<?xml version=\"a>b\" encoding=\"gbk\"?>"),
        "decl late" to xhtml("<p>a</p><?xml version=\"1.0\" encoding=\"gbk\"?>"),
        "decl in cdata" to xhtml("<p><![CDATA[<?xml version=\"1.0\" encoding=\"gbk\"?>]]></p>"),
    )

    private fun encodings(text: String): List<Pair<String, ByteArray>> {
        val utf8 = text.encodeToByteArray()
        fun utf16(littleEndian: Boolean, bom: Boolean): ByteArray {
            val out = ArrayList<Byte>()
            if (bom) {
                if (littleEndian) { out += 0xFF.toByte(); out += 0xFE.toByte() } else { out += 0xFE.toByte(); out += 0xFF.toByte() }
            }
            for (character in text) {
                val low = (character.code and 0xFF).toByte()
                val high = (character.code shr 8).toByte()
                if (littleEndian) { out += low; out += high } else { out += high; out += low }
            }
            return out.toByteArray()
        }
        return listOf(
            "utf8" to utf8,
            "utf8 bom" to byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + utf8,
            "utf8 double bom" to byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte(), 0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + utf8,
            "utf16le" to utf16(true, true),
            "utf16be" to utf16(false, true),
            "utf16 no bom" to utf16(true, false),
            "utf32 bom" to byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0, 0) + utf8,
            "truncated" to utf8.copyOf(maxOf(0, utf8.size - 3)),
            "invalid byte" to (utf8.copyOf() + byteArrayOf(0xC3.toByte())),
        )
    }

    @Test
    fun theDocumentsOfBooksAreReadAsTheTreeExtractorReadThem() {
        var read = 0
        samples.forEach { (name, text) ->
            encodings(text).forEach { (encoding, bytes) ->
                if (compare("$name / $encoding", bytes)) read++
            }
        }
        // Every document of each document index (the CFI step of a document is the position of it in the spine).
        for (index in 0 until 6) {
            samples.take(12).forEach { (name, text) -> compare("$name at $index", text.encodeToByteArray(), index) }
        }
        assertTrue(read > 60, "a comparison in which nothing was read compares nothing ($read)")
    }

    @Test
    fun theDocumentsOfSyntheticBooksAreReadAsTheTreeExtractorReadThem() {
        val books = listOf(
            SyntheticEpub(documents = 4),
            SyntheticEpub(documents = 3, navLabels = emptyMap(), body = { "<h1>第${it + 1}章</h1><p>${"縦書きの文章です。".repeat(20)}</p><p>second <em>part</em></p>" }, language = "ja", pageProgression = "rtl"),
            SyntheticEpub(documents = 2, extraMarkup = { """<a href="ch0001.xhtml">back</a><p>tail<br/>more</p>""" }),
        )
        var documents = 0
        books.forEach { book ->
            book.entries().filter { it.path.endsWith(".xhtml") }.forEach { entry ->
                documents++
                compare(entry.path, entry.bytes)
            }
        }
        assertTrue(documents >= 10)
    }

    // ---- random documents ----

    private class Generator(private val random: Random) {
        private val names = listOf(
            "p", "div", "span", "em", "b", "h1", "h2", "li", "ul", "ol", "table", "tr", "td", "th", "section", "blockquote", "pre", "a", "ruby", "rt",
            "script", "style", "noscript", "template", "object", "iframe", "figure", "DIV", "P", "x:p", "br", "img",
            "p", "div", "span", "em", "p", "div", "span", "li", "h1", "td",
        )
        private val oddNames = listOf("head", "body", "html")
        private val goodPieces = listOf(
            "Hello", " ", "\n", "  ", "\t", "搜尋", "一二三", "😀", "a&amp;b", "&lt;x&gt;", "&#x4e00;", "&#128512;", "\r\n", "\r", "\u3000", "\u00a0",
            "text&#10;more", "<![CDATA[ raw <b> & ]]>", "<![CDATA[]]>", "<!-- c -->", "<!--c-->", "<?pi x?>", "ひらがな", "Hello world", "終",
        )
        private val badPieces = listOf(
            "&unknown;", "&amp", "&#0;", "&#x110000;", "x]]>y", "-->", "<!DOCTYPE html>", "<!doctype x>", "<", "&", "\u0001", "<![CDATA[ unterminated",
        )
        private fun piece(): String = if (random.nextInt(30) == 0) badPieces[random.nextInt(badPieces.size)] else goodPieces[random.nextInt(goodPieces.size)]

        private fun pick(list: List<String>) = list[random.nextInt(list.size)]

        private fun element(depth: Int, out: StringBuilder) {
            val name = if (random.nextInt(25) == 0) pick(oddNames) else pick(names)
            val attributes = buildString {
                if (random.nextInt(4) == 0) append(" class=\"a\"")
                if (random.nextInt(8) == 0) append(" id='x'")
                if (random.nextInt(12) == 0) append(" title=\"a>b\"")
                if (random.nextInt(200) == 0) append(" a=\"1\" a=\"2\"")
                if (random.nextInt(40) == 0) append(" xml:lang=\"ja\"")
            }
            if (random.nextInt(10) == 0) {
                out.append('<').append(name).append(attributes).append("/>")
                return
            }
            out.append('<').append(name).append(attributes).append('>')
            content(depth + 1, out)
            // Now and then the close does not match.
            out.append("</").append(if (random.nextInt(400) == 0) pick(names) else name).append('>')
        }

        private fun content(depth: Int, out: StringBuilder) {
            repeat(random.nextInt(if (depth > 4) 3 else 6)) {
                if (random.nextInt(3) == 0 && depth < 6) element(depth, out) else out.append(piece())
            }
        }

        fun text(): String {
            val out = StringBuilder()
            val prolog = listOf(
                "", "", "", "<?xml version=\"1.0\" encoding=\"UTF-8\"?>", "<?xml version='1.0' encoding='utf-8'?>\n", "<?xml version=\"1.0\" encoding=\"UTF-16\"?>",
                "<?xml version=\"1.0\" encoding=\"gbk\"?>", "<?xml version=\"1.0\"?>", " \n<?xml version=\"1.0\"?>", "﻿<?xml version=\"1.0\" encoding=\"x\"?>",
            )
            out.append(pick(prolog))
            if (random.nextInt(3) == 0) {
                out.append(pick(listOf(
                    "<!DOCTYPE html>", "<!DOCTYPE html>", "<!DOCTYPE html>", "<!DOCTYPE html>", "<!DOCTYPE html PUBLIC \"-//W3C//DTD XHTML 1.1//EN\" \"http://www.w3.org/TR/xhtml11/DTD/xhtml11.dtd\">", "<!doctype html>",
                    "<!DOCTYPE html [<!ENTITY x \"y\">]>", "<!DOCTYPE html", "<!DOCTYPE foo>", "<!DOCTYPE html>\n<!DOCTYPE html>", "<!-- c --><!DOCTYPE html>",
                )))
            }
            val root = pick(listOf("html", "html", "html", "html", "html", "html", "html", "HTML", "svg", "x:html"))
            out.append('<').append(root).append(" xmlns=\"http://www.w3.org/1999/xhtml\" xmlns:x=\"http://www.w3.org/1999/xhtml\">")
            if (random.nextInt(3) > 0) out.append("<head><title>t &amp; u</title>").append(if (random.nextBoolean()) "<style>p{}</style>" else "").append("</head>")
            if (random.nextInt(8) > 0) out.append("<body>")
            content(1, out)
            if (random.nextInt(8) > 0) out.append("</body>")
            if (random.nextInt(12) == 0) out.append("<body>").also { content(1, out) }.append("</body>")
            out.append("</").append(root).append('>')
            out.append(pick(listOf("", "", "", "\n", "<!-- end -->", "junk", "<html/>")))
            return mutate(out.toString())
        }

        /** A document cut, or with a character taken out or put in. */
        private fun mutate(text: String): String {
            if (random.nextInt(10) != 0 || text.isEmpty()) return text
            val at = random.nextInt(text.length)
            return when (random.nextInt(4)) {
                0 -> text.substring(0, at)
                1 -> text.removeRange(at, minOf(text.length, at + 1 + random.nextInt(3)))
                2 -> text.substring(0, at) + pick(listOf("<", ">", "&", "\"", "'", "]]>", "<!--", "<![CDATA[", "\u0000", "\uD800")) + text.substring(at)
                else -> text.substring(0, at) + text.substring(at).replace("</", "<")
            }
        }

        fun bytes(): ByteArray {
            val text = text()
            val utf8 = text.encodeToByteArray()
            return when (random.nextInt(14)) {
                0 -> byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + utf8
                1 -> utf16(text, littleEndian = true)
                2 -> utf16(text, littleEndian = false)
                3 -> if (utf8.isNotEmpty()) utf8.copyOf().also { it[random.nextInt(it.size)] = (0x80 + random.nextInt(0x80)).toByte() } else utf8
                else -> utf8
            }
        }

        private fun utf16(text: String, littleEndian: Boolean): ByteArray {
            val out = ArrayList<Byte>()
            if (littleEndian) { out += 0xFF.toByte(); out += 0xFE.toByte() } else { out += 0xFE.toByte(); out += 0xFF.toByte() }
            for (character in text) {
                val low = (character.code and 0xFF).toByte()
                val high = (character.code shr 8).toByte()
                if (littleEndian) { out += low; out += high } else { out += high; out += low }
            }
            return out.toByteArray()
        }
    }

    @Test
    fun randomDocumentsAreReadAsTheTreeExtractorReadThem() {
        var read = 0
        var refused = 0
        repeat(1_200) { seed ->
            val random = Random(seed)
            val bytes = Generator(random).bytes()
            val expected = oracle(bytes, seed % 6)
            val slice = slices[random.nextInt(slices.size)]
            assertSame("seed $seed slice $slice", expected, streamed(bytes, seed % 6, slice))
            // And once in a random cut: a slice ends where the document is not expecting it to.
            val extraction = EpubSemanticStreamExtraction(navigation, seed % 6, bytes.size, {})
            val cuts = Random(seed + 1_000_000)
            val actual = try {
                var offset = 0
                while (offset < bytes.size) {
                    val count = minOf(1 + cuts.nextInt(40), bytes.size - offset)
                    extraction.feed(bytes, offset, count)
                    offset += count
                }
                Outcome.Read(extraction.finish())
            } catch (failure: IllegalArgumentException) {
                Outcome.Refused(failure.message)
            }
            assertSame("seed $seed random cuts", expected, actual)
            if (expected is Outcome.Read) read++ else refused++
        }
        assertTrue(read > 120 && refused > 120, "the random documents are a mix of read and refused ones ($read read, $refused refused)")
    }

    // ---- limits ----

    private fun paragraphs(count: Int, text: String = "x") = xhtml("<p>$text</p>".repeat(count))

    @Test
    fun theLimitOfTextNodesIsTheSameForBothAtItsEdge() {
        assertTrue(compare("100,000 nodes", paragraphs(100_000).encodeToByteArray(), slices = bigSlices), "exactly the most text nodes are read")
        assertTrue(!compare("100,001 nodes", paragraphs(100_001).encodeToByteArray(), slices = bigSlices), "one more is refused")
        // Nodes of a block each and the newline between them: the text of the document is the sum of both.
        val refused = assertFailsWith<IllegalArgumentException> {
            EpubSemanticExtractor.extract(navigation, 0, paragraphs(100_001).encodeToByteArray())
        }
        assertTrue("too many text nodes" in refused.message.orEmpty(), refused.message)
    }

    @Test
    fun theLimitOfTextIsTheSameForBothAtItsEdge() {
        // 4,999,999 characters of text and a block: the text is 5,000,000 with the newline between two blocks, which is the limit.
        val half = "a".repeat(2_499_999)
        assertTrue(compare("at the limit", xhtml("<p>$half</p><p>${half}a</p>").encodeToByteArray(), slices = bigSlices))
        assertTrue(!compare("over the limit", xhtml("<p>$half</p><p>${half}aa</p>").encodeToByteArray(), slices = bigSlices))
        // Blank text longer than the limit is skipped, as it was; non-blank text after it is over the limit.
        assertTrue(compare("blank over the limit", xhtml("<p>x</p><p>${" ".repeat(5_100_000)}</p><p>y</p>").encodeToByteArray(), slices = bigSlices))
        assertTrue(!compare("blank then text over the limit", xhtml("<p>x</p><p>${" ".repeat(5_100_000)}y</p>").encodeToByteArray(), slices = bigSlices))
        assertTrue(!compare("a node over the limit", xhtml("<p>${"a".repeat(5_000_001)}</p>").encodeToByteArray(), slices = bigSlices))
    }

    @Test
    fun aDocumentIsReadOrRefusedByItsLimitsNotByTheSizeOfItsMarkup() {
        // About 12 MiB of markup that is not text (comments, attributes of elements, hidden scripts) around a few text nodes: read.
        val noise = buildString {
            repeat(3_000) { append("<!-- ").append("n".repeat(2_000)).append(" -->") }
            append("<script>").append("s".repeat(3_000_000)).append("</script>")
        }
        val bytes = xhtml("<p>one</p>$noise<p>two</p>").encodeToByteArray()
        assertTrue(bytes.size > 9_000_000)
        val document = EpubSemanticExtractor.extract(navigation, 0, bytes)
        assertEquals("one\ntwo", document.canonicalText)
        assertEquals(2, document.blocks.size)
        // A document over the size the extraction reads is refused before it is read.
        assertFailsWith<IllegalArgumentException> { EpubSemanticExtractor.extract(navigation, 0, ByteArray(16 * 1024 * 1024 + 1)) }
    }

    @Test
    fun aDocumentWhoseUtf8IsOverTheSizeTheTreeParserTakesIsRefusedAsItWas() {
        // UTF-16 text of 16 MiB or less that is more than 16 MiB as UTF-8 was refused by the parser of the tree; the stream counts the same bytes.
        val text = xhtml("<p>${"一".repeat(5_600_000)}</p>")
        val bytes = utf16(text)
        assertTrue(bytes.size <= 16 * 1024 * 1024 && text.encodeToByteArray().size > 16 * 1024 * 1024 - 100)
        assertEquals(oracle(bytes, 0) is Outcome.Read, streamed(bytes, 0, 64 * 1024) is Outcome.Read)
        assertSame("big utf16", oracle(bytes, 0), streamed(bytes, 0, 64 * 1024))
    }

    private fun utf16(text: String): ByteArray {
        val out = ByteArray(2 + text.length * 2)
        out[0] = 0xFF.toByte()
        out[1] = 0xFE.toByte()
        text.forEachIndexed { index, character ->
            out[2 + index * 2] = (character.code and 0xFF).toByte()
            out[3 + index * 2] = (character.code shr 8).toByte()
        }
        return out
    }
}
