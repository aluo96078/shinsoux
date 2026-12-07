package dev.shinsou.kmp.local

import dev.shinsou.kmp.annotation.ContentAnnotationState
import dev.shinsou.kmp.content.acquisition.EpubReadingAnalysis
import dev.shinsou.kmp.content.acquisition.RichBookContent
import dev.shinsou.kmp.contract.LocalResplitResult
import dev.shinsou.kmp.data.ShinsouRepository
import dev.shinsou.kmp.domain.content.EpubSpineNavigation
import dev.shinsou.kmp.domain.model.Chapter
import dev.shinsou.kmp.domain.model.Manga
import dev.shinsou.kmp.domain.model.PublicationKey
import dev.shinsou.kmp.domain.model.ReadingLocator
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** A rich text ([text]) of an EPUB the content store still holds ([epub]), which the library can take back. */
internal class RevertCandidate(val text: PublicationKey, val epub: StoredEpubTitle)

/**
 * Takes the EPUB a rich text was made of back into the library in its place ("back to the EPUB layout", docs/architecture/0010
 * section 3.11), with the reading state carried over as far as it can be: the position to the spine document it is in and
 * its progression there (approximate: a character position is not a place of the EPUB's own layout), chapters that are read,
 * and bookmarks. Annotations stay on the rich text, which stays in the content store (taking it up again finds them there).
 * The counterpart of [LocalEpubRichConverter] with its ordering and crash safety: the EPUB's rows are written, then the state
 * is mapped, then the rich text leaves the library.
 */
internal class LocalRichEpubReverter(
    private val repository: ShinsouRepository,
    private val controller: LocalTypedContentController,
    private val rollback: LocalLibraryRollback,
    val dispatcher: CoroutineDispatcher,
    private val hooks: ResplitLibraryHooks,
) {
    /** Whether [manga] is a rich text of an EPUB the content store holds (the menu then offers going back); null otherwise. */
    suspend fun candidateOf(manga: Manga): RevertCandidate? {
        val key = publicationKeyOf(manga) ?: return null
        return withContext(dispatcher) {
            val texts = controller.storedTexts
            if (texts.outlineOf(key) == null || !controller.isRichText(key)) {
                null
            } else {
                controller.siblings.epubOfRichText(key, texts.splitPlanJsonOf(key))?.let { RevertCandidate(key, it) }
            }
        }
    }

    /** The rich text of [manga], read back whole; null when it is not a local TXT. A text too large to hold is on disk: the caller closes it. */
    suspend fun storedTextOf(manga: Manga): LocalStoredText? {
        val key = publicationKeyOf(manga) ?: return null
        return withContext(dispatcher) {
            val context = currentCoroutineContext()
            controller.storedTexts.read(key, checkpointOf(context))
        }
    }

    /**
     * Replaces the rich text [oldManga] ([old]) by the stored EPUB [epub]. Throws [LocalTitleOpenedException] when the reader
     * opened the title meanwhile (nothing lasting is written), and [LocalContentUnavailableException] when the EPUB cannot be read.
     */
    suspend fun revert(
        oldManga: Manga,
        old: LocalStoredText,
        epub: StoredEpubTitle,
        library: LibraryWrites,
        /** True when the title has been opened in the reader since the run began: the run then stops, writing nothing lasting. */
        openedMeanwhile: () -> Boolean = { false },
    ): LocalResplitResult {
        val context = currentCoroutineContext()
        val checkpoint = checkpointOf(context)
        val book = withContext(dispatcher) { controller.storedEpubs.readBook(epub.key) }
            ?: unavailable("The EPUB of this book cannot be read.")
        // The text of the EPUB as the rich reading takes it gives where each spine document lies in the rich text; a book too large to
        // hold is on disk while the state is mapped, and released after.
        val reading = withContext(dispatcher) { controller.storedEpubs.readingOf(book, checkpoint) }
        try {
            return revertWith(oldManga, old, epub, book, reading.richBook(), library, openedMeanwhile)
        } finally {
            reading.close()
        }
    }

    @Suppress("LongParameterList") // What the revert has read of the title and its EPUB.
    private suspend fun revertWith(
        oldManga: Manga,
        old: LocalStoredText,
        epub: StoredEpubTitle,
        book: LocalStoredEpubBook,
        rich: RichBookContent?,
        library: LibraryWrites,
        openedMeanwhile: () -> Boolean,
    ): LocalResplitResult {
        // What this attempt writes is what it takes back: the import it belongs to may have written other titles before it (docs/reports/0013 section 9.L).
        val mark = library.changes.size
        var finished = false
        val mapper = RichToEpubStateMapper(repository, controller)
        try {
            val change = hooks.importNew(library) {
                hooks.prepareOffCaller {
                    controller.prepareStoredTitle(epub.key) ?: unavailable("The EPUB of this book is not stored with its body.")
                }
            }
            if (openedMeanwhile()) throw LocalTitleOpenedException()
            val mapped = withContext(dispatcher) { mapper.map(oldManga, old, book, rich, change) }
            val written = library.refreshed(change, mapper.titleRows)
            if (openedMeanwhile()) throw LocalTitleOpenedException()
            library.run {
                library.changes += rollback.removeFromLibrary(old.units.first().chapterUrl, written)
            }
            finished = true
            return mapped
        } finally {
            if (!finished) {
                library.undoSince(mark, mapper.titleRows, hooks.undo)
            }
        }
    }

    private fun publicationKeyOf(manga: Manga): PublicationKey? = repository.currentSnapshot.chapters
        .firstNotNullOfOrNull { chapter ->
            if (chapter.mangaId == manga.id) TypedLocalChapterReference.parse(chapter.url)?.publicationKey else null
        }
}

/**
 * Maps the reading state of a rich text onto the EPUB it was made of. Positions go by [RichBookContent.documents]: the spine document
 * the character lies in and how far in it ([progressionIn]); where the rich text read back is not the one the EPUB gives
 * now, by the share of the whole text. Everything here is monotonic, so it can run again over its own result.
 */
internal class RichToEpubStateMapper(
    private val repository: ShinsouRepository,
    private val controller: LocalTypedContentController,
) {
    /** The row [map] wrote to the new title. */
    val titleRows = TitleRowWrites()

    /** A place of the EPUB: the spine document and how far in it. */
    private class Place(val spineIndex: Int, val progression: Double)

    /** The reading position of one old chapter: where, and what History holds. */
    private class Position(val oldIndex: Int, val offset: Int, val lastRead: Long, val timeRead: Long, val locator: ReadingLocator.Text)

    suspend fun map(oldManga: Manga, old: LocalStoredText, book: LocalStoredEpubBook, rich: RichBookContent?, change: LibraryChange): LocalResplitResult {
        val content = checkNotNull(change.content) { "A title taken back has its content" }
        check(content.chapters.size == book.units.size) { "The title taken back has a chapter for every unit of its EPUB" }
        val newManga = change.after
        val snapshot = repository.currentSnapshot
        val oldRows = snapshot.chapters.filter { it.mangaId == oldManga.id }.associateBy(Chapter::url)
        val newRows = snapshot.chapters.filter { it.mangaId == newManga.id }.associateBy(Chapter::url)
        val geometry = Geometry(old, book, rich)
        val positions = positionsOf(old, oldRows)
        var mapped = 0
        positions.sortedBy(Position::lastRead).forEach { position ->
            currentCoroutineContext().ensureActive()
            if (writePosition(position, geometry.placeOf(position.offset), book, content, newRows)) mapped++
        }
        val latest = positions.maxByOrNull(Position::lastRead)?.offset
        val flags = mapFlags(old, oldRows, geometry, book, content, newManga.id, latest, positions)
        titleRows.record(carryTitleFields(repository, oldManga, newManga))
        val left = controller.storedTexts.annotations.list(includeTombstones = false)
            .count { annotation -> annotation.state == ContentAnnotationState.ACTIVE && old.units.any { it.scope == annotation.scope } }
        return LocalResplitResult(
            mangaId = newManga.id,
            changed = true,
            chapterCount = content.chapters.size,
            progressMapped = mapped,
            progressUnmapped = positions.size - mapped,
            chaptersMarkedRead = flags.first,
            bookmarksMapped = flags.second,
            annotationsMapped = 0,
            annotationsUnmapped = left,
            // A character position is never a place of the EPUB's own layout: all of them are estimates.
            progressApproximated = mapped,
        )
    }

    private fun positionsOf(old: LocalStoredText, oldRows: Map<String, Chapter>): List<Position> {
        val histories = repository.currentSnapshot.histories.associateBy { it.chapterId }
        return old.units.mapIndexedNotNull { index, unit ->
            val history = oldRows[unit.chapterUrl]?.let { histories[it.id] }
            val locator = (history?.lastLocator as? ReadingLocator.Text)
                ?.takeIf { it.scope.unitId == unit.unitKey && it.offset in 0..(unit.endUtf16 - unit.startUtf16) }
            if (history != null && locator != null) Position(index, unit.startUtf16 + locator.offset, history.lastRead, history.timeRead, locator) else null
        }
    }

    private suspend fun writePosition(
        position: Position,
        place: Place,
        book: LocalStoredEpubBook,
        content: LocalTypedImport,
        newRows: Map<String, Chapter>,
    ): Boolean {
        val unitIndex = book.unitIndexOf(place.spineIndex)
        val unit = book.units[unitIndex]
        val row = newRows[content.chapters[unitIndex].chapterUrl]
        val documentIndex = place.spineIndex - unit.firstSpineIndex
        val locator = runCatching {
            val navigation = EpubSpineNavigation(unit.scope, unit.representation)
            navigation.locator(documentIndex, navigation.startCfi(documentIndex), place.progression, position.locator.direction)
        }.getOrNull()
        if (row != null && locator != null) {
            // Time read is added once: when the chapter has a history already, an earlier run wrote it.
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
        return row != null && locator != null
    }

    /**
     * Read flags and bookmarks: a chapter of the EPUB is read when its text lies wholly within chapters of the rich text that are
     * read (the text before the reading position, for a book of one chapter); a bookmarked rich chapter bookmarks the EPUB chapter
     * its reading position is in, or the one its text starts in. Counts (read, bookmarked).
     */
    @Suppress("LongParameterList") // What the two titles and the positions give; each is read once.
    private suspend fun mapFlags(
        old: LocalStoredText,
        oldRows: Map<String, Chapter>,
        geometry: Geometry,
        book: LocalStoredEpubBook,
        content: LocalTypedImport,
        newMangaId: Long,
        latestOffset: Int?,
        positions: List<Position>,
    ): Pair<Int, Int> {
        currentCoroutineContext().ensureActive()
        val newRows = repository.currentSnapshot.chapters.filter { it.mangaId == newMangaId }.associateBy(Chapter::url)
        val readRanges = old.units.indices.filter { oldRows[old.units[it].chapterUrl]?.read == true }
            .map { old.units[it].startUtf16 until old.units[it].endUtf16 }
            .toMutableList()
        if (old.units.size == 1 && latestOffset != null) readRanges += 0 until latestOffset
        val bookmark = BooleanArray(book.units.size)
        val offsetByOld = positions.associate { it.oldIndex to it.offset }
        old.units.forEachIndexed { index, unit ->
            if (oldRows[unit.chapterUrl]?.bookmark == true) {
                val place = geometry.placeOf(offsetByOld[index] ?: unit.startUtf16)
                bookmark[book.unitIndexOf(place.spineIndex)] = true
            }
        }
        val covered = mergeRanges(readRanges)
        val read = book.units.indices.map { index -> geometry.unitText(book, index)?.let { range -> covered.any { it.first <= range.first && range.last <= it.last } } == true }
        val changed = book.units.indices.mapNotNull { index ->
            newRows[content.chapters[index].chapterUrl]?.let { row ->
                row.copy(read = row.read || read[index], bookmark = row.bookmark || bookmark[index]).takeIf { it != row }
            }
        }
        if (changed.isNotEmpty()) repository.upsertChapters(changed)
        return read.count { it } to bookmark.count { it }
    }

    /** Where the characters of the rich text lie in the EPUB's spine, by [RichBookContent.documents] (or, failing them, by share). */
    private class Geometry(val old: LocalStoredText, val book: LocalStoredEpubBook, val rich: RichBookContent?) {
        private val exact = rich != null && rich.text.length == old.text.length && rich.documents.isNotEmpty()

        fun placeOf(offset: Int): Place {
            val clamped = offset.coerceIn(0, (old.text.length - 1).coerceAtLeast(0))
            return if (exact) {
                val documents = checkNotNull(rich).documents
                // The document that holds the character; one that starts after it (a picture line before the first) is the next one.
                val found = documents.firstOrNull { clamped < it.endUtf16 } ?: documents.last()
                val span = (found.endUtf16 - found.startUtf16).coerceAtLeast(1)
                Place(found.spineIndex, ((clamped - found.startUtf16).toDouble() / span).coerceIn(0.0, 1.0))
            } else {
                // Not the text the EPUB gives: by the share of the whole book, over the spine documents as if they were equal.
                val share = clamped.toDouble() / old.text.length.coerceAtLeast(1) * book.spineSize
                val index = share.toInt().coerceIn(0, book.spineSize - 1)
                Place(index, (share - index).coerceIn(0.0, 1.0))
            }
        }

        /** The text of the unit [index] of the EPUB, from its first document to its last; null when it holds none (or is not known). */
        fun unitText(book: LocalStoredEpubBook, index: Int): IntRange? {
            val documents = rich?.documents?.takeIf { exact } ?: return null
            val unit = book.units[index]
            val first = documents.firstOrNull { it.spineIndex == unit.firstSpineIndex }
            val last = documents.firstOrNull { it.spineIndex == unit.firstSpineIndex + unit.representation.documents.size - 1 }
            return if (first == null || last == null || last.endUtf16 <= first.startUtf16) null else first.startUtf16 until last.endUtf16
        }
    }
}
