package dev.shinsou.kmp.local

import dev.shinsou.kmp.content.acquisition.LocalImagePageSource
import dev.shinsou.kmp.contract.ImportedDocument

// The payloads of the pages of a legacy image import, read out of the picked files.

internal fun ImportedDocument.toPagePayload(
    cancellationCheckpoint: () -> Unit,
): LocalPagePayload {
    if (byteSize <= 0) throw LocalContentImportException("Image is empty: $name")
    if (byteSize > LOCAL_PAGE_MAX_BYTES) {
        throw LocalContentImportException("Image exceeds the 64 MB limit: $name", reason = LocalImportFailureReason.FILE_TOO_LARGE)
    }
    val bytes = ByteArray(byteSize.toInt())
    var offset = 0
    while (offset < bytes.size) {
        cancellationCheckpoint()
        val count = minOf(LOCAL_IMAGE_READ_CHUNK_BYTES, bytes.size - offset)
        val chunk = source.read(offset.toLong(), count)
        require(chunk.size == count) { "Local image changed while it was being read: $name" }
        chunk.copyInto(bytes, offset)
        offset += count
    }
    cancellationCheckpoint()
    return LocalPagePayload(name, fileExtension(name), bytes)
}


internal fun validatePageSizes(pages: List<LocalPagePayload>) {
    var total = 0L
    pages.forEach { page ->
        if (page.bytes.isEmpty() || page.bytes.size.toLong() > LOCAL_PAGE_MAX_BYTES) {
            throw LocalContentImportException("Image is empty or exceeds the 64 MB limit: ${page.sourceName}", reason = LocalImportFailureReason.FILE_TOO_LARGE)
        }
        total += page.bytes.size
        if (total > LOCAL_IMPORT_MAX_BYTES) throw LocalContentImportException("Images exceed the 512 MB import limit.", reason = LocalImportFailureReason.FILE_TOO_LARGE)
    }
}


internal fun LocalPagePayload.toTypedSource(
    index: Int,
    cancellationCheckpoint: () -> Unit,
): LocalImagePageSource = LocalImagePageSource(
    logicalName = "page-${(index + 1).toString().padStart(6, '0')}-${sourceName.take(4_000)}",
    mediaType = localImageMediaType(extension),
    bytes = bytes,
    cancellationCheckpoint = cancellationCheckpoint,
)

