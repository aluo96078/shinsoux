package dev.shinsou.kmp.content.acquisition

/** A start tag read by [HtmlTokenizer]. */
internal class HtmlTag(
    /** The element's local name in lower case, without a namespace prefix. */
    val name: String,
    /** The name as written, prefix and case included. */
    val rawName: String,
    /** The attributes by lower-case name, as written otherwise (entities not decoded). */
    val attributes: Map<String, String>,
    val selfClosing: Boolean,
)

/** What [HtmlTokenizer] reads out of a document, in the order it finds it. */
internal interface HtmlSink {
    fun startElement(tag: HtmlTag)

    fun endElement(name: String)

    /** Text, its character references decoded (CDATA and a stray `<` as they are); never empty. */
    fun text(text: String)

    /**
     * A piece of a text that goes on in the next call of [textPart] or [text] (the last piece of a text comes by [text]): a text too long
     * to be made whole is given in pieces of [HtmlTokenizer.TEXT_PIECE_CHARS] or so, cut where no character reference is. A sink that
     * reads each text as one thing overrides it; the default is to take each piece as a text of its own.
     */
    fun textPart(text: String) = text(text)

    /** The content of a `script` or `style` element, which is not read as markup. */
    fun rawText(element: String, content: String)
}

/**
 * A lenient HTML reader (the document may be XHTML or sloppy HTML): it finds tags, attributes and
 * text and gives them to a [HtmlSink] without ever building a tree. Both the plain-text reading of
 * an EPUB and the rich one run on it, so they agree on what the markup says.
 *
 * The document is any [CharSequence] (docs/architecture/0012, problem 5): a [String], or a [PagedText] of a document too large to hold,
 * read through its window. What is made of it is bounded whatever its size: a text is given in pieces ([HtmlSink.textPart]), a value
 * longer than [ATTRIBUTE_VALUE_CHARS] and the content of a `script` or `style` longer than [RAW_TEXT_CHARS] are cut to that, and a name
 * longer than [NAME_CHARS] is cut. A document with nothing that long is read exactly as it always was. [end] reads only the document up
 * to it (the head of a document is read as a document of its own).
 */
internal class HtmlTokenizer(
    private val html: CharSequence,
    private val sink: HtmlSink,
    private val checkpoint: () -> Unit,
    private val end: Int = html.length,
    private val pieceChars: Int = TEXT_PIECE_CHARS,
) {
    private var cursor = 0

    fun run() {
        var steps = 0
        while (cursor < end) {
            if (++steps % CHECKPOINT_STEPS == 0) checkpoint()
            val lt = html.indexOfBefore('<', cursor, end)
            if (lt < 0) {
                text(cursor, end, decode = true)
                cursor = end
            } else {
                if (lt > cursor) text(cursor, lt, decode = true)
                cursor = markup(lt)
            }
        }
    }

    /** Gives the sink the text from [from] to [to], in pieces when it is long (the last piece comes by [HtmlSink.text]). */
    private fun text(from: Int, to: Int, decode: Boolean) {
        if (to <= from) return
        if (to - from <= pieceChars) {
            val raw = html.slice(from, to)
            val value = if (decode) decodeHtmlEntities(raw) else raw
            if (value.isNotEmpty()) sink.text(value)
            return
        }
        var at = from
        while (at < to) {
            checkpoint()
            val limit = minOf(pieceChars, to - at)
            val consumed: Int
            val value: String
            if (decode) {
                // The piece reads on past its end as far as a character reference that begins in it may reach.
                val piece = decodeHtmlEntitiesUpTo(html.slice(at, minOf(to, at + limit + MAX_REFERENCE_LOOKAHEAD)), limit)
                consumed = piece.consumed
                value = piece.text
            } else {
                consumed = limit
                value = html.slice(at, at + limit)
            }
            at += consumed
            if (at >= to) sink.text(value) else sink.textPart(value)
        }
    }

    /** Handles the markup at [lt]; the position after it. */
    private fun markup(lt: Int): Int = when {
        startsWithAt("<!--", lt) -> afterOrEnd(html.indexOfString("-->", lt + COMMENT_OPEN_LENGTH, end), COMMENT_CLOSE_LENGTH)
        startsWithAt("<![CDATA[", lt) -> {
            val close = html.indexOfString("]]>", lt, end)
            val textEnd = if (close < 0) end else close
            text(lt + CDATA_OPEN_LENGTH, maxOf(textEnd, lt + CDATA_OPEN_LENGTH).coerceAtMost(end), decode = false)
            afterOrEnd(close, CDATA_CLOSE_LENGTH)
        }
        startsWithAt("<!", lt) || startsWithAt("<?", lt) -> afterOrEnd(html.indexOfBefore('>', lt, end), 1)
        startsTag(lt) -> tag(lt)
        else -> {
            sink.text("<")
            lt + 1
        }
    }

    private fun startsWithAt(prefix: String, at: Int): Boolean =
        at + prefix.length <= end && prefix.indices.all { html[at + it] == prefix[it] }

    /** Whether the '<' at [lt] opens or closes an element (a letter, or '/' and a letter, follows). */
    private fun startsTag(lt: Int): Boolean {
        val next = charAt(lt + 1) ?: return false
        return next.isLetter() || next == '/' && charAt(lt + 2)?.isLetter() == true
    }

    private fun charAt(index: Int): Char? = if (index < end) html[index] else null

    private fun afterOrEnd(index: Int, length: Int): Int = if (index < 0) end else index + length

    private fun tag(lt: Int): Int {
        val closing = html[lt + 1] == '/'
        val nameStart = lt + if (closing) 2 else 1
        var position = nameStart
        while (position < end && position - nameStart < ELEMENT_NAME_LIMIT && isNameChar(html[position])) position++
        val rawName = html.slice(nameStart, position)
        val name = rawName.lowercase().substringAfter(':')
        val attributes = LinkedHashMap<String, String>()
        position = readAttributes(position, attributes)
        // `position` is at the closing '>' (or the end of the document).
        val tagEnd = (position + 1).coerceAtMost(end)
        val selfClosing = position in 1 until end && html[position - 1] == '/'
        return if (closing) {
            sink.endElement(name)
            tagEnd
        } else {
            sink.startElement(HtmlTag(name, rawName, attributes, selfClosing))
            if ((name == "script" || name == "style") && !selfClosing) rawTextEnd(name, tagEnd) else tagEnd
        }
    }

    private fun isNameChar(char: Char): Boolean = !char.isWhitespace() && char != '/' && char != '>'

    /** Reads attributes from [from] up to the tag's '>'; the position of that '>' (the end when there is none). */
    private fun readAttributes(from: Int, into: MutableMap<String, String>): Int {
        var position = from
        var steps = 0
        while (position < end && html[position] != '>') {
            if (++steps % CHECKPOINT_STEPS == 0) checkpoint()
            position = readAttribute(position, into)
        }
        return position
    }

    /** Reads the attribute at [from] (or steps over a separator); the position after it. */
    private fun readAttribute(from: Int, into: MutableMap<String, String>): Int {
        if (html[from].isWhitespace() || html[from] == '/') return from + 1
        var nameEnd = from
        while (nameEnd < end && html[nameEnd] != '=' && isNameChar(html[nameEnd])) nameEnd++
        val name = html.slice(from, minOf(nameEnd, from + NAME_CHARS)).lowercase()
        val equals = skipWhitespace(nameEnd)
        val hasValue = equals < end && html[equals] == '='
        val (value, next) = if (hasValue) readAttributeValue(skipWhitespace(equals + 1)) else "" to maxOf(nameEnd, from + 1)
        if (name.isNotEmpty() && into.size < ATTRIBUTE_LIMIT) into[name] = value
        return next
    }

    private fun skipWhitespace(from: Int): Int {
        var position = from
        while (position < end && html[position].isWhitespace()) position++
        return position
    }

    private fun readAttributeValue(from: Int): Pair<String, Int> {
        val quote = charAt(from)
        return when {
            quote == null -> "" to end
            quote == '"' || quote == '\'' -> {
                val close = html.indexOfBefore(quote, from + 1, end)
                val valueEnd = if (close < 0) end else close
                html.slice(from + 1, minOf(valueEnd, from + 1 + ATTRIBUTE_VALUE_CHARS)) to if (close < 0) end else close + 1
            }
            else -> {
                var valueEnd = from
                while (valueEnd < end && isNameChar(html[valueEnd]) && html[valueEnd] != '/') valueEnd++
                html.slice(from, minOf(valueEnd, from + ATTRIBUTE_VALUE_CHARS)) to valueEnd
            }
        }
    }

    /** Gives the content of a `script` or `style` element to the sink; the position after its end tag. */
    private fun rawTextEnd(name: String, from: Int): Int {
        val close = html.indexOfString("</$name", from, end, ignoreCase = true)
        val textEnd = if (close < 0) end else close
        sink.rawText(name, html.slice(from, minOf(textEnd, from + RAW_TEXT_CHARS)))
        return if (close < 0) end else afterOrEnd(html.indexOfBefore('>', close, end), 1)
    }

    internal companion object {
        const val ELEMENT_NAME_LIMIT = 64
        const val ATTRIBUTE_LIMIT = 32
        const val CHECKPOINT_STEPS = 256
        const val COMMENT_OPEN_LENGTH = 4
        const val COMMENT_CLOSE_LENGTH = 3
        const val CDATA_OPEN_LENGTH = 9
        const val CDATA_CLOSE_LENGTH = 3

        /** A text longer than this is given to the sink in pieces. */
        const val TEXT_PIECE_CHARS = 64 * 1024

        /** How far past the end of a piece a character reference that begins in it may reach (the longest reference and its end). */
        const val MAX_REFERENCE_LOOKAHEAD = 40

        /** The longest attribute value read; a longer one is cut (no document that is not made to be hostile has one). */
        const val ATTRIBUTE_VALUE_CHARS = 1 shl 20

        /** The longest `script` or `style` content read. */
        const val RAW_TEXT_CHARS = 1 shl 20

        /** The longest attribute name read. */
        const val NAME_CHARS = 1_024
    }
}

/** The text from [from] to [to] as a string; a [PagedText] is read in one copy. */
private fun CharSequence.slice(from: Int, to: Int): String = when (this) {
    is String -> this.substring(from, to)
    else -> subSequence(from, to).toString()
}

/** The index of the first [char] in `[from, end)`, or -1. */
private fun CharSequence.indexOfBefore(char: Char, from: Int, end: Int): Int {
    val found = indexOfChar(char, from)
    return if (found in 0 until end) found else -1
}

/** The index of the first [target] in `[from, end)`, or -1. */
internal fun CharSequence.indexOfString(target: String, from: Int = 0, end: Int = length, ignoreCase: Boolean = false): Int {
    if (target.isEmpty()) return from.coerceAtMost(end)
    val last = end - target.length
    var at = from.coerceAtLeast(0)
    var found = -1
    while (found < 0 && at <= last) {
        val candidate = if (ignoreCase) indexOfCaseless(target[0], at, last + 1) else indexOfBefore(target[0], at, last + 1)
        if (candidate < 0) {
            at = last + 1
        } else if (matchesAt(target, candidate, ignoreCase)) {
            found = candidate
        } else {
            at = candidate + 1
        }
    }
    return found
}

private fun CharSequence.matchesAt(target: String, at: Int, ignoreCase: Boolean): Boolean =
    (1 until target.length).all { this[at + it].equals(target[it], ignoreCase) }

private fun CharSequence.indexOfCaseless(char: Char, from: Int, end: Int): Int {
    var at = from
    while (at < end && !this[at].equals(char, ignoreCase = true)) at++
    return if (at < end) at else -1
}
