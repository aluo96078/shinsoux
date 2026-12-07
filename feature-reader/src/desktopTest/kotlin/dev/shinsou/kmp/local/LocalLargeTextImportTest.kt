package dev.shinsou.kmp.local

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.shinsou.kmp.content.ContentFoundationRuntime
import dev.shinsou.kmp.content.acquisition.TEXT_OUTLINE_DETECTOR_VERSION
import dev.shinsou.kmp.content.acquisition.TextSizeRoute
import dev.shinsou.kmp.content.acquisition.TextSplitChapter
import dev.shinsou.kmp.content.acquisition.TextSplitChapterKind
import dev.shinsou.kmp.content.acquisition.TextSplitPlan
import dev.shinsou.kmp.content.acquisition.isLargeTextPlanVersion
import dev.shinsou.kmp.content.acquisition.largeTextSectionChoices
import dev.shinsou.kmp.content.acquisition.textSizeRoute
import dev.shinsou.kmp.content.transaction.ContentSyncMode
import dev.shinsou.kmp.contract.ImportedDocument
import dev.shinsou.kmp.contract.LocalTextEncoding
import dev.shinsou.kmp.contract.LocalTextEncodingQuestion
import dev.shinsou.kmp.contract.LocalTextSplitQuestion
import dev.shinsou.kmp.data.ShinsouRepository
import dev.shinsou.kmp.domain.content.ContentRepresentation
import dev.shinsou.kmp.domain.model.PublicationUnit
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/**
 * Stages S2 to S4 of docs/architecture/0011: how a TXT is routed between the in-memory import and the large
 * one, that every file importing today still takes the in-memory path and makes the same book, and that
 * a large text is read, asked about like any other and published a chapter at a time (the chapters joined are
 * the canonical text). The limit the routing guards is lowered so that small synthetic files reach the large path.
 */
class LocalLargeTextImportTest {
    private companion object {
        /**
         * Chapters of the text. Each import publishes a chapter at a time through synchronous=FULL SQLite and a flushed blob file, which on a
         * Windows runner is some 10 s per hundred chapters (the 900 this once had made one import minutes, and a test of fifteen of them
         * overran any timeout, inferred from CI timings); the routing and the equality these tests assert do not depend on how many chapters there are.
         */
        const val CHAPTERS = 90
    }

    private val han = "的一是不了人我在有他这中大来上国个到说们为子和你地出道也时年得就那要下以生会自着去之过家学对可她里后小么心多天而能好都然没日于起还发成事只作当想看文无开手十用主行方又如前所本见经头面公同三已老从动两长知民样现分将外但身些与高意进把法此实回二理美点月明其种声全工己话儿者向情部正名定女问力机给等几很业最间新什打便位因重被走电四第门相次东政海口使教西再平真听世气信北少关并内加化由却代军产入先山五太水万市"
    private val lines = buildString {
        repeat(CHAPTERS) { line ->
            append("第").append(line + 1).append("章 ")
            repeat(20 + line % 17) { index -> append(han[(line * 31 + index * 7) % han.length]) }
            append(if (line % 3 == 0) "\r\n" else "\n")
        }
    }
    private val gb18030 = lines.toByteArray(charset("GB18030"))
    private val chinese = lines.encodeToByteArray()
    /** GBK 小说, valid GB18030 and valid UTF-8 (as Cyrillic): the file that asks which reading it is. */
    private val gbkAlsoUtf8 = byteArrayOf(0xd0.toByte(), 0xa1.toByte(), 0xcb.toByte(), 0xb5.toByte(), 0x0a)

    private class Env(val manager: LocalContentManager, val foundation: ContentFoundationRuntime, val blobDirectory: Path) {
        val scratchEntries: List<String>
            get() = blobDirectory.resolve("import-scratch").toFile().list()?.toList().orEmpty()

        /** The chapters of the one stored book, joined: its canonical text. */
        fun storedText(): String = storedUnits().joinToString("") { (_, text) -> text }

        /** Each chapter of the one stored book in reading order, with its text. */
        fun storedUnits(): List<Pair<PublicationUnit, String>> {
            val publication = foundation.publications.all().single()
            return publication.acquisitions.single().orderedUnits().map { unit ->
                val representation = unit.latestManifest!!.representations.single() as ContentRepresentation.PlainText
                unit to foundation.blobStore.read(representation.resource.blob)!!.decodeToString()
            }
        }
    }

    private suspend fun <T> withManager(legacyLimit: Long?, block: suspend (Env) -> T): T {
        val directory = Files.createTempDirectory("shinsou-large-text")
        val watch = CiBudget.watch("large text import, limit $legacyLimit", afterMillis = 45_000L)
        val driver = JdbcSqliteDriver("jdbc:sqlite:${directory.resolve("db.sqlite").toAbsolutePath()}")
        try {
            val blobs = directory.resolve("blobs").also(Files::createDirectories)
            val foundation = ContentFoundationRuntime(driver, blobs.toString(), syncModeProvider = { ContentSyncMode.V2_ACTIVE })
            val manager = LocalContentManager(
                ShinsouRepository(),
                PerfNoFiles(),
                contentFoundation = foundation,
                migrationStore = PerfMemoryStore(),
                now = { 1_700_000_000_000L },
                legacyTextLimitBytes = legacyLimit ?: dev.shinsou.kmp.content.acquisition.LEGACY_TEXT_LIMIT_BYTES,
            )
            return block(Env(manager, foundation, blobs))
        } finally {
            watch.close()
            driver.close()
            directory.toFile().deleteRecursively()
        }
    }

    /** A blob's id and a rights grant are random per import; everything else of a publication (ids, digests, sizes, titles, blocks) is derived. */
    private fun String.withoutBlobIds(): String = replace(Regex("(blobId|rightsGrantRef|RightsGrantRef)=[0-9a-f-]+|RightsGrantRef\\(value=[0-9a-f-]+\\)"), "*")

    @Test
    fun theRouteIsAFunctionOfTheSizeAndTheLimit() {
        val limit = 90L
        assertEquals(TextSizeRoute.LEGACY, textSizeRoute(1, limit))
        assertEquals(TextSizeRoute.LEGACY, textSizeRoute(60, limit), "two thirds of the limit: canonical text of 1.5 times still fits")
        assertEquals(TextSizeRoute.SCAN, textSizeRoute(61, limit))
        assertEquals(TextSizeRoute.SCAN, textSizeRoute(90, limit))
        assertEquals(TextSizeRoute.LARGE, textSizeRoute(91, limit))
        assertEquals(TextSizeRoute.LARGE, textSizeRoute(Long.MAX_VALUE, limit))
    }

    @Test
    fun aTextThatImportsTodayTakesTheInMemoryPathAndMakesTheSameBook() = runTest(timeout = CiBudget.testTimeout) {
        // The same bytes under the real limit and under a limit that is only just enough: the same publication.
        val real = withManager(null) { env ->
            env.manager.importLocalDocuments(listOf(ImportedDocument("story.txt", chinese)))
            env.foundation.publications.all().single().toString().withoutBlobIds()
        }
        val tight = withManager(chinese.size * 2L) { env ->
            env.manager.importLocalDocuments(listOf(ImportedDocument("story.txt", chinese)))
            assertTrue(env.scratchEntries.isEmpty(), "the in-memory path wrote no scratch file")
            env.foundation.publications.all().single().toString().withoutBlobIds()
        }
        assertEquals(real, tight)
    }

    @Test
    fun aLegacyEncodedTextWhoseReadingFitsIsImportedInMemoryEvenWhenItsCanonicalTextIsLonger() = runTest(timeout = CiBudget.testTimeout) {
        // The file is under the limit and so is its canonical text: in memory, whatever the encoding.
        val limit = gb18030.size * 2L
        withManager(limit) { env ->
            val results = env.manager.importLocalDocuments(listOf(ImportedDocument("story.txt", gb18030)))
            assertEquals(1, results.size)
            assertEquals(1, env.foundation.publications.all().size)
            assertTrue(env.scratchEntries.isEmpty())
        }
    }

    @Test
    fun aTextWhoseCanonicalSizeExceedsTheLimitIsLargeThoughItsFileFits() = runTest(timeout = CiBudget.testTimeout) {
        // Two bytes per Han character become three: the canonical text is longer than the file, between the limits.
        val canonicalBytes = lines.replace("\r\n", "\n").encodeToByteArray().size
        assertTrue(canonicalBytes > gb18030.size, "the canonical text is longer than the file ($canonicalBytes > ${gb18030.size})")
        val limit = (gb18030.size + (gb18030.size / 4)).toLong()
        assertEquals(TextSizeRoute.SCAN, textSizeRoute(gb18030.size.toLong(), limit))
        withManager(limit) { env ->
            val results = env.manager.importLocalDocuments(listOf(ImportedDocument("story.txt", gb18030)))
            assertEquals(1, results.size)
            assertEquals(lines.replace("\r\n", "\n"), env.storedText(), "the chapters joined are the canonical text")
            assertTrue(env.storedUnits().size > 1, "a large text is always cut into chapters")
            assertTrue(env.scratchEntries.isEmpty(), "the scratch files are gone: ${env.scratchEntries}")
        }
    }

    @Test
    fun aTextTakesTheInMemoryPathExactlyWhenTheInMemoryImportWouldHaveTakenItAndOtherwiseIsPublishedAsChapters() = runTest(timeout = CiBudget.testTimeout) {
        // For each limit: the text imports in memory, as the same book, when its bytes and its canonical text both fit
        // the limit, and as a large text, a book of chapters, when either does not.
        val ascii = lines.replace(Regex("[^\\x00-\\x7f]"), "x").encodeToByteArray()
        for ((name, bytes) in listOf("chinese" to chinese, "gb18030" to gb18030, "ascii" to ascii)) {
            val canonical = if (name == "gb18030") lines.replace("\r\n", "\n").encodeToByteArray().size else
                String(bytes, Charsets.UTF_8).replace("\r\n", "\n").encodeToByteArray().size
            val reference = withManager(null) { env ->
                env.manager.importLocalDocuments(listOf(ImportedDocument("story.txt", bytes)))
                env.foundation.publications.all().single().toString().withoutBlobIds()
            }
            val limits = listOf(bytes.size - 1L, bytes.size.toLong(), canonical - 1L, canonical.toLong(), maxOf(bytes.size, canonical) + 1L)
            for (limit in limits) {
                val fits = bytes.size <= limit && canonical <= limit
                val outcome = withManager(limit) { env ->
                    runCatching { env.manager.importLocalDocuments(listOf(ImportedDocument("story.txt", bytes))) }
                        .map { env.foundation.publications.all().single().toString().withoutBlobIds() }
                }
                if (fits) {
                    assertEquals(reference, outcome.getOrThrow(), "$name / limit $limit: the same book")
                } else {
                    // Large: published a chapter at a time, as another book (its import id carries its plan), the same text.
                    assertTrue(outcome.isSuccess, "$name / limit $limit: ${outcome.exceptionOrNull()}")
                    assertTrue(outcome.getOrThrow() != reference, "$name / limit $limit: the large book is not the in-memory book")
                }
            }
        }
    }

    @Test
    fun aTextOverTheLimitIsReadDecodedCutIntoChaptersAndPublishedWithoutLeavingFiles() = runTest(timeout = CiBudget.testTimeout) {
        withManager(chinese.size / 2L) { env ->
            env.manager.importLocalDocuments(listOf(ImportedDocument("story.txt", chinese)))
            assertEquals(1, env.foundation.publications.all().size)
            assertEquals(lines.replace("\r\n", "\n"), env.storedText())
            assertTrue(env.scratchEntries.isEmpty(), env.scratchEntries.toString())
        }
    }

    @Test
    fun aLargeTextWithNoValidReadingFailsLikeAnyText() = runTest(timeout = CiBudget.testTimeout) {
        val garbage = ByteArray(5000) { if (it % 3 == 0) 0xff.toByte() else 0x80.toByte() }
        val reasons = listOf(null, 1000L).map { limit ->
            withManager(limit) { env ->
                assertFailsWith<LocalContentImportException> {
                    env.manager.importLocalDocuments(listOf(ImportedDocument("bad.txt", garbage)))
                }.message.orEmpty()
            }
        }
        assertEquals(reasons[0], reasons[1], "the user is told the same either way")
    }

    @Test
    fun theEncodingQuestionIsTheSameWhicheverPathReadsTheFile() = runTest(timeout = CiBudget.testTimeout) {
        val files = listOf(
            "gb18030" to gb18030,
            "gbk that is also utf-8" to gbkAlsoUtf8,
            "chinese utf-8" to chinese,
        )
        for ((name, bytes) in files) {
            for (askAlways in listOf(true, false)) {
                val asked = listOf(null, 40L).map { limit ->
                    var question: LocalTextEncodingQuestion? = null
                    withManager(limit) { env ->
                        runCatching {
                            env.manager.importLocalDocuments(
                                documents = listOf(ImportedDocument("story.txt", bytes)),
                                chooseTextEncoding = { q ->
                                    question = q
                                    null
                                },
                                alwaysChooseTextEncoding = askAlways,
                            )
                        }
                    }
                    question
                }
                assertEquals(asked[0], asked[1], "$name / askAlways=$askAlways")
                if (askAlways && name == "gbk that is also utf-8") assertNotNull(asked[0], "$name asks")
            }
        }
    }

    @Test
    fun aChosenEncodingOfALargeTextIsUsedForIt() = runTest(timeout = CiBudget.testTimeout) {
        withManager(40L) { env ->
            env.manager.importLocalDocuments(
                documents = listOf(ImportedDocument("story.txt", gb18030)),
                chooseTextEncoding = { LocalTextEncoding.GB18030 },
                alwaysChooseTextEncoding = true,
            )
            val units = env.storedUnits()
            assertEquals(lines.replace("\r\n", "\n"), units.joinToString("") { it.second })
            val representation = units.first().first.latestManifest!!.representations.single() as ContentRepresentation.PlainText
            assertEquals("GB18030", representation.sourceEncoding)
            assertTrue(env.scratchEntries.isEmpty())
        }
    }

    @Test
    fun theSplitQuestionOfALargeTextHasTheChaptersOfTheSameTextInMemoryAndTheLargeRulesVersion() = runTest(timeout = CiBudget.testTimeout) {
        val questions = listOf(null, 40L).map { limit ->
            var question: LocalTextSplitQuestion? = null
            withManager(limit) { env ->
                runCatching {
                    env.manager.importLocalDocuments(
                        documents = listOf(ImportedDocument("story.txt", chinese)),
                        chooseTextSplit = { q ->
                            question = q
                            null
                        },
                    )
                }
                assertTrue(env.scratchEntries.isEmpty())
            }
            assertNotNull(question)
        }
        val (small, large) = questions
        assertEquals(small.detected, large.detected)
        assertEquals(small.textLength, large.textLength)
        assertEquals(TEXT_OUTLINE_DETECTOR_VERSION, small.detectorVersion)
        assertTrue(isLargeTextPlanVersion(large.detectorVersion))
        assertEquals(largeTextSectionChoices(large.textLength), large.sizeSplits.map { it.sectionChars })
    }

    @Test
    fun theAnswerToTheSplitQuestionOfALargeTextIsCheckedThenTheTextIsPublishedByIt() = runTest(timeout = CiBudget.testTimeout) {
        withManager(40L) { env ->
            var asked = 0
            var detectedChapters = 0
            env.manager.importLocalDocuments(
                documents = listOf(ImportedDocument("story.txt", chinese)),
                chooseTextSplit = { q ->
                    asked++
                    detectedChapters = q.detected.size
                    TextSplitEditor(q).view(TextSplitEdits().withChecked(3, false)).plan().toLocalTextSplitChoice()
                },
            )
            assertEquals(1, asked)
            val units = env.storedUnits()
            assertEquals(detectedChapters - 1, units.size, "the user's plan has one chapter less")
            assertEquals(lines.replace("\r\n", "\n"), units.joinToString("") { it.second })
            assertTrue(env.scratchEntries.isEmpty())
            // A plan that starts a chapter where the text does not is refused as invalid, not as unsupported.
            val bad = TextSplitPlan(
                TEXT_OUTLINE_DETECTOR_VERSION,
                listOf(TextSplitChapter(0, "", TextSplitChapterKind.LEADING), TextSplitChapter(chinese.size * 10, "x", TextSplitChapterKind.HEADING)),
            )
            val invalid = assertFailsWith<LocalContentImportException> {
                env.manager.importLocalDocuments(
                    documents = listOf(ImportedDocument("story.txt", chinese)),
                    chooseTextSplit = { bad.toLocalTextSplitChoice() },
                )
            }
            assertTrue("starts outside the text" in invalid.message.orEmpty(), invalid.message)
        }
    }
}
