package dev.shinsou.kmp.local

import dev.shinsou.kmp.content.acquisition.ContentAcquisitionResult
import dev.shinsou.kmp.content.acquisition.EpubAcquisitionService
import dev.shinsou.kmp.content.acquisition.EpubArchiveExtractor
import dev.shinsou.kmp.content.acquisition.LargeRichBook
import dev.shinsou.kmp.content.acquisition.LargeTextAcquisitionMetadata
import dev.shinsou.kmp.content.acquisition.LocalAcquisitionTarget
import dev.shinsou.kmp.content.acquisition.LocalContentFormat
import dev.shinsou.kmp.content.acquisition.RichBook
import dev.shinsou.kmp.content.acquisition.RichPackagePictures
import dev.shinsou.kmp.content.acquisition.TextAcquisitionMetadata
import dev.shinsou.kmp.content.acquisition.TextSplitPlan
import dev.shinsou.kmp.content.acquisition.TextSplitTooLargeException
import dev.shinsou.kmp.content.acquisition.enforcingLargeTextRules
import dev.shinsou.kmp.content.acquisition.epubRichBaseImportId
import dev.shinsou.kmp.domain.model.PublicationKey
import dev.shinsou.kmp.logging.Log
import dev.shinsou.kmp.rights.ContentAccessRequest
import dev.shinsou.kmp.contract.LocalWorkPhase
import dev.shinsou.kmp.contract.LocalWorkUnit
import dev.shinsou.kmp.rights.ContentOperation
import dev.shinsou.kmp.domain.model.RightsGrantRef
import dev.shinsou.kmp.rights.RightsOperationContext

/**
 * Stages the rich text of the EPUB [source] cut by [plan] (docs/architecture/0010 sections 3.4 and 3.9), under the import id of the
 * file ([epubRichBaseImportId]) and the plan: the same file cut the same way is the same title on every device, and importing it
 * again finds that title. Its text and layouts are published, its pictures are claimed (they are the blobs of the EPUB version of the
 * file when the store holds it, or published once from the archive). A plan of one chapter is one unit. A book too large to hold
 * (docs/architecture/0011 stage S7) is cut by the large-text rules, carries its plan in its id and is published a chapter at a time.
 * Throws [TextSplitTooLargeException] when the chapters do not fit the store.
 */
internal fun LocalTypedContentController.stageRichBook(
    source: RichEpubSource,
    plan: TextSplitPlan,
    syncContentBodies: Boolean,
    cancellationCheckpoint: () -> Unit,
): PreparedTypedImport {
    cancellationCheckpoint()
    val cut = checkedRichPlan(source, plan, cancellationCheckpoint)
    val base = epubRichBaseImportId(source.digest)
    val large = source.book.isLarge
    val stableImportId = if (large) cut.largeImportId(base) else cut.splitImportId(base)
    val publicationKey = publicationKeyFor(stableImportId)
    keptRichTitle(publicationKey, large, syncContentBodies)?.let { return it }
    val fallbackTitle = source.title.take(MAX_LOCAL_TITLE_CHARS)
    val target = LocalAcquisitionTarget(
        publicationKey = publicationKey,
        publicationTitle = fallbackTitle,
        stableImportId = stableImportId,
        unitTitle = fallbackTitle,
        contentRevision = 0,
        acquiredAtEpochMillis = nowEpochMillis(),
    )
    val grant = rights.stagingGrant(target, LocalContentFormat.PLAIN_TEXT)
    var staged = false
    val acquired: ContentAcquisitionResult<*> = try {
        publishRichChapters(source, cut, target, grant.grantId, cancellationCheckpoint).also { staged = true }
    } finally {
        if (!staged) rights.revokeProvisional(grant)
    }
    logLayoutLosses(acquired)
    return preparedCommit(acquired, grant, fallbackTitle, syncContentBodies, CommitNotes(bookLayoutDegraded = source.book.degradations.isNotEmpty()))
}

/** [plan] checked against the text of [source]; for a book too large to hold, with its long chapters cut ([enforcingLargeTextRules]). */
private fun checkedRichPlan(source: RichEpubSource, plan: TextSplitPlan, cancellationCheckpoint: () -> Unit): TextSplitPlan =
    try {
        plan.validateAgainst(source.book.text, cancellationCheckpoint = cancellationCheckpoint)
        if (source.book.isLarge) plan.enforcingLargeTextRules(source.book.text, cancellationCheckpoint) else plan
    } catch (tooLarge: TextSplitTooLargeException) {
        throw tooLarge
    } catch (invalid: IllegalArgumentException) {
        throw LocalContentImportException("The chapter split is not valid for this book.", invalid)
    }

/** The prepared import of the title [key] when the store holds it with its bodies already (a large title is looked at a unit at a time). */
private fun LocalTypedContentController.keptRichTitle(key: PublicationKey, large: Boolean, syncContentBodies: Boolean): PreparedTypedImport? =
    if (large) {
        committedTitle(key)?.let { alreadyCommitted(it, syncContentBodies, emptyList()) }
    } else {
        reusablePublication(key)?.let { existing -> alreadyCommitted(existing, syncContentBodies) }
    }

/** Publishes the chapters of [plan] under the grant [grantId]: held whole, in one go; too large to hold, a chapter at a time. */
private fun LocalTypedContentController.publishRichChapters(
    source: RichEpubSource,
    plan: TextSplitPlan,
    target: LocalAcquisitionTarget,
    grantId: RightsGrantRef,
    cancellationCheckpoint: () -> Unit,
): ContentAcquisitionResult<*> {
    val importAccess = ContentAccessRequest(grantId, rights.stagingScope(target, LocalContentFormat.PLAIN_TEXT))
    val service = EpubAcquisitionService(
        blobStore = foundation.blobStore,
        archiveExtractor = epubArchiveExtractor ?: EpubArchiveExtractor { _, _ -> error("EPUB import is unavailable on this platform") },
        authorizeOfflineStore = { byteCount ->
            operationGate.requireAllowed(
                importAccess.copy(context = RightsOperationContext(offlineBytes = byteCount)),
                ContentOperation.OFFLINE_STORE,
            )
        },
    )
    // A book without pictures needs nothing of its package, which for an import is the whole archive read again.
    val pictures = if (source.book.images.isEmpty()) RichPackagePictures(emptyMap()) { null } else source.pictures(cancellationCheckpoint)
    val book = source.book
    val result: ContentAcquisitionResult<*> = if (book is LargeRichBook) {
        val progress = cancellationCheckpoint.progressSession()
        progress.phase(LocalWorkPhase.SAVING_CHAPTERS, LocalWorkUnit.CHAPTERS, plan.chapters.size.toLong())
        service.acquireLargeRich(
            source.digest, pictures, book, plan, target, cancellationCheckpoint,
            progress = { done, _ -> progress.advance(done.toLong()) },
            reused = { chapters -> progress.resumed(chapters) },
        )
    } else {
        service.acquireRich(source.digest, pictures, book as RichBook, plan, target)
    }
    return result.also { staged -> releasingOnFailure(staged, cancellationCheckpoint) }
}

private fun logLayoutLosses(acquired: ContentAcquisitionResult<*>) {
    val counts = (acquired.metadata as? TextAcquisitionMetadata)?.let { it.layoutDegradedChapters to it.layoutlessChapters }
        ?: (acquired.metadata as? LargeTextAcquisitionMetadata)?.let { it.layoutDegradedChapters to it.layoutlessChapters }
    counts?.takeIf { it.first > 0 || it.second > 0 }?.let { (degraded, layoutless) ->
        Log.info("Local") { "The layout of $degraded chapter(s) of a rich text lost its styles, $layoutless lost it altogether" }
    }
}
