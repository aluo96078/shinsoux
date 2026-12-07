package dev.shinsou.kmp.content.acquisition

import dev.shinsou.kmp.content.blob.BlobPublishReceipt
import dev.shinsou.kmp.crypto.Sha256
import dev.shinsou.kmp.domain.content.ContentManifest
import dev.shinsou.kmp.domain.content.ContentRepresentation
import dev.shinsou.kmp.domain.model.Acquisition
import dev.shinsou.kmp.domain.model.MigrationNamespaceId
import dev.shinsou.kmp.domain.model.Publication
import dev.shinsou.kmp.domain.model.PublicationKey
import dev.shinsou.kmp.domain.model.PublicationUnit
import dev.shinsou.kmp.domain.model.Rfc9562UuidV5
import dev.shinsou.kmp.domain.model.ReadingScope

/** Stable caller-owned identity for a local import. File-system paths are deliberately excluded. */
public data class LocalAcquisitionTarget(
    val publicationKey: PublicationKey,
    val publicationTitle: String,
    val stableImportId: String,
    val unitTitle: String = publicationTitle,
    val contentRevision: Long = 0,
    val acquiredAtEpochMillis: Long? = null,
) {
    init {
        publicationKey.validate()
        require(stableImportId.isNotBlank() && stableImportId.length <= MAX_STABLE_IMPORT_ID_LENGTH) {
            "Stable import id must be non-blank and bounded"
        }
        require(stableImportId.none(Char::isISOControl)) { "Stable import id contains control characters" }
        require(publicationTitle.length <= MAX_TITLE_LENGTH && publicationTitle.none(Char::isISOControl)) {
            "Publication title must be bounded and printable"
        }
        require(unitTitle.length <= MAX_TITLE_LENGTH && unitTitle.none(Char::isISOControl)) {
            "Unit title must be bounded and printable"
        }
        require(contentRevision >= 0) { "Content revision must be non-negative" }
        require(acquiredAtEpochMillis == null || acquiredAtEpochMillis >= 0) {
            "Acquisition timestamp must be non-negative"
        }
    }
}

public enum class LocalContentFormat {
    PLAIN_TEXT,
    EPUB,
    IMAGE_SEQUENCE,
}

/**
 * Result of the non-persistent acquisition phase: one acquisition of one or more units, each with
 * exactly one manifest of one representation.
 *
 * [publishedBlobs] are one-use transaction capabilities. The service intentionally does not
 * attach them or write SQL; the composition root commits this draft with the shared content
 * transaction boundary. They cover every blob the manifests of all [units] reference.
 *
 * [unit], [manifest], [representation] and [readingScope] belong to a result of a single unit (every
 * result but a split text) and throw [IllegalStateException] on any other: callers that can meet a
 * split use [units], [manifests], [representations] and [readingScopes].
 */
public class ContentAcquisitionResult<out Metadata>(
    public val publicationDraft: Publication,
    public val metadata: Metadata,
    publishedBlobs: List<BlobPublishReceipt>,
) {
    public val publishedBlobs: List<BlobPublishReceipt> = publishedBlobs.toList()
    public val acquisition: Acquisition get() = publicationDraft.acquisitions.single()
    public val units: List<PublicationUnit> get() = acquisition.units
    public val manifests: List<ContentManifest> get() = units.map { it.manifestRevisions.single() }
    public val representations: List<ContentRepresentation> get() = manifests.map { it.representations.single() }
    public val unit: PublicationUnit get() = singleUnit()
    public val manifest: ContentManifest get() = unit.manifestRevisions.single()
    public val representation: ContentRepresentation get() = manifest.representations.single()
    public val readingScopes: List<ReadingScope>
        get() = units.map { unit ->
            ReadingScope(
                schemaVersion = ReadingScope.CURRENT_SCHEMA_VERSION,
                publicationId = publicationDraft.key,
                acquisitionId = acquisition.id,
                unitId = unit.key,
                contentRevision = unit.manifestRevisions.single().contentRevision,
            )
        }
    public val readingScope: ReadingScope
        get() = readingScopes.also { singleUnit() }.single()

    private fun singleUnit(): PublicationUnit = checkNotNull(units.singleOrNull()) {
        "The acquisition has ${units.size} units; use the plural accessors"
    }

    init {
        publicationDraft.validate()
        require(publicationDraft.acquisitions.size == 1) { "Acquisition draft must contain exactly one acquisition" }
        require(acquisition.units.isNotEmpty()) { "Acquisition draft must contain at least one unit" }
        acquisition.units.forEach { unit ->
            require(unit.manifestRevisions.size == 1) { "Acquisition draft units must contain exactly one manifest" }
            require(unit.manifestRevisions.single().representations.size == 1) {
                "Acquisition draft manifests must contain exactly one representation"
            }
        }
        require(publishedBlobs.isNotEmpty()) { "Acquisition must publish at least one blob" }
        require(publishedBlobs.map { it.commitToken }.distinct().size == publishedBlobs.size) {
            "Published blob receipts must be unique"
        }
        val expected = manifests.flatMapTo(linkedSetOf()) { manifest -> manifest.referencedBlobs.map { it.blobId } }
        val actual = publishedBlobs.mapTo(linkedSetOf()) { it.reference.blobId }
        require(actual == expected) { "Published blob receipts must exactly cover the manifest" }
    }
}

/** Cross-platform deterministic identities for local acquisition artifacts and locators. */
public class LocalAcquisitionIdentityDeriver(
    private val namespace: MigrationNamespaceId = DEFAULT_LOCAL_ACQUISITION_NAMESPACE,
) {
    public fun acquisitionId(target: LocalAcquisitionTarget, format: LocalContentFormat): String =
        derive(target, format, "acquisition")

    public fun unitId(target: LocalAcquisitionTarget, format: LocalContentFormat): String =
        derive(target, format, "unit")

    public fun representationId(target: LocalAcquisitionTarget, format: LocalContentFormat): String =
        derive(target, format, "representation")

    /** Deterministic host grant paired atomically with the acquisition and its manifest. */
    public fun rightsGrantId(target: LocalAcquisitionTarget, format: LocalContentFormat): String =
        derive(target, format, "rights-grant")

    public fun resourceId(
        target: LocalAcquisitionTarget,
        format: LocalContentFormat,
        logicalPath: String,
    ): String = "resource-${derive(target, format, "resource", logicalPath)}"

    /**
     * Plans an immutable blob identity before a body is staged. Including every authoritative
     * blob-reference scalar prevents a changed body or media declaration from reusing an existing
     * immutable id while still making an exact acquisition replay deterministic.
     */
    internal fun blobId(
        target: LocalAcquisitionTarget,
        format: LocalContentFormat,
        logicalPath: String,
        plaintextDigest: String,
        byteSize: Long,
        mediaType: String,
    ): String = derive(
        target,
        format,
        "blob",
        logicalPath,
        plaintextDigest,
        byteSize.toString(),
        mediaType,
    )

    public fun blockId(target: LocalAcquisitionTarget, contentDigest: String, occurrence: Int): String =
        "block-${derive(target, LocalContentFormat.PLAIN_TEXT, "block", contentDigest, occurrence.toString())}"

    public fun chapterId(target: LocalAcquisitionTarget, title: String, occurrence: Int): String =
        "chapter-${derive(target, LocalContentFormat.PLAIN_TEXT, "chapter", title, occurrence.toString())}"

    public fun spineId(target: LocalAcquisitionTarget, manifestIdRef: String, occurrence: Int): String =
        "spine-${derive(target, LocalContentFormat.EPUB, "spine", manifestIdRef, occurrence.toString())}"

    public fun manifestId(
        target: LocalAcquisitionTarget,
        format: LocalContentFormat,
        contentDigest: String,
    ): String = derive(
        target,
        format,
        "manifest",
        target.contentRevision.toString(),
        contentDigest,
    )

    // ---- Chapter-seeded identities of a split text (docs/architecture/0009 section 3.2) ----
    //
    // A chapter seed is "<sha256 of the chapter text>:<occurrence>", where the occurrence counts the
    // chapters with identical text before it ([chapterSeed]). The unit id derives from the target
    // (its publication key and its full import id, which includes the plan) and the seed, never from
    // ordinal or title. The same file cut the same way gives the same unit ids on every device; another
    // plan is another publication and gets other unit ids, because the content store keeps `unit_id`
    // unique across all publications and progress is keyed by unit uuid, so two books must not share one.
    // Block ids are not keys of the store and stay plan-independent ([TextSplitPlan.baseImportId]), so a
    // reading position can be carried to a re-split of the same text.

    /** The seed of the chapter whose text has the SHA-256 hex [chapterTextDigest] and [occurrence]. */
    public fun chapterSeed(chapterTextDigest: String, occurrence: Int): String {
        require(occurrence >= 0) { "Chapter occurrence must be non-negative" }
        return "$chapterTextDigest:$occurrence"
    }

    /**
     * The unit id of a split chapter: of the target (publication key and full import id, plan
     * included), the format and the seed. Not of the ordinal or the title.
     */
    public fun unitId(target: LocalAcquisitionTarget, format: LocalContentFormat, chapterSeed: String): String =
        derive(target, format, "chapter-unit", chapterSeed)

    public fun representationId(
        target: LocalAcquisitionTarget,
        format: LocalContentFormat,
        chapterSeed: String,
    ): String = derive(target, format, "representation", chapterSeed)

    public fun manifestId(
        target: LocalAcquisitionTarget,
        format: LocalContentFormat,
        contentDigest: String,
        chapterSeed: String,
    ): String = derive(
        target,
        format,
        "manifest",
        target.contentRevision.toString(),
        contentDigest,
        chapterSeed,
    )

    /**
     * The seed of the EPUB chapter of the spine documents [firstSpineIndex] to [lastSpineIndex], whose
     * first document's body has the SHA-256 hex [firstDocumentDigest]. The unit, representation and
     * manifest ids of an EPUB chapter derive from it ([unitId], [representationId], [manifestId]).
     */
    public fun epubChapterSeed(firstSpineIndex: Int, lastSpineIndex: Int, firstDocumentDigest: String): String {
        require(firstSpineIndex >= 0 && lastSpineIndex >= firstSpineIndex) { "EPUB chapter range is invalid" }
        return "epub:$firstSpineIndex-$lastSpineIndex:$firstDocumentDigest"
    }

    /** The logical path of the blob of a split chapter, for [resourceId]. */
    public fun chapterLogicalPath(chapterSeed: String): String =
        "chapters/${Sha256.hex(chapterSeed.encodeToByteArray())}.txt"

    /** The id of a locator block of a split chapter: of the block's text and its occurrence in the chapter. */
    public fun blockId(
        target: LocalAcquisitionTarget,
        chapterSeed: String,
        contentDigest: String,
        occurrence: Int,
    ): String = "block-${deriveFileScoped(
        target,
        LocalContentFormat.PLAIN_TEXT,
        "chapter-block",
        chapterSeed,
        contentDigest,
        occurrence.toString(),
    )}"

    /** The id of the [dev.shinsou.kmp.content.acquisition.TextChapter] of a split chapter. */
    public fun chapterId(target: LocalAcquisitionTarget, chapterSeed: String): String =
        "chapter-${deriveFileScoped(target, LocalContentFormat.PLAIN_TEXT, "chapter", chapterSeed)}"

    private fun deriveFileScoped(
        target: LocalAcquisitionTarget,
        format: LocalContentFormat,
        role: String,
        vararg parts: String,
    ): String = canonicalUuid(
        buildList {
            add(IDENTITY_SCHEMA)
            add(format.name)
            add(role)
            add(TextSplitPlan.baseImportId(target.stableImportId))
            addAll(parts)
        },
    )

    private fun derive(
        target: LocalAcquisitionTarget,
        format: LocalContentFormat,
        role: String,
        vararg parts: String,
    ): String {
        val fields = buildList {
            add(IDENTITY_SCHEMA)
            add(format.name)
            add(role)
            add(target.publicationKey.value)
            add(target.stableImportId)
            addAll(parts)
        }
        return canonicalUuid(fields)
    }

    private fun canonicalUuid(fields: List<String>): String {
        val canonicalName = buildString {
            fields.forEach { field ->
                append(field.encodeToByteArray().size)
                append(':')
                append(field)
            }
        }
        return Rfc9562UuidV5.derive(namespace, canonicalName)
    }

    private companion object {
        const val IDENTITY_SCHEMA: String = "shinsou-local-acquisition-v1"
    }
}

public val DEFAULT_LOCAL_ACQUISITION_NAMESPACE: MigrationNamespaceId =
    MigrationNamespaceId("78549f68-401f-5aac-9c08-7f11faf4af50")

private const val MAX_STABLE_IMPORT_ID_LENGTH: Int = 4096
private const val MAX_TITLE_LENGTH: Int = 4096
