package dev.shinsou.kmp.ui.work

import kotlin.concurrent.Volatile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Keeps a platform's hosting of the long local work (docs/architecture/0011 section 3.8, stage S8) in step with [LocalWorkTracker]: the
 * Android foreground service, the iOS background task. When a work has run for [startAfterMillis] [onStart] is called once for it
 * (a work that is over sooner never starts anything: a small import does not flash a notification); [onProgress] follows its state while
 * it runs, and [onStop] is called when it ends, whichever way. A second work after the first starts again.
 */
public class LocalWorkHosting(
    private val tracker: LocalWorkTracker,
    private val scope: CoroutineScope,
    private val startAfterMillis: Long = DEFAULT_START_AFTER_MILLIS,
    private val onStart: (LocalWorkState) -> Unit,
    private val onProgress: (LocalWorkState) -> Unit = {},
    private val onStop: () -> Unit,
) {
    @Volatile
    private var job: Job? = null

    /** Whether the hosting is started (between [onStart] and [onStop]). */
    @Volatile
    public var started: Boolean = false
        private set

    /** Begins watching. Calling it again does nothing. */
    public fun start() {
        if (job != null) return
        job = scope.launch {
            var activeId: Long? = null
            tracker.state.collect { state ->
                when {
                    state == null -> {
                        if (started) {
                            started = false
                            onStop()
                        }
                        activeId = null
                    }
                    activeId != state.id -> {
                        activeId = state.id
                        if (started) {
                            started = false
                            onStop()
                        }
                        launchStartFor(state.id)
                    }
                    started -> onProgress(state)
                }
            }
        }
    }

    private var pending: Job? = null

    private fun launchStartFor(id: Long) {
        pending?.cancel()
        pending = scope.launch {
            delay(startAfterMillis)
            val current = tracker.state.value
            if (current != null && current.id == id && !started) {
                started = true
                onStart(current)
            }
        }
    }

    /** Stops watching; what was started is stopped. */
    public fun close() {
        job?.cancel()
        job = null
        pending?.cancel()
        pending = null
        if (started) {
            started = false
            onStop()
        }
    }

    public companion object {
        /** A work shorter than this never shows a notification or takes a background task. */
        public const val DEFAULT_START_AFTER_MILLIS: Long = 1_000L
    }
}
