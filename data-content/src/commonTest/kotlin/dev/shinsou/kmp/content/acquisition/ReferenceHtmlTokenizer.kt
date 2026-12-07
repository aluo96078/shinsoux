package dev.shinsou.kmp.content.acquisition

/*
 * The tokenizer as it was before docs/architecture/0012 problem 5 made it read any [CharSequence] in pieces (a document held whole as a
 * string, no limit on what a text, a value or a raw text may be), kept as the reference [HtmlTokenizerEquivalenceTest] holds the new one to.
 */
internal class ReferenceHtmlTokenizer(
    private val html: String,
    private val sink: HtmlSink,
    private val checkpoint: () -> Unit,
) {
    private var cursor = 0

    fun run() {
        var steps = 0
        while (cursor < html.length) {
            if (++steps % 256 == 0) checkpoint()
            val lt = html.indexOf('<', cursor)
            if (lt < 0) {
                text(html.substring(cursor), decode = true)
                cursor = html.length
            } else {
                if (lt > cursor) text(html.substring(cursor, lt), decode = true)
                cursor = markup(lt)
            }
        }
    }

    private fun text(raw: String, decode: Boolean) {
        if (raw.isEmpty()) return
        val value = if (decode) decodeHtmlEntities(raw) else raw
        if (value.isNotEmpty()) sink.text(value)
    }

    private fun markup(lt: Int): Int = when {
        html.startsWith("<!--", lt) -> afterOrEnd(html.indexOf("-->", lt + 4), 3)
        html.startsWith("<![CDATA[", lt) -> {
            val close = html.indexOf("]]>", lt)
            val end = if (close < 0) html.length else close
            text(html.substring(lt + 9, end.coerceAtLeast(lt + 9)), decode = false)
            afterOrEnd(close, 3)
        }
        html.startsWith("<!", lt) || html.startsWith("<?", lt) -> afterOrEnd(html.indexOf('>', lt), 1)
        startsTag(lt) -> tag(lt)
        else -> {
            text("<", decode = false)
            lt + 1
        }
    }

    private fun startsTag(lt: Int): Boolean {
        val next = html.getOrNull(lt + 1) ?: return false
        return next.isLetter() || next == '/' && html.getOrNull(lt + 2)?.isLetter() == true
    }

    private fun afterOrEnd(index: Int, length: Int): Int = if (index < 0) html.length else index + length

    private fun tag(lt: Int): Int {
        val closing = html[lt + 1] == '/'
        val nameStart = lt + if (closing) 2 else 1
        var position = nameStart
        while (position < html.length && position - nameStart < 64 && isNameChar(html[position])) position++
        val rawName = html.substring(nameStart, position)
        val name = rawName.lowercase().substringAfter(':')
        val attributes = LinkedHashMap<String, String>()
        position = readAttributes(position, attributes)
        val end = (position + 1).coerceAtMost(html.length)
        val selfClosing = position in 1 until html.length && html[position - 1] == '/'
        return if (closing) {
            sink.endElement(name)
            end
        } else {
            sink.startElement(HtmlTag(name, rawName, attributes, selfClosing))
            if ((name == "script" || name == "style") && !selfClosing) rawTextEnd(name, end) else end
        }
    }

    private fun isNameChar(char: Char): Boolean = !char.isWhitespace() && char != '/' && char != '>'

    private fun readAttributes(from: Int, into: MutableMap<String, String>): Int {
        var position = from
        while (position < html.length && html[position] != '>') position = readAttribute(position, into)
        return position
    }

    private fun readAttribute(from: Int, into: MutableMap<String, String>): Int {
        if (html[from].isWhitespace() || html[from] == '/') return from + 1
        var nameEnd = from
        while (nameEnd < html.length && html[nameEnd] != '=' && isNameChar(html[nameEnd])) nameEnd++
        val name = html.substring(from, nameEnd).lowercase()
        val equals = skipWhitespace(nameEnd)
        val hasValue = equals < html.length && html[equals] == '='
        val (value, next) = if (hasValue) readAttributeValue(skipWhitespace(equals + 1)) else "" to maxOf(nameEnd, from + 1)
        if (name.isNotEmpty() && into.size < 32) into[name] = value
        return next
    }

    private fun skipWhitespace(from: Int): Int {
        var position = from
        while (position < html.length && html[position].isWhitespace()) position++
        return position
    }

    private fun readAttributeValue(from: Int): Pair<String, Int> {
        val quote = html.getOrNull(from)
        return when {
            quote == null -> "" to html.length
            quote == '"' || quote == '\'' -> {
                val close = html.indexOf(quote, from + 1)
                html.substring(from + 1, if (close < 0) html.length else close) to if (close < 0) html.length else close + 1
            }
            else -> {
                var end = from
                while (end < html.length && isNameChar(html[end]) && html[end] != '/') end++
                html.substring(from, end) to end
            }
        }
    }

    private fun rawTextEnd(name: String, from: Int): Int {
        val close = html.indexOf("</$name", from, ignoreCase = true)
        val end = if (close < 0) html.length else close
        sink.rawText(name, html.substring(from, end))
        return if (close < 0) html.length else afterOrEnd(html.indexOf('>', close), 1)
    }
}
