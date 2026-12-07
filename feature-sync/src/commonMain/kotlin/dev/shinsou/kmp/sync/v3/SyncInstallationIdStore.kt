package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.crypto.SodiumPrimitives
import dev.shinsou.kmp.crypto.e2ee.Base64Url
import dev.shinsou.kmp.concurrent.runCatchingCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * 這個 App 安裝的穩定身分（ADR-0015 §11.14.6；伺服器 `docs/spec/passkey.md` §15）：[id] 是 UUID，[secret] 是只有這個安裝知道的 32 bytes 亂數
 * （base64url、不補等號）。每個帶 `device.installationId` 的請求都同時帶 `device.installationSecret`；伺服器只在密鑰相符時才認領既有裝置，
 * 否則建新裝置。
 */
public class SyncInstallation(public val id: String, public val secret: String) {
    override fun toString(): String = "SyncInstallation(id=$id)" // The secret is never printed.
}

/**
 * 產生一次、存在平台的本機儲存（密鑰在安全儲存、不進備份），登出、換帳號與清除同步資料都不碰它。[loadOrCreate] 回傳 null：這個平台存不了
 * （就不送）。id 與密鑰一起管理：任何一個遺失、格式不符或讀不出來（重新安裝、Keychain 被清），兩個一起重新產生，視為新安裝。
 */
public interface SyncInstallationIdStore {
    public suspend fun loadOrCreate(): SyncInstallation?

    /**
     * The record that is already there, **never** a new one (the refresh path must not make a secret the server does not know): null when there is none or it
     * is corrupt; an unreadable store throws [SecureStorageUnavailableException]. A store that keeps nothing answers null.
     */
    public suspend fun existing(): SyncInstallation? = null

    public companion object {
        /** 沒有穩定身分的平台或測試：不送 `installationId`。 */
        public val None: SyncInstallationIdStore = object : SyncInstallationIdStore {
            override suspend fun loadOrCreate(): SyncInstallation? = null
        }
    }
}

/** `installationId` 與 `installationSecret` 的格式與產生。 */
public object SyncInstallationIds {
    private val FORMAT = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$")
    private val SECRET_FORMAT = Regex("^[A-Za-z0-9_-]{43}$")

    public fun valid(text: String?): Boolean = text != null && FORMAT.matches(text)

    /** 讀到的內容去掉空白後是合法的 id 就回傳它，否則 null（呼叫端重新產生）。 */
    public fun parse(text: String?): String? = text?.trim()?.takeIf(::valid)

    /**
     * 32 bytes 的 base64url（43 字元、不補等號）。嚴格：只出現 `[A-Za-z0-9_-]`、解碼後剛好 32 bytes、而且再編碼回去要等於原字串
     * （拒絕最後一個字元多餘位元不是 0 的非正規寫法）。
     */
    public fun parseSecret(text: String?): String? = text?.trim()?.takeIf { value ->
        SECRET_FORMAT.matches(value) && Base64Url.decode(value)?.let { it.size == SECRET_BYTES && Base64Url.encode(it) == value } == true
    }

    @OptIn(ExperimentalUuidApi::class)
    public fun generate(): String = Uuid.random().toString()

    public suspend fun generateSecret(): String {
        SodiumPrimitives.initialize()
        return Base64Url.encode(SodiumPrimitives.randomBytes(SECRET_BYTES))
    }

    /**
     * 平台儲存共用的流程：兩個值都讀得到而且格式正確就沿用；否則兩個一起重新產生，**先寫密鑰、再寫 id**（中間被結束時 id 還沒有，下次兩個一起重來，
     * 不會留下沒有密鑰的 id）。讀不出來（儲存暫時不可用）也視為遺失，由呼叫端決定要不要覆寫（[readFailed]）。
     */
    public suspend fun loadOrCreate(
        readId: suspend () -> String?,
        readSecret: suspend () -> String?,
        writeSecret: suspend (String) -> Unit,
        writeId: suspend (String) -> Unit,
    ): SyncInstallation {
        val id = parse(readId())
        val secret = parseSecret(readSecret())
        if (id != null && secret != null) return SyncInstallation(id, secret)
        val fresh = SyncInstallation(generate(), generateSecret())
        writeSecret(fresh.secret)
        writeId(fresh.id)
        return fresh
    }

    private const val SECRET_BYTES = 32
}

/** 測試與暫時的實作：只在記憶體；[id]、[secret] 可以先放壞值，驗證覆寫。 */
internal class InMemorySyncInstallationIdStore(var id: String? = null, var secret: String? = null) : SyncInstallationIdStore {
    /** The id as the tests look at it (null before the first use). */
    val stored: String? get() = id

    /** A test makes the record unreadable for the next call (a locked store). */
    var failNext = false

    override suspend fun existing(): SyncInstallation? {
        if (failNext) {
            failNext = false
            throw SecureStorageUnavailableException("locked")
        }
        val id = id
        val secret = secret
        return if (id != null && secret != null) SyncInstallation(id, secret) else null
    }

    override suspend fun loadOrCreate(): SyncInstallation {
        if (failNext) {
            failNext = false
            throw SecureStorageUnavailableException("locked")
        }
        return SyncInstallationIds.loadOrCreate({ id }, { secret }, { secret = it }, { id = it })
    }
}

/** 一筆安裝紀錄：id 與密鑰一起寫入、一起讀回，不存在「舊 id＋新密鑰」的中間狀態（ADR-0015 §11.15.3）。 */
@Serializable
internal data class InstallationRecord(val v: Int = 1, val id: String, val secret: String)

/** 前一輪的兩鍵格式（id 與密鑰分開存）：各平台實作，讀取結果同樣是三態。 */
public interface LegacyInstallationSource {
    public suspend fun readId(): SecureRead

    public suspend fun readSecret(): SecureRead

    /** 盡力而為：失敗也沒關係，下次以新紀錄為準。 */
    public suspend fun clear()
}

/**
 * 安裝紀錄的儲存（ADR-0015 §11.15.3）：單一鍵 [RECORD]（含 `credential`，所以被當成秘密）、一次寫入。讀不到（[SecureRead.Unavailable]）丟
 * [SecureStorageUnavailableException]，什麼都不寫，登入失敗並可重試（D23）。缺值或損毀才重建，重建前先看舊格式。
 */
public class SyncInstallationStore(
    private val secrets: SyncSecretStore,
    private val legacy: LegacyInstallationSource? = null,
) : SyncInstallationIdStore {
    private val mutex = Mutex()

    override suspend fun existing(): SyncInstallation? = mutex.withLock {
        when (val read = secrets.read(RECORD)) {
            is SecureRead.Unavailable -> throw SecureStorageUnavailableException(read.reason, read.cause)
            is SecureRead.Present -> parse(read.value) ?: migrateOnly()
            SecureRead.Missing, is SecureRead.Corrupt -> migrateOnly()
        }
    }

    /**
     * A session of the previous round (two keys, no record): both old values are valid, they move into the record **as they are** (nothing new is
     * generated: the server knows exactly these); nothing valid there is null (the caller requires a new sign-in). An unreadable old value throws.
     */
    private suspend fun migrateOnly(): SyncInstallation? {
        val source = legacy
        val moved = source?.let { migrate(it) }
        if (source != null && moved != null) {
            write(moved)
            runCatchingCancellable { source.clear() }
        }
        return moved
    }

    override suspend fun loadOrCreate(): SyncInstallation = mutex.withLock {
        when (val read = secrets.read(RECORD)) {
            is SecureRead.Unavailable -> throw SecureStorageUnavailableException(read.reason, read.cause)
            is SecureRead.Present -> parse(read.value)?.let { return@withLock it }
            SecureRead.Missing, is SecureRead.Corrupt -> Unit
        }
        val migrated = legacy?.let { migrate(it) }
        val installation = migrated ?: SyncInstallation(SyncInstallationIds.generate(), SyncInstallationIds.generateSecret())
        write(installation)
        runCatchingCancellable { legacy?.clear() }
        installation
    }

    private fun parse(text: String): SyncInstallation? =
        runCatching { SyncWireJson.decodeFromString(InstallationRecord.serializer(), text) }.getOrNull()?.let { record ->
            val id = SyncInstallationIds.parse(record.id)
            val secret = SyncInstallationIds.parseSecret(record.secret)
            if (id != null && secret != null) SyncInstallation(id, secret) else null
        }

    /** Both old values readable and valid: the same installation, in the new form. Either one unavailable: nothing is written (the readable one is not lost). */
    private suspend fun migrate(source: LegacyInstallationSource): SyncInstallation? {
        val id = source.readId()
        val secret = source.readSecret()
        listOf(id, secret).filterIsInstance<SecureRead.Unavailable>().firstOrNull()?.let { throw SecureStorageUnavailableException(it.reason, it.cause) }
        val validId = (id as? SecureRead.Present)?.value?.let(SyncInstallationIds::parse)
        val validSecret = (secret as? SecureRead.Present)?.value?.let(SyncInstallationIds::parseSecret)
        return if (validId != null && validSecret != null) SyncInstallation(validId, validSecret) else null
    }

    private suspend fun write(installation: SyncInstallation) {
        val text = SyncWireJson.encodeToString(InstallationRecord.serializer(), InstallationRecord(id = installation.id, secret = installation.secret))
        secrets.write(RECORD, text)
        // Read back before anything old is removed.
        check((secrets.read(RECORD) as? SecureRead.Present)?.value == text) { "The installation record was not read back" }
    }

    public companion object {
        /** Contains `credential`, which is what the platform stores treat as a secret. */
        public const val RECORD: String = "sync.v3.installation.credential"
    }
}
