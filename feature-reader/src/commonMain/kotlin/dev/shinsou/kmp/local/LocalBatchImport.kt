package dev.shinsou.kmp.local

import dev.shinsou.kmp.content.acquisition.EpubAcquisitionException
import dev.shinsou.kmp.content.acquisition.ZipBookArchive
import dev.shinsou.kmp.content.acquisition.ZipBookEntry
import dev.shinsou.kmp.content.blob.ImportScratchDirectory
import dev.shinsou.kmp.contract.BatchLocalWorkReporter
import dev.shinsou.kmp.contract.ImportedDocument
import dev.shinsou.kmp.contract.LocalBatchImportLog
import dev.shinsou.kmp.contract.LocalImportFailure
import dev.shinsou.kmp.contract.LocalImportSkipReason
import dev.shinsou.kmp.contract.LocalImportSkipped
import dev.shinsou.kmp.contract.LocalImportResult
import dev.shinsou.kmp.contract.LocalWorkReporterContext
import dev.shinsou.kmp.contract.ZipNameEncoding
import dev.shinsou.kmp.contract.localWorkReporter
import dev.shinsou.kmp.data.ShinsouRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/*
 * The batch import (docs/architecture/0011 section 8): the files the user picked, and the books inside the ZIPs among them, are imported one
 * after another as one work. Planning reads only what says what a file holds (the central directory of a ZIP); each book is then imported
 * by itself, so one that fails (or is skipped) leaves the others as they are, and the books done are kept when the work is cancelled.
 * A TXT or EPUB is asked about as in a single import when the batch has somebody to ask ([LocalTextImportQuestions]); the user cancelling that
 * question skips that book only (section 8.11).
 */

/** One book (or comic) of a batch: what the import imports as one title. [name] is what the screen calls it. */
internal sealed interface BatchItem {
    val name: String
}

/** A TXT or EPUB that was picked itself. */
internal class DirectBook(val document: ImportedDocument) : BatchItem {
    override val name: String get() = document.name
}

/** The loose images picked: together one comic, read whole as the pictures of a comic always were. */
internal class ComicBook(val documents: List<ImportedDocument>, override val name: String) : BatchItem

/** A CBZ, or a ZIP that is a comic: its [pages] are expanded from [archive] one at a time while the comic is imported, never held together. */
internal class ArchivedComic(val pages: ArchivePages, val archive: ImportedDocument) : BatchItem {
    override val name: String get() = archive.name
}

/** A TXT or EPUB inside [zip], which is [archive]. */
internal class ArchivedBook(val zip: ZipBookArchive, val archive: ImportedDocument, val entry: ZipBookEntry) : BatchItem {
    override val name: String get() = "${archive.name} › ${entry.path}"
}

/** A file of the batch that could not be read as what it is (a damaged ZIP, a ZIP with nothing to import): it is a failure the user is told, in its place. */
internal class UnreadableBook(override val name: String, val error: Throwable) : BatchItem

/** What planning a batch made of the picked documents. */
internal class BatchPlan(val books: List<BatchItem>, val skipped: List<LocalImportSkipped>, val legacyNames: Boolean = false, val guessedNames: Boolean = false)

/** What the batch import uses of the manager that owns the library: its lock, its rollback, and the import of one TXT, EPUB or comic. */
@Suppress("LongParameterList") // Each is one thing the manager lends; none of them has a default worth having.
internal class BatchServices(
    val importLock: Mutex,
    val repository: ShinsouRepository,
    val rollback: LocalLibraryRollback,
    val scratch: ImportScratchDirectory?,
    val hasTypedContent: Boolean,
    val dispatcher: CoroutineDispatcher,
    val importTyped: suspend (ImportedDocument, Boolean, LocalTextImportQuestions, LibraryWrites) -> LocalTextImportAnswer<LibraryChange>?,
    val importComic: suspend (List<ImportedDocument>, Boolean, LibraryWrites) -> Unit,
    val importArchivedComic: suspend (ImportedDocument, ArchivePages, Boolean, LibraryWrites) -> Unit,
    val undo: suspend (LibraryWrites) -> Unit,
    /** How a book is taken out of its archive; a test replaces it to cancel at a chosen moment. */
    val unpack: (ZipBookArchive, ZipBookEntry, ImportScratchDirectory, () -> Unit) -> UnpackedZipBook = ::unpackZipBook,
)

/** Plans and runs the batch import of picked documents with [services]. */
internal class LocalBatchImport(
    private val services: BatchServices,
    private val writeLibrary: suspend (suspend () -> Unit) -> Unit,
    private val syncContentBodies: Boolean,
    private val questions: LocalTextImportQuestions,
    /** How the names of the entries of the ZIPs are read: guessed, or as the user chose when the guess was wrong. */
    private val nameEncoding: ZipNameEncoding = ZipNameEncoding.AUTO,
) {
    /** Whether a ZIP of the batch had names that needed a code page (set while planning). */
    private var legacyNames = false
    private var guessedNames = false

    /** What is to be imported: files by natural order of name, a ZIP's books by theirs, the loose pictures as one comic last. */
    suspend fun plan(documents: List<ImportedDocument>): BatchPlan {
        val books = mutableListOf<BatchItem>()
        val skipped = mutableListOf<LocalImportSkipped>()
        val pictures = mutableListOf<ImportedDocument>()
        val checkpoint = checkpointOf(currentCoroutineContext())
        documents.sortedWith { left, right -> naturalPathComparator.compare(left.name, right.name) }.forEach { document ->
            currentCoroutineContext().ensureActive()
            when (fileExtension(document.name)) {
                in LOCAL_TYPED_CONTENT_EXTENSIONS -> books += DirectBook(document)
                in LOCAL_IMAGE_EXTENSIONS -> pictures += document
                "cbz" -> books += planCbz(document, checkpoint, skipped)
                LOCAL_ZIP_EXTENSION -> books += planZip(document, checkpoint, skipped)
                else -> skipped += LocalImportSkipped(document.name, LocalImportSkipReason.UNSUPPORTED_TYPE)
            }
        }
        if (pictures.isNotEmpty()) books += ComicBook(pictures, deriveLocalTitle(pictures.map(ImportedDocument::name)))
        return BatchPlan(books, skipped, legacyNames, guessedNames)
    }

    @Suppress("TooGenericExceptionCaught", "SuspendFunSwallowedCancellation") // A ZIP that cannot be read is one failed book, not the end of the batch.
    private suspend fun planZip(document: ImportedDocument, checkpoint: () -> Unit, skipped: MutableList<LocalImportSkipped>): List<BatchItem> =
        unreadableAsABook(document) {
            val zip = withContext(services.dispatcher) { openZipBooks(document, checkpoint, nameEncoding) }
            if (zip.legacyNames) legacyNames = true
            if (zip.guessedNames) guessedNames = true
            when (val contents = classifyZip(zip.entries)) {
                is ZipContents.Comic -> {
                    contents.skipped.forEach { skipped += it.toSkipped(document) }
                    if (contents.pages.isEmpty()) listOf(UnreadableBook(document.name, noContent(document))) else listOf(ArchivedComic(ArchivePages(zip, contents.pages), document))
                }
                is ZipContents.Empty -> {
                    contents.skipped.forEach { skipped += it.toSkipped(document) }
                    listOf(UnreadableBook(document.name, noContent(document)))
                }
                is ZipContents.Books -> {
                    contents.skipped.forEach { skipped += it.toSkipped(document) }
                    contents.books.map { entry -> ArchivedBook(zip, document, entry) }
                }
            }
        }

    /** A CBZ is a comic whatever it holds: the pictures of its index, as the pages of a ZIP of pictures are. */
    private suspend fun planCbz(document: ImportedDocument, checkpoint: () -> Unit, skipped: MutableList<LocalImportSkipped>): List<BatchItem> =
        unreadableAsABook(document) {
            val zip = withContext(services.dispatcher) { openZipBooks(document, checkpoint, nameEncoding) }
            if (zip.legacyNames) legacyNames = true
            if (zip.guessedNames) guessedNames = true
            val pages = comicPagesOf(zip.entries)
            // A CBZ is a comic whatever else it holds; what the archive has that is not a page (a TXT, an EPUB, a damaged picture...) is told as it would be of a ZIP.
            cbzSkipped(zip.entries).forEach { skipped += it.toSkipped(document) }
            listOf(ArchivedComic(ArchivePages(zip, pages), document))
        }

    @Suppress("TooGenericExceptionCaught", "SuspendFunSwallowedCancellation") // An archive that cannot be read is one failed book, not the end of the batch.
    private suspend fun unreadableAsABook(document: ImportedDocument, plan: suspend () -> List<BatchItem>): List<BatchItem> =
        try {
            plan()
        } catch (error: CancellationException) {
            throw error
        } catch (error: LocalContentImportException) {
            listOf(UnreadableBook(document.name, error))
        } catch (error: Throwable) {
            listOf(UnreadableBook(document.name, importFailure("Unable to import “${document.name}”", error)))
        }

    private fun noContent(archive: ImportedDocument) = LocalContentImportException(
        "“${archive.name}” contains no books or pictures to import.",
        reason = LocalImportFailureReason.ARCHIVE_NO_SUPPORTED_CONTENT,
    )

    private fun SkippedZipEntry.toSkipped(archive: ImportedDocument) = LocalImportSkipped("${archive.name} › ${entry.path}", reason)

    /** Imports the books of [plan] in order, one work: each is reported to the reporter of the context as "book i of N", and its outcome goes to [log]. */
    suspend fun run(plan: BatchPlan, log: LocalBatchImportLog) {
        plan.skipped.forEach(log::recordSkipped)
        log.recordTotal(plan.books.size)
        log.recordNameEncoding(nameEncoding)
        if (plan.legacyNames) log.recordLegacyNames()
        if (plan.guessedNames) log.recordGuessedNames()
        val outer = currentCoroutineContext().localWorkReporter()
        plan.books.forEachIndexed { index, book ->
            currentCoroutineContext().ensureActive()
            val reporter = BatchLocalWorkReporter(outer, index + 1, plan.books.size, book.name)
            reporter.begin()
            runBook(book, log, reporter)
        }
    }

    @Suppress("TooGenericExceptionCaught", "SuspendFunSwallowedCancellation") // Whatever fails a book is that book's failure; a cancellation is the work's.
    private suspend fun runBook(book: BatchItem, log: LocalBatchImportLog, reporter: BatchLocalWorkReporter) {
        try {
            val results = withContext(LocalWorkReporterContext(reporter)) { importBook(book) }
            if (results == null) {
                log.recordSkipped(LocalImportSkipped(book.name, LocalImportSkipReason.USER_SKIPPED))
            } else {
                // What is counted is the titles that came to be: a file that is a title this batch has made already is that title, said once.
                val known = log.imported.mapTo(HashSet(), LocalImportResult::mangaId)
                val (fresh, repeated) = results.partition { known.add(it.mangaId) }
                log.recordImported(fresh)
                log.recordImportedFrom(fresh, book.name)
                if (fresh.isEmpty() && repeated.isNotEmpty()) log.recordSkipped(LocalImportSkipped(book.name, LocalImportSkipReason.DUPLICATE))
                // This book may have replaced a title an earlier one of the batch made (the same TXT read in another encoding): the log is what the library has.
                val inLibrary = services.repository.library().mapTo(HashSet()) { it.manga.id }
                log.retainImported { result -> result.mangaId in inLibrary }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (expected: LocalImportCancelledByUser) {
            // The user cancelled this book's split preview: what it wrote is taken back already, and the others go on.
            log.recordSkipped(LocalImportSkipped(book.name, LocalImportSkipReason.USER_SKIPPED))
        } catch (error: Throwable) {
            log.recordFailed(LocalImportFailure(book.name, error))
        }
    }

    /**
     * Imports one book as a unit of its own, under the import lock for as long as it takes (the lock is let go between books, so a restore or the
     * background conversion is not held up by a whole batch): what it wrote is taken back when it fails or is cancelled, and stays when it is done.
     * Null when the user skipped the file; the titles imported otherwise.
     */
    @Suppress("TooGenericExceptionCaught") // Whatever ends the book, even a cancellation, takes back what it wrote and is rethrown unchanged.
    private suspend fun importBook(book: BatchItem): List<LocalImportResult>? {
        if (book is UnreadableBook) throw book.error
        return services.importLock.withLock {
            val library = LibraryWrites(writeLibrary, mutableListOf())
            val superseded = linkedMapOf<String, LibraryChange>()
            var answer: LocalTextImportAnswer<LibraryChange>? = null
            try {
                when (book) {
                    is DirectBook -> answer = importTyped(book.document, library, superseded)
                    is ArchivedBook -> answer = importArchived(book, library, superseded)
                    is ComicBook -> services.importComic(book.documents, syncContentBodies, library)
                    is ArchivedComic -> services.importArchivedComic(book.archive, book.pages, syncContentBodies, library)
                    is UnreadableBook -> Unit
                }
                // A TXT read in another encoding than before replaces its earlier title, as in any import.
                if (superseded.isNotEmpty()) {
                    writeLibrary { superseded.forEach { (url, replacement) -> library.changes += services.rollback.removeFromLibrary(url, replacement) } }
                }
            } catch (error: Throwable) {
                services.undo(library)
                throw error
            }
            // The book is in for good: what the user answered for the rest holds from the next book on (a book that failed above decided nothing).
            answer?.let(questions::applyToRestFrom)
            val skippedByUser = (book is DirectBook || book is ArchivedBook) && library.changes.isEmpty()
            if (skippedByUser) null else resultsOf(library, superseded)
        }
    }

    /** The titles [library] wrote, but not those a later restore or sync replaced (their ids can belong to another title by now). */
    private fun resultsOf(library: LibraryWrites, superseded: Map<String, LibraryChange>): List<LocalImportResult> =
        library.changes.filter { change -> change.chapterUrl !in superseded.keys && services.repository.manga(change.after.id)?.url == change.after.url }
            .mapNotNull(LibraryChange::result)
            .distinctBy(LocalImportResult::mangaId)

    private suspend fun importTyped(
        document: ImportedDocument,
        library: LibraryWrites,
        superseded: MutableMap<String, LibraryChange>,
    ): LocalTextImportAnswer<LibraryChange>? {
        if (!services.hasTypedContent) {
            throw LocalContentImportException("TXT/EPUB import requires the shared content database on this platform.")
        }
        val answer = services.importTyped(document, syncContentBodies, questions, library) ?: return null
        val change = answer.result
        change.chapterUrl?.let(superseded::remove)
        change.supersededChapterUrls.forEach { superseded[it] = change }
        return answer
    }

    /** Takes [book]'s entry out of its archive into a scratch file, imports it as the TXT or EPUB it is, and lets the file go. */
    private suspend fun importArchived(
        book: ArchivedBook,
        library: LibraryWrites,
        superseded: MutableMap<String, LibraryChange>,
    ): LocalTextImportAnswer<LibraryChange>? {
        val scratch = services.scratch ?: throw LocalContentImportException("TXT/EPUB import requires the shared content database on this platform.")
        val checkpoint = checkpointOf(currentCoroutineContext())
        val unpacked = unpackedOffCaller(services.dispatcher) {
            try {
                services.unpack(book.zip, book.entry, scratch, checkpoint)
            } catch (error: EpubAcquisitionException) {
                throw importFailure("Unable to import “${book.entry.fileName}”", error)
            }
        }
        try {
            return importTyped(unpacked.document, library, superseded)
        } finally {
            withContext(NonCancellable) { unpacked.close() }
        }
    }
}
