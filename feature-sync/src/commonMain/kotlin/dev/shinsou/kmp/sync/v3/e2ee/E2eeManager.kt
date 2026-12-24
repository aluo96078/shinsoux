package dev.shinsou.kmp.sync.v3.e2ee

import dev.shinsou.kmp.concurrent.runCatchingCancellable
import dev.shinsou.kmp.crypto.SodiumPrimitives
import dev.shinsou.kmp.crypto.e2ee.Base64Url
import dev.shinsou.kmp.crypto.e2ee.E2ee
import dev.shinsou.kmp.crypto.e2ee.Keyring
import dev.shinsou.kmp.crypto.e2ee.KeyringKdf
import dev.shinsou.kmp.crypto.e2ee.KeyringWrap
import dev.shinsou.kmp.crypto.e2ee.RecoveryKey
import dev.shinsou.kmp.crypto.e2ee.WrapAd
import dev.shinsou.kmp.logging.Log
import dev.shinsou.kmp.sync.v3.SecureStorageUnavailableException
import dev.shinsou.kmp.sync.v3.SyncApiException
import dev.shinsou.kmp.sync.v3.BindingLostException
import dev.shinsou.kmp.sync.v3.EpochObservation
import dev.shinsou.kmp.sync.v3.GoneEvidence
import dev.shinsou.kmp.sync.v3.OwnCommit
import dev.shinsou.kmp.sync.v3.ReconcileOps
import dev.shinsou.kmp.sync.v3.ReconcileOutcome
import dev.shinsou.kmp.sync.v3.ReconcileReason
import dev.shinsou.kmp.sync.v3.SyncReconciler
import dev.shinsou.kmp.sync.v3.SyncBinding
import dev.shinsou.kmp.sync.v3.UnverifiedRange
import dev.shinsou.kmp.sync.v3.SyncClockKeeper
import dev.shinsou.kmp.sync.v3.SyncSessionTokens
import dev.shinsou.kmp.sync.v3.SyncV3Context
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.META_SERVER_URL
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.META_USER_ID
import dev.shinsou.kmp.sync.v3.WireDisclosure
import dev.shinsou.kmp.sync.v3.WireE2eeStatus
import dev.shinsou.kmp.sync.v3.WireTransitionResult
import dev.shinsou.kmp.sync.v3.WireWork
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlin.time.Instant
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/** Argon2id 參數（密語 wrap）。記憶體不足的裝置可用 `t=2, m=65536`；解鎖時以 wrap 內記錄的為準。 */
public data class PassphraseKdfParams(val t: Long = 3, val m: Long = 262_144) {
    public companion object {
        public val Default: PassphraseKdfParams = PassphraseKdfParams()
        public val Light: PassphraseKdfParams = PassphraseKdfParams(t = 2, m = 65_536)
    }
}

/** [E2eeManager] 需要的、屬於同步週期的動作。 */
internal interface E2eeHooks {
    /** 在同步週期的鎖之內執行；加密狀態的變動不能和一個進行中的週期交錯。 */
    suspend fun <T> withCycleLock(block: suspend () -> T): T

    /** 呼叫者現在持有同步週期鎖（只檢查鎖有沒有被持有，不辨認持有者）：只在鎖內做的寫入用它守住呼叫端的契約。 */
    fun holdsCycleLock(): Boolean

    /** 對帳義務（[SyncReconciler]）需要的拉取與修剪（鎖之內呼叫，ADR-0015 §11.14.3）。 */
    val reconcileOps: ReconcileOps

    /** 要求一次排隊的同步（解鎖之後）。 */
    fun requestSync()

    /** 這台裝置的混合邏輯時鐘：轉換為盲化的紀錄建立新的 `ident` 時鐘用。 */
    val clocks: SyncClockKeeper

    /** 轉換的請求失敗後退避的等待（測試可以換成立刻返回）。 */
    suspend fun pause(millis: Long)

    /** 把最新狀態發佈給 UI。 */
    fun publishState()

    /** Runs [block] without the caller waiting for it (the screen that asked is already gone). */
    fun launchDetached(block: suspend () -> Unit)

    /** A cycle is wanted at [atMillis] (the retry time of a deferred reconciliation), bound to the sign-in of the call; a later call replaces an earlier one. */
    fun scheduleAt(atMillis: Long) {}

    /**
     * The members of [urls] that may be in what goes up (https, pinned to a publisher, a public address: docs/architecture/0017), judged on the
     * plaintext; the staged records of a transition ask it as the push does. A failure to ask refuses them all.
     */
    suspend fun repositoriesMayLeave(urls: Set<String>): Set<String>
}

/** [E2eeManager] 的選項：密語的 Argon2id 參數、轉換日誌（預設由它自己建立；要和同步週期共用時傳入）與鎖內的時限。 */
internal class E2eeOptions(
    val kdfParams: PassphraseKdfParams = PassphraseKdfParams.Default,
    val journal: TransitionJournal? = null,
    val timings: TransitionTimings = TransitionTimings(),
    /** 裝置轉移到期排程的等待。 */
    val handoffWait: suspend (Long) -> Unit = { delay(it) },
)

/** [E2eeManager.prepareTransition] 的結果：金鑰與 keyring 都已備妥，尚未動到伺服器。 */
public class E2eeEnrollment internal constructor(
    public val mode: E2eeMode,
    /** 給使用者抄寫的復原金鑰（`XXXXX-XXXXX-…`）。 */
    public val recoveryKey: String,
    /** 轉換編號（UUID）、起點與新金鑰：編號與新金鑰在開始之前就持久化，回應遺失時用編號查詢結果。 */
    internal val plan: TransitionPlan,
    /** 「直接啟用加密」：草稿是在這個暫停狀態下做的（null：一般的變更）。開始時在鎖內重新核對它。 */
    internal val suspectedStart: E2eeState.DowngradeSuspected? = null,
) {
    internal val fromEpoch: Long get() = plan.fromEpoch

    /** 放棄這次註冊：清掉記憶體中的 AMK。 */
    public fun discard() {
        plan.amk?.let(SodiumPrimitives::destroy)
    }
}

/** [E2eeManager.prepareRecoveryKeyRegeneration] 的結果：新的復原金鑰與它的 wrap，尚未送到伺服器。 */
public class E2eeRecoveryDraft internal constructor(
    /** 給使用者抄寫的新復原金鑰（`XXXXX-XXXXX-…`）。 */
    public val recoveryKey: String,
    internal val epoch: Long,
    internal val wrap: KeyringWrap,
    /** The sign-in the draft was made under: checked under the cycle lock at every commit (the first one and the retry after a recent sign-in). */
    internal val binding: SyncBinding,
) {
    /** Set when the sign-in changed: the draft is dropped and cannot be committed any more. */
    @kotlin.concurrent.Volatile internal var discarded: Boolean = false
}

/** keyring 裡一個 wrap 的顯示資料（不含密文）：給 UI 列出目前有哪些解鎖方式。 */
public data class E2eeWrapInfo(
    /** [E2ee.WRAP_TYPE_RECOVERY]、[E2ee.WRAP_TYPE_PASSPHRASE] 或 [E2ee.WRAP_TYPE_PRF]。 */
    val type: String,
    /** PRF wrap 的 id 是 credentialId（base64url）。 */
    val id: String,
    val label: String?,
    val createdAt: String,
)

/** 帳號對盲化記錄的社群寫入該怎麼處理（ADR §5.7）。 */
internal enum class SocialRequirement { None, Disclose, Disabled }

/**
 * E2EE 的生命週期操作（ADR-0015 §5.6）：啟用、解鎖、wrap 的增刪、輪替、切換模式、關閉、重設、
 * 裝置轉移。所有操作都在同步週期的鎖之內進行；失敗時丟型別化例外（[E2eeException]、
 * [SyncApiException] 及其子類）。這裡不做任何 UI，也不會把明文送給已加密的帳號。
 */
@Suppress("TooManyFunctions", "LargeClass") // 一個帳號的 E2EE 生命週期操作，每個都是 UI 的一個動作；轉換的狀態機已獨立成 [E2eeTransitionRunner]。
public class E2eeManager internal constructor(
    private val context: SyncV3Context,
    private val tokens: SyncSessionTokens,
    private val keyStore: E2eeKeyStore,
    private val secureStorage: SecureStorageCapability,
    private val hooks: E2eeHooks,
    options: E2eeOptions = E2eeOptions(),
) {
    private val store = context.store
    private val api = context.api
    private val runtime = context.e2ee
    private val journal = options.journal ?: TransitionJournal(context.store, tokens, context.nowMillis)
    private val wrapMaker = E2eeWraps(context.nowMillis, options.kdfParams)
    private val pin = E2eeLevelPin(context.store, keyStore)
    private val reader = E2eeStatusReader(context, tokens, keyStore, secureStorage, pin)
    private val runner = E2eeTransitionRunner(context, tokens, keyStore, hooks, journal, pin, RunnerLinks(options.timings, ::reconcileTo, { target, observations, own -> reconciler.request(target, observations, own) }) { refreshLocked() })

    /** 持久的對帳義務（ADR-0015 §11.14.3）。 */
    private val reconciler = SyncReconciler(
        context, hooks.reconcileOps,
        protectedKeys = journal::protectedLocalKeys, finishOwn = journal::finishOwn, isReadable = ::isReadable, scheduleAt = hooks::scheduleAt,
    )
    private val disclosureStore = E2eeDisclosures(context, tokens) { generation -> requireSocialAllowed(generation) }

    /** 最近一次讀到、被擋下（疑似降級）的伺服器狀態：只給「直接啟用加密」用，不發布。週期鎖內讀寫。 */
    private var suspectedReading: E2eeReading? = null
    private val handoffs = DeviceHandoffs(context, tokens, hooks, HandoffLinks({ refreshLocked() }, ::completeUnlock), options.handoffWait)

    /** 一次 epoch 改變無法確定是提交還是重設（伺服器沒給 `lastResetEpoch`），本機資料保持原樣：UI 告知使用者。 */
    public val epochChangeUnverified: StateFlow<Boolean> get() = runtime.epochChangeUnverified

    /** 這台裝置的 E2EE 狀態（Flow，給 UI）。 */
    public val state: StateFlow<E2eeState> get() = runtime.state

    /**
     * 這台裝置發起的轉換目前的階段（Flow，給 UI）。暫存期間帳號仍是原本的狀態（[state]），這台裝置照常同步；
     * 階段只說明轉換自己的進度（ADR-0015 §11.5）。
     */
    public val transitionPhase: StateFlow<E2eeTransitionPhase> get() = runner.phase

    /** 帳號上進行中的轉換（任何一台裝置發起的；[E2eeTransitionInfo.own] 區分）。不是這台發起的，UI 顯示提示並提供中止。 */
    public val activeTransition: StateFlow<E2eeTransitionInfo?> get() = runtime.transition

    /**
     * 這台裝置還沒結束的轉換的編號（Flow，給 UI；重新啟動後留下的也算）。有的話可以 [resumeTransition] 或 [abortTransition]。
     * 沒有時為 null。
     */
    public val pendingTransition: StateFlow<String?> get() = runner.pendingId

    /** [pendingTransition] 的目前值有沒有轉換。 */
    public val hasPendingTransition: Boolean get() = runner.pendingId.value != null

    /** 狀態還沒確定、或最近一次讀取失敗：同步暫停，需要再向伺服器讀一次。 */
    internal val needsRecheck: Boolean
        // A suspected downgrade waits for the user, not for another read: no retry loop.
        get() = runtime.state.value.let { it !is E2eeState.DowngradeSuspected && (runtime.stale || it == E2eeState.Unknown) }

    /** 實例的 E2EE 政策；還沒向伺服器問過時為 null。 */
    public val policy: StateFlow<E2eePolicy?> get() = runtime.policy

    // ---- 狀態 -------------------------------------------------------------------------------

    /** 向伺服器重新讀取帳號的加密狀態（`GET /me/e2ee`）並更新 [state]。 */
    public suspend fun refresh(): E2eeState = locked { refreshLocked() }

    /**
     * 使用者確認「是我在別的裝置關閉（或降低）了加密」。[seen] 是他看到並確認的那個狀態：鎖內重讀一次，伺服器回報的
     * 等級、epoch 或登入已經不同就丟例外（新的狀態已發布，要重新確認），什麼都不改。接受之後才更新記錄、清金鑰並繼續同步。
     */
    public suspend fun confirmDowngrade(seen: E2eeState.DowngradeSuspected): E2eeState = locked {
        requireSignIn(seen.signIn)
        val now = refreshLocked()
        if (now != seen) throw E2eeStateException(now, "The account's state changed; confirm again")
        val encryption = seen.reported?.wire ?: "none"
        pin.accept(context.baseUrl, requireUserId(), encryption)
        // What "this device held an encrypted state" was judged from, for a server without the endpoint.
        if (seen.reported == null) store.setMeta(E2eeRuntime.META_ENC, null)
        refreshLocked().also { hooks.requestSync() }
    }

    // ---- 直接啟用加密（新帳號沿用了別的帳號的保護時） ---------------------------------------------

    /**
     * 暫停狀態 [seen] 下可以「直接啟用加密」的等級：只限帳號自己沒有記錄、伺服器回報沒加密的情況，而且政策允許、安全儲存可用、
     * 等級不低於沿用的那一個。空集合代表不提供。
     */
    public suspend fun encryptedStartModes(seen: E2eeState.DowngradeSuspected): Set<E2eeMode> = locked {
        requireSignIn(seen.signIn)
        if (refreshLocked() == seen) startModes(seen) else emptySet()
    }

    /**
     * 同 [prepareTransition]，起點是暫停狀態 [seen] 讀到的模式、epoch 與政策。整個過程維持暫停：不確認降級、不寫 `none`、
     * 不發布 [E2eeState.Off]，取消或失敗都回到原本的畫面；新金鑰採用後同步才放行。
     */
    public suspend fun prepareEncryptedStart(seen: E2eeState.DowngradeSuspected, mode: E2eeMode, passphrase: String? = null): E2eeEnrollment =
        locked {
            val reading = requireEncryptedStart(seen, mode)
            SodiumPrimitives.initialize()
            buildEnrollment(mode, passphrase, DraftSource(reading.status.encryption, reading.status.epoch, seen))
        }

    /** 鎖內：重讀一次，仍是 [seen] 且 [mode] 可選才回傳這次讀到的內容。 */
    private suspend fun requireEncryptedStart(seen: E2eeState.DowngradeSuspected, mode: E2eeMode): E2eeReading {
        requireSignIn(seen.signIn)
        val now = refreshLocked()
        if (now != seen) throw E2eeStateException(now, "The account's state changed; start again")
        requireStorage(now)
        if (mode !in startModes(seen)) throw E2eePolicyException("Encryption cannot be started here at $mode")
        return checkNotNull(suspectedReading)
    }

    private suspend fun startModes(seen: E2eeState.DowngradeSuspected): Set<E2eeMode> {
        val policy = suspectedReading?.policy
        val offered = seen.fromOtherAccount && seen.reported == null && secureStorage.status() == SecureStorageStatus.Supported
        return if (offered && policy != null) policy.allowedModes.filterTo(LinkedHashSet()) { it.ordinal >= seen.recorded.ordinal } else emptySet()
    }

    /** 清掉同步資料表之前（登出、換帳號）與啟動時：把目前帳號的加密等級寫進不會被清掉的記錄。 */
    internal suspend fun rememberLevel() {
        pin.remember()
    }

    /**
     * 重新啟動後先用本機資料還原狀態，不連線；之後第一次同步或 [refresh] 才會向伺服器確認
     * （確認之前同步一律暫停，見 [E2eeRuntime.openGate]）。
     */
    internal suspend fun restore() {
        // Also for a plaintext account: its unfinished change to encryption has nothing else to be restored from.
        runner.restoreFromJournal()
        runtime.publishUnverified(store.unverified())
        // No pending key is deleted here: the keyring in memory is empty on a cold start, so nothing judged from it is reliable (§11.14.5(b)).
        val mode = store.meta(E2eeRuntime.META_ENC)?.let(E2eeMode::fromWire)
        val epoch = store.meta(E2eeRuntime.META_ENC_EPOCH)?.toLongOrNull()
        val account = store.meta(META_USER_ID)?.let { user -> store.meta(META_SERVER_URL)?.let { url -> user to url } }
        if (mode == null || epoch == null || account == null) return
        val (userId, url) = account
        if (secureStorage.status().let { it is SecureStorageStatus.Unsupported || it is SecureStorageStatus.Unavailable }) return
        val amk = keyStore.load(url, userId, epoch)
        if (amk == null) {
            runtime.publish(E2eeState.Locked(epoch, mode, setOf(E2eeUnlockMethod.RecoveryKey, E2eeUnlockMethod.Handoff)), null, null)
        } else {
            SodiumPrimitives.initialize()
            try {
                runtime.publish(E2eeState.Unlocked(epoch, mode), null, SyncCipher(amk, userId, epoch, mode))
            } finally {
                SodiumPrimitives.destroy(amk)
            }
        }
    }

    /** 登出：忘掉這個帳號的 AMK 與所有 E2EE 狀態。 */
    internal suspend fun onSignedOut(serverUrl: String?, userId: String?) {
        try {
            if (serverUrl != null && userId != null) keyStore.removeAccount(serverUrl, userId)
        } finally {
            // The cipher in memory goes whatever the secure store did: the account is signed out.
            handoffs.closeAll()
            runtime.reset()
            runner.reset()
            reconciler.reset()
            disclosureStore.clear()
            disclosureStore.forgetPreference()
        }
    }

    /** 換帳號登入：不留任何上一個帳號的記憶體狀態。 */
    internal fun onSignedIn() {
        handoffs.closeAll()
        runtime.reset()
        runner.reset()
        reconciler.reset()
        runner.refreshAfterSignIn() // the same account signing in again keeps its unfinished change
        runtime.publishUnverified(store.unverified())
        disclosureStore.clear()
    }

    /**
     * 讀取伺服器的狀態，算出完整的新狀態後**一次**發布（[E2eeRuntime.publish]）。讀取失敗不改動已發布的狀態，
     * 但標記為過期：下一個週期開頭一定重新讀取，而在讀到之前 [E2eeRuntime.openGate] 擋下一切同步。
     */
    private suspend fun refreshLocked(): E2eeState {
        val url = context.baseUrl
        val userId = requireUserId()
        val generation = tokens.currentGeneration
        var reading = try {
            reader.read(url, userId, generation).also { requireSameSignIn(generation) }
        } catch (failure: SyncApiException) {
            runtime.stale = true
            // A 2xx answer that cannot be read (`{}`, missing fields, an inconsistent keyring) is not "no encryption": paused as Unknown.
            if (failure.status in HTTP_SUCCESS) runtime.publish(E2eeState.Unknown)
            throw failure
        } catch (failure: E2eeException) {
            runtime.stale = true
            throw failure
        }
        // Before anything that adopts, deletes or writes: a level weaker than the confirmed one that this device did not ask for stops here.
        suspectedDowngrade(url, userId, reading.status, generation)?.let { suspected ->
            // The published account and cipher stay as they were; only the state changes, and the next cycle asks again.
            runtime.stale = true
            suspectedReading = reading
            // The instance's policy is not the account's state: the setup offered from here needs it.
            runtime.publishPolicy(reading.policy)
            runtime.publish(suspected)
            hooks.publishState()
            return suspected
        }
        // A transition this device sent may have been committed whose answer got lost (its row says `committing`): settled here, under the lock,
        // by the journal and the state just read, before anything reconciles or prunes (§11.14.2(b)).
        if (runner.settleCommittingLocked(reading.status, generation)) {
            requireSameSignIn(generation)
            reading = reader.interpret(url, userId, reading.status)
        }
        // Pending keys without an open journal row are judged against this authoritative state only (never at start, §11.14.5(b)).
        if (reading.state != E2eeState.Unknown && runner.forgetOrphans(url, userId, reading.status)) {
            reading = reader.interpret(url, userId, reading.status)
        }
        val status = reading.status
        // 明文帳號不寫任何東西：重新讀取不會和同時進行的本機編輯搶資料庫。
        if (reading.state != E2eeState.Unknown) {
            writeIfChanged(E2eeRuntime.META_ENC, status.encryption, "none")
            writeIfChanged(E2eeRuntime.META_ENC_EPOCH, status.epoch.toString(), "0")
            pin.record(url, userId, status.encryption)
        }
        runtime.publishPolicy(reading.policy)
        runtime.publish(reading.state, E2eeAccount(status.encryption, status.epoch, status.keyring, status.keyringVersion, status.lastResetEpoch), reading.cipher)
        runtime.publishTransition(status.transition?.toInfo())
        runtime.stale = reading.state == E2eeState.Unknown
        tidyKeys(url, userId, status, reading.state)
        // Evidence about an epoch change that could not be judged before may have arrived with this read.
        runCatchingCancellable { settleUnverifiedLocked() }
            .onFailure { Log.warn("Sync", it) { "Judging an earlier epoch change failed; the next cycle retries" } }
        hooks.publishState()
        return reading.state
    }

    @Suppress("ReturnCount") // Not weaker, this device's own reset, its own change: each answers "no" in turn.
    private suspend fun suspectedDowngrade(
        url: String,
        userId: String,
        status: WireE2eeStatus,
        generation: Long,
    ): E2eeState.DowngradeSuspected? {
        val own = pin.resetCovers(url, userId, status)
        val reported = E2eeLevelPin.rank(status.encryption)
        val recorded = pin.recorded(url, userId)
        if (reported == null || recorded == null || reported > recorded.mode.ordinal) return null
        if (own) {
            pin.accept(url, userId, status.encryption)
            return null
        }
        if (runner.coversDowngrade(status)) return null
        requireSameSignIn(generation)
        return E2eeState.DowngradeSuspected(recorded.mode, E2eeMode.fromWire(status.encryption), status.epoch, generation, recorded.inherited)
    }

    /**
     * 讀到並確認狀態之後的金鑰清理（ADR §11.13.6）：Unlocked@E 刪使用中、epoch 小於 E 的；沒有加密的 E 刪 epoch 不大於 E 的。
     * **絕不刪 epoch 大於 E 的**。孤兒 pending 金鑰在 [refreshLocked] 裡處理（[TransitionSettler.forgetOrphans]）。
     */
    private suspend fun tidyKeys(url: String, userId: String, status: WireE2eeStatus, state: E2eeState) {
        when {
            state is E2eeState.Unlocked -> keyStore.removeActiveBelow(url, userId, status.epoch)
            status.encryption == "none" -> keyStore.removeActiveUpTo(url, userId, status.epoch)
        }
    }

    /**
     * 有未判定區間，而且現在知道 `lastResetEpoch`：補判定（§11.13.9）。帶著這個證據請求對帳（`appliedFrom` 是區間的起點，applied epoch 沒有前移），
     * 然後執行義務。
     */
    private suspend fun settleUnverifiedLocked() {
        val reset = runtime.lastResetEpoch
        if (store.unverified() != null && reset != null && isReadable()) {
            reconcileTo(runtime.serverEpoch, listOf(EpochObservation(runtime.serverEpoch, reset, "status")), null)
        }
    }

    private fun isReadable(): Boolean = runtime.state.value.let { it == E2eeState.Off || it is E2eeState.Unlocked }

    /** An answer that arrives after another sign-in took over is not for the account now signed in: dropped, nothing is written. */
    private fun requireSameSignIn(generation: Long) {
        if (tokens.currentGeneration != generation) throw SyncApiException(HTTP_UNAUTHORIZED, "unauthorized", "The sign-in changed while the state was read")
    }

    private fun writeIfChanged(key: String, value: String, default: String) {
        if ((store.meta(key) ?: default) != value) store.setMeta(key, value)
    }

    // ---- 同步週期的接點 -----------------------------------------------------------------------

    /**
     * 每個週期開頭（持有週期鎖）。確認帳號的加密狀態（[force] 時一定重新讀取）；狀態不允許同步時丟 [E2eeSyncPausedException]
     * （此時不會有任何明文送出）；epoch 和本機同步時的不同時，把「要對帳到這個 epoch」併入持久的義務，然後**一律**執行義務（先前留下的
     * 也在這裡完成，ADR-0015 §11.14.3、§11.14.10）。
     */
    internal suspend fun beforeSync(force: Boolean, retry: Boolean = false) {
        // 手動或前景的同步多問一次：另一台裝置換了 epoch 時，游標剛好停在 floor 的裝置不會收到 410。
        // 串流說有轉換開始或結束時也問一次（只更新提示，不擋同步）。
        val hinted = runtime.transitionHint
        if (hinted) runtime.transitionHint = false
        if (!runtime.known || force || hinted) refreshLocked()
        val current = runtime.state.value
        if (current != E2eeState.Off && current !is E2eeState.Unlocked) throw E2eeSyncPausedException(current)
        settleUnverifiedLocked()
        val unverified = store.unverified()
        // Judged later: sync on as usual (incrementally; nothing pruned, nothing sent again), correct in either outcome (§11.13.9).
        if (runtime.serverEpoch != appliedEpoch() && unverified?.epoch != runtime.serverEpoch) {
            reconciler.request(runtime.serverEpoch, listOf(statusObservation()), ownCommitFor(runtime.serverEpoch))
        }
        reconciler.runDue(force = retry)
        afterReconcile()
    }

    /**
     * The user asked to check again ("重新核對"): a deferred reconciliation runs now, without waiting for its retry time (ADR-0015 §11.16.4). Nothing happens
     * when nothing is owed. Returns whether a reconciliation was run to its end.
     */
    public suspend fun retryReconcile(): Boolean = locked {
        val mark = reconciler.completionMark()
        try {
            // The normal cycle's own step: the account's state is read again (merging `lastResetEpoch`) under this same lock, the obligation follows it, and only
            // then the due one runs (now). An unreadable state or a refusal reaches the caller, who shows it.
            beforeSync(force = true, retry = true)
        } finally {
            hooks.publishState()
        }
        reconciler.completedSince(mark).isNotEmpty()
    }

    /**
     * A reconciliation of the epoch this device has applied, as a same-epoch 410 asks for (docs/architecture/0017 I8 merged into ADR-0015): the
     * repository mirror of a device that synced before it had one is built by the download of the whole account that a reconciliation is, and what the
     * account no longer holds is pruned as after a 410 (a purged tombstone behind an old cursor is otherwise never told). Nothing when one is owed already.
     */
    internal fun requestMirrorReconcile() {
        if (reconciler.load() == null) reconciler.request(appliedEpoch())
    }

    /**
     * The download of the whole account a clock correction needs (§11.17), done as a reconciliation of the applied epoch so that it prunes what the
     * account lost as a resync does (docs/architecture/0017): the cursor it leaves is past any 410 that would have told. True only when a pruning
     * reconciliation ran to its end (a complete range); a deferred or refused one leaves the clock as it is.
     */
    internal suspend fun reconcileForClockCorrection(): Boolean {
        val mark = reconciler.completionMark()
        requestMirrorReconcile()
        reconciler.runDue()
        afterReconcile()
        return reconciler.completedSince(mark).any { it.reason == ReconcileReason.None || it.reason == ReconcileReason.Commit || it.reason == ReconcileReason.CommitKeepUnseen }
    }

    /** True once when a reconciliation's catch-up was refused (an old server's 410) since this was last asked. */
    internal fun takeRefusedCatchUp(): Boolean = reconciler.takeRefusedCatchUp()

    /** True while a reconciliation is owed (a durable obligation, runnable or waiting). */
    internal fun reconcileOwed(): Boolean = reconciler.load() != null

    /** The retry time of a deferred reconciliation that survived a restart (null: none is waiting). */
    internal fun persistedRetryAt(): Long? = reconciler.deferralState()?.retryAt

    private fun statusObservation() = EpochObservation(runtime.serverEpoch, runtime.lastResetEpoch, "status")

    /**
     * 410（pull 或 push）：帳號的 epoch 變了就併入對帳義務並執行（證據是 410 自己的內容與剛讀到的狀態）；沒變（游標過期、墓碑被清）就請求一次
     * 同 epoch 的對帳（判定為 none，未判定時 keep_all），除非這次呼叫期間已經完成了某次對帳（例如重設在 [refreshLocked] 裡完成）。
     * 回傳這次呼叫期間完成的對帳：呼叫端不再自己 resync。
     */
    internal suspend fun handleGone(gone: GoneEvidence): List<ReconcileOutcome> {
        val mark = reconciler.completionMark()
        refreshLocked()
        val current = runtime.state.value
        if (current != E2eeState.Off && current !is E2eeState.Unlocked) throw E2eeSyncPausedException(current)
        val target = maxOf(runtime.serverEpoch, gone.epoch ?: 0L)
        if (target > appliedEpoch()) {
            reconciler.request(target, listOf(EpochObservation(gone.epoch ?: target, gone.lastResetEpoch, "gone"), statusObservation()), ownCommitFor(target), fromGone = true, wakes = gone.epoch != null)
        } else if (reconciler.completedSince(mark).isEmpty()) {
            reconciler.request(target, listOf(EpochObservation(gone.epoch ?: target, gone.lastResetEpoch, "gone")), fromGone = true, wakes = gone.epoch != null)
        }
        reconciler.runDue()
        afterReconcile()
        return reconciler.completedSince(mark)
    }

    /**
     * 跑一個同步週期 [cycle]；週期進行中別台裝置改了帳號的加密狀態，伺服器回 409 `e2ee_state_mismatch`（什麼都沒寫入）時，
     * 這個週期結束，重新讀取狀態後以新狀態再跑一次（內容是重新準備的，不會重送被拒絕的那一份）。第二次再不符就當作失敗。
     */
    internal suspend fun withStateMismatchRestart(force: Boolean, cycle: suspend (Boolean) -> Unit) {
        try {
            cycle(force)
        } catch (mismatch: E2eeStateMismatchException) {
            noteFailure(mismatch)
            cycle(true)
        }
    }

    /** 同步失敗時看一下是不是 E2EE 狀態的訊號：是的話更新狀態，下一個週期重新讀取。 */
    internal fun noteFailure(error: Throwable) {
        when (error) {
            is E2eeSetupRequiredException -> runtime.publish(E2eeState.SetupRequired)
            is E2eeClientRequiredException, is E2eeStateMismatchException -> runtime.stale = true
        }
    }

    private fun appliedEpoch(): Long = store.meta(E2eeRuntime.META_APPLIED_EPOCH)?.toLongOrNull() ?: 0L

    /** 這個 epoch 是這台裝置自己提交的轉換嗎（日誌在 `committed`／`rebasing`）：提交要求帳號在 `fromEpoch`，所以其間不可能有重設。 */
    private fun ownCommitFor(epoch: Long): OwnCommit? = runner.openRow()
        ?.takeIf { (it.stage == TransitionStage.Committed || it.stage == TransitionStage.Rebasing) && it.toEpoch <= epoch }
        ?.let { OwnCommit(it.id, it.fromEpoch, it.toEpoch, it.legacyLedger) }

    /**
     * 伺服器進入一個新 epoch（這台裝置提交的，或別台提交的，或重設）：把「要對帳到 [target]」寫成持久的義務（目標、原因、證據），然後執行它
     * （[SyncReconciler]）。提交是舊資料的忠實轉寫，所以**不把本機紀錄標髒**，伺服器已清理的墓碑在本機移除（使用者同意省略的紀錄在
     * `sync3_local_only`，修剪略過）；重設不是忠實轉寫：伺服器的副本被刪掉，本機紀錄全部重新推送，書庫不受影響；沒有證據（舊伺服器）時保留本機資料、
     * 不修剪也不重推，並記下持久的未判定區間（applied epoch **不前移**，取得證據後補判定，ADR §11.13.9）。不能讀取時（Locked、SetupRequired）
     * 義務保留，applied epoch 不前移。
     */
    private suspend fun reconcileTo(target: Long, observations: List<EpochObservation>, own: OwnCommit?) {
        reconciler.request(target, observations, own)
        reconciler.runDue()
        afterReconcile()
    }

    /** 對帳之後：未判定的提示跟著持久的區間；這台裝置自己的轉換若在同一個交易內結束，可見階段跟著完成。 */
    private fun afterReconcile() {
        runtime.publishUnverified(store.unverified())
        runner.refreshVisiblePhase()
    }

    // ---- 啟用、輪替、切換模式、關閉（暫存提交轉換，ADR §11） ----------------------------------------

    /**
     * 備妥一次「換到新 epoch」所需的一切（ADR §5.6.1、§11.3 的步驟 1、2）：確認帳號狀態，產生轉換編號與 AMK，
     * 做出含復原金鑰（與選用的密語）的 keyring 草稿。尚未動到伺服器；UI 要使用者抄下 [E2eeEnrollment.recoveryKey]
     * 並抽驗之後，再呼叫 [startTransition]。
     */
    public suspend fun prepareTransition(mode: E2eeMode, passphrase: String? = null): E2eeEnrollment {
        return locked {
            val current = refreshLocked()
            requireStorage(current)
            when (current) {
                E2eeState.Off, E2eeState.SetupRequired, is E2eeState.Unlocked -> Unit
                else -> throw E2eeStateException(current, "Cannot change encryption while $current")
            }
            requirePolicyAllows(mode)
            SodiumPrimitives.initialize()
            buildEnrollment(mode, passphrase)
        }
    }

    /**
     * 對伺服器開始 [prepareTransition] 備妥的轉換，並一路做到停下來（ADR §11.3、§11.5）：先把轉換編號與新金鑰存進本機安全儲存，
     * `POST /transitions`（需近期驗證，被要求時丟 [ReauthRequiredException]，驗證後用同一個 [enrollment] 再呼叫一次即可），
     * 然後暫存（舊資料原封不動，這台裝置照常同步）、提交、採用新金鑰、對帳。回傳停下來的階段：
     * [E2eeTransitionPhase.Finalized]（完成）、[E2eeTransitionPhase.NeedsDecision]（有紀錄搬不過去：[resolveRejections]）、
     * [E2eeTransitionPhase.Aborted] 或 [E2eeTransitionPhase.Paused]（之後 [resumeTransition]）。進度見 [transitionPhase]。
     */
    public suspend fun startTransition(enrollment: E2eeEnrollment): E2eeTransitionPhase = try {
        val binding = locked {
            requireDraftSignIn(enrollment.plan)
            requireStartStillHolds(enrollment)
            runner.beginLocked(enrollment.plan)
        }
        runner.run(binding)
    } catch (_: BindingLostException) {
        // The sign-in changed on the way: nothing was written for this account, the new sign-in's screen is not touched.
        E2eeTransitionPhase.Aborted(E2eeAbortReason.SignedOut)
    }

    /** 重新啟動、或暫停之後繼續（ADR §11.5「恢復」）：以轉換編號向伺服器查詢，決定下一步。沒有未完成的轉換時回傳 null。 */
    public suspend fun resumeTransition(): E2eeTransitionPhase? = runner.resume()

    /**
     * [E2eeTransitionPhase.NeedsDecision] 之後：[omit] 為 true 時省略報告上的內容並繼續（呼叫前 UI 要讓使用者看過數量並明確同意），
     * false 時放棄轉換（等於 [abortTransition]）。回傳繼續之後停下來的階段。
     */
    public suspend fun resolveRejections(omit: Boolean): E2eeTransitionPhase = runner.resolve(omit)

    /** 中止轉換（任何一台裝置都可以，不需要重新驗證；D8）。舊資料沒有被動過，中止不會遺失任何東西。 */
    public suspend fun abortTransition(id: String) {
        runner.abort(id)
        runCatchingCancellable { refresh() }
            .onFailure { Log.debug("Sync") { "Reading the account state after aborting the encryption change failed; the next sync asks again" } }
    }

    /** UI 看過轉換的結果（完成、中止）之後，回到閒置。 */
    public fun dismissTransitionResult() {
        runner.acknowledge()
    }

    /** 明文帳號（或 `required` 實例上待設定的帳號）啟用 E2EE；回傳復原金鑰。轉換停下來而沒有完成時丟型別化例外。 */
    public suspend fun enable(mode: E2eeMode, passphrase: String? = null): String {
        val before = refresh()
        if (before is E2eeState.Unlocked) throw E2eeStateException(before, "Encryption is already on")
        return finishWith(prepareTransition(mode, passphrase))
    }

    /** 輪替 AMK（裝置遺失）：新 epoch、新復原金鑰；PRF wrap 要重新加入。回傳新的復原金鑰。 */
    public suspend fun rotate(passphrase: String? = null): String {
        val mode = (runtime.state.value as? E2eeState.Unlocked)?.mode
            ?: throw E2eeStateException(runtime.state.value, "Rotating the key needs an unlocked account")
        return finishWith(prepareTransition(mode, passphrase))
    }

    /** 標準與盲化互轉：新 epoch；回傳新的復原金鑰。 */
    public suspend fun switchMode(mode: E2eeMode, passphrase: String? = null): String {
        val current = (runtime.state.value as? E2eeState.Unlocked)
            ?: throw E2eeStateException(runtime.state.value, "Switching the mode needs an unlocked account")
        require(current.mode != mode) { "The account already uses $mode" }
        return finishWith(prepareTransition(mode, passphrase))
    }

    /** 草稿是在這個登入（伺服器、使用者、裝置、generation）下做的嗎：不是就不碰它。 */
    private fun requireDraftSignIn(plan: TransitionPlan) {
        if (plan.binding != SyncBinding.capture(context, tokens)) {
            throw EpochConflictException("The sign-in changed since this change was prepared; prepare it again", null)
        }
    }

    /** 開始前的鎖內核對：一般草稿看已發布的帳號；「直接啟用加密」重新核對同一個暫停狀態與政策。 */
    private suspend fun requireStartStillHolds(enrollment: E2eeEnrollment) {
        val suspectedStart = enrollment.suspectedStart
        if (suspectedStart != null) {
            val status = requireEncryptedStart(suspectedStart, enrollment.mode).status
            requireDraftCurrent(enrollment.plan, status.encryption, status.epoch)
            return
        }
        val current = refreshLocked()
        // Suspected: the published account is still the old one, so the draft's starting point alone would not stop it.
        if (current is E2eeState.DowngradeSuspected) throw E2eeStateException(current, "Cannot change encryption while $current")
        requireDraftCurrent(enrollment.plan, runtime.encryption, runtime.serverEpoch)
    }

    /** 帳號仍在草稿的起點（模式與 epoch）嗎：不是（別台改過）就不存金鑰也不呼叫伺服器。 */
    private fun requireDraftCurrent(plan: TransitionPlan, encryption: String, epoch: Long) {
        if (encryption != plan.from || epoch != plan.fromEpoch) {
            throw EpochConflictException("The account moved to epoch $epoch; start the change again", epoch)
        }
    }

    /** 關閉加密：呼叫前 UI 要明確提示「伺服器將能讀取你的資料」。轉換停下來而沒有完成時丟型別化例外。 */
    public suspend fun disable() {
        val phase = startDisable() ?: return
        finished(phase)
    }

    /** [disable]，但回傳停下來的階段（[startTransition] 的規則）；帳號本來就沒有加密時回傳 null。 */
    public suspend fun startDisable(): E2eeTransitionPhase? = try {
        val binding = locked {
            val current = refreshLocked()
            if (current == E2eeState.Off) return@locked null
            val unlocked = current as? E2eeState.Unlocked
                ?: throw E2eeStateException(current, "Turning encryption off needs an unlocked account")
            if (policy.value?.mode == E2eePolicy.PolicyMode.Required) throw E2eePolicyException("The instance requires encryption")
            runner.beginLocked(TransitionPlan(newTransitionId(), TransitionStep(unlocked.mode.wire, unlocked.epoch, "none"), null, null, SyncBinding.capture(context, tokens)))
        }
        binding?.let { runner.run(it) }
    } catch (_: BindingLostException) {
        E2eeTransitionPhase.Aborted(E2eeAbortReason.SignedOut)
    }

    private suspend fun finishWith(enrollment: E2eeEnrollment): String {
        finished(startTransition(enrollment))
        return enrollment.recoveryKey
    }

    /** 轉換停下來的階段：完成就回傳，其他丟型別化例外（要逐步處理的呼叫端直接用 [startTransition] 與 [transitionPhase]）。 */
    private fun finished(phase: E2eeTransitionPhase): E2eeTransitionPhase.Finalized = when (phase) {
        is E2eeTransitionPhase.Finalized -> phase
        is E2eeTransitionPhase.NeedsDecision -> throw E2eeTransitionNeedsDecisionException(phase.report)
        is E2eeTransitionPhase.Paused -> throw E2eeTransitionPausedException(phase.reason)
        is E2eeTransitionPhase.Aborted -> throw E2eeTransitionAbortedException(phase.reason)
        else -> throw E2eeStateException(runtime.state.value, "The encryption change did not finish: $phase")
    }

    /**
     * 重設前的確認（ADR §11.13.7）：讀一次帳號的狀態，固定身分與 epoch。UI 把「將清除 epoch N 的同步資料」給使用者看，
     * 他確認之後用 [reset] 送出**同一個** epoch。
     */
    public suspend fun prepareReset(): E2eeResetConfirmation = locked {
        refreshLocked()
        E2eeResetConfirmation(SyncBinding.capture(context, tokens), runtime.serverEpoch, runtime.encryption)
    }

    /**
     * 全部金鑰都遺失：清掉伺服器上的同步資料（連同進行中的轉換）並關閉加密（本機書庫不受影響）。送的是使用者確認的 epoch
     * （[E2eeResetConfirmation.fromEpoch]）：近期驗證之後重試、結果不明後再按一次，都是同一個；伺服器說 epoch 已經動過（`409`）
     * 或身分已換時丟 [E2eeResetConfirmationStaleException]，什麼都沒刪，必須重新確認。回應與它引起的一切（忘掉金鑰、重新讀取狀態）
     * 是一個受保護的步驟：任何一處被取消或失敗，結果都是不明（暫停並重讀），不會停在一半。
     */
    public suspend fun reset(confirmation: E2eeResetConfirmation): Unit = locked {
        val binding = confirmation.binding
        if (confirmation.stale || !binding.isCurrent(context, tokens)) {
            confirmation.stale = true
            throw E2eeResetConfirmationStaleException(null)
        }
        val result = try {
            resetOnServer(binding, confirmation.fromEpoch)
        } catch (conflict: EpochConflictException) {
            // The account moved on since this was confirmed (nothing was deleted): read it again so the user confirms what is there now.
            confirmation.stale = true
            runCatchingCancellable { refreshLocked() }
            throw E2eeResetConfirmationStaleException(conflict.currentEpoch ?: runtime.serverEpoch, conflict)
        }
        forgetAfterReset(binding, result)
        reconcileTo(result.epoch, listOf(EpochObservation(result.epoch, result.lastResetEpoch, "reset")), null)
    }

    /** 重設的請求；結果不明（取消、網路、伺服器錯誤、讀不懂的回應）時，不信任原來的狀態：暫停並重讀。 */
    private suspend fun resetOnServer(binding: SyncBinding, fromEpoch: Long): WireTransitionResult {
        var settled = false
        // Written before it is sent: a lost answer is still recognised as this device's own reset.
        pin.noteReset(binding.serverUrl, binding.userId, fromEpoch)
        try {
            val result = tokens.authed(binding.generation) { api.e2eeReset(binding.serverUrl, it, fromEpoch) }
            requireResetAnswer(result, binding, fromEpoch)
            settled = true
            return result
        } catch (failure: SyncApiException) {
            // A definite refusal (4xx) changed nothing; anything else may have been applied.
            settled = !outcomeUnknown(failure)
            if (settled) pin.clearReset()
            throw failure
        } finally {
            if (!settled) leaveUnknown()
        }
    }

    /** The answer must say none at a later epoch, and must be for the sign-in that asked (one that arrives after another sign-in took over is not). */
    private fun requireResetAnswer(result: WireTransitionResult, binding: SyncBinding, fromEpoch: Long) {
        if (result.encryption != "none" || result.epoch <= fromEpoch) throw inconsistentResult()
        if (!binding.isCurrent(context, tokens)) throw SyncApiException(HTTP_UNAUTHORIZED, "unauthorized", "The sign-in changed while the reset ran")
    }

    /**
     * 重設的回應之後的一切是一個受保護的步驟：任何一處失敗或被取消，結果都是不明，不會停在一半。金鑰只清 epoch 不大於結果 epoch 的
     * （ADR §11.13.6）；伺服器已刪除所有轉換，未結束的日誌列以它自己的編號丟棄。
     */
    private suspend fun forgetAfterReset(binding: SyncBinding, result: WireTransitionResult) {
        var done = false
        try {
            pin.accept(binding.serverUrl, binding.userId, result.encryption)
            keyStore.removeActiveUpTo(binding.serverUrl, binding.userId, result.epoch)
            runner.onReset(binding.serverUrl, binding.userId)
            refreshLocked()
            done = true
        } finally {
            if (!done) leaveUnknown()
        }
    }

    /** 結果不明：暫停同步，下個週期（或 refresh）讀到伺服器的狀態才繼續。 */
    private fun leaveUnknown() {
        runtime.publish(E2eeState.Unknown)
        runtime.stale = true
    }

    /** 請求可能已被伺服器處理：沒有回應（網路、逾時）、伺服器錯誤，或 2xx 但內容讀不懂。 */
    private fun outcomeUnknown(failure: SyncApiException): Boolean = failure.status !in HTTP_CLIENT_ERRORS || failure.status == HTTP_REQUEST_TIMEOUT

    private fun inconsistentResult() = SyncApiException(HTTP_OK_STATUS, "bad_response", "The server's answer does not match the requested change")

    @OptIn(ExperimentalUuidApi::class)
    private fun newTransitionId(): String = Uuid.random().toString()

    /** 草稿的起點：帳號目前的模式與 epoch。 */
    private class DraftSource(val encryption: String, val epoch: Long, val suspectedStart: E2eeState.DowngradeSuspected? = null)

    private fun buildEnrollment(mode: E2eeMode, passphrase: String?, source: DraftSource = DraftSource(runtime.encryption, runtime.serverEpoch)): E2eeEnrollment {
        val userId = requireUserId()
        val fromEpoch = source.epoch
        val epoch = fromEpoch + 1
        val amk = SodiumPrimitives.randomBytes(E2ee.KEY_BYTES)
        val rk = RecoveryKey.generate()
        val kWrap = E2ee.recoveryWrapKey(rk)
        var handedOver = false
        try {
            val wraps = ArrayList<KeyringWrap>()
            wraps += wrapMaker.wrapWith(kWrap, amk, userId, epoch, E2ee.WRAP_TYPE_RECOVERY, wrapMaker.newWrapId(), null, null)
            if (!passphrase.isNullOrEmpty()) wraps += wrapMaker.passphraseWrap(passphrase, amk, userId, epoch)
            val keyring = Keyring(epoch = epoch, mode = mode.wire, check = E2ee.check(amk, userId, epoch), wraps = wraps)
            val plan = TransitionPlan(newTransitionId(), TransitionStep(source.encryption, fromEpoch, mode.wire), keyring, amk, SyncBinding.capture(context, tokens))
            return E2eeEnrollment(mode, RecoveryKey.encode(rk), plan, source.suspectedStart).also { handedOver = true }
        } finally {
            SodiumPrimitives.destroy(rk)
            SodiumPrimitives.destroy(kWrap)
            if (!handedOver) SodiumPrimitives.destroy(amk)
        }
    }

    // ---- 解鎖 -------------------------------------------------------------------------------

    /** 用使用者輸入的復原金鑰解鎖。 */
    public suspend fun unlockWithRecoveryKey(text: String) {
        locked {
            val (keyring, userId) = lockedKeyring()
            val rk = RecoveryKey.parse(text) ?: throw E2eeUnlockException(E2eeUnlockFailure.MalformedRecoveryKey)
            val kWrap = E2ee.recoveryWrapKey(rk)
            try {
                // The one key is tried against every recovery wrap: it is wiped here, after all attempts, not per attempt.
                completeUnlock(unlockFromWraps(keyring, userId, E2ee.WRAP_TYPE_RECOVERY, wipeKeys = false) { kWrap })
            } finally {
                SodiumPrimitives.destroy(rk)
                SodiumPrimitives.destroy(kWrap)
            }
        }
    }

    /** 用密語解鎖。Argon2id 很耗時間與記憶體，呼叫端別在主執行緒等它。 */
    public suspend fun unlockWithPassphrase(passphrase: String) {
        locked {
            val (keyring, userId) = lockedKeyring()
            val amk = unlockFromWraps(keyring, userId, E2ee.WRAP_TYPE_PASSPHRASE) { wrap ->
                wrap.kdf?.let { runCatching { E2ee.passphraseKey(passphrase, it) }.getOrNull() }
            }
            completeUnlock(amk)
        }
    }

    /** 用 PRF Passkey 的 `K_prf`（32 bytes）解鎖。取得 K_prf 的流程由 Passkey 交接負責；K_prf 由呼叫端清掉。 */
    public suspend fun unlockWithPrf(credentialId: ByteArray, kPrf: ByteArray) {
        unlockWithPrf(captureBinding(), credentialId, kPrf)
    }

    /**
     * 目前登入的身分，在**同步週期鎖內**取得（§11.14.1）：Passkey 交接與 PRF 的寫入帶它，換了帳號就在鎖內核對失敗，不寫入別人的帳號。
     */
    internal suspend fun captureBinding(): SyncBinding = locked { SyncBinding.capture(context, tokens) }

    /** 身分已換就丟 401：什麼都沒寫（§11.14.1）。 */
    private fun requireBinding(binding: SyncBinding?) {
        if (binding != null && !binding.isCurrent(context, tokens)) {
            throw SyncApiException(HTTP_UNAUTHORIZED, "unauthorized", "The sign-in changed since this was prepared")
        }
    }

    /** [unlockWithPrf]，只在 [binding]（登入或交接開始時的身分）還是現在的登入時才解鎖。 */
    internal suspend fun unlockWithPrf(binding: SyncBinding, credentialId: ByteArray, kPrf: ByteArray) {
        locked {
            requireBinding(binding)
            val (keyring, userId) = lockedKeyring()
            val id = Base64Url.encode(credentialId)
            val wrap = keyring.wraps.firstOrNull { it.type == E2ee.WRAP_TYPE_PRF && it.id == id }
                ?: throw E2eeUnlockException(E2eeUnlockFailure.NoSuchWrap)
            val amk = E2ee.unlock(kPrf, wrap, userId, keyring) ?: throw E2eeUnlockException(E2eeUnlockFailure.WrongKey)
            completeUnlock(amk)
        }
    }

    private suspend fun lockedKeyring(): Pair<Keyring, String> {
        SodiumPrimitives.initialize()
        requireLocked(refreshLocked())
        val keyring = runtime.keyring ?: throw E2eeUnlockException(E2eeUnlockFailure.KeyringMissing)
        return keyring to requireUserId()
    }

    private fun requireLocked(current: E2eeState): E2eeState.Locked {
        if (current is E2eeState.Unsupported) throw E2eeUnsupportedStorageException(current.reason)
        return current as? E2eeState.Locked ?: throw E2eeStateException(current, "The account is not locked")
    }

    private fun unlockFromWraps(
        keyring: Keyring,
        userId: String,
        type: String,
        wipeKeys: Boolean = true,
        wrapKey: (KeyringWrap) -> ByteArray?,
    ): ByteArray {
        val candidates = keyring.wraps.filter { it.type == type }
        if (candidates.isEmpty()) throw E2eeUnlockException(E2eeUnlockFailure.NoSuchWrap)
        for (wrap in candidates) {
            val key = wrapKey(wrap) ?: continue
            try {
                E2ee.unlock(key, wrap, userId, keyring)?.let { return it }
            } finally {
                if (wipeKeys) SodiumPrimitives.destroy(key)
            }
        }
        throw E2eeUnlockException(E2eeUnlockFailure.WrongKey)
    }

    private suspend fun completeUnlock(amk: ByteArray) {
        val url = context.baseUrl
        val userId = requireUserId()
        val epoch = runtime.serverEpoch
        val mode = E2eeMode.fromWire(runtime.encryption) ?: error("Unlocking an account without encryption")
        try {
            keyStore.save(url, userId, epoch, amk)
            // Unlocked@E: the keys of older epochs go with it (§11.13.6, never one above E), at once and not only at the next read of the state: until then a key of a
            // finished epoch would outlive the unlock for as long as nothing happened to read the state again.
            keyStore.removeActiveBelow(url, userId, epoch)
            runtime.publish(E2eeState.Unlocked(epoch, mode), runtime.account, SyncCipher(amk, userId, epoch, mode))
        } finally {
            SodiumPrimitives.destroy(amk)
        }
        hooks.publishState()
        hooks.requestSync()
    }

    // ---- keyring 的 wrap -------------------------------------------------------------------

    /** 最近一次讀到的 keyring 裡有哪些 wrap（Locked 與 Unlocked 都可讀；沒有 keyring 時為空）。 */
    public fun wraps(): List<E2eeWrapInfo> =
        runtime.keyring?.wraps.orEmpty().map { E2eeWrapInfo(it.type, it.id, it.label, it.createdAt) }

    /** 敏感操作被伺服器要求近期驗證（[ReauthRequiredException]）時，用密碼取得 5 分鐘的近期驗證（ADR §6.3）。 */
    public suspend fun reauthWithPassword(password: String) {
        tokens.withSession { url, token -> api.reauth(url, token, password) }
    }

    /** 盲化帳號分享或評論前，是否已選過「不再詢問」而直接揭露作品（這台裝置的偏好）。 */
    public fun disclosureAutoConfirm(): Boolean = disclosureStore.autoConfirm()

    public fun setDisclosureAutoConfirm(enabled: Boolean) {
        disclosureStore.setAutoConfirm(enabled)
    }

    /** 設定（或換掉）密語。 */
    public suspend fun addPassphrase(passphrase: String) {
        require(passphrase.isNotEmpty()) { "The passphrase is empty" }
        changeKeyring { keyring, cipher ->
            val kept = keyring.wraps.filter { it.type != E2ee.WRAP_TYPE_PASSPHRASE }
            keyring.copy(wraps = kept + cipherPassphraseWrap(passphrase, cipher))
        }
    }

    public suspend fun removePassphrase() {
        changeKeyring { keyring, _ -> keyring.copy(wraps = keyring.wraps.filter { it.type != E2ee.WRAP_TYPE_PASSPHRASE }) }
    }

    /**
     * 重新產生復原金鑰的第一步：只在本機產生新金鑰與它的 wrap，**不動伺服器**，舊的復原金鑰此時仍然有效。
     * UI 要顯示新金鑰、讓使用者抄寫並抽驗，之後才呼叫 [commitRecoveryKeyRegeneration]；使用者取消就什麼都不用做。
     */
    public suspend fun prepareRecoveryKeyRegeneration(): E2eeRecoveryDraft {
        return locked {
            val current = refreshLocked()
            val cipher = runtime.cipher
            if (current !is E2eeState.Unlocked || cipher == null) {
                throw E2eeStateException(current, "Regenerating the recovery key needs an unlocked account")
            }
            SodiumPrimitives.initialize()
            val rk = RecoveryKey.generate()
            val kWrap = E2ee.recoveryWrapKey(rk)
            try {
                val wrap = withAmk(cipher) { amk ->
                    wrapMaker.wrapWith(kWrap, amk, cipher.userId, cipher.epoch, E2ee.WRAP_TYPE_RECOVERY, wrapMaker.newWrapId(), null, null)
                }
                E2eeRecoveryDraft(RecoveryKey.encode(rk), cipher.epoch, wrap, SyncBinding.capture(context, tokens))
            } finally {
                SodiumPrimitives.destroy(rk)
                SodiumPrimitives.destroy(kWrap)
            }
        }
    }

    private fun requireDraftEpoch(draft: E2eeRecoveryDraft, cipher: SyncCipher) {
        if (cipher.epoch != draft.epoch) throw E2eeStateException(runtime.state.value, "The account moved to another epoch; start again")
    }

    /** 重新產生復原金鑰的第二步（使用者已抄寫並抽驗）：一次 PUT keyring，用新的復原金鑰 wrap 換掉舊的，舊金鑰才作廢。 */
    public suspend fun commitRecoveryKeyRegeneration(draft: E2eeRecoveryDraft) {
        if (draft.discarded) throw SyncApiException(HTTP_UNAUTHORIZED, "unauthorized", "The sign-in changed since this was prepared; start again")
        try {
            changeKeyring(draft.binding) { keyring, cipher ->
                requireDraftEpoch(draft, cipher)
                keyring.copy(wraps = keyring.wraps.filter { it.type != E2ee.WRAP_TYPE_RECOVERY } + draft.wrap)
            }
        } catch (changed: SyncApiException) {
            // Another sign-in (even of an account at the same epoch): the draft is dropped, nothing was written.
            if (!draft.binding.isCurrent(context, tokens)) draft.discarded = true
            throw changed
        }
    }

    /**
     * 加入 PRF Passkey 的 wrap（K_prf 由 Passkey 流程提供）。同一把 Passkey 已有 wrap 時視為已完成，什麼都不改
     * （不會觸發近期驗證）；[replace] 為 true 才明確換掉它。
     */
    public suspend fun addPrfWrap(credentialId: ByteArray, kPrf: ByteArray, label: String? = null, replace: Boolean = false) {
        addPrfWrap(null, credentialId, kPrf, label, replace)
    }

    /** [addPrfWrap]，帶交接開始時的身分：在鎖內第一行核對，不符就丟 401，不寫入 keyring。 */
    internal suspend fun addPrfWrap(binding: SyncBinding?, credentialId: ByteArray, kPrf: ByteArray, label: String? = null, replace: Boolean = false) {
        require(kPrf.size == E2ee.KEY_BYTES) { "K_prf must be 32 bytes" }
        val id = Base64Url.encode(credentialId)
        changeKeyring(binding) { keyring, cipher ->
            if (!replace && keyring.wraps.any { it.type == E2ee.WRAP_TYPE_PRF && it.id == id }) return@changeKeyring keyring
            val wrap = withAmk(cipher) { amk ->
                wrapMaker.wrapWith(kPrf, amk, cipher.userId, cipher.epoch, E2ee.WRAP_TYPE_PRF, id, null, label?.take(MAX_LABEL))
            }
            keyring.copy(wraps = keyring.wraps.filterNot { it.type == E2ee.WRAP_TYPE_PRF && it.id == id } + wrap)
        }
    }

    public suspend fun removePrfWrap(credentialId: ByteArray) {
        val id = Base64Url.encode(credentialId)
        changeKeyring { keyring, _ -> keyring.copy(wraps = keyring.wraps.filterNot { it.type == E2ee.WRAP_TYPE_PRF && it.id == id }) }
    }

    private suspend fun changeKeyring(binding: SyncBinding? = null, change: (Keyring, SyncCipher) -> Keyring) {
        locked {
            requireBinding(binding)
            val current = refreshLocked()
            val cipher = runtime.cipher
            if (current !is E2eeState.Unlocked || cipher == null) {
                throw E2eeStateException(current, "Changing the keyring needs an unlocked account")
            }
            val keyring = runtime.keyring ?: throw E2eeUnlockException(E2eeUnlockFailure.KeyringMissing)
            check(keyring.epoch == current.epoch) { "The keyring belongs to another epoch" }
            val updated = change(keyring, cipher)
            if (updated == keyring) return@locked // nothing to change: no request, no re-authentication
            val url = context.baseUrl
            val version = runCatchingCancellable { tokens.authed(tokens.currentGeneration) { api.putKeyring(url, it, updated, runtime.keyringVersion) } }
                // 另一台裝置改過 keyring：讀回最新的，由呼叫端決定要不要重試。
                .onFailure { if (it is KeyringConflictException) refreshLocked() }
                .getOrThrow()
            runtime.replaceKeyring(updated, version)
        }
    }

    private fun cipherPassphraseWrap(passphrase: String, cipher: SyncCipher): KeyringWrap =
        withAmk(cipher) { amk -> wrapMaker.passphraseWrap(passphrase, amk, cipher.userId, cipher.epoch) }

    private fun <T> withAmk(cipher: SyncCipher, block: (ByteArray) -> T): T {
        val amk = cipher.amkBytes()
        try {
            return block(amk)
        } finally {
            SodiumPrimitives.destroy(amk)
        }
    }

    // ---- 裝置轉移 -------------------------------------------------------------------------------

    /** 新裝置：建立轉移請求（只送承諾）。之後輪詢 [checkHandoff]。 */
    public suspend fun requestHandoff(): E2eeHandoffSession = handoffs.request()

    /** 舊裝置：列出還沒有人回應的請求。 */
    public suspend fun pendingHandoffs(): List<E2eeHandoffOffer> = handoffs.pending()

    /** 舊裝置：使用者選了一個請求。之後輪詢 [checkHandoff]。 */
    public suspend fun respondHandoff(offer: E2eeHandoffOffer): E2eeHandoffSession = handoffs.respond(offer)

    /** 兩端：問一次信箱並往前走一步。回傳 [E2eeHandoffStatus.Compare] 時顯示 6 位數。 */
    public suspend fun checkHandoff(session: E2eeHandoffSession): E2eeHandoffStatus = handoffs.check(session)

    /**
     * 兩端：使用者按了「數字一致」。舊裝置此時才送出 AMK；新裝置此時（或之後收到時）才解開它並解鎖。
     */
    public suspend fun confirmHandoff(session: E2eeHandoffSession): E2eeHandoffStatus = handoffs.confirm(session)

    /** 兩端：使用者按了「不一致」或取消。 */
    public suspend fun cancelHandoff(session: E2eeHandoffSession) {
        handoffs.cancel(session)
    }

    /** 兩端：畫面關掉了。 */
    public fun abandonHandoff(session: E2eeHandoffSession) {
        handoffs.abandon(session)
    }

    // ---- 揭露（盲化帳號的社群功能） ---------------------------------------------------------------

    /** 讓伺服器得知帳號持有 [work]（`POST /works/disclose`）。UI 要先請使用者確認。 */
    public suspend fun disclose(work: WireWork) {
        disclosureStore.disclose(work)
    }

    public suspend fun disclosures(): List<WireDisclosure> = disclosureStore.list()

    /** The sign-in as a number: an action that spans a question to the user (the disclosure dialog) keeps it and compares before it goes on. */
    public fun signInStamp(): Long = tokens.currentGeneration

    /**
     * The "do not ask again" preference of the sign-in [stamp] ([signInStamp], taken when the action began): written under the cycle lock (which a
     * sign-in also holds), and only while that sign-in is the current one; another account never receives it (401).
     */
    public suspend fun setDisclosureAutoConfirm(enabled: Boolean, stamp: Long) {
        locked {
            requireSignIn(stamp)
            disclosureStore.setAutoConfirm(enabled)
        }
    }

    /** 撤回揭露：評論保留，但無法再編輯。 */
    public suspend fun withdrawDisclosure(hash: String) {
        disclosureStore.withdraw(hash)
    }

    /** The sign-in an action began under is still the current one; otherwise it is stopped (401), nothing sent or written for another account. */
    private fun requireSignIn(generation: Long) {
        if (tokens.currentGeneration != generation) throw SyncApiException(HTTP_UNAUTHORIZED, "unauthorized", "The sign-in changed during the action")
    }

    /** 這個帳號對社群寫入的要求；盲化帳號才有限制。 */
    internal suspend fun socialRequirement(generation: Long = tokens.currentGeneration): SocialRequirement {
        if (!runtime.known) {
            locked {
                requireSignIn(generation)
                refreshLocked()
            }
        }
        requireSignIn(generation)
        // A suspected downgrade sends nothing, the social writes (which name the work) included.
        (runtime.state.value as? E2eeState.DowngradeSuspected)?.let { throw E2eeSyncPausedException(it) }
        if (runtime.encryption != E2eeMode.Blinded.wire) return SocialRequirement.None
        return if (policy.value?.social == E2eePolicy.SocialPolicy.Disabled) SocialRequirement.Disabled else SocialRequirement.Disclose
    }

    /** [socialRequirement] for a send that is itself the disclosure: only a paused account or an instance with social off stops it. */
    private suspend fun requireSocialAllowed(generation: Long) {
        if (socialRequirement(generation) == SocialRequirement.Disabled) throw E2eeSocialDisabledException(SOCIAL_DISABLED)
    }

    /** 盲化帳號分享或評論前：作品已揭露就放行，否則要有使用者確認（[confirm]）才揭露，沒有就丟 [DisclosureRequiredException]。 */
    internal suspend fun ensureDisclosed(workHash: String, confirm: Boolean, generation: Long, workOf: suspend (String) -> WireWork?) {
        disclosureStore.ensure(workHash, confirm, generation, workOf)
    }

    // ---- 共用 -------------------------------------------------------------------------------

    private suspend fun <T> locked(block: suspend () -> T): T = hooks.withCycleLock(block)

    private fun requireUserId(): String = store.meta(META_USER_ID) ?: error("Not signed in")

    private suspend fun requireStorage(state: E2eeState) {
        val status = if (state is E2eeState.Unsupported) null else secureStorage.status()
        val refusal = when {
            state is E2eeState.Unsupported -> E2eeUnsupportedStorageException(state.reason)
            status is SecureStorageStatus.Unsupported -> E2eeUnsupportedStorageException(status.reason)
            status is SecureStorageStatus.Unavailable -> SecureStorageUnavailableException(status.reason)
            else -> null
        }
        if (refusal != null) throw refusal
    }

    private fun requirePolicyAllows(mode: E2eeMode) {
        val current = policy.value ?: return
        if (mode !in current.allowedModes) throw E2eePolicyException("The instance's policy does not allow $mode")
    }

    private companion object {
        const val MAX_LABEL = 64
        const val SOCIAL_DISABLED = "This instance turned sharing and reviews off for encrypted accounts"
        val HTTP_SUCCESS = 200..299
        const val HTTP_OK_STATUS = 200
        const val HTTP_REQUEST_TIMEOUT = 408
        const val HTTP_UNAUTHORIZED = 401
        val HTTP_CLIENT_ERRORS = 400..499
    }
}
