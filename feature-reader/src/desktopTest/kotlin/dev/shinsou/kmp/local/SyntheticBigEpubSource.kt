package dev.shinsou.kmp.local

import dev.shinsou.kmp.contract.ImportedDocumentSource
import java.io.ByteArrayOutputStream
import java.util.zip.CRC32
import java.util.zip.Deflater

/**
 * A valid EPUB of gigabytes that exists only as a function of the offset (docs/architecture/0011 stage S6), for the memory and time
 * of the archive layer: the bytes are made when they are read, so it costs the test nothing but the import's own memory and the
 * time to hash it. The archive holds
 *
 *  - [storedEntries] big STORED entries of [storedEntryBytes] bytes of counter-mode pseudo-random data (a picture or a video does not compress),
 *  - [deflatedEntries] big DEFLATE entries whose body is [deflatedEntryBytes] bytes of prose, made by repeating one 1 MiB block that was
 *    compressed once with a full flush: a repetition of a self-contained run of DEFLATE blocks is a valid stream, so the entries inflate
 *    for real (the JDK inflater is what the import uses) without the test ever compressing gigabytes,
 *  - [textDocuments] spine documents of about 100 KB, truly DEFLATE-compressed, with a navigation entry for each,
 *  - the container, the package document and the navigation document.
 *
 * With [zip64] every entry and the end record use their ZIP64 forms (sizes and offsets in the extra fields, the ZIP64 end record and its
 * locator); the archive is one by structure even below 4 GiB, and a [byteSize] beyond 4 GiB needs it.
 */
internal class SyntheticBigEpubSource(
    private val storedEntries: Int,
    private val storedEntryBytes: Long,
    private val deflatedEntries: Int,
    private val deflatedEntryBytes: Long,
    private val textDocuments: Int = 24,
    private val zip64: Boolean = true,
    private val seed: Long = 1,
) : ImportedDocumentSource {
    private abstract class Body(val size: Long) {
        abstract fun fill(offset: Long, output: ByteArray, outputOffset: Int, count: Int)
    }

    private class BytesBody(val bytes: ByteArray) : Body(bytes.size.toLong()) {
        override fun fill(offset: Long, output: ByteArray, outputOffset: Int, count: Int) {
            bytes.copyInto(output, outputOffset, offset.toInt(), offset.toInt() + count)
        }
    }

    /** Counter-mode pseudo-random bytes: the byte at an offset is a function of the seed and the offset. */
    private class RandomBody(size: Long, private val seed: Long) : Body(size) {
        override fun fill(offset: Long, output: ByteArray, outputOffset: Int, count: Int) {
            var position = offset
            var written = 0
            var block = Long.MIN_VALUE
            var value = 0L
            while (written < count) {
                val index = position ushr 3
                if (index != block) {
                    block = index
                    value = mix(seed * 0x2545F4914F6CDD1DL + index)
                }
                output[outputOffset + written] = (value ushr (8 * (position and 7).toInt())).toByte()
                position++
                written++
            }
        }
    }

    /** [repeats] copies of [run] (self-contained, non-final DEFLATE blocks), then the [tail] that ends the stream. */
    private class RepeatedBody(val run: ByteArray, val repeats: Long, val tail: ByteArray) : Body(run.size * repeats + tail.size) {
        override fun fill(offset: Long, output: ByteArray, outputOffset: Int, count: Int) {
            val repeated = run.size * repeats
            for (index in 0 until count) {
                val position = offset + index
                output[outputOffset + index] = if (position < repeated) run[(position % run.size).toInt()] else tail[(position - repeated).toInt()]
            }
        }
    }

    private class Entry(val name: String, val method: Int, val expandedSize: Long, val crc: Long, val body: Body) {
        val nameBytes: ByteArray = name.encodeToByteArray()
    }

    private class Segment(val start: Long, val end: Long, val bytes: ByteArray?, val body: Body?)

    private val segments: List<Segment>
    override val byteSize: Long

    /** How many entries the archive has, to be checked against what the import found. */
    val entryCount: Int

    /** How many of them are big (STORED or DEFLATE), each named by one chapter's document. */
    val bigEntryCount: Int get() = storedEntries + deflatedEntries

    init {
        require(storedEntries >= 0 && deflatedEntries >= 0 && textDocuments >= 1)
        require(zip64 || storedEntries * storedEntryBytes + deflatedEntries * deflatedEntryBytes < 0xFFFF_0000L)
        val entries = ArrayList<Entry>()
        fun fixed(name: String, text: String, method: Int = 0) {
            val bytes = text.encodeToByteArray()
            val crc = CRC32().also { it.update(bytes) }.value
            entries += if (method == 0) Entry(name, 0, bytes.size.toLong(), crc, BytesBody(bytes)) else compressed(name, bytes, crc)
        }
        fixed("mimetype", "application/epub+zip")
        fixed("META-INF/container.xml", CONTAINER)
        fixed("OEBPS/content.opf", opf())
        fixed("OEBPS/nav.xhtml", nav())
        for (index in 0 until textDocuments) {
            val bytes = document(index)
            entries += compressed(docPath(index), bytes, CRC32().also { it.update(bytes) }.value)
        }
        for (index in 0 until storedEntries) {
            val body = RandomBody(storedEntryBytes, seed * 1_000 + index)
            entries += Entry(storedPath(index), 0, body.size, crcOf(body), body)
        }
        if (deflatedEntries > 0) {
            val block = block()
            val run = compressRun(block)
            require(deflatedEntryBytes % block.size == 0L) { "A deflated entry is a whole number of ${block.size}-byte blocks" }
            val repeats = deflatedEntryBytes / block.size
            val crc = CRC32().also { checksum -> repeat(repeats.toInt()) { checksum.update(block) } }.value
            for (index in 0 until deflatedEntries) {
                entries += Entry(deflatedPath(index), 8, deflatedEntryBytes, crc, RepeatedBody(run, repeats, FINAL_EMPTY_BLOCK))
            }
        }
        entryCount = entries.size
        val parts = ArrayList<Segment>()
        var position = 0L
        val offsets = LongArray(entries.size)
        entries.forEachIndexed { index, entry ->
            offsets[index] = position
            val header = localHeader(entry)
            parts += Segment(position, position + header.size, header, null)
            position += header.size
            parts += Segment(position, position + entry.body.size, null, entry.body)
            position += entry.body.size
        }
        val centralStart = position
        val central = ByteArrayOutputStream()
        entries.forEachIndexed { index, entry -> central.write(centralRecord(entry, offsets[index])) }
        val centralBytes = central.toByteArray()
        val end = endRecords(entries.size, centralBytes.size.toLong(), centralStart)
        parts += Segment(position, position + centralBytes.size + end.size, centralBytes + end, null)
        position += centralBytes.size + end.size
        segments = parts
        byteSize = position
    }

    private fun crcOf(body: Body): Long {
        val checksum = CRC32()
        val buffer = ByteArray(1 shl 20)
        var offset = 0L
        while (offset < body.size) {
            val count = minOf(buffer.size.toLong(), body.size - offset).toInt()
            body.fill(offset, buffer, 0, count)
            checksum.update(buffer, 0, count)
            offset += count
        }
        return checksum.value
    }

    @Synchronized
    override fun read(offset: Long, byteCount: Int): ByteArray {
        require(offset in 0..byteSize && byteCount >= 0 && byteCount.toLong() <= byteSize - offset) { "Synthetic EPUB read is out of bounds" }
        val output = ByteArray(byteCount)
        var copied = 0
        var index = segments.binarySearch { segment ->
            when {
                segment.end <= offset -> -1
                segment.start > offset -> 1
                else -> 0
            }
        }
        while (copied < byteCount) {
            val segment = segments[index]
            val position = offset + copied
            val count = minOf((byteCount - copied).toLong(), segment.end - position).toInt()
            if (count > 0) {
                val within = position - segment.start
                if (segment.bytes != null) {
                    segment.bytes.copyInto(output, copied, within.toInt(), within.toInt() + count)
                } else {
                    checkNotNull(segment.body).fill(within, output, copied, count)
                }
                copied += count
            }
            index++
        }
        return output
    }

    // ---- the content ----

    private fun docPath(index: Int) = "OEBPS/Text/ch${index.toString().padStart(5, '0')}.xhtml"
    private fun storedPath(index: Int) = "OEBPS/Media/clip_$index.bin"
    private fun deflatedPath(index: Int) = "OEBPS/Data/table_$index.dat"

    private fun opf(): String = buildString {
        append("""<package xmlns="http://www.idpf.org/2007/opf" unique-identifier="id" version="3.0">""")
        append("""<metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:identifier id="id">urn:uuid:synthetic-big-$seed</dc:identifier>""")
        append("<dc:title>Synthetic Big Book</dc:title><dc:language>zh</dc:language></metadata><manifest>")
        append("""<item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>""")
        for (index in 0 until textDocuments) {
            append("""<item id="d$index" href="Text/${docPath(index).substringAfterLast('/')}" media-type="application/xhtml+xml"/>""")
        }
        for (index in 0 until storedEntries) {
            append("""<item id="s$index" href="Media/${storedPath(index).substringAfterLast('/')}" media-type="application/octet-stream"/>""")
        }
        for (index in 0 until deflatedEntries) {
            append("""<item id="t$index" href="Data/${deflatedPath(index).substringAfterLast('/')}" media-type="application/octet-stream"/>""")
        }
        append("</manifest><spine>")
        for (index in 0 until textDocuments) append("""<itemref idref="d$index"/>""")
        append("</spine></package>")
    }

    private fun nav(): String = buildString {
        append("""<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><body><nav epub:type="toc"><ol>""")
        for (index in 0 until textDocuments) {
            append("""<li><a href="Text/${docPath(index).substringAfterLast('/')}">第${index + 1}章</a></li>""")
        }
        append("</ol></nav></body></html>")
    }

    private fun document(index: Int): ByteArray {
        val builder = StringBuilder()
        builder.append("""<html xmlns="http://www.w3.org/1999/xhtml"><head><title>第${index + 1}章</title></head><body>""")
        builder.append("<h2>第${index + 1}章 標題${index + 1}</h2>")
        // A document shows a big entry or two (a chapter's package holds what its documents name), so a split publishes each of them.
        if (storedEntries > 0 && index < storedEntries) builder.append("""<p><img src="../Media/clip_$index.bin" alt="m"/></p>""")
        if (deflatedEntries > 0 && index >= storedEntries && index - storedEntries < deflatedEntries) {
            builder.append("""<p><img src="../Data/table_${index - storedEntries}.dat" alt="d"/></p>""")
        }
        var paragraph = 0
        while (builder.length < 34_000) {
            builder.append("<p>").append(prose(index * 131 + paragraph, 140)).append("</p>")
            paragraph++
        }
        builder.append("</body></html>")
        return builder.toString().encodeToByteArray()
    }

    private fun prose(salt: Int, length: Int): String = buildString(length) {
        for (position in 0 until length) {
            append(GLYPHS[((seed * 31 + salt * 17 + position * 7 + position / 13).mod(GLYPHS.length.toLong())).toInt()])
        }
    }

    /** One 1 MiB block of glyphs of a seed, as bytes: chosen at random from 200, so it compresses about threefold and no more. */
    private fun block(): ByteArray {
        val output = ByteArray(BLOCK_BYTES)
        var written = 0
        var counter = 0L
        while (written < output.size) {
            val glyph = GLYPHS[((mix(seed * 0x9E3779B97F4A7C15uL.toLong() + counter++) ushr 11) % GLYPHS.length).toInt()].toString().encodeToByteArray()
            val count = minOf(glyph.size, output.size - written)
            glyph.copyInto(output, written, 0, count)
            written += count
        }
        return output
    }

    /** [block] compressed alone and flushed to a byte boundary with a full flush: a run of non-final blocks that refer to nothing before them. */
    private fun compressRun(block: ByteArray): ByteArray {
        val deflater = Deflater(Deflater.DEFAULT_COMPRESSION, true)
        try {
            deflater.setInput(block)
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = deflater.deflate(buffer, 0, buffer.size, Deflater.FULL_FLUSH)
                output.write(buffer, 0, count)
                if (count < buffer.size) break
            }
            return output.toByteArray()
        } finally {
            deflater.end()
        }
    }

    private fun compressed(name: String, bytes: ByteArray, crc: Long): Entry {
        val deflater = Deflater(Deflater.DEFAULT_COMPRESSION, true)
        val output = ByteArrayOutputStream()
        try {
            deflater.setInput(bytes)
            deflater.finish()
            val buffer = ByteArray(16 * 1024)
            while (!deflater.finished()) output.write(buffer, 0, deflater.deflate(buffer))
        } finally {
            deflater.end()
        }
        return Entry(name, 8, bytes.size.toLong(), crc, BytesBody(output.toByteArray()))
    }

    // ---- the zip structure ----

    private fun localHeader(entry: Entry): ByteArray = le {
        int(0x04034b50); short(if (zip64) 45 else 20); short(FLAG_UTF8); short(entry.method); short(DOS_TIME); short(DOS_DATE)
        int(entry.crc)
        if (zip64) {
            int(0xFFFFFFFFL); int(0xFFFFFFFFL); short(entry.nameBytes.size); short(20)
            bytes(entry.nameBytes)
            short(1); short(16); long(entry.expandedSize); long(entry.body.size)
        } else {
            int(entry.body.size); int(entry.expandedSize); short(entry.nameBytes.size); short(0)
            bytes(entry.nameBytes)
        }
    }

    private fun centralRecord(entry: Entry, headerOffset: Long): ByteArray = le {
        int(0x02014b50); short(if (zip64) 45 else 20); short(if (zip64) 45 else 20); short(FLAG_UTF8); short(entry.method)
        short(DOS_TIME); short(DOS_DATE); int(entry.crc)
        if (zip64) {
            int(0xFFFFFFFFL); int(0xFFFFFFFFL); short(entry.nameBytes.size); short(28); short(0); short(0); short(0); int(0); int(0xFFFFFFFFL)
            bytes(entry.nameBytes)
            short(1); short(24); long(entry.expandedSize); long(entry.body.size); long(headerOffset)
        } else {
            int(entry.body.size); int(entry.expandedSize); short(entry.nameBytes.size); short(0); short(0); short(0); short(0); int(0)
            int(headerOffset); bytes(entry.nameBytes)
        }
    }

    private fun endRecords(count: Int, centralSize: Long, centralStart: Long): ByteArray = le {
        if (zip64) {
            val record = centralStart + centralSize
            int(0x06064b50); long(44); short(45); short(45); int(0); int(0); long(count.toLong()); long(count.toLong()); long(centralSize); long(centralStart)
            int(0x07064b50); int(0); long(record); int(1)
            int(0x06054b50); short(0); short(0); short(0xFFFF); short(0xFFFF); int(0xFFFFFFFFL); int(0xFFFFFFFFL); short(0)
        } else {
            int(0x06054b50); short(0); short(0); short(count); short(count); int(centralSize); int(centralStart); short(0)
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
        const val BLOCK_BYTES = 1 shl 20
        const val FLAG_UTF8 = 0x0800
        const val DOS_TIME = 0
        const val DOS_DATE = 0x21
        val FINAL_EMPTY_BLOCK = byteArrayOf(0x01, 0x00, 0x00, 0xFF.toByte(), 0xFF.toByte())
        const val CONTAINER = """<container xmlns="urn:oasis:names:tc:opendocument:xmlns:container" version="1.0"><rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles></container>"""
        val GLYPHS: String = (0 until 200).map { (0x4E00 + it * 17).toChar() }.joinToString("")

        fun mix(input: Long): Long {
            var z = input + -0x61c8864680b583ebL
            z = (z xor (z ushr 30)) * -0x40a7b892e31b1a47L
            z = (z xor (z ushr 27)) * -0x6b2fb644ecceee15L
            return z xor (z ushr 31)
        }
    }
}
