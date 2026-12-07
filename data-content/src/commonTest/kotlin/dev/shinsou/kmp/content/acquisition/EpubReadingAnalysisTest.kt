package dev.shinsou.kmp.content.acquisition

import dev.shinsou.kmp.content.blob.InMemoryContentBlobStore
import dev.shinsou.kmp.domain.content.RichBlockKind
import dev.shinsou.kmp.domain.content.RichObjectKind
import dev.shinsou.kmp.domain.content.RichPlacement
import dev.shinsou.kmp.domain.content.RichSpanKind
import dev.shinsou.kmp.domain.content.RichTextLayoutCodec
import dev.shinsou.kmp.domain.content.RichWritingMode
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The reading judgement (docs/architecture/0010 section 3.9, stage R1) on synthetic books. */
class EpubReadingAnalysisTest {
    private fun analyze(book: SyntheticEpub): EpubReadingAnalysis {
        val service = EpubAcquisitionService(InMemoryContentBlobStore(), SyntheticEpub.extractor(book.entries()))
        val prepared = service.prepare(EpubAcquisitionRequest(SyntheticEpub.baseTarget(), "archive".encodeToByteArray()))
        return service.analyzeForReading(prepared)
    }

    private fun readable(book: SyntheticEpub): EpubReadingAnalysis.Readable = assertIs(analyze(book))

    private fun required(book: SyntheticEpub): EpubLayoutRequirement = assertIs<EpubReadingAnalysis.LayoutRequired>(analyze(book)).reason

    @Test
    fun anIllustratedBookIsRichAndItsPicturesAreObjectsOfTheTextWithTheirSizes() {
        val result = readable(RichEpubFixtures.illustratedBook())
        assertEquals(EpubReadingClass.RICH, result.readingClass)
        val book = result.book
        // The cover the manifest names and no document shows is the first page; then the plate document is a page of its own.
        assertEquals(
            listOf("Images/cover.png", "Images/plate.jpg", "Images/figure.png", "Images/gaiji.gif"),
            book.images.map { "Images/" + it.href.substringAfterLast('/') },
        )
        assertEquals(listOf(1600 to 2400, 1200 to 1800, 800 to 600, 32 to 32), book.images.map { it.widthPx to it.heightPx })
        assertEquals(listOf("image/png", "image/jpeg", "image/png", "image/gif"), book.images.map { it.mediaType })
        val objects = book.layout.objects
        assertEquals(listOf(RichPlacement.PAGE, RichPlacement.PAGE, RichPlacement.BLOCK, RichPlacement.INLINE), objects.map { it.placement })
        assertEquals(listOf(0, 1, 2, 3), objects.map { it.imageIndex })
        objects.forEach { assertEquals('￼', book.text[it.offset]) }
        assertEquals("plate", objects[1].alt)
        assertTrue(objects[3].heightInEm)
        assertEquals(listOf(RichBlockKind.OBJECT, RichBlockKind.OBJECT), book.layout.blocks.take(2).map { it.kind })
        assertEquals("￼\n￼\n", book.text.take(4))
        // The pictures are all the additions to the plain text of the same book.
        assertTrue(book.insertions.isNotEmpty())
        assertTrue(book.projectedText.none { it == '￼' })
    }

    @Test
    fun aCoverThatADocumentShowsIsNotAddedAgain() {
        val book = SyntheticEpub(
            documents = 2,
            imageEvery = 0,
            navLabels = emptyMap(),
            binaryFiles = mapOf("Images/cover.png" to RichEpubFixtures.png(600, 900)),
            coverImage = "Images/cover.png",
            body = { index -> if (index == 0) "<div><img src=\"../Images/cover.png\"/></div>" else "<p>${"text ".repeat(40)}</p>" },
        )
        val rich = readable(book).book
        assertEquals(1, rich.layout.objects.size)
        assertEquals(RichPlacement.PAGE, rich.layout.objects.single().placement)
    }

    @Test
    fun anSvgCoverIsAPictureAndAVectorDrawingIsAPlaceholder() {
        val svg = "<svg xmlns=\"http://www.w3.org/2000/svg\" xmlns:xlink=\"http://www.w3.org/1999/xlink\" width=\"600\" height=\"800\"><image width=\"600\" height=\"800\" xlink:href=\"../Images/c.jpg\"/></svg>"
        val book = SyntheticEpub(
            documents = 3,
            imageEvery = 0,
            navLabels = emptyMap(),
            binaryFiles = mapOf("Images/c.jpg" to RichEpubFixtures.jpeg(600, 800)),
            body = { index ->
                when (index) {
                    0 -> svg
                    1 -> "<p>${"text ".repeat(40)}</p><svg xmlns=\"http://www.w3.org/2000/svg\"><circle r=\"5\"/><text>hidden words</text></svg>"
                    else -> "<p>${"more ".repeat(40)}</p>"
                }
            },
        )
        val result = readable(book)
        assertEquals(listOf(RichObjectKind.IMAGE, RichObjectKind.VECTOR), result.book.layout.objects.map { it.kind })
        assertEquals(RichPlacement.PAGE, result.book.layout.objects[0].placement)
        assertEquals(600 to 800, result.book.layout.objects[0].let { it.widthPx to it.heightPx })
        assertTrue("hidden words" !in result.book.text)
        assertEquals(listOf(EpubApproximationKind.VECTOR_GRAPHIC to 1), result.approximations.map { it.kind to it.count })
    }

    @Test
    fun aTableIsOneBlockForEachCellAndTooComplicatedOnesAreCards() {
        val result = readable(RichEpubFixtures.tableBook())
        val book = result.book
        assertEquals("before\nScores\nName\nScore\nAnn\n9\nBob\n7\nmerged\na\ninner\nafter\n", book.text)
        val tables = book.layout.tables
        assertEquals(2, tables.size)
        assertEquals(listOf(false, true), tables.map { it.linear })
        val grid = tables[0]
        assertEquals(listOf(listOf("Name", "Score"), listOf("Ann", "9"), listOf("Bob", "7")), grid.rows.map { row -> row.map { book.textOf(book.layout.blocks[it.block]) } })
        assertEquals(listOf(true, true, false, false, false, false), grid.rows.flatten().map { it.header })
        assertEquals(RichBlockKind.CAPTION, book.layout.blocks[1].kind)
        assertEquals(RichBlockKind.TABLE_CELL, book.layout.blocks[2].kind)
        assertEquals(2, tables[1].rows[0][0].colSpan)
        assertEquals(
            listOf(EpubApproximationKind.TABLE_GRID to 1, EpubApproximationKind.TABLE_CARDS to 1),
            result.approximations.map { it.kind to it.count },
        )
    }

    @Test
    fun aWideTableIsCards() {
        val cells = (1..9).joinToString("") { "<td>c$it</td>" }
        val book = readable(
            SyntheticEpub(documents = 1, imageEvery = 0, navLabels = emptyMap(), body = { "<p>x</p><table><tr>$cells</tr><tr>$cells</tr></table>" }),
        ).book
        assertEquals(true, book.layout.tables.single().linear)
    }

    @Test
    fun rubyIsRichAndKeepsOnlyTheBaseText() {
        val result = readable(RichEpubFixtures.rubyBook())
        assertEquals(EpubReadingClass.RICH, result.readingClass)
        assertEquals("漢字を読む。東京\n", result.book.text)
        assertEquals(listOf("かんじ", "とう", "きょう"), result.book.spansOf(RichSpanKind.RUBY).map { it.text })
    }

    @Test
    fun aPlainBookWithListsAndQuotesIsText() {
        val result = readable(RichEpubFixtures.listBook())
        assertEquals(EpubReadingClass.TEXT, result.readingClass)
        assertTrue(result.approximations.isEmpty())
        assertEquals("one\ntwo\nnested\nfirst\nsecond\nquoted\ncode  line\nsecond\n", result.book.text)
    }

    @Test
    fun linksAndNotesAreResolvedWithinAndAcrossDocuments() {
        val book = readable(RichEpubFixtures.footnoteBook()).book
        val layout = book.layout
        assertEquals(listOf("1", "2"), book.spanTexts(RichSpanKind.NOTE_REF))
        assertEquals(listOf("next", "web"), book.spanTexts(RichSpanKind.LINK))
        val notes = layout.blocks.filter { it.kind == RichBlockKind.NOTE }.map(book::textOf)
        assertEquals(listOf("First note.", "Second note."), notes)
        // The reference of a note leads to the place of the note, within the book's text.
        val firstRef = book.spansOf(RichSpanKind.NOTE_REF)[0]
        assertEquals(book.text.indexOf("First note."), layout.links[firstRef.ref].offset)
        val secondRef = book.spansOf(RichSpanKind.NOTE_REF)[1]
        assertEquals(book.text.indexOf("Second note."), layout.links[secondRef.ref].offset)
        assertEquals(listOf("0#n1", "1#n2"), layout.anchors.map { it.id })
        assertEquals(listOf("0#n1", "1#n2"), book.spansOf(RichSpanKind.NOTE_REF).map { it.text })
        val link = book.spansOf(RichSpanKind.LINK)
        assertEquals(book.documents[1].startUtf16, layout.links[link[0].ref].offset)
        assertEquals("http://example.com/", layout.links[link[1].ref].url)
    }

    @Test
    fun aLinkToNowhereHasNoSpan() {
        val book = extractedBook(
            listOf(
                xhtmlDocument("<p><a href=\"#missing\">gone</a> <a href=\"d1.xhtml#nothing\">gone too</a> <a href=\"../Images/x.png\">x</a> <a href=\"javascript:run()\">js</a> <a href=\"d1.xhtml\">fine</a></p>"),
                xhtmlDocument("<p>second</p>"),
            ),
        )
        assertEquals(listOf("fine"), book.spanTexts(RichSpanKind.LINK))
    }

    @Test
    fun theStrayTagBookIsRestoredWithoutTouchingRealElements() {
        val result = readable(RichEpubFixtures.pseudoTagBook())
        val book = result.book
        assertEquals(EpubReadingClass.TEXT, result.readingClass)
        assertEquals("She hummed <New moon>softly all day.\n<Shine up_>Tonight\nreal element and <My2 a b>pair\n", book.text)
        assertEquals(3, book.restoredTags)
        assertEquals("She hummed softly all day.\nTonight\nreal element and pair\n", book.projectedText)
    }

    @Test
    fun theWritingModeOfADocumentAndOfABookFollowsTheStylesAndThePageDirection() {
        fun modes(variant: String) = readable(RichEpubFixtures.verticalBook(variant)).book.let { it.documents.map { d -> d.writingMode } to it.writingMode }
        val vertical = listOf(RichWritingMode.VERTICAL_RL, RichWritingMode.VERTICAL_RL) to RichWritingMode.VERTICAL_RL
        val horizontal = listOf(RichWritingMode.HORIZONTAL, RichWritingMode.HORIZONTAL) to RichWritingMode.HORIZONTAL
        assertEquals(vertical, modes("html"))
        assertEquals(vertical, modes("body"))
        assertEquals(vertical, modes("prefixed"))
        assertEquals(vertical, modes("ppd"))
        assertEquals(vertical, modes("lr"))
        assertEquals(horizontal, modes("ppd-arabic"))
        assertEquals(horizontal, modes("ppd-horizontal"))
        val mixed = readable(RichEpubFixtures.verticalBook("mixed")).book
        assertEquals(
            listOf(RichWritingMode.HORIZONTAL, RichWritingMode.VERTICAL_RL, RichWritingMode.HORIZONTAL),
            mixed.documents.map { it.writingMode },
        )
        // The vertical document has more text than the horizontal ones together would have to outweigh it.
        assertEquals(RichWritingMode.VERTICAL_RL, mixed.writingMode)
        assertEquals(RichWritingMode.VERTICAL_RL, mixed.layout.writingMode)
    }

    @Test
    fun aHorizontalBlockInAVerticalDocumentIsMarkedAndTheApproximationsAreListed() {
        val result = readable(RichEpubFixtures.verticalBook("island"))
        val book = result.book
        assertEquals(RichWritingMode.VERTICAL_RL, book.writingMode)
        val blocks = book.layout.blocks
        assertEquals(listOf(false, true, false, true), blocks.map { it.horizontalInVertical })
        assertEquals(listOf("12", "12"), book.spanTexts(RichSpanKind.TCY))
        assertEquals(listOf("強調", "強調"), book.spanTexts(RichSpanKind.EMPHASIS_MARK))
        assertEquals(EpubReadingClass.RICH, result.readingClass)
        assertEquals(listOf(EpubApproximationKind.HORIZONTAL_BLOCK_IN_VERTICAL to 2), result.approximations.map { it.kind to it.count })
        // `vertical-lr` is drawn from the right.
        val lr = readable(RichEpubFixtures.verticalBook("lr"))
        assertEquals(listOf(EpubApproximationKind.VERTICAL_LEFT_TO_RIGHT to 2), lr.approximations.map { it.kind to it.count })
    }

    @Test
    fun fixedLayoutComicsMediaScriptsAndEmptyBooksNeedTheirOwnLayout() {
        assertEquals(EpubLayoutRequirement.FIXED_LAYOUT, required(RichEpubFixtures.fixedLayoutBook()))
        assertEquals(EpubLayoutRequirement.IMAGE_DOMINANT, required(RichEpubFixtures.mangaBook()))
        val media = SyntheticEpub(documents = 4, imageEvery = 0, navLabels = emptyMap(), body = { "<p>x</p><video src=\"v.mp4\"></video>" })
        assertEquals(EpubLayoutRequirement.MEDIA_DOMINANT, required(media))
        val scripted = SyntheticEpub(documents = 4, imageEvery = 0, navLabels = emptyMap(), itemAttributes = { " properties=\"scripted\"" })
        assertEquals(EpubLayoutRequirement.SCRIPTED, required(scripted))
        assertEquals(EpubLayoutRequirement.EMPTY, required(SyntheticEpub(documents = 2, imageEvery = 0, navLabels = emptyMap(), body = { "<p> </p>" })))
        // A little media in a book of text is a placeholder.
        val little = SyntheticEpub(documents = 6, imageEvery = 0, navLabels = emptyMap(), body = { index -> if (index == 2) "<p>x</p><audio src=\"a.mp3\"></audio>" else "<p>text ${"y".repeat(60)}</p>" })
        val result = readable(little)
        assertEquals(listOf(RichObjectKind.MEDIA), result.book.layout.objects.map { it.kind })
        assertEquals(listOf(EpubApproximationKind.MEDIA_PLACEHOLDER to 1), result.approximations.map { it.kind to it.count })
    }

    @Test
    fun aBookThatCannotBeReadOrIsTooBigNeedsItsOwnLayout() {
        val unreadable = EpubReadingBook(
            EpubTextBook(listOf(EpubTextResource("d", "d.xhtml", "application/xhtml+xml")), listOf("d.xhtml"), false, false) { null },
            null,
        )
        assertEquals(EpubLayoutRequirement.UNREADABLE_DOCUMENT, assertIs<EpubReadingAnalysis.LayoutRequired>(analyzeEpubForReading(unreadable)).reason)
        val book = EpubReadingBook(textBook(listOf(xhtmlDocument("<p>${"word ".repeat(100)}</p><p>and more</p>"))), null)
        assertEquals(
            EpubLayoutRequirement.TOO_LARGE,
            assertIs<EpubReadingAnalysis.LayoutRequired>(analyzeEpubForReading(book, RichExtractionLimits(maxTextChars = 50)) {}).reason,
        )
        assertEquals(
            EpubLayoutRequirement.TOO_LARGE,
            assertIs<EpubReadingAnalysis.LayoutRequired>(analyzeEpubForReading(book, RichExtractionLimits(maxBlocks = 1)) {}).reason,
        )
    }

    @Test
    fun whatTheLimitsLeaveOutIsRecordedAndTheLayoutStaysValid() {
        val body = (1..20).joinToString("") { "<p>line <b>bold</b> <i>it</i> <a id=\"a$it\">anchor</a></p>" }
        val doc = xhtmlDocument(body)
        val tight = extractedBook(listOf(doc), limits = RichExtractionLimits(maxSpans = 5, maxAnchors = 3))
        assertEquals(5, tight.layout.spans.size)
        assertEquals(setOf(RichDegradation.SPANS_DROPPED, RichDegradation.ANCHORS_DROPPED), tight.degradations)
        val png = RichEpubFixtures.png(10, 10)
        val pictures = (1..5).joinToString("") { "<p>pic <img src=\"../Images/p.png\"/></p>" }
        val few = extractedBook(
            listOf(xhtmlDocument(pictures)),
            limits = RichExtractionLimits(maxObjects = 2),
            binaries = listOf(EpubTextResource("p", "Images/p.png", "image/png") to png),
        )
        assertEquals(2, few.layout.objects.size)
        assertEquals(2, few.text.count { it == '￼' })
        assertEquals(setOf(RichDegradation.OBJECTS_DROPPED), few.degradations)
    }

    @Test
    fun theSameBookGivesTheSameTextAndLayoutBytes() {
        val first = readable(RichEpubFixtures.illustratedBook()).book
        val second = readable(RichEpubFixtures.illustratedBook()).book
        assertEquals(first.text, second.text)
        assertContentEquals(
            RichTextLayoutCodec.encode(first.layout, first.images.size),
            RichTextLayoutCodec.encode(second.layout, second.images.size),
        )
        val styled = readable(RichEpubFixtures.styledBook()).book
        val styledAgain = readable(RichEpubFixtures.styledBook()).book
        assertContentEquals(
            RichTextLayoutCodec.encode(styled.layout, 0),
            RichTextLayoutCodec.encode(styledAgain.layout, 0),
        )
        assertNull(styled.layout.spans.firstOrNull { it.kind == RichSpanKind.LINK })
        assertEquals(1, styled.layout.marks.size)
    }
}
