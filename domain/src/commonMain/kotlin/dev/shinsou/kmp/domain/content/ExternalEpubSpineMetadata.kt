package dev.shinsou.kmp.domain.content

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * The bytes of the metadata blob of an [ExternalEpubSpine] (docs/architecture/0011 section 6.2): the canonical JSON of the
 * [ContentRepresentation.EpubSpine] it stands for, in an envelope that names the format and its version. The encoding is a pure
 * function of the spine (same encoder settings as the content store), so the same chapter of the same file always gives the same
 * bytes, digest and blob id: an import that was interrupted finds the blobs it wrote and goes on.
 *
 * The integrity of the bytes is the blob store's (it checks the SHA-256 and size of a body when it is opened); [decode] checks that
 * what they say is the spine the stub stands for: its id, its archive, every blob it names (exactly those of the stub, in the same
 * order) and its counts. Anything else is [IllegalArgumentException], never a different spine.
 */
public object ExternalEpubSpineMetadata {
    /** The envelope's `format`; a blob of another format is not one of these. */
    public const val FORMAT: String = "dev.shinsou.kmp.epub-spine-metadata"

    /** The version of the envelope this build writes and reads; a newer one is refused with its number. */
    public const val FORMAT_VERSION: Int = 1

    /** The media type of the metadata blob. */
    public const val MEDIA_TYPE: String = "application/vnd.shinsou.epub-spine+json"

    /** The most bytes one metadata blob may have: what a reader decodes to open one unit. */
    public const val MAX_BYTES: Long = 16L * 1024 * 1024

    @Serializable
    private data class Envelope(
        @kotlinx.serialization.SerialName("format") val formatName: String,
        val version: Int,
        val spine: ContentRepresentation.EpubSpine,
    )

    private val json = Json {
        encodeDefaults = true
        explicitNulls = true
        ignoreUnknownKeys = false
        allowStructuredMapKeys = true
    }

    /** The blob of [spine]'s resources, once each, in the order of its package graph (what [ExternalEpubSpine.resources] lists). */
    public fun resourceBlobsOf(spine: ContentRepresentation.EpubSpine): List<BlobRef> {
        val archive = spine.packageGraph.archive.blobId
        val seen = HashSet<String>()
        return spine.packageGraph.resources.mapNotNull { resource ->
            resource.resource.blob.takeIf { it.blobId != archive && seen.add(it.blobId) }
        }
    }

    /** The canonical bytes of [spine]'s metadata blob. */
    public fun encode(spine: ContentRepresentation.EpubSpine): ByteArray =
        json.encodeToString(Envelope.serializer(), Envelope(FORMAT, FORMAT_VERSION, spine)).encodeToByteArray()

    /** The stub that stands for [spine], whose metadata blob ([encode]) is [metadata]. */
    public fun stubOf(spine: ContentRepresentation.EpubSpine, metadata: BlobRef): ExternalEpubSpine = ExternalEpubSpine(
        representationId = spine.representationId,
        archive = spine.packageGraph.archive,
        metadata = metadata,
        resources = resourceBlobsOf(spine),
        documentCount = spine.documents.size,
        resourceCount = spine.packageGraph.resources.size,
    )

    /** The spine [bytes] hold, checked to be the one [stub] stands for. */
    public fun decode(bytes: ByteArray, stub: ExternalEpubSpine): ContentRepresentation.EpubSpine {
        require(bytes.size.toLong() == stub.metadata.byteSize) { "External EPUB metadata has the wrong size" }
        val envelope = envelopeOf(bytes)
        require(envelope.formatName == FORMAT) { "External EPUB metadata is of another format" }
        require(envelope.version == FORMAT_VERSION) { "External EPUB metadata is format ${envelope.version}; this version reads $FORMAT_VERSION" }
        val spine = envelope.spine
        require(spine.representationId == stub.representationId) { "External EPUB metadata is of another representation" }
        require(spine.packageGraph.archive == stub.archive) { "External EPUB metadata names another archive" }
        require(spine.documents.size == stub.documentCount && spine.packageGraph.resources.size == stub.resourceCount) {
            "External EPUB metadata does not have the counts of its stub"
        }
        require(resourceBlobsOf(spine) == stub.resources) { "External EPUB metadata names other blobs than its stub" }
        return spine
    }

    private fun envelopeOf(bytes: ByteArray): Envelope {
        val text = runCatching { bytes.decodeToString(throwOnInvalidSequence = true) }
            .getOrElse { error -> throw IllegalArgumentException("External EPUB metadata is not UTF-8", error) }
        return try {
            json.decodeFromString(Envelope.serializer(), text)
        } catch (error: kotlinx.serialization.SerializationException) {
            throw IllegalArgumentException("External EPUB metadata is not readable: ${error.message}", error)
        }
    }

    /**
     * [manifest] with its [ExternalEpubSpine] replaced by the spine [bytesOf] gives for it (null: unavailable). The result is a view
     * for reading: it has no declared size (the metadata blob is not one of its blobs), and it is not what the store holds.
     */
    public fun resolve(manifest: ContentManifest, bytesOf: (ExternalEpubSpine) -> ByteArray?): ContentManifest? {
        if (!manifest.hasExternalMetadata) return manifest
        val representations = manifest.representations.map { representation ->
            if (representation is ExternalEpubSpine) bytesOf(representation)?.let { decode(it, representation) } else representation
        }
        return if (representations.any { it == null }) {
            null
        } else {
            manifest.copy(representations = representations.filterNotNull(), declaredSizeBytes = null)
        }
    }
}
