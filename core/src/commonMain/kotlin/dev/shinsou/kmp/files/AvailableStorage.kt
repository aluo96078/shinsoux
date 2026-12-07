package dev.shinsou.kmp.files

import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath

/**
 * The bytes this app can still write on the volume that holds [path], or null when the platform
 * cannot tell. [path] need not exist yet: the nearest directory above it that does is asked.
 *
 * Android reads `StatFs`, iOS `NSURLVolumeAvailableCapacityForImportantUsageKey` (the room the
 * system makes for user-initiated work, which counts what it can purge) and the desktop the
 * file store's usable space. It is a snapshot: another writer can use the room before the
 * caller does, so a caller treats it as a reason to refuse early, not as a reservation.
 */
public fun availableBytes(path: String): Long? {
    val existing = nearestExistingPath(path) ?: return null
    return platformAvailableBytes(existing)
}

internal expect fun platformAvailableBytes(existingPath: String): Long?

/** [path], or its nearest ancestor that exists; null when none does. */
internal fun nearestExistingPath(path: String, fileSystem: FileSystem = FileSystem.SYSTEM): String? {
    var current: Path? = path.toPath()
    while (current != null) {
        if (fileSystem.exists(current)) return current.toString()
        current = current.parent
    }
    return null
}
