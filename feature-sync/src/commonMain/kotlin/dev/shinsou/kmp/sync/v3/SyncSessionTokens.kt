package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.concurrent.runCatchingCancellable
import dev.shinsou.kmp.logging.Log
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.KEY_ACCESS_TOKEN
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.KEY_REFRESH_TOKEN
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.META_ACCESS_EXPIRES
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.META_LOGIN_GENERATION
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.META_SERVER_URL
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.META_SIGNIN_INSTALLATION
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.SIGNIN_UNBOUND
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.META_SESSION_SLOT
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.META_SIGNED_IN
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.META_USER_ID
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.TOKEN_REFRESH_MARGIN_MILLIS
import kotlin.concurrent.Volatile
import dev.shinsou.kmp.crypto.Sha256
import dev.shinsou.kmp.crypto.e2ee.Base64Url
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.random.Random

/** What the owner of the tokens tells the service: the session expired, whether the tokens in memory are newer than the disk, this installation's secret. */
internal class SessionCallbacks(
    /** [Boolean]: the outcome of the last refresh could not be confirmed (nothing is known to be revoked; signing in again is the same device). */
    val onExpired: (Boolean) -> Unit,
    val onUnsavedChanged: (Boolean) -> Unit = {},
    val installationSecret: suspend () -> String? = { null },
    /** A rate limit of the refresh is over: the service looks whether work is waiting. */
    val onBackoffOver: () -> Unit = {},
)

/** What is kept for the secrets besides the session tokens (the AMKs): removed when nobody is signed in, narrowed to the account when someone is. */
internal interface SessionKeyCleanup {
    suspend fun purgeAll()

    suspend fun retainOnly(serverUrl: String, userId: String)
}

/**
 * The one owner of the session's tokens (ADR-0015 §11.14.1, §11.15). The tokens live in one of two slots of [secrets]
 * ([SessionSlots]); which one is in use is meta `session.slot`, written in the same SQLite transaction as the sign-in's identity.
 * That transaction is the **commit point** of a sign-in: before it nothing of the new sign-in is in effect (the previous slot is never
 * overwritten), after it there is only memory and best-effort cleanup, never a rollback. Signing out is the same in the other direction
 * ([commitSignOut]): the transaction that removes the identity is the commit, what is left in the secure store is cleaned from the
 * database's state ([reconcileAtStart]).
 *
 * A read of the secure store has three outcomes (missing, corrupt, unavailable): only the first two may expire the session or rebuild
 * a value, an unavailable store is reported to the caller as a transient `secure_storage` error and nothing changes.
 * [onExpired] runs after the server rejected the refresh token.
 */
@Suppress("LargeClass") // Every authenticated request goes through here: the session of ADR-0015 and the rebuilt request of docs/architecture/0017.
internal class SyncSessionTokens(
    context: SyncV3Context,
    private val secrets: SyncSecretStore,
    private val scope: CoroutineScope,
    private val keys: SessionKeyCleanup,
    private val callbacks: SessionCallbacks,
) {
    private val store = context.store
    private val api = context.api
    private val nowMillis = context.nowMillis
    private val clockContext = context

    private fun monotonicMillis(): Long = clockContext.monotonicMillis()
    private val authMutex = Mutex()
    private val legacy = LegacySessionMigration(secrets, store, nowMillis)

    /** The background removal of an invalidated sign-in's credentials (§11.17.5); [authMutex] guards what it records. */
    private val cleanup = InvalidatedCredentialsCleanup(secrets, scope, authMutex)

    /** One refresh request at a time; held across the network call, which [authMutex] never is. */
    private val refreshMutex = Mutex()

    /** The session of the slot in use, once loaded; null while there is none (signed out, or expired). */
    private var held: StoredSession? = null
    private var loaded = false

    /** [held] is newer than the slot in use (a write after a refresh failed): written again at the next chance, never lost, never sent twice. */
    private var unsaved = false
        set(value) {
            if (field != value) callbacks.onUnsavedChanged(value)
            field = value
        }

    /** The first send of the refresh token being rotated (token, monotonic time): one deadline for the whole rotation, across calls. */
    private var rotationStart: Pair<String, Long>? = null

    /** On the monotonic clock: until when the access token of the last refresh needs no new one (the device's wall clock is not asked). */
    private var freshUntilMono: Long? = null

    /** A cleanup of what a signed-out device left behind failed (the store was unavailable): a sign-in waits for it. */
    private var cleanupOwed = false

    /**
     * Which sign-in the tokens belong to: it changes when a sign-in commits and when the tokens are forgotten, not when they
     * refresh. A request that was rejected under one sign-in never borrows the token of the next one ([forceRefresh]).
     */
    @Volatile private var generation = 0L

    /** The generation of the sign-in whose tokens are held now (read under the cycle lock to bind a request to it). */
    val currentGeneration: Long get() = generation

    /** The cached access token, possibly expired; empty when there is none. */
    val cachedAccessToken: String get() = held?.accessToken.orEmpty()

    // ---- sign-in ----------------------------------------------------------------------------

    /**
     * A new sign-in takes over. What a signed-out or interrupted run left behind is cleaned first ([cleanLeftovers]; an unavailable store fails
     * the sign-in before anything is written). The tokens go to the slot that is **not** in use (a failure or a cancelled caller changes
     * nothing); then one SQLite transaction writes the identity ([commitIdentity], given the new session key) and the slot pointer; then,
     * protected from cancellation, the memory switches, [afterCommit] runs (it only resets memory and reads) and the old slot is removed.
     */
    suspend fun replaceSession(session: WireSession, commitIdentity: (sessionKey: String) -> Unit, afterCommit: () -> Unit) {
        authMutex.withLock {
            currentCoroutineContext().ensureActive()
            // Before any secure-store I/O: is there a slot to write to at all (one the background removal does not own)?
            val active = store.meta(META_SESSION_SLOT)
            val target = freeTarget(active)
            try {
                cleanLeftovers(strict = true)
            } catch (failure: SecureStorageUnavailableException) {
                throw SyncApiException(0, "secure_storage", failure.message.orEmpty(), cause = failure)
            }
            val key = "${nowMillis()}-${Random.nextLong()}"
            val stored = StoredSession(key, session.accessToken, session.accessTokenExpiresAt, session.refreshToken, session.refreshGraceSeconds ?: 0, session.refreshAttemptIds == true)
            // A failure or a cancellation here leaves the pointer alone: the half-written slot is overwritten by the next sign-in.
            try {
                secrets.write(SessionSlots.slotKey(target), SessionSlots.encode(stored))
            } catch (failure: SecureStorageUnavailableException) {
                throw SyncApiException(0, "secure_storage", failure.message.orEmpty(), cause = failure)
            }
            // A caller cancelled during or right after the write leaves everything as it was; from the next line on the commit is protected.
            currentCoroutineContext().ensureActive()
            withContext(NonCancellable) {
                store.transaction {
                    commitIdentity(key)
                    store.setMeta(META_SESSION_SLOT, target)
                }
                generation++
                held = stored
                loaded = true
                unsaved = false
                freshUntilMono = null
                runCatchingCancellable { keys.retainOnly(store.meta(META_SERVER_URL).orEmpty(), store.meta(META_USER_ID).orEmpty()) }
                    .onFailure { Log.debug("Sync") { "Removing another account's keys failed; the next start does it" } }
                runCatching { afterCommit() }.onFailure { Log.warn("Sync", it) { "Updating the encryption state after signing in failed; the next read does it" } }
                // With no slot in use (an invalidated sign-in) what is left belongs to the cleanup that expiry scheduled, never to this call (§11.17.5).
                if (active != null) {
                    runCatchingCancellable { secrets.remove(SessionSlots.slotKey(active)) }
                        .onFailure { Log.debug("Sync") { "Removing the previous session slot failed; the next start does it" } }
                } else if (!cleanup.owesAny()) {
                    legacy.removeLegacyKeys()
                }
            }
        }
    }

    /** The slot a new sign-in writes: not the one in use, and never one whose invalidated credentials are still being removed (they are not this sign-in's to lose). */
    private fun freeTarget(active: String?): String {
        val preferred = SessionSlots.targetFor(active)
        if (!cleanup.owes(preferred)) return preferred
        val other = listOf(SessionSlots.SLOT_A, SessionSlots.SLOT_B).first { it != preferred }
        if (other == active || cleanup.owes(other)) {
            throw SyncApiException(0, "secure_storage", "The credentials of the previous sign-in are still being removed; try again")
        }
        return other
    }

    /** A slot a sign-in in progress holds (§11.18.4, §11.20 item 3): reserved before the server is asked, held until the local commit is over or the sign-in failed. */
    class SlotReservation internal constructor(internal val slot: String)

    /** The reservation in effect. Under [authMutex]. */
    private var reservation: SlotReservation? = null

    /**
     * Reserves the slot a sign-in will write to, **before** anything is sent to the server: the server drops the old refresh token when it makes a new one, so a
     * sign-in that then finds no slot would leave the one in effect dead. Without a free slot nothing is asked of the server (a transient `secure_storage`
     * failure). Whoever does the committing owns the reservation and [release]s it, also when its caller was cancelled.
     */
    suspend fun reserveSlot(): SlotReservation = authMutex.withLock {
        if (reservation != null) throw SyncApiException(0, "secure_storage", "Another sign-in is in progress; try again")
        SlotReservation(freeTarget(store.meta(META_SESSION_SLOT))).also { reservation = it }
    }

    /** Ends [held] (idempotent; cancellation-proof). */
    suspend fun release(held: SlotReservation) {
        withContext(NonCancellable) { authMutex.withLock { if (reservation === held) reservation = null } }
    }

    /** A whole sign-in ([block]: the server call and the local commit) under a reservation. */
    suspend fun <T> withReservedSlot(block: suspend () -> T): T {
        val held = reserveSlot()
        try {
            return block()
        } finally {
            release(held)
        }
    }

    // ---- loading ----------------------------------------------------------------------------

    /** Start: reconciles what is in the secure store with the database ([reconcileAtStart]); the session is read when it is first needed. */
    suspend fun load() {
        authMutex.withLock { loadLocked() }
    }

    private suspend fun loadLocked() {
        if (loaded) return
        // Only a read that worked counts as loaded: a secure store that is unavailable for the moment must not expire the session
        // (the error goes to the caller, who treats it as transient; the next request reads again).
        try {
            reconcileAtStart()
        } catch (failure: SecureStorageUnavailableException) {
            throw SyncApiException(0, "secure_storage", failure.message.orEmpty(), cause = failure)
        }
        loaded = true
    }

    /**
     * The only source of truth is SQLite (`user_id`, `session.slot`, `login_generation`). Nobody signed in: every slot, plain copy, old key and
     * AMK is removed (an unavailable store sets [cleanupOwed]; a sign-in waits for it). Somebody signed in: the slot of the pointer is adopted
     * (missing or corrupt expires the session, unavailable throws), then the slot that is not in use, the old keys and the other accounts' AMKs go.
     */
    private suspend fun reconcileAtStart() {
        val userId = store.meta(META_USER_ID)
        if (userId == null) {
            held = null
            cleanLeftovers(strict = false)
            return
        }
        if (store.meta(META_SIGNED_IN) != "1") {
            // An invalidated sign-in (the expiry committed, the deletion did not finish): whatever slot is left is refused and removed.
            held = null
            cleanup.schedule(listOf(SessionSlots.SLOT_A, SessionSlots.SLOT_B))
            cleanLeftovers(strict = false)
            return
        }
        val pointer = store.meta(META_SESSION_SLOT)
        try {
            val plainBlocked = legacy.movePlainSlots(pointer)
            val slot = pointer ?: legacy.legacySlot()
            if (slot != null) adoptSlot(slot, plainBlocked)
        } finally {
            // Whatever came out of the above (an unavailable store included): what is certainly an orphan (the slot that is not in use, the old keys, other
            // accounts' keys) goes, each on its own. It does not depend on the slot in use being readable.
            cleanLeftovers(strict = false)
        }
    }

    /** What nobody signed in (or the sign-in just committed) does not need any more; [strict]: a failure is thrown (a sign-in), else [cleanupOwed]. */
    private suspend fun cleanLeftovers(strict: Boolean) {
        val userId = store.meta(META_USER_ID)
        val url = store.meta(META_SERVER_URL)
        val pointer = store.meta(META_SESSION_SLOT)
        if (userId != null && url != null) {
            // Somebody is signed in: what is not theirs is garbage that the next start removes again; it never blocks anything.
            // Each orphan is retried on its own: one failure never skips the rest.
            val steps = buildList<suspend () -> Unit> {
                // What the background removal of an invalidated sign-in owns is not touched here (it may hang; the lock is not held for it, §11.18.5).
                if (pointer != null && !cleanup.owesAny()) {
                    listOf(SessionSlots.SLOT_A, SessionSlots.SLOT_B).filter { it != pointer }.forEach { add { secrets.remove(SessionSlots.slotKey(it)) } }
                    add { secrets.remove(KEY_ACCESS_TOKEN) }
                    add { secrets.remove(KEY_REFRESH_TOKEN) }
                }
                add { keys.retainOnly(url, userId) }
            }
            steps.forEach { step -> runCatchingCancellable { step() }.onFailure { Log.warn("Sync", it) { "Cleaning an orphan of the secure store failed; the next start does it" } } }
            return
        }
        val steps = buildList<suspend () -> Unit> {
            if (!cleanup.owesAny()) {
                listOf(SessionSlots.SLOT_A, SessionSlots.SLOT_B).forEach { add { secrets.remove(SessionSlots.slotKey(it)) }; add { secrets.remove(SessionSlots.plainKey(it)) } }
                add { secrets.remove(KEY_ACCESS_TOKEN) }
                add { secrets.remove(KEY_REFRESH_TOKEN) }
            }
            add { keys.purgeAll() }
        }
        val failures = steps.mapNotNull { step -> runCatchingCancellable { step() }.exceptionOrNull() }
        cleanupOwed = failures.isNotEmpty()
        if (failures.isNotEmpty()) {
            Log.warn("Sync", failures.first()) { "Cleaning what a sign-out left in the secure store failed; a sign-in waits for it" }
            if (strict) throw SecureStorageUnavailableException("A cleanup of the secure store failed", failures.first())
        }
    }


    private suspend fun adoptSlot(slot: String, plainBlocked: Boolean = false) {
        val session = readSlot(slot, plainBlocked)
        if (session == null || session.sessionKey != store.meta(META_LOGIN_GENERATION)) {
            // Never another slot or an old key in its place: this sign-in has no tokens, the local data stays.
            held = null
            expireSession()
        } else {
            held = session
        }
    }

    /**
     * The session of the slot, or null when it is missing or corrupt (a corrupt slot is removed). While the plain copy of the slot cannot be read the plain
     * copy may be the session: nothing is concluded then ([SecureStorageUnavailableException]); an unavailable secure slot likewise.
     */
    private suspend fun readSlot(slot: String, plainBlocked: Boolean): StoredSession? {
        val key = SessionSlots.slotKey(slot)
        val read = secrets.read(key)
        val undetermined = read is SecureRead.Unavailable || (plainBlocked && read !is SecureRead.Present)
        if (undetermined) throw SecureStorageUnavailableException((read as? SecureRead.Unavailable)?.reason ?: "The plain copy of the session could not be read")
        return when (read) {
            is SecureRead.Present -> SessionSlots.decode(read.value).also { decoded ->
                // Present but undecodable, or from an older sign-in: the same as corrupt. While the plain copy is undetermined it may be the session.
                if (plainBlocked && (decoded == null || decoded.sessionKey != store.meta(META_LOGIN_GENERATION))) {
                    throw SecureStorageUnavailableException("The plain copy of the session could not be read")
                }
            }
            is SecureRead.Corrupt -> {
                secrets.remove(key)
                null
            }
            else -> null
        }
    }

    // ---- tokens -----------------------------------------------------------------------------

    /** Writes [held] to the slot in use when a write after a refresh failed (best effort; the token is never lost, only not on disk yet). */
    private suspend fun flushLocked() {
        val current = held ?: return
        if (!unsaved) return
        val slot = store.meta(META_SESSION_SLOT) ?: SessionSlots.SLOT_A
        runCatchingCancellable { secrets.write(SessionSlots.slotKey(slot), SessionSlots.encode(current)) }
            .onSuccess {
                unsaved = false
                // Only now (the child is in the secure slot) the attempt that produced it is over.
                store.setMeta(META_REFRESH_ATTEMPT, null)
            }
            .onFailure { Log.warn("Sync", it) { "Saving the refreshed session failed; it is kept in memory and written again" } }
    }

    /** The app goes to the background, or signs out: what is only in memory is written (best effort). */
    suspend fun flush() {
        authMutex.withLock { flushLocked() }
    }

    /**
     * Signing out. [commit] is the SQLite transaction that removes the account (the **commit point**: no identity left means the secure store is
     * cleaned from the database's state at the next start, [reconcileAtStart]); then the memory is forgotten, protected from cancellation, and
     * everything in the secure store is removed (best effort).
     */
    suspend fun commitSignOut(commit: suspend () -> Unit) {
        withContext(NonCancellable) {
            authMutex.withLock {
                commit()
                generation++
                held = null
                loaded = true
                unsaved = false
                freshUntilMono = null
                cleanLeftovers(strict = false)
            }
        }
    }

    suspend fun accessTokenOrRefresh(): String = obtain().first

    /** Test seam: the session holds [refreshToken] (an old or stolen one coming back), in memory and in the slot in use. */
    internal suspend fun forgeRefreshTokenForTest(refreshToken: String) {
        authMutex.withLock {
            loadLocked()
            val current = held ?: return
            val updated = current.copy(refreshToken = refreshToken)
            secrets.write(SessionSlots.slotKey(store.meta(META_SESSION_SLOT) ?: SessionSlots.SLOT_A), SessionSlots.encode(updated))
            held = updated
        }
    }

    /** The token and the sign-in generation it belongs to, read together. */
    suspend fun tokenWithGeneration(): Pair<String, Long> = obtain()

    /** What the token lock says about the session: usable as it is, or a refresh (of this refresh token, under this sign-in) is due. */
    private sealed interface Look {
        class Ready(val token: String, val generation: Long) : Look

        class Refresh(val url: String, val refreshToken: String, val generation: Long) : Look
    }

    /** The token that would be rotated is a child that is not on disk yet: rotating it again could lose both. Nothing new starts until it is saved. */
    private fun requireSaved() {
        if (unsaved) throw SyncApiException(0, "secure_storage", "The refreshed tokens are not saved yet; the next try writes them first")
    }

    /** An invalidated sign-in never serves a token, whatever the secure store still holds. */
    private fun requireSignedIn() {
        if (store.meta(META_SIGNED_IN) == "1") return
        held = null
        throw SyncApiException(401, "unauthorized", "The sign-in is no longer valid")
    }

    private suspend fun lookLocked(rejected: String?, refreshedAlready: Boolean): Look {
        loadLocked()
        val url = store.meta(META_SERVER_URL) ?: throw SyncApiException(401, "unauthorized", "Not signed in")
        requireSignedIn()
        if (unsaved) flushLocked()
        val current = held
        if (current == null) {
            expireSession()
            throw SyncApiException(401, "unauthorized", "Signed out")
        }
        val fresh = freshUntilMono
        val usable = when {
            // The server rejected exactly this token: not usable, whatever any clock says.
            rejected != null && current.accessToken == rejected -> false
            // Just refreshed (by this call or another): taken as it is, whatever this device's clock says about its expiry.
            refreshedAlready -> true
            // After a refresh this process knows how long the token is good for on its own clock; the device's wall clock is not asked.
            fresh != null -> monotonicMillis() < fresh
            rejected == null -> current.accessExpiresAt - TOKEN_REFRESH_MARGIN_MILLIS > nowMillis()
            else -> current.accessExpiresAt > nowMillis()
        }
        if (!usable) requireSaved()
        return if (usable) Look.Ready(current.accessToken, generation) else Look.Refresh(url, current.refreshToken, generation)
    }

    /**
     * A usable token and the sign-in it belongs to. The state is only read and written under the token lock; the refresh request itself is
     * **not** made under it (one refresh at a time under [refreshMutex]), so a sign-in never waits for the network (ADR-0015 §11.14.1).
     * With [rejected] (obtained under [rejectedGeneration]) it is the answer to a 401: another sign-in's token is not this request's to use.
     */
    private suspend fun obtain(rejected: String? = null, rejectedGeneration: Long? = null): Pair<String, Long> {
        var refreshed = false
        while (true) {
            val look = authMutex.withLock {
                if (rejectedGeneration != null && rejectedGeneration != generation) {
                    throw SyncApiException(401, "unauthorized", "The sign-in changed while the request was running")
                }
                lookLocked(rejected, refreshed)
            }
            when (look) {
                is Look.Ready -> return look.token to look.generation
                is Look.Refresh -> {
                    refreshOnce(look)
                    refreshed = true
                }
            }
        }
    }

    /**
     * One refresh, run by the service (not by the caller): a caller that is cancelled meanwhile still gets the new tokens saved, so a rotated refresh token
     * is never lost. The request is made under [refreshMutex] only, never under [authMutex].
     */
    private suspend fun refreshOnce(look: Look.Refresh) {
        // The failure is carried as a value: it must not cancel the service's scope, only the caller that asked.
        scope.async { runCatchingCancellable { refreshLocked(look) } }.await().getOrThrow()
    }

    private suspend fun refreshLocked(look: Look.Refresh) {
        refreshMutex.withLock {
            // Another caller may have refreshed while this one waited for its turn.
            val stillDue = authMutex.withLock { generation == look.generation && held?.refreshToken == look.refreshToken }
            if (!stillDue) return
            val tokens = try {
                sendRefresh(look, held?.refreshGraceSeconds ?: 0, held?.refreshAttemptIds == true)
            } catch (error: SyncApiException) {
                if (rejectedForGood(error, look)) throw error
                return
            }
            withContext(NonCancellable) { saveRefreshed(look, tokens) }
        }
    }

    /**
     * The server refused the token: only a session that still holds the token that was rejected is dead (it expires). Newer tokens in memory (a lost
     * answer, a retry that won) are used instead (ADR-0015 §11.15.4 and the server's grace period). True when the error is to be reported.
     */
    private suspend fun rejectedForGood(error: SyncApiException, look: Look.Refresh): Boolean {
        if (error.status != 401 && error.code != "refresh_token_reused") return true
        return authMutex.withLock {
            // `refresh_retry_expired`: the repeat came too late; the server did not revoke the device and issued nothing (§11.15.10).
            if (generation == look.generation && held?.refreshToken == look.refreshToken) expireSession(unconfirmed = error.code == "refresh_retry_expired")
            !(generation == look.generation && held != null && held?.refreshToken != look.refreshToken)
        }
    }

    private suspend fun saveRefreshed(look: Look.Refresh, tokens: WireTokens) {
        authMutex.withLock {
            // Another sign-in took over while the refresh was on its way: its answer belongs to the old session and is dropped.
            val current = held
            if (generation != look.generation || current == null) throw SyncApiException(401, "unauthorized", "The sign-in changed while the session refreshed")
            held = current.copy(
                accessToken = tokens.accessToken, accessExpiresAt = tokens.accessTokenExpiresAt, refreshToken = tokens.refreshToken,
                refreshGraceSeconds = tokens.refreshGraceSeconds ?: 0,
                refreshAttemptIds = tokens.refreshAttemptIds == true,
            )
            rotationStart = null
            unsaved = true
            val goodFor = (tokens.accessTokenExpiresAt - nowMillis() - TOKEN_REFRESH_MARGIN_MILLIS).coerceAtLeast(FALLBACK_FRESH_MILLIS)
            freshUntilMono = monotonicMillis() + goodFor
            flushLocked()
        }
    }

    /**
     * The refresh request. Order: the installation secret is read first (outside any lock; unreadable: nothing is sent, and a retry later); then, **inside the
     * session lock right before the send**, the sign-in and the token are checked again and the attempt record is written (with its identifier, one per parent
     * token for good; a failed write sends nothing). An outcome that is not known (no answer, a timeout, a 5xx) is repeated with the same identifier:
     *  - when the server supports attempt identifiers ([supported], ADR-0015 §11.15.10), at any time, in this process or after a restart (the server answers
     *    `refresh_retry_expired`, without revoking, when it is too late);
     *  - otherwise (§11.15.4, the seventeenth round's rules) only in this process and while the rotation is inside `graceSeconds` minus a safety margin; after
     *    a restart, or with no grace period, the next call requires a new sign-in.
     * A 429 was not processed: the attempt is dropped (when this call wrote it), the rate limit is remembered, and the token stays valid.
     */
    private suspend fun sendRefresh(look: Look.Refresh, graceSeconds: Int, supported: Boolean): WireTokens {
        val windowMillis = graceSeconds * MILLIS_PER_SECOND - GRACE_SAFETY_MILLIS
        var sends = 0
        var unknownSeen = false
        while (true) {
            // Every send carries the installation's secret when the sign-in is bound to an installation (the grace period has nothing to do with it: a server may
            // grant none and still hold the device's secret hash); not readable: nothing is sent. A sign-in known to be unbound has no secret to send.
            val binding = bindingOf()
            val secret = secretFor(binding, look)
            val permit = authorizeSend(look, supported, graceSeconds, windowMillis, bindingUnknown = binding == Binding.Unknown)
            try {
                return requestOnce(look, secret, permit)
            } catch (error: SyncApiException) {
                // Nothing was processed (a 429, a definite refusal): the record keeps the identifier (this token's for good) and says when to try again; only a first
                // send that nothing else came before may call the attempt unprocessed (a repeat after an unknown outcome may follow a rotation that did happen).
                val definite = permit.first && !unknownSeen
                refusedBefore(error, look, definite)
                val unknown = error.status == 0 || error.status in AMBIGUOUS_STATUSES
                unknownSeen = unknownSeen || unknown
                // With identifiers a few repeats are made here (1 s, 2 s, ... up to 30 s apart); what is still unknown is repeated by the next call.
                if (!unknown || (if (supported) ++sends >= MAX_SENDS_PER_CALL else graceSeconds <= 0)) throw error
            }
            delay(if (supported) (RETRY_FIRST_MILLIS shl (sends - 1).coerceAtMost(RETRY_MAX_SHIFT)).coerceAtMost(RETRY_MAX_MILLIS) else RETRY_PAUSE_MILLIS)
        }
    }

    /** The secret this send carries: required when bound (unreadable: nothing is sent), none when unbound, whatever the app has when the binding is unknown. */
    private suspend fun secretFor(binding: Binding, look: Look.Refresh): String? = when (binding) {
        Binding.Bound -> installationSecretOrExpire(look)
        Binding.Unbound -> null
        Binding.Unknown -> readableSecretOrNull()
    }

    /** A 429 is remembered; a 400 or 422 is a wait of its own: both are written to the attempt record (never ending it, §11.20). */
    private suspend fun refusedBefore(error: SyncApiException, look: Look.Refresh, definite: Boolean) {
        if (error.status == HTTP_TOO_MANY_REQUESTS) rateLimited(error, look, definite)
        if (error.status in DEFINITE_REFUSALS) authMutex.withLock { markBackoff(look, nowMillis() + REFUSAL_BACKOFF_MILLIS, definite) }
    }

    /** What is known about whether this sign-in was made with an installation (and so whether the server holds a secret hash for its device). */
    private enum class Binding { Bound, Unbound, Unknown }

    /**
     * Recorded at sign-in (`signin.installation`: an installation id, or [SIGNIN_UNBOUND]). A sign-in that was made before that was written down is **unknown**,
     * never guessed from what this app has today (the secret may have been lost since, or appeared later; §11.21 item 1): its refresh sends the secret when the
     * app has one, never clears the credentials for lack of one, and never repeats an outcome that is not known (the server may not have recorded the identifier).
     * A new sign-in writes the real binding.
     */
    private fun bindingOf(): Binding = when (val recorded = store.meta(META_SIGNIN_INSTALLATION)) {
        null -> Binding.Unknown
        SIGNIN_UNBOUND -> Binding.Unbound
        else -> if (recorded.isNotEmpty()) Binding.Bound else Binding.Unknown
    }

    /** The secret of the installation record this app keeps, if it keeps one; an unreadable record is transient. */
    private suspend fun readableSecretOrNull(): String? = try {
        callbacks.installationSecret()
    } catch (failure: SecureStorageUnavailableException) {
        throw SyncApiException(0, "secure_storage", "The installation record cannot be read now; try again", cause = failure)
    }

    private suspend fun installationSecretOrExpire(look: Look.Refresh): String {
        val secret = try {
            callbacks.installationSecret()
        } catch (failure: SecureStorageUnavailableException) {
            throw SyncApiException(0, "secure_storage", "The installation record cannot be read now; try again", cause = failure)
        }
        if (secret == null) {
            // Missing, corrupt or another installation's: the server cannot be told who is asking. A new sign-in is the way out (never a new secret here).
            authMutex.withLock { if (generation == look.generation && held?.refreshToken == look.refreshToken) expireSession() }
            throw SyncApiException(401, "installation_missing", "The installation record of this sign-in is gone; sign in again")
        }
        return secret
    }

    /**
     * Inside the session lock, right before a send: this is still the sign-in and the token the request was made for, no child is unsaved, no rate limit is
     * running; then the attempt is written down (kept as it is when this token's is already there; an earlier token's is stale and replaced). The write is its
     * own transaction and a failure sends nothing. [SendPermit.wrote]: this call wrote it.
     */
    private suspend fun authorizeSend(look: Look.Refresh, supported: Boolean, graceSeconds: Int, windowMillis: Long, bindingUnknown: Boolean): SendPermit = authMutex.withLock {
        if (generation != look.generation || held?.refreshToken != look.refreshToken) {
            throw SyncApiException(401, "unauthorized", "The sign-in changed before the refresh was sent")
        }
        if (unsaved) throw SyncApiException(0, "secure_storage", "The refreshed tokens are not saved yet; nothing is rotated again")
        refuseWhileRateLimited(look)
        val sessionKey = store.meta(META_LOGIN_GENERATION).orEmpty()
        val raw = store.meta(META_REFRESH_ATTEMPT)
        val record = RefreshAttempt.parse(raw)
        // A record of the earlier format (or one that cannot be read) is an attempt whose outcome nobody knows and that has no identifier: it cannot be repeated.
        if (raw != null && record == null) refuseRepeat("The last refresh may or may not have been applied; sign in again")
        val written = record?.takeIf { it.sessionKey == sessionKey && it.tokenHash == RefreshAttempt.hashOf(look.refreshToken) }
        if (written != null) refuseBeforeNotBefore(written)
        // An outcome that is not known is never repeated for a sign-in whose binding is not known: the server may not have recorded the identifier (§11.21 item 1).
        if (bindingUnknown && written != null && !written.unprocessed) refuseRepeat("The last refresh may or may not have been applied; sign in again")
        if (written == null || written.unprocessed) return@withLock firstSend(look, sessionKey, written)
        repeatPermit(look, written, supported, graceSeconds, windowMillis)
    }

    /** The 429 of this binding is still running (in memory): nothing is sent. */
    private fun refuseWhileRateLimited(look: Look.Refresh) {
        // The limit belongs to one binding on one server: another sign-in is not held by it.
        val limit = rateLimit?.takeIf { it.generation == look.generation && it.url == look.url }
        val limitedFor = (limit?.untilMono ?: 0L) - monotonicMillis()
        if (limitedFor > 0) throw SyncApiException(HTTP_TOO_MANY_REQUESTS, "rate_limited", "Refresh is rate limited", retryAfterSeconds = ((limitedFor + MILLIS_PER_SECOND - 1) / MILLIS_PER_SECOND).toInt())
    }

    /** A wait the server asked for (a 429, a refusal) holds also after a restart, whatever the attempt's state. */
    private fun refuseBeforeNotBefore(written: RefreshAttempt) {
        val wait = written.notBefore - nowMillis()
        if (wait > 0) throw SyncApiException(HTTP_TOO_MANY_REQUESTS, "rate_limited", "Refresh is rate limited", retryAfterSeconds = ((wait + MILLIS_PER_SECOND - 1) / MILLIS_PER_SECOND).toInt())
    }

    /** The first send of this token: its record (a new identifier, or the one an unprocessed attempt had) is written down in its own transaction; a failure sends nothing. */
    private suspend fun firstSend(look: Look.Refresh, sessionKey: String, earlier: RefreshAttempt?): SendPermit {
        val first = if (earlier == null) {
            RefreshAttempt.first(look.refreshToken, sessionKey, nowMillis(), monotonicMillis())
        } else {
            RefreshAttempt(earlier.tokenHash, earlier.attemptId, sessionKey, nowMillis(), monotonicMillis())
        }
        runCatching { store.setMeta(META_REFRESH_ATTEMPT, RefreshAttempt.encode(first)) }.exceptionOrNull()?.let { failure ->
            throw SyncApiException(0, "storage", "The refresh attempt could not be written down; nothing was sent", cause = failure)
        }
        rotationStart = look.refreshToken to monotonicMillis()
        return SendPermit(attemptId = first.attemptId, first = true)
    }

    /**
     * An earlier send of this token has an outcome nobody knows. With identifiers the repeat is always allowed (same identifier). Without them: nothing to repeat
     * without a grace period; with one, only inside its window and only in the process that made the first send (a restart cannot prove the elapsed time,
     * §11.17.3). The permit then carries the **absolute deadline on both clocks**: the transport checks it again at the moment of sending.
     */
    private fun repeatPermit(look: Look.Refresh, written: RefreshAttempt, supported: Boolean, graceSeconds: Int, windowMillis: Long): SendPermit {
        val inProcess = rotationStart?.takeIf { it.first == look.refreshToken }
        if (supported) {
            if (inProcess == null) rotationStart = look.refreshToken to monotonicMillis()
            return SendPermit(attemptId = written.attemptId)
        }
        if (graceSeconds <= 0) refuseRepeat("The last refresh may or may not have been applied; sign in again")
        // After a restart the elapsed time can only be rebuilt from the wall clock, and a clock that was corrected in between can make both deadlines too low
        // (ADR-0015 §11.17.3): a repeat is for the process that made the first send, where the monotonic clock proves it. Otherwise: sign in again.
        val start = inProcess ?: refuseRepeat("The outcome of the last refresh is unknown after a restart; sign in again")
        // A wall clock that went backwards says nothing in this process (the monotonic one still counts); the larger of the two is used.
        val elapsed = maxOf(monotonicMillis() - start.second, (nowMillis() - written.firstSentWall).coerceAtLeast(0L))
        // One more request (and the pause before it) has to fit in the window.
        val usable = windowMillis - REQUEST_TIMEOUT_MILLIS - RETRY_PAUSE_MILLIS
        if (elapsed >= usable) refuseRepeat("The last refresh may or may not have been applied; sign in again")
        return SendPermit(attemptId = written.attemptId, monotonicDeadline = start.second + usable, wallDeadline = written.firstSentWall + usable)
    }

    /** The repeat is not allowed: the sign-in is over (the outcome of the earlier send is unknown and nothing may be presented again); the device is not known to be revoked. */
    private fun refuseRepeat(message: String): Nothing {
        expireSession(unconfirmed = true)
        throw SyncApiException(401, "refresh_outcome_unknown", message)
    }

    /** What [authorizeSend] allows: whether it wrote the attempt, its identifier, and (for a repeat without server support) the deadline on the monotonic and on the wall clock. */
    private class SendPermit(val attemptId: String, val first: Boolean = false, val monotonicDeadline: Long? = null, val wallDeadline: Long? = null)

    /** A 429 is remembered for the binding and server it came from; a late one from an earlier sign-in is ignored. When the wait is over the service is told. */
    private suspend fun rateLimited(error: SyncApiException, look: Look.Refresh, definite: Boolean): Nothing {
        val waitMillis = (error.retryAfterSeconds ?: DEFAULT_RETRY_AFTER_SECONDS) * MILLIS_PER_SECOND
        val current = authMutex.withLock {
            val same = generation == look.generation && store.meta(META_SERVER_URL) == look.url
            if (same) {
                rateLimit = RateLimit(look.generation, look.url, monotonicMillis() + waitMillis)
                markBackoff(look, nowMillis() + waitMillis, definite)
            }
            same
        }
        if (current) {
            scope.launch {
                delay(waitMillis)
                if (generation == look.generation) callbacks.onBackoffOver()
            }
        }
        throw error
    }

    /**
     * The record of this token's attempt gets a wait ([notBefore], wall clock: it holds after a restart) and, when [definite], is marked unprocessed (§11.20): the
     * identifier is kept either way, and so is the first-send time of an attempt that may already have rotated the token. Under [authMutex].
     */
    private fun markBackoff(look: Look.Refresh, notBefore: Long, definite: Boolean) {
        val record = RefreshAttempt.parse(store.meta(META_REFRESH_ATTEMPT))?.takeIf { it.tokenHash == RefreshAttempt.hashOf(look.refreshToken) } ?: return
        val next = RefreshAttempt(
            record.tokenHash, record.attemptId, record.sessionKey, record.firstSentWall, record.firstSentMono,
            unprocessed = definite || record.unprocessed, notBefore = maxOf(record.notBefore, notBefore),
        )
        runCatching { store.setMeta(META_REFRESH_ATTEMPT, RefreshAttempt.encode(next)) }
    }

    private class RateLimit(val generation: Long, val url: String, val untilMono: Long)

    private var rateLimit: RateLimit? = null

    /** A test makes the device sleep here: between the permit and the transport. */
    @kotlin.concurrent.Volatile internal var beforeTransportForTest: (() -> Unit)? = null

    private suspend fun requestOnce(look: Look.Refresh, secret: String?, permit: SendPermit): WireTokens = withTimeoutOrNull(REQUEST_TIMEOUT_MILLIS) {
        beforeTransportForTest?.invoke()
        // The last look before the transport: a binding that changed since the send was authorized stops it here (nothing was handed over yet), and so does a
        // repeat whose deadline passed meanwhile (the device slept between the permit and now): the old token is not presented after its grace.
        if (generation != look.generation) throw SyncApiException(401, "unauthorized", "The sign-in changed before the refresh was sent")
        if (pastDeadline(permit)) {
            authMutex.withLock { if (generation == look.generation && held?.refreshToken == look.refreshToken) expireSession(unconfirmed = true) }
            throw SyncApiException(401, "refresh_outcome_unknown", "The grace period of the last refresh passed before this one could be sent; sign in again")
        }
        // The same deadline once more at the end of the pipeline, right before the engine takes the request.
        try {
            api.refresh(look.url, look.refreshToken, secret, permit.attemptId) { !pastDeadline(permit) }
        } catch (error: SyncApiException) {
            if (error.cause is RefreshNotSent) {
                authMutex.withLock { if (generation == look.generation && held?.refreshToken == look.refreshToken) expireSession(unconfirmed = true) }
                throw SyncApiException(401, "refresh_outcome_unknown", "The grace period of the last refresh passed before the request reached the transport; sign in again")
            }
            throw error
        }
    } ?: throw SyncApiException(0, "timeout", "The refresh request timed out")

    private fun pastDeadline(permit: SendPermit): Boolean =
        (permit.monotonicDeadline?.let { monotonicMillis() >= it } == true) || (permit.wallDeadline?.let { nowMillis() >= it } == true)

    /**
     * For the event stream, after the server rejected [rejected]: the same session, refreshed (or already refreshed by another caller), as one view.
     * Another sign-in in between is a 401 and the stream reads the new session itself.
     */
    suspend fun refreshedView(rejected: SessionView): SessionView {
        val token = forceRefresh(rejected.accessToken, rejected.generation)
        return authMutex.withLock {
            if (generation != rejected.generation || held?.accessToken != token) throw SyncApiException(401, "unauthorized", "The sign-in changed while the session refreshed")
            SessionView(rejected.serverUrl, rejected.sessionKey, rejected.generation, token)
        }
    }

    /**
     * The server rejected [rejectedToken] (obtained under sign-in [rejectedGeneration]): refresh, or use what another caller
     * already refreshed. When the device signed in again meanwhile (another generation), the new session's token is not this
     * request's to use: it fails as unauthorized instead.
     */
    suspend fun forceRefresh(rejectedToken: String, rejectedGeneration: Long): String = obtain(rejectedToken, rejectedGeneration).first

    /**
     * [authed] for a request whose body must be made right before each try: [build] runs again for the
     * retry that follows a 401, after the token was refreshed, and [send] only gets what the try just
     * built (docs/architecture/0017 I1). No network round trip lies between [build] and [send]. Use
     * [authed] only for requests that do not depend on state that can change while it is in flight.
     */
    suspend fun <R, T> authedRequest(build: suspend () -> R, send: suspend (token: String, request: R) -> T): T {
        val (token, generation) = tokenWithGeneration()
        return try {
            send(token, build())
        } catch (error: SyncApiException) {
            if (!error.isUnauthorized) throw error
            val refreshed = forceRefresh(token, generation)
            send(refreshed, build())
        }
    }

    /**
     * [withSession] whose body is made right before each try (docs/architecture/0017 I1, as [authedRequest]): the server URL and the
     * token come from one committed sign-in (ADR-0015 §11.14.1), and [build] runs again for the retry after a 401, under the same view.
     */
    suspend fun <R, T> withSessionRequest(build: suspend () -> R, send: suspend (url: String, token: String, request: R) -> T): T {
        val view = session()
        return try {
            send(view.serverUrl, view.accessToken, build())
        } catch (error: SyncApiException) {
            if (!error.isUnauthorized) throw error
            val refreshed = forceRefresh(view.accessToken, view.generation)
            send(view.serverUrl, refreshed, build())
        }
    }

    /** [expectedGeneration]: the request belongs to that sign-in and is not sent under another (401 instead). */
    suspend fun <T> authed(expectedGeneration: Long? = null, block: suspend (String) -> T): T {
        val (token, rejectedGeneration) = tokenWithGeneration()
        if (expectedGeneration != null && expectedGeneration != rejectedGeneration) {
            throw SyncApiException(401, "unauthorized", "The sign-in changed before the request was sent")
        }
        return try {
            block(token)
        } catch (error: SyncApiException) {
            if (!error.isUnauthorized) throw error
            block(forceRefresh(token, rejectedGeneration))
        }
    }

    /**
     * A request that is not made under the cycle lock: the server URL and the token are read **together** from one committed sign-in
     * (under the token lock, so a sign-in is either before or after), and a request with [expected] (the sign-in it was prepared under)
     * is not sent when the URL, the session key or the generation differ (401 instead). The retry after a 401 keeps the same view.
     */
    suspend fun <T> withSession(expected: SyncBinding? = null, block: suspend (url: String, token: String) -> T): T {
        val view = session()
        if (expected != null && !expected.matches(view)) {
            throw SyncApiException(401, "unauthorized", "The sign-in changed before the request was sent")
        }
        return try {
            block(view.serverUrl, view.accessToken)
        } catch (error: SyncApiException) {
            if (!error.isUnauthorized) throw error
            block(view.serverUrl, forceRefresh(view.accessToken, view.generation))
        }
    }

    /** [withSession] for a request prepared under sign-in [generation] (read when the call began): under another one it is 401, nothing is sent. */
    suspend fun <T> withGeneration(generation: Long, block: suspend (url: String, token: String) -> T): T {
        val view = session()
        if (view.generation != generation) throw SyncApiException(401, "unauthorized", "The sign-in changed before the request was sent")
        return try {
            block(view.serverUrl, view.accessToken)
        } catch (error: SyncApiException) {
            if (!error.isUnauthorized) throw error
            block(view.serverUrl, forceRefresh(view.accessToken, view.generation))
        }
    }

    /**
     * The server URL, the session key, the generation and the token of **one** committed sign-in, read together (also for the event stream:
     * it never connects to one server with the token of another). Null of nothing: a sign-in that changes in between is read again.
     */
    suspend fun session(): SessionView {
        while (true) {
            val (token, gen) = obtain()
            val view = authMutex.withLock {
                val url = store.meta(META_SERVER_URL)
                if (generation != gen || held?.accessToken != token || url == null) null else SessionView(url, store.meta(META_LOGIN_GENERATION).orEmpty(), gen, token)
            }
            if (view != null) return view
        }
    }

    /** The refresh token is dead (reused or revoked): keep local data, ask for a new sign-in. */
    private fun expireSession(unconfirmed: Boolean = false) {
        // The slot in use is the dead sign-in's; read before the transaction forgets it.
        val dead = store.meta(META_SESSION_SLOT)
        // The commit point: ONE transaction invalidates the sign-in (signed_in = 0), forgets the slot in use and the refresh attempt. From here every start and every
        // token read refuses whatever is left in the secure store; deleting it is best effort after that (and retried by the next start).
        store.transaction {
            store.setMeta(META_SIGNED_IN, "0")
            store.setMeta(META_SESSION_SLOT, null)
            store.setMeta(META_REFRESH_ATTEMPT, null)
        }
        held = null
        unsaved = false
        callbacks.onExpired(unconfirmed)
        // The lock is released as soon as the caller leaves it: the removal runs in the background (§11.17.5), so a store that hangs cannot hold a sign-in back.
        cleanup.schedule(listOfNotNull(dead).ifEmpty { listOf(SessionSlots.SLOT_A, SessionSlots.SLOT_B) })
    }

    /** Test seam: waits for the background removal of invalidated credentials. */
    internal suspend fun awaitCleanupForTest() = cleanup.awaitForTest()

    internal companion object {
        /** How long a refreshed access token is trusted at least, whatever its expiry says relative to this device's clock. */
        const val FALLBACK_FRESH_MILLIS = 5 * 60_000L

        /** Taken off the server's grace period: what the transport of a repeat and the clocks may need. */
        const val GRACE_SAFETY_MILLIS = 15_000L

        /** Every refresh request is cut off after this: shorter than the repeatable window, so the first one leaves room for a repeat. */
        const val REQUEST_TIMEOUT_MILLIS = 10_000L
        const val RETRY_PAUSE_MILLIS = 500L
        const val RETRY_FIRST_MILLIS = 1_000L
        const val RETRY_MAX_MILLIS = 30_000L
        const val RETRY_MAX_SHIFT = 5
        const val MAX_SENDS_PER_CALL = 3
        const val MILLIS_PER_SECOND = 1_000L
        const val FINGERPRINT_LENGTH = 16
        const val DELETE_TRIES = 3
        const val KEY_CLEANUP_TIMEOUT_MILLIS = 5_000L

        /** The whole batch of removals after an expiry: held under the token lock, so it is short. */
        const val CLEANUP_BUDGET_MILLIS = 20_000L
        const val HTTP_TOO_MANY_REQUESTS = 429
        const val DEFAULT_RETRY_AFTER_SECONDS = 30

        /** After a refusal (400, 422) nothing is sent for this long (also after a restart). */
        const val REFUSAL_BACKOFF_MILLIS = 30_000L
        val DEFINITE_REFUSALS = setOf(400, 422)

        /** The first send of the refresh token being rotated, written down (token fingerprint and wall time): meta, so it is gone with the account. */
        const val META_REFRESH_ATTEMPT = "refresh.attempt"
        val AMBIGUOUS_STATUSES = setOf(408, 500, 502, 503, 504)
    }
}

private fun SyncBinding.matches(view: SessionView): Boolean =
    serverUrl == view.serverUrl && sessionKey == view.sessionKey && generation == view.generation
