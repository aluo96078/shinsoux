package dev.shinsou.kmp.ui.reader

import dev.shinsou.kmp.content.acquisition.TextOutline
import dev.shinsou.kmp.content.acquisition.TextOutlineEntry
import dev.shinsou.kmp.content.acquisition.TextOutlineEntrySource
import dev.shinsou.kmp.content.acquisition.TextOutlineLevel
import dev.shinsou.kmp.content.acquisition.detectTextOutline
import dev.shinsou.kmp.domain.content.BlobRef
import dev.shinsou.kmp.domain.content.ContentRepresentation
import dev.shinsou.kmp.domain.content.EpubPackage
import dev.shinsou.kmp.domain.content.EpubPackageNavigationDocument
import dev.shinsou.kmp.domain.content.EpubPackageNavigationKind
import dev.shinsou.kmp.domain.content.EpubPackageNavigationPoint
import dev.shinsou.kmp.domain.content.EpubResource
import dev.shinsou.kmp.domain.content.EpubSpineDocument
import dev.shinsou.kmp.domain.content.ResourceRef
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ReaderTocTest {
    private fun entry(
        start: Int,
        end: Int,
        title: String,
        source: TextOutlineEntrySource = TextOutlineEntrySource.HEADING,
        level: TextOutlineLevel = TextOutlineLevel.CHAPTER,
    ) = TextOutlineEntry(start, end, title, level, 1.0, source, emptySet())

    @Test
    fun anOutlineOfOneEntryOrNoneOffersNoTableOfContents() {
        assertTrue(textTocItems(TextOutline(emptyList(), 1)).isEmpty())
        assertTrue(textTocItems(TextOutline(listOf(entry(0, 10, "第一章")), 1)).isEmpty())
    }

    @Test
    fun headingLeadingAndVolumeEntriesKeepOrderLevelsAndTargets() {
        val items = textTocItems(
            TextOutline(
                listOf(
                    entry(0, 5, "", TextOutlineEntrySource.LEADING_TEXT),
                    entry(5, 20, "第一卷", level = TextOutlineLevel.VOLUME),
                    entry(20, 40, "第一章 起"),
                    entry(40, 60, "第二章 承"),
                ),
                1,
            ),
        )
        assertEquals(listOf(ReaderTocKind.LEADING, ReaderTocKind.HEADING, ReaderTocKind.HEADING, ReaderTocKind.HEADING), items.map { it.kind })
        assertEquals(listOf(null, "第一卷", "第一章 起", "第二章 承"), items.map { it.title })
        assertEquals(listOf(1, 0, 1, 1), items.map { it.level })
        assertEquals(listOf(0, 5, 20, 40), items.map { it.target.startPosition })
        assertEquals(items.size, items.map { it.id }.distinct().size)
        assertTrue(items.all { it.partNumber == null })
    }

    @Test
    fun sizeFallbackSectionsAreNumberedPartsFromOne() {
        val items = textTocItems(
            TextOutline(
                List(3) { index ->
                    entry(index * 100, index * 100 + 100, "", TextOutlineEntrySource.SIZE_FALLBACK)
                },
                1,
            ),
        )
        assertEquals(List(3) { ReaderTocKind.PART }, items.map { it.kind })
        assertEquals(listOf(1, 2, 3), items.map { it.partNumber })
        assertTrue(items.all { it.title == null })
    }

    @Test
    fun aDetectedOutlineBecomesItemsAtItsHeadingOffsets() {
        val body = "正文。".repeat(120)
        val text = "第一章 起\n\n$body\n\n第二章 承\n\n$body\n\n第三章 合\n\n$body\n"
        val items = textTocItems(detectTextOutline(text))
        assertEquals(listOf("第一章 起", "第二章 承", "第三章 合"), items.map { it.title })
        items.forEach { assertEquals(text.indexOf(it.title!!), it.target.startPosition) }
    }

    @Test
    fun currentIndexIsTheLastEntryStartingAtOrBeforeThePosition() {
        val items = textTocItems(
            TextOutline(listOf(entry(10, 20, "a"), entry(20, 30, "b"), entry(30, 40, "c")), 1),
        )
        assertNull(currentTocIndex(items, 5))
        assertNull(currentTocIndex(items, null))
        assertEquals(0, currentTocIndex(items, 10))
        assertEquals(0, currentTocIndex(items, 19))
        assertEquals(1, currentTocIndex(items, 20))
        assertEquals(2, currentTocIndex(items, 10_000))
    }

    @Test
    fun entriesSharingAStartHighlightTheFirstOfThem() {
        val items = epubTocItems(
            epub(
                documents = listOf("a", "b"),
                nav = listOf(
                    EpubPackageNavigationKind.EPUB3_NAV to listOf(point("A", "a"), point("B1", "b", "x"), point("B2", "b", "y")),
                ),
            ),
        )
        assertEquals(1, currentTocIndex(items, 1))
    }

    @Test
    fun epubItemsFollowTheSpineOrderAndKeepTheFirstFragment() {
        val items = epubTocItems(
            epub(
                documents = listOf("a", "b", "c"),
                nav = listOf(
                    EpubPackageNavigationKind.NCX to listOf(point("Old", "a"), point("Old 2", "b")),
                    EpubPackageNavigationKind.EPUB3_NAV to listOf(
                        point("Front", "a"),
                        point("Middle", "c", "sec-2"),
                        point("  Back  ", "b"),
                    ),
                ),
            ),
        )
        assertEquals(listOf("Front", "Back", "Middle"), items.map { it.title })
        assertEquals(
            listOf(
                ReaderTocTarget.SpineDocument(0, null),
                ReaderTocTarget.SpineDocument(1, null),
                ReaderTocTarget.SpineDocument(2, "sec-2"),
            ),
            items.map { it.target },
        )
        assertTrue(items.all { it.level == 1 && it.kind == ReaderTocKind.HEADING })
        assertEquals(items.size, items.map { it.id }.distinct().size)
    }

    @Test
    fun epubFallsBackToTheNcxAndSkipsPointsOutsideTheSpine() {
        val items = epubTocItems(
            epub(
                documents = listOf("a", "b"),
                nav = listOf(
                    EpubPackageNavigationKind.NCX to listOf(
                        point("One", "a"),
                        point("Cover image", "cover"),
                        point("", "a", "blank"),
                        point("Two", "b"),
                    ),
                ),
            ),
        )
        assertEquals(listOf("One", "Two"), items.map { it.title })
    }

    @Test
    fun epubWithoutEnoughNavigationOffersNoTableOfContents() {
        assertTrue(epubTocItems(epub(documents = listOf("a", "b"), nav = emptyList())).isEmpty())
        val single = epubTocItems(
            epub(documents = listOf("a", "b"), nav = listOf(EpubPackageNavigationKind.NCX to listOf(point("Only", "a")))),
        )
        assertTrue(single.isEmpty())
    }

    @Test
    fun epubPointsIntoOneSpineDocumentCollapseToTheFirstLabel() {
        val items = epubTocItems(
            epub(
                documents = listOf("a", "b"),
                nav = listOf(
                    EpubPackageNavigationKind.EPUB3_NAV to listOf(
                        point("Part one", "a", "p1"),
                        point("Part two", "a", "p2"),
                        point("Chapter B", "b"),
                        point("Chapter B, scene 2", "b", "s2"),
                    ),
                ),
            ),
        )
        assertEquals(listOf("Part one", "Chapter B"), items.map { it.title })
        assertEquals(listOf(0, 1), items.map { it.target.startPosition })
        assertEquals(items.size, items.map { it.id }.distinct().size)
    }

    @Test
    fun epubNavigationThatCollapsesToOneEntryFallsBackToTheNcx() {
        val oneEntryNav = epubTocItems(
            epub(
                documents = listOf("a", "b"),
                nav = listOf(
                    EpubPackageNavigationKind.EPUB3_NAV to listOf(point("Only", "a"), point("Only again", "a", "x")),
                    EpubPackageNavigationKind.NCX to listOf(point("One", "a"), point("Two", "b")),
                ),
            ),
        )
        assertEquals(listOf("One", "Two"), oneEntryNav.map { it.title })
        val oneUsable = epubTocItems(
            epub(
                documents = listOf("a", "b"),
                nav = listOf(
                    EpubPackageNavigationKind.EPUB3_NAV to listOf(point("Only", "a"), point("Cover image", "cover")),
                    EpubPackageNavigationKind.NCX to listOf(point("One", "a"), point("Two", "b")),
                ),
            ),
        )
        assertEquals(listOf("One", "Two"), oneUsable.map { it.title })
    }

    @Test
    fun epubCurrentIndexFollowsTheSpineIndex() {
        val items = epubTocItems(
            epub(
                documents = listOf("a", "b", "c"),
                nav = listOf(EpubPackageNavigationKind.NCX to listOf(point("A", "a"), point("C", "c"))),
            ),
        )
        assertEquals(0, currentTocIndex(items, 0))
        assertEquals(0, currentTocIndex(items, 1))
        assertEquals(1, currentTocIndex(items, 2))
    }

    @Test
    fun aPickKeepsItsTargetUntilALaterReportDiffersFromTheFirstOne() {
        val pick = TocJumpOverride(target = 100)
        // Nothing reported yet, or a report with no position: the pick stands.
        assertEquals(pick, nextTocJumpOverride(pick, null))
        assertEquals(100, tocHighlightPosition(pick, 40))
        // The first report is the landing page's start, before the heading: remembered, not shown.
        val landed = nextTocJumpOverride(pick, 90)
        assertEquals(TocJumpOverride(100, firstReported = 90), landed)
        assertEquals(100, tocHighlightPosition(landed, 90))
        // The same page reported again keeps it; another one clears it.
        assertEquals(landed, nextTocJumpOverride(landed, 90))
        assertNull(nextTocJumpOverride(landed, 190))
        assertEquals(190, tocHighlightPosition(null, 190))
        assertNull(nextTocJumpOverride(null, 5))
    }

    @Test
    fun aPickOfThePageAlreadyShownIsNotLandedByTheNextPageTurn() {
        // Reader at 60 (page start), target 100 on the same page: nothing is reported for the pick.
        val pick = TocJumpOverride(target = 100, previous = 60)
        // The page is reported again: still waiting.
        assertEquals(pick, nextTocJumpOverride(pick, 60))
        // A turn forward lands after the target: no landing page, the pick is dropped.
        assertNull(nextTocJumpOverride(pick, 160))
        // A turn back lands before where the reader was: not the landing page of a target after it.
        assertNull(nextTocJumpOverride(pick, 10))
        // A page between where the reader was and the target is the landing page of a forward pick.
        assertEquals(TocJumpOverride(100, firstReported = 80, previous = 60), nextTocJumpOverride(pick, 80))
    }

    @Test
    fun aBackwardPickLandsAtOrBeforeTheTargetWhateverItsDistance() {
        val pick = TocJumpOverride(target = 100, previous = 500)
        assertEquals(TocJumpOverride(100, firstReported = 90, previous = 500), nextTocJumpOverride(pick, 90))
        assertEquals(TocJumpOverride(100, firstReported = 0, previous = 500), nextTocJumpOverride(pick, 0))
        assertNull(nextTocJumpOverride(pick, 300))
        assertEquals(pick, nextTocJumpOverride(pick, 500))
    }

    @Test
    fun aSpineDocumentPickLandsOnTheDocumentItself() {
        val pick = TocJumpOverride(target = 4, previous = 4, exactLanding = true)
        // Same document picked: the next report of another document is a page turn, not the landing.
        assertNull(nextTocJumpOverride(pick, 5))
        assertNull(nextTocJumpOverride(pick, 3))
        val far = TocJumpOverride(target = 4, previous = 1, exactLanding = true)
        assertEquals(far.copy(firstReported = 4), nextTocJumpOverride(far, 4))
        assertNull(nextTocJumpOverride(far, 2))
    }

    @Test
    fun aPickedHeadingInTheMiddleOfAPageIsTheEntryShownNotThePrecedingOne() {
        val items = textTocItems(
            TextOutline(listOf(entry(0, 100, "一"), entry(100, 200, "二"), entry(200, 300, "三")), 1),
        )
        val landed = nextTocJumpOverride(TocJumpOverride(100), 90)
        assertEquals(1, currentTocIndex(items, tocHighlightPosition(landed, 90)))
        assertEquals(0, currentTocIndex(items, 90))
    }

    private fun point(label: String, resource: String, fragment: String? = null) = EpubPackageNavigationPoint(
        label = label,
        declaredHref = "$resource.xhtml",
        resolvedHref = if (resource == "cover") "OPS/cover.jpg" else "OPS/$resource.xhtml",
        resourceId = resource,
        fragment = fragment,
    )

    private fun epub(
        documents: List<String>,
        nav: List<Pair<EpubPackageNavigationKind, List<EpubPackageNavigationPoint>>>,
    ): ContentRepresentation.EpubSpine {
        var next = 0
        fun resource(id: String, href: String, mediaType: String) = EpubResource(
            id,
            href,
            ResourceRef(id, blob("00000000-0000-4000-8000-${(++next).toString().padStart(12, '0')}", mediaType)),
        )
        val packageDocument = resource("package", "OPS/package.opf", "application/oebps-package+xml")
        val chapters = documents.map { resource(it, "OPS/$it.xhtml", "application/xhtml+xml") }
        val cover = resource("cover", "OPS/cover.jpg", "image/jpeg")
        return ContentRepresentation.EpubSpine(
            representationId = "cccccccc-cccc-4ccc-8ccc-cccccccccccc",
            packageGraph = EpubPackage(
                archive = blob("77777777-7777-4777-8777-777777777777", "application/epub+zip"),
                packageDocumentId = packageDocument.id,
                resources = listOf(packageDocument, cover) + chapters,
                navigation = nav.map { (kind, points) ->
                    EpubPackageNavigationDocument(kind, packageDocument.id, packageDocument.href, points)
                },
            ),
            documents = chapters.map { EpubSpineDocument("spine-${it.id}", it.href, it.id) },
        )
    }

    private fun blob(id: String, mediaType: String) = BlobRef(
        blobId = id,
        schemaVersion = BlobRef.CURRENT_SCHEMA_VERSION,
        digestAlgorithm = BlobRef.SHA_256,
        plaintextDigest = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
        byteSize = 0,
        mediaType = mediaType,
    )
}
