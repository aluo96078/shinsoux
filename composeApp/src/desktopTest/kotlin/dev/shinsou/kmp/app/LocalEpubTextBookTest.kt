package dev.shinsou.kmp.app

import dev.shinsou.kmp.content.acquisition.EpubArchiveEntry
import dev.shinsou.kmp.content.acquisition.TextSplitPlan
import dev.shinsou.kmp.contract.LocalTextSplitChoice
import dev.shinsou.kmp.contract.LocalTextSplitQuestion
import dev.shinsou.kmp.domain.content.PlainTextNavigation
import dev.shinsou.kmp.domain.model.AcquisitionOrigin
import dev.shinsou.kmp.domain.model.ChapterPatch
import dev.shinsou.kmp.domain.model.ReadingLocator
import dev.shinsou.kmp.local.LocalTextMigrationResult
import dev.shinsou.kmp.local.TextSplitEditor
import dev.shinsou.kmp.local.toLocalTextSplitChoice
import dev.shinsou.kmp.local.LocalTypedProjectionRepairResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/**
 * Docs/architecture/0009 section 3.10 and docs/architecture/0010 (R6, R7): the text version of an EPUB is a text book (with
 * the layout and pictures of the EPUB alongside), so backup and restore, the full-text index and the startup upkeep treat it as
 * they treat any other TXT.
 */
class LocalEpubTextBookTest {
    /** A zip-free EPUB of plain text: a heading and a line with a word of its own per chapter, in one spine document each. */
    private fun plainEpub(chapters: Int): List<EpubArchiveEntry> {
        val list = ArrayList<EpubArchiveEntry>()
        fun add(path: String, text: String) {
            val bytes = text.encodeToByteArray()
            list += EpubArchiveEntry(path, bytes, compressedSizeBytes = bytes.size.toLong().coerceAtLeast(1))
        }
        add("mimetype", "application/epub+zip")
        add(
            "META-INF/container.xml",
            """<container xmlns="urn:oasis:names:tc:opendocument:xmlns:container" version="1.0"><rootfiles>""" +
                """<rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles></container>""",
        )
        add(
            "OEBPS/content.opf",
            buildString {
                append("""<package xmlns="http://www.idpf.org/2007/opf" unique-identifier="id" version="3.0">""")
                append("""<metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:identifier id="id">urn:uuid:text-epub</dc:identifier>""")
                append("<dc:title>Plain Tale</dc:title><dc:language>en</dc:language></metadata><manifest>")
                append("""<item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>""")
                for (index in 0 until chapters) append("""<item id="d$index" href="Text/c$index.xhtml" media-type="application/xhtml+xml"/>""")
                append("</manifest><spine>")
                for (index in 0 until chapters) append("""<itemref idref="d$index"/>""")
                append("</spine></package>")
            },
        )
        add(
            "OEBPS/nav.xhtml",
            """<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><body><nav epub:type="toc"><ol>""" +
                (0 until chapters).joinToString("") { """<li><a href="Text/c$it.xhtml">第${it + 1}章</a></li>""" } + "</ol></nav></body></html>",
        )
        for (index in 0 until chapters) {
            add(
                "OEBPS/Text/c$index.xhtml",
                """<html xmlns="http://www.w3.org/1999/xhtml"><head><title>c$index</title></head><body>""" +
                    "<h2>第${index + 1}章 標題${index + 1}</h2><p>前導 wolf${index + 1} 結尾</p>" +
                    (0 until 6).joinToString("") { "<p>內文 ${index + 1}-$it</p>" } + "</body></html>",
            )
        }
        return list
    }

    private val acceptDefault: suspend (LocalTextSplitQuestion) -> LocalTextSplitChoice? =
        { question -> TextSplitEditor(question).view().plan().toLocalTextSplitChoice() }

    private val keepLayout: suspend (LocalTextSplitQuestion) -> LocalTextSplitChoice? =
        { _ -> LocalTextSplitChoice(planJson = "", keepEpubLayout = true) }

    @Test
    fun aTextVersionOfAnEpubComesBackFromABackupLikeAnyTxtAndAConvertedEpubStaysRetired() = runTest {
        withLocalDevices { source, target ->
            val epub = source.manager.importLocalDocuments(
                listOf(source.epub("tale", plainEpub(4))),
                chooseTextSplit = keepLayout,
            ).single()
            val kept = source.chaptersOf(epub.mangaId)
            source.repository.patchChapter(kept[0].id, ChapterPatch(read = true))
            val converted = assertNotNull(
                source.manager.convertLocalEpubToText(epub.mangaId, acceptDefault(assertNotNull(source.manager.localEpubTextSplitQuestion(epub.mangaId)))!!),
            )
            val rows = source.chaptersOf(converted.mangaId)
            assertEquals(4, rows.size)
            assertEquals(listOf(true, false, false, false), rows.map { it.read })
            assertFalse(assertNotNull(source.repository.manga(epub.mangaId)).favorite)

            target.restore(source.backup())

            assertEquals(source.repository.currentSnapshot.mangas, target.repository.currentSnapshot.mangas)
            assertEquals(source.repository.currentSnapshot.chapters, target.repository.currentSnapshot.chapters)
            val text = target.foundation.publications.all().single { it.acquisitions.single().origin == AcquisitionOrigin.LocalText }
            // Its layouts come back with it: every chapter has one.
            assertEquals(4, TextSplitPlan.fromCanonicalJson(requireNotNull(text.acquisitions.single().splitPlanJson)).chapters.size)
            target.chaptersOf(converted.mangaId).forEach { row ->
                val session = assertNotNull(target.manager.loadReaderChapter(converted.mangaId, row.id).typedSession, row.name)
                assertTrue(session.content.navigation is PlainTextNavigation)
                assertNotNull(session.richLayout, "${row.name} keeps its layout through the backup")
            }
            // The EPUB is retired: the restore, the startup repair and the background conversion leave it so.
            assertEquals(LocalTypedProjectionRepairResult(0, 0, 0), target.manager.repairTypedContentLegacyProjection())
            assertEquals(LocalTextMigrationResult(), target.manager.migrateLocalTextBooks())
            assertEquals(listOf(converted.mangaId), target.repository.currentSnapshot.mangas.filter { it.favorite }.map { it.id })
            assertEquals(2, target.foundation.publications.all().size)
        }
    }

    @Test
    fun everyChapterOfATextVersionIsIndexedAndTheEpubItReplacedIsNot() = runTest {
        withLocalDevices(::retiredLocalPublications) { device, _ ->
            val imported = device.manager.importLocalDocuments(listOf(device.epub("tale", plainEpub(4))), chooseTextSplit = acceptDefault).single()
            val rows = device.chaptersOf(imported.mangaId)
            assertEquals(4, rows.size)

            val reconcile = device.features.reconcileSearchIndex()

            assertEquals(rows.size, reconcile.representationsExamined, "one representation per chapter")
            assertEquals(0, reconcile.unavailableRepresentations)
            val hit = device.features.searchIndex.searchForeground("wolf3").single()
            assertEquals(unitOfChapterUrl(rows[2].url), hit.locator.scope.unitId.value, "found in the third chapter")
            // The offset is in the chapter's own text.
            val chapterText = assertNotNull(device.manager.loadReaderChapter(imported.mangaId, rows[2].id).typedSession).canonicalText!!
            assertEquals(chapterText.indexOf("wolf3"), (hit.locator as ReadingLocator.Text).offset)

            // Kept as an EPUB first, then read as a text: only the text is found afterwards.
            val other = device.manager.importLocalDocuments(listOf(device.epub("other", plainEpub(3))), chooseTextSplit = keepLayout).single()
            device.features.reconcileSearchIndex()
            assertEquals(2, device.features.searchIndex.searchForeground("wolf3").size, "once in each book")
            val question = assertNotNull(device.manager.localEpubTextSplitQuestion(other.mangaId))
            val result = assertNotNull(device.manager.convertLocalEpubToText(other.mangaId, acceptDefault(question)!!))
            device.features.reconcileSearchIndex()
            val hits = device.features.searchIndex.searchForeground("wolf3")
            assertEquals(2, hits.size, "the retired EPUB is not indexed")
            assertTrue(hits.any { it.locator.scope.unitId.value == unitOfChapterUrl(device.chaptersOf(result.mangaId)[2].url) })
        }
    }
}
