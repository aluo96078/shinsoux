package dev.shinsou.kmp.ui.work

import dev.shinsou.kmp.contract.LocalWorkKind
import dev.shinsou.kmp.contract.LocalWorkPhase
import dev.shinsou.kmp.contract.LocalWorkProgress
import dev.shinsou.kmp.contract.LocalWorkUnit
import dev.shinsou.kmp.ui.i18n.StringKey
import dev.shinsou.kmp.ui.i18n.authoredMessage
import dev.shinsou.kmp.ui.i18n.shinsouStringsFor
import dev.shinsou.kmp.ui.i18n.text
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The words of the long local work (docs/architecture/0011 stage S8): sizes, stages, progress lines, the notification, and the tables. */
class LocalWorkTextTest {
    private val zhTw = shinsouStringsFor("zh-TW")
    private val english = shinsouStringsFor("en")

    private val languages = mapOf(
        "zh-TW" to "zh-TW", "zh-CN" to "zh-CN", "ja" to "ja", "ko" to "ko", "fr" to "fr", "de" to "de", "es" to "es", "pt" to "pt",
    )

    /** The keys stage S8 added: every one of them has an entry in every language, none is left to fall back to English. */
    private val stageS8Keys: List<StringKey> = StringKey.entries.filter { key ->
        val name = key.name
        name.startsWith("WORK_") || name.startsWith("INTERRUPTED_IMPORT_") || name.startsWith("IMPORT_ERROR_") ||
            name.startsWith("IMPORT_SUMMARY_") || name.startsWith("IMPORT_SKIP_") ||
            name in setOf(
                "BACKUP_OMITTED_TITLE", "BACKUP_OMITTED_BODY", "BACKUP_OMITTED_MORE", "BACKUP_RESTORED_WITHOUT_TEXT",
                "BACKUP_REVIEW_WITHOUT_TEXT", "BACKUP_NEWER_FORMAT", "BOOK_NEEDS_REIMPORT", "SPLIT_MODE_BY_SIZE_ONLY",
                "SPLIT_LARGE_NOTE", "EPUB_READ_AS_TEXT_UNAVAILABLE", "READER_CONTENT_TOO_LARGE", "READER_LOCAL_UNAVAILABLE",
            )
    }

    @Test
    fun everyKeyOfTheStageHasAnEntryInEveryLanguage() {
        assertTrue(stageS8Keys.size >= 60, "found ${stageS8Keys.size} keys")
        val missing = languages.flatMap { (language, tag) ->
            val table = shinsouStringsFor(tag).table
            stageS8Keys.filter { it !in table }.map { "$language is missing ${it.name}" }
        }
        assertEquals(emptyList(), missing)
    }

    @Test
    fun noTranslationOfTheStageIsLeftInEnglishOrEmpty() {
        val sameAsEnglish = languages.flatMap { (language, tag) ->
            val table = shinsouStringsFor(tag).table
            // A few texts are the same word in some languages ("{0} / {1}", numbers); only a real sentence must differ.
            stageS8Keys.filter { it.english.length > 12 && table[it] == it.english }.map { "$language ${it.name}" }
        }
        assertEquals(emptyList(), sameAsEnglish)
        languages.values.forEach { tag -> stageS8Keys.forEach { key -> assertTrue(shinsouStringsFor(tag).text(key, 1, 2, 3, 4).isNotBlank(), "$tag ${key.name}") } }
    }

    @Test
    fun theNewerFormatRefusalIsAnAuthoredMessageInEveryLanguage() {
        val message = "This backup was made by a newer version of Shinsou X. Update the app, then try again."
        languages.values.forEach { tag ->
            val shown = shinsouStringsFor(tag).authoredMessage(message)
            assertTrue(shown != null && shown != message, "$tag shows the English message")
        }
    }

    @Test
    fun sizesReadAsAPersonReadsThem() {
        assertEquals("0 KiB", formatWorkBytes(0))
        assertEquals("512 KiB", formatWorkBytes(512L * 1024))
        assertEquals("5 MiB", formatWorkBytes(5L * 1024 * 1024))
        assertEquals("1.5 GiB", formatWorkBytes(1_610_612_736L))
        assertEquals("3.4 GiB", formatWorkBytes((3.4 * 1024 * 1024 * 1024).toLong()))
        assertEquals("0 KiB", formatWorkBytes(-5))
    }

    @Test
    fun theStageAndHowFarItIsAreNamedInTheUsersLanguage() {
        val reading = LocalWorkProgress(LocalWorkPhase.READING_FILE, LocalWorkUnit.BYTES, 1_610_612_736L, 3_650_722_201L)
        assertEquals("讀取檔案", zhTw.workPhase(reading.phase))
        assertEquals("1.5 GiB / 3.4 GiB", zhTw.workProgressLine(reading))
        assertEquals("Reading the file", english.workPhase(reading.phase))
        assertEquals("1.5 GiB of 3.4 GiB", english.workProgressLine(reading))
        val chapters = LocalWorkProgress(LocalWorkPhase.SAVING_CHAPTERS, LocalWorkUnit.CHAPTERS, 12, 340)
        assertEquals("第 12 / 340 章", zhTw.workProgressLine(chapters))
        assertEquals("Chapter 12 of 340", english.workProgressLine(chapters))
        assertEquals("2.0 GiB read", english.workProgressLine(LocalWorkProgress(LocalWorkPhase.EXTRACTING_TEXT, LocalWorkUnit.BYTES, 2L * 1024 * 1024 * 1024)))
        assertNull(zhTw.workProgressLine(LocalWorkProgress(LocalWorkPhase.FINISHING)))
        assertNull(zhTw.workProgressLine(LocalWorkProgress(LocalWorkPhase.FINDING_CHAPTERS, LocalWorkUnit.CHAPTERS, 0, 0)))
    }

    @Test
    fun everyKindAndPhaseHasAWordInEveryLanguage() {
        languages.values.forEach { tag ->
            val strings = shinsouStringsFor(tag)
            LocalWorkKind.entries.forEach { kind -> assertTrue(strings.workTitle(kind, "書").isNotBlank(), "$tag $kind") }
            LocalWorkPhase.entries.forEach { phase -> assertNotEquals("", strings.workPhase(phase), "$tag $phase") }
        }
        assertEquals("正在匯入「故事.txt」", zhTw.workTitle(LocalWorkKind.IMPORT, "故事.txt"))
    }

    @Test
    fun aBatchImportIsNamedByTheBookItIsIn() {
        val state = LocalWorkState(
            id = 1, kind = LocalWorkKind.IMPORT, name = "合集.zip",
            progress = LocalWorkProgress(LocalWorkPhase.SAVING_CHAPTERS, LocalWorkUnit.CHAPTERS, 5, 8, batchIndex = 2, batchTotal = 7, batchName = "合集.zip › 第二本.txt"),
            startedAtEpochMillis = 0, cancellable = true,
        )
        assertEquals("第 2/7 本：合集.zip › 第二本.txt", zhTw.workHeadline(state))
        assertEquals("Book 2 of 7: 合集.zip › 第二本.txt", english.workHeadline(state))
        // The numbers next to it are the book's own.
        assertEquals("第 5 / 8 章", zhTw.workProgressLine(state.progress))
        assertEquals("第 2/7 本：合集.zip › 第二本.txt", zhTw.notificationTextOf(state).title)
        // Outside a batch, and in a batch of one, the title is the work's.
        assertEquals("正在匯入「故事.txt」", zhTw.workHeadline(state.copy(name = "故事.txt", progress = state.progress.copy(batchIndex = 0, batchTotal = 0, batchName = null))))
        assertEquals("正在匯入「單本.txt」", zhTw.workHeadline(state.copy(progress = state.progress.copy(batchIndex = 1, batchTotal = 1, batchName = "單本.txt"))))
    }

    @Test
    fun anImportThatContinuesAnEarlierOneSaysSo() {
        val progress = LocalWorkProgress(LocalWorkPhase.SAVING_CHAPTERS, LocalWorkUnit.CHAPTERS, 5, 8, resumedChapters = 3)
        assertEquals("接續上次未完成的匯入（已有 3 章先存好了）。", zhTw.workResumedLine(progress))
        assertNull(zhTw.workResumedLine(progress.copy(resumedChapters = 0)))
    }

    @Test
    fun theNotificationCarriesTheTitleTheStageThePercentAndACancelButton() {
        val work = LocalWorkState(
            id = 1, kind = LocalWorkKind.IMPORT, name = "故事.txt",
            progress = LocalWorkProgress(LocalWorkPhase.SAVING_CHAPTERS, LocalWorkUnit.CHAPTERS, 5, 8, resumedChapters = 2),
            startedAtEpochMillis = 0, cancellable = true,
        )
        val text = zhTw.notificationTextOf(work)
        assertEquals("正在匯入「故事.txt」", text.title)
        assertEquals("儲存章節 · 第 5 / 8 章 · 接續上次（已保留 2 章）", text.text)
        assertEquals(62, text.percent)
        assertEquals("取消", text.cancelLabel)
        assertEquals("正在取消…", zhTw.notificationTextOf(work.copy(cancelRequested = true)).cancelLabel)
        assertNull(zhTw.notificationTextOf(work.copy(cancellable = false)).cancelLabel)
        assertNull(zhTw.notificationTextOf(work.copy(progress = LocalWorkProgress(LocalWorkPhase.PREPARING))).percent)
    }
}
