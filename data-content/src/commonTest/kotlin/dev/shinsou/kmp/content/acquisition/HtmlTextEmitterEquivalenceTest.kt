package dev.shinsou.kmp.content.acquisition

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * docs/architecture/0012, problem 5: the emitter that judges a line by scanning it (no array as long as the line) writes exactly the text,
 * the insertions and the lines the one that made an array of each did ([ReferenceHtmlTextEmitter]), for random text, spaces, inserted
 * words and breaks; and what it hands to its spill, put together, is the text.
 */
class HtmlTextEmitterEquivalenceTest {
    private class RecordedLine(val start: Int, val content: String, val map: List<Int>, val insertedOnly: Boolean)

    private class Reference : ReferenceLineListener {
        val lines = ArrayList<Any>()

        override fun lineWritten(start: Int, content: String, indexMap: IntArray, insertedOnly: Boolean) {
            lines += RecordedLine(start, content, indexMap.toList(), insertedOnly)
        }

        override fun lineDropped(bufferLength: Int, offset: Int) {
            lines += "dropped $bufferLength at $offset"
        }
    }

    private class Subject : EmittedLineListener {
        lateinit var emitter: HtmlTextEmitter
        val spilled = StringBuilder()
        val lines = ArrayList<Any>()
        val significant = ArrayList<Int>()
        val onlyObject = ArrayList<Boolean>()

        override fun lineWritten(start: Int, map: LineMap, insertedOnly: Boolean, onlyObjectCharacter: Boolean, significantChars: Int) {
            // The text is read back from what was written: the spill has it up to the last piece, the emitter after that.
            val written = spilled.toString() + emitter.finish()
            lines += RecordedLine(start, written.substring(start, start + map.length), (0..map.bufferLength).map(map::at), insertedOnly)
            significant += significantChars
            onlyObject += onlyObjectCharacter
        }

        override fun lineDropped(bufferLength: Int, offset: Int) {
            lines += "dropped $bufferLength at $offset"
        }
    }

    private val pieces = listOf(
        "a", "bc", "x", " ", "  ", "\t", "\n", "\r", " ", "　", " ", "word ", " word", "日本語", "￼", "\u0001", "\u0085", "&", ";",
    )
    private val inserted = listOf("<Tag a>", "<", ">", " ", "  x ", "￼", "t ")

    private fun runRandom(seed: Int, steps: Int, spillInTiny: Boolean) {
        val random = Random(seed)
        val reference = Reference()
        val old = ReferenceHtmlTextEmitter(Int.MAX_VALUE, reference)
        val subject = Subject()
        val fresh = HtmlTextEmitter(Int.MAX_VALUE, subject, if (spillInTiny) { chunk -> subject.spilled.append(chunk) } else null, spillChars = 5)
        subject.emitter = fresh
        val ops = ArrayList<String>()
        repeat(steps) {
            when (random.nextInt(10)) {
                0, 1, 2, 3 -> {
                    val text = buildString { repeat(random.nextInt(1, 6)) { append(pieces.random(random)) } }
                    val preformatted = random.nextInt(4) == 0
                    ops += "text(${text.replace("\n", "\\n").replace("\u00A0", "~")},$preformatted)"
                    old.text(text, preformatted)
                    fresh.text(text, preformatted)
                }
                4, 5 -> {
                    val text = inserted.random(random)
                    ops += "insert($text)"
                    old.insertInline(text)
                    fresh.insertInline(text)
                }
                6 -> {
                    ops += "break"
                    old.breakLine()
                    fresh.breakLine()
                }
                7 -> {
                    ops += "blank"
                    old.blankLine()
                    fresh.blankLine()
                }
                8 -> {
                    ops += "end"
                    old.endDocument()
                    fresh.endDocument()
                }
                else -> {
                    val text = pieces.random(random)
                    ops += "text(${text.replace("\n", "\\n").replace("\u00A0", "~")},false)"
                    old.text(text, false)
                    fresh.text(text, false)
                }
            }
        }
        old.endDocument()
        fresh.endDocument()
        val text = subject.spilled.toString() + fresh.finish()
        assertEquals(old.finish(), text, "seed $seed")
        assertEquals(old.insertions, fresh.insertions, "seed $seed ops=$ops text=${text.replace("\n", "|").replace("\u00A0", "~")}")
        assertEquals(old.length, fresh.length, "seed $seed")
        assertEquals(reference.lines.size, subject.lines.size, "seed $seed")
        reference.lines.zip(subject.lines).forEachIndexed { index, (expected, actual) ->
            if (expected is RecordedLine) {
                val got = actual as RecordedLine
                assertEquals(expected.start, got.start, "seed $seed line $index")
                assertEquals(expected.content, got.content, "seed $seed line $index")
                assertEquals(expected.map, got.map, "seed $seed line $index")
                assertEquals(expected.insertedOnly, got.insertedOnly, "seed $seed line $index")
            } else {
                assertEquals(expected, actual, "seed $seed line $index")
            }
        }
        // The two figures the listener is given of a line are what the line says.
        var written = 0
        reference.lines.forEachIndexed { index, line ->
            if (line is RecordedLine) {
                val expectedSignificant = if (line.insertedOnly) 0 else line.content.count { !it.isWhitespace() && it != OBJECT_CHARACTER }
                assertEquals(expectedSignificant, subject.significant[written], "seed $seed line $index")
                assertEquals(line.content == "￼", subject.onlyObject[written], "seed $seed line $index")
                written++
            }
        }
    }

    @Test
    fun theLinesOfRandomTextAreTheLinesOfTheReference() {
        repeat(3_000) { runRandom(it, steps = 40, spillInTiny = false) }
    }

    @Test
    fun whatIsSpilledIsTheTextOfTheReference() {
        repeat(300) { runRandom(10_000 + it, steps = 400, spillInTiny = true) }
    }

    @Test
    fun aLineLongerThanThePieceIsSpilledInPiecesAndWrittenOnce() {
        val spilled = ArrayList<String>()
        val emitter = HtmlTextEmitter(Int.MAX_VALUE, null, { spilled += it })
        val word = "abcdefghi "
        val text = word.repeat(3 * HtmlTextEmitter.SPILL_CHARS / word.length)
        emitter.text("  $text", false)
        emitter.endDocument()
        val whole = spilled.joinToString("") + emitter.finish()
        assertEquals(text.trimEnd() + "\n", whole)
        assertTrue(spilled.size >= 2, "a line of three pieces is spilled in more than one")
        assertTrue(spilled.all { it.length <= HtmlTextEmitter.SPILL_CHARS })
    }

    @Test
    fun aLineIsRefusedWhenItGrowsPastTheLimitAndAnyNumberOfLinesAtTheLimitAreNot() {
        val emitter = HtmlTextEmitter(Int.MAX_VALUE, null, null, maxLineChars = 10)
        // Lines of exactly the limit, many of them: each is a line of its own, and the text is not limited by the lines.
        repeat(50) {
            emitter.text("abcdefghij", true)
            emitter.breakLine()
        }
        assertEquals("abcdefghij\n".repeat(50), emitter.finish())

        val refused = assertFailsWith<RichLineTooLong> { emitter.text("abcdefghijk", true) }
        assertEquals(10, refused.limit)
        assertEquals(11L, refused.length)
    }

    @Test
    fun theCharactersInsertedIntoALineCountTowardItsLimitToo() {
        val emitter = HtmlTextEmitter(Int.MAX_VALUE, null, null, maxLineChars = 6)
        emitter.text("abc", false)
        emitter.insertInline("\uFFFC\uFFFC\uFFFC")
        assertFailsWith<RichLineTooLong> { emitter.insertInline("\uFFFC") }
    }

    @Test
    fun aLimitOfALineOfTheSizeOfTheTextChangesNothingForTextWithinIt() {
        // The limit only refuses; text within it is written exactly as with none.
        repeat(300) { seed ->
            val random = Random(seed)
            val text = buildString { repeat(random.nextInt(1, 200)) { append("ab c\u3000d".random(random)) } }
            val limited = HtmlTextEmitter(Int.MAX_VALUE, null, null, maxLineChars = 1_000)
            val free = HtmlTextEmitter(Int.MAX_VALUE, null, null)
            limited.text(text, false)
            free.text(text, false)
            limited.endDocument()
            free.endDocument()
            assertEquals(free.finish(), limited.finish(), "seed $seed")
        }
    }
}
