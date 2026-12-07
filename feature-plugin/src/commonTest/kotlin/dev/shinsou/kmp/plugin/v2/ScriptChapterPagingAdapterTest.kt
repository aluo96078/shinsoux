package dev.shinsou.kmp.plugin.v2

import dev.shinsou.kmp.domain.content.ContentKind
import dev.shinsou.kmp.plugin.contracts.CatalogueSource
import dev.shinsou.kmp.plugin.contracts.ChapterListPage
import dev.shinsou.kmp.plugin.contracts.FilterList
import dev.shinsou.kmp.plugin.contracts.MangasPage
import dev.shinsou.kmp.plugin.contracts.Page
import dev.shinsou.kmp.plugin.contracts.SChapter
import dev.shinsou.kmp.plugin.contracts.SManga
import dev.shinsou.kmp.plugin.contracts.TextChapterSource
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A title opened while browsing shows its first chapters without the whole list being fetched. */
@OptIn(ExtensionImplementationApi::class)
class ScriptChapterPagingAdapterTest {
    private class Serial(
        private val chapters: Int,
        private val pages: Boolean,
        private val emptyPages: Set<Int> = emptySet(),
        private val unnamed: Boolean = false,
    ) : CatalogueSource, TextChapterSource {
        var completeCalls = 0
        val pageCalls = ArrayList<Int>()
        override val id: Long = 1
        override val name: String = "Serial"
        override val lang: String = "ko"
        override val supportsLatest: Boolean = false
        override val baseUrl: String = "https://novel.example"
        override val supportsChapterText: Boolean = true
        private fun chapter(index: Int) =
            SChapter(url = "c$index", name = if (unnamed) "" else "Chapter $index", chapterNumber = index.toDouble() + if (unnamed && index == 3) 0.5 else 0.0)
        override suspend fun getMangaDetails(manga: SManga): SManga = manga
        override suspend fun getChapterList(manga: SManga): List<SChapter> {
            completeCalls++
            return (1..chapters).map(::chapter)
        }
        override suspend fun getChapterListPage(manga: SManga, page: Int): ChapterListPage? {
            if (!pages) return null
            pageCalls += page
            if (page in emptyPages) return ChapterListPage(emptyList(), hasNextPage = true)
            val from = page * 100 + 1
            val to = minOf(chapters, from + 99)
            return ChapterListPage((from..to).map(::chapter), hasNextPage = to < chapters)
        }
        var migrationCalls = 0
        override suspend fun getMigrationChapterList(manga: SManga): List<SChapter> {
            migrationCalls++
            return getChapterList(manga).dropLast(1)
        }
        override suspend fun getMigrationChapterListPage(manga: SManga, page: Int): ChapterListPage? =
            getChapterListPage(manga, page)?.let { it.copy(chapters = it.chapters.drop(1)) }
        override suspend fun getPageList(chapter: SChapter): List<Page> = emptyList()
        override suspend fun getPopularManga(page: Int): MangasPage = MangasPage(emptyList(), false)
        override suspend fun getSearchManga(page: Int, query: String, filters: FilterList): MangasPage = MangasPage(emptyList(), false)
        override suspend fun getLatestUpdates(page: Int): MangasPage = MangasPage(emptyList(), false)
        override suspend fun getFilterList(): FilterList = emptyList()
        override suspend fun getChapterText(chapter: SChapter): String? = "text"
    }

    private fun source(serial: Serial): ExtensionSourceV2 {
        val runtime = LegacyMangaPackageRuntimeV2(
            packageId = "example.serial",
            version = "1.0.0",
            displayName = "Example",
            sources = listOf(serial),
            declaredContentKindsByLegacyId = mapOf(serial.id to setOf(ContentKind.PLAIN_TEXT)),
        )
        return runtime.source(runtime.descriptor.sources.single().sourceKey)!!
    }

    @Test
    fun aSourceThatPagesItsListIsAskedForOnePageAtATime() = runTest {
        val serial = Serial(chapters = 250, pages = true)
        val units = source(serial)

        val first = units.units("book", 0)
        assertEquals(100, first.items.size)
        assertTrue(first.hasNextPage)
        assertEquals("c1", first.items.first().remoteId)
        assertEquals(listOf(0), serial.pageCalls)
        assertEquals(0, serial.completeCalls, "the whole list is never fetched for a browsed title")

        val last = units.units("book", 2)
        assertEquals((201..250).map { "c$it" }, last.items.map { it.remoteId })
        assertFalse(last.hasNextPage)
        assertEquals(listOf(0, 2), serial.pageCalls)
    }

    @Test
    fun aSourceWithoutPagingFetchesItsWholeListOnceNotOncePerPage() = runTest {
        val serial = Serial(chapters = 250, pages = false)
        val units = source(serial)

        assertEquals(100, units.units("book", 0).items.size)
        assertEquals("c101", units.units("book", 1).items.first().remoteId)
        assertEquals(50, units.units("book", 2).items.size)
        assertEquals(1, serial.completeCalls, "later pages are cut from the list page 0 fetched")

        // Opening the title again asks the source again: a new chapter must show up.
        units.units("book", 0)
        assertEquals(2, serial.completeCalls)
        // Another title never reads the first one's list.
        assertEquals("c101", units.units("other", 1).items.first().remoteId)
        assertEquals(3, serial.completeCalls)
    }

    @Test
    fun runtimesBuiltPerLookupShareTheListPageZeroFetched() = runTest {
        // The host builds a new runtime for every page it reads: they share one cache.
        val serial = Serial(chapters = 250, pages = false)
        val lists = LegacyCompleteChapterLists()
        fun lookup(over: Serial = serial): ExtensionSourceV2 {
            val runtime = LegacyMangaPackageRuntimeV2(
                packageId = "example.serial",
                version = "1.0.0",
                displayName = "Example",
                sources = listOf(over),
                declaredContentKindsByLegacyId = mapOf(over.id to setOf(ContentKind.PLAIN_TEXT)),
                completeLists = lists,
            )
            return runtime.source(runtime.descriptor.sources.single().sourceKey)!!
        }
        assertEquals(100, lookup().migrationUnits("book", 0).items.size)
        assertEquals("c101", lookup().migrationUnits("book", 1).items.first().remoteId)
        assertEquals(49, lookup().migrationUnits("book", 2).items.size)
        assertEquals(1, serial.migrationCalls, "one strict list for the whole scan")
        // An account signed in or out: the next page is never cut from the earlier account's list.
        lists.forget()
        assertEquals("c101", lookup().migrationUnits("book", 1).items.first().remoteId)
        assertEquals(2, serial.migrationCalls)
        // A list whose fetch a sign-in or sign-out overtook is never kept for the pages after it.
        val racing = LegacyCompleteChapterLists()
        racing.get(serial, "book", migration = true, refresh = true) { racing.forget(); listOf(SChapter(url = "old", name = "Old")) }
        var refetched = false
        racing.get(serial, "book", migration = true, refresh = false) { refetched = true; emptyList() }
        assertTrue(refetched)
        // A reinstalled source (another object) never reads the earlier one's list.
        val reinstalled = Serial(chapters = 120, pages = false)
        assertEquals("c101", lookup(reinstalled).migrationUnits("book", 1).items.first().remoteId)
        assertEquals(1, reinstalled.migrationCalls)
    }

    @Test
    fun aMigrationSeesThatMoreChaptersFollowAnEmptyPage() = runTest {
        // Page 1 comes back empty yet promises more: browsing stops there, a migration must not.
        val units = source(Serial(chapters = 250, pages = true, emptyPages = setOf(1)))
        assertFalse(units.units("book", 1).hasNextPage)
        val promised = units.migrationUnits("book", 1)
        assertTrue(promised.items.isEmpty())
        assertTrue(promised.hasNextPage)
        assertEquals(99, units.migrationUnits("book", 0).items.size, "the strict page, one chapter short in this fixture")
        // A source without paging is cut from its whole list, as when browsing.
        val whole = source(Serial(chapters = 250, pages = false))
        assertEquals("c101", whole.migrationUnits("book", 1).items.first().remoteId)
    }

    @Test
    fun aMigrationReadsTheSourcesStrictListAndNeverTheBrowsingOne() = runTest {
        val paged = source(Serial(chapters = 250, pages = true))
        assertEquals("c2", paged.migrationUnits("book", 0).items.first().remoteId)
        assertEquals("c1", paged.units("book", 0).items.first().remoteId)

        val serial = Serial(chapters = 250, pages = false)
        val whole = source(serial)
        assertEquals(100, whole.units("book", 0).items.size)
        // The browsing list read just now is not reused: a migration asks for its own.
        assertEquals((201..249).map { "c$it" }, whole.migrationUnits("book", 2).items.map { it.remoteId })
        assertEquals(1, serial.migrationCalls)
        whole.migrationUnits("book", 0)
        assertEquals(2, serial.migrationCalls)
        // Nor does browsing reuse the migration's.
        assertEquals(50, whole.units("book", 2).items.size)
    }

    @Test
    fun aChapterTheSourceNamesOnlyByNumberKeepsThatNumber() = runTest {
        val units = source(Serial(chapters = 3, pages = false, unnamed = true)).migrationUnits("book", 0).items
        assertEquals(listOf("Chapter 1", "Chapter 2"), units.map { it.title })
        assertEquals(listOf(1.0, 2.0), units.map { it.number })
        val browsed = source(Serial(chapters = 3, pages = false, unnamed = true)).units("book", 0).items
        assertEquals(listOf("Chapter 1", "Chapter 2", "Chapter 3.5"), browsed.map { it.title })
        // A named chapter keeps its own title and still carries its number.
        assertEquals(listOf(1.0, 2.0, 3.0), source(Serial(chapters = 3, pages = false)).units("book", 0).items.map { it.number })
    }
}
