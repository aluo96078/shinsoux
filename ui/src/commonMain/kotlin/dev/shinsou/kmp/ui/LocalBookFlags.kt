package dev.shinsou.kmp.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dev.shinsou.kmp.concurrent.runCatchingCancellable
import dev.shinsou.kmp.contract.ContentCallbacks
import dev.shinsou.kmp.contract.LocalBookTextAction
import dev.shinsou.kmp.contract.LocalEpubLayoutReason
import dev.shinsou.kmp.logging.Log
import dev.shinsou.kmp.ui.work.LocalWorkTracker
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

/** What the detail page of a local book offers and says about how it is read, as the content store tells it now. */
internal data class LocalBookFlags(
    val canResplit: Boolean = false,
    val textAction: LocalBookTextAction? = null,
    val richTextBlocker: LocalEpubLayoutReason? = null,
    val needsReimport: Boolean = false,
)

/** The flags of [content] about the book [mangaId] ([isLocal]: the title is a local one; any other has none). */
internal suspend fun loadLocalBookFlags(content: ContentCallbacks, mangaId: Long, isLocal: Boolean, workDispatcher: CoroutineDispatcher): LocalBookFlags {
    if (!isLocal) return LocalBookFlags()
    suspend fun <T> look(what: String, fallback: T, block: suspend () -> T): T =
        runCatchingCancellable { withContext(workDispatcher) { block() } }
            .onFailure { Log.warn("Library", it) { "Looking at the book failed ($what)" } }
            .getOrDefault(fallback)
    return LocalBookFlags(
        canResplit = look("re-split", false) { content.canResplitLocalText(mangaId) },
        textAction = look("text action", null) { content.localBookTextAction(mangaId) },
        richTextBlocker = look("rich text blocker", null) { content.localRichTextBlocker(mangaId) },
        needsReimport = look("reimport", false) { content.localBookNeedsReimport(mangaId) },
    )
}

/**
 * The flags of the book [mangaId], looked at when the page opens and again each time a long work ends (an import of its file, a
 * conversion, a restore: what each changes about the book) without leaving the page (docs/architecture/0011 stage S8).
 */
@Composable
internal fun rememberLocalBookFlags(
    content: ContentCallbacks,
    mangaId: Long,
    isLocal: Boolean,
    workDispatcher: CoroutineDispatcher,
    tracker: LocalWorkTracker = LocalWorkTracker.shared,
): LocalBookFlags {
    var flags by remember(mangaId) { mutableStateOf(LocalBookFlags()) }
    val finished by tracker.finishedCount.collectAsState()
    LaunchedEffect(mangaId, isLocal, finished) { flags = loadLocalBookFlags(content, mangaId, isLocal, workDispatcher) }
    return flags
}
