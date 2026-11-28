package dev.shinsou.kmp.local

import dev.shinsou.kmp.contract.ImportedDocumentSource
import java.nio.charset.Charset
import java.util.zip.CRC32

/*
 * Stage S0 of docs/architecture/0011: documents of any size that exist only as a function of the byte
 * offset. Nothing is written to disk and nothing but the last record read is kept in memory, so a
 * test can import a 2 GB text or a 3 GB book (what the later stages must be able to do) in a heap
 * of 96 MB. The content is synthetic: invented text of common characters, invented headings.
 */

/** The encodings the synthetic text can be written in. */
internal enum class SyntheticTextEncoding(val charset: Charset) {
    UTF8(Charsets.UTF_8),
    GB18030(Charset.forName("GB18030")),
    BIG5(Charset.forName("Big5")),
}

/**
 * A text of exactly [byteSize] bytes. It is a run of records of [recordBytes] bytes, each made from
 * (seed, record number) alone, so any range can be read without reading what is before it and the
 * same arguments always give the same bytes. A record is whole characters of the encoding, lines
 * of a few dozen characters, and ends with the line break; the first record of a chapter starts with
 * its heading, `第N章 標題N`, when [headingEvery] (in records) says so. [crlf] writes `\r\n` for the line breaks.
 *
 * Only the characters every encoding above has are used, so each decodes strictly. (Records are a fixed number of bytes, so
 * the encodings do not give the same text: one with fewer bytes a character holds more of them.)
 */
internal class SyntheticTextSource(
    private val seed: Int,
    override val byteSize: Long,
    private val encoding: SyntheticTextEncoding = SyntheticTextEncoding.UTF8,
    private val headingEvery: Int = 0,
    private val crlf: Boolean = false,
    private val recordBytes: Int = DEFAULT_RECORD_BYTES,
) : ImportedDocumentSource {
    init {
        require(byteSize >= 0 && recordBytes >= MIN_RECORD_BYTES && headingEvery >= 0)
    }

    private val lineBreak = (if (crlf) "\r\n" else "\n").toByteArray(encoding.charset)
    private val glyphs: List<ByteArray> = SHARED_GLYPHS.map { it.toString().toByteArray(encoding.charset) }
    private var cachedIndex = -1L
    private var cached = ByteArray(0)

    /** The number of chapters (headings) in the text. */
    val chapterCount: Int
        get() = if (headingEvery == 0) 0 else (((byteSize + recordBytes - 1) / recordBytes + headingEvery - 1) / headingEvery).toInt()

    @Synchronized
    override fun read(offset: Long, byteCount: Int): ByteArray {
        require(offset in 0..byteSize && byteCount >= 0 && byteCount.toLong() <= byteSize - offset) {
            "Synthetic text read is out of bounds"
        }
        val output = ByteArray(byteCount)
        var copied = 0
        while (copied < byteCount) {
            val position = offset + copied
            val index = position / recordBytes
            val record = record(index)
            val within = (position - index * recordBytes).toInt()
            val count = minOf(byteCount - copied, record.size - within)
            record.copyInto(output, copied, within, within + count)
            copied += count
        }
        return output
    }

    private fun record(index: Long): ByteArray {
        if (index == cachedIndex) return cached
        val limit = minOf(recordBytes.toLong(), byteSize - index * recordBytes).toInt()
        cached = build(index, limit)
        cachedIndex = index
        return cached
    }

    private fun build(index: Long, limit: Int): ByteArray {
        val out = ByteArray(limit)
        var size = 0
        fun put(bytes: ByteArray): Boolean {
            if (size + bytes.size > limit) return false
            bytes.copyInto(out, size)
            size += bytes.size
            return true
        }
        if (headingEvery > 0 && index % headingEvery == 0L) {
            val chapter = index / headingEvery + 1
            // A record too small for its heading and break holds filler only.
            val heading = "第${chapter}章 標題$chapter".toByteArray(encoding.charset)
            if (heading.size + lineBreak.size <= limit) {
                put(heading)
                put(lineBreak)
            }
        }
        var state = mix(seed.toLong() * -0x61c8864680b583ebL + index)
        var lineLength = 0
        var lineTarget = 24 + (state ushr 7).toInt().and(0x3F)
        // Room for the final break stays free so the record always ends with one.
        while (true) {
            state = mix(state)
            val glyph = glyphs[(state ushr 33).toInt().mod(glyphs.size)]
            if (size + glyph.size + lineBreak.size > limit) break
            put(glyph)
            lineLength += 1
            if (lineLength >= lineTarget && size + 2 * lineBreak.size <= limit) {
                put(lineBreak)
                lineLength = 0
                state = mix(state)
                lineTarget = 24 + (state ushr 7).toInt().and(0x3F)
            }
        }
        // ASCII spaces take up what whole glyphs cannot, in every encoding above one byte each.
        if (limit < lineBreak.size) {
            out.fill(' '.code.toByte()) // the tail of a file that is shorter than one line break
            return out
        }
        while (size + lineBreak.size < limit) out[size++] = ' '.code.toByte()
        lineBreak.copyInto(out, limit - lineBreak.size)
        return out
    }

    private fun mix(value: Long): Long {
        var x = value + -0x61c8864680b583ebL
        x = (x xor (x ushr 30)) * -0x40a7b892e31b1a47L
        x = (x xor (x ushr 27)) * -0x6b2fb644ecceee15L
        return x xor (x ushr 31)
    }

    companion object {
        const val DEFAULT_RECORD_BYTES: Int = 4096
        private const val MIN_RECORD_BYTES = 256

        /** Common characters that are in GB18030, Big5 and Unicode alike. */
        private val SHARED_GLYPHS: List<Char> = run {
            val candidates = "的一是不了人我在有他這中大來上國個到說們為子和你地出道也時年得就那要下以生會自著去之過家學對可她裡後小麼心多天而能好都然沒日於起還發成事只作當想看文無開手十用主行方又如前所本見經頭面公同三已老從動兩長知民樣現分將外但身些與高意進把法此實回二理美點月明爾故"
            val big5 = Charset.forName("Big5").newEncoder()
            val gb = Charset.forName("GB18030").newEncoder()
            candidates.toList().distinct().filter { big5.canEncode(it) && gb.canEncode(it) }.also { check(it.size >= 64) }
        }
    }
}

/**
 * A valid EPUB of [textDocuments] text documents and [images] pictures, as one stored (not compressed) archive of about
 * [targetBytes] bytes that exists only as a function of the offset. Each entry's size and CRC are worked out once when
 * this is made (one pass over the content, one entry at a time); a read builds the entry under it, or the part of
 * the header or directory that overlaps the range, and keeps the last entry it built.
 *
 * The text documents have [textBytesPerDocument] bytes of invented prose in paragraphs, and the book has a navigation
 * document with a label per document, so the book is split by its navigation.
 */
internal class SyntheticEpubSource(
    private val textDocuments: Int,
    private val textBytesPerDocument: Int,
    private val images: Int,
    private val imageBytes: Int,
    private val seed: Int = 1,
    /** The book is written vertically (right to left, `vertical-rl`), as a Japanese novel is. */
    private val vertical: Boolean = false,
) : ImportedDocumentSource {
    private class Entry(val name: String, val size: Long, val crc: Long, val content: () -> ByteArray) {
        val nameBytes: ByteArray = name.encodeToByteArray()
    }

    private class Segment(val start: Long, val end: Long, val bytes: ByteArray?, val entry: Entry?)

    private val segments: List<Segment>
    override val byteSize: Long

    init {
        require(textDocuments >= 1 && textBytesPerDocument >= 1024 && images >= 0 && imageBytes >= 1024)
        val list = ArrayList<Entry>()
        fun fixed(name: String, text: String) {
            val bytes = text.encodeToByteArray()
            list += Entry(name, bytes.size.toLong(), CRC32().also { it.update(bytes) }.value) { bytes }
        }
        fixed("mimetype", "application/epub+zip")
        fixed("META-INF/container.xml", CONTAINER)
        fixed("OEBPS/content.opf", opf())
        fixed("OEBPS/nav.xhtml", nav())
        for (index in 0 until textDocuments) {
            val bytes = document(index)
            list += Entry(docPath(index), bytes.size.toLong(), CRC32().also { it.update(bytes) }.value) { document(index) }
        }
        for (index in 0 until images) {
            val bytes = perfPng(1200, 1800, imageBytes, seed * 7919 + index)
            list += Entry(imagePath(index), bytes.size.toLong(), CRC32().also { it.update(bytes) }.value) {
                perfPng(1200, 1800, imageBytes, seed * 7919 + index)
            }
        }
        // The layout of the archive: a local header and the data of each entry, the central directory, the end record.
        val parts = ArrayList<Segment>()
        var position = 0L
        val directory = java.io.ByteArrayOutputStream()
        for (entry in list) {
            val headerOffset = position
            val header = localHeader(entry)
            parts += Segment(position, position + header.size, header, null)
            position += header.size
            parts += Segment(position, position + entry.size, null, entry)
            position += entry.size
            directory.write(centralRecord(entry, headerOffset))
        }
        val directoryBytes = directory.toByteArray()
        val end = endRecord(list.size, directoryBytes.size.toLong(), position)
        parts += Segment(position, position + directoryBytes.size + end.size, directoryBytes + end, null)
        position += directoryBytes.size + end.size
        segments = parts
        byteSize = position
        require(byteSize <= 0xFFFF_FFFFL && list.size < 0xFFFF) { "A synthetic EPUB is a plain (not ZIP64) archive" }
    }

    private var cachedEntry: Entry? = null
    private var cachedContent = ByteArray(0)

    @Synchronized
    override fun read(offset: Long, byteCount: Int): ByteArray {
        require(offset in 0..byteSize && byteCount >= 0 && byteCount.toLong() <= byteSize - offset) {
            "Synthetic EPUB read is out of bounds"
        }
        val output = ByteArray(byteCount)
        var copied = 0
        var index = segments.binarySearch { segment ->
            when {
                segment.end <= offset + copied -> -1
                segment.start > offset + copied -> 1
                else -> 0
            }
        }
        while (copied < byteCount) {
            // Empty segments (an entry of no bytes) are skipped by the search; a range ends inside the last one.
            val segment = segments[index]
            val position = offset + copied
            val within = (position - segment.start).toInt()
            val count = minOf(byteCount - copied, (segment.end - position).toInt())
            val source = segment.bytes ?: contentOf(segment.entry!!)
            source.copyInto(output, copied, within, within + count)
            copied += count
            index += 1
        }
        return output
    }

    private fun contentOf(entry: Entry): ByteArray {
        if (cachedEntry !== entry) {
            cachedContent = entry.content()
            cachedEntry = entry
        }
        return cachedContent
    }

    // ---- the content ----

    private fun docPath(index: Int) = "OEBPS/Text/ch${index.toString().padStart(5, '0')}.xhtml"
    private fun imagePath(index: Int) = "OEBPS/Images/img_${index.toString().padStart(5, '0')}.png"

    private fun opf(): String = buildString {
        append("""<package xmlns="http://www.idpf.org/2007/opf" unique-identifier="id" version="3.0">""")
        append("""<metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:identifier id="id">urn:uuid:synthetic-large-$seed</dc:identifier>""")
        append("<dc:title>Synthetic Large Book</dc:title><dc:language>${if (vertical) "ja" else "zh"}</dc:language></metadata><manifest>")
        append("""<item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>""")
        for (index in 0 until textDocuments) {
            append("""<item id="d$index" href="Text/${docPath(index).substringAfterLast('/')}" media-type="application/xhtml+xml"/>""")
        }
        for (index in 0 until images) {
            append("""<item id="i$index" href="Images/${imagePath(index).substringAfterLast('/')}" media-type="image/png"/>""")
        }
        append(if (vertical) """</manifest><spine page-progression-direction="rtl">""" else "</manifest><spine>")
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

    /** A document: its heading, then paragraphs of prose until it holds about [textBytesPerDocument] bytes; each also shows a picture where there is one. */
    private fun document(index: Int): ByteArray {
        val builder = StringBuilder()
        builder.append("""<html xmlns="http://www.w3.org/1999/xhtml"><head><title>第${index + 1}章</title>${if (vertical) "<style>html{writing-mode:vertical-rl}</style>" else ""}</head><body>""")
        builder.append("<h2>第${index + 1}章 標題${index + 1}</h2>")
        if (index < images) builder.append("""<p><img src="../Images/${imagePath(index).substringAfterLast('/')}" alt="p"/></p>""")
        var paragraph = 0
        var bytes = builder.toString().encodeToByteArray().size
        while (bytes < textBytesPerDocument) {
            val text = prose(index * 131 + paragraph, 140)
            builder.append("<p>").append(text).append("</p>")
            bytes += text.encodeToByteArray().size + "<p></p>".length
            paragraph += 1
        }
        builder.append("</body></html>")
        return builder.toString().encodeToByteArray()
    }

    private fun prose(salt: Int, length: Int): String = buildString(length) {
        for (position in 0 until length) {
            append(
                when {
                    position % 45 == 44 -> '。'
                    position % 15 == 14 -> '，'
                    else -> GLYPHS[(seed * 31 + salt * 17 + position * 7 + position / 13).mod(GLYPHS.length)]
                },
            )
        }
    }

    // ---- the zip structure (stored entries; version 2.0; no extra fields) ----

    private fun localHeader(entry: Entry): ByteArray = le {
        int(0x04034b50); short(20); short(FLAG_UTF8); short(0); short(DOS_TIME); short(DOS_DATE)
        int(entry.crc); int(entry.size); int(entry.size); short(entry.nameBytes.size); short(0)
        bytes(entry.nameBytes)
    }

    private fun centralRecord(entry: Entry, headerOffset: Long): ByteArray = le {
        int(0x02014b50); short(20); short(20); short(FLAG_UTF8); short(0); short(DOS_TIME); short(DOS_DATE)
        int(entry.crc); int(entry.size); int(entry.size); short(entry.nameBytes.size); short(0); short(0)
        short(0); short(0); int(0); int(headerOffset); bytes(entry.nameBytes)
    }

    private fun endRecord(count: Int, directorySize: Long, directoryOffset: Long): ByteArray = le {
        int(0x06054b50); short(0); short(0); short(count); short(count); int(directorySize); int(directoryOffset); short(0)
    }

    private class LittleEndian {
        val out = java.io.ByteArrayOutputStream()
        fun short(value: Int) { out.write(value and 0xFF); out.write((value ushr 8) and 0xFF) }
        fun int(value: Int) { short(value and 0xFFFF); short((value ushr 16) and 0xFFFF) }
        fun int(value: Long) = int(value.toInt())
        fun bytes(value: ByteArray) = out.write(value)
    }

    private fun le(build: LittleEndian.() -> Unit): ByteArray = LittleEndian().apply(build).out.toByteArray()

    private companion object {
        const val FLAG_UTF8 = 0x0800
        const val DOS_TIME = 0
        const val DOS_DATE = 0x21 // 1980-01-01
        const val CONTAINER = """<container xmlns="urn:oasis:names:tc:opendocument:xmlns:container" version="1.0"><rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles></container>"""
        val GLYPHS: String = (0 until 200).map { (0x4E00 + it * 17).toChar() }.joinToString("")
    }
}
