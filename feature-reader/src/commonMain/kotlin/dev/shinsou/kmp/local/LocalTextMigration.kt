package dev.shinsou.kmp.local

import dev.shinsou.kmp.concurrent.runCatchingCancellable
import dev.shinsou.kmp.content.acquisition.EPUB_SPLIT_PLANNER_VERSION
import dev.shinsou.kmp.content.acquisition.TextSplitChapter
import dev.shinsou.kmp.content.acquisition.TextSplitChapterKind
import dev.shinsou.kmp.content.acquisition.TextSplitPlan
import dev.shinsou.kmp.content.acquisition.TextSplitPlanSource
import dev.shinsou.kmp.content.acquisition.TextSplitTooLargeException
import dev.shinsou.kmp.content.acquisition.textSizeSectionStarts
import dev.shinsou.kmp.contract.LocalResplitResult
import dev.shinsou.kmp.data.ShinsouRepository
import dev.shinsou.kmp.domain.model.LOCAL_SOURCE_ID
import dev.shinsou.kmp.domain.model.Manga
import dev.shinsou.kmp.domain.model.PublicationKey
import dev.shinsou.kmp.files.KeyValueStore
import dev.shinsou.kmp.logging.Log
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** What one background pass of [LocalContentManager.migrateLocalTextBooks] did. */
public data class LocalTextMigrationResult(
    /** Titles replaced by their chapter version. */
    val converted: Int = 0,
    /** Titles left for the next pass because they are open in the reader. */
    val deferred: Int = 0,
    /** Titles whose text has fewer than two chapters: nothing to convert. */
    val notNeeded: Int = 0,
    /** Titles whose conversion failed in this pass (and is tried again on the next one, or given up). */
    val failed: Int = 0,
)

/** How far the conversion of one title has got, kept across launches. */
internal data class LocalTextMigrationEntry(
    val state: State = State.PENDING,
    val attempts: Int = 0,
    /** The detector version [State.NOT_NEEDED] was found under. */
    val detectorVersion: Int = 0,
) {
    enum class State { PENDING, NOT_NEEDED, GAVE_UP }

    /** Whether the conversion is over for this title as the detector now is. */
    fun isSettled(currentDetector: Int): Boolean = when (state) {
        State.PENDING -> false
        State.NOT_NEEDED -> detectorVersion == currentDetector
        State.GAVE_UP -> true
    }

    fun encode(): String = "${state.name}|$attempts|$detectorVersion"

    companion object {
        fun decode(value: String?): LocalTextMigrationEntry {
            val parts = value?.split('|').orEmpty()
            val state = State.entries.firstOrNull { it.name == parts.getOrNull(0) }
            return if (state == null) {
                LocalTextMigrationEntry()
            } else {
                LocalTextMigrationEntry(state, parts.getOrNull(1)?.toIntOrNull() ?: 0, parts.getOrNull(2)?.toIntOrNull() ?: 0)
            }
        }
    }
}

/** Where the conversion keeps its record of each title ([LocalTextMigrationEntry]). */
internal interface LocalTextMigrationLedger {
    suspend fun read(key: PublicationKey): LocalTextMigrationEntry
    suspend fun write(key: PublicationKey, entry: LocalTextMigrationEntry)
}

internal class InMemoryLocalTextMigrationLedger : LocalTextMigrationLedger {
    private val entries = HashMap<PublicationKey, LocalTextMigrationEntry>()
    override suspend fun read(key: PublicationKey): LocalTextMigrationEntry = entries[key] ?: LocalTextMigrationEntry()
    override suspend fun write(key: PublicationKey, entry: LocalTextMigrationEntry) {
        entries[key] = entry
    }
}

/** The ledger in the app's key-value store, one key per title. */
internal class KeyValueLocalTextMigrationLedger(private val store: KeyValueStore) : LocalTextMigrationLedger {
    override suspend fun read(key: PublicationKey): LocalTextMigrationEntry =
        LocalTextMigrationEntry.decode(store.getString(storeKey(key)))

    override suspend fun write(key: PublicationKey, entry: LocalTextMigrationEntry) {
        store.putString(storeKey(key), entry.encode())
    }

    private fun storeKey(key: PublicationKey) = "local-text-migration.v1.${key.value}"
}

/** Where the conversion keeps its record of each title, and what it is told by its host. */
internal class LocalTextMigrationConfig(
    val ledger: LocalTextMigrationLedger,
    val policy: LocalTextMigrationPolicy,
    /** Runs each library write where the app orders its store writes (the same place an import's writes run). */
    val writeLibrary: suspend (suspend () -> Unit) -> Unit = { it() },
)

/** What the background conversion is told by its host. */
internal class LocalTextMigrationPolicy(
    /** The titles open in the reader right now: they wait for the next pass. */
    val openTitles: () -> Set<Long>,
    /** The plan a text is cut by. */
    val planner: (text: String, title: String, cancellationCheckpoint: () -> Unit) -> TextSplitPlan,
    /** How many passes try a title before it is left as it is. */
    val maxAttempts: Int = DEFAULT_MAX_MIGRATION_ATTEMPTS,
    /**
     * The largest EPUB archive the background conversion reads: the archive is held whole, and so is
     * what is extracted from it, so a very large book would be a risk to the heap in the background.
     * It stays one chapter (converting it is still the detail screen's choice).
     */
    val maxEpubArchiveBytes: Long = DEFAULT_MAX_AUTO_CONVERSION_EPUB_BYTES,
)

/**
 * The background conversion of local TXT titles an earlier version imported as one unit (and of
 * titles cut by an older detector) to the chapters the detector finds now, with no question asked
 * (docs/architecture/0009 section 3.6). Each title is its own unit of work: it is taken under the
 * import lock (so it never runs beside an import or a restore of the library), converted by
 * [LocalTextResplitter], and a failure is recorded and tried again on the next pass, up to
 * [LocalTextMigrationPolicy.maxAttempts] times, before the title is left as it is.
 */
internal class LocalTextMigrator(
    private val repository: ShinsouRepository,
    private val controller: LocalTypedContentController,
    private val resplitter: LocalTextResplitter,
    private val importLock: Mutex,
    config: LocalTextMigrationConfig,
    /** Converts the EPUBs imported as one unit; without it the pass leaves them alone. */
    private val epubResplitter: LocalEpubResplitter? = null,
) {
    private val ledger = config.ledger
    private val policy = config.policy
    private val writeLibrary = config.writeLibrary

    /** A title the pass may convert: a TXT, or an EPUB when [epub]. */
    private class Candidate(val manga: Manga, val key: PublicationKey, val epub: Boolean) {
        /** The version of the rules that decided the title's chapters; a settled "not needed" holds for one version. */
        val version: Int get() = if (epub) EPUB_SPLIT_PLANNER_VERSION else TEXT_AUTO_MIGRATION_VERSION
    }

    suspend fun run(): LocalTextMigrationResult {
        var result = LocalTextMigrationResult()
        for (candidate in candidates()) {
            currentCoroutineContext().ensureActive()
            val entry = ledger.read(candidate.key)
            result = when {
                entry.isSettled(candidate.version) -> result
                candidate.manga.id in policy.openTitles() -> result.copy(deferred = result.deferred + 1)
                else -> importLock.withLock { migrateOne(candidate, entry, result) }
            }
        }
        return result
    }

    /** The titles of the library that may need converting: local, in the library, and a stored text or unsplit EPUB. */
    private fun candidates(): List<Candidate> {
        val snapshot = repository.currentSnapshot
        val firstChapterUrl = HashMap<Long, String>()
        snapshot.chapters.forEach { chapter -> firstChapterUrl.getOrPut(chapter.mangaId) { chapter.url } }
        return snapshot.mangas.asSequence()
            .filter { it.source == LOCAL_SOURCE_ID && it.favorite }
            .mapNotNull { manga -> firstChapterUrl[manga.id]?.let(TypedLocalChapterReference::parse)?.publicationKey?.let { candidateOf(manga, it) } }
            .toList()
    }

    private fun candidateOf(manga: Manga, key: PublicationKey): Candidate? {
        val info = controller.storedTexts.outlineOf(key)
        val epubInfo = if (info == null && epubResplitter != null) controller.storedEpubs.outlineOf(key) else null
        return when {
            // A rich text of an EPUB keeps its layout: it is never cut again from its text.
            info != null && needsConversion(info) && !controller.isRichText(key) -> Candidate(manga, key, epub = false)
            // An EPUB is converted once, when it is still the one unit an earlier version made of it.
            epubInfo != null && epubInfo.chapterCount == 1 && !epubInfo.hasPlan -> Candidate(manga, key, epub = true)
            else -> null
        }
    }

    private suspend fun migrateOne(
        candidate: Candidate,
        entry: LocalTextMigrationEntry,
        soFar: LocalTextMigrationResult,
    ): LocalTextMigrationResult {
        // The title may have changed while this waited for the lock: still in the library, still not open.
        val manga = repository.manga(candidate.manga.id)?.takeIf { it.favorite }
        return when {
            manga == null -> soFar
            manga.id in policy.openTitles() -> soFar.copy(deferred = soFar.deferred + 1)
            else -> runCatchingCancellable { if (candidate.epub) convertEpub(manga) else convert(manga) }.fold(
                onSuccess = { conversion -> recordOutcome(candidate, conversion, soFar) },
                // Opened in the reader meanwhile: nothing was kept, and it is no failure; the next pass takes it again.
                onFailure = { failure ->
                    if (failure is LocalTitleOpenedException) soFar.copy(deferred = soFar.deferred + 1) else recordFailure(candidate.key, entry, failure, soFar)
                },
            )
        }
    }

    private suspend fun recordOutcome(candidate: Candidate, conversion: Conversion, soFar: LocalTextMigrationResult) = when (conversion) {
        Conversion.CONVERTED -> soFar.copy(converted = soFar.converted + 1)
        Conversion.NOT_NEEDED -> {
            ledger.write(candidate.key, LocalTextMigrationEntry(LocalTextMigrationEntry.State.NOT_NEEDED, 0, candidate.version))
            soFar.copy(notNeeded = soFar.notNeeded + 1)
        }
        Conversion.GONE -> soFar
    }

    /** The EPUB [manga] cut by its navigation; nothing to convert when that gives fewer than two chapters. */
    private suspend fun convertEpub(manga: Manga): Conversion {
        val resplitter = checkNotNull(epubResplitter)
        val source = resplitter.storedEpubOf(manga)
        return when {
            source == null -> Conversion.GONE
            source.archive.byteSize > policy.maxEpubArchiveBytes -> Conversion.NOT_NEEDED
            // The stored navigation says at once whether there is anything to do; the archive is read only for a book with chapters.
            resplitter.navigationPlanOf(source).chapters.size < 2 -> Conversion.NOT_NEEDED
            else -> try {
                if (resplitter.resplit(manga, LibraryWrites(writeLibrary, mutableListOf()), source, openedMeanwhile = { manga.id in policy.openTitles() }) != null) Conversion.CONVERTED else Conversion.GONE
            } catch (expected: LocalEpubNotSplittable) {
                // The parsed book has fewer chapters than its stored navigation made it look.
                Conversion.NOT_NEEDED
            }
        }
    }

    private suspend fun recordFailure(
        key: PublicationKey,
        entry: LocalTextMigrationEntry,
        failure: Throwable,
        soFar: LocalTextMigrationResult,
    ): LocalTextMigrationResult {
        val attempts = entry.attempts + 1
        val gaveUp = attempts >= policy.maxAttempts
        Log.warn("Local", failure) {
            if (gaveUp) "Converting a local text to chapters failed $attempts times; leaving it as it is" else "Converting a local text to chapters failed; it is tried again next time"
        }
        ledger.write(
            key,
            LocalTextMigrationEntry(
                state = if (gaveUp) LocalTextMigrationEntry.State.GAVE_UP else LocalTextMigrationEntry.State.PENDING,
                attempts = attempts,
            ),
        )
        return soFar.copy(failed = soFar.failed + 1)
    }

    private enum class Conversion { CONVERTED, NOT_NEEDED, GONE }

    private suspend fun convert(manga: Manga): Conversion {
        val source = resplitter.storedTextOf(manga)
        return try {
            convert(manga, source)
        } finally {
            source?.close()
        }
    }

    private suspend fun convert(manga: Manga, source: LocalStoredText?): Conversion {
        val context = currentCoroutineContext()
        // A text too large to hold was cut by the large-text rules when it was imported, and is never converted: it is left as it is.
        val text = source?.takeUnless { it.isLarge }?.inMemoryText
        val detected = text?.let { policy.planner(it, source.detectionTitle) { context.ensureActive() } }
        // One chapter, or the very cut the title has: nothing to convert.
        return when {
            source == null -> Conversion.GONE
            text == null -> Conversion.NOT_NEEDED
            detected == null -> Conversion.GONE
            detected.chapters.size < 2 || detected.sameChaptersAs(source.currentPlan) -> Conversion.NOT_NEEDED
            else -> cutByFirstPlanThatFits(manga, source, plansToTry(text, detected))
        }
    }

    /** Replaces [manga] with its text cut by the first of [plans] the content store takes. */
    private suspend fun cutByFirstPlanThatFits(manga: Manga, source: LocalStoredText, plans: Sequence<TextSplitPlan>): Conversion {
        var result: LocalResplitResult? = null
        val iterator = plans.iterator()
        while (result == null && iterator.hasNext()) {
            val plan = iterator.next()
            result = try {
                resplitter.resplit(manga, plan, LibraryWrites(writeLibrary, mutableListOf()), known = source, openedMeanwhile = { manga.id in policy.openTitles() })
            } catch (tooLarge: TextSplitTooLargeException) {
                // Does not fit the store: the next, coarser cut may.
                Log.warn("Local", tooLarge) { "The chapters of a local text do not fit the content store; cutting it by length instead" }
                null
            }
        }
        return when {
            result == null -> throw LocalContentImportException("No chapter split of this text fits the content store.")
            result.changed -> Conversion.CONVERTED
            else -> Conversion.NOT_NEEDED
        }
    }

    /** The detected plan, then the text cut by length at the smallest section size that fits. */
    private fun plansToTry(text: String, detected: TextSplitPlan): Sequence<TextSplitPlan> = sequence {
        yield(detected)
        for (sectionChars in MIGRATION_SECTION_CHARS) {
            val starts = textSizeSectionStarts(text, sectionChars)
            if (starts.size >= 2) {
                yield(
                    TextSplitPlan(
                        detectorVersion = detected.detectorVersion,
                        titleHint = detected.titleHint,
                        chapters = starts.mapIndexed { index, start ->
                            TextSplitChapter(startUtf16 = start, title = "", kind = TextSplitChapterKind.PART, partNumber = index + 1)
                        },
                    ),
                )
            }
        }
    }

    private fun needsConversion(info: LocalTextOutlineInfo): Boolean = when {
        info.planDetectorVersion == null -> info.chapterCount == 1
        // A cut the user made is theirs; so is one the book's own navigation or headings made (docs/architecture/0010
        // section 3.8), which no detector decided; one a detector made is redone by a newer detector.
        else -> !info.planUserAdjusted && info.planSource == TextSplitPlanSource.DETECTOR && info.planDetectorVersion < TEXT_AUTO_MIGRATION_VERSION
    }
}

/**
 * The detector version below which a stored TXT plan is cut again in the background, and the version a "not needed" verdict
 * holds for. This is a decision of its own, not [dev.shinsou.kmp.content.acquisition.TEXT_OUTLINE_DETECTOR_VERSION]: that one is
 * recorded in every plan (and so is part of its digest, hence of the identity of the book), while a plan is redone by the
 * background conversion only when this is raised on purpose. Detector improvements that leave the books already imported
 * alone (docs/reports/0013 sections 8 and 9) do not raise it, however the detector's version is counted: books keep the plan
 * they were stored with, and an import of the same file finds that plan again ([LocalTextResolver.storedSplitPlan]).
 */
internal const val TEXT_AUTO_MIGRATION_VERSION: Int = 1

/** How many times the conversion of one title is tried before it is left as it is. */
internal const val DEFAULT_MAX_MIGRATION_ATTEMPTS: Int = 3

/** 32 MiB: the archive is read whole and extracted whole, a few times its size in the heap (a phone's heap is small). */
internal const val DEFAULT_MAX_AUTO_CONVERSION_EPUB_BYTES: Long = 32L * 1024 * 1024

/** The section lengths a text too big to cut by its headings is cut by, smallest first. */
private val MIGRATION_SECTION_CHARS: List<Int> = TEXT_SPLIT_SECTION_CHARS + listOf(100_000, 200_000, 500_000)
