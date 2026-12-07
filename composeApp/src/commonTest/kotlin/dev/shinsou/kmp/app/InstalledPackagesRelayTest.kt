package dev.shinsou.kmp.app

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The list of installed packages is read again until it can be read (docs/architecture/0017 section 9.26). */
class InstalledPackagesRelayTest {
    private suspend fun until(limitMillis: Long = 5_000, condition: () -> Boolean) {
        var waited = 0L
        while (!condition() && waited < limitMillis) { delay(10); waited += 10 }
    }

    @Test
    fun aListThatCannotBeReadIsReadAgainAndDeliveredOnceItCan() = runBlocking<Unit> {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            var reads = 0
            val delivered = java.util.concurrent.CopyOnWriteArrayList<List<String>>()
            val relay = InstalledPackagesRelay(scope, { if (++reads <= 2) error("the package manager is not ready (injected)") else listOf("a", "b") }, { delivered += it }, listOf(10L, 20L))
            relay.changed() // the event, which is never repeated by the flow that reported it
            assertTrue(delivered.isEmpty())
            until { delivered.isNotEmpty() }
            assertEquals(listOf(listOf("a", "b")), delivered.toList())
            assertEquals(3, reads, "two failures and the read that worked; then it stops")
            delay(100)
            assertEquals(3, reads)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun aNewerEventTakesOverFromTheRetryThatWasWaiting() = runBlocking<Unit> {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            var failing = true
            val delivered = java.util.concurrent.CopyOnWriteArrayList<String>()
            var latest = "first"
            val relay = InstalledPackagesRelay(scope, { if (failing) error("not ready (injected)") else latest }, { delivered += it }, listOf(60_000L))
            relay.changed()
            failing = false
            latest = "second"
            relay.changed()
            assertEquals(listOf("second"), delivered.toList(), "the second event read at once; the retry that waited a minute is gone")
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun aRetryThatIsInAReadWhenANewerListComesDoesNotOverwriteIt() = runBlocking<Unit> {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val reads = java.util.concurrent.atomic.AtomicInteger()
            val oldFinished = java.util.concurrent.atomic.AtomicBoolean()
            val delivered = java.util.concurrent.CopyOnWriteArrayList<String>()
            val relay = InstalledPackagesRelay(
                scope,
                {
                    when (reads.incrementAndGet()) {
                        1 -> error("not ready (injected)")
                        2 -> { Thread.sleep(300); oldFinished.set(true); "old" } // a read that cannot be interrupted
                        else -> "new"
                    }
                },
                { delivered += it },
                listOf(10L),
            )
            relay.changed()
            until { reads.get() >= 2 }
            relay.changed() // the newer list arrives while the old retry is still reading
            assertTrue(oldFinished.get(), "the old retry was joined before the new list was read")
            assertEquals(listOf("new"), delivered.toList(), "the old read finished and was not delivered")
        } finally {
            scope.cancel()
        }
    }
}
