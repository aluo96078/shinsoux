package dev.shinsou.kmp.local

import dev.shinsou.kmp.contract.ImportedDocumentSource
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.CRC32
import java.util.zip.Deflater

/*
 * docs/architecture/0012 stage T0: a spec-driven EPUB that exists only as a function of the byte offset, for the extreme
 * scenarios (huge navigations, one enormous document, ZIP64, DEFLATE entries, entries at the limits of the archive reader).
 * Nothing is written to disk by the source; the content is invented text and invented (header-only) pictures, never a real book.
 */

internal enum class ExtremeMethod(val code: Int) { STORED(0), DEFLATE(8) }

/** How a DEFLATE entry is made: really compressed (made once at start for its size, again on every read) or as stored blocks of a DEFLATE stream (an incompressible body, no CPU). */
internal enum class ExtremeDeflate { COMPRESSED, STORED_BLOCKS }

internal enum class ExtremeZip {
    /** Classic when the archive is small, ZIP64 end records past 65,534 entries, ZIP64 everywhere past 4 GiB. */
    AUTO,
    CLASSIC,

    /** Classic entry records with the ZIP64 end record and locator (what a many-entries archive needs). */
    ZIP64_END,

    /** ZIP64 extra fields in every entry and the ZIP64 end records. */
    ZIP64_FULL,
}

internal enum class ExtremeDocKind {
    /** Paragraphs of prose of one size. */
    PROSE,

    /** A heading with an id (`s000007`) before each paragraph: the target of fragments. */
    SECTIONED,

    /** One paragraph of prose with no tag in it. */
    LONG_PARAGRAPH,

    /** Blocks of a few dozen characters, each with one or two spans (the most blocks and spans a size takes). */
    DENSE,

    /** One paragraph of ASCII text with no tag in it: a line of one byte a character, the longest line a size takes. */
    LONG_ASCII_PARAGRAPH,
}

private fun ExtremeDocKind.isLongParagraph(): Boolean = this == ExtremeDocKind.LONG_PARAGRAPH || this == ExtremeDocKind.LONG_ASCII_PARAGRAPH

internal enum class ExtremeLabelStyle {
    PLAIN,

    /** Emoji, right-to-left text and marks, zero-width characters. */
    HOSTILE,

    EMOJI,
    RTL,
    BIDI_OVERRIDE,
    ZERO_WIDTH,

    /** A C1 control character (U+0085) in the label. */
    CONTROL,

    /** The label as a pretty-printed navigation has it: line breaks, tabs and indentation inside the link. */
    WHITESPACE,

    /** Only a line break and indentation before and after the title. */
    WHITESPACE_EDGE,

    /** One line break between the words of the title. */
    NEWLINE_INNER,

    /** One tab between the words of the title. */
    TAB_INNER,
}

/** The shape of the table of contents; every entry is a leaf or a node of a tree, in document order. */
internal sealed class ExtremeToc {
    data class Flat(val entries: Int) : ExtremeToc()

    /** [branching] children per node on each level; the leaves are the product. */
    data class Levels(val branching: List<Int>) : ExtremeToc()

    /** One entry on each of [depth] levels, each inside the one before. */
    data class Chain(val depth: Int) : ExtremeToc()
}

internal data class ExtremeEpubSpec(
    val seed: Int = 1,
    val spineDocuments: Int = 4,
    val documentBytes: Long = 8_000,
    /** When set, the number of records (paragraphs, blocks) of each document, instead of [documentBytes]. */
    val documentRecords: Long? = null,
    val documentKind: ExtremeDocKind = ExtremeDocKind.PROSE,
    val documentMethod: ExtremeMethod = ExtremeMethod.STORED,
    /** The package, navigation and NCX (the container is always stored beside `mimetype`). */
    val metadataMethod: ExtremeMethod = ExtremeMethod.STORED,
    /** Null: a flat table with an entry for each spine document. */
    val toc: ExtremeToc? = null,
    val nav: Boolean = true,
    val ncx: Boolean = false,
    /** Every entry of the table points into the first document, at the id of a section ([ExtremeDocKind.SECTIONED]). */
    val tocFragmentsInFirstDocument: Boolean = false,
    val tocLabelBytes: Int = 0,
    val tocLabelStyle: ExtremeLabelStyle = ExtremeLabelStyle.PLAIN,
    val tocBrokenEvery: Int = 0,
    val tocDuplicateEvery: Int = 0,
    val pageListItems: Int = 0,
    val images: Int = 0,
    val imageBytes: Int = 0,
    val imageMethod: ExtremeMethod = ExtremeMethod.STORED,
    val imageDeflate: ExtremeDeflate = ExtremeDeflate.STORED_BLOCKS,
    /** Further small entries (not in the book) to bring the archive to an entry count. */
    val extraEntries: Int = 0,
    val extraNamePadding: Int = 0,
    /** When above the natural size of the central directory, the directory is padded to exactly this many bytes (comments of the last entries). */
    val centralDirectoryBytes: Long = 0,
    /** For each ratio, a DEFLATE entry whose declared expanded size over compressed size is about that ratio. */
    val ratioProbes: List<Double> = emptyList(),
    val zip: ExtremeZip = ExtremeZip.AUTO,
    val vertical: Boolean = false,
)

/** The source of a spec: an archive of [byteSize] bytes, read at any offset. */
internal class ExtremeEpubSource(private val spec: ExtremeEpubSpec) : ImportedDocumentSource {
    // ---- bodies ----

    private abstract class Body(val size: Long) {
        abstract fun fill(offset: Long, output: ByteArray, outputOffset: Int, count: Int)
        open fun release() = Unit
    }

    private class BytesBody(val bytes: ByteArray) : Body(bytes.size.toLong()) {
        override fun fill(offset: Long, output: ByteArray, outputOffset: Int, count: Int) {
            bytes.copyInto(output, outputOffset, offset.toInt(), offset.toInt() + count)
        }
    }

    /**
     * A package part made once and read back from a temporary file: a navigation of 50,000 entries (6.5 MiB) is not made again in memory
     * each time the archive is read through, which is the generator's memory and not the import's (docs/architecture/0011 section 6.2).
     */
    private class FileBody(private val file: File) : Body(file.length()) {
        private var handle: java.io.RandomAccessFile? = null

        override fun fill(offset: Long, output: ByteArray, outputOffset: Int, count: Int) {
            val open = handle ?: java.io.RandomAccessFile(file, "r").also { handle = it }
            open.seek(offset)
            open.readFully(output, outputOffset, count)
        }

        override fun release() {
            handle?.close()
            handle = null
        }
    }

    /** [prefix], [records] records of [recordBytes] bytes each, [suffix]. */
    private class RecordBody(
        val prefix: ByteArray,
        val recordBytes: Int,
        val records: Long,
        val suffix: ByteArray,
        val record: (Long) -> ByteArray,
    ) : Body(prefix.size + records * recordBytes + suffix.size) {
        private var cachedIndex = -1L
        private var cached = ByteArray(0)

        override fun fill(offset: Long, output: ByteArray, outputOffset: Int, count: Int) {
            var copied = 0
            val recordsEnd = prefix.size + records * recordBytes
            while (copied < count) {
                val position = offset + copied
                val taken: Int
                if (position < prefix.size) {
                    taken = minOf(count - copied, (prefix.size - position).toInt())
                    prefix.copyInto(output, outputOffset + copied, position.toInt(), position.toInt() + taken)
                } else if (position < recordsEnd) {
                    val index = (position - prefix.size) / recordBytes
                    if (index != cachedIndex) {
                        cached = record(index)
                        cachedIndex = index
                    }
                    val within = (position - prefix.size - index * recordBytes).toInt()
                    taken = minOf(count - copied, recordBytes - within)
                    cached.copyInto(output, outputOffset + copied, within, within + taken)
                } else {
                    val within = (position - recordsEnd).toInt()
                    taken = minOf(count - copied, suffix.size - within)
                    suffix.copyInto(output, outputOffset + copied, within, within + taken)
                }
                copied += taken
            }
        }
    }

    /** Counter-mode pseudo-random bytes: the byte at an offset is a function of the seed and the offset alone. */
    private class RandomBody(size: Long, private val seed: Long) : Body(size) {
        override fun fill(offset: Long, output: ByteArray, outputOffset: Int, count: Int) {
            var position = offset
            var written = 0
            while (written < count) {
                val block = position ushr 3
                val value = mix(seed * 0x2545F4914F6CDD1DL + block)
                var lane = (position and 7).toInt()
                while (lane < 8 && written < count) {
                    output[outputOffset + written++] = (value ushr (8 * lane++)).toByte()
                    position++
                }
            }
        }
    }

    /** [randomBytes] of random data, then [zeroBytes] of zeros. */
    private class MixedBody(val randomBytes: Long, zeroBytes: Long, seed: Long) : Body(randomBytes + zeroBytes) {
        private val random = RandomBody(randomBytes, seed)
        override fun fill(offset: Long, output: ByteArray, outputOffset: Int, count: Int) {
            val fromRandom = if (offset >= randomBytes) 0 else minOf(count.toLong(), randomBytes - offset).toInt()
            if (fromRandom > 0) random.fill(offset, output, outputOffset, fromRandom)
            output.fill(0, outputOffset + fromRandom, outputOffset + count)
        }
    }

    /** A PNG of a declared size whose only data is an ancillary chunk of random filler: the header is real, the pixels are not there. */
    private class PngBody(width: Int, height: Int, totalBytes: Int, seed: Long) : Body(totalBytes.toLong().coerceAtLeast(MIN_PNG)) {
        private val head: ByteArray
        private val tail: ByteArray
        private val filler: RandomBody

        init {
            val header = ByteArray(13)
            putInt(header, 0, width)
            putInt(header, 4, height)
            header[8] = 8
            header[9] = 2
            val fillerLength = size - 8 - 25 - 12 - 12
            filler = RandomBody(fillerLength, seed)
            val signature = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
            val chunkHead = ByteArray(8)
            putInt(chunkHead, 0, fillerLength.toInt())
            "prVt".encodeToByteArray().copyInto(chunkHead, 4)
            head = signature + chunk("IHDR", header) + chunkHead
            val crc = CRC32().apply { update("prVt".encodeToByteArray()) }
            val buffer = ByteArray(1 shl 16)
            var done = 0L
            while (done < fillerLength) {
                val count = minOf(buffer.size.toLong(), fillerLength - done).toInt()
                filler.fill(done, buffer, 0, count)
                crc.update(buffer, 0, count)
                done += count
            }
            val chunkCrc = ByteArray(4).also { putInt(it, 0, crc.value.toInt()) }
            tail = chunkCrc + chunk("IEND", ByteArray(0))
        }

        override fun fill(offset: Long, output: ByteArray, outputOffset: Int, count: Int) {
            var copied = 0
            val fillerEnd = head.size + filler.size
            while (copied < count) {
                val position = offset + copied
                val taken: Int
                if (position < head.size) {
                    taken = minOf(count - copied, (head.size - position).toInt())
                    head.copyInto(output, outputOffset + copied, position.toInt(), position.toInt() + taken)
                } else if (position < fillerEnd) {
                    taken = minOf(count - copied, (fillerEnd - position).toInt())
                    filler.fill(position - head.size, output, outputOffset + copied, taken)
                } else {
                    val within = (position - fillerEnd).toInt()
                    taken = minOf(count - copied, tail.size - within)
                    tail.copyInto(output, outputOffset + copied, within, within + taken)
                }
                copied += taken
            }
        }

        private companion object {
            const val MIN_PNG = 8L + 25 + 12 + 12 + 12

            fun chunk(type: String, data: ByteArray): ByteArray {
                val body = type.encodeToByteArray() + data
                val length = ByteArray(4).also { putInt(it, 0, data.size) }
                val crc = ByteArray(4).also { putInt(it, 0, CRC32().apply { update(body) }.value.toInt()) }
                return length + body + crc
            }

            fun putInt(into: ByteArray, at: Int, value: Int) {
                into[at] = (value shr 24).toByte()
                into[at + 1] = (value shr 16).toByte()
                into[at + 2] = (value shr 8).toByte()
                into[at + 3] = value.toByte()
            }
        }
    }

    /** [raw] as a DEFLATE stream of stored blocks of 65,535 bytes: no compression, a stream every inflater takes, any offset readable. */
    private class StoredBlocksBody(private val raw: Body) : Body(raw.size + BLOCK_HEADER * blocksOf(raw.size)) {
        override fun fill(offset: Long, output: ByteArray, outputOffset: Int, count: Int) {
            var copied = 0
            val blocks = blocksOf(raw.size)
            while (copied < count) {
                val position = offset + copied
                val block = position / (BLOCK_BYTES + BLOCK_HEADER)
                val within = (position - block * (BLOCK_BYTES + BLOCK_HEADER)).toInt()
                val length = minOf(BLOCK_BYTES.toLong(), raw.size - block * BLOCK_BYTES).toInt().coerceAtLeast(0)
                val taken: Int
                if (within < BLOCK_HEADER) {
                    val header = byteArrayOf(
                        if (block == blocks - 1) 1 else 0,
                        length.toByte(), (length ushr 8).toByte(), length.inv().toByte(), (length.inv() ushr 8).toByte(),
                    )
                    taken = minOf(count - copied, BLOCK_HEADER - within)
                    header.copyInto(output, outputOffset + copied, within, within + taken)
                } else {
                    taken = minOf(count - copied, BLOCK_HEADER + length - within)
                    raw.fill(block * BLOCK_BYTES + (within - BLOCK_HEADER), output, outputOffset + copied, taken)
                }
                copied += taken
            }
        }

        private companion object {
            const val BLOCK_BYTES = 65_535
            const val BLOCK_HEADER = 5
            fun blocksOf(size: Long): Long = maxOf(1L, (size + BLOCK_BYTES - 1) / BLOCK_BYTES)
        }
    }

    /** Compresses [raw] with [Deflater] as the bytes are asked for, from its start, in the same slices every time (so the stream is always the same). */
    private class DeflateCursor(private val raw: Body, private val level: Int) {
        private val deflater = Deflater(level, true)
        private val input = ByteArray(RAW_SLICE)
        val buffer = ByteArray(RAW_SLICE)
        var bufferStart = 0L
        var bufferLength = 0
        var onRaw: ((ByteArray, Int) -> Unit)? = null
        private var rawPosition = 0L
        private var finishing = false
        private var done = false

        fun reset() {
            deflater.reset()
            rawPosition = 0
            finishing = false
            done = false
            bufferStart = 0
            bufferLength = 0
        }

        /** The next slice of compressed bytes into [buffer]; false at the end of the stream. */
        fun advance(): Boolean {
            bufferStart += bufferLength
            bufferLength = 0
            if (done) return false
            while (bufferLength == 0) {
                if (deflater.finished()) {
                    done = true
                    return false
                }
                if (deflater.needsInput() && !finishing) {
                    if (rawPosition < raw.size) {
                        val count = minOf(input.size.toLong(), raw.size - rawPosition).toInt()
                        raw.fill(rawPosition, input, 0, count)
                        onRaw?.invoke(input, count)
                        deflater.setInput(input, 0, count)
                        rawPosition += count
                    } else {
                        deflater.finish()
                        finishing = true
                    }
                }
                bufferLength = deflater.deflate(buffer, 0, buffer.size)
            }
            return true
        }

        fun close() = deflater.end()

        companion object {
            const val RAW_SLICE = 64 * 1024
        }
    }

    private class DeflatedBody(private val raw: Body, private val level: Int, size: Long) : Body(size) {
        private var cursor: DeflateCursor? = null

        override fun fill(offset: Long, output: ByteArray, outputOffset: Int, count: Int) {
            val current = cursor ?: DeflateCursor(raw, level).also { cursor = it }
            var copied = 0
            while (copied < count) {
                val position = offset + copied
                if (position < current.bufferStart) current.reset()
                if (position >= current.bufferStart + current.bufferLength) {
                    check(current.advance()) { "A read past the end of a compressed entry" }
                    continue
                }
                val within = (position - current.bufferStart).toInt()
                val taken = minOf(count - copied, current.bufferLength - within)
                current.buffer.copyInto(output, outputOffset + copied, within, within + taken)
                copied += taken
            }
        }

        override fun release() {
            cursor?.close()
            cursor = null
        }
    }

    // ---- the entries ----

    private enum class Fixed { MIMETYPE, CONTAINER, OPF, NAV, NCX }

    private val fixed: List<Fixed> = buildList {
        add(Fixed.MIMETYPE)
        add(Fixed.CONTAINER)
        add(Fixed.OPF)
        if (spec.nav) add(Fixed.NAV)
        if (spec.ncx) add(Fixed.NCX)
    }
    private val docDigits = maxOf(5, spec.spineDocuments.toString().length)
    private val imageDigits = maxOf(5, spec.images.toString().length)
    private val docsStart = fixed.size
    private val imagesStart = docsStart + spec.spineDocuments
    private val extrasStart = imagesStart + spec.images
    private val probesStart = extrasStart + spec.extraEntries

    /** How many entries the archive has. */
    val entryCount: Int = probesStart + spec.ratioProbes.size

    private val probeBodies: List<Body>

    /** The package parts larger than [FIXED_PART_IN_MEMORY_BYTES], written once to a temporary file ([FileBody]). */
    private val fixedFiles = HashMap<Int, File>()
    private val rawSize = LongArray(entryCount)
    private val storedSize = LongArray(entryCount)
    private val crc = LongArray(entryCount)
    private val headerOffset = LongArray(entryCount)
    private val centralOffset = LongArray(entryCount)
    private val zip: ExtremeZip
    private val centralStart: Long
    private val commentBytes = HashMap<Int, Int>()
    private val tail: ByteArray
    override val byteSize: Long

    /** The expanded size of the package document, the navigation document and the NCX (0 when the book has none). */
    val packageBytes: Long get() = rawSize[2]
    val navBytes: Long get() = fixed.indexOf(Fixed.NAV).let { if (it < 0) 0 else rawSize[it] }
    val ncxBytes: Long get() = fixed.indexOf(Fixed.NCX).let { if (it < 0) 0 else rawSize[it] }

    /** The number of entries of the table of contents (what the navigation holds). */
    val tocEntryCount: Int

    /** The records of the first document (the sections a fragment of [ExtremeEpubSpec.tocFragmentsInFirstDocument] points to). */
    val firstDocumentRecords: Long get() = recordsOfDocument()

    private var cachedIndex = -1
    private var cachedBody: Body? = null

    init {
        require(spec.spineDocuments >= 1 && spec.images >= 0 && spec.extraEntries >= 0)
        require(spec.images == 0 || spec.imageBytes >= PNG_MIN)
        require(spec.nav || spec.ncx) { "A book needs a navigation document or an NCX" }
        var entries = 0
        forEachTocEntry { _, _, _, _ -> entries++ }
        tocEntryCount = entries
        probeBodies = spec.ratioProbes.map { target -> probeFor(target) }
        // Size and CRC-32 of every entry: one pass over its content, one entry at a time.
        for (index in 0 until entryCount) {
            val raw = rawBodyOf(index)
            rawSize[index] = raw.size
            val (stored, checksum) = measure(index, raw)
            storedSize[index] = stored
            crc[index] = checksum
        }
        zip = when (spec.zip) {
            ExtremeZip.AUTO -> when {
                storedSize.sum() + entryCount * 120L > ZIP64_THRESHOLD -> ExtremeZip.ZIP64_FULL
                entryCount > 65_534 -> ExtremeZip.ZIP64_END
                else -> ExtremeZip.CLASSIC
            }
            else -> spec.zip
        }
        require(zip != ExtremeZip.CLASSIC || entryCount < 0xFFFF) { "A classic archive holds fewer than 65,535 entries" }
        var position = 0L
        for (index in 0 until entryCount) {
            headerOffset[index] = position
            position += localHeaderSize(index) + storedSize[index]
        }
        require(zip == ExtremeZip.ZIP64_FULL || position < ZIP64_THRESHOLD) { "An archive of 4 GiB needs ZIP64 records in its entries" }
        centralStart = position
        var natural = 0L
        for (index in 0 until entryCount) natural += centralRecordSize(index, 0)
        if (spec.centralDirectoryBytes > natural) {
            var remaining = spec.centralDirectoryBytes - natural
            var index = entryCount - 1
            while (remaining > 0) {
                require(index >= 0) { "The central directory cannot be padded to ${spec.centralDirectoryBytes} bytes" }
                val take = minOf(remaining, MAX_COMMENT.toLong()).toInt()
                commentBytes[index--] = take
                remaining -= take
            }
        }
        var relative = 0L
        for (index in 0 until entryCount) {
            centralOffset[index] = relative
            relative += centralRecordSize(index, commentBytes[index] ?: 0)
        }
        tail = endRecords(entryCount, relative, centralStart)
        byteSize = centralStart + relative + tail.size
    }

    /** The bytes of the archive from [offset]; the last entry made is kept for the next read. */
    @Synchronized
    override fun read(offset: Long, byteCount: Int): ByteArray {
        require(offset in 0..byteSize && byteCount >= 0 && byteCount.toLong() <= byteSize - offset) { "Extreme EPUB read is out of bounds" }
        val output = ByteArray(byteCount)
        var copied = 0
        val endStart = byteSize - tail.size
        while (copied < byteCount) {
            val position = offset + copied
            copied += when {
                position < centralStart -> readEntry(position, output, copied, byteCount - copied)
                position < endStart -> readCentral(position - centralStart, output, copied, byteCount - copied)
                else -> {
                    val within = (position - endStart).toInt()
                    val taken = minOf(byteCount - copied, tail.size - within)
                    tail.copyInto(output, copied, within, within + taken)
                    taken
                }
            }
        }
        return output
    }

    @Synchronized
    override fun close() = releaseCache()

    /** Writes the archive to [file] (for the device tests and for tools that want a real file). */
    fun writeTo(file: File) {
        file.outputStream().buffered(1 shl 20).use { out ->
            var offset = 0L
            while (offset < byteSize) {
                val count = minOf(1L shl 20, byteSize - offset).toInt()
                out.write(read(offset, count))
                offset += count
            }
        }
    }

    private fun readEntry(position: Long, output: ByteArray, outputOffset: Int, wanted: Int): Int {
        var low = 0
        var high = entryCount - 1
        while (low < high) {
            val middle = (low + high + 1) ushr 1
            if (headerOffset[middle] <= position) low = middle else high = middle - 1
        }
        val index = low
        val header = localHeader(index)
        val within = position - headerOffset[index]
        if (within < header.size) {
            val taken = minOf(wanted, (header.size - within).toInt())
            header.copyInto(output, outputOffset, within.toInt(), within.toInt() + taken)
            return taken
        }
        val bodyOffset = within - header.size
        val body = bodyOf(index)
        val taken = minOf(wanted.toLong(), body.size - bodyOffset).toInt()
        body.fill(bodyOffset, output, outputOffset, taken)
        return taken
    }

    private fun readCentral(relative: Long, output: ByteArray, outputOffset: Int, wanted: Int): Int {
        var low = 0
        var high = entryCount - 1
        while (low < high) {
            val middle = (low + high + 1) ushr 1
            if (centralOffset[middle] <= relative) low = middle else high = middle - 1
        }
        val record = centralRecord(low)
        val within = (relative - centralOffset[low]).toInt()
        val taken = minOf(wanted, record.size - within)
        record.copyInto(output, outputOffset, within, within + taken)
        return taken
    }

    private fun releaseCache() {
        cachedBody?.release()
        cachedBody = null
        cachedIndex = -1
    }

    /** The body of an entry as stored in the archive (the last one made is kept, with its compressor). */
    private fun bodyOf(index: Int): Body {
        if (index == cachedIndex) return checkNotNull(cachedBody)
        val raw = rawBodyOf(index)
        val stored: Body = when {
            methodOf(index) == ExtremeMethod.STORED -> raw
            deflateOf(index) == ExtremeDeflate.STORED_BLOCKS -> StoredBlocksBody(raw)
            else -> DeflatedBody(raw, levelOf(raw), storedSize[index])
        }
        cachedBody?.release()
        cachedBody = stored
        cachedIndex = index
        return stored
    }

    private fun measure(index: Int, body: Body): Pair<Long, Long> {
        val checksum = CRC32()
        val buffer = ByteArray(1 shl 16)
        fun rawCrc(raw: Body) {
            var done = 0L
            while (done < raw.size) {
                val count = minOf(buffer.size.toLong(), raw.size - done).toInt()
                raw.fill(done, buffer, 0, count)
                checksum.update(buffer, 0, count)
                done += count
            }
        }
        val method = methodOf(index)
        if (method == ExtremeMethod.STORED) {
            rawCrc(body)
            return body.size to checksum.value
        }
        if (deflateOf(index) == ExtremeDeflate.STORED_BLOCKS) {
            rawCrc(body)
            return StoredBlocksBody(body).size to checksum.value
        }
        val cursor = DeflateCursor(body, levelOf(body))
        try {
            cursor.onRaw = { bytes, count -> checksum.update(bytes, 0, count) }
            var compressed = 0L
            while (cursor.advance()) compressed += cursor.bufferLength
            return compressed to checksum.value
        } finally {
            cursor.close()
        }
    }

    private fun levelOf(raw: Body): Int = if (raw.size > LARGE_BODY && raw !is MixedBody) Deflater.BEST_SPEED else Deflater.DEFAULT_COMPRESSION

    private fun methodOf(index: Int): ExtremeMethod = when {
        index < docsStart -> if (fixed[index] == Fixed.MIMETYPE || fixed[index] == Fixed.CONTAINER) ExtremeMethod.STORED else spec.metadataMethod
        index < imagesStart -> spec.documentMethod
        index < extrasStart -> spec.imageMethod
        index < probesStart -> ExtremeMethod.STORED
        else -> ExtremeMethod.DEFLATE
    }

    private fun deflateOf(index: Int): ExtremeDeflate = when {
        index in imagesStart until extrasStart -> spec.imageDeflate
        else -> ExtremeDeflate.COMPRESSED
    }

    private fun fixedBodyOf(index: Int): Body {
        fixedFiles[index]?.let { return FileBody(it) }
        val bytes = fixedBytes(fixed[index])
        if (bytes.size <= FIXED_PART_IN_MEMORY_BYTES) return BytesBody(bytes)
        val file = File.createTempFile("extreme-epub-part", ".bin").apply { deleteOnExit() }
        file.writeBytes(bytes)
        fixedFiles[index] = file
        return BytesBody(bytes)
    }

    private fun rawBodyOf(index: Int): Body = when {
        index < docsStart -> fixedBodyOf(index)
        index < imagesStart -> documentBody(index - docsStart)
        index < extrasStart -> PngBody(1200, 1800, spec.imageBytes, spec.seed * 7919L + (index - imagesStart))
        index < probesStart -> BytesBody("extra-${index - extrasStart}".encodeToByteArray())
        else -> probeBodies[index - probesStart]
    }

    private fun nameOf(index: Int): String = when {
        index < docsStart -> when (fixed[index]) {
            Fixed.MIMETYPE -> "mimetype"
            Fixed.CONTAINER -> "META-INF/container.xml"
            Fixed.OPF -> "OEBPS/content.opf"
            Fixed.NAV -> "OEBPS/nav.xhtml"
            Fixed.NCX -> "OEBPS/toc.ncx"
        }
        index < imagesStart -> "OEBPS/" + docHref(index - docsStart)
        index < extrasStart -> "OEBPS/" + imageHref(index - imagesStart)
        index < probesStart -> "OEBPS/Misc/x${(index - extrasStart).toString().padStart(6, '0')}${"p".repeat(spec.extraNamePadding)}.txt"
        else -> "OEBPS/Data/probe_${index - probesStart}.dat"
    }

    private fun docHref(index: Int) = "Text/ch${index.toString().padStart(docDigits, '0')}.xhtml"
    private fun imageHref(index: Int) = "Images/img_${index.toString().padStart(imageDigits, '0')}.png"

    // ---- the content ----

    /**
     * The bytes being written of a package part of a size known once the source is made: written into an array of that size and given as
     * it is (a navigation of 50,000 entries is not grown and copied, which held three times its size while the product was measured).
     */
    private class PresizedOutput(size: Long) : ByteArrayOutputStream(size.coerceIn(32, Int.MAX_VALUE.toLong()).toInt()) {
        fun bytes(): ByteArray = if (count == buf.size) buf else toByteArray()
    }

    private fun outputFor(kind: Fixed): PresizedOutput =
        PresizedOutput(fixed.indexOf(kind).let { index -> if (index < 0 || rawSize.size <= index || rawSize[index] <= 0) 1L shl 16 else rawSize[index] })

    private fun fixedBytes(kind: Fixed): ByteArray = when (kind) {
        Fixed.MIMETYPE -> "application/epub+zip".encodeToByteArray()
        Fixed.CONTAINER -> CONTAINER.encodeToByteArray()
        Fixed.OPF -> opf()
        Fixed.NAV -> navDocument()
        Fixed.NCX -> ncxDocument()
    }

    private fun opf(): ByteArray {
        val out = outputFor(Fixed.OPF)
        fun put(text: String) = out.write(text.encodeToByteArray())
        put("""<package xmlns="http://www.idpf.org/2007/opf" unique-identifier="id" version="${if (spec.nav) "3.0" else "2.0"}">""")
        put("""<metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:identifier id="id">urn:uuid:extreme-${spec.seed}</dc:identifier>""")
        put("<dc:title>Extreme Stress Book</dc:title><dc:language>${if (spec.vertical) "ja" else "zh"}</dc:language></metadata><manifest>")
        if (spec.nav) put("""<item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>""")
        if (spec.ncx) put("""<item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>""")
        for (index in 0 until spec.spineDocuments) put("""<item id="d$index" href="${docHref(index)}" media-type="application/xhtml+xml"/>""")
        for (index in 0 until spec.images) put("""<item id="i$index" href="${imageHref(index)}" media-type="image/png"/>""")
        for (index in spec.ratioProbes.indices) put("""<item id="p$index" href="Data/probe_$index.dat" media-type="application/octet-stream"/>""")
        put("</manifest><spine")
        if (spec.ncx) put(""" toc="ncx"""")
        if (spec.vertical) put(""" page-progression-direction="rtl"""")
        put(">")
        for (index in 0 until spec.spineDocuments) put("""<itemref idref="d$index"/>""")
        put("</spine></package>")
        return out.bytes()
    }

    private class TocItem(val depth: Int, val ordinal: Int, val href: String)

    /** The entries of the table of contents, in order, with their depth, ordinal and target. */
    private fun forEachTocEntry(block: (depth: Int, ordinal: Int, document: Int, fragment: Int) -> Unit) {
        var ordinal = 0
        fun emit(depth: Int, document: Int) {
            block(depth, ordinal, document, ordinal)
            ordinal++
        }
        when (val toc = spec.toc ?: ExtremeToc.Flat(spec.spineDocuments)) {
            is ExtremeToc.Flat -> repeat(toc.entries) { emit(0, it % spec.spineDocuments) }
            is ExtremeToc.Chain -> repeat(toc.depth) { emit(it, it % spec.spineDocuments) }
            is ExtremeToc.Levels -> {
                var leaf = 0
                fun walk(level: Int) {
                    emit(level, leaf % spec.spineDocuments)
                    if (level == toc.branching.size - 1) {
                        leaf++
                        return
                    }
                    repeat(toc.branching[level + 1]) { walk(level + 1) }
                }
                repeat(toc.branching.first()) { walk(0) }
            }
        }
    }

    /** The entries of the table of contents as a sequence: a navigation of 50,000 entries is written as they are made, not from a list of them. */
    private fun tocItems(): Sequence<TocItem> = generateTocItems()

    private fun generateTocItems(): Sequence<TocItem> = sequence {
        val sections = recordsOfDocument()
        var previous = ""
        var ordinal = 0
        val toc = spec.toc ?: ExtremeToc.Flat(spec.spineDocuments)
        // The same order, depths and targets as [forEachTocEntry] gives, made one at a time.
        suspend fun SequenceScope<TocItem>.emit(depth: Int, document: Int) {
            var href = when {
                spec.tocFragmentsInFirstDocument -> docHref(0) + "#s" + (ordinal.toLong() * sections / maxOf(1, tocEntryCount)).toString().padStart(6, '0')
                ordinal >= spec.spineDocuments && toc is ExtremeToc.Flat -> docHref(document) + "#p$ordinal"
                else -> docHref(document)
            }
            if (spec.tocBrokenEvery > 0 && ordinal % spec.tocBrokenEvery == spec.tocBrokenEvery - 1) href = "Text/missing$ordinal.xhtml"
            if (spec.tocDuplicateEvery > 0 && ordinal > 0 && ordinal % spec.tocDuplicateEvery == 0) href = previous
            previous = href
            yield(TocItem(depth, ordinal, href))
            ordinal++
        }
        when (toc) {
            is ExtremeToc.Flat -> for (index in 0 until toc.entries) emit(0, index % spec.spineDocuments)
            is ExtremeToc.Chain -> for (index in 0 until toc.depth) emit(index, index % spec.spineDocuments)
            is ExtremeToc.Levels -> {
                var leaf = 0
                suspend fun SequenceScope<TocItem>.walk(level: Int) {
                    emit(level, leaf % spec.spineDocuments)
                    if (level == toc.branching.size - 1) {
                        leaf++
                        return
                    }
                    repeat(toc.branching[level + 1]) { walk(level + 1) }
                }
                repeat(toc.branching.first()) { walk(0) }
            }
        }
    }

    private fun label(ordinal: Int): String {
        val text = StringBuilder(
            when (spec.tocLabelStyle) {
                ExtremeLabelStyle.WHITESPACE -> "\n      第${ordinal + 1}章\t \n      標題${ordinal + 1}\n    "
                ExtremeLabelStyle.WHITESPACE_EDGE -> "\n      第${ordinal + 1}章 標題${ordinal + 1}\n    "
                ExtremeLabelStyle.NEWLINE_INNER -> "第${ordinal + 1}章\n標題${ordinal + 1}"
                ExtremeLabelStyle.TAB_INNER -> "第${ordinal + 1}章\t標題${ordinal + 1}"
                else -> "第${ordinal + 1}章 標題${ordinal + 1}"
            },
        )
        when (spec.tocLabelStyle) {
            ExtremeLabelStyle.HOSTILE -> text.append(" \uD83D\uDE00 \u202E\u05D0\u05D1\u05D2 \u200B\u200F")
            ExtremeLabelStyle.EMOJI -> text.append(" \uD83D\uDE00")
            ExtremeLabelStyle.RTL -> text.append(" \u05D0\u05D1\u05D2")
            ExtremeLabelStyle.BIDI_OVERRIDE -> text.append(" \u202E\u200F")
            ExtremeLabelStyle.ZERO_WIDTH -> text.append(" \u200B")
            ExtremeLabelStyle.CONTROL -> text.append(" \u0085")
            else -> Unit
        }
        if (spec.tocLabelBytes > 0) {
            val missing = spec.tocLabelBytes - text.toString().encodeToByteArray().size
            for (position in 0 until (missing + 2) / 3) text.append((0x4E00 + ((ordinal + position) * 17 + spec.seed) % 3000).toChar())
        }
        return text.toString()
    }

    private fun navDocument(): ByteArray {
        val out = outputFor(Fixed.NAV)
        fun put(text: String) = out.write(text.encodeToByteArray())
        put("""<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><body><nav epub:type="toc"><ol>""")
        var open = 0
        var first = true
        for (item in tocItems()) {
            when {
                first -> first = false
                item.depth > open -> put("<ol>")
                else -> {
                    repeat(open - item.depth) { put("</li></ol>") }
                    put("</li>")
                }
            }
            open = item.depth
            put("""<li><a href="${item.href}">${label(item.ordinal)}</a>""")
        }
        repeat(open) { put("</li></ol>") }
        put("</li></ol></nav>")
        if (spec.pageListItems > 0) {
            put("""<nav epub:type="page-list"><ol>""")
            for (page in 0 until spec.pageListItems) put("""<li><a href="${docHref(page % spec.spineDocuments)}#pg$page">${page + 1}</a></li>""")
            put("</ol></nav>")
        }
        put("""<nav epub:type="landmarks"><ol><li><a epub:type="bodymatter" href="${docHref(0)}">Start</a></li></ol></nav></body></html>""")
        return out.bytes()
    }

    private fun ncxDocument(): ByteArray {
        val out = ByteArrayOutputStream(1 shl 16)
        fun put(text: String) = out.write(text.encodeToByteArray())
        put("""<ncx xmlns="http://www.daisy.org/z3986/2005/ncx/" version="2005-1"><head><meta name="dtb:uid" content="urn:uuid:extreme-${spec.seed}"/></head>""")
        put("<docTitle><text>Extreme Stress Book</text></docTitle><navMap>")
        var open = 0
        var first = true
        for (item in tocItems()) {
            when {
                first -> first = false
                item.depth > open -> Unit
                else -> repeat(open - item.depth + 1) { put("</navPoint>") }
            }
            open = item.depth
            put("""<navPoint id="n${item.ordinal}" playOrder="${item.ordinal + 1}"><navLabel><text>${label(item.ordinal)}</text></navLabel><content src="${item.href}"/>""")
        }
        repeat(open + 1) { put("</navPoint>") }
        put("</navMap></ncx>")
        return out.toByteArray()
    }

    private fun recordBytesOf(): Int = when (spec.documentKind) {
        ExtremeDocKind.PROSE -> 3 + PROSE_GLYPHS * 3 + 4
        ExtremeDocKind.SECTIONED -> SECTION_HEADING.length + 3 + 100 * 3 + 4
        ExtremeDocKind.LONG_PARAGRAPH -> 4096
        ExtremeDocKind.LONG_ASCII_PARAGRAPH -> 4096
        ExtremeDocKind.DENSE -> DENSE_RECORD_BYTES
    }

    private fun documentPrefix(index: Int): ByteArray = buildString {
        append("""<html xmlns="http://www.w3.org/1999/xhtml"><head><title>第${index + 1}章</title>""")
        if (spec.vertical) append("<style>html{writing-mode:vertical-rl}</style>")
        append("</head><body><h2>第${index + 1}章 標題${index + 1}</h2>")
        if (index < spec.images) append("""<p><img src="../${imageHref(index)}" alt="p"/></p>""")
        if (spec.documentKind.isLongParagraph()) append("<p>")
    }.encodeToByteArray()

    private fun documentSuffix(): ByteArray =
        (if (spec.documentKind.isLongParagraph()) "</p></body></html>" else "</body></html>").encodeToByteArray()

    private fun recordsOfDocument(): Long = spec.documentRecords
        ?: maxOf(1L, (spec.documentBytes - documentPrefix(0).size - documentSuffix().size) / recordBytesOf())

    private fun documentBody(index: Int): Body {
        val recordBytes = recordBytesOf()
        val salt = spec.seed.toLong() * 1_000_003L + index
        return RecordBody(documentPrefix(index), recordBytes, recordsOfDocument(), documentSuffix()) { record ->
            makeRecord(salt, record, recordBytes)
        }
    }

    private fun makeRecord(salt: Long, record: Long, recordBytes: Int): ByteArray {
        val out = ByteArray(recordBytes)
        var at = 0
        fun ascii(text: String) {
            for (character in text) out[at++] = character.code.toByte()
        }
        fun glyphs(count: Int, offset: Long) {
            for (position in 0 until count) {
                val glyph = GLYPH_BYTES[((salt * 31 + offset * 17 + position * 7L + position / 13).mod(GLYPH_COUNT.toLong())).toInt()]
                glyph.copyInto(out, at)
                at += 3
            }
        }
        when (spec.documentKind) {
            ExtremeDocKind.PROSE -> {
                ascii("<p>")
                glyphs(PROSE_GLYPHS, record * 131)
                ascii("</p>")
            }
            ExtremeDocKind.SECTIONED -> {
                ascii("""<h2 id="s${record.toString().padStart(6, '0')}">""")
                glyphs(1, record)
                ascii("</h2><p>")
                glyphs(100, record * 131)
                ascii("</p>")
            }
            ExtremeDocKind.LONG_PARAGRAPH -> {
                glyphs(1365, record * 1365)
                out[at++] = ' '.code.toByte()
            }
            ExtremeDocKind.LONG_ASCII_PARAGRAPH -> {
                // Words of 7 letters and a space, 512 of them in a record: the letters go with the position so the text is not one repeated run.
                for (word in 0 until 512) {
                    for (letter in 0 until 7) out[at++] = ('a'.code + ((record * 31 + word * 7L + letter + salt).mod(26L)).toInt()).toByte()
                    out[at++] = ' '.code.toByte()
                }
            }
            ExtremeDocKind.DENSE -> {
                ascii("<p>")
                glyphs(12, record * 31)
                ascii("""<span class="a">""")
                glyphs(6, record * 37)
                ascii("</span>")
                if (record % 5 < 3) {
                    ascii("""<span class="b">""")
                    glyphs(4, record * 41)
                    ascii("</span>")
                } else {
                    ascii("abcdefghijklmnopqrstuvwxyzabcdefghi")
                }
                ascii("abcdefghijklmn")
                ascii("</p>")
            }
        }
        check(at == recordBytes) { "A record of ${spec.documentKind} is $at bytes, not $recordBytes" }
        return out
    }

    /** A DEFLATE body with a declared expanded size over compressed size of about [target] (below 400), made from random bytes then zeros. */
    private fun probeFor(target: Double): Body {
        require(target in 2.0..400.0)
        val random = PROBE_RANDOM
        var low = 0L
        var high = (target * random / (1 - target / 1100) * 2).toLong()
        repeat(28) {
            val zeros = (low + high) / 2
            val ratio = (random + zeros).toDouble() / deflatedSizeOf(MixedBody(random, zeros, spec.seed.toLong())).toDouble()
            if (ratio < target) low = zeros else high = zeros
        }
        return MixedBody(random, (low + high) / 2, spec.seed.toLong())
    }

    private fun deflatedSizeOf(raw: Body): Long {
        val cursor = DeflateCursor(raw, Deflater.DEFAULT_COMPRESSION)
        try {
            var size = 0L
            while (cursor.advance()) size += cursor.bufferLength
            return size
        } finally {
            cursor.close()
        }
    }

    // ---- the zip structure ----

    private val full: Boolean get() = zip == ExtremeZip.ZIP64_FULL

    private fun localHeaderSize(index: Int): Int = 30 + nameOf(index).encodeToByteArray().size + if (full) 20 else 0

    private fun centralRecordSize(index: Int, comment: Int): Int = 46 + nameOf(index).encodeToByteArray().size + (if (full) 28 else 0) + comment

    private fun localHeader(index: Int): ByteArray {
        val name = nameOf(index).encodeToByteArray()
        val method = methodOf(index).code
        return le {
            int(0x04034b50); short(if (full) 45 else 20); short(FLAG_UTF8); short(method); short(0); short(DOS_DATE)
            int(crc[index])
            if (full) {
                int(0xFFFFFFFFL); int(0xFFFFFFFFL); short(name.size); short(20)
                bytes(name)
                short(1); short(16); long(rawSize[index]); long(storedSize[index])
            } else {
                int(storedSize[index]); int(rawSize[index]); short(name.size); short(0)
                bytes(name)
            }
        }
    }

    private fun centralRecord(index: Int): ByteArray {
        val name = nameOf(index).encodeToByteArray()
        val method = methodOf(index).code
        val comment = commentBytes[index] ?: 0
        return le {
            int(0x02014b50); short(if (full) 45 else 20); short(if (full) 45 else 20); short(FLAG_UTF8); short(method)
            short(0); short(DOS_DATE); int(crc[index])
            if (full) {
                int(0xFFFFFFFFL); int(0xFFFFFFFFL); short(name.size); short(28); short(comment); short(0); short(0); int(0); int(0xFFFFFFFFL)
                bytes(name)
                short(1); short(24); long(rawSize[index]); long(storedSize[index]); long(headerOffset[index])
            } else {
                int(storedSize[index]); int(rawSize[index]); short(name.size); short(0); short(comment); short(0); short(0); int(0)
                int(headerOffset[index]); bytes(name)
            }
            if (comment > 0) bytes(ByteArray(comment) { ' '.code.toByte() })
        }
    }

    private fun endRecords(count: Int, centralSize: Long, centralStart: Long): ByteArray = le {
        if (zip == ExtremeZip.CLASSIC) {
            int(0x06054b50); short(0); short(0); short(count); short(count); int(centralSize); int(centralStart); short(0)
        } else {
            val record = centralStart + centralSize
            int(0x06064b50); long(44); short(45); short(45); int(0); int(0); long(count.toLong()); long(count.toLong()); long(centralSize); long(centralStart)
            int(0x07064b50); int(0); long(record); int(1)
            int(0x06054b50); short(0); short(0); short(0xFFFF); short(0xFFFF); int(0xFFFFFFFFL); int(0xFFFFFFFFL); short(0)
        }
    }

    private class LittleEndian {
        val out = ByteArrayOutputStream()
        fun short(value: Int) { out.write(value and 0xFF); out.write((value ushr 8) and 0xFF) }
        fun int(value: Int) { short(value and 0xFFFF); short((value ushr 16) and 0xFFFF) }
        fun int(value: Long) = int(value.toInt())
        fun long(value: Long) { int(value and 0xFFFFFFFFL); int((value ushr 32) and 0xFFFFFFFFL) }
        fun bytes(value: ByteArray) = out.write(value)
    }

    private fun le(build: LittleEndian.() -> Unit): ByteArray = LittleEndian().apply(build).out.toByteArray()

    internal companion object {
        const val FLAG_UTF8 = 0x0800
        const val DOS_DATE = 0x21
        const val PNG_MIN = 70
        const val GLYPH_COUNT = 200
        const val PROSE_GLYPHS = 140
        const val DENSE_RECORD_BYTES = 133
        const val PROBE_RANDOM = 65_536L
        const val MAX_COMMENT = 65_535
        const val LARGE_BODY = 16L * 1024 * 1024
        const val ZIP64_THRESHOLD = 0xFFFE_0000L
        const val SECTION_HEADING = """<h2 id="s000000"></h2><p>"""
        const val CONTAINER = """<container xmlns="urn:oasis:names:tc:opendocument:xmlns:container" version="1.0"><rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles></container>"""
        val GLYPH_BYTES: List<ByteArray> = (0 until GLYPH_COUNT).map { (0x4E00 + it * 17).toChar().toString().encodeToByteArray() }

        fun mix(input: Long): Long {
            var z = input + -0x61c8864680b583ebL
            z = (z xor (z ushr 30)) * -0x40a7b892e31b1a47L
            z = (z xor (z ushr 27)) * -0x6b2fb644ecceee15L
            return z xor (z ushr 31)
        }
    }
}

/** A package part larger than this is kept in a temporary file once it is made ([ExtremeEpubSource]). */
private const val FIXED_PART_IN_MEMORY_BYTES: Int = 1 shl 20
