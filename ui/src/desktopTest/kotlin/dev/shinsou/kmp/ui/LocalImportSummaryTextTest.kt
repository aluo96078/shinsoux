package dev.shinsou.kmp.ui

import dev.shinsou.kmp.contract.ImportedDocument
import dev.shinsou.kmp.contract.LocalBatchImportLog
import dev.shinsou.kmp.contract.LocalImportFailure
import dev.shinsou.kmp.contract.LocalImportResult
import dev.shinsou.kmp.contract.LocalImportSkipReason
import dev.shinsou.kmp.contract.LocalImportSkipped
import dev.shinsou.kmp.contract.ZipNameEncoding
import dev.shinsou.kmp.local.LocalContentImportException
import dev.shinsou.kmp.local.LocalImportFailureReason
import dev.shinsou.kmp.ui.i18n.StringKey
import dev.shinsou.kmp.ui.i18n.shinsouStringsFor
import dev.shinsou.kmp.ui.i18n.text
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** docs/architecture/0011 section 8: the summary of a batch import is told in the user's language, with each failure's name and reason. */
class LocalImportSummaryTextTest {
    private val log = LocalBatchImportLog().apply {
        recordImported(listOf(LocalImportResult(1, 1, "一", 3), LocalImportResult(2, 2, "二", 3)))
        recordFailed(LocalImportFailure("空.zip", LocalContentImportException("“空.zip” contains no books or pictures to import.", reason = LocalImportFailureReason.ARCHIVE_NO_SUPPORTED_CONTENT)))
        recordFailed(LocalImportFailure("壞.epub", LocalContentImportException("Unable to import “壞.epub”: bad", reason = LocalImportFailureReason.INVALID_FORMAT)))
        recordSkipped(LocalImportSkipped("合集.zip › 說明.docx", LocalImportSkipReason.UNSUPPORTED_TYPE))
        recordSkipped(LocalImportSkipped("合集.zip › 舊.zip", LocalImportSkipReason.NESTED_ARCHIVE))
    }

    @Test
    fun theSummaryCountsAndNamesEachFailureAndSkipInTheUsersLanguage() {
        val text = importSummaryText(log, shinsouStringsFor("zh-TW"))
        assertEquals("成功 2 本 · 失敗 2 本 · 略過 2 個", text.counts)
        assertEquals(listOf("空.zip\n壓縮檔中沒有可匯入的書籍或圖片。", "壞.epub\n這個檔案不是可匯入的有效書籍，可能已損毀或使用了不支援的格式。"), text.failed)
        assertEquals(listOf("合集.zip › 說明.docx\n不支援的檔案類型", "合集.zip › 舊.zip\n壓縮檔內的壓縮檔（未解開）"), text.skipped)
    }

    @Test
    fun noSupportedContentHasItsOwnMessageInEveryLanguage() {
        listOf("zh-TW", "zh-CN", "ja", "ko", "fr", "de", "es", "pt", "en").forEach { tag ->
            val strings = shinsouStringsFor(tag)
            val text = importSummaryText(log, strings)
            assertFalse(text.failed.first().contains("damaged"), tag)
            assertTrue(text.failed.first() != text.failed.last().replace("壞.epub", "空.zip"), tag)
        }
    }

    @Test
    fun aLongListIsCutAndSaysHowManyMore() {
        val many = LocalBatchImportLog().apply {
            repeat(IMPORT_SUMMARY_MAX_LINES + 5) { recordSkipped(LocalImportSkipped("f$it.docx", LocalImportSkipReason.UNSUPPORTED_TYPE)) }
        }
        val text = importSummaryText(many, shinsouStringsFor("en"))
        assertEquals(IMPORT_SUMMARY_MAX_LINES + 1, text.skipped.size)
        assertEquals("…and 5 more", text.skipped.last())
    }

    @Test
    fun aSingleBookIsOpenedAtOnceUnlessItsNamesWereGuessedAndTheSummaryOffersAnotherCodePage() {
        val plain = LocalBatchImportLog().apply { recordImported(listOf(LocalImportResult(1, 1, "一", 3))) }
        assertEquals(1L, soleBookToOpen(plain)?.mangaId)
        // Names read by a guessed legacy code page: the summary (with the offer) is shown instead of opening the book.
        val guessed = LocalBatchImportLog().apply {
            recordImported(listOf(LocalImportResult(1, 1, "一", 3)))
            recordLegacyNames()
            recordGuessedNames()
        }
        assertEquals(null, soleBookToOpen(guessed))
        assertTrue(importSummaryText(guessed, shinsouStringsFor("zh-TW")).nameEncoding != null)
        // Names that are not UTF-8 flagged but read as valid UTF-8: the offer exists (a summary with it) but the book still opens.
        val unflagged = LocalBatchImportLog().apply {
            recordImported(listOf(LocalImportResult(1, 1, "一", 3)))
            recordLegacyNames()
        }
        assertEquals(1L, soleBookToOpen(unflagged)?.mangaId)
        assertTrue(importSummaryText(unflagged, shinsouStringsFor("zh-TW")).nameEncoding != null)
    }

    @Test
    fun aRetryKeepsTheOptionsOfTheImportItRetries() {
        LocalImportActivity.rememberImportOptions(syncContentBodies = true, chooseTextEncoding = true)
        LocalImportActivity.retryWithNameEncoding(ZipNameEncoding.GBK)
        assertEquals(true, LocalImportActivity.importOptions.syncContentBodies)
        assertEquals(true, LocalImportActivity.importOptions.chooseTextEncoding)
        LocalImportActivity.takeNameEncodingRetry()
        LocalImportActivity.rememberImportOptions(syncContentBodies = false, chooseTextEncoding = false)
    }

    @Test
    fun aBatchIsSeveralFilesOrAZip() {
        fun doc(name: String) = ImportedDocument(name, ByteArray(1))
        assertFalse(isBatchImport(listOf(doc("a.txt"))))
        assertTrue(isBatchImport(listOf(doc("a.cbz"))), "a CBZ is a batch too: its summary offers another code page for its names")
        assertTrue(isBatchImport(listOf(doc("a.ZIP"))))
        assertTrue(isBatchImport(listOf(doc("a.txt"), doc("b.epub"))))
    }

    @Test
    fun everyReasonOfAnArchiveEntryAndEverySkipReasonIsToldInEveryLanguageAndAnUnknownFailureIsNeverTold_inItsOwnEnglishWords() {
        val tooLarge = dev.shinsou.kmp.contract.ImportedDocumentTooLargeException("“大.epub” is 9 GiB, over the limit.", "大.epub", 9L shl 30, 1L shl 30)
        val reasons = LocalBatchImportLog().apply {
            recordFailed(LocalImportFailure("連結.txt", LocalContentImportException("link", reason = LocalImportFailureReason.ARCHIVE_ENTRY_SYMLINK)))
            recordFailed(LocalImportFailure("重名.txt", LocalContentImportException("dup", reason = LocalImportFailureReason.ARCHIVE_ENTRY_DUPLICATE)))
            recordFailed(LocalImportFailure("壞.txt", LocalContentImportException("bad", reason = LocalImportFailureReason.ARCHIVE_ENTRY_CORRUPT)))
            recordFailed(LocalImportFailure("大.epub", tooLarge))
            recordFailed(LocalImportFailure("寫不進.txt", java.io.IOException("No space left on device: /data/user/0/dev.shinsou/files/scratch-1.tmp")))
            recordSkipped(LocalImportSkipped("a.zip › 說明.txt", LocalImportSkipReason.NOTE_TEXT))
            recordSkipped(LocalImportSkipped("a.zip › 壞.jpg", LocalImportSkipReason.INVALID_ENTRY))
            recordSkipped(LocalImportSkipped("副本.txt", LocalImportSkipReason.DUPLICATE))
        }
        listOf("zh-TW", "zh-CN", "ja", "ko", "fr", "de", "es", "pt", "en").forEach { tag ->
            val text = importSummaryText(reasons, shinsouStringsFor(tag))
            // Each is told by a message of its own, in the language; none quotes the machine's words or paths.
            assertEquals(5, text.failed.map { it.substringAfter('\n') }.toSet().size, tag)
            assertEquals(3, text.skipped.map { it.substringAfter('\n') }.toSet().size, tag)
            (text.failed + text.skipped).forEach { line ->
                assertFalse(line.contains("No space left") || line.contains("/data/user"), "$tag: $line")
            }
        }
        val zh = importSummaryText(reasons, shinsouStringsFor("zh-TW"))
        assertEquals("寫不進.txt\n無法匯入這個檔案（發生未預期的錯誤）。", zh.failed.last())
        assertEquals("副本.txt\n這一批已匯入過（同一本書）", zh.skipped.last())
    }

    @Test
    fun theSummaryOffersToReadTheNamesAsAnotherCodePageOnlyWhenTheyNeededOneAndTellsWhichIsInUse() {
        // Nothing to offer: the names of the ZIPs were UTF-8 (or there was no ZIP).
        assertEquals(null, importSummaryText(log, shinsouStringsFor("zh-TW")).nameEncoding)
        val legacy = LocalBatchImportLog().apply {
            recordImported(listOf(LocalImportResult(1, 1, "亂碼", 3)))
            recordLegacyNames()
        }
        listOf("zh-TW", "zh-CN", "ja", "ko", "fr", "de", "es", "pt", "en").forEach { tag ->
            val offer = checkNotNull(importSummaryText(legacy, shinsouStringsFor(tag)).nameEncoding) { tag }
            assertEquals(ZipNameEncoding.entries, offer.options.map { it.encoding }, tag)
            assertEquals(listOf(ZipNameEncoding.AUTO), offer.options.filter { it.selected }.map { it.encoding }, tag)
            assertEquals(ZipNameEncoding.entries.size, offer.options.map { it.label }.distinct().size, "each encoding has its own label in $tag")
            assertTrue(offer.heading.isNotBlank() && offer.hint.isNotBlank(), tag)
        }
        assertEquals("自動", checkNotNull(importSummaryText(legacy, shinsouStringsFor("zh-TW")).nameEncoding).options.first().label)
        // One that was chosen is marked, and the offer stays so that it can be changed again.
        val chosen = LocalBatchImportLog().apply { recordNameEncoding(ZipNameEncoding.SHIFT_JIS) }
        assertEquals(listOf(ZipNameEncoding.SHIFT_JIS), checkNotNull(importSummaryText(chosen, shinsouStringsFor("en")).nameEncoding).options.filter { it.selected }.map { it.encoding })
    }

    @Test
    fun choosingAnEncodingInTheSummaryClosesItAndAsksThePickerToOpenAgainWithIt() {
        LocalImportActivity.showSummary(LocalBatchImportLog())
        LocalImportActivity.retryWithNameEncoding(ZipNameEncoding.BIG5)
        assertEquals(null, LocalImportActivity.summary)
        assertEquals(ZipNameEncoding.BIG5, LocalImportActivity.takeNameEncodingRetry())
        assertEquals(null, LocalImportActivity.takeNameEncodingRetry(), "asked once")
    }
}

/**
 * docs/reports/0013 section 9.H, round 4 finding 9: the request to read the names as another code page is handled by the app, kept while another long work
 * runs, and let go only when the picker starts.
 */
class LocalImportNameEncodingRetryTest {
    private fun step(
        requested: Boolean = true,
        unlocked: Boolean = true,
        launching: Boolean = false,
        importRunning: Boolean = false,
        otherWorkRunning: Boolean = false,
        toldWaiting: Boolean = false,
    ) = nameEncodingRetryStep(NameEncodingRetryInputs(requested, unlocked, launching, importRunning, otherWorkRunning, toldWaiting))

    @Test
    fun theRequestStartsAtOnceWhenNothingRunsAndWaitsOtherwiseTellingTheUserOnce() {
        assertEquals(NameEncodingRetryStep.START, step())
        assertEquals(NameEncodingRetryStep.NOTHING, step(requested = false))
        assertEquals(NameEncodingRetryStep.NOTHING, step(unlocked = false))
        assertEquals(NameEncodingRetryStep.NOTHING, step(launching = true), "the picker is on its way: not asked for twice")
        assertEquals(NameEncodingRetryStep.WAIT, step(importRunning = true), "the import that showed the summary has not let go")
        assertEquals(NameEncodingRetryStep.WAIT_AND_TELL, step(otherWorkRunning = true))
        assertEquals(NameEncodingRetryStep.WAIT, step(otherWorkRunning = true, toldWaiting = true))
        assertEquals(NameEncodingRetryStep.START, step(toldWaiting = true), "when the other work has ended the request starts")
    }

    @Test
    fun theRequestIsKeptUntilThePickerStartsAndOnlyThenLetGo() {
        LocalImportActivity.takeNameEncodingRetry()
        LocalImportActivity.retryWithNameEncoding(ZipNameEncoding.SHIFT_JIS)
        assertEquals(ZipNameEncoding.SHIFT_JIS, LocalImportActivity.nameEncodingRetry)
        LocalImportActivity.nameEncodingRetryLaunching = true
        assertEquals(ZipNameEncoding.SHIFT_JIS, LocalImportActivity.nameEncodingRetry, "asking for the picker does not let it go")
        assertEquals(ZipNameEncoding.SHIFT_JIS, LocalImportActivity.takeNameEncodingRetry(), "the picker starting does")
        assertEquals(null, LocalImportActivity.nameEncodingRetry)
        assertFalse(LocalImportActivity.nameEncodingRetryLaunching)
    }

    @Test
    fun theNoticeAndItsActionAreTranslatedInEveryLanguage() {
        val english = shinsouStringsFor("en")
        listOf("zh-TW", "zh-CN", "ja", "ko", "fr", "de", "es", "pt").forEach { tag ->
            val strings = shinsouStringsFor(tag)
            listOf(
                StringKey.IMPORT_NAME_ENCODING_NOTICE,
                StringKey.IMPORT_NAME_ENCODING_ACTION,
                StringKey.IMPORT_NAME_ENCODING_WAITING,
            ).forEach { key ->
                val text = strings.text(key)
                assertTrue(text.isNotBlank() && text != english.text(key), "$tag $key")
            }
        }
    }
}
