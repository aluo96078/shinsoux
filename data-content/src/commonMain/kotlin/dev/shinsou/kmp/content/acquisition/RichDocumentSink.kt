package dev.shinsou.kmp.content.acquisition

import dev.shinsou.kmp.domain.content.RichAlign
import dev.shinsou.kmp.domain.content.RichBlock
import dev.shinsou.kmp.domain.content.RichBlockKind
import dev.shinsou.kmp.domain.content.RichMarkKind
import dev.shinsou.kmp.domain.content.RichObject
import dev.shinsou.kmp.domain.content.RichObjectKind
import dev.shinsou.kmp.domain.content.RichSpanKind
import dev.shinsou.kmp.domain.content.RichTextLayoutCodec

/** A picture of the book a document refers to; [index] is its place among the book's images. */
internal class ResolvedImage(val index: Int, val widthPx: Int, val heightPx: Int, val vector: Boolean)

/** A stylesheet a document uses: linked, or written in the document. */
internal sealed interface StyleSource {
    class Link(val href: String) : StyleSource {
        val key: String get() = "L:$href"
    }

    class Inline(val css: String) : StyleSource {
        val key: String get() = "I:${css.hashCode()}:${css.length}"
    }
}

/** What reading a document needs of the book around it. */
internal interface RichBookEnvironment {
    /** The spine index of the document at [href] (a package path, percent-decoded); null when it is not in the spine. */
    fun spineIndexOf(href: String): Int?

    /** The picture [reference] (of the document at [documentHref]) names; null when it names none of the book. */
    fun image(documentHref: String, reference: String): ResolvedImage?

    /** Whether [reference] is a picture written into the document (`data:`), which the rich reading leaves out. */
    fun isInlineImage(reference: String): Boolean

    fun ruleIndex(sources: List<StyleSource>): CssRuleIndex
}

private class Frame(
    val name: String,
    val style: CssStyle,
    val isBlock: Boolean,
    val spans: List<OpenSpan>,
) {
    var heading: Int = 0
    var isList: Boolean = false
    var ordered: Boolean = false
    var counter: Int = 0
    var number: Int = 0
    var isNote: Boolean = false
    var firstBlock: Int = -1
    var lastBlock: Int = -1
    var rubyBase: OpenSpan? = null
    val rbSegments = ArrayList<IntRange>()
    var rbStart: Int = -1
    var rtCount: Int = 0
    var isCellRoot: Boolean = false

    /** The element is one of the [CssElement]s the selectors are matched against (those deeper than the nesting limit are not). */
    var inCssChain: Boolean = true
}

private class TableState(val firstBlock: Int) {
    val rows = ArrayList<MutableList<CellDraft>>()
    var cells = 0
    var merged = 0
    var columns = 0
    var nested = false
}

/** The cells of the row being read. */
private class RowHolder(val cells: MutableList<CellDraft> = ArrayList())

private class CellState(val startBlock: Int, val colSpan: Int, val rowSpan: Int, val header: Boolean)

/** The same text as [RichBlock] says a line is, before it is a block. */
private class Classification(val kind: RichBlockKind, val level: Int, val ordered: Boolean, val number: Int)

/**
 * Reads one spine document for the rich reading: it writes the text the plain-text reading writes
 * (the same breaks at the same tags, through the shared [HtmlTextEmitter]) and, besides, notes what the
 * markup and the styles say about it. See docs/architecture/0010 section 3.2 and 3.3.
 */
@Suppress("LargeClass") // One state machine: the open elements, spans, tables and lines of a document share their state.
internal class RichDocumentSink(
    private val builder: RichBookBuilder,
    val documentIndex: Int,
    private val href: String,
    private val environment: RichBookEnvironment,
    initialSources: List<StyleSource>,
) : HtmlSink {
    private val emitter = builder.emitter
    private val frames = ArrayList<Frame>()
    private val cssAncestors = ArrayList<CssElement>()
    private val sources = ArrayList(initialSources)
    private val seenSources = HashSet<String>().also { set -> initialSources.forEach { set += sourceKey(it) } }
    private var ruleIndex: CssRuleIndex = environment.ruleIndex(sources)
    private var inHead = false
    private var preDepth = 0
    private var suppressName: String? = null
    private var suppressDepth = 0
    private val rtText = StringBuilder()
    private var svgImage: ResolvedImage? = null
    private var svgWidth = 0
    private var svgHeight = 0
    private val tableStack = ArrayList<TableState>()
    private var cell: CellState? = null
    private var row: RowHolder? = null

    var htmlStyle: CssStyle? = null
        private set
    var bodyStyle: CssStyle? = null
        private set
    var textChars: Int = 0
        private set
    var mediaObjects: Int = 0
        private set
    var droppedInlineImages: Int = 0
        private set
    var vectorObjects: Int = 0
        private set
    var tableCount: Int = 0
        private set
    var linearTableCount: Int = 0
        private set
    var mathCount: Int = 0
        private set
    /** Whether the document says it is written from the left (`vertical-lr`). */
    val leftToRight: Boolean
        get() = (bodyStyle?.takeIf { it.writingModeDeclared } ?: htmlStyle?.takeIf { it.writingModeDeclared })?.writingMode == CssWritingMode.VERTICAL_LR
    private var baseScaleMilli: Int = CssStyle.DEFAULT_SCALE_MILLI
    private val rootStyle = CssStyle()

    private fun sourceKey(source: StyleSource): String = when (source) {
        is StyleSource.Link -> source.key
        is StyleSource.Inline -> source.key
    }

    private fun addSource(source: StyleSource) {
        if (!seenSources.add(sourceKey(source))) return
        sources += source
        ruleIndex = environment.ruleIndex(sources)
    }

    // ---- Events ----

    override fun text(text: String) {
        when {
            inHead -> Unit
            suppressName == "rt" -> rtText.append(text).append(' ')
            suppressName != null -> Unit
            else -> emitter.text(text, preDepth > 0)
        }
    }

    override fun textPart(text: String) {
        // The pieces of one text in a ruby reading are one reading: its end comes with the last piece.
        if (!inHead && suppressName == "rt") rtText.append(text) else text(text)
    }

    override fun rawText(element: String, content: String) {
        if (element == "style" && suppressName == null) addSource(StyleSource.Inline(content))
    }

    override fun startElement(tag: HtmlTag) {
        val name = tag.name
        when (name) {
            "head" -> inHead = !tag.selfClosing
            "body" -> inHead = false
        }
        when {
            suppressName != null -> startSuppressed(name, tag)
            isStrayTag(tag) -> restoreStrayTag(tag)
            else -> startRegular(tag)
        }
    }

    private fun startSuppressed(name: String, tag: HtmlTag) {
        if (name == suppressName && !tag.selfClosing && name !in VOID_ELEMENTS) suppressDepth++
        if (suppressName == "svg" && (name == "image" || name == "img")) noteSvgImage(tag)
    }

    private fun restoreStrayTag(tag: HtmlTag) {
        emitter.insertInline(strayTagText(tag))
        builder.restoredTags++
    }

    @Suppress("CyclomaticComplexMethod") // The order of what a start tag does is the order of these steps.
    private fun startRegular(tag: HtmlTag) {
        val name = tag.name
        if (name == "link") noteLink(tag)
        if (name == "br") lineBreak()
        if (name == "pre" && !tag.selfClosing) preDepth++
        val isBlock = isBlockElement(name)
        // The line before the element ends first, while the elements it was written in are still open.
        if (isBlock) breakBefore(name)
        if (name == "table" && !tag.selfClosing) startTable()
        if (name in PARAGRAPH_CLOSERS) closeOpenParagraph()
        if (name == "li" || name == "dt" || name == "dd") closeOpenItem(name)
        val parentStyle = frames.lastOrNull()?.style ?: rootStyle
        val style = computeStyle(tag, parentStyle)
        if (name == "tr" && !tag.selfClosing) startRow()
        if (name == "hr") builder.addMark(RichMarkKind.RULE)
        if (isBlock && style.pageBreakBefore) builder.addMark(RichMarkKind.PAGE_BREAK)
        recordAnchor(tag)
        if (startSpecial(tag)) return
        if (tag.selfClosing || name in ELEMENTS_WITHOUT_CONTENT_FRAME) {
            if (name == "img") placeImage(tag, style)
            return
        }
        push(tag, style, parentStyle, isBlock)
    }

    /** Elements with a meaning of their own; true when the element has been dealt with and gets no frame. */
    private fun startSpecial(tag: HtmlTag): Boolean {
        val name = tag.name
        return when {
            name == "svg" -> {
                beginSuppress("svg", tag)
                svgImage = null
                svgWidth = tag.attributes["width"]?.let(::attributePixels) ?: 0
                svgHeight = tag.attributes["height"]?.let(::attributePixels) ?: 0
                true
            }
            name in MEDIA_ELEMENTS || name == "embed" -> {
                placeMedia(tag)
                if (name != "embed") beginSuppress(name, tag)
                true
            }
            name == "math" -> {
                startMath(tag)
                true
            }
            name == "rp" || name == "rtc" -> {
                beginSuppress(name, tag)
                true
            }
            name == "rt" -> {
                rtText.setLength(0)
                beginSuppress("rt", tag)
                true
            }
            else -> false
        }
    }

    private fun beginSuppress(name: String, tag: HtmlTag) {
        if (tag.selfClosing || name in VOID_ELEMENTS) return
        suppressName = name
        suppressDepth = 1
    }

    override fun endElement(name: String) {
        if (suppressName != null) {
            endSuppressed(name)
            return
        }
        if (name == "head") inHead = false
        val index = frames.indexOfLast { it.name == name }
        if (index < 0) {
            endBreak(name)
            return
        }
        for (position in frames.lastIndex downTo index) builder.closeFrameSpans(frames[position].spans)
        // The line ends while the elements it was written in are still open.
        endBreak(name)
        while (frames.lastIndex >= index) closeTop(spansClosed = true)
    }

    private fun endSuppressed(name: String) {
        if (name != suppressName) return
        if (--suppressDepth > 0) return
        suppressName = null
        when (name) {
            "svg" -> endSvg()
            "rt" -> endRt()
        }
    }

    /** Ends the document: whatever is open ends, and the last line is written. */
    fun finish() {
        suppressName = null
        emitter.endDocument()
        while (frames.isNotEmpty()) closeTop()
        while (tableStack.isNotEmpty()) endTable()
    }

    // ---- Breaks (what the plain-text reading does at a tag, so both write the same text) ----

    private fun isBlockElement(name: String): Boolean = name in BLOCK_ELEMENTS || name in HEADING_ELEMENTS || name in TABLE_ELEMENTS

    private val inCell: Boolean get() = cell != null

    private fun lineBreak() {
        if (inCell) space() else emitter.breakLine()
    }

    private fun space() = emitter.text(" ", false)

    private fun breakBefore(name: String) {
        if (name in TABLE_ELEMENTS && name != "tr" && name != "caption") return
        when {
            name in HEADING_ELEMENTS -> if (inCell) space() else emitter.blankLine()
            name in BLOCK_ELEMENTS || name == "tr" || name == "caption" -> if (inCell) space() else emitter.breakLine()
        }
    }

    private fun endBreak(name: String) {
        if (name == "pre" && preDepth > 0) preDepth--
        when {
            name in HEADING_ELEMENTS -> if (inCell) space() else emitter.blankLine()
            name in BLOCK_ELEMENTS -> if (inCell) space() else emitter.breakLine()
        }
    }

    // ---- Frames ----

    private fun push(tag: HtmlTag, style: CssStyle, parentStyle: CssStyle, isBlock: Boolean) {
        val name = tag.name
        // Past the nesting limit an element keeps its text and its end, but styles nothing and is no ancestor of a selector.
        val deep = frames.size >= MAX_NESTING
        val spans = if (deep) emptyList() else openSpansFor(tag, style, parentStyle, isBlock)
        val frame = Frame(name, style, isBlock, spans)
        configure(frame, tag)
        frame.inCssChain = !deep
        frames += frame
        if (!deep) cssAncestors += cssElementOf(tag)
        when (name) {
            "html" -> htmlStyle = style
            "body" -> {
                bodyStyle = style
                baseScaleMilli = style.scaleMilli
            }
        }
        if (name == "ruby") frame.rubyBase = builder.openSpan(SpanSpec(RichSpanKind.RUBY))
        if (name == "rb") frame.rbStart = emitter.bufferLength
        if (name == "td" || name == "th") startCell(tag, frame)
    }

    private fun configure(frame: Frame, tag: HtmlTag) {
        val name = frame.name
        if (name in HEADING_ELEMENTS) frame.heading = name[1] - '0'
        if (name == "ul" || name == "ol") {
            frame.isList = true
            frame.ordered = name == "ol"
            frame.counter = (tag.attributes["start"]?.trim()?.toIntOrNull() ?: 1) - 1
        }
        if (name == "li") {
            val list = frames.lastOrNull { it.isList }
            val value = tag.attributes["value"]?.trim()?.toIntOrNull()
            if (list != null) {
                list.counter = value ?: (list.counter + 1)
                frame.number = list.counter
                frame.ordered = list.ordered
            }
        }
        frame.isNote = isNoteElement(tag.attributes)
    }

    private fun isNoteElement(attributes: Map<String, String>): Boolean {
        val types = attributes["epub:type"]?.split(' ').orEmpty()
        val role = attributes["role"].orEmpty()
        return types.any { it == "footnote" || it == "endnote" || it == "rearnote" || it == "note" } ||
            role == "doc-footnote" || role == "doc-endnote" || role == "doc-rearnote"
    }

    private fun closeTop(spansClosed: Boolean = false) {
        val frame = frames.last()
        if (!spansClosed) builder.closeFrameSpans(frame.spans)
        if (frame.isCellRoot) {
            // The cell's line is written while its frame is open.
            emitter.breakLine()
            finishCell()
        }
        frames.removeAt(frames.lastIndex)
        if (frame.inCssChain) cssAncestors.removeAt(cssAncestors.lastIndex)
        if (frame.isBlock && frame.lastBlock >= 0) {
            val block = builder.blockAt(frame.lastBlock)
            block.spaceAfterSteps = maxOf(block.spaceAfterSteps, frame.style.marginBottomSteps)
        }
        when (frame.name) {
            "ruby" -> frame.rubyBase?.let(builder::discardSpan)
            "rb" -> if (frame.rbStart >= 0) closeRb(frame)
            "table" -> endTable()
            "tr" -> endRow()
        }
    }

    private fun closeRb(frame: Frame) {
        val ruby = frames.lastOrNull { it.name == "ruby" } ?: return
        ruby.rbSegments += frame.rbStart until emitter.bufferLength
    }

    /** `<p>` and the elements that end a paragraph close one still open. */
    private fun closeOpenParagraph() {
        var index = frames.lastIndex
        while (index >= 0 && frames[index].name !in PARAGRAPH_SCOPE_BOUNDARIES) {
            if (frames[index].name == "p") {
                closeTo(index)
                return
            }
            index--
        }
    }

    private fun closeOpenItem(name: String) {
        var index = frames.lastIndex
        while (index >= 0) {
            val frame = frames[index]
            if (isOpenItemOf(frame, name)) {
                closeTo(index)
                return
            }
            if (frame.isList || frame.name == "dl" || frame.name in PARAGRAPH_SCOPE_BOUNDARIES) return
            index--
        }
    }

    /** Whether [frame] is an item a start of [name] ends: the same kind of item, or either of a definition's terms. */
    private fun isOpenItemOf(frame: Frame, name: String): Boolean {
        val definition = frame.name == "dt" || frame.name == "dd"
        return frame.name == name || name != "li" && definition
    }

    private fun closeTo(index: Int) {
        while (frames.lastIndex >= index) closeTop()
    }

    // ---- Style ----

    private fun cssElementOf(tag: HtmlTag): CssElement = CssElement(
        name = tag.name,
        id = tag.attributes["id"]?.takeIf { it.isNotEmpty() },
        classes = tag.attributes["class"]?.split(' ', '\t', '\n', '\r')?.filter { it.isNotEmpty() }.orEmpty(),
    )

    private fun computeStyle(tag: HtmlTag, parentStyle: CssStyle): CssStyle {
        var style = parentStyle.forChild().withUserAgentStyle(tag.name)
        val rootScale = htmlStyle?.scaleMilli ?: CssStyle.DEFAULT_SCALE_MILLI
        val element = cssElementOf(tag)
        val cascade = if (ruleIndex.isEmpty) null else ruleIndex.declarationsFor(element, cssAncestors)
        val inline = tag.attributes["style"]?.let(::parseDeclarations).orEmpty()
        // The author's sheets, then the style attribute; what either marks important comes after both.
        cascade?.let { style = style.applying(it.normal, rootScale) }
        style = style.applying(inline.filter { !it.important }, rootScale)
        cascade?.let { style = style.applying(it.important, rootScale) }
        style = style.applying(inline.filter { it.important }, rootScale)
        if ("tcy" in element.classes && !style.tcy) style = style.copy(tcy = true)
        return style
    }

    private fun CssStyle.withUserAgentStyle(name: String): CssStyle = when (name) {
        "b", "strong", "th", "h1", "h2", "h3", "h4", "h5", "h6" -> copy(bold = true)
        "i", "em", "cite", "dfn", "var", "address" -> copy(italic = true)
        "u", "ins" -> copy(underline = true)
        "s", "strike", "del" -> copy(strike = true)
        "sup" -> copy(verticalAlign = CssVerticalAlign.SUPER)
        "sub" -> copy(verticalAlign = CssVerticalAlign.SUB)
        "code", "kbd", "samp", "tt", "pre" -> copy(monospace = true)
        "small" -> copy(scaleMilli = scaledBy(CssStyle.SMALLER_PERMILLE))
        "big" -> copy(scaleMilli = scaledBy(CssStyle.LARGER_PERMILLE))
        "center" -> copy(align = RichAlign.CENTER)
        else -> this
    }

    /** The spans an element starts, from how its style differs from its parent's; they are open until it ends. */
    @Suppress("CyclomaticComplexMethod") // One test for each kind of span an element can start.
    private fun openSpansFor(tag: HtmlTag, style: CssStyle, parent: CssStyle, isBlock: Boolean): List<OpenSpan> {
        val specs = ArrayList<SpanSpec>(2)
        val name = tag.name
        if (!isBlock) {
            if (!parent.bold && style.bold) specs += SpanSpec(RichSpanKind.STRONG)
            if (!parent.italic && style.italic) specs += SpanSpec(RichSpanKind.EMPHASIS)
            if (style.scaleMilli != parent.scaleMilli && style.verticalAlign == CssVerticalAlign.BASELINE) {
                val blockScale = frames.lastOrNull { it.isBlock }?.style?.scaleMilli ?: rootStyle.scaleMilli
                specs += SpanSpec(RichSpanKind.SMALL, scaleSteps = relativeScaleSteps(style.scaleMilli, blockScale))
            }
        }
        if (!parent.underline && style.underline) specs += SpanSpec(RichSpanKind.UNDERLINE)
        if (!parent.strike && style.strike) specs += SpanSpec(RichSpanKind.STRIKE)
        if (!parent.monospace && style.monospace && name != "pre") specs += SpanSpec(RichSpanKind.CODE)
        when (style.verticalAlign) {
            CssVerticalAlign.SUPER -> specs += SpanSpec(RichSpanKind.SUPERSCRIPT)
            CssVerticalAlign.SUB -> specs += SpanSpec(RichSpanKind.SUBSCRIPT)
            CssVerticalAlign.BASELINE -> Unit
        }
        if (style.tcy) specs += SpanSpec(RichSpanKind.TCY)
        if (style.emphasis != null && (parent.emphasis != style.emphasis || parent.emphasisFilled != style.emphasisFilled)) {
            specs += SpanSpec(RichSpanKind.EMPHASIS_MARK, emphasis = style.emphasis, filled = style.emphasisFilled)
        }
        if (name == "a") linkSpec(tag.attributes)?.let { specs += it }
        return specs.map(builder::openSpan)
    }

    private fun relativeScaleSteps(scaleMilli: Int, parentMilli: Int): Int {
        val steps = ((scaleMilli.toLong() * RichBlock.NORMAL_FONT_SCALE_STEPS * 2 / parentMilli.coerceAtLeast(1)) + 1) / 2
        return steps.coerceIn(RichBlock.MIN_FONT_SCALE_STEPS.toLong(), RichBlock.MAX_FONT_SCALE_STEPS.toLong()).toInt()
    }

    // ---- Links and anchors ----

    @Suppress("ReturnCount") // A link needs an address and a target.
    private fun linkSpec(attributes: Map<String, String>): SpanSpec? {
        val reference = attributes["href"]?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val target = linkTarget(reference) ?: return null
        // A target too long to be an anchor of the layout leads nowhere.
        if ((target.fragment?.length ?: 0) > RichTextLayoutCodec.MAX_ANCHOR_ID_CHARS) return null
        val ref = builder.linkIndex(target)
        if (ref < 0) return null
        val isNote = attributes["epub:type"]?.split(' ')?.contains("noteref") == true || attributes["role"] == "doc-noteref"
        return if (isNote) {
            SpanSpec(RichSpanKind.NOTE_REF, text = target.fragment.orEmpty(), ref = ref)
        } else {
            SpanSpec(RichSpanKind.LINK, ref = ref)
        }
    }

    @Suppress("ReturnCount") // A link needs a target that exists in the book.
    private fun linkTarget(reference: String): PendingLink? {
        val scheme = SCHEME.find(reference)?.value?.lowercase()
        return when {
            reference.startsWith("#") -> PendingLink(documentIndex, percentDecode(reference.drop(1)).ifEmpty { null }, null)
            scheme != null -> {
                val web = scheme == "http:" || scheme == "https:" || scheme == "mailto:"
                if (web && reference.length <= MAX_URL_CHARS) PendingLink(-1, null, reference) else null
            }
            else -> {
                val resolved = resolveReference(href, reference) ?: return null
                val index = environment.spineIndexOf(resolved) ?: return null
                val fragment = reference.substringAfter('#', "").let(::percentDecode).ifEmpty { null }
                PendingLink(index, fragment, null)
            }
        }
    }

    private fun recordAnchor(tag: HtmlTag) {
        val id = tag.attributes["id"]?.takeIf { it.isNotEmpty() } ?: tag.attributes["name"]?.takeIf { tag.name == "a" && it.isNotEmpty() }
        val key = id?.let { anchorKey(documentIndex, it) }?.takeIf { it.length <= RichTextLayoutCodec.MAX_ANCHOR_ID_CHARS }
        if (key != null) builder.addLinePoint(LinePoint.AnchorAt(emitter.bufferLength, key))
    }

    private fun noteLink(tag: HtmlTag) {
        val rel = tag.attributes["rel"].orEmpty().lowercase().split(' ')
        val reference = tag.attributes["href"]?.trim().orEmpty()
        if ("stylesheet" !in rel || reference.isEmpty()) return
        val resolved = resolveReference(href, reference) ?: return
        addSource(StyleSource.Link(resolved))
    }

    // ---- Pictures and placeholders ----

    private fun placeImage(tag: HtmlTag, style: CssStyle) {
        val reference = tag.attributes["src"] ?: tag.attributes["href"] ?: tag.attributes["xlink:href"] ?: return
        val image = environment.image(href, reference)
        if (image == null) {
            if (environment.isInlineImage(reference)) droppedInlineImages++
            return
        }
        placeObject(
            if (image.vector) RichObjectKind.VECTOR else RichObjectKind.IMAGE,
            image,
            tag.attributes["alt"],
            style.heightInEm,
            tag.attributes,
        )
    }

    private fun placeObject(kind: RichObjectKind, image: ResolvedImage?, alt: String?, heightInEm: Boolean, attributes: Map<String, String>) {
        if (!builder.canAddObject()) return
        val width = image?.widthPx?.takeIf { it > 0 } ?: attributes["width"]?.let(::attributePixels) ?: 0
        val height = image?.heightPx?.takeIf { it > 0 } ?: attributes["height"]?.let(::attributePixels) ?: 0
        val spec = ObjectSpec(
            kind = kind,
            imageIndex = if (kind == RichObjectKind.IMAGE) image?.index ?: RichObject.NO_IMAGE else RichObject.NO_IMAGE,
            widthPx = width,
            heightPx = height,
            alt = alt?.let(::sanitizeAlt)?.ifEmpty { null },
            heightInEm = heightInEm,
        )
        builder.addLinePoint(LinePoint.ObjectAt(emitter.bufferLength, spec))
        emitter.insertInline(OBJECT_CHARACTER.toString())
        if (kind == RichObjectKind.MEDIA) mediaObjects++
        if (kind == RichObjectKind.VECTOR) vectorObjects++
    }

    /** Writes the cover picture as the first line of the document, a page of its own. */
    fun placeCover(image: ResolvedImage) {
        placeObject(RichObjectKind.IMAGE, image, null, false, emptyMap())
        emitter.breakLine()
    }

    private fun placeMedia(tag: HtmlTag) = placeObject(RichObjectKind.MEDIA, null, tag.attributes["title"], false, emptyMap())

    private fun noteSvgImage(tag: HtmlTag) {
        if (svgImage != null) return
        val reference = tag.attributes["xlink:href"] ?: tag.attributes["href"] ?: tag.attributes["src"] ?: return
        svgImage = environment.image(href, reference)
        tag.attributes["width"]?.let(::attributePixels)?.let { if (svgWidth == 0) svgWidth = it }
        tag.attributes["height"]?.let(::attributePixels)?.let { if (svgHeight == 0) svgHeight = it }
    }

    private fun endSvg() {
        val image = svgImage
        svgImage = null
        val attributes = buildMap {
            if (svgWidth > 0) put("width", svgWidth.toString())
            if (svgHeight > 0) put("height", svgHeight.toString())
        }
        if (image != null && !image.vector) {
            placeObject(RichObjectKind.IMAGE, image, null, false, attributes)
        } else {
            placeObject(RichObjectKind.VECTOR, null, null, false, attributes)
        }
    }

    private fun startMath(tag: HtmlTag) {
        mathCount++
        val alt = tag.attributes["alttext"]?.trim().orEmpty()
        if (alt.isNotEmpty()) {
            emitter.text(alt, false)
            beginSuppress("math", tag)
        }
    }

    // ---- Ruby ----

    @Suppress("ReturnCount") // A reading needs a ruby, a base and some text.
    private fun endRt() {
        val reading = rtText.toString().split(' ', '\t', '\n', '\r').filter { it.isNotEmpty() }.joinToString(" ").let(::boundedReading)
        rtText.setLength(0)
        val ruby = frames.lastOrNull { it.name == "ruby" } ?: return
        if (reading.isEmpty()) return
        val segment = ruby.rbSegments.getOrNull(ruby.rtCount)
        ruby.rtCount++
        if (segment != null) {
            if (segment.last >= segment.first) builder.addClosedSpan(segment.first, segment.last + 1, SpanSpec(RichSpanKind.RUBY, text = reading))
            return
        }
        val base = ruby.rubyBase ?: return
        if (emitter.bufferLength > base.startIndex) builder.closeSpanAs(base, SpanSpec(RichSpanKind.RUBY, text = reading))
        ruby.rubyBase = builder.openSpan(SpanSpec(RichSpanKind.RUBY))
    }

    /** [reading] cut to what a layout holds of a span's text, not between the two halves of a character. */
    private fun boundedReading(reading: String): String {
        val limit = RichTextLayoutCodec.MAX_SPAN_TEXT_CHARS
        if (reading.length <= limit) return reading
        val end = if (reading[limit - 1].isHighSurrogate()) limit - 1 else limit
        return reading.substring(0, end)
    }

    // ---- Tables ----

    private fun startTable() {
        if (tableStack.isNotEmpty()) {
            tableStack.forEach { it.nested = true }
        } else {
            emitter.breakLine()
        }
        tableStack += TableState(builder.blockCount)
    }

    private fun startRow() {
        if (tableStack.size == 1 && !inCell) row = RowHolder().also { tableStack.last().rows += it.cells }
    }

    private fun startCell(tag: HtmlTag, frame: Frame) {
        if (tableStack.size != 1 || cell != null) {
            space()
            return
        }
        emitter.breakLine()
        val state = tableStack.last()
        val colSpan = (tag.attributes["colspan"]?.trim()?.toIntOrNull() ?: 1).coerceIn(1, MAX_CELL_SPAN)
        val rowSpan = (tag.attributes["rowspan"]?.trim()?.toIntOrNull() ?: 1).coerceIn(1, MAX_CELL_SPAN)
        cell = CellState(builder.blockCount, colSpan, rowSpan, frame.name == "th")
        frame.isCellRoot = true
        state.cells++
        if (colSpan > 1 || rowSpan > 1) state.merged++
    }

    private fun finishCell() {
        val current = cell ?: return
        cell = null
        val block = if (builder.blockCount > current.startBlock) current.startBlock else -1
        val target = row ?: RowHolder().also {
            row = it
            tableStack.last().rows += it.cells
        }
        target.cells += CellDraft(block, current.colSpan, current.rowSpan, current.header)
    }

    private fun endRow() {
        val state = tableStack.lastOrNull()
        val finished = row
        row = null
        if (state != null && finished != null) state.columns = maxOf(state.columns, finished.cells.sumOf { it.colSpan })
    }

    @Suppress("ReturnCount") // A table with nothing in it is not one.
    private fun endTable() {
        // Cells written without a row (`<table><td>`) are a row still open when the table ends; it is not the next table's.
        if (tableStack.size == 1) endRow()
        val state = tableStack.removeLastOrNull() ?: return
        if (tableStack.isNotEmpty()) return
        emitter.breakLine()
        val last = builder.blockCount - 1
        val rows = state.rows.filter { it.isNotEmpty() }
        if (rows.isEmpty() || last < state.firstBlock) return
        val total = rows.sumOf { it.size }.coerceAtLeast(1)
        val linear = state.nested || state.columns > MAX_GRID_COLUMNS || state.merged * PERCENT > total * MAX_MERGED_PERCENT
        builder.tables += TableDraft(state.firstBlock, last, rows, linear)
        tableCount++
        if (linear) linearTableCount++
    }

    // ---- Lines ----

    /** The block of the line just written, from the frames open now. */
    fun blockFor(start: Int, end: Int, onlyObject: Boolean): BlockDraft {
        val frame = frames.lastOrNull { it.isBlock }
        val style = frame?.style ?: rootStyle
        val classification = if (onlyObject) Classification(RichBlockKind.OBJECT, 0, false, 0) else classify()
        val index = builder.blockCount
        val first = frame != null && frame.firstBlock < 0
        if (frame != null) {
            if (first) frame.firstBlock = index
            frame.lastBlock = index
        }
        val isHeading = classification.kind == RichBlockKind.HEADING
        return BlockDraft(
            start = start,
            end = end,
            kind = classification.kind,
            level = classification.level,
            ordered = classification.ordered,
            number = classification.number,
            align = style.align ?: RichAlign.START,
            indentSteps = style.indentSteps,
            spaceBeforeSteps = if (first) style.marginTopSteps else 0,
            spaceAfterSteps = 0,
            fontScaleSteps = blockScaleSteps(style),
            bold = !isHeading && style.bold && frame?.name != "th",
            italic = style.italic,
            document = documentIndex,
            writingStyle = style.writingMode,
        )
    }

    private fun blockScaleSteps(style: CssStyle): Int {
        val relative = style.scaleMilli.toLong() * PERMILLE / baseScaleMilli.coerceAtLeast(1)
        val steps = (relative + SCALE_STEP_MILLI / 2) / SCALE_STEP_MILLI
        return steps.coerceIn(RichBlock.MIN_FONT_SCALE_STEPS.toLong(), RichBlock.MAX_FONT_SCALE_STEPS.toLong()).toInt()
    }

    @Suppress("CyclomaticComplexMethod") // One test for each kind of block a line can be in.
    private fun classify(): Classification {
        var heading: Frame? = null
        var cellFrame = false
        var pre = false
        var note = false
        var caption = false
        var item: Frame? = null
        var quoteDepth = 0
        var listDepth = 0
        for (index in frames.indices.reversed()) {
            val frame = frames[index]
            when {
                frame.heading > 0 && heading == null -> heading = frame
                frame.name == "td" || frame.name == "th" -> cellFrame = true
                frame.name == "pre" -> pre = true
                frame.name == "caption" || frame.name == "figcaption" -> caption = true
                frame.name == "li" && item == null -> item = frame
                frame.name == "blockquote" -> quoteDepth++
            }
            if (frame.isNote) note = true
            if (frame.isList) listDepth++
        }
        quoteDepth = quoteDepth.coerceAtMost(RichTextLayoutCodec.MAX_BLOCK_LEVEL)
        listDepth = listDepth.coerceAtMost(RichTextLayoutCodec.MAX_BLOCK_LEVEL)
        return when {
            heading != null -> Classification(RichBlockKind.HEADING, heading.heading, false, 0)
            cellFrame -> Classification(RichBlockKind.TABLE_CELL, 0, false, 0)
            pre -> Classification(RichBlockKind.PRE, 0, false, 0)
            note -> Classification(RichBlockKind.NOTE, 0, false, 0)
            caption -> Classification(RichBlockKind.CAPTION, 0, false, 0)
            item != null -> Classification(RichBlockKind.LIST_ITEM, listDepth.coerceAtLeast(1), item.ordered, item.number.coerceAtLeast(0))
            quoteDepth > 0 -> Classification(RichBlockKind.QUOTE, quoteDepth, false, 0)
            else -> Classification(RichBlockKind.PARAGRAPH, 0, false, 0)
        }
    }

    /** Counts what [content], a line just written, adds to the document's text. */
    fun noteLine(significantChars: Int, insertedOnly: Boolean) {
        if (insertedOnly) return
        textChars += significantChars
    }

    private fun attributePixels(value: String): Int? =
        value.trim().removeSuffix("px").toIntOrNull()?.takeIf { it in 1..MAX_ATTRIBUTE_PIXELS }

    private fun sanitizeAlt(alt: String): String =
        alt.filter { !it.isISOControl() }.trim().take(RichObject.MAX_ALT_CHARS)

    private companion object {
        val SCHEME = Regex("^[A-Za-z][A-Za-z0-9+.-]*:")
        const val MAX_URL_CHARS = 2_048
        const val MAX_CELL_SPAN = 100
        const val MAX_GRID_COLUMNS = 8
        const val MAX_MERGED_PERCENT = 20
        const val PERCENT = 100
        const val PERMILLE = 1000
        const val SCALE_STEP_MILLI = 50L
        const val MAX_ATTRIBUTE_PIXELS = 100_000
        const val MAX_NESTING = 256
    }
}

internal fun anchorKey(documentIndex: Int, id: String): String = "$documentIndex#$id"
