package dev.shinsou.kmp.plugin.browse

import dev.shinsou.kmp.concurrent.runCatchingCancellable
import dev.shinsou.kmp.logging.Log
import dev.shinsou.kmp.plugin.contracts.NewServerSource
import dev.shinsou.kmp.plugin.contracts.ServerSourceSummary
import dev.shinsou.kmp.plugin.contracts.ServerSources
import dev.shinsou.kmp.plugin.server.ServerAuthMode
import dev.shinsou.kmp.plugin.server.ServerProbeRequest
import dev.shinsou.kmp.plugin.server.ServerProbeResult
import dev.shinsou.kmp.plugin.server.ServerSecret
import dev.shinsou.kmp.plugin.server.ServerSourceConfig
import dev.shinsou.kmp.plugin.server.ServerSourceRuntimeHost
import dev.shinsou.kmp.plugin.server.ServerSourceStore
import dev.shinsou.kmp.plugin.server.takeWhole
import kotlinx.coroutines.flow.StateFlow
import kotlin.time.Clock
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * The secret saved with [this] server: the key of an OPDS start feed is the one its test used, and
 * a catalogue that opens without signing in checked no password, so none is saved for it.
 */
internal fun NewServerSource.secretToSave(): ServerSecret? = probe.urlKey ?: secret.takeUnless { probe.opensWithoutSignIn }

/**
 * ADR-0014 §9: the add-server flow and the server list. Every change re-publishes the Sources
 * list, so an added server shows up (and a removed one disappears) without a manual refresh.
 */
internal class PluginServerSources(
    private val host: ServerSourceRuntimeHost,
    private val core: PluginBrowseCore,
) : ServerSources {
    override val serverSources: StateFlow<List<ServerSourceSummary>> get() = host.summaries

    override val unreadableServers: StateFlow<List<ServerSourceStore.UnreadableServer>> get() = host.store.unreadable

    override suspend fun clearUnreadableServers(shown: List<ServerSourceStore.UnreadableServer>) {
        host.clearUnreadable(shown)
        // Cleared: a Sources list that fails to rebuild is no failed reset.
        rebuildSources()
    }

    override suspend fun probeServer(request: ServerProbeRequest): ServerProbeResult = host.probe(request)

    @OptIn(ExperimentalUuidApi::class)
    override suspend fun addServer(server: NewServerSource): ServerSourceSummary {
        val probe = server.probe
        // The key of an OPDS start feed is the credential that test used; nothing else goes with it.
        val secret = server.secretToSave()
        val instanceId = Uuid.random().toString()
        val config = ServerSourceConfig(
            instanceId = instanceId,
            kind = probe.kind,
            displayName = server.displayName.trim().takeWhole(ServerSourceConfig.MAX_DISPLAY_NAME),
            baseUrl = probe.baseUrl,
            catalogPath = probe.catalogPath,
            authMode = when (secret) {
                null -> ServerAuthMode.NONE
                is ServerSecret.Basic -> ServerAuthMode.BASIC
                is ServerSecret.ApiKey -> ServerAuthMode.API_KEY
            },
            username = (secret as? ServerSecret.Basic)?.username,
            pinnedCertSha256 = probe.pinnedCertSha256,
            createdAtEpochMillis = Clock.System.now().toEpochMilliseconds(),
        )
        // Stored, the add succeeded, even when the server did not start (it is listed as not active)
        // or the Sources list fails to rebuild (it is rebuilt on the next refresh): reporting either
        // as a failed add would have the user add the same server twice.
        var stored: ServerSourceSummary? = null
        val saved = runCatchingCancellable { host.save(config, secret) { stored = it } }
        val summary = stored ?: throw saved.exceptionOrNull() ?: IllegalStateException("The server was not stored")
        saved.onFailure { error -> Log.warnKindOnly(TAG, error) { "A server was added but did not start" } }
        rebuildSources()
        return summary
    }

    override suspend fun updateServer(instanceId: String, displayName: String?, enabled: Boolean?, groupSeries: Boolean?) {
        host.update(instanceId) { current ->
            current.copy(
                displayName = displayName?.trim()?.takeWhole(ServerSourceConfig.MAX_DISPLAY_NAME)?.ifEmpty { null } ?: current.displayName,
                enabled = enabled ?: current.enabled,
                groupSeries = groupSeries ?: current.groupSeries,
            )
        }
        // Stored: a Sources list that fails to rebuild is no failed change.
        rebuildSources()
    }

    override suspend fun changeServerAddress(shown: ServerSourceSummary, server: NewServerSource) {
        val probe = server.probe
        require(probe.kind == shown.kind) { "A server keeps its kind: another kind is added as a new server" }
        val secret = server.secretToSave()
        host.relocate(shown, secret) { current ->
            current.copy(
                displayName = server.displayName.trim().takeWhole(ServerSourceConfig.MAX_DISPLAY_NAME).ifEmpty { current.displayName },
                baseUrl = probe.baseUrl,
                catalogPath = probe.catalogPath,
                authMode = when (secret) {
                    null -> ServerAuthMode.NONE
                    is ServerSecret.Basic -> ServerAuthMode.BASIC
                    is ServerSecret.ApiKey -> ServerAuthMode.API_KEY
                },
                username = (secret as? ServerSecret.Basic)?.username,
                // The certificate this test met (and the user confirmed) at the new address; none over HTTP.
                pinnedCertSha256 = probe.pinnedCertSha256,
            )
        }
        // Moved and stored: a Sources list that fails to rebuild is no failed change.
        rebuildSources()
    }

    override suspend fun signInServer(shown: ServerSourceSummary, secret: ServerSecret, allowCleartextPassword: Boolean) {
        host.signIn(shown, secret, allowCleartextPassword)
        // Signed in and stored: a Sources list that fails to rebuild is no rejected sign-in.
        rebuildSources()
    }

    override suspend fun trustServerCertificate(shown: ServerSourceSummary, sha256: String) {
        host.trustCertificate(shown.instanceId, sha256, shown.kind, shown.baseUrl)
        // Pinned: a Sources list that fails to rebuild is no failed trust.
        rebuildSources()
    }

    override suspend fun removeServer(instanceId: String) {
        host.remove(instanceId)
        // Removed: a Sources list that fails to rebuild is no failed removal.
        rebuildSources()
    }

    /** Rebuilds the Sources list after a change already stored; a failure is logged, the next refresh rebuilds it. */
    private suspend fun rebuildSources() {
        runCatchingCancellable { core.showInstalledSources() }
            .onFailure { error -> Log.warnKindOnly(TAG, error) { "The Sources list was not rebuilt after a server change" } }
    }

    private companion object {
        const val TAG = "ServerSources"
    }
}
