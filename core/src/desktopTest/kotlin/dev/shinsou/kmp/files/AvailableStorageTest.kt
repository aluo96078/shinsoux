package dev.shinsou.kmp.files

import okio.FileSystem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class AvailableStorageTest {
    private val temporary = FileSystem.SYSTEM_TEMPORARY_DIRECTORY.toString()

    @Test
    fun anExistingDirectoryReportsItsFreeSpace() {
        val available = assertNotNull(availableBytes(temporary))
        assertTrue(available > 0, "the volume of the temporary directory has room")
    }

    @Test
    fun aPathThatDoesNotExistYetAsksTheNearestDirectoryAboveIt() {
        val missing = "$temporary/shinsou-no-such-dir-${temporary.length}/deeper/file.bin"
        assertEquals(temporary, nearestExistingPath(missing))
        assertNotNull(availableBytes(missing))
    }

    @Test
    fun theDesktopAnswersWithTheFileStoresUsableSpace() {
        val directory = java.io.File(temporary)
        val available = assertNotNull(availableBytes(temporary))
        assertTrue(available <= directory.totalSpace)
        // The free space moves while the test runs; a gigabyte of drift would be another volume.
        assertTrue(kotlin.math.abs(available - directory.usableSpace) < 1L shl 30)
    }
}
