package dev.shinsou.kmp.desktop

import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException

/** How long a credential file waits for the lock another process (or another store of this one) holds. */
internal const val FILE_LOCK_WAIT_MILLIS = 10_000L
private const val FILE_LOCK_POLL_MILLIS = 50L

/**
 * The file lock, with a deadline: polled with `tryLock` instead of blocked on, so a process that holds it for good (or a signed-out cleanup that has nothing to
 * wait for) fails after [timeoutMillis] with an `IOException` (unavailable) instead of hanging.
 */
internal fun FileChannel.lockWithin(timeoutMillis: Long = FILE_LOCK_WAIT_MILLIS): FileLock {
    val deadline = System.nanoTime() + timeoutMillis * NANOS_PER_MILLI
    while (true) {
        val held = try {
            tryLock()
        } catch (_: OverlappingFileLockException) {
            null // held by another channel of this process
        }
        if (held != null) return held
        if (System.nanoTime() >= deadline) throw IOException("The credential file is locked by another process")
        Thread.sleep(FILE_LOCK_POLL_MILLIS)
    }
}

/** The lock of the process: waited for with a deadline and interruptibly (a cancelled caller stops waiting), never forever. */
internal inline fun <T> java.util.concurrent.locks.ReentrantLock.within(timeoutMillis: Long = FILE_LOCK_WAIT_MILLIS, block: () -> T): T {
    if (!tryLock(timeoutMillis, java.util.concurrent.TimeUnit.MILLISECONDS)) throw IOException("The credential store is busy")
    try {
        return block()
    } finally {
        unlock()
    }
}

private const val NANOS_PER_MILLI = 1_000_000L
