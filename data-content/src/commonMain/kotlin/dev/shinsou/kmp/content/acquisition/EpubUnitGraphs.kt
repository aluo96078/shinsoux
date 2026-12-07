package dev.shinsou.kmp.content.acquisition

import dev.shinsou.kmp.domain.content.EpubEncryption
import dev.shinsou.kmp.domain.content.EpubPackage
import dev.shinsou.kmp.domain.content.EpubPackageCssDependency
import dev.shinsou.kmp.domain.content.EpubPackageManifestItem
import dev.shinsou.kmp.domain.content.EpubPackageNavigationDocument
import dev.shinsou.kmp.domain.content.EpubResource
import dev.shinsou.kmp.domain.content.EpubSpineDocument

/**
 * The package graph of one chapter of a split EPUB; [pruned] is false when it kept every resource of the book. [closure] is what it was cut
 * to (null when it was not cut), which makes the same graph again without the indexes ([prunedGraphOf]).
 */
internal class EpubUnitGraph(val packageGraph: EpubPackage, val pruned: Boolean, val closure: List<String>? = null)

/**
 * Cuts the package graph of an EPUB down to what some of its spine documents need
 * (docs/architecture/0009 section 3.7), so the manifest of a chapter does not repeat the resource
 * list of the whole book: the documents themselves and what they reach through `src`/`href`/`data`/
 * `poster`/`srcset` and inline CSS (but not through `<a>` links, which only lead to other documents),
 * the stylesheets' own references (`url()`, `@import`; already in the graph), the fallback and the media
 * overlay of every manifest item it keeps (and what those reach), the package document, the navigation documents
 * and the container files. Bodies are not copied or moved: every resource keeps the
 * blob it has in the full graph, which the chapters of a book share.
 *
 * What is left of the graph is consistent by construction: manifest items, navigation points,
 * stylesheet references and encryption entries that name a resource that was cut are cut with it (a
 * fallback or media-overlay idref to a cut item, which the closure leaves only for an item it does not keep, is dropped). A document the closure cannot
 * read (not well-formed XML, an unreadable inline stylesheet) makes the chapter keep every resource of the
 * book instead, which is always valid.
 */
internal class EpubUnitGraphs(
    entries: List<EpubArchiveEntry>,
    private val graph: EpubPackage,
    private val maximumXmlBytes: Long,
    private val cancellationCheckpoint: () -> Unit = {},
    private val markupReferences: MarkupReferenceReader = StreamedMarkupReferences,
) {
    // A book of 50,000 documents has 50,000 of each of these (docs/architecture/0011 section 6.2): they are hash maps keyed by the
    // graph's own href strings (the entries of a prepared book are its resources, in the same order), and the lists hold one item each.
    private val entryByHref: Map<String, EpubArchiveEntry> = HashMap<String, EpubArchiveEntry>(entries.size * 2).also { byHref ->
        val aligned = entries.size == graph.resources.size
        entries.forEachIndexed { index, entry ->
            val href = archiveHref(entry.path).let { href -> graph.resources.getOrNull(index)?.href?.takeIf { aligned && it == href } ?: href }
            byHref[href] = entry
        }
    }
    private val resourceByHref: Map<String, EpubResource> = graph.resources.associateBy(EpubResource::href)
    private val cssByHref: Map<String, EpubPackageCssDependency> =
        graph.cssDependencies.associateBy(EpubPackageCssDependency::stylesheetHref)
    private val references = HashMap<String, List<String>?>()
    private val manifestById: Map<String, EpubPackageManifestItem> =
        HashMap<String, EpubPackageManifestItem>(graph.manifest.size * 2).also { byId -> graph.manifest.forEach { byId[it.manifestIdRef] = it } }
    private val manifestByHref: Map<String, List<EpubPackageManifestItem>> =
        HashMap<String, List<EpubPackageManifestItem>>(graph.manifest.size * 2).also { byHref ->
            graph.manifest.forEach { item ->
                byHref[item.resolvedHref] = byHref[item.resolvedHref]?.let { it + item } ?: listOf(item)
            }
        }

    // The digest of the first resource of each href (the resources are the entries in their order, each with its entry's blob): what
    // the identities of a chapter are seeded with, found once and not by a search of every entry for each chapter.
    private val firstDigestByHref: Map<String, String> by lazy {
        HashMap<String, String>(graph.resources.size * 2).also { byHref ->
            graph.resources.forEach { resource -> byHref.getOrPut(resource.href) { resource.resource.blob.plaintextDigest } }
        }
    }

    /** The digest of the body of the first entry whose href is [href] (a spine document's). */
    fun firstDigestOf(href: String): String =
        firstDigestByHref[href] ?: throw NoSuchElementException("No entry of the archive has the href $href")

    /** The resources every chapter keeps: the package and navigation documents and the container files. */
    private val baseline: Set<String> = buildSet {
        graph.resources.firstOrNull { it.id == graph.packageDocumentId }?.let { add(it.href) }
        graph.navigation.forEach { add(it.documentHref) }
        graph.resources.forEach { resource ->
            if (resource.href == "mimetype" || resource.href.startsWith("META-INF/")) add(resource.href)
        }
    }

    /** The graph of the chapter that holds [documents] (spine documents of the full graph). */
    fun forDocuments(documents: List<EpubSpineDocument>): EpubUnitGraph = unitGraphOf(graph, closure(documents)?.toList())

    /** The hrefs of everything [documents] need, or null when it cannot be told. */
    private fun closure(documents: List<EpubSpineDocument>): Set<String>? {
        val included = LinkedHashSet<String>()
        val pending = ArrayDeque<String>()
        fun enqueue(href: String) {
            if (href in resourceByHref && included.add(href)) {
                pending.addLast(href)
                // What stands in for the item (its fallback) and what narrates it (its media overlay) go with it.
                manifestByHref[href].orEmpty().forEach { item ->
                    listOfNotNull(item.fallbackIdRef, item.mediaOverlayIdRef).forEach { id -> manifestById[id]?.resolvedHref?.let(::enqueue) }
                }
            }
        }
        baseline.forEach(::enqueue)
        documents.forEach { enqueue(it.href) }
        while (pending.isNotEmpty()) {
            cancellationCheckpoint()
            val reached = referencesOf(pending.removeFirst()) ?: return null
            reached.forEach(::enqueue)
        }
        return included
    }

    /** What [href] reaches, once each in the order found, as the graph's own href strings (what is kept of a document is a short list). */
    private fun referencesOf(href: String): List<String>? = references.getOrPut(href) {
        scan(href)?.let { found ->
            if (found.isEmpty()) emptyList() else found.mapTo(ArrayList(found.size)) { resourceByHref[it]?.href ?: it }
        }
    }

    private fun scan(href: String): Set<String>? {
        val resource = resourceByHref[href] ?: return emptySet()
        val type = resource.mediaType.substringBefore(';').trim().lowercase()
        return when {
            type == CSS -> cssByHref[href]?.references?.mapNotNullTo(linkedSetOf()) { it.resolvedHref }.orEmpty()
            type in MARKUP -> scanMarkup(href)
            else -> emptySet()
        }
    }

    private fun scanMarkup(href: String): Set<String>? {
        // A navigation document too large to read as a tree (it is read as a stream when the book is imported) is given to every chapter as it is;
        // what it might itself name (a stylesheet of its own) is not followed, so that one such document does not make every chapter keep the whole book.
        if (href in baseline && (entryByHref[href]?.byteSize ?: 0L) > maximumXmlBytes) return emptySet()
        val entry = entryByHref[href]
        val path = entry?.path
        return if (path == null || entry == null) null else markupReferences.read(entry, path, resourceByHref.keys, maximumXmlBytes, cancellationCheckpoint)
    }

    private companion object {
        const val CSS = "text/css"
        val MARKUP = setOf("application/xhtml+xml", "text/html", "application/xml", "image/svg+xml", "application/smil+xml")
    }
}

/**
 * The graph of a chapter whose documents need [closure] (the hrefs [EpubUnitGraphs] found for them; null when it could not tell): [graph]
 * cut to them, or all of it. What [EpubUnitGraphs.forDocuments] gives, made again from the closure alone (docs/architecture/0011 section 6.2:
 * the metadata blob of a chapter is made again when it is published, without the indexes of the whole book).
 */
internal fun unitGraphOf(graph: EpubPackage, closure: List<String>?): EpubUnitGraph {
    closure ?: return EpubUnitGraph(graph, pruned = false)
    // A cut the package model does not accept is not a reason to refuse the book: it keeps its whole graph.
    return try {
        EpubUnitGraph(prunedGraphOf(graph, closure.toHashSet()), pruned = true, closure = closure)
    } catch (expected: IllegalArgumentException) {
        EpubUnitGraph(graph, pruned = false)
    }
}

private fun prunedGraphOf(graph: EpubPackage, hrefs: Set<String>): EpubPackage {
    val resources = graph.resources.filter { it.href in hrefs }
    val resourceIds = resources.mapTo(hashSetOf(), EpubResource::id)
    val keptItems = graph.manifest.filter { it.resolvedHref in hrefs }
    val keptIds = keptItems.mapTo(hashSetOf(), EpubPackageManifestItem::manifestIdRef)
    val manifest = keptItems.map { item ->
        item.copy(
            fallbackIdRef = item.fallbackIdRef?.takeIf { it in keptIds },
            mediaOverlayIdRef = item.mediaOverlayIdRef?.takeIf { it in keptIds },
        )
    }
    val encryption = graph.encryption?.descriptors?.filter { it.resourceId in resourceIds }
        ?.takeIf { it.isNotEmpty() }?.let(::EpubEncryption)
    return EpubPackage(
        archive = graph.archive,
        packageDocumentId = graph.packageDocumentId,
        resources = resources,
        renditions = graph.renditions,
        encryption = encryption,
        packageMetadata = graph.packageMetadata,
        manifest = manifest,
        spineTocManifestIdRef = graph.spineTocManifestIdRef?.takeIf { it in keptIds },
        navigation = graph.navigation.filter { it.documentHref in hrefs }.map { prunedNavigation(it, hrefs) },
        cssDependencies = graph.cssDependencies.filter { it.stylesheetHref in hrefs }.map { dependency ->
            dependency.copy(references = dependency.references.filter { it.resolvedHref == null || it.resolvedHref in hrefs })
        },
    )
}

/** [document] with the points that lead to a resource this chapter does not have left out. */
private fun prunedNavigation(document: EpubPackageNavigationDocument, hrefs: Set<String>): EpubPackageNavigationDocument =
    document.copy(points = document.points.filter { it.resolvedHref == null || it.resolvedHref in hrefs })

/** Finds what one markup entry reaches ([EpubUnitGraphs]); null when something in the document cannot be read. */
internal fun interface MarkupReferenceReader {
    fun read(entry: EpubArchiveEntry, path: String, known: Set<String>, maximumXmlBytes: Long, checkpoint: () -> Unit): Set<String>?
}

/**
 * Reads the references of a markup entry as the entry is expanded (docs/architecture/0012, problem 9): the elements are given one at a time and
 * none is kept, so what a document costs is what it names, not how many elements it has (a tree of them is what ran a book of dense tables
 * out of memory). A document that cannot be read (not well-formed, over the size of an XML part, more than the elements a tree takes, an
 * encoding other than UTF-8 declared) gives null, as it did when the tree was built, and the chapter keeps every resource instead.
 */
internal object StreamedMarkupReferences : MarkupReferenceReader {
    override fun read(entry: EpubArchiveEntry, path: String, known: Set<String>, maximumXmlBytes: Long, checkpoint: () -> Unit): Set<String>? {
        val scan = MarkupScan(path, known, checkpoint)
        return try {
            streamXml(entry, scan, maximumXmlBytes, checkpoint)
            scan.result()
        } catch (expected: IllegalArgumentException) {
            // A document that is not well-formed XML: the chapter keeps every resource instead.
            null
        }
    }

    private fun streamXml(entry: EpubArchiveEntry, scan: MarkupScan, maximumXmlBytes: Long, checkpoint: () -> Unit) {
        require(entry.byteSize <= maximumXmlBytes) { "EPUB XML exceeds the configured size limit" }
        // A document in UTF-16 (the tree parser reads it; the stream reads UTF-8 only) is read as a tree when it is small enough to be one.
        if (entry.head(2).let { it.size == 2 && isUtf16Mark(it) }) {
            require(entry.byteSize <= MAX_UTF16_TREE_BYTES) { "EPUB XML in UTF-16 is too large to read" }
            scan.visit(BoundedXmlParser.parse(entry.bytesWithin(maximumXmlBytes), maximumXmlBytes, checkpoint))
            return
        }
        entry.streamXml(scan, maximumXmlBytes, checkpoint, MAX_XML_NODES)
    }

    private fun isUtf16Mark(bytes: ByteArray): Boolean =
        bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte() || bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()

    private const val MAX_UTF16_TREE_BYTES = 512L * 1024
}

/** The resources one markup document at [path] reaches, among the [known] hrefs of the package. */
private class MarkupScan(
    private val path: String,
    private val known: Set<String>,
    private val cancellationCheckpoint: () -> Unit,
) : XmlStreamHandler {
    private val found = LinkedHashSet<String>()
    private var readable = true

    /** The text of each open element that is a `style` (its own text, not its children's); null for any other. */
    private val styles = ArrayList<StringBuilder?>()

    /** What was found, or null when something in the document could not be read. */
    fun result(): Set<String>? = found.takeIf { readable }

    /** [element] and everything under it, from a tree. */
    fun visit(element: XmlElement) {
        cancellationCheckpoint()
        start(element, 0)
        element.content.forEach { node ->
            when (node) {
                is XmlContentNode.Text -> text(node.value)
                is XmlContentNode.Element -> visit(node.value)
            }
        }
        end(element, 0)
    }

    override fun start(element: XmlElement, depth: Int) {
        cancellationCheckpoint()
        val name = element.localName.lowercase()
        element.attributes.forEach { (key, value) -> if (key != "xmlns" && !key.startsWith("xmlns:")) attribute(name, key, value) }
        styles += if (name == "style") StringBuilder() else null
    }

    override fun text(text: String) {
        styles.lastOrNull()?.append(text)
    }

    override fun end(element: XmlElement, depth: Int) {
        styles.removeLastOrNull()?.let { addStyle(it.toString()) }
    }

    private fun attribute(elementName: String, key: String, value: String) {
        when (key.substringAfter(':').lowercase()) {
            // A link to another document leads there; it needs nothing of it.
            "href" -> if (elementName != "a" && elementName != "area") add(value)
            "src", "data", "poster" -> add(value)
            "srcset" -> value.split(',').forEach { candidate -> add(candidate.trim().takeWhile { !it.isWhitespace() }) }
            "style" -> addStyle(value)
            else -> Unit
        }
    }

    private fun add(reference: String) {
        resolveOptionalArchivePath(path, reference.trim())?.let(::archiveHref)?.takeIf { it in known }?.let(found::add)
    }

    private fun addStyle(css: String) {
        try {
            BoundedCssReferenceTokenizer(css).references().forEach(::add)
        } catch (expected: IllegalArgumentException) {
            readable = false
        }
    }
}
