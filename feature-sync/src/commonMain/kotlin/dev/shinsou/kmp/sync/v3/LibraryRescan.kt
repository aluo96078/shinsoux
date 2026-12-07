package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.data.AppSnapshot
import dev.shinsou.kmp.data.ShinsouRepository
import dev.shinsou.kmp.domain.model.AppSettings
import kotlin.concurrent.Volatile
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The rescan of the library (docs/architecture/0017 sections 9.30 and 9.31): every syncable thing in the library is given a mark that is not
 * there, in short batches, as the first sign-in always did, instead of one transaction over the whole library that a steady stream of small
 * edits could keep from ever finishing.
 *
 * - A batch is one short transaction, under the lock the observer marks under, for at most [BATCH] things of one kind. It reads the library
 *   as it is then and merges its seed with the marks that are there ([SeedMerge]: a mark that is there stays, only a removal the library
 *   disproves is made live again), so a library read that is a little behind never takes a newer mark of an edit back.
 * - The scan belongs to the generation of the request for it ([SyncV3Store.rescanGeneration]); a request made while it runs makes it stop
 *   at its next transaction (what it did stays: marks only add), and the next cycle begins again from the first batch. `initial_done` is set
 *   by the last transaction, only if the generation is still the one it began with.
 * - A transaction does not read the library while an edit is stored and not published ([SyncV3Store.editInFlight]): it waits, with nothing
 *   held, for the publication and tries the same step again with the plan it has; only a publication that does not come ends the cycle (section 9.33).
 */
internal class LibraryRescan(
    private val repository: ShinsouRepository,
    private val store: SyncV3Store,
    private val clocks: SyncClockKeeper,
    /** Runs in a transaction with the library as it is there: the repository intents. */
    private val repositories: (AppSnapshot) -> Unit,
    /** Runs in the last transaction: what is not in the library (the installed packages). */
    private val finish: () -> Unit,
    /** Asks for another cycle when the scan stopped. */
    private val again: () -> Unit,
) {
    /** A test seam: runs between two batches, in no transaction, with the number of batches done. */
    @Volatile var afterBatch: ((Int) -> Unit)? = null

    /** How long a transaction waits for an edit that is stored to be published before the cycle is given up (it only runs out when the publication itself is stuck). */
    @Volatile var publishTimeoutMillis: Long = PUBLISH_TIMEOUT_MILLIS

    /** What the last [run] did: its batches, and the most things any of them marked. */
    var batches = 0
        private set
    var largestBatch = 0
        private set

    /** The whole scan; true when it ended with `initial_done` set, false when it stopped (asked for again, or an edit is stored and not published). */
    suspend fun run(): Boolean {
        batches = 0
        largestBatch = 0
        val generation = store.rescanGeneration()
        // The first transaction is the repositories' step; with an edit that is stored and not published it is not done and nothing is read.
        var going = transaction(generation, repositories)
        val plan = if (going) Plan(repository.currentSnapshot) else null
        for (phase in PHASES) {
            for (ids in plan?.idsOf(phase).orEmpty().chunked(BATCH)) {
                going = going && transaction(generation) { snapshot -> seed(phase, snapshot, ids.toHashSet(), ids.size) }
                if (going) afterBatch?.invoke(batches)
            }
        }
        going = going && transaction(generation) { snapshot -> rest(snapshot) }
        going = going && transaction(generation) {
            finish()
            clocks.persistClock()
            store.setMeta(SyncV3Service.META_INITIAL_DONE, "1")
            store.setMeta(SyncV3Service.META_SEEDED_KINDS, SyncV3Service.SEEDED_KINDS_VERSION)
        }
        if (!going) again()
        return going
    }

    /**
     * [block] in a transaction with the library as it is now, read again each time it is tried. False (nothing done) when the scan was asked
     * for again since [generation]. With an edit stored and not published the library read would be behind its marks and intents: the
     * transaction and the lock are let go, the publication is waited for (at most [publishTimeoutMillis]) and the same step is tried again,
     * the plan kept; false when it did not come, as then the scan is not the thing to wait for (section 9.33).
     */
    private suspend fun transaction(generation: Long, block: (AppSnapshot) -> Unit): Boolean {
        var result: Boolean? = null
        while (result == null) {
            var waitFor = 0L
            val outcome = clocks.marking {
                val snapshot = repository.currentSnapshot
                when {
                    store.rescanGeneration() != generation -> Outcome.ASKED_AGAIN
                    store.editInFlight(snapshot.revision) -> Outcome.IN_FLIGHT.also { waitFor = store.inFlightRevision() ?: 0L }
                    else -> Outcome.DONE.also { block(snapshot) }
                }
            }
            result = when (outcome) {
                Outcome.DONE -> true
                Outcome.ASKED_AGAIN -> false
                Outcome.IN_FLIGHT -> if (published(waitFor)) null else false
            }
        }
        return result
    }

    private suspend fun published(revision: Long): Boolean =
        withTimeoutOrNull(publishTimeoutMillis) { repository.snapshot.first { it.revision >= revision } } != null

    private enum class Outcome { DONE, ASKED_AGAIN, IN_FLIGHT }

    private fun seed(phase: Int, snapshot: AppSnapshot, wanted: Set<Long>, count: Int) {
        largestBatch = maxOf(largestBatch, count)
        SeedMerge(store, clocks).write(seedOf(phase, snapshot, wanted))
        clocks.persistClock()
        batches++
    }

    /** The categories and the settings, which are few: one batch. */
    private fun rest(snapshot: AppSnapshot) {
        val only = EMPTY.copy(categories = snapshot.categories, settings = snapshot.settings)
        SeedMerge(store, clocks).write(SyncDiff.markAll(only, clocks::clockAt).filter { it.kind == SyncKinds.CATEGORY || it.kind == SyncKinds.SETTING })
        clocks.persistClock()
        batches++
    }

    private fun seedOf(phase: Int, snapshot: AppSnapshot, wanted: Set<Long>): List<DirtyEntry> = when (phase) {
        LIBRARY_PHASE -> SyncDiff.markAll(EMPTY.copy(mangas = snapshot.mangas.filter { it.id in wanted }), clocks::clockAt)
            .filter { it.kind == SyncKinds.LIBRARY }
        UNIT_PHASE -> SyncDiff.markAll(EMPTY.copy(chapters = snapshot.chapters.filter { it.id in wanted }), clocks::clockAt)
            .filter { it.kind == SyncKinds.UNIT }
        else -> {
            // The newest history row of each title, which needs the chapters of the title to say whose a row is.
            val chapters = snapshot.chapters.filter { it.mangaId in wanted }
            val chapterIds = chapters.mapTo(HashSet()) { it.id }
            val histories = snapshot.histories.filter { it.chapterId in chapterIds }
            SyncDiff.markAll(EMPTY.copy(chapters = chapters, histories = histories), clocks::clockAt)
                .filter { it.kind == SyncKinds.HISTORY || it.kind == SyncKinds.PROGRESS }
        }
    }

    /** The ids of each phase, in order, from the library as it is when the scan begins. */
    private class Plan(snapshot: AppSnapshot) {
        private val favorites = snapshot.mangas.filter { it.favorite }.map { it.id }.sorted()
        private val marked = snapshot.chapters.filter { it.read || it.bookmark || it.lastPageRead > 0 }.map { it.id }.sorted()
        private val withHistory: List<Long> = run {
            val mangaOf = snapshot.chapters.associate { it.id to it.mangaId }
            snapshot.histories.mapNotNull { mangaOf[it.chapterId] }.distinct().sorted()
        }

        fun idsOf(phase: Int): List<Long> = when (phase) {
            LIBRARY_PHASE -> favorites
            UNIT_PHASE -> marked
            else -> withHistory
        }
    }

    companion object {
        /** Things in one batch: the most one transaction writes the marks of. */
        const val BATCH = 200
        const val PUBLISH_TIMEOUT_MILLIS = 5_000L
        private const val LIBRARY_PHASE = 0
        private const val UNIT_PHASE = 1
        private const val HISTORY_PHASE = 2
        private val PHASES = listOf(LIBRARY_PHASE, UNIT_PHASE, HISTORY_PHASE)

        /** A library with nothing in it: the base of what a batch hands [SyncDiff.markAll]. */
        private val EMPTY = AppSnapshot(categories = emptyList(), settings = AppSettings())
    }
}
