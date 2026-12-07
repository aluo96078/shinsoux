package dev.shinsou.kmp.content.acquisition

/*
 * Test-only ZIP, ZIP64 and raw DEFLATE writers in common code (no java.util.zip), so the archive tests run the same on every target,
 * the iOS simulator included (docs/architecture/0011 stage S6).
 */

/** Raw DEFLATE streams made by hand: of stored blocks, and of a long run in a fixed-Huffman block (a high ratio, to build bombs). */
internal object TestDeflate {
    /** [data] in stored blocks of at most 65,535 bytes: a valid raw DEFLATE stream that does not compress. */
    fun storedBlocks(data: ByteArray, blockSize: Int = 65_535): ByteArray {
        val out = ByteSink()
        if (data.isEmpty()) {
            out.byte(0x01); out.u16(0); out.u16(0xffff)
            return out.toByteArray()
        }
        var offset = 0
        while (offset < data.size) {
            val count = minOf(blockSize, data.size - offset)
            val final = offset + count == data.size
            out.byte(if (final) 0x01 else 0x00)
            out.u16(count)
            out.u16(count.inv() and 0xffff)
            out.bytes(data, offset, count)
            offset += count
        }
        return out.toByteArray()
    }

    /** [count] copies of [value] as one fixed-Huffman block: a literal, then matches of 258 bytes at distance one (13 bits each). */
    fun fixedRun(value: Int, count: Long): ByteArray {
        require(count >= 1)
        val bits = BitSink()
        bits.bits(1, 1) // final block
        bits.bits(1, 2) // fixed Huffman
        bits.literal(value)
        var remaining = count - 1
        while (remaining >= 258) {
            bits.match(258)
            remaining -= 258
        }
        while (remaining >= 3) {
            val length = minOf(remaining, 10L).toInt()
            bits.match(length)
            remaining -= length
        }
        while (remaining > 0) {
            bits.literal(value)
            remaining--
        }
        bits.code(0, 7) // end of block
        return bits.toByteArray()
    }

    private class BitSink {
        private val out = ByteSink()
        private var current = 0
        private var used = 0

        fun bits(value: Int, count: Int) {
            for (index in 0 until count) {
                current = current or (((value shr index) and 1) shl used)
                used++
                if (used == 8) {
                    out.byte(current)
                    current = 0
                    used = 0
                }
            }
        }

        /** A Huffman code is written from its most significant bit. */
        fun code(code: Int, length: Int) {
            for (index in length - 1 downTo 0) bits((code shr index) and 1, 1)
        }

        fun literal(value: Int) {
            if (value < 144) code(0x30 + value, 8) else code(0x190 + value - 144, 9)
        }

        fun match(length: Int) {
            if (length == 258) {
                code(0xC0 + (285 - 280), 8)
            } else {
                require(length in 3..10)
                code(length - 3 + 1, 7) // codes 257..264 are 7 bits: 0000001..0001000
            }
            code(0, 5) // distance code 0: distance one
        }

        fun toByteArray(): ByteArray {
            if (used > 0) out.byte(current)
            return out.toByteArray()
        }
    }
}

internal class ByteSink {
    private var buffer = ByteArray(256)
    var size: Int = 0
        private set

    private fun ensure(extra: Int) {
        if (size + extra > buffer.size) buffer = buffer.copyOf(maxOf(buffer.size * 2, size + extra))
    }

    fun byte(value: Int) {
        ensure(1); buffer[size++] = value.toByte()
    }

    fun u16(value: Int) {
        byte(value and 0xff); byte((value shr 8) and 0xff)
    }

    fun u32(value: Long) {
        u16((value and 0xffff).toInt()); u16(((value shr 16) and 0xffff).toInt())
    }

    fun u64(value: Long) {
        u32(value and 0xffffffffL); u32((value shr 32) and 0xffffffffL)
    }

    fun bytes(value: ByteArray, offset: Int = 0, count: Int = value.size) {
        ensure(count); value.copyInto(buffer, size, offset, offset + count); size += count
    }

    fun toByteArray(): ByteArray = buffer.copyOf(size)
}

internal fun ByteArray.putU16(offset: Int, value: Int) {
    this[offset] = value.toByte(); this[offset + 1] = (value shr 8).toByte()
}

internal fun ByteArray.putU32(offset: Int, value: Long) {
    putU16(offset, (value and 0xffff).toInt()); putU16(offset + 2, ((value shr 16) and 0xffff).toInt())
}

internal fun ByteArray.putU64(offset: Int, value: Long) {
    putU32(offset, value and 0xffffffffL); putU32(offset + 4, (value shr 32) and 0xffffffffL)
}

internal fun ByteArray.getU32(offset: Int): Long =
    (0 until 4).fold(0L) { total, index -> total or ((this[offset + index].toLong() and 0xff) shl (8 * index)) }

internal fun crcOf(bytes: ByteArray): Long = Crc32().also { it.update(bytes) }.value

/** One file of a test archive: stored (method 0), or [compressed] raw DEFLATE (method 8) that expands to [data]. */
internal class ZipFixtureEntry(
    val name: String,
    val data: ByteArray,
    val compressed: ByteArray? = null,
    val declaredExpanded: Long = data.size.toLong(),
    val declaredCrc: Long = crcOf(data),
) {
    val method: Int get() = if (compressed == null) 0 else 8
    val stored: ByteArray get() = compressed ?: data
}

/** An archive and where its parts are, for tests to patch. */
internal class ZipFixture(
    val bytes: ByteArray,
    val localOffsets: Map<String, Int>,
    val centralOffsets: Map<String, Int>,
    val centralStart: Int,
    val centralSize: Int,
    val eocdOffset: Int,
    val zip64RecordOffset: Int?,
    val locatorOffset: Int?,
    /** Where the data descriptor of an entry starts (when the archive was built with descriptors). */
    val descriptorOffsets: Map<String, Int> = emptyMap(),
) {
    fun copy(): ByteArray = bytes.copyOf()
}

/**
 * A ZIP (version 2.0) or, with [zip64], a ZIP64 archive of [entries]: every size and offset of an entry saturated (0xFFFFFFFF) and
 * held in its ZIP64 extra field (the local header's has both sizes), the end record saturated, and the ZIP64 end record and its locator.
 */
internal fun buildZip(
    entries: List<ZipFixtureEntry>,
    zip64: Boolean = false,
    comment: ByteArray = ByteArray(0),
    /** Sizes and checksum follow the data in a data descriptor (the flag in both headers; the local header's are zero). */
    descriptors: Boolean = false,
): ZipFixture {
    val out = ByteSink()
    val localOffsets = LinkedHashMap<String, Int>()
    val descriptorOffsets = LinkedHashMap<String, Int>()
    val flags = if (descriptors) 0x0808 else 0x0800
    entries.forEach { entry ->
        localOffsets[entry.name] = out.size
        val name = entry.name.encodeToByteArray()
        out.u32(0x04034b50L); out.u16(if (zip64) 45 else 20); out.u16(flags); out.u16(entry.method)
        out.u16(0); out.u16(0x21); out.u32(if (descriptors) 0 else entry.declaredCrc)
        if (descriptors) {
            out.u32(0); out.u32(0); out.u16(name.size); out.u16(0)
            out.bytes(name)
        } else if (zip64) {
            out.u32(0xffffffffL); out.u32(0xffffffffL); out.u16(name.size); out.u16(20)
            out.bytes(name)
            out.u16(1); out.u16(16); out.u64(entry.declaredExpanded); out.u64(entry.stored.size.toLong())
        } else {
            out.u32(entry.stored.size.toLong()); out.u32(entry.declaredExpanded); out.u16(name.size); out.u16(0)
            out.bytes(name)
        }
        out.bytes(entry.stored)
        if (descriptors) {
            descriptorOffsets[entry.name] = out.size
            out.u32(0x08074b50L); out.u32(entry.declaredCrc)
            if (zip64) {
                out.u64(entry.stored.size.toLong()); out.u64(entry.declaredExpanded)
            } else {
                out.u32(entry.stored.size.toLong()); out.u32(entry.declaredExpanded)
            }
        }
    }
    val centralStart = out.size
    val centralOffsets = LinkedHashMap<String, Int>()
    entries.forEach { entry ->
        centralOffsets[entry.name] = out.size
        val name = entry.name.encodeToByteArray()
        out.u32(0x02014b50L); out.u16(if (zip64) 45 else 20); out.u16(if (zip64) 45 else 20); out.u16(flags); out.u16(entry.method)
        out.u16(0); out.u16(0x21); out.u32(entry.declaredCrc)
        if (zip64) {
            out.u32(0xffffffffL); out.u32(0xffffffffL); out.u16(name.size); out.u16(28); out.u16(0)
            out.u16(0); out.u16(0); out.u32(0); out.u32(0xffffffffL)
            out.bytes(name)
            out.u16(1); out.u16(24); out.u64(entry.declaredExpanded); out.u64(entry.stored.size.toLong())
            out.u64(localOffsets.getValue(entry.name).toLong())
        } else {
            out.u32(entry.stored.size.toLong()); out.u32(entry.declaredExpanded); out.u16(name.size); out.u16(0); out.u16(0)
            out.u16(0); out.u16(0); out.u32(0); out.u32(localOffsets.getValue(entry.name).toLong())
            out.bytes(name)
        }
    }
    val centralSize = out.size - centralStart
    var zip64Record: Int? = null
    var locator: Int? = null
    if (zip64) {
        zip64Record = out.size
        out.u32(0x06064b50L); out.u64(44); out.u16(45); out.u16(45); out.u32(0); out.u32(0)
        out.u64(entries.size.toLong()); out.u64(entries.size.toLong()); out.u64(centralSize.toLong()); out.u64(centralStart.toLong())
        locator = out.size
        out.u32(0x07064b50L); out.u32(0); out.u64(zip64Record.toLong()); out.u32(1)
    }
    val eocd = out.size
    out.u32(0x06054b50L); out.u16(0); out.u16(0)
    if (zip64) {
        out.u16(0xffff); out.u16(0xffff); out.u32(0xffffffffL); out.u32(0xffffffffL)
    } else {
        out.u16(entries.size); out.u16(entries.size); out.u32(centralSize.toLong()); out.u32(centralStart.toLong())
    }
    out.u16(comment.size); out.bytes(comment)
    return ZipFixture(out.toByteArray(), localOffsets, centralOffsets, centralStart, centralSize, eocd, zip64Record, locator, descriptorOffsets)
}

/** An in-memory source that counts what it is asked for. */
internal class CountingSource(private val bytes: ByteArray) : EpubArchiveSource {
    var largestRead = 0
        private set
    var checkpoints = 0
        private set
    override val byteSize: Long get() = bytes.size.toLong()
    override fun cancellationCheckpoint() {
        checkpoints++
    }

    override fun read(offset: Long, byteCount: Int): ByteArray {
        largestRead = maxOf(largestRead, byteCount)
        return bytes.copyOfRange(offset.toInt(), offset.toInt() + byteCount)
    }
}
