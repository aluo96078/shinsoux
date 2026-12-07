package dev.shinsou.kmp.local

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * What the question about how to cut a large book keeps for the answer (docs/architecture/0011 stage S8): the stored text read into a scratch
 * file ([LocalStoredText]) or the EPUB's reading of itself ([LocalEpubRichBook]), so that the answer does not stream the book again. Without
 * it a 1.5 GiB text is read twice, once to ask and once to cut.
 *
 * One session at a time, with a life of its own: it ends when it is taken by the answer ([takeText], [takeBook]), when the question is
 * dismissed or another is asked ([release], [hold]), and when [timeoutMillis] pass; an app that is killed leaves its scratch file to the
 * sweep at the next start. Whatever ends it closes it, which deletes the scratch file. A session is only ever touched by the one that holds
 * it: [hold] is called when the question has been built (nothing reads the text any more), and [takeText] hands it over whole to the answer,
 * so the text, which has one owner at a time ([dev.shinsou.kmp.content.acquisition.PagedText]), is never read by two.
 */
internal class SplitSessions(
    private val scope: CoroutineScope,
    private val timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS,
) {
    private class Entry(val mangaId: Long, val value: AutoCloseable) {
        var timer: Job? = null
    }

    private val mutex = Mutex()
    private var entry: Entry? = null

    /** Whether a session is held (for tests and for the host's own bookkeeping). */
    suspend fun isHeld(): Boolean = mutex.withLock { entry != null }

    /** Keeps [value], read for the question about [mangaId], for its answer; what was held before is closed. */
    suspend fun hold(mangaId: Long, value: AutoCloseable) {
        mutex.withLock {
            dropLocked()
            val held = Entry(mangaId, value)
            held.timer = scope.launch {
                delay(timeoutMillis)
                mutex.withLock { if (entry === held) dropLocked() }
            }
            entry = held
        }
    }

    /** The stored text held for [mangaId], handed over to the caller (who closes it); null when none is held for it. */
    suspend fun takeText(mangaId: Long): LocalStoredText? = take(mangaId) as? LocalStoredText

    /** The EPUB reading held for [mangaId], handed over to the caller (who closes it); null when none is held for it. */
    suspend fun takeBook(mangaId: Long): LocalEpubRichBook? = take(mangaId) as? LocalEpubRichBook

    private suspend fun take(mangaId: Long): AutoCloseable? = mutex.withLock {
        val held = entry?.takeIf { it.mangaId == mangaId } ?: return@withLock null
        entry = null
        held.timer?.cancel()
        held.value
    }

    /** Ends the session held for [mangaId] (the question was dismissed); another title's is left. */
    suspend fun release(mangaId: Long) {
        mutex.withLock { if (entry?.mangaId == mangaId) dropLocked() }
    }

    /** Ends whatever session is held. */
    suspend fun releaseAll() {
        mutex.withLock { dropLocked() }
    }

    private fun dropLocked() {
        val held = entry ?: return
        entry = null
        held.timer?.cancel()
        held.value.close()
    }

    companion object {
        /** A question left unanswered for this long gives its scratch file back. */
        const val DEFAULT_TIMEOUT_MILLIS: Long = 10L * 60L * 1000L
    }
}
