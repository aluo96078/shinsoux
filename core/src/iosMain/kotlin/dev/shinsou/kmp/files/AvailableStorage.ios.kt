package dev.shinsou.kmp.files

import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileSystemFreeSize
import platform.Foundation.NSNumber
import platform.Foundation.NSURL
import platform.Foundation.NSURLVolumeAvailableCapacityForImportantUsageKey

@OptIn(ExperimentalForeignApi::class)
internal actual fun platformAvailableBytes(existingPath: String): Long? {
    // What the system will free for work the user asked for (purgeable caches count) is what an
    // import may use; the plain free size is the fallback of a volume that does not report it.
    val important = NSURL.fileURLWithPath(existingPath)
        .resourceValuesForKeys(listOf(NSURLVolumeAvailableCapacityForImportantUsageKey), error = null)
        ?.get(NSURLVolumeAvailableCapacityForImportantUsageKey) as? NSNumber
    important?.longLongValue?.takeIf { it > 0 }?.let { return it }
    val attributes = NSFileManager.defaultManager.attributesOfFileSystemForPath(existingPath, error = null)
    return (attributes?.get(NSFileSystemFreeSize) as? NSNumber)?.longLongValue?.takeIf { it >= 0 }
}
