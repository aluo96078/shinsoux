package dev.shinsou.kmp.content.acquisition

/**
 * The names of HTML, SVG and MathML elements. A start tag of any other name, with no namespace prefix
 * and no attribute that has a value, is not an element of the book: a converter wrote what was text in
 * angle brackets (a song title `<New moon>`) as a tag (docs/architecture/0010 section 3.2, stage R1).
 */
private val KNOWN_ELEMENT_NAMES: Set<String> = (
    "a abbr acronym address applet area article aside audio b base basefont bdi bdo bgsound big blink blockquote body br button " +
        "canvas caption center cite code col colgroup command content data datalist dd del details dfn dialog dir div dl dt " +
        "element em embed fieldset figcaption figure font footer form frame frameset h1 h2 h3 h4 h5 h6 head header hgroup hr " +
        "html i iframe image img input ins isindex kbd keygen label legend li link listing main map mark marquee menu menuitem " +
        "meta meter multicol nav nextid nobr noembed noframes noscript object ol optgroup option output p param picture " +
        "plaintext pre progress q rb rbc rp rt rtc ruby s samp script search section select shadow slot small source spacer " +
        "span strike strong style sub summary sup table tbody td template textarea tfoot th thead time title tr track tt u ul " +
        "var video wbr xmp " +
        // SVG
        "svg g path rect circle ellipse line polyline polygon text tspan textpath defs use symbol desc clippath mask pattern " +
        "lineargradient radialgradient stop filter foreignobject marker metadata switch view animate animatemotion " +
        "animatetransform set mpath tref altglyph altglyphdef altglyphitem glyph glyphref font-face hkern vkern cursor " +
        "feblend fecolormatrix fecomponenttransfer fecomposite feconvolvematrix fediffuselighting fedisplacementmap " +
        "fedistantlight fedropshadow feflood fefunca fefuncb fefuncg fefuncr fegaussianblur feimage femerge femergenode " +
        "femorphology feoffset fepointlight fespecularlighting fespotlight fetile feturbulence " +
        // MathML
        "math mi mn mo ms mtext mrow mfrac msqrt mroot msub msup msubsup munder mover munderover mtable mtr mtd mstyle merror " +
        "mpadded mphantom mfenced menclose semantics annotation annotation-xml mspace mglyph maction mmultiscripts mprescripts " +
        "none mlabeledtr mlongdiv mscarries mscarry msgroup msline msrow mstack"
    ).split(' ').filter { it.isNotEmpty() }.toSet()

/** Whether [tag] is the remains of text a converter took for a tag; see [KNOWN_ELEMENT_NAMES]. */
internal fun isStrayTag(tag: HtmlTag): Boolean =
    tag.name !in KNOWN_ELEMENT_NAMES &&
        ':' !in tag.rawName &&
        tag.attributes.values.all { it.isEmpty() } &&
        tag.attributes.keys.none { it == "xmlns" || it.startsWith("xmlns:") }

/** The text a stray [tag] stood for: its name and attribute names between angle brackets, as the author wrote them. */
internal fun strayTagText(tag: HtmlTag): String =
    buildString {
        append('<').append(tag.rawName)
        tag.attributes.keys.forEach { append(' ').append(it) }
        append('>')
    }

/** The elements that have no content and no end tag. */
internal val VOID_ELEMENTS: Set<String> = setOf(
    "area", "base", "br", "col", "embed", "hr", "img", "input", "link", "meta", "param", "source", "track", "wbr",
    "image", "keygen", "basefont", "frame", "bgsound",
)

/** Elements that are read where they stand and open no frame: the void ones, and those whose content is not markup. */
internal val ELEMENTS_WITHOUT_CONTENT_FRAME: Set<String> = VOID_ELEMENTS + setOf("script", "style")

/** The table elements; `td` and `th` start a cell. */
internal val TABLE_ELEMENTS: Set<String> = setOf("table", "thead", "tbody", "tfoot", "tr", "td", "th", "caption", "colgroup", "col")

/** Elements whose content is not text of the book: media, which is shown as a placeholder. */
internal val MEDIA_ELEMENTS: Set<String> = setOf("video", "audio", "iframe", "object", "canvas")

/** An element that ends a paragraph still open when it starts. */
internal val PARAGRAPH_CLOSERS: Set<String> = setOf(
    "address", "article", "aside", "blockquote", "div", "dl", "fieldset", "figcaption", "figure", "footer", "form",
    "h1", "h2", "h3", "h4", "h5", "h6", "header", "hr", "main", "nav", "ol", "p", "pre", "section", "table", "ul", "li",
    "dd", "dt", "details", "summary",
)

/** The elements an open paragraph is not closed across. */
internal val PARAGRAPH_SCOPE_BOUNDARIES: Set<String> = setOf("table", "td", "th", "caption", "html", "body", "object")
