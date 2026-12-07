package dev.shinsou.kmp.plugin.network

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SyncHostResolverDesktopTest {
    @Test
    fun anIpv4OnlyStackIsNotTrustedToHaveShownEveryAnswer() = runBlocking<Unit> {
        val resolver = desktopSyncHostResolver(ipv4OnlyStack = { true })
        assertFailsWith<IllegalStateException> { resolver.resolve("localhost") }
    }

    @Test
    fun aLiteralComesBackAsItself() = runBlocking<Unit> {
        val resolver = desktopSyncHostResolver(ipv4OnlyStack = { false })
        assertTrue("127.0.0.1" in resolver.resolve("127.0.0.1"))
    }

    @Test
    fun lookupsThatNeverAnswerHoldNoMoreThanFourThreadsAndNothingElseWaitsBehindThem() = runBlocking<Unit> {
        val release = CountDownLatch(1)
        val threads = ConcurrentHashMap.newKeySet<String>()
        val names = ConcurrentHashMap.newKeySet<String>()
        val resolver = desktopSyncHostResolver(ipv4OnlyStack = { false }, lookup = { _ ->
            threads += Thread.currentThread().id.toString()
            names += Thread.currentThread().name
            release.await(30, TimeUnit.SECONDS)
            emptyList()
        })
        val scope = CoroutineScope(Dispatchers.Default)
        try {
            val stuck = (1..40).map { n -> scope.async { runCatching { resolver.resolve("stuck$n.example.org") } } }
            Thread.sleep(300)
            // The shared pools are free: work on them is done at once while forty names wait on four threads.
            assertEquals(7, withTimeout(2_000) { withContext(Dispatchers.IO) { 3 + 4 } })
            assertEquals(9, withTimeout(2_000) { withContext(Dispatchers.Default) { 4 + 5 } })
            assertTrue(threads.size <= SYNC_LOOKUP_THREADS, "only the lookup threads of its own were used: $threads")
            assertTrue(names.all { it.startsWith("sync-dns") }, "only the threads of its own: $names")
            assertTrue(stuck.size == 40)
        } finally {
            release.countDown()
        }
    }
}
