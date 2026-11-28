package dev.shinsou.kmp.local

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.shinsou.kmp.content.ContentFoundationRuntime
import dev.shinsou.kmp.content.acquisition.BoundedEpubArchiveExtractor
import dev.shinsou.kmp.content.transaction.ContentSyncMode
import dev.shinsou.kmp.contract.ImportedDocument
import dev.shinsou.kmp.contract.LocalBatchImportLog
import dev.shinsou.kmp.contract.LocalImportSkipReason
import dev.shinsou.kmp.contract.LocalWorkProgress
import dev.shinsou.kmp.contract.LocalWorkReporter
import dev.shinsou.kmp.contract.LocalWorkReporterContext
import dev.shinsou.kmp.data.ShinsouRepository
import dev.shinsou.kmp.domain.model.AcquisitionOrigin
import dev.shinsou.kmp.files.DesktopAppFileSystem
import java.io.ByteArrayOutputStream
import java.nio.charset.Charset
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext

/**
 * docs/architecture/0011 section 8: a ZIP with books is unpacked into one title per TXT and EPUB, a ZIP of pictures is still a comic, and a
 * batch of files imports as one work in which a book that fails does not stop the others. The archives are built here from synthetic text.
 */
class LocalZipBooksImportTest {
    private class Env(val manager: LocalContentManager, val repository: ShinsouRepository, val root: Path, val foundation: ContentFoundationRuntime)

    private suspend fun <T> withEnv(block: suspend (Env) -> T): T {
        val root = Files.createTempDirectory("shinsou-zip-books")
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

    private suspend fun Env.batch(vararg documents: ImportedDocument, log: LocalBatchImportLog = LocalBatchImportLog()): LocalBatchImportLog {
        manager.importLocalBatch(documents.toList(), log)
        return log
    }

    @Test
    fun aZipOfBooksImportsEachTxtAndEpubAtAnyDepthAndLeavesTheJunk() = runTest {
        withEnv { env ->
            val archive = zip(
                "書庫/卷一/第一本.txt" to novel(1).encodeToByteArray(),
                "書庫/卷二/深處/第二本.TXT" to novel(2).encodeToByteArray(),
                "書庫/外傳.epub" to epub("外傳", 3),
                "desktop.ini" to "[.ShellClassInfo]".encodeToByteArray(),
                "__MACOSX/書庫/卷一/._第一本.txt" to byteArrayOf(0, 5, 22, 7),
                "書庫/.DS_Store" to byteArrayOf(0, 0, 0, 1),
                "書庫/Thumbs.db" to byteArrayOf(1, 2, 3),
                "書庫/封面.jpg" to byteArrayOf(1, 2, 3, 4),
                "書庫/說明.docx" to byteArrayOf(9, 9, 9),
                "書庫/備份.zip" to zip("x.txt" to "x".encodeToByteArray()),
                "書庫/空檔案.txt" to ByteArray(0),
                "../evil.txt" to novel(9).encodeToByteArray(),
                "/absolute.txt" to novel(10).encodeToByteArray(),
            )
            val log = env.batch(ImportedDocument("Drive 匯出.zip", archive))

            assertEquals(listOf("外傳", "第一本", "第二本").sorted(), log.imported.map { it.title }.sorted())
            assertEquals(emptyList(), log.failed.map { it.name to it.error.message })
            assertEquals(3, log.total)
            assertEquals(
                setOf("Drive 匯出.zip › 書庫/說明.docx" to LocalImportSkipReason.UNSUPPORTED_TYPE, "Drive 匯出.zip › 書庫/備份.zip" to LocalImportSkipReason.NESTED_ARCHIVE),
                log.skipped.map { it.name to it.reason }.toSet(),
            )
            assertEquals(3, env.repository.library().size)
            // A TXT is cut by the chapters found, without anybody being asked; an EPUB has a chapter per document.
            val first = log.imported.first { it.title == "第一本" }
            assertTrue(env.repository.currentSnapshot.chapters.count { it.mangaId == first.mangaId } > 1)
            // The scratch files of the unpacked books are gone, and nothing was written beside the import.
            assertEquals(emptyList(), env.root.resolve("content-blobs/import-scratch").toFile().listFiles().orEmpty().toList())
            assertFalse(Files.exists(env.root.resolveSibling("evil.txt")))
            assertFalse(Files.exists(env.root.resolve("evil.txt")))
        }
    }

    @Test
    fun theBooksOfABatchAreReportedAsBookIOfN() = runTest {
        withEnv { env ->
            val seen = mutableListOf<LocalWorkProgress>()
            val reporter = LocalWorkReporter { seen += it }
            val archive = zip("a/一.txt" to novel(1).encodeToByteArray(), "b/二.txt" to novel(2).encodeToByteArray())
            withContext(LocalWorkReporterContext(reporter)) {
                env.batch(ImportedDocument("兩本.zip", archive), ImportedDocument("三.txt", novel(3).encodeToByteArray()))
            }
            val stamped = seen.filter { it.batchTotal > 0 }
            assertEquals(setOf(1, 2, 3), stamped.map { it.batchIndex }.toSet())
            assertEquals(setOf(3), stamped.map { it.batchTotal }.toSet())
            // Files in the natural order of their names, a ZIP's books in the order of theirs.
            assertEquals("三.txt", stamped.first { it.batchIndex == 1 }.batchName)
            assertEquals("兩本.zip › a/一.txt", stamped.first { it.batchIndex == 2 }.batchName)
            assertEquals("兩本.zip › b/二.txt", stamped.first { it.batchIndex == 3 }.batchName)
        }
    }

    @Test
    fun aZipOfOnlyPicturesIsStillOneComicAndANoteNextToItsPagesDoesNotMakeItABook() = runTest {
        withEnv { env ->
            val pages = arrayOf("p/1.jpg" to byteArrayOf(1), "p/2.jpg" to byteArrayOf(2), "p/10.jpg" to byteArrayOf(10))
            val plain = env.batch(ImportedDocument("Volume 1.zip", zip(*pages)))
            val withNote = env.batch(ImportedDocument("Volume 2.zip", zip("q/7.jpg" to byteArrayOf(7), "q/8.jpg" to byteArrayOf(8), "q/9.jpg" to byteArrayOf(9), "readme.txt" to "from the scanlator".encodeToByteArray())))

            assertEquals(listOf(3), plain.imported.map { it.pageCount })
            assertEquals(listOf(3), withNote.imported.map { it.pageCount })
            assertEquals(emptyList(), (plain.failed + withNote.failed).map { it.name })
            assertEquals(listOf("Volume 1", "Volume 2"), (plain.imported + withNote.imported).map { it.title }.sorted())
        }
    }

    @Test
    fun aZipWithBooksAndPicturesImportsTheBooksAndIgnoresThePictures() = runTest {
        withEnv { env ->
            val archive = zip(
                "cover.jpg" to byteArrayOf(1),
                "illustration-1.png" to byteArrayOf(2),
                "illustration-2.png" to byteArrayOf(3),
                "illustration-3.png" to byteArrayOf(4),
                "story.txt" to novel(4, chapters = 40, paragraphs = 20).encodeToByteArray(),
            )
            val log = env.batch(ImportedDocument("illustrated.zip", archive))
            assertEquals(listOf("story"), log.imported.map { it.title })
            assertEquals(emptyList(), log.skipped)
        }
    }

    @Test
    fun aZipWithNothingToImportIsAFailureWithItsOwnReason() = runTest {
        withEnv { env ->
            val archive = zip("desktop.ini" to "x".encodeToByteArray(), "notes/計畫.docx" to byteArrayOf(1, 2), "backup.7z" to byteArrayOf(7))
            val log = env.batch(ImportedDocument("empty.zip", archive))

            assertEquals(emptyList(), log.imported)
            val failure = log.failed.single()
            assertEquals("empty.zip", failure.name)
            assertEquals(LocalImportFailureReason.ARCHIVE_NO_SUPPORTED_CONTENT, (failure.error as LocalContentImportException).reason)
            assertEquals(2, log.skipped.size)
        }
    }

    @Test
    fun oneBrokenFileDoesNotStopTheOthersAndTheLogTellsWhatHappenedToEach() = runTest {
        withEnv { env ->
            val log = env.batch(
                ImportedDocument("好一.txt", novel(1).encodeToByteArray()),
                ImportedDocument("壞掉.epub", "this is not an epub".encodeToByteArray()),
                ImportedDocument("不是壓縮檔.zip", "this is not a zip".encodeToByteArray()),
                ImportedDocument("好二.txt", novel(2).encodeToByteArray()),
                ImportedDocument("報告.docx", byteArrayOf(1)),
                ImportedDocument("好三.zip", zip("x/三.txt" to novel(3).encodeToByteArray(), "x/壞.epub" to "bad".encodeToByteArray())),
            )
            assertEquals(listOf("三", "好一", "好二"), log.imported.map { it.title }.sorted())
            assertEquals(setOf("壞掉.epub", "不是壓縮檔.zip", "好三.zip › x/壞.epub"), log.failed.map { it.name }.toSet())
            assertEquals(listOf("報告.docx" to LocalImportSkipReason.UNSUPPORTED_TYPE), log.skipped.map { it.name to it.reason })
            assertEquals(3, env.repository.library().size)
        }
    }

    @Test
    fun cancellingStopsTheRestAndKeepsTheBooksThatAreDone() = runTest {
        withEnv { env ->
            val log = LocalBatchImportLog()
            val archive = zip((1..4).map { "b/$it.txt" to novel(it).encodeToByteArray() })
            var job: Job? = null
            // The third book has begun: the user cancels, as the work tracker's cancel does.
            val reporter = LocalWorkReporter { progress -> if (progress.batchIndex == 3) job?.cancel() }
            job = launch(Dispatchers.Default) {
                withContext(LocalWorkReporterContext(reporter)) { env.manager.importLocalBatch(listOf(ImportedDocument("四本.zip", archive)), log) }
            }
            job.join()
            // Books 1 and 2 are done and stay; book 3 was taken back; book 4 never began.
            assertEquals(listOf("1", "2"), log.imported.map { it.title })
            assertEquals(2, env.repository.library().size)
            assertEquals(emptyList(), log.failed)
            assertEquals(emptyList(), env.root.resolve("content-blobs/import-scratch").toFile().listFiles().orEmpty().toList())
        }
    }

    @Test
    fun importingTheSameZipAgainFindsTheBooksAlreadyThereAndAddsNoSecondTitle() = runTest {
        withEnv { env ->
            val archive = zip("一.txt" to novel(1).encodeToByteArray(), "二.txt" to novel(2).encodeToByteArray())
            val first = env.batch(ImportedDocument("兩本.zip", archive))
            val second = env.batch(ImportedDocument("兩本.zip", archive))

            assertEquals(2, env.repository.library().size)
            assertEquals(first.imported.map { it.mangaId }.sorted(), second.imported.map { it.mangaId }.sorted())
            assertEquals(emptyList(), second.failed)
        }
    }

    @Test
    fun namesInTheCodePageOfTheArchiveAreRead() = runTest {
        withEnv { env ->
            val gbk = zip(Charset.forName("GBK"), "简体书/第一卷.txt" to novel(1).encodeToByteArray())
            val big5 = zip(Charset.forName("Big5"), "繁體書/第二卷.txt" to novel(2).encodeToByteArray())
            val cp437 = zip(Charset.forName("IBM437"), "café/déjà vu.txt" to novel(3).encodeToByteArray())
            val log = env.batch(ImportedDocument("gbk.zip", gbk), ImportedDocument("big5.zip", big5), ImportedDocument("cp437.zip", cp437))

            assertEquals(emptyList(), log.failed.map { it.name })
            assertEquals(listOf("déjà vu", "第一卷", "第二卷"), log.imported.map { it.title }.sorted())
        }
    }

    @Test
    fun anEncryptedEntryFailsItsBookOnly() = runTest {
        withEnv { env ->
            val archive = zip("好.txt" to novel(1).encodeToByteArray(), "加密.txt" to novel(2).encodeToByteArray())
            // Mark the second entry's flags as encrypted in both headers.
            val bytes = archive.copyOf()
            markEncrypted(bytes, "加密.txt")
            val log = env.batch(ImportedDocument("mixed.zip", bytes))

            assertEquals(listOf("好"), log.imported.map { it.title })
            val failure = log.failed.single()
            assertEquals("mixed.zip › 加密.txt", failure.name)
            assertEquals(LocalImportFailureReason.ARCHIVE_ENTRY_UNSUPPORTED, (failure.error as LocalContentImportException).reason)
        }
    }

    @Test
    fun anArchiveOverTheEntryLimitIsRefusedWithoutReadingAnyEntry() = runTest {
        withEnv { env ->
            val archive = zip((0..MAX_ARCHIVE_ENTRIES).map { "f/$it.txt" to byteArrayOf(65) })
            val log = env.batch(ImportedDocument("many.zip", archive))
            assertEquals(emptyList(), log.imported)
            assertEquals(LocalImportFailureReason.FILE_TOO_LARGE, (log.failed.single().error as LocalContentImportException).reason)
        }
    }

    @Test
    fun aSingleZipStillImportsAsACbzWhenPickedOnItsOwnThroughTheOldPath() = runTest {
        withEnv { env ->
            val result = env.manager.importLocalDocuments(listOf(ImportedDocument("Volume.zip", zip("a.jpg" to byteArrayOf(1), "b.jpg" to byteArrayOf(2))))).single()
            assertEquals(2, result.pageCount)
        }
    }

    @Test
    fun cancellingBetweenTheEndOfTheUnpackAndTheHandoffLeavesNeitherFileNorOpenSession() = runTest {
        withEnv { env ->
            val scratch = checkNotNull(env.foundation.importScratch)
            val document = ImportedDocument("兩本.zip", zip("一.txt" to novel(1).encodeToByteArray()))
            val zip = openZipBooks(document, checkpoint = {})
            val entry = zip.entries.single()
            var job: Job? = null
            var unpackedFile: List<String> = emptyList()
            job = launch(Dispatchers.Default) {
                unpackedOffCaller(Dispatchers.Default) {
                    unpackZipBook(zip, entry, scratch, checkpoint = {}).also {
                        // The book is unpacked and the session is open: the cancellation comes now, before the value is returned to the caller.
                        unpackedFile = env.root.resolve("content-blobs/import-scratch").toFile().listFiles().orEmpty().map { file -> file.name }.filter { it.endsWith(".tmp") } // beside the session's lock file
                        job?.cancel()
                    }
                }
            }
            job.join()
            document.close()
            assertTrue(job.isCancelled)
            assertEquals(1, unpackedFile.size, "the file was there when the cancellation came")
            assertEquals(emptyList(), env.root.resolve("content-blobs/import-scratch").toFile().listFiles().orEmpty().toList())
            assertFalse(scratch.inUse, "the session is released, so sweeping is not held off")
            assertEquals(0, scratch.sweepStale())
        }
    }

    @Test
    fun aComicZipTakesItsPicturesAndLeavesAnUnsafeOrHiddenSideFileInsteadOfFailingOnIt() = runTest {
        withEnv { env ->
            val archive = zip(
                "p/1.jpg" to byteArrayOf(1), "p/2.jpg" to byteArrayOf(2), "p/10.jpg" to byteArrayOf(10),
                "../evil.png" to byteArrayOf(9), "/abs.png" to byteArrayOf(8), "p/._1.jpg" to byteArrayOf(7), "__MACOSX/p/2.jpg" to byteArrayOf(6),
                "p/Thumbs.db" to byteArrayOf(5), "nested.zip" to zip("x.jpg" to byteArrayOf(4)), "p/notes.docx" to byteArrayOf(3),
            )
            val log = env.batch(ImportedDocument("Volume.zip", archive), ImportedDocument("Other.cbz", archive))

            assertEquals(emptyList(), log.failed.map { it.name + ": " + it.error.message })
            assertEquals(listOf(3, 3), log.imported.map { it.pageCount })
            // What is told is what a user would look for (a nested archive and a document), not the junk.
            assertEquals(
                setOf("Other.cbz › nested.zip" to LocalImportSkipReason.NESTED_ARCHIVE, "Other.cbz › p/notes.docx" to LocalImportSkipReason.UNSUPPORTED_TYPE,
                    "Volume.zip › nested.zip" to LocalImportSkipReason.NESTED_ARCHIVE, "Volume.zip › p/notes.docx" to LocalImportSkipReason.UNSUPPORTED_TYPE),
                log.skipped.map { it.name to it.reason }.toSet(),
            )
        }
    }

    @Test
    fun aPictureOfAComicThatIsAtFaultIsSkippedWithItsReasonAndTheOthersStay() = runTest {
        withEnv { env ->
            val archive = zip("a/1.jpg" to byteArrayOf(1), "a/2.jpg" to byteArrayOf(2), "a/3.jpg" to byteArrayOf(3), "a/4.jpg" to byteArrayOf(4))
            markSymlink(archive, "a/2.jpg")
            val log = env.batch(ImportedDocument("Volume.zip", archive))
            assertEquals(emptyList(), log.failed.map { it.name })
            assertEquals(listOf(3), log.imported.map { it.pageCount })
            assertEquals(listOf("Volume.zip › a/2.jpg" to LocalImportSkipReason.INVALID_ENTRY), log.skipped.map { it.name to it.reason })
        }
    }

    @Test
    fun aFewPicturesWithAShortTextAreNotSilentlyLosingTheText() = runTest {
        withEnv { env ->
            val note = novel(6, chapters = 1, paragraphs = 40).encodeToByteArray() // some 7 KB: a note, but not a credit line
            val comic = env.batch(ImportedDocument("Volume.zip", zip("1.jpg" to byteArrayOf(1), "2.jpg" to byteArrayOf(2), "3.jpg" to byteArrayOf(3), "譯者的話.txt" to note, "readme.txt" to "credit".encodeToByteArray())))
            // Three pictures and a note: the comic; the note that is more than a credit line is told as skipped, the credit line is not.
            assertEquals(listOf(3), comic.imported.map { it.pageCount })
            assertEquals(listOf("Volume.zip › 譯者的話.txt" to LocalImportSkipReason.NOTE_TEXT), comic.skipped.map { it.name to it.reason })

            // Two pictures (a cover and an illustration) and a short story: the story is the book, and the pictures are what lies beside it.
            val story = env.batch(ImportedDocument("Story.zip", zip("cover.jpg" to byteArrayOf(1), "art.png" to byteArrayOf(2), "短篇.txt" to novel(5, chapters = 2, paragraphs = 3).encodeToByteArray())))
            assertEquals(listOf("短篇"), story.imported.map { it.title })
            assertEquals(emptyList(), story.skipped)
        }
    }

    @Test
    fun twoInputsThatAreTheSameBookAreOneTitleAndTheSecondIsToldAsAlreadyImported() = runTest {
        withEnv { env ->
            val book = novel(1).encodeToByteArray()
            val log = env.batch(
                ImportedDocument("一.txt", book),
                ImportedDocument("副本.txt", book),
                ImportedDocument("兩者.zip", zip("x/一.txt" to book, "y/二.txt" to novel(2).encodeToByteArray())),
            )
            assertEquals(2, log.imported.size, "the titles that came to be: the book once, and the other book")
            assertEquals(2, env.repository.library().size)
            assertEquals(setOf("副本.txt", "兩者.zip › x/一.txt"), log.skipped.map { it.name }.toSet())
            assertEquals(setOf(LocalImportSkipReason.DUPLICATE), log.skipped.map { it.reason }.toSet())
            assertEquals(emptyList(), log.failed)
        }
    }

    @Test
    fun aSymbolicLinkAndAPathTheArchiveHasTwiceFailTheirOwnBooksWithTheirOwnReasonsAndTheOthersImport() = runTest {
        withEnv { env ->
            val archive = zip(
                "好.txt" to novel(1).encodeToByteArray(),
                "連結.txt" to "好.txt".encodeToByteArray(),
                "重名甲.txt" to novel(2).encodeToByteArray(),
                "重名乙.txt" to novel(3).encodeToByteArray(),
                "另一本好.txt" to novel(4).encodeToByteArray(),
            )
            markSymlink(archive, "連結.txt")
            renameEntry(archive, from = "重名乙.txt", to = "重名甲.txt")
            val log = env.batch(ImportedDocument("壞檔.zip", archive))

            assertEquals(listOf("另一本好", "好"), log.imported.map { it.title }.sorted())
            assertEquals(
                listOf(
                    "壞檔.zip › 連結.txt" to LocalImportFailureReason.ARCHIVE_ENTRY_SYMLINK,
                    "壞檔.zip › 重名甲.txt" to LocalImportFailureReason.ARCHIVE_ENTRY_DUPLICATE,
                    "壞檔.zip › 重名甲.txt" to LocalImportFailureReason.ARCHIVE_ENTRY_DUPLICATE,
                ),
                log.failed.map { it.name to (it.error as LocalContentImportException).reason }.sortedBy { it.first },
            )
            assertEquals(2, env.repository.library().size)
        }
    }

    @Test
    fun anEntryWhoseLocalHeaderDisagreesWithTheDirectoryFailsAloneAndTheOthersImport() = runTest {
        withEnv { env ->
            val archive = zip("甲.txt" to novel(1).encodeToByteArray(), "乙.txt" to novel(2).encodeToByteArray(), "丙.txt" to novel(3).encodeToByteArray())
            // The checksum in the local header of 乙 is not the directory's.
            patchLocalHeader(archive, "乙.txt", fieldOffset = 14) { archive[it] = (archive[it].toInt() xor 0x55).toByte() }
            val log = env.batch(ImportedDocument("三本.zip", archive))
            assertEquals(listOf("丙", "甲"), log.imported.map { it.title }.sorted())
            val failure = log.failed.single()
            assertEquals("三本.zip › 乙.txt", failure.name)
            assertEquals(LocalImportFailureReason.ARCHIVE_ENTRY_CORRUPT, (failure.error as LocalContentImportException).reason)
        }
    }

    @Test
    fun aBookInABatchThatWasImportedAsRichTextBeforeIsReusedAndNoSecondTitleIsMade() = runTest {
        withEnv { env ->
            val epub = epub("外傳", 3, chapters = 4)
            // Imported alone, with the user choosing the default chapters: the rich text of the book.
            val alone = env.manager.importLocalDocuments(
                listOf(ImportedDocument("外傳.epub", epub)),
                chooseTextSplit = { question -> TextSplitEditor(question).view().plan().toLocalTextSplitChoice() },
            ).single()
            assertEquals(1, env.repository.library().size)
            assertEquals(listOf(AcquisitionOrigin.LocalText), env.foundation.publications.all().map { it.acquisitions.single().origin }, "the rich text of the book")

            // The same file again in a ZIP (a batch asks nobody, and by default imports an EPUB in its layout): it is the book that is there.
            val viaZip = env.batch(ImportedDocument("書庫.zip", zip("外傳.epub" to epub, "新書.epub" to epub("新書", 4, chapters = 2))))
            assertEquals(emptyList(), viaZip.failed)
            assertEquals(2, env.repository.library().size, "the old book once, and the new one")
            assertEquals(alone.mangaId, viaZip.imported.first { it.title == alone.title }.mangaId)
            // The same file picked directly in a batch is that book, too.
            val direct = env.batch(ImportedDocument("外傳.epub", epub), ImportedDocument("別本.txt", novel(8).encodeToByteArray()))
            assertEquals(3, env.repository.library().size)
            assertEquals(alone.mangaId, direct.imported.first { it.title == alone.title }.mangaId)
        }
    }

    private fun markEncrypted(archive: ByteArray, entryName: String) {
        val name = entryName.encodeToByteArray()
        fun matchAt(index: Int) = name.indices.all { archive[index + it] == name[it] }
        for (index in 0 until archive.size - name.size) {
            if (!matchAt(index)) continue
            // Local header: the name is 30 bytes after its signature, the flags 6; central: 46 and 8.
            val local = archive[index - 30] == 0x50.toByte() && archive[index - 29] == 0x4b.toByte() && archive[index - 28] == 3.toByte()
            val central = index >= 46 && archive[index - 46] == 0x50.toByte() && archive[index - 45] == 0x4b.toByte() && archive[index - 44] == 1.toByte()
            if (local) archive[index - 30 + 6] = (archive[index - 30 + 6].toInt() or 1).toByte()
            if (central) archive[index - 46 + 8] = (archive[index - 46 + 8].toInt() or 1).toByte()
        }
    }

    @Test
    fun aTxtImportedAloneWithAPlanOfTheUsersOwnIsTheSameTitleWhenAZipHoldsItAgain() = runTest {
        withEnv { env ->
            val book = novel(1).encodeToByteArray()
            // The user takes a chapter out of the cut the detector proposes.
            val alone = env.manager.importLocalDocuments(
                listOf(ImportedDocument("一.txt", book)),
                chooseTextSplit = { question ->
                    val editor = TextSplitEditor(question)
                    editor.view(editor.view().withChecked(2, false)).plan().toLocalTextSplitChoice()
                },
            ).single()
            val chaptersAlone = env.repository.currentSnapshot.chapters.count { it.mangaId == alone.mangaId }
            assertEquals(1, env.repository.library().size)

            val log = env.batch(ImportedDocument("書庫.zip", zip("x/一.txt" to book, "x/二.txt" to novel(2).encodeToByteArray())))

            assertEquals(emptyList(), log.failed)
            assertEquals(2, env.repository.library().size, "the book once, and the other book")
            assertEquals(alone.mangaId, log.imported.first { it.title == alone.title }.mangaId)
            assertEquals(chaptersAlone, env.repository.currentSnapshot.chapters.count { it.mangaId == alone.mangaId }, "the plan the user chose is kept")
            assertEquals(2, log.imported.size)
        }
    }

    /** Marks the entry as a Unix symbolic link in its central record (made on Unix, file type "link" in the external attributes). */
    private fun markSymlink(archive: ByteArray, entryName: String) {
        patchCentralRecord(archive, entryName) { central ->
            archive[central + 5] = 3 // version made by: host Unix
            val attributes = 0xA1FF0000L
            for (index in 0 until 4) archive[central + 38 + index] = (attributes shr (8 * index)).toByte()
        }
    }

    /** Gives the entry another name of the same length in its local header and its central record (so that the archive has a path twice). */
    private fun renameEntry(archive: ByteArray, from: String, to: String) {
        val old = from.encodeToByteArray()
        val new = to.encodeToByteArray()
        require(old.size == new.size)
        for (index in 0 until archive.size - old.size) {
            if (old.indices.all { archive[index + it] == old[it] }) new.copyInto(archive, index)
        }
    }

    private fun patchCentralRecord(archive: ByteArray, entryName: String, patch: (central: Int) -> Unit) {
        val name = entryName.encodeToByteArray()
        for (index in 0 until archive.size - name.size - 46) {
            val central = archive[index] == 0x50.toByte() && archive[index + 1] == 0x4b.toByte() && archive[index + 2] == 1.toByte() && archive[index + 3] == 2.toByte()
            if (central && name.indices.all { archive[index + 46 + it] == name[it] }) patch(index)
        }
    }

    /** Runs [patch] on the byte at [fieldOffset] of the local header of the entry. */
    private fun patchLocalHeader(archive: ByteArray, entryName: String, fieldOffset: Int, patch: (index: Int) -> Unit) {
        val name = entryName.encodeToByteArray()
        for (index in 0 until archive.size - name.size - 30) {
            val local = archive[index] == 0x50.toByte() && archive[index + 1] == 0x4b.toByte() && archive[index + 2] == 3.toByte() && archive[index + 3] == 4.toByte()
            if (local && name.indices.all { archive[index + 30 + it] == name[it] }) patch(index + fieldOffset)
        }
    }

    companion object {
        /** Chinese text of a few chapters, deterministic and not very compressible (an archive of it has a plausible ratio). */
        fun novel(seed: Int, chapters: Int = 6, paragraphs: Int = 8): String {
            val random = Random(seed)
            return buildString {
                repeat(chapters) { chapter ->
                    append("第").append(chapter + 1).append("章 標題").append(seed).append('-').append(chapter + 1).append("\n\n")
                    repeat(paragraphs) {
                        repeat(60) { append((0x4E00 + random.nextInt(3000)).toChar()) }
                        append("。\n\n")
                    }
                }
            }
        }

        fun zip(vararg entries: Pair<String, ByteArray>): ByteArray = zip(Charsets.UTF_8, *entries)

        fun zip(entries: List<Pair<String, ByteArray>>): ByteArray = zip(Charsets.UTF_8, *entries.toTypedArray())

        fun zip(charset: Charset, vararg entries: Pair<String, ByteArray>): ByteArray {
            val output = ByteArrayOutputStream()
            ZipOutputStream(output, charset).use { zip ->
                entries.forEach { (name, contents) ->
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(contents)
                    zip.closeEntry()
                }
            }
            return output.toByteArray()
        }

        /** A small EPUB 2 of [chapters] chapters, its identifier made from [seed]. */
        fun epub(title: String, seed: Int, chapters: Int = 3): ByteArray {
            val output = ByteArrayOutputStream()
            ZipOutputStream(output).use { zip ->
                fun put(name: String, text: String, stored: Boolean = false) {
                    val bytes = text.encodeToByteArray()
                    val entry = ZipEntry(name)
                    if (stored) {
                        entry.method = ZipEntry.STORED
                        entry.size = bytes.size.toLong()
                        entry.compressedSize = bytes.size.toLong()
                        entry.crc = CRC32().also { it.update(bytes) }.value
                    }
                    zip.putNextEntry(entry)
                    zip.write(bytes)
                    zip.closeEntry()
                }
                put("mimetype", "application/epub+zip", stored = true)
                put(
                    "META-INF/container.xml",
                    """<?xml version="1.0"?><container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles></container>""",
                )
                val random = Random(seed)
                val items = (1..chapters).joinToString("") { """<item id="c$it" href="c$it.xhtml" media-type="application/xhtml+xml"/>""" }
                val spine = (1..chapters).joinToString("") { """<itemref idref="c$it"/>""" }
                val points = (1..chapters).joinToString("") {
                    """<navPoint id="n$it" playOrder="$it"><navLabel><text>第$it 章</text></navLabel><content src="c$it.xhtml"/></navPoint>"""
                }
                put(
                    "OEBPS/content.opf",
                    """<?xml version="1.0" encoding="utf-8"?><package xmlns="http://www.idpf.org/2007/opf" unique-identifier="id" version="2.0"><metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>$title</dc:title><dc:language>zh</dc:language><dc:identifier id="id">urn:uuid:zip-book-$seed</dc:identifier></metadata><manifest><item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>$items</manifest><spine toc="ncx">$spine</spine></package>""",
                )
                put(
                    "OEBPS/toc.ncx",
                    """<?xml version="1.0" encoding="utf-8"?><ncx xmlns="http://www.daisy.org/z3986/2005/ncx/" version="2005-1"><head><meta name="dtb:uid" content="zip-book-$seed"/></head><docTitle><text>$title</text></docTitle><navMap>$points</navMap></ncx>""",
                )
                (1..chapters).forEach { chapter ->
                    val text = (0 until 6).joinToString("") { "<p>${(0 until 50).map { (0x4E00 + random.nextInt(3000)).toChar() }.joinToString("")}</p>" }
                    put(
                        "OEBPS/c$chapter.xhtml",
                        """<?xml version="1.0" encoding="utf-8"?><html xmlns="http://www.w3.org/1999/xhtml"><head><title>$chapter</title></head><body><h1>第$chapter 章</h1>$text</body></html>""",
                    )
                }
            }
            return output.toByteArray()
        }
    }
}
