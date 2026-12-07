package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.contract.AccountPackage
import dev.shinsou.kmp.data.AppSnapshot
import dev.shinsou.kmp.domain.model.Category
import dev.shinsou.kmp.domain.model.ExtensionRepo
import dev.shinsou.kmp.domain.model.ReadingLocator
import dev.shinsou.kmp.domain.model.ThemeMode
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Cases of the review of docs/architecture/0017: what a full download that finds a record gone does to
 * the wish, how a full download ends when the account purged tombstones, the migration followed by the
 * reseed, a refusal that arrives after the wish changed, a record the account keeps incomplete, a
 * request over the size the server takes, the pending count, and the repository URLs of packages and works.
 */
class SyncV3RepositoryReviewTest {
    private val servers = ArrayList<FakeSyncServer>()

    private fun fakeServer(): FakeSyncServer = FakeSyncServer().also {
        it.repositoryGuard = ::isSyncableRepositoryUrl
        servers += it
    }

    @AfterTest
    fun noRepositoryLeftTheDevice() {
        servers.forEach { assertEquals(emptyList(), it.repositoryViolations.toList(), "what the server's guard objected to") }
    }

    private val repoUrl = "https://plugins.example.org/repo"
    private val repo = ExtensionRepo(baseUrl = repoUrl, name = "Example", signingKeyFingerprint = "ab12")
    private val pkg = AccountPackage(
        packageId = "zh.test~0123456789abcdef",
        repositoryUrl = repoUrl,
        name = "Test package",
        version = "1.2.0",
        versionCode = 12,
        signingKeyFingerprint = "ab12",
    )

    private fun now() = System.currentTimeMillis()

    private fun workHash(remoteId: String) = WorkKey(1, TestSourceKey.packageId, TestSourceKey.sourceId, remoteId).hash

    private suspend fun TestDevice.addTitle(remoteId: String, title: String, units: List<String>): Long {
        val manga = repository.upsertManga(fixtures.manga(remoteId, title))
        repository.upsertChapters(fixtures.chapters(manga.id, remoteId, units))
        return manga.id
    }

    private fun WirePushRequest.text() = SyncWireJson.encodeToString(WirePushRequest.serializer(), this)

    private val source = TestSourceKey.packageId to TestSourceKey.sourceId

    private fun repositoriesOnTheAccount(server: FakeSyncServer) =
        server.accountRecords("alice").filter { it.key.first == SyncKinds.REPOSITORY && it.value.isLive }.keys.map { it.second }

    // ---- 1: a full download that finds a record gone --------------------------------------------------

    @Test
    fun aRepositoryTheAccountRemovedAndPurgedBeforeThisDeviceSawItsTombstoneIsNotSentBack() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A", initial = AppSnapshot(extensionRepositories = listOf(repo)))
        try {
            a.signIn(register = true)
            assertTrue(a.sync())
            assertEquals(listOf(repoUrl), repositoriesOnTheAccount(server))
            // Another device removes it from the account while A is offline, and the cleanup purges the tombstone
            // before A ever pulls it: A's next pull is 410, and the full download that follows does not list the record.
            Thread.sleep(5)
            server.deleteRecord("alice", SyncKinds.REPOSITORY, repoUrl, "${now()}:0:other")
            server.purgeRecord("alice", SyncKinds.REPOSITORY, repoUrl)
            server.raiseFloor("alice")
            assertTrue(a.sync())
            assertTrue(server.goneCount > 0, "went through the resync")
            assertNull(a.store.loadRecord(SyncKinds.REPOSITORY, repoUrl), "the copy of the account is gone")
            assertNotNull(a.store.repoIntent(repoUrl)?.removedFloor, "but what it showed is remembered as a removal")
            assertTrue(a.sync())
            assertTrue(a.sync())
            assertEquals(emptyList(), repositoriesOnTheAccount(server), "the removal stands: the account is not given the repository back")
            assertEquals(0, a.store.pendingRepositoryCount(nowMillis = { now() }), "and it is not waiting either")
            assertEquals(RepoWant.Live, a.store.repoIntent(repoUrl)?.want, "this device still has it")

            a.repository.deleteExtensionRepository(repoUrl)
            a.repository.upsertExtensionRepository(repo) // adding it again is a new wish, newer than the removal
            assertTrue(a.sync())
            assertEquals(listOf(repoUrl), repositoriesOnTheAccount(server))
        } finally {
            a.close()
        }
    }

    // ---- 2: a full download over a floor -----------------------------------------------------------------

    @Test
    fun aFullDownloadFinishesWhenTheFloorStaysAboveItsFirstPageAndReachesThePush() = runBlocking<Unit> {
        val server = fakeServer()
        server.pageLimit = 1
        val a = TestDevice(server, "A", initial = AppSnapshot(extensionRepositories = listOf(repo)))
        try {
            a.signIn(register = true)
            assertTrue(a.sync())
            // Other devices' later activity, then a purge that puts the floor past every page cursor of a download from 0.
            (0 until 3).forEach { i ->
                val other = "https://other$i.example.org/repo"
                server.putRecord("alice", SyncKinds.REPOSITORY, other, mapOf("url" to JsonPrimitive(other)))
            }
            server.raiseFloor("alice")
            a.repository.upsertExtensionRepository(repo.copy(name = "Renamed"))
            assertTrue(a.sync(), "the cycle gets through the resync to its push")
            assertTrue(server.goneCount > 0, "the incremental pull was refused")
            assertTrue(server.fullDownloadPages > 0, "and the later pages of the full download said what they were")
            assertEquals(JsonPrimitive("Renamed"), server.accountRecords("alice").getValue(SyncKinds.REPOSITORY to repoUrl).fields.getValue("name").value)
        } finally {
            a.close()
        }
    }

    // ---- 3: the migration followed by the reseed ----------------------------------------------------------

    @Test
    fun aRemovalMarkOfTheFormatBeforeTheIntentsIsNotTurnedIntoARemovalFromTheAccount() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A", initial = AppSnapshot(extensionRepositories = listOf(repo)))
        try {
            a.signIn(register = true)
            assertTrue(a.sync())
            assertEquals(listOf(repoUrl), repositoriesOnTheAccount(server))
            // An earlier version that had a removal marked (deleting the repository here), and had not seeded the repositories at the current version yet.
            a.repository.deleteExtensionRepository(repoUrl)
            a.store.transaction {
                a.store.repoIntents().forEach { a.store.deleteRepoIntent(it.url) }
            }
            a.store.mark(listOf(DirtyEntry(SyncKinds.REPOSITORY, repositoryRef(repoUrl), DirtyEntry.DELETED_FIELD, "${now() + 10_000}:0:x", "true", repoUrl)))
            a.store.setMeta(SyncV3Service.META_REPO_INTENT_VERSION, null)
            a.store.setMeta(SyncV3Service.META_SEEDED_KINDS, "2")
            assertTrue(a.sync(), "migrated and reseeded in one start")
            assertTrue(a.store.repoIntent(repoUrl)?.want != RepoWant.Forget, "a repository deleted here is not forgotten by the account (section 9.28)")
            assertEquals(SyncV3Service.SEEDED_KINDS_VERSION, a.store.meta(SyncV3Service.META_SEEDED_KINDS))
            assertEquals(listOf(repoUrl), repositoriesOnTheAccount(server), "no tombstone went up: the account's record stays")
            assertEquals(0, a.store.dirtyRefCount(), "and the mark is gone")
        } finally {
            a.close()
        }
    }

    // ---- 4: a refusal that arrives after the wish changed -----------------------------------------------------

    @Test
    fun aRefusalOfAnOldRequestDoesNotParkTheRemovalMadeWhileItWasOnItsWay() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A", initial = AppSnapshot(extensionRepositories = listOf(repo)))
        try {
            a.signIn(register = true)
            assertTrue(a.sync())
            a.repository.upsertExtensionRepository(repo.copy(name = "Renamed")) // a change that goes up and is refused for good
            server.unknownKinds = setOf(SyncKinds.REPOSITORY)
            val before = server.repositoryPushes.size
            server.onPush = {
                if (server.repositoryPushes.size > before) {
                    // The user presses "remove from account" after the request left, before its answer is read.
                    a.store.saveRepoIntent(RepositoryIntents.forgotten(a.store.repoIntent(repoUrl), repoUrl, "${now() + 10_000}:0:x"))
                    server.onPush = null
                }
            }
            assertTrue(a.sync())
            assertEquals(RepoWant.Forget, a.store.repoIntent(repoUrl)?.want)
            assertNull(a.store.repoIntent(repoUrl)?.rejectReason, "the removal was not what the server refused")
            server.unknownKinds = emptySet()
            assertTrue(a.sync())
            assertEquals(emptyList(), repositoriesOnTheAccount(server), "the removal still goes out")
        } finally {
            a.close()
        }
    }

    // ---- 5: a record the account keeps incomplete ------------------------------------------------------------------

    @Test
    fun aLiveRecordTheAccountKeepsIncompleteBecauseOfItsClearIsNotSentEveryRound() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A", initial = AppSnapshot(extensionRepositories = listOf(repo)))
        try {
            a.signIn(register = true)
            // An older client left it live, with a clear newer than anything this device could add, and only its name.
            val cleared = "${now() - 1_000_000}:0:other"
            val after = "${now() - 900_000}:0:other"
            server.putState(
                "alice", SyncKinds.REPOSITORY, repoUrl,
                RecordState(
                    fields = mapOf("name" to FieldState(JsonPrimitive("Old"), after)),
                    deleted = DeletedRegister(false, after),
                    cleared = cleared,
                ),
            )
            // This device's wish is older than the clear (what the migration of an earlier version makes of an unknown clock).
            a.store.transaction {
                val intent = assertNotNull(a.store.repoIntent(repoUrl))
                val zero = "1:0:dev"
                a.store.saveRepoIntent(intent.copy(wantClock = zero, nameClock = zero, fingerprintsClock = zero, urlClock = zero))
            }
            assertTrue(a.sync())
            assertTrue(a.sync())
            assertTrue(a.sync())
            assertEquals(emptyList(), server.repositoryPushes.toList(), "sending it would change nothing on the account: never sent")
            assertEquals(0, a.store.pendingRepositoryCount(nowMillis = { now() }))
            // An edit made now is newer than the clear: it goes up, once.
            a.repository.upsertExtensionRepository(repo.copy(name = "Renamed"))
            assertTrue(a.sync())
            assertTrue(a.sync())
            assertEquals(1, server.repositoryPushes.size)
            assertEquals(JsonPrimitive("Renamed"), server.accountRecords("alice").getValue(SyncKinds.REPOSITORY to repoUrl).fields.getValue("name").value)
        } finally {
            a.close()
        }
    }

    // ---- 6: a request over the size the server takes -----------------------------------------------------------------

    @Test
    fun repositoriesWithLongAddressesAreSentInRequestsThatFitWhatTheServerTakes() = runBlocking<Unit> {
        val server = fakeServer()
        val filler = "x".repeat(1900)
        val repos = (0 until 400).map { ExtensionRepo(baseUrl = "https://r%04d.example.org/$filler".format(it), name = "Repo $it".padEnd(190, '.'), signingKeyFingerprint = "ab12") }
        val a = TestDevice(server, "A", initial = AppSnapshot(extensionRepositories = repos))
        try {
            a.signIn(register = true)
            assertTrue(a.sync(), "no request is refused for its size")
            assertEquals(repos.size, repositoriesOnTheAccount(server).size)
            assertTrue(server.pushBodyBytes.max() <= SyncV3Service.MAX_PUSH_BYTES + 1_000, "each body fits with room: ${server.pushBodyBytes}")
            assertTrue(server.pushBodyBytes.count { it > 1_000 } >= 2, "more than one request carried them: ${server.pushBodyBytes}")
        } finally {
            a.close()
        }
    }

    // ---- 7: the pending count and the push agree -------------------------------------------------------------------------

    @Test
    fun theCountOfWhatIsPendingFollowsTheWaitingTimesOfTheRefusalsAndTheGate() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A", initial = AppSnapshot(extensionRepositories = listOf(repo)))
        try {
            a.signIn(register = true)
            assertTrue(a.sync())
            a.repository.upsertExtensionRepository(repo.copy(name = "Renamed"))
            val wanted = assertNotNull(a.store.repoIntent(repoUrl))
            assertEquals(true, wanted.lastGate, "the last push asked the gate")
            assertEquals(1, a.store.pendingRepositoryCount(nowMillis = { now() }))
            fun count(intent: RepoIntent, at: Long = now()): Int {
                a.store.saveRepoIntent(intent)
                return a.store.pendingRepositoryCount(nowMillis = { at })
            }
            assertEquals(0, count(wanted.copy(rejectReason = "invalid_record", rejectedAt = now())), "refused for good: waits for an edit")
            assertEquals(0, count(wanted.copy(rejectReason = "clock_skew", rejectedAt = now())), "refused for a while")
            assertEquals(1, count(wanted.copy(rejectReason = "clock_skew", rejectedAt = now() - 11 * 60_000L)), "the waiting time is over: the push tries it again")
            assertEquals(0, count(wanted.copy(lastGate = null)), "a gate nobody asked about is not known to be allowed")
            assertEquals(0, count(wanted.copy(lastGate = false)))
            assertEquals(1, count(wanted))
        } finally {
            a.close()
        }
    }

    // ---- 8: the repository URLs of packages and works -----------------------------------------------------------------------

    @Test
    fun aPackageOfARepositoryThatMayNotLeaveTheDeviceIsNotUploadedUntilItIsPinned() = runBlocking<Unit> {
        val server = fakeServer()
        val pinned = HashSet<String>()
        val http = "http://10.0.0.2:8080/repo"
        val a = TestDevice(server, "A", repositorySyncable = { it in pinned })
        server.repositoryGuard = { it in pinned }
        try {
            a.signIn(register = true)
            a.service.packagesChanged(listOf(pkg, pkg.copy(packageId = "zh.local~0123456789abcdef", repositoryUrl = http)))
            assertTrue(a.sync())
            assertTrue(server.accountRecords("alice").keys.none { it.first == SyncKinds.PACKAGE }, "neither the http one nor the unpinned https one")
            pinned += repoUrl
            assertTrue(a.sync())
            assertEquals(setOf(pkg.packageId), server.accountRecords("alice").keys.filter { it.first == SyncKinds.PACKAGE }.map { it.second }.toSet(), "pinned: it goes, whole")
            assertEquals(JsonPrimitive(repoUrl), server.accountRecords("alice").getValue(SyncKinds.PACKAGE to pkg.packageId).fields.getValue("repositoryUrl").value)
            assertEquals(0, a.service.state.value.pendingCount, "what can never go up is not waiting")
        } finally {
            a.close()
        }
    }

    @Test
    fun aWorkNamesItsRepositoryOnlyWhenThatRepositoryMayLeaveTheDevice() = runBlocking<Unit> {
        val server = fakeServer()
        val pinned = HashSet<String>()
        val httpRepo = "http://10.0.0.2:8080/index.json"
        val a = TestDevice(server, "A", repositorySyncable = { it in pinned })
        server.repositoryGuard = { it in pinned }
        val source = TestSourceKey.packageId to TestSourceKey.sourceId
        try {
            a.signIn(register = true)
            a.sources = mapOf(source to SyncSourceInfo("Test Source", "zh", httpRepo))
            val first = a.repository.upsertManga(a.fixtures.manga("w1", "First"))
            a.repository.upsertChapters(a.fixtures.chapters(first.id, "w1", listOf("c1")))
            assertTrue(a.sync())
            val hash1 = WorkKey(1, TestSourceKey.packageId, TestSourceKey.sourceId, "w1").hash
            val sent = assertNotNull(server.accountWork("alice", hash1), "the title itself went up")
            assertEquals("Test Source", sent.sourceName)
            assertNull(sent.repositoryUrl, "http: not named")

            a.sources = mapOf(source to SyncSourceInfo("Test Source", "zh", repoUrl))
            assertTrue(a.sync())
            assertNull(server.accountWork("alice", hash1)?.repositoryUrl, "https but not pinned: not named")

            pinned += repoUrl
            val second = a.repository.upsertManga(a.fixtures.manga("w2", "Second"))
            a.repository.upsertChapters(a.fixtures.chapters(second.id, "w2", listOf("c1")))
            assertTrue(a.sync())
            val hash2 = WorkKey(1, TestSourceKey.packageId, TestSourceKey.sourceId, "w2").hash
            assertEquals(repoUrl, server.accountWork("alice", hash2)?.repositoryUrl, "pinned: named")
        } finally {
            a.close()
        }
    }


    // ---- the review that followed -------------------------------------------------------------------------------------

    @Test
    fun theEndOfAFullDownloadIsAtTheFloorSoThePushThatFollowsIsNotRefused() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A", initial = AppSnapshot(extensionRepositories = listOf(repo)))
        try {
            a.signIn(register = true)
            assertTrue(a.sync())
            // The highest seqs of the account belonged to a record that was removed and purged: nothing lives above the floor.
            val other = "https://other.example.org/repo"
            server.putRecord("alice", SyncKinds.REPOSITORY, other, mapOf("url" to JsonPrimitive(other)))
            server.deleteRecord("alice", SyncKinds.REPOSITORY, other, "${now()}:0:other")
            server.purgeRecord("alice", SyncKinds.REPOSITORY, other)
            server.raiseFloor("alice")
            a.repository.upsertExtensionRepository(repo.copy(name = "Renamed"))
            assertTrue(a.sync(), "the full download of the resync ends at the floor, and the push goes through")
            assertTrue(server.goneCount > 0, "went through the resync")
            assertEquals(1, server.goneCount, "and only once")
            assertEquals(JsonPrimitive("Renamed"), server.accountRecords("alice").getValue(SyncKinds.REPOSITORY to repoUrl).fields.getValue("name").value)
        } finally {
            a.close()
        }
    }

    @Test
    fun aFullDownloadAfterAMigrationRemovesWhatOtherDevicesDeletedBeforeThisOneSawIt() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A")
        val b = TestDevice(server, "B")
        try {
            a.addTitle("book-6", "Six", listOf("u1"))
            a.addTitle("book-7", "Seven", listOf("u1"))
            a.signIn(register = true)
            assertTrue(a.sync())
            b.signIn()
            assertTrue(b.sync())
            assertEquals(2, b.repository.currentSnapshot.mangas.count { it.favorite })
            // Another device deleted book-6, the tombstone was purged before B saw it, and the floor passed B's cursor.
            a.addTitle("book-extra", "Extra", listOf("u1"))
            assertTrue(a.sync())
            server.deleteRecord("alice", SyncKinds.LIBRARY, workHash("book-6"), "${now()}:0:other")
            server.purgeRecord("alice", SyncKinds.LIBRARY, workHash("book-6"))
            server.raiseFloor("alice")
            // B is upgraded: its copy of the repositories is rebuilt by a download from the start, which no 410 announced.
            b.store.setMeta(SyncV3Service.META_REPO_MIRROR_COMPLETE, null)
            assertTrue(b.sync())
            assertEquals(0, server.goneCount, "no 410: the old cursor was never asked")
            assertTrue(server.fullPulls >= 3)
            assertEquals(listOf("Extra", "Seven"), b.repository.currentSnapshot.mangas.filter { it.favorite }.map { it.title }.sorted())
        } finally {
            a.close(); b.close()
        }
    }

    @Test
    fun packagesTheGateHoldsBackDoNotTakeTheFirstBatchOfTheQueue() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A", repositorySyncable = { false })
        server.repositoryGuard = { false }
        try {
            a.signIn(register = true)
            val held = (0 until 2 * SyncV3Service.MAX_PUSH_RECORDS + 10).map { pkg.copy(packageId = "zh.p%04d~0123456789abcdef".format(it)) }
            a.service.packagesChanged(held)
            a.repository.updateSettings { it.copy(appearance = it.appearance.copy(theme = ThemeMode.DARK)) }
            assertTrue(a.sync())
            assertNotNull(server.accountRecords("alice")[SyncKinds.SETTING to "appearance.theme"], "the setting behind them went up")
            assertTrue(server.accountRecords("alice").keys.none { it.first == SyncKinds.PACKAGE })
            assertEquals(0, a.service.state.value.pendingCount, "the gate refused their repository: nothing the user can do is waiting")
        } finally {
            a.close()
        }
    }

    @Test
    fun packagesTheGateHoldsBackDoNotSpendTheSizeBudgetOfTheRequest() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A", repositorySyncable = { false })
        server.repositoryGuard = { false }
        try {
            a.signIn(register = true)
            val long = "https://unpinned.example.org/" + "x".repeat(1_900)
            // Fewer than a batch holds, but more than the size budget of a request: the budget is not theirs to spend.
            val held = (0 until 400).map { pkg.copy(packageId = "zh.p%04d~0123456789abcdef".format(it), repositoryUrl = long) }
            a.service.packagesChanged(held)
            a.repository.updateSettings { it.copy(appearance = it.appearance.copy(theme = ThemeMode.DARK)) }
            assertTrue(a.sync())
            assertNotNull(server.accountRecords("alice")[SyncKinds.SETTING to "appearance.theme"])
            assertTrue(server.accountRecords("alice").keys.none { it.first == SyncKinds.PACKAGE })
            assertEquals(1, server.pushAttempts.count { it.request.records.isNotEmpty() }, "the rest went in one request: what is held back spends none of its budget")
        } finally {
            a.close()
        }
    }

    @Test
    fun anAddressThatTheTrustLayerReducesIsNotUploadedWhateverTheGateSays() = runBlocking<Unit> {
        val server = fakeServer()
        val secret = "https://example.org/repo/index.json?token=private"
        val plain = "https://example.org/repo"
        val repos = listOf(ExtensionRepo(baseUrl = secret, name = "Secret"), ExtensionRepo(baseUrl = plain, name = "Plain"))
        // A gate that pins by the reduced address says yes to both, as the trust layer's key does.
        val a = TestDevice(server, "A", initial = AppSnapshot(extensionRepositories = repos), repositorySyncable = { true })
        server.repositoryGuard = { true }
        try {
            a.signIn(register = true)
            a.sources = mapOf(source to SyncSourceInfo("Test Source", "zh", secret))
            a.addTitle("w-secret", "Secret title", listOf("u1"))
            a.service.packagesChanged(listOf(pkg.copy(repositoryUrl = secret), pkg.copy(packageId = "zh.plain~0123456789abcdef", repositoryUrl = plain)))
            assertTrue(a.sync())
            assertTrue(a.sync())
            assertTrue(server.pushAttempts.isNotEmpty())
            server.pushAttempts.forEach { assertFalse("token=private" in it.request.text(), "a push carried the query") }
            assertEquals(listOf(plain), repositoriesOnTheAccount(server), "the repository record of the plain one went, the other did not")
            assertEquals(setOf("zh.plain~0123456789abcdef"), server.accountRecords("alice").keys.filter { it.first == SyncKinds.PACKAGE }.map { it.second }.toSet())
            assertNull(server.accountWork("alice", workHash("w-secret"))?.repositoryUrl)
            listOf("https://example.org/repo/", "https://example.org/repo/index.json", "https://example.org/repo#top", "https://u:p@example.org/repo")
                .forEach { assertFalse(isSyncableRepositoryUrl(it), it) }
            assertTrue(isSyncableRepositoryUrl(plain))
        } finally {
            a.close()
        }
    }

    @Test
    fun aRetryAfter401OfAPushIsMadeFromWhatIsTrueThenAndTheGuardLooksAtEveryAttempt() = runBlocking<Unit> {
        val server = fakeServer()
        val pinned = hashSetOf(repoUrl)
        val a = TestDevice(server, "A", repositorySyncable = { it in pinned })
        server.repositoryGuard = { it in pinned }
        try {
            a.signIn(register = true)
            a.sources = mapOf(source to SyncSourceInfo("Test Source", "zh", repoUrl))
            a.addTitle("w1", "One", listOf("u1"))
            a.service.packagesChanged(listOf(pkg))
            // The first attempt goes out with the pin in place and is answered 401; the pin is released before the retry is made.
            server.onPushAttempt = {
                server.expireAccessTokens()
                pinned.clear()
                server.onPushAttempt = null
            }
            assertTrue(a.sync())
            val attempts = server.pushAttempts.toList()
            val first = attempts[0]
            val retry = attempts[1]
            assertTrue(first.unauthorized)
            assertFalse(retry.unauthorized)
            assertTrue(first.request.records.any { it.kind == SyncKinds.PACKAGE }, "the first carried the package: it was allowed then")
            assertTrue(first.request.works.any { it.repositoryUrl == repoUrl }, "and the work named its repository")
            assertTrue(retry.request.records.none { it.kind == SyncKinds.PACKAGE }, "the retry holds the package back")
            assertTrue(retry.request.works.isNotEmpty() && retry.request.works.all { it.repositoryUrl == null }, "the work goes, without its repository")
            assertTrue(retry.request.records.any { it.kind == SyncKinds.LIBRARY }, "the rest of the push went")
            assertTrue(server.accountRecords("alice").keys.none { it.first == SyncKinds.PACKAGE })
            pinned += repoUrl
            assertTrue(a.sync())
            assertTrue(server.accountRecords("alice").keys.any { it.first == SyncKinds.PACKAGE }, "pinned again: the package goes")
        } finally {
            a.close()
        }
    }

    @Test
    fun aRepositoryRecordRetriedAfter401IsMadeFromWhatIsTrueThen() = runBlocking<Unit> {
        val server = fakeServer()
        val pinned = hashSetOf(repoUrl)
        val a = TestDevice(server, "A", initial = AppSnapshot(extensionRepositories = listOf(repo)), repositorySyncable = { it in pinned })
        server.repositoryGuard = { it in pinned }
        try {
            a.signIn(register = true)
            server.onPushAttempt = {
                if (server.pushAttempts.last().request.records.any { it.kind == SyncKinds.REPOSITORY }) {
                    server.expireAccessTokens()
                    pinned.clear()
                    server.onPushAttempt = null
                }
            }
            assertTrue(a.sync())
            val withRepository = server.pushAttempts.filter { attempt -> attempt.request.records.any { it.kind == SyncKinds.REPOSITORY } }
            assertEquals(1, withRepository.size, "only the first attempt carried it")
            assertTrue(withRepository.single().unauthorized)
            assertEquals(emptyList(), repositoriesOnTheAccount(server))
            assertEquals(RepoWant.Live, a.store.repoIntent(repoUrl)?.want, "the wish is kept for when it is pinned")
        } finally {
            a.close()
        }
    }

    // ---- the third review ---------------------------------------------------------------------------------------------

    /** A device from before the intents, as it stands after a sync: its copy of the account with a rename not sent, and no mirror flag (that version had none). */
    private suspend fun TestDevice.leaveAsVersionBeforeTheIntents() {
        val pulled = assertNotNull(store.loadRecord(SyncKinds.REPOSITORY, repoUrl))
        repository.upsertExtensionRepository(repo.copy(name = "Renamed"))
        store.transaction {
            store.repoIntents().forEach { store.deleteRepoIntent(it.url) }
            store.saveRecord(pulled.copy(state = pulled.state.copy(fields = pulled.state.fields + ("name" to LwwMerge.LocalField(JsonPrimitive("Renamed"), "${now() + 10}:0:x", dirty = true)))))
        }
        store.mark(listOf(DirtyEntry(SyncKinds.REPOSITORY, repositoryRef(repoUrl), "name", "${now() + 10}:0:x")))
        store.setMeta(SyncV3Service.META_REPO_INTENT_VERSION, null)
        store.setMeta(SyncV3Service.META_REPO_MIRROR_COMPLETE, null)
    }

    @Test
    fun aVersionFromBeforeTheIntentsKeepsItsCopyOfTheAccountAndDownloadsNothing() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A", initial = AppSnapshot(extensionRepositories = listOf(repo)))
        try {
            a.signIn(register = true)
            val seed = "https://seed.example.org/repo"
            server.putRecord("alice", SyncKinds.REPOSITORY, seed, mapOf("url" to JsonPrimitive(seed))) // so the cursor is above 0
            assertTrue(a.sync())
            a.leaveAsVersionBeforeTheIntents()
            val downloads = server.fullPulls
            assertTrue(a.sync())
            assertEquals(downloads, server.fullPulls, "no request from the start: the copy it kept is the mirror")
            assertFalse(a.resyncOwed())
            assertEquals("1", a.store.meta(SyncV3Service.META_REPO_MIRROR_COMPLETE))
            assertEquals(JsonPrimitive("Renamed"), server.accountRecords("alice").getValue(SyncKinds.REPOSITORY to repoUrl).fields.getValue("name").value, "and the rename went up in that cycle")
        } finally {
            a.close()
        }
    }

    @Test
    fun theMigrationOfAVersionFromBeforeTheIntentsDownloadsNothingFromTheStartOnAnOldServerEither() = runBlocking<Unit> {
        val server = fakeServer()
        server.legacyFloorServer = true
        server.pageLimit = 1
        val a = TestDevice(server, "A", initial = AppSnapshot(extensionRepositories = listOf(repo)))
        try {
            a.signIn(register = true)
            (0 until 3).forEach { i ->
                val other = "https://other$i.example.org/repo"
                server.putRecord("alice", SyncKinds.REPOSITORY, other, mapOf("url" to JsonPrimitive(other)))
            }
            assertTrue(a.sync())
            a.leaveAsVersionBeforeTheIntents()
            // Tombstones were purged since: a download from the start in pages would be refused on its second page by this server.
            server.putRecord("alice", SyncKinds.REPOSITORY, "https://later.example.org/repo", mapOf("url" to JsonPrimitive("https://later.example.org/repo")))
            val downloads = server.fullPulls
            assertTrue(a.sync())
            assertEquals(downloads, server.fullPulls)
            assertEquals(0, server.goneCount)
            assertEquals(JsonPrimitive("Renamed"), server.accountRecords("alice").getValue(SyncKinds.REPOSITORY to repoUrl).fields.getValue("name").value)
        } finally {
            a.close()
        }
    }

    @Test
    fun aDownloadThatStoppedHalfWayIsDoneAgainFromTheStartAndPrunesThen() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A")
        val b = TestDevice(server, "B")
        try {
            a.addTitle("book-6", "Six", listOf("u1"))
            a.addTitle("book-7", "Seven", listOf("u1"))
            a.signIn(register = true)
            assertTrue(a.sync())
            b.signIn()
            assertTrue(b.sync())
            server.deleteRecord("alice", SyncKinds.LIBRARY, workHash("book-6"), "${now()}:0:other")
            server.purgeRecord("alice", SyncKinds.LIBRARY, workHash("book-6"))
            server.raiseFloor("alice")
            server.pageLimit = 1
            var armed = true
            var downloading = false
            server.onFullPull = { downloading = true }
            server.onPull = { since ->
                if (since > 0 && armed && downloading) {
                    armed = false
                    throw java.io.IOException("the connection dropped after the first page")
                }
            }
            assertFalse(b.sync(), "the download stopped after its first page")
            server.onFullPull = null
            assertTrue(b.resyncOwed(), "the marker is still there")
            assertTrue(b.repository.currentSnapshot.mangas.any { it.title == "Six" })
            val downloads = server.fullPulls
            assertTrue(b.sync())
            assertEquals(downloads + 1, server.fullPulls, "done again from the start, though the cursor had moved on")
            assertFalse(b.resyncOwed())
            assertEquals(listOf("Seven"), b.repository.currentSnapshot.mangas.filter { it.favorite }.map { it.title })
        } finally {
            a.close(); b.close()
        }
    }

    @Test
    fun theDownloadOfAClockCorrectionPrunesAsAResyncDoes() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A")
        try {
            a.addTitle("book-6", "Six", listOf("u1"))
            a.signIn(register = true)
            assertTrue(a.sync())
            // Removed elsewhere and purged behind this device's cursor: no 410 will ever tell it.
            server.deleteRecord("alice", SyncKinds.LIBRARY, workHash("book-6"), "${now()}:0:other")
            server.purgeRecord("alice", SyncKinds.LIBRARY, workHash("book-6"))
            // Edits made while the device time was ahead: the clock is corrected by a download of the whole account.
            a.clockOffsetMillis = 2L * 24 * 60 * 60_000
            a.addTitle("book-8", "Eight", listOf("u1"))
            a.clockOffsetMillis = 0L
            val downloads = server.fullPulls
            a.sync()
            assertEquals(downloads + 1, server.fullPulls, "the correction downloaded from the start")
            assertFalse(a.resyncOwed())
            assertEquals(listOf("Eight"), a.repository.currentSnapshot.mangas.filter { it.favorite }.map { it.title })
        } finally {
            a.close()
        }
    }

    @Test
    fun anEditMadeWhileTheDownloadIsOnItsWayIsNotPrunedAway() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A")
        val b = TestDevice(server, "B")
        try {
            a.signIn(register = true)
            val reading = a.repository.createCategory("Reading")
            assertTrue(a.sync())
            b.signIn()
            assertTrue(b.sync())
            val mine = b.repository.currentSnapshot.categories.single { it.name == "Reading" }
            val key = assertNotNull(b.store.categoryUuid(mine.id))
            a.repository.deleteCategory(reading.id)
            assertTrue(a.sync())
            server.purgeRecord("alice", SyncKinds.CATEGORY, key)
            server.raiseFloor("alice")
            server.onFullPull = {
                // B renames it while its download is on the way: the mark is not a record yet when the download ends.
                runBlocking { b.repository.renameCategory(mine.id, "Renamed") }
                server.onFullPull = null
            }
            assertTrue(b.sync())
            assertTrue(b.sync(), "the cycle after promotes the mark with the newest snapshot")
            assertTrue(server.goneCount > 0, "through the resync")
            assertEquals("Renamed", b.repository.currentSnapshot.categories.firstOrNull { it.id == mine.id }?.name, "the category is still here")
            assertEquals(key, b.store.categoryUuid(mine.id), "its binding is kept")
            assertEquals(JsonPrimitive("Renamed"), server.accountRecords("alice").getValue(SyncKinds.CATEGORY to key).fields.getValue("name").value, "and the rename went up")
        } finally {
            a.close(); b.close()
        }
    }

    @Test
    fun aPurgeBetweenTwoPagesOfTheDownloadStartsItOver() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A")
        val b = TestDevice(server, "B")
        try {
            a.addTitle("book-6", "Six", listOf("u1"))
            a.addTitle("book-7", "Seven", listOf("u1"))
            a.signIn(register = true)
            assertTrue(a.sync())
            b.signIn()
            assertTrue(b.sync())
            val other = "https://other.example.org/repo"
            server.putRecord("alice", SyncKinds.REPOSITORY, other, mapOf("url" to JsonPrimitive(other)))
            server.raiseFloor("alice") // B's next pull is refused: its download of the whole account begins
            server.pageLimit = 1
            var removed: Pair<String, String>? = null
            var downloading = false
            server.onFullPull = { downloading = true }
            server.onPull = { since ->
                if (since > 0 && removed == null && downloading) {
                    // Between page one and page two: the record page one listed is removed and purged.
                    val (kind, rest) = server.pulledRecords.last().substringBefore('@').split(':', limit = 2)
                    removed = kind to rest
                    server.deleteRecord("alice", kind, rest, "${now()}:0:other")
                    server.purgeRecord("alice", kind, rest)
                    server.raiseFloor("alice")
                }
            }
            assertTrue(b.sync())
            val (kind, key) = assertNotNull(removed)
            assertNull(b.store.loadRecord(kind, key), "the download was started over, and no longer lists what page one saw")
            assertFalse(b.resyncOwed())
        } finally {
            a.close(); b.close()
        }
    }

    @Test
    fun aFirstAddRefusedBy410IsSentAgainByTheResyncOfTheSameCycle() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A", initial = AppSnapshot(extensionRepositories = listOf(repo)))
        try {
            a.signIn(register = true)
            val seed = "https://seed.example.org/repo"
            server.putRecord("alice", SyncKinds.REPOSITORY, seed, mapOf("url" to JsonPrimitive(seed)))
            server.onPush = {
                if (server.repositoryPushes.isNotEmpty()) {
                    // The floor passes the cursor of A between its pull and its push.
                    server.putRecord("alice", SyncKinds.REPOSITORY, "https://seed2.example.org/repo", mapOf("url" to JsonPrimitive("https://seed2.example.org/repo")))
                    server.raiseFloor("alice")
                    server.onPush = null
                }
            }
            assertTrue(a.sync())
            assertEquals(1, server.goneCount, "the push was refused once")
            assertTrue(repoUrl in repositoriesOnTheAccount(server), "and the resync of the same cycle sent it again: it was not taken as removed")
        } finally {
            a.close()
        }
    }

    @Test
    fun aRepositorySkippedWhenA401IsRetriedGoesUpOnceItIsPinnedAgain() = runBlocking<Unit> {
        val server = fakeServer()
        val second = "https://second.example.org/repo"
        val pinned = hashSetOf(repoUrl, second)
        val a = TestDevice(
            server, "A",
            initial = AppSnapshot(extensionRepositories = listOf(repo, ExtensionRepo(baseUrl = second, name = "Second", signingKeyFingerprint = "cd34"))),
            repositorySyncable = { it in pinned },
        )
        server.repositoryGuard = { it in pinned }
        try {
            a.signIn(register = true)
            server.onPushAttempt = {
                if (server.pushAttempts.last().request.records.any { it.kind == SyncKinds.REPOSITORY }) {
                    server.expireAccessTokens()
                    pinned -= second
                    server.onPushAttempt = null
                }
            }
            assertTrue(a.sync())
            assertTrue(repoUrl in repositoriesOnTheAccount(server))
            assertFalse(second in repositoriesOnTheAccount(server))
            assertEquals(RepoWant.Live, a.store.repoIntent(second)?.want, "its wish is kept")
            // A download of the whole account that does not list it does not make it removed: nothing was recorded of the skipped try.
            server.putRecord("alice", SyncKinds.REPOSITORY, "https://seed.example.org/repo", mapOf("url" to JsonPrimitive("https://seed.example.org/repo")))
            server.raiseFloor("alice")
            assertTrue(a.sync())
            pinned += second
            assertTrue(a.sync())
            assertTrue(second in repositoriesOnTheAccount(server), "pinned again: it goes up")
        } finally {
            a.close()
        }
    }

    @Test
    fun aRefusedRecordWhoseWaitIsOverIsNotSkippedBecauseHeldBackPackagesFilledTheOtherQueue() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A", repositorySyncable = { false })
        server.repositoryGuard = { false }
        try {
            a.signIn(register = true)
            a.addTitle("book-6", "Six", listOf("u1"))
            assertTrue(a.sync())
            val library = assertNotNull(a.store.loadRecord(SyncKinds.LIBRARY, workHash("book-6")))
            // An edit that was refused a while ago and is due again; it sorts before every package.
            val due = library.copy(
                state = library.state.copy(fields = library.state.fields + ("addedAt" to LwwMerge.LocalField(JsonPrimitive(42), "${now()}:0:x", dirty = true))),
                rejectReason = "no_result",
                rejectedAt = now() - 11 * 60_000L,
            )
            a.store.saveRecord(due)
            val held = (0 until SyncV3Service.MAX_PUSH_RECORDS + 10).map { pkg.copy(packageId = "zh.p%04d~0123456789abcdef".format(it)) }
            a.service.packagesChanged(held)
            assertTrue(a.sync())
            assertEquals(JsonPrimitive(42), server.accountRecords("alice").getValue(SyncKinds.LIBRARY to workHash("book-6")).fields.getValue("addedAt").value)
        } finally {
            a.close()
        }
    }

    // ---- the fourth review --------------------------------------------------------------------------------------------

    @Test
    fun anAcceptedTradeoffARepositoryWhoseFirstPushWasLostIsAddedBackWhenTheAccountRemovedAndPurgedItBeforeTheDownload() = runBlocking<Unit> {
        // Documented in docs/architecture/0017 (section 9.10): nothing is remembered of a push whose answer never came
        // (as before the intents), so this is the one way a removal by another device is undone. The address was
        // allowed to go up in the first place (https, pinned), so nothing leaks that was not already allowed.
        val server = fakeServer()
        val a = TestDevice(server, "A", initial = AppSnapshot(extensionRepositories = listOf(repo)))
        try {
            a.signIn(register = true)
            val seed = "https://seed.example.org/repo"
            server.putRecord("alice", SyncKinds.REPOSITORY, seed, mapOf("url" to JsonPrimitive(seed))) // so the cursor of A is above 0
            server.onPush = {
                if (server.repositoryPushes.isNotEmpty()) {
                    server.loseNextPushResponse = true
                    server.onPush = null
                }
            }
            assertFalse(a.sync(), "the account took it, the answer never came")
            server.deleteRecord("alice", SyncKinds.REPOSITORY, repoUrl, "${now() + 1_000}:0:other")
            server.purgeRecord("alice", SyncKinds.REPOSITORY, repoUrl)
            server.raiseFloor("alice")
            assertTrue(a.sync())
            assertTrue(server.goneCount > 0, "through the resync")
            assertTrue(repoUrl in repositoriesOnTheAccount(server), "put back: the wish was never answered, and the download does not list it")
        } finally {
            a.close()
        }
    }

    /** 100 settings of about 10 KB each: more than one request holds. */
    private fun TestDevice.queueBigSettings(prefix: String, reject: Boolean = false) {
        val filler = "x".repeat(10_000)
        repeat(100) { i ->
            store.saveRecord(
                StoredRecord(
                    SyncKinds.SETTING,
                    "%s.%03d".format(prefix, i),
                    state = LwwMerge.LocalState(mapOf("value" to LwwMerge.LocalField(JsonPrimitive(filler), "${now()}:$i:x", dirty = true))),
                    rejectReason = "no_result".takeIf { reject },
                    rejectedAt = (now() - 11 * 60_000L).takeIf { reject },
                ),
            )
        }
    }

    private fun settingsOnTheAccount(server: FakeSyncServer, prefix: String) =
        server.accountRecords("alice").keys.count { it.first == SyncKinds.SETTING && it.second.startsWith("$prefix.") }

    @Test
    fun theSizeBudgetCuttingTheFreshQueueShortDoesNotBreakTheRound() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A")
        try {
            a.signIn(register = true)
            a.queueBigSettings("big")
            assertTrue(a.sync())
            assertEquals(100, settingsOnTheAccount(server, "big"), "all of it went, in more than one request")
            assertTrue(server.pushAttempts.count { it.request.records.isNotEmpty() } >= 2)
        } finally {
            a.close()
        }
    }

    @Test
    fun theSizeBudgetCuttingTheQueueShortAfterA401ReassemblyAndWithDueRecordsToo() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A")
        try {
            a.signIn(register = true)
            a.queueBigSettings("big")
            a.queueBigSettings("zdue", reject = true).also { /* the refused ones sort after the fresh ones, and are due */ }
            server.onPushAttempt = {
                server.expireAccessTokens()
                server.onPushAttempt = null
            }
            assertTrue(a.sync())
            assertEquals(100, settingsOnTheAccount(server, "big"))
            assertEquals(100, settingsOnTheAccount(server, "zdue"), "the due records went as well")
            assertTrue(server.pushAttempts.first().unauthorized)
        } finally {
            a.close()
        }
    }

    @Test
    fun theGateIsAskedOnceForEverythingATryMayName() = runBlocking<Unit> {
        val server = fakeServer()
        val second = "https://second.example.org/repo"
        val asked = ArrayList<Set<String>>()
        val pinned = hashSetOf(repoUrl, second)
        val a = TestDevice(
            server, "A",
            initial = AppSnapshot(extensionRepositories = listOf(repo, ExtensionRepo(baseUrl = second, name = "Second", signingKeyFingerprint = "cd34"))),
            repositoriesSyncable = { urls ->
                asked += urls
                urls.filterTo(HashSet()) { it in pinned }
            },
        )
        server.repositoryGuard = { true }
        try {
            a.signIn(register = true)
            a.sources = mapOf(source to SyncSourceInfo("Test Source", "zh", repoUrl))
            a.addTitle("w1", "One", listOf("u1"))
            a.service.packagesChanged(listOf(pkg, pkg.copy(packageId = "zh.second~0123456789abcdef", repositoryUrl = second)))
            pinned += listOf(repoUrl, second)
            assertTrue(a.sync())
            // The push of the other kinds named two packages and a work (of both repositories): one question; the repositories: another, with both;
            // the page after it, which finds nothing left to send: the same question; the descriptors of the works: one more. No question for one address at a time.
            // Never one address at a time; the pin is asked again after the names resolved (the first time they are not cached).
            assertEquals(setOf(repoUrl, second), asked.first().toSet(), "the first question names everything the try may name")
            assertTrue(asked.all { it.toSet() == setOf(repoUrl, second) || it.toSet() == setOf(repoUrl) }, asked.toString())
            assertTrue(server.pushAttempts.first { it.request.records.any { r -> r.kind == SyncKinds.PACKAGE } }.request.works.all { it.repositoryUrl == repoUrl })
            assertTrue(server.accountRecords("alice").keys.any { it.first == SyncKinds.PACKAGE })
            assertEquals(setOf(repoUrl, second), repositoriesOnTheAccount(server).toSet(), "both repositories were judged by the one snapshot")
        } finally {
            a.close()
        }
    }

    @Test
    fun aRecordThatChangesWhileRemovalsAreWrittenIsKeptAndSentWhole() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A")
        val b = TestDevice(server, "B")
        try {
            a.signIn(register = true)
            val reading = a.repository.createCategory("Reading")
            assertTrue(a.sync())
            b.signIn()
            assertTrue(b.sync())
            val mine = b.repository.currentSnapshot.categories.single { it.name == "Reading" }
            val key = assertNotNull(b.store.categoryUuid(mine.id))
            a.repository.deleteCategory(reading.id)
            assertTrue(a.sync())
            server.purgeRecord("alice", SyncKinds.CATEGORY, key)
            server.raiseFloor("alice")
            // Between the removals being written and the last look at them: B renames the category.
            b.service.onRemovalsWritten = {
                runBlocking { b.repository.renameCategory(mine.id, "Renamed") }
                b.service.onRemovalsWritten = {}
            }
            assertTrue(b.sync())
            assertTrue(b.sync(), "the cycle after promotes the mark with the newest snapshot")
            assertTrue(server.goneCount > 0)
            assertEquals("Renamed", b.repository.currentSnapshot.categories.firstOrNull { it.id == mine.id }?.name, "the category was not removed")
            assertEquals(key, b.store.categoryUuid(mine.id))
            val account = server.accountRecords("alice").getValue(SyncKinds.CATEGORY to key)
            assertEquals(JsonPrimitive("Renamed"), account.fields.getValue("name").value)
            assertTrue(account.fields.keys.containsAll(setOf("name", "order", "flags")), "and the record went up whole: ${account.fields.keys}")
        } finally {
            a.close(); b.close()
        }
    }

    @Test
    fun aRecordEditedDuringTheDownloadGoesUpWholeBecauseTheAccountNoLongerHoldsIt() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A")
        val b = TestDevice(server, "B")
        try {
            a.signIn(register = true)
            val reading = a.repository.createCategory("Reading")
            assertTrue(a.sync())
            b.signIn()
            assertTrue(b.sync())
            val mine = b.repository.currentSnapshot.categories.single { it.name == "Reading" }
            val key = assertNotNull(b.store.categoryUuid(mine.id))
            a.repository.deleteCategory(reading.id)
            assertTrue(a.sync())
            server.purgeRecord("alice", SyncKinds.CATEGORY, key)
            server.raiseFloor("alice")
            server.onFullPull = {
                runBlocking { b.repository.renameCategory(mine.id, "Renamed") }
                server.onFullPull = null
            }
            assertTrue(b.sync())
            val account = server.accountRecords("alice").getValue(SyncKinds.CATEGORY to key)
            assertTrue(account.fields.keys.containsAll(setOf("name", "order", "flags")), "whole, not only the edited field: ${account.fields.keys}")
        } finally {
            a.close(); b.close()
        }
    }

    @Test
    fun aServerFromBeforeTheFullParameterBehavesAsItDidBeforeTheIntents() = runBlocking<Unit> {
        // A limit of that version, not of this one (deploy the server first, docs/architecture/0017 section 9.10): a
        // download of the whole account in pages that crosses a floor is refused on a later page, and so is the one
        // that follows it. This only records what happens; nothing here is a promise.
        val server = fakeServer()
        server.legacyFloorServer = true
        // That version has no pull cursor either (ADR-0015): its pages are plain ones, which the floor check stands for.
        server.pullCursorsEnabled = false
        server.pageLimit = 1
        val a = TestDevice(server, "A", initial = AppSnapshot(extensionRepositories = listOf(repo)))
        try {
            a.signIn(register = true)
            assertTrue(a.sync(), "an account with nothing purged is downloaded as before")
            (0 until 3).forEach { i ->
                val other = "https://other$i.example.org/repo"
                server.putRecord("alice", SyncKinds.REPOSITORY, other, mapOf("url" to JsonPrimitive(other)))
            }
            server.raiseFloor("alice")
            assertFalse(a.sync(), "the resync is refused on its second page, as it was")
            assertTrue(server.goneCount >= 2)
            assertTrue(a.resyncOwed())
        } finally {
            a.close()
        }
    }

    // ---- the fifth review ---------------------------------------------------------------------------------------------

    /** B holds X, the account lost it (removed elsewhere, tombstone purged), and holds a new title Y: both are in the batch of a resync. */
    private data class RemovedAndNew(val b: TestDevice, val a: TestDevice, val x: Long, val categoryId: Long)

    private suspend fun removedAndNew(server: FakeSyncServer, storage: Boolean = false): RemovedAndNew {
        val a = TestDevice(server, "A")
        val b = TestDevice(server, "B", withStorage = storage)
        val mx = a.addTitle("book-x", "X", listOf("u1"))
        a.signIn(register = true)
        assertTrue(a.sync())
        b.signIn()
        assertTrue(b.sync())
        val category = b.repository.createCategory("Reading")
        assertTrue(b.sync())
        a.addTitle("book-y", "Y", listOf("u1"))
        assertTrue(a.sync())
        a.repository.upsertManga(a.repository.currentSnapshot.mangas.single { it.id == mx }.copy(favorite = false))
        assertTrue(a.sync())
        server.purgeRecord("alice", SyncKinds.LIBRARY, workHash("book-x"))
        server.raiseFloor("alice")
        val x = b.repository.currentSnapshot.mangas.single { it.title == "X" }.id
        return RemovedAndNew(b, a, x, category.id)
    }

    private fun assertXKeptAndSentWhole(server: FakeSyncServer, b: TestDevice, x: Long, categoryId: Long) {
        val manga = b.repository.currentSnapshot.mangas.single { it.id == x }
        assertTrue(manga.favorite, "X is still in the library")
        assertTrue(b.repository.currentSnapshot.mangaCategories.any { it.mangaId == x && it.categoryId == categoryId }, "with the category the user gave it")
        val account = server.accountRecords("alice").getValue(SyncKinds.LIBRARY to workHash("book-x"))
        assertTrue(account.isLive)
        assertTrue(account.fields.keys.containsAll(setOf("addedAt", "categoryIds")), "and it went up whole: ${account.fields.keys}")
    }

    @Test
    fun aRemapThatStartsWaitingAfterThePruneChoseItsCandidatesStopsItBeforeAnythingIsJournaled() = runBlocking<Unit> {
        val server = fakeServer()
        val (b, a, x, categoryId) = removedAndNew(server)
        try {
            // Between the choice of the candidates and phase one, a whole replacement of the library starts waiting for its remap.
            b.service.pullerForTest.pruneFault = { point ->
                if (point == PrunePoint.CandidatesChosen) {
                    b.service.pullerForTest.pruneFault = null
                    val entry = RemapEntry(b.repository.currentSnapshot.revision + 1, "elsewhere", listOf(categoryId), emptyList(), emptyList(), whole = true)
                    b.store.setMeta(SyncV3Service.META_PENDING_REMAP, RemapJournal.encode(listOf(entry)))
                }
            }
            assertFalse(b.sync(), "the cycle ends deferred")
            assertFalse(b.pruneJournaled(), "no run was journaled on candidates the remap may have changed")
            assertTrue(b.repository.currentSnapshot.mangas.single { it.id == x }.favorite, "nothing was removed")
            assertTrue(b.resyncOwed(), "the obligation stays")
            b.store.setMeta(SyncV3Service.META_PENDING_REMAP, null)
            assertTrue(b.sync())
            assertFalse(b.resyncOwed())
            assertFalse(b.repository.currentSnapshot.mangas.single { it.id == x }.favorite, "the prune went through once nothing waits")
        } finally {
            a.close(); b.close()
        }
    }

    @Test
    fun anEditMadeWhileTheSourceOfAnotherTitleIsBeingResolvedKeepsTheTitleTheAccountLost() = runBlocking<Unit> {
        val server = fakeServer()
        val (b, a, x, categoryId) = removedAndNew(server)
        try {
            b.onResolveSource = {
                b.onResolveSource = null
                b.repository.setMangaCategories(x, listOf(categoryId))
            }
            assertTrue(b.sync())
            assertTrue(server.goneCount > 0, "through the resync")
            assertXKeptAndSentWhole(server, b, x, categoryId)
            assertTrue(b.repository.currentSnapshot.mangas.any { it.title == "Y" }, "and Y came")
        } finally {
            a.close(); b.close()
        }
    }

    @Test
    fun anEditMadeAfterTheSnapshotOfAnAttemptIsTakenMakesItRepeatAndKeepsTheTitleToo() = runBlocking<Unit> {
        val server = fakeServer()
        val (b, a, x, categoryId) = removedAndNew(server)
        try {
            b.service.onRemovalsWritten = {
                b.service.onRemovalsWritten = {}
                // The first clock read of the batch is its context, after the snapshot and the last look: the edit lands in between.
                b.onClockRead = {
                    b.onClockRead = null
                    runBlocking { b.repository.setMangaCategories(x, listOf(categoryId)) }
                }
            }
            assertTrue(b.sync())
            assertXKeptAndSentWhole(server, b, x, categoryId)
        } finally {
            a.close(); b.close()
        }
    }

    @Test
    fun aFailureHalfWayThroughBuildingAPushTakesBackWhatItWroteAndSendsNothing() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A")
        try {
            a.signIn(register = true)
            val hashes = listOf(workHash("w1"), workHash("w2")).sorted() // the order the queue is read in
            hashes.forEach { hash ->
                // A library record with edits to send and no work to describe it: building the push refuses it ("missing_work").
                a.store.saveRecord(
                    StoredRecord(SyncKinds.LIBRARY, hash, state = LwwMerge.LocalState(mapOf("addedAt" to LwwMerge.LocalField(JsonPrimitive(1), "${now()}:0:x", dirty = true)))),
                )
            }
            var armed = false
            var writes = 0
            server.onPull = { armed = true } // the last thing before the push
            a.driver.failWrite = { sql -> armed && sql.contains("sync3_record") && sql.contains("INSERT", ignoreCase = true) && ++writes == 2 }
            assertFalse(a.sync(), "the second refusal could not be written")
            assertEquals(0, server.pushAttempts.size, "and nothing was sent")
            a.driver.failWrite = null
            assertNull(a.store.loadRecord(SyncKinds.LIBRARY, hashes.first())?.rejectReason, "the first refusal was taken back with the rest")
        } finally {
            a.close()
        }
    }

    @Test
    fun anAddressThatARecordNamesByTheTimeItIsReadAgainAndWasNotAskedAboutIsNotSent() = runBlocking<Unit> {
        val server = fakeServer()
        val late = "https://late.example.org/repo"
        var changed = false
        lateinit var device: TestDevice
        device = TestDevice(
            server, "A",
            repositoriesSyncable = { urls ->
                if (!changed) {
                    changed = true
                    // After the answer is read and before the transaction: the package is now of another repository.
                    val stored = assertNotNull(device.store.loadRecord(SyncKinds.PACKAGE, pkg.packageId))
                    val fields = stored.state.fields + ("repositoryUrl" to LwwMerge.LocalField(JsonPrimitive(late), "${now() + 10}:0:x", dirty = true))
                    device.store.saveRecord(stored.copy(state = stored.state.copy(fields = fields)))
                }
                urls
            },
        )
        server.repositoryGuard = { true }
        try {
            device.signIn(register = true)
            device.service.packagesChanged(listOf(pkg))
            assertTrue(device.sync())
            assertTrue(server.pushAttempts.none { "late.example.org" in it.request.text() }, "the address the question did not cover was not sent")
            assertTrue(server.accountRecords("alice").keys.none { it.first == SyncKinds.PACKAGE })
            assertTrue(assertNotNull(device.store.loadRecord(SyncKinds.PACKAGE, pkg.packageId)).state.hasDirty(), "the package stays queued")
        } finally {
            device.close()
        }
    }

    // ---- the sixth review ---------------------------------------------------------------------------------------------

    @Test
    fun anEditWhoseMarkIsStoredButWhoseSnapshotIsNotPublishedYetIsNotUsedUpByTheLastLook() = runBlocking<Unit> {
        val server = fakeServer()
        val (b, a, x, categoryId) = removedAndNew(server)
        try {
            val markStored = java.util.concurrent.CountDownLatch(1)
            // The edit stores its mark and holds its snapshot back for a while (it holds the repository, as an edit does).
            b.service.onMarksStored = {
                b.service.onMarksStored = {}
                markStored.countDown()
                Thread.sleep(400)
            }
            var edit: kotlinx.coroutines.Deferred<*>? = null
            b.service.onRemovalsWritten = {
                b.service.onRemovalsWritten = {}
                edit = kotlinx.coroutines.GlobalScope.async(kotlinx.coroutines.Dispatchers.Default) { b.repository.setMangaCategories(x, listOf(categoryId)) }
                assertTrue(markStored.await(10, java.util.concurrent.TimeUnit.SECONDS))
            }
            assertTrue(b.sync())
            edit?.await()
            assertTrue(b.sync(), "the cycle after promotes the mark with the snapshot that has the edit")
            assertXKeptAndSentWhole(server, b, x, categoryId)
            val uuid = assertNotNull(b.store.categoryUuid(categoryId))
            assertEquals(JsonArray(listOf(JsonPrimitive(uuid))), server.accountRecords("alice").getValue(SyncKinds.LIBRARY to workHash("book-x")).fields["categoryIds"]?.value, "the account has the new category, not the one before")
        } finally {
            a.close(); b.close()
        }
    }

    @Test
    fun anEditOfAnotherTitleOfTheBatchIsNotTakenAndItsRemoteCategoriesDoNotOverwriteIt() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A")
        val b = TestDevice(server, "B")
        try {
            val mx = a.addTitle("book-x", "X", listOf("u1"))
            val my = a.addTitle("book-y", "Y", listOf("u1"))
            a.signIn(register = true)
            assertTrue(a.sync())
            b.signIn()
            assertTrue(b.sync())
            val mine = b.repository.createCategory("Mine")
            assertTrue(b.sync())
            // On the account: Y in a category of A's, a new title Z (its source has to be resolved), and X removed and purged.
            val fav = a.repository.createCategory("Fav")
            a.repository.setMangaCategories(my, listOf(fav.id))
            a.addTitle("book-z", "Z", listOf("u1"))
            a.repository.upsertManga(a.repository.currentSnapshot.mangas.single { it.id == mx }.copy(favorite = false))
            assertTrue(a.sync())
            server.purgeRecord("alice", SyncKinds.LIBRARY, workHash("book-x"))
            server.raiseFloor("alice")
            val y = b.repository.currentSnapshot.mangas.single { it.title == "Y" }.id
            b.onResolveSource = {
                b.onResolveSource = null
                b.repository.setMangaCategories(y, listOf(mine.id)) // while the source of Z is resolved
            }
            assertTrue(b.sync())
            assertTrue(server.goneCount > 0, "through the resync")
            assertFalse(b.repository.currentSnapshot.mangas.single { it.title == "X" }.favorite, "X, which nobody edited, is removed")
            assertEquals(listOf(mine.id), b.repository.currentSnapshot.mangaCategories.filter { it.mangaId == y }.map { it.categoryId }, "Y keeps what the user chose, not the account's")
            assertTrue(b.sync())
            val uuid = assertNotNull(b.store.categoryUuid(mine.id))
            assertEquals(JsonArray(listOf(JsonPrimitive(uuid))), server.accountRecords("alice").getValue(SyncKinds.LIBRARY to workHash("book-y")).fields["categoryIds"]?.value, "and so does the account")
        } finally {
            a.close(); b.close()
        }
    }

    @Test
    fun aResyncStoppedBeforeTheRemovalsKeepsTheEditsMadeBeforeTheNextCycle() = runBlocking<Unit> {
        val server = fakeServer()
        val (b, a, x, categoryId) = removedAndNew(server)
        try {
            b.service.onRemovalsWritten = { throw java.io.IOException("the cycle stopped") }
            assertFalse(b.sync())
            b.service.onRemovalsWritten = {}
            assertTrue(b.resyncOwed(), "the resync is not over")
            b.repository.setMangaCategories(x, listOf(categoryId)) // the first edit after the stop
            assertTrue(b.sync())
            assertXKeptAndSentWhole(server, b, x, categoryId)
            assertFalse(b.resyncOwed())
        } finally {
            a.close(); b.close()
        }
    }

    @Test
    fun anEntityRemovedBeforeAStopIsBroughtBackWhenTheAccountHoldsTheSameRecordAgain() = runBlocking<Unit> {
        val server = fakeServer()
        val (b, a, x, _) = removedAndNew(server)
        try {
            // The entity is deleted here and the record is not dropped: the stop is between the two.
            b.service.onEntitiesRemoved = { throw java.io.IOException("the cycle stopped") }
            assertFalse(b.sync())
            b.service.onEntitiesRemoved = {}
            assertFalse(b.repository.currentSnapshot.mangas.single { it.id == x }.favorite)
            assertNotNull(b.store.loadRecord(SyncKinds.LIBRARY, workHash("book-x")), "the record is still there")
            // Another device adds the title again, with the very content the record has.
            a.repository.upsertManga(a.repository.currentSnapshot.mangas.single { it.title == "X" }.copy(favorite = true))
            assertTrue(a.sync())
            assertTrue(b.sync())
            assertTrue(b.repository.currentSnapshot.mangas.single { it.id == x }.favorite, "X is back")
        } finally {
            a.close(); b.close()
        }
    }

    @Test
    fun aRemovalThatStoppedBetweenTheEntityAndTheRecordConvergesAndSendsNoTombstone() = runBlocking<Unit> {
        val server = fakeServer()
        val (b, a, x, _) = removedAndNew(server)
        try {
            val before = server.pushAttempts.size
            b.service.onEntitiesRemoved = { throw java.io.IOException("the cycle stopped") }
            assertFalse(b.sync())
            b.service.onEntitiesRemoved = {}
            assertTrue(b.sync())
            assertNull(b.store.loadRecord(SyncKinds.LIBRARY, workHash("book-x")), "the record is dropped")
            assertFalse(b.resyncOwed())
            assertFalse(b.repository.currentSnapshot.mangas.single { it.id == x }.favorite)
            assertTrue(
                server.pushAttempts.drop(before).none { attempt -> attempt.request.records.any { it.key == workHash("book-x") } },
                "nothing about X went up, a tombstone least of all",
            )
            assertNull(server.accountRecords("alice")[SyncKinds.LIBRARY to workHash("book-x")])
        } finally {
            a.close(); b.close()
        }
    }

    @Test
    fun aPendingRemoteRetryAfterAStopDoesNotRemoveAnEntityTheUserJustEdited() = runBlocking<Unit> {
        val server = fakeServer()
        val (b, a, x, categoryId) = removedAndNew(server)
        try {
            b.service.onRemovalsWritten = { throw java.io.IOException("the cycle stopped") }
            assertFalse(b.sync())
            b.service.onRemovalsWritten = {}
            b.repository.setMangaCategories(x, listOf(categoryId))
            b.service.retryPendingRemote()
            assertTrue(b.repository.currentSnapshot.mangas.single { it.id == x }.favorite, "the title the user just edited is still a favourite")
            assertTrue(b.sync())
            assertXKeptAndSentWhole(server, b, x, categoryId)
        } finally {
            a.close(); b.close()
        }
    }

    // ---- the eighth review --------------------------------------------------------------------------------------------

    @Test
    fun theRecordsOfARemovalStayUntilTheSnapshotWithoutTheEntitiesIsOnDisk() = runBlocking<Unit> {
        val server = fakeServer()
        val (b, a, x, _) = removedAndNew(server, storage = true)
        try {
            val written = ArrayList<String>()
            b.onPersist = { throw java.io.IOException("the disk is full (injected)") }
            assertFalse(b.sync(), "the write failed: the cycle fails")
            assertFalse(b.repository.currentSnapshot.mangas.single { it.id == x }.favorite, "in memory X is gone")
            assertNotNull(b.store.loadRecord(SyncKinds.LIBRARY, workHash("book-x")), "but its record is the only trace left of it, and stays")
            assertTrue(b.resyncOwed())
            // The process dies here and the old file is read again: X comes back, and nothing has forgotten it should go.
            b.onPersist = { written += it }
            assertTrue(b.sync())
            assertNull(b.store.loadRecord(SyncKinds.LIBRARY, workHash("book-x")))
            assertTrue(written.isNotEmpty(), "the snapshot without X was written before the record went")
            assertFalse(b.resyncOwed())
        } finally {
            a.close(); b.close()
        }
    }

    @Test
    fun aCategoryDeletedHereWhoseRecordAndBindingStayedComesBackWhenTheAccountHoldsItAgain() = runBlocking<Unit> {
        val server = fakeServer()
        val (b, a, _, categoryId) = removedAndNew(server)
        try {
            // A title of the category, its link synced (the resync of X goes with this cycle).
            assertTrue(b.sync())
            val y = b.repository.currentSnapshot.mangas.single { it.title == "Y" }.id
            b.repository.setMangaCategories(y, listOf(categoryId))
            assertTrue(b.sync())
            val key = assertNotNull(b.store.categoryUuid(categoryId))
            assertTrue(server.accountRecords("alice").getValue(SyncKinds.LIBRARY to workHash("book-y")).fields.getValue("categoryIds").value.toString().contains(key))
            val held = assertNotNull(b.store.loadRecord(SyncKinds.CATEGORY, key)).state.fields.mapValues { it.value.value }
            server.deleteRecord("alice", SyncKinds.CATEGORY, key, "${now()}:0:other")
            server.purgeRecord("alice", SyncKinds.CATEGORY, key)
            server.raiseFloor("alice")
            b.service.onEntitiesRemoved = { throw java.io.IOException("the cycle stopped") }
            assertFalse(b.sync())
            b.service.onEntitiesRemoved = {}
            assertTrue(b.repository.currentSnapshot.categories.none { it.id == categoryId }, "the category is gone here")
            // Merged with ADR-0015: the prune's projection (its first phase, journaled in `prune.run`) already let the binding go with the
            // category; the stopped run is finished forward by the next cycle. What counts is that the category comes back bound.
            server.putRecord("alice", SyncKinds.CATEGORY, key, held) // the account holds it again, with the same content
            assertTrue(b.sync())
            val back = assertNotNull(b.repository.currentSnapshot.categories.firstOrNull { it.name == "Reading" }, "the category is back")
            assertEquals(back.id, b.store.categoryLocalId(key), "bound to the one that is there")
            assertTrue(
                b.repository.currentSnapshot.mangaCategories.any { it.mangaId == y && it.categoryId == back.id },
                "and the title the account holds in it is in it again",
            )
        } finally {
            a.close(); b.close()
        }
    }

    @Test
    fun aTitleMovedHereWhileItsCategoryWasGoneStaysWhereTheUserPutItWhenTheCategoryComesBack() = runBlocking<Unit> {
        val server = fakeServer()
        val (b, a, _, categoryId) = removedAndNew(server)
        try {
            // A title of the category, its link synced (the resync of X goes with this cycle).
            assertTrue(b.sync())
            val y = b.repository.currentSnapshot.mangas.single { it.title == "Y" }.id
            b.repository.setMangaCategories(y, listOf(categoryId))
            assertTrue(b.sync())
            val key = assertNotNull(b.store.categoryUuid(categoryId))
            assertTrue(server.accountRecords("alice").getValue(SyncKinds.LIBRARY to workHash("book-y")).fields.getValue("categoryIds").value.toString().contains(key))
            val held = assertNotNull(b.store.loadRecord(SyncKinds.CATEGORY, key)).state.fields.mapValues { it.value.value }
            server.deleteRecord("alice", SyncKinds.CATEGORY, key, "${now()}:0:other")
            server.purgeRecord("alice", SyncKinds.CATEGORY, key)
            server.raiseFloor("alice")
            b.service.onEntitiesRemoved = { throw java.io.IOException("the cycle stopped") }
            assertFalse(b.sync())
            b.service.onEntitiesRemoved = {}
            assertTrue(b.repository.currentSnapshot.categories.none { it.id == categoryId }, "the category is gone here")
            // Merged with ADR-0015: the prune's projection (its first phase, journaled in `prune.run`) already let the binding go with the
            // category; the stopped run is finished forward by the next cycle. What counts is that the category comes back bound.
            // The user moves the title to another category before the cycle that brings the category back: that move is not undone.
            val elsewhere = b.repository.createCategory("Elsewhere")
            b.repository.setMangaCategories(y, listOf(elsewhere.id))
            server.putRecord("alice", SyncKinds.CATEGORY, key, held) // the account holds it again, with the same content
            assertTrue(b.sync())
            val back = assertNotNull(b.repository.currentSnapshot.categories.firstOrNull { it.name == "Reading" }, "the category is back")
            assertEquals(back.id, b.store.categoryLocalId(key), "bound to the one that is there")
            val links = b.repository.currentSnapshot.mangaCategories.filter { it.mangaId == y }.map { it.categoryId }
            assertEquals(listOf(elsewhere.id), links, "the title stays where the user put it")
        } finally {
            a.close(); b.close()
        }
    }

    @Test
    fun aReadingPositionTheAccountKeepsSurvivesTheRemovalOfTheHistoryItsPurgedTombstoneLeft() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A")
        val b = TestDevice(server, "B")
        try {
            val manga = a.repository.upsertManga(a.fixtures.manga("remote-4", "Four"))
            val chapter = a.repository.upsertChapters(a.fixtures.chapters(manga.id, "remote-4", listOf("u1"))).single()
            val scope = a.identity.scopeFor(chapter)!!
            fun locator(offset: Int) = ReadingLocator.Text(schemaVersion = 1, scope = scope, resourceId = "body", blockId = "b-1", offset = offset, progression = 0.25)
            a.repository.markChapterProgress(chapter.id, lastPageRead = 0, read = false, readAt = 1_700_000_500_000, lastLocator = locator(3))
            a.signIn(register = true)
            assertTrue(a.sync())
            b.signIn()
            assertTrue(b.sync())
            val created = b.repository.currentSnapshot.mangas.single()
            val chB = b.repository.upsertChapters(b.fixtures.chapters(created.id, "remote-4", listOf("u1"))).single()
            b.service.retryPendingRemote()
            assertEquals(3, (b.repository.currentSnapshot.histories.single { it.chapterId == chB.id }.lastLocator as ReadingLocator.Text).offset)
            // The account has a newer position, and no history record any more (it was removed and its tombstone purged).
            Thread.sleep(5)
            a.repository.markChapterProgress(chapter.id, lastPageRead = 0, read = false, readAt = 1_700_000_900_000, lastLocator = locator(9))
            assertTrue(a.sync())
            val hash = WorkKey(1, TestSourceKey.packageId, TestSourceKey.sourceId, "remote-4").hash
            server.deleteRecord("alice", SyncKinds.HISTORY, hash, "${now()}:0:other")
            server.purgeRecord("alice", SyncKinds.HISTORY, hash)
            server.raiseFloor("alice")
            assertTrue(b.sync())
            assertTrue(server.goneCount > 0, "through the resync")
            val locatorB = assertNotNull(b.repository.currentSnapshot.histories.firstOrNull { it.chapterId == chB.id }, "the history row is there").lastLocator
            assertEquals(9, (locatorB as ReadingLocator.Text).offset, "the position the account kept is the one here")
            assertNull(b.store.loadRecord(SyncKinds.HISTORY, hash))
        } finally {
            a.close(); b.close()
        }
    }

    // ---- the ninth review ---------------------------------------------------------------------------------------------

    /** The account lost the category B holds ("Reading"); a resync of B stops after the category is gone locally and before its record is. */
    /** [stop]: where the prune is stopped instead of right after its entities were removed and flushed (a [PrunePoint] of the puller). */
    private suspend fun categoryGoneAndStopped(
        server: FakeSyncServer,
        storage: Boolean = false,
        stop: ((PrunePoint) -> Boolean)? = null,
    ): Triple<RemovedAndNew, String, Map<String, kotlinx.serialization.json.JsonElement>> {
        val setup = removedAndNew(server, storage)
        val b = setup.b
        val key = assertNotNull(b.store.categoryUuid(setup.categoryId))
        val held = assertNotNull(b.store.loadRecord(SyncKinds.CATEGORY, key)).state.fields.mapValues { it.value.value }
        server.deleteRecord("alice", SyncKinds.CATEGORY, key, "${now()}:0:other")
        server.purgeRecord("alice", SyncKinds.CATEGORY, key)
        server.raiseFloor("alice")
        if (stop == null) {
            b.service.onEntitiesRemoved = { throw java.io.IOException("the cycle stopped") }
        } else {
            b.service.pullerForTest.pruneFault = { point -> if (stop(point)) throw java.io.IOException("the cycle stopped") }
        }
        assertFalse(b.sync())
        b.service.onEntitiesRemoved = {}
        b.service.pullerForTest.pruneFault = null
        assertTrue(b.repository.currentSnapshot.categories.none { it.id == setup.categoryId })
        assertTrue(b.pruneJournaled(), "the journal says what was being removed")
        return Triple(setup, key, held)
    }

    @Test
    fun aCategoryMadeAfterAStopDoesNotTakeTheIdOfTheRemovedOneAndTheOldUuidIsNotPushed() = runBlocking<Unit> {
        val server = fakeServer()
        val (setup, oldKey, _) = categoryGoneAndStopped(server)
        val (b, a) = setup.b to setup.a
        try {
            val fresh = b.repository.createCategory("New")
            assertTrue(fresh.id != setup.categoryId, "the freed id is not given out again")
            assertTrue(b.sync())
            assertTrue(b.sync())
            assertFalse(b.pruneJournaled())
            val account = server.accountRecords("alice")
            assertNull(account[SyncKinds.CATEGORY to oldKey], "nothing of the removed category went up again")
            val newKey = assertNotNull(b.store.categoryUuid(fresh.id))
            assertTrue(newKey != oldKey)
            assertEquals(JsonPrimitive("New"), account.getValue(SyncKinds.CATEGORY to newKey).fields.getValue("name").value)
        } finally {
            a.close(); b.close()
        }
    }

    @Test
    fun aCategoryMadeAndDeletedAfterAStopSendsNoTombstoneForTheOldOne() = runBlocking<Unit> {
        val server = fakeServer()
        val (setup, oldKey, _) = categoryGoneAndStopped(server)
        val (b, a) = setup.b to setup.a
        try {
            val before = server.pushAttempts.size
            val fresh = b.repository.createCategory("Temp")
            b.repository.deleteCategory(fresh.id)
            assertTrue(fresh.id != setup.categoryId)
            assertTrue(b.sync())
            assertTrue(b.sync())
            assertTrue(server.pushAttempts.drop(before).none { at -> at.request.records.any { it.kind == SyncKinds.CATEGORY && it.key == oldKey } }, "no record of the old category went up")
            assertNull(server.accountRecords("alice")[SyncKinds.CATEGORY to oldKey])
        } finally {
            a.close(); b.close()
        }
    }

    @Test
    fun aRenameOfTheCategoryBeforeTheStopKeepsItsUuidAndMakesNoSecondCategory() = runBlocking<Unit> {
        val server = fakeServer()
        val (b, a, _, categoryId) = removedAndNew(server)
        try {
            val key = assertNotNull(b.store.categoryUuid(categoryId))
            b.service.onEntitiesRemoved = { throw java.io.IOException("the cycle stopped") }
            // The user renames A after the removal is journaled and before the snapshot is replaced.
            b.service.onRemovalsWritten = {
                b.service.onRemovalsWritten = {}
                runBlocking { b.repository.renameCategory(categoryId, "Renamed") }
            }
            val server2 = server
            server2.deleteRecord("alice", SyncKinds.CATEGORY, key, "${now()}:0:other")
            server2.purgeRecord("alice", SyncKinds.CATEGORY, key)
            server2.raiseFloor("alice")
            assertFalse(b.sync())
            b.service.onEntitiesRemoved = {}
            assertTrue(b.sync())
            assertTrue(b.sync())
            val custom = b.repository.currentSnapshot.categories.filter { it.id != 0L }
            assertEquals(listOf("Renamed"), custom.map { it.name }, "one category, with the new name")
            assertEquals(key, b.store.categoryUuid(custom.single().id), "under the uuid it always had")
            assertEquals(JsonPrimitive("Renamed"), server.accountRecords("alice").getValue(SyncKinds.CATEGORY to key).fields.getValue("name").value)
        } finally {
            a.close(); b.close()
        }
    }

    @Test
    fun aCategoryIdIsNeverGivenOutTwiceNotEvenAfterTheStorageIsReopened() = runBlocking<Unit> {
        val a = TestDevice(FakeSyncServer(), "A")
        try {
            val first = a.repository.createCategory("One")
            val second = a.repository.createCategory("Two")
            a.repository.deleteCategory(second.id)
            val third = a.repository.createCategory("Three")
            assertTrue(third.id > second.id, "the freed highest id is not reused")
            a.repository.deleteCategory(third.id)
            val json = dev.shinsou.kmp.data.AppSnapshotJson.encode(a.repository.currentSnapshot)
            val reopened = dev.shinsou.kmp.data.ShinsouRepository(dev.shinsou.kmp.data.AppSnapshotJson.decode(json))
            val fourth = reopened.createCategory("Four")
            assertTrue(fourth.id > third.id, "nor after a restart: ${first.id} ${second.id} ${third.id} ${fourth.id}")
            // A sync projection that creates a category takes a fresh id as well.
            val snapshot = reopened.currentSnapshot
            assertTrue(snapshot.nextCategoryId() > fourth.id)
        } finally {
            a.close()
        }
    }

    @Test
    fun aSnapshotWrittenBeforeTheHighWaterMarkReadsWithTheHighestCategoryId() {
        val json = dev.shinsou.kmp.data.AppSnapshotJson.encode(
            AppSnapshot(categories = listOf(Category.Default, Category(id = 7, name = "Old", sort = 1))),
        )
        val old = json.replace(Regex(",?\"categoryIdHighWater\":\\d+"), "")
        assertFalse("categoryIdHighWater" in old)
        val read = dev.shinsou.kmp.data.AppSnapshotJson.decode(old)
        assertEquals(7, read.categoryIdHighWater)
        assertEquals(8, read.nextCategoryId())
    }

    @Test
    fun aReplacementByTheSyncDoesNotLetTheHighWaterMarkGoBack() = runBlocking<Unit> {
        val a = TestDevice(FakeSyncServer(), "A")
        try {
            val gone = a.repository.createCategory("Gone")
            a.repository.deleteCategory(gone.id)
            val current = a.repository.currentSnapshot
            val replaced = a.repository.replaceSnapshotFromSyncIfRevision(current.revision, current.copy(categoryIdHighWater = 0))
            assertTrue(assertNotNull(replaced).categoryIdHighWater >= gone.id)
        } finally {
            a.close()
        }
    }

    @Test
    fun theUuidOfADeletedCategoryComesFromTheBindingOfThatVeryCategory() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A")
        try {
            a.signIn(register = true)
            val one = a.repository.createCategory("One")
            assertTrue(a.sync())
            val uuid = assertNotNull(a.store.categoryUuid(one.id))
            a.repository.deleteCategory(one.id)
            val two = a.repository.createCategory("Two")
            assertTrue(two.id != one.id, "so the binding that is read at the removal is the removed category's")
            assertTrue(a.sync())
            assertFalse(assertNotNull(server.accountRecords("alice")[SyncKinds.CATEGORY to uuid]).isLive)
            assertTrue(assertNotNull(a.store.categoryUuid(two.id)) != uuid)
        } finally {
            a.close()
        }
    }

    @Test
    fun aJournalRowOfACategoryThatIsStillThereKeepsItsRecordAndUuidEvenWithAnEditMark() = runBlocking<Unit> {
        val server = fakeServer()
        val (b, a, _, categoryId) = removedAndNew(server)
        try {
            val key = assertNotNull(b.store.categoryUuid(categoryId))
            // A stop after the journal was written and before the snapshot was replaced, and an edit since.
            b.store.putPrunePending(SyncKinds.CATEGORY, key, categoryId)
            b.repository.renameCategory(categoryId, "Renamed")
            assertTrue(b.sync())
            assertNotNull(b.store.loadRecord(SyncKinds.CATEGORY, key), "the record is kept")
            assertEquals(categoryId, b.store.categoryLocalId(key))
            assertFalse(b.pruneJournaled())
            assertEquals(listOf("Renamed"), b.repository.currentSnapshot.categories.filter { it.id != 0L }.map { it.name })
        } finally {
            a.close(); b.close()
        }
    }

    @Test
    fun aCategoryTheSyncCreatesTakesAnIdAboveEveryIdEverGivenOut() = runBlocking<Unit> {
        val a = TestDevice(FakeSyncServer(), "A")
        try {
            val snapshot = a.repository.currentSnapshot.copy(categoryIdHighWater = 40)
            val record = StoredRecord(
                SyncKinds.CATEGORY, "uuid-n",
                state = LwwMerge.LocalState(mapOf("name" to LwwMerge.LocalField(JsonPrimitive("Fresh"), "5:0:x", dirty = false))),
                unapplied = true,
            )
            val result = SyncApplier(snapshot, SyncApplyContext(a.identity, emptyMap(), emptyMap(), { _, _ -> emptySet() }, 0), HashMap()).apply(listOf(record))
            assertEquals(41L, result.snapshot.categories.single { it.name == "Fresh" }.id)
            assertEquals(41L, result.snapshot.categoryIdHighWater)
        } finally {
            a.close()
        }
    }

    // ---- the eleventh review ------------------------------------------------------------------------------------------

    @Test
    fun aBackupRestoredAfterAStopDoesNotPushTheOldCategoryUuidForAnotherCategory() = runBlocking<Unit> {
        val server = fakeServer()
        val (setup, oldKey, _) = categoryGoneAndStopped(server)
        val (b, a) = setup.b to setup.a
        try {
            // The backup has another category under the very id the removed one had.
            val restored = b.repository.currentSnapshot
            b.repository.replaceSnapshot(restored.copy(categories = restored.categories + Category(id = setup.categoryId, name = "Restored", sort = 1)))
            assertNull(b.store.categoryUuid(setup.categoryId), "the binding of the id is gone: the id means another category now")
            assertTrue(b.sync())
            assertTrue(b.sync())
            val account = server.accountRecords("alice")
            assertNull(account[SyncKinds.CATEGORY to oldKey], "the old uuid is not used for the restored category")
            val newKey = assertNotNull(b.store.categoryUuid(setup.categoryId))
            assertEquals(JsonPrimitive("Restored"), account.getValue(SyncKinds.CATEGORY to newKey).fields.getValue("name").value)
        } finally {
            a.close(); b.close()
        }
    }

    @Test
    fun aBackupRestoredRemovesWhatItLacksFromTheAccountKeepsTheUuidOfWhatItKeepsAndAddsTheRest() = runBlocking<Unit> {
        val server = fakeServer()
        val (b, a, _, readingId) = removedAndNew(server)
        try {
            val reading = assertNotNull(b.store.categoryUuid(readingId))
            val only = a.repository.createCategory("Account only")
            assertTrue(a.sync())
            assertTrue(b.sync())
            val accountOnlyKey = assertNotNull(a.store.categoryUuid(only.id))
            val now = b.repository.currentSnapshot
            val kept = now.categories.filter { it.id == 0L || it.id == readingId } + Category(id = 90, name = "Local only", sort = 5)
            b.repository.replaceSnapshot(now.copy(categories = kept, mangaCategories = now.mangaCategories.filter { l -> kept.any { it.id == l.categoryId } }))
            assertTrue(b.sync())
            assertTrue(b.sync())
            assertEquals(listOf("Local only", "Reading"), b.repository.currentSnapshot.categories.filter { it.id != 0L }.map { it.name }.sorted())
            val account = server.accountRecords("alice")
            assertFalse(assertNotNull(account[SyncKinds.CATEGORY to accountOnlyKey]).isLive, "what the backup lacks is removed from the account, as an ordinary removal is")
            assertEquals(reading, b.store.categoryUuid(readingId), "a category the backup keeps keeps its uuid")
            val localKey = assertNotNull(b.store.categoryUuid(90))
            assertEquals(JsonPrimitive("Local only"), account.getValue(SyncKinds.CATEGORY to localKey).fields.getValue("name").value)
            assertEquals(1, b.repository.currentSnapshot.categories.count { it.name == "Reading" }, "and no duplicate")
        } finally {
            a.close(); b.close()
        }
    }

    // ---- the form of an address ----------------------------------------------------------------------------------------

    @Test
    fun anAddressWrittenInAnOldFormIsNotTakenForAPublicOne() {
        listOf(
            "https://012.0.0.1/r", "https://0x0a.0.0.1/r", "https://10.1/r", "https://1.2.3.04/r", "https://1.2.3/r",
            "https://0x7f.1/r", "https://0177.0.0.1/r", "https://1.2.3.4.5/r", "https://r\u00e9po.example.org/r", "https://\u4f8b.\u4e2d\u6587/r",
        ).forEach { assertFalse(isSyncableRepositoryUrl(it), it) }
        assertTrue(isSyncableRepositoryUrl("https://1.2.3.4/r"))
        assertTrue(isSyncableRepositoryUrl("https://8.8.8.8/r"))
    }

    @Test
    fun aCategoryIdAtTheEndOfTheRangeStillGivesAPositiveFreshId() = runBlocking<Unit> {
        val huge = Category(id = Long.MAX_VALUE, name = "Huge", sort = 1)
        val repository = dev.shinsou.kmp.data.ShinsouRepository(AppSnapshot(categories = listOf(Category.Default, huge)))
        repository.deleteCategory(huge.id)
        val fresh = repository.createCategory("Fresh")
        assertTrue(fresh.id > 0L, "positive: ${fresh.id}")
        assertTrue(fresh.id != Long.MAX_VALUE)
        assertEquals(1L, fresh.id)
        assertTrue(repository.currentSnapshot.nextCategoryId() > 0L)
    }

    @Test
    fun aRemovalFromTheAccountThatStoppedBeforeTheLocalDeletionStillSendsItsTombstone() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A", initial = AppSnapshot(extensionRepositories = listOf(repo)))
        try {
            a.signIn(register = true)
            assertTrue(a.sync())
            assertEquals(listOf(repoUrl), repositoriesOnTheAccount(server))
            // Every spelling is written in one step; the app stops before the repository is deleted here.
            a.service.forgetRepositories(listOf(repoUrl, "$repoUrl/", "$repoUrl/index.json"), repoUrl)
            assertEquals(listOf(RepoWant.Forget, RepoWant.Forget, RepoWant.Forget), listOf(repoUrl, "$repoUrl/", "$repoUrl/index.json").map { a.store.repoIntent(it)?.want })
            assertTrue(a.repository.currentSnapshot.extensionRepositories.isNotEmpty(), "the repository is still here")
            assertTrue(a.sync())
            assertTrue(a.sync())
            assertEquals(RepoWant.Forget, a.store.repoIntent(repoUrl)?.want, "it is not turned back into a wish to have it")
            assertEquals(emptyList(), repositoriesOnTheAccount(server), "the tombstone went")
            assertTrue("$repoUrl tombstone" in server.repositoryPushes)
        } finally {
            a.close()
        }
    }

    @Test
    fun aRemovalOfALocalNetworkRepositoryFindsTheKeyTheAccountHoldsItUnder() = runBlocking<Unit> {
        val server = fakeServer()
        val local = "https://192.168.1.2/repo"
        val heldAs = "$local/index.json"
        val a = TestDevice(server, "A", initial = AppSnapshot(extensionRepositories = listOf(ExtensionRepo(baseUrl = local, name = "Nas"))))
        try {
            a.signIn(register = true)
            val fields = mapOf("url" to JsonPrimitive(heldAs), "name" to JsonPrimitive("Nas"), "trustedPublishers" to JsonArray(emptyList()))
            server.putRecord("alice", SyncKinds.REPOSITORY, heldAs, fields) // an older version uploaded it, under this spelling
            assertTrue(a.sync())
            assertTrue(a.service.accountRepositories.value.none { it.url == heldAs }, "the list shown to the user does not suggest it")
            a.service.forgetRepositories(listOf(local), local)
            assertTrue(a.sync())
            assertFalse(assertNotNull(server.accountRecords("alice")[SyncKinds.REPOSITORY to heldAs]).isLive, "removed under the key it is held under")
            assertTrue("$heldAs tombstone" in server.repositoryPushes)
        } finally {
            a.close()
        }
    }

    // ---- hosts that are on the user's own network ----------------------------------------------------------------------

    private val localHosts = listOf(
        "https://localhost/repo", "https://repo.localhost/repo", "https://LOCALHOST./repo", "https://127.0.0.1/repo", "https://127.9.8.7:8443/repo",
        "https://[::1]/repo", "https://[::]/repo", "https://0.0.0.0/repo", "https://nas.local/repo", "https://box.lan/repo",
        "https://tool.internal/repo", "https://router.home.arpa/repo", "https://10.1.2.3/repo", "https://172.16.0.9/repo",
        "https://172.31.255.1/repo", "https://192.168.1.5/repo", "https://169.254.10.10/repo", "https://[fe80::1]/repo",
        "https://[FE80::abcd]:8443/repo", "https://[fd12:3456::1]/repo", "https://[fc00::1]/repo", "https://[::ffff:192.168.0.1]/repo",
        "https://devbox/repo", "https://2130706433/repo",
    )
    private val publicHosts = listOf(
        "https://plugins.example.org/repo", "https://172.32.0.1/repo", "https://172.15.0.1/repo", "https://8.8.8.8/repo",
        "https://[2001:db8::1]/repo", "https://169.255.0.1/repo", "https://repo.lan.example.com/repo", "https://localhost.example.com/repo",
    )

    @Test
    fun aRepositoryOnTheUsersOwnNetworkIsNeverSyncableAndAPublicOneIs() {
        localHosts.forEach { assertFalse(isSyncableRepositoryUrl(it), it) }
        publicHosts.forEach { assertTrue(isSyncableRepositoryUrl(it), it) }
    }

    @Test
    fun aPinnedRepositoryOnTheUsersOwnNetworkGoesUpInNoRequest() = runBlocking<Unit> {
        val server = fakeServer()
        val urls = localHosts.map { it.removeSuffix("/repo") + "/r" }
        val a = TestDevice(
            server, "A",
            initial = AppSnapshot(extensionRepositories = urls.map { ExtensionRepo(baseUrl = it, name = "Local", signingKeyFingerprint = "ab12") } + repo),
            repositorySyncable = { true }, // pinned, all of them
        )
        server.repositoryGuard = { true }
        try {
            a.signIn(register = true)
            a.sources = mapOf(source to SyncSourceInfo("Test Source", "zh", urls.first()))
            a.addTitle("w-local", "Local title", listOf("u1"))
            a.service.packagesChanged(urls.mapIndexed { i, url -> pkg.copy(packageId = "zh.l%02d~0123456789abcdef".format(i), repositoryUrl = url) } + pkg)
            assertTrue(a.sync())
            assertTrue(a.sync())
            server.pushAttempts.forEach { attempt -> urls.forEach { assertFalse(it in attempt.request.text(), "$it was sent") } }
            assertEquals(listOf(repoUrl), repositoriesOnTheAccount(server), "the public repository went up")
            assertEquals(setOf(pkg.packageId), server.accountRecords("alice").keys.filter { it.first == SyncKinds.PACKAGE }.map { it.second }.toSet())
            assertNull(server.accountWork("alice", workHash("w-local"))?.repositoryUrl)
        } finally {
            a.close()
        }
    }

    @Test
    fun aLocalHttpsRepositoryTheAccountAlreadyHoldsIsStillRemovedWithATombstone() = runBlocking<Unit> {
        val server = fakeServer()
        val local = "https://nas.local/repo"
        val a = TestDevice(server, "A", initial = AppSnapshot(extensionRepositories = listOf(ExtensionRepo(baseUrl = local, name = "Nas"))))
        server.repositoryGuard = { false }
        try {
            a.signIn(register = true)
            val fields = mapOf("url" to JsonPrimitive(local), "name" to JsonPrimitive("Nas"), "trustedPublishers" to JsonArray(emptyList()))
            server.putRecord("alice", SyncKinds.REPOSITORY, local, fields) // an older version uploaded it
            assertTrue(a.sync())
            a.service.forgetRepository(local)
            assertTrue(a.sync())
            assertFalse(server.accountRecords("alice").getValue(SyncKinds.REPOSITORY to local).isLive, "removed from the account")
            assertTrue("$local tombstone" in server.repositoryPushes)
        } finally {
            a.close()
        }
    }
    @Test
    fun aRemoteRenameAfterAStopRenamesTheCategoryInPlaceAndMakesNoDuplicate() = runBlocking<Unit> {
        val server = fakeServer()
        val (b, a, _, categoryId) = removedAndNew(server)
        try {
            val key = assertNotNull(b.store.categoryUuid(categoryId))
            val held = assertNotNull(b.store.loadRecord(SyncKinds.CATEGORY, key)).state.fields.mapValues { it.value.value }
            b.service.onRemovalsWritten = { throw java.io.IOException("the cycle stopped") }
            assertFalse(b.sync())
            b.service.onRemovalsWritten = {}
            // Another device renamed it meanwhile.
            server.putRecord("alice", SyncKinds.CATEGORY, key, held + ("name" to JsonPrimitive("Renamed")))
            assertTrue(b.sync())
            val categories = b.repository.currentSnapshot.categories.filter { it.id != 0L }
            assertEquals(listOf(categoryId to "Renamed"), categories.map { it.id to it.name }, "renamed where it was, and no second category")
        } finally {
            a.close(); b.close()
        }
    }

    @Test
    fun aJournalThatIsSettledTwiceOrStopsHalfWayConverges() = runBlocking<Unit> {
        val server = fakeServer()
        // Merged with ADR-0015: the prune is stopped after its projection was published and before it reached the disk, so settling its
        // journal (`prune.run`) at the start of the next cycle has to write the snapshot first.
        val (setup, oldKey, _) = categoryGoneAndStopped(server, storage = true, stop = { it == PrunePoint.AfterChunk(1) })
        val (b, a) = setup.b to setup.a
        try {
            val fresh = b.repository.createCategory("New")
            // The snapshot cannot be written: the cycle stops before it promotes anything, the journal stays.
            b.onPersist = { throw java.io.IOException("the disk is full (injected)") }
            assertFalse(b.sync(), "the write failed: the cycle fails")
            assertTrue(b.pruneJournaled(), "and the journal is kept")
            assertNull(server.accountRecords("alice")[SyncKinds.CATEGORY to oldKey], "and nothing was promoted under the old uuid")
            b.onPersist = null
            assertTrue(b.sync())
            assertTrue(b.sync()) // the journal is looked at again: nothing left to do
            assertFalse(b.pruneJournaled())
            assertNull(server.accountRecords("alice")[SyncKinds.CATEGORY to oldKey])
            assertTrue(assertNotNull(b.store.categoryUuid(fresh.id)) != oldKey)
        } finally {
            a.close(); b.close()
        }
    }

    @Test
    fun aReadingPositionPutBackIsOnDiskBeforeTheResyncIsOver() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A")
        val b = TestDevice(server, "B", withStorage = true)
        try {
            val manga = a.repository.upsertManga(a.fixtures.manga("remote-4", "Four"))
            val chapter = a.repository.upsertChapters(a.fixtures.chapters(manga.id, "remote-4", listOf("u1"))).single()
            val scope = a.identity.scopeFor(chapter)!!
            fun locator(offset: Int) = ReadingLocator.Text(schemaVersion = 1, scope = scope, resourceId = "body", blockId = "b-1", offset = offset, progression = 0.25)
            a.repository.markChapterProgress(chapter.id, lastPageRead = 0, read = false, readAt = 1_700_000_500_000, lastLocator = locator(3))
            a.signIn(register = true)
            assertTrue(a.sync())
            b.signIn()
            assertTrue(b.sync())
            val created = b.repository.currentSnapshot.mangas.single()
            val chB = b.repository.upsertChapters(b.fixtures.chapters(created.id, "remote-4", listOf("u1"))).single()
            b.service.retryPendingRemote()
            Thread.sleep(5)
            a.repository.markChapterProgress(chapter.id, lastPageRead = 0, read = false, readAt = 1_700_000_900_000, lastLocator = locator(9))
            assertTrue(a.sync())
            val hash = WorkKey(1, TestSourceKey.packageId, TestSourceKey.sourceId, "remote-4").hash
            server.deleteRecord("alice", SyncKinds.HISTORY, hash, "${now()}:0:other")
            server.purgeRecord("alice", SyncKinds.HISTORY, hash)
            server.raiseFloor("alice")
            // Only the snapshot that holds the position put back fails to be written.
            val position = Regex("\"offset\"\\s*:\\s*9")
            val written = ArrayList<String>()
            b.onPersist = { json -> if (position.containsMatchIn(json)) throw java.io.IOException("the disk is full (injected)") else written += json }
            assertFalse(b.sync(), "the write failed: the resync is not over")
            assertTrue(b.resyncOwed(), "so its marker stays: a restart starts it over")
            b.onPersist = { json -> written += json }
            assertTrue(b.sync())
            assertFalse(b.resyncOwed())
            assertTrue(written.any { position.containsMatchIn(it) }, "the position was written before the marker went")
            assertEquals(9, (b.repository.currentSnapshot.histories.single { it.chapterId == chB.id }.lastLocator as ReadingLocator.Text).offset)
        } finally {
            a.close(); b.close()
        }
    }

    @Test
    fun aJournalIsNotSettledOnWhatIsOnlyInMemory() = runBlocking<Unit> {
        val server = fakeServer()
        val (b, a, _, categoryId) = removedAndNew(server, storage = true)
        try {
            val key = assertNotNull(b.store.categoryUuid(categoryId))
            server.deleteRecord("alice", SyncKinds.CATEGORY, key, "${now()}:0:other")
            server.purgeRecord("alice", SyncKinds.CATEGORY, key)
            server.raiseFloor("alice")
            b.onPersist = { throw java.io.IOException("the disk is full (injected)") }
            assertFalse(b.sync(), "the category is gone in memory only")
            assertFalse(b.sync(), "and the next cycle cannot write it either")
            assertNotNull(b.store.loadRecord(SyncKinds.CATEGORY, key), "so the record, the only trace of it, stays")
            assertEquals(categoryId, b.store.categoryLocalId(key))
            assertTrue(b.pruneJournaled())
        } finally {
            a.close(); b.close()
        }
    }

    // ---- the guard of the test server ---------------------------------------------------------------------------------------

    @Test
    fun theGuardCatchesARemovalOfARecordTheAccountDoesNotHoldWhateverItsAddressAndAnyUnsyncableAddressInAPackageOrAWork() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A")
        try {
            a.signIn(register = true)
            val token = assertNotNull(a.storedAccessToken())
            val api = SyncApi(server.client())
            val clock = "${now()}:0:probe"
            val later = "${now() + 1_000}:0:probe"
            val latest = "${now() + 2_000}:0:probe"
            val http = "http://10.0.0.2/repo"
            val work = WireWork(
                packageId = TestSourceKey.packageId, sourceId = TestSourceKey.sourceId, remoteId = "w", title = "Probe",
                hash = WorkKey(1, TestSourceKey.packageId, TestSourceKey.sourceId, "w").hash, repositoryUrl = http,
            )
            fun probe(vararg records: WirePushRecord, works: List<WireWork> = emptyList()) =
                runBlocking { api.push(server.baseUrl, token, WirePushRequest("probe-${server.pushCount}", 0, works, records.toList()), "none:0") }
            val removal = { url: String, at: String -> WirePushRecord(SyncKinds.REPOSITORY, url, deleted = WireDeleted(true, at)) }
            probe(removal(repoUrl, clock)) // https, but the account holds nothing of it
            probe(removal(http, clock))
            val package1 = WirePushRecord(
                SyncKinds.PACKAGE, pkg.packageId,
                fields = kotlinx.serialization.json.JsonObject(mapOf("repositoryUrl" to JsonPrimitive(http))),
                clocks = mapOf("repositoryUrl" to clock),
            )
            probe(package1)
            probe(works = listOf(work))
            assertEquals(4, server.repositoryViolations.size, server.repositoryViolations.toString())
            server.repositoryViolations.clear()
            // What it must let through: a removal of a record the account holds live.
            val whole = WirePushRecord(
                SyncKinds.REPOSITORY, repoUrl,
                fields = kotlinx.serialization.json.JsonObject(
                    mapOf("url" to JsonPrimitive(repoUrl), "name" to JsonPrimitive("n"), "trustedPublishers" to JsonArray(emptyList())),
                ),
                clocks = mapOf("url" to later, "name" to later, "trustedPublishers" to later),
                deleted = WireDeleted(false, later),
            )
            probe(whole)
            probe(removal(repoUrl, latest))
            assertEquals(emptyList(), server.repositoryViolations.toList())
            // A live record whose url field is not its key, or not a string.
            val other = "https://other.example.org/repo"
            fun live(key: String, url: kotlinx.serialization.json.JsonElement) = WirePushRecord(
                SyncKinds.REPOSITORY, key,
                fields = kotlinx.serialization.json.JsonObject(mapOf("url" to url, "name" to JsonPrimitive("n"), "trustedPublishers" to JsonArray(emptyList()))),
                clocks = mapOf("url" to latest, "name" to latest, "trustedPublishers" to latest),
                deleted = WireDeleted(false, latest),
            )
            probe(live(other, JsonPrimitive("https://elsewhere.example.org/repo")))
            probe(live(other, JsonPrimitive(7)))
            assertEquals(2, server.repositoryViolations.size, server.repositoryViolations.toString())
            server.repositoryViolations.clear()
            assertEquals(emptyList(), server.repositoryViolations.toList())
        } finally {
            a.close()
        }
    }
}
