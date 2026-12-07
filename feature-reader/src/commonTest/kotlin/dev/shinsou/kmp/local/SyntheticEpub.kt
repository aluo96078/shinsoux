package dev.shinsou.kmp.local

import dev.shinsou.kmp.content.acquisition.DEFAULT_LOCAL_ACQUISITION_NAMESPACE
import dev.shinsou.kmp.content.acquisition.EpubArchiveEntry
import dev.shinsou.kmp.content.acquisition.EpubArchiveExtractor
import dev.shinsou.kmp.content.acquisition.EpubSplitPlan
import dev.shinsou.kmp.content.acquisition.LocalAcquisitionTarget
import dev.shinsou.kmp.content.acquisition.MIN_SUBSTANTIAL_DOCUMENT_BYTES
import dev.shinsou.kmp.domain.model.PublicationKey

/**
 * A synthetic EPUB for the chapter-split tests: [documents] spine documents, each with its own
 * image where [imageEvery] says, a stylesheet that imports another and names a font, and the
 * navigation documents. Built as extracted archive entries, so no zip is involved.
 */
internal class SyntheticEpub(
    val documents: Int,
    val imageEvery: Int = 1,
    val extraImages: Int = 0,
    val title: String = "Synthetic Book",
    /** Spine indexes whose itemref is `linear="no"`. */
    val nonLinear: Set<Int> = emptySet(),
    /** The labels of the EPUB 3 navigation, by spine index; empty for no navigation document. */
    val navLabels: Map<Int, String> = (0 until documents).associateWith { "Chapter ${it + 1}" },
    /** The labels of the NCX, by spine index; empty for none. */
    val ncxLabels: Map<Int, String> = emptyMap(),
    /** More EPUB 3 navigation points, after the others, into the middle of a document (spine index to label). */
    val navAnchors: List<Pair<Int, String>> = emptyList(),
    /** Nesting level of an EPUB 3 navigation point by spine index (absent or 0: top level). */
    val navLevels: Map<Int, Int> = emptyMap(),
    /** The body of each document; the default is a few paragraphs, over [MIN_SUBSTANTIAL_DOCUMENT_BYTES]. */
    val body: (Int) -> String = { index -> "<p>Document $index</p>".repeat(1) + "<p>${"text ".repeat(900)}</p>" },
    /** Extra markup in each document's body, for links and the like. */
    val extraMarkup: (Int) -> String = { "" },
    /** The language of the package (`dc:language`). */
    val language: String = "en",
    /** The `page-progression-direction` of the spine, when the book names one (`rtl`, with a CJK language, is a vertical book). */
    val pageProgression: String? = null,
    /** A fixed-layout (`pre-paginated`) book. */
    val fixedLayout: Boolean = false,
) {
    private fun docName(index: Int) = "ch${index.toString().padStart(4, '0')}.xhtml"
    private fun imageName(index: Int) = "img_$index.png"

    fun entries(): List<EpubArchiveEntry> {
        val list = ArrayList<EpubArchiveEntry>()
        fun addBytes(path: String, bytes: ByteArray) {
            list += EpubArchiveEntry(path, bytes, compressedSizeBytes = bytes.size.toLong().coerceAtLeast(1))
        }
        list += EpubArchiveEntry("mimetype", "application/epub+zip".encodeToByteArray(), 20)
        addBytes("META-INF/container.xml", CONTAINER.encodeToByteArray())
        addBytes("OEBPS/content.opf", opf().encodeToByteArray())
        if (navLabels.isNotEmpty()) addBytes("OEBPS/nav.xhtml", nav().encodeToByteArray())
        if (ncxLabels.isNotEmpty()) addBytes("OEBPS/toc.ncx", ncx().encodeToByteArray())
        addBytes("OEBPS/Styles/style.css", "@import url(\"base.css\");\n@font-face{font-family:F;src:url('../Fonts/f.woff2')}\n".encodeToByteArray())
        addBytes("OEBPS/Styles/base.css", "p{margin:0}".encodeToByteArray())
        addBytes("OEBPS/Fonts/f.woff2", byteArrayOf(1, 2, 3, 4))
        for (index in 0 until documents) {
            addBytes("OEBPS/Text/${docName(index)}", document(index).encodeToByteArray())
            if (hasImage(index)) addBytes("OEBPS/Images/${imageName(index)}", byteArrayOf(index.toByte(), 9, 9, (index shr 8).toByte()))
        }
        for (extra in 0 until extraImages) addBytes("OEBPS/Images/extra_$extra.png", byteArrayOf(7, extra.toByte(), (extra shr 8).toByte()))
        return list
    }

    private fun hasImage(index: Int) = imageEvery > 0 && index % imageEvery == 0

    private fun document(index: Int): String = """
        <html xmlns="http://www.w3.org/1999/xhtml"><head><title>Doc $index</title><link rel="stylesheet" href="../Styles/style.css"/></head>
        <body>${body(index)}${if (hasImage(index)) "<img src=\"../Images/${imageName(index)}\"/>" else ""}${extraMarkup(index)}</body></html>
    """.trimIndent()

    private fun opf(): String = buildString {
        append("""<package xmlns="http://www.idpf.org/2007/opf" unique-identifier="id" version="3.0">""")
        append("""<metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:identifier id="id">urn:uuid:synthetic</dc:identifier>""")
        append("<dc:title>$title</dc:title><dc:language>$language</dc:language>")
        if (fixedLayout) append("""<meta property="rendition:layout">pre-paginated</meta>""")
        append("</metadata><manifest>")
        if (navLabels.isNotEmpty()) append("""<item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>""")
        if (ncxLabels.isNotEmpty()) append("""<item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>""")
        append("""<item id="css" href="Styles/style.css" media-type="text/css"/>""")
        append("""<item id="base" href="Styles/base.css" media-type="text/css"/>""")
        append("""<item id="font" href="Fonts/f.woff2" media-type="font/woff2"/>""")
        for (index in 0 until documents) {
            append("""<item id="d$index" href="Text/${docName(index)}" media-type="application/xhtml+xml"/>""")
            if (hasImage(index)) append("""<item id="i$index" href="Images/${imageName(index)}" media-type="image/png"/>""")
        }
        for (extra in 0 until extraImages) append("""<item id="x$extra" href="Images/extra_$extra.png" media-type="image/png"/>""")
        append("</manifest><spine${if (ncxLabels.isNotEmpty()) " toc=\"ncx\"" else ""}${if (pageProgression != null) " page-progression-direction=\"$pageProgression\"" else ""}>")
        for (index in 0 until documents) {
            append("""<itemref idref="d$index"${if (index in nonLinear) " linear=\"no\"" else ""}/>""")
        }
        append("</spine></package>")
    }

    private fun nav(): String = buildString {
        append("""<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><body><nav epub:type="toc">""")
        // Nested levels are written as nested lists: an entry deeper than the one before opens lists.
        var depth = 0
        append("<ol>")
        navLabels.entries.sortedBy { it.key }.forEach { (index, label) ->
            val level = navLevels[index] ?: 0
            while (depth < level) { append("<ol>"); depth++ }
            while (depth > level) { append("</ol>"); depth-- }
            append("""<li><a href="Text/${docName(index)}">$label</a></li>""")
        }
        while (depth > 0) { append("</ol>"); depth-- }
        navAnchors.forEach { (index, label) -> append("""<li><a href="Text/${docName(index)}#part">$label</a></li>""") }
        append("</ol></nav></body></html>")
    }

    private fun ncx(): String = buildString {
        append("""<ncx xmlns="http://www.daisy.org/z3986/2005/ncx/" version="2005-1"><navMap>""")
        ncxLabels.entries.sortedBy { it.key }.forEach { (index, label) ->
            append("""<navPoint id="n$index"><navLabel><text>$label</text></navLabel><content src="Text/${docName(index)}"/></navPoint>""")
        }
        append("</navMap></ncx>")
    }

    companion object {
        const val CONTAINER = """<container xmlns="urn:oasis:names:tc:opendocument:xmlns:container" version="1.0"><rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles></container>"""
        const val BASE_IMPORT_ID = "local-epub:sha256:synthetic"
        val KEY = PublicationKey("22222222-2222-4222-8222-222222222222")

        /** The target of the unsplit book. */
        fun baseTarget(): LocalAcquisitionTarget = LocalAcquisitionTarget(
            publicationKey = KEY,
            publicationTitle = "Synthetic Book",
            stableImportId = BASE_IMPORT_ID,
            unitTitle = "Synthetic Book",
            contentRevision = 0,
            acquiredAtEpochMillis = 100,
        )

        /** The target of a split of the book by [plan]: its own import id and the publication key of it. */
        fun splitTarget(plan: EpubSplitPlan): LocalAcquisitionTarget {
            val id = plan.splitImportId(BASE_IMPORT_ID)
            val key = if (plan.chapters.size >= 2) {
                PublicationKey(
                    dev.shinsou.kmp.domain.model.Rfc9562UuidV5.derive(
                        DEFAULT_LOCAL_ACQUISITION_NAMESPACE,
                        "synthetic-test:$id",
                    ),
                )
            } else {
                KEY
            }
            return baseTarget().copy(publicationKey = key, stableImportId = id)
        }

        fun extractor(entries: List<EpubArchiveEntry>): EpubArchiveExtractor = EpubArchiveExtractor { _, _ -> entries }
    }
}
