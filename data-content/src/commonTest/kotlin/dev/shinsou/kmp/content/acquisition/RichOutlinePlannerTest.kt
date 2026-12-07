package dev.shinsou.kmp.content.acquisition

import dev.shinsou.kmp.content.blob.InMemoryContentBlobStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Planning the chapters of a rich book (docs/architecture/0010 stage R3): navigation, then headings, then the detector. */
class RichOutlinePlannerTest {
    private fun plansOf(book: SyntheticEpub): Pair<RichBook, RichOutlinePlans> {
        val service = EpubAcquisitionService(InMemoryContentBlobStore(), SyntheticEpub.extractor(book.entries()))
        val prepared = service.prepare(EpubAcquisitionRequest(SyntheticEpub.baseTarget(), "archive".encodeToByteArray()))
        val rich = assertIs<EpubReadingAnalysis.Readable>(service.analyzeForReading(prepared)).book
        return rich to service.richOutlinePlans(prepared, rich)
    }

    private fun prose(chars: Int, seed: String = "他走在回家的路上，想著今天發生的事情。") =
        (1..chars / seed.length + 1).joinToString("") { "<p>$seed</p>" }

    private fun TextSplitPlan.titles() = chapters.map { it.title }

    @Test
    fun theNavigationIsTheDefaultWhenItCutsTheBook() {
        val (book, plans) = plansOf(
            SyntheticEpub(documents = 5, imageEvery = 0, body = { "<h1>H$it</h1>${prose(1_500)}" }),
        )
        val plan = plans.defaultPlan
        assertEquals(TextSplitPlanSource.NAVIGATION, plan.source)
        assertEquals(RICH_OUTLINE_PLANNER_VERSION, plan.plannerVersion)
        assertEquals((1..5).map { "Chapter $it" }, plan.titles())
        assertEquals(0, plan.chapters.first().startUtf16)
        plan.validateAgainst(book.text)
        // The headings and the detector are other ways to cut it, offered after the navigation.
        assertEquals(
            listOf(TextSplitPlanSource.NAVIGATION, TextSplitPlanSource.HEADINGS, TextSplitPlanSource.DETECTOR),
            plans.plans.map { it.source },
        )
        assertEquals((0 until 5).map { "H$it" }, plans.planFor(TextSplitPlanSource.HEADINGS)!!.titles())
        assertEquals(TextSplitPlanSource.DETECTOR, plans.planFor(TextSplitPlanSource.DETECTOR)!!.source)
    }

    @Test
    fun theSourceAndTheVersionAreOnlyWrittenForPlansThatAreNotTheDetectors() {
        val (_, plans) = plansOf(SyntheticEpub(documents = 3, imageEvery = 0, body = { "<h1>H$it</h1>${prose(1_500)}" }))
        val navigation = plans.defaultPlan.canonicalJson()
        assertTrue("\"source\":\"NAVIGATION\",\"plannerVersion\":1" in navigation, navigation)
        assertEquals(plans.defaultPlan, TextSplitPlan.fromCanonicalJson(navigation))
        // A TXT or plain-text plan keeps the JSON, and so the digest and import id, it always had.
        val detector = TextSplitPlan(1, listOf(TextSplitChapter(0, "", TextSplitChapterKind.LEADING)))
        assertEquals("{\"detectorVersion\":1,\"chapters\":[{\"startUtf16\":0,\"title\":\"\",\"kind\":\"LEADING\"}],\"userAdjusted\":false}", detector.canonicalJson())
        assertFalse("source" in plans.planFor(TextSplitPlanSource.DETECTOR)!!.canonicalJson())
        assertNotNull(TextSplitPlan.fromCanonicalJson(detector.canonicalJson()).also { assertEquals(TextSplitPlanSource.DETECTOR, it.source) })
        assertFailsWith<IllegalArgumentException> { detector.copy(source = TextSplitPlanSource.HEADINGS) }
        assertFailsWith<IllegalArgumentException> { detector.copy(plannerVersion = 1) }
    }

    @Test
    fun theCanonicalPlanOfEachSourceIsFixed() {
        val (book, plans) = plansOf(SyntheticEpub(documents = 2, imageEvery = 0, body = { "<h1>H$it</h1>${prose(1_500)}" }))
        val second = book.text.indexOf("H1")
        // A document's start is where a chapter by the navigation starts: the blank line before its heading is its first.
        assertEquals('\n', book.text[second - 1])
        fun chapters(titles: List<String>, second: Int) = titles.zip(listOf(0, second)).joinToString(",", "[", "]") { (title, start) ->
            "{\"startUtf16\":$start,\"title\":\"$title\",\"kind\":\"HEADING\"}"
        }
        assertEquals(
            "{\"detectorVersion\":1,\"chapters\":${chapters(listOf("Chapter 1", "Chapter 2"), second - 1)},\"userAdjusted\":false,\"source\":\"NAVIGATION\",\"plannerVersion\":1}",
            plans.planFor(TextSplitPlanSource.NAVIGATION)!!.canonicalJson(),
        )
        assertEquals(
            "{\"detectorVersion\":1,\"chapters\":${chapters(listOf("H0", "H1"), second)},\"userAdjusted\":false,\"source\":\"HEADINGS\",\"plannerVersion\":1}",
            plans.planFor(TextSplitPlanSource.HEADINGS)!!.canonicalJson(),
        )
        assertFalse("source" in plans.planFor(TextSplitPlanSource.DETECTOR)!!.canonicalJson())
    }

    @Test
    fun aNavigationOfPartsAndChaptersCutsTheBookByItsChapters() {
        // Two parts, each a short title page with two chapters nested under it.
        val parts = setOf(0, 3)
        val (book, plans) = plansOf(
            SyntheticEpub(
                documents = 6,
                imageEvery = 0,
                navLabels = mapOf(0 to "第1部分", 1 to "第1章", 2 to "第2章", 3 to "第2部分", 4 to "第3章", 5 to "第4章"),
                navLevels = (0 until 6).filterNot { it in parts }.associateWith { 1 },
                body = { index -> if (index in parts) "<h1>部分</h1>" else "<h2>章$index</h2>${prose(3_000)}" },
            ),
        )
        val plan = plans.defaultPlan
        assertEquals(TextSplitPlanSource.NAVIGATION, plan.source)
        assertEquals(listOf("第1部分", "第1章", "第2章", "第2部分", "第3章", "第4章"), plan.titles())
        plan.validateAgainst(book.text)
    }

    @Test
    fun aNavigationWhoseNestedPointsAreShortSectionsCutsTheBookByItsTopLevel() {
        // Two chapters, each followed by two short sections nested under it.
        val chapters = setOf(0, 3)
        val (_, plans) = plansOf(
            SyntheticEpub(
                documents = 6,
                imageEvery = 0,
                navLabels = mapOf(0 to "第1章", 1 to "1.1", 2 to "1.2", 3 to "第2章", 4 to "2.1", 5 to "2.2"),
                navLevels = (0 until 6).filterNot { it in chapters }.associateWith { 1 },
                body = { index -> if (index in chapters) "<h1>章$index</h1>${prose(3_000)}" else "<h2>節$index</h2>${prose(600)}" },
            ),
        )
        assertEquals(listOf("第1章", "第2章"), plans.defaultPlan.titles())
        assertEquals(TextSplitPlanSource.NAVIGATION, plans.defaultPlan.source)
    }

    @Test
    fun theHeadingsOfABookOfPartsCutItByItsChapters() {
        val (_, plans) = plansOf(
            SyntheticEpub(
                documents = 6,
                imageEvery = 0,
                navLabels = emptyMap(),
                body = { index -> if (index % 3 == 0) "<h1>第${index / 3 + 1}部分</h1>" else "<h2>第${index}章</h2>${prose(3_000)}" },
            ),
        )
        val plan = plans.defaultPlan
        assertEquals(TextSplitPlanSource.HEADINGS, plan.source)
        assertEquals(listOf("第1部分", "第1章", "第2章", "第2部分", "第4章", "第5章"), plan.titles())
    }

    @Test
    fun aNavigationPointInsideADocumentStartsItsChapterAtTheLineOfItsAnchor() {
        val (book, plans) = plansOf(
            SyntheticEpub(
                documents = 3,
                imageEvery = 0,
                navLabels = mapOf(0 to "One"),
                navAnchors = listOf(1 to "Two", 2 to "Three"),
                body = { index -> if (index == 0) prose(400) else prose(300) + "<p id=\"part\">第二部分的開始</p>" + prose(300) },
            ),
        )
        val plan = assertNotNull(plans.planFor(TextSplitPlanSource.NAVIGATION))
        assertEquals(listOf("One", "Two", "Three"), plan.titles())
        // "Two" starts at the paragraph with the anchor in the document, not at the start of the document.
        val twoStart = plan.chapters[1].startUtf16
        assertTrue(book.text.startsWith("第二部分的開始", twoStart), book.text.substring(twoStart, twoStart + 10))
        assertTrue(twoStart == 0 || book.text[twoStart - 1] == '\n')
        plan.validateAgainst(book.text)
    }

    @Test
    fun aNavigationWithATargetThatCannotBeFoundIsNoPlan() {
        val (_, plans) = plansOf(
            SyntheticEpub(documents = 3, imageEvery = 0, navLabels = mapOf(0 to "One"), navAnchors = listOf(1 to "Two"), body = { prose(1_500) }),
        )
        assertNull(plans.planFor(TextSplitPlanSource.NAVIGATION))
        assertTrue(plans.plans.isNotEmpty())
    }

    @Test
    fun aNavigationOfMostlyShortChaptersIsNoPlan() {
        val (_, plans) = plansOf(SyntheticEpub(documents = 6, imageEvery = 0, body = { "<p>短短的一章</p>" }))
        assertNull(plans.planFor(TextSplitPlanSource.NAVIGATION))
        assertNull(plans.planFor(TextSplitPlanSource.HEADINGS))
        assertEquals(TextSplitPlanSource.DETECTOR, plans.defaultPlan.source)
    }

    @Test
    fun theHeadingsCutABookWithoutANavigationAtTheHighestLevelThatGivesChapters() {
        val (_, plans) = plansOf(
            SyntheticEpub(
                documents = 4,
                imageEvery = 0,
                navLabels = emptyMap(),
                body = { "<h1>第${it + 1}章</h1>" + (1..3).joinToString("") { part -> "<h2>節$part</h2>${prose(500)}" } },
            ),
        )
        val plan = plans.defaultPlan
        assertEquals(TextSplitPlanSource.HEADINGS, plan.source)
        // h1 alone gives four chapters of about 1,500 characters; h1 and h2 together would give sections too short.
        assertEquals((1..4).map { "第${it}章" }, plan.titles())
    }

    @Test
    fun headingsThatCutOnlyShortChaptersAreNoPlan() {
        val (_, plans) = plansOf(
            SyntheticEpub(documents = 4, imageEvery = 0, navLabels = emptyMap(), body = { "<h1>第${it + 1}章</h1>${prose(300)}" }),
        )
        assertNull(plans.planFor(TextSplitPlanSource.HEADINGS))
        assertEquals(TextSplitPlanSource.DETECTOR, plans.defaultPlan.source)
    }

    @Test
    fun theTitlePagePictureOfAChapterBelongsToTheChapterItIntroduces() {
        val (book, plans) = plansOf(
            SyntheticEpub(
                documents = 3,
                imageEvery = 0,
                binaryFiles = linkedMapOf("Images/plate.png" to RichEpubFixtures.png(900, 600)),
                body = { index ->
                    val plate = if (index == 1) "<div><img src=\"../Images/plate.png\" alt=\"plate\"/></div>" else ""
                    "$plate<h1>第${index + 1}章</h1>${prose(1_500)}"
                },
            ),
        )
        for (source in listOf(TextSplitPlanSource.NAVIGATION, TextSplitPlanSource.HEADINGS, TextSplitPlanSource.DETECTOR)) {
            val plan = assertNotNull(plans.planFor(source), source.name)
            assertEquals(3, plan.chapters.size, source.name)
            val second = plan.chapters[1].startUtf16
            assertEquals('￼', book.text[second], "the plate starts the second chapter ($source)")
            assertTrue(book.text.substring(plan.chapters[0].startUtf16, second).none { it == '￼' }, source.name)
            plan.validateAgainst(book.text)
        }
    }

    @Test
    fun aPictureInTheMiddleOfAChapterDoesNotMoveItsStart() {
        val (book, plans) = plansOf(
            SyntheticEpub(
                documents = 3,
                imageEvery = 0,
                binaryFiles = linkedMapOf("Images/plate.png" to RichEpubFixtures.png(900, 600)),
                body = { index ->
                    val picture = if (index == 0) "<div><img src=\"../Images/plate.png\"/></div><p>在前一章的結尾</p>" else ""
                    "$picture<h1>第${index + 1}章</h1>${prose(1_500)}"
                },
            ),
        )
        val plan = assertNotNull(plans.planFor(TextSplitPlanSource.HEADINGS))
        // The heading follows text of its document, so its start stays at the heading and the picture and the text are a leading chapter.
        assertEquals(TextSplitChapterKind.LEADING, plan.chapters[0].kind)
        assertTrue(book.text.startsWith("第1章", plan.chapters[1].startUtf16))
        assertTrue(book.text.startsWith("第2章", plan.chapters[2].startUtf16))
    }

    @Test
    fun theSamePlansComeOutOfTheSameBookEveryTime() {
        val book = { SyntheticEpub(documents = 4, imageEvery = 0, body = { "<h1>H$it</h1>${prose(1_500)}" }) }
        val first = plansOf(book()).second
        val second = plansOf(book()).second
        assertEquals(first.plans.map { it.digest() }, second.plans.map { it.digest() })
        assertEquals(first.plans.map { it.splitImportId("epub-rich-v1:x") }, second.plans.map { it.splitImportId("epub-rich-v1:x") })
        // Another source is another plan, so another title.
        assertEquals(first.plans.size, first.plans.map { it.digest() }.distinct().size)
    }
}
