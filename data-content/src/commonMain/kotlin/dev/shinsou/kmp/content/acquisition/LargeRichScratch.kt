package dev.shinsou.kmp.content.acquisition

import dev.shinsou.kmp.content.blob.ImportScratchSession
import dev.shinsou.kmp.domain.content.RichAlign
import dev.shinsou.kmp.domain.content.RichBlock
import dev.shinsou.kmp.domain.content.RichBlockKind
import dev.shinsou.kmp.domain.content.RichCell
import dev.shinsou.kmp.domain.content.RichEmphasisStyle
import dev.shinsou.kmp.domain.content.RichMark
import dev.shinsou.kmp.domain.content.RichMarkKind
import dev.shinsou.kmp.domain.content.RichObject
import dev.shinsou.kmp.domain.content.RichObjectKind
import dev.shinsou.kmp.domain.content.RichPlacement
import dev.shinsou.kmp.domain.content.RichSpan
import dev.shinsou.kmp.domain.content.RichSpanKind
import dev.shinsou.kmp.domain.content.RichTable
import okio.Buffer
import okio.BufferedSink
import okio.FileHandle
import okio.FileSystem
import okio.Path
import okio.buffer

/*
 * The files a rich book too large to hold is kept in (docs/architecture/0011 stage S7): its text, written a document at a time
 * as UTF-16LE (the form of [PagedText]), and its layout, written a document at a time as one record each with an index of where
 * the record of each document is. Both are scratch files of the import's session: they are deleted with it.
 */

/** Appends the text of a book, a string at a time, to a scratch file and gives it back as a [PagedText] ([finish]). */
internal class ScratchTextWriter(
    private val scratch: ImportScratchSession,
    /** The file to write; a new one of the session when none is given, and a file given is written from its start. */
    private val path: Path = scratch.newFile(),
) {
    private val sink: BufferedSink = scratch.fileSystem.sink(path).buffer()
    private var encoded = ByteArray(0)
    private var chars = 0L
    private var finished = false

    /** The characters written so far. */
    val length: Long get() = chars

    fun append(text: String) {
        check(!finished) { "The text is finished" }
        if (text.isEmpty()) return
        require(chars + text.length <= Int.MAX_VALUE) { "The text has more than ${Int.MAX_VALUE} characters, more than a text can have" }
        if (encoded.size < text.length * 2) encoded = ByteArray(text.length * 2)
        for (index in text.indices) {
            val code = text[index].code
            encoded[index * 2] = code.toByte()
            encoded[index * 2 + 1] = (code shr 8).toByte()
        }
        sink.write(encoded, 0, text.length * 2)
        chars += text.length
    }

    /** Appends the first [count] characters of [text]. */
    fun append(text: CharArray, count: Int) {
        check(!finished) { "The text is finished" }
        if (count == 0) return
        require(chars + count <= Int.MAX_VALUE) { "The text has more than ${Int.MAX_VALUE} characters, more than a text can have" }
        if (encoded.size < count * 2) encoded = ByteArray(count * 2)
        for (index in 0 until count) {
            val code = text[index].code
            encoded[index * 2] = code.toByte()
            encoded[index * 2 + 1] = (code shr 8).toByte()
        }
        sink.write(encoded, 0, count * 2)
        chars += count
    }

    fun finish(): PagedText {
        check(!finished) { "The text is finished" }
        finished = true
        sink.close()
        return PagedText.open(scratch.fileSystem, path, chars.toInt())
    }

    /** Gives up an unfinished text; the file is the session's to delete. */
    fun abort() {
        if (finished) return
        finished = true
        runCatching { sink.close() }
    }
}

/** What the layout of one spine document is: its blocks (with the index of the first among the book's), spans, objects, marks and tables. */
internal class DocumentLayoutPiece(
    val firstBlock: Int,
    val blocks: List<RichBlock>,
    /** The spans as the markup gave them: a link or a note reference names its link by the index among the links the markup wrote. */
    val spans: List<RichSpan>,
    val objects: List<RichObject>,
    val marks: List<RichMark>,
    val tables: List<RichTable>,
)

/** Appends the [DocumentLayoutPiece] of each spine document, in order, to a scratch file ([finish] gives the reader). */
internal class LayoutScratchWriter(private val scratch: ImportScratchSession) {
    private val path: Path = scratch.newFile()
    private val sink: BufferedSink = scratch.fileSystem.sink(path).buffer()
    private val offsets = ArrayList<Long>()
    private val lengths = ArrayList<Int>()
    private val record = Buffer()
    private var written = 0L
    private var finished = false

    fun append(piece: DocumentLayoutPiece) {
        check(!finished) { "The layout is finished" }
        record.clear()
        encode(piece, record)
        val size = record.size
        require(size <= Int.MAX_VALUE) { "The layout of a document is too large" }
        offsets += written
        lengths += size.toInt()
        sink.write(record, size)
        written += size
    }

    fun finish(): LayoutScratch {
        check(!finished) { "The layout is finished" }
        finished = true
        sink.close()
        return LayoutScratch(scratch.fileSystem, path, offsets.toLongArray(), lengths.toIntArray())
    }

    fun abort() {
        if (finished) return
        finished = true
        runCatching { sink.close() }
    }

    /**
     * Appends the layout of a document from what the extraction holds of it (the drafts of its blocks, spans, objects, marks and tables), without
     * making the objects of the layout of each first: a document of 250,000 blocks and 400,000 spans holds its drafts once, not twice. The record is
     * the one [append] writes for the same layout, and goes to the file as it is made.
     */
    @Suppress("LongParameterList") // The parts of the layout of one document, as the builder holds them.
    fun appendDrafts(
        firstBlock: Int,
        blocks: List<BlockDraft>,
        spans: List<SpanDraft>,
        objects: List<ObjectDraft>,
        marks: List<RichMark>,
        tables: List<TableDraft>,
    ) {
        check(!finished) { "The layout is finished" }
        val from = written
        val out = record.also { it.clear() }
        fun flush(force: Boolean) {
            if (force || out.size >= FLUSH_BYTES) {
                val size = out.size
                sink.write(out, size)
                written += size
            }
        }
        out.writeInt(firstBlock)
        out.writeInt(blocks.size)
        for (block in blocks) {
            writeBlock(
                out, block.start, block.end, block.kind, block.level, block.ordered, block.number, block.align, block.indentSteps,
                block.spaceBeforeSteps, block.spaceAfterSteps, block.fontScaleSteps, block.bold, block.italic, block.horizontalInVertical,
            )
            flush(force = false)
        }
        out.writeInt(spans.size)
        for (draft in spans) {
            val spec = draft.spec
            when (spec.kind) {
                RichSpanKind.LINK, RichSpanKind.NOTE_REF -> writeSpan(
                    out, draft.start, draft.end, spec.kind, spec.text, spec.ref, null, true, RichBlock.NORMAL_FONT_SCALE_STEPS,
                )
                else -> writeSpan(out, draft.start, draft.end, spec.kind, spec.text, -1, spec.emphasis, spec.filled, spec.scaleSteps)
            }
            flush(force = false)
        }
        out.writeInt(objects.size)
        for (draft in objects) {
            val spec = draft.spec
            writeObject(out, draft.offset, spec.kind, spec.imageIndex, draft.placement, spec.widthPx, spec.heightPx, spec.alt, spec.heightInEm)
            flush(force = false)
        }
        writeMarks(out, marks)
        out.writeInt(tables.size)
        for (table in tables) {
            writeTable(out, table.firstBlock, table.lastBlock, table.linear, table.rows.map { row -> row.map { RichCell(it.block, it.colSpan, it.rowSpan, it.header) } })
            flush(force = false)
        }
        flush(force = true)
        val size = written - from
        require(size <= Int.MAX_VALUE) { "The layout of a document is too large" }
        offsets += from
        lengths += size.toInt()
    }

    @Suppress("CyclomaticComplexMethod") // One record of each part of a layout, written one after another.
    private fun encode(piece: DocumentLayoutPiece, out: Buffer) {
        out.writeInt(piece.firstBlock)
        out.writeInt(piece.blocks.size)
        piece.blocks.forEach { block ->
            writeBlock(
                out, block.start, block.end, block.kind, block.level, block.ordered, block.number, block.align, block.indentSteps,
                block.spaceBeforeSteps, block.spaceAfterSteps, block.fontScaleSteps, block.bold, block.italic, block.horizontalInVertical,
            )
        }
        out.writeInt(piece.spans.size)
        piece.spans.forEach { span -> writeSpan(out, span.start, span.end, span.kind, span.text, span.ref, span.emphasis, span.filled, span.scaleSteps) }
        out.writeInt(piece.objects.size)
        piece.objects.forEach { obj ->
            writeObject(out, obj.offset, obj.kind, obj.imageIndex, obj.placement, obj.widthPx, obj.heightPx, obj.alt, obj.heightInEm)
        }
        writeMarks(out, piece.marks)
        out.writeInt(piece.tables.size)
        piece.tables.forEach { table -> writeTable(out, table.firstBlock, table.lastBlock, table.linear, table.rows) }
    }

    @Suppress("LongParameterList") // The fields of a block of the layout, as the file has them.
    private fun writeBlock(
        out: Buffer,
        start: Int,
        end: Int,
        kind: RichBlockKind,
        level: Int,
        ordered: Boolean,
        number: Int,
        align: RichAlign,
        indentSteps: Int,
        spaceBeforeSteps: Int,
        spaceAfterSteps: Int,
        fontScaleSteps: Int,
        bold: Boolean,
        italic: Boolean,
        horizontalInVertical: Boolean,
    ) {
        out.writeInt(start).writeInt(end)
        out.writeByte(kind.ordinal).writeInt(level).writeByte(if (ordered) 1 else 0).writeInt(number)
        out.writeByte(align.ordinal).writeInt(indentSteps).writeInt(spaceBeforeSteps).writeInt(spaceAfterSteps)
        out.writeInt(fontScaleSteps)
        out.writeByte((if (bold) 1 else 0) or (if (italic) 2 else 0) or (if (horizontalInVertical) 4 else 0))
    }

    @Suppress("LongParameterList") // The fields of a span of the layout, as the file has them.
    private fun writeSpan(
        out: Buffer,
        start: Int,
        end: Int,
        kind: RichSpanKind,
        text: String?,
        ref: Int,
        emphasis: RichEmphasisStyle?,
        filled: Boolean,
        scaleSteps: Int,
    ) {
        out.writeInt(start).writeInt(end).writeByte(kind.ordinal)
        writeText(out, text)
        out.writeInt(ref).writeByte(emphasis?.ordinal ?: NONE).writeByte(if (filled) 1 else 0).writeInt(scaleSteps)
    }

    @Suppress("LongParameterList") // The fields of an object of the layout, as the file has them.
    private fun writeObject(
        out: Buffer,
        offset: Int,
        kind: RichObjectKind,
        imageIndex: Int,
        placement: RichPlacement,
        widthPx: Int,
        heightPx: Int,
        alt: String?,
        heightInEm: Boolean,
    ) {
        out.writeInt(offset).writeByte(kind.ordinal).writeInt(imageIndex).writeByte(placement.ordinal)
        out.writeInt(widthPx).writeInt(heightPx)
        writeText(out, alt)
        out.writeByte(if (heightInEm) 1 else 0)
    }

    private fun writeMarks(out: Buffer, marks: List<RichMark>) {
        out.writeInt(marks.size)
        marks.forEach { mark -> out.writeInt(mark.offset).writeByte(mark.kind.ordinal) }
    }

    private fun writeTable(out: Buffer, firstBlock: Int, lastBlock: Int, linear: Boolean, rows: List<List<RichCell>>) {
        out.writeInt(firstBlock).writeInt(lastBlock).writeByte(if (linear) 1 else 0).writeInt(rows.size)
        rows.forEach { row ->
            out.writeInt(row.size)
            row.forEach { cell ->
                out.writeInt(cell.block).writeInt(cell.colSpan).writeInt(cell.rowSpan).writeByte(if (cell.header) 1 else 0)
            }
        }
    }

    private fun writeText(out: Buffer, text: String?) {
        if (text == null) {
            out.writeInt(NONE)
        } else {
            val bytes = text.encodeToByteArray()
            out.writeInt(bytes.size)
            out.write(bytes)
        }
    }

    private companion object {
        /** A record is written to the file when this much of it is made. */
        const val FLUSH_BYTES = 64 * 1024
    }
}

/** The records [LayoutScratchWriter] wrote, read back a document at a time. One owner at a time. */
internal class LayoutScratch(
    fileSystem: FileSystem,
    path: Path,
    private val offsets: LongArray,
    private val lengths: IntArray,
) : AutoCloseable {
    private val handle: FileHandle = fileSystem.openReadOnly(path)

    val documentCount: Int get() = offsets.size

    /** The document read last, when its record is small enough to be kept: the chapters of a document are cut one after another from it. */
    private var cachedDocument = -1
    private var cachedPiece: DocumentLayoutPiece? = null

    fun read(document: Int): DocumentLayoutPiece {
        if (document == cachedDocument) cachedPiece?.let { return it }
        val piece = readRecord(document)
        if (lengths[document] <= CACHED_RECORD_BYTES) {
            cachedDocument = document
            cachedPiece = piece
        } else {
            cachedDocument = -1
            cachedPiece = null
        }
        return piece
    }

    private fun readRecord(document: Int): DocumentLayoutPiece {
        val bytes = ByteArray(lengths[document])
        var read = 0
        while (read < bytes.size) {
            val count = handle.read(offsets[document] + read, bytes, read, bytes.size - read)
            if (count <= 0) throw okio.IOException("The layout file ended early")
            read += count
        }
        return decode(Buffer().write(bytes))
    }

    override fun close() {
        cachedDocument = -1
        cachedPiece = null
        handle.close()
    }

    private fun decode(input: Buffer): DocumentLayoutPiece {
        val firstBlock = input.readInt()
        val blocks = List(input.readInt()) {
            val start = input.readInt()
            val end = input.readInt()
            val kind = BLOCK_KINDS[input.readByte().toInt()]
            val level = input.readInt()
            val ordered = input.readByte().toInt() != 0
            val number = input.readInt()
            val align = ALIGNS[input.readByte().toInt()]
            val indent = input.readInt()
            val before = input.readInt()
            val after = input.readInt()
            val scale = input.readInt()
            val flags = input.readByte().toInt()
            RichBlock(
                start, end, kind, level, ordered, number, align, indent, before, after, scale,
                bold = flags and 1 != 0, italic = flags and 2 != 0, horizontalInVertical = flags and 4 != 0,
            )
        }
        val spans = List(input.readInt()) { _ ->
            val start = input.readInt()
            val end = input.readInt()
            val kind = SPAN_KINDS[input.readByte().toInt()]
            val text = readText(input)
            val ref = input.readInt()
            val emphasis = input.readByte().toInt().takeIf { it != NONE }?.let { EMPHASES[it] }
            val filled = input.readByte().toInt() != 0
            RichSpan(start, end, kind, text, ref, emphasis, filled, input.readInt())
        }
        val objects = List(input.readInt()) {
            val offset = input.readInt()
            val kind = OBJECT_KINDS[input.readByte().toInt()]
            val image = input.readInt()
            val placement = PLACEMENTS[input.readByte().toInt()]
            val width = input.readInt()
            val height = input.readInt()
            val alt = readText(input)
            RichObject(offset, kind, image, placement, width, height, alt, heightInEm = input.readByte().toInt() != 0)
        }
        val marks = List(input.readInt()) { RichMark(input.readInt(), MARK_KINDS[input.readByte().toInt()]) }
        val tables = List(input.readInt()) {
            val first = input.readInt()
            val last = input.readInt()
            val linear = input.readByte().toInt() != 0
            val rows = List(input.readInt()) { _ ->
                List(input.readInt()) { _ ->
                    val block = input.readInt()
                    val colSpan = input.readInt()
                    val rowSpan = input.readInt()
                    RichCell(block, colSpan, rowSpan, header = input.readByte().toInt() != 0)
                }
            }
            RichTable(first, last, rows, linear)
        }
        return DocumentLayoutPiece(firstBlock, blocks, spans, objects, marks, tables)
    }

    private fun readText(input: Buffer): String? {
        val size = input.readInt()
        return if (size == NONE) null else input.readUtf8(size.toLong())
    }
}

/** A record of the layout of a document up to this size is read once and kept while its chapters are cut: 8 MiB (about 200,000 blocks). */
private const val CACHED_RECORD_BYTES: Int = 8 * 1024 * 1024
private const val NONE: Int = -1
private val BLOCK_KINDS = RichBlockKind.entries
private val ALIGNS = RichAlign.entries
private val SPAN_KINDS = RichSpanKind.entries
private val EMPHASES = RichEmphasisStyle.entries
private val OBJECT_KINDS = RichObjectKind.entries
private val PLACEMENTS = RichPlacement.entries
private val MARK_KINDS = RichMarkKind.entries
