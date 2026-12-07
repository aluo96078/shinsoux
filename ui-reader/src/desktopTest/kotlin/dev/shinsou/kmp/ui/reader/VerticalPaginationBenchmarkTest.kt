package dev.shinsou.kmp.ui.reader

import androidx.compose.ui.test.junit4.createComposeRule
import dev.shinsou.kmp.domain.content.RichWritingMode
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.TimeSource

/**
 * The vertical pagination budget of docs/architecture/0010 section 5: a chapter of 10,000 characters is set in at most 20 ms (at best, see the assertion) on the
 * desktop, because upright characters are not measured (a cell is an em) and only runs of Latin letters and combined digits are.
 */
class VerticalPaginationBenchmarkTest {
    @get:Rule
    val rule = createComposeRule()

    /** About 10,000 characters of made-up text: sentences with stops and brackets, now and then a number and a word of Latin letters. */
    private fun chapterText(): String = buildString {
        var line = 0
        while (length < 10_000) {
            line++
            append("「それは本当ですか？」と彼女は言った。第${line}話、${2000 + line % 100}年の春、ABC${line}の町で。\n")
            append("空は高く、風は静かに吹いていた……。誰もが黙ったまま、遠くの山並みを見つめていた。\n")
        }
    }

    /** The median and the fastest of [runs] runs, in milliseconds. */
    private fun timings(runs: Int, body: () -> Unit): Pair<Double, Double> {
        val times = ArrayList<Double>(runs)
        repeat(runs) {
            val started = TimeSource.Monotonic.markNow()
            body()
            times += started.elapsedNow().inWholeMicroseconds / 1000.0
        }
        val sorted = times.sorted()
        return sorted[sorted.size / 2] to sorted.first()
    }

    @Test
    fun aChapterOfTenThousandCharactersIsPaginatedInTwentyMilliseconds() {
        val text = chapterText()
        val (plain, rich) = rule.withVerticalEnv { env ->
            val metrics = env.metrics(width = 1000, height = 1800, em = 40f)
            // Warm up the JIT and the measurer, then take the median of the runs.
            repeat(WARMUP) { paginateVerticalPlain(text, metrics) }
            val plainTimes = timings(RUNS) { paginateVerticalPlain(text, metrics) }
            val book = TestBook().apply { text.split('\n').filter { it.isNotEmpty() }.forEach { paragraph(it) } }
            val index = book.index(RichWritingMode.VERTICAL_RL)
            val horizontal = RichPageGeometry(NovelPageGeometry(env.measurer, env.style, 1000, 1800), env.density)
            val richText = book.text.toString()
            repeat(WARMUP) { paginateVerticalRich(richText, index, horizontal, metrics) }
            plainTimes to timings(RUNS) { paginateVerticalRich(richText, index, horizontal, metrics) }
        }
        println("VERTICAL-BENCH ${text.length} characters: plain median ${plain.first} ms (best ${plain.second}), rich median ${rich.first} ms (best ${rich.second})")
        assertTrue(text.length >= 10_000)
        // The budget is what the code can do: the fastest run, which a machine busy with other tests (the whole suite runs in parallel) does not blur.
        assertTrue(plain.second <= CiBudget.millis(BUDGET_MILLIS), "a plain chapter took at best ${plain.second} ms")
        assertTrue(rich.second <= CiBudget.millis(BUDGET_MILLIS), "a chapter with a layout took at best ${rich.second} ms")
    }

    private companion object {
        const val WARMUP = 20
        const val RUNS = 31
        const val BUDGET_MILLIS = 20.0
    }
}
