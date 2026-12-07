package dev.shinsou.kmp.content.acquisition

import dev.shinsou.kmp.crypto.Sha256
import kotlinx.coroutines.CancellationException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The ZIP and ZIP64 container of an EPUB, and what a hostile one may not do (docs/architecture/0011 stage S6). Every archive
 * here is written by the test writers of [ZipTestSupport], so the same cases run on the JVM and on the iOS simulator.
 */
class ZipArchiveTest {
    private val limits = EpubArchiveLimits()
    private val text = "第一章 開始\n".repeat(2_000).encodeToByteArray()
    private val pattern = ByteArray(150_000) { (it * 7 % 251).toByte() }

    private fun fixtureEntries() = listOf(
        ZipFixtureEntry("mimetype", "application/epub+zip".encodeToByteArray()),
        ZipFixtureEntry("a/stored.bin", pattern),
        ZipFixtureEntry("b/blocks.txt", text, compressed = TestDeflate.storedBlocks(text, blockSize = 1_000)),
        ZipFixtureEntry("c/run.bin", ByteArray(200_000) { 0x41 }, compressed = TestDeflate.fixedRun(0x41, 200_000)),
        ZipFixtureEntry("d/empty.txt", ByteArray(0), compressed = TestDeflate.storedBlocks(ByteArray(0))),
    )

    private fun extract(bytes: ByteArray, limits: EpubArchiveLimits = this.limits) =
        BoundedEpubArchiveExtractor().extract(ByteArrayEpubArchiveSource(bytes), limits)

    private fun rejected(bytes: ByteArray, limits: EpubArchiveLimits = this.limits): EpubAcquisitionException.InvalidArchive =
        assertFailsWith<EpubAcquisitionException.InvalidArchive> {
            // Structure is judged when the archive is read; the bodies when they are expanded (the digest pass of an import).
            extract(bytes, limits).forEach { it.sha256Hex() }
        }

    // ---- what a good archive gives ----

    @Test
    fun aClassicArchiveExpandsEveryEntryToItsBodyInSlicesOfAtMost64KiB() {
        val entries = fixtureEntries()
        val extracted = extract(buildZip(entries).bytes)
        assertEquals(entries.map { it.name }.sorted(), extracted.map { it.path })
        extracted.forEach { entry ->
            val expected = entries.single { it.name == entry.path }.data
            assertContentEquals(expected, entry.bytes)
            assertEquals(Sha256.hex(expected), entry.sha256Hex())
            var largest = 0
            var total = 0L
            entry.expand { _, _, count -> largest = maxOf(largest, count); total += count }
            assertTrue(largest <= 64 * 1024, "a slice of ${entry.path} is $largest bytes")
            assertEquals(expected.size.toLong(), total)
        }
    }

    @Test
    fun aZip64ArchiveGivesTheSameEntriesAndDigestsAsTheClassicOne() {
        val entries = fixtureEntries()
        val classic = extract(buildZip(entries).bytes).associate { it.path to it.sha256Hex() }
        val zip64 = extract(buildZip(entries, zip64 = true).bytes)
        assertEquals(classic, zip64.associate { it.path to it.sha256Hex() })
        zip64.forEach { entry -> assertContentEquals(entries.single { it.name == entry.path }.data, entry.bytes) }
    }

    @Test
    fun aZip64ArchiveWithACommentAndSmallValuesInTheClassicRecordIsReadAndMustAgree() {
        val entries = fixtureEntries()
        val fixture = buildZip(entries, zip64 = true, comment = "made by a test".encodeToByteArray())
        assertEquals(entries.size, extract(fixture.bytes).size)
        // The classic end record may give real values beside the ZIP64 record; they have to be the same ones.
        val agreeing = fixture.copy()
        agreeing.putU16(fixture.eocdOffset + 10, entries.size)
        assertEquals(entries.size, extract(agreeing).size)
        val disagreeing = fixture.copy()
        disagreeing.putU16(fixture.eocdOffset + 10, entries.size - 1)
        rejected(disagreeing)
    }

    @Test
    fun theDigestPassIsTheVerification() {
        val entries = fixtureEntries()
        val fixture = buildZip(entries)
        val corrupted = fixture.copy()
        // One byte of the stored body, flipped: the CRC-32 of the entry no longer matches.
        corrupted[fixture.localOffsets.getValue("a/stored.bin") + 30 + "a/stored.bin".length + 100] = 99
        val extracted = extract(corrupted)
        val entry = extracted.single { it.path == "a/stored.bin" }
        assertFailsWith<EpubAcquisitionException.InvalidArchive> { entry.sha256Hex() }
        assertFailsWith<EpubAcquisitionException.InvalidArchive> { entry.bytes }
        // The others are not the worse for it.
        extracted.filter { it.path != "a/stored.bin" }.forEach { it.sha256Hex() }
    }

    @Test
    fun anExpansionChecksCancellationOncePerSlice() {
        val source = CountingSource(buildZip(fixtureEntries()).bytes)
        val entry = BoundedEpubArchiveExtractor().extract(source, limits).single { it.path == "a/stored.bin" }
        val before = source.checkpoints
        entry.sha256Hex()
        assertTrue(source.checkpoints - before >= 3, "150,000 bytes are three slices of 64 KiB")
        assertTrue(source.largestRead <= 64 * 1024 + 22 + 65_535)
    }

    @Test
    fun aCancellationInTheMiddleOfAnExpansionGoesOnAsACancellation() {
        var calls = 0
        val bytes = buildZip(fixtureEntries()).bytes
        val source = object : EpubArchiveSource {
            override val byteSize: Long get() = bytes.size.toLong()
            override fun read(offset: Long, byteCount: Int): ByteArray = bytes.copyOfRange(offset.toInt(), offset.toInt() + byteCount)
            override fun cancellationCheckpoint() {
                if (++calls > 8) throw CancellationException("import left")
            }
        }
        val entries = BoundedEpubArchiveExtractor().extract(source, limits)
        assertFailsWith<CancellationException> { entries.forEach { it.sha256Hex() } }
    }

    // ---- ZIP64 that does not add up ----

    @Test
    fun theEndRecordSaturatedWithoutAZip64RecordIsRefused() {
        val fixture = buildZip(fixtureEntries(), zip64 = true)
        // The ZIP64 end record and its locator are cut out of the archive: the classic record still says "see ZIP64".
        val cut = fixture.bytes.copyOfRange(0, fixture.zip64RecordOffset!!) + fixture.bytes.copyOfRange(fixture.eocdOffset, fixture.bytes.size)
        rejected(cut)
    }

    @Test
    fun aZip64EndRecordThatIsNotWhereItsLocatorSaysOrOfTheWrongSizeIsRefused() {
        val fixture = buildZip(fixtureEntries(), zip64 = true)
        val locator = fixture.locatorOffset!!
        listOf(
            { b: ByteArray -> b.putU64(locator + 8, fixture.zip64RecordOffset!!.toLong() - 1) },
            { b: ByteArray -> b.putU64(locator + 8, b.size.toLong() * 4) },
            { b: ByteArray -> b.putU64(locator + 8, 0) },
            { b: ByteArray -> b.putU32(locator + 16, 2) },
            { b: ByteArray -> b.putU32(locator + 4, 1) },
            { b: ByteArray -> b.putU64(fixture.zip64RecordOffset!! + 4, 100) },
            { b: ByteArray -> b.putU32(fixture.zip64RecordOffset!! + 16, 1) },
            { b: ByteArray -> b.putU32(fixture.zip64RecordOffset!! + 0, 0x04034b50L) },
        ).forEachIndexed { index, patch ->
            val bytes = fixture.copy().also(patch)
            assertFailsWith<EpubAcquisitionException.InvalidArchive>("variant $index") { extract(bytes) }
        }
    }

    @Test
    fun zip64EntryAndCentralDirectoryValuesOutOfRangeAreRefused() {
        val fixture = buildZip(fixtureEntries(), zip64 = true)
        val record = fixture.zip64RecordOffset!!
        val first = fixture.centralOffsets.getValue("a/stored.bin")
        val nameLength = "a/stored.bin".length
        val extra = first + 46 + nameLength // id(2) size(2) expanded(8) compressed(8) offset(8)
        listOf(
            "central directory size beyond the archive" to { b: ByteArray -> b.putU64(record + 40, b.size.toLong() * 2) },
            "central directory offset beyond the archive" to { b: ByteArray -> b.putU64(record + 48, b.size.toLong() * 2) },
            "central directory offset moved" to { b: ByteArray -> b.putU64(record + 48, fixture.centralStart.toLong() + 1) },
            "more entries than there are" to { b: ByteArray -> b.putU64(record + 24, 500); b.putU64(record + 32, 500) },
            "entries on disk differ from the total" to { b: ByteArray -> b.putU64(record + 24, 3) },
            "a 64-bit value with the high bit set" to { b: ByteArray -> b.putU64(record + 32, -1) },
            "entry offset beyond the archive" to { b: ByteArray -> b.putU64(extra + 20, b.size.toLong() * 3) },
            "entry offset inside the central directory" to { b: ByteArray -> b.putU64(extra + 20, fixture.centralStart.toLong()) },
            "entry compressed size beyond the archive" to { b: ByteArray -> b.putU64(extra + 12, b.size.toLong() * 3) },
            "entry compressed size reaching the central directory" to { b: ByteArray -> b.putU64(extra + 12, fixture.centralStart.toLong()) },
            "entry sizes of Long range" to { b: ByteArray -> b.putU64(extra + 4, Long.MAX_VALUE) },
            "the extra field too short" to { b: ByteArray -> b.putU16(extra + 2, 16) },
            "the extra field of another id" to { b: ByteArray -> b.putU16(extra, 0x7075) },
            "a disk number" to { b: ByteArray -> b.putU16(first + 34, 1) },
        ).forEach { (label, patch) ->
            val bytes = fixture.copy().also(patch)
            assertFailsWith<EpubAcquisitionException.InvalidArchive>(label) { extract(bytes).forEach { it.sha256Hex() } }
        }
    }

    @Test
    fun theLocalHeaderOfAZip64EntryMustAgreeWithTheCentralRecordOnEverySizeAndTheChecksum() {
        val fixture = buildZip(fixtureEntries(), zip64 = true)
        val name = "a/stored.bin"
        val local = fixture.localOffsets.getValue(name)
        val localExtra = local + 30 + name.length // id(2) size(2) expanded(8) compressed(8)
        listOf(
            "local expanded size" to { b: ByteArray -> b.putU64(localExtra + 4, pattern.size + 1L) },
            "local compressed size" to { b: ByteArray -> b.putU64(localExtra + 12, pattern.size - 1L) },
            "local checksum" to { b: ByteArray -> b.putU32(local + 14, 1234) },
            "local sizes real but different" to { b: ByteArray -> b.putU32(local + 18, 77); b.putU32(local + 22, 77) },
            "local extra field missing" to { b: ByteArray -> b.putU16(local + 28, 0) },
            "local extra field too short" to { b: ByteArray -> b.putU16(localExtra + 2, 8) },
        ).forEach { (label, patch) ->
            val bytes = fixture.copy().also(patch)
            assertFailsWith<EpubAcquisitionException.InvalidArchive>(label) { extract(bytes).forEach { it.sha256Hex() } }
        }
    }

    @Test
    fun aZip64EntryWithADataDescriptorIsReadAndItsDescriptorMustSayWhatTheCentralRecordSays() {
        val entries = fixtureEntries()
        val fixture = buildZip(entries, zip64 = true, descriptors = true)
        extract(fixture.bytes).forEach { entry -> assertContentEquals(entries.single { it.name == entry.path }.data, entry.bytes) }
        val name = "a/stored.bin"
        val descriptor = fixture.descriptorOffsets.getValue(name) // signature(4) crc(4) compressed(8) expanded(8)
        listOf(
            "descriptor checksum" to { b: ByteArray -> b.putU32(descriptor + 4, 1) },
            "descriptor compressed size" to { b: ByteArray -> b.putU64(descriptor + 8, pattern.size + 1L) },
            "descriptor expanded size" to { b: ByteArray -> b.putU64(descriptor + 16, pattern.size - 1L) },
            "descriptor gone (its bytes are another header)" to { b: ByteArray -> b.putU32(descriptor, 0x04034b50L) },
            "a local size that is not the central one" to { b: ByteArray -> b.putU32(fixture.localOffsets.getValue(name) + 18, 77) },
            "a local checksum that is not the central one" to { b: ByteArray -> b.putU32(fixture.localOffsets.getValue(name) + 14, 5) },
        ).forEach { (label, patch) ->
            val bytes = fixture.copy().also(patch)
            assertFailsWith<EpubAcquisitionException.InvalidArchive>(label) { extract(bytes).forEach { it.sha256Hex() } }
        }
        // The descriptor of a classic entry is not held to this (Java writes them, and they were never read).
        assertEquals(entries.size, extract(buildZip(entries, descriptors = true).bytes).size)
    }

    @Test
    fun aZip64DirectoryEntryIsHeldToItsOffsetAndPlaceThoughItIsNeverRead() {
        val entries = listOf(ZipFixtureEntry("mimetype", "application/epub+zip".encodeToByteArray()), ZipFixtureEntry("dir/", ByteArray(0))) + fixtureEntries().drop(1)
        val fixture = buildZip(entries, zip64 = true)
        assertEquals(entries.size - 1, extract(fixture.bytes).size)
        val central = fixture.centralOffsets.getValue("dir/")
        val extra = central + 46 + "dir/".length // id(2) size(2) expanded(8) compressed(8) offset(8)
        listOf(
            "an offset beyond the archive" to { b: ByteArray -> b.putU64(extra + 20, b.size.toLong() * 3) },
            "an offset into the data of another entry" to { b: ByteArray -> b.putU64(extra + 20, fixture.localOffsets.getValue("a/stored.bin") + 100L) },
            "an offset of another entry's header" to { b: ByteArray -> b.putU64(extra + 20, fixture.localOffsets.getValue("a/stored.bin").toLong()) },
        ).forEach { (label, patch) ->
            val bytes = fixture.copy().also(patch)
            assertFailsWith<EpubAcquisitionException.InvalidArchive>(label) { extract(bytes) }
        }
    }

    @Test
    fun aClassicArchiveWhoseLastEntryCommentHoldsTheBytesOfALocatorIsStillClassic() {
        val fixture = buildZip(fixtureEntries())
        val comment = ByteSink().apply { u32(0x07064b50L); u32(0); u64(12_345); u32(1) }.toByteArray() // 20 bytes: what a locator is
        val last = fixture.centralOffsets.values.last()
        val bytes = fixture.bytes.copyOfRange(0, fixture.eocdOffset) + comment + fixture.bytes.copyOfRange(fixture.eocdOffset, fixture.bytes.size)
        bytes.putU16(last + 32, comment.size)
        val end = fixture.eocdOffset + comment.size
        bytes.putU32(end + 12, (fixture.centralSize + comment.size).toLong())
        assertEquals(fixtureEntries().size, extract(bytes).size)
    }

    @Test
    fun aCentralDirectoryOverItsBudgetIsRefusedBeforeItsRecordsAreHeld() {
        val fixture = buildZip(fixtureEntries())
        assertEquals(fixtureEntries().size, extract(fixture.bytes, EpubArchiveLimits(maximumCentralDirectoryBytes = fixture.centralSize.toLong())).size)
        rejected(fixture.bytes, EpubArchiveLimits(maximumCentralDirectoryBytes = fixture.centralSize - 1L))
        // Names of 4,096 characters are allowed one by one; the directory of all of them is not.
        val names = (0 until 3_000).map { ZipFixtureEntry("d/" + it.toString().padStart(4, '0') + "x".repeat(4_000), byteArrayOf(1)) }
        rejected(buildZip(names, zip64 = true).bytes)
    }

    @Test
    fun aFailureOfTheSinkIsItsOwnAndNotAnInvalidArchive() {
        val fixture = buildZip(fixtureEntries())
        val failure = IllegalStateException("the disk is full")
        extract(fixture.bytes).filter { it.path in setOf("a/stored.bin", "c/run.bin", "b/blocks.txt") }.forEach { entry ->
            val thrown = assertFailsWith<IllegalStateException>(entry.path) { entry.expand { _, _, _ -> throw failure } }
            assertTrue(thrown === failure)
        }
    }

    // ---- classic archives that lie ----

    @Test
    fun multiDiskEncryptedAndUnsupportedMethodEntriesAreRefused() {
        val fixture = buildZip(fixtureEntries())
        listOf(
            "disk number" to { b: ByteArray -> b.putU16(fixture.eocdOffset + 4, 1) },
            "central disk" to { b: ByteArray -> b.putU16(fixture.eocdOffset + 6, 1) },
            "entries on disk" to { b: ByteArray -> b.putU16(fixture.eocdOffset + 8, 1) },
            "encrypted" to { b: ByteArray -> b.putU16(fixture.centralOffsets.getValue("a/stored.bin") + 8, 0x0801) },
            "method 12 (bzip2)" to { b: ByteArray -> b.putU16(fixture.centralOffsets.getValue("a/stored.bin") + 10, 12) },
            "entry disk" to { b: ByteArray -> b.putU16(fixture.centralOffsets.getValue("a/stored.bin") + 34, 2) },
        ).forEach { (label, patch) ->
            val bytes = fixture.copy().also(patch)
            assertFailsWith<EpubAcquisitionException.InvalidArchive>(label) { extract(bytes) }
        }
    }

    @Test
    fun entriesThatShareTheirDataOrOverlapAreRefused() {
        val fixture = buildZip(fixtureEntries())
        val firstOffset = fixture.localOffsets.getValue("a/stored.bin")
        // The central record of "b/blocks.txt" is made to point at the local header of "a/stored.bin": two entries on one body.
        val shared = fixture.copy()
        shared.putU32(fixture.centralOffsets.getValue("b/blocks.txt") + 42, firstOffset.toLong())
        assertFailsWith<EpubAcquisitionException.InvalidArchive> { extract(shared) }
        // An entry that starts inside the data of the one before it: the local header is where bytes of another body are.
        val inside = fixture.copy()
        inside.putU32(fixture.centralOffsets.getValue("b/blocks.txt") + 42, firstOffset + 100L)
        assertFailsWith<EpubAcquisitionException.InvalidArchive> { extract(inside) }
        // Data that runs into the central directory.
        val long = fixture.copy()
        long.putU32(fixture.centralOffsets.getValue("d/empty.txt") + 20, 100_000)
        assertFailsWith<EpubAcquisitionException.InvalidArchive> { extract(long, EpubArchiveLimits(maximumCompressionRatio = 100_000.0)) }
    }

    @Test
    fun aLocalHeaderThatDisagreesWithItsCentralRecordIsRefused() {
        val fixture = buildZip(fixtureEntries())
        val name = "a/stored.bin"
        listOf(
            "flags" to { b: ByteArray -> b.putU16(fixture.localOffsets.getValue(name) + 6, 0x0808) },
            "method" to { b: ByteArray -> b.putU16(fixture.localOffsets.getValue(name) + 8, 8) },
            "name" to { b: ByteArray -> b[fixture.localOffsets.getValue(name) + 30] = 'X'.code.toByte() },
            "signature" to { b: ByteArray -> b[fixture.localOffsets.getValue(name)] = 0 },
        ).forEach { (label, patch) ->
            val bytes = fixture.copy().also(patch)
            assertFailsWith<EpubAcquisitionException.InvalidArchive>(label) { extract(bytes) }
        }
    }

    // ---- bombs ----

    @Test
    fun aDeclaredRatioOverTheLimitIsRefusedBeforeAnythingIsExpanded() {
        val run = ZipFixtureEntry("bomb.bin", ByteArray(0), compressed = TestDeflate.fixedRun(0, 60_000_000), declaredExpanded = 60_000_000, declaredCrc = 0)
        val bytes = buildZip(listOf(ZipFixtureEntry("mimetype", "application/epub+zip".encodeToByteArray()), run)).bytes
        val source = CountingSource(bytes)
        assertFailsWith<EpubAcquisitionException.InvalidArchive> {
            BoundedEpubArchiveExtractor().extract(source, EpubArchiveLimits(maximumCompressionRatio = 50.0))
        }
        // Nothing but the end record and the central directory was read: the 380 KB of the bomb's body was not.
        assertTrue(bytes.size > 300_000)
        assertTrue(source.largestRead <= 65_557, "largest read ${source.largestRead}")
    }

    @Test
    fun aStreamThatExpandsFurtherThanItsHeaderSaysStopsAtOnceAndNeverFillsMemory() {
        // The header says 1,000 bytes; the stream is 20 MB of zeros.
        val run = ZipFixtureEntry("lie.bin", ByteArray(0), compressed = TestDeflate.fixedRun(0, 20_000_000), declaredExpanded = 1_000, declaredCrc = 0)
        val bytes = buildZip(listOf(run)).bytes
        val entry = extract(bytes).single()
        var produced = 0L
        assertFailsWith<EpubAcquisitionException.InvalidArchive> { entry.expand { _, _, count -> produced += count } }
        assertTrue(produced <= 1_000, "$produced bytes were given out for a declared size of 1,000")
        assertFailsWith<EpubAcquisitionException.InvalidArchive> { entry.sha256Hex() }
    }

    @Test
    fun aStreamShorterThanItsHeaderSaysAndOneWithTrailingBytesAreRefused() {
        val body = ByteArray(1_000) { 3 }
        val shorter = ZipFixtureEntry("short.bin", body, compressed = TestDeflate.storedBlocks(ByteArray(900) { 3 }), declaredExpanded = 1_000, declaredCrc = crcOf(body))
        rejected(buildZip(listOf(shorter)).bytes)
        val padded = TestDeflate.storedBlocks(body) + ByteArray(10)
        val trailing = ZipFixtureEntry("trailing.bin", body, compressed = padded)
        rejected(buildZip(listOf(trailing)).bytes)
        val truncated = TestDeflate.storedBlocks(body).let { it.copyOf(it.size - 100) }
        rejected(buildZip(listOf(ZipFixtureEntry("cut.bin", body, compressed = truncated))).bytes)
    }

    @Test
    fun theEntryCountTheSizesAndTheTotalAreLimited() {
        val many = (0 until 30).map { ZipFixtureEntry("f/$it.txt", byteArrayOf(it.toByte())) }
        assertEquals(30, extract(buildZip(many).bytes, EpubArchiveLimits(maximumEntries = 30)).size)
        rejected(buildZip(many).bytes, EpubArchiveLimits(maximumEntries = 29))
        rejected(buildZip(many, zip64 = true).bytes, EpubArchiveLimits(maximumEntries = 29))
        rejected(buildZip(many).bytes, EpubArchiveLimits(maximumEntryBytes = 1, maximumXmlBytes = 1).copy(maximumExpandedBytes = 29))
        rejected(buildZip(many).bytes, EpubArchiveLimits(maximumArchiveBytes = 100))
        val two = listOf(ZipFixtureEntry("a.bin", ByteArray(600)), ZipFixtureEntry("b.bin", ByteArray(600)))
        rejected(buildZip(two).bytes, EpubArchiveLimits(maximumExpandedBytes = 1_000, maximumCompressionRatio = 1_000.0))
    }

    @Test
    fun theLimitsTakeSizesBeyondTwoGibiBytes() {
        val big = EpubArchiveLimits(maximumArchiveBytes = 3L shl 40, maximumEntryBytes = 2L shl 40, maximumExpandedBytes = 4L shl 40)
        assertEquals(3L shl 40, big.maximumArchiveBytes)
        assertTrue(EpubArchiveLimits().maximumArchiveBytes > Int.MAX_VALUE)
    }

    @Test
    fun aZip64ArchiveOfMoreThan65535EntriesIsReadByItsZip64Count() {
        val count = 70_000
        val entries = (0 until count).map { ZipFixtureEntry("f/${it.toString().padStart(6, '0')}.bin", byteArrayOf((it % 251).toByte())) }
        val bytes = buildZip(entries, zip64 = true).bytes
        val extracted = BoundedEpubArchiveExtractor().extract(ByteArrayEpubArchiveSource(bytes), EpubArchiveLimits(maximumEntries = 100_000))
        assertEquals(count, extracted.size)
        assertContentEquals(byteArrayOf(((count - 1) % 251).toByte()), extracted.last().bytes)
        // The classic limit of 65,535 entries is the end record's: the count of a ZIP64 archive is not held to it, the limit is.
        rejected(bytes, EpubArchiveLimits(maximumEntries = 65_535))
    }

    // ---- offsets beyond 4 GiB ----

    /** A 4.5 GiB archive that is not stored anywhere: its first entry is zeros; the second, small one lies beyond 4 GiB. */
    private class SparseSource(private val head: ByteArray, private val gap: Long, private val tail: ByteArray) : EpubArchiveSource {
        override val byteSize: Long = head.size + gap + tail.size
        override fun read(offset: Long, byteCount: Int): ByteArray {
            val output = ByteArray(byteCount)
            for (index in 0 until byteCount) {
                val position = offset + index
                output[index] = when {
                    position < head.size -> head[position.toInt()]
                    position < head.size + gap -> 0
                    else -> tail[(position - head.size - gap).toInt()]
                }
            }
            return output
        }
    }

    @Test
    fun anEntryBeyondFourGibiBytesIsFoundByItsZip64OffsetAndExpandsWithoutReadingWhatIsBefore() {
        val gap = 4_500_000_000L
        val body = "beyond four gibibytes".encodeToByteArray()
        val name = "late.txt"
        val nameBytes = name.encodeToByteArray()
        val bigName = "big.bin".encodeToByteArray()
        val bigLocal = ByteSink().apply {
            u32(0x04034b50L); u16(45); u16(0x0800); u16(0); u16(0); u16(0x21); u32(0)
            u32(0xffffffffL); u32(0xffffffffL); u16(bigName.size); u16(20); bytes(bigName)
            u16(1); u16(16); u64(gap); u64(gap)
        }.toByteArray()
        val lateLocalOffset = bigLocal.size + gap
        val lateLocal = ByteSink().apply {
            u32(0x04034b50L); u16(20); u16(0x0800); u16(0); u16(0); u16(0x21); u32(crcOf(body))
            u32(body.size.toLong()); u32(body.size.toLong()); u16(nameBytes.size); u16(0); bytes(nameBytes); bytes(body)
        }.toByteArray()
        val centralStart = lateLocalOffset + lateLocal.size
        val central = ByteSink().apply {
            // big.bin: saturated sizes, held in the ZIP64 field; offset zero.
            u32(0x02014b50L); u16(45); u16(45); u16(0x0800); u16(0); u16(0); u16(0x21); u32(0)
            u32(0xffffffffL); u32(0xffffffffL); u16(bigName.size); u16(20); u16(0); u16(0); u16(0); u32(0); u32(0)
            bytes(bigName); u16(1); u16(16); u64(gap); u64(gap)
            // late.txt: its offset (beyond 4 GiB) saturated.
            u32(0x02014b50L); u16(45); u16(45); u16(0x0800); u16(0); u16(0); u16(0x21); u32(crcOf(body))
            u32(body.size.toLong()); u32(body.size.toLong()); u16(nameBytes.size); u16(12); u16(0); u16(0); u16(0); u32(0)
            u32(0xffffffffL); bytes(nameBytes); u16(1); u16(8); u64(lateLocalOffset)
        }.toByteArray()
        val record = centralStart + central.size
        val end = ByteSink().apply {
            u32(0x06064b50L); u64(44); u16(45); u16(45); u32(0); u32(0); u64(2); u64(2); u64(central.size.toLong()); u64(centralStart)
            u32(0x07064b50L); u32(0); u64(record); u32(1)
            u32(0x06054b50L); u16(0); u16(0); u16(0xffff); u16(0xffff); u32(0xffffffffL); u32(0xffffffffL); u16(0)
        }.toByteArray()
        // The head is the local header of big.bin; the gap is its body; then the late entry, the directory and the end records.
        val source = SparseSource(bigLocal, gap, lateLocal + central + end)
        assertTrue(source.byteSize > 4L * 1024 * 1024 * 1024)
        val limits = EpubArchiveLimits(maximumCompressionRatio = 1.0)
        val entries = BoundedEpubArchiveExtractor().extract(source, limits)
        assertEquals(listOf("big.bin", "late.txt"), entries.map { it.path })
        assertEquals(gap, entries.first().byteSize)
        assertContentEquals(body, entries.last().bytes)
    }
}
