@file:OptIn(ExtensionImplementationApi::class)

package dev.shinsou.kmp.plugin.server

import dev.shinsou.kmp.concurrent.SynchronousLock
import dev.shinsou.kmp.concurrent.runCatchingCancellable
import dev.shinsou.kmp.concurrent.withLock as withSynchronousLock
import dev.shinsou.kmp.domain.model.SourceKey
import dev.shinsou.kmp.logging.Log
import dev.shinsou.kmp.network.SelfHostedAddressPolicy
import dev.shinsou.kmp.plugin.v2.ExtensionFetchedResourceV2
import dev.shinsou.kmp.plugin.v2.ExtensionImplementationApi
import dev.shinsou.kmp.plugin.v2.ExtensionPackageRuntimeV2
import dev.shinsou.kmp.plugin.v2.ExtensionResourceFetcherV2
import dev.shinsou.kmp.plugin.v2.HttpMethodV2
import dev.shinsou.kmp.plugin.v2.RemoteRequestPlanV2
import dev.shinsou.kmp.plugin.contracts.ServerSourceSummary
import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.io.encoding.Base64

/** Builds the catalogue of one server; null when its protocol is not implemented yet. */
internal fun interface ServerCatalogFactory {
    /**
     * [connect] builds this server's [ServerHttpClient] for an authenticator, so a protocol whose
     * sign-in needs a request (Kavita's API key -> JWT exchange) can make one unauthenticated
     * client for the exchange and an authenticated one for everything else.
     */
    suspend fun create(
        config: ServerSourceConfig,
        secret: ServerSecret?,
        store: ServerSourceStore,
        connect: (ServerRequestAuthenticator) -> ServerHttpClient,
    ): ServerCatalog?

    companion object {
        /** Until the protocol clients land (ADR-0014 P2-P5) no kind has a catalogue. */
        val None: ServerCatalogFactory = ServerCatalogFactory { _, _, _, _ -> null }
    }
}

/**
 * The usual schemes: HTTP Basic, an API key in a header the protocol names, or (no header) an
 * OPDS key that travels in the URL in place of [ServerUrlCredentials.PLACEHOLDER].
 */
internal fun standardAuthenticator(secret: ServerSecret?, apiKeyHeader: String? = null): ServerRequestAuthenticator =
    when (secret) {
        null -> ServerRequestAuthenticator.None
        is ServerSecret.Basic -> {
            require(secret.usernameFitsBasic) { "A username sent with HTTP Basic cannot contain ':'" }
            val token = Base64.encode("${secret.username}:${secret.password}".encodeToByteArray())
            ServerRequestAuthenticator { ServerCredentialInjection(headers = mapOf("Authorization" to "Basic $token")) }
        }
        is ServerSecret.ApiKey -> if (apiKeyHeader != null) {
            ServerRequestAuthenticator { ServerCredentialInjection(headers = mapOf(apiKeyHeader to secret.key)) }
        } else {
            require(ServerUrlCredentials.isUrlSafeKey(secret.key)) { "This key cannot travel in a URL" }
            ServerRequestAuthenticator { ServerCredentialInjection(urlKey = secret.key) }
        }
    }

/**
 * Owns the self-hosted server sources of this app (ADR-0014): loads the saved list, builds each
 * server's client and catalogue, installs one host-native v2 runtime per enabled server and
 * serves their resources.
 *
 * Resources of a `host.server.*` source never go through the plugin content plane: [fetch] uses
 * that server's own [ServerHttpClient], which adds the credentials and enforces the origin rules.
 * Every other source key is delegated unchanged ([routing]).
 *
 * [start], [save], [remove] and [trustCertificate] run one at a time, so a removal can never be
 * undone by a save that started before it. Each enabled server owns one platform client, closed
 * when the server is replaced, disabled or removed (or when installing it fails).
 */
internal class ServerSourceRuntimeHost @Suppress("LongParameterList") constructor( // the store, its network and the registry it installs into
    val store: ServerSourceStore,
    private val resolver: ServerHostResolver,
    private val catalogFactory: ServerCatalogFactory,
    private val install: suspend (ExtensionPackageRuntimeV2) -> Unit,
    private val uninstall: suspend (packageId: String) -> Unit,
    private val clientFactory: (ServerConnectionPolicy, ServerTlsTrust) -> HttpClient = ::createServerPlatformHttpClient,
    /** Whether plain HTTP is refused to names the platform transport would refuse it for (iOS); [ServerHttpClient]. */
    private val appTransportSecurity: Boolean = SelfHostedAddressPolicy.platformEnforcesAppTransportSecurity,
) {
    @Suppress("LongParameterList") // one running server: what it was started as, and what it owns
    private class Live(
        val config: ServerSourceConfig,
        /** The secret it was started with; another one stored means it must start again. */
        val secret: ServerSecret?,
        val http: ServerHttpClient,
        val runtime: ExtensionPackageRuntimeV2,
        /** The platform clients this server owns; closed when it is replaced or removed. */
        val clients: ServerPlatformClients,
        val trust: ServerTlsTrust,
        /**
         * The revision of the stored server it runs as; another one stored (even with the same
         * settings: removed and added back elsewhere) means it must start again, so nothing its
         * connection refused before is offered for that one. Moved on only by an undo here.
         */
        var revision: String?,
    )

    /** Serialises the operations that change which servers are installed. */
    private val operations = Mutex()
    /** Guards [live]; never held across network or install calls. */
    private val mutex = Mutex()
    private val live = mutableMapOf<String, Live>()
    /** Guarded by [mutex]: a server whose runtime is switching now; [clientFor] waits for it. */
    private val switching = mutableMapOf<String, CompletableDeferred<Unit>>()

    /** Where a server connects, as far as its certificate goes: one seen at another never applies. */
    private data class Endpoint(val kind: ServerKind, val baseUrl: String)

    /**
     * One connection of a server, at [endpoint]: the one running, or one being (or that failed to
     * be) activated. Each names the [revision] of the stored server it was made for, so it is never
     * taken for one stored again with the same id and address (removed and added back).
     */
    private class Connection(val endpoint: Endpoint, val trust: ServerTlsTrust, val revision: String? = null) {
        fun at(revision: String?): Connection = Connection(endpoint, trust, revision)
    }

    /**
     * The connections of one server the list may show: [attempt] is newer than [running]. [replaced]
     * is the attempt [attempt] took the place of, kept until the list is read again, so a change
     * undone after failing puts back what that one refused when its own attempt refused nothing.
     */
    private data class Shown(val running: Connection? = null, val attempt: Connection? = null, val replaced: Connection? = null)

    /**
     * Guards [rows], [shown] and every write of [mutableSummaries], so the list is always built
     * from one state: a connection reports a refused certificate on its own thread, where no
     * coroutine can wait for [mutex], and its report is never overwritten by an older list.
     */
    private val viewLock = SynchronousLock()
    /** The servers as last read from the store; [view] adds whether each runs and its certificate prompt. */
    private var rows: List<ServerSourceSummary> = emptyList()
    /** The revision each of [rows] is stored at; a connection made for another one shows nothing. */
    private var revisions: Map<String, String?> = emptyMap()
    private val shown = mutableMapOf<String, Shown>()
    private val probe = ServerProbe(resolver, clientFactory, appTransportSecurity)
    /** Set by [close] under [operations]; no server is installed or saved after it. */
    private var closed = false
    private val mutableSummaries = MutableStateFlow<List<ServerSourceSummary>>(emptyList())

    /** What the server list shows; refreshed after every change. */
    val summaries: StateFlow<List<ServerSourceSummary>> = mutableSummaries.asStateFlow()

    /** "Test connection" (ADR-0014 §9). */
    suspend fun probe(request: ServerProbeRequest): ServerProbeResult = probe.probe(request)

    /** Installs every enabled server whose protocol is available; one failing server never stops the rest. */
    suspend fun start(): Unit = operations.withLock {
        if (closed) return@withLock
        // Each server with the secret stored with it, from one read of the store.
        store.entries().forEach { entry ->
            runCatchingCancellable { activate(entry.config, entry.secret, entry.revision) }
                .onFailure { error -> Log.warnKindOnly(TAG, error) { "Server source ${entry.config.instanceId} could not start" } }
        }
        publish()
    }

    /**
     * Reads the stored servers again (another process may have changed them) and brings what runs
     * here in line with them: see [publish]. An enabled server that is not running (its start
     * failed, a network outage included) is tried again.
     */
    suspend fun refresh(): Unit = operations.withLock {
        if (closed) return@withLock
        store.reload()
        publish(retryStopped = true)
    }

    /**
     * Saves [config] (and [secret] when given) and (re)installs its runtime. A server keeps its
     * kind: the store checks the stored one, and this the running one, which may still run after
     * another process removed it from the store.
     */
    suspend fun save(config: ServerSourceConfig, secret: ServerSecret?, listed: (ServerSourceSummary?) -> Unit = {}): Unit =
        operations.withLock {
            checkOpen()
            requireRunningKind(config.instanceId, config.kind)
            try {
                commit { store.put(config, secret) }
            } finally {
                // As listed when the change ended, under the same lock: whether it was stored, even
                // when it then failed to start, and before anything else could change the list.
                listed(mutableSummaries.value.firstOrNull { it.instanceId == config.instanceId })
            }
        }

    /**
     * Edits a saved server as stored now; a no-op when it was removed meanwhile (here or elsewhere).
     * Refused when the one stored is another kind than the one running.
     */
    suspend fun update(instanceId: String, secret: ServerSecret? = null, change: (ServerSourceConfig) -> ServerSourceConfig): Unit =
        updateAtRevision(instanceId, secret) { current, _ -> change(current) }

    /** [update], with the revision the server is stored at passed to [change], in the same store transaction. */
    private suspend fun updateAtRevision(
        instanceId: String,
        secret: ServerSecret? = null,
        change: (current: ServerSourceConfig, revision: String?) -> ServerSourceConfig,
    ): Unit = operations.withLock {
        checkOpen()
        val running = mutex.withLock { live[instanceId]?.config?.kind }
        commit {
            store.updateAtRevision(instanceId, secret) { current, revision ->
                // The one stored may be another kind with the same id, added after another process removed this one.
                require(running == null || running == current.kind) { "A server keeps its kind" }
                change(current, revision).also { next -> require(next.kind == current.kind) { "A server keeps its identity" } }
            }
        }
    }

    /** A server keeps its kind: the running one may still run after another process removed it from the store. */
    private suspend fun requireRunningKind(instanceId: String, kind: ServerKind) {
        val running = mutex.withLock { live[instanceId]?.config?.kind }
        require(running == null || running == kind) { "A server keeps its kind" }
    }

    /**
     * Stores a change (with its secret, in the same store transaction) and activates it. When
     * activation fails the stored server goes back to what it was, with its previous secret, so
     * what is saved always matches what is running: a failed install leaves the previous runtime
     * serving, and it keeps its own settings and pin. A server that did not exist before stays
     * saved, shown as not active. [write] is the store change itself; null means there was nothing
     * to change.
     */
    @Suppress("SuspendFunSwallowedCancellation", "TooGenericExceptionCaught") // any failure, cancellation included, restores the previous server and is rethrown unchanged
    private suspend fun commit(write: suspend () -> ServerSourceStore.Change?) {
        var change: ServerSourceStore.Change? = null
        var switched = false
        try {
            change = write() ?: return
            // The secret this change stored with the settings, never one read separately.
            activate(change.next, change.secret, change.revision) { switched = true }
        } catch (error: Throwable) {
            // Once the registry switched to the new settings (a cancellation can still arrive after), they are what runs.
            val written = change
            if (written?.previous != null && !switched) {
                withContext(NonCancellable) {
                    // Only while the server is still at the revision this change gave it: a later
                    // save, here or in another process (a new secret included), is never undone.
                    runCatching { store.restore(written) }
                        .onSuccess { restored -> if (restored != null) attemptRestored(written, restored) }
                        .onSuccess { restored -> if (restored != null) runningRestored(written, restored) }
                        .exceptionOrNull()?.let(error::addSuppressed)
                }
            }
            throw error
        } finally {
            withContext(NonCancellable) { publish() }
        }
    }

    /**
     * Pins the certificate the user confirmed for an added server (ADR-0014 §5.4-3): only while
     * the one stored is still the [kind] at the [baseUrl] it was shown for, checked in the same
     * store transaction, so a certificate seen at one address is never pinned for another.
     */
    /**
     * Replaces the credentials of the saved server [shown] with [secret], only once the server
     * confirms them (over its pinned certificate) and only with a scheme its kind signs in with
     * ([accepts]): a failed sign-in keeps the working credentials. Refused (an
     * [IllegalArgumentException]) before anything is sent when the server stored is not the one
     * [shown] (the dialog asked for consent and chose the schemes for that one) or would get a
     * password over plain HTTP without [allowCleartextPassword]; afterwards, when it changed address,
     * kind or pin meanwhile, or was removed ([IllegalStateException]).
     */
    suspend fun signIn(shown: ServerSourceSummary, secret: ServerSecret, allowCleartextPassword: Boolean) {
        val instanceId = shown.instanceId
        // Read again from storage: the address or pin another process stored is the one asked, never a cached one.
        val read = store.stored(instanceId)
        if (read == null || !read.config.isAsShown(shown)) {
            // The list still shows what the dialog showed: refresh it, so the dialog opens again for the server as stored now.
            operations.withLock { publish() }
            staleSignIn("The server changed since it was shown")
        }
        val checked = read.config
        // A disabled server makes no connection: a certificate the sign-in met could not be confirmed for it.
        require(checked.enabled) { "Enable the server before signing in" }
        // The address is asked (its host by DNS too) and kept and shown: credentials it repeats
        // (host, base path or start feed) are never sent there or stored with it.
        val address = checked.baseUrl + checked.catalogPath.orEmpty()
        require(!ServerSecretRedactor(secret.secretValues).urlContainsSecret(address) && !hostNamesSecret(checked.address.host, secret.secretValues)) {
            "The server's address carries these credentials"
        }
        require(secret !is ServerSecret.Basic || secret.usernameFitsBasic) { "A username sent with HTTP Basic cannot contain ':'" }
        require(allowCleartextPassword || !(checked.address.insecureLan && secret is ServerSecret.Basic)) {
            "A password over plain HTTP needs the user's consent"
        }
        // Its refusal of a certificate is shown on the row, as a connection of the server stored at [read]'s revision.
        val trust = ServerTlsTrust(checked.address.host, checked.pinnedCertSha256) { view() }
        // Refuses a scheme the kind does not sign in with ([accepts]) before anything is sent.
        runCatchingCancellable { probe.verifySignIn(checked, secret, trust) }.onFailure { failure ->
            // A server changed or removed meanwhile was asked as it no longer is: that, not the
            // credentials, is why it failed.
            val now = store.stored(instanceId)
            if (now == null || now.revision != read.revision) {
                operations.withLock { publish() }
                staleSignIn("The server changed while signing in")
            }
            if (trust.lastRejected != null) operations.withLock { certificateRefused(checked, trust, read.revision) }
            throw failure
        }
        var stored = false
        updateAtRevision(instanceId, secret) { current, revision ->
            stored = true
            // Any change stored since the read (from this process or another) refuses the sign-in.
            // [commit] refreshes the list after this refusal.
            if (revision != read.revision || current != checked) {
                staleSignIn("The server changed while signing in")
            }
            // An OPDS key lives in the start feed URL; its placeholder stays where it is.
            current.copy(
                authMode = if (secret is ServerSecret.Basic) ServerAuthMode.BASIC else ServerAuthMode.API_KEY,
                username = (secret as? ServerSecret.Basic)?.username,
            )
        }
        // Removed while the server was asked: nothing was stored, so the sign-in did not happen.
        if (!stored) staleSignIn("The server was removed while signing in")
    }

    /**
     * Moves the saved server [shown] to a new endpoint ([change], with the [secret] its test confirmed
     * there): only while the one stored is still the server [shown], read again from storage and
     * checked in the same store transaction as the write. A secret not given again is dropped with
     * the old address (the store rebinds it on a new address or sign-in mode), so the old credential
     * is never sent to the new endpoint. Activation failing puts the previous server back ([commit]).
     */
    suspend fun relocate(shown: ServerSourceSummary, secret: ServerSecret?, change: (ServerSourceConfig) -> ServerSourceConfig) {
        val read = store.stored(shown.instanceId)
        // Every field the dialog showed (its name included): a rename meanwhile (another instance's) is never written back over.
        if (read == null || !read.config.isAsShown(shown) || !read.config.listsAs(shown)) {
            operations.withLock { publish() }
            staleSignIn("The server changed since it was shown")
        }
        var stored = false
        updateAtRevision(shown.instanceId, secret) { current, revision ->
            stored = true
            if (revision != read.revision || current != read.config) staleSignIn("The server changed while it was edited")
            change(current)
        }
        if (!stored) staleSignIn("The server was removed while it was edited")
    }

    /**
     * The sign-in's connection refused [checked]'s certificate (the server's was rotated): shown on
     * its row as its attempt, so the user can confirm it and sign in again; the credentials stay.
     */
    private suspend fun certificateRefused(checked: ServerSourceConfig, trust: ServerTlsTrust, revision: String?): Nothing {
        // Still the server asked, checked again under [operations]: a refusal for an older revision
        // never replaces what a connection of the one stored now shows.
        val stored = store.stored(checked.instanceId)
        // Removed meanwhile is stale too, also for a server stored without a revision.
        if (stored == null || stored.revision != revision) {
            publish()
            staleSignIn("The server changed while signing in")
        }
        // The list as stored now first: a row still showing an older revision (another process
        // renamed the server) would hide the certificate to confirm, and bringing what runs in line
        // with the stored one would replace an attempt recorded before it. Caller holds [operations].
        publish()
        view {
            val now = shown[checked.instanceId]
            shown[checked.instanceId] = Shown(now?.running, Connection(endpointOf(checked), trust, revision), replaced = now?.attempt)
        }
        throw ServerSignInCertificateException("The server's certificate changed; confirm it before signing in")
    }

    /** Refuses a sign-in for a server no longer stored as it was shown or read. */
    private fun staleSignIn(message: String): Nothing = throw ServerSignInStaleException(message)

    /** Whether the rest of what the list showed for [shown] is still what is stored: name, account, switches. */
    private fun ServerSourceConfig.listsAs(shown: ServerSourceSummary): Boolean =
        displayName == shown.displayName && username == shown.username && enabled == shown.enabled && groupSeries == shown.groupSeries

    /** Whether this is the server [shown]: the kind, address, start feed, pin and sign-in mode the dialog showed. */
    private fun ServerSourceConfig.isAsShown(shown: ServerSourceSummary): Boolean =
        kind == shown.kind && baseUrl == shown.baseUrl && catalogPath == shown.catalogPath &&
            pinnedCertSha256 == shown.pinnedCertSha256 && authMode == shown.authMode

    suspend fun trustCertificate(instanceId: String, sha256: String, kind: ServerKind, baseUrl: String): Unit =
        updateAtRevision(instanceId) { current, revision ->
            require(current.kind == kind && current.baseUrl == baseUrl) { "The certificate was shown for another server" }
            // A disabled server makes no connection: nothing it shows is confirmed for it.
            require(current.enabled) { "A disabled server has no certificate to trust" }
            // Only a certificate a connection of the server stored now refused, still the one it shows.
            require(refusedFor(instanceId, Endpoint(kind, baseUrl), revision, sha256)) {
                "No connection of this server refused that certificate"
            }
            current.copy(pinnedCertSha256 = sha256.lowercase())
        }

    /**
     * True when [sha256] is what the server [instanceId] shows now at [endpoint]: refused last by
     * its running connection or its attempt, made for the [revision] it is stored at.
     */
    private fun refusedFor(instanceId: String, endpoint: Endpoint, revision: String?, sha256: String): Boolean =
        viewLock.withSynchronousLock {
            val now = shown[instanceId]
            listOfNotNull(now?.attempt, now?.running)
                .filter { it.endpoint == endpoint && it.revision == revision }
                .firstNotNullOfOrNull { it.trust.lastRejected }
                ?.sha256.equals(sha256, ignoreCase = true)
        }

    /**
     * A failed change was undone at [restored]: the attempt it made stays the server's, at the
     * revision it is stored at now, so what that attempt refused can still be confirmed.
     */
    private fun attemptRestored(change: ServerSourceStore.Change, restored: String) {
        view {
            val id = change.next.instanceId
            val now = shown[id] ?: return@view
            val attempt = now.attempt?.takeIf { it.revision == change.revision }
            val earlier = when {
                // The undone change made no attempt (a disable): the attempt standing is the one
                // made for the settings now put back.
                attempt == null -> now.attempt?.takeIf { it.revision == change.previousRevision }
                // Its attempt refused nothing: the one it replaced, made for the settings now put
                // back, is still what the server shows.
                attempt.trust.lastRejected == null -> now.replaced?.takeIf { it.revision == change.previousRevision }
                else -> null
            }
            shown[id] = Shown(
                // What runs is what the undo put back: it belongs to the restored revision.
                running = now.running?.let { if (it.revision == change.previousRevision) it.at(restored) else it },
                attempt = (earlier ?: attempt)?.at(restored) ?: now.attempt,
            )
        }
    }

    /** What runs is what the undo of [change] put back: it runs as the [restored] revision now. */
    private suspend fun runningRestored(change: ServerSourceStore.Change, restored: String) {
        mutex.withLock { live[change.next.instanceId]?.takeIf { it.revision == change.previousRevision }?.revision = restored }
    }

    /** Uninstalls the runtime and forgets the server with its secrets. */
    suspend fun remove(instanceId: String): Unit = operations.withLock {
        checkOpen()
        withContext(NonCancellable) {
            try {
                // Removed from the list first: when that fails, the server is still saved and still serves.
                val removed = store.remove(instanceId)
                val running = mutex.withLock { live[instanceId]?.config } ?: removed
                if (running != null) deactivate(running) else retire(instanceId)
            } finally {
                publish()
            }
        }
    }

    /**
     * Deletes the saved servers that cannot be read, with their secrets, while the stored record
     * still holds exactly the [confirmed] ones the user was shown; readable servers keep running.
     * Throws, deleting nothing, when they changed meanwhile. The list is published again however it ends.
     */
    suspend fun clearUnreadable(confirmed: List<ServerSourceStore.UnreadableServer>): Unit = operations.withLock {
        checkOpen()
        withContext(NonCancellable) {
            try {
                check(store.clearUnreadable(confirmed)) { "The unreadable servers changed since they were shown" }
            } finally {
                publish()
            }
        }
    }

    /**
     * Shuts every server down with the plugin subsystem: forgets the running servers and closes
     * their clients. The runtimes themselves go with the extension registry, which must close
     * after this: a save still running finishes first (it holds [operations]), and none starts
     * after, so the registry never keeps a server runtime whose clients are closed.
     */
    suspend fun close(): Unit = withContext(NonCancellable) {
        operations.withLock {
            closed = true
            val running = mutex.withLock { live.values.toList().also { live.clear() } }
            // Nothing runs, and no prompt is left for a connection that is gone.
            view { shown.clear() }
            // Every server's clients are closed even when one fails; the first failure is thrown.
            closeAll(running.map { server -> server.clients::close })
        }
    }

    private fun checkOpen() {
        check(!closed) { "Server sources are closed" }
    }

    private suspend fun publish(retryStopped: Boolean = false) {
        val entries = store.entries()
        reconcile(entries, retryStopped)
        view {
            rows = entries.map(::row)
            revisions = entries.associate { it.config.instanceId to it.revision }
            // An attempt belongs to the stored server it tried, at that revision: a server that is
            // gone, stored again (removed and added back elsewhere), or stored disabled (a failed
            // enable rolled back) no longer offers what it refused.
            val enabled = entries.filter { it.config.enabled }.associate { it.config.instanceId to it.revision }
            shown.keys.toList().forEach { id ->
                val now = shown.getValue(id)
                if (now.attempt != null && (id !in enabled || enabled[id] != now.attempt.revision)) {
                    if (now.running == null) shown.remove(id) else shown[id] = now.copy(attempt = null, replaced = null)
                } else if (now.replaced != null) {
                    shown[id] = now.copy(replaced = null)
                }
            }
        }
    }

    /**
     * Brings what runs here in line with [entries], the servers as stored now: a server removed
     * or disabled (by another process too), or stored again as another kind, stops; one stored
     * with other settings or another secret starts again with them ([restart]), and stops when
     * that fails, so it never keeps serving with the address or credentials it was started with. A server
     * whose uninstall fails keeps serving, as [deactivate] leaves it; the next refresh tries
     * again. One stored again with the same settings and secret (only its revision is new: it may
     * have been removed and added back) starts again too. With [retryStopped], an enabled server that is
     * not running starts again too. A record that could not be opened whole tells nothing about
     * what is stored: nothing changes.
     *
     * A cancellation stops every server still running with settings no longer stored before it
     * goes on, so none is left serving with an old address or credentials.
     */
    @Suppress("SuspendFunSwallowedCancellation") // the stale servers stop (under NonCancellable), then the cancellation is rethrown unchanged
    private suspend fun reconcile(entries: List<ServerSourceStore.Entry>, retryStopped: Boolean) {
        if (!store.opened()) return
        val stored = entries.filter { it.config.enabled }.associateBy { it.config.instanceId }
        val running = mutex.withLock { live.values.toList() }
        val unstored = running.filter { stored[it.config.instanceId]?.config?.kind != it.config.kind }
        val changed = running.mapNotNull { now ->
            stored[now.config.instanceId]?.takeIf {
                it.config.kind == now.config.kind && (it.config != now.config || it.secret != now.secret || it.revision != now.revision)
            }
        }
        val stopped = if (retryStopped) stored.values.filter { entry -> running.none { it.config.instanceId == entry.config.instanceId } } else emptyList()
        unstored.forEach { stop(it.config) }
        val pending = ArrayDeque(changed + stopped)
        try {
            while (pending.isNotEmpty()) restart(pending.removeFirst())
        } catch (cancelled: CancellationException) {
            pending.filter { it in changed }.forEach { stop(it.config) }
            throw cancelled
        }
    }


    /**
     * Starts [entry] again with the settings and secret stored for it. When that fails it stops,
     * keeping what the attempt refused (a certificate the new address shows can still be
     * confirmed); so does a cancellation, which then still goes on: the runtime started with the
     * old settings never keeps serving. Unless the switch already happened: what runs then is
     * what is stored.
     */
    // Any failure stops the server, one failing never stops the others; a cancellation stops it (under
    // NonCancellable) before it is rethrown unchanged.
    @Suppress("TooGenericExceptionCaught", "SuspendFunSwallowedCancellation")
    private suspend fun restart(entry: ServerSourceStore.Entry) {
        try {
            activate(entry.config, entry.secret, entry.revision)
        } catch (cancelled: CancellationException) {
            stopUnlessStarted(entry)
            throw cancelled
        } catch (error: Exception) {
            Log.warnKindOnly(TAG, error) { "Server source ${entry.config.instanceId} could not start with its stored settings" }
            stopUnlessStarted(entry)
        }
    }

    /** Stops [entry]'s server, keeping its attempt, unless what runs already is [entry] as stored. */
    private suspend fun stopUnlessStarted(entry: ServerSourceStore.Entry) {
        val started = withContext(NonCancellable) {
            mutex.withLock {
                live[entry.config.instanceId]?.let { it.config == entry.config && it.secret == entry.secret && it.revision == entry.revision } == true
            }
        }
        if (!started) stop(entry.config, keepAttempt = true)
    }

    /**
     * [deactivate]s [config] as one step; a failure is logged, and leaves it serving. With
     * [keepAttempt] the certificate prompt of the attempt that failed stays.
     */
    // Under NonCancellable no cancellation reaches it; one server failing to stop never stops the others, nor the refresh.
    @Suppress("TooGenericExceptionCaught", "SuspendFunSwallowedCancellation")
    private suspend fun stop(config: ServerSourceConfig, keepAttempt: Boolean = false) {
        withContext(NonCancellable) {
            try {
                deactivate(config, keepAttempt)
            } catch (error: Exception) {
                Log.warnKindOnly(TAG, error) { "Server source ${config.instanceId} could not stop" }
            }
        }
    }

    private fun row(entry: ServerSourceStore.Entry): ServerSourceSummary {
        val config = entry.config
        return ServerSourceSummary(
            instanceId = config.instanceId,
            kind = config.kind,
            displayName = config.displayName,
            baseUrl = config.baseUrl,
            catalogPath = config.catalogPath,
            authMode = config.authMode,
            username = config.username,
            pinnedCertSha256 = config.pinnedCertSha256,
            groupSeries = config.groupSeries,
            enabled = config.enabled,
            insecure = config.address.insecureLan,
        // [view] tells whether it runs.
        active = false,
            needsSignIn = config.authMode != ServerAuthMode.NONE && entry.secret == null,
        )
    }

    /**
     * Applies [change] to what the list is built from, then builds it again, as one step. A row
     * runs only when its server's running connection is at the endpoint stored (another kind or
     * address stored with its id, here or elsewhere, is not what runs), and shows the certificate
     * refused last by a connection at that endpoint, the newest first: the running one, or one
     * that failed to activate (so the user can still confirm it). The certificate is read here,
     * as the list is built, so a refusal reported meanwhile is never lost.
     */
    private fun view(change: () -> Unit = {}): Unit = viewLock.withSynchronousLock {
        change()
        mutableSummaries.value = rows.map { row ->
            val endpoint = Endpoint(row.kind, row.baseUrl)
            val connections = shown[row.instanceId]?.let { listOfNotNull(it.attempt, it.running) }.orEmpty()
                .filter { it.endpoint == endpoint && it.revision == revisions[row.instanceId] }
            row.copy(
                active = shown[row.instanceId]?.running?.endpoint == endpoint,
                rejectedCertificate = connections.firstNotNullOfOrNull { it.trust.lastRejected },
            )
        }
    }

    private fun endpointOf(config: ServerSourceConfig): Endpoint = Endpoint(config.kind, config.baseUrl)

    /** True when [sourceKey] is a server source of this host. */
    fun isServerSource(sourceKey: SourceKey): Boolean = ServerSourceIdentity.parse(sourceKey.packageId) != null

    suspend fun clientFor(sourceKey: SourceKey): ServerHttpClient? {
        val (_, instanceId) = ServerSourceIdentity.parse(sourceKey.packageId) ?: return null
        // Never the previous runtime's client for a page of the one being installed, nor the
        // reverse: the gate and the client are read together, again after every switch waited for.
        while (true) {
            val (switch, running) = mutex.withLock { switching[instanceId] to live[instanceId] }
            if (switch == null) return running?.takeIf { serverSourceKey(it.config) == sourceKey }?.http
            switch.await()
        }
    }

    /**
     * A page, cover or file of a server source. A request that asks for an image (the `accept`
     * hint the adapter sets) must return image bytes; their type comes from the magic number,
     * not from the label (ADR-0014 §6.2.1).
     */
    suspend fun fetch(sourceKey: SourceKey, request: RemoteRequestPlanV2): ExtensionFetchedResourceV2 {
        request.validate()
        require(request.method == HttpMethodV2.GET && request.body == null) { "Server resources are fetched with GET" }
        val http = requireNotNull(clientFor(sourceKey)) { "No server is registered for ${sourceKey.canonicalId}" }
        val accept = request.headerHints.entries.firstOrNull { it.key.equals("accept", ignoreCase = true) }?.value
        val maxBytes = request.maxResponseBytes.coerceAtMost(ServerHttpClient.MAX_BODY_BYTES.toLong()).toInt()
        val response = http.get(request.effectiveUri, accept = accept, maxBytes = maxBytes)
        val wantsImage = accept?.trimStart()?.startsWith("image/", ignoreCase = true) == true
        val mediaType = if (wantsImage) {
            val image = ServerImageType.sniff(response.body)
                ?: throw ServerHttpException(ServerHttpException.Kind.HTTP, "The server did not return an image")
            image.mediaType
        } else {
            response.contentType?.substringBefore(';')?.trim()?.lowercase()
        }
        return ExtensionFetchedResourceV2(response.body, mediaType)
    }

    /** A cover image, or null when it cannot be fetched (covers are best effort). */
    suspend fun thumbnail(sourceKey: SourceKey, url: String): ByteArray? = runCatchingCancellable {
        fetch(
            sourceKey,
            RemoteRequestPlanV2(
                method = HttpMethodV2.GET,
                url = url,
                headerHints = mapOf("accept" to ServerExtensionSourceV2.IMAGE_ACCEPT),
                maxResponseBytes = MAX_COVER_BYTES,
            ),
        ).copyBytes()
    }.getOrNull()

    /** Routes server sources to [fetch] and everything else to [fallback]. */
    fun routing(fallback: ExtensionResourceFetcherV2): ExtensionResourceFetcherV2 = ExtensionResourceFetcherV2 { sourceKey, request ->
        if (isServerSource(sourceKey)) fetch(sourceKey, request) else fallback.fetch(sourceKey, request)
    }

    /**
     * Installs [config]'s runtime with [secret] (stored with it in one record), or takes it down when it is disabled or has no catalogue.
     * Building the client and catalogue may be cancelled; the switch itself (the registry, [live]
     * and the old clients) runs as one step that cancellation cannot split, so the runtime the
     * registry serves always has its own open clients. [switched] runs once that step is done.
     */
    @Suppress("SuspendFunSwallowedCancellation", "TooGenericExceptionCaught") // any failure, cancellation included, closes the new clients and is rethrown unchanged
    private suspend fun activate(config: ServerSourceConfig, secret: ServerSecret?, revision: String?, switched: () -> Unit = {}) {
        if (!config.enabled) {
            withContext(NonCancellable) {
                deactivate(config)
                switched()
            }
            return
        }
        // A refusal is shown as the list is built again, for as long as this connection is one the list may show.
        val trust = ServerTlsTrust(config.address.host, config.pinnedCertSha256) { view() }
        // Shown from now on, so a certificate refused while activating can still be confirmed when activation fails.
        view {
            val now = shown[config.instanceId]
            shown[config.instanceId] = Shown(now?.running, Connection(endpointOf(config), trust, revision), replaced = now?.attempt)
        }
        val client = ServerPlatformClients.create(config.address, trust, clientFactory)
        val next = try {
            val secrets = secret?.secretValues.orEmpty()
            // One history for every client of this activation: a session token the catalogue's
            // client sent is a secret to the client that keeps its links and fetches its images.
            val history = ServerCredentialHistory()
            val connect = { authenticator: ServerRequestAuthenticator ->
                ServerHttpClient.create(config, client, authenticator, resolver, secrets, history = history, appTransportSecurity = appTransportSecurity)
            }
            val catalog = catalogFactory.create(config, secret, store, connect)
            if (catalog == null) {
                client.close()
                withContext(NonCancellable) {
                    deactivate(config)
                    switched()
                }
                return
            }
            // Covers and pages use the same authentication as the catalogue.
            val http = connect(catalogAuthenticator(catalog, secret, config))
            val built = Live(config, secret, http, serverPackageRuntime(config, catalog, http), client, trust, revision)
            // The last point a cancellation may stop the change; the new clients are still ours to close.
            currentCoroutineContext().ensureActive()
            built
        } catch (error: Throwable) {
            throw error.closing(client)
        }
        withContext(NonCancellable) {
            // The runtime and its resource client switch as one, as far as a fetch sees: one asked
            // meanwhile waits for the switch, then gets the client of the runtime serving after it.
            val switch = CompletableDeferred<Unit>()
            mutex.withLock { switching[config.instanceId] = switch }
            val replaced = try {
                try {
                    // Registered as live only once installed: a failed install leaves the previous runtime serving.
                    install(next.runtime)
                } catch (error: Throwable) {
                    throw error.closing(next.clients)
                }
                mutex.withLock {
                    view { shown[config.instanceId] = Shown(running = Connection(endpointOf(config), next.trust, revision)) }
                    live.put(config.instanceId, next)
                }
            } finally {
                mutex.withLock { switching.remove(config.instanceId) }
                switch.complete(Unit)
            }
            // [next] serves from here on: closing what it replaced can no longer undo the change.
            switched()
            closeRetired(replaced)
        }
    }

    /**
     * Closes [clients] after this failure, which stays the one reported (a cancellation stays a
     * cancellation): a failure to close them is added to it as suppressed.
     */
    private fun Throwable.closing(clients: ServerPlatformClients): Throwable {
        runCatching { clients.close() }.exceptionOrNull()?.let(::addSuppressed)
        return this
    }

    /**
     * Takes [config]'s runtime out of the registry, then forgets it and closes its clients. Must run
     * under [NonCancellable]; when the uninstall fails the runtime still serves, with its clients open.
     */
    private suspend fun deactivate(config: ServerSourceConfig, keepAttempt: Boolean = false) {
        val packageId = ServerSourceIdentity.packageId(config)
        // Only a runtime installed here: an uninstall also ends every browser sign-in in progress, of any source.
        if (mutex.withLock { live[config.instanceId]?.let { ServerSourceIdentity.packageId(it.config) == packageId } == true }) {
            uninstall(packageId)
        }
        retire(config.instanceId, keepAttempt)
    }

    /** Forgets [instanceId]'s runtime and its prompt; with [keepAttempt], what its last attempt refused stays shown. */
    private suspend fun retire(instanceId: String, keepAttempt: Boolean = false) {
        closeRetired(
            mutex.withLock {
                view {
                    val attempt = if (keepAttempt) shown[instanceId]?.let(::standingAttempt) else null
                    if (attempt == null) shown.remove(instanceId) else shown[instanceId] = Shown(attempt = attempt)
                }
                live.remove(instanceId)
            },
        )
    }

    /**
     * The attempt [now] still shows once it failed: its own, unless it refused nothing (it failed
     * before the handshake) and the one it replaced refused a certificate: that stays
     * confirmable until a new refusal or a connection supersedes it. One made for another address
     * or revision is never shown nor confirmed ([view], [refusedFor]).
     */
    private fun standingAttempt(now: Shown): Connection? {
        val attempt = now.attempt ?: return null
        val earlier = now.replaced?.takeIf { attempt.trust.lastRejected == null && it.trust.lastRejected != null }
        return earlier ?: attempt
    }

    /** Closes clients nothing serves through any more; a failure is logged, never undoes the change. */
    @Suppress("TooGenericExceptionCaught") // the change already happened; any close failure only leaks
    private fun closeRetired(retired: Live?) {
        try {
            retired?.clients?.close()
        } catch (error: Exception) {
            Log.warnKindOnly(TAG, error) { "Server source ${retired?.config?.instanceId} did not close cleanly" }
        }
    }

    private fun catalogAuthenticator(catalog: ServerCatalog, secret: ServerSecret?, config: ServerSourceConfig): ServerRequestAuthenticator =
        (catalog as? AuthenticatedServerCatalog)?.authenticator ?: when (config.kind) {
            ServerKind.KOMGA -> standardAuthenticator(secret, ServerProbe.KOMGA_API_KEY_HEADER)
            // Kavita's image endpoint takes the API key as a query parameter (P0).
            ServerKind.KAVITA -> (secret as? ServerSecret.ApiKey)
                ?.let { key -> ServerRequestAuthenticator { ServerCredentialInjection(query = mapOf("apiKey" to key.key)) } }
                ?: ServerRequestAuthenticator.None
            ServerKind.OPDS, ServerKind.SUWAYOMI -> standardAuthenticator(secret)
        }

    private companion object {
        const val TAG = "ServerSources"
        const val MAX_COVER_BYTES = 16L * 1_024 * 1_024
    }
}

/** A catalogue that signs its requests itself (Kavita's JWT); the host reuses that for resources. */
internal interface AuthenticatedServerCatalog : ServerCatalog {
    val authenticator: ServerRequestAuthenticator
}

/** The protocols this build can talk to; grows with ADR-0014 P2 (OPDS) to P5 (Suwayomi). */
internal fun defaultServerCatalogFactory(): ServerCatalogFactory = ServerCatalogFactory.None
