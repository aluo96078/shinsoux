package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.crypto.SodiumPrimitives
import dev.shinsou.kmp.sync.v3.e2ee.E2eeKeyStore
import dev.shinsou.kmp.sync.v3.e2ee.E2eeMode
import dev.shinsou.kmp.sync.v3.e2ee.E2eeState
import dev.shinsou.kmp.sync.v3.e2ee.E2eeTransitionPausedException
import dev.shinsou.kmp.sync.v3.e2ee.E2eeTransitionPhase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Review round 4 (docs/architecture/0015): one indivisible session, validated answers, and re-reading an undecided state. */
class SyncV3E2eeReviewFourTest {
    private val address get() = SyncNetworkPolicy.parse("http://127.0.0.1:8787")

    private fun TestDevice.state(): E2eeState = service.e2ee.state.value
    private fun TestDevice.url() = store.meta(SyncV3Service.META_SERVER_URL)!!
    private fun TestDevice.userId() = store.meta(SyncV3Service.META_USER_ID)!!

    private suspend fun plainDevice(server: FakeSyncServer, user: String = "alice", recheckWait: suspend (Long) -> Unit = { delay(it) }): TestDevice {
        val device = TestDevice(server, "A", recheckWait = recheckWait)
        device.signIn(register = true, user = user)
        return device
    }

    // ---- the repeated read of an undecided state --------------------------------------------------------------------

    /** The waits of the repeated reads, each held until the test ends it. */
    private class HeldWaits {
        val started = Channel<CompletableDeferred<Unit>>(Channel.UNLIMITED)
        suspend fun wait() = CompletableDeferred<Unit>().also { started.send(it) }.await()
        suspend fun next(): CompletableDeferred<Unit> = withTimeout(15_000) { started.receive() }
    }

    private fun FakeSyncServer.stateReads() = requests.count { it == "GET /api/v1/me/e2ee" }

    /** Signed in while the state cannot be read: it stays undecided, and a repeated read waits for its time. */
    private suspend fun undecidedDevice(server: FakeSyncServer, waits: HeldWaits): TestDevice {
        server.failE2eeStatusReads = 1_000
        val a = plainDevice(server, recheckWait = { waits.wait() })
        withTimeout(15_000) { while (server.stateReads() == 0) delay(10) } // the sign-in's own read has failed
        assertEquals(E2eeState.Unknown, a.state())
        return a
    }

    @Test
    fun aRepeatedReadIsNotMadeWhenTheStateIsKnownByThenAndTheNextUndecidedStateGetsItsOwn() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val waits = HeldWaits()
        val a = undecidedDevice(server, waits)
        try {
            val first = waits.next()
            server.failE2eeStatusReads = 0
            assertEquals(E2eeState.Off, a.service.e2ee.refresh())
            val before = server.stateReads()

            first.complete(Unit)
            delay(500)
            assertEquals(before, server.stateReads(), "the state is known: nothing is asked again")

            // Undecided again: the repeat that ended does not stand in the way of a new one.
            server.rawE2eeStatusBody = "{}"
            assertTrue(runCatching { a.service.e2ee.refresh() }.isFailure)
            server.rawE2eeStatusBody = null
            waits.next().complete(Unit)
            withTimeout(15_000) { while (a.state() != E2eeState.Off) delay(10) }
        } finally {
            a.close()
        }
    }

    @Test
    fun anotherSignInWhileTheStateStaysUndecidedGetsItsOwnRepeatedRead() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val waits = HeldWaits()
        val a = undecidedDevice(server, waits)
        try {
            val earlier = waits.next() // alice's

            val beforeBob = server.stateReads()

            a.signIn(register = true, user = "bob")

            val own = waits.next()
            // The read bob's sign-in makes itself comes in its own time; it is not one of the repeats counted below.
            withTimeout(15_000) { while (server.stateReads() == beforeBob) delay(10) }
            server.failE2eeStatusReads = 0
            own.complete(Unit)
            withTimeout(15_000) { while (a.state() != E2eeState.Off) delay(10) }
            val before = server.stateReads()
            earlier.complete(Unit)
            delay(500)
            assertEquals(before, server.stateReads(), "the one of the earlier sign-in is gone")
        } finally {
            a.close()
        }
    }

    // ---- the session is one value --------------------------------------------------------------------------------

    @Test
    fun aRefreshThatIsStillRunningWhenAnotherAccountSignsInNeverLeavesItsTokensBehind() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val bob = TestDevice(server, "Bob phone").also { it.signIn(register = true, user = "bob") }
        val a = plainDevice(server)
        try {
            assertTrue(a.sync())
            val reached = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            server.beforeRefresh = { server.beforeRefresh = null; reached.complete(Unit); runBlocking { release.await() } }
            server.expireAccessTokens() // the next call is refused and refreshes (alice's refresh token)
            val running = launch(Dispatchers.Default) { a.service.listDevices() }
            reached.await()
            // While alice's refresh is on its way, bob signs in on this device.
            val signIn = launch(Dispatchers.Default) { a.service.login(address, "bob", "password-123").getOrThrow() }
            delay(100)
            release.complete(Unit)
            running.join()
            signIn.join()

            assertEquals("bob", a.service.state.value.username)
            val me = a.service.passkeys.account().getOrThrow()
            assertEquals("bob", me.username, "the token that is used belongs to the account the data belongs to")
            assertEquals("bob", a.store.meta(SyncV3Service.META_USERNAME))
        } finally {
            a.close()
            bob.close()
        }
    }

    @Test
    fun aRequestBoundToAnEarlierSignInIsNotSentUnderTheNextOne() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = plainDevice(server)
        try {
            val tokens = a.service.sessionTokensForTest
            val generation = tokens.currentGeneration
            a.service.logout()
            a.signIn(register = false)
            var sent = false
            val failure = assertFailsWith<SyncApiException> { tokens.authed(expectedGeneration = generation) { sent = true } }
            assertEquals(401, failure.status)
            assertFalse(sent, "the request was stopped before it could carry the new session's token")
        } finally {
            a.close()
        }
    }

    @Test
    fun anAcceptAnsweredAfterTheSignInChangedFailsAndIsNotApplied() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = plainDevice(server)
        try {
            assertTrue(a.sync())
            a.service.e2ee.enable(E2eeMode.Standard)
            val work = WorkKey(1, TestSourceKey.packageId, TestSourceKey.sourceId, "t1").let {
                WireWork(packageId = it.packageId, sourceId = it.sourceId, remoteId = "t1", hash = it.hash, title = "T1")
            }
            server.addShare("alice", "share-z", work)
            val reached = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            server.onAccept = { server.onAccept = null; reached.complete(Unit); runBlocking { release.await() } }
            val accept = CompletableDeferred<Result<WireShare>>()
            launch(Dispatchers.Default) { accept.complete(a.service.acceptShare("share-z")) }
            reached.await()
            a.service.logout()
            a.signIn(register = true, user = "bob")
            release.complete(Unit)

            assertTrue(accept.await().isFailure, "stopped: it is not bob's accept")
            assertEquals(null, a.store.meta("pending_accepts"))
            assertEquals(null, a.store.loadRecord(SyncKinds.LIBRARY, work.hash))
        } finally {
            a.close()
        }
    }

    // ---- answers are validated before they are believed -----------------------------------------------------------

    @Test
    fun aCommitAnswerThatDoesNotMatchIsNotBelievedAndTheServerIsAskedWhatHappened() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = plainDevice(server)
        try {
            assertTrue(a.sync())
            for (body in listOf("""{"encryption":"none","epoch":0}""", """{"encryption":"e2ee","epoch":9}""", """{"encryption":"e2ee_blinded","epoch":1}""")) {
                server.rawTransitionBody = body
                // The answer is not believed (no state is taken from it): the commit counts as "no clear answer", the lock is let go, and the next
                // look at the transition (outside the lock) says it was committed, which is then finished with the kept key (ADR-0015 §11.14.8).
                a.service.e2ee.enable(E2eeMode.Standard)
                val calls = server.transitionCalls.toList()
                assertTrue(calls.lastIndexOf("get") > calls.lastIndexOf("commit"), "the server was asked after the answer that did not add up: $body")
                assertEquals(E2eeState.Unlocked(server.epoch("alice"), E2eeMode.Standard), a.state(), body)
                assertNull(a.service.e2ee.resumeTransition(), "nothing is left open: $body")
                server.rawTransitionBody = null
                a.service.e2ee.resetNow()
                assertEquals(E2eeState.Off, a.service.e2ee.refresh())
            }
        } finally {
            a.close()
        }
    }

    @Test
    fun aResetAnswerThatDoesNotMatchKeepsTheKeysUntilRead() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = plainDevice(server)
        try {
            assertTrue(a.sync())
            a.service.e2ee.enable(E2eeMode.Standard)
            server.rawTransitionBody = """{"encryption":"e2ee","epoch":5}"""
            assertFailsWith<SyncApiException> { a.service.e2ee.resetNow() }
            assertEquals(E2eeState.Unknown, a.state())
            assertTrue(E2eeKeyStore(a.keyValues).hasAny(a.url(), a.userId()), "the key is not deleted on an answer that does not add up")
            server.rawTransitionBody = null
            assertEquals(E2eeState.Off, a.service.e2ee.refresh(), "the server did reset it")
        } finally {
            a.close()
        }
    }

    @Test
    fun aFailureWritingDownACommittedTransitionLeavesUnknownAndTheNextReadAdoptsIt() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = plainDevice(server)
        try {
            assertTrue(a.sync())
            var writes = 0
            a.keyValues.beforePut = { key ->
                // the pending key is written first; adopting it after the commit is the second write, and secure storage gives up
                if (key == E2eeKeyStore.KEY && ++writes == 2) error("secure storage failed")
            }
            assertFailsWith<IllegalStateException> { a.service.e2ee.enable(E2eeMode.Standard) }
            assertEquals(E2eeState.Unknown, a.state())
            assertEquals("e2ee", server.encryption("alice"))
            assertEquals(E2eeState.Unlocked(1, E2eeMode.Standard), a.service.e2ee.refresh(), "the kept pending key is adopted")
            assertTrue(a.sync())
            server.assertEncryptedAtRest("alice")
        } finally {
            a.close()
        }
    }

    // ---- an undecided state is read again ---------------------------------------------------------------------------

    @Test
    fun anUndecidedStateIsReadAgainWithBackoffUntilItIsDecided() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val waits = Collections.synchronizedList(mutableListOf<Long>())
        server.failE2eeStatusReads = 9 // the first reads fail, one after the other
        val a = plainDevice(server) { waits += it; delay(2) }
        try {
            withTimeout(15_000) { while (a.state() != E2eeState.Off) delay(20) }
            val seen = waits.toList()
            assertEquals(5_000L, seen.first(), "starts at 5 s")
            assertTrue(seen.zipWithNext().all { (x, y) -> y == minOf(x * 2, 300_000L) }, "doubles: $seen")
            assertTrue(seen.all { it <= 300_000L })
            assertTrue(300_000L in seen, "and stops growing at 5 minutes: $seen")
            val settled = waits.size
            delay(100)
            assertEquals(settled, waits.size, "decided: no more reads are scheduled")
        } finally {
            a.close()
        }
    }

    @Test
    fun theRetryStopsWhenTheSignInChanges() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val waits = Collections.synchronizedList(mutableListOf<Long>())
        server.failE2eeStatusReads = 1_000
        val a = plainDevice(server) { waits += it; delay(5) }
        try {
            withTimeout(10_000) { while (waits.size < 3) delay(10) }
            a.service.logout()
            delay(100)
            val after = waits.size
            delay(200)
            assertEquals(after, waits.size, "signed out: the retry is over")
            assertIs<E2eeState>(a.state())
        } finally {
            a.close()
        }
    }
}
