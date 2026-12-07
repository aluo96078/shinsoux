package dev.shinsou.kmp.ui

import dev.shinsou.kmp.content.acquisition.EpubAcquisitionException
import dev.shinsou.kmp.content.acquisition.TextSplitTooLargeException
import dev.shinsou.kmp.content.blob.ContentBlobStoreException
import dev.shinsou.kmp.contract.ImportedDocumentReadException
import dev.shinsou.kmp.contract.ImportedDocumentReadKind
import dev.shinsou.kmp.contract.ImportedDocumentTooLargeException
import dev.shinsou.kmp.contract.InsufficientStorageException
import dev.shinsou.kmp.local.LocalContentImportException
import dev.shinsou.kmp.local.LocalContentUnavailableException
import dev.shinsou.kmp.local.LocalEpubDocumentTooLargeException
import dev.shinsou.kmp.local.LocalImportFailureReason
import dev.shinsou.kmp.ui.i18n.ShinsouStrings
import dev.shinsou.kmp.ui.i18n.StringKey
import dev.shinsou.kmp.ui.i18n.text
import dev.shinsou.kmp.ui.work.formatWorkBytes

/*
 * The messages of a failed import or maintenance, in the user's language (docs/architecture/0011 stage S8). The content layers throw
 * exceptions whose own text is English and may quote the user's files; what a screen shows is chosen here, from the exception's type
 * and its reason code (LocalContentImportException.reason), with the numbers the exception carries (sizes, limits, free space).
 */

private const val MAX_CAUSE_DEPTH: Int = 12
private const val MAX_QUOTED_DETAIL_CHARS: Int = 200

/** What a failed import or maintenance says in [strings]; null for a failure that is not about local content. */
internal fun localWorkFailureText(failure: Throwable, strings: ShinsouStrings): String? {
    val chain = generateSequence(failure) { it.cause }.take(MAX_CAUSE_DEPTH).toList()
    return structuredFailureText(chain, strings)
        ?: chain.filterIsInstance<LocalContentImportException>().firstOrNull()?.let { failed -> importFailureText(failed, strings) }
        ?: strings.text(StringKey.IMPORT_ERROR_OUT_OF_MEMORY).takeIf { chain.any { error -> error is OutOfMemoryError } }
}

/** An import that failed with a reason code: the reason's message, or a message of our own that has a translation, or its detail under a localized lead. */
private fun importFailureText(import: LocalContentImportException, strings: ShinsouStrings): String =
    reasonText(import.reason, strings)
        ?: strings.fixedFailureText(import.message)
        ?: strings.text(StringKey.WORK_ERROR_GENERIC, import.message.orEmpty().take(MAX_QUOTED_DETAIL_CHARS))

/** The failures whose exception holds the numbers a message wants; the first one in the chain that has a message. */
private fun structuredFailureText(chain: List<Throwable>, strings: ShinsouStrings): String? = chain.firstNotNullOfOrNull { error ->
    sizedFailureText(error, strings) ?: limitFailureText(error, strings)
}

/** The failures about a file, its room or the pieces of a book it names. */
private fun sizedFailureText(error: Throwable, strings: ShinsouStrings): String? =
    when (error) {
        is InsufficientStorageException -> error.documentName?.let { name ->
            strings.text(StringKey.IMPORT_ERROR_NO_SPACE, name, formatWorkBytes(error.requiredBytes), formatWorkBytes(error.availableBytes))
        } ?: strings.text(StringKey.IMPORT_ERROR_NO_SPACE_GENERIC, formatWorkBytes(error.requiredBytes), formatWorkBytes(error.availableBytes))
        is ImportedDocumentTooLargeException -> {
            val size = error.byteSize
            if (error.documentName != null && size != null) {
                strings.text(StringKey.IMPORT_ERROR_FILE_TOO_LARGE, error.documentName, formatWorkBytes(size), formatWorkBytes(error.limitBytes))
            } else {
                strings.text(StringKey.IMPORT_ERROR_BATCH_TOO_LARGE, formatWorkBytes(error.limitBytes))
            }
        }
        is ImportedDocumentReadException -> readFailureText(error, strings)
        is ContentBlobStoreException.ReadBoundExceeded -> strings.text(StringKey.READER_CONTENT_TOO_LARGE)
        is LocalContentUnavailableException -> strings.fixedFailureText(error.message) ?: strings.text(StringKey.READER_LOCAL_UNAVAILABLE)
        else -> null
    }

/** The failures about a limit of a book: a page or paragraph or part over what may be, a split too large to store. */
private fun limitFailureText(error: Throwable, strings: ShinsouStrings): String? =
    when (error) {
        is LocalEpubDocumentTooLargeException -> strings.text(
            if (error.richTextBlocked) StringKey.IMPORT_ERROR_DOCUMENT_TOO_LARGE_NO_RICH else StringKey.IMPORT_ERROR_DOCUMENT_TOO_LARGE,
            error.documentName,
            error.href,
            formatWorkBytes(error.byteSize),
            formatWorkBytes(error.maximumBytes),
        )
        is EpubAcquisitionException.LineTooLong -> strings.text(StringKey.IMPORT_ERROR_LINE_TOO_LONG, error.href, error.chars, error.maximumChars)
        is EpubAcquisitionException.XmlPartTooLarge ->
            strings.text(StringKey.IMPORT_ERROR_XML_PART_TOO_LARGE, error.path, formatWorkBytes(error.byteSize), formatWorkBytes(error.maximumBytes))
        is TextSplitTooLargeException -> strings.text(StringKey.SPLIT_TOO_LARGE, error.estimatedJsonChars, error.maximumJsonChars)
        else -> null
    }

/** What a failed read of a picked document says, by its [ImportedDocumentReadException.kind]; null for one nothing is known of. */
private fun readFailureText(error: ImportedDocumentReadException, strings: ShinsouStrings): String? {
    val name = error.documentName
    return when (error.kind) {
        ImportedDocumentReadKind.UNREADABLE -> name?.let { strings.text(StringKey.IMPORT_ERROR_READ, it) } ?: strings.text(StringKey.IMPORT_ERROR_READ_UNNAMED)
        ImportedDocumentReadKind.CANNOT_OPEN -> strings.text(StringKey.IMPORT_ERROR_OPEN, name.orEmpty())
        ImportedDocumentReadKind.CHANGED ->
            name?.let { strings.text(StringKey.IMPORT_ERROR_CHANGED, it) } ?: strings.text(StringKey.IMPORT_ERROR_CHANGED_UNNAMED)
        ImportedDocumentReadKind.SIZE_UNKNOWN -> strings.text(StringKey.IMPORT_ERROR_SIZE_UNKNOWN, name.orEmpty())
        ImportedDocumentReadKind.NOT_A_FILE -> strings.text(StringKey.IMPORT_ERROR_NOT_A_FILE, name.orEmpty())
        ImportedDocumentReadKind.TOO_LARGE_FOR_MEMORY -> strings.text(StringKey.IMPORT_ERROR_TOO_LARGE_MEMORY, name.orEmpty())
        ImportedDocumentReadKind.INVALID_PROVIDER -> strings.text(StringKey.IMPORT_ERROR_PROVIDER)
        ImportedDocumentReadKind.OTHER -> null
    }
}

/** The message of a reason code that names nothing in particular; null for [LocalImportFailureReason.UNKNOWN]. */
private fun reasonText(reason: LocalImportFailureReason, strings: ShinsouStrings): String? = when (reason) {
    LocalImportFailureReason.OUT_OF_MEMORY -> strings.text(StringKey.IMPORT_ERROR_OUT_OF_MEMORY)
    LocalImportFailureReason.FILE_TOO_LARGE -> strings.text(StringKey.IMPORT_ERROR_LIMIT)
    LocalImportFailureReason.INVALID_FORMAT -> strings.text(StringKey.IMPORT_ERROR_INVALID)
    LocalImportFailureReason.INSUFFICIENT_STORAGE -> strings.text(StringKey.IMPORT_ERROR_NO_SPACE_ANY)
    LocalImportFailureReason.ARCHIVE_NO_SUPPORTED_CONTENT -> strings.text(StringKey.IMPORT_ERROR_ARCHIVE_EMPTY)
    LocalImportFailureReason.ARCHIVE_ENTRY_UNSUPPORTED -> strings.text(StringKey.IMPORT_ERROR_ARCHIVE_ENTRY)
    LocalImportFailureReason.ARCHIVE_ENTRY_SYMLINK -> strings.text(StringKey.IMPORT_ERROR_ARCHIVE_SYMLINK)
    LocalImportFailureReason.ARCHIVE_ENTRY_DUPLICATE -> strings.text(StringKey.IMPORT_ERROR_ARCHIVE_DUPLICATE)
    LocalImportFailureReason.ARCHIVE_ENTRY_CORRUPT -> strings.text(StringKey.IMPORT_ERROR_ARCHIVE_CORRUPT)
    LocalImportFailureReason.HELD_BODY_MISSING -> strings.text(StringKey.IMPORT_ERROR_HELD_BODY_MISSING)
    LocalImportFailureReason.HELD_PLAN_CHANGED -> strings.text(StringKey.IMPORT_ERROR_HELD_PLAN_CHANGED)
    LocalImportFailureReason.UNKNOWN -> null
}

/** A message of our own whose text has a name or an extension in it: its pattern, and the key it is told by (the groups fill {0}, {1}). */
private val NAMED_FAILURES: List<Pair<Regex, StringKey>> = listOf(
    Regex("""^Unsupported local file type: (.+)$""", RegexOption.DOT_MATCHES_ALL) to StringKey.IMPORT_ERROR_UNSUPPORTED_TYPE,
    Regex("""^Unsupported local image type: (.+)$""") to StringKey.IMPORT_ERROR_IMAGE_TYPE,
    Regex("""^Image is empty: (.+)$""") to StringKey.IMPORT_ERROR_IMAGE_EMPTY,
    Regex("""^The chapter split chosen for “(.+)” is not valid\.$""") to StringKey.IMPORT_ERROR_SPLIT_INVALID_NAMED,
)

/** A message of our own that wraps a failure of one title: "Unable to import … “title”: detail", told with the title and the detail. */
private val WRAPPED_FAILURE = Regex("""^Unable to (?:import|save) [^“]*“(.+?)”[.:]?\s*(.*)$""", RegexOption.DOT_MATCHES_ALL)

/** The translation of a message of our own that has no numbers; one with a name in it is told with the name. Null for any other text. */
private fun ShinsouStrings.fixedFailureText(message: String?): String? =
    message?.let { named(it) ?: wrapped(it) ?: fixedFailureTextOf(it) }

private fun ShinsouStrings.named(message: String): String? = NAMED_FAILURES.firstNotNullOfOrNull { (pattern, key) ->
    pattern.matchEntire(message)?.let { match -> text(key, match.groupValues.getOrNull(1)) }
}

private fun ShinsouStrings.wrapped(message: String): String? = WRAPPED_FAILURE.matchEntire(message)?.let { match ->
    text(StringKey.IMPORT_ERROR_UNABLE_TO, match.groupValues[1], match.groupValues[2].take(MAX_QUOTED_DETAIL_CHARS))
}

private fun ShinsouStrings.fixedFailureTextOf(message: String): String? = when (message) {
    "The chapter split is not valid.",
    "The chapter split is not valid for this book.",
    "The chapter split is not valid for this text.",
    -> text(StringKey.IMPORT_ERROR_SPLIT_INVALID)
    "The library was restored during the import. Import the files again." -> text(StringKey.IMPORT_ERROR_LIBRARY_RESTORED)
    "No supported local content was selected." -> text(StringKey.IMPORT_ERROR_NOTHING_SUPPORTED)
    "The EPUB in the library can not be read as a text." -> text(StringKey.IMPORT_ERROR_EPUB_NOT_TEXT)
    "The text of this EPUB in the library can not be upgraded." -> text(StringKey.IMPORT_ERROR_TEXT_NOT_UPGRADABLE)
    "No chapter split of this text fits the content store." -> text(StringKey.IMPORT_ERROR_NO_SPLIT_FITS)
    "TXT/EPUB import requires the shared content database on this platform." -> text(StringKey.IMPORT_ERROR_NEEDS_DATABASE)
    "ZIP/CBZ import is unavailable on this platform." -> text(StringKey.IMPORT_ERROR_ARCHIVE_UNAVAILABLE)
    "The chapter split was asked about too many times." -> text(StringKey.IMPORT_ERROR_SPLIT_ASKED_TOO_OFTEN)
    "This text is too large for this action." -> text(StringKey.IMPORT_ERROR_TEXT_TOO_LARGE_FOR_ACTION)
    "The stored chapters do not match their split." -> text(StringKey.IMPORT_ERROR_STORED_MISMATCH)
    else -> null
}
