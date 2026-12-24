package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.crypto.SodiumPrimitives
import dev.shinsou.kmp.crypto.e2ee.RecoveryKey
import dev.shinsou.kmp.domain.model.ChapterPatch
import dev.shinsou.kmp.sync.v3.e2ee.DisclosureRequiredException
import dev.shinsou.kmp.sync.v3.e2ee.E2eeHandoffStatus
import dev.shinsou.kmp.sync.v3.e2ee.E2eeMode
import dev.shinsou.kmp.sync.v3.e2ee.E2eePolicyException
import dev.shinsou.kmp.sync.v3.e2ee.E2eeSocialDisabledException
import dev.shinsou.kmp.sync.v3.e2ee.E2eeState
import dev.shinsou.kmp.sync.v3.e2ee.E2eeUnlockException
import dev.shinsou.kmp.sync.v3.e2ee.E2eeUnlockFailure
import dev.shinsou.kmp.sync.v3.e2ee.E2eeUnlockMethod
import dev.shinsou.kmp.sync.v3.e2ee.E2eeUnsupportedStorageException
import dev.shinsou.kmp.sync.v3.e2ee.KeyringConflictException
import dev.shinsou.kmp.sync.v3.e2ee.SecureStorageCapability
import dev.shinsou.kmp.sync.v3.e2ee.SecureStorageStatus
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** E3a (docs/architecture/0015): the E2EE sync engine against the in-process server, in both modes. */
class SyncV3E2eeTest {
    private val titles = 6

    private fun TestDevice.view(): Map<String, String> {
        val snapshot = repository.currentSnapshot
        val result = sortedMapOf<String, String>()
        snapshot.mangas.forEach { m -> result["fav:${m.title}"] = m.favorite.toString() }
        snapshot.chapters.forEach { c ->
            val title = snapshot.mangas.first { it.id == c.mangaId }.title
            result["ch:$title:${c.name}"] = "${c.read}/${c.bookmark}/${c.lastPageRead}"
        }
        return result
    }

    /** The same titles (not yet in the library) with three chapters each, known to every device. */
    private suspend fun TestDevice.seedTitles() {
        repeat(titles) { t ->
            val manga = repository.upsertManga(fixtures.manga("t$t", "Title $t", favorite = false))
            repository.upsertChapters(fixtures.chapters(manga.id, "t$t", (1..3).map { "u$it" }))
        }
    }

    private suspend fun TestDevice.editRandomly(random: Random, steps: Int) {
        repeat(steps) {
            val snapshot = repository.currentSnapshot
            when (random.nextInt(5)) {
                0 -> repository.toggleMangaFavorite(snapshot.mangas.random(random).id)
                1 -> snapshot.chapters.random(random).let { c -> repository.patchChapter(c.id, ChapterPatch(read = !c.read)) }
                2 -> snapshot.chapters.random(random).let { c -> repository.patchChapter(c.id, ChapterPatch(bookmark = !c.bookmark)) }
                3 -> snapshot.chapters.random(random).let { c -> repository.patchChapter(c.id, ChapterPatch(lastPageRead = random.nextInt(0, 30))) }
                else -> assertTrue(sync())
            }
        }
    }

    /** A with some library and reading state, signed in, synced, encryption enabled in [mode]. */
    private suspend fun encryptedAccount(
        server: FakeSyncServer,
        mode: E2eeMode,
        passphrase: String? = null,
        register: Boolean = true,
    ): Pair<TestDevice, String> {
        val a = TestDevice(server, "A")
        a.seedTitles()
        a.signIn(register = register)
        a.repository.toggleMangaFavorite(a.repository.currentSnapshot.mangas.first().id)
        a.repository.toggleMangaFavorite(a.repository.currentSnapshot.mangas.last().id)
        a.repository.currentSnapshot.chapters.take(3).forEach { a.repository.patchChapter(it.id, ChapterPatch(read = true)) }
        assertTrue(a.sync())
        val recovery = a.service.e2ee.enable(mode, passphrase)
        return a to recovery
    }

    private suspend fun lockedSecondDevice(server: FakeSyncServer, name: String = "B"): TestDevice {
        val b = TestDevice(server, name)
        b.seedTitles()
        b.signIn()
        return b
    }

    private fun TestDevice.state(): E2eeState = service.e2ee.state.value

    // ---- enable -------------------------------------------------------------------------------

    @Test
    fun enablingStandardEncryptsEveryFieldValue() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val (a, recovery) = encryptedAccount(server, E2eeMode.Standard)
        try {
            assertNotNull(RecoveryKey.parse(recovery), "the recovery key is shown in its display form")
            assertEquals(E2eeState.Unlocked(1, E2eeMode.Standard), a.state())
            assertEquals("e2ee", server.encryption("alice"))
            assertTrue(a.sync())
            server.assertEncryptedAtRest("alice")
            assertTrue(server.accountRecords("alice").keys.any { it.first == SyncKinds.LIBRARY }, "standard keys stay readable")
            assertEquals(0, a.store.dirtyRecordCount(), "nothing is left to push")
            assertTrue(server.syncRequestsWithoutHeader.isEmpty())
        } finally {
            a.close()
        }
    }

    @Test
    fun enablingBlindedHidesWorksTitlesAndStandardKeysFromTheServer() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = TestDevice(server, "A")
        try {
            a.seedTitles()
            a.signIn(register = true)
            a.repository.toggleMangaFavorite(a.repository.currentSnapshot.mangas.first().id)
            a.repository.currentSnapshot.chapters.take(2).forEach { a.repository.patchChapter(it.id, ChapterPatch(read = true)) }
            assertTrue(a.sync())
            val standardKeys = a.store.recordKeys(SyncKinds.LIBRARY) + a.store.recordKeys(SyncKinds.UNIT)
            assertTrue(standardKeys.isNotEmpty())
            server.pushBodies.clear()

            a.service.e2ee.enable(E2eeMode.Blinded)
            assertTrue(a.sync())
            // More edits after the switch: they go out blinded too.
            a.repository.currentSnapshot.chapters.drop(2).take(2).forEach { a.repository.patchChapter(it.id, ChapterPatch(bookmark = true)) }
            assertTrue(a.sync())

            server.assertEncryptedAtRest("alice")
            assertTrue(server.pushBodies.isNotEmpty())
            val wire = server.pushBodies.joinToString("\n")
            for (hidden in listOf("Title 0", "Title 1", "zh.test", "example.com") + standardKeys) {
                assertFalse(wire.contains(hidden), "the wire carries '$hidden' in the clear")
            }
            assertEquals(0, a.store.dirtyRecordCount())
        } finally {
            a.close()
        }
    }

    // ---- a second device ------------------------------------------------------------------------

    @Test
    fun secondDeviceLockedUnlocksWithTheRecoveryKeyAndConvergesStandard() = lockedUnlockConverges(E2eeMode.Standard)

    @Test
    fun secondDeviceLockedUnlocksWithTheRecoveryKeyAndConvergesBlinded() = lockedUnlockConverges(E2eeMode.Blinded)

    private fun lockedUnlockConverges(mode: E2eeMode) = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val (a, recovery) = encryptedAccount(server, mode)
        val b = lockedSecondDevice(server)
        try {
            assertTrue(a.sync())
            val pushesBefore = server.pushCount
            assertFalse(b.sync(), "a locked device does not sync")
            val locked = assertIs<E2eeState.Locked>(b.state())
            assertEquals(mode, locked.mode)
            assertTrue(E2eeUnlockMethod.RecoveryKey in locked.availableUnlocks)
            assertEquals(pushesBefore, server.pushCount, "a locked device sends nothing")
            assertTrue(b.repository.currentSnapshot.mangas.none { it.favorite })

            b.service.e2ee.unlockWithRecoveryKey(recovery)
            assertEquals(E2eeState.Unlocked(1, mode), b.state())
            repeat(2) { assertTrue(b.sync()); assertTrue(a.sync()) }
            assertEquals(a.view(), b.view())
            assertTrue(b.view().any { it.key.startsWith("fav:") && it.value == "true" })

            // Both directions keep working after the unlock.
            val random = Random(7)
            a.editRandomly(random, 40)
            b.editRandomly(random, 40)
            repeat(3) { assertTrue(a.sync()); assertTrue(b.sync()) }
            assertEquals(a.view(), b.view())
            server.assertEncryptedAtRest("alice")
        } finally {
            a.close()
            b.close()
        }
    }

    @Test
    fun threeDevicesWithRandomEditsConvergeUnderStandardEncryption() = threeDevicesConverge(E2eeMode.Standard)

    @Test
    fun threeDevicesWithRandomEditsConvergeUnderBlindedEncryption() = threeDevicesConverge(E2eeMode.Blinded)

    private fun threeDevicesConverge(mode: E2eeMode) = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val (a, recovery) = encryptedAccount(server, mode)
        val b = lockedSecondDevice(server, "B")
        val c = lockedSecondDevice(server, "C")
        try {
            b.service.e2ee.unlockWithRecoveryKey(recovery)
            c.service.e2ee.unlockWithRecoveryKey(recovery)
            val devices = listOf(a, b, c)
            devices.forEach { assertTrue(it.sync()) }
            val random = Random(20261127)
            repeat(150) { devices[random.nextInt(devices.size)].editRandomly(random, 1) }
            repeat(3) { devices.forEach { assertTrue(it.sync()) } }
            val reference = a.view()
            devices.drop(1).forEach { assertEquals(reference, it.view()) }
            devices.forEach { assertEquals(0, it.store.dirtyRefCount(), "no leftover edits on ${it.name}") }
            server.assertEncryptedAtRest("alice")
        } finally {
            listOf(a, b, c).forEach { it.close() }
        }
    }

    // ---- unlocking ------------------------------------------------------------------------------

    @Test
    fun passphraseUnlocksAndAWrongOneDoesNot() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val (a, _) = encryptedAccount(server, E2eeMode.Standard, passphrase = "correct horse battery")
        val b = lockedSecondDevice(server)
        try {
            assertFalse(b.sync())
            assertTrue(E2eeUnlockMethod.Passphrase in assertIs<E2eeState.Locked>(b.state()).availableUnlocks)
            val wrong = assertFailsWith<E2eeUnlockException> { b.service.e2ee.unlockWithPassphrase("wrong horse") }
            assertEquals(E2eeUnlockFailure.WrongKey, wrong.failure)
            assertIs<E2eeState.Locked>(b.state())
            b.service.e2ee.unlockWithPassphrase("correct horse battery")
            assertIs<E2eeState.Unlocked>(b.state())
            assertTrue(b.sync())
            assertTrue(a.sync())
            assertTrue(b.sync())
            assertEquals(a.view(), b.view())
        } finally {
            a.close()
            b.close()
        }
    }

    @Test
    fun aWrongOrMistypedRecoveryKeyLeavesTheDeviceLocked() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val (a, recovery) = encryptedAccount(server, E2eeMode.Standard)
        val b = lockedSecondDevice(server)
        try {
            val otherKey = RecoveryKey.encode(RecoveryKey.generate())
            assertEquals(
                E2eeUnlockFailure.WrongKey,
                assertFailsWith<E2eeUnlockException> { b.service.e2ee.unlockWithRecoveryKey(otherKey) }.failure,
            )
            // One character off: the checksum catches it as a typo.
            val typo = recovery.replaceFirst(recovery[0], if (recovery[0] == '2') '3' else '2')
            assertEquals(
                E2eeUnlockFailure.MalformedRecoveryKey,
                assertFailsWith<E2eeUnlockException> { b.service.e2ee.unlockWithRecoveryKey(typo) }.failure,
            )
            assertIs<E2eeState.Locked>(b.state())
            assertFalse(b.sync())
        } finally {
            a.close()
            b.close()
        }
    }

    @Test
    fun aTamperedFieldIsDroppedAndCountedWhileTheRestApplies() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val (a, recovery) = encryptedAccount(server, E2eeMode.Standard)
        val c = lockedSecondDevice(server, "C")
        try {
            assertTrue(a.sync())
            val (kind, key) = server.accountRecords("alice").keys.first { it.first == SyncKinds.UNIT }
            val field = server.accountRecords("alice").getValue(kind to key).fields.keys.first()
            server.tamperField("alice", kind, key, field)
            c.service.e2ee.unlockWithRecoveryKey(recovery)
            assertTrue(c.sync(), "one corrupt value does not stop the batch")
            assertEquals(1, c.service.state.value.undecryptableFieldCount)
            assertTrue(c.view().any { it.key.startsWith("fav:") && it.value == "true" }, "the other records applied")
        } finally {
            a.close()
            c.close()
        }
    }

    // ---- epochs ---------------------------------------------------------------------------------

    @Test
    fun rotatingTheKeyLocksTheOtherDeviceUntilItUnlocksAgainAndNothingIsLost() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val (a, recovery) = encryptedAccount(server, E2eeMode.Blinded)
        val b = lockedSecondDevice(server)
        try {
            b.service.e2ee.unlockWithRecoveryKey(recovery)
            assertTrue(b.sync())
            assertTrue(a.sync())
            assertEquals(a.view(), b.view())
            val libraryBefore = b.view()

            val newRecovery = a.service.e2ee.rotate()
            assertEquals(E2eeState.Unlocked(2, E2eeMode.Blinded), a.state())
            assertNotEquals(recovery, newRecovery)
            assertTrue(a.sync())
            server.assertEncryptedAtRest("alice")

            // B finds out through the 410 and has no key for epoch 2.
            b.repository.currentSnapshot.chapters.first().let { b.repository.patchChapter(it.id, ChapterPatch(lastPageRead = 17)) }
            assertFalse(b.sync())
            val locked = assertIs<E2eeState.Locked>(b.state())
            assertEquals(2, locked.epoch)
            assertEquals(libraryBefore.filterKeys { it.startsWith("fav:") }, b.view().filterKeys { it.startsWith("fav:") }, "the library stays")

            // The old key does not open epoch 2.
            assertFailsWith<E2eeUnlockException> { b.service.e2ee.unlockWithRecoveryKey(recovery) }
            b.service.e2ee.unlockWithRecoveryKey(newRecovery)
            repeat(2) { assertTrue(b.sync()); assertTrue(a.sync()) }
            assertEquals(a.view(), b.view())
            assertTrue(a.view().values.any { it.endsWith("/17") }, "B's edit made while locked reached A")
        } finally {
            a.close()
            b.close()
        }
    }

    @Test
    fun anAutomaticCycleThatGetsA410FollowsTheNewEpochWithoutPruningTheLibrary() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val (a, recovery) = encryptedAccount(server, E2eeMode.Standard)
        val b = lockedSecondDevice(server)
        try {
            // A server without the state precondition: only the 410 tells B (with the precondition it is the 409 below).
            server.checkEpochHeader = false
            b.service.e2ee.unlockWithRecoveryKey(recovery)
            assertTrue(b.sync())
            val before = b.view()
            a.service.e2ee.rotate()
            val gone = server.goneCount
            assertFalse(b.service.runAutomaticCycleForTest(), "the cycle stops at the lock")
            assertEquals(gone + 1, server.goneCount, "it was the 410 that told B")
            assertEquals(2, assertIs<E2eeState.Locked>(b.state()).epoch)
            assertEquals(before, b.view(), "nothing was pruned")
        } finally {
            a.close()
            b.close()
        }
    }

    @Test
    fun switchingModeKeepsEveryDevicesLibrary() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val (a, recovery) = encryptedAccount(server, E2eeMode.Standard)
        val b = lockedSecondDevice(server)
        try {
            b.service.e2ee.unlockWithRecoveryKey(recovery)
            assertTrue(b.sync())
            val newRecovery = a.service.e2ee.switchMode(E2eeMode.Blinded)
            assertEquals("e2ee_blinded", server.encryption("alice"))
            assertTrue(a.sync())
            server.assertEncryptedAtRest("alice")
            assertFalse(b.sync())
            b.service.e2ee.unlockWithRecoveryKey(newRecovery)
            repeat(2) { assertTrue(b.sync()); assertTrue(a.sync()) }
            assertEquals(a.view(), b.view())
            assertTrue(b.view().any { it.key.startsWith("fav:") && it.value == "true" })
        } finally {
            a.close()
            b.close()
        }
    }

    @Test
    fun disablingPutsPlaintextBackAndTheOtherDeviceFollows() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val (a, recovery) = encryptedAccount(server, E2eeMode.Blinded)
        val b = lockedSecondDevice(server)
        try {
            b.service.e2ee.unlockWithRecoveryKey(recovery)
            assertTrue(b.sync())
            assertTrue(a.sync())
            val before = a.view()

            a.service.e2ee.disable()
            assertEquals(E2eeState.Off, a.state())
            assertEquals("none", server.encryption("alice"))
            val stored = server.accountRecords("alice")
            assertTrue(stored.keys.any { it.first == SyncKinds.LIBRARY }, "plaintext keys are back")
            assertTrue(stored.values.flatMap { it.fields.values }.none { (it.value as? JsonPrimitive)?.content?.startsWith("e1.") == true })
            assertEquals(before, a.view(), "turning it off changes nothing locally")

            assertFalse(b.sync(), "turned off on another device: this one asks first")
            b.service.e2ee.confirmDowngrade(assertIs<E2eeState.DowngradeSuspected>(b.state()))
            assertTrue(b.sync())
            assertEquals(E2eeState.Off, b.state())
            assertEquals(before, b.view())
            assertTrue(server.syncRequestsWithoutHeader.isEmpty())
        } finally {
            a.close()
            b.close()
        }
    }

    @Test
    fun resetAfterLosingEveryKeyStartsOverAndLocalLibrariesSurvive() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val (a, _) = encryptedAccount(server, E2eeMode.Standard)
        val c = lockedSecondDevice(server, "C")
        try {
            assertIs<E2eeState.Locked>(c.service.e2ee.refresh())
            c.service.e2ee.resetNow()
            assertEquals(E2eeState.Off, c.state())
            assertEquals("none", server.encryption("alice"))
            assertTrue(c.sync())
            assertTrue(c.view().none { it.value == "true" && it.key.startsWith("fav:") }, "C had no library of its own")
            // A still holds its AMK for the old epoch, but the server moved on: it follows the 410.
            assertFalse(a.sync())
            a.service.e2ee.confirmDowngrade(assertIs<E2eeState.DowngradeSuspected>(a.state()))
            assertTrue(a.sync())
            assertEquals(E2eeState.Off, a.state())
            assertTrue(a.view().any { it.key.startsWith("fav:") && it.value == "true" }, "A's library survived")
            assertTrue(a.sync())
            assertTrue(c.sync())
            assertEquals(a.view(), c.view())
        } finally {
            a.close()
            c.close()
        }
    }

    // ---- hand-off -------------------------------------------------------------------------------

    @Test
    fun handoffUnlocksANewDeviceAfterTheSasMatches() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val (a, _) = encryptedAccount(server, E2eeMode.Blinded)
        val b = lockedSecondDevice(server)
        try {
            val request = b.service.e2ee.requestHandoff()
            assertEquals(E2eeHandoffStatus.Waiting, b.service.e2ee.checkHandoff(request))

            val approval = a.service.e2ee.respondHandoff(a.service.e2ee.pendingHandoffs().single())
            val shown = assertIs<E2eeHandoffStatus.Compare>(b.service.e2ee.checkHandoff(request))
            assertEquals(shown, a.service.e2ee.checkHandoff(approval), "both devices show the same six digits")
            assertEquals(6, shown.sas.length)
            assertEquals(E2eeHandoffStatus.Delivered, a.service.e2ee.confirmHandoff(approval))

            assertEquals(E2eeHandoffStatus.Unlocked, b.service.e2ee.confirmHandoff(request))
            assertEquals(E2eeState.Unlocked(1, E2eeMode.Blinded), b.state())
            assertTrue(a.service.e2ee.pendingHandoffs().isEmpty())
            repeat(2) { assertTrue(b.sync()); assertTrue(a.sync()) }
            assertEquals(a.view(), b.view())
        } finally {
            a.close()
            b.close()
        }
    }

    @Test
    fun anExpiredHandoffReportsExpired() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val (a, _) = encryptedAccount(server, E2eeMode.Standard)
        val b = lockedSecondDevice(server)
        try {
            assertIs<E2eeState.Locked>(b.service.e2ee.refresh())
            val request = b.service.e2ee.requestHandoff()
            server.expireHandoffs("alice")
            assertEquals(E2eeHandoffStatus.Expired, b.service.e2ee.checkHandoff(request))
            assertIs<E2eeState.Locked>(b.state())
        } finally {
            a.close()
            b.close()
        }
    }

    // ---- keyring --------------------------------------------------------------------------------

    @Test
    fun keyringWrapsCanBeAddedAndRemovedAndTheOldRecoveryKeyStopsWorking() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val (a, recovery) = encryptedAccount(server, E2eeMode.Standard)
        val b = lockedSecondDevice(server, "B")
        val c = lockedSecondDevice(server, "C")
        try {
            a.service.e2ee.addPassphrase("hunter2 hunter2")
            assertTrue(E2eeUnlockMethod.Passphrase in assertIs<E2eeState.Locked>(b.service.e2ee.refresh()).availableUnlocks)
            b.service.e2ee.unlockWithPassphrase("hunter2 hunter2")
            assertIs<E2eeState.Unlocked>(b.state())

            a.service.e2ee.removePassphrase()
            assertFalse(E2eeUnlockMethod.Passphrase in assertIs<E2eeState.Locked>(c.service.e2ee.refresh()).availableUnlocks)

            val credential = byteArrayOf(1, 2, 3, 4)
            val kPrf = SodiumPrimitives.randomBytes(32)
            server.registerPrfCredential("alice", credential)
            a.service.e2ee.addPrfWrap(credential, kPrf, "test key")
            assertTrue(E2eeUnlockMethod.Prf in assertIs<E2eeState.Locked>(c.service.e2ee.refresh()).availableUnlocks)
            assertEquals(
                E2eeUnlockFailure.WrongKey,
                assertFailsWith<E2eeUnlockException> { c.service.e2ee.unlockWithPrf(credential, SodiumPrimitives.randomBytes(32)) }.failure,
            )

            val draft = a.service.e2ee.prepareRecoveryKeyRegeneration()
            val fresh = draft.recoveryKey
            a.service.e2ee.commitRecoveryKeyRegeneration(draft)
            assertEquals(
                E2eeUnlockFailure.WrongKey,
                assertFailsWith<E2eeUnlockException> { c.service.e2ee.unlockWithRecoveryKey(recovery) }.failure,
                "the replaced recovery key is dead",
            )
            c.service.e2ee.unlockWithPrf(credential, kPrf)
            assertIs<E2eeState.Unlocked>(c.state())
            assertTrue(a.sync())
            assertTrue(c.sync())
            assertNotNull(RecoveryKey.parse(fresh))
        } finally {
            listOf(a, b, c).forEach { it.close() }
        }
    }

    @Test
    fun aStaleKeyringVersionIsKeyringConflictAndTheRequestsCarryTheEtag() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val (a, _) = encryptedAccount(server, E2eeMode.Standard)
        try {
            val token = a.storedAccessToken()!!
            val api = SyncApi(server.client())
            val status = api.e2eeStatus(server.baseUrl, token)
            assertEquals(1, status.keyringVersion)
            val keyring = assertNotNull(status.keyring)
            assertFailsWith<KeyringConflictException> { api.putKeyring(server.baseUrl, token, keyring, 99) }
            assertEquals(2, api.putKeyring(server.baseUrl, token, keyring, 1))
        } finally {
            a.close()
        }
    }

    // ---- policy, header, storage ------------------------------------------------------------------

    @Test
    fun aClientWithoutTheHeaderIsRejectedForAnEncryptedAccount() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val (a, _) = encryptedAccount(server, E2eeMode.Standard)
        try {
            val token = a.storedAccessToken()!!
            val http = HttpClient(server.engine)
            suspend fun status(withHeader: Boolean) = http.get("${server.baseUrl}/api/v1/sync/changes?since=0&limit=10") {
                header(HttpHeaders.Authorization, "Bearer $token")
                header("Shinsou-Api-Version", "1")
                if (withHeader) header("Shinsou-E2EE", "1")
            }
            val rejected = status(withHeader = false)
            assertEquals(HttpStatusCode.Conflict, rejected.status)
            assertTrue(rejected.bodyAsText().contains("e2ee_client_required"))
            assertEquals(HttpStatusCode.OK, status(withHeader = true).status)
            assertTrue(a.sync(), "this app always sends the header")
        } finally {
            a.close()
        }
    }

    @Test
    fun aRequiredPolicyPausesSyncUntilEncryptionIsSetUp() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer().also { it.e2eePolicy = WireE2eePolicy(mode = "required") }
        val a = TestDevice(server, "A")
        try {
            a.seedTitles()
            a.signIn(register = true)
            a.repository.toggleMangaFavorite(a.repository.currentSnapshot.mangas.first().id)
            assertFalse(a.sync())
            assertEquals(E2eeState.SetupRequired, a.state())
            assertEquals(0, server.pushCount, "nothing is sent while setup is pending")
            assertTrue(a.service.state.value.lastError!!.contains("encryption"))

            a.service.e2ee.enable(E2eeMode.Blinded)
            assertEquals(E2eeState.Unlocked(1, E2eeMode.Blinded), a.state())
            assertTrue(a.sync())
            assertTrue(server.pushCount > 0)
            server.assertEncryptedAtRest("alice")
            // Required means required: turning it off is refused here before the server is asked.
            assertFailsWith<E2eePolicyException> { a.service.e2ee.disable() }
        } finally {
            a.close()
        }
    }

    @Test
    fun thePolicyLimitsTheModesYouMayChoose() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer().also { it.e2eePolicy = WireE2eePolicy(mode = "optional", blinding = "required") }
        val a = TestDevice(server, "A")
        try {
            a.signIn(register = true)
            a.service.e2ee.refresh()
            assertEquals(setOf(E2eeMode.Blinded), a.service.e2ee.policy.value!!.allowedModes)
            assertFailsWith<E2eePolicyException> { a.service.e2ee.enable(E2eeMode.Standard) }
            assertEquals("none", server.encryption("alice"))
            server.e2eePolicy = WireE2eePolicy(mode = "disabled")
            a.service.e2ee.refresh()
            assertFailsWith<E2eePolicyException> { a.service.e2ee.enable(E2eeMode.Blinded) }
        } finally {
            a.close()
        }
    }

    @Test
    fun insecureKeyStorageBlocksEnablingAndUnlocking() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val insecure = SecureStorageCapability { SecureStorageStatus.Unsupported("keychain unavailable") }
        val weak = TestDevice(server, "W", secureStorage = insecure)
        try {
            weak.signIn(register = true)
            assertFailsWith<E2eeUnsupportedStorageException> { weak.service.e2ee.enable(E2eeMode.Standard) }
            assertEquals("none", server.encryption("alice"), "the account was not switched")
            assertTrue(weak.sync(), "plaintext sync of an unencrypted account is unaffected")

            val (a, recovery) = encryptedAccount(server, E2eeMode.Standard, register = false)
            try {
                assertFalse(weak.sync())
                assertEquals(E2eeState.Unsupported("keychain unavailable"), weak.state())
                assertFailsWith<E2eeUnsupportedStorageException> { weak.service.e2ee.unlockWithRecoveryKey(recovery) }
            } finally {
                a.close()
            }
        } finally {
            weak.close()
        }
    }

    // ---- sharing --------------------------------------------------------------------------------

    private fun workOf(remoteId: String, title: String): WireWork {
        val key = WorkKey(1, TestSourceKey.packageId, TestSourceKey.sourceId, remoteId)
        return WireWork(packageId = key.packageId, sourceId = key.sourceId, remoteId = remoteId, hash = key.hash, title = title)
    }

    @Test
    fun acceptingAShareOnAnEncryptedAccountAddsTheTitleToTheLibraryHere() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val (a, _) = encryptedAccount(server, E2eeMode.Standard)
        try {
            val work = workOf("t2", "Title 2")
            assertFalse(a.repository.currentSnapshot.mangas.first { it.title == "Title 2" }.favorite)
            server.addShare("alice", "share-1", work)

            val accepted = a.service.acceptShare("share-1").getOrThrow()
            assertFalse(accepted.addedToLibrary, "the server did not write the library record")

            // A sync cycle writes it after its pull.
            assertTrue(a.sync())
            assertTrue(a.repository.currentSnapshot.mangas.first { it.title == "Title 2" }.favorite, "the app did")
            val record = server.accountRecords("alice").getValue(SyncKinds.LIBRARY to work.hash)
            assertTrue(record.isLive)
            server.assertEncryptedAtRest("alice")
        } finally {
            a.close()
        }
    }

    @Test
    fun blindedSharingNeedsAConfirmedDisclosureFirst() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val (a, _) = encryptedAccount(server, E2eeMode.Blinded)
        try {
            assertTrue(a.sync())
            val manga = a.repository.currentSnapshot.mangas.first { it.favorite }
            val hash = assertNotNull(a.service.shareableWork(manga))
            val requestsBefore = server.requests.size

            val refused = a.service.shareWork(hash, "someone", "hi").exceptionOrNull()
            assertIs<DisclosureRequiredException>(refused)
            assertEquals(hash, refused.workHash)
            assertTrue(server.disclosedHashes("alice").isEmpty())
            assertTrue(server.requests.drop(requestsBefore).none { it.contains("/shares") }, "no share was created")

            a.service.shareWork(hash, "someone", "hi", confirmDisclosure = true).getOrThrow()
            assertEquals(setOf(hash), server.disclosedHashes("alice"))
            // Disclosed once: no second confirmation.
            a.service.shareWork(hash, "someone", "again").getOrThrow()
        } finally {
            a.close()
        }
    }

    @Test
    fun wrapsAreListedAndTheDisclosurePreferenceSkipsTheQuestion() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val (a, _) = encryptedAccount(server, E2eeMode.Blinded)
        try {
            assertTrue(a.sync())
            assertEquals(listOf("recovery"), a.service.e2ee.wraps().map { it.type })
            a.service.e2ee.addPassphrase("hunter2 hunter2")
            assertEquals(setOf("recovery", "passphrase"), a.service.e2ee.wraps().map { it.type }.toSet())

            val hash = assertNotNull(a.service.shareableWork(a.repository.currentSnapshot.mangas.first { it.favorite }))
            assertFalse(a.service.e2ee.disclosureAutoConfirm())
            assertIs<DisclosureRequiredException>(a.service.shareWork(hash, "someone", "hi").exceptionOrNull())

            // 「不再詢問」：之後不必確認，引擎直接揭露。
            a.service.e2ee.setDisclosureAutoConfirm(true)
            a.service.shareWork(hash, "someone", "hi").getOrThrow()
            assertEquals(setOf(hash), server.disclosedHashes("alice"))
        } finally {
            a.close()
        }
    }

    @Test
    fun blindedAccountsOnASocialDisabledInstanceCannotWriteSocialData() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer().also { it.e2eePolicy = WireE2eePolicy(social = "disabled") }
        val (a, _) = encryptedAccount(server, E2eeMode.Blinded)
        try {
            assertTrue(a.sync())
            val manga = a.repository.currentSnapshot.mangas.first { it.favorite }
            val hash = assertNotNull(a.service.shareableWork(manga))
            val requestsBefore = server.requests.size
            assertIs<E2eeSocialDisabledException>(a.service.shareWork(hash, "someone", "hi", confirmDisclosure = true).exceptionOrNull())
            assertIs<E2eeSocialDisabledException>(a.service.writeReview(hash, 5, "great", false, confirmDisclosure = true).exceptionOrNull())
            assertTrue(
                server.requests.drop(requestsBefore).none { it.contains("/shares") || it.contains("/review") || it.contains("disclos") },
                "refused before any request",
            )
        } finally {
            a.close()
        }
    }

    @Test
    fun aPlainAccountIsNeverAskedToDisclose() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = TestDevice(server, "A")
        try {
            a.seedTitles()
            a.signIn(register = true)
            a.repository.toggleMangaFavorite(a.repository.currentSnapshot.mangas.first().id)
            assertTrue(a.sync())
            assertNull(a.service.shareWork("missing-work", "someone", "hi").exceptionOrNull()?.takeIf { it is DisclosureRequiredException })
            assertEquals(E2eeState.Off, a.state())
        } finally {
            a.close()
        }
    }
}
