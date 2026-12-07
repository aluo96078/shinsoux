package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.data.AppSnapshot
import dev.shinsou.kmp.domain.model.Category
import dev.shinsou.kmp.domain.model.ExtensionRepo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import dev.shinsou.kmp.contract.AccountPackage
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The the eighteenth review (docs/architecture/0017 section 9.24). */
class SyncV3Round19Test {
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

    private fun AppSnapshot.withCategories(vararg categories: Category) =
        copy(categories = listOf(Category.Default) + categories, mangaCategories = mangaCategories.filter { l -> l.categoryId == 0L || categories.any { it.id == l.categoryId } })

    private fun TestDevice.failingDisk() { onPersist = { throw java.io.IOException("the disk is full (injected)") } }

    private fun TestDevice.pending(): Boolean = store.meta(SyncV3Service.META_PENDING_REMAP) != null

    private suspend fun TestDevice.addTitle(remoteId: String, title: String, units: List<String>): Long {
        val manga = repository.upsertManga(fixtures.manga(remoteId, title))
        repository.upsertChapters(fixtures.chapters(manga.id, remoteId, units))
        return manga.id
    }

    private fun renameOnAccount(server: FakeSyncServer, uuid: String, name: String) =
        server.putRecord("alice", SyncKinds.CATEGORY, uuid, mapOf("name" to JsonPrimitive(name)), clock = "${now() + 5_000}:0:other")

    private val repoUrl = "https://plugins.example.org/repo"
    private val otherUrl = "https://other.example.org/repo"

    private fun repo(url: String, name: String = "R") = ExtensionRepo(baseUrl = url, name = name, signingKeyFingerprint = "ab12")

    private fun withR() = AppSnapshot(extensionRepositories = listOf(repo(repoUrl)))

    private fun TestDevice.journal() = RemapJournal.decode(store.meta(SyncV3Service.META_PENDING_REMAP))

    // ---- 1: the later removal from the account wins, whichever way the journal was written ----------------------------------------------

    @Test
    fun aRemovalFromTheAccountMadeAfterTheJournalWasWrittenIsNotUndoneWhenItIsApplied() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A", withStorage = true)
        try {
            a.signIn(register = true)
            assertTrue(a.sync())
            a.failingDisk()
            assertFailsWith<java.io.IOException> { a.repository.replaceSnapshot(a.repository.currentSnapshot.copy(extensionRepositories = listOf(repo(otherUrl)))) }
            assertTrue(a.journal().any { e -> e.repos.any { it.baseUrl == otherUrl } })
            a.service.forgetRepositories(listOf(otherUrl), otherUrl)
            assertEquals(RepoWant.Forget, a.store.repoIntent(otherUrl)?.want)
            a.onPersist = { }
            a.repository.flushPersistence()
            assertFalse(a.pending())
            assertEquals(RepoWant.Forget, a.store.repoIntent(otherUrl)?.want, "the removal is the later wish")
            assertNotNull(a.store.forgetScopes()[otherUrl])
        } finally {
            a.close()
        }
    }

    @Test
    fun anAdditionWrittenAfterTheRemovalFromTheAccountBringsTheRepositoryBack() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A", withStorage = true)
        try {
            a.signIn(register = true)
            assertTrue(a.sync())
            a.service.forgetRepositories(listOf(otherUrl), otherUrl)
            a.failingDisk()
            assertFailsWith<java.io.IOException> { a.repository.replaceSnapshot(a.repository.currentSnapshot.copy(extensionRepositories = listOf(repo(otherUrl)))) }
            a.onPersist = { }
            a.repository.flushPersistence()
            assertEquals(RepoWant.Live, a.store.repoIntent(otherUrl)?.want)
            assertNull(a.store.forgetScopes()[otherUrl], "and the scope is cleared")
        } finally {
            a.close()
        }
    }

    // ---- 2: a name that never answers does not keep the others from being asked --------------------------------------------------------

    @Test
    fun aNameThatFindsNoRoomAmongStuckLookupsIsUndecidedAtOnceAndIsNotQueued() = runBlocking<Unit> {
        val stuck = (1..8).map { "stuck$it.example.org" }
        val asked = java.util.concurrent.CopyOnWriteArrayList<String>()
        val gate = RepositoryAddressGate(
            resolve = { host -> asked += host; if (host in stuck) { Thread.sleep(6_000); emptyList() } else listOf("93.184.216.34") },
            nowMillis = ::now,
            hostTimeoutMillis = 200,
            batchTimeoutMillis = 1_000,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
        )
        assertEquals(stuck.size, gate.judged(stuck.map { "https://$it/r" }.toSet()).undecided.size)
        val started = System.nanoTime()
        val ninth = gate.judged(setOf("https://ninth.example.org/r"))
        assertEquals(setOf("https://ninth.example.org/r"), ninth.undecided, "no room: undecided, not allowed and not refused")
        assertFalse(ninth.waited, "nothing was waited for")
        assertTrue((System.nanoTime() - started) / 1_000_000 < 500, "at once")
        assertFalse("ninth.example.org" in asked, "not asked, not queued")
    }

    @Test
    fun anIntentWithNothingToSendIsNotLookedUp() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A", initial = withR())
        try {
            var asked = 0
            a.resolveHost = { _ -> asked++; listOf("93.184.216.34") }
            a.signIn(register = true)
            assertTrue(a.sync())
            val first = asked
            assertTrue(first > 0)
            assertTrue(a.sync())
            assertEquals(first, asked, "it is on the account and nothing changed: no lookup")
        } finally {
            a.close()
        }
    }

    // ---- 3: an edit behind a journal that cannot be recorded is not published ----------------------------------------------------------

    @Test
    fun anEditThatCannotBeRecordedBehindAJournalIsNotPublished() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A", withStorage = true)
        try {
            a.signIn(register = true)
            val read = a.repository.createCategory("Read")
            assertTrue(a.sync())
            a.failingDisk()
            assertFailsWith<java.io.IOException> { a.repository.replaceSnapshot(a.repository.currentSnapshot.withCategories()) }
            var failed = false // only the write of the journal: the error note that follows it must go through
            // Only a write of this edit's own thread: a write of the earlier failure's follow-up, on another thread, must not take the one failure.
            val editor = Thread.currentThread()
            a.driver.failWrite = { sql ->
                !failed && Thread.currentThread() === editor && sql.contains("sync3_meta", ignoreCase = true) && sql.contains("INSERT", ignoreCase = true) &&
                    true.also { failed = true }
            }
            val before = a.repository.currentSnapshot
            assertFailsWith<java.io.IOException> { a.repository.createCategory("Other") }
            a.driver.failWrite = null
            assertEquals(before.categories, a.repository.currentSnapshot.categories, "refused: nothing published that the sync did not write down")
            assertTrue(read.id > 0)
        } finally {
            a.close()
        }
    }

    @Test
    fun anEditWithNoJournalStandsWhenItsMarksCannotBeWrittenAndTheLibraryIsScannedAgain() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A")
        try {
            a.signIn(register = true)
            assertTrue(a.sync())
            a.driver.failWrite = { sql -> sql.contains("sync3_dirty", ignoreCase = true) && sql.contains("INSERT", ignoreCase = true) }
            a.repository.createCategory("Other")
            a.driver.failWrite = null
            assertTrue(a.repository.currentSnapshot.categories.any { it.name == "Other" }, "the edit stands (as at HEAD)")
            assertEquals("0", a.store.meta(SyncV3Service.META_INITIAL_DONE))
            assertTrue(a.sync())
            assertEquals("1", a.store.meta(SyncV3Service.META_INITIAL_DONE))
        } finally {
            a.close()
        }
    }

    // ---- 4: packages reported behind a journal wait for the file too --------------------------------------------------------------------

    @Test
    fun aPackageReportedWhileAReplacementWaitsIsMarkedOnlyOnceTheFileHasIt() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A", withStorage = true)
        try {
            a.signIn(register = true)
            assertTrue(a.sync())
            a.failingDisk()
            assertFailsWith<java.io.IOException> { a.repository.replaceSnapshot(a.repository.currentSnapshot.withCategories(Category(id = 50, name = "X", sort = 1))) }
            a.service.packagesChanged(listOf(AccountPackage("zh.p~0123456789abcdef", repoUrl, "P", "1.0", 1, "ab12")))
            assertTrue(a.store.allDirty().none { it.kind == SyncKinds.PACKAGE }, "nothing is stored before the file has the replacement")
            a.service.dirty.startNewSession() // the process died: the journal goes
            a.service.sessionActive = false
            a.onPersist = { }
            assertTrue(a.sync())
            assertTrue(a.store.allDirty().none { it.kind == SyncKinds.PACKAGE } || server.accountRecords("alice").keys.any { it.first == SyncKinds.PACKAGE })
        } finally {
            a.close()
        }
    }

    @Test
    fun aPackageReportedWhileAReplacementWaitsIsMarkedWhenTheFileHasIt() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A", withStorage = true)
        try {
            a.signIn(register = true)
            assertTrue(a.sync())
            a.failingDisk()
            assertFailsWith<java.io.IOException> { a.repository.replaceSnapshot(a.repository.currentSnapshot.withCategories(Category(id = 50, name = "X", sort = 1))) }
            a.service.packagesChanged(listOf(AccountPackage("zh.p~0123456789abcdef", repoUrl, "P", "1.0", 1, "ab12")))
            assertTrue(a.store.allDirty().none { it.kind == SyncKinds.PACKAGE })
            a.onPersist = { }
            a.repository.flushPersistence()
            assertTrue(a.store.allDirty().any { it.kind == SyncKinds.PACKAGE }, "stored once the snapshot is on disk")
        } finally {
            a.close()
        }
    }

    // ---- 5: a damaged journal ---------------------------------------------------------------------------------------------------------------

    @Test
    fun anEntryWithOneDamagedLineIsDroppedWholeAndTheLibraryIsScannedAgain() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A", withStorage = true)
        try {
            a.signIn(register = true)
            assertTrue(a.sync())
            val good = RemapEntry(5, a.service.dirty.session, emptyList(), emptyList(), listOf(DirtyEntry(SyncKinds.SETTING, "s:x", "value", "")))
            val bad = RemapEntry(6, a.service.dirty.session, emptyList(), emptyList(), emptyList(), emptyList(), listOf(repo(repoUrl)), emptyList())
            val text = RemapJournal.encode(listOf(good, bad))!!.lines().joinToString("\n") { if (it.startsWith("P|")) "P|{not json" else it }
            val (entries, damaged) = RemapJournal.decodeChecked(text)
            assertTrue(damaged)
            assertEquals(listOf(5L), entries.map { it.revision }, "the damaged entry is out whole, the good one stays")
            a.store.setMeta(SyncV3Service.META_PENDING_REMAP, text)
            assertEquals(listOf(5L), a.service.dirty.journalEntries().map { it.revision })
            assertEquals("0", a.store.meta(SyncV3Service.META_INITIAL_DONE))
        } finally {
            a.close()
        }
    }

    @Test
    fun aJournalThatReadsAsNothingIsClearedSoTheBarrierDoesNotWaitForever() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A", withStorage = true)
        try {
            a.signIn(register = true)
            assertTrue(a.sync())
            a.store.setMeta(SyncV3Service.META_PENDING_REMAP, "\u0000\u0001 garbage\nmore garbage")
            assertTrue(a.sync(), "the cycle is not held")
            assertNull(a.store.meta(SyncV3Service.META_PENDING_REMAP))
            assertEquals("1", a.store.meta(SyncV3Service.META_INITIAL_DONE), "and the library was scanned again")
        } finally {
            a.close()
        }
    }

    // ---- 6: the pending count keeps the last certain answer when a name does not answer ---------------------------------------------------

    @Test
    fun aRepositoryEditWaitingStaysCountedWhileItsNameDoesNotAnswer() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A", initial = withR())
        try {
            a.signIn(register = true)
            assertTrue(a.sync())
            a.repository.upsertExtensionRepository(repo(repoUrl, "Renamed"))
            a.resolveHost = { _ -> throw java.io.IOException("no answer") }
            a.sync()
            assertEquals(1, a.service.state.value.pendingCount, "still waiting, not forgotten")
            a.resolveHost = { _ -> listOf("93.184.216.34") }
            assertTrue(a.sync())
            assertEquals(0, a.service.state.value.pendingCount)
        } finally {
            a.close()
        }
    }

    // ---- 7: edits behind a journal are not merged (superseded by section 9.25) -------------------------------------------------------------

    @Test
    fun editsBehindAWaitingReplacementAreOneEntryEachAndAreAppliedTogetherOnceTheFileHasThem() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A", withStorage = true)
        try {
            a.signIn(register = true)
            assertTrue(a.sync())
            a.repository.createCategory("Read")
            assertTrue(a.sync())
            a.failingDisk()
            assertFailsWith<java.io.IOException> { a.repository.replaceSnapshot(a.repository.currentSnapshot.withCategories()) }
            repeat(5) { a.repository.updateSettings { s -> s.copy(appearance = s.appearance.copy(amoledDark = it % 2 == 0)) } }
            val revisions = a.journal().map { it.revision }
            assertEquals(6, revisions.size, "the replacement, and one entry for each of the five edits after it")
            assertEquals(revisions.sorted().distinct(), revisions, "one entry per revision, in order")
            a.onPersist = { }
            a.repository.flushPersistence()
            assertFalse(a.pending())
            assertTrue(a.store.allDirty().any { it.kind == SyncKinds.SETTING })
        } finally {
            a.close()
        }
    }
}
