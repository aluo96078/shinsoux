package dev.shinsou.kmp.ui.reader

import dev.shinsou.kmp.domain.content.RichSpanKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The rules of vertical text of docs/architecture/0010 section 3.12.8 that need no screen: how characters are classed, which marks have
 * a vertical form, which digits are combined, where a column may not begin or end, and what hangs.
 */
class VerticalTextRulesTest {
    private fun orientation(character: Char) = verticalOrientationOf(character.code)

    // ---- character classes ----

    @Test
    fun everyKindOfCharacterIsClassedByUax50() {
        // Upright: ideographs, kana, hangul, fullwidth letters and digits, enclosed and box symbols, emoji.
        "漢字ひらがなカタカナ한글ＡＢＣ１２３①│■☆あ".forEach { assertEquals(VerticalOrientation.UPRIGHT, orientation(it), "$it") }
        assertEquals(VerticalOrientation.UPRIGHT, verticalOrientationOf(0x1F600))
        assertEquals(VerticalOrientation.UPRIGHT, verticalOrientationOf(0x20000))
        // Upright, with a form or a place of its own: stops, commas, small kana.
        "、。，．！？ぁぃっゃゅょァッ".forEach { assertEquals(VerticalOrientation.UPRIGHT_VARIANT, orientation(it), "$it") }
        // Turned, with a vertical form if there is one: brackets, dashes, ellipses, the long vowel mark, the wave dash, arrows.
        "「」『』（）【】〔〕《》〈〉｛｝…‥—–ー〜～→：；".forEach { assertEquals(VerticalOrientation.ROTATED_VARIANT, orientation(it), "$it") }
        // Turned, in strings: Latin, Greek, Cyrillic, digits, ASCII signs.
        "ABCxyz0129αβγабв!?-+(),.".forEach { assertEquals(VerticalOrientation.ROTATED, orientation(it), "$it") }
    }

    @Test
    fun theEdgesOfTheBlocksAreClassedByTheirBlock() {
        assertEquals(VerticalOrientation.UPRIGHT, verticalOrientationOf(0x4E00))
        assertEquals(VerticalOrientation.UPRIGHT, verticalOrientationOf(0x9FFF))
        assertEquals(VerticalOrientation.ROTATED, verticalOrientationOf(0xA4D0))
        assertEquals(VerticalOrientation.UPRIGHT, verticalOrientationOf(0xAC00))
        assertEquals(VerticalOrientation.UPRIGHT, verticalOrientationOf(0xD7AF))
        assertEquals(VerticalOrientation.UPRIGHT, verticalOrientationOf(0x3042))
        assertEquals(VerticalOrientation.UPRIGHT_VARIANT, verticalOrientationOf(0x3041))
        assertEquals(VerticalOrientation.ROTATED, verticalOrientationOf(0x7F))
        assertEquals(VerticalOrientation.ROTATED, verticalOrientationOf(0x2FF))
        assertEquals(VerticalOrientation.UPRIGHT, verticalOrientationOf(0xFF21))
        assertEquals(VerticalOrientation.ROTATED, verticalOrientationOf(0x2018))
    }

    @Test
    fun marksAndVariationSelectorsJoinTheCharacterBeforeThem() {
        listOf(0x0301, 0x3099, 0x309A, 0xFE0F, 0x200D, 0x1F3FD).forEach { assertTrue(isClusterExtender(it), it.toString(16)) }
        listOf('a'.code, 0x3042, 0x4E00, 0x1F600).forEach { assertFalse(isClusterExtender(it), it.toString(16)) }
    }

    // ---- the table of vertical forms ----

    private val table = listOf(
        '，' to 0xFE10, '、' to 0xFE11, '。' to 0xFE12, '：' to 0xFE13, '；' to 0xFE14, '！' to 0xFE15,
        '？' to 0xFE16, '〖' to 0xFE17, '〗' to 0xFE18, '…' to 0xFE19, '‥' to 0xFE30, '—' to 0xFE31,
        '–' to 0xFE32, '＿' to 0xFE33, '（' to 0xFE35, '）' to 0xFE36, '｛' to 0xFE37, '｝' to 0xFE38,
        '〔' to 0xFE39, '〕' to 0xFE3A, '【' to 0xFE3B, '】' to 0xFE3C, '《' to 0xFE3D, '》' to 0xFE3E,
        '〈' to 0xFE3F, '〉' to 0xFE40, '「' to 0xFE41, '」' to 0xFE42, '『' to 0xFE43, '』' to 0xFE44,
    )

    @Test
    fun everyRowOfTheTableOfVerticalFormsIsRight() {
        assertEquals(30, table.size)
        table.forEach { (horizontal, vertical) ->
            assertEquals(vertical, VerticalPunctuation.verticalForm(horizontal.code), "$horizontal")
            assertEquals(horizontal.code, VerticalPunctuation.horizontalForm(vertical), "back from ${vertical.toString(16)}")
        }
        assertEquals(table.map { it.first.code }.toSet(), VerticalPunctuation.horizontalCharacters)
    }

    @Test
    fun theReverseTableIsTheInverseOfTheTable() {
        VerticalPunctuation.horizontalCharacters.forEach { horizontal ->
            val vertical = assertNotNull(VerticalPunctuation.verticalForm(horizontal))
            assertEquals(horizontal, VerticalPunctuation.horizontalForm(vertical))
        }
        // What is not a vertical form has no horizontal one, and what is not in the table has no vertical one.
        assertNull(VerticalPunctuation.horizontalForm('あ'.code))
        assertNull(VerticalPunctuation.verticalForm('ー'.code))
        assertNull(VerticalPunctuation.verticalForm('〜'.code))
        assertNull(VerticalPunctuation.verticalForm('→'.code))
    }

    @Test
    fun theDashesAreTurnedAndNotDrawnAsTheirFormsWhichTheDesktopFontDrawsFlat() {
        assertNull(VerticalPunctuation.drawnForm('—'.code))
        assertNull(VerticalPunctuation.drawnForm('–'.code))
        assertEquals(0xFE41, VerticalPunctuation.drawnForm('「'.code))
    }

    @Test
    fun horizontalTextShowsTheVerticalFormsAsTheirHorizontalMarksAndNeverTheOtherWay() {
        // What some converters write for vertical text is shown as the horizontal marks; the text itself is not changed.
        assertEquals("「あ、い。」", horizontalPunctuation("﹁あ︑い︒﹂"))
        assertEquals("「あ、い。」…！", sanitizeNovelDisplayText("﹁あ︑い︒﹂︙︕").value)
        // Horizontal characters are never replaced by vertical ones.
        val horizontal = "「あ、い。」…！（う）"
        assertEquals(horizontal, horizontalPunctuation(horizontal))
        assertEquals(horizontal, sanitizeNovelDisplayText(horizontal).value)
        // The offsets of the display text are those of the source.
        val shown = sanitizeNovelDisplayText("﹁あ")
        assertEquals(listOf(0, 1, 2), shown.sourceOffsets.toList())
    }

    // ---- digits and runs of ASCII ----

    @Test
    fun twoToFourDigitsAreCombinedOneIsUprightMoreAreTurned() {
        assertEquals(VerticalRunSetting.COMBINED, verticalRunSetting("12"))
        assertEquals(VerticalRunSetting.COMBINED, verticalRunSetting("2026"))
        assertEquals(VerticalRunSetting.UPRIGHT, verticalRunSetting("5"))
        assertEquals(VerticalRunSetting.ROTATED, verticalRunSetting("12345"))
        assertEquals(VerticalRunSetting.ROTATED, verticalRunSetting("A12"))
        assertEquals(VerticalRunSetting.ROTATED, verticalRunSetting("12A"))
        assertEquals(VerticalRunSetting.COMBINED, verticalRunSetting("!?"))
        assertEquals(VerticalRunSetting.COMBINED, verticalRunSetting("!!"))
        assertEquals(VerticalRunSetting.COMBINED, verticalRunSetting("?!"))
        assertEquals(VerticalRunSetting.COMBINED, verticalRunSetting("??"))
        assertEquals(VerticalRunSetting.UPRIGHT, verticalRunSetting("!"))
        assertEquals(VerticalRunSetting.ROTATED, verticalRunSetting("!?!"))
    }

    @Test
    fun aWordIsCutIntoTheDigitsThatStandAloneAndTheRestThatIsTurned() {
        // 第12話 and 2026年: the digits stand alone between characters that are not ASCII.
        assertEquals(listOf("12" to VerticalRunSetting.COMBINED), asciiPieces("12").map { it.text to it.setting })
        // A word with a letter in it is turned whole, 3.14 is one number, and 03-1234 is a number, a sign and a number.
        assertEquals(listOf("A12" to VerticalRunSetting.ROTATED), asciiPieces("A12").map { it.text to it.setting })
        assertEquals(listOf("3.14" to VerticalRunSetting.ROTATED), asciiPieces("3.14").map { it.text to it.setting })
        assertEquals(
            listOf("03" to VerticalRunSetting.COMBINED, "-" to VerticalRunSetting.ROTATED, "1234" to VerticalRunSetting.COMBINED),
            asciiPieces("03-1234").map { it.text to it.setting },
        )
        assertEquals(
            listOf("Hello" to VerticalRunSetting.ROTATED, "!?" to VerticalRunSetting.COMBINED),
            asciiPieces("Hello!?").map { it.text to it.setting },
        )
        // The pieces are the word, in order.
        assertEquals("ab.cd-12!?", asciiPieces("ab.cd-12!?").joinToString("") { it.text })
    }

    @Test
    fun aCombinedRunIsSqueezedToACellAndNotBelowHalfOfItsWidth() {
        assertEquals(1f, tateChuYokoScale(naturalWidth = 18, cell = 20))
        assertEquals(1f, tateChuYokoScale(naturalWidth = 20, cell = 20))
        assertEquals(0.5f, assertNotNull(tateChuYokoScale(naturalWidth = 40, cell = 20)), 0.0001f)
        assertEquals(0.8f, assertNotNull(tateChuYokoScale(naturalWidth = 25, cell = 20)), 0.0001f)
        // Narrower than half it is turned instead.
        assertNull(tateChuYokoScale(naturalWidth = 41, cell = 20))
    }

    // ---- units, columns and the rules about where a column ends ----

    private fun metrics(height: Int = 200, width: Int = 400, em: Float = 20f, strategy: VerticalPunctuationStrategy = VerticalPunctuationStrategy.PRESENTATION_FORMS) =
        VerticalMetrics(
            emPx = em,
            lineHeightMultiplier = 1.5f,
            pageWidthPx = width,
            pageHeightPx = height,
            strategy = strategy,
            // A made-up measure: a letter is half an em wide.
            runWidth = { text, size, _, _ -> text.length * size / 2 },
        )

    private fun columnsOf(text: String, metrics: VerticalMetrics = metrics(), spans: List<VerticalSpan> = emptyList()): List<VerticalColumn> =
        VerticalFlow(metrics).columnsOf(VerticalParagraph(text, 0, text.length, { it }, spans = spans)).columns

    private fun texts(column: VerticalColumn) = column.glyphs.joinToString("") { it.text }

    @Test
    fun aColumnHoldsAsManyCellsAsItsLengthAndEveryCharacterIsInOneColumn() {
        val text = "あ".repeat(25)
        val columns = columnsOf(text)
        assertEquals(listOf(10, 10, 5), columns.map { it.glyphs.size })
        assertEquals(text, columns.joinToString("") { texts(it) })
        // The cells of a column follow each other from the top, and the columns follow each other in the text.
        columns.forEach { column -> column.glyphs.zipWithNext().forEach { (a, b) -> assertEquals(a.y + a.advance, b.y) } }
        assertEquals(0, columns.first().sourceStart)
        columns.zipWithNext().forEach { (a, b) -> assertEquals(a.sourceEnd, b.sourceStart) }
        assertEquals(25, columns.last().sourceEnd)
    }

    @Test
    fun aMarkThatMayNotBeginAColumnTakesTheCharacterBeforeItWithIt() {
        // A stop that would be the first of the second column: the character before it is moved to the second column too.
        val columns = columnsOf("あ".repeat(10) + "。" + "い".repeat(3))
        assertEquals(9, columns[0].glyphs.size)
        assertEquals("あ。いいい", texts(columns[1]).replace("︒", "。"))
        assertNoColumnBeginsOrEndsWrong(columns)
    }

    @Test
    fun anOpeningBracketThatWouldEndAColumnBeginsTheNextOne() {
        val text = "あ".repeat(9) + "「" + "い".repeat(3)
        val columns = columnsOf(text)
        assertEquals(9, columns[0].glyphs.size)
        assertEquals(0xFE41, columns[1].glyphs.first().text.first().code)
        assertNoColumnBeginsOrEndsWrong(columns, text)
    }

    @Test
    fun atMostTwoCharactersAreMovedAndAStopThatCannotBeMendedHangsBelowTheColumn() {
        // Two closing marks and a stop: moving two characters is not enough, so the stop hangs below the last cell.
        val columns = columnsOf("あ".repeat(8) + "」」" + "。" + "い".repeat(3))
        val first = columns[0]
        assertEquals(11, first.glyphs.size)
        assertTrue(first.glyphs.last().hanging)
        assertEquals(1, first.glyphs.count { it.hanging })
        assertTrue(first.glyphs.last().y + first.glyphs.last().advance <= 200 + 20, "a stop hangs by at most one em")
        // Only stops and commas hang: a closing bracket that cannot be mended is left at the head of the column.
        val brackets = columnsOf("あ".repeat(7) + "」」」" + "」" + "い".repeat(3))
        assertTrue(brackets.all { column -> column.glyphs.none { it.hanging } })
    }

    @Test
    fun onlyStopsAndCommasHangAndNeverMoreThanOneToAColumn() {
        val samples = listOf(
            "あ".repeat(9) + "、、、、" + "い".repeat(12),
            "あ".repeat(8) + "。。。" + "い".repeat(12),
            "あ".repeat(10) + "，" + "い".repeat(12),
            ("あいうえお、かきくけこ。さしすせそ」たちつてと！").repeat(8),
        )
        samples.forEach { sample ->
            columnsOf(sample).forEach { column ->
                assertTrue(column.glyphs.count { it.hanging } <= 1)
                column.glyphs.filter { it.hanging }.forEach { assertTrue(it.sourceEnd - it.sourceStart == 1) }
            }
        }
        assertTrue(verticalMayHang('、'.code) && verticalMayHang('。'.code) && verticalMayHang('，'.code) && verticalMayHang('．'.code))
        assertFalse(verticalMayHang('」'.code))
    }

    @Test
    fun noColumnBeginsWithAMarkThatMayNotBeginOneNorEndsWithAnOpeningMarkInManyTexts() {
        val corpus = listOf(
            "あ".repeat(37) + "、「あ」。（い）！？…ー" + "う".repeat(30),
            TEST_JAPANESE.repeat(10),
            "「」".repeat(40),
            "あ。".repeat(60),
            "「あ".repeat(60),
        )
        listOf(100, 140, 200, 260, 300).forEach { height ->
            corpus.forEach { text -> assertNoColumnBeginsOrEndsWrong(columnsOf(text, metrics(height = height)), text) }
        }
    }

    private fun assertNoColumnBeginsOrEndsWrong(columns: List<VerticalColumn>, text: String = "") {
        // At most two characters are moved, so a column that begins among three marks that may not begin or end one cannot always be mended.
        fun crowded(offset: Int): Boolean =
            text.substring(maxOf(0, offset - 3), minOf(text.length, offset + 1)).count { verticalNoStart(it.code) || verticalNoEnd(it.code) } >= 3
        columns.drop(1).forEach { column ->
            val first = column.glyphs.first()
            val character = text.getOrNull(first.sourceStart) ?: return@forEach
            if (!crowded(first.sourceStart) && column.glyphs.size > 1) {
                assertFalse(verticalNoStart(character.code), "a column begins with $character after ${text.substring(maxOf(0, first.sourceStart - 5), first.sourceStart)} (${column.glyphs.size} cells)")
            }
        }
        columns.dropLast(1).forEach { column ->
            val last = column.glyphs.last()
            val character = text.getOrNull(last.sourceStart) ?: return@forEach
            if (column.glyphs.size > 1) assertFalse(verticalNoEnd(character.code), "a column ends with $character")
        }
    }

    @Test
    fun anIndentLeavesTheHeadOfTheFirstColumnBlankAndTheStylesAreCarried() {
        val flow = VerticalFlow(metrics())
        val text = "あ".repeat(25)
        val indented = flow.columnsOf(VerticalParagraph(text, 0, text.length, { it }, firstIndentEm = 2f)).columns
        // The first column starts two ems down and holds two cells fewer; the others are not indented.
        assertEquals(40, indented[0].glyphs.first().y)
        assertEquals(8, indented[0].glyphs.size)
        assertEquals(0, indented[1].glyphs.first().y)
        val blocks = flow.columnsOf(VerticalParagraph(text, 0, text.length, { it }, blockIndentEm = 1.5f)).columns
        assertTrue(blocks.all { it.glyphs.first().y == 30 })
    }

    @Test
    fun aHeadingIsBigAndAnAlignedParagraphSitsInTheMiddleOrAtTheFoot() {
        val flow = VerticalFlow(metrics())
        val heading = flow.columnsOf(VerticalParagraph("第一章", 0, 3, { it }, sizeScale = 1.6f, bold = true)).columns.single()
        assertEquals(32, heading.glyphs.first().sizePx)
        assertTrue(heading.glyphs.first().style.bold)
        // The column is as wide as the bigger size makes it.
        assertEquals((32 * 1.5f + 0.5f).toInt(), heading.pitch)
        val middle = flow.columnsOf(VerticalParagraph("署名", 0, 2, { it }, align = dev.shinsou.kmp.domain.content.RichAlign.CENTER)).columns.single()
        assertEquals((200 - 40) / 2, middle.glyphs.first().y)
        val foot = flow.columnsOf(VerticalParagraph("署名", 0, 2, { it }, align = dev.shinsou.kmp.domain.content.RichAlign.END)).columns.single()
        assertEquals(200 - 40, foot.glyphs.first().y)
    }

    @Test
    fun digitsLettersAndMarksAreSetAsTheirClassesSay() {
        val columns = columnsOf("第12話、2026年のABCです。5個!?")
        val glyphs = columns.flatMap { it.glyphs }
        // 12 and 2026 are combined into one cell each; ABC is one turned run as long as its width; 5 is upright; !? is combined.
        assertEquals(listOf("12", "2026", "!?"), glyphs.filter { it.kind == VerticalGlyphKind.COMBINED }.map { it.text })
        val abc = glyphs.single { it.text == "ABC" }
        assertEquals(VerticalGlyphKind.ROTATED, abc.kind)
        assertEquals(3 * 20 / 2, abc.advance)
        assertEquals(VerticalGlyphKind.UPRIGHT, glyphs.single { it.text == "5" }.kind)
        // Stops and brackets have their vertical form.
        assertTrue(glyphs.any { it.kind == VerticalGlyphKind.SUBSTITUTED && it.text == "︑" })
        assertTrue(glyphs.filter { it.kind == VerticalGlyphKind.COMBINED }.all { it.advance == 20 && it.scaleX in 0.5f..1f })
    }

    @Test
    fun aSpanOfTheLayoutThatIsMarkedCombinedIsOneCellWhenShortAndTurnedWhenLong() {
        val short = columnsOf("ああ１２ああ", spans = listOf(VerticalSpan(2, 4, RichSpanKind.TCY)))
        assertEquals(listOf("１２"), short.flatMap { it.glyphs }.filter { it.kind == VerticalGlyphKind.COMBINED }.map { it.text })
        val long = columnsOf("ああ12345ああ", spans = listOf(VerticalSpan(2, 7, RichSpanKind.TCY)))
        assertTrue(long.flatMap { it.glyphs }.none { it.kind == VerticalGlyphKind.COMBINED })
        assertTrue(long.flatMap { it.glyphs }.any { it.kind == VerticalGlyphKind.ROTATED && it.text == "12345" })
    }

    @Test
    fun theStrategiesDrawTheSameMarkThreeWays() {
        fun first(strategy: VerticalPunctuationStrategy, text: String) =
            columnsOf(text, metrics(strategy = strategy)).first().glyphs.first()
        val forms = first(VerticalPunctuationStrategy.PRESENTATION_FORMS, "「")
        assertEquals(VerticalGlyphKind.SUBSTITUTED to "﹁", forms.kind to forms.text)
        val featured = first(VerticalPunctuationStrategy.FONT_VERT_FEATURE, "「")
        assertEquals(VerticalGlyphKind.FEATURED to "「", featured.kind to featured.text)
        val geometry = first(VerticalPunctuationStrategy.GEOMETRY, "「")
        assertEquals(VerticalGlyphKind.ROTATED to "「", geometry.kind to geometry.text)
        // A stop with no form is moved to the upper right of its cell.
        val stop = first(VerticalPunctuationStrategy.GEOMETRY, "。")
        assertEquals(VerticalGlyphKind.UPRIGHT, stop.kind)
        assertTrue(stop.shiftXEm > 0f && stop.shiftYEm < 0f)
        // The long vowel mark has no form: it is turned.
        assertEquals(VerticalGlyphKind.ROTATED, first(VerticalPunctuationStrategy.PRESENTATION_FORMS, "ー").kind)
        // Whatever the strategy, a mark takes one cell.
        VerticalPunctuationStrategy.entries.forEach { assertEquals(20, first(it, "「").advance) }
    }

    @Test
    fun rubyAndMarksMakeRoomAtTheRightOfTheirColumnAndAreSharedAmongColumns() {
        val text = "あ".repeat(8) + "漢字漢字" + "い".repeat(20)
        val spans = listOf(VerticalSpan(8, 12, RichSpanKind.RUBY, text = "かんじかんじ"))
        val plain = columnsOf(text)
        val ruby = columnsOf(text, spans = spans)
        // Columns that carry ruby are wider by half an em; the others are as wide as before.
        val widths = ruby.map { it.pitch }
        assertTrue(widths.any { it == plain.first().pitch + 10 })
        assertTrue(widths.any { it == plain.first().pitch })
        ruby.filter { it.annotations.isNotEmpty() }.forEach { assertEquals(10, it.annotationRoom) }
        // The reading is whole: its parts, in the order of the columns.
        assertEquals("かんじかんじ", ruby.flatMap { it.annotations }.filter { it.kind == VerticalAnnotationKind.RUBY }.joinToString("") { it.text })
        // A ruby lies along the glyphs it reads.
        ruby.flatMap { column -> column.annotations.map { column to it } }.forEach { (column, annotation) ->
            assertTrue(column.glyphs.any { it.y == annotation.y })
        }
    }

    @Test
    fun aCharacterUnderRubyHasNoEmphasisMark() {
        val text = "傍点のある文章"
        val spans = listOf(
            VerticalSpan(0, 4, RichSpanKind.EMPHASIS_MARK, emphasis = dev.shinsou.kmp.domain.content.RichEmphasisStyle.DOT),
            VerticalSpan(1, 2, RichSpanKind.RUBY, text = "てん"),
        )
        val annotations = columnsOf(text, spans = spans).flatMap { it.annotations }
        assertEquals(3, annotations.count { it.kind == VerticalAnnotationKind.EMPHASIS })
        assertEquals(1, annotations.count { it.kind == VerticalAnnotationKind.RUBY })
        assertTrue(annotations.filter { it.kind == VerticalAnnotationKind.EMPHASIS }.all { it.text == "•" })
    }

    @Test
    fun aTextOfACharacterAtATimeStillHasEachCharacterInOneCell() {
        // Two stops in a row, an object character and a space: each is a cell, and the source ranges are the characters'.
        val columns = columnsOf("あ、 \uFFFCい")
        val glyphs = columns.flatMap { it.glyphs }
        assertEquals(5, glyphs.size)
        assertEquals(listOf(0, 1, 2, 3, 4), glyphs.map { it.sourceStart })
        assertEquals(listOf(1, 2, 3, 4, 5), glyphs.map { it.sourceEnd })
        assertEquals(VerticalGlyphKind.SPACE, glyphs[2].kind)
        // An object character with no picture is shown as the mark for one.
        assertEquals(RICH_INLINE_OBJECT_MARK.toString(), glyphs[3].text)
    }
}
