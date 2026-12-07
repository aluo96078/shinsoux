package dev.shinsou.kmp.network

/**
 * Address rules for a server the user runs themselves (a sync server, an OPDS catalogue, Komga,
 * Kavita, Suwayomi): ADR-0014 §5.1.
 *
 * Plain HTTP is accepted only for loopback, private-LAN and Tailscale hosts; every other host must
 * use HTTPS. Credentials in the URL are rejected. A MagicDNS name (`*.ts.net`) cannot be judged from
 * its spelling, so it parses with [SelfHostedAddress.requiresTailnetResolution] and the connecting
 * client must check that every DNS answer is a tailnet address ([isTailnetAddress]) before it sends
 * a plain-HTTP request.
 */
public data class SelfHostedAddress(
    /** Normalised base URL: lower-case scheme and host, no trailing slash, query or fragment. */
    val baseUrl: String,
    val scheme: String,
    val host: String,
    val port: Int?,
    /** Base path without a trailing slash; empty for the server root. */
    val path: String,
    /** True when the server is reached over plain HTTP. */
    val insecureLan: Boolean,
    /** True when plain HTTP is allowed only if the host resolves to tailnet addresses. */
    val requiresTailnetResolution: Boolean,
) {
    /** `scheme://host[:port]`, the unit credentials are pinned to (ADR-0014 §5.2). */
    val origin: String get() = baseUrl.removeSuffix(path)
}

public class SelfHostedAddressException(public val reason: Reason, message: String) : IllegalArgumentException(message) {
    public enum class Reason { EMPTY, INVALID, UNSUPPORTED_SCHEME, INSECURE_PUBLIC_HOST }
}

public object SelfHostedAddressPolicy {
    @Suppress("CyclomaticComplexMethod", "ThrowsCount", "ComplexCondition") // one pass over the address grammar; each refusal carries its own reason
    public fun parse(input: String): SelfHostedAddress {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) throw SelfHostedAddressException(SelfHostedAddressException.Reason.EMPTY, "Server address is empty")
        val hasScheme = "://" in trimmed
        val scheme = if (hasScheme) trimmed.substringBefore("://").lowercase() else null
        if (scheme != null && scheme != "http" && scheme != "https") {
            throw SelfHostedAddressException(SelfHostedAddressException.Reason.UNSUPPORTED_SCHEME, "Unsupported scheme $scheme")
        }
        val rest = if (hasScheme) trimmed.substringAfter("://") else trimmed
        val authorityEnd = rest.indexOfFirst { it == '/' || it == '?' || it == '#' }.let { if (it < 0) rest.length else it }
        val authority = rest.substring(0, authorityEnd)
        val path = rest.substring(authorityEnd).substringBefore('?').substringBefore('#').trimEnd('/')
        if (authority.isEmpty() || '@' in authority || authority.any { it.isWhitespace() } || path.any { it.isWhitespace() }) {
            throw SelfHostedAddressException(SelfHostedAddressException.Reason.INVALID, "Invalid server address")
        }
        val spelled = hostOfAuthority(authority)
        // Judged as the address a URL parser connects to: brackets hold an IPv6 literal and
        // nothing else, and an IPv4 address is written in dotted decimal.
        val bracketed = authority.startsWith("[")
        if (spelled.isEmpty() || (bracketed && (']' !in authority || ':' !in spelled || '%' in spelled || canonicalIpv6Literal(spelled) == null)) ||
            (!bracketed && ('[' in authority || ']' in authority)) || isAlternateIpv4Spelling(spelled)
        ) {
            throw SelfHostedAddressException(SelfHostedAddressException.Reason.INVALID, "Invalid server address")
        }
        // One spelling per address: `[0:0:0:0:0:0:0:1]` is stored as `[::1]`, the form a TLS stack reports.
        val host = if (bracketed) checkNotNull(canonicalIpv6Literal(spelled)) else spelled
        val portText = portOfAuthority(authority)
        val port = portText?.let { text ->
            text.toIntOrNull()?.takeIf { it in 1..65535 }
                ?: throw SelfHostedAddressException(SelfHostedAddressException.Reason.INVALID, "Invalid port")
        }
        val local = isLocalOrPrivateHost(host)
        val tailnetName = !local && isTailnetName(host)
        val effectiveScheme = scheme ?: if (local) "http" else "https"
        if (effectiveScheme == "http" && !local && !tailnetName) {
            throw SelfHostedAddressException(
                SelfHostedAddressException.Reason.INSECURE_PUBLIC_HOST,
                "Plain HTTP is only allowed on a local network",
            )
        }
        val normalizedAuthority = buildString {
            append(if (':' in host) "[$host]" else host)
            if (port != null) append(':').append(port)
        }
        return SelfHostedAddress(
            baseUrl = "$effectiveScheme://$normalizedAuthority$path",
            scheme = effectiveScheme,
            host = host,
            port = port,
            path = path,
            insecureLan = effectiveScheme == "http",
            requiresTailnetResolution = effectiveScheme == "http" && tailnetName,
        )
    }

    /**
     * Loopback, RFC 1918, link-local, unique-local, `.local`/`.lan`/`.home.arpa`, single-label names
     * and the Tailscale ranges (CGNAT `100.64.0.0/10`, `fd7a:115c:a1e0::/48`, already inside `fd00::/8`).
     * An IPv6 literal is judged in its canonical form, and an IPv4-mapped one (`::ffff:192.168.1.2`)
     * as the IPv4 address it is, so two spellings of one address never get different answers.
     */
    @Suppress("CyclomaticComplexMethod", "ReturnCount", "ComplexCondition") // the ranges are listed flat, one early answer per address family
    public fun isLocalOrPrivateHost(host: String): Boolean {
        val spelled = host.lowercase().trim('[', ']').trimEnd('.')
        // Anything with a colon is an IPv6 literal or nothing: one that does not parse is not local.
        val h = if (':' in spelled) ipv4MappedLiteral(spelled) ?: canonicalIpv6Literal(spelled) ?: return false else spelled
        if (h == "localhost" || h.endsWith(".localhost") || h.endsWith(".local") || h.endsWith(".lan") || h.endsWith(".home.arpa")) {
            return true
        }
        ipv4(h)?.let { (a, b) ->
            return a == 127 || a == 10 || (a == 172 && b in 16..31) || (a == 192 && b == 168) || (a == 169 && b == 254) ||
                (a == 100 && b in 64..127)
        }
        if (':' in h) {
            // Judged by the first 16-bit word of the canonical form: unique-local fc00::/7, link-local fe80::/10.
            val first = h.substringBefore(':').ifEmpty { "0" }.toInt(16)
            return h == "::1" || (first and 0xfe00) == 0xfc00 || (first and 0xffc0) == 0xfe80
        }
        // A bare single-label name ("nas", "macbook") only resolves on the local network.
        return '.' !in h && h.isNotEmpty()
    }

    /** Whether this platform's HTTP stack enforces App Transport Security (iOS): see [plainHttpReachable]. */
    public val platformEnforcesAppTransportSecurity: Boolean get() = dev.shinsou.kmp.network.platformEnforcesAppTransportSecurity

    /**
     * Whether the platform transport lets plain HTTP reach [host] at all. Under App Transport
     * Security with only `NSAllowsLocalNetworking`, that is an IP literal, an unqualified name and a
     * `.local` name: `nas.lan`, `*.home.arpa` and a MagicDNS name pass this policy but would fail in
     * `NSURLSession`, so they are refused up front with a reason of their own.
     */
    public fun plainHttpReachable(host: String, appTransportSecurity: Boolean = platformEnforcesAppTransportSecurity): Boolean {
        val lower = host.lowercase()
        // Brackets hold an IPv6 literal and nothing else.
        val bracketed = lower.startsWith('[') || lower.endsWith(']')
        return when {
            !appTransportSecurity -> true
            bracketed -> canonicalIpv6Literal(lower.removeSurrounding("[", "]")) != null
            ':' in lower -> canonicalIpv6Literal(lower) != null
            else -> lower.isNotEmpty() && (ipv4(lower) != null || '.' !in lower || (lower.endsWith(".local") && lower.length > ".local".length))
        }
    }

    /** A Tailscale MagicDNS name; only usable over HTTP after [isTailnetAddress] holds for every answer. */
    public fun isTailnetName(host: String): Boolean {
        val h = host.lowercase().trimEnd('.')
        return h.endsWith(".ts.net") && h.length > ".ts.net".length
    }

    /** Whether a resolved address is inside Tailscale's IPv4 (`100.64.0.0/10`) or IPv6 (`fd7a:115c:a1e0::/48`) range. */
    @Suppress("ReturnCount") // an address that is not IPv6 and one of each family answer as soon as known
    public fun isTailnetAddress(address: String): Boolean {
        val spelled = address.trim().trim('[', ']').lowercase()
        val a = if (':' in spelled) ipv4MappedLiteral(spelled) ?: canonicalIpv6Literal(spelled) ?: return false else spelled
        ipv4(a)?.let { (first, second) -> return first == 100 && second in 64..127 }
        return a.startsWith("fd7a:115c:a1e0:")
    }

    internal fun hostOfAuthority(authority: String): String {
        if (authority.startsWith("[")) return authority.substringAfter('[').substringBefore(']').lowercase()
        return authority.substringBefore(':').lowercase()
    }

    private fun portOfAuthority(authority: String): String? {
        val tail = when {
            authority.startsWith("[") -> authority.substringAfter(']')
            ':' in authority -> ":" + authority.substringAfter(':')
            else -> ""
        }
        if (tail.isEmpty()) return null
        if (!tail.startsWith(":") || tail.length == 1) {
            throw SelfHostedAddressException(SelfHostedAddressException.Reason.INVALID, "Invalid port")
        }
        return tail.substring(1)
    }

    @Suppress("ReturnCount") // not an IPv4 literal is answered as soon as it is known
    private fun ipv4(host: String): Pair<Int, Int>? {
        val parts = host.split('.')
        if (parts.size != 4) return null
        // Canonical dotted decimal only: `010` is octal to a URL parser, not ten.
        val numbers = parts.map { part ->
            part.toIntOrNull()?.takeIf { part.isNotEmpty() && part.all { digit -> digit in '0'..'9' } && (part == "0" || !part.startsWith('0')) }
                ?: return null
        }
        if (numbers.any { it !in 0..255 }) return null
        return numbers[0] to numbers[1]
    }
}
