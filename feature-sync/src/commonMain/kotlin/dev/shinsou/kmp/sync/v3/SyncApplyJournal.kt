package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.data.AppSnapshot
import dev.shinsou.kmp.data.ShinsouRepository
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer

// 書庫快照的落盤邊界（ADR-0015 §11.14.4）。投影改動了書庫的每一塊先把「要提交的 SQLite 部分」寫成意圖（`sync3_apply_intent`），
// 再發布帶標記的快照，每 16 塊與回合結束時等待書庫落盤，之後才提交 `setApplied` 等 SQLite 寫入並刪除意圖。
// 重啟時以**磁碟上的快照標記**決定往前完成到哪一塊：標記在，那一塊與之前的書庫變更都在磁碟上。

internal const val SYNC_APPLY_MARKER_PREFIX: String = "sync-apply:v1:"

/** 每這麼多塊就等待書庫落盤並提交（D21）。 */
internal const val APPLY_FLUSH_EVERY_CHUNKS: Int = 16

/** 這個快照加上 `sync-apply:v1:<passId>:<chunk>` 標記，取代前一個（快照中只保留一個）。 */
internal fun AppSnapshot.withSyncApplyMarker(passId: String, chunk: Int): AppSnapshot {
    val others = contentAuthorityProjectionMarkers.filterNotTo(LinkedHashSet()) { it.startsWith(SYNC_APPLY_MARKER_PREFIX) }
    return copy(contentAuthorityProjectionMarkers = others + "$SYNC_APPLY_MARKER_PREFIX$passId:$chunk")
}

/** 快照裡這個回合的標記所說的塊（沒有標記或是別的回合時為 null）。 */
internal fun AppSnapshot.syncApplyChunk(passId: String): Int? =
    contentAuthorityProjectionMarkers.firstOrNull { it.startsWith("$SYNC_APPLY_MARKER_PREFIX$passId:") }
        ?.substringAfterLast(':')?.toIntOrNull()

@Serializable
internal data class IntentOutcome(val kind: String, val key: String, val pending: String? = null)

@Serializable
internal data class IntentBindings(
    val added: Map<String, Long> = emptyMap(),
    val removed: List<String> = emptyList(),
    /**
     * [added] was written with the snapshot, in the repository's critical section (docs/architecture/0017): the commit does not write it again, or
     * it would bind an id that a whole replacement made since gave to another category. False for an intent of a build before that.
     */
    val addedWritten: Boolean = false,
)

/** `rememberWork(localId, key, hash)`：[hash] 是 [key]（本機匯入的 `local:` 鍵沒有）。 */
@Serializable
internal data class IntentWork(val localId: Long, val key: String)

/** 一塊要提交的 SQLite 部分（[chunk] 從 1 起算）。 */
internal class ApplyIntent(
    val passId: String,
    val chunk: Int,
    val outcomes: List<IntentOutcome>,
    val bindings: IntentBindings,
    val works: List<IntentWork>,
)

/** `sync3_apply_intent` 的存取，以及依磁碟上的標記往前完成（[recover]）。 */
internal class SyncApplyJournal(private val store: SyncV3Store, private val nowMillis: () -> Long) {
    private val queries get() = store.journalQueries
    private val outcomesSerializer = ListSerializer(IntentOutcome.serializer())
    private val bindingsSerializer = IntentBindings.serializer()
    private val worksSerializer = ListSerializer(IntentWork.serializer())

    fun put(intent: ApplyIntent) {
        queries.putApplyIntent(
            intent.passId, intent.chunk.toLong(),
            SyncWireJson.encodeToString(outcomesSerializer, intent.outcomes),
            SyncWireJson.encodeToString(bindingsSerializer, intent.bindings),
            SyncWireJson.encodeToString(worksSerializer, intent.works),
            nowMillis(),
        ).value
    }

    fun delete(passId: String, chunk: Int) {
        queries.deleteApplyIntent(passId, chunk.toLong()).value
    }

    fun rows(): List<ApplyIntent> = queries.applyIntents { passId, chunk, outcomes, bindings, works ->
        ApplyIntent(
            passId, chunk.toInt(),
            runCatching { SyncWireJson.decodeFromString(outcomesSerializer, outcomes) }.getOrDefault(emptyList()),
            runCatching { SyncWireJson.decodeFromString(bindingsSerializer, bindings) }.getOrDefault(IntentBindings()),
            runCatching { SyncWireJson.decodeFromString(worksSerializer, works) }.getOrDefault(emptyList()),
        )
    }.executeAsList()

    fun isEmpty(): Boolean = rows().isEmpty()

    fun clear() {
        queries.clearApplyIntents().value
    }

    /** [intents] 的 SQLite 部分，依序提交；呼叫端已在交易內。 */
    fun commit(intents: List<ApplyIntent>) {
        for (intent in intents) {
            for (outcome in intent.outcomes) store.setApplied(outcome.kind, outcome.key, outcome.pending)
            intent.works.forEach { work -> store.rememberWork(work.localId, work.key, work.key.takeIf { !it.startsWith("local:") }) }
            if (!intent.bindings.addedWritten) intent.bindings.added.forEach { (uuid, localId) -> store.bindCategory(localId, uuid) }
            intent.bindings.removed.forEach { uuid -> store.categoryLocalId(uuid)?.let(store::unbindCategory) }
        }
    }

    /**
     * 恢復（所有週期入口，早於修剪的恢復）：先讓記憶體等於磁碟（失敗就丟出，什麼都不判定），再依磁碟上的標記把那一塊與之前的意圖往前完成，
     * 其餘的意圖丟掉（那些紀錄維持 `unapplied`，之後重新投影）。
     */
    suspend fun recover(repository: ShinsouRepository) {
        val rows = rows()
        if (rows.isEmpty()) return
        repository.flushPersistence()
        val onDisk = repository.currentSnapshot
        store.transaction {
            rows.groupBy { it.passId }.forEach { (passId, intents) ->
                val upTo = onDisk.syncApplyChunk(passId) ?: 0
                commit(intents.filter { it.chunk <= upTo })
            }
            clear()
        }
    }

    /**
     * 登出或換帳號之前：盡力完成。**這裡不清表**：flush 失敗時意圖留著；清表由 `clearAll` 在身分確定提交的同一個交易裡做（登入失敗時舊帳號的意圖
     * 仍在，下一個週期入口會接續）。登出沒有「之後會失敗」的步驟，`clearAll` 緊接著執行。
     */
    suspend fun recoverBeforeClear(repository: ShinsouRepository) {
        recover(repository)
    }
}
