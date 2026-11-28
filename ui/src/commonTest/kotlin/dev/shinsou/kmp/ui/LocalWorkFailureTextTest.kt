package dev.shinsou.kmp.ui

import dev.shinsou.kmp.content.acquisition.EpubAcquisitionException
import dev.shinsou.kmp.content.acquisition.TextSplitTooLargeException
import dev.shinsou.kmp.contract.ImportedDocumentLimits
import dev.shinsou.kmp.contract.ImportedDocumentTooLargeException
import dev.shinsou.kmp.contract.InsufficientStorageException
import dev.shinsou.kmp.contract.requireImportedDocumentSize
import dev.shinsou.kmp.contract.requireStorageForImport
import dev.shinsou.kmp.local.LocalContentImportException
import dev.shinsou.kmp.local.LocalEpubDocumentTooLargeException
import dev.shinsou.kmp.local.LocalImportFailureReason
import dev.shinsou.kmp.ui.i18n.shinsouStringsFor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * docs/architecture/0011 stage S8: the messages of a failed import are the user's language and carry the numbers the exception holds,
 * chosen by the exception's type and its reason code, never by its English text (which may quote the user's files).
 */
class LocalWorkFailureTextTest {
    private val zhTw = shinsouStringsFor("zh-TW")
    private val english = shinsouStringsFor("en")
    private val gib = 1024L * 1024 * 1024

    private fun storage(): InsufficientStorageException = assertFailsWith<InsufficientStorageException> {
        requireStorageForImport("故事.txt", requiredBytes = 3 * gib + gib / 2, availableBytes = gib, reserveBytes = 0)
    }

    @Test
    fun noRoomNamesTheFileAndHowMuchIsNeededAndFree() {
        assertEquals(
            "可用空間不足，無法匯入「故事.txt」：約需要 3.5 GiB，目前只剩 1.0 GiB。請先釋出一些空間再重新匯入。",
            localWorkFailureText(storage(), zhTw),
        )
        assertEquals(
            "Not enough free space to import “故事.txt”: it needs about 3.5 GiB and only 1.0 GiB is free. Free some space and import it again.",
            localWorkFailureText(storage(), english),
        )
    }

    @Test
    fun noRoomIsFoundThroughTheCausesOfAWrappingException() {
        val wrapped = LocalContentImportException("Unable to import typed document “故事.txt”: not enough", storage(), LocalImportFailureReason.INSUFFICIENT_STORAGE)
        assertTrue(localWorkFailureText(wrapped, zhTw)!!.contains("3.5 GiB"))
    }

    @Test
    fun aFileOverItsLimitNamesTheFileItsSizeAndTheLimit() {
        val limits = ImportedDocumentLimits(maxBytesPerFile = 64L * 1024 * 1024, maxBytesByExtension = mapOf("txt" to 8 * gib), randomAccessExtensions = setOf("txt"))
        val failure = assertFailsWith<ImportedDocumentTooLargeException> { requireImportedDocumentSize("巨著.txt", 9 * gib, limits) }
        assertEquals("「巨著.txt」大小為 9.0 GiB，超過這類檔案 8.0 GiB 的上限。", localWorkFailureText(failure, zhTw))
        val batch = assertFailsWith<ImportedDocumentTooLargeException> {
            requireImportedDocumentSize("a.jpg", 1, ImportedDocumentLimits(100, 100), previouslyAcceptedBytes = 101)
        }
        assertEquals("選取的檔案合計超過單次匯入 0 KiB 的上限。", localWorkFailureText(batch, zhTw))
    }

    @Test
    fun aPageOverWhatTheLayoutShowsNamesThePageAndSaysWhetherRichTextHelps() {
        val withRich = LocalEpubDocumentTooLargeException("m", "書.epub", "OEBPS/ch1.xhtml", 12L * 1024 * 1024, 8L * 1024 * 1024, richTextBlocked = false)
        val text = localWorkFailureText(withRich, zhTw)!!
        assertTrue("OEBPS/ch1.xhtml" in text && "12 MiB" in text && "8 MiB" in text, text)
        assertFalse("也無法改以富文字閱讀" in text)
        val noRich = LocalEpubDocumentTooLargeException("m", "書.epub", "OEBPS/ch1.xhtml", 100L * 1024 * 1024, 8L * 1024 * 1024, richTextBlocked = true)
        assertTrue("也無法改以富文字閱讀" in localWorkFailureText(noRich, zhTw)!!)
        assertEquals(LocalImportFailureReason.FILE_TOO_LARGE, noRich.reason)
    }

    @Test
    fun aParagraphTooLongAndAPackagePartTooLargeCarryTheirNumbers() {
        val line = EpubAcquisitionException.LineTooLong("OEBPS/a.xhtml", 33_554_433, 33_554_432)
        assertEquals(
            "頁面 OEBPS/a.xhtml 有單一段落長達 33554433 個字元以上，超過一個段落 33554432 個字元的上限。",
            localWorkFailureText(line, zhTw),
        )
        val part = EpubAcquisitionException.XmlPartTooLarge("OEBPS/content.opf", 70L * 1024 * 1024, 64L * 1024 * 1024)
        assertEquals("EPUB 的部件 OEBPS/content.opf 大小為 70 MiB，超過這類部件 64 MiB 的上限。", localWorkFailureText(part, zhTw))
    }

    @Test
    fun aSplitTooLargeToStoreSaysHowMuchOverTheLimit() {
        val text = localWorkFailureText(TextSplitTooLargeException(5_000_000, 4_000_000), zhTw)!!
        assertTrue("5000000" in text && "4000000" in text, text)
    }

    @Test
    fun everyReasonCodeHasAMessageInTheUsersLanguageNotTheEnglishOne() {
        val cases = mapOf(
            LocalImportFailureReason.OUT_OF_MEMORY to "記憶體不足",
            LocalImportFailureReason.FILE_TOO_LARGE to "超出了書庫的某項上限",
            LocalImportFailureReason.INVALID_FORMAT to "不是可匯入的有效書籍",
            LocalImportFailureReason.INSUFFICIENT_STORAGE to "可用空間不足",
            LocalImportFailureReason.HELD_PLAN_CHANGED to "原本的分章無法照原樣補回",
        )
        cases.forEach { (reason, expected) ->
            val failure = LocalContentImportException("English detail the user must not see: “secret.txt”", null, reason)
            val text = assertNotNull(localWorkFailureText(failure, zhTw))
            assertTrue(expected in text, "$reason: $text")
            assertFalse("secret.txt" in text, "$reason quotes the file")
        }
    }

    @Test
    fun anOutOfMemoryErrorIsToldWithoutJavaHeapSpace() {
        val text = localWorkFailureText(OutOfMemoryError("Java heap space"), zhTw)!!
        assertFalse("heap" in text)
        assertTrue("記憶體不足" in text)
    }

    @Test
    fun aMessageOfOurOwnThatHasATranslationIsTranslatedAndAnUnknownOneIsQuotedUnderALocalizedLead() {
        val restored = LocalContentImportException("The library was restored during the import. Import the files again.")
        assertEquals("匯入期間書庫被還原了，請重新匯入檔案。", localWorkFailureText(restored, zhTw))
        val other = LocalContentImportException("Something we have no translation for")
        assertEquals("無法完成操作：Something we have no translation for", localWorkFailureText(other, zhTw))
    }

    @Test
    fun aFailureThatIsNotAboutLocalContentIsLeftToTheCaller() {
        assertNull(localWorkFailureText(IllegalStateException("boom"), zhTw))
        assertNull(localWorkFailureText(RuntimeException("network"), english))
    }

    @Test
    fun everyKindOfAFailedReadOfAPickedFileIsToldInTheUsersLanguageWithItsName() {
        val expected = mapOf(
            dev.shinsou.kmp.contract.ImportedDocumentReadKind.UNREADABLE to "無法讀取「故事.txt」。",
            dev.shinsou.kmp.contract.ImportedDocumentReadKind.CANNOT_OPEN to "無法開啟「故事.txt」，請重新選擇。",
            dev.shinsou.kmp.contract.ImportedDocumentReadKind.CHANGED to "「故事.txt」在匯入過程中被更動了，請重新選擇檔案。",
            dev.shinsou.kmp.contract.ImportedDocumentReadKind.SIZE_UNKNOWN to "無法得知「故事.txt」的大小，請選擇可讀取大小資訊的檔案。",
            dev.shinsou.kmp.contract.ImportedDocumentReadKind.NOT_A_FILE to "「故事.txt」不是可讀取的一般檔案。",
            dev.shinsou.kmp.contract.ImportedDocumentReadKind.TOO_LARGE_FOR_MEMORY to "「故事.txt」太大，無法整份讀入記憶體。",
            dev.shinsou.kmp.contract.ImportedDocumentReadKind.INVALID_PROVIDER to "文件提供者回傳的資料與檔案不符，請再試一次。",
        )
        expected.forEach { (kind, text) ->
            val failure = dev.shinsou.kmp.contract.ImportedDocumentReadException("English “secret”", kind = kind, documentName = "故事.txt")
            assertEquals(text, localWorkFailureText(failure, zhTw), "$kind")
        }
        // A kind nothing is known of is left to the caller (its message).
        assertNull(localWorkFailureText(dev.shinsou.kmp.contract.ImportedDocumentReadException("x"), zhTw))
        // A read whose file is not named is still told.
        val unnamed = dev.shinsou.kmp.contract.ImportedDocumentReadException("x", kind = dev.shinsou.kmp.contract.ImportedDocumentReadKind.CHANGED)
        assertEquals("選取的檔案在匯入過程中被更動了，請重新選擇。", localWorkFailureText(unnamed, zhTw))
    }

    @Test
    fun theReadsTheDomainChecksThrowTheirKindAndTheName() {
        val declaredUnknown = assertFailsWith<dev.shinsou.kmp.contract.ImportedDocumentReadException> {
            requireImportedDocumentSize("書.txt", null, ImportedDocumentLimits(100))
        }
        assertEquals(dev.shinsou.kmp.contract.ImportedDocumentReadKind.SIZE_UNKNOWN, declaredUnknown.kind)
        assertEquals("書.txt", declaredUnknown.documentName)
        val shrunk = assertFailsWith<dev.shinsou.kmp.contract.ImportedDocumentReadException> {
            dev.shinsou.kmp.contract.readBoundedImportedBytes("書.txt", 10, ImportedDocumentLimits(100)) { _, _, _ -> -1 }
        }
        assertEquals(dev.shinsou.kmp.contract.ImportedDocumentReadKind.CHANGED, shrunk.kind)
        val broken = assertFailsWith<dev.shinsou.kmp.contract.ImportedDocumentReadException> {
            dev.shinsou.kmp.contract.readBoundedImportedBytes("書.txt", 10, ImportedDocumentLimits(100)) { _, _, _ -> error("io") }
        }
        assertEquals(dev.shinsou.kmp.contract.ImportedDocumentReadKind.UNREADABLE, broken.kind)
        assertEquals("書.txt", broken.documentName)
    }

    @Test
    fun theOtherMessagesOfOurOwnWithANameAreToldWithTheName() {
        fun told(message: String) = localWorkFailureText(LocalContentImportException(message), zhTw)
        assertEquals("不支援的檔案類型：a.doc", told("Unsupported local file type: a.doc"))
        assertEquals("不支援的圖片類型：tga", told("Unsupported local image type: tga"))
        assertEquals("圖片是空的：a.png", told("Image is empty: a.png"))
        assertEquals("為「書」選的分章方式無效。", told("The chapter split chosen for “書” is not valid."))
        assertEquals("匯入 TXT 與 EPUB 需要共用的內容資料庫，此平台沒有提供。", told("TXT/EPUB import requires the shared content database on this platform."))
        assertEquals("無法匯入或儲存「書」。 something", told("Unable to import typed document “書”: something").orEmpty().replace("。something", "。 something"))
        assertTrue("書" in told("Unable to save local manga “書”.").orEmpty())
        val unavailable = dev.shinsou.kmp.local.LocalContentUnavailableException("The stored chapters do not match their split.")
        assertEquals("已儲存的章節與其分章方式不一致，請重新匯入這本書。", localWorkFailureText(unavailable, zhTw))
        assertTrue("無法開啟" in localWorkFailureText(dev.shinsou.kmp.local.LocalContentUnavailableException("Local pages for “x” are missing"), zhTw).orEmpty())
        assertTrue("太大" in localWorkFailureText(dev.shinsou.kmp.content.blob.ContentBlobStoreException.ReadBoundExceeded(9, 1), zhTw).orEmpty())
    }
}
