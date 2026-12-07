package dev.shinsou.kmp.local

import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Wall-clock budgets are written for a quiet development machine. A shared CI runner (two slow, noisy cores, the suite running in
 * parallel) is several times slower for the same code, so on CI (`CI=true`, set by GitHub Actions) every budget and timeout is
 * [CI_FACTOR] times as long. Only time limits scale; no assertion about what the code produces does.
 */
internal object CiBudget {
    private const val CI_FACTOR = 4

    val onCi: Boolean = System.getenv("CI") == "true"

    fun millis(budget: Long): Long = if (onCi) budget * CI_FACTOR else budget

    /** The timeout of a `runTest` whose body does real work: the default is 60 s, which a slow runner can overrun. */
    val testTimeout: Duration = if (onCi) (60 * CI_FACTOR).seconds else 60.seconds
}
