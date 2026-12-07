package dev.shinsou.kmp.content.acquisition

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Stage S5 of docs/architecture/0011: the blocks of a chapter are made without a list of its paragraphs, and are exactly the
 * ones the list makes (block ids, and so reading positions, depend on them: the rules are frozen at version 1).
 */
class LargeBlockRangesTest {
    /** What [largeBlockRanges] was before: every paragraph listed, then merged. */
    private fun listed(text: String, cap: Int): List<TextRange> {
        val paragraphs = paragraphRanges(text) {}.ifEmpty { listOf(TextRange(0, 0)) }
        return if (paragraphs.size <= cap) paragraphs else mergedBlockRanges(paragraphs, emptyList(), cap)
    }

    private fun assertSame(text: String, cap: Int) {
        assertEquals(listed(text, cap), largeBlockRanges(text, cap) {}, "cap $cap of ${text.length} chars: ${text.take(60).replace("\n", "\\n")}")
    }

    @Test
    fun theEdgesAreTheSameAsTheListedParagraphs() {
        val texts = listOf(
            "", "\n", "\n\n\n", " \n \n", "a", "a\n", "\na", "a\nb", "a\n\nb", "a\n\n\nb\n", "  a \n\n \t \n b  ",
            "a\r\n\r\nb", "段落一\n\n段落二\n\n\n\n段落三", "x\n".repeat(50), "x\n\n".repeat(50), "\n".repeat(30) + "y" + "\n".repeat(30),
        )
        texts.forEach { text -> listOf(1, 2, 3, 5, 7, 36_000).forEach { cap -> assertSame(text, cap) } }
    }

    @Test
    fun randomTextsMergeTheSameAsTheListedParagraphs() {
        val random = Random(20261124)
        val pieces = listOf("a", "bb", "段落", " ", "\t", "\n", "\n", "\n\n", "😀", "\r")
        repeat(400) {
            val text = buildString { repeat(random.nextInt(0, 400)) { append(pieces[random.nextInt(pieces.size)]) } }
            listOf(1, 2, 3, 4, 8, 13, 50, 1000).forEach { cap -> assertSame(text, cap) }
        }
    }

    @Test
    fun everyCountOfParagraphsAgainstEveryCap() {
        (1..40).forEach { paragraphs ->
            val text = (0 until paragraphs).joinToString("\n\n") { "p$it" }
            (1..45).forEach { cap -> assertSame(text, cap) }
        }
    }

    @Test
    fun paragraphsAreVisitedInOrderWithoutAList() {
        val text = "a\nb\n\n\nc\n  \nd"
        val seen = ArrayList<TextRange>()
        forEachParagraph(text, {}) { start, end -> seen += TextRange(start, end) }
        assertEquals(paragraphRanges(text) {}, seen)
        assertEquals(listOf("a\nb", "c", "d"), seen.map { text.substring(it.start, it.end) })
    }
}
