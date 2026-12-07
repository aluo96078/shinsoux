package dev.shinsou.kmp.local

import dev.shinsou.kmp.content.acquisition.SyncedLocalSource
import dev.shinsou.kmp.content.acquisition.TextOutlineOptions
import dev.shinsou.kmp.content.acquisition.TextSplitPlan
import dev.shinsou.kmp.content.acquisition.TextSplitTooLargeException
import dev.shinsou.kmp.content.acquisition.detectTextOutline
import dev.shinsou.kmp.contract.LocalTextSplitQuestion
import dev.shinsou.kmp.crypto.Sha256
import dev.shinsou.kmp.domain.model.PublicationKey
import dev.shinsou.kmp.logging.Log

/*
 * How a decoded text is cut into chapters when its import asks for the default split (docs/architecture/0009 section 3.5):
 * part of [LocalTypedContentController], kept apart so that the class stays a size that can be read.
 */

/**
 * The titles of the file of [input] the library holds, the unsplit one and the split ones (a title that left the library is not one to go back to,
 * with its body or without: a restore of a metadata-only backup brought it without), ranked together, not the one before the other: a title without
 * its body comes first, since importing the file again is what gives it back; of two without, the lowest key; with none missing, the unsplit title
 * is kept as it was before (the exact file's, never the normalised text's, which is another source). A readable unsplit title therefore does not
 * hide a split title of the same file that is missing its body, nor the other way round.
 */
internal fun LocalTypedContentController.heldTextChoice(
    input: LocalTypedContentController.StagingInput,
    text: String,
): HeldTextChoice {
    val unsplit = foundation.publications.findOutline(publicationKeyFor(input.fileImportId))
        ?.takeIf { publication -> publication.localChapterUrl()?.let(input.isInLibrary) ?: true }
    val split = textResolver.storedSplitPlan(
        // The file as it is (its digest and encoding) before its normalised text: files that differ in line endings only are two books.
        baseImportIds = { listOf(input.fileImportId, baseImportIdOfText(text)).distinct() },
        large = false,
        isInLibrary = input.isInLibrary,
        lacksBody = ::isMissingBody,
    )?.takeIf { it.plan.takeIfFits(text, input.cancellationCheckpoint) != null }
    val held = when {
        unsplit == null -> HeldTextChoice(split, unsplitKept = false)
        split == null || split.baseImportId != input.fileImportId -> HeldTextChoice(null, unsplitKept = true)
        splitOutranksUnsplit(split.key, unsplit.key) -> HeldTextChoice(split, unsplitKept = false)
        else -> HeldTextChoice(null, unsplitKept = true)
    }
    // A file this device holds no title of is the book another device of the account made of it, when sync says so (docs/architecture/0011 section 8.7).
    return if (held.stored == null && !held.unsplitKept) syncedTextChoice(input, text) ?: held else held
}

/** The ranking of two titles of one source ([heldTextChoice]): the one without its body first, then the lowest key; with both readable, the unsplit one. */
internal fun LocalTypedContentController.splitOutranksUnsplit(splitKey: PublicationKey, unsplitKey: PublicationKey): Boolean {
    val splitMissing = isMissingBody(splitKey)
    val unsplitMissing = isMissingBody(unsplitKey)
    return when {
        splitMissing != unsplitMissing -> splitMissing
        splitMissing -> splitKey.value < unsplitKey.value
        else -> false
    }
}

/**
 * The plan a text is cut by when the caller gave none: its detected chapters. Null (one unit)
 * when it has fewer than two chapters, or when the file is in the content store already without
 * a split, which is then kept as it is.
 */
private fun LocalTypedContentController.defaultSplitPlan(
    text: String,
    title: String,
    held: HeldTextChoice,
    cancellationCheckpoint: () -> Unit,
): TextSplitPlan? {
    if (held.unsplitKept) return null
    return defaultSplitPlanner(text, title, cancellationCheckpoint).takeIf { it.chapters.size >= 2 }
}

/**
 * Stages [input] cut by the plan the library holds for its file ([storedPlanFor]), or else the plan its [text] gives by
 * default, or asks about it ([LocalTextSplitChoiceRequired]) when [request] says so and there is a split to ask about; the
 * question of a file the library holds offers the plan it was stored with as the default.
 */
internal fun LocalTypedContentController.stageBySplitDefault(
    input: LocalTypedContentController.StagingInput,
    text: String,
    request: LocalTextSplitRequest,
): PreparedTypedImport {
    val held = heldTextChoice(input, text)
    val stored = held.stored
    // A batch does not ask about a text the library holds: its stored plan is imported as it is.
    if (request.ask && !(request.reuseHeld && stored != null)) {
        splitQuestion(requireNotNull(input.document).name, text, input, request, held)
            ?.let { throw LocalTextSplitChoiceRequired(it, heldTextState(heldTextFileOf(input, text), held.stored, held.unsplitKept)) }
        return stage(input, null)
    }
    // The plan found for the file is staged under the id it was found with: the title is not looked for a second time.
    val defaultPlan = stored?.plan ?: defaultSplitPlan(text, input.title, held, input.cancellationCheckpoint)
    return try {
        stage(input, defaultPlan, stored?.baseImportId)
    } catch (tooLarge: TextSplitTooLargeException) {
        Log.warn("Local", tooLarge) { "The chapter split of a text does not fit the content store; importing it as one unit" }
        stage(input, null)
    }
}

/**
 * What to ask the user about the default split of [text]; null when there is nothing to ask:
 * the file is in the content store already (it is kept as it is), or it has fewer than two chapters.
 */
private fun LocalTypedContentController.splitQuestion(
    documentName: String,
    text: String,
    input: LocalTypedContentController.StagingInput,
    request: LocalTextSplitRequest,
    held: HeldTextChoice,
): LocalTextSplitQuestion? {
    val cancellationCheckpoint = input.cancellationCheckpoint
    val stored = held.stored
    if (held.unsplitKept) return null
    // The outline shown is found under the title the held plan was made under, not the name of the file imported now (a plan an earlier version made without one: the name).
    val hint = stored?.plan?.titleHint ?: input.title
    val outline = detectTextOutline(text, TextOutlineOptions(titleHint = hint), cancellationCheckpoint)
    val plan = stored?.plan ?: TextSplitPlan.fromOutline(outline, text, titleHint = hint).takeIf { it.chapters.size >= 2 }
    return plan?.let {
        buildTextSplitQuestion(documentName, text, DetectedSplit(outline, it, stored = stored != null), request.previousPlanTooLarge, cancellationCheckpoint)
    }
}

/** This plan when it cuts [text] (every chapter starts on a line of it); null when it does not. A cancellation passes through. */
internal fun TextSplitPlan.takeIfFits(text: CharSequence, cancellationCheckpoint: () -> Unit): TextSplitPlan? =
    try {
        validateAgainst(text, cancellationCheckpoint = cancellationCheckpoint)
        this
    } catch (expected: IllegalArgumentException) {
        null
    }

/**
 * What the library holds of a text file as far as its import is decided by it, for the answer to a question about its split to be checked against
 * ([LocalTextSplitAnswerStale]): everything the choice of [stored] / [unsplitKept] was made from, so that a change of any of it while the user answered
 * is seen, not only a change of the choice itself. That is every title of the file ([HeldTextFile.baseImportIds]), under every plan it is stored with
 * (the plan is in its key), whether it is in the library and whether it has its body; the reading the import goes on with and the titles of other readings
 * it replaces; the plan chosen (in full); and what the account's other devices say about the text (a plan the title of this device hides is a plan too).
 * Stable: the lists are sorted, and the same library gives the same string whenever it is asked.
 */
internal fun LocalTypedContentController.heldTextState(file: HeldTextFile, stored: StoredTextPlan?, unsplitKept: Boolean): String {
    val print = Fingerprint()
        .field(stored?.key?.value).field(stored?.baseImportId).field(stored?.plan?.digest()).field(unsplitKept.toString())
        .field(file.stableImportId)
        .list(file.supersededChapterUrls.sorted())
        .field(textResolver.describeHeld(file.baseImportIds, file.isInLibrary, ::isMissingBody))
    // Whatever of a source the plan found for the file is made from: the plan sent (in full), its digest, the title hint the chapters are found under, whether the book is unsplit there.
    relatedSyncedSources(file).sortedBy { it.publicationKey.value }.forEach { source ->
        print.field(source.publicationKey.value).field(source.planDigest).field(source.unsplit.toString()).field(source.titleHint)
            .field(source.planJson?.let { json -> Sha256.hex(json.encodeToByteArray()) })
    }
    return "text:" + Sha256.hex(print.toString().encodeToByteArray())
}

/**
 * What a state is hashed from, written so that two different states can not read alike: a field that is absent is not the text "null" (it is marked
 * as absent), and every present one has its length before it, so no field's text can run into the next.
 */
private class Fingerprint {
    private val out = StringBuilder()

    fun field(value: String?): Fingerprint = apply {
        if (value == null) out.append("-;") else out.append('+').append(value.length).append(':').append(value).append(';')
    }

    fun list(values: List<String>): Fingerprint = apply {
        out.append('[').append(values.size).append(']')
        values.forEach { field(it) }
    }

    override fun toString(): String = out.toString()
}

/**
 * What the account's other devices say about this file, and only that: the sources whose publication is one the file is held as (its base ids, unsplit or
 * cut by the plan the source names). Another device's news about other books changes nothing about this one, however often it comes.
 */
private fun LocalTypedContentController.relatedSyncedSources(file: HeldTextFile): List<SyncedLocalSource> =
    syncedSources().filter { source ->
        file.baseImportIds.any { base ->
            publicationKeyFor(base) == source.publicationKey ||
                source.planDigest?.let { digest -> publicationKeyFor(base + SPLIT_ID_MARKER + digest) == source.publicationKey } == true
        }
    }

/** What a plan adds to the import id of its file ([dev.shinsou.kmp.content.acquisition.TextSplitPlan.splitImportId]); a source of another device only has the digest of the plan it is cut by. */
private const val SPLIT_ID_MARKER = "#split-v1:"

/** The file of a text import as its state ([heldTextState]) is made of it: the ids it is held under, the reading chosen and the titles of other readings it replaces. */
internal class HeldTextFile(
    val baseImportIds: List<String>,
    val isInLibrary: (chapterUrl: String) -> Boolean,
    val stableImportId: String,
    val supersededChapterUrls: List<String>,
)

/** The [HeldTextFile] of [input] read as [text]. */
internal fun heldTextFileOf(input: LocalTypedContentController.StagingInput, text: String): HeldTextFile {
    val resolved = checkNotNull(input.resolvedText) { "A text import has its text resolved" }
    return HeldTextFile(
        // The ids the file is held under in every reading it has, not only the one this import goes on with: a title of another reading is a title to replace.
        baseImportIds = (listOf(input.fileImportId, baseImportIdOfText(text)) + resolved.relatedBaseImportIds).distinct(),
        isInLibrary = input.isInLibrary,
        stableImportId = resolved.stableImportId,
        supersededChapterUrls = resolved.supersededChapterUrls,
    )
}

/**
 * The user answered the question of [input] with [splitPlan], and the lock was let go while they did: what the library holds of the file is looked at
 * again, and an answer given against another state is [LocalTextSplitAnswerStale] (an import with no answer to check, [LocalTextSplitRequest.answeredAgainst], passes).
 */
internal fun LocalTypedContentController.requireAnswerStillHolds(
    input: LocalTypedContentController.StagingInput,
    text: String,
    splitPlan: TextSplitPlan?,
    request: LocalTextSplitRequest,
) {
    val answeredAgainst = request.answeredAgainst ?: return
    if (splitPlan == null) return
    val held = heldTextChoice(input, text)
    if (heldTextState(heldTextFileOf(input, text), held.stored, held.unsplitKept) != answeredAgainst) throw LocalTextSplitAnswerStale()
}
