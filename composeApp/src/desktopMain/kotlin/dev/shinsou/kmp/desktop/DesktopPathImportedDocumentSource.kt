package dev.shinsou.kmp.desktop

import dev.shinsou.kmp.contract.ImportedDocumentReadException
import dev.shinsou.kmp.contract.ImportedDocumentReadKind
import dev.shinsou.kmp.contract.ImportedDocumentSource
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/**
 * A picked file read with random access. One channel stays open for the whole import: a large file
 * is read in chunks of tens of kibibytes, and reopening it (and checking its size twice) for each
 * of the tens of thousands of reads of a multi-gigabyte file is what this replaces. [close]
 * releases the channel after the import; a read after it opens the file again.
 *
 * The size is the one the picker checked. It is compared with the open channel's own size on each
 * read, so a file that grew or shrank (or was replaced by a file of another size) is noticed on
 * the next read instead of importing as a prefix of its old self.
 */
internal class DesktopPathImportedDocumentSource(
    private val path: Path,
    override val byteSize: Long,
) : ImportedDocumentSource {
    private var channel: FileChannel? = null

    @Synchronized
    override fun read(offset: Long, byteCount: Int): ByteArray {
        require(offset in 0..byteSize && byteCount >= 0 &&
            byteCount.toLong() <= byteSize - offset) { "Imported document read is out of bounds" }
        val output = ByteArray(byteCount)
        if (byteCount == 0) return output
        try {
            fill(output, offset)
        } catch (error: ImportedDocumentReadException) {
            throw error
        } catch (error: IOException) {
            throw ImportedDocumentReadException("Unable to read the selected file.", error, kind = ImportedDocumentReadKind.UNREADABLE)
        }
        return output
    }

    @Synchronized
    override fun close() {
        val held = channel ?: return
        channel = null
        runCatching { held.close() } // a read-only channel: closing it loses nothing
    }

    private fun fill(output: ByteArray, offset: Long) {
        val reader = openChannel()
        // The held channel's own size: no path lookup per read.
        if (reader.size() != byteSize) throw changed()
        val buffer = ByteBuffer.wrap(output)
        var position = offset
        while (buffer.hasRemaining()) {
            val count = reader.read(buffer, position)
            if (count <= 0) throw changed()
            position += count
        }
    }

    private fun openChannel(): FileChannel {
        channel?.let { return it }
        if (!Files.isRegularFile(path)) throw changed()
        val opened = FileChannel.open(path, StandardOpenOption.READ)
        if (opened.size() != byteSize) {
            runCatching { opened.close() }
            throw changed()
        }
        channel = opened
        return opened
    }

    private fun changed() = ImportedDocumentReadException("The selected file changed while it was being imported.", kind = ImportedDocumentReadKind.CHANGED)
}
