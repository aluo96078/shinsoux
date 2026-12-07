package dev.shinsou.kmp.plugin.server

import dev.shinsou.kmp.network.SelfHostedAddress
import dev.shinsou.kmp.network.SelfHostedAddressPolicy
import dev.shinsou.kmp.network.canonicalIpv6Literal
import dev.shinsou.kmp.network.isBlockedNetworkAddress
import dev.shinsou.kmp.network.isCanonicalIpLiteral
import dev.shinsou.kmp.plugin.network.readBoundedPluginResponseBody
import dev.shinsou.kmp.plugin.v2.requireRemoteUri
import dev.shinsou.kmp.plugin.v2.requireSafeIdentifier
import io.ktor.client.HttpClient
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.URLBuilder
import io.ktor.http.URLProtocol
import io.ktor.http.Url
import io.ktor.http.content.ByteArrayContent
import io.ktor.http.encodedPath
import io.ktor.http.parseQueryString
import io.ktor.http.takeFrom
import kotlinx.coroutines.CancellationException
import kotlin.concurrent.Volatile
import kotlinx.coroutines.cancel

/** Resolves a host name to its IP literals; injected so tests and platforms can supply DNS. */
public fun interface ServerHostResolver {
    public suspend fun resolve(host: String): List<String>
}

/** What a server's authentication adds to a request that stays on the configured origin. */
public data class ServerCredentialInjection(
    val headers: Map<String, String> = emptyMap(),
    /** Query parameters appended before sending (Kavita's image `apiKey`); never persisted. */
    val query: Map<String, String> = emptyMap(),
    /**
     * The key that replaces [ServerUrlCredentials.PLACEHOLDER] in the URL (an OPDS catalogue whose
     * links carry the key in their path, like Kavita's `/api/opds/<key>`); never persisted.
     */
    val urlKey: String? = null,
) {
    init {
        require(urlKey == null || ServerUrlCredentials.isUrlSafeKey(urlKey)) { "A URL key must be URL-safe" }
    }

    override fun toString(): String =
        "ServerCredentialInjection(headers=${headers.keys}, query=${query.keys}, urlKey=${if (urlKey == null) "none" else "***"})"
}

/** Supplies credentials for a same-origin request; protocol clients implement the scheme. */
public fun interface ServerRequestAuthenticator {
    public suspend fun credentials(url: Url): ServerCredentialInjection

    public companion object {
        public val None: ServerRequestAuthenticator = ServerRequestAuthenticator { ServerCredentialInjection() }
    }
}

public class ServerHttpException(
    public val kind: Kind,
    message: String,
    public val status: Int? = null,
    /** The error response (credentials already removed from its URL), for status-based signatures. */
    public val response: ServerResponse? = null,
    /**
     * A sign-in check the server answered from outside its address (a redirect to an identity
     * provider): refused here, by this client's rule, not by the server, so no refusal of the credentials.
     */
    public val outsideServer: Boolean = false,
) : Exception(message) {
    public enum class Kind { UNAUTHORIZED, FORBIDDEN, NOT_FOUND, HTTP, TOO_LARGE, POLICY, TRANSPORT }
}

public data class ServerResponse(
    val status: Int,
    /** Lower-case header names; only the headers protocol code needs. */
    val headers: Map<String, String>,
    val body: ByteArray,
    /**
     * The URL that produced the final response, after redirects. Credentials are removed: a URL
     * key becomes [ServerUrlCredentials.PLACEHOLDER] (so the URL still works when sent back
     * through this client) and anything else credential-shaped is masked.
     */
    val finalUrl: String,
) {
    val contentType: String? get() = headers["content-type"]

    /**
     * Whether the server asked for credentials: Suwayomi answers 404 with `WWW-Authenticate` (P0).
     * The header must name a scheme: an empty or malformed one asks for nothing.
     */
    val requestsAuthentication: Boolean
        get() = status == 401 || headers["www-authenticate"]?.let(::challengeSchemes)?.isNotEmpty() == true

    override fun equals(other: Any?): Boolean =
        other is ServerResponse && status == other.status && headers == other.headers &&
            body.contentEquals(other.body) && finalUrl == other.finalUrl

    override fun hashCode(): Int = ((status * 31 + headers.hashCode()) * 31 + body.contentHashCode()) * 31 + finalUrl.hashCode()
}

/**
 * HTTP for one self-hosted server (ADR-0014 §5.2).
 *
 *  1. Credentials go only to the configured origin, under its base path, and are added here, so
 *     URLs handed to the rest of the app never carry them. Paths are resolved (dot segments
 *     removed) before that check, so `/base/../other` cannot borrow the base path's credentials.
 *  2. Redirects are followed by hand: at most [MAX_REDIRECTS] hops, each `Location` resolved on
 *     its own (the previous query never carries over), HTTPS never downgrades to HTTP, and once
 *     a hop leaves the origin no later hop carries credentials or caller headers, and a hop back
 *     to the origin is refused. A request with a body (or any method other than GET and HEAD) is
 *     never redirected to another host.
 *  3. A URL on another origin must be public HTTPS and every DNS answer must be public, the same
 *     rule the plugin content plane applies; such requests never carry credentials and go through
 *     [externalClient], whose own lookup accepts public answers only ([ServerConnectionPolicy.external]).
 *     The configured scheme, host and port outside the base path follow the same rules but go
 *     through [serverClient], which keeps the server's pin; a hop back to the server after another
 *     host is refused.
 *  4. Plain HTTP to the configured host by name is sent only when every DNS answer is a LAN,
 *     loopback or Tailscale address (a MagicDNS name: every answer inside the tailnet). The
 *     platform client repeats this on the answers it connects to ([ServerConnectionPolicy]).
 *  5. Bodies are streamed and cut off at the byte cap; errors and URLs pass through [redactor].
 *
 * [client], [serverClient] and [externalClient] must not follow redirects themselves; [ServerPlatformClients]
 * builds such a set.
 */
@Suppress("LongParameterList") // the server, its two clients, its credentials, DNS, redaction and the sign-in confinement
public class ServerHttpClient internal constructor(
    public val address: SelfHostedAddress,
    private val client: HttpClient,
    /** The configured scheme, host and port outside the base path: the pin, without credentials or local addresses. */
    private val serverClient: HttpClient,
    private val externalClient: HttpClient,
    private val authenticator: ServerRequestAuthenticator,
    private val resolver: ServerHostResolver,
    /** The stored secrets; the credentials the authenticator hands out (a session token) are added as they are seen. */
    private val knownSecrets: ServerSecretRedactor,
    /** The credentials sent so far, shared by every client of the same server and configuration. */
    private val history: ServerCredentialHistory = ServerCredentialHistory(),
    /**
     * Every hop must stay on the configured origin and base path: a request that would leave it
     * fails as [ServerHttpException.Kind.UNAUTHORIZED]. Used to verify a sign-in, which only the
     * configured server itself can confirm.
     */
    private val confined: Boolean = false,
    /** Plain HTTP is refused before it is sent to a name the platform transport would refuse it for (iOS). */
    private val appTransportSecurity: Boolean = SelfHostedAddressPolicy.platformEnforcesAppTransportSecurity,
) {
    private val policy = ServerConnectionPolicy(address)
    private val configuredHost = normalizeServerHost(address.host)

    /** [knownSecrets] with the [history] it was built for, rebuilt only when the history changes. */
    private class Held(val values: List<String>, val redactor: ServerSecretRedactor)

    @Volatile
    private var held = Held(emptyList(), knownSecrets)

    /**
     * Masks the stored secrets and every credential a client of this server has sent (a session
     * token the server issued, held by the authenticator): those are secrets too, wherever they show up.
     */
    private val redactor: ServerSecretRedactor
        get() {
            val now = held
            val values = history.values
            if (values === now.values) return now.redactor
            return Held(values, knownSecrets.plus(values)).also { held = it }.redactor
        }

    public suspend fun get(
        url: String,
        accept: String? = null,
        maxBytes: Int = DEFAULT_MAX_BYTES,
        headers: Map<String, String> = emptyMap(),
    ): ServerResponse = send("GET", url, null, null, accept, maxBytes, headers)

    @Suppress("LongParameterList") // the HTTP request itself: URL, body, its type, accept, cap and headers
    public suspend fun post(
        url: String,
        body: ByteArray,
        contentType: String = "application/json",
        accept: String? = "application/json",
        maxBytes: Int = DEFAULT_MAX_BYTES,
        headers: Map<String, String> = emptyMap(),
    ): ServerResponse = send("POST", url, body, contentType, accept, maxBytes, headers)

    @Suppress("LongParameterList", "CyclomaticComplexMethod", "ThrowsCount", "ComplexCondition", "SwallowedException", "TooGenericExceptionCaught") // the redirect loop keeps every hop rule in one place; transport errors are rethrown redacted, never with a cause that may hold a secret
    public suspend fun send(
        method: String,
        url: String,
        body: ByteArray?,
        contentType: String?,
        accept: String?,
        maxBytes: Int,
        headers: Map<String, String> = emptyMap(),
    ): ServerResponse {
        require(maxBytes in 1..MAX_BODY_BYTES) { "Server response cap is out of range" }
        require(headers.keys.none(::isTransportOwnedHeader)) { "Credentials are added by the server client only" }
        var current = resolveAgainstBase(url)
        var currentMethod = method.uppercase()
        var currentBody = body
        var currentContentType = contentType
        var leftOrigin = false
        var leftServer = false
        // Every credential this call has sent: none of them may leave on a later hop. Read with the
        // shared history at each use, not once: a token another client of the server sends while
        // this request waits on a redirect is a secret by the time the redirect is followed.
        var own = emptySet<String>()
        val sentSoFar = { redactor.let { known -> if (known.knowsAll(own)) known else known.plus(own) } }
        repeat(MAX_REDIRECTS + 1) {
            val sameOrigin = !leftOrigin && isConfiguredOrigin(current)
            if (!sameOrigin) leftOrigin = true
            val onServer = isConfiguredServer(current)
            if (!onServer) leftServer = true
            if (!sameOrigin && confined) {
                throw ServerHttpException(ServerHttpException.Kind.UNAUTHORIZED, "The server answered from outside its address", outsideServer = true)
            }
            // Before anything about the destination is looked up: its name goes to DNS too.
            if (!sameOrigin) refuseCredentialLeaving(current, sentSoFar())
            checkDestination(current, sameOrigin)
            val injection = if (sameOrigin) authenticator.credentials(current) else ServerCredentialInjection()
            if (sameOrigin) {
                history.remember(injection.secretValues)
                own = own + injection.secretValues
            }
            // A fragment never goes to the server, nor into the final URL.
            val target = withoutFragment(withCredentials(current, injection, sameOrigin, sentSoFar()))
            val sentHeaders = if (sameOrigin) headers + injection.headers else emptyMap()
            val response = try {
                val via = when {
                    sameOrigin -> client
                    onServer -> serverClient
                    else -> externalClient
                }
                // What the server's own requests ask for stays with them; elsewhere only an image hint goes.
                val hopAccept = if (sameOrigin) accept else accept?.let(::imageRanges)
                execute(via, target, currentMethod, currentBody, currentContentType, hopAccept, sentHeaders, maxBytes)
            } catch (error: CancellationException) {
                throw error
            } catch (error: ServerHttpException) {
                throw error
            } catch (error: Exception) {
                if (isServerBodyCapError(error)) {
                    val status = serverBodyCapStatus(error)
                    // An error too large to read is still that error: a 401 is still a sign-in asked for.
                    if (status != null && status >= MIN_ERROR_STATUS) {
                        finish(ServerResponse(status, emptyMap(), ByteArray(0), current.toString()), withoutFragment(current))
                    }
                    throw ServerHttpException(ServerHttpException.Kind.TOO_LARGE, "Server response is too large", status)
                }
                // A message still holding a credential masking cannot reach (percent-encoded) is not passed on.
                val secrets = sentSoFar()
                val message = secrets.redact(error.message ?: "Server request failed").takeUnless(secrets::urlContainsSecret) ?: "Server request failed"
                throw ServerHttpException(ServerHttpException.Kind.TRANSPORT, message)
            }
            if (response.status !in REDIRECT_STATUSES) return finish(response, withoutFragment(current))
            val location = response.headers["location"]
                ?: throw ServerHttpException(ServerHttpException.Kind.HTTP, "Redirect without a location", response.status)
            val next = resolveReference(current, location)
            // A sign-in check sent outside the server (a proxy sending the login elsewhere, a
            // downgrade to HTTP) is no sign-in, whatever the redirect rules below would call it.
            if (confined && !isConfiguredOrigin(next)) {
                throw ServerHttpException(ServerHttpException.Kind.UNAUTHORIZED, "The server answered from outside its address", outsideServer = true)
            }
            // Back on the server after leaving its address, or after another host: that hop would
            // go out without the server's credentials or its address rules, so it is not followed.
            if (leftOrigin && isConfiguredOrigin(next) || leftServer && isConfiguredServer(next)) {
                throw ServerHttpException(ServerHttpException.Kind.POLICY, "Server redirect came back from another host")
            }
            if (current.protocol == URLProtocol.HTTPS && next.protocol != URLProtocol.HTTPS) {
                throw ServerHttpException(ServerHttpException.Kind.POLICY, "Server redirected from HTTPS to HTTP")
            }
            // Judged on the request as sent, before a 303 (or a 301/302 after POST) turns it into a
            // GET: a POST that leaves the origin is refused however the server asks to repeat it.
            if ((leftOrigin || !isConfiguredOrigin(next)) && (currentMethod !in SAFE_METHODS || currentBody != null)) {
                throw ServerHttpException(ServerHttpException.Kind.POLICY, "Server redirected a $currentMethod request to another host")
            }
            if (response.status == 303 || (response.status in 301..302 && currentMethod == "POST")) {
                currentMethod = "GET"
                currentBody = null
                currentContentType = null
            }
            current = next
        }
        throw ServerHttpException(ServerHttpException.Kind.HTTP, "Too many redirects")
    }

    /** Only the image media ranges of an `Accept` value (null when it has none): all another host is told. */
    private fun imageRanges(accept: String): String? =
        headerList(accept).filter { it.startsWith("image/", ignoreCase = true) }.joinToString(", ").ifEmpty { null }

    /**
     * The elements of a comma-separated header [value], trimmed: a comma inside a quoted parameter
     * (`image/png;note="a, b"`), an escaped quote included, stays in its element.
     */
    private fun headerList(value: String): List<String> {
        val elements = mutableListOf<String>()
        val current = StringBuilder()
        var quoted = false
        var escaped = false
        for (char in value) {
            when {
                escaped -> escaped = false
                quoted && char == '\\' -> escaped = true
                char == '"' -> quoted = !quoted
                char == ',' && !quoted -> {
                    elements += current.toString().trim()
                    current.clear()
                    continue
                }
            }
            current.append(char)
        }
        elements += current.toString().trim()
        return elements.filter(String::isNotEmpty)
    }

    /** Removes this server's credentials from [text] (URLs, error messages) before it leaves the client. */
    public fun redact(text: String): String = redactor.redact(text)

    /**
     * Server text the app keeps (a title, a description): its credentials masked, or null when one
     * is still there in a form masking cannot reach (percent-encoded), as a link would be refused.
     */
    internal fun displayText(text: String): String? =
        redactor.redact(text).takeUnless { redactor.containsSecret(it) }

    /**
     * [url] as the rest of the app may keep it (library rows, page requests): resolved against the
     * base, with a URL key replaced by [ServerUrlCredentials.PLACEHOLDER] and any other credential
     * masked. Null when it is not an HTTP(S) URL this client could request.
     */
    public fun externalUrl(url: String): String? = runCatching {
        val resolved = resolveAgainstBase(url)
        // A host name holds no placeholder to fill in later, and is compared without case.
        require(!hostNamesCredential(resolved.host)) { "A link names a credential in its host" }
        // A fragment never reaches the server, and a kept link holds none.
        externalize(withoutFragment(resolved).toString())
            // A link the app could not keep is no link: an optional one (a cover) is left out, not its title.
            .also { requireRemoteUri(it, "A server link") }
            // A credential masking cannot reach, such as a token the app never sent under an escaped
            // name (`%74oken=…`), is never kept nor opened: the link is left out instead.
            .also { kept -> require(!redactor.hasCredentialShape(kept)) { "A server link carries a credential" } }
            // Nor one too short to search for in text that is a whole part of its path or query.
            .also { kept -> require(!redactor.urlContainsSecret(afterAuthority(kept))) { "A server link carries a credential" } }
    }.getOrNull()

    /**
     * A URL to open in a browser ("open on the server"): like [externalUrl], but null when it would
     * need a credential to work, since a browser link must never carry one.
     */
    public fun browserUrl(url: String): String? = externalUrl(url)?.takeIf { external ->
        !ServerUrlCredentials.containsPlaceholder(external) && ServerSecretRedactor.MASK !in external
    }

    /**
     * An identifier the app may keep: every known secret in it replaced by
     * [ServerUrlCredentials.PLACEHOLDER]. Throws [IllegalArgumentException] for one that would still
     * carry a secret ([externalIdOrNull]).
     */
    public fun externalId(id: String): String {
        // An id that is a link (scheme-relative `//host/...` too) is a link: its host is compared
        // without case, as for [externalUrl].
        val link = when {
            id.startsWith("//") -> "https:$id"
            LINK_ID.containsMatchIn(id) -> id
            else -> null
        }
        if (link != null) {
            requireWrittenAuthority(link)
            // A link whose host cannot be read is never kept: its host could not be checked.
            val host = runCatching { Url(link).host }.getOrNull()
            require(!host.isNullOrEmpty()) { "An identifier is a link without a readable host" }
            require(!hostNamesCredential(host)) { "An identifier names a credential in its host" }
        }
        // One the app could not keep as an id (too long, spaces) is left out like one carrying a key;
        // so is one holding a credential by its shape (`token=…`, `/api/opds/<key>`) that is not a
        // known secret, such as a session token the server issued: it has no placeholder to become.
        return redactor.withPlaceholders(id).also { kept ->
            require(!redactor.hasCredentialShape(kept)) { "An identifier carries a credential" }
            // A link id is a link: a short credential that is a whole part of its path or query is one too.
            if (link != null) {
                val written = if (kept.startsWith("//")) "https:$kept" else kept
                require(!redactor.urlContainsSecret(afterAuthority(written))) { "An identifier carries a credential" }
            } else {
                // An opaque id that is a short credential whole (decoded at any level) is that credential.
                require(!redactor.isWholeShortSecret(kept)) { "An identifier is a credential" }
            }
            requireSafeIdentifier(kept, "A server identifier")
        }
    }

    /** Whether the host name [host] holds a credential ([ServerSecretRedactor.hostContainsSecret]). */
    private fun hostNamesCredential(host: String, secrets: ServerSecretRedactor = redactor): Boolean =
        secrets.hostContainsSecret(host, shortLabels = normalizeServerHost(host) != configuredHost)

    /** [externalId], or null for an identifier the app may not keep. */
    public fun externalIdOrNull(id: String): String? = try {
        externalId(id)
    } catch (_: IllegalArgumentException) {
        null
    }

    /** Resolves [url] against the configured base (servers such as Kavita return relative hrefs). */
    public fun resolveAgainstBase(url: String): Url = resolveReference(Url(address.baseUrl + "/"), url)

    /**
     * True for `scheme://host:port` equal to the configured server and a path under its base. An
     * escaped `/` (`%2F`) under a base path is not under it: a proxy that decodes it before routing
     * would send the request elsewhere.
     */
    @Suppress("ReturnCount") // each rule refuses as soon as it fails
    public fun isConfiguredOrigin(url: Url): Boolean {
        if (!isConfiguredServer(url)) return false
        val path = url.encodedPath
        if (hasPathSeparatorEscape(path)) return false
        if (address.path.isNotEmpty() && path.contains("%2f", ignoreCase = true)) return false
        // A proxy and the server behind it may each decode the path once more (`%252e`, `%%32%66`):
        // at every level a server might read, the path must be resolved, hold no backslash and stay
        // under the base. Only resolved paths are compared; an unresolved one could climb out of it.
        val bases = ServerSecretRedactor.decodings(address.path)
        return ServerSecretRedactor.decodings(path).withIndex().all { (level, form) ->
            val base = bases[minOf(level, bases.lastIndex)]
            '\\' !in form && removeDotSegments(form) == form && !hasParameterDotSegment(form) &&
                (base.isEmpty() || form == base || form.startsWith("$base/"))
        }
    }

    /** True for `scheme://host:port` equal to the configured server, whatever the path: where its pin applies. */
    private fun isConfiguredServer(url: Url): Boolean {
        val port = url.port.takeIf { it != url.protocol.defaultPort }
        val configuredPort = address.port?.takeIf { it != defaultPort(address.scheme) }
        // Spelled as configured, a trailing dot included: `nas.lan.` and `nas.lan` are two names to a
        // resolver with a search domain, and the credentials go to the one the user gave only.
        val sameSpelling = url.host.endsWith('.') == address.host.endsWith('.')
        return url.protocol.name.lowercase() == address.scheme && normalizeServerHost(url.host) == configuredHost &&
            sameSpelling && port == configuredPort
    }

    @Suppress("ThrowsCount") // one refusal per destination rule
    private suspend fun checkDestination(url: Url, sameOrigin: Boolean) {
        // A name with a trailing dot is looked up as written by the transport, but checked here
        // without it: two names a search domain may tell apart. Neither is sent anywhere.
        if (url.host.endsWith('.')) throw ServerHttpException(ServerHttpException.Kind.POLICY, "A host name ending in a dot is not supported")
        val host = normalizeServerHost(url.host)
        if (!sameOrigin) {
            if (url.protocol != URLProtocol.HTTPS) {
                throw ServerHttpException(ServerHttpException.Kind.POLICY, "Links to another host must use HTTPS")
            }
            if (isBlockedNetworkAddress(host)) {
                throw ServerHttpException(ServerHttpException.Kind.POLICY, "Links to another host must be public")
            }
            if (isCanonicalIpLiteral(host)) return
            if (resolve(host).any(::isBlockedNetworkAddress)) {
                throw ServerHttpException(ServerHttpException.Kind.POLICY, "Links to another host must resolve to public addresses")
            }
            return
        }
        if (url.protocol == URLProtocol.HTTP && !SelfHostedAddressPolicy.plainHttpReachable(host, appTransportSecurity)) {
            throw ServerHttpException(ServerHttpException.Kind.POLICY, "This device allows plain HTTP only to an IP address or a .local name")
        }
        if (policy.configuredHostNeedsResolution) policy.checkAnswers(host, resolve(host))
    }

    @Suppress("ThrowsCount", "SwallowedException", "TooGenericExceptionCaught") // a resolver failure of any kind is one transport error; its message may name the host
    private suspend fun resolve(host: String): List<String> {
        val answers = try {
            resolver.resolve(host)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            throw ServerHttpException(ServerHttpException.Kind.TRANSPORT, "Server host could not be resolved")
        }
        val clean = answers.map(String::trim).filter(String::isNotEmpty).distinct()
        if (clean.isEmpty() || clean.size > ServerConnectionPolicy.MAX_DNS_ANSWERS || clean.any { !isCanonicalIpLiteral(it) }) {
            throw ServerHttpException(ServerHttpException.Kind.POLICY, "Server host did not resolve to addresses")
        }
        return clean
    }

    /** Where the path of [text] (a URL as [Url] writes it) starts: after `scheme://`, user info, host and port. */
    private fun authorityEnd(text: String): Int {
        val start = text.indexOf("://").let { if (it < 0) 0 else it + SCHEME_SEPARATOR_LENGTH }
        return text.indexOfAny(charArrayOf('/', '?', '#'), startIndex = start).let { if (it < 0) text.length else it }
    }

    /**
     * The path, query and fragment of [link]: what a short credential is looked for in. The host is
     * checked by its labels ([hostNamesCredential]), and a link carries no user info.
     */
    private fun afterAuthority(link: String): String = link.substring(authorityEnd(link))

    /** [url] without its fragment, the rest as parsed (never parsed again from text). */
    private fun withoutFragment(url: Url): Url =
        if ('#' in url.toString()) URLBuilder(url).apply { encodedFragment = "" }.build() else url

    /** Refuses a [url] outside the origin that carries a credential anywhere, its host name included. */
    private fun refuseCredentialLeaving(url: Url, secrets: ServerSecretRedactor) {
        // A fragment never leaves the device, so what it holds is not sent anywhere.
        val text = url.toString().substringBefore('#')
        // Also a credential not known yet: a token the server just issued, in a credential-shaped
        // place (`?token=`, `?apiKey=`, Kavita's `/api/opds/<key>`) of a link it sends elsewhere.
        val carried = ServerUrlCredentials.containsPlaceholder(text) || secrets.urlContainsSecret(text) ||
            ServerUrlCredentials.containsPlaceholder(url.host.lowercase()) || hostNamesCredential(url.host, secrets) ||
            ServerUrlCredentials.carriesKey(url.encodedPathAndQuery)
        if (carried) throw ServerHttpException(ServerHttpException.Kind.POLICY, "A credential cannot be sent to another host")
    }

    /** Adds the query credentials and the URL key; refuses a credential that would leave the origin. */
    @Suppress("ReturnCount") // cross-origin, keyed and query cases end separately
    private fun withCredentials(url: Url, injection: ServerCredentialInjection, sameOrigin: Boolean, secrets: ServerSecretRedactor): Url {
        val text = url.toString()
        if (!sameOrigin) {
            refuseCredentialLeaving(url, secrets)
            return url
        }
        // Only the path and query carry a key: a configured host name may itself hold the marker,
        // and must reach the transport as it was checked; a fragment never reaches the server.
        val authorityEnd = authorityEnd(text)
        val fragmentStart = text.indexOf('#', startIndex = authorityEnd).let { if (it < 0) text.length else it }
        val pathAndQuery = text.substring(authorityEnd, fragmentStart)
        val keyed = if (ServerUrlCredentials.containsPlaceholder(pathAndQuery)) {
            val key = injection.urlKey
                ?: throw ServerHttpException(ServerHttpException.Kind.UNAUTHORIZED, "This server link needs a key that is not stored")
            // Without the fragment, which is never sent: a parser drops an empty query `?` before one.
            val filled = Url(text.substring(0, authorityEnd) + ServerUrlCredentials.fill(pathAndQuery, key))
            if (!isConfiguredOrigin(filled)) {
                throw ServerHttpException(ServerHttpException.Kind.POLICY, "A server link with its key is outside the server")
            }
            filled
        } else {
            url
        }
        if (injection.query.isEmpty()) return keyed
        return URLBuilder(keyed).apply { injection.query.forEach { (k, v) -> parameters.append(k, v) } }.build()
    }

    @Suppress("SuspendFunSwallowedCancellation", "LongParameterList", "SwallowedException") // Cancellation propagates unchanged; the parameters are the request as sent; a body over the cap becomes TOO_LARGE
    private suspend fun execute(
        client: HttpClient,
        url: Url,
        method: String,
        body: ByteArray?,
        contentType: String?,
        accept: String?,
        headers: Map<String, String>,
        maxBytes: Int,
    ): ServerResponse = client.prepareRequest(url) {
        this.method = HttpMethod.parse(method)
        accept?.let { this.headers.append("Accept", it) }
        headers.forEach { (name, value) -> this.headers.append(name, value) }
        // This request's cap, for an engine that buffers below the reader; it strips it before sending.
        // Set, not appended: a caller's header of that name would merge into a value no engine reads.
        serverRequestCapHeader?.let { this.headers[it] = maxBytes.toString() }
        if (body != null) setBody(ByteArrayContent(body, contentType?.let(ContentType::parse) ?: ContentType.Application.OctetStream))
    }.execute { response ->
        // execute {} streams: nothing is buffered before this block, and leaving it early (a cap
        // exceeded) cancels the rest of the body.
        val kept = response.headers.entries()
            .filter { (name, _) -> name.lowercase() in KEPT_HEADERS }
            .associate { (name, values) -> name.lowercase() to values.joinToString(", ") }
        // Leaving the block alone completes the call normally, and an engine may then go on
        // receiving the rest of the body; a response over the cap cancels the call, which stops
        // the transfer itself (the engine cancels its native task with the call).
        val status = response.status.value
        val overCap = {
            response.cancel(CancellationException("Server response is too large"))
            // An error too large to read keeps its status and headers, its body left out: a 401's
            // challenge still says how to sign in. Anything else over the cap is too large.
            if (status < MIN_ERROR_STATUS) {
                throw ServerHttpException(ServerHttpException.Kind.TOO_LARGE, "Server response is too large", status)
            }
            ByteArray(0)
        }
        val declared = kept["content-length"]?.trim()?.toLongOrNull()?.takeIf { method != "HEAD" }
        val bytes = when {
            method == "HEAD" -> ByteArray(0)
            declared != null && declared > maxBytes -> overCap()
            else -> try {
                readBoundedPluginResponseBody(response.bodyAsChannel(), maxBytes)
            } catch (error: IllegalArgumentException) {
                overCap()
            }
        }
        ServerResponse(status, kept, bytes, url.toString())
    }

    @Suppress("ThrowsCount") // one typed error per status class
    private fun finish(response: ServerResponse, url: Url): ServerResponse {
        // A content URL that cannot be written without a credential is refused; an error's is only
        // reported, so the server's address stands in for it and the status still decides the error.
        val finalUrl = if (response.status in 200..299) {
            finalUrl(url)
        } else {
            runCatching { finalUrl(url) }.getOrElse { redactor.redact(address.baseUrl) }
        }
        val clean = response.copy(finalUrl = finalUrl)
        return when {
            clean.status in 200..299 -> clean
            clean.status == 401 -> throw ServerHttpException(ServerHttpException.Kind.UNAUTHORIZED, "Server rejected the credentials", 401, clean)
            clean.status == 403 -> throw ServerHttpException(ServerHttpException.Kind.FORBIDDEN, "Server refused access", 403, clean)
            clean.status == 404 && clean.requestsAuthentication ->
                throw ServerHttpException(ServerHttpException.Kind.UNAUTHORIZED, "Server requires authentication", 404, clean)
            clean.status == 404 -> throw ServerHttpException(ServerHttpException.Kind.NOT_FOUND, "Not found on the server", 404, clean)
            else -> throw ServerHttpException(ServerHttpException.Kind.HTTP, "Server answered HTTP ${clean.status}", clean.status, clean)
        }
    }

    private fun externalize(url: String): String = redactor.redact(redactor.withPlaceholders(url))

    /**
     * [url], the URL a response came from, as it is handed on: externalized, and refused (an
     * [IllegalArgumentException]) when a whole part of its path or query is a credential too short
     * to search for in text, as a kept link would be.
     */
    private fun finalUrl(url: Url): String = externalize(url.toString()).also { kept ->
        // As a kept link: a token the client never sent (one the server added on a redirect) under
        // an escaped name is never handed on.
        require(!redactor.hasCredentialShape(kept)) { "A server link carries a credential" }
        require(!redactor.urlContainsSecret(afterAuthority(kept))) { "A server link carries a credential" }
    }

    public companion object {
        public const val DEFAULT_MAX_BYTES: Int = 8 * 1_024 * 1_024
        /** Whole-file acquisitions (EPUB, CBZ) match the local import cap (ADR-0014 §5.3). */
        public const val MAX_BODY_BYTES: Int = 512 * 1_024 * 1_024
        public const val MAX_REDIRECTS: Int = 5
        /** The first status that is an error: one too large to read is still reported as that error. */
        private const val MIN_ERROR_STATUS = 400
        private val REDIRECT_STATUSES = setOf(301, 302, 303, 307, 308)
        private val SAFE_METHODS = setOf("GET", "HEAD")
        private const val SCHEME_SEPARATOR_LENGTH = 3
        private val KEPT_HEADERS = setOf("content-type", "content-length", "location", "www-authenticate", "server", "etag", "last-modified")
        private val TRANSPORT_OWNED_HEADERS = setOf("authorization", "proxy-authorization", "cookie", "x-api-key", "x-auth-token", "host")
        private val ABSOLUTE_REFERENCE = Regex("^[A-Za-z][A-Za-z0-9+.-]*:")
        /** An id that is a link the app could request: `http://` or `https://` at its start. */
        private val LINK_ID = Regex("^https?://", RegexOption.IGNORE_CASE)
        private val HTTP_SCHEME = Regex("^https?:", RegexOption.IGNORE_CASE)
        private const val IPV6_LITERAL_CHARS = "0123456789abcdefABCDEF:."
        private const val MAX_PORT_DIGITS = 5
        private const val MAX_PORT = 65_535

        private fun isTransportOwnedHeader(name: String): Boolean = name.trim().lowercase() in TRANSPORT_OWNED_HEADERS

        private fun defaultPort(scheme: String): Int = if (scheme == "https") 443 else 80

        /**
         * Resolves [reference] against [base] (RFC 3986 §5.2): an absolute reference is parsed on
         * its own, a relative one drops the base's query and fragment, and dot segments are
         * removed so the path compared with the base path is the path the server receives.
         */
        /**
         * Checks the authority of [link] (`scheme://...`) as written, before a parser can supply a
         * default host (Ktor reads `https://:443/x` as `localhost`): it must name a host, carry no user
         * info (a password there may be too short to find), not end in a backslash (a parser may read
         * it as a slash or as part of the host), and give a port only as 1 to 65535. An IPv6 literal
         * stands alone in one pair of brackets.
         */
        @Suppress("ThrowsCount", "CyclomaticComplexMethod") // one rule per way a written authority can mislead
        internal fun requireWrittenAuthority(link: String) {
            // The authority starts right after `scheme://`; a link without one names no host at all.
            require(LINK_ID.containsMatchIn(link)) { "An HTTP(S) link without an authority" }
            val start = link.indexOf("//") + 2
            val end = link.indexOfAny(charArrayOf('/', '?', '#', '\\'), start).let { if (it < 0) link.length else it }
            require(link.getOrNull(end) != '\\') { "A link's host ends in a backslash" }
            val authority = link.substring(start, end)
            require('@' !in authority) { "A link carries user info" }
            val (host, port) = if (authority.startsWith('[')) {
                val close = authority.indexOf(']')
                require(close > 0 && authority.indexOf('[', 1) < 0 && authority.indexOf(']', close + 1) < 0) {
                    "A link's host has unpaired brackets"
                }
                val literal = authority.substring(1, close)
                require(literal.all { it in IPV6_LITERAL_CHARS } && canonicalIpv6Literal(literal) != null) {
                    "A link's brackets hold no IPv6 address"
                }
                val rest = authority.substring(close + 1)
                require(rest.isEmpty() || rest.startsWith(':')) { "A link's host has text after its brackets" }
                literal to rest.takeIf(String::isNotEmpty)?.substring(1)
            } else {
                require('[' !in authority && ']' !in authority) { "A link's host has a stray bracket" }
                require(authority.count { it == ':' } <= 1) { "A link's host has more than one port" }
                authority.substringBefore(':') to authority.substringAfter(':', "").takeIf { ':' in authority }
            }
            require(host.isNotEmpty()) { "A link has no host" }
            if (port != null) {
                // Leading zeros are allowed (`:000443` is port 443), as a parser reads them.
                val digits = port.trimStart('0')
                require(port.isNotEmpty() && port.all { it in '0'..'9' } && digits.length <= MAX_PORT_DIGITS) { "A link has an invalid port" }
                require(digits.isNotEmpty() && digits.toInt() <= MAX_PORT) { "A link has an invalid port" }
            }
        }

        /**
         * The empty query `?` exactly as [reference] writes it before any `#`: the parser drops it when
         * a fragment follows (`next?#part`) and a builder copied from a base keeps the base's.
         */
        private fun URLBuilder.withWrittenEmptyQuery(reference: String): URLBuilder = apply {
            // Only an empty query is affected: a builder holding parameters writes them regardless.
            trailingQuery = reference.substringBefore('#').endsWith('?')
        }

        @Suppress("CyclomaticComplexMethod", "ThrowsCount", "SwallowedException", "TooGenericExceptionCaught") // RFC 3986 resolution plus each refusal; a parser failure of any kind is an invalid URL
        internal fun resolveReference(base: Url, reference: String): Url {
            val ref = reference.trim()
            if (ref.isEmpty() || ref.any { it.isISOControl() } || '\\' in ref) {
                throw ServerHttpException(ServerHttpException.Kind.POLICY, "Server URL is not valid")
            }
            val resolved = try {
                when {
                    // A link with its own host is judged as written, before a parser can supply one.
                    ABSOLUTE_REFERENCE.containsMatchIn(ref) -> {
                        // An HTTP(S) link names its host after `//`: `https:/book` is no link to localhost.
                        if (HTTP_SCHEME.containsMatchIn(ref)) requireWrittenAuthority(ref)
                        URLBuilder().takeFrom(ref).withWrittenEmptyQuery(ref).build()
                    }
                    ref.startsWith("//") -> {
                        requireWrittenAuthority("https:$ref")
                        URLBuilder().takeFrom("${base.protocol.name}:$ref").withWrittenEmptyQuery(ref).build()
                    }
                    // A reference with an empty path (`?page=2`, `#part`) keeps the base path (RFC 3986 §5.2.2);
                    // a query-only one replaces the query (an empty one, `?`, stays written), a fragment-only
                    // one keeps it as it was.
                    ref.startsWith('?') || ref.startsWith('#') -> URLBuilder(base).apply {
                        val query = ref.substringBefore('#')
                        if (ref.startsWith('?')) {
                            encodedParameters.clear()
                            trailingQuery = query == "?"
                        }
                        encodedFragment = ""
                        if (query.isNotEmpty()) encodedParameters.appendAll(parseQueryString(query.removePrefix("?"), decode = false))
                        encodedFragment = ref.substringAfter('#', "")
                    }.build()
                    // A new path brings its own query: the base's, even an empty `?`, is not carried over.
                    else -> URLBuilder(base).apply {
                        parameters.clear()
                        fragment = ""
                    }.takeFrom(ref).withWrittenEmptyQuery(ref).build()
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                throw ServerHttpException(ServerHttpException.Kind.POLICY, "Server URL is not valid")
            }
            if (resolved.protocol != URLProtocol.HTTP && resolved.protocol != URLProtocol.HTTPS) {
                throw ServerHttpException(ServerHttpException.Kind.POLICY, "Server URL must use HTTP or HTTPS")
            }
            if (!resolved.user.isNullOrEmpty() || !resolved.password.isNullOrEmpty()) {
                throw ServerHttpException(ServerHttpException.Kind.POLICY, "Server URL must not carry credentials")
            }
            if (hasPathSeparatorEscape(resolved.encodedPath)) {
                throw ServerHttpException(ServerHttpException.Kind.POLICY, "Server URL path is not valid")
            }
            val path = removeDotSegments(resolved.encodedPath)
            return if (path == resolved.encodedPath) resolved else URLBuilder(resolved).apply { encodedPath = path }.build()
        }

        /** RFC 3986 §5.2.4 on an encoded path; `%2e` counts as a dot, as OkHttp and most servers read it. */
        internal fun removeDotSegments(encodedPath: String): String {
            if (encodedPath.isEmpty()) return encodedPath
            val input = encodedPath.split('/')
            val output = ArrayList<String>(input.size)
            input.forEachIndexed { index, raw ->
                // The part before the first '/' is empty for an absolute path.
                if (index == 0) {
                    if (raw.isNotEmpty()) output += raw
                    return@forEachIndexed
                }
                val last = index == input.lastIndex
                when (raw.replace("%2e", ".", ignoreCase = true)) {
                    "." -> if (last) output += ""
                    ".." -> {
                        output.removeLastOrNull()
                        if (last) output += ""
                    }
                    else -> output += raw
                }
            }
            return (if (encodedPath.startsWith("/")) "/" else "") + output.joinToString("/")
        }

        /**
         * A dot segment with path parameters (`..;x`, `.;`): servers that drop `;…` before resolving
         * dot segments (Tomcat and others behind a proxy) climb out of the base path with it.
         */
        private fun hasParameterDotSegment(encodedPath: String): Boolean = encodedPath.split('/').any { segment ->
            ';' in segment && segment.substringBefore(';').replace("%2e", ".", ignoreCase = true) in DOT_SEGMENTS
        }

        private val DOT_SEGMENTS = setOf(".", "..")

        /** An escaped backslash: some servers split paths on it, which would undo the base-path check. */
        private fun hasPathSeparatorEscape(encodedPath: String): Boolean = '\\' in encodedPath || encodedPath.contains("%5c", ignoreCase = true)

        /** `Authorization: Basic …`, `Bearer …`: the credential is the part after the scheme. */
        private val AUTH_SCHEME = Regex("""(?i)(?:basic|bearer|token)\s+(\S+)""")

        /** The credential values [this] puts on a request: header values, query values and the URL key. */
        internal val ServerCredentialInjection.secretValues: Set<String>
            get() = buildSet {
                headers.values.forEach { value ->
                    val credential = value.trim().let { AUTH_SCHEME.matchEntire(it)?.groupValues?.get(1) ?: it }
                    add(credential)
                    // Base64 (Basic) without its padding is the same credential to whoever decodes it.
                    credential.trimEnd('=').takeIf { it != credential && it.isNotEmpty() }?.let(::add)
                }
                addAll(query.values)
                urlKey?.let(::add)
            }

        /**
         * A server client over [clients], which must not follow redirects ([ServerPlatformClients.create]).
         * The caller owns [clients] and closes them; this class never derives clients of its own.
         */
        @Suppress("LongParameterList") // the constructor's parts, taken from the configuration
        internal fun create(
            config: ServerSourceConfig,
            clients: ServerPlatformClients,
            authenticator: ServerRequestAuthenticator,
            resolver: ServerHostResolver,
            secrets: Collection<String> = emptyList(),
            confined: Boolean = false,
            history: ServerCredentialHistory = ServerCredentialHistory(),
            appTransportSecurity: Boolean = SelfHostedAddressPolicy.platformEnforcesAppTransportSecurity,
        ): ServerHttpClient = ServerHttpClient(
            address = config.address,
            client = clients.origin,
            serverClient = clients.server,
            externalClient = clients.external,
            authenticator = authenticator,
            resolver = resolver,
            knownSecrets = ServerSecretRedactor(secrets),
            history = history,
            confined = confined,
            appTransportSecurity = appTransportSecurity,
        )

        @Suppress("LongParameterList") // the constructor's parts, each with a test default
        internal fun forTesting(
            address: SelfHostedAddress,
            client: HttpClient,
            authenticator: ServerRequestAuthenticator = ServerRequestAuthenticator.None,
            resolver: ServerHostResolver = ServerHostResolver { listOf("93.184.216.34") },
            secrets: Collection<String> = emptyList(),
            confined: Boolean = false,
            externalClient: HttpClient? = null,
            history: ServerCredentialHistory = ServerCredentialHistory(),
            serverClient: HttpClient? = null,
            appTransportSecurity: Boolean = false,
        ): ServerHttpClient {
            val plain = client.config { followRedirects = false; expectSuccess = false }
            val external = externalClient?.config { followRedirects = false; expectSuccess = false } ?: plain
            val server = serverClient?.config { followRedirects = false; expectSuccess = false } ?: external
            return ServerHttpClient(
                address, plain, server, external, authenticator, resolver, ServerSecretRedactor(secrets), history, confined, appTransportSecurity,
            )
        }
    }
}

/**
 * The auth-schemes (lower case) of the well-formed challenges in a `WWW-Authenticate` value
 * (RFC 9110 §11.6.1). The value is read item by item (commas inside quoted strings do not count):
 * an item that is a token, alone or followed by a token68 or an auth-param, starts a challenge;
 * an auth-param item continues it. A challenge with any malformed part (`Basic =`,
 * `Basic realm="x", charset=`, a token68 followed by parameters, a parameter named twice)
 * names no scheme; the next well-formed one still does.
 */
internal fun challengeSchemes(value: String): Set<String> {
    val reader = ChallengeReader()
    challengeItems(value).forEach { reader.read(it.trim()) }
    return reader.schemes()
}

/** [challengeSchemes] one item at a time: the challenge being read, and the schemes found so far. */
private class ChallengeReader {
    private val schemes = linkedSetOf<String>()
    private var scheme: String? = null
    private var wellFormed = false
    // A challenge carries a token68 or auth-params, never both, and each parameter name once.
    private var token68 = false
    private val names = hashSetOf<String>()

    fun read(item: String) {
        val start = CHALLENGE_START.matchEntire(item)
        when {
            item.isEmpty() -> Unit
            // `name =` makes an item a parameter of the open challenge, its value well formed or not
            // (`charset =` spoils that challenge; it never starts a new one).
            PARAM_START.containsMatchIn(item) ->
                if (scheme != null && !(isAuthParam(item) && param(item))) wellFormed = false
            start != null -> begin(start.groupValues[1], start.groupValues[2])
            else -> wellFormed = false
        }
    }

    fun schemes(): Set<String> {
        close()
        return schemes
    }

    private fun begin(name: String, rest: String) {
        close()
        scheme = name
        names.clear()
        token68 = TOKEN68.matches(rest) && !isAuthParam(rest)
        wellFormed = rest.isEmpty() || token68 || (isAuthParam(rest) && param(rest))
    }

    private fun param(item: String): Boolean = !token68 && names.add(item.substringBefore('=').trim().lowercase())

    private fun close() {
        scheme?.takeIf { wellFormed }?.let { schemes += it.lowercase() }
        scheme = null
    }
}

/** [value] split at the commas outside quoted strings; a quoted string that never ends leaves a malformed last item. */
private fun challengeItems(value: String): List<String> {
    val items = mutableListOf<String>()
    val current = StringBuilder()
    var quoted = false
    var escaped = false
    for (char in value) {
        when {
            escaped -> escaped = false
            quoted && char == '\\' -> escaped = true
            char == '"' -> quoted = !quoted
            char == ',' && !quoted -> {
                items += current.toString()
                current.clear()
                continue
            }
        }
        current.append(char)
    }
    // An unterminated quoted string makes its item (and so its challenge) malformed.
    items += if (quoted) "\"" else current.toString()
    return items
}

private const val TOKEN = """[!#$%&'*+.^_`|~0-9A-Za-z-]+"""
private val CHALLENGE_START = Regex("""($TOKEN)(?:\s+(.*))?""", RegexOption.DOT_MATCHES_ALL)
private val TOKEN68 = Regex("""[A-Za-z0-9\-._~+/]+=*""")
private val PARAM_START = Regex("""^$TOKEN\s*=""")
private val PARAM_NAME = Regex("""^$TOKEN\s*=\s*""")
private val TOKEN_ONLY = Regex(TOKEN)

/**
 * An auth-param, `name = token` or `name = "quoted string"`. The quoted string is read character
 * by character, not by a regex alternation that recurses once per character: a long, well-formed
 * realm never overflows the stack (a reachable server never reads as unreachable).
 */
private fun isAuthParam(text: String): Boolean {
    val name = PARAM_NAME.find(text) ?: return false
    val value = text.substring(name.range.last + 1)
    return TOKEN_ONLY.matches(value) || isQuotedString(value)
}

/** [value] is one quoted string and nothing after it: `"…"`, `\` escaping the character after it. */
private fun isQuotedString(value: String): Boolean {
    var index = 1
    var closedAt = -1
    while (value.startsWith('"') && closedAt < 0 && index < value.length) {
        when (value[index]) {
            '\\' -> index += 2
            '"' -> closedAt = index
            else -> index += 1
        }
    }
    return closedAt > 0 && closedAt == value.length - 1
}
