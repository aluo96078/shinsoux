package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.contract.AccountPackage
import dev.shinsou.kmp.data.AppSnapshot
import dev.shinsou.kmp.data.AppSnapshotJson
import dev.shinsou.kmp.data.SnapshotChange
import dev.shinsou.kmp.data.SnapshotReplacementOrigin
import dev.shinsou.kmp.domain.model.Category
import dev.shinsou.kmp.domain.model.ExtensionRepo
import kotlinx.coroutines.delay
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

/**
 * The twelfth review (docs/architecture/0017 section 9.18): what a whole replacement of the library (a restored backup, an
 * import, a reset) does to the categories and their uuids, what the address gate refuses, and how far a removal from the
 * account reaches.
 */
class SyncV3RestoreAndGateTest {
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

    private suspend fun TestDevice.addTitle(remoteId: String, title: String): Long {
        val manga = repository.upsertManga(fixtures.manga(remoteId, title))
        repository.upsertChapters(fixtures.chapters(manga.id, remoteId, listOf("u1")))
        return manga.id
    }

    private fun FakeSyncServer.customCategories() =
        accountRecords("alice").filter { it.key.first == SyncKinds.CATEGORY && it.key.second != "default" }

    private fun FakeSyncServer.liveCategoryNames() =
        customCategories().filterValues { it.isLive }.entries.associate { it.key.second to (it.value.fields["name"]?.value as? JsonPrimitive)?.content.orEmpty() }

    /** A device signed in to a fresh account that holds the category [name] under a uuid, with nothing more. */
    private suspend fun deviceWithCategory(server: FakeSyncServer, name: String = "Read"): Triple<TestDevice, Category, String> {
        val a = TestDevice(server, "A")
        a.signIn(register = true)
        val category = a.repository.createCategory(name)
        assertTrue(a.sync())
        return Triple(a, category, assertNotNull(a.store.categoryUuid(category.id)))
    }

    private fun AppSnapshot.withCategories(vararg categories: Category) =
        copy(categories = listOf(Category.Default) + categories, mangaCategories = mangaCategories.filter { l -> l.categoryId == 0L || categories.any { it.id == l.categoryId } })

    private suspend fun TestDevice.syncTwice() {
        assertTrue(sync())
        assertTrue(sync())
    }

    // ---- 1, 2: every entry that replaces the whole library says so ---------------------------------------------------------

    private fun assertNothingRenamedUnderTheOldUuid(server: FakeSyncServer, device: TestDevice, id: Long, oldUuid: String, newName: String?) {
        val account = server.accountRecords("alice")
        assertFalse(account[SyncKinds.CATEGORY to oldUuid]?.isLive == true, "the old category is removed, not renamed")
        if (newName != null) {
            val newKey = assertNotNull(device.store.categoryUuid(id))
            assertTrue(newKey != oldUuid)
            assertEquals(JsonPrimitive(newName), account.getValue(SyncKinds.CATEGORY to newKey).fields.getValue("name").value)
        }
    }

    @Test
    fun aV2RestoreThatGivesAnIdAnotherCategoryDoesNotRenameTheOldOneOnTheAccount() = runBlocking<Unit> {
        val server = fakeServer()
        val (a, read, uuid) = deviceWithCategory(server)
        try {
            val restored = a.repository.currentSnapshot.withCategories(Category(id = read.id, name = "ToRead", sort = 1))
            a.repository.commitSnapshotMutationAtomically<Unit>(restored, SnapshotReplacementOrigin.DIRECT, SnapshotChange.WHOLE_REPLACEMENT) { _, _, journal -> journal() }
            a.syncTwice()
            assertNothingRenamedUnderTheOldUuid(server, a, read.id, uuid, "ToRead")
        } finally {
            a.close()
        }
    }

    @Test
    fun aRestoredSnapshotAnImportAndAResetDoNotRenameTheOldCategoryEither() = runBlocking<Unit> {
        for (entry in listOf("replace", "import", "reset")) {
            val server = fakeServer()
            val (a, read, uuid) = deviceWithCategory(server)
            try {
                val restored = a.repository.currentSnapshot.withCategories(Category(id = read.id, name = "ToRead", sort = 1))
                when (entry) {
                    "replace" -> a.repository.replaceSnapshot(restored)
                    "import" -> a.repository.importSnapshot(AppSnapshotJson.encode(restored))
                    else -> a.repository.reset()
                }
                a.syncTwice()
                assertNothingRenamedUnderTheOldUuid(server, a, read.id, uuid, if (entry == "reset") null else "ToRead")
            } finally {
                a.close()
            }
        }
    }

    // ---- 3..7: what the plan does -----------------------------------------------------------------------------------------

    @Test
    fun aTitleLinkedToAnIdBeforeAndAfterSendsItsCategoriesAgainWhenTheIdMeansAnotherCategory() = runBlocking<Unit> {
        val server = fakeServer()
        val (a, read, uuid) = deviceWithCategory(server)
        try {
            val manga = a.addTitle("w1", "One")
            a.repository.setMangaCategories(manga, listOf(read.id))
            a.syncTwice()
            assertEquals(JsonArray(listOf(JsonPrimitive(uuid))), server.accountRecords("alice").getValue(SyncKinds.LIBRARY to workHash("w1")).fields["categoryIds"]?.value)
            val restored = a.repository.currentSnapshot.withCategories(Category(id = read.id, name = "ToRead", sort = 1))
            assertTrue(restored.mangaCategories.any { it.mangaId == manga && it.categoryId == read.id }, "the link is the same before and after")
            a.repository.replaceSnapshot(restored)
            a.syncTwice()
            val newKey = assertNotNull(a.store.categoryUuid(read.id))
            assertTrue(newKey != uuid)
            assertEquals(JsonArray(listOf(JsonPrimitive(newKey))), server.accountRecords("alice").getValue(SyncKinds.LIBRARY to workHash("w1")).fields["categoryIds"]?.value, "the title is in the new category")
        } finally {
            a.close()
        }
    }

    @Test
    fun aCategoryOfTheSameNameUnderAnotherIdKeepsItsUuidAndNothingIsDuplicated() = runBlocking<Unit> {
        val server = fakeServer()
        val (a, read, uuid) = deviceWithCategory(server)
        try {
            a.repository.replaceSnapshot(a.repository.currentSnapshot.withCategories(Category(id = 50, name = "read", sort = 1)))
            a.syncTwice()
            assertEquals(uuid, a.store.categoryUuid(50), "the uuid went with the name")
            assertNull(a.store.categoryUuid(read.id))
            assertEquals(mapOf(uuid to "read"), server.liveCategoryNames(), "one category on the account, named as it is now")
        } finally {
            a.close()
        }
    }

    @Test
    fun aNameThatTwoCategoriesHadIsNotMovedToTheOneThatReplacesThem() {
        // The library does not let two categories share a name, but a file can: the plan must not guess which one it was.
        val before = listOf(Category(0), Category(1, "Dup", 1), Category(2, "dup ", 2))
        val after = listOf(Category(0), Category(9, "Dup", 1))
        val plan = CategoryRemap.plan(before, after, { "uuid-$it" }, emptySet())
        assertTrue(plan.moves.isEmpty())
        assertEquals(setOf(1L, 2L), plan.removed.map { it.id }.toSet())
        assertEquals(listOf(9L), plan.added.map { it.id })
        // The one and only of that name does move.
        val single = CategoryRemap.plan(before.take(2), after, { "uuid-$it" }, emptySet())
        assertEquals(listOf(1L to 9L), single.moves.map { it.first.id to it.second.id })
    }

    @Test
    fun twoIdsThatSwapNamesKeepTheirOwnUuids() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A")
        try {
            a.signIn(register = true)
            val x = a.repository.createCategory("Alpha")
            val y = a.repository.createCategory("Beta")
            assertTrue(a.sync())
            val kx = assertNotNull(a.store.categoryUuid(x.id))
            val ky = assertNotNull(a.store.categoryUuid(y.id))
            a.repository.replaceSnapshot(
                a.repository.currentSnapshot.withCategories(Category(id = x.id, name = "Beta", sort = 1), Category(id = y.id, name = "Alpha", sort = 2)),
            )
            a.syncTwice()
            assertEquals(ky, a.store.categoryUuid(x.id), "the id that is Beta now has Beta's uuid")
            assertEquals(kx, a.store.categoryUuid(y.id))
            assertEquals(mapOf(kx to "Alpha", ky to "Beta"), server.liveCategoryNames())
        } finally {
            a.close()
        }
    }

    @Test
    fun anEditNotPromotedYetIsCarriedToTheIdTheCategoryMovesTo() = runBlocking<Unit> {
        val server = fakeServer()
        val (a, read, uuid) = deviceWithCategory(server)
        try {
            a.repository.upsertCategory(read.copy(flags = 5)) // marked, not promoted: no cycle has run since
            val edited = a.repository.currentSnapshot.categories.single { it.id == read.id }
            a.repository.replaceSnapshot(a.repository.currentSnapshot.withCategories(Category(id = 50, name = "Read", sort = edited.sort, flags = edited.flags)))
            a.syncTwice()
            assertEquals(uuid, a.store.categoryUuid(50))
            assertEquals(JsonPrimitive(5), server.accountRecords("alice").getValue(SyncKinds.CATEGORY to uuid).fields["flags"]?.value, "the edit made before the restore went up")
        } finally {
            a.close()
        }
    }

    // ---- 8, 9, 10, 11: switches, resync, the projection, the journal ------------------------------------------------------

    @Test
    fun withTheCategorySwitchOffARestoreLeavesTheLinksAndTheMarksWaitForTheSwitch() = runBlocking<Unit> {
        val server = fakeServer()
        val (a, read, uuid) = deviceWithCategory(server)
        try {
            val manga = a.addTitle("w1", "One")
            a.repository.setMangaCategories(manga, listOf(read.id))
            a.syncTwice()
            a.repository.updateSettings { it.copy(sync = it.sync.copy(kinds = it.sync.kinds.copy(categories = false))) }
            a.service.kindsChanged()
            a.repository.replaceSnapshot(a.repository.currentSnapshot.withCategories(Category(id = read.id, name = "ToRead", sort = 1)))
            a.syncTwice()
            assertTrue(a.repository.currentSnapshot.mangaCategories.any { it.mangaId == manga && it.categoryId == read.id }, "the title is not moved back to the default category")
            assertTrue(server.accountRecords("alice").getValue(SyncKinds.CATEGORY to uuid).isLive, "the categories wait for their switch")
            a.repository.updateSettings { it.copy(sync = it.sync.copy(kinds = it.sync.kinds.copy(categories = true))) }
            a.service.kindsChanged()
            a.syncTwice()
            assertNothingRenamedUnderTheOldUuid(server, a, read.id, uuid, "ToRead")
        } finally {
            a.close()
        }
    }

    @Test
    fun aRestoreWhileAResyncRemovesWhatTheAccountLostMakesNoDuplicateAndNoWrongTombstone() = runBlocking<Unit> {
        val server = fakeServer()
        val (a, read, uuid) = deviceWithCategory(server)
        val b = TestDevice(server, "B")
        try {
            b.signIn()
            assertTrue(b.sync())
            val manga = a.addTitle("w-x", "X")
            assertTrue(a.sync())
            assertTrue(b.sync())
            a.repository.upsertManga(a.repository.currentSnapshot.mangas.single { it.id == manga }.copy(favorite = false))
            assertTrue(a.sync())
            server.purgeRecord("alice", SyncKinds.LIBRARY, workHash("w-x"))
            server.raiseFloor("alice")
            val local = b.repository.currentSnapshot.categories.single { it.name == "Read" }
            b.service.onRemovalsWritten = {
                b.service.onRemovalsWritten = {}
                runBlocking { b.repository.replaceSnapshot(b.repository.currentSnapshot.withCategories(Category(id = 50, name = "Read", sort = local.sort))) }
            }
            assertTrue(b.sync())
            assertTrue(b.sync())
            assertEquals(listOf("Read"), b.repository.currentSnapshot.categories.filter { it.id != 0L }.map { it.name })
            assertEquals(mapOf(uuid to "Read"), server.liveCategoryNames(), "the account still has the one category, under its uuid")
        } finally {
            a.close(); b.close()
        }
    }

    @Test
    fun aRestoreBetweenAProjectionAndItsBindingsCannotSeeTheCategoryUnbound() = runBlocking<Unit> {
        val server = fakeServer()
        val (a, fresh, uuid) = deviceWithCategory(server, "Fresh")
        val b = TestDevice(server, "B")
        try {
            b.signIn()
            // The projection creates "Fresh" here; a restore lands right after it was published.
            b.service.onProjectionPublished = {
                b.service.onProjectionPublished = {}
                val id = b.repository.currentSnapshot.categories.single { it.name == "Fresh" }.id
                b.repository.replaceSnapshot(b.repository.currentSnapshot.withCategories(Category(id = id, name = "Other", sort = 1)))
            }
            assertTrue(b.sync())
            assertTrue(b.sync())
            assertTrue(b.sync())
            val account = server.accountRecords("alice")
            assertFalse(account.getValue(SyncKinds.CATEGORY to uuid).isLive, "Fresh, which the restore removed, is removed on the account")
            val other = assertNotNull(b.store.categoryUuid(fresh.id))
            assertTrue(other != uuid, "and Other is not filed under its uuid")
            assertEquals(JsonPrimitive("Other"), account.getValue(SyncKinds.CATEGORY to other).fields.getValue("name").value)
        } finally {
            a.close(); b.close()
        }
    }

    @Test
    fun aUuidTheAccountNoLongerHoldsIsNeitherMovedNorRemovedByARestore() = runBlocking<Unit> {
        val server = fakeServer()
        val (a, read, uuid) = deviceWithCategory(server)
        try {
            server.deleteRecord("alice", SyncKinds.CATEGORY, uuid, "${now() + 1_000}:0:other")
            server.purgeRecord("alice", SyncKinds.CATEGORY, uuid)
            server.raiseFloor("alice")
            a.store.putPrunePending(SyncKinds.CATEGORY, uuid, read.id) // a resync that stopped before it deleted the category
            val before = server.pushAttempts.size
            a.repository.replaceSnapshot(a.repository.currentSnapshot.withCategories(Category(id = 50, name = "Read", sort = 1)))
            a.syncTwice()
            assertTrue(server.pushAttempts.drop(before).none { at -> at.request.records.any { it.kind == SyncKinds.CATEGORY && it.key == uuid } }, "nothing about the lost uuid went up")
            assertTrue(a.store.categoryUuid(50) != uuid, "the new category did not take over a uuid the account dropped")
        } finally {
            a.close()
        }
    }

    // ---- 12, 13, 14, 15: dangling bindings, a failure, the signal, an ordinary edit --------------------------------------------

    @Test
    fun aBindingToAnIdThatHasNoCategoryIsDroppedWhenTheObserverIsInstalled() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A", withStorage = true)
        try {
            a.signIn(register = true)
            // What a stop between the sync tables and the file leaves: a binding for an id the snapshot on disk has no category for.
            a.store.bindCategory(99, "ghost-uuid")
            a.service.start()
            assertNull(a.store.categoryLocalId("ghost-uuid"))
        } finally {
            a.close()
        }
    }

    @Test
    fun aWholeReplacementTheSyncCannotRecordIsNotPublished() = runBlocking<Unit> {
        val server = fakeServer()
        val (a, read, _) = deviceWithCategory(server)
        try {
            val before = a.repository.currentSnapshot
            // What the sync records of a replacement (section 9.21) is the journal entry and the revision, both in sync3_meta.
            a.driver.failWrite = { sql -> sql.contains("sync3_meta", ignoreCase = true) && sql.contains("INSERT", ignoreCase = true) }
            assertFailsWith<java.io.IOException> { a.repository.replaceSnapshot(before.withCategories(Category(id = 50, name = "Other", sort = 1))) }
            a.driver.failWrite = null
            assertEquals(before.categories, a.repository.currentSnapshot.categories, "the library is as it was")
            assertEquals(read.id, a.repository.currentSnapshot.categories.single { it.id != 0L }.id)
        } finally {
            a.close()
        }
    }

    @Test
    fun aRestoreThatOnlyChangesCategoriesAsksForACycleAfterItIsPublished() = runBlocking<Unit> {
        val server = fakeServer()
        val (a, read, _) = deviceWithCategory(server)
        try {
            val signals = a.service.dirtySignals
            a.repository.replaceSnapshot(a.repository.currentSnapshot.withCategories(Category(id = read.id, name = "ToRead", sort = 1)))
            assertTrue(a.service.dirtySignals > signals, "a cycle was asked for")
        } finally {
            a.close()
        }
    }

    @Test
    fun anOrdinaryRenameKeepsTheUuidAndRenamesInPlace() = runBlocking<Unit> {
        val server = fakeServer()
        val (a, read, uuid) = deviceWithCategory(server)
        try {
            a.repository.renameCategory(read.id, "Renamed")
            a.syncTwice()
            assertEquals(mapOf(uuid to "Renamed"), server.liveCategoryNames())
            assertEquals(uuid, a.store.categoryUuid(read.id))
        } finally {
            a.close()
        }
    }

    // ---- 16..20, 22: the address gate -------------------------------------------------------------------------------------

    private val publicRepo = "https://public.example.org/repo"

    private fun TestDevice.answers(map: Map<String, List<String>>) {
        resolveHost = { host -> map[host] ?: listOf("93.184.216.34") }
    }

    private fun urlOf(host: String) = "https://$host/repo"

    @Test
    fun aNameThatResolvesToTheUsersOwnNetworkIsUploadedByNoPath() = runBlocking<Unit> {
        val server = fakeServer()
        val private = mapOf(
            "ten.example.org" to listOf("10.1.2.3"), "loop.example.org" to listOf("127.0.0.1"), "cgnat.example.org" to listOf("100.64.1.1"),
            "ula.example.org" to listOf("fd00::1"), "mapped.example.org" to listOf("::ffff:10.0.0.1"), "linklocal.example.org" to listOf("169.254.3.4"),
        )
        server.deniedHosts = private.keys
        val repos = (private.keys + "public.example.org").map { ExtensionRepo(baseUrl = urlOf(it), name = it, signingKeyFingerprint = "ab12") }
        val a = TestDevice(server, "A", initial = AppSnapshot(extensionRepositories = repos))
        try {
            a.signIn(register = true)
            a.answers(private)
            a.sources = mapOf((TestSourceKey.packageId to TestSourceKey.sourceId) to SyncSourceInfo("Test Source", "zh", urlOf("ten.example.org")))
            a.addTitle("w1", "One")
            a.service.packagesChanged(
                (private.keys + "public.example.org").mapIndexed { i, host ->
                    AccountPackage("zh.p$i~0123456789abcdef", urlOf(host), "Package $i", "1.0", 1, "ab12")
                },
            )
            a.syncTwice()
            assertEquals(listOf(publicRepo), server.accountRecords("alice").filter { it.key.first == SyncKinds.REPOSITORY && it.value.isLive }.keys.map { it.second })
            assertEquals(setOf("zh.p${private.size}~0123456789abcdef"), server.accountRecords("alice").keys.filter { it.first == SyncKinds.PACKAGE }.map { it.second }.toSet())
            assertNull(server.accountWork("alice", workHash("w1"))?.repositoryUrl)
        } finally {
            a.close()
        }
    }

    @Test
    fun oneAnswerOfSeveralOnTheUsersOwnNetworkRefusesTheName() = runBlocking<Unit> {
        val server = fakeServer()
        server.deniedHosts = setOf("mixed.example.org")
        val a = TestDevice(server, "A", initial = AppSnapshot(extensionRepositories = listOf(ExtensionRepo(baseUrl = urlOf("mixed.example.org"), name = "Mixed", signingKeyFingerprint = "ab12"))))
        try {
            a.signIn(register = true)
            a.answers(mapOf("mixed.example.org" to listOf("93.184.216.34", "10.0.0.5")))
            a.syncTwice()
            assertTrue(server.accountRecords("alice").none { it.key.first == SyncKinds.REPOSITORY })
        } finally {
            a.close()
        }
    }

    @Test
    fun aNameThatDoesNotResolveInTimeIsNotSentNotCountedAndAsksAgainTheNextTime() = runBlocking<Unit> {
        val server = fakeServer()
        val url = urlOf("slow.example.org")
        val a = TestDevice(server, "A", initial = AppSnapshot(extensionRepositories = listOf(ExtensionRepo(baseUrl = url, name = "Slow", signingKeyFingerprint = "ab12"))))
        try {
            a.signIn(register = true)
            var mode = "hang"
            a.resolveHost = { _ ->
                when (mode) {
                    "hang" -> { delay(60_000); emptyList() }
                    "fail" -> error("no network")
                    else -> listOf("93.184.216.34")
                }
            }
            assertTrue(a.sync())
            assertTrue(server.accountRecords("alice").none { it.key.first == SyncKinds.REPOSITORY }, "not sent: the name did not resolve in time")
            assertEquals(0, a.service.state.value.pendingCount, "and not counted as waiting")
            assertNull(a.store.repoIntent(url)?.lastGate, "no answer is written (section 9.24)")
            mode = "fail"
            assertTrue(a.sync())
            assertTrue(server.accountRecords("alice").none { it.key.first == SyncKinds.REPOSITORY }, "a failure is not sent either")
            mode = "ok"
            assertTrue(a.sync())
            assertEquals(listOf(url), server.accountRecords("alice").filter { it.key.first == SyncKinds.REPOSITORY && it.value.isLive }.keys.map { it.second }, "and the next try, which asks again, sends it")
        } finally {
            a.close()
        }
    }

    @Test
    fun theRetryOfA401AsksThePinAndTheAddressAgain() = runBlocking<Unit> {
        val server = fakeServer()
        var pinAsked = 0
        var resolved = 0
        val a = TestDevice(
            server, "A",
            repositoriesSyncable = { urls -> pinAsked++; urls },
        )
        try {
            a.signIn(register = true)
            a.resolveHost = { _ -> resolved++; listOf("93.184.216.34") }
            a.service.packagesChanged(listOf(AccountPackage("zh.p~0123456789abcdef", urlOf("cache.example.org"), "P", "1.0", 1, "ab12")))
            server.onPushAttempt = {
                server.expireAccessTokens()
                server.onPushAttempt = null
            }
            assertTrue(a.sync())
            assertTrue(server.pushAttempts.first().unauthorized)
            assertTrue(pinAsked >= 2, "the pin was asked again for the retry: $pinAsked")
            assertTrue(resolved >= 2, "an allowance is not remembered between uploads: $resolved")
            assertTrue(server.accountRecords("alice").keys.any { it.first == SyncKinds.PACKAGE })
        } finally {
            a.close()
        }
    }

    @Test
    fun aNameThatTurnsPrivateLaterRemovesNothingAndTheRemovalStillGoesUp() = runBlocking<Unit> {
        val server = fakeServer()
        val url = urlOf("moves.example.org")
        val a = TestDevice(server, "A", initial = AppSnapshot(extensionRepositories = listOf(ExtensionRepo(baseUrl = url, name = "Moves", signingKeyFingerprint = "ab12"))))
        try {
            a.signIn(register = true)
            assertTrue(a.sync())
            assertEquals(listOf(url), server.accountRecords("alice").filter { it.value.isLive }.keys.filter { it.first == SyncKinds.REPOSITORY }.map { it.second })
            a.clockOffsetMillis = 70_000L // past the 60 seconds an answer is remembered
            a.resolveHost = { _ -> listOf("10.0.0.9") }
            a.syncTwice()
            assertTrue(server.accountRecords("alice").getValue(SyncKinds.REPOSITORY to url).isLive, "the account's record is left alone")
            server.deniedHosts = emptySet()
            a.service.forgetRepositories(listOf(url), url)
            a.syncTwice()
            assertFalse(server.accountRecords("alice").getValue(SyncKinds.REPOSITORY to url).isLive, "an explicit removal still goes up")
            assertTrue("$url tombstone" in server.repositoryPushes)
        } finally {
            a.close()
        }
    }

    @Test
    fun aRepositoryTheGateRefusesIsNotInThePendingCount() = runBlocking<Unit> {
        val server = fakeServer()
        val url = urlOf("count.example.org")
        server.deniedHosts = setOf("count.example.org")
        val a = TestDevice(server, "A", initial = AppSnapshot(extensionRepositories = listOf(ExtensionRepo(baseUrl = url, name = "Count", signingKeyFingerprint = "ab12"))))
        try {
            a.signIn(register = true)
            a.answers(mapOf("count.example.org" to listOf("192.168.0.7")))
            a.syncTwice()
            assertEquals(false, a.store.repoIntent(url)?.lastGate, "the last answer of the gate is no")
            assertEquals(0, a.service.state.value.pendingCount)
        } finally {
            a.close()
        }
    }

    // ---- 21: how far a removal from the account reaches ----------------------------------------------------------------------

    private val scoped = "https://scope.example.org/repo"

    private suspend fun scopedDevice(server: FakeSyncServer): TestDevice {
        val a = TestDevice(server, "A", initial = AppSnapshot(extensionRepositories = listOf(ExtensionRepo(baseUrl = scoped, name = "Scope", signingKeyFingerprint = "ab12"))))
        a.signIn(register = true)
        assertTrue(a.sync())
        return a
    }

    private fun fields(url: String) = mapOf("url" to JsonPrimitive(url), "name" to JsonPrimitive("Scope"), "trustedPublishers" to JsonArray(emptyList()))

    @Test
    fun aSpellingTheMirrorLearnsOfLaterIsRemovedWithTheRest() = runBlocking<Unit> {
        val server = fakeServer()
        val a = scopedDevice(server)
        try {
            a.service.forgetRepositories(listOf(scoped), scoped)
            // Another device had put the repository on the account under another spelling, which this one has not downloaded yet.
            server.putRecord("alice", SyncKinds.REPOSITORY, "$scoped/index.json", fields("$scoped/index.json"))
            a.syncTwice()
            assertFalse(server.accountRecords("alice").getValue(SyncKinds.REPOSITORY to "$scoped/index.json").isLive, "removed too")
            assertFalse(server.accountRecords("alice").getValue(SyncKinds.REPOSITORY to scoped).isLive)
        } finally {
            a.close()
        }
    }

    @Test
    fun aRepositoryAddedBackAfterTheRemovalOnAnotherDeviceIsNotRemoved() = runBlocking<Unit> {
        val server = fakeServer()
        val a = scopedDevice(server)
        try {
            a.service.forgetRepositories(listOf(scoped), scoped)
            Thread.sleep(5)
            server.putRecord("alice", SyncKinds.REPOSITORY, "$scoped/index.json", fields("$scoped/index.json"), clock = "${now() + 5_000}:0:other")
            a.syncTwice()
            assertTrue(server.accountRecords("alice").getValue(SyncKinds.REPOSITORY to "$scoped/index.json").isLive, "a newer add stands")
            assertTrue(a.store.repoIntent("$scoped/index.json")?.want != RepoWant.Forget, "and no removal is wished for it")
        } finally {
            a.close()
        }
    }

    @Test
    fun addingTheRepositoryBackHereEndsTheRemovalOfEverySpelling() = runBlocking<Unit> {
        val server = fakeServer()
        val a = scopedDevice(server)
        try {
            a.service.forgetRepositories(listOf(scoped), scoped)
            assertTrue(a.store.forgetScopes().isNotEmpty())
            a.repository.deleteExtensionRepository(scoped)
            a.repository.upsertExtensionRepository(ExtensionRepo(baseUrl = scoped, name = "Scope", signingKeyFingerprint = "ab12"))
            assertTrue(a.store.forgetScopes().isEmpty(), "the user's newer wish ended it")
        } finally {
            a.close()
        }
    }

    // ---- the NAT64 answer ---------------------------------------------------------------------------------------------------

    @Test
    fun aNat64AnswerIsJudgedByTheAddressInIt() {
        assertEquals("93.184.216.34", nat64EmbeddedIpv4("64:ff9b::5db8:d822"))
        assertEquals("10.0.0.1", nat64EmbeddedIpv4("64:ff9b::a00:1"))
        assertNull(nat64EmbeddedIpv4("2001:db8::1"))
    }

    @Test
    fun aNameAnsweredByANat64AddressOfAPublicHostMayGoUp() = runBlocking<Unit> {
        val server = fakeServer()
        val a = TestDevice(server, "A", initial = AppSnapshot(extensionRepositories = listOf(ExtensionRepo(baseUrl = urlOf("nat.example.org"), name = "Nat", signingKeyFingerprint = "ab12"))))
        try {
            a.signIn(register = true)
            a.answers(mapOf("nat.example.org" to listOf("64:ff9b::5db8:d822")))
            a.syncTwice()
            assertEquals(1, server.accountRecords("alice").count { it.key.first == SyncKinds.REPOSITORY && it.value.isLive })
        } finally {
            a.close()
        }
    }
}
