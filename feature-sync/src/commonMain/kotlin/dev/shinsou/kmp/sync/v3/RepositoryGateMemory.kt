package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.concurrent.SynchronousLock
import dev.shinsou.kmp.concurrent.withLock

/**
 * What the gate last decided for each repository address a push named, for the count of what is waiting (I7): a package whose
 * address the gate refused is not waiting for anything the user can do. An answer that did not come (DNS failed) changes
 * nothing here, so the count does not jump with a flaky network.
 */
internal class RepositoryGateMemory {
    private val lock = SynchronousLock()
    private val refused = HashSet<String>()

    fun note(urls: Set<String>, answer: Set<String>, undecided: Set<String>) {
        lock.withLock {
            for (url in urls) {
                when {
                    url in answer -> refused.remove(url)
                    url in undecided -> Unit
                    else -> refused.add(url)
                }
            }
        }
    }

    fun refusedUrls(): Set<String> = lock.withLock { HashSet(refused) }
}
