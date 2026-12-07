package dev.shinsou.kmp.content.blob

import kotlinx.cinterop.ExperimentalForeignApi
import platform.posix.LOCK_EX
import platform.posix.LOCK_NB
import platform.posix.LOCK_UN
import platform.posix.O_CREAT
import platform.posix.O_RDWR
import platform.posix.close
import platform.posix.flock
import platform.posix.open

@OptIn(ExperimentalForeignApi::class)
internal actual class ScratchFileLock(private val descriptor: Int) {
    actual fun release() {
        flock(descriptor, LOCK_UN)
        close(descriptor)
    }
}

/*
 * flock locks belong to the open file description, not to the process: a second open() of the same file (through any alias, a symlink or hard link)
 * gets its own description, its flock fails with EWOULDBLOCK against the owner's, and closing that second descriptor does not release the owner's lock.
 * (The JVM actual needs an in-process map for this because its locks are per process.)
 */
@OptIn(ExperimentalForeignApi::class)
internal actual fun tryLockScratchFile(path: String, create: Boolean): ScratchFileLock? {
    val descriptor = open(path, if (create) O_RDWR or O_CREAT else O_RDWR, 384) // 0600
    val locked = descriptor >= 0 && flock(descriptor, LOCK_EX or LOCK_NB) == 0
    if (descriptor >= 0 && !locked) close(descriptor)
    return if (locked) ScratchFileLock(descriptor) else null
}

// okio's canonicalize is realpath(3) here, which resolves symlinks already.
internal actual fun realPathOrNull(path: String): String? = null
