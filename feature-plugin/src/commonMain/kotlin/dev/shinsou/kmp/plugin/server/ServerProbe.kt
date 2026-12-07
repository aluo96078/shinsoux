package dev.shinsou.kmp.plugin.server

import dev.shinsou.kmp.concurrent.runCatchingCancellable
import dev.shinsou.kmp.network.SelfHostedAddress
import dev.shinsou.kmp.network.SelfHostedAddressException
import dev.shinsou.kmp.network.SelfHostedAddressPolicy
import io.ktor.client.HttpClient
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlin.io.encoding.Base64

/** What the add-server flow asks to check (ADR-0014 §9). */
public data class ServerProbeRequest(
    /** As typed: an origin, a base URL or (OPDS) the start feed URL. */
    val address: String,
    /** Null detects the kind. */
    val kind: ServerKind? = null,
    val secret: ServerSecret? = null,
    /** A fingerprint the user already confirmed for this address. */
    val pinnedCertSha256: String? = null,
    /**
     * The user saw [sendsPasswordInClearText]'s warning and still wants to send the password.
     * Without it a password is never sent over plain HTTP (ADR-0014 §5.1).
     */
    val allowCleartextPassword: Boolean = false,
) {
    /** A password that would travel unencrypted: plain HTTP with user name and password. */
    val sendsPasswordInClearText: Boolean
        get() = secret is ServerSecret.Basic && insecure

    /** An API key that would travel unencrypted over plain HTTP: warned about before it is sent, as a password is. */
    val sendsKeyInClearText: Boolean
        get() = insecure && (secret is ServerSecret.ApiKey || carriesUrlKey)

    /** A start feed whose address carries its key (`/api/opds/<key>`), sent even with no sign-in chosen. */
    private val carriesUrlKey: Boolean
        get() = ServerUrlCredentials.carriesKey(ServerUrlCredentials.normalizedPathAndQuery(ServerProbe.rawPathAndQuery(address)))

    private val insecure: Boolean
        get() = runCatching { SelfHostedAddressPolicy.parse(address).insecureLan }.getOrDefault(false)
}

/** The outcome of "test connection". */
public sealed interface ServerProbeResult {
    /** Reachable and, when a secret was given, signed in. Ready to save as [baseUrl] (+ [catalogPath]). */
    public data class Ready(
        val kind: ServerKind,
        val baseUrl: String,
        val catalogPath: String?,
        val serverVersion: String?,
        /** Plain HTTP: shown as "not encrypted". */
        val insecure: Boolean,
        /** Plain HTTP with HTTP Basic: the password travels in clear text. */
        val cleartextPassword: Boolean,
        /** The confirmed fingerprint the connection relied on, if any. */
        val pinnedCertSha256: String?,
        /**
         * The key split out of an OPDS start feed URL (Kavita's `/api/opds/<key>`); [catalogPath]
         * carries its placeholder. Saved as the server's secret, never in its configuration.
         */
        val urlKey: ServerSecret.ApiKey? = null,
        /**
         * An OPDS catalogue that served its start feed without signing in, though a password was
         * given: it would accept any password, so none was sent or checked, and none is saved.
         */
        val opensWithoutSignIn: Boolean = false,
    ) : ServerProbeResult

    /** The server needs (other) credentials for [kind]. */
    public data class NeedsCredentials(val kind: ServerKind, val serverVersion: String?) : ServerProbeResult

    /** The system does not trust the certificate; show [certificate] for confirmation (ADR-0014 §5.4). */
    public data class UntrustedCertificate(val certificate: ServerCertificate) : ServerProbeResult

    public data class Failed(
        val reason: Reason,
        /** A diagnostic in English, for logs; the UI shows [reason] and [policy] in the user's language. */
        val message: String,
        /** Which rule refused it, for [Reason.POLICY]. */
        val policy: Policy? = null,
        /** For [Reason.UNSUPPORTED_VERSION]: the version the server reports (`?` when it hides it) and the oldest supported. */
        val serverVersion: String? = null,
        val minimumVersion: String? = null,
    ) : ServerProbeResult {
        public enum class Policy {
            /** A username HTTP Basic would split at its colon. */
            USERNAME_COLON,
            /** A start feed that opens with any key in its address. */
            KEY_NOT_CHECKED,
            /** A server that cannot confirm a sign-in (it opens without one, or answers anyone). */
            SIGN_IN_UNVERIFIABLE,
            /** A connection the network rules refused (an address or a redirect outside them). */
            CONNECTION_REFUSED,
        }

        public enum class Reason {
            INVALID_ADDRESS,
            INSECURE_PUBLIC_HOST,
            /** Plain HTTP to a host name this device's transport refuses (iOS App Transport Security). */
            PLAIN_HTTP_BLOCKED_ON_DEVICE,
            /** A password would be sent over plain HTTP and the user has not agreed to it. */
            CLEARTEXT_PASSWORD,
            UNREACHABLE,
            NOT_A_SUPPORTED_SERVER,
            UNSUPPORTED_VERSION,
            POLICY,
        }
    }
}

/**
 * Basic credentials [request] may not send: a username HTTP Basic would split at its colon, or a
 * password over plain HTTP ([insecure]) the user has not agreed to.
 */
private fun refusedBasic(request: ServerProbeRequest, insecure: Boolean): ServerProbeResult.Failed? {
    val basic = request.secret as? ServerSecret.Basic ?: return null
    return when {
        !basic.usernameFitsBasic ->
            ServerProbeResult.Failed(
                ServerProbeResult.Failed.Reason.POLICY,
                "A username sent with HTTP Basic cannot contain ':'",
                ServerProbeResult.Failed.Policy.USERNAME_COLON,
            )
        insecure && !request.allowCleartextPassword ->
            ServerProbeResult.Failed(ServerProbeResult.Failed.Reason.CLEARTEXT_PASSWORD, "The password would be sent unencrypted")
        else -> null
    }
}

/**
 * "Test connection" (ADR-0014 §9) using the signatures measured in P0 (docs/reports/0014 §4):
 * Komga answers `/api/v1/claim`, Kavita `/api/health` plus a Bearer challenge, Suwayomi its
 * GraphQL `aboutServer` (or a 404 carrying `WWW-Authenticate: Basic`), and an OPDS catalogue is
 * judged by the shape of its document, not by its `Content-Type`.
 *
 * Detection sends no credentials (except a key the user typed into an OPDS start feed URL, which
 * that URL needs); they are sent only once the kind is known, to that origin. Every probe uses a
 * client of its own, closed when the probe ends.
 */
internal class ServerProbe(
    private val resolver: ServerHostResolver,
    private val clientFactory: (ServerConnectionPolicy, ServerTlsTrust) -> HttpClient = ::createServerPlatformHttpClient,
    private val appTransportSecurity: Boolean = SelfHostedAddressPolicy.platformEnforcesAppTransportSecurity,
) {
    @Suppress("ReturnCount") // each check that fails ends the probe with its own result
    suspend fun probe(request: ServerProbeRequest): ServerProbeResult {
        val address = try {
            SelfHostedAddressPolicy.parse(request.address)
        } catch (error: SelfHostedAddressException) {
            val reason = if (error.reason == SelfHostedAddressException.Reason.INSECURE_PUBLIC_HOST) {
                ServerProbeResult.Failed.Reason.INSECURE_PUBLIC_HOST
            } else {
                ServerProbeResult.Failed.Reason.INVALID_ADDRESS
            }
            return ServerProbeResult.Failed(reason, error.message ?: "Invalid server address")
        }
        if (!isAsciiServerHost(address.host)) {
            return ServerProbeResult.Failed(ServerProbeResult.Failed.Reason.INVALID_ADDRESS, "Enter the server name in its xn-- form")
        }
        if (address.insecureLan && !SelfHostedAddressPolicy.plainHttpReachable(address.host, appTransportSecurity)) {
            return ServerProbeResult.Failed(
                ServerProbeResult.Failed.Reason.PLAIN_HTTP_BLOCKED_ON_DEVICE,
                "This device allows plain HTTP only to an IP address, a single-label name or a .local name",
            )
        }
        refusedBasic(request, address.insecureLan)?.let { return it }
        // One form of the start feed is probed, split and saved (see normalizedPathAndQuery).
        val feedPath = ServerUrlCredentials.normalizedPathAndQuery(rawPathAndQuery(request.address))
        // Before anything is asked or split out: an address repeating the password entered would
        // send it in every request line (and a server's access log), even where a key field holds
        // it (the key put back on the wire); it is never stored either. An API key entered may be
        // the one the start feed carries, which is how that kind of feed signs in.
        // The whole address: a password in the host name would reach name resolution first.
        if (repeatsPassword(request, address, feedPath)) {
            return ServerProbeResult.Failed(ServerProbeResult.Failed.Reason.INVALID_ADDRESS, "This address carries the password")
        }
        val urlKey = try {
            ServerUrlCredentials.extract(feedPath)
        } catch (error: IllegalArgumentException) {
            return ServerProbeResult.Failed(ServerProbeResult.Failed.Reason.INVALID_ADDRESS, error.message ?: "Invalid server address")
        }
        // The path kept once a key is split out repeats no other secret entered either.
        if (carriesSecret(urlKey?.pathAndQuery ?: feedPath, request.secret)) {
            return ServerProbeResult.Failed(ServerProbeResult.Failed.Reason.INVALID_ADDRESS, "This address carries the password")
        }
        val trust = ServerTlsTrust(address.host, request.pinnedCertSha256)
        val base = ServerPlatformClients.create(address, trust, clientFactory)
        try {
            return detect(address, request, feedPath, urlKey, trust, base)
        } finally {
            base.close()
        }
    }

    @Suppress("ReturnCount", "LongParameterList") // the first kind that answers, or why none did; the probe's state is passed, not kept
    private suspend fun detect(
        address: SelfHostedAddress,
        request: ServerProbeRequest,
        feedPath: String,
        urlKey: ServerUrlCredentials.Extracted?,
        trust: ServerTlsTrust,
        base: ServerPlatformClients,
    ): ServerProbeResult {
        val anonymous = client(address, base, urlKey, request.secret?.secretValues.orEmpty())
        // A key in the URL makes it an OPDS start feed; the REST kinds would only see it as a base path.
        val kinds = when {
            urlKey != null -> listOf(ServerKind.OPDS)
            else -> request.kind?.let(::listOf) ?: listOf(ServerKind.KOMGA, ServerKind.KAVITA, ServerKind.SUWAYOMI, ServerKind.OPDS)
        }
        var lastFailure: ServerHttpException? = null
        // A protocol's probe that policy blocked (a proxy sending it elsewhere) says nothing about
        // the others: they are still tried, and it is reported only when none answers.
        var blocked: ServerHttpException? = null
        for (kind in kinds) {
            val detected = try {
                signature(kind, address, urlKey?.pathAndQuery ?: feedPath, anonymous, chosen = request.kind == kind)
            } catch (error: ServerHttpException) {
                trust.lastRejected?.let { return ServerProbeResult.UntrustedCertificate(it) }
                if (error.kind == ServerHttpException.Kind.POLICY) blocked = error else lastFailure = error
                null
            } ?: continue
            return signIn(detected, address, request, urlKey, base, trust)
        }
        blocked?.let {
            return ServerProbeResult.Failed(
                ServerProbeResult.Failed.Reason.POLICY,
                it.message ?: "Blocked by policy",
                ServerProbeResult.Failed.Policy.CONNECTION_REFUSED,
            )
        }
        return if (lastFailure?.kind == ServerHttpException.Kind.TRANSPORT) {
            ServerProbeResult.Failed(ServerProbeResult.Failed.Reason.UNREACHABLE, "The server could not be reached")
        } else {
            ServerProbeResult.Failed(ServerProbeResult.Failed.Reason.NOT_A_SUPPORTED_SERVER, "No OPDS, Komga, Kavita or Suwayomi server answered")
        }
    }

    private data class Detected(val kind: ServerKind, val baseUrl: String, val catalogPath: String?, val needsAuth: Boolean)

    /**
     * Null when [kind] does not answer at [address]. A kind the user [chosen] is taken on a Basic
     * challenge alone (a reverse proxy may rewrite Suwayomi's `Server: Jetty`): the sign-in then
     * confirms it is that server, by the name it gives once signed in.
     */
    @Suppress("CyclomaticComplexMethod") // one measured signature per server kind (docs/reports/0014 §4)
    private suspend fun signature(
        kind: ServerKind,
        address: SelfHostedAddress,
        feedPath: String,
        http: ServerHttpClient,
        chosen: Boolean,
    ): Detected? = when (kind) {
        ServerKind.KOMGA -> get(http, "${address.baseUrl}/api/v1/claim")?.takeIf { response ->
            response.status in 200..299 && parseObject(response.body)?.containsKey("isClaimed") == true
        }?.let { Detected(kind, address.baseUrl, null, needsAuth = true) }

        // "Ok" alone is common; Kavita also challenges its API for a Bearer token.
        ServerKind.KAVITA -> get(http, "${address.baseUrl}/api/health")?.takeIf { health ->
            health.status in 200..299 && health.body.decodeToString().trim() == "Ok"
        }?.takeIf {
            get(http, "${address.baseUrl}/api/Library/libraries")?.let { libraries ->
                // Bearer among the schemes offered, in any order (a proxy may offer its own first).
                libraries.status == 401 && libraries.headers["www-authenticate"]?.let(::challengeSchemes)?.contains("bearer") == true
            } == true
        }?.let { Detected(kind, address.baseUrl, null, needsAuth = true) }

        ServerKind.SUWAYOMI -> post(http, "${address.baseUrl}/api/graphql", ABOUT_SERVER)?.let { response ->
            val named = response.status in 200..299 && suwayomiName(response.body) == SUWAYOMI_NAME
            // Basic among the schemes offered, in any order (a proxy may offer its own first).
            val basic = response.headers["www-authenticate"]?.let(::challengeSchemes)?.contains("basic") == true
            val challenged = basic && (
                (response.status == 404 && response.headers["server"]?.contains("Jetty", ignoreCase = true) == true) ||
                    (chosen && (response.status == 401 || response.status == 404))
                )
            if (named || challenged) Detected(kind, address.baseUrl, null, needsAuth = challenged) else null
        }

        ServerKind.OPDS -> {
            val origin = address.origin
            // The start feed is a document, not a base: keep its trailing slash and query as typed.
            val path = feedPath
            // As a reader asks: a server that negotiates may answer `*/*` with its HTML page.
            get(http, origin + path, accept = OPDS_ACCEPT)?.let { response ->
                when {
                    response.status in 200..299 && isOpdsDocument(response.body) -> Detected(kind, origin, path, needsAuth = false)
                    response.requestsAuthentication -> Detected(kind, origin, path, needsAuth = true)
                    else -> null
                }
            }
        }
    }

    @Suppress("CyclomaticComplexMethod", "ReturnCount", "LongParameterList") // each sign-in outcome is its own result; the probe state is passed, not kept
    private suspend fun signIn(
        detected: Detected,
        address: SelfHostedAddress,
        request: ServerProbeRequest,
        urlKey: ServerUrlCredentials.Extracted?,
        base: ServerPlatformClients,
        trust: ServerTlsTrust,
    ): ServerProbeResult {
        // Only a server that can be saved as tested is reported ready: a start feed too long to
        // store would pass the test and then fail to save.
        if (!saveable(detected, urlKey)) {
            return ServerProbeResult.Failed(ServerProbeResult.Failed.Reason.INVALID_ADDRESS, "This start feed address cannot be saved")
        }
        // A start feed's own key is its credential; nothing else is sent with it.
        val keySecret = urlKey?.let { ServerSecret.ApiKey(it.key) }
        val secret = keySecret ?: request.secret
        if (secret == null) {
            if (detected.needsAuth || detected.kind == ServerKind.KOMGA || detected.kind == ServerKind.KAVITA) {
                return ServerProbeResult.NeedsCredentials(detected.kind, null)
            }
            return ready(detected, address, request, null, null)
        }
        // Only a scheme the kind signs in with (an OPDS catalogue: a password, or the key in its
        // URL; Suwayomi: a password): any other would be saved but never sent.
        if (keySecret == null && !detected.kind.accepts(secret, ServerAuthMode.NONE)) {
            return ServerProbeResult.NeedsCredentials(detected.kind, null)
        }
        // Served without signing in (a public catalogue, a Suwayomi with its sign-in turned off):
        // any password would "work", so it is neither sent nor saved.
        val opensToAnyone = !detected.needsAuth && (detected.kind == ServerKind.OPDS || detected.kind == ServerKind.SUWAYOMI)
        if (keySecret == null && opensToAnyone) {
            return ready(detected, address, request.copy(secret = null), null, null).copy(opensWithoutSignIn = true)
        }
        val config = ServerSourceConfig(
            instanceId = PROBE_INSTANCE_ID,
            kind = detected.kind,
            displayName = "probe",
            baseUrl = detected.baseUrl,
            catalogPath = detected.catalogPath,
            authMode = if (secret is ServerSecret.Basic) ServerAuthMode.BASIC else ServerAuthMode.API_KEY,
            username = (secret as? ServerSecret.Basic)?.username,
        )
        // A start feed's own key is saved only once the feed is seen to check keys at all: any
        // answer that does not show it (a feed for every key, a login page, a redirect) is a refusal.
        if (detected.kind == ServerKind.OPDS && keySecret != null) {
            runCatchingCancellable { requireKeyNeeded(config, base) }.exceptionOrNull()?.let { error ->
                trust.lastRejected?.let { return ServerProbeResult.UntrustedCertificate(it) }
                if (error is ServerHttpException && error.kind == ServerHttpException.Kind.TRANSPORT) throw error
                return ServerProbeResult.Failed(
                    ServerProbeResult.Failed.Reason.POLICY,
                    "This catalogue does not check the key in its address",
                    ServerProbeResult.Failed.Policy.KEY_NOT_CHECKED,
                )
            }
        }
        val version = runCatchingCancellable { verify(config, secret, base) }.getOrElse { error ->
            // A certificate refused as the sign-in was checked (rotated after detection) can be confirmed.
            trust.lastRejected?.let { return ServerProbeResult.UntrustedCertificate(it) }
            if (error is ServerSignInUnverifiableException) {
                return ServerProbeResult.Failed(
                    ServerProbeResult.Failed.Reason.POLICY,
                    error.message ?: "The sign-in cannot be checked",
                    ServerProbeResult.Failed.Policy.SIGN_IN_UNVERIFIABLE,
                )
            }
            if (error is ServerHttpException && error.kind == ServerHttpException.Kind.UNAUTHORIZED) {
                return ServerProbeResult.NeedsCredentials(detected.kind, null)
            }
            if (error is ServerHttpException && error.kind == ServerHttpException.Kind.FORBIDDEN) {
                return ServerProbeResult.NeedsCredentials(detected.kind, null)
            }
            throw error
        }
        // A Kavita that does not state its version cannot be told new enough: refused like an old one.
        if (detected.kind == ServerKind.KAVITA && (version == null || !isSupportedKavita(version))) {
            return ServerProbeResult.Failed(
                ServerProbeResult.Failed.Reason.UNSUPPORTED_VERSION,
                "Kavita ${shownVersion(version, secret) ?: "(unknown)"} is older than $MIN_KAVITA",
                // Shown through a localized sentence, each version its own argument.
                serverVersion = shownVersion(version, secret) ?: "?",
                minimumVersion = MIN_KAVITA,
            )
        }
        return ready(detected, address, request, shownVersion(version, secret), keySecret)
    }

    /** Signs in once and returns the server version when the protocol reports one. */
    /**
     * Signs in to the saved server [config] with [secret] once, over its pinned certificate, before a
     * new sign-in replaces the stored one: a [ServerHttpException] when the server does not confirm it.
     */
    suspend fun verifySignIn(
        config: ServerSourceConfig,
        secret: ServerSecret,
        trust: ServerTlsTrust = ServerTlsTrust(config.address.host, config.pinnedCertSha256),
    ) {
        require(config.kind.accepts(secret, config.authMode)) { "This server does not sign in that way" }
        val signingIn = config.copy(
            authMode = if (secret is ServerSecret.Basic) ServerAuthMode.BASIC else ServerAuthMode.API_KEY,
            username = (secret as? ServerSecret.Basic)?.username,
        )
        val base = ServerPlatformClients.create(config.address, trust, clientFactory)
        try {
            // A catalogue that serves its feed to anyone accepts a wrong password as well as the right
            // one; so does a Suwayomi whose sign-in is turned off for now (it still names itself).
            if ((config.kind == ServerKind.OPDS && secret is ServerSecret.Basic) || config.kind == ServerKind.SUWAYOMI) {
                requireSignInNeeded(config, base)
            }
            // Likewise a start feed that opens with any key in its URL (its check off for now).
            if (config.kind == ServerKind.OPDS && secret is ServerSecret.ApiKey) requireKeyNeeded(config, base)
            val version = verify(signingIn, secret, base)
            if (config.kind == ServerKind.KAVITA && (version == null || !isSupportedKavita(version))) {
                throw ServerHttpException(
                    ServerHttpException.Kind.POLICY,
                    "Kavita ${shownVersion(version, secret) ?: "(unknown)"} is older than $MIN_KAVITA",
                )
            }
        } finally {
            base.close()
        }
    }

    /**
     * Asks [config] without credentials for what the sign-in is verified with (an OPDS start feed,
     * Suwayomi's `aboutServer`): a [ServerSignInUnverifiableException] when it is served, since then
     * the server answers any credential. Only an answer that asks for credentials (401, or a 404
     * with `WWW-Authenticate`) lets the sign-in be verified: anything else (a 503 while the server
     * restarts, a redirect elsewhere, a page that is not the server's) says nothing about whether
     * it needs one, so the sign-in fails and the stored one stays.
     */
    /**
     * Asks the start feed of [config] with a key no one was given: a [ServerSignInUnverifiableException]
     * when it is served anyway, since then any key "works". Only the server's own refusal (an error
     * status) lets the key be verified; anything else says nothing, and the stored key stays.
     */
    @Suppress("ThrowsCount") // a refusal, a feed served to any key, or an answer that refuses nothing
    private suspend fun requireKeyNeeded(config: ServerSourceConfig, base: ServerPlatformClients) {
        val unknown = ServerSecret.ApiKey(unknownKey())
        val http = ServerHttpClient.create(config, base, standardAuthenticator(unknown), resolver, unknown.secretValues, confined = true, appTransportSecurity = appTransportSecurity)
        val response = try {
            http.get(requireNotNull(config.catalogUrl), accept = OPDS_ACCEPT, maxBytes = PROBE_BYTES)
        } catch (error: ServerHttpException) {
            // Only a final refusal: a redirect (followed nowhere, or a 304) refuses nothing.
            if (error.status in REFUSAL_STATUSES && error.kind != ServerHttpException.Kind.TRANSPORT) return
            throw error
        }
        if (isOpdsDocument(response.body)) {
            throw ServerSignInUnverifiableException("This catalogue opens with any key, so no key can be verified")
        }
        throw ServerHttpException(ServerHttpException.Kind.HTTP, "The catalogue did not refuse an unknown key", response.status)
    }

    /** A URL-safe key no server issued: random, long enough never to be one by chance. */
    private fun unknownKey(): String = buildString {
        repeat(UNKNOWN_KEY_LENGTH) { append(UNKNOWN_KEY_CHARS[kotlin.random.Random.nextInt(UNKNOWN_KEY_CHARS.length)]) }
    }

    @Suppress("ThrowsCount") // the server's own error, an open server, or an answer that asks for nothing
    private suspend fun requireSignInNeeded(config: ServerSourceConfig, base: ServerPlatformClients) {
        val anonymous = ServerHttpClient.create(config, base, ServerRequestAuthenticator.None, resolver, confined = true, appTransportSecurity = appTransportSecurity)
        val suwayomi = config.kind == ServerKind.SUWAYOMI
        val response = try {
            if (suwayomi) {
                anonymous.post("${config.baseUrl}/api/graphql", ABOUT_SERVER.encodeToByteArray(), maxBytes = PROBE_BYTES)
            } else {
                anonymous.get(requireNotNull(config.catalogUrl), accept = OPDS_ACCEPT, maxBytes = PROBE_BYTES)
            }
        } catch (error: ServerHttpException) {
            // Only the server's own answer: a redirect elsewhere is refused as UNAUTHORIZED with no status.
            // A feed asks for a sign-in as detection saw it ask (any status with a challenge, a 403 too),
            // so a server added that way can be signed in to again.
            val asked = error.kind == ServerHttpException.Kind.UNAUTHORIZED ||
                (!suwayomi && error.response?.requestsAuthentication == true)
            if (asked && error.status != null) return
            throw error
        }
        val served = if (suwayomi) suwayomiName(response.body) == SUWAYOMI_NAME else isOpdsDocument(response.body)
        if (served) {
            throw ServerSignInUnverifiableException("This server opens without signing in, so no sign-in can be verified")
        }
        // A feed that answers with no feed but a challenge (any status, as detection reads it) asks for one.
        if (!suwayomi && response.requestsAuthentication) return
        throw ServerHttpException(ServerHttpException.Kind.HTTP, "The server did not ask for a sign-in", response.status)
    }

    @Suppress("ThrowsCount") // one refusal per protocol that did not confirm the sign-in
    private suspend fun verify(config: ServerSourceConfig, secret: ServerSecret, base: ServerPlatformClients): String? {
        // Confined: an answer from anywhere but the configured server (a proxy redirecting to a
        // public page, even one that redirects back) never counts as signed in.
        val authenticated = { authenticator: ServerRequestAuthenticator ->
            ServerHttpClient.create(config, base, authenticator, resolver, secret.secretValues, confined = true, appTransportSecurity = appTransportSecurity)
        }
        return when (config.kind) {
            ServerKind.KOMGA -> {
                val http = authenticated(standardAuthenticator(secret, KOMGA_API_KEY_HEADER))
                // Signed in only where Komga asks for it: its libraries (never public), a JSON list.
                // `/actuator/info` alone may be open to anyone, and would confirm any credential.
                // Only where they are refused without credentials: libraries a proxy serves to anyone
                // (a cache) would confirm any credential.
                requireKomgaLibrariesClosed(authenticated(ServerRequestAuthenticator.None), config.baseUrl)
                // A refusal (4xx) is a credential Komga did not take; a timeout or a 5xx is reported as what it is.
                val body = try {
                    http.get("${config.baseUrl}/api/v1/libraries", accept = JSON).body
                } catch (error: ServerHttpException) {
                    // A transport failure carries no status; a too-large refusal keeps its own.
                    if (error.kind == ServerHttpException.Kind.TRANSPORT || error.status !in CLIENT_ERRORS) throw error
                    throw ServerHttpException(ServerHttpException.Kind.UNAUTHORIZED, "Komga did not confirm the sign-in")
                }
                // Decoded strictly: bytes that are no UTF-8 are no Komga answer, never one with them replaced.
                val text = runCatching { body.decodeToString(throwOnInvalidSequence = true) }.getOrNull()
                if (text == null || !isKomgaLibraryList(text)) throw ServerHttpException(ServerHttpException.Kind.UNAUTHORIZED, "Komga did not confirm the sign-in")
                // Signed in: the build it runs is shown when it says (a proxy may keep `/actuator/info`
                // to itself; that is no refused credential), and unknown otherwise.
                komgaVersion(http, config.baseUrl)
            }
            ServerKind.KAVITA -> {
                val key = (secret as? ServerSecret.ApiKey)?.key
                    ?: throw ServerHttpException(ServerHttpException.Kind.UNAUTHORIZED, "Kavita signs in with an API key")
                // The key goes in the query, added on the wire only and redacted everywhere else.
                val http = authenticated(ServerRequestAuthenticator { ServerCredentialInjection(query = mapOf("apiKey" to key)) })
                val user = parseObject(http.post("${config.baseUrl}/api/Plugin/authenticate?pluginName=$PLUGIN_NAME", ByteArray(0)).body)
                // Signed in only when Kavita hands out a session token (a proxy page or an empty 200 is not).
                val token = (user?.get("token") as? JsonPrimitive)?.takeIf { it.isString }?.content
                if (token.isNullOrBlank()) {
                    throw ServerHttpException(ServerHttpException.Kind.UNAUTHORIZED, "Kavita did not confirm the sign-in")
                }
                (user["kavitaVersion"] as? JsonPrimitive)?.contentOrNull
            }
            ServerKind.SUWAYOMI -> {
                val http = authenticated(standardAuthenticator(secret))
                // One answer gives both the name it is confirmed by and the version shown.
                val about = http.post("${config.baseUrl}/api/graphql", ABOUT_SERVER.encodeToByteArray()).body
                if (suwayomiName(about) != SUWAYOMI_NAME) throw ServerHttpException(ServerHttpException.Kind.HTTP, "Not a Suwayomi server")
                suwayomiVersion(about)
            }
            ServerKind.OPDS -> {
                val http = authenticated(standardAuthenticator(secret))
                val response = http.get(requireNotNull(config.catalogUrl), accept = OPDS_ACCEPT)
                if (!isOpdsDocument(response.body)) throw ServerHttpException(ServerHttpException.Kind.HTTP, "Not an OPDS catalogue")
                null
            }
        }
    }

    /** Whether the address of [request] (its host, or its start feed [feedPath]) repeats the Basic password entered. */
    private fun repeatsPassword(request: ServerProbeRequest, address: SelfHostedAddress, feedPath: String): Boolean =
        (request.secret is ServerSecret.Basic && carriesSecret(feedPath, request.secret)) ||
            hostNamesSecret(address.host, request.secret?.secretValues.orEmpty() + listOfNotNull(keyIn(feedPath)))

    /** The key a start feed carries, if it carries one it can be split from (one it cannot is refused later). */
    private fun keyIn(feedPath: String): String? = runCatching { ServerUrlCredentials.extract(feedPath)?.key }.getOrNull()



    /** Whether the start feed [path] holds a value of [secret], encoded or not, short ones as a whole part. */
    private fun carriesSecret(path: String?, secret: ServerSecret?): Boolean =
        path != null && secret != null && ServerSecretRedactor(secret.secretValues).urlContainsSecret(path)

    /** Whether [detected] is a server the add flow can store: its start feed passes [ServerSourceConfig]'s checks. */
    private fun saveable(detected: Detected, urlKey: ServerUrlCredentials.Extracted?): Boolean = runCatching {
        ServerSourceConfig(
            instanceId = PROBE_INSTANCE_ID,
            kind = detected.kind,
            displayName = "probe",
            baseUrl = detected.baseUrl,
            catalogPath = detected.catalogPath,
            authMode = if (urlKey != null) ServerAuthMode.API_KEY else ServerAuthMode.NONE,
        )
    }.isSuccess

    private fun ready(
        detected: Detected,
        address: SelfHostedAddress,
        request: ServerProbeRequest,
        version: String?,
        urlKey: ServerSecret.ApiKey?,
    ) = ServerProbeResult.Ready(
        kind = detected.kind,
        baseUrl = detected.baseUrl,
        catalogPath = detected.catalogPath,
        serverVersion = version,
        insecure = address.insecureLan,
        cleartextPassword = address.insecureLan && request.secret is ServerSecret.Basic,
        pinnedCertSha256 = request.pinnedCertSha256,
        urlKey = urlKey,
    )

    /** The detection client: no credentials, except the key of a start feed URL (only that URL works without it). */
    private fun client(
        address: SelfHostedAddress,
        base: ServerPlatformClients,
        urlKey: ServerUrlCredentials.Extracted?,
        secrets: Collection<String> = emptyList(),
    ): ServerHttpClient {
        // Scoped to the origin: detection asks several paths, and an OPDS start feed sits anywhere on it.
        val config = ServerSourceConfig(
            instanceId = PROBE_INSTANCE_ID,
            kind = ServerKind.KOMGA,
            displayName = "probe",
            baseUrl = address.origin,
            authMode = ServerAuthMode.NONE,
        )
        val authenticator = urlKey?.let { key -> ServerRequestAuthenticator { ServerCredentialInjection(urlKey = key.key) } }
            ?: ServerRequestAuthenticator.None
        // The secret entered is one too: detection never carries it off-origin, even unsent.
        return ServerHttpClient.create(config, base, authenticator, resolver, listOfNotNull(urlKey?.key) + secrets, appTransportSecurity = appTransportSecurity)
    }

    /** A response of any status, or null when the request failed below HTTP. */
    private suspend fun get(http: ServerHttpClient, url: String, accept: String = ANY): ServerResponse? =
        exchange { http.get(url, accept = accept, maxBytes = PROBE_BYTES) }

    private suspend fun post(http: ServerHttpClient, url: String, body: String): ServerResponse? =
        exchange { http.post(url, body.encodeToByteArray(), maxBytes = PROBE_BYTES) }

    private suspend fun exchange(block: suspend () -> ServerResponse): ServerResponse? = try {
        block()
    } catch (error: ServerHttpException) {
        when (error.kind) {
            ServerHttpException.Kind.TRANSPORT, ServerHttpException.Kind.POLICY -> throw error
            // Error statuses are part of the signature (Kavita's 401, Suwayomi's 404).
            else -> error.response
        }
    }

    /**
     * Asks Komga's libraries without credentials: only a refusal to sign in (401, 403, or a 404
     * asking for credentials) lets a sign-in be checked. An outage (no answer, 5xx) is passed on;
     * any other answer (the list, a page, another status) is a [ServerSignInUnverifiableException],
     * since a proxy that answered so may serve a cached list to any credential.
     */
    private suspend fun requireKomgaLibrariesClosed(anonymous: ServerHttpClient, baseUrl: String) {
        try {
            anonymous.get("$baseUrl/api/v1/libraries", accept = JSON)
        } catch (error: ServerHttpException) {
            when {
                // The server's own answer only: a refusal made here (a redirect elsewhere) has no status.
                error.status in SIGN_IN_REFUSALS && error.kind != ServerHttpException.Kind.NOT_FOUND -> return
                error.kind == ServerHttpException.Kind.TRANSPORT || (error.status ?: 0) in SERVER_ERRORS -> throw error
                else -> Unit
            }
        }
        throw ServerSignInUnverifiableException(
            "Komga's libraries did not ask for a sign-in, so no sign-in can be verified",
            opensWithoutSignIn = false,
        )
    }

    /** The build Komga names in `/actuator/info`, or null when it does not say (blocked, not JSON, no version). */
    private suspend fun komgaVersion(http: ServerHttpClient, baseUrl: String): String? = runCatchingCancellable {
        val build = parseObject(http.get("$baseUrl/actuator/info", accept = JSON).body)?.get("build") as? JsonObject
        (build?.get("version") as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf(String::isNotBlank)
    }.getOrNull()

    /** Whether [text] is, by RFC 8259 ([StrictJson]), a JSON array: never a lenient reading of a page that is no JSON. */
    /**
     * A list of Komga libraries: a strict JSON array, empty (an account that sees none) or of objects
     * each naming its `id` and `name` as strings. An array of error strings a proxy answers with is none.
     */
    private fun isKomgaLibraryList(text: String): Boolean {
        val strict = StrictJson.check(text) == StrictJson.Verdict.JSON && text.trimStart().startsWith("[")
        val libraries = if (strict) runCatching { json.parseToJsonElement(text) as? JsonArray }.getOrNull() else null
        return libraries != null && libraries.all { library ->
            val fields = library as? JsonObject
            listOf("id", "name").all { name -> (fields?.get(name) as? JsonPrimitive)?.isString == true }
        }
    }

    private fun parseObject(bytes: ByteArray): JsonObject? = runCatching { json.parseToJsonElement(bytes.decodeToString()).jsonObject }.getOrNull()

    private fun suwayomiName(bytes: ByteArray): String? = (aboutServer(bytes)?.get("name") as? JsonPrimitive)?.contentOrNull

    private fun suwayomiVersion(bytes: ByteArray): String? = (aboutServer(bytes)?.get("version") as? JsonPrimitive)?.contentOrNull

    private fun aboutServer(bytes: ByteArray): JsonObject? =
        ((parseObject(bytes)?.get("data") as? JsonObject)?.get("aboutServer") as? JsonObject)

    internal companion object {
        const val PROBE_INSTANCE_ID = "00000000-0000-4000-8000-000000000001"
        const val KOMGA_API_KEY_HEADER = "X-API-Key"
        const val PLUGIN_NAME = "ShinsouX"
        const val MIN_KAVITA = "0.9.0"
        const val SUWAYOMI_NAME = "Suwayomi-Server"
        private val REFUSAL_STATUSES = 400..599
        private val CLIENT_ERRORS = 400..499
        private val SERVER_ERRORS = 500..599
        /** A refusal to sign in: 401, 403, or a 404 that asks for credentials (Kind.UNAUTHORIZED, not NOT_FOUND). */
        private val SIGN_IN_REFUSALS = setOf(401, 403, 404)
        private const val UNKNOWN_KEY_LENGTH = 32
        private const val UNKNOWN_KEY_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
        const val ABOUT_SERVER = """{"query":"{ aboutServer { name version } }"}"""
        const val JSON = "application/json"
        const val ANY = "*/*"
        const val OPDS_ACCEPT = "application/atom+xml,application/opds+json,application/xml;q=0.9,*/*;q=0.5"
        const val PROBE_BYTES = 2 * 1_024 * 1_024
        private val json = Json { ignoreUnknownKeys = true }

        /** An Atom feed (OPDS 1) or an OPDS 2 feed, judged by shape (Kavita and Stump send application/xml). */
        @Suppress("ReturnCount") // JSON and Atom are judged separately
        fun isOpdsDocument(bytes: ByteArray): Boolean {
            val text = prolog(bytes).trimStart('﻿', ' ', '\n', '\r', '\t')
            if (text.startsWith("{")) {
                // A byte order mark is no part of the JSON either.
                val root = runCatching { json.parseToJsonElement(bytes.decodeToString().removePrefix("\uFEFF")).jsonObject }.getOrNull() ?: return false
                return root["metadata"] is JsonObject && listOf("navigation", "publications", "groups").any { root[it] is JsonArray }
            }
            return isAtomFeedRoot(text)
        }

        /**
         * The start of a document as text, in the encoding XML says it is in: UTF-16 when it starts
         * with a UTF-16 byte order mark or with `<` as two bytes (`00 3C` / `3C 00`), UTF-8 otherwise.
         */
        private fun prolog(bytes: ByteArray): String {
            val head = bytes.copyOf(minOf(bytes.size, PROLOG_BYTES))
            val b0 = head.getOrNull(0)?.toInt()?.and(BYTE_MASK)
            val b1 = head.getOrNull(1)?.toInt()?.and(BYTE_MASK)
            val bigEndian = when {
                b0 == 0xFE && b1 == 0xFF || b0 == 0x00 && b1 == '<'.code -> true
                b0 == 0xFF && b1 == 0xFE || b0 == '<'.code && b1 == 0x00 -> false
                else -> return head.decodeToString()
            }
            return buildString {
                var index = 0
                while (index + 1 < head.size) {
                    val high = head[if (bigEndian) index else index + 1].toInt() and BYTE_MASK
                    val low = head[if (bigEndian) index + 1 else index].toInt() and BYTE_MASK
                    append(((high shl BYTE_BITS) or low).toChar())
                    index += 2
                }
            }
        }

        private const val BYTE_MASK = 0xFF
        private const val BYTE_BITS = 8

        /**
         * Whether the root element of [text] is an Atom `feed`: only the XML declaration,
         * processing instructions, comments and a DOCTYPE may come before it, so a page that
         * merely quotes a feed (in a comment, a `<pre>`) is no feed.
         */
        private fun isAtomFeedRoot(text: String): Boolean {
            var rest = text
            while (true) {
                rest = rest.trimStart()
                rest = when {
                    rest.startsWith("<?") -> rest.substringAfter("?>", "")
                    rest.startsWith("<!--") -> rest.substringAfter("-->", "")
                    rest.startsWith("<!DOCTYPE", ignoreCase = true) -> rest.substringAfter('>', "")
                    else -> break
                }
            }
            val root = FEED_ROOT.find(rest) ?: return false
            // `<atom:feed xmlns:atom=…>` or `<feed xmlns=…>`: the Atom namespace is the root's own.
            val declaration = root.groups[1]?.value?.let { prefix -> "xmlns:$prefix" } ?: "xmlns"
            return startTagAttributes(rest, root.range.last + 1)?.get(declaration) == ATOM_NAMESPACE
        }

        /**
         * The attributes of the start tag whose name ends just before [from] in [text], read as XML
         * does (a quoted value may hold `>` or another attribute's text); null when the tag is not
         * well formed or a name repeats.
         */
        @Suppress("ReturnCount") // each malformed step ends the tag
        private fun startTagAttributes(text: String, from: Int): Map<String, String>? {
            val attributes = mutableMapOf<String, String>()
            var index = from
            while (true) {
                val start = index
                index = text.skipXmlSpace(index)
                val next = text.getOrNull(index) ?: return null
                if (next == '>' || text.startsWith("/>", index)) return attributes
                // An attribute needs space before it.
                val attribute = attributeAt(text, index).takeIf { index > start } ?: return null
                if (attributes.put(attribute.name, attribute.value) != null) return null
                index = attribute.end
            }
        }

        private class Attribute(val name: String, val value: String, val end: Int)

        /** The `name="value"` (or `'value'`) at [index] in [text], ending at [Attribute.end]; null when there is none. */
        @Suppress("ReturnCount") // each malformed step ends the attribute
        private fun attributeAt(text: String, index: Int): Attribute? {
            val name = ATTRIBUTE_NAME.matchAt(text, index)?.value ?: return null
            var at = text.skipXmlSpace(index + name.length)
            if (text.getOrNull(at) != '=') return null
            at = text.skipXmlSpace(at + 1)
            val quote = text.getOrNull(at)?.takeIf { it == '"' || it == '\'' } ?: return null
            val end = text.indexOf(quote, at + 1).takeIf { it >= 0 } ?: return null
            // A literal `<` is not allowed in a value; its references are read as XML reads them.
            val value = xmlAttributeValue(text.substring(at + 1, end)) ?: return null
            return Attribute(name, value, end + 1)
        }

        /**
         * [raw] with its character references (the five predefined entities, `&#N;`, `&#xH;`)
         * replaced; null when it holds a `<`, an unknown entity or a malformed reference.
         */
        private fun xmlAttributeValue(raw: String): String? {
            if ('<' in raw) return null
            var failed = false
            val value = XML_REFERENCE.replace(raw) { match ->
                xmlReference(match.groupValues[1]) ?: "".also { failed = true }
            }
            return value.takeUnless { failed || '&' in XML_REFERENCE.replace(raw, "") }
        }

        private fun xmlReference(name: String): String? {
            if (!name.startsWith("#")) return XML_ENTITIES[name]
            // Leading zeros are allowed (`&#0000065;` is `A`); a value too large for an Int reads as none.
            val (digits, radix) = when {
                HEX_REFERENCE.matches(name) -> name.drop(2) to HEX_RADIX
                DECIMAL_REFERENCE.matches(name) -> name.drop(1) to DECIMAL_RADIX
                else -> null to DECIMAL_RADIX
            }
            val significant = digits?.trimStart('0')?.ifEmpty { "0" }
            return significant?.toIntOrNull(radix)?.takeIf(::isXmlChar)?.let(::codePointString)
        }

        /** XML 1.0 `Char`: tab, line feed, carriage return, and the rest above the controls, surrogates and U+FFFE/U+FFFF. */
        private fun isXmlChar(codePoint: Int): Boolean =
            codePoint == TAB || codePoint == LINE_FEED || codePoint == CARRIAGE_RETURN ||
                codePoint in 0x20..0xD7FF || codePoint in 0xE000..0xFFFD || codePoint in SUPPLEMENTARY_START..MAX_CODE_POINT

        private fun codePointString(codePoint: Int): String =
            if (codePoint < SUPPLEMENTARY_START) {
                codePoint.toChar().toString()
            } else {
                val offset = codePoint - SUPPLEMENTARY_START
                charArrayOf((HIGH_SURROGATE + (offset shr 10)).toChar(), (LOW_SURROGATE + (offset and 0x3FF)).toChar()).concatToString()
            }

        private fun String.skipXmlSpace(from: Int): Int {
            var index = from
            while (index < length && this[index].isXmlSpace()) index++
            return index
        }

        private fun Char.isXmlSpace(): Boolean = this == ' ' || this == '\t' || this == '\n' || this == '\r'

        /** Path and query of [input] as typed (fragment dropped); `/` for a bare origin. */
        fun rawPathAndQuery(input: String): String {
            // A fragment never reaches the server: a `?` or `/` inside it starts no path or query.
            val rest = input.trim().substringAfter("://", input.trim()).substringBefore('#')
            val start = rest.indexOfFirst { it == '/' || it == '?' }
            if (start < 0) return "/"
            val tail = rest.substring(start)
            return if (tail.startsWith("?")) "/$tail" else tail
        }

        /**
         * The server's [version] as it may be shown: a short version number holding none of
         * [secret]'s values (a server may echo what it was sent); null otherwise.
         */
        fun shownVersion(version: String?, secret: ServerSecret?): String? = version?.trim()
            ?.takeIf { VERSION.matches(it) }
            ?.takeUnless { shown -> echoesSecret(shown, secret?.let(::sentValues).orEmpty()) }

        /** [secret]'s values as known and as sent: a password also as the Base64 `Basic` credential, padded or not. */
        private fun sentValues(secret: ServerSecret): Set<String> = when (secret) {
            is ServerSecret.Basic -> Base64.encode("${secret.username}:${secret.password}".encodeToByteArray())
                .let { encoded -> secret.secretValues + encoded + encoded.trimEnd('=') }
            is ServerSecret.ApiKey -> secret.secretValues
        }

        /**
         * Whether [version] holds one of [secrets], encoded too, short ones included: the redactor
         * skips a secret under four characters inside text, but a version is shown whole, and a
         * three-letter password in it is still the password (`+` read as a space, as a form would).
         */
        private fun echoesSecret(version: String, secrets: Collection<String>): Boolean =
            ServerSecretRedactor(secrets).containsSecret(version) ||
                secrets.filter(String::isNotEmpty).any { it in version || it in version.replace('+', ' ') }

        fun isSupportedKavita(version: String): Boolean {
            // `v1.0.0`, `0.9.1.4-beta`: the numeric core, an optional `v` and a `-`/`+` suffix aside.
            // A core that is not all numbers (`v0.9.unknown`) cannot be told new enough.
            val parts = KAVITA_VERSION.matchEntire(version.trim())?.groupValues?.get(1)
                ?.split('.')?.map { part -> part.toIntOrNull() }
                ?.takeIf { it.none { part -> part == null } }?.filterNotNull()
                ?: return false
            val minimum = MIN_KAVITA.split('.').map(String::toInt)
            // The first part that differs decides; equal throughout is the minimum itself.
            val differing = minimum.indices.firstOrNull { index -> parts.getOrElse(index) { 0 } != minimum[index] }
            return differing == null || parts.getOrElse(differing) { 0 } > minimum[differing]
        }

        /** The name of a root `feed` element, with its prefix if any. */
        private val FEED_ROOT = Regex("""^<(?:([\w.-]+):)?feed(?=[\s/>])""")
        private val ATTRIBUTE_NAME = Regex("""[\w.:-]+""")
        /** A Kavita version: its numeric core (captured), then any `-`/`+` suffix. */
        private val KAVITA_VERSION = Regex("""[vV]?(\d+(?:\.\d+)*)(?:[-+][0-9A-Za-z.+_-]*)?""")
        /** What a version number looks like: `1.30.2`, `v2.1.1867`, `0.9.1.4-beta+build.7`. */
        private val VERSION = Regex("""[vV]?\d[0-9A-Za-z.+_-]{0,39}""")
        private val XML_REFERENCE = Regex("""&([^&;\s]+);""")
        private val XML_ENTITIES = mapOf("lt" to "<", "gt" to ">", "amp" to "&", "quot" to "\"", "apos" to "'")
        private const val MAX_CODE_POINT = 0x10FFFF
        private const val SUPPLEMENTARY_START = 0x10000
        private const val HIGH_SURROGATE = 0xD800
        private const val LOW_SURROGATE = 0xDC00
        private val HEX_REFERENCE = Regex("""#x[0-9A-Fa-f]+""")
        private val DECIMAL_REFERENCE = Regex("""#[0-9]+""")
        private const val HEX_RADIX = 16
        private const val DECIMAL_RADIX = 10
        private const val TAB = 0x9
        private const val LINE_FEED = 0xA
        private const val CARRIAGE_RETURN = 0xD
        private const val ATOM_NAMESPACE = "http://www.w3.org/2005/Atom"
        /** Enough for a long XML prolog before the root element. */
        private const val PROLOG_BYTES = 16 * 1_024
    }
}
