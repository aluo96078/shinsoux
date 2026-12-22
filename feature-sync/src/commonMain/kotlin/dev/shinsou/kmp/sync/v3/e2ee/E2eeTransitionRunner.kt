package dev.shinsou.kmp.sync.v3.e2ee

import dev.shinsou.kmp.concurrent.runCatchingCancellable
import dev.shinsou.kmp.crypto.SodiumPrimitives
import dev.shinsou.kmp.logging.Log
import dev.shinsou.kmp.sync.v3.BindingLostException
import dev.shinsou.kmp.sync.v3.EpochObservation
import dev.shinsou.kmp.sync.v3.OwnCommit
import dev.shinsou.kmp.sync.v3.SyncApiException
import dev.shinsou.kmp.sync.v3.SyncBinding
import dev.shinsou.kmp.sync.v3.SyncSessionTokens
import dev.shinsou.kmp.sync.v3.SyncV3Context
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.META_DEVICE_ID
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.META_SERVER_URL
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.META_USER_ID
import dev.shinsou.kmp.sync.v3.WireE2eeStatus
import dev.shinsou.kmp.sync.v3.WireStartRequest
import dev.shinsou.kmp.sync.v3.WireTransition
import dev.shinsou.kmp.sync.v3.WireTransitionProgress
import dev.shinsou.kmp.sync.v3.WireTransitionResult
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.Volatile

/** [E2eeTransitionRunner] 需要的時限，以及對帳與重讀狀態這兩個來自 [E2eeManager] 的動作（都在同步週期鎖內呼叫）。 */
internal class RunnerLinks(
    val timings: TransitionTimings,
    /** 請求並執行對帳義務（[E2eeManager.reconcileTo]）。 */
    val reconcile: suspend (Long, List<EpochObservation>, OwnCommit?) -> Unit,
    /** 只把對帳義務（含這台裝置自己的提交）寫下來，不執行（[SyncReconciler.request]；在呼叫端的交易內）。 */
    val protect: (Long, List<EpochObservation>, OwnCommit) -> Unit,
    /** 以一般路徑重讀帳號狀態。 */
    val refreshLocked: suspend () -> Unit,
)

/**
 * 暫存提交轉換的執行者（ADR-0015 §11.5、§11.13）：開始、暫存的驅動、提交、中止與恢復。暫存（讀來源、轉換、上傳）在 [TransitionStager]，
 * 收尾與 404 判定在 [TransitionSettler]。轉換的進度在伺服器的暫存區；這裡持久化在日誌（[TransitionJournal]：編號、方向、階段、同意、省略帳本），
 * 新金鑰在 [E2eeKeyStore] 的 pending。
 *
 * 暫存階段**不持有同步週期鎖**，所以這台裝置照常以舊 epoch 同步；提交與收尾持有鎖（[E2eeHooks.withCycleLock]）。
 * 整個工作綁一個 [SyncBinding]（最初在鎖內取得，傳到底）：登出或換帳號時工作停止，什麼都不寫，不會用到別的帳號的權杖。
 */
@Suppress("LongParameterList") // The parts of one manager, wired once.
internal class E2eeTransitionRunner(
    private val context: SyncV3Context,
    private val tokens: SyncSessionTokens,
    private val keyStore: E2eeKeyStore,
    private val hooks: E2eeHooks,
    val journal: TransitionJournal,
    pin: E2eeLevelPin,
    links: RunnerLinks,
) {
    private val store = context.store
    private val api = context.api
    private val timings = links.timings
    private val requests = TransitionRequests(context, tokens, journal, hooks::pause)
    private val stager = TransitionStager(api, requests, journal, timings, ::publishFor) { urls -> hooks.repositoriesMayLeave(urls) }
    private val settler = TransitionSettler(
        context, tokens, keyStore, journal, hooks,
        SettlerDeps(pin, requests, timings, SettlerEffects(::publish, links.reconcile, links.protect, links.refreshLocked)),
    )

    private val mutablePhase = MutableStateFlow<E2eeTransitionPhase>(E2eeTransitionPhase.Idle)
    val phase: StateFlow<E2eeTransitionPhase> = mutablePhase.asStateFlow()

    private val mutablePending = MutableStateFlow<String?>(null)

    /** 這台裝置還沒結束的轉換的編號（沒有時為 null）：記憶體裡的鏡像，UI 可以直接觀察，不必讀資料庫。 */
    val pendingId: StateFlow<String?> = mutablePending.asStateFlow()

    /** 同一時間只有一個工作在跑。 */
    private val driving = Mutex()

    /** 目前在跑的工作的身分：只有它還是這個身分時，結局才發布成可見階段（換帳號之後的延遲結局不會蓋掉新帳號的畫面）。 */
    @Volatile private var current: SyncBinding? = null

    /** 正在等使用者決定的項目（[resolve]）。 */
    @Volatile private var decision: Decision? = null

    private class Decision(val binding: SyncBinding, val rejections: List<Rejection>)

    private sealed interface Commit {
        data class Done(val phase: E2eeTransitionPhase) : Commit
        data object Incomplete : Commit

        /** 伺服器暫存區的省略數和日誌帳本的不同：全部重新暫存。 */
        data object Mismatch : Commit

        /** 鎖內發現 A 段的結果已過時（又有未落帳的意圖、帳本變了）：回 A 段，不消耗額度。 */
        data object Retry : Commit

        /** 提交可能已經送出但沒有確定的回應（暫時性失敗、逾時）：日誌留在 `committing`，放開鎖退避後回 A 段，A 段的查詢會說明有沒有提交。 */
        data object Unknown : Commit

        /** 鎖內的預算（[TransitionTimings.commitLockBudgetMillis]）用完：結果不明，日誌留在 `committing`，由恢復收尾。 */
        data object BudgetExhausted : Commit
    }

    // ---- 持久化的狀態 -----------------------------------------------------------------------------

    private fun account(): Pair<String, String>? = store.meta(META_SERVER_URL)?.let { url -> store.meta(META_USER_ID)?.let { url to it } }

    /** 目前帳號未結束的轉換。 */
    fun openRow(): TransitionRow? = account()?.let { (url, user) -> journal.openFor(url, user) }

    /** 把日誌讀進 [pendingId]（啟動、換帳號時一次；讀資料庫，不能在 UI 執行緒）。 */
    fun refreshPending() {
        mutablePending.value = openRow()?.id
    }

    /** 重新啟動：依日誌設定可見階段，不連線（§11.13.10）。日誌屬於先前的登入（另一個裝置列）時是 [E2eePauseReason.DeviceChanged]。 */
    fun restoreFromJournal() {
        refreshPending()
        val row = account()?.let { (url, user) -> journal.latestFor(url, user) } ?: return
        val foreign = row.deviceId != store.meta(META_DEVICE_ID)
        mutablePhase.value = when (row.stage) {
            TransitionStage.Starting, TransitionStage.Staging, TransitionStage.NeedsDecision, TransitionStage.Committing ->
                if (foreign) E2eeTransitionPhase.Paused(E2eePauseReason.DeviceChanged) else if (row.stage == TransitionStage.Committing) E2eeTransitionPhase.Committing else E2eeTransitionPhase.Paused(E2eePauseReason.Interrupted)
            TransitionStage.Committed, TransitionStage.Rebasing -> E2eeTransitionPhase.Committing
            TransitionStage.Aborting -> E2eeTransitionPhase.Aborting
            TransitionStage.Done -> doneRowPhase(row)
        }
    }

    private fun doneRowPhase(row: TransitionRow): E2eeTransitionPhase = when (row.outcome) {
        TransitionJournal.FINALIZED -> E2eeTransitionPhase.Finalized(row.summary ?: E2eeTransitionSummary(0, 0, 0))
        TransitionJournal.SUPERSEDED -> E2eeTransitionPhase.Aborted(E2eeAbortReason.Superseded)
        else -> E2eeTransitionPhase.Idle
    }

    private fun setPhase(phase: E2eeTransitionPhase): E2eeTransitionPhase {
        mutablePhase.value = phase
        return phase
    }

    /**
     * 工作自己的階段（暫存、提交、結局）只在這個工作的身分還是目前的登入時才發布：換帳號之後延遲到達的進度不會出現在新帳號的畫面。
     * 回傳 [phase] 本身。
     */
    private fun publishFor(binding: SyncBinding, phase: E2eeTransitionPhase): E2eeTransitionPhase {
        if (binding.isCurrent(context, tokens)) mutablePhase.value = phase
        return phase
    }

    private fun publish(phase: E2eeTransitionPhase) {
        mutablePhase.value = phase
    }

    /** 登出或換帳號：忘掉記憶體裡的一切（本機持久化的部分由登出清掉，或留給同帳號重新登入接續）。 */
    fun reset() {
        decision = null
        current = null
        mutablePending.value = null
        mutablePhase.value = E2eeTransitionPhase.Idle
    }

    /** UI 看過結果（完成、中止）之後回到閒置，已結束的日誌列刪除。 */
    fun acknowledge() {
        val phase = mutablePhase.value
        if (phase is E2eeTransitionPhase.Finalized || phase is E2eeTransitionPhase.Aborted) {
            account()?.let { (url, user) -> journal.latestFor(url, user)?.let { journal.acknowledge(it.id) } }
            mutablePhase.value = E2eeTransitionPhase.Idle
        }
    }

    /** 義務完成之後（[E2eeManager] 執行對帳）：這台裝置自己的轉換若已在同一個交易內結束，可見階段跟著完成。 */
    fun refreshVisiblePhase() {
        refreshPending()
        if (mutablePhase.value != E2eeTransitionPhase.Committing) return
        val row = account()?.let { (url, user) -> journal.latestFor(url, user) } ?: return
        if (row.stage == TransitionStage.Done && row.outcome == TransitionJournal.FINALIZED) {
            mutablePhase.value = E2eeTransitionPhase.Finalized(row.summary ?: E2eeTransitionSummary(0, 0, 0))
        }
    }

    /** 登入之後（同帳號重新登入，記憶體已重設）：日誌屬於先前的登入時，可見階段是 [E2eePauseReason.DeviceChanged]。 */
    fun refreshAfterSignIn() {
        refreshPending()
        val row = openRow() ?: return
        if (row.deviceId != store.meta(META_DEVICE_ID) && row.stage in OWNER_ONLY_STAGES) {
            mutablePhase.value = E2eeTransitionPhase.Paused(E2eePauseReason.DeviceChanged)
        }
    }

    /** 這個狀態讀取之後（鎖內）的結算：`committing` 的列。回傳有沒有改變帳號的狀態。 */
    suspend fun settleCommittingLocked(status: WireE2eeStatus, generation: Long): Boolean =
        settler.settleCommittingLocked(status, generation).also { refreshPending() }

    /** [status] 的降級是這台裝置送出的轉換造成的（[TransitionSettler.coversDowngrade]）。 */
    suspend fun coversDowngrade(status: WireE2eeStatus): Boolean = settler.coversDowngrade(status)

    /** 孤兒 pending 金鑰：鎖內、讀到同帳號的權威狀態之後處理（§11.14.5(b)）。回傳有沒有提升金鑰。 */
    suspend fun forgetOrphans(serverUrl: String, userId: String, status: WireE2eeStatus): Boolean = settler.forgetOrphans(serverUrl, userId, status)

    /** 重設已清掉伺服器上的一切（含轉換）：以日誌列自己的編號丟棄本機的部分（鎖內）。 */
    suspend fun onReset(serverUrl: String, userId: String) {
        journal.idsFor(serverUrl, userId).forEach { id ->
            keyStore.discardPending(serverUrl, userId, id)
            journal.discardById(id)
        }
        decision = null
        mutablePending.value = null
        mutablePhase.value = E2eeTransitionPhase.Idle
    }

    // ---- 開始 ---------------------------------------------------------------------------------

    /**
     * **呼叫端持有同步週期鎖。** 先把新金鑰存進安全儲存、日誌列（`starting`）寫下，再送 `POST /transitions`（單次請求，[TransitionTimings.lockedRequestMillis]）：
     * 回應遺失、程式被結束時，同一個編號可以查詢結果（e2ee.md §10.3.8）。結果不明（網路、5xx）時保留，並把例外丟給呼叫端；確定被拒絕（4xx）時丟掉剛存的東西，
     * 狀態回到原樣。[plan] 的編號已有日誌列時視為重送（冪等）。回傳整個工作沿用的身分。
     */
    suspend fun beginLocked(plan: TransitionPlan): SyncBinding {
        check(hooks.holdsCycleLock()) { "A transition is only started under the sync cycle lock" }
        val binding = plan.binding.forTransition(plan.id)
        binding.verify(context, tokens)
        val existing = journal.load(plan.id)
        val open = journal.openFor(binding.serverUrl, binding.userId)
        if (open != null && open.id != plan.id) {
            throw E2eeStateException(E2eeState.Unknown, "Another encryption change is already in progress on this device")
        }
        setPhase(E2eeTransitionPhase.Starting)
        val row = existing ?: record(plan, binding)
        mutablePending.value = row.id
        var settled = false
        try {
            val request = WireStartRequest(row.id, row.to, row.fromEpoch, row.keyring)
            requestOnce(binding) { api.startTransition(binding.serverUrl, it, request) }
            settled = true
        } catch (failure: SyncApiException) {
            settled = true
            startFailed(binding, failure, discard = existing == null)
        } finally {
            // Cancelled on the way: the start may or may not have happened; it is resumed (or aborted) later.
            if (!settled) publishFor(binding, E2eeTransitionPhase.Paused(E2eePauseReason.Interrupted))
        }
        // The answer may have arrived after another sign-in took over: nothing is written for an account that is not this one's.
        journal.setStage(binding, TransitionStage.Staging) ?: throw BindingLostException()
        setPhase(E2eeTransitionPhase.Staging(row.to))
        return binding
    }

    /** 送一次請求（不重試，有時限），回應之後核對身分；換了就丟棄。 */
    private suspend fun <T> requestOnce(binding: SyncBinding, block: suspend (String) -> T): T {
        val answer = try {
            withTimeout(timings.lockedRequestMillis) { tokens.authed(binding.generation, block) }
        } catch (_: TimeoutCancellationException) {
            throw SyncApiException(0, "network", "The request did not answer within ${timings.lockedRequestMillis} ms")
        }
        binding.verify(context, tokens)
        return answer
    }

    private suspend fun record(plan: TransitionPlan, binding: SyncBinding): TransitionRow {
        plan.amk?.let { keyStore.savePending(binding.serverUrl, binding.userId, plan.id, plan.toEpoch, it) }
        var inserted = false
        try {
            return journal.insertStarting(plan, binding).also { inserted = true }
        } finally {
            // The key was saved first (a start the server never saw has nothing but a key behind it): without a row it is not kept.
            if (!inserted) keyStore.discardPending(binding.serverUrl, binding.userId, plan.id)
        }
    }

    /** 開始失敗：結果不明就保留（可以繼續或放棄），確定沒成立就丟掉這次存下的東西（在鎖內核對後）。 */
    private suspend fun startFailed(binding: SyncBinding, failure: SyncApiException, discard: Boolean): Nothing {
        val reauth = failure is ReauthRequiredException
        // Transient, or a 2xx answer that cannot be read: the start may well have happened, so the key and the id are kept.
        when {
            failure.isTransient || failure.status in HTTP_SUCCESS -> publishFor(binding, E2eeTransitionPhase.Paused(E2eePauseReason.Network))
            reauth && !discard -> publishFor(binding, E2eeTransitionPhase.Paused(E2eePauseReason.ReauthRequired))
            else -> {
                settler.discardLocked(binding, E2eeAbortReason.Refused, definitelyNotCommitted = true)
                refreshPending()
                // A start that needed re-authentication never happened: the caller asks again with the same enrollment.
                publishFor(binding, if (reauth) E2eeTransitionPhase.Idle else E2eeTransitionPhase.Aborted(E2eeAbortReason.Refused))
            }
        }
        throw failure
    }

    // ---- 執行 ---------------------------------------------------------------------------------

    /** [beginLocked] 之後（不持有鎖）：暫存、提交、收尾。回傳停下來的階段：完成、需要使用者決定、中止或暫停。 */
    suspend fun run(binding: SyncBinding): E2eeTransitionPhase = drive(binding)

    /** 一個重送開始之後的新身分（擁有者已是目前裝置）：這一輪結束後以它接著暫存（[Settled.Resent]）。 */
    @Volatile private var nextBinding: SyncBinding? = null

    private suspend fun drive(binding: SyncBinding): E2eeTransitionPhase {
        var next = binding
        while (true) {
            nextBinding = null
            val phase = driveOnce(next)
            next = nextBinding ?: return phase
        }
    }

    private suspend fun driveOnce(binding: SyncBinding): E2eeTransitionPhase {
        if (!driving.tryLock()) throw E2eeStateException(E2eeState.Unknown, "An encryption change is already running")
        var run: TransitionRun? = null
        var stopped = false
        return try {
            // A sign-in may have taken over between the start (under the lock) and now: then there is nothing to drive and nothing to show.
            binding.verify(context, tokens, journal)
            current = binding
            if (!binding.ownsTransition) {
                // Another sign-in's transition: this one cannot upload or commit it (the server only takes the creating device).
                stopped = true
                return publishFor(binding, E2eeTransitionPhase.Paused(E2eePauseReason.DeviceChanged))
            }
            run = openRun(binding)
            (if (run == null) abortRemote(binding, E2eeAbortReason.KeyLost) else finish(runLoop(run))).also { stopped = true }
        } catch (signal: TransitionSignal) {
            stopped = true
            handle(binding, run?.progress, signal)
        } catch (_: BindingLostException) {
            // Another sign-in took over: nothing is written, nothing is cleaned up (the same account signing in again resumes from the journal).
            stopped = true
            lost(binding)
        } finally {
            // Cancelled (or failed unexpectedly) on the way: the server's staging area has the progress; it is resumed later.
            if (!stopped) publishFor(binding, E2eeTransitionPhase.Paused(E2eePauseReason.Interrupted, run?.progress))
            run?.ciphers?.forEach { it.close() }
            if (current == binding) current = null
            driving.unlock()
        }
    }

    private fun finish(phase: E2eeTransitionPhase): E2eeTransitionPhase {
        if (phase is E2eeTransitionPhase.Finalized) hooks.requestSync()
        return phase
    }

    /** 身分已換：只在這個身分還是目前的工作時才發布；換帳號之後的延遲結局不碰新帳號的畫面。 */
    private fun lost(binding: SyncBinding): E2eeTransitionPhase {
        // Another path (a sync cycle that read the account's state) may have finished this very change meanwhile: that is the outcome.
        (mutablePhase.value as? E2eeTransitionPhase.Finalized)?.let { return it }
        val phase = E2eeTransitionPhase.Aborted(E2eeAbortReason.SignedOut)
        val settledAlready = mutablePhase.value.let { it is E2eeTransitionPhase.Aborted || it is E2eeTransitionPhase.Finalized }
        if (current == binding && !settledAlready) setPhase(phase)
        return phase
    }

    private suspend fun openRun(binding: SyncBinding): TransitionRun? {
        SodiumPrimitives.initialize()
        val row = journal.load(binding.transitionId.orEmpty())?.takeIf { it.open } ?: throw BindingLostException()
        val from = E2eeMode.fromWire(row.from)
        val to = E2eeMode.fromWire(row.to)
        val old = from?.let { oldCipher(row, it) }
        val new = to?.let { newCipher(row, it) }
        val complete = (from == null || old != null) && (to == null || new != null)
        if (!complete) listOfNotNull(old, new).forEach { it.close() }
        val builder = StagedRecordBuilder(store, hooks.clocks, from, to, old, new)
        val consents = journal.consents(row.id).associateBy { it.kind to it.key }
        val run = TransitionRun(binding, row, builder, listOfNotNull(old, new), consents)
        // What an earlier run located (rejections) and could not locate yet (deferred) comes back as it was: pressing "continue" goes forward.
        journal.rejections(row.id).forEach { stored ->
            val reason = runCatching { E2eeRejectionReason.valueOf(stored.reason) }.getOrDefault(E2eeRejectionReason.Rejected)
            val item = E2eeRejectedItem(stored.kind, stored.key, reason, emptyList(), stored.localKey, stored.detail)
            run.rejected[stored.kind to stored.key] = Rejection(item, stored.sourceSeq, serverRejected = true, required = OmissionScope.Whole)
        }
        run.deferred.putAll(journal.deferred(row.id))
        return run.takeIf { complete }
    }

    private suspend fun oldCipher(row: TransitionRow, mode: E2eeMode): SyncCipher? {
        val amk = keyStore.load(row.serverUrl, row.userId, row.fromEpoch) ?: return null
        try {
            return SyncCipher(amk, row.userId, row.fromEpoch, mode)
        } finally {
            SodiumPrimitives.destroy(amk)
        }
    }

    private suspend fun newCipher(row: TransitionRow, mode: E2eeMode): SyncCipher? {
        val pending = keyStore.loadPending(row.serverUrl, row.userId, row.id)?.takeIf { it.epoch == row.toEpoch } ?: return null
        try {
            return SyncCipher(pending.amk, row.userId, row.toEpoch, mode)
        } finally {
            SodiumPrimitives.destroy(pending.amk)
        }
    }

    private suspend fun runLoop(run: TransitionRun): E2eeTransitionPhase {
        publishFor(run.binding, E2eeTransitionPhase.Staging(run.to, run.progress))
        // What an earlier run left unsettled (a batch that was in flight when the app stopped) is settled before anything else.
        stager.settleIntents(run)
        var finished: E2eeTransitionPhase? = null
        while (finished == null) {
            publishFor(run.binding, E2eeTransitionPhase.Staging(run.to, run.progress))
            val wasFull = run.fullPass
            val complete = stager.stage(run)
            if (wasFull) journal.update(run.binding) { it.copy(fullPass = false) }.orLost()
            finished = if (!complete) needsDecision(run) else commitRound(run)
        }
        return finished
    }

    /** One try at committing what was staged: the stopping phase, or null when staging has to go on (another round). */
    private suspend fun commitRound(run: TransitionRun): E2eeTransitionPhase? {
        publishFor(run.binding, E2eeTransitionPhase.Committing)
        val outcome = commitWithRetries(run)
        val stop = when (outcome) {
            is Commit.Done -> outcome.phase
            // Outside the lock the commit may have gone through: it is settled by what the server says, later.
            Commit.Unknown, Commit.BudgetExhausted -> publishFor(run.binding, E2eeTransitionPhase.Paused(E2eePauseReason.Network, run.progress))
            else -> null
        }
        if (stop == null) {
            if (outcome == Commit.Retry) {
                run.fullPass = false
            } else {
                // D2: other devices wrote while this one staged (or the omission counts did not add up): stage again, within the one
                // allowance of rounds the per-record rescans share (persisted: it survives a restart).
                run.spendRound()
                journal.spendRound(run.binding).orLost()
                run.fullPass = outcome == Commit.Mismatch
            }
            journal.update(run.binding) { it.copy(stage = TransitionStage.Staging, fullPass = run.fullPass) }.orLost()
        }
        return stop
    }

    /** [commit], and again (after a wait, outside the lock) while it had no clear answer, a few times. */
    private suspend fun commitWithRetries(run: TransitionRun): Commit {
        var unknown = 0
        var outcome = commit(run)
        while (outcome is Commit.Unknown && ++unknown <= MAX_COMMIT_RETRIES) {
            hooks.pause(COMMIT_BACKOFF_MILLIS shl (unknown - 1))
            outcome = commit(run)
        }
        return outcome
    }

    /** A write the journal refused (the row is gone, or the sign-in changed) stops the work without writing anything. */
    private fun TransitionRow?.orLost(): TransitionRow = this ?: throw TransitionSignal.SignedOut()

    private fun needsDecision(run: TransitionRun): E2eeTransitionPhase {
        val rejections = run.rejected.values.toList()
        journal.setStage(run.binding, TransitionStage.NeedsDecision).orLost()
        decision = Decision(run.binding, rejections)
        return publishFor(run.binding, E2eeTransitionPhase.NeedsDecision(E2eeRejectionReport(rejections.map { it.item })))
    }

    // ---- 工作的結局 -----------------------------------------------------------------------------

    /** 工作被 [TransitionSignal] 停下來：做本機的收尾，回傳最後階段。 */
    private suspend fun handle(binding: SyncBinding, progress: E2eeTransitionProgress?, signal: TransitionSignal): E2eeTransitionPhase = try {
        when (signal) {
            is TransitionSignal.Closed -> closed(binding, signal.state)
            is TransitionSignal.Gone -> settled(binding, settler.settleMissing(binding, MissingCause.Request), progress)
            is TransitionSignal.AccountChanged -> abortLocal(binding, E2eeAbortReason.AccountChanged)
            is TransitionSignal.QuotaFull -> abortRemote(binding, E2eeAbortReason.StagingFull)
            is TransitionSignal.SignedOut -> lost(binding)
            // The abort flow that set the flag owns what happens next; this work only stops.
            is TransitionSignal.AbortRequested -> mutablePhase.value
            is TransitionSignal.Paused -> publishFor(binding, E2eeTransitionPhase.Paused(signal.reason, progress))
            is TransitionSignal.Committed -> settled(binding, settler.finalize(binding, CommitEvidence(signal.result, byServer = true)), progress)
        }
    } catch (_: BindingLostException) {
        lost(binding)
    }

    /** [Settled] 變成階段：完成就要求一次一般同步；身分已換不發布；重送成功的接著以新身分暫存（[drive] 的迴圈）。 */
    private fun settled(binding: SyncBinding, outcome: Settled, progress: E2eeTransitionProgress?): E2eeTransitionPhase = when (outcome) {
        is Settled.Phase -> {
            if (outcome.phase !is E2eeTransitionPhase.Paused) decision = null
            refreshPending()
            if (outcome.phase is E2eeTransitionPhase.Finalized) hooks.requestSync()
            publishFor(binding, outcome.phase)
        }
        Settled.Ignored -> lost(binding)
        is Settled.Resent -> {
            nextBinding = outcome.binding
            publishFor(binding, E2eeTransitionPhase.Paused(E2eePauseReason.Interrupted, progress))
        }
    }

    /** `transition_closed`：已提交的轉換是回應遺失（收尾），其他是被中止或逾期（丟棄 pending 金鑰，舊資料不受影響）。 */
    private suspend fun closed(binding: SyncBinding, state: String?): E2eeTransitionPhase = when {
        state == COMMITTED -> settled(binding, settler.finalize(binding, CommitEvidence(null, byServer = true)), null)
        journal.abortRequested(binding.transitionId.orEmpty()) -> abortLocal(binding, E2eeAbortReason.UserAborted)
        state == EXPIRED -> abortLocal(binding, E2eeAbortReason.Expired)
        else -> abortLocal(binding, E2eeAbortReason.ClosedElsewhere)
    }

    // ---- 提交（A 段：鎖外；B 段：鎖內，有上限，ADR-0015 §11.14.8） ----------------------------------------

    /**
     * **A 段（不持鎖，可以很長）**：落帳還沒結算的意圖（整體有時限）、`GET /transitions/{id}`（重試與退避都在鎖外），依結果分流：
     * `committed` ⇒ 收尾；不是 `staging` ⇒ Closed；`pending > 0` ⇒ Incomplete；帳本與伺服器的省略數不符 ⇒ Mismatch。這段只寫以
     * transitionId＋generation＋擁有者限定、在交易內重驗的列。然後 **B 段**（[commitLocked]）。D3：提交不需要重新驗證。
     */
    private suspend fun commit(run: TransitionRun): Commit {
        run.binding.verify(context, tokens, journal)
        if (journal.abortRequested(run.id)) throw TransitionSignal.AbortRequested()
        stager.settleIntents(run)
        val transition = requests.send(run) { api.transition(run.url, it, run.id) }
        requireStaging(transition)
        val progress = transition.progress ?: WireTransitionProgress()
        run.progress = progress.toProgress()
        // What the user confirmed (and the tombstones dropped on their own) is what may be left out: the server's numbers must say the same.
        val ledger = journal.ledger(run.id)
        return when {
            progress.pending > 0 -> Commit.Incomplete
            progress.omitted != ledger.omitted || progress.omittedFields != ledger.omittedFields -> Commit.Mismatch
            else -> commitLocked(run, ledger)
        }
    }

    /** The transition is still staging, else the signal for what it is (a commit whose answer was lost, or closed). */
    private fun requireStaging(transition: WireTransition) {
        when (transition.state) {
            STAGING -> Unit
            COMMITTED -> throw TransitionSignal.Committed(transition.result)
            else -> throw TransitionSignal.Closed(transition.state)
        }
    }

    /**
     * B 段：持鎖，整段最多 [TransitionTimings.commitLockBudgetMillis]。同步週期與登入最多被一次 B 段擋住。訊號（轉換已關閉、不存在…）在放開鎖之後才丟出，
     * 由 [handle] 在鎖外收尾（它們自己取鎖）。
     */
    private suspend fun commitLocked(run: TransitionRun, seen: Ledger): Commit {
        var signal: TransitionSignal? = null
        val result = hooks.withCycleLock {
            var outcome: Commit = Commit.BudgetExhausted
            withTimeoutOrNull(timings.commitLockBudgetMillis) {
                outcome = try {
                    commitUnderLock(run, seen)
                } catch (stop: TransitionSignal) {
                    signal = stop
                    Commit.Retry
                }
            }
            outcome
        }
        signal?.let { throw it }
        return result
    }

    @Suppress("ReturnCount", "ThrowsCount") // The one step that may send the commit: every check before it is its own way out.
    private suspend fun commitUnderLock(run: TransitionRun, seen: Ledger): Commit {
        val binding = run.binding
        // The lock may have been waited for across a sign-in change: nothing below belongs to the account now signed in.
        binding.verify(context, tokens, journal)
        check(binding.ownsTransition) { "Only the device that started a transition commits it" }
        val row = requireCommittable(run)
        // Read again from the database, not from what part A saw in memory.
        val ledger = journal.ledger(run.id)
        if (journal.unresolvedIntents(run.id).isNotEmpty() || ledger != seen) return Commit.Retry
        // The intent point: from here on the commit may have been sent (only ever written under the lock, §11.14.2(a)).
        journal.update(binding) { it.copy(stage = TransitionStage.Committing) }.orLost()
        val result = when (val sent = sendCommit(run, ledger)) {
            is Sent.Answer -> sent.result
            is Sent.Staging -> return sent.again
            Sent.NoAnswer -> return Commit.Unknown
        }
        // An answer that does not add up is not believed: the outcome is read again from the server.
        if (result.encryption != row.to || result.epoch != row.toEpoch) return Commit.Unknown
        // First, before any other request: the commit is on the books, so a prune never sees what it left out as the server's loss (§11.14.2(a)).
        journal.markCommitted(run.id, result, keepLocal = true)
        val settled = settler.finalizeLocked(binding, CommitEvidence(result, byServer = true))
        refreshPending()
        return if (settled is Settled.Phase) Commit.Done(settled.phase) else throw TransitionSignal.SignedOut()
    }

    /** The open row of this work, when it is still this work's to commit (not aborted, not done). */
    private fun requireCommittable(run: TransitionRun): TransitionRow {
        val row = journal.load(run.id)?.takeIf { it.open && (it.stage == TransitionStage.Staging || it.stage == TransitionStage.Committing) }
            ?: throw TransitionSignal.SignedOut()
        if (row.abortRequested) throw TransitionSignal.AbortRequested()
        return row
    }

    /** What the server said to the commit: an answer, "stage again" (a [Commit] to hand back), or no clear answer. */
    private sealed interface Sent {
        class Answer(val result: WireTransitionResult) : Sent

        class Staging(val again: Commit) : Sent

        data object NoAnswer : Sent
    }

    private suspend fun sendCommit(run: TransitionRun, ledger: Ledger): Sent = try {
        Sent.Answer(requests.sendOnce(run.binding, timings.lockedRequestMillis) { api.commitTransition(run.url, it, run.id, ledger.omitted, ledger.omittedFields) })
    } catch (incomplete: TransitionIncompleteException) {
        Log.debug("Sync") { "Committing the encryption change: ${incomplete.missing} missing, ${incomplete.stale} stale; staging again" }
        journal.update(run.binding) { it.copy(stage = TransitionStage.Staging) }
        Sent.Staging(Commit.Incomplete)
    } catch (mismatch: OmittedMismatchException) {
        Log.debug("Sync") { "Committing the encryption change: the omission counts moved (${mismatch.omitted}); staging again" }
        journal.update(run.binding) { it.copy(stage = TransitionStage.Staging) }
        Sent.Staging(Commit.Incomplete)
    } catch (unknown: SyncApiException) {
        // A refusal the server did not give a name (or an answer that cannot be read): the commit may have gone through.
        Log.debug("Sync") { "Committing the encryption change had no clear answer (${unknown.status}); the next look at the server says" }
        Sent.NoAnswer
    } catch (paused: TransitionSignal.Paused) {
        if (paused.reason == E2eePauseReason.Network) Sent.NoAnswer else throw paused
    }

    // ---- 決定、放棄、恢復 -----------------------------------------------------------------------

    /**
     * NeedsDecision 之後：[omit] 為 true 時省略清單上的內容並繼續（使用者看過數量與清單才會呼叫），false 時放棄轉換。
     * 同意（型別化：整筆或精確的欄位集合，絕不擴大）先持久化，之後重啟也不會再問；對帳時也據此保留使用者選擇省略的本機紀錄。
     */
    suspend fun resolve(omit: Boolean): E2eeTransitionPhase {
        val pending = decision ?: throw E2eeStateException(E2eeState.Unknown, "There is nothing to decide")
        if (!omit) {
            abort(pending.binding.transitionId.orEmpty())
            return mutablePhase.value
        }
        // The consent is for exactly what the user saw: this transition, this record, this source version, this scope.
        val consents = pending.rejections.map { rejection ->
            val item = rejection.item
            val reason = if (rejection.serverRejected) "${item.reason.name}:${item.detail.orEmpty()}" else item.reason.name
            StoredConsent(item.kind, item.key, rejection.seq, rejection.required, reason, item.localKey)
        }
        if (!journal.writeConsents(pending.binding, consents)) throw E2eeStateException(E2eeState.Unknown, "The encryption change is gone")
        decision = null
        // The user's answer gives the supplementary rounds a new allowance; what was located is kept, so each time goes forward.
        journal.resetRounds(pending.binding)
        return drive(pending.binding)
    }

    /**
     * 任何一台裝置都能中止（D8，不需要重新驗證）；中止不會遺失資料。日誌裡有這個轉換（不論擁有者是不是目前的裝置）時，先在鎖內設旗標（`aborting`；
     * `committing` 只設旗標），再以目前的 session 送 `DELETE`；結果依 §11.13.8：`204` 在鎖內丟棄、`409 committed` 收尾、`404` 先讀帳號狀態與 `check`
     * 再決定（M9）、其他失敗留在 `aborting`。
     */
    suspend fun abort(id: String) {
        val own = hooks.withCycleLock { ownBinding(id)?.also { journal.requestAbort(it) } }
        if (own == null) return abortForeign(id)
        if (!driving.isLocked) publishFor(own, E2eeTransitionPhase.Aborting)
        sendAbort(own)
    }

    /** 日誌裡有這個轉換時，在鎖內取它的身分（擁有者是日誌列原來的裝置）。 */
    private fun ownBinding(id: String): SyncBinding? {
        val row = journal.load(id)?.takeIf { it.open && account()?.let { (url, user) -> it.serverUrl == url && it.userId == user } == true }
        return row?.let { SyncBinding.capture(context, tokens).copy(transitionId = it.id, ownerDeviceId = it.deviceId) }
    }

    private suspend fun abortForeign(id: String) {
        try {
            tokens.withSession { url, token -> api.abortTransition(url, token, id) }
        } catch (failure: SyncApiException) {
            // Already gone (404) is as good as aborted; anything else is the caller's to see.
            if (failure.status != HTTP_NOT_FOUND) throw failure
        }
    }

    private suspend fun sendAbort(binding: SyncBinding) {
        val phase = try {
            requests.send(binding) { api.abortTransition(binding.serverUrl, it, binding.transitionId.orEmpty()) }
            abortFinished(binding)
        } catch (signal: TransitionSignal) {
            afterAbortSignal(binding, signal)
        } catch (_: BindingLostException) {
            lost(binding)
        }
        // Everything else was published where it was decided; a failed request leaves the row in `aborting` and the phase paused.
        if (phase is E2eeTransitionPhase.Paused) publishFor(binding, phase)
    }

    /** `409 committed` 收尾；`404`（30 天後清除）先讀帳號狀態與 check 再決定（M9）；其他失敗留在 `aborting`，`resume()` 會再送。 */
    private suspend fun afterAbortSignal(binding: SyncBinding, signal: TransitionSignal): E2eeTransitionPhase = when {
        signal is TransitionSignal.Closed && signal.state == COMMITTED ->
            settled(binding, settler.finalize(binding, CommitEvidence(null, byServer = true)), null)
        signal is TransitionSignal.Gone || signal is TransitionSignal.Closed ->
            settled(binding, settler.settleMissing(binding, MissingCause.Abort), null)
        signal is TransitionSignal.SignedOut -> lost(binding)
        else -> E2eeTransitionPhase.Paused(E2eePauseReason.Network)
    }

    /** `204`：伺服器已經沒有這個轉換。鎖內核對身分再丟棄本機的部分。 */
    private suspend fun abortFinished(binding: SyncBinding): E2eeTransitionPhase = abortLocal(binding, E2eeAbortReason.UserAborted)

    /**
     * 恢復（重新啟動、使用者按「繼續」）：在鎖內取日誌列與身分，依階段決定下一步（ADR §11.13.10）。沒有未完成的轉換回傳 null。
     * 只有查詢本身失敗（網路）時保持原樣並回報暫停。
     */
    suspend fun resume(): E2eeTransitionPhase? {
        val binding = if (driving.isLocked) null else hooks.withCycleLock { resumeBinding() }
        return when {
            driving.isLocked -> mutablePhase.value
            binding == null -> null
            else -> try {
                resumeFrom(binding)
            } catch (_: BindingLostException) {
                lost(binding)
            }
        }
    }

    /**
     * 鎖內：未結束的日誌列與它的身分。**不寫任何東西**：日誌的 `device_id` 永遠是原擁有者（§11.14.6）；這次登入的裝置列不同時，
     * [SyncBinding.ownsTransition] 為 false。
     */
    private fun resumeBinding(): SyncBinding? {
        val row = openRow() ?: return null
        refreshPending()
        return SyncBinding.capture(context, tokens).copy(transitionId = row.id, ownerDeviceId = row.deviceId)
    }

    private suspend fun resumeFrom(binding: SyncBinding): E2eeTransitionPhase? {
        val row = journal.load(binding.transitionId.orEmpty())?.takeIf { it.open } ?: return null
        // "Continue" gives the supplementary rounds a new allowance; what was located and what was staged is kept, so each time goes forward.
        if (row.roundsSpent > 0 && binding.ownsTransition) journal.resetRounds(binding)
        return when (row.stage) {
            TransitionStage.Rebasing -> {
                // Nothing to ask the server: the state is written, the next cycle reconciles with this transition's own commit as evidence.
                hooks.requestSync()
                publishFor(binding, E2eeTransitionPhase.Committing)
            }
            TransitionStage.Committed -> settled(binding, settler.finalize(binding, CommitEvidence(row.result, byServer = true)), null)
            TransitionStage.Aborting -> {
                sendAbort(binding)
                mutablePhase.value
            }
            else -> queryAndContinue(binding, row)
        }
    }

    private suspend fun queryAndContinue(binding: SyncBinding, row: TransitionRow): E2eeTransitionPhase {
        val answer = try {
            requestOnce(binding) { api.transition(binding.serverUrl, it, row.id) }
        } catch (failure: SyncApiException) {
            failure
        }
        // The answer may have been waited for across a sign-in change: it is not for the account now signed in, and nothing is written.
        binding.verify(context, tokens, journal)
        return when {
            answer is SyncApiException && answer.status == HTTP_NOT_FOUND -> resumeMissing(binding)
            answer is SyncApiException -> publishFor(binding, E2eeTransitionPhase.Paused(E2eePauseReason.Network))
            binding.ownsTransition -> resumeWith(binding, row, answer as WireTransition)
            else -> resumeForeignOwner(binding, answer as WireTransition)
        }
    }

    private suspend fun resumeWith(binding: SyncBinding, row: TransitionRow, transition: WireTransition): E2eeTransitionPhase = when (transition.state) {
        STAGING -> {
            if (row.stage == TransitionStage.Starting) journal.setStage(binding, TransitionStage.Staging) ?: throw BindingLostException()
            drive(binding)
        }
        COMMITTED -> settled(binding, settler.finalize(binding, CommitEvidence(transition.result, byServer = true)), null)
        EXPIRED -> abortLocal(binding, E2eeAbortReason.Expired)
        else -> abortLocal(binding, E2eeAbortReason.ClosedElsewhere)
    }

    /**
     * 日誌屬於先前的登入（另一個裝置列，§11.14.6）：這次登入不上傳也不提交，只做伺服器對任何裝置開放的事。已提交的收尾（pending 金鑰是這台的，
     * 可以採用）；還在暫存的是 `Paused(DeviceChanged)`，UI 只提供「中止」；已關閉的丟棄。
     */
    private suspend fun resumeForeignOwner(binding: SyncBinding, transition: WireTransition): E2eeTransitionPhase = when (transition.state) {
        COMMITTED -> settled(binding, settler.finalize(binding, CommitEvidence(transition.result, byServer = true)), null)
        STAGING -> publishFor(binding, E2eeTransitionPhase.Paused(E2eePauseReason.DeviceChanged))
        EXPIRED -> abortLocal(binding, E2eeAbortReason.Expired)
        else -> abortLocal(binding, E2eeAbortReason.ClosedElsewhere)
    }

    /** 查詢回 404：開始的回應遺失時伺服器可能從沒建立；否則看帳號狀態的 check 有沒有提交（§11.13.8）。重送在 [TransitionSettler.settleMissing] 的鎖內完成。 */
    private suspend fun resumeMissing(binding: SyncBinding): E2eeTransitionPhase = when (val outcome = settler.settleMissing(binding, MissingCause.Resume)) {
        is Settled.Resent -> drive(outcome.binding)
        else -> settled(binding, outcome, null)
    }

    // ---- 中止 ---------------------------------------------------------------------------------

    /** 轉換已經不存在或不能繼續：在鎖內核對身分後丟掉本機的 pending 金鑰與日誌列（舊資料沒被動過，沒有東西要還原）；只刪這一個轉換。 */
    private suspend fun abortLocal(binding: SyncBinding, reason: E2eeAbortReason, definitelyNotCommitted: Boolean = true): E2eeTransitionPhase {
        val settledPhase = hooks.withCycleLock { settler.discardLocked(binding, reason, definitelyNotCommitted) }
        refreshPending()
        // A late answer (another sign-in took over) found nothing to discard and shows nothing.
        if (settledPhase !is Settled.Phase) return lost(binding)
        decision = null
        return publishFor(binding, E2eeTransitionPhase.Aborted(reason))
    }

    /** 放棄並通知伺服器刪除暫存區：失敗也沒關係（逾期後伺服器會清掉），但沒有確定刪除時，`committing` 的列保守地建立只留本機列。 */
    private suspend fun abortRemote(binding: SyncBinding, reason: E2eeAbortReason): E2eeTransitionPhase {
        val deleted = runCatchingCancellable { tokens.authed(binding.generation) { api.abortTransition(binding.serverUrl, it, binding.transitionId.orEmpty()) } }
            .onFailure { Log.debug("Sync") { "Aborting the encryption change on the server failed; it expires by itself" } }
            .isSuccess
        return abortLocal(binding, reason, definitelyNotCommitted = deleted)
    }

    companion object {
        private const val STAGING = "staging"
        private const val COMMITTED = "committed"
        private const val EXPIRED = "expired"
        private const val HTTP_NOT_FOUND = 404
        private val HTTP_SUCCESS = 200..299
        private const val MAX_COMMIT_RETRIES = 4
        private const val COMMIT_BACKOFF_MILLIS = 500L
        private val OWNER_ONLY_STAGES = setOf(TransitionStage.Starting, TransitionStage.Staging, TransitionStage.NeedsDecision, TransitionStage.Committing)
    }
}
