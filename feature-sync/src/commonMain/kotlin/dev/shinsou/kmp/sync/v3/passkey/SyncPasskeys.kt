package dev.shinsou.kmp.sync.v3.passkey

import dev.shinsou.kmp.sync.v3.SyncServerAddress
import dev.shinsou.kmp.sync.v3.WirePasskey
import dev.shinsou.kmp.sync.v3.WireUser

/** 新增 Passkey（或為已有的 Passkey 加入 PRF 解鎖）的結果。 */
public data class PasskeyEnrollment(
    /** 這把 Passkey 的 credentialId（b64u）。 */
    val credentialId: String,
    /** keyring 已加入這把 Passkey 的 PRF wrap：之後能用它解鎖加密。 */
    val prfWrapped: Boolean,
)

/** 用瀏覽器交接完成的 Passkey 動作：登入、註冊、新增、PRF 解鎖與近期驗證（ADR-0015 §6.6）。 */
public interface SyncPasskeys {
    /** 這個裝置、這個版本能不能執行 Passkey 交接；UI 據此顯示或隱藏 Passkey 按鈕。 */
    public val passkeySupported: Boolean

    /** 用 Passkey 登入。帳號已加密且回傳了 PRF 結果時，直接解鎖；否則停在 Locked。 */
    public suspend fun signInWithPasskey(address: SyncServerAddress): Result<Unit>

    /** 用 Passkey 建立只有 Passkey 的帳號（使用者名稱等在瀏覽器頁面輸入）。 */
    public suspend fun registerWithPasskey(address: SyncServerAddress): Result<Unit>

    /** 為已登入的帳號新增一把 Passkey；帳號已解鎖且認證器支援 PRF 時一併加入 PRF 解鎖。 */
    public suspend fun enrollPasskey(): Result<PasskeyEnrollment>

    /**
     * 帳號已解鎖時，用 Passkey 的 PRF 加入「用這把 Passkey 解鎖」。[credentialId] 不為 null 時，
     * 瀏覽器選到別把 Passkey 就視為失敗。
     */
    public suspend fun enrollPrfUnlock(credentialId: String? = null): Result<PasskeyEnrollment>

    /** 帳號鎖定時，用 PRF Passkey 解鎖加密。 */
    public suspend fun unlockWithPasskey(): Result<Unit>

    /** 用 Passkey 取得 5 分鐘的近期驗證，取代密碼。 */
    public suspend fun reauthWithPasskey(): Result<Unit>
}

/** 帳號的 Passkey 清單與密碼設定。 */
public interface SyncPasskeyAccount {
    /** 目前帳號（`hasPassword`、`passkeyCount`）。 */
    public suspend fun account(): Result<WireUser>

    public suspend fun listPasskeys(): Result<List<WirePasskey>>

    public suspend fun renamePasskey(id: String, name: String): Result<WirePasskey>

    /** 刪除要近期驗證（`ReauthRequiredException`）；最後一種登入方式會被伺服器擋下（`last_login_method`）。 */
    public suspend fun deletePasskey(id: String): Result<Unit>

    /** 有密碼的帳號帶 [currentPassword]；只用 Passkey 的帳號設定第一個密碼需要近期驗證。 */
    public suspend fun setPassword(newPassword: String, currentPassword: String?): Result<Unit>

    /** 改為只用 Passkey：需要近期驗證與至少一把 Passkey。 */
    public suspend fun removePassword(): Result<Unit>

    /** 用密碼取得近期驗證。 */
    public suspend fun reauthWithPassword(password: String): Result<Unit>
}

/** 兩組 Passkey 介面合在一起：同步服務的 [SyncPasskeyHost.passkeys] 回傳它。 */
public interface SyncPasskeyServices : SyncPasskeys, SyncPasskeyAccount

/** 同步服務是否帶有 Passkey 元件（和 `SyncEncryption.e2ee` 一樣，UI 以型別檢查取用）。 */
public interface SyncPasskeyHost {
    public val passkeys: SyncPasskeyServices
}
