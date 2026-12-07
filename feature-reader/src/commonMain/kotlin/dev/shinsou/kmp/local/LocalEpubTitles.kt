package dev.shinsou.kmp.local

/**
 * Which `dc:title` of an EPUB says nothing about the book (docs/architecture/0009 section 6). Converters
 * such as calibre write a hash, a UUID or "Unknown" there when the source file had no title; the
 * book is then shown under the name of the imported file instead.
 *
 * The title is display text only: a publication's identity comes from the import id (the digest of the file),
 * so choosing another title never changes which book a file is, nor its chapters' identities.
 */
internal object LocalEpubTitles {
    private val HEX_DIGEST_LENGTHS = setOf(32, 40, 64)
    private val UUID_SHAPE = Regex("(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    private val PLACEHOLDER_WORDS = setOf("unknown", "untitled", "no title", "notitle", "none", "null", "未知", "無標題", "无标题", "未命名")

    /** The title to show: the package's own unless it is a placeholder, then [fallback] (the file's name). */
    fun displayTitle(packageTitle: String?, identifier: String?, fallback: String): String =
        packageTitle?.trim()?.takeUnless { isPlaceholder(it, identifier) } ?: fallback

    fun isPlaceholder(title: String, identifier: String?): Boolean {
        val value = title.trim()
        val id = identifier?.trim().orEmpty()
        return value.isEmpty() || value.lowercase() in PLACEHOLDER_WORDS || isHexDigest(value) || isUuid(value) ||
            (id.isNotEmpty() && stripIdentifierScheme(value).equals(stripIdentifierScheme(id), ignoreCase = true))
    }

    private fun isHexDigest(value: String): Boolean =
        value.length in HEX_DIGEST_LENGTHS && value.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }

    private fun isUuid(value: String): Boolean =
        UUID_SHAPE.matches(stripIdentifierScheme(value).removeSurrounding("{", "}"))

    private fun stripIdentifierScheme(value: String): String {
        val lower = value.lowercase()
        return listOf("urn:uuid:", "uuid:").firstOrNull(lower::startsWith)?.let { value.substring(it.length) } ?: value
    }
}
