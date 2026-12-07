package dev.shinsou.kmp.local

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.shinsou.kmp.content.ContentFoundationRuntime
import dev.shinsou.kmp.content.acquisition.EpubArchiveEntry
import dev.shinsou.kmp.content.acquisition.EpubArchiveExtractor
import dev.shinsou.kmp.content.acquisition.TextSplitPlan
import dev.shinsou.kmp.content.acquisition.detectTextOutline
import dev.shinsou.kmp.content.transaction.ContentSyncMode
import dev.shinsou.kmp.contract.ImportedDocument
import dev.shinsou.kmp.data.ShinsouRepository
import dev.shinsou.kmp.domain.model.Chapter
import dev.shinsou.kmp.domain.model.LOCAL_SOURCE_ID
import dev.shinsou.kmp.domain.model.Manga
import dev.shinsou.kmp.domain.model.ReaderSettings
import dev.shinsou.kmp.reader.buildReaderChapterNavigation
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * Stage S6 of docs/architecture/0009: what a book of thousands of chapters costs, step by step.
 *
 * Small by default (1,000 TXT chapters, 200 EPUB spine documents) so it is cheap in CI; the full
 * size (10,000 and 2,000) runs with `SHINSOU_PERF_FULL=1` (the environment, as the other benchmarks do; or `-Dshinsou.perf.full=true`). Every run prints its timings and
 * the peak heap and appends them to `build/reports/0009-perf.txt`. The test JVM keeps Gradle's
 * default 512 MB heap, so finishing is the memory check; the sampled peak is an upper bound (it
 * counts garbage not yet collected).
 */
class LocalChapterScalePerfTest {
    private val full = scalePerfFull()
    private val textChapters = if (full) 10_000 else 1_000
    private val spineDocuments = if (full) 2_000 else 200

    @Test
    fun aTextOfManyChaptersImportsOpensAndMigrates() = runBlocking {
        val report = PerfReport("TXT $textChapters chapters")
        val text = syntheticText(textChapters)
        report.note("text: ${text.length} chars")
        withEnv { env ->
            // The question the split preview shows for it.
            report.step("split preview question") {
                val outline = detectTextOutline(text)
                val plan = TextSplitPlan.fromOutline(outline, text)
                assertEquals(textChapters, plan.chapters.size)
                buildTextSplitQuestion("story", text, DetectedSplit(outline, plan), false) {}
            }
            val manager = env.manager()
            val imported = report.step("import (default plan)") {
                manager.importLocalDocuments(listOf(ImportedDocument("story.txt", text.encodeToByteArray()))).single()
            }
            val rows = env.repository.currentSnapshot.chapters.filter { it.mangaId == imported.mangaId }
                .sortedBy { it.chapterNumber }
            assertEquals(textChapters, rows.size)
            for ((label, index) in listOf("first" to 0, "middle" to rows.size / 2, "last" to rows.lastIndex)) {
                val session = report.step("open chapter $label") {
                    manager.loadReaderChapter(imported.mangaId, rows[index].id).typedSession
                }
                assertNotNull(session)
            }
            report.step("library snapshot + detail data") {
                val manga = assertNotNull(env.repository.manga(imported.mangaId))
                val chapters = env.repository.currentSnapshot.chapters.filter { it.mangaId == manga.id }
                val sorted = chapters.sortedWith(compareByDescending<Chapter> { it.sourceOrder })
                assertEquals(chapters.size, sorted.size)
                env.repository.library()
                buildReaderChapterNavigation(chapters, rows[rows.size / 2].id, manga, ReaderSettings())
            }
            report.step("startup repair, nothing to repair") { manager.repairTypedContentLegacyProjection() }
            report.step("startup repair pass over a library without its rows") {
                // As after a restore of the content graph without the snapshot rows: a library that is empty.
                val bare = LocalContentManager(ShinsouRepository(), PerfNoFiles(), contentFoundation = env.foundation)
                val result = bare.repairTypedContentLegacyProjection()
                assertEquals(textChapters, result.chapterRowsCreated)
            }
        }
        withEnv { env ->
            val old = env.oldSingleText("old", text)
            val result = report.step("migrate a single-unit book") { env.manager().migrateLocalTextBooks() }
            assertEquals(1, result.converted)
            val replacement = env.repository.currentSnapshot.mangas.single { it.favorite && it.title == "old" }
            assertEquals(textChapters, env.repository.currentSnapshot.chapters.count { it.mangaId == replacement.id })
            assertTrue(!assertNotNull(env.repository.manga(old.id)).favorite)
        }
        report.finish()
    }

    @Test
    fun anEpubOfManySpineDocumentsImportsOpensAndMigrates() = runBlocking {
        val report = PerfReport("EPUB $spineDocuments spine documents")
        val book = SyntheticEpub(documents = spineDocuments, imageEvery = 0, body = { index -> "<p>Document $index ${"x".repeat(300)}</p>" })
        withEnv { env ->
            val manager = env.manager()
            val imported = report.step("import") { manager.importLocalDocuments(listOf(env.add("novel", book))).single() }
            val rows = env.repository.currentSnapshot.chapters.filter { it.mangaId == imported.mangaId }
                .sortedBy { it.chapterNumber }
            assertEquals(spineDocuments, rows.size)
            for ((label, index) in listOf("first" to 0, "middle" to rows.size / 2, "last" to rows.lastIndex)) {
                val session = report.step("open chapter $label") {
                    manager.loadReaderChapter(imported.mangaId, rows[index].id).typedSession
                }
                assertNotNull(session)
            }
            report.step("startup repair, nothing to repair") { manager.repairTypedContentLegacyProjection() }
        }
        withEnv { env ->
            val old = env.oldSingleEpub("old", book)
            val result = report.step("migrate a single-unit book") { env.manager().migrateLocalTextBooks() }
            assertEquals(1, result.converted)
            val replacement = env.repository.currentSnapshot.mangas.single { it.favorite }
            assertEquals(spineDocuments, env.repository.currentSnapshot.chapters.count { it.mangaId == replacement.id })
            assertTrue(!assertNotNull(env.repository.manga(old.id)).favorite)
        }
        report.finish()
    }

    private fun syntheticText(chapters: Int): String = buildString {
        repeat(chapters) { index ->
            append("第").append(index + 1).append("章 標題").append(index + 1).append('\n')
            repeat(6) { line -> append("內文 ").append(index + 1).append('-').append(line).append("\n\n") }
        }
    }

    private class Env(
        val foundation: ContentFoundationRuntime,
        val repository: ShinsouRepository,
        val books: MutableMap<String, List<EpubArchiveEntry>> = HashMap(),
    ) {
        val store = PerfMemoryStore()
        private val extractor = EpubArchiveExtractor { bytes, _ -> books.getValue(bytes.decodeToString().removePrefix("epub:")) }
        val controller = LocalTypedContentController(foundation, extractor, { 1_000 })

        fun manager() = LocalContentManager(
            repository,
            PerfNoFiles(),
            contentFoundation = foundation,
            epubArchiveExtractor = extractor,
            migrationStore = store,
        )

        fun add(name: String, book: SyntheticEpub): ImportedDocument {
            books[name] = book.entries()
            return ImportedDocument("$name.epub", "epub:$name".encodeToByteArray())
        }

        suspend fun oldSingleText(name: String, text: String): Manga {
            val prepared = controller.prepare(ImportedDocument("$name.txt", text.encodeToByteArray()))
            assertTrue(prepared.commit())
            return oldRow(name, prepared.content.chapterUrl)
        }

        suspend fun oldSingleEpub(name: String, book: SyntheticEpub): Manga {
            val prepared = controller.prepare(add(name, book))
            assertTrue(prepared.commit())
            return oldRow(name, prepared.content.chapterUrl)
        }

        private suspend fun oldRow(name: String, chapterUrl: String): Manga {
            val manga = repository.upsertManga(
                Manga(source = LOCAL_SOURCE_ID, favorite = true, url = typedMangaUrl(chapterUrl), title = name, initialized = true),
            )
            repository.upsertChapter(Chapter(mangaId = manga.id, url = chapterUrl, name = name, chapterNumber = 1.0, sourceOrder = 0))
            return manga
        }
    }

    private suspend fun <T> withEnv(block: suspend (Env) -> T): T {
        val database = Files.createTempFile("shinsou-scale", ".sqlite")
        val driver = JdbcSqliteDriver("jdbc:sqlite:${database.toAbsolutePath()}")
        try {
            val foundation = ContentFoundationRuntime(driver, syncModeProvider = { ContentSyncMode.V2_ACTIVE })
            return block(Env(foundation, ShinsouRepository()))
        } finally {
            driver.close()
            Files.deleteIfExists(database)
        }
    }
}

/** Collects timings and a sampled heap peak for one scenario, prints them and appends them to the report file. */
internal class PerfReport(private val scenario: String, private val reportFile: String = "0009-perf.txt") {
    private val lines = ArrayList<String>()
    @Volatile
    private var peakUsed = 0L
    @Volatile
    private var running = true
    private val sampler = Thread {
        val runtime = Runtime.getRuntime()
        while (running) {
            peakUsed = maxOf(peakUsed, runtime.totalMemory() - runtime.freeMemory())
            Thread.sleep(10)
        }
    }.apply {
        isDaemon = true
        start()
    }

    /** The most heap in use the sampler saw since it started or since [resetPeak], in bytes (garbage not yet collected counts). */
    val peakUsedBytes: Long get() = peakUsed

    /** Starts counting the peak again from what is in use now. */
    fun resetPeak() {
        peakUsed = Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }
    }

    fun note(text: String) {
        lines += text
    }

    inline fun <T> step(name: String, block: () -> T): T {
        val started = System.nanoTime()
        val result = block()
        record(name, (System.nanoTime() - started) / 1_000_000)
        return result
    }

    fun record(name: String, millis: Long) {
        lines += "%-48s %7d ms".format(name, millis)
    }

    fun finish() {
        running = false
        sampler.join()
        val maxHeapMb = Runtime.getRuntime().maxMemory() / MB
        lines += "peak sampled heap: ${peakUsed / MB} MB (max heap $maxHeapMb MB)"
        val text = buildString {
            appendLine("== $scenario ==")
            lines.forEach(::appendLine)
        }
        println(text)
        val target = Path.of("build", "reports", reportFile)
        Files.createDirectories(target.parent)
        Files.writeString(target, text, StandardOpenOption.CREATE, StandardOpenOption.APPEND)
    }

    private companion object {
        const val MB = 1024L * 1024L
    }
}

internal class PerfMemoryStore : dev.shinsou.kmp.files.KeyValueStore {
    val values = HashMap<String, String>()
    override suspend fun getString(key: String): String? = values[key]
    override suspend fun putString(key: String, value: String) {
        values[key] = value
    }
    override suspend fun remove(key: String) {
        values.remove(key)
    }
}

internal class PerfNoFiles : dev.shinsou.kmp.files.AppFileSystem {
    override suspend fun write(relativePath: String, bytes: ByteArray) = Unit
    override suspend fun read(relativePath: String): ByteArray? = null
    override suspend fun exists(relativePath: String): Boolean = false
    override suspend fun delete(relativePath: String): Boolean = false
    override suspend fun deleteTree(relativeDirectory: String): Boolean = false
    override suspend fun list(relativeDirectory: String): List<String> = emptyList()
    override fun uri(relativePath: String): String = "memory://$relativePath"
}

/** Whether the scale tests run at their full size; see [LocalChapterScalePerfTest]. */
internal fun scalePerfFull(): Boolean =
    System.getProperty("shinsou.perf.full") == "true" || System.getenv("SHINSOU_PERF_FULL") == "1"
