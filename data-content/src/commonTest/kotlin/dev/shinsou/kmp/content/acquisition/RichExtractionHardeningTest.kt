package dev.shinsou.kmp.content.acquisition

import dev.shinsou.kmp.content.blob.InMemoryContentBlobStore
import dev.shinsou.kmp.domain.content.RichBlock
import dev.shinsou.kmp.domain.content.RichBlockKind
import dev.shinsou.kmp.domain.content.RichSpanKind
import dev.shinsou.kmp.domain.content.RichTextLayoutCodec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Hostile or odd markup must make a book at worst plainer, never fail it (docs/architecture/0010 section 3.2). */
class RichExtractionHardeningTest {
    private fun div(name: String = "div") = CssElement(name, null, emptyList())

    private fun prose(chars: Int, seed: String = "他走在回家的路上，想著今天發生的事情。") =
        (1..chars / seed.length + 1).joinToString("") { "<p>$seed</p>" }

    // ---- CSS matching ----

    @Test
    fun aDescendantSelectorThatCannotMatchIsDecidedInPolynomialTime() {
        // `a div div ... div` against 40 nested divs has C(40, 19) ways to place the divs, and none is `a`.
        val selector = "a " + List(19) { "div" }.joinToString(" ")
        val index = CssRuleIndex(parseStylesheet("$selector{x:1}", 0).rules)
        val ancestors = List(40) { div() }
        assertTrue(index.declarationsFor(div(), ancestors).normal.isEmpty())
        // The same with the left end present is a match, and child combinators in the middle still backtrack correctly.
        val matching = CssRuleIndex(parseStylesheet("a ${List(19) { "div" }.joinToString(" ")}{x:1}", 0).rules)
        assertEquals(1, matching.declarationsFor(div(), listOf(div("a")) + ancestors).normal.size)
        val child = CssRuleIndex(parseStylesheet("a > b c{x:1}", 0).rules)
        // `a > b c`: the nearest b is under x, not a, but the outer b is under a, so it matches after backtracking.
        assertEquals(1, child.declarationsFor(div("c"), listOf(div("a"), div("b"), div("x"), div("b"))).normal.size)
        assertTrue(child.declarationsFor(div("c"), listOf(div("a"), div("x"), div("b"))).normal.isEmpty())
    }

    @Test
    fun aDocumentNestedTenThousandDeepIsReadWithoutOverflowAndKeepsItsText() {
        val depth = 5_000
        val book = richOf(
            "<div>".repeat(depth) + "<p>deep text</p>" + "</div>".repeat(depth) + "<p>after</p>",
            css = "div div div div div div div div div div div div div div div div div div div div p{font-weight:bold}",
        )
        assertEquals(listOf("deep text", "after"), book.lines())
    }

    @Test
    fun theStylesOfNestingDeepEnoughForAnAncestorChainStillApplyBelowTheLimit() {
        val book = richOf("<div class=\"w\"><div><div><p>x</p></div></div></div>", css = ".w p{text-align:center}")
        assertEquals(listOf("x"), book.lines())
        assertEquals(dev.shinsou.kmp.domain.content.RichAlign.CENTER, book.layout.blocks.single().align)
    }

    // ---- Scales ----

    @Test
    fun nestedSmallAndBigKeepTheirScaleInRange() {
        val smalls = richOf("<p>" + "<small>".repeat(40) + "x" + "</small>".repeat(40) + "</p>")
        val bigs = richOf("<p>" + "<big>".repeat(50) + "x" + "</big>".repeat(50) + "</p>")
        listOf(smalls, bigs).forEach { book ->
            book.layout.spans.filter { it.kind == RichSpanKind.SMALL }.forEach {
                assertTrue(it.scaleSteps in RichBlock.MIN_FONT_SCALE_STEPS..RichBlock.MAX_FONT_SCALE_STEPS)
            }
            assertTrue(book.layout.blocks.all { it.fontScaleSteps in RichBlock.MIN_FONT_SCALE_STEPS..RichBlock.MAX_FONT_SCALE_STEPS })
        }
        assertEquals(listOf("x"), smalls.lines())
        assertEquals(listOf("x"), bigs.lines())
    }

    @Test
    fun nestedSmallerAndLargerFontSizesKeepTheirScaleInRange() {
        val smaller = "<span style=\"font-size:smaller\">"
        val larger = "<span style=\"font-size:larger\">"
        val book = richOf("<p>${smaller.repeat(60)}x${"</span>".repeat(60)}</p><p>${larger.repeat(60)}y${"</span>".repeat(60)}</p>")
        assertEquals(listOf("x", "y"), book.lines())
        // A document whose body is as small as it gets still has a base the blocks divide by.
        val tiny = richOf("<p>t</p>", css = "body{font-size:0.01px}p{margin:0}")
        assertEquals(listOf("t"), tiny.lines())
    }

    // ---- Tables ----

    @Test
    fun aSecondTableWithoutRowsKeepsItsCellsOutOfTheFirst() {
        val book = richOf("<table><td>A</td></table><p>x</p><table><td>B</td></table>")
        assertEquals(2, book.layout.tables.size)
        assertEquals(listOf("A"), book.layout.tables[0].rows.flatten().map { book.textOf(book.layout.blocks[it.block]) })
        assertEquals(listOf("B"), book.layout.tables[1].rows.flatten().map { book.textOf(book.layout.blocks[it.block]) })
        assertTrue(book.layout.blocks.any { it.kind == RichBlockKind.PARAGRAPH })
    }

    @Test
    fun aSelfClosingTableLeavesNoTableStateBehind() {
        val book = richOf("<table/><table><tr><td>A</td><td>B</td></tr></table><p>after</p>")
        assertEquals(1, book.layout.tables.size)
        assertEquals(listOf(2), book.layout.tables.single().rows.map { it.size })
        assertEquals("after", book.lines().last())
    }

    // ---- Limits of the layout ----

    @Test
    fun aReadingLongerThanALayoutHoldsIsCutAtACharacterAndKeepsTheBook() {
        val tooLong = "あ".repeat(400) + "😀".repeat(200)
        val book = richOf("<p><ruby>漢<rt>$tooLong</rt></ruby>字</p><p><ruby>字<rt>${"x".repeat(511)}😀</rt></ruby></p>")
        val readings = book.layout.spans.filter { it.kind == RichSpanKind.RUBY }.map { it.text!! }
        assertTrue(readings.isNotEmpty() && readings.all { it.length <= RichTextLayoutCodec.MAX_SPAN_TEXT_CHARS })
        // The pair of the emoji is whole or left out, never half.
        readings.forEach { reading -> assertTrue(reading.isEmpty() || !reading.last().isHighSurrogate()) }
    }

    @Test
    fun anAnchorTooLongForALayoutIsLeftOutWithTheLinksToIt() {
        val id = "a".repeat(600)
        val book = richOf("<p id=\"$id\">target</p><p><a href=\"#$id\">to it</a> and <a href=\"#ok\">to ok</a></p><p id=\"ok\">ok</p>")
        assertTrue(book.layout.anchors.all { it.id.length <= RichTextLayoutCodec.MAX_ANCHOR_ID_CHARS })
        assertEquals(1, book.layout.anchors.size)
        assertEquals(1, book.layout.links.size)
        assertEquals(listOf("to ok"), book.spanTexts(RichSpanKind.LINK))
    }

    @Test
    fun listsAndQuotesNestedDeeperThanALayoutHoldsAreClamped() {
        val lists = richOf("<ul>".repeat(100) + "<li>item</li>" + "</ul>".repeat(100))
        val quotes = richOf("<blockquote>".repeat(100) + "<p>quoted</p>" + "</blockquote>".repeat(100))
        assertEquals(RichTextLayoutCodec.MAX_BLOCK_LEVEL, lists.layout.blocks.single { it.kind == RichBlockKind.LIST_ITEM }.level)
        assertEquals(RichTextLayoutCodec.MAX_BLOCK_LEVEL, quotes.layout.blocks.single { it.kind == RichBlockKind.QUOTE }.level)
    }

    // ---- The outline ----

    private fun prepared(book: SyntheticEpub): Pair<EpubAcquisitionService, PreparedEpubAcquisition> {
        val service = EpubAcquisitionService(InMemoryContentBlobStore(), SyntheticEpub.extractor(book.entries()))
        return service to service.prepare(EpubAcquisitionRequest(SyntheticEpub.baseTarget(), "archive".encodeToByteArray()))
    }

    @Test
    fun aNavigationPointToAnEmptyLastDocumentStillMakesAValidPlan() {
        val book = SyntheticEpub(
            documents = 4,
            imageEvery = 0,
            navLabels = (0 until 4).associateWith { "Chapter ${it + 1}" },
            body = { if (it == 3) "" else "<h1>H$it</h1>${prose(1_500)}" },
        )
        val (service, prepared) = prepared(book)
        val rich = assertIs<EpubReadingAnalysis.Readable>(service.analyzeForReading(prepared)).book
        val plans = service.richOutlinePlans(prepared, rich)
        val plan = plans.defaultPlan
        assertEquals(TextSplitPlanSource.NAVIGATION, plan.source)
        assertEquals(3, plan.chapters.size)
        assertTrue(plan.chapters.all { it.startUtf16 < rich.text.length })
        plan.validateAgainst(rich.text)
        plans.plans.forEach { it.validateAgainst(rich.text) }
    }

    // ---- The reading judgement ----

    @Test
    fun aFlowingBookWithOnePrePaginatedCoverDocumentIsReadable() {
        val book = SyntheticEpub(
            documents = 4,
            imageEvery = 0,
            body = { "<h1>H$it</h1>${prose(1_500)}" },
            itemrefProperties = { if (it == 0) "rendition:layout-pre-paginated" else "" },
        )
        val (service, prepared) = prepared(book)
        assertIs<EpubReadingAnalysis.Readable>(service.analyzeForReading(prepared))
        // The plain-text judgement of the earlier stage still takes any fixed-layout document for a layout it cannot keep.
        val plain = assertIs<EpubTextAnalysis.Rich>(service.analyzePlainText(prepared))
        assertEquals(EpubTextRejection.FIXED_LAYOUT, plain.reason)
    }

    @Test
    fun aBookWhoseMostDocumentsArePrePaginatedStillNeedsItsLayout() {
        val book = SyntheticEpub(
            documents = 4,
            imageEvery = 0,
            body = { "<p>page</p>" },
            itemrefProperties = { if (it < 3) "rendition:layout-pre-paginated" else "" },
        )
        val (service, prepared) = prepared(book)
        val required = assertIs<EpubReadingAnalysis.LayoutRequired>(service.analyzeForReading(prepared))
        assertEquals(EpubLayoutRequirement.FIXED_LAYOUT, required.reason)
    }
}
