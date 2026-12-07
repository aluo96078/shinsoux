package dev.shinsou.kmp.data

import dev.shinsou.kmp.domain.model.Chapter
import dev.shinsou.kmp.domain.model.Manga
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ShinsouRepositoryRebindTest {
    private suspend fun seeded(): Triple<ShinsouRepository, Manga, List<Chapter>> {
        val repository = ShinsouRepository()
        val manga = repository.upsertManga(Manga(source = 0, url = "local://old", title = "Old", favorite = true))
        val chapters = repository.upsertChapters(
            listOf(
                Chapter(mangaId = manga.id, url = "old/1", name = "1", read = true),
                Chapter(mangaId = manga.id, url = "old/2", name = "2", lastPageRead = 4),
            ),
        )
        repository.recordHistory(chapters[1].id, lastRead = 10)
        repository.recordHistory(chapters[0].id, lastRead = 5)
        return Triple(repository, manga, chapters)
    }

    @Test
    fun rebindingChangesTheRowAndItsChaptersInOneCommit() = runTest {
        val (repository, manga, chapters) = seeded()
        repository.rebindLibraryTitle(
            mangaId = manga.id,
            expectedUrl = "local://old",
            transform = { it.copy(url = "local://new", title = "New") },
            rewrittenChapters = listOf(chapters[1].copy(url = "new/2")),
            removedChapterIds = listOf(chapters[0].id),
        )
        val snapshot = repository.currentSnapshot
        val row = snapshot.mangas.single { it.id == manga.id }
        assertEquals("local://new", row.url)
        assertEquals(listOf("new/2"), snapshot.chapters.filter { it.mangaId == manga.id }.map { it.url })
        assertEquals(4, snapshot.chapters.single { it.id == chapters[1].id }.lastPageRead)
        assertEquals(listOf(chapters[1].id), snapshot.histories.map { it.chapterId })
        assertTrue(snapshot.mangaCategories.any { it.mangaId == manga.id })
    }

    @Test
    fun aStalePlanChangesNothing() = runTest {
        val (repository, manga, chapters) = seeded()
        val before = repository.currentSnapshot
        // A chapter appeared after the plan was made.
        repository.upsertChapters(listOf(Chapter(mangaId = manga.id, url = "old/3", name = "3")))
        val withNewChapter = repository.currentSnapshot
        assertFailsWith<RepositoryConstraintException> {
            repository.rebindLibraryTitle(
                manga.id, "local://old", { it.copy(url = "local://new") },
                listOf(chapters[1].copy(url = "new/2")), listOf(chapters[0].id),
            )
        }
        // The row moved elsewhere meanwhile.
        assertFailsWith<RepositoryConstraintException> {
            repository.rebindLibraryTitle(manga.id, "local://other", { it.copy(url = "local://new") }, emptyList(), emptyList())
        }
        // The target is already another library row.
        repository.upsertManga(Manga(source = 0, url = "local://taken", title = "Taken", favorite = true))
        val all = withNewChapter.chapters.filter { it.mangaId == manga.id }
        assertFailsWith<RepositoryConstraintException> {
            repository.rebindLibraryTitle(manga.id, "local://old", { it.copy(url = "local://taken") }, all, emptyList())
        }
        assertEquals("local://old", repository.currentSnapshot.mangas.single { it.id == manga.id }.url)
        assertEquals(withNewChapter.chapters, repository.currentSnapshot.chapters)
        assertEquals(before.histories, repository.currentSnapshot.histories)
    }

    @Test
    fun replacingAMangaWithChaptersCommitsRowChaptersAndRemovalsTogether() = runTest {
        val (repository, manga, chapters) = seeded()
        repository.replaceMangaWithChapters(
            mangaId = manga.id,
            expectedSource = 0,
            transform = { it.copy(source = 7, title = "New") },
            chapters = listOf(Chapter(mangaId = manga.id, url = "new/2", name = "2")),
            removedChapterIds = listOf(chapters[0].id),
        )
        val snapshot = repository.currentSnapshot
        assertEquals(7, snapshot.mangas.single { it.id == manga.id }.source)
        assertEquals(listOf("old/2", "new/2"), snapshot.chapters.filter { it.mangaId == manga.id }.map { it.url })
        assertEquals(listOf(chapters[1].id), snapshot.histories.map { it.chapterId })
    }

    @Test
    fun aFailingChapterStepLeavesTheMangaRowAndChaptersUnchanged() = runTest {
        val (repository, manga, chapters) = seeded()
        val before = repository.currentSnapshot
        // The chapter write is refused (negative page), after the row rewrite was computed.
        assertFailsWith<RepositoryConstraintException> {
            repository.replaceMangaWithChapters(
                manga.id, 0, { it.copy(source = 7, title = "New") },
                listOf(Chapter(mangaId = manga.id, url = "new/2", name = "2", lastPageRead = -1)),
                listOf(chapters[0].id),
            )
        }
        // A removal of a chapter that does not exist is refused too.
        assertFailsWith<RepositoryConstraintException> {
            repository.replaceMangaWithChapters(manga.id, 0, { it.copy(source = 7) }, emptyList(), listOf(9999L))
        }
        // The row moved to another source meanwhile.
        assertFailsWith<RepositoryConstraintException> {
            repository.replaceMangaWithChapters(manga.id, 5, { it.copy(source = 7) }, emptyList(), emptyList())
        }
        val after = repository.currentSnapshot
        assertEquals(before.mangas, after.mangas)
        assertEquals(before.chapters, after.chapters)
        assertEquals(before.histories, after.histories)
    }

    @Test
    fun aDuplicateRowFoundInsideTheCommitRefusesTheRebind() = runTest {
        val (repository, manga, chapters) = seeded()
        // A row for the same title in another URL format that plain URL equality cannot see.
        repository.upsertManga(Manga(source = 0, url = "typed://same-title", title = "Same", favorite = true))
        val before = repository.currentSnapshot
        assertFailsWith<RepositoryConstraintException> {
            repository.rebindLibraryTitle(
                mangaId = manga.id,
                expectedUrl = "local://old",
                transform = { it.copy(url = "local://new") },
                rewrittenChapters = listOf(chapters[1].copy(url = "new/2")),
                removedChapterIds = listOf(chapters[0].id),
                isTargetDuplicate = { it.url == "typed://same-title" },
            )
        }
        assertEquals(before.mangas, repository.currentSnapshot.mangas)
        assertEquals(before.chapters, repository.currentSnapshot.chapters)
    }

    @Test
    fun progressWrittenAfterThePlanSurvivesARebind() = runTest {
        val (repository, manga, chapters) = seeded()
        val planned = chapters[1].copy(url = "new/2") // lastPageRead = 4, unread
        // The reader moves on after the plan was made.
        repository.patchChapter(chapters[1].id, dev.shinsou.kmp.domain.model.ChapterPatch(read = true, bookmark = true, lastPageRead = 9))
        repository.rebindLibraryTitle(
            manga.id, "local://old", { it.copy(url = "local://new") },
            listOf(planned), listOf(chapters[0].id),
        )
        val moved = repository.currentSnapshot.chapters.single { it.id == chapters[1].id }
        assertEquals("new/2", moved.url)
        assertEquals(9, moved.lastPageRead)
        assertTrue(moved.read)
        assertTrue(moved.bookmark)
    }

    @Test
    fun progressWrittenAfterThePlanSurvivesAReplace() = runTest {
        val (repository, manga, chapters) = seeded()
        val planned = chapters[1].copy(url = "new/2")
        repository.patchChapter(chapters[1].id, dev.shinsou.kmp.domain.model.ChapterPatch(read = true, lastPageRead = 11))
        repository.replaceMangaWithChapters(
            manga.id, 0, { it.copy(source = 7) }, listOf(planned), listOf(chapters[0].id),
        )
        val moved = repository.currentSnapshot.chapters.single { it.id == chapters[1].id }
        assertEquals("new/2", moved.url)
        assertEquals(11, moved.lastPageRead)
        assertTrue(moved.read)
    }
}
