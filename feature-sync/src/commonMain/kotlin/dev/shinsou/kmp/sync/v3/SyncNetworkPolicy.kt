package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.network.SelfHostedAddressPolicy

/** A validated sync server base URL (no trailing slash). */
public data class SyncServerAddress(
    val baseUrl: String,
    /** True when the server is reached over plain HTTP on a loopback or private-network address. */
    val insecureLan: Boolean,
) {
    val host: String get() = SyncNetworkPolicy.hostOf(baseUrl)
}

public class SyncServerAddressException(public val reason: Reason, message: String) : IllegalArgumentException(message) {
    public enum class Reason {
        EMPTY,
        INVALID,
        UNSUPPORTED_SCHEME,
        INSECURE_PUBLIC_HOST,
        /** Plain HTTP to a host name this device's transport refuses (iOS App Transport Security). */
        PLAIN_HTTP_BLOCKED_ON_DEVICE,
    }
}

/**
 * Plain HTTP is accepted only for loopback and private-LAN hosts (a self-hosted server on the
 * user's own network); every other host must use HTTPS. Credentials in the URL are rejected.
 */
public object SyncNetworkPolicy {
    public fun parse(input: String, appTransportSecurity: Boolean = SelfHostedAddressPolicy.platformEnforcesAppTransportSecurity): SyncServerAddress {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) throw SyncServerAddressException(SyncServerAddressException.Reason.EMPTY, "Server address is empty")
        val hasScheme = "://" in trimmed
        val scheme = if (hasScheme) trimmed.substringBefore("://").lowercase() else null
        if (scheme != null && scheme != "http" && scheme != "https") {
            throw SyncServerAddressException(SyncServerAddressException.Reason.UNSUPPORTED_SCHEME, "Unsupported scheme $scheme")
        }
        val rest = if (hasScheme) trimmed.substringAfter("://") else trimmed
        val authorityEnd = rest.indexOfFirst { it == '/' || it == '?' || it == '#' }.let { if (it < 0) rest.length else it }
        val authority = rest.substring(0, authorityEnd)
        val path = rest.substring(authorityEnd).substringBefore('?').substringBefore('#').trimEnd('/')
        if (authority.isEmpty() || '@' in authority || authority.any { it.isWhitespace() }) {
            throw SyncServerAddressException(SyncServerAddressException.Reason.INVALID, "Invalid server address")
        }
        val host = hostOfAuthority(authority)
        if (host.isEmpty()) throw SyncServerAddressException(SyncServerAddressException.Reason.INVALID, "Invalid server address")
        val portText = portOfAuthority(authority)
        if (portText != null && (portText.toIntOrNull() ?: -1) !in 1..65535) {
            throw SyncServerAddressException(SyncServerAddressException.Reason.INVALID, "Invalid port")
        }
        val local = isLocalOrPrivateHost(host)
        val effectiveScheme = scheme ?: if (local) "http" else "https"
        if (effectiveScheme == "http") requirePlainHttpAllowed(host, local, appTransportSecurity)
        return SyncServerAddress("$effectiveScheme://$authority$path", insecureLan = effectiveScheme == "http")
    }

    /** Plain HTTP only on the local network, and only to a host this device's transport lets it reach. */
    private fun requirePlainHttpAllowed(host: String, local: Boolean, appTransportSecurity: Boolean) {
        if (!local) {
            throw SyncServerAddressException(
                SyncServerAddressException.Reason.INSECURE_PUBLIC_HOST,
                "Plain HTTP is only allowed on a local network",
            )
        }
        if (!SelfHostedAddressPolicy.plainHttpReachable(host, appTransportSecurity)) {
            throw SyncServerAddressException(
                SyncServerAddressException.Reason.PLAIN_HTTP_BLOCKED_ON_DEVICE,
                "This device allows plain HTTP only to an IP address, a single-label name or a .local name",
            )
        }
    }

    internal fun hostOf(baseUrl: String): String = hostOfAuthority(baseUrl.substringAfter("://").substringBefore('/'))

    private fun hostOfAuthority(authority: String): String {
        if (authority.startsWith("[")) return authority.substringAfter('[').substringBefore(']').lowercase()
        return authority.substringBefore(':').lowercase()
    }

    private fun portOfAuthority(authority: String): String? {
        val tail = when {
            authority.startsWith("[") -> authority.substringAfter(']')
            ':' in authority -> ":" + authority.substringAfter(':')
            else -> ""
        }
        return if (tail.startsWith(":") && tail.length > 1) tail.substring(1) else null
    }

    /** Shared with the self-hosted server sources (ADR-0014 §5.1), including the Tailscale ranges. */
    public fun isLocalOrPrivateHost(host: String): Boolean = SelfHostedAddressPolicy.isLocalOrPrivateHost(host)
}
