package dev.shinsou.kmp.content.acquisition

import dev.shinsou.kmp.contract.ZipNameEncoding
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** docs/architecture/0011 section 8: a ZIP listed leniently (names of any code page, junk entries kept and marked) and unpacked entry by entry. */
class ZipBookArchiveTest {
    private val limits = EpubArchiveLimits(maximumEntries = 100)
    private val text = "第一章 開始\n".repeat(500).encodeToByteArray()

    private fun open(bytes: ByteArray) = ZipBookArchive.open(ByteArrayEpubArchiveSource(bytes), limits)

    private fun bytesOf(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    @Test
    fun unsafeNamesAreListedAndMarkedWhereTheStrictReaderRefusesTheWholeArchive() {
        val archive = buildZip(
            listOf(
                ZipFixtureEntry("books/good.txt", text),
                ZipFixtureEntry("../evil.txt", text),
                ZipFixtureEntry("/absolute.txt", text),
                ZipFixtureEntry("a/../../b.txt", text),
                ZipFixtureEntry("dup.txt", text),
                ZipFixtureEntry("dup.txt", text),
            ),
        ).bytes
        assertFailsWith<EpubAcquisitionException.InvalidArchive> { BoundedEpubArchiveExtractor().extract(ByteArrayEpubArchiveSource(archive), limits) }

        val zip = open(archive)
        assertEquals(
            listOf(
                "books/good.txt" to null,
                "../evil.txt" to ZipBookEntryProblem.UNSAFE_PATH,
                "/absolute.txt" to ZipBookEntryProblem.UNSAFE_PATH,
                "a/../../b.txt" to ZipBookEntryProblem.UNSAFE_PATH,
                "dup.txt" to ZipBookEntryProblem.DUPLICATE_PATH,
                "dup.txt" to ZipBookEntryProblem.DUPLICATE_PATH,
            ),
            zip.entries.map { it.path to it.problem },
        )
        val sink = mutableListOf<Byte>()
        zip.expand(zip.entries.first()) { buffer, offset, count -> sink += buffer.copyOfRange(offset, offset + count).toList() }
        assertContentEquals(text, sink.toByteArray())
        // An unsafe entry is never expanded.
        assertFailsWith<EpubAcquisitionException.InvalidArchive> { zip.expand(zip.entries[1]) { _, _, _ -> } }
    }

    @Test
    fun anEncryptedEntryIsMarkedAndRefusedWhileItsNeighboursStayReadable() {
        val fixture = buildZip(listOf(ZipFixtureEntry("ok.txt", text), ZipFixtureEntry("secret.txt", text)))
        val bytes = fixture.copy()
        val central = fixture.centralOffsets.getValue("secret.txt")
        bytes[central + 8] = (bytes[central + 8].toInt() or 1).toByte()
        val zip = open(bytes)
        assertEquals(listOf(null, ZipBookEntryProblem.ENCRYPTED), zip.entries.map { it.problem })
        assertFailsWith<EpubAcquisitionException.InvalidArchive> { zip.expand(zip.entries[1]) { _, _, _ -> } }
        var size = 0
        zip.expand(zip.entries[0]) { _, _, count -> size += count }
        assertEquals(text.size, size)
    }

    @Test
    fun theLimitsOfTheStrictReaderStillApply() {
        val many = buildZip((0..100).map { ZipFixtureEntry("f$it.txt", byteArrayOf(65)) }).bytes
        assertFailsWith<EpubAcquisitionException.InvalidArchive> { open(many) }
        val bomb = buildZip(listOf(ZipFixtureEntry("zeros.txt", ByteArray(1_000_000), compressed = TestDeflate.fixedRun(0, 1_000_000)))).bytes
        assertFailsWith<EpubAcquisitionException.InvalidArchive> {
            ZipBookArchive.open(ByteArrayEpubArchiveSource(bomb), EpubArchiveLimits(maximumCompressionRatio = 50.0))
        }
    }

    @Test
    fun namesInUtf8TheLegacyChinesePagesAndCp437AreDecoded() {
        assertEquals("書庫/第一本.txt", decodeLenientZipName("書庫/第一本.txt".encodeToByteArray()))
        // GBK: 简体书/第一卷.txt
        assertEquals(
            "简体书/第一卷.txt",
            decodeLenientZipName(bytesOf(0xbc, 0xf2, 0xcc, 0xe5, 0xca, 0xe9, 0x2f, 0xb5, 0xda, 0xd2, 0xbb, 0xbe, 0xed, 0x2e, 0x74, 0x78, 0x74)),
        )
        // Big5: 繁體書/第二卷.txt
        assertEquals(
            "繁體書/第二卷.txt",
            decodeLenientZipName(bytesOf(0xc1, 0x63, 0xc5, 0xe9, 0xae, 0xd1, 0x2f, 0xb2, 0xc4, 0xa4, 0x47, 0xa8, 0xf7, 0x2e, 0x74, 0x78, 0x74)),
        )
        // CP437: café/déjà.txt (neither GB18030 nor Big5 reads it)
        assertEquals("café/déjà.txt", decodeLenientZipName(bytesOf(0x63, 0x61, 0x66, 0x82, 0x2f, 0x64, 0x82, 0x6a, 0x85, 0x2e, 0x74, 0x78, 0x74)))
    }

    private fun expandedSize(zip: ZipBookArchive, entry: ZipBookEntry): Int {
        var size = 0
        zip.expand(entry) { _, _, count -> size += count }
        return size
    }

    @Test
    fun aPathTheArchiveHasTwiceMarksEveryCopyAndOnlyThose() {
        val zip = open(buildZip(listOf(ZipFixtureEntry("a.txt", text), ZipFixtureEntry("same.txt", text), ZipFixtureEntry("b.txt", text), ZipFixtureEntry("same.txt", text))).bytes)
        assertEquals(
            listOf(null, ZipBookEntryProblem.DUPLICATE_PATH, null, ZipBookEntryProblem.DUPLICATE_PATH),
            zip.entries.map { it.problem },
        )
        assertEquals(text.size, expandedSize(zip, zip.entries[0]))
        assertFailsWith<EpubAcquisitionException.InvalidArchive> { zip.expand(zip.entries[1]) { _, _, _ -> } }
    }

    @Test
    fun aUnixSymbolicLinkIsMarkedAndItsTargetPathIsNeverTakenForABody() {
        val fixture = buildZip(listOf(ZipFixtureEntry("real.txt", text), ZipFixtureEntry("link.txt", "real.txt".encodeToByteArray()), ZipFixtureEntry("also.txt", text)))
        val bytes = fixture.copy()
        val central = fixture.centralOffsets.getValue("link.txt")
        // Made on Unix (host 3), file type 0120000 (a link) and mode 0777 in the high half of the external attributes.
        bytes.putU16(central + 4, (3 shl 8) or 20)
        bytes.putU32(central + 38, 0xA1FF0000L)
        val zip = open(bytes)
        assertEquals(listOf(null, ZipBookEntryProblem.SYMLINK, null), zip.entries.map { it.problem })
        assertFailsWith<EpubAcquisitionException.InvalidArchive> { zip.expand(zip.entries[1]) { _, _, _ -> } }
        assertEquals(text.size, expandedSize(zip, zip.entries[2]))
        // A regular file made on Unix is not a link.
        val regular = fixture.copy().also {
            it.putU16(central + 4, (3 shl 8) or 20)
            it.putU32(central + 38, 0x81A40000L)
        }
        assertEquals(listOf(null, null, null), open(regular).entries.map { it.problem })
        // The bits are not asked which host wrote them (a mode copied into an archive made on FAT or NTFS looks the same): a link either way. A DOS-style
        // attribute word (the low half only: archive bit, read-only...) is a file.
        val foreign = fixture.copy().also {
            it.putU16(central + 4, 20)
            it.putU32(central + 38, 0xA1FF0000L)
        }
        assertEquals(listOf(null, ZipBookEntryProblem.SYMLINK, null), open(foreign).entries.map { it.problem })
        val dosAttributes = fixture.copy().also {
            it.putU16(central + 4, 20)
            it.putU32(central + 38, 0x00000021L)
        }
        assertEquals(listOf(null, null, null), open(dosAttributes).entries.map { it.problem })
    }

    @Test
    fun anEntryWhoseDataReachesIntoAnotherEntryMarksBothAndNotTheRest() {
        val fixture = buildZip(listOf(ZipFixtureEntry("a.txt", text), ZipFixtureEntry("b.txt", text), ZipFixtureEntry("c.txt", text)))
        val bytes = fixture.copy()
        // a.txt claims (in both headers, which agree) more bytes than it has: its data runs on into the header of b.txt.
        val grown = (text.size + 40).toLong()
        val local = fixture.localOffsets.getValue("a.txt")
        val central = fixture.centralOffsets.getValue("a.txt")
        bytes.putU32(local + 18, grown); bytes.putU32(local + 22, grown)
        bytes.putU32(central + 20, grown); bytes.putU32(central + 24, grown)
        val zip = open(bytes)
        assertEquals(listOf(ZipBookEntryProblem.OVERLAPPING_DATA, ZipBookEntryProblem.OVERLAPPING_DATA, null), zip.entries.map { it.problem })
        assertEquals(text.size, expandedSize(zip, zip.entries[2]))
    }

    @Test
    fun twoCentralRecordsOfOneLocalEntryAreAnOverlapToo() {
        val fixture = buildZip(listOf(ZipFixtureEntry("a.txt", text), ZipFixtureEntry("a2.txt", text)))
        val bytes = fixture.copy()
        // The second record points at the first entry's data: the same bytes read as two files (the shared-data bomb).
        bytes.putU32(fixture.centralOffsets.getValue("a2.txt") + 42, fixture.localOffsets.getValue("a.txt").toLong())
        val zip = open(bytes)
        // Its local header names a.txt, not a2.txt: that is a mismatch of its own, and the two share one region, so the first entry is marked as well.
        assertEquals(listOf(ZipBookEntryProblem.OVERLAPPING_DATA, ZipBookEntryProblem.HEADER_MISMATCH), zip.entries.map { it.problem })
    }

    @Test
    fun aLocalHeaderThatDisagreesWithTheCentralDirectoryMarksThatEntryOnly() {
        val fixture = buildZip((1..5).map { ZipFixtureEntry("f$it.txt", text) })
        val bytes = fixture.copy()
        fun local(name: String) = fixture.localOffsets.getValue(name)
        bytes.putU32(local("f1.txt") + 14, 0x12345678L) // the checksum
        bytes.putU32(local("f2.txt") + 22, text.size.toLong() - 1) // the expanded size
        bytes[local("f3.txt") + 30] = 'X'.code.toByte() // the first letter of its name
        bytes.putU16(local("f4.txt") + 8, 8) // the method
        val zip = open(bytes)
        assertEquals(
            List(4) { ZipBookEntryProblem.HEADER_MISMATCH } + null,
            zip.entries.map { it.problem },
        )
        assertEquals(text.size, expandedSize(zip, zip.entries[4]))
    }

    @Test
    fun aHeaderWhoseSizesFollowTheDataMayLeaveThemZeroButNotSayOtherThanTheDirectory() {
        val fixture = buildZip(listOf(ZipFixtureEntry("a.txt", text), ZipFixtureEntry("b.txt", text)), descriptors = true)
        assertEquals(listOf(null, null), open(fixture.bytes).entries.map { it.problem })
        val bytes = fixture.copy()
        bytes.putU32(fixture.localOffsets.getValue("b.txt") + 18, 7)
        assertEquals(listOf(null, ZipBookEntryProblem.HEADER_MISMATCH), open(bytes).entries.map { it.problem })
    }

    @Test
    fun aFileNameMayHoldAPercentSignAndAnyOtherCharacterAFileCanHave() {
        val names = listOf("進度100%.txt", "a b/c#d [1] (2) & 100%25.txt", "名字\u0301.txt", "emoji 😀.txt")
        val zip = open(buildZip(names.map { ZipFixtureEntry(it, text) }).bytes)
        assertEquals(names.map { it to null }, zip.entries.map { it.path to it.problem })
    }

    @Test
    fun theZipPathRulesStillBlockTraversalAbsoluteDrivesAndControlCharacters() {
        val unsafe = listOf("../x.txt", "a/../../x.txt", "/abs.txt", "C:/win.txt", "a\\..\\..\\x.txt", "nul\u0000.txt", "a//b.txt", "./c.txt", "line\nbreak.txt")
        val zip = open(buildZip(unsafe.map { ZipFixtureEntry(it, text) } + ZipFixtureEntry("fine.txt", text)).bytes)
        assertEquals(unsafe.map { ZipBookEntryProblem.UNSAFE_PATH } + null, zip.entries.map { it.problem })
        // A backslash is a separator: the path is shown with slashes.
        assertEquals("dir/名.txt", open(buildZip(listOf(ZipFixtureEntry("dir\\名.txt", text))).bytes).entries.single().path)
    }

    @Test
    fun theEpubReaderStillRefusesAPercentSignInAPath() {
        val archive = buildZip(listOf(ZipFixtureEntry("a%b.txt", text))).bytes
        assertFailsWith<EpubAcquisitionException.InvalidArchive> { BoundedEpubArchiveExtractor().extract(ByteArrayEpubArchiveSource(archive), limits) }
    }

    @Test
    fun aLonelyCp437LetterIsNotReadAsARareChineseCharacter() {
        // ü is 0x81 in CP437; with 'b' (0x62) after it GB18030 reads one rare character.
        assertEquals("über.txt", decodeLenientZipName(bytesOf(0x81, 0x62, 0x65, 0x72, 0x2e, 0x74, 0x78, 0x74)))
        assertEquals("façade/ñoño.txt", decodeLenientZipName(bytesOf(0x66, 0x61, 0x87, 0x61, 0x64, 0x65, 0x2f, 0xa4, 0x6f, 0xa4, 0x6f, 0x2e, 0x74, 0x78, 0x74)))
        // Real Chinese names are still Chinese: simplified (GB2312 characters), traditional (Big5), and a mix with ASCII.
        assertEquals("第1章 abc.txt", decodeLenientZipName(bytesOf(0xb5, 0xda, 0x31, 0xd5, 0xc2, 0x20, 0x61, 0x62, 0x63, 0x2e, 0x74, 0x78, 0x74)))
        assertEquals("第二卷.txt", decodeLenientZipName(bytesOf(0xb2, 0xc4, 0xa4, 0x47, 0xa8, 0xf7, 0x2e, 0x74, 0x78, 0x74)))
    }

    private fun storedZip(names: List<Triple<ByteArray, ByteArray, ByteArray>>): ByteArray {
        // Each is (name as stored in the headers, the extra field of the central record, the data).
        val out = ByteSink()
        val offsets = names.map { (name, _, data) ->
            out.size.also {
                out.u32(0x04034b50L); out.u16(20); out.u16(0); out.u16(0); out.u16(0); out.u16(0x21)
                out.u32(crcOf(data)); out.u32(data.size.toLong()); out.u32(data.size.toLong()); out.u16(name.size); out.u16(0)
                out.bytes(name); out.bytes(data)
            }
        }
        val centralStart = out.size
        names.forEachIndexed { index, (name, extra, data) ->
            out.u32(0x02014b50L); out.u16(20); out.u16(20); out.u16(0); out.u16(0); out.u16(0); out.u16(0x21)
            out.u32(crcOf(data)); out.u32(data.size.toLong()); out.u32(data.size.toLong())
            out.u16(name.size); out.u16(extra.size); out.u16(0); out.u16(0); out.u16(0); out.u32(0); out.u32(offsets[index].toLong())
            out.bytes(name); out.bytes(extra)
        }
        val centralSize = out.size - centralStart
        out.u32(0x06054b50L); out.u16(0); out.u16(0); out.u16(names.size); out.u16(names.size)
        out.u32(centralSize.toLong()); out.u32(centralStart.toLong()); out.u16(0)
        return out.toByteArray()
    }

    private fun unicodePathField(rawName: ByteArray, unicode: String, version: Int = 1, crc: Long = crcOf(rawName)): ByteArray {
        val name = unicode.encodeToByteArray()
        return ByteSink().also { it.u16(0x7075); it.u16(5 + name.size); it.byte(version); it.u32(crc); it.bytes(name) }.toByteArray()
    }

    @Test
    fun theUnicodePathExtraFieldIsPreferredWhenItsChecksumIsOfTheNameFieldAndIgnoredOtherwise() {
        // The legacy name field holds GBK for 简体.txt (which a reader could guess), the field the real UTF-8 name 簡體.txt.
        val raw = bytesOf(0xbc, 0xf2, 0xcc, 0xe5, 0x2e, 0x74, 0x78, 0x74)
        val good = open(storedZip(listOf(Triple(raw, unicodePathField(raw, "簡體.txt"), text))))
        assertEquals("簡體.txt", good.entries.single().path)
        assertEquals(text.size, expandedSize(good, good.entries.single()))
        // A checksum of another name (the entry was renamed by a tool that left the field), a version other than 1, or bytes that are not UTF-8: not used.
        val stale = open(storedZip(listOf(Triple(raw, unicodePathField(raw, "簡體.txt", crc = 1234), text))))
        assertEquals("简体.txt", stale.entries.single().path)
        val future = open(storedZip(listOf(Triple(raw, unicodePathField(raw, "簡體.txt", version = 2), text))))
        assertEquals("简体.txt", future.entries.single().path)
        val broken = ByteSink().also { it.u16(0x7075); it.u16(7); it.byte(1); it.u32(crcOf(raw)); it.byte(0xff); it.byte(0xfe) }.toByteArray()
        assertEquals("简体.txt", open(storedZip(listOf(Triple(raw, broken, text)))).entries.single().path)
        // The field is found among other extra fields.
        val other = ByteSink().also { it.u16(0x5455); it.u16(1); it.byte(0) }.toByteArray() + unicodePathField(raw, "簡體.txt")
        assertEquals("簡體.txt", open(storedZip(listOf(Triple(raw, other, text)))).entries.single().path)
    }

    @Test
    fun cp437NamesWithOneAccentedLetterAreNotTakenForBig5OrGbkCharacters() {
        // ñ is 0xA4 in CP437, and 0xA4 0x61 is one common Big5 character: "ñana" is a Western word, not "兀na".
        assertEquals("ñana.jpg", decodeLenientZipName(bytesOf(0xa4, 0x61, 0x6e, 0x61, 0x2e, 0x6a, 0x70, 0x67)))
        assertEquals("ñoño.txt", decodeLenientZipName(bytesOf(0xa4, 0x6f, 0xa4, 0x6f, 0x2e, 0x74, 0x78, 0x74)))
        assertEquals("über.txt", decodeLenientZipName(bytesOf(0x81, 0x62, 0x65, 0x72, 0x2e, 0x74, 0x78, 0x74)))
    }

    @Test
    fun aRareChineseCharacterIsStillChineseWhenCp437ReadsItAsSigns() {
        // GBK 龘 (0xFD 0x93) is a rare character, and CP437 reads it as "²ô": not a Western word.
        assertEquals("龘.jpg", decodeLenientZipName(bytesOf(0xfd, 0x93, 0x2e, 0x6a, 0x70, 0x67)))
    }

    @Test
    fun commonChineseNamesInGbkAndBig5AreStillRead() {
        // GBK
        assertEquals("第1话 起.jpg", decodeLenientZipName(bytesOf(0xb5, 0xda, 0x31, 0xbb, 0xb0, 0x20, 0xc6, 0xf0, 0x2e, 0x6a, 0x70, 0x67)))
        assertEquals("漫画/第01卷/001.jpg", decodeLenientZipName(bytesOf(0xc2, 0xfe, 0xbb, 0xad, 0x2f, 0xb5, 0xda, 0x30, 0x31, 0xbe, 0xed, 0x2f, 0x30, 0x30, 0x31, 0x2e, 0x6a, 0x70, 0x67)))
        assertEquals("纏.jpg", decodeLenientZipName(bytesOf(0xc0, 0x70, 0x2e, 0x6a, 0x70, 0x67)))
        // Big5: names whose CP437 reading is made of accented letters and signs, and ones that are one ideograph.
        assertEquals("漫畫/第01卷/001.jpg", decodeLenientZipName(bytesOf(0xba, 0xa9, 0xb5, 0x65, 0x2f, 0xb2, 0xc4, 0x30, 0x31, 0xa8, 0xf7, 0x2f, 0x30, 0x30, 0x31, 0x2e, 0x6a, 0x70, 0x67)))
        assertEquals("歡迎光臨.txt", decodeLenientZipName(bytesOf(0xc5, 0x77, 0xaa, 0xef, 0xa5, 0xfa, 0xc1, 0x7b, 0x2e, 0x74, 0x78, 0x74)))
        assertEquals("一.txt", decodeLenientZipName(bytesOf(0xa4, 0x40, 0x2e, 0x74, 0x78, 0x74)))
        assertEquals("人人文庫.txt", decodeLenientZipName(bytesOf(0xa4, 0x48, 0xa4, 0x48, 0xa4, 0xe5, 0xae, 0x77, 0x2e, 0x74, 0x78, 0x74)))
    }

    @Test
    fun theUserCanReadTheNamesAsAnotherCodePage() {
        val shiftJis = bytesOf(0x93, 0xfa, 0x96, 0x7b, 0x8c, 0xea, 0x2e, 0x74, 0x78, 0x74)
        // Guessed: not Chinese, so CP437 signs. Told: Shift_JIS.
        assertEquals("日本語.txt", decodeLenientZipName(shiftJis, ZipNameEncoding.SHIFT_JIS))
        assertEquals(false, decodeLenientZipName(shiftJis).contains('日'))
        // A Big5 name read as GBK because the user said so, as CP437 on request, and as UTF-8 (the signs of the replacement character) on request.
        val big5 = bytesOf(0xc5, 0x77, 0xaa, 0xef, 0xa5, 0xfa, 0xc1, 0x7b, 0x2e, 0x74, 0x78, 0x74)
        assertEquals("歡迎光臨.txt", decodeLenientZipName(big5, ZipNameEncoding.BIG5))
        assertEquals(false, decodeLenientZipName(big5, ZipNameEncoding.GBK).contains('歡'))
        assertEquals("├wªïÑ·├{.txt".length, decodeLenientZipName(big5, ZipNameEncoding.CP437).length)
        assertEquals(true, decodeLenientZipName(big5, ZipNameEncoding.UTF_8).contains('\ufffd'))
        // A name that is not valid in the encoding asked for is read as it would be guessed (Shift_JIS has no 0xFF).
        assertEquals(decodeLenientZipName(bytesOf(0x81, 0x62, 0xff)), decodeLenientZipName(bytesOf(0x81, 0x62, 0xff), ZipNameEncoding.SHIFT_JIS))
        // UTF-8 stays UTF-8 when the header says so, whatever the user chose; a plain ASCII name is the same in all.
        assertEquals("書庫.txt", decodeLenientZipName("書庫.txt".encodeToByteArray(), ZipNameEncoding.GBK, utf8Flagged = true))
        assertEquals("a.txt", decodeLenientZipName("a.txt".encodeToByteArray(), ZipNameEncoding.SHIFT_JIS))
    }

    @Test
    fun theArchiveTellsWhenItsNamesNeededACodePageAndTheChoiceReachesItsEntries() {
        val shiftJis = bytesOf(0x93, 0xfa, 0x96, 0x7b, 0x8c, 0xea, 0x2e, 0x74, 0x78, 0x74)
        val archive = storedZip(listOf(Triple(shiftJis, ByteArray(0), text)))
        val guessed = open(archive)
        assertEquals(true, guessed.legacyNames)
        val chosen = ZipBookArchive.open(ByteArrayEpubArchiveSource(archive), limits, ZipNameEncoding.SHIFT_JIS)
        assertEquals("日本語.txt", chosen.entries.single().path)
        assertEquals(true, chosen.legacyNames)
        // UTF-8 names and plain ASCII ones need none.
        assertEquals(false, open(buildZip(listOf(ZipFixtureEntry("書庫/第一本.txt", text), ZipFixtureEntry("ascii.txt", text))).bytes).legacyNames)
        assertEquals(true, guessed.guessedNames)
    }

    @Test
    fun aNonAsciiNameWithoutTheUtf8FlagIsOfferedForAnotherCodePageEvenWhereItsBytesAreValidUtf8() {
        // CP437 names whose bytes happen to be valid UTF-8 (no flag): read as UTF-8 by the guess, but the archive never said so.
        val unflagged = open(storedZip(listOf(Triple("書庫.txt".encodeToByteArray(), ByteArray(0), text))))
        assertEquals("書庫.txt", unflagged.entries.single().path)
        assertEquals(true, unflagged.legacyNames)
        assertEquals(true, unflagged.entries.single().legacyName)
        assertEquals(false, unflagged.guessedNames, "valid UTF-8 is almost surely UTF-8: no summary for it")
        // Plain ASCII needs nothing.
        assertEquals(false, open(storedZip(listOf(Triple("ascii.txt".encodeToByteArray(), ByteArray(0), text)))).legacyNames)
    }
}
