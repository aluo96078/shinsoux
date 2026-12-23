package dev.shinsou.kmp.backup

import dev.shinsou.kmp.domain.model.DownloadState
import dev.shinsou.kmp.domain.model.DownloadQueueItem
import dev.shinsou.kmp.domain.model.AdvancedSettings
import dev.shinsou.kmp.domain.model.AppSettings
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.shinsou.kmp.annotation.ContentAnnotation
import dev.shinsou.kmp.annotation.ContentAnnotationKind
import dev.shinsou.kmp.annotation.ContentAnnotationState
import dev.shinsou.kmp.domain.content.ContentManifest
import dev.shinsou.kmp.content.blob.ContentManifestOwner
import dev.shinsou.kmp.content.transaction.ContentAliasMutation
import dev.shinsou.kmp.content.transaction.ContentMetadataMutation
import dev.shinsou.kmp.content.transaction.ContentMigrationLedgerMutation
import dev.shinsou.kmp.content.portable.ContentPortableAuxiliaryState
import dev.shinsou.kmp.domain.content.ContentRepresentation
import dev.shinsou.kmp.content.transaction.ContentSyncMode
import dev.shinsou.kmp.content.ContentFoundationRuntime
import dev.shinsou.kmp.content.transaction.ContentTransactionException
import dev.shinsou.kmp.content.blob.InMemoryContentBlobStore
import dev.shinsou.kmp.content.blob.ManifestAttachment
import dev.shinsou.kmp.domain.content.ResourceRef
import dev.shinsou.kmp.domain.content.TextBlock
import dev.shinsou.kmp.rights.ContentAccessRequest
import dev.shinsou.kmp.content.access.ContentBodyOfflineStoreAuthorizer
import dev.shinsou.kmp.content.access.ContentOperationGate
import dev.shinsou.kmp.content.access.ContentOperationDeniedException
import dev.shinsou.kmp.content.access.HostContentBodyOfflineStoreAuthorizer
import dev.shinsou.kmp.content.access.PendingContentBodyStoreRequest
import dev.shinsou.kmp.content.hotstate.SqlHotStateStore
import dev.shinsou.kmp.data.AppSnapshot
import dev.shinsou.kmp.data.AppSnapshotJson
import dev.shinsou.kmp.data.HotStateOpening
import dev.shinsou.kmp.data.SnapshotFile
import dev.shinsou.kmp.data.hotState
import dev.shinsou.kmp.data.openSnapshotPersistence
import dev.shinsou.kmp.data.ShinsouRepository
import dev.shinsou.kmp.data.SnapshotMutationObserver
import dev.shinsou.kmp.domain.model.Acquisition
import dev.shinsou.kmp.domain.model.AcquisitionAvailability
import dev.shinsou.kmp.domain.model.AcquisitionOrigin
import dev.shinsou.kmp.domain.model.Chapter
import dev.shinsou.kmp.domain.model.History
import dev.shinsou.kmp.domain.model.Manga
import dev.shinsou.kmp.domain.model.Publication
import dev.shinsou.kmp.domain.model.PublicationKey
import dev.shinsou.kmp.domain.model.PublicationUnit
import dev.shinsou.kmp.domain.model.UnitKey
import dev.shinsou.kmp.domain.model.ReadingLocator
import dev.shinsou.kmp.domain.model.ReadingRange
import dev.shinsou.kmp.domain.model.ReadingScope
import dev.shinsou.kmp.domain.model.TextQuote
import dev.shinsou.kmp.rights.ContentOperation
import dev.shinsou.kmp.rights.ProtectionScheme
import dev.shinsou.kmp.rights.RightsDecision
import dev.shinsou.kmp.rights.RightsGrant
import dev.shinsou.kmp.domain.model.RightsGrantRef
import dev.shinsou.kmp.rights.RightsConstraint
import dev.shinsou.kmp.rights.RightsProvenance
import dev.shinsou.kmp.rights.RightsScope
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest

class PortableContentBackupV2RestoreCoordinatorTest {
    @Test
    fun aReceiptAnotherOperationConsumedIsClaimedAgainAtTheCommit() {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        val foundation = ContentFoundationRuntime(driver)
        try {
            val blobs = foundation.blobStore
            val kept = blobs.put("kept".encodeToByteArray(), "text/plain")
            // A local import shared this receipt and has consumed it since (given up here alike).
            val gone = blobs.put("gone".encodeToByteArray(), "text/plain")
            blobs.releasePendingReceipts(listOf(gone))

            val reclaimed = mutableListOf<dev.shinsou.kmp.content.blob.BlobPublishReceipt>()
            val refreshed = blobs.refreshedReceipts(listOf(kept, gone), reclaimed)
            assertEquals(listOf(refreshed[1]), reclaimed, "recorded as it was claimed")

            kotlin.test.assertSame(kept, refreshed[0])
            kotlin.test.assertNotSame(gone, refreshed[1])
            assertEquals(gone.reference, refreshed[1].reference)
            assertEquals(setOf(kept, refreshed[1]), blobs.pendingReceipts().toSet())
        } finally {
            foundation.close()
            driver.close()
        }
    }

    @Test
    fun missingOfflineStoreGrantDeniesBeforeBodyPublish() = runTest {
        val archive = archiveFixture(
            allowedOperations = DEFAULT_ALLOWED_OPERATIONS - ContentOperation.OFFLINE_STORE,
        )
        withRuntime("backup-v2-offline-denied") { _, foundation ->
            val coordinator = PortableContentBackupV2RestoreCoordinator(
                repository = ShinsouRepository(),
                foundation = foundation,
                offlineStoreAuthorizer = offlineStoreAuthorizer(foundation),
            )

            assertFailsWith<ContentOperationDeniedException> {
                coordinator.restore(
                    archive.inspection,
                    archive.encoded,
                )
            }

            assertFalse(foundation.blobStore.contains(archive.blobReference))
            assertTrue(foundation.publications.all().isEmpty())
            assertTrue(foundation.rightsGrants.all().isEmpty())
        }
    }

    @Test
    fun maxOfflineBytesDeniesTheExactArchiveBodyBeforePublication() = runTest {
        val bodySize = "hello portable coordinator".encodeToByteArray().size.toLong()
        val archive = archiveFixture(
            constraints = setOf(RightsConstraint.MaxOfflineBytes(bodySize - 1)),
        )
        withRuntime("backup-v2-offline-byte-limit") { _, foundation ->
            val coordinator = PortableContentBackupV2RestoreCoordinator(
                repository = ShinsouRepository(),
                foundation = foundation,
                offlineStoreAuthorizer = offlineStoreAuthorizer(foundation),
            )

            assertFailsWith<ContentOperationDeniedException> {
                coordinator.restore(
                    archive.inspection,
                    archive.encoded,
                )
            }

            assertFalse(foundation.blobStore.contains(archive.blobReference))
            assertTrue(foundation.publications.all().isEmpty())
        }
    }

    @Test
    fun bodyPublishIsWrappedByTheExactManifestScopeAndDescriptorByteCount() = runTest {
        val archive = archiveFixture()
        withRuntime("backup-v2-exact-offline-scope") { _, foundation ->
            val authorizer = RecordingOfflineStoreAuthorizer(offlineStoreAuthorizer(foundation))
            val coordinator = PortableContentBackupV2RestoreCoordinator(
                repository = ShinsouRepository(),
                foundation = foundation,
                offlineStoreAuthorizer = authorizer,
            )

            coordinator.restore(
                archive.inspection,
                archive.encoded,
            )

            val preflight = authorizer.preflightRequests.single()
            assertEquals(listOf(preflight), authorizer.executionRequests)
            assertEquals(archive.body.size.toLong(), preflight.byteCount)
            assertEquals(PUBLICATION_ID, preflight.scope.publicationId.value)
            assertEquals(ACQUISITION_ID, preflight.scope.acquisitionId)
            assertEquals(UNIT_ID, preflight.scope.unitId?.value)
            assertEquals(MANIFEST_ID, preflight.scope.manifestId)
            assertEquals(1L, preflight.scope.contentRevision)
        }
    }

    @Test
    fun aRestoreKeepsThisDevicesQueueAndProxyKeyOnlyWhereTheyStillApply() = runTest {
        val archive = archiveFixture()
        withRuntime("backup-v2-device-state") { _, foundation ->
            // The same numeric ids name another work here, and the key belongs to another Worker.
            val repository = ShinsouRepository(
                AppSnapshot(
                    mangas = listOf(Manga(id = 1, source = 9, url = "/local", title = "Local")),
                    chapters = listOf(Chapter(id = 2, mangaId = 1, url = "/local/1", name = "One")),
                    downloadQueue = listOf(
                        DownloadQueueItem(DownloadQueueItem.id(1, 2), 1, 2, state = DownloadState.DOWNLOADED),
                    ),
                    settings = AppSettings(
                        advanced = AdvancedSettings(proxyWorkerUrl = "https://mine.example", proxyApiKey = "local-secret"),
                    ),
                ),
            )
            PortableContentBackupV2RestoreCoordinator(repository, foundation, offlineStoreAuthorizer(foundation))
                .restore(archive.inspection, archive.encoded)

            assertTrue(repository.currentSnapshot.downloadQueue.isEmpty())
            assertEquals("", repository.currentSnapshot.settings.advanced.proxyApiKey)
            // The archive names no Worker, so there is no address to confirm.
            assertFalse(repository.currentSnapshot.settings.advanced.proxyEnabled)
            assertFalse(repository.currentSnapshot.backupState.proxyReviewRequired)
        }
    }

    @Test
    fun freshStoreRestoreCommitsPortableProjectionAnnotationsRightsAndBody() = runTest {
        val archive = archiveFixture()
        withRuntime("backup-v2-fresh") { _, foundation ->
            val repository = ShinsouRepository()
            val coordinator = PortableContentBackupV2RestoreCoordinator(
                repository = repository,
                foundation = foundation,
                offlineStoreAuthorizer = offlineStoreAuthorizer(foundation),
            )

            val result = coordinator.restore(
                archive.inspection,
                archive.encoded,
            )

            assertEquals(archive.state.legacySnapshot.mangas, repository.currentSnapshot.mangas)
            assertEquals(archive.state.legacySnapshot.chapters, repository.currentSnapshot.chapters)
            assertEquals(archive.state.publications, foundation.publications.all())
            assertEquals(archive.state.annotations, foundation.annotations.list(includeTombstones = true))
            assertEquals(archive.state.rightsGrants, foundation.rightsGrants.all())
            assertEquals(archive.state.auxiliary, foundation.portableAuxiliaryState())
            assertContentEquals(archive.body, foundation.blobStore.read(archive.blobReference))
            assertTrue(foundation.transactions.pendingOutbox().isEmpty())
            assertTrue(foundation.transactions.pendingBlobSyncJobs().isEmpty())
            assertEquals(1, result.publicationCount)
            assertEquals(1, result.annotationCount)
            assertEquals(1, result.contentBlobCount)
        }
    }

    @Test
    fun aRestoreCancelledDuringItsCommitStillPublishesTheMatchingSnapshot() = runTest {
        val archive = archiveFixture()
        withRuntime("backup-v2-cancelled-commit") { _, foundation ->
            val repository = ShinsouRepository()
            lateinit var restore: Job
            // Runs inside the durable transaction: the caller is cancelled while the commit is open.
            repository.setMutationObserver(SnapshotMutationObserver { _, _, _ -> restore.cancel() })
            val coordinator = PortableContentBackupV2RestoreCoordinator(
                repository = repository,
                foundation = foundation,
                offlineStoreAuthorizer = offlineStoreAuthorizer(foundation),
            )

            restore = launch { coordinator.restore(archive.inspection, archive.encoded) }
            restore.join()

            assertTrue(restore.isCancelled)
            assertEquals(archive.state.publications, foundation.publications.all())
            assertEquals(archive.state.legacySnapshot.mangas, repository.currentSnapshot.mangas)
            assertEquals(archive.state.legacySnapshot.chapters, repository.currentSnapshot.chapters)
        }
    }

    /** A reporter of a screen that can cancel: [onProgress] sees each report, [allowCommit] answers the point of no return. */
    private class ScreenReporter(
        private val allowCommit: Boolean = true,
        private val onProgress: (dev.shinsou.kmp.contract.LocalWorkProgress) -> Unit = {},
    ) : dev.shinsou.kmp.contract.LocalWorkReporter {
        val seen = mutableListOf<dev.shinsou.kmp.contract.LocalWorkProgress>()
        var pointOfNoReturnAsked = 0
        override fun report(progress: dev.shinsou.kmp.contract.LocalWorkProgress) {
            seen += progress
            onProgress(progress)
        }
        override fun enterPointOfNoReturn(): Boolean {
            pointOfNoReturnAsked++
            return allowCommit
        }
    }

    private suspend fun cancelledRestoreLeavesNothing(reporter: (restore: () -> Job) -> ScreenReporter, expectPointAsked: Boolean) {
        val archive = archiveFixture()
        withRuntime("backup-v2-cancelled-before-commit") { _, foundation ->
            val repository = ShinsouRepository()
            val before = repository.currentSnapshot
            val coordinator = PortableContentBackupV2RestoreCoordinator(
                repository = repository,
                foundation = foundation,
                offlineStoreAuthorizer = offlineStoreAuthorizer(foundation),
            )
            lateinit var job: Job
            val screen = reporter { job }
            job = kotlinx.coroutines.CoroutineScope(Dispatchers.Default).launch {
                withContext(dev.shinsou.kmp.contract.LocalWorkReporterContext(screen)) { coordinator.restore(archive.inspection, archive.encoded) }
            }
            job.join()

            assertTrue(job.isCancelled, "the restore ended as cancelled")
            assertEquals(expectPointAsked, screen.pointOfNoReturnAsked > 0)
            assertEquals(emptyList(), foundation.publications.all(), "no title came in")
            assertEquals(before, repository.currentSnapshot, "the library is as it was")
            assertEquals(0, foundation.blobStore.pendingReceiptCount, "no receipt is left")
            assertEquals(0, foundation.blobStore.count, "the bodies it had staged are gone")
            assertEquals(emptyList(), foundation.annotations.list(includeTombstones = true))
        }
    }

    @Test
    fun aRestoreCancelledWhileItsBodiesAreStagedLeavesTheLibraryAndTheStoreAsTheyWere() = runTest {
        cancelledRestoreLeavesNothing(
            reporter = { job ->
                ScreenReporter(onProgress = { progress ->
                    if (progress.phase == dev.shinsou.kmp.contract.LocalWorkPhase.RESTORING_BACKUP && progress.done > 0) job().cancel()
                })
            },
            expectPointAsked = false,
        )
    }

    @Test
    fun aCancelAskedForJustBeforeTheCommitStopsTheRestoreThereAndCleansUp() = runTest {
        cancelledRestoreLeavesNothing(reporter = { ScreenReporter(allowCommit = false) }, expectPointAsked = true)
    }

    @Test
    fun theRestoreTellsTheScreenItsStagesAndWhenItCanNoLongerBeCancelled() = runTest {
        val archive = archiveFixture()
        withRuntime("backup-v2-stages") { _, foundation ->
            val coordinator = PortableContentBackupV2RestoreCoordinator(ShinsouRepository(), foundation, offlineStoreAuthorizer(foundation))
            val screen = ScreenReporter()
            withContext(dev.shinsou.kmp.contract.LocalWorkReporterContext(screen)) { coordinator.restore(archive.inspection, archive.encoded) }

            assertEquals(1, screen.pointOfNoReturnAsked)
            val phases = screen.seen.map { it.phase }.distinct()
            assertEquals(
                listOf(
                    dev.shinsou.kmp.contract.LocalWorkPhase.PREPARING,
                    dev.shinsou.kmp.contract.LocalWorkPhase.RESTORING_BACKUP,
                    dev.shinsou.kmp.contract.LocalWorkPhase.FINISHING,
                ),
                phases,
            )
            val bodies = screen.seen.last { it.phase == dev.shinsou.kmp.contract.LocalWorkPhase.RESTORING_BACKUP }
            assertEquals(bodies.total, bodies.done, "all the bytes of the bodies are counted")
            assertEquals(archive.state.publications, foundation.publications.all())
        }
    }

    @Test
    fun randomAccessSourceRestoreKeepsTheEncodedArchiveChunked() = runTest {
        val archive = archiveFixture()
        withRuntime("backup-v2-random-access-source") { _, foundation ->
            val repository = ShinsouRepository()
            val source = RecordingArchiveSource(archive.encoded)
            val coordinator = PortableContentBackupV2RestoreCoordinator(
                repository = repository,
                foundation = foundation,
                offlineStoreAuthorizer = offlineStoreAuthorizer(foundation),
            )

            val result = coordinator.restore(
                expectedInspection = archive.inspection,
                archiveSource = source,
            )

            assertTrue(source.readSizes.size > 1, "Restore must not materialize the whole archive in one read")
            assertTrue(source.readSizes.all { it in 1..RESTORE_SOURCE_MAX_READ_BYTES })
            assertEquals(1, result.contentBlobCount)
            assertEquals(archive.state.publications, foundation.publications.all())
            assertContentEquals(archive.body, foundation.blobStore.read(archive.blobReference))
        }
    }

    @Test
    fun metadataOnlyRestoreKeepsManifestRefsWithoutCommittingDanglingLocalBodies() = runTest {
        val archive = archiveFixture(includeContentBlobs = false)
        withRuntime("backup-v2-metadata-only") { _, foundation ->
            val authorizer = RecordingOfflineStoreAuthorizer(offlineStoreAuthorizer(foundation))
            val coordinator = PortableContentBackupV2RestoreCoordinator(
                repository = ShinsouRepository(),
                foundation = foundation,
                offlineStoreAuthorizer = authorizer,
            )

            val result = coordinator.restore(
                archive.inspection,
                archive.encoded,
            )

            val restored = foundation.publications.all().single()
            val acquisition = restored.acquisitions.single()
            val manifest = acquisition.units.single().manifestRevisions.single()
            assertEquals(AcquisitionAvailability.PARTIAL, acquisition.availability)
            assertEquals(listOf(archive.blobReference), manifest.referencedBlobs)
            assertFalse(foundation.blobStore.contains(archive.blobReference))
            assertNull(
                foundation.blobStore.attached(
                    ContentManifestOwner(restored.key, acquisition.id, acquisition.units.single().key),
                    manifest,
                ),
            )
            assertTrue(foundation.transactions.pendingBlobSyncJobs().isEmpty())
            assertTrue(authorizer.preflightRequests.isEmpty())
            assertTrue(authorizer.executionRequests.isEmpty())
            assertEquals(0, result.contentBlobCount)
        }
    }

    @Test
    fun restoreAtomicallyReplacesAConflictingPortableGraph() = runTest {
        val first = archiveFixture(publicationTitle = "Before replacement")
        val replacement = archiveFixture(publicationTitle = "After replacement")
        withRuntime("backup-v2-conflicting-replacement") { _, foundation ->
            val repository = ShinsouRepository()
            val coordinator = PortableContentBackupV2RestoreCoordinator(
                repository = repository,
                foundation = foundation,
                offlineStoreAuthorizer = offlineStoreAuthorizer(foundation),
            )

            coordinator.restore(first.inspection, first.encoded)
            coordinator.restore(
                replacement.inspection,
                replacement.encoded,
            )

            assertEquals(listOf("After replacement"), foundation.publications.all().map(Publication::title))
            assertEquals(replacement.state.rightsGrants, foundation.rightsGrants.all())
            assertContentEquals(
                replacement.body,
                foundation.blobStore.read(replacement.blobReference),
            )
            assertEquals(
                replacement.state.legacySnapshot.mangas,
                repository.currentSnapshot.mangas,
            )
        }
    }

    @Test
    fun conflictingAuxiliaryAuthorityRollsBackThePortableGraphReplacement() = runTest {
        val first = archiveFixture(
            publicationTitle = "Before auxiliary conflict",
            auxiliaryCategoryName = "Novel",
        )
        val conflicting = archiveFixture(
            publicationTitle = "Must not become visible",
            auxiliaryCategoryName = "Conflicting category",
        )
        withRuntime("backup-v2-auxiliary-conflict") { _, foundation ->
            val repository = ShinsouRepository()
            val coordinator = PortableContentBackupV2RestoreCoordinator(
                repository = repository,
                foundation = foundation,
                offlineStoreAuthorizer = offlineStoreAuthorizer(foundation),
            )
            coordinator.restore(first.inspection, first.encoded)

            assertFailsWith<ContentTransactionException.CommitConflict> {
                coordinator.restore(
                    conflicting.inspection,
                    conflicting.encoded,
                )
            }

            assertEquals(listOf("Before auxiliary conflict"), foundation.publications.all().map(Publication::title))
            assertEquals(first.state.legacySnapshot.mangas, repository.currentSnapshot.mangas)
            assertEquals(first.state.auxiliary, foundation.portableAuxiliaryState())
        }
    }

    @Test
    fun bodyStagingFailureAfterDurablePublishKeepsTheReceiptForRetry() = runTest {
        val archive = archiveFixture()
        withRuntime("backup-v2-stage-retry") { _, foundation ->
            val repository = ShinsouRepository()
            val coordinator = PortableContentBackupV2RestoreCoordinator(
                repository = repository,
                foundation = foundation,
                offlineStoreAuthorizer = FailOnceAfterBodyPublishAuthorizer(
                    offlineStoreAuthorizer(foundation),
                ),
            )
            val before = repository.currentSnapshot

            assertFailsWith<InjectedBodyStagingFailure> {
                coordinator.restore(
                    archive.inspection,
                    archive.encoded,
                )
            }

            assertEquals(before, repository.currentSnapshot)
            assertTrue(foundation.publications.all().isEmpty())
            assertTrue(foundation.annotations.list(includeTombstones = true).isEmpty())
            assertTrue(foundation.rightsGrants.all().isEmpty())
            assertTrue(foundation.transactions.pendingOutbox().isEmpty())
            assertTrue(foundation.blobStore.contains(archive.blobReference))
            assertEquals(1, foundation.blobStore.pendingReceiptCount)
            val stagedGeneration = foundation.blobStore.currentGeneration

            coordinator.restore(
                archive.inspection,
                archive.encoded,
            )

            assertEquals(stagedGeneration, foundation.blobStore.currentGeneration)
            assertEquals(0, foundation.blobStore.pendingReceiptCount)
            assertEquals(archive.state.publications, foundation.publications.all())
            assertEquals(archive.state.annotations, foundation.annotations.list(includeTombstones = true))
        }
    }

    @Test
    fun auxiliaryAnnotationContentAndOutboxFailuresRollbackEveryDurableParticipantAndRetryCleanly() = runTest {
        val archive = archiveFixture()
        FAILURE_TRIGGERS.forEach { failure ->
            withRuntime("backup-v2-${failure.name}") { driver, foundation ->
                val repository = ShinsouRepository()
                val before = repository.currentSnapshot
                val sentinel = archive.state.annotations.single().copy(
                    annotationId = SENTINEL_ANNOTATION_ID,
                    body = "pre-existing annotation",
                )
                foundation.annotations.put(sentinel)
                createJournalTable(driver)
                repository.configureSyncMutationBoundary(
                    observer = journalObserver(driver, archive.inspection.envelope.manifestSha256),
                    guard = null,
                )
                val coordinator = PortableContentBackupV2RestoreCoordinator(
                    repository = repository,
                    foundation = foundation,
                    offlineStoreAuthorizer = offlineStoreAuthorizer(foundation),
                )
                driver.execute(null, failure.createSql, 0).value

                assertFailsWith<Throwable> {
                    coordinator.restore(
                        archive.inspection,
                        archive.encoded,
                    )
                }

                assertEquals(before, repository.currentSnapshot, failure.name)
                assertEquals(listOf(sentinel), foundation.annotations.list(includeTombstones = true), failure.name)
                assertTrue(foundation.publications.all().isEmpty(), failure.name)
                assertTrue(foundation.rightsGrants.all().isEmpty(), failure.name)
                assertEquals(ContentPortableAuxiliaryState(), foundation.portableAuxiliaryState(), failure.name)
                assertTrue(foundation.transactions.pendingOutbox().isEmpty(), failure.name)
                assertTrue(foundation.transactions.pendingBlobSyncJobs().isEmpty(), failure.name)
                assertEquals(0, scalarLong(driver, "SELECT COUNT(*) FROM test_sync_journal"), failure.name)
                val grant = archive.state.rightsGrants.single()
                val scope = archive.bodyScope()
                assertNull(
                    foundation.rightsAuthority.resolve(grant.grantId, scope, nowEpochMillis = 0),
                    failure.name,
                )
                val publishedGeneration = foundation.blobStore.currentGeneration

                driver.execute(null, "DROP TRIGGER ${failure.triggerName}", 0).value
                coordinator.restore(
                    archive.inspection,
                    archive.encoded,
                )

                assertEquals(archive.state.legacySnapshot.mangas, repository.currentSnapshot.mangas, failure.name)
                assertEquals(archive.state.publications, foundation.publications.all(), failure.name)
                assertEquals(archive.state.annotations, foundation.annotations.list(includeTombstones = true), failure.name)
                assertEquals(archive.state.rightsGrants, foundation.rightsGrants.all(), failure.name)
                assertEquals(archive.state.auxiliary, foundation.portableAuxiliaryState(), failure.name)
                assertEquals(publishedGeneration, foundation.blobStore.currentGeneration, failure.name)
                assertNotNull(
                    foundation.rightsAuthority.resolve(grant.grantId, scope, nowEpochMillis = 0),
                    failure.name,
                )
                assertEquals(1, scalarLong(driver, "SELECT COUNT(*) FROM test_sync_journal"), failure.name)
                assertEquals(
                    archive.inspection.envelope.manifestSha256,
                    scalarString(driver, "SELECT journal_id FROM test_sync_journal"),
                    failure.name,
                )
            }
        }
    }

    /** C3-5 (docs/architecture/0007 §6.3.4): the snapshot's hot rows join the restore's transaction. */
    @Test
    fun aFailedRestoreRollsTheHotRowsBackWithEverythingElse() = runTest {
        val archive = archiveFixture()
        FAILURE_TRIGGERS.forEach { failure ->
            withRuntime("backup-v2-hot-${failure.name}") { driver, foundation ->
                val store = SqlHotStateStore(driver)
                val file = MemorySnapshotFile()
                val local = AppSnapshot(
                    mangas = listOf(Manga(id = 1, source = 1, url = "/local", title = "Local")),
                    chapters = listOf(Chapter(id = 1, mangaId = 1, url = "/local/1", name = "1", read = true, lastPageRead = 3)),
                    histories = listOf(History(id = 1, chapterId = 1, lastRead = 5, timeRead = 9)),
                )
                val opened = openSnapshotPersistence(local, file, store)
                assertEquals(HotStateOpening.MIGRATED, opened.opening, failure.name)
                val repository = ShinsouRepository(opened.snapshot, opened.storage)
                val before = repository.currentSnapshot
                createJournalTable(driver)
                repository.configureSyncMutationBoundary(
                    observer = journalObserver(driver, archive.inspection.envelope.manifestSha256),
                    guard = null,
                )
                val coordinator = PortableContentBackupV2RestoreCoordinator(
                    repository = repository,
                    foundation = foundation,
                    offlineStoreAuthorizer = offlineStoreAuthorizer(foundation),
                )
                driver.execute(null, failure.createSql, 0).value

                assertFailsWith<Throwable> { coordinator.restore(archive.inspection, archive.encoded) }

                assertEquals(before, repository.currentSnapshot, failure.name)
                assertEquals(before.hotState(), store.load(), failure.name)

                driver.execute(null, "DROP TRIGGER ${failure.triggerName}", 0).value
                coordinator.restore(archive.inspection, archive.encoded)

                // Written in the restore's own transaction, before the snapshot writer ran.
                val restored = repository.currentSnapshot
                assertEquals(archive.state.legacySnapshot.mangas, restored.mangas, failure.name)
                assertEquals(restored.hotState(), store.load(), failure.name)
                repository.closePersistence()
                val reopened = openSnapshotPersistence(AppSnapshotJson.decode(checkNotNull(file.json)), file, store)
                assertEquals(HotStateOpening.SQL_CURRENT, reopened.opening, failure.name)
                assertEquals(restored, reopened.snapshot, failure.name)
            }
        }
    }

    /** C3 fix 1: a process death after the restore's transaction, before its JSON was written. */
    @Test
    fun aRestoreCutShortBeforeItsJsonIsWrittenIsReplayedOnTheNextStart() = runTest {
        val archive = archiveFixture()
        withRuntime("backup-v2-hot-replay") { driver, foundation ->
            val store = SqlHotStateStore(driver)
            val file = MemorySnapshotFile()
            val local = AppSnapshot(
                mangas = listOf(Manga(id = 1, source = 1, url = "/local", title = "Local")),
                chapters = listOf(Chapter(id = 1, mangaId = 1, url = "/local/1", name = "1", read = true, lastPageRead = 3)),
                histories = listOf(History(id = 1, chapterId = 1, lastRead = 5, timeRead = 9)),
            )
            val opened = openSnapshotPersistence(local, file, store)
            val repository = ShinsouRepository(opened.snapshot, opened.storage)
            createJournalTable(driver)
            repository.configureSyncMutationBoundary(
                observer = journalObserver(driver, archive.inspection.envelope.manifestSha256),
                guard = null,
            )
            val coordinator = PortableContentBackupV2RestoreCoordinator(
                repository = repository,
                foundation = foundation,
                offlineStoreAuthorizer = offlineStoreAuthorizer(foundation),
            )
            val before = checkNotNull(file.json)
            // From here on the file is never written: the process is as good as dead.
            file.savesFail = true

            coordinator.restore(archive.inspection, archive.encoded)
            val restored = repository.currentSnapshot
            // The writer tried the JSON and failed: nothing of it reached the file.
            withContext(Dispatchers.Default) { withTimeout(10_000) { repository.persistenceFailure.first { it != null } } }
            // The restore queued the snapshot for the background writer too. A dead process writes nothing more: that writer is stopped (its last
            // attempt fails as well) before the next start, or it writes between the reads of the start below. This also closes its own connection
            // to the database, before withRuntime deletes the file (an open file cannot be deleted on Windows).
            assertTrue(runCatching { repository.closePersistence() }.isFailure)
            assertEquals(before, file.json)

            file.savesFail = false
            val reopened = openSnapshotPersistence(AppSnapshotJson.decode(before), file, store)
            assertEquals(HotStateOpening.RESTORE_REPLAYED, reopened.opening)
            assertEquals(restored.mangas, reopened.snapshot.mangas)
            assertEquals(restored.chapters, reopened.snapshot.chapters)
            assertEquals(restored.histories, reopened.snapshot.histories)
            assertEquals(restored.hotState(), store.load())
            assertNull(store.journaledJson())
            val again = openSnapshotPersistence(AppSnapshotJson.decode(checkNotNull(file.json)), file, store)
            assertEquals(HotStateOpening.SQL_CURRENT, again.opening)
            assertEquals(reopened.snapshot, again.snapshot)
        }
    }

    private class MemorySnapshotFile : SnapshotFile {
        @Volatile var json: String? = null

        /** Set: every save fails, as a dead process writes nothing. */
        @Volatile var savesFail = false

        override fun save(json: String) {
            check(!savesFail) { "the process is gone" }
            this.json = json
        }

        override fun keepCopy(suffix: String, replace: Boolean): Boolean = true
    }

    @Test
    fun processRestartClaimsAnAlreadyPublishedBodyBeforeRetryingMetadataCommit() = runTest {
        val archive = archiveFixture()
        val database = Files.createTempFile("backup-v2-restart-retry", ".sqlite")
        val failure = FailureTrigger(
            name = "restart-content",
            triggerName = "fail_backup_restart_content",
            table = "content_publications",
        )
        var publishedGeneration = -1L
        try {
            JdbcSqliteDriver("jdbc:sqlite:$database").let { driver ->
                val foundation = ContentFoundationRuntime(driver)
                try {
                    driver.execute(null, failure.createSql, 0).value
                    val repository = ShinsouRepository()
                    val coordinator = PortableContentBackupV2RestoreCoordinator(
                        repository = repository,
                        foundation = foundation,
                        offlineStoreAuthorizer = offlineStoreAuthorizer(foundation),
                    )
                    assertFailsWith<Throwable> {
                        coordinator.restore(
                            archive.inspection,
                            archive.encoded,
                        )
                    }
                    assertTrue(foundation.blobStore.contains(archive.blobReference))
                    assertTrue(foundation.publications.all().isEmpty())
                    assertEquals(1, foundation.blobStore.pendingReceiptCount)
                    publishedGeneration = foundation.blobStore.currentGeneration
                } finally {
                    foundation.close()
                    driver.close()
                }
            }

            JdbcSqliteDriver("jdbc:sqlite:$database").let { driver ->
                val foundation = ContentFoundationRuntime(driver)
                try {
                    driver.execute(null, "DROP TRIGGER ${failure.triggerName}", 0).value
                    driver.execute(
                        null,
                        "CREATE TRIGGER fail_backup_payload_rewrite BEFORE UPDATE OF payload ON content_blobs " +
                            "BEGIN SELECT RAISE(ABORT, 'payload rewrite'); END",
                        0,
                    ).value
                    val coordinator = PortableContentBackupV2RestoreCoordinator(
                        repository = ShinsouRepository(),
                        foundation = foundation,
                        offlineStoreAuthorizer = offlineStoreAuthorizer(foundation),
                    )
                    coordinator.restore(
                        archive.inspection,
                        archive.encoded,
                    )

                    assertEquals(publishedGeneration + 1, foundation.blobStore.currentGeneration)
                    assertEquals(1, foundation.blobStore.count)
                    assertEquals(0, foundation.blobStore.pendingReceiptCount)
                    assertEquals(archive.state.publications, foundation.publications.all())
                    assertContentEquals(archive.body, foundation.blobStore.read(archive.blobReference))
                } finally {
                    foundation.close()
                    driver.close()
                }
            }
        } finally {
            deleteSqliteFiles(database)
        }
    }

    private suspend fun withRuntime(
        name: String,
        block: suspend (JdbcSqliteDriver, ContentFoundationRuntime) -> Unit,
    ) {
        val database = Files.createTempFile(name, ".sqlite")
        val driver = JdbcSqliteDriver("jdbc:sqlite:$database")
        val foundation = ContentFoundationRuntime(
            driver = driver,
            syncModeProvider = { ContentSyncMode.V2_ACTIVE },
        )
        try {
            block(driver, foundation)
        } finally {
            foundation.close()
            driver.close()
            deleteSqliteFiles(database)
        }
    }

    private fun archiveFixture(
        allowedOperations: Set<ContentOperation> = DEFAULT_ALLOWED_OPERATIONS,
        constraints: Set<RightsConstraint> = emptySet(),
        publicationTitle: String = "Portable coordinator fixture",
        includeContentBlobs: Boolean = true,
        auxiliaryCategoryName: String = "Novel",
    ): ArchiveFixture {
        val body = "hello portable coordinator".encodeToByteArray()
        val source = InMemoryContentBlobStore(maximumBlobSizeBytes = 1024)
        val receipt = source.put(body, "text/plain")
        val publicationKey = PublicationKey(PUBLICATION_ID)
        val unitKey = UnitKey(publicationKey, UNIT_ID)
        val manifest = ContentManifest(
            manifestId = MANIFEST_ID,
            schemaVersion = ContentManifest.CURRENT_SCHEMA_VERSION,
            contentRevision = 1,
            representations = listOf(
                ContentRepresentation.PlainText(
                    representationId = REPRESENTATION_ID,
                    resource = ResourceRef("body", receipt.reference),
                    canonicalUtf16Length = body.decodeToString().length,
                    sourceEncoding = "UTF-8",
                    blocks = listOf(TextBlock("paragraph-0", 0, body.decodeToString().length)),
                ),
            ),
            declaredSizeBytes = receipt.reference.byteSize,
        )
        val grantReference = RightsGrantRef(GRANT_ID)
        val publication = Publication(
            key = publicationKey,
            title = publicationTitle,
            acquisitions = listOf(
                Acquisition(
                    id = ACQUISITION_ID,
                    origin = AcquisitionOrigin.LocalText,
                    units = listOf(
                        PublicationUnit(
                            key = unitKey,
                            title = "Chapter",
                            manifestRevisions = listOf(manifest),
                            ordinal = 0,
                        ),
                    ),
                    contentRevision = 1,
                    rightsGrantRef = grantReference,
                ),
            ),
        )
        val rightsScope = RightsScope(publicationKey, ACQUISITION_ID)
        val grant = RightsGrant(
            schemaVersion = RightsGrant.CURRENT_SCHEMA_VERSION,
            grantId = grantReference,
            scope = rightsScope,
            provenance = RightsProvenance.HostPolicy("portable-test"),
            protectionScheme = ProtectionScheme.None,
            validFromEpochMillis = 0,
            validUntilEpochMillis = null,
            allowedOperations = allowedOperations,
            constraints = constraints,
        )
        val attachment = ManifestAttachment(
            owner = ContentManifestOwner(publicationKey, ACQUISITION_ID, unitKey),
            manifest = manifest,
        )
        val readingScope = ReadingScope(
            schemaVersion = ReadingScope.CURRENT_SCHEMA_VERSION,
            publicationId = publicationKey,
            acquisitionId = ACQUISITION_ID,
            unitId = unitKey,
            contentRevision = 1,
        )
        val quote = TextQuote(exact = "portable", prefix = "hello ", suffix = " coordinator")
        val annotation = ContentAnnotation(
            schemaVersion = ContentAnnotation.CURRENT_SCHEMA_VERSION,
            annotationId = ANNOTATION_ID,
            kind = ContentAnnotationKind.NOTE,
            range = ReadingRange(
                start = ReadingLocator.Text(
                    schemaVersion = readingScope.schemaVersion,
                    scope = readingScope,
                    resourceId = "body",
                    blockId = "paragraph-0",
                    offset = 6,
                    quote = quote,
                ),
                end = ReadingLocator.Text(
                    schemaVersion = readingScope.schemaVersion,
                    scope = readingScope,
                    resourceId = "body",
                    blockId = "paragraph-0",
                    offset = 14,
                ),
                quote = quote,
            ),
            body = "portable note",
            createdAtEpochMillis = 1,
            updatedAtEpochMillis = 1,
        )
        val state = BackupV2PortableState(
            legacySnapshot = AppSnapshot(
                mangas = listOf(Manga(id = 1, source = 7, url = "/fixture", title = publicationTitle)),
                chapters = listOf(Chapter(id = 2, mangaId = 1, url = "/chapter", name = "Chapter")),
            ),
            publications = listOf(publication),
            annotations = listOf(annotation),
            rightsGrants = listOf(grant),
            auxiliary = ContentPortableAuxiliaryState(
                metadata = listOf(
                    ContentMetadataMutation(
                        "migration.shuyue.category.fixture",
                        auxiliaryCategoryName,
                    ),
                ),
                aliases = listOf(
                    ContentAliasMutation("shuyue-v1-book:fixture", PUBLICATION_ID),
                ),
                migrations = listOf(
                    ContentMigrationLedgerMutation(
                        namespace = "shuyue.backup.v1",
                        sourceDigestSha256 = "1".repeat(64),
                        resultFingerprintSha256 = "2".repeat(64),
                    ),
                    ContentMigrationLedgerMutation(
                        namespace = "legacy-app-snapshot-v1",
                        sourceDigestSha256 = "3".repeat(64),
                        resultFingerprintSha256 = "4".repeat(64),
                    ),
                ),
            ),
        )
        val created = PortableContentBackupV2Service.create(
            state = state,
            candidates = listOf(
                BackupV2AttachmentCandidate(
                    attachment = attachment,
                    access = ContentAccessRequest(grantReference, rightsScope.copy(
                        unitId = unitKey,
                        manifestId = MANIFEST_ID,
                        contentRevision = 1,
                    )),
                ),
            ),
            blobStore = source,
            operationGate = AllowGate,
            createdAtEpochMillis = 10,
            appVersion = "test",
            policy = BackupV2CreatePolicy(includeContentBlobs = includeContentBlobs),
        )
        // `create` canonicalizes every set-like authority list before checksumming it. Expectations
        // must use the exact inspected archive state, not the caller's intentionally unsorted
        // construction input (notably multi-ledger migration authority).
        val inspection = PortableContentBackupV2Service.inspect(created.archive)
        return ArchiveFixture(
            state = inspection.portableState,
            inspection = inspection,
            encoded = BackupV2BinaryCodec.encode(created.archive),
            body = body,
            blobReference = receipt.reference,
        )
    }

    private fun offlineStoreAuthorizer(foundation: ContentFoundationRuntime) =
        HostContentBodyOfflineStoreAuthorizer(
            authority = foundation.rightsAuthority,
            durableGrant = foundation.rightsGrants::find,
            nowEpochMillis = { 0 },
        )

    private class RecordingOfflineStoreAuthorizer(
        private val delegate: ContentBodyOfflineStoreAuthorizer,
    ) : ContentBodyOfflineStoreAuthorizer {
        val preflightRequests = mutableListOf<PendingContentBodyStoreRequest>()
        val executionRequests = mutableListOf<PendingContentBodyStoreRequest>()

        override fun requireAllowed(request: PendingContentBodyStoreRequest) {
            preflightRequests += request
            delegate.requireAllowed(request)
        }

        override fun <T> execute(request: PendingContentBodyStoreRequest, block: () -> T): T {
            executionRequests += request
            return delegate.execute(request, block)
        }
    }

    /** Simulates a platform failure after put returned but before the coordinator cached it. */
    private class FailOnceAfterBodyPublishAuthorizer(
        private val delegate: ContentBodyOfflineStoreAuthorizer,
    ) : ContentBodyOfflineStoreAuthorizer {
        private var shouldFail = true

        override fun requireAllowed(request: PendingContentBodyStoreRequest) {
            delegate.requireAllowed(request)
        }

        override fun <T> execute(request: PendingContentBodyStoreRequest, block: () -> T): T {
            val result = delegate.execute(request, block)
            if (shouldFail) {
                shouldFail = false
                throw InjectedBodyStagingFailure()
            }
            return result
        }
    }

    private class InjectedBodyStagingFailure : IllegalStateException("injected body staging failure")

    private class RecordingArchiveSource(private val bytes: ByteArray) : BackupV2ArchiveSource {
        val readSizes = mutableListOf<Int>()
        override val byteSize: Long get() = bytes.size.toLong()

        override fun read(offset: Long, byteCount: Int): ByteArray {
            require(offset >= 0 && byteCount >= 0 && byteCount.toLong() <= byteSize - offset)
            readSizes += byteCount
            return bytes.copyOfRange(offset.toInt(), offset.toInt() + byteCount)
        }
    }

    private fun createJournalTable(driver: SqlDriver) {
        driver.execute(
            null,
            "CREATE TABLE test_sync_journal(journal_id TEXT NOT NULL PRIMARY KEY)",
            0,
        ).value
    }

    private fun journalObserver(driver: SqlDriver, journalId: String) = SnapshotMutationObserver { _, _, _ ->
        driver.execute(
            null,
            "INSERT OR IGNORE INTO test_sync_journal(journal_id) VALUES (?)",
            1,
        ) { bindString(0, journalId) }.value
    }

    private fun scalarLong(driver: SqlDriver, sql: String): Long = driver.executeQuery(
        null,
        sql,
        mapper = { cursor ->
            check(cursor.next().value)
            QueryResult.Value(requireNotNull(cursor.getLong(0)))
        },
        parameters = 0,
    ).value

    private fun scalarString(driver: SqlDriver, sql: String): String = driver.executeQuery(
        null,
        sql,
        mapper = { cursor ->
            check(cursor.next().value)
            QueryResult.Value(requireNotNull(cursor.getString(0)))
        },
        parameters = 0,
    ).value

    private fun deleteSqliteFiles(database: Path) {
        Files.deleteIfExists(database)
        Files.deleteIfExists(database.resolveSibling("${database.fileName}-wal"))
        Files.deleteIfExists(database.resolveSibling("${database.fileName}-shm"))
    }

    private data class ArchiveFixture(
        val state: BackupV2PortableState,
        val inspection: BackupV2Inspection,
        val encoded: ByteArray,
        val body: ByteArray,
        val blobReference: dev.shinsou.kmp.domain.content.BlobRef,
    ) {
        fun bodyScope(): RightsScope {
            val publication = state.publications.single()
            val acquisition = publication.acquisitions.single()
            val unit = acquisition.units.single()
            val manifest = unit.manifestRevisions.single()
            return RightsScope(
                publicationId = publication.key,
                acquisitionId = acquisition.id,
                unitId = unit.key,
                manifestId = manifest.manifestId,
                contentRevision = manifest.contentRevision,
            )
        }
    }

    private data class FailureTrigger(
        val name: String,
        val triggerName: String,
        val table: String,
    ) {
        val createSql: String
            get() = "CREATE TRIGGER $triggerName BEFORE INSERT ON $table " +
                "BEGIN SELECT RAISE(ABORT, '$name failure'); END"
    }

    private object AllowGate : ContentOperationGate {
        override fun decide(request: ContentAccessRequest, operation: ContentOperation): RightsDecision =
            RightsDecision.ALLOW

        override fun requireAllowed(request: ContentAccessRequest, operation: ContentOperation) = Unit

        override fun <T> execute(
            request: ContentAccessRequest,
            operation: ContentOperation,
            block: () -> T,
        ): T = block()

        override suspend fun <T> executeSuspending(
            request: ContentAccessRequest,
            operation: ContentOperation,
            block: suspend () -> T,
        ): T = block()
    }

    private companion object {
        const val RESTORE_SOURCE_MAX_READ_BYTES = 64 * 1024
        const val PUBLICATION_ID = "10000000-0000-5000-8000-000000000001"
        const val ACQUISITION_ID = "10000000-0000-5000-8000-000000000002"
        const val UNIT_ID = "10000000-0000-5000-8000-000000000003"
        const val MANIFEST_ID = "10000000-0000-5000-8000-000000000004"
        const val REPRESENTATION_ID = "10000000-0000-5000-8000-000000000005"
        const val GRANT_ID = "10000000-0000-5000-8000-000000000006"
        const val ANNOTATION_ID = "10000000-0000-5000-8000-000000000007"
        const val SENTINEL_ANNOTATION_ID = "10000000-0000-5000-8000-000000000008"

        val DEFAULT_ALLOWED_OPERATIONS = setOf(
            ContentOperation.DISPLAY,
            ContentOperation.OFFLINE_STORE,
            ContentOperation.EXPORT,
            ContentOperation.SYNC_BLOB,
            ContentOperation.ANNOTATE,
        )

        val FAILURE_TRIGGERS = listOf(
            FailureTrigger("metadata", "fail_backup_metadata", "content_transaction_metadata"),
            FailureTrigger("alias", "fail_backup_alias", "content_transaction_aliases"),
            FailureTrigger("migration", "fail_backup_migration", "content_transaction_migrations"),
            FailureTrigger("annotation", "fail_backup_annotation", "content_annotations"),
            FailureTrigger("content", "fail_backup_content", "content_publications"),
        )
    }
}
