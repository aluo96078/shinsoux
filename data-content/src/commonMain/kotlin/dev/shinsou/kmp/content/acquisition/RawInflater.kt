package dev.shinsou.kmp.content.acquisition

/**
 * An incremental raw DEFLATE (RFC 1951, no zlib or gzip wrapper) decompressor: the inflater of ZIP entries
 * (docs/architecture/0011 section 3.5). The caller feeds compressed bytes in slices ([setInput]) and takes the
 * expanded bytes in slices ([inflate]), so neither the compressed nor the expanded body is ever held whole.
 *
 * A stream that is malformed, that needs a dictionary, or whose caller stopped feeding it makes [inflate] throw
 * [IllegalArgumentException] (never an out-of-memory or an endless loop): the JVM actual is
 * `java.util.zip.Inflater(nowrap = true)`, the iOS one drives a `z_stream` call by call.
 */
internal expect class RawInflater() {
    /** Whether the final block was read and its end reached: nothing more is produced. */
    val isFinished: Boolean

    /** Whether the bytes given so far are used up, so [setInput] has to be called before [inflate] can go on. */
    val needsInput: Boolean

    /** The bytes of the last [setInput] that were not used yet (non-zero after [isFinished] means trailing bytes). */
    val remainingInput: Int

    /** Gives the next compressed bytes; the previous ones have to be used up ([needsInput]). The array is not kept. */
    fun setInput(bytes: ByteArray, offset: Int, length: Int)

    /** Writes up to [length] expanded bytes; the count (0 when more input is needed, or at the end of the stream). */
    fun inflate(output: ByteArray, offset: Int, length: Int): Int

    /** Releases the native state; calling it again does nothing. */
    fun close()
}
