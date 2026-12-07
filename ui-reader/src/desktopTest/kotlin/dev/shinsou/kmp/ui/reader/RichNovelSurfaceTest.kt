package dev.shinsou.kmp.ui.reader

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import dev.shinsou.kmp.domain.content.BlobRef
import dev.shinsou.kmp.domain.content.ContentRepresentation
import dev.shinsou.kmp.domain.content.PlainTextNavigation
import dev.shinsou.kmp.domain.content.ResourceRef
import dev.shinsou.kmp.domain.content.RichBlock
import dev.shinsou.kmp.domain.content.RichBlockKind
import dev.shinsou.kmp.domain.content.RichObject
import dev.shinsou.kmp.domain.content.RichPlacement
import dev.shinsou.kmp.domain.content.RichTextLayout
import dev.shinsou.kmp.domain.content.TextBlock
import dev.shinsou.kmp.domain.model.PublicationKey
import dev.shinsou.kmp.domain.model.ReaderSettings
import dev.shinsou.kmp.domain.model.ReadingLocator
import dev.shinsou.kmp.domain.model.ReadingMode
import dev.shinsou.kmp.domain.model.ReadingScope
import dev.shinsou.kmp.domain.model.UnitKey
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The reader's surface showing a chapter with a layout, end to end on the desktop (docs/architecture/0010 stage R4): its pages are laid
 * out from the layout, a jump to a picture finds it, and the picture is read through the loader and decoded into the cache.
 */
class RichNovelSurfaceTest {
    @get:Rule
    val rule = createComposeRule()

    private val prose = "他走在回家的路上，想著今天發生的事情，心裡有些不安，卻又說不出為什麼。"
    private var requestedOffset by mutableStateOf<Int?>(null)
    private var requestSerial by mutableStateOf(0L)
    private var lastReported by mutableStateOf<Int?>(null)
    private val loaded = ArrayList<Int>()

    private class Chapter(val text: String, val layout: RichTextLayout, val plateOffset: Int)

    private fun chapter(): Chapter {
        val text = StringBuilder()
        val blocks = ArrayList<RichBlock>()
        fun line(content: String, block: (Int, Int) -> RichBlock): Int {
            val start = text.length
            text.append(content).append('\n')
            blocks += block(start, start + content.length)
            return start
        }
        line("第一章") { s, e -> RichBlock(s, e, RichBlockKind.HEADING, level = 1) }
        repeat(12) { line(prose.repeat(4)) { s, e -> RichBlock(s, e) } }
        val plate = line("￼") { s, e -> RichBlock(s, e, RichBlockKind.OBJECT) }
        repeat(12) { line(prose.repeat(4)) { s, e -> RichBlock(s, e) } }
        val layout = RichTextLayout(
            textUtf16Length = text.length,
            textSha256 = "0".repeat(64),
            blocks = blocks,
            objects = listOf(RichObject(plate, imageIndex = 0, placement = RichPlacement.PAGE, widthPx = 400, heightPx = 600, alt = "plate")),
        )
        return Chapter(text.toString(), layout, plate)
    }

    private fun png(width: Int, height: Int): ByteArray {
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        for (y in 0 until height) for (x in 0 until width) image.setRGB(x, y, if ((x / 20 + y / 20) % 2 == 0) 0xCC3333 else 0x3333CC)
        return ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()
    }

    private fun show(chapter: Chapter, mode: ReadingMode, content: RichNovelContent?) {
        val navigation = PlainTextNavigation(scope(), representation(chapter.text), chapter.text)
        rule.setContent {
            NovelReaderSurface(
                canonicalText = chapter.text,
                navigation = navigation,
                initialLocator = navigation.locatorForOffset(0),
                settings = ReaderSettings(readingMode = mode),
                initialVisualPageIndex = null,
                initialVisualPageCount = null,
                requestedPageIndex = null,
                pageRequestSerial = 0L,
                requestedOffsetUtf16 = requestedOffset,
                offsetRequestSerial = requestSerial,
                onPageChanged = { _, _ -> },
                onLocatorChanged = { locator, _, _ -> lastReported = (locator as ReadingLocator.Text).offset },
                onTapAction = {},
                rich = content,
                modifier = Modifier.size(900.dp, 800.dp),
            )
        }
    }

    private fun contentOf(chapter: Chapter) = RichNovelContent(chapter.layout, listOf("plate-resource")) { index ->
        loaded += index
        png(400, 600)
    }

    private fun jumpToThePlateAndSeeItDecoded(mode: ReadingMode) {
        RichImageCaches.shared.clear()
        loaded.clear()
        lastReported = null
        requestedOffset = null
        requestSerial = 0L
        val chapter = chapter()
        show(chapter, mode, contentOf(chapter))
        rule.waitForIdle()
        rule.runOnIdle {
            requestedOffset = chapter.plateOffset
            requestSerial = 1L
        }
        // The page holding the plate is the one reported, and its picture is read once and decoded into the cache.
        rule.waitUntil(CiBudget.millis(20_000.0).toLong()) { lastReported == chapter.plateOffset || lastReported == chapter.plateOffset + 1 }
        rule.waitUntil(CiBudget.millis(20_000.0).toLong()) { RichImageCaches.shared.count > 0 }
        assertEquals(listOf(0), loaded.distinct())
        // One decoded picture, kept for the size the page shows it at (the plate fills the page: 712 px high here).
        assertEquals(1, RichImageCaches.shared.count)
        assertTrue(RichImageCaches.shared[RichImageKey("plate-resource", richImageDecodeEdge(712))] != null)
    }

    @Test
    fun aPlateIsFoundByAJumpAndItsPictureIsDecodedWhenPaged() = jumpToThePlateAndSeeItDecoded(ReadingMode.PAGER_LTR)

    @Test
    fun aPlateIsFoundByAJumpAndItsPictureIsDecodedWhenContinuous() = jumpToThePlateAndSeeItDecoded(ReadingMode.WEBTOON)

    @Test
    fun aChapterWithoutALayoutIsShownAsPlainText() {
        RichImageCaches.shared.clear()
        lastReported = null
        val chapter = chapter()
        show(chapter, ReadingMode.PAGER_LTR, content = null)
        rule.waitForIdle()
        rule.runOnIdle {
            requestedOffset = chapter.plateOffset
            requestSerial = 1L
        }
        rule.waitUntil(CiBudget.millis(20_000.0).toLong()) { lastReported != null }
        rule.waitForIdle()
        assertEquals(0, RichImageCaches.shared.count)
        assertTrue(loaded.isEmpty())
    }

    private fun representation(text: String) = ContentRepresentation.PlainText(
        representationId = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
        resource = ResourceRef(
            "text-body",
            BlobRef(
                blobId = "33333333-3333-4333-8333-333333333333",
                schemaVersion = BlobRef.CURRENT_SCHEMA_VERSION,
                digestAlgorithm = BlobRef.SHA_256,
                plaintextDigest = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
                byteSize = 0,
                mediaType = "text/plain",
            ),
        ),
        canonicalUtf16Length = text.length,
        blocks = listOf(TextBlock("whole", 0, text.length)),
    )

    private fun scope(): ReadingScope {
        val publication = PublicationKey("88888888-8888-4888-8888-888888888888")
        return ReadingScope(
            schemaVersion = ReadingScope.CURRENT_SCHEMA_VERSION,
            publicationId = publication,
            acquisitionId = "99999999-9999-4999-8999-999999999999",
            unitId = UnitKey(publication, "dddddddd-dddd-4ddd-8ddd-dddddddddddd"),
            contentRevision = 7,
        )
    }
}
