package dev.shinsou.kmp.content.acquisition

/*
 * An XML part read as a stream (docs/architecture/0012, problem 2): the package document, navigation document or NCX of a book that is
 * larger than [EpubArchiveLimits.maximumXmlBytes] (4 MiB), which is not parsed into a tree whole. [StreamingXmlParser] checks the same things
 * [BoundedXmlParser] does (names, namespaces, entities, characters, DOCTYPE, nesting), a slice of the expanded entry at a time, and
 * gives what it reads to a [XmlStreamHandler], which keeps only what the caller needs. A part within 4 MiB is still read by
 * [BoundedXmlParser], so the books that import now are read exactly as they were.
 */

/** What [StreamingXmlParser] reports: elements as they open and close, and their text in pieces (consecutive pieces are one text). */
internal interface XmlStreamHandler {
    /** [element] has no content (its attributes and names only); [depth] is 0 for the document element. */
    fun start(element: XmlElement, depth: Int)

    fun text(text: String)

    fun end(element: XmlElement, depth: Int)
}

internal class StreamingXmlParser(
    private val handler: XmlStreamHandler,
    private val cancellationCheckpoint: () -> Unit = {},
    private val maximumElements: Int = MAX_STREAMED_XML_ELEMENTS,
) {
    private val decoder = Utf8ChunkDecoder(cancellationCheckpoint)
    private val decoded = StringBuilder()
    private val buffer = StringBuilder()
    private var cursor = 0
    private var firstBytes = true
    private var startChecked = false
    private var carriageReturn = false
    private val stack = ArrayList<OpenElement>()
    private var rootSeen = false
    private var rootClosed = false
    private var doctypeSeen = false
    private var doctypeRootName: String? = null
    private var elementCount = 0
    private var mode = Mode.CONTENT

    /** No more characters come: markup is judged by what there is. */
    private var atEnd = false

    private enum class Mode { CONTENT, COMMENT, CDATA, PROCESSING_INSTRUCTION }

    private class OpenElement(val element: XmlElement, val scope: BoundedXmlParser.NamespaceScope)

    /** The next [length] bytes at [offset] of [bytes]; they are parsed as far as they go. */
    fun feed(bytes: ByteArray, offset: Int, length: Int) {
        val from = offset
        val count = length
        if (firstBytes && count > 0) {
            require(count < 2 || !isUtf16ByteOrderMark(bytes, from)) { "EPUB XML larger than the size read whole must be UTF-8" }
            firstBytes = false
        }
        decoded.setLength(0)
        require(decoder.feed(bytes, from, count, last = false, out = decoded)) { decoder.failure ?: "EPUB XML is not valid UTF-8" }
        append(decoded)
        parseAvailable()
    }

    /** The next characters of a part that is decoded elsewhere ([SemanticXmlStream]): line ends are as [feed] makes them; a surrogate pair is not split between calls. */
    fun feedCharacters(chars: CharSequence) {
        append(chars)
        parseAvailable()
    }

    /** The end of the part: everything must be closed. */
    fun finish() {
        decoded.setLength(0)
        require(decoder.feed(ByteArray(0), 0, 0, last = true, out = decoded)) { decoder.failure ?: "EPUB XML is not valid UTF-8" }
        append(decoded)
        finishCharacters()
    }

    /** The end of the characters [feedCharacters] was given: everything must be closed. */
    fun finishCharacters() {
        if (carriageReturn) {
            buffer.append('\n')
            carriageReturn = false
        }
        atEnd = true
        parseAvailable()
        require(mode == Mode.CONTENT) { "EPUB XML ends inside a comment, CDATA section or processing instruction" }
        val rest = buffer.substring(cursor, buffer.length)
        if (rest.isNotEmpty()) {
            val text = decodeXmlEntities(rest, cancellationCheckpoint)
            if (stack.isEmpty()) require(text.isBlank()) { "EPUB XML contains text outside its document element" } else emitText(text)
            cursor = buffer.length
        }
        require(stack.isEmpty()) { "EPUB XML contains an unclosed element" }
        require(rootSeen) { "EPUB XML has no document element" }
    }

    private fun isUtf16ByteOrderMark(bytes: ByteArray, from: Int): Boolean =
        bytes[from] == 0xFF.toByte() && bytes[from + 1] == 0xFE.toByte() || bytes[from] == 0xFE.toByte() && bytes[from + 1] == 0xFF.toByte()

    /** Appends decoded characters to the buffer, with line ends as the tree parser reads them (CR LF and CR are LF). */
    private fun append(chunk: CharSequence) {
        var index = 0
        // A byte-order mark (U+FEFF) at the very start of the part is not text.
        if (!startChecked && chunk.isNotEmpty()) {
            startChecked = true
            if (chunk[0] == '\uFEFF') index = 1
        }
        if (carriageReturn && chunk.isNotEmpty()) {
            buffer.append('\n')
            carriageReturn = false
            if (chunk[0] == '\n') index = 1
        }
        while (index < chunk.length) {
            val character = chunk[index]
            if (character == '\r') {
                if (index + 1 < chunk.length) {
                    buffer.append('\n')
                    if (chunk[index + 1] == '\n') index++
                } else {
                    carriageReturn = true
                }
            } else {
                buffer.append(character)
            }
            index++
        }
    }

    private fun compact() {
        if (cursor > 0) {
            buffer.deleteRange(0, cursor)
            cursor = 0
        }
    }

    @Suppress("CyclomaticComplexMethod", "LoopWithTooManyJumpStatements") // One pass over the buffer: each mode, then each kind of markup.
    private fun parseAvailable() {
        while (true) {
            cancellationCheckpoint()
            when (mode) {
                Mode.COMMENT -> if (!skipThrough("-->")) break
                Mode.PROCESSING_INSTRUCTION -> if (!skipThrough("?>")) break
                Mode.CDATA -> if (!readCdata()) break
                Mode.CONTENT -> if (!readContent()) break
            }
        }
        compact()
    }

    /** Skips to just after [terminator] in the buffer; false (the buffer kept to its last few characters) while it is not there yet. */
    private fun skipThrough(terminator: String): Boolean {
        val end = buffer.indexOf(terminator, cursor)
        if (end >= 0) {
            cursor = end + terminator.length
            mode = Mode.CONTENT
            return true
        }
        cursor = maxOf(cursor, buffer.length - (terminator.length - 1))
        return false
    }

    private fun readCdata(): Boolean {
        val end = buffer.indexOf("]]>", cursor)
        if (end >= 0) {
            val text = buffer.substring(cursor, end)
            requireValidXmlText(text, cancellationCheckpoint)
            emitText(text)
            cursor = end + 3
            mode = Mode.CONTENT
            return true
        }
        // The text before the last two characters (which may begin the terminator) is final.
        // (Not between the two halves of a character outside the BMP.)
        var safe = buffer.length - 2
        if (safe > cursor && buffer[safe - 1].isHighSurrogate()) safe--
        if (safe > cursor) {
            val text = buffer.substring(cursor, safe)
            requireValidXmlText(text, cancellationCheckpoint)
            emitText(text)
            cursor = safe
        }
        return false
    }

    /** Reads the text up to the next '<' and the markup there; false when more characters are needed. */
    @Suppress("ReturnCount") // Each kind of markup, or the need of more characters.
    private fun readContent(): Boolean {
        val opening = buffer.indexOf("<", cursor)
        if (opening < 0) {
            emitTextUpToPartialEntity()
            return false
        }
        if (opening > cursor) {
            emitText(decodeXmlEntities(buffer.substring(cursor, opening), cancellationCheckpoint))
            cursor = opening
        }
        // Enough characters to tell what the markup is.
        if (!atEnd && buffer.length - cursor < LOOKAHEAD_CHARS) return false
        return when {
            startsWith("<!--") -> {
                cursor += 4
                mode = Mode.COMMENT
                true
            }
            startsWith("<![CDATA[") -> {
                require(stack.isNotEmpty()) { "EPUB XML CDATA must be inside the document element" }
                cursor += "<![CDATA[".length
                mode = Mode.CDATA
                true
            }
            startsWith("<?") -> {
                cursor += 2
                mode = Mode.PROCESSING_INSTRUCTION
                true
            }
            startsWith("</") -> readEndTag()
            startsWith(XML_DOCTYPE_PREFIX) -> readDoctype()
            startsWith("<!") -> throw IllegalArgumentException("EPUB XML declarations and external entities are not allowed")
            else -> readStartTag()
        }
    }

    private fun startsWith(prefix: String): Boolean = buffer.startsWith(prefix, cursor)

    /** Emits the text up to the end of the buffer, except what may begin an entity the next characters finish. */
    private fun emitTextUpToPartialEntity() {
        var end = buffer.length
        val ampersand = buffer.lastIndexOf('&')
        if (ampersand >= cursor && buffer.indexOf(";", ampersand) < 0 && buffer.length - ampersand <= MAX_PARTIAL_ENTITY_CHARS) end = ampersand
        if (end > cursor) {
            emitText(decodeXmlEntities(buffer.substring(cursor, end), cancellationCheckpoint))
            cursor = end
        }
    }

    private fun emitText(text: String) {
        if (text.isEmpty()) return
        if (stack.isEmpty()) {
            require(text.isBlank()) { "EPUB XML contains text outside its document element" }
        } else {
            handler.text(text)
        }
    }

    private fun readEndTag(): Boolean {
        val end = buffer.indexOf(">", cursor + 2)
        if (end < 0) {
            require(buffer.length - cursor <= MAX_XML_NAME_CHARS + 4) { "EPUB XML end tag is too large" }
            return false
        }
        require(end - cursor <= MAX_XML_NAME_CHARS + 4) { "EPUB XML end tag is too large" }
        val name = buffer.substring(cursor + 2, end).trim()
        require(XML_NAME.matches(name)) { "EPUB XML end tag name is invalid" }
        val open = stack.removeLastOrNull() ?: throw IllegalArgumentException("EPUB XML closes an element that was not opened")
        require(open.element.qualifiedName == name) { "EPUB XML element nesting is invalid" }
        cursor = end + 1
        handler.end(open.element, stack.size)
        if (stack.isEmpty()) rootClosed = true
        return true
    }

    private fun readDoctype(): Boolean {
        val bodyStart = cursor + XML_DOCTYPE_PREFIX.length
        require(stack.isEmpty() && !rootSeen) { "EPUB XML DOCTYPE must precede the document element" }
        require(!doctypeSeen) { "EPUB XML contains more than one DOCTYPE" }
        if (bodyStart < buffer.length) require(buffer[bodyStart].isWhitespace()) { "EPUB XML DOCTYPE is malformed" }
        val end = if (bodyStart < buffer.length) findDoctypeEnd(bodyStart) else -1
        if (end >= 0) {
            require(end - cursor + 1 <= MAX_XML_DOCTYPE_CHARS) { "EPUB XML DOCTYPE is too large" }
            doctypeRootName = validateXmlDoctypeBody(buffer.substring(bodyStart, end), cancellationCheckpoint)
            doctypeSeen = true
            cursor = end + 1
        }
        return end >= 0
    }

    /** The index of the '>' that ends the DOCTYPE whose body begins at [bodyStart] (quotes respected, no internal subset), or -1 while it is not in the buffer. */
    private fun findDoctypeEnd(bodyStart: Int): Int {
        var quote: Char? = null
        var index = bodyStart
        while (index < buffer.length) {
            require(index - cursor <= MAX_XML_DOCTYPE_CHARS) { "EPUB XML DOCTYPE is too large" }
            val value = buffer[index]
            when {
                quote != null && value == quote -> quote = null
                quote == null && (value == '\'' || value == '"') -> quote = value
                quote == null && value == '>' -> return index
                quote == null && (value == '[' || value == '<') ->
                    throw IllegalArgumentException("EPUB XML DOCTYPE internal subsets and declarations are not allowed")
                value.isISOControl() && !value.isWhitespace() -> throw IllegalArgumentException("EPUB XML DOCTYPE contains an invalid character")
            }
            index++
        }
        return -1
    }

    private fun readStartTag(): Boolean {
        val end = findTagEnd(cursor + 1)
        if (end < 0) {
            require(buffer.length - cursor <= MAX_XML_TAG_CHARS) { "EPUB XML start tag is too large" }
            return false
        }
        require(end - cursor <= MAX_XML_TAG_CHARS) { "EPUB XML start tag is too large" }
        var body = buffer.substring(cursor + 1, end)
        val trimmedEnd = body.trimEnd().length
        val selfClosing = trimmedEnd > 0 && body[trimmedEnd - 1] == '/'
        if (selfClosing) body = body.substring(0, trimmedEnd - 1)
        val parsed = parseXmlTagBody(body, cancellationCheckpoint)
        elementCount++
        require(elementCount <= maximumElements) { "EPUB XML contains too many elements" }
        require(stack.size < MAX_XML_DEPTH) { "EPUB XML nesting is too deep" }
        val scope = BoundedXmlParser.NamespaceScope.child(parent = stack.lastOrNull()?.scope, attributes = parsed.second)
        val namespaceInfo = scope.resolveElement(parsed.first, parsed.second)
        val element = XmlElement(
            qualifiedName = parsed.first,
            namespaceUri = namespaceInfo.elementNamespaceUri,
            attributes = parsed.second,
            attributeNamespaceUris = namespaceInfo.attributeNamespaceUris,
            content = emptyList(),
        )
        if (stack.isEmpty()) {
            require(!rootSeen) { "EPUB XML contains more than one document element" }
            require(doctypeRootName == null || doctypeRootName == parsed.first) { "EPUB XML DOCTYPE root does not match the document element" }
            rootSeen = true
        }
        handler.start(element, stack.size)
        cursor = end + 1
        if (selfClosing) {
            handler.end(element, stack.size)
            if (stack.isEmpty()) rootClosed = true
        } else {
            stack += OpenElement(element, scope)
        }
        return true
    }

    /** The index of the '>' that ends the tag whose name begins at [from] (quotes respected), or -1 while it is not in the buffer. */
    private fun findTagEnd(from: Int): Int {
        var quote: Char? = null
        var index = from
        while (index < buffer.length) {
            val value = buffer[index]
            when {
                quote != null && value == quote -> quote = null
                quote == null && (value == '\'' || value == '"') -> quote = value
                quote == null && value == '>' -> return index
            }
            index++
        }
        return -1
    }

    private companion object {
        const val LOOKAHEAD_CHARS = 9
        const val MAX_PARTIAL_ENTITY_CHARS = 40
    }
}

/** How many elements one streamed XML part may have: the same number whatever its size (which is bounded already), so a part of tiny elements cannot take the heap. */
internal const val MAX_STREAMED_XML_ELEMENTS: Int = 2_000_000

/**
 * Feeds the expanded body of [entry] (at most [maximumBytes]) to a [StreamingXmlParser] with [handler], checking its encoding declaration as
 * the tree parser does. Everything the handler needs is kept by it; the entry itself is read once, in slices.
 */
internal fun EpubArchiveEntry.streamXml(
    handler: XmlStreamHandler,
    maximumBytes: Long,
    cancellationCheckpoint: () -> Unit = {},
    maximumElements: Int = MAX_STREAMED_XML_ELEMENTS,
) {
    require(byteSize <= maximumBytes) { "EPUB XML exceeds the configured size limit" }
    val parser = StreamingXmlParser(handler, cancellationCheckpoint, maximumElements)
    var declarationChecked = false
    expand { buffer, offset, count ->
        if (!declarationChecked) {
            declarationChecked = true
            checkDeclaredEncoding(buffer, offset, count)
        }
        parser.feed(buffer, offset, count)
    }
    parser.finish()
}

/** An XML declaration may only name UTF-8 for a part that is streamed ([StreamingXmlParser] reads nothing else). */
private fun checkDeclaredEncoding(bytes: ByteArray, offset: Int, count: Int) {
    val head = bytes.decodeToString(offset, offset + minOf(count, MAX_DECLARATION_SCAN + 3))
    val declaration = XML_DECLARATION.find(head.trimStart('﻿').take(MAX_DECLARATION_SCAN)) ?: return
    val encoding = XML_ENCODING.find(declaration.value)?.groupValues?.get(2) ?: return
    require(encoding.equals("UTF-8", ignoreCase = true) || encoding.equals("UTF8", ignoreCase = true)) {
        "EPUB XML declares an unsupported or conflicting encoding"
    }
}

/**
 * The tree of the parts of a package document that parsing a book needs ([EpubAcquisitionService.parsePackage]): the document element with its
 * attributes, `metadata` with the elements that say the identifier, title, language and rendition, `manifest` with its `item`s (only the
 * attributes a manifest item has) and `spine` with its `itemref`s. The rest (guide, bindings, collections, every other metadata element) is
 * not kept, so what the package code reads is what it reads of a whole tree, and the tree is a fraction of one.
 */
internal class PackageDocumentReducer(
    /** More `item`s than this are refused as soon as they are counted ([tooManyItems] says why), before the tree of them is built. */
    private val maximumItems: Int = Int.MAX_VALUE,
    private val tooManyItems: (limit: Int) -> Throwable = { IllegalArgumentException("EPUB package document has too many items") },
) : XmlStreamHandler {
    private class Frame(val element: XmlElement, val kept: Boolean) {
        val children = ArrayList<XmlContentNode>()
        var text: StringBuilder? = null
    }

    private val frames = ArrayList<Frame>()
    private var root: XmlElement? = null
    private var insideMetadata = false
    private var metadataDepth = -1
    private var keptElements = 0
    private var itemCount = 0

    val document: XmlElement get() = checkNotNull(root) { "EPUB XML has no document element" }

    private fun nearestKept(): Frame? = frames.lastOrNull { it.kept }

    override fun start(element: XmlElement, depth: Int) {
        val kept = keeps(element, depth)
        if (depth == 1 && element.isOpf("metadata")) {
            insideMetadata = true
            metadataDepth = depth
        }
        if (kept && depth > 0) count(element, depth)
        frames += Frame(if (kept) reduced(element, depth) else element, kept)
    }

    /** Whether the package code reads [element] (at [depth]) of the document. */
    private fun keeps(element: XmlElement, depth: Int): Boolean {
        val parent = frames.lastOrNull()
        return when {
            depth == 0 -> true
            depth == 1 -> element.isOpf("metadata") || element.isOpf("manifest") || element.isOpf("spine")
            insideMetadata -> element.isMetadataValue()
            parent == null || !parent.kept -> false
            parent.element.isOpf("manifest") -> element.isOpf("item")
            parent.element.isOpf("spine") -> element.isOpf("itemref")
            else -> false
        }
    }

    /** Counts a kept element, and refuses the document when it has more than it may. */
    private fun count(element: XmlElement, depth: Int) {
        keptElements++
        require(keptElements <= MAX_PACKAGE_ELEMENTS) { "EPUB package document has too many items" }
        val isItem = depth == 2 && !insideMetadata && element.localName == "item"
        if (isItem) {
            itemCount++
            if (itemCount > maximumItems) throw tooManyItems(maximumItems)
        }
    }

    /**
     * The element a manifest item or itemref keeps of itself: the attributes the package code reads, and no more. A package of 50,000
     * items keeps 100,000 of them (docs/architecture/0011 section 6.2), so the names are shared ones and the attributes a small array
     * map: what is left of an element is its values.
     */
    private fun reduced(element: XmlElement, depth: Int): XmlElement {
        if (depth < 2 || insideMetadata) return element
        val keptNames = if (element.localName == "item") ITEM_ATTRIBUTES else ITEMREF_ATTRIBUTES
        val names = ArrayList<String>(keptNames.size)
        val values = ArrayList<String>(keptNames.size)
        // In the document's order, as a filter of its attributes keeps them; each name is the shared one of [keptNames].
        element.attributes.forEach { (name, value) ->
            keptNames.firstOrNull { it == name }?.let { shared ->
                names += shared
                values += value
            }
        }
        return XmlElement(
            qualifiedName = sharedNames.getOrPut(element.qualifiedName) { element.qualifiedName },
            namespaceUri = element.namespaceUri?.let { uri -> sharedNames.getOrPut(uri) { uri } },
            attributes = ArrayMap(names.toTypedArray(), values.toTypedArray()),
            attributeNamespaceUris = emptyMap(),
            content = emptyList(),
        )
    }

    /** The one instance of each element name and namespace of the reduced elements. */
    private val sharedNames = HashMap<String, String>()

    override fun text(text: String) {
        val frame = frames.lastOrNull() ?: return
        if (!frame.kept || !insideMetadata || frame.element.isOpf("metadata")) return
        val builder = frame.text ?: StringBuilder().also { frame.text = it }
        if (builder.length < MAX_METADATA_TEXT_CHARS) builder.append(text.take(MAX_METADATA_TEXT_CHARS - builder.length))
    }

    override fun end(element: XmlElement, depth: Int) {
        val frame = frames.removeAt(frames.lastIndex)
        if (depth == metadataDepth) {
            insideMetadata = false
            metadataDepth = -1
        }
        if (!frame.kept) return
        val content = ArrayList<XmlContentNode>(frame.children.size + 1)
        frame.text?.let { content += XmlContentNode.Text(it.toString()) }
        content += frame.children
        val built = XmlElement(
            qualifiedName = frame.element.qualifiedName,
            namespaceUri = frame.element.namespaceUri,
            attributes = frame.element.attributes,
            attributeNamespaceUris = frame.element.attributeNamespaceUris,
            content = content,
        )
        val parent = nearestKept()
        if (parent == null) root = built else parent.children += XmlContentNode.Element(built)
    }

    private fun XmlElement.isOpf(local: String): Boolean = hasExpandedName(OPF_NAMESPACE_URI, local)

    private fun XmlElement.isMetadataValue(): Boolean =
        hasExpandedName(DC_NAMESPACE_URI, "identifier") || hasExpandedName(DC_NAMESPACE_URI, "title") ||
            hasExpandedName(DC_NAMESPACE_URI, "language") || hasExpandedName(OPF_NAMESPACE_URI, "meta")

    private companion object {
        val ITEM_ATTRIBUTES = setOf("id", "href", "media-type", "properties", "fallback", "media-overlay")
        val ITEMREF_ATTRIBUTES = setOf("idref", "linear", "properties")
        const val MAX_METADATA_TEXT_CHARS = 4_200
        const val MAX_PACKAGE_ELEMENTS = 400_000
    }
}

/**
 * The points of the table of contents of an EPUB 3 navigation document, as [EpubAcquisitionService] reads them from a tree: those of its
 * first `nav` with the type `toc` (the page list, the landmarks and the rest of the document are skipped), each with its label (cut to
 * [MAX_STREAMED_LABEL_CHARS]), its href and the number of lists it lies in below the first. At most [maximumPoints] are kept.
 */
internal class NavigationDocumentReader(private val maximumPoints: Int) : XmlStreamHandler {
    val points = ArrayList<RawPoint>()
    var tocFound = false
        private set

    /** More points were in the table of contents than [maximumPoints]; the rest were left out. */
    var truncated = false
        private set

    private var tocDepth = -1
    private var tocDone = false
    private var lists = 0
    private var anchorDepth = -1
    private var anchorHref: String? = null
    private val label = StringBuilder()
    private var labelLength = 0
    private val listDepths = ArrayList<Int>()

    override fun start(element: XmlElement, depth: Int) {
        if (depth == 0) {
            require(element.hasExpandedName(XHTML_NAMESPACE_URI, "html") || element.hasExpandedName(XHTML_NAMESPACE_URI, "nav")) {
                "EPUB navigation document has the wrong root element"
            }
        }
        when {
            tocDone || anchorDepth >= 0 -> Unit
            !tocFound -> if (element.hasExpandedName(XHTML_NAMESPACE_URI, "nav") && isToc(element)) {
                tocFound = true
                tocDepth = depth
            }
            element.hasExpandedName(XHTML_NAMESPACE_URI, "a") -> {
                // An anchor is not entered, with or without an href (it is only a point when it has one).
                anchorDepth = depth
                anchorHref = element.attribute("href")?.takeIf(String::isNotBlank)
                label.setLength(0)
                labelLength = 0
            }
            element.hasExpandedName(XHTML_NAMESPACE_URI, "ol") -> {
                lists++
                listDepths += depth
            }
        }
    }

    private fun isToc(nav: XmlElement): Boolean =
        nav.attribute(EPUB_OPS_NAMESPACE_URI, "type")?.split(Regex("\\s+"))?.any { it == "toc" } == true

    override fun text(text: String) {
        if (anchorDepth < 0 || labelLength >= STORED_LABEL_SCAN_CHARS) return
        val take = text.take(STORED_LABEL_SCAN_CHARS - labelLength)
        label.append(take)
        labelLength += take.length
    }

    override fun end(element: XmlElement, depth: Int) {
        if (tocDone || !tocFound) return
        if (anchorDepth == depth) {
            val href = anchorHref
            if (href != null) {
                if (points.size < maximumPoints) {
                    points += RawPoint(label.toString().trim().cutLabel(), href, (lists - 1).coerceAtLeast(0))
                } else {
                    truncated = true
                }
            }
            anchorDepth = -1
            anchorHref = null
        } else if (anchorDepth < 0 && listDepths.lastOrNull() == depth) {
            listDepths.removeAt(listDepths.lastIndex)
            lists--
        }
        if (depth == tocDepth) tocDone = true
    }
}

/** A navigation point as a streamed document gives it; [EpubAcquisitionService] resolves its href. */
internal class RawPoint(val label: String, val href: String, val level: Int)

/**
 * The points of an NCX as [EpubAcquisitionService] reads them from a tree, in document order: each `navPoint` that has a `content` with a
 * `src` gives a point with the text of its (first) `navLabel`, cut to [MAX_STREAMED_LABEL_CHARS], and the number of `navPoint`s it lies in
 * as its level. A label and a content are those of the innermost `navPoint` they lie in (a tree reader takes the first of the whole subtree,
 * which is the same in every NCX that puts the label before the points it holds). At most [maximumPoints] are kept.
 */
internal class NcxReader(private val maximumPoints: Int) : XmlStreamHandler {
    val points = ArrayList<RawPoint?>()
    var rootSeen = false
        private set

    /** More points were in the NCX than [maximumPoints]; the rest were left out. */
    var truncated = false
        private set

    private class PointFrame(val slot: Int, val level: Int) {
        var label: String? = null
        var src: String? = null
        var labelBound = false
        var contentBound = false
    }

    private val frames = ArrayList<PointFrame>()
    private var navLabelDepth = -1
    private var textDepth = -1
    private val label = StringBuilder()
    private var labelLength = 0
    private var kept = 0

    override fun start(element: XmlElement, depth: Int) {
        if (depth == 0) {
            require(element.hasExpandedName(NCX_NAMESPACE_URI, "ncx")) { "EPUB NCX document has the wrong root element" }
            rootSeen = true
        }
        when {
            element.hasExpandedName(NCX_NAMESPACE_URI, "navPoint") -> {
                val slot = if (kept < maximumPoints) {
                    points += null
                    kept++
                    points.lastIndex
                } else {
                    truncated = true
                    -1
                }
                frames += PointFrame(slot, frames.size)
            }
            element.hasExpandedName(NCX_NAMESPACE_URI, "navLabel") -> frames.lastOrNull()?.takeIf { !it.labelBound }?.let {
                it.labelBound = true
                navLabelDepth = depth
            }
            element.hasExpandedName(NCX_NAMESPACE_URI, "text") && navLabelDepth >= 0 && textDepth < 0 &&
                frames.lastOrNull()?.label == null -> {
                textDepth = depth
                label.setLength(0)
                labelLength = 0
            }
            element.hasExpandedName(NCX_NAMESPACE_URI, "content") -> frames.lastOrNull()?.takeIf { !it.contentBound }?.let {
                it.contentBound = true
                it.src = element.attribute("src")?.takeIf(String::isNotBlank)
            }
        }
    }

    override fun text(text: String) {
        if (textDepth < 0 || labelLength >= STORED_LABEL_SCAN_CHARS) return
        val take = text.take(STORED_LABEL_SCAN_CHARS - labelLength)
        label.append(take)
        labelLength += take.length
    }

    override fun end(element: XmlElement, depth: Int) {
        when {
            depth == textDepth -> {
                frames.lastOrNull()?.label = label.toString().trim().cutLabel()
                textDepth = -1
            }
            depth == navLabelDepth -> navLabelDepth = -1
            element.hasExpandedName(NCX_NAMESPACE_URI, "navPoint") -> {
                val frame = frames.removeAt(frames.lastIndex)
                val src = frame.src
                if (frame.slot >= 0 && src != null) points[frame.slot] = RawPoint(frame.label.orEmpty(), src, frame.level)
            }
        }
    }

    /** The points that have a `src`, in document order. */
    fun result(): List<RawPoint> = points.filterNotNull()
}

/** The characters of a label the readers keep while a point is read; the stored label is cut shorter ([cutLabel]). */
private const val STORED_LABEL_SCAN_CHARS: Int = 4_200

/** The label of a navigation point of a navigation too large to be read as a tree: as long as a chapter title may be, whole characters. */
internal const val MAX_STREAMED_LABEL_CHARS: Int = 200

private fun String.cutLabel(): String {
    if (length <= MAX_STREAMED_LABEL_CHARS) return this
    val cut = take(MAX_STREAMED_LABEL_CHARS)
    return (if (cut.last().isHighSurrogate()) cut.dropLast(1) else cut).trimEnd()
}

/** A read-only map of a few entries in two arrays, in their order (what a reduced package element keeps: [PackageDocumentReducer]). */
private class ArrayMap(private val keyArray: Array<String>, private val valueArray: Array<String>) : AbstractMap<String, String>() {
    override val entries: Set<Map.Entry<String, String>>
        get() = keyArray.indices.mapTo(LinkedHashSet(keyArray.size)) { index -> Entry(keyArray[index], valueArray[index]) }

    override val size: Int get() = keyArray.size

    override fun get(key: String): String? {
        for (index in keyArray.indices) if (keyArray[index] == key) return valueArray[index]
        return null
    }

    override fun containsKey(key: String): Boolean = keyArray.any { it == key }

    override val keys: Set<String> get() = keyArray.toCollection(LinkedHashSet(keyArray.size))

    private class Entry(override val key: String, override val value: String) : Map.Entry<String, String> {
        override fun equals(other: Any?): Boolean = other is Map.Entry<*, *> && other.key == key && other.value == value
        override fun hashCode(): Int = key.hashCode() xor value.hashCode()
        override fun toString(): String = "$key=$value"
    }
}
