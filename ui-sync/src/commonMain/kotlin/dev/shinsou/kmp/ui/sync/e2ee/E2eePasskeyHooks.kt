package dev.shinsou.kmp.ui.sync.e2ee

import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.staticCompositionLocalOf
import dev.shinsou.kmp.sync.v3.e2ee.E2eeManager

/**
 * Passkey 相關動作的接點（ADR-0015 §6.5、§6.6）。端對端加密的 UI 先不依賴任何 Passkey 實作：
 * K2 任務在 App 的組合根以 [LocalE2eePasskeyHooks] 提供實作，這裡沒有提供時，相關按鈕一律不顯示。
 */
public interface E2eePasskeyHooks {
    /** 這個裝置、這個版本能不能執行 Passkey 流程；false 時 UI 不顯示 Passkey 按鈕。 */
    public val supported: Boolean

    /**
     * 用 Passkey 取得近期驗證，取代密碼（`reauth_required` 之後）。成功回傳 Unit；
     * 使用者取消或失敗以 [Result.failure] 回報，UI 會顯示錯誤並讓使用者改用密碼。
     */
    public suspend fun reauthenticate(): Result<Unit>

    /**
     * 用 PRF Passkey 解鎖：取得 K_prf 後呼叫 [E2eeManager.unlockWithPrf]。
     * 失敗（含這把 Passkey 沒有可用的 wrap）以 [Result.failure] 回報。
     */
    public suspend fun unlock(manager: E2eeManager): Result<Unit>

    /** 已解鎖時，用 PRF Passkey 加入「用這把 Passkey 解鎖」（intent=prf，再 [E2eeManager.addPrfWrap]）。 */
    public suspend fun addUnlock(manager: E2eeManager): Result<Unit>

    /** 帳號有沒有密碼；沒有（只用 Passkey）時，近期驗證的對話框不要求密碼。 */
    public suspend fun hasPassword(): Boolean
}

/** 由組合根（[SyncPasskeyHooks]）提供；預設 null：沒有 Passkey 支援。 */
public val LocalE2eePasskeyHooks: ProvidableCompositionLocal<E2eePasskeyHooks?> = staticCompositionLocalOf { null }
