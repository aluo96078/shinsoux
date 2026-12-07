package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.concurrent.runCatchingCancellable
import dev.shinsou.kmp.data.AppSnapshot
import dev.shinsou.kmp.domain.model.SourceKey
import dev.shinsou.kmp.logging.Log
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.APPLY_ATTEMPTS
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.APPLY_CHUNK
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.APPLY_ORDER
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.META_CURSOR
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.META_REPO_MIRROR_COMPLETE
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.META_RESYNC
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.MAX_DOWNLOAD_ATTEMPTS
import kotlin.concurrent.Volatile

/** Moments of a resync and of a projection at which a test may act; every one does nothing in production. */
internal class SyncPullSeams(
    /** After a resync's download is applied and before it starts removing what the account no longer holds. */
    val beforeRemovalsAreChecked: () -> Unit = {},
    /** When a batch of removals has replaced the library snapshot and its records are not dropped yet. */
    val afterEntitiesRemoved: () -> Unit = {},
    /** After a projection batch is published, its bindings with it. */
    val afterProjectionPublished: suspend () -> Unit = {},
    /** After a projection batch was worked out and before it is published. */
    val beforeProjectionPublish: suspend () -> Unit = {},
)

/** How [SyncPuller] reaches beyond the sync tables. */
internal class SyncPullHooks(
    val resolveCreatableSource: suspend (packageId: String, sourceId: String) -> SourceKey?,
    /** Asks for another automatic cycle. */
    val signalDirty: () -> Unit,
    /** The records the marks of local edits are for, as seen from a snapshot; nothing is promoted or taken ([SyncPromoter.pendingKeys]). */
    val pendingEdits: (AppSnapshot) -> Set<Pair<String, String>>,
    /** Moments of a resync and a projection a test can act at; nothing in production. */
    val seams: SyncPullSeams = SyncPullSeams(),
)

/**
 * The pull and apply side: merges server records into the sync tables, prunes on a resync and
 * projects what is unapplied onto the library. Owns the "nothing changed since" apply marker.
 */
internal class SyncPuller(
    private val context: SyncV3Context,
    private val tokens: SyncSessionTokens,
    private val clocks: SyncClockKeeper,
    hooks: SyncPullHooks,
) {
    private val repository = context.repository
    private val store = context.store
    private val identity = context.identity
    private val api = context.api
    private val nowMillis = context.nowMillis
    private val resolveCreatableSource = hooks.resolveCreatableSource
    private val signalDirty = hooks.signalDirty
    private val pendingEdits = hooks.pendingEdits
    private val beforeRemovalsAreChecked = hooks.seams.beforeRemovalsAreChecked
    private val afterEntitiesRemoved = hooks.seams.afterEntitiesRemoved
    private val afterProjectionPublished = hooks.seams.afterProjectionPublished
    private val beforeProjectionPublish = hooks.seams.beforeProjectionPublish

    /** Set while a resync runs that found its marker already set: an earlier one stopped, so every record it downloads is projected again. */
    @Volatile private var projectAll = false

    @Volatile private var lastApplyRevision = -1L

    /** Pulls what the account changed since the cursor. A download of the whole account is [resync], never this. */
    suspend fun pullAll() {
        var since = context.cursor
        val url = context.baseUrl
        while (true) {
            val page = tokens.authed { api.changes(url, it, since, SyncApi.PAGE_SIZE) }
            ingest(page.records, page.nextSince)
            // A server that says there is more without moving the cursor would loop forever.
            if (page.hasMore && page.nextSince <= since) {
                throw SyncApiException(502, "bad_response", "The sync server did not advance past $since")
            }
            since = page.nextSince
            if (!page.hasMore) break
        }
    }

    /**
     * Pulls the whole account again, from the start (a 410, a first download, a clock correction, a repair):
     * what it does not list is gone from the account. The marker [META_RESYNC] is set first and cleared
     * last, after the pruning and the apply, so a download that stopped half way (the cursor has moved on
     * already) is done again from the start. Every page says it belongs to such a download (`full=1`), and
     * the floor of the first page is the one the others are held to ([downloadAll]).
     */
    suspend fun resync() {
        // The marker still set means an earlier resync stopped: it may have deleted entities here and not dropped their
        // records, and the account may hold such a record again with the same content, which would not be projected
        // (nothing differs from the record). Everything the download brings is projected again, then.
        projectAll = store.meta(META_RESYNC) == "1"
        store.setMeta(META_RESYNC, "1")
        try {
            downloadAndPrune()
        } finally {
            projectAll = false
        }
        // What the resync applied (a reading position put back, titles it created) is marked applied in the sync tables; the marker
        // is the only thing that makes a stopped resync start over, so it goes only once the snapshot is on disk.
        repository.flushPersistence()
        store.setMeta(META_RESYNC, null)
    }

    private suspend fun downloadAndPrune() {
        var attempts = 0
        while (true) {
            val listing = downloadAll()
            if (listing != null) {
                // New titles first (their sources are resolved here), then the removals, which wait for nothing.
                applyUnapplied()
                beforeRemovalsAreChecked()
                pruneUnseen(listing.seen)
                completeRepositoryMirror(listing.repositories)
                break
            }
            // A purge between two pages: what the first pages listed may be gone since, so they are listed again.
            if (++attempts >= MAX_DOWNLOAD_ATTEMPTS) {
                throw SyncApiException(503, "unstable_account", "The account changed under $MAX_DOWNLOAD_ATTEMPTS downloads in a row")
            }
        }
        applyUnapplied()
    }

    /** What a whole download listed: every record by [seenKey], and the repository URLs. */
    private class Listing(val seen: Set<String>, val repositories: Set<String>)

    /** The pages of one download from the start; null when the floor of a later page is above the first one's. */
    private suspend fun downloadAll(): Listing? {
        var since = 0L
        var firstFloor: Long? = null
        val seen = HashSet<String>()
        val repositories = HashSet<String>()
        val url = context.baseUrl
        while (true) {
            val page = tokens.authed { api.changes(url, it, since, SyncApi.PAGE_SIZE, fullDownload = true) }
            val floor = page.floor
            if (floor != null && firstFloor != null && floor > firstFloor) return null
            if (floor != null && firstFloor == null) firstFloor = floor
            ingest(page.records, page.nextSince)
            for (record in page.records) {
                seen.add(seenKey(record.kind, record.key))
                if (record.kind == SyncKinds.REPOSITORY) repositories.add(record.key)
            }
            // A server that says there is more without moving the cursor would loop forever.
            if (page.hasMore && page.nextSince <= since) {
                throw SyncApiException(502, "bad_response", "The sync server did not advance past $since")
            }
            since = page.nextSince
            if (!page.hasMore) return Listing(seen, repositories)
        }
    }

    /**
     * The whole account was listed: the repository records of the mirror it did not list are gone from
     * it. A record the account no longer holds (removed by another device, its tombstone purged before
     * this one ever saw it) counts as removed: the intent's floor rises to the newest clock the mirror
     * showed, so only a re-add made after that goes up again.
     */
    private fun completeRepositoryMirror(seen: Set<String>) {
        store.transaction {
            for (key in store.recordKeys(SyncKinds.REPOSITORY).filterNot { it in seen }) {
                val gone = store.loadRecord(SyncKinds.REPOSITORY, key)
                store.deleteRecord(SyncKinds.REPOSITORY, key)
                // An intent left with nothing is dropped by the save.
                store.repoIntent(key)?.let { store.saveRepoIntent(gone?.let { g -> RepositoryIntents.lostFromAccount(it, g.state) } ?: it) }
            }
            store.setMeta(META_REPO_MIRROR_COMPLETE, "1")
        }
    }

    private fun seenKey(kind: String, key: String) = "$kind\u0000$key"

    /** Merges server states into the sync tables; projection onto the library happens later. */
    fun ingest(records: List<WireRecord>, cursorAfter: Long?) {
        val remoteClocks = ArrayList<String>()
        val undescribed = HashSet<String>()
        store.transaction {
            for (wr in records) {
                val previous = store.loadRecord(wr.kind, wr.key)
                val remote = runCatching { wr.toRecordState() }
                    .onFailure { Log.warn("Sync", it) { "A remote sync record could not be read; skipping it" } }
                    .getOrNull() ?: continue
                val merged = LwwMerge.applyRemote(previous?.state, remote)
                remoteClocks += remote.fields.values.map { it.clock }
                remote.deleted?.let { remoteClocks += it.clock }
                remote.cleared?.let { remoteClocks += it }
                val needsProjection = previous == null || previous.unapplied || projectAll || projectionDiffers(previous.state, merged)
                // Another device synced this title without knowing its source or repository, and this one knows.
                wr.work?.let { work ->
                    val known = identity.withSource(work)
                    if ((work.sourceName == null && known.sourceName != null) ||
                        (work.repositoryUrl == null && known.repositoryUrl != null)
                    ) {
                        undescribed += work.hash
                    }
                }
                store.saveRecord(
                    StoredRecord(
                        kind = wr.kind,
                        key = wr.key,
                        workHash = wr.work?.hash ?: previous?.workHash,
                        unitRemoteId = wr.unitRemoteId ?: previous?.unitRemoteId,
                        workJson = wr.work?.let { SyncWireJson.encodeToString(WireWork.serializer(), it) } ?: previous?.workJson,
                        state = merged,
                        seq = wr.seq,
                        unapplied = needsProjection,
                        pendingReason = if (needsProjection && previous?.unapplied != true) null else previous?.pendingReason,
                        rejectReason = if (merged.hasDirty()) previous?.rejectReason else null,
                        rejectedAt = if (merged.hasDirty()) previous?.rejectedAt else null,
                    ),
                )
                if (wr.kind == SyncKinds.REPOSITORY) {
                    RepositoryIntents.noteAccountRecord(store, wr.key, remote)
                    extendForgetScope(wr.key, merged)
                }
            }
            store.addOwedDescriptors(undescribed, nowMillis())
            cursorAfter?.let { store.setMeta(META_CURSOR, it.toString()) }
            // With the cursor: a cursor that moved past records whose clocks are not in the
            // floor would let a later clock correction go below what the server holds.
            store.noteAcknowledgedClocks(remoteClocks)
        }
        clocks.observeRemote(remoteClocks)
    }

    /**
     * A repository the user removed from the account is removed under every spelling of it, also one the mirror only learns of
     * now (the account held it as "…/index.json" and this device had not downloaded that yet): a live record whose identity is in
     * a forget scope, and that is not newer than the user's wish, gets the removal wished for it too.
     */
    private fun extendForgetScope(key: String, state: LwwMerge.LocalState) {
        val scopes = if (state.isLive) store.forgetScopes() else emptyMap()
        val scope = context.repositoryIdentityOf(key)?.let(scopes::get)
        val registered = state.deleted?.clock
        val newerAdd = registered != null && scope != null && LwwMerge.compare(registered, scope) >= 0
        val intent = store.repoIntent(key)
        val wanted = intent == null || intent.want == RepoWant.None || (scope != null && LwwMerge.compare(intent.wantClock, scope) < 0)
        if (scope != null && !newerAdd && wanted) store.saveRepoIntent(RepositoryIntents.forgotten(intent, key, scope))
    }

    private fun projectionDiffers(a: LwwMerge.LocalState, b: LwwMerge.LocalState): Boolean {
        if (a.isLive != b.isLive) return true
        if (a.fields.size != b.fields.size) return true
        for ((name, field) in b.fields) if (a.fields[name]?.value != field.value) return true
        return false
    }

    /**
     * The whole account was listed ([seen]): a record of an enabled kind that it did not list was deleted by
     * another device and is removed here, unless it holds an edit not sent yet (a dirty field, or a mark in
     * `sync3_dirty` for it, [SyncPromoter.pendingKeys]): such a record is kept and pushed again, whole ([unheld]).
     *
     * Nothing is written for the records that go: no tombstone, no change to `sync3_record`, until the local
     * entity is gone. For each batch, in a stretch that waits for nothing (the snapshot is taken, the batch is
     * confirmed against the marks and the records as they stand, the removal is computed, the snapshot is
     * replaced if its revision is still the one taken): the local entities are deleted first; only then are the
     * records dropped. An edit after the confirmation changes the snapshot revision, so the replacement is
     * refused and the attempt is made again, confirming again. A stop between the replacement and the drop
     * leaves "gone here, still in the mirror", which the next resync (its marker is still set) finds again:
     * a record the account does not list whose entity is already gone is just dropped, and a tombstone is
     * never made, so none can go up.
     */
    private suspend fun pruneUnseen(seen: Set<String>) {
        val enabled = context.enabledKinds()
        // A kind that is off keeps its stored records as they are (they are not applied here).
        // The repository records are only a mirror of the account (completeRepositoryMirror prunes it), never applied.
        for (kind in APPLY_ORDER.filter { it in enabled && it != SyncKinds.REPOSITORY }) {
            val keys = store.recordKeys(kind).filterNot { seenKey(kind, it) in seen }
            for (chunk in keys.chunked(APPLY_CHUNK)) removeChunk(kind, chunk)
        }
    }

    private suspend fun removeChunk(kind: String, keys: List<String>) {
        repeat(APPLY_ATTEMPTS) {
            val snapshot = repository.currentSnapshot
            // One commit boundary for the decision and its journal: a replacement whose journal is written meanwhile (or a snapshot that moved
            // on) rolls all of it back, doomed or not, so nothing is decided from a snapshot the replacement is about to change.
            val doomed = try {
                store.transaction {
                    requireNoRemapWaiting()
                    if (repository.currentSnapshot.revision != snapshot.revision) throw StaleSnapshot()
                    val decided = confirmedRemovals(kind, keys, snapshot)
                    // Before anything is replaced: what this attempt is about to remove (and nothing else of the chunk). A stop from here
                    // on is cleaned up by [settlePruneJournal] before any edit is promoted.
                    keys.forEach { store.deletePrunePending(kind, it) }
                    decided.forEach { store.putPrunePending(kind, it.key, if (kind == SyncKinds.CATEGORY) store.categoryLocalId(it.key) else null) }
                    decided
                }
            } catch (_: StaleSnapshot) {
                return@repeat // a local edit won the race: decide again against the newer snapshot
            }
            if (doomed.isEmpty()) return
            identity.resetCache()
            val index = HashMap(SyncApplier.buildWorkIndex(snapshot, identity))
            val context = SyncApplyContext(
                identity = identity,
                categoryBindings = store.allCategoryBindings().entries.associate { it.value to it.key },
                creatable = emptyMap(),
                dirtyFields = { k, ref -> store.dirtyFor(k, ref).mapTo(HashSet()) { it.field } },
                nowMillis = nowMillis(),
                repositoryClock = { _, _ -> null },
            )
            val result = SyncApplier(snapshot, context, index).apply(doomed.map(::asRemoval))
            if (result.changed && repository.replaceSnapshotFromSyncIfRevision(snapshot.revision, result.snapshot) { requireNoRemapWaiting() } == null) {
                return@repeat // a local edit won the race: confirm again against the newer snapshot
            }
            // The replacement is only published in memory; the records are the only trace of what is to be removed, so they
            // stay until the snapshot without the entities is on disk. A write that fails or is cancelled leaves them (and the
            // marker): the cycle fails and the next one removes again. Waited for outside the transaction and any lock of ours.
            repository.flushPersistence()
            afterEntitiesRemoved()
            // The entities are gone (or were) for good; now the records. A history is owned by the title alongside the
            // reading position (PROGRESS) of the same work: dropping its rows took the position, so it is applied again.
            store.transaction {
                doomed.forEach {
                    store.deleteRecord(it.kind, it.key)
                    store.deletePrunePending(it.kind, it.key)
                }
                if (kind == SyncKinds.HISTORY) doomed.forEach { h -> reapplyProgressOf(h.key) }
                result.removedBindings.forEach { uuid -> store.categoryLocalId(uuid)?.let(store::unbindCategory) }
            }
            return
        }
        // Every attempt lost to a local edit: nothing was removed, the marker stays, the next cycle starts over.
        throw SyncApiException(503, "busy", "Local edits kept changing the library during the removals of a resync")
    }

    /** The records of [keys] that still stand to be removed: no dirty field, no mark; the others are made ready to go up again whole. */
    private fun confirmedRemovals(kind: String, keys: List<String>, snapshot: AppSnapshot): List<StoredRecord> = store.transaction {
        val pending = pendingEdits(snapshot)
        keys.mapNotNull { key ->
            val record = store.loadRecord(kind, key) ?: return@mapNotNull null
            if (record.state.hasDirty() || (kind to key) in pending) {
                if (record.seq != 0L) store.saveRecord(unheld(record))
                null
            } else {
                record
            }
        }
    }

    /**
     * The start of a cycle, before any local edit is promoted: what an earlier resync wrote in the journal and did not
     * finish. Category ids are never given out twice (`AppSnapshot.categoryIdHighWater`), so an id that has no category any
     * more can only be the one that was removed: with the snapshot flushed (what is in memory is what is on disk), its record
     * and binding go. A category still there under the id is the old one (the stop was before the removal, or an edit came
     * since): only the row goes, the resync (its marker is set) redoes the removal or `unheld` keeps the record, and an edit is
     * pushed under the uuid it always had. Everything else is found again by content, so only its row goes. Nothing is written
     * back and no tombstone is made; it can be run again.
     */
    suspend fun settlePruneJournal() {
        val rows = store.prunePendings()
        if (rows.isEmpty()) return
        repository.flushPersistence()
        val categories = repository.currentSnapshot.categories.mapTo(HashSet()) { it.id }
        store.transaction {
            for (row in rows) {
                val localId = row.localId
                if (row.kind == SyncKinds.CATEGORY && localId != null && localId !in categories) {
                    store.deleteRecord(row.kind, row.key)
                    if (store.categoryLocalId(row.key) == localId) store.unbindCategory(localId)
                }
                store.deletePrunePending(row.kind, row.key)
            }
        }
    }

    /** The reading position of [workKey] is projected again (the history rows that held it were removed). */
    private fun reapplyProgressOf(workKey: String) {
        store.loadRecord(SyncKinds.PROGRESS, workKey)?.let { store.saveRecord(it.copy(unapplied = true, pendingReason = null)) }
    }

    /** [record] as the removal it stands for, only in memory: what the projection is given to delete the local entity. */
    private fun asRemoval(record: StoredRecord): StoredRecord = record.copy(
        state = LwwMerge.LocalState(emptyMap(), LwwMerge.LocalDeleted(true, REMOVAL_CLOCK, dirty = false), REMOVAL_CLOCK),
        unapplied = true,
        pendingReason = null,
    )

    // ---- apply ------------------------------------------------------------------------------

    /** Projects merged-but-unapplied records onto the library, parking those that cannot apply yet. */
    suspend fun applyUnapplied(force: Boolean = true) {
        val off = context.disabledKinds()
        val unapplied = store.unappliedCount(off)
        if (unapplied == 0) return
        // Everything left is waiting for a title, chapter or source and nothing changed locally
        // since the last attempt: re-evaluating (an O(library) index build) cannot succeed.
        if (!force && unapplied == store.pendingRemoteCount(off) && repository.currentSnapshot.revision == lastApplyRevision) return
        val startSnapshot = repository.currentSnapshot
        identity.resetCache()
        val baseIndex = SyncApplier.buildWorkIndex(startSnapshot, identity)
        var starved = false
        // Records of a kind switched off stay unapplied; switching it on applies them.
        for (kind in APPLY_ORDER.filter { it !in off }) {
            var after = ""
            while (true) {
                val chunk = store.unappliedRecords(kind, after, APPLY_CHUNK)
                if (chunk.isEmpty()) break
                after = chunk.last().key
                if (!applyChunk(chunk, baseIndex)) starved = true
            }
        }
        if (starved) {
            // Local edits kept winning the snapshot race. The records stay marked unapplied; ask
            // for another automatic cycle instead of waiting for an unrelated trigger, and make
            // sure that cycle does not take the "nothing changed" shortcut above.
            lastApplyRevision = -1L
            signalDirty()
        } else {
            lastApplyRevision = repository.currentSnapshot.revision
        }
    }

    /** False when every attempt lost the race against a local edit; the chunk stays unapplied. */
    private suspend fun applyChunk(chunk: List<StoredRecord>, baseIndex: MutableMap<String, Long>): Boolean {
        val creatable = if (chunk.first().kind == SyncKinds.LIBRARY) creatableFor(chunk, baseIndex) else emptyMap()
        repeat(APPLY_ATTEMPTS) {
            requireNoRemapWaiting()
            val snapshot = repository.currentSnapshot
            val batch = chunk
            identity.resetCache()
            val index = HashMap(baseIndex)
            val context = SyncApplyContext(
                identity = identity,
                categoryBindings = store.allCategoryBindings().entries.associate { it.value to it.key },
                creatable = creatable,
                dirtyFields = { kind, ref -> store.dirtyFor(kind, ref).mapTo(HashSet()) { it.field } },
                nowMillis = nowMillis(),
                repositoryClock = { url, field -> store.repoIntent(url)?.let { RepositoryIntents.clockOf(it, field) } },
            ).also { ctx -> ctx.noAdoptCategories = store.noAdoptCategories() }
            val result = SyncApplier(snapshot, context, index).apply(batch)
            // What the batch says about the sources and the bindings is written with the snapshot, in the repository's critical
            // section: a whole replacement that comes in between sees the bindings of the categories this batch created, or the
            // batch is refused and made again (a binding written after the snapshot could be taken for another category's).
            val record = { store.transaction { requireNoRemapWaiting(); recordApplied(batch, result, index) } }
            beforeProjectionPublish()
            // A batch that only binds (a category adopted by name, the snapshot as it was) goes through the same revision check:
            // a binding written for an id that a whole replacement has given to another category since would be that category's.
            val bindsOnly = result.newBindings.isNotEmpty() || result.removedBindings.any { uuid -> uuid in context.categoryBindings }
            if (result.changed || bindsOnly) {
                if (repository.replaceSnapshotFromSyncIfRevision(snapshot.revision, result.snapshot) { record() } == null) {
                    return@repeat // a local edit won the race: recompute against the newer snapshot
                }
            } else {
                record()
            }
            afterProjectionPublished()
            baseIndex.putAll(index)
            return true
        }
        return false
    }

    /**
     * Every write of the snapshot a cycle makes asks this first, in the repository's critical section where it can: while a whole
     * replacement waits for its snapshot to be on disk, a projection or a removal made from what is in memory could undo it or delete
     * what it brought (section 9.22). The unapplied records and the resync marker are left as they are.
     */
    private class StaleSnapshot : RuntimeException()

    /**
     * Nothing is projected while a replacement waits for its snapshot, or while the library is to be scanned again (an entry of the journal
     * was dropped, or a mark could not be written): the cycle ends deferred, and the next one scans first, gives the categories without a
     * binding their own uuid and only then pulls (section 9.27).
     */
    private fun requireNoRemapWaiting() {
        if (store.meta(SyncV3Service.META_PENDING_REMAP) != null || store.meta(SyncV3Service.META_INITIAL_DONE) != "1") throw RemapPendingException()
    }

    private fun recordApplied(batch: List<StoredRecord>, result: SyncApplyResult, index: Map<String, Long>) {
        for (record in batch) {
            val outcome = result.outcomes[record.kind to record.key]
            store.setApplied(record.kind, record.key, (outcome as? ApplyOutcome.Pending)?.reason)
            if (record.kind == SyncKinds.LIBRARY && outcome == ApplyOutcome.Applied) {
                index[record.key]?.let { store.rememberWork(it, record.key, record.key.takeIf { k -> !k.startsWith("local:") }) }
            }
        }
        result.newBindings.forEach { (uuid, localId) -> store.bindCategory(localId, uuid) }
        result.removedBindings.forEach { uuid -> store.categoryLocalId(uuid)?.let(store::unbindCategory) }
    }

    private suspend fun creatableFor(chunk: List<StoredRecord>, index: Map<String, Long>): Map<String, SourceKey> {
        val out = HashMap<String, SourceKey>()
        val perSource = HashMap<Pair<String, String>, SourceKey?>()
        for (record in chunk) {
            if (!record.state.isLive || record.key in index || record.key.startsWith("local:")) continue
            // A work that does not decode stays pending; projection reports it as "work_unknown".
            val work = record.workJson?.let { runCatchingCancellable { SyncWireJson.decodeFromString(WireWork.serializer(), it) }.getOrNull() }
            val source = work?.let { perSource.getOrPut(it.packageId to it.sourceId) { creatableSourceOrNull(it) } }
            if (source != null) out[record.key] = source
        }
        return out
    }

    private suspend fun creatableSourceOrNull(work: WireWork): SourceKey? =
        runCatchingCancellable { resolveCreatableSource(work.packageId, work.sourceId) }
            .onFailure { Log.warn("Sync", it) { "Resolving an installed source for a synced work failed" } }
            .getOrNull()

    private companion object {
        /** The clock of a removal that is only worked out in memory; nothing reads it. */
        const val REMOVAL_CLOCK = "0:0:resync"

        /**
         * [record], which has edits to send, once the account no longer holds it: without its sequence, and,
         * when live, with every field and its live mark to send again at the clocks they have. Otherwise only
         * the edited fields would go up and the account would hold a record without the rest of them.
         */
        fun unheld(record: StoredRecord): StoredRecord {
            val state = record.state
            if (!state.isLive) return record.copy(seq = 0L)
            return record.copy(
                seq = 0L,
                state = state.copy(
                    fields = state.fields.mapValues { (_, field) -> field.copy(dirty = true) },
                    deleted = state.deleted?.copy(dirty = true),
                ),
            )
        }
    }
}
