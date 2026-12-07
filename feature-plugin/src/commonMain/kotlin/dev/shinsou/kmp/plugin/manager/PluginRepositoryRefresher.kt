@file:OptIn(dev.shinsou.kmp.plugin.v2.ExtensionImplementationApi::class)

package dev.shinsou.kmp.plugin.manager

import dev.shinsou.kmp.plugin.server.ServerSourceIdentity
import dev.shinsou.kmp.concurrent.runCatchingCancellable
import dev.shinsou.kmp.plugin.v2.ExtensionImplementationApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import dev.shinsou.kmp.plugin.model.ExtensionDescriptor
import dev.shinsou.kmp.plugin.model.ExtensionRepository
import dev.shinsou.kmp.plugin.model.ExtensionState
import dev.shinsou.kmp.plugin.model.LegacyExtensionIndexEntry
import dev.shinsou.kmp.plugin.model.PluginContentType
import dev.shinsou.kmp.plugin.model.PluginIndexEntry
import dev.shinsou.kmp.plugin.model.PluginInstallKeys
import dev.shinsou.kmp.plugin.model.StoredPlugin
import dev.shinsou.kmp.plugin.model.admissionFingerprint
import dev.shinsou.kmp.plugin.model.installedContentType
import dev.shinsou.kmp.plugin.model.resolveEntryContentType
import dev.shinsou.kmp.plugin.model.withInstalledFallback
import dev.shinsou.kmp.plugin.repository.RepositoryIndex
import dev.shinsou.kmp.plugin.repository.RepositoryIndexSnapshot
import dev.shinsou.kmp.plugin.trust.PluginVerifier
import dev.shinsou.kmp.plugin.trust.RepositoryTrustException

private fun Throwable.isUntrustedRepository(): Boolean =
    generateSequence(this) { it.cause }.any { it is RepositoryTrustException.UntrustedRepository }

/** The repository's index did not arrive within its refresh deadline. */
internal class RepositoryRefreshTimeoutException(baseUrl: String, timeoutMillis: Long) :
    Exception("Repository $baseUrl did not respond within ${timeoutMillis / 1000}s")

internal const val DEFAULT_REFRESH_CONCURRENCY: Int = 4

/** Repository index refresh and the install keys (D6) a repository's packages get on this device. */
internal class PluginRepositoryRefresher(
    private val state: PluginManagerState,
    deps: PluginManagerDependencies,
) {
    private val repositoryClient = deps.repositoryClient
    private val packageStore = deps.packageStore
    private val executionTierGate = deps.executionTierGate
    private val developerRepository = deps.developerRepository

    /**
     * Fetches every repository's index with bounded concurrency ([maxConcurrency]) and folds the
     * outcomes together in the order of [repositories]. Each repository first runs [beforeFetch]
     * (publisher documents, which carry their own per-document deadlines), then its index fetch with
     * its own [perRepositoryTimeoutMillis]: a stalled repository becomes a
     * [RepositoryRefreshTimeoutException] failure of that repository alone, the others are unaffected.
     * Turning an index into rows is part of the same repository's outcome: an index that parses but
     * cannot be listed (an asset path this client refuses) fails that repository alone too.
     * Only the fetches run concurrently; the shared result state is built sequentially.
     */
    internal suspend fun refreshWithAdmissions(
        repositories: List<ExtensionRepository>,
        perRepositoryTimeoutMillis: Long? = null,
        maxConcurrency: Int = DEFAULT_REFRESH_CONCURRENCY,
        beforeFetch: suspend (ExtensionRepository) -> Unit = {},
    ): PluginManager.RepositoryRefreshResult {
        // A repository refresh changes the metadata/admission snapshot from which host actions
        // are selected. Revoke before and after the fetch so neither an old grant nor one issued
        // while remote I/O was in flight survives the snapshot boundary.
        state.packageMutationMutex.withLock { state.invalidateWebChallengeGrants() }
        try {
        val installed = packageStore.list().associateBy { it.manifest.id }
        val result = linkedMapOf<String, ExtensionDescriptor>()

        installed.values.forEach { stored -> result[stored.manifest.id] = installedDescriptor(stored) }

        val snapshots = linkedMapOf<String, RepositoryIndexSnapshot>()
        val needingTrust = linkedSetOf<String>()
        val failures = linkedMapOf<String, Throwable>()
        val permits = Semaphore(maxConcurrency.coerceAtLeast(1))
        val outcomes = coroutineScope {
            repositories.map { repository ->
                async { permits.withPermit { fetchOutcome(repository, perRepositoryTimeoutMillis, beforeFetch) } }
            }.awaitAll()
        }
        repositories.zip(outcomes).forEach { (repository, fetchedOutcome) ->
            val outcome = fetchedOutcome.listed(repository, installed)
            when (outcome) {
                // Only a developer-mode server can be plain HTTP: one that is stopped, or refused
                // because the mode is off, must not fail every other repository's refresh.
                is FetchOutcome.Failed -> when {
                    repository.baseUrl.trim().startsWith("http://", ignoreCase = true) -> Unit
                    // A repository that switched to signed publishing waits for the user to trust its
                    // publisher; installed packages keep running, and the others still refresh.
                    outcome.error.isUntrustedRepository() -> needingTrust += repository.baseUrl
                    // Any other failure (a 404, a bad index, a timeout) is that repository's alone: the
                    // others still refresh and their results are used. The caller decides how to surface it.
                    else -> failures[repository.baseUrl] = outcome.error
                }
                is FetchOutcome.Fetched -> {
                    snapshots[repository.baseUrl] = outcome.snapshot
                    result.putAll(outcome.descriptors)
                }
            }
        }
        // Only a repository that answered replaces what it was last known to publish: a list
        // that could not be fetched says nothing about what was withdrawn.
        state.repositoryPackages = state.repositoryPackages + snapshots.keys.associateWith { baseUrl ->
            result.values.filter { it.repositoryBaseUrl == baseUrl }
        }
        return PluginManager.RepositoryRefreshResult(result.values.sortedWith(
            compareBy<ExtensionDescriptor> { it.state == ExtensionState.AVAILABLE }
                .thenBy { it.name.lowercase() },
        ), snapshots.toMap(), needingTrust, failures.toMap())
        } finally {
            state.packageMutationMutex.withLock { state.invalidateWebChallengeGrants() }
        }
    }

    private sealed interface FetchOutcome {
        class Fetched(
            val snapshot: RepositoryIndexSnapshot,
            val descriptors: Map<String, ExtensionDescriptor> = emptyMap(),
        ) : FetchOutcome
        class Failed(val error: Throwable) : FetchOutcome
    }

    /**
     * The rows a fetched index lists, built apart from the shared result so that an index this
     * client cannot list (an asset path it refuses) is a failure of [repository] alone.
     */
    private suspend fun FetchOutcome.listed(
        repository: ExtensionRepository,
        installed: Map<String, StoredPlugin>,
    ): FetchOutcome = when (this) {
        is FetchOutcome.Failed -> this
        is FetchOutcome.Fetched -> try {
            val installKeyOf = installKeyResolver(repository)
            val descriptors = linkedMapOf<String, ExtensionDescriptor>()
            addIndexDescriptors(snapshot.index, repository, installKeyOf, installed, descriptors)
            FetchOutcome.Fetched(snapshot, descriptors)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            FetchOutcome.Failed(error)
        }
    }

    /** One repository's fetch; never throws except for cancellation of the caller. */
    private suspend fun fetchOutcome(
        repository: ExtensionRepository,
        timeoutMillis: Long?,
        beforeFetch: suspend (ExtensionRepository) -> Unit,
    ): FetchOutcome = try {
        // Publisher documents keep their own per-document deadlines, so a stalled rotation can
        // neither skip the withdrawals and key revocation after it nor use up the index deadline.
        beforeFetch(repository)
        val fetch: suspend () -> RepositoryIndexSnapshot = { repositoryClient.fetchIndexSnapshot(repository.baseUrl) }
        // withTimeoutOrNull only swallows its own timeout, so an outer cancellation still propagates.
        val snapshot = if (timeoutMillis == null) fetch() else withTimeoutOrNull(timeoutMillis) { fetch() }
        if (snapshot != null) FetchOutcome.Fetched(snapshot)
        else FetchOutcome.Failed(RepositoryRefreshTimeoutException(repository.baseUrl, timeoutMillis ?: 0L))
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Throwable) {
        FetchOutcome.Failed(error)
    }

    internal fun installedDescriptor(stored: StoredPlugin): ExtensionDescriptor {
        val manifest = stored.manifest
        return ExtensionDescriptor(
            id = manifest.id,
            name = manifest.name,
            version = manifest.version,
            versionCode = manifest.versionCode ?: PluginVerifier.versionInt(manifest.version),
            lang = manifest.lang,
            nsfw = manifest.nsfw,
            sources = manifest.sources.orEmpty(),
            repositoryBaseUrl = stored.metadata.repositoryBaseUrl,
            scriptUrl = null,
            iconUrl = manifest.sources?.firstOrNull()?.baseUrl?.trimEnd('/')?.plus("/favicon.ico"),
            description = null,
            state = ExtensionState.INSTALLED,
            installedVersion = manifest.version,
            contentType = manifest.installedContentType(),
        )
    }

    /** Adds the descriptors a repository's index publishes, with their state against what is installed. */
    private fun addIndexDescriptors(
        index: RepositoryIndex,
        repository: ExtensionRepository,
        installKeyOf: (String) -> String?,
        installed: Map<String, StoredPlugin>,
        result: MutableMap<String, ExtensionDescriptor>,
    ) {
        when (index) {
            is RepositoryIndex.Plugins -> index.entries.forEach { entry ->
                val key = installKeyOf(entry.id) ?: return@forEach
                result[key] = pluginEntryDescriptor(entry, key, repository, installed[key])
            }

            is RepositoryIndex.Legacy -> index.entries.forEach { entry ->
                // ADR-0014 §4: a repository cannot list a package in the host's own namespace.
                if (ServerSourceIdentity.isHostReserved(entry.pkg)) return@forEach
                result[entry.pkg] = legacyEntryDescriptor(entry, repository, installed[entry.pkg])
            }
            is RepositoryIndex.Combined -> index.plugins.forEach { entry ->
                val key = installKeyOf(entry.id) ?: return@forEach
                result[key] = pluginEntryDescriptor(entry, key, repository, installed[key])
            }
        }
    }

    private fun legacyEntryDescriptor(
        entry: LegacyExtensionIndexEntry,
        repository: ExtensionRepository,
        local: StoredPlugin?,
    ): ExtensionDescriptor {
        val localCode = local?.manifest?.versionCode
            ?: local?.manifest?.version?.let(PluginVerifier::versionInt)
        val state = when {
            local == null -> ExtensionState.AVAILABLE
            localCode == null || entry.code > localCode ||
                (entry.code == localCode && entry.version != local.manifest.version) ->
                ExtensionState.UPDATE_AVAILABLE
            else -> ExtensionState.INSTALLED
        }
        return entry.toDescriptor(
            repository,
            state,
            local?.manifest?.version,
            local?.manifest?.installedContentType(),
        )
    }

    private fun pluginEntryDescriptor(
        entry: PluginIndexEntry,
        key: String,
        repository: ExtensionRepository,
        local: StoredPlugin?,
    ): ExtensionDescriptor {
        val state = when {
            local == null -> ExtensionState.AVAILABLE
            entry.versionCode > (local.manifest.versionCode
                ?: PluginVerifier.versionInt(local.manifest.version)) -> ExtensionState.UPDATE_AVAILABLE
            entry.versionCode == (local.manifest.versionCode
                ?: PluginVerifier.versionInt(local.manifest.version)) &&
                entry.version != local.manifest.version -> ExtensionState.UPDATE_AVAILABLE
            // A development build changes without a version bump.
            PluginInstallKeys.isDeveloperKey(key) && entry.sha256 != null &&
                !entry.sha256.equals(local.metadata.installedSha256, ignoreCase = true) -> ExtensionState.UPDATE_AVAILABLE
            else -> ExtensionState.INSTALLED
        }
        return entry.toDescriptor(
            repository,
            state,
            local?.manifest?.version,
            local?.manifest?.installedContentType(),
        ).copy(id = key)
    }

    /**
     * The install key a [repository]'s package ids get on this device (D6); null for an id that
     * cannot be installed, and for every id of a repository URL this client refuses. Refresh, the
     * UI lookup and install all derive keys here, so they always agree.
     */
    internal suspend fun installKeyResolver(repository: ExtensionRepository): (String) -> String? {
        val canonical = runCatchingCancellable { repositoryClient.canonicalBaseUrl(repository.baseUrl) }.getOrNull() ?: return { null }
        val publisherId = executionTierGate?.publisherForRepository(canonical)
        // ADR-0002 §8.1: an unsigned developer-mode repository gets its own `~dev` identities.
        if (publisherId == null && developerRepository(canonical)) {
            return { packageId -> runCatching { PluginInstallKeys.developerInstallKey(packageId) }.getOrNull() }
        }
        return { packageId -> runCatching { PluginInstallKeys.installKey(packageId, publisherId) }.getOrNull() }
    }

    /** The install key [entry] of [repository] has, or would have, on this device. */
    suspend fun installKeyFor(repository: ExtensionRepository, entry: PluginIndexEntry): String? =
        installKeyResolver(repository)(entry.id)

    /**
     * What the added repositories last said they publish, installed here or not. Empty until a
     * repository has been refreshed in this run; starts nothing.
     */
    fun knownRepositoryPackages(): Collection<ExtensionDescriptor> = state.repositoryPackages.values.flatten()

    /** Forgets what repositories other than [baseUrls] published: they are no longer added. */
    fun retainRepositoryPackages(baseUrls: Collection<String>) {
        val kept = baseUrls.toSet()
        state.repositoryPackages = state.repositoryPackages.filterKeys { it in kept }
    }

    private fun PluginIndexEntry.toDescriptor(
        repository: ExtensionRepository,
        state: ExtensionState,
        installedVersion: String?,
        installedContentType: PluginContentType? = null,
    ): ExtensionDescriptor = ExtensionDescriptor(
        id = id,
        name = name,
        version = version,
        versionCode = versionCode,
        lang = lang,
        nsfw = nsfw == 1,
        sources = sources.orEmpty(),
        repositoryBaseUrl = repository.baseUrl,
        scriptUrl = scriptUrl,
        iconUrl = iconUrl?.let { repositoryClient.resolveAssetUrl(repository.baseUrl, it) }
            ?: sources?.firstOrNull()?.baseUrl?.trimEnd('/')?.plus("/favicon.ico"),
        description = description,
        state = state,
        installedVersion = installedVersion,
        contentType = resolveEntryContentType(type, contentType, sources.orEmpty())
            .withInstalledFallback(installedContentType),
        admissionFingerprint = admissionFingerprint(),
    )

    private fun LegacyExtensionIndexEntry.toDescriptor(
        repository: ExtensionRepository,
        state: ExtensionState,
        installedVersion: String?,
        installedContentType: PluginContentType? = null,
    ): ExtensionDescriptor = ExtensionDescriptor(
        id = pkg,
        name = name,
        version = version,
        versionCode = code,
        lang = lang,
        nsfw = nsfw == 1,
        sources = sources.orEmpty(),
        repositoryBaseUrl = repository.baseUrl,
        scriptUrl = null,
        iconUrl = repository.baseUrl.trimEnd('/') + "/icon/$pkg.png",
        description = null,
        state = state,
        installedVersion = installedVersion,
        contentType = resolveEntryContentType(type, contentType, sources.orEmpty())
            .withInstalledFallback(installedContentType),
        admissionFingerprint = admissionFingerprint(),
    )
}
