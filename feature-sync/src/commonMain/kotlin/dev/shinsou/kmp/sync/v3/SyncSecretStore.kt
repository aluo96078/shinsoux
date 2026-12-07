package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.files.KeyValueStore
import dev.shinsou.kmp.concurrent.runCatchingCancellable

/**
 * 一次憑證讀取的結果（ADR-0015 §11.15.1）：缺值、損毀（永遠讀不回來）、暫時不可用（之後可能可以）是三件不同的事。只有「確認缺值」或「確認損毀」
 * 才能造成 expire 或重建；「暫時不可用」永遠保留原值、丟出可重試的錯誤。
 */
public sealed interface SecureRead {
    public class Present(public val value: String) : SecureRead {
        override fun toString(): String = "Present(***)"
    }

    public data object Missing : SecureRead

    public class Corrupt(public val reason: String, public val cause: Throwable? = null) : SecureRead

    public class Unavailable(public val reason: String, public val cause: Throwable? = null) : SecureRead
}

/** 這個儲存有沒有系統的保護：Linux 與沒有 Keychain 的環境是明文檔案（0600），端對端加密因此不能啟用。 */
public enum class SecretProtection { Protected, PlainFile }

/** 同步憑證的儲存（ADR-0015 §11.15.1）：讀取結果是三態，寫入與刪除失敗一律丟 [SecureStorageUnavailableException]。 */
public interface SyncSecretStore {
    public val protection: SecretProtection

    public suspend fun read(key: String): SecureRead

    /** 成功才返回；失敗一律丟 [SecureStorageUnavailableException]。 */
    public suspend fun write(key: String, value: String)

    /** 刪除不存在的鍵視為成功；其他失敗丟 [SecureStorageUnavailableException]。 */
    public suspend fun remove(key: String)
}

/** 平台的安全儲存現在讀不到或寫不了（不是：沒有這個值）。 */
public class SecureStorageUnavailableException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** 憑證讀得到位元組但永遠讀不回來（金鑰失效、資料損毀）。 */
internal class SecretCorruptException(val key: String, val read: SecureRead.Corrupt) : Exception("The stored secret $key is corrupt: ${read.reason}", read.cause)

internal suspend fun SyncSecretStore.readOrThrow(key: String): String? = when (val result = read(key)) {
    is SecureRead.Present -> result.value
    SecureRead.Missing -> null
    is SecureRead.Corrupt -> throw SecretCorruptException(key, result)
    is SecureRead.Unavailable -> throw SecureStorageUnavailableException(result.reason, result.cause)
}

/**
 * 把一般的 [KeyValueStore]（測試、或沒有分類能力的實作）當成 [SyncSecretStore]：沒有值是 [SecureRead.Missing]，讀取丟出例外一律是
 * [SecureRead.Unavailable]（沒有證據證明它永遠壞掉）。
 */
public class KeyValueSyncSecretStore(
    private val keyValues: KeyValueStore,
    override val protection: SecretProtection = SecretProtection.Protected,
) : SyncSecretStore {
    override suspend fun read(key: String): SecureRead = runCatchingCancellable { keyValues.getString(key) }
        .fold({ value -> value?.let(SecureRead::Present) ?: SecureRead.Missing }, { SecureRead.Unavailable("The store could not be read", it) })

    // Writes and removals pass the store's own exception through: this adapter is for stores that have no classification of their own.
    override suspend fun write(key: String, value: String) {
        keyValues.putString(key, value)
    }

    override suspend fun remove(key: String) {
        keyValues.remove(key)
    }
}
