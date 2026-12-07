package dev.shinsou.kmp.sync.v3

import kotlinx.serialization.Serializable

/**
 * 持久的未判定區間（meta `e2ee.unverified`）：[appliedFrom] 是最後一個已判定的 applied epoch（不前移），[epoch] 是已經拉取過的
 * 最新伺服器 epoch。[since] 是進入未判定的時間。判定本身在 [ReconcileJudge]（ADR-0015 §11.14.3）。
 */
@Serializable
internal data class UnverifiedRange(
    val serverUrl: String,
    val userId: String,
    val appliedFrom: Long,
    val epoch: Long,
    val since: Long,
    /**
     * The commits of this device that the undecided range covers (a commit migrated with a lost ledger among them): they are kept with the range, so the
     * judgement that comes later with the evidence still keeps what the commit did not send (a KeepAll must not lose that, tenth review item 6).
     */
    val ownCommits: List<OwnCommit> = emptyList(),
)
