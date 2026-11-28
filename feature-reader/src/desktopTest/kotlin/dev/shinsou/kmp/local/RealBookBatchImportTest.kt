package dev.shinsou.kmp.local

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.shinsou.kmp.content.ContentFoundationRuntime
import dev.shinsou.kmp.content.acquisition.BoundedEpubArchiveExtractor
import dev.shinsou.kmp.content.transaction.ContentSyncMode
import dev.shinsou.kmp.contract.ImportedDocument
import dev.shinsou.kmp.contract.LocalTextEncodingQuestion
import dev.shinsou.kmp.contract.LocalTextSplitKind
import dev.shinsou.kmp.contract.LocalTextSplitQuestion
import dev.shinsou.kmp.contract.TypedReaderContentSession
import dev.shinsou.kmp.domain.content.ContentRepresentation
import dev.shinsou.kmp.data.ShinsouRepository
import dev.shinsou.kmp.files.DesktopAppFileSystem
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import kotlin.random.Random
import kotlin.test.Test
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Batch check of real books, off unless `SHINSOU_REAL_BOOKS_DIR` is set: walks that directory and imports every TXT through the
 * app's import and split-question path, every EPUB through [ExtremeStressHarness] (rich text and EPUB layout), and tries every other
 * file (DOCX, ZIP, 7z...) through the same import to record what the user would see. One bad file never stops the batch.
 *
 * `SHINSOU_REAL_BOOKS_OUT` (default `<dir>/../results`) receives `<tag>-summary.tsv` and `<tag>-titles/` (titles are book text: they
 * stay out of the repository); `SHINSOU_REAL_BOOKS_TAG` names the run; `SHINSOU_REAL_BOOKS_LARGEST=n` keeps only the n largest
 * files, `SHINSOU_REAL_BOOKS_EXTENSIONS=zip,7z` only those extensions. Files are only read.
 *
 * Measuring never stops the batch, but it does not hide a failure either: after every row is written, the test fails when an import that was
 * expected to succeed did not (a TXT, an EPUB in either mode, a book of a ZIP), when a chapter that was opened could not be, or when a file of
 * another type died of anything but a plain refusal (`REJECTED`: a DOCX or a 7z is not a book the library takes). A file that is known to
 * fail is named in `SHINSOU_REAL_BOOKS_EXPECTED_FAILURES` (comma-separated pieces of its path, or of `archive > book` for a book in a ZIP), which
 * keeps it out of the verdict; it is still in the table. In `accept` mode that variable is not a waiver source: it is refused (setting it is an error), and the only
 * way a failure is expected is a line of the expectations (`fail` for a book of a ZIP, `waive` for any other).
 *
 * Two modes (`SHINSOU_REAL_BOOKS_MODE`):
 *  - `accept` (the default when `SHINSOU_REAL_BOOKS_EXPECTATIONS` is set; required to be set with it): the run is an acceptance. What a file is expected to give
 *    is said per file in the expectations, a tab-separated file (outside the repository: titles are book text) of lines
 *    `<path relative to the directory> <TAB> <kind> <TAB> <value>`, `#` for a comment:
 *      - `book`: the full path, inside the ZIP, of a book entry the file (a ZIP) must have imported, one line for each (two entries of one name are two lines);
 *      - `skip`: the full path, inside the ZIP, of an entry the batch must have listed as skipped, one line for each;
 *      - `fail`: the full path, inside the ZIP, of a book that is expected to fail, one line for each;
 *      - `waive`: a piece of the name of what is expected to fail in another file (a TXT, an EPUB: it is the verdict's only waiver in this mode).
 *    Any other kind is an error (a misspelled line must not be a line that checks nothing). The books, skips and failures must be exactly these, with these counts. Every ZIP of the directory needs lines (a fixture is never run without saying what it
 *    should give), and every file the expectations name must be there; a TXT or EPUB needs no line (it is expected to import). A pass prints `ACCEPTANCE PASS`.
 *  - `discover` (the default without expectations): only an inventory. Each ZIP is imported and what it gave is written (`<tag>-titles/<file>.zipbooks.tsv`, in the
 *    format of the expectations, to be read and kept once right), its row says `BOOKS_INVENTORY`, nothing about the ZIPs is checked, and `ACCEPTANCE NOT RUN` is
 *    printed: a discovery never stands for an acceptance.
 * Either way each imported book must have had at least one chapter actually opened *with a body* (text, an EPUB document or a page): a chapter that opens empty,
 * or a TXT with `opened 0/0`, is a failure.
 */
class RealBookBatchImportTest {
    /** What did not go as it was expected to, one line each: the verdict of the test once the table is written. */
    private val unexpected = ArrayList<String>()
    private val environmentFailures: List<String> =
        System.getenv("SHINSOU_REAL_BOOKS_EXPECTED_FAILURES")?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()

    private val mode: String = System.getenv("SHINSOU_REAL_BOOKS_MODE")?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        ?: if (System.getenv("SHINSOU_REAL_BOOKS_EXPECTATIONS").isNullOrBlank()) "discover" else "accept"
    private val accepting: Boolean = mode == "accept"

    /** The lines of `SHINSOU_REAL_BOOKS_EXPECTATIONS` by file: null when it is not set or the run is a discovery. */
    private val expectations: Map<String, List<Pair<String, String>>>? = System.getenv("SHINSOU_REAL_BOOKS_EXPECTATIONS")?.takeIf { it.isNotBlank() && accepting }?.let { path ->
        parseExpectations(File(path).readLines())
    }

    /** What is known to fail: in a discovery the environment says it; in an acceptance only the expectations do (`waive` lines), never the environment. */
    private val expectedFailures: List<String> = if (accepting) emptyList() else environmentFailures

    /** In an acceptance, the pieces of name a file's own `waive` lines excuse: a line waives only what fails in the file it is written for, never in another that has the piece in its name. */
    private val waivedByFile: Map<String, List<String>> =
        expectations.orEmpty().mapValues { (_, lines) -> lines.filter { it.first == "waive" }.map { it.second } }

    /** Records [what] as a failure of the batch unless [subject] is one that is known to fail. */
    private fun expect(ok: Boolean, subject: String, what: () -> String) {
        val file = subject.substringBefore(" > ")
        val waived = expectedFailures.any { subject.contains(it) } || waivedByFile[file].orEmpty().any { subject.contains(it) }
        if (!ok && !waived) unexpected += "$subject: ${what()}"
    }

    @Test
    fun everyFileOfTheDirectoryIsImportedAndMeasured() {
        val dir = System.getenv("SHINSOU_REAL_BOOKS_DIR")?.takeIf { it.isNotBlank() } ?: return
        require(mode == "accept" || mode == "discover") { "SHINSOU_REAL_BOOKS_MODE is accept or discover: $mode" }
        require(!accepting || expectations != null) { "SHINSOU_REAL_BOOKS_MODE=accept needs SHINSOU_REAL_BOOKS_EXPECTATIONS (every ZIP must say what it should give)" }
        require(!accepting || environmentFailures.isEmpty()) {
            "SHINSOU_REAL_BOOKS_EXPECTED_FAILURES is not a waiver in an acceptance: say what is expected to fail in SHINSOU_REAL_BOOKS_EXPECTATIONS (fail/waive lines)"
        }
        val root = File(dir)
        require(root.isDirectory) { "SHINSOU_REAL_BOOKS_DIR is not a directory: $dir" }
        val tag = System.getenv("SHINSOU_REAL_BOOKS_TAG")?.takeIf { it.isNotBlank() } ?: root.name
        val out = Path.of(System.getenv("SHINSOU_REAL_BOOKS_OUT")?.takeIf { it.isNotBlank() } ?: root.parentFile.resolve("results").path)
        Files.createDirectories(out.resolve("$tag-titles"))
        val summary = out.resolve("$tag-summary.tsv")
        Files.writeString(summary, HEADER + "\n")
        val largest = System.getenv("SHINSOU_REAL_BOOKS_LARGEST")?.toIntOrNull()
        val extensions = System.getenv("SHINSOU_REAL_BOOKS_EXTENSIONS")?.split(',')?.map { it.trim().lowercase() }?.filter { it.isNotEmpty() }?.toSet()
        val files = root.walkTopDown().filter { it.isFile }.sortedBy { it.path }.toList()
            .filter { extensions == null || it.extension.lowercase() in extensions }
            .let { all -> if (largest == null) all else all.sortedByDescending { it.length() }.take(largest) }
        val heap = Runtime.getRuntime().maxMemory() / MIB
        files.forEach { file ->
            val relative = file.relativeTo(root).path
            val rows = try {
                measure(file, relative, out.resolve("$tag-titles"))
            } catch (failure: Throwable) {
                expect(false, relative) { "the harness failed: ${failure.javaClass.simpleName}: ${failure.message.orEmpty().take(200)}" }
                listOf(row(relative, file, "?", "HARNESS_ERROR", "${failure.javaClass.simpleName}: ${failure.message.orEmpty().take(200)}"))
            }
            rows.forEach { Files.writeString(summary, it.joinToString("\t") { cell -> cell.replace('\t', ' ').replace('\n', ' ') } + "\n", StandardOpenOption.APPEND) }
            println("BATCH ${file.name} heap=${heap}m -> ${rows.joinToString(" | ") { it.getOrElse(4) { "" } }}")
        }
        // An expectation for a file that is not in the directory is a fixture that went missing (only checked when every file was walked).
        if (expectations != null && largest == null && extensions == null) {
            val walked = files.map { it.relativeTo(root).path.replace('\\', '/') }.toSet()
            expectations.keys.filterNot { it in walked }.forEach { expect(false, it) { "SHINSOU_REAL_BOOKS_EXPECTATIONS names a file that is not in the directory" } }
        }
        // The table is complete (it is the result); the verdict is whether anything in it was not as expected.
        println(if (accepting && unexpected.isEmpty()) "ACCEPTANCE PASS (mode=accept, ${files.size} file(s))" else if (accepting) "ACCEPTANCE FAIL (mode=accept)" else "ACCEPTANCE NOT RUN (mode=discover: an inventory, not an acceptance)")
        kotlin.test.assertTrue(unexpected.isEmpty(), "${unexpected.size} import(s) did not go as expected:\n" + unexpected.joinToString("\n") { " - $it" })
    }

    @Test
    fun anExpectationsFileWithAnUnknownKindOrAMalformedLineIsRefused() {
        val good = parseExpectations(listOf("# comment", "a.zip\tbook\tx/1.txt", "a.zip\tskip\tx/2.docx", "a.zip\tfail\tx/3.txt", "b.txt\twaive\tb"))
        kotlin.test.assertEquals(setOf("a.zip", "b.txt"), good.keys)
        kotlin.test.assertFailsWith<IllegalArgumentException> { parseExpectations(listOf("a.zip\tboots\tx/1.txt")) }
        kotlin.test.assertFailsWith<IllegalArgumentException> { parseExpectations(listOf("a.zip\tbook")) }
    }

    private fun measure(file: File, relative: String, titlesDir: Path): List<List<String>> = when (file.extension.lowercase()) {
        "txt" -> listOf(importText(file, relative, titlesDir))
        "epub" -> StressMode.entries.map { importEpub(file, relative, it) }
        "zip" -> listOf(importZip(file, relative, titlesDir))
        else -> listOf(importOther(file, relative))
    }

    private fun row(relative: String, file: File, kind: String, result: String, detail: String, vararg more: Pair<Int, String>): List<String> {
        val cells = MutableList(HEADER.split('\t').size) { "" }
        cells[0] = relative
        cells[1] = file.extension.lowercase()
        cells[2] = (file.length()).toString()
        cells[3] = kind
        cells[4] = result
        cells[5] = detail
        more.forEach { (index, value) -> cells[index] = value }
        return cells
    }

    private fun importEpub(file: File, relative: String, mode: StressMode): List<String> {
        val record = ExtremeStressHarness.run(relative, mode, file.name, StressFileSource(file))
        expect(record.outcome == StressOutcome.SUCCESS || record.outcome == StressOutcome.DEGRADED, relative) { "EPUB as ${mode.label}: ${record.outcome.label}: ${record.detail.take(160)}" }
        expect(record.openFailures == 0, relative) { "EPUB as ${mode.label}: ${record.openFailures} chapter(s) could not be opened" }
        expect(record.opened > 0 || !(record.outcome == StressOutcome.SUCCESS || record.outcome == StressOutcome.DEGRADED), relative) { "EPUB as ${mode.label}: no chapter was read" }
        return row(
            relative, file, "epub:${mode.name}", record.outcome.name, record.detail,
            6 to record.chapters.toString(), 7 to record.millis.toString(), 8 to "peakHeapMb=${record.heapPeakMb}",
            19 to "opened=${record.opened}/${record.opened + record.openFailures}; ${record.notes.take(4).joinToString(" ; ")}",
        )
    }

    private fun importOther(file: File, relative: String): List<String> {
        val started = System.nanoTime()
        return try {
            val result = runBlocking { withTimeout(TIMEOUT_MS) { runImport(file, realFiles = true) } }
            row(relative, file, "other", "ACCEPTED", "imported ${result.chapters} chapters", 6 to result.chapters.toString(), 7 to millis(started))
        } catch (failure: Throwable) {
            // A file of a type the library does not take is refused plainly; anything else is a failure of the import.
            expect(failure is LocalContentImportException, relative) { "${failureLabel(failure)}: ${failure.message.orEmpty().take(160)}" }
            row(relative, file, "other", failureLabel(failure), failure.message.orEmpty().take(300), 7 to millis(started))
        }
    }

    /**
     * A ZIP through the batch import (docs/architecture/0011 section 8), as the app imports it: the books inside are imported one by one, and
     * the row says how many were imported, failed and skipped, with the chapters of the first of them opened. Book titles are not recorded here.
     */
    private fun importZip(file: File, relative: String, titlesDir: Path): List<String> {
        val started = System.nanoTime()
        val directory = Files.createTempDirectory("shinsou-real-zip")
        var driver: JdbcSqliteDriver? = null
        val source = StressFileSource(file)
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
                DesktopAppFileSystem(directory.resolve("files")),
                contentFoundation = foundation,
                epubArchiveExtractor = BoundedEpubArchiveExtractor(),
                migrationStore = PerfMemoryStore(),
            )
            val log = dev.shinsou.kmp.contract.LocalBatchImportLog()
            runBlocking { withTimeout(TIMEOUT_MS) { manager.importLocalBatch(listOf(ImportedDocument(file.name, source)), log) } }
            var opened = 0
            var openFailures = 0
            var firstOpenFailure = ""
            // The book entries that were imported, by their full path inside the ZIP (a title is not an identity: two books may share one).
            val titles = ArrayList<String>()
            log.imported.forEach { book ->
                titles += (log.importedFrom[book.mangaId] ?: book.title).substringAfter('›').trim()
                val chapters = repository.currentSnapshot.chapters.filter { it.mangaId == book.mangaId }.sortedBy { it.chapterNumber }
                var withBody = 0
                listOfNotNull(chapters.firstOrNull(), chapters.lastOrNull()).distinct().forEach { chapter ->
                    try {
                        runBlocking { check(hasBody(checkNotNull(manager.loadReaderChapter(book.mangaId, chapter.id).typedSession) { "no typed session" })) { "the chapter has no body" } }
                        opened += 1
                        withBody += 1
                    } catch (failure: Throwable) {
                        openFailures += 1
                        if (firstOpenFailure.isEmpty()) firstOpenFailure = "${failure.javaClass.simpleName}: ${failure.message.orEmpty().take(160)}"
                    }
                }
                // Every book that was imported has to have been read: a book none of whose chapters opens with a body is not a success.
                expect(withBody > 0, "$relative > ${book.title}") { "no chapter was read with a body (${chapters.size} chapter(s)): $firstOpenFailure" }
            }
            val chapters = log.imported.sumOf { it.pageCount }
            // What the batch did, in the format of SHINSOU_REAL_BOOKS_EXPECTATIONS, beside the titles of the TXT files (book text: outside the repository): to be read, and kept as the expectation once it is right.
            Files.writeString(
                titlesDir.resolve(relative.replace('/', '_') + ".zipbooks.tsv"),
                (titles.map { "$relative\tbook\t$it" } + log.skipped.map { "$relative\tskip\t${it.name.substringAfter('›').trim()}" } +
                    log.failed.map { "$relative\tfail\t${it.name.substringAfter('›').trim()}" }).joinToString("\n", postfix = "\n"),
            )
            val lines = expectations?.get(relative.replace('\\', '/'))
            if (accepting) expect(lines != null, relative) { "SHINSOU_REAL_BOOKS_EXPECTATIONS has no line for this ZIP" }
            if (lines != null) {
                // What the fixture is expected to give: exactly these books, exactly these skips, exactly these failures, each with its count.
                fun exact(kind: String, got: List<String>) {
                    val wanted = lines.filter { it.first == kind }.map { it.second }.sorted()
                    expect(got.sorted() == wanted, relative) { "the ${kind}s are not the expected ones: got ${got.sorted()} (${got.size}), expected $wanted (${wanted.size})" }
                }
                exact("book", titles)
                exact("skip", log.skipped.map { it.name.substringAfter('›').trim() })
                exact("fail", log.failed.map { it.name.substringAfter('›').trim() })
            }
            expect(openFailures == 0, relative) { "$openFailures chapter(s) of the imported books could not be opened" }
            val failures = log.failed.joinToString(" ; ") { "${it.name.substringAfter('›').trim()}: ${(it.error as? LocalContentImportException)?.reason ?: it.error.javaClass.simpleName}" }
            return row(
                relative, file, "zip:books", if (!accepting) "BOOKS_INVENTORY" else if (log.failed.isEmpty()) "BOOKS_OK" else "BOOKS_PARTIAL",
                "imported=${log.imported.size} failed=${log.failed.size} skipped=${log.skipped.size} total=${log.total}; opened=$opened/${opened + openFailures}; $failures".take(400),
                6 to chapters.toString(), 7 to millis(started),
            )
        } catch (failure: Throwable) {
            expect(false, relative) { "${failureLabel(failure)}: ${failure.message.orEmpty().take(200)}" }
            return row(relative, file, "zip:books", failureLabel(failure), failure.message.orEmpty().take(300), 7 to millis(started))
        } finally {
            try {
                driver?.close()
            } catch (_: Throwable) {
            }
            source.close()
            directory.toFile().deleteRecursively()
        }
    }

    /** Whether the opened chapter has something to read: text, an EPUB document or a page. */
    private fun hasBody(session: TypedReaderContentSession): Boolean = when (session.content.representation) {
        is ContentRepresentation.PlainText -> !session.canonicalText.isNullOrBlank()
        else -> session.content.navigation.itemCount > 0
    }

    private class Outcome(val chapters: Int, val question: LocalTextSplitQuestion?, val encoding: String, val opened: String)

    private fun runImport(file: File, realFiles: Boolean = false): Outcome {
        val directory = Files.createTempDirectory("shinsou-real-books")
        var driver: JdbcSqliteDriver? = null
        val source = StressFileSource(file)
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
                if (realFiles) DesktopAppFileSystem(directory.resolve("files")) else PerfNoFiles(),
                contentFoundation = foundation,
                epubArchiveExtractor = BoundedEpubArchiveExtractor(),
                migrationStore = PerfMemoryStore(),
            )
            var asked: LocalTextSplitQuestion? = null
            var encoding = "not asked"
            val result = runBlocking {
                manager.importLocalDocuments(
                    listOf(ImportedDocument(file.name, source)),
                    chooseTextEncoding = { question: LocalTextEncodingQuestion ->
                        encoding = "asked: recommended ${question.recommended}, candidates ${question.candidates.joinToString("/") { it.encoding.name }}"
                        question.recommended
                    },
                    chooseTextSplit = { question ->
                        asked = question
                        TextSplitEditor(question).view().plan().toLocalTextSplitChoice()
                    },
                ).single()
            }
            val chapters = repository.currentSnapshot.chapters.filter { it.mangaId == result.mangaId }.sortedBy { it.chapterNumber }
            val picks = (listOf(0, chapters.size - 1) + List(10) { Random(chapters.size + it).nextInt(maxOf(1, chapters.size)) }).distinct().filter { it in chapters.indices }
            var failures = 0
            var firstFailure = ""
            picks.forEach { index ->
                try {
                    runBlocking { check(hasBody(checkNotNull(manager.loadReaderChapter(result.mangaId, chapters[index].id).typedSession) { "no typed session" })) { "the chapter has no body" } }
                } catch (failure: Throwable) {
                    failures += 1
                    if (firstFailure.isEmpty()) firstFailure = "chapter $index: ${failure.javaClass.simpleName}: ${failure.message.orEmpty().take(100)}"
                }
            }
            return Outcome(chapters.size, asked, encoding, "opened ${picks.size - failures}/${picks.size} $firstFailure".trim())
        } finally {
            try {
                driver?.close()
            } catch (_: Throwable) {
            }
            source.close()
            directory.toFile().deleteRecursively()
        }
    }

    private fun importText(file: File, relative: String, titlesDir: Path): List<String> {
        val started = System.nanoTime()
        val sniff = sniff(file)
        return try {
            val result = runBlocking { withTimeout(TIMEOUT_MS) { runImport(file) } }
            val question = result.question
            val stats = question?.let { chapterStats(it) }
            question?.let { writeTitles(titlesDir, relative, it) }
            val heuristic = sniff.text?.let { headingHeuristic(it) } ?: "no-decode"
            // The chapters that were opened are the proof of the import: one that cannot be opened is not a success.
            val openedOf = Regex("opened (\\d+)/(\\d+)").find(result.opened)?.destructured
            expect(openedOf != null && openedOf.component1() == openedOf.component2() && openedOf.component1().toInt() > 0, relative) { "chapters did not all open (or none was read with a body): ${result.opened}" }
            row(
                relative, file, "txt", "SUCCESS", "${result.opened}; large=${question?.largeText}; textLength=${question?.textLength}",
                6 to result.chapters.toString(), 7 to millis(started), 9 to sniff.name, 10 to result.encoding,
                11 to (stats ?: "no split question"), 18 to heuristic,
            )
        } catch (failure: Throwable) {
            val reason = (failure as? LocalContentImportException)?.reason?.name ?: "-"
            expect(false, relative) { "TXT import ${failureLabel(failure)} (reason=$reason): ${failure.message.orEmpty().take(160)}" }
            row(relative, file, "txt", failureLabel(failure), "reason=$reason ${failure.message.orEmpty().take(250)}", 7 to millis(started), 9 to sniff.name)
        }
    }

    private fun failureLabel(failure: Throwable): String = when {
        failure is LocalContentImportException -> "REJECTED"
        failure is OutOfMemoryError || failure.cause is OutOfMemoryError -> "OOM"
        else -> "ERROR(${failure.javaClass.simpleName})"
    }

    private fun millis(started: Long): String = ((System.nanoTime() - started) / 1_000_000).toString()

    // chapters; kinds; min/median/max length; tiny; huge; leading; first title; suspicions; duplicates/out-of-order
    private fun chapterStats(question: LocalTextSplitQuestion): String {
        val entries = question.detected
        val lengths = entries.indices.map { (entries.getOrNull(it + 1)?.startUtf16 ?: question.textLength) - entries[it].startUtf16 }
        val sorted = lengths.sorted()
        val heading = entries.count { it.kind == LocalTextSplitKind.HEADING }
        val part = entries.count { it.kind == LocalTextSplitKind.PART }
        val leading = entries.count { it.kind == LocalTextSplitKind.LEADING }
        val bodies = entries.indices.filter { entries[it].kind == LocalTextSplitKind.HEADING }.map { lengths[it] }
        val suspicions = entries.flatMap { it.suspicions }.groupingBy { it.name }.eachCount()
        val longTitles = entries.count { it.title.length > LONG_TITLE }
        return "n=${entries.size} heading=$heading part=$part leading=$leading min=${sorted.firstOrNull()} median=${sorted.getOrNull(sorted.size / 2)} " +
            "max=${sorted.lastOrNull()} tiny<200=${bodies.count { it < TINY }} huge>100k=${lengths.count { it > HUGE }} longTitles>$LONG_TITLE=$longTitles suspicions=$suspicions"
    }

    private fun writeTitles(dir: Path, relative: String, question: LocalTextSplitQuestion) {
        val name = relative.replace('/', '_') + ".titles.tsv"
        val entries = question.detected
        val text = buildString {
            entries.forEachIndexed { index, entry ->
                val end = entries.getOrNull(index + 1)?.startUtf16 ?: question.textLength
                append(index).append('\t').append(entry.startUtf16).append('\t').append(end - entry.startUtf16).append('\t')
                append(entry.kind).append('\t').append(entry.suspicions.joinToString(",")).append('\t').append(entry.title.replace('\t', ' ')).append('\n')
            }
        }
        Files.writeString(dir.resolve(name), text)
    }

    private class Sniffed(val name: String, val text: String?)

    /** An independent reading of the file's encoding (BOM, strict UTF-8, then strict GB18030 or Big5); the app's own choice is noted separately. */
    private fun sniff(file: File): Sniffed {
        if (file.length() > SNIFF_LIMIT) return Sniffed("skipped(size)", null)
        val bytes = file.readBytes()
        val bom = when {
            bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte() -> "UTF-16LE" to 2
            bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte() -> "UTF-16BE" to 2
            bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte() -> "UTF-8" to 3
            else -> null
        }
        val candidates = if (bom != null) listOf(bom.first) else listOf("UTF-8", "GB18030", "Big5")
        val skip = bom?.second ?: 0
        candidates.forEach { charset ->
            val decoded = strictDecode(bytes, skip, charset) ?: return@forEach
            val crlf = if (decoded.contains("\r\n")) "+CRLF" else ""
            return Sniffed((if (bom != null) "$charset(BOM)" else charset) + crlf, decoded)
        }
        return Sniffed("undecodable", null)
    }

    private fun strictDecode(bytes: ByteArray, skip: Int, charset: String): String? = try {
        Charset.forName(charset).newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes, skip, bytes.size - skip)).toString()
    } catch (_: CharacterCodingException) {
        null
    }

    private fun headingHeuristic(text: String): String {
        val counts = LinkedHashMap<String, Int>()
        text.lineSequence().forEach { raw ->
            val line = raw.trim()
            if (line.isEmpty() || line.length > HEURISTIC_LINE) return@forEach
            HEURISTICS.forEach { (name, regex) -> if (regex.containsMatchIn(line)) counts.merge(name, 1) { a, b -> a + b } }
        }
        return counts.entries.joinToString(" ") { "${it.key}=${it.value}" }.ifEmpty { "none" }
    }

    private companion object {
        /** The kinds a line of the expectations may have; any other is refused when the file is read. */
        val EXPECTATION_KINDS: Set<String> = setOf("book", "skip", "fail", "waive")

        /** The lines of an expectations file by file; a line that is not `<file><TAB><kind><TAB><value>` or has a kind that is none of [EXPECTATION_KINDS] is an error. */
        fun parseExpectations(lines: List<String>): Map<String, List<Pair<String, String>>> =
            lines.map { it.trimEnd() }.filter { it.isNotBlank() && !it.startsWith("#") }.map { it.split('\t') }
                .onEach {
                    require(it.size == 3) { "SHINSOU_REAL_BOOKS_EXPECTATIONS: a line is <file><TAB><kind><TAB><value>: $it" }
                    require(it[1] in EXPECTATION_KINDS) { "SHINSOU_REAL_BOOKS_EXPECTATIONS: unknown kind '${it[1]}' (one of ${EXPECTATION_KINDS.joinToString()}): $it" }
                }
                .groupBy({ it[0] }, { it[1] to it[2] })

        const val TIMEOUT_MS = 20L * 60_000L
        const val SNIFF_LIMIT = 64L * MIB
        const val LONG_TITLE = 40
        const val TINY = 200
        const val HUGE = 100_000
        const val HEURISTIC_LINE = 60
        val HEADER = listOf(
            "file", "ext", "bytes", "kind", "result", "detail", "chapters", "millis", "peak", "sniffEncoding", "appEncoding", "stats",
            "", "", "", "", "", "", "heuristic", "notes",
        ).joinToString("\t")
        const val NUM = "[0-9０-９零〇一二三四五六七八九十百千兩两]+"
        val HEURISTICS = listOf(
            "ch" to Regex("^第\\s*$NUM\\s*[章話话回節节卷集部]"),
            "chapterEn" to Regex("^(chapter|ch\\.?)\\s*\\d+", RegexOption.IGNORE_CASE),
            "special" to Regex("^(序章|終章|终章|番外|外傳|外传|後記|后记|尾聲|尾声|楔子|前言|後日談|后日谈)"),
            "numeric" to Regex("^\\d{1,4}\\s*([.、:：]\\s*\\S.*)?$"),
        )
    }
}
