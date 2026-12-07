package dev.shinsou.kmp.content.acquisition

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * docs/architecture/0012, problem 9: the references of a markup document read as the document is expanded ([StreamedMarkupReferences]) are the ones
 * the tree of it gave ([TreeMarkupReferences], the reader that was): for random documents of every kind of reference (`src`, `srcset`, `data`, `poster`,
 * `href` of anything but a link, `style` attributes and elements with `url()` and `@import`), cut short, malformed, of another encoding, with the
 * limits of the tree (elements, size) and without.
 */
class StreamedMarkupReferencesTest {
    /** The reader that built a tree of the whole document first. */
    private object TreeMarkupReferences : MarkupReferenceReader {
        override fun read(entry: EpubArchiveEntry, path: String, known: Set<String>, maximumXmlBytes: Long, checkpoint: () -> Unit): Set<String>? {
            val root = try {
                BoundedXmlParser.parse(entry.bytesWithin(maximumXmlBytes), maximumXmlBytes, checkpoint)
            } catch (expected: IllegalArgumentException) {
                return null
            }
            val found = LinkedHashSet<String>()
            var readable = true
            fun add(reference: String) {
                resolveOptionalArchivePath(path, reference.trim())?.let(::archiveHref)?.takeIf { it in known }?.let(found::add)
            }
            fun addStyle(css: String) {
                try {
                    BoundedCssReferenceTokenizer(css).references().forEach(::add)
                } catch (expected: IllegalArgumentException) {
                    readable = false
                }
            }
            fun visit(element: XmlElement) {
                val name = element.localName.lowercase()
                element.attributes.forEach { (key, value) ->
                    if (key != "xmlns" && !key.startsWith("xmlns:")) {
                        when (key.substringAfter(':').lowercase()) {
                            "href" -> if (name != "a" && name != "area") add(value)
                            "src", "data", "poster" -> add(value)
                            "srcset" -> value.split(',').forEach { candidate -> add(candidate.trim().takeWhile { !it.isWhitespace() }) }
                            "style" -> addStyle(value)
                            else -> Unit
                        }
                    }
                }
                if (name == "style") addStyle(element.ownText)
                element.children.forEach(::visit)
            }
            visit(root)
            return found.takeIf { readable }
        }
    }

    private val known = setOf(
        "OEBPS/Images/a.png", "OEBPS/Images/b.jpg", "OEBPS/Styles/main.css", "OEBPS/Styles/other.css", "OEBPS/Text/ch2.xhtml", "OEBPS/Fonts/f.otf",
        "OEBPS/Video/v.mp4", "OEBPS/Images/c.svg",
    )

    private val path = "OEBPS/Text/ch1.xhtml"

    private fun entryOf(text: String): EpubArchiveEntry = EpubArchiveEntry(path, text.encodeToByteArray(), 1)

    private fun assertSame(bytes: ByteArray, label: String, maximum: Long = 4L * 1024 * 1024) {
        val entry = EpubArchiveEntry(path, bytes, 1)
        val expected = TreeMarkupReferences.read(entry, path, known, maximum) {}
        val actual = StreamedMarkupReferences.read(EpubArchiveEntry(path, bytes, 1), path, known, maximum) {}
        assertEquals(expected, actual, label)
    }

    private val fragments = listOf(
        "<img src=\"../Images/a.png\"/>", "<img src='../Images/b.jpg' alt='x'/>", "<img srcset=\"../Images/a.png 1x, ../Images/b.jpg 2x\"/>",
        "<a href=\"ch2.xhtml\">x</a>", "<a href=\"../Images/a.png\">x</a>", "<link rel=\"stylesheet\" href=\"../Styles/main.css\"/>",
        "<object data=\"../Fonts/f.otf\"></object>", "<video poster=\"../Images/a.png\" src=\"../Video/v.mp4\"></video>",
        "<p style=\"background:url(../Images/b.jpg)\">t</p>", "<p style=\"background:url('../Images/a.png') no-repeat\">t</p>",
        "<style>@import url(\"../Styles/other.css\"); p { background: url(../Images/a.png) }</style>",
        "<style><![CDATA[ p { background: url(../Images/b.jpg) } ]]></style>", "<style>p{</style>", "<style/>",
        "<svg xmlns=\"http://www.w3.org/2000/svg\" xmlns:xlink=\"http://www.w3.org/1999/xlink\"><image xlink:href=\"../Images/c.svg\"/></svg>",
        "<p>text &amp; &lt; &#65; more</p>", "<p>&nosuch;</p>", "<p>", "</p>", "<div><span>", "</span></div>", "<br/>", "<!-- c -->",
        "<![CDATA[ x ]]>", "<?pi x?>", "<p a=\"1\" a=\"2\">", "<p xmlns:x=\"u\" x:src=\"../Images/a.png\"/>", "<p SRC=\"../Images/a.png\"/>",
        "<img src=\"missing.png\"/>", "<img src=\"http://example.com/a.png\"/>", "<img src=\"../../../../etc/passwd\"/>", "<p>日本語</p>",
        "<p style=\"@import 'x'\"/>", "text", "<", "&", "<p a=b>", "<img src=\"../Images/a.png\">",
    )

    private fun randomDocument(random: Random): String = buildString {
        if (random.nextInt(4) == 0) append(listOf("<?xml version=\"1.0\"?>", "<?xml version=\"1.0\" encoding=\"UTF-8\"?>", "<?xml version=\"1.0\" encoding=\"gbk\"?>", "<?xml version=\"1.0\" encoding=\"UTF-16\"?>").random(random))
        if (random.nextInt(8) == 0) append("<!DOCTYPE html>")
        append("<html xmlns=\"http://www.w3.org/1999/xhtml\"><head><title>t</title></head><body>")
        repeat(random.nextInt(0, 12)) { append(fragments.random(random)) }
        if (random.nextInt(6) != 0) append("</body></html>")
    }

    @Test
    fun randomDocumentsHaveTheReferencesTheTreeHadOrNone() {
        val random = Random(1125)
        var found = 0
        var refused = 0
        repeat(2_500) { round ->
            val text = randomDocument(random)
            val bytes = (if (random.nextInt(10) == 0) byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) else byteArrayOf()) + text.encodeToByteArray()
            assertSame(bytes, "round $round: $text")
            val result = StreamedMarkupReferences.read(EpubArchiveEntry(path, bytes, 1), path, known, 4L * 1024 * 1024) {}
            if (result == null) refused++ else if (result.isNotEmpty()) found++
        }
        assertNotNull(found.takeIf { it > 300 }, "documents with references were compared ($found)")
        assertNotNull(refused.takeIf { it > 100 }, "documents that cannot be read were compared ($refused)")
    }

    @Test
    fun aDocumentInUtf16IsReadAsItWas() {
        val text = "<?xml version=\"1.0\" encoding=\"UTF-16\"?><html><body><img src=\"../Images/a.png\"/></body></html>"
        val bytes = ArrayList<Byte>().also { out ->
            out += 0xFF.toByte()
            out += 0xFE.toByte()
            text.forEach { char ->
                out += (char.code and 0xFF).toByte()
                out += (char.code shr 8).toByte()
            }
        }.toByteArray()
        assertSame(bytes, "utf-16")
        assertEquals(setOf("OEBPS/Images/a.png"), StreamedMarkupReferences.read(EpubArchiveEntry(path, bytes, 1), path, known, 4L * 1024 * 1024) {})
    }

    @Test
    fun theLimitsOfTheTreeAreTheLimitsOfTheStream() {
        // Elements: 200,000 are read, one more is refused, in a tree and in a stream.
        fun many(count: Int): String = "<html><body>" + "<i/>".repeat(count - 3) + "<img src=\"../Images/a.png\"/></body></html>"
        assertSame(many(200_000).encodeToByteArray(), "200,000 elements")
        assertSame(many(200_001).encodeToByteArray(), "200,001 elements")
        assertNull(StreamedMarkupReferences.read(entryOf(many(200_001)), path, known, 4L * 1024 * 1024) {})
        assertEquals(setOf("OEBPS/Images/a.png"), StreamedMarkupReferences.read(entryOf(many(200_000)), path, known, 4L * 1024 * 1024) {})
        // Size: a document over the limit is not read.
        val bytes = many(1_000).encodeToByteArray()
        assertSame(bytes, "at the limit", maximum = bytes.size.toLong())
        assertSame(bytes, "over the limit", maximum = bytes.size - 1L)
        assertNull(StreamedMarkupReferences.read(EpubArchiveEntry(path, bytes, 1), path, known, bytes.size - 1L) {})
    }

    @Test
    fun aDocumentWithTheEncodingOfAnotherOneIsNotReadAsBefore() {
        listOf("gbk", "UTF-16", "ISO-8859-1").forEach { encoding ->
            assertSame("<?xml version=\"1.0\" encoding=\"$encoding\"?><html><body><img src=\"../Images/a.png\"/></body></html>".encodeToByteArray(), encoding)
        }
    }
}
