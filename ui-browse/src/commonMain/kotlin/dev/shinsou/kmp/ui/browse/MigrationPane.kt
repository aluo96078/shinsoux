package dev.shinsou.kmp.ui.browse

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.SwapHoriz
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.shinsou.kmp.plugin.contracts.ExtensionPublicationCatalog
import dev.shinsou.kmp.plugin.contracts.SourceCatalog
import dev.shinsou.kmp.plugin.contracts.BrowseManga
import dev.shinsou.kmp.plugin.contracts.BrowseSource
import dev.shinsou.kmp.plugin.model.PluginContentType
import dev.shinsou.kmp.plugin.contracts.MigrationCandidate
import dev.shinsou.kmp.ui.components.EmptyState
import dev.shinsou.kmp.ui.i18n.LocalShinsouStrings
import dev.shinsou.kmp.ui.i18n.StringKey
import dev.shinsou.kmp.ui.i18n.localizedSourceFailure
import dev.shinsou.kmp.ui.core.dismissKeyboardOnMobileBlankTap
import dev.shinsou.kmp.ui.i18n.text
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

// R4-4 (docs/architecture/0006): split out of BrowseScreen.kt without changing it.

@Composable
internal fun MigrationPane(
    migrations: List<MigrationCandidate>,
    sources: List<BrowseSource>,
    catalog: SourceCatalog,
    publications: ExtensionPublicationCatalog,
    onMigrate: (MigrationCandidate, BrowseManga) -> Unit,
) {
    val strings = LocalShinsouStrings.current
    if (migrations.isEmpty()) {
        EmptyState(
            title = strings.text(StringKey.NOTHING_TO_MIGRATE),
            message = strings.text(StringKey.MIGRATION_SUGGESTIONS_APPEAR_AFTER_COMPATIBLE_SOURCES_ARE),
            icon = { Icon(Icons.Outlined.SwapHoriz, null, Modifier.size(30.dp)) },
        )
        return
    }
    LazyColumn(
        contentPadding = PaddingValues(start = 14.dp, end = 14.dp, bottom = 104.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        val rebindable = rebindableTitleCount(migrations, sources)
        if (rebindable > 0) {
            item(key = "rebind-banner") {
                Card(Modifier.fillMaxWidth()) {
                    Text(
                        strings.text(StringKey.REBIND_TITLES_TO_NEW_SOURCE_X, rebindable.toString()),
                        modifier = Modifier.padding(14.dp),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }
        items(migrations, key = { it.mangaId }) { candidate ->
            MigrationCandidateCard(candidate, sources, catalog, publications, onMigrate)
        }
    }
}

@Composable
private fun MigrationCandidateCard(
    candidate: MigrationCandidate,
    sources: List<BrowseSource>,
    catalog: SourceCatalog,
    publications: ExtensionPublicationCatalog,
    onMigrate: (MigrationCandidate, BrowseManga) -> Unit,
    workDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    val strings = LocalShinsouStrings.current
    val scope = rememberCoroutineScope()
    // The current source is not installed, so its kind is unknown: the user names it instead of
    // mixing manga and novel sources.
    var chosenType by remember(candidate.mangaId, candidate.contentType) { mutableStateOf(candidate.contentType) }
    val targetSources = remember(sources, candidate, chosenType) {
        eligibleMigrationSources(sources, candidate.copy(contentType = chosenType))
    }
    val sourceByIdentity = remember(targetSources) { targetSources.associateBy(BrowseSource::identityKey) }
    // Null searches every source of the same kind at once, by the title as it stands.
    // The suggestion preselects only until the user picks; a changed or withdrawn suggestion
    // follows the candidate, a manual pick (including "all sources") stays.
    var manualChoice by remember(candidate.mangaId) { mutableStateOf<ManualTargetChoice?>(null) }
    val selectedSourceKey = effectiveTargetKey(manualChoice, candidate.suggestedTarget, sourceByIdentity.keys)
    val selectedSource = selectedSourceKey?.let(sourceByIdentity::get)
    // A picked source that went away (disabled, removed, other kind) is reported, never widened
    // into a search of every source.
    val manualTargetGone = manualTargetUnavailable(manualChoice, sourceByIdentity.keys)
    var sourceMenuVisible by remember(candidate.mangaId) { mutableStateOf(false) }
    var searchQuery by remember(candidate.mangaId) { mutableStateOf(candidate.title) }
    fun BrowseManga.migrationSource(): BrowseSource? = offeredMigrationSource(this, targetSources)
    // A search outlives the composition that started it: it checks these, never what it captured.
    val latestTargetSources by rememberUpdatedState(targetSources)
    val latestSelectedSourceKey by rememberUpdatedState(selectedSourceKey)
    val latestManualTargetGone by rememberUpdatedState(manualTargetGone)
    var searchResults by remember(candidate.mangaId, selectedSourceKey, candidate.suggestions) {
        mutableStateOf(
            rankBrowseResults(
                candidate.title,
                candidate.suggestions.filter { item ->
                    item.migrationSource()?.let { selectedSource == null || it == selectedSource } == true
                },
            ),
        )
    }
    var searchLoading by remember(candidate.mangaId) { mutableStateOf(false) }
    var searchError by remember(candidate.mangaId) { mutableStateOf<String?>(null) }
    var pendingTarget by remember(candidate.mangaId) { mutableStateOf<BrowseManga?>(null) }
    var searchJob by remember(candidate.mangaId) { mutableStateOf<Job?>(null) }
    // Results and an open confirmation only ever name sources the card can still offer; a search
    // started for another choice of sources is dropped.
    LaunchedEffect(targetSources, selectedSourceKey, manualTargetGone) {
        searchJob?.let { running ->
            running.cancel()
            searchJob = null
            searchLoading = false
        }
        if (manualTargetGone) {
            searchResults = emptyList()
            pendingTarget = null
            searchError = null
        } else {
            searchResults = searchResults.filter { it.migrationSource() != null }
            if (pendingTarget?.migrationSource() == null) pendingTarget = null
        }
    }

    suspend fun searchOne(source: BrowseSource, query: String): List<BrowseManga> {
        val key = source.sourceKey
        return if (key != null) {
            publications.searchSourceV2(key, query, page = 0).items.map { it.toBrowseManga(source) }
        } else {
            catalog.browseSource(source.id, query, page = 1).items
        }
    }

    fun searchSelectedSource() {
        if (manualTargetGone) return
        val searched = selectedSource?.let(::listOf) ?: targetSources
        val submittedQuery = searchQuery.trim()
        if (searched.isEmpty() || submittedQuery.isEmpty() || searchLoading) return
        searchLoading = true
        searchError = null
        val searchedKey = selectedSourceKey
        searchJob = scope.launch {
            val self = coroutineContext.job
            try {
                withFrameNanos { }
                val outcomes = withContext(workDispatcher) {
                    val permits = Semaphore(MIGRATION_SEARCH_PARALLELISM)
                    searched.map { source ->
                        async {
                            permits.withPermit {
                                try {
                                    searchOne(source, submittedQuery) to null
                                } catch (cancelled: CancellationException) {
                                    // This search being cancelled ends it; a source that only threw
                                    // a cancellation of its own (an internal timeout) failed.
                                    ensureActive()
                                    emptyList<BrowseManga>() to (
                                        cancelled.message ?: strings.text(StringKey.UNABLE_TO_SEARCH_X, source.name)
                                        )
                                } catch (error: Throwable) {
                                    emptyList<BrowseManga>() to (
                                        error.localizedSourceFailure(strings)
                                            ?: error.message ?: strings.text(StringKey.UNABLE_TO_SEARCH_X, source.name)
                                        )
                                }
                            }
                        }
                    }.awaitAll()
                }
                // The sources may have changed while the search ran: nothing is written for a choice
                // that is no longer the card's, and only still-offered sources' results are kept.
                if (latestManualTargetGone || latestSelectedSourceKey != searchedKey) return@launch
                val found = outcomes.flatMap { it.first }.filter { offeredMigrationSource(it, latestTargetSources) != null }
                val failures = outcomes.mapNotNull { it.second }
                searchResults = rankBrowseResults(submittedQuery, found)
                searchError = when {
                    failures.isEmpty() -> null
                    found.isEmpty() && failures.size == searched.size -> failures.first()
                    else -> strings.text(StringKey.X_OF_X_SOURCES_COULD_NOT_BE, failures.size.toString(), searched.size.toString())
                }
            } finally {
                // However it ended, this search no longer loads; a newer search keeps its own state.
                if (searchJob === self) {
                    searchLoading = false
                    searchJob = null
                }
            }
        }
    }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(candidate.title, style = MaterialTheme.typography.titleLarge)
            Text(
                strings.text(StringKey.CURRENT_SOURCE_X, candidate.currentSourceName) + " · " +
                    strings.text(StringKey.TYPE_X, candidate.contentType.migrationLabel(strings)),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val suggested = candidate.suggestedTarget
            if (manualChoice == null && suggested != null && selectedSource?.identityKey == suggested.sourceIdentityKey) {
                Text(
                    strings.text(StringKey.SUGGESTED_TARGET_SOURCE_PRESELECTED, suggested.publisherIdSuffix),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            if (candidate.contentType == PluginContentType.BOTH) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(strings.text(StringKey.THIS_TITLE_IS_A), style = MaterialTheme.typography.bodySmall)
                    listOf(PluginContentType.MANGA, PluginContentType.NOVEL).forEach { type ->
                        FilterChip(
                            selected = chosenType == type,
                            onClick = { chosenType = if (chosenType == type) PluginContentType.BOTH else type },
                            label = { Text(type.migrationLabel(strings)) },
                        )
                    }
                }
            }
            // Outside the branches below: also shown when the picked source was the last one offered.
            if (manualTargetGone) {
                Text(
                    strings.text(StringKey.SELECTED_TARGET_SOURCE_UNAVAILABLE),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (targetSources.isEmpty()) {
                Text(
                    strings.text(StringKey.INSTALL_OR_ENABLE_ANOTHER_COMPATIBLE_SOURCE_TO),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                // The source picker gets its own line: sharing one with the title field left the
                // field a couple of characters wide on phones.
                Box(Modifier.fillMaxWidth()) {
                    OutlinedButton(onClick = { sourceMenuVisible = true }, modifier = Modifier.fillMaxWidth()) {
                        Icon(Icons.Outlined.Language, null, Modifier.size(17.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(
                            selectedSource?.name
                                ?: if (manualTargetGone) strings.text(StringKey.TARGET_SOURCE_UNAVAILABLE)
                                else strings.text(StringKey.ALL_X_SOURCES_X, chosenType.migrationLabel(strings), targetSources.size.toString()),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    DropdownMenu(
                        expanded = sourceMenuVisible,
                        onDismissRequest = { sourceMenuVisible = false },
                    ) {
                        DropdownMenuItem(
                            text = { Text(strings.text(StringKey.ALL_X_SOURCES_X, chosenType.migrationLabel(strings), targetSources.size.toString())) },
                            onClick = {
                                manualChoice = ManualTargetChoice(null)
                                sourceMenuVisible = false
                                searchError = null
                            },
                        )
                        targetSources.forEach { source ->
                            DropdownMenuItem(
                                text = { Text("${source.name} · ${source.language.uppercase()}") },
                                onClick = {
                                    manualChoice = ManualTargetChoice(source.identityKey)
                                    sourceMenuVisible = false
                                    searchError = null
                                },
                            )
                        }
                    }
                }
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        label = { Text(strings.text(StringKey.SEARCH_TITLE)) },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    Button(
                        onClick = ::searchSelectedSource,
                        enabled = searchQuery.isNotBlank() && !searchLoading && !manualTargetGone,
                    ) {
                        if (searchLoading) {
                            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        } else {
                            Icon(Icons.Outlined.Search, strings.search, Modifier.size(18.dp))
                        }
                    }
                }
                searchError?.let { error ->
                    Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
                val showSearchHint = !searchLoading && searchResults.isEmpty() && searchError == null
                if (showSearchHint && !manualTargetGone) {
                    Text(
                        strings.text(StringKey.CHOOSE_A_TARGET_SOURCE_ADJUST_THE_TITLE),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else if (searchResults.isNotEmpty()) {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        items(searchResults.take(MIGRATION_RESULT_LIMIT), key = { "migration:${it.identityKey}" }) { target ->
                            Column(Modifier.width(112.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                BrowseResultCard(target, onClick = { if (target.migrationSource() != null) pendingTarget = target })
                                target.migrationSource()?.let { source ->
                                    Text(
                                        source.name,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    pendingTarget?.let { target ->
        AlertDialog(
            modifier = Modifier.dismissKeyboardOnMobileBlankTap(),
            onDismissRequest = { pendingTarget = null },
            title = {
                Text(
                    if (chosenType == PluginContentType.NOVEL) strings.text(StringKey.MIGRATE_TO_THIS_NOVEL)
                    else strings.text(StringKey.MIGRATE_TO_THIS_MANGA),
                )
            },
            text = {
                Text(
                    strings.text(StringKey.REPLACE_X_WITH_X_READ_PROGRESS_CATEGORIES, candidate.title, target.title),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingTarget = null
                        // Checked again at the moment of confirmation: the source must still be offered.
                        if (!manualTargetGone && target.migrationSource() != null) onMigrate(candidate, target)
                    },
                ) { Text(strings.migration, color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { pendingTarget = null }) { Text(strings.cancel) }
            },
        )
    }
}
