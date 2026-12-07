package dev.shinsou.kmp.ui.reader

import dev.shinsou.kmp.content.acquisition.EpubAcquisitionRequest
import dev.shinsou.kmp.content.acquisition.EpubAcquisitionService
import dev.shinsou.kmp.content.acquisition.EpubArchiveEntry
import dev.shinsou.kmp.content.acquisition.EpubArchiveExtractor
import dev.shinsou.kmp.content.acquisition.EpubSplitPlan
import dev.shinsou.kmp.content.acquisition.LocalAcquisitionTarget
import dev.shinsou.kmp.content.blob.InMemoryContentBlobStore
import dev.shinsou.kmp.domain.content.ContentRepresentation
import dev.shinsou.kmp.domain.model.PublicationKey
import kotlin.test.Test
import kotlin.test.assertEquals

/** The table of contents of one chapter of a split EPUB (docs/architecture/0009 section 3.7). */
class SplitEpubTocTest {
    private fun entry(path: String, text: String) =
        EpubArchiveEntry(path, text.encodeToByteArray(), compressedSizeBytes = text.length.toLong().coerceAtLeast(1))

    private val document = """<html xmlns="http://www.w3.org/1999/xhtml"><body><p>text</p></body></html>"""

    // Documents 0..4; the top level of the navigation is the chapters at 0, 2 and 4; documents 1 and 3 are nested under them.
    private val entries = listOf(
        EpubArchiveEntry("mimetype", "application/epub+zip".encodeToByteArray(), 20),
        entry(
            "META-INF/container.xml",
            """<container xmlns="urn:oasis:names:tc:opendocument:xmlns:container" version="1.0"><rootfiles><rootfile full-path="c/content.opf" media-type="application/oebps-package+xml"/></rootfiles></container>""",
        ),
        entry(
            "c/content.opf",
            """<package xmlns="http://www.idpf.org/2007/opf" unique-identifier="id" version="3.0"><metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:identifier id="id">x</dc:identifier><dc:title>T</dc:title></metadata><manifest><item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>""" +
                (0..4).joinToString("") { """<item id="d$it" href="d$it.xhtml" media-type="application/xhtml+xml"/>""" } +
                """</manifest><spine>""" + (0..4).joinToString("") { """<itemref idref="d$it"/>""" } + """</spine></package>""",
        ),
        entry(
            "c/nav.xhtml",
            """<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><body><nav epub:type="toc"><ol>
              <li><a href="d0.xhtml">One</a><ol><li><a href="d1.xhtml">One b</a></li></ol></li>
              <li><a href="d2.xhtml">Two</a><ol><li><a href="d3.xhtml">Two b</a></li></ol></li>
              <li><a href="d4.xhtml">Three</a></li></ol></nav></body></html>""",
        ),
    ) + (0..4).map { entry("c/d$it.xhtml", document) }

    private fun split(): List<ContentRepresentation.EpubSpine> {
        val service = EpubAcquisitionService(InMemoryContentBlobStore(), EpubArchiveExtractor { _, _ -> entries })
        val base = LocalAcquisitionTarget(PublicationKey("22222222-2222-4222-8222-222222222222"), "T", "local-epub:sha256:toc", "T", 0, 1)
        val result = service.acquireSplit(EpubAcquisitionRequest(base, "archive".encodeToByteArray())) { plan: EpubSplitPlan ->
            base.copy(
                publicationKey = PublicationKey("33333333-3333-4333-8333-333333333333"),
                stableImportId = plan.splitImportId("local-epub:sha256:toc"),
            )
        }
        return result.representations.map { it as ContentRepresentation.EpubSpine }
    }

    @Test
    fun aChapterListsOnlyItsOwnNavigationPointsAndHidesTheListWhenTheyAreFewerThanTwo() {
        val chapters = split()

        assertEquals(3, chapters.size)
        // Chapter One holds documents 0 and 1, which the navigation lists twice: the chapter's table of contents is those two.
        assertEquals(listOf("One", "One b"), epubTocItems(chapters[0]).map { it.title })
        assertEquals(listOf(0, 1), epubTocItems(chapters[0]).map { (it.target as ReaderTocTarget.SpineDocument).index })
        // In chapter Two the same two entries are at the chapter's own positions 0 and 1.
        assertEquals(listOf("Two", "Two b"), epubTocItems(chapters[1]).map { it.title })
        // Chapter Three has one document and one point: nothing to offer.
        assertEquals(emptyList(), epubTocItems(chapters[2]))
    }
}
