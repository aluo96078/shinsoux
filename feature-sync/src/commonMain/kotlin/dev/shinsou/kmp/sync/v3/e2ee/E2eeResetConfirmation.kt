package dev.shinsou.kmp.sync.v3.e2ee

import dev.shinsou.kmp.sync.v3.SyncBinding
import kotlin.concurrent.Volatile

/**
 * 使用者確認重設時看到的畫面（ADR-0015 §11.13.7）：固定身分（[SyncBinding]）與「將清除 epoch [fromEpoch] 的同步資料」。
 * [E2eeManager.reset] 只送這個 epoch，絕不在送出的當下才去讀目前的 epoch，所以使用者確認的是什麼，伺服器收到的就是什麼：
 * 近期驗證之後重試、結果不明之後再按一次，送的都是同一個 [fromEpoch]；只有重新確認（新的物件）才會換 epoch。
 */
public class E2eeResetConfirmation internal constructor(
    internal val binding: SyncBinding,
    /** 顯示給使用者：「將清除 epoch N 的同步資料」。 */
    public val fromEpoch: Long,
    /** 確認當時帳號的加密等級（`none`、`e2ee`、`e2ee_blinded`）。 */
    public val encryption: String,
) {
    /** 伺服器說帳號已不在 [fromEpoch]，或身分已換：這個確認作廢，要重新確認。 */
    @Volatile
    internal var stale: Boolean = false
}

/** 確認之後帳號已經不在使用者確認的 epoch（別台改過）或登入身分已換：什麼都沒刪；[currentEpoch] 是新的 epoch（讀得到時）。 */
public class E2eeResetConfirmationStaleException(public val currentEpoch: Long?, cause: Throwable? = null) :
    E2eeException("The account changed since the reset was confirmed; confirm again", cause)
