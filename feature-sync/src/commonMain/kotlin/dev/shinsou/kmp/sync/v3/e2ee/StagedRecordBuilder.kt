package dev.shinsou.kmp.sync.v3.e2ee

import dev.shinsou.kmp.sync.v3.SyncKinds
import dev.shinsou.kmp.sync.v3.SyncV3Store
import dev.shinsou.kmp.sync.v3.SyncClockKeeper
import dev.shinsou.kmp.sync.v3.SyncWireJson
import dev.shinsou.kmp.sync.v3.WireRecord
import dev.shinsou.kmp.sync.v3.WireStagedRecord
import dev.shinsou.kmp.sync.v3.WireStagedSource
import dev.shinsou.kmp.sync.v3.WireWork
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** [StagedRecordBuilder.build] 的結果。 */
internal sealed interface StagedBuild {
    /**
     * 一筆可以上傳的完整暫存紀錄；[works] 是離開盲化時要一起上傳的作品描述；[addresses] 是這筆（含 [works] 與 `ident`）帶上去的套件庫網址，
     * 每次實際送出前都要再問一次閘門（docs/architecture/0017 I9）。
     */
    class Ready(val record: WireStagedRecord, val works: List<WireWork>, val localKey: String?, val addresses: Set<String> = emptySet()) : StagedBuild

    /** 同意只省略 [fields] 這些欄位：紀錄保留，其餘照常暫存。 */
    class ReadyOmittingFields(
        val record: WireStagedRecord,
        val works: List<WireWork>,
        val fields: Set<String>,
        val localKey: String?,
        val addresses: Set<String> = emptySet(),
    ) : StagedBuild

    /** 整筆省略（[auto]：不需使用者同意的盲化墓碑）。 */
    class Omitted(val record: WireStagedRecord, val auto: Boolean, val localKey: String?) : StagedBuild

    /** 有內容搬不過去：[required] 是必要的省略範圍；沒有使用者的同意，這筆什麼都不送。 */
    class NeedsConsent(val item: E2eeRejectedItem, val required: OmissionScope) : StagedBuild
}

/**
 * 把一筆來源紀錄（舊 epoch 的線上格式，來自 `GET …/source`）轉成暫存紀錄（新 epoch 的**完整狀態**，ADR §11.6、e2ee.md §10.3.5）：
 * 用舊 cipher 開啟欄位與 `ident`，得到標準鍵與作品描述（盲化來源沒有 `ident` 時，先查本機記下的遠端鍵，再用舊金鑰算本機紀錄的盲化鍵）；
 * 用新 cipher 以**原本的時鐘**封裝；`deleted` 與 `cleared` 逐字照抄；盲化目標另外建立 `ident`。[from]、[to] 為 null 代表沒有加密（`none`）。
 *
 * 大小與欄數不在這裡預檢：伺服器逐筆驗證並回 `rejected:too_large`（只有 `ident` 明文上限是用戶端的義務，e2ee.md §4.2）。
 */
internal class StagedRecordBuilder(
    private val store: SyncV3Store,
    private val clocks: SyncClockKeeper,
    private val from: E2eeMode?,
    private val to: E2eeMode?,
    private val oldCipher: SyncCipher?,
    private val newCipher: SyncCipher?,
) {
    /** 盲化鍵 → 標準鍵，依種類，第一次需要時才用舊 cipher 對本機的紀錄算出來（本機有的紀錄都找得回，不靠記下來的遠端鍵）。 */
    private val blindedIndex = HashMap<String, Map<String, String>>()

    /** 目標是盲化時用來封裝與建立 `ident` 的 cipher。 */
    private val blinding: SyncCipher? = newCipher.takeIf { to == E2eeMode.Blinded }

    /**
     * 開啟後的來源紀錄：[ident] 是它的身分（標準鍵、作品、`unitRemoteId`）；[unreadable] 是要省略的欄位名稱
     * （解不開、沒有時鐘，或與保留欄位 `ident` 同名）；[identClock] 是盲化來源的 `ident` 時鐘（`ident` 存在時），目標也是盲化時沿用它。
     */
    private class Opened(
        val ident: Ident,
        val fields: Map<String, JsonElement>,
        val unreadable: List<String>,
        val corrupt: Boolean,
        val identClock: String?,
    )

    /**
     * 一次算出這筆**全部**的問題，再依使用者對這個來源版本的同意 [consent] 決定（ADR §11.13.3）：必要範圍 R 是整筆（整筆層級的問題：認不出標準鍵、
     * `ident` 明文過大、離開盲化時作品描述不合法）或解不開的欄位集合，沒有問題時為 null。R 為 null 照常暫存；同意整筆就整筆省略
     * （照他看過的做）；同意的欄位集合恰好等於 R 就只省略那些欄位；其他一律要使用者決定。**同意不會被擴大**：欄位同意永遠不會變成整筆省略。
     */
    fun build(source: WireRecord, consent: OmissionScope?, mayLeave: (String) -> Boolean): StagedBuild {
        val ref = WireStagedSource(source.kind, source.key, source.seq)
        val opened = openedCache.remove(cacheKey(source)) ?: open(source) ?: return unidentified(source, ref, consent)
        val prepared = prepare(source, ref, opened, mayLeave)
        return decide(source, opened, prepared, requiredScope(opened, prepared), consent)
    }

    /** 已開啟、還沒建置的來源紀錄（[addressesOf] 開過的，[build] 取用）：同一筆不解密兩次。 */
    private val openedCache = HashMap<Triple<String, String, Long>, Opened>()

    private fun cacheKey(source: WireRecord) = Triple(source.kind, source.key, source.seq)

    /**
     * [source] 一旦照原樣搬過去會帶上去的套件庫網址（明文判斷，docs/architecture/0017）：作品描述的 `repositoryUrl`（`works` 或盲化的 `ident`）、
     * REPOSITORY 紀錄的網址（鍵與 `url` 欄位）、`package` 紀錄的 `repositoryUrl`。開過的紀錄留給 [build] 用。
     */
    fun addressesOf(source: WireRecord): Set<String> {
        val opened = open(source) ?: return emptySet()
        openedCache[cacheKey(source)] = opened
        return carriedAddresses(source.kind, opened) + listOfNotNull(opened.ident.work?.repositoryUrl)
    }

    /** 不再需要的開啟結果（一頁處理完）。 */
    fun forgetOpened() {
        openedCache.clear()
    }

    /** The repository addresses that are the record itself (a repository record) or one of its fields (a package): they cannot be left out of it. */
    private fun carriedAddresses(kind: String, opened: Opened): Set<String> {
        fun text(name: String) = (opened.fields[name] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        return when (kind) {
            SyncKinds.REPOSITORY -> setOfNotNull(opened.ident.key, text(REPOSITORY_URL_FIELD))
            SyncKinds.PACKAGE -> setOfNotNull(text(PACKAGE_REPOSITORY_FIELD))
            else -> emptySet()
        }
    }

    /** What has to be left out for this record to move at all: the whole record, some of its fields, or nothing (null). */
    private fun requiredScope(opened: Opened, prepared: Prepared): OmissionScope? = when {
        prepared.record == null || prepared.problems.isNotEmpty() -> OmissionScope.Whole
        opened.unreadable.isNotEmpty() -> OmissionScope.fields(opened.unreadable)
        else -> null
    }

    private fun decide(source: WireRecord, opened: Opened, prepared: Prepared, required: OmissionScope?, consent: OmissionScope?): StagedBuild {
        val record = prepared.record
        return when {
            required == null && record != null -> StagedBuild.Ready(record, prepared.works, opened.ident.key, prepared.addresses)
            consent == OmissionScope.Whole -> StagedBuild.Omitted(omission(source), auto = false, localKey = opened.ident.key)
            required is OmissionScope.Fields && consent == required && record != null ->
                StagedBuild.ReadyOmittingFields(record, prepared.works, required.names, opened.ident.key, prepared.addresses)
            else -> StagedBuild.NeedsConsent(describe(source, opened, prepared, required ?: OmissionScope.Whole), required ?: OmissionScope.Whole)
        }
    }

    companion object {
        /** 這筆的來源已確定要整筆省略：只送來源與 `omit`。 */
        fun omission(source: WireRecord): WireStagedRecord =
            WireStagedRecord(source = WireStagedSource(source.kind, source.key, source.seq), omit = true)

        private const val IDENT_TOO_LARGE = "ident_too_large"
        private const val INVALID_WORK = "invalid_work"

        /** A repository record, or a package, whose address may not leave the device (docs/architecture/0017): it only moves when left out. */
        internal const val REPOSITORY_NOT_SYNCABLE = "repository_not_syncable"
        private const val REPOSITORY_URL_FIELD = "url"
        private const val PACKAGE_REPOSITORY_FIELD = "repositoryUrl"
    }

    /** 轉換後的紀錄（整筆層級有問題時為 null）、離開盲化時一起上傳的作品、整筆層級的問題代碼，以及這筆帶上去的套件庫網址。 */
    private class Prepared(val record: WireStagedRecord?, val works: List<WireWork>, val problems: List<String>, val addresses: Set<String> = emptySet())

    private fun describe(source: WireRecord, opened: Opened, prepared: Prepared, required: OmissionScope): E2eeRejectedItem {
        if (required is OmissionScope.Fields) {
            val reason = if (opened.corrupt) E2eeRejectionReason.Undecryptable else E2eeRejectionReason.Rejected
            return E2eeRejectedItem(source.kind, source.key, reason, required.names.sorted(), opened.ident.key)
        }
        val reason = when {
            IDENT_TOO_LARGE in prepared.problems -> E2eeRejectionReason.TooLarge
            prepared.problems.isNotEmpty() -> E2eeRejectionReason.Rejected
            else -> E2eeRejectionReason.Undecryptable
        }
        return E2eeRejectedItem(source.kind, source.key, reason, emptyList(), opened.ident.key, prepared.problems.joinToString(",").ifEmpty { null })
    }

    /**
     * [mayLeave] is the repository gate (docs/architecture/0017) on the plaintext, whatever the target: a work's repository it refuses is taken out
     * of the descriptor (in `works` and in a blinded `ident` alike); a record that is a refused address, or carries one, moves only when left out.
     */
    @Suppress("CyclomaticComplexMethod") // The staging rules of e2ee.md §10.3.5 with the repository gate of docs/architecture/0017; each branch is one of them.
    private fun prepare(source: WireRecord, ref: WireStagedSource, given: Opened, mayLeave: (String) -> Boolean): Prepared {
        val gatedWork = given.ident.work?.let { w -> if (w.repositoryUrl != null && !mayLeave(w.repositoryUrl)) w.copy(repositoryUrl = null) else w }
        val opened = if (gatedWork == given.ident.work) given else Opened(given.ident.copy(work = gatedWork), given.fields, given.unreadable, given.corrupt, given.identClock)
        val carried = carriedAddresses(source.kind, opened)
        val newKey = blinding?.wireKey(source.kind, opened.ident.key) ?: opened.ident.key
        val clocksOf = opened.fields.keys.associateWith { source.clocks.getValue(it) }
        val fields: MutableMap<String, JsonElement> = LinkedHashMap(newCipher?.sealFields(source.kind, newKey, opened.fields, clocksOf) ?: opened.fields)
        val problems = ArrayList<String>()
        val identClock = blinding?.let { sealIdent(it, source, opened, newKey, fields) }
        if (blinding != null && identClock == null) problems += IDENT_TOO_LARGE
        // Leaving a blinded account: the keys are standard again and the work descriptors travel in `works` (e2ee.md §10.3.5).
        val leavingBlinded = from == E2eeMode.Blinded && to != E2eeMode.Blinded
        val unit = leavingBlinded && source.kind == SyncKinds.UNIT
        val needed = source.kind == SyncKinds.UNIT || SyncKinds.needsWork(source.kind, opened.ident.key)
        val works = if (leavingBlinded && needed) listOfNotNull(opened.ident.work) else emptyList()
        // A descriptor the server refuses would sink the whole upload: the records that need it go to the user instead.
        if (works.any { !WorkDescriptorRules.valid(it) }) problems += INVALID_WORK
        if (carried.any { !mayLeave(it) }) problems += REPOSITORY_NOT_SYNCABLE
        if (problems.isNotEmpty()) return Prepared(null, works, problems)
        val record = WireStagedRecord(
            source = ref,
            key = newKey,
            work = opened.ident.work?.hash.takeIf { unit },
            unitRemoteId = opened.ident.unitRemoteId.takeIf { unit },
            fields = JsonObject(fields),
            clocks = clocksOf + listOfNotNull(identClock?.let { SyncCipher.IDENT_FIELD to it }),
            deleted = source.deleted,
            cleared = source.cleared,
            omitFields = opened.unreadable.takeIf { it.isNotEmpty() },
        )
        // The work's repository goes up only in `works` or in a blinded `ident`.
        val workSent = works.isNotEmpty() || identClock != null
        return Prepared(record, works, emptyList(), carried + listOfNotNull(gatedWork?.repositoryUrl?.takeIf { workSent }))
    }

    /** 盲化目標的 `ident`：放進 [fields]，回傳它的時鐘；明文超過上限（用戶端的義務）時回傳 null。 */
    private fun sealIdent(cipher: SyncCipher, source: WireRecord, opened: Opened, newKey: String, fields: MutableMap<String, JsonElement>): String? {
        val ident = Ident(key = opened.ident.key, work = opened.ident.work, unitRemoteId = opened.ident.unitRemoteId.takeIf { source.kind == SyncKinds.UNIT })
        val tooLarge = SyncWireJson.encodeToString(Ident.serializer(), ident).encodeToByteArray().size > E2eeLimits.MAX_IDENT_PLAINTEXT_BYTES
        val clock = opened.identClock.takeIf { from == E2eeMode.Blinded } ?: freshIdentClock(source)
        if (!tooLarge) fields[SyncCipher.IDENT_FIELD] = JsonPrimitive(cipher.sealIdent(source.kind, newKey, ident, clock))
        return clock.takeUnless { tooLarge }
    }

    /** 盲化來源認不出標準鍵：沒有 `ident` 的墓碑自動省略（D7，效果等同提早清理）；其他要使用者同意整筆省略。 */
    private fun unidentified(source: WireRecord, ref: WireStagedSource, consent: OmissionScope?): StagedBuild {
        val tombstone = source.deleted?.value == true && source.fields[SyncCipher.IDENT_FIELD] == null
        return when {
            tombstone -> StagedBuild.Omitted(WireStagedRecord(source = ref, omit = true), auto = true, localKey = null)
            consent == OmissionScope.Whole -> StagedBuild.Omitted(WireStagedRecord(source = ref, omit = true), auto = false, localKey = null)
            else -> StagedBuild.NeedsConsent(E2eeRejectedItem(source.kind, source.key, E2eeRejectionReason.Undecryptable, emptyList(), null), OmissionScope.Whole)
        }
    }

    /**
     * 新的 `ident` 時鐘：必須大於這筆的 `cleared`（否則合併規則會把它清掉），也不能超過伺服器現在時間 + 5 分鐘。
     * 先讓本機時鐘看過這筆的全部時鐘，再取下一個。
     */
    private fun freshIdentClock(source: WireRecord): String {
        clocks.observeRemote(source.clocks.values + listOfNotNull(source.deleted?.clock, source.cleared))
        return clocks.nextClock()
    }

    private fun open(source: WireRecord): Opened? {
        val cipher = oldCipher
        return if (cipher != null && cipher.blinded) openBlinded(source, cipher) else openPlainOrStandard(source, cipher)
    }

    private fun openPlainOrStandard(source: WireRecord, cipher: SyncCipher?): Opened {
        val opened = cipher?.openFields(source.kind, source.key, source.fields, source.clocks)
        val readable: Map<String, JsonElement> = opened?.fields ?: source.fields
        val corrupt = opened?.corrupt.orEmpty()
        // `ident` is reserved: a regular field of that name cannot be staged (e2ee.md §10.3.5, step 8).
        val reserved = listOf(SyncCipher.IDENT_FIELD).filter { it in source.fields }
        val clockless = readable.keys.filter { it != SyncCipher.IDENT_FIELD && it !in source.clocks }
        return Opened(
            ident = Ident(key = source.key, work = source.work, unitRemoteId = source.unitRemoteId),
            fields = readable.filterKeys { it != SyncCipher.IDENT_FIELD && it in source.clocks },
            unreadable = (corrupt.filter { it != SyncCipher.IDENT_FIELD } + clockless + reserved).distinct(),
            corrupt = corrupt.isNotEmpty(),
            identClock = null,
        )
    }

    private fun standardKeyOf(cipher: SyncCipher, kind: String, wireKey: String): String? =
        store.standardKey(kind, wireKey)
            ?: blindedIndex.getOrPut(kind) { store.recordKeys(kind).associateBy { cipher.wireKey(kind, it) } }[wireKey]

    private fun openBlinded(source: WireRecord, cipher: SyncCipher): Opened? {
        val envelope = (source.fields[SyncCipher.IDENT_FIELD] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        val clock = source.clocks[SyncCipher.IDENT_FIELD]
        val opened = if (envelope != null && clock != null) cipher.openIdent(source.kind, source.key, envelope, clock) else null
        // The remote keys this device remembers, or the blinded keys of the records it holds, recover the standard key when `ident`
        // is missing or unreadable.
        val standardKey = opened?.key ?: standardKeyOf(cipher, source.kind, source.key)
        return standardKey?.let { identified(source, cipher, opened, it, clock.takeIf { envelope != null }) }
    }

    private fun identified(source: WireRecord, cipher: SyncCipher, opened: Ident?, standardKey: String, identClock: String?): Opened {
        val local = if (opened?.work == null || opened.unitRemoteId == null) store.loadRecord(source.kind, standardKey) else null
        // The local copy of a descriptor was never asked about by the repository gate (docs/architecture/0017): its repository is left out (the
        // server keeps one it has; the owed descriptors send it later once it may leave). What `ident` held was gated when it was sealed.
        val work = opened?.work ?: local?.workJson
            ?.let { runCatching { SyncWireJson.decodeFromString(WireWork.serializer(), it) }.getOrNull() }
            ?.let { if (it.repositoryUrl != null) it.copy(repositoryUrl = null) else it }
        val unit = opened?.unitRemoteId ?: local?.unitRemoteId.takeIf { source.kind == SyncKinds.UNIT }
        val payload = JsonObject(source.fields.filterKeys { it != SyncCipher.IDENT_FIELD })
        val fields = cipher.openFields(source.kind, source.key, payload, source.clocks)
        val clockless = fields.fields.keys.filter { it !in source.clocks }
        return Opened(
            ident = Ident(key = standardKey, work = work, unitRemoteId = unit),
            fields = fields.fields.filterKeys { it in source.clocks },
            unreadable = (fields.corrupt + clockless).distinct(),
            corrupt = fields.corrupt.isNotEmpty(),
            identClock = identClock,
        )
    }
}
