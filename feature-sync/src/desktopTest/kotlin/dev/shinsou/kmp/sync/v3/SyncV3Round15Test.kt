package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.data.AppSnapshot
import dev.shinsou.kmp.domain.model.Category
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The fifteenth review (docs/architecture/0017 section 9.21): what a replacement does to the sync tables waits until its snapshot is on disk. */
class SyncV3Round15Test {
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

    private fun TestDevice.journal(): List<RemapEntry> = RemapJournal.decode(store.meta(SyncV3Service.META_PENDING_REMAP))

    private fun TestDevice.failingDisk() { onPersist = { throw java.io.IOException("the disk is full (injected)") } }

    // ---- 2: two replacements, only the first of them on disk at the restart -------------------------------------------------------------

    @Test
    fun twoReplacementsWhereOnlyTheFirstReachedTheFileLeaveTheBindingsOfTheFirst() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A", withStorage = true)
        try {
            a.signIn(register = true)
            val read = a.repository.createCategory("Read")
            assertTrue(a.sync())
            val uuid = assertNotNull(a.store.categoryUuid(read.id))
            a.failingDisk()
            assertFailsWith<java.io.IOException> { a.repository.replaceSnapshot(a.repository.currentSnapshot.withCategories(Category(id = 50, name = "Read", sort = 1))) }
            assertFailsWith<java.io.IOException> { a.repository.replaceSnapshot(a.repository.currentSnapshot.withCategories(Category(id = 60, name = "Read", sort = 1))) }
            assertEquals(2, a.journal().size, "one entry for each revision")
            assertEquals(uuid, a.store.categoryUuid(read.id), "nothing moved yet")
            val first = a.journal().first().revision
            a.service.dirty.startNewSession()
            a.service.dirty.settlePendingRemap(first) // the file has the first replacement and not the second
            assertEquals(uuid, a.store.categoryUuid(50), "the first one was applied")
            assertNull(a.store.categoryUuid(60), "the second one never happened")
            assertNull(a.store.categoryUuid(read.id))
            assertNull(a.store.meta(SyncV3Service.META_PENDING_REMAP))
        } finally {
            a.close()
        }
    }

    @Test
    fun twoReplacementsThatBothReachedTheFileAreAppliedInOrderAtTheNextStart() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A", withStorage = true)
        try {
            a.signIn(register = true)
            val read = a.repository.createCategory("Read")
            assertTrue(a.sync())
            val uuid = assertNotNull(a.store.categoryUuid(read.id))
            a.failingDisk()
            assertFailsWith<java.io.IOException> { a.repository.replaceSnapshot(a.repository.currentSnapshot.withCategories(Category(id = 50, name = "Read", sort = 1))) }
            assertFailsWith<java.io.IOException> { a.repository.replaceSnapshot(a.repository.currentSnapshot.withCategories(Category(id = 60, name = "Read", sort = 1))) }
            a.service.dirty.startNewSession()
            a.service.dirty.settlePendingRemap(a.repository.currentSnapshot.revision)
            assertEquals(uuid, a.store.categoryUuid(60), "the uuid went with the name through both")
            assertNull(a.store.categoryUuid(50))
            assertNull(a.store.categoryUuid(read.id))
        } finally {
            a.close()
        }
    }

    // ---- 2: the clock is corrected while a replacement waits ---------------------------------------------------------------------------------

    @Test
    fun aClockCorrectionWhileAReplacementWaitsLeavesNoClockInTheJournalToDisagree() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A", withStorage = true)
        try {
            a.signIn(register = true)
            val read = a.repository.createCategory("Read")
            assertTrue(a.sync())
            a.store.establishAcknowledgedFloor() // the account was downloaded whole at the first sync, so the correction needs no pull
            a.clockOffsetMillis = 24L * 60 * 60_000 // a day ahead
            a.repository.upsertCategory(read.copy(sort = 7)) // an edit of the order, marked with a clock from the future
            a.clockOffsetMillis = 0L
            a.failingDisk()
            assertFailsWith<java.io.IOException> { a.repository.replaceSnapshot(a.repository.currentSnapshot.withCategories(Category(id = 50, name = "Read", sort = 7))) }
            assertEquals(1, a.journal().size)
            val before = a.store.allDirty().single { it.field == "order" }.clock
            assertTrue(SyncClock.parse(before).millis > now() + 3_600_000, "the mark carries a clock from the future")
            a.service.clocks.rebaseClockIfAhead { true } // what a cycle does after its pull
            assertEquals(1, a.journal().size, "the correction does not touch the journal: it holds no clock")
            assertTrue(SyncClock.parse(a.store.allDirty().single { it.field == "order" }.clock).millis <= now() + 300_000, "the mark of the table was corrected")
            a.onPersist = { }
            a.repository.flushPersistence()
            assertNull(a.store.meta(SyncV3Service.META_PENDING_REMAP))
            val rows = a.store.allDirty().filter { it.kind == SyncKinds.CATEGORY }
            assertTrue(rows.isNotEmpty() || a.store.categoryUuid(50) != null)
            assertTrue(rows.all { SyncClock.parse(it.clock).millis <= now() + 300_000 }, "every mark, the carried one and the new ones, has a clock of now: $rows")
        } finally {
            a.close()
        }
    }

    // ---- 3: the disk fails, the writer fails, an explicit flush gets there ------------------------------------------------------------------

    @Test
    fun anExplicitFlushThatSucceedsAfterTheWriterFailedAppliesTheJournalAndAsksForACycle() = runBlocking<Unit> {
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
            assertNotNull(a.repository.persistenceFailure.value, "the background writer failed as well")
            assertNotNull(a.store.meta(SyncV3Service.META_PENDING_REMAP))
            val signals = a.service.dirtySignals
            a.onPersist = { }
            a.repository.flushPersistence()
            assertNull(a.store.meta(SyncV3Service.META_PENDING_REMAP), "the explicit flush made it durable, and it was applied")
            assertTrue(a.service.dirtySignals > signals, "and a cycle was asked for")
            assertTrue(a.sync())
            assertTrue(a.sync())
            assertFalse(server.accountRecords("alice").getValue(SyncKinds.CATEGORY to uuid).isLive, "the promotion is not stuck: the removal went")
        } finally {
            a.close()
        }
    }

    // ---- an edit of the categories behind a waiting replacement -----------------------------------------------------------------------------

    @Test
    fun aCategoryDeletedWhileAReplacementWaitsIsRemovedUnderTheUuidTheReplacementMovedToIt() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A", withStorage = true)
        try {
            a.signIn(register = true)
            val read = a.repository.createCategory("Read")
            assertTrue(a.sync())
            val uuid = assertNotNull(a.store.categoryUuid(read.id))
            a.failingDisk()
            assertFailsWith<java.io.IOException> { a.repository.replaceSnapshot(a.repository.currentSnapshot.withCategories(Category(id = 50, name = "Read", sort = 1))) }
            a.repository.deleteCategory(50) // the id means "Read" in the snapshot, and the binding of 50 is not moved yet
            assertEquals(2, a.journal().size)
            assertTrue(a.store.allDirty().none { it.kind == SyncKinds.CATEGORY && it.tombKey != null }, "nothing is marked before the file has it")
            a.onPersist = { }
            a.repository.flushPersistence()
            assertNull(a.store.meta(SyncV3Service.META_PENDING_REMAP))
            assertTrue(a.store.allDirty().any { it.kind == SyncKinds.CATEGORY && it.tombKey == uuid }, "the removal names the uuid of Read")
            assertTrue(a.sync())
            assertTrue(a.sync())
            assertFalse(server.accountRecords("alice").getValue(SyncKinds.CATEGORY to uuid).isLive)
        } finally {
            a.close()
        }
    }

    @Test
    fun anEditMadeBeforeTheReplacementIsMovedToTheNewIdWhenItIsApplied() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A", withStorage = true)
        try {
            a.signIn(register = true)
            val read = a.repository.createCategory("Read")
            assertTrue(a.sync())
            val uuid = assertNotNull(a.store.categoryUuid(read.id))
            a.repository.upsertCategory(read.copy(sort = 9))
            a.failingDisk()
            assertFailsWith<java.io.IOException> { a.repository.replaceSnapshot(a.repository.currentSnapshot.withCategories(Category(id = 50, name = "Read", sort = 9))) }
            assertTrue(a.store.dirtyFor(SyncKinds.CATEGORY, categoryRef(read.id)).any { it.field == "order" }, "still where it was")
            a.sync() // a cycle while the replacement waits: the category's marks are held, not filed under bindings about to move
            assertTrue(a.store.dirtyFor(SyncKinds.CATEGORY, categoryRef(read.id)).any { it.field == "order" }, "and still, after a cycle")
            a.onPersist = { }
            a.repository.flushPersistence()
            assertTrue(a.store.dirtyFor(SyncKinds.CATEGORY, categoryRef(read.id)).isEmpty())
            assertTrue(a.store.dirtyFor(SyncKinds.CATEGORY, categoryRef(50)).any { it.field == "order" }, "moved with the category")
            assertEquals(uuid, a.store.categoryUuid(50))
            assertTrue(a.sync())
            assertEquals(JsonPrimitive(9), server.accountRecords("alice").getValue(SyncKinds.CATEGORY to uuid).fields["order"]?.value)
        } finally {
            a.close()
        }
    }

    @Test
    fun aRevisionOfAnEarlierProcessThatTheFileDoesNotHaveDoesNotHoldBackThePromotion() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A")
        try {
            a.signIn(register = true)
            a.store.setMeta(SyncV3Service.META_REMAP_REV, "999999:another-process")
            a.service.dirty.settlePendingRemap(5)
            assertEquals("5", a.store.meta(SyncV3Service.META_REMAP_REV)?.substringBefore(':'))
        } finally {
            a.close()
        }
    }

    // ---- 5: a name is asked once, whatever the batches do ------------------------------------------------------------------------------------

    @Test
    fun manyBatchesAskingForTheSameNamesAskEachOnceEvenWhenTheAnswersComeAtOnce() = runBlocking<Unit> {
        val calls = ConcurrentHashMap<String, AtomicInteger>()
        val gate = RepositoryAddressGate({ host -> calls.getOrPut(host) { AtomicInteger() }.incrementAndGet(); Thread.sleep(300); listOf("93.184.216.34") }, ::now, maxInFlight = 400, scope = CoroutineScope(SupervisorJob() + Dispatchers.IO))
        val names = (1..300).map { "h$it.example.org" }
        coroutineScope {
            names.forEach { name -> repeat(6) { launch(Dispatchers.Default) { assertEquals(setOf("https://$name/r"), gate.judged(setOf("https://$name/r")).allowed) } } }
        }
        assertEquals(emptyMap(), calls.filterValues { it.get() != 1 }.mapValues { it.value.get() }, "a name asked more than once")
    }
}
