package dev.shinsou.kmp.local

import dev.shinsou.kmp.annotation.ContentAnnotation
import dev.shinsou.kmp.annotation.ContentAnnotationState
import dev.shinsou.kmp.annotation.ContentAnnotationStore
import dev.shinsou.kmp.content.acquisition.TextSplitPlan
import dev.shinsou.kmp.content.acquisition.enforcingLargeTextRules
import dev.shinsou.kmp.contract.LocalResplitResult
import dev.shinsou.kmp.data.ShinsouRepository
import dev.shinsou.kmp.domain.content.PlainTextNavigation
import dev.shinsou.kmp.domain.model.Chapter
import dev.shinsou.kmp.domain.model.Manga
import dev.shinsou.kmp.domain.model.PublicationKey
import dev.shinsou.kmp.domain.model.ReadingLocator
import dev.shinsou.kmp.domain.model.ReadingRange
import dev.shinsou.kmp.domain.model.TextQuote
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** A run stopped because the reader opened the title it was about to replace; nothing lasting was written. */
internal class LocalTitleOpenedException : Exception("The title was opened in the reader while it was converted")

/** What the resplitter needs of the import machinery of [LocalContentManager]. */
internal class ResplitLibraryHooks(
    /** Commits and writes the rows of a prepared title; [LocalContentManager.importIntoLibrary]. */
    val importNew: suspend (LibraryWrites, suspend () -> PreparedTypedImport) -> LibraryChange,
    /** Takes back what the title's library writes did; [LocalContentManager.undo]. */
    val undo: suspend (LibraryWrites) -> Unit,
    /** Runs the preparation off the caller ([preparedOffCaller]). */
    val prepareOffCaller: suspend (suspend () -> PreparedTypedImport) -> PreparedTypedImport,
)

/**
 * Replaces a local TXT title by the same text cut into other chapters, carrying the reading state
 * over (docs/architecture/0009 section 3.6). One machinery for the user's "re-split" and for the
 * background conversion of titles an earlier version imported as one unit.
 *
 * Crash safety: the new publication has an identity of its own ([baseImportIdOfText] and the plan),
 * so it is committed beside the old one and nothing of the old title changes until the new one is
 * written. The steps are ordered commit and rows, then state, then the old title leaves the library
 * ([LocalLibraryRollback.removeFromLibrary], which also moves the shelves). Every step can be run
 * again with the same effect: the commit finds its publication, rows are not overwritten, read and
 * bookmark flags are only ever set, and a reading position is written only when it is not older than
 * the one the new chapter has. The old title leaving the library is the completion record: a run
 * that ended before that finds the old title in the library and does the rest.
 */
internal class LocalTextResplitter(
    private val repository: ShinsouRepository,
    private val controller: LocalTypedContentController,
    private val rollback: LocalLibraryRollback,
    val dispatcher: CoroutineDispatcher,
    private val now: () -> Long,
    private val hooks: ResplitLibraryHooks,
) {
    /**
     * The stored text of [manga], or null when it is not a local TXT. A text too large to hold is streamed into a scratch file
     * (docs/architecture/0011 stage S5b), so the caller closes the result ([LocalStoredText.close]).
     */
    suspend fun storedTextOf(manga: Manga): LocalStoredText? {
        val key = publicationKeyOf(manga)
        return key?.let {
            withContext(dispatcher) {
                val context = currentCoroutineContext()
                controller.storedTexts.read(it, checkpointOf(context))
            }
        }
    }

    /**
     * Cuts the text of [oldManga] by [plan]. Null when it is not a local TXT; an unchanged result
     * when [plan] is the cut it has already. Throws [dev.shinsou.kmp.content.acquisition.TextSplitTooLargeException]
     * (before anything is written) when [plan] does not fit the store, and
     * [LocalContentImportException] for a plan that does not fit the text.
     */
    suspend fun resplit(
        oldManga: Manga,
        plan: TextSplitPlan,
        library: LibraryWrites,
        /** The stored text of [oldManga] when the caller has read it already. */
        known: LocalStoredText? = null,
        /** True when the title has been opened in the reader since the run began: the run then stops, writing nothing lasting. */
        openedMeanwhile: () -> Boolean = { false },
    ): LocalResplitResult? {
        val source = known ?: storedTextOf(oldManga)
        return try {
            source?.let { stored -> resplitStored(oldManga, plan, library, stored, openedMeanwhile) }
        } finally {
            // A text this call read is closed with it; one the caller read is the caller's.
            if (known == null) source?.close()
        }
    }

    private suspend fun resplitStored(
        oldManga: Manga,
        plan: TextSplitPlan,
        library: LibraryWrites,
        stored: LocalStoredText,
        openedMeanwhile: () -> Boolean,
    ): LocalResplitResult {
        val context = currentCoroutineContext()
        val checkpoint = checkpointOf(context)
        requireFitsText(plan, stored, checkpoint)
        // A text too large to hold is cut by the large-text rules: a chapter over their limit is cut again (docs/architecture/0011 section 3.3).
        val effective = if (stored.isLarge) enforcingLargeRules(plan, stored, checkpoint) else plan
        return if (isUnchanged(stored, effective)) {
            LocalResplitResult(oldManga.id, changed = false, chapterCount = stored.units.size)
        } else {
            replace(oldManga, effective, library, stored, openedMeanwhile)
        }
    }

    private fun requireFitsText(plan: TextSplitPlan, source: LocalStoredText, cancellationCheckpoint: () -> Unit) {
        try {
            plan.validateAgainst(source.text, cancellationCheckpoint = cancellationCheckpoint)
        } catch (invalid: IllegalArgumentException) {
            throw LocalContentImportException("The chapter split is not valid for this text.", invalid)
        }
    }

    /** [plan] with its long chapters cut; a plan that then has too many chapters for the store is [dev.shinsou.kmp.content.acquisition.TextSplitTooLargeException], before anything is written. */
    private fun enforcingLargeRules(plan: TextSplitPlan, source: LocalStoredText, cancellationCheckpoint: () -> Unit): TextSplitPlan =
        plan.enforcingLargeTextRules(source.text, cancellationCheckpoint)

    private fun isUnchanged(source: LocalStoredText, plan: TextSplitPlan): Boolean =
        plan.sameChaptersAs(source.currentPlan) ||
            controller.resplitPublicationKey(source, plan) == source.publicationKey

    private suspend fun replace(
        oldManga: Manga,
        plan: TextSplitPlan,
        library: LibraryWrites,
        source: LocalStoredText,
        openedMeanwhile: () -> Boolean,
    ): LocalResplitResult {
        val context = currentCoroutineContext()
        // What this attempt writes is what it takes back: the import it belongs to may have written other titles before it (docs/reports/0013 section 9.L).
        val mark = library.changes.size
        var finished = false
        val mapper = LocalTextStateMapper(repository, controller, now)
        try {
            val change = hooks.importNew(library) {
                hooks.prepareOffCaller { controller.prepareResplit(source, plan, checkpointOf(context)) }
            }
            // The conversion takes seconds: a title the reader opened meanwhile is left alone (its position would go to the old title).
            if (openedMeanwhile()) throw LocalTitleOpenedException()
            val mapped = withContext(dispatcher) { mapper.map(oldManga, source, change, plan) }
            // The mapping wrote the new title's row: a rollback has to find it as the mapping left it.
            val written = library.refreshed(change, mapper.titleRows)
            // The old title leaves last: until then a run that stopped here is finished by running again.
            if (openedMeanwhile()) throw LocalTitleOpenedException()
            library.run {
                library.changes += rollback.removeFromLibrary(source.units.first().chapterUrl, written)
            }
            finished = true
            library.movedAnnotations += mapper.annotationMoves
            return mapped
        } finally {
            // Whatever ended the run (cancellation too), the new title leaves the library again; its publication
            // stays committed, as an import's does. The old title stays, so its annotations go back where they were.
            if (!finished) {
                // A mapping that stopped half way may have written the new title's row already.
                library.undoSince(mark, mapper.titleRows, hooks.undo)
                mapper.restoreAnnotations()
            }
        }
    }

    private fun publicationKeyOf(manga: Manga): PublicationKey? = repository.currentSnapshot.chapters
        .firstNotNullOfOrNull { chapter ->
            if (chapter.mangaId == manga.id) TypedLocalChapterReference.parse(chapter.url)?.publicationKey else null
        }
}

/**
 * Where an offset of the old text lies in the new one, when the new text is the old text with characters only inserted
 * (the rich text of an EPUB and the plain text of it, docs/architecture/0010 section 3.10): every old offset has one new offset,
 * and the order is kept. [newText] is the whole new text.
 */
internal class OffsetTranslation(val newText: CharSequence, val forward: (oldOffset: Int) -> Int)

/**
 * Maps the reading state of a local TXT title onto the same text cut another way: positions, read
 * flags, bookmarks, annotations. Absolute UTF-16 offsets in the whole text are the common ground; with an
 * [OffsetTranslation] the new text is the old one with characters inserted, and every offset is translated first.
 * Everything here is monotonic, so it can run again over its own result.
 */
internal class LocalTextStateMapper(
    private val repository: ShinsouRepository,
    private val controller: LocalTypedContentController,
    private val now: () -> Long,
) {
    private val movedAnnotations = MovedAnnotations(controller.storedTexts.annotations, now)
    private var translation: OffsetTranslation? = null

    /** Puts the annotations [map] moved back where they were; for a run that ended before the old title left the library. */
    fun restoreAnnotations() = movedAnnotations.restore()

    /** The annotations [map] moved: a finished run hands them to its import, which gives them back when it is taken back ([LibraryWrites.movedAnnotations]). */
    val annotationMoves: MovedAnnotations get() = movedAnnotations

    /** The row [map] wrote to the new title. */
    val titleRows = TitleRowWrites()

    /** [oldOffset] of the old text as an offset of the new one. */
    private fun at(oldOffset: Int): Int = translation?.forward?.invoke(oldOffset) ?: oldOffset

    suspend fun map(
        oldManga: Manga,
        source: LocalStoredText,
        change: LibraryChange,
        plan: TextSplitPlan,
        translation: OffsetTranslation? = null,
    ): LocalResplitResult {
        this.translation = translation
        val content = checkNotNull(change.content) { "A resplit title has its content" }
        val newManga = change.after
        val newLayout = NewTextLayout(content, plan, translation?.newText ?: source.text)
        val snapshot = repository.currentSnapshot
        val oldRows = snapshot.chapters.filter { it.mangaId == oldManga.id }.associateBy(Chapter::url)
        val newRows = snapshot.chapters.filter { it.mangaId == newManga.id }.associateBy(Chapter::url)
        val progress = mapProgress(source, oldRows, newLayout, newRows)
        val flags = mapFlags(source, oldRows, newLayout, newManga.id, progress)
        carryTitleFields(oldManga, newManga)
        val annotations = mapAnnotations(source, newLayout)
        return LocalResplitResult(
            mangaId = newManga.id,
            changed = true,
            chapterCount = newLayout.chapters.size,
            progressMapped = progress.mapped,
            progressUnmapped = progress.unmapped,
            chaptersMarkedRead = flags.read,
            bookmarksMapped = flags.bookmarks,
            annotationsMapped = annotations.first,
            annotationsUnmapped = annotations.second,
        )
    }

    /** A reading position of the old title: its old unit, absolute offset and what History holds. */
    private class Position(
        val oldIndex: Int,
        val offset: Int,
        val lastRead: Long,
        val timeRead: Long,
        val locator: ReadingLocator.Text,
    )

    private class ProgressOutcome(
        val mapped: Int,
        val unmapped: Int,
        /** The absolute offset of the old title's latest reading position; null when there is none. */
        val latestOffset: Int?,
        /** Each old unit index's absolute reading offset, where it has one. */
        val offsetByOldUnit: Map<Int, Int>,
    )

    /** The positions the old title's History holds, and how many of its histories are not a place in the text. */
    private fun oldPositions(source: LocalStoredText, oldRows: Map<String, Chapter>): Pair<List<Position>, Int> {
        val histories = repository.currentSnapshot.histories.associateBy { it.chapterId }
        var unplaced = 0
        val positions = source.units.mapIndexedNotNull { index, unit ->
            val row = oldRows[unit.chapterUrl]
            val history = row?.let { histories[it.id] }
            val locator = (history?.lastLocator as? ReadingLocator.Text)
                ?.takeIf { it.scope.unitId == unit.unitKey && it.offset in 0..(unit.endUtf16 - unit.startUtf16) }
            // A position that is not a place in this text (a page of an old layout alone) cannot be carried over.
            val abandoned = history != null && locator == null
            if (abandoned && (row.lastPageRead > 0 || row.read)) unplaced++
            if (history != null && locator != null) Position(index, at(unit.startUtf16 + locator.offset), history.lastRead, history.timeRead, locator) else null
        }
        return positions to unplaced
    }

    private suspend fun mapProgress(
        source: LocalStoredText,
        oldRows: Map<String, Chapter>,
        layout: NewTextLayout,
        newRows: Map<String, Chapter>,
    ): ProgressOutcome {
        val (positions, unplaced) = oldPositions(source, oldRows)
        val navigations = NavigationCache()
        var mapped = 0
        // Oldest first: where several positions land in one chapter, the latest is the one it keeps.
        positions.sortedBy(Position::lastRead).forEach { position ->
            currentCoroutineContext().ensureActive()
            val target = layout.indexAt(position.offset)
            val navigation = navigations.getOrPut(target) { navigationOf(layout.chapters[target], layout) }
            val row = newRows[layout.chapters[target].url]
            if (row != null && navigation != null && writePosition(position, layout.chapters[target], layout, navigation, row)) mapped++
        }
        val latest = positions.maxByOrNull(Position::lastRead)
        val unmapped = unplaced + positions.size - mapped
        return ProgressOutcome(mapped, unmapped, latest?.offset, positions.associate { it.oldIndex to it.offset })
    }

    /** Writes [position] as the history of the new chapter [row]; false when it cannot be placed there. */
    private suspend fun writePosition(
        position: Position,
        chapter: NewTextChapter,
        layout: NewTextLayout,
        navigation: PlainTextNavigation,
        row: Chapter,
    ): Boolean {
        val relative = position.offset - chapter.start
        val quote = position.locator.quote?.let { adaptQuote(it, layout.textOf(chapter), relative) }
        val locator = runCatching { navigation.locatorForOffset(relative, position.locator.direction, quote) }.getOrNull()
        if (locator != null) {
            // Time read is added once: when the new chapter has a history already, an earlier run wrote it.
            val firstTime = repository.currentSnapshot.histories.none { it.chapterId == row.id }
            repository.markChapterProgress(
                chapterId = row.id,
                lastPageRead = 0,
                read = false,
                readAt = position.lastRead,
                timeRead = if (firstTime) position.timeRead else 0,
                lastLocator = locator,
                lastPageCount = null,
            )
        }
        return locator != null
    }

    private fun navigationOf(chapter: NewTextChapter, layout: NewTextLayout): PlainTextNavigation? {
        val unit = controller.storedTexts.unitOf(chapter.url)
        return unit?.let { (scope, representation) ->
            runCatching { PlainTextNavigation(scope, representation, layout.textOf(chapter)) }.getOrNull()
        }
    }

    private class FlagOutcome(val read: Int, val bookmarks: Int)

    /**
     * Read flags and bookmarks. An unsplit old title: all new chapters are read when it is, else the
     * chapters entirely before the reading position. A split one: a new chapter is read when every old
     * chapter it overlaps is. A bookmarked old chapter bookmarks the new chapter its reading position
     * is in, or the first one it overlaps.
     */
    private suspend fun mapFlags(
        source: LocalStoredText,
        oldRows: Map<String, Chapter>,
        layout: NewTextLayout,
        newMangaId: Long,
        progress: ProgressOutcome,
    ): FlagOutcome {
        currentCoroutineContext().ensureActive()
        // The rows as they are now: the positions were written to them just before, and a stale copy would write them back.
        val newRows = repository.currentSnapshot.chapters.filter { it.mangaId == newMangaId }.associateBy(Chapter::url)
        val oldRead = source.units.map { unit -> oldRows[unit.chapterUrl]?.read == true }
        val read = layout.chapters.map { chapter -> isRead(chapter, source, oldRead, progress.latestOffset) }
        val bookmark = BooleanArray(layout.chapters.size)
        source.units.forEachIndexed { index, unit ->
            if (oldRows[unit.chapterUrl]?.bookmark == true) {
                bookmark[layout.indexAt(progress.offsetByOldUnit[index] ?: at(unit.startUtf16))] = true
            }
        }
        val changed = layout.chapters.mapIndexedNotNull { index, chapter ->
            newRows[chapter.url]?.let { row -> row.copy(read = row.read || read[index], bookmark = row.bookmark || bookmark[index]).takeIf { it != row } }
        }
        if (changed.isNotEmpty()) repository.upsertChapters(changed)
        return FlagOutcome(read.count { it }, bookmark.count { it })
    }

    private fun isRead(chapter: NewTextChapter, source: LocalStoredText, oldRead: List<Boolean>, latestOffset: Int?): Boolean =
        if (source.units.size == 1) {
            oldRead[0] || latestOffset?.let { chapter.end <= it } == true
        } else {
            source.units.indices.filter { old ->
                at(source.units[old].startUtf16) < chapter.end && chapter.start < at(source.units[old].endUtf16)
            }.let { overlapping -> overlapping.isNotEmpty() && overlapping.all { oldRead[it] } }
        }

    /** What the title carries besides its chapters: the user's notes, display flags and the day it was added. */
    private suspend fun carryTitleFields(old: Manga, new: Manga) {
        titleRows.record(carryTitleFields(repository, old, new))
    }

    /**
     * Moves each annotation of the old title that lies within one new chapter to it (same id, new
     * scope and chapter-relative offsets); the others stay where they are. Counts (moved, left).
     */
    private suspend fun mapAnnotations(source: LocalStoredText, layout: NewTextLayout): Pair<Int, Int> {
        val unitsByScope = source.units.associateBy { it.scope }
        val navigations = NavigationCache()
        val store = controller.storedTexts.annotations
        var moved = 0
        var left = 0
        store.list(includeTombstones = false)
            .filter { it.state == ContentAnnotationState.ACTIVE && it.scope in unitsByScope }
            .forEach { annotation ->
                currentCoroutineContext().ensureActive()
                val remapped = remap(annotation, unitsByScope.getValue(annotation.scope), layout, navigations)
                // A raced edit (the store refuses the write) leaves the annotation where it is.
                val stored = remapped != null && runCatching { store.put(remapped, annotation.updatedAtEpochMillis) }.isSuccess
                if (stored) moved++ else left++
                if (stored) movedAnnotations.record(annotation, checkNotNull(remapped))
            }
        return moved to left
    }

    /** Where an annotation lies in the new title: its end points, and the one new chapter that holds it whole. */
    private class Placement(
        val start: ReadingLocator.Text,
        val end: ReadingLocator.Text,
        val index: Int,
        val chapter: NewTextChapter,
        /** The range in the whole new text. */
        val absoluteStart: Int,
        val absoluteEnd: Int,
    ) {
        val relativeStart: Int get() = absoluteStart - chapter.start
        val relativeEnd: Int get() = absoluteEnd - chapter.start
    }

    private fun placementOf(annotation: ContentAnnotation, unit: LocalStoredTextUnit, layout: NewTextLayout): Placement? {
        val start = annotation.range.start as? ReadingLocator.Text
        val end = annotation.range.end as? ReadingLocator.Text
        return if (start == null || end == null) {
            null
        } else {
            val absoluteStart = at(unit.startUtf16 + start.offset)
            val index = layout.indexAt(absoluteStart)
            val chapter = layout.chapters[index]
            val absoluteEnd = at(unit.startUtf16 + end.offset)
            // A range that crosses into the next chapter stays on the old title.
            if (absoluteEnd < absoluteStart || absoluteEnd > chapter.end) null else Placement(start, end, index, chapter, absoluteStart, absoluteEnd)
        }
    }

    private fun remap(
        annotation: ContentAnnotation,
        unit: LocalStoredTextUnit,
        layout: NewTextLayout,
        navigations: NavigationCache,
    ): ContentAnnotation? {
        val placement = placementOf(annotation, unit, layout)
        val navigation = placement?.let { navigations.getOrPut(it.index) { navigationOf(it.chapter, layout) } }
        return if (placement == null || navigation == null) {
            null
        } else {
            runCatching { relocated(annotation, placement, layout.textOf(placement.chapter), navigation) }.getOrNull()
        }
    }

    /** [annotation] with its range moved to where [placement] puts it, in the chapter whose text is [chapterText]. */
    private fun relocated(
        annotation: ContentAnnotation,
        placement: Placement,
        chapterText: String,
        navigation: PlainTextNavigation,
    ): ContentAnnotation? {
        val start = placement.start
        val end = placement.end
        val relativeStart = placement.relativeStart
        val relativeEnd = placement.relativeEnd
        return if (translation != null) {
            // The text is the old one with characters inserted: its quote is made again from the new text, so nothing is lost.
            val quote = quoteOfRange(chapterText, relativeStart, relativeEnd).takeIf { annotation.range.quote != null || start.quote != null }
            annotation.copy(
                range = ReadingRange(
                    start = navigation.locatorForOffset(relativeStart, start.direction, quote),
                    end = navigation.locatorForOffset(relativeEnd, end.direction, quote),
                    quote = quote?.takeIf { annotation.range.quote != null },
                ),
                updatedAtEpochMillis = maxOf(now(), annotation.updatedAtEpochMillis),
            )
        } else {
            relocatedByQuotes(annotation, placement, chapterText, navigation)
        }
    }

    private fun relocatedByQuotes(
        annotation: ContentAnnotation,
        placement: Placement,
        chapterText: String,
        navigation: PlainTextNavigation,
    ): ContentAnnotation? {
        val start = placement.start
        val end = placement.end
        val relativeStart = placement.relativeStart
        val relativeEnd = placement.relativeEnd
        val startQuote = start.quote?.let { adaptQuote(it, chapterText, relativeStart) }
        val endQuote = end.quote?.let { adaptQuote(it, chapterText, relativeEnd) }
        val rangeQuote = annotation.range.quote?.let { adaptQuote(it, chapterText, relativeStart) }
        // A quote the text no longer shows there means the range is not what it was: it stays where it is.
        val lost = start.quote != null && startQuote == null || end.quote != null && endQuote == null ||
            annotation.range.quote != null && rangeQuote == null
        return if (lost) {
            null
        } else {
            annotation.copy(
                range = ReadingRange(
                    start = navigation.locatorForOffset(relativeStart, start.direction, startQuote),
                    end = navigation.locatorForOffset(relativeEnd, end.direction, endQuote),
                    quote = rangeQuote,
                ),
                updatedAtEpochMillis = maxOf(now(), annotation.updatedAtEpochMillis),
            )
        }
    }
}

/**
 * The navigations of the new chapters a mapping has made, the last few: a navigation holds the text of its chapter, and a mapping of
 * many positions and annotations over a book of thousands of chapters must not hold them all (docs/architecture/0011 stage S5b).
 * A chapter asked for again after it was dropped is made again.
 */
internal class NavigationCache(private val limit: Int = NAVIGATION_CACHE_ENTRIES) {
    private val entries = LinkedHashMap<Int, PlainTextNavigation?>()

    fun getOrPut(index: Int, make: () -> PlainTextNavigation?): PlainTextNavigation? {
        if (entries.containsKey(index)) {
            val kept = entries.remove(index)
            entries[index] = kept
            return kept
        }
        val made = make()
        while (entries.size >= limit) entries.remove(entries.keys.first())
        entries[index] = made
        return made
    }

    private companion object {
        const val NAVIGATION_CACHE_ENTRIES: Int = 4
    }
}

/** The chapters of the new title: where each lies in the whole text and its row URL. */
internal class NewTextLayout(content: LocalTypedImport, plan: TextSplitPlan, val text: CharSequence) {
    val chapters: List<NewTextChapter>
    private val starts: IntArray

    init {
        val starts = if (plan.chapters.size >= 2) plan.chapters.map { it.startUtf16 } else listOf(0)
        check(starts.size == content.chapters.size) { "The new title has a chapter for every chapter of its plan" }
        chapters = content.chapters.mapIndexed { index, chapter ->
            NewTextChapter(chapter.chapterUrl, starts[index], starts.getOrNull(index + 1) ?: text.length)
        }
        this.starts = starts.toIntArray()
    }

    /** The chapter of [offset] (an absolute offset; the end of the text belongs to the last chapter). */
    fun indexAt(offset: Int): Int {
        var low = 0
        var high = starts.size - 1
        while (low < high) {
            val middle = (low + high + 1) ushr 1
            if (starts[middle] <= offset) low = middle else high = middle - 1
        }
        return low
    }

    fun textOf(chapter: NewTextChapter): String = text.substring(chapter.start, chapter.end)
}

internal class NewTextChapter(val url: String, val start: Int, val end: Int)

/**
 * The annotations a state mapper moved to the new title, with what they were. A run that ends before
 * the old title has left the library gives them back ([restore]), so the title that stays keeps its
 * highlights and notes; a raced edit made since is left alone.
 */
internal class MovedAnnotations(private val store: ContentAnnotationStore, private val now: () -> Long) {
    private val moved = ArrayList<Pair<ContentAnnotation, ContentAnnotation>>()

    fun record(original: ContentAnnotation, stored: ContentAnnotation) {
        moved += original to stored
    }

    fun restore() {
        moved.asReversed().forEach { (original, stored) ->
            runCatching {
                store.put(original.copy(updatedAtEpochMillis = maxOf(now(), stored.updatedAtEpochMillis)), stored.updatedAtEpochMillis)
            }
        }
        moved.clear()
    }
}

/**
 * [quote] as it reads at [offset] of [text], a chapter that now begins or ends where the context
 * the quote held reached over the border: its prefix and suffix are cut to what the chapter has, and its
 * occurrence recounted in the chapter. Null when the text at [offset] is not the quote's.
 */
internal fun adaptQuote(quote: TextQuote, text: String, offset: Int): TextQuote? {
    var prefix = quote.prefix.takeLast(minOf(quote.prefix.length, maxOf(offset, 0)))
    if (prefix.isNotEmpty() && prefix.first().isLowSurrogate()) prefix = prefix.drop(1)
    val suffixRoom = maxOf(text.length - offset - quote.exact.length, 0)
    var suffix = quote.suffix.take(minOf(quote.suffix.length, suffixRoom))
    if (suffix.isNotEmpty() && suffix.last().isHighSurrogate()) suffix = suffix.dropLast(1)
    val probe = quote.copy(prefix = prefix, suffix = suffix, occurrence = 0)
    return if (!probe.matchesAt(text, offset)) {
        null
    } else {
        var occurrence = 0
        var index = text.indexOf(probe.exact)
        while (index in 0 until offset) {
            if (probe.matchesAt(text, index)) occurrence++
            index = text.indexOf(probe.exact, index + 1)
        }
        runCatching { probe.copy(occurrence = occurrence) }.getOrNull()
    }
}

/** What a title carries over to the title that replaces it besides its chapters: notes, display flags, the day it was added. */
internal suspend fun carryTitleFields(repository: ShinsouRepository, old: Manga, new: Manga): Manga =
    repository.updateManga(new.id) { current ->
        current.copy(
            notes = current.notes.ifBlank { old.notes },
            viewerFlags = if (current.viewerFlags == 0L) old.viewerFlags else current.viewerFlags,
            chapterFlags = if (current.chapterFlags == 0L) old.chapterFlags else current.chapterFlags,
            dateAdded = if (old.dateAdded > 0 && old.dateAdded < current.dateAdded) old.dateAdded else current.dateAdded,
        )
    }
