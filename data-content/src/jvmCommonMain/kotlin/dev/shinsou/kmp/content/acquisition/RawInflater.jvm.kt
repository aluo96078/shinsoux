package dev.shinsou.kmp.content.acquisition

import java.util.zip.DataFormatException
import java.util.zip.Inflater

internal actual class RawInflater actual constructor() {
    @Suppress("UnusedPrivateProperty") // Used by the members below; detekt does not follow the use through an actual class.
    private val inflater = Inflater(true)

    actual val isFinished: Boolean get() = inflater.finished()

    actual val needsInput: Boolean get() = inflater.needsInput()

    actual val remainingInput: Int get() = inflater.remaining

    actual fun setInput(bytes: ByteArray, offset: Int, length: Int) {
        require(offset >= 0 && length >= 0 && length <= bytes.size - offset) { "EPUB DEFLATE input range is invalid" }
        require(inflater.needsInput() || inflater.finished()) { "The EPUB DEFLATE input given before is not used up" }
        inflater.setInput(bytes, offset, length)
    }

    actual fun inflate(output: ByteArray, offset: Int, length: Int): Int {
        require(offset >= 0 && length > 0 && length <= output.size - offset) { "EPUB DEFLATE output range is invalid" }
        val count = inflateOrFail(output, offset, length)
        require(count > 0 || !inflater.needsDictionary()) { "EPUB DEFLATE stream needs a dictionary" }
        return count
    }

    private fun inflateOrFail(output: ByteArray, offset: Int, length: Int): Int = try {
        inflater.inflate(output, offset, length)
    } catch (error: DataFormatException) {
        throw IllegalArgumentException("EPUB DEFLATE stream is malformed", error)
    }

    /** `Inflater.end` may be called again: the native state is released once. */
    actual fun close() {
        inflater.end()
    }
}
