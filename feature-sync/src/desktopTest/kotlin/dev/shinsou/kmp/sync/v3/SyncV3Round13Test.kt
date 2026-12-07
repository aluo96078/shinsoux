package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.contract.AccountPackage
import dev.shinsou.kmp.data.AppSnapshot
import dev.shinsou.kmp.domain.model.Category
import dev.shinsou.kmp.domain.model.ExtensionRepo
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The thirteenth review (docs/architecture/0017 section 9.19). */
class SyncV3Round13Test {
    private val servers = ArrayList<FakeSyncServer>()

    private fun fakeServer(): FakeSyncServer = FakeSyncServer().also {
        it.repositoryGuard = ::isSyncableRepositoryUrl
        servers += it
    }

    @AfterTest
    fun nothingWrongWentUp() {
        servers.forEach { assertEquals(emptyList(), it.repositoryViolations.toList(), "what the server's guard objected to") }
    }

    private fun now() = System.currentTimeMillis()
    private fun workHash(remoteId: String) = WorkKey(1, TestSourceKey.packageId, TestSourceKey.sourceId, remoteId).hash
    private val repoUrl = "https://plugins.example.org/repo"
    private val source = TestSourceKey.packageId to TestSourceKey.sourceId

    private suspend fun TestDevice.addTitle(remoteId: String): Long {
        val manga = repository.upsertManga(fixtures.manga(remoteId, remoteId))
        repository.upsertChapters(fixtures.chapters(manga.id, remoteId, listOf("u1")))
        return manga.id
    }

    private fun AppSnapshot.withCategories(vararg categories: Category) =
        copy(categories = listOf(Category.Default) + categories, mangaCategories = mangaCategories.filter { l -> l.categoryId == 0L || categories.any { it.id == l.categoryId } })

    private fun liveRepositories(server: FakeSyncServer) =
        server.accountRecords("alice").filter { it.key.first == SyncKinds.REPOSITORY && it.value.isLive }.keys.map { it.second }

    // ---- 1: an address written as a number goes through the same rule as an answer -------------------------------------------

    @Test
    fun anAddressWrittenAsANumberIsJudgedLikeAnAnswer() = runBlocking<Unit> {
        val gate = RepositoryAddressGate({ emptyList() }, ::now)
        val refused = listOf(
            "https://100.64.0.1/r", "https://198.18.0.1/r", "https://169.254.9.9/r", "https://[fc00::1]/r", "https://[64:ff9b::a00:1]/r",
            "https://[::ffff:100.64.0.1]/r", "https://192.0.2.7/r", "https://0.0.0.0/r",
        )
        refused.forEach { assertTrue(gate.allowed(setOf(it)).isEmpty(), it) }
        assertEquals(setOf("https://8.8.8.8/r"), gate.allowed(setOf("https://8.8.8.8/r")))
        assertEquals(setOf("https://[64:ff9b::808:808]/r"), gate.allowed(setOf("https://[64:ff9b::808:808]/r")), "a NAT64 address of a public host")
    }

    @Test
    fun aCarrierGradeAddressIsUploadedByNoPath() = runBlocking<Unit> {
        val server = fakeServer()
        val url = "https://100.64.0.1/repo"
        server.deniedHosts = setOf("100.64.0.1")
        val a = TestDevice(server, "A", initial = AppSnapshot(extensionRepositories = listOf(ExtensionRepo(baseUrl = url, name = "Cg", signingKeyFingerprint = "ab12"))))
        try {
            a.signIn(register = true)
            a.sources = mapOf(source to SyncSourceInfo("Test Source", "zh", url))
            a.addTitle("w1")
            a.service.packagesChanged(listOf(AccountPackage("zh.p~0123456789abcdef", url, "P", "1.0", 1, "ab12")))
            assertTrue(a.sync())
            assertTrue(a.sync())
            assertTrue(server.accountRecords("alice").none { it.key.first == SyncKinds.REPOSITORY || it.key.first == SyncKinds.PACKAGE })
            assertNull(server.accountWork("alice", workHash("w1"))?.repositoryUrl)
        } finally {
            a.close()
        }
    }

    // ---- 2: the pin is read again once the names are answered ----------------------------------------------------------------

    @Test
    fun aPinReleasedWhileTheNameIsBeingResolvedIsNotSentWith() = runBlocking<Unit> {
        val server = fakeServer()
        val pinned = hashSetOf(repoUrl)
        server.repositoryGuard = { it in pinned }
        val a = TestDevice(
            server, "A",
            initial = AppSnapshot(extensionRepositories = listOf(ExtensionRepo(baseUrl = repoUrl, name = "R", signingKeyFingerprint = "ab12"))),
            repositorySyncable = { it in pinned },
        )
        try {
            a.signIn(register = true)
            a.resolveHost = { _ -> pinned.clear(); listOf("93.184.216.34") } // released while the resolver works
            a.service.packagesChanged(listOf(AccountPackage("zh.p~0123456789abcdef", repoUrl, "P", "1.0", 1, "ab12")))
            assertTrue(a.sync())
            assertEquals(emptyList(), liveRepositories(server), "the repository did not go")
            assertTrue(server.accountRecords("alice").none { it.key.first == SyncKinds.PACKAGE }, "nor the package")
        } finally {
            a.close()
        }
    }

    // ---- 3: a whole replacement whose snapshot never reached the file (docs/architecture/0017 section 9.21: nothing is applied before it has) ----

    @Test
    fun aWholeReplacementThatDidNotReachTheFileLeavesTheBindingsAloneAndIsDroppedAtTheNextStart() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A", withStorage = true)
        try {
            a.signIn(register = true)
            val read = a.repository.createCategory("Read")
            assertTrue(a.sync())
            val uuid = assertNotNull(a.store.categoryUuid(read.id))
            val onDisk = a.repository.currentSnapshot
            a.onPersist = { throw java.io.IOException("the process died before the file was written") }
            assertFailsWith<java.io.IOException> {
                a.repository.replaceSnapshot(onDisk.withCategories(Category(id = 50, name = "Read", sort = 1)))
            }
            assertEquals(uuid, a.store.categoryUuid(read.id), "the binding is where the file has the category: nothing moved yet")
            assertNull(a.store.categoryUuid(50))
            assertNotNull(a.store.meta(SyncV3Service.META_PENDING_REMAP), "the replacement waits in the journal")
            // The next start finds the old snapshot in the file.
            a.service.dirty.startNewSession()
            a.service.dirty.settlePendingRemap(onDisk.revision)
            assertEquals(uuid, a.store.categoryUuid(read.id))
            assertNull(a.store.categoryUuid(50))
            assertNull(a.store.meta(SyncV3Service.META_PENDING_REMAP), "and it is dropped: it did not happen")
        } finally {
            a.close()
        }
    }

    @Test
    fun aWholeReplacementThatReachedTheFileIsAppliedAndNothingIsLeftInTheJournal() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A", withStorage = true)
        try {
            a.signIn(register = true)
            val read = a.repository.createCategory("Read")
            assertTrue(a.sync())
            val uuid = assertNotNull(a.store.categoryUuid(read.id))
            a.onPersist = { }
            a.repository.replaceSnapshot(a.repository.currentSnapshot.withCategories(Category(id = 50, name = "Read", sort = 1)))
            assertNull(a.store.meta(SyncV3Service.META_PENDING_REMAP), "durable: applied")
            assertEquals(uuid, a.store.categoryUuid(50))
            a.service.dirty.startNewSession()
            a.service.dirty.settlePendingRemap(a.repository.currentSnapshot.revision)
            assertEquals(uuid, a.store.categoryUuid(50))
        } finally {
            a.close()
        }
    }

    // ---- 4: a promotion that read its snapshot before a whole replacement ------------------------------------------------------

    @Test
    fun aWholeReplacementBetweenThePromotionsSnapshotAndItsMarksUsesNothingUp() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A")
        try {
            a.signIn(register = true)
            val read = a.repository.createCategory("Read")
            assertTrue(a.sync())
            val uuid = assertNotNull(a.store.categoryUuid(read.id))
            a.repository.upsertCategory(read.copy(flags = 5)) // marked, not promoted: the ref is in the list the promotion reads
            a.service.onBeforePromoteChunks = {
                a.service.onBeforePromoteChunks = {}
                // The id now stands for another category: the marks the restore wrote for it are read with the snapshot that has "Read".
                runBlocking { a.repository.replaceSnapshot(a.repository.currentSnapshot.withCategories(Category(id = read.id, name = "Other", sort = 1))) }
            }
            assertTrue(a.sync())
            assertTrue(a.sync())
            val account = server.accountRecords("alice")
            assertFalse(account.getValue(SyncKinds.CATEGORY to uuid).isLive, "the old category is removed")
            val key = assertNotNull(a.store.categoryUuid(read.id))
            assertTrue(key != uuid)
            assertEquals(JsonPrimitive("Other"), account.getValue(SyncKinds.CATEGORY to key).fields["name"]?.value, "and the new one went up with its own name, not the old one's")
        } finally {
            a.close()
        }
    }

    // ---- 5: a projection that only binds goes through the revision check ------------------------------------------------------

    @Test
    fun aBindingOnlyProjectionIsRefusedWhenAWholeReplacementCameFirst() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A")
        val b = TestDevice(server, "B")
        try {
            b.signIn(register = true)
            assertTrue(b.sync())
            val local = b.repository.createCategory("Fresh")
            b.store.deleteDirty(b.store.allDirty()) // the local one is not on the account, and is not to be sent
            a.signIn()
            val mine = a.repository.createCategory("Fresh")
            assertTrue(a.sync())
            val uuid = assertNotNull(a.store.categoryUuid(mine.id))
            var once = true
            b.service.onBeforeProjectionPublish = {
                if (once) {
                    once = false
                    b.repository.replaceSnapshot(b.repository.currentSnapshot.withCategories(Category(id = local.id, name = "Other", sort = 1)))
                }
            }
            val revision = b.repository.currentSnapshot.revision
            assertTrue(b.sync())
            val bound = assertNotNull(b.store.categoryLocalId(uuid))
            assertEquals("Fresh", b.repository.currentSnapshot.categories.single { it.id == bound }.name, "bound to a category that is Fresh, not to the one that took the id")
            assertTrue(b.repository.currentSnapshot.revision > revision)
        } finally {
            a.close(); b.close()
        }
    }

    @Test
    fun aProjectionThatOnlyAdoptsACategoryByNameStillGoesThroughTheRevisionCheck() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A")
        val b = TestDevice(server, "B")
        try {
            b.signIn(register = true)
            assertTrue(b.sync())
            b.repository.createCategory("Fresh")
            b.store.deleteDirty(b.store.allDirty())
            a.signIn()
            a.repository.createCategory("Fresh")
            assertTrue(a.sync())
            val revision = b.repository.currentSnapshot.revision
            assertTrue(b.sync())
            assertTrue(b.repository.currentSnapshot.revision > revision, "published through the check, though the snapshot is as it was")
        } finally {
            a.close(); b.close()
        }
    }

    // ---- 6: the clock correction moves the wish for every spelling too ---------------------------------------------------------

    @Test
    fun aClockCorrectionMovesTheForgetScopeAndALaterAddOnAnotherDeviceStands() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A", initial = AppSnapshot(extensionRepositories = listOf(ExtensionRepo(baseUrl = repoUrl, name = "R", signingKeyFingerprint = "ab12"))))
        try {
            a.signIn(register = true)
            assertTrue(a.sync())
            a.clockOffsetMillis = 24L * 60 * 60_000 // a day ahead
            a.service.forgetRepositories(listOf(repoUrl), repoUrl)
            a.clockOffsetMillis = 0L
            a.sync()
            a.sync()
            val scope = assertNotNull(a.store.forgetScopes()[repoUrl])
            assertTrue(SyncClock.parse(scope).millis <= now() + 300_000, "the wish is back at this device's real time")
            // Another device adds the repository back, under a spelling this one has not downloaded.
            server.putRecord("alice", SyncKinds.REPOSITORY, "$repoUrl/index.json", mapOf("url" to JsonPrimitive("$repoUrl/index.json")), clock = "${now() + 5_000}:0:other")
            a.sync()
            a.sync()
            assertTrue(server.accountRecords("alice").getValue(SyncKinds.REPOSITORY to "$repoUrl/index.json").isLive, "the add made after the removal stands")
        } finally {
            a.close()
        }
    }

    // ---- 8: the scope and the records it reaches are one transaction -------------------------------------------------------------

    @Test
    fun aRemovalFromTheAccountWritesItsScopeAndItsKeysTogetherOrNotAtAll() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A", initial = AppSnapshot(extensionRepositories = listOf(ExtensionRepo(baseUrl = repoUrl, name = "R", signingKeyFingerprint = "ab12"))))
        try {
            a.signIn(register = true)
            assertTrue(a.sync())
            a.driver.failWrite = { sql -> sql.contains("sync3_repo_forget_scope", ignoreCase = true) }
            assertFailsWith<java.io.IOException> { a.service.forgetRepositories(listOf(repoUrl), repoUrl) }
            a.driver.failWrite = null
            assertEquals(RepoWant.Live, a.store.repoIntent(repoUrl)?.want, "no key was marked without its scope")
        } finally {
            a.close()
        }
    }

    // ---- 9: a resolver that never answers does not hold the cycle -----------------------------------------------------------------

    @Test
    fun aResolverThatNeverAnswersEndsTheBatchAtItsTimeoutAndTheCycleGoesOn() = runBlocking<Unit> {
        val server = fakeServer()
        val fine = "https://fine.example.org/repo"
        val a = TestDevice(
            server, "A",
            initial = AppSnapshot(
                extensionRepositories = listOf(
                    ExtensionRepo(baseUrl = repoUrl, name = "R", signingKeyFingerprint = "ab12"),
                    ExtensionRepo(baseUrl = fine, name = "Fine", signingKeyFingerprint = "ab12"),
                ),
            ),
        )
        try {
            a.signIn(register = true)
            a.addTitle("w1")
            // One name blocks its thread and cannot be cancelled; the other answers at once.
            a.resolveHost = { host -> if (host == "plugins.example.org") { Thread.sleep(40_000); emptyList() } else listOf("93.184.216.34") }
            val started = System.currentTimeMillis()
            assertTrue(a.sync(), "the cycle does not fail")
            val took = System.currentTimeMillis() - started
            assertTrue(took < 12_000, "the batch stopped waiting after its timeout: $took ms")
            assertEquals(listOf(fine), liveRepositories(server), "the name that answered went up, the stuck one did not")
            assertTrue(server.accountRecords("alice").keys.any { it.first == SyncKinds.LIBRARY }, "the other kinds went")
            val again = System.currentTimeMillis()
            assertTrue(a.sync(), "and the next cycle can go on: the lookup in progress is waited for, not started again")
            assertTrue(System.currentTimeMillis() - again < 12_000)
        } finally {
            a.close()
        }
    }

    // ---- 10: a descriptor left without its address only because the name did not resolve is sent again --------------------------------

    @Test
    fun aWorkLeftWithoutItsRepositoryByAFailedLookupGetsItLater() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A")
        try {
            a.signIn(register = true)
            a.sources = mapOf(source to SyncSourceInfo("Test Source", "zh", repoUrl))
            a.addTitle("w1")
            var failing = true
            a.resolveHost = { _ -> if (failing) error("no network") else listOf("93.184.216.34") }
            assertTrue(a.sync())
            assertNull(server.accountWork("alice", workHash("w1"))?.repositoryUrl, "left out: the name did not resolve")
            failing = false
            a.clockOffsetMillis = 120_000L // the first backoff (a minute) is over
            assertTrue(a.sync())
            assertEquals(repoUrl, server.accountWork("alice", workHash("w1"))?.repositoryUrl, "sent when it did")
        } finally {
            a.close()
        }
    }

    @Test
    fun aWorkPushedWithItsRecordsWithoutItsRepositoryByAFailedLookupGetsItWithTheNextDescriptors() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A")
        try {
            a.signIn(register = true)
            a.sources = mapOf(source to SyncSourceInfo("Test Source", "zh", repoUrl))
            a.addTitle("w1")
            assertTrue(a.sync())
            assertEquals(repoUrl, server.accountWork("alice", workHash("w1"))?.repositoryUrl)
            var failing = true
            a.resolveHost = { _ -> if (failing) error("no network") else listOf("93.184.216.34") }
            a.addTitle("w2") // new records, whose work goes with them
            a.clockOffsetMillis = 120_000L // the answer of the first cycle is no longer remembered
            assertTrue(a.sync())
            assertNull(server.accountWork("alice", workHash("w2"))?.repositoryUrl)
            failing = false
            a.clockOffsetMillis = 240_000L
            assertTrue(a.sync())
            assertEquals(repoUrl, server.accountWork("alice", workHash("w2"))?.repositoryUrl, "its descriptors were sent again once the name resolved")
        } finally {
            a.close()
        }
    }

    @Test
    fun aWorkWhoseRepositoryIsRefusedForGoodIsNotSentAgainAndAgain() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A")
        try {
            a.signIn(register = true)
            a.sources = mapOf(source to SyncSourceInfo("Test Source", "zh", repoUrl))
            a.resolveHost = { _ -> listOf("10.0.0.5") } // the user's own network: a verdict, not a failure
            a.addTitle("w1")
            assertTrue(a.sync())
            assertTrue(a.sync())
            val pushes = server.pushAttempts.size
            assertTrue(a.sync())
            assertTrue(a.sync())
            assertEquals(pushes, server.pushAttempts.size, "nothing is sent again")
            assertNull(server.accountWork("alice", workHash("w1"))?.repositoryUrl)
        } finally {
            a.close()
        }
    }

    // ---- 11: the default category ---------------------------------------------------------------------------------------------------

    @Test
    fun aRestoreThatChangesTheDefaultCategorysFlagsSendsThem() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A")
        try {
            a.signIn(register = true)
            assertTrue(a.sync())
            a.repository.replaceSnapshot(a.repository.currentSnapshot.copy(categories = listOf(Category.Default.copy(flags = 7))))
            assertTrue(a.sync())
            assertTrue(a.sync())
            assertEquals(JsonPrimitive(7), server.accountRecords("alice").getValue(SyncKinds.CATEGORY to "default").fields["flags"]?.value)
        } finally {
            a.close()
        }
    }

    // ---- 12: the count follows the gate ------------------------------------------------------------------------------------------------

    @Test
    fun aPackageTheGateRefusedIsNotCountedAndAFailedLookupDoesNotMoveTheCount() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A")
        try {
            a.signIn(register = true)
            val url = "https://count.example.org/repo"
            a.service.packagesChanged(listOf(AccountPackage("zh.p~0123456789abcdef", url, "P", "1.0", 1, "ab12")))
            var mode = "private"
            a.resolveHost = { _ -> if (mode == "private") listOf("10.0.0.5") else error("no network") }
            assertTrue(a.sync())
            assertEquals(0, a.service.state.value.pendingCount, "refused: nothing the user can do is waiting")
            a.clockOffsetMillis = 120_000L // the answer is no longer remembered
            mode = "fails"
            assertTrue(a.sync())
            assertEquals(0, a.service.state.value.pendingCount, "a failed lookup keeps what was known")
            mode = "public"
            a.resolveHost = { _ -> listOf("93.184.216.34") }
            a.clockOffsetMillis = 300_000L
            assertTrue(a.sync())
            assertTrue(server.accountRecords("alice").keys.any { it.first == SyncKinds.PACKAGE })
            assertEquals(0, a.service.state.value.pendingCount)
        } finally {
            a.close()
        }
    }
}
