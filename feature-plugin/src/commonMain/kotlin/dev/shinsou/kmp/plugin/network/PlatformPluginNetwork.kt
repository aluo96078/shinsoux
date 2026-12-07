package dev.shinsou.kmp.plugin.network

/** Platform DNS used by both repository and untrusted plugin egress admission. */
internal expect fun createPlatformPluginHostResolver(): PluginHostResolver

/**
 * DNS for the sync's check of where a repository name points (docs/architecture/0017 section 9.20): every A and AAAA answer, with
 * nothing filtered out for this device's own connectivity, and a failure (rather than a shorter list) when an answer cannot be
 * read as an address, so that the caller never judges a name by only the part of its answers it could read. The plugin
 * network keeps [createPlatformPluginHostResolver].
 */
internal expect fun createPlatformSyncHostResolver(): PluginHostResolver

/**
 * Returns a transport which preserves the URL hostname for TLS while restricting connections to
 * the supplied [PluginHostResolution]. Platforms without such an API return null and fail closed.
 */
internal expect fun createPlatformPinnedPluginHttpTransport(): PluginHttpTransport?
