package dev.shinsou.kmp.local

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.shinsou.kmp.content.ContentFoundationRuntime
import dev.shinsou.kmp.content.acquisition.LargeTextRules
import dev.shinsou.kmp.content.acquisition.MAX_TEXT_SPLIT_CHAPTERS
import dev.shinsou.kmp.content.acquisition.SourceTextEncoding
import dev.shinsou.kmp.content.acquisition.largeTextSplit
import dev.shinsou.kmp.content.acquisition.utf8BytesOf
import dev.shinsou.kmp.content.acquisition.scanLargeText
import dev.shinsou.kmp.content.blob.ImportScratchDirectory
import dev.shinsou.kmp.content.transaction.ContentSyncMode
import dev.shinsou.kmp.contract.ImportedDocument
import dev.shinsou.kmp.data.ShinsouRepository
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * Stage S2 of docs/architecture/0011: passes 1 and 2 of a large TXT (the digest and readings, then the
 * decoded text in a scratch file) in the memory of a phone. `SHINSOU_PERF_LARGE=1` makes the text
 * `SHINSOU_PERF_LARGE_MIB` MiB (512 by default) of `SHINSOU_PERF_LARGE_ENCODING` (UTF8 or GB18030) and the test
 * JVM's heap is `SHINSOU_PERF_HEAP` (`96m` is the acceptance); without it the text is 3 MiB and the test only
 * keeps the harness honest. Times and the sampled heap peak are appended to `build/reports/0011-perf.txt`.
 */
class LargeTextDecodeMeasureTest {
    private val large = System.getProperty("shinsou.perf.large") == "true" || System.getenv("SHINSOU_PERF_LARGE") == "1"
    private val mib: Long = if (large) (System.getenv("SHINSOU_PERF_LARGE_MIB")?.toLongOrNull() ?: 512L) else 3L
    private val encoding = System.getenv("SHINSOU_PERF_LARGE_ENCODING")?.let { SyntheticTextEncoding.valueOf(it) } ?: SyntheticTextEncoding.UTF8

    @Test
    fun aLargeTextIsReadAndDecodedThroughAWindow() {
        val source = SyntheticTextSource(seed = 21, byteSize = mib * MIB, encoding = encoding, headingEvery = 8, crlf = true)
        val directory = Files.createTempDirectory("shinsou-large-decode")
        val report = PerfReport("Large TXT passes 1+2: $mib MiB, $encoding", REPORT_FILE)
        report.note("max heap: ${Runtime.getRuntime().maxMemory() / MIB} MB; large=$large")
        try {
            val scratch = ImportScratchDirectory(directory.resolve("scratch").toString())
            System.gc()
            report.resetPeak()
            var lastProgress = 0L
            val scan = report.step("pass 1: digest, readings, outcome") {
                scanLargeText(source, progress = { lastProgress = it }).also { it.outcome() }
            }
            assertEquals(source.byteSize, lastProgress)
            val outcome = scan.outcome()
            val reading = outcome.decoded
            report.note("reading: ${reading.encoding.canonicalName}, ${reading.charCount} chars, ${reading.canonicalUtf8Bytes} canonical bytes")
            val session = scratch.openSession()
            try {
                val decoded = report.step("pass 2: decode to the scratch file") { scan.decodeToScratch(reading.encoding, session) }
                assertEquals(reading.charCount.toInt(), decoded.charCount)
                assertEquals(reading.charCount * 2, Files.walk(directory.resolve("scratch")).use { files ->
                    files.filter { Files.isRegularFile(it) }.mapToLong { Files.size(it) }.sum()
                })
                assertTrue(!decoded.text.substring(0, minOf(2000, decoded.charCount)).contains('\r'), "line endings are normalized")
                report.note("canonical sha-256: ${decoded.canonicalSha256Hex}; file sha-256: ${scan.sha256Hex}")
                report.note("scratch file: ${reading.charCount * 2 / MIB} MB")
                decoded.close()
            } finally {
                session.close()
            }
            assertTrue(Files.walk(directory.resolve("scratch")).use { files -> files.noneMatch { Files.isRegularFile(it) } }, "the scratch file is deleted")
        } finally {
            report.finish()
            directory.toFile().deleteRecursively()
        }
        if (large && System.getenv("SHINSOU_PERF_HEAP") != null) {
            assertTrue(report.peakUsedBytes > 0)
        }
    }

    /**
     * Stage S3: pass 3 (outline and plan of the large-text rules) over the decoded text: with headings (more than the
     * outline can hold), without any, and one heading over the whole text (a single chapter of the file's size).
     */
    @Test
    fun theLargeTextRulesCutTheDecodedTextInTheMemoryOfAPhone() {
        val records = mib * MIB / 4096
        val variants = listOf("many headings" to 8, "no headings" to 0, "one chapter" to (records * 2).toInt())
        for ((name, headingEvery) in variants) {
            val source = SyntheticTextSource(seed = 23, byteSize = mib * MIB, encoding = encoding, headingEvery = headingEvery)
            val directory = Files.createTempDirectory("shinsou-large-plan")
            val report = PerfReport("Large TXT pass 3: $mib MiB, $encoding, $name", REPORT_FILE)
            try {
                val scratch = ImportScratchDirectory(directory.resolve("scratch").toString())
                val scan = scanLargeText(source)
                val session = scratch.openSession()
                try {
                    val decoded = scan.decodeToScratch(scan.outcome().decoded.encoding, session)
                    System.gc()
                    report.resetPeak()
                    val split = report.step("pass 3: outline and plan") { largeTextSplit(decoded.text) }
                    val starts = split.plan.chapters.map { it.startUtf16 } + decoded.charCount
                    val longest = report.step("chapter sizes") {
                        starts.zipWithNext().maxOf { (from, to) -> utf8BytesOf(decoded.text, from, to) }
                    }
                    report.note("${decoded.charCount} chars; outline entries ${split.outline.entries.size}; chapters ${split.plan.chapters.size}; longest chapter $longest bytes")
                    assertTrue(split.plan.chapters.size <= MAX_TEXT_SPLIT_CHAPTERS)
                    assertTrue(longest <= LargeTextRules.MAX_CHAPTER_UTF8_BYTES)
                    if (large) {
                        assertTrue(split.plan.chapters.size >= 2)
                        split.plan.validateAgainst(decoded.text)
                    }
                    decoded.close()
                } finally {
                    session.close()
                }
            } finally {
                report.finish()
                directory.toFile().deleteRecursively()
            }
        }
    }

    private companion object {
        const val MIB = 1024L * 1024L
        const val REPORT_FILE = "0011-perf.txt"
    }
}
