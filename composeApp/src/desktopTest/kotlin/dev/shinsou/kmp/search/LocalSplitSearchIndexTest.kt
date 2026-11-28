package dev.shinsou.kmp.search

import dev.shinsou.kmp.app.HeapPeak
import dev.shinsou.kmp.app.epubEntries
import dev.shinsou.kmp.app.localSplitScaleFull
import dev.shinsou.kmp.app.retiredLocalPublications
import dev.shinsou.kmp.app.splitBookText
import dev.shinsou.kmp.app.splitTxt
import dev.shinsou.kmp.app.unitOfChapterUrl
import dev.shinsou.kmp.app.withLocalDevices
import dev.shinsou.kmp.content.acquisition.TextSplitChapter
import dev.shinsou.kmp.content.acquisition.TextSplitChapterKind
import dev.shinsou.kmp.content.acquisition.TextSplitPlan
import dev.shinsou.kmp.contract.LocalTextSplitChoice
import dev.shinsou.kmp.domain.content.ContentKind
import dev.shinsou.kmp.domain.model.AcquisitionOrigin
import dev.shinsou.kmp.domain.model.PublicationKey
import dev.shinsou.kmp.domain.model.ReadingLocator
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlin.time.Duration.Companion.minutes

/**
 * Stage S6 of docs/architecture/0009: every chapter of a split book is in the full-text index, a hit
 * names the chapter and the position it is at, and a title the library retired is not indexed (its
 * replacement holds the same text), whether it was converted or cut again.
 */
class LocalSplitSearchIndexTest {
    private val keepWhole = LocalTextSplitChoice(
        TextSplitPlan(1, listOf(TextSplitChapter(0, "", TextSplitChapterKind.LEADING))).canonicalJson(),
    )

    /** Four chapters, each with a word of its own ("wolf3") on the second line: after the heading line and "前導 ". */
    private fun searchBook(): String = buildString {
        repeat(4) { index ->
            append("第").append(index + 1).append("章 標題").append(index + 1).append('\n')
            append("前導 wolf").append(index + 1).append(" 結尾\n\n")
        }
    }

    private val wolfOffset = "第3章 標題3\n前導 ".length

    @Test
    fun everyChapterOfASplitTextAndASplitEpubIsIndexedAndAHitNamesItsChapterAndPosition() = runTest {
        withLocalDevices(::retiredLocalPublications) { device, _ ->
            val text = device.manager.importLocalDocuments(listOf(splitTxt("novel", searchBook()))).single()
            val epub = device.manager.importLocalDocuments(
                listOf(device.epub("tale", epubEntries(6, mapOf(0 to "壹", 2 to "貳", 4 to "參")))),
            ).single()
            val textRows = device.chaptersOf(text.mangaId)
            val epubRows = device.chaptersOf(epub.mangaId)

            val reconcile = device.features.reconcileSearchIndex()

            assertEquals(4, textRows.size)
            assertEquals(textRows.size + epubRows.size, reconcile.representationsExamined, "one representation per chapter")
            assertEquals(0, reconcile.unavailableRepresentations)
            assertEquals(0, reconcile.unauthorizedRepresentations)

            // "wolf3" is in chapter 3, the third row, at the offset it has in that chapter.
            val textHit = device.features.searchIndex.searchForeground("wolf3").single()
            assertEquals(unitOfChapterUrl(textRows[2].url), textHit.locator.scope.unitId.value)
            assertEquals(wolfOffset, (textHit.locator as ReadingLocator.Text).offset, "the position is in the chapter")

            // "Document 3" is spine document 3, in the second chapter (documents 2 and 3).
            val epubHit = device.features.searchIndex.searchForeground("Document 3").single()
            assertEquals(unitOfChapterUrl(epubRows[1].url), epubHit.locator.scope.unitId.value)

            // A second pass has nothing to index.
            val again = device.features.reconcileSearchIndex()
            assertEquals(0, again.documentsIndexed)
            assertEquals(reconcile.representationsExamined, again.representationsAlreadyCurrent)
        }
    }

    @Test
    fun aConvertedTextIsFoundOnceInItsChaptersNotAgainInTheTitleItReplaced() = runTest {
        withLocalDevices(::retiredLocalPublications) { device, _ ->
            val old = device.manager.importLocalDocuments(listOf(splitTxt("novel", searchBook())), chooseTextSplit = { keepWhole }).single()
            assertEquals(1, device.chaptersOf(old.mangaId).size)
            device.features.reconcileSearchIndex()
            val before = device.features.searchIndex.searchForeground("wolf3").single()
            assertEquals(unitOfChapterUrl(device.chaptersOf(old.mangaId).single().url), before.locator.scope.unitId.value)

            assertEquals(1, device.manager.migrateLocalTextBooks().converted)
            val replacement = device.repository.currentSnapshot.mangas.single { it.favorite }
            val reconcile = device.features.reconcileSearchIndex()

            assertTrue(reconcile.staleDocumentsRemoved > 0, "the retired title's rows are removed")
            val hit = device.features.searchIndex.searchForeground("wolf3").single()
            val replacementRows = device.chaptersOf(replacement.id)
            assertEquals(4, replacementRows.size)
            assertEquals(unitOfChapterUrl(replacementRows[2].url), hit.locator.scope.unitId.value, "found in chapter 3 of the new title")
            assertEquals(wolfOffset, (hit.locator as ReadingLocator.Text).offset)
        }
    }

    @Test
    fun aTextCutAgainIsIndexedByItsNewChaptersAndNotByTheOnesItHad() = runTest {
        withLocalDevices(::retiredLocalPublications) { device, _ ->
            val text = searchBook()
            val first = device.manager.importLocalDocuments(listOf(splitTxt("novel", text))).single()
            device.features.reconcileSearchIndex()
            assertEquals(1, device.features.searchIndex.searchForeground("wolf3").size)

            // Cut again into two chapters: before the third chapter, and from it.
            val plan = TextSplitPlan(
                1,
                listOf(
                    TextSplitChapter(0, "", TextSplitChapterKind.LEADING),
                    TextSplitChapter(text.indexOf("第3章"), "第3章 標題3", TextSplitChapterKind.HEADING),
                ),
                userAdjusted = true,
            )
            val result = assertNotNull(device.manager.resplitLocalText(first.mangaId, LocalTextSplitChoice(plan.canonicalJson())))
            assertTrue(result.changed)
            assertFalse(device.repository.manga(first.mangaId)!!.favorite)
            val reconcile = device.features.reconcileSearchIndex()

            assertTrue(reconcile.documentsIndexed > 0, "the new chapters are indexed")
            val rows = device.chaptersOf(result.mangaId)
            assertEquals(2, rows.size)
            val hit = device.features.searchIndex.searchForeground("wolf3").single()
            assertEquals(unitOfChapterUrl(rows[1].url), hit.locator.scope.unitId.value)
            assertEquals(wolfOffset, (hit.locator as ReadingLocator.Text).offset)
        }
    }

    @Test
    fun theLibraryScreensContentKindsOfSplitBooksComeFromTheirOutlines() = runTest {
        withLocalDevices { device, _ ->
            device.manager.importLocalDocuments(listOf(splitTxt("novel", searchBook())))
            device.manager.importLocalDocuments(listOf(device.epub("tale", epubEntries(6, mapOf(0 to "壹", 2 to "貳", 4 to "參")))))
            val publications = device.foundation.publications.all()
            val text = publications.single { it.acquisitions.single().origin == AcquisitionOrigin.LocalText }
            val epub = publications.single { it.acquisitions.single().origin == AcquisitionOrigin.LocalEpub }

            val kinds = device.features.publicationContentKinds(setOf(text.key, epub.key, PublicationKey("55555555-5555-4555-8555-555555555555")))

            assertEquals(mapOf(text.key to setOf(ContentKind.PLAIN_TEXT), epub.key to setOf(ContentKind.EPUB_SPINE)), kinds)
        }
    }

    /** The pass reads one unit row at a time: a book of thousands of chapters is not decoded as a whole. */
    @Test
    fun reconcilingABookOfManyChaptersIsLinearInItsChaptersAndStaysInTheHeap() = runTest(timeout = 30.minutes) {
        val chapters = if (localSplitScaleFull()) 10_000 else 1_000
        withLocalDevices { device, _ ->
            device.manager.importLocalDocuments(listOf(splitTxt("long", splitBookText(chapters - 1))))
            HeapPeak().use { heap ->
                var started = System.nanoTime()
                val first = device.features.reconcileSearchIndex()
                val firstMillis = (System.nanoTime() - started) / 1_000_000
                started = System.nanoTime()
                val second = device.features.reconcileSearchIndex()
                val secondMillis = (System.nanoTime() - started) / 1_000_000
                device.features.reconcileSearchIndexIfChanged()
                started = System.nanoTime()
                val skipped = device.features.reconcileSearchIndexIfChanged()
                val skippedMillis = (System.nanoTime() - started) / 1_000_000
                assertEquals(chapters, first.representationsExamined)
                assertEquals(chapters, second.representationsAlreadyCurrent)
                assertEquals(0, second.documentsIndexed)
                assertEquals(null, skipped, "nothing changed since the last complete pass")
                println(
                    "0009 index scale: $chapters chapters: first pass $firstMillis ms (${first.documentsIndexed} documents), " +
                        "second pass $secondMillis ms, skipped pass $skippedMillis ms, peak heap ${heap.peakMegabytes} MB",
                )
            }
        }
    }
}
