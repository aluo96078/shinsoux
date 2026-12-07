package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.data.AppSnapshot
import dev.shinsou.kmp.domain.model.Category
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

/** The fourteenth review (docs/architecture/0017 section 9.20). */
class SyncV3Round14Test {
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

    // ---- 1: a remap that did not reach the file leaves the marks where they were -------------------------------------------------------

    @Test
    fun aRemapThatDidNotReachTheFileKeepsTheEditNotPromotedYetOnTheCategoryTheFileHas() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A", withStorage = true)
        try {
            a.signIn(register = true)
            val read = a.repository.createCategory("Read")
            assertTrue(a.sync())
            val uuid = assertNotNull(a.store.categoryUuid(read.id))
            a.repository.upsertCategory(read.copy(sort = 7)) // an edit of the order, marked and not promoted
            assertTrue(a.store.dirtyFor(SyncKinds.CATEGORY, categoryRef(read.id)).any { it.field == "order" })
            val onDisk = a.repository.currentSnapshot
            a.onPersist = { throw java.io.IOException("the process died before the file was written") }
            assertFailsWith<java.io.IOException> {
                a.repository.replaceSnapshot(onDisk.withCategories(Category(id = 50, name = "Read", sort = 7)))
            }
            assertTrue(a.store.dirtyFor(SyncKinds.CATEGORY, categoryRef(read.id)).any { it.field == "order" }, "not touched before the file has the replacement")
            assertTrue(a.store.dirtyFor(SyncKinds.CATEGORY, categoryRef(50)).isEmpty())
            a.service.dirty.startNewSession()
            a.service.dirty.settlePendingRemap(onDisk.revision) // the next start finds the old snapshot
            assertTrue(a.store.dirtyFor(SyncKinds.CATEGORY, categoryRef(read.id)).any { it.field == "order" }, "the edit is on the category the file has")
            assertTrue(a.store.dirtyFor(SyncKinds.CATEGORY, categoryRef(50)).isEmpty(), "and nothing of the replacement was written")
            assertEquals(uuid, a.store.categoryUuid(read.id))
            assertNull(a.store.categoryUuid(50))
        } finally {
            a.close()
        }
    }

    // ---- 2: nothing a remap marked is sent before its snapshot is on disk -------------------------------------------------------------

    @Test
    fun aRemovalOfAReplacementIsNotSentUntilTheSnapshotIsOnDiskEvenWhenTheBackgroundWriterIsTheOneThatGetsItThere() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A", withStorage = true)
        try {
            a.signIn(register = true)
            val read = a.repository.createCategory("Read")
            assertTrue(a.sync())
            val uuid = assertNotNull(a.store.categoryUuid(read.id))
            a.onPersist = { throw java.io.IOException("the disk is full (injected)") }
            assertFailsWith<java.io.IOException> { a.repository.replaceSnapshot(a.repository.currentSnapshot.withCategories()) }
            assertNotNull(a.store.meta(SyncV3Service.META_PENDING_REMAP))
            assertTrue(a.store.allDirty().none { it.tombKey == uuid }, "no removal is stored before the snapshot is on disk")
            val before = server.pushAttempts.size
            assertFalse(a.sync(), "the cycle is held")
            assertTrue(server.accountRecords("alice").getValue(SyncKinds.CATEGORY to uuid).isLive, "the removal was not sent")
            assertTrue(server.pushAttempts.drop(before).none { at -> at.request.records.any { it.kind == SyncKinds.CATEGORY && it.key == uuid } })
            // The disk works again; a later edit makes the background writer write, and that is what makes the replacement durable.
            a.onPersist = { }
            a.repository.updateSettings { it.copy(appearance = it.appearance.copy(amoledDark = true)) }
            val deadline = now() + 15_000
            while (a.store.meta(SyncV3Service.META_PENDING_REMAP) != null && now() < deadline) Thread.sleep(50)
            assertNull(a.store.meta(SyncV3Service.META_PENDING_REMAP), "the background writer told the sync")
            assertTrue(a.sync())
            assertTrue(a.sync())
            assertFalse(server.accountRecords("alice").getValue(SyncKinds.CATEGORY to uuid).isLive, "now it goes")
        } finally {
            a.close()
        }
    }

    // ---- 3: one answer that cannot be told makes the name undecided --------------------------------------------------------------------

    @Test
    fun aNameWithOneAnswerThatIsNotAnAddressIsUndecidedNotJudgedByTheRest() = runBlocking<Unit> {
        val gate = RepositoryAddressGate({ listOf("93.184.216.34", "not-an-address") }, ::now)
        val url = "https://mixed.example.org/r"
        val answer = gate.judged(setOf(url))
        assertTrue(answer.allowed.isEmpty())
        assertEquals(setOf(url), answer.undecided)
    }

    // ---- 4: only a public address is public ---------------------------------------------------------------------------------------------

    @Test
    fun onlyAGlobalUnicastAddressIsPubliclyRoutable() {
        val public = listOf(
            "8.8.8.8", "93.184.216.34", "2606:4700::1111", "2a00:1450:4001::1", "64:ff9b::808:808", "[2606:4700::1111]",
            "2620:4f:7fff::1", "2620:4f:8001::1", "192.0.0.9", "192.0.0.10", "2001:20::1", "2620:4f:8000::1",
        )
        val refused = listOf(
            "0.1.2.3", "10.0.0.1", "100.64.0.1", "127.0.0.1", "169.254.1.1", "172.16.0.1", "192.0.0.8", "192.0.2.1", "192.168.0.1", "198.18.0.1",
            "198.51.100.1", "203.0.113.1", "224.0.0.1", "240.0.0.1", "255.255.255.255",
            "3fff::1", "3fff:fff:ffff::1", "2001:db8::1", "2001::1", "2001:2::1", "2001:10::1", "2001:1ff::1", "2002:808:808::1",
            "64:ff9b:1::1", "64:ff9b::a00:1", "::ffff:10.0.0.1", "::ffff:8.8.8.8", "::ffff:808:808", "::1", "::", "fe80::1", "fc00::1", "fd00::1", "ff02::1", "4000::1", "5f00::1", "1::1",
        )
        public.forEach { assertTrue(isPubliclyRoutableAddress(it), it) }
        refused.forEach { assertFalse(isPubliclyRoutableAddress(it), it) }
        assertTrue(isPubliclyRoutableAddress("3fff:1000::1"), "just outside 3fff::/20")
    }

    @Test
    fun theGateRefusesANonPublicIpv6AsALiteralAsOneAnswerAndInAMix() = runBlocking<Unit> {
        val answers = mapOf(
            "one.example.org" to listOf("3fff::1"),
            "mix.example.org" to listOf("2606:4700::1111", "3fff::1"),
            "ok.example.org" to listOf("2606:4700::1111", "93.184.216.34"),
        )
        val gate = RepositoryAddressGate({ host -> answers.getValue(host) }, ::now)
        val urls = setOf("https://[3fff::1]/r", "https://one.example.org/r", "https://mix.example.org/r", "https://ok.example.org/r", "https://[2606:4700::1111]/r")
        val answer = gate.judged(urls)
        assertEquals(setOf("https://ok.example.org/r", "https://[2606:4700::1111]/r"), answer.allowed)
        assertTrue(answer.undecided.isEmpty(), "they were answered: a refusal, not a gap")
    }

    // ---- 5: a stuck name holds no other name, and is asked once -------------------------------------------------------------------------

    @Test
    fun aNameThatNeverAnswersDoesNotHoldTheOthersAndIsOnlyAskedOnce() = runBlocking<Unit> {
        val calls = ConcurrentHashMap<String, AtomicInteger>()
        val gate = RepositoryAddressGate(
            resolve = { host ->
                calls.getOrPut(host) { AtomicInteger() }.incrementAndGet()
                if (host == "stuck.example.org") {
                    Thread.sleep(20_000) // a blocking lookup that cannot be cancelled
                    emptyList()
                } else {
                    listOf("93.184.216.34")
                }
            },
            nowMillis = ::now,
            batchTimeoutMillis = 400,
        )
        val stuck = "https://stuck.example.org/r"
        val fine = "https://fine.example.org/r"
        val first = gate.judged(setOf(stuck, fine))
        assertEquals(setOf(fine), first.allowed, "the name that answered is used")
        assertEquals(setOf(stuck), first.undecided)
        val second = gate.judged(setOf(stuck, fine))
        assertEquals(setOf(fine), second.allowed)
        assertEquals(1, calls.getValue("stuck.example.org").get(), "the lookup in progress is waited for again, not started again")
        assertEquals(2, calls.getValue("fine.example.org").get(), "an allowance is asked again at every upload (section 9.23)")
    }
}
