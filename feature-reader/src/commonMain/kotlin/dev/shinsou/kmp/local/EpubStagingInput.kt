package dev.shinsou.kmp.local

import dev.shinsou.kmp.content.acquisition.EpubAcquisitionPolicy
import dev.shinsou.kmp.domain.model.AcquisitionOrigin
import dev.shinsou.kmp.domain.model.Publication
import dev.shinsou.kmp.domain.model.PublicationKey
import dev.shinsou.kmp.content.acquisition.EpubAcquisitionService
import dev.shinsou.kmp.content.acquisition.EpubLayoutRequirement
import dev.shinsou.kmp.content.acquisition.EpubOversizedDocument
import dev.shinsou.kmp.content.acquisition.EpubReadingAnalysis
import dev.shinsou.kmp.content.acquisition.EpubSplitPlan
import dev.shinsou.kmp.content.acquisition.PreparedEpubAcquisition
import dev.shinsou.kmp.content.acquisition.TextSplitPlan
import dev.shinsou.kmp.content.acquisition.TextSplitTooLargeException
import dev.shinsou.kmp.contract.ImportedDocument
import dev.shinsou.kmp.contract.requireStorageForImport
import dev.shinsou.kmp.crypto.Sha256
import dev.shinsou.kmp.files.availableBytes
import dev.shinsou.kmp.logging.Log

/**
 * What staging an EPUB needs: the [source] (its archive as a random-access source, its digest and the id the file
 * is known by), whether its bodies are to sync, and the file it is read from and the library as the import sees them.
 */
internal class EpubStagingInput(
    val source: EpubProbeSource,
    val syncContentBodies: Boolean,
    /** The picked file; null for an EPUB read back from the content store. */
    val document: ImportedDocument? = null,
    /** Whether a chapter URL has a library row. */
    val isInLibrary: (chapterUrl: String) -> Boolean = { true },
) {
    val archive get() = source.archive

    /** What an import that read a large EPUB has prepared of it, which staging it as an EPUB goes on from ([LocalEpubReadingProbes.probe]). */
    var prepared: PreparedLargeEpub? = null

    /** The SHA-256 hex of the archive, as the caller read it. */
    val digest: String get() = source.digest

    /** The import id of the file itself, without any split plan. */
    val fileImportId: String get() = source.fileImportId
    val title: String get() = source.title
    val cancellationCheckpoint: () -> Unit get() = source.cancellationCheckpoint

    /**
     * The file as an import reads it under [checkpoint]: the one of whoever publishes its pictures. The attempt that
     * read it first can have ended (the conversion of a title the library holds, the upgrade of a text it holds, are
     * done once the question is answered), and its check with it.
     */
    fun reopened(checkpoint: () -> Unit): EpubProbeSource = document?.let {
        EpubProbeSource(it.asEpubArchiveSource(checkpoint), digest, fileImportId, title, checkpoint)
    } ?: source
}

/**
 * An interactive import offers the rich text version of an EPUB ([stageEpubAsRich]); a book that has to keep its
 * layout, and any import nobody is asked about, is staged as an EPUB ([LocalTypedContentController.stageEpub]).
 */
internal fun LocalTypedContentController.prepareEpub(
    epub: EpubStagingInput,
    splitPlan: TextSplitPlan?,
    splitByDefault: Boolean,
    splitRequest: LocalTextSplitRequest,
): PreparedTypedImport {
    // The titles the library holds of the file decide how it is imported; an answer the user gave while the lock was let go holds only against the ones it was asked with.
    val state = heldEpubState(epub)
    if (splitRequest.answeredAgainst?.let { it != state } == true) throw LocalTextSplitAnswerStale()
    try {
        return heldEpubText(epub, splitPlan, splitRequest) ?: prepareNewEpub(epub, splitPlan, splitByDefault, splitRequest)
    } catch (asked: LocalTextSplitChoiceRequired) {
        throw asked.against(state)
    }
}

/**
 * What the library holds of the EPUB [epub] as far as its import is decided by it: every title of the file (its rich text, the plain text of an earlier
 * version, its layout; whatever plan each is cut by), whether each is in the library and whether it lacks its body ([LocalEpubReadingProbes.describeHeld]),
 * not only the ones [LocalEpubReadingProbes.heldTexts] ranks first. A short digest, so it can travel with a question.
 */
internal fun LocalTypedContentController.heldEpubState(epub: EpubStagingInput): String =
    "epub:" + Sha256.hex(probes.describeHeld(epub.digest, epub.isInLibrary, ::isMissingBody, layoutImportId = epub.fileImportId).encodeToByteArray())

/**
 * A batch has no wish for the book: the way the library holds it already (rich text, the plain text of an earlier version, or its layout) is kept, so it
 * does not get a second title beside it by being imported in another way than the first time. Null when the import is not a batch's
 * (it asks, or has a plan), the library holds no text of the file, or the version to give a body is the file's layout (which [stageEpub] stages).
 *
 * The file's versions are ranked together: one without its body (a metadata-only backup restored it) comes first, whichever representation it is, the one
 * with the smallest key first when several are; each import gives one of them its body, so importing the file again gives the next one theirs
 * (docs/reports/0013 section 9.G). Where all have a body, the text the library holds is kept as before.
 */
private fun LocalTypedContentController.heldEpubText(
    epub: EpubStagingInput,
    splitPlan: TextSplitPlan?,
    splitRequest: LocalTextSplitRequest,
): PreparedTypedImport? {
    // A batch asks about the books the library does not hold only: the one it holds is the answer, [ask] or not (docs/architecture/0011 section 8.11).
    if (!splitRequest.reuseHeld || splitPlan != null || splitRequest.upgrade) return null
    val held = probes.heldTexts(epub.digest, epub.isInLibrary, ::isMissingBody, layoutImportId = epub.fileImportId)
    refuseWhenOnlyBodilessPlainText(held, epub.document?.name ?: epub.title)
    // The plain text of an earlier version is not a version a body can be given back to: there is no way to make it again.
    val refillable = (listOfNotNull(held.rich) + held.layouts).filter { isMissingBody(it.key) }.minByOrNull { it.key.value }
    val title = held.rich ?: held.plain
    return when {
        // The version that is given its body follows its own plan, whatever else the file is held as (a plain text of an earlier version, bodiless or not):
        // nobody is asked, and nothing is upgraded.
        refillable != null -> if (refillable === held.rich) refillHeldRich(epub, held, splitRequest) else null
        title == null || isMissingBody(title.key) -> null
        else -> reusablePublication(title.key)?.let { alreadyCommitted(it, epub.syncContentBodies) }
    }
}

/** Gives the held rich text its body by its own plan; when the book can not be read as text now, the layout the library holds of the file instead, else the book fails ([refillBlocked]). */
private fun LocalTypedContentController.refillHeldRich(epub: EpubStagingInput, held: HeldTexts, splitRequest: LocalTextSplitRequest): PreparedTypedImport =
    stageEpubAsRich(epub, null, refillRequest(splitRequest))
        ?: heldLayoutInstead(epub, held, splitRequest)
        ?: throw refillBlocked(epub.document?.name ?: epub.title)

/**
 * The rich text the library holds of this file without its body can not be read as text just now, but the file is held in its layout too: that title is
 * the one imported. One with its body is kept as it is; one without is given it ([HeldLayoutChoice]). Null when the library holds no layout of the file:
 * the import would then make a title of a new identity, which is [refillBlocked].
 */
private fun LocalTypedContentController.heldLayoutInstead(epub: EpubStagingInput, held: HeldTexts, splitRequest: LocalTextSplitRequest): PreparedTypedImport? {
    val intact = held.layouts.firstOrNull { !isMissingBody(it.key) }?.let { layout -> reusablePublication(layout.key) }
    return when {
        intact != null -> alreadyCommitted(intact, epub.syncContentBodies)
        held.layouts.isEmpty() -> null
        else -> try {
            stageEpub(epub, splitByChapters = true, keptUnsplit = epub.isInLibrary).also { releasePrepared(epub, splitRequest) }
        } catch (blocked: LocalEpubLayoutBlocked) {
            throw blocked.asRefusal()
        }
    }
}

/**
 * The rich text the library holds of this file without its body can not be read as text just now (the book is read in its layout when its working
 * files have no room): it is the version that is given its body, and no other title is made beside it. The book fails, with the reason
 * the import summary tells the user, and importing it again later (with room) refills the rich text.
 */
private fun refillBlocked(name: String) = LocalContentImportException(
    "“$name” can not be imported now: the library holds a rich text of it whose body is lost, and the book can not be read as text at this moment " +
        "(not enough room for its working files). Free some space and import it again.",
    reason = LocalImportFailureReason.INSUFFICIENT_STORAGE,
)

/** The request that gives a held rich text its body: it asks nothing and upgrades nothing, the plan is the one that title was stored with ([heldRichPlan]). */
private fun refillRequest(request: LocalTextSplitRequest) = LocalTextSplitRequest(
    ask = false,
    previousPlanTooLarge = request.previousPlanTooLarge,
    textCache = request.textCache,
    epubCache = request.epubCache,
    reuseHeld = request.reuseHeld,
)

/**
 * The one rule of a file held as the plain text of an earlier version whose body is lost ([HeldTexts.plain]) and as nothing else (no rich text, no EPUB layout, whatever
 * their bodies): it is refused, however the file is imported. Held beside another version, that one is imported by its own plan path and this text is left alone.
 */
private fun LocalTypedContentController.refuseWhenOnlyBodilessPlainText(held: HeldTexts, name: String) {
    // The file is held only as the plain text of an earlier version whose body is gone: it can not be given back, and importing the file anew would
    // make a second title beside the bodiless one: the book is refused, not upgraded or duplicated (docs/reports/0013 sections 9.K, 9.L).
    if (held.rich == null && held.layouts.isEmpty()) refuseBodilessPlainText(held.plain, name)
}

/**
 * Refuses the import of a file whose only title in the library is the plain text of an earlier version without its body ([plain]; nothing when it is
 * null or has its body): its body can not be made again, and an upgrade needs it. The user is told to remove that title first.
 */
private fun LocalTypedContentController.refuseBodilessPlainText(plain: Publication?, name: String) {
    if (plain == null || !isMissingBody(plain.key)) return
    throw LocalContentImportException(
        "“$name” can not be imported: the library holds the text of an earlier version of it whose body is lost and can not be restored.",
        reason = LocalImportFailureReason.HELD_BODY_MISSING,
    )
}

/** A batch keeps the layout of an EPUB the library holds in it (asking about the text would convert that title): neither asked nor made rich. */
private fun LocalTypedContentController.keepsHeldLayout(epub: EpubStagingInput, splitPlan: TextSplitPlan?, splitRequest: LocalTextSplitRequest): Boolean =
    splitRequest.reuseHeld && splitPlan == null && !splitRequest.upgrade &&
        probes.heldTexts(epub.digest, epub.isInLibrary, ::isMissingBody, layoutImportId = epub.fileImportId).layouts.isNotEmpty()

/** Whether the EPUB is read as rich text: when the import asks (or has a plan), or prefers it unasked, unless the user keeps the layout or a batch keeps the one it holds. */
private fun LocalTypedContentController.offersRichText(
    epub: EpubStagingInput,
    splitPlan: TextSplitPlan?,
    splitByDefault: Boolean,
    splitRequest: LocalTextSplitRequest,
): Boolean {
    if (!splitByDefault || splitRequest.keepEpubLayout || keepsHeldLayout(epub, splitPlan, splitRequest)) return false
    return splitRequest.ask || splitPlan != null || splitRequest.upgrade || splitRequest.preferRich
}

private fun LocalTypedContentController.prepareNewEpub(
    epub: EpubStagingInput,
    splitPlan: TextSplitPlan?,
    splitByDefault: Boolean,
    splitRequest: LocalTextSplitRequest,
): PreparedTypedImport {
    val offerText = offersRichText(epub, splitPlan, splitByDefault, splitRequest)
    // The user was asked about this large book and keeps its layout: it is published from what the question made of it, not hashed again.
    if (splitRequest.keepEpubLayout) {
        val cache = splitRequest.epubCache
        cache?.preparedLarge(epub.digest)?.let { large ->
            large.reads(epub.cancellationCheckpoint)
            epub.prepared = large
            // The book as text (the biggest thing held) is of no use to an import that keeps the layout.
            cache.releaseReading(epub.digest)
        }
    }
    val asRich = if (offerText) stageEpubAsRich(epub, splitPlan, splitRequest) else null
    if (asRich != null) return asRich
    return try {
        stageEpub(epub, splitByChapters = splitByDefault, keptUnsplit = epub.isInLibrary).also { releasePrepared(epub, splitRequest) }
    } catch (blocked: LocalEpubLayoutBlocked) {
        // An import nobody is asked about reaches the layout by default; a book that cannot be read in it is read as rich text when it can be.
        val rich = if (!offerText && splitByDefault) {
            val withoutQuestions = LocalTextSplitRequest(
                ask = false,
                previousPlanTooLarge = splitRequest.previousPlanTooLarge,
                textCache = splitRequest.textCache,
                keepEpubLayout = false,
                epubCache = splitRequest.epubCache,
                upgrade = splitRequest.upgrade,
            )
            stageEpubAsRich(epub, splitPlan, withoutQuestions)
        } else {
            null
        }
        rich ?: throw blocked.asRefusal()
    }
}

/**
 * Staged: what the question prepared of the file (the package graph of every entry) is not held through the commit (docs/architecture/0011
 * section 6.2); a later attempt reads the file again, as one after a rich staging does.
 */
private fun releasePrepared(epub: EpubStagingInput, splitRequest: LocalTextSplitRequest) {
    if (epub.prepared == null) return
    epub.prepared = null
    splitRequest.epubCache?.release(epub.digest)
}

/** The import of an EPUB into its layout was refused: [document] is more than the renderer opens. [asRefusal] is what the user is told. */
internal class LocalEpubLayoutBlocked(val name: String, val document: EpubOversizedDocument) :
    Exception("A document of the EPUB is over the size its layout shows")

internal fun LocalEpubLayoutBlocked.asRefusal(): LocalContentImportException =
    layoutBlockedException(name, document, reason = null)

/**
 * The refusal of an EPUB with a document too large to show in its layout, which says which document, how large it is and what the limit is
 * ([reason]: why rich text is not offered either, when it is known).
 */
internal fun layoutBlockedException(name: String, document: EpubOversizedDocument, reason: EpubLayoutRequirement?): LocalContentImportException {
    val rich = reason?.let { " and it cannot be read as rich text either ($it)" }.orEmpty()
    return LocalEpubDocumentTooLargeException(
        message = "“$name” cannot be imported: its document ${document.href} is ${document.byteSize} bytes, over the ${document.maximumBytes} bytes " +
            "the EPUB layout can show$rich.",
        documentName = name,
        href = document.href,
        byteSize = document.byteSize,
        maximumBytes = document.maximumBytes,
        richTextBlocked = reason != null,
    )
}

/**
 * An EPUB is refused because a page of it is more than the renderer opens ([maximumBytes]), and rich text is no way around it
 * ([richTextBlocked]); the numbers are for a message in the user's language ([LocalContentImportException.reason] is
 * [LocalImportFailureReason.FILE_TOO_LARGE]).
 */
public class LocalEpubDocumentTooLargeException(
    message: String,
    public val documentName: String,
    public val href: String,
    public val byteSize: Long,
    public val maximumBytes: Long,
    public val richTextBlocked: Boolean,
) : LocalContentImportException(message, null, LocalImportFailureReason.FILE_TOO_LARGE)

/**
 * Stages the rich text version of the EPUB [epub] (docs/architecture/0010 section 3.9): null when the book has to keep its
 * layout (it is then imported as an EPUB, after the user has been told why). The book is read once ([LocalEpubReadingCache]);
 * a rich text of the file the library holds is kept as it is; the plain text an earlier version made of it is
 * upgraded when the user says so ([LocalEpubUpgradeRequired]); the file the library holds as an EPUB is converted
 * ([LocalEpubRichConversionRequired]); otherwise it is cut by the plan the user confirmed (or the default one) and staged
 * under the rich import id of the file, so the same file cut the same way is the same title on every device.
 */
private fun LocalTypedContentController.stageEpubAsRich(
    epub: EpubStagingInput,
    splitPlan: TextSplitPlan?,
    splitRequest: LocalTextSplitRequest,
): PreparedTypedImport? {
    val cache = splitRequest.epubCache
    val name = epub.document?.name ?: epub.title
    // The versions the library holds of the file are resolved before the book is judged: a book that has to keep its layout is not offered it (and a second title
    // made beside the plain text of an earlier version) when that text is all the library holds of it.
    val held = probes.heldTexts(epub.digest, epub.isInLibrary, ::isMissingBody, layoutImportId = epub.fileImportId)
    refuseWhenOnlyBodilessPlainText(held, name)
    val probe = cache?.probe(epub.digest) { probes.probe(epub.source) } ?: probes.probe(epub.source)
    try {
        // What the probe prepared is read under the checkpoint of this attempt: the attempt that made it has ended.
        probe.reusable?.reads(epub.cancellationCheckpoint)
        val source = probe.analysis.richSource(epub.digest, probe.title, probe.plans) { checkpoint ->
            // The pictures of a large book are those of the archive the import has prepared, which is not read through again (what the probe
            // holds when they are asked for: a staging that let it go takes them before).
            probe.large?.let { it.service.picturesOf(it.prepared) } ?: probes.archivePictures(epub.reopened(checkpoint))
        }
        if (source == null) {
            val reason = (probe.analysis as EpubReadingAnalysis.LayoutRequired).reason
            // The book can only be read in its layout, and the renderer will not open a document of it: it is refused here, not imported unreadable.
            probe.layoutBlocker?.let { throw layoutBlockedException(name, it, reason) }
            // Staging it as an EPUB goes on from what the probe prepared.
            epub.prepared = probe.reusable
            // Told once why the book keeps its layout, unless the library holds it as an EPUB already, which is then kept.
            if (splitRequest.ask && held.layouts.isEmpty()) {
                throw LocalTextSplitChoiceRequired(layoutRequiredQuestion(name, reason))
            }
            return null
        }
        // The rich text of the file the library holds (cut by any plan) is kept as it is.
        val staged = held.rich?.let { prepareStoredTitle(it.key) } ?: stageRichBook(RichImport(epub, probe, source, name, held), splitPlan, splitRequest)
        // Staged: the bodies are published, and what is left is the metadata commit, which needs none of what the probe holds (the graph of the
        // package and the book as text, tens of megabytes for a book of thousands of chapters, in the heap the commit needs).
        cache?.release(epub.digest)
        return staged
    } finally {
        // An import that asks nothing keeps no probe from one attempt to the next: what it holds on disk goes now.
        if (cache == null) probe.close()
    }
}

/**
 * What staging the rich text of one EPUB import goes by: the file, what was learned of it, the book as text, the name it is asked
 * about by, and the text titles of it the library holds.
 */
private class RichImport(
    val epub: EpubStagingInput,
    val probe: EpubReadingProbe,
    val source: RichEpubSource,
    val name: String,
    val held: HeldTexts,
)

private fun LocalTypedContentController.stageRichBook(
    import: RichImport,
    splitPlan: TextSplitPlan?,
    splitRequest: LocalTextSplitRequest,
): PreparedTypedImport {
    // The rich text of this file the library holds without its body is refilled by the plan it was stored with, which nobody is asked about again.
    val heldPlan = if (splitPlan == null) heldRichPlan(import) else null
    // The plain text of an earlier version is offered an upgrade only when no rich text of the file is the one to be given its body: that one is refilled, not upgraded past.
    if (heldPlan == null) offerUpgrade(import, splitRequest)
    askForPlan(import, splitPlan ?: heldPlan, splitRequest)
    val epub = import.epub
    val source = import.source
    // A large book's rich text writes its pictures, the text and the layout of every chapter: the room for them is checked before the first.
    import.probe.large?.takeIf { epub.document != null }?.let { requireRoomForLargeRich(epub.title, it.prepared) }
    val plan = splitPlan ?: heldPlan ?: source.plans.defaultPlan
    // The rich text of an EPUB the library holds as an EPUB is that title, converted, not a second one. Not so when the rich text is itself
    // what is refilled (heldPlan: the library holds it without its body): that very publication gets its body, and the EPUB version beside it is
    // neither converted nor removed; both stay.
    if (heldPlan == null) {
        // The EPUB the library holds of the file, whatever plan it is cut by (a budget may have adjusted it), is the title this rich text converts.
        import.held.layouts.firstNotNullOfOrNull { it.localChapterUrl() }?.let { throw LocalEpubRichConversionRequired(it, plan, source) }
    }
    // A large book's pictures are taken of what the probe prepared, only those the book shows, and then what was prepared goes: the
    // package graph of every entry is not held while the chapters are written and committed (docs/architecture/0011 section 6.2).
    val publishing = import.probe.large?.let { large ->
        val hrefs = source.book.images.mapTo(HashSet()) { it.href }
        val pictures = large.service.picturesOf(large.prepared, hrefs)
        import.probe.releasePrepared()
        if (epub.prepared === large) epub.prepared = null
        source.withPictures { pictures }
    } ?: source
    return try {
        stageRich(publishing, plan, epub.syncContentBodies, epub.cancellationCheckpoint)
    } catch (tooLarge: TextSplitTooLargeException) {
        if (splitPlan != null) throw tooLarge
        // A book too large to hold is never one unit: its default plan is already one the library can store (the planner sees to it).
        check(!source.book.isLarge) { "The default chapter split of a large book does not fit the content store" }
        Log.warn("Local", tooLarge) { "The chapter split of a book does not fit the content store; importing it as one unit" }
        stageRich(source, source.singleChapterPlan, epub.syncContentBodies, epub.cancellationCheckpoint)
    }
}

/**
 * The plan of the rich text of this file that the library holds without its body, when it fits the book ([RichImport.held]: a metadata-only
 * restore brought it): importing the file again gives that very title its body, whatever plan the planner would choose now. Null when there
 * is no such title or its plan no longer fits.
 */
private fun LocalTypedContentController.heldRichPlan(import: RichImport): TextSplitPlan? {
    val acquisition = import.held.rich?.takeIf { isMissingBody(it.key) }?.acquisitions?.singleOrNull() ?: return null
    val stored = acquisition.splitPlanJson
    val plan = if (stored == null) import.source.singleChapterPlan else runCatching { TextSplitPlan.fromCanonicalJson(stored) }.getOrNull()
    return plan?.takeIfFits(import.source.book.text, import.epub.cancellationCheckpoint)
}

/**
 * The plain text an earlier version made of this file is only ever upgraded by the user's word, never by itself: the question
 * is asked first, and its answer ([LocalTextSplitRequest.upgrade]) makes the import an upgrade ([LocalEpubUpgradeRequired]).
 */
private fun LocalTypedContentController.offerUpgrade(import: RichImport, splitRequest: LocalTextSplitRequest) {
    // A plain text without its body (beside the rich text that is refilled, say) can not be upgraded: it is not offered.
    val plain = import.held.plain?.takeUnless { isMissingBody(it.key) } ?: return
    val held = plain.localChapterUrl() ?: return
    if (splitRequest.upgrade) throw LocalEpubUpgradeRequired(held, import.source)
    if (splitRequest.ask) throw LocalTextSplitChoiceRequired(upgradeQuestion(import.name, import.source.book.text.length))
}

/** The question for the chapters of the book, unless the user has answered it already (they gave [splitPlan]). */
private fun askForPlan(import: RichImport, splitPlan: TextSplitPlan?, splitRequest: LocalTextSplitRequest) {
    if (splitPlan == null && splitRequest.ask) {
        val question = import.source.question(import.name, splitRequest.previousPlanTooLarge, import.epub.cancellationCheckpoint)
        // A book with a document the renderer will not open is only offered as rich text: its layout would import and then not open.
        throw LocalTextSplitChoiceRequired(question.copy(offersEpubLayout = question.offersEpubLayout && import.probe.layoutBlocker == null))
    }
}

/**
 * [prepare] for the EPUB [source] already in the content store, cut into the chapters of its
 * navigation: the same archive, so the same blobs (the new title shares them with [source]). Throws
 * [LocalEpubNotSplittable] when the book has fewer than two chapters. The new publication keeps the title of [source].
 */
internal fun LocalTypedContentController.prepareEpubResplit(source: LocalStoredEpub, cancellationCheckpoint: () -> Unit = {}): PreparedTypedImport {
    cancellationCheckpoint()
    // The archive is read in parts from the store, verified once (docs/architecture/0011 stage S6): never held whole.
    val archive = storedEpubs.openArchive(source, cancellationCheckpoint)
    try {
        return stageEpub(
            EpubStagingInput(
                EpubProbeSource(
                    archive = archive.source,
                    digest = source.archiveDigest,
                    fileImportId = source.baseImportId,
                    title = source.title.take(MAX_LOCAL_TITLE_CHARS),
                    cancellationCheckpoint = cancellationCheckpoint,
                ),
                syncContentBodies = false,
            ),
            splitByChapters = true,
            keptUnsplit = null,
            requireSplit = true,
        )
    } finally {
        archive.close()
    }
}

/**
 * An EPUB larger than 64 MiB writes its archive and every entry expanded (docs/architecture/0011 stage S6): the
 * free disk is checked before the first byte, for a message that says what is missing. Not knowing the free space never refuses.
 */
internal fun LocalTypedContentController.requireRoomForLargeEpub(name: String, prepared: PreparedEpubAcquisition) {
    val directory = foundation.importScratch ?: return
    if (prepared.offlineBytes > legacyEpubBytes) {
        requireStorageForImport(name, prepared.offlineBytes, availableBytes(directory.path))
    }
}

/**
 * The rich text of a large EPUB writes its pictures, and the text and the layout of its chapters, beside what is on disk already (the archive is
 * not kept): at most every entry once more and its markup twice. Not knowing the free space never refuses.
 */
internal fun LocalTypedContentController.requireRoomForLargeRich(name: String, prepared: PreparedEpubAcquisition) {
    val directory = foundation.importScratch ?: return
    val needed = prepared.offlineBytes - prepared.archiveBytes + 2 * prepared.markupBytes
    requireStorageForImport(name, needed, availableBytes(directory.path))
}

/**
 * The EPUB the library holds of the file [input] without its body (a metadata-only backup was restored): the one with the lowest key of those the
 * library holds in its layout, as [heldEpubText] ranks the versions of a file. It is given its body exactly as it is held ([HeldLayoutChoice]: the plan
 * its publication stores, which may be one adjusted to fit the store, not the one the navigation gives now), so whether [input] is imported cut
 * by chapters or not does not make a second title beside it. Null when the library holds no such title.
 */
internal fun LocalTypedContentController.heldLayoutChoice(input: EpubStagingInput): HeldLayoutChoice? {
    val missing = probes.heldTexts(input.digest, input.isInLibrary, ::isMissingBody, layoutImportId = input.fileImportId).layouts
        .firstOrNull { isMissingBody(it.key) } ?: return null
    // The one unit of an earlier version has no plan; any other version is cut by the plan it stores.
    val split = missing.key != publicationKeyFor(input.fileImportId)
    val plan = if (split) {
        missing.acquisitions.singleOrNull()?.splitPlanJson?.let { json -> runCatching { EpubSplitPlan.fromCanonicalJson(json) }.getOrNull() }
    } else {
        null
    }
    return HeldLayoutChoice(missing.key, split, plan)
}

/** The version of an EPUB the library holds in its layout without its body: whether it is cut by chapters and the plan it is stored with. */
internal class HeldLayoutChoice(val key: PublicationKey, val split: Boolean, val plan: EpubSplitPlan?)

/**
 * A book the renderer cannot open a document of is not imported to be read in its layout (a book read back from the content store, cut again,
 * is not judged again); and the room for a large one is checked before its first byte.
 */
internal fun LocalTypedContentController.requireOpenable(
    service: EpubAcquisitionService,
    prepared: PreparedEpubAcquisition,
    input: EpubStagingInput,
    name: String,
) {
    service.layoutBlocker(prepared)?.let { throw LocalEpubLayoutBlocked(name, it) }
    requireRoomForLargeEpub(input.title, prepared)
}

/** The service that parses, hashes and publishes the EPUBs of this controller, with the size of book it reads as text ([legacyEpubBytes]). */
internal fun LocalTypedContentController.epubService(): EpubAcquisitionService = EpubAcquisitionService(
    blobStore = foundation.blobStore,
    archiveExtractor = requireNotNull(epubArchiveExtractor) { "EPUB import is unavailable on this platform" },
    policy = EpubAcquisitionPolicy(legacyBodyBytes = legacyEpubBytes),
    splitBudget = epubSplitBudget,
)
