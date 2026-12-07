package dev.shinsou.kmp.local

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.shinsou.kmp.content.ContentFoundationRuntime
import dev.shinsou.kmp.content.acquisition.BoundedEpubArchiveExtractor
import dev.shinsou.kmp.content.acquisition.isLargeTextPlanVersion
import dev.shinsou.kmp.content.acquisition.EpubReadingAnalysis
import dev.shinsou.kmp.content.transaction.ContentSyncMode
import dev.shinsou.kmp.contract.ImportedDocument
import dev.shinsou.kmp.contract.LocalEpubLayoutReason
import dev.shinsou.kmp.contract.LocalEpubReadingClass
import dev.shinsou.kmp.contract.LocalTextSplitChoice
import dev.shinsou.kmp.contract.LocalTextSplitQuestion
import dev.shinsou.kmp.data.ShinsouRepository
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/**
 * An EPUB over the size the rich text reading took before docs/architecture/0011 stage S7: it is read as text a document at a time and
 * offered as rich text, and imports in its own layout when the user keeps it; its archive is read in parts from the store. The limit is
 * lowered to 1 MiB so a book of a few MiB is "large".
 */
class LocalLargeEpubImportTest {
    private class Env(val foundation: ContentFoundationRuntime, val repository: ShinsouRepository, val legacyBytes: Long) {
        val extractor = BoundedEpubArchiveExtractor()
        val controller = LocalTypedContentController(foundation, extractor, { 1_000 }, legacyEpubBytes = legacyBytes)

        fun manager(legacyEpubBytes: Long = legacyBytes) = LocalContentManager(
            repository,
            PerfNoFiles(),
            contentFoundation = foundation,
            epubArchiveExtractor = extractor,
            migrationStore = PerfMemoryStore(),
            legacyEpubBytes = legacyEpubBytes,
        )
    }

    private fun withEnv(legacyBytes: Long = 1024L * 1024, block: suspend (Env) -> Unit) = runTest {
        val directory = Files.createTempDirectory("shinsou-large-epub")
        val driver = JdbcSqliteDriver("jdbc:sqlite:${directory.resolve("content.sqlite").toAbsolutePath()}")
        try {
            val foundation = ContentFoundationRuntime(
                driver,
                contentBlobDirectoryPath = directory.resolve("content-blobs").toString(),
                syncModeProvider = { ContentSyncMode.V2_ACTIVE },
            )
            block(Env(foundation, ShinsouRepository(), legacyBytes))
        } finally {
            driver.close()
            directory.toFile().deleteRecursively()
        }
    }

    /** About 4 MiB: text documents of 40 KB and pictures of 300 KB. */
    private fun book() = SyntheticEpubSource(textDocuments = 12, textBytesPerDocument = 40_000, images = 10, imageBytes = 300_000, seed = 3)

    @Test
    fun aLargeBookIsOfferedItsRichTextAndImportsAsAnEpubWhenTheUserKeepsItsLayout() = withEnv { env ->
        val source = book()
        assertTrue(source.byteSize > 1024L * 1024)
        var question: LocalTextSplitQuestion? = null
        val result = env.manager().importLocalDocuments(
            listOf(ImportedDocument("large.epub", source)),
            chooseTextSplit = { asked ->
                question = asked
                LocalTextSplitChoice(planJson = "", keepEpubLayout = true)
            },
        ).single()

        val asked = assertNotNull(question)
        // It is read as text (a document at a time, on disk), so the user is offered the chapters of its rich text, not told it cannot be.
        assertEquals(LocalEpubReadingClass.RICH, asked.readingClass)
        assertTrue(asked.detected.size >= 2 && isLargeTextPlanVersion(asked.detectorVersion))
        assertEquals(0, env.foundation.importScratch?.path?.let { java.io.File(it).list()?.size } ?: 0, "the files of the book are gone with the import")
        val chapters = env.repository.currentSnapshot.chapters.filter { it.mangaId == result.mangaId }
        assertEquals(12, chapters.size, "one chapter per navigation entry, as any EPUB")
        // The archive is kept whole, and every entry is a blob of its own.
        val archive = env.foundation.publications.all().single().acquisitions.single().units.first().latestManifest!!
            .representations.single().let { it as dev.shinsou.kmp.domain.content.ContentRepresentation.EpubSpine }.packageGraph.archive
        assertEquals(source.byteSize, archive.byteSize)
        assertTrue(env.foundation.blobStore.verify(archive))
    }

    @Test
    fun aLargeBookImportsWithoutAQuestionWhenNobodyIsAsked() = withEnv { env ->
        val result = env.manager().importLocalDocuments(listOf(ImportedDocument("large.epub", book()))).single()
        assertEquals(12, env.repository.currentSnapshot.chapters.count { it.mangaId == result.mangaId })
    }

    @Test
    fun aBookWithinTheLimitIsNotToldItIsLarge() = withEnv(legacyBytes = 64L * 1024 * 1024) { env ->
        var question: LocalTextSplitQuestion? = null
        env.manager().importLocalDocuments(
            listOf(ImportedDocument("small.epub", book())),
            chooseTextSplit = { asked ->
                question = asked
                LocalTextSplitChoice(planJson = "", keepEpubLayout = true)
            },
        )
        assertTrue(question?.layoutReason != LocalEpubLayoutReason.LARGE_BOOK)
    }

    @Test
    fun anEpubStoredAsOneUnitIsCutByItsNavigationFromAnArchiveReadInPartsNeverHeldWhole() = withEnv { env ->
        // The readers of a stored body hold at most 1 KiB: the 4 MiB archive could not be read whole, so it is read in parts.
        val controller = LocalTypedContentController(
            env.foundation, env.extractor, { 1_000 },
            legacyEpubBytes = env.legacyBytes,
            readBounds = LocalReadBounds(textUnitBytes = 1024, epubBytes = 1024),
        )
        val unsplit = controller.prepare(ImportedDocument("large.epub", book()))
        assertTrue(unsplit.commit())
        val key = assertNotNull(TypedLocalChapterReference.parse(unsplit.content.chapterUrl)).publicationKey
        val stored = assertNotNull(controller.storedEpubs.read(key))
        assertTrue(stored.archive.byteSize > 1024L * 1024)

        val cut = controller.prepareEpubResplit(stored)
        assertTrue(cut.commit())
        assertEquals(2, env.foundation.publications.all().size, "the unsplit book and the book cut by its navigation")
        assertEquals(12, env.foundation.publications.all().maxOf { it.acquisitions.single().units.size })

        // Reading it as text is a document at a time, from the bodies in the store: the book is on disk, and its plans cut it.
        val reading = controller.storedEpubs.readingOf(assertNotNull(controller.storedEpubs.readBook(key)))
        try {
            val readable = reading.analysis as EpubReadingAnalysis.ReadableLarge
            assertTrue(readable.book.isLarge)
            assertTrue(assertNotNull(reading.plans).defaultPlan.chapters.size >= 2)
        } finally {
            reading.close()
        }
        assertEquals(0, env.foundation.importScratch?.path?.let { java.io.File(it).list()?.size } ?: 0)
    }

    @Test
    fun theStoredArchiveIsOpenedForReadingAtAnyOffsetAndCloses() = withEnv { env ->
        val unsplit = env.controller.prepare(ImportedDocument("large.epub", book()))
        assertTrue(unsplit.commit())
        val key = assertNotNull(TypedLocalChapterReference.parse(unsplit.content.chapterUrl)).publicationKey
        val stored = assertNotNull(env.controller.storedEpubs.read(key))
        val archive = env.controller.storedEpubs.openArchive(stored)
        try {
            val original = book()
            assertEquals(original.byteSize, archive.source.byteSize)
            listOf(0L, 12_345L, original.byteSize - 700).forEach { offset ->
                assertEquals(original.read(offset, 600).toList(), archive.source.read(offset, 600).toList(), "at $offset")
            }
        } finally {
            archive.close()
        }
    }
}
