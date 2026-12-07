package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.logging.Log
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.META_CURSOR
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.META_DESCRIPTORS
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.META_SERVER_URL
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.META_USER_ID
import dev.shinsou.kmp.sync.v3.e2ee.E2eeRuntime
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

// 持久的對帳義務（ADR-0015 §11.14.3）。取代通用旗標 `resync`，也取代「判定 → 在記憶體轉給 resync → 寫 applied epoch」的流程：
// 「要對帳到哪個 epoch、為什麼、依據什麼證據」寫成一筆 meta，週期只負責合併與執行它，不再從當下讀到的狀態重新推論。

/** meta `sync.reconcile` 的鍵（只由 [SyncReconciler] 與 [completeReconcile] 讀寫）。 */
internal object ReconcileMeta {
    const val KEY = "sync.reconcile"
}

/**
 * 伺服器的 epoch 為什麼走到 [ReconcileDue.target]，以及本機要怎麼對帳：
 *  - [None]：epoch 沒變的 410（游標過期、墓碑被清）：伺服器忘掉的，本機也修剪。
 *  - [Commit]：已提交的轉換（這台或別台，任何模式，跨任意個 epoch）是舊資料的忠實轉寫：修剪伺服器已清理的，絕不標髒。
 *  - [CommitKeepUnseen]：同 [Commit]，但遷移來的轉換帳本不完整（`legacy_ledger`）：沒被送來的存活紀錄成為只留本機列，不修剪。
 *  - [Reset]：重設過，伺服器的副本被刪除：什麼都不修剪，本機紀錄全部重新推送。不可撤銷（`lastResetEpoch` 只增不減）。
 *  - [KeepAll]：沒有證據（舊伺服器）：本機資料原樣保留，不修剪也不重推，並記下持久的未判定區間。
 */
@Serializable
internal enum class ReconcileReason {
    @SerialName("none") None,
    @SerialName("commit") Commit,
    @SerialName("commit_keep_unseen") CommitKeepUnseen,
    @SerialName("reset") Reset,
    @SerialName("keep_all") KeepAll,
}

/** 一次對帳看到的證據：[epoch] 時伺服器說最近一次重設在 [lastResetEpoch]（null：沒說）。[source]：`status`、`gone`、`commit`、`reset`。 */
@Serializable
internal data class EpochObservation(val epoch: Long, val lastResetEpoch: Long?, val source: String)

/** 這台裝置自己提交的轉換：提交要求帳號在 [fromEpoch]，而重設會刪除轉換，所以兩者之間不可能有重設。 */
@Serializable
internal data class OwnCommit(val transitionId: String, val fromEpoch: Long, val toEpoch: Long, val legacyLedger: String? = null)

@Serializable
internal data class ReconcileDue(
    val serverUrl: String,
    val userId: String,
    /** 開始欠下時的 applied epoch（合併時取較小的）。 */
    val appliedFrom: Long,
    /** 要對帳到的伺服器 epoch（合併時取較大的）。 */
    val target: Long,
    val reason: ReconcileReason,
    /** 證據，依 epoch 去重，最多 [MAX_OBSERVATIONS] 筆。 */
    val observations: List<EpochObservation> = emptyList(),
    val ownCommit: OwnCommit? = null,
    /**
     * Every commit of this device that this obligation still covers (§11.14, item 4): kept until the reconciliation that covers it is done, also
     * when the account has moved past its epoch (E+1) by then. Their local-only duty (a commit migrated with a lost ledger keeps what it was not sent)
     * and their rows (`rebasing`) are released only with the obligation.
     */
    val ownCommits: List<OwnCommit> = emptyList(),
    val since: Long = 0L,
)

internal const val MAX_OBSERVATIONS = 8

/** In the `seen` set of a full pull: the server holds live records of a blinded account that this device cannot identify. */
internal const val UNIDENTIFIED_LIVE = "unidentified\u0001live"

/** Why a reconciliation was put off (meta), for the diagnostics; removed when one completes. */
internal const val META_DEFERRED = "sync.reconcile.deferred"

/** The state of a deferred reconciliation (meta `sync.reconcile.deferred`). */
@Serializable
internal data class Deferral(val reason: String, val target: Long, val attempts: Int, val retryAt: Long)

private const val RETRY_FIRST_MILLIS = 15 * 60_000L
private const val RETRY_MAX_MILLIS = 24 * 60 * 60_000L
private const val RETRY_MAX_SHIFT = 7

private val DESTRUCTIVE = setOf(ReconcileReason.Commit, ReconcileReason.None, ReconcileReason.CommitKeepUnseen)

/** 要對帳的 epoch 區間：從上一個已判定套用的 [appliedFrom] 到伺服器現在的 [target]。 */
internal data class EpochSpan(val appliedFrom: Long, val target: Long)

/** 對帳的判定（純函式）。 */
internal object ReconcileJudge {
    /**
     * 依序套用，第一條成立的就是結果（§11.14.3）：
     *  1. [previous] 已是重設 ⇒ 重設（重設的證據不會被撤銷）。
     *  2. epoch 沒變（410）：有未判定區間（[hasUnverified]）⇒ keep_all，否則 [previous] ?: none。
     *  3. 可用的觀察是 `epoch ≥ target` 而且有 `lastResetEpoch` 的；`epoch < target` 的觀察排除不了 `(epoch, target]` 之間的重設，不採用。
     *     任何一筆的 `lastResetEpoch > appliedFrom` ⇒ 重設。
     *  4. 有可用的觀察（全部 ≤ appliedFrom）⇒ commit（帳本不完整的遷移提交改為 commit_keep_unseen）。
     *  5. 沒有可用的觀察：自己的提交正好從 appliedFrom 到 target ⇒ commit（同上），否則 keep_all。
     */
    fun judge(
        span: EpochSpan,
        observations: List<EpochObservation>,
        ownCommit: OwnCommit?,
        previous: ReconcileReason?,
        hasUnverified: Boolean,
    ): ReconcileReason {
        val usable = observations.filter { it.epoch >= span.target && it.lastResetEpoch != null }
        return when {
            previous == ReconcileReason.Reset -> ReconcileReason.Reset
            span.target == span.appliedFrom -> if (hasUnverified) ReconcileReason.KeepAll else previous ?: ReconcileReason.None
            usable.any { (it.lastResetEpoch ?: 0L) > span.appliedFrom } -> ReconcileReason.Reset
            usable.isNotEmpty() || ownsTarget(ownCommit, span) -> committedAs(ownCommit, span)
            else -> ReconcileReason.KeepAll
        }
    }

    private fun ownsTarget(ownCommit: OwnCommit?, span: EpochSpan): Boolean =
        ownCommit?.let { it.fromEpoch == span.appliedFrom && it.toEpoch == span.target } == true

    /** A commit whose ledger was lost in a migration keeps what it was not sent ([ReconcileReason.CommitKeepUnseen]). */
    private fun committedAs(ownCommit: OwnCommit?, span: EpochSpan): ReconcileReason =
        if (ownCommit?.legacyLedger != null && ownCommit.toEpoch == span.target) ReconcileReason.CommitKeepUnseen else ReconcileReason.Commit
}

/** 410 的內容（[SyncApiException.epoch]、[SyncApiException.lastResetEpoch]）：對帳的觀察之一。 */
internal data class GoneEvidence(val epoch: Long?, val lastResetEpoch: Long?)

/** 一次已完成的對帳（[SyncReconciler.completedSince]）。 */
internal data class ReconcileOutcome(val reason: ReconcileReason, val target: Long)

/** How a pull ended (ADR-0015 §11.18.4): a safe range, a range without the snapshot's checkpoint (an old server), or the server refused the catch-up. */
internal enum class PullOutcome { Complete, NoCheckpoint, Refused }

/** 對帳需要拉取與修剪的部分（[SyncPuller] 實作）；全部在同步週期鎖內呼叫。 */
internal interface ReconcileOps {
    /** True when the pull covered a range that is safe to judge absence in (a snapshot with a checkpoint and its catch-up); false for a server that cannot give one. */
    suspend fun pullAll(fromZero: Boolean = false, seen: MutableSet<String>? = null, resume: Boolean = false): PullOutcome

    /** 修剪（兩階段）；[finish] 存在時，第二階段的同一個交易完成義務。 */
    /** True when every removal was done and the obligation was completed; false when some removal was rolled back (the obligation stays). */
    suspend fun prune(seen: Set<String>, protect: Set<Pair<String, String>>, finish: ReconcileDue?): Boolean

    /** 沒被送來的存活紀錄成為只留本機列、沒被送來的墓碑刪除，並在同一個交易完成義務。 */
    suspend fun keepUnseen(seen: Set<String>, due: ReconcileDue)

    /**
     * A deferred reconciliation's round (ADR-0015 §11.16.4), in one transaction: the table of unconfirmed records is replaced by what was not seen, the device's
     * own commits end, and [deferral] (JSON) is written. Nothing is removed and nothing is kept for good.
     */
    suspend fun holdUnseen(seen: Set<String>, protect: Set<Pair<String, String>>, due: ReconcileDue, deferral: String)

    fun markAllRecordsDirty()
}

/**
 * 義務完成時的交易內容（[SyncReconciler.runDue] 與修剪第二階段的交易共用）：applied epoch 與未判定區間、這台裝置自己的轉換結束、義務清除。
 * 呼叫端已在交易內。
 */
internal fun completeReconcile(store: SyncV3Store, due: ReconcileDue, finishOwn: (ReconcileDue) -> Unit) {
    // A reconciliation that completes ends every hold: what was not confirmed is judged now (or, for a reset, pushed again; for KeepAll, kept as it is).
    store.clearUnconfirmed()
    store.setMeta(META_DEFERRED, null)
    when (due.reason) {
        ReconcileReason.Reset, ReconcileReason.Commit, ReconcileReason.CommitKeepUnseen -> {
            if (due.reason == ReconcileReason.Reset) store.clearLocalOnly()
            store.setMeta(E2eeRuntime.META_APPLIED_EPOCH, due.target.toString())
            store.setUnverified(null)
        }
        ReconcileReason.None -> Unit
        ReconcileReason.KeepAll -> {
            val before = store.unverified()
            val commits = (before?.ownCommits.orEmpty() + due.ownCommits + listOfNotNull(due.ownCommit)).distinctBy { it.transitionId }
            store.setUnverified(
                UnverifiedRange(due.serverUrl, due.userId, before?.appliedFrom ?: due.appliedFrom, due.target, before?.since ?: due.since, commits),
            )
        }
    }
    finishOwn(due)
    store.setMeta(ReconcileMeta.KEY, null)
}

/**
 * 持久的對帳義務的唯一讀寫者（§11.14.3）。[request] 合併（不重新推論過去的結果）、[runDue] 執行。兩者都在同步週期鎖內呼叫。
 * 重設的對帳只要義務還在，下次就照重設做完，不需要再讀到 `lastResetEpoch`。
 */
internal class SyncReconciler(
    private val context: SyncV3Context,
    private val ops: ReconcileOps,
    private val protectedKeys: (serverUrl: String, userId: String) -> Set<Pair<String, String>>,
    private val finishOwn: (ReconcileDue) -> Unit,
    private val isReadable: () -> Boolean,
    /** A cycle is wanted at this time (a deferral's retry), see [E2eeHooks.scheduleAt]. */
    private val scheduleAt: (Long) -> Unit = {},
) {
    private val store = context.store
    private val completed = ArrayList<ReconcileOutcome>()

    fun load(): ReconcileDue? = store.meta(ReconcileMeta.KEY)?.let { runCatching { SyncWireJson.decodeFromString(ReconcileDue.serializer(), it) }.getOrNull() }

    fun completionMark(): Int = completed.size

    fun completedSince(mark: Int): List<ReconcileOutcome> = completed.drop(mark)

    /** 清掉記憶體裡記下的完成紀錄（登出、換帳號）。 */
    fun reset() {
        completed.clear()
    }

    private fun appliedEpoch(): Long = store.meta(E2eeRuntime.META_APPLIED_EPOCH)?.toLongOrNull() ?: 0L

    /**
     * 把「要對帳到 [target]」併入義務。[observation]：這次讀到的證據；[ownCommit]：這台裝置自己的提交。
     * 一個交易寫回 meta；[target] 比舊的大（或這是第一次）時，同一個交易也作廢遠端鍵、作品描述與游標，下次從頭拉。
     */
    fun request(target: Long, observations: List<EpochObservation> = emptyList(), ownCommit: OwnCommit? = null, fromGone: Boolean = false, wakes: Boolean = fromGone): ReconcileDue {
        val url = store.meta(META_SERVER_URL).orEmpty()
        val user = store.meta(META_USER_ID).orEmpty()
        val existing = load()?.takeIf { it.serverUrl == url && it.userId == user }
        val applied = appliedEpoch()
        val mergedTarget = maxOf(existing?.target ?: target, target)
        val appliedFrom = minOf(existing?.appliedFrom ?: applied, applied)
        val merged = mergeObservations(existing?.observations.orEmpty(), observations)
        val undecided = store.unverified()?.takeIf { it.serverUrl == url && it.userId == user }?.ownCommits.orEmpty()
        val covered = (undecided + existing?.ownCommits.orEmpty() + listOfNotNull(existing?.ownCommit, ownCommit)).distinctBy { it.transitionId }
        val commit = covered.firstOrNull { it.toEpoch == mergedTarget }
        val judged = ReconcileJudge.judge(EpochSpan(appliedFrom, mergedTarget), merged, commit, existing?.reason, store.unverified() != null)
        // A commit migrated with a lost ledger anywhere in the covered span keeps what it was not sent, also when the span grew past its epoch.
        val reason = if (judged == ReconcileReason.Commit && covered.any { it.legacyLedger != null }) ReconcileReason.CommitKeepUnseen else judged
        val due = ReconcileDue(url, user, appliedFrom, mergedTarget, reason, merged, commit, covered, existing?.since ?: context.nowMillis())
        // New work (a newer epoch, an own commit not covered before) ends the wait of a deferral; a 410 also ends a full pull's position.
        val fresh = isNewWork(existing, mergedTarget, ownCommit, wakes)
        store.transaction {
            store.setMeta(ReconcileMeta.KEY, SyncWireJson.encodeToString(ReconcileDue.serializer(), due))
            if (fresh) store.setMeta(META_DEFERRED, null)
            if (fromGone) store.setMeta(SyncV3Service.META_FULL_PULL, null)
            if (existing == null || mergedTarget > existing.target) {
                store.clearRemoteKeys()
                store.setMeta(META_DESCRIPTORS, null)
                store.setMeta(META_CURSOR, "0")
                store.setMeta(SyncV3Service.META_FULL_PULL, null)
                store.setMeta(E2eeRuntime.META_CORRUPT_FIELDS, null)
                store.setMeta(E2eeRuntime.META_SKIPPED_RECORDS, null)
            }
        }
        return due
    }

    /** A newer target, or an own commit the obligation did not cover yet: the wait of a deferral ends. */
    private fun isNewWork(existing: ReconcileDue?, mergedTarget: Long, ownCommit: OwnCommit?, fromGone: Boolean): Boolean =
        existing == null || fromGone || mergedTarget > existing.target || (ownCommit != null && existing.ownCommits.none { it.transitionId == ownCommit.transitionId })

    private fun mergeObservations(existing: List<EpochObservation>, added: List<EpochObservation>): List<EpochObservation> {
        if (added.isEmpty()) return existing
        val byEpoch = LinkedHashMap<Long, EpochObservation>()
        (existing + added).forEach { next ->
            val previous = byEpoch[next.epoch]
            // Two answers for the same epoch: the one that says more (the later `lastResetEpoch`) is kept.
            byEpoch[next.epoch] = when {
                previous == null -> next
                previous.lastResetEpoch == null -> next
                next.lastResetEpoch == null -> previous
                next.lastResetEpoch >= previous.lastResetEpoch -> next
                else -> previous
            }
        }
        return byEpoch.values.sortedByDescending { it.epoch }.take(MAX_OBSERVATIONS)
    }

    /**
     * 執行義務。不能讀（Locked、SetupRequired）時什麼都不做，義務保留。中斷在任何一步，義務都還在：下次從頭拉（冪等）。
     * 回傳完成的對帳（沒有義務或不能執行時為 null）。
     */
    suspend fun runDue(force: Boolean = false): ReconcileOutcome? {
        val due = load()?.takeIf { isReadable() }
        // A deferred obligation is not run every cycle: it waits for its retry time (15 min, doubling to 24 h) unless something new came (a new epoch, an own
        // commit: [request] clears the deferral) or the user asked to check again ([force]).
        val state = deferralState()
        val waiting = !force && state != null && context.nowMillis() < state.retryAt
        return if (due == null || waiting) null else run(due, state)
    }

    /** A catch-up was refused since the flag was last taken ([takeRefusedCatchUp]): the cycle that saw it is not a success (ADR-0015 §11.18.4). */
    @kotlin.concurrent.Volatile private var refusedCatchUp = false

    fun takeRefusedCatchUp(): Boolean = refusedCatchUp.also { refusedCatchUp = false }

    private suspend fun run(due: ReconcileDue, state: Deferral?): ReconcileOutcome? {
        val seen = HashSet<String>()
        // What prunes needs the whole picture of one pull (the `seen` set is not persisted), so it starts over; the others go on from their position.
        val outcome = ops.pullAll(fromZero = true, seen = seen, resume = due.reason !in DESTRUCTIVE)
        // The server refused the catch-up (a 410 on a server that cannot promise a range): the obligation stays, and the cycle fails for now so the retry is scheduled.
        if (outcome == PullOutcome.Refused) {
            // The obligation stays and waits for its backoff; the cycle goes on with what it can do and ends as a failed one (the flag, read by the service).
            refusedCatchUp = true
            if (due.reason in DESTRUCTIVE) incompleteRange(due, state, "incomplete_range")
            return null
        }
        val complete = outcome == PullOutcome.Complete
        return when {
            // Not the account the obligation is for (it moved on during the pull): nothing is pruned on this evidence; the obligation is derived again.
            due.reason in DESTRUCTIVE && mismatchedEpoch(due) -> null
            // No range safe for absence judgement (no checkpoint, or the catch-up met the floor): the local rows stay, the obligation stays.
            due.reason in DESTRUCTIVE && !complete -> incompleteRange(due, state, "incomplete_range").let { null }
            deferred(due, seen, state) -> null
            else -> execute(due, seen, state)
        }
    }

    /**
     * The pull read the account at an epoch other than the obligation's target (a reset or a transition came in between): a prune on it would delete rows of
     * another epoch's data. The obligation is merged with what is known now (the existing flows judge reset or commit) and nothing is pruned. True when so.
     */
    private fun mismatchedEpoch(due: ReconcileDue): Boolean {
        val epoch = context.e2ee.serverEpoch
        if (epoch == due.target) return false
        request(epoch, listOf(EpochObservation(epoch, context.e2ee.lastResetEpoch, "status")))
        return true
    }

    private fun incompleteRange(due: ReconcileDue, previous: Deferral?, label: String) {
        val attempts = (previous?.attempts ?: 0) + 1
        val state = Deferral("$label:${due.reason.name}", due.target, attempts, context.nowMillis() + retryDelay(attempts))
        store.setMeta(META_DEFERRED, SyncWireJson.encodeToString(Deferral.serializer(), state))
        scheduleAt(state.retryAt)
        Log.warn("Sync") { "Reconciliation ${due.reason} to epoch ${due.target} cannot judge absence: the server gave no complete range; local rows are kept" }
    }

    private fun retryDelay(attempts: Int): Long = minOf(RETRY_FIRST_MILLIS shl (attempts - 1).coerceAtMost(RETRY_MAX_SHIFT), RETRY_MAX_MILLIS)

    /** The state of a deferral (meta `sync.reconcile.deferred`, JSON), or null when nothing is deferred. */
    fun deferralState(): Deferral? = store.meta(META_DEFERRED)?.let { runCatching { SyncWireJson.decodeFromString(Deferral.serializer(), it) }.getOrNull() }

    /**
     * A live record of a blinded account that cannot be identified may be a record of this device: nothing is removed on this evidence. This round's
     * unconfirmed records are written, the committed transition finishes, and the obligation stays with a retry time (§11.16.4).
     */
    private suspend fun deferred(due: ReconcileDue, seen: Set<String>, previous: Deferral?): Boolean {
        if (UNIDENTIFIED_LIVE !in seen || due.reason !in DESTRUCTIVE) {
            // Not deferred this round. The holds of an earlier round are released by the prune's own transaction when it commits (and stay when it is
            // interrupted); only the wait of the deferral ends here.
            store.setMeta(META_DEFERRED, null)
            return false
        }
        val attempts = (previous?.attempts ?: 0) + 1
        val state = Deferral(due.reason.name, due.target, attempts, context.nowMillis() + retryDelay(attempts))
        ops.holdUnseen(seen, store.localOnlyKeys() + protectedKeys(due.serverUrl, due.userId), due, SyncWireJson.encodeToString(Deferral.serializer(), state))
        scheduleAt(state.retryAt)
        Log.warn("Sync") { "Reconciliation ${due.reason} to epoch ${due.target} is deferred: the server holds live records this device cannot identify" }
        return true
    }

    private suspend fun execute(due: ReconcileDue, seen: Set<String>, previous: Deferral?): ReconcileOutcome? {
        val done = when (due.reason) {
            ReconcileReason.Reset -> {
                ops.markAllRecordsDirty()
                store.transaction { completeReconcile(store, due, finishOwn) }
                true
            }
            ReconcileReason.Commit, ReconcileReason.None -> ops.prune(seen, store.localOnlyKeys() + protectedKeys(due.serverUrl, due.userId), due)
            ReconcileReason.CommitKeepUnseen -> ops.keepUnseen(seen, due).let { true }
            ReconcileReason.KeepAll -> store.transaction { completeReconcile(store, due, finishOwn) }.let { true }
        }
        // Some removal was rolled back (a part of the prune did not happen): not reported as completed. The obligation and the holds stay, the notice stays,
        // and the next round comes after a backoff.
        if (!done) {
            incompleteRange(due, previous, "incomplete_prune")
            return null
        }
        val outcome = ReconcileOutcome(due.reason, due.target)
        completed += outcome
        Log.debug("Sync") { "Reconciled epoch ${due.appliedFrom} -> ${due.target} as ${due.reason}" }
        return outcome
    }
}
