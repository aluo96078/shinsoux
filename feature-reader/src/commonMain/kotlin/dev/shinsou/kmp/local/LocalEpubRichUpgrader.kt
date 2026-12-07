package dev.shinsou.kmp.local

import dev.shinsou.kmp.content.acquisition.RichBookContent
import dev.shinsou.kmp.content.acquisition.readText
import dev.shinsou.kmp.content.acquisition.TextSplitChapter
import dev.shinsou.kmp.content.acquisition.TextSplitPlan
import dev.shinsou.kmp.contract.LocalResplitResult
import dev.shinsou.kmp.data.ShinsouRepository
import dev.shinsou.kmp.domain.model.Manga
import dev.shinsou.kmp.domain.model.PublicationKey
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** A plain text an earlier version made of an EPUB ([text]) whose EPUB the content store still holds ([epub]). */
internal class UpgradeCandidate(val text: PublicationKey, val epub: StoredEpubTitle)

/**
 * Upgrades the plain text an earlier version made of an EPUB (docs/architecture/0010 section 3.10) to its rich text, by the
 * user's word only: the user's cut of the chapters is kept, the reading state is carried over exactly, and the old text
 * leaves the library. The rich text of an EPUB is its plain text with characters only inserted (the picture lines and the
 * text of stray tags, [RichBook.canonicalOffset]), so every old offset has one new offset: positions, read flags,
 * bookmarks and annotations move by that, and the quote of an annotation is made again from the new text. Where that does
 * not hold (the text is not the one the book has now) the offsets are aligned line by line and the positions are reported as
 * approximate. The counterpart of [LocalEpubRichConverter], with its ordering and crash safety.
 */
internal class LocalEpubRichUpgrader(
    private val repository: ShinsouRepository,
    private val controller: LocalTypedContentController,
    private val rollback: LocalLibraryRollback,
    val dispatcher: CoroutineDispatcher,
    private val now: () -> Long,
    private val hooks: ResplitLibraryHooks,
) {
    /** Whether [manga] is a plain text of an EPUB the content store holds (the menu then offers the upgrade); null otherwise. */
    suspend fun candidateOf(manga: Manga): UpgradeCandidate? {
        val key = publicationKeyOf(manga) ?: return null
        return withContext(dispatcher) {
            val texts = controller.storedTexts
            if (texts.outlineOf(key) == null || controller.isRichText(key)) {
                null
            } else {
                controller.siblings.epubOfPlainText(key, texts.splitPlanJsonOf(key))?.let { UpgradeCandidate(key, it) }
            }
        }
    }

    /**
     * The rich text of the stored EPUB [epub]; null when it cannot be read as text. A book too large to hold is on disk: the caller
     * closes the source.
     */
    suspend fun richSourceOf(epub: StoredEpubTitle): RichEpubSource? = withContext(dispatcher) {
        val context = currentCoroutineContext()
        val checkpoint = checkpointOf(context)
        controller.storedEpubs.readBook(epub.key)?.let { book ->
            val reading = controller.storedEpubs.readingOf(book, checkpoint)
            reading.richSource(book).also { if (it == null) reading.close() }
        }
    }

    /** The plain text of [manga], read back whole; null when it is not a local TXT. A text too large to hold is on disk: the caller closes it. */
    suspend fun storedTextOf(manga: Manga): LocalStoredText? {
        val key = publicationKeyOf(manga) ?: return null
        return withContext(dispatcher) {
            val context = currentCoroutineContext()
            controller.storedTexts.read(key, checkpointOf(context))
        }
    }

    /**
     * Replaces [oldManga], whose plain text is [old], by the rich text [source]. Throws [LocalTitleOpenedException] when the
     * reader opened the title meanwhile (nothing lasting is written), and [LocalContentImportException] when the book has
     * no chapter at all of the old cut.
     */
    suspend fun upgrade(
        oldManga: Manga,
        old: LocalStoredText,
        source: RichEpubSource,
        library: LibraryWrites,
        /** True when the title has been opened in the reader since the run began: the run then stops, writing nothing lasting. */
        openedMeanwhile: () -> Boolean = { false },
    ): EpubRichConversion {
        val (translation, exact) = translationOf(old.text, source.book)
        val plan = mappedPlan(old.currentPlan, source.book.text, translation)
        val context = currentCoroutineContext()
        // What this attempt writes is what it takes back: the import it belongs to may have written other titles before it (docs/reports/0013 section 9.L).
        val mark = library.changes.size
        var finished = false
        val mapper = LocalTextStateMapper(repository, controller, now)
        try {
            val change = hooks.importNew(library) {
                hooks.prepareOffCaller { controller.stageRich(source, plan, syncContentBodies = false, checkpointOf(context)) }
            }
            if (openedMeanwhile()) throw LocalTitleOpenedException()
            val mapped = withContext(dispatcher) { mapper.map(oldManga, old, change, plan, translation) }
            val written = library.refreshed(change, mapper.titleRows)
            if (openedMeanwhile()) throw LocalTitleOpenedException()
            library.run {
                library.changes += rollback.removeFromLibrary(old.units.first().chapterUrl, written)
            }
            finished = true
            library.movedAnnotations += mapper.annotationMoves
            // Where the text could only be aligned by its lines, every position is an estimate.
            return EpubRichConversion(if (exact) mapped else mapped.copy(progressApproximated = mapped.progressMapped), written)
        } finally {
            if (!finished) {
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
 * Where the offsets of [oldText] lie in the rich [book]: exactly (the second of the pair), when the book's text without what
 * the rich reading added is the old text, which is what docs/architecture/0010 section 3.3 guarantees; otherwise by aligning
 * the lines of the two.
 */
internal fun translationOf(oldText: CharSequence, book: RichBookContent): Pair<OffsetTranslation, Boolean> =
    if (sameText(book.projectedText, oldText)) {
        OffsetTranslation(book.text) { book.canonicalOffset(it) } to true
    } else {
        // Aligning the lines of two texts holds both; a text too large to hold is not aligned: it has to be the text the book gives.
        val old = oldText as? String
        val new = book.text as? String
        if (old == null || new == null) unavailable("The text of this book is not the one its EPUB gives now, and is too large to be matched to it.")
        LineAlignment(old, new).let { alignment -> OffsetTranslation(book.text, alignment::forward) to false }
    }

/** Whether the two texts are the same characters, read a block at a time (a text may be on disk). */
@Suppress("ReturnCount") // A difference in length or in a block ends the comparison.
internal fun sameText(first: CharSequence, second: CharSequence): Boolean {
    if (first.length != second.length) return false
    var at = 0
    while (at < first.length) {
        val end = minOf(at + COMPARE_BLOCK_CHARS, first.length)
        if (first.readText(at, end) != second.readText(at, end)) return false
        at = end
    }
    return true
}

private const val COMPARE_BLOCK_CHARS = 64 * 1024

/**
 * The cut [old] makes in the rich text [newText]: each chapter starts at the line of the character it started at (a
 * picture line before the heading stays in the chapter before it), titles, kinds, volumes and the user's adjustment kept.
 */
internal fun mappedPlan(old: TextSplitPlan, newText: CharSequence, translation: OffsetTranslation): TextSplitPlan {
    var previous = -1
    val chapters = ArrayList<TextSplitChapter>(old.chapters.size)
    old.chapters.forEachIndexed { index, chapter ->
        val start = if (index == 0) 0 else lineStartOf(newText, translation.forward(chapter.startUtf16))
        if (start > previous && start < newText.length) {
            chapters += chapter.copy(startUtf16 = start)
            previous = start
        }
    }
    return TextSplitPlan(old.detectorVersion, chapters, old.userAdjusted, titleHint = old.titleHint)
}

private fun lineStartOf(text: CharSequence, offset: Int): Int =
    if (offset <= 0) 0 else text.lastIndexOf('\n', (offset - 1).coerceAtMost(text.length - 1)) + 1

/**
 * An alignment of the lines of [oldText] with those of [newText] that is monotonic: a line of the old text that the new one
 * has (without its picture characters), in order, keeps its place; any other lies where the line before it ended.
 */
internal class LineAlignment(oldText: String, private val newText: String) {
    private val oldStarts: IntArray = lineStarts(oldText)
    private val newStarts: IntArray = lineStarts(newText)
    private val mapped = IntArray(oldStarts.size)

    init {
        val newLines = newStarts.indices.map { index -> lineOf(newText, newStarts, index).filterNot { it == OBJECT_CHAR } }
        var cursor = 0
        oldStarts.indices.forEach { index ->
            val line = lineOf(oldText, oldStarts, index)
            var found = -1
            var probe = cursor
            while (probe < newLines.size && probe - cursor <= LINE_SEARCH_WINDOW) {
                if (newLines[probe] == line) {
                    found = probe
                    break
                }
                probe++
            }
            if (found >= 0) {
                mapped[index] = newStarts[found]
                cursor = found + 1
            } else {
                mapped[index] = if (index == 0) 0 else mapped[index - 1]
            }
        }
    }

    fun forward(oldOffset: Int): Int {
        var low = 0
        var high = oldStarts.size - 1
        while (low < high) {
            val middle = (low + high + 1) ushr 1
            if (oldStarts[middle] <= oldOffset) low = middle else high = middle - 1
        }
        return (mapped[low] + (oldOffset - oldStarts[low]).coerceAtLeast(0)).coerceAtMost(newText.length)
    }

    private companion object {
        const val LINE_SEARCH_WINDOW = 64

        fun lineStarts(text: String): IntArray {
            val starts = ArrayList<Int>()
            starts += 0
            text.forEachIndexed { index, char -> if (char == '\n' && index + 1 <= text.length) starts += index + 1 }
            return starts.toIntArray()
        }

        fun lineOf(text: String, starts: IntArray, index: Int): String =
            text.substring(starts[index], starts.getOrNull(index + 1)?.minus(1)?.coerceAtLeast(starts[index]) ?: text.length)
    }
}
