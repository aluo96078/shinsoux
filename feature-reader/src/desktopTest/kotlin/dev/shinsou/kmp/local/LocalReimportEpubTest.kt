package dev.shinsou.kmp.local

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.shinsou.kmp.content.ContentFoundationRuntime
import dev.shinsou.kmp.content.acquisition.BoundedEpubArchiveExtractor
import dev.shinsou.kmp.content.transaction.ContentCommitBatch
import dev.shinsou.kmp.content.transaction.ContentCommitSemantics
import dev.shinsou.kmp.content.transaction.ContentPublicationMutation
import dev.shinsou.kmp.content.transaction.ContentRightsGrantMutation
import dev.shinsou.kmp.content.transaction.ContentSyncMode
import dev.shinsou.kmp.content.transaction.LegacyOutboxDraft
import dev.shinsou.kmp.contract.ImportedDocument
import dev.shinsou.kmp.contract.LocalBatchImportLog
import dev.shinsou.kmp.contract.LocalTextSplitChoice
import dev.shinsou.kmp.contract.LocalTextSplitQuestion
import dev.shinsou.kmp.data.ShinsouRepository
import dev.shinsou.kmp.data.SnapshotChange
import dev.shinsou.kmp.data.SnapshotReplacementOrigin
import dev.shinsou.kmp.domain.model.AcquisitionAvailability
import dev.shinsou.kmp.domain.model.AcquisitionOrigin
import dev.shinsou.kmp.files.DesktopAppFileSystem
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/**
 * Importing an EPUB the library holds without its body (a metadata-only backup was restored) gives that very title its body back
 * (docs/reports/0013 section 9.C, finding H3): in the representation it was imported in (rich text, or the EPUB with its layout),
 * by the plan it was stored with, whether the file is picked alone or in a batch, with no second title beside it.
 */
class LocalReimportEpubTest {
    private class Env(val manager: LocalContentManager, val repository: ShinsouRepository, val foundation: ContentFoundationRuntime)

    private suspend fun <T> withEnv(block: suspend (Env) -> T): T {
        val root: Path = Files.createTempDirectory("shinsou-reimport-epub")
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

    private val book = LocalZipBooksImportTest.epub("外傳", 3, chapters = 4)

    private fun confirmUnchanged(question: LocalTextSplitQuestion): LocalTextSplitChoice =
        TextSplitEditor(question).view().plan().toLocalTextSplitChoice()

    /** The user takes a chapter out of what the planner proposes: a plan of their own, which the planner would not make again. */
    private fun confirmAdjusted(question: LocalTextSplitQuestion): LocalTextSplitChoice {
        val editor = TextSplitEditor(question)
        return editor.view(editor.view().withChecked(2, false)).plan().toLocalTextSplitChoice()
    }

    private val keepLayout = LocalTextSplitChoice(planJson = "", keepEpubLayout = true)

    /** As a metadata-only backup restores the publications: their graph and rights, without the bodies. */
    private suspend fun Env.restoreWithoutBodies(denyOfflineStore: Boolean = false) {
        val publications = foundation.publications.all()
        val grants = foundation.rightsGrants.all().map { grant ->
            if (denyOfflineStore) grant.copy(allowedOperations = grant.allowedOperations - dev.shinsou.kmp.rights.ContentOperation.OFFLINE_STORE) else grant
        }
        val repository = ShinsouRepository()
        repository.commitSnapshotMutationAtomically(repository.currentSnapshot, SnapshotReplacementOrigin.DIRECT, SnapshotChange.EDIT) { _, _, commitSyncJournal ->
            commitSyncJournal()
            foundation.transactions.commit(
                ContentCommitBatch<LegacyOutboxDraft>(
                    commitId = "test-restore-epub-without-bodies",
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

    private suspend fun Env.batch(vararg documents: ImportedDocument): LocalBatchImportLog =
        LocalBatchImportLog().also { manager.importLocalBatch(documents.toList(), it) }

    private fun Env.availability() = foundation.publications.all().map { it.acquisitions.single().availability }

    private fun Env.firstChapterUrl(): String = repository.currentSnapshot.chapters.minBy { it.id }.url

    private suspend fun Env.readable(url: String): Boolean = LocalTypedContentController(foundation, BoundedEpubArchiveExtractor(), { 1 }).isCommitted(url)

    @Test
    fun aRichTextRestoredWithoutItsBodyIsRefilledWhenItsFileIsPickedAgain() = runTest {
        withEnv { env ->
            // The user cut it their own way: the planner would not make this plan again.
            val first = env.manager.importLocalDocuments(listOf(ImportedDocument("外傳.epub", book)), chooseTextSplit = ::confirmAdjusted).single()
            val urls = env.repository.currentSnapshot.chapters.filter { it.mangaId == first.mangaId }.map { it.url }.sorted()
            val publication = env.foundation.publications.all().single()
            assertEquals(AcquisitionOrigin.LocalText, publication.acquisitions.single().origin)
            env.restoreWithoutBodies()
            assertEquals(listOf(AcquisitionAvailability.PARTIAL), env.availability())
            assertTrue(!env.readable(urls.first()))

            val again = env.manager.importLocalDocuments(listOf(ImportedDocument("外傳.epub", book)), chooseTextSplit = ::confirmUnchanged).single()

            assertEquals(first.mangaId, again.mangaId)
            assertEquals(1, env.foundation.publications.all().size, "no second title")
            assertEquals(publication.key, env.foundation.publications.all().single().key)
            assertEquals(listOf(AcquisitionAvailability.AVAILABLE), env.availability())
            assertEquals(urls, env.repository.currentSnapshot.chapters.filter { it.mangaId == first.mangaId }.map { it.url }.sorted())
            assertTrue(env.readable(urls.first()))
        }
    }

    @Test
    fun aRichTextRestoredWithoutItsBodyIsRefilledWhenItsFileIsInABatch() = runTest {
        withEnv { env ->
            val first = env.manager.importLocalDocuments(listOf(ImportedDocument("外傳.epub", book)), chooseTextSplit = ::confirmAdjusted).single()
            val urls = env.repository.currentSnapshot.chapters.filter { it.mangaId == first.mangaId }.map { it.url }.sorted()
            val publication = env.foundation.publications.all().single()
            env.restoreWithoutBodies()

            val log = env.batch(ImportedDocument("外傳.epub", book))

            assertEquals(emptyList(), log.failed)
            assertEquals(first.mangaId, log.imported.single().mangaId)
            assertEquals(1, env.foundation.publications.all().size, "no layout title beside the restored one")
            assertEquals(publication.key, env.foundation.publications.all().single().key)
            assertEquals(AcquisitionOrigin.LocalText, env.foundation.publications.all().single().acquisitions.single().origin)
            assertEquals(listOf(AcquisitionAvailability.AVAILABLE), env.availability())
            assertEquals(urls, env.repository.currentSnapshot.chapters.filter { it.mangaId == first.mangaId }.map { it.url }.sorted())
            assertTrue(env.readable(urls.first()))
        }
    }

    /** Round 3 review #1: the file is held in the library as rich text and as the EPUB with its layout; the rich text is restored without its body. */
    @Test
    fun aRichTextRestoredWithoutItsBodyIsRefilledBesideTheLayoutOfTheSameFileAloneOrInABatch() = runTest {
        for (inBatch in listOf(false, true)) {
            withEnv { env ->
                val document = ImportedDocument("外傳.epub", book)
                val layout = env.manager.importLocalDocuments(listOf(document), chooseTextSplit = { keepLayout }).single()
                // The user takes the EPUB out of the library for a moment, so that importing the rich text does not convert it, and puts it back.
                env.repository.updateManga(layout.mangaId) { it.copy(favorite = false) }
                val rich = env.manager.importLocalDocuments(listOf(document), chooseTextSplit = ::confirmAdjusted).single()
                env.repository.updateManga(layout.mangaId) { it.copy(favorite = true) }
                assertNotEquals(layout.mangaId, rich.mangaId)
                assertEquals(2, env.repository.library().size)
                val keys = env.foundation.publications.all().map { it.key }.toSet()
                val richKey = env.foundation.publications.all().single { it.acquisitions.single().origin == AcquisitionOrigin.LocalText }.key
                val layoutKey = env.foundation.publications.all().single { it.acquisitions.single().origin == AcquisitionOrigin.LocalEpub }.key
                val richUrls = env.repository.currentSnapshot.chapters.filter { it.mangaId == rich.mangaId }.map { it.url }.sorted()
                val layoutUrls = env.repository.currentSnapshot.chapters.filter { it.mangaId == layout.mangaId }.map { it.url }.sorted()
                env.restoreWithoutBodies()
                assertTrue(!env.readable(richUrls.first()))

                if (inBatch) {
                    // Round 4 #6: a batch ranks the versions of the file together (the one without its body with the smaller key first) and gives one of
                    // them its body each time: the first batch refills one, the second the other; neither is converted, removed or added.
                    val first = env.batch(document)
                    assertEquals(emptyList(), first.failed.map { it.error.message })
                    val firstId = first.imported.single().mangaId
                    assertTrue(firstId == rich.mangaId || firstId == layout.mangaId)
                    assertEquals(setOf(AcquisitionAvailability.AVAILABLE, AcquisitionAvailability.PARTIAL), env.availability().toSet(), "one version is refilled")
                    val second = env.batch(document)
                    assertEquals(emptyList(), second.failed.map { it.error.message })
                    assertEquals(setOf(rich.mangaId, layout.mangaId), setOf(firstId, second.imported.single().mangaId), "the other one the second time")
                    assertEquals(listOf(AcquisitionAvailability.AVAILABLE, AcquisitionAvailability.AVAILABLE), env.availability())
                    assertEquals(2, env.repository.library().size)
                    assertEquals(keys, env.foundation.publications.all().map { it.key }.toSet())
                    assertTrue(env.readable(richUrls.first()))
                    assertTrue(env.readable(layoutUrls.first()))
                    // Both have a body now: a third batch keeps the rich text as before.
                    assertEquals(rich.mangaId, env.batch(document).imported.single().mangaId)
                    assertEquals(2, env.repository.library().size)
                } else {
                    val mangaId = env.manager.importLocalDocuments(listOf(document), chooseTextSplit = ::confirmUnchanged).single().mangaId
                    // The rich text is refilled where it was; the EPUB beside it is neither converted nor removed (round 3 review #1).
                    assertEquals(rich.mangaId, mangaId, "batch=$inBatch")
                    assertEquals(2, env.repository.library().size, "both versions stay (batch=$inBatch)")
                    assertEquals(keys, env.foundation.publications.all().map { it.key }.toSet())
                    assertTrue(env.readable(richUrls.first()))
                    assertEquals(richUrls, env.repository.currentSnapshot.chapters.filter { it.mangaId == rich.mangaId }.map { it.url }.sorted())
                    assertEquals(layoutUrls, env.repository.currentSnapshot.chapters.filter { it.mangaId == layout.mangaId }.map { it.url }.sorted())
                    val availability = env.foundation.publications.all().associate { it.key to it.acquisitions.single().availability }
                    assertEquals(AcquisitionAvailability.AVAILABLE, availability.getValue(richKey))
                    assertEquals(AcquisitionAvailability.PARTIAL, availability.getValue(layoutKey), "the EPUB version is not touched")
                }
            }
        }
    }

    /** Round 3 review #1: the grant checks of the restore still apply to a rich text refilled beside a layout title. */
    @Test
    fun aRichTextRefilledBesideTheLayoutOfTheSameFileStillHonorsTheRestoredGrant() = runTest {
        withEnv { env ->
            val document = ImportedDocument("外傳.epub", book)
            val layout = env.manager.importLocalDocuments(listOf(document), chooseTextSplit = { keepLayout }).single()
            env.repository.updateManga(layout.mangaId) { it.copy(favorite = false) }
            val rich = env.manager.importLocalDocuments(listOf(document), chooseTextSplit = ::confirmAdjusted).single()
            env.repository.updateManga(layout.mangaId) { it.copy(favorite = true) }
            env.restoreWithoutBodies(denyOfflineStore = true)
            val log = env.batch(document)
            assertEquals(1, log.failed.size)
            assertEquals(2, env.repository.library().size)
            assertEquals(rich.mangaId, env.repository.library().map { it.manga.id }.single { it == rich.mangaId })
            assertTrue(env.availability().all { it == AcquisitionAvailability.PARTIAL })
        }
    }

    @Test
    fun aLayoutEpubRestoredWithoutItsBodyIsRefilledWhenItsFileIsPickedAgainAloneOrInABatch() = runTest {
        for (inBatch in listOf(false, true)) {
            withEnv { env ->
                val first = env.manager.importLocalDocuments(listOf(ImportedDocument("外傳.epub", book)), chooseTextSplit = { keepLayout }).single()
                val urls = env.repository.currentSnapshot.chapters.filter { it.mangaId == first.mangaId }.map { it.url }.sorted()
                val publication = env.foundation.publications.all().single()
                assertEquals(AcquisitionOrigin.LocalEpub, publication.acquisitions.single().origin)
                env.restoreWithoutBodies()
                assertTrue(!env.readable(urls.first()))

                val mangaId = if (inBatch) {
                    env.batch(ImportedDocument("外傳.epub", book)).imported.single().mangaId
                } else {
                    env.manager.importLocalDocuments(listOf(ImportedDocument("外傳.epub", book)), chooseTextSplit = { keepLayout }).single().mangaId
                }

                assertEquals(first.mangaId, mangaId)
                assertEquals(1, env.foundation.publications.all().size, "no second title (batch=$inBatch)")
                assertEquals(publication.key, env.foundation.publications.all().single().key)
                assertEquals(listOf(AcquisitionAvailability.AVAILABLE), env.availability())
                assertEquals(urls, env.repository.currentSnapshot.chapters.filter { it.mangaId == first.mangaId }.map { it.url }.sorted())
                assertTrue(env.readable(urls.first()))
            }
        }
    }

    @Test
    fun anEpubHeldInItsLayoutWithoutItsBodyIsRefilledAsItWasHeldWhateverTheImportCutsByDefault() = runTest {
        for (heldSplit in listOf(false, true)) {
            withEnv { env ->
                val controller = LocalTypedContentController(env.foundation, BoundedEpubArchiveExtractor(), { 1 })
                // An earlier version imported it unsplit (or cut by its navigation); today's import of a file cuts by chapters (or not).
                val first = controller.prepare(ImportedDocument("外傳.epub", book), splitByDefault = heldSplit).also { assertTrue(it.commit()) }
                val urls = first.content.chapters.map { it.chapterUrl }
                env.restoreWithoutBodies()
                assertTrue(urls.none { controller.isCommitted(it) })

                val again = controller.prepare(
                    ImportedDocument("外傳.epub", book),
                    splitByDefault = !heldSplit,
                    splitRequest = LocalTextSplitRequest(reuseHeld = true),
                ).also { assertTrue(it.commit()) }

                assertEquals(urls, again.content.chapters.map { it.chapterUrl }, "held split=$heldSplit")
                assertEquals(1, env.foundation.publications.all().size)
                assertEquals(listOf(AcquisitionAvailability.AVAILABLE), env.availability())
                assertTrue(urls.all { controller.isCommitted(it) })
            }
        }
    }

    @Test
    fun aRichTextWithItsBodyIsKeptAsItIsWhenItsFileIsInABatch() = runTest {
        withEnv { env ->
            val first = env.manager.importLocalDocuments(listOf(ImportedDocument("外傳.epub", book)), chooseTextSplit = ::confirmAdjusted).single()
            val log = env.batch(ImportedDocument("外傳.epub", book))
            assertEquals(first.mangaId, log.imported.single().mangaId)
            assertEquals(1, env.foundation.publications.all().size)
            assertNotEquals(0, env.firstChapterUrl().length)
        }
    }
}
