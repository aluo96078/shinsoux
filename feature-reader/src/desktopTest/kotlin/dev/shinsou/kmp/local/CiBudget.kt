package dev.shinsou.kmp.local

import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Wall-clock budgets are written for a quiet development machine. A shared CI runner (two slow, noisy cores, the suite running in
 * parallel) is several times slower for the same code, so on CI (`CI=true`, set by GitHub Actions) every budget and timeout is
 * [CI_FACTOR] times as long. Only time limits scale; no assertion about what the code produces does.
 */
internal object CiBudget {
    private const val CI_FACTOR = 4

    /** The heaviest imports take some 20 s on a workstation and well over four minutes on a Windows runner. */
    private const val CI_TEST_TIMEOUT_MINUTES = 10

    val onCi: Boolean = System.getenv("CI") == "true"

    fun millis(budget: Long): Long = if (onCi) budget * CI_FACTOR else budget

    /** The timeout of a `runTest` whose body does real work: the default is 60 s, which a slow runner can overrun. */
    val testTimeout: Duration = if (onCi) CI_TEST_TIMEOUT_MINUTES.minutes else 60.seconds

    /**
     * Starts a watchdog over one slow piece of a test: when it has not been closed after [afterMillis] (scaled on CI) it prints the stacks of
     * every thread to stderr, once, so a timeout that CI reports as "the test body did not run to completion" tells where the code was
     * (a loop, a file operation, a lock) and how long the import had been running. When it ends after [afterMillis] it says so as well.
     */
    fun watch(label: String, afterMillis: Long = 60_000L): AutoCloseable {
        val started = System.nanoTime()
        val limit = millis(afterMillis)
        val done = java.util.concurrent.atomic.AtomicBoolean(false)
        val thread = Thread {
            try {
                Thread.sleep(limit)
            } catch (_: InterruptedException) {
                return@Thread
            }
            if (!done.get()) {
                val dump = Thread.getAllStackTraces().entries.joinToString("\n") { (thread, stack) ->
                    "  ${thread.name} (${thread.state})\n" + stack.take(WATCH_STACK_FRAMES).joinToString("\n") { "      at $it" }
                }
                System.err.println("WATCHDOG: '$label' has run for ${limit / 1000} s; threads:\n$dump")
            }
        }.apply { isDaemon = true; name = "ci-watchdog" }
        thread.start()
        return AutoCloseable {
            done.set(true)
            thread.interrupt()
            val seconds = (System.nanoTime() - started) / 1_000_000_000L
            if (seconds * 1000 >= limit) System.err.println("WATCHDOG: '$label' took $seconds s")
        }
    }

    private const val WATCH_STACK_FRAMES = 40
}
