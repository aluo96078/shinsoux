package dev.shinsou.kmp.content.transaction

import dev.shinsou.kmp.content.blob.BlobPublishReceipt
import dev.shinsou.kmp.content.blob.ManifestAttachment
import dev.shinsou.kmp.crypto.Sha256
import dev.shinsou.kmp.domain.content.BlobRef
import dev.shinsou.kmp.domain.content.ContentManifest
import dev.shinsou.kmp.domain.model.Publication
import dev.shinsou.kmp.rights.RightsGrant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** The journal fingerprint of [batch]: equal batches (and only those) replay one commit. */
internal fun <D : Any> contentCommitFingerprint(
    batch: ContentCommitBatch<D>,
    authoritativeSyncMode: ContentSyncMode,
    codec: Json,
    outboxAdapter: ContentOutboxPersistenceAdapter<D>,
): String {
    val digest = Sha256.Incremental()
    val writer = SqlCanonicalWriter { bytes, length -> digest.update(bytes, 0, length) }
    writer.string(batch.commitId)
    writer.string(authoritativeSyncMode.name)
    writer.string(batch.unrepresentableDraftPolicy.name)
    writer.string(batch.semantics.name)
    writer.list(batch.receipts.sortedBy(BlobPublishReceipt::commitToken)) { receipt ->
        string(receipt.storeInstanceId)
        string(receipt.commitToken)
        blobRef(receipt.reference)
        long(receipt.incarnation)
        long(receipt.generation)
        long(receipt.publishedAtEpochMillis)
    }
    writer.list(batch.attachments.sortedBy(ManifestAttachment::attachmentKey)) { attachment ->
        string(attachment.owner.publicationKey.value)
        string(attachment.owner.acquisitionId)
        string(attachment.owner.unitKey.value)
        bytes(canonicalElementBytes(codec.encodeToJsonElement(ContentManifest.serializer(), attachment.manifest)))
    }
    writer.list(batch.metadata.sortedBy(ContentMetadataMutation::key)) { string(it.key); string(it.value) }
    writer.list(batch.aliases.sortedBy(ContentAliasMutation::alias)) { string(it.alias); string(it.target) }
    writer.list(batch.migrations.sortedBy(ContentMigrationLedgerMutation::migrationKey)) { mutation ->
        string(mutation.namespace)
        string(mutation.sourceDigestSha256)
        string(mutation.resultFingerprintSha256)
    }
    writer.list(batch.publications.sortedBy { it.publicationKey.value }) { mutation ->
        publication(mutation.publication, codec)
    }
    writer.list(batch.auxiliaryAttachments.sortedBy(AuxiliaryBlobAttachment::attachmentKey)) { attachment ->
        string(attachment.ownerId)
        string(attachment.purpose.name)
        list(attachment.blobs.sortedBy(BlobRef::blobId)) { blobRef(it) }
    }
    writer.list(batch.quarantines.sortedBy(ContentQuarantineMutation::quarantineId)) { mutation ->
        bytes(
            canonicalElementBytes(
                codec.encodeToJsonElement(ContentQuarantineMutation.serializer(), mutation),
            ),
        )
    }
    writer.list(batch.rightsGrants.sortedBy { it.grantReference.value }) { mutation ->
        bytes(canonicalElementBytes(codec.encodeToJsonElement(RightsGrant.serializer(), mutation.grant)))
    }
    writer.list(batch.blobSyncJobs.sortedBy(ContentBlobSyncJobMutation::jobId)) { mutation ->
        bytes(
            canonicalElementBytes(
                codec.encodeToJsonElement(ContentBlobSyncJobMutation.serializer(), mutation),
            ),
        )
    }
    batch.replicaReplacement?.let { replacement ->
        writer.bytes(
            canonicalElementBytes(
                codec.encodeToJsonElement(
                    ContentPublicationReplicaReplacement.serializer(),
                    replacement,
                ),
            ),
        )
    } ?: writer.bytes(ByteArray(0))
    writer.list(batch.outbox.sortedBy(outboxAdapter::id)) { draft ->
        string(outboxAdapter.id(draft))
        bytes(outboxAdapter.fingerprint(draft))
    }
    return digest.finish().joinToString("") { it.toUByte().toString(16).padStart(2, '0') }
}

/**
 * Writes the canonical bytes of a fingerprint straight into a SHA-256 as they are produced, so a
 * large batch (the manifests of a book of thousands of chapters) is never held whole.
 */
private class SqlCanonicalWriter(private val emit: (bytes: ByteArray, length: Int) -> Unit) {
    private val longBuffer = ByteArray(Long.SIZE_BYTES)

    fun string(value: String) = bytes(value.encodeToByteArray())

    fun bytes(value: ByteArray) {
        long(value.size.toLong())
        emit(value, value.size)
    }

    fun long(value: Long) {
        for (index in 0 until Long.SIZE_BYTES) {
            longBuffer[index] = (value ushr (56 - 8 * index)).toByte()
        }
        emit(longBuffer, longBuffer.size)
    }

    fun blobRef(reference: BlobRef) {
        string(reference.blobId)
        long(reference.schemaVersion.toLong())
        string(reference.digestAlgorithm)
        string(reference.plaintextDigest)
        long(reference.byteSize)
        string(reference.mediaType)
    }

    fun <T> list(values: List<T>, write: SqlCanonicalWriter.(T) -> Unit) {
        long(values.size.toLong())
        values.forEach { write(it) }
    }

}

/** A growing byte buffer for the canonical bytes of one value that a length prefix must precede. */
private class CanonicalBuffer {
    private var content = ByteArray(INITIAL_CAPACITY)
    private var size = 0

    fun append(bytes: ByteArray, length: Int) {
        val needed = size.toLong() + length
        require(needed <= Int.MAX_VALUE) { "Canonical value is too large" }
        if (needed > content.size) {
            content = content.copyOf(maxOf(needed, minOf(content.size * 2L, Int.MAX_VALUE.toLong())).toInt())
        }
        bytes.copyInto(content, size, 0, length)
        size += length
    }

    fun toByteArray(): ByteArray = content.copyOf(size)

    private companion object {
        const val INITIAL_CAPACITY = 256
    }
}

internal fun canonicalElementBytes(element: JsonElement): ByteArray {
    val buffer = CanonicalBuffer()
    SqlCanonicalWriter(buffer::append).json(element)
    return buffer.toByteArray()
}

/** The canonical bytes of [value]: what [canonicalJsonBytes] holds, written as they are produced. */
private fun SqlCanonicalWriter.json(value: JsonElement) {
    when (value) {
        JsonNull -> string("null")
        is JsonPrimitive -> {
            string(if (value.isString) "string" else "primitive")
            string(value.content)
        }
        is JsonArray -> {
            string("array")
            long(value.size.toLong())
            value.forEach(::json)
        }
        is JsonObject -> canonicalObject(value.keys) { key -> json(requireNotNull(value[key])) }
    }
}

/** An object of [keys] in sorted order, each key followed by what [writeValue] writes for it. */
private fun SqlCanonicalWriter.canonicalObject(keys: Collection<String>, writeValue: (key: String) -> Unit) {
    string("object")
    long(keys.size.toLong())
    keys.sorted().forEach { key ->
        string(key)
        writeValue(key)
    }
}

/**
 * [publication] as a length-prefixed canonical value, byte for byte what `bytes(canonicalElementBytes(encodeToJsonElement(publication)))`
 * makes, without ever holding that element or its bytes: a book of thousands of chapters has a manifest per chapter, and
 * its element is several times the size of the manifests themselves. The publication without its manifests is the element
 * ([withoutManifestRevisions], small), and each manifest is encoded, written and dropped in its place. The length comes
 * first, so the value is written twice: once to count its bytes, then to the fingerprint.
 */
private fun SqlCanonicalWriter.publication(publication: Publication, codec: Json) {
    val outline = codec.encodeToJsonElement(Publication.serializer(), publication.withoutManifestRevisions()) as JsonObject
    var size = 0L
    PublicationWriter(publication, codec, SqlCanonicalWriter { _, length -> size += length }).write(outline)
    long(size)
    PublicationWriter(publication, codec, this).write(outline)
}

/** [publication] as [publication] (the writer's) makes it, whole, for a test to compare with the bytes of its element. */
internal fun publicationCanonicalBytes(publication: Publication, codec: Json): ByteArray {
    val buffer = CanonicalBuffer()
    SqlCanonicalWriter(buffer::append).publication(publication, codec)
    return buffer.toByteArray()
}

/** Writes the element of a publication with each unit's manifests taken from [publication] (see [publication]). */
private class PublicationWriter(
    private val publication: Publication,
    private val codec: Json,
    private val writer: SqlCanonicalWriter,
) {
    fun write(outline: JsonObject) = writer.canonicalObject(outline.keys) { key ->
        val value = requireNotNull(outline[key])
        if (key == ACQUISITIONS && value is JsonArray) writeAcquisitions(value) else writer.json(value)
    }

    private fun writeAcquisitions(acquisitions: JsonArray) {
        writer.string("array")
        writer.long(acquisitions.size.toLong())
        acquisitions.forEachIndexed { acquisitionIndex, acquisition ->
            val element = acquisition as JsonObject
            writer.canonicalObject(element.keys) { key ->
                val value = requireNotNull(element[key])
                if (key == UNITS && value is JsonArray) writeUnits(acquisitionIndex, value) else writer.json(value)
            }
        }
    }

    private fun writeUnits(acquisitionIndex: Int, units: JsonArray) {
        writer.string("array")
        writer.long(units.size.toLong())
        units.forEachIndexed { unitIndex, unit ->
            val element = unit as JsonObject
            val manifests = publication.acquisitions[acquisitionIndex].units[unitIndex].manifestRevisions
            // The key is there with no manifests, or left out by the codec; with some it is always written.
            val keys = if (manifests.isEmpty()) element.keys else element.keys + MANIFEST_REVISIONS
            writer.canonicalObject(keys) { key ->
                if (key == MANIFEST_REVISIONS) writeManifests(manifests) else writer.json(requireNotNull(element[key]))
            }
        }
    }

    private fun writeManifests(manifests: List<ContentManifest>) {
        writer.string("array")
        writer.long(manifests.size.toLong())
        manifests.forEach { manifest -> writer.json(codec.encodeToJsonElement(ContentManifest.serializer(), manifest)) }
    }

    private companion object {
        const val ACQUISITIONS = "acquisitions"
        const val UNITS = "units"
        const val MANIFEST_REVISIONS = "manifestRevisions"
    }
}
