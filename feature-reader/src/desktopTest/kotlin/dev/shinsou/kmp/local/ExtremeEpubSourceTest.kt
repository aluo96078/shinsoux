package dev.shinsou.kmp.local

import dev.shinsou.kmp.content.acquisition.BoundedEpubArchiveExtractor
import dev.shinsou.kmp.content.acquisition.EpubArchiveLimits
import dev.shinsou.kmp.content.acquisition.EpubArchiveSource
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * docs/architecture/0012 stage T0: the extreme source is a real archive (the JDK's reader and the project's own agree on every
 * entry), is the same bytes whatever the chunks it is read in, and puts the entry count, the central directory and the
 * compression ratio exactly where the limits of the archive reader are (the E4 and E6 boundaries of the plan).
 */
class ExtremeEpubSourceTest {
    private class Reader(val source: ExtremeEpubSource) : EpubArchiveSource {
        override val byteSize: Long get() = source.byteSize
        override fun read(offset: Long, byteCount: Int): ByteArray = source.read(offset, byteCount)
    }

    private fun readAll(source: ExtremeEpubSource, chunk: Int): ByteArray {
        val out = ByteArray(Math.toIntExact(source.byteSize))
        var offset = 0
        while (offset < out.size) {
            val count = minOf(chunk, out.size - offset)
            source.read(offset.toLong(), count).copyInto(out, offset)
            offset += count
        }
        return out
    }

    private fun rich(zip: ExtremeZip, kind: ExtremeDocKind = ExtremeDocKind.PROSE) = ExtremeEpubSpec(
        seed = 5,
        spineDocuments = 7,
        documentBytes = 30_000,
        documentKind = kind,
        documentMethod = ExtremeMethod.DEFLATE,
        metadataMethod = ExtremeMethod.DEFLATE,
        toc = ExtremeToc.Levels(listOf(2, 2, 2)),
        ncx = true,
        tocLabelBytes = 200,
        tocLabelStyle = ExtremeLabelStyle.HOSTILE,
        tocBrokenEvery = 5,
        tocDuplicateEvery = 4,
        pageListItems = 20,
        images = 3,
        imageBytes = 150_000,
        imageMethod = ExtremeMethod.DEFLATE,
        extraEntries = 4,
        zip = zip,
    )

    @Test
    fun theJdkReaderAndTheProjectReaderGiveTheSameEntriesInEveryZipForm() {
        ExtremeZip.entries.filter { it != ExtremeZip.AUTO }.forEach { zip ->
            val source = ExtremeEpubSource(rich(zip))
            val file = File.createTempFile("shinsou-extreme", ".epub")
            try {
                source.writeTo(file)
                assertEquals(source.byteSize, file.length())
                val project = BoundedEpubArchiveExtractor().extract(Reader(source), EpubArchiveLimits()).associateBy { it.path }
                ZipFile(file).use { jdk ->
                    val entries = jdk.entries().toList()
                    assertEquals(source.entryCount, entries.size, "$zip")
                    assertEquals(entries.map { it.name }.toSet(), project.keys, "$zip")
                    entries.forEach { entry ->
                        // The JDK reader checks the size and the CRC-32 of the entry as it reads to its end.
                        val expected = jdk.getInputStream(entry).use { it.readBytes() }
                        assertEquals(entry.size, expected.size.toLong(), "${entry.name} ($zip)")
                        val found = project.getValue(entry.name)
                        assertEquals(entry.size, found.byteSize, entry.name)
                        assertEquals(entry.compressedSize, found.compressedSizeBytes, entry.name)
                        assertContentEquals(expected, found.bytes, "${entry.name} ($zip)")
                    }
                    assertTrue(entries.any { it.method == ZipEntry.DEFLATED && it.name.endsWith(".xhtml") })
                    assertTrue(entries.any { it.method == ZipEntry.DEFLATED && it.name.endsWith(".png") && it.compressedSize > it.size })
                    assertEquals("application/epub+zip", jdk.getInputStream(jdk.getEntry("mimetype")).readBytes().decodeToString())
                }
                // A read at any offset is what the file has there.
                val bytes = file.readBytes()
                listOf(0L, 1L, 4_567L, bytes.size / 2L, bytes.size - 100L).forEach { offset ->
                    assertContentEquals(bytes.copyOfRange(offset.toInt(), offset.toInt() + 90), source.read(offset, 90), "$offset ($zip)")
                }
            } finally {
                file.delete()
            }
        }
    }

    @Test
    fun everyDocumentKindIsAWholeEntryOfTheDeclaredShape() {
        ExtremeDocKind.entries.forEach { kind ->
            val spec = ExtremeEpubSpec(spineDocuments = 2, documentBytes = 200_000, documentKind = kind, documentMethod = ExtremeMethod.DEFLATE)
            val source = ExtremeEpubSource(spec)
            val file = File.createTempFile("shinsou-extreme-kind", ".epub")
            try {
                source.writeTo(file)
                ZipFile(file).use { zip ->
                    val document = zip.getInputStream(zip.getEntry("OEBPS/Text/ch00000.xhtml")).readBytes()
                    assertTrue(document.size in 190_000..200_000, "$kind: ${document.size}")
                    val text = document.decodeToString()
                    assertTrue(text.startsWith("<html") && text.endsWith("</html>"), "$kind")
                    if (kind == ExtremeDocKind.SECTIONED) assertTrue("id=\"s000007\"" in text)
                    if (kind == ExtremeDocKind.DENSE) assertTrue(text.split("<span").size > document.size / 300)
                }
            } finally {
                file.delete()
            }
        }
    }

    @Test
    fun theBytesAreTheSameWhateverTheChunksAndTheSeedChangesThem() {
        val spec = rich(ExtremeZip.ZIP64_FULL)
        val whole = readAll(ExtremeEpubSource(spec), 1 shl 20)
        assertContentEquals(whole, readAll(ExtremeEpubSource(spec), 7_777))
        // Reading backwards over a compressed entry restarts its compressor and gives the same bytes.
        val source = ExtremeEpubSource(spec)
        val chunk = 3_001
        var offset = whole.size - chunk
        while (offset >= 0) {
            assertContentEquals(whole.copyOfRange(offset, offset + chunk), source.read(offset.toLong(), chunk), "at $offset")
            offset -= chunk * 7
        }
        assertNotEquals(whole.toList(), readAll(ExtremeEpubSource(spec.copy(seed = 6)), 1 shl 20).toList())
    }

    @Test
    fun aNavigationOfEveryShapeParsesAsMarkup() {
        val shapes = listOf(
            ExtremeToc.Flat(50),
            ExtremeToc.Levels(listOf(3, 2, 2, 2)),
            ExtremeToc.Chain(30),
        )
        shapes.forEach { toc ->
            val source = ExtremeEpubSource(ExtremeEpubSpec(spineDocuments = 9, toc = toc, ncx = true, nav = true, tocFragmentsInFirstDocument = toc is ExtremeToc.Flat, documentKind = ExtremeDocKind.SECTIONED, documentRecords = 40))
            val file = File.createTempFile("shinsou-extreme-toc", ".epub")
            try {
                source.writeTo(file)
                ZipFile(file).use { zip ->
                    listOf("OEBPS/nav.xhtml", "OEBPS/toc.ncx").forEach { name ->
                        val xml = zip.getInputStream(zip.getEntry(name)).readBytes()
                        javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(xml.inputStream())
                    }
                }
                val ordinals = Regex("""<li><a href""").findAll(String(ZipFile(file).use { it.getInputStream(it.getEntry("OEBPS/nav.xhtml")).readBytes() })).count()
                assertEquals(source.tocEntryCount, ordinals, "$toc")
            } finally {
                file.delete()
            }
        }
    }

    // ---- E4: the entry count and the central directory at the limit (default limits of the app) ----

    private fun extract(spec: ExtremeEpubSpec) = BoundedEpubArchiveExtractor().extract(Reader(ExtremeEpubSource(spec)), EpubArchiveLimits())

    private fun withEntries(total: Int, extra: ExtremeEpubSpec.() -> ExtremeEpubSpec = { this }): ExtremeEpubSpec {
        // mimetype, container, package, navigation and one document are the book; the rest are small files.
        val base = ExtremeEpubSpec(spineDocuments = 1, documentBytes = 2_000, extraEntries = total - 5)
        return base.extra()
    }

    @Test
    fun anArchiveOfExactlyOneHundredThousandEntriesIsTaken() {
        assertEquals(100_000, extract(withEntries(100_000)).size)
    }

    @Test
    fun anArchiveOfOneHundredThousandAndOneEntriesIsRefused() {
        val failure = assertFails { extract(withEntries(100_001)) }
        assertTrue("bounded, non-empty entry set" in failure.message.orEmpty(), failure.message)
    }

    @Test
    fun aCentralDirectoryOfExactlyEightMiBIsTakenAndOneByteMoreIsRefused() {
        val eight = 8L * 1024 * 1024
        assertEquals(1_000, extract(withEntries(1_000) { copy(centralDirectoryBytes = eight) }).size)
        val failure = assertFails { extract(withEntries(1_000) { copy(centralDirectoryBytes = eight + 1) }) }
        assertTrue("central directory exceeds" in failure.message.orEmpty(), failure.message)
    }

    @Test
    fun aHundredThousandLongNamesReachTheCentralDirectoryLimitBeforeTheEntryLimit() {
        // 100,000 entries whose names are about 55 characters: the entry count is allowed, the 8 MiB directory is not.
        val failure = assertFails { extract(withEntries(100_000) { copy(extraNamePadding = 40) }) }
        assertTrue("central directory exceeds" in failure.message.orEmpty(), failure.message)
    }

    // ---- E6: the compression ratio at the limit (200) ----

    @Test
    fun anEntryOfRatio199IsTakenAndOneOfRatio201IsRefused() {
        val taken = ExtremeEpubSource(ExtremeEpubSpec(spineDocuments = 1, ratioProbes = listOf(199.0)))
        val file = File.createTempFile("shinsou-extreme-ratio", ".epub")
        try {
            taken.writeTo(file)
            val ratio = ZipFile(file).use { zip -> zip.getEntry("OEBPS/Data/probe_0.dat").let { it.size.toDouble() / it.compressedSize } }
            assertTrue(ratio in 198.5..199.5, "declared ratio $ratio")
        } finally {
            file.delete()
        }
        val entries = BoundedEpubArchiveExtractor().extract(Reader(taken), EpubArchiveLimits())
        val probe = entries.single { it.path.endsWith("probe_0.dat") }
        assertEquals(probe.byteSize, probe.bytes.size.toLong(), "the entry really inflates to what it declares")

        val refused = ExtremeEpubSource(ExtremeEpubSpec(spineDocuments = 1, ratioProbes = listOf(201.0)))
        val failure = assertFails { BoundedEpubArchiveExtractor().extract(Reader(refused), EpubArchiveLimits()) }
        assertTrue("compression-ratio" in failure.message.orEmpty(), failure.message)
    }
}
