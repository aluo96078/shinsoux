package dev.shinsou.kmp.sync.v3

import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import dev.shinsou.kmp.data.AppSnapshot
import dev.shinsou.kmp.data.SnapshotChange
import dev.shinsou.kmp.data.SnapshotMutationObserver
import dev.shinsou.kmp.domain.model.ExtensionRepo
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The twenty-fourth review (docs/architecture/0017 section 9.30). */
class SyncV3Round25Test {
    private val source = TestSourceKey.packageId to TestSourceKey.sourceId
    private val repoUrl = "https://plugins.example.org/repo"
    private val repo = ExtensionRepo(baseUrl = repoUrl, name = "R")

    private fun workHash(remoteId: String) = WorkKey(1, TestSourceKey.packageId, TestSourceKey.sourceId, remoteId).hash

    // ---- 1: what concerns the repositories waits for a library that has every stored edit --------------------------------------------------------

    @Test
    fun aRepositoryAddedWhileTheRescanRunsBetweenItsMarksAndItsPublicationStaysLiveAndTheScanReadsNothingBeforeItIsPublished() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = TestDevice(server, "A")
        try {
            a.signIn(register = true)
            assertTrue(a.sync())
            a.store.requestRescan()
            a.service.dirty.rescan.publishTimeoutMillis = 100 // the edit is published after the hook, which waits here
            var done: Boolean? = null
            a.service.onMarksStored = {
                a.service.onMarksStored = {}
                assertFalse(a.repository.currentSnapshot.extensionRepositories.any { it.baseUrl == repoUrl })
                assertEquals(RepoWant.Live, a.store.repoIntent(repoUrl)?.want)
                done = runBlocking { a.service.dirty.ensureSeeded() }
            }
            a.repository.upsertExtensionRepository(repo)
            assertEquals(false, done, "the scan did not read the library before the edit was in it (section 9.32)")
            assertEquals("0", a.store.meta(SyncV3Service.META_INITIAL_DONE))
            assertEquals(RepoWant.Live, a.store.repoIntent(repoUrl)?.want, "the new wish was not turned into none")
            assertTrue(a.sync())
            assertEquals("1", a.store.meta(SyncV3Service.META_INITIAL_DONE))
            assertEquals(RepoWant.Live, a.store.repoIntent(repoUrl)?.want)
            assertTrue(a.sync())
            assertTrue(server.accountRecords("alice").containsKey(SyncKinds.REPOSITORY to repoUrl), "and the repository went up")
        } finally {
            a.close()
        }
    }

    @Test
    fun aRepositoryDeletedHereWhoseIntentIsStillLiveBecomesNoneOnceTheScanReadsTheLibraryAndIsNeverUploaded() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = TestDevice(server, "A")
        try {
            a.signIn(register = true)
            a.repository.upsertExtensionRepository(repo)
            val live = assertNotNull(a.store.repoIntent(repoUrl))
            a.repository.deleteExtensionRepository(repoUrl)
            a.store.saveRepoIntent(live) // the write of "none" that failed
            a.store.requestRescan()
            a.store.noteEditInFlight(Long.MAX_VALUE) // an edit is stored and not published
            a.service.dirty.rescan.publishTimeoutMillis = 100
            assertFalse(a.service.dirty.ensureSeeded(), "nothing is read while it is, and the publication does not come")
            assertEquals(RepoWant.Live, a.store.repoIntent(repoUrl)?.want)
            a.store.clearEditInFlight()
            assertTrue(a.sync())
            assertTrue(a.store.repoIntent(repoUrl)?.want != RepoWant.Live, "the step was done by a cycle with no edit in flight")
            assertFalse(server.accountRecords("alice").containsKey(SyncKinds.REPOSITORY to repoUrl), "and nothing was uploaded")
        } finally {
            a.close()
        }
    }

    private fun TestDevice.blockIntentWrites() {
        driver.execute(null, "CREATE TRIGGER block_intent BEFORE INSERT ON sync3_repo_intent BEGIN SELECT RAISE(ABORT, 'blocked'); END", 0).value
    }

    private fun TestDevice.allowIntentWrites() {
        driver.execute(null, "DROP TRIGGER block_intent", 0).value
    }

    @Test
    fun aRepositoryNeverUploadedWhoseRenameCouldNotBeMarkedGoesUpWithTheNewNameAfterTheScan() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = TestDevice(server, "A")
        try {
            a.signIn(register = true)
            a.repository.upsertExtensionRepository(repo)
            val before = assertNotNull(a.store.repoIntent(repoUrl))
            a.blockIntentWrites()
            a.repository.upsertExtensionRepository(repo.copy(name = "Renamed", signingKeyFingerprint = "ab12")) // the marks fail, the edit stands
            assertEquals("0", a.store.meta(SyncV3Service.META_INITIAL_DONE))
            assertEquals(before, a.store.repoIntent(repoUrl), "nothing of it was written")
            a.allowIntentWrites()
            assertTrue(a.sync())
            val after = assertNotNull(a.store.repoIntent(repoUrl))
            assertEquals(RepoWant.Live, after.want)
            assertEquals(JsonPrimitive("Renamed"), after.name)
            assertEquals(JsonArray(listOf(JsonPrimitive("ab12"))), after.fingerprints)
            assertTrue(a.sync())
            val sent = server.accountRecords("alice")[SyncKinds.REPOSITORY to repoUrl]
            assertEquals(JsonPrimitive("Renamed"), sent?.fields?.get("name")?.value, "and the new name went up")
        } finally {
            a.close()
        }
    }

    @Test
    fun aRenameThatCameFromAnotherDeviceAndIsNotAppliedHereIsNotSentBackWhenTheAccountHoldsTheRepository() = runBlocking<Unit> {
        val a = TestDevice(FakeSyncServer(), "A")
        try {
            a.signIn(register = true)
            a.repository.upsertExtensionRepository(repo)
            assertTrue(a.sync())
            assertNotNull(a.store.loadRecord(SyncKinds.REPOSITORY, repoUrl), "the account holds it")
            val live = assertNotNull(a.store.repoIntent(repoUrl))
            val remote = live.copy(name = JsonPrimitive("RemoteName"), nameClock = live.nameClock + "z")
            a.store.saveRepoIntent(remote) // the account's rename, in the intent; the library here still says "R"
            a.store.requestRescan()
            assertTrue(a.service.dirty.ensureSeeded())
            assertEquals(remote, a.store.repoIntent(repoUrl), "a scan does not turn the library's older name into an edit")
        } finally {
            a.close()
        }
    }

    @Test
    fun aRescanDoesNotMoveARemovalFromTheAccountWhateverTheLibraryHas() = runBlocking<Unit> {
        val a = TestDevice(FakeSyncServer(), "A")
        try {
            a.signIn(register = true)
            val forgotten = RepositoryIntents.forgotten(null, repoUrl, "9999999999999-0000-ZZ")
            a.store.saveRepoIntent(forgotten)
            a.repository.upsertExtensionRepository(repo)
            a.store.saveRepoIntent(forgotten)
            a.store.requestRescan()
            assertTrue(a.service.dirty.ensureSeeded())
            assertEquals(forgotten, a.store.repoIntent(repoUrl))
        } finally {
            a.close()
        }
    }

    @Test
    fun anEditWhoseMarksCouldNotBeWrittenIsPublishedAndTheFallbackWorksNothingOut() = runBlocking<Unit> {
        val a = TestDevice(FakeSyncServer(), "A")
        try {
            a.signIn(register = true)
            val manga = a.repository.upsertManga(a.fixtures.manga("w1", "w1"))
            assertTrue(a.sync())
            // What the marks need to look up fails; so would anything the fallback worked out.
            a.driver.execute(null, "CREATE TRIGGER block_dirty BEFORE INSERT ON sync3_dirty BEGIN SELECT RAISE(ABORT, 'blocked'); END", 0).value
            a.driver.execute(null, "CREATE TRIGGER block_work BEFORE INSERT ON sync3_work_identity BEGIN SELECT RAISE(ABORT, 'blocked'); END", 0).value
            a.repository.toggleMangaFavorite(manga.id)
            assertFalse(a.repository.currentSnapshot.mangas.first { it.id == manga.id }.favorite, "the local edit is published")
            assertEquals("0", a.store.meta(SyncV3Service.META_INITIAL_DONE), "and a scan is asked for")
            assertNotNull(a.store.meta(SyncV3Service.META_ERROR))
            assertFalse(a.store.editInFlight(a.repository.currentSnapshot.revision), "the note ends with the publication")
        } finally {
            a.close()
        }
    }

    @Test
    fun anHttpsPublicRepositoryWhosePublisherIsNotPinnedIsNotUploaded() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = TestDevice(server, "A", initial = AppSnapshot(extensionRepositories = listOf(repo)), repositoriesSyncable = { emptySet() })
        try {
            a.signIn(register = true)
            assertTrue(a.sync())
            assertTrue(a.sync())
            assertFalse(server.accountRecords("alice").keys.any { it.first == SyncKinds.REPOSITORY }, "nothing about it is on the account")
        } finally {
            a.close()
        }
    }

    @Test
    fun anEditThatWasPublishedIsNotInFlightAnyMore() = runBlocking<Unit> {
        val a = TestDevice(FakeSyncServer(), "A")
        try {
            a.signIn(register = true)
            a.repository.createCategory("One")
            assertFalse(a.store.editInFlight(a.repository.currentSnapshot.revision))
            assertTrue(a.store.editInFlight(a.repository.currentSnapshot.revision - 1), "stored at the revision it published")
        } finally {
            a.close()
        }
    }

    @Test
    fun anEditThatWasNeverPublishedDoesNotHoldTheRescanOffAfterTheObserverIsInstalledAgain() = runBlocking<Unit> {
        val a = TestDevice(FakeSyncServer(), "A")
        try {
            a.signIn(register = true)
            a.store.noteEditInFlight(Long.MAX_VALUE)
            a.service.dirty.installObserver()
            assertFalse(a.store.editInFlight(a.repository.currentSnapshot.revision), "no edit is between its marks and its publication then")
        } finally {
            a.close()
        }
    }

    // ---- 2: nothing is promoted from a library that is behind the marks ---------------------------------------------------------------------------

    @Test
    fun aRemovalStoredAndNotPublishedIsNotPromotedAsLiveByACycleThatRunsThen() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = TestDevice(server, "A")
        try {
            a.signIn(register = true)
            val manga = a.repository.upsertManga(a.fixtures.manga("w1", "w1"))
            a.repository.upsertChapters(a.fixtures.chapters(manga.id, "w1", listOf("u1")))
            assertTrue(a.sync())
            var cycle: Boolean? = null
            a.service.onMarksStored = {
                a.service.onMarksStored = {}
                // The removal is marked, the library still has the title as a favorite: a cycle that promotes now must not use the marks up.
                cycle = runBlocking { a.sync() }
            }
            a.repository.toggleMangaFavorite(manga.id)
            assertEquals(false, cycle, "the cycle ended deferred")
            assertTrue(a.store.dirtyFor(SyncKinds.LIBRARY, mangaRef(manga.id)).any { it.field == DirtyEntry.DELETED_FIELD && it.aux == "true" }, "the removal is still marked")
            assertTrue(a.sync())
            val work = WorkKey(1, TestSourceKey.packageId, TestSourceKey.sourceId, "w1")
            val record = server.accountRecords("alice")[SyncKinds.LIBRARY to work.hash]
            assertTrue(record?.deleted?.value == true, "the account has the title removed")
        } finally {
            a.close()
        }
    }

    // ---- 3: a request for another scan stops the one under way, and the observer is there before the scan ------------------------------------------

    private suspend fun TestDevice.withFavorites(count: Int): List<Long> {
        val ids = (1..count).map { repository.upsertManga(fixtures.manga("w$it", "w$it")).id }
        store.deleteDirty(store.allDirty()) // nothing is marked: the rescan has all of it to do
        store.requestRescan()
        return ids
    }

    @Test
    fun aRequestForAnotherScanStopsTheOneUnderWayAndTheNextBeginsAtTheFirstBatch() = runBlocking<Unit> {
        val a = TestDevice(FakeSyncServer(), "A")
        try {
            a.signIn(register = true)
            a.withFavorites(450)
            val rescan = a.service.dirty.rescan
            val generation = a.store.rescanGeneration()
            rescan.afterBatch = { n -> if (n == 3) a.store.requestRescan() } // the last batch of titles; the rest and the end are still to do
            assertFalse(a.service.dirty.ensureSeeded(), "stopped")
            assertEquals("0", a.store.meta(SyncV3Service.META_INITIAL_DONE), "the old scan did not set initial_done over the new request")
            assertEquals(generation + 1, a.store.rescanGeneration())
            rescan.afterBatch = null
            assertTrue(a.service.dirty.ensureSeeded())
            assertEquals(4, rescan.batches, "the new scan began at the first batch")
            assertEquals("1", a.store.meta(SyncV3Service.META_INITIAL_DONE))
        } finally {
            a.close()
        }
    }

    @Test
    fun aCycleWhoseRescanWasStoppedEndsDeferredAndPromotesNothing() = runBlocking<Unit> {
        val a = TestDevice(FakeSyncServer(), "A")
        try {
            a.signIn(register = true)
            a.withFavorites(10)
            a.service.dirty.rescan.afterBatch = { a.store.requestRescan() }
            var promoted = false
            a.service.onBeforePromoteChunks = { promoted = true }
            assertFalse(a.sync(), "the cycle ended deferred")
            assertFalse(promoted, "and promoted nothing")
            a.service.onBeforePromoteChunks = {}
            a.service.dirty.rescan.afterBatch = null
            assertTrue(a.sync(), "the next one scans from the top and goes on")
            assertEquals("1", a.store.meta(SyncV3Service.META_INITIAL_DONE))
        } finally {
            a.close()
        }
    }

    @Test
    fun anEditThatCouldNotBeMarkedAsksForTheScanBeforeItIsPublishedAndTheScanCoversItOnceItIs() = runBlocking<Unit> {
        val a = TestDevice(FakeSyncServer(), "A")
        try {
            a.signIn(register = true)
            assertTrue(a.sync())
            val generation = a.store.rescanGeneration()
            a.service.onMarksStored = {
                a.service.onMarksStored = {}
                a.store.clearEditInFlight() // as if the transaction that wrote the note had been rolled back with the marks
                error("the marks could not be stored (injected)")
            }
            val inner = a.service.dirty.dirtyObserver
            a.service.dirty.removeObserver()
            a.service.dirty.rescan.publishTimeoutMillis = 100
            var beforePublication: Triple<String?, Boolean, Long>? = null
            var scanWhileInFlight: Boolean? = null
            a.repository.setMutationObserver(object : SnapshotMutationObserver {
                override suspend fun beforeCommit(previous: AppSnapshot, next: AppSnapshot, change: SnapshotChange) {
                    inner.beforeCommit(previous, next, change)
                    beforePublication = Triple(a.store.meta(SyncV3Service.META_INITIAL_DONE), a.store.editInFlight(previous.revision), a.store.rescanGeneration())
                    scanWhileInFlight = runBlocking { a.service.dirty.ensureSeeded() }
                }

                override suspend fun afterCommit(previous: AppSnapshot, next: AppSnapshot, change: SnapshotChange) = inner.afterCommit(previous, next, change)
            })
            a.repository.createCategory("One")
            assertEquals(Triple("0", true, generation + 1), beforePublication, "asked for, and noted as in flight, before it is published")
            assertEquals(false, scanWhileInFlight, "a scan then reads nothing")
            assertFalse(a.store.editInFlight(a.repository.currentSnapshot.revision), "the note ends as it is published")
            assertTrue(a.service.dirty.ensureSeeded(), "the scan that follows covers it")
            assertTrue(a.store.allDirty().any { it.kind == SyncKinds.CATEGORY }, "the edit is marked by it")
            assertNotNull(a.store.meta(SyncV3Service.META_ERROR))
        } finally {
            a.close()
        }
    }

    @Test
    fun anEditThatCouldNotBeMarkedAndWhoseRequestForTheScanCouldNotBeWrittenEitherIsNotPublished() = runBlocking<Unit> {
        val a = TestDevice(FakeSyncServer(), "A")
        try {
            a.signIn(register = true)
            assertTrue(a.sync())
            a.service.onMarksStored = {
                a.service.onMarksStored = {}
                error("the marks could not be stored (injected)")
            }
            a.driver.execute(null, "CREATE TRIGGER block_gen BEFORE INSERT ON sync3_meta WHEN NEW.k = 'rescan_gen' BEGIN SELECT RAISE(ABORT, 'blocked'); END", 0).value
            val before = a.repository.currentSnapshot
            val failed = runCatching { a.repository.createCategory("One") }.isFailure
            assertTrue(failed, "the edit fails")
            assertEquals(before.revision, a.repository.currentSnapshot.revision, "and was not published")
            assertEquals(before.categories.size, a.repository.currentSnapshot.categories.size)
            assertEquals("1", a.store.meta(SyncV3Service.META_INITIAL_DONE), "nothing of the request was written")
        } finally {
            a.close()
        }
    }

    @Test
    fun theObserverIsInstalledBeforeTheLibraryIsScannedWhenASessionIsRestored() = runBlocking<Unit> {
        val a = TestDevice(FakeSyncServer(), "A")
        try {
            a.signIn(register = true)
            val ids = a.withFavorites(450)
            a.service.dirty.removeObserver()
            // A restart: the observer is not there, and a scan that was half done is begun again from its first batch.
            a.service.dirty.rescan.afterBatch = { n -> if (n == 1) runBlocking { a.repository.toggleMangaFavorite(ids[0]) } }
            a.service.start()
            a.service.dirty.rescan.afterBatch = null
            val register = a.store.dirtyFor(SyncKinds.LIBRARY, mangaRef(ids[0])).single { it.field == DirtyEntry.DELETED_FIELD }
            assertEquals("true", register.aux, "the edit made during the scan is marked: the observer was there")
            assertEquals("1", a.store.meta(SyncV3Service.META_INITIAL_DONE))
        } finally {
            a.close()
        }
    }

    // ---- 4: the scan always goes on ------------------------------------------------------------------------------------------------------------

    @Test
    fun aScanWithAnEditInFlightAtEveryBatchWaitsForItsPublicationAndFinishesInTheSameRun() = runBlocking<Unit> {
        val a = TestDevice(FakeSyncServer(), "A")
        try {
            a.signIn(register = true)
            val ids = a.withFavorites(450)
            val rescan = a.service.dirty.rescan
            val threads = mutableListOf<Thread>()
            rescan.afterBatch = { n ->
                // The next edit is stored at once and published a moment after: the batch that follows has to wait for it, with nothing held.
                a.store.noteEditInFlight(a.repository.currentSnapshot.revision + 1)
                threads += kotlin.concurrent.thread { runBlocking { delay(100); a.repository.createCategory("progress $n") } }
            }
            assertTrue(a.service.dirty.ensureSeeded(), "the same run")
            rescan.afterBatch = null
            threads.forEach { it.join() }
            assertEquals("1", a.store.meta(SyncV3Service.META_INITIAL_DONE), "it finished")
            assertEquals(4, rescan.batches, "three of the titles (450 in 200s) and the categories, none of them done twice")
            assertTrue(rescan.largestBatch <= LibraryRescan.BATCH, "no batch holds the lock for more than ${LibraryRescan.BATCH} things")
            ids.forEach { id -> assertTrue(a.store.dirtyFor(SyncKinds.LIBRARY, mangaRef(id)).isNotEmpty(), "title $id is marked") }
        } finally {
            a.close()
        }
    }

    @Test
    fun aPublicationThatDoesNotComeEndsTheCycleAndTheNextScanBeginsAtTheTop() = runBlocking<Unit> {
        val a = TestDevice(FakeSyncServer(), "A")
        try {
            a.signIn(register = true)
            a.withFavorites(450)
            val rescan = a.service.dirty.rescan
            rescan.publishTimeoutMillis = 100
            rescan.afterBatch = { n -> if (n == 2) a.store.noteEditInFlight(Long.MAX_VALUE) }
            assertFalse(a.service.dirty.ensureSeeded(), "given up for this cycle")
            assertEquals("0", a.store.meta(SyncV3Service.META_INITIAL_DONE))
            assertEquals(2, rescan.batches)
            a.store.clearEditInFlight()
            rescan.afterBatch = null
            assertTrue(a.service.dirty.ensureSeeded())
            assertEquals(4, rescan.batches, "from the first batch")
        } finally {
            a.close()
        }
    }

    @Test
    fun aTitleRemovedBetweenBatchesIsNotBroughtBackByTheBatchesAfterIt() = runBlocking<Unit> {
        val a = TestDevice(FakeSyncServer(), "A")
        try {
            a.signIn(register = true)
            val ids = a.withFavorites(450)
            val last = ids.last()
            val rescan = a.service.dirty.rescan
            rescan.afterBatch = { n -> if (n == 1) runBlocking { a.repository.toggleMangaFavorite(last) } }
            a.service.dirty.ensureSeeded()
            rescan.afterBatch = null
            val register = a.store.dirtyFor(SyncKinds.LIBRARY, mangaRef(last)).single { it.field == DirtyEntry.DELETED_FIELD }
            assertEquals("true", register.aux, "the removal the user made stays a removal")
        } finally {
            a.close()
        }
    }

    // ---- 5: a descriptor scan that overflowed is not a done one when its sources come back ---------------------------------------------------------

    @Test
    fun comingBackToTheSourcesThatWereDoneBeforeAnOverflowDescribesEveryWorkAgain() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = TestDevice(server, "A")
        try {
            a.signIn(register = true)
            val other = "https://other.example.org/repo"
            val sourcesA = mapOf(source to SyncSourceInfo("Test Source", "zh", repoUrl))
            val sourcesB = mapOf(source to SyncSourceInfo("Test Source", "zh", other))
            a.resolveHost = { host -> if (host == "other.example.org") error("no network") else listOf("93.184.216.34") }
            a.sources = sourcesA
            val count = 1_001
            for (i in 1..count) a.repository.upsertManga(a.fixtures.manga("w$i", "w$i"))
            assertTrue(a.sync())
            assertTrue(a.sync())
            val doneA = assertNotNull(a.store.meta(SyncV3Service.META_DESCRIPTORS), "the sources A were described")
            a.sources = sourcesB
            assertTrue(a.sync())
            assertNull(a.store.meta(SyncV3Service.META_DESCRIPTORS), "B overflowed: A is not the done fingerprint any more, in the same transaction")
            assertNotNull(a.store.meta(SyncV3Service.META_DESCRIPTORS_SCAN))
            a.sources = sourcesA
            val before = server.pushAttempts.size
            assertTrue(a.sync())
            val described = server.pushAttempts.drop(before).sumOf { it.request.works.size }
            assertTrue(described >= count, "back on A every work is described again: $described")
            assertEquals(doneA, a.store.meta(SyncV3Service.META_DESCRIPTORS))
            assertNull(a.store.meta(SyncV3Service.META_DESCRIPTORS_SCAN))
        } finally {
            a.close()
        }
    }
}
