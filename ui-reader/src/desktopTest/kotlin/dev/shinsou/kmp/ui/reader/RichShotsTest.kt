package dev.shinsou.kmp.ui.reader

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.createComposeRule
import dev.shinsou.kmp.domain.content.RichAlign
import dev.shinsou.kmp.domain.content.RichEmphasisStyle
import dev.shinsou.kmp.domain.content.RichPlacement
import dev.shinsou.kmp.domain.content.RichSpanKind
import dev.shinsou.kmp.domain.content.RichWritingMode
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Pictures of the rich text features for looking at (docs/architecture/0010 stages R5 and R5b), written to `$R5_SHOTS_DIR` when that
 * names a folder. They draw text made up for the purpose only. What they assert is that a page was made and drawn at all; what the
 * pages hold is the business of the other tests.
 */
class RichShotsTest {
    @get:Rule
    val rule = createComposeRule()

    private fun png(): ByteArray {
        val image = BufferedImage(48, 48, BufferedImage.TYPE_INT_ARGB)
        for (y in 0 until 48) for (x in 0 until 48) image.setRGB(x, y, if ((x / 6 + y / 6) % 2 == 0) 0xFFE0A040.toInt() else 0xFF40A0E0.toInt())
        return ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()
    }

    private fun content(book: TestBook, mode: RichWritingMode) =
        RichNovelContent(book.layout(mode), listOf("glyph-resource", "plate-resource")) { png() }

    private fun horizontalBook(): TestBook = TestBook().apply {
        heading("横書きの見出し", 2)
        val ruby = paragraph("漢字にふりがなが付き、傍点もあります。外字\uFFFCの絵も行の中にあり、注１や参照の連結もあります。", indent = 2)
        ruby(ruby + 0, ruby + 2, "かんじ")
        ruby(ruby + 7, ruby + 9, "ぼうてん")
        emphasis(ruby + 11, ruby + 14, RichEmphasisStyle.SESAME)
        val note = text.indexOf("注１")
        link(note, note + 2, offset = 0, note = true)
        val reference = text.indexOf("参照")
        link(reference, reference + 2, offset = 0)
        objects += dev.shinsou.kmp.domain.content.RichObject(
            text.indexOf("\uFFFC"), dev.shinsou.kmp.domain.content.RichObjectKind.IMAGE, 0, RichPlacement.INLINE, 48, 48, "glyph", heightInEm = true,
        )
        paragraph("表の前の段落です。")
        table(listOf(listOf("名前", "値", "備考"), listOf("甲", "一", "最初の行"), listOf("乙", "二", "次の行"), listOf("丙", "三", "最後の行")))
        paragraph("カードにする表：")
        table(List(4) { row -> List(9) { column -> if (row == 0) "見出し$column" else "内容$row-$column" } })
    }

    @Test
    fun horizontalRubyEmphasisPictureLinksAndTables() {
        val book = horizontalBook()
        val text = book.text.toString()
        val pages = rule.render(
            name = "r5-horizontal-rich",
            compute = { env ->
                val geometry = RichPageGeometry(NovelPageGeometry(env.measurer, env.style, 430, 640), env.density)
                paginateRichNovelContent(text, book.index(), geometry)
            },
            draw = { env, pages ->
                CompositionLocalProvider(LocalRichNovelContent provides content(book, RichWritingMode.HORIZONTAL)) {
                    PagesRow(pages.take(2), env.style, 430, env.density)
                }
            },
        )
        rule.waitUntil(CiBudget.millis(5_000.0).toLong()) { RichImageCaches.shared.count > 0 }
        rule.saveShot("r5-horizontal-rich")
        assertTrue(pages.isNotEmpty())
    }

    private fun verticalBook(): TestBook = TestBook().apply {
        heading("第一章　縦書き", 1)
        val first = paragraph("「それは本当ですか？」と彼女は言った。「ええ、そうです……。でも、だれにも言わないでください！」", indent = 2)
        val second = paragraph("漢字にふりがなが付き、傍点もあります。第12話、2026年の春、ABCの町へ。住所は３丁目。", indent = 2)
        ruby(second + 0, second + 2, "かんじ")
        emphasis(second + 14, second + 16, RichEmphasisStyle.DOT)
        tcy(second + 17, second + 19)
        link(second + 31, second + 33, offset = 0)
        paragraph("署名", align = RichAlign.END)
        rule()
        item("箇条書きの一つ目", ordered = false)
        item("二つ目の項目", ordered = true, number = 2)
        quote("引用の文です。ここは行頭が下がり、上に短い線があります。")
        paragraph(first.toString().let { TEST_JAPANESE })
        repeat(4) { paragraph(TEST_JAPANESE, indent = 2) }
        table(listOf(listOf("名前", "値"), listOf("甲", "一"), listOf("乙", "二")))
        paragraph("表のあとの縦書きです。")
        span(second + 0, second + 0, RichSpanKind.STRONG)
    }

    @Test
    fun verticalRichPagesWithRubyMarksCombinedDigitsAndATable() {
        val book = verticalBook()
        val text = book.text.toString()
        val pages = rule.render(
            name = "r5b-vertical-rich",
            em = 22f,
            compute = { env ->
                val horizontal = RichPageGeometry(NovelPageGeometry(env.measurer, env.style, 330, 560), env.density)
                paginateVerticalRich(text, book.index(RichWritingMode.VERTICAL_RL), horizontal, env.metrics(330, 560, em = 22f))
            },
            draw = { env, pages ->
                CompositionLocalProvider(LocalRichNovelContent provides content(book, RichWritingMode.VERTICAL_RL)) {
                    PagesRow(pages.take(4), env.style, 330, env.density)
                }
            },
        )
        assertTrue(pages.any { it is NovelVisualPage.Vertical })
    }

    @Test
    fun verticalTextFileAndAHangingMark() {
        val text = (1..6).joinToString("\n") { TEST_JAPANESE } + "\n" + "あ".repeat(9) + "」」。" + "い".repeat(8)
        val pages = rule.render(
            name = "r5b-vertical-plain",
            em = 22f,
            compute = { env -> paginateVerticalPlain(text, env.metrics(330, 560, em = 22f)) },
            draw = { env, pages -> PagesRow(pages.take(3), env.style, 330, env.density) },
        )
        assertTrue(pages.isNotEmpty())
    }

    @Test
    fun theTablePageOfAVerticalBook() {
        val book = verticalBook()
        val text = book.text.toString()
        val pages = rule.render(
            name = "r5b-vertical-table-page",
            em = 22f,
            compute = { env ->
                val horizontal = RichPageGeometry(NovelPageGeometry(env.measurer, env.style, 330, 560), env.density)
                paginateVerticalRich(text, book.index(RichWritingMode.VERTICAL_RL), horizontal, env.metrics(330, 560, em = 22f))
            },
            draw = { env, pages ->
                val tablePage = pages.first { it is NovelVisualPage.Rich && it.items.any { item -> item is RichPageItem.Table } }
                PagesRow(listOf(tablePage), env.style, 330, env.density)
            },
        )
        assertTrue(pages.any { it is NovelVisualPage.Rich })
    }
}
