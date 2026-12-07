package dev.shinsou.kmp.content.acquisition

import kotlin.math.exp
import kotlin.math.min

/**
 * What is known about one heading candidate. Every feature is cheap to compute in one pass over
 * the text; the scorer turns them into a confidence.
 */
internal data class TextOutlineFeatures(
    val kind: TextOutlineHeadingKind,
    val blankBefore: Boolean,
    val blankAfter: Boolean,
    val lengthChars: Int,
    /** The title ends like a sentence: `。`, `.`, or a dangling `，` / `；`. */
    val endsWithStrongPunctuation: Boolean,
    /** The title ends with `！`, `？`, `…` or a closing quote, which real titles also do. */
    val endsWithMildPunctuation: Boolean,
    /** How many commas the title after the number has; a title may have one, a sentence has several. */
    val tailCommas: Int,
    /** The title follows the unit with no separator (`第十二話再會`). */
    val directTitle: Boolean,
    /** The candidate's number cluster (headings of one shape) counts up regularly. */
    val clusterRegular: Boolean,
    val clusterSize: Int,
    /** -1..1: how well the number follows the previous accepted heading of the same level. */
    val continuity: Double,
)

/**
 * A hand-weighted logistic model over [TextOutlineFeatures]. The weights are in one table so that
 * a later version can learn them; the output is a confidence in 0..1.
 */
internal class TextOutlineScorer {
    fun confidence(features: TextOutlineFeatures): Double {
        var z = BIAS + kindWeight(features.kind)
        if (features.blankBefore) z += BLANK_BEFORE
        if (features.blankAfter) z += BLANK_AFTER
        z -= min(LENGTH_PENALTY_CAP, (features.lengthChars - SHORT_LINE_CHARS).coerceAtLeast(0) * LENGTH_PENALTY_PER_CHAR)
        z += when {
            features.endsWithStrongPunctuation -> SENTENCE_PUNCTUATION
            // An exclamation ending a title with several commas reads as speech, not as a title.
            features.endsWithMildPunctuation && features.tailCommas >= MILD_END_COMMAS -> SENTENCE_PUNCTUATION
            features.endsWithMildPunctuation -> MILD_PUNCTUATION
            else -> 0.0
        }
        z -= min(features.tailCommas, COMMA_CAP) * COMMA_PENALTY
        if (features.directTitle) z += DIRECT_TITLE
        if (features.clusterRegular) {
            z += REGULAR_CLUSTER + min(features.clusterSize, CLUSTER_SIZE_CAP) * CLUSTER_SIZE_PER_MEMBER
        }
        z += if (features.continuity < 0.0) {
            features.continuity * CONTINUITY_BREAK
        } else {
            features.continuity * CONTINUITY_FOLLOW
        }
        return 1.0 / (1.0 + exp(-z))
    }

    private fun kindWeight(kind: TextOutlineHeadingKind): Double = when (kind) {
        TextOutlineHeadingKind.CJK_NUMBERED -> KIND_CJK_NUMBERED
        TextOutlineHeadingKind.KOREAN -> KIND_KOREAN
        TextOutlineHeadingKind.LATIN -> KIND_LATIN
        TextOutlineHeadingKind.MARKDOWN -> KIND_MARKDOWN
        TextOutlineHeadingKind.SPECIAL -> KIND_SPECIAL
        TextOutlineHeadingKind.BARE_NUMBER -> KIND_BARE_NUMBER
    }

    private companion object {
        const val BIAS: Double = -1.0
        const val KIND_CJK_NUMBERED: Double = 2.2
        const val KIND_KOREAN: Double = 2.0
        const val KIND_LATIN: Double = 1.8
        const val KIND_MARKDOWN: Double = 2.0
        const val KIND_SPECIAL: Double = 1.6
        const val KIND_BARE_NUMBER: Double = 0.5
        const val BLANK_BEFORE: Double = 0.5
        const val BLANK_AFTER: Double = 0.4
        const val SHORT_LINE_CHARS: Int = 24
        const val LENGTH_PENALTY_PER_CHAR: Double = 0.05
        const val LENGTH_PENALTY_CAP: Double = 3.0
        const val SENTENCE_PUNCTUATION: Double = -3.0
        const val MILD_PUNCTUATION: Double = -1.0
        const val MILD_END_COMMAS: Int = 2
        const val DIRECT_TITLE: Double = -0.8
        const val COMMA_PENALTY: Double = 0.9
        const val COMMA_CAP: Int = 3
        const val REGULAR_CLUSTER: Double = 1.2
        const val CLUSTER_SIZE_PER_MEMBER: Double = 0.05
        const val CLUSTER_SIZE_CAP: Int = 20
        const val CONTINUITY_FOLLOW: Double = 1.2
        const val CONTINUITY_BREAK: Double = 2.0
    }
}
