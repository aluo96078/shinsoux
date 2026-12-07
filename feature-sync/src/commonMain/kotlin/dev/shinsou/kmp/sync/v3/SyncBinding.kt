package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.META_DEVICE_ID
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.META_LOGIN_GENERATION
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.META_SERVER_URL
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.META_USER_ID
import dev.shinsou.kmp.sync.v3.e2ee.TransitionJournal

/**
 * 一項工作所屬的完整身分（ADR-0015 §11.13.1、§11.14.1）。只有幾個地方在**同步週期鎖內**產生它（準備草稿、從日誌恢復、準備重設、登入提交之後、
 * Passkey 交接開始），之後整個工作（含重送、二分上傳、404 判定、收尾）都沿用這一個，任何地方都不得再讀 `context.baseUrl`、`META_USER_ID` 或
 * `currentGeneration` 來組新的身分。[generation] 是行程內計數（重啟歸零），不持久化；[sessionKey] 是持久的登入識別（`login_generation`）。
 *
 * [deviceId] 是現在登入的裝置列；[ownerDeviceId] 是日誌列的**原擁有者**（不是轉換的工作等於 [deviceId]）。登入後裝置列換了（沒有 installationId、
 * 或被撤銷），日誌仍屬原擁有者：暫存上傳、提交只在 [ownsTransition] 時允許。
 */
internal data class SyncBinding(
    val serverUrl: String,
    val userId: String,
    /** 伺服器的裝置列（轉換只允許建立者裝置上傳與提交）。 */
    val deviceId: String,
    val generation: Long,
    val sessionKey: String = "",
    val transitionId: String? = null,
    val ownerDeviceId: String = deviceId,
) {
    fun forTransition(id: String): SyncBinding = copy(transitionId = id)

    /** 日誌列屬於這台裝置現在的登入（建立者裝置）。 */
    val ownsTransition: Boolean get() = ownerDeviceId == deviceId

    /**
     * 這個身分還是現在登入的那個嗎：session 部分（網址、使用者、裝置、sessionKey、generation）相同，而且（有轉換編號時）日誌裡有這一筆未結束的列、
     * 列的擁有者相符。不符丟 [BindingLostException]。
     */
    fun verify(context: SyncV3Context, tokens: SyncSessionTokens, journal: TransitionJournal? = null) {
        if (!isCurrent(context, tokens, journal)) throw BindingLostException()
    }

    fun isCurrent(context: SyncV3Context, tokens: SyncSessionTokens, journal: TransitionJournal? = null): Boolean {
        val store = context.store
        val sameSignIn = tokens.currentGeneration == generation && store.meta(META_SERVER_URL) == serverUrl &&
            store.meta(META_USER_ID) == userId && store.meta(META_DEVICE_ID) == deviceId &&
            (sessionKey.isEmpty() || store.meta(META_LOGIN_GENERATION) == sessionKey)
        return sameSignIn && (transitionId == null || journal?.isOpen(transitionId, this) != false)
    }

    companion object {
        /** 取得現在登入的身分。只在同步週期鎖內呼叫；沒登入丟例外。 */
        fun capture(context: SyncV3Context, tokens: SyncSessionTokens): SyncBinding {
            val store = context.store
            return SyncBinding(
                serverUrl = store.meta(META_SERVER_URL) ?: error("Not signed in"),
                userId = store.meta(META_USER_ID) ?: error("Not signed in"),
                deviceId = store.meta(META_DEVICE_ID) ?: error("Not signed in"),
                generation = tokens.currentGeneration,
                sessionKey = store.meta(META_LOGIN_GENERATION).orEmpty(),
            )
        }
    }
}

/** 身分已換（登出、換帳號、同帳號重新登入）：只在內部流動，不給 UI；什麼都不寫。 */
internal class BindingLostException : Exception("The sign-in changed")
