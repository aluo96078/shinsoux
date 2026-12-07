package dev.shinsou.kmp.sync.v3.e2ee

import dev.shinsou.kmp.crypto.e2ee.Keyring
import dev.shinsou.kmp.sync.v3.SyncBinding
import dev.shinsou.kmp.sync.v3.WireTransitionResult

// 這台裝置發起的轉換的持久化型別（ADR-0015 §11.13.2、§11.13.3）：日誌列、階段、同意與省略帳本。
// 這裡只有資料；日誌的存取在 [TransitionJournal]。

/** 日誌列的階段（§11.13.10）。[wire] 是資料表裡的字串。 */
internal enum class TransitionStage(val wire: String) {
    Starting("starting"),
    Staging("staging"),
    NeedsDecision("needs_decision"),
    Committing("committing"),
    Aborting("aborting"),
    Committed("committed"),
    Rebasing("rebasing"),
    Done("done"),
    ;

    companion object {
        fun of(wire: String): TransitionStage = entries.firstOrNull { it.wire == wire } ?: error("Unknown transition stage: $wire")
    }
}

/** 省略的範圍：整筆，或精確的欄位集合（非空）。同意不會被擴大（§11.13.3）。 */
internal sealed interface OmissionScope {
    data object Whole : OmissionScope

    data class Fields(val names: Set<String>) : OmissionScope {
        init {
            require(names.isNotEmpty()) { "A field scope names at least one field" }
        }
    }

    companion object {
        fun fields(names: Collection<String>): OmissionScope = Fields(names.toSet())

        /** 日誌欄位 `scope`、`fields_json` 還原。`none` 只會出現在意圖列，回 null。 */
        fun of(scope: String, fields: List<String>): OmissionScope? = when (scope) {
            WHOLE -> Whole
            FIELDS -> if (fields.isEmpty()) null else fields(fields)
            else -> null
        }

        const val WHOLE = "whole"
        const val FIELDS = "fields"
        const val NONE = "none"
    }
}

internal val OmissionScope.wire: String get() = if (this is OmissionScope.Whole) OmissionScope.WHOLE else OmissionScope.FIELDS

internal val OmissionScope.fieldNames: List<String> get() = (this as? OmissionScope.Fields)?.names?.sorted().orEmpty()

/** 日誌列：這台裝置發起的轉換。一個帳號最多一筆未結束的（`stage != done`）。 */
internal data class TransitionRow(
    val id: String,
    val serverUrl: String,
    val userId: String,
    val deviceId: String,
    val from: String,
    val to: String,
    val fromEpoch: Long,
    val toEpoch: Long,
    val keyring: Keyring?,
    val pendingKey: Boolean,
    val stage: TransitionStage,
    val abortRequested: Boolean,
    val fullPass: Boolean,
    val result: WireTransitionResult?,
    val outcome: String?,
    val summary: E2eeTransitionSummary?,
    val createdAt: Long,
    val updatedAt: Long,
    /** `null`: the ledger is complete (or the row was not migrated); `partial` / `missing`: it was lost in a migration (§11.14.5). */
    val legacyLedger: String? = null,
    /** The supplementary rounds spent, kept so the allowance survives a restart (D2, §11.14.9). */
    val roundsSpent: Int = 0,
) {
    val open: Boolean get() = stage != TransitionStage.Done
}

/** 使用者對一項省略的同意（持久）：綁 (轉換, kind, 來源鍵, 來源 seq, 範圍)。 */
internal data class StoredConsent(
    val kind: String,
    val key: String,
    val sourceSeq: Long,
    val scope: OmissionScope,
    /** [E2eeRejectionReason] 名稱，伺服器拒絕的另加 `:` 與伺服器代碼（例如 `TooLarge:too_large`）。 */
    val reason: String,
    val localKey: String?,
) {
    /** 伺服器拒絕的項目：同意後整筆改送 `omit`，不再試一次原樣。 */
    val serverRejected: Boolean get() = ':' in reason
}

/** 已定位的、伺服器拒絕的項目（持久，依來源版本 [sourceSeq]；[reason] 是 [E2eeRejectionReason] 名稱，[detail] 是伺服器的代碼）。 */
internal data class StoredRejection(
    val kind: String,
    val key: String,
    val sourceSeq: Long,
    val reason: String,
    val detail: String?,
    val localKey: String?,
)

/** 二分預算用完而還沒定位的紀錄（持久，依來源版本）。 */
internal data class DeferredRow(val sourceSeq: Long, val attempts: Int)

/** 省略帳本的一列：[intent] 是上傳前寫入、結果未落帳的；[confirmed] 是伺服器回 `staged`／`omitted` 之後的。 */
internal data class OmissionRow(
    val kind: String,
    val key: String,
    val sourceSeq: Long,
    /** `null`：「不省略」的意圖（以不省略重送原本有省略的紀錄）。 */
    val scope: OmissionScope?,
    val auto: Boolean,
    val localKey: String?,
    val confirmed: Boolean,
)

/** 上傳前要寫下的意圖（[scope] 為 null：不省略）。 */
internal class OmissionIntent(
    val kind: String,
    val key: String,
    val sourceSeq: Long,
    val scope: OmissionScope?,
    val auto: Boolean,
    val localKey: String?,
)

/** 一筆暫存紀錄的上傳結果，用來落帳。 */
internal class StageSettlement(val kind: String, val key: String, val result: String)

/** 帳本：已確認的省略（提交前核算用，完成時的摘要也由它算出）。 */
internal data class Ledger(val omitted: Int, val omittedFields: Int, val autoTombstones: Int) {
    fun summary(): E2eeTransitionSummary = E2eeTransitionSummary(omitted, omittedFields, autoTombstones)
}

/** 起點與目標：開始一個轉換所需要的一切。[amk] 是新 epoch 的金鑰（目標為 `none` 時為 null）；[keyring] 是 keyring 草稿。 */
internal class TransitionPlan(
    val id: String,
    val step: TransitionStep,
    val keyring: Keyring?,
    val amk: ByteArray?,
    /** 草稿是在哪個登入之下做的（[SyncBinding.transitionId] 為 null；開始時才加上 [id]）。 */
    val binding: SyncBinding,
) {
    val from: String get() = step.from
    val fromEpoch: Long get() = step.fromEpoch
    val to: String get() = step.to
    val toEpoch: Long get() = step.fromEpoch + 1
}

/** 從哪個加密等級與 epoch（[from]、[fromEpoch]）換到哪個（[to]，epoch 加一）。 */
internal data class TransitionStep(val from: String, val fromEpoch: Long, val to: String)
