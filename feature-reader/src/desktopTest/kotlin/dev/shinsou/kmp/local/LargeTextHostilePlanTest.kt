package dev.shinsou.kmp.local

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.shinsou.kmp.content.ContentFoundationRuntime
import dev.shinsou.kmp.content.acquisition.LARGE_TEXT_RULES_VERSION
import dev.shinsou.kmp.content.acquisition.LocalAcquisitionTarget
import dev.shinsou.kmp.content.acquisition.PagedText
import dev.shinsou.kmp.content.acquisition.SourceTextEncoding
import dev.shinsou.kmp.content.acquisition.SyncedLocalSource
import dev.shinsou.kmp.content.acquisition.TEXT_OUTLINE_DETECTOR_VERSION
import dev.shinsou.kmp.content.acquisition.TextAcquisitionService
import dev.shinsou.kmp.content.acquisition.TextSplitChapter
import dev.shinsou.kmp.content.acquisition.TextSplitChapterKind
import dev.shinsou.kmp.content.acquisition.TextSplitPlan
import dev.shinsou.kmp.content.blob.ImportScratchDirectory
import dev.shinsou.kmp.content.transaction.ContentSyncMode
import dev.shinsou.kmp.domain.model.PublicationKey
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * Round 5 #3: a plan another device sent (a peer's, so not to be trusted) that puts most of a huge text into one chapter must be refused before the chapter is
 * read into memory, not after: in the heap of a phone (`SHINSOU_PERF_HEAP=128m`) a chapter of the text read whole is more than the heap. The text is synthetic
 * (48 million characters of one-letter lines, written to the scratch file without ever being a string), the plans are made up.
 */
class LargeTextHostilePlanTest {
    private val length = 48_000_000
    private val version = LARGE_TEXT_RULES_VERSION * 1000 + TEXT_OUTLINE_DETECTOR_VERSION

    private fun hostile() = TextSplitPlan(
        version,
        listOf(TextSplitChapter(0, "one", TextSplitChapterKind.HEADING), TextSplitChapter(length - 2, "two", TextSplitChapterKind.HEADING)),
    )

    private fun honest() = TextSplitPlan(
        version,
        (0 until 24).map { TextSplitChapter(it * 2_000_000, "chapter ${it + 1}", TextSplitChapterKind.HEADING) },
    )

    private fun withText(block: (PagedText, java.nio.file.Path) -> Unit) {
        val directory = Files.createTempDirectory("shinsou-hostile-plan")
        try {
            val scratch = ImportScratchDirectory(directory.resolve("scratch").toString())
            val session = scratch.openSession()
            val path = session.newFile()
            session.fileSystem.write(path) {
                // 'a' and a line break, repeated: every even offset starts a line.
                val buffer = ByteArray(64 * 1024)
                var index = 0
                while (index < length) {
                    val count = minOf(buffer.size / 2, length - index)
                    for (offset in 0 until count) {
                        val code = if ((index + offset) % 2 == 0) 'a'.code else '\n'.code
                        buffer[offset * 2] = code.toByte()
                        buffer[offset * 2 + 1] = (code shr 8).toByte()
                    }
                    write(buffer, 0, count * 2)
                    index += count
                }
            }
            PagedText.open(session.fileSystem, path, length).use { text -> block(text, directory) }
            session.close()
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    private fun sourceOf(plan: TextSplitPlan) =
        SyncedLocalSource(PublicationKey("22222222-2222-4222-8222-222222222222"), null, plan.canonicalJson(), plan.digest())

    @Test
    fun aPeersPlanWithAChapterOverTheLimitIsNotUsedAndAnHonestOneIs() {
        withText { text, _ ->
            val refused = sourceOf(hostile()).plannedBy(text, {}, largeText = true) { null }
            assertNull(refused, "a chapter of 48 MB is not what a plan from another device may make")
            val used = sourceOf(honest()).plannedBy(text, {}, largeText = true) { null }
            assertNotNull(used, "chapters of 4 MB are")
        }
    }

    @Test
    fun theLimitOfAChapterIsCheckedBeforeTheChapterIsReadIntoMemory() {
        withText { text, directory ->
            val driver = JdbcSqliteDriver("jdbc:sqlite:${directory.resolve("db.sqlite").toAbsolutePath()}")
            try {
                val foundation = ContentFoundationRuntime(driver, directory.resolve("blobs").toString(), syncModeProvider = { ContentSyncMode.V2_ACTIVE })
                val plan = hostile()
                val target = LocalAcquisitionTarget(
                    publicationKey = PublicationKey("33333333-3333-4333-8333-333333333333"),
                    publicationTitle = "Hostile",
                    stableImportId = plan.largeImportId("local-plain_text:sha256:hostile"),
                    unitTitle = "Hostile",
                    contentRevision = 0,
                    acquiredAtEpochMillis = 1,
                )
                // In 128 MB, reading the chapter first would end in an OutOfMemoryError, not in this refusal.
                assertFailsWith<IllegalArgumentException> {
                    TextAcquisitionService(foundation.blobStore).acquireLargeSplit(target, text, SourceTextEncoding.UTF_8, false, plan)
                }
            } finally {
                driver.close()
            }
        }
    }
}
