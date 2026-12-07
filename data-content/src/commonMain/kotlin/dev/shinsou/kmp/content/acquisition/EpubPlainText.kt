package dev.shinsou.kmp.content.acquisition

import dev.shinsou.kmp.content.blob.ImportScratchSession

/**
 * Reading an EPUB that holds nothing but text as a TXT (docs/architecture/0009 section 3.10): a pure
 * judgement of whether a book is plain text ([analyzeEpubAsPlainText]) and, when it is, the text it
 * reads as, so the whole TXT pipeline (outline detection, split plan, preview, chapters) can take
 * it from there. Nothing here knows about storage; the book is given as [EpubTextBook].
 */

/** The import id prefix of the text version of an EPUB; the digest of the EPUB file follows. */
public const val EPUB_TEXT_IMPORT_ID_PREFIX: String = "epub-text-v1:"

/**
 * The base import id of the text a file of the SHA-256 [archiveSha256Hex] reads as, which the
 * split plan's `#split-v1:<digest>` is added to ([TextSplitPlan.splitImportId]). It is not the
 * `local-epub:sha256:` id of the EPUB version of the same file, so the two are two titles.
 */
public fun epubTextBaseImportId(archiveSha256Hex: String): String = "$EPUB_TEXT_IMPORT_ID_PREFIX$archiveSha256Hex"

/** One manifest resource of an [EpubTextBook]. */
public class EpubTextResource(
    public val id: String,
    /** The package-relative href, the key [EpubTextBook.read] takes. */
    public val href: String,
    public val mediaType: String,
    public val properties: Set<String> = emptySet(),
)

/**
 * What the judgement needs of an EPUB: its manifest, its spine as hrefs of manifest resources and
 * how to read a resource. [read] returns null for a resource it does not have.
 */
public class EpubTextBook(
    public val resources: List<EpubTextResource>,
    public val spineHrefs: List<String>,
    public val rightToLeft: Boolean,
    public val fixedLayout: Boolean,
    public val read: (href: String) -> ByteArray?,
) {
    /**
     * The first bytes of a resource (at most the count asked), when that is cheaper than all of it: what reads a picture's header or
     * refuses a stylesheet that is too large, in a book whose resources may be large (docs/architecture/0011 stage S7). Null: [read].
     */
    internal var readHead: ((href: String, maxBytes: Int) -> ByteArray?)? = null
        private set

    /** The size of a resource in bytes, when it is known without reading it; null when it is not (every size is then allowed). */
    internal var byteSizeOf: ((href: String) -> Long?)? = null
        private set

    /**
     * A resource given in slices as it is expanded (to [ExpansionSink]), when it can be: a document too large to hold is decoded as it comes
     * (docs/architecture/0012, problem 5). The result is false for a resource it does not have. Null: [read] gives the bytes whole.
     */
    internal var readStream: ExpansionStream? = null
        private set

    /** This book, with the reads of a book whose resources may be large ([readHead], [byteSizeOf]). */
    public fun withLargeReads(
        readHead: (href: String, maxBytes: Int) -> ByteArray?,
        byteSizeOf: (href: String) -> Long?,
    ): EpubTextBook = withLargeReads(readHead, byteSizeOf, null as ExpansionStream?)

    /**
     * [withLargeReads], and a resource given in slices ([accept] is called with each, in order; false for a resource the book does not have):
     * a document too large to hold is decoded as it comes, without its bytes in memory.
     */
    public fun withLargeStreamedReads(
        readHead: (href: String, maxBytes: Int) -> ByteArray?,
        byteSizeOf: (href: String) -> Long?,
        readSlices: (href: String, accept: (bytes: ByteArray, offset: Int, count: Int) -> Unit) -> Boolean,
    ): EpubTextBook = withLargeReads(readHead, byteSizeOf, ExpansionStream { href, sink ->
        readSlices(href) { bytes, offset, count -> sink.accept(bytes, offset, count) }
    })

    internal fun withLargeReads(
        readHead: (href: String, maxBytes: Int) -> ByteArray?,
        byteSizeOf: (href: String) -> Long?,
        readStream: ExpansionStream?,
    ): EpubTextBook = EpubTextBook(resources, spineHrefs, rightToLeft, fixedLayout, read).also {
        it.readHead = readHead
        it.byteSizeOf = byteSizeOf
        it.readStream = readStream
    }

    /** This book, with [fixedLayout] as given and the reads it has. */
    internal fun withFixedLayout(fixedLayout: Boolean): EpubTextBook =
        EpubTextBook(resources, spineHrefs, rightToLeft, fixedLayout, read).also {
            it.readHead = readHead
            it.byteSizeOf = byteSizeOf
            it.readStream = readStream
        }
}

/** Gives the bytes of a resource to a sink, slice by slice; false for a resource that is not there. */
internal fun interface ExpansionStream {
    fun expand(href: String, sink: ExpansionSink): Boolean
}

/** Why an EPUB is not read as text: it has typesetting or media that a plain text would lose. */
public enum class EpubTextRejection {
    /** The book turns its pages right to left (`page-progression-direction="rtl"`). */
    RIGHT_TO_LEFT,

    /** A stylesheet or a style attribute sets a vertical `writing-mode`. */
    VERTICAL_WRITING,

    /** The package is pre-paginated (fixed layout). */
    FIXED_LAYOUT,

    /** Ruby annotations (`ruby`, `rt`, `rp`): a plain text would drop the readings. */
    RUBY,

    /** An image in a spine document (`img`, `image`, `svg`, `picture`) that is not a bare cover page. */
    IMAGE,

    /** Audio or video in a spine document (`audio`, `video`). */
    MEDIA,

    /** An embedded object (`object`, `embed`, `iframe`, `canvas`). */
    EMBEDDED_OBJECT,

    /** Math (`math`). */
    MATH,

    /** A table (`table`). */
    TABLE,

    /** The manifest holds an image that is not a cover, or an audio, video or media overlay resource. */
    MEDIA_RESOURCE,

    /** A spine resource is not an XHTML or HTML document, or could not be read as text. */
    UNREADABLE_DOCUMENT,

    /** The book has no text. */
    EMPTY,

    /** The text is larger than the importer takes. */
    TOO_LARGE,
}

/** Where the text of one spine document lies in [EpubTextAnalysis.PlainText.text]. */
public class EpubTextDocumentRange(
    public val spineIndex: Int,
    public val startUtf16: Int,
    public val endUtf16: Int,
)

/** The judgement of [analyzeEpubAsPlainText]. */
public sealed interface EpubTextAnalysis {
    /**
     * A book of plain text. [text] is its UTF-8 text with `\n` line ends, one line per paragraph
     * (headings between blank lines), the spine documents one after another; [documents] tells where
     * each spine document lies in it (a document without text is an empty range).
     */
    public class PlainText(
        public val text: String,
        public val documents: List<EpubTextDocumentRange>,
    ) : EpubTextAnalysis

    /** A book with typesetting or media; [reason] is the first thing found. */
    public class Rich(public val reason: EpubTextRejection) : EpubTextAnalysis
}

/**
 * Decides whether [book] is plain text and, if so, extracts its text.
 *
 * A book is rich when its spine documents hold an image, svg, audio, video, embedded object, math,
 * table or ruby; when its manifest holds an image or a media resource other than a cover; when it
 * turns pages right to left, is pre-paginated or writes vertically (a stylesheet or a style
 * attribute). A cover is allowed in exactly one form: the first spine document has no text and only
 * a single image (a cover page), or an image is named as a cover by the manifest (`cover-image`) or by
 * its file name and appears in no document. The cover is not kept in the text.
 *
 * The result is deterministic, so the same book gives the same text on every device. Pure, and safe
 * off the main thread; [cancellationCheckpoint] is called often and may throw.
 */
public fun analyzeEpubAsPlainText(
    book: EpubTextBook,
    cancellationCheckpoint: () -> Unit = {},
): EpubTextAnalysis = EpubPlainTextAnalyzer(book, cancellationCheckpoint).analyze()

/**
 * [analyzeEpubAsPlainText] for a book too large to hold its text (docs/architecture/0011 stage S7): the text is handed to [onText] a
 * document at a time, as it is written, and not kept. The judgement is the same; a [EpubTextAnalysis.PlainText] it gives has an empty
 * `text` and the [EpubTextAnalysis.PlainText.documents] of the text [onText] heard.
 */
internal fun analyzeEpubAsPlainTextStreamed(
    book: EpubTextBook,
    cancellationCheckpoint: () -> Unit,
    scratch: ImportScratchSession? = null,
    tuning: LargeReadTuning = LargeReadTuning.DEFAULT,
    onText: (String) -> Unit,
): EpubTextAnalysis = EpubPlainTextAnalyzer(book, cancellationCheckpoint, Int.MAX_VALUE, onText, DocumentOpener(book, scratch, cancellationCheckpoint, tuning), tuning.textPieceChars).analyze()

private class EpubPlainTextAnalyzer(
    private val book: EpubTextBook,
    private val checkpoint: () -> Unit,
    private val limitChars: Int = MAX_EXTRACTED_TEXT_CHARS,
    private val onText: ((String) -> Unit)? = null,
    private val opener: DocumentOpener = DocumentOpener(book, null, checkpoint),
    private val textPieceChars: Int = HtmlTokenizer.TEXT_PIECE_CHARS,
) {
    fun analyze(): EpubTextAnalysis {
        val early = when {
            book.rightToLeft -> EpubTextRejection.RIGHT_TO_LEFT
            book.fixedLayout -> EpubTextRejection.FIXED_LAYOUT
            book.resources.any(::isMediaResource) -> EpubTextRejection.MEDIA_RESOURCE
            stylesheetsWriteVertically() -> EpubTextRejection.VERTICAL_WRITING
            else -> null
        }
        return if (early != null) EpubTextAnalysis.Rich(early) else scanSpine()
    }

    private fun isMediaResource(resource: EpubTextResource): Boolean {
        val type = resource.mediaType.lowercase()
        return type.startsWith("audio/") || type.startsWith("video/") || type == SMIL_MEDIA_TYPE
    }

    private fun isImageResource(resource: EpubTextResource): Boolean =
        resource.mediaType.lowercase().let { it.startsWith("image/") }

    private fun stylesheetsWriteVertically(): Boolean = book.resources
        .filter { it.mediaType.equals(CSS_MEDIA_TYPE, ignoreCase = true) }
        .any { stylesheet ->
            checkpoint()
            val bytes = book.read(stylesheet.href)
            bytes != null && decodeLenient(bytes)?.let(::writesVertically) == true
        }

    private fun scanSpine(): EpubTextAnalysis {
        val emitter = HtmlTextEmitter(limitChars, null, onText)
        val ranges = ArrayList<EpubTextDocumentRange>(book.spineHrefs.size)
        val coverImages = ArrayList<String>()
        val rejection = book.spineHrefs.withIndex().firstNotNullOfOrNull { (index, href) ->
            scanDocument(index, href, emitter, ranges, coverImages)
        }
        return if (rejection != null) EpubTextAnalysis.Rich(rejection) else conclude(emitter, ranges, coverImages)
    }

    /** Reads the spine document [index] into [emitter]; why it makes the book rich, or null when it does not. */
    private fun scanDocument(
        index: Int,
        href: String,
        emitter: HtmlTextEmitter,
        ranges: MutableList<EpubTextDocumentRange>,
        coverImages: MutableList<String>,
    ): EpubTextRejection? {
        checkpoint()
        val start = emitter.length
        val scan = (opener.open(href) ?: return EpubTextRejection.UNREADABLE_DOCUMENT).use { html ->
            readingLines(href) { scanHtml(html.text, emitter, checkpoint, textPieceChars) }
        }
        emitter.endDocument()
        ranges += EpubTextDocumentRange(index, start, emitter.length)
        onText?.invoke(emitter.drain())
        val pictures = scan.pictureReferences.filter { isRealPicture(href, it) }
        val coverPage = index == 0 && emitter.length == start
        val verdict = judge(scan, pictures, isCoverPage = coverPage)
        if (verdict == null && coverPage) coverImages += pictures
        return if (emitter.exceeded) EpubTextRejection.TOO_LARGE else verdict
    }

    /**
     * Why [scan] makes its document rich; null when it does not. An `img` whose source is not an image
     * of the book (a dangling reference, a remote picture the reader never loads) shows nothing and
     * is no picture ([pictures] are the ones that are).
     */
    private fun judge(scan: HtmlScan, pictures: List<String>, isCoverPage: Boolean): EpubTextRejection? {
        val found = scan.rejection ?: EpubTextRejection.IMAGE.takeIf { pictures.isNotEmpty() }
        return when {
            scan.verticalWriting -> EpubTextRejection.VERTICAL_WRITING
            found == null -> null
            // A bare cover page: no text, a single picture and nothing else rich.
            isCoverPage && scan.pictureLike && pictures.size == 1 -> null
            else -> found
        }
    }

    /** Whether [reference], in the document [documentHref], names a picture the book holds (or carries as a data URI). */
    private fun isRealPicture(documentHref: String, reference: String): Boolean =
        reference.startsWith("data:", ignoreCase = true) ||
            resolveReference(documentHref, reference)?.let { resourceByDecodedHref[it] }?.let(::isImageResource) == true

    private val resourceByDecodedHref = book.resources.associateBy { percentDecode(it.href) }

    private fun conclude(
        emitter: HtmlTextEmitter,
        ranges: List<EpubTextDocumentRange>,
        coverImages: List<String>,
    ): EpubTextAnalysis {
        val coverNames = coverImages.map(::fileNameOf).toSet()
        val stray = book.resources.any { resource ->
            isImageResource(resource) && !isCover(resource, coverNames)
        }
        return when {
            stray -> EpubTextAnalysis.Rich(EpubTextRejection.MEDIA_RESOURCE)
            emitter.isBlank -> EpubTextAnalysis.Rich(EpubTextRejection.EMPTY)
            else -> EpubTextAnalysis.PlainText(emitter.finish(), ranges)
        }
    }

    private fun isCover(resource: EpubTextResource, coverPageImages: Set<String>): Boolean {
        val name = fileNameOf(resource.href)
        return "cover-image" in resource.properties ||
            name in coverPageImages ||
            name.substringBeforeLast('.').lowercase().startsWith("cover") ||
            resource.id.lowercase().startsWith("cover")
    }

    private fun decodeLenient(bytes: ByteArray): String? = try {
        StrictTextDecoder.decode(bytes, cancellationCheckpoint = checkpoint).text
    } catch (_: IllegalArgumentException) {
        null
    }
}

internal val VERTICAL_WRITING_MODE = Regex("writing-mode\\s*:\\s*(vertical|tb|sideways)", RegexOption.IGNORE_CASE)

internal fun writesVertically(css: String): Boolean = VERTICAL_WRITING_MODE.containsMatchIn(css)

/** The last segment of [reference], percent-decoded, without a query or fragment. */
internal fun fileNameOf(reference: String): String {
    val path = reference.substringBefore('#').substringBefore('?')
    return percentDecode(path.substringAfterLast('/'))
}

/**
 * The package-relative path (percent-decoded) the [reference] of a document at [documentHref] names;
 * null for an empty one, an absolute URL or one that leaves the package.
 */
internal fun resolveReference(documentHref: String, reference: String): String? {
    val path = reference.substringBefore('#').substringBefore('?').trim()
    val remote = path.startsWith("/") || "://" in path || path.indexOf(':') in 0..URL_SCHEME_MAX
    return if (path.isEmpty() || remote) null else joinPath(percentDecode(documentHref).split('/').dropLast(1), percentDecode(path))
}

/** [relative] below the directory [base]; null when it climbs out of the package. */
internal fun joinPath(base: List<String>, relative: String): String? {
    val segments = ArrayList(base)
    val inside = relative.split('/').all { segment ->
        when (segment) {
            "", "." -> true
            ".." -> segments.removeLastOrNull() != null
            else -> segments.add(segment)
        }
    }
    return if (inside) segments.joinToString("/") else null
}

internal fun percentDecode(value: String): String {
    if ('%' !in value) return value
    val bytes = ArrayList<Byte>(value.length)
    var index = 0
    while (index < value.length) {
        val hex = if (value[index] == '%' && index + 2 < value.length) {
            value.substring(index + 1, index + 3).toIntOrNull(HEX_RADIX)
        } else {
            null
        }
        if (hex != null) {
            bytes += hex.toByte()
            index += PERCENT_ESCAPE_LENGTH
        } else {
            value[index].toString().encodeToByteArray().forEach(bytes::add)
            index++
        }
    }
    return runCatching { bytes.toByteArray().decodeToString(throwOnInvalidSequence = true) }.getOrDefault(value)
}

/** What scanning one document found. */
private class HtmlScan(
    /** The first rich element found, apart from `img` and `image` (which depend on what they point at). */
    val rejection: EpubTextRejection?,
    /** The rich elements found, apart from `img` and `image`, are only `svg`. */
    val pictureLike: Boolean,
    /** The references of the `img` and `image` elements, as written. */
    val pictureReferences: List<String>,
    val verticalWriting: Boolean,
)

/** The elements that end the line before and after them; the headings also leave a blank line. */
internal val BLOCK_ELEMENTS = setOf(
    "p", "div", "li", "ul", "ol", "dl", "dt", "dd", "blockquote", "pre", "section", "article", "aside",
    "header", "footer", "nav", "figure", "figcaption", "hr", "address", "main", "details", "summary",
    "fieldset", "form", "body", "center", "caption", "tr",
)

internal val HEADING_ELEMENTS = setOf("h1", "h2", "h3", "h4", "h5", "h6")

/** The elements a plain text would lose, and why; `img` and `image` depend on what they point at, `svg` is a picture too. */
private val RICH_ELEMENTS: Map<String, EpubTextRejection> = buildMap {
    listOf("ruby", "rt", "rp", "rb", "rtc").forEach { put(it, EpubTextRejection.RUBY) }
    listOf("video", "audio").forEach { put(it, EpubTextRejection.MEDIA) }
    listOf("object", "embed", "iframe", "canvas").forEach { put(it, EpubTextRejection.EMBEDDED_OBJECT) }
    put("svg", EpubTextRejection.IMAGE)
    put("math", EpubTextRejection.MATH)
    put("table", EpubTextRejection.TABLE)
}

/** Reads [html] leniently (it may be XHTML or sloppy HTML) and gives its text to [emitter]. */
private fun scanHtml(html: CharSequence, emitter: HtmlTextEmitter, checkpoint: () -> Unit, textPieceChars: Int): HtmlScan {
    val sink = PlainTextSink(emitter)
    HtmlTokenizer(html, sink, checkpoint, pieceChars = textPieceChars).run()
    return sink.result()
}

/** The plain-text reading of a document: its text into the emitter, and a note of what a plain text would lose. */
private class PlainTextSink(private val emitter: HtmlTextEmitter) : HtmlSink {
    private var inHead = false
    private var preDepth = 0
    private var rejection: EpubTextRejection? = null
    private var pictureLike = true
    private var verticalWriting = false
    private val pictureReferences = ArrayList<String>()

    fun result(): HtmlScan = HtmlScan(rejection, pictureLike, pictureReferences, verticalWriting)

    override fun text(text: String) {
        if (!inHead) emitter.text(text, preDepth > 0)
    }

    override fun rawText(element: String, content: String) {
        if (element == "style" && writesVertically(content)) verticalWriting = true
    }

    override fun startElement(tag: HtmlTag) {
        val name = tag.name
        if (tag.attributes["style"]?.let(::writesVertically) == true) verticalWriting = true
        when (name) {
            "head" -> inHead = !tag.selfClosing
            "body" -> inHead = false
        }
        note(name, tag.attributes)
        if (name == "br") emitter.breakLine()
        if (name == "pre" && !tag.selfClosing) preDepth++
        if (name in HEADING_ELEMENTS) emitter.blankLine() else if (name in BLOCK_ELEMENTS) emitter.breakLine()
    }

    override fun endElement(name: String) {
        when (name) {
            "head" -> inHead = false
            "pre" -> if (preDepth > 0) preDepth--
        }
        if (name in HEADING_ELEMENTS) emitter.blankLine() else if (name in BLOCK_ELEMENTS) emitter.breakLine()
    }

    /** Notes a rich element of a start tag. */
    private fun note(name: String, attributes: Map<String, String>) {
        if (name == "img" || name == "image") {
            pictureReferences += (attributes["src"] ?: attributes["href"] ?: attributes["xlink:href"]).orEmpty()
        } else {
            RICH_ELEMENTS[name]?.let { found ->
                if (rejection == null) rejection = found
                if (name != "svg") pictureLike = false
            }
        }
    }
}

/**
 * [raw] with its HTML character references replaced: numeric ones and the named ones of ordinary
 * prose. An unknown or malformed reference stays as written.
 */
internal fun decodeHtmlEntities(raw: String): String {
    if ('&' !in raw) return raw
    val out = StringBuilder(raw.length)
    var index = 0
    while (index < raw.length) {
        val char = raw[index]
        val semicolon = if (char == '&') semicolonWithin(raw, index) else -1
        val decoded = if (semicolon in index + 2..index + MAX_ENTITY_LENGTH) {
            decodeEntity(raw.substring(index + 1, semicolon))
        } else {
            null
        }
        if (decoded != null) {
            out.append(decoded)
            index = semicolon + 1
        } else {
            out.append(char)
            index++
        }
    }
    return out.toString()
}

/** The index of the first ';' after the '&' at [ampersand] when it is no further than a reference reaches, else -1 (the search goes no further). */
private fun semicolonWithin(raw: String, ampersand: Int): Int {
    val last = minOf(raw.length - 1, ampersand + MAX_ENTITY_LENGTH)
    var at = ampersand + 1
    while (at <= last && raw[at] != ';') at++
    return if (at <= last) at else -1
}

/** What [decodeHtmlEntitiesUpTo] read: the text of what it read, and how many characters of the raw text that was. */
internal class DecodedPiece(val text: String, val consumed: Int)

/**
 * [decodeHtmlEntities] of the first [limit] characters of [raw] and of the character reference that begins before [limit] and ends after it
 * (so the text after what was read begins at a character that is not inside a reference); [raw] reads on past [limit] as far as such a
 * reference reaches. Decoding the pieces of a text this way and putting them together is decoding the text whole.
 */
internal fun decodeHtmlEntitiesUpTo(raw: String, limit: Int): DecodedPiece {
    val out = StringBuilder(limit)
    var index = 0
    while (index < limit && index < raw.length) {
        val char = raw[index]
        val semicolon = if (char == '&') semicolonWithin(raw, index) else -1
        val decoded = if (semicolon in index + 2..index + MAX_ENTITY_LENGTH) {
            decodeEntity(raw.substring(index + 1, semicolon))
        } else {
            null
        }
        if (decoded != null) {
            out.append(decoded)
            index = semicolon + 1
        } else {
            out.append(char)
            index++
        }
    }
    return DecodedPiece(out.toString(), index)
}

private fun decodeEntity(body: String): String? {
    if (body.startsWith("#")) {
        val hex = body.length > 1 && (body[1] == 'x' || body[1] == 'X')
        val code = body.substring(if (hex) 2 else 1).toIntOrNull(if (hex) HEX_RADIX else DECIMAL_RADIX)
        return code?.takeIf { it > 0 && it <= MAX_CODE_POINT && it !in SURROGATE_RANGE }?.let(::codePointString)
    }
    return NAMED_ENTITIES[body]
}

private fun codePointString(code: Int): String =
    if (code < SUPPLEMENTARY_START) {
        code.toChar().toString()
    } else {
        val offset = code - SUPPLEMENTARY_START
        charArrayOf((HIGH_SURROGATE_BASE + (offset shr SURROGATE_SHIFT)).toChar(), (LOW_SURROGATE_BASE + (offset and SURROGATE_MASK)).toChar())
            .concatToString()
    }

private val NAMED_ENTITIES: Map<String, String> = mapOf(
    "amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'",
    "nbsp" to "\u00A0", "ensp" to "\u2002", "emsp" to "\u2003", "thinsp" to "\u2009", "zwnj" to "\u200C", "zwj" to "\u200D",
    "shy" to "\u00AD", "ndash" to "–", "mdash" to "—", "hellip" to "…", "middot" to "·",
    "lsquo" to "‘", "rsquo" to "’", "sbquo" to "‚", "ldquo" to "“", "rdquo" to "”", "bdquo" to "„",
    "laquo" to "«", "raquo" to "»", "lsaquo" to "‹", "rsaquo" to "›",
    "bull" to "•", "deg" to "°", "plusmn" to "±", "times" to "×", "divide" to "÷",
    "copy" to "©", "reg" to "®", "trade" to "™", "sect" to "§", "para" to "¶", "dagger" to "†",
    "cent" to "¢", "pound" to "£", "yen" to "¥", "euro" to "€", "frac12" to "½", "frac14" to "¼",
    "frac34" to "¾", "iexcl" to "¡", "iquest" to "¿", "prime" to "′", "Prime" to "″",
    "larr" to "←", "rarr" to "→", "uarr" to "↑", "darr" to "↓",
    "agrave" to "à", "aacute" to "á", "acirc" to "â", "atilde" to "ã", "auml" to "ä", "aring" to "å",
    "ccedil" to "ç", "egrave" to "è", "eacute" to "é", "ecirc" to "ê", "euml" to "ë",
    "igrave" to "ì", "iacute" to "í", "icirc" to "î", "iuml" to "ï", "ntilde" to "ñ",
    "ograve" to "ò", "oacute" to "ó", "ocirc" to "ô", "otilde" to "õ", "ouml" to "ö",
    "ugrave" to "ù", "uacute" to "ú", "ucirc" to "û", "uuml" to "ü", "szlig" to "ß",
    "Agrave" to "À", "Aacute" to "Á", "Acirc" to "Â", "Auml" to "Ä", "Ccedil" to "Ç",
    "Egrave" to "È", "Eacute" to "É", "Ouml" to "Ö", "Uuml" to "Ü", "Ntilde" to "Ñ",
)

private const val URL_SCHEME_MAX = 10
private const val SMIL_MEDIA_TYPE = "application/smil+xml"
private const val CSS_MEDIA_TYPE = "text/css"
private const val MAX_EXTRACTED_TEXT_CHARS = 24_000_000
private const val MAX_ENTITY_LENGTH = 32
private const val HEX_RADIX = 16
private const val DECIMAL_RADIX = 10
private const val PERCENT_ESCAPE_LENGTH = 3
private const val MAX_CODE_POINT = 0x10FFFF
private const val SUPPLEMENTARY_START = 0x10000
private const val HIGH_SURROGATE_BASE = 0xD800
private const val LOW_SURROGATE_BASE = 0xDC00
private const val SURROGATE_SHIFT = 10
private const val SURROGATE_MASK = 0x3FF
private val SURROGATE_RANGE = 0xD800..0xDFFF
