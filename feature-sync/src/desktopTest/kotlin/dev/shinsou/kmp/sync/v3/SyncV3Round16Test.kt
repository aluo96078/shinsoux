package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.data.AppSnapshot
import dev.shinsou.kmp.domain.model.Category
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The sixteenth review (docs/architecture/0017 section 9.22): while a replacement is not on disk, a sync cycle does not touch the snapshot. */
class SyncV3Round16Test {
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

    // ---- 1 and 2: the download does not build on a replacement that is not on disk --------------------------------------------------

    @Test
    fun aCycleWhileAReplacementWaitsDoesNothingAndAHealedDiskLetsTheNextOneProjectOnTheBindingsThatMoved() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A", withStorage = true)
        try {
            a.signIn(register = true)
            val read = a.repository.createCategory("Read")
            assertTrue(a.sync())
            val uuid = assertNotNull(a.store.categoryUuid(read.id))
            a.failingDisk()
            assertFailsWith<java.io.IOException> { a.repository.replaceSnapshot(a.repository.currentSnapshot.withCategories(Category(id = 50, name = "Read", sort = 1))) }
            renameOnAccount(server, uuid, "Read2")
            val restored = a.repository.currentSnapshot
            val lastSync = a.store.meta(SyncV3Service.META_LAST_SYNC)
            assertFalse(a.sync(), "a deferred cycle is not a success")
            assertEquals(restored, a.repository.currentSnapshot, "the snapshot was not touched: no duplicate category, nothing removed")
            assertEquals(lastSync, a.store.meta(SyncV3Service.META_LAST_SYNC), "and no sync is reported as done")
            assertNull(a.store.meta(SyncV3Service.META_ERROR), "nor as failed")
            assertTrue(a.pending())
            a.onPersist = { }
            assertTrue(a.sync(), "the disk is back: the cycle writes the file, applies the journal and goes on")
            assertFalse(a.pending())
            val custom = a.repository.currentSnapshot.categories.filter { it.id != 0L }
            assertEquals(listOf(50L to "Read2"), custom.map { it.id to it.name }, "the rename of the account landed on the category that was restored")
            assertEquals(uuid, a.store.categoryUuid(50))
        } finally {
            a.close()
        }
    }

    @Test
    fun aReplacementThatComesInWhileTheCycleRunsStopsItsWritesAndLeavesTheRecordsUnapplied() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A", withStorage = true)
        try {
            a.signIn(register = true)
            val read = a.repository.createCategory("Read")
            assertTrue(a.sync())
            val uuid = assertNotNull(a.store.categoryUuid(read.id))
            renameOnAccount(server, uuid, "Read2")
            var once = true
            a.service.onBeforeProjectionPublish = {
                if (once) {
                    once = false
                    a.failingDisk()
                    assertFailsWith<java.io.IOException> { a.repository.replaceSnapshot(a.repository.currentSnapshot.withCategories(Category(id = 50, name = "Read", sort = 1))) }
                }
            }
            assertFalse(a.sync())
            assertNull(a.store.meta(SyncV3Service.META_ERROR), "held, not failed")
            assertEquals(listOf(50L to "Read"), a.repository.currentSnapshot.categories.filter { it.id != 0L }.map { it.id to it.name }, "the projection did not write over the replacement")
            assertTrue(a.store.unappliedCount(emptySet()) > 0, "the record is still waiting to be applied")
            a.onPersist = { }
            assertTrue(a.sync())
            assertEquals(listOf(50L to "Read2"), a.repository.currentSnapshot.categories.filter { it.id != 0L }.map { it.id to it.name })
        } finally {
            a.close()
        }
    }

    @Test
    fun aPruneOfAResyncDoesNotDeleteTheCategoryAReplacementGaveTheIdOfARemovedOne() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A", withStorage = true)
        try {
            a.signIn(register = true)
            val read = a.repository.createCategory("Read")
            assertTrue(a.sync())
            val uuid = assertNotNull(a.store.categoryUuid(read.id))
            // The account lost the record for good (another device removed it and the tombstone was cleaned up): the next pull is a resync.
            server.deleteRecord("alice", SyncKinds.CATEGORY, uuid, "${now() + 5_000}:0:other")
            server.purgeRecord("alice", SyncKinds.CATEGORY, uuid)
            server.raiseFloor("alice")
            var once = true
            a.service.onRemovalsWritten = {
                if (once) {
                    once = false
                    runBlocking {
                        a.failingDisk()
                        assertFailsWith<java.io.IOException> { a.repository.replaceSnapshot(a.repository.currentSnapshot.withCategories(Category(id = read.id, name = "Other", sort = 1))) }
                    }
                }
            }
            assertFalse(a.sync())
            assertNull(a.store.meta(SyncV3Service.META_ERROR), "held, not failed")
            assertEquals(listOf(read.id to "Other"), a.repository.currentSnapshot.categories.filter { it.id != 0L }.map { it.id to it.name }, "the restored category was not pruned as the removed one")
            a.onPersist = { }
            assertTrue(a.sync())
            assertEquals(listOf(read.id to "Other"), a.repository.currentSnapshot.categories.filter { it.id != 0L }.map { it.id to it.name })
        } finally {
            a.close()
        }
    }

    @Test
    fun aResyncTriggeredBeforeTheJournalIsAppliedKeepsTheRestoredCategoryAndItsLink() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A", withStorage = true)
        try {
            a.signIn(register = true)
            val manga = a.addTitle("book-1", "One", listOf("u1"))
            val read = a.repository.createCategory("Read")
            a.repository.setMangaCategories(manga, listOf(read.id))
            assertTrue(a.sync())
            val uuid = assertNotNull(a.store.categoryUuid(read.id))
            a.failingDisk()
            val restored = a.repository.currentSnapshot.withCategories(Category(id = 50, name = "Read", sort = 1))
                .let { it.copy(mangaCategories = it.mangaCategories + dev.shinsou.kmp.domain.model.MangaCategory(manga, 50)) }
            assertFailsWith<java.io.IOException> { a.repository.replaceSnapshot(restored) }
            a.store.setMeta(SyncV3Service.META_RESYNC, "1")
            assertFalse(a.sync())
            assertTrue(a.repository.currentSnapshot.categories.any { it.id == 50L }, "the category is still there")
            assertTrue(a.repository.currentSnapshot.mangaCategories.any { it.mangaId == manga && it.categoryId == 50L }, "and the link")
            a.onPersist = { }
            assertTrue(a.sync())
            assertTrue(a.repository.currentSnapshot.categories.any { it.id == 50L && it.name == "Read" })
            assertTrue(a.repository.currentSnapshot.mangaCategories.any { it.mangaId == manga && it.categoryId == 50L })
            assertTrue(server.accountRecords("alice").getValue(SyncKinds.CATEGORY to uuid).isLive)
        } finally {
            a.close()
        }
    }

    // ---- 3: a failure of the disk or of the sync's own transaction does not stick -------------------------------------------------------

    @Test
    fun aDiskThatComesBackNeedsOnlyASyncToApplyAndUpload() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A", withStorage = true)
        try {
            a.signIn(register = true)
            val read = a.repository.createCategory("Read")
            assertTrue(a.sync())
            val uuid = assertNotNull(a.store.categoryUuid(read.id))
            a.failingDisk()
            assertFailsWith<java.io.IOException> { a.repository.replaceSnapshot(a.repository.currentSnapshot.withCategories()) }
            a.repository.updateSettings { it.copy(appearance = it.appearance.copy(amoledDark = true)) }
            val deadline = now() + 15_000
            while (a.repository.persistenceFailure.value == null && now() < deadline) Thread.sleep(20)
            assertNotNull(a.repository.persistenceFailure.value, "the writer failed too")
            assertTrue(a.pending())
            a.onPersist = { } // and nothing flushes by hand: the cycle does
            assertTrue(a.sync())
            assertFalse(a.pending())
            assertTrue(a.sync())
            assertFalse(server.accountRecords("alice").getValue(SyncKinds.CATEGORY to uuid).isLive, "the removal went up")
            assertNotNull(server.accountRecords("alice")[SyncKinds.SETTING to "appearance.amoledDark"])
        } finally {
            a.close()
        }
    }

    @Test
    fun aSnapshotOnDiskWhoseJournalTransactionFailedOnceIsAppliedByTheNextCycle() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A", withStorage = true)
        try {
            a.signIn(register = true)
            val read = a.repository.createCategory("Read")
            assertTrue(a.sync())
            val uuid = assertNotNull(a.store.categoryUuid(read.id))
            a.onPersist = { }
            a.driver.failWrite = { sql -> sql.contains("sync3_dirty", ignoreCase = true) && sql.contains("INSERT", ignoreCase = true) }
            a.repository.replaceSnapshot(a.repository.currentSnapshot.withCategories()) // on disk; applying it fails
            a.driver.failWrite = null
            assertTrue(a.pending(), "the file has it and the sync tables do not yet")
            assertTrue(a.sync(), "the next cycle applies it first, then goes on")
            assertFalse(a.pending())
            assertTrue(a.sync())
            assertFalse(server.accountRecords("alice").getValue(SyncKinds.CATEGORY to uuid).isLive)
        } finally {
            a.close()
        }
    }

    // ---- 4: nothing of a replacement is sent before it is on disk, whatever its kind ---------------------------------------------------

    @Test
    fun aChapterReadByARestoreIsNotSentWhileTheFileDoesNotHaveIt() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A", withStorage = true)
        try {
            a.signIn(register = true)
            val manga = a.addTitle("book-1", "One", listOf("u1"))
            a.repository.createCategory("Read")
            assertTrue(a.sync())
            a.failingDisk()
            val current = a.repository.currentSnapshot
            assertFailsWith<java.io.IOException> {
                a.repository.replaceSnapshot(current.withCategories(Category(id = 50, name = "Other", sort = 1)).let { it.copy(chapters = it.chapters.map { c -> c.copy(read = true) }) })
            }
            assertTrue(RemapJournal.decode(a.store.meta(SyncV3Service.META_PENDING_REMAP)).any { e -> e.fresh.any { it.kind == SyncKinds.UNIT } }, "the read mark waits in the journal")
            val before = server.pushAttempts.size
            assertFalse(a.sync())
            assertTrue(server.pushAttempts.drop(before).isEmpty(), "nothing was sent")
            assertTrue(a.pending(), "and the mark is still in the journal")
            a.onPersist = { }
            assertTrue(a.sync())
            assertTrue(a.sync())
            val unit = server.accountRecords("alice").entries.first { it.key.first == SyncKinds.UNIT }.value
            assertEquals(JsonPrimitive(true), unit.fields["read"]?.value, "now it is sent, with the value the file has")
            assertTrue(manga > 0)
        } finally {
            a.close()
        }
    }

    @Test
    fun marksOfAReplacementThatNeverReachedTheFileSendTheValueOfTheSnapshotThatIs() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A", withStorage = true)
        try {
            a.signIn(register = true)
            a.addTitle("book-1", "One", listOf("u1"))
            assertTrue(a.sync())
            val old = a.repository.currentSnapshot
            a.failingDisk()
            assertFailsWith<java.io.IOException> {
                a.repository.replaceSnapshot(old.withCategories(Category(id = 50, name = "Other", sort = 1)).let { it.copy(chapters = it.chapters.map { c -> c.copy(read = true) }) })
            }
            // The process stops; the next start has the old snapshot (stood for here by publishing it without the observer), and the
            // journal is the one of another process, for a revision the file does not have.
            val published = a.repository.currentSnapshot
            assertNotNull(a.repository.replaceSnapshotFromSyncIfRevision(published.revision, old))
            a.service.dirty.startNewSession()
            a.service.dirty.settlePendingRemap(old.revision)
            assertFalse(a.pending(), "the journal was dropped")
            a.onPersist = { }
            assertTrue(a.sync())
            assertTrue(a.sync())
            val unit = server.accountRecords("alice").entries.firstOrNull { it.key.first == SyncKinds.UNIT }?.value
            assertTrue(unit == null || unit.fields["read"]?.value != JsonPrimitive(true), "the value that goes up is the old snapshot's: it is read from what is there")
        } finally {
            a.close()
        }
    }

    @Test
    fun aReplacementBetweenThePromotionsSnapshotAndItsMarksUsesNoMarkUp() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A", withStorage = true)
        try {
            a.signIn(register = true)
            a.addTitle("book-1", "One", listOf("u1"))
            assertTrue(a.sync())
            a.repository.updateSettings { it.copy(appearance = it.appearance.copy(amoledDark = true)) } // a mark to promote
            var once = true
            a.service.onBeforePromoteChunks = {
                if (once) {
                    once = false
                    runBlocking {
                        a.failingDisk()
                        assertFailsWith<java.io.IOException> {
                            a.repository.replaceSnapshot(
                                a.repository.currentSnapshot.withCategories(Category(id = 50, name = "Other", sort = 1)).let { it.copy(chapters = it.chapters.map { c -> c.copy(read = true) }) },
                            )
                        }
                    }
                }
            }
            a.sync()
            assertTrue(a.store.allDirty().any { it.kind == SyncKinds.SETTING }, "the mark of the setting was not used up")
            assertTrue(RemapJournal.decode(a.store.meta(SyncV3Service.META_PENDING_REMAP)).any { e -> e.fresh.any { it.kind == SyncKinds.UNIT } }, "nor the one of the chapter")
            assertNull(server.accountRecords("alice")[SyncKinds.SETTING to "appearance.amoledDark"])
            a.onPersist = { }
            assertTrue(a.sync())
            assertNotNull(server.accountRecords("alice")[SyncKinds.SETTING to "appearance.amoledDark"])
        } finally {
            a.close()
        }
    }

    @Test
    fun aRecordThatChangesNothingIsNotMarkedAppliedWhileAReplacementWaits() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A", withStorage = true)
        try {
            a.signIn(register = true)
            assertTrue(a.sync())
            server.putRecord("alice", SyncKinds.SETTING, "appearance.amoledDark", mapOf("value" to JsonPrimitive(false)), clock = "${now() + 5_000}:0:other")
            var once = true
            a.service.onBeforeProjectionPublish = {
                if (once) {
                    once = false
                    a.failingDisk()
                    assertFailsWith<java.io.IOException> { a.repository.replaceSnapshot(a.repository.currentSnapshot.withCategories(Category(id = 50, name = "Other", sort = 1))) }
                }
            }
            assertFalse(a.sync())
            assertTrue(a.store.unappliedCount(emptySet()) > 0, "the record is still to be applied: it was not marked done against a snapshot that is not on disk")
            a.onPersist = { }
            assertTrue(a.sync())
            assertEquals(0, a.store.unappliedCount(emptySet()))
        } finally {
            a.close()
        }
    }

    // ---- the cycle that was held tries again by itself, and a press is not a success ------------------------------------------------------

    @Test
    fun aDeferredCycleIsTriedAgainWithoutAnyoneAskingAndAPressIsNotReportedAsSynced() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A", withStorage = true)
        try {
            a.signIn(register = true)
            val read = a.repository.createCategory("Read")
            assertTrue(a.sync())
            val uuid = assertNotNull(a.store.categoryUuid(read.id))
            a.service.barrier.retryMillis = listOf(50L, 100L)
            a.failingDisk()
            assertFailsWith<java.io.IOException> { a.repository.replaceSnapshot(a.repository.currentSnapshot.withCategories()) }
            assertEquals(dev.shinsou.kmp.sync.v3.ManualSyncResult.InProgress, a.service.syncFromUser(), "a press that did nothing says so, not 'synced'")
            a.onPersist = { }
            val deadline = now() + 20_000
            while (server.accountRecords("alice").getValue(SyncKinds.CATEGORY to uuid).isLive && now() < deadline) Thread.sleep(50)
            assertFalse(server.accountRecords("alice").getValue(SyncKinds.CATEGORY to uuid).isLive, "the retry applied it and sent the removal")
            assertFalse(a.pending())
        } finally {
            a.close()
        }
    }
}
