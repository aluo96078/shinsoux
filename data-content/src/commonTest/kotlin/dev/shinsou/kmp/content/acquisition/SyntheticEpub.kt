package dev.shinsou.kmp.content.acquisition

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
    /** Extra attributes of each document's manifest item (a fallback, a media overlay). */
    val itemAttributes: (Int) -> String = { "" },
    /** More manifest items, written as they are. */
    val extraManifest: String = "",
    /** More archive entries (package-relative path under OEBPS/ to text). */
    val extraFiles: Map<String, String> = emptyMap(),
    /** The language of the book (`dc:language`). */
    val language: String = "en",
    /** `page-progression-direction` of the spine (`rtl` or `ltr`); absent for none. */
    val pageProgression: String? = null,
    /** More `metadata` markup of the package (`rendition:layout` and the like). */
    val extraMetadata: String = "",
    /** Added to the stylesheet every document links (after what it imports). */
    val css: String = "",
    /** Attributes of each document's `html` element, as written (` class="x"`). */
    val htmlAttributes: String = "",
    /** Attributes of each document's `body` element, as written. */
    val bodyAttributes: String = "",
    /** More markup in each document's `head`. */
    val extraHead: (Int) -> String = { "" },
    /** Binary resources under OEBPS/ (`Images/a.png` to its bytes); each is in the manifest with a type from its extension. */
    val binaryFiles: Map<String, ByteArray> = emptyMap(),
    /** The path (as in [binaryFiles]) of the image the manifest marks `cover-image`. */
    val coverImage: String? = null,
    /** The `properties` of each spine itemref (`rendition:layout-pre-paginated` and the like), by spine index. */
    val itemrefProperties: (Int) -> String = { "" },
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
        addBytes("OEBPS/Styles/base.css", "p{margin:0}$css".encodeToByteArray())
        addBytes("OEBPS/Fonts/f.woff2", byteArrayOf(1, 2, 3, 4))
        for (index in 0 until documents) {
            addBytes("OEBPS/Text/${docName(index)}", document(index).encodeToByteArray())
            if (hasImage(index)) addBytes("OEBPS/Images/${imageName(index)}", byteArrayOf(index.toByte(), 9, 9, (index shr 8).toByte()))
        }
        for (extra in 0 until extraImages) addBytes("OEBPS/Images/extra_$extra.png", byteArrayOf(7, extra.toByte(), (extra shr 8).toByte()))
        extraFiles.forEach { (path, text) -> addBytes("OEBPS/$path", text.encodeToByteArray()) }
        binaryFiles.forEach { (path, bytes) -> addBytes("OEBPS/$path", bytes) }
        return list
    }

    private fun hasImage(index: Int) = imageEvery > 0 && index % imageEvery == 0

    private fun document(index: Int): String = """
        <html xmlns="http://www.w3.org/1999/xhtml"$htmlAttributes><head><title>Doc $index</title><link rel="stylesheet" href="../Styles/style.css"/>${extraHead(index)}</head>
        <body$bodyAttributes>${body(index)}${if (hasImage(index)) "<img src=\"../Images/${imageName(index)}\"/>" else ""}${extraMarkup(index)}</body></html>
    """.trimIndent()

    private fun opf(): String = buildString {
        append("""<package xmlns="http://www.idpf.org/2007/opf" unique-identifier="id" version="3.0">""")
        append("""<metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:identifier id="id">urn:uuid:synthetic</dc:identifier>""")
        append("<dc:title>$title</dc:title><dc:language>$language</dc:language>$extraMetadata</metadata><manifest>")
        if (navLabels.isNotEmpty()) append("""<item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>""")
        if (ncxLabels.isNotEmpty()) append("""<item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>""")
        append("""<item id="css" href="Styles/style.css" media-type="text/css"/>""")
        append("""<item id="base" href="Styles/base.css" media-type="text/css"/>""")
        append("""<item id="font" href="Fonts/f.woff2" media-type="font/woff2"/>""")
        for (index in 0 until documents) {
            append("""<item id="d$index" href="Text/${docName(index)}" media-type="application/xhtml+xml"${itemAttributes(index)}/>""")
            if (hasImage(index)) append("""<item id="i$index" href="Images/${imageName(index)}" media-type="image/png"/>""")
        }
        for (extra in 0 until extraImages) append("""<item id="x$extra" href="Images/extra_$extra.png" media-type="image/png"/>""")
        binaryFiles.keys.forEachIndexed { number, path ->
            val properties = if (path == coverImage) " properties=\"cover-image\"" else ""
            append("""<item id="bin$number" href="$path" media-type="${mediaTypeOf(path)}"$properties/>""")
        }
        append(extraManifest)
        append("</manifest><spine")
        if (ncxLabels.isNotEmpty()) append(" toc=\"ncx\"")
        if (pageProgression != null) append(" page-progression-direction=\"$pageProgression\"")
        append(">")
        for (index in 0 until documents) {
            val properties = itemrefProperties(index).let { if (it.isEmpty()) "" else " properties=\"$it\"" }
            append("""<itemref idref="d$index"${if (index in nonLinear) " linear=\"no\"" else ""}$properties/>""")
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

    private fun mediaTypeOf(path: String): String = when (path.substringAfterLast('.').lowercase()) {
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "gif" -> "image/gif"
        "webp" -> "image/webp"
        "svg" -> "image/svg+xml"
        "css" -> "text/css"
        else -> "application/octet-stream"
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
