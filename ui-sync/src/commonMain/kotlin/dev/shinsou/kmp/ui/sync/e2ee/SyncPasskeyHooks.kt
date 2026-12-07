package dev.shinsou.kmp.ui.sync.e2ee

import dev.shinsou.kmp.sync.v3.e2ee.E2eeManager
import dev.shinsou.kmp.sync.v3.passkey.SyncPasskeyServices

/**
 * [E2eePasskeyHooks] 的實作：把端對端加密 UI 的 Passkey 動作接到同步服務（[SyncPasskeyServices]）。服務沒有支援 Passkey 的平台元件時 [supported] 為 false，按鈕不顯示。
 */
public class SyncPasskeyHooks(private val passkeys: SyncPasskeyServices) : E2eePasskeyHooks {
    override val supported: Boolean get() = passkeys.passkeySupported

    override suspend fun reauthenticate(): Result<Unit> = passkeys.reauthWithPasskey()

    // 服務持有同一個 E2eeManager；這裡不需要另外傳入。
    override suspend fun unlock(manager: E2eeManager): Result<Unit> = passkeys.unlockWithPasskey()

    override suspend fun addUnlock(manager: E2eeManager): Result<Unit> = passkeys.enrollPrfUnlock().map { }

    override suspend fun hasPassword(): Boolean = passkeys.account().getOrNull()?.hasPassword ?: true
}
