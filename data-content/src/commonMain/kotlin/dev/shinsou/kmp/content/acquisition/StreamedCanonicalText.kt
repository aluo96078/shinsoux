package dev.shinsou.kmp.content.acquisition

import dev.shinsou.kmp.content.blob.ImportScratchSession
import dev.shinsou.kmp.crypto.Sha256
import okio.Path
import okio.buffer

/*
 * A stored text read back as a stream (docs/architecture/0011 stage S5b, the TXT part): the canonical UTF-8 bodies of the units of a
 * book, in reading order, decoded a chunk at a time into a scratch file of UTF-16LE (the form of [PagedText]), and hashed as
 * they go, so a book too large to hold as a string can be cut again without ever being one.
 */

/** A text built from stored units: [text] reads it through a window; [sha256Hex] is what `Sha256.hex(text.encodeToByteArray())` is of the whole. */
public class StreamedCanonicalText internal constructor(
    public val text: PagedText,
    public val charCount: Int,
    /** The size of the canonical text in UTF-8. */
    public val utf8Bytes: Long,
    /** SHA-256 of the canonical UTF-8 bytes: the digest [dev.shinsou.kmp.crypto.Sha256.hex] gives of the text as a whole. */
    public val sha256Hex: String,
) : AutoCloseable {
    override fun close() {
        text.close()
    }
}

/**
 * Appends canonical UTF-8 bodies (one call per unit) to a scratch file and gives the text they make ([finish]). Each body must be
 * strict UTF-8 on its own: a sequence cut at the end of a unit is invalid, as it is when a unit is read whole. Memory use does not
 * depend on the size of the bodies. One owner at a time. The file is the [scratch] session's: it is deleted when that closes.
 */
public class StreamedCanonicalTextWriter(
    private val scratch: ImportScratchSession,
    private val cancellationCheckpoint: () -> Unit = {},
) {
    private val path: Path = scratch.newFile()
    private val sink = scratch.fileSystem.sink(path).buffer()
    private val hash = Sha256.Incremental()
    private var chars = 0L
    private var bytes = 0L
    private var finished = false

    /**
     * Decodes the body [readChunk] hands out (a chunk at a time, null at the end) onto the text and returns how many characters it
     * made. Throws [IllegalArgumentException] for a body that is not valid UTF-8, and when the text would have more characters than
     * a string can.
     */
    public fun append(readChunk: (maxBytes: Int) -> ByteArray?): Int {
        check(!finished) { "The text is finished" }
        val decoder = Utf8ChunkDecoder(cancellationCheckpoint)
        val decoded = StringBuilder()
        var unitChars = 0L
        var encoded = ByteArray(0)
        fun write() {
            if (decoded.isEmpty()) return
            if (encoded.size < decoded.length * 2) encoded = ByteArray(decoded.length * 2)
            for (index in 0 until decoded.length) {
                val code = decoded[index].code
                encoded[index * 2] = code.toByte()
                encoded[index * 2 + 1] = (code shr 8).toByte()
            }
            sink.write(encoded, 0, decoded.length * 2)
            unitChars += decoded.length
            require(chars + unitChars <= Int.MAX_VALUE) {
                "The text has more than ${Int.MAX_VALUE} characters, more than a text can have"
            }
            decoded.setLength(0)
        }
        var chunk = readChunk(CHUNK_BYTES)
        while (chunk != null) {
            cancellationCheckpoint()
            if (chunk.isNotEmpty()) {
                hash.update(chunk)
                bytes += chunk.size
                require(decoder.feed(chunk, 0, chunk.size, last = false, out = decoded)) {
                    decoder.failure ?: "The stored text is not valid UTF-8"
                }
                write()
            }
            chunk = readChunk(CHUNK_BYTES)
        }
        require(decoder.feed(ByteArray(0), 0, 0, last = true, out = decoded)) {
            decoder.failure ?: "The stored text is not valid UTF-8"
        }
        write()
        chars += unitChars
        return unitChars.toInt()
    }

    /** Ends the text: closes the file and opens it for reading. */
    public fun finish(): StreamedCanonicalText {
        check(!finished) { "The text is finished" }
        finished = true
        sink.close()
        val digest = hash.finish().joinToString("") { byte -> byte.toUByte().toString(HEX_RADIX).padStart(2, '0') }
        return StreamedCanonicalText(PagedText.open(scratch.fileSystem, path, chars.toInt()), chars.toInt(), bytes, digest)
    }

    /** Gives up an unfinished text; the file is the session's to delete. */
    public fun abort() {
        if (finished) return
        finished = true
        runCatching { sink.close() }
    }

    private companion object {
        const val CHUNK_BYTES: Int = 256 * 1024
        const val HEX_RADIX: Int = 16
    }
}
