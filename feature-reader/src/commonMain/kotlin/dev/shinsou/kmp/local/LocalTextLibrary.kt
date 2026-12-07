package dev.shinsou.kmp.local

import dev.shinsou.kmp.content.acquisition.TextSplitPlan
import dev.shinsou.kmp.content.acquisition.TextOutlineOptions
import dev.shinsou.kmp.content.acquisition.largeTextSplit
import dev.shinsou.kmp.content.acquisition.detectTextOutline
import dev.shinsou.kmp.contract.LocalEpubLayoutReason
import dev.shinsou.kmp.contract.LocalBookTextAction
import dev.shinsou.kmp.contract.LocalResplitResult
import dev.shinsou.kmp.contract.LocalTextSplitChoice
import dev.shinsou.kmp.contract.LocalTextSplitQuestion
import dev.shinsou.kmp.data.ShinsouRepository
import dev.shinsou.kmp.domain.model.LOCAL_SOURCE_ID
import dev.shinsou.kmp.domain.model.Manga
import dev.shinsou.kmp.domain.model.PublicationKey
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * What changes how a local book is read: an EPUB title into the chapters of its navigation ([resplitter]) and into rich text
 * ([richConverter]), the plain text of an earlier version into rich text ([upgrader]), and rich text back into the EPUB
 * ([reverter]), docs/architecture/0010.
 */
internal class LocalEpubConverters(
    val resplitter: LocalEpubResplitter,
    val richConverter: LocalEpubRichConverter,
    val upgrader: LocalEpubRichUpgrader,
    val reverter: LocalRichEpubReverter,
)

/**
 * What the library does with the local TXT titles it holds besides importing them (docs/architecture/0009
 * section 3.6): cutting one into other chapters on the user's word, and converting the single-chapter
 * ones in the background. Everything that writes runs under [importLock], the one of the imports.
 */
@Suppress("LongParameterList") // What the library of local texts is made of, set once by the manager.
internal class LocalTextLibrary(
    private val repository: ShinsouRepository,
    private val controller: LocalTypedContentController,
    private val resplitter: LocalTextResplitter,
    private val importLock: Mutex,
    private val migration: LocalTextMigrationConfig,
    private val epub: LocalEpubConverters? = null,
    /** What the question about a large book keeps for its answer ([SplitSessions]). */
    val sessions: SplitSessions? = null,
) {
    /** One pass of the background conversion ([LocalContentManager.migrateLocalTextBooks]). */
    suspend fun migrate(): LocalTextMigrationResult =
        LocalTextMigrator(repository, controller, resplitter, importLock, migration, epub?.resplitter).run()

    /**
     * Whether [mangaId] is a local TXT title, or an EPUB imported as one unit whose navigation gives
     * chapters ([resplitEpub]).
     */
    suspend fun canResplit(mangaId: Long): Boolean {
        val manga = localManga(mangaId)
        val key = manga?.let { publicationKeyOf(it) }
        return key != null && withContext(resplitter.dispatcher) {
            // A rich text of an EPUB is cut again only by converting the EPUB again: its text alone has no layout.
            (controller.storedTexts.outlineOf(key) != null && !controller.isRichText(key)) || canResplitEpub(manga)
        }
    }

    private suspend fun canResplitEpub(manga: Manga): Boolean {
        val converter = epub?.resplitter ?: return false
        val source = converter.storedEpubOf(manga)
        return source != null && converter.navigationPlanOf(source).chapters.size >= 2
    }

    /**
     * Cuts the local EPUB [mangaId] by its navigation. Null when it is not an unsplit EPUB, or its
     * navigation gives fewer than two chapters.
     */
    suspend fun resplitEpub(mangaId: Long, writeLibrary: suspend (suspend () -> Unit) -> Unit): LocalResplitResult? {
        val converter = epub?.resplitter ?: return null
        return importLock.withLock {
            localManga(mangaId)?.let { manga ->
                try {
                    converter.resplit(manga, LibraryWrites(writeLibrary, mutableListOf()))
                } catch (expected: LocalEpubNotSplittable) {
                    null
                }
            }
        }
    }

    /** Whether [mangaId] is a local EPUB title that can be read as rich text instead ([convertEpubToText]). */
    suspend fun canConvertEpubToText(mangaId: Long): Boolean {
        val converter = epub?.richConverter ?: return false
        return localManga(mangaId)?.let { converter.canRead(it) } == true
    }

    /** The question for reading the EPUB [mangaId] as rich text; null when it is not an EPUB that can be. */
    suspend fun epubTextSplitQuestion(mangaId: Long): LocalTextSplitQuestion? {
        val converter = epub?.richConverter
        val manga = localManga(mangaId)
        val book = if (converter == null || manga == null) null else converter.bookOf(manga)
        if (converter == null || manga == null || book == null) return null
        // A book too large to hold is on disk while its question is made, and for its answer ([SplitSessions]).
        var held = false
        try {
            val question = converter.questionFor(manga, book)
            if (book.source.book.isLarge && sessions != null) {
                sessions.hold(mangaId, book)
                held = true
            }
            return question
        } finally {
            if (!held) book.close()
        }
    }

    /** Converts the EPUB [mangaId] to its rich text cut as [choice] says; null when it is not an EPUB that can be read as text. */
    suspend fun convertEpubToText(
        mangaId: Long,
        choice: LocalTextSplitChoice,
        writeLibrary: suspend (suspend () -> Unit) -> Unit,
    ): LocalResplitResult? {
        val plan = try {
            TextSplitPlan.fromCanonicalJson(choice.planJson)
        } catch (invalid: IllegalArgumentException) {
            throw LocalContentImportException("The chapter split is not valid.", invalid)
        }
        return importLock.withLock {
            convertEpubToRichLocked(mangaId, plan, LibraryWrites(writeLibrary, mutableListOf()), source = null)?.result
        }
    }

    /**
     * [convertEpubToText] of the title [chapterUrl] belongs to, for a caller that holds the import lock (the
     * import of the rich text of an EPUB the library holds), under the [library] of its import, with the book as the import
     * read it ([source]). Null when it is not an EPUB that can be read as text any more.
     */
    suspend fun convertEpubToRichLocked(chapterUrl: String, plan: TextSplitPlan?, library: LibraryWrites, source: RichEpubSource): EpubRichConversion? =
        repository.typedMangaOf(chapterUrl)?.let { convertEpubToRichLocked(it.id, plan, library, source) }

    private suspend fun convertEpubToRichLocked(mangaId: Long, plan: TextSplitPlan?, library: LibraryWrites, source: RichEpubSource?): EpubRichConversion? {
        val converter = epub?.richConverter
        val manga = localManga(mangaId)
        if (converter == null || manga == null) return null
        // The pictures are those the library's EPUB holds, whichever read the book first: nothing is read from the file again. A book the
        // import read is converted as it read it; the book of the EPUB the library holds is read again only when nobody has.
        val book = if (source != null) {
            converter.heldBookWith(manga, source)
        } else {
            // The reading the question kept, when it is of this very book; the book is read again otherwise.
            val held = sessions?.takeBook(mangaId)
            if (held != null && held.book.publicationKey == publicationKeyOf(manga)) {
                held
            } else {
                held?.close()
                converter.bookOf(manga)
            }
        }
        return try {
            book?.let { converter.convert(manga, it, plan, library) }
        } finally {
            if (source == null) book?.close()
        }
    }

    /**
     * What the menu of [mangaId] can do with how it is read: read an EPUB as rich text, upgrade the plain text an earlier
     * version made of an EPUB the content store holds, or go back to the EPUB a rich text was made of.
     */
    suspend fun bookTextAction(mangaId: Long): LocalBookTextAction? {
        val converters = epub
        val manga = localManga(mangaId)
        val key = manga?.let { publicationKeyOf(it) }
        return if (converters == null || manga == null || key == null) null else textActionOf(converters, manga, key)
    }

    private suspend fun textActionOf(converters: LocalEpubConverters, manga: Manga, key: PublicationKey): LocalBookTextAction? = when {
        withContext(resplitter.dispatcher) { controller.storedEpubs.outlineOf(key) } != null ->
            LocalBookTextAction.READ_AS_RICH_TEXT.takeIf { converters.richConverter.canRead(manga) }
        converters.reverter.candidateOf(manga) != null -> LocalBookTextAction.BACK_TO_EPUB_LAYOUT
        converters.upgrader.candidateOf(manga) != null -> LocalBookTextAction.UPGRADE_TO_RICH_TEXT
        else -> null
    }

    /** Why the EPUB [mangaId] cannot be read as rich text, when its stored record tells ([LocalEpubRichConverter.blockerOf]). */
    suspend fun richTextBlocker(mangaId: Long): LocalEpubLayoutReason? {
        val manga = localManga(mangaId)
        val key = manga?.let { publicationKeyOf(it) }
        val isEpub = key != null && withContext(resplitter.dispatcher) { controller.storedEpubs.outlineOf(key) } != null
        return if (isEpub) epub?.richConverter?.blockerOf(checkNotNull(manga)) else null
    }

    /** Upgrades the plain text [mangaId] to the rich text of its stored EPUB; null when it is not such a text. */
    suspend fun upgradeToRich(mangaId: Long, writeLibrary: suspend (suspend () -> Unit) -> Unit): LocalResplitResult? {
        val upgrader = epub?.upgrader ?: return null
        return importLock.withLock {
            val manga = localManga(mangaId)
            val candidate = manga?.let { upgrader.candidateOf(it) }
            // The old text and the rich text of a large book are on disk until the upgrade is done.
            val old = candidate?.let { upgrader.storedTextOf(manga) }
            val source = if (old == null) null else candidate.let { upgrader.richSourceOf(it.epub) }
            try {
                if (manga == null || old == null || source == null) null else upgrader.upgrade(manga, old, source, LibraryWrites(writeLibrary, mutableListOf())).result
            } finally {
                source?.close()
                old?.close()
            }
        }
    }

    /**
     * [upgradeToRich] of the plain text of the title [chapterUrl] belongs to, for a caller that holds the import lock (the import of
     * an EPUB whose plain text the library holds), with the book as the import read it ([source]), under the import's [library].
     */
    suspend fun upgradeHeldLocked(chapterUrl: String, source: RichEpubSource, library: LibraryWrites): EpubRichConversion? {
        val upgrader = epub?.upgrader ?: return null
        val manga = repository.typedMangaOf(chapterUrl)?.takeIf { it.source == LOCAL_SOURCE_ID }
        val old = manga?.let { upgrader.storedTextOf(it) }
        return try {
            if (manga == null || old == null) null else upgrader.upgrade(manga, old, source, library)
        } finally {
            old?.close()
        }
    }

    /** Takes the EPUB the rich text [mangaId] was made of back into the library; null when it is not such a text. */
    suspend fun revertToEpub(mangaId: Long, writeLibrary: suspend (suspend () -> Unit) -> Unit): LocalResplitResult? {
        val reverter = epub?.reverter ?: return null
        return importLock.withLock {
            val manga = localManga(mangaId)
            val candidate = manga?.let { reverter.candidateOf(it) }
            val old = candidate?.let { reverter.storedTextOf(manga) }
            try {
                if (manga == null || candidate == null || old == null) null else reverter.revert(manga, old, candidate.epub, LibraryWrites(writeLibrary, mutableListOf()))
            } finally {
                old?.close()
            }
        }
    }

    private fun publicationKeyOf(manga: Manga) = repository.currentSnapshot.chapters
        .firstNotNullOfOrNull { chapter ->
            if (chapter.mangaId == manga.id) TypedLocalChapterReference.parse(chapter.url)?.publicationKey else null
        }

    /** The question for cutting [mangaId] again, prefilled with the chapters it has; null when it is not a local TXT. */
    suspend fun splitQuestion(mangaId: Long): LocalTextSplitQuestion? {
        val manga = localManga(mangaId)
        val source = manga?.takeUnless { rich -> publicationKeyOf(rich)?.let(controller::isRichText) == true }
            ?.let { resplitter.storedTextOf(it) }
        if (manga == null || source == null) return null
        // A text too large to hold lives in a scratch file; it is kept for the answer ([SplitSessions]) and closed with the session.
        var held = false
        try {
            val question = withContext(resplitter.dispatcher) {
                val context = currentCoroutineContext()
                val checkpoint = checkpointOf(context)
                checkpoint.progressSession().phase(dev.shinsou.kmp.contract.LocalWorkPhase.FINDING_CHAPTERS)
                buildTextSplitQuestion(manga.title, source.text, detectedSplitOf(source, checkpoint), false, checkpoint)
            }
            if (source.isLarge && sessions != null) {
                sessions.hold(mangaId, source)
                held = true
            }
            return question
        } finally {
            if (!held) source.close()
        }
    }

    /** The question about [mangaId] was dismissed: what was kept for its answer goes. */
    suspend fun discardQuestion(mangaId: Long) {
        sessions?.release(mangaId)
    }

    /** The chapters the title has now, with the outline of its text: by the large-text rules for a text too large to hold. */
    private fun detectedSplitOf(source: LocalStoredText, checkpoint: () -> Unit): DetectedSplit {
        if (source.isLarge) {
            val detected = largeTextSplit(source.text, checkpoint, source.detectionTitle)
            return DetectedSplit(detected.outline, source.plan ?: detected.plan)
        }
        val outline = detectTextOutline(source.text, TextOutlineOptions(titleHint = source.detectionTitle), checkpoint)
        // The cut the title has now; for a title never cut, what the detector finds.
        return DetectedSplit(outline, source.plan ?: TextSplitPlan.fromOutline(outline, source.text, titleHint = source.detectionTitle))
    }

    /** Cuts [mangaId] as [choice] says; null when it is not a local TXT. */
    suspend fun resplit(mangaId: Long, choice: LocalTextSplitChoice, writeLibrary: suspend (suspend () -> Unit) -> Unit): LocalResplitResult? {
        val plan = try {
            TextSplitPlan.fromCanonicalJson(choice.planJson)
        } catch (invalid: IllegalArgumentException) {
            throw LocalContentImportException("The chapter split is not valid.", invalid)
        }
        return importLock.withLock {
            localManga(mangaId)
                // A rich text keeps its layout: it is not cut again from its text.
                ?.takeUnless { rich -> publicationKeyOf(rich)?.let(controller::isRichText) == true }
                ?.let { manga -> resplitWithKept(manga, plan, LibraryWrites(writeLibrary, mutableListOf())) }
        }
    }

    /**
     * [LocalTextResplitter.resplit] of [manga], from the text its question kept when that is the very text it holds now (a title has the key of
     * its content, so the same key is the same text), and from a fresh read otherwise. The kept text is closed when the cut is done.
     */
    private suspend fun resplitWithKept(manga: Manga, plan: TextSplitPlan, library: LibraryWrites): LocalResplitResult? {
        val kept = sessions?.takeText(manga.id)
        val usable = kept?.takeIf { it.publicationKey == publicationKeyOf(manga) && controller.storedTexts.outlineOf(it.publicationKey) != null }
        if (usable == null) kept?.close()
        return try {
            resplitter.resplit(manga, plan, library, known = usable)
        } finally {
            usable?.close()
        }
    }

    private fun localManga(mangaId: Long): Manga? = repository.manga(mangaId)?.takeIf { it.source == LOCAL_SOURCE_ID }
}
