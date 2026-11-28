@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package dev.shinsou.kmp.content

import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.SuspendingTransacterImpl
import dev.shinsou.kmp.annotation.SqlDriverContentAnnotationStore
import dev.shinsou.kmp.content.access.ContentOperationGate
import dev.shinsou.kmp.domain.model.Acquisition
import dev.shinsou.kmp.domain.model.Publication
import dev.shinsou.kmp.domain.model.PublicationUnit
import dev.shinsou.kmp.domain.model.UnitKey
import dev.shinsou.kmp.domain.model.PublicationKey
import dev.shinsou.kmp.rights.InMemoryRightsAuthority
import dev.shinsou.kmp.rights.RightsGrant
import dev.shinsou.kmp.domain.model.RightsGrantRef
import dev.shinsou.kmp.search.DerivedLocalFullTextIndex
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import dev.shinsou.kmp.content.blob.ContentBlobStore
import dev.shinsou.kmp.content.blob.IMPORT_SCRATCH_DIRECTORY_NAME
import dev.shinsou.kmp.content.blob.ImportScratchDirectory
import dev.shinsou.kmp.content.blob.RecoveryBoundary
import dev.shinsou.kmp.content.blob.SqlDriverContentBlobStore
import dev.shinsou.kmp.content.portable.ContentPortableAuxiliaryState
import dev.shinsou.kmp.content.portable.SqlDriverPortableAliasResolver
import dev.shinsou.kmp.content.sql.ContentConnection
import dev.shinsou.kmp.content.transaction.ContentBlobRemovalIntent
import dev.shinsou.kmp.content.transaction.ContentBlobSyncJobMutation
import dev.shinsou.kmp.content.transaction.ContentCommitBatch
import dev.shinsou.kmp.content.transaction.ContentCommitResult
import dev.shinsou.kmp.content.transaction.ContentCommitSemantics
import dev.shinsou.kmp.content.transaction.ContentLocalBodyPurgeResult
import dev.shinsou.kmp.content.transaction.ContentMigrationLedgerLookup
import dev.shinsou.kmp.content.transaction.ContentOutboxDiscarder
import dev.shinsou.kmp.content.transaction.ContentPublicationReplicaCursor
import dev.shinsou.kmp.content.transaction.ContentReplicaAuthority
import dev.shinsou.kmp.content.transaction.ContentReplicaAuthorityDepartureResult
import dev.shinsou.kmp.content.transaction.ContentSyncMode
import dev.shinsou.kmp.content.transaction.ContentTransactionFailurePoint
import dev.shinsou.kmp.content.transaction.LegacyOutboxDraft
import dev.shinsou.kmp.content.transaction.LegacyOutboxDraftAdapter
import dev.shinsou.kmp.content.transaction.SharedContentTransactionStore
import dev.shinsou.kmp.content.transaction.SqlDriverContentTransactionStore

/** Typed publication read side for acquisition/import consumers. */
public interface PublicationStore {
    public fun find(key: PublicationKey): Publication?
    public fun all(): List<Publication>

    /**
     * The publication's structure (acquisitions and units) without stored manifests, read from
     * its outline row alone. For checks that never look at content; never write it back as the
     * publication, which would drop the manifests. Implementations may return the full graph.
     */
    public fun findOutline(key: PublicationKey): Publication? = find(key)

    /** [findOutline] for every publication. */
    public fun allOutlines(): List<Publication> = all()

    /**
     * The publications one of whose acquisitions carries [evidence] ([Acquisition.sourceEvidence]), each whole, in key order. The durable store looks
     * them up in an index and reads only these; the default reads every outline.
     */
    public fun findBySourceEvidence(evidence: String): List<Publication> =
        allOutlines().filter { title -> title.acquisitions.any { it.sourceEvidence == evidence } }.sortedBy { it.key.value }.mapNotNull { find(it.key) }

    /**
     * One unit with all its manifests, and the publication's outline, without decoding the other
     * units of the publication (a split local text has thousands). Null when the publication, or
     * the unit in it, does not exist. Implementations may return the full graph as the outline.
     */
    public fun findUnit(unitKey: UnitKey): PublicationUnitRead? =
        find(unitKey.publicationKey)?.let(unitKey::readFrom)

    /**
     * The unit [unitKey] of a publication whose [outline] the caller holds already, with all its
     * manifests, from the unit's own row: neither the publication's outline row nor its other
     * units are read, which is what a pass over every unit of a book of thousands of chapters needs
     * (each [findUnit] decodes the outline again). Null when the unit has no row.
     */
    public fun readUnit(outline: Publication, unitKey: UnitKey): PublicationUnit? =
        find(outline.key)?.let(unitKey::readFrom)?.unit
}

/**
 * [PublicationStore.findUnit]: [unit] holds its manifests; [outline] is the publication as
 * [PublicationStore.findOutline] reads it (structure without manifests, never to be written back as
 * the publication) and [acquisition] the one of [outline] that owns [unit], likewise body-free.
 */
public class PublicationUnitRead(
    public val outline: Publication,
    public val acquisition: Acquisition,
    public val unit: PublicationUnit,
)

/** [PublicationUnitRead] of this unit out of a publication graph that holds it. */
internal fun UnitKey.readFrom(publication: Publication): PublicationUnitRead? {
    publication.acquisitions.forEach { acquisition ->
        acquisition.units.firstOrNull { it.key == this }?.let { unit ->
            return PublicationUnitRead(publication, acquisition, unit)
        }
    }
    return null
}

/** Durable full-grant read side paired with acquisition grant references. */
public interface RightsGrantStore {
    public fun find(reference: RightsGrantRef): RightsGrant?
    public fun all(): List<RightsGrant>
}

/** One explicit, two-phase orphan scan. Newly discovered bodies are never deleted in this pass. */
public data class ContentBlobRecoveryResult(
    val discoveredCount: Int,
    val eligibleCount: Int,
    val removedCount: Int,
)

/**
 * A short-lived host admission used while a remote immutable body is being verified. Releasing
 * the lease revokes every grant that did not become the exact durable policy in the enclosing
 * content transaction. Implementations must make [release] idempotent for cancellation paths.
 */
public fun interface ContentRightsAdmissionLease {
    public fun release()
}

/**
 * Production M1 graph over one platform-owned SQLite driver.
 *
 * Importers atomically commit publications, aliases, manifests, blob receipts and body jobs
 * here. Blob construction restores only bounded metadata; immutable payloads stay
 * outside the cold-start path until [ContentBlobStore.openRead].
 * The outbox only holds drafts written by earlier app versions; the composition discards them
 * in the background ([ContentOutboxDiscarder], run by [ContentBackgroundWork]).
 */
public class ContentFoundationRuntime(
    private val driver: SqlDriver,
    contentBlobDirectoryPath: String? = null,
    syncModeProvider: () -> ContentSyncMode = { ContentSyncMode.V2_ACTIVE },
    private val ownsDriver: Boolean = false,
    /** Where [transaction] runs its SQL; tests pass their own dispatcher. */
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    init {
        ContentConnection.configure(driver)
    }

    private val sharedTransactions = object : SuspendingTransacterImpl(driver) {}
    public val blobStore: SqlDriverContentBlobStore = SqlDriverContentBlobStore(
        driver = driver,
        blobDirectoryPath = contentBlobDirectoryPath,
    )
    /**
     * Where an import keeps its on-disk working files, inside the blob directory but apart from the
     * blobs ([ImportScratchDirectory]); null without a blob directory.
     */
    public val importScratch: ImportScratchDirectory? = contentBlobDirectoryPath?.let { path ->
        ImportScratchDirectory("${path.trimEnd('/', '\\')}/$IMPORT_SCRATCH_DIRECTORY_NAME")
    }
    public val aliases: SqlDriverPortableAliasResolver = SqlDriverPortableAliasResolver(driver)
    /** Annotation rows share this platform-owned driver and SQLite transaction authority. */
    public val annotations: SqlDriverContentAnnotationStore = SqlDriverContentAnnotationStore(driver)

    private val sqlTransactions = SqlDriverContentTransactionStore<LegacyOutboxDraft>(
        driver,
        blobStore,
        LegacyOutboxDraftAdapter,
        syncModeProvider = syncModeProvider,
        ownsDriver = false,
    )

    private val initialRightsGrants: Map<RightsGrantRef, RightsGrant> =
        sqlTransactions.allRightsGrantsWhileOpening().associateBy(RightsGrant::grantId)
    private val knownDurableRightsGrants = initialRightsGrants.toMutableMap()
    private val hydratedRightsAuthority = InMemoryRightsAuthority().also { authority ->
        initialRightsGrants.values.forEach(authority::admit)
    }

    /** Host-owned authority; revoke/admit changes are observed by the very next gate resolution. */
    public val rightsAuthority: InMemoryRightsAuthority = hydratedRightsAuthority

    /**
     * Loads the stored-content attachment ledger now. It is deferred out of construction (which
     * runs on the first frame); call this from a background thread early in startup so the
     * reader or a download does not pay for it.
     */
    public fun warmAttachmentLedger(): Unit = sqlTransactions.warmAttachmentLedger()

    private val generation = kotlin.concurrent.atomics.AtomicLong(0L)

    /**
     * Advances on every change to the durable content graph made through [transactions] in this
     * process (commits, local body purges, replica departures). Derived-data reconcilers compare it
     * to skip a complete-library pass when nothing changed since their last one.
     */
    public val contentGeneration: Long get() = generation.load()

    public val transactions: SharedContentTransactionStore<LegacyOutboxDraft> =
        SyncAuthorityCoordinatedContentTransactions(sqlTransactions, onGraphChanged = { generation.addAndFetch(1L) }) { batch, result ->
            // Resolve from the durable read side rather than trusting the caller's batch. A
            // migration semantic replay may legitimately ignore newly supplied batch fields.
            val replacedPublication = batch.replicaReplacement?.replacement?.publicationKey
                ?.takeIf { batch.semantics == ContentCommitSemantics.REPLACE_PUBLICATION_REPLICA }
            if (replacedPublication != null) {
                // A publication-scoped replica transaction owns the complete grant set for that
                // publication. Revoke grants which disappeared (including tombstones), replace
                // changed grants, and leave every unrelated publication's runtime policy intact.
                val knownForPublication = knownDurableRightsGrants.filterValues {
                    it.scope.publicationId == replacedPublication
                }
                val durableForPublication = sqlTransactions
                    .rightsGrantsForPublicationDirect(replacedPublication)
                    .associateBy(RightsGrant::grantId)
                // An exact semantic replay must not silently undo an explicit runtime revocation.
                // If another runtime actually changed SQLite, the remembered durable map differs
                // and this runtime still converges to the new complete publication policy.
                if (!result.replayed || knownForPublication != durableForPublication) {
                    knownForPublication.keys.forEach { reference ->
                        hydratedRightsAuthority.revoke(reference)
                        knownDurableRightsGrants.remove(reference)
                    }
                    durableForPublication.values.forEach { grant ->
                        hydratedRightsAuthority.admit(grant)
                        knownDurableRightsGrants[grant.grantId] = grant
                    }
                }
            } else {
                result.rightsGrantIds.forEach { id ->
                    val reference = RightsGrantRef(id)
                    val newlyDurable = reference !in knownDurableRightsGrants
                    sqlTransactions.findRightsGrantDirect(reference)?.let { grant ->
                        if (newlyDurable) {
                            hydratedRightsAuthority.admit(grant)
                            knownDurableRightsGrants[reference] = grant
                        }
                    }
                }
            }
        }

    public val publications: PublicationStore = object : PublicationStore {
        override fun find(key: PublicationKey): Publication? = sqlTransactions.findPublicationDirect(key)
        override fun all(): List<Publication> = sqlTransactions.allPublicationsDirect()
        override fun findOutline(key: PublicationKey): Publication? = sqlTransactions.findPublicationOutlineDirect(key)
        override fun allOutlines(): List<Publication> = sqlTransactions.allPublicationOutlinesDirect()
        override fun findBySourceEvidence(evidence: String): List<Publication> = sqlTransactions.findPublicationsBySourceEvidenceDirect(evidence)
        override fun findUnit(unitKey: UnitKey): PublicationUnitRead? = sqlTransactions.findPublicationUnitDirect(unitKey)
        override fun readUnit(outline: Publication, unitKey: UnitKey): PublicationUnit? =
            sqlTransactions.readPublicationUnitDirect(outline, unitKey)
    }

    public val rightsGrants: RightsGrantStore = object : RightsGrantStore {
        override fun find(reference: RightsGrantRef): RightsGrant? =
            sqlTransactions.findRightsGrantDirect(reference)

        override fun all(): List<RightsGrant> = sqlTransactions.allRightsGrantsDirect()
    }

    /** Body-free metadata/alias/migration authority used by portable Backup v2 and repair jobs. */
    public fun portableAuxiliaryState(): ContentPortableAuxiliaryState =
        sqlTransactions.portableAuxiliaryStateDirect()

    /** Creates the M4 derived index on this runtime's platform-owned shared SQLite driver. */
    public fun createDerivedLocalFullTextIndex(
        operationGate: ContentOperationGate,
    ): DerivedLocalFullTextIndex = DerivedLocalFullTextIndex(driver, operationGate)

    /**
     * Temporarily admits authenticated replica grants so the normal SYNC_BLOB/OFFLINE_STORE gate
     * can authorize a destination download before the graph transaction exists locally.
     *
     * A durable grant is never re-admitted here: doing so would silently undo an explicit runtime
     * revocation. A conflicting durable grant fails before any provisional policy is left active.
     * New grants remain provisional until the caller releases this lease; only an exact grant
     * committed by [transactions] survives release.
     */
    public fun acquireProvisionalRightsAdmission(
        grants: List<RightsGrant>,
    ): ContentRightsAdmissionLease {
        val unique = LinkedHashMap<RightsGrantRef, RightsGrant>()
        grants.forEach { grant ->
            grant.validate()
            val previous = unique.put(grant.grantId, grant)
            require(previous == null || previous == grant) {
                "Replica rights admission contains conflicting grants for one identity"
            }
        }

        val provisional = ArrayList<Pair<RightsGrantRef, RightsGrant>>(unique.size)
        try {
            unique.values.forEach { grant ->
                val durable = rightsGrants.find(grant.grantId)
                require(durable == null || durable == grant) {
                    "Replica rights grant conflicts with durable host policy"
                }
                if (durable == null) {
                    hydratedRightsAuthority.admit(grant)
                    provisional += grant.grantId to grant
                }
            }
        } catch (failure: Throwable) {
            provisional.asReversed().forEach { (reference, _) ->
                hydratedRightsAuthority.revoke(reference)
            }
            throw failure
        }

        return object : ContentRightsAdmissionLease {
            private var released = false

            override fun release() {
                if (released) return
                released = true
                provisional.forEach { (reference, expected) ->
                    // A missing or conflicting row must fail closed. The exact durable row is
                    // admitted by the transaction callback before commit returns.
                    if (rightsGrants.find(reference) != expected) {
                        hydratedRightsAuthority.revoke(reference)
                    }
                }
            }
        }
    }

    /**
     * Applies the exact durable policy set after a verified portable replacement has committed.
     * This explicit operation may re-admit a restored grant; routine hydration deliberately does
     * not, because an ordinary runtime revocation must otherwise remain fail-closed.
     */
    public fun replaceRuntimeRightsWithDurableState() {
        knownDurableRightsGrants.keys.forEach(hydratedRightsAuthority::revoke)
        knownDurableRightsGrants.clear()
        sqlTransactions.allRightsGrantsDirect().forEach { grant ->
            hydratedRightsAuthority.admit(grant)
            knownDurableRightsGrants[grant.grantId] = grant
        }
    }

    /** Focused transaction-contract seam; production callers never set a failure point. */
    internal fun injectTransactionFailureForTesting(point: ContentTransactionFailurePoint?, outOfMemory: Boolean = false) {
        sqlTransactions.failureInjectionOutOfMemory = outOfMemory
        sqlTransactions.failureInjection = point
    }

    /**
     * Runs the M1 recovery boundary after every SQL attachment has been hydrated.
     *
     * The generation cutoff is captured before discovery. [ContentBlobStore.sweepRecovery]
     * re-checks attachments, receipts and active readers, while [minimumAgeMillis] ensures a body
     * first observed as orphaned in this pass is retained until a later background pass.
     */
    public fun recoverOrphanedBlobs(
        nowEpochMillis: Long,
        minimumAgeMillis: Long,
    ): ContentBlobRecoveryResult {
        val boundary = RecoveryBoundary(
            safetyCutoffGeneration = blobStore.currentGeneration,
            nowEpochMillis = nowEpochMillis,
            minimumAgeMillis = minimumAgeMillis,
        )
        val plan = blobStore.planRecovery(boundary)
        return ContentBlobRecoveryResult(
            discoveredCount = plan.discoveredOrphans.size,
            eligibleCount = plan.candidates.size,
            removedCount = blobStore.sweepRecovery(plan),
        )
    }

    /**
     * The bytes of blobs nothing refers to and no import holds: what an import that did not finish (cancelled, killed, crashed) left, and
     * what a removed book left until the background recovery takes it (docs/architecture/0011 section 3.8, stage S8). Importing the
     * same file again takes the first kind over instead of writing it again; [discardInterruptedImports] gives them up.
     */
    public fun interruptedImportBytes(nowEpochMillis: Long): Long =
        blobStore.planRecovery(immediateRecovery(nowEpochMillis)).discoveredOrphans.sumOf { orphan -> orphan.reference.byteSize }

    /**
     * Removes [interruptedImportBytes] now instead of after the days the background recovery waits. What a running import has written
     * (a pending receipt), what a book refers to and what a reader has open are never touched ([ContentBlobStore.planRecovery]). Returns
     * the bytes freed. The first plan only records the orphans it finds; the second can sweep them, so both are made.
     */
    public fun discardInterruptedImports(nowEpochMillis: Long): Long {
        var freed = 0L
        repeat(2) {
            val plan = blobStore.planRecovery(immediateRecovery(nowEpochMillis))
            val bytes = plan.candidates.sumOf { candidate -> candidate.reference.byteSize }
            if (blobStore.sweepRecovery(plan) > 0) freed += bytes
        }
        return freed
    }

    private fun immediateRecovery(nowEpochMillis: Long) = RecoveryBoundary(
        safetyCutoffGeneration = blobStore.currentGeneration,
        nowEpochMillis = nowEpochMillis,
        minimumAgeMillis = 0L,
    )

    /**
     * Enclosing transaction for host-coordinated backup restore. Every nested content, annotation,
     * and sync-journal store uses the same platform driver with `noEnclosing = false`.
     * Callers must keep this block local-only and must not perform network I/O while it is open.
     *
     * Runs on [ioDispatcher], never on the caller's thread (R3-4). The SQLite transaction belongs
     * to the thread that opened it, so [block] must not suspend in a way that resumes it on
     * another thread: it calls the stores' blocking functions only.
     *
     * Not cancellable once started: the blocking SQLite transaction cannot be interrupted. This
     * alone does not tell a cancelled caller that it committed: returning to the caller's
     * dispatcher still throws [kotlinx.coroutines.CancellationException] when the caller was
     * cancelled meanwhile. A caller that must act on the commit runs in [NonCancellable] itself
     * (as the backup restore does).
     */
    public suspend fun <T> transaction(block: suspend () -> T): T = withContext(NonCancellable + ioDispatcher) {
        sharedTransactions.transactionWithResult(noEnclosing = false) { block() }
    }

    public fun close() {
        if (ownsDriver) driver.close()
    }
}

private class SyncAuthorityCoordinatedContentTransactions(
    private val delegate: SqlDriverContentTransactionStore<LegacyOutboxDraft>,
    private val onGraphChanged: () -> Unit,
    private val afterCommit: (ContentCommitBatch<LegacyOutboxDraft>, ContentCommitResult) -> Unit,
) : SharedContentTransactionStore<LegacyOutboxDraft> {
    override fun commit(batch: ContentCommitBatch<LegacyOutboxDraft>): ContentCommitResult {
        // Counted even when the commit fails: a partial outcome must not look like "no change".
        try {
            return delegate.commit(batch).also { result -> afterCommit(batch, result) }
        } finally {
            onGraphChanged()
        }
    }

    override fun pendingOutbox(): List<LegacyOutboxDraft> = delegate.pendingOutbox()

    override fun acknowledgeOutbox(draftIds: Set<String>): Int = delegate.acknowledgeOutbox(draftIds)

    override fun pendingOutboxCount(): Int = delegate.pendingOutboxCount()

    override fun pendingOutboxPage(afterDraftId: String?, limit: Int): List<LegacyOutboxDraft> =
        delegate.pendingOutboxPage(afterDraftId, limit)

    override fun pendingOutboxDraft(draftId: String): LegacyOutboxDraft? = delegate.pendingOutboxDraft(draftId)

    override fun replaceOutboxDrafts(remove: Set<String>, add: List<LegacyOutboxDraft>): Int =
        delegate.replaceOutboxDrafts(remove, add)

    override fun pendingBlobSyncJobs(): List<ContentBlobSyncJobMutation> = delegate.pendingBlobSyncJobs()

    override fun acknowledgeBlobSyncJobs(jobIds: Set<String>): Int = delegate.acknowledgeBlobSyncJobs(jobIds)

    override fun publicationReplicaCursor(
        publicationKey: PublicationKey,
    ): ContentPublicationReplicaCursor? = delegate.publicationReplicaCursor(publicationKey)

    override fun pendingBlobRemovalIntents(): List<ContentBlobRemovalIntent> =
        delegate.pendingBlobRemovalIntents()

    override fun acknowledgeBlobRemovalIntents(intentIds: Set<String>): Int =
        delegate.acknowledgeBlobRemovalIntents(intentIds)

    override fun purgeLocalPublicationBodies(
        publicationKey: PublicationKey,
        forgetCommitIdsOf: (Publication) -> Set<String>,
        draftIdPrefixOf: (commitId: String) -> String?,
    ): ContentLocalBodyPurgeResult =
        try {
            delegate.purgeLocalPublicationBodies(publicationKey, forgetCommitIdsOf, draftIdPrefixOf)
        } finally {
            onGraphChanged()
        }

    override fun detachReplicaAuthority(
        authority: ContentReplicaAuthority,
    ): ContentReplicaAuthorityDepartureResult = try {
        delegate.detachReplicaAuthority(authority)
    } finally {
        onGraphChanged()
    }

    override fun lookupMigrationLedger(
        namespace: String,
        sourceDigestSha256: String,
        resultFingerprintSha256: String,
    ): ContentMigrationLedgerLookup = delegate.lookupMigrationLedger(
        namespace,
        sourceDigestSha256,
        resultFingerprintSha256,
    )
}
