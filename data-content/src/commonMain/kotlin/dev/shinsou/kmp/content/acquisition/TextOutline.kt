package dev.shinsou.kmp.content.acquisition

/**
 * The version of the outline detector, stored with every [TextOutline].
 *
 * Chapter splits derive unit identities from the outline (docs/architecture/0009), so for a given
 * text the output must stay the same. The golden outline test pins it: any change to what
 * [detectTextOutline] returns for the golden corpus (or for any text, in the recognizers, scorer or
 * fence handling) requires bumping this version in the same change, and updating the golden.
 *
 * Exception (docs/reports/0013 section 8): the fixes for real web-novel files (headings with a closing `。`, a bracket pair, a mark or a
 * name before them; `Chapter N話`; zero-width characters; Korean units; doubled headings; tables of contents; a gap in the numbers;
 * sections too long to read cut by size) were made WITHOUT a bump, and change nothing the golden corpus contains. A bump would make
 * `LocalTextMigration` re-cut every book whose plan was made by a detector below it, and a re-cut changes the ids of its chapters;
 * books already imported keep the plan they were stored with, and only an import or a re-cut chosen by the user uses the new rules.
 *
 * Not bumped in the review round that followed (docs/reports/0013 section 9) either, for a second reason: this version is written
 * into every plan, the plan's digest is part of the identity of the book (`TextSplitPlan.splitImportId`), so a bump would give
 * the same text cut the same way another identity from then on, and every device on the older version another book. What
 * decides whether the background conversion redoes a plan is `TEXT_AUTO_MIGRATION_VERSION` in feature-reader, a separate number.
 * Importing a file the library already holds reuses the plan it was stored with instead of detecting again, so a change of the
 * rules here does not make a second book of it either.
 */
public const val TEXT_OUTLINE_DETECTOR_VERSION: Int = 1

public enum class TextOutlineLevel { VOLUME, CHAPTER }

/** Why an accepted entry deserves a second look from the reader of the outline. */
public enum class TextOutlineSuspicion {
    NUMBER_OUT_OF_ORDER,
    DUPLICATE_NUMBER,
    VERY_SHORT,
    VERY_LONG,
    LOW_CONFIDENCE,
}

public enum class TextOutlineEntrySource {
    /** A recognized heading line. */
    HEADING,

    /** A section cut at a paragraph boundary because the text has no headings; its title is empty. */
    SIZE_FALLBACK,

    /** The text before the first heading; its title is empty. */
    LEADING_TEXT,
}

/**
 * One section of the outline. [title] is the trimmed heading text (Markdown without its `#`). A
 * [TextOutlineEntrySource.SIZE_FALLBACK] or [TextOutlineEntrySource.LEADING_TEXT] entry has an empty
 * title: data-content holds no localized strings, so the UI labels those itself.
 *
 * [startUtf16] is the start of the heading line (or of the section); [endUtf16] is the start of the
 * next entry, or the text length. The confidence of a non-heading entry is 1.0 for leading text and
 * 0.0 for a size fallback section.
 */
public data class TextOutlineEntry(
    val startUtf16: Int,
    val endUtf16: Int,
    val title: String,
    val level: TextOutlineLevel,
    val confidence: Double,
    val source: TextOutlineEntrySource,
    val suspicions: Set<TextOutlineSuspicion>,
    /**
     * The volume named on the same line as this chapter (`第七卷 名震罗天 第661章 眉儿` has the volume
     * title `第七卷 名震罗天` and the title `第661章 眉儿`), or null. Such a line is a chapter, never a
     * separate volume entry.
     */
    val volumeTitle: String? = null,
)

public data class TextOutline(val entries: List<TextOutlineEntry>, val detectorVersion: Int)

public data class TextOutlineOptions(
    val minimumConfidence: Double = 0.5,
    /** Heading chapters with a shorter body are flagged VERY_SHORT, and dropped when also low confidence. */
    val minimumChapterChars: Int = 200,
    /** Target size of a section when the text has no headings. */
    val fallbackSectionChars: Int = 15_000,
    val maximumEntries: Int = 10_000,
    /**
     * The text is known to be Markdown (for instance from a `.md` file name), so code fences are
     * honoured even when it has no ATX heading outside of one.
     */
    val markdownHint: Boolean = false,
    /**
     * More heading candidates than this make the text a text without headings, cut by size: a text of
     * gigabytes with a heading-like line everywhere would keep too many of them (docs/architecture/0011
     * section 3.3). Unbounded by default; only the large-text rules set it.
     */
    val maximumCandidates: Int = Int.MAX_VALUE,
    /**
     * The title of the book as its import knows it (the file name without its extension): evidence for a name that runs into the chapter number
     * (`書名第12章`) being the book's own. It is an input of the detection like the text: the same text with another title can be cut another way,
     * so every caller names the title the book is stored under (the import's file name, a stored title for a cut again). Null: no evidence.
     */
    val titleHint: String? = null,
) {
    init {
        require(minimumConfidence in 0.0..1.0) { "Minimum outline confidence must be within 0..1" }
        require(minimumChapterChars >= 0) { "Minimum chapter size cannot be negative" }
        require(fallbackSectionChars > 0) { "Fallback section size must be positive" }
        require(maximumEntries >= 2) { "An outline needs room for at least two entries" }
        require(maximumCandidates >= 1) { "An outline needs room for at least one candidate" }
    }
}

/**
 * Finds the display outline of [text] (line endings already normalized to `\n`; a [String], or a [PagedText] that is read by
 * pages, which gives the same outline as the string of the same characters): volume and chapter
 * headings with a confidence each, or size-based sections when there are no headings. Deterministic,
 * pure and safe off the main thread; [cancellationCheckpoint] is called every so often and may throw.
 *
 * Every entry starts where the previous one ends and the last ends at the text length. Blank text
 * has no entries. When there are more headings than [TextOutlineOptions.maximumEntries] the lowest
 * confidence ones are left out.
 *
 * This is independent of the frozen block/pagination detector behind [textChapterHeadingStarts].
 */
public fun detectTextOutline(
    text: CharSequence,
    options: TextOutlineOptions = TextOutlineOptions(),
    cancellationCheckpoint: () -> Unit = {},
): TextOutline {
    cancellationCheckpoint()
    val entries = if (text.isBlank()) {
        emptyList()
    } else {
        val candidates = collectCandidates(text, options.markdownHint, options.maximumCandidates, cancellationCheckpoint)
        // Too many candidates: the text is read as one without headings.
        val accepted = candidates?.let {
            val headings = acceptHeadings(it, options, cancellationCheckpoint)
            pruneShortLowConfidence(text, droppingContents(text, mergingEmptyHeadings(text, headings)), options)
        }.orEmpty()
        if (accepted.isEmpty()) {
            sizeFallbackEntries(text, options, cancellationCheckpoint)
        } else {
            subdividingLongEntries(text, headingEntries(text, accepted, options, cancellationCheckpoint), options, cancellationCheckpoint)
        }
    }
    return TextOutline(entries, TEXT_OUTLINE_DETECTOR_VERSION)
}

/**
 * The starts of the sections [text] (line endings normalized to `\n`) is cut into by size alone,
 * each about [sectionChars] long and starting at a paragraph boundary, the first at 0: the sections
 * [detectTextOutline] makes of a text without headings, for a section length the caller chooses.
 * Pure and deterministic; [cancellationCheckpoint] may throw.
 */
public fun textSizeSectionStarts(
    text: CharSequence,
    sectionChars: Int,
    cancellationCheckpoint: () -> Unit = {},
): List<Int> {
    require(sectionChars > 0) { "Section size must be positive" }
    return sizeFallbackEntries(text, TextOutlineOptions(fallbackSectionChars = sectionChars), cancellationCheckpoint)
        .map(TextOutlineEntry::startUtf16)
}

internal class OutlineCandidate(
    val start: Int,
    val lineEnd: Int,
    val parsed: ParsedHeading,
    val blankBefore: Boolean,
    /** The line is a code fence or lies inside a fenced block; only meaningful for Markdown text. */
    val inFence: Boolean,
    var blankAfter: Boolean = false,
) {
    /** The line names something that has numbers of its own (an extra, a side story, a volume): a restart of the numbers is then no surprise. */
    var namesRestart: Boolean = false
}

internal class AcceptedHeading(
    val candidate: OutlineCandidate,
    val level: TextOutlineLevel,
    val confidence: Double,
    /** Where the section starts when that is before the heading line: a heading merged with the one before it. */
    private val sectionStart: Int? = null,
) {
    val start: Int get() = sectionStart ?: candidate.start
    val bodyStart: Int get() = candidate.lineEnd
}

/**
 * The non-blank lines of 1..160 characters that read as a heading of some pattern, in order. One
 * pass: fenced blocks are tracked while the lines are read, and the candidates inside them are
 * dropped afterwards, but only when the text is Markdown-like (see [FenceTracker]). Null when there are more than
 * [maximumCandidates] of them.
 */
private fun collectCandidates(
    text: CharSequence,
    markdownHint: Boolean,
    maximumCandidates: Int,
    cancellationCheckpoint: () -> Unit,
): List<OutlineCandidate>? {
    val candidates = ArrayList<OutlineCandidate>()
    val fences = FenceTracker(text)
    var position = 0
    var lineNumber = 0
    var previousBlank = true
    var pending: OutlineCandidate? = null
    val restartWords = RestartWords(text)
    while (true) {
        if (lineNumber++ % OUTLINE_CHECKPOINT_LINES == 0) cancellationCheckpoint()
        val newline = text.indexOfChar('\n', position)
        val lineEnd = if (newline < 0) text.length else newline
        val start = firstNonBlank(text, position, lineEnd)
        val end = lastNonBlankEnd(text, start, lineEnd)
        val blank = start == end
        if (blank) pending?.blankAfter = true
        val inFence = !blank && fences.consumes(start, end)
        val parsed = if (blank) null else headingAt(text, start, end)
        val candidate = parsed?.let { OutlineCandidate(position, lineEnd, it, previousBlank, inFence) }
        val namesRestart = restartWords.see(start, end, lineEnd, blank)
        candidate?.let {
            it.namesRestart = it.parsed.number != null && namesRestart
            candidates += it
        }
        if (candidates.size > maximumCandidates) return null
        pending = candidate
        previousBlank = blank
        if (newline < 0) break
        position = newline + 1
    }
    pending?.blankAfter = true
    return honouringFences(candidates, fences.sawFence, markdownHint)
}

/**
 * Fences are honoured only in Markdown: a web novel's `~~~~~~` scene breaks or a stray fence marker
 * must never hide its chapters. An unclosed fence runs to the end of the text.
 */
private fun honouringFences(candidates: List<OutlineCandidate>, sawFence: Boolean, markdownHint: Boolean): List<OutlineCandidate> {
    if (!sawFence) return candidates
    val markdownLike = markdownHint || candidates.any { it.parsed.kind == TextOutlineHeadingKind.MARKDOWN && !it.inFence }
    return if (markdownLike) candidates.filter { !it.inFence } else candidates
}

private fun firstNonBlank(text: CharSequence, from: Int, to: Int): Int {
    var index = from
    while (index < to && text[index].isBlankLike()) index++
    return index
}

private fun lastNonBlankEnd(text: CharSequence, from: Int, to: Int): Int {
    var index = to
    while (index > from && text[index - 1].isBlankLike()) index--
    return index
}

/** The heading the trimmed line `text[start, end)` reads as, or null. */
private fun headingAt(text: CharSequence, start: Int, end: Int): ParsedHeading? =
    if (end - start > OUTLINE_MAX_LINE_CHARS ||
        !(TextOutlinePatterns.mayStartHeading(text[start]) || TextOutlineDecorations.mayBeDecorated(text, start, end))
    ) {
        null
    } else {
        TextOutlinePatterns.parseWorn(withoutZeroWidth(text.readText(start, end)))
    }

private const val FENCE_MIN_RUN: Int = 3

/** An open Markdown code fence: its character and the length of its opening run. */
private class Fence(val char: Char, val length: Int)

/**
 * Follows ``` and ~~~ fenced code blocks line by line, in one pass and looking at no more than the
 * line it is given. Only CommonMark-like fences count: a run of at least three backticks or tildes,
 * then an optional info string (for backticks without a backtick in it; a tilde line that ends with
 * tildes after other text, like `~~~求月票~~~`, is decoration, not a fence). A fence closes with a
 * bare run of its character at least as long as the opening one.
 */
private class FenceTracker(private val text: CharSequence) {
    private var open: Fence? = null

    /** Whether any line was read as a fence marker. */
    var sawFence: Boolean = false
        private set

    /** Whether the trimmed line `text[start, end)` belongs to a fenced block: its fences or its content. */
    fun consumes(start: Int, end: Int): Boolean {
        val first = text[start]
        var run = 0
        if (first == '`' || first == '~') {
            while (start + run < end && text[start + run] == first) run++
        }
        val current = open
        return when {
            current != null -> {
                if (run >= current.length && current.char == first && start + run == end) open = null
                true
            }
            run >= FENCE_MIN_RUN && isOpeningFence(first, start + run, end) -> {
                open = Fence(first, run)
                sawFence = true
                true
            }
            else -> false
        }
    }

    /** What follows an opening run `text[from - run, from)` of [first] up to [end] may open a fence. */
    private fun isOpeningFence(first: Char, from: Int, end: Int): Boolean =
        if (first == '`') {
            // A backtick fence's info string cannot contain a backtick (```a``` is inline code).
            (from until end).none { text[it] == '`' }
        } else {
            from == end || text[end - 1] != '~'
        }
}

/**
 * The headings of one shape ([ParsedHeading.signature]): how many there are, whether their numbers count up, the level
 * they are at, and, for a bare number, the median length of text between one and the next.
 */
private class ClusterStats(val size: Int, val regular: Boolean, val level: TextOutlineLevel, val bare: Boolean, val medianGap: Int)

/**
 * Groups numbered candidates by shape; a cluster is regular when its numbers mostly count up by 1..3. The members of a shape
 * that has no number (`Chapter. 標題`) are only counted: three of them make it regular.
 *
 * A line that wears something is judged by the headings of its whole family instead (`<第1話>`, `<第5章>` and `<第六章>` of one
 * machine translation are one run of chapters, whatever unit and digits they use): the headings of its kind and level of any shape,
 * worn or not, under the key [familyOf].
 */
private fun clusterStats(candidates: List<OutlineCandidate>): Map<String, ClusterStats> {
    val members = HashMap<String, MutableList<OutlineCandidate>>()
    candidates.forEach { candidate ->
        val parsed = candidate.parsed
        if (parsed.number != null || parsed.needsCluster) members.getOrPut(parsed.signature) { ArrayList() } += candidate
        familyOf(parsed)?.let { members.getOrPut(it) { ArrayList() } += candidate }
    }
    return members.mapValues { (_, list) -> statsOf(list) }
}

/** The key of the family of numbered chapter or volume headings [parsed] is one of, or null (a bare number, Markdown, a special word). */
private fun familyOf(parsed: ParsedHeading): String? =
    if (parsed.number != null && parsed.kind != TextOutlineHeadingKind.BARE_NUMBER && parsed.kind != TextOutlineHeadingKind.MARKDOWN) {
        "$FAMILY_KEY_PREFIX${parsed.kind}|${parsed.level}"
    } else {
        null
    }

private fun statsOf(members: List<OutlineCandidate>): ClusterStats {
    val values = members.mapNotNull { it.parsed.number }
    val regular = if (values.size == members.size) {
        // A number said twice in a row (a heading and its bracketed copy) is neither a step nor a break.
        val pairs = (0 until values.size - 1).count { values[it + 1] != values[it] }
        val increasing = (0 until values.size - 1).count { values[it + 1] - values[it] in 1..CLUSTER_MAX_STEP }
        values.size >= CLUSTER_MIN_SIZE && increasing * PERCENT >= pairs * CLUSTER_REGULAR_PERCENT
    } else {
        members.size >= CLUSTER_MIN_SIZE
    }
    val bare = members.first().parsed.kind == TextOutlineHeadingKind.BARE_NUMBER
    val gaps = if (bare) (0 until members.size - 1).map { members[it + 1].start - members[it].lineEnd }.sorted() else emptyList()
    return ClusterStats(members.size, regular, members.first().parsed.level, bare, gaps.getOrElse(gaps.size / 2) { 0 })
}

/** The last two accepted numbers of one level, to judge whether the next one continues them. */
private class RecentNumbers {
    private var older: Int? = null
    private var newest: Int? = null

    fun add(number: Int) {
        older = newest
        newest = number
    }

    fun clear() {
        older = null
        newest = null
    }

    /** Whether [parsed] does not go on from the newest number: it is lower, or the same without being a further part of that chapter. */
    fun isBehind(parsed: ParsedHeading): Boolean {
        val number = parsed.number
        val latest = newest
        return number != null && latest != null && (number < latest || (number == latest && !endsWithPartMarker(parsed.title)))
    }

    /** Whether [parsed] has a lower number than the newest. */
    fun isLower(parsed: ParsedHeading): Boolean {
        val number = parsed.number
        val latest = newest
        return number != null && latest != null && number < latest
    }

    fun continuity(number: Int?): Double = when {
        number == null -> 0.0
        newest == null -> if (number in 0..1) CONTINUITY_START else 0.0
        else -> listOfNotNull(older, newest).maxOf { previous ->
            when (number - previous) {
                1 -> 1.0
                2, 3 -> CONTINUITY_SMALL_GAP
                0 -> CONTINUITY_REPEAT
                else -> -1.0
            }
        }
    }
}

private fun acceptHeadings(
    candidates: List<OutlineCandidate>,
    options: TextOutlineOptions,
    cancellationCheckpoint: () -> Unit,
): List<AcceptedHeading> {
    if (candidates.isEmpty()) return emptyList()
    val clusters = clusterStats(candidates)
    val scenesNotChapters = bareClustersThatAreScenes(clusters)
    val runsAhead = numberRunsAhead(candidates)
    val looseNames = LooseNames(candidates, options.titleHint)
    val markdown = MarkdownDepths(candidates)
    val scorer = TextOutlineScorer()
    val chapterRecent = RecentNumbers()
    val volumeRecent = RecentNumbers()
    val inlineVolume = InlineVolumeTracker()
    val sameKind = NewestOfKind()
    val accepted = ArrayList<AcceptedHeading>()
    candidates.forEachIndexed { index, candidate ->
        if (index % OUTLINE_CHECKPOINT_LINES == 0) cancellationCheckpoint()
        val parsed = candidate.parsed
        val level = levelOf(parsed, markdown.isShallowestOfSeveral(parsed.markdownDepth))
        val cluster = clusterOf(parsed, clusters)
        if (!hasShapeOfAHeading(candidate, cluster, scenesNotChapters)) return@forEachIndexed
        // A name that only a space (or nothing) sets off from the number is the book's title only when it begins several headings.
        if (!looseNames.accepts(parsed)) return@forEachIndexed
        val recent = if (level == TextOutlineLevel.VOLUME) volumeRecent else chapterRecent
        val volumeChanged = inlineVolume.changesWith(parsed)
        val fellBack = sameKind.fallsFarBack(level, parsed)
        val runAhead = (if (fellBack) runAheadAfterRestart(candidate, accepted, volumeChanged, runsAhead[index]) else runsAhead[index]) ?: return@forEachIndexed
        val effective = continuityOf(recent, parsed, volumeChanged, runAhead)
        if (parsed.needsCluster && !followsTheNumbers(parsed, recent, effective, runAhead)) return@forEachIndexed
        val confidence = scorer.confidence(featuresOf(candidate, cluster, effective))
        if (confidence >= options.minimumConfidence) {
            accepted += AcceptedHeading(candidate, level, confidence)
            if (volumeChanged) { recent.clear(); sameKind.clear(level) }
            parsed.number?.let { recent.add(it); sameKind.add(level, parsed, it) }
            if (level == TextOutlineLevel.VOLUME) { chapterRecent.clear(); sameKind.clear(TextOutlineLevel.CHAPTER) }
            inlineVolume.advance(parsed, level)
        }
    }
    return accepted
}

/**
 * The names before a number that only a space (or nothing) sets off from it (`書名 第12章`, `書名第12集`): such a name is the title of the book when
 * it repeats (numbers in it masked: `1.txt`, `2.txt`), or when there are many (a title written a little differently each time); a line that is
 * also a sentence (it ends in a full stop) counts only when the name is the book's own title and there are several of them ([TextOutlineOptions.titleHint]):
 * however many sentences mention a chapter number, they are not its headings.
 */
private class LooseNames(candidates: List<OutlineCandidate>, titleHint: String?) {
    private val loose = candidates.map { it.parsed }.filter { it.loosePrefix != null }
    private val repeated = loose.mapNotNull { it.loosePrefix }.groupingBy(::withoutDigits).eachCount()
    private val many = loose.size >= LOOSE_PREFIX_MIN_FAMILY
    // The names that head several lines of the book that are not sentences (a heading with its first words glued on ends in a full stop; the name is the same).
    private val repeatedPlain = loose.filter { !it.looseSentenceLike }.mapNotNull { it.loosePrefix }.groupingBy(::withoutDigits).eachCount()
    private fun echoesItsNumber(parsed: ParsedHeading): Boolean {
        val number = parsed.number?.toString()
        val prefix = parsed.loosePrefix
        return number != null && prefix != null && digitRuns(prefix).any { it == number }
    }

    /** The runs of digits of [text] (full-width ones as ASCII ones), without their leading zeros. */
    private fun digitRuns(text: String): List<String> {
        val runs = ArrayList<String>()
        val run = StringBuilder()
        for (char in text + ' ') {
            if (char.isDigitOfAnyWidth()) {
                run.append(if (char in '０'..'９') '0' + (char - '０') else char)
            } else if (run.isNotEmpty()) {
                runs += run.toString().trimStart('0')
                run.clear()
            }
        }
        return runs
    }

    private fun Char.isDigitOfAnyWidth(): Boolean = this in '0'..'9' || this in '０'..'９'

    private val namesTheBookMemo = HashMap<String, Boolean>()
    private val title = titleHint?.let(::nameKey).orEmpty()
    // The lines that end in a full stop and begin with the book's title; the book writes its headings that way when there are several. Only a line whose own
    // name is the title, or a way of writing it ([resemblesTheBook]), is a heading of it: every other sentence that mentions a chapter is still a sentence.
    private val headingsEndInFullStops = loose.count { it.looseSentenceLike && namesTheBook(it.loosePrefix) } >= LOOSE_PREFIX_MIN_TITLED_SENTENCES

    /** Whether [parsed] may be a heading as far as its name goes; always for a line with no such name. */
    fun accepts(parsed: ParsedHeading): Boolean = when {
        parsed.loosePrefix == null -> true
        // The name says the very number the heading does (`Ch. 721 … 第 721 章 …`): the line numbers itself twice, which a sentence that mentions a chapter does not.
        echoesItsNumber(parsed) -> true
        // The name is the title of the book (the file's own name): that is what a heading of the book begins with. A sentence that happens to name it is not enough: lines that end in a full stop count
        // only in a book whose own title heads several of them (and then the other ways it is written do too).
        parsed.looseSentenceLike ->
            (headingsEndInFullStops && (namesTheBook(parsed.loosePrefix) || resemblesTheBook(parsed.loosePrefix))) ||
                (repeatedPlain[withoutDigits(parsed.loosePrefix)] ?: 0) >= LOOSE_PREFIX_MIN_REPEATS
        else -> many || namesTheBook(parsed.loosePrefix) || (repeated[withoutDigits(parsed.loosePrefix)] ?: 0) >= LOOSE_PREFIX_MIN_REPEATS
    }

    /**
     * Whether [name] is the title of the book: it, or a part of it, or the title is a part of it, or (a title written a little differently
     * each time) the two share a run of [TITLE_MIN_COMMON_CHARS] characters.
     */
    private fun namesTheBook(name: String?): Boolean {
        if (title.isEmpty() || name == null) return false
        return namesTheBookMemo.getOrPut(name) {
            val key = nameKey(name)
            key.length >= TITLE_MIN_NAME_CHARS && longestCommonRun(key, title) >= minOf(key.length, title.length, TITLE_MIN_COMMON_CHARS)
        }
    }

    /**
     * Whether [name] is one of the ways the book's title is written (a machine translation of it that varies from heading to heading) though it does not share a run
     * of it: it has characters of the title in it, at least [TITLE_MIN_SHARED_CHARS] of them (one for a name of two characters) and a third of its own. A name that
     * has none of the title's characters (`我讀完` among the headings of `玻璃之城`) is a sentence.
     */
    private fun resemblesTheBook(name: String?): Boolean {
        if (title.isEmpty() || name == null) return false
        return resemblesMemo.getOrPut(name) {
            val key = nameKey(name).toSet()
            val shared = key.count { it in titleChars }
            key.size >= TITLE_MIN_NAME_CHARS && shared >= minOf(TITLE_MIN_SHARED_CHARS, key.size - 1) && shared * 3 >= key.size
        }
    }

    private val resemblesMemo = HashMap<String, Boolean>()
    private val titleChars: Set<Char> = title.toSet()

    private fun withoutDigits(name: String): String = name.map { if (it in '0'..'9' || it in '０'..'９') '#' else it }.joinToString("")

    /** The length of the longest run of characters that [first] and [second] have in common. */
    private fun longestCommonRun(first: String, second: String): Int {
        var best = 0
        var previous = IntArray(second.length + 1)
        for (row in first.indices) {
            val current = IntArray(second.length + 1)
            for (column in second.indices) {
                if (first[row] == second[column]) {
                    current[column + 1] = previous[column] + 1
                    if (current[column + 1] > best) best = current[column + 1]
                }
            }
            previous = current
        }
        return best
    }

    /** The letters and digits of [name] in lower case: spacing, marks and brackets set a title apart from the same one written plainly. */
    private fun nameKey(name: String): String = name.filter { it.isLetterOrDigit() }.lowercase()
}

/**
 * The run of numbers ahead [candidate] is judged with, or null when it is dropped: its numbers start again below the ones before it, which
 * is the book going on only with a reason (the words of a part of its own, a volume, or a contents before it: [followsContents], where there is no run to wait for), and lines of the text without one.
 */
private fun runAheadAfterRestart(
    candidate: OutlineCandidate,
    accepted: List<AcceptedHeading>,
    volumeChanged: Boolean,
    runAhead: Int,
): Int? = when {
    volumeChanged || candidate.namesRestart -> runAhead
    followsContents(candidate, accepted) -> maxOf(runAhead, NUMBER_RUN_AHEAD)
    else -> null
}

/**
 * The last [KIND_MEMORY] accepted numbers of each kind of heading (of each level), to tell a start again from a stray bare number among the
 * chapters, and from one misprinted number (`第362362章` among `第362章`, `第364章`) that is no start of anything.
 */
private class NewestOfKind {
    private val byShape = HashMap<String, ArrayDeque<Int>>()
    private val byUnit = HashMap<String, ArrayDeque<Int>>()

    // By shape (kind, unit, the way the number is written): `第三章 …` of the parts of a book beside its `第14章` is another run of numbers.
    private fun shapeKey(level: TextOutlineLevel, parsed: ParsedHeading) = "$level|${parsed.signature}"

    // By unit alone: a book that writes some of its numbers with digits and some with numerals (`第 20 章`, `第十九章`) is one run.
    private fun unitKey(level: TextOutlineLevel, parsed: ParsedHeading) = "$level|${parsed.kind}|${parsed.signature.substringAfterLast('|')}"

    private fun remember(memory: HashMap<String, ArrayDeque<Int>>, key: String, number: Int) {
        val last = memory.getOrPut(key) { ArrayDeque() }
        // The parts of one chapter (`第362章 (1)`, `(2)`, …) are one number: they must not push the earlier ones out.
        if (last.lastOrNull() == number) return
        last.addLast(number)
        if (last.size > KIND_MEMORY) last.removeFirst()
    }

    fun add(level: TextOutlineLevel, parsed: ParsedHeading, number: Int) {
        remember(byShape, shapeKey(level, parsed), number)
        remember(byUnit, unitKey(level, parsed), number)
    }

    fun clear(level: TextOutlineLevel) {
        byShape.keys.removeAll { it.startsWith("$level|") }
        byUnit.keys.removeAll { it.startsWith("$level|") }
    }

    /**
     * Whether [parsed] goes on from none of the last [KIND_MEMORY] numbers of its shape and of its unit, and something above it was accepted:
     * the numbers started again. A number that has no run of its own yet (the first of its shape) falls back from nothing.
     */
    fun fallsFarBack(level: TextOutlineLevel, parsed: ParsedHeading): Boolean {
        val number = parsed.number ?: return false
        return farBelow(byShape[shapeKey(level, parsed)], number) && farBelow(byUnit[unitKey(level, parsed)], number)
    }

    /** Something above [number] was accepted, and nothing of the last few that [number] goes on from (up to [CLUSTER_MAX_STEP] after it). */
    private fun farBelow(last: ArrayDeque<Int>?, number: Int): Boolean =
        last != null && last.any { it > number } && last.none { number - it in 0..CLUSTER_MAX_STEP }
}

/**
 * Whether the headings right before [candidate] are a table of contents it starts again from: at least [RESTART_SHELL_MIN_ENTRIES] with next to
 * nothing after each of them, and the book itself beginning from where the list began. (The other reason a restart has is the words of a part with
 * numbers of its own, `外傳 1`, `番外篇`, `외전 1화`: [OutlineCandidate.namesRestart].) A descending run of lines inside a chapter (a list of
 * `第4章`, `第5章`, `第6章` quoted in the text) has neither.
 */
private fun followsContents(candidate: OutlineCandidate, accepted: List<AcceptedHeading>): Boolean {
    val number = candidate.parsed.number
    var shells = 0
    var next = candidate.start
    var listBegan = number ?: 0
    for (index in accepted.indices.reversed()) {
        val heading = accepted[index]
        // What follows the last heading of a contents may be lines of it that are no headings (a list of extras, a note): a little more is allowed there.
        val allowed = if (shells == 0) RESTART_TRAILER_MAX_CHARS else RESTART_SHELL_MAX_CHARS
        if (next - heading.bodyStart >= allowed) break
        shells++
        // A heading without a number (a word of its own: `特別外傳`) is part of the list, and does not say where it began.
        heading.candidate.parsed.number?.let { listBegan = it }
        next = heading.start
    }
    return number != null && shells >= RESTART_SHELL_MIN_ENTRIES && number <= listBegan + 1
}

/**
 * Follows the lines that say the word of a part with numbers of its own (`外傳`, `番外篇`): a heading on such a line, or a little after one,
 * is where its numbers may start again.
 */
private class RestartWords(private val text: CharSequence) {
    private var lastEnd = Int.MIN_VALUE / 2

    /** Reads the line `text[start, end)` that ends at [lineEnd]; whether a heading on it names a restart. */
    fun see(start: Int, end: Int, lineEnd: Int, blank: Boolean): Boolean {
        val says = !blank && end - start <= RESTART_WORD_LINE_MAX_CHARS && namesARestart(text, start, end)
        val near = says || start - lastEnd <= RESTART_LOOKBACK_CHARS
        if (says) lastEnd = lineEnd
        return near
    }
}

/**
 * Whether the line `text[start, end)` is the name of a part with numbers of its own: an extra, a side story, an epilogue, a volume. It has to be a line
 * that names one, not a sentence that mentions one (`這部作品一直很受歡迎。`): the word (`外傳`, `番外`, ...) begins the line (after a bracketed book name, if
 * there is one), or the line has no mark of a sentence; the volume is written as a volume (`第二部`, `卷一`, `下卷`), never the bare `部` or `卷` of a word.
 */
private fun namesARestart(text: CharSequence, start: Int, end: Int): Boolean {
    val line = text.readText(start, end).trim { it.isWhitespace() || it in RESTART_LINE_MARKS }
    if (line.isEmpty()) return false
    val starts = line.indices.filter { it == 0 || line[it - 1] in RESTART_NAME_ENDS }.filter { it <= RESTART_NAME_REACH_CHARS }
    return starts.any { from ->
        val rest = line.substring(from)
        // A line that begins with the word of a part is the name of that part only when it is shaped as a name: a sentence that begins with one
        // (`番外篇還沒有寫完，請讀者耐心等候。`) is a sentence, and starts nothing again.
        !readsAsSentence(rest) &&
            (RESTART_WORDS.any { rest.startsWith(it, ignoreCase = true) } || RESTART_VOLUME.containsMatchIn(rest) || RESTART_VOLUME_WORD.matches(rest))
    } || (line.none { it in RESTART_SENTENCE_MARKS } && RESTART_WORDS.any { line.contains(it, ignoreCase = true) })
}

/** Whether [line] has the shape of a sentence of prose and not of a name: a clause mark, an ellipsis or a full stop in it (a name of a part has none of them). */
private fun readsAsSentence(line: String): Boolean = line.any { it in RESTART_PROSE_MARKS }

private const val KIND_MEMORY: Int = 8
private const val LOOSE_PREFIX_MIN_REPEATS: Int = 4
private const val LOOSE_PREFIX_MIN_FAMILY: Int = 8
private const val RESTART_WORD_LINE_MAX_CHARS: Int = 40
private const val RESTART_LOOKBACK_CHARS: Int = 300
private const val RESTART_SHELL_MAX_CHARS: Int = 80
private const val RESTART_TRAILER_MAX_CHARS: Int = 600
private const val RESTART_SHELL_MIN_ENTRIES: Int = 2
private const val LOOSE_PREFIX_MIN_TITLED_SENTENCES: Int = 3
private const val TITLE_MIN_NAME_CHARS: Int = 2
private const val TITLE_MIN_COMMON_CHARS: Int = 4
private const val TITLE_MIN_SHARED_CHARS: Int = 2
private const val RESTART_NAME_REACH_CHARS: Int = 30
private const val RESTART_NUMERALS: String = "0-9０-９零〇一二三四五六七八九十百千兩两"
private val RESTART_VOLUME: Regex = Regex("^(?:第\\s*[$RESTART_NUMERALS]{1,6}\\s*[卷部]|[卷部]\\s*[$RESTART_NUMERALS]{1,6})")
private val RESTART_VOLUME_WORD: Regex = Regex("[上中下前後后][卷部]")
/** What stands before the name of a part in a line (a bracketed name of the book, a separator), and so where a name may begin. */
private val RESTART_NAME_ENDS: Set<Char> = setOf(' ', '　', '》', '】', '〉', '」', '』', ')', '）', ']', '-', '－', '—', ':', '：', '|', '｜', '/')
private val RESTART_LINE_MARKS: Set<Char> = setOf('《', '【', '〈', '「', '『', '(', '（', '[', '》', '】', '〉', '」', '』', ')', '）', ']', '*', '＊', '#', '=', '-', '—', '~', '_', '·', '・')
private val RESTART_PROSE_MARKS: Set<Char> = setOf('。', '；', ';', '，', ',', '、', '…', '．')
private val RESTART_SENTENCE_MARKS: Set<Char> = setOf('。', '！', '？', '!', '?', '；', ';', '，', ',', '、', '…')
/** The words of a part with numbers of its own; `卷` and `部` stand only in a volume's own writing ([RESTART_VOLUME]). */
private val RESTART_WORDS: List<String> = listOf(
    "外傳", "外传", "外伝", "番外", "特別", "特别", "特典", "後記", "后记", "後日", "后日", "後傳", "后传", "支線", "支线", "側傳", "侧传",
    "續篇", "续篇", "續集", "续集", "尾聲", "尾声", "終章", "终章", "외전", "번외", "에필로그", "특별", "프롤로그",
)

/**
 * Whether a line that wears something follows the numbers of [recent]: a mention of chapter 99 among chapters 1 to 5 is a sentence,
 * and so is one of a lower number than the newest, unless that is a start again that itself counts up ([runAhead]: the book
 * after its table of contents).
 */
private fun followsTheNumbers(parsed: ParsedHeading, recent: RecentNumbers, effective: Double, runAhead: Int): Boolean {
    val restarts = runAhead >= NUMBER_RUN_AHEAD && recent.isLower(parsed)
    return effective >= 0.0 && (!recent.isBehind(parsed) || restarts)
}

/** The cluster [parsed] is judged by: its shape's, or its family's when it wears something and has a number. */
private fun clusterOf(parsed: ParsedHeading, clusters: Map<String, ClusterStats>): ClusterStats? = when {
    parsed.needsCluster -> familyOf(parsed)?.let(clusters::get) ?: clusters[parsed.signature]
    parsed.number != null -> clusters[parsed.signature]
    else -> null
}

/** The depths of the Markdown headings of a text: the shallowest of several depths makes volumes. */
private class MarkdownDepths(candidates: List<OutlineCandidate>) {
    private val depths = candidates.filter { it.parsed.kind == TextOutlineHeadingKind.MARKDOWN }.map { it.parsed.markdownDepth }
    private val shallowest = depths.minOrNull() ?: 0
    private val hasDeeper = depths.any { it > shallowest }

    fun isShallowestOfSeveral(depth: Int): Boolean = hasDeeper && depth == shallowest
}

/** Whether [candidate] may be a heading at all given its [cluster]: what wears something and what is a bare number must be backed by one. */
private fun hasShapeOfAHeading(candidate: OutlineCandidate, cluster: ClusterStats?, scenesNotChapters: Set<String>): Boolean {
    val parsed = candidate.parsed
    return when {
        // A line that wears a mark, a bracket pair or a full stop is a heading only among many of its kind.
        parsed.needsCluster -> cluster?.regular == true
        parsed.kind == TextOutlineHeadingKind.BARE_NUMBER -> parsed.signature !in scenesNotChapters && standsAsBareHeading(candidate, cluster)
        else -> true
    }
}

/**
 * The shapes of bare numbers (`12.`) that number the scenes of a chapter, not the chapters: their text is short (a median of
 * under [BARE_MIN_MEDIAN_GAP_CHARS]), or the book has a regular run of chapter headings at least [BARE_SCENE_FACTOR] times
 * smaller (a comic's panel numbers between `第12話` headings).
 */
private fun bareClustersThatAreScenes(clusters: Map<String, ClusterStats>): Set<String> {
    val shapes = clusters.filterKeys { !it.startsWith(FAMILY_KEY_PREFIX) }
    val named = shapes.values.filter { !it.bare && it.regular && it.level == TextOutlineLevel.CHAPTER }.maxOfOrNull { it.size } ?: 0
    return shapes.filter { (_, stats) ->
        stats.bare && (stats.medianGap < BARE_MIN_MEDIAN_GAP_CHARS || (named >= BARE_SCENE_NAMED_MINIMUM && stats.size >= named * BARE_SCENE_FACTOR))
    }.keys
}

/**
 * For each candidate with a number, how many of the candidates after it of the same shape count on from it by 1..3, one after the
 * other, up to [NUMBER_RUN_AHEAD].
 */
private fun numberRunsAhead(candidates: List<OutlineCandidate>): IntArray {
    val runs = IntArray(candidates.size)
    val nextOfShape = HashMap<String, Int>()
    for (index in candidates.indices.reversed()) {
        val parsed = candidates[index].parsed
        val number = parsed.number ?: continue
        val next = nextOfShape[parsed.signature]
        val nextNumber = next?.let { candidates[it].parsed.number }
        if (next != null && nextNumber != null && nextNumber - number in 1..CLUSTER_MAX_STEP) {
            runs[index] = minOf(runs[next] + 1, NUMBER_RUN_AHEAD)
        }
        nextOfShape[parsed.signature] = index
    }
    return runs
}

/** A chapter that names another volume may restart its numbers, so it is also judged as a fresh start. */
private fun continuityOf(recent: RecentNumbers, parsed: ParsedHeading, volumeChanged: Boolean, runAhead: Int): Double {
    val continuity = recent.continuity(parsed.number)
    val withVolume = if (volumeChanged) maxOf(continuity, RecentNumbers().continuity(parsed.number)) else continuity
    // A break from the numbers so far that is itself the start of a run of numbers (`第16章`, `第17章`, `第18章` after `第12章`)
    // is where the book goes on, not noise: it must not keep every heading after it out.
    return if (withVolume < 0.0 && runAhead >= NUMBER_RUN_AHEAD) 0.0 else withVolume
}

/** Follows which volume the chapters that name theirs on their own line belong to. */
private class InlineVolumeTracker {
    private var current: String? = null

    /** Whether [parsed] names a volume other than the one before it. */
    fun changesWith(parsed: ParsedHeading): Boolean = parsed.volumeKey != null && parsed.volumeKey != current

    /** [parsed] was accepted at [level]: a volume heading of its own ends the inline volume. */
    fun advance(parsed: ParsedHeading, level: TextOutlineLevel) {
        current = if (level == TextOutlineLevel.VOLUME) null else parsed.volumeKey ?: current
    }
}

/** A Markdown heading is a volume when it is of the shallowest depth and a deeper one exists. */
private fun levelOf(parsed: ParsedHeading, shallowestOfSeveral: Boolean): TextOutlineLevel =
    if (parsed.kind == TextOutlineHeadingKind.MARKDOWN) {
        if (shallowestOfSeveral) TextOutlineLevel.VOLUME else TextOutlineLevel.CHAPTER
    } else {
        parsed.level
    }

/** A bare number is a heading only in a regular cluster of at least five, alone between blank lines. */
private fun standsAsBareHeading(candidate: OutlineCandidate, cluster: ClusterStats?): Boolean {
    val regular = cluster != null && cluster.regular && cluster.size >= BARE_CLUSTER_MIN_SIZE
    return regular && candidate.blankBefore && candidate.blankAfter
}

private fun featuresOf(candidate: OutlineCandidate, cluster: ClusterStats?, continuity: Double): TextOutlineFeatures {
    val parsed = candidate.parsed
    return TextOutlineFeatures(
        kind = parsed.kind,
        blankBefore = candidate.blankBefore,
        blankAfter = candidate.blankAfter,
        lengthChars = parsed.title.length - parsed.annotationLength,
        endsWithStrongPunctuation = parsed.titleTail.lastOrNull()?.let { it in STRONG_ENDERS } == true,
        endsWithMildPunctuation = parsed.titleTail.lastOrNull()?.let { it in MILD_ENDERS } == true,
        tailCommas = parsed.titleTail.count { it == ',' || it == '，' },
        directTitle = parsed.directTitle,
        clusterRegular = cluster?.regular == true,
        clusterSize = cluster?.size ?: 0,
        continuity = continuity,
    )
}

/** Drops a heading that is both unsure and followed by almost nothing: its text joins the previous section. */
private fun pruneShortLowConfidence(
    text: CharSequence,
    accepted: List<AcceptedHeading>,
    options: TextOutlineOptions,
): List<AcceptedHeading> =
    accepted.filterIndexed { index, heading ->
        val end = accepted.getOrNull(index + 1)?.start ?: text.length
        !(heading.confidence < lowConfidenceBelow(options) && end - heading.bodyStart < options.minimumChapterChars)
    }

private fun lowConfidenceBelow(options: TextOutlineOptions): Double = options.minimumConfidence + LOW_CONFIDENCE_MARGIN

/** Keeps the [limit] most confident headings, earlier ones on a tie, in text order. */
private fun capHeadings(headings: List<AcceptedHeading>, limit: Int): List<AcceptedHeading> =
    if (headings.size <= limit) {
        headings
    } else {
        headings.indices
            .sortedWith(compareByDescending<Int> { headings[it].confidence }.thenBy { it })
            .take(limit)
            .sorted()
            .map(headings::get)
    }

/** Whether anything but whitespace comes before [first]; reads the prefix in place, without copying it. */
private fun hasLeadingText(text: CharSequence, first: AcceptedHeading): Boolean {
    for (index in 0 until first.start) if (!text[index].isWhitespace()) return true
    return false
}

private class SequenceState {
    var last: Int? = null
    val seen = HashSet<Int>()

    fun clear() {
        last = null
        seen.clear()
    }

    /**
     * What [number] says about the order, then remembered as the latest. A heading that is a further part of the chapter
     * before it ([continuesPart]: `第1章 標題(2)` after `第1章 標題(1)`) repeats its number on purpose and says nothing.
     */
    fun check(number: Int, continuesPart: Boolean = false): Set<TextOutlineSuspicion> {
        if (continuesPart && last == number) return emptySet()
        val found = HashSet<TextOutlineSuspicion>()
        if (last?.let { number <= it } == true) found += TextOutlineSuspicion.NUMBER_OUT_OF_ORDER
        if (!seen.add(number)) found += TextOutlineSuspicion.DUPLICATE_NUMBER
        last = number
        return found
    }
}

private fun sizeSuspicions(body: Int, medianBody: Int, options: TextOutlineOptions): Set<TextOutlineSuspicion> {
    val found = HashSet<TextOutlineSuspicion>()
    if (body < options.minimumChapterChars) found += TextOutlineSuspicion.VERY_SHORT
    if (body > LONG_BODY_FACTOR * medianBody && body > LONG_BODY_MINIMUM_CHARS) found += TextOutlineSuspicion.VERY_LONG
    return found
}

private fun headingEntries(
    text: CharSequence,
    accepted: List<AcceptedHeading>,
    options: TextOutlineOptions,
    cancellationCheckpoint: () -> Unit,
): List<TextOutlineEntry> {
    var headings = capHeadings(accepted, options.maximumEntries)
    var leading = hasLeadingText(text, headings.first())
    if (headings.size + (if (leading) 1 else 0) > options.maximumEntries) {
        headings = capHeadings(accepted, options.maximumEntries - 1)
        leading = hasLeadingText(text, headings.first())
    }
    val bodies = headings.mapIndexed { index, heading ->
        (headings.getOrNull(index + 1)?.start ?: text.length) - heading.bodyStart
    }
    val medianBody = bodies.sorted()[bodies.size / 2]
    val entries = ArrayList<TextOutlineEntry>(headings.size + 1)
    if (leading) {
        entries += TextOutlineEntry(
            startUtf16 = 0,
            endUtf16 = headings.first().start,
            title = "",
            level = TextOutlineLevel.CHAPTER,
            confidence = 1.0,
            source = TextOutlineEntrySource.LEADING_TEXT,
            suspicions = emptySet(),
        )
    }
    val chapterSequence = SequenceState()
    val volumeSequence = SequenceState()
    val inlineVolume = InlineVolumeTracker()
    headings.forEachIndexed { index, heading ->
        if (index % OUTLINE_CHECKPOINT_LINES == 0) cancellationCheckpoint()
        val suspicions = LinkedHashSet<TextOutlineSuspicion>()
        val sequence = if (heading.level == TextOutlineLevel.VOLUME) volumeSequence else chapterSequence
        if (inlineVolume.changesWith(heading.candidate.parsed)) chapterSequence.clear()
        inlineVolume.advance(heading.candidate.parsed, heading.level)
        heading.candidate.parsed.number?.let {
            suspicions += sequence.check(it, continuesPart = endsWithPartMarker(heading.candidate.parsed.title))
        }
        if (heading.level == TextOutlineLevel.VOLUME) chapterSequence.clear()
        suspicions += sizeSuspicions(bodies[index], medianBody, options)
        if (heading.confidence < lowConfidenceBelow(options)) suspicions += TextOutlineSuspicion.LOW_CONFIDENCE
        entries += TextOutlineEntry(
            startUtf16 = heading.start,
            endUtf16 = headings.getOrNull(index + 1)?.start ?: text.length,
            title = heading.candidate.parsed.title,
            level = heading.level,
            confidence = heading.confidence,
            source = TextOutlineEntrySource.HEADING,
            suspicions = suspicions,
            volumeTitle = heading.candidate.parsed.volumeTitle,
        )
    }
    return entries
}

/** Sections of about [TextOutlineOptions.fallbackSectionChars], each cut at a paragraph boundary. */
internal fun sizeFallbackEntries(
    text: CharSequence,
    options: TextOutlineOptions,
    cancellationCheckpoint: () -> Unit,
): List<TextOutlineEntry> {
    val size = options.fallbackSectionChars
    val sections = ArrayList<Int>()
    var position = 0
    // A remainder under 1.5 sections stays one section, so no section is tiny.
    while (text.length.toLong() - position >= size + size / 2L && sections.size < options.maximumEntries - 1) {
        cancellationCheckpoint()
        val cut = cutAtParagraphBoundary(text, position + size, size / 2)
        if (cut >= text.length) break
        sections += cut
        position = cut
    }
    val starts = listOf(0) + sections
    return starts.mapIndexed { index, start ->
        TextOutlineEntry(
            startUtf16 = start,
            endUtf16 = starts.getOrNull(index + 1) ?: text.length,
            title = "",
            level = TextOutlineLevel.CHAPTER,
            confidence = 0.0,
            source = TextOutlineEntrySource.SIZE_FALLBACK,
            suspicions = emptySet(),
        )
    }
}

/**
 * The first start of a paragraph at or after [target], looking at most [window] characters on for a
 * blank line; failing that the start of the next line; failing that the end of the text.
 */
internal fun cutAtParagraphBoundary(text: CharSequence, target: Int, window: Int): Int {
    var newline = text.indexOfChar('\n', target)
    val lineBreakCut = if (newline < 0) text.length else newline + 1
    val limit = target + window
    var cut: Int? = null
    while (cut == null && newline in 0 until limit) {
        cut = cutAfterBlankLine(text, newline)
        newline = text.indexOfChar('\n', newline + 1)
    }
    return cut ?: lineBreakCut
}

/** Where the paragraph after the line break at [newline] starts, when the line after it is blank. */
private fun cutAfterBlankLine(text: CharSequence, newline: Int): Int? {
    var next = newline + 1
    while (next < text.length && text[next] != '\n' && text[next].isWhitespace()) next++
    return when {
        next >= text.length -> text.length
        text[next] == '\n' -> next + 1
        else -> null
    }
}

private const val OUTLINE_CHECKPOINT_LINES: Int = 4096
private const val OUTLINE_MAX_LINE_CHARS: Int = 160
private const val CLUSTER_MIN_SIZE: Int = 3
private const val CLUSTER_MAX_STEP: Int = 3
private const val CLUSTER_REGULAR_PERCENT: Int = 80
private const val PERCENT: Int = 100
private const val FAMILY_KEY_PREFIX: String = "F|"
private const val BARE_CLUSTER_MIN_SIZE: Int = 5
private const val BARE_MIN_MEDIAN_GAP_CHARS: Int = 250
private const val BARE_SCENE_NAMED_MINIMUM: Int = 20
private const val BARE_SCENE_FACTOR: Int = 5
private const val NUMBER_RUN_AHEAD: Int = 2
private const val CONTINUITY_START: Double = 0.5
private const val CONTINUITY_SMALL_GAP: Double = 0.4
private const val CONTINUITY_REPEAT: Double = -0.5
private const val LOW_CONFIDENCE_MARGIN: Double = 0.15
private const val LONG_BODY_FACTOR: Int = 8
private const val LONG_BODY_MINIMUM_CHARS: Int = 30_000
private const val STRONG_ENDERS: String = "。.，,；;"
private const val MILD_ENDERS: String = "！？!?…」』\"”"
