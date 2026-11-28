@file:OptIn(dev.shinsou.kmp.testing.TestOnlyApi::class)

package dev.shinsou.kmp.local

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.shinsou.kmp.content.ContentFoundationRuntime
import dev.shinsou.kmp.content.DataContentTestAccess
import dev.shinsou.kmp.content.acquisition.EPUB_RENDERER_MAX_DOCUMENT_BYTES
import dev.shinsou.kmp.content.acquisition.EpubAcquisitionException
import dev.shinsou.kmp.content.acquisition.EpubArchiveEntry
import dev.shinsou.kmp.content.acquisition.EpubArchiveExtractor
import dev.shinsou.kmp.content.acquisition.isLargeTextPlanVersion
import dev.shinsou.kmp.content.transaction.ContentSyncMode
import dev.shinsou.kmp.content.transaction.ContentTransactionFailurePoint
import dev.shinsou.kmp.contract.ImportedDocument
import dev.shinsou.kmp.contract.LocalTextSplitChoice
import dev.shinsou.kmp.contract.LocalTextSplitQuestion
import dev.shinsou.kmp.data.ShinsouRepository
import dev.shinsou.kmp.domain.model.AcquisitionOrigin
import dev.shinsou.kmp.files.AppFileSystem
import dev.shinsou.kmp.files.KeyValueStore
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/**
 * docs/architecture/0012, the first batch of fixes of the extreme-EPUB stress test, as an import sees them: a book is never imported to be read
 * in a layout the renderer cannot open a document of (problem 4), a failed import leaves no body in the store and says why it failed
 * (problem 6), and a navigation with line breaks in its labels imports (problem 3).
 */
class LocalEpubImportLimitsTest {
    private class Env(val foundation: ContentFoundationRuntime, val repository: ShinsouRepository) {
        val books = HashMap<String, List<EpubArchiveEntry>>()
        val extractor = EpubArchiveExtractor { bytes, _ -> books.getValue(bytes.decodeToString().removePrefix("epub:")) }

        fun add(name: String, book: SyntheticEpub): ImportedDocument {
            books[name] = book.entries()
            return ImportedDocument("$name.epub", "epub:$name".encodeToByteArray())
        }

        fun manager() = LocalContentManager(
            repository,
            NoFiles(),
            contentFoundation = foundation,
            epubArchiveExtractor = extractor,
            migrationStore = MemoryStore(),
        )

        fun origin() = foundation.publications.all().singleOrNull()?.acquisitions?.single()?.origin
    }

    private val keepLayout: suspend (LocalTextSplitQuestion) -> LocalTextSplitChoice? =
        { _ -> LocalTextSplitChoice(planJson = "", keepEpubLayout = true) }

    private suspend fun <T> withEnv(block: suspend (Env) -> T): T {
        val directory = Files.createTempDirectory("shinsou-epub-limits")
        val driver = JdbcSqliteDriver("jdbc:sqlite:${directory.resolve("content.sqlite").toAbsolutePath()}")
        try {
            // With a content directory, as the apps have: a document larger than a string of it may be held is read from a scratch file there.
            val foundation = ContentFoundationRuntime(
                driver,
                contentBlobDirectoryPath = directory.resolve("content-blobs").toString(),
                syncModeProvider = { ContentSyncMode.V2_ACTIVE },
            )
            return block(Env(foundation, ShinsouRepository()))
        } finally {
            driver.close()
            directory.toFile().deleteRecursively()
        }
    }

    /** A book of two documents, one of which is a little more than the renderer opens. */
    private fun bookWithAnOversizeDocument(fixedLayout: Boolean = false) = SyntheticEpub(
        documents = 2,
        imageEvery = 0,
        navLabels = mapOf(0 to "One", 1 to "Two"),
        fixedLayout = fixedLayout,
        // Paragraphs of a thousand characters: a little over 8 MiB of them is thousands of blocks, not more than a document read in parts may have.
        body = { index -> if (index == 0) "<p>${"x".repeat(1_000)}</p>".repeat((EPUB_RENDERER_MAX_DOCUMENT_BYTES / 1_007).toInt() + 10) else "<p>short</p>" },
    )

    // ---- problem 4: never imported to be opened by nothing ----

    @Test
    fun theLayoutIsNotOfferedForABookWithADocumentTheRendererWouldNotOpen() = runTest {
        withEnv { env ->
            val questions = mutableListOf<LocalTextSplitQuestion>()
            val imported = env.manager().importLocalDocuments(
                listOf(env.add("big", bookWithAnOversizeDocument())),
                chooseTextSplit = { question ->
                    questions += question
                    TextSplitEditor(question).view().plan().toLocalTextSplitChoice()
                },
            ).single()

            assertFalse(questions.single().offersEpubLayout, "the layout would import and not open")
            assertEquals(AcquisitionOrigin.LocalText, env.origin(), "it is read as rich text")
            assertTrue(env.repository.currentSnapshot.chapters.any { it.mangaId == imported.mangaId })
        }
    }

    @Test
    fun aBookThatIsNotAskedAboutIsReadAsRichTextWhenItsLayoutCannotShowIt() = runTest {
        withEnv { env ->
            env.manager().importLocalDocuments(listOf(env.add("big", bookWithAnOversizeDocument())))

            assertEquals(AcquisitionOrigin.LocalText, env.origin())
        }
    }

    @Test
    fun aDocumentOverWhatMayBeHeldWithMoreBlocksThanAnyDocumentMayHaveIsRefusedWithItsSizeAndTheLimit() = runTest {
        withEnv { env ->
            // Over 8 MiB, so it is read in parts, and a million blocks, more than a document read so may have (250,000): refused, not run out of memory.
            val dense = SyntheticEpub(
                documents = 2,
                imageEvery = 0,
                navLabels = mapOf(0 to "One", 1 to "Two"),
                body = { index -> if (index == 0) "<p>x</p>".repeat((EPUB_RENDERER_MAX_DOCUMENT_BYTES / 8).toInt() + 1_000) else "<p>short</p>" },
            )
            val refused = assertFailsWith<LocalContentImportException> {
                env.manager().importLocalDocuments(listOf(env.add("dense", dense)))
            }

            assertEquals(LocalImportFailureReason.FILE_TOO_LARGE, refused.reason)
            val message = refused.message.orEmpty()
            assertTrue("ch0000.xhtml" in message, message)
            assertTrue("${EPUB_RENDERER_MAX_DOCUMENT_BYTES}" in message, message)
            assertTrue(env.foundation.publications.all().isEmpty())
            assertEquals(0, env.foundation.blobStore.count)
        }
    }

    @Test
    fun aBookOfDocumentsTheRendererOpensWithMoreMarkupInAllThanMayBeHeldIsReadInParts() = runTest {
        withEnv { env ->
            // Documents of 6 MB each (under the 8 MiB of the renderer): two of them are 12 MB of markup, which may be held (16 MiB); three are 18 MB, which may not.
            fun book(documents: Int) = SyntheticEpub(
                documents = documents,
                imageEvery = 0,
                navLabels = (0 until documents).associateWith { "Chapter ${it + 1}" },
                body = { "<p>${"y".repeat(1_000)}</p>".repeat(6_000) },
            )
            suspend fun detectorOf(name: String, documents: Int): Int {
                var question: LocalTextSplitQuestion? = null
                env.manager().importLocalDocuments(
                    listOf(env.add(name, book(documents))),
                    chooseTextSplit = { asked ->
                        question = asked
                        keepLayout(asked)
                    },
                )
                return assertNotNull(question).detectorVersion
            }

            assertFalse(isLargeTextPlanVersion(detectorOf("held", 2)), "12 MB of markup is read whole, as before")
            assertTrue(isLargeTextPlanVersion(detectorOf("parts", 3)), "18 MB of markup in documents of 6 MB is read in parts")
        }
    }

    @Test
    fun aBookThatNeedsItsLayoutAndHasADocumentTooLargeForItIsRefusedWithTheDocumentItsSizeAndTheLimit() = runTest {
        withEnv { env ->
            val refused = assertFailsWith<LocalContentImportException> {
                env.manager().importLocalDocuments(
                    listOf(env.add("fixed", bookWithAnOversizeDocument(fixedLayout = true))),
                    chooseTextSplit = keepLayout,
                )
            }

            assertEquals(LocalImportFailureReason.FILE_TOO_LARGE, refused.reason)
            val message = refused.message.orEmpty()
            assertTrue("ch0000.xhtml" in message, message)
            assertTrue("${EPUB_RENDERER_MAX_DOCUMENT_BYTES}" in message, message)
            assertTrue(env.foundation.publications.all().isEmpty())
            assertEquals(0, env.foundation.blobStore.count)
        }
    }

    @Test
    fun aBookWithDocumentsTheRendererOpensKeepsTheLayoutAsBefore() = runTest {
        withEnv { env ->
            val questions = mutableListOf<LocalTextSplitQuestion>()
            env.manager().importLocalDocuments(
                listOf(env.add("small", SyntheticEpub(documents = 3, imageEvery = 0, navLabels = mapOf(0 to "One", 1 to "Two", 2 to "Three")))),
                chooseTextSplit = { question ->
                    questions += question
                    keepLayout(question)
                },
            )

            assertTrue(questions.single().offersEpubLayout)
            assertEquals(AcquisitionOrigin.LocalEpub, env.origin())
        }
    }

    // ---- problem 6: a failed import leaves nothing, and says why ----

    @Test
    fun anImportThatRanOutOfMemoryInItsCommitLeavesNoBodyAndIsReportedAsOutOfMemory() = runTest {
        withEnv { env ->
            val book = SyntheticEpub(documents = 4, navLabels = mapOf(0 to "One", 2 to "Two"))
            DataContentTestAccess.injectTransactionFailure(env.foundation, ContentTransactionFailurePoint.AFTER_BLOB_ATTACHMENT_WRITE, outOfMemory = true)

            val failure = assertFailsWith<LocalContentImportException> {
                env.manager().importLocalDocuments(listOf(env.add("novel", book)), chooseTextSplit = keepLayout)
            }

            assertEquals(LocalImportFailureReason.OUT_OF_MEMORY, failure.reason)
            assertFalse("heap" in failure.message.orEmpty(), "the user is not shown the text of the error: ${failure.message}")
            assertTrue(env.foundation.publications.all().isEmpty())
            assertEquals(0, env.foundation.blobStore.count, "no orphan body is left to the recovery")
            assertEquals(0, env.foundation.blobStore.pendingReceiptCount)

            // The same file imports afterwards, as if nothing had happened.
            DataContentTestAccess.injectTransactionFailure(env.foundation, null)
            env.manager().importLocalDocuments(listOf(env.add("novel", book)), chooseTextSplit = keepLayout)
            assertEquals(AcquisitionOrigin.LocalEpub, env.origin())
        }
    }

    @Test
    fun anImportThatFailedInItsCommitLeavesNoBodyEither() = runTest {
        withEnv { env ->
            val book = SyntheticEpub(documents = 3, navLabels = mapOf(0 to "One", 1 to "Two"))
            DataContentTestAccess.injectTransactionFailure(env.foundation, ContentTransactionFailurePoint.AFTER_PUBLICATION_WRITE)

            val failure = assertFailsWith<LocalContentImportException> {
                env.manager().importLocalDocuments(listOf(env.add("novel", book)), chooseTextSplit = keepLayout)
            }

            assertEquals(LocalImportFailureReason.UNKNOWN, failure.reason)
            assertEquals(0, env.foundation.blobStore.count)
            assertEquals(0, env.foundation.blobStore.pendingReceiptCount)
        }
    }

    @Test
    fun aFailureIsSortedByWhatCausedIt() {
        fun reason(error: Throwable) = failureReasonOf(RuntimeException("wrapper", error))

        assertEquals(LocalImportFailureReason.OUT_OF_MEMORY, reason(OutOfMemoryError("Java heap space")))
        assertEquals(LocalImportFailureReason.FILE_TOO_LARGE, reason(EpubAcquisitionException.PersistenceLimitExceeded("too many")))
        assertEquals(LocalImportFailureReason.FILE_TOO_LARGE, reason(EpubAcquisitionException.XmlPartTooLarge("a.opf", 70_000_000, 67_108_864)))
        assertEquals(LocalImportFailureReason.FILE_TOO_LARGE, reason(EpubAcquisitionException.LineTooLong("a.xhtml", 33_554_433, 33_554_432)))
        assertEquals(LocalImportFailureReason.FILE_TOO_LARGE, reason(EpubAcquisitionException.InvalidArchive("EPUB archive exceeds the configured size limit")))
        assertEquals(LocalImportFailureReason.INVALID_FORMAT, reason(EpubAcquisitionException.InvalidPackage("EPUB package has no manifest")))
        assertEquals(LocalImportFailureReason.INVALID_FORMAT, reason(EpubAcquisitionException.InvalidArchive("EPUB contains a duplicate entry path: a")))
        assertEquals(LocalImportFailureReason.UNKNOWN, reason(IllegalStateException("something else")))
        // The reason of an exception that carries one is kept when another wraps it.
        assertEquals(
            LocalImportFailureReason.FILE_TOO_LARGE,
            failureReasonOf(IllegalStateException("outer", LocalContentImportException("inner", reason = LocalImportFailureReason.FILE_TOO_LARGE))),
        )
    }

    @Test
    fun anOutOfMemoryErrorIsReportedWithoutItsOwnText() {
        val failure = importFailure("Unable to import “novel.epub”", OutOfMemoryError("Java heap space"))

        assertEquals(LocalImportFailureReason.OUT_OF_MEMORY, failure.reason)
        assertFalse("heap" in failure.message.orEmpty())
        assertNotNull(failure.cause)
        assertNull(importFailure("x", IllegalStateException()).cause?.cause)
    }

    // ---- problem 3: a pretty-printed navigation ----

    @Test
    fun aNavigationWhoseLabelsHaveLineBreaksAndTabsImportsWithOneSpaceInTheirPlace() = runTest {
        withEnv { env ->
            val book = SyntheticEpub(
                documents = 3,
                imageEvery = 0,
                navLabels = mapOf(0 to "Chapter\n    One", 1 to "Chapter\tTwo", 2 to "Chapter\u0085Three"),
            )
            val manager = env.manager()
            manager.importLocalDocuments(listOf(env.add("pretty", book)), chooseTextSplit = keepLayout)

            val titles = env.repository.currentSnapshot.chapters.sortedBy { it.chapterNumber }.map { it.name }
            assertEquals(listOf("Chapter One", "Chapter Two", "Chapter Three"), titles)
        }
    }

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
