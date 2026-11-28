package dev.shinsou.kmp.ui.reader

import androidx.compose.ui.test.junit4.createComposeRule
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The glyph source experiment of docs/architecture/0010 section 3.12.3 on the desktop's fonts: the same made-up text set with the
 * presentation forms, with the font's `vert` feature, and with the marks moved and turned. With `R5_SHOTS_DIR` set the three pages
 * are written as one image to look at. The strategy the reader uses is [VERTICAL_PUNCTUATION_STRATEGY].
 */
class VerticalGlyphSpikeShotsTest {
    @get:Rule
    val rule = createComposeRule()

    private val sample = """
        「それは本当ですか？」と彼女は言った。「ええ、そうです……。でも、だれにも言わないでください！」
        第12話　2026年の春、ABCの町へ。住所は３丁目、電話はTEL 03-1234 です。すごい!?
        （注）『題名』〈副題〉【見出し】〔補足〕《書名》――ーゃゅょっ～〜。
    """.trimIndent()

    private val marks = "「あ、い。」（う）『え』……！？ー〜ゃ\n【見出し】《本》——"

    @Test
    fun theMarksLargeInTheThreeStrategies() {
        val strategies = VerticalPunctuationStrategy.entries
        rule.render(
            name = "spike-marks-large",
            em = 36f,
            compute = { env ->
                strategies.map { strategy ->
                    paginateVerticalPlain(marks, env.metrics(width = 200, height = 560, em = 36f, strategy = strategy))
                }
            },
            draw = { env, lists -> PagesRow(lists.map { it.first() }, env.style.copy(fontSize = androidx.compose.ui.unit.TextUnit(36f, androidx.compose.ui.unit.TextUnitType.Sp)), 200, env.density) },
        )
    }

    @Test
    fun theSameTextInTheThreeStrategies() {
        val strategies = VerticalPunctuationStrategy.entries
        val pages = rule.render(
            name = "spike-strategies",
            compute = { env ->
                strategies.map { strategy -> paginateVerticalPlain(sample, env.metrics(width = 330, height = 420, strategy = strategy)) }
            },
            draw = { env, lists -> PagesRow(lists.map { it.first() }, env.style, 330, env.density) },
        )
        // Every strategy puts every character on a page.
        pages.forEach { list ->
            assertTrue(list.isNotEmpty())
            assertEquals(0, list.first().sourceStartUtf16)
            assertEquals(sample.length, list.last().sourceEndUtf16)
        }
    }
}
