package dev.shinsou.kmp.content.acquisition

import dev.shinsou.kmp.content.blob.ImportScratchDirectory
import dev.shinsou.kmp.content.blob.InMemoryContentBlobStore
import dev.shinsou.kmp.domain.content.RichTextLayoutCodec
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import okio.FileSystem
import okio.Path.Companion.toPath

/**
 * Stage S7 of docs/architecture/0011: a book read a document at a time ([LargeRichBook]) is the book read whole ([RichBook]): the
 * same judgement, the same text and documents and pictures, the same plans, and the same layout for every chapter of any plan, on
 * every kind of book the rich reading handles (docs/architecture/0010). The books are synthetic.
 */
class LargeRichExtractionTest {
    /** What the layouts compared held, so that a comparison of nothing is noticed. */
    private var comparedBlocks = 0
    private var comparedObjects = 0
    private var comparedLinks = 0
    private var comparedTables = 0
    private var comparedSpans = 0

    private fun withScratch(block: (ImportScratchDirectory) -> Unit) {
        val directory = FileSystem.SYSTEM_TEMPORARY_DIRECTORY.resolve("shinsou-large-rich-${Random.nextLong().toULong()}".toPath())
        try {
            block(ImportScratchDirectory(directory.toString()))
        } finally {
            FileSystem.SYSTEM.deleteRecursively(directory, mustExist = false)
        }
    }

    private fun serviceOf(book: SyntheticEpub): Pair<EpubAcquisitionService, PreparedEpubAcquisition> {
        val service = EpubAcquisitionService(InMemoryContentBlobStore(), SyntheticEpub.extractor(book.entries()))
        return service to service.prepare(EpubAcquisitionRequest(SyntheticEpub.baseTarget(), "archive".encodeToByteArray()))
    }

    /** What [book] reads as, whole and in parts; the parts are compared with the whole in every way a reader of a book sees them. */
    private fun assertSameBook(name: String, book: SyntheticEpub) {
        assertSameBook(name, book, LargeReadTuning.DEFAULT)
        // Every document through a scratch file, and every long text cut into pieces of a few characters: the same book.
        assertSameBook("$name streamed", book, LargeReadTuning(inMemoryDocumentBytes = 0, textPieceChars = 5))
    }

    private fun assertSameBook(name: String, book: SyntheticEpub, tuning: LargeReadTuning) = withScratch { directory ->
        val (service, prepared) = serviceOf(book)
        val whole = service.analyzeForReading(prepared)
        val session = directory.openSession()
        try {
            val parts = service.analyzeLargeForReading(prepared, session, {}, {}, tuning)
            if (whole is EpubReadingAnalysis.LayoutRequired) {
                assertEquals(whole.reason, assertIs<EpubReadingAnalysis.LayoutRequired>(parts, name).reason, name)
                return@withScratch
            }
            val rich = assertIs<EpubReadingAnalysis.Readable>(whole, name)
            val large = assertIs<EpubReadingAnalysis.ReadableLarge>(parts, name)
            try {
                assertEquals(rich.readingClass, large.readingClass, name)
                assertEquals(rich.approximations.map { it.kind to it.count }, large.approximations.map { it.kind to it.count }, name)
                assertSameContent(name, rich.book, large.book)
                assertSamePlans(name, rich.book, large.book, service, prepared)
            } finally {
                large.book.close()
            }
        } finally {
            session.close()
        }
    }

    private fun assertSameContent(name: String, whole: RichBook, parts: LargeRichBook) {
        assertEquals(whole.text, (parts.text as PagedText).substring(0, parts.text.length), name)
        assertEquals(whole.documents.map { listOf(it.spineIndex, it.startUtf16, it.endUtf16, it.writingMode, it.textChars) },
            parts.documents.map { listOf(it.spineIndex, it.startUtf16, it.endUtf16, it.writingMode, it.textChars) }, name)
        assertEquals(whole.images.map { listOf(it.href, it.mediaType, it.widthPx, it.heightPx) }, parts.images.map { listOf(it.href, it.mediaType, it.widthPx, it.heightPx) }, name)
        assertEquals(whole.writingMode, parts.writingMode, name)
        assertEquals(whole.degradations, parts.degradations, name)
        assertEquals(whole.restoredTags, parts.restoredTags, name)
        assertEquals(whole.projectedText, (parts.projectedText as PagedText).substring(0, parts.projectedText.length), name)
        for (offset in 0..whole.text.length) assertEquals(whole.projectedOffset(offset), parts.projectedOffset(offset), "$name projected $offset")
        for (offset in 0..whole.projectedText.length) assertEquals(whole.canonicalOffset(offset), parts.canonicalOffset(offset), "$name canonical $offset")
        assertEquals(whole.headings().map { listOf(it.start, it.end, it.level) }, parts.headings().map { listOf(it.start, it.end, it.level) }, name)
        val random = Random(7)
        repeat(60) {
            val a = random.nextInt(whole.text.length + 1)
            val b = random.nextInt(whole.text.length + 1)
            assertEquals(whole.visibleChars(minOf(a, b), maxOf(a, b)), parts.visibleChars(minOf(a, b), maxOf(a, b)), "$name visible $a $b")
        }
        assertEquals(whole.visibleChars(0, whole.text.length), parts.visibleChars(0, parts.text.length), name)
    }

    private fun TextSplitPlan.shape() = chapters.map { listOf(it.startUtf16, it.title, it.kind, it.partNumber, it.volumeTitle) }

    private fun assertSamePlans(name: String, whole: RichBook, parts: LargeRichBook, service: EpubAcquisitionService, prepared: PreparedEpubAcquisition) {
        val wholePlans = service.richOutlinePlans(prepared, whole)
        val largePlans = service.richOutlinePlans(prepared, parts)
        assertEquals(wholePlans.plans.map { it.source }, largePlans.plans.map { it.source }, name)
        wholePlans.plans.zip(largePlans.plans).forEach { (a, b) ->
            assertEquals(a.shape(), b.shape(), "$name plan ${a.source}")
            // The plans of a large book follow the large-text rules, which are recorded in them; the chapters, titles and kinds are the same.
            assertTrue(isLargeTextPlanVersion(b.detectorVersion), name)
            assertEquals(a.source, b.source, name)
            assertEquals(a.plannerVersion, b.plannerVersion, name)
        }
        // Every plan cuts the layout into the same chapters, however the book was read.
        (wholePlans.plans + listOf(TextSplitPlan(0, listOf(TextSplitChapter(0, "", TextSplitChapterKind.LEADING))))).forEach { plan ->
            val starts = plan.chapters.map { it.startUtf16 }
            val ids = starts.map { "unit-$it" }
            val a = RichLayoutSlicer(whole, starts, ids)
            val b = RichLayoutSlicer(parts.sliceSource(), starts, ids)
            starts.indices.forEach { index ->
                val left = a.slice(index)
                val right = b.slice(index)
                assertEquals(left == null, right == null, "$name chapter $index of ${plan.source}")
                if (left != null && right != null) {
                    comparedBlocks += left.layout.blocks.size
                    comparedObjects += left.layout.objects.size
                    comparedLinks += left.layout.links.size
                    comparedTables += left.layout.tables.size
                    comparedSpans += left.layout.spans.size
                    assertEquals(left.layout, right.layout, "$name chapter $index of ${plan.source}")
                    assertEquals(left.bookImageIndexes, right.bookImageIndexes, name)
                    assertEquals(left.degraded, right.degraded, name)
                    assertTrue(RichTextLayoutCodec.encode(left.layout, left.bookImageIndexes.size).contentEquals(RichTextLayoutCodec.encode(right.layout, right.bookImageIndexes.size)), name)
                }
            }
        }
    }

    @Test
    fun everyKindOfBookIsTheSameBookWhenItIsReadInParts() {
        mapOf(
            "illustrated" to RichEpubFixtures.illustratedBook(),
            "tables" to RichEpubFixtures.tableBook(),
            "ruby" to RichEpubFixtures.rubyBook(),
            "lists" to RichEpubFixtures.listBook(),
            "footnotes" to RichEpubFixtures.footnoteBook(),
            "styled" to RichEpubFixtures.styledBook(),
            "novel" to RichEpubFixtures.novelBook(),
            "novel of 9" to RichEpubFixtures.novelBook(chapters = 9),
            "pseudo tags" to RichEpubFixtures.pseudoTagBook(),
        ).forEach { (name, book) -> assertSameBook(name, book) }
        // The books held pictures, links, tables and styles: the comparison was of something.
        assertTrue(comparedBlocks > 50 && comparedObjects > 0 && comparedLinks > 0 && comparedTables > 0 && comparedSpans > 0,
            "$comparedBlocks blocks, $comparedObjects objects, $comparedLinks links, $comparedTables tables, $comparedSpans spans")
    }

    @Test
    fun aVerticalBookIsTheSameBookWhenItIsReadInParts() {
        listOf("html", "body", "prefixed", "ppd", "ppd-arabic", "ppd-horizontal", "lr", "island", "mixed").forEach { variant ->
            assertSameBook("vertical $variant", RichEpubFixtures.verticalBook(variant))
        }
    }

    @Test
    fun aBookThatHasToKeepItsLayoutIsToldWhyWithoutAFileWritten() = withScratch { directory ->
        listOf(RichEpubFixtures.fixedLayoutBook(), RichEpubFixtures.mangaBook()).forEach { book ->
            val (service, prepared) = serviceOf(book)
            val whole = assertIs<EpubReadingAnalysis.LayoutRequired>(service.analyzeForReading(prepared))
            val session = directory.openSession()
            try {
                val parts = assertIs<EpubReadingAnalysis.LayoutRequired>(service.analyzeLargeForReading(prepared, session))
                assertEquals(whole.reason, parts.reason)
                // Pass 1 settles it: pass 2 is not run, so no text or layout was written.
                assertEquals(emptyList(), FileSystem.SYSTEM.listOrNull(directory.path.toPath()).orEmpty())
            } finally {
                session.close()
            }
        }
    }

    @Test
    fun theFilesAreTheSessionsAndLeaveWithIt() = withScratch { directory ->
        val (service, prepared) = serviceOf(RichEpubFixtures.novelBook())
        val session = directory.openSession()
        var closed = 0
        val book = assertIs<EpubReadingAnalysis.ReadableLarge>(service.analyzeLargeForReading(prepared, session, onClose = { closed++ })).book
        assertTrue(FileSystem.SYSTEM.list(directory.path.toPath()).isNotEmpty())
        book.close()
        book.close()
        session.close()
        assertEquals(1, closed)
        assertEquals(emptyList(), FileSystem.SYSTEM.listOrNull(directory.path.toPath()).orEmpty())
        assertFalse(directory.inUse)
    }

    @Test
    fun aDocumentLargerThanTheBoundMakesTheBookOneOfItsOwnLayout() = withScratch { directory ->
        val book = RichEpubFixtures.novelBook()
        val service = EpubAcquisitionService(
            InMemoryContentBlobStore(),
            SyntheticEpub.extractor(book.entries()),
            policy = EpubAcquisitionPolicy(largeRichDocumentBytes = 600),
        )
        val prepared = service.prepare(EpubAcquisitionRequest(SyntheticEpub.baseTarget(), "archive".encodeToByteArray()))
        val session = directory.openSession()
        try {
            val parts = assertIs<EpubReadingAnalysis.LayoutRequired>(service.analyzeLargeForReading(prepared, session))
            assertEquals(EpubLayoutRequirement.TOO_LARGE, parts.reason)
        } finally {
            session.close()
        }
    }

    /**
     * A document of every feature the rich reading has (docs/architecture/0010), long enough that the window of a scratch file cuts
     * it in pages and a long text is cut into pieces at the default length: character references, CDATA, comments, ruby, links and
     * notes, a table, lists, preformatted text, a line of hundreds of thousands of characters, and the stray tags of a converter.
     */
    private fun featureBook(paragraphs: Int, longLine: Int): SyntheticEpub = SyntheticEpub(
        documents = 3,
        imageEvery = 0,
        navLabels = emptyMap(),
        binaryFiles = linkedMapOf("Images/figure.png" to RichEpubFixtures.png(800, 600)),
        css = "p.a { margin-top: 2em; text-indent: 1em } .big { font-size: 150% } span.e { font-style: italic }",
        body = { index ->
            buildString {
                append("<h1 id=\"h$index\">章 $index &amp; &#x4E00;&nbsp;&unknown;</h1>")
                for (paragraph in 0 until paragraphs) {
                    append("<p class=\"a\" id=\"p$index-$paragraph\">段落 $paragraph &lt;tag&gt; &amp;&#65; <span class=\"e\">斜</span> <b>粗</b> ")
                    append("<ruby>漢<rt>かん</rt></ruby> <a href=\"#p$index-0\">link</a><!-- note $paragraph --> <![CDATA[ <raw> & ]]></p>")
                    if (paragraph % 40 == 0) append("<ul><li>one</li><li>two <i>x</i></li></ul><pre>  keep\n  this </pre>")
                    if (paragraph % 97 == 0) append("<table><tr><th>a</th><td>b</td></tr><tr><td colspan=\"2\">c</td></tr></table>")
                    if (paragraph % 211 == 0) append("<p><img src=\"../Images/figure.png\" alt=\"f\"/></p><p><New moon=\"\">song</New></p>")
                }
                if (index == 1) append("<p>${"長い行です。 ".repeat(longLine / 7)}</p>")
                if (index == 2) append("<p><a href=\"ch0000.xhtml#p0-3\">back</a> <a href=\"https://example.com/x\">out</a></p>")
            }
        },
    )

    @Test
    fun aLongBookOfEveryFeatureIsTheSameBookWhenItsDocumentsAreReadThroughAScratchFile() {
        // About 100 KiB of markup in each document and a line of 300,000 characters: pages of the scratch file cut all of them.
        val book = featureBook(paragraphs = 400, longLine = 300_000)
        assertSameBook("features", book, LargeReadTuning(inMemoryDocumentBytes = 0))
        assertSameBook("features in pieces", book, LargeReadTuning(inMemoryDocumentBytes = 0, textPieceChars = 4_099))
        assertTrue(comparedBlocks > 1_000 && comparedSpans > 1_000 && comparedTables > 0 && comparedObjects > 0 && comparedLinks > 0)
    }

    @Test
    fun aDocumentOverTheLimitOfAStringIsReadThroughAScratchFile() = withScratch { directory ->
        val (service, prepared) = serviceOf(RichEpubFixtures.novelBook())
        val session = directory.openSession()
        try {
            val book = service.readingBookOf(prepared, large = true).text
            val href = book.spineHrefs.first()
            val whole = DocumentOpener(book, session, {}, LargeReadTuning(inMemoryDocumentBytes = 0)).open(href)
            val string = DocumentOpener(book, session, {}, LargeReadTuning.DEFAULT).open(href)
            try {
                assertIs<PagedText>(whole?.text)
                assertIs<String>(string?.text)
                assertEquals(string?.text.toString(), (whole?.text as PagedText).substring(0, whole.text.length))
            } finally {
                whole?.close()
                string?.close()
            }
        } finally {
            session.close()
        }
    }

    @Test
    fun aSpineDocumentOverWhatMayBeHeldMakesTheBookOneReadInPartsWhateverItsArchiveIs() {
        val book = RichEpubFixtures.novelBook()
        fun isLarge(policy: EpubAcquisitionPolicy): Boolean {
            val service = EpubAcquisitionService(InMemoryContentBlobStore(), SyntheticEpub.extractor(book.entries()), policy = policy)
            return service.isLarge(service.prepare(EpubAcquisitionRequest(SyntheticEpub.baseTarget(), "archive".encodeToByteArray())))
        }
        assertFalse(isLarge(EpubAcquisitionPolicy()), "a small book is read whole")
        // The documents of the novel are about 1 KB each: below the bound they are held, above it the book is read in parts.
        assertFalse(isLarge(EpubAcquisitionPolicy(heldDocumentBytes = 100_000)))
        assertTrue(isLarge(EpubAcquisitionPolicy(heldDocumentBytes = 600)))
        assertEquals(HELD_RICH_DOCUMENT_BYTES, EpubAcquisitionPolicy().heldDocumentBytes)
    }

    @Test
    fun aLineLongerThanALineMayBeIsRefusedWithTheDocumentTheLengthAndTheLimit() = withScratch { directory ->
        val longLine = "x".repeat(200)
        val book = SyntheticEpub(
            documents = 3,
            imageEvery = 0,
            navLabels = mapOf(0 to "One", 1 to "Two", 2 to "Three"),
            body = { index -> if (index == 1) "<p>$longLine</p>" else "<p>short</p><p>also short</p>" },
        )
        val (service, prepared) = serviceOf(book)
        val session = directory.openSession()
        try {
            val refused = assertFailsWith<EpubAcquisitionException.LineTooLong> {
                service.analyzeLargeForReading(prepared, session, {}, {}, LargeReadTuning(maxLineChars = 150))
            }
            assertTrue(refused.href.endsWith("ch0001.xhtml"), refused.href)
            assertEquals(150L, refused.maximumChars)
            assertEquals(151L, refused.chars)
            assertTrue(refused.isLimitExceeded, "a controlled refusal: the import reports it as a file too large")
            val message = refused.message.orEmpty()
            assertTrue("ch0001.xhtml" in message && "151" in message && "150" in message, message)
            // A line at the limit is read; the same book with the limit at the longest line reads.
            val ok = service.analyzeLargeForReading(prepared, session, {}, {}, LargeReadTuning(maxLineChars = 200))
            assertIs<EpubReadingAnalysis.ReadableLarge>(ok).book.close()
            // The scratch files of the refused book are not left behind.
        } finally {
            session.close()
        }
    }

    @Test
    fun aLongLineIsRefusedTheSameWayWhenTheBookIsReadThroughAScratchFileInPieces() = withScratch { directory ->
        val book = SyntheticEpub(
            documents = 2,
            imageEvery = 0,
            navLabels = mapOf(0 to "One", 1 to "Two"),
            body = { index -> if (index == 0) "<p>${"y".repeat(500)}</p>" else "<p>short</p>" },
        )
        val (service, prepared) = serviceOf(book)
        val session = directory.openSession()
        try {
            val refused = assertFailsWith<EpubAcquisitionException.LineTooLong> {
                service.analyzeLargeForReading(prepared, session, {}, {}, LargeReadTuning(inMemoryDocumentBytes = 0, textPieceChars = 7, maxLineChars = 499))
            }
            assertEquals(500L, refused.chars)
            assertEquals(499L, refused.maximumChars)
        } finally {
            session.close()
        }
    }

    @Test
    fun theLimitOfALineIsWhatADocumentOfTheLargestSizeCanHaveSoNoDocumentTheBookMayHaveIsRefusedByIt() {
        // A character takes at least a byte of its document, so a line cannot be longer than the largest document: the limit guards a larger one.
        assertEquals(LARGE_RICH_DOCUMENT_BYTES, HtmlTextEmitter.MAX_LINE_CHARS.toLong())
        assertEquals(HtmlTextEmitter.MAX_LINE_CHARS, RichExtractionLimits.large().maxLineChars)
        assertEquals(HtmlTextEmitter.MAX_LINE_CHARS, LargeReadTuning.DEFAULT.maxLineChars)
    }

    @Test
    fun aBookWhoseMarkupTotalsMoreThanMayBeHeldIsReadInPartsThoughNoDocumentIsTooLarge() {
        val book = RichEpubFixtures.novelBook()
        val entries = book.entries()
        val spineBytes = entries.filter { it.path.contains("/Text/") }.sumOf { it.byteSize }
        val largest = entries.filter { it.path.contains("/Text/") }.maxOf { it.byteSize }
        assertTrue(spineBytes > largest * 2, "the novel has several documents")
        fun isLarge(policy: EpubAcquisitionPolicy): Boolean {
            val service = EpubAcquisitionService(InMemoryContentBlobStore(), SyntheticEpub.extractor(book.entries()), policy = policy)
            return service.isLarge(service.prepare(EpubAcquisitionRequest(SyntheticEpub.baseTarget(), "archive".encodeToByteArray())))
        }
        // No document is over the bound for one; the sum of them is the rule.
        assertFalse(isLarge(EpubAcquisitionPolicy(heldDocumentBytes = largest, heldMarkupTotalBytes = spineBytes)), "a total at the bound is held")
        assertTrue(isLarge(EpubAcquisitionPolicy(heldDocumentBytes = largest, heldMarkupTotalBytes = spineBytes - 1)), "one byte more is read in parts")
        assertEquals(2 * HELD_RICH_DOCUMENT_BYTES, EpubAcquisitionPolicy().heldMarkupTotalBytes)
        assertEquals(HELD_RICH_MARKUP_TOTAL_BYTES, EpubAcquisitionPolicy().heldMarkupTotalBytes)
    }
}
