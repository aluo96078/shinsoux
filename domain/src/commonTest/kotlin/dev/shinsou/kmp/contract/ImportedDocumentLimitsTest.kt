package dev.shinsou.kmp.contract

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ImportedDocumentLimitsTest {
    private val gib = 1024L * 1024L * 1024L

    @Test
    fun aRandomAccessExtensionMayHaveALimitBeyondMemory() {
        val limits = ImportedDocumentLimits(
            maxBytesPerFile = 64L * 1024L * 1024L,
            maxTotalBytes = 8 * gib,
            maxBytesByExtension = mapOf("epub" to 4 * gib, "jpg" to 1024L),
            randomAccessExtensions = setOf(".EPUB", "txt"),
            maxRandomAccessBytesPerFile = 2 * gib,
        )
        assertEquals(4 * gib, limits.maxBytesFor("book.epub"))
        assertEquals(2 * gib, limits.maxBytesFor("story.TXT"), "no entry of its own: the random-access limit")
        assertEquals(1024L, limits.maxBytesFor("page.jpg"))
        assertEquals(64L * 1024L * 1024L, limits.maxBytesFor("other.cbz"), "read into memory: the per-file limit")
        assertTrue(limits.prefersRandomAccess("a.txt"))
        assertFalse(limits.prefersRandomAccess("a.cbz"))
    }

    @Test
    fun theRandomAccessLimitDefaultsToThePerFileLimit() {
        val limits = ImportedDocumentLimits(maxBytesPerFile = 1000, randomAccessExtensions = setOf("txt"))
        assertEquals(1000, limits.maxBytesFor("a.txt"))
        assertEquals(1000, limits.maxRandomAccessBytesPerFile)
    }

    @Test
    fun everyLimitOfADocumentReadIntoMemoryMustFitInMemory() {
        assertFailsWith<IllegalArgumentException> { ImportedDocumentLimits(maxBytesPerFile = 3 * gib) }
        assertFailsWith<IllegalArgumentException> {
            ImportedDocumentLimits(maxBytesPerFile = 100, maxBytesByExtension = mapOf("cbz" to 3 * gib))
        }
        // The same limit on an extension read with random access is allowed.
        ImportedDocumentLimits(
            maxBytesPerFile = 100,
            maxBytesByExtension = mapOf("cbz" to 3 * gib),
            randomAccessExtensions = setOf("cbz"),
        )
        assertFailsWith<IllegalArgumentException> {
            ImportedDocumentLimits(maxBytesPerFile = 100, maxRandomAccessBytesPerFile = 0)
        }
    }

    @Test
    fun theSizeCheckAppliesTheRandomAccessLimitWithoutAllocating() {
        val limits = ImportedDocumentLimits(
            maxBytesPerFile = 1000,
            maxTotalBytes = 10 * gib,
            randomAccessExtensions = setOf("txt"),
            maxRandomAccessBytesPerFile = 3 * gib,
        )
        assertEquals(3 * gib, requireImportedDocumentSize("big.txt", 3 * gib, limits))
        val tooBig = assertFailsWith<ImportedDocumentReadException> { requireImportedDocumentSize("big.txt", 3 * gib + 1, limits) }
        assertTrue("per-file" in tooBig.message.orEmpty(), tooBig.message)
        assertFailsWith<ImportedDocumentReadException> { requireImportedDocumentSize("big.cbz", 1001, limits) }
    }

    @Test
    fun aRandomAccessDocumentDoesNotCountTowardWhatABatchHoldsInMemory() {
        val limits = ImportedDocumentLimits(
            maxBytesPerFile = 1000,
            maxTotalBytes = 2000,
            randomAccessExtensions = setOf("txt"),
            maxRandomAccessBytesPerFile = 50 * gib,
        )
        assertEquals(0L, limits.acceptedBytes("big.txt", 40 * gib))
        assertEquals(900L, limits.acceptedBytes("a.cbz", 900))
        // Picked after 1900 bytes of memory documents, a text of 40 GiB still passes: it is no memory.
        assertEquals(40 * gib, requireImportedDocumentSize("big.txt", 40 * gib, limits, previouslyAcceptedBytes = 1900))
        assertFailsWith<ImportedDocumentReadException> { requireImportedDocumentSize("a.cbz", 200, limits, previouslyAcceptedBytes = 1900) }
    }

    @Test
    fun aDocumentBeyondMemoryIsNeverReadIntoIt() {
        val limits = ImportedDocumentLimits(
            maxBytesPerFile = 1000,
            maxTotalBytes = 10 * gib,
            randomAccessExtensions = setOf("txt"),
            maxRandomAccessBytesPerFile = 3 * gib,
        )
        var read = false
        val error = assertFailsWith<ImportedDocumentReadException> {
            readBoundedImportedBytes("big.txt", 3 * gib, limits) { _, _, _ ->
                read = true
                -1
            }
        }
        assertFalse(read)
        assertTrue("too large" in error.message.orEmpty())
    }
}

class ImportStorageCheckTest {
    private val mib = 1024L * 1024L

    @Test
    fun enoughRoomPasses() {
        requireStorageForImport("book.epub", 100 * mib, 100 * mib + IMPORT_STORAGE_RESERVE_BYTES)
        requireStorageForImport("book.epub", 0, IMPORT_STORAGE_RESERVE_BYTES)
    }

    @Test
    fun anUnknownAmountOfRoomNeverBlocks() {
        requireStorageForImport("book.epub", Long.MAX_VALUE / 4, null)
    }

    @Test
    fun missingRoomSaysWhatIsNeededAndWhatThereIs() {
        val error = assertFailsWith<InsufficientStorageException> {
            requireStorageForImport("big story.txt", 300 * mib, 20 * mib)
        }
        assertEquals(300 * mib + IMPORT_STORAGE_RESERVE_BYTES, error.requiredBytes)
        assertEquals(20 * mib, error.availableBytes)
        val message = error.message.orEmpty()
        assertTrue("“big story.txt”" in message, message)
        assertTrue("316 MiB" in message, message)
        assertTrue("20 MiB" in message, message)
        assertTrue(error is ImportedDocumentReadException, "the picker flows already report this type")
    }

    @Test
    fun largeAmountsAreShownInGibibytes() {
        val error = assertFailsWith<InsufficientStorageException> {
            requireStorageForImport("a.epub", 3L * 1024L * mib, -5)
        }
        assertTrue("3.0 GiB" in error.message.orEmpty() || "3.1 GiB" in error.message.orEmpty(), error.message)
        assertTrue("0 MiB" in error.message.orEmpty(), "a negative figure from the platform is shown as none")
    }

    @Test
    fun aBlankNameFallsBackToDocument() {
        val error = assertFailsWith<InsufficientStorageException> { requireStorageForImport("  ", mib, 0) }
        assertTrue("“document”" in error.message.orEmpty())
    }
}
