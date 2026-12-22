package dev.shinsou.kmp.sync.v3.e2ee

import dev.shinsou.kmp.sync.v3.WireE2eePolicy

/** 加密等級：標準（只加密欄位值）或盲化（記錄鍵也盲化）。線上字串見 [wire]。 */
public enum class E2eeMode(public val wire: String) {
    Standard("e2ee"),
    Blinded("e2ee_blinded"),
    ;

    public companion object {
        public fun fromWire(value: String): E2eeMode? = entries.firstOrNull { it.wire == value }
    }
}

/** 一個帳號目前可用的解鎖方式（由 keyring 的 wrap 種類推得）。 */
public enum class E2eeUnlockMethod { RecoveryKey, Passphrase, Prf, Handoff }

/** 這台裝置上 E2EE 的狀態（ADR-0015 §5.5）。 */
public sealed interface E2eeState {
    /**
     * 還沒有向伺服器確認過帳號的加密狀態（剛登入、重新啟動），或讀取失敗、伺服器回了無法判讀的狀態
     * （包括重設的回應遺失）：同步暫停，絕不送出明文。切換加密設定的轉換不在這裡：暫存期間帳號仍是原本的狀態（[E2eeManager.transitionPhase]）。只有伺服器明確回 `encryption == "none"` 才會進入 [Off]。
     */
    public data object Unknown : E2eeState

    /** 帳號沒有啟用 E2EE，照明文同步（伺服器明確回報 `none`）。 */
    public data object Off : E2eeState

    /** 實例要求 E2EE（`required`），但帳號尚未啟用：暫停同步，等設定精靈。 */
    public data object SetupRequired : E2eeState

    /** 帳號已加密，但本機沒有這個 epoch 的 AMK：可以登入，同步暫停。 */
    public data class Locked(
        val epoch: Long,
        val mode: E2eeMode,
        val availableUnlocks: Set<E2eeUnlockMethod>,
    ) : E2eeState

    public data class Unlocked(val epoch: Long, val mode: E2eeMode) : E2eeState

    /**
     * 伺服器回報的加密等級比這台裝置確認過的弱（[reported] 為 null 代表「沒有加密」），而且不是這台裝置做的：同步暫停，
     * 不送任何內容、不刪金鑰。只有使用者在本機確認（[E2eeManager.confirmDowngrade]）才接受。[epoch] 是伺服器回報的值，
     * [signIn] 是看到它時的登入世代；確認綁定這三者。[fromOtherAccount]：目前的帳號自己沒有記錄，[recorded] 來自
     * 這台裝置在同一個伺服器用過的其他帳號（新帳號從沒加密也會如此，畫面要分開說明）。
     */
    public data class DowngradeSuspected(
        val recorded: E2eeMode,
        val reported: E2eeMode?,
        val epoch: Long,
        val signIn: Long,
        val fromOtherAccount: Boolean = false,
    ) : E2eeState

    /** 這個裝置的金鑰儲存不安全，拒絕啟用或解鎖（ADR §4.1）。 */
    public data class Unsupported(val reason: String) : E2eeState
}

/** 實例的 E2EE 政策（`features.e2ee`）。 */
public data class E2eePolicy(
    val mode: PolicyMode = PolicyMode.Optional,
    val blinding: BlindingPolicy = BlindingPolicy.User,
    val social: SocialPolicy = SocialPolicy.Disclose,
) {
    public enum class PolicyMode { Disabled, Optional, Required }
    public enum class BlindingPolicy { User, Required, Disabled }
    public enum class SocialPolicy { Disclose, Disabled }

    /** 這個政策下可以選的加密等級。 */
    public val allowedModes: Set<E2eeMode>
        get() = when {
            mode == PolicyMode.Disabled -> emptySet()
            blinding == BlindingPolicy.Required -> setOf(E2eeMode.Blinded)
            blinding == BlindingPolicy.Disabled -> setOf(E2eeMode.Standard)
            else -> setOf(E2eeMode.Standard, E2eeMode.Blinded)
        }

    internal companion object {
        fun from(wire: WireE2eePolicy): E2eePolicy = E2eePolicy(
            mode = when (wire.mode) {
                "disabled" -> PolicyMode.Disabled
                "required" -> PolicyMode.Required
                else -> PolicyMode.Optional
            },
            blinding = when (wire.blinding) {
                "required" -> BlindingPolicy.Required
                "disabled" -> BlindingPolicy.Disabled
                else -> BlindingPolicy.User
            },
            social = if (wire.social == "disabled") SocialPolicy.Disabled else SocialPolicy.Disclose,
        )
    }
}

/** 這個平台的金鑰儲存是否安全（Keystore、Keychain、DPAPI 等）。 */
public sealed interface SecureStorageStatus {
    public data object Supported : SecureStorageStatus
    public data class Unsupported(val reason: String) : SecureStorageStatus

    /** The store cannot be asked right now (a locked keychain): neither "supported" nor "unsupported"; nothing is decided and the question is asked again. */
    public data class Unavailable(val reason: String) : SecureStorageStatus
}

/**
 * 回報 AMK 能不能放進安全儲存。不安全時（iOS 退回明文檔、Linux 沒有鑰匙圈）拒絕啟用或解鎖，
 * 不自行發明本機金鑰的保護方式。
 */
public fun interface SecureStorageCapability {
    public suspend fun status(): SecureStorageStatus

    public companion object {
        /** 平台儲存一律安全（Android、macOS、Windows，以及測試）。 */
        public val Supported: SecureStorageCapability = SecureStorageCapability { SecureStorageStatus.Supported }
    }
}
