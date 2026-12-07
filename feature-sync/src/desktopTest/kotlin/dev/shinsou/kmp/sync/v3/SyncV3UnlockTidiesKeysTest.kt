package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.crypto.SodiumPrimitives
import dev.shinsou.kmp.sync.v3.e2ee.E2eeMode
import dev.shinsou.kmp.sync.v3.e2ee.E2eeState
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

/** Unlocking removes the keys of older epochs by itself (ADR-0015 §11.13.6), not when something happens to read the state next. */
class SyncV3UnlockTidiesKeysTest {
    @Test
    fun unlockingAtANewerEpochRemovesTheOlderKeysAtOnceWithNoCycleInvolved() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        val b = plainDevice(server, "B", register = false)
        try {
            a.service.requestedSyncsPausedForTest = true // nothing in the background can read the state: only the unlock itself is looked at
            a.service.e2ee.enable(E2eeMode.Standard)
            assertEquals(setOf(1L), a.activeEpochs())
            // The account goes to none (epoch 2) without this device hearing of it, and another device turns encryption on again (epoch 3).
            server.loseNextCommitResponse = true
            server.afterCommit = { server.transitionDown = true }
            a.service.e2ee.startDisable()
            server.afterCommit = null
            server.transitionDown = false
            check(b.sync())
            val recovery = b.service.e2ee.enable(E2eeMode.Standard)
            a.service.e2ee.refresh()
            a.service.e2ee.unlockWithRecoveryKey(recovery)

            assertEquals(E2eeState.Unlocked(3, E2eeMode.Standard), a.state())
            assertEquals(setOf(3L), a.activeEpochs(), "the key of epoch 1 went with the unlock")
        } finally {
            a.close()
            b.close()
        }
    }
}
