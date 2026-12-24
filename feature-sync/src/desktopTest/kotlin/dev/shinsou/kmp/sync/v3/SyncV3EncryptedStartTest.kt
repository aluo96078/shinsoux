package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.crypto.SodiumPrimitives
import dev.shinsou.kmp.sync.v3.e2ee.E2eeMode
import dev.shinsou.kmp.sync.v3.e2ee.E2eePolicyException
import dev.shinsou.kmp.sync.v3.e2ee.E2eeState
import dev.shinsou.kmp.sync.v3.e2ee.E2eeStateException
import dev.shinsou.kmp.sync.v3.e2ee.E2eeSyncPausedException
import dev.shinsou.kmp.sync.v3.e2ee.E2eeTransitionPhase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/** Setting up encryption for an account that only inherits another account's protection: it stays paused until the new key is adopted. */
class SyncV3EncryptedStartTest {
    /** Alice is blinded on the server; the device is then signed in as bob, whose account is new and says "none" at epoch 1. */
    private class Start(val server: FakeSyncServer, val a: TestDevice, val pushes: Int) {
        suspend fun seen(): E2eeState.DowngradeSuspected = assertIs<E2eeState.DowngradeSuspected>(a.service.e2ee.refresh())

        fun assertNothingSent() = assertEquals(pushes, server.pushAttempts.size, "no push before the new key is adopted")

        fun level(): String? = a.store.meta("e2ee.pin.${a.url()}|${a.userId()}")

        suspend fun assertStillPaused() {
            assertTrue(!a.sync())
            assertIs<E2eeState.DowngradeSuspected>(a.state())
            assertNull(level(), "nothing is written for the account")
            assertNothingSent()
        }
    }

    private fun start(required: Boolean = false, block: suspend Start.() -> Unit) = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            a.service.e2ee.enable(E2eeMode.Blinded)
            assertTrue(a.sync())
            server.checkEpochHeader = false
            // Bob's account already holds plain records (another device's), at an epoch that is not zero.
            val b = TestDevice(server, "B")
            try {
                b.signIn(register = true, user = "bob")
                b.repository.createCategory("BobShelf")
                assertTrue(b.sync())
            } finally {
                b.close()
            }
            server.forceEncryption("bob", "none")
            val plain = TestDevice(server, "C")
            try {
                plain.signIn(user = "bob")
                plain.repository.createCategory("BobShelf")
                assertTrue(plain.sync())
            } finally {
                plain.close()
            }
            if (required) server.e2eePolicy = WireE2eePolicy(mode = "required")
            a.service.logout()
            a.signIn(user = "bob")
            Start(server, a, server.pushAttempts.size).block()
        } finally {
            a.close()
        }
    }

    private suspend fun Start.prepare() = a.service.e2ee.prepareEncryptedStart(seen(), E2eeMode.Blinded)

    private suspend fun Start.assertAdopted() {
        assertEquals(E2eeState.Unlocked(2, E2eeMode.Blinded), a.state())
        assertEquals("e2ee_blinded", level(), "the account has its own record now")
        assertTrue(a.sync(), a.store.meta("last_error").orEmpty())
        assertTrue(server.pushAttempts.size > pushes, "the library goes up, encrypted")
        a.restart().start()
        assertTrue(a.sync(), a.store.meta("last_error").orEmpty())
        assertEquals(E2eeState.Unlocked(2, E2eeMode.Blinded), a.state())
    }

    @Test
    fun aRequiredInstanceWithASourceEpochIsSetUpWithoutEverSyncingInPlainText() = start(required = true) {
        val seen = seen()
        assertEquals(1L, seen.epoch)
        assertEquals(setOf(E2eeMode.Blinded), a.service.e2ee.encryptedStartModes(seen), "nothing below the inherited level")
        assertFailsWith<E2eePolicyException> { a.service.e2ee.prepareEncryptedStart(seen, E2eeMode.Standard) }
        var during: E2eeState? = null
        var pushesAtCommit = -1
        server.onRequest = { label ->
            // The commit's first look at the transition is made without the cycle lock: a sync can run beside it.
            if (label.startsWith("GET /api/v1/me/e2ee/transitions/") && during == null) {
                runBlocking {
                    assertTrue(!a.sync())
                    during = a.state()
                    assertFailsWith<E2eeSyncPausedException> { a.service.e2ee.socialRequirement() }
                    assertNull(level())
                }
            }
            if (label.endsWith("/commit")) pushesAtCommit = server.pushAttempts.size
        }

        assertIs<E2eeTransitionPhase.Finalized>(a.service.e2ee.startTransition(prepare()))

        assertIs<E2eeState.DowngradeSuspected>(during)
        assertEquals(pushes, pushesAtCommit)
        server.onRequest = null
        assertAdopted()
    }

    @Test
    fun givingUpBeforeOrAfterStartingLeavesThePause() = start {
        prepare().discard()
        assertStillPaused()
        server.failStageUploads = 1_000
        assertIs<E2eeTransitionPhase.Paused>(a.service.e2ee.startTransition(prepare()))
        a.service.e2ee.abortTransition(checkNotNull(a.openTransitionId()))
        server.failStageUploads = 0
        assertStillPaused()
        a.restart().start()
        assertStillPaused()
        assertEquals("none", server.encryption("bob"))
    }

    @Test
    fun aDraftIsNotStartedForAnotherSignInOrAChangedState() = start {
        val sent = mutableListOf<String>()
        server.onRequest = { if (it.startsWith("POST ") && "/me/e2ee/transitions" in it) sent += it }
        val draft = prepare()
        server.forceEncryption("bob", "none") // another epoch
        val pushedBefore = server.pushAttempts.size
        assertFailsWith<E2eeStateException> { a.service.e2ee.startTransition(draft) }

        val other = prepare()
        a.service.logout()
        a.signIn(register = true, user = "carol")
        assertFailsWith<Exception> { a.service.e2ee.startTransition(other) }

        assertEquals(emptyList(), sent)
        assertEquals(pushedBefore, server.pushAttempts.size)
    }

    @Test
    fun aLostAnswerToTheCommitIsAdoptedAfterARestart() = start {
        server.loseNextCommitResponse = true
        server.afterCommit = { server.transitionDown = true }
        assertIs<E2eeTransitionPhase.Paused>(a.service.e2ee.startTransition(prepare()))
        server.afterCommit = null
        server.transitionDown = false
        assertNothingSent()

        a.restart()
        a.service.e2ee.refresh()

        assertAdopted()
    }

    @Test
    fun aRestartDuringStagingStaysPausedUntilItIsResumed() = start {
        server.failStageUploads = 1_000
        assertIs<E2eeTransitionPhase.Paused>(a.service.e2ee.startTransition(prepare()))

        a.restart() // the journal and the pending key are what is left
        assertStillPaused()
        server.failStageUploads = 0
        assertIs<E2eeTransitionPhase.Finalized>(a.service.e2ee.resumeTransition())

        assertAdopted()
    }

    @Test
    fun itIsOnlyOfferedToAnAccountWithoutARecordOfItsOwn() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            a.service.e2ee.enable(E2eeMode.Blinded)
            server.forceEncryption("alice", "none")
            val seen = assertIs<E2eeState.DowngradeSuspected>(a.service.e2ee.refresh())

            assertEquals(emptySet(), a.service.e2ee.encryptedStartModes(seen), "its own downgrade is confirmed or kept, not replaced")
            assertFailsWith<E2eePolicyException> { a.service.e2ee.prepareEncryptedStart(seen, E2eeMode.Blinded) }
        } finally {
            a.close()
        }
    }
}
