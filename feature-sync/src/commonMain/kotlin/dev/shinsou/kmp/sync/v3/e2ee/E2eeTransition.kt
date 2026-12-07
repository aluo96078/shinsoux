package dev.shinsou.kmp.sync.v3.e2ee

import dev.shinsou.kmp.sync.v3.WireTransitionProgress
import dev.shinsou.kmp.sync.v3.WireTransitionSummary
import kotlinx.serialization.Serializable

// 暫存提交轉換（ADR-0015 §11）對外的型別：進度、需要使用者決定的紀錄、結果與各階段。
// 這裡只有資料；狀態機在 [E2eeTransitionRunner]，操作在 [E2eeManager]。

/** 暫存進度：用來畫進度條。[sourceRecords] 是伺服器舊 epoch 的紀錄數，[pending] 是還沒有（最新的）暫存紀錄的筆數。 */
public data class E2eeTransitionProgress(
    val sourceRecords: Int,
    val staged: Int,
    val omitted: Int,
    val omittedFields: Int,
    val pending: Int,
) {
    /** 已處理的筆數（含省略）。 */
    val done: Int get() = (sourceRecords - pending).coerceIn(0, sourceRecords)
}

internal fun WireTransitionProgress.toProgress(): E2eeTransitionProgress =
    E2eeTransitionProgress(sourceRecords, staged, omitted, omittedFields, pending)

/** 帳號上進行中的轉換（`GET /me/e2ee` 的 `transition`）。[own] 為 false 代表是另一台裝置發起的，這台可以中止它。 */
public data class E2eeTransitionInfo(
    val id: String,
    /** 目標：`none`、`e2ee` 或 `e2ee_blinded`。 */
    val to: String,
    val epoch: Long,
    val deviceName: String,
    val own: Boolean,
    val createdAtMillis: Long,
    val expiresAtMillis: Long,
)

internal fun WireTransitionSummary.toInfo(): E2eeTransitionInfo =
    E2eeTransitionInfo(id, to, epoch, deviceName, own, createdAt, expiresAt)

/** 紀錄無法照原樣搬到新設定的原因。 */
public enum class E2eeRejectionReason {
    /** 舊設定下解不開（信封損毀、盲化紀錄的 `ident` 解不開）。這些內容本來就沒有任何裝置讀得到。 */
    Undecryptable,

    /** 超過新設定的大小或欄數上限（伺服器回 `rejected:too_large`）。 */
    TooLarge,

    /** 伺服器以其他理由拒絕這一筆（[E2eeRejectedItem.detail] 是代碼）。 */
    Rejected,
}

/**
 * 一筆需要使用者同意才能省略的項目。[fields] 為空代表整筆紀錄省略；否則紀錄保留，只省略這些欄位。
 * [key] 是來源（舊 epoch）的記錄鍵；盲化帳號的鍵是雜湊，所以 [localKey]（本機的標準鍵，找得到才有）另外附上。
 */
public data class E2eeRejectedItem(
    val kind: String,
    val key: String,
    val reason: E2eeRejectionReason,
    val fields: List<String> = emptyList(),
    val localKey: String? = null,
    val detail: String? = null,
) {
    /** 整筆省略（否則只省略 [fields] 這些欄位）。 */
    val whole: Boolean get() = fields.isEmpty()
}

/** 轉換前要使用者明確同意省略的內容（D1）。同意後這些內容不會出現在新設定，其他裝置上對應的紀錄會被移除。 */
public data class E2eeRejectionReport(val items: List<E2eeRejectedItem>) {
    /** 整筆省略的紀錄數。 */
    public val records: Int get() = items.count { it.fields.isEmpty() }

    /** 只省略部分欄位時，被省略的欄位總數。 */
    public val fields: Int get() = items.sumOf { it.fields.size }

    public fun count(reason: E2eeRejectionReason): Int = items.count { it.reason == reason }
}

/** 轉換完成時要告知使用者的省略數。 */
@Serializable
public data class E2eeTransitionSummary(
    /** 整筆被省略的紀錄（含自動省略的墓碑）。 */
    val omittedRecords: Int,
    val omittedFields: Int,
    /** 其中不需同意、自動省略的盲化墓碑（找不回標準鍵；效果等同提早清理，D7）。 */
    val autoOmittedTombstones: Int,
)

public enum class E2eePauseReason {
    /** 網路、伺服器錯誤或限流。進度保留，之後繼續。 */
    Network,

    /** 暫存期間其他裝置一直在寫入，提交連續回 `transition_incomplete`（D2：最多 5 次）。 */
    OtherDevicesBusy,

    /** App 被關閉或工作被取消；下次開啟（或按「繼續」）從伺服器的暫存區接續。 */
    Interrupted,

    /** 登入已失效，需要重新登入同一個帳號才能繼續。 */
    SignedOut,

    /** 要求近期驗證（`reauth_required`）。 */
    ReauthRequired,

    /**
     * 這個轉換是在先前的登入（另一個裝置列）發起的，這次登入無法繼續上傳或提交（ADR-0015 §11.14.6）：只能中止。
     * 已經提交的會自動收尾，不會停在這裡。
     */
    DeviceChanged,
}

public enum class E2eeAbortReason {
    /** 使用者（或這台裝置）中止。 */
    UserAborted,

    /** 另一台裝置中止，或伺服器已將它標為中止。 */
    ClosedElsewhere,

    /** 閒置超過 24 小時或總計超過 72 小時。 */
    Expired,

    /** 帳號的加密狀態在轉換期間被重設掉。 */
    AccountChanged,

    /** 帳號已被其他裝置改到更新的狀態，這次變更不再適用（ADR §11.13.16 D13）。 */
    Superseded,

    /** 登入身分換了或已登出。 */
    SignedOut,

    /** 伺服器的暫存區已滿（`staging_quota`）。 */
    StagingFull,

    /** 這個轉換的新金鑰在本機找不到了，無法繼續。 */
    KeyLost,

    /** 伺服器以確定的錯誤拒絕（政策、金鑰格式、轉換編號衝突…）。 */
    Refused,
}

/** 這台裝置發起的轉換目前的階段（ADR §11.5）。 */
public sealed interface E2eeTransitionPhase {
    public data object Idle : E2eeTransitionPhase

    /** 已存下轉換編號與新金鑰，正在向伺服器開始。 */
    public data object Starting : E2eeTransitionPhase

    /** 讀取舊資料、轉成新設定後上傳。[progress] 還沒有伺服器回報時為 null。 */
    public data class Staging(val to: String, val progress: E2eeTransitionProgress? = null) : E2eeTransitionPhase

    /** 有紀錄無法搬過去：同意後省略（[E2eeManager.resolveRejections]），或放棄（[E2eeManager.abortTransition]）。 */
    public data class NeedsDecision(val report: E2eeRejectionReport) : E2eeTransitionPhase

    /** 提交中：這時不能取消。 */
    public data object Committing : E2eeTransitionPhase

    public data object Aborting : E2eeTransitionPhase

    public data class Aborted(val reason: E2eeAbortReason) : E2eeTransitionPhase

    public data class Paused(val reason: E2eePauseReason, val progress: E2eeTransitionProgress? = null) : E2eeTransitionPhase

    /** 已提交並採用新設定。 */
    public data class Finalized(val summary: E2eeTransitionSummary) : E2eeTransitionPhase
}
