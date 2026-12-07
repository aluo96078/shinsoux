package dev.shinsou.kmp.local

import dev.shinsou.kmp.content.acquisition.LocalContentFormat
import dev.shinsou.kmp.content.acquisition.TextSplitPlan
import dev.shinsou.kmp.contract.ImportedDocument

/** What [LocalTypedContentController.prepare] reads of a document before it stages it. */
internal class DocumentRead(
    /** The bytes of a TXT; null for any other file, whose bytes are only hashed. */
    val textBytes: ByteArray?,
    val digest: String,
    /** The import id of the file when it is Unicode text, without its plan. */
    val unicodeImportId: String,
    /** A TXT decoded, with the import id its encoding gives it; null for any other file. */
    val resolvedText: ResolvedText?,
)

/**
 * Reads [document]: a TXT's bytes are hashed as they are copied (they are read once), then decoded, even when the text is
 * already imported (importing it again is how a wrong reading is replaced); any other file is only hashed.
 */
@Suppress("LongParameterList") // What [LocalTypedContentController.prepare] knows when it reads.
internal fun LocalTypedContentController.readDocument(
    document: ImportedDocument,
    format: LocalContentFormat,
    textEncoding: LocalTextEncodingRequest,
    library: LibraryLookup,
    splitPlan: TextSplitPlan?,
    splitByDefault: Boolean,
    splitRequest: LocalTextSplitRequest,
    cancellationCheckpoint: () -> Unit,
): DocumentRead {
    require(!splitRequest.ask || (splitByDefault && splitPlan == null)) { "Only a default split can be asked about" }
    val inlineText = document.takeIf { format == LocalContentFormat.PLAIN_TEXT }?.copyBytesAndDigest(cancellationCheckpoint)
    val digest = inlineText?.second ?: document.sha256Hex(cancellationCheckpoint)
    val unicodeImportId = "local-${format.name.lowercase()}:sha256:$digest"
    val resolvedText = inlineText?.first?.let { bytes ->
        // What the bytes decode to may be kept from one attempt to the next; what the library holds of the file never is (it is asked each time).
        val memo = splitRequest.textCache?.decodeMemo("$unicodeImportId|${textEncoding.chosen}|${textEncoding.askAlways}") ?: TextDecodeMemo()
        textResolver.resolve(TextToResolve(document.name, bytes, unicodeImportId), textEncoding, library, cancellationCheckpoint, memo)
    }
    return DocumentRead(inlineText?.first, digest, unicodeImportId, resolvedText)
}
