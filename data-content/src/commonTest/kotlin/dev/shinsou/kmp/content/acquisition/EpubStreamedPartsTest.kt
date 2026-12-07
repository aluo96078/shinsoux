package dev.shinsou.kmp.content.acquisition

import dev.shinsou.kmp.content.blob.InMemoryContentBlobStore
import dev.shinsou.kmp.domain.content.ContentManifest
import dev.shinsou.kmp.domain.content.deepImmutableSnapshot
import dev.shinsou.kmp.domain.content.isDeepImmutableSnapshot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json

/**
 * docs/architecture/0012, problems 1, 2 and 3: a package document, a navigation document or an NCX larger than what is read as a tree is read as a
 * stream, and gives what the tree of a small one does; a book with more parts than one stored row holds is stored by chapter, or refused early
 * with its counts; the labels of a navigation are folded before they are checked. The limits are lowered so that the books are small.
 */
class EpubStreamedPartsTest {
    private val streaming = EpubArchiveLimits(maximumXmlBytes = 1_200, maximumLargeXmlBytes = 1_000_000)

    private fun service(
        entries: List<EpubArchiveEntry>,
        limits: EpubArchiveLimits = EpubArchiveLimits(),
        budget: EpubSplitBudget = EpubSplitBudget(),
        store: InMemoryContentBlobStore = InMemoryContentBlobStore(),
    ) = EpubAcquisitionService(store, SyntheticEpub.extractor(entries), policy = EpubAcquisitionPolicy(archiveLimits = limits), splitBudget = budget)

    private fun request() = EpubAcquisitionRequest(SyntheticEpub.baseTarget(), "archive".encodeToByteArray())

    private fun List<EpubArchiveEntry>.size(path: String): Long = first { it.path == path }.byteSize

    private fun List<EpubArchiveEntry>.replaced(path: String, text: String): List<EpubArchiveEntry> =
        map { if (it.path == path) text.encodeToByteArray().let { bytes -> EpubArchiveEntry(path, bytes, bytes.size.toLong()) } else it }

    private fun bigBook() = SyntheticEpub(
        documents = 14,
        imageEvery = 2,
        navLabels = (0 until 14).associateWith { "Chapter number ${it + 1} of the book" },
        ncxLabels = (0 until 14).associateWith { "NCX chapter number ${it + 1} of the book" },
        navLevels = mapOf(3 to 1, 4 to 1, 5 to 2, 6 to 1),
        navAnchors = listOf(2 to "In the middle of the third", 9 to "In the middle of the tenth"),
    )

    // ---- problem 2: read as a stream, the same book ----

    @Test
    fun aPackageAndItsNavigationsReadAsStreamsGiveWhatTheTreesGive() {
        val entries = bigBook().entries()
        assertTrue(entries.size("OEBPS/content.opf") > 1_200 && entries.size("OEBPS/nav.xhtml") > 1_200 && entries.size("OEBPS/toc.ncx") > 1_200)

        val tree = service(entries).prepare(request())
        val streamed = service(entries, streaming).prepare(request())

        assertEquals(tree.metadata, streamed.metadata)
        assertEquals(tree.previewRepresentation, streamed.previewRepresentation)
        assertEquals(2, streamed.metadata.navigation.size)
        assertTrue(streamed.metadata.navigation.all { it.points.size >= 14 })
    }

    @Test
    fun theTableOfContentsIsReadAndThePageListAndLandmarksOfALargeNavigationAreNot() {
        val pageList = (1..120).joinToString("") { """<li><a href="Text/ch0000.xhtml#p$it">$it</a></li>""" }
        val nav = """
            <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><head><title>x</title></head><body>
            <nav epub:type="landmarks"><ol><li><a href="Text/ch0000.xhtml">Start</a></li></ol></nav>
            <nav epub:type="toc"><ol><li><a href="Text/ch0000.xhtml">One</a><ol><li><a href="Text/ch0001.xhtml"><span>Two</span> <em>and</em> more</a></li></ol></li>
            <li><a href="Text/ch0002.xhtml">Three</a></li></ol></nav>
            <nav epub:type="page-list"><ol>$pageList</ol></nav></body></html>
        """.trimIndent()
        val entries = SyntheticEpub(documents = 3, imageEvery = 0).entries().replaced("OEBPS/nav.xhtml", nav)
        assertTrue(entries.size("OEBPS/nav.xhtml") > 1_200)

        val tree = service(entries).prepare(request())
        val streamed = service(entries, streaming).prepare(request())

        assertEquals(tree.metadata.navigation, streamed.metadata.navigation)
        val points = streamed.metadata.navigation.single().points
        assertEquals(listOf("One", "Two and more", "Three"), points.map { it.label })
        assertEquals(listOf(null, 1, null), points.map { it.level })
    }

    @Test
    fun aNavigationTooLargeToBeReadAsAStreamIsLeftOutAndTheBookIsCutByItsNcx() {
        val manyPoints = (1..400).map { 0 to "Point number $it of the table of contents" }
        val book = SyntheticEpub(documents = 6, imageEvery = 0, navLabels = (0 until 6).associateWith { "Nav $it" }, navAnchors = manyPoints, ncxLabels = mapOf(0 to "Ncx one", 3 to "Ncx two"))
        val entries = book.entries()
        val limits = EpubArchiveLimits(maximumXmlBytes = 1_200, maximumLargeXmlBytes = 12_000)
        assertTrue(entries.size("OEBPS/nav.xhtml") > 12_000)
        assertTrue(entries.size("OEBPS/toc.ncx") < 1_200 && entries.size("OEBPS/content.opf") < 12_000)

        val prepared = service(entries, limits).prepare(request())

        assertEquals(listOf(EpubNavigationKind.NCX), prepared.metadata.navigation.map { it.kind })
        assertEquals(listOf("Ncx one", "Ncx two"), EpubSplitPlan.fromPackage(prepared.metadata).chapters.map { it.title })
    }

    @Test
    fun aBookWhoseOnlyNavigationIsTooLargeIsCutByItsSpine() {
        val manyPoints = (1..400).map { 0 to "Point number $it of the table of contents" }
        val book = SyntheticEpub(documents = 6, imageEvery = 0, navLabels = (0 until 6).associateWith { "Nav $it" }, navAnchors = manyPoints)
        val limits = EpubArchiveLimits(maximumXmlBytes = 1_200, maximumLargeXmlBytes = 12_000)

        val prepared = service(book.entries(), limits).prepare(request())

        assertTrue(prepared.metadata.navigation.isEmpty())
        val plan = EpubSplitPlan.fromPackage(prepared.metadata, prepared.entries.associate { archiveHref(it.path) to it.byteSize }.let { sizes ->
            prepared.previewRepresentation.documents.map { sizes.getValue(it.href) }
        })
        assertTrue(plan.chapters.size >= 2 && plan.chapters.all { it.kind == TextSplitChapterKind.PART }, "$plan")
    }

    @Test
    fun aPackageDocumentOverTheLargeLimitIsRefusedWithTheFileItsSizeAndTheLimit() {
        val entries = bigBook().entries()
        val size = entries.size("OEBPS/content.opf")
        val limits = EpubArchiveLimits(maximumXmlBytes = 1_000, maximumLargeXmlBytes = size - 1)

        val refused = assertFailsWith<EpubAcquisitionException.XmlPartTooLarge> { service(entries, limits).prepare(request()) }

        assertEquals("OEBPS/content.opf", refused.path)
        assertEquals(size, refused.byteSize)
        assertEquals(size - 1, refused.maximumBytes)
        assertTrue(refused.isLimitExceeded)
        assertTrue("OEBPS/content.opf" in refused.message.orEmpty() && "$size" in refused.message.orEmpty() && "${size - 1}" in refused.message.orEmpty())
    }

    @Test
    fun anXmlPartThatIsNotAPackageIsStillRefusedAtTheSizeItWasReadWhole() {
        // The container is not read as a stream: its limit is the size read whole, and says so.
        val bigContainer = SyntheticEpub.CONTAINER.replace("<rootfiles>", "<!-- ${"x".repeat(1_300)} --><rootfiles>")
        val entries = SyntheticEpub(documents = 2).entries().replaced("META-INF/container.xml", bigContainer)

        val refused = assertFailsWith<EpubAcquisitionException.XmlPartTooLarge> { service(entries, streaming).prepare(request()) }

        assertEquals("META-INF/container.xml", refused.path)
        assertEquals(1_200, refused.maximumBytes)
    }

    @Test
    fun aMalformedStreamedPackageIsInvalidAsAMalformedTreeIs() {
        val broken = SyntheticEpub(documents = 14, imageEvery = 0).entries().let { entries ->
            val opf = entries.first { it.path == "OEBPS/content.opf" }.bytes.decodeToString().replace("</manifest>", "</nomanifest>")
            entries.replaced("OEBPS/content.opf", opf)
        }
        assertFailsWith<EpubAcquisitionException.InvalidPackage> { service(broken, streaming).prepare(request()) }
        assertFailsWith<EpubAcquisitionException.InvalidPackage> { service(broken).prepare(request()) }
    }

    // ---- the stream parser ----

    private class Recorder : XmlStreamHandler {
        val events = ArrayList<String>()
        private val text = StringBuilder()

        private fun flush() {
            if (text.isNotEmpty()) events += "text:$text"
            text.setLength(0)
        }

        override fun start(element: XmlElement, depth: Int) {
            flush()
            events += "start:$depth:${element.qualifiedName}:${element.namespaceUri}:${element.attributes.entries.joinToString(",") { "${it.key}=${it.value}" }}"
        }

        override fun text(text: String) {
            this.text.append(text)
        }

        override fun end(element: XmlElement, depth: Int) {
            flush()
            events += "end:$depth:${element.qualifiedName}"
        }
    }

    private fun stream(xml: ByteArray, chunk: Int): List<String> {
        val recorder = Recorder()
        val parser = StreamingXmlParser(recorder)
        var offset = 0
        while (offset < xml.size) {
            val count = minOf(chunk, xml.size - offset)
            parser.feed(xml, offset, count)
            offset += count
        }
        parser.finish()
        return recorder.events
    }

    @Test
    fun theSameEventsComeWhateverTheChunksTheBytesComeIn() {
        val xml = (
            "﻿<?xml version=\"1.0\" encoding=\"UTF-8\"?>\r\n<!DOCTYPE root>\r\n<!-- a comment <with> markup --><root xmlns=\"urn:a\" xmlns:p=\"urn:p\" p:k=\"1\">" +
                "<a x=\"a>b\" y='q\"r'>text &amp; &#x41;&lt; more\r\nline<![CDATA[ raw <b> & ]]>tail</a><?pi data?><b/><p:c>日本語のテキスト</p:c></root>\n"
            ).encodeToByteArray()
        val whole = stream(xml, xml.size)

        listOf(1, 2, 3, 5, 7, 64).forEach { chunk -> assertEquals(whole, stream(xml, chunk), "chunk $chunk") }
        assertTrue(whole.contains("text:text & A< more\nline raw <b> & tail"), "$whole")
        assertTrue(whole.any { it == "text:日本語のテキスト" })
        assertTrue(whole.contains("start:0:root:urn:a:xmlns=urn:a,xmlns:p=urn:p,p:k=1"))
        assertTrue(whole.contains("start:1:a:urn:a:x=a>b,y=q\"r"))
        assertTrue(whole.contains("start:1:p:c:urn:p:"))
    }

    @Test
    fun theStreamParserRefusesWhatTheTreeParserRefuses() {
        fun refused(xml: String) = assertFailsWith<IllegalArgumentException>(xml) { stream(xml.encodeToByteArray(), 4) }

        refused("<a><b></a>")
        refused("<a>")
        refused("<a/><b/>")
        refused("text<a/>")
        refused("<a>&nope;</a>")
        refused("<a>&#0;</a>")
        refused("<a><p:b/></a>")
        refused("<!DOCTYPE a [<!ENTITY x \"y\">]><a/>")
        refused("<a><!-- never closed </a>")
        refused("<a><![CDATA[ never closed </a>")
        refused("")
        assertFailsWith<IllegalArgumentException> { stream(byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x3C, 0), 8) }
        assertFailsWith<IllegalArgumentException> { stream("<a>\u0001</a>".encodeToByteArray(), 8) }
    }

    @Test
    fun aVeryLongTextAndCommentAreNotHeld() {
        val long = "x".repeat(300_000)
        val events = stream("<a><!-- $long --><b>$long</b></a>".encodeToByteArray(), 4_096)

        assertEquals(listOf("start:0:a:null:", "start:1:b:null:", "text:$long", "end:1:b", "end:0:a"), events)
    }

    // ---- problem 3 ----

    @Test
    fun aLabelWithControlCharactersIsFoldedToOneSpaceAndOneWithoutIsKeptAsItIs() {
        assertEquals("Chapter One", foldNavigationLabel("Chapter\n    One"))
        assertEquals("A B", foldNavigationLabel("A\tB"))
        assertEquals("A B", foldNavigationLabel("A\u0085B"))
        assertEquals("A B C", foldNavigationLabel("\n A\r\n B \t C\n"))
        assertEquals("", foldNavigationLabel("\n\t \u0085"))
        // No control character: not touched (the split plan, whose digest is part of an import id, takes its titles from the labels).
        assertEquals("a  b", foldNavigationLabel("a  b"))
        assertEquals("a  b", foldNavigationLabel("a  b"))
    }

    @Test
    fun aNavigationWithPrettyPrintedLabelsImportsWithFoldedLabels() {
        val book = SyntheticEpub(documents = 3, imageEvery = 0, navLabels = mapOf(0 to "Chapter\n   One", 1 to "Chapter\tTwo", 2 to "Chapter\u0085Three"))

        val prepared = service(book.entries()).prepare(request())

        assertEquals(listOf("Chapter One", "Chapter Two", "Chapter Three"), prepared.metadata.navigation.single().points.map { it.label })
    }

    @Test
    fun aLabelThatIsTooLongOrAHrefWithAControlCharacterIsStillRefused() {
        val long = SyntheticEpub(documents = 2, imageEvery = 0, navLabels = mapOf(0 to "x".repeat(5_000), 1 to "Two"))
        assertFailsWith<EpubAcquisitionException.InvalidPackage> { service(long.entries()).prepare(request()) }

        val nav = """<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><body><nav epub:type="toc"><ol>
            <li><a href="Text/ch0000.xhtml&#10;">One</a></li></ol></nav></body></html>"""
        val entries = SyntheticEpub(documents = 2, imageEvery = 0).entries().replaced("OEBPS/nav.xhtml", nav)
        assertFailsWith<EpubAcquisitionException.InvalidPackage> { service(entries).prepare(request()) }
    }

    // ---- problem 1 ----

    @Test
    fun aBookOfMoreDocumentsThanOneRowHoldsIsPreparedAndStoredByChapterButNotAsOneUnit() {
        val book = SyntheticEpub(documents = 4_000, imageEvery = 0, navLabels = (0 until 4_000).associateWith { "Chapter ${it + 1}" }, body = { "<p>x</p>" })
        val entries = book.entries()

        val whole = assertFailsWith<EpubAcquisitionException.PersistenceLimitExceeded> { service(entries).acquire(request()) }
        assertTrue(whole.isLimitExceeded)

        val store = InMemoryContentBlobStore()
        val split = service(entries, store = store).acquireSplit(request(), SyntheticEpub::splitTarget)

        // The chapters it was cut into were joined until their metadata fits (the rule a book of many chapters always had).
        assertTrue(split.units.size in 2 until 4_000, "${split.units.size} chapters")
        assertEquals(entries.size + 1, split.publishedBlobs.size, "every resource of any chapter, and the archive, once each")
        val unitDocuments = split.representations.sumOf { (it as dev.shinsou.kmp.domain.content.ContentRepresentation.EpubSpine).documents.size }
        assertEquals(4_000, unitDocuments, "every spine document is in a chapter")
    }

    @Test
    fun aBookWithMoreMetadataThanItsRowsHoldIsPreparedToKeepItInBlobsAndNothingIsWritten() {
        // Refused before docs/architecture/0011 section 6.2; now told to keep its metadata in blobs, still before anything is stored.
        val store = InMemoryContentBlobStore()
        val book = SyntheticEpub(documents = 40, imageEvery = 1)

        val prepared = service(book.entries(), budget = EpubSplitBudget(maximumRowChars = 20_000, maximumTotalChars = 20_000), store = store)
            .prepare(request())

        assertTrue(prepared.externalMetadata)
        assertEquals(0, store.count)
        assertEquals(0, store.pendingReceiptCount)
        // A book within the rows is not.
        assertFalse(service(book.entries()).prepare(request()).externalMetadata)
    }

    @Test
    fun aPackageDocumentWithMoreItemsThanABookMayHaveEntriesIsRefusedWhileItIsStreamedWithItsSizeAndTheCount() {
        // Thirty declarations of parts that are not in the archive: more than its entries may be.
        val declared = (0 until 30).joinToString("") { """<item id="extra$it" href="Text/missing$it.xhtml" media-type="application/xhtml+xml"/>""" }
        val entries = SyntheticEpub(documents = 2, imageEvery = 1, extraManifest = declared).entries()
        val size = entries.size("OEBPS/content.opf")
        val limits = EpubArchiveLimits(maximumXmlBytes = 1_200, maximumLargeXmlBytes = 1_000_000, maximumEntries = entries.size + 1)

        val refused = assertFailsWith<EpubAcquisitionException.PersistenceLimitExceeded> {
            service(entries, limits).prepare(request())
        }

        val message = refused.message.orEmpty()
        assertTrue("OEBPS/content.opf" in message && "$size" in message && "more than ${entries.size + 1}" in message, message)
    }

    @Test
    fun aChapterThatIsMoreThanOneRowIsCutIntoPartsByItsSpineDocuments() {
        val row = 14_000
        val book = SyntheticEpub(documents = 30, imageEvery = 1, navLabels = mapOf(0 to "One", 10 to "Two", 20 to "Three"), body = { "<p>x</p>" })

        val whole = service(book.entries(), budget = EpubSplitBudget(maximumRowChars = row)).acquireSplit(request(), SyntheticEpub::splitTarget)

        val titles = whole.units.map { it.title }
        assertTrue(whole.units.size > 3, "${whole.units.size} chapters: $titles")
        assertTrue(titles.any { it == "Two (2)" } && titles.first() == "One", "$titles")
        val json = Json { encodeDefaults = true; explicitNulls = true }
        whole.manifests.forEach { manifest ->
            assertTrue(json.encodeToString(ContentManifest.serializer(), manifest).length <= row, "a part is within the row")
        }
        assertEquals(30, whole.representations.sumOf { (it as dev.shinsou.kmp.domain.content.ContentRepresentation.EpubSpine).documents.size })
    }

    @Test
    fun aBookWhoseSingleDocumentIsMoreThanOneRowIsNotCutAndTheReasonIsKept() {
        val book = SyntheticEpub(documents = 6, imageEvery = 1, navLabels = mapOf(0 to "One", 3 to "Two"), body = { "<p>x</p>" })
        val service = service(book.entries(), budget = EpubSplitBudget(maximumRowChars = 3_000))
        val prepared = service.prepare(request())

        assertNull(service.prepareSplit(prepared, SyntheticEpub::splitTarget))

        assertTrue("it does not fit either" in prepared.splitFailure.orEmpty(), prepared.splitFailure)
    }

    @Test
    fun aSplitPlanCutsAChapterIntoPartsWithNumberedTitlesAndKeepsTheRest() {
        val plan = EpubSplitPlan(
            EPUB_SPLIT_PLANNER_VERSION,
            listOf(
                EpubSplitChapter(0, 1, "", TextSplitChapterKind.LEADING),
                EpubSplitChapter(2, 9, "Heading", TextSplitChapterKind.HEADING),
                EpubSplitChapter(10, 11, "", TextSplitChapterKind.PART, partNumber = 1),
            ),
        )

        val cut = assertNotNull(plan.splittingChapter(1, 3))

        assertEquals(listOf(0 to 1, 2 to 4, 5 to 7, 8 to 9, 10 to 11), cut.chapters.map { it.firstSpineIndex to it.lastSpineIndexInclusive })
        assertEquals(listOf("", "Heading", "Heading (2)", "Heading (3)", ""), cut.chapters.map { it.title })
        cut.validateAgainst(12)
        assertNull(plan.splittingChapter(0, 3), "two documents do not make three parts")
        val leading = assertNotNull(plan.splittingChapter(0, 2))
        assertEquals(
            listOf(TextSplitChapterKind.LEADING, TextSplitChapterKind.PART, TextSplitChapterKind.HEADING, TextSplitChapterKind.PART),
            leading.chapters.map { it.kind },
        )
        assertEquals(listOf(1, 2), leading.chapters.mapNotNull { it.partNumber }, "the parts are numbered again")
    }

    // ---- problem 1 and 4 ----

    @Test
    fun aSnapshotOfASnapshotIsTheSameObjectAndACopyOfOneIsNot() {
        val book = SyntheticEpub(documents = 2)
        val manifest = service(book.entries()).acquire(request()).manifest

        val snapshot = manifest.deepImmutableSnapshot()

        assertEquals(manifest, snapshot)
        assertTrue(snapshot.isDeepImmutableSnapshot())
        assertSame(snapshot, snapshot.deepImmutableSnapshot())
        assertFalse(snapshot.copy().isDeepImmutableSnapshot(), "a copy is not a snapshot")
        assertNotSame(snapshot, snapshot.copy().deepImmutableSnapshot())
        assertEquals(snapshot.referencedBlobs, manifest.referencedBlobs)
    }

    @Test
    fun aBookWithADocumentLargerThanTheRendererOpensIsToldSoWithTheDocumentItsSizeAndTheLimit() {
        val big = SyntheticEpub(documents = 2, imageEvery = 0, body = { index -> if (index == 1) "<p>x</p>".repeat((EPUB_RENDERER_MAX_DOCUMENT_BYTES / 8).toInt() + 100) else "<p>y</p>" })
        val service = service(big.entries())

        val blocker = assertNotNull(service.layoutBlocker(service.prepare(request())))

        assertEquals("OEBPS/Text/ch0001.xhtml", blocker.href)
        assertTrue(blocker.byteSize > EPUB_RENDERER_MAX_DOCUMENT_BYTES)
        assertEquals(EPUB_RENDERER_MAX_DOCUMENT_BYTES, blocker.maximumBytes)

        val small = service(SyntheticEpub(documents = 2).entries())
        assertNull(small.layoutBlocker(small.prepare(request())))
    }
}
