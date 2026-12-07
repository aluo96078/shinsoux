package dev.shinsou.kmp.plugin.contracts

import dev.shinsou.kmp.plugin.server.ServerAuthMode
import dev.shinsou.kmp.plugin.server.ServerCertificate
import dev.shinsou.kmp.plugin.server.ServerKind
import dev.shinsou.kmp.plugin.server.ServerProbeRequest
import dev.shinsou.kmp.plugin.server.ServerProbeResult
import dev.shinsou.kmp.plugin.server.ServerSecret
import dev.shinsou.kmp.plugin.server.ServerSourceStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** One added server as the UI shows it (ADR-0014 §9); never carries its secret. */
public data class ServerSourceSummary(
    val instanceId: String,
    val kind: ServerKind,
    val displayName: String,
    val baseUrl: String,
    val catalogPath: String?,
    val authMode: ServerAuthMode,
    val username: String?,
    val pinnedCertSha256: String?,
    val groupSeries: Boolean,
    val enabled: Boolean,
    /** Plain HTTP: shown as "not encrypted". */
    val insecure: Boolean,
    /** Installed as a source now; false when its protocol is not in this build yet or it is disabled. */
    val active: Boolean,
    /** Needs a credential that is not stored on this device (for example after a restore). */
    val needsSignIn: Boolean,
    /** A certificate the server presented and the app refused (changed or untrusted); confirm it to reconnect. */
    val rejectedCertificate: ServerCertificate? = null,
)

/**
 * A server to add, from a successful "test connection". [secret] must be the one that test used;
 * a key split out of an OPDS start feed ([ServerProbeResult.Ready.urlKey]) takes its place.
 */
public data class NewServerSource(
    val displayName: String,
    val probe: ServerProbeResult.Ready,
    val secret: ServerSecret?,
)

/** Self-hosted servers: OPDS, Komga, Kavita, Suwayomi (ADR-0014). One of the browse facade's narrow interfaces. */
public interface ServerSources {
    public val serverSources: StateFlow<List<ServerSourceSummary>>

    /**
     * Saved servers this device cannot read (a record from a newer version, or one whose
     * encryption key is gone). They are kept, never shown in [serverSources], until
     * [clearUnreadableServers] deletes them or a newer version reads them again.
     */
    public val unreadableServers: StateFlow<List<ServerSourceStore.UnreadableServer>>

    /**
     * Deletes the unreadable saved servers and their credentials after the user confirmed [shown]
     * (the [unreadableServers] the dialog showed); readable servers stay. Throws, deleting nothing,
     * when the stored ones are no longer exactly those (another process changed the record meanwhile).
     */
    public suspend fun clearUnreadableServers(shown: List<ServerSourceStore.UnreadableServer>)

    /** "Test connection": detects the kind, signs in once and reports an untrusted certificate. */
    public suspend fun probeServer(request: ServerProbeRequest): ServerProbeResult

    public suspend fun addServer(server: NewServerSource): ServerSourceSummary

    /**
     * Renames, enables/disables or toggles series grouping; the identity never changes. Only the
     * fields given (non-null) change, applied to the server as stored now: two quick edits of
     * different settings never undo each other.
     */
    public suspend fun updateServer(instanceId: String, displayName: String? = null, enabled: Boolean? = null, groupSeries: Boolean? = null)

    /**
     * Moves the saved server [shown] to the address [server] was tested at, keeping its instance id
     * (so its titles stay in the library): the kind must stay the same, and the credential, plain-HTTP
     * consent and certificate pin are the ones that test confirmed for the new endpoint, never the old
     * ones (a secret not given again is dropped with the old address). Refused when the server stored
     * is no longer the one [shown], or was removed.
     */
    public suspend fun changeServerAddress(shown: ServerSourceSummary, server: NewServerSource)

    /**
     * Stores a new credential for the server (sign in again) once the server confirms it; throws,
     * keeping the stored one, when the server does not, its kind signs in another way, or the one
     * stored is no longer the server [shown] (as the dialog showed it: kind, address, start feed,
     * pin and sign-in mode). A password sent over plain HTTP needs [allowCleartextPassword], the
     * user's consent given for [shown]; a server removed meanwhile is a failure too.
     * [dev.shinsou.kmp.plugin.server.ServerSignInUnverifiableException] when the server would accept
     * any credential (an OPDS catalogue that needs none).
     */
    public suspend fun signInServer(shown: ServerSourceSummary, secret: ServerSecret, allowCleartextPassword: Boolean)

    /**
     * Trusts the certificate [sha256] for an added server after the user checked its fingerprint
     * (ADR-0014 §5.4). [shown] is the server as the list showed it with that certificate: refused
     * when the one stored now has another kind or address.
     */
    public suspend fun trustServerCertificate(shown: ServerSourceSummary, sha256: String)

    /** Removes the server and its credentials. Library titles keep their downloaded content. */
    public suspend fun removeServer(instanceId: String)
}

private val emptyServerSources = MutableStateFlow<List<ServerSourceSummary>>(emptyList())
private val noUnreadableServers = MutableStateFlow<List<ServerSourceStore.UnreadableServer>>(emptyList())

/** A host without server support. */
public open class EmptyServerSources : ServerSources {
    override val serverSources: StateFlow<List<ServerSourceSummary>> get() = emptyServerSources

    override val unreadableServers: StateFlow<List<ServerSourceStore.UnreadableServer>> get() = noUnreadableServers

    override suspend fun clearUnreadableServers(shown: List<ServerSourceStore.UnreadableServer>): Unit = Unit

    override suspend fun probeServer(request: ServerProbeRequest): ServerProbeResult =
        ServerProbeResult.Failed(ServerProbeResult.Failed.Reason.POLICY, "Server sources are not available")

    override suspend fun addServer(server: NewServerSource): ServerSourceSummary =
        throw UnsupportedOperationException("Server sources are not available")

    override suspend fun updateServer(instanceId: String, displayName: String?, enabled: Boolean?, groupSeries: Boolean?): Unit = Unit

    override suspend fun changeServerAddress(shown: ServerSourceSummary, server: NewServerSource): Unit =
        throw UnsupportedOperationException("Server sources are not available")

    override suspend fun signInServer(shown: ServerSourceSummary, secret: ServerSecret, allowCleartextPassword: Boolean): Unit = Unit

    override suspend fun trustServerCertificate(shown: ServerSourceSummary, sha256: String): Unit = Unit

    override suspend fun removeServer(instanceId: String): Unit = Unit
}
