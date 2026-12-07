package dev.shinsou.kmp.local

import dev.shinsou.kmp.content.acquisition.SyncedLocalSource
import dev.shinsou.kmp.content.acquisition.TextSplitPlan
import dev.shinsou.kmp.content.acquisition.isLargeTextPlanVersion
import dev.shinsou.kmp.content.acquisition.largeTextSplit

/*
 * A text another device of the account holds and this one does not (docs/architecture/0011 section 8.7): sync tells how the book was made there (the
 * title its chapters were found under, its plan), and importing the file here, under any name, then makes that very publication, with the chapter
 * and reading identities it has there, so that what sync parked for it ("local_content_missing") finds it.
 */

/**
 * What the sync of the account says about the text of [input], as the choice its import goes on with: the plan another device holds for this
 * file ([HeldTextChoice.stored], found under the file's own base id), or that the file is there one unsplit unit ([HeldTextChoice.unsplitKept]);
 * null when no device says anything about it. Only asked when this device holds no title of the file itself.
 */
internal fun LocalTypedContentController.syncedTextChoice(
    input: LocalTypedContentController.StagingInput,
    text: String,
): HeldTextChoice? {
    val sources = syncedSources()
    val unsplitHere = sources.any { it.unsplit && it.publicationKey == publicationKeyFor(input.fileImportId) }
    val search = SyncedPlanSearch(sources, listOf(input.fileImportId, baseImportIdOfText(text)).distinct(), large = false, text = text, input.cancellationCheckpoint)
    return when {
        sources.isEmpty() -> null
        unsplitHere -> HeldTextChoice(null, unsplitKept = true)
        else -> search.find(this) { hint -> defaultSplitPlanner(text, hint ?: input.title, input.cancellationCheckpoint) }
            ?.let { HeldTextChoice(it, unsplitKept = false) }
    }
}

/** [syncedTextChoice] for a text too large to hold: its plan as another device holds it, found under the file's base id. */
internal fun LocalTypedContentController.syncedLargePlan(
    large: LargeResolvedText,
    cancellationCheckpoint: () -> Unit,
): StoredTextPlan? {
    val sources = syncedSources()
    if (sources.isEmpty()) return null
    val bases = listOf(large.stableImportId, baseImportIdOfTextDigest(large.text.canonicalSha256Hex)).distinct()
    return SyncedPlanSearch(sources, bases, large = true, text = large.text.text, cancellationCheckpoint).find(this) { hint ->
        largeTextSplit(large.text.text, cancellationCheckpoint, hint).plan
    }
}

/** What a search of the other devices' sources for the plan of a text needs: the sources, the base ids the file may be known under, and the text. */
private class SyncedPlanSearch(
    val sources: List<SyncedLocalSource>,
    val bases: List<String>,
    val large: Boolean,
    val text: CharSequence,
    val cancellationCheckpoint: () -> Unit,
) {
    fun find(controller: LocalTypedContentController, recompute: (hint: String?) -> TextSplitPlan?): StoredTextPlan? =
        sources.filter { it.planDigest != null }.sortedBy { it.publicationKey.value }.firstNotNullOfOrNull { source ->
            val plan = source.plannedBy(text, cancellationCheckpoint, largeText = large, recompute = recompute)
                ?.takeIf { isLargeTextPlanVersion(it.detectorVersion) == large && (large || it.chapters.size >= 2) }
            val suffix = plan?.let { if (large) it.largeImportId("") else it.splitImportId("") }
            val base = suffix?.let { bases.firstOrNull { base -> controller.publicationKeyFor(base + suffix) == source.publicationKey } }
            if (plan != null && base != null) StoredTextPlan(plan, base, source.publicationKey) else null
        }
}
