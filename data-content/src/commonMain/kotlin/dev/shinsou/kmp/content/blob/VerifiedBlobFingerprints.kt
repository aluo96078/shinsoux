package dev.shinsou.kmp.content.blob

import dev.shinsou.kmp.concurrent.SynchronousLock
import dev.shinsou.kmp.concurrent.withLock

/**
 * "This process has already hashed this blob file" (docs/architecture/0011 §6.1, 0012 problem 7).
 *
 * An entry is the file's identity at the time it was verified: canonical object name (which embeds the blob id),
 * expected SHA-256, byte size and last-modified time. A lookup hits only when all of them still match the file now
 * on disk, so a file that was rewritten, truncated or touched after the verification is hashed again and fails.
 * Bounded: at most [capacity] entries (about 150 bytes each), least recently used evicted first, so memory does not
 * grow with the size or the number of the books.
 */
internal class VerifiedBlobFingerprints(private val capacity: Int = DEFAULT_CAPACITY) {
    private data class Fingerprint(val digest: String, val byteSize: Long, val modifiedAtMillis: Long)

    private val lock = SynchronousLock()
    // Insertion order is the recency order: a hit removes and re-inserts the key.
    private val entries = LinkedHashMap<String, Fingerprint>()

    init {
        require(capacity > 0) { "Fingerprint capacity must be positive" }
    }

    val size: Int get() = lock.withLock { entries.size }

    fun isVerified(name: String, digest: String, byteSize: Long, modifiedAtMillis: Long?): Boolean {
        if (modifiedAtMillis == null) return false
        return lock.withLock {
            val entry = entries.remove(name) ?: return@withLock false
            val matches = entry.digest == digest && entry.byteSize == byteSize && entry.modifiedAtMillis == modifiedAtMillis
            if (matches) entries[name] = entry
            matches
        }
    }

    fun record(name: String, digest: String, byteSize: Long, modifiedAtMillis: Long?) {
        // A platform that cannot report a modification time is never cached: it always hashes (conservative).
        if (modifiedAtMillis == null) return
        lock.withLock {
            entries.remove(name)
            entries[name] = Fingerprint(digest, byteSize, modifiedAtMillis)
            while (entries.size > capacity) entries.remove(entries.keys.first())
        }
    }

    fun forget(name: String) {
        lock.withLock { entries.remove(name) }
    }

    companion object {
        const val DEFAULT_CAPACITY: Int = 16_384
    }
}
