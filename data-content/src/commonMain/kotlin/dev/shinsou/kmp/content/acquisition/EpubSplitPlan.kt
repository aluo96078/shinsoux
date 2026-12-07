package dev.shinsou.kmp.content.acquisition

import dev.shinsou.kmp.crypto.Sha256
import dev.shinsou.kmp.domain.content.ContentRepresentation
import dev.shinsou.kmp.domain.content.EpubPackageNavigationKind
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * One chapter of an [EpubSplitPlan]: the spine documents [firstSpineIndex] to [lastSpineIndexInclusive],
 * of the full spine of the EPUB.
 *
 * [title] may be blank only for [TextSplitChapterKind.LEADING] and [TextSplitChapterKind.PART] chapters:
 * data-content holds no localized strings, so naming those is up to the UI. [partNumber] is the 1-based
 * number of a PART chapter and null for the others.
 */
@Serializable
public data class EpubSplitChapter(
    val firstSpineIndex: Int,
    val lastSpineIndexInclusive: Int,
    val title: String,
    val kind: TextSplitChapterKind = TextSplitChapterKind.HEADING,
    val partNumber: Int? = null,
) {
    init {
        require(firstSpineIndex >= 0) { "EPUB split chapter start must be non-negative" }
        require(lastSpineIndexInclusive >= firstSpineIndex) { "EPUB split chapter must hold a spine document" }
        require(title.length <= MAX_SPLIT_TITLE_CHARS && title.none(Char::isISOControl)) {
            "EPUB split chapter title must be bounded and printable"
        }
        require(title.isNotBlank() || kind != TextSplitChapterKind.HEADING) { "A heading chapter needs a title" }
        require((kind == TextSplitChapterKind.PART) == (partNumber != null)) {
            "Only a part chapter has a part number, and it must have one"
        }
        require(partNumber == null || partNumber >= 1) { "EPUB split chapter part number is 1-based" }
    }

    /** The number of spine documents in the chapter. */
    public val documentCount: Int get() = lastSpineIndexInclusive - firstSpineIndex + 1
}

/**
 * How an EPUB is cut into chapters (docs/architecture/0009 section 3.7): contiguous ranges of its
 * spine, which together cover all of it. Stored like [TextSplitPlan] in `Acquisition.splitPlanJson`
 * (the origin tells which of the two it is), and its [digest] is what [splitImportId] adds to the
 * import id of the file, so the same file cut the same way is the same publication on every device.
 */
@Serializable
public data class EpubSplitPlan(
    val detectorVersion: Int,
    val chapters: List<EpubSplitChapter>,
    val userAdjusted: Boolean = false,
) {
    init {
        require(detectorVersion >= 0) { "Detector version must be non-negative" }
        require(chapters.isNotEmpty()) { "An EPUB split plan needs at least one chapter" }
        require(chapters.size <= MAX_TEXT_SPLIT_CHAPTERS) { "An EPUB split plan has too many chapters" }
        require(chapters.first().firstSpineIndex == 0) { "The first EPUB split chapter must start at 0" }
        require(chapters.zipWithNext().all { (left, right) -> right.firstSpineIndex == left.lastSpineIndexInclusive + 1 }) {
            "EPUB split chapters must be contiguous and ascending"
        }
    }

    /** The number of spine documents the chapters cover. */
    public val spineSize: Int get() = chapters.last().lastSpineIndexInclusive + 1

    /** Throws [IllegalArgumentException] unless the chapters cover exactly a spine of [spineDocumentCount]. */
    public fun validateAgainst(spineDocumentCount: Int) {
        require(spineSize == spineDocumentCount) { "The EPUB split does not cover the spine of the book" }
    }

    /** The plan as the stable JSON [digest] is taken of: fixed field order, no nulls, no whitespace. */
    public fun canonicalJson(): String = CANONICAL_EPUB_PLAN_JSON.encodeToString(serializer(), this)

    /** Lowercase SHA-256 hex of [canonicalJson]. */
    public fun digest(): String = Sha256.hex(canonicalJson().encodeToByteArray())

    /**
     * The stable import id of the publication this plan makes of the file whose own import id is
     * [baseStableImportId]: `<base>#epub-split-v1:<digest>` for two or more chapters, and
     * [baseStableImportId] itself for one, which keeps the book the one an unsplit import makes.
     */
    public fun splitImportId(baseStableImportId: String): String =
        if (chapters.size >= 2) "$baseStableImportId$EPUB_SPLIT_IMPORT_ID_MARKER${digest()}" else baseStableImportId

    /** Whether [other] has the same chapters; the detector's flags do not count, and any one-chapter plans are alike. */
    public fun sameChaptersAs(other: EpubSplitPlan): Boolean =
        chapters.size == 1 && other.chapters.size == 1 && spineSize == other.spineSize || chapters == other.chapters

    /**
     * The plan with every pair of neighbouring chapters made one (the first of the pair gives the
     * title), which halves it: what an import falls back to when its chapters do not fit the store.
     * A plan of one chapter stays as it is.
     */
    public fun mergedPairs(): EpubSplitPlan {
        if (chapters.size < 2) return this
        var parts = 0
        val merged = chapters.chunked(2).map { pair ->
            val first = pair.first()
            val last = pair.last()
            first.copy(
                lastSpineIndexInclusive = last.lastSpineIndexInclusive,
                partNumber = if (first.kind == TextSplitChapterKind.PART) ++parts else null,
            )
        }
        return copy(chapters = merged)
    }

    /**
     * The plan with the chapter [index] cut into [parts] chapters of (nearly) as many spine documents each, in order, or null when the chapter
     * has fewer documents than that: what an import falls back to when the metadata of one chapter alone is more than a stored row holds
     * (a chapter of a hundred documents with a hundred pictures each). The first part keeps the chapter's title and kind, the others are
     * titled `<title> (2)`, `(3)` and so on (a chapter without a title of its own, or a part, gives numbered parts).
     */
    public fun splittingChapter(index: Int, parts: Int): EpubSplitPlan? {
        val chapter = chapters[index]
        if (parts < 2 || chapter.documentCount < parts || chapters.size - 1 + parts > MAX_TEXT_SPLIT_CHAPTERS) return null
        val size = chapter.documentCount / parts
        val extra = chapter.documentCount % parts
        var first = chapter.firstSpineIndex
        val pieces = (0 until parts).map { part ->
            val count = size + if (part < extra) 1 else 0
            val piece = if (part == 0) {
                chapter.copy(lastSpineIndexInclusive = first + count - 1)
            } else if (chapter.kind == TextSplitChapterKind.HEADING) {
                chapter.copy(
                    firstSpineIndex = first,
                    lastSpineIndexInclusive = first + count - 1,
                    title = continuedTitle(chapter.title, part + 1),
                )
            } else {
                EpubSplitChapter(first, first + count - 1, "", TextSplitChapterKind.PART, partNumber = 1)
            }
            first += count
            piece
        }
        var numbered = 0
        val all = (chapters.subList(0, index) + pieces + chapters.subList(index + 1, chapters.size)).map { candidate ->
            if (candidate.kind == TextSplitChapterKind.PART) candidate.copy(partNumber = ++numbered) else candidate
        }
        return copy(chapters = all)
    }

    private fun continuedTitle(title: String, number: Int): String {
        val suffix = " ($number)"
        val room = MAX_SPLIT_TITLE_CHARS - suffix.length
        val cut = if (title.length > room) title.take(room).let { if (it.last().isHighSurrogate()) it.dropLast(1) else it }.trimEnd() else title
        return cut + suffix
    }

    public companion object {
        /** The plan [canonicalJson] wrote. Throws [IllegalArgumentException] when [json] is not one. */
        public fun fromCanonicalJson(json: String): EpubSplitPlan = try {
            CANONICAL_EPUB_PLAN_JSON.decodeFromString(serializer(), json)
        } catch (failure: kotlinx.serialization.SerializationException) {
            throw IllegalArgumentException("Not an EPUB split plan", failure)
        }

        /** The import id of the file itself, without the plan [splitImportId] adds to it. */
        public fun baseImportId(stableImportId: String): String =
            stableImportId.substringBefore(EPUB_SPLIT_IMPORT_ID_MARKER)

        /** The plan that keeps a book of [spineDocumentCount] spine documents as one chapter. */
        public fun single(spineDocumentCount: Int): EpubSplitPlan = EpubSplitPlan(
            detectorVersion = EPUB_SPLIT_PLANNER_VERSION,
            chapters = listOf(
                EpubSplitChapter(0, spineDocumentCount - 1, "", TextSplitChapterKind.LEADING),
            ),
        )

        /**
         * The default plan of [metadata]'s book, cut by its navigation:
         *
         * - The EPUB 3 navigation document is used first, then the NCX: the first one that gives two
         *   or more chapters. Each navigation point that is a linear spine document starts a chapter
         *   at it, and ends it before the next such document; points into one document collapse to the
         *   first of them, and a point to a non-linear document starts nothing (those stay with the
         *   chapter they follow). A nested navigation is cut by its top-level points when they give
         *   two or more chapters, and by every point otherwise.
         * - Linear documents before the first point make a leading chapter ([TextSplitChapterKind.LEADING]).
         * - Without such a navigation, a book of more than two linear documents is cut into numbered
         *   parts ([TextSplitChapterKind.PART]), one document each, where a document under
         *   [MIN_SUBSTANTIAL_DOCUMENT_BYTES] (by [documentByteSizes], one per spine document, when
         *   given) is joined to the one after it so no part is a fragment; a book with fewer is one chapter.
         *
         * A plan of one chapter ([single]) is what a book that cannot be cut gets.
         */
        public fun fromPackage(metadata: EpubPackageMetadata, documentByteSizes: List<Long>? = null): EpubSplitPlan =
            plan(
                spineHrefs = metadata.spine.map(EpubSpineDeclaration::resolvedHref),
                linear = BooleanArray(metadata.spine.size) { metadata.spine[it].linear },
                maps = metadata.navigation.map { map ->
                    map.kind to map.points.map { PointInput(it.resolvedHref, it.label, it.level) }
                },
                documentByteSizes = documentByteSizes,
            )

        /** [fromPackage] for the book a stored representation holds (a book imported before it was cut by chapters). */
        public fun fromRepresentation(
            representation: ContentRepresentation.EpubSpine,
            documentByteSizes: List<Long>? = null,
        ): EpubSplitPlan = plan(
            spineHrefs = representation.documents.map { it.href },
            linear = BooleanArray(representation.documents.size) { representation.documents[it].linear },
            maps = representation.packageGraph.navigation.map { document ->
                val kind = when (document.kind) {
                    EpubPackageNavigationKind.EPUB3_NAV -> EpubNavigationKind.EPUB3_NAV
                    EpubPackageNavigationKind.NCX -> EpubNavigationKind.NCX
                }
                kind to document.points.map { PointInput(it.resolvedHref, it.label, it.level) }
            },
            documentByteSizes = documentByteSizes,
        )

        private class PointInput(val href: String?, val label: String, val level: Int?)

        private fun plan(
            spineHrefs: List<String>,
            linear: BooleanArray,
            maps: List<Pair<EpubNavigationKind, List<PointInput>>>,
            documentByteSizes: List<Long>?,
        ): EpubSplitPlan {
            require(documentByteSizes == null || documentByteSizes.size == spineHrefs.size) {
                "One byte size per spine document is needed"
            }
            val firstIndexByHref = HashMap<String, Int>()
            spineHrefs.forEachIndexed { index, href -> firstIndexByHref.getOrPut(href) { index } }
            val ordered = maps.filter { it.first == EpubNavigationKind.EPUB3_NAV } +
                maps.filter { it.first == EpubNavigationKind.NCX }
            for ((_, rawPoints) in ordered) {
                val points = rawPoints.mapNotNull { point ->
                    val index = point.href?.let(firstIndexByHref::get)
                    val label = sanitizeSplitTitle(point.label).takeIf(String::isNotEmpty)
                    if (index == null || label == null || !linear[index]) null else NavigationStart(index, label, point.level)
                }
                val topLevel = points.filter { it.level == null }
                val candidates = if (topLevel.size == points.size) listOf(points) else listOf(topLevel, points)
                for (candidate in candidates) {
                    val chapters = chaptersFromStarts(collapse(candidate), linear)
                    if (chapters.size >= 2) return EpubSplitPlan(EPUB_SPLIT_PLANNER_VERSION, thinned(chapters, spineHrefs.size))
                }
            }
            return partsPerDocument(linear, documentByteSizes) ?: single(spineHrefs.size)
        }

        private class NavigationStart(val spineIndex: Int, val title: String, val level: Int?)

        /** One start per spine document (the first point into it), in spine order. */
        private fun collapse(points: List<NavigationStart>): List<NavigationStart> =
            points.distinctBy(NavigationStart::spineIndex).sortedBy(NavigationStart::spineIndex)

        private fun chaptersFromStarts(starts: List<NavigationStart>, linear: BooleanArray): List<EpubSplitChapter> {
            if (starts.isEmpty()) return emptyList()
            val chapters = ArrayList<EpubSplitChapter>(starts.size + 1)
            var firstStart = starts.first().spineIndex
            // Documents before the first point: a chapter of their own, or the first chapter's when none is linear.
            if (firstStart > 0 && (0 until firstStart).any { linear[it] }) {
                chapters += EpubSplitChapter(0, firstStart - 1, "", TextSplitChapterKind.LEADING)
            } else {
                firstStart = 0
            }
            starts.forEachIndexed { index, start ->
                val first = if (index == 0) firstStart else start.spineIndex
                val last = (starts.getOrNull(index + 1)?.spineIndex ?: linear.size) - 1
                chapters += EpubSplitChapter(first, last, start.title, TextSplitChapterKind.HEADING)
            }
            return chapters
        }

        /** [chapters] cut down to [MAX_TEXT_SPLIT_CHAPTERS] by joining neighbours, for a book with an enormous navigation. */
        internal fun thinned(chapters: List<EpubSplitChapter>, spineSize: Int): List<EpubSplitChapter> {
            if (chapters.size <= MAX_TEXT_SPLIT_CHAPTERS) return chapters
            val group = (chapters.size + MAX_TEXT_SPLIT_CHAPTERS - 1) / MAX_TEXT_SPLIT_CHAPTERS
            var parts = 0
            return chapters.chunked(group).map { part ->
                val joined = part.first().copy(lastSpineIndexInclusive = part.last().lastSpineIndexInclusive)
                // The parts that are left are numbered 1, 2, 3 ... again, not by the part each chunk began with.
                if (joined.kind == TextSplitChapterKind.PART) joined.copy(partNumber = ++parts) else joined
            }.also { check(it.last().lastSpineIndexInclusive == spineSize - 1) }
        }

        private fun partsPerDocument(linear: BooleanArray, documentByteSizes: List<Long>?): EpubSplitPlan? {
            val linearIndexes = linear.indices.filter { linear[it] }
            if (linearIndexes.size <= 2) return null
            // Groups of linear documents: each closes once it holds a substantial amount.
            val groups = ArrayList<List<Int>>()
            val current = ArrayList<Int>()
            var bytes = 0L
            linearIndexes.forEach { index ->
                current += index
                bytes += documentByteSizes?.get(index) ?: MIN_SUBSTANTIAL_DOCUMENT_BYTES
                if (bytes >= MIN_SUBSTANTIAL_DOCUMENT_BYTES) {
                    groups += current.toList()
                    current.clear()
                    bytes = 0L
                }
            }
            // What is left is a fragment: it joins the last part.
            if (current.isNotEmpty()) {
                if (groups.isEmpty()) groups += current.toList() else groups[groups.lastIndex] = groups.last() + current
            }
            return groups.takeIf { it.size >= 2 }?.let { parts ->
                val chapters = parts.mapIndexed { index, group ->
                    // The first part also holds any non-linear documents before it; each part holds those that follow it.
                    val first = if (index == 0) 0 else group.first()
                    val last = (parts.getOrNull(index + 1)?.first() ?: linear.size) - 1
                    EpubSplitChapter(first, last, "", TextSplitChapterKind.PART, partNumber = index + 1)
                }
                EpubSplitPlan(EPUB_SPLIT_PLANNER_VERSION, thinned(chapters, linear.size))
            }
        }
    }
}

/** The version of the rules that cut an EPUB by its navigation; part of every plan, so a later rule set can be told apart. */
public const val EPUB_SPLIT_PLANNER_VERSION: Int = 1

/** A spine document shorter than this is no chapter of its own when a book has no navigation to cut it by. */
public const val MIN_SUBSTANTIAL_DOCUMENT_BYTES: Long = 4_096L

internal const val EPUB_SPLIT_IMPORT_ID_MARKER: String = "#epub-split-v1:"

private val CANONICAL_EPUB_PLAN_JSON = Json {
    encodeDefaults = true
    explicitNulls = false
    ignoreUnknownKeys = false
}
