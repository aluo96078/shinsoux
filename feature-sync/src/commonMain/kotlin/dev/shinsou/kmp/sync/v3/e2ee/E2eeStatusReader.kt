package dev.shinsou.kmp.sync.v3.e2ee

import dev.shinsou.kmp.crypto.SodiumPrimitives
import dev.shinsou.kmp.crypto.e2ee.E2ee
import dev.shinsou.kmp.crypto.e2ee.Keyring
import dev.shinsou.kmp.logging.Log
import dev.shinsou.kmp.sync.v3.SyncApiException
import dev.shinsou.kmp.sync.v3.SyncSessionTokens
import dev.shinsou.kmp.sync.v3.SyncV3Context
import dev.shinsou.kmp.sync.v3.WireE2eePolicy
import dev.shinsou.kmp.sync.v3.WireE2eeStatus

/**
 * 讀到的伺服器狀態，以及由它算出的完整新狀態（[state]、[cipher]），由 [E2eeManager] 一次發布。
 * 這台裝置發起的轉換已提交但還沒採用（回應遺失、提交後被結束）由 [E2eeManager] 在鎖內以日誌結算（[TransitionSettler.settleCommittingLocked]）；
 * 沒有日誌列的孤兒 pending 金鑰也由它在讀到權威狀態之後處理（[TransitionSettler.forgetOrphans]，§11.14.5(b)）。讀取者不決定採用。
 */
internal class E2eeReading(
    val status: WireE2eeStatus,
    val policy: E2eePolicy,
    val state: E2eeState,
    val cipher: SyncCipher?,
)

/**
 * 向伺服器讀取帳號的加密狀態（`GET /me/e2ee`）並算出這台裝置的狀態：對照本機的 AMK 與 keyring 的驗證碼、處理舊版伺服器。
 * 只讀，不發布也不刪除任何東西（發布與金鑰清理由呼叫端在鎖內完成）。這台裝置發起的轉換由 [E2eeTransitionRunner] 管理，這裡只在一個地方碰到它：
 * 轉換已經提交、但這台裝置還沒採用新金鑰時（回應遺失、程式在提交後被結束），回報 pending 金鑰（check 相符）是採用的候選。
 */
internal class E2eeStatusReader(
    context: SyncV3Context,
    private val tokens: SyncSessionTokens,
    private val keyStore: E2eeKeyStore,
    private val secureStorage: SecureStorageCapability,
    private val pin: E2eeLevelPin,
) {
    private val store = context.store
    private val api = context.api
    private val runtime = context.e2ee

    suspend fun read(url: String, userId: String, generation: Long): E2eeReading {
        val status = readStatus(url, userId, generation)
        requireConsistent(status)
        return interpret(url, userId, status)
    }

    /** 已讀到的 [status] 算出這台裝置的狀態（採用之後再算一次用）。 */
    suspend fun interpret(url: String, userId: String, status: WireE2eeStatus): E2eeReading {
        val policy = E2eePolicy.from(status.policy)
        val mode = E2eeMode.fromWire(status.encryption)
        val storage = secureStorage.status()
        return when {
            storage is SecureStorageStatus.Unavailable -> E2eeReading(status, policy, E2eeState.Unknown, null)
            status.encryption == "none" -> {
                // 這個帳號已沒有加密：不再需要金鑰（舊的清理由呼叫端依 §11.13.6 在鎖內做，這裡不刪任何東西）。
                val state = when {
                    policy.mode != E2eePolicy.PolicyMode.Required -> E2eeState.Off
                    storage is SecureStorageStatus.Unsupported -> E2eeState.Unsupported(storage.reason)
                    else -> E2eeState.SetupRequired
                }
                E2eeReading(status, policy, state, null)
            }
            // 不認得的加密等級（比這個版本新）：同步暫停，絕不當成明文。
            mode == null -> E2eeReading(status, policy, E2eeState.Unknown, null)
            storage is SecureStorageStatus.Unsupported -> E2eeReading(status, policy, E2eeState.Unsupported(storage.reason), null)
            else -> {
                val resolved = stateForEncrypted(url, userId, status.epoch, mode, status.keyring)
                E2eeReading(status, policy, resolved.state, resolved.cipher)
            }
        }
    }

    /**
     * `GET /me/e2ee`。舊版（v1）伺服器沒有這個端點而回 404：只有確認伺服器不支援 E2EE（`/.well-known/shinsou` 沒有
     * `features.e2ee`），而且這台裝置從沒有過加密狀態，才視為沒加密的帳號繼續明文同步；否則同步暫停，不送明文。
     */
    private suspend fun readStatus(url: String, userId: String, generation: Long): WireE2eeStatus {
        try {
            return tokens.authed(generation) { api.e2eeStatus(url, it) }
        } catch (error: SyncApiException) {
            if (error.status != HTTP_NOT_FOUND) throw error
            return legacyStatus(url, userId, error)
        }
    }

    private suspend fun legacyStatus(url: String, userId: String, missing: SyncApiException): WireE2eeStatus {
        if (api.instance(url).features.e2ee != null) throw missing
        // 確認過是加密帳號：照「伺服器回報沒加密」處理，由呼叫端擋下並請使用者確認（epoch 沿用本機的，不算回退）。
        val encrypted = pin.recorded(url, userId) != null
        // Accepted "none" (the user confirmed it here) is an answer, not an absent record: the keys it leaves behind are tidied as the state is adopted.
        val held = keyStore.hasAny(url, userId) || store.meta(E2eeRuntime.META_ENC) != null
        if (!encrypted && !pin.acceptedNone(url, userId) && held) {
            Log.warn("Sync") { "The server no longer offers end-to-end encryption but this device held an encrypted state; sync stays paused" }
            throw E2eeSyncPausedException(E2eeState.Unknown)
        }
        val known = runtime.account?.epoch ?: store.meta(E2eeRuntime.META_ENC_EPOCH)?.toLongOrNull() ?: 0L
        return WireE2eeStatus(encryption = "none", epoch = known, keyring = null, keyringVersion = 0, policy = WireE2eePolicy(mode = "disabled"))
    }

    /**
     * 回應必須自洽才採用：epoch 不得為負、也不得小於本機已知的 epoch（回退視為不一致）；加密帳號要有 keyring，而且 keyring 的
     * epoch 與 mode 和回應一致；沒加密的帳號不能帶 keyring。否則當成解析錯誤（同步暫停，本機的金鑰一個都不動）。
     */
    private fun requireConsistent(status: WireE2eeStatus) {
        val keyring = status.keyring
        val known = runtime.account?.epoch ?: store.meta(E2eeRuntime.META_ENC_EPOCH)?.toLongOrNull()
        val epochOk = status.epoch >= 0 && (known == null || status.epoch >= known)
        val bodyOk = if (status.encryption == "none") {
            keyring == null
        } else {
            E2eeMode.fromWire(status.encryption) == null || (keyring != null && keyring.epoch == status.epoch && keyring.mode == status.encryption)
        }
        if (!epochOk || !bodyOk) throw SyncApiException(HTTP_OK, "bad_response", "The server's encryption state is inconsistent")
    }

    /** [stateForEncrypted] 的結果：狀態與解鎖時要換上的 cipher。 */
    private data class Resolved(val state: E2eeState, val cipher: SyncCipher?)

    /** 加密帳號的狀態，以及（解鎖時）要換上的 cipher；沿用目前的 cipher 當它 epoch 與等級都沒變。 */
    private suspend fun stateForEncrypted(
        url: String,
        userId: String,
        epoch: Long,
        mode: E2eeMode,
        keyring: Keyring?,
    ): Resolved {
        SodiumPrimitives.initialize()
        return unlockedWithActiveKey(url, userId, epoch, mode, keyring)
            ?: Resolved(E2eeState.Locked(epoch, mode, unlockMethods(keyring)), null)
    }

    /** 本機存的 AMK 要和 keyring 的驗證碼對得上，才算解鎖。 */
    private suspend fun unlockedWithActiveKey(url: String, userId: String, epoch: Long, mode: E2eeMode, keyring: Keyring?): Resolved? {
        val amk = keyStore.load(url, userId, epoch) ?: return null
        try {
            val valid = keyring == null || E2ee.check(amk, userId, epoch) == keyring.check
            val current = runtime.cipher
            val cipher = if (current != null && current.epoch == epoch && current.mode == mode) current else SyncCipher(amk, userId, epoch, mode)
            return if (valid) Resolved(E2eeState.Unlocked(epoch, mode), cipher) else null
        } finally {
            SodiumPrimitives.destroy(amk)
        }
    }

    private fun unlockMethods(keyring: Keyring?): Set<E2eeUnlockMethod> {
        val methods = LinkedHashSet<E2eeUnlockMethod>()
        keyring?.wraps?.forEach { wrap ->
            when (wrap.type) {
                E2ee.WRAP_TYPE_RECOVERY -> methods += E2eeUnlockMethod.RecoveryKey
                E2ee.WRAP_TYPE_PASSPHRASE -> methods += E2eeUnlockMethod.Passphrase
                E2ee.WRAP_TYPE_PRF -> methods += E2eeUnlockMethod.Prf
            }
        }
        methods += E2eeUnlockMethod.Handoff
        return methods
    }

    private companion object {
        const val HTTP_NOT_FOUND = 404
        const val HTTP_OK = 200
    }
}
