package dev.shinsou.kmp.contract

import kotlin.math.min

/**
 * Memory boundary applied before a platform picker reads a selected document.
 *
 * [maxBytesByExtension] is useful when one picker accepts both images and archives: images can
 * retain their smaller per-page limit while archives use [maxBytesPerFile].
 *
 * A document of an extension in [randomAccessExtensions] is never read into memory as a whole
 * (the picker hands the import a random-access source), so its limit is not bound by the size of
 * a byte array: [maxRandomAccessBytesPerFile], and the entries of [maxBytesByExtension] for those
 * extensions, may exceed [Int.MAX_VALUE]. Every limit of a document that is read into memory must
 * still fit in memory.
 *
 * [maxTotalBytes] is what a batch of picked documents may hold in memory at once, so a random-access
 * document does not count toward it ([acceptedBytes]): a text of several gigabytes is no memory.
 */
public class ImportedDocumentLimits(
    public val maxBytesPerFile: Long,
    public val maxTotalBytes: Long = maxBytesPerFile,
    maxBytesByExtension: Map<String, Long> = emptyMap(),
    randomAccessExtensions: Set<String> = emptySet(),
    /** The per-file limit of a random-access document that has no limit of its own in [maxBytesByExtension]. */
    public val maxRandomAccessBytesPerFile: Long = maxBytesPerFile,
) {
    public val maxBytesByExtension: Map<String, Long> = maxBytesByExtension
        .mapKeys { (extension, _) -> extension.trimStart('.').lowercase() }
    public val randomAccessExtensions: Set<String> = randomAccessExtensions
        .mapTo(linkedSetOf()) { it.trimStart('.').lowercase() }

    init {
        require(maxBytesPerFile in 1..Int.MAX_VALUE.toLong()) {
            "The per-file import limit must fit in memory."
        }
        require(maxTotalBytes > 0) { "The total import limit must be positive." }
        require(maxRandomAccessBytesPerFile > 0) { "The random-access import limit must be positive." }
        require(
            this.maxBytesByExtension.all { (extension, limit) ->
                if (extension in this.randomAccessExtensions) limit > 0 else limit in 1..Int.MAX_VALUE.toLong()
            },
        ) {
            "Every extension import limit must fit in memory, unless its documents are read with random access."
        }
    }

    public fun maxBytesFor(name: String): Long {
        val extension = name.substringAfterLast('.', "").lowercase()
        return maxBytesByExtension[extension]
            ?: if (extension in randomAccessExtensions) maxRandomAccessBytesPerFile else maxBytesPerFile
    }

    public fun prefersRandomAccess(name: String): Boolean =
        name.substringAfterLast('.', "").lowercase() in randomAccessExtensions

    /** What a picked document of [name] and [byteSize] adds to the bytes a batch holds in memory ([maxTotalBytes]). */
    public fun acceptedBytes(name: String, byteSize: Long): Long = if (prefersRandomAccess(name)) 0L else byteSize
}

/**
 * One file of a pick of several (docs/architecture/0011 section 8): read ([Read]), or not ([Rejected]: it is over a limit, cannot be opened, changed
 * while it was read...). A file that is rejected does not take the others with it: the import goes on with those that were read and tells the user
 * what happened to the rest, by [Rejected.error] (shown in the user's language, as any import failure is).
 */
public sealed interface PickedDocument {
    /** A file that was read; the import owns it and closes it. */
    public class Read(public val document: ImportedDocument) : PickedDocument

    /** A file that was not read, by its [name] and the [error] that kept it. */
    public class Rejected(public val name: String, public val error: Throwable) : PickedDocument
}

/** The documents of a pick that is all or nothing: the first [PickedDocument.Rejected]'s error is thrown, after the documents that were read are closed. */
public fun List<PickedDocument>.readOrThrow(): List<ImportedDocument> {
    val rejected = filterIsInstance<PickedDocument.Rejected>().firstOrNull()
    val documents = filterIsInstance<PickedDocument.Read>().map(PickedDocument.Read::document)
    if (rejected != null) {
        documents.forEach(ImportedDocument::close)
        throw rejected.error
    }
    return documents
}

/** Closes every document of a pick that was read: for a pick whose result never reached the import (cancelled on the way back), so nothing it holds (a snapshot file, a descriptor) outlives it. */
public fun List<PickedDocument>.closeReadDocuments() {
    forEach { picked -> if (picked is PickedDocument.Read) picked.document.close() }
}

/**
 * Reads each of [items] with [read] (which is given what the files read before it add to the bytes the batch holds, [ImportedDocumentLimits.maxTotalBytes]):
 * a file that cannot be read is a [PickedDocument.Rejected] named by its own exception ([ImportedDocumentReadException.documentName]) or by [nameOf], and
 * the files after it are read as if it had not been there. A cancellation, or a failure that is not about a file, closes what was read and goes on.
 */
@Suppress("TooGenericExceptionCaught") // Whatever fails one file is that file's rejection; a failure that is not an Exception, or a cancellation, goes on.
public fun <T> readEachPicked(
    items: List<T>,
    limits: ImportedDocumentLimits,
    nameOf: (T) -> String,
    read: (item: T, previouslyAcceptedBytes: Long) -> ImportedDocument,
): List<PickedDocument> {
    val results = ArrayList<PickedDocument>(items.size)
    var acceptedBytes = 0L
    try {
        items.forEach { item ->
            try {
                val document = read(item, acceptedBytes)
                results += PickedDocument.Read(document)
                acceptedBytes += limits.acceptedBytes(document.name, document.byteSize)
            } catch (error: kotlin.coroutines.cancellation.CancellationException) {
                throw error
            } catch (error: ImportedDocumentReadException) {
                results += PickedDocument.Rejected(error.documentName ?: nameOf(item), error)
            } catch (error: Exception) {
                results += PickedDocument.Rejected(nameOf(item), error)
            }
        }
    } catch (failure: Throwable) {
        results.filterIsInstance<PickedDocument.Read>().forEach { it.document.close() }
        throw failure
    }
    return results
}

public open class ImportedDocumentReadException(
    message: String,
    cause: Throwable? = null,
    /** What went wrong, for a message in the user's language ([message] is English); [ImportedDocumentReadKind.OTHER] when nothing is known. */
    public val kind: ImportedDocumentReadKind = ImportedDocumentReadKind.OTHER,
    /** The document it is about; null when it is not about one. */
    public val documentName: String? = null,
) : Exception(message, cause)

/** What a failed read of a picked document was, so a screen can say it in the user's language. */
public enum class ImportedDocumentReadKind {
    /** The document could not be read ([ImportedDocumentReadException.documentName]). */
    UNREADABLE,

    /** The document could not be opened. */
    CANNOT_OPEN,

    /** The document changed (or shrank) while it was being read: it is to be selected again. */
    CHANGED,

    /** The document's size is not known. */
    SIZE_UNKNOWN,

    /** The path is not a regular file. */
    NOT_A_FILE,

    /** The document is too large to be read into memory by a caller that needs it whole. */
    TOO_LARGE_FOR_MEMORY,

    /** The document provider gave data that is not what it declared. */
    INVALID_PROVIDER,
    OTHER,
}

/**
 * A picked document is over a limit of the import ([limitBytes]; [byteSize] is its own size, null for the total of a batch). The message is
 * the English one a host that knows nothing of this class shows; a screen with the numbers tells it in the user's language.
 */
public class ImportedDocumentTooLargeException(
    message: String,
    /** The name of the document; null when the batch as a whole is over [limitBytes]. */
    documentName: String?,
    public val byteSize: Long?,
    public val limitBytes: Long,
) : ImportedDocumentReadException(message, documentName = documentName)

/**
 * The volume does not have the room an import needs. The message is shown to the user as it is:
 * it names the document and how much room is missing.
 */
public class InsufficientStorageException(
    message: String,
    public val requiredBytes: Long,
    public val availableBytes: Long,
    /** The document the room is for; null when the host does not say. */
    documentName: String? = null,
) : ImportedDocumentReadException(message, documentName = documentName)

/** What an import keeps free beyond the copy it makes: the database, receipts and blobs written around it. */
public const val IMPORT_STORAGE_RESERVE_BYTES: Long = 16L * 1024L * 1024L

/**
 * Fails with an [InsufficientStorageException] when the volume holds less than [requiredBytes]
 * (plus [reserveBytes]) for the import of [name]. An [availableBytes] of null (the platform could
 * not tell) never fails: the write itself is then what finds out.
 */
public fun requireStorageForImport(
    name: String,
    requiredBytes: Long,
    availableBytes: Long?,
    reserveBytes: Long = IMPORT_STORAGE_RESERVE_BYTES,
) {
    require(requiredBytes >= 0 && reserveBytes >= 0) { "The storage an import needs cannot be negative." }
    if (availableBytes == null) return
    val needed = requiredBytes + reserveBytes
    if (availableBytes >= needed) return
    val displayName = name.trim().ifBlank { "document" }
    throw InsufficientStorageException(
        message = "Not enough free space to import “$displayName”: it needs about " +
            "${formatImportSpace(needed)} and only ${formatImportSpace(maxOf(availableBytes, 0L))} is available. " +
            "Free some space and import it again.",
        requiredBytes = needed,
        availableBytes = availableBytes,
        documentName = displayName,
    )
}

private fun formatImportSpace(bytes: Long): String {
    val mebibytes = (bytes + MEBIBYTE - 1) / MEBIBYTE
    return if (mebibytes >= 1024) {
        val tenths = (bytes * 10 + GIBIBYTE - 1) / GIBIBYTE
        "${tenths / 10}.${tenths % 10} GiB"
    } else {
        "$mebibytes MiB"
    }
}

private const val MEBIBYTE = 1024L * 1024L
private const val GIBIBYTE = 1024L * MEBIBYTE

/** A conservative fallback for snapshot/backup documents without a narrower format limit. */
public val DEFAULT_IMPORTED_DOCUMENT_LIMITS: ImportedDocumentLimits = ImportedDocumentLimits(
    maxBytesPerFile = 64L * 1024L * 1024L,
)

/**
 * Reads exactly the metadata-declared byte count without ever growing the destination buffer.
 *
 * Platforms supply a small `InputStream`/`NSFileHandle` adapter through [read]. A one-byte probe
 * after the declared payload catches a file/provider that grew between metadata lookup and read.
 */
public fun readBoundedImportedBytes(
    name: String,
    declaredSize: Long?,
    limits: ImportedDocumentLimits,
    previouslyAcceptedBytes: Long = 0,
    read: (destination: ByteArray, offset: Int, length: Int) -> Int,
): ByteArray {
    val displayName = name.trim().ifBlank { "document" }
    val checkedSize = requireImportedDocumentSize(
        name = displayName,
        declaredSize = declaredSize,
        limits = limits,
        previouslyAcceptedBytes = previouslyAcceptedBytes,
    )

    if (checkedSize > Int.MAX_VALUE.toLong()) {
        // A random-access document's limit may exceed memory; reading one into memory is a caller's mistake.
        throw ImportedDocumentReadException("“$displayName” is too large to be read into memory.", kind = ImportedDocumentReadKind.TOO_LARGE_FOR_MEMORY, documentName = displayName)
    }
    val expectedSize = checkedSize.toInt()
    val result = ByteArray(expectedSize)
    var offset = 0
    while (offset < expectedSize) {
        val requested = min(IMPORT_READ_CHUNK_BYTES, expectedSize - offset)
        val count = readImportChunk(displayName) { read(result, offset, requested) }
        if (count <= 0) {
            throw ImportedDocumentReadException(
                "“$displayName” changed while it was being read. Select the file again.",
                kind = ImportedDocumentReadKind.CHANGED,
                documentName = displayName,
            )
        }
        if (count > requested) {
            throw ImportedDocumentReadException("The document provider returned an invalid size for “$displayName”.", kind = ImportedDocumentReadKind.INVALID_PROVIDER)
        }
        offset += count
    }

    val probe = ByteArray(1)
    val extra = readImportChunk(displayName) { read(probe, 0, 1) }
    if (extra > 1) {
        throw ImportedDocumentReadException("The document provider returned an invalid size for “$displayName”.", kind = ImportedDocumentReadKind.INVALID_PROVIDER)
    }
    if (extra > 0) {
        throw ImportedDocumentReadException(
            "“$displayName” changed while it was being read. Select the file again.",
            kind = ImportedDocumentReadKind.CHANGED,
            documentName = displayName,
        )
    }
    return result
}

/** Applies picker byte limits without allocating the selected document. */
public fun requireImportedDocumentSize(
    name: String,
    declaredSize: Long?,
    limits: ImportedDocumentLimits,
    previouslyAcceptedBytes: Long = 0,
): Long {
    val displayName = name.trim().ifBlank { "document" }
    if (declaredSize == null || declaredSize < 0) {
        throw ImportedDocumentReadException(
            "Unable to determine the size of “$displayName”. Choose a file with readable size information.",
            kind = ImportedDocumentReadKind.SIZE_UNKNOWN,
            documentName = displayName,
        )
    }
    if (previouslyAcceptedBytes < 0 || previouslyAcceptedBytes > limits.maxTotalBytes) {
        throw ImportedDocumentTooLargeException(
            "The selected files exceed the total import limit.",
            documentName = null,
            byteSize = null,
            limitBytes = limits.maxTotalBytes,
        )
    }
    val fileLimit = limits.maxBytesFor(displayName)
    if (declaredSize > fileLimit) {
        throw ImportedDocumentTooLargeException(
            "“$displayName” exceeds the ${formatImportByteLimit(fileLimit)} per-file import limit.",
            documentName = displayName,
            byteSize = declaredSize,
            limitBytes = fileLimit,
        )
    }
    if (!limits.prefersRandomAccess(displayName) && declaredSize > limits.maxTotalBytes - previouslyAcceptedBytes) {
        throw ImportedDocumentTooLargeException(
            "The selected files exceed the ${formatImportByteLimit(limits.maxTotalBytes)} total import limit.",
            documentName = null,
            byteSize = null,
            limitBytes = limits.maxTotalBytes,
        )
    }
    return declaredSize
}

private inline fun readImportChunk(name: String, block: () -> Int): Int = try {
    block()
} catch (error: ImportedDocumentReadException) {
    throw error
} catch (error: Throwable) {
    throw ImportedDocumentReadException("Unable to read “$name”.", error, kind = ImportedDocumentReadKind.UNREADABLE, documentName = name)
}

private fun formatImportByteLimit(bytes: Long): String = when {
    bytes % (1024L * 1024L) == 0L -> "${bytes / (1024L * 1024L)} MiB"
    bytes % 1024L == 0L -> "${bytes / 1024L} KiB"
    else -> "$bytes bytes"
}

private const val IMPORT_READ_CHUNK_BYTES = 64 * 1024
