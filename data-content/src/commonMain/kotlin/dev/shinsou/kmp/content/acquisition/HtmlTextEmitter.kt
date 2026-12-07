package dev.shinsou.kmp.content.acquisition

/**
 * Where the characters of a line written by [HtmlTextEmitter] came from: the buffer the line was built in is longer than the line
 * written (spaces and what was inserted are trimmed), and a position of the buffer (a span's start, an object, an anchor) is told
 * as a position of the line. [at] maps each position `0..bufferLength` of the buffer to a position of the line (a trimmed one maps to
 * the nearest kept one). The line is made of one run of the buffer, or of the pieces of it that were inserted when it held nothing else;
 * no array as long as the buffer is made for either.
 */
internal class LineMap private constructor(
    /** The kept parts of the buffer, as `[starts[i], ends[i])`, in order. */
    private val starts: IntArray,
    private val ends: IntArray,
    private val before: IntArray,
    val bufferLength: Int,
    /** How many characters the line holds. */
    val length: Int,
) {
    /** The position in the line of the buffer position [index] (0..bufferLength): how many kept characters lie before it. */
    fun at(index: Int): Int = if (starts.size == 1) (index - starts[0]).coerceIn(0, length) else atInRuns(index)

    private fun atInRuns(index: Int): Int {
        var low = 0
        var high = starts.size
        // The first run that ends after the position.
        while (low < high) {
            val mid = (low + high) ushr 1
            if (ends[mid] <= index) low = mid + 1 else high = mid
        }
        return if (low == starts.size) length else before[low] + (index - starts[low]).coerceAtLeast(0)
    }

    companion object {
        fun ofRun(start: Int, end: Int, bufferLength: Int): LineMap =
            LineMap(intArrayOf(start), intArrayOf(end), intArrayOf(0), bufferLength, end - start)

        fun ofRuns(starts: IntArray, ends: IntArray, bufferLength: Int): LineMap {
            val before = IntArray(starts.size)
            var total = 0
            for (index in starts.indices) {
                before[index] = total
                total += ends[index] - starts[index]
            }
            return LineMap(starts, ends, before, bufferLength, total)
        }
    }
}

/** What the rich reading learns of each line [HtmlTextEmitter] writes. */
internal interface EmittedLineListener {
    /**
     * A line was written: it starts at [start] of the text and is [LineMap.length] characters long (its `\n` not counted). [map] maps
     * each position of the buffered line to a position of the line. [insertedOnly] is true when the line holds only inserted
     * characters, so the plain-text reading has no such line. [onlyObjectCharacter] is true when the line is the one character
     * [OBJECT_CHARACTER]; [significantChars] counts its characters that are neither white space nor [OBJECT_CHARACTER] (0 when [insertedOnly]).
     */
    fun lineWritten(start: Int, map: LineMap, insertedOnly: Boolean, onlyObjectCharacter: Boolean, significantChars: Int)

    /** The buffered line of [bufferLength] characters held nothing worth a line; [offset] is where the next line goes. */
    fun lineDropped(bufferLength: Int, offset: Int)
}

/**
 * The text of a book being built: lines of text, each ended by `\n`, headings between blank lines.
 * Whitespace is collapsed as a browser does outside `pre`; the full-width space (U+3000) that
 * indents a paragraph is kept.
 *
 * The rich reading adds characters the plain-text reading does not have (an object character for a
 * picture, the text of a converter's stray tag) with [insertInline]. They are kept out of every
 * decision the plain-text reading makes (collapsing spaces, trimming a line, what is a blank line), so
 * dropping them again ([insertions]) leaves exactly the text the plain-text reading writes. A line that
 * holds nothing else is an inserted line, `\n` included.
 *
 * What a line costs is its own characters once, however long it is (a paragraph of millions of characters has no array beside it):
 * the line is judged by scanning it, and what it keeps is told as runs of the buffer ([LineMap]). When [spill] is given, the text
 * written is handed to it in pieces of about [SPILL_CHARS] as it is written (a line too, piece by piece), so that the text of a
 * document need not be held to be written.
 */
internal class HtmlTextEmitter(
    private val limitChars: Int,
    private val listener: EmittedLineListener? = null,
    private val spill: ((String) -> Unit)? = null,
    private val spillChars: Int = SPILL_CHARS,
    maxLineChars: Int = MAX_LINE_CHARS,
) {
    private val out = StringBuilder()
    private val line = LineBuffer(maxLineChars)
    private val lineInsertionStarts = IntList()
    private val lineInsertionEnds = IntList()
    private val insertionStarts = IntList()
    private val insertionEnds = IntList()
    private var pendingBlank = false
    /** How many characters of the text have been handed out by [drain]; [out] holds the text from there on. */
    private var drained = 0
    private var drainedBlank = true
    private var projectedLength = 0
    private var projectedInLine = 0
    private var lastProjected = ' '
    var exceeded: Boolean = false
        private set

    /** The length of the text written so far (the end of the last line), what [drain] handed out included. */
    val length: Int get() = drained + out.length

    /** How many characters the text would have without what was inserted. */
    val projectedTextLength: Int get() = projectedLength

    val isBlank: Boolean get() = drainedBlank && out.isBlank()

    /** The length of the line being built, which positions in it are counted in. */
    val bufferLength: Int get() = line.length

    /** Whether the line being built holds a character that is not inserted. */
    val bufferHasProjected: Boolean get() = projectedInLine > 0

    /** The ranges of the text that were inserted, in order, joined where they touch. */
    val insertions: List<IntRange> get() = (0 until insertionStarts.size).map { insertionStarts[it] until insertionEnds[it] }

    /** How many ranges [insertions] holds, and the start and end (exclusive) of the one at [index]; no list is made. */
    val insertionCount: Int get() = insertionStarts.size

    fun insertionStart(index: Int): Int = insertionStarts[index]

    fun insertionEnd(index: Int): Int = insertionEnds[index]

    /**
     * The text written since the last call (the whole of it, the first time), which the emitter then forgets: a book too large to
     * hold is written out a document at a time. Positions ([length], the offsets the listener hears) go on counting from the start
     * of the book. Call it between documents, when no line is being built.
     */
    fun drain(): String {
        val chunk = out.toString()
        if (drainedBlank && chunk.isNotBlank()) drainedBlank = false
        drained += out.length
        out.setLength(0)
        return chunk
    }

    fun text(chars: CharSequence, preformatted: Boolean) {
        for (char in chars) {
            when {
                char == '\n' || char == '\r' -> if (preformatted) flushLine() else collapsedSpace()
                char in SPACE_CHARACTERS -> if (preformatted) appendProjected(' ') else collapsedSpace()
                char < ' ' || char in '\u007F'..'\u009F' -> Unit
                else -> appendProjected(char)
            }
        }
    }

    /** Adds [chars] to the line as characters of the rich reading only. */
    fun insertInline(chars: CharSequence) {
        if (chars.isEmpty()) return
        val start = line.length
        line.append(chars)
        noteLineInsertion(start, line.length)
    }

    private fun appendProjected(char: Char) {
        line.append(char)
        projectedInLine++
        lastProjected = char
    }

    private fun collapsedSpace() {
        when {
            projectedInLine == 0 -> Unit
            lastProjected != ' ' -> appendProjected(' ')
            // The space is already there; after an inserted word, the text still wants one between them.
            lineInsertionEnds.size > 0 && lineInsertionEnds.last() == line.length && line.last() != ' ' -> {
                val start = line.length
                line.append(' ')
                noteLineInsertion(start, line.length)
            }
        }
    }

    private fun noteLineInsertion(start: Int, end: Int) {
        if (lineInsertionEnds.size > 0 && lineInsertionEnds.last() == start) {
            lineInsertionEnds.setLast(end)
        } else {
            lineInsertionStarts.add(start)
            lineInsertionEnds.add(end)
        }
    }

    fun breakLine() = flushLine()

    fun blankLine() {
        flushLine()
        pendingBlank = true
    }

    fun endDocument() = flushLine()

    /**
     * What the line being built keeps, found by scanning it. A character of the text is kept between its first and last that is not a
     * space; an inserted character is kept between the first and last of any kind (so an inserted tag keeps its inner spaces); a space
     * the plain text trims, between the text and what was inserted next to it, stays as an inserted one.
     *
     * A line with text in it keeps everything from its first to its last character that is not a space; one without keeps only what
     * was inserted in that stretch. [keptFrom] to [keptTo] is the stretch (empty when the line is dropped).
     */
    private class Judgement(
        val keptFrom: Int,
        val keptTo: Int,
        /** First and last character of the text (not inserted, not a space); -1 when there is none. */
        val first: Int,
        val last: Int,
        /** Whether the text holds only white space or nothing. */
        val projectedBlank: Boolean,
    )

    private fun judge(): Judgement {
        val length = line.length
        var anyFirst = 0
        while (anyFirst < length && line[anyFirst] == ' ') anyFirst++
        if (anyFirst == length) return Judgement(0, 0, -1, -1, true)
        var anyLast = length - 1
        while (line[anyLast] == ' ') anyLast--
        val first = firstOfText()
        val last = if (first >= 0) lastOfText() else -1
        val blank = first < 0 || textIsOnlyWhitespace(first, last)
        return Judgement(anyFirst, anyLast + 1, first, last, blank)
    }

    /** The first character of the line that is not inserted and not a space, scanning the stretches between the insertions; -1 when there is none. */
    private fun firstOfText(): Int {
        var gapStart = 0
        val count = lineInsertionStarts.size
        for (index in 0..count) {
            val gapEnd = if (index < count) lineInsertionStarts[index] else line.length
            var at = gapStart
            while (at < gapEnd && line[at] == ' ') at++
            if (at < gapEnd) return at
            gapStart = if (index < count) lineInsertionEnds[index] else line.length
        }
        return -1
    }

    /** The last character of the line that is not inserted and not a space; -1 when there is none. */
    private fun lastOfText(): Int {
        var gapEnd = line.length
        for (index in lineInsertionStarts.size downTo 0) {
            val start = if (index > 0) lineInsertionEnds[index - 1] else 0
            var at = gapEnd - 1
            while (at >= start && line[at] == ' ') at--
            if (at >= start) return at
            if (index > 0) gapEnd = lineInsertionStarts[index - 1]
        }
        return -1
    }

    /** Whether the characters of the text between [first] and [last] are all white space (the inserted ones are not looked at). */
    private fun textIsOnlyWhitespace(first: Int, last: Int): Boolean {
        var position = first
        var next = 0
        val count = lineInsertionStarts.size
        while (position <= last) {
            while (next < count && lineInsertionEnds[next] <= position) next++
            if (next < count && lineInsertionStarts[next] <= position) {
                position = lineInsertionEnds[next]
                continue
            }
            if (!line[position].isWhitespace()) return false
            position++
        }
        return true
    }

    private fun flushLine() {
        val bufferLength = line.length
        val judged = judge()
        // Whatever is kept, and the runs of the buffer it is made of.
        val runStarts: IntArray
        val runEnds: IntArray
        if (judged.keptTo <= judged.keptFrom) {
            runStarts = EMPTY_INTS
            runEnds = EMPTY_INTS
        } else if (!judged.projectedBlank) {
            runStarts = intArrayOf(judged.keptFrom)
            runEnds = intArrayOf(judged.keptTo)
        } else {
            // Nothing of the text: only what was inserted between the first and last character that is not a space.
            val starts = IntList()
            val ends = IntList()
            for (index in 0 until lineInsertionStarts.size) {
                val from = maxOf(lineInsertionStarts[index], judged.keptFrom)
                val to = minOf(lineInsertionEnds[index], judged.keptTo)
                if (to > from) {
                    starts.add(from)
                    ends.add(to)
                }
            }
            runStarts = IntArray(starts.size) { starts[it] }
            runEnds = IntArray(ends.size) { ends[it] }
        }
        val kept = runStarts.indices.sumOf { runEnds[it] - runStarts[it] }
        if (kept == 0) {
            clearLine()
            listener?.lineDropped(bufferLength, length)
        } else {
            val map = if (runStarts.size == 1) LineMap.ofRun(runStarts[0], runEnds[0], bufferLength) else LineMap.ofRuns(runStarts, runEnds, bufferLength)
            writeLine(judged, runStarts, runEnds, map)
        }
    }

    private fun writeLine(judged: Judgement, runStarts: IntArray, runEnds: IntArray, map: LineMap) {
        val onlyInserted = judged.projectedBlank
        val content = map.length
        if (!onlyInserted) endPendingBlank()
        val start = length
        val keptProjected = if (onlyInserted) 0 else projectedCharsKept(judged)
        recordInsertions(start, content, judged, onlyInserted)
        val onlyObject = content == 1 && line[runStarts[0]] == OBJECT_CHARACTER
        var significant = 0
        for (run in runStarts.indices) significant += writeRun(runStarts[run], runEnds[run], countSignificant = listener != null && !onlyInserted)
        out.append('\n')
        if (!onlyInserted) projectedLength += keptProjected + 1
        if (length > limitChars) exceeded = true
        // The line has been written out of the buffer: the buffer is cleared before anyone is told, as it always was.
        clearLine()
        spillIfFull()
        listener?.lineWritten(start, map, onlyInserted, onlyObject, significant)
    }

    /** A blank line asked for before this one is written, unless nothing of the text has been written yet. */
    private fun endPendingBlank() {
        if (pendingBlank && projectedLength > 0) {
            out.append('\n')
            projectedLength++
        }
        pendingBlank = false
    }

    /** Writes the characters from [from] to [to] of the line (a piece at a time, spilling as it goes); how many are neither white space nor an object character, when asked. */
    private fun writeRun(from: Int, to: Int, countSignificant: Boolean): Int {
        var significant = 0
        var at = from
        while (at < to) {
            val pieceEnd = minOf(to, at + spillChars)
            if (countSignificant) {
                for (index in at until pieceEnd) {
                    val char = line[index]
                    if (!char.isWhitespace() && char != OBJECT_CHARACTER) significant++
                }
            }
            line.appendTo(out, at, pieceEnd)
            at = pieceEnd
            spillIfFull()
        }
        return significant
    }

    /** How many characters of the line kept are of the text: those between its first and last that are not inserted. */
    private fun projectedCharsKept(judged: Judgement): Int {
        var inserted = 0
        for (index in 0 until lineInsertionStarts.size) {
            val from = maxOf(lineInsertionStarts[index], judged.first)
            val to = minOf(lineInsertionEnds[index], judged.last + 1)
            if (to > from) inserted += to - from
        }
        return judged.last - judged.first + 1 - inserted
    }

    /** Notes the ranges of the content about to be written that are inserted; all of it, `\n` too, for an inserted line. */
    private fun recordInsertions(start: Int, contentLength: Int, judged: Judgement, onlyInserted: Boolean) {
        if (onlyInserted) {
            noteInsertion(start, start + contentLength + 1)
            return
        }
        // Inserted: what was inserted, and the spaces the text does not have between it and what was inserted: the ends of the stretch kept.
        val base = judged.keptFrom
        val ranges = ArrayList<IntRange>(lineInsertionStarts.size + 2)
        fun add(from: Int, to: Int) {
            if (to > from) ranges += from until to
        }
        add(judged.keptFrom, judged.first)
        for (index in 0 until lineInsertionStarts.size) {
            add(maxOf(lineInsertionStarts[index], judged.keptFrom), minOf(lineInsertionEnds[index], judged.keptTo))
        }
        add(judged.last + 1, judged.keptTo)
        var cursor = base
        for (range in ranges.sortedBy { it.first }) {
            val from = maxOf(range.first, cursor)
            val to = range.last + 1
            if (to > from) {
                noteInsertion(start + from - base, start + to - base)
                cursor = to
            }
        }
    }

    private fun noteInsertion(start: Int, end: Int) {
        if (insertionEnds.size > 0 && insertionEnds.last() == start) {
            insertionEnds.setLast(end)
        } else {
            insertionStarts.add(start)
            insertionEnds.add(end)
        }
    }

    private fun spillIfFull() {
        if (spill != null && out.length >= spillChars) spill.invoke(drain())
    }

    private fun clearLine() {
        line.clear()
        lineInsertionStarts.clear()
        lineInsertionEnds.clear()
        projectedInLine = 0
        lastProjected = ' '
    }

    fun finish(): String = out.toString()

    companion object {
        /** About how many characters of text are handed to the spill at a time. */
        const val SPILL_CHARS: Int = 64 * 1024

        /**
         * The most characters one line (one block) may have: [MAX_LINE_CHARS]. A line is held whole while it is built, so it is the one thing of a
         * document that costs memory by its length; a longer one is refused ([RichLineTooLong]) before it can take the heap.
         */
        const val MAX_LINE_CHARS: Int = LARGE_RICH_DOCUMENT_BYTES.toInt()
        private val EMPTY_INTS = IntArray(0)
    }
}

/**
 * The characters of the line being built, in pieces of [PIECE_CHARS] that are never copied into a larger one: a line of millions of
 * characters costs what it holds (a `StringBuilder` doubles, and holds the old and the new while it does). Each piece is a `StringBuilder`,
 * so a piece of ASCII or Latin-1 is one byte a character on the platforms that store it so.
 */
internal class LineBuffer(private val maxChars: Int = Int.MAX_VALUE) {
    private val pieces = ArrayList<StringBuilder>()
    var length: Int = 0
        private set

    operator fun get(index: Int): Char {
        if (index < 0 || index >= length) throw IndexOutOfBoundsException("Index $index is outside 0 until $length")
        return pieces[index ushr PIECE_SHIFT][index and PIECE_MASK]
    }

    fun last(): Char = get(length - 1)

    fun append(char: Char) {
        if (length >= maxChars) throw RichLineTooLong(maxChars)
        var piece = pieces.lastOrNull()
        if (piece == null || piece.length == PIECE_CHARS) {
            piece = StringBuilder(if (pieces.isEmpty()) INITIAL_CHARS else PIECE_CHARS).also { pieces += it }
        }
        piece.append(char)
        length++
    }

    fun append(chars: CharSequence) {
        for (char in chars) append(char)
    }

    /** Appends the characters from [from] to [to] (exclusive) to [out]. */
    fun appendTo(out: StringBuilder, from: Int, to: Int) {
        var at = from
        while (at < to) {
            val piece = pieces[at ushr PIECE_SHIFT]
            val inPiece = at and PIECE_MASK
            val end = minOf(piece.length, inPiece + (to - at))
            out.append(piece, inPiece, end)
            at += end - inPiece
        }
    }

    fun clear() {
        // The first piece is kept for the next line; a long line's others are given back.
        while (pieces.size > 1) pieces.removeAt(pieces.lastIndex)
        pieces.firstOrNull()?.setLength(0)
        length = 0
    }

    private companion object {
        const val PIECE_SHIFT = 16
        const val PIECE_CHARS = 1 shl PIECE_SHIFT
        const val PIECE_MASK = PIECE_CHARS - 1
        const val INITIAL_CHARS = 256
    }
}

/** A line of the text grew past [limit] characters, the most a line may have; [length] is what it had when it was refused (the limit and one more). */
internal class RichLineTooLong(val limit: Int) : RuntimeException("A line of text is longer than $limit characters") {
    val length: Long get() = limit.toLong() + 1
}

/** Runs [read] on the document [href], whose long line, if it has one, is the refusal [EpubAcquisitionException.LineTooLong] naming it. */
@Suppress("SwallowedException") // The refusal says what the exception did (the limit and the length) and names the document.
internal inline fun <T> readingLines(href: String, read: () -> T): T = try {
    read()
} catch (long: RichLineTooLong) {
    throw EpubAcquisitionException.LineTooLong(href, long.length, long.limit.toLong())
}

/** A growing list of ints without a box for each (the positions of the insertions of a book can be many). */
internal class IntList {
    private var values = IntArray(INITIAL_CAPACITY)
    var size: Int = 0
        private set

    fun add(value: Int) {
        if (size == values.size) values = values.copyOf(size * 2)
        values[size++] = value
    }

    operator fun get(index: Int): Int {
        if (index !in 0 until size) throw IndexOutOfBoundsException("Index $index is outside 0 until $size")
        return values[index]
    }

    fun last(): Int = values[size - 1]

    fun setLast(value: Int) {
        values[size - 1] = value
    }

    fun clear() {
        size = 0
    }

    private companion object {
        const val INITIAL_CAPACITY = 16
    }
}

/** The spaces of text that fold into one: ASCII space and tab, form feed and the no-break space. */
private const val SPACE_CHARACTERS = " \t\u000C "
