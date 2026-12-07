package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.sync.v3.e2ee.SyncCipher
import dev.shinsou.kmp.contract.AccountPackage
import dev.shinsou.kmp.crypto.SodiumPrimitives
import dev.shinsou.kmp.data.AppSnapshot
import dev.shinsou.kmp.domain.model.ExtensionRepo
import dev.shinsou.kmp.sync.v3.e2ee.E2eeMode
import dev.shinsou.kmp.sync.v3.e2ee.E2eeTransitionPhase
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The review of the merge of ADR-0015 (sync E2EE) with docs/architecture/0017 (repository sync single state): a reset of the account, a change of
 * the encryption that leaves a blinded account, and a push whose gate answer changes after the batch was built never let a repository address
 * that may not leave the device go up.
 */
class SyncV3MergeReviewTest {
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
    private val source = TestSourceKey.packageId to TestSourceKey.sourceId

    private fun now() = System.currentTimeMillis()

    private suspend fun TestDevice.addTitle(remoteId: String, title: String) {
        val manga = repository.upsertManga(fixtures.manga(remoteId, title))
        repository.upsertChapters(fixtures.chapters(manga.id, remoteId, listOf("u1")))
    }

    private fun repositoriesOnTheAccount(server: FakeSyncServer) =
        server.accountRecords("alice").filter { it.key.first == SyncKinds.REPOSITORY && it.value.isLive }.keys.map { it.second }

    /** A device with the repository in its list, a title of a source from it and its package; everything synced while it was pinned. */
    private suspend fun pinnedDevice(server: FakeSyncServer, pinned: MutableSet<String>, syncable: (suspend (Set<String>) -> Set<String>)? = null): TestDevice {
        val a = TestDevice(
            server, "A", initial = AppSnapshot(extensionRepositories = listOf(repo)),
            repositorySyncable = { it in pinned }, repositoriesSyncable = syncable,
        )
        server.repositoryGuard = { isSyncableRepositoryUrl(it) && it in pinned }
        a.signIn(register = true)
        a.sources = mapOf(source to SyncSourceInfo("Test Source", "zh", repoUrl))
        a.addTitle("w1", "One")
        a.service.packagesChanged(listOf(pkg))
        assertTrue(a.sync())
        return a
    }

    // ---- HIGH 1: a reset of the account -------------------------------------------------------------------------

    @Test
    fun aResetOfTheAccountSendsNoRepositoryFromTheOldMirrorAndPlansThemAgainFromTheIntents() = runBlocking<Unit> {
        val server = fakeServer()
        val other = "https://other.example.org/repo"
        val http = "http://10.0.0.2:8080/repo"
        val pinned = hashSetOf(repoUrl, other)
        val a = TestDevice(
            server, "A",
            initial = AppSnapshot(extensionRepositories = listOf(repo, ExtensionRepo(baseUrl = other, name = "Other", signingKeyFingerprint = "cd34"))),
            repositorySyncable = { it in pinned },
        )
        server.repositoryGuard = { isSyncableRepositoryUrl(it) && it in pinned }
        try {
            a.addTitle("w1", "One")
            a.signIn(register = true)
            assertTrue(a.sync())
            assertEquals(setOf(repoUrl, other), repositoriesOnTheAccount(server).toSet())
            a.service.forgetRepository(other)
            assertTrue(a.sync())
            assertEquals(listOf(repoUrl), repositoriesOnTheAccount(server), "the other one was removed from the account")
            // An older version left a mirror row of an http repository; and the pinned one is not pinned any more.
            val clock = "${now()}:0:old"
            a.store.saveRecord(
                StoredRecord(
                    kind = SyncKinds.REPOSITORY, key = http, seq = 1,
                    state = LwwMerge.LocalState(
                        fields = mapOf(
                            "url" to LwwMerge.LocalField(JsonPrimitive(http), clock, dirty = false),
                            "name" to LwwMerge.LocalField(JsonPrimitive("Local"), clock, dirty = false),
                            "trustedPublishers" to LwwMerge.LocalField(JsonArray(emptyList()), clock, dirty = false),
                        ),
                        deleted = LwwMerge.LocalDeleted(false, clock, dirty = false),
                    ),
                ),
            )
            pinned -= repoUrl
            // The account is reset: what it held is gone, and this device owes the reconciliation of a reset.
            server.accountRecords("alice").keys.forEach { (kind, key) -> server.loseRecord("alice", kind, key) }
            a.oweReconciliation(ReconcileReason.Reset)
            val before = server.pushAttempts.size

            assertTrue(a.sync())

            assertNull(a.reconciliationDue(), "the reset is reconciled")
            val repositoryRecords = server.pushAttempts.drop(before).flatMap { it.request.records }.filter { it.kind == SyncKinds.REPOSITORY }
            assertEquals(emptyList(), repositoryRecords.map { it.key }, "no repository went up from the old mirror")
            assertTrue(server.pushAttempts.drop(before).any { attempt -> attempt.request.records.any { it.kind == SyncKinds.LIBRARY } }, "the rest went again")
            assertTrue(a.store.repositoryMirrorComplete(), "the mirror was built again from the account")
            assertNull(a.store.loadRecord(SyncKinds.REPOSITORY, http), "the old mirror is gone")
            assertEquals(RepoWant.Live, a.store.repoIntent(repoUrl)?.want, "the wishes are kept")
            assertEquals(RepoWant.Forget, a.store.repoIntent(other)?.want)
            assertEquals(0, a.store.pushableRecords(Int.MAX_VALUE, now(), ::retryAfterMillis).count { it.kind == SyncKinds.REPOSITORY })

            pinned += repoUrl
            assertTrue(a.sync())
            assertEquals(listOf(repoUrl), repositoriesOnTheAccount(server), "pinned again: it goes up through its plan, and only it")
        } finally {
            a.close()
        }
    }

    // ---- HIGH 2: leaving a blinded account --------------------------------------------------------------------------

    @Test
    fun leavingABlindedAccountTakesOutOfWhatIsStagedEveryAddressThatMayNoLongerLeave() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = fakeServer()
        val pinned = hashSetOf(repoUrl)
        val a = pinnedDevice(server, pinned)
        try {
            a.service.e2ee.enable(E2eeMode.Blinded)
            assertTrue(a.sync())
            // Sealed in the blinded account while it was pinned; it is not any more.
            pinned.clear()
            val before = server.stageBodies.size

            val decision = assertIs<E2eeTransitionPhase.NeedsDecision>(a.service.e2ee.startDisable())

            val refused = decision.report.items.filter { it.detail?.contains("repository_not_syncable") == true }.map { it.kind }.toSet()
            assertEquals(setOf(SyncKinds.PACKAGE, SyncKinds.REPOSITORY), refused, "what cannot go without its address is the user's to leave out")
            assertIs<E2eeTransitionPhase.Finalized>(a.service.e2ee.resolveRejections(omit = true))
            val staged = server.stageBodies.drop(before)
            assertTrue(staged.isNotEmpty())
            assertTrue(staged.none { repoUrl in it }, "the address never went up, in a work descriptor or in a record")
            assertTrue(server.accountRecords("alice").keys.none { it.first == SyncKinds.PACKAGE || it.first == SyncKinds.REPOSITORY })
        } finally {
            a.close()
        }
    }

    @Test
    fun aBlindedRemovalOfARepositoryTheGateNoLongerAllowsKeepsOnlyItsSealedIdentAndNeverThePlainUrl() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = fakeServer()
        val pinned = hashSetOf(repoUrl)
        val a = pinnedDevice(server, pinned)
        try {
            a.service.e2ee.enable(E2eeMode.Blinded)
            assertTrue(a.sync())
            assertEquals(1, repositoriesOnTheAccount(server).size, "synced while it was pinned")
            // Not pinned any more; the user still asks to remove it from the account (docs/architecture/0017 I2).
            pinned.clear()
            a.service.forgetRepository(repoUrl)
            val before = server.pushAttempts.size

            assertTrue(a.sync())

            val sent = server.pushAttempts.drop(before).flatMap { it.request.records }.filter { it.kind == SyncKinds.REPOSITORY }
            assertTrue(sent.isNotEmpty(), "the removal went up")
            assertTrue(sent.all { it.deleted?.value == true && it.fields.orEmpty().keys == setOf(SyncCipher.IDENT_FIELD) }, "a removal with its sealed ident only")
            assertTrue(sent.none { SyncWireJson.encodeToString(WirePushRecord.serializer(), it).contains(repoUrl) }, "the URL never goes in the clear")
            assertEquals(emptyList(), repositoriesOnTheAccount(server), "the account no longer holds it")
            assertEquals(emptyList(), server.repositoryViolations.toList())
        } finally {
            a.close()
        }
    }

    @Test
    fun aStagedUploadAsksTheGateAgainRightBeforeItGoesOut() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = fakeServer()
        val pinned = hashSetOf(repoUrl)
        // Armed: the pin is released right after the build of a page has been judged (the gate asks the pin twice when it waits for DNS).
        var armed = false
        var asked = 0
        val a = pinnedDevice(server, pinned) { urls ->
            val answer = urls.filterTo(HashSet()) { it in pinned }
            if (armed && repoUrl in urls && ++asked == 2) {
                armed = false
                pinned.clear()
            }
            answer
        }
        try {
            a.service.e2ee.enable(E2eeMode.Blinded)
            assertTrue(a.sync())
            val before = server.stageBodies.size
            armed = true

            val decision = assertIs<E2eeTransitionPhase.NeedsDecision>(a.service.e2ee.startDisable())

            assertTrue(!armed, "the pin was released between the build and the upload")
            assertTrue(decision.report.items.any { it.kind == SyncKinds.PACKAGE }, "judged again: the package is the user's to leave out")
            assertIs<E2eeTransitionPhase.Finalized>(a.service.e2ee.resolveRejections(omit = true))
            assertTrue(server.stageBodies.drop(before).none { repoUrl in it }, "what was built while it was pinned did not go up")
        } finally {
            a.close()
        }
    }

    // ---- HIGH 3: the gate of a push at every HTTP attempt ------------------------------------------------------------

    @Test
    fun aPushWhoseTokenIsRefreshedBeforeItsFirstAttemptIsJudgedAgainAfterTheRefresh() = runBlocking<Unit> {
        val server = fakeServer()
        val pinned = hashSetOf(repoUrl)
        lateinit var device: TestDevice
        var armed = false
        val a = TestDevice(
            server, "A", initial = AppSnapshot(extensionRepositories = listOf(repo)),
            repositoriesSyncable = { urls ->
                val answer = urls.filterTo(HashSet()) { it in pinned }
                // The push has judged its batch: the access token is now due for a refresh (this device's time moved on).
                if (armed && repoUrl in urls) {
                    armed = false
                    device.clockOffsetMillis = 2L * 24 * 60 * 60_000
                }
                answer
            },
        )
        device = a
        server.repositoryGuard = { isSyncableRepositoryUrl(it) && it in pinned }
        try {
            a.signIn(register = true)
            assertTrue(a.sync())
            a.sources = mapOf(source to SyncSourceInfo("Test Source", "zh", repoUrl))
            a.addTitle("w1", "One")
            a.service.packagesChanged(listOf(pkg))
            // While the refresh is on the network the user releases the pin.
            server.beforeRefresh = {
                server.beforeRefresh = null
                pinned.clear()
                a.clockOffsetMillis = 0
            }
            val refreshes = server.refreshAttempts.size
            armed = true

            assertTrue(a.sync())

            assertTrue(server.refreshAttempts.size > refreshes, "the token was refreshed before the push went")
            assertTrue(server.accountRecords("alice").keys.none { it.first == SyncKinds.PACKAGE }, "the package did not go")
            assertTrue(server.pushAttempts.all { attempt -> attempt.request.works.none { it.repositoryUrl == repoUrl } }, "nor did the work name it")
            assertTrue(server.accountRecords("alice").keys.any { it.first == SyncKinds.LIBRARY }, "the rest went")
        } finally {
            a.close()
        }
    }

    @Test
    fun theHalvesOfABatchRefusedAsAWholeAreJudgedAgainBeforeTheyGo() = runBlocking<Unit> {
        val server = fakeServer()
        val pinned = hashSetOf(repoUrl)
        val a = TestDevice(server, "A", initial = AppSnapshot(extensionRepositories = listOf(repo)), repositorySyncable = { it in pinned })
        server.repositoryGuard = { isSyncableRepositoryUrl(it) && it in pinned }
        try {
            a.signIn(register = true)
            assertTrue(a.sync())
            a.sources = mapOf(source to SyncSourceInfo("Test Source", "zh", repoUrl))
            a.addTitle("w1", "One")
            a.addTitle("w2", "Two")
            a.service.packagesChanged(listOf(pkg))
            val culprit = WorkKey(1, TestSourceKey.packageId, TestSourceKey.sourceId, "w2").hash
            server.refusePushOfKeys = setOf(culprit)
            // The first attempt carries everything while it is pinned, and is refused as a whole; the pin is released before the halves go.
            server.onPushAttempt = {
                server.onPushAttempt = null
                pinned.clear()
            }
            val before = server.pushAttempts.size

            a.sync()

            val attempts = server.pushAttempts.drop(before)
            assertTrue(attempts.size > 1, "the batch was split")
            assertTrue(attempts.drop(1).none { attempt -> attempt.request.records.any { it.kind == SyncKinds.PACKAGE } }, "no half carried the package")
            assertTrue(attempts.drop(1).all { attempt -> attempt.request.works.none { it.repositoryUrl == repoUrl } }, "nor a work naming it")
            assertTrue(server.accountRecords("alice").keys.none { it.first == SyncKinds.PACKAGE })
        } finally {
            a.close()
        }
    }
}
