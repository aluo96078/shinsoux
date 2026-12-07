package dev.shinsou.kmp.ui.reader

/**
 * Wall-clock budgets are written for a quiet development machine. A shared CI runner (two slow, noisy cores, the suite running in
 * parallel) is several times slower for the same code, so on CI (`CI=true`, set by GitHub Actions) every budget is [CI_FACTOR]
 * times as long. Only time limits scale; no assertion about what the code produces does.
 */
internal object CiBudget {
    private const val CI_FACTOR = 4

    val onCi: Boolean = System.getenv("CI") == "true"

    fun millis(budget: Double): Double = if (onCi) budget * CI_FACTOR else budget
}
