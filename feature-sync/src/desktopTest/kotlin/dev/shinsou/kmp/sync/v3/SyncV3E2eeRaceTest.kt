package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.crypto.SodiumPrimitives
import dev.shinsou.kmp.domain.model.ChapterPatch
import dev.shinsou.kmp.sync.v3.e2ee.E2eeKeyStore
import dev.shinsou.kmp.sync.v3.e2ee.E2eeMode
import dev.shinsou.kmp.sync.v3.e2ee.E2eePolicy
import dev.shinsou.kmp.sync.v3.e2ee.E2eeRuntime
import dev.shinsou.kmp.sync.v3.e2ee.E2eeState
import dev.shinsou.kmp.sync.v3.e2ee.E2eeTransitionPhase
import dev.shinsou.kmp.sync.v3.e2ee.E2eeUnlockException
import dev.shinsou.kmp.sync.v3.e2ee.E2eeUnlockFailure
import dev.shinsou.kmp.sync.v3.e2ee.ReauthRequiredException
import dev.shinsou.kmp.sync.v3.e2ee.SyncCipher
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Review round 1 (docs/architecture/0015): the E2EE state precondition, the staged transition's source, the one-shot
 * state publication, old servers and the two-step recovery key regeneration, against the in-process server.
 */
class SyncV3E2eeRaceTest {
    private val titles = 4

    private fun TestDevice.state(): E2eeState = service.e2ee.state.value

    private suspend fun TestDevice.seedTitles() {
        repeat(titles) { t ->
            val manga = repository.upsertManga(fixtures.manga("t$t", "Title $t", favorite = false))
            repository.upsertChapters(fixtures.chapters(manga.id, "t$t", (1..2).map { "u$it" }))
        }
    }

    private suspend fun TestDevice.favoriteFirst() {
        repository.toggleMangaFavorite(repository.currentSnapshot.mangas.first().id)
    }

    /** A signed-in plaintext account with one favourite, synced. */
    private suspend fun plainDevice(server: FakeSyncServer, name: String = "A", register: Boolean = true): TestDevice {
        val device = TestDevice(server, name)
        device.seedTitles()
        device.signIn(register = register)
        return device
    }

    private fun workOf(remoteId: String, title: String): WireWork {
        val key = WorkKey(1, TestSourceKey.packageId, TestSourceKey.sourceId, remoteId)
        return WireWork(packageId = key.packageId, sourceId = key.sourceId, remoteId = remoteId, hash = key.hash, title = title)
    }

    private fun libraryKeys(server: FakeSyncServer) = server.accountRecords("alice").keys.filter { it.first == SyncKinds.LIBRARY }.map { it.second }

    // ---- A1: the state precondition -----------------------------------------------------------------

    @Test
    fun aPlaintextPushIsRefusedWhenAnotherDeviceSwitchedToEncryptionMidCycle() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = plainDevice(server)
        try {
            a.favoriteFirst()
            assertTrue(a.sync())
            // Another device turns encryption on after this cycle has read "none" but before its push arrives.
            a.repository.currentSnapshot.chapters.first().let { a.repository.patchChapter(it.id, ChapterPatch(read = true)) }
            server.beforePush = { server.beforePush = null; server.forceEncryption("alice", "e2ee") }
            val pushes = server.pushBodies.size

            assertFalse(a.sync(), "the cycle ends: the account is encrypted now and this device has no key")

            assertEquals("none:0", server.epochHeaders.filterNotNull().first(), "the cycle said which state it encrypts under")
            assertTrue(server.stateMismatches.isNotEmpty(), "the server refused the stale push")
            assertEquals(1, server.stateMismatches.size, "the stale push was refused once and its body never sent again")
            assertEquals(pushes, server.pushBodies.size, "the server stored nothing of it")
            assertTrue(server.accountRecords("alice").isEmpty(), "nothing the stale cycle sent was stored")
            server.assertEncryptedAtRest("alice")
            assertIs<E2eeState.Locked>(a.state(), "the fresh read found the account encrypted")
            assertFalse(a.sync())
            assertEquals(1, server.stateMismatches.size, "paused: nothing more is sent")
            assertEquals(pushes, server.pushBodies.size)
        } finally {
            a.close()
        }
    }

    @Test
    fun everyPushAndPullNamesTheStateItEncryptsUnder() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = plainDevice(server)
        try {
            a.favoriteFirst()
            assertTrue(a.sync())
            assertTrue(server.epochHeaders.isNotEmpty() && server.epochHeaders.all { it == "none:0" })
            server.epochHeaders.clear()
            a.service.e2ee.enable(E2eeMode.Standard)
            server.epochHeaders.clear()
            assertTrue(a.sync())
            assertTrue(server.epochHeaders.isNotEmpty())
            assertTrue(server.epochHeaders.all { it == "e2ee:1" }, "after the switch: ${server.epochHeaders}")
            server.assertEncryptedAtRest("alice")
        } finally {
            a.close()
        }
    }

    @Test
    fun anEncryptedDeviceWithAStaleEpochIsRefusedAfterAnotherDeviceRotated() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = plainDevice(server)
        val b = TestDevice(server, "B")
        try {
            a.favoriteFirst()
            assertTrue(a.sync())
            val recovery = a.service.e2ee.enable(E2eeMode.Standard)
            b.seedTitles()
            b.signIn()
            b.service.e2ee.unlockWithRecoveryKey(recovery)
            assertTrue(b.sync())
            a.service.e2ee.rotate()
            b.repository.currentSnapshot.chapters.first().let { b.repository.patchChapter(it.id, ChapterPatch(read = true)) }

            assertFalse(b.service.runAutomaticCycleForTest())

            assertTrue(server.stateMismatches.any { it == "e2ee:1" })
            assertEquals(2, assertIs<E2eeState.Locked>(b.state()).epoch)
            server.assertEncryptedAtRest("alice")
        } finally {
            a.close()
            b.close()
        }
    }

    // ---- A2: what another device pushed while the recovery key was written down ------------------------

    @Test
    fun recordsAnotherDevicePushedWhileTheRecoveryKeyWasWrittenDownAreReUploadedEncrypted() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = plainDevice(server)
        val b = plainDevice(server, "B", register = false)
        try {
            a.favoriteFirst()
            assertTrue(a.sync())
            assertTrue(b.sync())
            val enrollment = a.service.e2ee.prepareTransition(E2eeMode.Standard)
            // While the user copies the recovery key down, B adds a title and syncs.
            b.repository.toggleMangaFavorite(b.repository.currentSnapshot.mangas.last().id)
            assertTrue(b.sync())
            assertEquals(2, libraryKeys(server).size)

            assertIs<E2eeTransitionPhase.Finalized>(a.service.e2ee.startTransition(enrollment))

            assertEquals(2, libraryKeys(server).size, "B's record is in the staged copy of the server's data, encrypted")
            server.assertEncryptedAtRest("alice")
            assertTrue(a.sync())
            assertEquals(2, a.repository.currentSnapshot.mangas.count { it.favorite }, "and A has it too")
        } finally {
            a.close()
            b.close()
        }
    }

    // ---- A4: a revived blinded record ---------------------------------------------------------------------------

    @Test
    fun aRevivedBlindedRecordCarriesItsIdentSoANewDeviceCanReadIt() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = plainDevice(server)
        val b = TestDevice(server, "B")
        try {
            a.favoriteFirst()
            assertTrue(a.sync())
            val recovery = a.service.e2ee.enable(E2eeMode.Blinded)
            assertTrue(a.sync())
            val first = a.repository.currentSnapshot.mangas.first().id
            // Remove it from the library and add it back: the removal clears the `ident` the server held.
            a.repository.toggleMangaFavorite(first)
            assertTrue(a.sync())
            a.repository.toggleMangaFavorite(first)
            assertTrue(a.sync())
            server.assertEncryptedAtRest("alice")
            val live = server.accountRecords("alice").values.filter { it.isLive }
            assertTrue(live.isNotEmpty() && live.all { SyncCipher.IDENT_FIELD in it.fields }, "every live blinded record holds its ident")

            b.seedTitles()
            b.signIn()
            b.service.e2ee.unlockWithRecoveryKey(recovery)
            assertTrue(b.sync())
            assertEquals(1, b.repository.currentSnapshot.mangas.count { it.favorite }, "B recognised the revived title")
            assertNull(b.store.meta(E2eeRuntime.META_SKIPPED_RECORDS), "no record had to be skipped")
        } finally {
            a.close()
            b.close()
        }
    }

    // ---- A5: the state is published whole, and only "none" allows plaintext ---------------------------------------

    @Test
    fun beforeTheServerAnsweredTheStateIsUnknownAndNothingIsSent() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = TestDevice(server, "A")
        try {
            assertEquals(E2eeState.Unknown, a.state(), "never Off before the server said so")
            a.seedTitles()
            a.signIn(register = true)
            a.favoriteFirst()
            assertTrue(a.sync())
            assertEquals(E2eeState.Off, a.state(), "the server said none")
        } finally {
            a.close()
        }
    }

    @Test
    fun aModeThisClientDoesNotKnowPausesSyncInsteadOfSendingPlaintext() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = plainDevice(server)
        try {
            a.favoriteFirst()
            assertTrue(a.sync())
            val pushes = server.pushBodies.size
            server.reportedEncryption = "e2ee_v9"
            a.repository.currentSnapshot.chapters.first().let { a.repository.patchChapter(it.id, ChapterPatch(read = true)) }

            assertFalse(a.sync())

            assertEquals(E2eeState.Unknown, a.state())
            assertEquals(pushes, server.pushBodies.size, "no plaintext left the device")
        } finally {
            a.close()
        }
    }

    @Test
    fun aFailedStateReadPausesTheCycleAndTheNextOneReadsAgainBeforeSending() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = plainDevice(server)
        try {
            a.favoriteFirst()
            assertTrue(a.sync())
            val pushes = server.pushBodies.size
            a.repository.currentSnapshot.chapters.first().let { a.repository.patchChapter(it.id, ChapterPatch(read = true)) }
            server.failE2eeStatusReads = 1

            assertFalse(a.sync())
            assertEquals(pushes, server.pushBodies.size, "a failed read sends nothing")

            // The account became encrypted while the read failed: the next cycle finds out before it sends.
            server.forceEncryption("alice", "e2ee")
            assertFalse(a.sync())
            assertEquals(pushes, server.pushBodies.size)
            assertIs<E2eeState.Locked>(a.state())
        } finally {
            a.close()
        }
    }

    // ---- an old (v1) server ------------------------------------------------------------------------------------------

    @Test
    fun anOldServerWithoutTheEndpointKeepsSyncingPlaintext() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer().also { it.legacyServer = true }
        val a = plainDevice(server)
        try {
            a.favoriteFirst()
            assertTrue(a.sync())
            assertEquals(E2eeState.Off, a.state())
            assertEquals(E2eePolicy.PolicyMode.Disabled, a.service.e2ee.policy.value?.mode)
            assertEquals(1, libraryKeys(server).size, "plaintext sync works")
        } finally {
            a.close()
        }
    }

    @Test
    fun anOldServerPausesSyncWhenThisDeviceOnceHeldAnEncryptedState() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = plainDevice(server)
        try {
            a.favoriteFirst()
            assertTrue(a.sync())
            a.service.e2ee.enable(E2eeMode.Standard)
            assertTrue(a.sync())
            val pushes = server.pushBodies.size
            server.legacyServer = true
            a.repository.currentSnapshot.chapters.first().let { a.repository.patchChapter(it.id, ChapterPatch(read = true)) }

            assertFalse(a.sync(), "this device held an encrypted state; the old server cannot say what the account is")

            assertEquals(pushes, server.pushBodies.size)
        } finally {
            a.close()
        }
    }

    // ---- A6: two-step recovery key regeneration -------------------------------------------------------------------

    @Test
    fun theOldRecoveryKeyWorksUntilTheNewOneIsCommitted() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = plainDevice(server)
        val c = TestDevice(server, "C")
        try {
            a.favoriteFirst()
            assertTrue(a.sync())
            val recovery = a.service.e2ee.enable(E2eeMode.Standard)
            c.seedTitles()
            c.signIn()
            val version = server.keyringVersion("alice")

            val draft = a.service.e2ee.prepareRecoveryKeyRegeneration()
            assertEquals(version, server.keyringVersion("alice"), "preparing changes nothing on the server")
            c.service.e2ee.unlockWithRecoveryKey(recovery)
            assertIs<E2eeState.Unlocked>(c.state(), "the old key still works while the new one is being copied down")

            a.service.e2ee.commitRecoveryKeyRegeneration(draft)
            assertEquals(version + 1, server.keyringVersion("alice"), "one replacement")
            val d = TestDevice(server, "D")
            try {
                d.seedTitles()
                d.signIn()
                assertEquals(
                    E2eeUnlockFailure.WrongKey,
                    assertFailsWith<E2eeUnlockException> { d.service.e2ee.unlockWithRecoveryKey(recovery) }.failure,
                    "the old key is dead after the commit",
                )
                d.service.e2ee.unlockWithRecoveryKey(draft.recoveryKey)
                assertIs<E2eeState.Unlocked>(d.state())
            } finally {
                d.close()
            }
        } finally {
            a.close()
            c.close()
        }
    }

    @Test
    fun abandoningARecoveryKeyDraftChangesNothing() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = plainDevice(server)
        try {
            a.favoriteFirst()
            assertTrue(a.sync())
            a.service.e2ee.enable(E2eeMode.Standard)
            val before = server.keyring("alice")
            val version = server.keyringVersion("alice")
            repeat(2) { a.service.e2ee.prepareRecoveryKeyRegeneration() } // the user cancelled twice
            assertEquals(version, server.keyringVersion("alice"))
            assertEquals(before, server.keyring("alice"))
        } finally {
            a.close()
        }
    }
}
