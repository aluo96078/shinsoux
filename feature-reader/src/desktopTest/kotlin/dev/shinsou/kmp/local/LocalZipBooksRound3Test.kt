package dev.shinsou.kmp.local

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.shinsou.kmp.content.ContentFoundationRuntime
import dev.shinsou.kmp.content.acquisition.BoundedEpubArchiveExtractor
import dev.shinsou.kmp.content.transaction.ContentSyncMode
import dev.shinsou.kmp.contract.ImportedDocument
import dev.shinsou.kmp.contract.LocalBatchImportLog
import dev.shinsou.kmp.contract.LocalImportSkipReason
import dev.shinsou.kmp.contract.ZipNameEncoding
import dev.shinsou.kmp.data.ShinsouRepository
import dev.shinsou.kmp.files.DesktopAppFileSystem
import java.nio.charset.Charset
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/**
 * Review round 3 (docs/reports/0013 section 9.F): the code page of the names of a ZIP or CBZ is offered whenever the archive does not say it is UTF-8,
 * the retry with another code page keeps resolving to the same book, and what is let go of quietly next to the pictures of a comic is only a readme.
 */
class LocalZipBooksRound3Test {
    private class Env(val manager: LocalContentManager, val repository: ShinsouRepository, val root: Path, val foundation: ContentFoundationRuntime)

    private suspend fun <T> withEnv(block: suspend (Env) -> T): T {
        val root = Files.createTempDirectory("shinsou-zip-round2")
        val driver = JdbcSqliteDriver("jdbc:sqlite:${root.resolve("content.sqlite").toAbsolutePath()}")
        try {
            val foundation = ContentFoundationRuntime(
                driver,
                contentBlobDirectoryPath = root.resolve("content-blobs").toString(),
                syncModeProvider = { ContentSyncMode.V2_ACTIVE },
            )
            val repository = ShinsouRepository()
            val manager = LocalContentManager(
                repository,
                DesktopAppFileSystem(root.resolve("files")),
                contentFoundation = foundation,
                epubArchiveExtractor = BoundedEpubArchiveExtractor(),
                chapterNaming = LocalChapterNaming(beginning = { "開頭" }, part = { "第${it}部分" }),
            )
            return block(Env(manager, repository, root, foundation))
        } finally {
            driver.close()
            root.toFile().deleteRecursively()
        }
    }

    private val pictures = arrayOf("1.jpg" to byteArrayOf(1), "2.jpg" to byteArrayOf(2), "3.jpg" to byteArrayOf(3))

    private suspend fun Env.batch(vararg documents: ImportedDocument, nameEncoding: ZipNameEncoding = ZipNameEncoding.AUTO): LocalBatchImportLog {
        val log = LocalBatchImportLog()
        manager.importLocalBatch(documents.toList(), log, zipNameEncoding = nameEncoding)
        return log
    }

    private fun shiftJisCbz(): ByteArray = LocalZipBooksImportTest.zip(
        Charset.forName("windows-31j"),
        "日本語/1.jpg" to byteArrayOf(1, 1),
        "日本語/2.jpg" to byteArrayOf(2, 1),
        "日本語/3.jpg" to byteArrayOf(3, 1),
    )

    /** Names whose bytes are valid UTF-8 and that carry no UTF-8 flag (a tool that wrote UTF-8 without saying so, or CP437 that happens to be valid UTF-8). */
    private fun unflaggedUtf8Cbz(): ByteArray = LocalZipBooksImportTest.zip(
        Charsets.ISO_8859_1,
        *listOf("書/1.jpg", "書/2.jpg", "書/3.jpg").mapIndexed { index, name -> String(name.encodeToByteArray(), Charsets.ISO_8859_1) to byteArrayOf((index + 1).toByte(), 1) }.toTypedArray(),
    )

    @Test
    fun aSingleCbzIsABatchAndOffersTheCodePageWhenItsNamesAreGuessed() = runTest {
        withEnv { env ->
            val log = env.batch(ImportedDocument("sjis.cbz", shiftJisCbz()))
            assertEquals(1, log.imported.size)
            assertTrue(log.legacyNames)
            assertTrue(log.guessedNames, "a real code page was guessed: the summary is shown instead of opening the book")
        }
    }

    @Test
    fun namesThatAreValidUtf8ButNotFlaggedAreStillOffered() = runTest {
        withEnv { env ->
            val log = env.batch(ImportedDocument("u.cbz", unflaggedUtf8Cbz()), ImportedDocument("v.zip", LocalZipBooksImportTest.zip(*pictures)))
            assertTrue(log.legacyNames, "no UTF-8 flag: the code page is a guess whatever the bytes are")
            assertEquals(false, log.guessedNames)
        }
    }

    @Test
    fun theSameCbzReadAsAnotherCodePageIsTheSameBook() = runTest {
        // Depends on the raw-archive identity of a CBZ (review round 3 item 2): its names as the archive spells them, not as they were decoded.
        withEnv { env ->
            val archive = shiftJisCbz()
            val first = env.batch(ImportedDocument("sjis.cbz", archive))
            assertEquals(1, first.imported.size)
            assertEquals(1, env.repository.library().size)
            val retried = env.batch(ImportedDocument("sjis.cbz", archive), nameEncoding = ZipNameEncoding.SHIFT_JIS)
            assertEquals(emptyList(), retried.failed.map { it.name })
            assertEquals(1, env.repository.library().size, "the retry with the chosen code page is the book that is there, not a second one")
            assertEquals(1, env.foundation.publications.all().size)
        }
    }

    @Test
    fun theSameZipComicReadAsAnotherCodePageIsTheSameBook() = runTest {
        withEnv { env ->
            val archive = shiftJisCbz() // as a .zip it is a comic of its pictures
            env.batch(ImportedDocument("sjis.zip", archive))
            env.batch(ImportedDocument("sjis.zip", archive), nameEncoding = ZipNameEncoding.SHIFT_JIS)
            assertEquals(1, env.repository.library().size)
        }
    }

    // L3: only a readme is let go quietly

    @Test
    fun aTextWhoseNameJustContainsTheWordForReadmeIsStillToldAndNeverSkippedSilently() = runTest {
        withEnv { env ->
            val log = env.batch(ImportedDocument("Volume.zip", LocalZipBooksImportTest.zip(*pictures, "愛的說明書.txt" to "短篇".encodeToByteArray(), "說明.txt" to "how".encodeToByteArray())))
            assertEquals(listOf("Volume.zip › 愛的說明書.txt" to LocalImportSkipReason.NOTE_TEXT), log.skipped.map { it.name to it.reason })
        }
        fun entry(name: String) = openZipBooks(ImportedDocument("x.zip", LocalZipBooksImportTest.zip(name to "hello".encodeToByteArray())), checkpoint = {}).entries.single()
        listOf("README.txt", "readme2.txt", "Read Me.txt", "說明.txt", "说明.txt", "使用說明.txt", "NFO.txt", "info 1.txt", "License.txt", "版權.txt", "readme_first.txt")
            .forEach { assertTrue(isReadmeName(entry(it)), it) }
        listOf("愛的說明書.txt", "汉化组说明.txt", "說明書的故事.txt", "my-info-story.txt", "about the author.txt", "短篇.txt", "credits roll.txt")
            .forEach { assertEquals(false, isReadmeName(entry(it)), it) }
    }

    // ---- Round 4, finding 10: what a CBZ leaves out of its comic is told ----

    @Test
    fun aCbzTellsTheTxtAndTheEpubItLeavesOutAndLetsAReadmeGoQuietly() = runTest {
        withEnv { env ->
            val archive = LocalZipBooksImportTest.zip(
                "1.jpg" to byteArrayOf(1), "story.txt" to "短篇".encodeToByteArray(), "readme.txt" to "by someone".encodeToByteArray(),
                "extra/book.epub" to byteArrayOf(5), "nested.zip" to byteArrayOf(6),
            )
            val log = env.batch(ImportedDocument("one.cbz", archive))
            assertEquals(1, log.imported.size, "the comic is imported")
            assertEquals(
                setOf(
                    "one.cbz › story.txt" to LocalImportSkipReason.NOTE_TEXT,
                    "one.cbz › extra/book.epub" to LocalImportSkipReason.NESTED_ARCHIVE,
                    "one.cbz › nested.zip" to LocalImportSkipReason.NESTED_ARCHIVE,
                ),
                log.skipped.map { it.name to it.reason }.toSet(),
            )
        }
    }
}
