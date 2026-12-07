package dev.shinsou.kmp.local

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.shinsou.kmp.content.ContentFoundationRuntime
import dev.shinsou.kmp.content.acquisition.SyncedLocalSource
import dev.shinsou.kmp.content.acquisition.TextSplitPlan
import dev.shinsou.kmp.content.transaction.ContentSyncMode
import dev.shinsou.kmp.contract.ImportedDocument
import dev.shinsou.kmp.domain.model.Publication
import kotlinx.coroutines.test.runTest
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * docs/reports/0013 section 9.H, round 4 finding 5: the title a book's chapters were found under is kept with its plan, and sync tells another
 * device of it, so the same file imported there under any name is the same publication (same chapter ids), not a second book.
 */
class LocalTitleHintSyncTest {
    private val body = "他走在回家的路上，想著今天發生的事情，心裡有些不安，卻又說不出為什麼。".repeat(6)
    private val text = (1..3).joinToString("\n\n") { "玻璃之城第${it}章\n\n$body" } + "\n"
    private val bytes get() = text.encodeToByteArray()

    private fun firstPlanOf(foundation: ContentFoundationRuntime): TextSplitPlan =
        TextSplitPlan.fromCanonicalJson(assertNotNull(foundation.publications.all().single().acquisitions.single().splitPlanJson))

    private fun sourceOf(publication: Publication, withPlan: Boolean): SyncedLocalSource {
        val json = publication.acquisitions.single().splitPlanJson
        if (json == null) return SyncedLocalSource(publication.key, publication.title, null, null)
        val plan = TextSplitPlan.fromCanonicalJson(json)
        return SyncedLocalSource(publication.key, plan.titleHint, if (withPlan) json else null, plan.digest())
    }

    @Test
    fun theTitleTheChaptersWereFoundUnderIsKeptWithThePlanAndIsNoPartOfItsDigest() = runTest {
        withFoundation { foundation ->
            val first = controller(foundation).prepare(ImportedDocument("玻璃之城.txt", bytes), splitByDefault = true)
            assertTrue(first.commit())
            assertEquals(3, first.content.chapters.size)
            val plan = firstPlanOf(foundation)
            assertEquals("玻璃之城", plan.titleHint)
            assertEquals(plan.withoutTitleHint().digest(), plan.digest(), "the digest is the chapters'")
            assertTrue(plan.canonicalJson().contains("\"titleHint\":\"玻璃之城\""))
            assertTrue(!plan.withoutTitleHint().canonicalJson().contains("titleHint"), "a plan with none is the JSON it always was")
            // What the stored text is cut again under is that title, whatever the book is called now.
            val stored = assertNotNull(controller(foundation).storedTexts.read(foundation.publications.all().single().key))
            assertEquals("玻璃之城", stored.detectionTitle)
            assertEquals("玻璃之城", tocTitleHintOf("改名了", plan.canonicalJson()))
            assertEquals("改名了", tocTitleHintOf("改名了", null))
        }
    }

    @Test
    fun withoutSyncTheSameBytesUnderAnotherNameAreAnotherBook() = runTest {
        withFoundation { a ->
            withFoundation { b ->
                val first = controller(a).prepare(ImportedDocument("玻璃之城.txt", bytes), splitByDefault = true).also { assertTrue(it.commit()) }
                val second = controller(b).prepare(ImportedDocument("renamed.txt", bytes), splitByDefault = true).also { assertTrue(it.commit()) }
                assertNotEquals(first.content.chapters.size, second.content.chapters.size)
                assertNotEquals(a.publications.all().single().key, b.publications.all().single().key)
            }
        }
    }

    @Test
    fun withTheSourceFromSyncTheSameBytesUnderAnotherNameAreTheSamePublicationWithTheSameChapters() = runTest {
        for (withPlan in listOf(true, false)) {
            withFoundation { a ->
                withFoundation { b ->
                    val first = controller(a).prepare(ImportedDocument("玻璃之城.txt", bytes), splitByDefault = true).also { assertTrue(it.commit()) }
                    val published = a.publications.all().single()
                    val synced = sourceOf(published, withPlan)
                    assertEquals(withPlan, synced.planJson != null)

                    val second = controller(b, listOf(synced)).prepare(ImportedDocument("renamed.txt", bytes), splitByDefault = true)
                        .also { assertTrue(it.commit()) }

                    assertEquals(published.key, b.publications.all().single().key, "one publication, the one the other device has (plan sent=$withPlan)")
                    assertEquals(first.content.chapters.map { it.chapterUrl }, second.content.chapters.map { it.chapterUrl }, "same chapter ids")
                    assertEquals(firstPlanOf(a).canonicalJson(), firstPlanOf(b).canonicalJson())
                }
            }
        }
    }

    @Test
    fun aBookThatWasNotSplitThereIsNotSplitHereEitherEvenUnderTheNameThatWouldSplitIt() = runTest {
        withFoundation { a ->
            withFoundation { b ->
                val first = controller(a).prepare(ImportedDocument("renamed.txt", bytes), splitByDefault = true).also { assertTrue(it.commit()) }
                val published = a.publications.all().single()
                assertNull(published.acquisitions.single().splitPlanJson)
                val synced = sourceOf(published, withPlan = false)
                assertTrue(synced.unsplit)

                val second = controller(b, listOf(synced)).prepare(ImportedDocument("玻璃之城.txt", bytes), splitByDefault = true).also { assertTrue(it.commit()) }
                assertEquals(published.key, b.publications.all().single().key)
                assertEquals(first.content.chapters.map { it.chapterUrl }, second.content.chapters.map { it.chapterUrl })
            }
        }
    }

    @Test
    fun aSourceWhoseDigestIsNotWhatTheTextMakesIsNotFollowed() = runTest {
        withFoundation { a ->
            withFoundation { b ->
                controller(a).prepare(ImportedDocument("玻璃之城.txt", bytes), splitByDefault = true).also { assertTrue(it.commit()) }
                val published = a.publications.all().single()
                val wrong = SyncedLocalSource(published.key, "另一個書名", null, "0".repeat(64))
                val second = controller(b, listOf(wrong)).prepare(ImportedDocument("renamed.txt", bytes), splitByDefault = true).also { assertTrue(it.commit()) }
                assertNotEquals(published.key, b.publications.all().single().key, "the file is imported as it would be without sync")
                assertEquals(1, second.content.chapters.size)
            }
        }
    }

    @Test
    fun aLargeTextFollowsTheSourceToo() = runTest {
        val large = (1..60).joinToString("\n\n") { "玻璃之城第${it}章\n\n" + "他走在回家的路上，想著今天發生的事情，心裡有些不安。".repeat(8) } + "\n"
        withFoundation { a ->
            withFoundation { b ->
                val first = largeController(a).prepare(ImportedDocument("玻璃之城.txt", large.encodeToByteArray()), splitByDefault = true).also { assertTrue(it.commit()) }
                val published = a.publications.all().single()
                assertEquals("玻璃之城", firstPlanOf(a).titleHint)
                val second = largeController(b, listOf(sourceOf(published, withPlan = false)))
                    .prepare(ImportedDocument("renamed.txt", large.encodeToByteArray()), splitByDefault = true).also { assertTrue(it.commit()) }
                assertEquals(published.key, b.publications.all().single().key)
                assertEquals(first.content.chapters.map { it.chapterUrl }, second.content.chapters.map { it.chapterUrl })
            }
        }
    }

    private fun controller(foundation: ContentFoundationRuntime, synced: List<SyncedLocalSource> = emptyList()) =
        LocalTypedContentController(foundation, epubArchiveExtractor = null, nowEpochMillis = { 1 }, syncedSources = { synced })

    private fun largeController(foundation: ContentFoundationRuntime, synced: List<SyncedLocalSource> = emptyList()) =
        LocalTypedContentController(foundation, epubArchiveExtractor = null, nowEpochMillis = { 1 }, legacyTextLimitBytes = 64, syncedSources = { synced })

    private suspend fun <T> withFoundation(block: suspend (ContentFoundationRuntime) -> T): T {
        val directory = Files.createTempDirectory("shinsou-title-hint")
        val driver = JdbcSqliteDriver("jdbc:sqlite:${directory.resolve("db.sqlite").toAbsolutePath()}")
        return try {
            val blobs = directory.resolve("blobs").also(Files::createDirectories)
            block(ContentFoundationRuntime(driver, blobs.toString(), syncModeProvider = { ContentSyncMode.V2_ACTIVE }))
        } finally {
            driver.close()
            directory.toFile().deleteRecursively()
        }
    }
}
