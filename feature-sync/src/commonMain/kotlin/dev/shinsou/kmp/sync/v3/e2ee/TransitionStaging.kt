package dev.shinsou.kmp.sync.v3.e2ee

import dev.shinsou.kmp.sync.v3.SyncApi
import dev.shinsou.kmp.sync.v3.SyncBinding
import dev.shinsou.kmp.sync.v3.SyncV3Context
import dev.shinsou.kmp.sync.v3.SyncApiException
import dev.shinsou.kmp.sync.v3.SyncSessionTokens
import dev.shinsou.kmp.sync.v3.SyncWireJson
import dev.shinsou.kmp.sync.v3.WireE2eeStatus
import dev.shinsou.kmp.sync.v3.WireRecord
import dev.shinsou.kmp.sync.v3.WireStageRequest
import dev.shinsou.kmp.sync.v3.WireStageResult
import dev.shinsou.kmp.sync.v3.WireStagedRecord
import dev.shinsou.kmp.sync.v3.WireTransitionResult
import dev.shinsou.kmp.sync.v3.WireWork
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout

// 暫存轉換的「暫存」階段（ADR §11.3 的步驟 5）：讀來源、轉換、上傳，以及綁定登入身分的請求與它的失敗分類。
// 狀態機（開始、提交、收尾、恢復）在 [E2eeTransitionRunner]；這裡只丟出 [TransitionSignal]，由它決定最後階段。

/** 讓一次工作停下來的訊號：由 [E2eeTransitionRunner] 轉成最後階段並做本機的收尾。 */
internal sealed class TransitionSignal : Exception() {
    /** `transition_closed`：[state] 是 `committed`（回應遺失，收尾）、`aborted` 或 `expired`。 */
    class Closed(val state: String?) : TransitionSignal()

    /** 404：轉換不存在（過了保存期、被重設刪除，或從沒建立）。 */
    class Gone : TransitionSignal()

    /** 帳號的加密狀態在轉換期間變了（`epoch_conflict`）。 */
    class AccountChanged : TransitionSignal()

    /** 暫存區滿了（`staging_quota`）。 */
    class QuotaFull : TransitionSignal()

    /** 登入身分換了或已登出：不碰任何東西。 */
    class SignedOut : TransitionSignal()

    /** 使用者要求中止（日誌的 `abort_requested`）：這個工作停下來，由中止的流程收尾。 */
    class AbortRequested : TransitionSignal()

    class Paused(val reason: E2eePauseReason) : TransitionSignal()

    /** 伺服器其實已經提交了這個轉換。 */
    class Committed(val result: WireTransitionResult?) : TransitionSignal()
}

/** 使用者還沒決定的一項（[serverRejected]：是伺服器拒絕的，同意後整筆改送 `omit`）。 */
internal class Rejection(val item: E2eeRejectedItem, val seq: Long, val serverRejected: Boolean, val required: OmissionScope)

/** 一次工作（[E2eeTransitionRunner.run]）的狀態：金鑰與轉換器只活在這次工作裡；同意與帳本在日誌（[TransitionJournal]）。 */
internal class TransitionRun(
    /** 整個工作沿用的身分（[SyncBinding.transitionId] 一定有值）。 */
    val binding: SyncBinding,
    /** 工作開始時的日誌列：目標（[TransitionRow.to]）、下一輪暫存是否用 `pending=false`（`fullPass`）與補傳已經花掉的輪數（持久，D2）。 */
    row: TransitionRow,
    val builder: StagedRecordBuilder,
    val ciphers: List<SyncCipher>,
    /** 使用者已同意的省略（持久），依來源鍵；以來源版本核對才適用。 */
    val consents: Map<Pair<String, String>, StoredConsent>,
) {
    val to: String = row.to

    /** 下一輪暫存用 `pending=false`（省略數與伺服器的不符，持久在日誌的 `full_pass`）。 */
    var fullPass: Boolean = row.fullPass
    val rejected = LinkedHashMap<Pair<String, String>, Rejection>()

    /** 二分預算用完、還沒定位的紀錄（持久）：下一輪單獨成批、各自有完整的二分預算。 */
    val deferred = HashMap<Pair<String, String>, DeferredRow>()
    var progress: E2eeTransitionProgress? = null

    /** 補傳的輪數：逐筆 stale 的重掃與提交的 `transition_incomplete` 共用同一個額度（[MAX_SUPPLEMENT_ROUNDS]）。 */
    var rounds = row.roundsSpent
    val url: String get() = binding.serverUrl
    val id: String get() = binding.transitionId.orEmpty()

    /** 還有補傳額度嗎。 */
    val hasRound: Boolean get() = rounds < MAX_SUPPLEMENT_ROUNDS

    /** 花掉一輪補傳；額度用完就停下來（可稍後再試）。 */
    fun spendRound() {
        if (++rounds > MAX_SUPPLEMENT_ROUNDS) throw TransitionSignal.Paused(E2eePauseReason.OtherDevicesBusy)
    }
}

/** D2：其他裝置在暫存期間寫入時，最多補傳這麼多輪。 */
internal const val MAX_SUPPLEMENT_ROUNDS = 5

/** M12：一次頂層上傳被整個拒絕時，二分定位最多再送這麼多個請求；用完的部分不判定，下一輪（排除已定位的）再試。 */
internal const val MAX_SPLIT_REQUESTS = 48

/**
 * 送一個綁定登入身分的請求（[TransitionRun.binding]）：每個請求前後都重驗，回應回來時身分已換就丟棄。暫時性的失敗（網路、5xx、限流）退避重試；
 * 其他會讓轉換停止的情況轉成 [TransitionSignal]；只有呼叫端自己要處理的（`transition_incomplete` 等）原樣丟出。
 */
internal class TransitionRequests(
    private val context: SyncV3Context,
    private val tokens: SyncSessionTokens,
    private val journal: TransitionJournal,
    private val wait: suspend (Long) -> Unit,
) {
    suspend fun <T> send(run: TransitionRun, block: suspend (String) -> T): T = send(run.binding, block)

    /**
     * 同步週期鎖內用的單次請求（ADR-0015 §11.14.8）：不重試、不等待，[timeoutMillis] 逾時視為暫時性失敗。暫時性的失敗（網路、5xx、含 503、逾時）
     * 與其他 [verdict] 一樣轉成訊號，但不退避；放開鎖之後由呼叫端在鎖外重試。
     */
    suspend fun <T> sendOnce(binding: SyncBinding, timeoutMillis: Long, block: suspend (String) -> T): T {
        ensureCurrent(binding)
        val failure = try {
            val answer = withTimeout(timeoutMillis) { tokens.authed(binding.generation, block) }
            ensureCurrent(binding)
            return answer
        } catch (failure: SyncApiException) {
            failure
        } catch (_: TimeoutCancellationException) {
            SyncApiException(0, "network", "The request did not answer within $timeoutMillis ms")
        }
        ensureCurrent(binding)
        throw verdict(failure, Int.MAX_VALUE) ?: failure
    }

    suspend fun <T> send(binding: SyncBinding, block: suspend (String) -> T): T {
        var attempt = 0
        while (true) {
            ensureCurrent(binding)
            val failure = try {
                val answer = tokens.authed(binding.generation, block)
                // An answer that arrives after another sign-in took over is not for this account: dropped.
                ensureCurrent(binding)
                return answer
            } catch (failure: SyncApiException) {
                failure
            }
            ensureCurrent(binding)
            attempt++
            verdict(failure, attempt)?.let { throw it }
            wait(backoff(failure, attempt))
        }
    }

    private fun ensureCurrent(binding: SyncBinding) {
        if (!binding.isCurrent(context, tokens, journal)) throw TransitionSignal.SignedOut()
    }

    /** null：重試；否則是要丟出去的東西。 */
    private fun verdict(failure: SyncApiException, attempt: Int): Throwable? = when {
        failure.isTransient -> if (attempt > MAX_TRANSIENT) TransitionSignal.Paused(E2eePauseReason.Network) else null
        failure.isUnauthorized -> TransitionSignal.Paused(E2eePauseReason.SignedOut)
        // A 2xx answer that cannot be read: the request may well have been applied, so the outcome is read again later.
        failure.status in HTTP_SUCCESS -> TransitionSignal.Paused(E2eePauseReason.Network)
        failure is TransitionClosedException -> TransitionSignal.Closed(failure.state)
        failure.status == HTTP_NOT_FOUND -> TransitionSignal.Gone()
        failure is EpochConflictException -> TransitionSignal.AccountChanged()
        failure is StagingQuotaException -> TransitionSignal.QuotaFull()
        failure is ReauthRequiredException -> TransitionSignal.Paused(E2eePauseReason.ReauthRequired)
        else -> failure
    }

    private fun backoff(failure: SyncApiException, attempt: Int): Long {
        val hinted = failure.retryAfterSeconds?.let { it * MILLIS_PER_SECOND }
        return (hinted ?: (BACKOFF_BASE_MILLIS shl (attempt - 1))).coerceAtMost(BACKOFF_MAX_MILLIS)
    }

    private companion object {
        const val MAX_TRANSIENT = 4
        const val HTTP_NOT_FOUND = 404
        val HTTP_SUCCESS = 200..299
        const val MILLIS_PER_SECOND = 1_000L
        const val BACKOFF_BASE_MILLIS = 500L
        const val BACKOFF_MAX_MILLIS = 30_000L
    }
}

/**
 * 讀來源（`pending=true`：還沒有最新暫存紀錄的）、轉換、上傳，直到一整輪沒有 `stale`／`source_missing`。伺服器的暫存區本身就是進度。
 * 無法照原樣搬過去、又還沒獲得同意的紀錄不送，收集在 [TransitionRun.rejected]。省略的意圖在每個頂層上傳之前、逐筆結果在回應之後都寫進日誌
 * （ADR §11.13.3）：被中斷的批次由 [settleIntents] 重傳那幾筆。
 */
@Suppress("LongParameterList") // The API, the bound requests, the journal, the timings, the progress sink and the repository gate.
internal class TransitionStager(
    private val api: SyncApi,
    private val requests: TransitionRequests,
    private val journal: TransitionJournal,
    private val timings: TransitionTimings,
    private val publish: (SyncBinding, E2eeTransitionPhase) -> Unit,
    /**
     * Which of the repository addresses may be in what goes up (https, pinned, a public address: docs/architecture/0017), judged on the plaintext
     * and asked again right before every HTTP attempt of a staged upload, whatever the encryption of the target.
     */
    private val repositoriesMayLeave: suspend (Set<String>) -> Set<String>,
) {
    /**
     * 一筆要上傳的暫存紀錄與它的來源；[scope] 是這筆成功暫存之後帳上的省略（null：沒有省略）；[addresses] 是它帶上去的套件庫網址
     * （建置時閘門放行的；每次送出前再問一次）。
     */
    private class Staged(
        val source: WireRecord,
        val record: WireStagedRecord,
        val works: List<WireWork>,
        val localKey: String?,
        val scope: OmissionScope? = null,
        val auto: Boolean = false,
        val addresses: Set<String> = emptySet(),
    )

    /** The gate refused, right before an attempt, an address [moved] carry: they are not sent with it. */
    private class AddressesMoved(val moved: Set<Staged>) : Exception("A repository address may no longer leave the device")

    /** 一輪的結果：是否有 `stale`／`source_missing`（要再來一輪），以及走過的來源鍵。 */
    private class Pass(val again: Boolean, val visited: Set<Pair<String, String>>)

    /** 暫存完成了嗎：`true`＝全部都暫存了，`false`＝還有要使用者決定的（[TransitionRun.rejected]）。 */
    suspend fun stage(run: TransitionRun): Boolean {
        var again = pass(run, pendingOnly = !run.fullPass, only = null).again
        run.fullPass = false
        while (again) {
            // The allowance is used up: what was already located (the user can decide on it now, and what they decide is kept) goes first;
            // only when there is none does the change pause for the other devices (§11.14, item 9).
            if (!run.hasRound && run.rejected.isNotEmpty()) return false
            run.spendRound()
            if (!journal.spendRound(run.binding).let { it != null }) throw TransitionSignal.SignedOut()
            again = pass(run, pendingOnly = true, only = null).again
        }
        return run.rejected.isEmpty()
    }

    /**
     * 上一次工作被結束時還沒落帳的批次（日誌裡的意圖）：從頭翻一遍來源，只處理鍵在意圖裡的那幾筆（用已存的同意重建、重傳，冪等），
     * 結果照常落帳；翻完仍未決的（來源已不存在）刪除。
     */
    suspend fun settleIntents(run: TransitionRun) {
        val intents = journal.unresolvedIntents(run.id).mapTo(HashSet()) { it.kind to it.key }
        if (intents.isEmpty()) return
        // Part A of a commit may be long, but not without end: a source of millions of records that cannot be read through in time pauses.
        val deadline = TimeSource.Monotonic.markNow() + timings.settleIntentsBudgetMillis.milliseconds
        val visited = pass(run, pendingOnly = false, only = intents, deadline = deadline).visited
        val orphaned = intents - visited
        if (orphaned.isNotEmpty() && !journal.dropIntents(run.binding, orphaned)) throw TransitionSignal.SignedOut()
    }

    /** 從頭讀一輪來源（[only]：只處理這些鍵）。 */
    private suspend fun pass(
        run: TransitionRun,
        pendingOnly: Boolean,
        only: Set<Pair<String, String>>?,
        deadline: kotlin.time.TimeMark? = null,
    ): Pass {
        var again = false
        var after = 0L
        var more = true
        val seen = HashSet<Pair<String, String>>()
        val visited = HashSet<Pair<String, String>>()
        while (more) {
            checkNotAborting(run, deadline)
            val page = requests.send(run) { api.transitionSource(run.url, it, run.id, after, pendingOnly) }
            val records = page.records.filter { only == null || (it.kind to it.key) in only }
            records.mapTo(visited) { it.kind to it.key }
            again = stageRecords(run, records, seen) || again
            // A server that says there is more without moving on would loop forever.
            if (page.hasMore && page.nextAfter <= after) throw TransitionSignal.Paused(E2eePauseReason.Network)
            after = page.nextAfter
            more = page.hasMore
        }
        if (only == null) dropGoneRejections(run, seen)
        return Pass(again, visited)
    }

    /** A located rejection of a record that is not in the source any more is gone with it. */
    private fun dropGoneRejections(run: TransitionRun, seen: Set<Pair<String, String>>) {
        val gone = run.rejected.keys.filterNot { it in seen }
        if (gone.isNotEmpty()) {
            run.rejected.keys.removeAll(gone.toSet())
            if (!journal.deleteRejections(run.binding, gone)) throw TransitionSignal.SignedOut()
        }
    }

    /** Stops the work when the user asked to abort, or when the time of this part ([deadline]) is used up. */
    private fun checkNotAborting(run: TransitionRun, deadline: kotlin.time.TimeMark? = null) {
        if (journal.abortRequested(run.id)) throw TransitionSignal.AbortRequested()
        if (deadline != null && deadline.hasPassedNow()) throw TransitionSignal.Paused(E2eePauseReason.Network)
    }

    private suspend fun stageRecords(run: TransitionRun, records: List<WireRecord>, seen: MutableSet<Pair<String, String>>): Boolean {
        // The addresses the page would carry are judged first, all at once and outside any transaction (the gate may wait on DNS and take locks).
        val named = records.flatMapTo(HashSet()) { run.builder.addressesOf(it) }
        val allowed = if (named.isEmpty()) emptySet() else repositoriesMayLeave(named)
        val ready = try {
            records.mapNotNull { prepare(run, it, seen, allowed::contains) }
        } finally {
            run.builder.forgetOpened()
        }
        // What an earlier round could not locate goes on its own (each such batch has the whole bisection budget); the rest as usual.
        val (retrying, fresh) = ready.partition { run.deferred[it.source.kind to it.source.key]?.sourceSeq == it.source.seq }
        var again = false
        for (chunk in chunks(retrying) + chunks(fresh)) {
            val results = uploadChunk(run, chunk)
            results.forEachIndexed { index, result -> again = settle(run, chunk[index], result, seen) || again }
        }
        return again
    }

    /** 這一筆要上傳什麼；null＝這一筆這一輪不送（還在等使用者，或需要使用者同意）。 */
    private fun prepare(run: TransitionRun, source: WireRecord, seen: MutableSet<Pair<String, String>>, mayLeave: (String) -> Boolean): Staged? {
        val key = source.kind to source.key
        val consent = run.consents[key]?.takeIf { it.sourceSeq == source.seq }
        val waiting = run.rejected[key]?.takeIf { it.serverRejected && it.seq == source.seq }
        // A located rejection is for one version of the source: a changed record is tried again.
        if (waiting == null && run.rejected[key]?.serverRejected == true) journal.deleteRejections(run.binding, listOf(key))
        return when {
            consent?.serverRejected == true -> Staged(source, StagedRecordBuilder.omission(source), emptyList(), consent.localKey, OmissionScope.Whole)
            waiting != null -> null.also { seen += key } // refused by the server, still waiting for the user
            else -> build(run, source, key, consent?.scope, seen, mayLeave)
        }
    }

    @Suppress("LongParameterList") // The source, its key, the user's consent, the round's seen set and the repository gate.
    private fun build(
        run: TransitionRun,
        source: WireRecord,
        key: Pair<String, String>,
        consent: OmissionScope?,
        seen: MutableSet<Pair<String, String>>,
        mayLeave: (String) -> Boolean,
    ): Staged? {
        run.rejected.remove(key)
        return when (val built = run.builder.build(source, consent, mayLeave)) {
            is StagedBuild.Ready -> Staged(source, built.record, built.works, built.localKey, addresses = built.addresses)
            is StagedBuild.ReadyOmittingFields ->
                Staged(source, built.record, built.works, built.localKey, OmissionScope.fields(built.fields), addresses = built.addresses)
            is StagedBuild.Omitted -> Staged(source, built.record, emptyList(), built.localKey, OmissionScope.Whole, built.auto)
            is StagedBuild.NeedsConsent -> {
                run.rejected[key] = Rejection(built.item, source.seq, serverRejected = false, required = built.required)
                seen += key
                null
            }
        }
    }

    /** 一筆上傳結果：回傳是否要再來一輪（`stale`、`source_missing`、尚未定位）。 */
    private fun settle(run: TransitionRun, staged: Staged, result: WireStageResult, seen: MutableSet<Pair<String, String>>): Boolean {
        val outcome = result.result
        if (outcome.startsWith(REJECTED)) reject(run, staged, outcome.removePrefix(REJECTED), seen)
        trackDeferred(run, staged, outcome == DEFERRED)
        return when {
            outcome == STAGED || outcome == OMITTED || outcome.startsWith(REJECTED) -> false
            outcome == STALE || outcome == SOURCE_MISSING || outcome == DEFERRED -> true
            else -> throw TransitionSignal.Paused(E2eePauseReason.Network)
        }
    }

    /** What the bisection could not locate (the budget ran out) is kept per source version; a record that went through is not deferred any more. */
    private fun trackDeferred(run: TransitionRun, staged: Staged, deferred: Boolean) {
        val key = staged.source.kind to staged.source.key
        val kept = if (deferred) {
            val attempts = (run.deferred[key]?.attempts ?: 0) + 1
            run.deferred[key] = DeferredRow(staged.source.seq, attempts)
            journal.putDeferred(run.binding, key.first, key.second, staged.source.seq, attempts)
        } else {
            run.deferred.remove(key) == null || journal.deleteDeferred(run.binding, listOf(key))
        }
        if (!kept) throw TransitionSignal.SignedOut()
    }

    /** 伺服器拒絕了這一筆：同意的話整筆省略（它能保留的欄位不是問題所在），所以項目不帶欄位。 */
    private fun reject(run: TransitionRun, staged: Staged, code: String, seen: MutableSet<Pair<String, String>>) {
        val key = staged.source.kind to staged.source.key
        val reason = if (code == TOO_LARGE) E2eeRejectionReason.TooLarge else E2eeRejectionReason.Rejected
        val item = E2eeRejectedItem(staged.source.kind, staged.source.key, reason, emptyList(), staged.localKey, code)
        run.rejected[key] = Rejection(item, staged.source.seq, serverRejected = true, required = OmissionScope.Whole)
        run.deferred.remove(key)
        // Located: kept, so a pause or a restart does not make the bisecting start over (§11.14.9).
        val stored = StoredRejection(item.kind, item.key, staged.source.seq, reason.name, code, staged.localKey)
        if (!journal.putRejection(run.binding, stored)) throw TransitionSignal.SignedOut()
        seen += key
    }

    /** 一次上傳最多 500 筆紀錄與約 3 MB（伺服器上限 4 MiB）。 */
    private fun chunks(items: List<Staged>): List<List<Staged>> {
        val out = ArrayList<List<Staged>>()
        val current = ArrayList<Staged>()
        var chars = 0
        for (item in items) {
            val size = SyncWireJson.encodeToString(WireStagedRecord.serializer(), item.record).length
            if (current.isNotEmpty() && (current.size >= STAGE_RECORDS || chars + size > STAGE_CHARS)) {
                out += current.toList()
                current.clear()
                chars = 0
            }
            current += item
            chars += size
        }
        if (current.isNotEmpty()) out += current.toList()
        return out
    }

    /** 一個頂層批次：意圖先落帳，上傳（必要時二分），逐筆結果再落帳。 */
    private suspend fun uploadChunk(run: TransitionRun, chunk: List<Staged>): List<WireStageResult> {
        checkNotAborting(run)
        val intents = chunk.map { OmissionIntent(it.source.kind, it.source.key, it.source.seq, it.scope, it.auto, it.localKey) }
        if (!journal.writeIntents(run.binding, intents)) throw TransitionSignal.SignedOut()
        val results = upload(run, chunk, SplitBudget())
        val settlements = chunk.mapIndexed { index, staged -> StageSettlement(staged.source.kind, staged.source.key, results[index].result) }
        if (!journal.settleResults(run.binding, settlements)) throw TransitionSignal.SignedOut()
        return results
    }

    /** 一次頂層上傳的二分預算（M12）。 */
    private class SplitBudget {
        var requests = 0
        val exhausted: Boolean get() = requests >= MAX_SPLIT_REQUESTS
    }

    @Suppress("ReturnCount") // Answered, refused as a whole (split), or stopped by the gate (sent without what it refused).
    private suspend fun upload(run: TransitionRun, chunk: List<Staged>, budget: SplitBudget): List<WireStageResult> {
        val works = LinkedHashMap<String, WireWork>()
        chunk.forEach { staged -> staged.works.forEach { if (it.hash !in works) works[it.hash] = it } }
        val body = WireStageRequest(works.values.toList(), chunk.map { it.record })
        val named = chunk.flatMapTo(HashSet()) { it.addresses }
        val response = try {
            requests.send(run) { token ->
                // Every attempt (a retry after a 401 or a network failure, each half of a split) asks the gate again on the plaintext first.
                if (named.isNotEmpty()) {
                    val allowed = repositoriesMayLeave(named)
                    val moved = chunk.filterTo(HashSet()) { !allowed.containsAll(it.addresses) }
                    if (moved.isNotEmpty()) throw AddressesMoved(moved)
                }
                api.stageRecords(run.url, token, run.id, body)
            }
        } catch (expected: SyncApiException) {
            return splitUpload(run, chunk, expected, budget)
        } catch (gate: AddressesMoved) {
            return withoutMoved(run, chunk, gate.moved, budget)
        }
        if (response.results.size != chunk.size) {
            throw SyncApiException(HTTP_OK, "bad_response", "The server answered a different number of staged records than sent")
        }
        run.progress = response.progress.toProgress()
        publish(run.binding, E2eeTransitionPhase.Staging(run.to, run.progress))
        return response.results
    }

    /**
     * What the gate refused right before an attempt is not sent: those records are `deferred` (built again, and judged again, by the next round,
     * where an address that still may not leave is taken out or asks the user), and the rest goes on its own.
     */
    private suspend fun withoutMoved(run: TransitionRun, chunk: List<Staged>, moved: Set<Staged>, budget: SplitBudget): List<WireStageResult> {
        val rest = chunk.filterNot { it in moved }
        val sent = if (rest.isEmpty()) emptyList() else upload(run, rest, budget)
        var next = 0
        return chunk.map { staged -> if (staged in moved) WireStageResult(staged.source.kind, staged.source.key, DEFERRED) else sent[next++] }
    }

    /** Writes down what a part of a bisected upload has settled: the ones that went through and the located culprits (by the source version). */
    private fun persistFound(run: TransitionRun, part: List<Staged>, results: List<WireStageResult>) {
        val settlements = part.mapIndexed { index, staged -> StageSettlement(staged.source.kind, staged.source.key, results[index].result) }
        if (!journal.settleResults(run.binding, settlements)) throw TransitionSignal.SignedOut()
        part.forEachIndexed { index, staged ->
            val outcome = results[index].result
            if (outcome.startsWith(REJECTED)) {
                val code = outcome.removePrefix(REJECTED)
                val reason = if (code == TOO_LARGE) E2eeRejectionReason.TooLarge else E2eeRejectionReason.Rejected
                val stored = StoredRejection(staged.source.kind, staged.source.key, staged.source.seq, reason.name, code, staged.localKey)
                if (!journal.putRejection(run.binding, stored)) throw TransitionSignal.SignedOut()
            }
        }
    }

    /**
     * The whole request was refused: over 4 MiB (multi-byte text) or a descriptor the server does not take (422). Half and half until
     * the culprit is alone; it is then refused on its own (too large, or an invalid work) and goes to the user. Never retried as is.
     * The halving has a request budget ([MAX_SPLIT_REQUESTS]): what it has not located by then is not judged (`deferred`: it is read
     * again next round, without the culprits found so far) rather than put in front of the user as if it had been refused.
     */
    private suspend fun splitUpload(run: TransitionRun, chunk: List<Staged>, cause: SyncApiException, budget: SplitBudget): List<WireStageResult> {
        if (cause.status != HTTP_TOO_LARGE && cause.status != HTTP_UNPROCESSABLE) throw cause
        return when {
            chunk.size == 1 -> {
                val only = chunk.single().record.source
                listOf(WireStageResult(only.kind, only.key, REJECTED + if (cause.status == HTTP_TOO_LARGE) TOO_LARGE else INVALID_WORK))
            }
            budget.exhausted -> chunk.map { WireStageResult(it.source.kind, it.source.key, DEFERRED) }
            else -> {
                budget.requests += 2
                val half = chunk.size / 2
                val left = chunk.subList(0, half)
                val first = upload(run, left, budget)
                // What the first half found is kept now: a refusal or a rate limit in the second half must not lose it (§11.14, item 8).
                persistFound(run, left, first)
                first + upload(run, chunk.subList(half, chunk.size), budget)
            }
        }
    }

    private companion object {
        const val STAGED = "staged"
        const val OMITTED = "omitted"
        const val STALE = "stale"
        const val SOURCE_MISSING = "source_missing"
        const val DEFERRED = "deferred"
        const val REJECTED = "rejected:"
        const val TOO_LARGE = "too_large"
        const val INVALID_WORK = "invalid_work"
        const val HTTP_TOO_LARGE = 413
        const val HTTP_UNPROCESSABLE = 422
        const val STAGE_RECORDS = 500
        const val STAGE_CHARS = 3_000_000
        const val HTTP_OK = 200
    }
}
