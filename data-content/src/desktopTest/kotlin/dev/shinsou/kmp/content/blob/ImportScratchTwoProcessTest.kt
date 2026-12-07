package dev.shinsou.kmp.content.blob

import okio.FileSystem
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** docs/architecture/0011 section 8.2: a sweep in one process never takes the scratch file of a live session of another, and does take a dead one's. */
class ImportScratchTwoProcessTest {
    private val root = FileSystem.SYSTEM_TEMPORARY_DIRECTORY.resolve("shinsou-scratch-two-process-${randomContentUuid()}")
    private val children = ArrayList<Process>()

    @AfterTest
    fun cleanUp() {
        children.forEach { it.destroyForcibly() }
        FileSystem.SYSTEM.deleteRecursively(root, mustExist = false)
    }

    private fun startOwner(): Pair<Process, File> {
        val java = File(System.getProperty("java.home"), "bin/java").path
        val process = ProcessBuilder(java, "-cp", System.getProperty("java.class.path"), "dev.shinsou.kmp.content.blob.ScratchOwnerProcessMainKt", root.toString())
            .redirectError(ProcessBuilder.Redirect.INHERIT)
            .start()
        children += process
        val file = File(process.inputStream.bufferedReader().readLine() ?: error("the owner process printed no file"))
        return process to file
    }

    @Test
    fun aSweepInAnotherProcessKeepsTheFileOfALiveOwnerAndSweepsTheOnesOfDeadProcesses() {
        val (live, liveFile) = startOwner()
        val (dead, deadFile) = startOwner()
        assertTrue(liveFile.exists() && deadFile.exists())
        // A process that ends without closing its session (a kill) leaves its files and its lock file behind, but not its lock.
        dead.destroyForcibly()
        assertTrue(dead.waitFor(30, TimeUnit.SECONDS))
        assertTrue(deadFile.exists(), "a kill leaves the file")

        // Windows gives up a killed process's file lock a moment after the process is gone; until then the session still looks held.
        var removed = 0
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        do {
            removed += ImportScratchDirectory(root.toString()).sweepStale()
            if (deadFile.exists()) Thread.sleep(100)
        } while (deadFile.exists() && System.nanoTime() < deadline)

        assertTrue(liveFile.exists(), "the live owner's file must survive the sweep of another process")
        assertFalse(deadFile.exists(), "the file of a dead process is swept")
        assertEquals(2, removed, "the dead session's file and its lock file")
        assertEquals(2, FileSystem.SYSTEM.list(root).size, "the live session's file and its lock file are left")

        // The owner still ends cleanly: closing its stdin lets it close the session, which deletes everything it made.
        live.outputStream.close()
        assertTrue(live.waitFor(30, TimeUnit.SECONDS))
        assertEquals(0, live.exitValue())
        assertFalse(liveFile.exists())
        assertEquals(emptyList(), FileSystem.SYSTEM.listOrNull(root).orEmpty())
    }

    @Test
    fun aSweepThroughASymlinkAliasInTheSameJvmDoesNotReleaseTheOwnersLockAndAnotherJvmCannotSweepTheLiveSession() {
        val real = java.nio.file.Files.createTempDirectory("shinsou-scratch-alias-real").toFile()
        val alias = File(real.parentFile, "shinsou-scratch-alias-${randomContentUuid()}")
        java.nio.file.Files.createSymbolicLink(alias.toPath(), real.toPath())
        try {
            val owner = ImportScratchDirectory(File(real, "scratch").path)
            val session = owner.openSession()
            val file = session.newFile()
            session.fileSystem.write(file) { writeUtf8("owner") }

            // Same JVM, the directory spelled through the alias: not the owner's registry entry by name, but the same directory.
            val viaAlias = ImportScratchDirectory(File(alias, "scratch").path)
            assertTrue(viaAlias.inUse, "the alias is the same directory")
            assertEquals(0, viaAlias.sweepStale())
            assertTrue(File(file.toString()).exists())

            // Another JVM must still find the lock held: the alias sweep did not release it.
            val java = File(System.getProperty("java.home"), "bin/java").path
            val sweeper = ProcessBuilder(java, "-cp", System.getProperty("java.class.path"), "dev.shinsou.kmp.content.blob.ScratchOwnerProcessMainKt", File(alias, "scratch").path, "sweep")
                .redirectError(ProcessBuilder.Redirect.INHERIT)
                .start()
            val removed = sweeper.inputStream.bufferedReader().readLine()
            assertTrue(sweeper.waitFor(30, TimeUnit.SECONDS))
            assertEquals("0", removed, "another process must not sweep the live session")
            assertTrue(File(file.toString()).exists())

            session.close()
            assertFalse(File(file.toString()).exists())
        } finally {
            alias.delete()
            real.deleteRecursively()
        }
    }
}
