package dev.shinsou.kmp.local

internal val LOCAL_IMAGE_EXTENSIONS: Set<String> = setOf(
    "jpg",
    "jpeg",
    "png",
    "webp",
    "gif",
    "avif",
    "heic",
    "bmp",
)

// EPUB is ZIP-based. Matching the Swift source, its image payload is handled like a comic archive.
/** Comic archives only. EPUB is parsed into the typed publication graph, never as image ZIP. */
internal val LOCAL_ARCHIVE_EXTENSIONS: Set<String> = setOf("zip", "cbz")

/** A ZIP: a comic (pictures) or a collection of books; see [classifyZip]. Picked with random access, since it can be as large as its books. */
internal const val LOCAL_ZIP_EXTENSION: String = "zip"

internal fun fileExtension(name: String): String = name.substringAfterLast('.', "").lowercase()

internal fun isSupportedLocalImage(name: String): Boolean = fileExtension(name) in LOCAL_IMAGE_EXTENSIONS

internal fun isSafeArchiveEntryName(name: String): Boolean {
    if (name.isBlank() || '\u0000' in name) return false
    val normalized = name.replace('\\', '/')
    if (normalized.startsWith('/') || WINDOWS_DRIVE_PATH.containsMatchIn(normalized)) return false
    val withoutDirectoryMarker = normalized.trimEnd('/')
    if (withoutDirectoryMarker.isBlank()) return false
    return withoutDirectoryMarker.split('/').none { it.isBlank() || it == "." || it == ".." }
}

internal val naturalPathComparator: Comparator<String> = Comparator(::compareNaturalPaths)

internal fun naturalSortedPaths(paths: List<String>): List<String> = paths.sortedWith(naturalPathComparator)

internal fun deriveLocalTitle(names: List<String>): String {
    val stems = naturalSortedPaths(names).map { it.substringBeforeLast('.', it).substringAfterLast('/') }
    if (stems.isEmpty()) return "Local Manga"
    if (stems.size == 1) return stems.single().trim().ifBlank { "Local Manga" }.take(MAX_TITLE_LENGTH)
    var prefix = stems.first()
    stems.drop(1).forEach { value ->
        val limit = minOf(prefix.length, value.length)
        var matching = 0
        while (matching < limit && prefix[matching].lowercaseChar() == value[matching].lowercaseChar()) matching++
        prefix = prefix.take(matching)
    }
    val cleaned = prefix.trim().trimEnd { it.isDigit() || it == '-' || it == '_' || it == '.' || it.isWhitespace() }
    return cleaned.takeUnless { it.isBlank() || it.equals("page", true) || it.equals("image", true) }
        ?.take(MAX_TITLE_LENGTH)
        ?: "Local Manga"
}

private fun compareNaturalPaths(left: String, right: String): Int {
    var leftIndex = 0
    var rightIndex = 0
    while (leftIndex < left.length && rightIndex < right.length) {
        val leftChar = left[leftIndex]
        val rightChar = right[rightIndex]
        if (leftChar.isDigit() && rightChar.isDigit()) {
            val leftStart = leftIndex
            val rightStart = rightIndex
            while (leftIndex < left.length && left[leftIndex].isDigit()) leftIndex++
            while (rightIndex < right.length && right[rightIndex].isDigit()) rightIndex++
            val leftDigits = left.substring(leftStart, leftIndex)
            val rightDigits = right.substring(rightStart, rightIndex)
            val leftNumber = leftDigits.trimStart('0').ifEmpty { "0" }
            val rightNumber = rightDigits.trimStart('0').ifEmpty { "0" }
            if (leftNumber.length != rightNumber.length) return leftNumber.length.compareTo(rightNumber.length)
            val numberComparison = leftNumber.compareTo(rightNumber)
            if (numberComparison != 0) return numberComparison
            if (leftDigits.length != rightDigits.length) return leftDigits.length.compareTo(rightDigits.length)
        } else {
            val characterComparison = leftChar.lowercaseChar().compareTo(rightChar.lowercaseChar())
            if (characterComparison != 0) return characterComparison
            leftIndex++
            rightIndex++
        }
    }
    if (leftIndex != left.length || rightIndex != right.length) {
        return (left.length - leftIndex).compareTo(right.length - rightIndex)
    }
    return left.compareTo(right)
}

private val WINDOWS_DRIVE_PATH = Regex("^[A-Za-z]:/")
internal const val MAX_ARCHIVE_ENTRIES = 10_000
private const val MAX_TITLE_LENGTH = 200
