package dev.shinsou.kmp.content.acquisition

import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.Charset
import java.nio.charset.CharsetDecoder
import java.nio.charset.CoderResult
import java.nio.charset.CodingErrorAction
import java.nio.charset.IllegalCharsetNameException
import java.nio.charset.UnsupportedCharsetException

internal actual fun createLegacyChunkDecoder(encoding: SourceTextEncoding): TextChunkDecoder? {
    val charset = try {
        Charset.forName(encoding.canonicalName)
    } catch (_: UnsupportedCharsetException) {
        null
    } catch (_: IllegalCharsetNameException) {
        null
    }
    return charset?.let { JvmLegacyChunkDecoder(encoding, it.newDecoder()) }
}

/** A strict `CharsetDecoder` that keeps the bytes of a sequence a chunk ends in the middle of for the next chunk. */
private class JvmLegacyChunkDecoder(
    private val encoding: SourceTextEncoding,
    private val decoder: CharsetDecoder,
) : TextChunkDecoder {
    private var carry = ByteArray(0)
    private val chars = CharBuffer.allocate(OUTPUT_CHARS)
    override var failure: String? = null
        private set

    init {
        decoder.onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
    }

    override fun feed(bytes: ByteArray, offset: Int, length: Int, last: Boolean, out: StringBuilder): Boolean {
        if (failure == null) {
            val input = if (carry.isEmpty()) {
                ByteBuffer.wrap(bytes, offset, length)
            } else {
                ByteBuffer.allocate(carry.size + length).also { joined ->
                    joined.put(carry)
                    joined.put(bytes, offset, length)
                    joined.flip()
                }
            }
            val error = decodeAll(input, last, out)
            if (error == null) {
                carry = ByteArray(input.remaining()).also { input.get(it) }
            } else {
                failure = "Text is not valid ${encoding.canonicalName} ($error)"
            }
        }
        return failure == null
    }

    /** Decodes everything of [input] that is a whole character (all of it when [last]); the first error, or null. */
    private fun decodeAll(input: ByteBuffer, last: Boolean, out: StringBuilder): CoderResult? {
        var error: CoderResult? = null
        var more = true
        while (more) {
            val result = decoder.decode(input, chars, last)
            drain(out)
            more = result.isOverflow
            if (result.isError) error = result
        }
        if (error == null && last) {
            val flushed = decoder.flush(chars)
            drain(out)
            if (!flushed.isUnderflow) error = flushed
        }
        return error
    }

    private fun drain(out: StringBuilder) {
        chars.flip()
        out.append(chars)
        chars.clear()
    }

    private companion object {
        const val OUTPUT_CHARS: Int = 32 * 1024
    }
}
