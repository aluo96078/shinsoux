package dev.shinsou.kmp.local

import dev.shinsou.kmp.content.acquisition.DEFAULT_MAXIMUM_EPUB_ARCHIVE_BYTES
import dev.shinsou.kmp.content.acquisition.EpubAcquisitionException
import dev.shinsou.kmp.content.acquisition.EpubArchiveExtractor
import dev.shinsou.kmp.content.acquisition.LEGACY_EPUB_BODY_BYTES
import dev.shinsou.kmp.content.acquisition.LEGACY_TEXT_LIMIT_BYTES
import dev.shinsou.kmp.content.acquisition.LocalImagePageSource
import dev.shinsou.kmp.concurrent.runCatchingCancellable
import dev.shinsou.kmp.content.ContentFoundationRuntime
import dev.shinsou.kmp.contract.LocalBatchImportLog
import dev.shinsou.kmp.contract.LocalBookTextAction
import dev.shinsou.kmp.contract.LocalEpubLayoutReason
import dev.shinsou.kmp.contract.LocalImportResult
import dev.shinsou.kmp.contract.LocalLibraryMaintenance
import dev.shinsou.kmp.contract.LocalResplitResult
import dev.shinsou.kmp.contract.LocalWorkPhase
import dev.shinsou.kmp.contract.LocalWorkProgressSession
import dev.shinsou.kmp.contract.localWorkReporter
import dev.shinsou.kmp.files.KeyValueStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import dev.shinsou.kmp.contract.LocalTextEncoding
import dev.shinsou.kmp.contract.LocalTextEncodingQuestion
import dev.shinsou.kmp.contract.LocalTextSplitChoice
import dev.shinsou.kmp.contract.LocalTextSplitQuestion
import dev.shinsou.kmp.content.acquisition.TextSplitPlan
import dev.shinsou.kmp.content.acquisition.TextSplitTooLargeException
import dev.shinsou.kmp.data.ShinsouRepository
import dev.shinsou.kmp.domain.model.Chapter
import dev.shinsou.kmp.domain.model.LOCAL_SOURCE_ID
import dev.shinsou.kmp.domain.model.Manga
import dev.shinsou.kmp.domain.model.encodeTypedLocalPublicationUrl
import dev.shinsou.kmp.domain.model.LocalPackageKind
import dev.shinsou.kmp.files.AppFileSystem
import dev.shinsou.kmp.logging.Log
import dev.shinsou.kmp.logging.QuotesExternalText
import dev.shinsou.kmp.contract.ContentCallbacks
import dev.shinsou.kmp.contract.ImportedDocument
import dev.shinsou.kmp.contract.ImportedDocumentLimits
import dev.shinsou.kmp.contract.ReaderChapter
import dev.shinsou.kmp.contract.ReaderPage
import dev.shinsou.kmp.contract.ZipNameEncoding
import kotlin.time.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

public data class LocalTypedProjectionRepairResult(
    val mangaRowsCreated: Int,
    val chapterRowsCreated: Int,
    /** Titles written with the old `publication/acquisition` URL that now have the publication URL. */
    val mangaUrlsRewritten: Int = 0,
)

/**
 * An import failed. The message names the user's documents and titles: it is shown to the user,
 * never logged ([QuotesExternalText]).
 */
public open class LocalContentImportException(
    message: String,
    cause: Throwable? = null,
    /** Why it failed, for a message in the user's language (the [message] itself is English); [LocalImportFailureReason.UNKNOWN] when nothing is known. */
    public val reason: LocalImportFailureReason = LocalImportFailureReason.UNKNOWN,
) : Exception(message, cause), QuotesExternalText {
    override val loggableSummary: String get() = "LocalContentImportException"
}

/** The kinds of reason an import fails for that a screen can tell the user apart ([LocalContentImportException.reason]). */
public enum class LocalImportFailureReason {
    /** The device ran out of memory reading the file: the file (or one part of it) is too big for this device to read. */
    OUT_OF_MEMORY,

    /** A limit of the library (what a book may be, how much metadata it may have, how many chapters) is exceeded; the limit is named in the message. */
    FILE_TOO_LARGE,

    /** The file is not a valid book (damaged, or does not follow the format). */
    INVALID_FORMAT,

    /** There is not enough free space on the device. */
    INSUFFICIENT_STORAGE,

    /** A ZIP that holds no book (TXT, EPUB) and no picture: it is not damaged, it has nothing to import. */
    ARCHIVE_NO_SUPPORTED_CONTENT,

    /** A file inside a ZIP is encrypted or compressed in a way this app does not read. */
    ARCHIVE_ENTRY_UNSUPPORTED,

    /** A file inside a ZIP is a Unix symbolic link, not a file. */
    ARCHIVE_ENTRY_SYMLINK,

    /** The ZIP has more than one file of this path: which is meant is not known. */
    ARCHIVE_ENTRY_DUPLICATE,

    /** The data of a file inside a ZIP disagrees with the ZIP's directory, or overlaps another file's. */
    ARCHIVE_ENTRY_CORRUPT,

    /**
     * The library holds the plain text an earlier version made of this very file, but its body is gone (a metadata-only backup was restored): it cannot
     * be given back, and importing the file again would make a second title beside it, so the book is refused (docs/reports/0013 section 9.K).
     */
    HELD_BODY_MISSING,

    /**
     * The library holds this EPUB cut by a plan the store would now cut another way (its metadata budget adjusted it), so giving it its body back would make
     * a second title beside it: the book is not imported (docs/reports/0013 section 9.O).
     */
    HELD_PLAN_CHANGED,

    UNKNOWN,
}

/**
 * Appends why an import failed, so the user can act on it (for example an unsupported text
 * encoding or a file over a limit) instead of seeing only that it failed.
 */
/**
 * The exception for an import that failed with [error]: the reason it is sorted into ([LocalImportFailureReason]) and a message that says
 * so. An [OutOfMemoryError] is only reported (the work that ran out of memory is over; it is not retried), and its own text ("Java heap
 * space") is not what the user is shown.
 */
internal fun importFailure(summary: String, error: Throwable): LocalContentImportException {
    val reason = failureReasonOf(error)
    val message = when (reason) {
        LocalImportFailureReason.OUT_OF_MEMORY ->
            "$summary: the device ran out of memory reading it. The file, or a part of it, is too large to import here."
        else -> withFailureReason(summary, error)
    }
    return LocalContentImportException(message, error, reason)
}

/** Sorts [error] (and what caused it) into a [LocalImportFailureReason]; the first cause that says anything decides. */
internal fun failureReasonOf(error: Throwable): LocalImportFailureReason {
    val chain = generateSequence(error) { it.cause }.take(MAX_CAUSE_DEPTH).toList()
    return when {
        chain.any { it is OutOfMemoryError } -> LocalImportFailureReason.OUT_OF_MEMORY
        chain.any { it is LocalContentImportException && it.reason != LocalImportFailureReason.UNKNOWN } ->
            chain.filterIsInstance<LocalContentImportException>().first { it.reason != LocalImportFailureReason.UNKNOWN }.reason
        chain.any { it is dev.shinsou.kmp.contract.InsufficientStorageException } -> LocalImportFailureReason.INSUFFICIENT_STORAGE
        chain.any { it is TextSplitTooLargeException } -> LocalImportFailureReason.FILE_TOO_LARGE
        chain.any { it is EpubAcquisitionException } -> chain.filterIsInstance<EpubAcquisitionException>().first().let { epub ->
            if (epub.isLimitExceeded) LocalImportFailureReason.FILE_TOO_LARGE else LocalImportFailureReason.INVALID_FORMAT
        }
        else -> LocalImportFailureReason.UNKNOWN
    }
}

private const val MAX_CAUSE_DEPTH: Int = 12

private fun withFailureReason(summary: String, error: Throwable): String {
    val reason = generateSequence(error) { it.cause }
        .firstNotNullOfOrNull { it.message?.trim()?.takeIf(String::isNotEmpty) }
    return if (reason == null) "$summary." else "$summary: ${reason.take(MAX_FAILURE_REASON_CHARS)}"
}

private const val MAX_FAILURE_REASON_CHARS: Int = 200

/** A restore while one title is prepared is rare; one after each of several attempts is not expected. */
private const val MAX_PREPARE_ATTEMPTS: Int = 3


/** Local content cannot be read. The message can name the title: shown, never logged. */
public class LocalContentUnavailableException(message: String) : Exception(message), QuotesExternalText {
    override val loggableSummary: String get() = "LocalContentUnavailableException"
}

/**
 * Source 0 implementation and remote-content decorator.
 *
 * Imported pages are copied into app-private storage. Persisted Manga/Chapter records therefore
 * remain readable after a snapshot reload as long as the corresponding page directory still exists.
 */
public class LocalContentManager(
    private val repository: ShinsouRepository,
    private val fileSystem: AppFileSystem,
    private val remote: ContentCallbacks = ContentCallbacks.None,
    contentFoundation: ContentFoundationRuntime? = null,
    epubArchiveExtractor: EpubArchiveExtractor? = null,
    private val onTypedContentCommitted: () -> Unit = {},
    private val now: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    private val defaultDispatcher: CoroutineDispatcher = Dispatchers.Default,
    /** Network scope for inline images of chapters an extension source provided. */
    private val remoteAssetScopeFor: suspend (dev.shinsou.kmp.domain.model.SourceKey) -> dev.shinsou.kmp.contract.ReaderRemoteImageFetcher? = { null },
    /** The names of the chapters of a split text that have no title of their own, in the app's language. */
    chapterNaming: LocalChapterNaming = LocalChapterNaming.English,
    /** Where the conversion of single-chapter TXT titles keeps its record across launches; in memory without one. */
    migrationStore: KeyValueStore? = null,
    /** How many passes try to convert a title before it is left as it is. */
    maxMigrationAttempts: Int = DEFAULT_MAX_MIGRATION_ATTEMPTS,
    /** The largest EPUB archive the background conversion reads ([LocalTextMigrationPolicy.maxEpubArchiveBytes]). */
    maxAutoConversionEpubBytes: Long = DEFAULT_MAX_AUTO_CONVERSION_EPUB_BYTES,
    /** The plan the background conversion cuts a text by; a test replaces it. */
    migrationPlanner: (text: String, title: String, cancellationCheckpoint: () -> Unit) -> TextSplitPlan = ::detectedSplitPlan,
    /** The size of a TXT the in-memory import still takes ([LocalTypedContentController.legacyTextLimitBytes]); a test lowers it. */
    legacyTextLimitBytes: Long = LEGACY_TEXT_LIMIT_BYTES,
    /** What an EPUB may be to be read as text ([LocalTypedContentController.legacyEpubBytes]); a test lowers it. */
    legacyEpubBytes: Long = LEGACY_EPUB_BODY_BYTES,
    /** What the rows of a split EPUB's chapters may hold ([dev.shinsou.kmp.content.acquisition.EpubSplitBudget]); a test lowers it. */
    epubSplitBudget: dev.shinsou.kmp.content.acquisition.EpubSplitBudget = dev.shinsou.kmp.content.acquisition.EpubSplitBudget(),
    /** How long a question about a large book keeps the book read for its answer ([SplitSessions.DEFAULT_TIMEOUT_MILLIS]); a test shortens it. */
    splitSessionTimeoutMillis: Long = SplitSessions.DEFAULT_TIMEOUT_MILLIS,
    /** What the account's other devices say about the local texts they hold (docs/architecture/0011 section 8.7); none without sync. */
    syncedSources: () -> List<dev.shinsou.kmp.content.acquisition.SyncedLocalSource> = { emptyList() },
) : ContentCallbacks, LocalLibraryMaintenance {
    private val importMutex = Mutex()
    private val foundationRuntime: ContentFoundationRuntime? = contentFoundation

    /** What the question about a large book keeps for its answer, with the life [splitSessionTimeoutMillis] gives it ([SplitSessions]). */
    private val splitSessions = SplitSessions(CoroutineScope(SupervisorJob() + defaultDispatcher), splitSessionTimeoutMillis)

    /** Where library writes are ordered: the shell runs its store actions here too, so the background conversion queues behind them. */
    override val libraryWriteDispatcher: CoroutineDispatcher = defaultDispatcher.limitedParallelism(1)
    private val projection = LocalTypedProjection(now, chapterNaming)
    private val imageWorks = LocalImageWorks(repository, fileSystem, now, defaultDispatcher)
    private val rollback = LocalLibraryRollback(repository, fileSystem, now)
    private val typedContent = contentFoundation?.let { foundation ->
        LocalTypedContentController(
            foundation, epubArchiveExtractor, now,
            legacyTextLimitBytes = legacyTextLimitBytes, legacyEpubBytes = legacyEpubBytes, epubSplitBudget = epubSplitBudget,
            syncedSources = syncedSources,
        )
    }
    private val textLibrary = typedContent?.let { controller ->
        val hooks = ResplitLibraryHooks(
            importNew = { library, prepare -> importIntoLibrary(library, prepare) },
            undo = { library -> undo(library) },
            prepareOffCaller = { prepare -> preparedOffCaller(defaultDispatcher, prepare) },
        )
        val resplitter = LocalTextResplitter(repository, controller, rollback, defaultDispatcher, now, hooks)
        val epub = LocalEpubConverters(
            resplitter = LocalEpubResplitter(repository, controller, rollback, defaultDispatcher, now, hooks),
            richConverter = LocalEpubRichConverter(repository, controller, rollback, defaultDispatcher, now, hooks),
            upgrader = LocalEpubRichUpgrader(repository, controller, rollback, defaultDispatcher, now, hooks),
            reverter = LocalRichEpubReverter(repository, controller, rollback, defaultDispatcher, hooks),
        )
        val ledger = migrationStore?.let(::KeyValueLocalTextMigrationLedger) ?: InMemoryLocalTextMigrationLedger()
        val policy = LocalTextMigrationPolicy(
            openTitles = { openTitles() },
            planner = migrationPlanner,
            maxAttempts = maxMigrationAttempts,
            maxEpubArchiveBytes = maxAutoConversionEpubBytes,
        )
        val config = LocalTextMigrationConfig(ledger, policy) { write -> withContext(libraryWriteDispatcher) { write() } }
        LocalTextLibrary(repository, controller, resplitter, importMutex, config, epub, splitSessions)
    }
    private val mutableConvertedTitles = MutableStateFlow(0)
    @kotlin.concurrent.Volatile
    private var openTitles: () -> Set<Long> = { emptySet() }

    override val convertedTitles: StateFlow<Int> = mutableConvertedTitles.asStateFlow()

    override fun acknowledgeConvertedTitles() {
        mutableConvertedTitles.value = 0
    }

    override fun setOpenTitles(provider: () -> Set<Long>) {
        openTitles = provider
    }

    override suspend fun importLocalDocuments(
        documents: List<ImportedDocument>,
        syncContentBodies: Boolean,
        writeLibrary: suspend (suspend () -> Unit) -> Unit,
        chooseTextEncoding: suspend (LocalTextEncodingQuestion) -> LocalTextEncoding?,
        alwaysChooseTextEncoding: Boolean,
        chooseTextSplit: (suspend (LocalTextSplitQuestion) -> LocalTextSplitChoice?)?,
    ): List<LocalImportResult> =
        try {
            val questions = LocalTextImportQuestions(chooseTextEncoding, alwaysChooseTextEncoding, chooseTextSplit)
            importLocalDocumentsOnce(documents, syncContentBodies, writeLibrary, questions)
        } finally {
            documents.forEach(ImportedDocument::close)
        }

    private suspend fun importLocalDocumentsOnce(
        documents: List<ImportedDocument>,
        syncContentBodies: Boolean,
        writeLibrary: suspend (suspend () -> Unit) -> Unit,
        questions: LocalTextImportQuestions,
    ): List<LocalImportResult> =
        importMutex.withLock {
            val selected = documents.filterNot { it.name.isBlank() }
            if (selected.isEmpty()) return@withLock emptyList()
            val typedDocuments = validateImportSelection(selected)
            val works = imageWorks.collect(selected)
            if (works.isEmpty() && typedDocuments.isEmpty()) {
                throw LocalContentImportException("No supported local content was selected.")
            }

            // Each change is recorded inside its library write: the hop back from the store queue
            // can be cancelled after the rows are committed, and rollback must still see them.
            val library = LibraryWrites(writeLibrary, mutableListOf())
            val changes = library.changes
            // The readings this import replaces, each with the title that replaces it. In import
            // order: a later file can choose again the reading an earlier one replaced.
            val superseded = linkedMapOf<String, LibraryChange>()
            try {
                importTypedDocuments(typedDocuments, syncContentBodies, questions, library, superseded)
                importImageWorks(works, syncContentBodies, library)
                // A TXT read in another encoding than before replaces its earlier title. The
                // replaced row leaves the library but stays, like any title removed from it:
                // deleting it would let the startup repair project its publication back in. It is
                // part of the import, so a failure (or cancellation) here rolls back the rest too.
                if (superseded.isNotEmpty()) {
                    writeLibrary { superseded.forEach { (url, replacement) -> changes += rollback.removeFromLibrary(url, replacement) } }
                }
            } catch (expected: LocalImportCancelledByUser) {
                // The user cancelled in the split preview: nothing is kept, and it is no failure.
                undo(library)
                return@withLock emptyList()
            } catch (error: Throwable) {
                undo(library)
                throw error
            }
            // A title whose row a later restore or sync replaced is not reported: its id can
            // belong to another title by now.
            changes.filter { change -> change.chapterUrl !in superseded.keys && repository.manga(change.after.id)?.url == change.after.url }
                .mapNotNull(LibraryChange::result)
                .distinctBy(LocalImportResult::mangaId)
        }

    override suspend fun importLocalBatch(
        documents: List<ImportedDocument>,
        log: LocalBatchImportLog,
        syncContentBodies: Boolean,
        writeLibrary: suspend (suspend () -> Unit) -> Unit,
        chooseTextEncoding: suspend (LocalTextEncodingQuestion) -> LocalTextEncoding?,
        alwaysChooseTextEncoding: Boolean,
        zipNameEncoding: ZipNameEncoding,
        chooseTextSplit: (suspend (LocalTextSplitQuestion) -> LocalTextSplitChoice?)?,
    ) {
        try {
            // The split is asked about book by book when the caller can ask (docs/architecture/0011 section 8.11); a book the library holds is reused unasked.
            val questions = LocalTextImportQuestions(chooseTextEncoding, alwaysChooseTextEncoding, chooseTextSplit, reuseHeldChoice = true, inBatch = true)
            val batch = LocalBatchImport(batchServices(), writeLibrary, syncContentBodies, questions, zipNameEncoding)
            batch.run(batch.plan(documents.filterNot { it.name.isBlank() }), log)
        } finally {
            documents.forEach(ImportedDocument::close)
        }
    }

    /** What the batch import (docs/architecture/0011 section 8) uses of this manager to import one book at a time. */
    private fun batchServices() = BatchServices(
        importLock = importMutex,
        repository = repository,
        rollback = rollback,
        scratch = foundationRuntime?.importScratch,
        hasTypedContent = typedContent != null,
        dispatcher = defaultDispatcher,
        importTyped = ::importTypedDocument,
        importComic = { documents, syncContentBodies, library -> importImageWorks(imageWorks.collect(documents), syncContentBodies, library) },
        importArchivedComic = { archive, pages, syncContentBodies, library ->
            importImageWorks(listOf(imageWorks.archiveWork(archive, pages)), syncContentBodies, library)
        },
        undo = ::undo,
    )

    private suspend fun importTypedDocuments(
        documents: List<ImportedDocument>,
        syncContentBodies: Boolean,
        questions: LocalTextImportQuestions,
        library: LibraryWrites,
        superseded: MutableMap<String, LibraryChange>,
    ) {
        documents
            .sortedWith { left, right -> naturalPathComparator.compare(left.name, right.name) }
            .forEach { document ->
                // A file the user chose not to import (its encoding question) is skipped.
                val change = importTypedDocument(document, syncContentBodies, questions, library)?.result ?: return@forEach
                change.chapterUrl?.let(superseded::remove)
                change.supersededChapterUrls.forEach { superseded[it] = change }
            }
    }

    private suspend fun importImageWorks(works: List<LocalWork>, syncContentBodies: Boolean, library: LibraryWrites) {
        works.forEach { work ->
            val typed = typedContent
            if (typed == null) {
                val whole = withContext(defaultDispatcher) { work.read(checkpointOf(currentCoroutineContext())) }
                library.run { library.changes += persistedChange(imageWorks.persist(whole)) }
            } else {
                importIntoLibrary(library) { prepareImageWork(typed, work, syncContentBodies) }
            }
        }
    }

    /**
     * Takes back every library row this import wrote, newest first, and gives back the annotations its conversions moved. Best effort: the
     * error that ended the import is the one reported. A record whose undo is settled leaves [LibraryWrites.changes]; one whose write failed stays in it.
     */
    private suspend fun undo(library: LibraryWrites) {
        withContext(NonCancellable) {
            runCatchingCancellable {
                library.run {
                    library.changes.toList().asReversed().forEach { change -> if (rollback.undo(change)) library.changes.remove(change) }
                }
            }
            library.restoreAnnotations()
        }
    }

    /**
     * Imports one typed title: [prepare] reads, parses and stages it off the store queue, then its
     * short content commit and its library rows are written as one unit under the repository lock
     * ([persistTyped]). A backup restore replaces the publication graph and the snapshot under that
     * lock, so it cannot remove a body between the commit and the rows. When a restore changed the
     * content store after [prepare] looked at it, the title is prepared again.
     */
    internal suspend fun importIntoLibrary(
        library: LibraryWrites,
        prepare: suspend () -> PreparedTypedImport,
    ): LibraryChange {
        repeat(MAX_PREPARE_ATTEMPTS) {
            val prepared = prepare()
            var written: LibraryChange? = null
            var failure: Throwable? = null
            try {
                library.run {
                    persistTyped(prepared)?.let { change ->
                        library.changes += change
                        written = change
                    }
                }
            } catch (error: Throwable) {
                failure = error
                throw error
            } finally {
                // A failed import (not a cancelled one: it goes on from what it staged) has no use for the bodies it staged.
                prepared.abandon(failed = failure != null && failure !is CancellationException)
            }
            written?.let { change ->
                // Publication/blob/outbox state is already durable. Notify only after the
                // compatibility Manga/Chapter projection is also visible, and keep the
                // callback non-blocking so derived indexing never enters the import path.
                onTypedContentCommitted()
                return change
            }
        }
        throw LocalContentImportException("The library was restored during the import. Import the files again.")
    }

    private fun persistedChange(result: LocalImportResult): LibraryChange = LibraryChange(
        before = null,
        after = checkNotNull(repository.manga(result.mangaId)),
        replacementCount = repository.snapshotReplacementCount,
        result = result,
    )

    private fun typedLibraryManga(chapterUrl: String): Manga? = repository.typedMangaOf(chapterUrl)

    /** Rejects unsupported file types and returns the TXT/EPUB documents of [selected]. */
    private fun validateImportSelection(selected: List<ImportedDocument>): List<ImportedDocument> {
        val unsupported = selected.filter {
            fileExtension(it.name) !in LOCAL_IMAGE_EXTENSIONS &&
                fileExtension(it.name) !in LOCAL_ARCHIVE_EXTENSIONS &&
                fileExtension(it.name) !in LOCAL_TYPED_CONTENT_EXTENSIONS
        }
        if (unsupported.isNotEmpty()) {
            throw LocalContentImportException(
                "Unsupported local file type: ${unsupported.joinToString { it.name }}",
            )
        }

        val typedDocuments = selected.filter { fileExtension(it.name) in LOCAL_TYPED_CONTENT_EXTENSIONS }
        if (typedDocuments.isNotEmpty() && typedContent == null) {
            throw LocalContentImportException(
                "TXT/EPUB import requires the shared content database on this platform.",
            )
        }
        return typedDocuments
    }

    /**
     * Imports one TXT/EPUB into the library; null when the user skips it. A TXT's questions ([questions])
     * are asked before anything is written, and their answers are kept for the attempts of [importIntoLibrary].
     */
    private suspend fun importTypedDocument(
        document: ImportedDocument,
        syncContentBodies: Boolean,
        questions: LocalTextImportQuestions,
        library: LibraryWrites,
    ): LocalTextImportAnswer<LibraryChange>? {
        // The import holds the lock; a question waits for the user without it, as long as this import has written nothing a stranger could meet.
        val gap = MutexLockGap(importMutex) { library.changes.isEmpty() }
        return questions.run(document.name, gap) { encoding, plan, split ->
            try {
                importIntoLibrary(library) { prepareTypedDocument(document, syncContentBodies, encoding, plan, split) }
            } catch (conversion: LocalEpubRichConversionRequired) {
                // The rich text of an EPUB the library holds as an EPUB: that title is converted, not a second one made.
                convertHeldEpub(conversion, library)
            } catch (upgrade: LocalEpubUpgradeRequired) {
                // The plain text an earlier version made of this very file: the user chose to upgrade it, not to make another.
                upgradeHeldText(upgrade, library)
            }
        }
    }

    private suspend fun prepareTypedDocument(
        document: ImportedDocument,
        syncContentBodies: Boolean,
        textEncoding: LocalTextEncodingRequest,
        splitPlan: TextSplitPlan?,
        splitRequest: LocalTextSplitRequest,
    ): PreparedTypedImport =
        try {
            preparedOffCaller(defaultDispatcher) {
                val importContext = currentCoroutineContext()
                requireNotNull(typedContent).prepare(
                    document = document,
                    syncContentBodies = syncContentBodies,
                    cancellationCheckpoint = checkpointOf(importContext),
                    textEncoding = textEncoding,
                    isInLibrary = { chapterUrl -> typedLibraryManga(chapterUrl)?.favorite == true },
                    splitPlan = splitPlan,
                    splitByDefault = true,
                    splitRequest = splitRequest,
                )
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: LocalContentImportException) {
            throw error
        } catch (error: LocalTextEncodingChoiceRequired) {
            throw error
        } catch (error: LocalTextSplitChoiceRequired) {
            throw error
        } catch (error: LocalTextSplitAnswerStale) {
            throw error
        } catch (error: LocalEpubRichConversionRequired) {
            throw error
        } catch (error: LocalEpubUpgradeRequired) {
            throw error
        } catch (error: TextSplitTooLargeException) {
            throw error
        } catch (error: Throwable) {
            throw importFailure("Unable to import typed document “${document.name}”", error)
        }

    /** Converts the EPUB title the import's rich text belongs to, under the import's [library]; the import holds the lock. */
    private suspend fun convertHeldEpub(conversion: LocalEpubRichConversionRequired, library: LibraryWrites): LibraryChange =
        requireNotNull(textLibrary).convertEpubToRichLocked(conversion.epubChapterUrl, conversion.plan, library, conversion.source)?.change
            ?: throw LocalContentImportException("The EPUB in the library can not be read as a text.")

    /** Upgrades the plain text of the file the import read, under the import's [library]; the import holds the lock. */
    private suspend fun upgradeHeldText(upgrade: LocalEpubUpgradeRequired, library: LibraryWrites): LibraryChange =
        requireNotNull(textLibrary).upgradeHeldLocked(upgrade.textChapterUrl, upgrade.source, library)?.change
            ?: throw LocalContentImportException("The text of this EPUB in the library can not be upgraded.")

    private suspend fun prepareImageWork(
        typed: LocalTypedContentController,
        work: LocalWork,
        syncContentBodies: Boolean,
    ): PreparedTypedImport =
        try {
            preparedOffCaller(defaultDispatcher) {
                val importContext = currentCoroutineContext()
                typed.prepareImageSequence(
                    title = work.title,
                    pages = work.archive?.sources { importContext.ensureActive() }
                        ?: work.pages.mapIndexed { index, page -> page.toTypedSource(index) { importContext.ensureActive() } },
                    packageKind = work.packageKind,
                    syncContentBodies = syncContentBodies,
                    cancellationCheckpoint = { importContext.ensureActive() },
                    legacyPages = work.archive?.legacyPages(),
                    rawNames = work.archive?.rawNames(), alternativeNamings = { work.archive?.alternativeNamings().orEmpty() },
                )
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: LocalContentImportException) {
            throw error
        } catch (error: Throwable) {
            throw importFailure("Unable to import image publication “${work.title}”", error)
        }

    /**
     * Repairs the only non-atomic compatibility seam in a typed local import. The authoritative
     * Publication/blob transaction commits first; a process death before Manga/Chapter persistence
     * is repaired here using the typed URL as the deterministic repository identity: one title per
     * publication (its publication-scoped URL) and one chapter per unit, however many a split text has.
     * Existing rows are never overwritten, so favorite/progress/category changes remain intact.
     *
     * A title written before docs/architecture/0009 stage S2 has the old `publication/acquisition` URL:
     * it is given the publication URL here, keeping its id (so its chapters, history, categories and
     * favorite stay), which is also what makes it a work the sync and the library recognise.
     */
    public suspend fun repairTypedContentLegacyProjection(): LocalTypedProjectionRepairResult =
        importMutex.withLock {
            typedContent
                ?.let { controller -> LocalTypedProjectionRepair(repository, controller, projection).repair() }
                ?: LocalTypedProjectionRepairResult(0, 0)
        }

    /**
     * One pass of the background conversion of the TXT titles an earlier version imported as one
     * unit (docs/architecture/0009 section 3.6): each is cut by the chapters the detector finds
     * and replaced, its reading state carried over. Sequential; each title waits for the import lock
     * on its own, so an import (or a restore) is never held up for longer than one title takes.
     * Titles open in the reader ([setOpenTitles]) wait for the next pass. The titles it converted
     * are reported through [convertedTitles].
     */
    public suspend fun migrateLocalTextBooks(): LocalTextMigrationResult {
        val result = textLibrary?.migrate() ?: LocalTextMigrationResult()
        if (result.converted > 0) mutableConvertedTitles.update { it + result.converted }
        return result
    }

    override suspend fun canResplitLocalText(mangaId: Long): Boolean = textLibrary?.canResplit(mangaId) == true

    override suspend fun localTextSplitQuestion(mangaId: Long): LocalTextSplitQuestion? = textLibrary?.splitQuestion(mangaId)

    override suspend fun resplitLocalText(
        mangaId: Long,
        choice: LocalTextSplitChoice,
        writeLibrary: suspend (suspend () -> Unit) -> Unit,
    ): LocalResplitResult? = textLibrary?.resplit(mangaId, choice, writeLibrary)

    override suspend fun resplitLocalEpub(
        mangaId: Long,
        writeLibrary: suspend (suspend () -> Unit) -> Unit,
    ): LocalResplitResult? = textLibrary?.resplitEpub(mangaId, writeLibrary)

    override suspend fun canConvertLocalEpubToText(mangaId: Long): Boolean = textLibrary?.canConvertEpubToText(mangaId) == true

    override suspend fun localEpubTextSplitQuestion(mangaId: Long): LocalTextSplitQuestion? =
        textLibrary?.epubTextSplitQuestion(mangaId)

    override suspend fun convertLocalEpubToText(
        mangaId: Long,
        choice: LocalTextSplitChoice,
        writeLibrary: suspend (suspend () -> Unit) -> Unit,
    ): LocalResplitResult? = textLibrary?.convertEpubToText(mangaId, choice, writeLibrary)

    override suspend fun localBookTextAction(mangaId: Long): LocalBookTextAction? = textLibrary?.bookTextAction(mangaId)

    override suspend fun localRichTextBlocker(mangaId: Long): LocalEpubLayoutReason? = textLibrary?.richTextBlocker(mangaId)

    override suspend fun localBookNeedsReimport(mangaId: Long): Boolean {
        val key = repository.currentSnapshot.chapters.firstNotNullOfOrNull { chapter ->
            if (chapter.mangaId == mangaId) TypedLocalChapterReference.parse(chapter.url)?.publicationKey else null
        }
        return typedContent?.let { controller -> key != null && withContext(defaultDispatcher) { controller.isMissingBody(key) } } == true
    }

    override suspend fun discardSplitQuestion(mangaId: Long) {
        textLibrary?.discardQuestion(mangaId)
    }

    override suspend fun interruptedImportBytes(): Long {
        val foundation = foundationRuntime ?: return 0L
        return withContext(defaultDispatcher) { foundation.interruptedImportBytes(now()) }
    }

    override suspend fun discardInterruptedImports(): Long {
        val foundation = foundationRuntime ?: return 0L
        // An import writes under the lock, so what it has written and not yet attached is never counted as left over.
        return importMutex.withLock { withContext(defaultDispatcher) { foundation.discardInterruptedImports(now()) } }
    }

    override suspend fun upgradeLocalTextToRich(
        mangaId: Long,
        writeLibrary: suspend (suspend () -> Unit) -> Unit,
    ): LocalResplitResult? = textLibrary?.upgradeToRich(mangaId, writeLibrary)

    override suspend fun revertLocalRichToEpub(
        mangaId: Long,
        writeLibrary: suspend (suspend () -> Unit) -> Unit,
    ): LocalResplitResult? = textLibrary?.revertToEpub(mangaId, writeLibrary)

    override suspend fun refreshLibrary(mangaIds: Set<Long>) {
        val remoteIds = mangaIds.filterTo(linkedSetOf()) { repository.manga(it)?.source != LOCAL_SOURCE_ID }
        if (remoteIds.isNotEmpty()) remote.refreshLibrary(remoteIds)
    }

    override suspend fun refreshManga(mangaId: Long) {
        if (!isLocalManga(mangaId)) remote.refreshManga(mangaId)
    }

    override suspend fun resolveMangaOriginalUrl(mangaId: Long): String? =
        if (isLocalManga(mangaId)) null else remote.resolveMangaOriginalUrl(mangaId)

    override suspend fun resolveChapterOriginalUrl(mangaId: Long, chapterId: Long): String? =
        if (isLocalManga(mangaId)) null else remote.resolveChapterOriginalUrl(mangaId, chapterId)

    override suspend fun loadReaderChapter(mangaId: Long, chapterId: Long): ReaderChapter {
        if (!isLocalManga(mangaId)) return remote.loadReaderChapter(mangaId, chapterId)
        val manga = repository.manga(mangaId)
            ?: throw LocalContentUnavailableException("The local manga record no longer exists.")
        val chapter = repository.chapter(chapterId)
            ?.takeIf { it.mangaId == mangaId }
            ?: throw LocalContentUnavailableException("The selected local chapter no longer exists.")
        typedContent?.let { controller ->
            // Extension chapters kept in the library open here too; without their source's scope
            // every inline illustration failed to load.
            // Best effort: a failed lookup only leaves inline images unloaded, never the chapter.
            val scope = try {
                controller.extensionSourceKey(chapter.url)?.let { remoteAssetScopeFor(it) }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (logged: Throwable) {
                Log.warn("Reader", logged) { "Extension scope lookup failed; inline images stay unloaded" }
                null
            }
            controller.load(chapter.url, scope)?.let { session -> return ReaderChapter(typedSession = session) }
        }
        val directory = localDirectory(mangaId, chapter.id)
        val manifest = LocalContentManifests.readValid(fileSystem, directory)
        if (manifest == null) {
            throw LocalContentUnavailableException(
                "Local pages for “${manga.title}” are missing or incomplete. " +
                    "Re-import the original images or CBZ/ZIP file.",
            )
        }
        return ReaderChapter(
            pages = manifest.pages.mapIndexed { index, fileName ->
                ReaderPage(index = index, imageUrl = fileSystem.uri("$directory/$fileName"), local = true)
            },
        )
    }

    override suspend fun enqueueDownload(mangaId: Long, chapterId: Long) {
        if (!isLocalManga(mangaId)) remote.enqueueDownload(mangaId, chapterId)
    }

    override suspend fun retryDownload(itemId: String): Unit = remote.retryDownload(itemId)

    override suspend fun removeDownload(itemId: String): Unit = remote.removeDownload(itemId)

    override suspend fun removeUnfinishedDownload(itemId: String): Unit = remote.removeUnfinishedDownload(itemId)

    override suspend fun reorderDownloads(orderedIds: List<String>): Unit = remote.reorderDownloads(orderedIds)

    override suspend fun clearCompletedDownloads(): Unit = remote.clearCompletedDownloads()

    override suspend fun pauseDownloads(paused: Boolean): Unit = remote.pauseDownloads(paused)
    override val downloadsPaused: StateFlow<Boolean> get() = remote.downloadsPaused

    /**
     * Commits the content of [prepared] and writes its rows, together under the repository lock.
     * Null, with nothing written, when a restore changed the content store since it was prepared.
     */
    private suspend fun persistTyped(prepared: PreparedTypedImport): LibraryChange? {
        // The chapters are written; what is left is the short commit of the content and the rows.
        LocalWorkProgressSession(currentCoroutineContext().localWorkReporter()).phase(LocalWorkPhase.FINISHING)
        val content = prepared.content
        val timestamp = content.acquiredAtEpochMillis ?: now()
        val mangaUrl = typedMangaUrl(content.chapterUrl)
        val existing = repository.typedMangaOf(content.chapterUrl)
        // The links of a title already in the library, which a reading it replaces can add to
        // (removeFromLibrary): undoing the import gives it back exactly these.
        val categoryIds = existing?.takeIf(Manga::favorite)?.let { repository.categoryIdsOfManga(it.id) }.orEmpty()
        // A title still under the old URL form is written over by id, so it keeps its id and chapters.
        val keptId = existing?.takeIf { it.url != mangaUrl }?.id ?: 0L
        val written = try {
            repository.upsertMangaWithChaptersAfter(
                manga = projection.manga(content, mangaUrl, timestamp).copy(id = keptId),
                chapters = { mangaId -> projection.chapters(content, mangaId, timestamp) },
                commitContent = prepared::commit,
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            throw importFailure("Unable to import “${content.title}”", error)
        }
        return written?.let {
            LibraryChange(
                before = written.before,
                after = written.manga,
                replacementCount = written.replacementCount,
                result = LocalImportResult(
                    mangaId = written.manga.id,
                    chapterId = written.chapters.first().id,
                    title = content.title,
                    pageCount = content.chapters.sumOf(LocalTypedChapter::itemCount),
                    layoutDegradedChapters = content.layoutDegradedChapters,
                    layoutlessChapters = content.layoutlessChapters,
                    bookLayoutDegraded = content.bookLayoutDegraded,
                ),
                content = content,
                links = LibraryChangeLinks(categoryIds),
            )
        }
    }

    private fun isLocalManga(mangaId: Long): Boolean = repository.manga(mangaId)?.source == LOCAL_SOURCE_ID

    private fun localDirectory(mangaId: Long, chapterId: Long): String = localChapterDirectory(mangaId, chapterId)
}

/** Where an import writes its library rows, and the rows it wrote so far. */
internal class LibraryWrites(
    val run: suspend (suspend () -> Unit) -> Unit,
    val changes: MutableList<LibraryChange>,
    /**
     * The annotations the conversions of this import moved to the titles they made: a conversion that finished keeps them there, and the import
     * that is taken back after it gives them back to the titles that stay ([restoreAnnotations]).
     */
    val movedAnnotations: MutableList<MovedAnnotations> = mutableListOf(),
) {
    /** Puts every annotation a finished conversion of this import moved back, the last move first. */
    fun restoreAnnotations() {
        movedAnnotations.asReversed().forEach(MovedAnnotations::restore)
        movedAnnotations.clear()
    }
}

internal data class LocalWork(
    val title: String,
    val packageKind: LocalPackageKind,
    /** The pages read whole (loose pictures, or an archive's when the platform keeps pages in files); empty for a comic that is [archive]. */
    val pages: List<LocalPagePayload>,
    /** The pages of a comic archive, expanded from it one at a time as they are published. */
    val archive: ArchivePages? = null,
)

/** The work with its pages read whole: what the library of a platform without the content store, which keeps its pages in files, takes. */
private fun LocalWork.read(checkpoint: () -> Unit): LocalWork = archive?.let { copy(pages = it.payloads(checkpoint), archive = null) } ?: this

internal data class LocalPagePayload(val sourceName: String, val extension: String, val bytes: ByteArray)

internal fun localImageMediaType(extension: String): String = when (extension.lowercase()) {
    "jpg", "jpeg" -> "image/jpeg"
    "png" -> "image/png"
    "webp" -> "image/webp"
    "gif" -> "image/gif"
    "avif" -> "image/avif"
    "heic" -> "image/heic"
    "bmp" -> "image/bmp"
    else -> throw LocalContentImportException("Unsupported local image type: $extension")
}

public val LOCAL_CONTENT_EXTENSIONS: Set<String> =
    LOCAL_IMAGE_EXTENSIONS + LOCAL_ARCHIVE_EXTENSIONS + LOCAL_TYPED_CONTENT_EXTENSIONS
public const val LOCAL_PAGE_MAX_BYTES: Long = 64L * 1024L * 1024L
public const val LOCAL_IMPORT_MAX_BYTES: Long = 512L * 1024L * 1024L

/**
 * The largest EPUB the picker takes (docs/architecture/0011 stage S6): 256 GiB, the archive limit of the importer. The archive is
 * read in parts and every entry streamed, so what is held does not grow with it; the free disk (about three times the archive: the
 * archive kept, every entry expanded) is checked before anything is written.
 */
public const val LOCAL_EPUB_MAX_BYTES: Long = DEFAULT_MAXIMUM_EPUB_ARCHIVE_BYTES

/**
 * The largest TXT the picker takes (docs/architecture/0011): 8 GiB. No text of more bytes can have the
 * 2^31 - 1 characters a text is limited to, in any encoding (the shortest character is a quarter of
 * that: a GB18030 four-byte one), so the limit is where nothing could import any more.
 */
public const val LOCAL_TEXT_MAX_BYTES: Long = 8L * 1024L * 1024L * 1024L
internal const val LOCAL_IMAGE_READ_CHUNK_BYTES: Int = 64 * 1024
public val LOCAL_IMPORTED_DOCUMENT_LIMITS: ImportedDocumentLimits = ImportedDocumentLimits(
    maxBytesPerFile = LOCAL_IMPORT_MAX_BYTES,
    maxTotalBytes = LOCAL_IMPORT_MAX_BYTES,
    maxBytesByExtension = LOCAL_IMAGE_EXTENSIONS.associateWith { LOCAL_PAGE_MAX_BYTES } + mapOf(
        LOCAL_TEXT_EXTENSION to LOCAL_TEXT_MAX_BYTES,
        LOCAL_EPUB_EXTENSION to LOCAL_EPUB_MAX_BYTES,
        // A ZIP may hold books (docs/architecture/0011 section 8): it is read through its central directory, never as a whole.
        LOCAL_ZIP_EXTENSION to LOCAL_EPUB_MAX_BYTES,
        // A CBZ is read like a ZIP of pictures, through its central directory and one page at a time (ArchivePages); its limit is what it always was.
        "cbz" to LOCAL_IMPORT_MAX_BYTES,
    ),
    // A TXT is read in chunks, as an EPUB is: its picked source is hashed and decoded from the file
    // (docs/architecture/0011 S1, S2). Up to 64 MiB it imports the way it always did; a larger one is
    // decoded through a window into a scratch file (S2) and refused until it can be split (S3, S4).
    randomAccessExtensions = setOf(LOCAL_EPUB_EXTENSION, LOCAL_TEXT_EXTENSION, LOCAL_ZIP_EXTENSION, "cbz"),
)

/**
 * Runs [prepare] on [dispatcher] and hands the prepared import to the caller. A cancellation that
 * comes after [prepare] returned, but before the caller got the result, would drop the import
 * with its bodies staged (an EPUB's blobs have fixed ids, and their receipts would refuse the next
 * import of the file): it is abandoned here instead, and the cancellation goes on.
 */
internal suspend fun preparedOffCaller(
    dispatcher: CoroutineDispatcher,
    prepare: suspend () -> PreparedTypedImport,
): PreparedTypedImport {
    val handoff = PreparedHandoff()
    var delivered = false
    try {
        return withContext(dispatcher) { prepare().also { handoff.prepared = it } }.also { delivered = true }
    } finally {
        if (!delivered) handoff.prepared?.abandon()
    }
}

/** The import [preparedOffCaller] prepared, until the caller has it. */
private class PreparedHandoff {
    @kotlin.concurrent.Volatile
    var prepared: PreparedTypedImport? = null
}
