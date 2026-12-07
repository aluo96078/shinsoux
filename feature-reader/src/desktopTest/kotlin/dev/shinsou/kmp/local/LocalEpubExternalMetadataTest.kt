@file:OptIn(dev.shinsou.kmp.testing.TestOnlyApi::class)

package dev.shinsou.kmp.local

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.shinsou.kmp.content.ContentFoundationRuntime
import dev.shinsou.kmp.content.DataContentTestAccess
import dev.shinsou.kmp.content.acquisition.EpubArchiveEntry
import dev.shinsou.kmp.content.acquisition.EpubArchiveExtractor
import dev.shinsou.kmp.content.acquisition.EpubSplitBudget
import dev.shinsou.kmp.content.transaction.ContentSyncMode
import dev.shinsou.kmp.content.transaction.ContentTransactionFailurePoint
import dev.shinsou.kmp.contract.ImportedDocument
import dev.shinsou.kmp.contract.LocalTextSplitChoice
import dev.shinsou.kmp.contract.LocalTextSplitQuestion
import dev.shinsou.kmp.data.ShinsouRepository
import dev.shinsou.kmp.domain.content.EpubSpineNavigation
import dev.shinsou.kmp.domain.content.ExternalEpubSpine
import dev.shinsou.kmp.domain.model.Publication
import dev.shinsou.kmp.files.AppFileSystem
import dev.shinsou.kmp.files.KeyValueStore
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/**
 * docs/architecture/0011 section 6.2 as an import, a reader, a restart, a crash and a removal see it: a split EPUB with more metadata
 * than the rows of its chapters hold keeps each chapter's package graph in a metadata blob. The budget is lowered so that a book of a
 * few dozen documents is one (the real one is 16 million characters, about 12,000 spine documents).
 */
class LocalEpubExternalMetadataTest {
    private val small = EpubSplitBudget(maximumRowChars = 30_000, maximumTotalChars = 30_000)

    private class Env(val directory: Path, var driver: JdbcSqliteDriver) {
        var foundation: ContentFoundationRuntime = open()
        val repository = ShinsouRepository()
        val books = HashMap<String, List<EpubArchiveEntry>>()
        val extractor = EpubArchiveExtractor { bytes, _ -> books.getValue(bytes.decodeToString().removePrefix("epub:")) }

        fun open() = ContentFoundationRuntime(
            driver,
            contentBlobDirectoryPath = directory.resolve("content-blobs").toString(),
            syncModeProvider = { ContentSyncMode.V2_ACTIVE },
        )

        /** The app started again: the same database and blob directory, a new runtime. */
        fun restart() {
            driver.close()
            driver = JdbcSqliteDriver("jdbc:sqlite:${directory.resolve("content.sqlite").toAbsolutePath()}")
            foundation = open()
        }

        fun add(name: String, book: SyntheticEpub): ImportedDocument {
            books[name] = book.entries()
            return ImportedDocument("$name.epub", "epub:$name".encodeToByteArray())
        }

        fun manager(budget: EpubSplitBudget) = LocalContentManager(
            repository,
            NoFiles(),
            contentFoundation = foundation,
            epubArchiveExtractor = extractor,
            migrationStore = MemoryStore(),
            epubSplitBudget = budget,
        )

        fun publication(): Publication = assertNotNull(foundation.publications.all().singleOrNull())

        fun schemaFormat(): Long = driver.executeQuery(
            null,
            "SELECT format_version FROM content_transaction_schema WHERE singleton_id = 1",
            { cursor -> QueryResult.Value(if (cursor.next().value) cursor.getLong(0) else null) },
            0,
        ).value ?: -1
    }

    private val keepLayout: suspend (LocalTextSplitQuestion) -> LocalTextSplitChoice? =
        { _ -> LocalTextSplitChoice(planJson = "", keepEpubLayout = true) }

    private fun book(documents: Int = 60) = SyntheticEpub(
        documents = documents,
        imageEvery = 2,
        navLabels = (0 until documents).associateWith { "Chapter ${it + 1}" },
    )

    private suspend fun <T> withEnv(block: suspend (Env) -> T): T {
        val directory = Files.createTempDirectory("shinsou-epub-external")
        val env = Env(directory, JdbcSqliteDriver("jdbc:sqlite:${directory.resolve("content.sqlite").toAbsolutePath()}"))
        val watch = CiBudget.watch("external metadata epub test")
        try {
            return block(env)
        } finally {
            watch.close()
            env.driver.close()
            directory.toFile().deleteRecursively()
        }
    }

    private suspend fun Env.openChapter(mangaId: Long, chapterId: Long): EpubSpineNavigation {
        val session = assertNotNull(manager(small).loadReaderChapter(mangaId, chapterId).typedSession)
        return session.content.navigation as EpubSpineNavigation
    }

    @Test
    fun aBookOverItsRowsIsStoredWithMetadataBlobsAndEveryChapterOpensAgainAfterARestart() = runTest(timeout = CiBudget.testTimeout) {
        withEnv { env ->
            assertEquals(5, env.schemaFormat(), "a new database is of the format every app reads")
            val imported = env.manager(small).importLocalDocuments(listOf(env.add("many", book())), chooseTextSplit = keepLayout).single()

            val units = env.publication().acquisitions.single().units
            assertEquals(60, units.size)
            assertTrue(units.all { unit -> unit.latestManifest!!.representations.single() is ExternalEpubSpine })
            assertEquals(6, env.schemaFormat(), "the first stub marks the database for the format that reads it")

            val chapters = env.repository.currentSnapshot.chapters.filter { it.mangaId == imported.mangaId }.sortedBy { it.chapterNumber }
            assertEquals(60, chapters.size)
            val first = env.openChapter(imported.mangaId, chapters.first().id)
            val last = env.openChapter(imported.mangaId, chapters.last().id)
            assertEquals(1, first.itemCount)
            assertTrue(last.representation.packageGraph.navigation.flatMap { it.points }.any { it.label == "Chapter 60" }, "the chapter's own entries")

            env.restart()
            val again = env.openChapter(imported.mangaId, chapters[30].id)
            assertTrue(again.representation.packageGraph.navigation.flatMap { it.points }.any { it.label == "Chapter 31" })
            assertEquals(6, env.schemaFormat())
        }
    }

    @Test
    fun aBookTheRowsHoldIsStoredAsBeforeAndLeavesTheDatabaseInItsFormat() = runTest(timeout = CiBudget.testTimeout) {
        withEnv { env ->
            env.manager(EpubSplitBudget()).importLocalDocuments(listOf(env.add("few", book())), chooseTextSplit = keepLayout)
            assertTrue(env.publication().acquisitions.single().units.none { it.latestManifest!!.hasExternalMetadata })
            assertEquals(5, env.schemaFormat())
        }
    }

    @Test
    fun removingTheBodiesOfTheBookFreesEveryBlobItsMetadataBlobsToo() = runTest(timeout = CiBudget.testTimeout) {
        withEnv { env ->
            env.manager(small).importLocalDocuments(listOf(env.add("many", book())), chooseTextSplit = keepLayout)
            val publication = env.publication()
            val metadataBlobs = publication.acquisitions.single().units.map { (it.latestManifest!!.representations.single() as ExternalEpubSpine).metadata }
            assertTrue(metadataBlobs.all(env.foundation.blobStore::contains))

            val purged = env.foundation.transactions.purgeLocalPublicationBodies(publication.key, forgetCommitIdsOf = { emptySet() })
            assertTrue(metadataBlobs.all { it in purged.removedBlobs }, "the metadata blobs are given up with the chapters")
            env.foundation.blobStore.deleteUnreferencedNow(purged.removedBlobs)

            assertEquals(0, env.foundation.blobStore.count)
            assertEquals(0L, sizeOf(env.directory.resolve("content-blobs").resolve("objects")))
        }
    }

    @Test
    fun aCommitThatFailsHalfwayLeavesNothingAndNoMarkAndTheSameFileImportsAfter() = runTest(timeout = CiBudget.testTimeout) {
        withEnv { env ->
            listOf(
                ContentTransactionFailurePoint.AFTER_EACH_BLOB_ATTACHMENT_WRITE,
                ContentTransactionFailurePoint.AFTER_PUBLICATION_WRITE,
            ).forEach { point ->
                DataContentTestAccess.injectTransactionFailure(env.foundation, point)
                assertFailsWith<LocalContentImportException> {
                    env.manager(small).importLocalDocuments(listOf(env.add("many", book())), chooseTextSplit = keepLayout)
                }
                assertTrue(env.foundation.publications.all().isEmpty(), "$point")
                assertEquals(0, env.foundation.blobStore.count, "$point: no orphan metadata blob")
                assertEquals(0, env.foundation.blobStore.pendingReceiptCount)
                assertEquals(5, env.schemaFormat(), "$point: the mark is rolled back with the rows")
            }
            DataContentTestAccess.injectTransactionFailure(env.foundation, null)
            env.restart()
            env.manager(small).importLocalDocuments(listOf(env.add("many", book())), chooseTextSplit = keepLayout)
            assertEquals(60, env.publication().acquisitions.single().units.size)
            assertEquals(6, env.schemaFormat())
        }
    }

    @Test
    fun anImportCancelledAfterItsBlobsAreWrittenGoesOnWithTheSameMetadataBlobs() = runTest(timeout = CiBudget.testTimeout) {
        withEnv { env ->
            env.manager(small).importLocalDocuments(listOf(env.add("many", book())), chooseTextSplit = keepLayout)
            val first = env.publication().acquisitions.single().units.map { it.latestManifest }
            // The same file again finds the title it is (the same ids, the same metadata blobs): nothing is written twice.
            val blobs = env.foundation.blobStore.count
            env.manager(small).importLocalDocuments(listOf(env.add("many", book())), chooseTextSplit = keepLayout)
            assertEquals(first, env.publication().acquisitions.single().units.map { it.latestManifest })
            assertEquals(blobs, env.foundation.blobStore.count)
        }
    }

    private fun sizeOf(path: Path): Long =
        if (!Files.exists(path)) 0 else Files.walk(path).use { paths -> paths.filter(Files::isRegularFile).mapToLong(Files::size).sum() }

    private class MemoryStore : KeyValueStore {
        private val values = HashMap<String, String>()
        override suspend fun getString(key: String): String? = values[key]
        override suspend fun putString(key: String, value: String) {
            values[key] = value
        }
        override suspend fun remove(key: String) {
            values.remove(key)
        }
    }

    private class NoFiles : AppFileSystem {
        override suspend fun write(relativePath: String, bytes: ByteArray) = Unit
        override suspend fun read(relativePath: String): ByteArray? = null
        override suspend fun exists(relativePath: String): Boolean = false
        override suspend fun delete(relativePath: String): Boolean = false
        override suspend fun deleteTree(relativeDirectory: String): Boolean = false
        override suspend fun list(relativeDirectory: String): List<String> = emptyList()
        override fun uri(relativePath: String): String = "memory://$relativePath"
    }
}
