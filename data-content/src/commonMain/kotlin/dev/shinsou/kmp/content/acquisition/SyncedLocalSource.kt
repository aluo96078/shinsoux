package dev.shinsou.kmp.content.acquisition

import dev.shinsou.kmp.domain.model.PublicationKey

/**
 * What another device of the account says about how a local text it holds was made (docs/architecture/0011 section 8.7): the publication
 * the book is there ([publicationKey]), the title its chapters were found under ([titleHint]), and the cut it has, as the canonical JSON of
 * its plan ([planJson], when it is small enough to travel) and the digest of it ([planDigest]). A book that was not split has no plan
 * ([planDigest] null): the file is that one publication, kept as one unit.
 *
 * A device that has not the file yet holds this as a promise: importing the file, under any name, makes the publication that is
 * named here instead of one of its own ([plannedBy]).
 */
public class SyncedLocalSource(
    public val publicationKey: PublicationKey,
    public val titleHint: String?,
    public val planJson: String?,
    public val planDigest: String?,
) {
    /** The plan the other device sent in full, when it is one and its digest is the one that was sent. */
    public val sentPlan: TextSplitPlan? by lazy {
        planJson?.let { json -> runCatching { TextSplitPlan.fromCanonicalJson(json) }.getOrNull() }
            ?.takeIf { plan -> planDigest == null || plan.digest() == planDigest }
    }

    /** Whether the book was not split there. */
    public val unsplit: Boolean get() = planDigest == null && planJson == null

    /**
     * The plan this source makes of [text], or null when it cannot be made the same: the plan that was sent when it cuts [text], else the plan
     * [recompute] finds under the title hint (a book whose plan was too large to travel), when it has the digest that was sent. A cut the user
     * adjusted, or one an older detector made, cannot be found again this way, and then the file is imported as it would be without sync.
     */
    public fun plannedBy(
        text: CharSequence,
        cancellationCheckpoint: () -> Unit,
        largeText: Boolean = false,
        recompute: (hint: String?) -> TextSplitPlan?,
    ): TextSplitPlan? {
        val digest = planDigest
        val sent = sentPlan?.takeIf { plan -> plan.digest() == digest }?.takeIfFits(text, cancellationCheckpoint)
            // A plan another device sent is not trusted for the size of its chapters: for a large text, one that makes a chapter the reader cannot hold is
            // not used (and is found out here, by counting the bytes of each chapter a block at a time, before any chapter is read into memory).
            ?.takeIf { plan -> !largeText || plan.chaptersFitTheLargeTextLimit(text, cancellationCheckpoint) }
        return when {
            digest == null -> null
            sent != null -> sent
            else -> recompute(titleHint)?.takeIf { plan -> plan.digest() == digest }
        }
    }

    private fun TextSplitPlan.chaptersFitTheLargeTextLimit(text: CharSequence, cancellationCheckpoint: () -> Unit): Boolean =
        chapters.indices.all { index ->
            val start = chapters[index].startUtf16
            val end = chapters.getOrNull(index + 1)?.startUtf16 ?: text.length
            end >= start && utf8BytesOf(text, start, end, cancellationCheckpoint) <= LargeTextRules.MAX_CHAPTER_UTF8_BYTES
        }

    private fun TextSplitPlan.takeIfFits(text: CharSequence, cancellationCheckpoint: () -> Unit): TextSplitPlan? =
        try {
            validateAgainst(text, cancellationCheckpoint = cancellationCheckpoint)
            this
        } catch (_: IllegalArgumentException) {
            null
        }
}
