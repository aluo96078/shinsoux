package dev.shinsou.kmp.content.acquisition

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * docs/architecture/0011 section 8.2: the physical regions of every record of a ZIP that is listed (importable or not), the data descriptors
 * behind the data (classic and ZIP64, with and without the signature, 4- or 8-byte sizes), compared with the central directory.
 */
class ZipEntryRegionsTest {
    private val limits = EpubArchiveLimits(maximumEntries = 100)
    private val text = "第一章 開始\n".repeat(300).encodeToByteArray()
    private val other = "第二章 繼續\n".repeat(300).encodeToByteArray()

    private fun open(bytes: ByteArray) = ZipBookArchive.open(ByteArrayEpubArchiveSource(bytes), limits)

    private fun problems(bytes: ByteArray) = open(bytes).entries.map { it.problem }

    private fun expandedSize(zip: ZipBookArchive, entry: ZipBookEntry): Int {
        var size = 0
        zip.expand(entry) { _, _, count -> size += count }
        return size
    }

    /** One entry of an archive made by [descriptorZip]: stored, its checksum and sizes following the data in a descriptor. */
    private class Described(
        val name: String,
        val data: ByteArray,
        /** The signature `PK\7\8` in front of the descriptor. */
        val signature: Boolean = true,
        /** The descriptor holds 8-byte sizes. */
        val wideDescriptor: Boolean = false,
        /** The central record's sizes are ZIP64 ones (saturated, in its extra field). */
        val centralSizesZip64: Boolean = false,
        /** The central record's offset is a ZIP64 one (saturated, in its extra field). */
        val centralOffsetZip64: Boolean = false,
        /** The local header carries a ZIP64 extra field. */
        val localZip64Field: Boolean = false,
        val descriptorCrc: Long = crcOf(data),
        val descriptorCompressed: Long = data.size.toLong(),
        val descriptorExpanded: Long = data.size.toLong(),
    )

    private class Built(val bytes: ByteArray, val descriptorOffsets: Map<String, Int>, val localOffsets: Map<String, Int>, val centralOffsets: Map<String, Int>)

    private fun descriptorZip(entries: List<Described>): Built {
        val out = ByteSink()
        val locals = LinkedHashMap<String, Int>()
        val descriptors = LinkedHashMap<String, Int>()
        entries.forEach { entry ->
            locals[entry.name] = out.size
            val name = entry.name.encodeToByteArray()
            out.u32(0x04034b50L); out.u16(45); out.u16(0x0808); out.u16(0); out.u16(0); out.u16(0x21)
            out.u32(0); out.u32(0); out.u32(0); out.u16(name.size)
            if (entry.localZip64Field) {
                out.u16(20); out.bytes(name); out.u16(1); out.u16(16); out.u64(0); out.u64(0)
            } else {
                out.u16(0); out.bytes(name)
            }
            out.bytes(entry.data)
            descriptors[entry.name] = out.size
            if (entry.signature) out.u32(0x08074b50L)
            out.u32(entry.descriptorCrc)
            if (entry.wideDescriptor) {
                out.u64(entry.descriptorCompressed); out.u64(entry.descriptorExpanded)
            } else {
                out.u32(entry.descriptorCompressed); out.u32(entry.descriptorExpanded)
            }
        }
        val centralStart = out.size
        val centrals = LinkedHashMap<String, Int>()
        entries.forEach { entry ->
            centrals[entry.name] = out.size
            val name = entry.name.encodeToByteArray()
            val extra = ByteSink()
            if (entry.centralSizesZip64 || entry.centralOffsetZip64) {
                val values = ByteSink()
                if (entry.centralSizesZip64) { values.u64(entry.data.size.toLong()); values.u64(entry.data.size.toLong()) }
                if (entry.centralOffsetZip64) values.u64(locals.getValue(entry.name).toLong())
                extra.u16(1); extra.u16(values.size); extra.bytes(values.toByteArray())
            }
            out.u32(0x02014b50L); out.u16(45); out.u16(45); out.u16(0x0808); out.u16(0); out.u16(0); out.u16(0x21)
            out.u32(crcOf(entry.data))
            val size = if (entry.centralSizesZip64) 0xffffffffL else entry.data.size.toLong()
            out.u32(size); out.u32(size)
            out.u16(name.size); out.u16(extra.size); out.u16(0); out.u16(0); out.u16(0); out.u32(0)
            out.u32(if (entry.centralOffsetZip64) 0xffffffffL else locals.getValue(entry.name).toLong())
            out.bytes(name); out.bytes(extra.toByteArray())
        }
        val centralSize = out.size - centralStart
        out.u32(0x06054b50L); out.u16(0); out.u16(0); out.u16(entries.size); out.u16(entries.size)
        out.u32(centralSize.toLong()); out.u32(centralStart.toLong()); out.u16(0)
        return Built(out.toByteArray(), descriptors, locals, centrals)
    }

    @Test
    fun aClassicDescriptorWithOrWithoutItsSignatureIsRead() {
        val zip = open(descriptorZip(listOf(Described("a.txt", text), Described("b.txt", other, signature = false), Described("c.txt", text))).bytes)
        assertEquals(listOf(null, null, null), zip.entries.map { it.problem })
        assertEquals(other.size, expandedSize(zip, zip.entries[1]))
    }

    @Test
    fun theDescriptorOfEntriesWithZip64SizesHasEightByteSizesWithOrWithoutTheSignature() {
        val zip = open(
            descriptorZip(
                listOf(
                    Described("a.txt", text, wideDescriptor = true, centralSizesZip64 = true),
                    Described("b.txt", other, signature = false, wideDescriptor = true, centralSizesZip64 = true),
                    // The local header's ZIP64 field alone says the sizes are ZIP64 ones (the central record's are not saturated here).
                    Described("c.txt", text, wideDescriptor = true, localZip64Field = true),
                ),
            ).bytes,
        )
        assertEquals(listOf(null, null, null), zip.entries.map { it.problem })
        assertEquals(text.size, expandedSize(zip, zip.entries[2]))
    }

    @Test
    fun anEntryWhoseOffsetOnlyIsZip64KeepsTheFourByteDescriptor() {
        // ZIP64 in the central record's offset field does not make the sizes ZIP64: the descriptor is the classic one (it used to be taken for the wide one).
        val zip = open(descriptorZip(listOf(Described("a.txt", text, centralOffsetZip64 = true), Described("b.txt", other, signature = false, centralOffsetZip64 = true))).bytes)
        assertEquals(listOf(null, null), zip.entries.map { it.problem })
        // The same entries with a wide descriptor are another entry than the directory says.
        val wide = descriptorZip(listOf(Described("a.txt", text, centralOffsetZip64 = true, wideDescriptor = true), Described("b.txt", other)))
        assertEquals(listOf(ZipBookEntryProblem.DESCRIPTOR_MISMATCH, null), problems(wide.bytes))
    }

    @Test
    fun aDescriptorOfTheWrongWidthForTheSizesOfTheEntryIsRefused() {
        assertEquals(
            listOf(ZipBookEntryProblem.DESCRIPTOR_MISMATCH, ZipBookEntryProblem.DESCRIPTOR_MISMATCH, null),
            problems(
                descriptorZip(
                    listOf(
                        Described("zip64-sizes-narrow.txt", text, centralSizesZip64 = true, wideDescriptor = false),
                        Described("plain-sizes-wide.txt", text, wideDescriptor = true),
                        Described("fine.txt", other),
                    ),
                ).bytes,
            ),
        )
    }

    @Test
    fun aDescriptorThatSaysAnotherChecksumOrSizeRejectsThatEntryAndOnlyIt() {
        val built = descriptorZip(
            listOf(
                Described("crc.txt", text, descriptorCrc = 0x12345678L),
                Described("compressed.txt", text, descriptorCompressed = text.size + 1L),
                Described("expanded.txt", text, signature = false, descriptorExpanded = 5L),
                Described("good.txt", other),
            ),
        )
        val zip = open(built.bytes)
        assertEquals(
            listOf(ZipBookEntryProblem.DESCRIPTOR_MISMATCH, ZipBookEntryProblem.DESCRIPTOR_MISMATCH, ZipBookEntryProblem.DESCRIPTOR_MISMATCH, null),
            zip.entries.map { it.problem },
        )
        assertFailsWith<EpubAcquisitionException.InvalidArchive> { zip.expand(zip.entries[0]) { _, _, _ -> } }
        assertEquals(other.size, expandedSize(zip, zip.entries[3]))
    }

    @Test
    fun aMissingDescriptorIsAMismatchToo() {
        // The data runs straight into the next entry's header: no descriptor there. The entry is refused, the next one is not.
        val built = descriptorZip(listOf(Described("a.txt", text), Described("b.txt", other)))
        val bytes = built.bytes.copyOf()
        val at = built.descriptorOffsets.getValue("a.txt")
        bytes.fill(0, at, at + 16)
        assertEquals(listOf(ZipBookEntryProblem.DESCRIPTOR_MISMATCH, null), problems(bytes))
    }

    @Test
    fun aDescriptorThatIsNotThereDoesNotRejectTheNextEntry() {
        // a.txt's data is followed directly by b.txt's local header (the descriptor bytes are cut out, not zero-filled).
        val built = descriptorZip(listOf(Described("a.txt", text), Described("b.txt", other), Described("c.txt", text)))
        val descriptorBytes = 16
        val at = built.descriptorOffsets.getValue("a.txt")
        val cut = built.bytes.copyOfRange(0, at) + built.bytes.copyOfRange(at + descriptorBytes, built.bytes.size)
        // Every offset behind the cut moves up by the descriptor's size: the local ones in the central directory, and the central directory's own.
        val eocd = cut.size - 22
        val centralOffset = cut.u32(eocd + 16)
        cut.putU32(eocd + 16, centralOffset - descriptorBytes)
        var pos = (centralOffset - descriptorBytes).toInt()
        while (pos < eocd && cut.u32(pos) == 0x02014b50L) {
            val localOffset = cut.u32(pos + 42)
            if (localOffset > at) cut.putU32(pos + 42, localOffset - descriptorBytes)
            pos += 46 + cut.u16(pos + 28) + cut.u16(pos + 30) + cut.u16(pos + 32)
        }
        assertEquals(listOf(ZipBookEntryProblem.DESCRIPTOR_MISMATCH, null, null), problems(cut))
    }

    @Test
    fun aTrueOverlapIsStillRejected() {
        val built = descriptorZip(listOf(Described("a.txt", text), Described("b.txt", other)))
        val bytes = built.bytes.copyOf()
        // a.txt claims 40 bytes more than it has: its data runs into the header of b.txt.
        bytes.putU32(built.centralOffsets.getValue("a.txt") + 20, text.size + 40L)
        bytes.putU32(built.centralOffsets.getValue("a.txt") + 24, text.size + 40L)
        assertEquals(listOf(ZipBookEntryProblem.DESCRIPTOR_MISMATCH, ZipBookEntryProblem.OVERLAPPING_DATA), problems(bytes))
    }

    @Test
    fun theDescriptorIsPartOfTheRegionOfItsEntry() {
        val built = descriptorZip(listOf(Described("a.txt", text), Described("b.txt", other)))
        val bytes = built.bytes.copyOf()
        // a.txt claims 8 bytes more than it has: where its data ends, no descriptor is, and the region stops there, before b.txt's header: only a.txt is refused.
        bytes.putU32(built.centralOffsets.getValue("a.txt") + 20, text.size + 8L)
        bytes.putU32(built.centralOffsets.getValue("a.txt") + 24, text.size + 8L)
        assertEquals(listOf(ZipBookEntryProblem.DESCRIPTOR_MISMATCH, null), problems(bytes))
        // Left as it is, the descriptor ends where b.txt begins and neither is marked.
        assertEquals(listOf(null, null), problems(built.bytes))
    }

    private fun overlapping(configure: (ByteArray, ZipFixture) -> Unit): List<ZipBookEntryProblem?> {
        val fixture = buildZip(listOf(ZipFixtureEntry("a.txt", text), ZipFixtureEntry("victim.txt", other), ZipFixtureEntry("z.txt", text)))
        val bytes = fixture.copy()
        configure(bytes, fixture)
        return problems(bytes)
    }

    @Test
    fun aFileSharingItsRegionWithARecordThatIsNotImportableIsMarkedToo() {
        // victim.txt's record is replaced by one that points at a.txt's local header; whatever that record is, a.txt shares bytes with it.
        fun pointAtA(bytes: ByteArray, fixture: ZipFixture) = bytes.putU32(fixture.centralOffsets.getValue("victim.txt") + 42, fixture.localOffsets.getValue("a.txt").toLong())
        // A symbolic link.
        val symlink = overlapping { bytes, fixture ->
            val central = fixture.centralOffsets.getValue("victim.txt")
            bytes.putU16(central + 4, (3 shl 8) or 20); bytes.putU32(central + 38, 0xA1FF0000L)
            pointAtA(bytes, fixture)
        }
        assertEquals(listOf(ZipBookEntryProblem.OVERLAPPING_DATA, ZipBookEntryProblem.SYMLINK, null), symlink)
        // A path the archive has twice (the second copy points into a.txt).
        val duplicate = run {
            val fixture = buildZip(listOf(ZipFixtureEntry("a.txt", text), ZipFixtureEntry("b.txt", other), ZipFixtureEntry("b.txt", text), ZipFixtureEntry("z.txt", text)))
            val bytes = fixture.copy()
            // Both copies share one name, so the index of the record by name is the offset: the second record is the last "b.txt" central record.
            val secondCopy = fixture.centralOffsets.getValue("b.txt") // the map keeps the last record of the name
            bytes.putU32(secondCopy + 42, fixture.localOffsets.getValue("a.txt").toLong())
            problems(bytes)
        }
        assertEquals(
            listOf(ZipBookEntryProblem.OVERLAPPING_DATA, ZipBookEntryProblem.DUPLICATE_PATH, ZipBookEntryProblem.DUPLICATE_PATH, null),
            duplicate,
        )
        // An unsafe name.
        val unsafe = run {
            val fixture = buildZip(listOf(ZipFixtureEntry("a.txt", text), ZipFixtureEntry("../evil.txt", other), ZipFixtureEntry("z.txt", text)))
            val bytes = fixture.copy()
            bytes.putU32(fixture.centralOffsets.getValue("../evil.txt") + 42, fixture.localOffsets.getValue("a.txt").toLong())
            problems(bytes)
        }
        assertEquals(listOf(ZipBookEntryProblem.OVERLAPPING_DATA, ZipBookEntryProblem.UNSAFE_PATH, null), unsafe)
        // A directory.
        val directory = run {
            val fixture = buildZip(listOf(ZipFixtureEntry("a.txt", text), ZipFixtureEntry("dir/", ByteArray(0)), ZipFixtureEntry("z.txt", text)))
            val bytes = fixture.copy()
            bytes.putU32(fixture.centralOffsets.getValue("dir/") + 42, fixture.localOffsets.getValue("a.txt").toLong())
            problems(bytes)
        }
        assertEquals(listOf(ZipBookEntryProblem.OVERLAPPING_DATA, null), directory)
    }

    @Test
    fun aRecordThatClaimsTheBytesOfAnEntryWhoseOwnRecordIsFineMarksBothThatAreFilesAndNotTheRest() {
        val marked = overlapping { bytes, fixture ->
            // victim.txt takes a.txt's local header: both regions are the same bytes (the shared-data bomb); z.txt is whole.
            bytes.putU32(fixture.centralOffsets.getValue("victim.txt") + 42, fixture.localOffsets.getValue("a.txt").toLong())
        }
        assertEquals(listOf(ZipBookEntryProblem.OVERLAPPING_DATA, ZipBookEntryProblem.HEADER_MISMATCH, null), marked)
    }

    @Test
    fun entriesThatDoNotShareBytesStayWholeWhateverTheirNeighboursAre() {
        val fixture = buildZip(listOf(ZipFixtureEntry("a.txt", text), ZipFixtureEntry("dir/", ByteArray(0)), ZipFixtureEntry("b.txt", other)))
        val zip = open(fixture.bytes)
        assertEquals(listOf(null, null), zip.entries.map { it.problem })
        assertEquals(other.size, expandedSize(zip, zip.entries[1]))
    }
}
