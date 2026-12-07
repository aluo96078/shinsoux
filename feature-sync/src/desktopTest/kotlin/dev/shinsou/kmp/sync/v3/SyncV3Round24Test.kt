package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.data.AppSnapshot
import dev.shinsou.kmp.domain.model.ExtensionRepo
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The twenty-third review (docs/architecture/0017 section 9.29). */
class SyncV3Round24Test {
    private val source = TestSourceKey.packageId to TestSourceKey.sourceId
    private val repoUrl = "https://plugins.example.org/repo"
    private val repo = ExtensionRepo(baseUrl = repoUrl, name = "R")

    private fun workHash(remoteId: String) = WorkKey(1, TestSourceKey.packageId, TestSourceKey.sourceId, remoteId).hash

    // ---- 1: an old removal proves no removal from the account ---------------------------------------------------------------------------------

    @Test
    fun aLocalRemovalRecordOfAnInterimVersionDoesNotRemoveWhatAnotherDeviceAddedFromTheAccount() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = TestDevice(server, "A")
        val b = TestDevice(server, "B", initial = AppSnapshot(extensionRepositories = listOf(repo)))
        try {
            a.signIn(register = true)
            assertTrue(a.sync())
            b.signIn(register = false)
            assertTrue(b.sync()) // B adds the repository to the account
            assertTrue(server.accountRecords("alice").containsKey(SyncKinds.REPOSITORY to repoUrl))
            // A, on an interim version, had deleted the same repository here: a removal record that is not the account's copy.
            a.store.transaction {
                a.store.repoIntents().forEach { a.store.deleteRepoIntent(it.url) }
                a.store.saveRecord(StoredRecord(SyncKinds.REPOSITORY, repoUrl, state = LwwMerge.LocalState(emptyMap(), LwwMerge.LocalDeleted(true, "8:0:x", dirty = false), "8:0:x")))
            }
            a.store.setMeta(SyncV3Service.META_REPO_INTENT_VERSION, null)
            assertTrue(a.sync())
            assertTrue(a.store.repoIntent(repoUrl)?.want != RepoWant.Forget, "it never proved an explicit removal from the account")
            assertFalse(server.repositoryPushes.any { it.endsWith("tombstone") }, "no tombstone went up")
            assertTrue(server.accountRecords("alice").containsKey(SyncKinds.REPOSITORY to repoUrl), "B's repository is still on the account")
        } finally {
            a.close(); b.close()
        }
    }

    // ---- 2: a rescan does not upload a repository that is gone from the library -----------------------------------------------------------------

    @Test
    fun aRepositoryDeletedHereWhoseIntentWasNotWrittenIsNotUploadedByTheRescan() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = TestDevice(server, "A")
        try {
            a.signIn(register = true)
            a.repository.upsertExtensionRepository(repo)
            val live = assertNotNull(a.store.repoIntent(repoUrl)).also { assertEquals(RepoWant.Live, it.want) }
            a.repository.deleteExtensionRepository(repoUrl)
            a.store.saveRepoIntent(live) // the write of "none" that failed: the intent still wants it live
            a.store.setMeta(SyncV3Service.META_INITIAL_DONE, "0")
            assertTrue(a.sync())
            assertTrue(a.store.repoIntent(repoUrl)?.want != RepoWant.Live, "the rescan checked the intent against the snapshot")
            assertFalse(server.accountRecords("alice").containsKey(SyncKinds.REPOSITORY to repoUrl), "and nothing was uploaded")
        } finally {
            a.close()
        }
    }

    // ---- 3: a clock given to a revival is the hybrid clock's own ---------------------------------------------------------------------------------

    @Test
    fun aDeletionMadeRightAfterARevivalInTheSameMillisecondWins() = runBlocking<Unit> {
        val a = TestDevice(FakeSyncServer(), "A")
        try {
            a.signIn(register = true)
            val keeper = SyncClockKeeper(a.store) { 5_000L }.also { it.install("testdev") }
            val ref = mangaRef(9)
            a.store.mark(listOf(DirtyEntry(SyncKinds.LIBRARY, ref, DirtyEntry.DELETED_FIELD, "5000:3:x", "true")))
            SeedMerge(a.store, keeper).write(listOf(DirtyEntry(SyncKinds.LIBRARY, ref, DirtyEntry.DELETED_FIELD, keeper.clockAt(0), "false")))
            val revival = a.store.dirtyFor(SyncKinds.LIBRARY, ref).single().clock
            assertTrue(LwwMerge.compare(revival, "5000:3:x") > 0, "after the removal it revives")
            val deletion = keeper.nextClock() // the user removes the title at once, in the same millisecond
            assertTrue(LwwMerge.compare(deletion, revival) > 0, "the deletion wins: $deletion after $revival")
            val stored = SyncClock.parse(assertNotNull(a.store.meta(SyncV3Service.META_HLC)))
            assertTrue(stored >= SyncClock.parse(revival), "the clock was stored when it was given")
        } finally {
            a.close()
        }
    }

    // ---- 4: the owed set is bounded without leaving a gap ----------------------------------------------------------------------------------------

    @Test
    fun anOwedSetThatGivesUpEntriesNoLongerSaysTheDescriptorsAreAllDone() = runBlocking<Unit> {
        val a = TestDevice(FakeSyncServer(), "A")
        try {
            a.signIn(register = true)
            a.store.setMeta(SyncV3Service.META_DESCRIPTORS, "done")
            assertFalse(a.store.saveOwed((1..1_000).map { OwedDescriptor("h$it") }), "at the bound: nothing is given up")
            a.store.addOwedDescriptors(setOf("one-more"), now = 1)
            assertNull(a.store.meta(SyncV3Service.META_DESCRIPTORS), "one was given up: the next round describes every work again")
            assertEquals(1_000, a.store.owedDescriptors().size)
        } finally {
            a.close()
        }
    }

    @Test
    fun everyWorkGetsItsRepositoryEvenWhenMoreThanTheBoundWereOwedAtOnce() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = TestDevice(server, "A")
        try {
            a.signIn(register = true)
            a.sources = mapOf(source to SyncSourceInfo("Test Source", "zh", repoUrl))
            var failing = true
            a.resolveHost = { _ -> if (failing) error("no network") else listOf("93.184.216.34") }
            val count = 1_001
            for (i in 1..count) a.repository.upsertManga(a.fixtures.manga("w$i", "w$i"))
            assertTrue(a.sync())
            assertTrue(a.sync())
            assertTrue(a.store.owedDescriptors().size <= 1_000)
            // A round that goes on with the description does not send the whole batch again: the works that wait for their time stay.
            val before = server.pushAttempts.size
            assertTrue(a.sync())
            val resent = server.pushAttempts.drop(before).sumOf { it.request.works.size }
            assertTrue(resent < 100, "only the work that was given up is described again, not all $count: $resent")
            failing = false
            a.clockOffsetMillis = 120_000L
            assertTrue(a.sync())
            assertTrue(a.sync())
            val missing = (1..count).filter { server.accountWork("alice", workHash("w$it"))?.repositoryUrl != repoUrl }
            assertEquals(emptyList(), missing, "every work, including the one that was given up, has its repository")
            assertEquals(emptySet(), a.store.owedDescriptors())
        } finally {
            a.close()
        }
    }

    // ---- 5: an IPv4-mapped address is not a public address ---------------------------------------------------------------------------------------

    @Test
    fun anIpv4MappedAddressIsRefusedWholeAndANat64OneIsJudgedByTheAddressInIt() {
        listOf("::ffff:8.8.8.8", "::ffff:808:808", "::ffff:0:0", "::ffff:93.184.216.34", "[::ffff:8.8.8.8]").forEach { assertFalse(isPubliclyRoutableAddress(it), it) }
        assertTrue(isPubliclyRoutableAddress("64:ff9b::808:808"))
        assertFalse(isPubliclyRoutableAddress("64:ff9b::a00:1"))
        assertFalse(isPubliclyRoutableAddress("64:ff9b::c0a8:1"))
        assertFalse(isPubliclyRoutableAddress("64:ff9b:1::808:808"))
    }

    @Test
    fun theJvmAnswersARecordWithItsDottedIpv4NotAMappedForm() {
        // What the desktop resolver and the Android DnsResolver (both InetAddress) hand the gate: the JDK turns a mapped address into an Inet4Address.
        val answers = java.net.InetAddress.getAllByName("::ffff:8.8.8.8").map { it.hostAddress }
        assertEquals(listOf("8.8.8.8"), answers)
        assertTrue(isPubliclyRoutableAddress(answers.single()))
    }
}
