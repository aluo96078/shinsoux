package dev.shinsou.kmp.content.acquisition

import dev.shinsou.kmp.domain.content.RichAlign
import dev.shinsou.kmp.domain.content.RichBlock
import dev.shinsou.kmp.domain.content.RichEmphasisStyle

/**
 * The subset of CSS the rich reading takes from a book (docs/architecture/0010 section 3.2): selectors by
 * type, class and id, joined by descendant and child combinators, with specificity and order; and the few
 * properties that matter to a reader that keeps its own fonts and colours. An error in a rule only
 * drops that rule. Everything numeric is kept as integers (thousandths), so the result is the same on
 * every platform.
 */
internal class CssDeclaration(val property: String, val value: String, val important: Boolean)

/** One compound selector: a type (or null for any), an id and classes, all of which an element must have. */
internal class CssCompound(val type: String?, val id: String?, val classes: List<String>)

/**
 * A selector of [compounds] from the outermost to the element itself; [childCombinators] has one entry for
 * each gap between two of them: true for `>`, false for a space.
 */
internal class CssSelector(
    val compounds: List<CssCompound>,
    val childCombinators: List<Boolean>,
    val specificity: Int,
)

internal class CssRule(val selector: CssSelector, val declarations: List<CssDeclaration>, val order: Int)

internal class ParsedStylesheet(val rules: List<CssRule>, val imports: List<String>)

/** The declarations that apply to an element: the ordinary ones, then the `!important` ones, each in order of precedence. */
internal class CssCascade(val normal: List<CssDeclaration>, val important: List<CssDeclaration>)

/** The element a rule is matched against. */
internal class CssElement(val name: String, val id: String?, val classes: List<String>)

private const val MAX_RULES = 50_000
private const val MAX_SELECTOR_CHARS = 512
private const val SPECIFICITY_ID = 10_000
private const val SPECIFICITY_CLASS = 100

/** Reads [css]; [firstOrder] numbers its rules, so that rules of several sheets keep their order. */
internal fun parseStylesheet(css: String, firstOrder: Int): ParsedStylesheet {
    val text = stripCssComments(css)
    val rules = ArrayList<CssRule>()
    val imports = ArrayList<String>()
    var order = firstOrder
    var cursor = 0
    while (cursor < text.length && rules.size < MAX_RULES) {
        cursor = skipWhitespace(text, cursor)
        val open = text.indexOf('{', cursor)
        if (cursor >= text.length) {
            Unit
        } else if (text[cursor] == '@') {
            cursor = readAtRule(text, cursor, imports)
        } else if (open < 0) {
            cursor = text.length
        } else {
            val close = findBlockEnd(text, open)
            val selectors = text.substring(cursor, open)
            val declarations = parseDeclarations(text.substring(open + 1, minOf(close, text.length)))
            if (declarations.isNotEmpty() && selectors.length <= MAX_SELECTOR_CHARS * 8) {
                splitSelectorList(selectors).mapNotNull(::parseSelector).forEach { selector ->
                    rules += CssRule(selector, declarations, order++)
                }
            }
            cursor = close + 1
        }
    }
    return ParsedStylesheet(rules, imports)
}

private fun stripCssComments(css: String): String {
    if ("/*" !in css) return css
    val out = StringBuilder(css.length)
    var index = 0
    while (index < css.length) {
        if (css.startsWith("/*", index)) {
            val end = css.indexOf("*/", index + 2)
            index = if (end < 0) css.length else end + 2
            out.append(' ')
        } else {
            out.append(css[index++])
        }
    }
    return out.toString()
}

private fun skipWhitespace(text: String, from: Int): Int {
    var index = from
    while (index < text.length) {
        // Old stylesheets wrap their rules in HTML comment delimiters.
        index = when {
            text[index].isWhitespace() -> index + 1
            text.startsWith("<!--", index) -> index + 4
            text.startsWith("-->", index) -> index + 3
            else -> return index
        }
    }
    return index
}

/** Reads the at-rule at [from] (an `@import` is noted, any other is skipped with its block); the position after it. */
private fun readAtRule(text: String, from: Int, imports: MutableList<String>): Int {
    val semicolon = text.indexOf(';', from)
    val open = text.indexOf('{', from)
    val isStatement = semicolon >= 0 && (open < 0 || semicolon < open)
    if (text.startsWith("@import", from, ignoreCase = true) && isStatement) {
        cssImportTarget(text.substring(from + "@import".length, semicolon))?.let { imports += it }
        return semicolon + 1
    }
    return when {
        isStatement -> semicolon + 1
        open >= 0 -> findBlockEnd(text, open) + 1
        else -> text.length
    }
}

/** The address an `@import` names, from `url(x)`, `url("x")` or `"x"`, with the media list after it dropped. */
private fun cssImportTarget(spec: String): String? {
    val trimmed = spec.trim()
    val inner = if (trimmed.startsWith("url(", ignoreCase = true)) {
        trimmed.substring(4).substringBefore(')')
    } else {
        trimmed
    }
    val value = inner.trim().let { raw ->
        if (raw.isNotEmpty() && (raw[0] == '"' || raw[0] == '\'')) raw.drop(1).substringBefore(raw[0]) else raw.substringBefore(' ')
    }
    return value.trim().takeIf { it.isNotEmpty() }
}

/** The index of the `}` that closes the block opened at [open] (the end of the text when none does). */
private fun findBlockEnd(text: String, open: Int): Int {
    var depth = 0
    var index = open
    var quote = 0.toChar()
    while (index < text.length) {
        val char = text[index]
        when {
            quote != 0.toChar() -> if (char == quote) quote = 0.toChar() else if (char == '\\') index++
            char == '"' || char == '\'' -> quote = char
            char == '{' -> depth++
            char == '}' -> if (--depth == 0) return index
        }
        index++
    }
    return text.length
}

private fun splitSelectorList(selectors: String): List<String> {
    val parts = ArrayList<String>()
    var depth = 0
    var start = 0
    selectors.forEachIndexed { index, char ->
        when (char) {
            '(', '[' -> depth++
            ')', ']' -> if (depth > 0) depth--
            ',' -> if (depth == 0) {
                parts += selectors.substring(start, index)
                start = index + 1
            }
        }
    }
    parts += selectors.substring(start)
    return parts.map(String::trim).filter { it.isNotEmpty() && it.length <= MAX_SELECTOR_CHARS }
}

/** The selector [text] names, or null when it uses something this subset does not (attributes, pseudo-classes, siblings). */
@Suppress("ReturnCount", "CyclomaticComplexMethod") // A scanner that gives up on the first thing outside the subset.
internal fun parseSelector(text: String): CssSelector? {
    val compounds = ArrayList<CssCompound>()
    val child = ArrayList<Boolean>()
    var cursor = 0
    var pendingChild = false
    while (cursor < text.length) {
        val char = text[cursor]
        when {
            char.isWhitespace() -> cursor++
            char == '>' -> {
                if (compounds.isEmpty() || pendingChild) return null
                pendingChild = true
                cursor++
            }
            char == '+' || char == '~' || char == '[' || char == ':' || char == '|' -> return null
            else -> {
                val (compound, next) = readCompound(text, cursor) ?: return null
                if (compounds.isNotEmpty()) child += pendingChild
                pendingChild = false
                compounds += compound
                cursor = next
            }
        }
    }
    if (compounds.isEmpty() || pendingChild) return null
    val specificity = compounds.sumOf { compound ->
        (if (compound.id != null) SPECIFICITY_ID else 0) +
            compound.classes.size * SPECIFICITY_CLASS +
            (if (compound.type != null) 1 else 0)
    }
    return CssSelector(compounds, child, specificity)
}

@Suppress("ReturnCount") // Gives up on the first thing outside the subset.
private fun readCompound(text: String, from: Int): Pair<CssCompound, Int>? {
    var cursor = from
    var type: String? = null
    var id: String? = null
    val classes = ArrayList<String>()
    if (text[cursor] == '*') {
        cursor++
    } else if (isCssIdentifierChar(text[cursor])) {
        val end = identifierEnd(text, cursor)
        type = text.substring(cursor, end).lowercase()
        cursor = end
    }
    while (cursor < text.length && (text[cursor] == '.' || text[cursor] == '#')) {
        val end = identifierEnd(text, cursor + 1)
        if (end == cursor + 1) return null
        val name = text.substring(cursor + 1, end)
        if (text[cursor] == '#') {
            if (id != null) return null
            id = name
        } else {
            classes += name
        }
        cursor = end
    }
    if (cursor == from) return null
    if (cursor < text.length && !text[cursor].isWhitespace() && text[cursor] != '>') return null
    return CssCompound(type, id, classes) to cursor
}

private fun identifierEnd(text: String, from: Int): Int {
    var index = from
    while (index < text.length && isCssIdentifierChar(text[index])) index++
    return index
}

private fun isCssIdentifierChar(char: Char): Boolean = char.isLetterOrDigit() || char == '-' || char == '_' || char.code >= 0x80

/** The declarations of a block (`a: b; c: d !important`). */
internal fun parseDeclarations(block: String): List<CssDeclaration> {
    val result = ArrayList<CssDeclaration>()
    var depth = 0
    var quote = 0.toChar()
    var start = 0
    for (index in 0..block.length) {
        val char = if (index < block.length) block[index] else ';'
        when {
            quote != 0.toChar() -> if (char == quote) quote = 0.toChar()
            char == '"' || char == '\'' -> quote = char
            char == '(' -> depth++
            char == ')' -> if (depth > 0) depth--
            char == ';' && depth == 0 -> {
                declarationOf(block.substring(start, index))?.let(result::add)
                start = index + 1
            }
        }
    }
    return result
}

private fun declarationOf(text: String): CssDeclaration? {
    val colon = text.indexOf(':')
    if (colon <= 0) return null
    val property = text.substring(0, colon).trim().lowercase()
    var value = text.substring(colon + 1).trim()
    val important = value.endsWith("!important", ignoreCase = true)
    if (important) value = value.dropLast("!important".length).trim()
    return if (property.isEmpty() || value.isEmpty()) null else CssDeclaration(property, value, important)
}

/** A set of rules, looked up by what the rightmost part of a selector names. */
internal class CssRuleIndex(rules: List<CssRule>) {
    private val byId = HashMap<String, MutableList<CssRule>>()
    private val byClass = HashMap<String, MutableList<CssRule>>()
    private val byType = HashMap<String, MutableList<CssRule>>()
    private val universal = ArrayList<CssRule>()

    init {
        rules.forEach { rule ->
            val last = rule.selector.compounds.last()
            when {
                last.id != null -> byId.getOrPut(last.id) { ArrayList() } += rule
                last.classes.isNotEmpty() -> byClass.getOrPut(last.classes.first()) { ArrayList() } += rule
                last.type != null -> byType.getOrPut(last.type) { ArrayList() } += rule
                else -> universal += rule
            }
        }
    }

    val isEmpty: Boolean get() = byId.isEmpty() && byClass.isEmpty() && byType.isEmpty() && universal.isEmpty()

    /** The declarations that apply to [element] under [ancestors] (outermost first), the one that wins last. */
    fun declarationsFor(element: CssElement, ancestors: List<CssElement>): CssCascade {
        val matched = ArrayList<CssRule>()
        element.id?.let { id -> byId[id]?.let { addMatching(it, element, ancestors, matched) } }
        element.classes.forEach { name -> byClass[name]?.let { addMatching(it, element, ancestors, matched) } }
        byType[element.name]?.let { addMatching(it, element, ancestors, matched) }
        addMatching(universal, element, ancestors, matched)
        if (matched.isEmpty()) return CssCascade(emptyList(), emptyList())
        matched.sortWith(compareBy({ it.selector.specificity }, { it.order }))
        val normal = matched.flatMap { rule -> rule.declarations.filter { !it.important } }
        val important = matched.flatMap { rule -> rule.declarations.filter { it.important } }
        return CssCascade(normal, important)
    }

    private fun addMatching(
        candidates: List<CssRule>,
        element: CssElement,
        ancestors: List<CssElement>,
        into: MutableList<CssRule>,
    ) {
        for (rule in candidates) if (matches(rule.selector, element, ancestors)) into += rule
    }

    private fun matches(selector: CssSelector, element: CssElement, ancestors: List<CssElement>): Boolean {
        val lastIndex = selector.compounds.lastIndex
        return matchesCompound(selector.compounds[lastIndex], element) &&
            (lastIndex == 0 || SelectorWalk(selector, element, ancestors).matchesBefore(lastIndex, ancestors.size))
    }

    /**
     * One match of a selector against a chain of elements (the ancestors, outermost first, then the element itself), without
     * copying the chain. A descendant combinator may try every ancestor, so the places that were tried and failed are noted
     * ([failed], one flag for each compound and element): the work is bounded by their product, not by the paths between them.
     */
    private class SelectorWalk(
        private val selector: CssSelector,
        private val element: CssElement,
        private val ancestors: List<CssElement>,
    ) {
        private val chainSize = ancestors.size + 1
        private var failed: BooleanArray? = null

        private fun elementAt(index: Int): CssElement = if (index == ancestors.size) element else ancestors[index]

        /** Whether the compounds before [compoundIndex] match the chain before [elementIndex], the compound at [compoundIndex] having matched there. */
        fun matchesBefore(compoundIndex: Int, elementIndex: Int): Boolean {
            val previous = compoundIndex - 1
            return if (selector.childCombinators[previous]) {
                elementIndex > 0 && matchesAt(previous, elementIndex - 1)
            } else {
                (elementIndex - 1 downTo 0).any { matchesAt(previous, it) }
            }
        }

        private fun matchesAt(compoundIndex: Int, elementIndex: Int): Boolean {
            val flags = failed ?: BooleanArray(selector.compounds.size * chainSize).also { failed = it }
            val slot = compoundIndex * chainSize + elementIndex
            if (flags[slot]) return false
            val matched = matchesCompound(selector.compounds[compoundIndex], elementAt(elementIndex)) &&
                (compoundIndex == 0 || matchesBefore(compoundIndex, elementIndex))
            if (!matched) flags[slot] = true
            return matched
        }
    }

}

private fun matchesCompound(compound: CssCompound, element: CssElement): Boolean =
    (compound.type == null || compound.type == element.name) &&
        (compound.id == null || compound.id == element.id) &&
        compound.classes.all { it in element.classes }

// ---- Lengths ----

/** A CSS length: [milli] thousandths of its [unit] (`%` is a unit of its own). */
internal class CssLength(val milli: Long, val unit: String)

/** The length [token] writes; null when it is not one (`auto`, a keyword, a calc). A bare `0` has the unit `px`. */
@Suppress("ReturnCount", "CyclomaticComplexMethod") // A number scanner: it ends at the first character that is not part of one.
internal fun parseCssLength(token: String): CssLength? {
    val text = token.trim().lowercase()
    var index = 0
    var negative = false
    if (index < text.length && (text[index] == '+' || text[index] == '-')) {
        negative = text[index] == '-'
        index++
    }
    var whole = 0L
    var digits = 0
    while (index < text.length && text[index] in '0'..'9' && digits < MAX_LENGTH_DIGITS) {
        whole = whole * DECIMAL + (text[index] - '0')
        index++
        digits++
    }
    var fraction = 0L
    var scale = MILLI_DIGITS
    if (index < text.length && text[index] == '.') {
        index++
        while (index < text.length && text[index] in '0'..'9') {
            if (scale > 0) {
                fraction = fraction * DECIMAL + (text[index] - '0')
                scale--
            }
            index++
            digits++
        }
    }
    if (digits == 0) return null
    repeat(scale) { fraction *= DECIMAL }
    val unit = text.substring(index)
    if (unit.isNotEmpty() && !(unit == "%" || unit.all { it in 'a'..'z' })) return null
    val milli = whole * MILLI + fraction
    return CssLength(if (negative) -milli else milli, unit.ifEmpty { "px" })
}

private const val MAX_LENGTH_DIGITS = 9
private const val MILLI_DIGITS = 3
private const val MILLI = 1000L
private const val DECIMAL = 10L
private const val PX_PER_EM = 16L
private const val PT_PER_EM = 12L

/** [length] in thousandths of an em, or null when it is relative to something this reader does not know (a percentage of the width). */
internal fun CssLength.toEmMilli(): Long? = when (unit) {
    "em", "rem" -> milli
    "px" -> milli / PX_PER_EM
    "pt" -> milli / PT_PER_EM
    "ex" -> milli / 2
    else -> null
}

// ---- Computed style ----

internal enum class CssWritingMode { HORIZONTAL, VERTICAL_RL, VERTICAL_LR }

internal enum class CssVerticalAlign { BASELINE, SUPER, SUB }

/** The style of an element after the cascade, of the properties the rich reading keeps. */
internal data class CssStyle(
    val bold: Boolean = false,
    val italic: Boolean = false,
    val underline: Boolean = false,
    val strike: Boolean = false,
    val monospace: Boolean = false,
    val align: RichAlign? = null,
    val indentSteps: Int = 0,
    /** The font size, in thousandths of the browser's default (16px), not yet relative to the book's own base. */
    val scaleMilli: Int = DEFAULT_SCALE_MILLI,
    /** The writing mode some element up to this one declared; null when none did. */
    val writingMode: CssWritingMode? = null,
    /** This element itself declares a writing mode (the others inherit one). */
    val writingModeDeclared: Boolean = false,
    val emphasis: RichEmphasisStyle? = null,
    val emphasisFilled: Boolean = true,
    // Not inherited:
    val marginTopSteps: Int = 0,
    val marginBottomSteps: Int = 0,
    val pageBreakBefore: Boolean = false,
    val tcy: Boolean = false,
    val verticalAlign: CssVerticalAlign = CssVerticalAlign.BASELINE,
    /** The height was given in em (a picture sized with the text). */
    val heightInEm: Boolean = false,
) {
    /** The style a child starts from: what is inherited, and nothing else. */
    fun forChild(): CssStyle = copy(
        writingModeDeclared = false,
        marginTopSteps = 0,
        marginBottomSteps = 0,
        pageBreakBefore = false,
        tcy = false,
        verticalAlign = CssVerticalAlign.BASELINE,
        heightInEm = false,
    )

    /** This style with [declarations] applied, later ones over earlier; [rootScaleMilli] is what `rem` counts in. */
    fun applying(declarations: List<CssDeclaration>, rootScaleMilli: Int): CssStyle {
        var style = this
        for (declaration in declarations) style = style.applying(declaration, rootScaleMilli)
        return style
    }

    @Suppress("CyclomaticComplexMethod")
    private fun applying(declaration: CssDeclaration, rootScaleMilli: Int): CssStyle {
        val value = declaration.value.lowercase()
        return when (declaration.property.removeVendorPrefix()) {
            "font-weight" -> fontWeight(value)?.let { copy(bold = it) } ?: this
            "font-style" -> when (value) {
                "italic", "oblique" -> copy(italic = true)
                "normal" -> copy(italic = false)
                else -> this
            }
            "text-decoration", "text-decoration-line" -> decoration(value)
            "text-align" -> when (value) {
                "left", "start" -> copy(align = RichAlign.START)
                "right", "end" -> copy(align = RichAlign.END)
                "center" -> copy(align = RichAlign.CENTER)
                "justify" -> copy(align = RichAlign.JUSTIFY)
                else -> this
            }
            "text-indent" -> value.substringBefore(' ').let(::parseCssLength)?.toEmMilli()
                ?.let { copy(indentSteps = emToSteps(it, RichBlock.MAX_INDENT_STEPS)) } ?: this
            "margin" -> margin(value)
            "margin-top", "margin-block-start" -> value.let(::parseCssLength)?.toEmMilli()
                ?.let { copy(marginTopSteps = emToSteps(it, RichBlock.MAX_SPACE_STEPS)) } ?: this
            "margin-bottom", "margin-block-end" -> value.let(::parseCssLength)?.toEmMilli()
                ?.let { copy(marginBottomSteps = emToSteps(it, RichBlock.MAX_SPACE_STEPS)) } ?: this
            "font-size" -> fontSize(value, rootScaleMilli)?.let { copy(scaleMilli = it) } ?: this
            "font-family" -> copy(monospace = value.split(',').any { it.trim().trim('"', '\'') in MONOSPACE_FAMILIES })
            "vertical-align" -> when (value) {
                "super", "sup" -> copy(verticalAlign = CssVerticalAlign.SUPER)
                "sub" -> copy(verticalAlign = CssVerticalAlign.SUB)
                "baseline" -> copy(verticalAlign = CssVerticalAlign.BASELINE)
                else -> this
            }
            "page-break-before", "break-before" -> when (value) {
                "always", "page", "left", "right", "recto", "verso" -> copy(pageBreakBefore = true)
                "auto", "avoid", "avoid-page" -> copy(pageBreakBefore = false)
                else -> this
            }
            "writing-mode" -> writingMode(value)
            "text-combine-upright", "text-combine" -> when {
                value == "all" || value == "horizontal" -> copy(tcy = true)
                value == "none" -> copy(tcy = false)
                else -> this
            }
            "text-emphasis-style", "text-emphasis" -> emphasis(value)
            "height" -> value.let(::parseCssLength)?.let { copy(heightInEm = it.unit == "em" || it.unit == "rem") } ?: this
            else -> this
        }
    }

    private fun decoration(value: String): CssStyle = when {
        value.contains("none") -> copy(underline = false, strike = false)
        else -> copy(
            underline = underline || value.contains("underline"),
            strike = strike || value.contains("line-through"),
        )
    }

    private fun margin(value: String): CssStyle {
        val parts = value.split(' ').filter { it.isNotEmpty() }
        if (parts.isEmpty() || parts.size > MARGIN_PARTS) return this
        val top = parseCssLength(parts[0])?.toEmMilli()
        val bottomPart = if (parts.size >= MARGIN_BOTTOM_AT) parts[2] else parts[0]
        val bottom = parseCssLength(bottomPart)?.toEmMilli()
        return copy(
            marginTopSteps = top?.let { emToSteps(it, RichBlock.MAX_SPACE_STEPS) } ?: marginTopSteps,
            marginBottomSteps = bottom?.let { emToSteps(it, RichBlock.MAX_SPACE_STEPS) } ?: marginBottomSteps,
        )
    }

    private fun writingMode(value: String): CssStyle {
        val mode = when (value) {
            "vertical-rl", "tb-rl", "tb" -> CssWritingMode.VERTICAL_RL
            "vertical-lr", "tb-lr" -> CssWritingMode.VERTICAL_LR
            "horizontal-tb", "lr-tb", "lr", "rl-tb", "rl" -> CssWritingMode.HORIZONTAL
            else -> return this
        }
        return copy(writingMode = mode, writingModeDeclared = true)
    }

    @Suppress("ReturnCount") // A value with no shape names no emphasis.
    private fun emphasis(value: String): CssStyle {
        val tokens = value.split(' ').filter { it.isNotEmpty() }
        if (tokens.contains("none")) return copy(emphasis = null)
        val shape = tokens.firstNotNullOfOrNull { EMPHASIS_SHAPES[it] } ?: return this
        return copy(emphasis = shape, emphasisFilled = !tokens.contains("open"))
    }

    @Suppress("ReturnCount") // Keywords, then lengths by unit.
    private fun fontSize(value: String, rootScaleMilli: Int): Int? {
        FONT_SIZE_KEYWORDS[value]?.let { return it }
        when (value) {
            "smaller" -> return scaledBy(SMALLER_PERMILLE)
            "larger" -> return scaledBy(LARGER_PERMILLE)
        }
        val length = parseCssLength(value) ?: return null
        val scale = when (length.unit) {
            "em" -> scaleMilli.toLong() * length.milli / MILLI
            "%" -> scaleMilli.toLong() * length.milli / PERCENT_MILLI
            "rem" -> rootScaleMilli.toLong() * length.milli / MILLI
            "px" -> length.milli / PX_PER_EM
            "pt" -> length.milli / PT_PER_EM
            else -> return null
        }
        return scale.coerceIn(MIN_ABSOLUTE_SCALE_MILLI, MAX_ABSOLUTE_SCALE_MILLI).toInt()
    }

    /** The font size of this style times [permille] thousandths, kept within what a font size can be. */
    internal fun scaledBy(permille: Int): Int =
        (scaleMilli.toLong() * permille / MILLI).coerceIn(MIN_ABSOLUTE_SCALE_MILLI, MAX_ABSOLUTE_SCALE_MILLI).toInt()

    internal companion object {
        const val DEFAULT_SCALE_MILLI = 1000
        const val SMALLER_PERMILLE = 833
        const val LARGER_PERMILLE = 1200
        private const val MARGIN_PARTS = 4
        private const val MARGIN_BOTTOM_AT = 3
        private const val PERCENT_MILLI = 100_000L
        private const val MIN_ABSOLUTE_SCALE_MILLI = 100L
        private const val MAX_ABSOLUTE_SCALE_MILLI = 10_000L
        private val MONOSPACE_FAMILIES = setOf("monospace", "courier", "courier new", "consolas", "menlo", "monaco")
        private val FONT_SIZE_KEYWORDS = mapOf(
            "xx-small" to 600, "x-small" to 750, "small" to 890, "medium" to 1000,
            "large" to 1200, "x-large" to 1500, "xx-large" to 2000,
        )
        private val EMPHASIS_SHAPES = mapOf(
            "sesame" to RichEmphasisStyle.SESAME,
            "dot" to RichEmphasisStyle.DOT,
            "circle" to RichEmphasisStyle.CIRCLE,
            "triangle" to RichEmphasisStyle.TRIANGLE,
            "double-circle" to RichEmphasisStyle.DOUBLE_CIRCLE,
        )
    }
}

private fun String.removeVendorPrefix(): String = when {
    startsWith("-epub-") -> removePrefix("-epub-")
    startsWith("-webkit-") -> removePrefix("-webkit-")
    startsWith("-moz-") -> removePrefix("-moz-")
    startsWith("-ms-") -> removePrefix("-ms-")
    else -> this
}

private fun fontWeight(value: String): Boolean? = when (value) {
    "bold", "bolder" -> true
    "normal", "lighter" -> false
    else -> value.toIntOrNull()?.let { it >= BOLD_WEIGHT }
}

private const val BOLD_WEIGHT = 600

/** [emMilli] thousandths of an em as half-em steps, rounded, clamped to `0..maximum`. */
internal fun emToSteps(emMilli: Long, maximum: Int): Int {
    if (emMilli <= 0) return 0
    return ((emMilli * 2 + MILLI / 2) / MILLI).coerceAtMost(maximum.toLong()).toInt()
}
