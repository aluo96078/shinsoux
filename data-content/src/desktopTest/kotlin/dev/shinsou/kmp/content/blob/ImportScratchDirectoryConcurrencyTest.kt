package dev.shinsou.kmp.content.blob

import okio.FileSystem
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** docs/architecture/0011 section 8.2: a sweep, a session handing out files and a session closing do not race. */
class ImportScratchDirectoryConcurrencyTest {
    private val root = FileSystem.SYSTEM_TEMPORARY_DIRECTORY.resolve("shinsou-scratch-race-${randomContentUuid()}")
    private val scratch = ImportScratchDirectory(root.toString())

    @AfterTest
    fun cleanUp() {
        FileSystem.SYSTEM.deleteRecursively(root, mustExist = false)
    }

    @Test
    fun sweepingWhileSessionsOpenWriteAndCloseNeverTakesALiveFileAndLeavesNothingBehind() {
        val failure = AtomicReference<Throwable?>(null)
        val stop = AtomicReference(false)
        val workers = Executors.newFixedThreadPool(5)
        val done = CountDownLatch(4)
        // Four imports in a row: open a session, ask for a file, write it, check it is still there (a sweep must not take a live file), close.
        repeat(4) {
            workers.execute {
                try {
                    repeat(300) {
                        val session = scratch.openSession()
                        val file = session.newFile()
                        session.fileSystem.write(file) { writeUtf8("live") }
                        Thread.yield()
                        check(session.fileSystem.exists(file)) { "a sweep removed the file of a live session" }
                        session.close()
                        check(!session.fileSystem.exists(file)) { "closing left the file" }
                    }
                } catch (error: Throwable) {
                    failure.compareAndSet(null, error)
                } finally {
                    done.countDown()
                }
            }
        }
        workers.execute {
            try {
                while (!stop.get()) scratch.sweepStale()
            } catch (error: Throwable) {
                failure.compareAndSet(null, error)
            }
        }
        assertTrue(done.await(60, TimeUnit.SECONDS))
        stop.set(true)
        workers.shutdown()
        assertTrue(workers.awaitTermination(10, TimeUnit.SECONDS))
        assertNull(failure.get(), failure.get()?.toString())
        assertFalse(scratch.inUse)
        assertEquals(0, scratch.sweepStale())
        assertEquals(emptyList(), FileSystem.SYSTEM.listOrNull(root).orEmpty())
    }
}
