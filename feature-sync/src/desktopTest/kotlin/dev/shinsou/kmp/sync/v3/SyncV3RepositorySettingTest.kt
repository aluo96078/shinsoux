package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.data.AppSnapshot
import dev.shinsou.kmp.domain.model.AppSettings
import dev.shinsou.kmp.domain.model.ExtensionRepo
import dev.shinsou.kmp.domain.model.Manga
import dev.shinsou.kmp.domain.model.ReadingMode
import dev.shinsou.kmp.domain.model.ThemeMode
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SyncV3RepositorySettingTest {
    private val repoUrl = "https://plugins.example.org/repo"
    private val repo = ExtensionRepo(baseUrl = repoUrl, name = "Example", signingKeyFingerprint = "ab12")

    private var tick = 0
    private val env = object : SyncDiffEnv {
        override fun nextClock(): String = "${1000 + tick++}:0:dev"
        override fun tombstoneWork(manga: Manga) = null
        override fun categoryUuid(localId: Long): String? = null
        override fun forgetCategory(localId: Long) = Unit
    }

    private fun fields(entries: List<DirtyEntry>) =
        entries.map { "${it.kind}/${it.ref}/${it.field}${it.aux?.let { a -> "=$a" } ?: ""}" }.sorted()

    @Test
    fun everyPortablePathNamesARealSettingsField() {
        val encoded = PortableSettings.encode(AppSettings())
        PortableSettings.paths.forEach { path ->
            assertTrue(Regex("^[a-z][a-zA-Z0-9.]{0,127}$").matches(path), "$path is a valid record key")
            // A nullable field encodes as JSON null, which is still a present key.
            val section = encoded.getValue(path.substringBefore('.')) as JsonObject
            assertTrue(path.substringAfter('.') in section, "$path exists in AppSettings")
        }
        assertEquals(PortableSettings.paths.size, PortableSettings.paths.toSet().size)
        // Device-local settings are not on the list.
        listOf("sync", "security", "downloads", "advanced").forEach { section ->
            assertTrue(PortableSettings.paths.none { it.startsWith("$section.") })
        }
        assertFalse(PortableSettings.isPortable("library.portraitColumns"))
    }

    @Test
    fun diffMarksRepositoryListAndPortableSettingsOnly() {
        val base = AppSnapshot()
        val added = base.copy(extensionRepositories = listOf(repo))
        assertEquals(
            listOf(
                "repository/r:$repoUrl/name",
                "repository/r:$repoUrl/trustedPublishers",
                "repository/r:$repoUrl/url",
                "repository/r:$repoUrl/~deleted=false",
            ),
            fields(SyncDiff.diff(base, added, env)),
        )
        val renamed = added.copy(extensionRepositories = listOf(repo.copy(name = "Renamed", website = "https://example.org")))
        assertEquals(listOf("repository/r:$repoUrl/name"), fields(SyncDiff.diff(added, renamed, env)))
        assertTrue(
            SyncDiff.diff(added, base, env).isEmpty(),
            "removing a repository here is local: the account keeps suggesting it",
        )
        val readded = SyncDiff.diff(base, added, env)
        assertTrue("repository/r:$repoUrl/~deleted=false" in fields(readded), "re-adding revives a removed account record")

        val settings = base.settings
        val portable = base.copy(
            settings = settings.copy(
                reader = settings.reader.copy(readingMode = ReadingMode.WEBTOON, keepScreenOn = false),
                appearance = settings.appearance.copy(theme = ThemeMode.DARK),
            ),
        )
        assertEquals(
            listOf("setting/s:appearance.theme/value", "setting/s:reader.readingMode/value"),
            fields(SyncDiff.diff(base, portable, env)),
        )
        val deviceLocal = base.copy(
            settings = settings.copy(
                library = settings.library.copy(portraitColumns = 4),
                downloads = settings.downloads.copy(parallelDownloads = 2),
            ),
        )
        assertTrue(SyncDiff.diff(base, deviceLocal, env).isEmpty(), "device-local settings never leave the device")
    }

    @Test
    fun firstSignInSendsRepositoriesAndOnlyCustomisedSettings() {
        val snapshot = AppSnapshot(
            extensionRepositories = listOf(repo),
            settings = AppSettings().let { it.copy(appearance = it.appearance.copy(amoledDark = true)) },
        )
        val entries = SyncDiff.markAll(snapshot) { millis -> "$millis:0:dev" }
            .filter { it.kind == SyncKinds.REPOSITORY || it.kind == SyncKinds.SETTING }
        assertEquals(
            listOf(
                "repository/r:$repoUrl/name",
                "repository/r:$repoUrl/trustedPublishers",
                "repository/r:$repoUrl/url",
                "setting/s:appearance.amoledDark/value",
            ),
            fields(entries),
        )
        assertTrue(entries.all { it.clock == "0:0:dev" }, "a value already on the server wins")
    }

    private fun TestDevice.suggested() = service.accountRepositories.value.map { it.url }

    @Test
    fun anAddedRepositoryIsOnlySuggestedToOtherDevices() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = TestDevice(server, "A")
        val b = TestDevice(server, "B")
        try {
            a.signIn(register = true)
            b.signIn()
            a.repository.upsertExtensionRepository(repo)
            assertTrue(a.sync())

            val record = server.accountRecords("alice").getValue(SyncKinds.REPOSITORY to repoUrl)
            assertEquals(JsonPrimitive(repoUrl), record.fields.getValue("url").value)
            assertEquals(JsonPrimitive("Example"), record.fields.getValue("name").value)
            assertEquals(JsonArray(listOf(JsonPrimitive("ab12"))), record.fields.getValue("trustedPublishers").value)

            assertTrue(b.sync())
            assertTrue(b.repository.currentSnapshot.extensionRepositories.isEmpty(), "never added without the user")
            assertEquals(listOf(repoUrl), b.suggested())
            val suggestion = b.service.accountRepositories.value.single()
            assertEquals(AccountRepositoryExpectation("Example", "ab12"), AccountRepositoryExpectation(suggestion.name, suggestion.signingKeyFingerprint))
            assertEquals(0, b.store.dirtyRefCount(), "an applied record is not an edit")
        } finally {
            a.close(); b.close()
        }
    }

    private data class AccountRepositoryExpectation(val name: String, val fingerprint: String)

    @Test
    fun removingARepositoryHereLeavesTheAccountAndOtherDevicesAlone() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = TestDevice(server, "A")
        val b = TestDevice(server, "B")
        try {
            a.signIn(register = true)
            b.signIn()
            a.repository.upsertExtensionRepository(repo)
            assertTrue(a.sync())
            b.repository.upsertExtensionRepository(repo)
            assertTrue(b.sync())

            a.repository.deleteExtensionRepository(repoUrl)
            assertTrue(a.sync())
            assertTrue(server.accountRecords("alice").getValue(SyncKinds.REPOSITORY to repoUrl).isLive)
            assertTrue(b.sync())
            assertEquals(listOf(repo), b.repository.currentSnapshot.extensionRepositories)
            assertEquals(listOf(repoUrl), a.suggested(), "the account still knows it")

            // Adding it again later is fine and stays quiet.
            a.repository.upsertExtensionRepository(repo)
            assertTrue(a.sync())
            assertTrue(server.accountRecords("alice").getValue(SyncKinds.REPOSITORY to repoUrl).isLive)
        } finally {
            a.close(); b.close()
        }
    }

    @Test
    fun forgettingARepositoryStopsSuggestingItButKeepsItWhereItWasAdded() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = TestDevice(server, "A")
        val b = TestDevice(server, "B")
        val c = TestDevice(server, "C")
        try {
            a.signIn(register = true)
            b.signIn()
            c.signIn()
            a.repository.upsertExtensionRepository(repo)
            assertTrue(a.sync())
            b.repository.upsertExtensionRepository(repo)
            assertTrue(b.sync())
            assertTrue(c.sync())
            assertEquals(listOf(repoUrl), c.suggested())

            a.repository.deleteExtensionRepository(repoUrl)
            a.service.forgetRepository(repoUrl)
            assertTrue(a.sync())
            assertFalse(server.accountRecords("alice").getValue(SyncKinds.REPOSITORY to repoUrl).isLive)

            assertTrue(b.sync())
            assertTrue(c.sync())
            assertTrue(c.suggested().isEmpty())
            assertTrue(b.suggested().isEmpty())
            assertEquals(listOf(repo), b.repository.currentSnapshot.extensionRepositories, "already added: kept")
            assertTrue(c.repository.currentSnapshot.extensionRepositories.isEmpty())

            // Adding it again brings the account record back.
            c.repository.upsertExtensionRepository(repo)
            assertTrue(c.sync())
            assertTrue(server.accountRecords("alice").getValue(SyncKinds.REPOSITORY to repoUrl).isLive)
            assertTrue(a.sync())
            assertEquals(listOf(repoUrl), a.suggested())
        } finally {
            a.close(); b.close(); c.close()
        }
    }

    @Test
    fun addingARepositoryBackBeforeTheRemovalWasSentKeepsItOnTheAccount() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = TestDevice(server, "A")
        val b = TestDevice(server, "B")
        try {
            a.signIn(register = true)
            b.signIn()
            a.repository.upsertExtensionRepository(repo)
            assertTrue(a.sync())

            // Removed from the account, then added again, with no sync in between.
            a.repository.deleteExtensionRepository(repoUrl)
            a.service.forgetRepository(repoUrl)
            a.repository.upsertExtensionRepository(repo)
            assertTrue(a.sync())

            assertTrue(server.accountRecords("alice").getValue(SyncKinds.REPOSITORY to repoUrl).isLive)
            assertTrue(b.sync())
            assertEquals(listOf(repoUrl), b.suggested())
        } finally {
            a.close(); b.close()
        }
    }

    @Test
    fun aRemoteTombstoneAndA410ResyncNeverRemoveALocalRepository() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = TestDevice(server, "A")
        val b = TestDevice(server, "B")
        try {
            a.signIn(register = true)
            b.signIn()
            a.repository.upsertExtensionRepository(repo)
            assertTrue(a.sync())
            b.repository.upsertExtensionRepository(repo)
            assertTrue(b.sync())

            server.deleteRecord("alice", SyncKinds.REPOSITORY, repoUrl, "${System.currentTimeMillis() + 1000}:0:other")
            assertTrue(b.sync())
            assertEquals(listOf(repo), b.repository.currentSnapshot.extensionRepositories)
            assertTrue(b.suggested().isEmpty())

            // The tombstone is purged and the floor moves past B's cursor: B resyncs from zero.
            a.repository.updateSettings { it.copy(reader = it.reader.copy(readingMode = ReadingMode.WEBTOON)) }
            assertTrue(a.sync())
            server.purgeRecord("alice", SyncKinds.REPOSITORY, repoUrl)
            server.raiseFloor("alice")
            assertTrue(b.sync())
            assertTrue(server.goneCount > 0, "the server answered 410")
            assertEquals(listOf(repo), b.repository.currentSnapshot.extensionRepositories)
        } finally {
            a.close(); b.close()
        }
    }

    @Test
    fun aRemoteRenameAndKeyChangeUpdateOnlyARepositoryThisDeviceHas() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = TestDevice(server, "A")
        val b = TestDevice(server, "B")
        try {
            a.signIn(register = true)
            b.signIn()
            a.repository.upsertExtensionRepository(repo)
            assertTrue(a.sync())
            b.repository.upsertExtensionRepository(repo)
            assertTrue(b.sync())

            a.repository.upsertExtensionRepository(repo.copy(name = "Renamed", signingKeyFingerprint = "cd34"))
            assertTrue(a.sync())
            assertTrue(b.sync())
            val onB = b.repository.currentSnapshot.extensionRepositories.single()
            assertEquals("Renamed", onB.name)
            assertEquals("cd34", onB.signingKeyFingerprint)

            val c = TestDevice(server, "C")
            try {
                c.signIn()
                assertTrue(c.sync())
                assertTrue(c.repository.currentSnapshot.extensionRepositories.isEmpty())
                assertEquals("Renamed", c.service.accountRepositories.value.single().name)
            } finally {
                c.close()
            }
        } finally {
            a.close(); b.close()
        }
    }

    @Test
    fun reseedingRevivesARepositoryOlderVersionsRemovedFromTheAccount() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = TestDevice(server, "A", initial = AppSnapshot(extensionRepositories = listOf(repo)))
        try {
            a.signIn(register = true)
            assertTrue(a.sync())
            // As the old behaviour left it: the account holds a newer tombstone, and one more
            // removal is still queued locally.
            Thread.sleep(5)
            server.deleteRecord("alice", SyncKinds.REPOSITORY, repoUrl, "${System.currentTimeMillis()}:0:other")
            assertFalse(server.accountRecords("alice").getValue(SyncKinds.REPOSITORY to repoUrl).isLive)
            Thread.sleep(5)
            a.store.mark(
                listOf(DirtyEntry(SyncKinds.REPOSITORY, repositoryRef("https://gone.example.org/r"), DirtyEntry.DELETED_FIELD, "1:0:x", "true", "https://gone.example.org/r")),
            )
            a.store.setMeta(SyncV3Service.META_SEEDED_KINDS, "2")

            assertTrue(a.sync())
            assertTrue(server.accountRecords("alice").getValue(SyncKinds.REPOSITORY to repoUrl).isLive, "the repository still on this device is back")
            assertNull(server.accountRecords("alice")[SyncKinds.REPOSITORY to "https://gone.example.org/r"])
            assertEquals(listOf(repo), a.repository.currentSnapshot.extensionRepositories)
            assertEquals(SyncV3Service.SEEDED_KINDS_VERSION, a.store.meta(SyncV3Service.META_SEEDED_KINDS))
        } finally {
            a.close()
        }
    }

    @Test
    fun aPlainHttpRepositoryNeverGoesToTheAccount() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val local = ExtensionRepo(baseUrl = "http://192.168.1.5:8080/repo", name = "Dev")
        val a = TestDevice(server, "A", initial = AppSnapshot(extensionRepositories = listOf(local, repo)))
        try {
            a.signIn(register = true)
            assertTrue(a.sync())
            val records = server.accountRecords("alice").keys.filter { it.first == SyncKinds.REPOSITORY }.map { it.second }
            assertEquals(listOf(repoUrl), records, "only the https one went up")
            a.repository.upsertExtensionRepository(ExtensionRepo(baseUrl = "http://localhost:9000", name = "Local"))
            assertTrue(a.sync())
            assertEquals(1, server.accountRecords("alice").keys.count { it.first == SyncKinds.REPOSITORY })
            assertEquals(0, a.store.dirtyRefCount(), "nothing stays queued for the local ones")
        } finally {
            a.close()
        }
    }

    @Test
    fun anHttpsRepositoryGoesUpOnlyOnceItsPublisherIsPinned() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val pinned = HashSet<String>()
        val unsigned = "https://unsigned.example.org/repo"
        val a = TestDevice(
            server, "A",
            initial = AppSnapshot(extensionRepositories = listOf(repo, ExtensionRepo(baseUrl = unsigned, name = "Unsigned"))),
            repositorySyncable = { it in pinned },
        )
        try {
            a.signIn(register = true)
            assertTrue(a.sync())
            assertTrue(server.accountRecords("alice").keys.none { it.first == SyncKinds.REPOSITORY }, "nothing is pinned yet")

            pinned += repoUrl // the user finishes signing it
            assertTrue(a.sync())
            val records = server.accountRecords("alice").keys.filter { it.first == SyncKinds.REPOSITORY }.map { it.second }
            assertEquals(listOf(repoUrl), records, "pinned: uploaded, even though it was added earlier; unsigned: still local")
            assertEquals(JsonPrimitive("Example"), server.accountRecords("alice").getValue(SyncKinds.REPOSITORY to repoUrl).fields.getValue("name").value)
        } finally {
            a.close()
        }
    }

    @Test
    fun anUnsignedRepositoryAddedLaterIsNotUploadedEither() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = TestDevice(server, "A", repositorySyncable = { it == repoUrl })
        try {
            a.signIn(register = true)
            assertTrue(a.sync())
            a.repository.upsertExtensionRepository(ExtensionRepo(baseUrl = "https://dev.example.org/repo", name = "Dev"))
            a.repository.upsertExtensionRepository(repo)
            assertTrue(a.sync())
            assertEquals(
                listOf(repoUrl),
                server.accountRecords("alice").keys.filter { it.first == SyncKinds.REPOSITORY }.map { it.second },
            )
        } finally {
            a.close()
        }
    }

    @Test
    fun anHttpRepositoryTheAccountHoldsIsNotSuggested() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = TestDevice(server, "A")
        val b = TestDevice(server, "B")
        try {
            a.signIn(register = true)
            b.signIn()
            val fields = mapOf("url" to JsonPrimitive("http://10.0.0.2/repo"), "name" to JsonPrimitive("Old"), "trustedPublishers" to JsonArray(emptyList()))
            server.putRecord("alice", SyncKinds.REPOSITORY, "http://10.0.0.2/repo", fields)
            val https = mapOf("url" to JsonPrimitive(repoUrl), "name" to JsonPrimitive("Example"), "trustedPublishers" to JsonArray(emptyList()))
            server.putRecord("alice", SyncKinds.REPOSITORY, repoUrl, https)
            assertTrue(b.sync())
            assertEquals(listOf(repoUrl), b.suggested(), "the http one is not offered")
        } finally {
            a.close(); b.close()
        }
    }

    @Test
    fun aRepositoryAnEarlierVersionUploadedStaysOnTheAccountWhenItIsNoLongerSynced() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = TestDevice(server, "A", initial = AppSnapshot(extensionRepositories = listOf(repo)), repositorySyncable = { false })
        try {
            a.signIn(register = true)
            val fields = mapOf("url" to JsonPrimitive(repoUrl), "name" to JsonPrimitive("Example"), "trustedPublishers" to JsonArray(emptyList()))
            server.putRecord("alice", SyncKinds.REPOSITORY, repoUrl, fields)
            assertTrue(a.sync())
            assertTrue(server.accountRecords("alice").getValue(SyncKinds.REPOSITORY to repoUrl).isLive, "no tombstone is written")
        } finally {
            a.close()
        }
    }

    @Test
    fun anEditMadeWhileTheCheckFailsGoesUpOnceItSucceeds() = runBlocking<Unit> {
        val server = FakeSyncServer()
        var failing = false
        val a = TestDevice(
            server, "A",
            initial = AppSnapshot(extensionRepositories = listOf(repo)),
            repositorySyncable = { if (failing) error("trust state unavailable") else true },
        )
        try {
            a.signIn(register = true)
            assertTrue(a.sync())
            failing = true
            a.repository.upsertExtensionRepository(repo.copy(name = "Renamed"))
            assertTrue(a.sync())
            val record = { server.accountRecords("alice").getValue(SyncKinds.REPOSITORY to repoUrl) }
            assertEquals(JsonPrimitive("Example"), record().fields.getValue("name").value, "undecided: nothing went up")
            assertTrue(a.store.dirtyRefCount() > 0, "the edit waits instead of being dropped")
            failing = false
            assertTrue(a.sync())
            assertEquals(JsonPrimitive("Renamed"), record().fields.getValue("name").value)
        } finally {
            a.close()
        }
    }

    @Test
    fun aRepositoryPinnedWithANewFingerprintGoesUpWithAllItsFields() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val pinned = HashSet<String>()
        val a = TestDevice(
            server, "A",
            initial = AppSnapshot(extensionRepositories = listOf(repo.copy(signingKeyFingerprint = ""))),
            repositorySyncable = { it in pinned },
        )
        try {
            a.signIn(register = true)
            assertTrue(a.sync())
            // Pinning the publisher stores its fingerprint: only that field is marked.
            a.repository.upsertExtensionRepository(repo)
            pinned += repoUrl
            assertTrue(a.sync())
            val fields = server.accountRecords("alice").getValue(SyncKinds.REPOSITORY to repoUrl).fields
            assertEquals(JsonPrimitive(repoUrl), fields.getValue("url").value)
            assertEquals(JsonPrimitive("Example"), fields.getValue("name").value)
            assertEquals(JsonArray(listOf(JsonPrimitive("ab12"))), fields.getValue("trustedPublishers").value)
        } finally {
            a.close()
        }
    }

    @Test
    fun aRecordAnEarlierVersionQueuedForALocalRepositoryIsNotPushed() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val local = "http://10.0.0.2/repo"
        val a = TestDevice(server, "A", initial = AppSnapshot(extensionRepositories = listOf(ExtensionRepo(baseUrl = local, name = "Dev"))))
        try {
            a.signIn(register = true)
            a.store.saveRecord(queued(local, "Dev"))
            assertTrue(a.sync())
            assertTrue(server.accountRecords("alice").keys.none { it.first == SyncKinds.REPOSITORY })
            assertNull(a.store.loadRecord(SyncKinds.REPOSITORY, local), "never on the account: dropped")
        } finally {
            a.close()
        }
    }

    /** [url] is a removal the account does not hold: remembered here, nothing to send. */
    private fun assertRemovedHereOnly(device: TestDevice, url: String) {
        val record = device.store.loadRecord(SyncKinds.REPOSITORY, url) ?: return
        assertEquals(0L, record.seq, "not the account's")
        assertFalse(record.state.isLive)
        assertFalse(record.state.hasDirty(), "nothing to send")
    }

    private fun queued(url: String, name: String, seq: Long = 0) = StoredRecord(
        SyncKinds.REPOSITORY,
        url,
        seq = seq,
        state = LwwMerge.LocalState(
            mapOf(
                "url" to LwwMerge.LocalField(JsonPrimitive(url), "5:0:x", dirty = true),
                "name" to LwwMerge.LocalField(JsonPrimitive(name), "5:0:x", dirty = true),
            ),
        ),
    )

    @Test
    fun aQueuedUnsignedRecordIsHeldBackWhileTheCheckFails() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val unsigned = "https://unsigned.example.org/repo"
        var failing = true
        val a = TestDevice(
            server, "A",
            initial = AppSnapshot(extensionRepositories = listOf(ExtensionRepo(baseUrl = unsigned, name = "Unsigned"))),
            repositorySyncable = { if (failing) error("trust state unavailable") else false },
        )
        try {
            a.signIn(register = true)
            a.store.saveRecord(queued(unsigned, "Unsigned"))
            assertTrue(a.sync())
            assertTrue(server.accountRecords("alice").keys.none { it.first == SyncKinds.REPOSITORY }, "undecided: held back")
            assertNotNull(a.store.loadRecord(SyncKinds.REPOSITORY, unsigned), "kept for a cycle that decides")
            failing = false
            assertTrue(a.sync())
            assertTrue(server.accountRecords("alice").keys.none { it.first == SyncKinds.REPOSITORY })
            assertNull(a.store.loadRecord(SyncKinds.REPOSITORY, unsigned), "refused: dropped")
        } finally {
            a.close()
        }
    }

    @Test
    fun aQueuedRecordOfARepositoryRemovedFromThisDeviceIsNotPushed() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val unsigned = "https://unsigned.example.org/repo"
        val a = TestDevice(server, "A", repositorySyncable = { false })
        try {
            a.signIn(register = true)
            a.store.saveRecord(queued(unsigned, "Unsigned"))
            assertTrue(a.sync())
            assertTrue(server.accountRecords("alice").keys.none { it.first == SyncKinds.REPOSITORY })
        } finally {
            a.close()
        }
    }

    @Test
    fun anExcludedRepositoryOnTheAccountSendsItsRemovalButNotItsEdits() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val local = "http://10.0.0.2/repo"
        val a = TestDevice(server, "A", initial = AppSnapshot(extensionRepositories = listOf(ExtensionRepo(baseUrl = local, name = "Dev"))))
        try {
            a.signIn(register = true)
            val fields = mapOf("url" to JsonPrimitive(local), "name" to JsonPrimitive("Old"), "trustedPublishers" to JsonArray(emptyList()))
            server.putRecord("alice", SyncKinds.REPOSITORY, local, fields)
            assertTrue(a.sync())
            a.repository.upsertExtensionRepository(ExtensionRepo(baseUrl = local, name = "Renamed"))
            assertTrue(a.sync())
            val record = { server.accountRecords("alice").getValue(SyncKinds.REPOSITORY to local) }
            assertEquals(JsonPrimitive("Old"), record().fields.getValue("name").value, "the local edit stays local")
            a.repository.deleteExtensionRepository(local)
            a.service.forgetRepository(local)
            assertTrue(a.sync())
            assertFalse(record().isLive, "the removal from the account still goes out")
        } finally {
            a.close()
        }
    }

    @Test
    fun aRemovalOfALocalRepositoryTheAccountNeverHeldIsNotSent() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val local = "http://192.168.1.5:8080/repo"
        val a = TestDevice(server, "A", initial = AppSnapshot(extensionRepositories = listOf(ExtensionRepo(baseUrl = local, name = "Dev"))))
        try {
            a.signIn(register = true)
            a.store.saveRecord(queued(local, "Dev")) // queued by an earlier version, never uploaded
            a.repository.deleteExtensionRepository(local)
            a.service.forgetRepository(local)
            assertTrue(a.sync())
            assertTrue(server.accountRecords("alice").keys.none { it.first == SyncKinds.REPOSITORY }, "not even as a tombstone")
            assertRemovedHereOnly(a, local)
        } finally {
            a.close()
        }
    }

    @Test
    fun anExcludedRecordWithQueuedEditsTakesBackWhatTheAccountHolds() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val local = "http://10.0.0.2/repo"
        val a = TestDevice(server, "A", initial = AppSnapshot(extensionRepositories = listOf(ExtensionRepo(baseUrl = local, name = "Dev"))))
        try {
            a.signIn(register = true)
            val fields = mapOf("url" to JsonPrimitive(local), "name" to JsonPrimitive("Old"), "trustedPublishers" to JsonArray(emptyList()))
            server.putRecord("alice", SyncKinds.REPOSITORY, local, fields)
            assertTrue(a.sync())
            // An earlier version queued a rename and a re-add; another device has since removed it.
            val pulled = assertNotNull(a.store.loadRecord(SyncKinds.REPOSITORY, local))
            a.store.saveRecord(
                pulled.copy(
                    state = pulled.state.copy(
                        fields = pulled.state.fields + ("name" to LwwMerge.LocalField(JsonPrimitive("Renamed"), "9:0:x", dirty = true)),
                        deleted = LwwMerge.LocalDeleted(false, "9:0:x", dirty = true),
                    ),
                ),
            )
            server.deleteRecord("alice", SyncKinds.REPOSITORY, local, "3:0:other")
            assertTrue(a.sync())
            assertFalse(server.accountRecords("alice").getValue(SyncKinds.REPOSITORY to local).isLive, "the re-add did not go up")
            val record = assertNotNull(a.store.loadRecord(SyncKinds.REPOSITORY, local))
            assertFalse(record.state.isLive, "the account's removal is what this device holds now")
            assertFalse(record.state.hasDirty())
        } finally {
            a.close()
        }
    }

    @Test
    fun aRemovalOfALocalRepositoryTheServerPurgedIsNotSentBackAfterAResync() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val local = "http://10.0.0.2/repo"
        val a = TestDevice(server, "A", initial = AppSnapshot(extensionRepositories = listOf(ExtensionRepo(baseUrl = local, name = "Dev"))))
        try {
            a.signIn(register = true)
            val fields = mapOf("url" to JsonPrimitive(local), "name" to JsonPrimitive("Old"), "trustedPublishers" to JsonArray(emptyList()))
            server.putRecord("alice", SyncKinds.REPOSITORY, local, fields)
            assertTrue(a.sync())
            server.purgeBehindFloor("alice", SyncKinds.REPOSITORY, local) // the next incremental pull answers 410
            a.repository.deleteExtensionRepository(local)
            a.service.forgetRepository(local)
            assertTrue(a.sync())
            assertFalse(SyncKinds.REPOSITORY to local in server.accountRecords("alice"), "the purged URL does not come back")
            assertRemovedHereOnly(a, local)
            assertTrue(server.goneCount > 0, "went through the resync")
        } finally {
            a.close()
        }
    }

    @Test
    fun aFailedPullAfterDroppingEditsIsRetriedNextCycle() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val local = "http://10.0.0.2/repo"
        val a = TestDevice(server, "A", initial = AppSnapshot(extensionRepositories = listOf(ExtensionRepo(baseUrl = local, name = "Dev"))))
        try {
            a.signIn(register = true)
            val fields = mapOf("url" to JsonPrimitive(local), "name" to JsonPrimitive("Old"), "trustedPublishers" to JsonArray(emptyList()))
            server.putRecord("alice", SyncKinds.REPOSITORY, local, fields)
            assertTrue(a.sync())
            val pulled = assertNotNull(a.store.loadRecord(SyncKinds.REPOSITORY, local))
            a.store.saveRecord(
                pulled.copy(
                    state = pulled.state.copy(
                        fields = pulled.state.fields + ("name" to LwwMerge.LocalField(JsonPrimitive("Renamed"), "9:0:x", dirty = true)),
                        deleted = LwwMerge.LocalDeleted(false, "9:0:x", dirty = true),
                    ),
                ),
            )
            server.deleteRecord("alice", SyncKinds.REPOSITORY, local, "3:0:other")
            server.failNextFullPullWith = 503
            assertFalse(a.sync(), "the pull that takes back the account's state failed")
            assertTrue(a.sync())
            val record = assertNotNull(a.store.loadRecord(SyncKinds.REPOSITORY, local))
            assertFalse(record.state.isLive, "retried: the account's removal is what this device holds")
            val pulls = server.fullPulls
            assertTrue(a.sync())
            assertEquals(pulls, server.fullPulls, "and not pulled from the start again once done")
        } finally {
            a.close()
        }
    }

    @Test
    fun aRemovalIsConfirmedWithASinglePullFromTheStart() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val local = "http://10.0.0.2/repo"
        val a = TestDevice(server, "A", initial = AppSnapshot(extensionRepositories = listOf(ExtensionRepo(baseUrl = local, name = "Dev"))))
        try {
            a.signIn(register = true)
            val fields = mapOf("url" to JsonPrimitive(local), "name" to JsonPrimitive("Old"), "trustedPublishers" to JsonArray(emptyList()))
            server.putRecord("alice", SyncKinds.REPOSITORY, local, fields)
            assertTrue(a.sync())
            val pulls = server.fullPulls
            a.repository.deleteExtensionRepository(local)
            a.service.forgetRepository(local)
            assertTrue(a.sync())
            assertFalse(server.accountRecords("alice").getValue(SyncKinds.REPOSITORY to local).isLive)
            assertEquals(pulls + 1, server.fullPulls, "one pull confirms the account still holds it")
            assertTrue(a.sync())
            assertEquals(pulls + 1, server.fullPulls, "and nothing is pulled again once it went out")
        } finally {
            a.close()
        }
    }

    @Test
    fun aRecordPurgedWhileRepositoriesWereOffIsNotSentBackAsARemoval() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val local = "http://10.0.0.2/repo"
        val a = TestDevice(server, "A", initial = AppSnapshot(extensionRepositories = listOf(ExtensionRepo(baseUrl = local, name = "Dev"))))
        suspend fun repositories(on: Boolean) = a.repository.updateSettings {
            it.copy(sync = it.sync.copy(kinds = it.sync.kinds.copy(repositories = on)))
        }
        try {
            a.signIn(register = true)
            val fields = mapOf("url" to JsonPrimitive(local), "name" to JsonPrimitive("Old"), "trustedPublishers" to JsonArray(emptyList()))
            server.putRecord("alice", SyncKinds.REPOSITORY, local, fields)
            assertTrue(a.sync())
            repositories(on = false)
            server.purgeBehindFloor("alice", SyncKinds.REPOSITORY, local)
            assertTrue(a.sync())
            assertTrue(server.goneCount > 0, "went through the resync while repositories were off")
            repositories(on = true)
            a.repository.deleteExtensionRepository(local)
            a.service.forgetRepository(local)
            assertTrue(a.sync())
            assertFalse(SyncKinds.REPOSITORY to local in server.accountRecords("alice"), "the purged URL does not come back")
        } finally {
            a.close()
        }
    }

    @Test
    fun aRecordTheServerPurgedWithoutA410IsForgottenByTheRepairPull() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val local = "http://10.0.0.2/repo"
        val a = TestDevice(server, "A", initial = AppSnapshot(extensionRepositories = listOf(ExtensionRepo(baseUrl = local, name = "Dev"))))
        try {
            a.signIn(register = true)
            val fields = mapOf("url" to JsonPrimitive(local), "name" to JsonPrimitive("Old"), "trustedPublishers" to JsonArray(emptyList()))
            server.putRecord("alice", SyncKinds.REPOSITORY, local, fields)
            assertTrue(a.sync())
            val pulled = assertNotNull(a.store.loadRecord(SyncKinds.REPOSITORY, local))
            a.store.saveRecord(
                pulled.copy(
                    state = pulled.state.copy(
                        fields = pulled.state.fields + ("name" to LwwMerge.LocalField(JsonPrimitive("Renamed"), "9:0:x", dirty = true)),
                    ),
                ),
            )
            // Purged behind this device's cursor: the next incremental pull answers 200, not 410.
            server.purgeRecord("alice", SyncKinds.REPOSITORY, local)
            assertTrue(a.sync())
            assertEquals(0, server.goneCount)
            assertNull(a.store.loadRecord(SyncKinds.REPOSITORY, local), "no ghost of what the account dropped")
            a.repository.deleteExtensionRepository(local)
            a.service.forgetRepository(local)
            assertTrue(a.sync())
            assertFalse(SyncKinds.REPOSITORY to local in server.accountRecords("alice"), "its URL does not go up as a removal")
        } finally {
            a.close()
        }
    }

    @Test
    fun removingALocalRepositoryTheAccountAlreadyRemovedSendsNothing() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val local = "http://10.0.0.2/repo"
        val a = TestDevice(server, "A", initial = AppSnapshot(extensionRepositories = listOf(ExtensionRepo(baseUrl = local, name = "Dev"))))
        try {
            a.signIn(register = true)
            val fields = mapOf("url" to JsonPrimitive(local), "name" to JsonPrimitive("Old"), "trustedPublishers" to JsonArray(emptyList()))
            server.putRecord("alice", SyncKinds.REPOSITORY, local, fields)
            assertTrue(a.sync())
            server.deleteRecord("alice", SyncKinds.REPOSITORY, local, "3:0:other") // another device removed it
            assertTrue(a.sync())
            assertFalse(assertNotNull(a.store.loadRecord(SyncKinds.REPOSITORY, local)).state.isLive)
            server.purgeRecord("alice", SyncKinds.REPOSITORY, local) // tombstone cleanup, behind the cursor
            val pushes = server.pushCount
            a.repository.deleteExtensionRepository(local)
            a.service.forgetRepository(local)
            assertTrue(a.sync())
            assertFalse(SyncKinds.REPOSITORY to local in server.accountRecords("alice"), "its URL does not go up again")
            assertEquals(pushes, server.pushCount, "nothing to send")
        } finally {
            a.close()
        }
    }

    @Test
    fun aRemovalOfARepositoryTheAccountRevivedStillGoesOut() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val pinned = hashSetOf(repoUrl)
        val a = TestDevice(server, "A", initial = AppSnapshot(extensionRepositories = listOf(repo)), repositorySyncable = { it in pinned })
        try {
            a.signIn(register = true)
            assertTrue(a.sync())
            val removedAt = System.currentTimeMillis()
            server.deleteRecord("alice", SyncKinds.REPOSITORY, repoUrl, "$removedAt:0:other") // another device removed it
            assertTrue(a.sync())
            assertFalse(assertNotNull(a.store.loadRecord(SyncKinds.REPOSITORY, repoUrl)).state.isLive)
            val fields = mapOf("url" to JsonPrimitive(repoUrl), "name" to JsonPrimitive("Example"), "trustedPublishers" to JsonArray(emptyList()))
            server.putRecord("alice", SyncKinds.REPOSITORY, repoUrl, fields, clock = "${removedAt + 1}:0:other") // and added it back
            Thread.sleep(5)
            // Removed here from the device and the account before this device pulled the re-add:
            // removing releases the publisher pin first, so the repository is no longer syncable.
            pinned.clear()
            a.repository.deleteExtensionRepository(repoUrl)
            a.service.forgetRepository(repoUrl)
            assertTrue(a.sync())
            assertFalse(server.accountRecords("alice").getValue(SyncKinds.REPOSITORY to repoUrl).isLive, "the newer removal wins")
        } finally {
            a.close()
        }
    }

    @Test
    fun removingALocalRepositoryWithAQueuedReAddTheAccountPurgedSendsNothing() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val local = "http://10.0.0.2/repo"
        val a = TestDevice(server, "A", initial = AppSnapshot(extensionRepositories = listOf(ExtensionRepo(baseUrl = local, name = "Dev"))))
        try {
            a.signIn(register = true)
            val fields = mapOf("url" to JsonPrimitive(local), "name" to JsonPrimitive("Old"), "trustedPublishers" to JsonArray(emptyList()))
            server.putRecord("alice", SyncKinds.REPOSITORY, local, fields)
            assertTrue(a.sync())
            server.deleteRecord("alice", SyncKinds.REPOSITORY, local, "3:0:other") // another device removed it
            assertTrue(a.sync())
            // An earlier version queued a re-add that never went up.
            val pulled = assertNotNull(a.store.loadRecord(SyncKinds.REPOSITORY, local))
            a.store.saveRecord(
                pulled.copy(
                    state = pulled.state.copy(
                        fields = mapOf("name" to LwwMerge.LocalField(JsonPrimitive("Dev"), "9:0:x", dirty = true)),
                        deleted = LwwMerge.LocalDeleted(false, "9:0:x", dirty = true),
                    ),
                ),
            )
            server.purgeRecord("alice", SyncKinds.REPOSITORY, local) // tombstone cleanup, behind the cursor
            a.repository.deleteExtensionRepository(local)
            a.service.forgetRepository(local)
            assertTrue(a.sync())
            assertFalse(SyncKinds.REPOSITORY to local in server.accountRecords("alice"), "its URL does not go up as a removal")
            assertRemovedHereOnly(a, local)
            assertEquals(0, a.store.dirtyRefCount(), "nothing stays queued")
        } finally {
            a.close()
        }
    }

    /** [a] holds a pulled [local] record with a queued rename and re-add; the account has since removed it. */
    private suspend fun queueEditsOnARemovedRecord(server: FakeSyncServer, a: TestDevice, local: String) {
        val fields = mapOf("url" to JsonPrimitive(local), "name" to JsonPrimitive("Old"), "trustedPublishers" to JsonArray(emptyList()))
        server.putRecord("alice", SyncKinds.REPOSITORY, local, fields)
        assertTrue(a.sync())
        val pulled = assertNotNull(a.store.loadRecord(SyncKinds.REPOSITORY, local))
        a.store.saveRecord(
            pulled.copy(
                state = pulled.state.copy(
                    fields = pulled.state.fields + ("name" to LwwMerge.LocalField(JsonPrimitive("Renamed"), "9:0:x", dirty = true)),
                    deleted = LwwMerge.LocalDeleted(false, "9:0:x", dirty = true),
                ),
            ),
        )
        server.deleteRecord("alice", SyncKinds.REPOSITORY, local, "3:0:other")
    }

    @Test
    fun aResyncAfterDroppedEditsIsTheRepairPull() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val local = "http://10.0.0.2/repo"
        val a = TestDevice(server, "A", initial = AppSnapshot(extensionRepositories = listOf(ExtensionRepo(baseUrl = local, name = "Dev"))))
        try {
            a.signIn(register = true)
            val other = "http://10.0.0.3/repo"
            server.putRecord("alice", SyncKinds.REPOSITORY, other, mapOf("url" to JsonPrimitive(other)))
            queueEditsOnARemovedRecord(server, a, local)
            server.purgeBehindFloor("alice", SyncKinds.REPOSITORY, other) // the next incremental pull answers 410
            val pulls = server.fullPulls
            assertTrue(a.sync())
            assertTrue(server.goneCount > 0, "went through the resync")
            assertEquals(pulls + 1, server.fullPulls, "the resync is the pull that takes back what the account holds")
            val record = assertNotNull(a.store.loadRecord(SyncKinds.REPOSITORY, local))
            assertFalse(record.state.isLive, "the account's removal is what this device holds")
            assertFalse(record.state.hasDirty())
        } finally {
            a.close()
        }
    }

    @Test
    fun aPurgeDuringTheRepairPullBecomesAResync() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val local = "http://10.0.0.2/repo"
        val a = TestDevice(server, "A", initial = AppSnapshot(extensionRepositories = listOf(ExtensionRepo(baseUrl = local, name = "Dev"))))
        try {
            a.signIn(register = true)
            val other = "http://10.0.0.3/repo"
            server.putRecord("alice", SyncKinds.REPOSITORY, other, mapOf("url" to JsonPrimitive(other)))
            queueEditsOnARemovedRecord(server, a, local)
            server.pageLimit = 1
            server.goneOnNextFullPullPage = true
            assertTrue(a.sync(), "the repair pull's 410 is a resync, not a failed cycle")
            assertTrue(server.goneCount > 0)
            val record = assertNotNull(a.store.loadRecord(SyncKinds.REPOSITORY, local))
            assertFalse(record.state.isLive, "the account's removal is what this device holds")
            assertFalse(record.state.hasDirty())
        } finally {
            a.close()
        }
    }

    @Test
    fun aRecordTheServerLostGoesUpWithAllItsFields() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = TestDevice(server, "A", initial = AppSnapshot(extensionRepositories = listOf(repo)))
        try {
            a.signIn(register = true)
            assertTrue(a.sync())
            a.repository.upsertExtensionRepository(repo.copy(name = "Renamed"))
            server.purgeBehindFloor("alice", SyncKinds.REPOSITORY, repoUrl) // lost before the rename went up
            assertTrue(a.sync())
            assertTrue(server.goneCount > 0, "went through the resync")
            val record = server.accountRecords("alice").getValue(SyncKinds.REPOSITORY to repoUrl)
            assertTrue(record.isLive)
            assertEquals(JsonPrimitive("Renamed"), record.fields.getValue("name").value)
            assertEquals(JsonPrimitive(repoUrl), record.fields["url"]?.value, "not only the edited field: ${record.fields.keys}")
            assertEquals(JsonArray(listOf(JsonPrimitive("ab12"))), record.fields["trustedPublishers"]?.value)
        } finally {
            a.close()
        }
    }

    @Test
    fun heldBackRecordsDoNotStopTheRestOfThePush() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = TestDevice(
            server, "A",
            initial = AppSnapshot(extensionRepositories = listOf(repo)),
            repositorySyncable = { if (it == repoUrl) true else error("trust state unavailable") },
        )
        try {
            a.signIn(register = true)
            // Undecided records sorted before the one that may go up, a whole push batch of them.
            a.store.transaction {
                repeat(SyncV3Service.MAX_PUSH_RECORDS * 2 + 1) { a.store.saveRecord(queued("https://a$it.example/r", "Held $it")) }
            }
            assertTrue(a.sync())
            val records = server.accountRecords("alice").keys.filter { it.first == SyncKinds.REPOSITORY }.map { it.second }
            assertEquals(listOf(repoUrl), records, "held back: still local; the rest went up in the same cycle")
        } finally {
            a.close()
        }
    }

    @Test
    fun aRemovalBeforeThisDeviceFirstPulledTheRepositoryStillGoesOut() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = TestDevice(server, "A", initial = AppSnapshot(extensionRepositories = listOf(repo)))
        val b = TestDevice(server, "B")
        try {
            a.signIn(register = true)
            assertTrue(a.sync())
            b.signIn()
            Thread.sleep(5)
            b.service.forgetRepository(repoUrl) // removed from the account before B ever pulled it
            assertTrue(b.sync())
            assertFalse(server.accountRecords("alice").getValue(SyncKinds.REPOSITORY to repoUrl).isLive, "the removal went out")
            assertEquals(0, b.store.dirtyRefCount())
        } finally {
            a.close(); b.close()
        }
    }

    @Test
    fun aPendingRemovalIsNotSeededBack() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val pinned = HashSet<String>()
        val a = TestDevice(server, "A", initial = AppSnapshot(extensionRepositories = listOf(repo)), repositorySyncable = { it in pinned })
        try {
            a.signIn(register = true)
            assertTrue(a.sync())
            a.service.forgetRepository(repoUrl) // removed from the account while still unpinned here
            pinned += repoUrl
            assertTrue(a.sync())
            assertTrue(server.accountRecords("alice").keys.none { it.first == SyncKinds.REPOSITORY }, "nothing is seeded over the removal in the cycle that consumes it")
            assertTrue(a.sync())
            assertTrue(a.sync())
            assertTrue(server.accountRecords("alice").keys.none { it.first == SyncKinds.REPOSITORY }, "nor in the cycles after it")
            a.repository.upsertExtensionRepository(repo.copy(name = "Renamed"))
            assertTrue(a.sync())
            assertTrue(server.accountRecords("alice").keys.none { it.first == SyncKinds.REPOSITORY }, "a rename stays local")
            a.repository.deleteExtensionRepository(repoUrl)
            a.repository.upsertExtensionRepository(repo)
            assertTrue(a.sync())
            assertTrue(assertNotNull(server.accountRecords("alice")[SyncKinds.REPOSITORY to repoUrl]).isLive, "adding it again here revives it")
        } finally {
            a.close()
        }
    }

    @Test
    fun aRemovalMadeBeforeTheRepositoryWasSignedIsNotSeededBack() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val pinned = HashSet<String>()
        val a = TestDevice(server, "A", initial = AppSnapshot(extensionRepositories = listOf(repo)), repositorySyncable = { it in pinned })
        try {
            a.signIn(register = true)
            assertTrue(a.sync())
            a.service.forgetRepository(repoUrl)
            assertTrue(a.sync()) // decided while unsigned
            val other = "http://10.0.0.3/repo"
            server.putRecord("alice", SyncKinds.REPOSITORY, other, mapOf("url" to JsonPrimitive(other)))
            assertTrue(a.sync())
            server.purgeBehindFloor("alice", SyncKinds.REPOSITORY, other)
            assertTrue(a.sync())
            assertTrue(server.goneCount > 0, "a resync keeps what was removed here")
            pinned += repoUrl
            assertTrue(a.sync())
            assertTrue(a.sync())
            assertTrue(server.accountRecords("alice").keys.none { it.first == SyncKinds.REPOSITORY }, "the removal is remembered")
        } finally {
            a.close()
        }
    }

    @Test
    fun aPinReleasedDuringThePullHoldsTheEditBack() = runBlocking<Unit> {
        val server = FakeSyncServer()
        var releaseOnSecondCheck = false
        var checks = 0
        val a = TestDevice(
            server, "A",
            initial = AppSnapshot(extensionRepositories = listOf(repo)),
            repositorySyncable = { !releaseOnSecondCheck || ++checks == 1 },
        )
        try {
            a.signIn(register = true)
            assertTrue(a.sync())
            a.repository.upsertExtensionRepository(repo.copy(name = "Renamed"))
            releaseOnSecondCheck = true // pinned when the cycle starts, released before it pushes
            assertTrue(a.sync())
            assertEquals(JsonPrimitive("Example"), server.accountRecords("alice").getValue(SyncKinds.REPOSITORY to repoUrl).fields.getValue("name").value)
        } finally {
            a.close()
        }
    }

    @Test
    fun aRemovalOfARecordPurgedWithoutA410IsNotSent() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val local = "http://10.0.0.2/repo"
        val a = TestDevice(server, "A", initial = AppSnapshot(extensionRepositories = listOf(ExtensionRepo(baseUrl = local, name = "Dev"))))
        try {
            a.signIn(register = true)
            val fields = mapOf("url" to JsonPrimitive(local), "name" to JsonPrimitive("Old"), "trustedPublishers" to JsonArray(emptyList()))
            server.putRecord("alice", SyncKinds.REPOSITORY, local, fields)
            assertTrue(a.sync())
            server.purgeRecord("alice", SyncKinds.REPOSITORY, local) // behind the cursor: no 410
            a.repository.deleteExtensionRepository(local)
            a.service.forgetRepository(local)
            assertTrue(a.sync())
            assertEquals(0, server.goneCount)
            assertFalse(SyncKinds.REPOSITORY to local in server.accountRecords("alice"), "its URL does not go up as a removal")
            assertEquals(0, a.store.dirtyRefCount())
            assertRemovedHereOnly(a, local)
        } finally {
            a.close()
        }
    }

    @Test
    fun anUndecidedRemovalOfARecordPurgedWithoutA410IsNotSent() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val url = "https://unsigned.example.org/repo"
        val a = TestDevice(
            server, "A",
            initial = AppSnapshot(extensionRepositories = listOf(ExtensionRepo(baseUrl = url, name = "Unsigned"))),
            repositorySyncable = { error("trust state unavailable") },
        )
        try {
            a.signIn(register = true)
            server.putRecord("alice", SyncKinds.REPOSITORY, url, mapOf("url" to JsonPrimitive(url)))
            assertTrue(a.sync())
            // A removal an earlier cycle could not send; the account has since purged the record.
            val pulled = assertNotNull(a.store.loadRecord(SyncKinds.REPOSITORY, url))
            a.store.saveRecord(pulled.copy(state = LwwMerge.LocalState(emptyMap(), LwwMerge.LocalDeleted(true, "9:0:x", dirty = true), "9:0:x")))
            server.purgeRecord("alice", SyncKinds.REPOSITORY, url)
            assertTrue(a.sync())
            assertFalse(SyncKinds.REPOSITORY to url in server.accountRecords("alice"), "its URL does not go up as a removal")
        } finally {
            a.close()
        }
    }

    @Test
    fun aPinReleasedDuringTheConfirmingPullHoldsTheEditBack() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val local = "http://10.0.0.2/repo"
        val pinned = hashSetOf(repoUrl)
        val a = TestDevice(
            server, "A",
            initial = AppSnapshot(extensionRepositories = listOf(repo, ExtensionRepo(baseUrl = local, name = "Dev"))),
            repositorySyncable = { it in pinned },
        )
        try {
            a.signIn(register = true)
            server.putRecord("alice", SyncKinds.REPOSITORY, local, mapOf("url" to JsonPrimitive(local)))
            assertTrue(a.sync())
            a.repository.upsertExtensionRepository(repo.copy(name = "Renamed"))
            a.repository.deleteExtensionRepository(local)
            a.service.forgetRepository(local) // a removal to confirm: this cycle pulls from the start
            server.onFullPull = { pinned.clear() } // the pin is released while it pulls
            assertTrue(a.sync())
            assertEquals(JsonPrimitive("Example"), server.accountRecords("alice").getValue(SyncKinds.REPOSITORY to repoUrl).fields.getValue("name").value)
            assertFalse(server.accountRecords("alice").getValue(SyncKinds.REPOSITORY to local).isLive, "the confirmed removal went out")
        } finally {
            a.close()
        }
    }

    @Test
    fun aRepositoryAddedBackBeforeItIsSignedGoesUpOnceItIs() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val pinned = HashSet<String>()
        val a = TestDevice(server, "A", initial = AppSnapshot(extensionRepositories = listOf(repo)), repositorySyncable = { it in pinned })
        try {
            a.signIn(register = true)
            assertTrue(a.sync())
            a.service.forgetRepository(repoUrl)
            assertTrue(a.sync()) // remembered as removed here
            a.repository.deleteExtensionRepository(repoUrl)
            a.repository.upsertExtensionRepository(repo) // added back while still unsigned
            assertTrue(a.sync())
            assertTrue(server.accountRecords("alice").keys.none { it.first == SyncKinds.REPOSITORY }, "not before it is signed")
            pinned += repoUrl
            assertTrue(a.sync())
            val record = assertNotNull(server.accountRecords("alice")[SyncKinds.REPOSITORY to repoUrl], "the re-add went up once signed")
            assertTrue(record.isLive)
            assertEquals(JsonPrimitive(repoUrl), record.fields["url"]?.value)
        } finally {
            a.close()
        }
    }

    @Test
    fun removingAgainWhatWasRemovedHereSendsNothing() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val pinned = HashSet<String>()
        val a = TestDevice(server, "A", initial = AppSnapshot(extensionRepositories = listOf(repo)), repositorySyncable = { it in pinned })
        try {
            a.signIn(register = true)
            assertTrue(a.sync())
            a.service.forgetRepository(repoUrl)
            assertTrue(a.sync()) // remembered as removed here
            pinned += repoUrl
            Thread.sleep(5)
            a.service.forgetRepository(repoUrl)
            assertTrue(a.sync())
            assertTrue(server.accountRecords("alice").keys.none { it.first == SyncKinds.REPOSITORY }, "no tombstone for what the account never held")
        } finally {
            a.close()
        }
    }

    @Test
    fun aRenameMadeBeforePullingARevivalGoesUp() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = TestDevice(server, "A", initial = AppSnapshot(extensionRepositories = listOf(repo)))
        val b = TestDevice(server, "B", initial = AppSnapshot(extensionRepositories = listOf(repo)))
        try {
            a.signIn(register = true)
            b.signIn()
            assertTrue(a.sync())
            assertTrue(b.sync())
            b.service.forgetRepository(repoUrl)
            assertTrue(b.sync())
            assertTrue(a.sync())
            assertFalse(assertNotNull(a.store.loadRecord(SyncKinds.REPOSITORY, repoUrl)).state.isLive, "A holds the removal")
            Thread.sleep(5)
            b.repository.deleteExtensionRepository(repoUrl)
            b.repository.upsertExtensionRepository(repo) // B adds it back
            assertTrue(b.sync())
            Thread.sleep(5)
            a.repository.upsertExtensionRepository(repo.copy(name = "Renamed")) // before A pulls the revival
            assertTrue(a.sync())
            val record = server.accountRecords("alice").getValue(SyncKinds.REPOSITORY to repoUrl)
            assertTrue(record.isLive)
            assertEquals(JsonPrimitive("Renamed"), record.fields.getValue("name").value, "the newer rename is not dropped")
        } finally {
            a.close(); b.close()
        }
    }

    @Test
    fun aRemovalWaitingWhileRepositoriesAreOffDoesNotPullEveryCycle() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val local = "http://10.0.0.2/repo"
        val a = TestDevice(server, "A", initial = AppSnapshot(extensionRepositories = listOf(ExtensionRepo(baseUrl = local, name = "Dev"))))
        try {
            a.signIn(register = true)
            server.putRecord("alice", SyncKinds.REPOSITORY, local, mapOf("url" to JsonPrimitive(local)))
            assertTrue(a.sync())
            val pulled = assertNotNull(a.store.loadRecord(SyncKinds.REPOSITORY, local))
            a.store.saveRecord(pulled.copy(state = LwwMerge.LocalState(emptyMap(), LwwMerge.LocalDeleted(true, "9:0:x", dirty = true), "9:0:x")))
            a.repository.updateSettings { it.copy(sync = it.sync.copy(kinds = it.sync.kinds.copy(repositories = false))) }
            val pulls = server.fullPulls
            assertTrue(a.sync())
            assertTrue(a.sync())
            assertEquals(pulls, server.fullPulls, "nothing to confirm while it cannot be sent")
        } finally {
            a.close()
        }
    }

    @Test
    fun theRepairPullAlsoConfirmsRemovals() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val edited = "http://10.0.0.2/repo"
        val removed = "http://10.0.0.3/repo"
        val a = TestDevice(
            server, "A",
            initial = AppSnapshot(extensionRepositories = listOf(ExtensionRepo(baseUrl = edited, name = "Dev"), ExtensionRepo(baseUrl = removed, name = "Other"))),
        )
        try {
            a.signIn(register = true)
            server.putRecord("alice", SyncKinds.REPOSITORY, removed, mapOf("url" to JsonPrimitive(removed)))
            queueEditsOnARemovedRecord(server, a, edited) // a repair pull is due
            a.repository.deleteExtensionRepository(removed)
            a.service.forgetRepository(removed) // and a removal to confirm
            val pulls = server.fullPulls
            assertTrue(a.sync())
            assertEquals(pulls + 1, server.fullPulls, "one pull from the start serves both")
            assertFalse(server.accountRecords("alice").getValue(SyncKinds.REPOSITORY to removed).isLive)
        } finally {
            a.close()
        }
    }

    @Test
    fun aRemovalThatMayNotGoUpNeedsTheAccountSeenHoldingIt() {
        val url = "http://10.0.0.2/repo"
        val removal = StoredRecord(SyncKinds.REPOSITORY, url, seq = 4, state = LwwMerge.LocalState(emptyMap(), LwwMerge.LocalDeleted(true, "9:0:x", dirty = true), "9:0:x"))
        val decided = RepositorySyncability(excluded = setOf(url))
        assertTrue(decided.holdsBack(removal), "a sequence alone may predate a purge")
        assertTrue(decided.confirming(emptySet()).holdsBack(removal), "not seen by the pull from the start")
        assertFalse(decided.confirming(setOf(SyncPuller.seenKey(SyncKinds.REPOSITORY, url))).holdsBack(removal), "seen: it goes out")
        assertTrue(decided.confirming(setOf(SyncPuller.seenKey(SyncKinds.REPOSITORY, url))).narrowedBy(RepositorySyncability()).let { !it.holdsBack(removal) })
    }

    @Test
    fun anUpperCaseSchemeIsStillHttps() {
        assertTrue(isSyncableRepositoryUrl("HTTPS://plugins.example.org/repo"))
        assertFalse(isSyncableRepositoryUrl("HTTP://plugins.example.org/repo"))
        assertTrue(isPortableRepositoryUrl("HTTP://plugins.example.org/repo"))
    }

    @Test
    fun signingOutEmptiesTheSuggestions() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = TestDevice(server, "A")
        val b = TestDevice(server, "B")
        try {
            a.signIn(register = true)
            b.signIn()
            a.repository.upsertExtensionRepository(repo)
            assertTrue(a.sync())
            assertTrue(b.sync())
            assertEquals(listOf(repoUrl), b.suggested())
            b.service.logout()
            assertTrue(b.suggested().isEmpty())
        } finally {
            a.close(); b.close()
        }
    }

    @Test
    fun aRecordThatIsNotAWebAddressIsParkedInsteadOfListed() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = TestDevice(server, "A")
        val b = TestDevice(server, "B")
        try {
            a.signIn(register = true)
            b.signIn()
            a.repository.upsertExtensionRepository(ExtensionRepo(baseUrl = "file:///etc/passwd", name = "Nope"))
            a.repository.upsertExtensionRepository(repo)
            assertTrue(a.sync())
            assertTrue(b.sync())
            assertTrue(b.repository.currentSnapshot.extensionRepositories.isEmpty())
            assertEquals(listOf(repoUrl), b.suggested(), "only a web address is ever suggested")
        } finally {
            a.close(); b.close()
        }
    }

    @Test
    fun portableSettingsFollowTheAccountAndDeviceSettingsStay() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = TestDevice(server, "A")
        val b = TestDevice(server, "B")
        try {
            a.signIn(register = true)
            b.signIn()
            b.repository.updateSettings { it.copy(library = it.library.copy(portraitColumns = 6)) }
            a.repository.updateSettings {
                it.copy(
                    reader = it.reader.copy(readingMode = ReadingMode.WEBTOON, novelFontSizeSp = 24f, fullscreen = false),
                    browse = it.browse.copy(enabledLanguages = setOf("zh", "ja")),
                    library = it.library.copy(portraitColumns = 2),
                )
            }
            assertTrue(a.sync())
            val records = server.accountRecords("alice")
            assertEquals(JsonPrimitive("WEBTOON"), records.getValue(SyncKinds.SETTING to "reader.readingMode").fields.getValue("value").value)
            assertNull(records[SyncKinds.SETTING to "library.portraitColumns"])
            assertNull(records[SyncKinds.SETTING to "reader.fullscreen"])

            assertTrue(b.sync())
            val settings = b.repository.currentSnapshot.settings
            assertEquals(ReadingMode.WEBTOON, settings.reader.readingMode)
            assertEquals(24f, settings.reader.novelFontSizeSp)
            assertEquals(setOf("zh", "ja"), settings.browse.enabledLanguages)
            assertTrue(settings.reader.fullscreen, "not portable: B keeps its own value")
            assertEquals(6, settings.library.portraitColumns)
            assertEquals(0, b.store.dirtyRefCount())

            // The later edit wins, field by field; "follow the system" (null) is a value too.
            a.repository.updateSettings { it.copy(general = it.general.copy(languagePreference = "ja")) }
            assertTrue(a.sync())
            assertTrue(b.sync())
            assertEquals("ja", b.repository.currentSnapshot.settings.general.languagePreference)
            b.repository.updateSettings {
                it.copy(reader = it.reader.copy(readingMode = ReadingMode.PAGER_RTL), general = it.general.copy(languagePreference = null))
            }
            assertTrue(b.sync())
            assertTrue(a.sync())
            val onA = a.repository.currentSnapshot.settings
            assertEquals(ReadingMode.PAGER_RTL, onA.reader.readingMode)
            assertNull(onA.general.languagePreference)
            assertEquals(24f, onA.reader.novelFontSizeSp)
            assertEquals(2, onA.library.portraitColumns)
        } finally {
            a.close(); b.close()
        }
    }

    @Test
    fun aFreshDeviceTakesTheAccountSettingsInsteadOfUploadingDefaults() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val custom = AppSettings().let { it.copy(appearance = it.appearance.copy(theme = ThemeMode.DARK)) }
        val a = TestDevice(server, "A", initial = AppSnapshot(settings = custom, extensionRepositories = listOf(repo)))
        val b = TestDevice(server, "B")
        try {
            a.signIn(register = true)
            assertTrue(a.sync())
            assertNotNull(server.accountRecords("alice")[SyncKinds.SETTING to "appearance.theme"])
            assertNull(server.accountRecords("alice")[SyncKinds.SETTING to "appearance.amoledDark"], "defaults are not uploaded")
            b.signIn()
            assertTrue(b.sync())
            assertEquals(ThemeMode.DARK, b.repository.currentSnapshot.settings.appearance.theme)
            assertTrue(b.repository.currentSnapshot.extensionRepositories.isEmpty(), "repositories are suggested, not copied")
            assertEquals(listOf(repoUrl), b.suggested())
            assertTrue(a.sync())
            assertEquals(ThemeMode.DARK, a.repository.currentSnapshot.settings.appearance.theme)
        } finally {
            a.close(); b.close()
        }
    }

    @Test
    fun aValueThatDoesNotFitTheFieldIsParkedAndLeavesSettingsAlone() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = TestDevice(server, "A")
        try {
            a.signIn(register = true)
            a.repository.updateSettings { it.copy(reader = it.reader.copy(readingMode = ReadingMode.WEBTOON)) }
            assertTrue(a.sync())
            val before = a.repository.currentSnapshot.settings
            val applier = SyncApplier(
                a.repository.currentSnapshot,
                SyncApplyContext(a.identity, emptyMap(), emptyMap(), { _, _ -> emptySet() }, 0),
                HashMap(),
            )
            val bad = StoredRecord(
                kind = SyncKinds.SETTING,
                key = "reader.readingMode",
                state = LwwMerge.LocalState(mapOf("value" to LwwMerge.LocalField(JsonPrimitive("SIDEWAYS"), "5:0:x", dirty = false))),
            )
            val unknown = bad.copy(key = "reader.futureSetting")
            val result = applier.apply(listOf(bad, unknown))
            assertTrue(result.outcomes.getValue(SyncKinds.SETTING to "reader.readingMode") is ApplyOutcome.Pending)
            assertEquals(ApplyOutcome.Applied, result.outcomes.getValue(SyncKinds.SETTING to "reader.futureSetting"))
            assertFalse(result.changed)
            assertEquals(before, result.snapshot.settings)
        } finally {
            a.close()
        }
    }

    @Test
    fun aSessionFromBeforeTheseKindsSyncedSendsWhatItAlreadyHas() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = TestDevice(
            server,
            "A",
            initial = AppSnapshot(
                extensionRepositories = listOf(repo),
                settings = AppSettings().let { it.copy(appearance = it.appearance.copy(amoledDark = true)) },
            ),
        )
        try {
            a.signIn(register = true)
            assertTrue(a.sync())
            // As the older version left it: signed in and marked, but neither kind ever sent.
            server.purgeRecord("alice", SyncKinds.REPOSITORY, repoUrl)
            server.purgeRecord("alice", SyncKinds.SETTING, "appearance.amoledDark")
            a.store.deleteRecord(SyncKinds.REPOSITORY, repoUrl)
            a.store.deleteRecord(SyncKinds.SETTING, "appearance.amoledDark")
            a.store.setMeta(SyncV3Service.META_SEEDED_KINDS, null)
            // An edit made after upgrading and not sent yet keeps its own clock.
            a.repository.upsertExtensionRepository(repo.copy(name = "Renamed"))

            assertTrue(a.sync())
            val records = server.accountRecords("alice")
            val repository = records.getValue(SyncKinds.REPOSITORY to repoUrl)
            assertEquals(JsonPrimitive(repoUrl), repository.fields.getValue("url").value)
            assertEquals(JsonPrimitive("Renamed"), repository.fields.getValue("name").value)
            assertFalse(repository.fields.getValue("name").clock.startsWith("0:"), "the pending edit is not re-stamped")
            assertEquals(JsonPrimitive(true), records.getValue(SyncKinds.SETTING to "appearance.amoledDark").fields.getValue("value").value)
            assertEquals(0, a.store.dirtyRefCount())

            // Once only: nothing is marked again on later cycles.
            server.purgeRecord("alice", SyncKinds.SETTING, "appearance.amoledDark")
            assertTrue(a.sync())
            assertNull(server.accountRecords("alice")[SyncKinds.SETTING to "appearance.amoledDark"])
        } finally {
            a.close()
        }
    }
}
