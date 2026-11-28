package dev.shinsou.kmp.content

import dev.shinsou.kmp.content.blob.ContentBlobStore
import dev.shinsou.kmp.content.blob.readWithin
import dev.shinsou.kmp.domain.content.ContentManifest
import dev.shinsou.kmp.domain.content.ContentRepresentation
import dev.shinsou.kmp.domain.content.ExternalEpubSpine
import dev.shinsou.kmp.domain.content.ExternalEpubSpineMetadata

/**
 * The metadata blob of [stub] read and checked (docs/architecture/0011 section 6.2): the EPUB spine it stands for. The blob store
 * checks the bytes against the blob's digest and size as it reads them; [ExternalEpubSpineMetadata.decode] that they are the spine of
 * this stub. Null when the blob is not in the store (a body left out of a backup, say); [IllegalArgumentException] when it is not
 * this stub's.
 */
public fun ContentBlobStore.readExternalSpine(stub: ExternalEpubSpine): ContentRepresentation.EpubSpine? =
    readWithin(stub.metadata, ExternalEpubSpineMetadata.MAX_BYTES)?.let { bytes -> ExternalEpubSpineMetadata.decode(bytes, stub) }

/**
 * [manifest] as a reader uses it: one whose representation is kept in a metadata blob ([ExternalEpubSpine]) with that representation
 * read from the store ([readExternalSpine]); any other unchanged. Null when a metadata blob is not in the store.
 */
public fun ContentBlobStore.resolveExternalMetadata(manifest: ContentManifest): ContentManifest? =
    ExternalEpubSpineMetadata.resolve(manifest) { stub -> readWithin(stub.metadata, ExternalEpubSpineMetadata.MAX_BYTES) }

/** The representation [representation] stands for: itself, or the spine of an [ExternalEpubSpine] read from the store (null: not there). */
public fun ContentBlobStore.resolveRepresentation(representation: ContentRepresentation): ContentRepresentation? = when (representation) {
    is ExternalEpubSpine -> readExternalSpine(representation)
    else -> representation
}
