package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.crypto.SodiumPrimitives
import dev.shinsou.kmp.crypto.e2ee.Base64Url
import dev.shinsou.kmp.sync.v3.e2ee.E2eeHandoffAbort
import dev.shinsou.kmp.sync.v3.e2ee.E2eeHandoffSession
import dev.shinsou.kmp.sync.v3.e2ee.E2eeHandoffStatus
import dev.shinsou.kmp.sync.v3.e2ee.E2eeLevelPin
import dev.shinsou.kmp.sync.v3.e2ee.E2eeMode
import dev.shinsou.kmp.sync.v3.e2ee.E2eeState
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive

private fun forgedNone(epoch: Long) = """{"encryption":"none","epoch":$epoch,"keyring":null,"keyringVersion":9,"lastResetEpoch":$epoch}"""

/** Social writes, confirming on an old server, the level records and the device hand-off (ADR-0015 §3.1, §5.4). */
class SyncV3ReviewFixesTest {
    private fun encrypted(mode: E2eeMode = E2eeMode.Standard, block: suspend (FakeSyncServer, TestDevice) -> Unit) = runBlocking<Unit> {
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

    // ---- social writes --------------------------------------------------------------------------

    private val social = listOf("/reviews", "/review", "/replies", "/shares", "/votes", "/helpful", "/reports")

    private fun FakeSyncServer.socialWrites(): List<String> =
        requests.filter { request -> !request.startsWith("GET ") && social.any { it in request } }

    private fun TestDevice.socialCalls(): List<Pair<String, suspend () -> Result<*>>> = listOf(
        "review" to suspend { service.writeReview("work", 5, "good", false) },
        "share" to suspend { service.shareWork("work", "bob", "") },
        "accept" to suspend { service.acceptShare("share") },
        "dismiss" to suspend { service.dismissShare("share") },
        "delete share" to suspend { service.deleteShare("share") },
        "delete review" to suspend { service.deleteReview("work") },
        "vote" to suspend { service.setHelpful("review", true) },
        "reply" to suspend { service.writeReply("review", "hi") },
        "delete reply" to suspend { service.deleteReply("reply") },
        "report" to suspend { service.reportReview("review", "spam", "") },
        "report reply" to suspend { service.reportReply("reply", "spam", "") },
    )

    @Test
    fun aReviewIsNotSentWhenTheUploadBeforeItFindsTheDowngrade() = encrypted { server, a ->
        a.repository.createCategory("PrivateShelf")
        server.rawE2eeStatusBody = forgedNone(1) // not read yet: the upload before the review is what finds it

        assertTrue(a.service.writeReview("work", 5, "good", false).isFailure)

        assertEquals(emptyList(), server.socialWrites())
    }

    @Test
    fun noSocialWriteLeavesWhileTheAccountIsPaused() = encrypted { server, a ->
        server.rawE2eeStatusBody = forgedNone(1)
        assertTrue(!a.sync())

        for ((name, call) in a.socialCalls()) assertTrue(call().isFailure, name)

        assertEquals(emptyList(), server.socialWrites())
    }

    @Test
    fun theRetryAfterATokenRefreshAsksTheStateAgain() = encrypted { server, a ->
        for ((name, call) in a.socialCalls()) {
            server.rawE2eeStatusBody = null
            a.service.e2ee.refresh()
            server.requests.clear()
            server.onRequest = { label ->
                if (!label.startsWith("GET ") && social.any { it in label }) {
                    server.onRequest = null
                    server.rawE2eeStatusBody = forgedNone(1)
                    runBlocking { a.service.e2ee.refresh() }
                    server.expireAccessTokens()
                }
            }

            assertTrue(call().isFailure, name)

            assertEquals(1, server.socialWrites().size, "$name: the retry is not sent: ${server.socialWrites()}")
        }
    }

    /** The mark the stream's `e2ee_transition` leaves is the one a failed read leaves: what was read before no longer counts. */
    @Test
    fun aSocialWriteReadsAnOutdatedStateAgainFirst() = encrypted { server, a ->
        server.loseResponse = { label -> label == "GET /api/v1/me/e2ee" }
        assertTrue(runCatching { a.service.e2ee.refresh() }.isFailure)
        server.loseResponse = null
        assertIs<E2eeState.Unlocked>(a.state(), "the published state is still the earlier one")
        server.rawE2eeStatusBody = forgedNone(1)

        assertTrue(a.service.writeReply("review", "hi").isFailure)

        assertIs<E2eeState.DowngradeSuspected>(a.state())
        assertEquals(emptyList(), server.socialWrites())
    }

    @Test
    fun theDisclosureRetriedAfterATokenRefreshAsksTheStateAgain() = encrypted(E2eeMode.Blinded) { server, a ->
        val hash = assertNotNull(a.service.shareableWork(a.repository.currentSnapshot.mangas.first { it.favorite }))
        server.requests.clear()
        server.onRequest = { label ->
            if ("/works/disclose" in label) {
                server.onRequest = null
                server.rawE2eeStatusBody = forgedNone(1)
                runBlocking { a.service.e2ee.refresh() }
                server.expireAccessTokens()
            }
        }

        assertTrue(a.service.shareWork(hash, "someone", "hi", confirmDisclosure = true).isFailure)

        assertEquals(1, server.requests.count { "/works/disclose" in it }, "the retry is not sent: ${server.requests}")
        assertEquals(emptySet(), server.disclosedHashes("alice"))
        assertEquals(emptyList(), server.socialWrites())
    }

    // ---- confirming on a server that no longer has the endpoint ----------------------------------

    @Test
    fun confirmingOnAnOldServerWithoutSigningOutResumesSync() = encrypted { server, a ->
        server.forceEncryption("alice", "none")
        server.legacyServer = true
        val pushes = server.pushAttempts.size
        assertTrue(!a.sync())
        assertTrue(!a.sync())
        assertEquals(pushes, server.pushAttempts.size, "nothing before the user confirms")

        a.confirmDowngrade()

        assertEquals(E2eeState.Off, a.state())
        assertTrue(a.sync(), a.store.meta("last_error").orEmpty())
        assertTrue(a.activeEpochs().isEmpty())
        a.restart().start()
        assertTrue(a.sync(), a.store.meta("last_error").orEmpty())
        assertEquals(E2eeState.Off, a.state())
    }

    // ---- the level records ------------------------------------------------------------------------

    @Test
    fun aUserIdWithASeparatorStillCountsForItsServerAndNoOther() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val a = TestDevice(FakeSyncServer(), "A")
        try {
            val pin = E2eeLevelPin(a.store, a.keyStore())
            pin.accept("https://a.com", "x|y", "e2ee")
            pin.accept("https://a.com:8443", "big", "e2ee_blinded")
            pin.accept("https://a.com|z", "pipe", "e2ee_blinded")

            assertEquals(E2eeMode.Standard, pin.recorded("https://a.com", "new")?.mode)
            assertEquals(E2eeMode.Blinded, pin.recorded("https://a.com:8443", "new")?.mode)
            assertEquals(E2eeMode.Blinded, pin.recorded("https://a.com|z", "new")?.mode)
            assertEquals(E2eeMode.Blinded, pin.recorded("https://a.com|z", "pipe")?.mode)
            assertNull(pin.recorded("https://a.co", "new"))
        } finally {
            a.close()
        }
    }

    private suspend fun TestDevice.signInAs(user: String, register: Boolean = false) {
        service.logout()
        signIn(register = register, user = user)
    }

    @Test
    fun aNoneConfirmedUnderOneNameIsNotTakenForAnotherName() = encrypted { server, a ->
        a.signInAs("mx", register = true)
        assertTrue(!a.sync())
        a.confirmDowngrade()
        assertTrue(a.sync())
        // The same account under the same name (in any case) is not asked again, also after a restart.
        server.loginAliases["MX"] = "mx"
        a.signInAs("MX ")
        a.restart().start()
        assertTrue(a.sync(), a.store.meta("last_error").orEmpty())

        server.loginAliases["carol"] = "mx" // the server hands the confirmed userId to another sign-in
        val pushes = server.pushAttempts.size
        a.signInAs("carol")
        assertTrue(!a.sync())
        assertTrue(assertIs<E2eeState.DowngradeSuspected>(a.state()).fromOtherAccount)
        assertEquals(pushes, server.pushAttempts.size, "nothing is sent")

        a.confirmDowngrade()
        assertTrue(a.sync())
        a.restart().start()
        assertTrue(a.sync(), "not asked again")
    }

    @Test
    fun aNoneRecordWithoutANameAndASignInWithoutOneAreStillAccepted() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val a = TestDevice(FakeSyncServer(), "A")
        try {
            val pin = E2eeLevelPin(a.store, a.keyStore())
            pin.accept("https://a.com", "secret", "e2ee_blinded")
            a.store.setMeta("e2ee.pin.https://a.com|old", "none")
            a.store.setMeta("login_name", "anyone")
            assertNull(pin.recorded("https://a.com", "old"), "an earlier version's record")
            a.store.setMeta("login_name", "mx")
            pin.accept("https://a.com", "named", "none")
            a.store.setMeta("login_name", null) // a passkey sign-in types no name
            assertNull(pin.recorded("https://a.com", "named"))
            a.store.setMeta("login_name", "carol")
            assertEquals(E2eeMode.Blinded, pin.recorded("https://a.com", "named")?.mode)
        } finally {
            a.close()
        }
    }

    // ---- device hand-off ----------------------------------------------------------------------

    private class Pair2(val server: FakeSyncServer, val old: TestDevice, val new: TestDevice)

    private fun handoff(configure: (TestDevice, TestDevice) -> Unit = { _, _ -> }, block: suspend Pair2.() -> Unit) = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val old = syncedAccount(server)
        val new = TestDevice(server, "B")
        try {
            configure(old, new)
            old.restart()
            old.signIn()
            old.service.e2ee.enable(E2eeMode.Standard)
            new.restart()
            new.signIn()
            assertIs<E2eeState.Locked>(new.service.e2ee.refresh())
            Pair2(server, old, new).block()
        } finally {
            old.close()
            new.close()
        }
    }

    private suspend fun Pair2.respond() = old.service.e2ee.respondHandoff(old.service.e2ee.pendingHandoffs().single())

    private fun assertWiped(session: E2eeHandoffSession) = assertContentEquals(ByteArray(32), session.keys.privateKey)

    private fun random32() = Base64Url.encode(SodiumPrimitives.randomBytes(32))

    private fun Pair2.loseAnswerOf(suffix: String) {
        server.loseResponse = { it.endsWith(suffix) }
    }

    @Test
    fun aLostAnswerToTheResponseStillCompletes() = handoff {
        val request = new.service.e2ee.requestHandoff()
        loseAnswerOf("/respond")
        val approval = respond()
        server.loseResponse = null

        val n = assertIs<E2eeHandoffStatus.Compare>(new.service.e2ee.checkHandoff(request)).sas
        assertEquals(n, assertIs<E2eeHandoffStatus.Compare>(old.service.e2ee.checkHandoff(approval)).sas)
        assertEquals(E2eeHandoffStatus.Delivered, old.service.e2ee.confirmHandoff(approval))
        assertEquals(E2eeHandoffStatus.Unlocked, new.service.e2ee.confirmHandoff(request))
    }

    @Test
    fun aLostAnswerWithAnotherResponseOnTheServerAborts() = handoff {
        new.service.e2ee.requestHandoff()
        loseAnswerOf("/respond")
        val approval = respond()
        server.loseResponse = null
        server.tamperHandoff = { _, _, state -> state.copy(responder = state.responder?.copy(publicKey = random32())) }

        assertEquals(E2eeHandoffStatus.Aborted(E2eeHandoffAbort.Mismatch), old.service.e2ee.checkHandoff(approval))
        assertWiped(approval)
    }

    @Test
    fun aResponseThatNeverArrivedIsCancelledOnBothSides() = handoff {
        val request = new.service.e2ee.requestHandoff()
        loseAnswerOf("/respond")
        val approval = respond()
        server.loseResponse = null
        server.tamperHandoff = { _, _, state -> state.copy(status = "pending", responder = null) }

        assertEquals(E2eeHandoffStatus.Cancelled, old.service.e2ee.checkHandoff(approval))
        assertWiped(approval)
        assertEquals("cancelled", server.handoffStatus("alice", request.id))
    }

    @Test
    fun aLostAnswerToTheDeliveryStillCompletes() = handoff {
        val request = new.service.e2ee.requestHandoff()
        val approval = respond()
        assertIs<E2eeHandoffStatus.Compare>(new.service.e2ee.checkHandoff(request))
        assertIs<E2eeHandoffStatus.Compare>(old.service.e2ee.checkHandoff(approval))
        loseAnswerOf("/deliver")
        assertTrue(runCatching { old.service.e2ee.confirmHandoff(approval) }.isFailure)
        server.loseResponse = null

        assertEquals(E2eeHandoffStatus.Delivered, old.service.e2ee.checkHandoff(approval))
        assertEquals(E2eeHandoffStatus.Unlocked, new.service.e2ee.confirmHandoff(request))
    }

    @Test
    fun theKeysAreWipedAtTheDeadlineWithoutAnyFurtherCheck() {
        var now = 0L
        val waits = Channel<Pair<Long, CompletableDeferred<Unit>>>(Channel.UNLIMITED)
        val virtual: (TestDevice) -> Unit = { device ->
            device.monotonic = { now }
            device.handoffWait = { millis ->
                val gate = CompletableDeferred<Unit>()
                waits.send(millis to gate)
                gate.await()
            }
        }
        handoff({ old, new -> virtual(old); virtual(new) }) {
            val request = new.service.e2ee.requestHandoff()
            val first = withTimeout(10_000) { waits.receive() }
            val approval = respond()
            val second = withTimeout(10_000) { waits.receive() }
            assertEquals(600_000L, first.first)
            assertEquals(false, request.keys.privateKey.all { it == 0.toByte() })

            now += 600_000
            first.second.complete(Unit)
            second.second.complete(Unit)

            withTimeout(10_000) {
                while (listOf(request, approval).any { session -> session.keys.privateKey.any { it != 0.toByte() } }) delay(10)
            }
            assertEquals(E2eeHandoffStatus.Expired, old.service.e2ee.checkHandoff(approval))
        }
    }

    @Test
    fun theOldDeviceKeepsNoLongerThanTheRequestHasLeft() {
        val waits = Channel<Long>(Channel.UNLIMITED)
        handoff({ old, _ -> old.handoffWait = { waits.send(it); CompletableDeferred<Unit>().await() } }) {
            // (What the server says the request has left, the longest the old device may keep it.)
            val cases = listOf(60_000L to 60_000L, -5_000L to 600_000L, 3_600_000L to 600_000L)
            for ((left, limit) in cases) {
                val request = new.service.e2ee.requestHandoff()
                server.tamperHandoffList = { list -> list.map { it.copy(expiresAt = JsonPrimitive(System.currentTimeMillis() + left)) } }
                val approval = respond()
                val waited = withTimeout(10_000) { waits.receive() }
                assertTrue(waited in (limit - 10_000)..limit, "left=$left waited=$waited")
                old.service.e2ee.cancelHandoff(approval)
                new.service.e2ee.cancelHandoff(request)
            }
        }
    }

    @Test
    fun aSessionThatNeverReachesTheScreenIsReleased() = handoff {
        val request = new.service.e2ee.requestHandoff()
        val offer = old.service.e2ee.pendingHandoffs().single()
        val work = CompletableDeferred<kotlinx.coroutines.Job>()
        server.onResponse = { label ->
            if (label.endsWith("/respond")) runBlocking { work.await().cancel() }
        }
        val job = kotlinx.coroutines.CoroutineScope(Dispatchers.Default).launch { old.service.e2ee.respondHandoff(offer) }
        work.complete(job)
        job.join()
        server.onResponse = null

        withTimeout(10_000) { while (server.handoffStatus("alice", request.id) != "cancelled") delay(10) }
    }
}
