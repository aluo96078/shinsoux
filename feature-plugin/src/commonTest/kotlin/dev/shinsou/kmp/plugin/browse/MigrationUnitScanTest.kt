package dev.shinsou.kmp.plugin.browse

import dev.shinsou.kmp.plugin.v2.PagedResultV2
import dev.shinsou.kmp.plugin.v2.RemoteUnitV2
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class MigrationUnitScanTest {
    @Test
    fun anEmptyPageThatSaysMoreFollowNeverEndsTheScan() = runTest {
        val pages = listOf(
            PagedResultV2(listOf(RemoteUnitV2("a", "A")), hasNextPage = true),
            PagedResultV2(emptyList<RemoteUnitV2>(), hasNextPage = true),
            PagedResultV2(listOf(RemoteUnitV2("c", "C")), hasNextPage = false),
        )
        assertFailsWith<IllegalStateException> { readEveryMigrationUnit { pages[it] } }
        // A last page may be empty; every page before it is read.
        val complete = listOf(
            PagedResultV2(listOf(RemoteUnitV2("a", "A")), hasNextPage = true),
            PagedResultV2(emptyList<RemoteUnitV2>(), hasNextPage = false),
        )
        assertEquals(listOf("a"), readEveryMigrationUnit { complete[it] }.map { it.remoteId })
    }

    @Test
    fun aChapterListedTwiceMeansThePagesMovedAndNothingIsChanged() = runTest {
        // An offset shifted between reads: u2 comes again and u3 slips past unread.
        val shifted = listOf(
            PagedResultV2(listOf(RemoteUnitV2("u1", "1"), RemoteUnitV2("u2", "2")), hasNextPage = true),
            PagedResultV2(listOf(RemoteUnitV2("u2", "2")), hasNextPage = false),
        )
        assertFailsWith<IllegalStateException> { readEveryMigrationUnit { shifted[it] } }
    }

    @Test
    fun aChapterRemovedWhileThePagesAreReadMeansNothingIsChanged() = runTest {
        // Two chapters a page. A is removed after the first page is read: the second page now starts
        // at D, C slips past unread and no page repeats; the second read sees B, C, D.
        var removed = false
        var fetches = 0
        val fetch: suspend (Int) -> PagedResultV2<RemoteUnitV2> = { page ->
            fetches++
            val all = listOf("a", "b", "c", "d").filterNot { removed && it == "a" }
            val result = all.drop(page * 2).take(2).map { RemoteUnitV2(it, it) }
            if (page == 0) removed = true
            PagedResultV2(result, hasNextPage = all.size > (page + 1) * 2)
        }
        assertFailsWith<IllegalStateException> { readEveryMigrationUnit(fetch) }
        // A list that holds still is read twice and taken as it is.
        fetches = 0
        val still = listOf(
            PagedResultV2(listOf(RemoteUnitV2("a", "A"), RemoteUnitV2("b", "B")), hasNextPage = true),
            PagedResultV2(listOf(RemoteUnitV2("c", "C")), hasNextPage = false),
        )
        assertEquals(listOf("a", "b", "c"), readEveryMigrationUnit { fetches++; still[it] }.map { it.remoteId })
        assertEquals(4, fetches)
    }

    @Test
    fun aTitleOrNumberChangedBetweenTheReadsMeansNothingIsChanged() = runTest {
        var reads = 0
        val retitled: suspend (Int) -> PagedResultV2<RemoteUnitV2> = {
            reads++
            PagedResultV2(listOf(RemoteUnitV2("a", if (reads == 1) "Chapter 7" else "A New Day")), hasNextPage = false)
        }
        assertFailsWith<IllegalStateException> { readEveryMigrationUnit(retitled) }
        reads = 0
        val renumbered: suspend (Int) -> PagedResultV2<RemoteUnitV2> = {
            reads++
            PagedResultV2(listOf(RemoteUnitV2("a", "A New Day", number = if (reads == 1) 7.0 else 8.0)), hasNextPage = false)
        }
        assertFailsWith<IllegalStateException> { readEveryMigrationUnit(renumbered) }
        // A link that changes (a signed URL) is no change the matcher reads.
        reads = 0
        val resigned: suspend (Int) -> PagedResultV2<RemoteUnitV2> = {
            reads++
            PagedResultV2(listOf(RemoteUnitV2("a", "A", url = "https://cdn.example/a?sig=$reads")), hasNextPage = false)
        }
        assertEquals(listOf("a"), readEveryMigrationUnit(resigned).map { it.remoteId })
    }
}
