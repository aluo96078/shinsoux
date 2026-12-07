package dev.shinsou.kmp.content.acquisition

/*
 * The emitter as it was before docs/architecture/0012 problem 5 changed how a line is judged (arrays as long as the line), kept as the
 * reference [HtmlTextEmitterEquivalenceTest] holds the new one to: the same text, the same insertions, the same line for any line.
 */

/** What the reference reports of each line it writes. */
internal interface ReferenceLineListener {
    fun lineWritten(start: Int, content: String, indexMap: IntArray, insertedOnly: Boolean)

    fun lineDropped(bufferLength: Int, offset: Int)
}

internal class ReferenceHtmlTextEmitter(
    private val limitChars: Int,
    private val listener: ReferenceLineListener? = null,
) {
    private val out = StringBuilder()
    private val line = StringBuilder()
    private val lineInsertionStarts = ArrayList<Int>()
    private val lineInsertionEnds = ArrayList<Int>()
    private val insertionStarts = IntList()
    private val insertionEnds = IntList()
    private var pendingBlank = false
    private var projectedLength = 0
    private var projectedInLine = 0
    private var lastProjected = ' '
    var exceeded: Boolean = false
        private set

    val length: Int get() = out.length

    val insertions: List<IntRange> get() = (0 until insertionStarts.size).map { insertionStarts[it] until insertionEnds[it] }

    fun text(chars: CharSequence, preformatted: Boolean) {
        for (char in chars) {
            when {
                char == '\n' || char == '\r' -> if (preformatted) flushLine() else collapsedSpace()
                char in SPACE_CHARS -> if (preformatted) appendProjected(' ') else collapsedSpace()
                char < ' ' || char in '\u007F'..'\u009F' -> Unit
                else -> appendProjected(char)
            }
        }
    }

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
            lineInsertionEnds.lastOrNull() == line.length && line.last() != ' ' -> {
                val start = line.length
                line.append(' ')
                noteLineInsertion(start, line.length)
            }
        }
    }

    private fun noteLineInsertion(start: Int, end: Int) {
        if (lineInsertionEnds.isNotEmpty() && lineInsertionEnds.last() == start) {
            lineInsertionEnds[lineInsertionEnds.lastIndex] = end
        } else {
            lineInsertionStarts += start
            lineInsertionEnds += end
        }
    }

    fun breakLine() = flushLine()

    fun blankLine() {
        flushLine()
        pendingBlank = true
    }

    fun endDocument() = flushLine()

    private fun insertedMask(): BooleanArray {
        val inserted = BooleanArray(line.length)
        for (position in lineInsertionStarts.indices) {
            for (index in lineInsertionStarts[position] until lineInsertionEnds[position]) inserted[index] = true
        }
        return inserted
    }

    private class LineBounds(val first: Int, val last: Int, val anyFirst: Int, val anyLast: Int)

    private fun boundsOf(inserted: BooleanArray): LineBounds {
        var first = -1
        var last = -1
        var anyFirst = -1
        var anyLast = -1
        for (index in 0 until line.length) {
            if (line[index] == ' ') continue
            if (anyFirst < 0) anyFirst = index
            anyLast = index
            if (!inserted[index]) {
                if (first < 0) first = index
                last = index
            }
        }
        return LineBounds(first, last, anyFirst, anyLast)
    }

    private fun keepMask(inserted: BooleanArray, bounds: LineBounds, projectedBlank: Boolean): BooleanArray {
        val keep = BooleanArray(line.length)
        for (index in 0 until line.length) {
            keep[index] = when {
                inserted[index] -> bounds.anyFirst >= 0 && index in bounds.anyFirst..bounds.anyLast
                projectedBlank -> false
                index in bounds.first..bounds.last -> true
                line[index] == ' ' && index in bounds.anyFirst..bounds.anyLast -> true.also { inserted[index] = true }
                else -> false
            }
        }
        return keep
    }

    private fun flushLine() {
        val bufferLength = line.length
        val inserted = insertedMask()
        val bounds = boundsOf(inserted)
        val projectedBlank = bounds.first < 0 || (bounds.first..bounds.last).all { inserted[it] || line[it].isWhitespace() }
        val keep = keepMask(inserted, bounds, projectedBlank)
        val kept = keep.count { it }
        val keptProjected = (0 until bufferLength).count { keep[it] && !inserted[it] }
        val indexMap = if (listener != null) buildIndexMap(keep) else IntArray(0)
        val content = StringBuilder(kept)
        for (index in 0 until bufferLength) if (keep[index]) content.append(line[index])
        clearLine()
        if (kept == 0) {
            listener?.lineDropped(bufferLength, length)
        } else {
            writeLine(content, keptProjected, inserted, keep, indexMap)
        }
    }

    private fun writeLine(content: StringBuilder, keptProjected: Int, inserted: BooleanArray, keep: BooleanArray, indexMap: IntArray) {
        val onlyInserted = keptProjected == 0
        if (!onlyInserted && pendingBlank && projectedLength > 0) {
            out.append('\n')
            projectedLength++
        }
        if (!onlyInserted) pendingBlank = false
        val start = length
        out.append(content).append('\n')
        recordInsertions(start, content.length, inserted, keep, onlyInserted)
        if (!onlyInserted) projectedLength += keptProjected + 1
        if (length > limitChars) exceeded = true
        listener?.lineWritten(start, content.toString(), indexMap, onlyInserted)
    }

    private fun recordInsertions(start: Int, contentLength: Int, inserted: BooleanArray, keep: BooleanArray, onlyInserted: Boolean) {
        if (onlyInserted) {
            noteInsertion(start, start + contentLength + 1)
            return
        }
        var position = start
        for (index in inserted.indices) {
            if (!keep[index]) continue
            if (inserted[index]) noteInsertion(position, position + 1)
            position++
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

    private fun buildIndexMap(keep: BooleanArray): IntArray {
        val map = IntArray(keep.size + 1)
        var kept = 0
        for (index in keep.indices) {
            map[index] = kept
            if (keep[index]) kept++
        }
        map[keep.size] = kept
        return map
    }

    private fun clearLine() {
        line.setLength(0)
        lineInsertionStarts.clear()
        lineInsertionEnds.clear()
        projectedInLine = 0
        lastProjected = ' '
    }

    fun finish(): String = out.toString()

    private companion object {
        const val SPACE_CHARS = " \t\u000C "
    }
}
