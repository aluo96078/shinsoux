package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.data.AppSnapshot
import dev.shinsou.kmp.data.SnapshotChange
import dev.shinsou.kmp.data.SnapshotMutationObserver
import dev.shinsou.kmp.domain.model.AppSettings
import dev.shinsou.kmp.domain.model.ExtensionRepo
import dev.shinsou.kmp.domain.model.Category
import dev.shinsou.kmp.domain.model.Manga
import dev.shinsou.kmp.contract.AccountPackage
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.MARK_CHUNK
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.META_ERROR
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.META_INITIAL_DONE
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.META_SEEDED_KINDS
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.META_USER_ID
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.PACKAGE_FIELDS
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.PACKAGE_KEY
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.SEEDED_KINDS_VERSION
import dev.shinsou.kmp.logging.Log
import kotlin.concurrent.Volatile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * The one owner of dirty tracking: the library observer that marks local edits, the once-per-
 * session seeding and the installed packages this device last reported. [signalDirty] asks for an
 * automatic cycle. Edits of repositories are not marked: they change the repository's intent
 * (`sync3_repo_intent`, see [RepositoryIntents]) in the same transaction.
 */
@OptIn(ExperimentalUuidApi::class)
internal class SyncDirtyTracker(
    private val context: SyncV3Context,
    private val clocks: SyncClockKeeper,
    private val signalDirty: () -> Unit,
    /** Runs when the marks of an edit are stored and its snapshot is not published yet; nothing in production, a seam for tests. */
    private val afterMarksStored: () -> Unit = {},
) {
    private val repository = context.repository
    private val store = context.store
    private val identity = context.identity
    private val intentMigration = RepositoryIntentMigration(context, clocks)

    /** What this device has installed, as last reported by the composition; null until reported. */
    @Volatile var installedPackages: List<AccountPackage>? = null

    private val observerMutex = Mutex()
    internal val dirtyObserver: SnapshotMutationObserver = DirtyObserver()
    private val observerInstalled = MutableStateFlow(false)

    /** Set inside the observer's transaction when it wrote something; the sync is signalled once the snapshot is published. */
    @Volatile private var signalNeeded = false

    /** Set when an edit could not be marked: the library is scanned again from the start once that edit is published. */

    /**
     * Idempotent, and serialised with [removeObserver]: restoring a session while it is being
     * signed out cannot leave a tracker behind, because the account is re-checked under the lock
     * that sign-out holds while it forgets the account.
     */
    suspend fun installObserver() = observerMutex.withLock {
        try {
            if (store.meta(META_USER_ID) != null) {
                // No edit is between its marks and its publication while no observer is installed.
                store.clearEditInFlight()
                settlePendingRemap(repository.openedRevision)
                dropDanglingCategoryBindings()
            }
        } finally {
            // A cleanup that failed is tried again by the next cycle (the session is not ready until it worked); edits are seen meanwhile.
            if (!observerInstalled.value && store.meta(META_USER_ID) != null) {
                repository.setMutationObserver(dirtyObserver)
                observerInstalled.value = true
            }
        }
    }

    /**
     * The entries of the journal that read whole. An entry that does not (one line of it is damaged) is never applied in part: it is
     * dropped with an error in the log, and the library is marked for a full rescan (`initial_done` = 0) so the sync tables meet the
     * snapshot again; a tombstone that was in it is lost (section 9.24). A meta that reads as nothing at all is cleared, so the barrier
     * does not wait for it forever. Inside a transaction of its own when it has to write.
     */
    fun journalEntries(): List<RemapEntry> {
        val text = store.meta(SyncV3Service.META_PENDING_REMAP) ?: return emptyList()
        val read = RemapJournal.read(text)
        if (read.damaged) {
            Log.warn("Sync", null) { "The journal of a replacement is damaged; the entries that cannot be read are dropped and the library is scanned again" }
            store.transaction {
                store.setMeta(SyncV3Service.META_PENDING_REMAP, RemapJournal.encode(read.entries))
                store.setMeta(META_ERROR, "the journal of a replacement was damaged and dropped")
                store.requestRescan()
                read.cascade?.let { forgetCategoryBindings(it.ids, it.all) }
            }
        }
        return read.entries
    }

    /**
     * An entry that renumbered or removed categories was lost: what the sync tables bind to those ids is no longer known to be right (the id may
     * be another category's now), so the bindings of [ids] (all of them when [all]) are dropped, and the rescan that follows binds the categories
     * the snapshot has as new ones. The account keeps the old records (orphans); nothing is sent for them (section 9.26).
     */
    private fun forgetCategoryBindings(ids: Set<Long>, all: Boolean) {
        val bound = store.allCategoryBindings().keys
        val forgotten = if (all) bound + ids else ids
        // In the same transaction: until the rescan binds these ids again (to uuids of their own) no record of the account is matched to
        // them by name, so a category that is another one now is not taken for the old one (section 9.27).
        store.forbidAdoption(forgotten)
        bound.filter { it in forgotten }.forEach(store::unbindCategory)
    }

    /** Names this process: a journal entry of another one is judged by the revision the file had at start. A seam for tests (a restart). */
    @Volatile internal var session: String = Uuid.random().toString()

    /** Makes what is in the journal now the work of an earlier process, as a restart does; a seam for tests. */
    internal fun startNewSession() { session = "restart-" + session }

    /**
     * A start whose file holds the snapshot of revision [diskRevision] ([ShinsouRepository.openedRevision]): what an earlier process
     * kept for a revision the file has is applied now, in order, and what it kept for a revision the file does not have is dropped,
     * because that replacement did not happen as far as anything on disk can tell. Idempotent.
     */
    fun settlePendingRemap(diskRevision: Long) {
        if (!clocks.isInstalled()) return
        val settled = try {
            clocks.marking { settleEarlier(diskRevision) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (logged: Throwable) {
            // A failure of the program itself (not of the disk) would come back at every start: the entry is dropped (section 9.25).
            if (!isProgrammatic(logged)) throw logged
            quarantine(logged, earlier = diskRevision, own = -1L)
        }
        if (settled) signalDirty()
    }

    /** The entries of other processes: applied when [diskRevision] covers them, dropped when it does not. Inside [SyncClockKeeper.marking]. */
    private fun settleEarlier(diskRevision: Long): Boolean {
        lowerRemapRevision(diskRevision)
        val entries = journalEntries()
        val (earlier, own) = entries.partition { it.session != session }
        if (earlier.isEmpty()) return false
        val (known, lost) = earlier.partition { it.revision <= diskRevision }
        applyEntries(known)
        store.setMeta(SyncV3Service.META_PENDING_REMAP, RemapJournal.encode(own))
        if (known.isNotEmpty() || lost.isNotEmpty()) clocks.persistClock()
        return known.isNotEmpty()
    }

    /** A whole replacement of an earlier process that the file did not get must not hold the promotion back until the revision catches up. */
    private fun lowerRemapRevision(diskRevision: Long) {
        val text = store.meta(SyncV3Service.META_REMAP_REV) ?: return
        val revision = text.substringBefore(':').toLongOrNull() ?: return
        if (text.substringAfter(':', "") != session && revision > diskRevision) {
            store.setMeta(SyncV3Service.META_REMAP_REV, "$diskRevision:$session")
        }
    }

    /** Applies, in order, every entry of this process that [revision] (a revision on disk) covers; the sync is asked for a cycle when one was. */
    fun applyDurable(revision: Long) {
        if (store.meta(SyncV3Service.META_PENDING_REMAP) == null) return
        try {
            val applied = clocks.marking {
                // Entries of an earlier process (a cleanup at start that failed) are judged by the revision the file had then.
                val settled = settleEarlier(repository.openedRevision)
                val entries = journalEntries()
                val due = entries.filter { it.session == session && it.revision <= revision }
                if (due.isNotEmpty()) {
                    applyEntries(due)
                    store.setMeta(SyncV3Service.META_PENDING_REMAP, RemapJournal.encode(entries - due.toSet()))
                    clocks.persistClock()
                }
                settled || due.isNotEmpty()
            }
            if (applied) signalDirty()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (logged: Throwable) {
            // The entries stay: the next durable snapshot applies them. Nothing else of the sync depends on this.
            store.setMeta(META_ERROR, "applying the category remap failed: ${logged.message}")
            // Unless the program itself cannot replay one of them: that one would block the barrier for good (section 9.25).
            if (isProgrammatic(logged) && quarantineQuietly(logged, revision)) signalDirty()
        }
    }

    /** [quarantine] for a durable snapshot: a failure of the disk on the way leaves the entries for the next one, as it always did. */
    private fun quarantineQuietly(cause: Throwable, revision: Long): Boolean = try {
        quarantine(cause, earlier = repository.openedRevision, own = revision)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (logged: Throwable) {
        store.setMeta(META_ERROR, "replaying the journal of a replacement failed: ${logged.message}")
        false
    }

    /** Test seam: called after the quarantine has read the journal and before it changes anything. */
    @Volatile internal var afterQuarantineRead: (() -> Unit)? = null


    /** Test seam: called with each entry just before it is replayed. */
    @Volatile internal var beforeReplay: ((RemapEntry) -> Unit)? = null

    /** A failure that comes from the program (a bad argument, a state it did not expect), as against the disk or the database. */
    private fun isProgrammatic(error: Throwable): Boolean = error is IllegalArgumentException || error is IllegalStateException ||
        error is IndexOutOfBoundsException || error is NoSuchElementException || error is ArithmeticException ||
        error is UnsupportedOperationException || error is ClassCastException

    /**
     * Replays the entries that were due ([earlier] is the revision on disk for entries of another process, [own] for this one) one by one,
     * each in its own transaction: one that fails in the program is dropped whole with an error in the log and the library is scanned
     * again; the others are applied. A failure of the disk stops it (the entries stay, as before). True when something was applied or dropped.
     */
    private fun quarantine(cause: Throwable, earlier: Long, own: Long): Boolean {
        var changed = false
        val read = journalEntries()
        afterQuarantineRead?.invoke()
        for (entry in read) {
            if (entry.revision > (if (entry.session == session) own else earlier)) continue
            try {
                // Read again inside the transaction that changes it: a removal from the account made meanwhile took what it withdrew out of
                // the journal, and an entry that is no longer there as it was read is not applied over it (section 9.26).
                changed = clocks.marking { replayOne(entry) } || changed
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (logged: Throwable) {
                if (!isProgrammatic(logged)) throw logged
                Log.warn("Sync", logged) { "An entry of the journal of a replacement cannot be replayed; it is dropped and the library is scanned again (after: ${cause.message})" }
                changed = clocks.marking { dropOne(entry, logged) } || changed
            }
        }
        return changed
    }

    /** Where the journal holds the entry that was read as [entry] (the same revision, process and kind; a removal from the account may have trimmed what is in it). */
    private fun indexOfSame(now: List<RemapEntry>, entry: RemapEntry): Int =
        now.indexOfFirst { it.revision == entry.revision && it.session == entry.session && it.whole == entry.whole }

    /** [entry] applied and removed in this transaction, if the journal still holds it exactly as it was read. */
    private fun replayOne(entry: RemapEntry): Boolean {
        val now = journalEntries()
        val current = now.getOrNull(indexOfSame(now, entry)) ?: return false
        applyEntries(listOf(current))
        store.setMeta(SyncV3Service.META_PENDING_REMAP, RemapJournal.encode(now - current))
        clocks.persistClock()
        return true
    }

    /**
     * [entry] that cannot be replayed, taken out of the journal (if it is still there as read). One that may have renumbered or removed
     * categories takes every entry after it with it (they were worked out from it) and the bindings of the ids they name; the rescan
     * binds the categories the snapshot has as new ones.
     */
    private fun dropOne(entry: RemapEntry, error: Throwable): Boolean {
        val now = journalEntries()
        val index = indexOfSame(now, entry)
        if (index < 0) return false
        val lost = if (now[index].touchesCategories) now.drop(index) else listOf(now[index])
        store.setMeta(SyncV3Service.META_PENDING_REMAP, RemapJournal.encode(now - lost.toSet()))
        store.setMeta(META_ERROR, "an entry of the journal of a replacement could not be replayed and was dropped: ${error.message}")
        store.requestRescan()
        if (now[index].touchesCategories) forgetCategoryBindings(lost.flatMapTo(HashSet()) { it.categoryIds }, all = false)
        return true
    }

    /**
     * What each [entries] item says, in the sync tables, in one transaction (the caller's): the marks of the categories whose ids
     * move are read, the ids whose meaning changes are cleared and unbound, the bindings and the carried marks go to the new ids, and
     * the marks that are new are stamped now.
     */
    private fun applyEntries(entries: List<RemapEntry>) {
        for (entry in entries) {
            beforeReplay?.invoke(entry)
            val carried = entry.moves.map { it to store.dirtyFor(SyncKinds.CATEGORY, categoryRef(it.from)) }
            for (id in entry.affected) {
                store.deleteDirty(store.dirtyFor(SyncKinds.CATEGORY, categoryRef(id)))
                store.unbindCategory(id)
            }
            for ((move, rows) in carried) {
                move.uuid?.let { store.bindCategory(move.to, it) }
                store.mark(rows.map { it.copy(ref = categoryRef(move.to)) })
            }
            store.mark(entry.fresh.map { it.copy(clock = clocks.nextClock()) })
            // The repository intents of the same replacement, from the same marks, stamped now.
            applyRepositoryPart(entry, entry.repos)
        }
    }

    /** The intent changes an [entry] holds (marks with no clock yet, the URLs the library no longer has), stamped now, for the repositories of [repos]. */
    private fun applyRepositoryPart(entry: RemapEntry, repos: List<ExtensionRepo>) {
        if (entry.repoMarks.isNotEmpty()) applyRepositoryMarks(entry.repoMarks.map { it.copy(clock = clocks.nextClock()) }, repos, seeding = false)
        for (url in entry.deletedRepos) {
            store.repoIntent(url)?.takeIf { it.want == RepoWant.Live }?.let { store.saveRepoIntent(RepositoryIntents.deletedHere(it, clocks.nextClock())) }
        }
    }

    /**
     * A binding names a category by its local id; one whose id has no category in the snapshot (the snapshot on disk is behind
     * the sync tables after a stop) would be handed to whatever takes the id. Dropping it is idempotent, and loses nothing the
     * projection does not already ignore (an unbound record is added again).
     */
    private fun dropDanglingCategoryBindings() {
        val present = repository.currentSnapshot.categories.mapTo(HashSet()) { it.id }
        val dangling = store.allCategoryBindings().keys.filter { it !in present }
        if (dangling.isEmpty()) return
        store.transaction { dangling.forEach(store::unbindCategory) }
    }

    /** Removes the tracker, then runs [afterRemoval] before another install can observe the state. */
    suspend fun removeObserver(afterRemoval: () -> Unit = {}) = observerMutex.withLock {
        if (observerInstalled.value) {
            repository.setMutationObserver(null)
            observerInstalled.value = false
        }
        afterRemoval()
    }

    /** Marks every installed package whose record on this device differs (or is missing); see [SyncV3Service.packagesChanged]. */
    fun markPackages(): Unit = clocks.marking {
        val installed = installedPackages ?: return@marking
        val entries = ArrayList<DirtyEntry>()
        for (pkg in installed) {
            // The server would refuse a key like that for good; a repository that is not https can never go up
            // (the pin of the others is read when it is sent): neither is queued.
            if (!PACKAGE_KEY.matches(pkg.packageId) || !isSyncableRepositoryUrl(pkg.repositoryUrl)) continue
            val stored = store.loadRecord(SyncKinds.PACKAGE, pkg.packageId)
            val live = stored != null && stored.state.deleted?.value != true
            for (field in PACKAGE_FIELDS) {
                val value = packageValue(pkg, field)
                if (value == null || (live && stored?.state?.fields?.get(field)?.value == value)) continue
                entries += DirtyEntry(SyncKinds.PACKAGE, packageRef(pkg.packageId), field, clocks.nextClock())
            }
        }
        if (entries.isEmpty()) return@marking
        val waiting = journalEntries()
        if (waiting.isEmpty()) {
            store.mark(entries)
        } else {
            // Behind a replacement that is not on disk: written with it, when the file has it (section 9.24).
            val extra = RemapEntry(repository.currentSnapshot.revision, session, emptyList(), emptyList(), entries.map { it.copy(clock = "") })
            store.setMeta(SyncV3Service.META_PENDING_REMAP, RemapJournal.encode(RemapJournal.append(waiting, extra)))
        }
        clocks.persistClock()
    }

    /** Marks [url] removed from the account; see [SyncV3Service.forgetRepository]. */
    fun markRepositoryForgotten(url: String) = markRepositoriesForgotten(listOf(url))

    /** Marks every one of [urls] removed from the account, and [scope] (its identity) as removed too, all in one transaction. */
    fun markRepositoriesForgotten(urls: Collection<String>, scope: String? = null) {
        clocks.marking {
            store.transaction {
                val wish = clocks.nextClock()
                // The records the mirror holds under this identity are read in the very transaction that writes the scope: a download
                // that lands between the two would otherwise bring a spelling the scan missed after the scope was last looked at.
                val held = if (scope == null) emptyList() else store.recordKeys(SyncKinds.REPOSITORY).filter { context.repositoryIdentityOf(it) == scope }
                (urls + held).filter { it.isNotBlank() }.distinct()
                    .forEach { url -> store.saveRepoIntent(RepositoryIntents.forgotten(store.repoIntent(url), url, clocks.nextClock())) }
                if (scope != null) store.putForgetScope(scope, wish)
                withdrawAddsFromJournal((urls + held).toSet(), scope)
            }
            clocks.persistClock()
        }
    }

    /**
     * The user's removal from the account, made now, is newer than any addition a replacement (or an edit behind it) is waiting to
     * make: those additions of the repositories named, or of the identity [scope], are taken out of the journal in the same transaction
     * that writes the removal, so applying the journal later cannot bring them back. What is added after the removal is written after it
     * and is not touched.
     */
    private fun withdrawAddsFromJournal(urls: Set<String>, scope: String?) {
        val entries = journalEntries()
        if (entries.isEmpty()) return
        fun named(url: String) = url in urls || (scope != null && context.repositoryIdentityOf(url) == scope)
        val cleaned = entries.map { e ->
            e.copy(
                repoMarks = e.repoMarks.filterNot { named(it.ref.substring(2)) },
                repos = e.repos.filterNot { named(it.baseUrl) },
                deletedRepos = e.deletedRepos.filterNot(::named),
            )
        }.filterNot { it.isEmpty && it.repos.isEmpty() }
        if (cleaned != entries) store.setMeta(SyncV3Service.META_PENDING_REMAP, RemapJournal.encode(cleaned))
    }

    /**
     * Changes the intents for the repository [marks] of a diff ([SyncDiff.diff] or [SyncDiff.markAll]),
     * which hold the clocks it stamped; [repos] is the snapshot they were made from. A re-add (a
     * `~deleted=false` mark) wants the repository live again with all its fields; other marks edit the
     * fields of an intent that wants it live. When [seeding] (the first sign-in), only a repository
     * with no wish yet gets one, so what the user already decided is kept. Returns whether anything changed.
     */
    private fun applyRepositoryMarks(marks: List<DirtyEntry>, repos: List<ExtensionRepo>, seeding: Boolean): Boolean {
        val byUrl = repos.associateBy { it.baseUrl }
        var changed = false
        for ((ref, rows) in marks.groupBy { it.ref }) {
            val repo = byUrl[ref.substring(2)]
            val existing = repo?.let { store.repoIntent(it.baseUrl) }
            val next = repo?.let { intentAfterMarks(existing, it, rows, seeding) }
            if (next != null && next != existing) {
                store.saveRepoIntent(next)
                changed = true
            }
        }
        return changed
    }

    /** A scan: a live wish that has never reached the account takes what the library says, with no clock raised; any other is kept (section 9.34). */
    private fun scanned(intent: RepoIntent, repo: ExtensionRepo, seedClocks: Map<String, String>): RepoIntent =
        if (intent.want == RepoWant.Live && store.loadRecord(SyncKinds.REPOSITORY, intent.url) == null) RepositoryIntents.unuploaded(intent, repo, seedClocks) else intent

    private fun intentAfterMarks(existing: RepoIntent?, repo: ExtensionRepo, rows: List<DirtyEntry>, seeding: Boolean): RepoIntent? {
        val readd = rows.firstOrNull { it.field == DirtyEntry.DELETED_FIELD && it.aux == "false" }
        val fieldClocks = rows.filter { it.field != DirtyEntry.DELETED_FIELD }.associate { it.field to it.clock }
        val wantClock = readd?.clock ?: rows.first().clock
        val adds = readd != null || (seeding && (existing == null || existing.want == RepoWant.None))
        return when {
            adds -> {
                // Added again here: the user's newer wish ends the removal of every spelling of it.
                if (!seeding) context.repositoryIdentityOf(repo.baseUrl)?.let(store::deleteForgetScope)
                RepositoryIntents.added(existing, repo, wantClock) { fieldClocks[it] ?: wantClock }
            }
            seeding -> existing?.let { scanned(it, repo, fieldClocks) }
            existing == null -> null
            else -> RepositoryIntents.edited(existing, repo, fieldClocks)
        }
    }

    /** `live` to `none` for each repository in [previous] that [next] no longer has. Returns whether anything changed. */
    private fun markRepositoriesDeletedHere(previous: AppSnapshot, next: AppSnapshot): Boolean {
        val kept = next.extensionRepositories.mapTo(HashSet()) { it.baseUrl }
        val wanted = previous.extensionRepositories
            .filter { it.baseUrl !in kept }
            .mapNotNull { store.repoIntent(it.baseUrl)?.takeIf { intent -> intent.want == RepoWant.Live } }
        wanted.forEach { store.saveRepoIntent(RepositoryIntents.deletedHere(it, clocks.nextClock())) }
        return wanted.isNotEmpty()
    }

    /**
     * The rescan: see [LibraryRescan] (short batches that resume, section 9.30). Its first transaction does what concerns the repositories,
     * with the library as it is there: the repositories that are no longer in it but that this device still wants live (the intent of a
     * local deletion that could not be written) become "none" so they are not uploaded, and a repository with no wish yet gets one. It
     * does not run while an edit is stored and not published (section 9.30): that edit's intent is written and its library is not
     * published, so the library read would say the repository is gone.
     */
    internal val rescan = LibraryRescan(repository, store, clocks, ::repositoryStep, { markPackages() }, { signalDirty() })

    private fun repositoryStep(snapshot: AppSnapshot) {
        dropLiveIntentsOfRepositoriesGoneFrom(snapshot)
        val only = snapshot.copy(
            mangas = emptyList(), chapters = emptyList(), histories = emptyList(), categories = emptyList(), settings = AppSettings(),
        )
        val marks = SyncDiff.markAll(only, clocks::clockAt).filter { it.kind == SyncKinds.REPOSITORY }
        applyRepositoryMarks(marks, snapshot.extensionRepositories, seeding = true)
        clocks.persistClock()
    }

    private fun dropLiveIntentsOfRepositoriesGoneFrom(snapshot: AppSnapshot) {
        val here = snapshot.extensionRepositories.mapTo(HashSet()) { it.baseUrl }
        store.repoIntents().filter { it.want == RepoWant.Live && it.url !in here }
            .forEach { store.saveRepoIntent(RepositoryIntents.deletedHere(it, clocks.nextClock())) }
    }

    /**
     * Everything is marked once per session. A session that began before a kind was synced
     * (repositories and settings came later) gets that kind marked once here, without touching
     * edits still waiting to be sent.
     */
    /** The repositories' state of before the intents (section 6): once, before anything else reads the repositories. */
    fun migrateRepositories() = intentMigration.runOnce()

    /** False when a rescan of the library began and was stopped by a request for another (the cycle ends there, section 9.31). */
    suspend fun ensureSeeded(): Boolean {
        // State of before the intents (docs/architecture/0017 section 6) first, whatever else is due.
        intentMigration.runOnce()
        if (store.meta(META_INITIAL_DONE) != "1") return rescan.run()
        seedLaterKinds()
        return true
    }

    private fun seedLaterKinds() {
        // Reported packages are compared with their stored records every time, so a report that
        // arrived before the clock existed (or while signed out) is not lost.
        markPackages()
        val seeded = store.meta(META_SEEDED_KINDS)
        if (seeded == SEEDED_KINDS_VERSION) return
        // Version 3 already seeded settings; version 4 added packages (marked above).
        val seedSettings = seeded != "3"
        val pending = HashMap<Pair<String, String>, Set<String>>()
        val entries = SyncDiff.markAll(repository.currentSnapshot, clocks::clockAt).filter { e ->
            seedSettings && e.kind == SyncKinds.SETTING &&
                e.field !in pending.getOrPut(e.kind to e.ref) { store.dirtyFor(e.kind, e.ref).mapTo(HashSet()) { it.field } }
        }
        entries.chunked(MARK_CHUNK).forEach { store.mark(it) }
        if (seedSettings) reseedRepositories()
        clocks.persistClock()
        store.setMeta(META_SEEDED_KINDS, SEEDED_KINDS_VERSION)
    }

    /**
     * Repositories used to be deleted from the account whenever they were deleted here, so an
     * account can hold tombstones for repositories some device still has. Wanting each local
     * repository live again with the current clock (not the clock 0 of [SyncDiff.markAll]) lets such
     * a device bring them back, over a removal from the account it made before. A repository the user
     * removed from the account on this device ([RepoWant.Forget], also one the migration just made of a
     * pending removal) is left as it is: that is the user's own newer wish.
     */
    private fun reseedRepositories(): Unit = clocks.marking {
        val repos = repository.currentSnapshot.extensionRepositories.filter { it.baseUrl.isNotBlank() }.distinctBy { it.baseUrl }
        for (repo in repos) {
            val existing = store.repoIntent(repo.baseUrl)
            if (existing?.want != RepoWant.Forget) {
                store.saveRepoIntent(RepositoryIntents.added(existing, repo, clocks.nextClock()) { clocks.nextClock() })
            }
        }
    }

    private inner class DirtyObserver : SnapshotMutationObserver {
        private val env = object : SyncDiffEnv {
            override fun nextClock(): String = clocks.nextClock()

            override fun tombstoneWork(manga: Manga): Pair<String, String?>? {
                val work = identity.workOf(manga)
                if (work != null) return work.recordKey to (work as? SyncedWork.Sourced)?.key?.hash
                return store.rememberedWork(manga.id)
            }

            override fun categoryUuid(localId: Long): String? = store.categoryUuid(localId)

            override fun forgetCategory(localId: Long) = store.unbindCategory(localId)
        }

        override suspend fun beforeCommit(previous: AppSnapshot, next: AppSnapshot, change: SnapshotChange) = observe(previous, next, change)

        /** The sync is told after the snapshot is published (and, for the atomic path, after the host transaction committed): not before. */
        override suspend fun afterCommit(previous: AppSnapshot, next: AppSnapshot, change: SnapshotChange) {
            if (signalNeeded) {
                signalNeeded = false
                signalDirty()
            }
        }

        /** What the journal holds for a revision the file has is applied: see [RemapJournal]. */
        override suspend fun afterDurable(durable: AppSnapshot) = applyDurable(durable.revision)

        private fun observe(previous: AppSnapshot, next: AppSnapshot, change: SnapshotChange) {
            val whole = change == SnapshotChange.WHOLE_REPLACEMENT
            // Refused until the journal has been read as empty in this very transaction: a journal that cannot be read may hold a
            // replacement the edit would have to wait behind, so the edit is not published (section 9.25).
            var held = true
            try {
                val marked = clocks.marking {
                    // While a replacement waits for its snapshot to be on disk, nothing it (or an edit behind it) changes is marked: every
                    // mark, of every kind, goes into the journal with the categories' plan and is stored when the file has it. A restart that
                    // drops the journal then leaves no mark behind (section 9.23).
                    val waiting = journalEntries()
                    val hold = whole || waiting.isNotEmpty()
                    held = hold
                    val (repositoryMarks, entries) = SyncDiff.diff(previous, next, env, categories = !hold).partition { it.kind == SyncKinds.REPOSITORY }
                    if (whole) store.setMeta(SyncV3Service.META_REMAP_REV, "${next.revision}:$session")
                    var repositories = false
                    if (hold) {
                        val kept = next.extensionRepositories.mapTo(HashSet()) { it.baseUrl }
                        val deletedHere = previous.extensionRepositories.map { it.baseUrl }.filter { it !in kept }
                        val byUrl = next.extensionRepositories.associateBy { it.baseUrl }
                        val about = repositoryMarks.map { it.ref.substring(2) }.distinct().mapNotNull(byUrl::get)
                        val extra = RemapEntry(
                            next.revision, session, emptyList(), emptyList(), entries.map { it.copy(clock = "") },
                            repositoryMarks.map { m -> m.copy(clock = "") }, about, deletedHere,
                        )
                        journal(previous, next, whole, waiting, extra)
                    } else {
                        store.mark(entries)
                        repositories = applyRepositoryMarks(repositoryMarks, next.extensionRepositories, seeding = false) or
                            markRepositoriesDeletedHere(previous, next)
                    }
                    val wrote = (entries.isNotEmpty() && !hold) || repositories
                    if (wrote) {
                        clocks.persistClock()
                        // Until this edit is published a reader of the library is behind these marks and these intents (section 9.30).
                        store.noteEditInFlight(next.revision)
                    }
                    wrote
                }
                if (marked) {
                    afterMarksStored()
                    signalNeeded = true
                }
                if (next.chapters.size > previous.chapters.size) signalNeeded = true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                // What cannot be recorded in the journal is not published, a whole replacement or an edit behind one: a removal that is not
                // written down cannot be found again by a rescan (section 9.24). With no journal the edit stands and the library is rescanned, as before.
                if (held) throw error
                // Never fail the user's edit because sync bookkeeping broke; the next full
                // sign-in style resweep covers it.
                // Written before the edit is published, with the note that it is in flight: a scan does not read the library until it is
                // published, and a write that fails here fails the edit too (section 9.32). Nothing else is worked out here (section 9.34).
                clocks.marking {
                    store.requestRescan(next.revision)
                    store.setMeta(META_ERROR, "dirty tracking failed: ${error.message}")
                }
                signalNeeded = true
            }
        }

        /**
         * What the categories of [next] mean for the sync tables once [next] is on disk, as one entry of the journal; nothing is applied
         * or marked now. A whole replacement ([CategoryRemap]): a removed category is removed from the account (a tombstone that carries
         * its own key), a moved one keeps its uuid and the edits not promoted yet, a new one is new, and every title linked to a category
         * whose id changed meaning gets its categories sent again. Any other edit while an entry waits: the diff of the categories alone.
         * The bindings it reads are those the entries before it will leave, so several entries agree with each other.
         */
        private fun journal(
            previous: AppSnapshot,
            next: AppSnapshot,
            whole: Boolean,
            waiting: List<RemapEntry>,
            extra: RemapEntry,
        ) {
            val effective = RemapJournal.bindingsAfter(store.allCategoryBindings(), waiting.filter { it.session == session || it.revision <= repository.openedRevision })
            val categories = if (whole) wholeEntry(previous, next, effective) else editEntry(previous, next, effective)
            val entry = (categories ?: RemapEntry(next.revision, session, emptyList(), emptyList(), emptyList()))
                .let { it.copy(fresh = it.fresh + extra.fresh, repoMarks = extra.repoMarks, repos = extra.repos, deletedRepos = extra.deletedRepos, whole = whole) }
            if (!entry.isEmpty) {
                store.setMeta(SyncV3Service.META_PENDING_REMAP, RemapJournal.encode(RemapJournal.append(waiting, entry)))
            }
        }

        private fun wholeEntry(previous: AppSnapshot, next: AppSnapshot, effective: Map<Long, String>): RemapEntry? {
            if (previous.categories == next.categories && previous.mangaCategories == next.mangaCategories) return null
            val journal = store.prunePendings().filter { it.kind == SyncKinds.CATEGORY }.mapTo(HashSet()) { it.key }
            val plan = CategoryRemap.plan(previous.categories, next.categories, effective::get, journal)
            val entries = ArrayList<DirtyEntry>()
            for (category in plan.removed) {
                val uuid = effective[category.id]
                if (uuid != null && uuid !in journal) {
                    entries += DirtyEntry(SyncKinds.CATEGORY, removedRef(categoryRef(category.id), uuid), DirtyEntry.DELETED_FIELD, "", "true", uuid)
                }
            }
            plan.moves.forEach { (before, after) -> entries += changedFields(before, after) }
            for (category in plan.added) {
                val ref = categoryRef(category.id)
                entries += DirtyEntry(SyncKinds.CATEGORY, ref, DirtyEntry.DELETED_FIELD, "", "false")
                listOf("name", "order", "flags").forEach { entries += DirtyEntry(SyncKinds.CATEGORY, ref, it, "") }
            }
            plan.same.forEach { (before, after) -> entries += changedFields(before, after) }
            entries += defaultCategoryMarks(previous, next)
            entries += linkedTitleMarks(plan.affectedIds, previous, next)
            val moves = plan.moves.map { (b, a) -> RemapMove(b.id, a.id, effective[b.id]) }
            return if (entries.isEmpty() && plan.affectedIds.isEmpty()) null else RemapEntry(next.revision, session, plan.affectedIds.toList(), moves, entries)
        }

        private fun editEntry(previous: AppSnapshot, next: AppSnapshot, effective: Map<Long, String>): RemapEntry? {
            if (previous.categories === next.categories) return null
            val removed = ArrayList<Long>()
            val templateEnv = object : SyncDiffEnv {
                override fun nextClock(): String = ""
                override fun tombstoneWork(manga: Manga): Pair<String, String?>? = null
                override fun categoryUuid(localId: Long): String? = effective[localId]
                override fun forgetCategory(localId: Long) { removed += localId }
            }
            val entries = SyncDiff.diff(previous, previous.copy(categories = next.categories), templateEnv)
            return if (entries.isEmpty() && removed.isEmpty()) null else RemapEntry(next.revision, session, removed, emptyList(), entries)
        }

        /** The default category is the same entity in every snapshot (id 0); a change of what is kept of it is marked like any other. */
        private fun defaultCategoryMarks(previous: AppSnapshot, next: AppSnapshot): List<DirtyEntry> {
            val before = previous.categories.firstOrNull { it.id == Category.Default.id }
            val after = next.categories.firstOrNull { it.id == Category.Default.id }
            return if (before != null && after != null && before.flags != after.flags) {
                listOf(DirtyEntry(SyncKinds.CATEGORY, categoryRef(Category.Default.id), "flags", ""))
            } else {
                emptyList()
            }
        }

        /** The fields of [after] that differ from [before] (the name only when it is written differently), as marks. */
        private fun changedFields(before: Category, after: Category): List<DirtyEntry> = buildList {
            val ref = categoryRef(after.id)
            if (before.name != after.name) add(DirtyEntry(SyncKinds.CATEGORY, ref, "name", ""))
            if (before.sort != after.sort) add(DirtyEntry(SyncKinds.CATEGORY, ref, "order", ""))
            if (before.flags != after.flags) add(DirtyEntry(SyncKinds.CATEGORY, ref, "flags", ""))
        }

        /** Every favourite linked, before or after, to one of [affected] categories sends its categories again. */
        private fun linkedTitleMarks(affected: Set<Long>, previous: AppSnapshot, next: AppSnapshot): List<DirtyEntry> {
            if (affected.isEmpty()) return emptyList()
            val titles = (previous.mangaCategories + next.mangaCategories).filter { it.categoryId in affected }.mapTo(HashSet()) { it.mangaId }
            return next.mangas.filter { it.favorite && it.id in titles }.map { DirtyEntry(SyncKinds.LIBRARY, mangaRef(it.id), "categoryIds", "") }
        }
    }
}

/** The value a package record carries for [field]; null for a field it does not have. */
internal fun packageValue(pkg: AccountPackage, field: String): JsonElement? = when (field) {
    "repositoryUrl" -> JsonPrimitive(pkg.repositoryUrl)
    "name" -> JsonPrimitive(pkg.name.trim().truncated(SyncIdentityResolver.MAX_TITLE_CHARS))
    "version" -> JsonPrimitive(pkg.version)
    "versionCode" -> pkg.versionCode?.let(::JsonPrimitive)
    "signingKeyFingerprint" -> JsonPrimitive(pkg.signingKeyFingerprint)
    else -> null
}
