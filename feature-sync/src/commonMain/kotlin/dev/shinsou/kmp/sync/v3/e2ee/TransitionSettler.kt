package dev.shinsou.kmp.sync.v3.e2ee

import dev.shinsou.kmp.concurrent.runCatchingCancellable
import dev.shinsou.kmp.crypto.SodiumPrimitives
import dev.shinsou.kmp.crypto.e2ee.E2ee
import dev.shinsou.kmp.logging.Log
import dev.shinsou.kmp.sync.v3.BindingLostException
import dev.shinsou.kmp.sync.v3.EpochObservation
import dev.shinsou.kmp.sync.v3.OwnCommit
import dev.shinsou.kmp.sync.v3.SyncApiException
import dev.shinsou.kmp.sync.v3.SyncBinding
import dev.shinsou.kmp.sync.v3.SyncSessionTokens
import dev.shinsou.kmp.sync.v3.SyncV3Context
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.META_DEVICE_ID
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.META_LOGIN_GENERATION
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.META_SERVER_URL
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.META_USER_ID
import dev.shinsou.kmp.sync.v3.WireE2eeStatus
import dev.shinsou.kmp.sync.v3.WireStartRequest
import dev.shinsou.kmp.sync.v3.WireTransitionResult

/** 伺服器已提交的證據：提交的回應、或 `GET /transitions/{id}` 的 `committed`（[byServer]）；30 天後的 404 判定沒有。 */
internal class CommitEvidence(val result: WireTransitionResult?, val byServer: Boolean)

/** 為什麼要判定「轉換不存在」（ADR §11.13.8）。 */
internal enum class MissingCause { Resume, Abort, Request }

/**
 * 收尾對外的動作：發布可見階段、對帳（請求義務並執行它，[E2eeManager]；同步週期鎖內呼叫）、被取代之後以一般路徑重讀帳號狀態（鎖內）。
 */
internal class SettlerEffects(
    val publish: (E2eeTransitionPhase) -> Unit,
    val reconcile: suspend (target: Long, observations: List<EpochObservation>, own: OwnCommit?) -> Unit,
    val protect: (target: Long, observations: List<EpochObservation>, own: OwnCommit) -> Unit,
    val refreshLocked: suspend () -> Unit,
)

/** [TransitionSettler] 的請求與時限（單次請求、鎖內時限）以及它對外的動作。 */
internal class SettlerDeps(val pin: E2eeLevelPin, val requests: TransitionRequests, val timings: TransitionTimings, val effects: SettlerEffects)

/** 收尾與判定的結果。 */
internal sealed interface Settled {
    /** 收尾的階段（完成、被取代、中止，或暫停）。 */
    data class Phase(val phase: E2eeTransitionPhase) : Settled

    /** 身分已換或日誌已不在：什麼都沒寫。 */
    data object Ignored : Settled

    /**
     * 開始的請求伺服器從沒收到，已在**同一把鎖內**以目前裝置重送並確認（§11.14.7）。呼叫端放開鎖後以 [binding]（擁有者已是目前裝置）繼續暫存。
     */
    data class Resent(val binding: SyncBinding) : Settled
}

/**
 * 轉換的收尾與「不存在」的判定（ADR-0015 §11.13.6、§11.13.8、§11.14.2、§11.14.7）。所有收尾都在**同步週期鎖內**、**鎖內重新讀 `GET /me/e2ee`**
 * （單次請求）之後，依 epoch 分成採用（[adopt]）或被取代（[superseded]）；金鑰只依 §11.13.6 的範圍清理。絕不信任過期的回應去發布狀態。
 * 所有刪除日誌列、改變擁有者或階段的寫入，與它前面的身分核對在同一把鎖內完成。
 */
internal class TransitionSettler(
    private val context: SyncV3Context,
    private val tokens: SyncSessionTokens,
    private val keyStore: E2eeKeyStore,
    private val journal: TransitionJournal,
    private val hooks: E2eeHooks,
    deps: SettlerDeps,
) {
    private val store = context.store
    private val api = context.api
    private val runtime = context.e2ee
    private val requests = deps.requests
    private val pin = deps.pin
    private val timings = deps.timings
    private val publish = deps.effects.publish
    private val reconcile = deps.effects.reconcile
    private val protect = deps.effects.protect
    private val refreshLocked = deps.effects.refreshLocked

    // ---- 收尾 ---------------------------------------------------------------------------------

    /** 取得同步週期鎖，再 [finalizeLocked]。 */
    suspend fun finalize(binding: SyncBinding, evidence: CommitEvidence): Settled = hooks.withCycleLock { finalizeLocked(binding, evidence) }

    /**
     * 伺服器已提交（或可能已提交）：在鎖內重讀帳號狀態（[fresh]：呼叫端剛在鎖內讀到的狀態，有的話不再發請求），依 epoch 採用或被取代；
     * 讀不到時什麼都不動。
     */
    suspend fun finalizeLocked(binding: SyncBinding, evidence: CommitEvidence, fresh: WireE2eeStatus? = null): Settled = guarded {
        binding.verify(context, tokens, journal)
        val row = journal.load(binding.transitionId.orEmpty()) ?: return@guarded Settled.Ignored
        val status = fresh ?: readStatus(binding) ?: return@guarded paused()
        when {
            status.epoch == row.toEpoch && mayBeOurs(row) && matches(row, status, evidence.byServer) -> adopt(row, status, evidence.result)
            status.epoch > row.toEpoch -> superseded(row, status)
            // Not consistent with a commit of this transition: nothing is touched, it is judged again later.
            else -> paused()
        }
    }

    /**
     * 轉換不存在（恢復查詢、中止、請求回 404，或日誌的裝置列已被刪除）：先讀帳號狀態與 `check` 再決定採用、重送開始、被取代或丟棄
     * （M9：30 天後物件被清除、但其實已提交的轉換會被採用，而不是丟掉 pending AMK）。重送在同一把鎖內完成（§11.14.7）。
     */
    suspend fun settleMissing(binding: SyncBinding, cause: MissingCause): Settled = hooks.withCycleLock {
        guarded {
            binding.verify(context, tokens, journal)
            val row = journal.load(binding.transitionId.orEmpty()) ?: return@guarded Settled.Ignored
            val status = readStatus(binding) ?: return@guarded paused()
            judgeMissing(binding, row, status, cause)
        }
    }

    @Suppress("CyclomaticComplexMethod") // One branch per outcome of §11.14.7, in the order they are judged.
    private suspend fun judgeMissing(binding: SyncBinding, row: TransitionRow, status: WireE2eeStatus, cause: MissingCause): Settled {
        val atTarget = status.epoch == row.toEpoch
        val noneUnknown = row.to == NONE && atTarget && status.lastResetEpoch == null
        return when {
            atTarget && mayBeOurs(row) && matches(row, status, byServer = false) -> adopt(row, status, null)
            // A change to `none` that cannot be told from a reset: nothing to protect (no key), the epoch's nature is judged later.
            // What it may have left out is kept on this device first (§11.14.2).
            noneUnknown -> {
                // The row goes now, and with it the intent: a change to `none` this device did send is taken as made (§3.1).
                if (coversDowngrade(status)) pin.record(row.serverUrl, row.userId, status.encryption)
                discardLocked(binding, E2eeAbortReason.ClosedElsewhere, definitelyNotCommitted = false, readAgain = true)
            }
            row.stage == TransitionStage.Starting && status.epoch == row.fromEpoch && status.encryption == row.from && cause != MissingCause.Abort ->
                resendLocked(binding)
            status.epoch > row.toEpoch -> superseded(row, status)
            else -> discardLocked(
                binding,
                if ((status.lastResetEpoch ?: 0L) >= row.toEpoch) E2eeAbortReason.AccountChanged else E2eeAbortReason.ClosedElsewhere,
                definitelyNotCommitted = false,
            )
        }
    }

    // ---- 降級的意圖（§3.1） ----------------------------------------------------------------------

    /**
     * [status] 比記錄弱時：它是不是這台裝置自己送出的轉換的結果。日誌列在送出前就持久化（目標與編號），只認「提交可能已送出」的列，
     * 而且只認它的目標等級與目標 epoch；列結束後不能再用來接受別的降級。目標仍加密時還要 keyring 對得上新金鑰。
     */
    suspend fun coversDowngrade(status: WireE2eeStatus): Boolean {
        val row = unsettledRow()?.takeIf { it.toEpoch == status.epoch && it.to == status.encryption } ?: return false
        return if (row.to == NONE) status.lastResetEpoch?.let { it < row.toEpoch } != false else matches(row, status, byServer = false)
    }

    /** 降級（關閉、盲化改標準）只有在提交送出過之後才可能是這個轉換做的：沒送過的提交，伺服器說完成了也不採用。 */
    private fun mayBeOurs(row: TransitionRow): Boolean {
        val downgrade = (E2eeLevelPin.rank(row.to) ?: 0) < (E2eeLevelPin.rank(row.from) ?: 0)
        return !downgrade || row.stage == TransitionStage.Committing || row.stage == TransitionStage.Committed || row.stage == TransitionStage.Rebasing
    }

    // ---- 狀態讀取之後的結算（§11.14.2(b)） ---------------------------------------------------------

    /**
     * 狀態讀取（[E2eeManager] 的 `refreshLocked`，已在鎖內、已通過身分核對）讀到 [status] 之後、任何修剪的對帳之前：結算這個帳號 `committing` 的列 R。
     * `committing` 等同於「提交可能已經送出」（§11.14.2(a)）。`committed`（提交已確認、新金鑰還沒採用，例如採用時安全儲存失敗）同樣在這裡接續，
     * 它有伺服器的提交證據：
     *  - `status.epoch < R.toEpoch`：不動。
     *  - 在目標 epoch 且 [matches]：採用（帶 R 的提交證據）。
     *  - 在目標 epoch、目標是 `none`、伺服器沒說 `lastResetEpoch`：不動，無法分辨提交與重設；由修剪的保護集合擋住。
     *  - `status.epoch > R.toEpoch`：被取代，保守地建立只留本機列。
     *  - 其他：不動，標記過期。
     * 回傳有沒有改變帳號的狀態（採用或被取代），呼叫端重新算狀態。
     */
    suspend fun settleCommittingLocked(status: WireE2eeStatus, generation: Long): Boolean {
        val row = unsettledRow() ?: return false
        val binding = SyncBinding(
            serverUrl = row.serverUrl, userId = row.userId, deviceId = store.meta(META_DEVICE_ID).orEmpty(), generation = generation,
            sessionKey = store.meta(META_LOGIN_GENERATION).orEmpty(), transitionId = row.id, ownerDeviceId = row.deviceId,
        )
        val settled = guarded {
            binding.verify(context, tokens, journal)
            when (committingVerdict(row, status)) {
                CommittingVerdict.Adopt -> adopt(row, status, row.result)
                CommittingVerdict.Superseded -> superseded(row, status)
                CommittingVerdict.Stale -> {
                    runtime.stale = true
                    Settled.Ignored
                }
                CommittingVerdict.Wait -> Settled.Ignored
            }
        }
        return settled is Settled.Phase
    }

    /** This account's open row that says the server may have committed it (`committing`), or has (`committed`, the key not adopted yet). */
    private fun unsettledRow(): TransitionRow? {
        val url = store.meta(META_SERVER_URL)
        val user = store.meta(META_USER_ID)
        return if (url == null || user == null) {
            null
        } else {
            journal.openFor(url, user)?.takeIf { it.stage == TransitionStage.Committing || it.stage == TransitionStage.Committed }
        }
    }

    private enum class CommittingVerdict { Wait, Adopt, Superseded, Stale }

    private suspend fun committingVerdict(row: TransitionRow, status: WireE2eeStatus): CommittingVerdict {
        val atTarget = status.epoch == row.toEpoch
        return when {
            status.epoch < row.toEpoch -> CommittingVerdict.Wait
            atTarget && matches(row, status, byServer = row.stage == TransitionStage.Committed) -> CommittingVerdict.Adopt
            // It cannot be told from a reset: the record keeping of §11.14.2(c) protects what was left out until the epoch's nature is known.
            atTarget && row.to == NONE && status.lastResetEpoch == null -> CommittingVerdict.Wait
            status.epoch > row.toEpoch -> CommittingVerdict.Superseded
            else -> CommittingVerdict.Stale
        }
    }

    // ---- 採用與被取代 ---------------------------------------------------------------------------

    private suspend fun adopt(row: TransitionRow, status: WireE2eeStatus, result: WireTransitionResult?): Settled {
        journal.markCommitted(row.id, result, keepLocal = true)
        val summary = journal.ledger(row.id).summary()
        var adopted = false
        try {
            adoptKey(row)
            // One transaction: the new state is on disk together with the step that says reconciliation is still owed.
            store.transaction {
                store.setMeta(E2eeRuntime.META_ENC, status.encryption)
                store.setMeta(E2eeRuntime.META_ENC_EPOCH, status.epoch.toString())
                pin.record(row.serverUrl, row.userId, status.encryption)
                journal.markRebasing(row.id)
            }
            publishAdopted(row, status)
            // Right after the state: whoever sees the new state sees the finished change with it.
            publish(E2eeTransitionPhase.Finalized(summary))
            adopted = true
        } finally {
            // The server committed but this device could not write the outcome down: unknown, not half done. The next read adopts the
            // pending key (it is still there when it never got that far) and carries on.
            if (!adopted) {
                runtime.publish(E2eeState.Unknown)
                runtime.stale = true
            }
        }
        val observations = listOfNotNull(
            result?.let { EpochObservation(it.epoch, it.lastResetEpoch, "commit") },
            EpochObservation(status.epoch, status.lastResetEpoch, "status"),
        )
        runCatchingCancellable { reconcile(row.toEpoch, observations, OwnCommit(row.id, row.fromEpoch, row.toEpoch, row.legacyLedger)) }
            .onFailure { Log.warn("Sync", it) { "Reconciling after the encryption change failed; the next sync cycle retries" } }
        hooks.requestSync()
        return Settled.Phase(E2eeTransitionPhase.Finalized(summary))
    }

    private suspend fun adoptKey(row: TransitionRow) {
        if (E2eeMode.fromWire(row.to) == null) {
            keyStore.removeActiveBelow(row.serverUrl, row.userId, row.toEpoch)
            keyStore.discardPending(row.serverUrl, row.userId, row.id)
            return
        }
        val adopted = keyStore.adoptPending(row.serverUrl, row.userId, row.id)
        check(adopted is Adopted.Done || hasActiveKey(row)) { "The new key of the committed transition is missing" }
    }

    private suspend fun publishAdopted(row: TransitionRow, status: WireE2eeStatus) {
        val to = E2eeMode.fromWire(row.to)
        val account = E2eeAccount(status.encryption, status.epoch, status.keyring, status.keyringVersion, status.lastResetEpoch)
        if (to == null) {
            runtime.publish(E2eeState.Off, account, null)
        } else {
            SodiumPrimitives.initialize()
            val amk = keyStore.load(row.serverUrl, row.userId, row.toEpoch) ?: error("The new key of the committed transition is missing")
            try {
                runtime.publish(E2eeState.Unlocked(row.toEpoch, to), account, SyncCipher(amk, row.userId, row.toEpoch, to))
            } finally {
                SodiumPrimitives.destroy(amk)
            }
        }
        runtime.stale = false
        runtime.publishTransition(null)
        hooks.publishState()
    }

    /** 帳號已在更新的狀態：不採用、不以這個轉換的 epoch 對帳；丟 pending，保守地建立只留本機列，再以一般路徑重讀（§11.13.6）。 */
    private suspend fun superseded(row: TransitionRow, status: WireE2eeStatus): Settled {
        store.transaction {
            // A commit that was migrated with a lost ledger may have left out records nobody can name any more: the obligation that covers the
            // account's new epoch carries it (until that reconciliation completes, the prune keeps what it was not sent), and it is written in the
            // very transaction that ends the row (§11.15 item 2 of the ninth review).
            if (row.legacyLedger != null) {
                protect(
                    status.epoch,
                    listOf(EpochObservation(status.epoch, status.lastResetEpoch, "status")),
                    OwnCommit(row.id, row.fromEpoch, row.toEpoch, row.legacyLedger),
                )
            }
            journal.markSuperseded(row.id)
        }
        keyStore.discardPending(row.serverUrl, row.userId, row.id)
        publish(E2eeTransitionPhase.Aborted(E2eeAbortReason.Superseded))
        runCatchingCancellable { refreshLocked() }
            .onFailure { Log.warn("Sync", it) { "Reading the account state after the encryption change was superseded failed; the next sync asks again" } }
        return Settled.Phase(E2eeTransitionPhase.Aborted(E2eeAbortReason.Superseded))
    }

    // ---- 丟棄與重送（鎖內核對、鎖內寫入，§11.14.7） ---------------------------------------------------

    /**
     * 丟棄這個日誌列：身分（generation、sessionKey、帳號、擁有者）在鎖內核對，列只在未提交的階段被刪（`committed`、`rebasing` 永遠不丟棄，
     * 只能收尾或被取代）。先刪列、再刪金鑰：中斷只會留下孤兒金鑰，由 [forgetOrphans] 清理。呼叫端持有同步週期鎖。
     *
     * [definitelyNotCommitted]：伺服器明確說沒有提交（中止的 204、`aborted`／`expired`、`epoch_conflict`）。不然 `committing` 的列在丟棄之前，
     * 帳本裡同意整筆省略的紀錄先成為只留本機列（提交可能已經發生，§11.14.2）。
     */
    suspend fun discardLocked(
        binding: SyncBinding,
        reason: E2eeAbortReason,
        definitelyNotCommitted: Boolean = true,
        readAgain: Boolean = false,
    ): Settled {
        check(hooks.holdsCycleLock()) { "A transition is only discarded under the sync cycle lock" }
        return guarded {
            binding.verify(context, tokens, journal)
            val row = journal.load(binding.transitionId.orEmpty()) ?: return@guarded Settled.Ignored
            if (!journal.discard(binding, DISCARDABLE, keepLocal = row.stage == TransitionStage.Committing && !definitelyNotCommitted)) {
                return@guarded Settled.Ignored
            }
            keyStore.discardPending(row.serverUrl, row.userId, row.id)
            publish(E2eeTransitionPhase.Aborted(reason))
            if (readAgain) {
                runCatchingCancellable { refreshLocked() }
                    .onFailure { Log.warn("Sync", it) { "Reading the account state after dropping the encryption change failed; the next sync asks again" } }
            }
            Settled.Phase(E2eeTransitionPhase.Aborted(reason))
        }
    }

    /**
     * 開始的請求伺服器從沒收到（`starting`、帳號仍在 `fromEpoch`）：在鎖內以**目前裝置**重送同一個編號與日誌裡的 keyring 草稿（單次請求），
     * 回應之後重新核對，同一個交易把階段改成 `staging`；日誌不是這台裝置的時，**同時**把 `device_id` 改成目前裝置（伺服器剛確認這台是建立者；
     * 這是唯一允許改擁有者的地方）。呼叫端持鎖。
     */
    suspend fun resendLocked(binding: SyncBinding): Settled {
        check(hooks.holdsCycleLock()) { "A transition is only started again under the sync cycle lock" }
        return guarded {
            binding.verify(context, tokens, journal)
            val row = journal.load(binding.transitionId.orEmpty())?.takeIf { it.open && it.stage == TransitionStage.Starting }
                ?: return@guarded Settled.Ignored
            if (row.to != NONE && keyStore.loadPending(row.serverUrl, row.userId, row.id)?.also { SodiumPrimitives.destroy(it.amk) }?.epoch != row.toEpoch) {
                // The key of this change is gone: it can never be committed. Dropped (and the server told, by the caller, outside the lock).
                return@guarded discardLocked(binding, E2eeAbortReason.KeyLost, definitelyNotCommitted = true)
            }
            val request = WireStartRequest(row.id, row.to, row.fromEpoch, row.keyring)
            try {
                requests.sendOnce(binding, timings.lockedRequestMillis) { api.startTransition(binding.serverUrl, it, request) }
            } catch (failure: SyncApiException) {
                return@guarded startFailed(binding, failure)
            } catch (signal: TransitionSignal) {
                return@guarded when (signal) {
                    is TransitionSignal.Paused -> Settled.Phase(E2eeTransitionPhase.Paused(signal.reason))
                    is TransitionSignal.SignedOut -> throw BindingLostException()
                    else -> Settled.Phase(E2eeTransitionPhase.Paused(E2eePauseReason.Network))
                }
            }
            binding.verify(context, tokens, journal)
            val resent = binding.copy(ownerDeviceId = binding.deviceId)
            journal.update(binding) { it.copy(stage = TransitionStage.Staging, deviceId = binding.deviceId) } ?: throw BindingLostException()
            publish(E2eeTransitionPhase.Staging(row.to))
            Settled.Resent(resent)
        }
    }

    /** 重送失敗：結果不明（暫時性）就暫停，要求近期驗證就等使用者，其他確定的拒絕丟棄（沒有東西成立過）。 */
    private suspend fun startFailed(binding: SyncBinding, failure: SyncApiException): Settled = when {
        failure.isTransient || failure.status in HTTP_SUCCESS -> paused()
        failure is ReauthRequiredException -> Settled.Phase(E2eeTransitionPhase.Paused(E2eePauseReason.ReauthRequired))
        else -> discardLocked(binding, E2eeAbortReason.Refused, definitelyNotCommitted = true)
    }

    // ---- 孤兒金鑰（§11.14.5(b)） -------------------------------------------------------------------

    /**
     * 讀到**同帳號（已通過身分核對）的權威狀態 [status]** 之後、在同一把鎖內處理沒有未結束日誌列的 pending 金鑰。啟動時不刪任何 pending 金鑰
     * （冷啟動時記憶體裡的 keyring 是空的，任何以它為準的判定都不可靠）：
     *  - `P.epoch == S.epoch`、S 有 keyring、`check(P) == S.keyring.check`：沒有使用中的 ⇒ 提升（舊版已提交的轉換）；已有 ⇒ 刪除。
     *  - 其他 `P.epoch ≤ S.epoch`：刪除。
     *  - `P.epoch > S.epoch`、伺服器仍在暫存它：保留；伺服器沒有這個轉換：刪除（它從沒提交，以後也不會）。
     * 加密帳號沒有 keyring 時什麼都不刪。回傳有沒有提升金鑰（呼叫端要重算狀態）。
     */
    suspend fun forgetOrphans(serverUrl: String, userId: String, status: WireE2eeStatus): Boolean {
        if (status.encryption != NONE && status.keyring == null) return false
        val known = journal.knownIds()
        var promoted = false
        keyStore.pendingEpochs(serverUrl, userId).forEach { (id, epoch) ->
            val orphan = known[id].let { it == null || it == TransitionStage.Done }
            if (orphan && orphanAction(serverUrl, userId, id, epoch, status).also { it.perform(keyStore, serverUrl, userId, id) } == OrphanAction.Promote) promoted = true
        }
        return promoted
    }

    private enum class OrphanAction {
        Keep, Discard, Promote;

        suspend fun perform(keyStore: E2eeKeyStore, url: String, userId: String, id: String) {
            when (this) {
                Keep -> Unit
                Discard -> keyStore.discardPending(url, userId, id)
                Promote -> keyStore.adoptPending(url, userId, id)
            }
        }
    }

    private suspend fun orphanAction(url: String, userId: String, id: String, epoch: Long, status: WireE2eeStatus): OrphanAction = when {
        epoch == status.epoch && status.keyring != null -> when {
            !pendingMatches(url, userId, id, status) -> OrphanAction.Discard
            hasActiveKeyAt(url, userId, epoch) -> OrphanAction.Discard
            else -> OrphanAction.Promote
        }
        epoch <= status.epoch -> OrphanAction.Discard
        status.transition?.id == id -> OrphanAction.Keep
        else -> OrphanAction.Discard
    }

    private suspend fun pendingMatches(url: String, userId: String, id: String, status: WireE2eeStatus): Boolean {
        SodiumPrimitives.initialize()
        val keyring = status.keyring
        val pending = keyring?.let { keyStore.loadPending(url, userId, id) } ?: return false
        try {
            return E2ee.check(pending.amk, userId, keyring.epoch) == keyring.check
        } finally {
            SodiumPrimitives.destroy(pending.amk)
        }
    }

    private suspend fun hasActiveKeyAt(url: String, userId: String, epoch: Long): Boolean {
        val amk = keyStore.load(url, userId, epoch) ?: return false
        SodiumPrimitives.destroy(amk)
        return true
    }

    // ---- 判定的材料 -----------------------------------------------------------------------------

    /**
     * 這個狀態是這個轉換提交的結果嗎：目標有加密時 keyring 的 `check` 要等於新金鑰（pending，或已採用的使用中金鑰）算出的值；
     * 目標是 `none` 時，要有伺服器的提交證據，或 `lastResetEpoch` 說最近一次重設早於這個 epoch。
     */
    private suspend fun matches(row: TransitionRow, status: WireE2eeStatus, byServer: Boolean): Boolean {
        val notReset = status.lastResetEpoch?.let { it < row.toEpoch } == true
        return when {
            row.to == NONE -> status.encryption == NONE && (byServer || notReset)
            else -> expectedCheck(row)?.let { status.encryption == row.to && status.keyring?.check == it } == true
        }
    }

    private suspend fun expectedCheck(row: TransitionRow): String? {
        SodiumPrimitives.initialize()
        val pending = keyStore.loadPending(row.serverUrl, row.userId, row.id)?.takeIf { it.epoch == row.toEpoch }
        val amk = pending?.amk ?: keyStore.load(row.serverUrl, row.userId, row.toEpoch) ?: return null
        try {
            return E2ee.check(amk, row.userId, row.toEpoch)
        } finally {
            SodiumPrimitives.destroy(amk)
        }
    }

    private suspend fun hasActiveKey(row: TransitionRow): Boolean = hasActiveKeyAt(row.serverUrl, row.userId, row.toEpoch)

    /** 鎖內讀 `GET /me/e2ee`（綁這個身分，單次請求），回應後再核對；讀不到回 null。 */
    private suspend fun readStatus(binding: SyncBinding): WireE2eeStatus? {
        val status = try {
            requests.sendOnce(binding, timings.lockedRequestMillis) { api.e2eeStatus(binding.serverUrl, it) }
        } catch (failure: SyncApiException) {
            Log.debug("Sync") { "Reading the account state to settle the encryption change failed (${failure.status})" }
            null
        } catch (_: TransitionSignal.SignedOut) {
            throw BindingLostException()
        } catch (signal: TransitionSignal) {
            Log.debug("Sync") { "Reading the account state to settle the encryption change stopped ($signal)" }
            null
        }
        binding.verify(context, tokens, journal)
        return status
    }

    private fun paused(): Settled = Settled.Phase(E2eeTransitionPhase.Paused(E2eePauseReason.Network))

    private inline fun guarded(block: () -> Settled): Settled = try {
        block()
    } catch (_: BindingLostException) {
        Settled.Ignored
    }

    private companion object {
        const val NONE = "none"
        val HTTP_SUCCESS = 200..299
        val DISCARDABLE = setOf(
            TransitionStage.Starting, TransitionStage.Staging, TransitionStage.NeedsDecision, TransitionStage.Aborting, TransitionStage.Committing,
        )
    }
}
