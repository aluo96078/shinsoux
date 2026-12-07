package dev.shinsou.kmp.local

import dev.shinsou.kmp.content.acquisition.LocalImagePageSource
import dev.shinsou.kmp.crypto.Sha256
import dev.shinsou.kmp.domain.model.LocalPackageKind

/**
 * What identifies an image sequence (a comic, an archive's pages): its kind, and for each page in order its name, media type, checksum and size. The id of a
 * comic imported from an archive depends on how the pages were named and ordered, which earlier versions did differently ([ArchivePages.legacyPages]).
 */
internal class ImageSequenceIdentity(
    private val packageKind: LocalPackageKind,
    private val pages: List<LocalImagePageSource>,
    private val checksums: List<String>,
    private val cancellationCheckpoint: () -> Unit,
) {
    /** The id of the sequence as it is named and ordered now. */
    fun importId(): String = importId(pages.indices.toList()) { pages[it].logicalName }

    /** The id of the sequence as an earlier version named and ordered it ([legacy]). */
    fun importId(legacy: List<LocalLegacyPage>): String {
        val names = legacy.associate { it.pageIndex to it.logicalName }
        return importId(legacy.map(LocalLegacyPage::pageIndex)) { index -> names.getValue(index) }
    }

    /**
     * What the archive these pages are of was, whatever code page its entry names were read in: its kind, and for each page, by the raw bytes of its name,
     * the name, the checksum and the size. Two reads of one archive (the filename encodings the user tried) give the same value; two archives whose
     * names read alike but are not the same bytes (a UTF-8 name with a real replacement character, a name of another code page) do not.
     */
    fun rawSourceId(rawNames: List<ByteArray>): String {
        require(rawNames.size == pages.size) { "A raw name for each page" }
        val order = pages.indices.sortedWith { left, right -> compareRaw(rawNames[left], rawNames[right]) }
        val document = buildString {
            append("shinsou-local-archive-source-v1\u0000")
            appendField(packageKind.name)
            order.forEach { index ->
                cancellationCheckpoint()
                appendField(rawNames[index].joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') })
                appendField(checksums[index])
                appendField(pages[index].byteSize.toString())
            }
        }
        return "local-archive-source:sha256:${Sha256.hex(document.encodeToByteArray())}"
    }

    /**
     * The id of a title made of the archive whose source is [rawSource] when the id of its names ([importId]) is another archive's: a function of the source
     * alone, so it is the same whatever code page the names are read in. A second archive whose pages are named alike, and is not the same bytes, is stored
     * under it.
     */
    fun importIdBySource(rawSource: String): String {
        val document = buildString {
            append("shinsou-local-image-sequence-by-source-v1\u0000")
            appendField(rawSource)
        }
        return "local-image-sequence:sha256:${Sha256.hex(document.encodeToByteArray())}"
    }

    /** The checksum of page [index] of [pages]. */
    fun checksumOf(index: Int): String = checksums[index]

    private fun importId(order: List<Int>, nameOf: (Int) -> String): String {
        val identityDocument = buildString {
            append("shinsou-local-image-sequence-v1\u0000")
            appendField(packageKind.name)
            order.forEach { index ->
                cancellationCheckpoint()
                appendField(nameOf(index))
                appendField(pages[index].mediaType)
                appendField(checksums[index])
                appendField(pages[index].byteSize.toString())
            }
        }
        return "local-image-sequence:sha256:${Sha256.hex(identityDocument.encodeToByteArray())}"
    }
}

/** A field of an identity document: the length of its UTF-8 in bytes, a colon, then the value (what every local identity is made of: it must not change). */
private fun StringBuilder.appendField(value: String) {
    append(value.encodeToByteArray().size)
    append(':')
    append(value)
}

private fun compareRaw(left: ByteArray, right: ByteArray): Int {
    for (index in 0 until minOf(left.size, right.size)) {
        val difference = (left[index].toInt() and 0xFF) - (right[index].toInt() and 0xFF)
        if (difference != 0) return difference
    }
    return left.size - right.size
}
