package dev.shinsou.kmp.local

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.shinsou.kmp.content.ContentFoundationRuntime
import dev.shinsou.kmp.content.acquisition.BoundedEpubArchiveExtractor
import dev.shinsou.kmp.content.transaction.ContentSyncMode
import dev.shinsou.kmp.contract.ImportedDocument
import dev.shinsou.kmp.contract.ImportedDocumentSource
import dev.shinsou.kmp.contract.LocalEpubReadingClass
import dev.shinsou.kmp.contract.LocalTextSplitChoice
import dev.shinsou.kmp.contract.LocalTextSplitQuestion
import dev.shinsou.kmp.data.ShinsouRepository
import dev.shinsou.kmp.domain.content.EpubSpineNavigation
import dev.shinsou.kmp.domain.model.AcquisitionOrigin
import dev.shinsou.kmp.reader.EpubPublicationResourceResolver
import dev.shinsou.kmp.reader.EpubRenderMemoryPolicy
import dev.shinsou.kmp.reader.EpubRenderRequestFactory
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import kotlin.random.Random
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/*
 * docs/architecture/0012 stage T1: imports a book the way the app does, in a store of its own, and records what the plan asks for
 * (outcome, time, sampled heap peak, disk peak of the content directory, the time to open chapters, what was left behind).
 * It only measures: a failure of the product is a result, never a failed test, unless the harness itself breaks.
 */

internal enum class StressMode(val label: String) { RICH("rich text"), EPUB_LAYOUT("EPUB layout") }

internal enum class StressOutcome(val label: String) {
    SUCCESS("success"),
    DEGRADED("degraded"),
    REJECTED("controlled rejection"),
    FAILED("FAILED"),
}

internal class StressRecord(val scenario: String, val mode: StressMode) {
    var outcome: StressOutcome = StressOutcome.FAILED
    var detail: String = ""
    var millis: Long = 0
    var heapPeakMb: Long = 0
    var diskPeakMb: Long = 0
    var diskEndMb: Long = 0
    var openP50: Long = -1
    var openP95: Long = -1
    var opened: Int = 0
    var openFailures: Int = 0
    var chapters: Int = -1
    var archiveMb: Long = 0
    val notes = ArrayList<String>()
    var leftovers: String = "-"

    fun line(): String = listOf(
        scenario, mode.label, "${Runtime.getRuntime().maxMemory() / MIB}m", outcome.label, detail.replace('|', '/').replace('\n', ' ').take(240),
        millis, heapPeakMb, diskPeakMb, openP50, openP95, "$opened/${opened + openFailures}", chapters, archiveMb, leftovers,
    ).joinToString("\t")
}

internal const val MIB = 1024L * 1024L

/** Samples the heap in use (garbage included, so an upper bound) and the size of a directory while an import runs. */
internal class StressSampler(private val directory: Path) {
    @Volatile
    var heapPeak = 0L

    @Volatile
    var diskPeak = 0L

    @Volatile
    private var running = true
    private val heapThread = Thread {
        val runtime = Runtime.getRuntime()
        while (running) {
            heapPeak = maxOf(heapPeak, runtime.totalMemory() - runtime.freeMemory())
            Thread.sleep(10)
        }
    }.apply {
        isDaemon = true
        start()
    }
    private val diskThread = Thread {
        while (running) {
            val started = System.nanoTime()
            diskPeak = maxOf(diskPeak, sizeOfTree(directory))
            // A walk of a directory of fifty thousand files takes time of its own: wait at least three times as long.
            Thread.sleep(maxOf(300L, 3 * (System.nanoTime() - started) / 1_000_000))
        }
    }.apply {
        isDaemon = true
        start()
    }

    fun resetHeap() {
        heapPeak = Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }
    }

    fun stop() {
        running = false
        heapThread.join()
        diskThread.join()
        diskPeak = maxOf(diskPeak, sizeOfTree(directory))
    }
}

internal fun sizeOfTree(path: Path): Long = try {
    if (!Files.exists(path)) 0 else Files.walk(path).use { stream -> stream.filter { Files.isRegularFile(it) }.mapToLong { Files.size(it) }.sum() }
} catch (_: java.io.IOException) {
    0L
}

/** A file on disk as an import's source. */
internal class StressFileSource(private val file: File) : ImportedDocumentSource {
    private val handle = RandomAccessFile(file, "r")
    override val byteSize: Long = file.length()

    @Synchronized
    override fun read(offset: Long, byteCount: Int): ByteArray {
        val out = ByteArray(byteCount)
        handle.seek(offset)
        handle.readFully(out)
        return out
    }

    override fun close() = handle.close()
}

internal object ExtremeStressHarness {
    private val CONTROLLED = setOf("LocalContentImportException", "EpubAcquisitionException", "InvalidArchive")

    fun controlled(failure: Throwable): Boolean = generateSequence(failure) { it.cause }.any { error ->
        generateSequence<Class<*>>(error.javaClass) { it.superclass }.any { it.simpleName in CONTROLLED || (it.superclass?.simpleName in CONTROLLED) }
    }

    /**
     * Imports [source] in [mode] into a store of its own, opens its chapters, and checks what is left. [expectedChapters] is only noted.
     * The temp directory is made here and always removed.
     */
    fun run(scenario: String, mode: StressMode, name: String, source: ImportedDocumentSource, expectedChapters: Int? = null): StressRecord {
        val record = StressRecord(scenario, mode)
        record.archiveMb = source.byteSize / MIB
        val directory = Files.createTempDirectory("shinsou-stress")
        val sampler = StressSampler(directory)
        var driver: JdbcSqliteDriver? = null
        try {
            driver = JdbcSqliteDriver("jdbc:sqlite:${directory.resolve("content.sqlite").toAbsolutePath()}")
            val foundation = ContentFoundationRuntime(
                driver,
                contentBlobDirectoryPath = directory.resolve("content-blobs").toString(),
                syncModeProvider = { ContentSyncMode.V2_ACTIVE },
            )
            val repository = ShinsouRepository()
            val manager = LocalContentManager(
                repository,
                PerfNoFiles(),
                contentFoundation = foundation,
                epubArchiveExtractor = BoundedEpubArchiveExtractor(),
                migrationStore = PerfMemoryStore(),
            )
            var question: LocalTextSplitQuestion? = null
            var planned: String? = null
            val choose: suspend (LocalTextSplitQuestion) -> LocalTextSplitChoice? = { asked ->
                question = asked
                // A book with a document the layout cannot show does not offer the layout (docs/architecture/0012, problem 4): it is read as text, as a user would.
                val rich = (mode == StressMode.RICH || !asked.offersEpubLayout) && asked.readingClass != LocalEpubReadingClass.LAYOUT_REQUIRED
                if (rich) {
                    planned = "plan of ${asked.detected.size} chapters from ${asked.source}" + if (mode != StressMode.RICH) " (the EPUB layout is not offered)" else ""
                    TextSplitEditor(asked).view().plan().toLocalTextSplitChoice()
                } else {
                    planned = "EPUB layout kept (${asked.readingClass}${asked.layoutReason?.let { ", $it" }.orEmpty()})"
                    LocalTextSplitChoice(planJson = "", keepEpubLayout = true)
                }
            }
            System.gc()
            sampler.resetHeap()
            val started = System.nanoTime()
            val timeoutMinutes = System.getenv("SHINSOU_STRESS_TIMEOUT_MIN")?.toLongOrNull() ?: 45L
            val result = try {
                runBlocking {
                    withTimeout(timeoutMinutes * 60_000L) {
                        manager.importLocalDocuments(listOf(ImportedDocument(name, source)), chooseTextSplit = choose).single()
                    }
                }
            } catch (failure: Throwable) {
                record.millis = (System.nanoTime() - started) / 1_000_000
                record.heapPeakMb = sampler.heapPeak / MIB
                recordFailure(record, failure, foundation, repository, directory)
                question?.let { record.notes += "question: ${describe(it)}" }
                planned?.let { record.notes += it }
                return record
            }
            record.millis = (System.nanoTime() - started) / 1_000_000
            record.heapPeakMb = sampler.heapPeak / MIB
            val asked = question
            asked?.let { record.notes += "question: ${describe(it)}" }
            planned?.let { record.notes += it }
            if (asked == null) record.notes += "the import asked no split question"
            val chapters = repository.currentSnapshot.chapters.filter { it.mangaId == result.mangaId }.sortedBy { it.chapterNumber }
            record.chapters = chapters.size
            expectedChapters?.let { record.notes += "chapters $it expected by the book, ${chapters.size} made" }
            // The outlines, not the publications: a book of thousands of chapters has a manifest for each, which a check of where it came from need not read.
            val origin = foundation.publications.allOutlines().firstOrNull()?.acquisitions?.firstOrNull()?.origin
            record.notes += "origin $origin; blobs ${foundation.blobStore.count}; degraded chapters ${result.layoutDegradedChapters}, layoutless ${result.layoutlessChapters}, book degraded ${result.bookLayoutDegraded}"
            val gotRich = origin == AcquisitionOrigin.LocalText
            val degraded = result.layoutDegraded || (mode == StressMode.RICH && !gotRich) ||
                (expectedChapters != null && chapters.size < expectedChapters)
            record.outcome = if (degraded) StressOutcome.DEGRADED else StressOutcome.SUCCESS
            record.detail = buildString {
                append("imported as ${if (gotRich) "rich text" else "EPUB layout"}, ${chapters.size} chapters")
                asked?.layoutReason?.let { append("; layout reason $it") }
                if (mode == StressMode.RICH && !gotRich) append("; rich text not offered")
                if (expectedChapters != null && chapters.size < expectedChapters) append("; merged from $expectedChapters")
            }
            sampler.resetHeap()
            openChapters(record, manager, foundation, chapters.map { it.id }, result.mangaId, gotRich)
            record.notes += "open peak sampled heap ${sampler.heapPeak / MIB} MB"
            record.diskEndMb = sizeOfTree(directory.resolve("content-blobs")) / MIB
            record.notes += "blob directory at the end ${record.diskEndMb} MB"
            record.leftovers = leftovers(foundation, directory)
            return record
        } finally {
            sampler.stop()
            record.diskPeakMb = sampler.diskPeak / MIB
            try {
                driver?.close()
            } catch (_: Throwable) {
            }
            directory.toFile().deleteRecursively()
            val gone = !Files.exists(directory)
            record.leftovers = (if (record.leftovers == "-") "" else record.leftovers + "; ") + if (gone) "temp directory removed" else "TEMP DIRECTORY LEFT: $directory"
            source.close()
        }
    }

    private fun describe(question: LocalTextSplitQuestion): String =
        "class ${question.readingClass}, reason ${question.layoutReason}, source ${question.source}, ${question.detected.size} chapters detected, offers layout ${question.offersEpubLayout}"

    private fun recordFailure(record: StressRecord, failure: Throwable, foundation: ContentFoundationRuntime, repository: ShinsouRepository, directory: Path) {
        val message = failure.message.orEmpty().take(300)
        val unchanged = repository.currentSnapshot.chapters.isEmpty() && repository.currentSnapshot.mangas.isEmpty() &&
            foundation.publications.all().isEmpty() && foundation.blobStore.count == 0 && foundation.blobStore.pendingReceiptCount == 0
        val scratch = foundation.importScratch?.path?.let { File(it).list()?.size } ?: 0
        val clean = unchanged && scratch == 0
        record.leftovers = "library unchanged: $unchanged (chapters ${repository.currentSnapshot.chapters.size}, titles ${repository.currentSnapshot.mangas.size}, publications ${foundation.publications.all().size}, blobs ${foundation.blobStore.count}, pending receipts ${foundation.blobStore.pendingReceiptCount}); scratch files: $scratch; blob directory ${sizeOfTree(directory.resolve("content-blobs")) / MIB} MB"
        record.detail = "${failure.javaClass.simpleName}: $message"
        val chain = generateSequence(failure) { it.cause }.toList()
        val oom = chain.any { it is OutOfMemoryError || it.message == "Java heap space" }
        record.notes += "cause chain: " + chain.joinToString(" <- ") { "${it.javaClass.simpleName}(${it.message.orEmpty().take(80)})" }
        chain.last().stackTrace.filter { it.className.startsWith("dev.shinsou") }.take(14).forEach { record.notes += "  at $it" }
        if (oom) record.detail = "OUT OF MEMORY (reported as ${failure.javaClass.simpleName}): $message"
        record.outcome = when {
            oom -> StressOutcome.FAILED
            failure is TimeoutCancellationException -> StressOutcome.FAILED
            controlled(failure) && clean -> StressOutcome.REJECTED
            else -> StressOutcome.FAILED
        }
        if (record.outcome == StressOutcome.FAILED && controlled(failure) && !clean) record.detail += " (a controlled error, but the store was not left clean)"
    }

    private fun leftovers(foundation: ContentFoundationRuntime, directory: Path): String {
        val scratch = foundation.importScratch?.path?.let { File(it).list()?.size } ?: 0
        return "scratch files $scratch; pending receipts ${foundation.blobStore.pendingReceiptCount}; blobs ${foundation.blobStore.count}"
    }

    /** Opens the first and the last chapter and twenty at random (seeded), cold, and records the p50 and p95 of the time. */
    private fun openChapters(record: StressRecord, manager: LocalContentManager, foundation: ContentFoundationRuntime, chapterIds: List<Long>, mangaId: Long, rich: Boolean) {
        if (chapterIds.isEmpty()) return
        val random = Random(12)
        val picks = (listOf(0, chapterIds.size - 1) + List(20) { random.nextInt(chapterIds.size) }).distinct()
        val times = ArrayList<Long>()
        val failures = ArrayList<String>()
        var layoutless = 0
        for (index in picks) {
            val started = System.nanoTime()
            try {
                runBlocking {
                    val session = checkNotNull(manager.loadReaderChapter(mangaId, chapterIds[index]).typedSession) { "no typed session" }
                    if (rich) {
                        // A chapter without a layout (more than a layout holds) is read as plain text: it opens, with its text.
                        if (session.richLayout == null) layoutless += 1
                        check(!session.canonicalText.isNullOrEmpty()) { "chapter has no text" }
                    } else {
                        val navigation = session.content.navigation as EpubSpineNavigation
                        val request = EpubRenderRequestFactory(foundation.blobStore).create(navigation = navigation, documentIndex = 0)
                        checkNotNull(EpubPublicationResourceResolver(request, EpubRenderMemoryPolicy()).resolve(request.documentUrl)) { "no document" }
                        // The table of contents of the book is its chapters, of which this is the last; the chapter's own is its navigation points.
                        if (index == chapterIds.size - 1) {
                            val points = navigation.representation.packageGraph.navigation.flatMap { it.points }
                            record.notes += "table of contents: ${chapterIds.size} chapters, the last opened with ${navigation.itemCount} documents " +
                                "and ${points.size} entries of its own (last: ${points.lastOrNull()?.label?.take(40)})"
                        }
                    }
                }
                times += (System.nanoTime() - started) / 1_000_000
            } catch (failure: Throwable) {
                failures += "chapter $index: ${failure.javaClass.simpleName}: ${failure.message.orEmpty().take(160)}"
            }
        }
        record.opened = times.size
        record.openFailures = failures.size
        if (layoutless > 0) record.notes += "$layoutless of ${picks.size} opened chapters have no layout and open as plain text"
        if (times.isNotEmpty()) {
            val sorted = times.sorted()
            record.openP50 = sorted[(sorted.size - 1) / 2]
            record.openP95 = sorted[minOf(sorted.size - 1, Math.ceil(sorted.size * 0.95).toInt() - 1)]
        }
        failures.take(3).forEach { record.notes += it }
        if (failures.isNotEmpty() && record.outcome == StressOutcome.SUCCESS) record.outcome = StressOutcome.DEGRADED
        if (failures.isNotEmpty()) record.detail += "; ${failures.size} of ${picks.size} chapters failed to open"
    }

    fun write(records: List<StressRecord>, file: String = "0012-stress.txt") {
        val target = Path.of("build", "reports", file)
        Files.createDirectories(target.parent)
        val text = buildString {
            records.forEach { record ->
                appendLine("RESULT\t${record.line()}")
                record.notes.forEach { appendLine("  note: $it") }
            }
        }
        println(text)
        Files.writeString(target, text, StandardOpenOption.CREATE, StandardOpenOption.APPEND)
    }
}
