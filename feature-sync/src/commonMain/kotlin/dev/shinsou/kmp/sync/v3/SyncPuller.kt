package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.concurrent.runCatchingCancellable
import dev.shinsou.kmp.data.AppSnapshot
import dev.shinsou.kmp.domain.model.SourceKey
import dev.shinsou.kmp.logging.Log
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.APPLY_ATTEMPTS
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.APPLY_CHUNK
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.APPLY_ORDER
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.META_CURSOR
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.META_FULL_PULL
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.META_DESCRIPTORS
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.META_USER_ID
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.META_SERVER_URL
import dev.shinsou.kmp.sync.v3.e2ee.E2eeGate
import dev.shinsou.kmp.sync.v3.e2ee.E2eeRuntime
import dev.shinsou.kmp.sync.v3.e2ee.openRecords
import kotlin.concurrent.Volatile
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

internal const val PHASE_SNAPSHOT = "snapshot"
internal const val PHASE_CATCHUP = "catchup"
internal const val PENDING_UNCONFIRMED = "unconfirmed"
private const val FULL_PULL_VERSION = 3
private const val MAX_RESTARTS = 3
private const val HTTP_BAD_REQUEST = 400

/** The `409` codes of the account's encryption state: the position of a full pull does not survive them. */
private val STATE_CODES = setOf("e2ee_state_mismatch", "e2ee_setup_required", "e2ee_client_required")

/** How [SyncPuller] reaches beyond the sync tables. */
internal class SyncPullHooks(
    val resolveCreatableSource: suspend (packageId: String, sourceId: String) -> SourceKey?,
    /** Turns edits observed locally but not yet promoted into records, so that a reconciliation sees them as unpushed. */
    val promote: () -> Unit,
    /** Asks for another automatic cycle. */
    val signalDirty: () -> Unit,
    /** Ends the transition this device committed once its reconciliation is done (in the transaction that completes it, ADR-0015 §11.14.3). */
    val finishOwn: (ReconcileDue) -> Unit = {},
)

/** Where a test makes the app "stop" in the middle of a prune ([SyncPuller.pruneFault]). */
internal sealed interface PrunePoint {
    /** The candidates were replaced by their temporary tombstones (phase one is committed). */
    data object AfterMark : PrunePoint

    /** [chunk] chunks were projected onto the library (counted from 1, over the whole projection). */
    data class AfterChunk(val chunk: Int) : PrunePoint

    /** The projection finished; the second phase has not run. */
    data object AfterProjection : PrunePoint
}

/** Where a test makes the app "stop" while a projection writes the library (ADR-0015 §11.14.4, [SyncPuller.applyFault]); `n` counts chunks from 1. */
internal sealed interface ApplyPoint {
    /** The intent of chunk n was written; the snapshot was not published. */
    data class AfterIntent(val n: Int) : ApplyPoint

    /** The snapshot of chunk n was published (the background writer may or may not have written it). */
    data class AfterPublish(val n: Int) : ApplyPoint

    /** The library was flushed up to chunk n; the SQLite part was not committed. */
    data class AfterFlush(val n: Int) : ApplyPoint

    /** The SQLite part up to chunk n was committed. */
    data class AfterCommit(val n: Int) : ApplyPoint
}

/**
 * The pull and apply side: merges server records into the sync tables, prunes on a resync and
 * projects what is unapplied onto the library. Owns the "nothing changed since" apply marker.
 */
@OptIn(ExperimentalUuidApi::class)
internal class SyncPuller(
    private val context: SyncV3Context,
    private val tokens: SyncSessionTokens,
    private val clocks: SyncClockKeeper,
    private val hooks: SyncPullHooks,
) : ReconcileOps {
    private val repository = context.repository
    private val store = context.store
    private val identity = context.identity
    private val api = context.api
    private val nowMillis = context.nowMillis
    private val resolveCreatableSource = hooks.resolveCreatableSource
    private val signalDirty = hooks.signalDirty
    private val promote = hooks.promote
    private val pruneLog = PruneLog(store, hooks.finishOwn)
    private val applyJournal = SyncApplyJournal(store, nowMillis)
    @Volatile private var lastApplyRevision = -1L

    /** Test hook: throws to play the app being stopped at an [ApplyPoint]. */
    @Volatile internal var applyFault: ((ApplyPoint) -> Unit)? = null

    /** Test hook: throws to play the app being stopped at a [PrunePoint]. */
    @Volatile internal var pruneFault: ((PrunePoint) -> Unit)? = null
    private var projectedChunks = 0

    /**
     * Pulls every change after the cursor, or (a full pull, [fromZero]) the whole account as one snapshot plus a catch-up (ADR-0015 §11.16.3):
     *  1. the **snapshot** pages from `since = 0`, each continuing with the server's per-page `pull=` cursor, up to the server's upper bound;
     *  2. the **catch-up** from the snapshot's checkpoint (`pullCheckpoint`; an old server has none: the last `nextSince`) with ordinary pages;
     *  3. only then, in one transaction, the watermark (`cursor`) is adopted and the position (meta `pull.full`) is cleared.
     * Every record of both phases is in [seen]; the caller judges absence only after this returns. The position survives a stop and is resumed ([resume],
     * and only for the same account epoch). A cursor the server no longer honours (`400`, or a same-epoch `410`) starts the pull over (three times at most);
     * another epoch's `410` and the `409`s leave the position cleared to the existing flows.
     */
    override suspend fun pullAll(fromZero: Boolean, seen: MutableSet<String>?, resume: Boolean): PullOutcome {
        recoverPrune()
        val url = context.baseUrl
        // One snapshot of the account's encryption for the whole pull: every page is read and opened under it.
        val gate = context.e2ee.openGate()
        val cursor = context.cursor
        // A pull from zero is never a plain incremental one (ADR-0015 §11.17.1): the last page of an old server names the newest row, not a position it
        // promises to serve, so that cursor is written only after the catch-up request from it was answered without a 410 (the full pull does exactly that).
        if (!fromZero && cursor > 0L) return incrementalPages(url, gate, cursor).let { PullOutcome.Complete }
        return fullWithRestarts(url, gate, seen, if (resume || !fromZero) FullPull.parse(store.meta(META_FULL_PULL))?.takeIf { it.epoch == gate.epoch } else null)
    }

    /** The full pull, started over (at most [MAX_RESTARTS] times) when the server stops honouring its cursor; false when the server cannot give a safe range. */
    private suspend fun fullWithRestarts(url: String, gate: E2eeGate, seen: MutableSet<String>?, resumeFrom: FullPull?): PullOutcome {
        var start = resumeFrom
        var restarts = 0
        while (true) {
            val outcome = runCatchingCancellable { fullPages(url, gate, seen, start ?: FullPull(PHASE_SNAPSHOT, 0L, null, gate.epoch)) }
            val failure = outcome.exceptionOrNull()
            when {
                failure == null -> return outcome.getOrThrow()
                // A server that gives no complete range (no checkpoint, a catch-up below its floor): nothing was adopted, and nothing may be judged absent.
                failure is PullUnsafe -> {
                    store.setMeta(META_FULL_PULL, null)
                    return PullOutcome.Refused
                }
                failure !is PullRestart -> throw failure
                ++restarts > MAX_RESTARTS -> throw SyncApiException(0, "full_pull_unstable", "The full pull kept being refused; trying again later")
                else -> {
                    start = null
                    seen?.clear()
                    store.setMeta(META_FULL_PULL, null)
                }
            }
        }
    }

    /** What a full pull persists (meta `pull.full`, JSON v2). The old `cursor|since` form does not parse and is dropped. [legacy]: the server gave no cursor or no checkpoint. */
    @kotlinx.serialization.Serializable
    @Suppress("LongParameterList") // The persisted position, field for field (JSON).
    internal class FullPull(
        val phase: String,
        val since: Long,
        val cursor: String?,
        val epoch: Long,
        val v: Int = FULL_PULL_VERSION,
        val legacy: Boolean = false,
        /** This scan has met a clock it could not read (§11.18.3): kept with the position, so a resumed pull knows. A v2 position has no such evidence and is dropped. */
        val unreadable: Boolean = false,
    ) {
        companion object {
            fun parse(text: String?): FullPull? = text?.let { runCatching { SyncWireJson.decodeFromString(serializer(), it) }.getOrNull() }
                ?.takeIf { it.v == FULL_PULL_VERSION && (it.phase == PHASE_SNAPSHOT || it.phase == PHASE_CATCHUP) }
        }
    }

    private class PullRestart : Exception("The full pull starts over")

    private class PullUnsafe : Exception("The server gave no range that is safe to judge absence in")

    private fun save(position: FullPull) {
        store.setMeta(META_FULL_PULL, SyncWireJson.encodeToString(FullPull.serializer(), position))
    }

    /** True when the whole pull was a snapshot with a checkpoint and its catch-up (a range safe to judge absence in). */
    private suspend fun fullPages(url: String, gate: E2eeGate, seen: MutableSet<String>?, start: FullPull): PullOutcome {
        var position = start
        // Trust in the clock floor comes back only when the pull has finished (see [finishPull]) and nothing of the scan was unreadable; whether it was is part of
        // the position (saved with it), so a resumed pull knows too, and nothing is cleared before the first page has been read.
        var unreadable = start.unreadable
        // A scan from nothing is a new scan: the keys it flags are told apart from those of an earlier one (they leave the set when it completes).
        if (position.phase == PHASE_SNAPSHOT && position.since == 0L) store.startScan()
        while (position.phase == PHASE_SNAPSHOT) {
            val page = fetchPage(url, gate, position.since, position.cursor.takeIf { position.since > 0 }, position.legacy)
            unreadable = ingest(page.records, page.nextSince, seen, gate, fullPull = true) || unreadable
            position = nextPosition(page, position, gate.epoch, unreadable)
            save(position)
        }
        var since = position.since
        while (true) {
            val page = fetchPage(url, gate, since, null, position.legacy)
            unreadable = ingest(page.records, page.nextSince, seen, gate, fullPull = true) || unreadable
            if (page.hasMore && page.nextSince <= since) throw SyncApiException(502, "bad_response", "The sync server did not advance past $since")
            since = page.nextSince
            if (!page.hasMore) {
                finishPull(since, trusted = !position.legacy && !unreadable)
                return if (position.legacy) PullOutcome.NoCheckpoint else PullOutcome.Complete
            }
            save(FullPull(PHASE_CATCHUP, since, null, gate.epoch, legacy = position.legacy, unreadable = unreadable))
        }
    }

    /** Where the snapshot goes after [page]: the next page (with the server's cursor; without one the server is old and the pages are plain), or the catch-up. */
    private fun nextPosition(page: WireChanges, position: FullPull, epoch: Long, unreadable: Boolean): FullPull = if (page.hasMore) {
        val cursor = page.pullCursor
        if (page.nextSince <= position.since) throw SyncApiException(502, "bad_response", "The sync server did not continue the snapshot")
        // Page 1 with `hasMore` and no cursor: the legacy protocol, paged normally from here on (nothing it reads proves absence).
        FullPull(PHASE_SNAPSHOT, page.nextSince, cursor, epoch, legacy = position.legacy || cursor == null, unreadable = unreadable)
    } else {
        // An old server has no checkpoint: the last page's `nextSince` is what there is, and it is not a bound to judge absence by.
        FullPull(PHASE_CATCHUP, page.pullCheckpoint ?: page.nextSince, null, epoch, legacy = position.legacy || page.pullCheckpoint == null, unreadable = unreadable)
    }

    /** An ordinary pull from a real cursor (> 0): the cursor moves page by page. A pull from zero is a full pull ([fullWithRestarts]), never this. */
    private suspend fun incrementalPages(url: String, gate: E2eeGate, from: Long) {
        var since = from
        while (true) {
            val page = tokens.authed { api.changes(url, it, since, gate.epochState) }
            ingest(page.records, page.nextSince, null, gate, fullPull = false)
            // A server that says there is more without moving the cursor would loop forever.
            if (page.hasMore && page.nextSince <= since) throw SyncApiException(502, "bad_response", "The sync server did not advance past $since")
            since = page.nextSince
            if (!page.hasMore) return
        }
    }

    /**
     * One page of a full pull. The error table of §11.16.3: `400` for the cursor and a same-epoch `410` start the pull over (on a [legacy] server, which cannot
     * promise a range, the same `410` ends the pull as unsafe instead); another epoch's `410` and the `409`s clear the position and go to the existing flows;
     * anything else keeps the position.
     */
    private suspend fun fetchPage(url: String, gate: E2eeGate, since: Long, pull: String?, legacy: Boolean): WireChanges = try {
        tokens.authed { api.changes(url, it, since, gate.epochState, pull) }
    } catch (error: SyncApiException) {
        when {
            error.status == HTTP_BAD_REQUEST && pull != null -> throw PullRestart()
            // An old server's 410 names no epoch: on the legacy protocol that is an incomplete range (rows and obligation are kept, the cycle goes on).
            error.isResyncRequired && legacy && error.epoch == null -> throw PullUnsafe()
            error.isResyncRequired && sameEpoch(error, gate) -> throw if (legacy) PullUnsafe() else PullRestart()
            error.isResyncRequired || error.code in STATE_CODES -> {
                store.setMeta(META_FULL_PULL, null)
                throw error
            }
            else -> throw error
        }
    }

    /** A 410 of the epoch the pull is reading, with no newer reset than this device knows: only the cursor (or the floor) moved. */
    private fun sameEpoch(error: SyncApiException, gate: E2eeGate): Boolean =
        error.epoch == gate.epoch && (error.lastResetEpoch ?: 0L) <= (context.e2ee.lastResetEpoch ?: 0L)

    /** The pull is over: the watermark is adopted, the position cleared and, when the range was complete and every clock of the scan was readable, the clock floor is trusted again (one transaction). */
    private fun finishPull(since: Long, trusted: Boolean) {
        store.transaction {
            store.setMeta(META_CURSOR, since.toString())
            store.setMeta(META_FULL_PULL, null)
            if (trusted) {
                store.clearAcknowledgedFloorUntrusted()
                store.dropUnverifiedBefore(store.scanId())
            }
        }
    }

    private fun seenKey(kind: String, key: String) = "$kind\u0000$key"

    /** A blinded account's record as the server names it: what a record whose `ident` cannot be opened still tells (ADR-0015 §11.14, item 2 of the tenth review). */
    private fun wireSeenKey(kind: String, wireKey: String) = "wire\u0001$kind\u0000$wireKey"

    /** True when the server still holds [kind]/[key] under its blinded name, computed from the standard key with this epoch's cipher. */
    private fun heldByServerBlinded(kind: String, key: String, seen: Set<String>): Boolean {
        val cipher = context.e2ee.cipher?.takeIf { it.blinded } ?: return false
        return wireSeenKey(kind, cipher.wireKey(kind, key)) in seen
    }

    /**
     * Merges server states into the sync tables; projection onto the library happens later.
     * Decrypts first when the account is encrypted; returns the records as stored here (plain, keyed
     * by their standard keys). Throws while E2EE state forbids reading (never stores ciphertext).
     * [seen] collects the `kind` and key of every record, as stored here (a blinded account's wire
     * keys are not the keys a resync compares with).
     */
    fun ingest(
        wireRecords: List<WireRecord>,
        cursorAfter: Long?,
        seen: MutableSet<String>? = null,
        gate: E2eeGate = context.e2ee.openGate(),
        fullPull: Boolean = false,
    ): Boolean {
        // One policy for a clock that cannot be read (§11.20): the raw record is judged before it is opened, and an unreadable one is not applied at all.
        val (readableRecords, unreadable) = wireRecords.partition { it.clocksReadable() }
        val inbound = openRecords(readableRecords, gate.cipher, store)
        val flagged = unreadable.mapNotNull { unverifiedKeyOf(it, gate, seen) }
        if (seen != null) noteSeen(seen, wireRecords, inbound, gate.cipher?.blinded == true, flagged)
        val remoteClocks = ArrayList<String>()
        // The clocks the server states in the clear, for every record it sent, also one that cannot be opened or named (§11.17.2): they bound the floor.
        wireRecords.forEach { collectStatedClocks(it, remoteClocks) }
        var undescribed = false
        store.transaction {
            if (unreadable.isNotEmpty()) store.markAcknowledgedFloorUntrusted()
            store.updateUnverified(flagged, inbound.records.map { it.kind to it.key })
            for (wr in inbound.records) {
                val previous = store.loadRecord(wr.kind, wr.key)
                val remote = runCatching { wr.toRecordState() }
                    .onFailure { Log.warn("Sync", it) { "A remote sync record could not be read; skipping it" } }
                    .getOrNull() ?: continue
                val merged = keepUnreadable(LwwMerge.applyRemote(previous?.state, remote), previous, inbound.corruptNames[wr.kind to wr.key])
                if (saveMerged(wr, previous, merged, inbound)) undescribed = true
            }
            store.addToMetaCounter(E2eeRuntime.META_CORRUPT_FIELDS, inbound.corruptFields)
            store.addToMetaCounter(E2eeRuntime.META_SKIPPED_RECORDS, inbound.skippedRecords)
            if (undescribed) store.setMeta(META_DESCRIPTORS, null)
            // A full pull's position is written by the pull itself (with the server's pull cursor); only an ordinary pull moves the cursor page by page.
            if (!fullPull) cursorAfter?.let { store.setMeta(META_CURSOR, it.toString()) }
            // With the cursor: a cursor that moved past records whose clocks are not in the
            // floor would let a later clock correction go below what the server holds.
            store.noteAcknowledgedClocks(remoteClocks)
        }
        clocks.observeRemote(remoteClocks)
        return unreadable.isNotEmpty()
    }

    /**
     * The key [wr] (a record with a clock that cannot be read) is stored under here, or null when it cannot be named (a blinded record this device holds no
     * mapping for: it is skipped like any record that cannot be identified, and a live one stops absence being judged).
     */
    private fun unverifiedKeyOf(wr: WireRecord, gate: E2eeGate, seen: MutableSet<String>?): Pair<String, String>? {
        val blinded = gate.cipher?.blinded == true
        if (!blinded) return wr.kind to wr.key
        val standard = store.standardKey(wr.kind, wr.key)
        if (standard == null && wr.deleted?.value != true) seen?.add(UNIDENTIFIED_LIVE)
        return standard?.let { wr.kind to it }
    }

    /** Everything the server sent, as the keys a reconciliation compares with ([unverified]: records it sent that were not applied; they were still seen). */
    private fun noteSeen(seen: MutableSet<String>, wireRecords: List<WireRecord>, inbound: dev.shinsou.kmp.sync.v3.e2ee.InboundRecords, blinded: Boolean, unverified: List<Pair<String, String>>) {
        // A tombstone named by derivation is applied but not "seen": the prune keeps its row, whatever else it concludes.
        inbound.records.forEach { if ((it.kind to it.key) !in inbound.derivedKeys) seen.add(seenKey(it.kind, it.key)) }
        unverified.forEach { seen.add(seenKey(it.first, it.second)) }
        if (!blinded) return
        // What the server holds under its blinded names, also for records that could not be opened or identified.
        wireRecords.forEach { seen.add(wireSeenKey(it.kind, it.key)) }
        if (inbound.skippedLive > 0) seen.add(UNIDENTIFIED_LIVE)
    }

    private fun knowsMoreThan(work: WireWork?): Boolean {
        if (work == null) return false
        val known = identity.withSource(work)
        return (work.sourceName == null && known.sourceName != null) || (work.repositoryUrl == null && known.repositoryUrl != null)
    }

    /** Stores one merged record (inside the ingest transaction). True when another device described this title with less than this one knows (the descriptors are sent again). */
    private fun saveMerged(wr: WireRecord, previous: StoredRecord?, merged: LwwMerge.LocalState, inbound: dev.shinsou.kmp.sync.v3.e2ee.InboundRecords): Boolean {
        val needsProjection = previous == null || previous.unapplied || projectionDiffers(previous.state, merged)
        // Another device synced this title without knowing its source or repository, and this one knows.
        val undescribed = knowsMoreThan(wr.work)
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
                pendingReason = previous?.pendingReason.takeUnless { needsProjection && previous?.unapplied != true },
                rejectReason = previous?.rejectReason.takeIf { merged.hasDirty() },
                rejectedAt = previous?.rejectedAt.takeIf { merged.hasDirty() },
            ),
        )
        inbound.remoteKeys[wr.kind to wr.key]?.let { store.rememberRemoteKey(wr.kind, wr.key, it) }
        // The server has this record (again): the copy kept only on this device is an ordinary record from here on (§11.13.4), and a record a
        // deferred reconciliation could not confirm is confirmed now (§11.16.4).
        store.releaseLocalOnly(wr.kind, wr.key)
        store.releaseUnconfirmed(wr.kind, wr.key)
        return undescribed
    }

    /** Adds the clocks [wr] states without decryption (field clocks, the removal register, the removal floor); false when one of them cannot be read. */
    private fun collectStatedClocks(wr: WireRecord, into: MutableList<String>): Boolean {
        var readable = true
        fun take(clock: String?) {
            if (clock == null) return
            if (runCatching { SyncClock.parse(clock) }.isSuccess) into += clock else readable = false
        }
        wr.clocks.values.forEach(::take)
        // A field without a clock cannot have one trusted.
        if (wr.fields.keys.any { it !in wr.clocks }) readable = false
        take(wr.deleted?.clock)
        take(wr.cleared)
        return readable
    }

    /** A field the server sent but this device could not open keeps the local value it had. */
    private fun keepUnreadable(
        merged: LwwMerge.LocalState,
        previous: StoredRecord?,
        unreadable: List<String>?,
    ): LwwMerge.LocalState {
        if (unreadable.isNullOrEmpty() || previous == null) return merged
        val kept = unreadable.mapNotNull { name -> previous.state.fields[name]?.takeIf { name !in merged.fields }?.let { name to it } }
        return if (kept.isEmpty()) merged else merged.copy(fields = merged.fields + kept)
    }

    private fun projectionDiffers(a: LwwMerge.LocalState, b: LwwMerge.LocalState): Boolean {
        if (a.isLive != b.isLive) return true
        if (a.fields.size != b.fields.size) return true
        for ((name, field) in b.fields) if (a.fields[name]?.value != field.value) return true
        return false
    }

    override fun markAllRecordsDirty() {
        store.markAllRecordsDirty()
    }

    /**
     * Every entry point of a cycle: first a projection that was interrupted is brought up to what its library reached on disk
     * ([recoverApply]), then a prune that was interrupted between its two phases is finished or rolled back (§11.14.10).
     */
    suspend fun recoverPrune() {
        recoverApply()
        pruneLog.recover()
    }

    /** Finishes a projection up to the chunk its library snapshot carries on disk (ADR-0015 §11.14.4). Throws when the library cannot be flushed. */
    suspend fun recoverApply() {
        applyJournal.recover(repository)
    }

    /** Signing out or another account signing in: finish what the library reached, drop the rest (the tables are about to be cleared). */
    suspend fun recoverApplyBeforeClear() {
        applyJournal.recoverBeforeClear(repository)
    }

    /**
     * Drops what the server no longer has, in two durable phases: the candidates are replaced by their temporary tombstones (their
     * originals kept in `sync3_prune`) in one transaction, the removal is projected onto the library **and flushed**, and only a removal
     * that was projected clears its sync row; the others get their original record back and are projected again. Interrupted in
     * between, the next cycle entry finishes it ([recoverPrune]). [protect] (the records kept only on this device, and what an unfinished
     * transition may have left out of the server) is never a candidate. [finish] (the reconciliation this prune completes) is completed in
     * the transaction of the second phase.
     */
    override suspend fun prune(seen: Set<String>, protect: Set<Pair<String, String>>, finish: ReconcileDue?): Boolean {
        recoverPrune()
        // Edits observed but not yet turned into records count as unpushed: they are promoted first and checked again per record.
        promote()
        // A key whose server version could not be verified is never a candidate (§11.20).
        val protectedKeys = protect + store.clockUnverifiedKeys()
        val enabled = context.enabledKinds()
        val newCategoryLinks = categoriesWithNewLocalLinks()
        val marks = ArrayList<Pair<StoredRecord, String>>()
        val drops = ArrayList<Pair<String, String>>()
        // Every kind is reconciled, switches or not: a kind that is off would keep records the server already forgot, and switching
        // it on later would push those stale records back. Records of a kind that is off are not
        // projected, so they are simply dropped here; the others go through a removal first so the library follows.
        for (candidate in pruneCandidates(seen, protectedKeys, newCategoryLinks)) {
            if (candidate.kind in enabled) marks += candidate to clocks.nextClock() else drops += candidate.kind to candidate.key
        }
        val run = PruneRun(
            runId = Uuid.random().toString(), serverUrl = context.baseUrl, userId = store.meta(META_USER_ID).orEmpty(),
            epoch = context.e2ee.serverEpoch, change = finish?.reason?.name.orEmpty(), startedAt = nowMillis(), reconcile = finish,
        )
        pruneLog.begin(run, marks, drops)
        pruneFault?.invoke(PrunePoint.AfterMark)
        projectedChunks = 0
        applyUnappliedInternal(force = true)
        pruneFault?.invoke(PrunePoint.AfterProjection)
        return pruneLog.finish(run.runId)
    }

    /**
     * What the server no longer has and this device may drop: records not [seen] and not [protect]ed, without an edit made since the last sync (those
     * are pushed again). A category a title was just put into on this device is not removed under that association: it goes out again with it.
     */
    private fun pruneCandidates(seen: Set<String>, protect: Set<Pair<String, String>>, newCategoryLinks: Set<String>): List<StoredRecord> =
        APPLY_ORDER.flatMap { kind ->
            store.recordKeys(kind)
                .filterNot { seenKey(kind, it) in seen || (kind to it) in protect || heldByServerBlinded(kind, it, seen) }
                .mapNotNull { key -> store.loadRecord(kind, key)?.takeUnless { it.state.hasDirty() } }
        }.filter { record ->
            val keepForNewLink = record.kind == SyncKinds.CATEGORY && record.key in newCategoryLinks
            if (keepForNewLink) store.markRecordDirty(record.kind, record.key)
            !keepForNewLink
        }

    /**
     * Categories (record keys) that a library record carries in a field edited here and not pushed yet: a title was moved into the category
     * after the server forgot it. Removing the category would remove that association with it (ADR-0015 §11.14, item 8).
     */
    private fun categoriesWithNewLocalLinks(snapshot: AppSnapshot = repository.currentSnapshot): Set<String> {
        val keys = HashSet<String>()
        store.dirtyCategoryIdsFields().forEach { value ->
            (runCatching { Json.parseToJsonElement(value) }.getOrNull() as? JsonArray)?.forEach { element ->
                (element as? JsonPrimitive)?.contentOrNull?.let(keys::add)
            }
        }
        // Edits that could not be promoted into records yet: the title's current links decide.
        store.allDirty().filter { it.kind == SyncKinds.LIBRARY && it.field == "categoryIds" }.forEach { entry ->
            val mangaId = entry.ref.removePrefix("m:").toLongOrNull() ?: return@forEach
            snapshot.mangaCategories.filter { it.mangaId == mangaId }.forEach { link -> store.categoryUuid(link.categoryId)?.let(keys::add) }
        }
        return keys
    }

    /**
     * A migrated transition whose ledger was lost (`commit_keep_unseen`, §11.14.5): what the server did not send is kept on this device,
     * not pruned: live records that are not dirty become records kept only on this device (reason `legacy`), tombstones are dropped.
     * The reconciliation is completed in the same transaction.
     */
    override suspend fun keepUnseen(seen: Set<String>, due: ReconcileDue) {
        recoverPrune()
        val localOnly = store.localOnlyKeys() + store.clockUnverifiedKeys()
        store.transaction {
            for (kind in APPLY_ORDER) {
                for (key in store.recordKeys(kind).filterNot { seenKey(kind, it) in seen || (kind to it) in localOnly || heldByServerBlinded(kind, it, seen) }) {
                    val record = store.loadRecord(kind, key) ?: continue
                    when {
                        !record.state.isLive -> if (!record.state.hasDirty()) store.deleteRecord(kind, key)
                        !record.state.hasDirty() -> store.addLocalOnly(LocalOnlyEntry(kind, key, due.ownCommit?.transitionId.orEmpty(), due.target, "legacy", nowMillis()))
                    }
                }
            }
            completeReconcile(store, due, hooks.finishOwn)
        }
    }

    /**
     * A deferred reconciliation's round (ADR-0015 §11.16.4), in ONE transaction: the table of unconfirmed records is replaced by what this pull did not see
     * (live, not dirty, not kept only here, not protected, not held by the server under its blinded name); the device's own commits end ([ReconcileDue]'s
     * `finishOwn`); and the deferral state ([deferral], JSON) is written. Nothing is removed and nothing is kept for good: the table is only for this round.
     */
    override suspend fun holdUnseen(seen: Set<String>, protect: Set<Pair<String, String>>, due: ReconcileDue, deferral: String) {
        recoverPrune()
        val protectedKeys = protect + store.clockUnverifiedKeys()
        val localOnly = store.localOnlyKeys()
        store.transaction {
            val held = ArrayList<Pair<String, String>>()
            for (kind in APPLY_ORDER) {
                store.recordKeys(kind).filter { !confirmedOrKept(kind, it, seen, localOnly, protectedKeys) }.forEach { key ->
                    val record = store.loadRecord(kind, key)
                    if (record != null && record.state.isLive && !record.state.hasDirty()) held += kind to key
                }
            }
            store.replaceUnconfirmed(held, due.target, nowMillis())
            hooks.finishOwn(due)
            store.setMeta(META_DEFERRED, deferral)
        }
    }

    /**
     * [whole] without the records a deferred reconciliation could not confirm: those stay unapplied (parked as `unconfirmed`). Only the provisional tombstones of
     * the prune that is under way pass the hold: they are what the prune is to project.
     */
    private fun withoutHeld(whole: List<StoredRecord>): List<StoredRecord> {
        val unverified = store.clockUnverifiedKeys()
        // Not projected while the server's version of a key cannot be verified: the row stays unapplied (§11.20), whatever else is known about it.
        val rest = whole.filterNot { (it.kind to it.key) in unverified }
        val (held, chunk) = rest.partition { store.isUnconfirmed(it.kind, it.key) && !store.isPruneTarget(it.kind, it.key) }
        held.forEach { store.setApplied(it.kind, it.key, PENDING_UNCONFIRMED) }
        return chunk
    }

    /** Seen in this pull, kept only on this device, protected, or held by the server under its blinded name: not for a deferred reconciliation to hold. */
    private fun confirmedOrKept(kind: String, key: String, seen: Set<String>, localOnly: Set<Pair<String, String>>, protect: Set<Pair<String, String>>): Boolean =
        seenKey(kind, key) in seen || (kind to key) in localOnly || (kind to key) in protect || heldByServerBlinded(kind, key, seen)

    // ---- apply ------------------------------------------------------------------------------

    /** Projects merged-but-unapplied records onto the library, parking those that cannot apply yet. */
    suspend fun applyUnapplied(force: Boolean = true) {
        recoverPrune()
        applyUnappliedInternal(force)
    }

    /** What one projection pass has done and not yet committed (§11.14.4). */
    private class ApplyPass(val passId: String) {
        var chunks = 0

        /** SQLite parts of the chunks applied since the last commit (the ones that changed the library are also in `sync3_apply_intent`). */
        val uncommitted = ArrayList<ApplyIntent>()

        /** Category bindings of those chunks, so the next chunk knows a category the previous one just made. */
        val added = LinkedHashMap<String, Long>()
        val removed = LinkedHashSet<String>()
    }

    /** [applyUnapplied] without the recovery of an interrupted prune (the prune itself projects through here). */
    private suspend fun applyUnappliedInternal(force: Boolean) {
        val off = context.disabledKinds()
        val unapplied = store.unappliedCount(off)
        if (unapplied == 0) return
        // Everything left is waiting for a title, chapter or source and nothing changed locally
        // since the last attempt: re-evaluating (an O(library) index build) cannot succeed.
        if (!force && unapplied == store.pendingRemoteCount(off) && repository.currentSnapshot.revision == lastApplyRevision) return
        val startSnapshot = repository.currentSnapshot
        identity.resetCache()
        val baseIndex = SyncApplier.buildWorkIndex(startSnapshot, identity)
        val pass = ApplyPass(Uuid.random().toString())
        var starved = false
        // Records of a kind switched off stay unapplied; switching it on applies them.
        for (kind in APPLY_ORDER.filter { it !in off }) {
            var after = ""
            while (true) {
                val whole = store.unappliedRecords(kind, after, APPLY_CHUNK)
                if (whole.isEmpty()) break
                after = whole.last().key
                val chunk = withoutHeld(whole)
                if (chunk.isNotEmpty() && !applyChunk(chunk, baseIndex, pass)) starved = true
                pruneFault?.invoke(PrunePoint.AfterChunk(++projectedChunks))
                if (pass.chunks % APPLY_FLUSH_EVERY_CHUNKS == 0) flushAndCommit(pass)
            }
        }
        flushAndCommit(pass)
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

    /**
     * The library reaches the disk first, then the SQLite part of every chunk up to here is committed (and its intents deleted) in one
     * transaction: `setApplied` never gets ahead of the library it describes (§11.14.4). A flush that fails fails the cycle; the intents stay.
     */
    private suspend fun flushAndCommit(pass: ApplyPass) {
        if (pass.uncommitted.isEmpty()) return
        val upTo = pass.chunks
        repository.flushPersistence()
        applyFault?.invoke(ApplyPoint.AfterFlush(upTo))
        store.transaction {
            applyJournal.commit(pass.uncommitted)
            pass.uncommitted.forEach { applyJournal.delete(it.passId, it.chunk) }
        }
        pass.uncommitted.clear()
        pass.added.clear()
        pass.removed.clear()
        applyFault?.invoke(ApplyPoint.AfterCommit(upTo))
    }

    /** False when every attempt lost the race against a local edit; the chunk stays unapplied. */
    private suspend fun applyChunk(chunk: List<StoredRecord>, baseIndex: MutableMap<String, Long>, pass: ApplyPass): Boolean {
        val creatable = if (chunk.first().kind == SyncKinds.LIBRARY) creatableFor(chunk, baseIndex) else emptyMap()
        val n = pass.chunks + 1
        repeat(APPLY_ATTEMPTS) {
            val snapshot = repository.currentSnapshot
            identity.resetCache()
            val index = HashMap(baseIndex)
            // Read again on every attempt, so a link added since the candidates were chosen is seen before the library is replaced.
            val newLinks = categoriesWithNewLocalLinks(snapshot)
            val bindings = LinkedHashMap<String, Long>()
            store.allCategoryBindings().forEach { (localId, uuid) -> bindings[uuid] = localId }
            pass.removed.forEach(bindings::remove)
            bindings.putAll(pass.added)
            val context = SyncApplyContext(
                identity = identity,
                categoryBindings = bindings,
                creatable = creatable,
                dirtyFields = { kind, ref -> store.dirtyFor(kind, ref).mapTo(HashSet()) { it.field } },
                nowMillis = nowMillis(),
                checks = ApplyChecks(
                    progressIsLive = { key -> store.loadRecord(SyncKinds.PROGRESS, key)?.state?.isLive == true },
                    categoryHasNewLinks = { key -> key in newLinks },
                ),
            )
            val result = SyncApplier(snapshot, context, index).apply(chunk)
            val intent = ApplyIntent(
                passId = pass.passId,
                chunk = n,
                outcomes = chunk.map { record ->
                    IntentOutcome(record.kind, record.key, (result.outcomes[record.kind to record.key] as? ApplyOutcome.Pending)?.reason)
                },
                bindings = IntentBindings(result.newBindings, result.removedBindings.toList()),
                works = chunk.mapNotNull { record ->
                    if (record.kind == SyncKinds.LIBRARY && result.outcomes[record.kind to record.key] == ApplyOutcome.Applied) {
                        index[record.key]?.let { IntentWork(it, record.key) }
                    } else {
                        null
                    }
                },
            )
            if (result.changed) {
                // Written before the library can reach the disk: a library that has this chunk always has its intent.
                store.transaction { applyJournal.put(intent) }
                applyFault?.invoke(ApplyPoint.AfterIntent(n))
                val published = repository.replaceSnapshotFromSyncIfRevision(snapshot.revision, result.snapshot.withSyncApplyMarker(pass.passId, n))
                if (published == null) return@repeat // a local edit won the race: recompute against the newer snapshot
                applyFault?.invoke(ApplyPoint.AfterPublish(n))
            }
            pass.chunks = n
            pass.uncommitted += intent
            pass.added.putAll(result.newBindings)
            result.newBindings.keys.forEach(pass.removed::remove)
            pass.removed.addAll(result.removedBindings)
            result.removedBindings.forEach(pass.added::remove)
            baseIndex.putAll(index)
            return true
        }
        store.transaction { applyJournal.delete(pass.passId, n) }
        return false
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
}
