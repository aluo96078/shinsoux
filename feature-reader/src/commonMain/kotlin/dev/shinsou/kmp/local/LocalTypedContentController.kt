package dev.shinsou.kmp.local

import dev.shinsou.kmp.content.acquisition.ContentAcquisitionResult
import dev.shinsou.kmp.content.acquisition.DEFAULT_LOCAL_ACQUISITION_NAMESPACE
import dev.shinsou.kmp.content.acquisition.SyncedLocalSource
import dev.shinsou.kmp.content.acquisition.EpubAcquisitionRequest
import dev.shinsou.kmp.content.acquisition.EpubSplitBudget
import dev.shinsou.kmp.content.acquisition.EpubAcquisitionService
import dev.shinsou.kmp.content.acquisition.EpubArchiveExtractor
import dev.shinsou.kmp.content.acquisition.EpubArchiveSource
import dev.shinsou.kmp.content.acquisition.ByteArrayEpubArchiveSource
import dev.shinsou.kmp.content.acquisition.EpubPackageMetadata
import dev.shinsou.kmp.content.acquisition.PreparedEpubAcquisition
import dev.shinsou.kmp.content.acquisition.LargeRichBook
import dev.shinsou.kmp.content.acquisition.RichBook
import dev.shinsou.kmp.content.acquisition.RichPackagePictures
import dev.shinsou.kmp.content.acquisition.enforcingLargeTextRules
import dev.shinsou.kmp.content.acquisition.PreparedEpubSplit
import dev.shinsou.kmp.content.acquisition.EpubSplitPlan
import dev.shinsou.kmp.content.acquisition.EpubReadingAnalysis
import dev.shinsou.kmp.content.acquisition.epubRichBaseImportId
import dev.shinsou.kmp.content.acquisition.ImageSequenceAcquisitionRequest
import dev.shinsou.kmp.content.acquisition.ImageSequenceAcquisitionService
import dev.shinsou.kmp.content.acquisition.LocalImagePageSource
import dev.shinsou.kmp.content.acquisition.LocalAcquisitionIdentityDeriver
import dev.shinsou.kmp.content.acquisition.LocalAcquisitionTarget
import dev.shinsou.kmp.content.acquisition.EpubAcquisitionPolicy
import dev.shinsou.kmp.content.acquisition.LEGACY_EPUB_BODY_BYTES
import dev.shinsou.kmp.content.acquisition.LocalContentFormat
import dev.shinsou.kmp.content.acquisition.LEGACY_TEXT_LIMIT_BYTES
import dev.shinsou.kmp.content.acquisition.LargeTextAcquisitionMetadata
import dev.shinsou.kmp.content.acquisition.TextAcquisitionMetadata
import dev.shinsou.kmp.content.acquisition.TextAcquisitionPolicy
import dev.shinsou.kmp.content.acquisition.TextAcquisitionRequest
import dev.shinsou.kmp.content.acquisition.TextAcquisitionService
import dev.shinsou.kmp.content.acquisition.DecodedText
import dev.shinsou.kmp.content.acquisition.SourceTextEncoding
import dev.shinsou.kmp.content.acquisition.TextDecodingOutcome
import dev.shinsou.kmp.content.acquisition.TextEncodingHint
import dev.shinsou.kmp.content.acquisition.TextSplitChapterKind
import dev.shinsou.kmp.content.acquisition.TextSplitPlan
import dev.shinsou.kmp.content.acquisition.TextSplitTooLargeException
import dev.shinsou.kmp.content.acquisition.TextOutlineOptions
import dev.shinsou.kmp.content.acquisition.detectTextOutline
import dev.shinsou.kmp.content.acquisition.decodeTextSource
import dev.shinsou.kmp.content.acquisition.decodeTextSourceOfferingEveryReading
import dev.shinsou.kmp.content.transaction.ContentCommitBatch
import dev.shinsou.kmp.content.transaction.LegacyOutboxDraft
import dev.shinsou.kmp.content.transaction.ContentBlobSyncJobMutation
import dev.shinsou.kmp.content.ContentFoundationRuntime
import dev.shinsou.kmp.content.blob.ContentManifestOwner
import dev.shinsou.kmp.content.transaction.ContentPublicationMutation
import dev.shinsou.kmp.domain.content.ContentRepresentation
import dev.shinsou.kmp.domain.content.ContentManifest
import dev.shinsou.kmp.content.transaction.ContentRightsGrantMutation
import dev.shinsou.kmp.content.blob.ManifestAttachment
import dev.shinsou.kmp.rights.ContentAccessRequest
import dev.shinsou.kmp.content.access.ContentOperationGate
import dev.shinsou.kmp.content.access.HostContentOperationGate
import dev.shinsou.kmp.domain.model.AcquisitionOrigin
import dev.shinsou.kmp.domain.model.MigrationNamespaceId
import dev.shinsou.kmp.domain.model.LocalPackageKind
import dev.shinsou.kmp.domain.model.Publication
import dev.shinsou.kmp.domain.model.Acquisition
import dev.shinsou.kmp.domain.model.AcquisitionAvailability
import dev.shinsou.kmp.domain.model.PublicationKey
import dev.shinsou.kmp.domain.model.PublicationUnit
import dev.shinsou.kmp.domain.model.Rfc9562UuidV5
import dev.shinsou.kmp.domain.model.TYPED_LOCAL_URL_PREFIX
import dev.shinsou.kmp.domain.model.UnitKey
import dev.shinsou.kmp.domain.model.encodeTypedLocalChapterUrl
import dev.shinsou.kmp.logging.Log
import dev.shinsou.kmp.crypto.Sha256
import dev.shinsou.kmp.domain.content.UnifiedReaderContent
import dev.shinsou.kmp.domain.content.UnifiedReaderNavigationFactory
import dev.shinsou.kmp.rights.ContentOperation
import dev.shinsou.kmp.rights.RightsGrant
import dev.shinsou.kmp.rights.RightsOperationContext
import dev.shinsou.kmp.rights.RightsScope
import dev.shinsou.kmp.contract.ImportedDocument
import dev.shinsou.kmp.contract.LocalTextEncoding
import dev.shinsou.kmp.contract.LocalTextEncodingCandidate
import dev.shinsou.kmp.contract.LocalTextEncodingQuestion
import dev.shinsou.kmp.contract.LocalTextSplitQuestion
import dev.shinsou.kmp.contract.LocalWorkPhase
import dev.shinsou.kmp.contract.LocalWorkUnit
import dev.shinsou.kmp.contract.TypedReaderContentSession
import okio.Buffer
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import okio.HashingSink
import okio.blackholeSink

/**
 * A local title as the library rows describe it: one library chapter per entry of [chapters]
 * (docs/architecture/0009); an unsplit title has the one chapter. [chapterUrl] and [itemCount] are
 * those of the first chapter, which also tells the title's URL ([typedMangaUrl]).
 */
internal data class LocalTypedImport(
    val title: String,
    val chapterUrl: String,
    val itemCount: Int,
    val acquiredAtEpochMillis: Long?,
    /** Library chapters of the same TXT in another encoding, which this import replaces. */
    val supersededChapterUrls: List<String> = emptyList(),
    /** Chapters of a rich EPUB text whose layout lost its styles to the store's limits; 0 for every other title. */
    val layoutDegradedChapters: Int = 0,
    /** Chapters of a rich EPUB text that have no layout at all. */
    val layoutlessChapters: Int = 0,
    /** The extraction of a rich EPUB text had to drop some of its layout (objects, anchors, spans). */
    val bookLayoutDegraded: Boolean = false,
    /** Every chapter, in reading order. */
    val chapters: List<LocalTypedChapter> = listOf(
        LocalTypedChapter(
            chapterUrl = chapterUrl,
            title = title,
            volumeTitle = null,
            ordinal = 0,
            kind = null,
            partNumber = null,
            itemCount = itemCount,
        ),
    ),
)

/**
 * One chapter (unit) of a [LocalTypedImport]. [title] is the unit's title: for a chapter the split
 * plan gave no title (leading text, a part) it is the chapter's 1-based number as a plain string,
 * and [kind] tells the caller to name it itself ([displayName]). [kind], [partNumber] and [volumeTitle] come from the
 * stored split plan, and are null for a title that was not split.
 */
internal data class LocalTypedChapter(
    val chapterUrl: String,
    val title: String,
    val volumeTitle: String?,
    val ordinal: Int,
    val kind: TextSplitChapterKind?,
    val partNumber: Int?,
    val itemCount: Int,
)

/**
 * A typed import whose bodies are staged: [content] is what its library rows describe. Reading,
 * hashing and parsing are done; only the short metadata commit is left, so the caller can run
 * [commit] together with the library write, where a backup restore cannot fall between them.
 */
internal class PreparedTypedImport(
    val content: LocalTypedImport,
    private var commitContent: () -> Boolean,
    private var revokeProvisionalRights: () -> Unit = {},
    private var releaseStagedBlobs: (discard: Boolean) -> Unit = {},
) {
    private var committed = false

    /**
     * The title of an earlier version that the import's title may be a second copy of: an archive whose names an earlier version read as UTF-8 (one with
     * replacement characters), when the title that version made has no evidence of what it was made of (docs/reports/0013 section 9.G). Null for every other import.
     */
    var possibleDuplicateOf: PublicationKey? = null

    /**
     * Commits the publication unless it is committed already. False, with nothing committed, when
     * the content store no longer matches what [content] was prepared against (a restore ran in
     * between): the import is prepared again.
     */
    fun commit(): Boolean = commitContent().also { committed = it }

    /**
     * Ends the import: gives up the receipts of the bodies it staged and did not commit (a staged
     * EPUB publishes blobs of fixed ids, which an unconsumed receipt would keep the next import of
     * the same file from publishing until the app restarts), and withdraws its provisional rights
     * when it ends without its commit. With [failed] the bodies are removed too (see below).
     *
     * An ended import lets go of what its closures hold (the acquisition they were made of carries the whole text of the book: tens of megabytes
     * for a large one). Something still refers to a finished import for a while (the frame of a coroutine that passed it on, a stack slot a
     * running method has not overwritten), and a batch of books must not have the text of every one it has done kept by that.
     */
    fun abandon(failed: Boolean = false) {
        // Once: a receipt another operation holds too must not be given up for it.
        if (abandoned) return
        abandoned = true
        try {
            // An import that failed (it ran out of memory, its commit was refused) has no use for the bodies it staged: they go now and not
            // after the age-gated orphan recovery. One that was cancelled keeps them, so that the same import goes on from there.
            releaseStagedBlobs(failed && !committed)
            if (!committed) revokeProvisionalRights()
        } finally {
            commitContent = ENDED_COMMIT
            revokeProvisionalRights = {}
            releaseStagedBlobs = {}
        }
    }

    private var abandoned = false

    private companion object {
        /** What the commit of an import that has ended does: nothing is committed (the import is prepared again, as for any store that changed). */
        val ENDED_COMMIT: () -> Boolean = { false }
    }
}

/** What a commit's draft is told besides its bodies: the readings it replaces, and whether the extraction of a rich text dropped layout of the whole book. */
internal class CommitNotes(val superseded: List<String> = emptyList(), val bookLayoutDegraded: Boolean = false)

/** An EPUB that is to be cut into chapters has fewer than two (its navigation gives one, or none). */
internal class LocalEpubNotSplittable : Exception("The EPUB has no chapter split")

/**
 * The user must choose the encoding of a TXT ([question]). The question quotes the file name and
 * text, so it is shown to the user only; this exception's message names neither.
 */
internal class LocalTextEncodingChoiceRequired(val question: LocalTextEncodingQuestion) :
    Exception("The text encoding of a local document needs the user's choice")

/**
 * The user must confirm how a TXT is split ([question]). The question quotes the file name and
 * text, so it is shown to the user only; this exception's message names neither.
 */
internal class LocalTextSplitChoiceRequired(
    val question: LocalTextSplitQuestion,
    /** What the library held of the file when the question was made ([heldTextState], [heldEpubState]): the answer is only good while that holds ([LocalTextSplitAnswerStale]). */
    val heldState: String? = null,
) : Exception("The chapter split of a local document needs the user's choice") {
    /** This question, made against [state] of the library. */
    fun against(state: String): LocalTextSplitChoiceRequired = if (heldState == state) this else LocalTextSplitChoiceRequired(question, state)
}

/**
 * The user's answer to a split question (a plan, the EPUB's layout, an upgrade) was given while the library held something else of the file than it
 * does now ([LocalTextSplitRequest.answeredAgainst]): another import, a background conversion, a restore or a sync changed its titles while the
 * import waited, without the lock. The answer is dropped and the import goes on from what the library holds now: a batch reuses the title it
 * finds without asking, an interactive import is asked again about it (docs/reports/0013 section 9.L).
 */
internal class LocalTextSplitAnswerStale : Exception("The library changed the titles of the file while its split was being asked about")

/**
 * The rich text of an EPUB is to be imported (docs/architecture/0010 section 3.11), and the library holds that very file as an
 * EPUB title ([epubChapterUrl], its first chapter): it is not imported beside it but converted ([LocalEpubRichConverter]),
 * keeping its reading state. [plan] is the cut of the text the import decided on (null: one chapter), [source] the book
 * as the import read it.
 */
internal class LocalEpubRichConversionRequired(
    val epubChapterUrl: String,
    val plan: TextSplitPlan?,
    val source: RichEpubSource,
) : Exception("The EPUB is in the library; its rich text is made by converting it")

/**
 * The user chose to upgrade the plain text an earlier version made of this EPUB ([textChapterUrl], its first chapter, which
 * the library holds) to rich text (docs/architecture/0010 section 3.10): [LocalEpubRichUpgrader] does it with [source],
 * the book as the import read it.
 */
internal class LocalEpubUpgradeRequired(val textChapterUrl: String, val source: RichEpubSource) :
    Exception("The plain text of this EPUB is in the library; it is upgraded to rich text")

/**
 * How a TXT is to be asked about, besides its encoding, when [LocalTypedContentController.prepare]
 * would split it by default: [ask] throws [LocalTextSplitChoiceRequired] with the detected chapters
 * instead of importing them; [previousPlanTooLarge] says the user's last plan did not fit the store.
 * [textCache] keeps the decoded text from the question to its answer. For an EPUB, [ask] (or a plan)
 * means the user may read it as rich text unless it needs its own layout; [keepEpubLayout] is the answer that
 * it stays an EPUB, and [epubCache] keeps what was learned of the file from the question to its answer.
 */
@Suppress("LongParameterList") // What a question or an import has to say about the split: each is one thing, with a default.
internal class LocalTextSplitRequest(
    val ask: Boolean = false,
    val previousPlanTooLarge: Boolean = false,
    val textCache: LocalResolvedTextCache? = null,
    val keepEpubLayout: Boolean = false,
    val epubCache: LocalEpubReadingCache? = null,
    /** The user answered that the plain text the library holds of this EPUB is upgraded to rich text. */
    val upgrade: Boolean = false,
    /**
     * A batch import (docs/architecture/0011 section 8) has no wish of its own for a file the library holds already: when it holds the EPUB (as the
     * rich text or the plain text it was imported as), that title is the answer, whatever way the book is imported by default, and nobody is asked
     * about it even when [ask] is set; a TXT the library holds is imported by the plan stored for it ([heldTextChoice]), likewise unasked.
     */
    val reuseHeld: Boolean = false,
    /**
     * Nobody is asked, but an EPUB is still read as rich text with its default plan (it is staged as an EPUB only when it has to keep its layout): the
     * books of a batch after the user answered "the rest automatically" (docs/architecture/0011 section 8.11).
     */
    val preferRich: Boolean = false,
    /**
     * What the library held of the file when the user's answer (a plan, the layout, an upgrade) was asked for ([LocalTextSplitChoiceRequired.heldState]); null for
     * an import with no answer. The import checks it again once it holds the lock: an answer given against another state is [LocalTextSplitAnswerStale].
     */
    val answeredAgainst: String? = null,
)

/**
 * How a TXT's encoding is decided: [chosen] is the user's answer; without one, [askAlways] asks
 * for every file with more than one reading instead of only for an unclear one.
 */
internal class LocalTextEncodingRequest(val chosen: LocalTextEncoding? = null, val askAlways: Boolean = false)

/**
 * Production bridge from local TXT/EPUB documents to the shared publication/blob transaction.
 * The legacy source-0 Manga/Chapter row stores only a portable typed URL; authoritative bodies,
 * rights and manifests remain in ContentFoundationRuntime and survive process restart.
 */
@Suppress("LongParameterList") // What a test can replace (clock, planner, limits); production gives the first three.
internal class LocalTypedContentController(
    internal val foundation: ContentFoundationRuntime,
    internal val epubArchiveExtractor: EpubArchiveExtractor?,
    internal val nowEpochMillis: () -> Long,
    identityDeriver: LocalAcquisitionIdentityDeriver = LocalAcquisitionIdentityDeriver(),
    /** The plan a text is cut by when the caller asks for the default split; a test replaces it. */
    internal val defaultSplitPlanner: (text: String, title: String, cancellationCheckpoint: () -> Unit) -> TextSplitPlan = ::detectedSplitPlan,
    /** What the in-memory import still takes, in bytes of file and of canonical text (docs/architecture/0011 §3.1); a test lowers it. */
    internal val legacyTextLimitBytes: Long = LEGACY_TEXT_LIMIT_BYTES,
    /** What an EPUB may be to be read as text ([dev.shinsou.kmp.content.acquisition.EpubAcquisitionPolicy.legacyBodyBytes]); a test lowers it. */
    internal val legacyEpubBytes: Long = LEGACY_EPUB_BODY_BYTES,
    /** What the readers of stored bodies hold in memory at most; a test lowers it. */
    internal val readBounds: LocalReadBounds = LocalReadBounds(),
    /** What the rows of a split EPUB's chapters may hold before its metadata is kept in blobs (docs/architecture/0011 section 6.2); a test lowers it. */
    internal val epubSplitBudget: EpubSplitBudget = EpubSplitBudget(),
    /** What the account's other devices say about the local texts they hold ([SyncedLocalSource]); none without sync. */
    internal val syncedSources: () -> List<SyncedLocalSource> = { emptyList() },
) {
    internal val operationGate: ContentOperationGate = HostContentOperationGate(
        authority = foundation.rightsAuthority,
        nowEpochMillis = nowEpochMillis,
    )

    internal val textResolver = LocalTextResolver(foundation, ::publicationKeyFor)
    internal val probes = LocalEpubReadingProbes(foundation, epubArchiveExtractor, nowEpochMillis, ::publicationKeyFor, legacyEpubBytes, epubSplitBudget)
    internal val siblings = LocalEpubSiblings(foundation, ::publicationKeyFor)
    private val bodies = LocalPublicationBodies(foundation)
    private val loader = LocalTypedContentLoader(foundation, operationGate, readBounds)

    /** The stored local texts, read back whole ([LocalStoredTexts]). */
    val storedTexts = LocalStoredTexts(foundation, operationGate, readBounds)

    /**
     * Whether the local TXT [key] is a rich text of an EPUB (docs/architecture/0010): one of its chapters has a layout, or it is
     * the title the rich import id ([epubRichBaseImportId], with the plan's suffix) of a stored EPUB gives. Such a title is never
     * cut again from its text, or its layouts would be lost.
     */
    fun isRichText(key: PublicationKey): Boolean =
        storedTexts.hasRichUnit(key) ||
            (storedTexts.outlineOf(key) != null && siblings.epubOfRichText(key, storedTexts.splitPlanJsonOf(key)) != null)

    /**
     * Whether the committed local publication [key] is in the store without the body of one of its units: a backup that did not hold the
     * body (it did not fit, docs/architecture/0011 section 3.9) was restored. Importing the file again gives the body back ([commitStaged]).
     */
    fun isMissingBody(key: PublicationKey): Boolean {
        val acquisition = foundation.publications.find(key)?.acquisitions?.singleOrNull()
        return acquisition != null && (
            acquisition.availability != dev.shinsou.kmp.domain.model.AcquisitionAvailability.AVAILABLE ||
                acquisition.units.any { unit -> !bodies.isReadable(acquisition, unit) }
            )
    }

    /** The stored local EPUBs, read back for conversion into chapters ([LocalStoredEpubs]). */
    val storedEpubs = LocalStoredEpubs(foundation, operationGate, readBounds, legacyEpubBytes)
    internal val rights = LocalImportRights(foundation, operationGate, identityDeriver)

    fun supports(fileName: String): Boolean = fileExtension(fileName) in LOCAL_TYPED_CONTENT_EXTENSIONS

    /**
     * Prepares the import of a TXT or EPUB: everything but the final commit
     * ([PreparedTypedImport.commit]). A TXT in a legacy Chinese encoding is identified by its
     * bytes and that encoding, so reading it the other way is another title; [textEncoding] holds
     * the user's choice, and without one an unclear or already imported reading (or, when the user
     * asked to choose, any file with several readings) throws [LocalTextEncodingChoiceRequired].
     * [isInLibrary] tells whether a chapter URL has a library row. With a [splitPlan] of two or more
     * chapters the TXT becomes one title of one unit per chapter, under an import id that includes
     * the plan ([TextSplitPlan.splitImportId]): the same file cut the same way is the same title on
     * every device. Without a plan, or with a plan of one chapter, the title is the single unit it
     * always was.
     *
     * With [splitByDefault] and no [splitPlan], the TXT is cut by the plan its decoded text gives
     * ([TextSplitPlan.fromOutline] of [detectTextOutline]), unless it is already in the content store
     * as the single unit an earlier version imported (that title is kept as it is; migrating it is a
     * later stage) or the plan is too big to store (it is imported as one unit, and the reason logged).
     * With [splitRequest] asking too, a default plan of two or more chapters is not imported but
     * thrown as [LocalTextSplitChoiceRequired] before anything is staged, written or granted; the
     * caller imports again with the user's plan as [splitPlan]. A text that would not be split
     * (one chapter, or already in the store) imports without a question.
     */
    @Suppress("LongParameterList") // Every parameter but the document has a default; a call names the ones it sets.
    fun prepare(
        document: ImportedDocument,
        syncContentBodies: Boolean = false,
        cancellationCheckpoint: () -> Unit = {},
        textEncoding: LocalTextEncodingRequest = LocalTextEncodingRequest(),
        isInLibrary: (chapterUrl: String) -> Boolean = { true },
        splitPlan: TextSplitPlan? = null,
        splitByDefault: Boolean = false,
        splitRequest: LocalTextSplitRequest = LocalTextSplitRequest(),
    ): PreparedTypedImport {
        cancellationCheckpoint()
        val extension = fileExtension(document.name)
        require(extension in LOCAL_TYPED_CONTENT_EXTENSIONS) { "Unsupported typed local document" }
        require(splitPlan == null || extension == LOCAL_TEXT_EXTENSION || splitByDefault) {
            "Only a TXT, or an EPUB read as a text, can be split into chapters"
        }
        require(document.byteSize > 0) { "Local document is empty: ${document.name}" }
        val format = typedFormatOf(extension)
        val probeSplits = splitByDefault && splitPlan == null
        // The titles another reading of the file is held as are looked for whatever the import goes on with, the user's plan included: the
        // answer to a question replaces the same titles the question was made against (docs/reports/0013 section 9.M).
        val library = LibraryLookup(isInLibrary, probeSplits = splitByDefault)
        // A TXT too large to hold is read in passes and published a chapter at a time (docs/architecture/0011); every other file goes on.
        prepareLargeText(document, textEncoding, library, splitPlan, splitRequest, syncContentBodies, cancellationCheckpoint)
            ?.let { return it }
        // The book as text the question was asked with is not needed by an import that keeps the layout, and it is the most it holds: it
        // goes before the file is read through again (docs/architecture/0011 section 6.2).
        if (splitRequest.keepEpubLayout) splitRequest.epubCache?.releaseReading()
        // The file is read through once for its digest.
        cancellationCheckpoint.progressSession().phase(LocalWorkPhase.READING_FILE, LocalWorkUnit.BYTES, document.byteSize)
        val read = readDocument(document, format, textEncoding, library, splitPlan, splitByDefault, splitRequest, cancellationCheckpoint)
        val inlineTextBytes = read.textBytes
        val digest = read.digest
        val unicodeImportId = read.unicodeImportId
        val resolvedText = read.resolvedText
        val fileImportId = resolvedText?.stableImportId ?: unicodeImportId
        val input = StagingInput(
            document = document,
            format = format,
            digest = digest,
            textBytes = inlineTextBytes,
            resolvedText = resolvedText,
            fileImportId = fileImportId,
            isInLibrary = isInLibrary,
            syncContentBodies = syncContentBodies,
            cancellationCheckpoint = cancellationCheckpoint,
        )
        return when {
            format == LocalContentFormat.EPUB -> prepareEpub(
                EpubStagingInput(
                    source = EpubProbeSource(
                        archive = document.asEpubArchiveSource(cancellationCheckpoint),
                        digest = digest,
                        fileImportId = fileImportId,
                        title = fallbackTitleOf(document.name, format),
                        cancellationCheckpoint = cancellationCheckpoint,
                    ),
                    syncContentBodies = syncContentBodies,
                    document = document,
                    isInLibrary = isInLibrary,
                ),
                splitPlan,
                splitByDefault,
                splitRequest,
            )
            !probeSplits || resolvedText == null -> {
                if (resolvedText != null) requireAnswerStillHolds(input, resolvedText.decoded.text, splitPlan, splitRequest)
                stage(input, splitPlan)
            }
            else -> stageBySplitDefault(input, resolvedText.decoded.text, splitRequest)
        }
    }

    /** What staging a document needs once it is read and its text decoded. */
    @Suppress("LongParameterList") // A holder of what [prepare] read; every field is set once where it is built.
    internal class StagingInput(
        /** The picked file; null for a text read back from the content store ([prepareResplit]). */
        val document: ImportedDocument?,
        val format: LocalContentFormat,
        val digest: String,
        val textBytes: ByteArray?,
        val resolvedText: ResolvedText?,
        /** The import id of the file itself, without any split plan. */
        val fileImportId: String,
        val syncContentBodies: Boolean,
        val cancellationCheckpoint: () -> Unit,
        /** The title of the book, when it is not made from the file name. */
        val titleOverride: String? = null,
        /** Whether a chapter URL has a library row: a title that left the library is not "kept as it is". */
        val isInLibrary: (chapterUrl: String) -> Boolean = { true },
        /** Where the text comes from when it is read back from the store ([TextSplitPlan.fileOrigin] of the title it was cut from); the file of an import says it itself. */
        val fileOrigin: String? = null,
    ) {
        /**
         * The title of the book as it is stored (the file name without its extension, or [titleOverride]): what its chapters are detected under
         * ([dev.shinsou.kmp.content.acquisition.TextOutlineOptions.titleHint]), so the plan of a file is the same however it is imported.
         */
        val title: String get() = titleOverride?.take(MAX_LOCAL_TITLE_CHARS) ?: fallbackTitleOf(requireNotNull(document).name, format)
    }

    /**
     * Stages [input] as the units of [splitPlan] (one unit when it is null) and drafts its commit. [baseImportId] is the id the
     * plan was found under when the library held it ([StoredTextPlan]): the publication is then that one and is not looked for again.
     */
    internal fun stage(input: StagingInput, givenPlan: TextSplitPlan?, baseImportId: String? = null): PreparedTypedImport {
        // A cut says which file it comes from (the file read as the reading it has), so that another reading of that file finds it as the title it replaces.
        val origin = input.fileOrigin ?: input.resolvedText?.takeIf { input.document != null }?.stableImportId
        val splitPlan = origin?.let { givenPlan?.withFileOrigin(it) } ?: givenPlan
        val stableImportId = splitPlan?.let {
            it.splitImportId(
                baseImportId ?: textResolver.baseImportIdFor(
                    input.resolvedText?.takeIf { input.document != null },
                    input.fileImportId,
                    it,
                    input.isInLibrary,
                ),
            )
        } ?: input.fileImportId
        val superseded = input.resolvedText?.supersededChapterUrls.orEmpty()
        val publicationKey = publicationKeyFor(stableImportId)
        committedTitle(publicationKey)?.let { existing ->
            return alreadyCommitted(existing, input.syncContentBodies, superseded)
        }
        val format = input.format
        val cancellationCheckpoint = input.cancellationCheckpoint
        val fallbackTitle = input.title
        val acquiredAt = nowEpochMillis()
        val target = LocalAcquisitionTarget(
            publicationKey = publicationKey,
            publicationTitle = fallbackTitle,
            stableImportId = stableImportId,
            unitTitle = fallbackTitle,
            contentRevision = 0,
            acquiredAtEpochMillis = acquiredAt,
        )
        val grant = rights.stagingGrant(target, format)
        val importAccess = ContentAccessRequest(grant.grantId, rights.stagingScope(target, format))
        val acquired: ContentAcquisitionResult<*> = try {
            val authorizeOfflineStore: (Long) -> Unit = { byteCount ->
                operationGate.requireAllowed(
                    importAccess.copy(context = RightsOperationContext(offlineBytes = byteCount)),
                    ContentOperation.OFFLINE_STORE,
                )
            }
            val result = when (format) {
                LocalContentFormat.PLAIN_TEXT -> acquireText(
                    TextAcquisitionRequest(
                        target = target,
                        sourceBytes = requireNotNull(input.textBytes),
                        decoded = input.resolvedText?.decoded,
                    ),
                    splitPlan,
                    authorizeOfflineStore,
                    cancellationCheckpoint,
                )
                LocalContentFormat.EPUB -> error("EPUBs use stageEpub")
                LocalContentFormat.IMAGE_SEQUENCE -> error("Image sequences use importImageSequence")
            }
            result.also { staged -> releasingOnFailure(staged, cancellationCheckpoint) }
        } catch (failure: Throwable) {
            rights.revokeProvisional(grant)
            throw failure
        }
        return preparedCommit(acquired, grant, fallbackTitle, input.syncContentBodies, CommitNotes(superseded = superseded))
    }

    /** Stages the rich text of the EPUB [source] cut by [plan] ([stageRichBook]). */
    internal fun stageRich(
        source: RichEpubSource,
        plan: TextSplitPlan,
        syncContentBodies: Boolean,
        cancellationCheckpoint: () -> Unit,
    ): PreparedTypedImport = stageRichBook(source, plan, syncContentBodies, cancellationCheckpoint)

    /**
     * [prepare] for a title already in the content store, which the library takes again (a title that left it, as the EPUB of
     * a rich text does): its commit only checks it still is. Null when [key] is not stored with its bodies.
     */
    internal fun prepareStoredTitle(key: PublicationKey): PreparedTypedImport? =
        reusablePublication(key)?.let { alreadyCommitted(it, syncContentBodies = false) }

    /** One unit of the whole text, or a unit per chapter of [splitPlan] when there is one. */
    private fun acquireText(
        request: TextAcquisitionRequest,
        splitPlan: TextSplitPlan?,
        authorizeOfflineStore: (Long) -> Unit,
        cancellationCheckpoint: () -> Unit,
    ): ContentAcquisitionResult<*> = TextAcquisitionService(
        blobStore = foundation.blobStore,
        policy = TextAcquisitionPolicy(maximumSourceBytes = legacyTextLimitBytes),
        authorizeOfflineStore = authorizeOfflineStore,
        cancellationCheckpoint = cancellationCheckpoint,
    ).let { service ->
        if (splitPlan == null) service.acquire(request) else service.acquireSplit(request, splitPlan)
    }

    /**
     * Stages an EPUB (docs/architecture/0009 section 3.7). With [splitByChapters] it is cut into the
     * chapters of its navigation ([EpubAcquisitionService.prepareSplit]), under an import id that includes
     * the plan ([EpubSplitPlan.splitImportId]); a book with fewer than two chapters, or without
     * [splitByChapters], is the single unit it always was. With [keptUnsplit] (which tells whether a chapter
     * URL is in the library), a book that is in the content store already as the unsplit title an earlier version
     * imported, and is still in the library, is kept as it is (one that left it is cut like a new book; converting it is [LocalEpubResplitter]'s job); [LocalEpubNotSplittable] when the caller needs the
     * chapters and the book has none.
     */
    internal fun stageEpub(
        input: EpubStagingInput,
        splitByChapters: Boolean,
        keptUnsplit: ((chapterUrl: String) -> Boolean)?,
        requireSplit: Boolean = false,
    ): PreparedTypedImport {
        val existing = keptUnsplit?.let { isInLibrary ->
            reusablePublication(publicationKeyFor(input.fileImportId))
                ?.takeIf { publication -> publication.localChapterUrl()?.let(isInLibrary) ?: true }
                // The kept version does not hide another of the file that lost its body: that one is given its body first ([heldLayoutChoice]).
                ?.takeUnless { kept -> probes.heldTexts(input.digest, isInLibrary, ::isMissingBody, layoutImportId = input.fileImportId).layouts.any { it.key != kept.key && isMissingBody(it.key) } }
        }
        return if (existing != null) {
            alreadyCommitted(existing, input.syncContentBodies)
        } else {
            stageNewEpub(input, splitByChapters, requireSplit, adoptHeld = keptUnsplit != null)
        }
    }

    /** The EPUB of [input] prepared by [service]: what the import prepared of it already (a large book), else the archive read through once to check and hash its entries. */
    private fun preparedEpub(service: EpubAcquisitionService, input: EpubStagingInput, target: LocalAcquisitionTarget): PreparedEpubAcquisition {
        val prepared = input.prepared?.prepared ?: run {
            input.cancellationCheckpoint.progressSession().phase(LocalWorkPhase.CHECKING_BOOK, LocalWorkUnit.BYTES, input.archive.byteSize)
            service.prepare(EpubAcquisitionRequest(target, input.archive))
        }
        check(prepared.previewRepresentation.packageGraph.archive.plaintextDigest == input.digest) {
            "Local EPUB changed while it was being imported"
        }
        return prepared
    }

    private fun stageNewEpub(input: EpubStagingInput, requestedSplit: Boolean, requireSplit: Boolean, adoptHeld: Boolean): PreparedTypedImport {
        // A large book the import has read already (its entries hashed and checked) is not prepared a second time.
        val service = input.prepared?.service ?: epubService()
        val acquiredAt = nowEpochMillis()
        fun targetOf(stableImportId: String) = LocalAcquisitionTarget(
            publicationKey = publicationKeyFor(stableImportId),
            publicationTitle = input.title,
            stableImportId = stableImportId,
            unitTitle = input.title,
            contentRevision = 0,
            acquiredAtEpochMillis = acquiredAt,
        )
        val prepared = preparedEpub(service, input, targetOf(input.fileImportId))
        input.cancellationCheckpoint()
        val held = if (adoptHeld) heldLayoutChoice(input) else null
        val splitByChapters = held?.split ?: requestedSplit
        input.document?.let { requireOpenable(service, prepared, input, it.name) }
        val split = if (splitByChapters) {
            service.prepareSplit(prepared, targetFor = { plan -> targetOf(plan.splitImportId(input.fileImportId)) }, plan = held?.plan)
        } else {
            null
        }
        if (requireSplit && split == null) throw LocalEpubNotSplittable()
        requireHeldKey(held, (split?.target ?: targetOf(input.fileImportId)).publicationKey, input.title)
        val existing = split?.let { reusablePublication(it.target.publicationKey) }
        return if (existing != null) {
            alreadyCommitted(existing, input.syncContentBodies)
        } else {
            publishEpub(service, prepared, split, split?.target ?: targetOf(input.fileImportId), input)
        }
    }

    /**
     * The held title is given its body, or the book fails: the plan the store budget cut it by may be cut again by [EpubAcquisitionService.prepareSplit], and a
     * title of another key ([madeKey]) is another title beside it.
     */
    private fun requireHeldKey(held: HeldLayoutChoice?, madeKey: PublicationKey, title: String) {
        if (held != null && madeKey != held.key) {
            throw LocalContentImportException(
                "“$title” can not be given the body of its earlier version: the store would cut it another way, which makes another title beside it.",
                reason = LocalImportFailureReason.HELD_PLAN_CHANGED,
            )
        }
    }

    /** Publishes the bodies of a prepared EPUB (cut into chapters when [split] is) under a grant of [target]. */
    private fun publishEpub(
        service: EpubAcquisitionService,
        prepared: PreparedEpubAcquisition,
        split: PreparedEpubSplit?,
        target: LocalAcquisitionTarget,
        input: EpubStagingInput,
    ): PreparedTypedImport {
        // Every entry is written once: the archive is read through again.
        input.cancellationCheckpoint.progressSession().phase(LocalWorkPhase.SAVING_CHAPTERS, LocalWorkUnit.BYTES, input.archive.byteSize)
        val grant = rights.stagingGrant(target, LocalContentFormat.EPUB)
        val importAccess = ContentAccessRequest(grant.grantId, rights.stagingScope(target, LocalContentFormat.EPUB))
        val authorize: (Long) -> Unit = { byteCount ->
            operationGate.requireAllowed(
                importAccess.copy(context = RightsOperationContext(offlineBytes = byteCount)),
                ContentOperation.OFFLINE_STORE,
            )
        }
        val acquired: ContentAcquisitionResult<*> = try {
            val result = if (split != null) service.publishSplit(split, authorize) else service.publish(prepared, authorizeOfflineStore = authorize)
            result.also { staged -> releasingOnFailure(staged, input.cancellationCheckpoint) }
        } catch (failure: Throwable) {
            rights.revokeProvisional(grant)
            throw failure
        }
        return preparedCommit(acquired, grant, input.title, input.syncContentBodies)
    }

    /** Runs [block] on bodies just staged, and gives up their receipts when it throws. */
    internal inline fun releasingOnFailure(staged: ContentAcquisitionResult<*>, block: () -> Unit) {
        try {
            block()
        } catch (failure: Throwable) {
            if (failure is kotlinx.coroutines.CancellationException) {
                foundation.blobStore.releasePendingReceipts(staged.publishedBlobs)
            } else {
                foundation.blobStore.discardPendingReceipts(staged.publishedBlobs)
            }
            throw failure
        }
    }

    internal fun publicationKeyFor(stableImportId: String): PublicationKey = PublicationKey(
        Rfc9562UuidV5.derive(
            LOCAL_PUBLICATION_NAMESPACE,
            "shinsou-local-publication-v1:$stableImportId",
        ),
    )

    /** The import of a publication that is committed already: its commit only checks it still is. */
    internal fun alreadyCommitted(
        existing: Publication,
        syncContentBodies: Boolean,
        superseded: List<String> = emptyList(),
    ): PreparedTypedImport {
        // The manifests whose bodies were found readable here, off the lock the commit holds.
        val verified = existing.acquisitions.singleOrNull()?.units.orEmpty()
            .mapNotNull { unit -> unit.latestManifest?.let { unit.key to it.manifestId } }.toMap()
        return alreadyCommitted(CommittedTitle(existing.toLocalTypedImport(), verified), syncContentBodies, superseded)
    }

    /** [alreadyCommitted] for a title found by [committedTitle]. */
    internal fun alreadyCommitted(
        title: CommittedTitle,
        syncContentBodies: Boolean,
        superseded: List<String>,
    ): PreparedTypedImport {
        val content = title.content.copy(supersededChapterUrls = superseded)
        return PreparedTypedImport(content, commitContent = { keepCommitted(content, syncContentBodies, title.verified) })
    }

    private val committedTitles = LocalCommittedTitles(foundation, bodies)

    /** The committed title of [key] an import can reuse, read a unit at a time ([LocalCommittedTitles.find]). */
    internal fun committedTitle(key: PublicationKey): CommittedTitle? = committedTitles.find(key)

    /**
     * True while the publication of [content] is committed with its body; queues its bodies for sync when asked. Runs
     * under the repository lock ([LocalCommittedTitles.isAttached] checks the store's records of each unit).
     */
    private fun keepCommitted(
        content: LocalTypedImport,
        syncContentBodies: Boolean,
        verified: Map<UnitKey, String> = emptyMap(),
    ): Boolean {
        val attached = committedTitles.isAttached(content, verified)
        if (attached && syncContentBodies) {
            content.references()?.firstOrNull()?.let { foundation.publications.find(it.publicationKey) }?.let(bodies::queueExistingBodySync)
        }
        return attached
    }

    /**
     * The committed publication of [key] an import can reuse instead of staging its file again:
     * null when there is none, and when it is a local title left without the body of any of its
     * units, which the import then gives back ([commitStaged]).
     */
    internal fun reusablePublication(key: PublicationKey): Publication? =
        foundation.publications.find(key)?.takeUnless { publication ->
            val acquisition = publication.acquisitions.singleOrNull()
            acquisition != null && acquisition.units.any { unit -> !bodies.isReadable(acquisition, unit) }
        }

    /**
     * The commit of an import whose bodies are staged. A restore since they were staged can have
     * brought its publication in. With its body, that one is kept, and the import's provisional
     * grant withdrawn. Without it (a metadata-only
     * backup), the staged body is given to it ([restoreBody]). With no publication, the staged
     * one is committed. Under another acquisition or unit than the staged one, nothing is
     * committed and the import is prepared again.
     */
    private fun commitStaged(staged: StagedImport, content: LocalTypedImport, syncContentBodies: Boolean): Boolean {
        val restored = foundation.publications.find(staged.publication.key)
            ?: return commitNew(staged, syncContentBodies)
        val units = content.references()?.let { restored.unitsOf(it) }
        return when {
            units == null -> false
            // Found unreadable before the lock, as these very manifests (an attached body whose bytes
            // went missing, say): they are given their bodies back, attached or not.
            staged.copies?.manifests?.all { copied -> units.any { it.second.latestManifest == copied } } == true ->
                restoreBody(
                    units.filter { (_, unit) -> unit.latestManifest in staged.copies.manifests }
                        .map { (acquisition, unit) -> BodylessUnit(restored, acquisition, unit) },
                    staged,
                    syncContentBodies,
                )
            // The restored title keeps its own grant: the one this import admitted goes unused,
            // and would stay admitted, since the import counts as committed ([LocalImportRights.revokeProvisional]
            // keeps it when it is the durable one).
            units.all { (acquisition, unit) -> bodies.isAttached(restored, acquisition, unit) } ->
                keepCommitted(content, syncContentBodies).also { rights.revokeProvisional(staged.grant) }
            else -> restoreBody(
                units.filterNot { (acquisition, unit) -> bodies.isAttached(restored, acquisition, unit) }
                    .map { (acquisition, unit) -> BodylessUnit(restored, acquisition, unit) },
                staged,
                syncContentBodies,
            )
        }
    }

    /** Gives [bodyless] the staged bodies ([LocalPublicationBodies.restoreAll]); they are committed after. */
    private fun restoreBody(bodyless: List<BodylessUnit>, staged: StagedImport, syncContentBodies: Boolean): Boolean = try {
        rights.requireOfflineStoreUnderRestoredGrant(bodyless, staged.grant)
        val grantUsed = bodies.restoreAll(
            bodyless,
            staged.acquired.manifests,
            staged.grant,
            blobSyncJobs = { publication -> if (syncContentBodies) bodies.bodySyncJobs(publication) else emptyList() },
            prepared = staged.copies,
        )
        // A restore since the import admitted its grant brought the title's own: the import's goes unused.
        if (!grantUsed) rights.revokeProvisional(staged.grant)
        true
    } catch (failure: Throwable) {
        // As commitNew: without its commit the import's provisional authority ends.
        rights.revokeProvisional(staged.grant)
        throw failure
    }

    /** The committed units of [content] that are without their body; empty when there is none. */
    private fun bodylessUnitsOf(content: LocalTypedImport): List<BodylessUnit> {
        val references = content.references().orEmpty()
        val publication = references.firstOrNull()?.let { foundation.publications.find(it.publicationKey) }
            ?: return emptyList()
        return publication.unitsOf(references).orEmpty()
            .filterNot { (acquisition, unit) -> bodies.isReadable(acquisition, unit) }
            .map { (acquisition, unit) -> BodylessUnit(publication, acquisition, unit) }
    }

    /** What an import staged: the acquisition, its provisional grant and the publication to commit. */
    private class StagedImport(
        val acquired: ContentAcquisitionResult<*>,
        val grant: RightsGrant,
        val publication: Publication,
        /** The restored title's blobs published again before the repository lock, when it was without its body. */
        val copies: PreparedBodyCopies? = null,
    )

    /** Drafts the publication of staged bodies; its commit is left to [PreparedTypedImport.commit]. */
    internal fun preparedCommit(
        acquired: ContentAcquisitionResult<*>,
        grant: RightsGrant,
        fallbackTitle: String,
        syncContentBodies: Boolean,
        notes: CommitNotes = CommitNotes(),
    ): PreparedTypedImport = try {
        // A package title that is only a placeholder (a hash, a UUID, "Unknown", the book's own identifier)
        // gives way to the file's name; the identity of the publication never depends on the title.
        val resolvedTitle = when (val metadata = acquired.metadata) {
            is EpubPackageMetadata -> LocalEpubTitles.displayTitle(metadata.title, metadata.uniqueIdentifier, fallbackTitle)
            is TextAcquisitionMetadata -> fallbackTitle
            else -> fallbackTitle
        }.take(MAX_LOCAL_TITLE_CHARS)
        val publication = acquired.publicationDraft.copy(
            title = resolvedTitle,
            acquisitions = listOf(acquired.acquisition.copy(rightsGrantRef = grant.grantId)),
        )
        val text = acquired.metadata as? TextAcquisitionMetadata
        val large = acquired.metadata as? LargeTextAcquisitionMetadata
        val content = publication.toLocalTypedImport().copy(
            supersededChapterUrls = notes.superseded,
            layoutDegradedChapters = text?.layoutDegradedChapters ?: large?.layoutDegradedChapters ?: 0,
            layoutlessChapters = text?.layoutlessChapters ?: large?.layoutlessChapters ?: 0,
            bookLayoutDegraded = notes.bookLayoutDegraded,
        )
        // A title restored without its body gets it back by a copy of the staged bytes: made here,
        // off the repository lock its commit holds. The last step: nothing after it can fail.
        val copies = bodylessUnitsOf(content).takeIf { it.isNotEmpty() }
            ?.let { bodyless -> bodies.prepareCopies(bodyless, acquired.manifests) }
        PreparedTypedImport(
            content = content,
            commitContent = { commitStaged(StagedImport(acquired, grant, publication, copies), content, syncContentBodies) },
            revokeProvisionalRights = { rights.revokeProvisional(grant) },
            // Consumed by a commit that attached them; the others are given up.
            releaseStagedBlobs = { discard ->
                if (discard) {
                    foundation.blobStore.discardPendingReceipts(acquired.publishedBlobs)
                } else {
                    foundation.blobStore.releasePendingReceipts(acquired.publishedBlobs)
                }
                copies?.release()
            },
        )
    } catch (failure: Throwable) {
        // The body has already been staged, so every failure through draft construction and the
        // durable metadata transaction must invalidate the provisional authority.
        if (failure is kotlinx.coroutines.CancellationException) {
            foundation.blobStore.releasePendingReceipts(acquired.publishedBlobs)
        } else {
            foundation.blobStore.discardPendingReceipts(acquired.publishedBlobs)
        }
        rights.revokeProvisional(grant)
        throw failure
    }

    /**
     * Commits a new title. The commit id is new each time, as [LocalPublicationBodies.restore]'s:
     * the store keeps the commits it has seen, a backup restore that drops the title keeps the
     * record of this one, and the same file imported again after it would be refused under its id.
     */
    @OptIn(ExperimentalUuidApi::class)
    private fun commitNew(staged: StagedImport, syncContentBodies: Boolean): Boolean = try {
        val publication = staged.publication
        val acquisition = publication.acquisitions.single()
        // One attachment per unit, committed with the publication and every receipt in one batch.
        val attachments = acquisition.units.zip(staged.acquired.manifests).map { (unit, manifest) ->
            ManifestAttachment(ContentManifestOwner(publication.key, acquisition.id, unit.key), manifest)
        }
        val bodySyncJobs = if (syncContentBodies) bodies.bodySyncJobs(publication) else emptyList()
        foundation.transactions.commit(
            ContentCommitBatch<LegacyOutboxDraft>(
                commitId = "local-import:${staged.acquired.manifests.first().manifestId}:${Uuid.random()}",
                receipts = staged.acquired.publishedBlobs,
                attachments = attachments,
                publications = listOf(ContentPublicationMutation(publication)),
                // A durable grant the import staged under is not written again.
                rightsGrants = listOfNotNull(staged.grant.takeIf { foundation.rightsGrants.find(it.grantId) == null })
                    .map(::ContentRightsGrantMutation),
                blobSyncJobs = bodySyncJobs,
                // The graph of a large text is made for this commit and used by nothing else: it is not copied twice (its manifests are big).
                // A book of thousands of chapters (a split EPUB) is as big, and made the same way: its manifests are the same objects the batch gets.
                snapshotGraph = staged.acquired.metadata !is LargeTextAcquisitionMetadata &&
                    staged.acquired.manifests.size <= MAX_SNAPSHOTTED_COMMIT_UNITS,
            ),
        )
        true
    } catch (failure: Throwable) {
        // See preparedCommit: a failed metadata transaction invalidates the provisional authority.
        rights.revokeProvisional(staged.grant)
        throw failure
    }

    fun extensionSourceKey(chapterUrl: String): dev.shinsou.kmp.domain.model.SourceKey? = loader.extensionSourceKey(chapterUrl)

    fun load(
        chapterUrl: String,
        remoteAssetScope: dev.shinsou.kmp.contract.ReaderRemoteImageFetcher? = null,
    ): TypedReaderContentSession? = loader.load(chapterUrl, remoteAssetScope)

    /** The key of the publication [prepareResplit] makes of [text] cut by [plan]. */
    fun resplitPublicationKey(text: String, plan: TextSplitPlan): PublicationKey =
        publicationKeyFor(plan.splitImportId(baseImportIdOfText(text)))

    /** [resplitPublicationKey] of a stored text, however it was read: a text too large to hold is under the import id of a large text. */
    fun resplitPublicationKey(source: LocalStoredText, plan: TextSplitPlan): PublicationKey =
        publicationKeyFor(
            if (source.isLarge) plan.largeImportId(source.baseImportId) else plan.splitImportId(source.baseImportId),
        )

    /**
     * [prepare] for a TXT already in the content store, cut by [plan] ([TextSplitPlan.splitImportId] of
     * [baseImportIdOfText]; a plan of one chapter is the unsplit title). The new publication keeps the
     * title of [source]. When it is in the store already (an earlier try got that far) its commit only checks it still is.
     */
    fun prepareResplit(source: LocalStoredText, plan: TextSplitPlan, cancellationCheckpoint: () -> Unit = {}): PreparedTypedImport {
        cancellationCheckpoint()
        // A text too large to hold is published a chapter at a time from its scratch file, as an import of one is.
        if (source.isLarge) return prepareLargeResplit(source, plan, cancellationCheckpoint)
        val baseImportId = source.baseImportId
        val decoded = DecodedText(source.inMemoryText, source.sourceEncoding, hadByteOrderMark = false)
        val input = StagingInput(
            document = null,
            format = LocalContentFormat.PLAIN_TEXT,
            digest = "",
            // Only its size is checked when the text is given decoded, and it was stored under the limit already.
            textBytes = ByteArray(0),
            resolvedText = ResolvedText(baseImportId, decoded, supersededChapterUrls = emptyList()),
            fileImportId = baseImportId,
            syncContentBodies = false,
            cancellationCheckpoint = cancellationCheckpoint,
            titleOverride = source.title,
            fileOrigin = source.plan?.fileOrigin,
        )
        return stage(input, plan.takeIf { it.chapters.size >= 2 })
    }

    /**
     * Whether the chapter [chapterUrl] names is committed with its body attached, as the store records
     * it. Reads that one unit, not the publication.
     */
    fun isCommitted(chapterUrl: String): Boolean {
        val reference = TypedLocalChapterReference.parse(chapterUrl)
        val read = reference?.let { foundation.publications.findUnit(it.unitKey) }
        return read != null && read.acquisition.id == reference.acquisitionId &&
            bodies.isAttached(read.outline, read.acquisition, read.unit)
    }

    /**
     * Body-free compatibility rows which can be recreated after a crash between the shared
     * content transaction and AppSnapshot persistence. Only the singular local graph currently
     * emitted by this controller is projected (one acquisition, of one unit or of a split text's
     * many); extension and legacy-migration Publications have their own compatibility owners.
     * A publication for which [isProjected] answers true (its library rows are all there; asked of
     * its outline) is not read in full.
     */
    // Runs on every launch: pick local titles from outlines, then read only those in full (their
    // manifests give the item count). Reading every title's manifests took seconds each time.
    fun legacyProjectionCandidates(isProjected: (outline: Publication) -> Boolean = { false }): List<LocalTypedImport> =
        foundation.publications.allOutlines()
            .asSequence()
            .filter { publication ->
                publication.acquisitions.singleOrNull()?.origin.let { origin ->
                    origin == dev.shinsou.kmp.domain.model.AcquisitionOrigin.LocalText ||
                        origin == dev.shinsou.kmp.domain.model.AcquisitionOrigin.LocalEpub ||
                        origin is dev.shinsou.kmp.domain.model.AcquisitionOrigin.LocalPackage
                }
            }
            .filterNot(isProjected)
            .mapNotNull { outline ->
                runCatching { outline.toLocalTypedImport { unit -> foundation.publications.readUnit(outline, unit.key)?.latestManifest } }
                    .onFailure { Log.warn("Local", it) { "A stored local publication could not be listed; skipping it" } }
                    .getOrNull()
            }
            .sortedBy(LocalTypedImport::chapterUrl)
            .toList()

    private companion object {
        val LOCAL_PUBLICATION_NAMESPACE: MigrationNamespaceId = DEFAULT_LOCAL_ACQUISITION_NAMESPACE
    }
}

/** The longest title of a local book. */
internal const val MAX_LOCAL_TITLE_CHARS: Int = 200

/** The plan of the chapters the outline detector finds in [text]. */
internal fun detectedSplitPlan(text: CharSequence, title: String, cancellationCheckpoint: () -> Unit): TextSplitPlan =
    TextSplitPlan.fromOutline(detectTextOutline(text, TextOutlineOptions(titleHint = title), cancellationCheckpoint), text, titleHint = title)

/** The title a document gets when its file has no better: its name without the extension. */
internal fun fallbackTitleOf(documentName: String, format: LocalContentFormat): String =
    documentName.substringBeforeLast('.', documentName).trim()
        .ifBlank { if (format == LocalContentFormat.EPUB) "Local EPUB" else "Local text" }
        .take(MAX_LOCAL_TITLE_CHARS)

private fun typedFormatOf(extension: String): LocalContentFormat = when (extension) {
    LOCAL_TEXT_EXTENSION -> LocalContentFormat.PLAIN_TEXT
    LOCAL_EPUB_EXTENSION -> LocalContentFormat.EPUB
    else -> error("Unsupported typed local document")
}

/** The EPUB [this] file is, as a random-access archive whose reads check [cancellationCheckpoint]. */
internal fun ImportedDocument.asEpubArchiveSource(cancellationCheckpoint: () -> Unit): EpubArchiveSource = RebindableEpubArchive(this, cancellationCheckpoint)

/**
 * The EPUB of [document] as a random-access archive whose reads check [checkpoint], which can be set to another: an import that
 * keeps what it prepared of a file from one attempt to the next (a large book, [PreparedLargeEpub]) reads it again under the
 * checkpoint of each attempt, the earlier ones having ended with their coroutine.
 */
internal class RebindableEpubArchive(private val document: ImportedDocument, checkpoint: () -> Unit) : EpubArchiveSource {
    @kotlin.concurrent.Volatile
    var checkpoint: () -> Unit = checkpoint

    override val byteSize: Long get() = document.byteSize
    override fun cancellationCheckpoint(): Unit = checkpoint()
    override fun read(offset: Long, byteCount: Int): ByteArray =
        document.readInCancellationChunks(offset, byteCount) { checkpoint() }.also { checkpoint.progressSession().addBytes(byteCount.toLong()) }
}

internal fun ImportedDocument.copyBytesAndDigest(cancellationCheckpoint: () -> Unit): Pair<ByteArray, String> {
    require(byteSize <= Int.MAX_VALUE.toLong()) { "Local document cannot fit in memory" }
    val output = ByteArray(byteSize.toInt())
    val hashing = HashingSink.sha256(blackholeSink())
    val buffer = Buffer()
    return try {
        var offset = 0
        while (offset < output.size) {
            cancellationCheckpoint()
            val count = minOf(LOCAL_DOCUMENT_DIGEST_CHUNK_BYTES, output.size - offset)
            val chunk = source.read(offset.toLong(), count)
            require(chunk.size == count) { "Local document changed while it was being read" }
            chunk.copyInto(output, offset)
            buffer.write(chunk)
            hashing.write(buffer, chunk.size.toLong())
            offset += count
        }
        cancellationCheckpoint()
        output to hashing.hash.hex()
    } finally {
        hashing.close()
    }
}

internal fun ImportedDocument.sha256Hex(cancellationCheckpoint: () -> Unit): String {
    val progress = cancellationCheckpoint.progressSession()
    val hashing = HashingSink.sha256(blackholeSink())
    val buffer = Buffer()
    return try {
        var offset = 0L
        while (offset < byteSize) {
            cancellationCheckpoint()
            val count = minOf(LOCAL_DOCUMENT_DIGEST_CHUNK_BYTES.toLong(), byteSize - offset).toInt()
            val chunk = source.read(offset, count)
            require(chunk.size == count) { "Local document changed while it was being hashed" }
            buffer.write(chunk)
            hashing.write(buffer, chunk.size.toLong())
            offset += chunk.size
            progress.addBytes(chunk.size.toLong())
        }
        cancellationCheckpoint()
        hashing.hash.hex()
    } finally {
        hashing.close()
    }
}

private fun ImportedDocument.readInCancellationChunks(
    offset: Long,
    byteCount: Int,
    cancellationCheckpoint: () -> Unit,
): ByteArray {
    require(
        offset >= 0 && byteCount >= 0 && offset <= byteSize &&
            byteCount.toLong() <= byteSize - offset,
    ) { "Local document read is out of bounds" }
    val output = ByteArray(byteCount)
    var copied = 0
    while (copied < byteCount) {
        cancellationCheckpoint()
        val count = minOf(LOCAL_DOCUMENT_DIGEST_CHUNK_BYTES, byteCount - copied)
        val chunk = source.read(offset + copied, count)
        require(chunk.size == count) { "Local document changed while it was being read" }
        chunk.copyInto(output, copied)
        copied += count
    }
    cancellationCheckpoint()
    return output
}


private const val LOCAL_DOCUMENT_DIGEST_CHUNK_BYTES: Int = 64 * 1024

internal const val LOCAL_TEXT_EXTENSION: String = "txt"
internal const val LOCAL_EPUB_EXTENSION: String = "epub"
internal val LOCAL_TYPED_CONTENT_EXTENSIONS: Set<String> = setOf(LOCAL_TEXT_EXTENSION, LOCAL_EPUB_EXTENSION)

/** A commit of more units than this does not copy its graph again: a title of a few chapters does (the graph is small, the guarantee is worth it). */
private const val MAX_SNAPSHOTTED_COMMIT_UNITS: Int = 256
