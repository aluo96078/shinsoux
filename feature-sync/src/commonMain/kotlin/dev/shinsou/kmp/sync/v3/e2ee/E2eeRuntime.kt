package dev.shinsou.kmp.sync.v3.e2ee

import dev.shinsou.kmp.crypto.e2ee.Keyring
import dev.shinsou.kmp.logging.Log
import dev.shinsou.kmp.sync.v3.UnverifiedRange
import dev.shinsou.kmp.sync.v3.SyncV3Store
import dev.shinsou.kmp.sync.v3.WireRecord
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlin.concurrent.Volatile

/** 這次同步週期加解密所依據的帳號狀態：[mode]（`none`、`e2ee`、`e2ee_blinded`）、[epoch] 與對應的 [cipher]（明文帳號為 null）。 */
internal class E2eeGate(val mode: String, val epoch: Long, val cipher: SyncCipher?) {
    /** `Shinsou-E2EE-Epoch` 標頭的值：伺服器據此確認帳號的狀態沒有在週期進行中被別台裝置改掉。 */
    val epochState: String get() = "$mode:$epoch"
}

/** 向伺服器讀到的帳號加密資料（`GET /me/e2ee`），整組一次發布。 */
internal data class E2eeAccount(
    val encryption: String,
    val epoch: Long,
    val keyring: Keyring?,
    val keyringVersion: Long,
    /** The epoch of the account's last reset (0: never); null when the server did not say. */
    val lastResetEpoch: Long? = null,
)

/** 一次發布的完整 E2EE 狀態：同步路徑只讀這個不可變的值，不會看到只更新了一半的狀態。 */
internal class E2eeView(val state: E2eeState, val account: E2eeAccount?, val cipher: SyncCipher?)

/**
 * 這台裝置的 E2EE 即時狀態，推送與拉取共用：目前的 [SyncCipher]、伺服器告知的 epoch 與 keyring。
 * 同步路徑只從 [openGate] 取得「可以送什麼」：明文（伺服器明確回報帳號沒加密）、密文，或擋下（絕不送明文）。
 * 狀態以 [E2eeView] 一次性發布；還沒向伺服器確認過之前是 [E2eeState.Unknown]，同步暫停。
 */
internal class E2eeRuntime {
    private val mutableState = MutableStateFlow<E2eeState>(E2eeState.Unknown)
    val state: StateFlow<E2eeState> = mutableState.asStateFlow()

    private val mutablePolicy = MutableStateFlow<E2eePolicy?>(null)
    val policy: StateFlow<E2eePolicy?> = mutablePolicy.asStateFlow()

    @Volatile private var view: E2eeView = E2eeView(E2eeState.Unknown, null, null)

    private val mutableUnverified = MutableStateFlow(false)

    /**
     * True while an epoch change could not be told from a reset (the server did not say): the local data was kept as it is. It is
     * derived from the persisted range (meta `e2ee.unverified`, [publishUnverified]), so the warning is still there after a restart.
     */
    val epochChangeUnverified: StateFlow<Boolean> = mutableUnverified.asStateFlow()

    fun publishUnverified(range: UnverifiedRange?) {
        mutableUnverified.value = range != null
    }

    private val mutableTransition = MutableStateFlow<E2eeTransitionInfo?>(null)

    /** The account's running (`staging`) transition, from the last `GET /me/e2ee`; own or another device's. */
    val transition: StateFlow<E2eeTransitionInfo?> = mutableTransition.asStateFlow()

    fun publishTransition(info: E2eeTransitionInfo?) {
        mutableTransition.value = info
    }

    /** The stream said a transition started or closed: the next cycle reads the account's state again (not blocking sync meanwhile). */
    @Volatile var transitionHint: Boolean = false

    /** 下一個同步週期開頭要重新向伺服器確認（行程剛啟動、讀取失敗、伺服器回了狀態不符）。 */
    @Volatile var stale: Boolean = true

    val cipher: SyncCipher? get() = view.cipher
    val account: E2eeAccount? get() = view.account

    /** 這個行程是否已經向伺服器確認過帳號的加密狀態，而且確認的結果沒有被推翻。 */
    val known: Boolean get() = !stale && view.account != null

    /** 伺服器上目前的 epoch 與 keyring（最後一次 `GET /me/e2ee`）。 */
    val serverEpoch: Long get() = view.account?.epoch ?: 0
    val encryption: String get() = view.account?.encryption ?: "none"
    val keyring: Keyring? get() = view.account?.keyring
    val keyringVersion: Long get() = view.account?.keyringVersion ?: 0
    val lastResetEpoch: Long? get() = view.account?.lastResetEpoch

    /** 盲化模式：作品描述與記錄鍵都不能明文送出。 */
    val blinded: Boolean get() = view.cipher?.blinded == true

    /**
     * 推送與拉取前呼叫：回傳 [E2eeGate]（明文帳號的 cipher 為 null），其他狀態一律丟 [E2eeSyncPausedException]，
     * 所以只有伺服器明確回報 `none` 的帳號才會送出明文。
     */
    fun openGate(): E2eeGate {
        val current = view
        val account = current.account
        val cipher = current.cipher
        return when {
            account == null || stale -> throw E2eeSyncPausedException(current.state)
            current.state == E2eeState.Off && account.encryption == "none" -> E2eeGate("none", account.epoch, null)
            current.state is E2eeState.Unlocked && cipher != null &&
                account.encryption == cipher.mode.wire && account.epoch == cipher.epoch -> E2eeGate(cipher.mode.wire, cipher.epoch, cipher)
            else -> throw E2eeSyncPausedException(current.state)
        }
    }

    /** 一次換上新的狀態、帳號資料與 cipher（舊的 cipher 的子金鑰會清除）；沒給的部分維持不變。 */
    fun publish(state: E2eeState, account: E2eeAccount? = view.account, cipher: SyncCipher? = view.cipher) {
        val old = view.cipher
        view = E2eeView(state, account, cipher)
        mutableState.value = state
        if (old != null && old !== cipher) old.close()
    }

    /** 只換 keyring 與它的版本（wrap 增刪之後），狀態與 cipher 不動。 */
    fun replaceKeyring(keyring: Keyring, version: Long) {
        val current = view
        val account = current.account ?: return
        view = E2eeView(current.state, account.copy(keyring = keyring, keyringVersion = version), current.cipher)
    }

    fun publishPolicy(policy: E2eePolicy?) {
        mutablePolicy.value = policy
    }

    /** 登出或換帳號：忘掉一切。 */
    fun reset() {
        publish(E2eeState.Unknown, null, null)
        stale = true
        transitionHint = false
        publishPolicy(null)
        publishTransition(null)
    }

    companion object {
        const val META_CORRUPT_FIELDS: String = "e2ee_corrupt_fields"
        const val META_SKIPPED_RECORDS: String = "e2ee_skipped_records"
        const val META_APPLIED_EPOCH: String = "e2ee_applied_epoch"

        /** 最後一次讀到的帳號加密等級與 epoch（明文帳號不寫）：重新啟動後先還原狀態用。 */
        const val META_ENC: String = "e2ee_enc"
        const val META_ENC_EPOCH: String = "e2ee_enc_epoch"
    }
}

/** [openRecords] 的結果：明文記錄（鍵已還原成標準鍵）與每筆記錄對應的線上鍵。 */
internal class InboundRecords(
    val records: List<WireRecord>,
    /** 盲化模式：`(kind, 標準鍵)` 對應的線上鍵；其他模式為空。 */
    val remoteKeys: Map<Pair<String, String>, String>,
    val corruptFields: Int,
    val skippedRecords: Int,
    /** 解不開而被捨棄的欄位名稱，依記錄（標準鍵）；合併時本機原有的值要保留，不能因此消失。 */
    val corruptNames: Map<Pair<String, String>, List<String>> = emptyMap(),
    val naming: Naming = Naming(),
) {
    /** Of the skipped records, how many are alive on the server (a tombstone that cannot be identified harms nobody). */
    val skippedLive: Int get() = naming.skippedLive

    /** Tombstones of a blinded account (no `ident`) named by deriving the wire key from a local record: applied, but not counted as "seen". */
    val derivedKeys: Set<Pair<String, String>> get() = naming.derivedKeys
}

/** What was learned about naming blinded records beyond the `ident`. */
internal class Naming(val skippedLive: Int = 0, val derivedKeys: Set<Pair<String, String>> = emptySet())

/**
 * 解開伺服器送來的記錄（e2ee.md §4）：盲化模式用 `ident` 還原標準鍵與作品；解不開的欄位只捨棄該欄位；
 * `ident` 解不開又查不到本機對應的記錄整筆略過。[cipher] 為 null 時原樣回傳。
 */
internal fun openRecords(records: List<WireRecord>, cipher: SyncCipher?, store: SyncV3Store): InboundRecords {
    if (cipher == null) return InboundRecords(records, emptyMap(), 0, 0)
    val opening = Opening(cipher, store)
    val out = ArrayList<WireRecord>(records.size)
    for (wr in records) opening.open(wr)?.let(out::add)
    return InboundRecords(out, opening.remoteKeys, opening.corrupt, opening.skipped, opening.corruptNames, Naming(opening.skippedLive, opening.derived))
}

/** The state of opening one batch of records. */
private class Opening(private val cipher: SyncCipher, private val store: SyncV3Store) {
    val corruptNames = HashMap<Pair<String, String>, List<String>>()
    val remoteKeys = HashMap<Pair<String, String>, String>()
    val derived = HashSet<Pair<String, String>>()
    var corrupt = 0
    var skipped = 0
    var skippedLive = 0
    private val localWireKeys = HashMap<String, Map<String, String>>()

    /** The record as stored here (standard key, opened fields), or null when it cannot be identified. */
    fun open(wr: WireRecord): WireRecord? {
        var standardKey = wr.key
        var work = wr.work
        var unitRemoteId = wr.unitRemoteId
        if (cipher.blinded) {
            val envelope = (wr.fields[SyncCipher.IDENT_FIELD] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            val clock = wr.clocks[SyncCipher.IDENT_FIELD]
            val ident = if (envelope != null && clock != null) cipher.openIdent(wr.kind, wr.key, envelope, clock) else null
            val known = ident?.key ?: store.standardKey(wr.kind, wr.key) ?: derive(wr, envelope)
            if (known == null) {
                skipped++
                if (wr.deleted?.value != true) skippedLive++
                Log.warn("Sync") { "An encrypted sync record could not be identified; skipping it" }
                return null
            }
            if (ident == null && envelope != null) corrupt++
            standardKey = known
            if (ident != null) {
                work = ident.work
                unitRemoteId = ident.unitRemoteId
            }
            remoteKeys[wr.kind to standardKey] = wr.key
        }
        val payload = JsonObject(wr.fields.filterKeys { it != SyncCipher.IDENT_FIELD })
        val opened = cipher.openFields(wr.kind, wr.key, payload, wr.clocks)
        corrupt += opened.corrupt.size
        if (opened.corrupt.isNotEmpty()) corruptNames[wr.kind to standardKey] = opened.corrupt
        return wr.copy(key = standardKey, work = work, unitRemoteId = unitRemoteId, fields = JsonObject(opened.fields))
    }

    /** A tombstone carries no `ident`: it is named by the local record whose blinded key it is (reverse-derived from the local standard keys). */
    private fun derive(wr: WireRecord, envelope: String?): String? {
        if (envelope != null || wr.deleted?.value != true) return null
        val known = localWireKeys.getOrPut(wr.kind) { store.recordKeys(wr.kind).associateBy { cipher.wireKey(wr.kind, it) } }[wr.key]
        if (known != null) derived += wr.kind to known
        return known
    }
}
