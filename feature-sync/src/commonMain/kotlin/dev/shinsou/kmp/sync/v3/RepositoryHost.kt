package dev.shinsou.kmp.sync.v3

/**
 * Whether the host of a repository URL names a machine on the user's own network (docs/architecture/0017 section 9.16):
 * such a repository is pinned to a publisher like any other, but its address says nothing outside the device that
 * reached it, so it never goes to the account. Judged by the written host alone, never by resolving it: an address
 * is read as a number (IPv4, IPv6 with its brackets, a trailing dot, any case), a name by its suffix or by having no dot.
 */
internal fun isLocalRepositoryHost(url: String): Boolean {
    val host = repositoryHostOf(url) ?: return true
    return when {
        // An internationalised name is judged by what it is punycoded to, which is not worked out here: not trusted.
        host.any { it.code > ASCII_MAX } -> true
        host.startsWith("[") -> host.removePrefix("[").removeSuffix("]").let { ipv6Bytes(it)?.let(::isLocalIpv6) ?: true }
        host.all { it.isDigit() || it == '.' } -> ipv4Bytes(host)?.let(::isLocalIpv4) ?: true
        else -> isLocalName(host)
    }
}

/** The host of [url] in lower case, without port, user info, or a trailing dot; IPv6 keeps its brackets. Null when there is none. */
internal fun repositoryHostOf(url: String): String? {
    val authority = url.substringAfter("://", "").substringBefore('/').substringBefore('?').substringBefore('#')
    val hostAndPort = authority.substringAfterLast('@')
    val host = if (hostAndPort.startsWith("[")) hostAndPort.substringBefore(']') + "]" else hostAndPort.substringBefore(':')
    return host.lowercase().removeSuffix(".").takeIf { it.isNotEmpty() && it != "[" && it != "]" }
}

private const val ASCII_MAX = 127

private val LOCAL_SUFFIXES = listOf(".localhost", ".local", ".lan", ".internal", ".home.arpa")

private fun isLocalName(host: String): Boolean {
    val lastLabel = host.substringAfterLast('.')
    return '.' !in host || host == "localhost" || host == "home.arpa" ||
        LOCAL_SUFFIXES.any { host.endsWith(it) } ||
        // A host that ends in digits or in 0x... is a legacy spelling of an address (2130706433, 0x7f.1): not a name to trust.
        lastLabel.all { it.isDigit() } || lastLabel.startsWith("0x")
}

private fun ipv4Bytes(text: String): IntArray? {
    // Only the plain spelling is an address here: no leading zero (inet_aton reads 012 as octal 10), four decimal parts.
    val numbers = text.split('.').map { if (it.length in 1..3 && (it == "0" || !it.startsWith("0"))) it.toIntOrNull() else null }.filterNotNull()
    return numbers.takeIf { it.size == 4 && text.count { c -> c == '.' } == 3 && it.all { n -> n in 0..255 } }?.toIntArray()
}

private fun isLocalIpv4(b: IntArray): Boolean =
    b[0] == 0 || b[0] == 10 || b[0] == 127 ||
        (b[0] == 169 && b[1] == 254) ||
        (b[0] == 172 && b[1] in 16..31) ||
        (b[0] == 192 && b[1] == 168)

/** The eight 16-bit groups of an IPv6 address, or null when [text] is not one (a zone id is not accepted). */
internal fun ipv6Bytes(text: String): IntArray? =
    if ('%' in text || text.count { it == ':' } < 2) null else withoutEmbeddedIpv4(text)?.let(::expandIpv6)

/** [text] with a dotted IPv4 tail written as two hex groups; null when the tail is not an address. */
private fun withoutEmbeddedIpv4(text: String): String? {
    if ('.' !in text) return text
    val v4 = ipv4Bytes(text.substringAfterLast(':'))
    return v4?.let { text.substringBeforeLast(':') + ":" + (it[0] * 256 + it[1]).toString(16) + ":" + (it[2] * 256 + it[3]).toString(16) }
}

private fun expandIpv6(plain: String): IntArray? {
    val halves = plain.split("::")
    val head = ipv6Groups(halves[0])
    val back = if (halves.size == 2) ipv6Groups(halves[1]) else emptyList()
    val filled = if (head == null || back == null || halves.size > 2) null else if (halves.size == 2) head + List(maxOf(0, 8 - head.size - back.size)) { 0 } + back else head
    return filled?.takeIf { it.size == 8 }?.toIntArray()
}

private fun ipv6Groups(part: String): List<Int>? {
    val groups = if (part.isEmpty()) emptyList() else part.split(':').map { g -> if (g.length in 1..4) g.toIntOrNull(16) else null }
    return groups.takeIf { list -> list.all { it != null } }?.filterNotNull()
}

private fun isLocalIpv6(g: IntArray): Boolean {
    val mappedV4 = g.take(5).all { it == 0 } && g[5] == 0xffff
    return when {
        g.all { it == 0 } || (g.take(7).all { it == 0 } && g[7] == 1) -> true // :: and ::1
        mappedV4 -> isLocalIpv4(intArrayOf(g[6] shr 8, g[6] and 255, g[7] shr 8, g[7] and 255))
        (g[0] and 0xfe00) == 0xfc00 -> true // fc00::/7
        (g[0] and 0xffc0) == 0xfe80 -> true // fe80::/10
        else -> false
    }
}

/**
 * The IPv4 address a NAT64 answer (64:ff9b::/96, the well-known prefix a carrier's translator gives an IPv4 host in an IPv6-only
 * network) carries, as dotted text; null for any other address. Such an answer is as public as the address in it.
 */
internal fun nat64EmbeddedIpv4(answer: String): String? {
    val groups = ipv6Bytes(answer.trim().trim('[', ']').lowercase()) ?: return null
    val inPrefix = groups[0] == 0x64 && groups[1] == 0xff9b && groups.slice(2..5).all { it == 0 }
    return if (inPrefix) "${groups[6] shr 8}.${groups[6] and 255}.${groups[7] shr 8}.${groups[7] and 255}" else null
}
