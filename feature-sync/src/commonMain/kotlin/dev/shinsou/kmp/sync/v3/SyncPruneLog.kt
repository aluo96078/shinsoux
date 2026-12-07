package dev.shinsou.kmp.sync.v3

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/** meta `prune.run`：進行中的修剪（第一階段的同一個交易寫入，完成或回滾的同一個交易清除）。 */
@Serializable
internal data class PruneRun(
    val runId: String,
    val serverUrl: String,
    val userId: String,
    val epoch: Long,
    val change: String,
    val startedAt: Long,
    /** 這次修剪完成的對帳義務（§11.14.3）：第二階段的同一個交易完成它。 */
    val reconcile: ReconcileDue? = null,
)

@Serializable
internal data class PrunedField(val value: JsonElement, val clock: String, val dirty: Boolean)

/** [StoredRecord] 的可持久化形式（修剪候選的原始紀錄，原樣還原用）。 */
@Serializable
internal data class PrunedRecord(
    val kind: String,
    val key: String,
    val workHash: String? = null,
    val unitRemoteId: String? = null,
    val workJson: String? = null,
    val deletedValue: Boolean? = null,
    val deletedClock: String? = null,
    val deletedDirty: Boolean = false,
    val cleared: String? = null,
    val fields: Map<String, PrunedField> = emptyMap(),
    val seq: Long = 0,
    val unapplied: Boolean = false,
    val pendingReason: String? = null,
    val rejectReason: String? = null,
    val rejectedAt: Long? = null,
) {
    fun toStored(): StoredRecord = StoredRecord(
        kind = kind, key = key, workHash = workHash, unitRemoteId = unitRemoteId, workJson = workJson,
        state = LwwMerge.LocalState(
            fields = fields.mapValues { LwwMerge.LocalField(it.value.value, it.value.clock, it.value.dirty) },
            deleted = if (deletedValue != null && deletedClock != null) LwwMerge.LocalDeleted(deletedValue, deletedClock, deletedDirty) else null,
            cleared = cleared,
        ),
        seq = seq, unapplied = unapplied, pendingReason = pendingReason, rejectReason = rejectReason, rejectedAt = rejectedAt,
    )

    companion object {
        fun of(record: StoredRecord): PrunedRecord = PrunedRecord(
            kind = record.kind, key = record.key, workHash = record.workHash, unitRemoteId = record.unitRemoteId, workJson = record.workJson,
            deletedValue = record.state.deleted?.value, deletedClock = record.state.deleted?.clock,
            deletedDirty = record.state.deleted?.dirty == true, cleared = record.state.cleared,
            fields = record.state.fields.mapValues { PrunedField(it.value.value, it.value.clock, it.value.dirty) },
            seq = record.seq, unapplied = record.unapplied, pendingReason = record.pendingReason,
            rejectReason = record.rejectReason, rejectedAt = record.rejectedAt,
        )
    }
}

/**
 * 可恢復的兩階段修剪（ADR-0015 §11.13.5、§11.14.4）。第一階段在**一個交易**內把候選換成暫用墓碑，並把原始紀錄存進 `sync3_prune`；
 * 第二階段（[finish]）在投影**落盤**之後依規則表處理，同一個交易完成對帳義務。兩階段之間被結束時，[recover] 在任何週期入口之前完成它
 * （[SyncApplyJournal.recover] 先讓已落盤的投影往前完成）。
 */
internal class PruneLog(private val store: SyncV3Store, private val finishOwn: (ReconcileDue) -> Unit) {
    private val queries get() = store.journalQueries

    /** 進行中的修剪（沒有時為 null）。 */
    fun current(): PruneRun? =
        store.meta(META_PRUNE_RUN)?.let { runCatching { SyncWireJson.decodeFromString(PruneRun.serializer(), it) }.getOrNull() }

    /** 第一階段（原子）：[stillValid] 在同一個交易內先判斷候選的依據是否仍成立（否則什麼都不寫，回傳 false）；[marks] 是 (原始紀錄, 暫用墓碑的時鐘)；[drops] 是種類關閉而直接刪除的紀錄（不投影，不進 `sync3_prune`）。 */
    fun begin(run: PruneRun, marks: List<Pair<StoredRecord, String>>, drops: List<Pair<String, String>>, stillValid: () -> Boolean = { true }): Boolean =
        store.transaction {
            // What the candidates were judged on is checked in the transaction that writes them (docs/architecture/0017): false, nothing written.
            if (!stillValid()) return@transaction false
            store.setMeta(META_PRUNE_RUN, SyncWireJson.encodeToString(PruneRun.serializer(), run))
            for ((record, tick) in marks) {
                queries.putPrune(
                    run.runId, record.kind, record.key, SyncWireJson.encodeToString(PrunedRecord.serializer(), PrunedRecord.of(record)), tick,
                ).value
                store.saveRecord(
                    record.copy(
                        state = LwwMerge.LocalState(emptyMap(), LwwMerge.LocalDeleted(true, tick, dirty = false), tick),
                        unapplied = true,
                        pendingReason = null,
                    ),
                )
            }
            drops.forEach { (kind, key) -> store.deleteRecord(kind, key) }
            true
        }

    /**
     * 第二階段（規則表，§11.14.4）。`now` 是這一列現在的同步紀錄：
     *  - 不存在：不動。
     *  - 刪除暫存器不是這次的暫用墓碑（之後 `ingest` 寫入了伺服器的版本）：不動，伺服器的紀錄優先。
     *  - 暫用墓碑、已投影（`unapplied == false`）、沒有 dirty：刪除同步列（往前完成）。
     *  - 暫用墓碑、已投影、有 dirty（投影之後才有的本機修改）：保留 `now`（墓碑加髒欄位），不回滾，書庫已反映這個修改。
     *  - 暫用墓碑、沒投影（`unapplied`：沒投影、`Pending`、搶不到快照）：回滾，原始紀錄設 `unapplied`，疊上 `now` 的髒欄位與本機刪除。
     * 義務（[PruneRun.reconcile]）在同一個交易內完成。
     */
    fun finish(runId: String): Boolean = store.transaction {
            val rollbacks = queries.pruneRowsOf(runId).executeAsList().count { settle(it.kind, it.key, it.original_json, it.tomb_clock) }
            queries.deletePruneRows(runId).value
            // A recovery that had to roll candidates back (the projection never reached the library) did not do the prune: the obligation stays,
            // and the next cycle prunes again (what was rolled back is projected as before, nothing is lost either way).
            // Any removal that could not be done keeps the obligation (and the holds of the round): the next round prunes again.
            if (rollbacks == 0) current()?.takeIf { it.runId == runId }?.reconcile?.let { completeReconcile(store, it, finishOwn) }
            store.setMeta(META_PRUNE_RUN, null)
            rollbacks == 0
        }

    /** One candidate's second phase (the table above); true when it was rolled back. In the caller's transaction. */
    private fun settle(kind: String, key: String, originalJson: String, tombClock: String): Boolean {
        val now = store.loadRecord(kind, key) ?: return false
        val temporaryTombstone = now.state.deleted?.let { it.clock == tombClock && it.value } == true
        return when {
            !temporaryTombstone -> false
            !now.unapplied -> {
                if (!now.state.hasDirty()) store.deleteRecord(kind, key)
                false
            }
            // A removal with nothing local to remove (the title or the unit is not here): there is nothing to project, the provisional tombstone is closed out.
            now.pendingReason in NO_LOCAL_TARGET -> {
                store.deleteRecord(kind, key)
                false
            }
            else -> rollBack(now, originalJson)
        }
    }

    private fun rollBack(now: StoredRecord, originalJson: String): Boolean {
        val original = runCatching { SyncWireJson.decodeFromString(PrunedRecord.serializer(), originalJson) }.getOrNull()?.toStored() ?: return false
        val rolled = rolledBack(original, now)
        // Kept because of an edit made here while the prune ran (`local_edit`): the server forgot the record, so it goes out again whole, not
        // only the edited fields (docs/architecture/0017, [SyncPuller.unheld]). A rollback for any other reason is pruned again next round.
        store.saveRecord(if (now.pendingReason == "local_edit") SyncPuller.unheld(rolled) else rolled)
        // A category that stayed because a title was put into it after the prune chose it (`local_edit`): the server forgot it, so
        // it goes out again with its fields, in this very transaction (a second device restores the association).
        if (now.kind == SyncKinds.CATEGORY && now.pendingReason == "local_edit") store.markRecordDirty(now.kind, now.key)
        return true
    }

    /** 任何週期入口之前呼叫：上一次修剪被結束在兩階段之間時，把它完成或回滾。 */
    fun recover() {
        current()?.let { finish(it.runId) }
    }

    /** 原始紀錄重新投影（`unapplied`）；之後才出現的本機修改（髒欄位、本機刪除）疊上去。 */
    private fun rolledBack(original: StoredRecord, now: StoredRecord?): StoredRecord {
        val base = original.copy(unapplied = true, pendingReason = null)
        val dirtyFields = now?.state?.fields?.filterValues { it.dirty }.orEmpty()
        val localRemoval = now?.state?.deleted?.takeIf { it.dirty }
        if (now == null || (dirtyFields.isEmpty() && localRemoval == null)) return base
        return base.copy(
            state = LwwMerge.LocalState(
                fields = base.state.fields + dirtyFields,
                deleted = localRemoval ?: base.state.deleted,
                cleared = if (localRemoval != null) now.state.cleared else base.state.cleared,
            ),
        )
    }

    companion object {
        const val META_PRUNE_RUN = "prune.run"

        /** Pending reasons that mean "nothing local to act on": the title (or its unit) is not in the library. */
        private val NO_LOCAL_TARGET = setOf("work_not_in_library", PENDING_UNIT_UNKNOWN)
    }
}
