package dev.shinsou.kmp.plugin.server

/**
 * Whether a text is JSON as RFC 8259 defines it, all of it. The parser the store reads with is
 * lenient in places (a bare word is taken for a value, a control character inside a string is
 * kept), so a stored record is first checked here: one that is no JSON is broken, one that is
 * JSON may be a newer version's (ADR-0014 §8).
 *
 * The check reads the whole text at any depth, without recursion, so it never runs out of stack.
 * JSON nested deeper than [MAX_DEPTH] is still JSON (RFC 8259 §9 lets a parser limit depth, not
 * the text): it is [Verdict.TOO_DEEP], which no record this version writes comes near, so the store
 * never hands it to a parser that recurses.
 */
internal object StrictJson {
    const val MAX_DEPTH: Int = 64

    enum class Verdict { NOT_JSON, JSON, TOO_DEEP }

    fun check(text: String): Verdict = try {
        val deepest = Reader(text).document()
        if (deepest > MAX_DEPTH) Verdict.TOO_DEEP else Verdict.JSON
    } catch (_: Invalid) {
        Verdict.NOT_JSON
    }

    /** Thrown where the text stops being JSON; never leaves [check]. */
    private class Invalid : RuntimeException()

    private class Reader(private val text: String) {
        private var at = 0
        /** What closes each container open at [at], innermost last. */
        private val open = ArrayList<Char>()
        private var deepest = 0

        private val atEnd: Boolean get() = at == text.length

        /** Reads the one value the text holds; returns how deep its containers nest. */
        fun document(): Int {
            var more = true
            while (more) {
                more = startValue() || endValues()
            }
            skipSpace()
            ensure(atEnd)
            return deepest
        }

        /**
         * Reads a value that holds no other, or opens a container: true when that container's
         * first element comes next.
         */
        private fun startValue(): Boolean {
            skipSpace()
            ensure(!atEnd)
            val close = when (text[at]) {
                '{' -> '}'
                '[' -> ']'
                else -> null
            }
            if (close == null) {
                scalar()
            } else {
                at++
                open.add(close)
                deepest = maxOf(deepest, open.size)
                skipSpace()
            }
            val empty = close != null && peek(close)
            if (empty) {
                at++
                open.removeAt(open.lastIndex)
            }
            val first = close != null && !empty
            if (first && close == '}') key()
            return first
        }

        /**
         * After a value: closes the containers it ends. True when a comma puts another element
         * next; false once no container is open, so the document's value has ended.
         */
        private fun endValues(): Boolean {
            var next: Boolean? = null
            while (next == null) {
                skipSpace()
                if (open.isEmpty()) {
                    next = false
                } else {
                    ensure(!atEnd)
                    val char = text[at++]
                    val close = open.last()
                    if (char == ',') {
                        if (close == '}') key()
                        next = true
                    } else {
                        ensure(char == close)
                        open.removeAt(open.lastIndex)
                    }
                }
            }
            return next
        }

        /** A member's name and the colon after it; its value comes next. */
        private fun key() {
            skipSpace()
            string()
            skipSpace()
            ensure(peek(':'))
            at++
        }

        private fun scalar() {
            when (text[at]) {
                '"' -> string()
                't' -> word("true")
                'f' -> word("false")
                'n' -> word("null")
                else -> number()
            }
        }

        private fun string() {
            ensure(peek('"'))
            at++
            var closed = false
            while (!closed) {
                ensure(!atEnd)
                val char = text[at++]
                ensure(char >= ' ')
                when (char) {
                    '"' -> closed = true
                    '\\' -> escape()
                }
            }
        }

        private fun escape() {
            ensure(!atEnd)
            when (text[at++]) {
                '"', '\\', '/', 'b', 'f', 'n', 'r', 't' -> Unit
                'u' -> repeat(HEX_DIGITS) { ensure(!atEnd && text[at++].isHexDigit()) }
                else -> ensure(false)
            }
        }

        private fun word(word: String) {
            ensure(text.startsWith(word, at))
            at += word.length
        }

        /** `-?(0|[1-9][0-9]*)(\.[0-9]+)?([eE][+-]?[0-9]+)?` */
        private fun number() {
            if (peek('-')) at++
            if (peek('0')) {
                at++
            } else {
                ensure(!atEnd && text[at] in '1'..'9')
                digits()
            }
            if (peek('.')) {
                at++
                digits()
            }
            if (peek('e') || peek('E')) {
                at++
                if (peek('+') || peek('-')) at++
                digits()
            }
        }

        /** One digit or more. */
        private fun digits() {
            val start = at
            while (!atEnd && text[at] in '0'..'9') at++
            ensure(at > start)
        }

        private fun peek(char: Char): Boolean = !atEnd && text[at] == char

        private fun skipSpace() {
            while (!atEnd && text[at] in SPACE) at++
        }

        private fun Char.isHexDigit(): Boolean = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'
    }

    private const val HEX_DIGITS = 4
    private const val SPACE = " \t\n\r"

    private fun ensure(condition: Boolean) {
        if (!condition) throw Invalid()
    }
}
