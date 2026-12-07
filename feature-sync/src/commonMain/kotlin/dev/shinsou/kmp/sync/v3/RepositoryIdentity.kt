package dev.shinsou.kmp.sync.v3

/**
 * The identity of a repository under every way its URL may be written, when the composition does not give the trust key: the
 * scheme and host in lower case, no query, fragment, index file name or trailing slash. Two spellings with the same identity
 * are one repository.
 */
internal fun defaultRepositoryIdentity(url: String): String? {
    val trimmed = url.trim().substringBefore('?').substringBefore('#').trimEnd('/')
    val withoutIndex = trimmed.substringBeforeLast('/').takeIf { trimmed.substringAfterLast('/') in INDEX_FILES } ?: trimmed
    val scheme = withoutIndex.substringBefore("://", "")
    if (scheme.isEmpty()) return null
    val rest = withoutIndex.substringAfter("://")
    val host = rest.substringBefore('/').lowercase()
    return scheme.lowercase() + "://" + host + rest.substring(rest.substringBefore('/').length).trimEnd('/')
}

private val INDEX_FILES = setOf("index.json", "index.min.json", "repo.json")
