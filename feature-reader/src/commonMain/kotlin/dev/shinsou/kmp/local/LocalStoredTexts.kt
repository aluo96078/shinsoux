package dev.shinsou.kmp.local

import dev.shinsou.kmp.annotation.ContentAnnotationStore
import dev.shinsou.kmp.content.ContentFoundationRuntime
import dev.shinsou.kmp.content.access.ContentOperationGate
import dev.shinsou.kmp.contract.InsufficientStorageException
import dev.shinsou.kmp.contract.requireStorageForImport
import dev.shinsou.kmp.files.availableBytes
import dev.shinsou.kmp.content.acquisition.SourceTextEncoding
import dev.shinsou.kmp.content.acquisition.StreamedCanonicalTextWriter
import dev.shinsou.kmp.content.acquisition.TextSplitPlan
import dev.shinsou.kmp.content.acquisition.isLargeTextPlanVersion
import dev.shinsou.kmp.domain.content.ContentManifest
import dev.shinsou.kmp.domain.content.ContentRepresentation
import dev.shinsou.kmp.domain.model.Acquisition
import dev.shinsou.kmp.domain.model.AcquisitionOrigin
import dev.shinsou.kmp.domain.model.Publication
import dev.shinsou.kmp.domain.model.PublicationKey
import dev.shinsou.kmp.domain.model.PublicationUnit
import dev.shinsou.kmp.domain.model.ReadingScope
import dev.shinsou.kmp.rights.ContentAccessRequest
import dev.shinsou.kmp.rights.ContentOperation
import dev.shinsou.kmp.rights.RightsScope

/**
 * The local TXT titles of the content store, read back whole for a new cut
 * ([LocalTextResplitter], docs/architecture/0009 section 3.6).
 */
internal class LocalStoredTexts(
    private val foundation: ContentFoundationRuntime,
    private val operationGate: ContentOperationGate,
    private val readBounds: LocalReadBounds = LocalReadBounds(),
) {
    /** The annotation store of the content foundation. */
    val annotations: ContentAnnotationStore get() = foundation.annotations

    /**
     * The text of the stored local TXT [key], read back from its units; null when [key] is not a
     * local TXT. For a split title the unit texts are joined in reading order and checked against
     * the stored plan (every unit starts where its chapter does in the plan): a title that does
     * not check out throws [LocalContentUnavailableException].
     */
    fun read(key: PublicationKey, cancellationCheckpoint: () -> Unit = {}): LocalStoredText? {
        // A text imported as one too large to hold is streamed into a scratch file, a unit at a time; any other is joined in memory.
        val outline = foundation.publications.findOutline(key)
        val acquisition = outline?.acquisitions?.singleOrNull()?.takeIf { it.origin == AcquisitionOrigin.LocalText }
        val outlineUnits = acquisition?.orderedUnits().orEmpty()
        return when {
            outline == null || acquisition == null || outlineUnits.isEmpty() -> null
            isLargePlan(acquisition) -> readStreamed(outline, acquisition, outlineUnits, cancellationCheckpoint)
            else -> readInMemory(key, cancellationCheckpoint)
        }
    }

    /**
     * [read] for a caller that works on the text as a string (the upgrade of a text to its EPUB's rich text and the change back:
     * the texts of EPUBs, which are not large until docs/architecture/0011 stages S6 and S7): null for a text too large to hold.
     */
    fun readInMemory(key: PublicationKey, cancellationCheckpoint: () -> Unit = {}): LocalStoredText? {
        if (isLargeText(key)) return null
        val publication = foundation.publications.find(key)
        val acquisition = publication?.acquisitions?.singleOrNull()?.takeIf { it.origin == AcquisitionOrigin.LocalText }
        val units = acquisition?.orderedUnits().orEmpty()
        return if (publication == null || acquisition == null || units.isEmpty()) {
            null
        } else {
            assemble(publication, acquisition, units, cancellationCheckpoint)
        }
    }

    private fun isLargePlan(acquisition: Acquisition): Boolean =
        acquisition.splitPlanJson?.let { json -> runCatching { TextSplitPlan.fromCanonicalJson(json) }.getOrNull() }
            ?.let { plan -> isLargeTextPlanVersion(plan.detectorVersion) } == true

    /**
     * The text of a book too large to hold: its units' bodies streamed in order into a scratch file ([StreamedCanonicalTextWriter],
     * one unit's manifest and one chunk in memory at a time) and checked against the stored plan as [assemble] does. The caller
     * closes the result, which deletes the file. Throws [LocalContentUnavailableException] when the book cannot be read or there is
     * no room for it.
     */
    private fun readStreamed(
        outline: Publication,
        acquisition: Acquisition,
        outlineUnits: List<PublicationUnit>,
        cancellationCheckpoint: () -> Unit,
    ): LocalStoredText {
        val plan = acquisition.splitPlanJson?.let { json ->
            runCatching { TextSplitPlan.fromCanonicalJson(json) }.getOrElse { unavailable("The stored chapter split is not readable.") }
        }
        val directory = foundation.importScratch ?: unavailable("This book is too large to read again on this device: it has no room for it.")
        val pending = outlineUnits.map { outlineUnit ->
            cancellationCheckpoint()
            val unit = foundation.publications.readUnit(outline, outlineUnit.key) ?: unavailable("The typed local content has no readable manifest.")
            val manifest = unit.latestManifest ?: unavailable("The typed local content has no readable manifest.")
            val representation = manifest.representations.singleOrNull() as? ContentRepresentation.PlainText
                ?: unavailable("The typed local content is not text.")
            StoredUnitPart(unit, manifest, representation)
        }
        // The scratch file is UTF-16 beside the chapters a new cut writes, the canonical UTF-8 of the text.
        val characters = pending.sumOf { it.representation.canonicalUtf16Length.toLong() }
        val bytes = pending.sumOf { it.representation.resource.blob.byteSize }
        try {
            requireStorageForImport(outline.title, largeTextDiskBytes(characters, bytes), availableBytes(directory.path))
        } catch (full: InsufficientStorageException) {
            throw LocalContentUnavailableException(full.message ?: "There is not enough room to read this book again.")
                .also { it.addSuppressed(full) }
        }
        val session = directory.openSession()
        var done = false
        val writer = StreamedCanonicalTextWriter(session, cancellationCheckpoint)
        try {
            var start = 0
            val parts = pending.map { part ->
                val length = streamUnit(outline, acquisition, part, writer)
                LocalStoredTextUnit(
                    chapterUrl = TypedLocalChapterReference(outline.key, acquisition.id, part.unit.key).encode(),
                    unitKey = part.unit.key,
                    scope = scopeOf(outline.key, acquisition.id, part.unit, part.manifest),
                    startUtf16 = start,
                    endUtf16 = start + length,
                    representation = part.representation,
                ).also { start += length }
            }
            requireUnitsMatchPlan(plan, parts.map { it.endUtf16 - it.startUtf16 })
            val streamed = writer.finish()
            done = true
            return LocalStoredText(
                publicationKey = outline.key,
                title = outline.title,
                text = streamed.text,
                sourceEncoding = SourceTextEncoding.entries.firstOrNull { it.canonicalName == pending.first().representation.sourceEncoding }
                    ?: SourceTextEncoding.UTF_8,
                units = parts,
                plan = plan,
                streamedSha256Hex = streamed.sha256Hex,
                release = {
                    streamed.close()
                    session.close()
                },
            )
        } finally {
            if (!done) {
                writer.abort()
                session.close()
            }
        }
    }

    private class StoredUnitPart(
        val unit: PublicationUnit,
        val manifest: ContentManifest,
        val representation: ContentRepresentation.PlainText,
    )

    /** One unit's body streamed onto [writer] under the rights of the unit; its length in characters, checked against its manifest. */
    private fun streamUnit(
        publication: Publication,
        acquisition: Acquisition,
        part: StoredUnitPart,
        writer: StreamedCanonicalTextWriter,
    ): Int {
        val blob = part.representation.resource.blob
        val length = operationGate.execute(accessOf(publication, acquisition, part.unit, part.manifest), ContentOperation.DISPLAY) {
            val lease = foundation.blobStore.openRead(blob) ?: unavailable("The local text body is missing or corrupt.")
            try {
                writer.append { maxBytes -> lease.readChunk(maxBytes) }
            } catch (invalid: IllegalArgumentException) {
                throw LocalContentUnavailableException("The local text body is not canonical UTF-8.").also { it.addSuppressed(invalid) }
            } finally {
                lease.close()
            }
        }
        if (length != part.representation.canonicalUtf16Length) unavailable("The local text body length does not match its manifest.")
        return length
    }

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

    private fun assemble(
        publication: Publication,
        acquisition: Acquisition,
        units: List<PublicationUnit>,
        cancellationCheckpoint: () -> Unit,
    ): LocalStoredText {
        val plan = acquisition.splitPlanJson?.let { json ->
            runCatching { TextSplitPlan.fromCanonicalJson(json) }
                .getOrElse { unavailable("The stored chapter split is not readable.") }
        }
        val text = StringBuilder()
        var encoding: String? = null
        val parts = units.map { unit ->
            cancellationCheckpoint()
            val manifest = unit.latestManifest ?: unavailable("The typed local content has no readable manifest.")
            val representation = manifest.representations.singleOrNull() as? ContentRepresentation.PlainText
                ?: unavailable("The typed local content is not text.")
            val start = text.length
            text.append(readUnitText(publication, acquisition, unit, manifest, representation))
            // Texts too large to join are streamed instead (read); a plan that does not say so still cannot hold more than a text did.
            if (text.length > readBounds.textUnitBytes) unavailable("This text is too large to be read again in memory.")
            encoding = encoding ?: representation.sourceEncoding
            LocalStoredTextUnit(
                chapterUrl = TypedLocalChapterReference(publication.key, acquisition.id, unit.key).encode(),
                unitKey = unit.key,
                scope = scopeOf(publication.key, acquisition.id, unit, manifest),
                startUtf16 = start,
                endUtf16 = text.length,
                representation = representation,
            )
        }
        // The joined units are the text the plan was made for: every unit starts where its chapter does.
        requireUnitsMatchPlan(plan, parts.map { it.endUtf16 - it.startUtf16 })
        return LocalStoredText(
            publicationKey = publication.key,
            title = publication.title,
            text = text.toString(),
            sourceEncoding = SourceTextEncoding.entries.firstOrNull { it.canonicalName == encoding } ?: SourceTextEncoding.UTF_8,
            units = parts,
            plan = plan,
        )
    }

    private fun scopeOf(key: PublicationKey, acquisitionId: String, unit: PublicationUnit, manifest: ContentManifest) = ReadingScope(
        schemaVersion = ReadingScope.CURRENT_SCHEMA_VERSION,
        publicationId = key,
        acquisitionId = acquisitionId,
        unitId = unit.key,
        contentRevision = manifest.contentRevision,
    )

    private fun readUnitText(
        publication: Publication,
        acquisition: Acquisition,
        unit: PublicationUnit,
        manifest: ContentManifest,
        representation: ContentRepresentation.PlainText,
    ): String {
        val access = accessOf(publication, acquisition, unit, manifest)
        val bytes = operationGate.execute(access, ContentOperation.DISPLAY) {
            foundation.blobStore.readLocalBody(representation.resource.blob, readBounds.textUnitBytes, "text chapter")
                ?: unavailable("The local text body is missing or corrupt.")
        }
        val chapterText = runCatching { bytes.decodeToString(throwOnInvalidSequence = true) }
            .getOrElse { unavailable("The local text body is not canonical UTF-8.") }
        if (chapterText.length != representation.canonicalUtf16Length) {
            unavailable("The local text body length does not match its manifest.")
        }
        return chapterText
    }

    /** The reading scope and text representation of the unit [chapterUrl] names; null when it is not a stored text. */
    fun unitOf(chapterUrl: String): Pair<ReadingScope, ContentRepresentation.PlainText>? {
        val read = TypedLocalChapterReference.parse(chapterUrl)?.let { foundation.publications.findUnit(it.unitKey) }
        val manifest = read?.unit?.latestManifest
        val representation = manifest?.representations?.singleOrNull() as? ContentRepresentation.PlainText
        return if (read == null || manifest == null || representation == null) {
            null
        } else {
            scopeOf(read.outline.key, read.acquisition.id, read.unit, manifest) to representation
        }
    }

    /**
     * What the outline of the local TXT [key] says (its chapter count and the detector of its
     * plan), without reading a body; null when [key] is not a local TXT.
     */
    fun outlineOf(key: PublicationKey): LocalTextOutlineInfo? {
        val acquisition = foundation.publications.findOutline(key)?.acquisitions?.singleOrNull()
            ?.takeIf { it.origin == AcquisitionOrigin.LocalText }
        val plan = acquisition?.splitPlanJson?.let { json -> runCatching { TextSplitPlan.fromCanonicalJson(json) }.getOrNull() }
        return acquisition?.let { LocalTextOutlineInfo(it.units.size, plan?.detectorVersion, plan?.userAdjusted ?: false, plan?.source) }
    }

    /**
     * Whether the local TXT [key] is a rich text of an EPUB (docs/architecture/0010) by what it holds: some unit has a layout (a
     * chapter whose layout was left out, being too large or not fitting, is plain text of a rich book, so the first unit alone does
     * not tell). Reads the units' manifests up to the first with a layout. [LocalTypedContentController.isRichText] adds the
     * identity of the title, which tells a book none of whose chapters kept a layout.
     */
    fun hasRichUnit(key: PublicationKey): Boolean {
        // A rich text of a book too large to hold has a layout in nearly every chapter: the first of them tell (reading every manifest
        // of thousands would cost a book's worth of metadata); a plain large text has none, and costs as many reads as it is asked.
        val units = unitsOfLocalText(key).let { if (isLargeText(key)) it.take(LARGE_BOOK_RICH_PROBE_UNITS) else it }
        return units.any { unit ->
            val manifest = foundation.publications.findUnit(unit.key)?.unit?.latestManifest
            (manifest?.representations?.singleOrNull() as? ContentRepresentation.PlainText)?.rich != null
        }
    }

    private fun unitsOfLocalText(key: PublicationKey): List<PublicationUnit> =
        foundation.publications.findOutline(key)?.acquisitions?.singleOrNull()
            ?.takeIf { it.origin == AcquisitionOrigin.LocalText }?.orderedUnits().orEmpty()

    /** Whether the local TXT [key] was imported as a text too large to hold: its plan records the large-text rules. Reads the outline only. */
    fun isLargeText(key: PublicationKey): Boolean =
        splitPlanJsonOf(key)?.let { json -> runCatching { TextSplitPlan.fromCanonicalJson(json) }.getOrNull() }
            ?.let { plan -> isLargeTextPlanVersion(plan.detectorVersion) } == true

    /** The stored plan of the local TXT [key], as the outline holds it; null without one. */
    fun splitPlanJsonOf(key: PublicationKey): String? =
        foundation.publications.findOutline(key)?.acquisitions?.singleOrNull()
            ?.takeIf { it.origin == AcquisitionOrigin.LocalText }?.splitPlanJson
}

/** How many chapters of a text too large to hold are looked at to tell whether it is a rich text: it is one when any of them has a layout. */
private const val LARGE_BOOK_RICH_PROBE_UNITS: Int = 8
