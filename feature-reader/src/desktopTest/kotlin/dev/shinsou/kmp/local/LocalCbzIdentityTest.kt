package dev.shinsou.kmp.local

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.shinsou.kmp.content.ContentFoundationRuntime
import dev.shinsou.kmp.content.acquisition.BoundedEpubArchiveExtractor
import dev.shinsou.kmp.content.acquisition.LocalImagePageSource
import dev.shinsou.kmp.content.transaction.ContentCommitBatch
import dev.shinsou.kmp.content.transaction.ContentCommitSemantics
import dev.shinsou.kmp.content.transaction.ContentPublicationMutation
import dev.shinsou.kmp.content.transaction.ContentRightsGrantMutation
import dev.shinsou.kmp.content.transaction.ContentSyncMode
import dev.shinsou.kmp.content.transaction.LegacyOutboxDraft
import dev.shinsou.kmp.contract.ImportedDocument
import dev.shinsou.kmp.contract.LocalBatchImportLog
import dev.shinsou.kmp.contract.ZipNameEncoding
import dev.shinsou.kmp.data.ShinsouRepository
import dev.shinsou.kmp.data.SnapshotChange
import dev.shinsou.kmp.data.SnapshotReplacementOrigin
import dev.shinsou.kmp.domain.model.AcquisitionAvailability
import dev.shinsou.kmp.domain.model.LocalPackageKind
import dev.shinsou.kmp.files.DesktopAppFileSystem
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
 * The identity of a CBZ whose names are not UTF-8 (docs/reports/0013 section 9.E, round 3 review #2): the title an earlier version made of an
 * archive (every name read as UTF-8, so one with replacement characters) is accepted for an archive only when it is not another archive, and a
 * title of that kind that was restored without its body is refilled. The archive is what its raw names and page checksums say it is
 * ([ImageSequenceIdentity.rawSourceId]), whatever code page the names are read in. Every archive here is made up.
 */
class LocalCbzIdentityTest {
    private class Env(val manager: LocalContentManager, val repository: ShinsouRepository, val foundation: ContentFoundationRuntime)

    private suspend fun <T> withEnv(block: suspend (Env) -> T): T {
        val root: Path = Files.createTempDirectory("shinsou-cbz-identity")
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
            return block(Env(manager, repository, foundation))
        } finally {
            driver.close()
            root.toFile().deleteRecursively()
        }
    }

    private suspend fun Env.batch(vararg documents: ImportedDocument, nameEncoding: ZipNameEncoding = ZipNameEncoding.AUTO): LocalBatchImportLog =
        LocalBatchImportLog().also { manager.importLocalBatch(documents.toList(), it, zipNameEncoding = nameEncoding) }

    private fun controller(env: Env) = LocalTypedContentController(env.foundation, BoundedEpubArchiveExtractor(), { 1 })

    /** As a metadata-only backup restores the publications: their graph and rights, without the bodies. */
    private suspend fun Env.restoreWithoutBodies() {
        val publications = foundation.publications.all()
        val grants = foundation.rightsGrants.all()
        val scratch = ShinsouRepository()
        scratch.commitSnapshotMutationAtomically(scratch.currentSnapshot, SnapshotReplacementOrigin.DIRECT, SnapshotChange.EDIT) { _, _, commitSyncJournal ->
            commitSyncJournal()
            foundation.transactions.commit(
                ContentCommitBatch<LegacyOutboxDraft>(
                    commitId = "test-restore-cbz-without-bodies",
                    publications = publications.map { publication ->
                        ContentPublicationMutation(
                            publication.copy(acquisitions = publication.acquisitions.map { it.copy(availability = AcquisitionAvailability.PARTIAL) }),
                        )
                    },
                    rightsGrants = grants.map(::ContentRightsGrantMutation),
                    semantics = ContentCommitSemantics.REPLACE_PORTABLE_GRAPH,
                ),
            )
        }
        foundation.replaceRuntimeRightsWithDurableState()
    }

    private val page = byteArrayOf(1, 2, 3)
    private fun utf8WithReplacementCharacter() = LocalZipBooksImportTest.zip("�ber.jpg" to page)
    private fun cp437() = LocalZipBooksImportTest.zip(Charset.forName("IBM437"), "über.jpg" to page)

    private fun evidenceOfAll(env: Env): List<String?> = env.foundation.publications.all().map { it.acquisitions.single().sourceEvidence }

    @Test
    fun anArchiveWithARealReplacementCharacterIsNotTheTitleOfAnArchiveOfAnotherCodePage() = runTest {
        withEnv { env ->
            assertEquals(1, env.batch(ImportedDocument("literal.cbz", utf8WithReplacementCharacter())).imported.size)
            assertEquals(1, env.batch(ImportedDocument("legacy.cbz", cp437())).imported.size)
            assertEquals(2, env.repository.library().size, "two archives with different page names")
            assertEquals(2, env.foundation.publications.all().size)
            // The other way round too: the one of another code page first.
        }
        withEnv { env ->
            assertEquals(1, env.batch(ImportedDocument("legacy.cbz", cp437())).imported.size)
            assertEquals(1, env.batch(ImportedDocument("literal.cbz", utf8WithReplacementCharacter())).imported.size)
            assertEquals(2, env.repository.library().size)
        }
    }

    @Test
    fun theSameArchiveImportedAgainIsTheSameTitleWhateverItsNamesAreReadAs() = runTest {
        withEnv { env ->
            val bytes = LocalZipBooksImportTest.zip(Charset.forName("windows-31j"), "日本語/第一巻.jpg" to page)
            val first = env.batch(ImportedDocument("comic.cbz", bytes))
            val again = env.batch(ImportedDocument("comic.cbz", bytes))
            val chosen = env.batch(ImportedDocument("comic.cbz", bytes), nameEncoding = ZipNameEncoding.SHIFT_JIS)
            assertEquals(emptyList(), (first.failed + again.failed + chosen.failed).map { it.error.toString() })
            assertEquals(1, env.repository.library().size, "one archive: its raw names and its pages are what it is")
            assertEquals(1, env.foundation.publications.all().size)
        }
    }

    @Test
    fun theSourceEvidenceIsWrittenOnlyForAnArchiveWhoseNamesSayLittle() = runTest {
        withEnv { env ->
            env.batch(ImportedDocument("plain.cbz", LocalZipBooksImportTest.zip("1.jpg" to page)))
            assertEquals(listOf<String?>(null), evidenceOfAll(env), "an archive of UTF-8 names is as it always was")
        }
        withEnv { env ->
            env.batch(ImportedDocument("legacy.cbz", cp437()))
            assertTrue(evidenceOfAll(env).single()!!.startsWith("local-archive-source:sha256:"))
        }
        withEnv { env ->
            env.batch(ImportedDocument("literal.cbz", utf8WithReplacementCharacter()))
            assertNotNull(evidenceOfAll(env).single())
        }
    }

    @Test
    fun aTitleAnEarlierVersionMadeOfTheArchiveIsTheSameTitleAndIsRefilledWhenItsBodyIsMissing() = runTest {
        withEnv { env ->
            val old = controller(env).prepareImageSequence(
                "old comic",
                listOf(LocalImagePageSource("page-000001-/�ber.jpg", "image/jpeg", page)),
                LocalPackageKind.CBZ,
            ).also { assertTrue(it.commit()) }
            val key = env.foundation.publications.all().single().key
            assertNull(evidenceOfAll(env).single(), "an earlier version wrote none")
            env.restoreWithoutBodies()
            assertTrue(!controller(env).isCommitted(old.content.chapters.single().chapterUrl))

            val log = env.batch(ImportedDocument("comic.cbz", cp437()))

            assertEquals(emptyList(), log.failed.map { it.error.message })
            assertEquals(listOf(key), env.foundation.publications.all().map { it.key }, "no second publication")
            assertTrue(controller(env).isCommitted(old.content.chapters.single().chapterUrl), "its body is back")
            assertNull(evidenceOfAll(env).single(), "what the title was written with is kept")
        }
    }

    @Test
    fun aReadableTitleAnEarlierVersionMadeWithoutEvidenceIsNotMergedSilentlyWithAnArchiveOfAnotherCodePage() = runTest {
        // Round 4 #1: the title of a real replacement character and the one of a CP437 name are the same for an earlier version, which kept no evidence: not
        // told apart, so the archive is not swallowed. A new title is made, and the one it may be a copy of is recorded.
        withEnv { env ->
            val old = controller(env).prepareImageSequence(
                "old comic",
                listOf(LocalImagePageSource("page-000001-/�ber.jpg", "image/jpeg", page)),
                LocalPackageKind.CBZ,
            ).also { assertTrue(it.commit()) }
            val oldKey = env.foundation.publications.all().single().key
            val log = env.batch(ImportedDocument("comic.cbz", cp437()))
            assertEquals(emptyList(), log.failed.map { it.error.message })
            assertEquals(2, env.foundation.publications.all().size, "the archive of another code page is not the title that is there")
            assertNull(env.foundation.publications.find(oldKey)!!.acquisitions.single().sourceEvidence, "what the earlier version wrote is not touched")
            // It is a title of its own, with its evidence: the same archive again is that title, and no third.
            assertEquals(emptyList(), env.batch(ImportedDocument("comic.cbz", cp437())).failed.map { it.error.message })
            assertEquals(2, env.foundation.publications.all().size)
            assertTrue(old.possibleDuplicateOf == null)
        }
    }

    @Test
    fun theTitleThatMayBeACopyOfAnEarlierVersionsIsRecorded() = runTest {
        withEnv { env ->
            val oldKey = controller(env).prepareImageSequence(
                "old comic",
                listOf(LocalImagePageSource("page-000001-/�ber.jpg", "image/jpeg", page)),
                LocalPackageKind.CBZ,
            ).also { assertTrue(it.commit()) }.let { env.foundation.publications.all().single().key }
            val prepared = controller(env).prepareImageSequence(
                "comic",
                listOf(LocalImagePageSource("page-000001-/über.jpg", "image/jpeg", page)),
                LocalPackageKind.CBZ,
                legacyPages = listOf(LocalLegacyPage(0, "page-000001-/�ber.jpg")),
                rawNames = listOf(byteArrayOf(0x81.toByte(), 'b'.code.toByte(), 'e'.code.toByte(), 'r'.code.toByte(), '.'.code.toByte(), 'j'.code.toByte(), 'p'.code.toByte(), 'g'.code.toByte())),
            )
            assertEquals(oldKey, prepared.possibleDuplicateOf)
            assertTrue(prepared.commit())
            assertEquals(2, env.foundation.publications.all().size)
            assertNotNull(evidenceOfAll(env).filterNotNull().singleOrNull(), "the new title has its evidence")
        }
    }

    @Test
    fun aCurrentKeyDoesNotBypassTheEvidence() = runTest {
        // Round 4 #1: a CP437 CBZ and a CBZ of the same pages whose names are the same text stored as UTF-8 differ in the raw bytes of the names: two books,
        // whichever is imported first, and each again is its own book.
        val utf8 = LocalZipBooksImportTest.zip("über.jpg" to page)
        withEnv { env ->
            assertEquals(1, env.batch(ImportedDocument("cp437.cbz", cp437())).imported.size)
            assertEquals(1, env.batch(ImportedDocument("utf8.cbz", utf8)).imported.size)
            assertEquals(2, env.foundation.publications.all().size)
            assertEquals(2, env.repository.library().size)
            env.batch(ImportedDocument("cp437.cbz", cp437()))
            env.batch(ImportedDocument("utf8.cbz", utf8))
            assertEquals(2, env.foundation.publications.all().size, "each archive is found again as its own title")
            assertEquals(2, env.repository.library().size)
        }
        withEnv { env ->
            env.batch(ImportedDocument("utf8.cbz", utf8))
            env.batch(ImportedDocument("cp437.cbz", cp437()))
            assertEquals(2, env.foundation.publications.all().size, "the other order: a title without evidence is not another code page's archive")
            env.batch(ImportedDocument("utf8.cbz", utf8))
            env.batch(ImportedDocument("cp437.cbz", cp437()))
            assertEquals(2, env.foundation.publications.all().size)
        }
    }

    @Test
    fun anArchiveOfAnotherSourceWithoutItsBodyIsRefilledUnderItsOwnKey() = runTest {
        val utf8 = LocalZipBooksImportTest.zip("über.jpg" to page)
        withEnv { env ->
            env.batch(ImportedDocument("cp437.cbz", cp437()))
            env.batch(ImportedDocument("utf8.cbz", utf8))
            val keys = env.foundation.publications.all().map { it.key }.toSet()
            env.restoreWithoutBodies()
            assertEquals(emptyList(), env.batch(ImportedDocument("utf8.cbz", utf8)).failed.map { it.error.message })
            assertEquals(emptyList(), env.batch(ImportedDocument("cp437.cbz", cp437())).failed.map { it.error.message })
            assertEquals(keys, env.foundation.publications.all().map { it.key }.toSet(), "both are refilled, none is added")
            env.foundation.publications.all().forEach { title -> assertTrue(controller(env).reusablePublication(title.key) != null, "its body is back") }
        }
    }

    @Test
    fun aTitleWithoutItsBodyIsRefilledWhateverFilenameEncodingTheArchiveIsReadWith() = runTest {
        // Round 4 #3: AUTO makes the names of a Shift_JIS archive one way; the choice of Shift_JIS makes them another: the archive is the title it was, refilled.
        withEnv { env ->
            val bytes = LocalZipBooksImportTest.zip(Charset.forName("windows-31j"), "日本語/第一巻.jpg" to page, "日本語/第二巻.jpg" to byteArrayOf(9, 8, 7))
            assertEquals(1, env.batch(ImportedDocument("comic.cbz", bytes)).imported.size)
            val key = env.foundation.publications.all().single().key
            env.restoreWithoutBodies()
            assertTrue(controller(env).reusablePublication(key) == null)
            val log = env.batch(ImportedDocument("comic.cbz", bytes), nameEncoding = ZipNameEncoding.SHIFT_JIS)
            assertEquals(emptyList(), log.failed.map { it.error.message })
            assertEquals(listOf(key), env.foundation.publications.all().map { it.key }, "the original title, not a second one")
            assertTrue(controller(env).reusablePublication(key) != null, "its body is back")
            assertEquals(1, env.repository.library().size)
        }
    }

    @Test
    fun theSameArchiveWithoutItsBodyIsRefilledByTheEncodingItWasImportedWithToo() = runTest {
        withEnv { env ->
            val bytes = LocalZipBooksImportTest.zip(Charset.forName("windows-31j"), "日本語/第一巻.jpg" to page)
            env.batch(ImportedDocument("comic.cbz", bytes), nameEncoding = ZipNameEncoding.SHIFT_JIS)
            val key = env.foundation.publications.all().single().key
            env.restoreWithoutBodies()
            env.batch(ImportedDocument("comic.cbz", bytes))
            assertEquals(listOf(key), env.foundation.publications.all().map { it.key })
            assertTrue(controller(env).reusablePublication(key) != null)
        }
    }

    @Test
    fun aCurrentTitleOfAnotherArchiveIsNotTheTitleAnEarlierVersionWouldHaveGivenThisOne() = runTest {
        withEnv { env ->
            // The title the importer made of a real replacement character carries its own evidence: a CP437 archive of the same pages is another book.
            env.batch(ImportedDocument("literal.cbz", utf8WithReplacementCharacter()))
            env.restoreWithoutBodies()
            val log = env.batch(ImportedDocument("legacy.cbz", cp437()))
            assertEquals(emptyList(), log.failed.map { it.error.message })
            assertEquals(2, env.foundation.publications.all().size, "the title without its body is not given another archive's pages")
        }
    }

    @Test
    fun theSameRawEntriesReadAsOtherNamesAreTheTitleThatIsThereAndAreRefilledByTheNamesItHasWhenItsBodyIsThere() = runTest {
        withEnv { env ->
            val raw = listOf(byteArrayOf(0x83.toByte(), 0x41))
            fun pages(name: String) = listOf(LocalImagePageSource("page-000001-/$name", "image/jpeg", page))
            val first = controller(env).prepareImageSequence("a", pages("ア.jpg"), LocalPackageKind.CBZ, legacyPages = emptyList(), rawNames = raw)
                .also { assertTrue(it.commit()) }
            // Another reading of the same bytes (the user chose another filename encoding): the same title, not a second one.
            val again = controller(env).prepareImageSequence("a", pages("Ａ.jpg"), LocalPackageKind.CBZ, legacyPages = emptyList(), rawNames = raw)
            assertTrue(again.commit())
            assertEquals(first.content.chapters.map { it.chapterUrl }, again.content.chapters.map { it.chapterUrl })
            assertEquals(1, env.foundation.publications.all().size)
            // Other bytes with the same pages are another archive.
            val other = controller(env).prepareImageSequence("a", pages("Ａ.jpg"), LocalPackageKind.CBZ, legacyPages = emptyList(), rawNames = listOf(byteArrayOf(0x41)))
            assertTrue(other.commit())
            assertEquals(2, env.foundation.publications.all().size)
        }
    }

    /** The key of each publication by the title it was imported as (the name of its file). */
    private fun keysByTitle(env: Env): Map<String, String> = env.foundation.publications.all().associate { it.title to it.key.value }

    @Test
    fun theKeysOfTheArchivesDoNotDependOnTheOrderTheyWereImportedIn() = runTest {
        // Round 5 #1: two libraries (two devices) import the same archives in opposite orders and give each archive the same key, so that sync, which
        // applies state by the key, never hands one archive the bookmarks of another.
        val utf8 = LocalZipBooksImportTest.zip("über.jpg" to page)
        val literal = utf8WithReplacementCharacter()
        val plain = LocalZipBooksImportTest.zip("1.jpg" to page)
        fun documents() = listOf(
            ImportedDocument("cp437.cbz", cp437()),
            ImportedDocument("utf8.cbz", utf8),
            ImportedDocument("literal.cbz", literal),
            ImportedDocument("plain.cbz", plain),
        )
        var forward: Map<String, String> = emptyMap()
        withEnv { env ->
            documents().forEach { env.batch(it) }
            forward = keysByTitle(env)
        }
        var backward: Map<String, String> = emptyMap()
        withEnv { env ->
            documents().reversed().forEach { env.batch(it) }
            backward = keysByTitle(env)
        }
        assertEquals(4, forward.size)
        assertEquals(forward, backward, "the same archive has the same key whichever was imported first")
        assertEquals(4, forward.values.toSet().size, "different archives never share a key")
        // An archive of UTF-8 or ASCII names keeps the key it always had: the one of its names.
        withEnv { env ->
            val prepared = controller(env).prepareImageSequence(
                "plain",
                listOf(LocalImagePageSource("page-000001-/1.jpg", "image/jpeg", page)),
                LocalPackageKind.CBZ,
            )
            assertTrue(prepared.commit())
            assertEquals(forward.getValue("plain"), env.foundation.publications.all().single().key.value)
        }
    }

    @Test
    fun twoArchivesWithTheSameFallbackNamesAndOtherDeclaredNamesAreTwoBooks() = runTest {
        // Round 5 #1: a valid Info-ZIP Unicode Path field gives the name; the name field is only the fallback. The archives have the same fallback name and the
        // same page and say other names: they are not one book, and each is the same book again, in either order.
        val first = zipWithUnicodePath("a.jpg", "甲/一.jpg", page)
        val second = zipWithUnicodePath("a.jpg", "乙/一.jpg", page)
        var keys: Map<String, String> = emptyMap()
        withEnv { env ->
            assertEquals(1, env.batch(ImportedDocument("first.cbz", first)).imported.size)
            assertEquals(1, env.batch(ImportedDocument("second.cbz", second)).imported.size)
            assertEquals(2, env.foundation.publications.all().size)
            assertEquals(2, env.repository.library().size)
            env.batch(ImportedDocument("first.cbz", first))
            env.batch(ImportedDocument("second.cbz", second))
            assertEquals(2, env.foundation.publications.all().size, "each is found again as its own book")
            keys = keysByTitle(env)
        }
        withEnv { env ->
            env.batch(ImportedDocument("second.cbz", second))
            env.batch(ImportedDocument("first.cbz", first))
            assertEquals(keys, keysByTitle(env))
        }
    }

    /** A ZIP of one stored page [name] whose name field is [fallback]: the Unicode Path field (id 0x7075) says [declared]. */
    private fun zipWithUnicodePath(fallback: String, declared: String, contents: ByteArray): ByteArray {
        val output = java.io.ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(output).use { zip ->
            val entry = java.util.zip.ZipEntry(fallback)
            val name = declared.encodeToByteArray()
            val crc = java.util.zip.CRC32().also { it.update(fallback.encodeToByteArray()) }.value
            val field = java.nio.ByteBuffer.allocate(4 + 5 + name.size).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                .putShort(0x7075).putShort((5 + name.size).toShort()).put(1).putInt(crc.toInt()).put(name).array()
            entry.extra = field
            zip.putNextEntry(entry)
            zip.write(contents)
            zip.closeEntry()
        }
        return output.toByteArray()
    }
}
