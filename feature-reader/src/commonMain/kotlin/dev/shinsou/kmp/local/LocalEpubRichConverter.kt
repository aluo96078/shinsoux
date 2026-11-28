package dev.shinsou.kmp.local

import dev.shinsou.kmp.annotation.ContentAnnotation
import dev.shinsou.kmp.annotation.ContentAnnotationState
import dev.shinsou.kmp.content.acquisition.RichBookContent
import dev.shinsou.kmp.content.acquisition.RichDocumentRange
import dev.shinsou.kmp.content.acquisition.TextSplitChapter
import dev.shinsou.kmp.content.acquisition.TextSplitChapterKind
import dev.shinsou.kmp.content.acquisition.TextSplitPlan
import dev.shinsou.kmp.contract.LocalEpubLayoutReason
import dev.shinsou.kmp.contract.LocalResplitResult
import dev.shinsou.kmp.contract.LocalTextSplitQuestion
import dev.shinsou.kmp.data.ShinsouRepository
import dev.shinsou.kmp.domain.content.EpubSpineNavigation
import dev.shinsou.kmp.domain.content.PlainTextNavigation
import dev.shinsou.kmp.domain.model.Chapter
import dev.shinsou.kmp.domain.model.History
import dev.shinsou.kmp.domain.model.Manga
import dev.shinsou.kmp.domain.model.PublicationKey
import dev.shinsou.kmp.domain.model.ReadingLocator
import dev.shinsou.kmp.domain.model.ReadingRange
import dev.shinsou.kmp.domain.model.ReadingScope
import dev.shinsou.kmp.domain.model.TextDirection
import dev.shinsou.kmp.domain.model.TextQuote
import dev.shinsou.kmp.logging.Log
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** What converting an EPUB title to its rich text did: the summary the UI shows, and the library change of the new title. */
internal class EpubRichConversion(val result: LocalResplitResult, val change: LibraryChange)

/**
 * A local EPUB title [book] that can be read as rich text, with the book read from it ([source]). The text of a large EPUB
 * (docs/architecture/0011 stage S7) is on disk: [close] releases it, and whoever asked for the book closes it.
 */
internal class LocalEpubRichBook(val book: LocalStoredEpubBook, val source: RichEpubSource) : AutoCloseable {
    override fun close() {
        source.close()
    }
}

/**
 * Replaces a local EPUB title by the rich text version of the same book, cut into chapters (docs/architecture/0010
 * section 3.11): the "read as text" of the title's menu and the import of an EPUB's rich text whose file the library
 * already holds as an EPUB. The counterpart of [LocalTextResplitter] with its ordering and crash safety: the
 * new publication (a text with layouts, under the rich import id of the file) is committed beside the old
 * one, then the state is mapped, then the old title leaves the library, and every step can be run again with
 * the same effect. The EPUB stays in the content store; only its library row goes. The pictures are the EPUB's blobs, claimed
 * and not copied.
 */
internal class LocalEpubRichConverter(
    private val repository: ShinsouRepository,
    private val controller: LocalTypedContentController,
    private val rollback: LocalLibraryRollback,
    val dispatcher: CoroutineDispatcher,
    private val now: () -> Long,
    private val hooks: ResplitLibraryHooks,
) {
    /** The book read last, for the question and the conversion that follow the check of the menu (a book held in memory only). */
    @kotlin.concurrent.Volatile
    private var last: LocalEpubRichBook? = null

    /**
     * The EPUB of [manga] as a book that can be read as rich text; null when it is not an EPUB, or one that needs its layout. A book too
     * large to hold is read again for each ask (it is on disk until it is closed, and nothing keeps it): the caller closes it.
     */
    suspend fun bookOf(manga: Manga): LocalEpubRichBook? {
        val key = publicationKeyOf(manga)
        return if (key == null) null else last?.takeIf { it.book.publicationKey == key } ?: readBook(key)?.also { if (!it.source.book.isLarge) last = it }
    }

    /**
     * Whether the EPUB of [manga] can be read as rich text. For a book too large to hold the answer is not read from the book (that
     * takes two passes over it): every one that is not declared fixed-layout is offered, and the reading itself says when it cannot be.
     */
    @Suppress("ReturnCount") // Not a local EPUB, not readable; else by its size.
    suspend fun canRead(manga: Manga): Boolean {
        val key = publicationKeyOf(manga) ?: return false
        val stored = withContext(dispatcher) { controller.storedEpubs.readBook(key) } ?: return false
        return if (withContext(dispatcher) { controller.storedEpubs.isLarge(stored) }) {
            !stored.isFixedLayout
        } else {
            bookOf(manga) != null
        }
    }

    /**
     * Why the EPUB of [manga] cannot be read as rich text when that is known from its stored record ([LocalStoredEpubs.richBlockerOfLarge]),
     * for a menu that shows the entry disabled with the reason; null for a book that can be (or only reading it tells), and for one that is
     * not a large EPUB.
     */
    suspend fun blockerOf(manga: Manga): LocalEpubLayoutReason? {
        val key = publicationKeyOf(manga) ?: return null
        return withContext(dispatcher) {
            controller.storedEpubs.readBook(key)
                ?.takeIf { controller.storedEpubs.isLarge(it) }
                ?.let { controller.storedEpubs.richBlockerOfLarge(it) }
                ?.let { LocalEpubLayoutReason.valueOf(it.name) }
        }
    }

    /**
     * The EPUB of [manga] with the book an import read of the same file ([imported]) and the pictures the library holds of it, which is
     * all a conversion needs: nothing is read again. Null when [manga] is not a local EPUB.
     */
    suspend fun heldBookWith(manga: Manga, imported: RichEpubSource): LocalEpubRichBook? {
        val key = publicationKeyOf(manga) ?: return null
        return withContext(dispatcher) {
            controller.storedEpubs.readBook(key)?.let { stored ->
                val pictures = controller.storedEpubs.picturesOf(stored)
                LocalEpubRichBook(stored, imported.withPictures { _ -> pictures })
            }
        }
    }

    private suspend fun readBook(key: PublicationKey): LocalEpubRichBook? = withContext(dispatcher) {
        val context = currentCoroutineContext()
        val checkpoint = checkpointOf(context)
        controller.storedEpubs.readBook(key)?.let { book ->
            val reading = controller.storedEpubs.readingOf(book, checkpoint)
            val source = reading.richSource(book)
            // A book that has to keep its layout has nothing on disk; one that is read as text is closed by whoever asked for it.
            if (source == null) reading.close()
            source?.let { LocalEpubRichBook(book, it) }
        }
    }

    /** The question for reading [source] as rich text, prefilled with the chapters of its preferred plan. */
    suspend fun questionFor(manga: Manga, source: LocalEpubRichBook): LocalTextSplitQuestion = withContext(dispatcher) {
        val context = currentCoroutineContext()
        // The menu converts: there is no EPUB to keep, so it is not offered.
        source.source.question(manga.title, false, checkpointOf(context)).copy(offersEpubLayout = false)
    }

    /**
     * Converts [oldManga], whose EPUB is [old] (with the rich text its book reads as, which the import may have read itself),
     * to that rich text cut by [plan] (one chapter when null). Throws
     * [dev.shinsou.kmp.content.acquisition.TextSplitTooLargeException] (before anything is written) when [plan] does not fit the
     * store, and [LocalContentImportException] for a plan that does not fit the text.
     */
    suspend fun convert(
        oldManga: Manga,
        old: LocalEpubRichBook,
        plan: TextSplitPlan?,
        library: LibraryWrites,
        /** True when the title has been opened in the reader since the run began: the run then stops, writing nothing lasting. */
        openedMeanwhile: () -> Boolean = { false },
    ): EpubRichConversion {
        val book = old.book
        val source = old.source
        val cut = plan ?: source.singleChapterPlan
        requireFitsText(cut, source.book.text)
        val context = currentCoroutineContext()
        // What this attempt writes is what it takes back: the import it belongs to may have written other titles before it (docs/reports/0013 section 9.L).
        val mark = library.changes.size
        var finished = false
        val mapper = LocalEpubRichStateMapper(repository, controller, now)
        try {
            val change = hooks.importNew(library) {
                hooks.prepareOffCaller {
                    controller.stageRich(source, cut, syncContentBodies = false, checkpointOf(context))
                }
            }
            ensureNotOpened(openedMeanwhile)
            val mapped = withContext(dispatcher) { mapper.map(oldManga, book, source, change, cut) }
            // The mapping wrote the new title's row: a rollback has to find it as it is now.
            val written = library.refreshed(change, mapper.titleRows)
            // The old title leaves last: until then a run that stopped here is finished by running again.
            ensureNotOpened(openedMeanwhile)
            library.run {
                library.changes += rollback.removeFromLibrary(book.units.first().chapterUrl, written)
            }
            finished = true
            library.movedAnnotations += mapper.annotationMoves
            return EpubRichConversion(mapped, written)
        } finally {
            if (!finished) {
                // A mapping that stopped half way may have written the new title's row already.
                library.undoSince(mark, mapper.titleRows, hooks.undo)
                mapper.restoreAnnotations()
            }
        }
    }

    private fun requireFitsText(plan: TextSplitPlan, text: CharSequence) {
        try {
            plan.validateAgainst(text)
        } catch (invalid: IllegalArgumentException) {
            throw LocalContentImportException("The chapter split is not valid for this text.", invalid)
        }
    }

    private fun ensureNotOpened(openedMeanwhile: () -> Boolean) {
        if (openedMeanwhile()) throw LocalTitleOpenedException()
    }

    private fun publicationKeyOf(manga: Manga): PublicationKey? = repository.currentSnapshot.chapters
        .firstNotNullOfOrNull { chapter ->
            if (chapter.mangaId == manga.id) TypedLocalChapterReference.parse(chapter.url)?.publicationKey else null
        }
}

/**
 * Maps the reading state of a local EPUB title onto the rich text version of the same book: the position by
 * the spine document it is in and its progression, read flags by the text the finished chapters
 * held, the bookmark, and the annotations by their quotes (the picture characters of the rich text do not take part: an
 * EPUB's quote has none). Everything here is monotonic, so it can run again over its own result.
 *
 * What cannot be placed is not lost: a position that is not in this book is counted as unmapped, and an
 * annotation whose text is not found in its document (or that crosses a chapter border of the new cut) is
 * left on the old title, untouched, and counted and logged.
 */
internal class LocalEpubRichStateMapper(
    private val repository: ShinsouRepository,
    private val controller: LocalTypedContentController,
    private val now: () -> Long,
) {
    private val movedAnnotations = MovedAnnotations(controller.storedTexts.annotations, now)

    /** Puts the annotations [map] moved back where they were; for a run that ended before the old title left the library. */
    fun restoreAnnotations() = movedAnnotations.restore()

    /** The annotations [map] moved: a finished run hands them to its import ([LibraryWrites.movedAnnotations]). */
    val annotationMoves: MovedAnnotations get() = movedAnnotations

    /** The row [map] wrote to the new title. */
    val titleRows = TitleRowWrites()

    suspend fun map(
        oldManga: Manga,
        book: LocalStoredEpubBook,
        source: RichEpubSource,
        change: LibraryChange,
        plan: TextSplitPlan,
    ): LocalResplitResult {
        val content = checkNotNull(change.content) { "A converted title has its content" }
        val newManga = change.after
        val layout = NewTextLayout(content, plan, source.book.text)
        val old = OldEpubText(book, source.book)
        val snapshot = repository.currentSnapshot
        val oldRows = snapshot.chapters.filter { it.mangaId == oldManga.id }.associateBy(Chapter::url)
        val newRows = snapshot.chapters.filter { it.mangaId == newManga.id }.associateBy(Chapter::url)
        val progress = mapProgress(old, oldRows, layout, newRows)
        val flags = mapFlags(old, oldRows, layout, newManga.id, progress)
        titleRows.record(carryTitleFields(repository, oldManga, newManga))
        val annotations = mapAnnotations(old, layout)
        if (annotations.second > 0) {
            Log.info("Local") { "${annotations.second} annotation(s) of an EPUB stayed on the EPUB when it was read as a text" }
        }
        return LocalResplitResult(
            mangaId = newManga.id,
            changed = true,
            chapterCount = layout.chapters.size,
            progressMapped = progress.mapped,
            progressUnmapped = progress.unmapped,
            chaptersMarkedRead = flags.read,
            bookmarksMapped = flags.bookmarks,
            annotationsMapped = annotations.first,
            annotationsUnmapped = annotations.second,
        )
    }

    /** The old book as the text sees it: each unit's spine documents and where their text lies. */
    private class OldEpubText(val book: LocalStoredEpubBook, val rich: RichBookContent) {
        val units get() = book.units
        private val ranges = rich.documents.associateBy(RichDocumentRange::spineIndex)
        private val navigations = arrayOfNulls<EpubSpineNavigation>(book.units.size)

        fun navigation(unitIndex: Int): EpubSpineNavigation = navigations[unitIndex]
            ?: units[unitIndex].let { EpubSpineNavigation(it.scope, it.representation) }.also { navigations[unitIndex] = it }

        fun documentRange(unitIndex: Int, documentIndex: Int): RichDocumentRange? =
            ranges[units[unitIndex].firstSpineIndex + documentIndex]

        /** The text of the unit, from its first document to its last. */
        fun unitRange(unitIndex: Int): IntRange {
            val unit = units[unitIndex]
            val first = ranges[unit.firstSpineIndex]
            val last = ranges[unit.firstSpineIndex + unit.representation.documents.size - 1]
            return if (first == null || last == null) IntRange.EMPTY else first.startUtf16 until last.endUtf16
        }

        fun unitIndexOfScope(scope: ReadingScope): Int = units.indexOfFirst { it.scope == scope }
    }

    /** A reading position of the old title: its unit, where it lies in the text and what History holds. */
    private class Position(
        val unitIndex: Int,
        val offset: Int,
        val lastRead: Long,
        val timeRead: Long,
        val direction: TextDirection,
    )

    private class ProgressOutcome(
        val mapped: Int,
        val unmapped: Int,
        /** The offset of the old title's latest reading position; null when there is none. */
        val latestOffset: Int?,
        val offsetByUnit: Map<Int, Int>,
    )

    private fun oldPositions(old: OldEpubText, oldRows: Map<String, Chapter>): Pair<List<Position>, Int> {
        val histories = repository.currentSnapshot.histories.associateBy { it.chapterId }
        var unplaced = 0
        val positions = old.units.indices.mapNotNull { index ->
            val row = oldRows[old.units[index].chapterUrl]
            val history = row?.let { histories[it.id] }
            val position = history?.let { positionOf(old, index, it) }
            // A history that says where the reader was, without a place in this book, cannot be carried over.
            if (position == null && history != null && row.hadProgress()) unplaced++
            position
        }
        return positions to unplaced
    }

    private fun Chapter?.hadProgress(): Boolean = this != null && (lastPageRead > 0 || read)

    /** Where the history of the unit [index] puts the reader in the text; null when it is not a place in this book. */
    private fun positionOf(old: OldEpubText, index: Int, history: History): Position? {
        val locator = history.lastLocator as? ReadingLocator.Epub
        val range = locator?.let { old.navigation(index).indexOf(it) }?.let { old.documentRange(index, it) }
        if (locator == null || range == null) return null
        val within = ((locator.progression ?: 0.0).coerceIn(0.0, 1.0) * (range.endUtf16 - range.startUtf16)).toInt()
        val offset = (range.startUtf16 + within).coerceAtMost(maxOf(range.startUtf16, range.endUtf16 - 1))
        return Position(index, offset, history.lastRead, history.timeRead, locator.direction)
    }

    private suspend fun mapProgress(
        old: OldEpubText,
        oldRows: Map<String, Chapter>,
        layout: NewTextLayout,
        newRows: Map<String, Chapter>,
    ): ProgressOutcome {
        val (positions, unplaced) = oldPositions(old, oldRows)
        val navigations = HashMap<Int, PlainTextNavigation?>()
        var mapped = 0
        // Oldest first: where several positions land in one chapter, the latest is the one it keeps.
        positions.sortedBy(Position::lastRead).forEach { position ->
            currentCoroutineContext().ensureActive()
            val target = layout.indexAt(position.offset)
            val chapter = layout.chapters[target]
            val navigation = navigations.getOrPut(target) { navigationOf(chapter, layout) }
            val row = newRows[chapter.url]
            if (row != null && navigation != null && writePosition(position, chapter, navigation, row)) mapped++
        }
        val latest = positions.maxByOrNull(Position::lastRead)
        return ProgressOutcome(mapped, unplaced + positions.size - mapped, latest?.offset, positions.associate { it.unitIndex to it.offset })
    }

    /** Writes [position] as the history of the new chapter [row]; false when it cannot be placed there. */
    private suspend fun writePosition(position: Position, chapter: NewTextChapter, navigation: PlainTextNavigation, row: Chapter): Boolean {
        val locator = runCatching { navigation.locatorForOffset(position.offset - chapter.start, position.direction, null) }.getOrNull()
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

    private fun navigationOf(chapter: NewTextChapter, layout: NewTextLayout): PlainTextNavigation? =
        controller.storedTexts.unitOf(chapter.url)?.let { (scope, representation) ->
            runCatching { PlainTextNavigation(scope, representation, layout.textOf(chapter)) }.getOrNull()
        }

    private class FlagOutcome(val read: Int, val bookmarks: Int)

    /**
     * Read flags: a new chapter is read when it lies wholly in the text of old units that are read (the
     * text of adjacent read units is one range); an old book of one unit that is not read has the text before
     * its reading position as read, as an EPUB cut into chapters has. A bookmarked old unit bookmarks the new chapter its
     * reading position is in, or the one its text starts in.
     */
    private suspend fun mapFlags(
        old: OldEpubText,
        oldRows: Map<String, Chapter>,
        layout: NewTextLayout,
        newMangaId: Long,
        progress: ProgressOutcome,
    ): FlagOutcome {
        currentCoroutineContext().ensureActive()
        // The rows as they are now: the positions were written to them just before.
        val newRows = repository.currentSnapshot.chapters.filter { it.mangaId == newMangaId }.associateBy(Chapter::url)
        val readRanges = mutableListOf<IntRange>()
        old.units.indices.forEach { index ->
            if (oldRows[old.units[index].chapterUrl]?.read == true) readRanges += old.unitRange(index)
        }
        if (old.units.size == 1 && progress.latestOffset != null) readRanges += 0 until progress.latestOffset
        val covered = mergeRanges(readRanges)
        val read = layout.chapters.map { chapter -> isCovered(chapter, layout.textOf(chapter), covered) }
        val bookmark = BooleanArray(layout.chapters.size)
        old.units.indices.forEach { index ->
            if (oldRows[old.units[index].chapterUrl]?.bookmark == true) {
                val offset = progress.offsetByUnit[index] ?: old.unitRange(index).first
                bookmark[layout.indexAt(offset.coerceAtLeast(0))] = true
            }
        }
        val changed = layout.chapters.mapIndexedNotNull { index, chapter ->
            newRows[chapter.url]?.let { row ->
                row.copy(read = row.read || read[index], bookmark = row.bookmark || bookmark[index]).takeIf { it != row }
            }
        }
        if (changed.isNotEmpty()) repository.upsertChapters(changed)
        return FlagOutcome(read.count { it }, bookmark.count { it })
    }

    /** Whether the text of [chapter] ([text]), the blank lines before and after it apart, lies within one of [covered]. */
    private fun isCovered(chapter: NewTextChapter, text: String, covered: List<IntRange>): Boolean {
        val start = chapter.start + (text.length - text.trimStart().length)
        val end = chapter.end - (text.length - text.trimEnd().length)
        return covered.any { it.first <= start && end - 1 <= it.last }
    }

    /**
     * Moves each annotation of the old title whose text is found in its document, and lies within one new
     * chapter, to it (same id, the new chapter's scope and offsets); the others stay on the old title.
     * Counts (moved, left).
     */
    private suspend fun mapAnnotations(old: OldEpubText, layout: NewTextLayout): Pair<Int, Int> {
        val scopes = old.units.map { it.scope }.toSet()
        val navigations = HashMap<Int, PlainTextNavigation?>()
        val store = controller.storedTexts.annotations
        var moved = 0
        var left = 0
        store.list(includeTombstones = false)
            .filter { it.state == ContentAnnotationState.ACTIVE && it.scope in scopes }
            .forEach { annotation ->
                currentCoroutineContext().ensureActive()
                val remapped = remap(annotation, old, layout, navigations)
                // A raced edit (the store refuses the write) leaves the annotation where it is.
                val stored = remapped != null && runCatching { store.put(remapped, annotation.updatedAtEpochMillis) }.isSuccess
                if (stored) moved++ else left++
                if (stored) movedAnnotations.record(annotation, checkNotNull(remapped))
            }
        return moved to left
    }

    private fun remap(
        annotation: ContentAnnotation,
        old: OldEpubText,
        layout: NewTextLayout,
        navigations: MutableMap<Int, PlainTextNavigation?>,
    ): ContentAnnotation? {
        val unitIndex = old.unitIndexOfScope(annotation.scope)
        val found = if (unitIndex < 0) null else locate(annotation, old, unitIndex)
        val index = found?.let { chapterHolding(it, layout) }
        val navigation = index?.let { navigations.getOrPut(it) { navigationOf(layout.chapters[it], layout) } }
        return if (found == null || index == null || navigation == null) {
            null
        } else {
            val chapter = layout.chapters[index]
            runCatching { relocated(annotation, found, chapter, layout.textOf(chapter), navigation) }.getOrNull()
        }
    }

    /** The new chapter that holds all of [found]; null when it crosses into the next one (it stays on the old title). */
    private fun chapterHolding(found: IntRange, layout: NewTextLayout): Int? =
        layout.indexAt(found.first).takeIf { found.last + 1 <= layout.chapters[it].end }

    /**
     * Where the quoted text of [annotation] lies in the text: the absolute range, found in the text of the document
     * its start is in (the match nearest to where its progression puts it, when the text occurs more than once); null
     * when the annotation has no quote or its document does not hold it.
     */
    private fun locate(annotation: ContentAnnotation, old: OldEpubText, unitIndex: Int): IntRange? {
        val start = annotation.range.start as? ReadingLocator.Epub
        val end = annotation.range.end as? ReadingLocator.Epub
        val quote = annotation.range.quote ?: start?.quote
        val navigation = old.navigation(unitIndex)
        val document = start?.let(navigation::indexOf)
        val sameDocument = end != null && navigation.indexOf(end) == document
        val range = document?.takeIf { sameDocument }?.let { old.documentRange(unitIndex, it) }
        return if (start == null || quote == null || range == null) null else quoteRange(old, range, quote, start.progression)
    }

    /**
     * Where [quote] lies in the text of [range]: the characters of pictures are left out of the search (an EPUB's quote
     * has none, and a picture between two words of it does not make it another text), and the range found spans them.
     */
    private fun quoteRange(old: OldEpubText, range: RichDocumentRange, quote: TextQuote, progression: Double?): IntRange? {
        val documentText = old.rich.text.substring(range.startUtf16, range.endUtf16)
        val visible = VisibleText(documentText)
        val estimate = visible.indexOfSource(((progression ?: 0.0).coerceIn(0.0, 1.0) * documentText.length).toInt())
        return nearestOccurrence(visible.text, quote, estimate)?.let { index ->
            val first = range.startUtf16 + visible.sourceOffset(index)
            val last = range.startUtf16 + visible.sourceOffset(index + quote.exact.length - 1)
            first..last
        }
    }

    /** The occurrence of the quote's text in [text] that the quote itself picks (prefix and suffix), else the one nearest [estimate]. */
    private fun nearestOccurrence(text: String, quote: TextQuote, estimate: Int): Int? {
        quote.findIn(text)?.let { return it }
        var best: Int? = null
        var index = text.indexOf(quote.exact)
        while (index >= 0) {
            if (best == null || kotlin.math.abs(index - estimate) < kotlin.math.abs(best - estimate)) best = index
            index = text.indexOf(quote.exact, index + 1)
        }
        return best
    }

    /** [annotation] with its range moved to [found] (an absolute range) in [chapter], whose text is [chapterText]. */
    private fun relocated(
        annotation: ContentAnnotation,
        found: IntRange,
        chapter: NewTextChapter,
        chapterText: String,
        navigation: PlainTextNavigation,
    ): ContentAnnotation {
        val relativeStart = found.first - chapter.start
        val relativeEnd = found.last + 1 - chapter.start
        val direction = (annotation.range.start as? ReadingLocator.Epub)?.direction ?: TextDirection.FORWARD
        val quote = quoteOfRange(chapterText, relativeStart, relativeEnd)
        return annotation.copy(
            range = ReadingRange(
                start = navigation.locatorForOffset(relativeStart, direction, quote),
                end = navigation.locatorForOffset(relativeEnd, direction, quote),
                quote = quote,
            ),
            updatedAtEpochMillis = maxOf(now(), annotation.updatedAtEpochMillis),
        )
    }
}

/** [ranges] with the overlapping and adjacent ones joined, in order. */
internal fun mergeRanges(ranges: List<IntRange>): List<IntRange> {
    val merged = ArrayList<IntRange>()
    ranges.filterNot { it.isEmpty() }.sortedBy { it.first }.forEach { range ->
        val previous = merged.lastOrNull()
        if (previous != null && range.first <= previous.last + 1) {
            merged[merged.lastIndex] = previous.first..maxOf(previous.last, range.last)
        } else {
            merged += range
        }
    }
    return merged
}
