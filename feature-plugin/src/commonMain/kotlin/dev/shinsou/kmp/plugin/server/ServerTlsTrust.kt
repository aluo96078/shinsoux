package dev.shinsou.kmp.plugin.server

import dev.shinsou.kmp.concurrent.SynchronousLock
import dev.shinsou.kmp.concurrent.withLock
import dev.shinsou.kmp.network.SelfHostedAddress
import dev.shinsou.kmp.network.SelfHostedAddressPolicy
import dev.shinsou.kmp.network.canonicalIpv6Literal
import dev.shinsou.kmp.network.ipv4MappedLiteral
import dev.shinsou.kmp.network.isBlockedNetworkAddress
import dev.shinsou.kmp.network.isCanonicalIpLiteral
import io.ktor.client.HttpClient

/** A server certificate the app does not trust, shown to the user to confirm (ADR-0014 §5.4). */
public data class ServerCertificate(
    /** Lower-case hex SHA-256 of the DER-encoded leaf certificate. */
    val sha256: String,
    val subject: String,
    val issuer: String,
    val notBeforeEpochMillis: Long?,
    val notAfterEpochMillis: Long?,
)

/**
 * Trust-on-first-use for one server (ADR-0014 §5.4), bound to the configured [host].
 *
 *  - No pin: the system trust store decides. A leaf it rejects is kept in [lastRejected] so the
 *    add-server flow (or the server list, for a server already added) can show its fingerprint.
 *  - A pin: the configured host must present exactly that leaf, within its validity period and
 *    with a matching name (an IP-literal host without that IP in the certificate is the only case
 *    where the pin stands in for the name check). A different leaf is refused even when the system
 *    would trust it: a changed certificate is always confirmed again (§5.4-3).
 *  - Any other host this client reaches (a public HTTPS link or redirect) gets the system trust
 *    store only; its certificate is never recorded and the pin never applies to it.
 *
 * Applies to this server's own client only; nothing else in the app shares this trust.
 */
public class ServerTlsTrust(
    host: String,
    public val pinnedSha256: String?,
    /** Told about every certificate the configured host presented and the connection refused. */
    private val onRejected: (ServerCertificate) -> Unit = {},
) {
    /** The configured host, lower-case and without brackets or a trailing dot. */
    public val host: String = normalizeServerHost(host)
    private val lock = SynchronousLock()
    private var rejected: ServerCertificate? = null

    init {
        require(pinnedSha256 == null || SHA256_HEX.matches(pinnedSha256)) { "Pinned certificate must be SHA-256 hex" }
    }

    public val lastRejected: ServerCertificate? get() = lock.withLock { rejected }

    /** Whether [peerHost] is the configured server, the only host the pin and recording apply to. */
    internal fun isConfiguredHost(peerHost: String?): Boolean = peerHost != null && normalizeServerHost(peerHost) == host

    internal fun matchesPin(sha256: String): Boolean = pinnedSha256 != null && pinnedSha256 == sha256.lowercase()

    internal fun recordRejected(certificate: ServerCertificate) {
        lock.withLock { rejected = certificate }
        runCatching { onRejected(certificate) }
    }

    private companion object {
        val SHA256_HEX = Regex("^[0-9a-f]{64}$")
    }
}

/**
 * Which DNS answers one server's connections may use (ADR-0014 §5.1-5.2). [ServerHttpClient]
 * checks a request before sending it; on Android and desktop the client's own DNS lookup applies
 * the same check to the answers the socket actually connects to, so a second, different answer
 * (DNS rebinding) cannot slip between the check and the connection.
 *
 * A lookup only sees a host name, not the port or path of the request, so each server has two
 * platform clients ([ServerPlatformClients]): one for its configured origin with this policy, and
 * one for every other URL with [external], under which every host (the configured one included,
 * on another port or outside the base path) must resolve to public addresses only.
 */
public class ServerConnectionPolicy private constructor(
    public val address: SelfHostedAddress,
    /** Every answer for every host must be public: the rule for requests outside the configured origin. */
    public val externalOnly: Boolean,
) {
    public constructor(address: SelfHostedAddress) : this(address, externalOnly = false)

    private val configuredHost = normalizeServerHost(address.host)

    /**
     * Throws [ServerHttpException.Kind.POLICY] unless every answer for [host] may be used:
     *  - the configured host over plain HTTP: every answer is non-public (LAN, loopback, Tailscale);
     *    a MagicDNS name additionally needs every answer inside the tailnet;
     *  - the configured host over HTTPS: any answer (TLS authenticates it);
     *  - any other host, and every host under [externalOnly]: every answer is public.
     */
    @Suppress("ThrowsCount") // each refusal names the rule it broke
    public fun checkAnswers(host: String, answers: List<String>) {
        val normalized = normalizeServerHost(host)
        val clean = answers.map { it.trim().trim('[', ']').substringBefore('%') }.filter(String::isNotEmpty).distinct()
        if (clean.isEmpty() || clean.size > MAX_DNS_ANSWERS || clean.any { !isCanonicalIpLiteral(it) }) {
            throw ServerHttpException(ServerHttpException.Kind.POLICY, "Server host did not resolve to addresses")
        }
        if (!externalOnly && normalized == configuredHost) {
            if (address.scheme != "http") return
            if (address.requiresTailnetResolution) {
                if (clean.any { !SelfHostedAddressPolicy.isTailnetAddress(it) }) {
                    throw ServerHttpException(ServerHttpException.Kind.POLICY, "Plain HTTP is only allowed to a Tailscale address")
                }
            // The LAN ranges themselves, never "anything the plugin network would block" (which
            // includes NAT64, a translated public address).
            } else if (clean.any { !SelfHostedAddressPolicy.isLocalOrPrivateHost(it) }) {
                throw ServerHttpException(ServerHttpException.Kind.POLICY, "Plain HTTP is only allowed to a local network address")
            }
            return
        }
        if (clean.any(::isBlockedNetworkAddress)) {
            throw ServerHttpException(ServerHttpException.Kind.POLICY, "Links to another host must resolve to public addresses")
        }
    }

    /**
     * The client of the configured origin ([ServerPlatformClients.origin]): every peer it reaches is
     * the configured host, so the pin applies however the TLS stack spells the peer.
     */
    internal val forConfiguredOrigin: Boolean get() = !externalOnly

    /** Whether a plain-HTTP request to the configured host needs DNS answers checked (it is a name, not an address). */
    internal val configuredHostNeedsResolution: Boolean
        get() = address.scheme == "http" && !isCanonicalIpLiteral(address.host)

    public companion object {
        internal const val MAX_DNS_ANSWERS = 32

        /** The policy of the client that sends everything outside the configured origin. */
        public fun external(address: SelfHostedAddress): ServerConnectionPolicy = ServerConnectionPolicy(address, externalOnly = true)
    }
}

/**
 * The three platform clients one server owns (see [ServerConnectionPolicy]): [origin] sends
 * requests to the configured origin and base path; [server] to the configured scheme, host and
 * port outside the base path, with the pin but the address rules of [external], which sends
 * everything else. All are closed together.
 */
internal class ServerPlatformClients(val origin: HttpClient, val server: HttpClient, val external: HttpClient) {
    /** Closes every one, even when one fails; the first failure is thrown, the rest added to it. */
    fun close() {
        closeAll(listOf(origin::close, server::close, external::close))
    }

    companion object {
        @Suppress("TooGenericExceptionCaught") // whatever fails, the client already built is closed and the error rethrown unchanged
        fun create(
            address: SelfHostedAddress,
            trust: ServerTlsTrust,
            factory: (ServerConnectionPolicy, ServerTlsTrust) -> HttpClient,
        ): ServerPlatformClients {
            val origin = factory(ServerConnectionPolicy(address), trust)
            val server = try {
                // The same TLS server outside the base path: its pin holds there too, though it
                // reaches public addresses only and nothing it refuses is offered for confirmation.
                factory(ServerConnectionPolicy.external(address), ServerTlsTrust(trust.host, trust.pinnedSha256))
            } catch (error: Throwable) {
                throw closingAfter(error, listOf(origin::close))
            }
            val external = try {
                // Everything else, the configured host on another port included, gets the system's
                // verdict only: never the pin, and nothing it refuses is offered for confirmation as
                // this server's certificate.
                factory(ServerConnectionPolicy.external(address), ServerTlsTrust(trust.host, pinnedSha256 = null))
            } catch (error: Throwable) {
                throw closingAfter(error, listOf(origin::close, server::close))
            }
            return ServerPlatformClients(origin, server, external)
        }

        /** Closes the clients built before [error]; their own failures are added to it, never thrown instead. */
        private fun closingAfter(error: Throwable, closers: List<() -> Unit>): Throwable {
            runCatching { closeAll(closers) }.exceptionOrNull()?.let(error::addSuppressed)
            return error
        }
    }
}

/**
 * A host as every comparison here sees it, and as OkHttp reports it: lower-case, without brackets
 * or a trailing dot, an IPv4-mapped IPv6 literal as its IPv4 address and any other IPv6 literal in
 * its RFC 5952 spelling, so the configured host and the peer a TLS stack reports are equal however
 * either was written. Host names are ASCII only ([isAsciiServerHost]), so no IDN mapping applies.
 */
internal fun normalizeServerHost(host: String): String {
    val plain = host.trim().trim('[', ']').trimEnd('.').lowercase()
    return ipv4MappedLiteral(plain) ?: canonicalIpv6Literal(plain) ?: plain
}

/**
 * Whether [host] is spelled in ASCII. A server name with other characters is refused rather than
 * converted: HTTP stacks turn it into its `xn--` form, and the pin and credentials are bound to
 * the host as spelled (ADR-0014 §5.4). The user enters the `xn--` form instead.
 */
// No `%` either: a transport that decodes it would look up (and send to DNS) another name than the one checked.
internal fun isAsciiServerHost(host: String): Boolean = host.all { it.code in 0x21..0x7e && it != '%' }

/**
 * The HTTP client of one server: [trust] in its TLS layer, [policy] applied to its DNS answers
 * where the platform allows it, no proxy, redirects off and bounded timeouts. Platform engines:
 * OkHttp on Android and desktop, Darwin on iOS (where NSURLSession resolves names itself, so only
 * [ServerHttpClient]'s check before sending applies; ADR-0014 §5.2).
 */
internal expect fun createServerPlatformHttpClient(policy: ServerConnectionPolicy, trust: ServerTlsTrust): HttpClient

/**
 * Whether [error] is how a [createServerPlatformHttpClient] client ends a response past
 * [ServerHttpClient.MAX_BODY_BYTES] by itself (iOS, which stops such a transfer below Ktor), so it
 * is reported as too large rather than as a transport failure.
 */
internal expect fun isServerBodyCapError(error: Throwable): Boolean

/** The HTTP status of a response the platform engine stopped at its cap ([isServerBodyCapError]), when known. */
internal expect fun serverBodyCapStatus(error: Throwable): Int?

/**
 * A request header carrying the request's byte cap to the platform engine, which removes it
 * before the request is sent; null where the engine needs no cap of its own (the reader bounds it).
 */
internal expect val serverRequestCapHeader: String?

internal fun hexOf(bytes: ByteArray): String = buildString(bytes.size * 2) {
    bytes.forEach { byte ->
        val value = byte.toInt() and 0xFF
        append(HEX[value ushr 4])
        append(HEX[value and 0x0F])
    }
}

private const val HEX = "0123456789abcdef"

/**
 * Runs every step in [closers], whatever the earlier ones threw, then throws the first failure
 * with the later ones suppressed into it; one close that fails never leaves the rest open.
 */
@Suppress("TooGenericExceptionCaught") // every failure is kept and rethrown once the rest ran
internal fun closeAll(closers: List<() -> Unit>) {
    var failure: Throwable? = null
    closers.forEach { closer ->
        try {
            closer()
        } catch (error: Throwable) {
            failure?.addSuppressed(error) ?: run { failure = error }
        }
    }
    failure?.let { throw it }
}
