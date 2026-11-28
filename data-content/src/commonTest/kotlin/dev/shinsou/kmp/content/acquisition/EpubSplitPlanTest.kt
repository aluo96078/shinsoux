package dev.shinsou.kmp.content.acquisition

import dev.shinsou.kmp.content.blob.InMemoryContentBlobStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** How an EPUB is cut into chapters by its navigation (docs/architecture/0009 section 3.7). */
class EpubSplitPlanTest {
    private fun planOf(book: SyntheticEpub): EpubSplitPlan {
        val service = EpubAcquisitionService(InMemoryContentBlobStore(), SyntheticEpub.extractor(book.entries()))
        val prepared = service.prepare(EpubAcquisitionRequest(SyntheticEpub.baseTarget(), "archive".encodeToByteArray()))
        val sizes = prepared.previewRepresentation.documents.map { document ->
            book.entries().first { "OEBPS/${it.path.removePrefix("OEBPS/")}" == document.href }.byteSize
        }
        return EpubSplitPlan.fromPackage(prepared.metadata, sizes)
    }

    private fun EpubSplitPlan.ranges() = chapters.map { it.firstSpineIndex..it.lastSpineIndexInclusive }

    @Test
    fun theNavigationPointsStartChaptersThatCoverTheWholeSpine() {
        val plan = planOf(SyntheticEpub(documents = 6, navLabels = mapOf(0 to "One", 2 to "Two", 4 to "Three")))

        assertEquals(listOf(0..1, 2..3, 4..5), plan.ranges())
        assertEquals(listOf("One", "Two", "Three"), plan.chapters.map { it.title })
        assertTrue(plan.chapters.all { it.kind == TextSplitChapterKind.HEADING })
        assertEquals(6, plan.spineSize)
    }

    @Test
    fun documentsBeforeTheFirstPointMakeALeadingChapter() {
        val plan = planOf(SyntheticEpub(documents = 5, navLabels = mapOf(2 to "Start", 3 to "Next")))

        assertEquals(listOf(0..1, 2..2, 3..4), plan.ranges())
        assertEquals(TextSplitChapterKind.LEADING, plan.chapters.first().kind)
        assertEquals("", plan.chapters.first().title)
    }

    @Test
    fun nonLinearDocumentsStayWithTheChapterTheyFollowAndNeverStartOne() {
        // Document 1 is a non-linear note that the navigation also lists, and document 0 is a non-linear cover.
        val plan = planOf(
            SyntheticEpub(
                documents = 5,
                nonLinear = setOf(0, 2),
                navLabels = mapOf(1 to "One", 2 to "Notes", 3 to "Two"),
            ),
        )

        // The non-linear cover has no linear document before it, so it opens the first chapter; the notes follow chapter One.
        assertEquals(listOf(0..2, 3..4), plan.ranges())
        assertEquals(listOf("One", "Two"), plan.chapters.map { it.title })
    }

    @Test
    fun severalPointsIntoOneDocumentMakeOneChapterWithTheFirstLabel() {
        val plan = planOf(SyntheticEpub(documents = 4, navLabels = mapOf(0 to "A", 1 to "B", 3 to "C")))

        assertEquals(listOf(0..0, 1..2, 3..3), plan.ranges())
        // Further points into the middle of a document add no chapter, and the first label is the one kept.
        val sameDocument = planOf(
            SyntheticEpub(
                documents = 3,
                navLabels = mapOf(0 to "A", 2 to "B"),
                navAnchors = listOf(0 to "A again", 2 to "B again", 1 to "Middle"),
            ),
        )
        assertEquals(listOf("A", "Middle", "B"), sameDocument.chapters.map { it.title })
    }

    @Test
    fun theNcxIsUsedWhenThereIsNoNavigationDocument() {
        val plan = planOf(
            SyntheticEpub(documents = 4, navLabels = emptyMap(), ncxLabels = mapOf(0 to "N1", 2 to "N2")),
        )

        assertEquals(listOf(0..1, 2..3), plan.ranges())
        assertEquals(listOf("N1", "N2"), plan.chapters.map { it.title })
    }

    @Test
    fun theEpub3NavigationWinsOverTheNcxWhenItGivesChapters() {
        val plan = planOf(
            SyntheticEpub(
                documents = 4,
                navLabels = mapOf(0 to "Nav 1", 1 to "Nav 2"),
                ncxLabels = mapOf(0 to "N1", 2 to "N2"),
            ),
        )

        assertEquals(listOf("Nav 1", "Nav 2"), plan.chapters.map { it.title })
        assertEquals(listOf(0..0, 1..3), plan.ranges())
    }

    @Test
    fun aNestedNavigationUsesItsTopLevelWhenThatGivesChaptersAndEveryPointWhenItDoesNot() {
        // Parts of chapters: the top level is the three parts.
        val parts = planOf(
            SyntheticEpub(
                documents = 6,
                navLabels = mapOf(0 to "Part 1", 1 to "c1", 2 to "c2", 3 to "Part 2", 4 to "c3", 5 to "c4"),
                navLevels = mapOf(1 to 1, 2 to 1, 4 to 1, 5 to 1),
            ),
        )
        assertEquals(listOf("Part 1", "Part 2"), parts.chapters.map { it.title })
        assertEquals(listOf(0..2, 3..5), parts.ranges())

        // One book entry holding every chapter: the top level gives one chapter, so all the points are used.
        val wrapped = planOf(
            SyntheticEpub(
                documents = 4,
                navLabels = mapOf(0 to "The Book", 1 to "c1", 2 to "c2", 3 to "c3"),
                navLevels = mapOf(1 to 1, 2 to 1, 3 to 1),
            ),
        )
        assertEquals(listOf("The Book", "c1", "c2", "c3"), wrapped.chapters.map { it.title })
    }

    @Test
    fun withoutNavigationEachSubstantialLinearDocumentIsAPartAndTinyOnesJoinTheNext() {
        val parts = planOf(SyntheticEpub(documents = 4, navLabels = emptyMap()))

        assertEquals(listOf(0..0, 1..1, 2..2, 3..3), parts.ranges())
        assertTrue(parts.chapters.all { it.kind == TextSplitChapterKind.PART && it.title.isEmpty() })
        assertEquals(listOf(1, 2, 3, 4), parts.chapters.map { it.partNumber })

        // Documents that are fragments are not chapters of their own: they gather up to a substantial part.
        val tiny = planOf(SyntheticEpub(documents = 6, navLabels = emptyMap(), body = { "<p>x</p>" }))
        assertEquals(1, tiny.chapters.size)
    }

    @Test
    fun partsOfAnEnormousBookAreNumberedAgainWithoutGapsWhenJoined() {
        val spine = MAX_TEXT_SPLIT_CHAPTERS * 2 + 500
        val parts = List(spine) { EpubSplitChapter(it, it, "", TextSplitChapterKind.PART, partNumber = it + 1) }

        val thinned = EpubSplitPlan.thinned(parts, spine)

        assertTrue(thinned.size <= MAX_TEXT_SPLIT_CHAPTERS)
        assertEquals((1..thinned.size).toList(), thinned.map { it.partNumber })
        assertEquals(spine - 1, thinned.last().lastSpineIndexInclusive)
        // Headings carry no part number and are left as they are.
        val headings = List(spine) { EpubSplitChapter(it, it, "H$it", TextSplitChapterKind.HEADING) }
        assertTrue(EpubSplitPlan.thinned(headings, spine).all { it.partNumber == null })
    }

    @Test
    fun aBookThatCannotBeCutStaysOneChapter() {
        assertEquals(1, planOf(SyntheticEpub(documents = 1)).chapters.size)
        // Two linear documents and no navigation: not enough to cut.
        assertEquals(1, planOf(SyntheticEpub(documents = 2, navLabels = emptyMap())).chapters.size)
        // One point into the only linear document: one chapter.
        val single = planOf(SyntheticEpub(documents = 3, nonLinear = setOf(1, 2), navLabels = mapOf(0 to "Only")))
        assertEquals(1, single.chapters.size)
        assertEquals(3, single.spineSize)
        assertEquals("local-epub:sha256:x", single.splitImportId("local-epub:sha256:x"))
    }

    @Test
    fun theImportIdOfASplitIncludesThePlanAndIsStable() {
        val plan = planOf(SyntheticEpub(documents = 3))
        val again = planOf(SyntheticEpub(documents = 3))
        val other = planOf(SyntheticEpub(documents = 3, navLabels = mapOf(0 to "A", 2 to "Different")))

        assertEquals(plan, again)
        assertEquals(plan.splitImportId("base"), again.splitImportId("base"))
        assertNotEquals(plan.splitImportId("base"), other.splitImportId("base"))
        assertTrue(plan.splitImportId("base").startsWith("base#epub-split-v1:"))
        assertEquals("base", EpubSplitPlan.baseImportId(plan.splitImportId("base")))
        assertEquals(plan, EpubSplitPlan.fromCanonicalJson(plan.canonicalJson()))
        // The marker is not the text split's, so the two never take each other's ids apart.
        assertEquals("base#epub-split-v1:x", TextSplitPlan.baseImportId("base#epub-split-v1:x"))
    }

    @Test
    fun aPlanMustTileTheSpineAndMergingHalvesIt() {
        assertFailsWith<IllegalArgumentException> {
            EpubSplitPlan(1, listOf(EpubSplitChapter(0, 1, "a"), EpubSplitChapter(3, 4, "b")))
        }
        assertFailsWith<IllegalArgumentException> { EpubSplitPlan(1, listOf(EpubSplitChapter(1, 2, "a"))) }
        val plan = planOf(SyntheticEpub(documents = 5))
        assertFailsWith<IllegalArgumentException> { plan.validateAgainst(6) }

        val merged = plan.mergedPairs()
        assertEquals(3, merged.chapters.size)
        assertEquals(listOf(0..1, 2..3, 4..4), merged.ranges())
        assertEquals(listOf("Chapter 1", "Chapter 3", "Chapter 5"), merged.chapters.map { it.title })
        assertEquals(EpubSplitPlan.single(4), EpubSplitPlan.single(4).mergedPairs())
    }
}
