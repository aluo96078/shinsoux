package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.domain.model.ExtensionRepo
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The twenty-second review (docs/architecture/0017 section 9.28). */
class SyncV3Round23Test {
    private val source = TestSourceKey.packageId to TestSourceKey.sourceId
    private val repoUrl = "https://plugins.example.org/repo"

    private fun workHash(remoteId: String) = WorkKey(1, TestSourceKey.packageId, TestSourceKey.sourceId, remoteId).hash

    private suspend fun TestDevice.addTitle(remoteId: String): Long {
        val manga = repository.upsertManga(fixtures.manga(remoteId, remoteId))
        repository.upsertChapters(fixtures.chapters(manga.id, remoteId, listOf("u1")))
        return manga.id
    }

    // ---- 1: a rescan merges with the marks by the snapshot's own evidence -------------------------------------------------------------------

    private fun clockOf(millis: Long) = "$millis:0:x"

    private fun merge(a: TestDevice, seed: List<DirtyEntry>) {
        val keeper = SyncClockKeeper(a.store) { System.currentTimeMillis() }.also { it.install("testdev") }
        SeedMerge(a.store, keeper).write(seed)
    }

    @Test
    fun aRemovalTheSnapshotDisprovesLosesToTheSeedWhateverItsClock() = runBlocking<Unit> {
        val a = TestDevice(FakeSyncServer(), "A")
        try {
            a.signIn(register = true)
            val ref = mangaRef(7)
            val removal = DirtyEntry(SyncKinds.LIBRARY, ref, DirtyEntry.DELETED_FIELD, clockOf(9_000), "true")
            a.store.mark(listOf(removal))
            // t1 add, t2 remove (marked), t3 add again whose mark was lost: the snapshot has it, with no time that is later than t2.
            merge(a, listOf(DirtyEntry(SyncKinds.LIBRARY, ref, DirtyEntry.DELETED_FIELD, clockOf(1_000), "false"), DirtyEntry(SyncKinds.LIBRARY, ref, "addedAt", clockOf(1_000))))
            val now = a.store.dirtyFor(SyncKinds.LIBRARY, ref).associateBy { it.field }
            assertEquals("false", now.getValue(DirtyEntry.DELETED_FIELD).aux, "the title is live again")
            assertTrue(LwwMerge.compare(now.getValue(DirtyEntry.DELETED_FIELD).clock, removal.clock) > 0, "and wins over the removal")
            assertNotNull(now["addedAt"])
        } finally {
            a.close()
        }
    }

    @Test
    fun aMarkThatIsThereStaysWhateverTheTimeOfTheSeed() = runBlocking<Unit> {
        val a = TestDevice(FakeSyncServer(), "A")
        try {
            a.signIn(register = true)
            val ref = chapterRef(5)
            a.store.mark(listOf(DirtyEntry(SyncKinds.UNIT, ref, "read", clockOf(2_000)), DirtyEntry(SyncKinds.UNIT, ref, "bookmarked", clockOf(5_000))))
            merge(a, listOf(DirtyEntry(SyncKinds.UNIT, ref, "read", clockOf(3_000)), DirtyEntry(SyncKinds.UNIT, ref, "bookmarked", clockOf(4_000)), DirtyEntry(SyncKinds.UNIT, ref, "lastPageIndex", clockOf(4_000))))
            val now = a.store.dirtyFor(SyncKinds.UNIT, ref).associate { it.field to it.clock }
            assertEquals(clockOf(2_000), now["read"], "a seed that is later does not lift the clock of the edit (section 9.31)")
            assertEquals(clockOf(5_000), now["bookmarked"])
            assertEquals(clockOf(4_000), now["lastPageIndex"], "no mark there: the seed goes in with its own time")
        } finally {
            a.close()
        }
    }

    @Test
    fun aTombstoneWithARecordKeyOfItsOwnIsNeverReplacedByASeed() = runBlocking<Unit> {
        val a = TestDevice(FakeSyncServer(), "A")
        try {
            a.signIn(register = true)
            val ref = mangaRef(3)
            val tomb = DirtyEntry(SyncKinds.HISTORY, ref, DirtyEntry.DELETED_FIELD, clockOf(8_000), "true", "key-1", "work", "unit")
            a.store.mark(listOf(tomb))
            merge(a, listOf(DirtyEntry(SyncKinds.HISTORY, ref, "lastReadAt", clockOf(1_000)), DirtyEntry(SyncKinds.HISTORY, ref, DirtyEntry.DELETED_FIELD, clockOf(9_999), "false")))
            assertEquals(tomb, a.store.dirtyFor(SyncKinds.HISTORY, ref).single { it.field == DirtyEntry.DELETED_FIELD })
        } finally {
            a.close()
        }
    }

    @Test
    fun aKindWithoutATimeInTheSnapshotKeepsItsMarkAndAnExistingRemovalGetsTheNextClock() = runBlocking<Unit> {
        val a = TestDevice(FakeSyncServer(), "A")
        try {
            a.signIn(register = true)
            val ref = categoryRef(4)
            a.store.mark(listOf(DirtyEntry(SyncKinds.CATEGORY, ref, "name", clockOf(7_000))))
            merge(a, listOf(DirtyEntry(SyncKinds.CATEGORY, ref, "name", clockOf(0)), DirtyEntry(SyncKinds.CATEGORY, ref, "flags", clockOf(0))))
            assertEquals(clockOf(7_000), a.store.dirtyFor(SyncKinds.CATEGORY, ref).single { it.field == "name" }.clock, "no time in the snapshot: the edit stays")
            // A removal of a thing whose seed has no register: the register goes back to live one step after the removal.
            val chapter = chapterRef(6)
            a.store.mark(listOf(DirtyEntry(SyncKinds.UNIT, chapter, DirtyEntry.DELETED_FIELD, clockOf(6_000), "true")))
            merge(a, listOf(DirtyEntry(SyncKinds.UNIT, chapter, "read", clockOf(1_000))))
            val register = a.store.dirtyFor(SyncKinds.UNIT, chapter).single { it.field == DirtyEntry.DELETED_FIELD }
            assertEquals("false", register.aux)
            assertTrue(LwwMerge.compare(register.clock, clockOf(6_000)) > 0, "after the removal, as the clock itself gave it (section 9.29)")
        } finally {
            a.close()
        }
    }

    @Test
    fun aRescanAfterAReAddKeepsTheTitleLiveOnTheAccount() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = TestDevice(server, "A")
        try {
            a.signIn(register = true)
            val id = a.addTitle("w1")
            if (!a.repository.currentSnapshot.mangas.single { it.id == id }.favorite) a.repository.toggleMangaFavorite(id) // t1: in the library
            assertTrue(a.sync())
            a.repository.toggleMangaFavorite(id) // t2: removed, marked
            a.store.setMeta(SyncV3Service.META_INITIAL_DONE, "0")
            a.repository.toggleMangaFavorite(id) // t3: re-added; a rescan runs at the next cycle
            assertTrue(a.sync())
            assertTrue(a.repository.currentSnapshot.mangas.single { it.id == id }.favorite, "still a favorite here")
            assertTrue(a.sync())
            assertTrue(a.repository.currentSnapshot.mangas.single { it.id == id }.favorite, "and after the account's answer")
        } finally {
            a.close()
        }
    }

    // ---- 2: a removal mark of the format before the intents is not a removal from the account -----------------------------------------------

    @Test
    fun aRemovalMarkAndItsPromotedFormOfTheOldFormatLeaveTheAccountAndTheMarkAlone() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = TestDevice(server, "A", initial = dev.shinsou.kmp.data.AppSnapshot(extensionRepositories = listOf(ExtensionRepo(baseUrl = repoUrl, name = "R"))))
        try {
            a.signIn(register = true)
            assertTrue(a.sync())
            val before = server.repositoryPushes.size
            a.repository.deleteExtensionRepository(repoUrl)
            a.store.transaction { a.store.repoIntents().forEach { a.store.deleteRepoIntent(it.url) } }
            a.store.mark(listOf(DirtyEntry(SyncKinds.REPOSITORY, repositoryRef(repoUrl), DirtyEntry.DELETED_FIELD, clockOf(System.currentTimeMillis() + 10_000), "true", repoUrl)))
            a.store.setMeta(SyncV3Service.META_REPO_INTENT_VERSION, null)
            assertTrue(a.sync())
            assertNull(a.store.repoIntent(repoUrl)?.takeIf { it.want == RepoWant.Forget })
            assertFalse(server.repositoryPushes.drop(before).any { it.endsWith("tombstone") }, "no tombstone")
            assertTrue(server.accountRecords("alice").containsKey(SyncKinds.REPOSITORY to repoUrl), "the account keeps its record")
        } finally {
            a.close()
        }
    }

    // ---- 3, 4: the descriptor of a work whose repository may leave later ---------------------------------------------------------------------

    @Test
    fun aNameThatResolvedToAPrivateNetworkGetsItsUrlOnceItIsPublicAndTheBackoffIsOver() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = TestDevice(server, "A")
        try {
            a.signIn(register = true)
            a.sources = mapOf(source to SyncSourceInfo("Test Source", "zh", repoUrl))
            var address = "10.0.0.5"
            a.resolveHost = { _ -> listOf(address) }
            a.addTitle("w1")
            assertTrue(a.sync())
            assertTrue(a.sync())
            assertNull(server.accountWork("alice", workHash("w1"))?.repositoryUrl)
            assertEquals(setOf(workHash("w1")), a.store.owedDescriptors(), "a change of the network can happen: still owed")
            address = "93.184.216.34"
            a.clockOffsetMillis = 10 * 60_000L // 1 minute and 5 are over
            assertTrue(a.sync())
            assertEquals(repoUrl, server.accountWork("alice", workHash("w1"))?.repositoryUrl)
            assertEquals(emptySet(), a.store.owedDescriptors())
        } finally {
            a.close()
        }
    }

    @Test
    fun aRepositoryThatCanNeverLeaveIsNotOwed() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = TestDevice(server, "A")
        try {
            a.signIn(register = true)
            a.sources = mapOf(source to SyncSourceInfo("Test Source", "zh", "http://plugins.example.org/repo"))
            a.addTitle("w1")
            assertTrue(a.sync())
            assertTrue(a.sync())
            assertEquals(emptySet(), a.store.owedDescriptors(), "not https: written as such, it never goes")
            assertTrue(isPermanentlyRefused("http://x.example.org/r"))
            assertTrue(isPermanentlyRefused("https://192.168.1.2/r"))
            assertTrue(isPermanentlyRefused("https://[fd00::1]/r"))
            assertTrue(isPermanentlyRefused("https://printer.local/r"))
            assertFalse(isPermanentlyRefused("https://repo.example.org/r"))
        } finally {
            a.close()
        }
    }

    @Test
    fun aNameThatDoesNotResolveIsNotAskedAgainBeforeItsBackoffEndsAndTheDescriptorIsNotSentAgain() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = TestDevice(server, "A")
        try {
            a.signIn(register = true)
            a.sources = mapOf(source to SyncSourceInfo("Test Source", "zh", repoUrl))
            var asked = 0
            a.resolveHost = { _ -> asked++; error("NXDOMAIN") }
            a.addTitle("w1")
            assertTrue(a.sync())
            val firstAsks = asked
            assertTrue(firstAsks > 0)
            val pushes = server.pushAttempts.size
            assertTrue(a.sync())
            assertTrue(a.sync())
            assertEquals(firstAsks, asked, "not asked again inside the first minute")
            assertEquals(pushes, server.pushAttempts.size, "nothing is sent again")
            a.clockOffsetMillis = 2 * 60_000L
            assertTrue(a.sync())
            assertTrue(asked > firstAsks, "asked again once the backoff ended")
            val entry = a.store.owedEntries().getValue(workHash("w1"))
            assertEquals(2, entry.attempts)
            assertTrue(entry.bareSent)
            assertTrue(entry.nextAt - System.currentTimeMillis() > 4 * 60_000L, "the next wait is five minutes")
            assertEquals(pushes, server.pushAttempts.size, "the bare descriptor was already on the account: not sent again")
        } finally {
            a.close()
        }
    }

    @Test
    fun aDescriptorThatIsNotDueIsLeftAloneWhileAnotherThatIsDueGoes() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = TestDevice(server, "A")
        try {
            a.signIn(register = true)
            a.sources = mapOf(source to SyncSourceInfo("Test Source", "zh", repoUrl))
            var failing = true
            a.resolveHost = { _ -> if (failing) error("no network") else listOf("93.184.216.34") }
            a.addTitle("w1")
            a.addTitle("w2")
            assertTrue(a.sync())
            assertEquals(setOf(workHash("w1"), workHash("w2")), a.store.owedDescriptors())
            failing = false
            val entries = a.store.owedEntries()
            a.store.saveOwed(listOf(entries.getValue(workHash("w1")).copy(nextAt = 0), entries.getValue(workHash("w2")).copy(nextAt = System.currentTimeMillis() + 3_600_000L)))
            a.clockOffsetMillis = 120_000L
            assertTrue(a.sync())
            assertEquals(repoUrl, server.accountWork("alice", workHash("w1"))?.repositoryUrl, "the due one went")
            assertNull(server.accountWork("alice", workHash("w2"))?.repositoryUrl, "the one still backing off was not asked about")
            assertEquals(setOf(workHash("w2")), a.store.owedDescriptors())
        } finally {
            a.close()
        }
    }

    @Test
    fun theBackoffStepsAreOneFiveThirtyMinutesTwoSixAndTwentyFourHours() {
        var entry = OwedDescriptor("h")
        val waits = (1..8).map { entry = entry.backedOff(0); entry.nextAt / 60_000L }
        assertEquals(listOf(1L, 5L, 30L, 120L, 360L, 1440L, 1440L, 1440L), waits)
    }

    @Test
    fun theOwedSetIsBoundedAndGivesUpTheOldestAndAnEarlierFormatStillReads() = runBlocking<Unit> {
        val a = TestDevice(FakeSyncServer(), "A")
        try {
            a.signIn(register = true)
            a.store.saveOwed((1..1_005).map { OwedDescriptor("h$it", addedAt = it.toLong()) })
            val kept = a.store.owedDescriptors()
            assertEquals(1_000, kept.size)
            assertFalse("h1" in kept)
            assertTrue("h1005" in kept)
            a.store.setMeta("descriptors_owed", "aa,bb")
            assertEquals(setOf("aa", "bb"), a.store.owedDescriptors(), "a bare hash is an entry due now")
        } finally {
            a.close()
        }
    }

    @Test
    fun aRepositoryListThatChangesMakesTheOwedDescriptorsDueAtOnce() = runBlocking<Unit> {
        val a = TestDevice(FakeSyncServer(), "A")
        try {
            a.signIn(register = true)
            a.store.saveOwed(listOf(OwedDescriptor("h", attempts = 3, nextAt = System.currentTimeMillis() + 3_600_000L, bareSent = true)))
            a.service.sourcesChanged()
            assertEquals(0L, a.store.owedEntries().getValue("h").nextAt, "a pin may have been given: asked now")
            assertEquals(3, a.store.owedEntries().getValue("h").attempts)
        } finally {
            a.close()
        }
    }
}
