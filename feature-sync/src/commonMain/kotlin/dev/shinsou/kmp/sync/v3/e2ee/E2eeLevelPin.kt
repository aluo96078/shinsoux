package dev.shinsou.kmp.sync.v3.e2ee

import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.META_LOGIN_NAME
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.META_SERVER_URL
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.META_USER_ID
import dev.shinsou.kmp.sync.v3.SyncV3Store
import dev.shinsou.kmp.sync.v3.WireE2eeStatus

/**
 * 這台裝置對每個帳號（伺服器網址＋userId）確認過的加密等級（ADR-0015 §3.1）：伺服器單方面回報較弱的等級時，同步暫停。
 * 記在 `sync3_meta` 的 `e2ee.pin.` 鍵：`clearAll`（登出、換帳號）不清它。還沒記過的帳號（舊版升級）由 [E2eeRuntime.META_ENC]
 * 與使用中的金鑰即時推得，所以升級後第一次讀狀態就受保護。
 *
 * `none` 記錄另外記下確認時使用者**自己輸入**的登入名稱（`none\n<名稱>…`；正規化為去頭尾空白、小寫）：之後以別的名稱登入、
 * 伺服器卻回同一個 userId 時，不把它當作這次登入的記錄。沒有名稱的記錄（舊版）與沒有輸入名稱的登入（Passkey）照舊採用。
 */
internal class E2eeLevelPin(private val store: SyncV3Store, private val keyStore: E2eeKeyStore) {
    /** 確認過的等級。[inherited]：帳號自己沒有記錄，沿用同一個伺服器上其他帳號的。 */
    class Recorded(val mode: E2eeMode, val inherited: Boolean)

    /**
     * 確認過的等級；null 代表沒加密。[serverUrl]、[userId] 要是目前登入的帳號（推得時讀的是它的 meta）。
     * 帳號自己沒有任何記錄時，以同一個 [serverUrl] 其他帳號記過的最高等級當作它的記錄：伺服器換一個 userId
     * 不能讓這台裝置把書庫當成新帳號的明文內容上傳。
     */
    @Suppress("ReturnCount") // The account's own record, what its data says, then the other accounts of the server.
    suspend fun recorded(serverUrl: String, userId: String): Recorded? {
        stored(serverUrl, userId)?.let { value ->
            E2eeMode.fromWire(value)?.let { return Recorded(it, inherited = false) }
            // Explicitly "none" (or a level of a newer version) for this login: nothing to protect. Someone else's "none" counts as no record.
            if (level(value) != NONE || isOwnNone(value)) return null
        }
        derived(serverUrl, userId)?.let { return Recorded(it, inherited = false) }
        return highestOfServer(serverUrl)?.let { Recorded(it, inherited = true) }
    }

    /** 還沒寫過記錄時，由目前帳號的 meta 與使用中的金鑰推得（pending 金鑰屬於可能永遠不會提交的變更，不算）。 */
    private suspend fun derived(serverUrl: String, userId: String): E2eeMode? =
        store.meta(E2eeRuntime.META_ENC)?.let(E2eeMode::fromWire)
            ?: E2eeMode.Standard.takeIf { keyStore.activeEpochs(serverUrl, userId).isNotEmpty() }

    /** 這台裝置明確確認過（或自己造成）這個登入的帳號沒有加密；和「沒有記錄」不同。 */
    fun acceptedNone(serverUrl: String, userId: String): Boolean = stored(serverUrl, userId)?.let { level(it) == NONE && isOwnNone(it) } == true

    private fun isOwnNone(value: String): Boolean {
        val names = value.split(NAME_SEPARATOR).drop(1)
        val current = loginName()
        return names.isEmpty() || current == null || current in names
    }

    private fun loginName(): String? = store.meta(META_LOGIN_NAME)?.takeIf { it.isNotEmpty() }

    private fun level(value: String): String = value.substringBefore(NAME_SEPARATOR)

    /**
     * 網址要完全相同（`https://a.com` 不含 `https://a.com:8443`），所以在這裡比，不用 SQL 的 LIKE。userId 由伺服器決定、可能含 `|`：
     * 以「網址＋`|`」開頭比對（網址裡的 `|` 在鍵裡寫成 `%7C`，分隔字元因此不會混淆）。
     */
    private fun highestOfServer(serverUrl: String): E2eeMode? = store.metaWithPrefix(PREFIX)
        .filter { (key, _) -> key.startsWith(serverPrefix(serverUrl)) }
        .mapNotNull { (_, value) -> E2eeMode.fromWire(value) }
        .maxByOrNull { it.ordinal }

    /** 本機採用了 [encryption]（線上字串）。沒記過的明文帳號不寫任何東西；不認得的等級不記。 */
    fun record(serverUrl: String, userId: String, encryption: String) {
        if (encryption != NONE && E2eeMode.fromWire(encryption) == null) return
        if (level(stored(serverUrl, userId) ?: NONE) != encryption) write(serverUrl, userId, encryption)
    }

    /** 使用者在本機接受（或自己重設）：一定寫下，即使是 `none`（舊金鑰還沒清掉時不能又推得加密）。 */
    fun accept(serverUrl: String, userId: String, encryption: String) {
        write(serverUrl, userId, encryption)
        clearReset()
    }

    /** `none` 保留先前確認過的登入名稱，並加上這次的。 */
    private fun write(serverUrl: String, userId: String, encryption: String) {
        val value = if (encryption == NONE) {
            val earlier = stored(serverUrl, userId)?.takeIf { level(it) == NONE }?.split(NAME_SEPARATOR)?.drop(1).orEmpty()
            (listOf(NONE) + (earlier + listOfNotNull(loginName())).distinct()).joinToString(NAME_SEPARATOR.toString())
        } else {
            encryption
        }
        store.setMeta(key(serverUrl, userId), value)
    }

    /** 在清掉同步資料表（登出、換帳號）或啟動之前，把目前帳號推得的等級寫下來。 */
    suspend fun remember() {
        val url = store.meta(META_SERVER_URL) ?: return
        val userId = store.meta(META_USER_ID) ?: return
        // Only what is this account's own: a level taken from another account is not written for it without the user.
        if (stored(url, userId) == null) derived(url, userId)?.let { record(url, userId, it.wire) }
    }

    /** 這台裝置要重設 epoch [fromEpoch] 的帳號：送出前寫下，回應遺失時仍認得是自己做的。 */
    fun noteReset(serverUrl: String, userId: String, fromEpoch: Long) {
        store.setMeta(META_RESET_INTENT, "$fromEpoch|$serverUrl|$userId")
    }

    fun clearReset() {
        if (store.meta(META_RESET_INTENT) != null) store.setMeta(META_RESET_INTENT, null)
    }

    /** [status] 正是這台裝置送出的那次重設的結果。帳號仍加密、epoch 沒動代表重設沒有發生：忘掉意圖。 */
    @Suppress("ReturnCount") // No intent, or one of another account: not ours.
    fun resetCovers(serverUrl: String, userId: String, status: WireE2eeStatus): Boolean {
        val intent = store.meta(META_RESET_INTENT) ?: return false
        val from = intent.substringBefore('|').toLongOrNull()
        val mine = from != null && intent.substringAfter('|') == "$serverUrl|$userId"
        if (!mine) return false
        if (status.encryption != NONE && status.epoch <= from) clearReset()
        return status.encryption == NONE && status.epoch == from + 1 && status.lastResetEpoch == status.epoch
    }

    private fun stored(serverUrl: String, userId: String): String? = store.meta(key(serverUrl, userId))

    private fun serverPrefix(serverUrl: String) = "$PREFIX${serverUrl.replace("|", "%7C")}|"

    private fun key(serverUrl: String, userId: String) = serverPrefix(serverUrl) + userId

    companion object {
        /** 和 `clearMeta` 的例外一致（SyncV3.sq）。 */
        const val PREFIX: String = "e2ee.pin."
        private const val META_RESET_INTENT = "e2ee.reset_intent"
        private const val NONE = "none"
        private const val NAME_SEPARATOR = '\n'

        /** 等級高低：none < e2ee < e2ee_blinded；不認得的回 null。 */
        fun rank(encryption: String): Int? = if (encryption == NONE) 0 else E2eeMode.fromWire(encryption)?.let { it.ordinal + 1 }
    }
}
