package dev.shinsou.kmp.ui.reader

import dev.shinsou.kmp.domain.content.RichBlock
import dev.shinsou.kmp.domain.content.RichBlockKind
import dev.shinsou.kmp.domain.content.RichMark
import dev.shinsou.kmp.domain.content.RichMarkKind
import dev.shinsou.kmp.domain.content.RichObject
import dev.shinsou.kmp.domain.content.RichSpan
import dev.shinsou.kmp.domain.content.RichSpanKind
import dev.shinsou.kmp.domain.content.RichTextLayout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What the reader finds in a layout, and what it does with the object characters of a rich text (docs/architecture/0010 section 3.5 to 3.6). */
class RichNovelContentTest {
    private val layout = RichTextLayout(
        textUtf16Length = 40,
        textSha256 = "0".repeat(64),
        blocks = listOf(RichBlock(0, 5), RichBlock(6, 7, RichBlockKind.OBJECT), RichBlock(8, 20), RichBlock(21, 30)),
        spans = listOf(
            RichSpan(8, 12, RichSpanKind.STRONG),
            RichSpan(9, 10, RichSpanKind.EMPHASIS),
            RichSpan(22, 25, RichSpanKind.UNDERLINE),
        ),
        objects = listOf(RichObject(6)),
        marks = listOf(RichMark(21, RichMarkKind.PAGE_BREAK), RichMark(8, RichMarkKind.RULE)),
    )

    @Test
    fun theIndexFindsTheSpansOfEachBlockTheObjectsAndTheMarksInOrder() {
        val index = RichLayoutIndex(layout)
        assertEquals(emptyList(), index.spansOf(0).toList())
        assertEquals(listOf(0, 1), index.spansOf(2).toList())
        assertEquals(listOf(2), index.spansOf(3).toList())
        assertNotNull(index.objectAt(6))
        assertNull(index.objectAt(7))
        assertEquals(listOf(8, 21), index.marks.map { it.offset })
        // The block that holds an offset, or the next one when it lies between blocks.
        assertEquals(0, index.firstBlockEndingAfter(0))
        assertEquals(0, index.firstBlockEndingAfter(4))
        assertEquals(1, index.firstBlockEndingAfter(5))
        assertEquals(2, index.firstBlockEndingAfter(7))
        assertEquals(4, index.firstBlockEndingAfter(30))
        assertEquals(1, index.firstMarkAtOrAfter(9))
        assertEquals(0, index.firstMarkAtOrAfter(0))
        assertEquals(2, index.firstMarkAtOrAfter(22))
    }

    @Test
    fun aHeadingIsLargerByItsLevelAndItsOwnStyleAndAListHasItsMarker() {
        assertEquals(1.6f, richBlockScale(RichBlock(0, 1, RichBlockKind.HEADING, level = 1)))
        assertEquals(1.0f, richBlockScale(RichBlock(0, 1, RichBlockKind.HEADING, level = 6)))
        assertEquals(1.5f * 1.4f, richBlockScale(RichBlock(0, 1, RichBlockKind.HEADING, level = 2, fontScaleSteps = 30)), 0.0001f)
        assertEquals(0.8f, richBlockScale(RichBlock(0, 1, fontScaleSteps = 16)), 0.0001f)
        assertEquals("12.", richListMarker(RichBlock(0, 1, RichBlockKind.LIST_ITEM, level = 1, ordered = true, number = 12)))
        assertEquals(listOf("•", "◦", "▪"), (1..3).map { richListMarker(RichBlock(0, 1, RichBlockKind.LIST_ITEM, level = it)) })
        // Spacing: a heading has at least a heading's room, a paragraph what its style says.
        assertEquals(1f, richSpaceBeforeEm(RichBlock(0, 1, RichBlockKind.HEADING, level = 2)))
        assertEquals(2f, richSpaceBeforeEm(RichBlock(0, 1, RichBlockKind.HEADING, level = 2, spaceBeforeSteps = 4)))
        assertEquals(0f, richSpaceBeforeEm(RichBlock(0, 1)))
        assertEquals(1.5f, richSpaceAfterEm(RichBlock(0, 1, spaceAfterSteps = 3)))
        assertEquals(3f, richIndentEm(RichBlock(0, 1, RichBlockKind.QUOTE, level = 2)))
        assertEquals(0f, richIndentEm(RichBlock(0, 1)))
    }

    @Test
    fun aPictureOfARichTextIsNotTranslatedAndItsCharacterShowsAsAMarkWherePlainTextIsShown() {
        assertTrue(novelLineIsNotTranslated("￼"))
        assertTrue(novelLineIsNotTranslated(" ￼ "))
        assertTrue(novelLineIsNotTranslated("![alt](https://example.com/a.png)"))
        assertFalse(novelLineIsNotTranslated("text ￼ text"))
        assertFalse(novelLineIsNotTranslated("plain"))

        val display = sanitizeNovelDisplayText("a\n￼\nb")
        assertEquals("a\n〔圖〕\nb", display.value)
        // The offsets lead back to the character in the source, and past the text to its end.
        assertEquals(2, display.sourceOffsets[2])
        assertEquals(2, display.sourceOffsets[4])
        assertEquals(3, display.sourceOffsets[5])
        assertEquals(5, display.sourceOffsets.last())
    }
}
