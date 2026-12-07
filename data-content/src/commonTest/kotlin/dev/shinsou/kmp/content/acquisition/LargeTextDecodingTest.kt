package dev.shinsou.kmp.content.acquisition

import dev.shinsou.kmp.content.blob.ImportScratchDirectory
import dev.shinsou.kmp.contract.ImportedDocument
import dev.shinsou.kmp.crypto.Sha256
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import okio.FileSystem
import okio.Path.Companion.toPath

/**
 * Large text, passes 1 and 2 against the in-memory decoder (docs/architecture/0011 section 3.3):
 * whatever [decodeTextSource] makes of a file, reading it through a window, a chunk of bytes at a
 * time, must make the same: the same outcome (candidates, previews, confidence), the same text,
 * the same errors. These run on every platform, the iOS simulator included, where the legacy
 * readings are decoded by `NSString` a piece at a time.
 */
class LargeTextDecodingTest {
    private class NamedCorpus(val name: String, val bytes: ByteArray)

    private val corpora: List<NamedCorpus> by lazy {
        val han = LargeTextCorpus.hanText(600)
        val hanWithoutAstral = LargeTextCorpus.hanText(400, withSupplementary = false)
        val longAsciiThenGbk = LargeTextCorpus.ascii("x".repeat(3000) + "\n") + LargeTextCorpus.gbkAlsoUtf8
        listOf(
            NamedCorpus("ascii", LargeTextCorpus.ascii("hello\r\nworld\rline\nend")),
            NamedCorpus("ascii crlf only", LargeTextCorpus.ascii("a\r\nb\r\n")),
            NamedCorpus("ascii cr then lf split by chunks", LargeTextCorpus.ascii("a\r\n\r\n\r\rb\n\n")),
            NamedCorpus("utf-8 han", han.encodeToByteArray()),
            NamedCorpus("utf-8 han without supplementary", hanWithoutAstral.encodeToByteArray()),
            NamedCorpus("utf-8 bom han", LargeTextCorpus.withUtf8Bom(han.encodeToByteArray())),
            NamedCorpus("utf-16le bom han", LargeTextCorpus.utf16(han, littleEndian = true, withByteOrderMark = true)),
            NamedCorpus("utf-16be bom han", LargeTextCorpus.utf16(han, littleEndian = false, withByteOrderMark = true)),
            NamedCorpus("gb18030 han", LargeTextCorpus.gb18030Lines(700)),
            NamedCorpus("big5 han", LargeTextCorpus.big5Lines(700)),
            NamedCorpus("gbk also valid utf-8", LargeTextCorpus.gbkAlsoUtf8),
            NamedCorpus("long ascii then gbk also valid utf-8", longAsciiThenGbk),
            NamedCorpus("ascii then gb18030 han", LargeTextCorpus.ascii("title\r\n") + LargeTextCorpus.gb18030Lines(300, seed = 9)),
            NamedCorpus("invalid everywhere", byteArrayOf(0xff.toByte(), 0xff.toByte(), 0x80.toByte(), 0x00)),
            NamedCorpus("nul", LargeTextCorpus.ascii("a") + byteArrayOf(0) + LargeTextCorpus.ascii("b")),
            NamedCorpus(
                "lone surrogate utf-16le",
                byteArrayOf(0xff.toByte(), 0xfe.toByte(), 0x41, 0x00, 0x00, 0xd8.toByte(), 0x42, 0x00),
            ),
            NamedCorpus("odd utf-16", byteArrayOf(0xff.toByte(), 0xfe.toByte(), 0x41, 0x00, 0x42)),
            NamedCorpus("utf-32le bom", byteArrayOf(0xff.toByte(), 0xfe.toByte(), 0x00, 0x00, 0x41, 0x00, 0x00, 0x00)),
            NamedCorpus("truncated utf-8", LargeTextCorpus.ascii("ab") + byteArrayOf(0xe4.toByte(), 0xb8.toByte())),
            NamedCorpus("truncated gb18030 pair", LargeTextCorpus.ascii("ab") + byteArrayOf(0xd0.toByte())),
            NamedCorpus("gb18030 four-byte cut", LargeTextCorpus.ascii("ab") + LargeTextCorpus.gbSupplementary(7) + LargeTextCorpus.ascii("\n")),
        )
    }

    private val chunkSizes = listOf(1, 2, 3, 4, 5, 7, 13, 64, 1000)

    private fun legacy(bytes: ByteArray, hint: TextEncodingHint, every: Boolean): Result<TextDecodingOutcome> =
        try {
            Result.success(if (every) decodeTextSourceOfferingEveryReading(bytes) else decodeTextSource(bytes, hint))
        } catch (failure: IllegalArgumentException) {
            Result.failure(failure)
        }

    private fun large(scan: LargeTextScan, hint: TextEncodingHint, every: Boolean): Result<LargeTextOutcome> =
        try {
            Result.success(if (every) scan.outcomeOfferingEveryReading() else scan.outcome(hint))
        } catch (failure: IllegalArgumentException) {
            Result.failure(failure)
        }

    private fun assertSameOutcome(expected: Result<TextDecodingOutcome>, actual: Result<LargeTextOutcome>, label: String) {
        assertEquals(expected.isSuccess, actual.isSuccess, "$label: success ($expected / $actual)")
        if (expected.isFailure) {
            assertEquals(expected.exceptionOrNull()?.message, actual.exceptionOrNull()?.message, "$label: the reason")
            return
        }
        val legacyOutcome = expected.getOrThrow()
        val largeOutcome = actual.getOrThrow()
        assertEquals(legacyOutcome.decoded.sourceEncoding, largeOutcome.decoded.encoding, "$label: encoding")
        assertEquals(legacyOutcome.decoded.hadByteOrderMark, largeOutcome.decoded.hadByteOrderMark, "$label: byte-order mark")
        assertEquals(legacyOutcome.decoded.text.length.toLong(), largeOutcome.decoded.charCount, "$label: length")
        assertEquals(legacyOutcome.decoded.text.encodeToByteArray().size.toLong(), largeOutcome.decoded.canonicalUtf8Bytes, "$label: UTF-8 size")
        val legacyReadings = (legacyOutcome as? TextDecodingOutcome.Legacy)
        val largeReadings = largeOutcome.legacy
        assertEquals(legacyReadings != null, largeReadings != null, "$label: has legacy readings")
        if (legacyReadings != null && largeReadings != null) {
            assertEquals(legacyReadings.candidates, largeReadings.candidates, "$label: candidates")
            assertEquals(legacyReadings.confident, largeReadings.confident, "$label: confident")
            assertEquals(legacyReadings.recommended, largeReadings.recommended, "$label: recommended")
        }
    }

    @Test
    fun theOutcomeIsTheLegacyOutcomeForEveryFileHintAndChunkSize() {
        val hints = listOf(TextEncodingHint.AUTO, TextEncodingHint.UTF_8, TextEncodingHint.GB18030, TextEncodingHint.BIG5)
        for (corpus in corpora) {
            for (chunk in chunkSizes + listOf(corpus.bytes.size)) {
                val scan = scanLargeText(ImportedDocument("a.txt", corpus.bytes).source, {}, {}, chunk)
                for (hint in hints) {
                    assertSameOutcome(legacy(corpus.bytes, hint, false), large(scan, hint, false), "${corpus.name} / $hint / chunk $chunk")
                }
                assertSameOutcome(
                    legacy(corpus.bytes, TextEncodingHint.AUTO, true),
                    large(scan, TextEncodingHint.AUTO, true),
                    "${corpus.name} / every reading / chunk $chunk",
                )
            }
        }
    }

    @Test
    fun theDigestIsTheDigestOfTheBytes() {
        for (corpus in corpora.filter { it.name.contains("han") || it.name.startsWith("ascii") }) {
            val scan = scanLargeText(ImportedDocument("a.txt", corpus.bytes).source, {}, {}, 5)
            assertEquals(Sha256.hex(corpus.bytes), scan.sha256Hex, corpus.name)
            assertEquals(corpus.bytes.size.toLong(), scan.byteSize)
        }
    }

    @Test
    fun theReadingThatIsDecodedIsTheOutcomesAndRoutesBySize() {
        for (corpus in corpora) {
            val scan = scanLargeText(ImportedDocument("a.txt", corpus.bytes).source, {}, {}, 11)
            for (hint in listOf(TextEncodingHint.AUTO, TextEncodingHint.UTF_8, TextEncodingHint.GB18030, TextEncodingHint.BIG5)) {
                val outcome = large(scan, hint, false)
                val decoded = scan.decodedReading(hint)
                assertEquals(outcome.getOrNull()?.decoded?.encoding, decoded?.encoding, "${corpus.name} / $hint")
            }
        }
    }

    @Test
    fun decodingToScratchGivesTheTextTheSizeAndTheDigestOfTheCanonicalText() {
        withScratch { scratch ->
            for (corpus in corpora) {
                val outcome = legacy(corpus.bytes, TextEncodingHint.AUTO, false).getOrNull() ?: continue
                for (chunk in chunkSizes) {
                    val scan = scanLargeText(ImportedDocument("a.txt", corpus.bytes).source, {}, {}, chunk)
                    scratch.openSession().let { session ->
                        val decoded = scan.decodeToScratch(outcome.decoded.sourceEncoding, session)
                        val expected = outcome.decoded.text
                        assertEquals(expected.length, decoded.charCount, "${corpus.name} / chunk $chunk: length")
                        assertEquals(expected, decoded.text.substring(0, decoded.text.length), "${corpus.name} / chunk $chunk: text")
                        assertEquals(expected.encodeToByteArray().size.toLong(), decoded.canonicalUtf8Bytes, "${corpus.name}: size")
                        assertEquals(Sha256.hex(expected.encodeToByteArray()), decoded.canonicalSha256Hex, "${corpus.name}: digest")
                        decoded.close()
                        session.close()
                    }
                }
            }
        }
    }

    @Test
    fun aCarriageReturnAndItsLineFeedInDifferentChunksAreOneLineEnd() {
        withScratch { scratch ->
            val bytes = LargeTextCorpus.ascii("a\r\nb\rc\r\r\nd\r\n\r\ne\r")
            for (chunk in 1..bytes.size) {
                val scan = scanLargeText(ImportedDocument("a.txt", bytes).source, {}, {}, chunk)
                val session = scratch.openSession()
                val decoded = scan.decodeToScratch(SourceTextEncoding.UTF_8, session)
                assertEquals("a\nb\nc\n\nd\n\ne\n", decoded.text.substring(0, decoded.text.length), "chunk $chunk")
                decoded.close()
                session.close()
            }
        }
    }

    @Test
    fun aByteOrderMarkAndMultibyteSequencesCutByChunksDecodeLikeTheWhole() {
        withScratch { scratch ->
            val text = LargeTextCorpus.hanText(50)
            val inputs = listOf(
                LargeTextCorpus.withUtf8Bom(text.encodeToByteArray()) to SourceTextEncoding.UTF_8,
                LargeTextCorpus.utf16(text, littleEndian = true, withByteOrderMark = true) to SourceTextEncoding.UTF_16_LE,
                LargeTextCorpus.utf16(text, littleEndian = false, withByteOrderMark = true) to SourceTextEncoding.UTF_16_BE,
            )
            for ((bytes, encoding) in inputs) {
                for (chunk in 1..9) {
                    val scan = scanLargeText(ImportedDocument("a.txt", bytes).source, {}, {}, chunk)
                    val reading = scan.reading(encoding)
                    assertTrue(reading.valid, "$encoding chunk $chunk")
                    assertTrue(reading.hadByteOrderMark)
                    val session = scratch.openSession()
                    val decoded = scan.decodeToScratch(encoding, session)
                    val whole = StrictTextDecoder.decode(bytes).text
                    assertEquals(whole, decoded.text.substring(0, decoded.text.length), "$encoding chunk $chunk")
                    decoded.close()
                    session.close()
                }
            }
        }
    }

    @Test
    fun aTextBeyondWhatAStringHoldsIsRefusedClearly() {
        // The count is checked against the reading's own length, which a test can only fake with the real thing: use a reading that is too long.
        val scan = scanLargeText(ImportedDocument("a.txt", LargeTextCorpus.ascii("abc")).source, {}, {}, 2)
        val reading = scan.reading(SourceTextEncoding.UTF_8)
        val tooLong = LargeTextReading(
            reading.encoding, false, true, null, Int.MAX_VALUE.toLong() + 1, Int.MAX_VALUE.toLong() + 1, "", "", 0,
        )
        val refusing = LargeTextScan(
            3, scan.sha256Hex, ImportedDocument("a.txt", LargeTextCorpus.ascii("abc")).source, tooLong, tooLong, tooLong,
            hasUnicodeByteOrderMark = false, utf32ByteOrderMark = false, bomEncoding = null, cancellationCheckpoint = {}, chunkBytes = 2,
        )
        withScratch { scratch ->
            val session = scratch.openSession()
            val failure = assertFailsWith<IllegalArgumentException> { refusing.decodeToScratch(SourceTextEncoding.UTF_8, session) }
            assertTrue(failure.message.orEmpty().contains("more than"), failure.message)
            session.close()
        }
    }

    @Test
    fun aFileChangedBetweenThePassesIsRefused() {
        val original = LargeTextCorpus.ascii("abcdef")
        val scan = scanLargeText(ImportedDocument("a.txt", original).source, {}, {}, 2)
        val changed = LargeTextScan(
            6, scan.sha256Hex, ImportedDocument("a.txt", LargeTextCorpus.ascii("abcdeg")).source,
            scan.reading(SourceTextEncoding.UTF_8), scan.reading(SourceTextEncoding.GB18030), scan.reading(SourceTextEncoding.BIG5),
            hasUnicodeByteOrderMark = false, utf32ByteOrderMark = false, bomEncoding = null, cancellationCheckpoint = {}, chunkBytes = 2,
        )
        withScratch { scratch ->
            val session = scratch.openSession()
            assertFailsWith<IllegalStateException> { changed.decodeToScratch(SourceTextEncoding.UTF_8, session) }
            session.close()
        }
    }

    @Test
    fun aFileWithNoValidReadingStopsEarlyAndHasNoDigest() {
        val bytes = byteArrayOf(0xff.toByte(), 0xff.toByte()) + ByteArray(100)
        var read = 0L
        val scan = scanLargeText(ImportedDocument("a.txt", bytes).source, {}, { read = it }, 4)
        assertTrue(read < bytes.size, "the scan stopped before the end")
        assertFailsWith<IllegalStateException> { scan.sha256Hex }
        assertNull(scan.decodedReading())
        assertFailsWith<IllegalArgumentException> { scan.outcome() }
    }

    @Test
    fun theFirstDifferenceFarFromTheStartGivesThePreviewFromThere() {
        // 700,000 equal characters then the readings differ: the lockstep reads many chunks level, and the
        // previews begin a little before the first difference, as the whole-text rule says.
        val bytes = LargeTextCorpus.ascii("x".repeat(700_000) + "\n") + LargeTextCorpus.gbkAlsoUtf8
        val scan = scanLargeText(ImportedDocument("a.txt", bytes).source, {}, {}, 64 * 1024)
        assertSameOutcome(legacy(bytes, TextEncodingHint.AUTO, false), large(scan, TextEncodingHint.AUTO, false), "far difference")
        assertSameOutcome(legacy(bytes, TextEncodingHint.AUTO, true), large(scan, TextEncodingHint.AUTO, true), "far difference, every reading")
        val candidates = assertNotNull(scan.outcomeOfferingEveryReading().legacy).candidates
        assertTrue(candidates.all { it.preview.startsWith("…") }, candidates.toString())
    }

    @Test
    fun readingsThatFallFarApartWithoutDifferingCountAsDifferingWhereTheyAre() {
        val reading = scanLargeText(ImportedDocument("a.txt", LargeTextCorpus.ascii("a")).source, {}, {}, 1).reading(SourceTextEncoding.UTF_8)
        // One reading gives a character per byte, the other one per two bytes, both of the same letter: level at first, then ever further apart.
        val bytes = LargeTextCorpus.ascii("a".repeat(5000))
        val result = compareReadings(
            source = ImportedDocument("a.txt", bytes).source,
            readings = listOf(reading, reading),
            newDecoder = { RateDecoder(if (seen++ == 0) 1 else 2) },
            wantPreviews = false,
            cancellationCheckpoint = {},
            maxLagChars = 200,
            chunkBytes = 100,
        )
        assertTrue(!result.equal)
        assertTrue(result.differsAt in 1..5000, "${result.differsAt}")
    }

    private var seen = 0

    private class RateDecoder(private val bytesPerChar: Int) : TextChunkDecoder {
        override val failure: String? = null
        private var pending = 0
        override fun feed(bytes: ByteArray, offset: Int, length: Int, last: Boolean, out: StringBuilder): Boolean {
            pending += length
            while (pending >= bytesPerChar) {
                out.append('a')
                pending -= bytesPerChar
            }
            return true
        }
    }

    private fun withScratch(block: (ImportScratchDirectory) -> Unit) {
        val directory = FileSystem.SYSTEM_TEMPORARY_DIRECTORY.resolve("shinsou-large-text-${Random.nextLong().toULong()}".toPath())
        try {
            block(ImportScratchDirectory(directory.toString()))
        } finally {
            FileSystem.SYSTEM.deleteRecursively(directory, mustExist = false)
        }
    }
}
