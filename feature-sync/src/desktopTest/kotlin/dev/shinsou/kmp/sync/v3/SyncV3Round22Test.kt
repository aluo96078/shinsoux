package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.data.AppSnapshot
import dev.shinsou.kmp.domain.model.Category
import dev.shinsou.kmp.domain.model.ExtensionRepo
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The twenty-first review (docs/architecture/0017 section 9.27). */
class SyncV3Round22Test {
    private val source = TestSourceKey.packageId to TestSourceKey.sourceId
    private val repoUrl = "https://plugins.example.org/repo"

    private fun workHash(remoteId: String) = WorkKey(1, TestSourceKey.packageId, TestSourceKey.sourceId, remoteId).hash

    private suspend fun TestDevice.addTitle(remoteId: String): Long {
        val manga = repository.upsertManga(fixtures.manga(remoteId, remoteId))
        repository.upsertChapters(fixtures.chapters(manga.id, remoteId, listOf("u1")))
        return manga.id
    }

    // ---- 1: a category whose binding was lost is not matched to a record by name -------------------------------------------------------------

    private fun categoryRecord(uuid: String, name: String) = StoredRecord(
        SyncKinds.CATEGORY, uuid,
        state = LwwMerge.LocalState(mapOf("name" to LwwMerge.LocalField(JsonPrimitive(name), "5:0:x", dirty = false))),
        unapplied = true,
    )

    @Test
    fun aRecordIsMatchedByNameOnlyToACategoryWhoseBindingWasNotLost() = runBlocking<Unit> {
        val a = TestDevice(FakeSyncServer(), "A")
        try {
            val snapshot = AppSnapshot(categories = listOf(Category.Default, Category(id = 1, name = "B", sort = 1)), categoryIdHighWater = 1)
            fun apply(noAdopt: Set<Long>) = SyncApplier(
                snapshot, SyncApplyContext(a.identity, emptyMap(), emptyMap(), { _, _ -> emptySet() }, 0).also { it.noAdoptCategories = noAdopt }, HashMap(),
            ).apply(listOf(categoryRecord("uuid-old", "b")))
            assertEquals(mapOf("uuid-old" to 1L), apply(emptySet()).newBindings, "the ordinary case: adopted by name")
            val refused = apply(setOf(1L))
            assertTrue(refused.newBindings.none { it.value == 1L }, "id 1 is not bound to the old record")
            assertEquals(2, refused.snapshot.categories.count { it.name.equals("B", ignoreCase = true) }, "the record becomes a category of its own")
        } finally {
            a.close()
        }
    }

    @Test
    fun aDroppedRemapForbidsAdoptionUntilTheRescanBindsTheCategoryAgain() = runBlocking<Unit> {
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
            assertEquals(setOf(first.id), a.store.noAdoptCategories(), "in the transaction that dropped the entry")
            assertTrue(a.sync())
            val bound = assertNotNull(a.store.categoryUuid(first.id))
            assertTrue(bound != uuidA, "the rescan gave the category a uuid of its own")
            assertTrue(a.store.noAdoptCategories().isEmpty(), "and the ban ended with the binding")
        } finally {
            a.close()
        }
    }

    @Test
    fun aCycleThatSeesTheLibraryScheduledForAScanDefersInsteadOfProjecting() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = TestDevice(server, "A")
        val b = TestDevice(server, "B")
        try {
            a.signIn(register = true)
            assertTrue(a.sync())
            b.signIn(register = false)
            b.repository.createCategory("Remote")
            assertTrue(b.sync())
            // An entry is dropped (and the scan asked for) while the cycle is between its promotion and the publication of what it pulled.
            a.service.onBeforeProjectionPublish = { a.store.setMeta(SyncV3Service.META_INITIAL_DONE, "0") }
            assertFalse(a.sync(), "deferred")
            a.service.onBeforeProjectionPublish = {}
            assertTrue(a.repository.currentSnapshot.categories.none { it.name == "Remote" }, "nothing was projected")
            assertTrue(a.sync())
            assertEquals("1", a.store.meta(SyncV3Service.META_INITIAL_DONE), "the next cycle scanned first")
            assertTrue(a.repository.currentSnapshot.categories.any { it.name == "Remote" })
        } finally {
            a.close(); b.close()
        }
    }

    // ---- 2: a rescan marks only what has no mark ----------------------------------------------------------------------------------------------

    @Test
    fun aRescanKeepsTheMarksThatAreThere() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = TestDevice(server, "A")
        try {
            a.signIn(register = true)
            val read = a.repository.createCategory("Read")
            assertTrue(a.sync())
            a.repository.upsertCategory(read.copy(name = "Renamed")) // an edit, marked and not sent
            val before = a.store.dirtyFor(SyncKinds.CATEGORY, categoryRef(read.id)).single { it.field == "name" }
            a.store.setMeta(SyncV3Service.META_INITIAL_DONE, "0")
            a.service.dirty.ensureSeeded()
            assertEquals("1", a.store.meta(SyncV3Service.META_INITIAL_DONE))
            val after = a.store.dirtyFor(SyncKinds.CATEGORY, categoryRef(read.id)).single { it.field == "name" }
            assertEquals(before, after, "the clock of the edit is the one it was made at")
            assertTrue(a.store.dirtyFor(SyncKinds.CATEGORY, categoryRef(read.id)).any { it.field == "order" }, "what had no mark got one")
        } finally {
            a.close()
        }
    }

    // ---- 3: the descriptors that are owed are kept with the account ---------------------------------------------------------------------------

    @Test
    fun aDescriptorWhoseNameDidNotAnswerIsOwedUntilItIsSentAndStaysOwedAcrossRestarts() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = TestDevice(server, "A")
        try {
            a.signIn(register = true)
            a.sources = mapOf(source to SyncSourceInfo("Test Source", "zh", repoUrl))
            var failing = true
            a.resolveHost = { _ -> if (failing) error("no network") else listOf("93.184.216.34") }
            assertTrue(a.sync()) // the fingerprint of the sources is on the account now: only what is owed is sent again
            a.addTitle("w1")
            assertTrue(a.sync())
            assertEquals(setOf(workHash("w1")), a.store.owedDescriptors())
            failing = false
            a.clockOffsetMillis = 120_000L // the backoff is over
            assertTrue(a.sync())
            assertEquals(emptySet(), a.store.owedDescriptors())
            assertEquals(repoUrl, server.accountWork("alice", workHash("w1"))?.repositoryUrl)
        } finally {
            a.close()
        }
    }

    @Test
    fun aTitleThatCameDownWithoutItsSourceIsOwedItsDescriptor() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = TestDevice(server, "A")
        val b = TestDevice(server, "B")
        try {
            a.signIn(register = true)
            b.signIn(register = false)
            b.sources = mapOf(source to SyncSourceInfo("Test Source", "zh", repoUrl))
            b.resolveHost = { _ -> listOf("93.184.216.34") }
            assertTrue(b.sync()) // B's sources are on the account now: only what is owed is sent again
            a.addTitle("w1") // A knows no source: its descriptor says nothing of one
            assertTrue(a.sync())
            assertTrue(b.sync())
            assertTrue(b.sync())
            assertEquals(emptySet(), b.store.owedDescriptors())
            assertEquals(repoUrl, server.accountWork("alice", workHash("w1"))?.repositoryUrl)
        } finally {
            a.close(); b.close()
        }
    }

    @Test
    fun theOwedDescriptorsDoNotFollowADeviceToAnotherAccount() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = TestDevice(server, "A")
        try {
            a.signIn(register = true)
            assertTrue(a.sync())
            a.store.setOwedDescriptors(setOf("someone-elses-work"))
            a.signIn(register = true, user = "bob")
            assertEquals(emptySet(), a.store.owedDescriptors())
        } finally {
            a.close()
        }
    }

    // ---- 5: a fragment in a repository URL is not the separator of a removal ----------------------------------------------------------------------

    @Test
    fun aRepositoryUrlWithAFragmentAndACategoryRemovalAreOneEntryThatApplies() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = TestDevice(server, "A", withStorage = true)
        try {
            a.signIn(register = true)
            val other = a.repository.createCategory("Other")
            assertTrue(a.sync())
            val uuid = assertNotNull(a.store.categoryUuid(other.id))
            val url = "https://repo.example.org/#legacy"
            val session = a.service.dirty.session
            a.repository.updateSettings { s -> s.copy(appearance = s.appearance.copy(amoledDark = true)) }
            val revision = a.repository.currentSnapshot.revision
            val entry = RemapEntry(
                revision, session, listOf(other.id), emptyList(),
                listOf(
                    DirtyEntry(SyncKinds.CATEGORY, removedRef(categoryRef(other.id), uuid), DirtyEntry.DELETED_FIELD, "", "true", uuid),
                    DirtyEntry(SyncKinds.SETTING, "s:a#b|c%7C:é", "value", ""),
                ),
                repoMarks = listOf(DirtyEntry(SyncKinds.REPOSITORY, "r:$url", DirtyEntry.DELETED_FIELD, "", "false")),
                repos = listOf(ExtensionRepo(baseUrl = url, name = "R", signingKeyFingerprint = "ab12")),
            )
            val text = RemapJournal.encode(listOf(entry))
            val read = RemapJournal.read(text)
            assertFalse(read.damaged, "a '#' in a repository URL or a setting path is text")
            assertEquals(listOf(entry), read.entries, "every character of the refs comes back as it went in")
            a.store.setMeta(SyncV3Service.META_PENDING_REMAP, text)
            a.service.dirty.applyDurable(revision)
            assertNull(a.store.meta(SyncV3Service.META_PENDING_REMAP))
            assertTrue(a.store.allDirty().any { it.tombKey == uuid }, "the removal of the category was written")
        } finally {
            a.close()
        }
    }

    @Test
    fun aRemovalRefStillNeedsItsKeyAndARefWithoutANumberIsStillDamage() {
        fun marked(kind: String, ref: String, field: String, aux: String, key: String) =
            RemapJournal.decodeChecked("E|5|p\n${if (kind == "repository") "R" else "F"}|$kind|$ref|$field||$aux|$key||").second
        assertFalse(marked("repository", "r:https://x.example/#a", "~deleted", "false", ""))
        assertFalse(marked("setting", "s:a#b", "value", "", ""))
        assertTrue(marked("category", "k:3#", "~deleted", "true", ""), "a removal names the record it removes")
        assertTrue(marked("category", "k:x#uuid", "~deleted", "true", "uuid"), "and the id before the '#' is a number")
        assertFalse(marked("library", "m:3#key", "~deleted", "true", "key"))
    }

    // ---- 6: every block the IANA registry does not make globally reachable ---------------------------------------------------------------------

    @Test
    fun everyIpv4BlockThatIsNotGloballyReachableIsRefusedAtBothEnds() {
        val refused = listOf(
            "0.0.0.0", "0.255.255.255", "10.0.0.0", "10.255.255.255", "100.64.0.0", "100.127.255.255", "127.0.0.0", "127.255.255.255",
            "169.254.0.0", "169.254.255.255", "172.16.0.0", "172.31.255.255", "192.0.0.0", "192.0.0.8", "192.0.0.11", "192.0.0.170", "192.0.0.255",
            "192.0.2.0", "192.0.2.255", "192.88.99.0", "192.88.99.1",
            "192.88.99.255", "192.168.0.0", "192.168.255.255", "198.18.0.0", "198.19.255.255",
            "198.51.100.0", "198.51.100.255", "203.0.113.0", "203.0.113.255", "224.0.0.0", "239.255.255.255", "240.0.0.0", "255.255.255.254",
            "255.255.255.255",
        )
        val public = listOf(
            "1.0.0.0", "8.8.8.8", "192.0.0.9", "192.0.0.10", "192.31.196.0", "192.31.196.255", "192.52.193.0", "192.52.193.255", "192.175.48.0", "192.175.48.255", "9.255.255.255", "11.0.0.0", "100.63.255.255", "100.128.0.0", "126.255.255.255", "128.0.0.0", "169.253.255.255",
            "169.255.0.0", "172.15.255.255", "172.32.0.0", "191.255.255.255", "192.0.1.0", "192.0.3.0", "192.31.195.255", "192.31.197.0",
            "192.52.192.255", "192.52.194.0", "192.88.98.255", "192.88.100.0", "192.167.255.255", "192.169.0.0", "192.175.47.255",
            "192.175.49.0", "198.17.255.255", "198.20.0.0", "198.51.99.255", "198.51.101.0", "203.0.112.255", "203.0.114.0", "223.255.255.255",
        )
        refused.forEach { assertFalse(isPubliclyRoutableAddress(it), it) }
        public.forEach { assertTrue(isPubliclyRoutableAddress(it), it) }
        assertEquals(NON_GLOBAL_IPV4.size, 16, "the registry's blocks, whole")
    }

    @Test
    fun theIpv4BlocksAreRefusedInsideMappedAndTranslatedAddressesToo() {
        listOf("::ffff:192.88.99.1", "64:ff9b::c058:6301", "::ffff:192.0.0.8", "::ffff:198.18.0.1", "::ffff:8.8.8.8", "::ffff:192.0.0.9", "::ffff:192.31.196.1").forEach { assertFalse(isPubliclyRoutableAddress(it), it) }
        listOf("64:ff9b::808:808", "64:ff9b::c000:9", "64:ff9b::c01f:c401").forEach { assertTrue(isPubliclyRoutableAddress(it), it) }
    }

    @Test
    fun theIpv6BlocksThatAreNotGloballyReachableAreRefused() {
        listOf(
            "2001::", "2001:1::", "2001:1::4", "2001:1:1::1", "2001:2::1", "2001:4::1", "2001:4:111::1", "2001:10::1", "2001:40::1", "2001:1ff:ffff::1", "2001:db8::", "2001:db8:ffff::1", "2002::", "2002:ffff::1",
            "3fff::", "3fff:fff:ffff::1", "fe80::1", "fc00::1", "ff02::1", "::1", "::",
        ).forEach { assertFalse(isPubliclyRoutableAddress(it), it) }
        listOf(
            "2001:200::1", "2001:4860:4860::8888", "2620:4f:7fff::1", "2620:4f:8001::1", "3fff:1000::1", "2606:4700::1111",
            "2001:1::1", "2001:1::2", "2001:1::3", "2001:3::", "2001:3:ffff:ffff::1", "2001:4:112::1", "2001:4:112:ffff::1", "2001:20::1", "2001:2f:ffff::1", "2001:30::1", "2001:3f::1",
            "2620:4f:8000::", "2620:4f:8000:ffff::1",
        ).forEach { assertTrue(isPubliclyRoutableAddress(it), it) }
    }
}
