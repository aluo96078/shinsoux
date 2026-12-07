package dev.shinsou.kmp.local

import dev.shinsou.kmp.content.acquisition.EpubArchiveLimits
import dev.shinsou.kmp.content.acquisition.ZipBookArchive
import dev.shinsou.kmp.content.acquisition.ZipBookEntry
import dev.shinsou.kmp.content.acquisition.ZipBookEntryProblem
import dev.shinsou.kmp.content.blob.ImportScratchDirectory
import dev.shinsou.kmp.content.blob.ImportScratchSession
import dev.shinsou.kmp.contract.ImportedDocument
import dev.shinsou.kmp.contract.ImportedDocumentSource
import dev.shinsou.kmp.contract.LocalImportSkipReason
import dev.shinsou.kmp.contract.ZipNameEncoding
import dev.shinsou.kmp.contract.requireStorageForImport
import dev.shinsou.kmp.files.availableBytes
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import okio.FileHandle
import okio.FileSystem
import okio.Path
import okio.buffer

/*
 * A ZIP with books in it (docs/architecture/0011 section 8). Which kind of archive a ZIP is, which of its entries are books, and how a
 * book is taken out of it: one entry at a time, expanded straight into a scratch file of the import (never the whole archive, never a
 * whole entry in memory), and handed to the import of a TXT or EPUB as the random-access document it already takes.
 */

/** The limits of the archive itself: [MAX_ARCHIVE_ENTRIES] entries as a comic archive has, the central directory, size and ratio limits of an archive reader. */
internal val LOCAL_ZIP_LIMITS: EpubArchiveLimits = EpubArchiveLimits(maximumEntries = MAX_ARCHIVE_ENTRIES)

/**
 * A TXT of at most this many bytes next to the pictures of a comic archive is a note (a readme, a credit page, a translator's word), not a book:
 * see [classifyZip]. 64 KiB is some thirty thousand characters of Chinese text.
 */
internal const val ZIP_NOTE_TEXT_MAX_BYTES: Long = 64L * 1024L

/** The fewest loose pictures that make a comic of an archive that also holds notes ([classifyZip]). */
internal const val ZIP_COMIC_MIN_PAGES: Int = 3

/** A note of a comic archive of at most this many bytes (a credit line, a link) is let go without a word; a longer one is told to the user as skipped ([classifyZip]). */
internal const val ZIP_NOTE_QUIET_MAX_BYTES: Long = 2L * 1024L

/** What one entry of a ZIP is, for [classifyZip]. */
internal enum class ZipEntryKind { BOOK_TEXT, BOOK_EPUB, PICTURE, NESTED_ARCHIVE, UNSUPPORTED, IGNORED }

private val ARCHIVE_EXTENSIONS: Set<String> = setOf("7z", "rar", "tar", "gz", "tgz", "bz2", "xz", "zst")
private val NESTED_ZIP_EXTENSIONS: Set<String> = setOf("zip", "cbz")

/** Book formats and documents the library does not import: an entry of one is reported as skipped, where any other file of no interest is not. */
private val UNSUPPORTED_BOOK_EXTENSIONS: Set<String> =
    setOf("doc", "docx", "pdf", "mobi", "azw", "azw3", "fb2", "rtf", "odt", "djvu", "lit", "cbr", "cb7", "cbt")
private val JUNK_FILE_NAMES: Set<String> = setOf("desktop.ini", "thumbs.db", "ehthumbs.db", "ehthumbs_vista.db")

/** Whether [entry] is junk or noise: an unsafe name, an empty file, a hidden file or folder, `__MACOSX`, `desktop.ini`, `Thumbs.db`, an Office lock file. */
private fun isJunk(entry: ZipBookEntry): Boolean {
    val segments = entry.path.split('/')
    val name = segments.last()
    return entry.problem == ZipBookEntryProblem.UNSAFE_PATH || entry.byteSize <= 0L || !isSafeArchiveEntryName(entry.path) ||
        segments.any { it.startsWith('.') || it == "__MACOSX" } || name.lowercase() in JUNK_FILE_NAMES || name.startsWith("~$")
}

private val KIND_BY_EXTENSION: Map<String, ZipEntryKind> = buildMap {
    put(LOCAL_TEXT_EXTENSION, ZipEntryKind.BOOK_TEXT)
    put(LOCAL_EPUB_EXTENSION, ZipEntryKind.BOOK_EPUB)
    LOCAL_IMAGE_EXTENSIONS.forEach { put(it, ZipEntryKind.PICTURE) }
    NESTED_ZIP_EXTENSIONS.forEach { put(it, ZipEntryKind.NESTED_ARCHIVE) }
    (ARCHIVE_EXTENSIONS + UNSUPPORTED_BOOK_EXTENSIONS).forEach { put(it, ZipEntryKind.UNSUPPORTED) }
}

/**
 * What [entry] is: junk and noise ([ZipEntryKind.IGNORED]: see [isJunk], and any file of a kind nothing is said about), a TXT or EPUB book, a
 * picture, a nested archive, or a book format or archive this app does not take ([ZipEntryKind.UNSUPPORTED], which the summary of the import lists).
 */
internal fun zipEntryKind(entry: ZipBookEntry): ZipEntryKind =
    if (isJunk(entry)) ZipEntryKind.IGNORED else KIND_BY_EXTENSION[fileExtension(entry.path)] ?: ZipEntryKind.IGNORED

/**
 * Whether the TXT [entry] is named as a readme: its whole name (without the extension, case, spaces and punctuation, and a number at the end) is one of
 * [README_STEMS] (`readme.txt`, `Read Me 2.txt`, `說明.txt`, `使用说明`, `info`, `nfo`, `license`, `版權`...). These come with a comic or a collection and are not part of
 * it, and only they are let go of quietly when they are short ([ZIP_NOTE_QUIET_MAX_BYTES]). A name that only has such a word in it (`愛的說明書.txt`) is a title, so it
 * is told to the user as skipped like any other TXT next to the pictures of a comic ([classifyZip]): a short story is never lost without a word.
 */
internal fun isReadmeName(entry: ZipBookEntry): Boolean {
    val stem = entry.fileName.substringBeforeLast('.').lowercase().filter { it.isLetterOrDigit() }.trimEnd { it.isDigit() }
    return stem in README_STEMS
}

/** What is left of a readme's name when what is not a letter or a digit is dropped, it is lower case and has no number at the end. */
private val README_STEMS: Set<String> = setOf(
    "readme", "readmefirst", "readme1st", "read", "info", "information", "nfo", "notes", "note", "license", "licence", "copying", "copyright", "credits",
    "credit", "authors", "about", "changelog", "notice", "disclaimer", "instructions", "manifest",
    "說明", "说明", "說明書", "说明书", "使用說明", "使用说明", "使用須知", "使用须知", "簡介", "简介", "介紹", "介绍", "必讀", "必读", "聲明", "声明", "版權", "版权",
    "版權聲明", "版权声明", "免責聲明", "免责声明", "公告", "備註", "备注", "須知", "须知",
    "説明", "はじめに", "お読みください", "説明書", "読んでね", "스캔정보", "설명",
)

/** An entry that is not imported but is told to the user, and why. */
internal class SkippedZipEntry(val entry: ZipBookEntry, val reason: LocalImportSkipReason)

/** What a ZIP is for an import: a comic, a collection of books, or nothing the library takes. */
internal sealed interface ZipContents {
    /** Pictures (a CBZ under another name): one comic of [pages], as a ZIP has always been imported; [skipped] are told to the user. */
    class Comic(val pages: List<ZipBookEntry>, val skipped: List<SkippedZipEntry>) : ZipContents

    /** Books: each of [books] is one title; [skipped] are told to the user. */
    class Books(val books: List<ZipBookEntry>, val skipped: List<SkippedZipEntry>) : ZipContents

    /** No book and no picture: the user is told the archive has nothing to import ([skipped] are what it has instead). */
    class Empty(val skipped: List<SkippedZipEntry>) : ZipContents
}

/**
 * Decides what an archive is. The rule: the TXT and EPUB files at any depth are the books; the archive is a comic, as a ZIP has always been,
 * when it has no book, or when it has no EPUB, at least [ZIP_COMIC_MIN_PAGES] pictures and no TXT over [ZIP_NOTE_TEXT_MAX_BYTES] (a comic with its
 * readme). Otherwise the pictures lying about next to the books (a cover, illustrations) are not imported. Everything of the junk kind is ignored.
 *
 * Nothing the user would look for is dropped without a word. In a comic, a TXT (the note) is listed as skipped ([LocalImportSkipReason.NOTE_TEXT]: the short
 * story that came with a few pictures can then be imported on its own) unless it has the name of a readme ([isReadmeName]) and is no longer than
 * [ZIP_NOTE_QUIET_MAX_BYTES]; so is a nested archive or
 * a file of an unsupported type, and so is a picture whose entry is at fault ([LocalImportSkipReason.INVALID_ENTRY]: a symbolic link, an entry that overlaps
 * another, a header that does not agree with the directory, a path the archive has twice). An entry of that kind among the books is that book's failure.
 */
internal fun classifyZip(entries: List<ZipBookEntry>): ZipContents {
    val kinds = entries.map { it to zipEntryKind(it) }
    val texts = kinds.filter { it.second == ZipEntryKind.BOOK_TEXT }.map { it.first }
    val epubs = kinds.filter { it.second == ZipEntryKind.BOOK_EPUB }.map { it.first }
    val pictures = kinds.filter { it.second == ZipEntryKind.PICTURE }.map { it.first }
    val pages = pictures.filter { it.problem == null }
    val skipped = kinds.mapNotNull { (entry, kind) ->
        when (kind) {
            ZipEntryKind.NESTED_ARCHIVE -> SkippedZipEntry(entry, LocalImportSkipReason.NESTED_ARCHIVE)
            ZipEntryKind.UNSUPPORTED -> SkippedZipEntry(entry, LocalImportSkipReason.UNSUPPORTED_TYPE)
            else -> null
        }
    }
    val books = (texts + epubs).sortedWith { left, right -> naturalPathComparator.compare(left.path, right.path) }
    fun comic(notes: List<ZipBookEntry>) = ZipContents.Comic(
        pages = pages.sortedWith { left, right -> naturalPathComparator.compare(left.path, right.path) },
        skipped = skipped + (pictures - pages.toSet()).map { SkippedZipEntry(it, LocalImportSkipReason.INVALID_ENTRY) } +
            // A readme of a few lines is let go quietly; anything else that is a text, whatever its size, is told.
            notes.filter { it.byteSize > ZIP_NOTE_QUIET_MAX_BYTES || !isReadmeName(it) }.map { SkippedZipEntry(it, LocalImportSkipReason.NOTE_TEXT) },
    )
    return when {
        books.isEmpty() && pictures.isNotEmpty() -> comic(emptyList())
        books.isEmpty() -> ZipContents.Empty(skipped)
        epubs.isEmpty() && pages.size >= ZIP_COMIC_MIN_PAGES && texts.all { it.byteSize <= ZIP_NOTE_TEXT_MAX_BYTES } -> comic(texts)
        else -> ZipContents.Books(books, skipped)
    }
}

/**
 * What a CBZ leaves out of its comic, to tell the user (the rule of a comic in [classifyZip], applied to every entry because a CBZ is a comic whatever else is
 * in it): a nested archive, a file of an unsupported type, an EPUB (an archive; it is not unpacked), a picture whose entry is at fault, and a TXT unless it is
 * a short readme ([isReadmeName] and at most [ZIP_NOTE_QUIET_MAX_BYTES]). Nothing is dropped without a word.
 */
internal fun cbzSkipped(entries: List<ZipBookEntry>): List<SkippedZipEntry> {
    val kinds = entries.map { it to zipEntryKind(it) }
    return kinds.mapNotNull { (entry, kind) ->
        when (kind) {
            ZipEntryKind.NESTED_ARCHIVE, ZipEntryKind.BOOK_EPUB -> SkippedZipEntry(entry, LocalImportSkipReason.NESTED_ARCHIVE)
            ZipEntryKind.UNSUPPORTED -> SkippedZipEntry(entry, LocalImportSkipReason.UNSUPPORTED_TYPE)
            ZipEntryKind.PICTURE -> entry.problem?.let { SkippedZipEntry(entry, LocalImportSkipReason.INVALID_ENTRY) }
            ZipEntryKind.BOOK_TEXT ->
                SkippedZipEntry(entry, LocalImportSkipReason.NOTE_TEXT).takeIf { entry.byteSize > ZIP_NOTE_QUIET_MAX_BYTES || !isReadmeName(entry) }
            else -> null
        }
    }
}

/** The pages of a CBZ, which is a comic whatever else is in it: its picture entries that are not at fault, in natural order of their names. */
internal fun comicPagesOf(entries: List<ZipBookEntry>): List<ZipBookEntry> =
    entries.filter { zipEntryKind(it) == ZipEntryKind.PICTURE && it.problem == null }
        .sortedWith { left, right -> naturalPathComparator.compare(left.path, right.path) }

/** Opens [document] as a ZIP within [LOCAL_ZIP_LIMITS], its names read as [nameEncoding]; its reads check [checkpoint]. */
internal fun openZipBooks(document: ImportedDocument, checkpoint: () -> Unit, nameEncoding: ZipNameEncoding = ZipNameEncoding.AUTO): ZipBookArchive =
    ZipBookArchive.open(document.asEpubArchiveSource(checkpoint), LOCAL_ZIP_LIMITS, nameEncoding)

/**
 * A book taken out of an archive: [document] is the entry, expanded into a file of the import's scratch directory, of the name the entry has
 * (so its title is the file's, as when the file itself is imported). [close] lets the file go.
 */
internal class UnpackedZipBook(val document: ImportedDocument, private val session: ImportScratchSession) {
    fun close() {
        document.close()
        session.close()
    }
}

/**
 * Expands [entry] of [zip] into a scratch file of [scratch], checking the room for it first, and opens it as a document. The entry is written a
 * slice at a time (an archive reader never holds more than a slice), checked against its size and CRC-32 at the end. A failure leaves nothing behind.
 */
internal fun unpackZipBook(zip: ZipBookArchive, entry: ZipBookEntry, scratch: ImportScratchDirectory, checkpoint: () -> Unit): UnpackedZipBook {
    entry.problem?.let { problem -> throw entryProblemFailure(entry, problem) }
    val limit = if (fileExtension(entry.path) == LOCAL_EPUB_EXTENSION) LOCAL_EPUB_MAX_BYTES else LOCAL_TEXT_MAX_BYTES
    if (entry.byteSize > limit) {
        throw LocalContentImportException("“${entry.fileName}” is over the size limit of a book.", reason = LocalImportFailureReason.FILE_TOO_LARGE)
    }
    requireStorageForImport(entry.fileName, entry.byteSize, availableBytes(scratch.path))
    val session = scratch.openSession()
    var unpacked: UnpackedZipBook? = null
    try {
        val path = session.newFile()
        val sink = session.fileSystem.sink(path).buffer()
        try {
            zip.expand(entry) { buffer, offset, count ->
                checkpoint()
                sink.write(buffer, offset, count)
            }
        } finally {
            sink.close()
        }
        unpacked = UnpackedZipBook(ImportedDocument(entry.fileName, OkioFileImportedDocumentSource(session.fileSystem, path, entry.byteSize)), session)
        return unpacked
    } finally {
        // A failure (or a cancellation) leaves nothing behind; the book that was made owns the session until it is closed.
        if (unpacked == null) session.close()
    }
}

/**
 * Runs [unpack] on [dispatcher] and hands the unpacked book to the caller. A cancellation that comes after [unpack] returned, but before the caller got
 * the book, would drop it with its scratch file and its session open (an open session keeps [ImportScratchDirectory.sweepStale] from removing
 * anything): the book is closed here instead, and the cancellation goes on.
 */
internal suspend fun unpackedOffCaller(dispatcher: CoroutineDispatcher, unpack: () -> UnpackedZipBook): UnpackedZipBook {
    val handoff = UnpackedHandoff()
    var delivered = false
    try {
        return withContext(dispatcher) { unpack().also { handoff.unpacked = it } }.also { delivered = true }
    } finally {
        if (!delivered) handoff.unpacked?.close()
    }
}

/** The book [unpackedOffCaller] unpacked, until the caller has it. */
private class UnpackedHandoff {
    @kotlin.concurrent.Volatile
    var unpacked: UnpackedZipBook? = null
}

/** The failure of the book [entry] whose [problem] keeps it from being read: what is wrong with it, as a reason the summary tells in the user's language. */
internal fun entryProblemFailure(entry: ZipBookEntry, problem: ZipBookEntryProblem): LocalContentImportException {
    val name = entry.fileName
    return when (problem) {
        ZipBookEntryProblem.SYMLINK -> LocalContentImportException("“$name” in the archive is a symbolic link.", reason = LocalImportFailureReason.ARCHIVE_ENTRY_SYMLINK)
        ZipBookEntryProblem.DUPLICATE_PATH ->
            LocalContentImportException("The archive has more than one file named “${entry.path}”.", reason = LocalImportFailureReason.ARCHIVE_ENTRY_DUPLICATE)
        ZipBookEntryProblem.OVERLAPPING_DATA, ZipBookEntryProblem.HEADER_MISMATCH, ZipBookEntryProblem.DESCRIPTOR_MISMATCH ->
            LocalContentImportException("“$name” in the archive does not agree with the archive's directory.", reason = LocalImportFailureReason.ARCHIVE_ENTRY_CORRUPT)
        ZipBookEntryProblem.UNSAFE_PATH, ZipBookEntryProblem.ENCRYPTED, ZipBookEntryProblem.UNSUPPORTED_METHOD -> LocalContentImportException(
            "“$name” in the archive is encrypted or compressed in a way that is not supported.",
            reason = LocalImportFailureReason.ARCHIVE_ENTRY_UNSUPPORTED,
        )
    }
}

/** A file of an okio [FileSystem] as a random-access document. */
internal class OkioFileImportedDocumentSource(
    fileSystem: FileSystem,
    private val path: Path,
    override val byteSize: Long,
) : ImportedDocumentSource {
    private val handle: FileHandle = fileSystem.openReadOnly(path)

    override fun read(offset: Long, byteCount: Int): ByteArray {
        require(offset in 0..byteSize && byteCount >= 0 && byteCount.toLong() <= byteSize - offset) { "Imported document source read is out of bounds" }
        val output = ByteArray(byteCount)
        var read = 0
        while (read < byteCount) {
            val count = handle.read(offset + read, output, read, byteCount - read)
            require(count > 0) { "The unpacked book $path is shorter than its entry" }
            read += count
        }
        return output
    }

    override fun close() {
        handle.close()
    }
}
