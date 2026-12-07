package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.crypto.SodiumPrimitives
import dev.shinsou.kmp.sync.v3.e2ee.E2eeMode
import dev.shinsou.kmp.sync.v3.e2ee.E2eePauseReason
import dev.shinsou.kmp.sync.v3.e2ee.E2eeRejectionReason
import dev.shinsou.kmp.sync.v3.e2ee.E2eeState
import dev.shinsou.kmp.sync.v3.e2ee.E2eeTransitionPhase
import dev.shinsou.kmp.sync.v3.e2ee.E2eeTransitionSummary
import dev.shinsou.kmp.sync.v3.e2ee.EpochConflictException
import dev.shinsou.kmp.sync.v3.e2ee.MAX_SPLIT_REQUESTS
import dev.shinsou.kmp.sync.v3.e2ee.MAX_SUPPLEMENT_ROUNDS
import dev.shinsou.kmp.sync.v3.passkey.AuthCodeResult
import dev.shinsou.kmp.sync.v3.passkey.PasskeyAuthRequest
import dev.shinsou.kmp.sync.v3.passkey.PasskeyAuthenticator
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonUnquotedLiteral
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * What the sixth review round fixed around the edges of the transition, and the server behaviour the fake now plays (stale or repeated
 * resets are never 403, a push whose session was lost while it waited gets 401, absurd numbers are refused, 410 means "read the state
 * first"): a budget for the bisection of a refused upload (M12), the passkey hand-off pinned to its sign-in (H6), a failed sign-in
 * that leaves the previous session whole, and the question about a record asked once as a whole record (H1).
 */
class SyncV3E2eeServerBehaviorTest {
    private class StoppedException : RuntimeException("stopped here")

    // ---- the fake plays what the service does now ---------------------------------------------------------------------

    @Test
    fun aStaleResetIsAnEpochConflictNotAReauthenticationRequest() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        val b = plainDevice(server, "B", register = false)
        try {
            val recovery = a.service.e2ee.enable(E2eeMode.Standard)
            val confirmation = a.service.e2ee.prepareReset()
            unlockWith(b, recovery)
            b.service.e2ee.rotate()
            server.requireReauth = true // a reset that really deletes would ask; this one is stale

            assertFailsWith<dev.shinsou.kmp.sync.v3.e2ee.E2eeResetConfirmationStaleException> { a.service.e2ee.reset(confirmation) }

            assertEquals(2L, server.epoch("alice"))
            assertEquals(listOf(1L), server.resetRequests)
        } finally {
            a.close()
            b.close()
        }
    }

    @Test
    fun aPushWhoseSessionWasLostWhileItWaitedForTheLockGetsA401AndIsSentAgainWithAFreshToken() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            a.favorite(2)
            server.sessionLostInPush = true
            val pushes = server.pushCount

            assertTrue(a.sync())

            assertTrue(server.pushCount >= pushes + 2, "the first push got its 401, the second went through")
            assertEquals(3, libraryKeys(server).size)
        } finally {
            a.close()
        }
    }

    @Test
    fun aNumberWhoseExpansionIsAbsurdIsRefusedAsAnInvalidRecordByAPush() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val api = SyncApi(server.client())
        val session = api.register(server.baseUrl, WireRegisterRequest("carol", "password-123", null, null, null, WireDeviceInfo("C", "desktop", "test")))
        val request = WirePushRequest(
            "batch-1", 0, emptyList(),
            listOf(
                WirePushRecord(
                    kind = SyncKinds.SETTING, key = "reader.zoom", fields = JsonObject(mapOf("value" to JsonUnquotedLiteral("1e20000"))),
                    clocks = mapOf("value" to "1700000000100:0:devA"), deleted = WireDeleted(false, "1700000000100:0:devA"),
                ),
                WirePushRecord(
                    kind = SyncKinds.SETTING, key = "reader.zoom2", fields = JsonObject(mapOf("value" to JsonUnquotedLiteral("1e3"))),
                    clocks = mapOf("value" to "1700000000100:0:devA"), deleted = WireDeleted(false, "1700000000100:0:devA"),
                ),
            ),
        )

        val response = api.push(server.baseUrl, session.accessToken, request, "none:0")

        assertEquals("rejected:invalid_record", response.results.first().result)
        assertNotEquals("rejected:invalid_record", response.results.last().result)
    }

    @Test
    fun aGoneAnswerForANewerEpochReadsTheStateFirstAndNeverPullsFromZeroOnAnAccountItCannotOpen() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        val b = plainDevice(server, "B", register = false)
        try {
            assertTrue(b.sync())
            server.checkEpochHeader = false // a server that does not tell a device its state is stale: only the 410 does
            b.service.e2ee.enable(E2eeMode.Standard)
            b.close() // its own follow-up sync is not what is looked at
            kotlinx.coroutines.delay(300)
            val before = server.requests.size

            assertTrue(a.service.runAutomaticCycleForTest().not(), "this device cannot open the account now")

            val made = server.requests.drop(before).filter { "/sync/changes" in it || "/me/e2ee" in it }
            assertEquals(listOf("GET /api/v1/sync/changes", "GET /api/v1/me/e2ee"), made, "the 410 first, then the state is read, and no pull from zero")
            assertTrue(a.state() is E2eeState.Locked)
            assertEquals(2, a.favorites().size)
        } finally {
            a.close()
            b.close()
        }
    }

    // ---- M12: the bisection of a refused upload has a budget ---------------------------------------------------------------

    @Test
    fun aHundredsOfRefusedDescriptorsAreLocatedWithinABoundedNumberOfRequestsAndNothingInnocentIsReportedAsRefused() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            a.service.e2ee.enable(E2eeMode.Blinded)
            repeat(400) { a.seedLibrary(workOf("bad$it", "Bad $it")) }
            assertTrue(a.sync())
            server.refuseWorkTitlePrefix = "Bad "
            val uploads = server.transitionCalls.count { it == "stage" }

            val phase = a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Standard))

            val used = server.transitionCalls.count { it == "stage" } - uploads
            val bound = (MAX_SUPPLEMENT_ROUNDS + 1) * (MAX_SPLIT_REQUESTS + 1) + 2 * (MAX_SUPPLEMENT_ROUNDS + 1)
            assertTrue(used <= bound, "$used requests, at most $bound")
            // Not every culprit could be located within the budget. What was located is put in front of the user first (the culprits are persisted,
            // so deciding on them and continuing goes forward, ADR-0015 §11.14, item 9); nobody was told an innocent record was refused.
            val needsDecision = assertIs<E2eeTransitionPhase.NeedsDecision>(phase)
            assertTrue(needsDecision.report.items.isNotEmpty())
            assertTrue(needsDecision.report.items.all { item -> a.store.loadRecord(item.kind, item.localKey ?: item.key)?.workJson.orEmpty().contains("Bad ") })
            assertEquals(needsDecision.report.items.size, a.journalRows().keys.sumOf { id -> a.store.journalQueries.rejectionsOf(id).executeAsList().size })
            assertEquals("staging", server.stagingTransition("alice")?.state)

            // Deciding and continuing goes forward: the located ones are not found again, what was not located gets a bisection of its own.
            var decisions = 0
            var current: E2eeTransitionPhase = needsDecision
            while ((current is E2eeTransitionPhase.NeedsDecision || current is E2eeTransitionPhase.Paused) && decisions < 30) {
                decisions++
                current = if (current is E2eeTransitionPhase.NeedsDecision) {
                    a.service.e2ee.resolveRejections(omit = true)
                } else {
                    checkNotNull(a.service.e2ee.resumeTransition())
                }
            }
            assertIs<E2eeTransitionPhase.Finalized>(current, "after $decisions steps")
            assertEquals(400, (current as E2eeTransitionPhase.Finalized).summary.omittedRecords, "every culprit, and only the culprits, was left out")
        } finally {
            a.close()
        }
    }

    // ---- H6: the passkey hand-off belongs to the sign-in it started under ----------------------------------------------------

    @Test
    fun aPasskeyHandOffDoesNotSendTheTokenOfAnotherSignInAndAppliesNothingToIt() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val browser = FakePasskeyBrowser(server)
        lateinit var device: TestDevice
        // The browser step takes a while: while it runs, another account signs in on this device.
        val authenticator = object : PasskeyAuthenticator {
            override val supported: Boolean = true

            override suspend fun authorize(request: PasskeyAuthRequest): AuthCodeResult {
                val result = browser.authorize(request)
                device.service.logout()
                device.signIn(register = true, user = "bob")
                return result
            }
        }
        device = TestDevice(server, "A", passkeyAuthenticator = authenticator).also { it.signIn(register = true) }
        try {
            val outcome = device.service.passkeys.reauthWithPasskey()

            assertTrue(outcome.isFailure, "the hand-off was for alice's sign-in")
            assertTrue(server.tokenExchanges.isEmpty(), "no exchange went out under bob's token")
            assertEquals("account-bob", device.userId())
        } finally {
            device.close()
        }
    }

    // ---- a failed sign-in leaves the previous session whole ------------------------------------------------------------------

    @Test
    fun aSignInThatCannotWriteItsTokensLeavesTheCurrentSessionAndItsDataAsTheyWere() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            val generation = a.service.sessionTokensForTest.currentGeneration
            a.keyValues.beforePut = { key -> if (key.startsWith("sync.v3.session.")) throw StoppedException() }

            val failed = runCatching { a.signIn(register = true, user = "bob") }
            a.keyValues.beforePut = null

            assertTrue(failed.isFailure)
            assertEquals("account-alice", a.userId())
            assertEquals(2, a.favorites().size)
            assertTrue(a.store.recordKeys(SyncKinds.LIBRARY).isNotEmpty(), "alice's sync data was not cleared")
            assertEquals(generation, a.service.sessionTokensForTest.currentGeneration)
            a.favorite(2)
            assertTrue(a.sync(), "alice's session still works")
        } finally {
            a.close()
        }
    }

    @Test
    fun anIdentityThatFailsHalfWayRollsBackItsWritesAndTheTokensAreTheOldOnes() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            val tokens = a.service.sessionTokensForTest
            val generation = tokens.currentGeneration
            val access = tokens.cachedAccessToken
            val keys = a.store.recordKeys(SyncKinds.LIBRARY)
            val slot = a.store.meta(SyncV3Service.META_SESSION_SLOT)

            assertFailsWith<StoppedException> {
                tokens.replaceSession(
                    WireSession("new-access", 1L, "new-refresh", WireUser("someone-else", "bob"), WireDevice("d", "s", "n")),
                    commitIdentity = {
                        a.store.clearAll()
                        a.store.setMeta(SyncV3Service.META_USER_ID, "someone-else")
                        throw StoppedException()
                    },
                    afterCommit = {},
                )
            }

            assertEquals(generation, tokens.currentGeneration)
            assertEquals(access, tokens.cachedAccessToken)
            assertEquals(keys, a.store.recordKeys(SyncKinds.LIBRARY))
            assertEquals("account-alice", a.userId())
            assertEquals(slot, a.store.meta(SyncV3Service.META_SESSION_SLOT), "the pointer did not move: the transaction is the commit point")
            assertEquals(access, a.storedAccessToken())
            assertTrue(a.sync())
        } finally {
            a.close()
        }
    }

    // ---- H1 end to end: one question for a whole record ---------------------------------------------------------------------

    @Test
    fun aRecordWithAnInvalidWorkAndAnUnreadableFieldIsAskedOnceAsAWholeRecordAndLeftOutAsOne() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            a.service.e2ee.enable(E2eeMode.Blinded)
            assertTrue(a.sync())
            val known = server.accountRecords("alice").keys
            a.seedLibrary(workOf("bad", "Bad cover", cover = "http://insecure.example/cover.jpg"))
            assertTrue(a.sync())
            val bad = (server.accountRecords("alice").keys - known).single()
            server.tamperField("alice", bad.first, bad.second, server.accountRecords("alice").getValue(bad).fields.keys.first { it != "ident" })

            val phase = a.service.e2ee.startTransition(a.service.e2ee.prepareTransition(E2eeMode.Standard))

            assertIs<E2eeTransitionPhase.NeedsDecision>(phase)
            val item = phase.report.items.single()
            assertTrue(item.fields.isEmpty(), "the whole record, once")
            assertEquals(E2eeRejectionReason.Rejected, item.reason)
            assertEquals(E2eeTransitionPhase.Finalized(E2eeTransitionSummary(1, 0, 0)), a.service.e2ee.resolveRejections(omit = true))
        } finally {
            a.close()
        }
    }

    @Test
    fun aDraftIsNotStartedAfterTheAccountMovedOnAndAnEpochConflictIsNotAnAbort() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            val draft = a.service.e2ee.prepareTransition(E2eeMode.Standard)
            server.forceEncryption("alice", "e2ee")

            assertFailsWith<EpochConflictException> { a.service.e2ee.startTransition(draft) }

            assertTrue(a.hasAnyKey().not())
            assertTrue(a.journalRows().isEmpty())
        } finally {
            a.close()
        }
    }
}
