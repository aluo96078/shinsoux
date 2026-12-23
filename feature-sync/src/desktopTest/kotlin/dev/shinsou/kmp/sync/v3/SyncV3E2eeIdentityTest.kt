package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.crypto.SodiumPrimitives
import dev.shinsou.kmp.sync.v3.e2ee.E2eeMode
import dev.shinsou.kmp.sync.v3.e2ee.E2eeState
import dev.shinsou.kmp.sync.v3.e2ee.E2eeTransitionPhase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * ADR-0015 §11.13.1: every step of a transition is bound to the sign-in it started under. At each network request of the transition
 * the account changes (another account signs in, or the same account signs in again): nothing is written for the new sign-in, and
 * what the old one had stays where the rules say (the same account keeps its journal and goes on from it).
 */
class SyncV3E2eeIdentityTest {
    /** One request of the transition and the work that makes it. */
    private class Case(
        val name: String,
        /** Requests made while the user's lock is held can only be overtaken by a sign-in that waits for the lock. */
        val underLock: Boolean,
        val matches: (FakeSyncServer, String) -> Boolean,
        val prepare: suspend (FakeSyncServer, TestDevice) -> suspend () -> Unit,
    )

    private suspend fun paused(server: FakeSyncServer, a: TestDevice): String {
        server.failStageUploads = 1_000
        assertIs<E2eeTransitionPhase.Paused>(a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Standard)))
        server.failStageUploads = 0
        return a.journalRows().keys.single()
    }

    private fun op(block: suspend () -> Unit): suspend () -> Unit = block

    private val cases = listOf(
        Case("start", true, { _, l -> l.startsWith("POST") && l.endsWith("/me/e2ee/transitions") }) { _, a ->
            op { a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Standard)) }
        },
        Case("source", false, { _, l -> l.startsWith("GET") && l.endsWith("/source") }) { _, a ->
            op { a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Standard)) }
        },
        Case("records", false, { _, l -> l.startsWith("POST") && l.endsWith("/records") }) { _, a ->
            op { a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Standard)) }
        },
        Case("commit", true, { _, l -> l.startsWith("POST") && l.endsWith("/commit") }) { _, a ->
            op { a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Standard)) }
        },
        Case("status read while settling", true, { s, l -> l == "GET /api/v1/me/e2ee" && s.transitions("alice").any { it.state == "committed" } }) { _, a ->
            op { a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Standard)) }
        },
        Case("query on resume", false, { _, l -> l.startsWith("GET") && "/transitions/" in l && !l.endsWith("/source") }) { s, a ->
            paused(s, a)
            op { a.service.e2ee.resumeTransition() }
        },
        Case("abort", false, { _, l -> l.startsWith("DELETE") }) { s, a ->
            val id = paused(s, a)
            op { a.service.e2ee.abortTransition(id) }
        },
        Case("status read for a missing transition", true, { s, l -> l == "GET /api/v1/me/e2ee" && s.transitions("alice").isEmpty() }) { s, a ->
            s.loseNextCommitResponse = true
            s.afterCommit = { s.transitionDown = true }
            a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Standard))
            s.afterCommit = null
            s.transitionDown = false
            s.purgeClosedTransitions("alice") // thirty days later
            op { a.service.e2ee.resumeTransition() }
        },
        Case("reset", true, { _, l -> l.startsWith("POST") && l.endsWith("/reset") }) { _, a ->
            a.service.e2ee.enable(E2eeMode.Standard)
            val confirmation = a.service.e2ee.prepareReset()
            op { a.service.e2ee.reset(confirmation) }
        },
    )

    /** At the first request [matches] says true, another account signs in; [operation] is the work that was running. */
    private suspend fun CoroutineScope.switchDuring(
        server: FakeSyncServer,
        a: TestDevice,
        case: Case,
        operation: suspend () -> Unit,
    ) {
        var signIn: Job? = null
        server.onRequest = { label ->
            if (case.matches(server, label) && signIn == null) {
                server.onRequest = null
                signIn = launch(Dispatchers.Default) {
                    a.service.logout()
                    a.signIn(register = true, user = "bob")
                }
                // A request outside the user's lock is overtaken by the sign-in; one inside it by the sign-in that waits for the lock.
                if (!case.underLock) runBlocking { signIn?.join() }
            }
        }
        runCatching { operation() }
        server.onRequest = null
        assertNotEquals(null, signIn, "${case.name}: the request was made")
        withTimeout(20_000) { signIn?.join() }
    }

    /** What the server handles first: the request of the transition, or the sign-in that ends the session the request was made in. */
    private enum class First { Request, SignIn }

    /**
     * At the first request [matches] says true, the same account signs in again, and the server handles the two in the order [first]
     * says. A sign-in made while the request holds the user's lock is answered by the server and then waits for the lock; any other
     * one goes all the way before the request's answer arrives. Returns how [operation] ended.
     */
    private suspend fun CoroutineScope.signInAgainDuring(
        server: FakeSyncServer,
        a: TestDevice,
        case: Case,
        first: First,
        operation: suspend () -> Unit,
    ): Result<Unit> {
        val answered = CompletableDeferred<Unit>()
        var reached: String? = null
        var signIn: Job? = null
        fun signInAgain() {
            val job = launch(Dispatchers.Default) { a.signIn(register = false) }
            signIn = job
            runBlocking { withTimeout(20_000) { if (case.underLock) answered.await() else job.join() } }
        }
        server.onRequest = { label ->
            if (reached == null && case.matches(server, label)) {
                reached = label
                if (first == First.SignIn) signInAgain()
            }
        }
        server.onResponse = { label ->
            if (label == "POST /api/v1/auth/login") answered.complete(Unit)
            if (label == reached && signIn == null) signInAgain()
        }
        val outcome = runCatching { operation() }
        server.onRequest = null
        server.onResponse = null
        assertNotEquals(null, signIn, "${case.name}: the request was made")
        withTimeout(20_000) { signIn?.join() }
        return outcome
    }

    @Test
    fun anotherAccountSigningInAtAnyRequestOfATransitionWritesNothingForIt() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        for (case in cases) {
            val server = FakeSyncServer()
            val a = syncedAccount(server)
            try {
                val operation = case.prepare(server, a)
                switchDuring(server, a, case, operation)

                val bob = a.userId()
                assertEquals("account-bob", bob, case.name)
                assertTrue(a.journalRows().isEmpty(), "${case.name}: no journal row for bob")
                assertFalse(a.hasAnyKey(), "${case.name}: no key for bob")
                assertEquals(emptyList(), server.transitions("bob"), case.name)
                assertTrue(a.localOnly().isEmpty(), case.name)
                assertNull(a.store.unverified(), case.name)
                assertEquals(E2eeTransitionPhase.Idle, a.phase(), "${case.name}: nothing leaked into bob's screen")
                assertTrue(a.state() !is E2eeState.Unlocked, case.name)
                assertTrue(a.store.meta("e2ee_enc").let { it == null || it == "none" }, "${case.name}: bob is not marked encrypted")
            } finally {
                a.close()
            }
        }
    }

    @Test
    fun theSameAccountSigningInAgainAtAnyRequestKeepsTheJournalAndGoesOnFromIt() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        for (case in cases.filter { it.name != "reset" }) for (first in First.entries) {
            val name = "${case.name}, ${first.name} first"
            val server = FakeSyncServer()
            val a = syncedAccount(server, InMemorySyncInstallationIdStore())
            try {
                val operation = case.prepare(server, a)
                val outcome = signInAgainDuring(server, a, case, first, operation)

                if (case.name == "start" && first == First.SignIn) {
                    // The server refused the start (its session had ended): it never happened, nothing of it is kept, and it can be made again.
                    assertTrue(outcome.isFailure, name)
                    assertTrue(server.transitions("alice").isEmpty(), name)
                    assertTrue(a.journalRows().isEmpty(), name)
                    assertTrue(a.pendingKeys().isEmpty(), name)
                    a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Standard))
                } else {
                    // Whatever the in-flight request did on the server, the journal is the account's and the next resume finishes the job.
                    a.service.e2ee.resumeTransition()
                }
                if (case.name != "abort") {
                    assertEquals("e2ee", server.encryption("alice"), name)
                    assertEquals(E2eeState.Unlocked(1, E2eeMode.Standard), a.service.e2ee.refresh(), name)
                    assertTrue(server.transitions("alice").size <= 1, "$name: still one transition")
                    assertEquals(setOf(1L), a.activeEpochs(), name)
                    assertTrue(a.pendingKeys().isEmpty(), "$name: the pending key was adopted")
                }
            } finally {
                a.close()
            }
        }
    }

    @Test
    fun aLateAbortOfAnEarlierSignInNeverTouchesTheTransitionStartedAfterIt() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            server.failStageUploads = 1_000
            assertIs<E2eeTransitionPhase.Paused>(a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Standard)))
            val first = a.journalRows().keys.single()
            server.failStageUploads = 0
            // The abort is held at the server; meanwhile this account signs out, signs in again and starts another transition.
            val release = kotlinx.coroutines.CompletableDeferred<Unit>()
            val reached = kotlinx.coroutines.CompletableDeferred<Unit>()
            server.onResponse = { label ->
                if (label.startsWith("DELETE") && reached.complete(Unit)) {
                    server.onResponse = null
                    runBlocking { release.await() }
                }
            }
            val abort = launch(Dispatchers.Default) { runCatching { a.service.e2ee.abortTransition(first) } }
            reached.await()
            a.service.logout()
            a.signIn(register = false)
            server.failStageUploads = 1_000
            val second = a.service.e2ee.prepareTransition(E2eeMode.Standard)
            assertIs<E2eeTransitionPhase.Paused>(a.service.e2ee.startTransition(second))
            val newId = a.journalRows().keys.single()
            assertNotEquals(first, newId)
            release.complete(Unit)
            abort.join()

            assertEquals(setOf(newId), a.journalRows().keys, "the other transition is still there")
            assertEquals("staging", a.openTransitionStage())
            assertEquals(setOf(newId), a.pendingKeys().keys, "and so is its key")
            assertEquals("staging", server.transitions("alice").first { it.id == newId }.state)
        } finally {
            a.close()
        }
    }
}
