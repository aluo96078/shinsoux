package dev.shinsou.kmp.reader

/**
 * The WKContentRuleList (iOS) that blocks every request of an EPUB page to the network or the
 * device's files. Only the private publication scheme is served.
 *
 * WebKit compiles `url-filter` with its own small regular-expression dialect: characters, `.`, `[...]`,
 * `*`, `+`, `?`, `^` and `$`, and no alternation or grouping. A rule written as `^(https?|file):.*` is
 * refused ("Compiling failed"), which kept every EPUB from opening on iOS: one rule per scheme.
 */
internal val EPUB_EXTERNAL_NETWORK_BLOCK_SCHEMES: List<String> =
    listOf("^https?:", "^wss?:", "^ftps?:", "^file:", "^filesystem:", "^blob:")

internal val EPUB_EXTERNAL_NETWORK_BLOCK_RULES: String =
    EPUB_EXTERNAL_NETWORK_BLOCK_SCHEMES.joinToString(prefix = "[", postfix = "]", separator = ",") { filter ->
        "{\"trigger\":{\"url-filter\":\"$filter\",\"url-filter-is-case-sensitive\":false},\"action\":{\"type\":\"block\"}}"
    }
