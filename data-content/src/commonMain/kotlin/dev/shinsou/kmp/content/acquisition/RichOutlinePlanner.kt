package dev.shinsou.kmp.content.acquisition


/** The version of the rules of [RichOutlinePlanner]; part of every plan it makes that is not the detector's. */
public const val RICH_OUTLINE_PLANNER_VERSION: Int = 1

/** A navigation point as the planner takes it: the document (href of the package) and fragment it leads to, and its label. */
public class RichNavigationPoint(
    public val resolvedHref: String?,
    public val fragment: String?,
    public val label: String,
    /** Nesting depth below the top level; null for a top-level point. */
    public val level: Int?,
)

/** One navigation document (the EPUB 3 nav, or the NCX) of a book. */
public class RichNavigationMap(public val kind: EpubNavigationKind, public val points: List<RichNavigationPoint>)

/**
 * The spine of a book as the planner takes it: the href of each document and whether it is linear, in order, one
 * each per spine document of [RichBook.documents].
 */
public class RichSpineInput(public val hrefs: List<String>, public val linear: List<Boolean>) {
    init {
        require(hrefs.size == linear.size) { "One linear flag per spine document is needed" }
    }
}

/**
 * The plans [planRichOutline] found for a book, the one a book is cut by unless the user chooses another first
 * ([defaultPlan]) and the others it can be cut by ([plans], the preferred first). The detector plan is always one.
 */
public class RichOutlinePlans internal constructor(public val plans: List<TextSplitPlan>) {
    init {
        require(plans.isNotEmpty()) { "A rich book can always be cut by the detector" }
        require(plans.map { it.source }.distinct().size == plans.size) { "One plan for each source" }
    }

    public val defaultPlan: TextSplitPlan get() = plans.first()

    /** The plan [source] makes, or null when that source cannot cut this book. */
    public fun planFor(source: TextSplitPlanSource): TextSplitPlan? = plans.firstOrNull { it.source == source }
}

/**
 * Plans the chapters of the rich [book] (docs/architecture/0010 section 3.8), by what is most reliable first:
 *
 * 1. The EPUB navigation (the nav document first, then the NCX), when every target of the points it is cut by
 *    resolves to a place of the text, it gives two or more chapters, and no more than half of them are shorter than
 *    [NAVIGATION_MIN_CHAPTER_CHARS]. A nested navigation is cut at its deepest level that still gives chapters of
 *    a fair size (a median of at least [NAVIGATION_NESTED_MIN_MEDIAN_CHARS]): a book of parts and chapters is cut
 *    by its chapters, not by its parts, and one of chapters and short sections by its chapters.
 * 2. The heading elements: the deepest of `h1`-`h3` and `h1`-`h2` that gives two or more chapters whose median length
 *    is at least [NAVIGATION_NESTED_MIN_MEDIAN_CHARS] (the chapters of a book of parts), or else the highest of `h1`,
 *    `h1`-`h2` and `h1`-`h3` that gives two or more chapters whose median length is at least [HEADINGS_MIN_MEDIAN_CHARS].
 * 3. The text outline detector, on the text without what the rich reading added (the plan [detectorSplitPlan] makes).
 *
 * A plan of 1 or 2 that has a chapter of over [POOR_PLAN_HUGE_CHARS] characters or less than a quarter of the chapters the detector finds
 * is poor: it is offered after the detector's plan (docs/reports/0013: a navigation with one valid point cut a 570,000-character book in two).
 *
 * A chapter whose first text is the heading that starts it also takes the pictures that stand before it in the same
 * spine document (the plate of a chapter title page). The plans are deterministic. Pure; [cancellationCheckpoint]
 * is called often and may throw.
 */
public fun planRichOutline(
    book: RichBookContent,
    spine: RichSpineInput,
    navigation: List<RichNavigationMap>,
    cancellationCheckpoint: () -> Unit = {},
): RichOutlinePlans = RichOutlinePlanner(book, spine, navigation, cancellationCheckpoint).plans()

/** The shortest chapter a navigation may mostly give: more short ones than this share make it no plan. */
public const val NAVIGATION_MIN_CHAPTER_CHARS: Int = 200

/** The median chapter length at which cutting by a level of a nested navigation below the top one is a plan. */
public const val NAVIGATION_NESTED_MIN_MEDIAN_CHARS: Int = 2_000

/** The median chapter length at which cutting by headings is a plan. */
public const val HEADINGS_MIN_MEDIAN_CHARS: Int = 1_000

/** A chapter of a navigation or headings plan longer than this (visible characters) is a sign the plan misses the book's chapters. */
private const val POOR_PLAN_HUGE_CHARS: Int = 100_000

/** A plan with at most this share (1 / factor) of the chapters the detector finds is poor. */
private const val POOR_PLAN_CHAPTER_FACTOR: Int = 4

private const val CHECKPOINT_EVERY = 1024

private class RichOutlinePlanner(
    private val book: RichBookContent,
    private val spine: RichSpineInput,
    private val navigation: List<RichNavigationMap>,
    private val checkpoint: () -> Unit,
) {
    private val text: CharSequence = book.text
    private val firstIndexByHref: Map<String, Int> = HashMap<String, Int>().also { map ->
        spine.hrefs.forEachIndexed { index, href -> map.getOrPut(href) { index } }
    }

    /** A place a chapter may start at, with its title; [offset] is a line start of the text. */
    private class Start(val offset: Int, val title: String)

    private sealed interface Resolved {
        class At(val start: Start) : Resolved
        data object Skipped : Resolved
        data object Unresolved : Resolved
    }

    fun plans(): RichOutlinePlans {
        val detector = detectorPlan()
        val (poor, good) = listOfNotNull(navigationPlan(), headingsPlan()).partition { isPoor(it, detector) }
        // A plan of the navigation or the headings that is a few huge chapters where the text has many is offered after the detector's.
        return RichOutlinePlans(good + detector + poor)
    }

    /**
     * Whether [plan] cuts the book worse than [detector] does: the detector finds more chapters and [plan] has a chapter of more than
     * [POOR_PLAN_HUGE_CHARS] visible characters, or fewer than a quarter of them. A navigation with one valid point is two chapters of
     * a book that has hundreds of `Chapter N` lines.
     */
    private fun isPoor(plan: TextSplitPlan, detector: TextSplitPlan): Boolean {
        // The pieces the detector cut a long chapter into by size are not chapters it found.
        val found = detector.chapters.count { it.kind == TextSplitChapterKind.HEADING && !isContinuationTitle(it.title) }
        if (found <= plan.chapters.size) return false
        checkpoint()
        val huge = plan.chapters.indices.any { visibleChars(plan.chapters, it) > POOR_PLAN_HUGE_CHARS }
        return huge || plan.chapters.size * POOR_PLAN_CHAPTER_FACTOR <= found
    }

    // ---- The detector ----

    private fun detectorPlan(): TextSplitPlan {
        val plan = book.detectorSplitPlan(checkpoint)
        val chapters = ArrayList<TextSplitChapter>(plan.chapters.size)
        plan.chapters.forEachIndexed { index, chapter ->
            if (index % CHECKPOINT_EVERY == 0) checkpoint()
            val start = if (index == 0) 0 else moveToDocumentStart(chapter.startUtf16)
            // A start moved back never passes the start of the chapter before it (that one has text in the way).
            if (chapters.isEmpty() || start > chapters.last().startUtf16) chapters += chapter.copy(startUtf16 = start)
        }
        return plan.copy(chapters = chapters).let { if (book.isLarge) cutByLargeRulesOrBySize(it) else it }
    }

    /**
     * The plan of a book too large to hold under the large-text rules ([enforcingLargeTextRules]): a chapter longer than a chapter may
     * be is cut again. A plan the library cannot store (too many chapters, an outline over the store's row) is null, and the book is
     * then cut by size alone with sections twice as long as the last try, as a large text is (docs/architecture/0011 section 3.3).
     */
    private fun cutByLargeRules(plan: TextSplitPlan): TextSplitPlan? =
        try {
            plan.enforcingLargeTextRules(text, checkpoint)
        } catch (_: TextSplitTooLargeException) {
            null
        }

    private fun cutByLargeRulesOrBySize(plan: TextSplitPlan): TextSplitPlan {
        cutByLargeRules(plan)?.let { return it }
        var sectionChars = largeTextFallbackSectionChars(text.length)
        repeat(LargeTextRules.MAX_ATTEMPTS) { _ ->
            val bySize = TextSplitPlan.fromOutline(sizeOnlyLargeOutline(text, sectionChars, checkpoint), text)
            cutByLargeRules(bySize)?.let { return it }
            sectionChars = minOf(sectionChars.toLong() * LargeTextRules.SECTION_GROWTH_FACTOR, maxOf(text.length, 1).toLong()).toInt()
        }
        error("A large book could not be cut into a plan the library can store")
    }

    // ---- The navigation ----

    private fun navigationPlan(): TextSplitPlan? {
        val ordered = navigation.filter { it.kind == EpubNavigationKind.EPUB3_NAV } +
            navigation.filter { it.kind == EpubNavigationKind.NCX }
        for (map in ordered) {
            // The deepest level first: the points down to it, then those down to the level above, up to the top level.
            val deepest = map.points.maxOfOrNull { depthOf(it) } ?: continue
            for (depth in deepest downTo 0) {
                checkpoint()
                val plan = navigationCandidate(map.points.filter { depthOf(it) <= depth }, nested = depth > 0)
                if (plan != null) return plan
            }
        }
        return null
    }

    private fun depthOf(point: RichNavigationPoint): Int = point.level ?: 0

    /** The plan [points] make; when [nested] (a level below the top one), only when its chapters are of a fair size. */
    private fun navigationCandidate(points: List<RichNavigationPoint>, nested: Boolean): TextSplitPlan? {
        val chapters = resolveAll(points)?.let(::chaptersFrom)
            ?.takeIf { it.size >= 2 && !mostlyShort(it) }
            ?.takeIf { !nested || median(it.indices.map { index -> visibleChars(it, index) }.sorted()) >= NAVIGATION_NESTED_MIN_MEDIAN_CHARS }
        return chapters?.let { planOf(TextSplitPlanSource.NAVIGATION, it) }
    }

    /** Where each point starts a chapter; null when one cannot be found: the navigation says something this reading cannot follow. */
    private fun resolveAll(points: List<RichNavigationPoint>): List<Start>? {
        val starts = ArrayList<Start>(points.size)
        for (point in points) {
            when (val resolved = resolve(point)) {
                is Resolved.At -> starts += resolved.start
                Resolved.Skipped -> Unit
                Resolved.Unresolved -> return null
            }
        }
        return starts
    }

    /** More than half of [chapters] are shorter than [NAVIGATION_MIN_CHAPTER_CHARS]. */
    private fun mostlyShort(chapters: List<TextSplitChapter>): Boolean =
        chapters.indices.count { visibleChars(chapters, it) < NAVIGATION_MIN_CHAPTER_CHARS } * 2 > chapters.size

    private fun resolve(point: RichNavigationPoint): Resolved {
        val index = point.resolvedHref?.let(firstIndexByHref::get) ?: return Resolved.Unresolved
        val label = sanitizeSplitTitle(point.label)
        return when {
            // A point to a document that is not linear starts nothing: that document stays with the chapter it follows.
            !spine.linear[index] || label.isEmpty() -> Resolved.Skipped
            else -> offsetOf(index, point.fragment?.takeIf { it.isNotEmpty() })
                ?.let { moveToDocumentStart(lineStart(it)) }
                // A point at the very end of the text (an empty last document) starts no chapter.
                ?.let { start -> if (start >= text.length) Resolved.Skipped else Resolved.At(Start(start, label)) }
                ?: Resolved.Unresolved
        }
    }

    /** The offset of the text where the point into spine document [index] (at [fragment], or its start) leads; null when there is none. */
    private fun offsetOf(index: Int, fragment: String?): Int? =
        if (fragment == null) {
            book.documents.getOrNull(index)?.startUtf16
        } else {
            book.anchorOffset("$index#$fragment") ?: book.anchorOffset("$index#${percentDecode(fragment)}")
        }

    // ---- The headings ----

    private fun headingsPlan(): TextSplitPlan? {
        val headings = book.headings()
        if (headings.isEmpty()) return null
        val deeper = (MAX_RICH_HEADING_LEVEL downTo 2).firstNotNullOfOrNull { level ->
            checkpoint()
            headingsUpTo(level, headings, NAVIGATION_NESTED_MIN_MEDIAN_CHARS)
        }
        return deeper ?: (1..MAX_RICH_HEADING_LEVEL).firstNotNullOfOrNull { level ->
            checkpoint()
            headingsUpTo(level, headings, HEADINGS_MIN_MEDIAN_CHARS)
        }
    }

    /** The plan the headings of [headings] up to [level] make, when its chapters have a median length of [minMedian] or more. */
    private fun headingsUpTo(level: Int, headings: List<RichHeading>, minMedian: Int): TextSplitPlan? {
        val starts = headings.filter { it.level <= level }.mapNotNull { block ->
            val title = sanitizeSplitTitle(text.substring(block.start, block.end).replace(OBJECT_CHARACTER.toString(), ""))
            if (title.isEmpty()) null else Start(moveToDocumentStart(block.start), title)
        }
        val chapters = chaptersFrom(starts)?.takeIf { it.size >= 2 } ?: return null
        val lengths = chapters.indices.map { visibleChars(chapters, it) }.sorted()
        return if (median(lengths) >= minMedian) planOf(TextSplitPlanSource.HEADINGS, chapters) else null
    }

    // ---- Chapters ----

    /** The chapters that start at [starts] (in any order; the first of two at one place gives the title), or null for too many. */
    private fun chaptersFrom(starts: List<Start>): List<TextSplitChapter>? {
        val ordered = starts.filter { it.offset < text.length }.sortedBy { it.offset }.distinctBy { it.offset }
        if (ordered.isEmpty() || ordered.size + 1 > MAX_TEXT_SPLIT_CHAPTERS) return null
        val chapters = ArrayList<TextSplitChapter>(ordered.size + 1)
        if (ordered.first().offset > 0) chapters += TextSplitChapter(0, "", TextSplitChapterKind.LEADING)
        ordered.forEachIndexed { index, start ->
            chapters += TextSplitChapter(
                startUtf16 = if (index == 0 && chapters.isEmpty()) 0 else start.offset,
                title = start.title,
                kind = TextSplitChapterKind.HEADING,
            )
        }
        return chapters
    }

    /** The plan of [source] that cuts at [chapters]; null for a book too large to hold when the library could not store it. */
    private fun planOf(source: TextSplitPlanSource, chapters: List<TextSplitChapter>): TextSplitPlan? = TextSplitPlan(
        detectorVersion = TEXT_OUTLINE_DETECTOR_VERSION,
        chapters = chapters,
        userAdjusted = false,
        source = source,
        plannerVersion = RICH_OUTLINE_PLANNER_VERSION,
    ).let { if (book.isLarge) cutByLargeRules(it) else it }

    /** The characters of chapter [index] that are not space and not pictures. */
    private fun visibleChars(chapters: List<TextSplitChapter>, index: Int): Int {
        val start = chapters[index].startUtf16
        val end = chapters.getOrNull(index + 1)?.startUtf16 ?: text.length
        return book.visibleChars(start, end)
    }

    private fun median(sorted: List<Int>): Int = if (sorted.isEmpty()) 0 else sorted[sorted.size / 2]

    // ---- Where a chapter starts ----

    /** The start of the line of the text that holds [offset]. */
    private fun lineStart(offset: Int): Int {
        val at = offset.coerceIn(0, text.length)
        return if (at <= 0) 0 else text.lastIndexOf('\n', at - 1) + 1
    }

    /**
     * [start] moved back to the start of its spine document when a picture, and nothing but space and pictures, stands
     * before it in the document: the heading that starts a chapter is then the first text of its document, and the
     * plate of its title page belongs to it, not to the chapter before. Without a picture it stays where it is
     * (the blank lines before a heading end the chapter before, as in the detector's plans).
     */
    private fun moveToDocumentStart(start: Int): Int {
        val document = documentAt(start) ?: return start
        return if (onlyPicturesBetween(document, start)) document else start
    }

    /** Whether the text from [from] to [to] is a picture, or several, and space. */
    private fun onlyPicturesBetween(from: Int, to: Int): Boolean {
        var picture = false
        for (at in from until to) {
            val char = text[at]
            if (char == OBJECT_CHARACTER) picture = true else if (!char.isWhitespace()) return false
        }
        return picture
    }

    /** The start of the document with text that holds [offset]; null when none does. */
    private fun documentAt(offset: Int): Int? {
        val documents = book.documents
        var low = 0
        var high = documents.lastIndex
        var found = -1
        while (low <= high) {
            val mid = (low + high) ushr 1
            if (documents[mid].startUtf16 <= offset) {
                found = mid
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        // Skip the documents without text that end where this one starts.
        while (found >= 0 && documents[found].endUtf16 <= offset) found--
        return if (found >= 0 && documents[found].startUtf16 < documents[found].endUtf16) documents[found].startUtf16 else null
    }
}
