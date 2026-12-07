package dev.shinsou.kmp.files

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.coroutines.CoroutineContext

class TransactionLockTest {
    @Test
    fun aChangeCanReadAndWriteThroughTheLockItHolds() = runTest {
        val lock = TransactionLock()
        val result = lock.withLock {
            coroutineScope {
                // A coroutine the change starts is inside it too.
                launch { lock.withLock { yield() } }
                lock.withLock { "nested" }
            }
        }
        assertEquals("nested", result)
    }

    @Test
    fun noOtherWriterRunsBetweenAChangesReadAndItsWrite() = runTest {
        val lock = TransactionLock()
        val events = mutableListOf<String>()
        val read = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val change = launch {
            lock.withLock {
                events += "read"
                read.complete(Unit)
                resume.await()
                events += "write"
            }
        }
        read.await()
        val other = launch { lock.withLock { events += "other write" } }
        yield()
        resume.complete(Unit)
        change.join()
        other.join()
        assertEquals(listOf("read", "write", "other write"), events)
    }

    @Test
    fun aContextKeptPastItsReleaseWaitsLikeAnyOtherCaller() = runTest {
        val lock = TransactionLock()
        var kept: CoroutineContext? = null
        lock.withLock { kept = currentCoroutineContext().minusKey(Job) }
        val holding = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val holder = launch { lock.withLock { holding.complete(Unit); release.await() } }
        holding.await()
        var entered = false
        val reused = launch(kept!!) { lock.withLock { entered = true } }
        yield()
        assertFalse(entered, "the change that context came from has ended")
        release.complete(Unit)
        holder.join()
        reused.join()
        assertTrue(entered)
    }

    @Test
    fun aSectionThatReenteredEndsBeforeTheLockPassesOn() = runTest {
        val scope = this
        val lock = TransactionLock()
        val events = mutableListOf<String>()
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        var detached: Job? = null
        val first = launch {
            lock.withLock {
                // Not a child of the change: it may outlive it.
                detached = scope.launch(currentCoroutineContext().minusKey(Job)) {
                    lock.withLock {
                        entered.complete(Unit)
                        resume.await()
                        // Still inside it: it may nest until it ends.
                        lock.withLock { events += "detached write" }
                    }
                }
                entered.await()
                events += "first done"
            }
        }
        entered.await()
        val second = launch { lock.withLock { events += "second" } }
        repeat(3) { yield() }
        resume.complete(Unit)
        first.join()
        second.join()
        detached!!.join()
        assertEquals(listOf("first done", "detached write", "second"), events)
    }

    @Test
    fun anotherLockIsNotHeldByHoldingThisOne() = runTest {
        val first = TransactionLock()
        val second = TransactionLock()
        val events = mutableListOf<String>()
        val holding = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val holder = launch { second.withLock { holding.complete(Unit); release.await(); events += "second released" } }
        holding.await()
        val waiter = launch { first.withLock { second.withLock { events += "both" } } }
        yield()
        release.complete(Unit)
        holder.join()
        waiter.join()
        assertEquals(listOf("second released", "both"), events)
    }
}
