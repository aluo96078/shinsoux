package dev.shinsou.kmp.ui.reader

import dev.shinsou.kmp.domain.content.BlobRef
import dev.shinsou.kmp.domain.content.ContentRepresentation
import dev.shinsou.kmp.domain.content.PlainTextNavigation
import dev.shinsou.kmp.domain.content.ResourceRef
import dev.shinsou.kmp.domain.content.TextBlock
import dev.shinsou.kmp.domain.model.PublicationKey
import dev.shinsou.kmp.domain.model.ReaderSettings
import dev.shinsou.kmp.domain.model.ReadingMode
import dev.shinsou.kmp.domain.model.ReadingScope
import dev.shinsou.kmp.domain.model.UnitKey
import dev.shinsou.kmp.reader.ReaderPosition
import dev.shinsou.kmp.reader.ReaderTapAction
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ReaderScreenStateTest {
    private class Host {
        val events = mutableListOf<String>()
        val positions = mutableListOf<Int>()
        val callbacks = ReaderNavigationCallbacks(
            onClose = { events += "close" },
            onPositionChanged = { positions += it.pageIndex },
            onPreviousChapter = { events += "previous" },
            onNextChapter = { events += "next" },
            onChapterSelected = { events += "chapter:$it" },
        )
    }

    private fun inputs(
        chapterId: Long = 1L,
        sessionId: String = "s1",
        pageCount: Int = 5,
        storedPage: Int = 0,
        loading: Boolean = false,
        unified: ReaderContentShape? = null,
        mode: ReadingMode = ReadingMode.PAGER_LTR,
        initialPosition: ReaderPosition? = null,
    ) = ReaderScreenInputs(
        chapterId = chapterId,
        sessionId = sessionId,
        settings = ReaderSettings(readingMode = mode),
        pageCount = pageCount,
        storedPageIndex = storedPage,
        initialPosition = initialPosition,
        loading = loading,
        hasPreviousChapter = true,
        hasNextChapter = true,
        positionReportingEnabled = true,
        unified = unified,
    )

    @Test
    fun startsAtTheStoredPageOrTheRestoredPosition() {
        val host = Host()
        val state = ReaderScreenState()
        state.bind(inputs(storedPage = 3), host.callbacks)
        assertEquals(3, state.currentPage)
        val restored = ReaderScreenState()
        restored.bind(inputs(storedPage = 3, initialPosition = ReaderPosition(ReadingMode.PAGER_LTR, 1)), host.callbacks)
        assertEquals(1, restored.currentPage)
    }

    @Test
    fun pagingPastTheEndShowsTheBoundaryCardThenCrosses() {
        val host = Host()
        val state = ReaderScreenState()
        state.bind(inputs(storedPage = 4), host.callbacks)
        state.handlePageAction(ReaderTapAction.NEXT_PAGE)
        assertEquals(ReaderChapterBoundary.NEXT, state.boundaryTransition)
        assertEquals(emptyList(), host.events)
        state.handlePageAction(ReaderTapAction.NEXT_PAGE)
        assertNull(state.boundaryTransition)
        assertEquals(listOf("next"), host.events)
        // The position was reported before the chapter changed.
        assertEquals(listOf(4), host.positions)
    }

    @Test
    fun backClosesSheetsAndTheCardBeforeTheReader() {
        val host = Host()
        val state = ReaderScreenState()
        state.bind(inputs(), host.callbacks)
        state.chapterListVisible = true
        state.settingsVisible = true
        state.boundaryTransition = ReaderChapterBoundary.PREVIOUS
        assertTrue(state.handleReaderBack())
        assertFalse(state.chapterListVisible)
        state.handleReaderBack()
        assertFalse(state.settingsVisible)
        state.handleReaderBack()
        assertNull(state.boundaryTransition)
        assertEquals(emptyList(), host.events)
        state.handleReaderBack()
        assertEquals(listOf("close"), host.events)
    }

    @Test
    fun volumeKeysCrossChaptersAtOnce() {
        val host = Host()
        val state = ReaderScreenState()
        state.bind(inputs(storedPage = 3), host.callbacks)
        assertTrue(state.handleVolumeKey(ReaderVolumeKeyEvent.VOLUME_DOWN))
        assertEquals(4, state.currentPage)
        assertTrue(state.handleVolumeKey(ReaderVolumeKeyEvent.VOLUME_DOWN))
        assertEquals(listOf("next"), host.events)
        // While the page reader loads, the keys stay with the system.
        val loading = ReaderScreenState()
        loading.bind(inputs(loading = true), host.callbacks)
        assertFalse(loading.handleVolumeKey(ReaderVolumeKeyEvent.VOLUME_DOWN))
    }

    @Test
    fun typedImagesCountTheirItemsAndReportObservedPages() {
        val host = Host()
        val state = ReaderScreenState()
        val images = ReaderContentShape(ReaderContentKind.IMAGES, "r1", itemCount = 8, initialItemIndex = 2)
        state.bind(inputs(pageCount = 0, unified = images), host.callbacks)
        assertEquals(8, state.pageCount)
        assertEquals(2, state.unifiedPageIndex)
        assertTrue(state.pageCountMeasured)
        state.handlePageAction(ReaderTapAction.NEXT_PAGE)
        assertEquals(3, state.pageRequest.targetIndex)
        state.onUnifiedPageObserved(pageIndex = 3, pageCount = 8)
        assertEquals(3, state.currentPage)
    }

    @Test
    fun proseCrossesChaptersOnlyOnceItsPagesAreMeasured() {
        val host = Host()
        val state = ReaderScreenState()
        val text = ReaderContentShape(ReaderContentKind.TEXT, "t1", itemCount = 40, initialItemIndex = 0)
        state.bind(inputs(pageCount = 0, unified = text), host.callbacks)
        assertEquals(1, state.pageCount)
        assertFalse(state.controlsVisible)
        state.requestPage(1)
        assertEquals(emptyList(), host.events)
        state.onUnifiedPageObserved(pageIndex = 0, pageCount = 1)
        state.requestPage(1)
        assertEquals(listOf("next"), host.events)
    }

    @Test
    fun onlyTheSliderAtItsEndAsksForTheLastPageOfTheText() {
        val host = Host()
        val state = ReaderScreenState()
        val text = ReaderContentShape(ReaderContentKind.TEXT, "t1", itemCount = 40, initialItemIndex = 0)
        state.bind(inputs(pageCount = 0, unified = text), host.callbacks)
        state.onUnifiedPageObserved(pageIndex = 8, pageCount = 10)

        // A page turn onto the last page (Next, a tap, a volume key) is not a jump to the end.
        state.requestPage(9)
        assertEquals(9, state.pageRequest.targetIndex)
        assertFalse(state.pageRequest.toDocumentEnd)
        state.onUnifiedPageObserved(pageIndex = 8, pageCount = 10)
        state.handlePageAction(ReaderTapAction.NEXT_PAGE)
        assertFalse(state.pageRequest.toDocumentEnd)
        state.handleVolumeKey(ReaderVolumeKeyEvent.VOLUME_DOWN)
        assertFalse(state.pageRequest.toDocumentEnd)

        state.seekPage(5)
        assertFalse(state.pageRequest.toDocumentEnd)
        state.seekPage(9)
        assertEquals(9, state.pageRequest.targetIndex)
        assertTrue(state.pageRequest.toDocumentEnd)
        // The next ordinary request is a page turn again.
        state.requestPage(3)
        assertFalse(state.pageRequest.toDocumentEnd)
    }

    @Test
    fun typedContentLeavesItsProgressToItsLocatorReports() {
        val host = Host()
        val state = ReaderScreenState()
        val text = ReaderContentShape(ReaderContentKind.TEXT, "t1", itemCount = 40, initialItemIndex = 0)
        state.bind(inputs(pageCount = 0, unified = text), host.callbacks)
        // The reader reported page 30 of 600 with its locator; its numbering moved since.
        state.onUnifiedPageObserved(pageIndex = 31, pageCount = 620)

        // The reader reports what it has not reported yet, before the chapter or the reader is left.
        state.progressFlush.register { host.events += "flush" }
        state.openNextChapter()
        state.handleReaderBack()
        assertEquals(emptyList(), host.positions, "no page written without its count over the locator's pair")
        assertEquals(listOf("flush", "next", "flush", "close"), host.events)

        // While it may not report (loading, a transition under way), nothing is flushed.
        val loading = ReaderScreenState()
        loading.bind(inputs(pageCount = 0, unified = text, loading = true), host.callbacks)
        var flushed = 0
        loading.progressFlush.register { flushed++ }
        loading.handleReaderBack()
        assertEquals(0, flushed)

        // The page reader still commits its page on leaving.
        val pages = ReaderScreenState()
        pages.bind(inputs(storedPage = 2), host.callbacks)
        pages.openNextChapter()
        assertEquals(listOf(2), host.positions)
    }

    @Test
    fun aNewChapterOrSessionStartsAfreshButKeepsTranslationRequests() {
        val host = Host()
        val state = ReaderScreenState()
        state.bind(inputs(), host.callbacks)
        state.settingsVisible = true
        state.requestPage(2)
        state.requestTranslation()
        state.bind(inputs(storedPage = 2), host.callbacks)
        // Same chapter and session: nothing restarts.
        assertTrue(state.settingsVisible)
        assertEquals(2, state.currentPage)
        state.bind(inputs(chapterId = 2L, sessionId = "s2"), host.callbacks)
        assertFalse(state.settingsVisible)
        assertEquals(0, state.currentPage)
        assertEquals(0L, state.viewportRequestSerial)
        assertEquals(1L, state.translationRequest)
    }

    @Test
    fun aLayoutChangeAsksForPaginationAgain() {
        val host = Host()
        val state = ReaderScreenState()
        val text = ReaderContentShape(ReaderContentKind.TEXT, "t1", itemCount = 40, initialItemIndex = 0)
        state.bind(inputs(pageCount = 0, unified = text), host.callbacks)
        state.onUnifiedPageObserved(pageIndex = 0, pageCount = 6)
        assertTrue(state.pageCountMeasured)
        state.bind(inputs(pageCount = 0, unified = text, mode = ReadingMode.PAGER_RTL), host.callbacks)
        assertFalse(state.pageCountMeasured)
        // The measured count itself stays until the renderer reports again.
        assertEquals(6, state.pageCount)
    }

    @Test
    fun choosingAnotherChapterReportsThePositionFirst() {
        val host = Host()
        val state = ReaderScreenState()
        state.bind(inputs(storedPage = 2), host.callbacks)
        state.chapterListVisible = true
        state.selectChapter(1L)
        assertFalse(state.chapterListVisible)
        assertEquals(emptyList(), host.events)
        state.selectChapter(9L)
        assertEquals(listOf("chapter:9"), host.events)
        assertEquals(listOf(2), host.positions)
    }

    private fun tocFixture(): Triple<ReaderScreenState, PlainTextNavigation, ReaderTocItem> {
        val state = ReaderScreenState()
        state.bind(inputs(), Host().callbacks)
        val text = "x".repeat(1_000)
        val publication = PublicationKey("88888888-8888-4888-8888-888888888888")
        val scope = ReadingScope(
            schemaVersion = ReadingScope.CURRENT_SCHEMA_VERSION,
            publicationId = publication,
            acquisitionId = "99999999-9999-4999-8999-999999999999",
            unitId = UnitKey(publication, "dddddddd-dddd-4ddd-8ddd-dddddddddddd"),
            contentRevision = 7,
        )
        val representation = ContentRepresentation.PlainText(
            representationId = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
            resource = ResourceRef(
                "text-body",
                BlobRef(
                    blobId = "33333333-3333-4333-8333-333333333333",
                    schemaVersion = BlobRef.CURRENT_SCHEMA_VERSION,
                    digestAlgorithm = BlobRef.SHA_256,
                    plaintextDigest = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
                    byteSize = 0,
                    mediaType = "text/plain",
                ),
            ),
            canonicalUtf16Length = text.length,
            blocks = listOf(TextBlock("whole", 0, text.length)),
        )
        val item = ReaderTocItem("text-1", "二", ReaderTocKind.HEADING, null, 1, ReaderTocTarget.TextOffset(100))
        return Triple(state, PlainTextNavigation(scope, representation, text), item)
    }

    @Test
    fun aTocPickOfThePageShownIsDroppedByTheNextPageTurnReport() {
        val (state, navigation, item) = tocFixture()
        state.observeLocator(navigation.locatorForOffset(60), navigation)
        state.jumpToToc(item)
        assertEquals(60, state.tocJumpOverride?.previous)
        // Nothing is reported for a pick of the page shown; the reader then turns forward.
        state.observeLocator(navigation.locatorForOffset(60), navigation)
        assertEquals(100, state.tocJumpOverride?.target)
        state.observeLocator(navigation.locatorForOffset(160), navigation)
        assertNull(state.tocJumpOverride)
    }

    @Test
    fun aPageTurnOrTheSliderDropsTheTocPick() {
        val (state, navigation, item) = tocFixture()
        state.observeLocator(navigation.locatorForOffset(60), navigation)
        state.jumpToToc(item)
        state.requestPage(1)
        assertNull(state.tocJumpOverride)
        state.jumpToToc(item)
        state.seekPage(3)
        assertNull(state.tocJumpOverride)
        state.jumpToToc(item)
        state.handlePageAction(ReaderTapAction.NEXT_PAGE)
        assertNull(state.tocJumpOverride)
    }

    @Test
    fun aLinkToAnotherChapterOpensItAndGoesToThePlaceOnceItIsOpen() {
        val host = Host()
        val state = ReaderScreenState()
        state.bind(inputs(chapterId = 1L), host.callbacks)
        val serial = state.tocJumpSerial
        state.openLinkedChapter(chapterId = 2L, offset = 340)
        assertEquals(listOf("chapter:2"), host.events)
        assertEquals(2L to 340, state.pendingLinkJump)
        // The jump is made when the shell has opened the chapter: it is a request for a text position, as a pick in the table of contents is.
        state.jumpToOffset(340)
        assertEquals(340, state.tocJumpPosition)
        assertEquals(serial + 1, state.tocJumpSerial)
        assertNull(state.tocJumpOverride)
        // A link to the chapter that is open is only a jump.
        state.openLinkedChapter(chapterId = 1L, offset = 12)
        assertEquals(12, state.tocJumpPosition)
        assertEquals(listOf("chapter:2"), host.events)
    }

    @Test
    fun aUnitIdFindsTheChapterOfItsUrl() {
        val publication = PublicationKey("88888888-8888-4888-8888-888888888888")
        fun chapter(id: Long, unit: String) = dev.shinsou.kmp.domain.model.Chapter(
            id = id,
            url = dev.shinsou.kmp.domain.model.encodeTypedLocalChapterUrl(
                publication,
                "99999999-9999-4999-8999-999999999999",
                UnitKey(publication, unit),
            ),
        )
        val chapters = listOf(
            chapter(10, "dddddddd-dddd-4ddd-8ddd-dddddddddddd"),
            chapter(11, "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee"),
            dev.shinsou.kmp.domain.model.Chapter(id = 12, url = "https://example.invalid/not-local"),
        )
        assertEquals(11L, linkedChapterId(chapters, "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee"))
        assertNull(linkedChapterId(chapters, "ffffffff-ffff-4fff-8fff-ffffffffffff"))
    }

    @Test
    fun aVerticalTextTurnsItsPagesFromRightToLeftAndKeepsTheSetting() {
        // The paging modes become right to left, the scrolling modes stay; horizontal text is left as it is.
        assertEquals(ReadingMode.PAGER_RTL, effectiveNovelReadingMode(ReadingMode.PAGER_LTR, vertical = true))
        assertEquals(ReadingMode.PAGER_RTL, effectiveNovelReadingMode(ReadingMode.PAGER_RTL, vertical = true))
        assertEquals(ReadingMode.PAGER_VERTICAL, effectiveNovelReadingMode(ReadingMode.PAGER_VERTICAL, vertical = true))
        assertEquals(ReadingMode.WEBTOON, effectiveNovelReadingMode(ReadingMode.WEBTOON, vertical = true))
        assertEquals(ReadingMode.CONTINUOUS_VERTICAL, effectiveNovelReadingMode(ReadingMode.CONTINUOUS_VERTICAL, vertical = true))
        ReadingMode.entries.forEach { assertEquals(it, effectiveNovelReadingMode(it, vertical = false)) }
    }

    @Test
    fun theWritingDirectionSettingFollowsTheBookOrOverridesIt() {
        val follow = dev.shinsou.kmp.domain.model.NovelWritingModePreference.FOLLOW_BOOK
        val horizontal = dev.shinsou.kmp.domain.model.NovelWritingModePreference.HORIZONTAL
        val vertical = dev.shinsou.kmp.domain.model.NovelWritingModePreference.VERTICAL
        assertTrue(novelVerticalActive(follow, bookVertical = true))
        assertFalse(novelVerticalActive(follow, bookVertical = false))
        assertFalse(novelVerticalActive(horizontal, bookVertical = true))
        // Every text book, a text file included, can be set vertically.
        assertTrue(novelVerticalActive(vertical, bookVertical = false))
    }

    @Test
    fun aVerticalTextTapsAndKeysTurnPagesFromTheLeft() {
        // Taps: the left edge is the next page, as in right-to-left paging.
        assertEquals(ReaderTapAction.NEXT_PAGE, novelTapAction(10f, 100f, ReadingMode.PAGER_RTL))
        assertEquals(ReaderTapAction.PREVIOUS_PAGE, novelTapAction(90f, 100f, ReadingMode.PAGER_RTL))
        assertEquals(ReaderTapAction.TOGGLE_CHROME, novelTapAction(50f, 100f, ReadingMode.PAGER_RTL))
        val left = androidx.compose.ui.input.key.Key.DirectionLeft
        val right = androidx.compose.ui.input.key.Key.DirectionRight
        // Keys: left is next and right previous; down, Page Down and space are next, up and Page Up previous.
        assertEquals(ReaderTapAction.NEXT_PAGE, readerKeyAction(left, ReadingMode.PAGER_LTR, verticalText = true))
        assertEquals(ReaderTapAction.PREVIOUS_PAGE, readerKeyAction(right, ReadingMode.PAGER_LTR, verticalText = true))
        assertEquals(ReaderTapAction.NEXT_PAGE, readerKeyAction(androidx.compose.ui.input.key.Key.DirectionDown, ReadingMode.PAGER_RTL, verticalText = true))
        assertEquals(ReaderTapAction.NEXT_PAGE, readerKeyAction(androidx.compose.ui.input.key.Key.Spacebar, ReadingMode.PAGER_RTL, verticalText = true))
        assertEquals(ReaderTapAction.NEXT_PAGE, readerKeyAction(androidx.compose.ui.input.key.Key.PageDown, ReadingMode.CONTINUOUS_VERTICAL, verticalText = true))
        assertEquals(ReaderTapAction.PREVIOUS_PAGE, readerKeyAction(androidx.compose.ui.input.key.Key.DirectionUp, ReadingMode.PAGER_LTR, verticalText = true))
        // Horizontal text keeps its keys.
        assertEquals(ReaderTapAction.NEXT_PAGE, readerKeyAction(right, ReadingMode.PAGER_LTR))
        assertEquals(ReaderTapAction.TOGGLE_CHROME, readerKeyAction(androidx.compose.ui.input.key.Key.DirectionDown, ReadingMode.PAGER_LTR))
    }

    @Test
    fun linkAndTocJumpsShareOneCountThatChangesWithEither() {
        val jumps = NovelJumps(tocSerial = 5L)
        val start = jumps.serial(5L)
        assertNull(jumps.offset)
        jumps.jumpToLink(77)
        assertEquals(77, jumps.offset)
        assertTrue(jumps.serial(5L) != start)
        val afterLink = jumps.serial(5L)
        // A pick in the table of contents is a jump to its position, and the latest of the two wins.
        jumps.observeToc(6L, 900)
        assertEquals(900, jumps.offset)
        assertTrue(jumps.serial(6L) != afterLink)
        jumps.jumpToLink(3)
        assertEquals(3, jumps.offset)
    }
}
