package dev.shinsou.kmp.local

import dev.shinsou.kmp.annotation.ContentAnnotation
import dev.shinsou.kmp.annotation.ContentAnnotationState
import dev.shinsou.kmp.contract.LocalResplitResult
import dev.shinsou.kmp.data.ShinsouRepository
import dev.shinsou.kmp.domain.content.EpubSpineNavigation
import dev.shinsou.kmp.domain.model.Chapter
import dev.shinsou.kmp.domain.model.History
import dev.shinsou.kmp.domain.model.Manga
import dev.shinsou.kmp.domain.model.PublicationKey
import dev.shinsou.kmp.domain.model.ReadingLocator
import dev.shinsou.kmp.domain.model.ReadingRange
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Replaces a local EPUB title imported as one unit by the same book cut into the chapters of its
 * navigation, carrying the reading state over (docs/architecture/0009 sections 3.6 and 3.7). The
 * counterpart of [LocalTextResplitter] for EPUBs, with its ordering and crash safety: the new
 * publication (which shares the old one's blobs) is committed beside the old one, then the state is
 * mapped, then the old title leaves the library, and every step can be run again with the same effect.
 */
internal class LocalEpubResplitter(
    private val repository: ShinsouRepository,
    private val controller: LocalTypedContentController,
    private val rollback: LocalLibraryRollback,
    val dispatcher: CoroutineDispatcher,
    private val now: () -> Long,
    private val hooks: ResplitLibraryHooks,
) {
    /** The stored EPUB of [manga] when it is an unsplit one; null otherwise. */
    suspend fun storedEpubOf(manga: Manga): LocalStoredEpub? {
        val key = publicationKeyOf(manga)
        return key?.let { withContext(dispatcher) { controller.storedEpubs.read(it) } }
    }

    /** The chapters the stored navigation of [source] gives. */
    fun navigationPlanOf(source: LocalStoredEpub) = controller.storedEpubs.navigationPlanOf(source)

    /**
     * Cuts [oldManga] by its navigation. Null when it is not an unsplit local EPUB; throws
     * [LocalEpubNotSplittable] (before anything is written) when its navigation gives fewer than two chapters.
     */
    suspend fun resplit(
        oldManga: Manga,
        library: LibraryWrites,
        known: LocalStoredEpub? = null,
        /** True when the title has been opened in the reader since the run began: the run then stops, writing nothing lasting. */
        openedMeanwhile: () -> Boolean = { false },
    ): LocalResplitResult? {
        val source = known ?: storedEpubOf(oldManga)
        return source?.let { replace(oldManga, library, it, openedMeanwhile) }
    }

    private suspend fun replace(oldManga: Manga, library: LibraryWrites, source: LocalStoredEpub, openedMeanwhile: () -> Boolean): LocalResplitResult {
        val context = currentCoroutineContext()
        // What this attempt writes is what it takes back: the import it belongs to may have written other titles before it (docs/reports/0013 section 9.L).
        val mark = library.changes.size
        var finished = false
        val mapper = LocalEpubStateMapper(repository, controller, now)
        try {
            val change = hooks.importNew(library) {
                hooks.prepareOffCaller { controller.prepareEpubResplit(source, checkpointOf(context)) }
            }
            if (openedMeanwhile()) throw LocalTitleOpenedException()
            val mapped = withContext(dispatcher) { mapper.map(oldManga, source, change) }
            // The mapping wrote the new title's row: a rollback has to find it as it is now.
            val written = library.refreshed(change, mapper.titleRows)
            // The old title leaves last: until then a run that stopped here is finished by running again.
            if (openedMeanwhile()) throw LocalTitleOpenedException()
            library.run {
                library.changes += rollback.removeFromLibrary(source.chapterUrl, written)
            }
            finished = true
            library.movedAnnotations += mapper.annotationMoves
            return mapped
        } finally {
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
 * Maps the reading state of an EPUB title imported as one unit onto the same book cut into chapters:
 * the position, read flags, the bookmark and the annotations, by spine document. A document keeps its
 * identity in the chapter that holds it, so a position keeps its progression and its CFI, whose spine
 * step (`/6/<2 * (index + 1)>!`) is rewritten to the document's index in the chapter; a position whose CFI is not of
 * that form is put at the start of its document and counted as approximated. Everything here is
 * monotonic, so it can run again over its own result.
 */
internal class LocalEpubStateMapper(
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

    suspend fun map(oldManga: Manga, source: LocalStoredEpub, change: LibraryChange): LocalResplitResult {
        val content = checkNotNull(change.content) { "A resplit title has its content" }
        val newManga = change.after
        val plan = checkNotNull(
            controller.storedEpubs.planOf(checkNotNull(content.references()) { "The chapters are typed" }.first().publicationKey),
        ) { "The new title is cut by a plan" }
        check(plan.chapters.size == content.chapters.size) { "The new title has a chapter for every chapter of its plan" }
        val layout = content.chapters.mapIndexed { index, chapter ->
            NewChapter(chapter.chapterUrl, plan.chapters[index].firstSpineIndex, plan.chapters[index].lastSpineIndexInclusive)
        }
        val oldNavigation = EpubSpineNavigation(source.scope, source.representation)
        val snapshot = repository.currentSnapshot
        val oldRow = snapshot.chapters.firstOrNull { it.mangaId == oldManga.id && it.url == source.chapterUrl }
        val newRows = snapshot.chapters.filter { it.mangaId == newManga.id }.associateBy(Chapter::url)
        val progress = mapProgress(oldRow, oldNavigation, layout, newRows)
        val flags = mapFlags(oldRow, layout, newManga.id, progress.spineIndex)
        titleRows.record(carryTitleFields(repository, oldManga, newManga))
        val annotations = mapAnnotations(source, oldNavigation, layout)
        return LocalResplitResult(
            mangaId = newManga.id,
            changed = true,
            chapterCount = layout.size,
            progressMapped = progress.mapped,
            progressUnmapped = progress.unmapped,
            chaptersMarkedRead = flags.read,
            bookmarksMapped = flags.bookmarks,
            annotationsMapped = annotations.first,
            annotationsUnmapped = annotations.second,
            progressApproximated = progress.approximated,
        )
    }

    /** One chapter of the new title: its row URL and the spine documents of the book it holds. */
    private class NewChapter(val url: String, val first: Int, val last: Int) {
        /** The unit's navigation, read when first needed. */
        var navigation: EpubSpineNavigation? = null
    }

    private fun chapterIndexOf(layout: List<NewChapter>, spineIndex: Int): Int =
        layout.indexOfLast { it.first <= spineIndex }.coerceAtLeast(0)

    private fun navigationOf(chapter: NewChapter): EpubSpineNavigation? =
        chapter.navigation ?: controller.storedEpubs.unitOf(chapter.url)
            ?.let { (scope, representation) -> runCatching { EpubSpineNavigation(scope, representation) }.getOrNull() }
            ?.also { chapter.navigation = it }

    private class ProgressOutcome(val mapped: Int, val unmapped: Int, val approximated: Int, val spineIndex: Int?)

    private suspend fun mapProgress(
        oldRow: Chapter?,
        oldNavigation: EpubSpineNavigation,
        layout: List<NewChapter>,
        newRows: Map<String, Chapter>,
    ): ProgressOutcome {
        currentCoroutineContext().ensureActive()
        val history = oldRow?.let { row -> repository.currentSnapshot.histories.firstOrNull { it.chapterId == row.id } }
        val locator = history?.lastLocator as? ReadingLocator.Epub
        val spineIndex = locator?.let(oldNavigation::indexOf)
        return when {
            history == null || oldRow == null -> ProgressOutcome(0, 0, 0, null)
            // A history that says where the reader was, without a place in this book, cannot be carried over.
            locator == null || spineIndex == null ->
                ProgressOutcome(0, if (oldRow.lastPageRead > 0 || oldRow.read) 1 else 0, 0, null)
            else -> placePosition(Position(oldRow, history, locator, spineIndex), layout, newRows)
        }
    }

    /** The reading position of the old title: its row and history, the locator and the spine document it is in. */
    private class Position(val row: Chapter, val history: History, val locator: ReadingLocator.Epub, val spineIndex: Int)

    private suspend fun placePosition(position: Position, layout: List<NewChapter>, newRows: Map<String, Chapter>): ProgressOutcome {
        val chapter = layout[chapterIndexOf(layout, position.spineIndex)]
        val navigation = navigationOf(chapter)
        val row = newRows[chapter.url]
        return if (navigation == null || row == null) {
            ProgressOutcome(0, 1, 0, position.spineIndex)
        } else {
            val exact = writePosition(position, chapter, navigation, row)
            ProgressOutcome(1, 0, if (exact) 0 else 1, position.spineIndex)
        }
    }

    /** Writes [position] as the history of [row]; true when its CFI was carried over, false when it was put at the document's start. */
    private suspend fun writePosition(position: Position, chapter: NewChapter, navigation: EpubSpineNavigation, row: Chapter): Boolean {
        val locator = position.locator
        val documentIndex = position.spineIndex - chapter.first
        val cfi = rebaseEpubCfi(locator.cfi, position.spineIndex, documentIndex)
        val exact = cfi != null
        val moved = navigation.locator(
            documentIndex = documentIndex,
            cfi = cfi ?: navigation.startCfi(documentIndex),
            progression = if (exact) locator.progression else 0.0,
            direction = locator.direction,
            offsetHint = locator.offsetHint.takeIf { exact },
            blockIdHint = locator.blockIdHint.takeIf { exact },
            quote = locator.quote.takeIf { exact },
        )
        // The visual page belongs to this very document, so it holds in the chapter; a reset position has none.
        val page = if (exact) position.row.lastPageRead else 0
        val pageCount = position.history.lastPageCount.takeIf { exact && it != null && it > page }
        // Time read is added once: when the new chapter has a history already, an earlier run wrote it.
        val firstTime = repository.currentSnapshot.histories.none { it.chapterId == row.id }
        repository.markChapterProgress(
            chapterId = row.id,
            lastPageRead = page,
            read = false,
            readAt = position.history.lastRead,
            timeRead = if (firstTime) position.history.timeRead else 0,
            lastLocator = moved,
            lastPageCount = pageCount,
        )
        return exact
    }

    private class FlagOutcome(val read: Int, val bookmarks: Int)

    /**
     * Read flags and the bookmark. An old title that is read makes every new chapter read; otherwise the
     * chapters entirely before the reading position are. A bookmarked old title bookmarks the chapter its
     * reading position is in, or the first one.
     */
    private suspend fun mapFlags(
        oldRow: Chapter?,
        layout: List<NewChapter>,
        newMangaId: Long,
        readingSpineIndex: Int?,
    ): FlagOutcome {
        currentCoroutineContext().ensureActive()
        // The rows as they are now: the position was written to them just before.
        val newRows = repository.currentSnapshot.chapters.filter { it.mangaId == newMangaId }.associateBy(Chapter::url)
        val oldRead = oldRow?.read == true
        val read = layout.map { chapter -> oldRead || readingSpineIndex?.let { chapter.last < it } == true }
        val bookmark = BooleanArray(layout.size)
        if (oldRow?.bookmark == true) bookmark[readingSpineIndex?.let { chapterIndexOf(layout, it) } ?: 0] = true
        val changed = layout.mapIndexedNotNull { index, chapter ->
            newRows[chapter.url]?.let { row ->
                row.copy(read = row.read || read[index], bookmark = row.bookmark || bookmark[index]).takeIf { it != row }
            }
        }
        if (changed.isNotEmpty()) repository.upsertChapters(changed)
        return FlagOutcome(read.count { it }, bookmark.count { it })
    }

    /**
     * Moves each annotation of the old title that lies within one new chapter to it (same id, the
     * unit's scope and document indexes); the others stay where they are. Counts (moved, left).
     */
    private suspend fun mapAnnotations(
        source: LocalStoredEpub,
        oldNavigation: EpubSpineNavigation,
        layout: List<NewChapter>,
    ): Pair<Int, Int> {
        val store = controller.storedTexts.annotations
        var moved = 0
        var left = 0
        store.list(includeTombstones = false)
            .filter { it.state == ContentAnnotationState.ACTIVE && it.scope == source.scope }
            .forEach { annotation ->
                currentCoroutineContext().ensureActive()
                val remapped = remap(annotation, oldNavigation, layout)
                // A raced edit (the store refuses the write) leaves the annotation where it is.
                val stored = remapped != null && runCatching { store.put(remapped, annotation.updatedAtEpochMillis) }.isSuccess
                if (stored) moved++ else left++
                if (stored) movedAnnotations.record(annotation, checkNotNull(remapped))
            }
        return moved to left
    }

    /** One end of an annotation's range: its locator and the spine document it is in. */
    private class Endpoint(val locator: ReadingLocator.Epub, val spineIndex: Int)

    private fun endpointOf(point: ReadingLocator, navigation: EpubSpineNavigation): Endpoint? =
        (point as? ReadingLocator.Epub)?.let { locator -> navigation.indexOf(locator)?.let { Endpoint(locator, it) } }

    private fun remap(annotation: ContentAnnotation, oldNavigation: EpubSpineNavigation, layout: List<NewChapter>): ContentAnnotation? {
        val start = endpointOf(annotation.range.start, oldNavigation)
        val end = endpointOf(annotation.range.end, oldNavigation)
        return if (start == null || end == null) null else remapBetween(annotation, start, end, layout)
    }

    private fun remapBetween(annotation: ContentAnnotation, start: Endpoint, end: Endpoint, layout: List<NewChapter>): ContentAnnotation? {
        val chapterIndex = chapterIndexOf(layout, start.spineIndex)
        // A range that crosses into the next chapter stays on the old title.
        val chapter = layout[chapterIndex].takeIf { chapterIndexOf(layout, end.spineIndex) == chapterIndex }
        val navigation = chapter?.let(::navigationOf)
        val newStart = navigation?.let { rebased(start.locator, start.spineIndex, chapter, it) }
        val newEnd = navigation?.let { rebased(end.locator, end.spineIndex, chapter, it) }
        return if (newStart == null || newEnd == null) {
            null
        } else {
            runCatching {
                annotation.copy(
                    range = ReadingRange(start = newStart, end = newEnd, quote = annotation.range.quote),
                    updatedAtEpochMillis = maxOf(now(), annotation.updatedAtEpochMillis),
                )
            }.getOrNull()
        }
    }

    /** [locator] as a locator of [navigation] (the chapter's unit); null when its CFI cannot be rewritten (the annotation stays put). */
    private fun rebased(
        locator: ReadingLocator.Epub,
        spineIndex: Int,
        chapter: NewChapter,
        navigation: EpubSpineNavigation,
    ): ReadingLocator.Epub? {
        val documentIndex = spineIndex - chapter.first
        val cfi = rebaseEpubCfi(locator.cfi, spineIndex, documentIndex) ?: return null
        return runCatching {
            navigation.locator(
                documentIndex = documentIndex,
                cfi = cfi,
                progression = locator.progression,
                direction = locator.direction,
                offsetHint = locator.offsetHint,
                blockIdHint = locator.blockIdHint,
                quote = locator.quote,
            )
        }.getOrNull()
    }
}

/**
 * [cfi], a point CFI of the spine document [oldIndex] of a book, as it reads in a spine where that
 * document is at [newIndex]: the spine step `/6/<2 * (index + 1)>!` is the only part that depends on the spine.
 * Null when [cfi] is not of that form for [oldIndex].
 */
internal fun rebaseEpubCfi(cfi: String, oldIndex: Int, newIndex: Int): String? {
    val prefix = "epubcfi(/6/${(oldIndex + 1) * 2}!"
    return if (cfi.startsWith(prefix) && cfi.endsWith(")")) "epubcfi(/6/${(newIndex + 1) * 2}!" + cfi.removePrefix(prefix) else null
}
