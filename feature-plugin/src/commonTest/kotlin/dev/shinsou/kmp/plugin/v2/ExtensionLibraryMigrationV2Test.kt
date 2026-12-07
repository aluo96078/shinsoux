package dev.shinsou.kmp.plugin.v2

import dev.shinsou.kmp.domain.model.Chapter
import dev.shinsou.kmp.domain.model.SourceKey
import dev.shinsou.kmp.domain.model.encodeExtensionLibraryPublicationUrl
import dev.shinsou.kmp.domain.model.extensionAcquisitionId
import dev.shinsou.kmp.domain.model.extensionPublicationKey
import dev.shinsou.kmp.domain.model.extensionUnitKey
import dev.shinsou.kmp.domain.model.encodeTypedLocalChapterUrl
import dev.shinsou.kmp.domain.model.typedLocalChapterUnitKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ExtensionLibraryMigrationV2Test {
    private val old = SourceKey(2, "zh.oldnovel", "1")
    private val target = SourceKey(2, "zh.newnovel", "2")

    private fun oldChapter(id: Long, name: String, read: Boolean = false, page: Int = 0) = Chapter(
        id = id,
        mangaId = 7,
        url = encodeTypedLocalChapterUrl(
            extensionPublicationKey(old, "book-1"),
            extensionAcquisitionId(old, "book-1"),
            extensionUnitKey(old, "book-1", "u$id"),
        ),
        name = name,
        read = read,
        lastPageRead = page,
    )

    @Test
    fun chaptersKeepTheirRowAndProgressUnderTheTargetUnitIdentity() {
        val plan = planExtensionLibraryMigrationV2(
            oldChapters = listOf(
                oldChapter(1, "第一章 開始", read = true),
                oldChapter(2, "第2章 相遇", page = 3),
                oldChapter(3, "番外 不存在"),
            ),
            targetSourceKey = target,
            targetRemotePublicationId = "remote-9",
            targetUnits = listOf(
                RemoteUnitV2("a", "第1章 开始"),
                RemoteUnitV2("b", "第二章：相遇"),
                RemoteUnitV2("c", "第三章"),
            ),
        )
        assertEquals(encodeExtensionLibraryPublicationUrl(target, "remote-9"), plan.libraryUrl)
        assertEquals(listOf(3L), plan.droppedChapterIds)
        val moved = plan.moved.associateBy(Chapter::id)
        assertEquals(true, moved.getValue(1).read)
        assertEquals(3, moved.getValue(2).lastPageRead)
        assertEquals("第二章：相遇", moved.getValue(2).name)
        assertEquals(1, moved.getValue(2).sourceOrder)
        // The URL is exactly what the reader writes once the target unit is materialized.
        assertEquals(extensionUnitKey(target, "remote-9", "a"), typedLocalChapterUnitKey(moved.getValue(1).url))
        assertEquals(
            encodeTypedLocalChapterUrl(
                extensionPublicationKey(target, "remote-9"),
                extensionAcquisitionId(target, "remote-9"),
                extensionUnitKey(target, "remote-9", "b"),
            ),
            moved.getValue(2).url,
        )
    }

    @Test
    fun anExactTitleIsNeverTakenByANumberMatchAndEachUnitIsUsedOnce() {
        val plan = planExtensionLibraryMigrationV2(
            oldChapters = listOf(oldChapter(1, "Chapter 1"), oldChapter(2, "Prologue"), oldChapter(3, "Afterword")),
            targetSourceKey = target,
            targetRemotePublicationId = "r",
            targetUnits = listOf(RemoteUnitV2("p", "Prologue"), RemoteUnitV2("one", "Ch. 1"), RemoteUnitV2("p", "dup")),
        )
        val unitOf = plan.moved.associate { it.id to typedLocalChapterUnitKey(it.url) }
        assertEquals(extensionUnitKey(target, "r", "p"), unitOf[2])
        assertEquals(extensionUnitKey(target, "r", "one"), unitOf[1])
        assertEquals(listOf(3L), plan.droppedChapterIds)
    }

    @Test
    fun aRepeatedChapterNumberNeverDecidesAMatch() {
        val plan = planExtensionLibraryMigrationV2(
            oldChapters = listOf(oldChapter(1, "第5章 本篇", read = true), oldChapter(2, "第5章 番外"), oldChapter(3, "第6章 舊名")),
            targetSourceKey = target,
            targetRemotePublicationId = "r",
            targetUnits = listOf(RemoteUnitV2("x", "第5章 甲"), RemoteUnitV2("y", "第5章 乙"), RemoteUnitV2("z", "第六章 新名")),
        )
        assertEquals(listOf(1L, 2L), plan.droppedChapterIds)
        assertEquals(extensionUnitKey(target, "r", "z"), typedLocalChapterUnitKey(plan.moved.single().url))
    }

    @Test
    fun aNumberTheSourceStatesApartFromTheTitleMatchesLikeOneWrittenInIt() {
        val plan = planExtensionLibraryMigrationV2(
            oldChapters = listOf(oldChapter(1, "Chapter 7", read = true), oldChapter(2, "Chapter 8")),
            targetSourceKey = target,
            targetRemotePublicationId = "r",
            // "A New Day" states no number in its title; the source says it is chapter 7. 8.5 is no whole chapter.
            targetUnits = listOf(RemoteUnitV2("x", "A New Day", number = 7.0), RemoteUnitV2("y", "Interlude", number = 8.5)),
        )
        assertEquals(listOf(2L), plan.droppedChapterIds)
        assertEquals(extensionUnitKey(target, "r", "x"), typedLocalChapterUnitKey(plan.moved.single().url))
        assertEquals("Chapter 7", numberedUnitTitle(7.0))
        assertEquals("Chapter 7.5", numberedUnitTitle(7.5))
    }

    @Test
    fun aFractionalChapterMatchesTheSameFractionWrittenAnotherWay() {
        val plan = planExtensionLibraryMigrationV2(
            oldChapters = listOf(
                oldChapter(1, "Chapter 7.5", read = true),
                oldChapter(2, "Chapter 9.5 Side Story", read = true),
                oldChapter(3, "Chapter 7"),
                oldChapter(4, "Chapter 75"),
            ),
            targetSourceKey = target,
            targetRemotePublicationId = "r",
            targetUnits = listOf(
                RemoteUnitV2("a", "Ch. 7.5"),
                RemoteUnitV2("b", "Bonus", number = 9.5),
                RemoteUnitV2("c", "Ch. 7．5 (redux)"),
            ),
        )
        val unitOf = plan.moved.associate { it.id to typedLocalChapterUnitKey(it.url) }
        // 7.5 is written twice on the target: no number decides it, but the exact title would.
        assertEquals(extensionUnitKey(target, "r", "b"), unitOf[2], "the number the source states, 9.5")
        assertEquals(setOf(1L, 3L, 4L), plan.droppedChapterIds.toSet(), "7.5 is no 7 nor 75, and a repeated 7.5 decides nothing")
        assertEquals("7.5", unitNumberKey("Ch. 7.5"))
        assertEquals("7.5", unitNumberKey("Chapter 7．50"))
        assertEquals("7", unitNumberKey("Chapter 7"))
        assertEquals("12", unitNumberKey("Ch. 12. The Beginning"))
    }

    @Test
    fun aTitleWrittenFromARepeatedNumberDecidesNothing() {
        val plan = planExtensionLibraryMigrationV2(
            oldChapters = listOf(oldChapter(1, "Chapter 7.5", read = true)),
            targetSourceKey = target,
            targetRemotePublicationId = "r",
            // Two chapters with no title of their own, both numbered 7.5: the titles written for them say no more.
            targetUnits = listOf(
                RemoteUnitV2("a", numberedUnitTitle(7.5), number = 7.5),
                RemoteUnitV2("b", numberedUnitTitle(7.5), number = 7.5),
            ),
        )
        assertEquals(listOf(1L), plan.droppedChapterIds)
        // Nor does the same number written another way.
        val respelled = planExtensionLibraryMigrationV2(
            oldChapters = listOf(oldChapter(1, "Chapter 07.50", read = true)),
            targetSourceKey = target,
            targetRemotePublicationId = "r",
            targetUnits = listOf(RemoteUnitV2("a", "Chapter 07.50", number = 7.5), RemoteUnitV2("b", "Chapter 07.50", number = 7.5)),
        )
        assertEquals(listOf(1L), respelled.droppedChapterIds)
        assertTrue(isNumberOnlyTitle("第五章"))
        assertTrue(isNumberOnlyTitle("Chapter 7.5!"))
        assertTrue(isNumberOnlyTitle("- 7 -"))
        val decorated = planExtensionLibraryMigrationV2(
            oldChapters = listOf(oldChapter(1, "Chapter 7.5.", read = true)),
            targetSourceKey = target,
            targetRemotePublicationId = "r",
            targetUnits = listOf(RemoteUnitV2("a", "Chapter 7.5!", number = 7.5), RemoteUnitV2("b", "Chapter 7.5?", number = 7.5)),
        )
        assertEquals(listOf(1L), decorated.droppedChapterIds)
        // A decorated number-only title still moves, through its number, when that number is unique.
        val unique = planExtensionLibraryMigrationV2(
            oldChapters = listOf(oldChapter(1, "- 7 -", read = true)),
            targetSourceKey = target,
            targetRemotePublicationId = "r",
            targetUnits = listOf(RemoteUnitV2("a", "- 7 -")),
        )
        assertTrue(unique.droppedChapterIds.isEmpty())
        assertEquals("7", unitNumberKey("- 7 -"))
        assertEquals("5", unitNumberKey("第五章"))
        // A range is no number: its separator is never dropped into another chapter's number.
        assertFalse(isNumberOnlyTitle("7–8"))
        val range = planExtensionLibraryMigrationV2(
            oldChapters = listOf(oldChapter(1, "7–8", read = true)),
            targetSourceKey = target,
            targetRemotePublicationId = "r",
            targetUnits = listOf(RemoteUnitV2("a", "Chapter 78")),
        )
        assertEquals(listOf(1L), range.droppedChapterIds)
        val reverse = planExtensionLibraryMigrationV2(
            oldChapters = listOf(oldChapter(1, "Chapter 78", read = true)),
            targetSourceKey = target,
            targetRemotePublicationId = "r",
            targetUnits = listOf(RemoteUnitV2("a", "Chapter 7–8")),
        )
        assertEquals(listOf(1L), reverse.droppedChapterIds, "chapter 78 is no range 7–8")
        val statedRange = planExtensionLibraryMigrationV2(
            oldChapters = listOf(oldChapter(1, "Chapter 7", read = true)),
            targetSourceKey = target,
            targetRemotePublicationId = "r",
            targetUnits = listOf(RemoteUnitV2("a", "Chapter 7–8", number = 7.0)),
        )
        assertEquals(listOf(1L), statedRange.droppedChapterIds, "a range keeps no number the source states besides")
        // A volume before a chapter is no range: still that chapter.
        listOf("Vol.2 - Chapter 8", "Vol 2 - Chapter 8", "Volume 2 - Ch. 8", "Vol.  2 - Chapter 8", "Vol.\t 2 - Chapter 8").forEach { assertNotNull(unitNumberKey(it), it) }
        // Any dash, and ranges whose numbers each carry a label (spelt alike or not), on either side.
        listOf("Chapter 7\u2E3A8", "Chapter 7\u20538", "Chapter 7\u20118", "Chapter 7\u22128", "Chapter 7\uFF0D8", "第7章〜第8章", "第七章～第八章", "7話-8話", "Ch. 7 - Ch. 8", "Chapter 7–Ch. 8", "Ch. 7 to Chapter 8", "Chapter 7–Ch8", "第7章〜第8集", "第7章〜第8卷", "第7話-第8篇", "第7節〜第8章", "第7話〜8", "7章-8", "第7話 TO 8", "7章 Through 8", "Chapter 7 to 第8話", "Ch. 7〜8話", "第7話 to Chapter 8", "7章 - Ch. 8", "7 to 第8話", "7 - Chapter 8")
            .forEach { title ->
                assertNull(unitNumberKey(title), title)
                val asTarget = planExtensionLibraryMigrationV2(
                    oldChapters = listOf(oldChapter(1, "Chapter 7", read = true)),
                    targetSourceKey = target,
                    targetRemotePublicationId = "r",
                    targetUnits = listOf(RemoteUnitV2("a", title, number = 7.0)),
                )
                assertEquals(listOf(1L), asTarget.droppedChapterIds, title)
                val asOld = planExtensionLibraryMigrationV2(
                    oldChapters = listOf(oldChapter(1, title, read = true)),
                    targetSourceKey = target,
                    targetRemotePublicationId = "r",
                    targetUnits = listOf(RemoteUnitV2("a", "Chapter 7")),
                )
                assertEquals(listOf(1L), asOld.droppedChapterIds, title)
            }
        // Digits written one by one are read by position; units as before; a run of digits before a unit is no number.
        assertEquals(202, unitNumber("第二〇二章"))
        assertEquals(202, unitNumber("第二百零二章"))
        assertEquals(12, unitNumber("第十二章"))
        assertNull(unitNumber("第二三百章"))
        assertNotEquals(normalizedUnitTitle("第二〇二章"), normalizedUnitTitle("第二二章"))
        val positional = planExtensionLibraryMigrationV2(
            oldChapters = listOf(oldChapter(1, "第二〇二章", read = true)),
            targetSourceKey = target,
            targetRemotePublicationId = "r",
            targetUnits = listOf(RemoteUnitV2("a", "第二章", number = 2.0), RemoteUnitV2("b", "第二〇二章", number = 202.0)),
        )
        assertTrue(positional.droppedChapterIds.isEmpty())
        assertEquals("第二〇二章", positional.moved.single().name, "chapter 202 keeps its progress, never chapter 2")
        // Every label a title writes before its number makes a number-only title: two `Episode 7` decide nothing.
        listOf("Episode 7", "Chap. 7", "Ch 7").forEach { assertTrue(isNumberOnlyTitle(it), it) }
        assertEquals("7", unitNumberKey("Episode 7"))
        // A decimal number keeps its key under every label, also with words after it.
        listOf("Chap. 7.5 Interlude", "Episode 7.5 Interlude", "Ep 7.5 Interlude", "Chapter 7.5 Interlude").forEach {
            assertEquals("7.5", unitNumberKey(it), it)
        }
        // A label is a word of its own, and the number a title states first is its number.
        assertEquals("7", unitNumberKey("Chapter 7: Patch 7.5"))
        assertEquals("7", unitNumberKey("Chapter 7: Ch. 7.5 recap"))
        assertEquals("7", unitNumberKey("7: Ch. 7.5 recap"))
        // An ordinal or a name glued to the leading number is no chapter number.
        assertEquals("7", unitNumberKey("2nd Season — Chapter 7"))
        assertEquals("7", unitNumberKey("3D Edition Ch. 7"))
        assertEquals("12", unitNumberKey("12 - The Return"))
        assertEquals("7", unitNumberKey("2ème saison — Chapter 7"))
        assertEquals("7", unitNumberKey("3.5D Edition Ch. 7"))
        assertEquals("7", unitNumberKey("7話 始まり"))
        assertEquals("7", unitNumberKey("2ᵉ saison — Chapter 7"))
        assertEquals("7", unitNumberKey("1º temporada - Capítulo, Ch. 7"))
        // A range in a subtitle leaves the chapter's own number standing; one at the number does not.
        assertEquals("7", unitNumberKey("Chapter 7: The 1939–1945 War"))
        assertNull(unitNumberKey("Chapter 7–8: The War"))
        assertNull(unitNumberKey("Chapters 7–8"))
        val subtitle = planExtensionLibraryMigrationV2(
            oldChapters = listOf(oldChapter(1, "Chapter 7: The 1939–1945 War", read = true)),
            targetSourceKey = target,
            targetRemotePublicationId = "r",
            targetUnits = listOf(RemoteUnitV2("a", "Ch. 7 - The War, 1939 to 1945", number = 7.0)),
        )
        assertEquals(listOf(1L), subtitle.moved.map { it.id })
        // A range whose label this does not read (`Chapters`) is still a range, whatever number the source gives it.
        val unlabeled = planExtensionLibraryMigrationV2(
            oldChapters = listOf(oldChapter(1, "Chapter 7", read = true)),
            targetSourceKey = target,
            targetRemotePublicationId = "r",
            targetUnits = listOf(RemoteUnitV2("a", "Chapters 7–8", number = 7.0)),
        )
        assertEquals(listOf(1L), unlabeled.droppedChapterIds)
        // Nor does a number too long to read narrow the search for a range.
        val unreadable = planExtensionLibraryMigrationV2(
            oldChapters = listOf(oldChapter(1, "Chapter 7", read = true)),
            targetSourceKey = target,
            targetRemotePublicationId = "r",
            targetUnits = listOf(RemoteUnitV2("a", "Chapter 999999999999: Chapters 7–8", number = 7.0)),
        )
        assertEquals(listOf(1L), unreadable.droppedChapterIds)
        // `7話` is number-only like `第7話`: with two `7話` chapters the number decides nothing, and neither does the title.
        val bareCounter = planExtensionLibraryMigrationV2(
            oldChapters = listOf(oldChapter(1, "7話", read = true)),
            targetSourceKey = target,
            targetRemotePublicationId = "r",
            targetUnits = listOf(RemoteUnitV2("a", "7話"), RemoteUnitV2("b", "7話")),
        )
        assertEquals(listOf(1L), bareCounter.droppedChapterIds)
        // Normalized alike (the range's separator is dropped), a range title never matches a single chapter's by title.
        val cjkRange = planExtensionLibraryMigrationV2(
            oldChapters = listOf(oldChapter(1, "第二〜三章：再會", read = true)),
            targetSourceKey = target,
            targetRemotePublicationId = "r",
            targetUnits = listOf(RemoteUnitV2("a", "第二三章：再會")),
        )
        assertEquals(listOf(1L), cjkRange.droppedChapterIds)
        val sameRange = planExtensionLibraryMigrationV2(
            oldChapters = listOf(oldChapter(1, "第二〜三章：再會", read = true)),
            targetSourceKey = target,
            targetRemotePublicationId = "r",
            targetUnits = listOf(RemoteUnitV2("b", "第二三章：再會"), RemoteUnitV2("a", "第二〜三章 再會")),
        )
        assertEquals(listOf("第二〜三章 再會"), sameRange.moved.map { it.name })
        assertEquals("7.5", unitNumberKey("7.5: Ch. 8 preview"))
        assertNull(unitNumberKey("Patch 7"))
        assertEquals("7.5", unitNumberKey("Vol.1Ch.7.5"))
        val episodes = planExtensionLibraryMigrationV2(
            oldChapters = listOf(oldChapter(1, "Episode 7", read = true)),
            targetSourceKey = target,
            targetRemotePublicationId = "r",
            targetUnits = listOf(RemoteUnitV2("a", "Episode 7"), RemoteUnitV2("b", "Episode 7")),
        )
        assertEquals(listOf(1L), episodes.droppedChapterIds)
        // One counter after a range written in numerals is still a range, never chapter 23.
        listOf("第二〜三章", "第2-3話", "第二～第三章").forEach { title ->
            assertFalse(isNumberOnlyTitle(title), title)
            assertNull(unitNumberKey(title), title)
        }
        // A volume before a chapter is no range: the labels differ.
        assertNotNull(unitNumberKey("Vol. 2 - Chapter 7"))
        assertNull(unitNumberKey("Chapter 7.5–8.5"))
        assertNull(unitNumberKey("Chapter 7 to 8"))
        assertNull(unitNumberKey("Ch. 7 through 9"))
        assertNull(unitNumberKey("Chapter 7\u00A0to\u00A08"), "non-breaking spaces around the word")
        assertNull(unitNumberKey("Chapter 7\u0085to\u00858"), "NEXT LINE around the word")
        assertEquals("0", unitNumberKey("第零章"))
        val zero = planExtensionLibraryMigrationV2(
            oldChapters = listOf(oldChapter(1, "第零章", read = true)),
            targetSourceKey = target,
            targetRemotePublicationId = "r",
            targetUnits = listOf(RemoteUnitV2("a", "第零章")),
        )
        assertTrue(zero.droppedChapterIds.isEmpty(), "chapter zero keeps its progress")
        val decimalRange = planExtensionLibraryMigrationV2(
            oldChapters = listOf(oldChapter(1, "Chapter 7.5–8.5", read = true)),
            targetSourceKey = target,
            targetRemotePublicationId = "r",
            targetUnits = listOf(RemoteUnitV2("a", "Chapter 7.5")),
        )
        assertEquals(listOf(1L), decimalRange.droppedChapterIds, "a range is no single chapter 7.5")
        // Any script's decimal digits are the same number, under the same uniqueness rule.
        assertTrue(isNumberOnlyTitle("٧"))
        assertEquals("7", unitNumberKey("Chapter ٧"))
        assertEquals("7", unitNumberKey("Chapter \uD835\uDFD5"), "mathematical bold digit seven")
        assertTrue(isNumberOnlyTitle("Chapter \uD835\uDFD5"))
        val arabic = planExtensionLibraryMigrationV2(
            oldChapters = listOf(oldChapter(1, "٧", read = true)),
            targetSourceKey = target,
            targetRemotePublicationId = "r",
            targetUnits = listOf(RemoteUnitV2("a", "٧", number = 7.0), RemoteUnitV2("b", "٧", number = 7.0)),
        )
        assertEquals(listOf(1L), arabic.droppedChapterIds)
        // A localised or full-width spelling is the same number, under the same uniqueness rule.
        val localised = planExtensionLibraryMigrationV2(
            oldChapters = listOf(oldChapter(1, "第7.5章", read = true), oldChapter(2, "Chapter ７.５", read = true)),
            targetSourceKey = target,
            targetRemotePublicationId = "r",
            targetUnits = listOf(RemoteUnitV2("a", "第7.5章", number = 7.5), RemoteUnitV2("b", "第7.5章", number = 7.5)),
        )
        assertEquals(listOf(1L, 2L), localised.droppedChapterIds)
        val fullWidth = planExtensionLibraryMigrationV2(
            oldChapters = listOf(oldChapter(1, "Chapter ７.５", read = true)),
            targetSourceKey = target,
            targetRemotePublicationId = "r",
            targetUnits = listOf(RemoteUnitV2("a", "Chapter 7.5", number = 7.5)),
        )
        assertTrue(fullWidth.droppedChapterIds.isEmpty(), "Chapter ７.５ is chapter 7.5")
        assertEquals("7.5", unitNumberKey("第7.5章"))
        assertEquals("7", unitNumberKey("Chapter ７"))
        assertEquals("12", unitNumberKey("１２"))
        assertFalse(isNumberOnlyTitle("Chapter 7.5 The Return"))
        // A decimal is read from its digits: no rounding makes it another chapter.
        assertEquals("7.0000000000000001", unitNumberKey("Chapter 7.0000000000000001"))
        assertEquals("7.5", unitNumberKey("Ch. 07.50"))
        assertEquals("7", unitNumberKey("Chapter 7.0"))
    }

    @Test
    fun aFractionalChapterWrittenDifferentlyKeepsItsProgress() {
        val plan = planExtensionLibraryMigrationV2(
            oldChapters = listOf(oldChapter(1, "Chapter 7.5", read = true), oldChapter(2, "Chapter 7")),
            targetSourceKey = target,
            targetRemotePublicationId = "r",
            targetUnits = listOf(RemoteUnitV2("a", "Ch. 7.5"), RemoteUnitV2("b", "Ch. 7")),
        )
        val unitOf = plan.moved.associate { it.id to typedLocalChapterUnitKey(it.url) }
        assertEquals(extensionUnitKey(target, "r", "a"), unitOf[1])
        assertEquals(extensionUnitKey(target, "r", "b"), unitOf[2])
        assertTrue(plan.droppedChapterIds.isEmpty())
    }

    @Test
    fun aFractionalChapterNeverTakesTheWholeChaptersPlace() {
        val plan = planExtensionLibraryMigrationV2(
            oldChapters = listOf(oldChapter(1, "Chapter 7", read = true), oldChapter(2, "Chapter 9.5"), oldChapter(3, "Chapter 8")),
            targetSourceKey = target,
            targetRemotePublicationId = "r",
            // The title the source wrote from its number 7.5; an unnumbered chapter 9; and a chapter
            // the source numbers 8.5 whose title names 8: the stated number decides, so it is no chapter 8.
            targetUnits = listOf(
                RemoteUnitV2("x", numberedUnitTitle(7.5), number = 7.5),
                RemoteUnitV2("y", "Ch. 9"),
                RemoteUnitV2("z", "Chapter 8 Extra", number = 8.5),
            ),
        )
        assertEquals(listOf(1L, 2L, 3L), plan.droppedChapterIds)
        assertNull(unitNumber("Chapter 7.5"))
        assertNull(unitNumber("Ch.17.5 Interlude"))
        assertNull(unitNumber("7.5 Interlude"))
        assertNull(unitNumber("Chapter 7．5"))
        assertEquals(12, unitNumber("Ch. 12. The Beginning"))
    }

    @Test
    fun aDecimalPointKeepsAFractionalTitleApartFromTheWholeChapter() {
        val plan = planExtensionLibraryMigrationV2(
            oldChapters = listOf(oldChapter(1, "Chapter 75", read = true), oldChapter(2, "Chapter 7.5")),
            targetSourceKey = target,
            targetRemotePublicationId = "r",
            targetUnits = listOf(RemoteUnitV2("x", numberedUnitTitle(7.5), number = 7.5)),
        )
        // Chapter 75's read mark never moves to 7.5; the old 7.5 is the one with that title.
        assertEquals(listOf(1L), plan.droppedChapterIds)
        assertEquals(listOf(2L), plan.moved.map { it.id })
        assertNotEquals(normalizedUnitTitle("Chapter 7.5"), normalizedUnitTitle("Chapter 75"))
        assertEquals(normalizedUnitTitle("Chapter 7.5"), normalizedUnitTitle("chapter 7．5"))
        assertEquals("ch12thebeginning", normalizedUnitTitle("Ch. 12. The Beginning"))
        assertEquals("vol2", normalizedUnitTitle("Vol.2"))
        // Digit groups something else parts stay apart: a range never reads as one number.
        assertNotEquals(normalizedUnitTitle("Chapter 7–8: Story"), normalizedUnitTitle("Chapter 78: Story"))
        // Digits beyond the BMP are digits too: `𝟟–𝟠` is no `𝟟𝟠`, and `𝟟` reads as `7`.
        assertNotEquals(normalizedUnitTitle("Chapter 𝟟–𝟠: Story"), normalizedUnitTitle("Chapter 𝟟𝟠: Story"))
        assertEquals(normalizedUnitTitle("Chapter 7: Story"), normalizedUnitTitle("Chapter 𝟟: Story"))
        assertEquals(normalizedUnitTitle("Chapter 7 - 8: Story"), normalizedUnitTitle("chapter 7–8 story"))
        val range = planExtensionLibraryMigrationV2(
            oldChapters = listOf(oldChapter(1, "Chapter 7–8: Story", read = true), oldChapter(2, "Chapter 9-10: Next", read = true)),
            targetSourceKey = target,
            targetRemotePublicationId = "r",
            targetUnits = listOf(RemoteUnitV2("a", "Chapter 78: Story"), RemoteUnitV2("b", "Chapter 9 – 10: Next")),
        )
        // The range's read mark never moves to chapter 78; the same range written otherwise still matches.
        assertEquals(listOf(1L), range.droppedChapterIds)
        assertEquals(listOf(2L), range.moved.map { it.id })
    }

    @Test
    fun unitIdentityDependsOnTheExactSourcePublicationAndUnit() {
        assertEquals(extensionUnitKey(target, "r", "u").publicationKey, extensionPublicationKey(target, "r"))
        assertNotEquals(extensionUnitKey(target, "r", "u"), extensionUnitKey(old, "r", "u"))
        assertNotEquals(extensionUnitKey(target, "r", "u"), extensionUnitKey(target, "r", "v"))
        assertNotEquals(extensionAcquisitionId(target, "r"), extensionAcquisitionId(target, "s"))
    }

    @Test
    fun chapterNumbersAreReadFromCommonTitleForms() {
        assertEquals(12, unitNumber("第十二章 風雨"))
        assertEquals(105, unitNumber("第一百零五话"))
        assertEquals(20, unitNumber("第２０回"))
        assertEquals(3, unitNumber("Chapter 3: Night"))
        assertEquals(42, unitNumber("42 結局"))
        assertNull(unitNumber("序章"))
    }
}
