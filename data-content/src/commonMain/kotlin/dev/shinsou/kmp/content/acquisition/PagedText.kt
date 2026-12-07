package dev.shinsou.kmp.content.acquisition

import okio.FileHandle
import okio.FileSystem
import okio.Path

/**
 * A text kept in a file of UTF-16LE characters (docs/architecture/0011 section 3.3) and read
 * through a window: the character at index `i` is at byte `2i`, and [PAGE_CHARS]-character pages
 * are read when a character in them is asked for, [CACHED_PAGES] of them kept, least recently used
 * first out (about 8 MiB). The text can be longer than memory.
 *
 * One owner at a time: it is not thread-safe. [close] releases the file handle; deleting the
 * file is the job of whoever made it (the import scratch session). A closed text answers nothing.
 *
 * [subSequence] and [substring] read their range into a [String], so ask for ranges that fit in
 * memory; [toString] gives a description, not the text, so that a text of a gigabyte is never made
 * a string by accident (a message that quotes it, a template). Use [substring] for the text.
 */
public class PagedText internal constructor(
    private val handle: FileHandle,
    override val length: Int,
) : CharSequence, AutoCloseable {
    private val pages = HashMap<Int, CharArray>()
    private val recency = ArrayList<Int>()
    private var closed = false
    private var lastPageIndex = -1
    private var lastPage: CharArray? = null
    private val pageBytes = ByteArray(PAGE_CHARS * 2)

    override fun get(index: Int): Char {
        if (index < 0 || index >= length) throw IndexOutOfBoundsException("Text index $index is outside 0 until $length")
        val pageIndex = index ushr PAGE_SHIFT
        val page = if (pageIndex == lastPageIndex) lastPage else null
        return (page ?: pageOf(pageIndex))[index and PAGE_MASK]
    }

    override fun subSequence(startIndex: Int, endIndex: Int): CharSequence = substring(startIndex, endIndex)

    /** The characters of `[startIndex, endIndex)` as a string. */
    public fun substring(startIndex: Int, endIndex: Int): String {
        require(startIndex in 0..endIndex && endIndex <= length) { "Text range $startIndex until $endIndex is outside 0 until $length" }
        val chars = CharArray(endIndex - startIndex)
        copyTo(startIndex, chars, 0, chars.size)
        return chars.concatToString()
    }

    /**
     * The index of the first [char] at or after [startIndex], or -1: a scan of the cached pages' arrays, so it costs
     * a read per page and no call per character.
     */
    public fun indexOf(char: Char, startIndex: Int): Int {
        var index = startIndex.coerceAtLeast(0)
        var found = -1
        while (found < 0 && index < length) {
            val page = pageOf(index ushr PAGE_SHIFT)
            val base = index and PAGE_MASK.inv()
            var inPage = index and PAGE_MASK
            while (inPage < page.size && page[inPage] != char) inPage++
            if (inPage < page.size) found = base + inPage
            // Only the last page is short, and nothing follows it (also keeps the next page's start from overflowing).
            index = if (page.size < PAGE_CHARS) length else base + PAGE_CHARS
        }
        return found
    }

    /** Copies [count] characters from [start] into [destination] at [destinationOffset]. */
    public fun copyTo(start: Int, destination: CharArray, destinationOffset: Int, count: Int) {
        require(start >= 0 && count >= 0 && start.toLong() + count <= length) { "Text range is outside 0 until $length" }
        require(destinationOffset >= 0 && destinationOffset.toLong() + count <= destination.size) { "Destination is too small" }
        check(!closed) { "The text is closed" }
        if (count in 1..SMALL_COPY_CHARS && isCold(start, count)) {
            readDirect(start, destination, destinationOffset, count)
            return
        }
        var copied = 0
        while (copied < count) {
            val index = start + copied
            val page = pageOf(index ushr PAGE_SHIFT)
            val inPage = index and PAGE_MASK
            val take = minOf(count - copied, page.size - inPage, length - index)
            page.copyInto(destination, destinationOffset + copied, inPage, inPage + take)
            copied += take
        }
    }

    /** Releases the file handle and the cached pages; reading afterwards fails. */
    override fun close() {
        if (closed) return
        closed = true
        pages.clear()
        recency.clear()
        lastPage = null
        lastPageIndex = -1
        handle.close()
    }

    override fun toString(): String = "PagedText(length=$length)"

    /** Neither the first nor the last page of the range is cached: a small read need not load them. */
    private fun isCold(start: Int, count: Int): Boolean =
        (start ushr PAGE_SHIFT) !in pages && ((start + count - 1) ushr PAGE_SHIFT) !in pages

    /** Reads a small range straight from the file, without making pages of its neighbourhood. */
    private fun readDirect(start: Int, destination: CharArray, destinationOffset: Int, count: Int) {
        val bytes = count * 2
        var read = 0
        while (read < bytes) {
            val got = handle.read(start.toLong() * 2 + read, pageBytes, read, bytes - read)
            if (got <= 0) throw okio.IOException("The text file ended early")
            read += got
        }
        for (index in 0 until count) {
            destination[destinationOffset + index] =
                ((pageBytes[index * 2].toInt() and 0xff) or ((pageBytes[index * 2 + 1].toInt() and 0xff) shl 8)).toChar()
        }
    }

    private fun pageOf(pageIndex: Int): CharArray {
        check(!closed) { "The text is closed" }
        val cached = pages[pageIndex]
        if (cached != null) {
            touch(pageIndex)
            lastPageIndex = pageIndex
            lastPage = cached
            return cached
        }
        val first = pageIndex.toLong() shl PAGE_SHIFT
        val chars = minOf(PAGE_CHARS.toLong(), length - first).toInt()
        val bytes = chars * 2
        var read = 0
        while (read < bytes) {
            val count = handle.read(first * 2 + read, pageBytes, read, bytes - read)
            if (count <= 0) throw okio.IOException("The text file ended early")
            read += count
        }
        val page = CharArray(chars)
        for (index in 0 until chars) {
            page[index] = ((pageBytes[index * 2].toInt() and 0xff) or ((pageBytes[index * 2 + 1].toInt() and 0xff) shl 8)).toChar()
        }
        if (pages.size >= CACHED_PAGES) {
            val evicted = recency.removeAt(0)
            pages.remove(evicted)
        }
        pages[pageIndex] = page
        recency += pageIndex
        lastPageIndex = pageIndex
        lastPage = page
        return page
    }

    private fun touch(pageIndex: Int) {
        if (recency.lastOrNull() == pageIndex) return
        recency.remove(pageIndex)
        recency += pageIndex
    }

    public companion object {
        /** Characters in a page: 64K. */
        public const val PAGE_CHARS: Int = 64 * 1024

        /** Pages kept: 64 of 128 KiB, 8 MiB. */
        public const val CACHED_PAGES: Int = 64
        private const val PAGE_SHIFT: Int = 16

        /** A copy of at most this many characters from pages that are not cached is read directly (4 KiB). */
        private const val SMALL_COPY_CHARS: Int = 2048
        private const val PAGE_MASK: Int = PAGE_CHARS - 1

        /** Opens the UTF-16LE file at [path] of [length] characters for reading. */
        public fun open(fileSystem: FileSystem, path: Path, length: Int): PagedText {
            require(length >= 0) { "Text length cannot be negative" }
            val handle = fileSystem.openReadOnly(path)
            if (handle.size() != length.toLong() * 2) {
                handle.close()
                throw okio.IOException("The text file is not $length characters long")
            }
            return PagedText(handle, length)
        }
    }
}
