package dev.shinsou.kmp.local

import dev.shinsou.kmp.content.ContentFoundationRuntime
import dev.shinsou.kmp.contract.LocalWorkPhase
import dev.shinsou.kmp.contract.LocalWorkUnit
import dev.shinsou.kmp.content.acquisition.EpubAcquisitionRequest
import dev.shinsou.kmp.content.acquisition.EpubAcquisitionService
import dev.shinsou.kmp.content.acquisition.EpubAcquisitionPolicy
import dev.shinsou.kmp.content.acquisition.EpubArchiveExtractor
import dev.shinsou.kmp.content.acquisition.EpubArchiveSource
import dev.shinsou.kmp.content.acquisition.EpubLayoutRequirement
import dev.shinsou.kmp.content.acquisition.EpubOversizedDocument
import dev.shinsou.kmp.content.acquisition.LARGE_RICH_DOCUMENT_BYTES
import dev.shinsou.kmp.content.acquisition.LEGACY_EPUB_BODY_BYTES
import dev.shinsou.kmp.content.acquisition.EpubReadingAnalysis
import dev.shinsou.kmp.content.acquisition.EpubSplitPlan
import dev.shinsou.kmp.content.acquisition.PreparedEpubAcquisition
import dev.shinsou.kmp.content.acquisition.LocalAcquisitionTarget
import dev.shinsou.kmp.content.acquisition.RichOutlinePlans
import dev.shinsou.kmp.content.acquisition.RichPackagePictures
import dev.shinsou.kmp.content.acquisition.TextSplitPlan
import dev.shinsou.kmp.content.acquisition.epubRichBaseImportId
import dev.shinsou.kmp.content.acquisition.isLargeTextPlanVersion
import dev.shinsou.kmp.content.acquisition.epubTextBaseImportId
import dev.shinsou.kmp.contract.IMPORT_STORAGE_RESERVE_BYTES
import dev.shinsou.kmp.domain.model.AcquisitionOrigin
import dev.shinsou.kmp.files.availableBytes
import dev.shinsou.kmp.domain.model.Publication
import dev.shinsou.kmp.domain.model.PublicationKey

/**
 * What an import learned of an EPUB file to offer its rich text version (docs/architecture/0010 section 3.9): the judgement
 * of [analysis] (with the book read, when it can be read as text), the chapter [plans] it can be cut by, the [title] the
 * book is shown under, and the keys of the titles the same file would be in the content store as an EPUB.
 *
 * For a book larger than an EPUB was before docs/architecture/0011 stage S6 the file was prepared (every entry hashed) once, here,
 * and [large] keeps what that made: what publishes the book, as rich text or as an EPUB, does not prepare it again. The book of
 * a [EpubReadingAnalysis.ReadableLarge] analysis is on disk and is released by [close].
 */
@Suppress("LongParameterList") // What the import learned of the file, set once where it is read; the optional ones are what a large or kept book adds.
internal class EpubReadingProbe(
    val digest: String,
    analysis: EpubReadingAnalysis,
    plans: RichOutlinePlans?,
    val title: String,
    val epubKeys: List<PublicationKey>,
    large: PreparedLargeEpub? = null,
    /**
     * What the probe prepared, large or not: an import that keeps the EPUB layout goes on from it instead of hashing every entry and building the
     * package graph a second time (a book of thousands of chapters has that graph twice in memory otherwise).
     */
    reusable: PreparedLargeEpub? = large,
    /** A spine document the renderer will not open ([EpubAcquisitionService.layoutBlocker]): the book is not to be imported to be read in its layout. */
    val layoutBlocker: EpubOversizedDocument? = null,
) : AutoCloseable {
    /** How the book reads as text (with the book itself, in memory or on disk). */
    var analysis: EpubReadingAnalysis = analysis
        private set

    /** What was prepared of a large book (null once [releasePrepared]: a later attempt prepares the file again). */
    var large: PreparedLargeEpub? = large
        private set

    /** What an import that keeps the layout goes on from (null once [releasePrepared]). */
    var reusable: PreparedLargeEpub? = reusable
        private set

    /**
     * Lets go of what was prepared of the file (the package graph of every entry: tens of megabytes for a book of 50,000 documents) once
     * a rich staging has taken the pictures it needs of it (docs/architecture/0011 section 6.2). The book as text is kept.
     */
    fun releasePrepared() {
        large = null
        reusable = null
    }

    /** The chapters it can be cut into as text. */
    var plans: RichOutlinePlans? = plans
        private set

    /**
     * Lets go of the book as text (its memory, or its files) once the import keeps the EPUB layout: it is the biggest thing the probe holds
     * (the text of every document), and what the layout import goes on from is [reusable]. The probe then only knows its title and keys.
     */
    fun releaseReading() {
        (analysis as? EpubReadingAnalysis.ReadableLarge)?.book?.close()
        analysis = EpubReadingAnalysis.LayoutRequired(EpubLayoutRequirement.LARGE_BOOK)
        plans = null
        released = true
    }

    /**
     * The book as text was let go ([releaseReading]), which is not a judgement of the book: [analysis] then says
     * [EpubLayoutRequirement.LARGE_BOOK] only to say there is nothing to read, and a later attempt that needs the book as text (the answer
     * that released it went stale) reads the file again ([LocalEpubReadingCache.probe]).
     */
    var released: Boolean = false
        private set

    override fun close() {
        (analysis as? EpubReadingAnalysis.ReadableLarge)?.book?.close()
    }
}

/** An EPUB larger than the legacy size, hashed and checked once ([EpubAcquisitionService.prepare]) by the service that goes on to publish it. */
internal class PreparedLargeEpub(
    val service: EpubAcquisitionService,
    val prepared: PreparedEpubAcquisition,
    /** The archive it was prepared from, when it is the file of an import: each attempt sets the checkpoint it reads it under. */
    private val archive: RebindableEpubArchive?,
) {
    /** The attempt that goes on from what was prepared reads the archive under its own checkpoint. */
    fun reads(under: () -> Unit) {
        archive?.checkpoint = under
    }
}

/**
 * The [EpubReadingProbe] of one EPUB for the duration of one import of it: asking the user how to read it
 * comes back through [LocalTypedContentController.prepare] again, and the book, parsed and judged once, is not
 * parsed a second time. Keyed by the digest of the file.
 */
internal class LocalEpubReadingCache : AutoCloseable {
    private var digest: String? = null
    private var value: EpubReadingProbe? = null

    fun probe(digest: String, make: () -> EpubReadingProbe): EpubReadingProbe {
        // A probe whose reading was let go is no judgement of the book: it is not given to an attempt that needs the reading.
        value?.takeIf { this.digest == digest && !it.released }?.let { return it }
        value?.close()
        value = null
        return make().also {
            this.digest = digest
            value = it
        }
    }

    /** What was prepared of the EPUB of [digest] when the import asked about it already; null for any other file. */
    fun preparedLarge(digest: String): PreparedLargeEpub? =
        // One shed for publishing (docs/architecture/0011 section 6.2) has no graph left to go on from: the file is prepared again.
        value?.takeIf { this.digest == digest }?.reusable?.takeUnless { it.prepared.shed }

    /** The import of the EPUB of [digest] has staged its bodies: what the probe holds of it goes (a later attempt, after a restore, reads the file again). */
    fun release(digest: String) {
        if (this.digest == digest) close()
    }

    /** The import keeps the layout of the EPUB of [digest]: the book as text is not needed any more, and goes. */
    fun releaseReading(digest: String) {
        value?.takeIf { this.digest == digest }?.releaseReading()
    }

    /**
     * The import keeps the layout of the EPUB it asked about: the book as text goes before the file is read again to be known (what
     * the probe prepared stays, for [preparedLarge]). A file that changed meanwhile has another digest and is probed again anyway.
     */
    fun releaseReading() {
        value?.releaseReading()
    }

    /** Releases what the probe holds on disk (the book of a large EPUB); the import that asked about the file is over. */
    override fun close() {
        value?.close()
        value = null
        digest = null
    }
}

/** An EPUB file as an import reads it: its archive and digest, the import id of the file itself, and the title the file's name gives. */
internal class EpubProbeSource(
    val archive: EpubArchiveSource,
    val digest: String,
    val fileImportId: String,
    val title: String,
    val cancellationCheckpoint: () -> Unit,
)

/**
 * Looks at an EPUB file to offer its rich text version ([LocalTypedContentController]): parses and judges it
 * ([probe]), tells what the library holds of the same file ([heldTexts]): as an EPUB, as a rich text or as the
 * plain text an earlier version made of it ([heldTextTitle]).
 */
internal class LocalEpubReadingProbes(
    private val foundation: ContentFoundationRuntime,
    private val archiveExtractor: EpubArchiveExtractor?,
    private val nowEpochMillis: () -> Long,
    private val publicationKeyFor: (stableImportId: String) -> PublicationKey,
    /** What an EPUB may be to be read as text ([EpubAcquisitionPolicy.legacyBodyBytes]); a test lowers it. */
    private val legacyEpubBytes: Long = LEGACY_EPUB_BODY_BYTES,
    /** What the rows of a split EPUB's chapters may hold; the import that goes on with a probe's preparation splits by it. */
    private val splitBudget: dev.shinsou.kmp.content.acquisition.EpubSplitBudget = dev.shinsou.kmp.content.acquisition.EpubSplitBudget(),
) {
    private fun serviceOf(): EpubAcquisitionService = EpubAcquisitionService(
        blobStore = foundation.blobStore,
        archiveExtractor = requireNotNull(archiveExtractor) { "EPUB import is unavailable on this platform" },
        policy = EpubAcquisitionPolicy(legacyBodyBytes = legacyEpubBytes),
        splitBudget = splitBudget,
    )

    private fun targetOf(source: EpubProbeSource) = LocalAcquisitionTarget(
        publicationKey = publicationKeyFor(source.fileImportId),
        publicationTitle = source.title,
        stableImportId = source.fileImportId,
        unitTitle = source.title,
        contentRevision = 0,
        acquiredAtEpochMillis = nowEpochMillis(),
    )

    fun probe(source: EpubProbeSource): EpubReadingProbe {
        val progress = source.cancellationCheckpoint.progressSession()
        // The archive is read through once to check and hash its entries.
        progress.phase(LocalWorkPhase.CHECKING_BOOK, LocalWorkUnit.BYTES, source.archive.byteSize)
        val service = serviceOf()
        val prepared = service.prepare(EpubAcquisitionRequest(targetOf(source), source.archive))
        check(prepared.previewRepresentation.packageGraph.archive.plaintextDigest == source.digest) {
            "Local EPUB changed while it was being imported"
        }
        val reusable = PreparedLargeEpub(service, prepared, source.archive as? RebindableEpubArchive)
        val large = reusable.takeIf { service.isLarge(prepared) }
        // The text is extracted in two passes over the markup of the book: the bytes read are shown, without a total to measure them by.
        progress.phase(LocalWorkPhase.EXTRACTING_TEXT, LocalWorkUnit.BYTES)
        val analysis = if (large != null) analyzeLarge(large, source) else service.analyzeForReading(prepared, source.cancellationCheckpoint)
        var planned = false
        val plans = try {
            when (analysis) {
                is EpubReadingAnalysis.Readable -> service.richOutlinePlans(prepared, analysis.book, source.cancellationCheckpoint)
                is EpubReadingAnalysis.ReadableLarge -> service.richOutlinePlans(prepared, analysis.book, source.cancellationCheckpoint)
                is EpubReadingAnalysis.LayoutRequired -> null
            }.also { planned = true }
        } finally {
            // A book on disk that could not be planned is released with the failure.
            if (!planned) (analysis as? EpubReadingAnalysis.ReadableLarge)?.book?.close()
        }
        val title = LocalEpubTitles.displayTitle(prepared.metadata.title, prepared.metadata.uniqueIdentifier, source.title)
            .take(MAX_LOCAL_TITLE_CHARS)
        // The title the file is imported as: the one unit of an earlier version, or the chapters of its navigation.
        val navigation = service.navigationSplitPlan(prepared)
        val epubKeys = listOf(source.fileImportId, navigation.splitImportId(source.fileImportId)).distinct().map(publicationKeyFor)
        return EpubReadingProbe(source.digest, analysis, plans, title, epubKeys, large, reusable, service.layoutBlocker(prepared))
    }

    /**
     * A book larger than 64 MiB is read as rich text a document at a time, into the files of an import scratch session that the book
     * owns (docs/architecture/0011 stage S7): the room for them is checked first. Where there is no scratch directory, or too little
     * room, the book is read in its own layout, as it was before.
     */
    @Suppress("ReturnCount") // No room for the book's files, no analysis; else the analysis.
    private fun analyzeLarge(large: PreparedLargeEpub, source: EpubProbeSource): EpubReadingAnalysis {
        val directory = foundation.importScratch ?: return EpubReadingAnalysis.LayoutRequired(EpubLayoutRequirement.LARGE_BOOK)
        val needed = scratchBytesForMarkup(large.prepared.markupBytes)
        val free = availableBytes(directory.path)
        if (free != null && free < needed + IMPORT_STORAGE_RESERVE_BYTES) return EpubReadingAnalysis.LayoutRequired(EpubLayoutRequirement.LARGE_BOOK)
        val session = directory.openSession()
        var analysis: EpubReadingAnalysis? = null
        try {
            analysis = large.service.analyzeLargeForReading(large.prepared, session, source.cancellationCheckpoint, onClose = session::close)
        } finally {
            // A book that is not read as text has no files, and a failed reading leaves none: the session ends here.
            if (analysis !is EpubReadingAnalysis.ReadableLarge) session.close()
        }
        return analysis
    }

    /**
     * The pictures of the EPUB [source] reads: its archive is parsed again, the bytes of the pictures are then what a rich
     * text publishes (or claims, where the store holds the EPUB version already).
     */
    fun archivePictures(source: EpubProbeSource): RichPackagePictures {
        val service = serviceOf()
        val prepared = service.prepare(EpubAcquisitionRequest(targetOf(source), source.archive))
        check(prepared.previewRepresentation.packageGraph.archive.plaintextDigest == source.digest) {
            "Local EPUB changed while it was being imported"
        }
        return service.picturesOf(prepared)
    }

    /**
     * The text titles the library holds of the file whose digest is [archiveSha256Hex], whatever plan each is cut by (the key of a
     * split title is that of its base import id plus the digest of the plan it stores): its rich text
     * ([dev.shinsou.kmp.content.acquisition.epubRichBaseImportId]) and the plain text an earlier version made of it
     * ([dev.shinsou.kmp.content.acquisition.epubTextBaseImportId]); each only when it is in the library.
     */
    fun heldTexts(
        archiveSha256Hex: String,
        isInLibrary: (chapterUrl: String) -> Boolean,
        lacksBody: (PublicationKey) -> Boolean = { false },
        /** With the file's own import id: the EPUB (layout) titles of the file are listed too ([HeldTexts.layouts]). */
        layoutImportId: String? = null,
    ): HeldTexts {
        val richBase = epubRichBaseImportId(archiveSha256Hex)
        val plainBase = epubTextBaseImportId(archiveSha256Hex)
        val outlines = foundation.publications.allOutlines()
        val layouts = layoutImportId?.let { fileImportId -> layoutsOfFile(outlines, fileImportId).filter { it.localChapterUrl()?.let(isInLibrary) == true } }.orEmpty()
        val texts = outlines.mapNotNull { publication ->
            val acquisition = publication.acquisitions.singleOrNull()?.takeIf { it.origin == AcquisitionOrigin.LocalText }
            acquisition?.takeIf { publication.localChapterUrl()?.let(isInLibrary) == true }
                ?.let { publication to planSuffixOf(it.splitPlanJson) }
        }
        // A file held under several plans: the title without its body (the restored one, which needs the file) first, then the lowest key.
        fun held(base: String): Publication? = texts.filter { (publication, suffix) -> publication.key == publicationKeyFor(base + suffix) }
            .map { it.first }
            .sortedWith(compareBy<Publication> { !lacksBody(it.key) }.thenBy { it.key.value })
            .firstOrNull()
        return HeldTexts(held(richBase), held(plainBase), layouts)
    }

    /**
     * A line for every title of the store that is the file whose digest is [archiveSha256Hex] (its rich text, the plain text of an earlier version,
     * whatever plan each is cut by, and its EPUB in its layout), sorted: the key (which has the plan in it), whether it is in the library, whether it
     * lacks its body. [heldTexts] chooses among exactly these, so a change of any of them is a change of this, not only of the one it ranks first.
     */
    fun describeHeld(
        archiveSha256Hex: String,
        isInLibrary: (chapterUrl: String) -> Boolean,
        lacksBody: (PublicationKey) -> Boolean,
        layoutImportId: String,
    ): String {
        val richBase = epubRichBaseImportId(archiveSha256Hex)
        val plainBase = epubTextBaseImportId(archiveSha256Hex)
        val outlines = foundation.publications.allOutlines()
        fun line(kind: String, publication: Publication): String {
            val member = if (publication.localChapterUrl()?.let(isInLibrary) == true) "+" else "-"
            return "$kind:${publication.key.value}$member${if (lacksBody(publication.key)) "!" else ""}"
        }
        val texts = outlines.mapNotNull { publication ->
            val acquisition = publication.acquisitions.singleOrNull()?.takeIf { it.origin == AcquisitionOrigin.LocalText } ?: return@mapNotNull null
            val suffix = planSuffixOf(acquisition.splitPlanJson)
            when (publication.key) {
                publicationKeyFor(richBase + suffix) -> line("rich", publication)
                publicationKeyFor(plainBase + suffix) -> line("plain", publication)
                else -> null
            }
        }
        val layouts = layoutsOfFile(outlines, layoutImportId).map { line("layout", it) }
        return (texts + layouts).sorted().joinToString(",")
    }

    /**
     * The titles the store holds of the file [fileImportId] in its own layout (an EPUB): the one unit of an earlier version, and the one cut by its navigation
     * (or by the plan stored with it); by key.
     */
    private fun layoutsOfFile(outlines: List<Publication>, fileImportId: String): List<Publication> {
        val unsplit = publicationKeyFor(fileImportId)
        return outlines.filter { publication ->
            val acquisition = publication.acquisitions.singleOrNull()?.takeIf { it.origin == AcquisitionOrigin.LocalEpub } ?: return@filter false
            publication.key == unsplit ||
                acquisition.splitPlanJson?.let { json -> runCatching { EpubSplitPlan.fromCanonicalJson(json) }.getOrNull() }
                    ?.let { plan -> publicationKeyFor(plan.splitImportId(fileImportId)) == publication.key } == true
        }.sortedBy { it.key.value }
    }
}

/**
 * The titles of a file the library holds as text ([LocalEpubReadingProbes.heldTexts]), and (when asked for) as an EPUB in its layout:
 * [layouts], whatever plan each is cut by.
 */
internal class HeldTexts(val rich: Publication?, val plain: Publication?, val layouts: List<Publication> = emptyList())

/** What a stored split plan adds to the import id of its book: `#split-v1:<digest>`, nothing for a book that was not split. */
internal fun planSuffixOf(splitPlanJson: String?): String =
    splitPlanJson?.let { json -> runCatching { TextSplitPlan.fromCanonicalJson(json) }.getOrNull() }?.let { plan ->
        // A text too large to hold always carries its plan in its id, even a plan of one chapter.
        if (isLargeTextPlanVersion(plan.detectorVersion)) plan.largeImportId("") else plan.splitImportId("")
    }.orEmpty()

/**
 * What a book of [markupBytes] bytes of markup takes of the scratch directory when it is read as rich text: its text (up to 2 bytes a
 * character) and its layout, three bytes for each byte of markup at most, and the document being read, decoded to a file of its own
 * (2 bytes a character, at most one document, which is at most [LARGE_RICH_DOCUMENT_BYTES]).
 */
internal fun scratchBytesForMarkup(markupBytes: Long): Long =
    markupBytes * SCRATCH_BYTES_PER_MARKUP_BYTE + minOf(markupBytes, LARGE_RICH_DOCUMENT_BYTES) * 2

private const val SCRATCH_BYTES_PER_MARKUP_BYTE: Long = 3L
