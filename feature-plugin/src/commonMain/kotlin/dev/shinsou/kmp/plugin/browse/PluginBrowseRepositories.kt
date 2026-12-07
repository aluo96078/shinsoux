package dev.shinsou.kmp.plugin.browse

import kotlinx.coroutines.sync.Mutex
import dev.shinsou.kmp.concurrent.runCatchingCancellable
import dev.shinsou.kmp.data.ShinsouRepository
import dev.shinsou.kmp.data.SnapshotChange
import dev.shinsou.kmp.domain.model.ExtensionRepo
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import dev.shinsou.kmp.plugin.contracts.BrowseRepositorySuggestion
import dev.shinsou.kmp.plugin.model.ExtensionRepository
import dev.shinsou.kmp.plugin.repository.ExtensionRepositoryClient
import dev.shinsou.kmp.plugin.repository.ExtensionRepositoryException
import dev.shinsou.kmp.plugin.trust.PublisherTrustStore

private const val PORTABLE_REPOSITORY_MIGRATION_KEY: String =
    "plugin.repositories.portable-migration.v1"

private const val DISMISSED_SUGGESTIONS_KEY: String =
    "plugin.repositories.dismissed-suggestions.v1"
private const val FORMER_BUNDLED_SEED_URL: String =
    "https://raw.githubusercontent.com/aluo96078/shinsou_plugin/master"
private const val FORMER_BUNDLED_SEED_REMOVAL_KEY: String =
    "plugin.repositories.remove-bundled-seed.v1"

/** The configured repositories: portable-snapshot mirroring, account suggestions and device-local package lists. */
internal class PluginBrowseRepositories(
    private val shared: PluginBrowseState,
    deps: PluginBrowseDependencies,
) {
    private val repositoryClient = deps.repositoryClient
    private val repositoryStore = deps.repositoryStore
    private val keyValueStore = deps.keyValueStore
    private val portableRepository = deps.portableRepository
    private val accountRepositories = deps.accountRepositories

    private val dismissedSuggestionsMutex = Mutex()
    private val packageListsMutex = Mutex()

    /**
     * On upgraded installs, imports the legacy KV list once when the portable snapshot has never
     * owned repository state. After that one-time bridge, the snapshot is authoritative: every
     * refresh replaces the KV mirror exactly, including removals made by restore or sync.
     */
    internal suspend fun reconcilePortableRepositories() {
        reconcilePortableRepositoryStorage()
    }

    internal suspend fun reconcilePortableRepositoryStorage() {
        portableRepository?.let { portable ->
            val migrationComplete = keyValueStore.getString(PORTABLE_REPOSITORY_MIGRATION_KEY) == "true"
            if (!migrationComplete) {
                val legacyRepositories = repositoryStore.list()
                    .distinctBy { it.baseUrl }
                    .map { it.toPortableRepository() }
                // Until the legacy list is in, or someone else put repositories there first.
                var settled = legacyRepositories.isEmpty()
                while (!settled) {
                    val current = portable.currentSnapshot
                    settled = current.extensionRepositories.isNotEmpty() ||
                        portable.replaceSnapshotIfRevision(
                            expectedRevision = current.revision,
                            imported = current.copy(extensionRepositories = legacyRepositories),
                            change = SnapshotChange.EDIT,
                        ) != null
                }
                keyValueStore.putString(PORTABLE_REPOSITORY_MIGRATION_KEY, "true")
            }
            removeFormerBundledSeed(portable)
            mirrorPortableRepositoriesToKeyValue(portable)
        }
    }

    /**
     * Older versions silently seeded one repository that no longer exists. Remove that automatic
     * seed once (guarded by a persisted flag); a repository the user adds later, including a
     * differently spelled URL of the same project, is never touched.
     */
    private suspend fun removeFormerBundledSeed(portable: ShinsouRepository) {
        if (keyValueStore.getString(FORMER_BUNDLED_SEED_REMOVAL_KEY) == "true") return
        val seedUrl = normalizeRepositoryInput(FORMER_BUNDLED_SEED_URL)
        if (portable.currentSnapshot.extensionRepositories.any { it.baseUrl == seedUrl }) {
            portable.deleteExtensionRepository(seedUrl)
        }
        keyValueStore.putString(FORMER_BUNDLED_SEED_REMOVAL_KEY, "true")
    }

    internal suspend fun saveRepository(repository: ExtensionRepository) {
        val portable = portableRepository
        if (portable == null) {
            repositoryStore.put(repository)
        } else {
            portable.upsertExtensionRepository(repository.toPortableRepository())
            mirrorPortableRepositoriesToKeyValue(portable)
        }
        // Added on purpose (possibly after an earlier dismissal): it is no longer a suggestion to hide.
        val added = suggestionKey(repository.baseUrl)
        updateDismissedSuggestions { dismissed -> dismissed.filterTo(HashSet()) { suggestionKey(it) != added } }
    }

    // ---- packages from the account -----------------------------------------------------------

    /** A device-local set of install keys kept in the plugin KV store (see [DECLINED_PREINSTALL_KEY]). */
    internal suspend fun packageList(key: String): Set<String> =
        keyValueStore.getString(key)
            ?.let { raw -> runCatchingCancellable { Json.decodeFromString(ListSerializer(String.serializer()), raw) }.getOrNull() }
            .orEmpty()
            .toSet()

    internal suspend fun updatePackageList(key: String, change: (Set<String>) -> Set<String>) {
        packageListsMutex.withLock {
            val current = packageList(key)
            val updated = change(current)
            if (updated != current) {
                keyValueStore.putString(key, Json.encodeToString(ListSerializer(String.serializer()), updated.sorted()))
            }
        }
    }

    // ---- repository suggestions from the account ---------------------------------------------

    /**
     * How suggestions are matched: the stored spelling reduced to its base, with the scheme in lower
     * case ("HTTPS://one.example" on the account is the "https://one.example" kept or dismissed here).
     */
    internal fun suggestionKey(url: String): String =
        lowerCaseScheme(runCatching { normalizeRepositoryInput(url) }.getOrDefault(url.trim()))

    /** URLs the user removed or dismissed on this device. Device-local: not synced, kept across sign-out. */
    private suspend fun dismissedSuggestions(): Set<String> =
        keyValueStore.getString(DISMISSED_SUGGESTIONS_KEY)
            ?.let { raw ->
                runCatchingCancellable { Json.decodeFromString(ListSerializer(String.serializer()), raw) }.getOrNull()
            }
            .orEmpty()
            .toSet()

    internal suspend fun updateDismissedSuggestions(change: (Set<String>) -> Set<String>) {
        dismissedSuggestionsMutex.withLock {
            val current = dismissedSuggestions()
            val updated = change(current)
            if (updated != current) {
                keyValueStore.putString(
                    DISMISSED_SUGGESTIONS_KEY,
                    Json.encodeToString(ListSerializer(String.serializer()), updated.sorted()),
                )
            }
        }
    }

    /** The account's repositories minus those this device already has and those it dismissed. */
    internal suspend fun repositorySuggestions(): List<BrowseRepositorySuggestion> {
        val directory = accountRepositories ?: return emptyList()
        val suggested = directory.repositories.value
        if (suggested.isEmpty()) return emptyList()
        val local = (portableRepository?.currentSnapshot?.extensionRepositories?.map { it.baseUrl }
            ?: repositoryStore.list().map { it.baseUrl })
            .mapTo(hashSetOf(), ::suggestionKey)
        // Matched by key: an entry written before keys lower-cased the scheme still hides its URL.
        val dismissed = dismissedSuggestions().mapTo(hashSetOf(), ::suggestionKey)
        return suggested
            .filter { suggestionKey(it.url).let { key -> key !in local && key !in dismissed } }
            .distinctBy { suggestionKey(it.url) }
            .map { BrowseRepositorySuggestion(it.url, it.name, it.signingKeyFingerprint.takeIf(String::isNotBlank)) }
    }

    internal suspend fun publishRepositorySuggestions() {
        val suggestions = repositorySuggestions()
        // Atomic, so a concurrent snapshot rebuild is not overwritten with stale rows.
        shared.mutableState.update { current ->
            if (current.repositorySuggestions == suggestions) current else current.copy(repositorySuggestions = suggestions)
        }
    }

    /** [url] as the trust layer keys it (the client's canonical base URL); as given when it is not a valid repository URL. */
    internal fun trustKeyOf(url: String): String = try {
        repositoryClient.canonicalBaseUrl(url)
    } catch (_: ExtensionRepositoryException.InvalidUrl) {
        normalizeRepositoryInput(url)
    } catch (_: IllegalArgumentException) {
        normalizeRepositoryInput(url) // a malformed percent-encoding in the path
    }

    /**
     * Stored repositories that are the same repository as [url] under any spelling (case, trailing
     * slash, index file name, query): both sides are first reduced with [normalizeRepositoryInput]
     * and then keyed as trust is keyed, so "https://repo.example/index.json" and
     * "HTTPS://repo.example/" match "https://repo.example". Returned as stored (what the stores delete by).
     */
    internal suspend fun storedSpellingsOf(url: String): List<String> {
        val key = trustKeyOf(normalizeRepositoryInput(url))
        return repositoryStore.list().map { it.baseUrl }.filter { trustKeyOf(normalizeRepositoryInput(it)) == key }
    }

    internal suspend fun isConfiguredRepository(normalizedBaseUrl: String): Boolean =
        storedSpellingsOf(normalizedBaseUrl).isNotEmpty()

    internal suspend fun deleteRepository(baseUrl: String) {
        val portable = portableRepository
        if (portable == null) {
            repositoryStore.remove(baseUrl)
            return
        }
        portable.deleteExtensionRepository(baseUrl)
        mirrorPortableRepositoriesToKeyValue(portable)
    }

    private suspend fun mirrorPortableRepositoriesToKeyValue(portable: ShinsouRepository) {
        while (true) {
            val snapshot = portable.currentSnapshot
            val repositories = snapshot.extensionRepositories.map { it.toPluginRepository() }
            val stored = repositoryStore.list()
            if (stored != repositories) {
                val selected = repositoryStore.selected()
                stored.forEach { repositoryStore.remove(it.baseUrl) }
                repositories.forEach { repositoryStore.put(it) }
                repositoryStore.select(
                    selected?.takeIf { selectedId -> repositories.any { it.baseUrl == selectedId } },
                )
            }
            if (portable.currentSnapshot.revision == snapshot.revision) return
        }
    }

    private fun ExtensionRepository.toPortableRepository(): ExtensionRepo = ExtensionRepo(
        baseUrl = baseUrl,
        name = name,
        shortName = shortName,
        website = website,
        signingKeyFingerprint = signingKeyFingerprint,
    )

    private fun ExtensionRepo.toPluginRepository(): ExtensionRepository = ExtensionRepository(
        baseUrl = baseUrl,
        name = name,
        shortName = shortName,
        website = website,
        signingKeyFingerprint = signingKeyFingerprint,
    )

    internal fun normalizeRepositoryInput(value: String): String = normalizeRepositoryUrlInput(value)
}

/** [url] with the scheme before "://" in lower case; as given without one. */
private fun lowerCaseScheme(url: String): String {
    val end = url.indexOf("://")
    return if (end <= 0) url else url.substring(0, end).lowercase() + url.substring(end)
}

/**
 * A repository URL as typed or stored, reduced to its base: trimmed, without a trailing slash, and
 * without an index file name ("index.json", "index.min.json", "repo.json") with its query.
 */
internal fun normalizeRepositoryUrlInput(value: String): String {
    val trimmed = value.trim().trimEnd('/')
    val pathWithoutQuery = trimmed.substringBefore('?').substringBefore('#')
    val fileName = pathWithoutQuery.substringAfterLast('/')
    return if (fileName == "index.json" || fileName == "index.min.json" || fileName == "repo.json") {
        pathWithoutQuery.substringBeforeLast('/').trimEnd('/')
    } else {
        trimmed
    }
}

/**
 * The key the trust layer pins [baseUrl] under, when the account may carry it: https after the
 * stored spelling is reduced as [PluginBrowseRepositories.storedSpellingsOf] reduces it (so
 * "…/index.json", a trailing slash or an upper-case scheme is the pinned repository). Null for
 * http and for a URL that is not a valid repository URL.
 */
internal fun syncableTrustKeyOf(baseUrl: String, client: ExtensionRepositoryClient): String? {
    val base = normalizeRepositoryUrlInput(baseUrl)
    val key = if (base.startsWith("https://", ignoreCase = true)) {
        try {
            client.canonicalBaseUrl(base)
        } catch (_: ExtensionRepositoryException.InvalidUrl) {
            null
        } catch (_: IllegalArgumentException) {
            null // a malformed percent-encoding in the path
        }
    } else {
        null
    }
    return key?.takeIf { it.startsWith("https://", ignoreCase = true) }
}

/**
 * Which of [baseUrls] may be uploaded as they are written: the trust key of each ([syncableTrustKeyOf]) is
 * pinned to a publisher in [publishers] (all read in one step, one snapshot of the pins), and the key says all
 * of what is written (the scheme in any case apart). Normalization drops a query, a fragment, an index file
 * name and a trailing slash from the spelling that is looked up; the spelling that goes to the account is the
 * one written, so one that normalization would change is not carried (it could hold a token the pin never covered).
 */
internal suspend fun repositoriesMaySync(baseUrls: Set<String>, client: ExtensionRepositoryClient, publishers: PublisherTrustStore): Set<String> {
    val keys = HashMap<String, String>()
    for (url in baseUrls) {
        val key = syncableTrustKeyOf(url, client) ?: continue
        if (lowerCaseScheme(url) == lowerCaseScheme(key)) keys[url] = key
    }
    val pinned = publishers.pinnedRepositories(keys.values.toSet())
    return keys.filterValues { it in pinned }.keys
}
