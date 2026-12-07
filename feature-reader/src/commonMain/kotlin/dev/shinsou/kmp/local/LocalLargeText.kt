package dev.shinsou.kmp.local

import dev.shinsou.kmp.content.acquisition.ContentAcquisitionResult
import dev.shinsou.kmp.content.acquisition.LargeDecodedText
import dev.shinsou.kmp.content.acquisition.LocalAcquisitionTarget
import dev.shinsou.kmp.content.acquisition.LocalContentFormat
import dev.shinsou.kmp.content.acquisition.TextAcquisitionService
import dev.shinsou.kmp.content.acquisition.LargeTextScan
import dev.shinsou.kmp.content.acquisition.PagedText
import dev.shinsou.kmp.content.acquisition.SourceTextEncoding
import dev.shinsou.kmp.content.acquisition.TextEncodingHint
import dev.shinsou.kmp.content.acquisition.TextSplitPlan
import dev.shinsou.kmp.content.acquisition.TextSplitTooLargeException
import dev.shinsou.kmp.content.acquisition.enforcingLargeTextRules
import dev.shinsou.kmp.content.acquisition.largeTextSplit
import dev.shinsou.kmp.content.acquisition.TextSizeRoute
import dev.shinsou.kmp.content.acquisition.scanLargeText
import dev.shinsou.kmp.content.acquisition.textSizeRoute
import dev.shinsou.kmp.content.blob.ImportScratchDirectory
import dev.shinsou.kmp.content.blob.ImportScratchSession
import dev.shinsou.kmp.contract.ImportedDocument
import dev.shinsou.kmp.contract.LocalWorkPhase
import dev.shinsou.kmp.contract.LocalWorkUnit
import dev.shinsou.kmp.contract.LocalTextEncoding
import dev.shinsou.kmp.contract.requireStorageForImport
import dev.shinsou.kmp.files.availableBytes
import dev.shinsou.kmp.rights.ContentAccessRequest
import dev.shinsou.kmp.rights.ContentOperation
import dev.shinsou.kmp.rights.RightsOperationContext

/*
 * A TXT too large to hold in memory (docs/architecture/0011, stages S2 to S4): how it is routed, read and
 * decoded into a scratch file, cut into chapters and published a chapter at a time.
 */

/**
 * What one import of a large text has had done for it: pass 1 ([scan], which holds the file's
 * digest and what each reading of it is) and pass 2 ([decode], which writes the chosen reading to
 * the import's scratch session). Owned by the [LocalResolvedTextCache] of the import: [close]
 * deletes the scratch files.
 */
internal class LargeTextWork(
    val scan: LargeTextScan,
    private val scratch: ImportScratchDirectory?,
) : AutoCloseable {
    private var session: ImportScratchSession? = null
    private val decoded = HashMap<SourceTextEncoding, LargeDecodedText>()

    /**
     * The text of the reading in [encoding], decoded into the scratch directory once. Throws when it
     * cannot be: no scratch directory, more characters than a text can have, no room on the volume.
     */
    fun decode(documentName: String, encoding: SourceTextEncoding, cancellationCheckpoint: () -> Unit): LargeDecodedText {
        decoded[encoding]?.let { return it }
        val directory = scratch
            ?: throw LocalContentImportException(
                "“$documentName” is too large to import on this device: it has no room to decode it.",
                reason = LocalImportFailureReason.INSUFFICIENT_STORAGE,
            )
        val reading = scan.reading(encoding)
        if (reading.charCount > Int.MAX_VALUE) {
            throw LocalContentImportException(
                "“$documentName” has ${reading.charCount} characters. A text can have at most ${Int.MAX_VALUE}.",
                reason = LocalImportFailureReason.FILE_TOO_LARGE,
            )
        }
        // The decoded text is kept as UTF-16 in a file of its own, beside the chapters made of it: one blob per chapter, the
        // canonical UTF-8 of the text in all (1 to 1.5 times the file; docs/architecture/0011 section 3.11 and stage S5).
        requireStorageForImport(documentName, largeTextDiskBytes(reading.charCount, reading.canonicalUtf8Bytes), availableBytes(directory.path))
        val current = session ?: directory.openSession().also { session = it }
        val progress = cancellationCheckpoint.progressSession()
        progress.phase(LocalWorkPhase.DECODING_TEXT, LocalWorkUnit.BYTES, scan.byteSize)
        return scan.decodeToScratch(encoding, current, cancellationCheckpoint) { bytesRead -> progress.advance(bytesRead) }
            .also { decoded[encoding] = it }
    }

    override fun close() {
        decoded.values.forEach { it.close() }
        decoded.clear()
        session?.close()
        session = null
    }
}

/** What importing a text of [charCount] characters and [canonicalUtf8Bytes] bytes of canonical UTF-8 puts on the disk at its peak: the scratch text and the chapter blobs. */
internal fun largeTextDiskBytes(charCount: Long, canonicalUtf8Bytes: Long): Long = charCount * 2 + canonicalUtf8Bytes

/** A large text resolved: the identity its import has, its decoded text on disk, and the titles its reading replaces. */
internal class LargeResolvedText(
    val stableImportId: String,
    val text: LargeDecodedText,
    val supersededChapterUrls: List<String>,
    val relatedBaseImportIds: List<String> = emptyList(),
)

/**
 * Imports a text too large to hold (docs/architecture/0011 stages S2 to S4): it is read and decoded into scratch files,
 * cut into chapters by the large-text rules and published a chapter at a time ([TextAcquisitionService.acquireLargeSplit]).
 * Null when [document] is not a TXT, or takes the in-memory path ([resolveLargeText]). With [splitRequest] asking, the
 * user is asked about the detected chapters ([LocalTextSplitChoiceRequired]) before anything is written; with a [splitPlan] it
 * is validated against the text and its long chapters cut ([enforcingLargeTextRules]), so a plan the library cannot store
 * is [TextSplitTooLargeException], as for any text. The scratch files of a [textCache] go when the import's cache is
 * closed; without one they go before this returns. Only the staging needs them: the commit of the prepared import holds the
 * manifests and nothing of the text.
 */
@Suppress("LongParameterList") // What [prepare] knows about the document and its answers so far.
internal fun LocalTypedContentController.prepareLargeText(
    document: ImportedDocument,
    textEncoding: LocalTextEncodingRequest,
    library: LibraryLookup,
    splitPlan: TextSplitPlan?,
    splitRequest: LocalTextSplitRequest,
    syncContentBodies: Boolean,
    cancellationCheckpoint: () -> Unit,
): PreparedTypedImport? {
    if (fileExtension(document.name) != LOCAL_TEXT_EXTENSION) return null
    val cache = splitRequest.textCache ?: LocalResolvedTextCache()
    try {
        val large = resolveLargeText(document, textEncoding, library, cache, cancellationCheckpoint)
        return large?.let { importLargeText(document, it, library, splitPlan, splitRequest, syncContentBodies, cancellationCheckpoint) }
    } finally {
        if (splitRequest.textCache == null) cache.close()
    }
}

/** A title of the file already in the store is reused; otherwise [largePlan] is staged. */
@Suppress("LongParameterList") // What [prepareLargeText] knows.
private fun LocalTypedContentController.importLargeText(
    document: ImportedDocument,
    large: LargeResolvedText,
    library: LibraryLookup,
    splitPlan: TextSplitPlan?,
    splitRequest: LocalTextSplitRequest,
    syncContentBodies: Boolean,
    cancellationCheckpoint: () -> Unit,
): PreparedTypedImport {
    // A title of the file the library holds, with its body or restored without it, is imported again as itself. With the user's plan it is looked at only to
    // see that nothing changed since the question was asked: the answer is no good against another title (docs/reports/0013 section 9.L).
    val answered = splitPlan != null && splitRequest.answeredAgainst != null
    val stored = heldLargePlan(large, library, splitPlan == null || answered, cancellationCheckpoint)
    // The unsplit title of an earlier version, kept as it is (a large file has none today, but the rule is the text's), unless a split title of
    // the same file outranks it ([heldTextChoice]: the one without its body first).
    val unsplitKey = publicationKeyFor(large.stableImportId)
    val unsplitHeld = foundation.publications.findOutline(unsplitKey)?.let { it.localChapterUrl()?.let(library.isInLibrary) ?: true } == true
    val splitFirst = stored != null && stored.baseImportId == large.stableImportId && splitOutranksUnsplit(stored.key, unsplitKey)
    val kept = if (unsplitHeld && !splitFirst) {
        committedTitle(unsplitKey)?.let { alreadyCommitted(it, syncContentBodies, large.supersededChapterUrls) }
    } else {
        null
    }
    val file = largeHeldFile(large, library)
    if (answered && heldTextState(file, stored, kept != null) != splitRequest.answeredAgainst) throw LocalTextSplitAnswerStale()
    if (kept != null) return kept
    val plan = largePlan(document, large.text.text, splitPlan, stored, splitRequest, cancellationCheckpoint) { heldTextState(file, stored, unsplitKept = false) }
    // The plan the library holds is staged under the id it was found with; any other (the user's, a detected one) finds its title by its own.
    val foundUnder = stored?.baseImportId?.takeIf { plan === stored.plan }
    return stageLargeText(document, large, plan, foundUnder, library.isInLibrary, syncContentBodies, cancellationCheckpoint)
}

/** The plan the library or the account's other devices hold for the large file [large], when [wanted]; null otherwise. */
private fun LocalTypedContentController.heldLargePlan(
    large: LargeResolvedText,
    library: LibraryLookup,
    wanted: Boolean,
    cancellationCheckpoint: () -> Unit,
): StoredTextPlan? =
    if (wanted) storedLargePlan(large, library, cancellationCheckpoint) ?: syncedLargePlan(large, cancellationCheckpoint) else null

/**
 * The plan the library holds for the large file [large] ([LocalTextResolver.storedSplitPlan]) when it fits the text: used as it is,
 * not cut again by the rules, which would make another plan of it. Null when there is none.
 */
private fun LocalTypedContentController.storedLargePlan(
    large: LargeResolvedText,
    library: LibraryLookup,
    cancellationCheckpoint: () -> Unit,
): StoredTextPlan? {
    val stored = textResolver.storedSplitPlan(
        // The exact file (digest and encoding) before its normalised text.
        baseImportIds = { listOf(large.stableImportId, baseImportIdOfTextDigest(large.text.canonicalSha256Hex)).distinct() },
        large = true,
        isInLibrary = library.isInLibrary,
        lacksBody = ::isMissingBody,
    ) ?: return null
    return stored.takeIf { it.plan.takeIfFits(large.text.text, cancellationCheckpoint) != null }
}

/**
 * The plan a large text is cut by: the user's, checked against the text and with its long chapters cut; the plan the library
 * holds for the file ([stored], used as it is); the detected one when nobody is asked; or the question about the stored or
 * detected one ([LocalTextSplitChoiceRequired], before anything is written).
 */
@Suppress("LongParameterList") // What [importLargeText] knows.
private fun LocalTypedContentController.largePlan(
    document: ImportedDocument,
    text: PagedText,
    splitPlan: TextSplitPlan?,
    stored: StoredTextPlan?,
    splitRequest: LocalTextSplitRequest,
    cancellationCheckpoint: () -> Unit,
    heldState: () -> String,
): TextSplitPlan {
    // Finding the chapters of a large text reads it from the scratch file: no number, but the stage has a name.
    cancellationCheckpoint.progressSession().phase(LocalWorkPhase.FINDING_CHAPTERS)
    return largePlanOf(document, text, splitPlan, stored, splitRequest, cancellationCheckpoint, heldState)
}

/** The [HeldTextFile] of the large text [large]: what its answer's state ([heldTextState]) is made of. */
private fun largeHeldFile(large: LargeResolvedText, library: LibraryLookup) = HeldTextFile(
    baseImportIds = (listOf(large.stableImportId, baseImportIdOfTextDigest(large.text.canonicalSha256Hex)) + large.relatedBaseImportIds).distinct(),
    isInLibrary = library.isInLibrary,
    stableImportId = large.stableImportId,
    supersededChapterUrls = large.supersededChapterUrls,
)

@Suppress("LongParameterList") // What [largePlan] knows.
private fun LocalTypedContentController.largePlanOf(
    document: ImportedDocument,
    text: PagedText,
    splitPlan: TextSplitPlan?,
    stored: StoredTextPlan?,
    splitRequest: LocalTextSplitRequest,
    cancellationCheckpoint: () -> Unit,
    heldState: () -> String,
): TextSplitPlan = when {
    splitPlan != null -> {
        splitPlan.validateAgainst(text, cancellationCheckpoint = cancellationCheckpoint)
        splitPlan.enforcingLargeTextRules(text, cancellationCheckpoint)
    }
    splitRequest.ask && !(splitRequest.reuseHeld && stored != null) -> {
        val detected = largeTextSplit(text, cancellationCheckpoint, stored?.plan?.titleHint ?: fallbackTitleOf(document.name, LocalContentFormat.PLAIN_TEXT))
        throw LocalTextSplitChoiceRequired(
            buildTextSplitQuestion(
                document.name,
                text,
                DetectedSplit(detected.outline, stored?.plan ?: detected.plan, stored = stored != null),
                splitRequest.previousPlanTooLarge,
                cancellationCheckpoint,
            ),
            // No unsplit title is kept (it would have been returned before): the state is the stored plan, or none.
            heldState(),
        )
    }
    stored != null -> stored.plan
    else -> largeTextSplit(text, cancellationCheckpoint, fallbackTitleOf(document.name, LocalContentFormat.PLAIN_TEXT)).plan
}

/**
 * Stages the chapters of [plan] of the decoded text [large] and drafts the commit. A title already in the store with its bodies
 * is reused (read a unit at a time, [committedTitle]); an earlier import of the file that was interrupted left its chapter
 * blobs, which this one claims instead of writing again (section 3.8). The book keeps the file's name as its title.
 */
@Suppress("LongParameterList") // What [importLargeText] knows, and the id the plan was found under.
private fun LocalTypedContentController.stageLargeText(
    document: ImportedDocument,
    large: LargeResolvedText,
    plan: TextSplitPlan,
    foundUnder: String?,
    isInLibrary: (chapterUrl: String) -> Boolean,
    syncContentBodies: Boolean,
    cancellationCheckpoint: () -> Unit,
): PreparedTypedImport {
    val baseImportId = foundUnder ?: textResolver.baseImportIdFor(
        baseImportIdOfTextDigest(large.text.canonicalSha256Hex),
        large.stableImportId,
        plan,
        isInLibrary,
        large = true,
    )
    val staged = LargeStagedText(
        text = large.text.text,
        encoding = large.text.encoding,
        hadByteOrderMark = large.text.hadByteOrderMark,
        baseImportId = baseImportId,
        title = fallbackTitleOf(document.name, LocalContentFormat.PLAIN_TEXT),
        supersededChapterUrls = large.supersededChapterUrls,
        fileOrigin = large.stableImportId,
    )
    return stageLargeChapters(staged, plan, syncContentBodies, cancellationCheckpoint)
}

/**
 * The cut of a text too large to hold that is read back from the store (docs/architecture/0011 stage S5b): [plan] (checked
 * against [source] and with its long chapters cut, by the caller) published a chapter at a time from the scratch file [source]
 * streamed, under the import id the text and the plan make; the book keeps its title. A cut that is in the store already (an
 * earlier try got that far) is only checked, and the chapters an earlier try left are claimed instead of written.
 */
internal fun LocalTypedContentController.prepareLargeResplit(
    source: LocalStoredText,
    plan: TextSplitPlan,
    cancellationCheckpoint: () -> Unit,
): PreparedTypedImport {
    val text = source.text as? PagedText ?: error("Only a text on disk is cut by chapters read from it")
    val staged = LargeStagedText(
        text = text,
        encoding = source.sourceEncoding,
        hadByteOrderMark = false,
        baseImportId = source.baseImportId,
        title = source.title.take(MAX_LOCAL_TITLE_CHARS),
        supersededChapterUrls = emptyList(),
        // A title cut again says where it comes from as the title it was cut from did.
        fileOrigin = source.plan?.fileOrigin,
    )
    return stageLargeChapters(staged, plan, syncContentBodies = false, cancellationCheckpoint)
}

/** A text on disk to publish as the chapters of a plan, and what the book made of it is called. */
@Suppress("LongParameterList") // What the staging of a large text is made from, set once where it is built.
private class LargeStagedText(
    val text: PagedText,
    val encoding: SourceTextEncoding,
    val hadByteOrderMark: Boolean,
    /** The id the text itself has, before the plan is added. */
    val baseImportId: String,
    val title: String,
    val supersededChapterUrls: List<String>,
    /** The file the text comes from, with its reading ([TextSplitPlan.fileOrigin]); null when it is not known (a text read back from the store of an earlier version). */
    val fileOrigin: String? = null,
)

private fun LocalTypedContentController.stageLargeChapters(
    large: LargeStagedText,
    cut: TextSplitPlan,
    syncContentBodies: Boolean,
    cancellationCheckpoint: () -> Unit,
): PreparedTypedImport {
    val plan = large.fileOrigin?.let(cut::withFileOrigin) ?: cut
    val stableImportId = plan.largeImportId(large.baseImportId)
    val publicationKey = publicationKeyFor(stableImportId)
    committedTitle(publicationKey)?.let { return alreadyCommitted(it, syncContentBodies, large.supersededChapterUrls) }
    val target = LocalAcquisitionTarget(
        publicationKey = publicationKey,
        publicationTitle = large.title,
        stableImportId = stableImportId,
        unitTitle = large.title,
        contentRevision = 0,
        acquiredAtEpochMillis = nowEpochMillis(),
    )
    val grant = rights.stagingGrant(target, LocalContentFormat.PLAIN_TEXT)
    val importAccess = ContentAccessRequest(grant.grantId, rights.stagingScope(target, LocalContentFormat.PLAIN_TEXT))
    var staged = false
    val progress = cancellationCheckpoint.progressSession()
    progress.phase(LocalWorkPhase.SAVING_CHAPTERS, LocalWorkUnit.CHAPTERS, plan.chapters.size.toLong())
    val acquired: ContentAcquisitionResult<*> = try {
        TextAcquisitionService(
            blobStore = foundation.blobStore,
            authorizeOfflineStore = { byteCount ->
                operationGate.requireAllowed(
                    importAccess.copy(context = RightsOperationContext(offlineBytes = byteCount)),
                    ContentOperation.OFFLINE_STORE,
                )
            },
            cancellationCheckpoint = cancellationCheckpoint,
        ).acquireLargeSplit(
            target, large.text, large.encoding, large.hadByteOrderMark, plan,
            progress = { done, _ -> progress.advance(done.toLong()) },
            reused = { chapters -> progress.resumed(chapters) },
        )
            .also { result -> releasingOnFailure(result, cancellationCheckpoint) }
            .also { staged = true }
    } finally {
        // Without its commit the import's provisional rights end.
        if (!staged) rights.revokeProvisional(grant)
    }
    return preparedCommit(acquired, grant, large.title, syncContentBodies, CommitNotes(superseded = large.supersededChapterUrls))
}

/**
 * Routes [document] and, when it is a large text, resolves it: asks the user which reading it is
 * when that is unclear (throws [LocalTextEncodingChoiceRequired], as any text does), then decodes
 * that reading. Null when the text takes the in-memory path.
 *
 * The route is a function of the file alone: a text over [LocalTypedContentController.legacyTextLimitBytes]
 * is large; one that could only just be too large (its canonical text can reach 1.5 times its size) is read
 * once to see whether the reading that would be imported fits, and is large when it does not; every other
 * text is not large (see [textSizeRoute]). A text that has no valid reading is not large either: it takes the
 * in-memory path, which fails with its own reason, unless it is over the limit, which fails here with the
 * same reason.
 *
 * The first pass and the decoded text are kept in [cache], which owns them: the later attempts at
 * the same import find them there, and closing the cache deletes the scratch files.
 */
internal fun LocalTypedContentController.resolveLargeText(
    document: ImportedDocument,
    textEncoding: LocalTextEncodingRequest,
    library: LibraryLookup,
    cache: LocalResolvedTextCache,
    cancellationCheckpoint: () -> Unit,
): LargeResolvedText? {
    val work = largeTextWork(document, textEncoding, cache, cancellationCheckpoint) ?: return null
    val choice = textResolver.resolveLarge(document.name, work.scan, textEncoding, library)
    val text = work.decode(document.name, choice.encoding, cancellationCheckpoint)
    return LargeResolvedText(choice.stableImportId, text, choice.supersededChapterUrls, choice.relatedBaseImportIds)
}

/** The first pass over [document] when it is a large text ([resolveLargeText]), kept in [cache]; null when it is not. */
private fun LocalTypedContentController.largeTextWork(
    document: ImportedDocument,
    textEncoding: LocalTextEncodingRequest,
    cache: LocalResolvedTextCache,
    cancellationCheckpoint: () -> Unit,
): LargeTextWork? {
    val route = textSizeRoute(document.byteSize, legacyTextLimitBytes)
    if (route == TextSizeRoute.LEGACY) return null
    val work = cache.largeWork {
        val progress = cancellationCheckpoint.progressSession()
        progress.phase(LocalWorkPhase.READING_FILE, LocalWorkUnit.BYTES, document.byteSize)
        LargeTextWork(
            scanLargeText(document.source, cancellationCheckpoint) { bytesRead -> progress.advance(bytesRead) },
            foundation.importScratch,
        )
    }
    return work.takeIf {
        route == TextSizeRoute.LARGE ||
            it.scan.decodedReading(textEncoding.hint())?.let { reading -> reading.canonicalUtf8Bytes > legacyTextLimitBytes } == true
    }
}

/** The hint [textEncoding] gives the decoder: the user's choice, or detection. */
private fun LocalTextEncodingRequest.hint(): TextEncodingHint = when (chosen) {
    null -> TextEncodingHint.AUTO
    LocalTextEncoding.GB18030 -> TextEncodingHint.GB18030
    LocalTextEncoding.BIG5 -> TextEncodingHint.BIG5
    LocalTextEncoding.UTF_8 -> TextEncodingHint.UTF_8
}
