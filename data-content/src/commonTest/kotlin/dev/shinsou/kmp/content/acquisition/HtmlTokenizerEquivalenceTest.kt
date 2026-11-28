package dev.shinsou.kmp.content.acquisition

import dev.shinsou.kmp.content.blob.ImportScratchDirectory
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import okio.FileSystem
import okio.Path.Companion.toPath

/**
 * docs/architecture/0012, problem 5: the tokenizer that reads any [CharSequence] in pieces gives the sink the same events the one that
 * read a string whole did ([ReferenceHtmlTokenizer]): for random markup (tags, attributes quoted, unquoted and cut short, character
 * references whole, cut and false, CDATA, comments, processing instructions, `script` and `style`, text and tags cut by the end of the
 * document), with the pieces of a long text as short as one character, and for a document read through the window of a [PagedText]
 * whose pages cut the markup anywhere.
 */
class HtmlTokenizerEquivalenceTest {
    private sealed interface Event {
        data class Start(val name: String, val raw: String, val attributes: Map<String, String>, val selfClosing: Boolean) : Event
        data class End(val name: String) : Event
        data class Text(val text: String) : Event
        data class Raw(val element: String, val content: String) : Event
    }

    private class Recorder : HtmlSink {
        val events = ArrayList<Event>()
        private val pending = StringBuilder()

        override fun startElement(tag: HtmlTag) {
            events += Event.Start(tag.name, tag.rawName, tag.attributes.toMap(), tag.selfClosing)
        }

        override fun endElement(name: String) {
            events += Event.End(name)
        }

        override fun text(text: String) {
            pending.append(text)
            events += Event.Text(pending.toString())
            pending.setLength(0)
        }

        override fun textPart(text: String) {
            pending.append(text)
        }

        override fun rawText(element: String, content: String) {
            events += Event.Raw(element, content)
        }
    }

    private fun referenceEvents(html: String): List<Event> = Recorder().also { ReferenceHtmlTokenizer(html, it, {}).run() }.events

    private fun withScratch(block: (ImportScratchDirectory) -> Unit) {
        val directory = FileSystem.SYSTEM_TEMPORARY_DIRECTORY.resolve("shinsou-tokenizer-${Random.nextLong().toULong()}".toPath())
        try {
            block(ImportScratchDirectory(directory.toString()))
        } finally {
            FileSystem.SYSTEM.deleteRecursively(directory, mustExist = false)
        }
    }

    private val fragments = listOf(
        "text", " ", "  ", "\n", "日本語", "😀", "&amp;", "&lt;", "&#x41;", "&#66;", "&nbsp;", "&unknown;", "&", "&;", "&#;", "&#xZZ;",
        "&amp", "&#x10FFFF;", "&#xD800;", "&aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa;", "<p>", "</p>", "<P class=\"a b\">", "<br/>", "<br />",
        "<img src=\"a.png\" alt='x y'/>", "<a href=x>", "</a>", "<div id=a class=b data-x = \"1\">", "</DIV>", "<svg:rect x='1'/>", "<ns:p>",
        "<!-- comment -->", "<!--", "-->", "<!---->", "<!-->", "<![CDATA[ raw <b> &amp; ]]>", "<![CDATA[", "]]>", "<?xml version=\"1.0\"?>", "<?pi",
        "<!DOCTYPE html>", "<!x", "<script>if (a < b) { x = '</p>'; }</script>", "<script", "</script", "<style>p { color: red }</style>",
        "<STYLE type=text/css>a{}</StYLE>", "<style>unfinished", "<", "< ", "<3", "a < b", "<p", "<p a=", "<p a='", "<p a=\"x", "<a b c d>", "<a =x>",
        "</", "</ p>", "<1>", "<é>", "=", "'", "\"", ">", "/", "<br/", "<a/b>",
    )

    private fun randomMarkup(random: Random, parts: Int): String = buildString {
        repeat(parts) { append(fragments.random(random)) }
    }

    private fun assertSame(html: String, pieceChars: Int, label: String) {
        val expected = referenceEvents(html)
        val recorder = Recorder()
        HtmlTokenizer(html, recorder, {}, pieceChars = pieceChars).run()
        assertEquals(expected, recorder.events, "$label pieces of $pieceChars: $html")
    }

    @Test
    fun randomMarkupGivesTheEventsOfTheReferenceInPiecesOfAnySize() {
        val random = Random(20261125)
        repeat(1_500) { round ->
            val html = randomMarkup(random, random.nextInt(1, 40))
            listOf(1, 2, 3, 7, 40, HtmlTokenizer.TEXT_PIECE_CHARS).forEach { assertSame(html, it, "round $round") }
        }
    }

    @Test
    fun aLongTextIsCutWhereNoCharacterReferenceIs() {
        val random = Random(7)
        repeat(300) { round ->
            // Text made mostly of references, long and short, whole and false, so that a cut falls inside one as often as it can.
            val html = buildString {
                repeat(random.nextInt(1, 200)) {
                    append(listOf("&amp;", "&#x1F600;", "&", "&nbsp", "&lt;", "ab", " ", "&#65;", "&x;", ";", "&" + "a".repeat(random.nextInt(0, 40)) + ";").random(random))
                }
            }
            listOf(1, 2, 3, 5, 8, 31, 33, 64).forEach { assertSame(html, it, "round $round") }
        }
    }

    @Test
    fun aDocumentReadThroughTheWindowOfAPagedTextIsTheSameDocument() = withScratch { directory ->
        val session = directory.openSession()
        try {
            val random = Random(99)
            repeat(12) { round ->
                // Longer than a page, so that pages cut tags, references, comments and CDATA sections.
                val html = randomMarkup(random, 22_000 + round * 1_000)
                assertTrue(html.length > PagedText.PAGE_CHARS * 2, "the document spans pages (${html.length})")
                val writer = ScratchTextWriter(session)
                writer.append(html)
                val paged = writer.finish()
                try {
                    val expected = referenceEvents(html)
                    val recorder = Recorder()
                    HtmlTokenizer(paged, recorder, {}).run()
                    assertEquals(expected, recorder.events, "round $round")
                } finally {
                    paged.close()
                }
            }
        } finally {
            session.close()
        }
    }

    @Test
    fun theEndOfADocumentIsWhereTheHeadEnds() {
        // The head of a document is read as a document of its own: the tokenizer is told where to stop.
        val html = "<html><head><title>t</title><link rel=\"stylesheet\" href=\"a.css\"/><style>p{}</style></head><body><p>x</p></body></html>"
        val cut = html.indexOf("<body")
        val expected = referenceEvents(html.substring(0, cut))
        val recorder = Recorder()
        HtmlTokenizer(html, recorder, {}, end = cut).run()
        assertEquals(expected, recorder.events)
        for (end in 0..html.length) {
            val whole = Recorder()
            HtmlTokenizer(html, whole, {}, end = end).run()
            assertEquals(referenceEvents(html.substring(0, end)), whole.events, "end $end")
        }
    }

    @Test
    fun aValueOrNameOrRawTextThatIsTooLongIsCutAndNothingElseIs() {
        val long = "x".repeat(HtmlTokenizer.ATTRIBUTE_VALUE_CHARS + 10)
        val recorder = Recorder()
        HtmlTokenizer("<p a=\"$long\" b=ok>t</p>", recorder, {}).run()
        val start = recorder.events.first() as Event.Start
        assertEquals(HtmlTokenizer.ATTRIBUTE_VALUE_CHARS, start.attributes.getValue("a").length)
        assertEquals("ok", start.attributes["b"])
        assertEquals(Event.Text("t"), recorder.events[1])
        val style = Recorder()
        HtmlTokenizer("<style>${"a".repeat(HtmlTokenizer.RAW_TEXT_CHARS + 5)}</style><p>y</p>", style, {}).run()
        assertEquals(HtmlTokenizer.RAW_TEXT_CHARS, (style.events[1] as Event.Raw).content.length)
        assertEquals(Event.Text("y"), style.events[3])
    }
}
