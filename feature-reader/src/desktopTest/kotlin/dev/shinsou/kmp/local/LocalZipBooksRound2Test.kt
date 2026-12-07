package dev.shinsou.kmp.local

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.shinsou.kmp.content.ContentFoundationRuntime
import dev.shinsou.kmp.content.acquisition.BoundedEpubArchiveExtractor
import dev.shinsou.kmp.content.acquisition.LocalImagePageSource
import dev.shinsou.kmp.content.transaction.ContentSyncMode
import dev.shinsou.kmp.contract.ImportedDocument
import dev.shinsou.kmp.contract.LocalBatchImportLog
import dev.shinsou.kmp.contract.LocalImportSkipReason
import dev.shinsou.kmp.contract.LocalTextEncoding
import dev.shinsou.kmp.contract.ZipNameEncoding
import dev.shinsou.kmp.data.ShinsouRepository
import dev.shinsou.kmp.domain.model.LocalPackageKind
import dev.shinsou.kmp.files.DesktopAppFileSystem
import okio.FileSystem
import okio.Path.Companion.toPath
import okio.buffer
import okio.openZip
import java.nio.charset.Charset
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/**
 * Review round 2 (docs/reports/0013 section 9.D): what is told of a TXT next to the pictures of a comic, the summary of a batch whose later book
 * replaced an earlier one, the names the user can have read as another code page, and the identity of a CBZ whose names are not UTF-8.
 */
class LocalZipBooksRound2Test {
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

    // L2: only a readme is let go quietly

    @Test
    fun aTextNextToThePicturesOfAComicIsSkippedQuietlyOnlyWhenItIsAShortReadme() = runTest {
        withEnv { env ->
            val short = "一個很短的故事。".repeat(20).encodeToByteArray() // some 0.5 KiB: a story, not a readme
            val log = env.batch(
                ImportedDocument("Volume.zip", LocalZipBooksImportTest.zip(*pictures, "短篇.txt" to short, "README.txt" to "credit".encodeToByteArray(), "使用说明.txt" to "how to read".encodeToByteArray())),
            )
            assertEquals(listOf(3), log.imported.map { it.pageCount })
            // The short story is told; the two readmes (of the names of a readme, a few lines each) are not.
            assertEquals(listOf("Volume.zip › 短篇.txt" to LocalImportSkipReason.NOTE_TEXT), log.skipped.map { it.name to it.reason })
        }
    }

    @Test
    fun aLongReadmeIsStillToldAndTheNamesOfReadmesAreTheOnesAUserWouldWrite() = runTest {
        withEnv { env ->
            val long = LocalZipBooksImportTest.novel(7, chapters = 1, paragraphs = 40).encodeToByteArray()
            val log = env.batch(ImportedDocument("Volume.zip", LocalZipBooksImportTest.zip(*pictures, "readme.txt" to long)))
            assertEquals(listOf("Volume.zip › readme.txt" to LocalImportSkipReason.NOTE_TEXT), log.skipped.map { it.name to it.reason })
        }
        val readmes = listOf("README.txt", "Read Me.txt", "readme_first.txt", "說明.txt", "使用说明.txt", "NFO.txt", "info.txt", "license.txt", "Credits.txt", "版权声明.txt", "必读.txt", "readme 2.txt")
        val notReadmes = listOf("短篇.txt", "第一章.txt", "story.txt", "我的日記.txt", "chapter1.txt", "愛的說明書.txt", "汉化组说明.txt")
        fun entry(name: String) = openZipBooks(ImportedDocument("x.zip", LocalZipBooksImportTest.zip(name to "hello".encodeToByteArray())), checkpoint = {}).entries.single()
        readmes.forEach { assertTrue(isReadmeName(entry(it)), it) }
        notReadmes.forEach { assertEquals(false, isReadmeName(entry(it)), it) }
    }

    // L2: the summary is what the library has

    @Test
    fun aLaterBookThatReplacesAnEarlierOneLeavesOneSuccessInTheSummary() = runTest {
        withEnv { env ->
            // The same bytes (valid UTF-8 and valid GBK) twice: the first is imported as UTF-8, the second is the same file read as GB18030, which replaces it.
            val bytes = "小说".toByteArray(Charset.forName("GBK"))
            val answers = ArrayDeque(listOf(LocalTextEncoding.UTF_8, LocalTextEncoding.GB18030))
            val log = LocalBatchImportLog()
            env.manager.importLocalBatch(
                listOf(ImportedDocument("a.txt", bytes), ImportedDocument("b.txt", bytes)),
                log,
                chooseTextEncoding = { answers.removeFirst() },
                alwaysChooseTextEncoding = true,
            )
            assertEquals(emptyList(), log.failed.map { it.name + ": " + it.error.message })
            assertEquals(1, env.repository.library().size, "the library has one book")
            assertEquals(1, log.imported.size, "and the summary says one")
            assertEquals(env.repository.library().single().manga.id, log.imported.single().mangaId)
        }
    }

    // L1: the user's choice of code page for the names

    @Test
    fun theNamesOfAZipCanBeReadAsAnotherCodePageAndTheLogSaysWhetherTheyNeededOne() = runTest {
        withEnv { env ->
            val archive = LocalZipBooksImportTest.zip(Charset.forName("windows-31j"), "日本語/第一巻.txt" to LocalZipBooksImportTest.novel(1).encodeToByteArray())
            val guessed = env.batch(ImportedDocument("sjis.zip", archive))
            assertTrue(guessed.legacyNames, "its names were not UTF-8")
            assertEquals(ZipNameEncoding.AUTO, guessed.nameEncoding)
            assertEquals(false, guessed.imported.single().title.contains('第'))
        }
        withEnv { env ->
            val archive = LocalZipBooksImportTest.zip(Charset.forName("windows-31j"), "日本語/第一巻.txt" to LocalZipBooksImportTest.novel(1).encodeToByteArray())
            val chosen = env.batch(ImportedDocument("sjis.zip", archive), nameEncoding = ZipNameEncoding.SHIFT_JIS)
            assertEquals("第一巻", chosen.imported.single().title)
            assertEquals(ZipNameEncoding.SHIFT_JIS, chosen.nameEncoding)
        }
        withEnv { env ->
            val utf8 = env.batch(ImportedDocument("ok.zip", LocalZipBooksImportTest.zip("書庫/第一本.txt" to LocalZipBooksImportTest.novel(2).encodeToByteArray())))
            assertEquals(false, utf8.legacyNames)
        }
    }

    // M1: the identity of a CBZ whose names are not UTF-8

    private fun cp437Cbz(): ByteArray = LocalZipBooksImportTest.zip(
        Charset.forName("IBM437"),
        "über/10.jpg" to byteArrayOf(10, 1),
        "über/2.jpg" to byteArrayOf(2, 1),
        "über/éa.jpg" to byteArrayOf(3, 1),
        "über/1.jpg" to byteArrayOf(1, 1),
    )

    @Test
    fun anArchiveWithUtf8NamesHasNoEarlierIdentityAndOneWithCp437NamesHasTheOneOkioGaveIt() = runTest {
        withEnv { env ->
            val utf8 = ImportedDocument("a.cbz", LocalZipBooksImportTest.zip("書/2.jpg" to byteArrayOf(2), "書/10.jpg" to byteArrayOf(1, 1)))
            val utf8Zip = openZipBooks(utf8, checkpoint = {})
            assertNull(ArchivePages(utf8Zip, comicPagesOf(utf8Zip.entries)).legacyPages(), "the names and the order are what they were")

            val document = ImportedDocument("b.cbz", cp437Cbz())
            val zip = openZipBooks(document, checkpoint = {})
            val pages = ArchivePages(zip, comicPagesOf(zip.entries))
            val legacy = assertNotNull(pages.legacyPages())
            assertEquals(4, legacy.size)
            assertTrue(legacy.all { '�' in it.logicalName }, legacy.map { it.logicalName }.toString())
            // Positions are of the order of the old names (the natural order of the names with the replacement characters), names the old ones.
            assertEquals(legacy.indices.map { index -> "page-${(index + 1).toString().padStart(6, '0')}-" }, legacy.map { it.logicalName.substringBefore("/") })
        }
    }

    @Test
    fun theCbzAnEarlierVersionImportedWithOkioNamesIsNotMergedSilentlyIntoTheTitleNow() = runTest {
        withEnv { env ->
            val archive = cp437Cbz()
            val file = env.root.resolve("b.cbz").also { Files.write(it, archive) }
            // What the version before this one made of the archive: the pages named and ordered as Okio listed them, in the natural order of those names.
            val fileSystem = FileSystem.SYSTEM.openZip(file.toString().toPath())
            val oldPages = fileSystem.listRecursively("/".toPath()).filter { fileSystem.metadata(it).isRegularFile }.map { it.toString() }.toList()
                .let(::naturalSortedPaths)
                .mapIndexed { index, name ->
                    LocalImagePageSource("page-${(index + 1).toString().padStart(6, '0')}-$name", "image/jpeg", fileSystem.source(name.toPath()).buffer().readByteArray())
                }
            fileSystem.close()
            val controller = LocalTypedContentController(env.foundation, epubArchiveExtractor = null, nowEpochMillis = { 1 })
            val old = controller.prepareImageSequence("b", oldPages, LocalPackageKind.CBZ)
            assertTrue(old.commit())
            assertEquals(1, env.foundation.publications.all().size)
            assertTrue(oldPages.all { '�' in it.logicalName })

            // Importing the same file now (the names read as CP437): the title of the earlier version kept no evidence of what it was made of, and a real
            // replacement character in a UTF-8 name makes the same title (docs/reports/0013 section 9.G, round 4 #1), so it is not merged silently: the
            // archive is a title of its own (with its evidence) and the earlier one stays as it was. Importing it again finds that title, no third.
            val before = env.foundation.publications.all().single().key
            val results = env.manager.importLocalDocuments(listOf(ImportedDocument("b.cbz", archive)))
            assertEquals(1, results.size)
            assertEquals(2, env.foundation.publications.all().size)
            assertTrue(before in env.foundation.publications.all().map { it.key })
            assertEquals(1, env.repository.library().size, "the earlier title was made without a library entry here; the archive is its own title")
            env.manager.importLocalDocuments(listOf(ImportedDocument("b.cbz", archive)))
            assertEquals(2, env.foundation.publications.all().size)
        }
    }

    @Test
    fun aCbzThatIsNotKnownToAnEarlierVersionIsImportedUnderItsOwnIdentity() = runTest {
        withEnv { env ->
            val archive = cp437Cbz()
            val first = env.manager.importLocalDocuments(listOf(ImportedDocument("b.cbz", archive))).single()
            val again = env.manager.importLocalDocuments(listOf(ImportedDocument("b.cbz", archive))).single()
            assertEquals(first.mangaId, again.mangaId)
            assertEquals(1, env.foundation.publications.all().size)
        }
    }
}
