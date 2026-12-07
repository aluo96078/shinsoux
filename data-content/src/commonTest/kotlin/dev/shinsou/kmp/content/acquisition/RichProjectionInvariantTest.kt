package dev.shinsou.kmp.content.acquisition

import dev.shinsou.kmp.domain.content.RichTextLayoutCodec
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The projection invariant (docs/architecture/0010 section 3.3): for a book the plain-text reading takes for plain
 * text, the rich reading's text without the characters it adds is exactly that text. Chapter detection, the
 * identity of the split plan and the lossless upgrade of an `epub-text-v1` book rest on it.
 */
class RichProjectionInvariantTest {
    private fun reading(book: EpubTextBook, language: String? = null) = EpubReadingBook(book, language)

    private fun readable(book: EpubTextBook) = assertIs<EpubReadingAnalysis.Readable>(analyzeEpubForReading(reading(book)))

    @Test
    fun everyPlainTextBookProjectsToTheTextOfThePlainTextReading() {
        EpubS10Corpus.books.forEach { (name, book) ->
            val plain = plainTextOf(book)
            val rich = assertIs<EpubReadingAnalysis.Readable>(analyzeEpubForReading(reading(book)), name)
            assertEquals(EpubReadingClass.TEXT, rich.readingClass, name)
            assertEquals(plain.text, rich.book.projectedText, name)
            // Both readings cut the documents at the same places.
            assertEquals(plain.documents.size, rich.book.documents.size, name)
        }
    }

    @Test
    fun thePictureCoverAndTheStrayTagsAreTheOnlyAdditionsAndTheyAreMarkedAsInsertions() {
        val cover = readable(EpubS10Corpus.books.first { it.first == "cover-in-manifest" }.second).book
        assertEquals("￼\nx\n", cover.text)
        assertEquals(listOf(0..1), cover.insertions)
        val stray = readable(
            textBook(listOf(xhtmlDocument("<p>sing <New moon=\"\">along</New> now</p><p><Shine up_=\"\">the song</Shine></p>"))),
        ).book
        assertEquals("sing <New moon>along now\n<Shine up_>the song\n", stray.text)
        assertEquals("sing along now\nthe song\n", stray.projectedText)
        assertEquals(2, stray.restoredTags)
    }

    @Test
    fun theLayoutOfEveryCorpusBookIsConsistentWithItsText() {
        EpubS10Corpus.books.forEach { (name, book) ->
            val rich = readable(book).book
            RichTextLayoutCodec.validate(rich.layout, rich.images.size)
            RichTextLayoutCodec.requireObjectsOnObjectCharacters(rich.layout, rich.text)
            // Every non-empty line is a block, and a block is a line.
            val lines = rich.text.split('\n').dropLast(1)
            var offset = 0
            val expected = ArrayList<Pair<Int, Int>>()
            lines.forEach { line ->
                if (line.isNotEmpty()) expected += offset to offset + line.length
                offset += line.length + 1
            }
            assertEquals(expected, rich.layout.blocks.map { it.start to it.end }, name)
        }
    }

    @Test
    fun theProjectionMapsOffsetsBothWays() {
        val rich = readable(
            textBook(listOf(xhtmlDocument("<p>sing <New moon=\"\">along</New> now</p><p>second <Shine up_=\"\">line</Shine></p>"))),
        ).book
        for (projected in 0..rich.projectedText.length) {
            val canonical = rich.canonicalOffset(projected)
            assertEquals(projected, rich.projectedOffset(canonical), "projected $projected")
            if (projected < rich.projectedText.length) assertEquals(rich.projectedText[projected], rich.text[canonical])
        }
    }

    /** Random markup of plain-text elements and stray tags: the invariant holds whatever the nesting and spacing. */
    @Test
    fun randomMarkupProjectsToThePlainText() {
        val random = Random(20261124)
        val blocks = listOf("p", "div", "h1", "h2", "li", "blockquote", "section", "pre")
        val inlines = listOf("b", "i", "span", "em", "a")
        val words = listOf("alpha", "beta", " ", "  ", "\n", "　", "gamma delta", "&amp;", "&nbsp;", "x", "")
        repeat(300) { round ->
            val body = buildString {
                repeat(random.nextInt(3, 14)) {
                    val block = blocks.random(random)
                    append("<$block>")
                    repeat(random.nextInt(1, 5)) {
                        when (random.nextInt(6)) {
                            0 -> append("<${inlines.random(random)}>${words.random(random)}</${inlines.random(random)}>")
                            1 -> append("<Stray${random.nextInt(3)} k=\"\">${words.random(random)}</Stray0>")
                            2 -> append("<br/>")
                            3 -> append("<Alone a=\"\"/>")
                            else -> append(words.random(random))
                        }
                    }
                    if (random.nextBoolean()) append("</$block>")
                }
            }
            val book = textBook(listOf(xhtmlDocument(body), xhtmlDocument("<p>second ${words.random(random)}</p>$body")))
            // The plain-text reading reads a stray tag as an element; the fuzz has no rich elements, so it is plain text.
            val plain = analyzeEpubAsPlainText(book)
            if (plain is EpubTextAnalysis.PlainText) {
                val rich = readable(book).book
                assertEquals(plain.text, rich.projectedText, "round $round: $body")
                RichTextLayoutCodec.validate(rich.layout, rich.images.size)
                assertTrue(rich.layout.blocks.all { it.end <= rich.text.length })
            }
        }
    }
}
