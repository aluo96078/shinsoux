package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.concurrent.SynchronousLock
import dev.shinsou.kmp.concurrent.runCatchingCancellable
import dev.shinsou.kmp.concurrent.withLock
import dev.shinsou.kmp.logging.Log
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.META_SERVER_URL
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.META_SIGNED_IN
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.STREAM_BACKOFF_MAX_MILLIS
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.STREAM_BACKOFF_MIN_MILLIS
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.STREAM_STABLE_MILLIS
import kotlin.concurrent.Volatile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch

/** When automatic cycles may run; written by the cycle, read by the triggers. */
internal class SyncCycleTiming {
    @Volatile var consecutiveFailures = 0
    @Volatile var lastCycleStartedAt = 0L
    @Volatile var nextAutomaticAttemptAt = 0L
}

/** How [SyncTriggers] runs automatic cycles. */
internal class SyncTriggerSettings(
    val pushDebounceMillis: Long,
    val automaticIntervalMillis: Long,
    val timing: SyncCycleTiming,
    val runAutomaticCycle: suspend () -> Unit,
)

/**
 * The one owner of the background jobs: the debounced local-edit trigger, the server-notification
 * trigger and the realtime event stream, with their signals and the foreground flag.
 */
@OptIn(FlowPreview::class)
internal class SyncTriggers(
    private val context: SyncV3Context,
    private val scope: CoroutineScope,
    private val tokens: SyncSessionTokens,
    private val publisher: SyncStatePublisher,
    private val settings: SyncTriggerSettings,
) {
    private val store = context.store
    private val api = context.api
    private val nowMillis = context.nowMillis
    private val timing = settings.timing

    // The entry points run on a multi-threaded dispatcher: the jobs and the foreground flag change
    // only under [lock], so two starts cannot both open a stream, and a background flush cannot
    // close the stream a return to the foreground just kept.
    private val lock = SynchronousLock()

    @Volatile var foreground = false
        private set
    private var streamJob: Job? = null
    private var debounceJob: Job? = null
    private val dirtySignal = Channel<Unit>(Channel.CONFLATED)
    private var remoteJob: Job? = null
    private val remoteSignal = Channel<Unit>(Channel.CONFLATED)
    @Volatile private var remoteSeq = 0L

    /** Asks for an automatic cycle (debounced). */
    fun signalDirty() {
        dirtySignal.trySend(Unit)
    }

    fun stopBackgroundWork(): Unit = lock.withLock {
        streamJob?.cancel()
        streamJob = null
        debounceJob?.cancel()
        debounceJob = null
        remoteJob?.cancel()
        remoteJob = null
    }

    /** Whether the live stream is open (or reconnecting). */
    val streamOpen: Boolean get() = lock.withLock { streamJob?.isActive == true }

    /** The app came to the foreground (true) or left the screen (false). */
    fun setForeground(value: Boolean): Unit = lock.withLock { foreground = value }

    /** Closes the event stream (the app left the screen). */
    fun closeStream(): Unit = lock.withLock { closeStreamLocked() }

    /** [closeStream], unless the app came back to the foreground meanwhile. */
    fun closeStreamIfInBackground(): Unit = lock.withLock {
        if (!foreground) closeStreamLocked()
    }

    private fun closeStreamLocked() {
        streamJob?.cancel()
        streamJob = null
        publisher.update { it.copy(streamConnected = false) }
    }

    /** Starts the two automatic triggers: debounced local edits and server notifications. */
    fun startDebounce(): Unit = lock.withLock {
        if (debounceJob?.isActive != true) {
            debounceJob = scope.launch {
                dirtySignal.receiveAsFlow().debounce(settings.pushDebounceMillis).collect {
                    // Reading turns pages every few seconds: never run automatic cycles back to back.
                    val wait = timing.lastCycleStartedAt + settings.automaticIntervalMillis - nowMillis()
                    if (wait > 0) delay(wait)
                    if (nowMillis() >= timing.nextAutomaticAttemptAt) settings.runAutomaticCycle()
                }
            }
        }
        if (remoteJob?.isActive != true) {
            remoteJob = scope.launch {
                // One consumer of a conflated channel: at most one cycle running and one waiting,
                // however many notifications arrive meanwhile.
                remoteSignal.receiveAsFlow().collect {
                    if (remoteSeq > context.cursor) settings.runAutomaticCycle()
                }
            }
        }
    }

    /** The server announced that the account reached [seq]. */
    fun onRemoteSeq(seq: Long) {
        if (seq > remoteSeq) remoteSeq = seq
        remoteSignal.trySend(Unit)
    }

    /**
     * An event message of the stream. `e2ee_transition`: another device changed the account's encryption, so ask the server
     * again before anything is sent. `e2ee_transition_pending` and `e2ee_transition_closed`: an encryption change started or
     * ended (the account is still what it was), so the next cycle only reads the state again for the screen's notice.
     * `e2ee_handoff` is for the screen that offers pending hand-offs.
     */
    private fun onStreamEvent(event: String) {
        when (event) {
            "e2ee_transition" -> {
                context.e2ee.stale = true
                signalDirty()
            }
            "e2ee_transition_pending", "e2ee_transition_closed" -> {
                context.e2ee.transitionHint = true
                signalDirty()
            }
        }
    }

    private fun requireCurrent(view: SessionView) {
        if (tokens.currentGeneration != view.generation) throw StreamSignInChanged()
    }

    /** Another sign-in took over: the stream connects again as the current one. */
    fun restartStreamIfActive(): Unit = lock.withLock {
        if (streamJob?.isActive == true) startStreamLocked(restart = true)
    }

    fun startStream(restart: Boolean = false): Unit = lock.withLock { startStreamLocked(restart) }

    /** [startStream], only while the app is in the foreground. */
    fun startStreamIfInForeground(): Unit = lock.withLock {
        if (foreground) startStreamLocked(restart = false)
    }

    private fun startStreamLocked(restart: Boolean) {
        if (!restart && streamJob?.isActive == true) return
        streamJob?.cancel()
        streamJob = scope.launch { streamLoop() }
    }

    /**
     * The stream follows the session (ADR-0015 §11.15.4): every round takes **one** view of it (URL and token together); the server refusing the token
     * refreshes it once and connects again at once with that refreshed view (a second refusal of the same view backs off); another sign-in takes effect
     * at once; any other failure, a transient session error included (secure storage, a rate limit), backs off (exponential, and not less than the
     * server's `Retry-After`). Only the job being cancelled, or nobody being signed in, ends it. A refresh by another caller does not restart it.
     */
    private suspend fun streamLoop() {
        var backoff = STREAM_BACKOFF_MIN_MILLIS
        var next: SessionView? = null
        while (true) {
            val connectedAt = nowMillis()
            val round = streamRound(next)
            next = round.next
            publisher.update { it.copy(streamConnected = false) }
            if (store.meta(META_SIGNED_IN) != "1") return
            if (nowMillis() - connectedAt > STREAM_STABLE_MILLIS) backoff = STREAM_BACKOFF_MIN_MILLIS
            if (round.wait) {
                delay(maxOf(backoff, round.retryAfterMillis))
                backoff = (backoff * 2).coerceAtMost(STREAM_BACKOFF_MAX_MILLIS)
            }
        }
    }

    /** What one connection came to: whether to back off, the refreshed view to connect with at once (if any), and the server's `Retry-After`. */
    private class StreamRound(val wait: Boolean, val next: SessionView? = null, val retryAfterMillis: Long = 0L)

    private suspend fun streamRound(reused: SessionView?): StreamRound {
        var view: SessionView? = null
        return try {
            val current = reused ?: tokens.session()
            view = current
            publisher.update { it.copy(streamConnected = true) }
            // What a stream of an earlier sign-in still delivers is dropped, and the stream ends (the next round connects as the new one).
            api.stream(
                current.serverUrl,
                current.accessToken,
                onEvent = { event -> requireCurrent(current).also { onStreamEvent(event) } },
            ) { seq -> requireCurrent(current).also { onRemoteSeq(seq) } }
            StreamRound(wait = true)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: StreamSignInChanged) {
            StreamRound(wait = false)
        } catch (error: SyncApiException) {
            val retryAfter = (error.retryAfterSeconds ?: 0) * MILLIS_PER_SECOND_LONG
            val seen = view
            if (error.isUnauthorized && seen != null && reused == null) {
                // The token the handshake actually refused: refreshed (or taken from the refresh another caller did) and tried again at once.
                val refresh = runCatchingCancellable { tokens.refreshedView(seen) }
                    .onFailure { Log.warn("Sync", it) { "Refreshing the sync session for the event stream failed" } }
                val refreshed = refresh.getOrNull()
                // A refresh that is rate limited keeps its own Retry-After: the stream waits at least that long.
                val refreshRetry = ((refresh.exceptionOrNull() as? SyncApiException)?.retryAfterSeconds ?: 0) * MILLIS_PER_SECOND_LONG
                StreamRound(wait = refreshed == null, next = refreshed, retryAfterMillis = maxOf(retryAfter, refreshRetry))
            } else {
                StreamRound(wait = true, retryAfterMillis = retryAfter)
            }
        } catch (logged: Throwable) {
            // Reconnect after the backoff.
            Log.warn("Sync", logged) { "The sync event stream disconnected; reconnecting" }
            StreamRound(wait = true)
        }
    }
}

private const val MILLIS_PER_SECOND_LONG = 1_000L

/** The sign-in the stream was opened for is gone: the stream ends and connects again as the current one. */
private class StreamSignInChanged : Exception("The sign-in changed")
