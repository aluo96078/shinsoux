package dev.shinsou.kmp.sync.v3

/**
 * Whether [raw] (an address literal, brackets and case as written) is one that a host on the public internet can have: the sync
 * uploads a repository's name only when every answer for it is such an address (docs/architecture/0017 section 9.20). Judged by the
 * IANA special-purpose address registries' "Globally Reachable" column, entry by entry (section 9.28): an address is public here
 * only when it is positively one.
 *
 * - IPv4: not in a block the registry marks False (listed whole in [NON_GLOBAL_IPV4]); the two addresses in 192.0.0.0/24 it marks True
 *   (192.0.0.9 PCP and 192.0.0.10 TURN anycast) are public, and 192.31.196.0/24 (AS112-v4), 192.52.193.0/24 (AMT) and 192.175.48.0/24
 *   (AS112 direct delegation) are not in the list because the registry marks them True. 192.88.99.0/24 (the deprecated 6to4 relay
 *   anycast) and multicast stay refused: nothing is hosted there.
 * - IPv6: only global unicast 2000::/3, without the registry's False blocks inside it: 2001::/23 except what the registry marks True
 *   inside it (2001:1::1, 2001:1::2, 2001:1::3, 2001:3::/32 AMT, 2001:4:112::/48 AS112-v6, 2001:20::/28 ORCHIDv2, 2001:30::/28 DETs),
 *   2001:db8::/32 and 3fff::/20 (documentation), and 2002::/16 (6to4: refused whole, not judged by the address inside it; the registry
 *   gives it no "True"). 2620:4f:8000::/48 (AS112 direct delegation) is public. ::ffff:0:0/96 (IPv4-mapped) is refused whole, as the registry marks it False
 *   (section 9.29); a NAT64 address (64:ff9b::/96) is judged by the IPv4 address in it; 64:ff9b:1::/48 and everything outside 2000::/3 is refused.
 */
internal fun isPubliclyRoutableAddress(raw: String): Boolean {
    val host = raw.trim().trim('[', ']').trimEnd('.').lowercase()
    val groups = if (':' in host) ipv6Bytes(host) else null
    val embedded = groups?.let(::embeddedIpv4)
    return when {
        ':' !in host -> globallyReachableIpv4(host)
        groups == null -> false
        embedded != null -> globallyReachableIpv4(embedded)
        else -> globallyReachableIpv6(groups)
    }
}

/** 2001:db8::/32, and what of 2001::/23 the registry does not mark True; [g] is the eight groups. */
private fun reservedIn2001(g: IntArray): Boolean = if (g[1] >= 0x0200) g[1] == 0x0db8 else !globallyReachableIn2001(g)

/** The parts of 2001::/23 the registry marks True: 2001:1::1/2/3 (anycast services), 2001:3::/32, 2001:4:112::/48, 2001:20::/28, 2001:30::/28. */
private fun globallyReachableIn2001(g: IntArray): Boolean = when (g[1]) {
    1 -> g.slice(2..6).all { it == 0 } && g[7] in 1..3
    3 -> true
    4 -> g[2] == 0x0112
    in 0x0020..0x003f -> true
    else -> false
}

/** A global unicast address (2000::/3) outside the special-purpose blocks the registry marks False inside it. */
private fun globallyReachableIpv6(groups: IntArray): Boolean = when {
    (groups[0] and 0xe000) != 0x2000 -> false
    groups[0] == 0x2001 && reservedIn2001(groups) -> false
    groups[0] == 0x3fff && (groups[1] and 0xf000) == 0 -> false // 3fff::/20
    groups[0] == 0x2002 -> false
    else -> true
}

/** The IPv4 address a NAT64 (64:ff9b::/96) address carries, as text; null for any other. IPv4-mapped (::ffff:0:0/96) is not one: it is refused whole. */
private fun embeddedIpv4(g: IntArray): String? {
    val tail = "${g[6] shr 8}.${g[6] and 255}.${g[7] shr 8}.${g[7] and 255}"
    val nat64 = g[0] == 0x64 && g[1] == 0xff9b && g.slice(2..5).all { it == 0 }
    return if (nat64) tail else null
}

/**
 * The IPv4 blocks the IANA registry marks not globally reachable (or, for 192.88.99.0/24 and the multicast and reserved space, that
 * nothing is hosted in), kept here whole and not left to the plugin network's list (sections 9.27 and 9.28): each is (first address,
 * prefix length). 192.0.0.0/24 is in it, with [GLOBAL_IN_PROTOCOL_BLOCK] as the two addresses inside it that the registry marks True.
 */
internal val NON_GLOBAL_IPV4: List<Pair<String, Int>> = listOf(
    "0.0.0.0" to 8, "10.0.0.0" to 8, "100.64.0.0" to 10, "127.0.0.0" to 8, "169.254.0.0" to 16, "172.16.0.0" to 12,
    "192.0.0.0" to 24, "192.0.2.0" to 24, "192.88.99.0" to 24, "192.168.0.0" to 16,
    "198.18.0.0" to 15, "198.51.100.0" to 24, "203.0.113.0" to 24, "224.0.0.0" to 4, "240.0.0.0" to 4,
    "255.255.255.255" to 32,
)

/** The addresses of 192.0.0.0/24 that the registry marks globally reachable: 192.0.0.9 (PCP anycast) and 192.0.0.10 (TURN anycast). */
private val GLOBAL_IN_PROTOCOL_BLOCK = setOf("192.0.0.9", "192.0.0.10")

private fun ipv4Value(text: String): Long? {
    val parts = text.split('.')
    val octets = parts.mapNotNull { part -> part.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }?.toIntOrNull()?.takeIf { it in 0..255 } }
    return if (parts.size == 4 && octets.size == 4) octets.fold(0L) { acc, octet -> acc * 256 + octet } else null
}

/** True when [text] is a dotted IPv4 address outside every block of [NON_GLOBAL_IPV4]; anything that is not one is false. */
private fun globallyReachableIpv4(text: String): Boolean {
    val value = ipv4Value(text) ?: return false
    return text in GLOBAL_IN_PROTOCOL_BLOCK || NON_GLOBAL_IPV4.none { (base, prefix) ->
        val mask = if (prefix == 0) 0L else (0xffffffffL shl (32 - prefix)) and 0xffffffffL
        (value and mask) == (ipv4Value(base) ?: 0L)
    }
}
