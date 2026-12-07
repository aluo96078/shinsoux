package dev.shinsou.kmp.content.blob

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files

/**
 * The locks this JVM holds, by canonical path and by file key (inode). A JVM's OS locks are per file and per process: opening a second channel on a
 * file the process already locks and closing it again (what a failed tryLock does) releases the owner's lock. So a file that is held is never opened
 * a second time here, however its path is spelled (a symlink alias, a hard link).
 */
private object HeldScratchLocks {
    val held = HashSet<String>()
}

@Suppress("UnusedPrivateProperty") // Used by release(); detekt does not see a use inside an actual class.
internal actual class ScratchFileLock(private val file: RandomAccessFile, private val lock: FileLock, private val identities: Set<String>) {
    actual fun release() {
        try {
            lock.release()
        } catch (_: IOException) {
            // Closing the file below gives the lock up as well.
        }
        try {
            file.close()
        } catch (_: IOException) {
            // Nothing more to give up.
        }
        synchronized(HeldScratchLocks.held) { HeldScratchLocks.held.removeAll(identities) }
    }
}

internal actual fun tryLockScratchFile(path: String, create: Boolean): ScratchFileLock? {
    val target = File(path)
    return if (create || target.exists()) lockedOrNull(target) else null
}

internal actual fun realPathOrNull(path: String): String? = try {
    java.nio.file.Paths.get(path).toRealPath().toString()
} catch (_: IOException) {
    null
} catch (_: java.nio.file.InvalidPathException) {
    null
}

private fun identitiesOf(target: File): Set<String> {
    val ids = HashSet<String>()
    ids += "path:" + try {
        realPathOrNull(target.path) ?: target.canonicalPath
    } catch (_: IOException) {
        target.absolutePath
    }
    if (target.exists()) {
        try {
            Files.readAttributes(target.toPath(), java.nio.file.attribute.BasicFileAttributes::class.java).fileKey()?.let { ids += "key:$it" }
        } catch (_: IOException) {
            // The canonical path alone then.
        }
    }
    return ids
}

private fun lockedOrNull(target: File): ScratchFileLock? = synchronized(HeldScratchLocks.held) {
    val before = identitiesOf(target)
    if (before.any { it in HeldScratchLocks.held }) return null
    val file = try {
        RandomAccessFile(target, "rw")
    } catch (_: IOException) {
        null
    }
    val lock = file?.let {
        try {
            it.channel.tryLock()
        } catch (_: OverlappingFileLockException) {
            null
        } catch (_: IOException) {
            null
        }
    }
    if (file != null && lock != null) {
        val identities = before + identitiesOf(target)
        HeldScratchLocks.held += identities
        ScratchFileLock(file, lock, identities)
    } else {
        // Not locked, nothing to give up.
        try {
            file?.close()
        } catch (_: IOException) {
            // Nothing more to give up.
        }
        null
    }
}
