package dev.shinsou.kmp.sync.v3

import app.cash.sqldelight.db.SqlDriver
import dev.shinsou.kmp.concurrent.runCatchingCancellable
import dev.shinsou.kmp.concurrent.withLock
import dev.shinsou.kmp.data.ShinsouRepository
import dev.shinsou.kmp.domain.model.Manga
import dev.shinsou.kmp.content.acquisition.SyncedLocalSource
import dev.shinsou.kmp.domain.model.Publication
import dev.shinsou.kmp.domain.model.PublicationKey
import dev.shinsou.kmp.domain.model.SourceKey
import dev.shinsou.kmp.logging.Log
import dev.shinsou.kmp.contract.AccountPackage
import dev.shinsou.kmp.data.AppSnapshot
import dev.shinsou.kmp.contract.AccountRepository
import dev.shinsou.kmp.files.KeyValueStore
import dev.shinsou.kmp.sync.v3.e2ee.DisclosureRequiredException
import dev.shinsou.kmp.sync.v3.e2ee.E2eeKeyStore
import dev.shinsou.kmp.sync.v3.e2ee.E2eeOptions
import dev.shinsou.kmp.sync.v3.e2ee.E2eeManager
import dev.shinsou.kmp.sync.v3.e2ee.E2eeRecheck
import dev.shinsou.kmp.sync.v3.e2ee.E2eeSocialDisabledException
import dev.shinsou.kmp.sync.v3.e2ee.E2eeState
import dev.shinsou.kmp.sync.v3.e2ee.E2eeSyncPausedException
import dev.shinsou.kmp.sync.v3.e2ee.PassphraseKdfParams
import dev.shinsou.kmp.sync.v3.e2ee.SecureStorageCapability
import dev.shinsou.kmp.sync.v3.e2ee.SocialRequirement
import dev.shinsou.kmp.sync.v3.e2ee.TransitionJournal
import dev.shinsou.kmp.sync.v3.e2ee.TransitionTimings
import dev.shinsou.kmp.sync.v3.passkey.PasskeyAuthenticator
import dev.shinsou.kmp.sync.v3.passkey.SyncPasskeyServices
import kotlinx.coroutines.CancellationException
import kotlin.concurrent.Volatile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlin.time.Clock

/** [Deferred]: a replacement of the library is not on disk yet, so the cycle did nothing (section 9.22); neither a success nor a failure. */
private enum class CycleOutcome { Success, Transient, Permanent, Deferred }

/**
 * Sync v3 client: account and device management, dirty tracking, push, pull, realtime stream and
 * projection of server records onto the local library. See ADR-0003 and the server's
 * `docs/spec/sync-semantics.md`.
 *
 * A facade: it owns [cycleMutex] and the order of a cycle ([cycleBody]); the work is done by
 * collaborators that each own their state ([SyncClockKeeper], [SyncSessionTokens], [SyncTriggers],
 * [SyncDirtyTracker], [SyncPuller], [SyncStatePublisher]) or none ([SyncPromoter], [SyncPusher],
 * [SyncSocialClient]).
 */
@Suppress("LargeClass") // The facade of the UI-facing sync client: one method per entry point; the work is in the collaborators.
public class SyncV3Service internal constructor(
    private val repository: ShinsouRepository,
    private val store: SyncV3Store,
    private val identity: SyncIdentityResolver,
    private val legacyKeys: LegacySourceKeyCache,
    private val api: SyncApi,
    private val secrets: SyncSecretStore,
    private val scope: CoroutineScope,
    private val device: SyncDeviceInfo,
    private val resolveLegacySource: suspend (Long) -> SourceKey?,
    private val resolveCreatableSource: suspend (packageId: String, sourceId: String) -> SourceKey?,
    private val nowMillis: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    private val pushDebounceMillis: Long = PUSH_DEBOUNCE_MILLIS,
    private val autoSyncAfterSignIn: Boolean = true,
    automaticIntervalMillis: Long = MIN_AUTOMATIC_INTERVAL_MILLIS,
    private val sourceInfo: suspend () -> Map<Pair<String, String>, SyncSourceInfo> = { emptyMap() },
    secureStorage: SecureStorageCapability = SecureStorageCapability.Supported,
    passphraseKdf: PassphraseKdfParams = PassphraseKdfParams.Default,
    passkeyAuthenticator: PasskeyAuthenticator? = null,
    recheckWait: suspend (Long) -> Unit = { delay(it) },
    transitionWait: suspend (Long) -> Unit = { delay(it) },
    /** The wait of a device hand-off's expiry timer; a test gives it virtual time. */
    handoffWait: suspend (Long) -> Unit = { delay(it) },
    /** The app's stable installation id (ADR-0015 §11.14.6): sent with every sign-in so signing in again claims the same device row. */
    private val installationIds: SyncInstallationIdStore = SyncInstallationIdStore.None,
    /** How long an encryption change may hold the sync cycle lock (ADR-0015 §11.14.8); tests shorten it. */
    transitionTimings: TransitionTimings = TransitionTimings(),
    /** A clock that keeps counting while the device sleeps (Android: `elapsedRealtime`; iOS: `CLOCK_MONOTONIC`); null: the default (the JVM's `nanoTime` on the desktop). */
    monotonicMillis: (() -> Long)? = null,
    /**
     * Whether this device's repository [String] may go to the account (the composition passes "pinned
     * to a publisher"). https is required on top of whatever this says. Required, with no default: a
     * default that admitted every https repository would let an unsigned one into the sync (section 9.35).
     */
    private val repositoriesSyncable: suspend (Set<String>) -> Set<String>,
    /**
     * The addresses a host name resolves to, from where this device is (the platform resolver the plugin network uses); a
     * name that does not resolve is refused. The default resolves nothing, so no name may go up until the composition says how.
     */
    resolveRepositoryHost: suspend (host: String) -> List<String> = { emptyList() },
    /** The identity of a repository under every spelling of its URL (its trust key); null when it has none. */
    repositoryIdentityOf: (String) -> String? = ::defaultRepositoryIdentity,
) : SyncClient {
    private val context = SyncV3Context(repository, store, identity, api, nowMillis, repositoryIdentityOf = repositoryIdentityOf).also {
        it.credentialsUnprotected = { secrets.protection == SecretProtection.PlainFile }
        monotonicMillis?.let { clock -> it.monotonicMillis = clock }
    }
    private val leaving = RepositoriesLeaving(repositoriesSyncable, RepositoryAddressGate(resolveRepositoryHost, nowMillis), context.gateMemory)
    private val publisher = SyncStatePublisher(context)
    override val state: StateFlow<SyncUiState> = publisher.state

    /**
     * Repositories the account knows about (live server records), as suggestions for this device.
     * Merging them never changes this device's own repository list; empty when signed out.
     */
    public val accountRepositories: StateFlow<List<AccountRepository>> = publisher.accountRepositories

    /**
     * Packages the account has used (live `package` records), so this device can offer to install
     * them. Empty when signed out or when the packages switch is off here.
     */
    public val accountPackages: StateFlow<List<AccountPackage>> = publisher.accountPackages

    private val cycleMutex = Mutex()
    internal val clocks = SyncClockKeeper(store, nowMillis)
    private val timing = SyncCycleTiming()
    private val keyStore = E2eeKeyStore(secrets)
    private val tokens: SyncSessionTokens = SyncSessionTokens(
        context,
        secrets,
        scope,
        keyStore,
        SessionCallbacks(
            onExpired = { unconfirmed ->
                triggers.stopBackgroundWork()
                publisher.update {
                    it.copy(signedIn = false, sessionExpired = true, sessionExpiredUnconfirmed = unconfirmed, syncing = false, streamConnected = false)
                }
            },
            onUnsavedChanged = { unsaved -> publisher.update { it.copy(credentialsUnsaved = unsaved) } },
            // The refresh was rate limited and the wait is over: if work is waiting, a sync is scheduled.
            onBackoffOver = { if (store.meta(META_SIGNED_IN) == "1" && context.pendingLocalCount() > 0) triggers.signalDirty() },
            // The record of the installation this sign-in was made with, as it is stored: never a new one (a secret the server does not know). Null: missing,
            // corrupt or another installation's (the caller requires a new sign-in); an unreadable store throws (transient).
            installationSecret = {
                val expected = store.meta(META_SIGNIN_INSTALLATION)
                // Always the record as it is stored now: no copy in memory.
                installationIds.existing()?.takeIf { expected == null || it.id == expected }?.secret
            },
        ),
    )
    private val triggers: SyncTriggers = SyncTriggers(
        context,
        scope,
        tokens,
        publisher,
        SyncTriggerSettings(pushDebounceMillis, automaticIntervalMillis, timing) { runCycle(manual = false) },
    )
    internal val dirty = SyncDirtyTracker(context, clocks, { dirtySignals++; triggers.signalDirty() }) { onMarksStored() }
    internal val barrier = RemapBarrier(repository, store, dirty, scope) { runCycle(manual = false) }

    private val promoter = SyncPromoter(context, { dirty.installedPackages }) { onBeforePromoteChunks() }
    private val journal = TransitionJournal(store, tokens, nowMillis)
    private val puller = SyncPuller(
        context, tokens, clocks,
        SyncPullHooks(
            resolveCreatableSource, promoter::promoteAll, triggers::signalDirty, journal::finishOwn, promoter::pendingKeys,
            SyncPullSeams({ onRemovalsWritten() }, { onEntitiesRemoved() }, { onProjectionPublished() }, { onBeforeProjectionPublish() }),
        ),
    )
    private val pusher = SyncPusher(context, tokens, puller, clocks, leaving::mayLeave)
    private val social = SyncSocialClient(context, tokens) { generation -> prepareSocialWrite(null, false, generation) }
    private val pendingAccepts = SyncPendingAccepts(context, tokens, clocks, puller)

    private val cycleLocker = object : CycleLocker {
        override suspend fun <T> locked(block: suspend () -> T): T = offCaller { cycleMutex.withLock { block() } }

        override fun isLocked(): Boolean = cycleMutex.isLocked
    }

    /** The times a cycle was scheduled for (a deferred reconciliation's retry); for tests. */
    @Volatile internal var scheduledForTest: List<Long> = emptyList()

    private val e2eeHooks = SyncE2eeHooks(
        cycleLocker, puller, clocks, transitionWait, publisher, { urls -> leaving.mayLeave(urls).allowed }, { block -> scope.launch { block() } },
    ) {
        if (!requestedSyncsPausedForTest) scope.launch { syncQueued() }
    }.also { hooks ->
        // A deferred reconciliation's retry time: one cycle then, for the sign-in that asked (another one is not woken by it); a later request replaces an earlier one.
        var scheduled: Job? = null
        hooks.scheduler = { atMillis ->
            scheduledForTest = scheduledForTest + atMillis
            val generation = tokens.currentGeneration
            val user = store.meta(META_USER_ID)
            scheduled?.cancel()
            scheduled = scope.launch {
                delay((atMillis - nowMillis()).coerceAtLeast(0L))
                // The cycle it starts is not a child of this timer: a retry that defers the obligation again schedules a new timer (cancelling this Job) from
                // inside that very cycle, which must not cancel itself.
                scope.launch { runBoundCycle(generation, user) }
            }
        }
    }

    /** 端對端加密（ADR-0015）：狀態、啟用與解鎖、裝置轉移、揭露。 */
    override val e2ee: E2eeManager = E2eeManager(
        context,
        tokens,
        keyStore,
        secureStorage,
        e2eeHooks,
        E2eeOptions(passphraseKdf, journal, transitionTimings, handoffWait),
    )
    override val e2eeState: StateFlow<E2eeState> get() = e2ee.state

    /** Reads an undecided or failed encryption state again, with backoff, within the same sign-in. */
    private val recheck = E2eeRecheck(scope, e2ee, tokens, { store.meta(META_SIGNED_IN) == "1" }, recheckWait)

    /** Passkey 的瀏覽器交接、PRF 與清單（ADR-0015 §6.6）；沒有 [passkeyAuthenticator] 的平台不顯示 Passkey 按鈕。 */
    override val passkeys: SyncPasskeyServices =
        SyncPasskeyClient(passkeyAuthenticator, SyncPasskeyDeps(context, tokens, e2ee, scope, { deviceInfo().asPasskeyDevice() }) { address, session, installation -> completeSignIn(address, session, installation, null) })
    @Volatile private var lastApplySources: String? = null

    /** Runs after a resync has applied its download and before it removes what the account lost; a seam for tests, nothing otherwise. */
    @Volatile internal var onRemovalsWritten: () -> Unit = {}

    /** Runs when the marks of an edit are stored and its snapshot is not published yet; a seam for tests, nothing otherwise. */
    /** Runs when a resync has deleted the local entities of a batch and not yet dropped their records; a seam for tests, nothing otherwise. */
    @Volatile internal var onEntitiesRemoved: () -> Unit = {}

    /** Runs after the promotion read its snapshot and before it reads marks; a seam for tests. */
    @Volatile internal var onBeforePromoteChunks: () -> Unit = {}

    /** How many times an edit asked for a cycle; a seam for tests. */
    @Volatile internal var dirtySignals: Int = 0

    /** Runs after a projection batch was worked out and before it is published; a seam for tests. */
    @Volatile internal var onBeforeProjectionPublish: suspend () -> Unit = {}

    /** Runs after a projection batch has been published and its bindings written; a seam for tests, nothing otherwise. */
    @Volatile internal var onProjectionPublished: suspend () -> Unit = {}

    @Volatile internal var onMarksStored: () -> Unit = {}


    // ---- startup ----------------------------------------------------------------------------

    /** Restores a stored session: installs the dirty tracker and schedules the first sync. */
    public suspend fun start(): Unit = offCaller {
        // With or without an account: what the secure store holds is reconciled with the database first (ADR-0015 §11.15.5). Nobody signed in: whatever
        // a sign-out or an interrupted sign-in left there is removed. Somebody signed in: the slot in use is adopted (a slot that is not this sign-in's
        // expires the session; an unavailable store changes nothing and the first request reads again).
        runCatchingCancellable { tokens.load() }
            .onFailure { Log.warn("Sync", it) { "Reading the stored session failed; the first request tries again" } }
        if (store.meta(META_USER_ID) == null) {
            publisher.publishState()
            return@offCaller
        }
        // Under the cycle lock from the first step to the last: no cycle (nor the retry timer, which only schedules) can run between the dirty observer being
        // installed and the encryption state (the key, the cipher) being restored; a cycle that was waiting finds the restored state.
        cycleMutex.withLock {
            // Edits keep being tracked after the session expired, so signing in again uploads them.
            activateSession()
            runCatchingCancellable { e2ee.rememberLevel() }
                .onFailure { Log.warn("Sync", it) { "Recording the account's encryption level failed; it is derived again later" } }
            runCatchingCancellable { e2ee.restore() }
                .onFailure { Log.warn("Sync", it) { "Restoring the encryption state failed; the first sync asks the server" } }
            // A deferred reconciliation that was waiting for its retry time when the app stopped: the wait goes on (the persisted time, scheduled again) -- only
            // after the state is restored, so an overdue time cannot start a cycle before it.
            e2ee.persistedRetryAt()?.let { retryAt -> e2eeHooks.scheduleAt(retryAt) }
        }
        publisher.publishState()
        // An encryption change this device had not finished when the app stopped goes on from the server's staging area.
        if (store.meta(META_SIGNED_IN) == "1" && e2ee.hasPendingTransition) scope.launch { resumeTransition() }
        if (store.meta(META_SIGNED_IN) == "1") scope.launch { refreshFeatures() }
        if (triggers.foreground && store.meta(META_SIGNED_IN) == "1") scope.launch { syncQueued() }
    }

    /**
     * The cycle a retry timer asked for: the binding it was asked under (generation, signed in, the user) is verified **in the same hold of the cycle lock** that
     * runs the cycle, so no sign-in can come between the check and the cycle.
     */
    private suspend fun runBoundCycle(generation: Long, user: String?): Unit = offCaller {
        cycleMutex.withLock {
            if (tokens.currentGeneration == generation && store.meta(META_SIGNED_IN) == "1" && store.meta(META_USER_ID) == user) {
                val outcome = lockedCycle(manual = true)
                // A timer's cycle that failed for now (before it could write a new retry time) must not be the last one: the same sign-in still owes the
                // reconciliation, so the next try is scheduled by the failure backoff (ADR-0015 §11.17.6). The timer is installed **in this hold of the lock**
                // (§11.18.6): the time is computed from the persisted retry time as it is now, and no other cycle can schedule between the two.
                if (outcome == CycleOutcome.Transient && e2ee.reconcileOwed()) {
                    e2eeHooks.scheduleAt(maxOf(timing.nextAutomaticAttemptAt, nowMillis() + FAILURE_BACKOFF_MIN_MILLIS, e2ee.persistedRetryAt() ?: 0L))
                }
            }
        }
    }

    private suspend fun resumeTransition() {
        runCatchingCancellable { e2ee.resumeTransition() }
            .onFailure { Log.warn("Sync", it) { "Resuming the encryption change failed; it can be resumed or aborted from the encryption settings" } }
    }

    /**
     * True once the clock is installed, the library is seeded and the start's cleanup of an earlier process's journal worked
     * (section 9.23); a step that fails leaves it false and the next cycle runs them all again, with the revision the file had.
     */
    @Volatile internal var sessionActive = false

    private suspend fun activateSession() {
        sessionActive = false
        val deviceId = store.meta(META_SYNC_DEVICE_ID) ?: return
        clocks.install(deviceId)
        // The observer first (its cleanup of an earlier process's journal included): an edit made while the library is scanned is marked
        // by it. A scan that an earlier process left half done is begun again from its first batch (it keeps no place), section 9.31.
        dirty.migrateRepositories()
        dirty.installObserver()
        dirty.ensureSeeded()
        sessionActive = true
        if (store.meta(META_SIGNED_IN) != "1") return
        triggers.startDebounce()
        triggers.startStreamIfInForeground()
        recheck.watch()
    }

    // ---- account ----------------------------------------------------------------------------

    /** Validates [input], fetches `/.well-known/shinsou` and returns the address plus instance info. */
    override suspend fun discover(input: String): Result<Pair<SyncServerAddress, WireInstance>> = offCallerCatching {
        val address = SyncNetworkPolicy.parse(input)
        val instance = api.instance(address.baseUrl)
        if (instance.apiVersions.min > 1 || instance.apiVersions.max < 1) {
            throw SyncApiException(426, "unsupported_api_version", "Server does not support API version 1")
        }
        address to instance
    }

    override suspend fun login(address: SyncServerAddress, username: String, password: String): Result<Unit> = offCallerCatching {
        tokens.withReservedSlot {
            val info = deviceInfo()
            val session = api.login(address.baseUrl, WireLoginRequest(username.trim(), password, info))
            completeSignIn(address, session, info.installationId, username)
        }
        Unit
    }

    override suspend fun register(
        address: SyncServerAddress,
        username: String,
        password: String,
        email: String?,
        inviteCode: String?,
        setupCode: String?,
    ): Result<Unit> = offCallerCatching {
        tokens.withReservedSlot {
            val info = deviceInfo()
            val session = api.register(
                address.baseUrl,
                WireRegisterRequest(
                    username = username.trim().lowercase(),
                    password = password,
                    email = email?.trim()?.takeIf { it.isNotEmpty() },
                    inviteCode = inviteCode?.trim()?.takeIf { it.isNotEmpty() },
                    setupCode = setupCode?.trim()?.takeIf { it.isNotEmpty() },
                    device = info,
                ),
            )
            completeSignIn(address, session, info.installationId, username)
        }
        Unit
    }

    private suspend fun deviceInfo(): WireDeviceInfo {
        // Read for every sign-in (no cache): the id this request sends is the one the sign-in is then bound to (`signin.installation`). A record that cannot
        // be read for the moment fails the sign-in (it can be tried again): signing in without the id would make a new device.
        val installation = try {
            installationIds.loadOrCreate()
        } catch (failure: SecureStorageUnavailableException) {
            throw SyncApiException(0, "secure_storage", failure.message.orEmpty(), cause = failure)
        }
        return WireDeviceInfo(
            name = store.meta(META_DEVICE_NAME) ?: device.defaultName,
            platform = device.platform,
            appVersion = device.appVersion,
            installationId = installation?.id,
            installationSecret = installation?.secret,
        )
    }

    /**
     * The sign-in is committed (ADR-0015 §11.14.1): under the cycle lock, the tokens go to the unused slot, then one transaction writes the
     * identity (the previous account's data is cleared first when it is another account) and the slot pointer; only then does memory switch.
     * Returns the sign-in's [SyncBinding], taken under the same lock.
     */
    private suspend fun completeSignIn(
        address: SyncServerAddress,
        session: WireSession,
        installationId: String?,
        typedName: String?,
    ): SyncBinding = offCaller {
        val binding = cycleMutex.withLock {
            // Another account: what the previous account's projection reached is finished first, outside the transaction (the tables are cleared).
            if (!store.isSameAccount(address, session)) {
                // The previous account's level outlives its tables; a failure to read it stops the sign-in rather than losing the record.
                e2ee.rememberLevel()
                runCatchingCancellable { puller.recoverApplyBeforeClear() }
                    .onFailure { Log.warn("Sync", it) { "Finishing the previous account's projection failed; its tables are cleared" } }
            }
            runCatchingCancellable {
                tokens.replaceSession(
                    session,
                    commitIdentity = { sessionKey ->
                        if (!store.isSameAccount(address, session)) store.clearAll()
                        store.writeSignInIdentity(address, session, sessionKey, typedName)
                        // The installation this sign-in belongs to (a refresh uses its record, and only that one) and no attempt of an earlier sign-in.
                        store.setMeta(META_SIGNIN_INSTALLATION, installationId ?: SIGNIN_UNBOUND)
                        store.setMeta(SyncSessionTokens.META_REFRESH_ATTEMPT, null)
                    },
                    afterCommit = { e2ee.onSignedIn() },
                )
            }.onFailure { throw SyncSignInIncompleteException(it) }
            activateSession()
            // A stream of the previous sign-in (or account) is closed; a new one opens as this sign-in.
            triggers.restartStreamIfActive()
            SyncBinding.capture(context, tokens)
        }
        publisher.publishState()
        scope.launch { refreshFeatures() }
        // Whether the account is encrypted (and locked here) is known before the first sync.
        scope.launch {
            runCatchingCancellable { e2ee.refresh() }
                .onFailure { Log.warn("Sync", it) { "Reading the encryption state failed; the first sync asks again" } }
        }
        if (autoSyncAfterSignIn) scope.launch { syncQueued() }
        binding
    }

    /** Signs this device out on the server (best effort) and forgets all sync state. */
    override suspend fun logout(): Unit = offCaller {
        // The sign-in this call is for. An answer that arrives after another account signed in must not clear that account's state.
        val signedOutOf = tokens.currentGeneration
        // Signing out locally never depends on the server: an expired session simply skips the call. The URL and the token come from one sign-in.
        // What a refresh left only in memory is written first, so the server logout (and a failure of it) works on the newest tokens.
        runCatchingCancellable { tokens.flush() }
        runCatchingCancellable { tokens.withGeneration(signedOutOf) { url, token -> api.logout(url, token) } }
            .onFailure { Log.warn("Sync", it) { "Signing out on the sync server failed; signing out locally" } }
        cycleMutex.withLock {
            if (tokens.currentGeneration != signedOutOf) return@withLock
            val url = store.meta(META_SERVER_URL)
            val userId = store.meta(META_USER_ID)
            triggers.stopBackgroundWork()
            runCatchingCancellable { e2ee.rememberLevel() }
                .onFailure { Log.warn("Sync", it) { "Recording the account's encryption level before signing out failed" } }
            // What the library reached on disk is finished first (a failed flush still clears the tables: they are the account's, being removed).
            runCatchingCancellable { puller.recoverApplyBeforeClear() }
                .onFailure { Log.warn("Sync", it) { "Finishing the projection before signing out failed; the tables are cleared" } }
            // The transaction that removes the account is the commit point; the secure store is cleaned from the database's state (also at the next start).
            tokens.commitSignOut { dirty.removeObserver { store.clearAll() } }
            // The key of an encrypted account does not stay on a device that signed out.
            runCatchingCancellable { e2ee.onSignedOut(url, userId) }
                .onFailure { Log.warn("Sync", it) { "Removing the encryption key failed" } }
        }
        publisher.publishState()
    }

    override suspend fun listDevices(): Result<List<WireDevice>> = offCallerCatching {
        tokens.withSession { url, token -> api.listDevices(url, token) }
    }

    override suspend fun renameDevice(id: String, name: String): Result<WireDevice> = offCallerCatching {
        val binding = cycleMutex.withLock { SyncBinding.capture(context, tokens) }
        val renamed = tokens.withSession(binding) { url, token -> api.renameDevice(url, token, id, name.trim()) }
        // The name of this device is written only for the sign-in the request was made under, and only if the row is this sign-in's own device.
        cycleMutex.withLock {
            if (renamed.current && binding.isCurrent(context, tokens) && renamed.id == binding.deviceId) {
                store.setMeta(META_DEVICE_NAME, renamed.name)
                publisher.publishState()
            }
        }
        renamed
    }

    override suspend fun signOutDevice(id: String, isCurrent: Boolean): Result<Unit> = offCallerCatching {
        if (isCurrent) {
            logout()
        } else {
            tokens.withSession { url, token -> api.signOutDevice(url, token, id) }
        }
    }

    // ---- sharing ----------------------------------------------------------------------------

    /** Asks the server which optional features it offers and remembers the answer. */
    override suspend fun refreshFeatures(): Result<WireFeatures> = offCallerCatching {
        val url = store.meta(META_SERVER_URL) ?: throw SyncApiException(401, "unauthorized", "Not signed in")
        val features = api.instance(url).features
        // The store is only written under the cycle lock, never beside a running sync cycle.
        // Signing out or switching servers while the request was in flight makes the answer stale.
        val stored = cycleMutex.withLock {
            val current = store.meta(META_SIGNED_IN) == "1" && store.meta(META_SERVER_URL) == url
            if (current) {
                store.setMeta(META_SHARING, if (features.sharing) "1" else "0")
                store.setMeta(META_REVIEWS, if (features.reviews) "1" else "0")
            }
            current
        }
        if (stored) publisher.publishState()
        features
    }

    /**
     * The work hash to share [manga] by, or null when it cannot be shared: it has to be in the
     * library and come from a source (local-only titles have no identity another account can use).
     */
    override fun shareableWork(manga: Manga): String? {
        if (!manga.favorite) return null
        // A title without a portable identity cannot be shared; that is an answer, not a failure.
        return (runCatching { identity.workOf(manga) }.getOrNull() as? SyncedWork.Sourced)?.recordKey
    }

    /** Shares [workHash] with another account. Uploads pending changes first so the server knows the work. */
    override suspend fun shareWork(
        workHash: String,
        recipientId: String,
        message: String,
        confirmDisclosure: Boolean,
        signInStamp: Long?,
    ): Result<WireShare> = offCallerCatching {
        val generation = signInStamp ?: tokens.currentGeneration
        prepareSocialWrite(workHash, confirmDisclosure, generation)
        uploadBeforeSocialWrite()
        val text = message.trim().take(MAX_SHARE_MESSAGE).ifEmpty { null }
        tokens.withGeneration(generation) { url, token ->
            // Asked again right before every send (the retry after a token refresh included): the upload above may have found the account's state changed.
            prepareSocialWrite(workHash, confirmDisclosure, generation)
            api.createShare(url, token, WireShareRequest(recipientId, workHash, text))
        }
    }

    /** A share or review names a title the server must already hold: what is pending goes up first, and nothing is written when that fails. */
    private suspend fun uploadBeforeSocialWrite() {
        // Ask the store, not the published state: a title just added to the library is marked
        // dirty before the state is republished. The store is only read under the cycle lock.
        val pending = cycleMutex.withLock { context.pendingLocalCount() }
        if (pending > 0 && !syncQueued()) {
            throw SyncApiException(0, "unknown_work", "Pending changes could not be uploaded before sharing or reviewing")
        }
    }

    /**
     * Accepting adds the work to the library: on the server for a plain account (a sync brings it to this device), here for an
     * encrypted one, where the server cannot write the library record. That write is remembered ([SyncPendingAccepts]) and done by
     * a sync cycle after its pull, so it survives a lost answer or a closed screen; accepting again is safe (the server repeats it).
     */
    override suspend fun acceptShare(id: String): Result<WireShare> = offCallerCatching {
        // The sign-in the whole accept belongs to: taken once, before anything is asked or written, and compared again under the lock.
        val generation = tokens.currentGeneration
        prepareSocialWrite(null, false, generation)
        val (identity, binding) = cycleMutex.withLock {
            if (tokens.currentGeneration != generation) throw SyncApiException(401, "unauthorized", "The sign-in changed before the accept")
            val current = pendingAccepts.identity() ?: throw SyncApiException(401, "unauthorized", "Not signed in")
            // Written down before it is sent: a lost answer or a closed screen leaves it for a sync cycle to send again.
            pendingAccepts.add(id, current)
            current to SyncBinding.capture(context, tokens)
        }
        // Sent only under the sign-in it was made for (URL, session key and generation): a request for another sign-in is stopped, never sent with its tokens.
        val share = tokens.withSession(binding) { url, token ->
            prepareSocialWrite(null, false, generation)
            api.answerShare(url, token, id, "accept")
        }
        cycleMutex.withLock {
            // Another account signed in meanwhile: the answer is not for its tables (and its own entry list is not touched).
            check(pendingAccepts.identity() == identity) { "The sign-in changed while the accept was answered" }
            pendingAccepts.answered(id, identity, share.work.takeIf { !share.addedToLibrary })
        }
        scope.launch { syncQueued() }
        share
    }

    /**
     * Before a share, review or vote on an encrypted account: a blinded account on an instance with
     * `social=disabled` cannot write at all; with `social=disclose` the server learns the work first,
     * and only with [confirm] (the user said yes), else [DisclosureRequiredException].
     */
    private suspend fun prepareSocialWrite(workHash: String?, confirm: Boolean, generation: Long) {
        when (e2ee.socialRequirement(generation)) {
            SocialRequirement.None -> Unit
            SocialRequirement.Disabled -> throw E2eeSocialDisabledException("This instance turned sharing and reviews off for encrypted accounts")
            SocialRequirement.Disclose -> if (workHash != null) e2ee.ensureDisclosed(workHash, confirm, generation) { storedWork(it, generation) }
        }
    }

    /** The work's descriptor from the library record, read under the cycle lock and only while the sign-in the action began under is current. */
    private suspend fun storedWork(hash: String, generation: Long): WireWork? = cycleMutex.withLock {
        if (tokens.currentGeneration != generation) throw SyncApiException(401, "unauthorized", "The sign-in changed during the disclosure")
        store.loadRecord(SyncKinds.LIBRARY, hash)?.workJson
            ?.let { json -> runCatching { SyncWireJson.decodeFromString(WireWork.serializer(), json) }.getOrNull() }
    }

    override suspend fun listShares(sent: Boolean, offset: Int, limit: Int): Result<WireSharePage> =
        offCaller { social.listShares(sent, offset, limit) }

    /** Received shares still waiting for an answer. */
    override suspend fun pendingShares(): Result<Int> =
        offCaller { social.pendingShares() }

    override suspend fun dismissShare(id: String): Result<WireShare> =
        offCaller { social.dismissShare(id) }

    /** Removes a received share from the inbox, or withdraws one that was sent. */
    override suspend fun deleteShare(id: String): Result<Unit> =
        offCaller { social.deleteShare(id) }

    /** Accounts whose username starts with [query]; a leading `@` is ignored. */
    override suspend fun searchUsers(query: String, limit: Int): Result<List<WireUserSummary>> =
        offCaller { social.searchUsers(query, limit) }

    override suspend fun listRelation(relation: SyncRelation, offset: Int, limit: Int): Result<WireUserPage> =
        offCaller { social.listRelation(relation, offset, limit) }

    override suspend fun setFollowing(userId: String, following: Boolean): Result<Unit> =
        offCaller { social.setFollowing(userId, following) }

    /** Blocking also removes follows in both directions and dismisses that account's open shares. */
    override suspend fun setBlocked(userId: String, blocked: Boolean): Result<Unit> =
        offCaller { social.setBlocked(userId, blocked) }

    /** Who may share with this account: `everyone`, `following` or `nobody`. */
    override suspend fun receiveSharesFrom(): Result<String> =
        offCaller { social.receiveSharesFrom() }

    override suspend fun setReceiveSharesFrom(value: String): Result<String> =
        offCaller { social.setReceiveSharesFrom(value) }

    // ---- reviews ----------------------------------------------------------------------------

    /**
     * The work hash to read reviews of [manga] by, or null for titles without a portable identity
     * (local-only imports, uninstalled legacy sources). Unlike [shareableWork] this does not need
     * the title to be in the library: anyone may read reviews, only writing needs the library.
     */
    override fun reviewableWork(manga: Manga): String? =
        // A title without a portable identity has no reviews; that is an answer, not a failure.
        (runCatching { identity.workOf(manga) }.getOrNull() as? SyncedWork.Sourced)?.recordKey

    /**
     * The work hash of a source title by its source and remote id, for detail pages that show a
     * source's title directly. It is the hash [reviewableWork] gives once the title is in the library.
     */
    override fun sourceWorkHash(sourceKey: SourceKey, remotePublicationId: String): String? =
        identity.sourceWorkOf(sourceKey, remotePublicationId)?.recordKey

    /**
     * Reading of a source title that other devices synced but this device holds back until it
     * stores the chapters it is about, so the title's page can show it meanwhile. Reads the local
     * store only, but blocks: never call it on the UI thread. Null when nothing is held back.
     */
    public fun pendingReading(sourceKey: SourceKey, remotePublicationId: String): SyncPendingReading? {
        val work = identity.sourceWorkOf(sourceKey, remotePublicationId) ?: return null
        return runCatching { SyncPendingReading.of(store.readingWaitingForUnit(work.recordKey, context.disabledKinds())) }
            .onFailure { Log.warn("Sync", it) { "Reading the synced progress held back for a title failed" } }
            .getOrNull()
    }

    /**
     * When each of [mangas] was last read on another device, by manga id, for titles whose synced
     * reading is held back until this device stores the chapter ([pendingReading]). Reads the local
     * store only, but blocks: never call it on the UI thread.
     */
    override fun pendingLastReadTimes(mangas: Collection<Manga>): Map<Long, Long> {
        val times = runCatching { store.lastReadWaitingForUnit(context.disabledKinds()) }
            .onFailure { Log.warn("Sync", it) { "Reading the synced reading times held back failed" } }
            .getOrNull()
            ?.takeIf { it.isNotEmpty() }
            ?: return emptyMap()
        return mangas.mapNotNull { manga ->
            // A title without a portable identity has no synced reading; that is an answer.
            val work = runCatching { identity.workOf(manga) }.getOrNull() ?: return@mapNotNull null
            times[work.recordKey]?.let { manga.id to it }
        }.toMap()
    }

    /**
     * Writes or edits the caller's review. Pending library changes are uploaded first, so the
     * server knows the work and the title is in the account's library (422 unknown_work otherwise).
     */
    override suspend fun writeReview(
        workHash: String,
        rating: Int?,
        body: String,
        spoiler: Boolean,
        confirmDisclosure: Boolean,
        signInStamp: Long?,
    ): Result<WireReview> = offCallerCatching {
        val generation = signInStamp ?: tokens.currentGeneration
        prepareSocialWrite(workHash, confirmDisclosure, generation)
        uploadBeforeSocialWrite()
        val input = WireReviewInput(rating, body.trim().take(MAX_REVIEW_BODY), spoiler)
        tokens.withGeneration(generation) { url, token ->
            prepareSocialWrite(workHash, confirmDisclosure, generation)
            api.putReview(url, token, workHash, input)
        }
    }

    /** The work page: average rating, review count and the caller's own review. 404 when the server does not know the work. */
    override suspend fun workPage(workHash: String): Result<WireWorkPage> =
        offCaller { social.workPage(workHash) }

    /** [sort] is `newest` or `helpful`. */
    override suspend fun listReviews(
        workHash: String,
        sort: String,
        offset: Int,
        limit: Int,
    ): Result<WireReviewPage> =
        offCaller { social.listReviews(workHash, sort, offset, limit) }

    override suspend fun deleteReview(workHash: String): Result<Unit> =
        offCaller { social.deleteReview(workHash) }

    /** Idempotent: sets or clears the caller's "helpful" vote and returns the current count. */
    override suspend fun setHelpful(reviewId: String, helpful: Boolean): Result<WireVote> =
        offCaller { social.setHelpful(reviewId, helpful) }

    override suspend fun listReplies(reviewId: String, offset: Int, limit: Int): Result<WireReplyPage> =
        offCaller { social.listReplies(reviewId, offset, limit) }

    override suspend fun writeReply(reviewId: String, body: String): Result<WireReply> =
        offCaller { social.writeReply(reviewId, body) }

    override suspend fun deleteReply(replyId: String): Result<Unit> =
        offCaller { social.deleteReply(replyId) }

    /** [reason] is `spam`, `harassment`, `spoiler`, `illegal` or `other`. */
    override suspend fun reportReview(reviewId: String, reason: String, note: String): Result<WireReport> =
        offCaller { social.reportReview(reviewId, reason, note) }

    override suspend fun reportReply(replyId: String, reason: String, note: String): Result<WireReport> =
        offCaller { social.reportReply(replyId, reason, note) }

    // ---- lifecycle --------------------------------------------------------------------------

    /** The newest lifecycle sequence taken (a foreground or background edge, numbered by the caller); an older edge arriving late is ignored. */
    private val lifecycleLock = dev.shinsou.kmp.concurrent.SynchronousLock()
    private var lifecycleSequence = Long.MIN_VALUE

    /**
     * Takes the edge when [sequence] is not older than the newest one seen (the two calls of one background edge share its number) and records [foreground] **in the
     * same critical section** (ADR-0015 §11.17.4): an older edge can never write its state after a newer one. Null (no numbering) always passes.
     */
    private fun applyLifecycle(sequence: Long?, foreground: Boolean): Boolean = lifecycleLock.withLock {
        val newer = sequence == null || sequence >= lifecycleSequence
        if (newer) {
            if (sequence != null) lifecycleSequence = sequence
            triggers.setForeground(foreground)
        }
        newer
    }

    /** True when an edge newer than [sequence] has been taken since: the work this edge started after a hop or a suspension is not done any more. */
    private fun lifecycleSuperseded(sequence: Long?): Boolean = sequence != null && lifecycleLock.withLock { sequence < lifecycleSequence }

    /** The app came to the foreground: open the stream and catch up. */
    public suspend fun onForeground(sequence: Long? = null) {
        if (!applyLifecycle(sequence, foreground = true)) return
        offCaller { startForegroundWork(sequence) }
    }

    private suspend fun startForegroundWork(sequence: Long?) {
        if (store.meta(META_SIGNED_IN) != "1" || lifecycleSuperseded(sequence)) return
        // Not if the app left the screen again before this ran.
        triggers.startStreamIfInForeground()
        // The cycle queues behind others: when it gets the lock the edge may have been replaced, and then it does not run.
        scope.launch { syncQueued { !lifecycleSuperseded(sequence) } }
    }

    /** The session tokens; for tests. */
    internal val sessionTokensForTest: SyncSessionTokens get() = tokens

    /** Test hook: the syncs an encryption change asks for are not started (the app "was stopped" before they could run). */
    @Volatile internal var requestedSyncsPausedForTest: Boolean = false

    /** The pull side, for tests that stop a prune in the middle ([SyncPuller.pruneFault]). */
    internal val pullerForTest: SyncPuller get() = puller

    /** Whether the live stream is open (or reconnecting); for tests. */
    internal val streamOpen: Boolean get() = triggers.streamOpen

    /** Whether the app is on the screen as the lifecycle calls said; for tests. */
    internal val inForeground: Boolean get() = triggers.foreground

    /**
     * The first thing that happens when the app leaves the screen, before the library is written: the tokens held only in memory go to the secure store and
     * the stream is closed, each bounded in time and cancellation-proof, so a stalled or cancelled snapshot write can never stand in their way.
     */
    public suspend fun prepareBackground(sequence: Long? = null) {
        if (!applyLifecycle(sequence, foreground = false)) return
        withContext(NonCancellable) {
            // The flush is bounded; closing the stream is outside that bound and always happens.
            try {
                withTimeoutOrNull(BACKGROUND_CLEANUP_TIMEOUT_MILLIS) { runCatchingCancellable { tokens.flush() } }
            } finally {
                triggers.closeStreamIfInBackground()
            }
        }
    }

    /** The app is going away from the screen: flush pending pushes and close the stream. */
    public suspend fun onBackground(sequence: Long? = null) {
        if (!applyLifecycle(sequence, foreground = false)) return
        offCaller { flushBeforeBackground(sequence) }
    }

    private suspend fun flushBeforeBackground(sequence: Long?) {
        // What a refresh left only in memory goes to the secure store before the process can be stopped.
        runCatchingCancellable { tokens.flush() }
        // Not for an edge that a newer one has replaced (the app is back): its flush cycle is not wanted.
        if (store.meta(META_SIGNED_IN) == "1" && !lifecycleSuperseded(sequence)) {
            withTimeoutOrNull(BACKGROUND_FLUSH_TIMEOUT_MILLIS) { runCycleOutcome(manual = false) { !lifecycleSuperseded(sequence) } }
        }
        // The app may have come back while the flush ran: the stream it kept stays open.
        triggers.closeStreamIfInBackground()
    }

    /**
     * Entry point for WorkManager / BGTask: one bounded sync. Only [SyncBackgroundResult.RetryLater]
     * is worth an early retry; a failure that needs the user (or a fix) waits for the next period.
     */
    public suspend fun runBackgroundSync(): SyncBackgroundResult = offCaller {
        if (store.meta(META_SIGNED_IN) != "1") return@offCaller SyncBackgroundResult.Completed
        val outcome = withTimeoutOrNull(BACKGROUND_SYNC_TIMEOUT_MILLIS) { runCycleOutcome(manual = true) }
        when (outcome) {
            CycleOutcome.Success -> SyncBackgroundResult.Completed
            CycleOutcome.Transient, CycleOutcome.Deferred, null -> SyncBackgroundResult.RetryLater // null: ran out of time
            CycleOutcome.Permanent -> SyncBackgroundResult.Failed
        }
    }

    /**
     * A forced cycle that waits for the one in progress, for follow-ups that must run after it (the
     * foreground catch-up, an accepted share, uploading before a share or review). A sync the user
     * asks for goes through [syncFromUser], which does not queue behind a background cycle.
     */
    internal suspend fun syncQueued(wanted: (() -> Boolean)? = null): Boolean = offCaller { runCycleOutcome(manual = true, wanted = wanted) == CycleOutcome.Success }

    /**
     * The "Sync now" button. A background cycle may hold the lock for minutes; rather than wait
     * behind it, the press gives up after a short wait and reports [ManualSyncResult.InProgress].
     */
    override suspend fun syncFromUser(): ManualSyncResult = offCaller {
        val owner = Any()
        when {
            store.meta(META_SIGNED_IN) != "1" -> ManualSyncResult.Failed
            !lockForUser(owner) -> ManualSyncResult.InProgress
            else -> try {
                // A deferred cycle did nothing and is not a failure either: the press reports what a cycle still running would, not "synced".
                when (lockedCycle(manual = true)) {
                    CycleOutcome.Success -> ManualSyncResult.Synced
                    CycleOutcome.Deferred -> ManualSyncResult.InProgress
                    else -> ManualSyncResult.Failed
                }
            } finally {
                cycleMutex.unlock(owner)
            }
        }
    }

    /**
     * Waits a short while for the cycle lock. The timeout (or the caller going away) can land after
     * lock() has already taken it, so the owner token, not how the wait ended, says whether it is held.
     */
    private suspend fun lockForUser(owner: Any): Boolean {
        var held = false
        try {
            withTimeoutOrNull(MANUAL_LOCK_WAIT_MILLIS) { cycleMutex.lock(owner) }
            held = cycleMutex.holdsLock(owner)
        } finally {
            // Cancelled after the lock was taken: give it back rather than keep it forever.
            if (!held && cycleMutex.holdsLock(owner)) cycleMutex.unlock(owner)
        }
        return held
    }

    /**
     * What this device knows about packages changed (a repository list arrived, a package was
     * installed): ask for an automatic cycle so titles waiting for a description get one.
     */
    override fun sourcesChanged() {
        // A repository may have been pinned: the descriptors that wait for their repository are asked about again now, not after their backoff (section 9.28).
        runCatching { store.makeOwedDue() }
        triggers.signalDirty()
    }

    /**
     * A "sync items" switch changed. What a kind accumulated while it was off is still waiting
     * (local edits stay marked, server records stay unapplied), so turning it on only needs a
     * cycle; turning it off takes effect from the next one. The lists derived from the account
     * are republished at once.
     */
    public fun kindsChanged() {
        publisher.publishState()
        triggers.signalDirty()
    }

    /**
     * The packages installed on this device (its install keys and where they came from) changed.
     * Newly installed packages are recorded on the account; a package that was uninstalled is
     * deliberately not removed from it, as with repositories: the account's list is "what this
     * account has used", and removing here must not take it away from the other devices.
     */
    public fun packagesChanged(installed: List<AccountPackage>) {
        // The latest list is kept first: every cycle compares it with the stored records again ([SyncDirtyTracker.ensureSeeded]).
        dirty.installedPackages = installed
        try {
            if (store.meta(META_USER_ID) == null || !clocks.isInstalled()) return
            dirty.markPackages()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (logged: Throwable) {
            // A write that failed must not end the caller's loop (the app's installed-sources collector): the next cycle marks what is
            // missing, and one is asked for now (section 9.25).
            Log.warn("Sync", logged) { "The installed packages could not be recorded; the next cycle tries again" }
            runCatching { store.setMeta(META_ERROR, "recording the installed packages failed: ${logged.message}") }
        }
        triggers.signalDirty()
    }

    /**
     * [forgetRepository] for every one of [urls], for every repository record the account holds (listed to the user or not,
     * unfiltered) whose identity ([repositoryIdentityOf]) is [identity], and for the ones it will hold later: the wish is kept
     * per identity until the repository is added again here, and every record of that identity that comes down is removed too.
     * All in one transaction.
     */
    public suspend fun forgetRepositories(urls: Collection<String>, identity: String): Unit = offCaller {
        if (store.meta(META_SIGNED_IN) != "1") return@offCaller
        dirty.markRepositoriesForgotten(urls, identity)
        triggers.signalDirty()
    }

    /**
     * Removes [url] from the account: other devices stop receiving it as a suggestion, while
     * devices that already added it keep it. Marked with a fresh clock so it also beats the live
     * record other devices hold; adding the repository again later revives it.
     */
    public suspend fun forgetRepository(url: String): Unit = offCaller {
        if (store.meta(META_SIGNED_IN) != "1" || url.isBlank()) return@offCaller
        dirty.markRepositoryForgotten(url)
        triggers.signalDirty()
    }

    /**
     * How the local texts the account's other devices hold were made, for the books this device has not imported yet ([SyncLocalSource]):
     * importing the file under any name then makes the very publication they hold, and what sync parked for it is applied. Reads the
     * sync tables, so not for the UI thread; empty when signed out.
     */
    public fun waitingLocalSources(): List<SyncedLocalSource> {
        if (store.meta(META_SIGNED_IN) != "1") return emptyList()
        return runCatching {
            store.localLibraryWaitingForContent().mapNotNull { record ->
                SyncLocalSource.parse(record.key, record.state.fields[SyncLocalSource.FIELD]?.value)
            }
        }.getOrElse {
            Log.warn("Sync", it) { "Reading the books other devices hold failed" }
            emptyList()
        }
    }

    /** Re-evaluates server records that were waiting for a title, chapter or source (no network). */
    public suspend fun retryPendingRemote(): Unit = offCaller {
        if (store.meta(META_SIGNED_IN) != "1") return@offCaller
        cycleMutex.withLock {
            try {
                legacyKeys.refresh(repository.currentSnapshot.mangas.mapTo(HashSet()) { it.source }, resolveLegacySource)
                puller.applyUnapplied(force = true)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (logged: Throwable) {
                // The next full cycle reports the failure.
                Log.warn("Sync", logged) { "Applying pending remote records failed; the next sync cycle retries" }
            }
        }
        publisher.publishState()
    }

    /**
     * Runs [block] on the service's own dispatcher, keeping the caller's job (and so its
     * cancellation). Cycles look publications up in the content store, which must never run on
     * the UI thread ([dev.shinsou.kmp.content.sql.ContentSqlThreadGuard] throws there in debug
     * builds); these entry points are called from UI coroutines.
     */
    private suspend fun <T> offCaller(block: suspend () -> T): T =
        withContext(scope.coroutineContext.minusKey(Job)) { block() }

    /** [offCaller] for the entry points that report failures as a [Result]. */
    private suspend inline fun <R> offCallerCatching(crossinline block: suspend () -> R): Result<R> =
        offCaller { runCatchingCancellable { block() } }

    public fun close() {
        recheck.stop()
        barrier.cancel()
        triggers.stopBackgroundWork()
    }

    /** The server announced that the account reached [seq]. */
    internal fun onRemoteSeq(seq: Long) {
        triggers.onRemoteSeq(seq)
    }

    // ---- sync cycle -------------------------------------------------------------------------

    private suspend fun runCycle(manual: Boolean): Boolean = runCycleOutcome(manual) == CycleOutcome.Success

    /** One background cycle, as the scheduler runs it (no forced re-evaluation); for tests. */
    internal suspend fun runAutomaticCycleForTest(): Boolean = runCycle(manual = false)

    /** [wanted]: asked again once the cycle lock is held; a queued cycle whose reason is gone (a superseded lifecycle edge) does not run (§11.18.7). */
    private suspend fun runCycleOutcome(manual: Boolean, wanted: (() -> Boolean)? = null): CycleOutcome {
        if (store.meta(META_SIGNED_IN) != "1") return CycleOutcome.Permanent
        return cycleMutex.withLock { if (wanted != null && !wanted()) CycleOutcome.Permanent else lockedCycle(manual) }
    }

    /** One cycle; the caller holds [cycleMutex]. */
    private suspend fun lockedCycle(manual: Boolean): CycleOutcome {
        if (store.meta(META_SIGNED_IN) != "1") return CycleOutcome.Permanent
        publisher.update { it.copy(syncing = true) }
        timing.lastCycleStartedAt = nowMillis()
        return try {
            if (!sessionActive || !clocks.isInstalledUnlocked()) activateSession() // a foreground sync can beat start()
            if (barrier.stillWaiting()) {
                barrier.defer()
                CycleOutcome.Deferred
            } else {
                // The cycle encrypts under the account state it read at its start; a 409 from another device's change restarts it once.
                e2ee.withStateMismatchRestart(manual, ::cycleBody)
                barrier.proceeded()
                timing.consecutiveFailures = 0
                timing.nextAutomaticAttemptAt = 0
                store.setMeta(META_LAST_SYNC, nowMillis().toString())
                store.setMeta(META_ERROR, null)
                CycleOutcome.Success
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: RemapPendingException) {
            // A replacement came in while the cycle ran: what it had written stays as it is, and the cycle is tried again.
            barrier.defer()
            CycleOutcome.Deferred
        } catch (paused: E2eeSyncPausedException) {
            // Locked or set-up pending: nothing is sent or read, and nothing to retry soon.
            store.setMeta(META_ERROR, paused.state.pausedMessage())
            CycleOutcome.Permanent
        } catch (error: SyncApiException) {
            e2ee.noteFailure(error)
            if (e2ee.needsRecheck) recheck.schedule()
            recordFailure(error.userMessage(), error.retryAfterSeconds)
            if (error.isTransient) CycleOutcome.Transient else CycleOutcome.Permanent
        } catch (logged: Throwable) {
            // Not an API failure: something unexpected, worth its stack trace.
            Log.warn("Sync", logged) { "A sync cycle failed unexpectedly" }
            recordFailure(logged.message ?: logged::class.simpleName.orEmpty(), null)
            CycleOutcome.Permanent
        } finally {
            publisher.publishState(syncing = false)
        }
    }

    private fun recordFailure(message: String, retryAfterSeconds: Int?) {
        timing.consecutiveFailures++
        val backoff = (retryAfterSeconds?.times(1000L)
            ?: (FAILURE_BACKOFF_MIN_MILLIS shl (timing.consecutiveFailures - 1).coerceAtMost(8)))
            .coerceAtMost(FAILURE_BACKOFF_MAX_MILLIS)
        timing.nextAutomaticAttemptAt = nowMillis() + backoff
        store.setMeta(META_ERROR, message)
    }

    /** Every pushable record: the other kinds first, then the repositories in a request of their own. */
    private suspend fun pushEverything(): Int = pusher.pushAll() + pusher.pushRepositories(leaving::readGate)

    private suspend fun requireSeeded() {
        if (!dirty.ensureSeeded()) throw RemapPendingException()
    }

    @Suppress("CyclomaticComplexMethod", "ComplexCondition") // The order of a cycle; each step is one line and a rule of ADR-0015 or docs/architecture/0017.
    private suspend fun cycleBody(force: Boolean) {
        // Before anything reads or writes the sync tables: a projection that was interrupted is brought up to what its library reached on
        // disk, then a prune that was interrupted between its two phases is finished or rolled back (ADR-0015 §11.14.10).
        puller.recoverPrune()
        legacyKeys.refresh(repository.currentSnapshot.mangas.mapTo(HashSet()) { it.source }, resolveLegacySource)
        // A scan that a request for another one stopped ends the cycle here: nothing is promoted from a library that is being scanned again.
        requireSeeded()
        // Read every cycle: installing a package later is what makes its titles describable.
        identity.sources = try {
            sourceInfo()
        } catch (error: CancellationException) {
            throw error
        } catch (logged: Exception) {
            Log.warn("Sync", logged) { "Reading installed source information failed; describing works without it" }
            emptyMap()
        }
        val described = pusher.sourcesFingerprint(identity.sources)
        // An unfinished removal of a resync is cleaned up before an edit is promoted (a new category may have taken a freed id).
        puller.settlePruneJournal()
        promoter.promoteAll()
        // E2EE gate: a locked or set-up-pending account stops here, before anything leaves the device.
        // A catch-up the server refused (an old server's 410): the cycle goes on with what it can do, but it does not end as a success (ADR-0015 §11.18.4).
        // The flag of an earlier round is dropped first; what the reconciliation inside beforeSync meets belongs to this round (§11.19.5).
        e2ee.takeRefusedCatchUp()
        // A device that synced before it had a repository mirror (an older version, or a mirror flag cleared) owes the download of the whole
        // account a reconciliation is: it builds the mirror and prunes what the account lost meanwhile (docs/architecture/0017 I8).
        if (!store.repositoryMirrorComplete() && context.cursor > 0L) e2ee.requestMirrorReconcile()
        e2ee.beforeSync(force)
        var refused = e2ee.takeRefusedCatchUp()
        // A repository mirror that no download of the whole account built yet (the first sync of an account, or a reconciliation that was deferred
        // or kept everything, docs/architecture/0017 I8) is built by a download from the start; it judges only the mirror, never the other kinds
        // (those are the reconciliation's, ADR-0015 §11.14.3).
        refused = (if (store.repositoryMirrorComplete()) pullJudgingGone() else pullForMirrorJudgingGone()) || refused
        // After the pull: the clock may only come down to what the server is known to hold, and a
        // push whose answer was lost is only known about once it has been pulled.
        // The download of the whole account that establishes the floor is a reconciliation: it prunes as a resync does (docs/architecture/0017).
        clocks.rebaseClockIfAhead { e2ee.reconcileForClockCorrection() }
        // After the pull: accepted shares waiting for their library record are written knowing what the account already holds.
        pendingAccepts.complete()
        val pushed = pushJudgingGone()
        // Checked after the pull: a title that arrived without its source reopens the question.
        if (described != null && !context.e2ee.blinded &&
            (store.meta(META_DESCRIPTORS) != described || store.owedEntries().values.any { it.nextAt <= nowMillis() })
        ) {
            pusher.refreshDescriptors(described)
        }
        // A 410 after the push is judged like the first one (the push itself went through); it never fails the cycle that already pushed.
        if (pushed > 0) refused = pullJudgingGone() || refused
        // A package installed since the last attempt can make titles waiting for their source
        // applicable even though nothing in the library changed.
        val sourcesMoved = described != lastApplySources
        puller.applyUnapplied(force || sourcesMoved)
        lastApplySources = described
        if (refused || e2ee.takeRefusedCatchUp()) throw SyncApiException(0, "pull_refused", "The server refused the catch-up of the full pull; trying again later")
    }

    /**
     * The push of every pushable record: the other kinds first, then the repositories in a request of their own (docs/architecture/0017); a 410
     * is judged first and the push goes again (the answer's own content decides what the account is now).
     */
    private suspend fun pushJudgingGone(): Int = try {
        pushEverything()
    } catch (error: SyncApiException) {
        if (!error.isResyncRequired) throw error
        resyncUnlessNewEpoch(error)
        pushEverything()
    }

    /** [pullJudgingGone] for a download of the whole account that builds the repository mirror ([SyncPuller.pullForRepositoryMirror]). */
    private suspend fun pullForMirrorJudgingGone(): Boolean = try {
        puller.pullForRepositoryMirror() == PullOutcome.Refused
    } catch (error: SyncApiException) {
        if (error.isResyncRequired) resyncUnlessNewEpoch(error) else throw error
        false
    }

    /** One ordinary pull; a 410 is judged ([resyncUnlessNewEpoch]), any other failure is the cycle's. True when the server refused the catch-up of a full pull. */
    private suspend fun pullJudgingGone(): Boolean = try {
        puller.pullAll() == PullOutcome.Refused
    } catch (error: SyncApiException) {
        if (error.isResyncRequired) resyncUnlessNewEpoch(error) else throw error
        false
    }

    /**
     * 410: the answer's own content is evidence ([GoneEvidence]); the reconciliation it asks for (a new epoch restarts at zero without
     * pruning, any other cause prunes what the server lost) is a durable obligation that [E2eeManager.handleGone] merges and runs.
     */
    private suspend fun resyncUnlessNewEpoch(gone: SyncApiException) {
        e2ee.handleGone(GoneEvidence(gone.epoch, gone.lastResetEpoch))
    }

    /** Public for the app module (R5-1): [create]; the rest stays internal to :feature-sync. */
    public companion object {
        internal const val META_SERVER_URL = "server_url"
        internal const val META_INSECURE_LAN = "insecure_lan"
        internal const val META_USER_ID = "user_id"
        internal const val META_USERNAME = "username"

        /** The name the user typed for this sign-in (normalised); absent for a passkey sign-in. Never taken from the server's answer. */
        internal const val META_LOGIN_NAME = "login_name"
        internal const val META_DEVICE_ID = "device_id"
        internal const val META_SYNC_DEVICE_ID = "sync_device_id"
        internal const val META_DEVICE_NAME = "device_name"
        internal const val META_SIGNED_IN = "signed_in"
        internal const val META_CURSOR = "cursor"

        /** The bounded cleanup when the app leaves the screen (credentials and stream). */
        internal const val BACKGROUND_CLEANUP_TIMEOUT_MILLIS = 5_000L

        /** The installation id this sign-in was made with. */
        internal const val META_SIGNIN_INSTALLATION = "signin.installation"

        /** The value of `signin.installation` for a sign-in known to be made without an installation (no secret is sent, none is expected). */
        internal const val SIGNIN_UNBOUND = "-"

        /** The position of a full pull that is under way (the cursor is only adopted when it is done). */
        internal const val META_FULL_PULL = "pull.full"
        internal const val META_LAST_SYNC = "last_sync_at"
        internal const val META_ERROR = "last_error"
        internal const val META_HLC = "hlc"
        /** The expiry an older build kept beside its tokens; only read once, when those tokens move into a slot. */
        internal const val META_ACCESS_EXPIRES = "access_expires_at"
        internal const val META_SESSION_SLOT = "session.slot"
        internal const val META_INITIAL_DONE = "initial_done"
        internal const val META_SEEDED_KINDS = "seeded_kinds"
        internal const val SEEDED_KINDS_VERSION = "4"
        internal const val META_LOGIN_GENERATION = "login_generation"

        /** `revision:session` of the newest whole replacement of the library the sync recorded; a promotion made from an older snapshot does not use up marks. */
        internal const val META_REMAP_REV = "remap_rev"

        /** The journal of what whole replacements (and the edits of the categories behind them) will do to the sync tables once their snapshot is on disk; see [RemapJournal]. */
        internal const val META_PENDING_REMAP = "pending_remap"

        /** Set once a download from the start built the account's copy of the repository records (docs/architecture/0017 I8). */
        internal const val META_REPO_MIRROR_COMPLETE = "repo_mirror_complete"

        /** The format of the repository intents on this device; see [RepositoryIntentMigration]. */
        internal const val META_REPO_INTENT_VERSION = "repo_intent_version"
        internal const val REPO_INTENT_VERSION = "1"
        internal const val META_DESCRIPTORS = "descriptors"

        /** The fingerprint of a full description of the works that gave up some owed entries and is not done (section 9.29). */
        internal const val META_DESCRIPTORS_SCAN = "descriptors_scan"
        internal const val DESCRIPTORS_VERSION = "3"
        internal const val DESCRIPTOR_CHUNK = 200
        internal const val META_SHARING = "sharing_enabled"
        internal const val META_REVIEWS = "reviews_enabled"

        internal const val KEY_ACCESS_TOKEN = "sync.v3.access_token"
        internal const val KEY_REFRESH_TOKEN = "sync.v3.refresh_token"

        internal val APPLY_ORDER = listOf(
            SyncKinds.CATEGORY,
            SyncKinds.LIBRARY,
            SyncKinds.UNIT,
            SyncKinds.HISTORY,
            SyncKinds.PROGRESS,
            SyncKinds.REPOSITORY,
            SyncKinds.SETTING,
            SyncKinds.PACKAGE,
        )

        /** What the server accepts as a package key (records.md); an install key fits. */
        internal val PACKAGE_KEY = Regex("^[A-Za-z0-9._~-]{1,128}$")
        internal val PACKAGE_FIELDS = listOf("repositoryUrl", "name", "version", "versionCode", "signingKeyFingerprint")

        internal const val PUSH_DEBOUNCE_MILLIS = 2_000L
        internal const val MIN_AUTOMATIC_INTERVAL_MILLIS = 5_000L
        internal const val MAX_PUSH_RECORDS = 500

        /** How many downloads of the whole account in a row may be started over because a purge moved the floor between two pages. */
        internal const val MAX_DOWNLOAD_ATTEMPTS = 3
        internal const val MAX_PUSH_CHARS = 800_000

        /** What a request of repository records may hold, in UTF-8 bytes: under the 1 MiB the server accepts, with room for the rest of the body. */
        internal const val MAX_PUSH_BYTES = 800_000
        internal const val PROMOTE_CHUNK = 500
        internal const val APPLY_CHUNK = 500
        internal const val APPLY_ATTEMPTS = 5
        internal const val MARK_CHUNK = 5_000
        internal const val TOKEN_REFRESH_MARGIN_MILLIS = 60_000L
        internal const val SOCIAL_PAGE_SIZE = 20
        internal const val MAX_SHARE_MESSAGE = 500
        internal const val REVIEW_PAGE_SIZE = 20
        internal const val MAX_REVIEW_BODY = 5000
        internal const val MAX_REPLY_BODY = 2000
        internal const val MAX_REPORT_NOTE = 500
        internal const val BACKGROUND_FLUSH_TIMEOUT_MILLIS = 15_000L
        internal const val BACKGROUND_SYNC_TIMEOUT_MILLIS = 8 * 60_000L
        internal const val MANUAL_LOCK_WAIT_MILLIS = 2_000L
        internal const val STREAM_BACKOFF_MIN_MILLIS = 1_000L
        internal const val STREAM_BACKOFF_MAX_MILLIS = 60_000L
        internal const val STREAM_STABLE_MILLIS = 10_000L
        internal const val FAILURE_BACKOFF_MIN_MILLIS = 5_000L
        internal const val FAILURE_BACKOFF_MAX_MILLIS = 15 * 60_000L

        /** Builds the service on the shared content database; null-safe pieces come from the composition. */
        public fun create(
            repository: ShinsouRepository,
            driver: SqlDriver,
            secrets: SyncSecretStore,
            http: io.ktor.client.HttpClient,
            scope: CoroutineScope,
            device: SyncDeviceInfo,
            publications: (PublicationKey) -> Publication?,
            resolveLegacySource: suspend (Long) -> SourceKey?,
            resolveCreatableSource: suspend (String, String) -> SourceKey?,
            repositoriesSyncable: suspend (Set<String>) -> Set<String>,
            pushDebounceMillis: Long = PUSH_DEBOUNCE_MILLIS,
            sourceInfo: suspend () -> Map<Pair<String, String>, SyncSourceInfo> = { emptyMap() },
            secureStorage: SecureStorageCapability = SecureStorageCapability.Supported,
            passkeyAuthenticator: PasskeyAuthenticator? = null,
            installationIds: SyncInstallationIdStore = SyncInstallationIdStore.None,
            /** The transport of the refresh request alone (no automatic retry, no redirects); null uses [http]. */
            refreshHttp: io.ktor.client.HttpClient? = null,
            /** A clock that counts the time the device sleeps (see the constructor); null uses the default. */
            monotonicMillis: (() -> Long)? = null,
            resolveRepositoryHost: suspend (host: String) -> List<String> = { emptyList() },
            repositoryIdentityOf: (String) -> String? = ::defaultRepositoryIdentity,
        ): SyncV3Service {
            val legacy = LegacySourceKeyCache()
            return SyncV3Service(
                repository = repository,
                store = SyncV3Store(driver),
                identity = SyncIdentityResolver(publications, legacy::lookup),
                legacyKeys = legacy,
                api = SyncApi(http, refreshHttp ?: http),
                secrets = secrets,
                scope = scope,
                device = device,
                resolveLegacySource = resolveLegacySource,
                resolveCreatableSource = resolveCreatableSource,
                pushDebounceMillis = pushDebounceMillis,
                sourceInfo = sourceInfo,
                secureStorage = secureStorage,
                passkeyAuthenticator = passkeyAuthenticator,
                installationIds = installationIds,
                monotonicMillis = monotonicMillis,
                repositoriesSyncable = repositoriesSyncable,
                resolveRepositoryHost = resolveRepositoryHost,
                repositoryIdentityOf = repositoryIdentityOf,
            )
        }
    }
}

private fun E2eeState.pausedMessage(): String = when (this) {
    is E2eeState.Locked -> "Encrypted sync is paused: unlock encryption on this device"
    E2eeState.SetupRequired -> "Encrypted sync is paused: this server requires encryption to be set up"
    E2eeState.Unknown -> "Sync is paused: this device cannot confirm the account's encryption state yet"
    is E2eeState.Unsupported -> "Encrypted sync is paused: this device cannot store the key safely ($reason)"
    is E2eeState.DowngradeSuspected -> "Sync is paused: the server says encryption was turned off or weakened; check the encryption settings"
    else -> "Encrypted sync is paused"
}
