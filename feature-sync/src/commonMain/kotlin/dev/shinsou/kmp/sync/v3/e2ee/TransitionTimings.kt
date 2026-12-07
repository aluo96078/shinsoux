package dev.shinsou.kmp.sync.v3.e2ee

/**
 * 轉換在同步週期鎖內的時間上限（ADR-0015 §11.14.8，D19）。鎖內的請求都是單次的，重試與退避一律在鎖外。測試可以縮短它們。
 */
internal data class TransitionTimings(
    /** 鎖內單次請求的上限；逾時視為暫時性失敗（結果不明）。 */
    val lockedRequestMillis: Long = LOCKED_REQUEST_TIMEOUT_MILLIS,
    /** 提交的 B 段（持鎖）整段的上限；用完當作結果不明，日誌留在 `committing`，由恢復收尾。 */
    val commitLockBudgetMillis: Long = COMMIT_LOCK_BUDGET_MILLIS,
    /** A 段 `settleIntents` 的整體時限；逾時 `Paused(Network)`。 */
    val settleIntentsBudgetMillis: Long = SETTLE_INTENTS_BUDGET_MILLIS,
) {
    companion object {
        const val LOCKED_REQUEST_TIMEOUT_MILLIS: Long = 20_000L
        const val COMMIT_LOCK_BUDGET_MILLIS: Long = 45_000L
        const val SETTLE_INTENTS_BUDGET_MILLIS: Long = 10 * 60_000L
    }
}
