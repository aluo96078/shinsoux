package dev.shinsou.kmp.ui.work

import dev.shinsou.kmp.contract.LocalWorkKind
import dev.shinsou.kmp.contract.LocalWorkPhase
import dev.shinsou.kmp.contract.LocalWorkProgress
import dev.shinsou.kmp.contract.LocalWorkReporter
import dev.shinsou.kmp.contract.LocalWorkReporterContext
import kotlin.concurrent.Volatile
import kotlin.time.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/**
 * What the screen, the notification and the platform see of the long local work that is running (docs/architecture/0011 section 3.8,
 * stage S8): an import of a large book, the maintenance of a book (re-splitting, reading as rich text, upgrading, going back to the EPUB
 * layout), the creation of a backup. At most one runs at a time.
 */
public data class LocalWorkState(
    /** Counts the works of this process: a screen that waits before it shows one tells them apart. */
    val id: Long,
    val kind: LocalWorkKind,
    /** The book or file the work is about; null for the backup of the whole library. */
    val name: String?,
    val progress: LocalWorkProgress,
    val startedAtEpochMillis: Long,
    /** False for work that must run to its end once begun (a restore commits as a whole). */
    val cancellable: Boolean,
    /** The user asked to stop it, and it has not yet. */
    val cancelRequested: Boolean = false,
)

/** How a work run through [LocalWorkTracker.run] ended, when it did not fail. */
public sealed interface LocalWorkResult<out T> {
    /** [resumedChapters] chapters of it were taken over from an earlier, unfinished import of the same file. */
    public data class Completed<out T>(val value: T, val resumedChapters: Int) : LocalWorkResult<T>

    /** The user cancelled it. What it had written stays as the design keeps it: a later import of the same file goes on from there. */
    public data object Cancelled : LocalWorkResult<Nothing>

    /** The system ended the time it may run in the background (Android 15's limit of a data-sync service). */
    public data object StoppedBySystem : LocalWorkResult<Nothing>
}

/**
 * The state of the long local work of the app. The screens run a work through [run], the work reports to its context
 * ([LocalWorkReporterContext]), and the screen, the Android service and the iOS host watch [state] and ask to [requestCancel].
 * One process has one tracker ([shared]); tests make their own.
 */
public class LocalWorkTracker(
    private val clock: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    private val mutableState = MutableStateFlow<LocalWorkState?>(null)

    /** The work that is running; null when there is none. */
    public val state: StateFlow<LocalWorkState?> = mutableState.asStateFlow()

    private val mutableFinished = MutableStateFlow(0L)

    /**
     * How many works have ended in this process, whichever way (done, cancelled, stopped, failed). A screen that shows what a work can
     * change (a book's menu, the notice that its text is missing) looks again when it changes.
     */
    public val finishedCount: StateFlow<Long> = mutableFinished.asStateFlow()

    @Volatile
    private var cancelWork: (() -> Unit)? = null

    @Volatile
    private var stoppedBySystem: Boolean = false

    private var counter: Long = 0L

    /** Whether a work is running: a screen does not start a second. */
    public val isRunning: Boolean get() = mutableState.value != null

    /**
     * Asks the running work to stop; false when there is none, or when it cannot be stopped. The work stops where it next checks for
     * cancellation (every chunk of a file), and what it staged is cleaned up as a cancelled work is.
     */
    public fun requestCancel(): Boolean {
        // Atomic against the work's point of no return: either the cancel is recorded first (and the work refuses to enter it), or the
        // work entered it first (and the cancel is refused).
        var recorded = false
        while (!recorded) {
            val current = mutableState.value
            if (current == null || !current.cancellable) return false
            recorded = mutableState.compareAndSet(current, current.copy(cancelRequested = true))
        }
        cancelWork?.invoke()
        return true
    }

    /**
     * Stops the running work because the system will not let it run on (Android calls a data-sync service back when its time is up):
     * [run] then returns [LocalWorkResult.StoppedBySystem], so the screen can say it will go on where it stopped.
     */
    public fun requestStopBySystem(): Boolean {
        if (mutableState.value?.cancellable != true) return false
        stoppedBySystem = true
        return requestCancel()
    }

    /**
     * Runs [block] as a long work of [kind] (about [name]) and makes it the one [state] shows. [block] reports to the reporter of its
     * context; a failure is thrown as it is. A user cancel (or the system's) ends the work with a result instead of an exception, and
     * what [block] did not finish is left to the design of what it cancels (nothing is kept in the library, the written chapters wait
     * for the same file). The caller's own cancellation is an exception, as always.
     */
    // A cancel the caller did not ask for is the result; the caller's own is rethrown (checked below).
    @Suppress("SuspendFunSwallowedCancellation")
    public suspend fun <T> run(
        kind: LocalWorkKind,
        name: String?,
        cancellable: Boolean = true,
        block: suspend () -> T,
    ): LocalWorkResult<T> {
        check(mutableState.value == null) { "Another long work is running" }
        stoppedBySystem = false
        val id = ++counter
        mutableState.value = LocalWorkState(
            id = id,
            kind = kind,
            name = name,
            progress = LocalWorkProgress(LocalWorkPhase.PREPARING),
            startedAtEpochMillis = clock(),
            cancellable = cancellable,
        )
        val reporter = object : LocalWorkReporter {
            override fun report(progress: LocalWorkProgress) {
                mutableState.update { current -> if (current?.id == id) current.copy(progress = progress) else current }
            }

            override fun enterPointOfNoReturn(): Boolean {
                while (true) {
                    val current = mutableState.value
                    // Another work's (or none): nothing to refuse. A cancel recorded first refuses; otherwise the cancel is turned off.
                    val answer = when {
                        current == null || current.id != id -> true
                        current.cancelRequested -> false
                        mutableState.compareAndSet(current, current.copy(cancellable = false)) -> true
                        else -> continue
                    }
                    return answer
                }
            }
        }
        try {
            return coroutineScope {
                val work: Deferred<T> = async(start = CoroutineStart.UNDISPATCHED) {
                    withContext(LocalWorkReporterContext(reporter)) { block() }
                }
                cancelWork = { work.cancel(CancellationException("Cancelled by the user")) }
                try {
                    val value = work.await()
                    LocalWorkResult.Completed(value, mutableState.value?.progress?.resumedChapters ?: 0)
                } catch (cancelled: CancellationException) {
                    // Cancelled from outside (the screen went away): an exception, as always. Cancelled by [requestCancel]: a result.
                    if (!currentCoroutineContext().isActive) throw cancelled
                    if (stoppedBySystem) LocalWorkResult.StoppedBySystem else LocalWorkResult.Cancelled
                }
            }
        } finally {
            cancelWork = null
            mutableState.value = null
            mutableFinished.update { it + 1 }
        }
    }

    /**
     * [run] for a work whose caller wants its value and treats the user's cancel as its own cancellation (a backup the user stops is not made):
     * the work is shown as a long work, unless another one is running (then it just runs, unshown). Throws [CancellationException] on a cancel.
     */
    public suspend fun <T> runUnlessBusy(
        kind: LocalWorkKind,
        name: String?,
        cancellable: Boolean = true,
        block: suspend () -> T,
    ): T {
        if (isRunning) return block()
        return when (val result = run(kind, name, cancellable, block)) {
            is LocalWorkResult.Completed -> result.value
            LocalWorkResult.Cancelled -> throw CancellationException("Cancelled by the user")
            LocalWorkResult.StoppedBySystem -> throw CancellationException("Stopped by the system")
        }
    }

    public companion object {
        /** The tracker of the app. */
        public val shared: LocalWorkTracker = LocalWorkTracker()
    }
}
