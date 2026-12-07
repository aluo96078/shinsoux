package dev.shinsou.kmp.content.acquisition

/*
 * An XHTML document read as a stream of elements and text without a tree of it (docs/reports/0012, second round, item 1): the document the
 * reader's semantic extraction (search, speech, annotations) reads. What it makes of the bytes is what the extraction made of them before it was a
 * stream, step for step, so that a document reads the same or is refused the same:
 *
 *  1. the bytes are decoded as text is ([StreamedDocumentDecoder]: byte-order mark, strict UTF-8 or UTF-16, line ends normalized);
 *  2. the first `<!DOCTYPE ...>` anywhere in the text is taken out, if it is a simple one ([DoctypeStage]);
 *  3. the encoding named by a declaration near the start is made UTF-8, the encoding the text has from here on ([HeadStage]);
 *  4. the text, as UTF-8, may be at most [maximumUtf8Bytes] ([Utf8SizeStage]);
 *  5. [StreamingXmlParser] reads it, as [BoundedXmlParser] does, and reports each element and piece of text to the handler, which keeps what it
 *     needs.
 *
 * What is held is bounded whatever the document: a few thousand characters (the parts of steps 2 and 3), the stack of open elements and the text
 * the parser has not yet handed on.
 */

/** What [SemanticXmlStream] reports: elements as they open and close, and their text in pieces (consecutive pieces are one text). */
public interface SemanticXmlHandler {
    /** [element] has no content (its names and attributes only); [depth] is 0 for the document element. */
    public fun startElement(element: XmlElement, depth: Int)

    public fun text(text: String)

    public fun endElement(element: XmlElement, depth: Int)
}

/** Reads an XHTML document that comes in slices of bytes ([feed], then [finish]) and reports it to [handler]; throws [IllegalArgumentException] for a document that is not valid. */
public class SemanticXmlStream(
    handler: SemanticXmlHandler,
    cancellationCheckpoint: () -> Unit = {},
    maximumUtf8Bytes: Long,
    maximumElements: Int = MAX_XML_NODES,
) {
    private val parser = StreamingXmlParser(
        object : XmlStreamHandler {
            override fun start(element: XmlElement, depth: Int) = handler.startElement(element, depth)

            override fun text(text: String) = handler.text(text)

            override fun end(element: XmlElement, depth: Int) = handler.endElement(element, depth)
        },
        cancellationCheckpoint,
        maximumElements,
    )
    private val stages: CharStage =
        DoctypeStage(HeadStage(Utf8SizeStage(ParserStage(parser), maximumUtf8Bytes)), cancellationCheckpoint)
    private val decoder = StreamedDocumentDecoder(cancellationCheckpoint) { chars, count ->
        stages.accept(chars.concatToString(0, count))
    }

    public fun feed(bytes: ByteArray, offset: Int, length: Int) {
        require(offset >= 0 && length >= 0 && length <= bytes.size - offset) { "The slice is outside the bytes" }
        decoder.feed(bytes, offset, length)
    }

    /** The document has no more bytes: it must be a whole one. */
    public fun finish() {
        decoder.finish()
        stages.finish()
    }
}

/** One step of what the characters of the document pass through. */
private interface CharStage {
    fun accept(chars: CharSequence)

    fun finish()
}

/**
 * Takes out the first `<!DOCTYPE ...>` of the text, wherever it is (it is a legacy public one in an XHTML document, never resolved): it must end
 * within [MAX_DOCTYPE_CHARS], have no `[`, `]` or second `<` in it, and come where a declaration may (the text before it has no `<`, or begins
 * with the XML declaration). Anything else is a document that is refused.
 */
private class DoctypeStage(private val next: CharStage, private val checkpoint: () -> Unit) : CharStage {
    private val window = StringBuilder()
    private var taken = false

    /** What the text before the point the stage has passed on holds, to judge a DOCTYPE by. */
    private var sawOpening = false
    private var leadingBlankPassed = false
    private val lead = StringBuilder()

    override fun accept(chars: CharSequence) {
        if (taken) {
            next.accept(chars)
            return
        }
        window.append(chars)
        scan(atEnd = false)
    }

    override fun finish() {
        if (!taken) scan(atEnd = true)
        next.finish()
    }

    private fun scan(atEnd: Boolean) {
        checkpoint()
        val start = indexOfDoctype()
        when {
            start >= 0 -> take(start, atEnd)
            // What cannot be the start of one is passed on; the last characters that could be wait for the next ones.
            else -> passOn(if (atEnd) window.length else maxOf(0, window.length - (DOCTYPE_PREFIX.length - 1)))
        }
    }

    private fun indexOfDoctype(): Int {
        var at = 0
        while (at + DOCTYPE_PREFIX.length <= window.length) {
            if (window.startsWith(DOCTYPE_PREFIX, at, ignoreCase = true)) return at
            at++
        }
        return -1
    }

    private fun take(start: Int, atEnd: Boolean) {
        val end = window.indexOf('>', start + DOCTYPE_PREFIX.length)
        if (end < 0) {
            // It has to end within the limit (its '>' is at most that far from its start); until it does, the text before it goes on.
            require(!atEnd && window.length - start <= MAX_DOCTYPE_CHARS) { "EPUB XHTML DOCTYPE is invalid or too large" }
            passOn(start)
            return
        }
        require(end - start <= MAX_DOCTYPE_CHARS) { "EPUB XHTML DOCTYPE is invalid or too large" }
        passOn(start)
        val declaration = window.substring(0, end - start + 1)
        require('[' !in declaration && ']' !in declaration && declaration.count { it == '<' } == 1) {
            "EPUB XHTML internal entity subsets are not supported"
        }
        require(!sawOpening || lead.startsWith(XML_DECLARATION_START)) { "EPUB XHTML DOCTYPE must precede the document element" }
        taken = true
        val rest = window.substring(end - start + 1)
        window.setLength(0)
        if (rest.isNotEmpty()) next.accept(rest)
    }

    /** Passes the first [count] characters of the window on, and notes what they hold. */
    private fun passOn(count: Int) {
        if (count <= 0) return
        val passed = window.substring(0, count)
        window.deleteRange(0, count)
        for (character in passed) {
            if (character == '<') sawOpening = true
            if (!leadingBlankPassed && character.isWhitespace()) continue
            leadingBlankPassed = true
            if (lead.length < XML_DECLARATION_START.length) lead.append(character)
        }
        next.accept(passed)
    }

    private companion object {
        const val DOCTYPE_PREFIX = "<!DOCTYPE"
        const val XML_DECLARATION_START = "<?xml"
        const val MAX_DOCTYPE_CHARS = 2_048
    }
}

/**
 * Makes the encoding a declaration at the start of the text names UTF-8, as the text is from here on, and refuses a declaration that names any
 * other: found in the first [MAX_DECLARATION_SCAN] characters, as the reading it replaces found it.
 */
private class HeadStage(private val next: CharStage) : CharStage {
    private val head = StringBuilder()
    private var released = false

    override fun accept(chars: CharSequence) {
        if (released) {
            next.accept(chars)
            return
        }
        head.append(chars)
        if (head.length >= HEAD_CHARS) release()
    }

    override fun finish() {
        if (!released) release()
        next.finish()
    }

    private fun release() {
        released = true
        var text = head.toString()
        head.setLength(0)
        ENCODING_DECLARATION.find(text.take(MAX_DECLARATION_SCAN))?.let { match ->
            text = text.replaceRange(match.range, match.groupValues[1] + "UTF-8" + match.groupValues[3])
        }
        // What the reader of the text sees at its start: without the byte-order mark that the UTF-8 of it begins with.
        val declaration = XML_DECLARATION.find(text.removePrefix("\uFEFF").take(MAX_DECLARATION_SCAN))
        val encoding = declaration?.let { XML_ENCODING.find(it.value)?.groupValues?.get(2) }
        require(encoding == null || encoding.equals("UTF-8", ignoreCase = true) || encoding.equals("UTF8", ignoreCase = true)) {
            "EPUB XML declares an unsupported or conflicting encoding"
        }
        if (text.isNotEmpty()) next.accept(text)
    }

    private companion object {
        /** The declaration is looked for in the first [MAX_DECLARATION_SCAN] characters and may take up to that many fewer when its encoding is named UTF-8; the rest of what is read then is the start. */
        const val HEAD_CHARS = 2 * MAX_DECLARATION_SCAN + 1
        val ENCODING_DECLARATION = Regex("(?i)(<\\?xml[^>]*?encoding\\s*=\\s*([\"']))[^\"']+([\"'][^>]*?\\?>)")
    }
}

/** Counts the UTF-8 bytes of the text as it passes, which may not be more than [maximumBytes] (the size the text as bytes would be). */
private class Utf8SizeStage(private val next: CharStage, private val maximumBytes: Long) : CharStage {
    private var bytes = 0L

    override fun accept(chars: CharSequence) {
        for (character in chars) {
            bytes += when {
                character.code < 0x80 -> 1
                character.code < 0x800 -> 2
                character.isSurrogate() -> 2
                else -> 3
            }
        }
        require(bytes <= maximumBytes) { "EPUB XML exceeds the configured size limit" }
        next.accept(chars)
    }

    override fun finish() = next.finish()
}

/** Gives the parser the characters, never ending a call between the two halves of a character outside the BMP. */
private class ParserStage(private val parser: StreamingXmlParser) : CharStage {
    private val held = StringBuilder()

    override fun accept(chars: CharSequence) {
        held.append(chars)
        val keep = if (held.isNotEmpty() && held[held.length - 1].isHighSurrogate()) 1 else 0
        val count = held.length - keep
        if (count == 0) return
        val piece = held.substring(0, count)
        held.deleteRange(0, count)
        parser.feedCharacters(piece)
    }

    override fun finish() {
        if (held.isNotEmpty()) parser.feedCharacters(held.toString())
        held.setLength(0)
        parser.finishCharacters()
    }
}
