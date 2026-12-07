package dev.shinsou.kmp.files

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * The lock a [TransactionalKeyValueStore.exclusive] holds, shared by every store on the same state
 * in this process. Every single read or write takes it too, so no store's write can fall between
 * another's read and write. Reentrant for the coroutine holding it and the coroutines it starts,
 * so an exclusive change can read and write through the store; those coroutines may then run at
 * once, so a store still serialises each single read or write by itself.
 *
 * Reentry is decided by a hold that each acquisition creates, not by the lock being named in the
 * context. When its block ends, the holder passes the lock on only once no section that reentered
 * through its hold is still running (one may still nest until then), and none enters after that:
 * a context kept past the release (stored, or a coroutine the change started that outlives it)
 * waits for the lock like any other caller. So a section that reentered must never wait for its
 * holder to end: that would wait forever.
 */
public class TransactionLock {
    private val mutex = Mutex()

    public suspend fun <T> withLock(block: suspend () -> T): T {
        val held = currentCoroutineContext()[Held]?.holds.orEmpty()
        val hold = held.firstOrNull { it.lock === this }
        if (hold != null && hold.enter()) {
            try {
                return block()
            } finally {
                withContext(NonCancellable) { hold.exit() }
            }
        }
        return mutex.withLock {
            val own = Hold(this)
            try {
                withContext(Held(held.filterNot { it.lock === this } + own)) { block() }
            } finally {
                withContext(NonCancellable) { own.release() }
            }
        }
    }

    /** One acquisition of [lock]: counts the sections running through it. */
    private class Hold(val lock: TransactionLock) {
        private val state = Mutex()
        private var active = true
        private var entered = 0
        private var drained: CompletableDeferred<Unit>? = null

        /** Whether a section may reenter: until [release] has seen every section end. */
        suspend fun enter(): Boolean = state.withLock {
            if (active) entered++
            active
        }

        suspend fun exit(): Unit = state.withLock {
            entered--
            val draining = drained
            if (entered == 0 && draining != null) {
                active = false
                draining.complete(Unit)
            }
        }

        /** Ends the hold once no section runs through it; sections may still nest until then. */
        suspend fun release() {
            val wait = state.withLock {
                if (entered == 0) {
                    active = false
                    null
                } else {
                    CompletableDeferred<Unit>().also { drained = it }
                }
            }
            wait?.await()
        }
    }

    /** The holds of the current coroutine; inherited by the coroutines it starts. */
    private class Held(val holds: List<Hold>) : AbstractCoroutineContextElement(Held) {
        companion object Key : CoroutineContext.Key<Held>
    }
}
