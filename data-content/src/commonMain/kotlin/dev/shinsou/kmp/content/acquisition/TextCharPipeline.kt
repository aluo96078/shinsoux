package dev.shinsou.kmp.content.acquisition

/** Receives the characters of a reading once they are valid and have their line endings normalized. */
internal fun interface NormalizedCharConsumer {
    fun accept(chars: CharArray, count: Int)
}

/**
 * What the decoded characters of one reading pass through, a chunk at a time: the checks of
 * [LegacyChineseTextDecoder] (no NUL, no lone surrogate), the line endings normalized as
 * `normalizeLineEndings` does (a CR or CRLF becomes LF, also when the CR ends one chunk and the LF
 * begins the next), and the sizes of what comes out: its characters and its canonical UTF-8 bytes.
 * The first failure stops the reading ([valid] false, [failure] says why).
 */
internal class ReadingCharPipeline(private val consumer: NormalizedCharConsumer? = null) {
    var valid: Boolean = true
        private set
    var failure: String? = null
        private set

    /** Characters passed on, line endings normalized. */
    var charCount: Long = 0
        private set

    /** The UTF-8 bytes of those characters ([String.encodeToByteArray] of the normalized text). */
    var utf8Bytes: Long = 0
        private set

    private var highSurrogatePending = false
    private var skipLineFeed = false
    private var output = CharArray(0)

    /** Passes on the characters of [decoded], which the caller clears afterwards. */
    fun accept(decoded: StringBuilder) {
        if (!valid) return
        val length = decoded.length
        if (output.size < length) output = CharArray(maxOf(length, output.size * 2))
        var count = 0
        var bytes = 0L
        for (index in 0 until length) {
            val char = decoded[index]
            val problem = problemWith(char)
            if (problem != null) {
                fail(problem)
                return
            }
            if (skipLineFeed) {
                skipLineFeed = false
                if (char == '\n') continue
            }
            val emitted = if (char == '\r') '\n'.also { skipLineFeed = true } else char
            output[count++] = emitted
            bytes += utf8SizeOf(emitted)
        }
        charCount += count
        utf8Bytes += bytes
        if (count > 0) consumer?.accept(output, count)
    }

    /** Why [char] cannot follow what came before (a NUL, a lone surrogate), or null; tracks an open surrogate pair. */
    private fun problemWith(char: Char): String? {
        val problem = when {
            char == NUL -> "Text contains a NUL character"
            char.isHighSurrogate() -> MALFORMED_UTF16.takeIf { highSurrogatePending }
            char.isLowSurrogate() -> MALFORMED_UTF16.takeUnless { highSurrogatePending }
            else -> MALFORMED_UTF16.takeIf { highSurrogatePending }
        }
        highSurrogatePending = problem == null && char.isHighSurrogate()
        return problem
    }

    /** The reading has no more characters; a surrogate pair left open is a failure. */
    fun finish() {
        if (valid && highSurrogatePending) fail(MALFORMED_UTF16)
    }

    private fun fail(reason: String) {
        valid = false
        failure = reason
    }

    private companion object {
        const val NUL: Char = '\u0000'
        const val MALFORMED_UTF16: String = "Text contains malformed UTF-16"
    }
}

/** The UTF-8 bytes of a UTF-16 code unit of well-formed text: a surrogate pair is 4 bytes, counted on its high half. */
internal fun utf8SizeOf(char: Char): Int = when {
    char.code <= 0x7f -> 1
    char.code <= 0x7ff -> 2
    char.isHighSurrogate() -> 4
    char.isLowSurrogate() -> 0
    else -> 3
}

/** Encodes well-formed UTF-16 pieces to UTF-8, a surrogate pair split between two pieces included. */
internal class Utf8PieceEncoder {
    private var highSurrogate: Char? = null
    private var bytes = ByteArray(0)

    /** The UTF-8 of `chars[0, count)`, in a buffer valid until the next call: the buffer and how many bytes of it. */
    fun encode(chars: CharArray, count: Int): Pair<ByteArray, Int> {
        val needed = count * MAX_UTF8_BYTES_PER_CHAR + MAX_UTF8_BYTES_PER_CHAR
        if (bytes.size < needed) bytes = ByteArray(needed)
        var size = 0
        for (index in 0 until count) {
            val char = chars[index]
            val high = highSurrogate
            if (high != null) {
                highSurrogate = null
                val codePoint = 0x10000 + ((high.code - 0xd800) shl 10) + (char.code - 0xdc00)
                bytes[size++] = (0xf0 or (codePoint shr 18)).toByte()
                bytes[size++] = (0x80 or ((codePoint shr 12) and 0x3f)).toByte()
                bytes[size++] = (0x80 or ((codePoint shr 6) and 0x3f)).toByte()
                bytes[size++] = (0x80 or (codePoint and 0x3f)).toByte()
                continue
            }
            val code = char.code
            when {
                code <= 0x7f -> bytes[size++] = code.toByte()
                code <= 0x7ff -> {
                    bytes[size++] = (0xc0 or (code shr 6)).toByte()
                    bytes[size++] = (0x80 or (code and 0x3f)).toByte()
                }
                char.isHighSurrogate() -> highSurrogate = char
                else -> {
                    bytes[size++] = (0xe0 or (code shr 12)).toByte()
                    bytes[size++] = (0x80 or ((code shr 6) and 0x3f)).toByte()
                    bytes[size++] = (0x80 or (code and 0x3f)).toByte()
                }
            }
        }
        return bytes to size
    }

    private companion object {
        const val MAX_UTF8_BYTES_PER_CHAR: Int = 4
    }
}
