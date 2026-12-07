package dev.shinsou.kmp.sync.v3.e2ee

import dev.shinsou.kmp.crypto.e2ee.Base64Url
import dev.shinsou.kmp.files.KeyValueStore
import dev.shinsou.kmp.sync.v3.KeyValueSyncSecretStore
import dev.shinsou.kmp.sync.v3.SecretProtection
import dev.shinsou.kmp.sync.v3.SecureRead
import dev.shinsou.kmp.sync.v3.SecureStorageUnavailableException
import dev.shinsou.kmp.sync.v3.SessionKeyCleanup
import dev.shinsou.kmp.sync.v3.SyncSecretStore
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/** 一個還沒提交的轉換的新 AMK（ADR §11.5）。[epoch] 是它提交後要成為的 epoch，[id] 是轉換編號。 */
internal class PendingKey(val id: String, val epoch: Long, val amk: ByteArray)

/** [E2eeKeyStore.adoptPending] 的結果。 */
internal sealed interface Adopted {
    /** pending 金鑰成為 [epoch] 的使用中金鑰。 */
    data class Done(val epoch: Long) : Adopted

    /** 沒有這把 pending（沒存過、已經採用過，或已丟棄）。 */
    data object Missing : Adopted
}

/**
 * 每個（伺服器、使用者、epoch）一把使用中（active）的 AMK，存在 [KeyValueStore]。鍵名含 `credential`，所以各平台的
 * 儲存實作會把它導向安全儲存（Keystore、Keychain、DPAPI）；整份 map 放在同一個鍵下。
 *
 * 轉換到新 epoch 時，新的 AMK 在呼叫伺服器**之前**就以轉換編號為鍵存成 pending（[savePending]）：回應遺失或程式被結束時，
 * 用同一個編號查詢結果，已提交就 [adoptPending] 成 active，已中止或逾期就 [discardPending]，所以伺服器已採用的 AMK 不會因為一次逾時而遺失。
 */
internal class E2eeKeyStore(private val secrets: SyncSecretStore) : SessionKeyCleanup {
    constructor(keyValues: KeyValueStore) : this(KeyValueSyncSecretStore(keyValues))

    private val mutex = Mutex()
    private val serializer = MapSerializer(String.serializer(), String.serializer())

    suspend fun load(serverUrl: String, userId: String, epoch: Long): ByteArray? = mutex.withLock {
        read()[entry(serverUrl, userId, epoch)]?.let(Base64Url::decode)?.takeIf { it.size == AMK_BYTES }
    }

    suspend fun save(serverUrl: String, userId: String, epoch: Long, amk: ByteArray): Unit = mutex.withLock {
        require(amk.size == AMK_BYTES) { "AMK must be 32 bytes" }
        requireProtected()
        write(read() + (entry(serverUrl, userId, epoch) to Base64Url.encode(amk)))
    }

    /** 轉換開始之前存下新 AMK（以轉換編號為鍵；不動其他轉換的 pending 金鑰，ADR §11.13.6）。 */
    suspend fun savePending(serverUrl: String, userId: String, id: String, epoch: Long, amk: ByteArray): Unit = mutex.withLock {
        require(amk.size == AMK_BYTES) { "AMK must be 32 bytes" }
        requireProtected()
        write(read() + (pendingPrefix(serverUrl, userId) + id to "$epoch.${Base64Url.encode(amk)}"))
    }

    /** [id] 的 pending 金鑰（不存在或讀不懂時為 null）。呼叫端用完要 destroy [PendingKey.amk]。 */
    suspend fun loadPending(serverUrl: String, userId: String, id: String): PendingKey? = mutex.withLock {
        read()[pendingPrefix(serverUrl, userId) + id]?.let { parsePending(id, it) }
    }

    /** 這個帳號所有 pending 金鑰的 (編號 → epoch)；孤兒清理用，不回傳金鑰本身。 */
    suspend fun pendingEpochs(serverUrl: String, userId: String): Map<String, Long> = mutex.withLock {
        val prefix = pendingPrefix(serverUrl, userId)
        read().entries.filter { it.key.startsWith(prefix) }.mapNotNull { (key, value) ->
            value.substringBefore('.').toLongOrNull()?.let { key.removePrefix(prefix) to it }
        }.toMap()
    }

    private fun parsePending(id: String, value: String): PendingKey? {
        val parts = value.split('.')
        val epoch = parts.getOrNull(0)?.toLongOrNull()
        val amk = parts.getOrNull(1)?.let(Base64Url::decode)?.takeIf { it.size == AMK_BYTES }
        return if (epoch != null && amk != null) PendingKey(id, epoch, amk) else null
    }

    /**
     * 伺服器已提交：[id] 的 pending 金鑰成為它那個 epoch 的使用中金鑰，**只清 epoch 更小的**使用中金鑰與這一把 pending；
     * 絕不刪 epoch 較大的（ADR §11.13.6）。pending 已經不在時回 [Adopted.Missing]（可能已經採用過了，呼叫端用 check 確認）。
     */
    suspend fun adoptPending(serverUrl: String, userId: String, id: String): Adopted = mutex.withLock {
        val all = read()
        val key = pendingPrefix(serverUrl, userId) + id
        val pending = all[key] ?: return@withLock Adopted.Missing
        val parts = pending.split('.')
        val epoch = parts.getOrNull(0)?.toLongOrNull() ?: return@withLock Adopted.Missing
        val amk = parts.getOrNull(1) ?: return@withLock Adopted.Missing
        val kept = all.filterKeys { it != key && activeEpoch(serverUrl, userId, it)?.let { e -> e >= epoch } != false }
        write(kept + (entry(serverUrl, userId, epoch) to amk))
        Adopted.Done(epoch)
    }

    /** 轉換已中止或逾期：丟掉 pending 金鑰（使用中的金鑰不動）。 */
    suspend fun discardPending(serverUrl: String, userId: String, id: String): Unit = mutex.withLock {
        val all = read()
        val key = pendingPrefix(serverUrl, userId) + id
        if (key in all) write(all - key)
    }

    /** 這個帳號使用中的金鑰有哪些 epoch（不含 pending）：清理的範圍與測試用，不回傳金鑰本身。 */
    suspend fun activeEpochs(serverUrl: String, userId: String): Set<Long> = mutex.withLock {
        read().keys.mapNotNull { activeEpoch(serverUrl, userId, it) }.toSet()
    }

    /** 這個帳號有沒有任何金鑰（使用中或 pending）：沒有就代表這台裝置從未持有過加密狀態。 */
    suspend fun hasAny(serverUrl: String, userId: String): Boolean = mutex.withLock {
        val prefix = accountPrefix(serverUrl, userId)
        read().keys.any { it.startsWith(prefix) }
    }

    /** 清掉這個帳號所有 epoch 的 AMK（登出）。 */
    suspend fun removeAccount(serverUrl: String, userId: String): Unit = mutex.withLock {
        val prefix = accountPrefix(serverUrl, userId)
        val all = read()
        val kept = all.filterKeys { !it.startsWith(prefix) }
        if (kept.size != all.size) write(kept)
    }

    /** 清掉這個帳號使用中、epoch 小於 [epoch] 的金鑰（pending 不動）。 */
    suspend fun removeActiveBelow(serverUrl: String, userId: String, epoch: Long): Unit = removeActive(serverUrl, userId) { it < epoch }

    /** 清掉這個帳號使用中、epoch 不大於 [epoch] 的金鑰（帳號已是沒有加密的 [epoch]、或重設之後；pending 不動）。 */
    suspend fun removeActiveUpTo(serverUrl: String, userId: String, epoch: Long): Unit = removeActive(serverUrl, userId) { it <= epoch }

    private suspend fun removeActive(serverUrl: String, userId: String, matches: (Long) -> Boolean): Unit = mutex.withLock {
        val all = read()
        val kept = all.filterKeys { key -> activeEpoch(serverUrl, userId, key)?.let(matches) != true }
        if (kept.size != all.size) write(kept)
    }

    /** 這個鍵若是這個帳號使用中的金鑰，它的 epoch；否則 null（別的帳號、pending）。 */
    private fun activeEpoch(serverUrl: String, userId: String, key: String): Long? {
        val prefix = accountPrefix(serverUrl, userId)
        if (!key.startsWith(prefix) || key.startsWith(pendingPrefix(serverUrl, userId))) return null
        return key.removePrefix(prefix).toLongOrNull()
    }

    /** 沒有系統保護的儲存（Linux 的 0600 檔案）不放 AMK（ADR-0015 §11.15.6 的第二道防線；第一道是 `SecureStorageCapability`）。 */
    private fun requireProtected() {
        if (secrets.protection == SecretProtection.PlainFile) throw E2eeUnsupportedStorageException("the credential store has no system protection")
    }

    /**
     * 暫時讀不到（[SecureRead.Unavailable]）丟 [SecureStorageUnavailableException]：呼叫端保留原狀，絕不當成「沒有金鑰」去重設。缺值與損毀才是空的
     * （損毀的內容由下一次寫入整份覆蓋；使用者用復原金鑰重新解鎖即可）。
     */
    private suspend fun read(): Map<String, String> = when (val result = secrets.read(KEY)) {
        is SecureRead.Present -> runCatching { Json.decodeFromString(serializer, result.value) }.getOrDefault(emptyMap())
        SecureRead.Missing, is SecureRead.Corrupt -> emptyMap()
        is SecureRead.Unavailable -> throw SecureStorageUnavailableException(result.reason, result.cause)
    }

    private suspend fun write(values: Map<String, String>) {
        if (values.isEmpty()) secrets.remove(KEY) else secrets.write(KEY, Json.encodeToString(serializer, values))
    }

    /** 沒有登入（沒有 `user_id`）：整份 AMK 都不該存在（§11.15.5，D22）。 */
    override suspend fun purgeAll(): Unit = mutex.withLock { secrets.remove(KEY) }

    /** 有登入：只保留這個帳號的條目，其他帳號沒刪掉的 AMK 在這裡清掉。 */
    override suspend fun retainOnly(serverUrl: String, userId: String): Unit = mutex.withLock {
        val prefix = accountPrefix(serverUrl, userId)
        val all = read()
        val kept = all.filterKeys { it.startsWith(prefix) }
        if (kept.size != all.size) write(kept)
    }

    private fun accountPrefix(serverUrl: String, userId: String) = "$serverUrl|$userId|"
    private fun pendingPrefix(serverUrl: String, userId: String) = accountPrefix(serverUrl, userId) + "pending|"
    private fun entry(serverUrl: String, userId: String, epoch: Long) = accountPrefix(serverUrl, userId) + epoch

    companion object {
        /** 含 `credential`：走安全儲存。 */
        const val KEY: String = "sync.v3.e2ee.credential.amk"
        private const val AMK_BYTES = 32
    }
}
