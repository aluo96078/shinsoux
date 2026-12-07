package dev.shinsou.kmp.content.blob

/*
 * An operating system lock on a file (docs/architecture/0011 section 8.2): what tells one process whether a scratch session of another is still alive. The
 * lock belongs to the process and goes when the process ends, however it ends, so a lock file nobody holds is a session that is over.
 */

/** An exclusive lock held on a file until [release]. */
internal expect class ScratchFileLock {
    /** Gives the lock up and closes the file (the file itself stays). */
    fun release()
}

/**
 * Takes the exclusive lock of the file at [path] without waiting. With [create] the file is made if it is not there; without it, a file that is not there is
 * not locked. Null when someone else holds the lock (another process, or another holder in this one), or the file cannot be opened.
 */
internal expect fun tryLockScratchFile(path: String, create: Boolean): ScratchFileLock?

/**
 * The real path of [path] with every symlink (and, on Windows, junction) resolved, or null when it does not exist or the platform has nothing better than
 * okio's canonicalize. java.io.File.getCanonicalPath does not resolve symlinks on Windows, so the system file system's canonicalize is not enough there.
 */
internal expect fun realPathOrNull(path: String): String?
