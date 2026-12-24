package dev.shinsou.kmp.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import dev.shinsou.kmp.data.ShinsouRepository
import dev.shinsou.kmp.domain.model.LibraryItem
import kotlinx.coroutines.CoroutineDispatcher

/**
 * The library list, computed on [workDispatcher]; null until the first one is known, which is not
 * an empty library. A restore, reset or import makes it null again until the new list is computed:
 * the old rows' ids may now be other titles.
 */
@Composable
internal fun rememberLibraryItems(repository: ShinsouRepository, workDispatcher: CoroutineDispatcher): List<LibraryItem>? {
    val replacement by repository.wholeReplacementRevision.collectAsState()
    return key(repository, replacement) {
        val updates = remember(workDispatcher) { repository.libraryItemsUpdates(workDispatcher) }
        val ready = remember { repository.readyLibraryItems() }
        val items by updates.collectAsState(ready)
        items
    }
}

@Composable
internal fun LibraryItemsPending() {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
}
