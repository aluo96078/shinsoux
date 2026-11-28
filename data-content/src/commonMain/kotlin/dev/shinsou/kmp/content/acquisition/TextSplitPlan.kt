package dev.shinsou.kmp.content.acquisition

import dev.shinsou.kmp.crypto.Sha256
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** What a [TextSplitChapter] is, which tells a reader how to name it when its title is blank. */
@Serializable
public enum class TextSplitChapterKind {
    /** A recognized chapter (or volume) heading line starts it; its title is the heading. */
    HEADING,

    /** The text before the first heading; the title is blank. */
    LEADING,

    /** A section cut by size because the text has no headings; the title is blank. */
    PART,
}

/**
 * Where the chapters of a [TextSplitPlan] come from (docs/architecture/0010 section 3.8). The text outline detector
 * cuts TXT and plain-text books; a rich EPUB is cut by its navigation, by its heading elements, or, failing both, by
 * the detector too.
 */
@Serializable
public enum class TextSplitPlanSource {
    /** The text outline detector ([detectTextOutline]); what every plan of a TXT or a plain-text EPUB is. */
    DETECTOR,

    /** The EPUB navigation (nav document, else NCX) resolved to places of the rich text. */
    NAVIGATION,

    /** The highest level of `h1` to `h3` that cuts the rich text into chapters of a fair size. */
    HEADINGS,
}

/**
 * One chapter of a [TextSplitPlan]: the text from [startUtf16] up to the next chapter's start (the
 * end of the text for the last one), heading line included.
 *
 * [title] may be blank only for [TextSplitChapterKind.LEADING] and [TextSplitChapterKind.PART]
 * chapters: data-content holds no localized strings, so naming those is up to the UI.
 * [partNumber] is the 1-based number of a PART chapter and null for the others. [volumeTitle] is the
 * title of the volume the chapter belongs to, when the text has volumes.
 */
@Serializable
public data class TextSplitChapter(
    val startUtf16: Int,
    val title: String,
    val kind: TextSplitChapterKind,
    val partNumber: Int? = null,
    val volumeTitle: String? = null,
) {
    init {
        require(startUtf16 >= 0) { "Split chapter start must be non-negative" }
        require(title.length <= MAX_SPLIT_TITLE_CHARS && title.none(Char::isISOControl)) {
            "Split chapter title must be bounded and printable"
        }
        require(title.isNotBlank() || kind != TextSplitChapterKind.HEADING) {
            "A heading chapter needs a title"
        }
        require((kind == TextSplitChapterKind.PART) == (partNumber != null)) {
            "Only a part chapter has a part number, and it must have one"
        }
        require(partNumber == null || partNumber >= 1) { "Split chapter part number is 1-based" }
        require(
            volumeTitle == null ||
                (volumeTitle.isNotBlank() && volumeTitle.length <= MAX_SPLIT_TITLE_CHARS && volumeTitle.none(Char::isISOControl)),
        ) { "Split chapter volume title must be non-blank, bounded and printable" }
    }
}

/**
 * How a text is cut into chapters, as a value that can be adjusted by the user, stored and compared
 * (docs/architecture/0009 section 3.1). [chapters] are in ascending order, the first starting at 0;
 * a chapter ends where the next one starts, so the chapters tile the whole text.
 *
 * The plan is not an identity by itself: [digest] of a plan of two or more chapters is what
 * [splitImportId] adds to the import id of the file, so the same file cut the same way is the same
 * publication on every device, and another cut is another publication.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
public data class TextSplitPlan(
    val detectorVersion: Int,
    val chapters: List<TextSplitChapter>,
    val userAdjusted: Boolean = false,
    /**
     * Where the chapters come from. Not written for [TextSplitPlanSource.DETECTOR], so the JSON of every TXT and
     * plain-text plan, and with it the digest that is part of an import id, is what it always was.
     */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val source: TextSplitPlanSource = TextSplitPlanSource.DETECTOR,
    /** The version of the rules that made a plan of another [source] than the detector; 0 for the detector. */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val plannerVersion: Int = 0,
    /**
     * The title of the book the chapters were found under ([TextOutlineOptions.titleHint]), kept so that every later reading of the text
     * (a new cut's preview, the background conversion, the reader's contents, a device that is told of the book by sync) finds its chapters
     * with the same evidence, however the file or the title is called now. Not written when null, so the JSON of a plan made without one
     * (every plan of an earlier version) is what it was. It tells how the chapters were found, not what they are, so it is no part of
     * [digest]: the same chapters are the same publication whatever name the file had.
     */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val titleHint: String? = null,
    /**
     * The import id of the file the text was read from, with the reading it was read as (`local-plain_text:sha256:<digest of the file>[:<encoding>]`):
     * where the book comes from, which the chapters' key cannot say once a title is cut again from its stored text (that key carries the digest of the
     * text, which any other file of the same text has too). Only a title that says where it comes from can be found, by another reading of that file,
     * as the title that reading replaces. Not written when null, and no part of [digest], like [titleHint]: it tells where the cut comes from, not what it is.
     */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val fileOrigin: String? = null,
) {
    init {
        require(fileOrigin == null || (fileOrigin.length <= MAX_FILE_ORIGIN_CHARS && fileOrigin.none(Char::isISOControl))) {
            "A split plan's file origin must be bounded and printable"
        }
        require(titleHint == null || (titleHint.length <= MAX_SPLIT_TITLE_CHARS && titleHint.none(Char::isISOControl))) {
            "A split plan's title hint must be bounded and printable"
        }
        require(plannerVersion >= 0) { "Planner version must be non-negative" }
        require((source == TextSplitPlanSource.DETECTOR) == (plannerVersion == 0)) {
            "Only a plan that is not the detector's has a planner version"
        }
        require(detectorVersion >= 0) { "Detector version must be non-negative" }
        require(chapters.isNotEmpty()) { "A split plan needs at least one chapter" }
        require(chapters.size <= MAX_TEXT_SPLIT_CHAPTERS) { "A split plan has too many chapters" }
        require(chapters.first().startUtf16 == 0) { "The first split chapter must start at 0" }
        require(chapters.zipWithNext().all { (left, right) -> left.startUtf16 < right.startUtf16 }) {
            "Split chapter starts must be strictly ascending"
        }
    }

    /**
     * Checks the plan against the (line-ending normalized) [text] it is to cut: every chapter starts
     * inside the text, on the start of a line, and there are at most [maximumChapters] of them.
     * A plan made by the large-text rules ([largeTextRulesVersion] above 0) may also start a chapter inside a line that is
     * too long for one (never between the two halves of a surrogate pair). Throws [IllegalArgumentException] otherwise.
     */
    public fun validateAgainst(
        text: CharSequence,
        maximumChapters: Int = MAX_TEXT_SPLIT_CHAPTERS,
        cancellationCheckpoint: () -> Unit = {},
    ) {
        require(chapters.size <= maximumChapters) { "Text contains too many chapters" }
        val large = largeTextRulesVersion > 0
        chapters.forEachIndexed { index, chapter ->
            if (index % SPLIT_CHECKPOINT_CHAPTERS == 0) cancellationCheckpoint()
            val start = chapter.startUtf16
            require(start == 0 || start < text.length) { "Split chapter starts outside the text" }
            require(start == 0 || text[start - 1] == '\n' || (large && !text.splitsSurrogatePair(start))) {
                "Split chapter does not start on a line start"
            }
        }
    }

    /**
     * The version of the large-text rules (docs/architecture/0011 section 3.3) that made this plan, or 0 for a plan made
     * the way every plan was before them. It lives in [detectorVersion], the field every version of the app reads, so
     * the JSON of a plan of the old rules (and its digest) is untouched and an older app still reads a large plan.
     */
    public val largeTextRulesVersion: Int get() = largeTextRulesVersionOf(detectorVersion)

    /** The plan as the stable JSON [digest] is taken of: fixed field order, no nulls, no whitespace. */
    public fun canonicalJson(): String = CANONICAL_PLAN_JSON.encodeToString(serializer(), this)

    /**
     * Lowercase SHA-256 hex of [canonicalJson] without the [titleHint]: the digest of a plan is what its chapters are, so a plan that
     * has a hint has the digest it had before plans carried one (and the digest of the same chapters without it).
     */
    public fun digest(): String = Sha256.hex(withoutNotes().canonicalJson().encodeToByteArray())

    /** This plan without what it says of where it comes from ([titleHint], [fileOrigin]), which is no part of what it is; the plan itself when it has none. */
    public fun withoutNotes(): TextSplitPlan = if (titleHint == null && fileOrigin == null) this else copy(titleHint = null, fileOrigin = null)

    /** This plan saying it comes from the file [origin] ([fileOrigin]); the plan itself when it already does. */
    public fun withFileOrigin(origin: String?): TextSplitPlan = if (fileOrigin == origin) this else copy(fileOrigin = origin)

    /** This plan with no [titleHint]; the plan itself when it has none. */
    public fun withoutTitleHint(): TextSplitPlan = if (titleHint == null) this else copy(titleHint = null)

    /** This plan carrying [hint] (bounded and cleaned as a split title is; null when nothing is left). */
    public fun withTitleHint(hint: String?): TextSplitPlan = copy(titleHint = hint?.let(::sanitizeSplitTitle)?.takeIf { it.isNotEmpty() })

    /**
     * The stable import id of the publication this plan makes of the file whose own import id is
     * [baseStableImportId]: `<base>#split-v1:<digest>` for two or more chapters, and [baseStableImportId]
     * itself for one, which keeps the book the one an unsplit import makes.
     */
    public fun splitImportId(baseStableImportId: String): String =
        if (chapters.size >= 2) "$baseStableImportId$SPLIT_IMPORT_ID_MARKER${digest()}" else baseStableImportId

    /**
     * [splitImportId] for a text too large to hold (docs/architecture/0011): its import always carries its plan, even a plan
     * of one chapter, because a large text is never the single unit an unsplit import makes.
     */
    public fun largeImportId(baseStableImportId: String): String =
        if (chapters.size >= 2) splitImportId(baseStableImportId) else "$baseStableImportId$SPLIT_IMPORT_ID_MARKER${digest()}"

    /**
     * A quick estimate of the characters the publication outline of this plan takes in the content
     * store: a fixed share per unit plus its title, and the plan itself. The importer checks the
     * outline exactly before writing; a preview can use this to warn a user whose edits would not fit
     * without building the whole graph. It is only an estimate, so a plan under the limit can still be
     * refused at import ([TextSplitTooLargeException]).
     */
    public fun estimatedOutlineJsonChars(): Long =
        chapters.foldIndexed(0L) { index, sum, chapter ->
            // A chapter with no title is stored under its 1-based number.
            sum + chapter.title.ifBlank { (index + 1).toString() }.length + UNIT_OUTLINE_JSON_CHARS
        } + canonicalJson().length

    public companion object {
        /** The plan [canonicalJson] wrote. Throws [IllegalArgumentException] when [json] is not one. */
        public fun fromCanonicalJson(json: String): TextSplitPlan = try {
            CANONICAL_PLAN_JSON.decodeFromString(serializer(), json)
        } catch (failure: kotlinx.serialization.SerializationException) {
            throw IllegalArgumentException("Not a text split plan", failure)
        }

        /** The import id of the file itself, without the plan [splitImportId] adds to it. */
        public fun baseImportId(stableImportId: String): String = stableImportId.substringBefore(SPLIT_IMPORT_ID_MARKER)

        /**
         * The default plan for [text], from its [outline] ([detectTextOutline] of the same text):
         *
         * - the leading text becomes a [TextSplitChapterKind.LEADING] chapter;
         * - the sections of an outline with no headings become numbered [TextSplitChapterKind.PART] chapters;
         * - a volume heading directly followed by a chapter heading (only whitespace between) is not a
         *   chapter: its text belongs to that chapter, and its title becomes the [TextSplitChapter.volumeTitle]
         *   of every chapter up to the next volume;
         * - a volume with text of its own before its first chapter is a heading chapter titled with the
         *   volume title, which also carries it as its volume title;
         * - a chapter that names its volume on its own line ([TextOutlineEntry.volumeTitle]) has that volume
         *   title, and so do the chapters after it until another volume appears;
         * - an outline of at most one entry makes a plan of one chapter.
         *
         * The first chapter always starts at 0, so whitespace before the first heading belongs to it.
         */
        public fun fromOutline(outline: TextOutline, text: CharSequence, titleHint: String? = null): TextSplitPlan {
            val entries = outline.entries
            val chapters = ArrayList<TextSplitChapter>(entries.size)
            var volume: String? = null
            var carriedStart: Int? = null
            var parts = 0
            entries.forEachIndexed { index, entry ->
                when (entry.source) {
                    TextOutlineEntrySource.LEADING_TEXT -> chapters += TextSplitChapter(
                        startUtf16 = entry.startUtf16,
                        title = "",
                        kind = TextSplitChapterKind.LEADING,
                    )
                    TextOutlineEntrySource.SIZE_FALLBACK -> chapters += TextSplitChapter(
                        startUtf16 = entry.startUtf16,
                        title = "",
                        kind = TextSplitChapterKind.PART,
                        partNumber = ++parts,
                    )
                    TextOutlineEntrySource.HEADING -> {
                        val title = entry.title.sanitizedTitle()
                        val isVolume = entry.level == TextOutlineLevel.VOLUME
                        if (isVolume && title.isNotEmpty() && text.isBareVolumeBefore(entry, entries.getOrNull(index + 1))) {
                            volume = title
                            if (carriedStart == null) carriedStart = entry.startUtf16
                        } else {
                            if (isVolume) volume = title.ifEmpty { null }
                            // A volume named on the chapter's own line applies to it and to those after it.
                            entry.volumeTitle?.sanitizedTitle()?.takeIf { it.isNotEmpty() }?.let { volume = it }
                            val start = carriedStart ?: entry.startUtf16
                            carriedStart = null
                            chapters += if (title.isEmpty()) {
                                TextSplitChapter(
                                    startUtf16 = start,
                                    title = "",
                                    kind = TextSplitChapterKind.PART,
                                    partNumber = chapters.size + 1,
                                    volumeTitle = volume,
                                )
                            } else {
                                TextSplitChapter(
                                    startUtf16 = start,
                                    title = title,
                                    kind = TextSplitChapterKind.HEADING,
                                    volumeTitle = volume,
                                )
                            }
                        }
                    }
                }
            }
            if (chapters.isEmpty()) {
                chapters += TextSplitChapter(startUtf16 = 0, title = "", kind = TextSplitChapterKind.LEADING)
            }
            chapters[0] = chapters[0].copy(startUtf16 = 0)
            return TextSplitPlan(outline.detectorVersion, chapters, userAdjusted = false).withTitleHint(titleHint)
        }
    }
}

/**
 * The plan is too big to store: its chapters (and the plan itself) would not fit the metadata the
 * content store keeps per publication. Thrown before anything is written; the user can merge chapters.
 */
public class TextSplitTooLargeException(
    public val estimatedJsonChars: Long,
    public val maximumJsonChars: Int,
) : IllegalArgumentException(
    "The chapter split needs about $estimatedJsonChars characters of metadata; at most $maximumJsonChars fit",
)

/**
 * Whether the stored plan [json] carries a title hint ([TextSplitPlan.titleHint]) or a file origin ([TextSplitPlan.fileOrigin]): a field an older app's plan reader refuses (it knows no unknown key), so
 * the database that holds one is marked with the format that reads it (`ContentTransactionSchema.SOURCE_EVIDENCE_VERSION`, the same mark source evidence
 * makes) and a backup of it is written in the format that an older app refuses by its container (docs/architecture/0011 section 8.10). The canonical JSON has no
 * whitespace and escapes every quote inside a title, so the exact key text cannot come from a title.
 */
public fun splitPlanJsonCarriesTitleHint(json: String?): Boolean =
    json != null && (json.contains("\"titleHint\":") || json.contains("\"fileOrigin\":"))

/** The longest file origin a split plan may name. */
public const val MAX_FILE_ORIGIN_CHARS: Int = 300

/** The most chapters a split plan may have. */
public const val MAX_TEXT_SPLIT_CHAPTERS: Int = 10_000

/** The longest title a split chapter (or its volume) may have. */
public const val MAX_SPLIT_TITLE_CHARS: Int = 200

internal const val SPLIT_IMPORT_ID_MARKER: String = "#split-v1:"
private const val SPLIT_CHECKPOINT_CHAPTERS: Int = 1024
private const val UNIT_OUTLINE_JSON_CHARS: Int = 330

private val CANONICAL_PLAN_JSON = Json {
    encodeDefaults = true
    explicitNulls = false
    ignoreUnknownKeys = false
}

/** Whether the volume heading [volume] is directly followed by the chapter heading [next]: nothing between them. */
private fun CharSequence.isBareVolumeBefore(volume: TextOutlineEntry, next: TextOutlineEntry?): Boolean =
    next != null && next.source == TextOutlineEntrySource.HEADING && next.level == TextOutlineLevel.CHAPTER &&
        isHeadingOnly(volume)

/** Whether only whitespace follows the heading line of [entry] up to the end of its section. */
private fun CharSequence.isHeadingOnly(entry: TextOutlineEntry): Boolean {
    val end = entry.endUtf16.coerceAtMost(length)
    val lineEnd = indexOfChar('\n', entry.startUtf16).let { if (it < 0 || it > end) end else it }
    for (index in lineEnd until end) if (!this[index].isWhitespace()) return false
    return true
}

/** Whether a chapter starting at [index] would separate a high surrogate from its low one. */
internal fun CharSequence.splitsSurrogatePair(index: Int): Boolean =
    index in 1 until length && this[index - 1].isHighSurrogate() && this[index].isLowSurrogate()

/**
 * [raw] as a split chapter title: control characters become spaces, then trimmed and bounded to
 * [MAX_SPLIT_TITLE_CHARS] (never ending on half of a surrogate pair). May be empty.
 */
public fun sanitizeSplitTitle(raw: String): String {
    val trimmed = raw.map { if (it.isISOControl()) ' ' else it }.joinToString("").trim()
    var bounded = trimmed.take(MAX_SPLIT_TITLE_CHARS)
    // Never end on half of a surrogate pair.
    if (bounded.isNotEmpty() && bounded.length < trimmed.length && bounded.last().isHighSurrogate()) {
        bounded = bounded.dropLast(1)
    }
    return bounded.trimEnd()
}

private fun String.sanitizedTitle(): String = sanitizeSplitTitle(this)
