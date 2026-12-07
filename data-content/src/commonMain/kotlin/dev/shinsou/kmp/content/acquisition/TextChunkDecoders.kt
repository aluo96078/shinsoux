package dev.shinsou.kmp.content.acquisition

/*
 * Incremental decoding of a text file (docs/architecture/0011 section 3.3): the same readings
 * [decodeTextSource] makes of a whole byte array, made a chunk of bytes at a time with a bounded
 * carry, so a file of any size is read through a window. A chunked decoding must give, character
 * for character, what the whole one gives; the tests prove it on every platform.
 */

/** Decodes the bytes of one reading a chunk at a time. */
internal interface TextChunkDecoder {
    /** Why [feed] failed; null while the bytes are valid. */
    val failure: String?

    /**
     * Appends the characters of the next [length] bytes at [offset] of [bytes] to [out] and returns
     * true, or returns false when the bytes are not valid in this reading. The last bytes of a chunk
     * that begin a sequence the next chunk completes are kept for it; [last] says there is no next
     * chunk, so a sequence left unfinished is invalid.
     */
    fun feed(bytes: ByteArray, offset: Int, length: Int, last: Boolean, out: StringBuilder): Boolean
}

/** Strict UTF-8: what [StrictTextDecoder] reads, with at most three bytes carried between chunks. */
internal class Utf8ChunkDecoder(private val cancellationCheckpoint: () -> Unit = {}) : TextChunkDecoder {
    private var carry = ByteArray(0)
    override var failure: String? = null
        private set

    override fun feed(bytes: ByteArray, offset: Int, length: Int, last: Boolean, out: StringBuilder): Boolean {
        if (failure == null) {
            val work = joined(carry, bytes, offset, length)
            val start = if (work === bytes) offset else 0
            val end = start + if (work === bytes) length else work.size
            val cut = if (last) end else completeUtf8End(work, start, end)
            try {
                work.decodeUtf8StrictInto(out, start, cut, cancellationCheckpoint)
                carry = work.copyOfRange(cut, end)
            } catch (invalid: IllegalArgumentException) {
                failure = invalid.message ?: "UTF-8 text is invalid"
            }
        }
        return failure == null
    }

    /** The end of the last complete sequence of `bytes[start, end)`; what follows is an unfinished one. */
    private fun completeUtf8End(bytes: ByteArray, start: Int, end: Int): Int {
        var back = 1
        while (back <= UTF8_MAX_CARRY && end - back >= start) {
            val value = bytes[end - back].toInt() and 0xff
            if (value and 0xc0 != 0x80) {
                val needed = when {
                    value < 0x80 -> 1
                    value in 0xc2..0xdf -> 2
                    value in 0xe0..0xef -> 3
                    value in 0xf0..0xf4 -> 4
                    else -> 1 // An invalid lead byte: the decoder says so.
                }
                return if (back < needed) end - back else end
            }
            back++
        }
        // Only continuation bytes: no sequence they belong to can be finished by the next chunk.
        return end
    }

    private companion object {
        const val UTF8_MAX_CARRY: Int = 3
    }
}

/** Strict UTF-16 of a given byte order, the byte-order mark already skipped: code units, one odd byte carried. */
internal class Utf16ChunkDecoder(
    private val littleEndian: Boolean,
    private val cancellationCheckpoint: () -> Unit = {},
) : TextChunkDecoder {
    private var carry = ByteArray(0)
    override var failure: String? = null
        private set

    override fun feed(bytes: ByteArray, offset: Int, length: Int, last: Boolean, out: StringBuilder): Boolean {
        if (failure == null) {
            val work = joined(carry, bytes, offset, length)
            val start = if (work === bytes) offset else 0
            val end = start + if (work === bytes) length else work.size
            if (last && (end - start) % 2 != 0) {
                failure = "UTF-16 text has an incomplete code unit"
            } else {
                val cut = end - (end - start) % 2
                work.decodeUtf16StrictInto(out, start, cut, littleEndian, cancellationCheckpoint)
                carry = work.copyOfRange(cut, end)
            }
        }
        return failure == null
    }
}

/** [carry] followed by `bytes[offset, offset + length)`; [bytes] itself when nothing is carried (the caller reads its range). */
private fun joined(carry: ByteArray, bytes: ByteArray, offset: Int, length: Int): ByteArray {
    if (carry.isEmpty()) return bytes
    val work = ByteArray(carry.size + length)
    carry.copyInto(work)
    bytes.copyInto(work, carry.size, offset, offset + length)
    return work
}

/**
 * Where a legacy Chinese text may be cut: after a whole character. GB18030 has one-, two- and
 * four-byte characters and Big5 one- and two-byte ones; both are read forward from a character
 * boundary (the start of the file, or an earlier cut), so the lengths are known without looking back.
 * A byte sequence that is not valid in the encoding is left to the decoder to reject.
 */
internal object LegacyBoundaryScanner {
    /**
     * The end of the last complete character of `bytes[start, end)`, which starts at a character
     * boundary: `end` itself when [last] or when the data ends on a boundary, else the start of the
     * unfinished character that needs more bytes.
     */
    fun completeEnd(encoding: SourceTextEncoding, bytes: ByteArray, start: Int, end: Int, last: Boolean): Int {
        var index = start
        while (index < end) {
            val lead = bytes[index].toInt() and 0xff
            val length = characterLength(encoding, lead, bytes, index, end)
            if (length > end - index) return if (last) end else index
            index += length
        }
        return end
    }

    /** How many bytes the character beginning with [lead] at [index] has; more than what is left when [end] cuts it. */
    private fun characterLength(encoding: SourceTextEncoding, lead: Int, bytes: ByteArray, index: Int, end: Int): Int =
        when {
            lead < ASCII_LIMIT -> 1
            encoding == SourceTextEncoding.GB18030 -> when {
                lead == 0x80 || lead == 0xff -> 1 // Not a lead byte: the decoder rejects it.
                index + 1 >= end -> 2
                (bytes[index + 1].toInt() and 0xff) in GB_FOUR_BYTE_SECOND -> GB_FOUR_BYTE_LENGTH
                else -> 2
            }
            else -> 2
        }

    private const val ASCII_LIMIT: Int = 0x80
    private const val GB_FOUR_BYTE_LENGTH: Int = 4
    private val GB_FOUR_BYTE_SECOND: IntRange = 0x30..0x39
}

/**
 * A legacy Chinese reading for a platform that can only decode a whole byte array (iOS): the bytes
 * are cut after whole characters ([LegacyBoundaryScanner]) and each piece is decoded by itself.
 */
internal class ScanningLegacyChunkDecoder(
    private val encoding: SourceTextEncoding,
    private val decodePiece: (ByteArray) -> String? = { piece -> platformDecodeLegacyText(piece, encoding) },
) : TextChunkDecoder {
    private var carry = ByteArray(0)
    override var failure: String? = null
        private set

    override fun feed(bytes: ByteArray, offset: Int, length: Int, last: Boolean, out: StringBuilder): Boolean {
        if (failure == null) {
            val work = joined(carry, bytes, offset, length)
            val start = if (work === bytes) offset else 0
            val end = start + if (work === bytes) length else work.size
            val cut = LegacyBoundaryScanner.completeEnd(encoding, work, start, end, last)
            val decoded = if (cut > start) decodePiece(work.copyOfRange(start, cut)) else ""
            if (decoded == null) {
                failure = "Text is not valid ${encoding.canonicalName}"
            } else {
                out.append(decoded)
                carry = work.copyOfRange(cut, end)
            }
        }
        return failure == null
    }
}

/**
 * The incremental decoder of a legacy Chinese [encoding] the platform has, or null when it lacks the
 * encoding: a `CharsetDecoder` on the JVM, [ScanningLegacyChunkDecoder] on iOS.
 */
internal expect fun createLegacyChunkDecoder(encoding: SourceTextEncoding): TextChunkDecoder?
