package dev.shinsou.kmp.local

import dev.shinsou.kmp.content.ContentFoundationRuntime
import dev.shinsou.kmp.content.readExternalSpine
import dev.shinsou.kmp.content.access.ContentOperationGate
import dev.shinsou.kmp.content.acquisition.EpubArchiveSource
import dev.shinsou.kmp.content.acquisition.EpubLayoutRequirement
import dev.shinsou.kmp.content.acquisition.EpubNavigationKind
import dev.shinsou.kmp.content.acquisition.HELD_RICH_DOCUMENT_BYTES
import dev.shinsou.kmp.content.acquisition.HELD_RICH_MARKUP_TOTAL_BYTES
import dev.shinsou.kmp.content.acquisition.LEGACY_EPUB_BODY_BYTES
import dev.shinsou.kmp.content.acquisition.LEGACY_EPUB_EXPANDED_FACTOR
import dev.shinsou.kmp.content.acquisition.EpubReadingAnalysis
import dev.shinsou.kmp.content.acquisition.EpubReadingBook
import dev.shinsou.kmp.content.acquisition.EpubSplitPlan
import dev.shinsou.kmp.content.acquisition.EpubTextBook
import dev.shinsou.kmp.content.acquisition.EpubTextResource
import dev.shinsou.kmp.content.acquisition.LARGE_RICH_DOCUMENT_BYTES
import dev.shinsou.kmp.content.acquisition.analyzeEpubForReadingInParts
import dev.shinsou.kmp.contract.IMPORT_STORAGE_RESERVE_BYTES
import dev.shinsou.kmp.files.availableBytes
import dev.shinsou.kmp.content.acquisition.RichBookContent
import dev.shinsou.kmp.content.acquisition.RichNavigationMap
import dev.shinsou.kmp.content.acquisition.RichNavigationPoint
import dev.shinsou.kmp.content.acquisition.RichOutlinePlans
import dev.shinsou.kmp.content.acquisition.RichPackagePictures
import dev.shinsou.kmp.content.acquisition.RichSpineInput
import dev.shinsou.kmp.content.acquisition.analyzeEpubForReading
import dev.shinsou.kmp.content.blob.RandomAccessBlobReadLease
import dev.shinsou.kmp.content.blob.readWithin
import dev.shinsou.kmp.content.acquisition.planRichOutline
import dev.shinsou.kmp.domain.content.BlobRef
import dev.shinsou.kmp.domain.content.ContentManifest
import dev.shinsou.kmp.domain.content.ContentRepresentation
import dev.shinsou.kmp.domain.content.EpubPackageNavigationKind
import dev.shinsou.kmp.domain.content.EpubResource
import dev.shinsou.kmp.domain.content.ExternalEpubSpine
import dev.shinsou.kmp.domain.content.ImageProgression
import dev.shinsou.kmp.domain.model.Acquisition
import dev.shinsou.kmp.logging.Log
import dev.shinsou.kmp.domain.model.AcquisitionOrigin
import dev.shinsou.kmp.domain.model.Publication
import dev.shinsou.kmp.domain.model.PublicationKey
import dev.shinsou.kmp.domain.model.PublicationUnit
import dev.shinsou.kmp.domain.model.ReadingScope
import dev.shinsou.kmp.domain.model.UnitKey
import dev.shinsou.kmp.rights.ContentAccessRequest
import dev.shinsou.kmp.rights.ContentOperation
import dev.shinsou.kmp.rights.RightsScope

/**
 * A local EPUB of the content store that is one unit of the whole book, as an earlier version imported
 * every EPUB ([LocalStoredEpubs.read]): what converting it into chapters starts from.
 */
internal class LocalStoredEpub(
    val title: String,
    val chapterUrl: String,
    val unitKey: UnitKey,
    val scope: ReadingScope,
    val representation: ContentRepresentation.EpubSpine,
    /** What the unit's body is read under ([LocalStoredEpubs.openArchive]). */
    val access: ContentAccessRequest,
) {
    val publicationKey: PublicationKey get() = scope.publicationId

    /** The archive the book was imported from; its blob is what a conversion shares with the new title. */
    val archive: BlobRef get() = representation.packageGraph.archive

    val archiveDigest: String get() = archive.plaintextDigest

    /**
     * The import id the file was imported under: `local-epub:sha256:<digest of the archive>`, which
     * is what an import of this file gives it ([LocalTypedContentController.prepare]).
     */
    val baseImportId: String get() = "local-epub:sha256:$archiveDigest"
}

/**
 * One chapter (unit) of a [LocalStoredEpubBook]: its library chapter URL, reading scope, EPUB
 * representation, what its body is read under, and where its first document is in the whole spine.
 */
internal class LocalStoredEpubUnit(
    val chapterUrl: String,
    val unitKey: UnitKey,
    val scope: ReadingScope,
    val representation: ContentRepresentation.EpubSpine,
    val access: ContentAccessRequest,
    val firstSpineIndex: Int,
)

/**
 * A local EPUB of the content store as a whole book, whether it is one unit (an unsplit title) or a
 * unit per chapter ([LocalStoredEpubs.readBook]): what reading it as a text starts from. The units
 * hold consecutive runs of the spine, so a spine document of the book is `firstSpineIndex + index` of its unit.
 */
internal class LocalStoredEpubBook(
    val publicationKey: PublicationKey,
    val title: String,
    /** The units in reading order. */
    val units: List<LocalStoredEpubUnit>,
) {
    /** Whether the package declares the book fixed-layout (pre-paginated), which reads in its own layout whatever its size. */
    val isFixedLayout: Boolean
        get() = units.any { unit -> unit.representation.packageGraph.renditions.any { it.layout.equals("pre-paginated", ignoreCase = true) } }

    val spineSize: Int get() = units.last().let { it.firstSpineIndex + it.representation.documents.size }

    /** The SHA-256 of the EPUB file, which its text version is identified by ([dev.shinsou.kmp.content.acquisition.epubTextBaseImportId]). */
    val archiveDigest: String get() = units.first().representation.packageGraph.archive.plaintextDigest

    /** The index of the unit that holds the spine document [spineIndex]. */
    fun unitIndexOf(spineIndex: Int): Int = units.indexOfLast { it.firstSpineIndex <= spineIndex }.coerceAtLeast(0)
}

/**
 * How a stored EPUB reads as rich text ([LocalStoredEpubs.readingOf]): the judgement, the plans that cut it, and its pictures. The
 * book of a large EPUB (docs/architecture/0011 stage S7) is on disk: [close] releases it, and a source made of it ([richSource]) is
 * closed with the reading, not apart from it.
 */
internal class StoredEpubReading(
    val analysis: EpubReadingAnalysis,
    val plans: RichOutlinePlans?,
    val pictures: RichPackagePictures,
) : AutoCloseable {
    /** The rich source of this reading of the EPUB [book]: null when it has to keep its layout. It owns the book it holds. */
    fun richSource(book: LocalStoredEpubBook): RichEpubSource? =
        analysis.richSource(book.archiveDigest, book.title, plans) { _ -> pictures }?.owning(this)

    /** The rich book this reading made; null when the EPUB has to keep its layout. It is closed with the reading. */
    fun richBook(): RichBookContent? = when (analysis) {
        is EpubReadingAnalysis.Readable -> analysis.book
        is EpubReadingAnalysis.ReadableLarge -> analysis.book
        is EpubReadingAnalysis.LayoutRequired -> null
    }

    override fun close() {
        (analysis as? EpubReadingAnalysis.ReadableLarge)?.book?.close()
    }
}

/**
 * The archive of a stored EPUB, open for reading at any offset ([LocalStoredEpubs.openArchive]): verified once, when it was
 * opened, and then read in parts, so an archive of gigabytes is never held. Close it when the import that reads it is done.
 */
internal class StoredEpubArchive(private val lease: RandomAccessBlobReadLease, checkpoint: () -> Unit) {
    val source: EpubArchiveSource = object : EpubArchiveSource {
        override val byteSize: Long get() = lease.byteSize
        override fun read(offset: Long, byteCount: Int): ByteArray = lease.readAt(offset, byteCount)
        override fun cancellationCheckpoint(): Unit = checkpoint()
    }

    fun close() {
        lease.close()
    }
}

/** What the outline of a stored local EPUB says without reading its manifests. */
internal class LocalEpubOutlineInfo(val chapterCount: Int, val hasPlan: Boolean)

/** The local EPUB titles of the content store, read back for conversion into chapters ([LocalEpubResplitter]). */
internal class LocalStoredEpubs(
    private val foundation: ContentFoundationRuntime,
    private val operationGate: ContentOperationGate,
    private val readBounds: LocalReadBounds = LocalReadBounds(),
    /** What an EPUB may be to be read as text ([dev.shinsou.kmp.content.acquisition.EpubAcquisitionPolicy.legacyBodyBytes]). */
    private val legacyEpubBytes: Long = LEGACY_EPUB_BODY_BYTES,
    private val heldDocumentBytes: Long = HELD_RICH_DOCUMENT_BYTES,
    private val heldMarkupTotalBytes: Long = HELD_RICH_MARKUP_TOTAL_BYTES,
) {
    /**
     * The stored local EPUB [key] when it is one unit with no split plan (an unsplit title); null when
     * it is anything else, or when it is not readable as an EPUB.
     */
    fun read(key: PublicationKey): LocalStoredEpub? = foundation.publications.find(key)?.let { publication ->
        publication.acquisitions.singleOrNull()
            ?.takeIf { it.origin == AcquisitionOrigin.LocalEpub && it.splitPlanJson == null }
            ?.let { acquisition -> readUnit(publication, acquisition) }
    }

    private fun readUnit(publication: Publication, acquisition: Acquisition): LocalStoredEpub? =
        acquisition.units.singleOrNull()?.let { unit ->
            unit.latestManifest?.let { manifest ->
                spineOf(manifest)?.let { representation ->
                    LocalStoredEpub(
                        title = publication.title,
                        chapterUrl = TypedLocalChapterReference(publication.key, acquisition.id, unit.key).encode(),
                        unitKey = unit.key,
                        scope = scopeOf(publication.key, acquisition.id, unit, manifest),
                        representation = representation,
                        access = accessOf(publication, acquisition, unit, manifest),
                    )
                }
            }
        }

    /**
     * The EPUB spine of [manifest]'s one representation: itself, or the one a stub keeps in its metadata blob (docs/architecture/0011
     * section 6.2), read under the rights of the unit as its bodies are; null when it is neither, or the blob is missing or not its.
     */
    private fun spineOf(manifest: ContentManifest): ContentRepresentation.EpubSpine? =
        when (val representation = manifest.representations.singleOrNull()) {
            is ContentRepresentation.EpubSpine -> representation
            is ExternalEpubSpine -> try {
                foundation.blobStore.readExternalSpine(representation)
            } catch (failure: IllegalArgumentException) {
                Log.warn("Local", failure) { "The metadata of a stored EPUB chapter does not match its record" }
                null
            }
            else -> null
        }

    /**
     * The archive of [source], opened under the rights of its unit for reading at any offset (docs/architecture/0011 stage S6):
     * verified once, not whole into memory, whatever its size.
     */
    fun openArchive(source: LocalStoredEpub, cancellationCheckpoint: () -> Unit = {}): StoredEpubArchive {
        cancellationCheckpoint()
        return operationGate.execute(source.access, ContentOperation.DISPLAY) {
            foundation.blobStore.openRandomAccess(source.archive)?.let { StoredEpubArchive(it, cancellationCheckpoint) }
                ?: unavailable("The local EPUB body is missing or corrupt.")
        }
    }

    /** The reading scope and EPUB representation of the unit [chapterUrl] names; null when it is not a stored EPUB. */
    fun unitOf(chapterUrl: String): Pair<ReadingScope, ContentRepresentation.EpubSpine>? {
        val read = TypedLocalChapterReference.parse(chapterUrl)?.let { foundation.publications.findUnit(it.unitKey) }
        val manifest = read?.unit?.latestManifest
        val representation = manifest?.let(::spineOf)
        return if (read == null || manifest == null || representation == null) {
            null
        } else {
            scopeOf(read.outline.key, read.acquisition.id, read.unit, manifest) to representation
        }
    }

    /** The chapters the navigation of [source] gives, from what is stored of it (no archive is read). One chapter when it gives none. */
    fun navigationPlanOf(source: LocalStoredEpub): EpubSplitPlan {
        val representation = source.representation
        val sizeByHref = representation.packageGraph.resources.associate { it.href to it.resource.blob.byteSize }
        return EpubSplitPlan.fromRepresentation(representation, representation.documents.map { sizeByHref[it.href] ?: 0L })
    }

    /**
     * The stored local EPUB [key] as a whole book, split or not; null when it is not a local EPUB, or one
     * whose units do not tile the spine of the plan it is stored with.
     */
    fun readBook(key: PublicationKey): LocalStoredEpubBook? {
        val publication = foundation.publications.find(key)
        val acquisition = publication?.acquisitions?.singleOrNull()?.takeIf { it.origin == AcquisitionOrigin.LocalEpub }
        val units = if (publication == null || acquisition == null) null else storedUnitsOf(publication, acquisition)
        return units?.let { LocalStoredEpubBook(key, checkNotNull(publication).title, it) }
    }

    private fun storedUnitsOf(publication: Publication, acquisition: Acquisition): List<LocalStoredEpubUnit>? {
        val units = acquisition.orderedUnits()
        val plan = acquisition.splitPlanJson?.let { json -> runCatching { EpubSplitPlan.fromCanonicalJson(json) }.getOrNull() }
        val planned = if (plan == null) units.size == 1 else plan.chapters.size == units.size
        val stored = if (planned && units.isNotEmpty()) {
            units.mapIndexedNotNull { index, unit -> storedUnit(publication, acquisition, unit, plan?.chapters?.get(index)?.firstSpineIndex ?: 0) }
        } else {
            emptyList()
        }
        // The units hold consecutive runs of the spine, from its first document.
        var next = 0
        val tiles = stored.size == units.size && stored.all { unit ->
            (unit.firstSpineIndex == next).also { next += unit.representation.documents.size }
        }
        return stored.takeIf { tiles && stored.isNotEmpty() }
    }

    private fun storedUnit(publication: Publication, acquisition: Acquisition, unit: PublicationUnit, firstSpineIndex: Int): LocalStoredEpubUnit? {
        val manifest = unit.latestManifest
        val representation = manifest?.let(::spineOf)
        return if (manifest == null || representation == null) {
            null
        } else {
            LocalStoredEpubUnit(
                chapterUrl = TypedLocalChapterReference(publication.key, acquisition.id, unit.key).encode(),
                unitKey = unit.key,
                scope = scopeOf(publication.key, acquisition.id, unit, manifest),
                representation = representation,
                access = accessOf(publication, acquisition, unit, manifest),
                firstSpineIndex = firstSpineIndex,
            )
        }
    }

    /**
     * How [book] reads as rich text and its book if it can (docs/architecture/0010 section 3.11), read from the bodies the
     * content store holds (no archive is read; the manifest of a split book is the union of its units'), with the chapter plans
     * that cut it and its pictures, which a conversion claims and does not copy.
     */
    fun readingOf(book: LocalStoredEpubBook, cancellationCheckpoint: () -> Unit = {}): StoredEpubReading {
        val large = book.isLargerThanLegacy()
        val parts = partsOf(book, large)
        val documents = book.units.flatMap { it.representation.documents }
        val reading = EpubReadingBook(
            text = parts.text,
            language = book.units.firstNotNullOfOrNull { it.representation.packageGraph.packageMetadata?.language },
            fixedLayoutSpine = documents.map { it.rendition?.layout.equals("pre-paginated", ignoreCase = true) },
        )
        // A book larger than an EPUB was before stage S6 is read a document at a time into files of the import scratch directory
        // (docs/architecture/0011 stage S7); where there is none, or no room for them, it is read in its own layout.
        val analysis = if (large) analyzeLarge(book, reading, cancellationCheckpoint) else analyzeEpubForReading(reading, cancellationCheckpoint)
        var planned = false
        val plans = try {
            val spine = RichSpineInput(documents.map { it.href }, documents.map { it.linear })
            when (analysis) {
                is EpubReadingAnalysis.Readable -> planRichOutline(analysis.book, spine, navigationOf(book), cancellationCheckpoint)
                is EpubReadingAnalysis.ReadableLarge -> planRichOutline(analysis.book, spine, navigationOf(book), cancellationCheckpoint)
                is EpubReadingAnalysis.LayoutRequired -> null
            }.also { planned = true }
        } finally {
            if (!planned) (analysis as? EpubReadingAnalysis.ReadableLarge)?.book?.close()
        }
        return StoredEpubReading(analysis, plans, parts.pictures)
    }

    @Suppress("ReturnCount") // No room for the book's files, no analysis; else the analysis.
    private fun analyzeLarge(book: LocalStoredEpubBook, reading: EpubReadingBook, cancellationCheckpoint: () -> Unit): EpubReadingAnalysis {
        val directory = foundation.importScratch ?: return EpubReadingAnalysis.LayoutRequired(EpubLayoutRequirement.LARGE_BOOK)
        val sizeByHref = book.units.flatMap { it.representation.packageGraph.resources }.associate { it.href to it.resource.blob.byteSize }
        val needed = scratchBytesForMarkup(reading.text.spineHrefs.sumOf { sizeByHref[it] ?: 0L })
        val free = availableBytes(directory.path)
        if (free != null && free < needed + IMPORT_STORAGE_RESERVE_BYTES) return EpubReadingAnalysis.LayoutRequired(EpubLayoutRequirement.LARGE_BOOK)
        val session = directory.openSession()
        var analysis: EpubReadingAnalysis? = null
        try {
            analysis = analyzeEpubForReadingInParts(reading, session, cancellationCheckpoint, onClose = session::close)
        } finally {
            if (analysis !is EpubReadingAnalysis.ReadableLarge) session.close()
        }
        return analysis
    }

    /** The pictures of [book] the content store holds (what a conversion claims and does not copy), without reading the book as text. */
    fun picturesOf(book: LocalStoredEpubBook): RichPackagePictures = partsOf(book, book.isLargerThanLegacy()).pictures

    /** Whether [book] is larger than an EPUB was before docs/architecture/0011 stage S6: it is read as text a document at a time. */
    fun isLarge(book: LocalStoredEpubBook): Boolean = book.isLargerThanLegacy()

    /**
     * Why the large [book] cannot be read as rich text, as far as its stored record tells (docs/architecture/0011 stage S8), so a menu does
     * not offer what the reading would refuse: a fixed layout; a document over what the text reading takes
     * ([LARGE_RICH_DOCUMENT_BYTES]); no room on the device for the files the reading writes ([scratchBytesForMarkup]). Null when none of
     * them holds: the reading can still say no (a book mostly pictures, scripts), which only reading it tells.
     */
    @Suppress("ReturnCount") // One answer per reason.
    fun richBlockerOfLarge(book: LocalStoredEpubBook): EpubLayoutRequirement? {
        if (book.isFixedLayout) return EpubLayoutRequirement.FIXED_LAYOUT
        val resources = book.units.flatMap { it.representation.packageGraph.resources }.distinctBy { it.href }
        val spine = book.units.flatMapTo(HashSet()) { unit -> unit.representation.documents.map { it.href } }
        val markup = resources.filter { it.href in spine }
        if (markup.any { it.resource.blob.byteSize > LARGE_RICH_DOCUMENT_BYTES }) return EpubLayoutRequirement.TOO_LARGE
        val directory = foundation.importScratch ?: return EpubLayoutRequirement.LARGE_BOOK
        val needed = scratchBytesForMarkup(markup.sumOf { it.resource.blob.byteSize })
        val free = availableBytes(directory.path)
        return if (free != null && free < needed + IMPORT_STORAGE_RESERVE_BYTES) EpubLayoutRequirement.LARGE_BOOK else null
    }

    private fun LocalStoredEpubBook.isLargerThanLegacy(): Boolean {
        val graphs = units.map { it.representation.packageGraph }
        val resources = graphs.flatMap { it.resources }.distinctBy { it.href }
        if (graphs.any { it.archive.byteSize > legacyEpubBytes } || resources.any { it.resource.blob.byteSize > legacyEpubBytes } ||
            resources.sumOf { it.resource.blob.byteSize } > legacyEpubBytes * LEGACY_EPUB_EXPANDED_FACTOR
        ) {
            return true
        }
        // A spine document too large to hold beside the rest of the book makes it a book read in parts (EpubAcquisitionService.isLarge says the same).
        val spine = units.flatMapTo(HashSet()) { unit -> unit.representation.documents.map { it.href } }
        val markup = resources.filter { it.href in spine }
        return markup.any { it.resource.blob.byteSize > heldDocumentBytes } || markup.sumOf { it.resource.blob.byteSize } > heldMarkupTotalBytes
    }

    /** The navigation documents of the units of [book], each document's points in reading order. */
    private fun navigationOf(book: LocalStoredEpubBook): List<RichNavigationMap> {
        val points = LinkedHashMap<Pair<EpubPackageNavigationKind, String>, MutableList<RichNavigationPoint>>()
        book.units.forEach { unit ->
            unit.representation.packageGraph.navigation.forEach { document ->
                points.getOrPut(document.kind to document.documentHref) { ArrayList() } += document.points.map {
                    RichNavigationPoint(it.resolvedHref, it.fragment, it.label, it.level)
                }
            }
        }
        return points.map { (key, list) ->
            RichNavigationMap(if (key.first == EpubPackageNavigationKind.EPUB3_NAV) EpubNavigationKind.EPUB3_NAV else EpubNavigationKind.NCX, list)
        }
    }

    /** The package of [book] as the readings take it: the declared resources, the spine, and where the bytes of each resource are read. */
    private class StoredBookParts(val text: EpubTextBook, val pictures: RichPackagePictures)

    @Suppress("CyclomaticComplexMethod") // The package, the reads of a resource, the head of one; each is a lookup of the owner of the resource.
    private fun partsOf(book: LocalStoredEpubBook, large: Boolean): StoredBookParts {
        val owners = LinkedHashMap<String, Pair<EpubResource, LocalStoredEpubUnit>>()
        val declared = LinkedHashMap<String, EpubTextResource>()
        book.units.forEach { unit ->
            val graph = unit.representation.packageGraph
            graph.resources.forEach { resource -> if (resource.href !in owners) owners[resource.href] = resource to unit }
            // The OPF manifest where it is stored, else every resource of the package.
            if (graph.manifest.isEmpty()) {
                graph.resources.forEach { if (it.href !in declared) declared[it.href] = EpubTextResource(it.id, it.href, it.mediaType, it.properties) }
            } else {
                graph.manifest.forEach { item ->
                    if (item.resolvedHref !in declared) {
                        declared[item.resolvedHref] = EpubTextResource(item.manifestIdRef, item.resolvedHref, item.mediaType, item.properties)
                    }
                }
            }
        }
        val read = { href: String ->
            owners[href]?.let { (resource, unit) ->
                if (large) {
                    // A resource of a large book is read whole only when it is no larger than a document may be; a larger one is not read.
                    resource.resource.blob.takeIf { it.byteSize <= LARGE_RICH_DOCUMENT_BYTES }?.let { blob ->
                        operationGate.execute(unit.access, ContentOperation.DISPLAY) { foundation.blobStore.readWithin(blob, LARGE_RICH_DOCUMENT_BYTES) }
                    }
                } else {
                    operationGate.execute(unit.access, ContentOperation.DISPLAY) {
                        foundation.blobStore.readLocalBody(resource.resource.blob, readBounds.epubBytes, "EPUB resource")
                    }
                }
            }
        }
        // The first bytes of a resource of a large book (a picture's header, a stylesheet that may be too large): the blob is verified
        // as it is opened and read at an offset, so the picture is not held.
        val readHead = { href: String, maxBytes: Int ->
            owners[href]?.let { (resource, unit) ->
                operationGate.execute(unit.access, ContentOperation.DISPLAY) {
                    foundation.blobStore.openRandomAccess(resource.resource.blob)?.let { lease ->
                        try {
                            lease.readAt(0, minOf(lease.byteSize, maxBytes.toLong()).toInt())
                        } finally {
                            lease.close()
                        }
                    }
                }
            }
        }
        // A resource of a large book in slices, as it is read from the store (a document too large to hold is decoded as it comes).
        val readSlices = { href: String, accept: (ByteArray, Int, Int) -> Unit ->
            owners[href]?.let { (resource, unit) ->
                operationGate.execute(unit.access, ContentOperation.DISPLAY) {
                    foundation.blobStore.openRandomAccess(resource.resource.blob)?.let { lease ->
                        try {
                            var offset = 0L
                            while (offset < lease.byteSize) {
                                val slice = lease.readAt(offset, minOf(READ_SLICE_BYTES.toLong(), lease.byteSize - offset).toInt())
                                accept(slice, 0, slice.size)
                                offset += slice.size
                            }
                            true
                        } finally {
                            lease.close()
                        }
                    }
                }
            } ?: false
        }
        val documents = book.units.flatMap { it.representation.documents }
        val graphs = book.units.map { it.representation.packageGraph }
        val text = EpubTextBook(
            resources = declared.values.toList(),
            spineHrefs = documents.map { it.href },
            rightToLeft = documents.any { it.pageProgression == ImageProgression.RIGHT_TO_LEFT } ||
                graphs.any { graph -> graph.packageMetadata?.pageProgressionDirection.equals("rtl", ignoreCase = true) },
            // The package only: a fixed-layout document in a flowing book (a cover page) is told by fixedLayoutSpine.
            fixedLayout = graphs.any { graph -> graph.renditions.any { it.layout.equals("pre-paginated", ignoreCase = true) } },
            read = read,
        ).let { plain ->
            if (large) plain.withLargeStreamedReads(readHead, { href -> owners[href]?.first?.resource?.blob?.byteSize }, readSlices) else plain
        }
        return StoredBookParts(text, RichPackagePictures(owners.mapValues { it.value.first }, read))
    }

    /** The chapter split [key] was cut by; null for an unsplit title (and for a title that is not an EPUB). */
    fun planOf(key: PublicationKey): EpubSplitPlan? =
        foundation.publications.findOutline(key)?.acquisitions?.singleOrNull()
            ?.takeIf { it.origin == AcquisitionOrigin.LocalEpub }?.splitPlanJson
            ?.let { json -> runCatching { EpubSplitPlan.fromCanonicalJson(json) }.getOrNull() }

    /** What the outline of the local EPUB [key] says; null when it is not a local EPUB. */
    fun outlineOf(key: PublicationKey): LocalEpubOutlineInfo? =
        foundation.publications.findOutline(key)?.acquisitions?.singleOrNull()
            ?.takeIf { it.origin == AcquisitionOrigin.LocalEpub }
            ?.let { LocalEpubOutlineInfo(it.units.size, it.splitPlanJson != null) }

    private fun scopeOf(key: PublicationKey, acquisitionId: String, unit: PublicationUnit, manifest: ContentManifest) =
        ReadingScope(
            schemaVersion = ReadingScope.CURRENT_SCHEMA_VERSION,
            publicationId = key,
            acquisitionId = acquisitionId,
            unitId = unit.key,
            contentRevision = manifest.contentRevision,
        )

    private fun accessOf(publication: Publication, acquisition: Acquisition, unit: PublicationUnit, manifest: ContentManifest) =
        ContentAccessRequest(
            grantReference = acquisition.rightsGrantRef,
            scope = RightsScope(
                publicationId = publication.key,
                acquisitionId = acquisition.id,
                unitId = unit.key,
                manifestId = manifest.manifestId,
                contentRevision = manifest.contentRevision,
            ),
        )
}

/** The size of the slices a document of a large stored book is read in. */
private const val READ_SLICE_BYTES: Int = 64 * 1024
