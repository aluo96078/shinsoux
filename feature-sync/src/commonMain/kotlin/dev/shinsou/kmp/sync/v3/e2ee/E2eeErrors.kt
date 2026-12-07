package dev.shinsou.kmp.sync.v3.e2ee

import dev.shinsou.kmp.sync.v3.SyncApiException
import dev.shinsou.kmp.sync.v3.WireErrorBody

// 伺服器的 E2EE 錯誤碼（e2ee.md §9、§10）對應的型別化例外。都是 SyncApiException 的子類，
// 既有的 catch (SyncApiException) 仍然接得住。

/** 409 `e2ee_client_required`：請求沒有帶 `Shinsou-E2EE: 1`。 */
public class E2eeClientRequiredException(message: String) : SyncApiException(409, "e2ee_client_required", message)

/** 409 `e2ee_setup_required`：實例要求 E2EE，帳號尚未啟用。 */
public class E2eeSetupRequiredException(message: String) : SyncApiException(409, "e2ee_setup_required", message)

/** 412 `keyring_conflict`：keyring 版本不符（另一台裝置改過）。 */
public class KeyringConflictException(message: String) : SyncApiException(412, "keyring_conflict", message)

/** 409 `epoch_conflict`：`fromEpoch` 不是目前的 epoch（另一台裝置同時切換）。 */
public class EpochConflictException(message: String, public val currentEpoch: Long? = null) :
    SyncApiException(409, "epoch_conflict", message)

/**
 * 409 `e2ee_state_mismatch`：這次請求帶的 `Shinsou-E2EE-Epoch` 與帳號目前的狀態不同（另一台裝置切換過），
 * 伺服器完全沒有寫入。[encryption]、[epoch] 是伺服器回報的目前值（record 層級的 `rejected:e2ee_*` 沒有這兩個值）。
 */
public class E2eeStateMismatchException(
    message: String,
    public val encryption: String? = null,
    public val currentEpoch: Long? = null,
) : SyncApiException(409, "e2ee_state_mismatch", message)

/** 409 `transition_in_progress`：帳號已有一個進行中的轉換（任何一台裝置都能中止它）；[transition] 是它的摘要。 */
public class TransitionInProgressException(message: String, public val transition: E2eeTransitionInfo?) :
    SyncApiException(409, "transition_in_progress", message)

/** 409 `transition_id_conflict`：同一個轉換 id 已用不同的內容建立過。 */
public class TransitionIdConflictException(message: String) : SyncApiException(409, "transition_id_conflict", message)

/** 409 `transition_closed`：轉換已結束或逾期；[state] 是 `committed`、`aborted` 或 `expired`。 */
public class TransitionClosedException(message: String, public val state: String?) : SyncApiException(409, "transition_closed", message)

/** 409 `transition_incomplete`：提交時暫存區沒有涵蓋全部來源紀錄（`missing`）或其中有過時的（`stale`）。 */
public class TransitionIncompleteException(message: String, public val missing: Int, public val stale: Int) :
    SyncApiException(409, "transition_incomplete", message)

/** 409 `omitted_mismatch`：提交帶的省略數與暫存區不同；附暫存區實際的數字。 */
public class OmittedMismatchException(message: String, public val omitted: Int, public val omittedFields: Int) :
    SyncApiException(409, "omitted_mismatch", message)

/** 413 `staging_quota`：暫存區已滿（[stagedBytes]／[maxStagedBytes]）。 */
public class StagingQuotaException(message: String, public val stagedBytes: Long, public val maxStagedBytes: Long) :
    SyncApiException(413, "staging_quota", message)

/** 413 `payload_too_large`：一次上傳超過 500 筆紀錄、500 筆作品或 4 MiB。 */
public class PayloadTooLargeException(message: String) : SyncApiException(413, "payload_too_large", message)

/** 403 `e2ee_policy`：實例政策不允許這項切換。 */
public class E2eePolicyException(message: String) : SyncApiException(403, "e2ee_policy", message)

/** 403 `reauth_required`：需要 5 分鐘內重新驗證。 */
public class ReauthRequiredException(message: String) : SyncApiException(403, "reauth_required", message)

/** 403 `e2ee_social_disabled`：盲化帳號在 `social=disabled` 的實例上不能用社群寫入功能。 */
public class E2eeSocialDisabledException(message: String) : SyncApiException(403, "e2ee_social_disabled", message)

/** 409 `e2ee_account`：網頁書庫端點不服務加密帳號。 */
public class E2eeAccountException(message: String) : SyncApiException(409, "e2ee_account", message)

/** 把伺服器錯誤碼轉成型別化例外；不認得的碼回傳 null，由呼叫端建立一般的 [SyncApiException]。 */
internal fun typedE2eeException(code: String, message: String, body: WireErrorBody? = null): SyncApiException? =
    typedStateException(code, message, body) ?: typedTransitionException(code, message, body)

private fun typedStateException(code: String, message: String, body: WireErrorBody?): SyncApiException? = when (code) {
    "e2ee_client_required" -> E2eeClientRequiredException(message)
    "e2ee_setup_required" -> E2eeSetupRequiredException(message)
    "keyring_conflict" -> KeyringConflictException(message)
    "epoch_conflict" -> EpochConflictException(message, body?.epoch)
    "e2ee_state_mismatch" -> E2eeStateMismatchException(message, body?.encryption, body?.epoch)
    "e2ee_policy" -> E2eePolicyException(message)
    "reauth_required" -> ReauthRequiredException(message)
    "e2ee_social_disabled" -> E2eeSocialDisabledException(message)
    "e2ee_account" -> E2eeAccountException(message)
    else -> null
}

/** 暫存提交轉換（e2ee.md §10.3.11）的錯誤碼。 */
private fun typedTransitionException(code: String, message: String, body: WireErrorBody?): SyncApiException? =
    typedTransitionState(code, message, body) ?: typedStagingException(code, message, body)

private fun typedTransitionState(code: String, message: String, body: WireErrorBody?): SyncApiException? = when (code) {
    "transition_in_progress" -> TransitionInProgressException(message, body?.transition?.toInfo())
    "transition_id_conflict" -> TransitionIdConflictException(message)
    "transition_closed" -> TransitionClosedException(message, body?.state)
    else -> null
}

private fun typedStagingException(code: String, message: String, body: WireErrorBody?): SyncApiException? = when (code) {
    "transition_incomplete" -> TransitionIncompleteException(message, body?.missing ?: 0, body?.stale ?: 0)
    "omitted_mismatch" -> OmittedMismatchException(message, body?.omitted ?: 0, body?.omittedFields ?: 0)
    "staging_quota" -> StagingQuotaException(message, body?.stagedBytes ?: 0, body?.maxStagedBytes ?: 0)
    "payload_too_large" -> PayloadTooLargeException(message)
    else -> null
}

/** 本機端的 E2EE 例外（不是伺服器回的）。 */
public open class E2eeException(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

/** 目前的狀態不允許這項操作（例如在 Locked 時啟用）。 */
public class E2eeStateException(public val state: E2eeState, message: String) : E2eeException(message)

/** 這個裝置的金鑰儲存不安全。 */
public class E2eeUnsupportedStorageException(public val reason: String) :
    E2eeException("Secure key storage is unavailable: $reason")

/** 解鎖失敗的原因。 */
public enum class E2eeUnlockFailure {
    /** 復原金鑰格式不對或檢查碼不符（可能抄錯了）。 */
    MalformedRecoveryKey,

    /** 金鑰不對（unwrap 失敗或 check 不符）。 */
    WrongKey,

    /** keyring 沒有這種 wrap。 */
    NoSuchWrap,

    /** 帳號沒有 keyring。 */
    KeyringMissing,

    /** 裝置轉移的內容無效（userId、epoch 或 check 不符）。 */
    InvalidHandoff,
}

public class E2eeUnlockException(public val failure: E2eeUnlockFailure) : E2eeException("E2EE unlock failed: $failure")

/** 盲化帳號分享或評論前，必須先經使用者確認揭露這部作品（ADR §5.7）。 */
public class DisclosureRequiredException(public val workHash: String) :
    E2eeException("The server must be told about this work before it can be shared or reviewed")

/** 同步被 E2EE 狀態擋下（Locked、SetupRequired…）；這時絕不送出明文。 */
public class E2eeSyncPausedException(public val state: E2eeState) : E2eeException("Sync is paused: $state")

/** [E2eeManager.enable] 等一次做完的操作碰到需要使用者決定的紀錄（[report]）：預設什麼都不改，由呼叫端決定要不要省略。 */
public class E2eeTransitionNeedsDecisionException(public val report: E2eeRejectionReport) :
    E2eeException("Some records cannot be moved to the new encryption setting; the user must decide whether to omit them")

/** 轉換暫停了（網路、其他裝置持續寫入…）：進度保留在伺服器，之後可用 [E2eeManager.resumeTransition] 繼續。 */
public class E2eeTransitionPausedException(public val reason: E2eePauseReason) :
    E2eeException("The encryption change is paused: $reason")

/** 轉換已中止（舊資料完全不受影響）：[reason] 說明原因。 */
public class E2eeTransitionAbortedException(public val reason: E2eeAbortReason) :
    E2eeException("The encryption change was aborted: $reason")
