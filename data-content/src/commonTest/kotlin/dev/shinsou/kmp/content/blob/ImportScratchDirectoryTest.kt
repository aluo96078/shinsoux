package dev.shinsou.kmp.content.blob

import okio.FileSystem
import okio.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ImportScratchDirectoryTest {
    private val fileSystem = FileSystem.SYSTEM
    private val root: Path = FileSystem.SYSTEM_TEMPORARY_DIRECTORY.resolve("shinsou-scratch-test-${randomContentUuid()}")
    private val scratch = ImportScratchDirectory(root.toString())

    @AfterTest
    fun cleanUp() {
        fileSystem.deleteRecursively(root, mustExist = false)
    }

    @Test
    fun theDirectoryIsCreatedByTheFirstFileNotByTheConstructor() {
        assertFalse(fileSystem.exists(root))
        scratch.withSession { session ->
            val file = session.newFile()
            assertEquals(root, file.parent)
            assertTrue(fileSystem.exists(root))
            assertFalse(fileSystem.exists(file), "a path is handed out; the importer writes the file")
        }
    }

    @Test
    fun closingASessionDeletesItsFilesAndOnlyItsOwn() {
        val kept = scratch.openSession()
        val keptFile = kept.newFile().also { fileSystem.write(it) { writeUtf8("kept") } }
        val written = scratch.withSession { session ->
            session.newFile().also { fileSystem.write(it) { writeUtf8("gone") } }
        }
        assertFalse(fileSystem.exists(written))
        assertTrue(fileSystem.exists(keptFile))
        kept.close()
        assertFalse(fileSystem.exists(keptFile))
    }

    @Test
    fun aSessionIsReleasedWhenItsBlockFails() {
        assertFailsWith<IllegalStateException> { scratch.withSession { error("import failed") } }
        assertFalse(scratch.inUse)
    }

    @Test
    fun aClosedSessionHandsOutNoFilesAndClosesOnce() {
        val session = scratch.openSession()
        session.close()
        session.close()
        assertFalse(scratch.inUse, "closing twice releases once")
        assertFailsWith<IllegalStateException> { session.newFile() }
    }

    @Test
    fun theSweepClearsWhatACrashLeftWhenNoImportIsRunning() {
        fileSystem.createDirectories(root.resolve("leftover-dir"))
        fileSystem.write(root.resolve("leftover-dir").resolve("a.tmp")) { writeUtf8("a") }
        fileSystem.write(root.resolve("b.tmp")) { writeUtf8("b") }

        assertEquals(2, scratch.sweepStale())

        assertEquals(emptyList(), fileSystem.list(root))
    }

    @Test
    fun theSweepLeavesAnImportThatIsRunningAloneAndRemovesWhatNoSessionOwns() {
        val session = scratch.openSession()
        val file = session.newFile().also { fileSystem.write(it) { writeUtf8("live") } }
        // What a previous process left: not a file of any live session.
        fileSystem.write(root.resolve("previous-process-0.tmp")) { writeUtf8("old") }

        assertEquals(1, scratch.sweepStale(), "only what no live session owns is removed")
        assertTrue(fileSystem.exists(file))
        assertFalse(fileSystem.exists(root.resolve("previous-process-0.tmp")))

        session.close()
        assertEquals(0, scratch.sweepStale())
    }

    @Test
    fun sweepingADirectoryThatNeverExistedIsNotAnError() {
        assertEquals(0, scratch.sweepStale())
    }

    @Test
    fun aLongLivedSessionIsNeverSweptHoweverLongItLives() {
        // An import that waits a day for the user's answer, or runs for one: no clock takes its files away.
        val session = scratch.openSession()
        val file = session.newFile().also { fileSystem.write(it) { writeUtf8("running") } }
        repeat(50) { assertEquals(0, scratch.sweepStale()) }
        assertTrue(fileSystem.exists(file))
        assertTrue(scratch.inUse)
        // A second handle on the same directory (the process-wide registry) leaves it alone too.
        assertEquals(0, ImportScratchDirectory(root.toString()).sweepStale())
        assertTrue(fileSystem.exists(file))
        session.close()
        assertFalse(fileSystem.exists(file))
        assertFalse(scratch.inUse)
    }

    @Test
    fun theFilesOfAClosedSessionAreNotLiveAnyMore() {
        val session = scratch.openSession()
        val file = session.newFile()
        session.close()
        // Written after the session was closed (a straggler): nobody owns it, the sweep takes it.
        fileSystem.write(file) { writeUtf8("late") }
        assertEquals(1, scratch.sweepStale())
        assertFalse(fileSystem.exists(file))
    }
}
