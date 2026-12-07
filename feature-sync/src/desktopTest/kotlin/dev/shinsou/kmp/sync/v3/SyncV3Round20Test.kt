package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.contract.AccountPackage
import dev.shinsou.kmp.data.AppSnapshot
import dev.shinsou.kmp.domain.model.Category
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The nineteenth review (docs/architecture/0017 section 9.25). */
class SyncV3Round20Test {
    private fun AppSnapshot.withCategories(vararg categories: Category) =
        copy(categories = listOf(Category.Default) + categories, mangaCategories = mangaCategories.filter { l -> l.categoryId == 0L || categories.any { it.id == l.categoryId } })

    private fun TestDevice.failingDisk() { onPersist = { throw java.io.IOException("the disk is full (injected)") } }

    private fun TestDevice.journal() = RemapJournal.decode(store.meta(SyncV3Service.META_PENDING_REMAP))

    private fun mark(ref: String, kind: String = SyncKinds.SETTING) = DirtyEntry(kind, ref, "value", "")

    private fun entry(revision: Long, session: String, vararg fresh: DirtyEntry) =
        RemapEntry(revision, session, emptyList(), emptyList(), fresh.toList())

    // ---- 1: one entry per revision: an edit that reached the disk is not held back by a later one that did not ----------------------------

    @Test
    fun aRemovalThatReachedTheDiskIsStillSentWhenALaterEditDidNotAndTheProcessDied() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = TestDevice(server, "A", withStorage = true)
        try {
            a.signIn(register = true)
            val read = a.repository.createCategory("Read")
            val other = a.repository.createCategory("Other")
            assertTrue(a.sync())
            val otherUuid = assertNotNull(a.store.categoryUuid(other.id))
            a.failingDisk()
            val kept = a.repository.currentSnapshot
            assertFailsWith<java.io.IOException> {
                a.repository.replaceSnapshot(kept.copy(settings = kept.settings.copy(appearance = kept.settings.appearance.copy(amoledDark = true))))
            }
            a.repository.deleteCategory(other.id) // A: the removal
            val onDisk = a.repository.currentSnapshot.revision // the file got this much
            val third = a.repository.createCategory("Third") // B: an edit after it
            val revisions = a.journal().map { it.revision }
            assertEquals(3, revisions.size, "the replacement and each edit have an entry of their own")
            assertEquals(onDisk, revisions[1])
            a.service.dirty.startNewSession() // the process dies before B is durable
            a.service.dirty.settlePendingRemap(onDisk)
            assertTrue(a.store.allDirty().any { it.tombKey == otherUuid }, "A's removal is still sent")
            assertTrue(a.store.dirtyFor(SyncKinds.CATEGORY, categoryRef(third.id)).isEmpty(), "B did not reach the file: nothing of it is marked")
            assertTrue(read.id > 0)
            assertTrue(a.sync())
            assertFalse(server.accountRecords("alice").getValue(SyncKinds.CATEGORY to otherUuid).isLive)
        } finally {
            a.close()
        }
    }

    // ---- 3: a journal that cannot be read refuses the edit ----------------------------------------------------------------------------------

    @Test
    fun anEditIsNotPublishedWhenTheJournalCannotBeRead() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = TestDevice(server, "A", withStorage = true)
        try {
            a.signIn(register = true)
            assertTrue(a.sync())
            a.driver.failRead = { sql -> sql.contains("sync3_meta", ignoreCase = true) }
            val before = a.repository.currentSnapshot
            assertFailsWith<java.io.IOException> { a.repository.createCategory("Other") }
            a.driver.failRead = null
            assertEquals(before.categories, a.repository.currentSnapshot.categories, "refused: the journal might have held a replacement to wait behind")
        } finally {
            a.close()
        }
    }

    // ---- 4: what the journal holds is checked at decode ----------------------------------------------------------------------------------------

    @Test
    fun anEntryWithAnEmptyRefIsDroppedWholeAndTheLibraryIsScannedAgain() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = TestDevice(server, "A", withStorage = true)
        try {
            a.signIn(register = true)
            assertTrue(a.sync())
            val session = a.service.dirty.session
            val text = RemapJournal.encode(listOf(entry(5, session, mark("s:x")), entry(6, session, mark("")), entry(7, session, mark("s:"))))!!
            val (entries, damaged) = RemapJournal.decodeChecked(text)
            assertTrue(damaged)
            assertEquals(listOf(5L), entries.map { it.revision }, "an empty ref, and a prefix with nothing after it, drop their entries whole")
            a.store.setMeta(SyncV3Service.META_PENDING_REMAP, text)
            assertEquals(listOf(5L), a.service.dirty.journalEntries().map { it.revision })
            assertEquals("0", a.store.meta(SyncV3Service.META_INITIAL_DONE))
        } finally {
            a.close()
        }
    }

    @Test
    fun anEntryWhoseRefDoesNotBelongToItsKindIsDroppedWhole() {
        val wrongPrefix = RemapJournal.encode(listOf(entry(5, "p", mark("k:3", SyncKinds.SETTING))))
        val (kept, damaged) = RemapJournal.decodeChecked(wrongPrefix)
        assertTrue(damaged)
        assertTrue(kept.isEmpty())
        val unknownKind = RemapJournal.encode(listOf(entry(5, "p", mark("s:x", "nonsense"))))
        assertTrue(RemapJournal.decodeChecked(unknownKind).second)
        val emptyUrl = RemapJournal.encode(listOf(RemapEntry(5, "p", emptyList(), emptyList(), emptyList(), deletedRepos = listOf(""))))
        assertTrue(RemapJournal.decodeChecked(emptyUrl).second)
        val noSession = RemapJournal.encode(listOf(entry(5, "", mark("s:x"))))
        assertTrue(RemapJournal.decodeChecked(noSession).second)
        val badClock = RemapJournal.encode(listOf(entry(5, "p", DirtyEntry(SyncKinds.SETTING, "s:x", "value", "not-a-clock"))))
        assertTrue(RemapJournal.decodeChecked(badClock).second)
        val fine = RemapJournal.encode(listOf(entry(5, "p", mark("s:x"), DirtyEntry(SyncKinds.HISTORY, "m:4", "lastReadAt", ""), DirtyEntry(SyncKinds.UNIT, "c:9", "read", ""), DirtyEntry(SyncKinds.PACKAGE, "p:a.b", "version", ""))))
        assertFalse(RemapJournal.decodeChecked(fine).second)
    }

    @Test
    fun anEntryThatTheProgramCannotReplayIsDroppedAndTheOthersAreApplied() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = TestDevice(server, "A", withStorage = true)
        try {
            a.signIn(register = true)
            assertTrue(a.sync())
            val session = a.service.dirty.session
            val revision = a.repository.currentSnapshot.revision
            a.store.setMeta(
                SyncV3Service.META_PENDING_REMAP,
                RemapJournal.encode(listOf(entry(revision, session, mark("s:good")), entry(revision, session, mark("s:bad")))),
            )
            a.service.dirty.beforeReplay = { e -> if (e.fresh.any { it.ref == "s:bad" }) error("a failure of the program (injected)") }
            a.service.dirty.applyDurable(revision)
            a.service.dirty.beforeReplay = null
            assertNull(a.store.meta(SyncV3Service.META_PENDING_REMAP), "nothing is left for the barrier to wait for")
            assertTrue(a.store.dirtyFor(SyncKinds.SETTING, "s:good").isNotEmpty(), "the entry that can be replayed was applied")
            assertTrue(a.store.dirtyFor(SyncKinds.SETTING, "s:bad").isEmpty())
            assertEquals("0", a.store.meta(SyncV3Service.META_INITIAL_DONE), "and the library is scanned again")
            assertTrue(a.sync())
        } finally {
            a.close()
        }
    }

    // ---- 6: a package write that fails does not end the caller's loop ---------------------------------------------------------------------------

    @Test
    fun aPackageEventWhoseWriteFailsIsMarkedByALaterEventAndByTheNextCycle() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = TestDevice(server, "A")
        try {
            a.signIn(register = true)
            assertTrue(a.sync())
            val first = AccountPackage("zh.p~0123456789abcdef", "https://plugins.example.org/repo", "P", "1.0", 1, "ab12")
            val second = AccountPackage("zh.q~0123456789abcdef", "https://plugins.example.org/repo", "Q", "1.0", 1, "ab12")
            var failed = 0
            a.driver.failWrite = { sql -> sql.contains("sync3_dirty", ignoreCase = true) && sql.contains("INSERT", ignoreCase = true) && failed++ < 1 }
            a.service.packagesChanged(listOf(first)) // fails: it does not throw
            assertTrue(a.store.allDirty().none { it.kind == SyncKinds.PACKAGE })
            a.service.packagesChanged(listOf(first, second)) // the next event is processed
            assertEquals(setOf("zh.p~0123456789abcdef", "zh.q~0123456789abcdef"), a.store.allDirty().filter { it.kind == SyncKinds.PACKAGE }.mapTo(HashSet()) { it.ref.removePrefix("p:") })
            assertTrue(a.sync())
            val onAccount = server.accountRecords("alice").keys.filter { it.first == SyncKinds.PACKAGE }.map { it.second }.toSet()
            assertEquals(setOf("zh.p~0123456789abcdef", "zh.q~0123456789abcdef"), onAccount)
        } finally {
            a.close()
        }
    }

    @Test
    fun aPackageEventWhoseWriteFailsAndNoOtherComesIsMarkedByTheNextCycle() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = TestDevice(server, "A")
        try {
            a.signIn(register = true)
            assertTrue(a.sync())
            val only = AccountPackage("zh.p~0123456789abcdef", "https://plugins.example.org/repo", "P", "1.0", 1, "ab12")
            var failed = 0
            a.driver.failWrite = { sql -> sql.contains("sync3_dirty", ignoreCase = true) && sql.contains("INSERT", ignoreCase = true) && failed++ < 1 }
            a.service.packagesChanged(listOf(only))
            assertTrue(a.store.allDirty().none { it.kind == SyncKinds.PACKAGE }, "the write failed")
            assertTrue(a.sync())
            assertTrue(server.accountRecords("alice").keys.any { it.first == SyncKinds.PACKAGE && it.second == "zh.p~0123456789abcdef" }, "the next cycle marked and sent it")
        } finally {
            a.close()
        }
    }
}
