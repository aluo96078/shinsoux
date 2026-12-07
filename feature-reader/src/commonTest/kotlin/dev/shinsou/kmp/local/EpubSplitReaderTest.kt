package dev.shinsou.kmp.local

import dev.shinsou.kmp.content.acquisition.EpubAcquisitionRequest
import dev.shinsou.kmp.content.acquisition.EpubAcquisitionService
import dev.shinsou.kmp.content.blob.InMemoryContentBlobStore
import dev.shinsou.kmp.domain.content.ContentRepresentation
import dev.shinsou.kmp.domain.content.EpubSpineNavigation
import dev.shinsou.kmp.reader.EpubPublicationResourceResolver
import dev.shinsou.kmp.reader.EpubRenderRequestFactory
import dev.shinsou.kmp.reader.EpubResourceReadGate
import dev.shinsou.kmp.reader.EpubSemanticExtractor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** What the reader does with one chapter of a split EPUB: an ordinary EPUB with a spine of its own. */
class EpubSplitReaderTest {
    private val book = SyntheticEpub(
        documents = 6,
        navLabels = mapOf(0 to "One", 2 to "Two", 4 to "Three"),
        extraMarkup = { index -> if (index == 2) """<a href="ch0001.xhtml">back</a><a href="ch0004.xhtml">on</a>""" else "" },
    )

    private fun splitBook() = run {
        val store = InMemoryContentBlobStore()
        val service = EpubAcquisitionService(store, SyntheticEpub.extractor(book.entries()))
        val result = service.acquireSplit(
            EpubAcquisitionRequest(SyntheticEpub.baseTarget(), "archive".encodeToByteArray()),
            SyntheticEpub::splitTarget,
        )
        store to result
    }

    private fun navigationOf(result: dev.shinsou.kmp.content.acquisition.ContentAcquisitionResult<*>, unit: Int) =
        EpubSpineNavigation(result.readingScopes[unit], result.representations[unit] as ContentRepresentation.EpubSpine)

    @Test
    fun everyDocumentOfAChapterRendersWithItsStylesheetsImagesAndFonts() {
        val (store, result) = splitBook()
        val factory = EpubRenderRequestFactory(store)
        val gate = EpubResourceReadGate { read -> read() }

        (0 until 3).forEach { unit ->
            val navigation = navigationOf(result, unit)
            (0 until navigation.itemCount).forEach { index ->
                val request = factory.create(navigation = navigation, documentIndex = index, resourceReadGate = gate)
                val resolver = EpubPublicationResourceResolver(request)
                val href = navigation.representation.documents[index].href
                val body = assertNotNull(resolver.resolve(request.documentUrl)).bytes
                // The browser gets the publisher's document (the renderer may add its own head content around it).
                assertTrue(body.decodeToString().contains("Doc ${href.substringAfter("ch").substringBefore(".xhtml").toInt()}"), "document of unit $unit")
                // What the document links in is served from the same publication root.
                listOf("OEBPS/Styles/style.css", "OEBPS/Styles/base.css", "OEBPS/Fonts/f.woff2").forEach { path ->
                    assertTrue(resolver.contains(request.publicationRootUrl + path), "$path of unit $unit")
                }
                val imageName = href.substringAfterLast("ch").substringBefore(".xhtml").toInt()
                assertTrue(resolver.contains(request.publicationRootUrl + "OEBPS/Images/img_$imageName.png"))
            }
        }
    }

    @Test
    fun aDocumentOfAnotherChapterIsNotInTheChaptersPublication() {
        val (store, result) = splitBook()
        val navigation = navigationOf(result, 1)
        val request = EpubRenderRequestFactory(store).create(
            navigation = navigation,
            documentIndex = 0,
            resourceReadGate = EpubResourceReadGate { read -> read() },
        )
        val resolver = EpubPublicationResourceResolver(request)

        // Chapter Two is documents 2 and 3. Its document 2 links to document 1 (chapter One) and to document 4 (chapter Three):
        // those are not in this publication, so the renderer cancels the navigation instead of crashing or loading them.
        assertFalse(resolver.contains(request.publicationRootUrl + "OEBPS/Text/ch0001.xhtml"))
        assertFalse(resolver.contains(request.publicationRootUrl + "OEBPS/Text/ch0004.xhtml"))
        assertTrue(resolver.contains(request.publicationRootUrl + "OEBPS/Text/ch0003.xhtml"))
        assertEquals(2, navigation.itemCount)
    }

    @Test
    fun locatorsAndCfisOfAChapterAreRelativeToItsOwnSpine() {
        val (store, result) = splitBook()
        val navigation = navigationOf(result, 2)
        val chapterDocuments = navigation.representation.documents

        assertEquals(listOf("OEBPS/Text/ch0004.xhtml", "OEBPS/Text/ch0005.xhtml"), chapterDocuments.map { it.href })
        // The first document of the chapter is step 2 of its spine, whatever its place in the book.
        assertEquals("epubcfi(/6/2!/4/1:0)", navigation.startCfi(0))
        assertEquals("epubcfi(/6/4!/4/1:0)", navigation.startCfi(1))
        val semantic = EpubSemanticExtractor.extract(navigation, 1, book.entries().first { it.path == chapterDocuments[1].href }.bytes)
        assertTrue(semantic.blocks.all { it.cfiBase.startsWith("epubcfi(/6/4!") })
        // The locator of a chapter's document is found only in that chapter, and a progression keeps meaning.
        val locator = navigation.locatorForDocumentProgression(1, 0.4)
        assertEquals(1, navigation.indexOf(locator))
        assertEquals(0.4, navigation.documentProgression(locator))
        assertEquals(null, navigationOf(result, 0).indexOf(locator))
        assertEquals(store.count, result.publishedBlobs.size)
    }
}
