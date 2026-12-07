package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.data.AppSnapshot
import dev.shinsou.kmp.domain.model.Category
import dev.shinsou.kmp.domain.model.ExtensionRepo
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The twentieth review (docs/architecture/0017 section 9.26). */
class SyncV3Round21Test {
    private fun now() = System.currentTimeMillis()

    // ---- 1: names that do not fit are not left out for ever -------------------------------------------------------------------------------

    @Test
    fun nineNamesThatResolveAtOnceAreAllAnsweredWithinTwoRounds() = runBlocking<Unit> {
        val names = (1..9).map { "n$it.example.org" }
        val gate = RepositoryAddressGate({ listOf("93.184.216.34") }, ::now, maxInFlight = 8)
        val urls = names.map { "https://$it/r" }.toSet()
        val answered = HashSet<String>()
        repeat(2) { answered += gate.judged(urls).allowed }
        assertEquals(urls, answered, "every name was answered in one of the two rounds")
    }

    @Test
    fun aNinthNameIsAnsweredEvenWhenTheFirstEightNeverGiveAnAnswer() = runBlocking<Unit> {
        val names = (1..9).map { "n$it.example.org" }
        val gate = RepositoryAddressGate({ host -> if (host == "n9.example.org") listOf("93.184.216.34") else emptyList() }, ::now, maxInFlight = 8)
        val urls = names.map { "https://$it/r" }.toSet()
        val answered = HashSet<String>()
        repeat(2) { answered += gate.judged(urls).allowed }
        assertTrue("https://n9.example.org/r" in answered, "the one that did not fit the first time goes first the second")
    }

    // ---- 2: replayed one by one, an entry is read again where it is changed -----------------------------------------------------------------

    @Test
    fun aRemovalFromTheAccountMadeBetweenTheReadAndTheReplayOfAnEntryIsKept() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = TestDevice(server, "A", withStorage = true)
        try {
            a.signIn(register = true)
            assertTrue(a.sync())
            val url = "https://plugins.example.org/repo"
            val session = a.service.dirty.session
            a.repository.updateSettings { s -> s.copy(appearance = s.appearance.copy(amoledDark = true)) }
            val low = a.repository.currentSnapshot.revision
            a.repository.updateSettings { s -> s.copy(appearance = s.appearance.copy(amoledDark = false)) }
            val high = a.repository.currentSnapshot.revision
            val repo = ExtensionRepo(baseUrl = url, name = "R", signingKeyFingerprint = "ab12")
            val adds = RemapEntry(
                low, session, emptyList(), emptyList(), emptyList(),
                repoMarks = listOf("~deleted", "url", "name", "trustedPublishers").map { f -> DirtyEntry(SyncKinds.REPOSITORY, "r:$url", f, "", if (f == "~deleted") "false" else null) },
                repos = listOf(repo),
            )
            val bad = RemapEntry(high, session, emptyList(), emptyList(), listOf(DirtyEntry(SyncKinds.SETTING, "s:bad", "value", "")))
            a.store.setMeta(SyncV3Service.META_PENDING_REMAP, RemapJournal.encode(listOf(adds, bad)))
            a.service.dirty.beforeReplay = { e -> if (e.fresh.any { it.ref == "s:bad" }) error("a failure of the program (injected)") }
            // The user removes the repository from the account right after the quarantine has read the journal.
            a.service.dirty.afterQuarantineRead = { a.service.dirty.markRepositoriesForgotten(listOf(url)) }
            a.service.dirty.applyDurable(high)
            a.service.dirty.beforeReplay = null
            a.service.dirty.afterQuarantineRead = null
            assertEquals(RepoWant.Forget, a.store.repoIntent(url)?.want, "the removal stands; the stale addition was not applied over it")
            assertNull(a.store.meta(SyncV3Service.META_PENDING_REMAP))
        } finally {
            a.close()
        }
    }

    // ---- 3: a lost remap does not leave the old bindings behind --------------------------------------------------------------------------------

    @Test
    fun aLostReplacementThatChangedWhatAnIdMeansDoesNotWriteTheNewCategoryIntoTheOldRecord() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = TestDevice(server, "A", withStorage = true)
        try {
            a.signIn(register = true)
            val first = a.repository.createCategory("A")
            assertTrue(a.sync())
            val uuidA = assertNotNull(a.store.categoryUuid(first.id))
            a.onPersist = { throw java.io.IOException("the disk is full (injected)") }
            val kept = a.repository.currentSnapshot
            assertFailsWith<java.io.IOException> {
                a.repository.replaceSnapshot(kept.copy(categories = listOf(Category.Default, Category(id = first.id, name = "B", sort = 1))))
            }
            a.service.dirty.beforeReplay = { e -> if (e.whole) error("a failure of the program (injected)") }
            a.onPersist = { }
            a.repository.flushPersistence()
            a.service.dirty.beforeReplay = null
            assertNull(a.store.meta(SyncV3Service.META_PENDING_REMAP), "the lost entry is out")
            assertNull(a.store.categoryUuid(first.id), "and so is the binding the id had: the id is B's now")
            assertEquals("0", a.store.meta(SyncV3Service.META_INITIAL_DONE))
            assertTrue(a.sync())
            val records = server.accountRecords("alice").filterKeys { it.first == SyncKinds.CATEGORY }
            assertEquals("A", records.getValue(SyncKinds.CATEGORY to uuidA).fields["name"]?.value?.let { (it as kotlinx.serialization.json.JsonPrimitive).content }, "B was not written into A's record")
            assertTrue(records.keys.any { it.second != uuidA && it.second != "default" }, "B is a record of its own")
        } finally {
            a.close()
        }
    }

    // ---- 6: the journal is read strictly --------------------------------------------------------------------------------------------------------

    private fun damaged(vararg lines: String): Boolean = RemapJournal.decodeChecked("E|5|p\n" + lines.joinToString("\n")).second

    @Test
    fun aMoveWithTheWrongNumberOfFieldsOrAMarkThatIsNotOfItsKindIsDamage() {
        assertFalse(damaged("M|1|2|uuid"))
        assertTrue(damaged("M|1|2|uuid|extra"))
        assertTrue(damaged("M|1|2"))
        fun mark(kind: String, ref: String, field: String, aux: String = "", key: String = "") = "F|$kind|$ref|$field||$aux|$key||"
        assertFalse(damaged(mark("category", "k:3", "name")))
        assertTrue(damaged(mark("category", "k:abc", "name")), "a category ref needs a number")
        assertTrue(damaged(mark("category", "k:3", "bogus")), "a field of another kind")
        assertTrue(damaged(mark("category", "k:3", "read")), "a field of another kind")
        assertTrue(damaged(mark("package", "p:has space", "version")), "a package key that cannot be one")
        assertTrue(damaged(mark("category", "k:3#uuid1", "~deleted", aux = "false", key = "uuid1")), "a removal carries true")
        assertTrue(damaged(mark("category", "k:3#uuid1", "~deleted", aux = "true", key = "")), "a removal carries the key it removes")
        assertTrue(damaged(mark("category", "k:3#uuid1", "~deleted", aux = "true", key = "other")), "the same key as its ref")
        assertFalse(damaged(mark("category", "k:3#uuid1", "~deleted", aux = "true", key = "uuid1")))
    }

    @Test
    fun aDamagedEntryThatMayHaveTouchedCategoriesTakesTheEntriesAfterItAndTheirBindingsWithIt() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = TestDevice(server, "A", withStorage = true)
        try {
            a.signIn(register = true)
            val one = a.repository.createCategory("One")
            val two = a.repository.createCategory("Two")
            val three = a.repository.createCategory("Three")
            val four = a.repository.createCategory("Four")
            assertTrue(a.sync())
            val session = a.service.dirty.session
            val before = RemapEntry(5, session, emptyList(), emptyList(), listOf(DirtyEntry(SyncKinds.SETTING, "s:x", "value", "")))
            val after = RemapEntry(7, session, listOf(three.id), emptyList(), emptyList())
            val text = RemapJournal.encode(listOf(before))!! + "\nE|6|$session\nA|${one.id}\nF|category|k:${two.id}|bogus||||||\n" + RemapJournal.encode(listOf(after))!!
            a.store.setMeta(SyncV3Service.META_PENDING_REMAP, text)
            assertEquals(listOf(5L), a.service.dirty.journalEntries().map { it.revision }, "the entry after the damaged one is out with it")
            assertNull(a.store.categoryUuid(one.id), "the id the damaged entry names")
            assertNull(a.store.categoryUuid(three.id), "the id the entry after it names")
            assertNull(a.store.categoryUuid(two.id), "the id a mark of the damaged entry names")
            assertNotNull(a.store.categoryUuid(four.id), "an id nothing names keeps its binding")
            assertEquals("0", a.store.meta(SyncV3Service.META_INITIAL_DONE))
        } finally {
            a.close()
        }
    }

    @Test
    fun aDamagedEntryWhoseHeaderCannotBeReadMayHaveTouchedAnyCategory() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = TestDevice(server, "A", withStorage = true)
        try {
            a.signIn(register = true)
            val one = a.repository.createCategory("One")
            val two = a.repository.createCategory("Two")
            assertTrue(a.sync())
            a.store.setMeta(SyncV3Service.META_PENDING_REMAP, "E|zz|nobody\nA|${one.id}")
            assertTrue(a.service.dirty.journalEntries().isEmpty())
            assertNull(a.store.categoryUuid(one.id))
            assertNull(a.store.categoryUuid(two.id), "it cannot be told which: every binding goes")
        } finally {
            a.close()
        }
    }

    @Test
    fun aDamagedEntryThatCannotHaveTouchedCategoriesLeavesTheBindingsAlone() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = TestDevice(server, "A", withStorage = true)
        try {
            a.signIn(register = true)
            val one = a.repository.createCategory("One")
            assertTrue(a.sync())
            val session = a.service.dirty.session
            a.store.setMeta(SyncV3Service.META_PENDING_REMAP, "E|6|$session\nF|setting|s:x|nonsense||||||")
            assertTrue(a.service.dirty.journalEntries().isEmpty())
            assertNotNull(a.store.categoryUuid(one.id))
        } finally {
            a.close()
        }
    }

    @Test
    fun anEntryThatCannotBeReplayedAndMayHaveTouchedCategoriesTakesTheEntriesAfterItWithIt() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = TestDevice(server, "A", withStorage = true)
        try {
            a.signIn(register = true)
            assertTrue(a.sync())
            val session = a.service.dirty.session
            a.repository.updateSettings { s -> s.copy(appearance = s.appearance.copy(amoledDark = true)) }
            val low = a.repository.currentSnapshot.revision
            a.repository.updateSettings { s -> s.copy(appearance = s.appearance.copy(amoledDark = false)) }
            val high = a.repository.currentSnapshot.revision
            val lost = RemapEntry(low, session, emptyList(), emptyList(), listOf(DirtyEntry(SyncKinds.SETTING, "s:bad", "value", "")), whole = true)
            val later = RemapEntry(high, session, emptyList(), emptyList(), listOf(DirtyEntry(SyncKinds.SETTING, "s:later", "value", "")))
            a.store.setMeta(SyncV3Service.META_PENDING_REMAP, RemapJournal.encode(listOf(lost, later)))
            a.service.dirty.beforeReplay = { e -> if (e.fresh.any { it.ref == "s:bad" }) error("a failure of the program (injected)") }
            a.service.dirty.applyDurable(high)
            a.service.dirty.beforeReplay = null
            assertNull(a.store.meta(SyncV3Service.META_PENDING_REMAP))
            assertTrue(a.store.dirtyFor(SyncKinds.SETTING, "s:later").isEmpty(), "it was worked out from the entry that is lost: not applied")
            assertEquals("0", a.store.meta(SyncV3Service.META_INITIAL_DONE))
        } finally {
            a.close()
        }
    }
}
