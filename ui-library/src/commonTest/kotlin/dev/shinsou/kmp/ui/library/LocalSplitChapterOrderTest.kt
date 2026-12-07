package dev.shinsou.kmp.ui.library

import dev.shinsou.kmp.domain.model.Chapter
import dev.shinsou.kmp.domain.model.Manga
import dev.shinsou.kmp.domain.model.ReaderSettings
import dev.shinsou.kmp.reader.buildReaderChapterNavigation
import kotlin.test.Test
import kotlin.test.assertEquals

/** The chapters a split local text gets (docs/architecture/0009 stage S2) read in order everywhere they are listed. */
class LocalSplitChapterOrderTest {
    // As the import writes them: chapter number from 1, source order counted from the newest chapter.
    private val chapters = (0 until 5).map { ordinal ->
        Chapter(
            id = 10L + ordinal,
            mangaId = 1,
            url = "local://typed/v1/pub/acq/unit$ordinal",
            name = "Chapter ${ordinal + 1}",
            chapterNumber = ordinal + 1.0,
            sourceOrder = 4 - ordinal,
        )
    }.shuffled(kotlin.random.Random(7))

    @Test
    fun theDetailScreensDefaultSourceOrderListsTheChaptersInReadingOrder() {
        val manga = Manga(id = 1)
        val shown = chapters.sortedWith(ChapterSortOption.fromFlag(manga.sorting).comparator(manga.sortDescending))

        assertEquals(listOf(10L, 11L, 12L, 13L, 14L), shown.map { it.id })
    }

    @Test
    fun flippingTheDirectionListsTheNewestChapterFirstAsForAnyOtherTitle() {
        val manga = Manga(id = 1)
        val shown = chapters.sortedWith(ChapterSortOption.fromFlag(manga.sorting).comparator(descending = false))

        assertEquals(listOf(14L, 13L, 12L, 11L, 10L), shown.map { it.id })
    }

    @Test
    fun theReaderNavigatesFromChapterOneToChapterTwoAndBack() {
        val manga = Manga(id = 1)
        val fromFirst = buildReaderChapterNavigation(chapters, 10L, manga, ReaderSettings())
        assertEquals(null, fromFirst.previous)
        assertEquals(11L, fromFirst.next?.id)
        val fromSecond = buildReaderChapterNavigation(chapters, 11L, manga, ReaderSettings())
        assertEquals(10L, fromSecond.previous?.id)
        assertEquals(12L, fromSecond.next?.id)
        assertEquals(listOf(10L, 11L, 12L, 13L, 14L), fromSecond.storyOrder.map { it.id })
    }

    /** 10,000 chapters is the most a split text has (docs/architecture/0009 stage S6): the screen's sort and the reader's walk stay cheap. */
    @Test
    fun aBookOfTenThousandChaptersIsSortedAndWalkedInReadingOrder() {
        val many = (0 until 10_000).map { ordinal ->
            Chapter(
                id = 100L + ordinal,
                mangaId = 1,
                url = "local://typed/v1/pub/acq/unit$ordinal",
                name = "Chapter ${ordinal + 1}",
                chapterNumber = ordinal + 1.0,
                sourceOrder = 9_999 - ordinal,
            )
        }.shuffled(kotlin.random.Random(11))
        val manga = Manga(id = 1)

        val started = kotlin.time.TimeSource.Monotonic.markNow()
        val shown = many.sortedWith(ChapterSortOption.fromFlag(manga.sorting).comparator(manga.sortDescending))
        val sortMillis = started.elapsedNow().inWholeMilliseconds
        assertEquals((0 until 10_000).map { 100L + it }, shown.map { it.id })

        val walked = kotlin.time.TimeSource.Monotonic.markNow()
        val middle = buildReaderChapterNavigation(many, 100L + 5_000, manga, ReaderSettings())
        val walkMillis = walked.elapsedNow().inWholeMilliseconds
        assertEquals(100L + 4_999, middle.previous?.id)
        assertEquals(100L + 5_001, middle.next?.id)
        println("0009 detail scale: 10000 chapters: sort $sortMillis ms, reader navigation $walkMillis ms")
    }
}
