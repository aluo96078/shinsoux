package dev.shinsou.kmp.local

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.shinsou.kmp.content.ContentFoundationRuntime
import dev.shinsou.kmp.content.acquisition.LargeTextRules
import dev.shinsou.kmp.content.acquisition.LocalAcquisitionTarget
import dev.shinsou.kmp.content.acquisition.PagedText
import dev.shinsou.kmp.content.acquisition.SourceTextEncoding
import dev.shinsou.kmp.content.acquisition.TEXT_OUTLINE_DETECTOR_VERSION
import dev.shinsou.kmp.content.acquisition.TextAcquisitionService
import dev.shinsou.kmp.content.acquisition.TextSplitChapter
import dev.shinsou.kmp.content.acquisition.TextSplitChapterKind
import dev.shinsou.kmp.content.acquisition.TextSplitPlan
import dev.shinsou.kmp.content.acquisition.LARGE_TEXT_RULES_VERSION
import dev.shinsou.kmp.content.blob.ImportScratchDirectory
import dev.shinsou.kmp.content.transaction.ContentSyncMode
import dev.shinsou.kmp.domain.content.ContentRepresentation
import dev.shinsou.kmp.domain.model.PublicationKey
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Stage S5 of docs/architecture/0011: the worst single chapter of a large text, the longest it may be (8 MiB) with the most
 * lines and paragraphs a text of that size can have, is published in the heap of a phone (`SHINSOU_PERF_HEAP=96m`): no
 * list of lines or paragraphs is made, so the objects of a chapter do not grow with its line count.
 */
class LargeTextWorstChapterTest {
    private val chapterBytes = LargeTextRules.MAX_CHAPTER_UTF8_BYTES.toInt()

    @Test
    fun anEightMebibyteChapterOfTheMostLinesAndParagraphsIsPublishedInTheHeapOfAPhone() {
        // A chapter is [unit] repeated to 8 MiB of UTF-8, written to the scratch file without ever being a string.
        val cases = listOf(
            Triple("one character a line (one paragraph)", "a\n", 2),
            Triple("one character a paragraph", "a\n\n", 3),
            Triple("blank lines only", "\n", 1),
            Triple("one han character a paragraph", "字\n\n", 5),
            Triple("blank and spaced lines", " \n\t\nb\n", 6),
        )
        for ((name, unit, bytesPerUnit) in cases) {
            val length = chapterBytes / bytesPerUnit * unit.length
            val directory = Files.createTempDirectory("shinsou-worst-chapter")
            val driver = JdbcSqliteDriver("jdbc:sqlite:${directory.resolve("db.sqlite").toAbsolutePath()}")
            val report = PerfReport("Worst chapter: $name", "0011-perf.txt")
            try {
                val foundation = ContentFoundationRuntime(driver, directory.resolve("blobs").toString(), syncModeProvider = { ContentSyncMode.V2_ACTIVE })
                val scratch = ImportScratchDirectory(directory.resolve("scratch").toString())
                val session = scratch.openSession()
                val path = session.newFile()
                session.fileSystem.write(path) {
                    val buffer = ByteArray(64 * 1024)
                    var index = 0
                    while (index < length) {
                        val count = minOf(buffer.size / 2, length - index)
                        for (offset in 0 until count) {
                            val code = unit[(index + offset) % unit.length].code
                            buffer[offset * 2] = code.toByte()
                            buffer[offset * 2 + 1] = (code shr 8).toByte()
                        }
                        write(buffer, 0, count * 2)
                        index += count
                    }
                }
                val text = PagedText.open(session.fileSystem, path, length)
                val plan = TextSplitPlan(
                    detectorVersion = LARGE_TEXT_RULES_VERSION * 1000 + TEXT_OUTLINE_DETECTOR_VERSION,
                    chapters = listOf(TextSplitChapter(0, "Chapter", TextSplitChapterKind.HEADING)),
                )
                val base = "local-plain_text:sha256:worst-chapter"
                val target = LocalAcquisitionTarget(
                    publicationKey = PublicationKey("22222222-2222-4222-8222-222222222222"),
                    publicationTitle = "Worst",
                    stableImportId = plan.largeImportId(base),
                    unitTitle = "Worst",
                    contentRevision = 0,
                    acquiredAtEpochMillis = 1,
                )
                System.gc()
                report.resetPeak()
                val result = report.step("publish the chapter") {
                    TextAcquisitionService(foundation.blobStore).acquireLargeSplit(target, text, SourceTextEncoding.UTF_8, false, plan)
                }
                val representation = result.representations.single() as ContentRepresentation.PlainText
                report.note("$length chars, ${representation.blocks.size} blocks")
                assertEquals(length, representation.canonicalUtf16Length)
                assertTrue(representation.blocks.isNotEmpty() && representation.blocks.size <= dev.shinsou.kmp.domain.content.MAX_STORABLE_TEXT_BLOCKS)
                text.close()
                session.close()
            } finally {
                report.finish()
                driver.close()
                directory.toFile().deleteRecursively()
            }
        }
    }
}
