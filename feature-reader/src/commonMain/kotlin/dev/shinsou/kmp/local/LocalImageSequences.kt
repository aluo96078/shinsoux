package dev.shinsou.kmp.local

import dev.shinsou.kmp.content.acquisition.ImageSequenceAcquisitionRequest
import dev.shinsou.kmp.content.acquisition.ImageSequenceAcquisitionService
import dev.shinsou.kmp.content.acquisition.LocalAcquisitionTarget
import dev.shinsou.kmp.content.acquisition.LocalContentFormat
import dev.shinsou.kmp.content.acquisition.LocalAcquisitionIdentityDeriver
import dev.shinsou.kmp.content.acquisition.LocalImagePageSource
import dev.shinsou.kmp.domain.content.ContentRepresentation
import dev.shinsou.kmp.domain.content.ImagePage
import dev.shinsou.kmp.domain.model.LocalPackageKind
import dev.shinsou.kmp.domain.model.Publication
import dev.shinsou.kmp.logging.Log
import dev.shinsou.kmp.domain.model.PublicationKey
import dev.shinsou.kmp.rights.ContentAccessRequest
import dev.shinsou.kmp.rights.ContentOperation
import dev.shinsou.kmp.rights.RightsOperationContext

/*
 * The import of the pages of an image title (a comic: its pictures, or an archive of them), and which title an archive is when the library holds it
 * (docs/reports/0013 sections 9.E and 9.G): part of [LocalTypedContentController], kept apart so that the class stays a size that can be read.
 */

/** [LocalTypedContentController.prepare] for the pages of an image title. */
@Suppress("LongParameterList") // What an import of pages knows about them and where they come from; all but the first three have a default.
internal fun LocalTypedContentController.prepareImageSequence(
    title: String,
    pages: List<LocalImagePageSource>,
    packageKind: LocalPackageKind,
    syncContentBodies: Boolean = false,
    cancellationCheckpoint: () -> Unit = {},
    /** How an earlier version named and ordered these pages (an archive's pages, [ArchivePages.legacyPages]); see [resolveImageTitle] for when a title it made is this one. */
    legacyPages: List<LocalLegacyPage>? = null,
    /** The raw bytes of the name of each of [pages] in the archive ([ArchivePages.rawNames]): what the archive is whatever code page its names were read in. */
    rawNames: List<ByteArray>? = null,
    /** The other ways the names of the archive read ([ArchivePages.alternativeNamings]); asked only when a title of the archive lost its body. */
    alternativeNamings: () -> List<List<LocalLegacyPage>> = { emptyList() },
): PreparedTypedImport {
    cancellationCheckpoint()
    require(pages.isNotEmpty()) { "Local image sequence is empty" }
    require(rawNames == null || rawNames.size == pages.size) { "An archive's raw names are one for each page" }
    val fallbackTitle = title.trim().ifBlank { "Local Manga" }.take(MAX_LOCAL_TITLE_CHARS)
    // Each page is read through once, for its checksum; every identity (the current names, the earlier ones, the raw ones) is made of the same checksums.
    val identity = ImageSequenceIdentity(packageKind, pages, pages.map { page -> cancellationCheckpoint().let { page.sha256Hex(cancellationCheckpoint) } }, cancellationCheckpoint)
    val rawSource = rawNames?.let(identity::rawSourceId)
    val resolved = when (val choice = resolveImageTitle(ImageTitleQuery(identity, pages, rawSource, legacyPages, alternativeNamings))) {
        is ImageTitleChoice.Existing -> return alreadyCommitted(choice.title, syncContentBodies)
        is ImageTitleChoice.Stage -> choice
    }
    // The evidence is written for an archive whose names do not say what it is (not UTF-8, or holding a replacement character), and for one that is
    // told apart from another by it (its key is not the key of its names, or an earlier version's title may be the same).
    val evidence = rawSource.takeIf { resolved.recordEvidence || needsSourceKey(rawSource, legacyPages, pages) }
    val stagedPages = resolved.order?.let { order -> order.map { pages[it.pageIndex].withLogicalName(it.logicalName) } } ?: pages
    val publicationKey = resolved.key
    val stableImportId = resolved.stableImportId
    val acquiredAt = nowEpochMillis()
    val target = LocalAcquisitionTarget(
        publicationKey = publicationKey,
        publicationTitle = fallbackTitle,
        stableImportId = stableImportId,
        unitTitle = fallbackTitle,
        contentRevision = 0,
        acquiredAtEpochMillis = acquiredAt,
    )
    val grant = rights.stagingGrant(target, LocalContentFormat.IMAGE_SEQUENCE)
    val importAccess = ContentAccessRequest(grant.grantId, rights.stagingScope(target, LocalContentFormat.IMAGE_SEQUENCE))
    val acquired = try {
        cancellationCheckpoint()
        ImageSequenceAcquisitionService(
            blobStore = foundation.blobStore,
            authorizeOfflineStore = { byteCount ->
                operationGate.requireAllowed(
                    importAccess.copy(context = RightsOperationContext(offlineBytes = byteCount)),
                    ContentOperation.OFFLINE_STORE,
                )
            },
            cancellationCheckpoint = cancellationCheckpoint,
        ).acquire(
            ImageSequenceAcquisitionRequest(
                target = target,
                pages = stagedPages,
                packageKind = packageKind,
                // A title refilled keeps what it was written with.
                sourceEvidence = if (resolved.held != null) resolved.held.acquisitions.singleOrNull()?.sourceEvidence else evidence,
            ),
        ).also { staged -> releasingOnFailure(staged, cancellationCheckpoint) }
    } catch (@Suppress("TooGenericExceptionCaught") failure: Throwable) { // Whatever ends the staging ends the provisional grant; it is thrown again.
        rights.revokeProvisional(grant)
        throw failure
    }
    return preparedCommit(acquired, grant, fallbackTitle, syncContentBodies).also { prepared ->
        prepared.possibleDuplicateOf = resolved.possibleDuplicateOf
        resolved.possibleDuplicateOf?.let { earlier -> Log.info("Local") { "A comic archive may be a second copy of the title an earlier version made of it (${earlier.value})" } }
    }
}

/**
 * Whether the archive is told apart from another by what it is made of, not by how its names read: its names do not say what it is (an earlier version read
 * them another way, or one holds a replacement character), so the names of another archive (another code page, a real replacement character) read the same.
 * Such an archive is always under the key of its source ([ImageSequenceIdentity.importIdBySource]), from its first import, whatever the library holds; any
 * other archive (UTF-8 or ASCII names) is under the key of its names, as it has always been. So a key never depends on which archive was imported first.
 */
private fun needsSourceKey(rawSource: String?, legacyPages: List<LocalLegacyPage>?, pages: List<LocalImagePageSource>): Boolean =
    rawSource != null && (legacyPages != null || pages.any { page -> '\uFFFD' in page.logicalName })

/** What [resolveImageTitle] knows of the archive: its [identity] and [pages], its [rawSource] and what an earlier version made of its names. */
private class ImageTitleQuery(
    val identity: ImageSequenceIdentity,
    val pages: List<LocalImagePageSource>,
    val rawSource: String?,
    val legacyPages: List<LocalLegacyPage>?,
    val alternativeNamings: () -> List<List<LocalLegacyPage>>,
) {
    val needsSourceKey: Boolean get() = needsSourceKey(rawSource, legacyPages, pages)
    val currentOrder: List<LocalLegacyPage> by lazy { pages.indices.map { index -> LocalLegacyPage(index, pages[index].logicalName) } }
}

/** What a stored title says of the archive that is imported. */
private enum class SourceVerdict {
    /** It is this archive (its evidence is the archive's, or it has none and could only have been made of an archive that reads as this one does). */
    SAME,

    /** It is another archive that names its pages alike. */
    OTHER,

    /** It was made by an earlier version, which kept no evidence, of an archive whose names it read one way: this one may be that archive, or not. */
    UNVERIFIED,
}

/**
 * Which title an archive's pages are, when the library holds it (docs/reports/0013 section 9.G). A title is the archive's only when its source evidence
 * says so, whatever key it is under: the title of the names it is read by now ([ImageSequenceIdentity.importId]), the titles that hold the archive's source
 * evidence ([ImageSequenceIdentity.rawSourceId]: the raw names and the page checksums, whatever code page the names were read in, so a retry with another
 * filename encoding is the same book; found through the index of evidence), the title an earlier version made of it ([legacyPages]: it read every name as UTF-8).
 *
 * - A title that carries evidence is this archive's when its evidence is the archive's, and is another archive's when it is not. One that carries none
 *   was made of an archive that reads as an earlier version read it, so it is a title under the key of the names only when the archive's names read the same way
 *   ([legacyPages] is null); and a title of an earlier version under its own key of names with replacement characters is [SourceVerdict.UNVERIFIED]: the archive of
 *   another code page and one whose names hold a real replacement character make the same key, and nothing the earlier version kept tells them apart.
 * - A title that is the archive's and is readable is the one. One that lost its body is refilled by the naming that reproduces it ([refillPlan]); a title that
 *   cannot be reproduced is left as it is.
 * - An [SourceVerdict.UNVERIFIED] title is not merged silently: a readable one is not the archive's title, a new one is made (and records the title it may be a copy
 *   of, [PreparedTypedImport.possibleDuplicateOf]); one that lost its body is refilled, because the pages it is refilled with are, byte for byte and name for name,
 *   the ones it held.
 * - A new title is under the key of the archive's names, except an archive whose names do not say what it is ([needsSourceKey]): that one is under the key of its
 *   source, which depends on nothing the library holds; and when the key of the names is held by another archive, the key of the source too.
 */
private fun LocalTypedContentController.resolveImageTitle(query: ImageTitleQuery): ImageTitleChoice {
    val identity = query.identity
    val currentId = identity.importId()
    val current = foundation.publications.find(publicationKeyFor(currentId))
    val legacy = query.legacyPages?.let(identity::importId)?.let { publicationKeyFor(it) }?.let { foundation.publications.find(it) }
    val legacyVerdict = legacy?.let { title -> verdictOf(title, query, underLegacyKey = true) }
    // The titles of the archive, in the order they are looked for in; a title is once.
    val sameTitles = buildList {
        if (current != null && verdictOf(current, query, underLegacyKey = false) == SourceVerdict.SAME) add(current)
        query.rawSource?.let { source -> addAll(foundation.publications.findBySourceEvidence(source)) }
        if (legacy != null && legacyVerdict == SourceVerdict.SAME) add(legacy)
    }.distinctBy { title -> title.key }
    val unverified = legacy?.takeIf { legacyVerdict == SourceVerdict.UNVERIFIED }
    return sameTitles.firstOrNull { title -> !findUnreadable(title) }?.let { readable -> ImageTitleChoice.Existing(readable) }
        ?: (sameTitles + listOfNotNull(unverified?.takeIf(::findUnreadable))).firstNotNullOfOrNull { title -> refillPlan(title, query) }?.let { plan ->
            ImageTitleChoice.Stage(plan.title.key, plan.stableImportId, order = plan.order, held = plan.title)
        }
        ?: newTitle(query, currentId, taken = current != null, duplicateOf = unverified?.key)
}

/** The title that is made of the archive when the library holds none of it ([taken]: another archive holds the key of its names). */
private fun LocalTypedContentController.newTitle(query: ImageTitleQuery, currentId: String, taken: Boolean, duplicateOf: PublicationKey?): ImageTitleChoice.Stage {
    val source = query.rawSource
    return if (source != null && (taken || query.needsSourceKey)) {
        // The archive's names do not say what it is, or the key of its names is another archive's: it is told apart by its source.
        val sourceId = query.identity.importIdBySource(source)
        ImageTitleChoice.Stage(publicationKeyFor(sourceId), sourceId, recordEvidence = true, possibleDuplicateOf = duplicateOf)
    } else {
        ImageTitleChoice.Stage(publicationKeyFor(currentId), currentId, recordEvidence = duplicateOf != null, possibleDuplicateOf = duplicateOf)
    }
}

/** What [title], which the library holds, is of the archive of [query]; see [resolveImageTitle]. */
private fun verdictOf(title: Publication, query: ImageTitleQuery, underLegacyKey: Boolean): SourceVerdict {
    val evidence = title.acquisitions.singleOrNull()?.sourceEvidence
    return when {
        query.rawSource == null -> SourceVerdict.SAME
        evidence != null -> if (evidence == query.rawSource) SourceVerdict.SAME else SourceVerdict.OTHER
        underLegacyKey -> SourceVerdict.UNVERIFIED
        query.legacyPages == null -> SourceVerdict.SAME
        else -> SourceVerdict.OTHER
    }
}

/** How [title], which lost its body, is staged again: under [stableImportId], its pages named and ordered as [order] says. */
private class RefillPlan(val title: Publication, val stableImportId: String, val order: List<LocalLegacyPage>)

/**
 * The staging that reproduces [title]: a naming of the archive's pages (the one it is read by, the one an earlier version read it by, any of the filename
 * encodings a user can choose) and an import id such that every page of the title's stored manifest has the resource id, checksum and size the staged page would
 * have. A body is restored only to the very manifests it was made of, so a title is refilled only by a staging that is verified to be it; null when none is.
 */
private fun LocalTypedContentController.refillPlan(title: Publication, query: ImageTitleQuery): RefillPlan? {
    val manifest = title.acquisitions.singleOrNull()?.units?.singleOrNull()?.latestManifest?.representations?.singleOrNull()
    val stored = (manifest as? ContentRepresentation.ImageSequence)?.pages?.takeIf { it.size == query.pages.size } ?: return null
    val identity = query.identity
    val namings = (listOf(query.currentOrder) + listOfNotNull(query.legacyPages) + query.alternativeNamings())
        .filter { naming -> naming.size == query.pages.size }
        .distinctBy { naming -> naming.map { it.pageIndex to it.logicalName } }
    val sourceId = query.rawSource?.let(identity::importIdBySource)
    return namings.firstNotNullOfOrNull { naming ->
        listOfNotNull(identity.importId(naming), sourceId).distinct().filter { id -> publicationKeyFor(id) == title.key }
            .firstOrNull { id -> reproduces(stored, naming, id, title.key, query) }
            ?.let { id -> RefillPlan(title, id, naming) }
    }
}

/** Whether staging the pages as [naming] under [stableImportId] gives every one of the [stored] pages of the title [key] its resource id, checksum and size. */
private fun reproduces(stored: List<ImagePage>, naming: List<LocalLegacyPage>, stableImportId: String, key: PublicationKey, query: ImageTitleQuery): Boolean {
    val target = LocalAcquisitionTarget(publicationKey = key, publicationTitle = "-", stableImportId = stableImportId)
    val deriver = LocalAcquisitionIdentityDeriver()
    return naming.indices.all { position ->
        val page = naming[position]
        val have = stored[position].resource
        have.id == deriver.resourceId(target, LocalContentFormat.IMAGE_SEQUENCE, page.logicalName) &&
            have.blob.plaintextDigest == query.identity.checksumOf(page.pageIndex) &&
            have.blob.byteSize == query.pages[page.pageIndex].byteSize.toLong()
    }
}

/** True when [publication] is a local title left without the body of one of its units. */
private fun LocalTypedContentController.findUnreadable(publication: Publication): Boolean = reusablePublication(publication.key) == null

/**
 * The title [LocalTypedContentController.prepareImageSequence] imports an archive's pages as: [Existing] when it is in the store with its body, else a
 * [Stage] of the [Stage.key] and [Stage.stableImportId] ([Stage.order]: the naming of the pages, for a title that is refilled by one that is not the current
 * one), with the [Stage.held] title that is without its body, if any. [Stage.recordEvidence]: the archive's source evidence is written to a new title;
 * [Stage.possibleDuplicateOf]: the title of an earlier version that this one may be a second copy of.
 */
private sealed interface ImageTitleChoice {
    class Existing(val title: Publication) : ImageTitleChoice

    class Stage(
        val key: PublicationKey,
        val stableImportId: String,
        val order: List<LocalLegacyPage>? = null,
        val held: Publication? = null,
        val recordEvidence: Boolean = false,
        val possibleDuplicateOf: PublicationKey? = null,
    ) : ImageTitleChoice
}
