package dev.shinsou.kmp.content.acquisition

import dev.shinsou.kmp.content.blob.BlobPublishReceipt
import dev.shinsou.kmp.content.blob.ImportScratchSession
import dev.shinsou.kmp.content.blob.claimOrPublish
import dev.shinsou.kmp.domain.content.BlobRef
import dev.shinsou.kmp.content.blob.ContentBlobStore
import dev.shinsou.kmp.domain.content.ContentManifest
import dev.shinsou.kmp.content.blob.ContentManifestOwner
import dev.shinsou.kmp.domain.content.ContentRepresentation
import dev.shinsou.kmp.domain.content.EpubEncryption
import dev.shinsou.kmp.domain.content.EpubEncryptionDescriptor
import dev.shinsou.kmp.domain.content.EpubPackage
import dev.shinsou.kmp.domain.content.EpubPackageCssDependency
import dev.shinsou.kmp.domain.content.EpubPackageCssReference
import dev.shinsou.kmp.domain.content.EpubPackageDocumentMetadata
import dev.shinsou.kmp.domain.content.EpubPackageManifestItem
import dev.shinsou.kmp.domain.content.EpubPackageNavigationDocument
import dev.shinsou.kmp.domain.content.EpubPackageNavigationKind
import dev.shinsou.kmp.domain.content.EpubPackageNavigationPoint
import dev.shinsou.kmp.domain.content.EpubRendition
import dev.shinsou.kmp.domain.content.EpubResource
import dev.shinsou.kmp.domain.content.EpubSpineDocument
import dev.shinsou.kmp.domain.content.ExternalEpubSpine
import dev.shinsou.kmp.domain.content.ExternalEpubSpineMetadata
import dev.shinsou.kmp.domain.content.ImageProgression
import dev.shinsou.kmp.domain.content.MAX_CONTENT_METADATA_JSON_CHARS
import dev.shinsou.kmp.domain.content.MAX_EPUB_AUXILIARY_GRAPH_ENTRIES
import dev.shinsou.kmp.content.blob.ManifestAttachment
import dev.shinsou.kmp.domain.content.ResourceRef
import dev.shinsou.kmp.domain.model.Acquisition
import dev.shinsou.kmp.domain.model.AcquisitionOrigin
import dev.shinsou.kmp.domain.model.Publication
import dev.shinsou.kmp.domain.model.PublicationUnit
import dev.shinsou.kmp.domain.model.UnitKey
import dev.shinsou.kmp.crypto.Sha256
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okio.Buffer
import okio.HashingSink
import okio.blackholeSink

public class EpubAcquisitionRequest(
    public val target: LocalAcquisitionTarget,
    public val archiveSource: EpubArchiveSource,
) {
    /** Source-compatible small/in-memory input. No defensive whole-archive copy is made. */
    public constructor(target: LocalAcquisitionTarget, archiveBytes: ByteArray) :
        this(target, ByteArrayEpubArchiveSource(archiveBytes))

    public val archiveByteSize: Long get() = archiveSource.byteSize

    /** Compatibility view. Large-source callers should keep using [archiveSource]. */
    public val archiveBytes: ByteArray
        get() {
            (archiveSource as? ByteArrayEpubArchiveSource)?.let { return it.unsafeArray() }
            require(archiveSource.byteSize <= Int.MAX_VALUE) { "EPUB archive cannot fit in a ByteArray" }
            val output = ByteArray(archiveSource.byteSize.toInt())
            var offset = 0
            while (offset < output.size) {
                val count = minOf(EPUB_ARCHIVE_WRITE_CHUNK_BYTES, output.size - offset)
                val chunk = archiveSource.read(offset.toLong(), count)
                require(chunk.size == count) { "EPUB source returned a truncated read" }
                chunk.copyInto(output, offset)
                offset += count
            }
            return output
        }
}

/** This metadata with only the first of its manifest and spine declarations and none of its stylesheets and navigation: its identity. */
internal fun EpubPackageMetadata.identityOnly(): EpubPackageMetadata = copy(
    manifest = manifest.take(1),
    spine = spine.take(1),
    cssDependencies = emptyList(),
    navigation = emptyList(),
)

/** Lossless OPF declaration retained alongside the content manifest's resolved resource graph. */
public data class EpubManifestDeclaration(
    val manifestIdRef: String,
    val declaredHref: String,
    val resolvedHref: String,
    val resourceId: String,
    val mediaType: String,
    val properties: Set<String>,
    val fallbackIdRef: String? = null,
    val mediaOverlayIdRef: String? = null,
)

public data class EpubSpineDeclaration(
    val manifestIdRef: String,
    val resourceId: String,
    val resolvedHref: String,
    val linear: Boolean,
    val properties: Set<String>,
)

public data class EpubCssReference(
    val declaredReference: String,
    val resolvedHref: String?,
    val external: Boolean,
)

public data class EpubCssDependencyGraph(
    val stylesheetHref: String,
    val references: List<EpubCssReference>,
)

public enum class EpubNavigationKind {
    EPUB3_NAV,
    NCX,
}

public data class EpubNavigationPoint(
    val label: String,
    val declaredHref: String,
    val resolvedHref: String?,
    val resourceId: String?,
    val fragment: String?,
    /** Nesting depth below the top level of the navigation document; null for a top-level point. */
    val level: Int? = null,
)

public data class EpubNavigationMap(
    val kind: EpubNavigationKind,
    val documentResourceId: String,
    val documentHref: String,
    val points: List<EpubNavigationPoint>,
)

public data class EpubPackageMetadata(
    val packageDocumentHref: String,
    val uniqueIdentifier: String?,
    val title: String?,
    val language: String?,
    val manifest: List<EpubManifestDeclaration>,
    val spine: List<EpubSpineDeclaration>,
    val cssDependencies: List<EpubCssDependencyGraph>,
    val navigation: List<EpubNavigationMap>,
    val packageVersion: String? = null,
    val uniqueIdentifierIdRef: String? = null,
    val spineTocManifestIdRef: String? = null,
    val pageProgressionDirection: String? = null,
) {
    init {
        require(manifest.isNotEmpty()) { "EPUB metadata requires manifest declarations" }
        require(spine.isNotEmpty()) { "EPUB metadata requires spine declarations" }
        require(manifest.map(EpubManifestDeclaration::manifestIdRef).distinct().size == manifest.size) {
            "EPUB manifest declaration ids must be unique"
        }
    }
}

/**
 * Fully parsed, digest-verified and persistence-preflighted EPUB plan.
 *
 * Creating this value never opens a blob stage. The extension boundary can therefore compare and
 * remap its untrusted remote graph against [previewRepresentation] before granting offline storage
 * or making any body visible.
 */
public class PreparedEpubAcquisition internal constructor(
    internal val serviceToken: Any,
    internal val target: LocalAcquisitionTarget,
    internal val archiveSource: EpubArchiveSource,
    internal val entries: List<EpubArchiveEntry>,
    internal val archiveReference: BlobRef,
    internal val referencesByPath: Map<String, BlobRef>,
    internal val aggregateDigest: String,
    /** What publishing the whole book as one unit stores; null when that would be over the persistence limit ([wholeBookRejection] says so). */
    internal val previewPublicationDraft: Publication?,
    internal val wholeBookRejection: EpubAcquisitionException.InvalidPackage?,
    previewRepresentation: ContentRepresentation.EpubSpine,
    metadata: EpubPackageMetadata,
    internal val offlineByteCount: Long,
) {
    public var previewRepresentation: ContentRepresentation.EpubSpine = previewRepresentation
        private set

    public var metadata: EpubPackageMetadata = metadata
        private set

    /**
     * Whether the graph and the declarations of the whole book were let go ([shedForPublishing]): what is left publishes the entries of a split
     * whose chapters keep their metadata in blobs, and nothing else may go on from this preparation (a later attempt prepares the file again).
     */
    public var shed: Boolean = false
        private set

    /**
     * Lets go of the package graph and the declarations of the whole book (docs/architecture/0011 section 6.2: tens of megabytes for 50,000
     * documents) once the metadata blobs of a split are published: they are replaced by the package document and the first spine document,
     * which is all a published split still names of them.
     */
    internal fun shedForPublishing() {
        if (shed) return
        val graph = previewRepresentation.packageGraph
        val first = previewRepresentation.documents.first()
        val kept = setOf(graph.packageDocumentId, first.resourceId)
        val slim = try {
            val resources = graph.resources.filter { it.id in kept }
            val manifest = graph.manifest.filter { it.resourceId in kept }.map { it.copy(fallbackIdRef = null, mediaOverlayIdRef = null) }
            ContentRepresentation.EpubSpine(
                representationId = previewRepresentation.representationId,
                packageGraph = EpubPackage(
                    archive = graph.archive,
                    packageDocumentId = graph.packageDocumentId,
                    resources = resources,
                    renditions = graph.renditions,
                    packageMetadata = graph.packageMetadata,
                    manifest = manifest,
                ),
                documents = listOf(first.copy(manifestIdRef = first.manifestIdRef?.takeIf { id -> manifest.any { it.manifestIdRef == id } })),
            )
        } catch (expected: IllegalArgumentException) {
            // A graph the model does not take cut down: it is kept, which costs memory and nothing else.
            null
        }
        slim?.let {
            previewRepresentation = it
            metadata = metadata.identityOnly()
            shed = true
        }
    }

    /**
     * Why [EpubAcquisitionService.prepareSplit] could not cut the book into chapters that fit the store, when it tried and could not (a
     * chapter whose manifest is more than one stored row holds): what publishing the book as one unit says besides its own limit.
     */
    internal var splitFailure: String? = null

    /**
     * Whether the book has more metadata than its chapters may keep in their rows ([EpubSplitBudget.maximumTotalChars]): it is cut into
     * chapters whose package graphs are kept in metadata blobs ([ExternalEpubSpine]; docs/architecture/0011 section 6.2). Decided by
     * [EpubAcquisitionService.prepare] from what the package declares, so the same file always takes the same way.
     */
    public var externalMetadata: Boolean = false
        internal set

    /**
     * The entries by href (the last of an href, as an association of them by it keeps), keyed by the graph's own href strings: for what
     * reads the bodies of a book of 50,000 entries (docs/architecture/0011 section 6.2). Made for each reader, not kept.
     */
    internal fun entriesByHref(): Map<String, EpubArchiveEntry> {
        val resources = previewRepresentation.packageGraph.resources
        val aligned = resources.size == entries.size
        val byHref = HashMap<String, EpubArchiveEntry>(entries.size * 2)
        entries.forEachIndexed { index, entry ->
            val href = archiveHref(entry.path)
            byHref[resources.getOrNull(index)?.href?.takeIf { aligned && it == href } ?: href] = entry
        }
        return byHref
    }

    /** The SHA-256 (lowercase hex) of the EPUB file: what its import ids ([epubRichBaseImportId], [epubTextBaseImportId]) are made of. */
    public val archiveSha256: String get() = archiveReference.plaintextDigest

    /** What publishing it writes to the store: the archive (kept) and every entry expanded; what the free disk is checked against. */
    public val offlineBytes: Long get() = offlineByteCount

    /** The size of the archive file. */
    public val archiveBytes: Long get() = archiveSource.byteSize

    /** The bytes of the spine documents (the markup of the book), which is what a rich text of it is made of. */
    public val markupBytes: Long
        get() {
            val sizes = entries.associate { archiveHref(it.path) to it.byteSize }
            return previewRepresentation.documents.sumOf { sizes[it.href] ?: 0L }
        }
}

/** What [EpubAcquisitionService.inspect] learned of an EPUB package: its [metadata] and the chapters its navigation gives. */
public class EpubInspection internal constructor(
    public val metadata: EpubPackageMetadata,
    private val documentByteSizes: List<Long>,
) {
    /** The chapters the navigation gives; one chapter when it gives none. */
    public val navigationSplitPlan: EpubSplitPlan get() = EpubSplitPlan.fromPackage(metadata, documentByteSizes)
}

/**
 * The pictures a rich book shows ([EpubAcquisitionService.acquireRich]): the package resources by href, which name the blob of
 * each picture, and [read], which gives the bytes of one when its blob has to be written (null: not available).
 */
public class RichPackagePictures(
    public val resources: Map<String, EpubResource>,
    public val read: (href: String) -> ByteArray?,
) {
    /**
     * Writes the blob of the picture at `href` to the store as `reference` says, without holding the picture (for a book whose
     * pictures may be large); null: [read] gives it whole.
     */
    internal var publish: ((href: String, reference: BlobRef) -> BlobPublishReceipt)? = null
        private set

    internal fun withPublish(publish: (href: String, reference: BlobRef) -> BlobPublishReceipt): RichPackagePictures =
        RichPackagePictures(resources, read).also { it.publish = publish }
}

/**
 * A prepared EPUB cut into chapters ([EpubAcquisitionService.prepareSplit]): the plan it was cut by, the
 * target it is published under, and the publication draft of all its units. Nothing is published yet.
 */
public class PreparedEpubSplit internal constructor(
    internal val serviceToken: Any,
    internal val prepared: PreparedEpubAcquisition,
    public val plan: EpubSplitPlan,
    public val target: LocalAcquisitionTarget,
    internal val publicationDraft: Publication,
    internal val measure: SplitMeasure,
) {
    /** The metadata blobs of a split whose chapters keep their package graphs in blobs ([ExternalEpubSpine]); null for every other. */
    internal val external: ExternalSplitMetadata? get() = measure.external

    public val unitCount: Int get() = plan.chapters.size

    /** Whether the chapters keep their package graphs in metadata blobs ([ExternalEpubSpine]). */
    public val keepsMetadataInBlobs: Boolean get() = external != null

    /** The characters of the stored manifests of all the chapters, as the store measures them. */
    public val metadataChars: Long get() = measure.metadataChars

    /** How many chapters have a package graph cut down to what they need (the others keep every resource). */
    public val prunedUnitCount: Int get() = measure.prunedUnitCount

    internal val referencedHrefs: Set<String> get() = measure.referencedHrefs
    internal val offlineByteCount: Long get() = measure.offlineByteCount
}

internal class SplitMeasure(
    val referencedHrefs: Set<String>,
    val offlineByteCount: Long,
    val metadataChars: Long,
    val prunedUnitCount: Int,
    /** The metadata blobs of the chapters, when they keep their package graphs in blobs (docs/architecture/0011 section 6.2). */
    val external: ExternalSplitMetadata? = null,
)

/**
 * What the metadata of a split EPUB may take in the content store: [maximumRowChars] for each stored
 * row (a manifest, the outline of the publication; the store's own limit), and [maximumTotalChars] for
 * the manifests of all chapters together, which a read of the whole publication decodes at once.
 */
public class EpubSplitBudget(
    public val maximumRowChars: Int = MAX_CONTENT_METADATA_JSON_CHARS,
    public val maximumTotalChars: Long = DEFAULT_EPUB_SPLIT_TOTAL_METADATA_CHARS,
) {
    init {
        require(maximumRowChars > 0 && maximumTotalChars > 0) { "The EPUB split budget must be positive" }
    }
}

/** What all chapter manifests of one split EPUB may take together: four times the limit of one row. */
public const val DEFAULT_EPUB_SPLIT_TOTAL_METADATA_CHARS: Long = 16_000_000L

/** Parses a complete OCF/OPF graph and publishes the archive plus every exact expanded resource. */
public class EpubAcquisitionService(
    private val blobStore: ContentBlobStore,
    private val archiveExtractor: EpubArchiveExtractor,
    private val identityDeriver: LocalAcquisitionIdentityDeriver = LocalAcquisitionIdentityDeriver(),
    private val policy: EpubAcquisitionPolicy = EpubAcquisitionPolicy(),
    private val authorizeOfflineStore: (byteCount: Long) -> Unit = {},
    private val splitBudget: EpubSplitBudget = EpubSplitBudget(),
) {
    private val preparationToken: Any = Any()

    public fun acquire(request: EpubAcquisitionRequest): ContentAcquisitionResult<EpubPackageMetadata> =
        publish(prepare(request))

    /** The archive's entries (bounded, not expanded) and the package they hold (the parts read whole: container, OPF, navigation, CSS). */
    private class ParsedArchive(val entries: List<EpubArchiveEntry>, val parsed: ParsedEpub)

    private fun parseArchive(request: EpubAcquisitionRequest): ParsedArchive {
        val entries = extractEntries(request.archiveSource)
        val parsed = try {
            parsePackage(request.target, entries, request.archiveSource.byteSize)
        } catch (error: EpubAcquisitionException) {
            throw error
        } catch (error: IllegalArgumentException) {
            throw EpubAcquisitionException.InvalidPackage(
                error.message ?: "EPUB package metadata is invalid",
            )
        }
        return ParsedArchive(entries, parsed)
    }

    /** The bounded entries of [archive]: what the extractor gives, within the limits and the blob store's. */
    private fun extractEntries(archive: EpubArchiveSource): List<EpubArchiveEntry> {
        requireArchive(archive.byteSize in 1..policy.archiveLimits.maximumArchiveBytes) { "EPUB archive exceeds the configured size limit" }
        val extracted = try {
            archiveExtractor.extract(archive, policy.archiveLimits)
        } catch (error: EpubAcquisitionException) {
            throw error
        } catch (error: IllegalArgumentException) {
            throw EpubAcquisitionException.InvalidArchive(error.message ?: "EPUB archive extraction failed")
        }
        val entries = validateArchiveEntries(archive.byteSize, extracted, policy.archiveLimits)
        val maximumBody = minOf(blobStore.maximumBlobSizeBytes, policy.maximumBodyBytes)
        requireArchive(archive.byteSize <= maximumBody && entries.none { it.byteSize > maximumBody }) {
            "EPUB package contains a body larger than the configured blob-store limit"
        }
        return entries
    }

    /**
     * What the package says of itself (title, chapters of its navigation), without hashing any entry: the parts read
     * whole are parsed, every other entry is only bounded. For a book too large to be hashed twice (an import that asks
     * what it is before it imports it, docs/architecture/0011 stage S6).
     */
    public fun inspect(request: EpubAcquisitionRequest): EpubInspection {
        val archive = parseArchive(request)
        val metadata = buildMetadata(archive.parsed)
        val sizeByHref = archive.entries.associate { archiveHref(it.path) to it.byteSize }
        return EpubInspection(metadata, metadata.spine.map { sizeByHref[it.resolvedHref] ?: 0L })
    }

    /** The refusal of publishing the book whole: its own reason, and why it was not cut into chapters either, when that was tried. */
    private fun PreparedEpubAcquisition.wholeBookRefusal(): EpubAcquisitionException.PersistenceLimitExceeded {
        val reason = checkNotNull(wholeBookRejection)
        val tried = splitFailure ?: return reason as? EpubAcquisitionException.PersistenceLimitExceeded
            ?: EpubAcquisitionException.PersistenceLimitExceeded(reason.message.orEmpty())
        return EpubAcquisitionException.PersistenceLimitExceeded("${reason.message}; $tried")
    }

    /** Parses, hashes and preflights the complete graph without beginning or publishing a stage. */
    public fun prepare(request: EpubAcquisitionRequest): PreparedEpubAcquisition {
        val archive = request.archiveSource
        val (entries, parsed) = parseArchive(request).let { it.entries to it.parsed }
        // Before any entry is hashed: a book whose metadata cannot be kept in the rows of its chapters keeps it in blobs.
        val externalMetadata = needsExternalMetadata(entries, parsed)

        val unsupportedAlgorithms = parsed.encryption.map(EpubEncryptionDescriptor::algorithm).toSet() -
            policy.supportedEncryptionAlgorithms
        if (unsupportedAlgorithms.isNotEmpty()) {
            throw EpubAcquisitionException.UnsupportedEncryption(unsupportedAlgorithms)
        }

        // Nothing is published until the archive, OCF, OPF, spine, paths and encryption policy
        // have all passed their common-code validation.
        val offlineBytes = entries.fold(archive.byteSize) { total, entry ->
            require(total <= Long.MAX_VALUE - entry.byteSize) { "EPUB offline size overflows" }
            total + entry.byteSize
        }
        val archiveReference = plannedBlobRef(
            target = request.target,
            logicalPath = EPUB_ARCHIVE_LOGICAL_PATH,
            byteSize = archive.byteSize,
            mediaType = EPUB_ARCHIVE_MEDIA_TYPE,
            plaintextDigest = digestArchive(archive),
        )
        val referencesByPath = LinkedHashMap<String, BlobRef>(entries.size)
        entries.forEach { entry ->
            val mediaType = parsed.mediaTypes.getValue(entry.path)
            referencesByPath[entry.path] = plannedBlobRef(
                target = request.target,
                logicalPath = entry.path,
                byteSize = entry.byteSize,
                mediaType = mediaType,
                // One expansion hashes the entry and checks its size and CRC-32 (the parse of a package part did it already, then
                // the digest is kept); publishing is the second.
                plaintextDigest = entry.sha256Hex(),
            )
        }
        val packageGraph = buildPackageGraph(
            archive = archiveReference,
            entries = entries,
            parsed = parsed,
            blobsByPath = referencesByPath,
        )
        val representation = buildRepresentation(request.target, parsed, packageGraph)
        val aggregateDigest = Sha256.hex(buildAggregateDigestInput(archiveReference, referencesByPath))
        val declaredSize = sequenceOf(archiveReference)
            .plus(referencesByPath.values.asSequence())
            .distinctBy { it.blobId }
            .fold(0L) { total, blob ->
                require(total <= Long.MAX_VALUE - blob.byteSize) { "EPUB declared size overflows" }
                total + blob.byteSize
            }
        require(declaredSize == offlineBytes) { "EPUB planned blob identities changed aggregate size" }
        // A book too large for one stored row is still a book: it is stored by chapter, each with a manifest of its own, and only
        // publishing it whole is refused (with this reason).
        var wholeBookRejection: EpubAcquisitionException.InvalidPackage? = null
        val publicationDraft = try {
            preflightPersistedGraph(
                target = request.target,
                representation = representation,
                aggregateDigest = aggregateDigest,
                declaredSize = declaredSize,
            )
        } catch (limit: EpubAcquisitionException.PersistenceLimitExceeded) {
            wholeBookRejection = limit
            null
        }
        return PreparedEpubAcquisition(
            serviceToken = preparationToken,
            target = request.target,
            archiveSource = archive,
            entries = entries.toList(),
            archiveReference = archiveReference,
            referencesByPath = referencesByPath.toMap(),
            aggregateDigest = aggregateDigest,
            previewPublicationDraft = publicationDraft,
            wholeBookRejection = wholeBookRejection,
            previewRepresentation = representation,
            metadata = buildMetadata(parsed),
            offlineByteCount = offlineBytes,
        ).also { it.externalMetadata = externalMetadata }
    }

    /**
     * Publishes only a graph whose complete final shape has already passed persistence admission.
     * [representation] may remap host-visible EPUB ids, but its authoritative href-to-body mapping
     * must remain exactly the one verified from the archive during [prepare].
     */
    public fun publish(
        prepared: PreparedEpubAcquisition,
        representation: ContentRepresentation.EpubSpine = prepared.previewRepresentation,
        /** What the offline store is authorized by; the caller whose rights depend on the plan gives it here. */
        authorizeOfflineStore: (byteCount: Long) -> Unit = this.authorizeOfflineStore,
    ): ContentAcquisitionResult<EpubPackageMetadata> {
        require(prepared.serviceToken === preparationToken) {
            "Prepared EPUB acquisition belongs to another service instance"
        }
        validatePreparedBodyGraph(prepared, representation)
        val publicationDraft = if (representation === prepared.previewRepresentation) {
            prepared.previewPublicationDraft ?: throw prepared.wholeBookRefusal()
        } else {
            preflightPersistedGraph(
                target = prepared.target,
                representation = representation,
                aggregateDigest = prepared.aggregateDigest,
                declaredSize = prepared.offlineByteCount,
            )
        }
        authorizeOfflineStore(prepared.offlineByteCount)

        val receipts = ArrayList<BlobPublishReceipt>(prepared.entries.size + 1)
        var published = false
        try {
            receipts += blobStore.claimOrPublish(prepared.archiveReference) {
                publishArchive(prepared.archiveSource, prepared.archiveReference)
            }
            prepared.entries.forEach { entry ->
                val reference = prepared.referencesByPath.getValue(entry.path)
                receipts += blobStore.claimOrPublish(reference) { publishEntry(entry, reference) }
            }
            published = true
        } finally {
            // A failure partway (cancellation too, which goes on) gives up what was published:
            // the blobs have fixed ids, and a receipt left pending would refuse the next import.
            if (!published) blobStore.releasePendingReceipts(receipts)
        }
        return ContentAcquisitionResult(
            publicationDraft = publicationDraft,
            metadata = prepared.metadata,
            publishedBlobs = receipts,
        )
    }

    /**
     * Cuts a prepared EPUB into chapters (docs/architecture/0009 section 3.7): one unit per chapter of
     * [plan] (by default the plan its navigation gives, [EpubSplitPlan.fromPackage]), each with its own
     * manifest of an EPUB spine of its documents and a package graph cut to what they need
     * ([EpubUnitGraphs]). Resource and blob identities stay those of the prepared (unsplit) target, so
     * the chapters share their blobs, and a book imported before it was split shares them with its
     * split version. [targetFor] gives the target of a plan: its import id is
     * [EpubSplitPlan.splitImportId] of the file's, its publication key derives from that, and the unit,
     * representation, manifest and spine ids of the chapters derive from it.
     *
     * The stored metadata is measured first ([EpubSplitBudget]). A plan that does not fit is cut down
     * by joining neighbouring chapters until it does. Null, with nothing written, when the book has fewer
     * than two chapters, or when even one chapter's manifest is over the row limit (joining would not
     * help); the caller then publishes the book as one unit ([publish]), which reports that limit as
     * it always did.
     */
    public fun prepareSplit(
        prepared: PreparedEpubAcquisition,
        targetFor: (EpubSplitPlan) -> LocalAcquisitionTarget,
        plan: EpubSplitPlan? = null,
    ): PreparedEpubSplit? {
        require(prepared.serviceToken === preparationToken) {
            "Prepared EPUB acquisition belongs to another service instance"
        }
        val documents = prepared.previewRepresentation.documents
        var current = plan ?: EpubSplitPlan.fromPackage(prepared.metadata, documentByteSizes(prepared))
        current.validateAgainst(documents.size)
        val graphs = EpubUnitGraphs(
            prepared.entries,
            prepared.previewRepresentation.packageGraph,
            policy.archiveLimits.maximumXmlBytes,
        )
        // More metadata than the rows of its chapters hold (docs/architecture/0011 section 6.2): the graphs go to blobs, and the rows keep what
        // has to be known without them. Nothing of the inline way is tried, so a book takes the same way every time.
        if (prepared.externalMetadata) return prepareExternalSplit(prepared, current, targetFor, graphs)
        var split: PreparedEpubSplit? = null
        var attempts = 0
        while (split == null && current.chapters.size >= 2) {
            current = when (val attempt = buildSplit(prepared, current, targetFor(current), graphs)) {
                is SplitAttempt.Fits -> current.also { split = attempt.split }
                // One chapter's manifest is over the row limit: joining chapters only makes it bigger, so that chapter is cut into more (by its
                // spine documents), unless it is one document, or the plan has been refined as far as it goes.
                is SplitAttempt.RowTooLarge -> attempt.refine(current, attempts++) ?: run {
                    prepared.splitFailure = attempt.describe(prepared)
                    EpubSplitPlan.single(documents.size)
                }
                SplitAttempt.TooMuchMetadata -> current.mergedPairs()
            }
        }
        return split ?: externalFallback(prepared, plan, targetFor, graphs)
    }

    /**
     * A book the rows cannot hold however it is cut, and that is too large to be published whole, was refused before there were metadata
     * blobs; it is cut with them now (the plan it was asked with, which nothing has stored). Null when it fits as one unit after all, or
     * when it does not fit even so (the whole book's refusal says why).
     */
    private fun externalFallback(
        prepared: PreparedEpubAcquisition,
        plan: EpubSplitPlan?,
        targetFor: (EpubSplitPlan) -> LocalAcquisitionTarget,
        graphs: EpubUnitGraphs,
    ): PreparedEpubSplit? {
        if (prepared.wholeBookRejection == null) return null
        val firstPlan = plan ?: EpubSplitPlan.fromPackage(prepared.metadata, documentByteSizes(prepared))
        return try {
            prepareExternalSplit(prepared, firstPlan, targetFor, graphs).also { prepared.splitFailure = null }
        } catch (expected: EpubAcquisitionException.PersistenceLimitExceeded) {
            null
        }
    }

    /**
     * Judges whether the prepared EPUB is plain text and, when it is, reads its text
     * ([analyzeEpubAsPlainText]; docs/architecture/0009 section 3.10). Nothing is published.
     */
    public fun analyzePlainText(
        prepared: PreparedEpubAcquisition,
        cancellationCheckpoint: () -> Unit = {},
    ): EpubTextAnalysis = if (prepared.isLargerThanLegacy()) {
        // Reading the documents of a larger book into memory is stage S7; it is a book of its own layout until then.
        EpubTextAnalysis.Rich(EpubTextRejection.TOO_LARGE)
    } else {
        analyzeEpubAsPlainText(readingBookOf(prepared).plainTextView(), cancellationCheckpoint)
    }

    /**
     * Judges how the prepared EPUB is to be read as text, and reads it ([analyzeEpubForReading];
     * docs/architecture/0010). Nothing is published.
     */
    public fun analyzeForReading(
        prepared: PreparedEpubAcquisition,
        cancellationCheckpoint: () -> Unit = {},
    ): EpubReadingAnalysis = if (prepared.isLargerThanLegacy()) {
        // The rich text of a book whose archive or an entry is over 64 MiB is stage S7: it is read in its own layout until then.
        EpubReadingAnalysis.LayoutRequired(EpubLayoutRequirement.LARGE_BOOK)
    } else {
        analyzeEpubForReading(readingBookOf(prepared), cancellationCheckpoint)
    }

    /**
     * Whether the prepared EPUB is larger than what [analyzeForReading] reads into memory (docs/architecture/0011 stage S6): it is read as
     * rich text with [analyzeLargeForReading], a document at a time, or in its own layout.
     */
    public fun isLarge(prepared: PreparedEpubAcquisition): Boolean = prepared.isLargerThanLegacy()

    /**
     * [analyzeForReading] for a book too large to hold (docs/architecture/0011 stage S7): it is read in two passes, one spine
     * document at a time, and its text and layout are kept in files of [scratch] ([EpubReadingAnalysis.ReadableLarge]; [onClose] runs
     * when the book is closed). A book with a document larger than [EpubAcquisitionPolicy.largeRichDocumentBytes] is read in its own
     * layout ([EpubLayoutRequirement.TOO_LARGE]). Nothing is published. The caller closes a book it gets.
     */
    public fun analyzeLargeForReading(
        prepared: PreparedEpubAcquisition,
        scratch: ImportScratchSession,
        cancellationCheckpoint: () -> Unit = {},
        onClose: () -> Unit = {},
    ): EpubReadingAnalysis = analyzeLargeForReading(prepared, scratch, cancellationCheckpoint, onClose, LargeReadTuning.DEFAULT)

    /** [analyzeLargeForReading] read as [tuning] says (a test makes the limits small, to cut documents where they would not be cut). */
    internal fun analyzeLargeForReading(
        prepared: PreparedEpubAcquisition,
        scratch: ImportScratchSession,
        cancellationCheckpoint: () -> Unit,
        onClose: () -> Unit,
        tuning: LargeReadTuning,
    ): EpubReadingAnalysis = analyzeEpubForReadingInParts(
        readingBookOf(prepared, large = true),
        scratch,
        cancellationCheckpoint,
        onClose,
        tuning.withMaximumDocumentBytes(policy.largeRichDocumentBytes),
    )

    private fun PreparedEpubAcquisition.isLargerThanLegacy(): Boolean {
        require(serviceToken === preparationToken) { "Prepared EPUB acquisition belongs to another service instance" }
        // The archive, each entry and all the entries together are within what they could be before stage S6 (the rich text reading holds
        // the documents of the book, and the extractor of that time refused a book that expanded to more than 512 MiB).
        if (archiveSource.byteSize > policy.legacyBodyBytes || entries.any { it.byteSize > policy.legacyBodyBytes } ||
            entries.sumOf { it.byteSize } > policy.legacyExpandedBytes
        ) {
            return true
        }
        // A spine document larger than a string of it may be held beside the rest of the book is read from a scratch file, as a larger book is;
        // so is a book the markup of which, all of it held at once, is more than the heap takes (docs/reports/0012, second round).
        val spine = metadata.spine.mapTo(HashSet(), EpubSpineDeclaration::resolvedHref)
        val markup = entries.filter { archiveHref(it.path) in spine }
        return markup.any { it.byteSize > policy.heldDocumentBytes } || markup.sumOf { it.byteSize } > policy.heldMarkupTotalBytes
    }

    /**
     * The chapter plans the rich text [book] ([analyzeForReading]) of the prepared EPUB can be cut by
     * ([planRichOutline]): by the book's navigation, by its headings, by the text outline detector; the preferred first.
     * Nothing is published.
     */
    public fun richOutlinePlans(
        prepared: PreparedEpubAcquisition,
        book: RichBookContent,
        cancellationCheckpoint: () -> Unit = {},
    ): RichOutlinePlans {
        require(prepared.serviceToken === preparationToken) {
            "Prepared EPUB acquisition belongs to another service instance"
        }
        val spine = RichSpineInput(
            hrefs = prepared.metadata.spine.map(EpubSpineDeclaration::resolvedHref),
            linear = prepared.metadata.spine.map(EpubSpineDeclaration::linear),
        )
        val navigation = prepared.metadata.navigation.map { map ->
            RichNavigationMap(
                map.kind,
                map.points.map { RichNavigationPoint(it.resolvedHref, it.fragment, it.label, it.level) },
            )
        }
        return planRichOutline(book, spine, navigation, cancellationCheckpoint)
    }

    /**
     * Publishes the rich text [book] ([analyzeForReading]) of the prepared EPUB as one unit per chapter of [plan], whose
     * offsets are those of [RichBook.text] ([richOutlinePlans]). Each chapter has its text, its layout (docs/architecture/0010
     * section 3.4) and the pictures it shows; the pictures are the resources and blobs of the EPUB version of the same
     * file, so that publishing both stores each picture once. [target]'s import id has to be
     * [epubRichBaseImportId] of the file with the plan's `#split-v1:` marker ([TextSplitPlan.splitImportId]).
     */
    public fun acquireRich(
        prepared: PreparedEpubAcquisition,
        book: RichBook,
        plan: TextSplitPlan,
        target: LocalAcquisitionTarget,
    ): ContentAcquisitionResult<TextAcquisitionMetadata> {
        require(prepared.serviceToken === preparationToken) {
            "Prepared EPUB acquisition belongs to another service instance"
        }
        return acquireRich(prepared.archiveSha256, picturesOf(prepared), book, plan, target)
    }

    /**
     * [acquireRich] for a book too large to hold ([EpubReadingAnalysis.ReadableLarge]; docs/architecture/0011 stage S7): its chapters
     * are cut from the layout of the book one at a time, published in two rounds under identities derived from the import so that an
     * import that was interrupted is continued ([TextAcquisitionService.acquireLargeSplit]). [target]'s import id has to be
     * [TextSplitPlan.largeImportId] of the plan on [epubRichBaseImportId] of the file. The plan has to keep every chapter within what a
     * large text's chapter may be ([enforcingLargeTextRules]).
     */
    @Suppress("LongParameterList") // What one publication of a large rich book is made of.
    public fun acquireLargeRich(
        archiveSha256Hex: String,
        pictures: RichPackagePictures,
        book: LargeRichBook,
        plan: TextSplitPlan,
        target: LocalAcquisitionTarget,
        cancellationCheckpoint: () -> Unit = {},
        progress: (chaptersDone: Int, chapterCount: Int) -> Unit = { _, _ -> },
        reused: (reusedChapters: Int) -> Unit = {},
    ): ContentAcquisitionResult<LargeTextAcquisitionMetadata> {
        val expected = plan.largeImportId(epubRichBaseImportId(archiveSha256Hex))
        require(target.stableImportId == expected) { "A rich text target needs the rich import id of the file and its plan" }
        val images = book.images.map { image ->
            requireNotNull(pictures.resources[image.href]) { "A picture of the rich text is not in the package" }.resource
        }
        val input = LargeRichInput(book, images) { index ->
            val reference = images[index].blob
            blobStore.claimOrPublish(reference) {
                val href = book.images[index].href
                pictures.publish?.invoke(href, reference)
                    ?: blobStore.put(reference, requireNotNull(pictures.read(href)) { "A picture of the rich text has no body" })
            }
        }
        return TextAcquisitionService(blobStore, identityDeriver, TextAcquisitionPolicy(), authorizeOfflineStore, cancellationCheckpoint)
            .acquireLargeSplit(target, book.text, SourceTextEncoding.UTF_8, hadByteOrderMark = false, plan, progress, input, reused)
    }

    /** The pictures of the prepared EPUB, as [acquireRich] takes them: its resources, and the bytes of the archive. */
    public fun picturesOf(prepared: PreparedEpubAcquisition, hrefs: Set<String>? = null): RichPackagePictures {
        require(prepared.serviceToken === preparationToken) {
            "Prepared EPUB acquisition belongs to another service instance"
        }
        // Only the pictures a book shows, when it says which ([hrefs]): what is kept of a book of 50,000 entries is those (docs/architecture/0011
        // section 6.2), so the prepared graph can go.
        val bodies = prepared.entriesByHref().let { all -> if (hrefs == null) all else all.filterKeys { it in hrefs } }
        return RichPackagePictures(
            resources = prepared.previewRepresentation.packageGraph.resources
                .let { all -> if (hrefs == null) all else all.filter { it.href in hrefs } }.associateBy { it.href },
            read = { href -> bodies[href]?.bytesWithin(policy.legacyBodyBytes) },
        ).withPublish { href, reference ->
            publishEntry(requireNotNull(bodies[href]) { "A picture of the rich text is not in the package" }, reference)
        }
    }

    /**
     * [acquireRich] for the book [archiveSha256Hex] names, whose pictures are [pictures]: those of an archive that was
     * just read, or those the content store holds already of the EPUB version of the book (a conversion, which copies nothing).
     */
    public fun acquireRich(
        archiveSha256Hex: String,
        pictures: RichPackagePictures,
        book: RichBook,
        plan: TextSplitPlan,
        target: LocalAcquisitionTarget,
    ): ContentAcquisitionResult<TextAcquisitionMetadata> {
        val expected = plan.splitImportId(epubRichBaseImportId(archiveSha256Hex))
        require(target.stableImportId == expected) { "A rich text target needs the rich import id of the file and its plan" }
        val images = book.images.map { image ->
            requireNotNull(pictures.resources[image.href]) { "A picture of the rich text is not in the package" }.resource
        }
        val input = RichSplitInput(book, images) { index ->
            val reference = images[index].blob
            blobStore.claimOrPublish(reference) {
                val body = requireNotNull(pictures.read(book.images[index].href)) { "A picture of the rich text has no body" }
                blobStore.put(reference, body)
            }
        }
        val decoded = DecodedText(book.text, SourceTextEncoding.UTF_8, hadByteOrderMark = false)
        return TextAcquisitionService(blobStore, identityDeriver, TextAcquisitionPolicy(), authorizeOfflineStore)
            .acquireSplit(TextAcquisitionRequest(target, ByteArray(0), decoded = decoded), plan, input)
    }

    /** The prepared EPUB as the reading judgements take it: manifest, spine, direction, language and how to read a resource. */
    internal fun readingBookOf(prepared: PreparedEpubAcquisition, large: Boolean = false): EpubReadingBook {
        require(prepared.serviceToken === preparationToken) {
            "Prepared EPUB acquisition belongs to another service instance"
        }
        val bodies = prepared.entriesByHref()
        val renditions = prepared.previewRepresentation.packageGraph.renditions
        val documents = prepared.previewRepresentation.documents
        fun fixed(layout: String?) = layout.equals("pre-paginated", ignoreCase = true)
        // A resource of a book too large to hold is read whole only when it is no larger than a document may be (a larger one is not
        // there to be read); a picture or a stylesheet is read by its first bytes, and a document is told of its size before it is read.
        val largest = policy.largeRichDocumentBytes
        val text = EpubTextBook(
            resources = prepared.metadata.manifest.map { item ->
                EpubTextResource(item.manifestIdRef, item.resolvedHref, item.mediaType, item.properties)
            },
            spineHrefs = prepared.metadata.spine.map(EpubSpineDeclaration::resolvedHref),
            rightToLeft = prepared.metadata.pageProgressionDirection.equals("rtl", ignoreCase = true),
            fixedLayout = renditions.any { fixed(it.layout) },
            read = if (large) {
                { href -> bodies[href]?.takeIf { it.byteSize <= largest }?.bytesWithin(largest) }
            } else {
                { href -> bodies[href]?.bytesWithin(policy.legacyBodyBytes) }
            },
        ).let { plain ->
            if (large) {
                plain.withLargeReads(
                    { href, maxBytes -> bodies[href]?.head(maxBytes) },
                    { href -> bodies[href]?.byteSize },
                    ExpansionStream { href, sink -> bodies[href]?.takeIf { it.byteSize <= largest }?.expand(sink) != null },
                )
            } else {
                plain
            }
        }
        return EpubReadingBook(text, prepared.metadata.language, documents.map { fixed(it.rendition?.layout) })
    }

    /** The chapters the navigation of [prepared] gives, from what is parsed of it; one chapter when it gives none. */
    /**
     * The first spine document of [prepared] that the renderer cannot show (an XHTML or HTML document larger than
     * [EPUB_RENDERER_MAX_DOCUMENT_BYTES]), or null when every document opens. A book with one is not to be imported to be read in its layout
     * (it would import and then not open); as rich text it can be, when its documents are not too large for that.
     */
    public fun layoutBlocker(prepared: PreparedEpubAcquisition): EpubOversizedDocument? {
        val sizeByHref = prepared.entries.associate { archiveHref(it.path) to it.byteSize }
        val mediaTypeByHref = prepared.previewRepresentation.packageGraph.resources.associate { it.href to it.mediaType }
        return prepared.previewRepresentation.documents.firstNotNullOfOrNull { document ->
            val size = sizeByHref[document.href] ?: return@firstNotNullOfOrNull null
            val type = mediaTypeByHref[document.href].orEmpty()
            val isDocument = type.equals("application/xhtml+xml", ignoreCase = true) || type.equals("text/html", ignoreCase = true)
            if (isDocument && size > EPUB_RENDERER_MAX_DOCUMENT_BYTES) {
                EpubOversizedDocument(document.href, size, EPUB_RENDERER_MAX_DOCUMENT_BYTES)
            } else {
                null
            }
        }
    }

    public fun navigationSplitPlan(prepared: PreparedEpubAcquisition): EpubSplitPlan =
        EpubSplitPlan.fromPackage(prepared.metadata, documentByteSizes(prepared))

    /** The byte size of every spine document of [prepared], in spine order. */
    private fun documentByteSizes(prepared: PreparedEpubAcquisition): List<Long> {
        val sizeByHref = prepared.entries.associate { archiveHref(it.path) to it.byteSize }
        return prepared.previewRepresentation.documents.map { sizeByHref[it.href] ?: 0L }
    }

    private sealed interface SplitAttempt {
        class Fits(val split: PreparedEpubSplit) : SplitAttempt
        /** The manifest of [chapter] alone is over the row limit ([chars] long, or more than the raw characters one may take when it is not known). */
        class RowTooLarge(val chapter: EpubSplitChapter?, val chars: Long) : SplitAttempt
        data object TooMuchMetadata : SplitAttempt
    }

    /** One chapter as a unit of the split, with what it takes of the store. */
    private class BuiltUnit(val unit: PublicationUnit, val rowChars: Int, val pruned: Boolean, val hrefs: List<String>)

    /**
     * The EPUB spine of one chapter of a split, with its package graph cut to what it needs, the seed of its identities, and what it was cut
     * to ([EpubUnitGraph.closure]).
     */
    private class ChapterSpine(
        val seed: String,
        val representation: ContentRepresentation.EpubSpine,
        val pruned: Boolean,
        val closure: List<String>?,
    )

    private fun chapterSpine(
        prepared: PreparedEpubAcquisition,
        chapter: EpubSplitChapter,
        target: LocalAcquisitionTarget,
        graphs: EpubUnitGraphs,
    ): ChapterSpine {
        val first = chapter.firstSpineIndex
        val chapterDocuments = prepared.previewRepresentation.documents.subList(first, chapter.lastSpineIndexInclusive + 1)
        val firstDigest = graphs.firstDigestOf(chapterDocuments.first().href)
        val seed = identityDeriver.epubChapterSeed(first, chapter.lastSpineIndexInclusive, firstDigest)
        return chapterSpineOf(prepared, chapter, target, seed, graphs.forDocuments(chapterDocuments))
    }

    /** [chapterSpine] of a chapter whose seed and graph are known: what the metadata blob of a chapter is made again from when it is published. */
    private fun chapterSpineOf(
        prepared: PreparedEpubAcquisition,
        chapter: EpubSplitChapter,
        target: LocalAcquisitionTarget,
        seed: String,
        unitGraph: EpubUnitGraph,
    ): ChapterSpine {
        val first = chapter.firstSpineIndex
        val chapterDocuments = prepared.previewRepresentation.documents.subList(first, chapter.lastSpineIndexInclusive + 1)
        val representation = ContentRepresentation.EpubSpine(
            representationId = identityDeriver.representationId(target, LocalContentFormat.EPUB, seed),
            packageGraph = unitGraph.packageGraph,
            documents = chapterDocuments.mapIndexed { offset, document ->
                document.copy(id = identityDeriver.spineId(target, document.manifestIdRef.orEmpty(), first + offset))
            },
        )
        return ChapterSpine(seed, representation, unitGraph.pruned, unitGraph.closure)
    }

    private fun buildUnit(
        prepared: PreparedEpubAcquisition,
        chapter: EpubSplitChapter,
        index: Int,
        target: LocalAcquisitionTarget,
        graphs: EpubUnitGraphs,
    ): BuiltUnit {
        val spine = chapterSpine(prepared, chapter, target, graphs)
        val seed = spine.seed
        val representation = spine.representation
        val unitGraph = EpubUnitGraph(representation.packageGraph, spine.pruned)
        requirePersistedGraphStringBudget(target, representation)
        val manifest = ContentManifest(
            manifestId = identityDeriver.manifestId(target, LocalContentFormat.EPUB, prepared.aggregateDigest, seed),
            schemaVersion = ContentManifest.CURRENT_SCHEMA_VERSION,
            contentRevision = target.contentRevision,
            representations = listOf(representation),
            declaredSizeBytes = declaredSizeOf(unitGraph.packageGraph),
        )
        val unit = PublicationUnit(
            key = UnitKey(target.publicationKey, identityDeriver.unitId(target, LocalContentFormat.EPUB, seed)),
            title = chapter.title.ifBlank { (index + 1).toString() },
            manifestRevisions = listOf(manifest),
            ordinal = index,
        )
        val owner = ContentManifestOwner(target.publicationKey, identityDeriver.acquisitionId(target, LocalContentFormat.EPUB), unit.key)
        val rowChars = EPUB_PERSISTENCE_JSON
            .encodeToString(ManifestAttachment.serializer(), ManifestAttachment(owner, manifest)).length
        return BuiltUnit(unit, rowChars, unitGraph.pruned, unitGraph.packageGraph.resources.map(EpubResource::href))
    }

    /** [buildUnit], or null when the chapter's metadata is over the persistence limit before it is even encoded. */
    private fun tryBuildUnit(
        prepared: PreparedEpubAcquisition,
        chapter: EpubSplitChapter,
        index: Int,
        target: LocalAcquisitionTarget,
        graphs: EpubUnitGraphs,
    ): BuiltUnit? = try {
        buildUnit(prepared, chapter, index, target, graphs)
    } catch (expected: EpubAcquisitionException.InvalidPackage) {
        null
    }

    private fun buildSplit(
        prepared: PreparedEpubAcquisition,
        plan: EpubSplitPlan,
        target: LocalAcquisitionTarget,
        graphs: EpubUnitGraphs,
    ): SplitAttempt {
        val referencedHrefs = LinkedHashSet<String>()
        val units = ArrayList<PublicationUnit>(plan.chapters.size)
        var totalChars = 0L
        var prunedUnits = 0
        var verdict: SplitAttempt? = null
        for ((index, chapter) in plan.chapters.withIndex()) {
            val built = tryBuildUnit(prepared, chapter, index, target, graphs)
            totalChars += built?.rowChars ?: 0
            verdict = verdictOf(chapter, built, totalChars)
            if (built != null && verdict == null) {
                units += built.unit
                if (built.pruned) prunedUnits++
                referencedHrefs += built.hrefs
            }
            if (verdict != null) break
        }
        val publication = splitPublication(
            target,
            identityDeriver.acquisitionId(target, LocalContentFormat.EPUB),
            plan,
            units,
        )
        verdict = verdict ?: outlineVerdict(publication)
        val offlineBytes = prepared.archiveReference.byteSize + prepared.referencesByPath.entries
            .filter { archiveHref(it.key) in referencedHrefs }.sumOf { it.value.byteSize }
        return verdict ?: SplitAttempt.Fits(
            PreparedEpubSplit(
                serviceToken = preparationToken,
                prepared = prepared,
                plan = plan,
                target = target,
                publicationDraft = publication,
                measure = SplitMeasure(referencedHrefs, offlineBytes, totalChars, prunedUnits),
            ),
        )
    }

    /**
     * [prepareSplit] for a book whose metadata is kept in blobs ([PreparedEpubAcquisition.externalMetadata]; docs/architecture/0011
     * section 6.2): every chapter of [plan] is a unit whose manifest holds an [ExternalEpubSpine], and the spine itself (its package graph
     * cut as for any split, its documents) is the metadata blob of the stub. Nothing is published: the blobs are made again, the same, by
     * [publishSplit]. A chapter whose metadata is more than a blob or a row may hold is cut by its spine documents ([refine]); an outline
     * over a row joins chapters. Refused ([EpubAcquisitionException.PersistenceLimitExceeded]) when a chapter of one document is still
     * too large.
     */
    private fun prepareExternalSplit(
        prepared: PreparedEpubAcquisition,
        plan: EpubSplitPlan,
        targetFor: (EpubSplitPlan) -> LocalAcquisitionTarget,
        graphs: EpubUnitGraphs,
    ): PreparedEpubSplit {
        var current = withChaptersOfAtMost(plan, MAX_EXTERNAL_CHAPTER_DOCUMENTS)
        var attempts = 0
        while (true) {
            current = when (val attempt = buildExternalSplit(prepared, current, targetFor(current), graphs)) {
                is SplitAttempt.Fits -> return attempt.split
                // Cut by its documents; when the plan has no room for more chapters, joined first (the next attempt cuts it).
                is SplitAttempt.RowTooLarge -> attempt.refine(current, attempts++)
                    ?: current.mergedPairs().takeIf { attempts < MAX_SPLIT_REFINEMENTS && it.chapters.size < current.chapters.size }
                    ?: throw EpubAcquisitionException.PersistenceLimitExceeded("EPUB metadata does not fit: ${attempt.describe(prepared)}")
                SplitAttempt.TooMuchMetadata -> current.mergedPairs().takeIf { it.chapters.size < current.chapters.size }
                    ?: throw EpubAcquisitionException.PersistenceLimitExceeded(
                        "EPUB has too many chapters to store: the outline of ${current.chapters.size} chapters is over a stored row",
                    )
            }
        }
    }

    /**
     * [plan] with every chapter of more than [maximumDocuments] spine documents cut into parts of at most that many (what one unit's
     * metadata blob is decoded with when it is opened), joining neighbouring chapters first when the plan has no room for more. A
     * navigation of more points than are read (a large one is read to its first 20,000) leaves the rest of the spine in its last chapter.
     */
    private fun withChaptersOfAtMost(plan: EpubSplitPlan, maximumDocuments: Int): EpubSplitPlan {
        var current = plan
        while (true) {
            val index = current.chapters.indexOfFirst { it.documentCount > maximumDocuments }
            if (index < 0) return current
            val parts = (current.chapters[index].documentCount + maximumDocuments - 1) / maximumDocuments
            current = current.splittingChapter(index, parts)
                ?: current.mergedPairs().takeIf { it.chapters.size < current.chapters.size }
                ?: return current
        }
    }

    @Suppress("ReturnCount") // A chapter that does not fit stops the measure; an outline that does not, the split; else the split.
    private fun buildExternalSplit(
        prepared: PreparedEpubAcquisition,
        plan: EpubSplitPlan,
        target: LocalAcquisitionTarget,
        graphs: EpubUnitGraphs,
    ): SplitAttempt {
        val referencedHrefs = LinkedHashSet<String>()
        val units = ArrayList<PublicationUnit>(plan.chapters.size)
        val metadataBlobs = ArrayList<BlobRef>(plan.chapters.size)
        val made = ArrayList<Pair<String, List<String>?>>(plan.chapters.size)
        var totalChars = 0L
        var prunedUnits = 0
        for ((index, chapter) in plan.chapters.withIndex()) {
            val built = buildExternalUnit(prepared, chapter, index, target, graphs)
            if (built !is ExternalUnit.Built) return SplitAttempt.RowTooLarge(chapter, (built as ExternalUnit.TooLarge).chars)
            totalChars += built.rowChars
            units += built.unit
            metadataBlobs += built.metadata
            made += built.seed to built.closure
            if (built.pruned) prunedUnits++
            referencedHrefs += built.hrefs
        }
        val publication = splitPublication(target, identityDeriver.acquisitionId(target, LocalContentFormat.EPUB), plan, units)
        outlineVerdict(publication)?.let { return it }
        val offlineBytes = prepared.archiveReference.byteSize + metadataBlobs.sumOf { it.byteSize } +
            prepared.referencesByPath.entries.filter { archiveHref(it.key) in referencedHrefs }.sumOf { it.value.byteSize }
        return SplitAttempt.Fits(
            PreparedEpubSplit(
                serviceToken = preparationToken,
                prepared = prepared,
                plan = plan,
                target = target,
                publicationDraft = publication,
                measure = SplitMeasure(
                    referencedHrefs, offlineBytes, totalChars, prunedUnits,
                    // Made again from each chapter's seed and closure: the indexes of the whole book ([graphs]) are not kept for it.
                    ExternalSplitMetadata(metadataBlobs) { index ->
                        val (seed, closure) = made[index]
                        val graph = unitGraphOf(prepared.previewRepresentation.packageGraph, closure)
                        ExternalEpubSpineMetadata.encode(chapterSpineOf(prepared, plan.chapters[index], target, seed, graph).representation)
                    },
                ),
            ),
        )
    }

    private sealed interface ExternalUnit {
        @Suppress("LongParameterList") // What one chapter's unit is, and what makes its metadata blob again.
        class Built(
            val unit: PublicationUnit,
            val metadata: BlobRef,
            val rowChars: Int,
            val pruned: Boolean,
            val hrefs: List<String>,
            val seed: String,
            val closure: List<String>?,
        ) : ExternalUnit

        /** The chapter's metadata is over what a blob ([chars] its JSON, about) or its stub's row may take. */
        class TooLarge(val chars: Long) : ExternalUnit
    }

    @Suppress("ReturnCount") // Each limit a chapter can be over (its strings, its blob, its row) is told as soon as it is known.
    private fun buildExternalUnit(
        prepared: PreparedEpubAcquisition,
        chapter: EpubSplitChapter,
        index: Int,
        target: LocalAcquisitionTarget,
        graphs: EpubUnitGraphs,
    ): ExternalUnit {
        val spine = chapterSpine(prepared, chapter, target, graphs)
        val representation = spine.representation
        // The JSON of a graph is about twice the characters of its strings: one too large for a blob is not encoded to be measured.
        val raw = rawGraphChars(target, representation, EXTERNAL_METADATA_RAW_CHARS)
        if (raw > EXTERNAL_METADATA_RAW_CHARS) return ExternalUnit.TooLarge(raw * 2)
        val bytes = ExternalEpubSpineMetadata.encode(representation)
        if (bytes.size > ExternalEpubSpineMetadata.MAX_BYTES) return ExternalUnit.TooLarge(bytes.size.toLong())
        val metadata = plannedBlobRef(
            target = target,
            logicalPath = "$EXTERNAL_METADATA_LOGICAL_PATH/${Sha256.hex(spine.seed.encodeToByteArray())}",
            plaintextDigest = Sha256.hex(bytes),
            byteSize = bytes.size.toLong(),
            mediaType = ExternalEpubSpineMetadata.MEDIA_TYPE,
        )
        val stub = ExternalEpubSpineMetadata.stubOf(representation, metadata)
        val manifest = ContentManifest(
            manifestId = identityDeriver.manifestId(target, LocalContentFormat.EPUB, prepared.aggregateDigest, spine.seed),
            schemaVersion = ContentManifest.CURRENT_SCHEMA_VERSION,
            contentRevision = target.contentRevision,
            representations = listOf(stub),
            declaredSizeBytes = (listOf(stub.archive, stub.metadata) + stub.resources).sumOf { it.byteSize },
        )
        val unit = PublicationUnit(
            key = UnitKey(target.publicationKey, identityDeriver.unitId(target, LocalContentFormat.EPUB, spine.seed)),
            title = chapter.title.ifBlank { (index + 1).toString() },
            manifestRevisions = listOf(manifest),
            ordinal = index,
        )
        val owner = ContentManifestOwner(target.publicationKey, identityDeriver.acquisitionId(target, LocalContentFormat.EPUB), unit.key)
        val rowChars = EPUB_PERSISTENCE_JSON.encodeToString(ManifestAttachment.serializer(), ManifestAttachment(owner, manifest)).length
        if (rowChars > splitBudget.maximumRowChars) return ExternalUnit.TooLarge(rowChars.toLong())
        return ExternalUnit.Built(
            unit, metadata, rowChars, spine.pruned, representation.packageGraph.resources.map(EpubResource::href), spine.seed, spine.closure,
        )
    }

    /** [plan] with the chapter that was too large cut into as many parts as its size says (twice that when it is not known), or null. */
    private fun SplitAttempt.RowTooLarge.refine(plan: EpubSplitPlan, attempts: Int): EpubSplitPlan? {
        val index = chapter?.let(plan.chapters::indexOf)?.takeIf { it >= 0 && attempts < MAX_SPLIT_REFINEMENTS }
        return index?.let { plan.splittingChapter(it, partsToCut(plan.chapters[it])) }
    }

    private fun SplitAttempt.RowTooLarge.partsToCut(chapter: EpubSplitChapter): Int {
        val bySize = if (chars > 0) {
            ((chars + splitBudget.maximumRowChars - 1) / splitBudget.maximumRowChars * REFINE_SAFETY_FACTOR).toInt()
        } else {
            2
        }
        return bySize.coerceIn(2, chapter.documentCount.coerceAtLeast(2))
    }

    private fun SplitAttempt.RowTooLarge.describe(prepared: PreparedEpubAcquisition): String {
        val range = chapter?.let { "spine documents ${it.firstSpineIndex} to ${it.lastSpineIndexInclusive} of ${prepared.previewRepresentation.documents.size}" }
        val size = if (chars >= 0) "$chars characters" else "more than ${splitBudget.maximumRowChars} characters"
        return "cut into chapters it does not fit either: the metadata of a chapter (${range ?: "one of them"}) is $size, " +
            "and a stored row may take ${splitBudget.maximumRowChars}"
    }

    /** Why the split cannot go on after [built], the unit of [chapter], with [totalChars] of metadata so far: null when it can. */
    private fun verdictOf(chapter: EpubSplitChapter, built: BuiltUnit?, totalChars: Long): SplitAttempt? = when {
        // The chapter's raw metadata alone is over the store's limit, or its stored row is.
        built == null || built.rowChars > splitBudget.maximumRowChars ->
            SplitAttempt.RowTooLarge(chapter, built?.rowChars?.toLong() ?: -1L)
        // Joining chapters is the way out of too much metadata: stop measuring as soon as it is known.
        totalChars > splitBudget.maximumTotalChars -> SplitAttempt.TooMuchMetadata
        else -> null
    }

    /** [SplitAttempt.TooMuchMetadata] when the outline of [publication] (its units without their manifests) is over the row limit. */
    private fun outlineVerdict(publication: Publication): SplitAttempt? {
        val outline = publication.copy(
            acquisitions = publication.acquisitions.map { acquisition ->
                acquisition.copy(units = acquisition.units.map { it.copy(manifestRevisions = emptyList()) })
            },
        )
        val outlineChars = EPUB_PERSISTENCE_JSON.encodeToString(Publication.serializer(), outline).length
        return SplitAttempt.TooMuchMetadata.takeIf { outlineChars > splitBudget.maximumRowChars }
    }

    private fun declaredSizeOf(graph: EpubPackage): Long =
        sequenceOf(graph.archive).plus(graph.resources.asSequence().map { it.resource.blob })
            .distinctBy { it.blobId }
            .fold(0L) { total, blob -> total + blob.byteSize }

    private fun splitPublication(
        target: LocalAcquisitionTarget,
        acquisitionId: String,
        plan: EpubSplitPlan,
        units: List<PublicationUnit>,
    ): Publication = Publication(
        key = target.publicationKey,
        title = target.publicationTitle,
        acquisitions = listOf(
            Acquisition(
                id = acquisitionId,
                origin = AcquisitionOrigin.LocalEpub,
                units = units,
                contentRevision = target.contentRevision,
                acquiredAtEpochMillis = target.acquiredAtEpochMillis,
                splitPlanJson = plan.canonicalJson(),
            ),
        ),
    )

    /**
     * Publishes the bodies a split EPUB's chapters need (the archive once, every resource of any
     * chapter once: blobs have fixed ids, so the chapters share them) and returns the acquisition of
     * all its units. The offline store is authorized once, for the bytes published.
     */
    public fun publishSplit(
        split: PreparedEpubSplit,
        authorizeOfflineStore: (byteCount: Long) -> Unit = this.authorizeOfflineStore,
    ): ContentAcquisitionResult<EpubPackageMetadata> {
        require(split.serviceToken === preparationToken) {
            "Prepared EPUB split belongs to another service instance"
        }
        val prepared = split.prepared
        authorizeOfflineStore(split.offlineByteCount)
        val receipts = ArrayList<BlobPublishReceipt>(split.referencedHrefs.size + 1)
        var published = false
        try {
            // The metadata blobs first, made again one at a time (holding all of them would be all the metadata of the book), and then
            // what makes them goes: the graph of the whole book is not held while 50,000 bodies are written.
            split.external?.let { external ->
                external.blobs.forEachIndexed { index, reference ->
                    receipts += blobStore.claimOrPublish(reference) {
                        val bytes = external.bytesOf(index)
                        check(bytes.size.toLong() == reference.byteSize && Sha256.hex(bytes) == reference.plaintextDigest) {
                            "The metadata of a chapter changed between its measure and its publication"
                        }
                        blobStore.put(reference, bytes)
                    }
                }
                external.release()
                // What is left to do (the archive and the entries) needs neither the graph nor the declarations of the whole book.
                prepared.shedForPublishing()
            }
            receipts += blobStore.claimOrPublish(prepared.archiveReference) {
                publishArchive(prepared.archiveSource, prepared.archiveReference)
            }
            prepared.entries.forEach { entry ->
                if (archiveHref(entry.path) in split.referencedHrefs) {
                    val reference = prepared.referencesByPath.getValue(entry.path)
                    receipts += blobStore.claimOrPublish(reference) { publishEntry(entry, reference) }
                }
            }
            published = true
        } finally {
            if (!published) blobStore.releasePendingReceipts(receipts)
        }
        return ContentAcquisitionResult(
            publicationDraft = split.publicationDraft,
            // What a commit reads of the metadata is the package's identity (its title); a book of 50,000 documents is not committed with
            // the declarations of every one of them held (docs/architecture/0011 section 6.2).
            metadata = if (split.external != null) prepared.metadata.identityOnly() else prepared.metadata,
            publishedBlobs = receipts,
        )
    }

    /**
     * [acquire] with the chapters of the book's navigation: [prepareSplit] and [publishSplit], or the
     * book as one unit under [EpubAcquisitionRequest.target] when it has fewer than two chapters.
     */
    public fun acquireSplit(
        request: EpubAcquisitionRequest,
        targetFor: (EpubSplitPlan) -> LocalAcquisitionTarget,
    ): ContentAcquisitionResult<EpubPackageMetadata> {
        val prepared = prepare(request)
        return prepareSplit(prepared, targetFor)?.let(::publishSplit) ?: publish(prepared)
    }

    /** Builds and serializes the exact metadata shape before any one-use blob receipt exists. */
    private fun preflightPersistedGraph(
        target: LocalAcquisitionTarget,
        representation: ContentRepresentation.EpubSpine,
        aggregateDigest: String,
        declaredSize: Long,
    ): Publication {
        requirePersistedGraphStringBudget(target, representation)
        try {
            val manifest = buildManifest(target, representation, aggregateDigest, declaredSize)
            val publication = buildPublication(target, manifest)
            val owner = ContentManifestOwner(
                publicationKey = target.publicationKey,
                acquisitionId = identityDeriver.acquisitionId(target, LocalContentFormat.EPUB),
                unitKey = UnitKey(
                    target.publicationKey,
                    identityDeriver.unitId(target, LocalContentFormat.EPUB),
                ),
            )
            val attachmentPayload = EPUB_PERSISTENCE_JSON.encodeToString(
                ManifestAttachment.serializer(),
                ManifestAttachment(owner, manifest),
            )
            if (attachmentPayload.length > MAX_CONTENT_METADATA_JSON_CHARS) {
                throw EpubAcquisitionException.PersistenceLimitExceeded(
                    "EPUB manifest metadata exceeds the persistence limit",
                )
            }
            val publicationPayload = EPUB_PERSISTENCE_JSON.encodeToString(
                Publication.serializer(),
                publication,
            )
            if (publicationPayload.length > MAX_CONTENT_METADATA_JSON_CHARS) {
                throw EpubAcquisitionException.PersistenceLimitExceeded(
                    "EPUB publication metadata exceeds the persistence limit",
                )
            }
            return publication
        } catch (error: EpubAcquisitionException) {
            throw error
        } catch (error: IllegalArgumentException) {
            throw EpubAcquisitionException.InvalidPackage(
                "EPUB persisted graph is invalid: ${error.message ?: "metadata validation failed"}",
            )
        }
    }

    /**
     * Stops a book whose stored metadata cannot fit however it is cut into chapters, before an entry is hashed (it costs one pass over the
     * whole archive) or a graph of it is built (it costs memory in proportion to its entries). The metadata of the chapters of a book holds
     * each of its resources, manifest items, spine documents and navigation points once, so the characters of the book as one graph, which
     * [estimatedMetadataChars] counts from what the package says (the identities and digests have a fixed length), are the least its chapters
     * take together; [EpubSplitBudget.maximumTotalChars] is what they may.
     */
    private fun needsExternalMetadata(entries: List<EpubArchiveEntry>, parsed: ParsedEpub): Boolean =
        estimatedMetadataChars(entries, parsed) > metadataCapacityChars()

    /** The most metadata a book can have stored: all its chapters together ([EpubSplitBudget.maximumTotalChars]), or itself as one unit (one row). */
    private fun metadataCapacityChars(): Long = maxOf(splitBudget.maximumTotalChars, splitBudget.maximumRowChars.toLong())

    private fun estimatedMetadataChars(entries: List<EpubArchiveEntry>, parsed: ParsedEpub): Long {
        var chars = 0L
        entries.forEach { entry ->
            // An EpubResource: ids, the href, a blob reference with its media type (the field names are in the fixed part).
            chars += ESTIMATED_CHARS_PER_RESOURCE + archiveHref(entry.path).length + (parsed.mediaTypes[entry.path]?.length ?: 0)
        }
        parsed.manifest.forEach { item ->
            chars += ESTIMATED_CHARS_PER_MANIFEST_ITEM + item.id.length + item.declaredHref.length + item.resolvedPath.length +
                item.mediaType.length + item.properties.sumOf { it.length + 1 }
        }
        parsed.spine.forEach { item ->
            chars += ESTIMATED_CHARS_PER_SPINE_DOCUMENT + item.manifestIdRef.length + item.resolvedPath.length
        }
        parsed.navigation.forEach { map ->
            map.points.forEach { point ->
                chars += ESTIMATED_CHARS_PER_NAVIGATION_POINT + point.label.length + point.declaredHref.length +
                    (point.resolvedHref?.length ?: 0)
            }
        }
        return chars
    }

    /** Rejects an obviously oversized graph before asking the JSON encoder for a large allocation. */
    private fun requirePersistedGraphStringBudget(
        target: LocalAcquisitionTarget,
        representation: ContentRepresentation.EpubSpine,
    ) {
        if (rawGraphChars(target, representation, MAX_CONTENT_METADATA_JSON_CHARS.toLong()) > MAX_CONTENT_METADATA_JSON_CHARS) {
            throw EpubAcquisitionException.PersistenceLimitExceeded(
                "EPUB persisted metadata exceeds the persistence limit",
            )
        }
    }

    /** The characters of the strings of [representation]'s graph (and [target]'s titles), counted until they are more than [stopAbove]. */
    private fun rawGraphChars(
        target: LocalAcquisitionTarget,
        representation: ContentRepresentation.EpubSpine,
        stopAbove: Long,
    ): Long {
        var rawCharacterCount = 0L
        // Past the bound nothing more is added: the walk goes on over what is left, which costs a loop and no allocation.
        accountGraphStrings(target, representation) { value ->
            if (value != null && rawCharacterCount <= stopAbove) rawCharacterCount += value.length.toLong()
        }
        return rawCharacterCount
    }

    private fun accountGraphStrings(
        target: LocalAcquisitionTarget,
        representation: ContentRepresentation.EpubSpine,
        account: (String?) -> Unit,
    ) {
        account(target.publicationTitle)
        account(target.unitTitle)
        account(representation.representationId)
        fun accountBlob(blob: BlobRef) {
            account(blob.blobId)
            account(blob.digestAlgorithm)
            account(blob.plaintextDigest)
            account(blob.mediaType)
        }
        val graph = representation.packageGraph
        accountBlob(graph.archive)
        account(graph.packageDocumentId)
        graph.resources.forEach { resource ->
            account(resource.id)
            account(resource.href)
            account(resource.resource.id)
            accountBlob(resource.resource.blob)
            account(resource.mediaType)
            resource.properties.forEach(account)
        }
        graph.renditions.forEach { rendition ->
            account(rendition.layout)
            account(rendition.orientation)
            account(rendition.spread)
        }
        graph.encryption?.descriptors.orEmpty().forEach { descriptor ->
            account(descriptor.resourceId)
            account(descriptor.algorithm)
            account(descriptor.keyReference)
        }
        graph.packageMetadata?.let { metadata ->
            account(metadata.packageDocumentHref)
            account(metadata.packageVersion)
            account(metadata.uniqueIdentifierIdRef)
            account(metadata.uniqueIdentifier)
            account(metadata.title)
            account(metadata.language)
            account(metadata.pageProgressionDirection)
        }
        graph.manifest.forEach { item ->
            account(item.manifestIdRef)
            account(item.declaredHref)
            account(item.resolvedHref)
            account(item.resourceId)
            account(item.mediaType)
            item.properties.forEach(account)
            account(item.fallbackIdRef)
            account(item.mediaOverlayIdRef)
        }
        account(graph.spineTocManifestIdRef)
        graph.navigation.forEach { navigation ->
            account(navigation.documentResourceId)
            account(navigation.documentHref)
            navigation.points.forEach { point ->
                account(point.label)
                account(point.declaredHref)
                account(point.resolvedHref)
                account(point.resourceId)
                account(point.fragment)
            }
        }
        graph.cssDependencies.forEach { dependency ->
            account(dependency.stylesheetHref)
            dependency.references.forEach { reference ->
                account(reference.declaredReference)
                account(reference.resolvedHref)
            }
        }
        representation.documents.forEach { document ->
            account(document.id)
            account(document.href)
            account(document.resourceId)
            account(document.manifestIdRef)
            document.properties.forEach(account)
            document.rendition?.let { rendition ->
                account(rendition.layout)
                account(rendition.orientation)
                account(rendition.spread)
            }
        }
    }

    private fun validatePreparedBodyGraph(
        prepared: PreparedEpubAcquisition,
        representation: ContentRepresentation.EpubSpine,
    ) {
        if (representation.packageGraph.archive != prepared.archiveReference) {
            throw EpubAcquisitionException.InvalidPackage(
                "Final EPUB graph changed the prepared archive body reference",
            )
        }
        val expectedByHref = prepared.referencesByPath.mapKeys { (path, _) -> archiveHref(path) }
        val resources = representation.packageGraph.resources
        val actualByHref = resources.associateBy(EpubResource::href)
        if (actualByHref.size != resources.size || actualByHref.keys != expectedByHref.keys) {
            throw EpubAcquisitionException.InvalidPackage(
                "Final EPUB graph changed the prepared resource href set",
            )
        }
        actualByHref.forEach { (href, resource) ->
            if (resource.resource.blob != expectedByHref.getValue(href)) {
                throw EpubAcquisitionException.InvalidPackage(
                    "Final EPUB graph changed the prepared body for $href",
                )
            }
        }
    }

    private fun buildPackageGraph(
        archive: BlobRef,
        entries: List<EpubArchiveEntry>,
        parsed: ParsedEpub,
        blobsByPath: Map<String, BlobRef>,
    ): EpubPackage {
        val resources = entries.map { entry ->
            val resourceId = parsed.resourceIds.getValue(entry.path)
            EpubResource(
                id = resourceId,
                href = parsed.hrefOf(entry.path),
                resource = ResourceRef(resourceId, blobsByPath.getValue(entry.path)),
                properties = parsed.propertiesByPath[entry.path].orEmpty(),
            )
        }
        val encryption = parsed.encryption
            .takeIf(List<EpubEncryptionDescriptor>::isNotEmpty)
            ?.let(::EpubEncryption)
        return EpubPackage(
            archive = archive,
            packageDocumentId = parsed.resourceIds.getValue(parsed.packageDocumentPath),
            resources = resources,
            renditions = parsed.renditions,
            encryption = encryption,
            packageMetadata = EpubPackageDocumentMetadata(
                packageDocumentHref = parsed.hrefOf(parsed.packageDocumentPath),
                packageVersion = parsed.packageVersion,
                uniqueIdentifierIdRef = parsed.uniqueIdentifierIdRef,
                uniqueIdentifier = parsed.uniqueIdentifier,
                title = parsed.title,
                language = parsed.language,
                pageProgressionDirection = parsed.pageProgressionDirection,
            ),
            manifest = parsed.manifest.map { item ->
                EpubPackageManifestItem(
                    manifestIdRef = item.id,
                    declaredHref = item.declaredHref,
                    resolvedHref = parsed.hrefOf(item.resolvedPath),
                    resourceId = parsed.resourceIds.getValue(item.resolvedPath),
                    mediaType = item.mediaType,
                    properties = item.properties,
                    fallbackIdRef = item.fallback,
                    mediaOverlayIdRef = item.mediaOverlay,
                )
            },
            spineTocManifestIdRef = parsed.spineTocManifestIdRef,
            navigation = parsed.navigation.map { map ->
                EpubPackageNavigationDocument(
                    kind = when (map.kind) {
                        EpubNavigationKind.EPUB3_NAV -> EpubPackageNavigationKind.EPUB3_NAV
                        EpubNavigationKind.NCX -> EpubPackageNavigationKind.NCX
                    },
                    documentResourceId = map.documentResourceId,
                    documentHref = map.documentHref,
                    points = map.points.map { point ->
                        EpubPackageNavigationPoint(
                            label = point.label,
                            declaredHref = point.declaredHref,
                            resolvedHref = point.resolvedHref,
                            resourceId = point.resourceId,
                            fragment = point.fragment,
                            level = point.level,
                        )
                    },
                )
            },
            cssDependencies = parsed.cssDependencies.map { dependency ->
                EpubPackageCssDependency(
                    stylesheetHref = dependency.stylesheetHref,
                    references = dependency.references.map { reference ->
                        EpubPackageCssReference(
                            declaredReference = reference.declaredReference,
                            resolvedHref = reference.resolvedHref,
                            external = reference.external,
                        )
                    },
                )
            },
        )
    }

    private fun buildRepresentation(
        target: LocalAcquisitionTarget,
        parsed: ParsedEpub,
        packageGraph: EpubPackage,
    ): ContentRepresentation.EpubSpine = ContentRepresentation.EpubSpine(
        representationId = identityDeriver.representationId(target, LocalContentFormat.EPUB),
        packageGraph = packageGraph,
        documents = parsed.spine.mapIndexed { index, item ->
            EpubSpineDocument(
                id = identityDeriver.spineId(target, item.manifestIdRef, index),
                href = parsed.hrefOf(item.resolvedPath),
                resourceId = parsed.resourceIds.getValue(item.resolvedPath),
                linear = item.linear,
                pageProgression = parsed.pageProgression,
                manifestIdRef = item.manifestIdRef,
                properties = item.properties,
                rendition = renditionFromProperties(item.properties),
            )
        },
    )

    private fun buildMetadata(parsed: ParsedEpub): EpubPackageMetadata = EpubPackageMetadata(
        packageDocumentHref = parsed.hrefOf(parsed.packageDocumentPath),
        uniqueIdentifier = parsed.uniqueIdentifier,
        title = parsed.title,
        language = parsed.language,
        manifest = parsed.manifest.map { item ->
            EpubManifestDeclaration(
                manifestIdRef = item.id,
                declaredHref = item.declaredHref,
                resolvedHref = parsed.hrefOf(item.resolvedPath),
                resourceId = parsed.resourceIds.getValue(item.resolvedPath),
                mediaType = item.mediaType,
                properties = item.properties,
                fallbackIdRef = item.fallback,
                mediaOverlayIdRef = item.mediaOverlay,
            )
        },
        spine = parsed.spine.map { item ->
            EpubSpineDeclaration(
                manifestIdRef = item.manifestIdRef,
                resourceId = parsed.resourceIds.getValue(item.resolvedPath),
                resolvedHref = parsed.hrefOf(item.resolvedPath),
                linear = item.linear,
                properties = item.properties,
            )
        },
        cssDependencies = parsed.cssDependencies,
        navigation = parsed.navigation,
        packageVersion = parsed.packageVersion,
        uniqueIdentifierIdRef = parsed.uniqueIdentifierIdRef,
        spineTocManifestIdRef = parsed.spineTocManifestIdRef,
        pageProgressionDirection = parsed.pageProgressionDirection,
    )

    private fun buildManifest(
        target: LocalAcquisitionTarget,
        representation: ContentRepresentation.EpubSpine,
        aggregateDigest: String,
        declaredSize: Long,
    ): ContentManifest = ContentManifest(
        manifestId = identityDeriver.manifestId(target, LocalContentFormat.EPUB, aggregateDigest),
        schemaVersion = ContentManifest.CURRENT_SCHEMA_VERSION,
        contentRevision = target.contentRevision,
        representations = listOf(representation),
        declaredSizeBytes = declaredSize,
    )

    private fun buildPublication(
        target: LocalAcquisitionTarget,
        manifest: ContentManifest,
    ): Publication {
        val unit = PublicationUnit(
            key = UnitKey(target.publicationKey, identityDeriver.unitId(target, LocalContentFormat.EPUB)),
            title = target.unitTitle,
            manifestRevisions = listOf(manifest),
        )
        val acquisition = Acquisition(
            id = identityDeriver.acquisitionId(target, LocalContentFormat.EPUB),
            origin = AcquisitionOrigin.LocalEpub,
            units = listOf(unit),
            contentRevision = target.contentRevision,
            acquiredAtEpochMillis = target.acquiredAtEpochMillis,
        )
        return Publication(
            key = target.publicationKey,
            title = target.publicationTitle,
            acquisitions = listOf(acquisition),
        )
    }

    private fun plannedBlobRef(
        target: LocalAcquisitionTarget,
        logicalPath: String,
        plaintextDigest: String,
        byteSize: Long,
        mediaType: String,
    ): BlobRef = BlobRef(
        blobId = identityDeriver.blobId(
            target = target,
            format = LocalContentFormat.EPUB,
            logicalPath = logicalPath,
            plaintextDigest = plaintextDigest,
            byteSize = byteSize,
            mediaType = mediaType,
        ),
        schemaVersion = BlobRef.CURRENT_SCHEMA_VERSION,
        digestAlgorithm = BlobRef.SHA_256,
        plaintextDigest = plaintextDigest,
        byteSize = byteSize,
        mediaType = mediaType,
    )

    private fun digestArchive(source: EpubArchiveSource): String {
        val hashing = HashingSink.sha256(blackholeSink())
        val buffer = Buffer()
        return try {
            var offset = 0L
            while (offset < source.byteSize) {
                source.cancellationCheckpoint()
                val byteCount = minOf(
                    EPUB_ARCHIVE_WRITE_CHUNK_BYTES.toLong(),
                    source.byteSize - offset,
                ).toInt()
                val chunk = source.read(offset, byteCount)
                if (chunk.size != byteCount) {
                    throw EpubAcquisitionException.InvalidArchive("EPUB source returned a truncated read")
                }
                buffer.write(chunk)
                hashing.write(buffer, chunk.size.toLong())
                offset += byteCount
            }
            hashing.hash.hex()
        } finally {
            hashing.close()
        }
    }

    /**
     * Streams one entry into a stage as it is expanded (the second expansion of it: the first hashed it), so what is
     * held is a 64 KiB slice and not the entry. The stage is sealed against the planned reference: a body that is not the
     * one hashed (an archive that changed between the passes) fails its digest, and the stage is aborted.
     */
    private fun publishEntry(entry: EpubArchiveEntry, expected: BlobRef): BlobPublishReceipt {
        val stage = blobStore.beginStage(expected.byteSize, expected.mediaType)
        return try {
            if (entry.byteSize == 0L) stage.append(ByteArray(0))
            entry.expand { buffer, offset, count -> stage.append(buffer.copyOfRange(offset, offset + count)) }
            blobStore.publish(stage.seal(expected))
        } catch (error: Throwable) {
            stage.abort()
            throw error
        }
    }

    private fun publishArchive(source: EpubArchiveSource, expected: BlobRef): BlobPublishReceipt {
        val stage = blobStore.beginStage(source.byteSize, EPUB_ARCHIVE_MEDIA_TYPE)
        return try {
            var offset = 0L
            while (offset < source.byteSize) {
                val byteCount = minOf(EPUB_ARCHIVE_WRITE_CHUNK_BYTES.toLong(), source.byteSize - offset).toInt()
                val chunk = source.read(offset, byteCount)
                if (chunk.size != byteCount) {
                    throw EpubAcquisitionException.InvalidArchive("EPUB source returned a truncated read")
                }
                stage.append(chunk)
                offset += byteCount
            }
            blobStore.publish(stage.seal(expected))
        } catch (error: Throwable) {
            stage.abort()
            throw error
        }
    }

    private fun parsePackage(target: LocalAcquisitionTarget, entries: List<EpubArchiveEntry>, archiveByteSize: Long): ParsedEpub {
        val byPath = entries.associateBy(EpubArchiveEntry::path)
        val mimetype = byPath[MIMETYPE_PATH]
            ?: throw EpubAcquisitionException.ResourceMissing(MIMETYPE_PATH)
        if (mimetype.byteSize != EPUB_ARCHIVE_MEDIA_TYPE.length.toLong() ||
            !mimetype.bytesWithin(EPUB_ARCHIVE_MEDIA_TYPE.length.toLong())
                .contentEquals(EPUB_ARCHIVE_MEDIA_TYPE.encodeToByteArray())
        ) {
            throw EpubAcquisitionException.InvalidArchive("EPUB mimetype entry is not canonical")
        }
        val container = byPath[CONTAINER_PATH]
            ?: throw EpubAcquisitionException.ResourceMissing(CONTAINER_PATH)
        val containerXml = parseXml(CONTAINER_PATH, container)
        if (!containerXml.hasExpandedName(OCF_CONTAINER_NAMESPACE_URI, "container")) {
            throw EpubAcquisitionException.InvalidPackage("EPUB container document has the wrong root element")
        }
        val rootfiles = containerXml.descendants(OCF_CONTAINER_NAMESPACE_URI, "rootfile")
        val rootfile = rootfiles.firstOrNull {
            it.attribute("media-type") == OPF_MEDIA_TYPE
        } ?: rootfiles.firstOrNull()
            ?: throw EpubAcquisitionException.InvalidPackage("EPUB container has no package document")
        val packagePath = try {
            resolveArchivePath("root", requireAttribute(rootfile, "full-path"))
        } catch (error: IllegalArgumentException) {
            throw EpubAcquisitionException.InvalidPackage(error.message ?: "EPUB package path is unsafe")
        }
        val packageEntry = byPath[packagePath] ?: throw EpubAcquisitionException.ResourceMissing(packagePath)
        val opf = readPackageDocument(packagePath, packageEntry, byPath)
        val packageVersion = opf.packageVersion
        val uniqueIdentifierReference = opf.uniqueIdentifierReference
        val manifestItems = opf.manifestItems
        val spineTocManifestIdRef = opf.spineTocManifestIdRef
        val spine = opf.spine

        val resourceIds = entries.associate { entry ->
            entry.path to identityDeriver.resourceId(target, LocalContentFormat.EPUB, entry.path)
        }
        if (resourceIds.values.distinct().size != resourceIds.size ||
            entries.any { archiveHref(it.path).length > MAX_RESOLVED_HREF_LENGTH }
        ) {
            throw EpubAcquisitionException.InvalidPackage("EPUB resolved resource identities are invalid")
        }
        // The first item of each path, as a search of the items in order finds it: an index, not a search for each of 50,000 entries.
        val firstItemByPath = HashMap<String, OpfManifestItem>(manifestItems.size * 2)
        manifestItems.forEach { item -> firstItemByPath.getOrPut(item.resolvedPath) { item } }
        val mediaTypes = entries.associate { entry ->
            entry.path to when (entry.path) {
                packagePath -> OPF_MEDIA_TYPE
                else -> firstItemByPath[entry.path]?.mediaType
                    ?: inferMediaType(entry.path)
            }
        }
        val propertiesByPath = manifestItems.groupBy(OpfManifestItem::resolvedPath).mapValues { (_, items) ->
            items.flatMap(OpfManifestItem::properties).toSet()
        }
        if (propertiesByPath.values.any { it.size > MAX_PROPERTY_TOKENS }) {
            throw EpubAcquisitionException.InvalidPackage("EPUB resource property union is too large")
        }
        val encryption = parseEncryption(byPath, resourceIds)
        val metadata = opf.metadata
        val identifierElements = metadata?.descendants(DC_NAMESPACE_URI, "identifier").orEmpty()
        val uniqueIdentifier = if (uniqueIdentifierReference != null) {
            identifierElements.singleOrNull { it.attribute("id") == uniqueIdentifierReference }
                ?.textContent()?.trim()?.takeIf(String::isNotEmpty)
                // The package names an identifier it does not have: the book is still readable. Its identity comes from the file, so
                // the first identifier it has, or none, is only what is shown (docs/reports/0013).
                ?: identifierElements.firstNotNullOfOrNull { it.textContent().trim().takeIf(String::isNotEmpty) }
        } else {
            identifierElements.firstOrNull()?.textContent()?.trim()?.takeIf(String::isNotEmpty)
        }
        val title = metadata?.descendants(DC_NAMESPACE_URI, "title")
            ?.firstOrNull()?.textContent()?.trim()?.takeIf(String::isNotEmpty)
        val language = metadata?.descendants(DC_NAMESPACE_URI, "language")
            ?.firstOrNull()?.textContent()?.trim()?.takeIf(String::isNotEmpty)
        listOfNotNull(uniqueIdentifier, title, language).forEach { value ->
            if (value.length > MAX_METADATA_VALUE_LENGTH || value.any(Char::isISOControl)) {
                throw EpubAcquisitionException.InvalidPackage("EPUB metadata is not bounded and printable")
            }
        }
        val renditionValues = metadata?.descendants(OPF_NAMESPACE_URI, "meta").orEmpty().associate { meta ->
            meta.attribute("property").orEmpty() to meta.textContent().trim()
        }
        val rendition = EpubRendition(
            layout = renditionValues["rendition:layout"]?.takeIf(String::isNotBlank),
            orientation = renditionValues["rendition:orientation"]?.takeIf(String::isNotBlank),
            spread = renditionValues["rendition:spread"]?.takeIf(String::isNotBlank),
        )
        val renditions = if (rendition.layout != null || rendition.orientation != null || rendition.spread != null) {
            listOf(rendition)
        } else {
            emptyList()
        }
        val declaredProgression = opf.pageProgressionDirection?.lowercase()
        if (declaredProgression !in setOf(null, "default", "ltr", "rtl")) {
            throw EpubAcquisitionException.InvalidPackage("EPUB page progression direction is invalid")
        }
        val pageProgression = when (declaredProgression) {
            "rtl" -> ImageProgression.RIGHT_TO_LEFT
            else -> ImageProgression.LEFT_TO_RIGHT
        }
        // A stylesheet is read whole: as large as it could be before stage S6 in a book that old, as an XML part in a larger one.
        val stylesheetLimit = if (archiveByteSize > policy.legacyBodyBytes) policy.archiveLimits.maximumXmlBytes else MAX_PARSED_EPUB_RESOURCE_BYTES
        val cssDependencies = manifestItems.asSequence()
            .filter { it.mediaType.equals(CSS_MEDIA_TYPE, ignoreCase = true) }
            .map { item -> cssGraph(item, byPath.getValue(item.resolvedPath).cssBytes(item.resolvedPath, stylesheetLimit), byPath.keys) }
            .toList()
        val navigation = parseNavigation(manifestItems, byPath, resourceIds)
        return ParsedEpub(
            packageDocumentPath = packagePath,
            manifest = manifestItems,
            spine = spine,
            resourceIds = resourceIds,
            mediaTypes = mediaTypes,
            propertiesByPath = propertiesByPath,
            encryption = encryption,
            renditions = renditions,
            pageProgression = pageProgression,
            pageProgressionDirection = declaredProgression,
            packageVersion = packageVersion,
            uniqueIdentifierIdRef = uniqueIdentifierReference,
            spineTocManifestIdRef = spineTocManifestIdRef,
            uniqueIdentifier = uniqueIdentifier,
            title = title,
            language = language,
            cssDependencies = cssDependencies,
            navigation = navigation,
        )
    }

    /**
     * What [parsePackage] reads of the package document: its manifest items, its spine and the values of its metadata. The tree of a
     * large package (two elements for each of 50,000 documents) is a local of this function, so it is gone when the items are made of it
     * (docs/architecture/0011 section 6.2); only the small metadata element is kept.
     */
    private fun readPackageDocument(packagePath: String, packageEntry: EpubArchiveEntry, byPath: Map<String, EpubArchiveEntry>): PackageDocumentParts {
        // One instance of each media type: a package of 50,000 items has a handful of them.
        val mediaTypes = HashMap<String, String>()
        val opf = parsePackageDocument(packagePath, packageEntry)
        if (!opf.hasExpandedName(OPF_NAMESPACE_URI, "package")) invalidPackage("EPUB package document has the wrong root element")
        val packageVersion = opf.attribute("version")?.let { requireToken(it, "EPUB package version") }
        val uniqueIdentifierReference = opf.attribute("unique-identifier")?.let {
            requireToken(it, "EPUB unique identifier idref")
        }
        val manifestElement = opf.child(OPF_NAMESPACE_URI, "manifest") ?: invalidPackage("EPUB package has no manifest")
        val manifestItems = manifestElement.children(OPF_NAMESPACE_URI, "item").map { element ->
            manifestItemOf(element, packagePath, byPath, mediaTypes)
        }
        val manifestById = consistentManifest(manifestItems)
        val spineElement = opf.child(OPF_NAMESPACE_URI, "spine") ?: invalidPackage("EPUB package has no spine")
        val spineTocManifestIdRef = spineTocOf(spineElement, manifestById)
        val spine = spineElement.children(OPF_NAMESPACE_URI, "itemref").map { itemref -> spineItemOf(itemref, manifestById) }
        if (spine.isEmpty()) invalidPackage("EPUB spine is empty")
        return PackageDocumentParts(
            packageVersion = packageVersion,
            uniqueIdentifierReference = uniqueIdentifierReference,
            manifestItems = manifestItems,
            spineTocManifestIdRef = spineTocManifestIdRef,
            spine = spine,
            metadata = opf.child(OPF_NAMESPACE_URI, "metadata"),
            pageProgressionDirection = spineElement.attribute("page-progression-direction"),
        )
    }

    /** One `item` of the package manifest, its href resolved against the package and found in the archive. */
    private fun manifestItemOf(
        element: XmlElement,
        packagePath: String,
        byPath: Map<String, EpubArchiveEntry>,
        mediaTypes: MutableMap<String, String>,
    ): OpfManifestItem {
        val id = requireToken(requireAttribute(element, "id"), "EPUB manifest id")
        val declaredHref = requireAttribute(element, "href")
        if ('#' in declaredHref || '?' in declaredHref) invalidPackage("EPUB manifest href must identify one archive resource")
        val resolvedPath = try {
            resolveArchivePath(packagePath, declaredHref)
        } catch (error: IllegalArgumentException) {
            invalidPackage(error.message ?: "EPUB manifest href is unsafe")
        }
        if (resolvedPath !in byPath) throw EpubAcquisitionException.ResourceMissing(resolvedPath)
        val mediaType = requireMediaType(requireAttribute(element, "media-type")).let { type -> mediaTypes.getOrPut(type) { type } }
        return OpfManifestItem(
            id = id,
            declaredHref = declaredHref,
            resolvedPath = resolvedPath,
            mediaType = mediaType,
            properties = parseTokens(element.attribute("properties")),
            fallback = element.attribute("fallback")?.let { requireToken(it, "EPUB fallback id") },
            mediaOverlay = element.attribute("media-overlay")?.let {
                requireToken(it, "EPUB media-overlay id")
            },
        )
    }

    /** The items by id, once they are known to be a manifest: unique ids, aliases of one media type, fallbacks and overlays that resolve. */
    private fun consistentManifest(manifestItems: List<OpfManifestItem>): Map<String, OpfManifestItem> {
        if (manifestItems.isEmpty() || manifestItems.map(OpfManifestItem::id).distinct().size != manifestItems.size) {
            invalidPackage("EPUB manifest ids must be non-empty and unique")
        }
        if (manifestItems.groupBy(OpfManifestItem::resolvedPath).values.any { aliases ->
                aliases.map(OpfManifestItem::mediaType).distinct().size > 1
            }
        ) {
            invalidPackage("EPUB manifest aliases disagree on media type")
        }
        val manifestById = manifestItems.associateBy(OpfManifestItem::id)
        manifestItems.forEach { item ->
            item.fallback?.let { fallback ->
                if (fallback !in manifestById) invalidPackage("EPUB fallback references an unknown manifest id")
            }
            item.mediaOverlay?.let { overlay ->
                if (overlay !in manifestById) invalidPackage("EPUB media overlay references an unknown manifest id")
            }
        }
        return manifestById
    }

    /** The `toc` of the spine, which has to name an NCX of the manifest; null when there is none. */
    private fun spineTocOf(spineElement: XmlElement, manifestById: Map<String, OpfManifestItem>): String? {
        val spineTocManifestIdRef = spineElement.attribute("toc")?.let {
            requireToken(it, "EPUB spine TOC idref")
        }
        spineTocManifestIdRef?.let { toc ->
            val declaration = manifestById[toc] ?: invalidPackage("EPUB spine TOC references an unknown manifest id")
            if (!declaration.mediaType.equals(NCX_MEDIA_TYPE, ignoreCase = true)) {
                invalidPackage("EPUB spine TOC must reference an NCX resource")
            }
        }
        return spineTocManifestIdRef
    }

    /** One `itemref` of the spine, of an item of the manifest. */
    private fun spineItemOf(itemref: XmlElement, manifestById: Map<String, OpfManifestItem>): OpfSpineItem {
        val idref = requireToken(requireAttribute(itemref, "idref"), "EPUB spine idref")
        val item = manifestById[idref] ?: invalidPackage("EPUB spine references an unknown manifest id: $idref")
        val linearValue = itemref.attribute("linear")
        if (linearValue != null && !linearValue.equals("yes", ignoreCase = true) &&
            !linearValue.equals("no", ignoreCase = true)
        ) {
            invalidPackage("EPUB spine linear value is invalid")
        }
        return OpfSpineItem(
            manifestIdRef = idref,
            resolvedPath = item.resolvedPath,
            linear = !itemref.attribute("linear").equals("no", ignoreCase = true),
            properties = parseTokens(itemref.attribute("properties")),
        )
    }

    @Suppress("LongParameterList") // What the package document says, read once: its attributes, its manifest, its spine and its metadata.
    private class PackageDocumentParts(
        val packageVersion: String?,
        val uniqueIdentifierReference: String?,
        val manifestItems: List<OpfManifestItem>,
        val spineTocManifestIdRef: String?,
        val spine: List<OpfSpineItem>,
        val metadata: XmlElement?,
        val pageProgressionDirection: String?,
    )

    private fun parseNavigation(
        manifest: List<OpfManifestItem>,
        entries: Map<String, EpubArchiveEntry>,
        resourceIds: Map<String, String>,
    ): List<EpubNavigationMap> = manifest.mapNotNull { item ->
        val kind = when {
            "nav" in item.properties -> EpubNavigationKind.EPUB3_NAV
            item.mediaType.equals(NCX_MEDIA_TYPE, ignoreCase = true) -> EpubNavigationKind.NCX
            else -> return@mapNotNull null
        }
        val entry = entries.getValue(item.resolvedPath)
        val limits = policy.archiveLimits
        if (entry.byteSize > limits.maximumLargeXmlBytes) {
            // Too large to read even as a stream: the book is cut by its other navigation (the NCX of an EPUB 3 book), or by its spine.
            return@mapNotNull null
        }
        // A book of more entries than a tree of its navigation leaves room for (docs/architecture/0011 section 6.2: a book that large keeps
        // its metadata in blobs, and was refused before) reads its navigation as a stream too, as a navigation over 4 MiB is read.
        val rawPoints = if (entry.byteSize > limits.maximumXmlBytes || entries.size > MAX_ENTRIES_OF_A_TREE_NAVIGATION) {
            streamedNavigationPoints(kind, item.resolvedPath, entry)
        } else {
            parseNavigationPoints(kind, item.resolvedPath, entry)
        }
        if (rawPoints.isEmpty()) {
            throw EpubAcquisitionException.InvalidPackage(
                "EPUB navigation document has no namespaced navigation points",
            )
        }
        buildNavigationMap(kind, item.resolvedPath, rawPoints, resourceIds)
    }

    /** The points of the navigation document or NCX [entry] as a tree gives them (a part that is within what is read whole). */
    private fun parseNavigationPoints(kind: EpubNavigationKind, path: String, entry: EpubArchiveEntry): List<RawNavigationPoint> {
        val xml = parseXml(path, entry)
        return when (kind) {
            EpubNavigationKind.EPUB3_NAV -> tocAnchorsOf(xml)
            EpubNavigationKind.NCX -> ncxPointsOf(xml)
        }
    }

    private fun tocAnchorsOf(xml: XmlElement): List<RawNavigationPoint> {
        if (!xml.hasExpandedName(XHTML_NAMESPACE_URI, "html") &&
            !xml.hasExpandedName(XHTML_NAMESPACE_URI, "nav")
        ) {
            throw EpubAcquisitionException.InvalidPackage(
                "EPUB navigation document has the wrong root element",
            )
        }
        val navElements = buildList {
            if (xml.hasExpandedName(XHTML_NAMESPACE_URI, "nav")) add(xml)
            addAll(xml.descendants(XHTML_NAMESPACE_URI, "nav"))
        }
        val toc = navElements.firstOrNull { nav ->
            nav.attribute(EPUB_OPS_NAMESPACE_URI, "type")
                ?.split(Regex("\\s+"))
                ?.any { it == "toc" } == true
        } ?: throw EpubAcquisitionException.InvalidPackage(
            "EPUB navigation document has no namespaced TOC",
        )
        return navigationAnchors(toc)
    }

    private fun ncxPointsOf(xml: XmlElement): List<RawNavigationPoint> {
        require(xml.hasExpandedName(NCX_NAMESPACE_URI, "ncx")) { "EPUB NCX document has the wrong root element" }
        return ncxPoints(xml)
    }

    /**
     * The points of a navigation document or NCX larger than what is read as a tree, read as a stream (docs/architecture/0012, problem 2): the
     * table of contents of an EPUB 3 document (its page list and landmarks are not read), the `navPoint`s of an NCX; each label cut to
     * [MAX_STREAMED_LABEL_CHARS], at most [MAX_STREAMED_NAVIGATION_POINTS] points (the rest of a longer one are left out).
     */
    private fun streamedNavigationPoints(kind: EpubNavigationKind, path: String, entry: EpubArchiveEntry): List<RawNavigationPoint> = try {
        val maximum = policy.archiveLimits.maximumLargeXmlBytes
        when (kind) {
            EpubNavigationKind.EPUB3_NAV -> {
                val reader = NavigationDocumentReader(MAX_STREAMED_NAVIGATION_POINTS)
                entry.streamXml(reader, maximum)
                if (!reader.tocFound) throw EpubAcquisitionException.InvalidPackage("EPUB navigation document has no namespaced TOC")
                reader.points.map { RawNavigationPoint(it.label, it.href, it.level) }
            }
            EpubNavigationKind.NCX -> {
                val reader = NcxReader(MAX_STREAMED_NAVIGATION_POINTS)
                entry.streamXml(reader, maximum)
                reader.result().map { RawNavigationPoint(it.label, it.href, it.level) }
            }
        }
    } catch (error: EpubAcquisitionException) {
        throw error
    } catch (error: IllegalArgumentException) {
        throw EpubAcquisitionException.InvalidPackage("Invalid EPUB XML at $path: ${error.message}")
    }

    private fun buildNavigationMap(
        kind: EpubNavigationKind,
        path: String,
        rawPoints: List<RawNavigationPoint>,
        resourceIds: Map<String, String>,
    ): EpubNavigationMap {
        val points = rawPoints.map { raw ->
            navigationPoint(path, raw.label, raw.href, resourceIds, raw.level)
        }
        return EpubNavigationMap(
            kind = kind,
            documentResourceId = resourceIds.getValue(path),
            documentHref = archiveHref(path),
            points = points,
        )
    }

    private fun navigationPoint(
        basePath: String,
        rawLabel: String,
        declaredHref: String,
        resourceIds: Map<String, String>,
        level: Int? = null,
    ): EpubNavigationPoint {
        val label = foldNavigationLabel(rawLabel)
        if (label.length > MAX_METADATA_VALUE_LENGTH || label.any(Char::isISOControl) ||
            declaredHref.length > MAX_RESOLVED_HREF_LENGTH || declaredHref.any(Char::isISOControl)
        ) {
            throw EpubAcquisitionException.InvalidPackage("EPUB navigation point is not bounded and printable")
        }
        val pathPart = declaredHref.substringBefore('#').substringBefore('?')
        val isExternal = declaredHref.startsWith('/') || declaredHref.startsWith("//") ||
            EXTERNAL_SCHEME.containsMatchIn(declaredHref)
        val resolvedPath = when {
            isExternal -> null
            pathPart.isEmpty() -> basePath
            else -> resolveOptionalArchivePath(basePath, declaredHref)
        }?.takeIf { it in resourceIds }
        return EpubNavigationPoint(
            label = label,
            declaredHref = declaredHref,
            resolvedHref = resolvedPath?.let(::archiveHref),
            resourceId = resolvedPath?.let(resourceIds::get),
            fragment = declaredHref.substringAfter('#', "").substringBefore('?').takeIf(String::isNotEmpty),
            level = level?.takeIf { it > 0 }?.coerceAtMost(MAX_NAVIGATION_NESTING),
        )
    }

    /** The anchors of an EPUB 3 TOC in document order, each with the number of lists it is nested in below the first. */
    private fun navigationAnchors(toc: XmlElement): List<RawNavigationPoint> {
        val output = ArrayList<RawNavigationPoint>()
        fun walk(element: XmlElement, depth: Int) {
            element.children.forEach { child ->
                if (child.hasExpandedName(XHTML_NAMESPACE_URI, "a")) {
                    child.attribute("href")?.takeIf(String::isNotBlank)?.let { href ->
                        output += RawNavigationPoint(child.textContent().trim(), href, (depth - 1).coerceAtLeast(0))
                    }
                } else {
                    walk(child, if (child.hasExpandedName(XHTML_NAMESPACE_URI, "ol")) depth + 1 else depth)
                }
            }
        }
        walk(toc, 0)
        return output
    }

    /** The points of an NCX in document order, each with the number of navPoints it is nested in. */
    private fun ncxPoints(ncx: XmlElement): List<RawNavigationPoint> {
        val output = ArrayList<RawNavigationPoint>()
        fun walk(element: XmlElement, depth: Int) {
            element.children.forEach { child ->
                if (child.hasExpandedName(NCX_NAMESPACE_URI, "navPoint")) {
                    val label = child.descendants(NCX_NAMESPACE_URI, "navLabel").firstOrNull()
                        ?.descendants(NCX_NAMESPACE_URI, "text")?.firstOrNull()
                        ?.textContent()?.trim().orEmpty()
                    child.descendants(NCX_NAMESPACE_URI, "content").firstOrNull()?.attribute("src")
                        ?.takeIf(String::isNotBlank)?.let { href -> output += RawNavigationPoint(label, href, depth) }
                    walk(child, depth + 1)
                } else {
                    walk(child, depth)
                }
            }
        }
        walk(ncx, 0)
        return output
    }

    private fun parseEncryption(
        entries: Map<String, EpubArchiveEntry>,
        resourceIds: Map<String, String>,
    ): List<EpubEncryptionDescriptor> {
        val encryptionEntry = entries[ENCRYPTION_PATH] ?: return emptyList()
        val xml = parseXml(ENCRYPTION_PATH, encryptionEntry)
        if (!xml.hasExpandedName(OCF_CONTAINER_NAMESPACE_URI, "encryption")) {
            throw EpubAcquisitionException.InvalidPackage("EPUB encryption document has the wrong root element")
        }
        val descriptors = xml.descendants(XML_ENCRYPTION_NAMESPACE_URI, "EncryptedData").map { encryptedData ->
            val algorithm = encryptedData.descendants(XML_ENCRYPTION_NAMESPACE_URI, "EncryptionMethod")
                .singleOrNull()?.attribute("Algorithm")
                ?: throw EpubAcquisitionException.InvalidPackage("EPUB encryption method is missing")
            val uri = encryptedData.descendants(XML_ENCRYPTION_NAMESPACE_URI, "CipherReference")
                .singleOrNull()?.attribute("URI")
                ?: throw EpubAcquisitionException.InvalidPackage("EPUB encrypted resource URI is missing")
            val resolvedPath = resolveOptionalArchivePath("root", uri)
                ?: resolveOptionalArchivePath(ENCRYPTION_PATH, uri)
                ?: throw EpubAcquisitionException.InvalidPackage("EPUB encrypted resource URI is unsafe")
            val resourceId = resourceIds[resolvedPath] ?: throw EpubAcquisitionException.ResourceMissing(resolvedPath)
            EpubEncryptionDescriptor(
                resourceId = resourceId,
                algorithm = algorithm,
            )
        }
        if (descriptors.isEmpty()) {
            throw EpubAcquisitionException.InvalidPackage("EPUB encryption document has no encrypted resources")
        }
        if (descriptors.map(EpubEncryptionDescriptor::resourceId).distinct().size != descriptors.size) {
            throw EpubAcquisitionException.InvalidPackage("EPUB encryption resource declarations are duplicated")
        }
        return descriptors
    }

    private fun parseXml(path: String, entry: EpubArchiveEntry): XmlElement = try {
        val maximum = policy.archiveLimits.maximumXmlBytes
        // A part is parsed whole, so it is as small as an XML part is allowed to be; a larger one is not read.
        if (entry.byteSize > maximum) throw EpubAcquisitionException.XmlPartTooLarge(path, entry.byteSize, maximum)
        BoundedXmlParser.parse(entry.bytesWithin(maximum), maximum)
    } catch (error: EpubAcquisitionException.InvalidArchive) {
        throw error
    } catch (error: EpubAcquisitionException.XmlPartTooLarge) {
        throw error
    } catch (error: IllegalArgumentException) {
        throw EpubAcquisitionException.InvalidPackage("Invalid EPUB XML at $path: ${error.message}")
    }

    /**
     * The package document: parsed whole when it is within [EpubArchiveLimits.maximumXmlBytes], as every book has been read; larger (up to
     * [EpubArchiveLimits.maximumLargeXmlBytes]) read as a stream, into a tree of only what [parsePackage] reads of it
     * ([PackageDocumentReducer]); larger still refused, with its size and the limit.
     */
    private fun parsePackageDocument(path: String, entry: EpubArchiveEntry): XmlElement {
        val limits = policy.archiveLimits
        if (entry.byteSize <= limits.maximumXmlBytes) return parseXml(path, entry)
        if (entry.byteSize > limits.maximumLargeXmlBytes) {
            throw EpubAcquisitionException.XmlPartTooLarge(path, entry.byteSize, limits.maximumLargeXmlBytes)
        }
        return streamPackageDocument(path, entry)
    }

    private fun streamPackageDocument(path: String, entry: EpubArchiveEntry): XmlElement = try {
        // A book with more manifest items than it may have entries is refused as the items are counted, before a tree of them is built
        // (a book with more metadata than its rows hold keeps it in blobs: docs/architecture/0011 section 6.2).
        val capacity = policy.archiveLimits.maximumEntries
        PackageDocumentReducer(capacity) {
            EpubAcquisitionException.PersistenceLimitExceeded(
                "EPUB has too many parts to store: its package document $path (${entry.byteSize} bytes) lists more than $it manifest items, " +
                    "and a book may have $it entries",
            )
        }.also { entry.streamXml(it, policy.archiveLimits.maximumLargeXmlBytes) }.document
    } catch (error: EpubAcquisitionException) {
        throw error
    } catch (error: IllegalArgumentException) {
        throw EpubAcquisitionException.InvalidPackage("Invalid EPUB XML at $path: ${error.message}")
    }

    /** A stylesheet's bytes, which are read whole to find the resources it names: at most [maximum]. */
    private fun EpubArchiveEntry.cssBytes(path: String, maximum: Long): ByteArray {
        if (byteSize > maximum) {
            throw EpubAcquisitionException.InvalidPackage("EPUB stylesheet is too large to read: $path")
        }
        return bytesWithin(maximum)
    }

    private fun cssGraph(
        item: OpfManifestItem,
        bytes: ByteArray,
        availablePaths: Set<String>,
    ): EpubCssDependencyGraph {
        // A stylesheet that is not valid text has no references to follow; that is not an error.
        val text = runCatching { StrictTextDecoder.decode(bytes).text }.getOrNull()
            ?: return EpubCssDependencyGraph(archiveHref(item.resolvedPath), emptyList())
        val declared = try {
            BoundedCssReferenceTokenizer(text).references()
        } catch (error: IllegalArgumentException) {
            throw EpubAcquisitionException.InvalidPackage(
                "Invalid EPUB CSS at ${item.resolvedPath}: ${error.message}",
            )
        }
        val references = declared.map { reference ->
            val external = reference.startsWith('/') || reference.startsWith("//") ||
                EXTERNAL_SCHEME.containsMatchIn(reference)
            val resolvedPath = if (!external && !reference.startsWith('#')) {
                resolveOptionalArchivePath(item.resolvedPath, reference)?.takeIf { it in availablePaths }
            } else {
                null
            }
            EpubCssReference(
                declaredReference = reference,
                resolvedHref = resolvedPath?.let(::archiveHref),
                external = external,
            )
        }
        return EpubCssDependencyGraph(archiveHref(item.resolvedPath), references)
    }
}

/** Small CSS lexical scanner used only for URL dependency discovery; publisher bytes stay exact. */
internal class BoundedCssReferenceTokenizer(
    private val source: String,
) {
    private var cursor: Int = 0
    private val discovered = LinkedHashSet<String>()

    fun references(): List<String> {
        while (cursor < source.length) {
            when {
                startsComment() -> skipComment()
                source[cursor] == '\'' || source[cursor] == '"' -> skipString(source[cursor])
                source[cursor] == '@' -> consumeAtRule()
                source[cursor].isCssNameStart() || source[cursor] == '\\' -> consumeIdentifierOrFunction()
                else -> cursor++
            }
        }
        return discovered.toList()
    }

    private fun consumeAtRule() {
        cursor++
        val name = readIdentifier().lowercase()
        if (name != "import") return
        skipWhitespaceAndComments()
        when {
            cursor >= source.length -> Unit
            source[cursor] == '\'' || source[cursor] == '"' -> add(readString(source[cursor]))
            else -> {
                val checkpoint = cursor
                val function = readIdentifier().lowercase()
                skipCommentsOnly()
                if (function == "url" && cursor < source.length && source[cursor] == '(') {
                    add(readUrlFunction())
                } else {
                    cursor = checkpoint
                }
            }
        }
    }

    private fun consumeIdentifierOrFunction() {
        val name = readIdentifier().lowercase()
        skipCommentsOnly()
        if (name == "url" && cursor < source.length && source[cursor] == '(') {
            add(readUrlFunction())
        }
    }

    private fun readUrlFunction(): String {
        check(source[cursor] == '(')
        cursor++
        skipWhitespaceAndComments()
        if (cursor >= source.length) throw IllegalArgumentException("unterminated url()")
        val value = if (source[cursor] == '\'' || source[cursor] == '"') {
            readString(source[cursor]).also {
                skipWhitespaceAndComments()
                require(cursor < source.length && source[cursor] == ')') { "unterminated url()" }
                cursor++
            }
        } else {
            buildString {
                var trailingWhitespace = false
                while (cursor < source.length && source[cursor] != ')') {
                    when {
                        startsComment() -> {
                            skipComment()
                        }
                        source[cursor].isWhitespace() -> {
                            cursor++
                            trailingWhitespace = true
                        }
                        source[cursor] == '\\' -> {
                            require(!trailingWhitespace || isEmpty()) {
                                "unquoted url() contains internal whitespace"
                            }
                            append(readEscape())
                        }
                        source[cursor] == '\'' || source[cursor] == '"' || source[cursor] == '(' ->
                            throw IllegalArgumentException("unquoted url() contains an unsafe delimiter")
                        else -> {
                            require(!trailingWhitespace || isEmpty()) {
                                "unquoted url() contains internal whitespace"
                            }
                            append(source[cursor++])
                        }
                    }
                    require(length <= MAX_CSS_REFERENCE_CHARS) { "CSS reference is too large" }
                }
                require(cursor < source.length && source[cursor] == ')') { "unterminated url()" }
                cursor++
            }
        }
        return value.trim()
    }

    private fun readIdentifier(): String {
        val decoded = StringBuilder()
        var exceedsKeywordLength = false
        while (cursor < source.length) {
            val value = source[cursor]
            val fragment = when {
                value.isCssNameCharacter() -> {
                    cursor++
                    value.toString()
                }
                value == '\\' -> readEscape()
                else -> break
            }
            if (!exceedsKeywordLength) {
                if (decoded.length + fragment.length <= MAX_CSS_KEYWORD_CHARS) {
                    decoded.append(fragment)
                } else {
                    exceedsKeywordLength = true
                }
            }
        }
        return if (exceedsKeywordLength) "" else decoded.toString()
    }

    private fun readString(quote: Char): String {
        check(source[cursor] == quote)
        cursor++
        return buildString {
            while (cursor < source.length && source[cursor] != quote) {
                when (source[cursor]) {
                    '\\' -> append(readEscape())
                    '\n', '\r', '\u000c' -> throw IllegalArgumentException("CSS string contains an unescaped newline")
                    else -> append(source[cursor++])
                }
                require(length <= MAX_CSS_REFERENCE_CHARS) { "CSS reference is too large" }
            }
            require(cursor < source.length && source[cursor] == quote) { "unterminated CSS string" }
            cursor++
        }
    }

    private fun skipString(quote: Char) {
        check(source[cursor] == quote)
        cursor++
        while (cursor < source.length && source[cursor] != quote) {
            when (source[cursor]) {
                '\\' -> readEscape()
                '\n', '\r', '\u000c' -> throw IllegalArgumentException("CSS string contains an unescaped newline")
                else -> cursor++
            }
        }
        require(cursor < source.length && source[cursor] == quote) { "unterminated CSS string" }
        cursor++
    }

    private fun readEscape(): String {
        check(source[cursor] == '\\')
        cursor++
        require(cursor < source.length) { "unterminated CSS escape" }
        if (source[cursor] == '\n') {
            cursor++
            return ""
        }
        if (source[cursor] == '\r') {
            cursor++
            if (cursor < source.length && source[cursor] == '\n') cursor++
            return ""
        }
        if (source[cursor] == '\u000c') {
            cursor++
            return ""
        }
        if (source[cursor].isCssHexDigit()) {
            var codePoint = 0
            var digits = 0
            while (cursor < source.length && digits < 6 && source[cursor].isCssHexDigit()) {
                codePoint = codePoint * 16 + source[cursor].digitToInt(16)
                cursor++
                digits++
            }
            if (cursor < source.length && source[cursor].isWhitespace()) cursor++
            require(codePoint != 0 && codePoint <= 0x10ffff && codePoint !in 0xd800..0xdfff) {
                "CSS escape resolves to an invalid character"
            }
            return codePoint.toCssString()
        }
        return source[cursor++].toString()
    }

    private fun skipWhitespaceAndComments() {
        while (cursor < source.length) {
            when {
                source[cursor].isWhitespace() -> cursor++
                startsComment() -> skipComment()
                else -> return
            }
        }
    }

    private fun skipCommentsOnly() {
        while (startsComment()) skipComment()
    }

    private fun startsComment(): Boolean =
        cursor + 1 < source.length && source[cursor] == '/' && source[cursor + 1] == '*'

    private fun skipComment() {
        val end = source.indexOf("*/", cursor + 2)
        require(end >= 0) { "unterminated CSS comment" }
        cursor = end + 2
    }

    private fun add(value: String) {
        if (value.isBlank()) return
        require(value.length <= MAX_CSS_REFERENCE_CHARS && value.none(Char::isISOControl)) {
            "CSS reference is not bounded and printable"
        }
        discovered += value
        require(discovered.size <= MAX_EPUB_AUXILIARY_GRAPH_ENTRIES) {
            "EPUB CSS dependency graph has too many references"
        }
    }
}

private fun Char.isCssNameStart(): Boolean = isLetter() || this == '_' || this == '-' || code >= 0x80
private fun Char.isCssNameCharacter(): Boolean = isCssNameStart() || isDigit()
private fun Char.isCssHexDigit(): Boolean = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

private fun Int.toCssString(): String = if (this <= 0xffff) {
    toChar().toString()
} else {
    val adjusted = this - 0x10000
    charArrayOf(
        ((adjusted ushr 10) + 0xd800).toChar(),
        ((adjusted and 0x3ff) + 0xdc00).toChar(),
    ).concatToString()
}

/**
 * A navigation label with every run of whitespace and control characters that holds a control character (a line break, a tab, U+0085
 * of a pretty-printed navigation) folded into one space, and trimmed. A label without a control character is kept as it is, so a book
 * that imported before keeps its labels, and the split plan (whose digest is part of the import id) its titles.
 */
internal fun foldNavigationLabel(label: String): String {
    if (label.none(Char::isISOControl)) return label
    val folded = StringBuilder(label.length)
    var pendingBreak = false
    var run = StringBuilder()
    fun flush() {
        if (run.isEmpty()) return
        if (pendingBreak) folded.append(' ') else folded.append(run)
        run = StringBuilder()
        pendingBreak = false
    }
    for (character in label) {
        if (character.isWhitespace() || character.isISOControl()) {
            run.append(character)
            if (character.isISOControl()) pendingBreak = true
        } else {
            flush()
            folded.append(character)
        }
    }
    flush()
    return folded.toString().trim { it.isWhitespace() || it.isISOControl() }
}

/** How many times a plan is refined (one chapter cut into more) before the book is given up as one that cannot be cut so that it fits. */
private const val MAX_SPLIT_REFINEMENTS: Int = 64

/**
 * The most entries of a book whose navigation is read as a tree when it is within an XML part: more than that is a book whose metadata is
 * kept in blobs (it was refused before), and its navigation is read as a stream, as one over 4 MiB is (the tree of a navigation of 50,000
 * entries, with the package of 100,000 held, is more than a 128 MB heap has).
 */
private const val MAX_ENTRIES_OF_A_TREE_NAVIGATION: Int = 40_000

/** The most spine documents of one chapter of a book whose metadata is kept in blobs: a unit opened decodes the metadata of that many. */
private const val MAX_EXTERNAL_CHAPTER_DOCUMENTS: Int = 2_000

/** The logical path under which the metadata blob of a chapter is named ([ExternalEpubSpine]). */
private const val EXTERNAL_METADATA_LOGICAL_PATH: String = "shinsou-internal://epub-spine-metadata"

/** The most characters the strings of one chapter's graph may have before it is cut (its JSON, about twice that, has to fit a metadata blob). */
private const val EXTERNAL_METADATA_RAW_CHARS: Long = 6_000_000L

/** A chapter cut into parts by its size is cut into this many times as many as its size needs (each part also repeats the package's own resources). */
private const val REFINE_SAFETY_FACTOR: Int = 2

/** What one resource, manifest item, spine document and navigation point take of the stored JSON besides their strings (measured on books of thousands of documents). */
private const val ESTIMATED_CHARS_PER_RESOURCE: Int = 480
private const val ESTIMATED_CHARS_PER_MANIFEST_ITEM: Int = 210
private const val ESTIMATED_CHARS_PER_SPINE_DOCUMENT: Int = 240
private const val ESTIMATED_CHARS_PER_NAVIGATION_POINT: Int = 150

private class RawNavigationPoint(val label: String, val href: String, val level: Int)

/**
 * How many points of a navigation too large to read as a tree are kept (the first ones, in document order): it is a table of contents, and the
 * points are stored with the book, a few hundred characters each; the chapters it cuts the book into are never more than 10,000.
 */
private const val MAX_STREAMED_NAVIGATION_POINTS: Int = 20_000

private data class OpfManifestItem(
    val id: String,
    val declaredHref: String,
    val resolvedPath: String,
    val mediaType: String,
    val properties: Set<String>,
    val fallback: String?,
    val mediaOverlay: String?,
)

private data class OpfSpineItem(
    val manifestIdRef: String,
    val resolvedPath: String,
    val linear: Boolean,
    val properties: Set<String>,
)

private data class ParsedEpub(
    val packageDocumentPath: String,
    val manifest: List<OpfManifestItem>,
    val spine: List<OpfSpineItem>,
    val resourceIds: Map<String, String>,
    val mediaTypes: Map<String, String>,
    val propertiesByPath: Map<String, Set<String>>,
    val encryption: List<EpubEncryptionDescriptor>,
    val renditions: List<EpubRendition>,
    val pageProgression: ImageProgression,
    val pageProgressionDirection: String?,
    val packageVersion: String?,
    val uniqueIdentifierIdRef: String?,
    val spineTocManifestIdRef: String?,
    val uniqueIdentifier: String?,
    val title: String?,
    val language: String?,
    val cssDependencies: List<EpubCssDependencyGraph>,
    val navigation: List<EpubNavigationMap>,
) {
    private val hrefs = HashMap<String, String>()

    /** [archiveHref] of [path], made once: the graph, the spine and the metadata of a book of 50,000 documents share each href. */
    fun hrefOf(path: String): String = hrefs.getOrPut(path) { archiveHref(path).let { href -> if (href == path) path else href } }
}

/** A package that is not one: [EpubAcquisitionException.InvalidPackage] with [message]. */
private fun invalidPackage(message: String): Nothing = throw EpubAcquisitionException.InvalidPackage(message)

private fun renditionFromProperties(properties: Set<String>): EpubRendition? {
    fun value(prefix: String, label: String): String? {
        val values = properties.mapNotNull { property ->
            property.takeIf { it.startsWith(prefix) }?.removePrefix(prefix)?.takeIf(String::isNotBlank)
        }.distinct()
        if (values.size > 1) {
            throw EpubAcquisitionException.InvalidPackage("EPUB spine item declares conflicting $label")
        }
        return values.singleOrNull()
    }
    val layout = value("rendition:layout-", "rendition layouts")
    val orientation = value("rendition:orientation-", "rendition orientations")
    val spread = value("rendition:spread-", "rendition spreads")
    return if (layout == null && orientation == null && spread == null) {
        null
    } else {
        EpubRendition(layout = layout, orientation = orientation, spread = spread)
    }
}

private fun buildAggregateDigestInput(
    archive: BlobRef,
    resources: Map<String, BlobRef>,
): ByteArray = buildString {
    append(archive.plaintextDigest)
    resources.forEach { (path, reference) ->
        append(path.encodeToByteArray().size)
        append(':')
        append(path)
        append(reference.plaintextDigest)
    }
}.encodeToByteArray()

private fun requireAttribute(element: XmlElement, name: String): String =
    element.attribute(name)?.takeIf(String::isNotBlank)
        ?: throw EpubAcquisitionException.InvalidPackage("EPUB ${element.localName} is missing $name")

private fun requireToken(value: String, label: String): String {
    if (value.isBlank() || value.length > MAX_TOKEN_LENGTH || value.any(Char::isWhitespace) ||
        value.any(Char::isISOControl)
    ) {
        throw EpubAcquisitionException.InvalidPackage("$label is invalid")
    }
    return value
}

private fun parseTokens(value: String?): Set<String> {
    if (value.isNullOrBlank()) return emptySet()
    val tokens = value.split(Regex("\\s+")).filter(String::isNotBlank)
    if (tokens.size > MAX_PROPERTY_TOKENS) {
        throw EpubAcquisitionException.InvalidPackage("EPUB property list is too large")
    }
    return tokens.mapTo(linkedSetOf()) { requireToken(it, "EPUB property") }
}

private fun requireMediaType(value: String): String {
    if (value.length > MAX_MEDIA_TYPE_LENGTH || !MEDIA_TYPE.matches(value)) {
        throw EpubAcquisitionException.InvalidPackage("EPUB manifest media type is invalid")
    }
    return value
}

private fun inferMediaType(path: String): String = if (path == MIMETYPE_PATH) {
    "text/plain"
} else when (path.substringAfterLast('.', "").lowercase()) {
    "xhtml", "xht" -> "application/xhtml+xml"
    "html", "htm" -> "text/html"
    "css" -> CSS_MEDIA_TYPE
    "xml" -> "application/xml"
    "ncx" -> "application/x-dtbncx+xml"
    "svg" -> "image/svg+xml"
    "png" -> "image/png"
    "jpg", "jpeg" -> "image/jpeg"
    "gif" -> "image/gif"
    "webp" -> "image/webp"
    "avif" -> "image/avif"
    "woff" -> "font/woff"
    "woff2" -> "font/woff2"
    "ttf" -> "font/ttf"
    "otf" -> "font/otf"
    "mp3" -> "audio/mpeg"
    "m4a", "mp4" -> "audio/mp4"
    "smil" -> "application/smil+xml"
    "js" -> "text/javascript"
    "txt" -> "text/plain"
    else -> "application/octet-stream"
}

private val MEDIA_TYPE = Regex("[A-Za-z0-9!#${'$'}%&'*+.^_`|~-]+/[A-Za-z0-9!#${'$'}%&'*+.^_`|~-]+")
private val EXTERNAL_SCHEME = Regex("^[A-Za-z][A-Za-z0-9+.-]*:")
private const val MAX_TOKEN_LENGTH: Int = 512
private const val MAX_NAVIGATION_NESTING: Int = 64
private const val MAX_PROPERTY_TOKENS: Int = 128
private const val MAX_METADATA_VALUE_LENGTH: Int = 4096
private const val MAX_RESOLVED_HREF_LENGTH: Int = 4096
private const val MAX_MEDIA_TYPE_LENGTH: Int = 256
private const val MAX_CSS_KEYWORD_CHARS: Int = 16
private const val MAX_CSS_REFERENCE_CHARS: Int = 4_096
private const val EPUB_ARCHIVE_MEDIA_TYPE: String = "application/epub+zip"
private const val OPF_MEDIA_TYPE: String = "application/oebps-package+xml"
private const val CSS_MEDIA_TYPE: String = "text/css"
private const val NCX_MEDIA_TYPE: String = "application/x-dtbncx+xml"
private const val OCF_CONTAINER_NAMESPACE_URI: String =
    "urn:oasis:names:tc:opendocument:xmlns:container"
internal const val OPF_NAMESPACE_URI: String = "http://www.idpf.org/2007/opf"
internal const val XHTML_NAMESPACE_URI: String = "http://www.w3.org/1999/xhtml"
internal const val NCX_NAMESPACE_URI: String = "http://www.daisy.org/z3986/2005/ncx/"
private const val XML_ENCRYPTION_NAMESPACE_URI: String = "http://www.w3.org/2001/04/xmlenc#"
internal const val DC_NAMESPACE_URI: String = "http://purl.org/dc/elements/1.1/"
internal const val EPUB_OPS_NAMESPACE_URI: String = "http://www.idpf.org/2007/ops"
private const val MIMETYPE_PATH: String = "mimetype"
private const val CONTAINER_PATH: String = "META-INF/container.xml"
private const val ENCRYPTION_PATH: String = "META-INF/encryption.xml"
private const val EPUB_ARCHIVE_LOGICAL_PATH: String = "shinsou-internal://epub-archive"
private const val EPUB_ARCHIVE_WRITE_CHUNK_BYTES: Int = 64 * 1024
internal val EPUB_PERSISTENCE_JSON = Json {
    encodeDefaults = true
    explicitNulls = true
    ignoreUnknownKeys = false
    allowStructuredMapKeys = true
}
