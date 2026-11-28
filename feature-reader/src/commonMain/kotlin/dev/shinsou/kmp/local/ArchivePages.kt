package dev.shinsou.kmp.local

import dev.shinsou.kmp.content.acquisition.EpubAcquisitionException
import dev.shinsou.kmp.content.acquisition.ImageSliceSink
import dev.shinsou.kmp.content.acquisition.LocalImagePageSource
import dev.shinsou.kmp.content.acquisition.ZipBookArchive
import dev.shinsou.kmp.content.acquisition.ZipBookEntry
import dev.shinsou.kmp.content.acquisition.ZipBookSink
import dev.shinsou.kmp.contract.ZipNameEncoding
import okio.Buffer
import okio.Path.Companion.toPath

/*
 * A comic that is an archive (a CBZ, or a ZIP of pictures; docs/architecture/0011 section 8). Its pages are the picture entries of the index the
 * archive was opened with ([ZipBookArchive]), the same one a ZIP of books is read by, so an entry that is junk (a hidden file, `__MACOSX`), unsafe
 * or at fault is left out of the comic instead of failing it, and the archive is neither read through again nor held: each page is expanded from
 * it where it is hashed and where it is published, one page in memory at a time.
 */

/** The pages of a comic archive, in natural order of their names, read out of [zip] one at a time. */
internal class ArchivePages(private val zip: ZipBookArchive, val pages: List<ZipBookEntry>) {
    init {
        requirePagesWithinLimits(pages)
    }

    /**
     * What the importer takes: a source per page that expands the page from the archive each time it is read (`page-000001-/dir/1.jpg`: the name the
     * pages of an archive have always been identified by, with the folder after a slash).
     */
    fun sources(checkpoint: () -> Unit): List<LocalImagePageSource> = pages.mapIndexed { index, entry ->
        LocalImagePageSource.streamed(
            logicalName = logicalNameOf(index, pageSourceName(entry)),
            mediaType = localImageMediaType(fileExtension(entry.path)),
            byteSize = entry.byteSize.toInt(),
        ) { sink -> expandPage(entry, sink, checkpoint) }
    }

    /**
     * How an earlier version identified these pages, when that is not how [sources] does: it read the names of an archive through Okio, which takes every name for
     * UTF-8 (a name of another code page came out with replacement characters), and put the pages in the natural order of those names. The title such an import
     * made is the one this archive is when it is imported again, so the importer looks for it under that identity too ([LocalTypedContentController.prepareImageSequence]).
     * Null when the names and the order are the same either way (an archive of UTF-8 names), which is almost every archive.
     */
    fun legacyPages(): List<LocalLegacyPage>? {
        val named = try {
            pages.mapIndexed { index, entry -> index to legacyPageSourceName(entry) }
        } catch (_: IllegalArgumentException) {
            // A name Okio cannot make a path of: no earlier version imported this archive.
            return null
        }
        val ordered = named.sortedWith { left, right -> naturalPathComparator.compare(left.second, right.second) }
        val legacy = ordered.mapIndexed { position, (index, name) -> LocalLegacyPage(index, logicalNameOf(position, name)) }
        val current = pages.indices.map { index -> LocalLegacyPage(index, logicalNameOf(index, pageSourceName(pages[index]))) }
        return legacy.takeUnless { list -> list.map { it.pageIndex to it.logicalName } == current.map { it.pageIndex to it.logicalName } }
    }

    /**
     * How the pages are named and ordered when the names of the archive are read as each of the filename encodings a user can choose (the reading of
     * the import being one of them): what a title made by an import that read them another way holds. A reading that is not a safe path for a name is left
     * out. The importer refills a title that lost its body by the one of these that reproduces what the title holds
     * ([LocalTypedContentController.prepareImageSequence]).
     */
    fun alternativeNamings(): List<List<LocalLegacyPage>> = ZipNameEncoding.entries.filter { it != ZipNameEncoding.AUTO }.mapNotNull { encoding ->
        val named = pages.mapIndexed { index, entry -> index to (entry.pathReadAs(encoding)?.let { "/$it" } ?: return@mapNotNull null) }
        named.sortedWith { left, right -> naturalPathComparator.compare(left.second, right.second) }
            .mapIndexed { position, (index, name) -> LocalLegacyPage(index, logicalNameOf(position, name)) }
    }

    /**
     * The raw bytes of the name of each page in the archive, in the order of [pages] and [sources]: what the importer identifies the archive by whatever
     * code page its names are read in ([LocalTypedContentController.prepareImageSequence]'s `rawNames`; [ImageSequenceIdentity.rawSourceId]). A name the
     * archive declares in a Unicode Path field is part of what it is (two archives with the same fallback names and other declared ones are other archives):
     * those pages have, after the raw bytes, a zero byte and the declared name in UTF-8. Any other page is just its raw bytes.
     */
    fun rawNames(): List<ByteArray> = pages.map { entry ->
        if (entry.declaresUnicodePath) entry.rawPathBytes() + byteArrayOf(0) + entry.path.encodeToByteArray() else entry.rawPathBytes()
    }

    /** The pages read whole (for the library of a platform without the content store, which keeps its pages in files): all of them in memory, as before. */
    fun payloads(checkpoint: () -> Unit): List<LocalPagePayload> = pages.map { entry ->
        val bytes = ByteArray(entry.byteSize.toInt())
        var written = 0
        expandPage(entry, ImageSliceSink { buffer, offset, count ->
            buffer.copyInto(bytes, written, offset, offset + count)
            written += count
        }, checkpoint)
        LocalPagePayload(pageSourceName(entry), fileExtension(entry.path), bytes)
    }

    private fun expandPage(entry: ZipBookEntry, sink: ImageSliceSink, checkpoint: () -> Unit) {
        try {
            zip.expand(entry, ZipBookSink { buffer, offset, count ->
                checkpoint()
                sink.accept(buffer, offset, count)
            })
        } catch (error: EpubAcquisitionException.InvalidArchive) {
            throw LocalContentImportException("Archive page is damaged: ${entry.path}", error, LocalImportFailureReason.INVALID_FORMAT)
        }
    }
}

/** The name a page is identified by: the entry's path with a leading slash, as an archive's pages have always been named. */
private fun pageSourceName(entry: ZipBookEntry): String = "/${entry.path}"

private fun logicalNameOf(position: Int, sourceName: String): String =
    "page-${(position + 1).toString().padStart(PAGE_NUMBER_DIGITS, '0')}-${sourceName.take(MAX_PAGE_NAME_CHARS)}"

/** The name an earlier version gave the page: the name field read as UTF-8 by Okio (replacement characters where it is not), as the path Okio makes of it below the root. */
private fun legacyPageSourceName(entry: ZipBookEntry): String =
    "/".toPath().resolve(Buffer().write(entry.rawPathBytes()).readUtf8(), normalize = true).toString()

/** A page as an earlier version identified it: [pageIndex] in the pages of the archive now, and the [logicalName] it then had (its position and name). */
internal class LocalLegacyPage(val pageIndex: Int, val logicalName: String)

/** Refuses a comic that has no page, more than an archive may have, a page over [LOCAL_PAGE_MAX_BYTES] or pages over [LOCAL_IMPORT_MAX_BYTES] together. */
internal fun requirePagesWithinLimits(pages: List<ZipBookEntry>) {
    val refusal = when {
        pages.isEmpty() -> LocalContentImportException("The archive does not contain supported image pages.", reason = LocalImportFailureReason.INVALID_FORMAT)
        pages.size > MAX_ARCHIVE_ENTRIES -> tooLarge("The archive contains too many image pages.")
        else -> pageSizeRefusal(pages)
    }
    if (refusal != null) throw refusal
}

private fun pageSizeRefusal(pages: List<ZipBookEntry>): LocalContentImportException? {
    val bad = pages.firstOrNull { it.byteSize <= 0 || it.byteSize > LOCAL_PAGE_MAX_BYTES }
    return when {
        bad != null -> tooLarge("Archive page is empty or exceeds the 64 MB limit: ${bad.path}")
        pages.sumOf { it.byteSize } > LOCAL_IMPORT_MAX_BYTES -> tooLarge("Archive images exceed the 512 MB import limit.")
        else -> null
    }
}

private fun tooLarge(message: String) = LocalContentImportException(message, reason = LocalImportFailureReason.FILE_TOO_LARGE)

private const val PAGE_NUMBER_DIGITS: Int = 6
private const val MAX_PAGE_NAME_CHARS: Int = 4_000
