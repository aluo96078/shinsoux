package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.crypto.SodiumPrimitives
import dev.shinsou.kmp.sync.v3.e2ee.E2eeMode
import dev.shinsou.kmp.sync.v3.e2ee.E2eeState
import dev.shinsou.kmp.sync.v3.e2ee.E2eeStateException
import dev.shinsou.kmp.sync.v3.e2ee.E2eeSyncPausedException
import dev.shinsou.kmp.sync.v3.e2ee.E2eeTransitionPhase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/** The server cannot lower an account's encryption by saying so (ADR-0015 §3.1). */
class SyncV3E2eeDowngradeTest {
    private fun forgedNone(epoch: Long) = """{"encryption":"none","epoch":$epoch,"keyring":null,"keyringVersion":9,"lastResetEpoch":$epoch}"""

    /** A device whose account is encrypted at [mode] (epoch 1), with two titles synced. */
    private fun encrypted(mode: E2eeMode = E2eeMode.Blinded, block: suspend (FakeSyncServer, TestDevice) -> Unit) = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            a.service.e2ee.enable(mode)
            assertTrue(a.sync())
            server.checkEpochHeader = false
            block(server, a)
        } finally {
            a.close()
        }
    }

    private fun TestDevice.suspected(): E2eeState.DowngradeSuspected = assertIs<E2eeState.DowngradeSuspected>(state())

    private suspend fun TestDevice.lostDisable(server: FakeSyncServer) {
        server.loseNextCommitResponse = true
        server.afterCommit = { server.transitionDown = true }
        assertIs<E2eeTransitionPhase.Paused>(service.e2ee.startDisable())
        server.afterCommit = null
        server.transitionDown = false
    }

    @Test
    fun aForgedNoneSendsNothingKeepsTheKeyAndLeavesTheSyncStateAlone() = encrypted { server, a ->
        a.repository.createCategory("PrivateShelf")
        val pushes = server.pushAttempts.size
        val cursor = a.store.meta("cursor")
        val keys = a.activeEpochs()
        server.rawE2eeStatusBody = forgedNone(1) // the same epoch, only the level changes

        repeat(3) { assertFalse(a.sync()) }
        a.service.e2ee.refresh()

        assertEquals(pushes, server.pushAttempts.size, "nothing is sent")
        assertEquals(E2eeMode.Blinded, a.suspected().recorded)
        assertNull(a.suspected().reported)
        assertEquals(keys, a.activeEpochs(), "the key stays")
        assertEquals(cursor, a.store.meta("cursor"))
        assertTrue(a.store.allDirty().isNotEmpty() || a.store.dirtyRecordCount() > 0, "the edit still waits to go up")
        assertFalse(a.service.e2ee.needsRecheck, "no retry loop: it waits for the user")
        assertFailsWith<E2eeSyncPausedException> { a.service.e2ee.socialRequirement() }
    }

    @Test
    fun aForgedNoneAtALaterEpochStaysPausedOverARestartAndASignInAgain() = encrypted { server, a ->
        server.rawE2eeStatusBody = forgedNone(2)
        assertFalse(a.sync())
        val pushes = server.pushAttempts.size

        a.restart().start()
        assertFalse(a.sync())
        a.suspected()

        a.service.logout()
        a.signIn()
        assertFalse(a.sync())
        a.suspected()
        assertEquals(pushes, server.pushAttempts.size, "a device that signed out still knows the account was encrypted")
    }

    @Test
    fun blindedToStandardIsADowngradeToo() = encrypted { server, a ->
        a.repository.createCategory("PrivateShelf")
        val pushes = server.pushAttempts.size
        server.forceEncryption("alice", "e2ee")

        assertFalse(a.sync())

        assertEquals(E2eeMode.Standard, a.suspected().reported)
        assertEquals(E2eeMode.Blinded, a.suspected().recorded)
        assertEquals(pushes, server.pushAttempts.size)
        assertEquals(setOf(1L), a.activeEpochs())
    }

    @Test
    fun aServerThatLosesTheEndpointIsADowngradeAlsoAfterSigningInAgain() = encrypted { server, a ->
        server.forceEncryption("alice", "none") // a server without the endpoint holds nothing encrypted
        server.legacyServer = true
        assertFalse(a.sync())
        a.suspected()

        a.service.logout()
        a.signIn()
        val pushes = server.pushAttempts.size
        assertFalse(a.sync())
        a.suspected()
        assertEquals(pushes, server.pushAttempts.size)

        a.confirmDowngrade()
        assertEquals(E2eeState.Off, a.state())
        assertTrue(a.sync(), a.store.meta("last_error").orEmpty())
    }

    @Test
    fun afterTheUserConfirmsSyncGoesOnInPlainText() = encrypted { server, a ->
        server.forceEncryption("alice", "none") // turned off elsewhere: the server's copy is what it says
        assertFalse(a.sync())
        val pushes = server.pushAttempts.size

        a.confirmDowngrade()
        assertEquals(E2eeState.Off, a.state())
        assertTrue(a.sync())

        assertTrue(server.pushAttempts.size > pushes, "the library goes up again")
        assertTrue(a.activeEpochs().isEmpty(), "the key goes only now")
        a.restart().start()
        assertTrue(a.sync())
        assertEquals(E2eeState.Off, a.state(), "the confirmed level is the record now")
    }

    @Test
    fun aConfirmationIsOnlyForWhatWasSeen() = encrypted { server, a ->
        server.rawE2eeStatusBody = forgedNone(1)
        a.service.e2ee.refresh()
        val seen = a.suspected()

        server.rawE2eeStatusBody = forgedNone(2) // another epoch
        assertFailsWith<E2eeStateException> { a.service.e2ee.confirmDowngrade(seen) }
        assertEquals(2L, a.suspected().epoch)
        assertEquals(setOf(1L), a.activeEpochs())

        val later = a.suspected()
        a.service.logout()
        a.signIn()
        a.service.e2ee.refresh()
        assertFailsWith<SyncApiException> { a.service.e2ee.confirmDowngrade(later) }
        a.suspected()
    }

    @Test
    fun aDeviceUpgradedWithoutARecordDerivesItFromWhatItHolds() = encrypted { server, a ->
        // An older version kept no record: only the meta and the key.
        a.store.setMeta("e2ee.pin.${a.url()}|${a.userId()}", null)
        server.rawE2eeStatusBody = forgedNone(1)

        a.restart().start()
        assertFalse(a.sync())

        assertEquals(E2eeMode.Blinded, a.suspected().recorded)
        assertEquals(setOf(1L), a.activeEpochs())
    }

    @Test
    fun theRecordOfAnUpgradedDeviceIsWrittenBeforeItSignsOut() = encrypted { server, a ->
        a.store.setMeta("e2ee.pin.${a.url()}|${a.userId()}", null)
        a.service.logout() // nothing was read between the upgrade and this
        server.rawE2eeStatusBody = forgedNone(1)
        a.signIn()

        assertFalse(a.sync())
        a.suspected()
    }

    @Test
    fun turningItOffHereAsksNothing() = encrypted { _, a ->
        a.service.e2ee.disable()
        assertEquals(E2eeState.Off, a.state())
        assertTrue(a.sync())
    }

    @Test
    fun aLostAnswerToThisDevicesOwnChangeIsStillRecognisedAndNeverUsedTwice() = encrypted { server, a ->
        for (silent in listOf(false, true)) {
            a.lostDisable(server)
            server.omitLastResetEpoch = silent
            a.restart()
            a.service.e2ee.refresh()
            assertEquals(E2eeState.Off, a.state(), "silent=$silent")
            server.omitLastResetEpoch = false
            a.service.e2ee.resumeTransition()
            a.service.e2ee.dismissTransitionResult()
            assertTrue(a.sync())
            // On again, and the server says none on its own: the earlier change does not cover it.
            a.service.e2ee.enable(E2eeMode.Blinded)
            server.rawE2eeStatusBody = forgedNone(server.epoch("alice"))
            assertFalse(a.sync())
            a.suspected()
            server.rawE2eeStatusBody = null
            assertTrue(a.sync())
        }
    }

    @Test
    fun aChangeWhoseCommitWasNeverSentDoesNotLetTheServerClaimIt() = encrypted { server, a ->
        server.failStageUploads = 1_000
        assertIs<E2eeTransitionPhase.Paused>(a.service.e2ee.startDisable())
        server.failStageUploads = 0
        val pushes = server.pushAttempts.size
        server.rawE2eeStatusBody = """{"encryption":"none","epoch":2,"keyring":null,"keyringVersion":9,"lastResetEpoch":1}"""
        server.purgeClosedTransitions("alice")

        assertFalse(a.sync())

        a.suspected()
        assertEquals(pushes, server.pushAttempts.size)
        assertEquals(setOf(1L), a.activeEpochs())
    }

    @Test
    fun aLostAnswerToThisDevicesOwnResetAsksNothing() = encrypted { server, a ->
        server.loseResponse = { "/e2ee/reset" in it }
        assertFailsWith<SyncApiException> { a.service.e2ee.resetNow() }
        server.loseResponse = null
        assertEquals("none", server.encryption("alice"))

        a.restart().start()
        assertTrue(a.sync())
        assertEquals(E2eeState.Off, a.state())
    }

    @Test
    fun aChangePreparedBeforeTheSuspicionIsNotStarted() = encrypted { server, a ->
        val draft = a.service.e2ee.prepareTransition(E2eeMode.Blinded)
        server.rawE2eeStatusBody = forgedNone(1)
        val sent = mutableListOf<String>()
        server.onRequest = { if ("/me/e2ee/transitions" in it) sent += it }

        assertFailsWith<E2eeStateException> { a.service.e2ee.startTransition(draft) }

        assertEquals(emptyList(), sent, "nothing was sent")
    }

    /** The server ends the session and gives another userId at the next sign-in: a fresh account that says "none". */
    private suspend fun TestDevice.signInAsAnother(user: String = "bob", register: Boolean = true) {
        service.logout()
        signIn(register = register, user = user)
    }

    @Test
    fun aNewUserIdOnTheSameServerGetsNothingUntilTheUserConfirms() = encrypted { server, a ->
        val alice = a.userId()
        val pushes = server.pushAttempts.size

        a.signInAsAnother()
        assertTrue(a.userId() != alice)
        repeat(3) { assertFalse(a.sync()) }
        a.restart().start()
        assertFalse(a.sync())

        assertEquals(pushes, server.pushAttempts.size, "nothing is sent")
        assertTrue(a.suspected().fromOtherAccount)
        assertEquals(E2eeMode.Blinded, a.suspected().recorded)
        assertNull(a.store.meta("e2ee.pin.${a.url()}|${a.userId()}"), "a level taken from another account is not written as this one's")

        a.confirmDowngrade()
        assertEquals("none\nbob", a.store.meta("e2ee.pin.${a.url()}|${a.userId()}"), "with the name the user typed")
        assertTrue(a.sync(), a.store.meta("last_error").orEmpty())
        assertTrue(server.pushAttempts.size > pushes)

        a.restart().start()
        assertTrue(a.sync())
        assertEquals(E2eeState.Off, a.state())
    }

    @Test
    fun aPlaintextAccountThatWasConfirmedIsNotAskedAgain() = encrypted { server, a ->
        a.signInAsAnother()
        assertFalse(a.sync())
        a.confirmDowngrade()
        assertTrue(a.sync())

        a.signInAsAnother("alice", register = false)
        a.service.e2ee.refresh()
        assertIs<E2eeState.Locked>(a.state())
        a.signInAsAnother("bob", register = false)
        assertTrue(a.sync(), a.store.meta("last_error").orEmpty())
        assertEquals(E2eeState.Off, a.state())
    }

    @Test
    fun anotherServerIsNotAffectedEvenWhenTheAddressesShareAPrefix() = encrypted { _, a ->
        val other = FakeSyncServer(a.url().dropLast(1)) // one is a text prefix of the other
        val b = TestDevice(other, "B")
        try {
            // The record of the first server, carried to a device that now signs in to another one.
            b.store.setMeta("e2ee.pin.${a.url()}|${a.userId()}", "e2ee_blinded")
            b.signIn(register = true, user = "bob")
            assertTrue(b.sync(), b.store.meta("last_error").orEmpty())
            assertEquals(E2eeState.Off, b.state())
        } finally {
            b.close()
        }
    }

    @Test
    fun aNewAccountThatIsEncryptedAtLeastAsMuchIsNotStopped() = encrypted(E2eeMode.Standard) { server, a ->
        val b = TestDevice(server, "B")
        try {
            b.signIn(register = true, user = "bob")
            b.service.e2ee.enable(E2eeMode.Blinded)
        } finally {
            b.close()
        }

        a.signInAsAnother(register = false)
        a.service.e2ee.refresh()

        assertIs<E2eeState.Locked>(a.state())
    }
}
