package dev.shinsou.kmp.content.acquisition

/** The book around the document being read: its resources, pictures and stylesheets (docs/architecture/0010 section 3.2). */
@Suppress("ReturnCount") // Lookups of resources: each missing piece ends the lookup with nothing.
internal class RichBookEnvironmentImpl(
    private val book: EpubTextBook,
    private val checkpoint: () -> Unit,
) : RichBookEnvironment {
    private val resourceByDecodedHref: Map<String, EpubTextResource> = book.resources.associateBy { percentDecode(it.href) }
    private val spineByDecodedHref: Map<String, Int> = HashMap<String, Int>().also { map ->
        book.spineHrefs.forEachIndexed { index, href -> if (percentDecode(href) !in map) map[percentDecode(href)] = index }
    }
    private val imageIndexByHref = HashMap<String, Int>()
    private val sheets = HashMap<String, ParsedStylesheet?>()
    private val indexes = HashMap<String, CssRuleIndex>()

    /** The pictures the documents showed, in the order they first showed them. */
    val images = ArrayList<RichBookImage>()

    /** The text of the spine document at [href]; null when it is not markup or cannot be read. */
    fun readDocument(href: String): String? {
        val resource = book.resources.firstOrNull { it.href == href } ?: return null
        if (!isMarkupType(resource.mediaType)) return null
        return book.read(href)?.let(::decodeLenient)
    }

    override fun spineIndexOf(href: String): Int? = spineByDecodedHref[href]

    override fun isInlineImage(reference: String): Boolean = reference.startsWith("data:", ignoreCase = true)

    override fun image(documentHref: String, reference: String): ResolvedImage? {
        if (isInlineImage(reference)) return null
        val resolved = resolveReference(documentHref, reference) ?: return null
        val resource = resourceByDecodedHref[resolved] ?: return null
        return imageOf(resource)
    }

    /** The picture of the resource at the package path [href] (as the manifest writes it). */
    fun imageByHref(href: String): ResolvedImage? = resourceByDecodedHref[percentDecode(href)]?.let(::imageOf)

    private fun imageOf(resource: EpubTextResource): ResolvedImage? {
        val type = resource.mediaType.lowercase()
        if (!type.startsWith("image/")) return null
        if (type == "image/svg+xml") return ResolvedImage(-1, 0, 0, vector = true)
        val existing = imageIndexByHref[resource.href]
        if (existing != null) {
            val known = images[existing]
            return ResolvedImage(existing, known.widthPx, known.heightPx, vector = false)
        }
        val head = book.readHead
        val size = (if (head != null) head(resource.href, IMAGE_HEADER_BYTES) else book.read(resource.href))?.let(::readImageSize)
        val index = images.size
        images += RichBookImage(resource.href, type, size?.width ?: 0, size?.height ?: 0)
        imageIndexByHref[resource.href] = index
        return ResolvedImage(index, size?.width ?: 0, size?.height ?: 0, vector = false)
    }

    override fun ruleIndex(sources: List<StyleSource>): CssRuleIndex {
        val key = sources.joinToString("|") { source ->
            when (source) {
                is StyleSource.Link -> source.key
                is StyleSource.Inline -> source.key
            }
        }
        return indexes.getOrPut(key) { buildIndex(sources) }
    }

    private fun buildIndex(sources: List<StyleSource>): CssRuleIndex {
        val rules = ArrayList<CssRule>()
        val visited = HashSet<String>()
        fun add(sheet: ParsedStylesheet) = sheet.rules.forEach { rules += CssRule(it.selector, it.declarations, rules.size) }
        for (source in sources) {
            when (source) {
                is StyleSource.Link -> addLinked(source.href, 0, visited, rules)
                is StyleSource.Inline -> add(parseStylesheet(source.css, 0))
            }
        }
        return CssRuleIndex(rules)
    }

    /** Adds the rules of the stylesheet at [decodedHref], those it imports first. */
    private fun addLinked(decodedHref: String, depth: Int, visited: MutableSet<String>, rules: MutableList<CssRule>) {
        if (depth > MAX_IMPORT_DEPTH || visited.size >= MAX_STYLESHEETS || !visited.add(decodedHref)) return
        val sheet = sheets.getOrPut(decodedHref) { loadSheet(decodedHref) } ?: return
        for (reference in sheet.imports) {
            resolveReference(decodedHref, reference)?.let { addLinked(it, depth + 1, visited, rules) }
        }
        sheet.rules.forEach { rules += CssRule(it.selector, it.declarations, rules.size) }
    }

    private fun loadSheet(decodedHref: String): ParsedStylesheet? {
        checkpoint()
        val resource = resourceByDecodedHref[decodedHref] ?: return null
        val head = book.readHead
        val bytes = (if (head != null) head(resource.href, MAX_STYLESHEET_BYTES + 1) else book.read(resource.href))
            ?.takeIf { it.size <= MAX_STYLESHEET_BYTES } ?: return null
        return decodeLenient(bytes)?.let { parseStylesheet(it, 0) }
    }

    private fun decodeLenient(bytes: ByteArray): String? = try {
        StrictTextDecoder.decode(bytes, cancellationCheckpoint = checkpoint).text
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun isMarkupType(mediaType: String): Boolean = mediaType.lowercase().let {
        it == "application/xhtml+xml" || it == "text/html" || it == "application/xml" || it == "text/xml"
    }

    private companion object {
        const val MAX_IMPORT_DEPTH = 4
        const val MAX_STYLESHEETS = 64
        const val MAX_STYLESHEET_BYTES = 2 * 1024 * 1024

        /** How much of a picture is read to learn its size: the header of every format, and a JPEG's markers up to its frame. */
        const val IMAGE_HEADER_BYTES = 4 * 1024 * 1024
    }
}
