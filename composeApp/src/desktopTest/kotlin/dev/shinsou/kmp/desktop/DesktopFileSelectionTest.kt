package dev.shinsou.kmp.desktop

import dev.shinsou.kmp.contract.ImportedDocumentLimits
import dev.shinsou.kmp.contract.ImportedDocumentReadException
import dev.shinsou.kmp.contract.ImportedDocumentReadKind
import dev.shinsou.kmp.contract.ImportedDocumentTooLargeException
import dev.shinsou.kmp.contract.PickedDocument
import dev.shinsou.kmp.contract.readOrThrow
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import dev.shinsou.kmp.files.DesktopPlatform

class DesktopFileSelectionTest {
    @Test
    fun pickerResultsAreValidatedAfterNativeSelection() {
        val files = listOf(
            Path.of("/selected/volume.cbz"),
            Path.of("/selected/notes.txt"),
            Path.of("/selected/ARCHIVE.PDF"),
            Path.of("/selected/no-extension"),
        )

        val accepted = filterAcceptedFileSelections(files, setOf(".cbz", "pdf"))

        assertEquals(listOf(files[0], files[2]), accepted)
    }

    @Test
    fun invalidSingleSelectionIsRejectedInsteadOfBeingRead() {
        val accepted = filterAcceptedFileSelections(
            files = listOf(Path.of("/selected/not-a-backup.exe")),
            acceptedExtensions = setOf("json"),
        )

        assertTrue(accepted.isEmpty())
    }

    @Test
    fun unrestrictedPickerPreservesAllSelections() {
        val files = listOf(Path.of("/selected/one"), Path.of("/selected/two.anything"))

        assertEquals(files, filterAcceptedFileSelections(files, emptySet()))
    }

    @Test
    fun desktopSecurityExplanationsDoNotClaimTheHostIsMacOs() {
        val services = DesktopAppServices(
            closeApplication = {},
            platform = DesktopPlatform.WINDOWS,
        )

        assertEquals(
            "Device authentication is unavailable on this platform.",
            services.securityCapabilities.appLock.unavailableReason,
        )
        assertEquals(
            "Secure-screen protection is unavailable on this platform.",
            services.securityCapabilities.secureScreen.unavailableReason,
        )
    }

    @Test
    fun aPickedFileThatCannotBeReadIsRejectedWithItsReasonAndTheOthersAreStillRead() {
        val directory = Files.createTempDirectory("shinsou-pick")
        try {
            val good = directory.resolve("好.txt").also { Files.writeString(it, "hello") }
            val tooLarge = directory.resolve("大.epub").also { Files.write(it, ByteArray(64)) }
            val missing = directory.resolve("不見了.txt")
            val other = directory.resolve("另一本.txt").also { Files.writeString(it, "world") }
            val services = DesktopAppServices(closeApplication = {}, platform = DesktopPlatform.WINDOWS)

            val results = services.readPickedFiles(listOf(good, tooLarge, missing, other), ImportedDocumentLimits(maxBytesPerFile = 16))

            assertEquals(listOf("好.txt", "大.epub", "不見了.txt", "另一本.txt"), results.map { (it as? PickedDocument.Read)?.document?.name ?: (it as PickedDocument.Rejected).name })
            assertEquals(listOf(true, false, false, true), results.map { it is PickedDocument.Read })
            val large = (results[1] as PickedDocument.Rejected).error as ImportedDocumentTooLargeException
            assertEquals(64L, large.byteSize)
            assertEquals(ImportedDocumentReadKind.NOT_A_FILE, ((results[2] as PickedDocument.Rejected).error as ImportedDocumentReadException).kind)
            assertEquals("world", (results[3] as PickedDocument.Read).document.contents.decodeToString())
            // The all-or-nothing form of the pick (the old one) still throws what went wrong, after closing what it read.
            assertFailsWith<ImportedDocumentTooLargeException> { results.readOrThrow() }
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun theBytesAFileAddsToTheBatchAreCountedOnlyWhenItWasRead() {
        val directory = Files.createTempDirectory("shinsou-pick-total")
        try {
            val first = directory.resolve("一.json").also { Files.write(it, ByteArray(10)) }
            val second = directory.resolve("二.json").also { Files.write(it, ByteArray(10)) }
            val third = directory.resolve("三.json").also { Files.write(it, ByteArray(4)) }
            val services = DesktopAppServices(closeApplication = {}, platform = DesktopPlatform.WINDOWS)
            // 16 bytes held at most in all: the second does not fit beside the first, the third does.
            val results = services.readPickedFiles(listOf(first, second, third), ImportedDocumentLimits(maxBytesPerFile = 16, maxTotalBytes = 16))
            assertEquals(listOf(true, false, true), results.map { it is PickedDocument.Read })
            results.filterIsInstance<PickedDocument.Read>().forEach { it.document.close() }
        } finally {
            directory.toFile().deleteRecursively()
        }
    }
}
