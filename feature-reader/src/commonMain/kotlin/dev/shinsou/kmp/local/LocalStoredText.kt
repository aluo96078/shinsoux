package dev.shinsou.kmp.local

import dev.shinsou.kmp.content.acquisition.LocalContentFormat
import dev.shinsou.kmp.content.acquisition.SourceTextEncoding
import dev.shinsou.kmp.content.acquisition.TextSplitPlan
import dev.shinsou.kmp.content.acquisition.TextSplitPlanSource
import dev.shinsou.kmp.crypto.Sha256
import dev.shinsou.kmp.domain.content.ContentRepresentation
import dev.shinsou.kmp.domain.model.PublicationKey
import dev.shinsou.kmp.domain.model.ReadingScope
import dev.shinsou.kmp.domain.model.UnitKey

/**
 * The text of a stored local TXT as its units hold it, read back for a new cut
 * ([LocalStoredTexts.read]). [text] is the canonical text: the unit texts of
 * [units] joined in reading order, which is checked against the stored [plan] when it is read.
 *
 * A text of an ordinary size is a [String]. A text too large to hold (docs/architecture/0011 stage S5b) is a
 * [dev.shinsou.kmp.content.acquisition.PagedText] on a scratch file, made by streaming the units in order; [isLarge] says which,
 * and [close] deletes the scratch file (nothing for a string).
 */
@Suppress("LongParameterList") // What a stored text is made of, set once where it is read.
internal class LocalStoredText(
    val publicationKey: PublicationKey,
    val title: String,
    val text: CharSequence,
    val sourceEncoding: SourceTextEncoding,
    /** The units in reading order, each with the part of [text] it holds. */
    val units: List<LocalStoredTextUnit>,
    /** The plan the units were cut by; null for the single unit of an unsplit title. */
    val plan: TextSplitPlan?,
    /** SHA-256 of the canonical UTF-8 of [text] when it was hashed as it was streamed; null for a string, which is hashed when asked. */
    private val streamedSha256Hex: String? = null,
    private val release: () -> Unit = {},
) : AutoCloseable {
    /**
     * The title the chapters of this text are found under when it is cut again ([dev.shinsou.kmp.content.acquisition.TextOutlineOptions.titleHint]):
     * the one its plan was made under ([TextSplitPlan.titleHint]), never what the title is called now; the stored title for a plan an earlier version
     * made without one, and for a text with no plan (then the title is the one the import gave it).
     */
    val detectionTitle: String get() = plan?.titleHint ?: title

    /** Whether [text] is on disk and not a string. */
    val isLarge: Boolean get() = text !is String

    /** [text] as a string; a text on disk is not one ([LocalContentUnavailableException]), the callers that need one are those of small texts. */
    val inMemoryText: String get() = text as? String ?: throw LocalContentUnavailableException("This text is too large for this action.")

    /** SHA-256 of the canonical UTF-8 of [text]: [dev.shinsou.kmp.crypto.Sha256.hex] of the whole, however it was read. */
    val canonicalSha256Hex: String by lazy { streamedSha256Hex ?: Sha256.hex(inMemoryText.encodeToByteArray()) }

    /** The import id the text is made under ([baseImportIdOfText]), the same for a string and for the stream of the same text. */
    val baseImportId: String get() = baseImportIdOfTextDigest(canonicalSha256Hex)

    override fun close() {
        release()
    }

    /** The plan [units] stand for: the stored one, or the one chapter of an unsplit title. */
    val currentPlan: TextSplitPlan get() = plan ?: TextSplitPlan(
        detectorVersion = 0,
        chapters = listOf(
            dev.shinsou.kmp.content.acquisition.TextSplitChapter(
                startUtf16 = 0,
                title = "",
                kind = dev.shinsou.kmp.content.acquisition.TextSplitChapterKind.LEADING,
            ),
        ),
    )
}

/** One unit of a [LocalStoredText]: its chapter URL, its reading scope and where its text lies in the whole. */
internal class LocalStoredTextUnit(
    val chapterUrl: String,
    val unitKey: UnitKey,
    val scope: ReadingScope,
    val startUtf16: Int,
    val endUtf16: Int,
    val representation: ContentRepresentation.PlainText,
)

/**
 * The import id a TXT read back from the store is made under: the digest of its canonical text, in
 * the form the import id of a UTF-8 file has. For a file that was valid UTF-8 with LF line endings
 * this is the id its import has, so the same file cut the same way is the same publication on
 * another device; for another file it is a stable id of its text.
 */
internal fun baseImportIdOfText(text: String): String = baseImportIdOfTextDigest(Sha256.hex(text.encodeToByteArray()))

/** [baseImportIdOfText] of a text known by the SHA-256 of its canonical UTF-8, as a text too large to hold is. */
internal fun baseImportIdOfTextDigest(canonicalSha256Hex: String): String =
    "local-${LocalContentFormat.PLAIN_TEXT.name.lowercase()}:sha256:$canonicalSha256Hex"

/** Whether [other] has the chapters (starts, titles, kinds, volumes) of this plan; the detector's flags do not count. */
internal fun TextSplitPlan.sameChaptersAs(other: TextSplitPlan): Boolean =
    chapters.size == 1 && other.chapters.size == 1 || chapters == other.chapters

/**
 * What the outline of a local TXT says: [chapterCount] units, and the detector of its plan (null without a plan) and where
 * the plan's chapters come from ([planSource], docs/architecture/0010 section 3.8; null without a plan).
 */
internal class LocalTextOutlineInfo(
    val chapterCount: Int,
    val planDetectorVersion: Int?,
    val planUserAdjusted: Boolean,
    val planSource: TextSplitPlanSource? = null,
)

/**
 * Checks that units of [unitLengths] (in reading order) are the chapters of [plan]: the first starts
 * at 0 and each next one where the plan says, with no empty unit; an unsplit title (no plan) is
 * one unit. Throws [LocalContentUnavailableException] otherwise.
 */
internal fun requireUnitsMatchPlan(plan: TextSplitPlan?, unitLengths: List<Int>) {
    val matches = if (plan == null) {
        unitLengths.size == 1
    } else {
        var start = 0
        plan.chapters.size == unitLengths.size && unitLengths.indices.all { index ->
            (plan.chapters[index].startUtf16 == start && unitLengths[index] > 0).also { start += unitLengths[index] }
        }
    }
    if (!matches) throw LocalContentUnavailableException("The stored chapters do not match their split.")
}
