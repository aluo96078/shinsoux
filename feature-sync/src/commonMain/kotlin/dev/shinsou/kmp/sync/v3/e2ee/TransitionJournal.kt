package dev.shinsou.kmp.sync.v3.e2ee

import dev.shinsou.kmp.sync.v3.LocalOnlyEntry
import dev.shinsou.kmp.sync.v3.SyncBinding
import dev.shinsou.kmp.sync.v3.SyncSessionTokens
import dev.shinsou.kmp.sync.v3.SyncV3Store
import dev.shinsou.kmp.sync.v3.SyncWireJson
import dev.shinsou.kmp.sync.v3.WireTransitionResult
import dev.shinsou.kmp.sync.v3.sql.Sync3_e2ee_omission
import dev.shinsou.kmp.sync.v3.sql.Sync3_e2ee_transition
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import dev.shinsou.kmp.crypto.e2ee.Keyring

/**
 * 轉換日誌的唯一存取者（ADR-0015 §11.13.2）：這台裝置發起的轉換、使用者的同意、省略帳本。取代舊的 meta `e2ee.transition`。
 *
 * 改變狀態的寫入都帶 [SyncBinding]：在**同一個 SQLite 交易內**確認 generation 沒變，而且日誌裡有這個轉換的未結束列、帳號部分相同，
 * 不符就什麼都不寫（回 null／false）。換帳號（`clearAll`）在交易內清表，所以「核對後才寫」不會和清除交錯。
 */
internal class TransitionJournal(
    private val store: SyncV3Store,
    private val tokens: SyncSessionTokens,
    private val nowMillis: () -> Long,
) {
    private val queries get() = store.journalQueries
    private val stringList = ListSerializer(String.serializer())

    // ---- 讀 -----------------------------------------------------------------------------------

    fun load(id: String): TransitionRow? = queries.transitionById(id).executeAsList().firstOrNull()?.toRow()

    /** 這個帳號未結束的轉換（沒有時為 null）。 */
    fun openFor(serverUrl: String, userId: String): TransitionRow? =
        queries.openTransition(serverUrl, userId).executeAsList().firstOrNull()?.toRow()

    /** 這個帳號最近的一筆（含已結束、UI 還沒看過結果的）。 */
    fun latestFor(serverUrl: String, userId: String): TransitionRow? =
        queries.latestTransition(serverUrl, userId).executeAsList().firstOrNull()?.toRow()

    /** 資料庫裡所有日誌列的編號與階段（孤兒金鑰判斷用）。 */
    fun knownIds(): Map<String, TransitionStage> = queries.anyTransitions { id, stage -> id to TransitionStage.of(stage) }.executeAsList().toMap()

    /**
     * 修剪的保護集合（§11.14.2(c)）：這個帳號**所有未結束日誌列**的帳本裡，已確認、整筆省略、非自動、有本機鍵的本機鍵。
     * `staging` 的列在伺服器的舊 epoch 仍然存在，本來就不會成為候選，一併納入沒有壞處。
     */
    fun protectedLocalKeys(serverUrl: String, userId: String): Set<Pair<String, String>> =
        queries.protectedLocalKeys(serverUrl, userId) { kind, localKey -> kind to localKey }.executeAsList().toSet()

    fun isOpen(id: String, binding: SyncBinding): Boolean = load(id)?.let { it.open && matches(it, binding) } == true

    fun consents(id: String): List<StoredConsent> = queries.consentsOf(id).executeAsList().mapNotNull { row ->
        val scope = OmissionScope.of(row.scope, decodeFields(row.fields_json)) ?: return@mapNotNull null
        StoredConsent(row.kind, row.key, row.source_seq, scope, row.reason, row.local_key)
    }

    fun omissions(id: String): List<OmissionRow> = queries.omissionsOf(id).executeAsList().map { it.toOmission() }

    /** 上傳前寫下、結果還沒落帳的意圖。 */
    fun unresolvedIntents(id: String): List<OmissionRow> = omissions(id).filterNot { it.confirmed }

    /** 帳本：已確認的省略。 */
    fun ledger(id: String): Ledger {
        val confirmed = omissions(id).filter { it.confirmed && it.scope != null }
        return Ledger(
            omitted = confirmed.count { it.scope is OmissionScope.Whole },
            omittedFields = confirmed.sumOf { it.scope?.fieldNames?.size ?: 0 },
            autoTombstones = confirmed.count { it.auto && it.scope is OmissionScope.Whole },
        )
    }

    // ---- 寫：開始與階段 -------------------------------------------------------------------------

    /** 開始之前寫下列（`starting`）。同一個帳號已有未結束的列時丟例外（唯一索引）。 */
    fun insertStarting(plan: TransitionPlan, binding: SyncBinding): TransitionRow {
        val row = TransitionRow(
            id = plan.id, serverUrl = binding.serverUrl, userId = binding.userId, deviceId = binding.deviceId,
            from = plan.from, to = plan.to, fromEpoch = plan.fromEpoch, toEpoch = plan.toEpoch, keyring = plan.keyring,
            pendingKey = plan.amk != null, stage = TransitionStage.Starting, abortRequested = false, fullPass = false,
            result = null, outcome = null, summary = null, createdAt = nowMillis(), updatedAt = nowMillis(),
        )
        store.transaction {
            check(tokens.currentGeneration == binding.generation) { "The sign-in changed" }
            save(row)
        }
        return row
    }

    /**
     * 讀出、改、寫回，全在一個交易內，而且只在 [binding] 還是這一列的主人時（帳號部分相同、列未結束、generation 沒變）。
     * 回傳新的列；不符時回 null，什麼都不寫。
     */
    fun update(binding: SyncBinding, change: (TransitionRow) -> TransitionRow): TransitionRow? = store.transaction {
        val id = binding.transitionId ?: return@transaction null
        val row = load(id)?.takeIf { it.open && matches(it, binding) && tokens.currentGeneration == binding.generation }
        row?.let { change(it).copy(updatedAt = nowMillis()).also(::save) }
    }

    /** [update]，只是不查 generation：在同步週期鎖內、身分已由呼叫端核對過的收尾步驟用。 */
    fun updateById(id: String, change: (TransitionRow) -> TransitionRow): TransitionRow? = store.transaction {
        load(id)?.let { change(it).copy(updatedAt = nowMillis()).also(::save) }
    }

    fun setStage(binding: SyncBinding, stage: TransitionStage): TransitionRow? = update(binding) { it.copy(stage = stage) }

    /**
     * 使用者要中止：階段改成 `aborting`，並設旗標（執行中的工作在每個批次之前、提交之前讀它並停下）。`committing` 只設旗標、不改階段
     * （提交可能已經送出，只能收尾，§11.14.2(a)）；`committed`、`rebasing` 不動。
     */
    fun requestAbort(binding: SyncBinding): TransitionRow? = update(binding) {
        when (it.stage) {
            TransitionStage.Committed, TransitionStage.Rebasing -> it
            TransitionStage.Committing -> it.copy(abortRequested = true)
            else -> it.copy(stage = TransitionStage.Aborting, abortRequested = true)
        }
    }

    fun abortRequested(id: String): Boolean = load(id)?.abortRequested == true

    // ---- 寫：同意、意圖與逐批結果 -----------------------------------------------------------------

    /**
     * 使用者同意：[items] 與階段（回到 `staging`）一個交易寫入。回傳 false 代表這個轉換已經不在（換了帳號、被丟棄）。
     */
    fun writeConsents(binding: SyncBinding, items: List<StoredConsent>): Boolean = store.transaction {
        val row = update(binding) { it.copy(stage = TransitionStage.Staging) } ?: return@transaction false
        items.forEach { c ->
            queries.putConsent(
                row.id, c.kind, c.key, c.sourceSeq, c.scope.wire, encodeFields(c.scope.fieldNames), c.reason, c.localKey, nowMillis(),
            ).value
            // The user's answer replaces what was located: the record goes as an omission from here on.
            queries.deleteRejection(row.id, c.kind, c.key).value
        }
        true
    }

    /**
     * 每個頂層批次上傳**之前**寫入：要省略的寫對應範圍；不省略、但表裡已有它的列（之前省略過）的寫 `none`；其他不寫。
     * 回傳 false：這個轉換已經不在，不要上傳。
     */
    fun writeIntents(binding: SyncBinding, intents: List<OmissionIntent>): Boolean = store.transaction {
        val row = update(binding) { it } ?: return@transaction false
        for (intent in intents) {
            val existing = queries.omissionOf(row.id, intent.kind, intent.key).executeAsList().firstOrNull()
            if (intent.scope == null && existing == null) continue
            queries.putOmission(
                row.id, intent.kind, intent.key, intent.sourceSeq, intent.scope?.wire ?: OmissionScope.NONE,
                encodeFields(intent.scope?.fieldNames.orEmpty()), if (intent.auto) 1L else 0L, intent.localKey, INTENT, nowMillis(),
            ).value
        }
        true
    }

    /**
     * 回應回來之後依逐筆結果落帳：`staged`／`omitted` ⇒ 省略的改成 `confirmed`，`none` 的刪除；`stale`／`source_missing` ⇒ 刪除這筆的意圖
     * （下一輪以新的 `seq` 重做）；`rejected:*` ⇒ 刪除意圖（項目進等待整筆同意的清單）。回傳 false：轉換已經不在。
     */
    fun settleResults(binding: SyncBinding, results: List<StageSettlement>): Boolean = store.transaction {
        val row = update(binding) { it } ?: return@transaction false
        for (result in results) {
            val existing = queries.omissionOf(row.id, result.kind, result.key).executeAsList().firstOrNull() ?: continue
            val accepted = result.result == STAGED || result.result == OMITTED
            when {
                accepted && existing.scope != OmissionScope.NONE -> queries.putOmission(
                    row.id, existing.kind, existing.key, existing.source_seq, existing.scope, existing.fields_json,
                    existing.auto, existing.local_key, CONFIRMED, nowMillis(),
                ).value
                else -> queries.deleteOmission(row.id, result.kind, result.key).value
            }
        }
        true
    }

    /** 來源已不存在的意圖：刪除。 */
    fun dropIntents(binding: SyncBinding, keys: Collection<Pair<String, String>>): Boolean = store.transaction {
        val row = update(binding) { it } ?: return@transaction false
        keys.forEach { (kind, key) -> queries.deleteOmission(row.id, kind, key).value }
        true
    }

    // ---- 已定位的拒絕與未定位的進度（第 9 項，§11.14.9） -----------------------------------------------

    /** 已定位的、伺服器拒絕的項目（依來源版本）：暫停、重啟之後不必重新二分。 */
    fun rejections(id: String): List<StoredRejection> = queries.rejectionsOf(id).executeAsList().map { row ->
        StoredRejection(row.kind, row.key, row.source_seq, row.reason, row.detail, row.local_key)
    }

    /** 二分預算用完、還沒定位的紀錄（依來源版本）；[attempts] 是試過的輪數。 */
    fun deferred(id: String): Map<Pair<String, String>, DeferredRow> = queries.deferredOf(id).executeAsList()
        .associate { (it.kind to it.key) to DeferredRow(it.source_seq, it.attempts.toInt()) }

    /** 寫入（在交易內重驗 generation、擁有者、列未結束）；回傳 false：這個轉換已經不在，不要再上傳。 */
    fun putRejection(binding: SyncBinding, rejection: StoredRejection): Boolean = store.transaction {
        val row = update(binding) { it } ?: return@transaction false
        queries.putRejection(
            row.id, rejection.kind, rejection.key, rejection.sourceSeq, OmissionScope.WHOLE, "[]", rejection.reason, rejection.detail,
            rejection.localKey, nowMillis(),
        ).value
        queries.deleteDeferred(row.id, rejection.kind, rejection.key).value
        true
    }

    fun deleteRejections(binding: SyncBinding, keys: Collection<Pair<String, String>>): Boolean = store.transaction {
        val row = update(binding) { it } ?: return@transaction false
        keys.forEach { (kind, key) -> queries.deleteRejection(row.id, kind, key).value }
        true
    }

    fun putDeferred(binding: SyncBinding, kind: String, key: String, sourceSeq: Long, attempts: Int): Boolean = store.transaction {
        val row = update(binding) { it } ?: return@transaction false
        queries.putDeferred(row.id, kind, key, sourceSeq, attempts.toLong(), nowMillis()).value
        true
    }

    fun deleteDeferred(binding: SyncBinding, keys: Collection<Pair<String, String>>): Boolean = store.transaction {
        val row = update(binding) { it } ?: return@transaction false
        keys.forEach { (kind, key) -> queries.deleteDeferred(row.id, kind, key).value }
        true
    }

    /** 「繼續」：補傳額度從頭算（已定位的拒絕與未定位的進度都留著，所以每次繼續都往前）。 */
    fun resetRounds(binding: SyncBinding): TransitionRow? = update(binding) { it.copy(roundsSpent = 0) }

    // ---- 寫：提交之後 -------------------------------------------------------------------------

    /**
     * 伺服器已提交：階段 `committed`、結果，以及（[keepLocal]）帳本裡同意整筆省略、找得到本機鍵的紀錄成為「只留本機」（§11.13.4）。
     * 在同步週期鎖內呼叫。
     */
    fun markCommitted(id: String, result: WireTransitionResult?, keepLocal: Boolean): TransitionRow? = store.transaction {
        val row = updateById(id) { current ->
            current.copy(stage = TransitionStage.Committed, result = result ?: current.result, abortRequested = false)
        } ?: return@transaction null
        if (keepLocal) keepOnThisDevice(row)
        row
    }

    /** 被更新的狀態取代（無法確定自己的轉換有沒有提交）：保守地建立只留本機列，列結束（`superseded`）。 */
    fun markSuperseded(id: String): TransitionRow? = store.transaction {
        val row = load(id) ?: return@transaction null
        keepOnThisDevice(row)
        markDone(id, SUPERSEDED, null)
    }

    /** 帳本裡同意整筆省略、找得到本機鍵的紀錄成為「只留本機」（§11.13.4）；在交易內、同步週期鎖內呼叫。 */
    internal fun keepOnThisDevice(row: TransitionRow) {
        omissions(row.id)
            .filter { it.confirmed && it.scope is OmissionScope.Whole && !it.auto && it.localKey != null }
            .forEach { store.addLocalOnly(LocalOnlyEntry(it.kind, it.localKey.orEmpty(), row.id, row.toEpoch, "omitted", nowMillis())) }
    }

    fun markRebasing(id: String): TransitionRow? = updateById(id) { it.copy(stage = TransitionStage.Rebasing) }

    /** 花掉一輪補傳額度並持久化（D2；第 9 項）。 */
    fun spendRound(binding: SyncBinding): TransitionRow? = update(binding) { it.copy(roundsSpent = it.roundsSpent + 1) }

    /**
     * 這台裝置自己提交的轉換的對帳完成（[ReconcileDue.ownCommit]）：`rebasing` 的列結束。在義務完成的交易內呼叫（§11.14.3），
     * 所以 `rebasing` 只會在義務還存在時出現。
     */
    fun finishOwn(due: dev.shinsou.kmp.sync.v3.ReconcileDue) {
        // Every commit the obligation covered (the account may have moved past its epoch meanwhile), and any `rebasing` row of this account at or
        // before the target: none stays behind to block the next change.
        val ids = (due.ownCommits + listOfNotNull(due.ownCommit)).map { it.transitionId }.toSet()
        val open = openFor(due.serverUrl, due.userId)
        val rows = (ids.mapNotNull(::load) + listOfNotNull(open)).distinctBy { it.id }
        rows.filter { it.stage == TransitionStage.Rebasing && it.toEpoch <= due.target }
            .forEach { markDone(it.id, FINALIZED, ledger(it.id).summary()) }
    }

    /** 對帳完成：列結束，同意與帳本不再需要。 */
    fun markDone(id: String, outcome: String, summary: E2eeTransitionSummary?): TransitionRow? = store.transaction {
        val row = updateById(id) { it.copy(stage = TransitionStage.Done, outcome = outcome, summary = summary) }
        deleteCompanions(id)
        row
    }

    /**
     * 丟棄：刪除這個轉換編號的列、同意、帳本、已定位的拒絕與未定位的進度，而且只刪這一個（M8），**並且只在 [allowed] 的階段**、擁有者相符、
     * generation 沒變時（全部在同一個交易內重驗，§11.14.7）。呼叫端在同步週期鎖內。回傳是否刪除了。
     */
    fun discard(binding: SyncBinding, allowed: Set<TransitionStage>, keepLocal: Boolean = false): Boolean = store.transaction {
        val id = binding.transitionId ?: return@transaction false
        val row = load(id)?.takeIf { it.open && it.stage in allowed && matches(it, binding) && tokens.currentGeneration == binding.generation }
            ?: return@transaction false
        // The ledger is read before it is deleted: what the user agreed to leave out may already be gone from the server.
        if (keepLocal) keepOnThisDevice(row)
        discardById(row.id)
        true
    }

    /** 這個帳號所有日誌列（含已結束的）的編號。 */
    fun idsFor(serverUrl: String, userId: String): List<String> = listOfNotNull(openFor(serverUrl, userId)?.id, latestFor(serverUrl, userId)?.id).distinct()

    /** 重設已清掉伺服器上的一切（含轉換）：同步週期鎖內，以日誌列自己的編號丟棄。 */
    fun discardById(id: String) {
        store.transaction {
            deleteCompanions(id)
            queries.deleteTransition(id).value
        }
    }

    private fun deleteCompanions(id: String) {
        queries.deleteConsents(id).value
        queries.deleteOmissions(id).value
        queries.deleteRejections(id).value
        queries.deleteDeferreds(id).value
    }

    /** UI 看過結果：已結束的列刪除。 */
    fun acknowledge(id: String) {
        val row = load(id) ?: return
        if (!row.open) discardById(id)
    }

    // ---- 轉換 ---------------------------------------------------------------------------------

    private fun matches(row: TransitionRow, binding: SyncBinding): Boolean =
        row.serverUrl == binding.serverUrl && row.userId == binding.userId && row.deviceId == binding.ownerDeviceId

    private fun save(row: TransitionRow) {
        queries.putTransition(
            row.id, row.serverUrl, row.userId, row.deviceId, row.from, row.to, row.fromEpoch, row.toEpoch,
            row.keyring?.let { SyncWireJson.encodeToString(Keyring.serializer(), it) },
            if (row.pendingKey) 1L else 0L, row.stage.wire, if (row.abortRequested) 1L else 0L, if (row.fullPass) 1L else 0L,
            row.result?.let { SyncWireJson.encodeToString(WireTransitionResult.serializer(), it) },
            row.outcome, row.summary?.let { SyncWireJson.encodeToString(E2eeTransitionSummary.serializer(), it) },
            row.createdAt, row.updatedAt, row.legacyLedger, row.roundsSpent.toLong(),
        ).value
    }

    private fun Sync3_e2ee_transition.toRow(): TransitionRow = TransitionRow(
        id = id, serverUrl = server_url, userId = user_id, deviceId = device_id, from = from_mode, to = to_mode,
        fromEpoch = from_epoch, toEpoch = to_epoch,
        keyring = keyring_json?.let { runCatching { SyncWireJson.decodeFromString(Keyring.serializer(), it) }.getOrNull() },
        pendingKey = pending_key == 1L, stage = TransitionStage.of(stage), abortRequested = abort_requested == 1L,
        fullPass = full_pass == 1L,
        result = result_json?.let { runCatching { SyncWireJson.decodeFromString(WireTransitionResult.serializer(), it) }.getOrNull() },
        outcome = outcome,
        summary = summary_json?.let { runCatching { SyncWireJson.decodeFromString(E2eeTransitionSummary.serializer(), it) }.getOrNull() },
        createdAt = created_at, updatedAt = updated_at, legacyLedger = legacy_ledger, roundsSpent = rounds_spent.toInt(),
    )

    private fun Sync3_e2ee_omission.toOmission(): OmissionRow = OmissionRow(
        kind = kind, key = key, sourceSeq = source_seq, scope = OmissionScope.of(scope, decodeFields(fields_json)),
        auto = auto == 1L, localKey = local_key, confirmed = status == CONFIRMED,
    )

    private fun encodeFields(names: List<String>): String = SyncWireJson.encodeToString(stringList, names.sorted())

    private fun decodeFields(json: String): List<String> = runCatching { SyncWireJson.decodeFromString(stringList, json) }.getOrDefault(emptyList())

    companion object {
        const val SUPERSEDED = "superseded"
        const val FINALIZED = "finalized"
        private const val INTENT = "intent"
        private const val CONFIRMED = "confirmed"
        private const val STAGED = "staged"
        private const val OMITTED = "omitted"
    }
}
