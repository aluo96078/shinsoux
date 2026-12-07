package dev.shinsou.kmp.local

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.shinsou.kmp.content.ContentFoundationRuntime
import dev.shinsou.kmp.content.transaction.ContentSyncMode
import dev.shinsou.kmp.contract.ImportedDocument
import dev.shinsou.kmp.crypto.Sha256
import dev.shinsou.kmp.data.ShinsouRepository
import dev.shinsou.kmp.files.DesktopAppFileSystem
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest

/** docs/reports/0013 section 9.O: the decoding of the other readings of a text (to find the titles they hold) lets a cancellation through. */
class LocalTextResolverCancellationTest {
    @Test
    fun aCancellationWhileTheOtherReadingsAreDecodedGoesOn() = runTest {
        val root = Files.createTempDirectory("shinsou-resolver-cancel")
        val driver = JdbcSqliteDriver("jdbc:sqlite:${root.resolve("content.sqlite").toAbsolutePath()}")
        try {
            val foundation = ContentFoundationRuntime(driver, syncModeProvider = { ContentSyncMode.V2_ACTIVE })
            // The store holds a text, so the other readings of a file are looked at.
            LocalContentManager(ShinsouRepository(), DesktopAppFileSystem(root.resolve("files")), contentFoundation = foundation)
                .importLocalDocuments(listOf(ImportedDocument("held.txt", LocalZipBooksImportTest.novel(9).encodeToByteArray())))
            val resolver = LocalTypedContentController(foundation, null, { 1 }).textResolver
            val bytes = LocalZipBooksImportTest.novel(1).encodeToByteArray()
            val text = TextToResolve("a.txt", bytes, "local-plain_text:sha256:${Sha256.hex(bytes)}")
            val memo = TextDecodeMemo()
            // The reading the import goes on with is decoded (and kept) first; only the other readings are left to decode.
            resolver.resolve(text, LocalTextEncodingRequest(), LibraryLookup({ true }, probeSplits = false), {}, memo)

            assertFailsWith<CancellationException> {
                resolver.resolve(text, LocalTextEncodingRequest(), LibraryLookup({ true }, probeSplits = true), { throw CancellationException("cancelled") }, memo)
            }
        } finally {
            driver.close()
            root.toFile().deleteRecursively()
        }
    }
}
