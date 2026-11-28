package dev.shinsou.kmp.ui.reader

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.File
import javax.imageio.ImageIO

/** What the vertical tests are set up with: the desktop's real text measuring, a reader style and a density. */
internal class VerticalTestEnv(val measurer: TextMeasurer, val density: Density, val style: TextStyle) {
    fun metrics(
        width: Int = 600,
        height: Int = 800,
        em: Float = 20f,
        lineHeight: Float = 1.7f,
        strategy: VerticalPunctuationStrategy = VerticalPunctuationStrategy.PRESENTATION_FORMS,
    ): VerticalMetrics = verticalMetricsOf(
        measurer = measurer,
        textStyle = style,
        emPx = em * density.density,
        lineHeightMultiplier = lineHeight,
        widthPx = width,
        heightPx = height,
        density = density,
        strategy = strategy,
    )
}

/** Runs [body] once in a composition with the environment, and returns what it makes. */
internal fun <T> ComposeContentTestRule.withVerticalEnv(density: Float = 1f, em: Float = 20f, body: (VerticalTestEnv) -> T): T {
    var result: T? = null
    setContent {
        val measurer = rememberTextMeasurer()
        val d = Density(density, LocalDensity.current.fontScale)
        val style = TextStyle(fontSize = (em).sp, lineHeight = (em * 1.7f).sp, color = NOVEL_READER_TEXT)
        result = remember { body(VerticalTestEnv(measurer, d, style)) }
    }
    waitForIdle()
    @Suppress("UNCHECKED_CAST")
    return result as T
}

/**
 * Computes something in a composition with the environment, draws it on the reader's background, and, when `R5_SHOTS_DIR` names a
 * folder, writes what is on screen to `$R5_SHOTS_DIR/[name].png` (the images are for looking at, not part of what a test asserts).
 * Only text made up for the purpose is ever drawn.
 */
internal fun <T> ComposeContentTestRule.render(
    name: String?,
    density: Float = 1f,
    em: Float = 20f,
    compute: (VerticalTestEnv) -> T,
    draw: @Composable (VerticalTestEnv, T) -> Unit,
): T {
    var result: T? = null
    setContent {
        val measurer = rememberTextMeasurer()
        val d = Density(density, LocalDensity.current.fontScale)
        val style = TextStyle(fontSize = em.sp, lineHeight = (em * 1.7f).sp, color = NOVEL_READER_TEXT)
        val env = remember { VerticalTestEnv(measurer, d, style) }
        val computed = remember { compute(env).also { result = it } }
        Box(Modifier.background(NOVEL_READER_BACKGROUND)) { draw(env, computed) }
    }
    waitForIdle()
    if (name != null) saveShot(name)
    @Suppress("UNCHECKED_CAST")
    return result as T
}

/** Writes what is on screen to `$R5_SHOTS_DIR/[name].png` when that variable names a folder. */
internal fun ComposeContentTestRule.saveShot(name: String) {
    val directory = System.getenv("R5_SHOTS_DIR")?.takeIf { it.isNotBlank() } ?: return
    File(directory).mkdirs()
    ImageIO.write(onRoot().captureToImage().toAwtImage(), "png", File(directory, "$name.png"))
}

/** Pages side by side, a gap between, as one picture. */
@Composable
internal fun PagesRow(pages: List<NovelVisualPage>, style: TextStyle, columnWidth: Int, density: Density) {
    Row {
        pages.forEachIndexed { position, page ->
            if (position > 0) Spacer(Modifier.width(16.dp))
            Column {
                when (page) {
                    is NovelVisualPage.Vertical -> VerticalNovelPage(page, style)
                    is NovelVisualPage.Rich -> CompositionLocalProvider(LocalDensity provides density) {
                        RichNovelPage(page, with(density) { columnWidth.toDp() })
                    }
                    else -> Unit
                }
            }
        }
    }
}
