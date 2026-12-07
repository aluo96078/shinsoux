package dev.shinsou.kmp.app

import dev.shinsou.kmp.concurrent.SynchronousLock
import dev.shinsou.kmp.concurrent.withLock

/**
 * The numbering of the platform's lifecycle edges (foreground and background): [note] is called by the platform callback itself, in the order the edges
 * happen, and gives the number together with the foreground flag in one step. The coroutines that run the edges' side effects may run in any order; each
 * looks at [current] before every side effect and does nothing when a newer edge exists.
 */
internal class LifecycleSequence {
    private val lock = SynchronousLock()
    private var counter = 0L
    private var foreground = false

    fun note(foreground: Boolean): Long = lock.withLock {
        this.foreground = foreground
        ++counter
    }

    fun current(): Long = lock.withLock { counter }

    val inForeground: Boolean get() = lock.withLock { foreground }
}
