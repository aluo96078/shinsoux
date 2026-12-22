package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.crypto.SodiumPrimitives
import dev.shinsou.kmp.crypto.e2ee.Base64Url
import dev.shinsou.kmp.crypto.e2ee.E2ee
import dev.shinsou.kmp.crypto.e2ee.HandoffTranscript
import dev.shinsou.kmp.sync.v3.e2ee.E2eeHandoffAbort
import dev.shinsou.kmp.sync.v3.e2ee.E2eeHandoffSession
import dev.shinsou.kmp.sync.v3.e2ee.E2eeHandoffStatus
import dev.shinsou.kmp.sync.v3.e2ee.E2eeMode
import dev.shinsou.kmp.sync.v3.e2ee.E2eeState
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** Device hand-off v2 (e2ee.md §8, §10.6) against a relay that lies. */
class SyncV3HandoffTest {
    private val mismatch = E2eeHandoffStatus.Aborted(E2eeHandoffAbort.Mismatch)

    /** [old] is unlocked, [new] is locked, on the same account. */
    private class Pair2(val server: FakeSyncServer, val old: TestDevice, val new: TestDevice) {
        suspend fun request() = new.service.e2ee.requestHandoff()
        suspend fun respond() = old.service.e2ee.respondHandoff(old.service.e2ee.pendingHandoffs().single())
        suspend fun check(device: TestDevice, session: E2eeHandoffSession) = device.service.e2ee.checkHandoff(session)
        suspend fun newStatus(session: E2eeHandoffSession) = check(new, session)
        suspend fun oldStatus(session: E2eeHandoffSession) = check(old, session)
        fun sealed(session: E2eeHandoffSession) = server.handoffSealed("alice", session.id)

        /** Request, response and reveal: both now show digits. */
        suspend fun compared(): Triple<E2eeHandoffSession, E2eeHandoffSession, Pair<String, String>> {
            val request = request()
            val approval = respond()
            val n = assertIs<E2eeHandoffStatus.Compare>(newStatus(request)).sas
            val o = assertIs<E2eeHandoffStatus.Compare>(oldStatus(approval)).sas
            return Triple(request, approval, n to o)
        }

        fun assertStillLocked() {
            assertIs<E2eeState.Locked>(new.state())
            assertTrue(new.activeEpochs().isEmpty(), "no key was taken")
        }
    }

    private fun handoff(block: suspend Pair2.() -> Unit) = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val old = syncedAccount(server)
        val new = TestDevice(server, "B")
        try {
            old.service.e2ee.enable(E2eeMode.Standard)
            new.signIn()
            assertIs<E2eeState.Locked>(new.service.e2ee.refresh())
            Pair2(server, old, new).block()
        } finally {
            old.close()
            new.close()
        }
    }

    private fun assertWiped(session: E2eeHandoffSession) =
        assertContentEquals(ByteArray(32), session.keys.privateKey, "the one-time private key is wiped")

    private fun random32() = Base64Url.encode(SodiumPrimitives.randomBytes(32))

    // ---- both users confirm --------------------------------------------------------------------

    @Test
    fun nothingIsSentBeforeTheOldDeviceConfirmsAndNothingIsTakenBeforeTheNewOneDoes() = handoff {
        val (request, approval, sas) = compared()
        assertEquals(sas.first, sas.second)
        repeat(2) { oldStatus(approval) }
        assertNull(sealed(request), "no key leaves before the old device's user confirms")

        assertEquals(E2eeHandoffStatus.Delivered, old.service.e2ee.confirmHandoff(approval))
        assertWiped(approval)
        assertNotNull(sealed(request))
        repeat(2) { assertIs<E2eeHandoffStatus.Compare>(newStatus(request)) }
        assertStillLocked()

        assertEquals(E2eeHandoffStatus.Unlocked, new.service.e2ee.confirmHandoff(request))
        assertEquals(E2eeState.Unlocked(1, E2eeMode.Standard), new.state())
        assertWiped(request)
        assertEquals("cancelled", server.handoffStatus("alice", request.id), "the mailbox is destroyed once the key is taken")
    }

    @Test
    fun theNewDeviceMayConfirmFirst() = handoff {
        val (request, approval, _) = compared()
        assertIs<E2eeHandoffStatus.Confirmed>(new.service.e2ee.confirmHandoff(request))
        assertStillLocked()
        assertEquals(E2eeHandoffStatus.Delivered, old.service.e2ee.confirmHandoff(approval))
        assertEquals(E2eeHandoffStatus.Unlocked, newStatus(request))
    }

    @Test
    fun confirmingBeforeThereAreDigitsDoesNothing() = handoff {
        val request = request()
        assertEquals(E2eeHandoffStatus.Waiting, new.service.e2ee.confirmHandoff(request))
        val approval = respond()
        assertEquals(E2eeHandoffStatus.Waiting, old.service.e2ee.confirmHandoff(approval), "nothing revealed yet")
        // The digits appear with this very call: nobody has seen them yet, so it confirms nothing.
        assertIs<E2eeHandoffStatus.Compare>(new.service.e2ee.confirmHandoff(request))
        assertIs<E2eeHandoffStatus.Compare>(old.service.e2ee.confirmHandoff(approval))
        assertNull(sealed(request))
        assertEquals(E2eeHandoffStatus.Delivered, old.service.e2ee.confirmHandoff(approval))
        assertIs<E2eeHandoffStatus.Compare>(newStatus(request))
        assertStillLocked()
    }

    // ---- a lying relay: the digits differ or the run stops --------------------------------------

    @Test
    fun aRelayThatSwapsTheCommitmentAndTheRevealedKeyShowsDifferentDigits() = handoff {
        val fake = E2ee.newDeviceKeyPair()
        val rn = SodiumPrimitives.randomBytes(32)
        val commitment = E2ee.handoffCommitment(old.userId(), fake.publicKey, rn)
        server.tamperHandoffList = { list -> list.map { it.copy(commitment = commitment) } }
        server.tamperHandoff = { creator, _, state ->
            if (creator) state else state.copy(
                commitment = commitment,
                reveal = state.reveal?.let { WireHandoffReveal(Base64Url.encode(fake.publicKey), Base64Url.encode(rn)) },
            )
        }
        val (_, _, sas) = compared()
        assertNotEquals(sas.first, sas.second)
    }

    @Test
    fun aCommitmentSwappedOnlyInTheListStopsTheOldDevice() = handoff {
        val request = request()
        server.tamperHandoffList = { list -> list.map { it.copy(commitment = random32()) } }
        val approval = respond()
        assertIs<E2eeHandoffStatus.Compare>(newStatus(request))
        assertEquals(mismatch, oldStatus(approval))
        assertWiped(approval)
    }

    @Test
    fun aSwappedRevealedKeyFailsTheCommitmentOnTheOldDevice() = handoff {
        val request = request()
        val approval = respond()
        assertIs<E2eeHandoffStatus.Compare>(newStatus(request))
        server.tamperHandoff = { creator, _, state ->
            if (creator) state else state.copy(reveal = state.reveal?.copy(publicKey = random32()))
        }
        assertEquals(mismatch, oldStatus(approval))
        assertNull(sealed(request))
    }

    @Test
    fun aCommitmentSwappedForTheNewDeviceStopsIt() = handoff {
        val request = request()
        respond()
        server.tamperHandoff = { creator, _, state -> if (creator) state.copy(commitment = random32()) else state }
        assertEquals(mismatch, newStatus(request))
        assertWiped(request)
    }

    private fun swappedResponder(change: (WireHandoffRespond) -> WireHandoffRespond) = handoff {
        server.tamperHandoff = { creator, _, state -> if (creator) state.copy(responder = state.responder?.let(change)) else state }
        val (_, _, sas) = compared()
        assertNotEquals(sas.first, sas.second)
    }

    @Test
    fun aSwappedOldDeviceKeyShowsDifferentDigits() = swappedResponder { it.copy(publicKey = Base64Url.encode(E2ee.newDeviceKeyPair().publicKey)) }

    @Test
    fun aSwappedOldDeviceNonceShowsDifferentDigits() = swappedResponder { it.copy(nonce = random32()) }

    @Test
    fun aSwappedEpochShowsDifferentDigits() = swappedResponder { it.copy(epoch = it.epoch + 1) }

    @Test
    fun aRenamedMailboxShowsDifferentDigits() = handoff {
        val request = request()
        val alias = java.util.UUID.randomUUID().toString()
        server.handoffAliases[alias] = request.id
        server.tamperHandoffList = { list -> list.map { it.copy(id = alias) } }
        val approval = respond()
        val n = assertIs<E2eeHandoffStatus.Compare>(newStatus(request)).sas
        val o = assertIs<E2eeHandoffStatus.Compare>(oldStatus(approval)).sas
        assertNotEquals(n, o)
    }

    // ---- what was seen first is what counts ------------------------------------------------------

    @Test
    fun aResponderThatChangesLaterStopsTheNewDevice() = handoff {
        val (request, _, _) = compared()
        server.tamperHandoff = { creator, _, state ->
            if (creator) state.copy(responder = state.responder?.copy(nonce = random32())) else state
        }
        assertEquals(mismatch, newStatus(request))
        assertWiped(request)
    }

    @Test
    fun aResponderOrRevealThatChangesLaterStopsTheOldDevice() {
        handoff {
            val (_, approval, _) = compared()
            server.tamperHandoff = { _, _, state -> state.copy(responder = state.responder?.copy(publicKey = random32())) }
            assertEquals(mismatch, oldStatus(approval))
        }
        handoff {
            val (_, approval, _) = compared()
            server.tamperHandoff = { _, _, state -> state.copy(reveal = state.reveal?.copy(nonce = random32())) }
            assertEquals(mismatch, old.service.e2ee.confirmHandoff(approval))
        }
    }

    @Test
    fun stepsThatGoBackwardsOrComeTooEarlyStopTheRun() {
        handoff {
            val (request, _, _) = compared()
            server.tamperHandoff = { _, _, state -> state.copy(status = "pending", responder = null, reveal = null) }
            assertEquals(mismatch, newStatus(request))
        }
        handoff {
            val request = request()
            respond()
            server.tamperHandoff = { _, _, state -> state.copy(status = "delivered", sealed = Base64Url.encode(ByteArray(80))) }
            assertEquals(mismatch, newStatus(request), "a key before the reveal")
        }
        handoff {
            val (_, approval, _) = compared()
            server.tamperHandoff = { _, _, state -> state.copy(status = "delivered") }
            assertEquals(mismatch, oldStatus(approval), "delivered by nobody here")
        }
        handoff {
            val request = request()
            val approval = respond()
            server.tamperHandoff = { _, _, state -> state.copy(status = "revealed") }
            assertEquals(mismatch, newStatus(request), "revealed without this device")
            server.tamperHandoff = null
            assertEquals(E2eeHandoffStatus.Cancelled, oldStatus(approval))
        }
    }

    @Test
    fun aSealedKeyThatChangesIsRefused() = handoff {
        val (request, approval, _) = compared()
        old.service.e2ee.confirmHandoff(approval)
        newStatus(request) // the first sealed value is pinned
        server.tamperHandoff = { _, _, state -> state.copy(sealed = Base64Url.encode(ByteArray(80))) }
        assertEquals(mismatch, new.service.e2ee.confirmHandoff(request))
        assertStillLocked()
    }

    // ---- a relay that seals its own key ----------------------------------------------------------

    /** What the relay can compute once the new device has revealed: the transcript for its own sender key [opk]. */
    private fun Pair2.sealByRelay(
        request: E2eeHandoffSession,
        responder: WireHandoffRespond,
        reveal: WireHandoffReveal,
        opk: ByteArray,
        osk: ByteArray,
    ): String {
        val npk = checkNotNull(Base64Url.decode(reveal.publicKey))
        val transcript = checkNotNull(
            E2ee.handoffTranscript(
                HandoffTranscript(
                    request.id, new.userId(), responder.epoch, request.commitment,
                    npk, checkNotNull(Base64Url.decode(reveal.nonce)), opk, checkNotNull(Base64Url.decode(responder.nonce)),
                ),
            ),
        )
        return E2ee.sealHandoff(new.userId(), responder.epoch, transcript, ByteArray(32) { 7 }, npk, osk)
    }

    @Test
    fun aKeySealedByTheRelayIsRefused() {
        for (swapSender in listOf(false, true)) {
            handoff {
                val relay = E2ee.newDeviceKeyPair()
                val request = request()
                respond()
                server.tamperHandoff = { creator, _, state ->
                    val responder = state.responder
                    val reveal = state.reveal
                    if (!creator || responder == null) {
                        state
                    } else {
                        // [swapSender]: the new device is shown the relay's key from the start; the digits would differ, and even a "match" takes nothing.
                        val shown = if (swapSender) responder.copy(publicKey = Base64Url.encode(relay.publicKey)) else responder
                        state.copy(
                            responder = shown,
                            status = if (reveal == null) state.status else "delivered",
                            sealed = reveal?.let { sealByRelay(request, shown, it, relay.publicKey, relay.privateKey) },
                        )
                    }
                }
                assertIs<E2eeHandoffStatus.Compare>(newStatus(request)) // reveals
                assertIs<E2eeHandoffStatus.Compare>(newStatus(request))
                assertEquals(mismatch, new.service.e2ee.confirmHandoff(request), "swapSender=$swapSender")
                assertStillLocked()
            }
        }
    }

    @Test
    fun aSealedKeyOfAnEarlierRunIsRefused() = handoff {
        val (first, firstApproval, _) = compared()
        old.service.e2ee.confirmHandoff(firstApproval)
        val replay = checkNotNull(sealed(first))
        new.service.e2ee.cancelHandoff(first)

        val request = request()
        respond()
        server.tamperHandoff = { creator, _, state ->
            if (creator && state.reveal != null) state.copy(status = "delivered", sealed = replay) else state
        }
        newStatus(request)
        assertEquals(mismatch, new.service.e2ee.confirmHandoff(request))
        assertStillLocked()
    }

    // ---- the account moved ---------------------------------------------------------------------

    @Test
    fun theOldDeviceDoesNotSendTheKeyOnceTheEpochMoved() = handoff {
        val (request, approval, _) = compared()
        server.keepHandoffs = true
        server.forceEncryption("alice", "e2ee")
        assertEquals(E2eeHandoffStatus.Aborted(E2eeHandoffAbort.AccountChanged), old.service.e2ee.confirmHandoff(approval))
        assertNull(sealed(request))
        assertWiped(approval)
    }

    @Test
    fun theNewDeviceDoesNotTakeAKeyOfAnotherEpoch() = handoff {
        val (request, approval, _) = compared()
        old.service.e2ee.confirmHandoff(approval)
        server.keepHandoffs = true
        server.forceEncryption("alice", "e2ee")
        assertEquals(E2eeHandoffStatus.Aborted(E2eeHandoffAbort.AccountChanged), new.service.e2ee.confirmHandoff(request))
        assertStillLocked()
    }

    // ---- ends ----------------------------------------------------------------------------------

    @Test
    fun expiryEndsBothSidesAndWipesTheKeys() = handoff {
        val (request, approval, _) = compared()
        server.expireHandoffs("alice")
        assertEquals(E2eeHandoffStatus.Expired, newStatus(request))
        assertEquals(E2eeHandoffStatus.Expired, old.service.e2ee.confirmHandoff(approval))
        assertWiped(request)
        assertWiped(approval)
    }

    @Test
    fun theKeysDoNotOutliveTenMinutesWhateverTheRelaySays() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val old = syncedAccount(server)
        val new = TestDevice(server, "B")
        var now = 0L
        new.monotonic = { now }
        try {
            old.service.e2ee.enable(E2eeMode.Standard)
            new.restart()
            new.signIn()
            val request = new.service.e2ee.requestHandoff()
            now += 600_000
            assertEquals(E2eeHandoffStatus.Expired, new.service.e2ee.checkHandoff(request))
            assertWiped(request)
        } finally {
            old.close()
            new.close()
        }
    }

    @Test
    fun cancellingOnEitherSideEndsTheOther() {
        handoff {
            val (request, approval, _) = compared()
            old.service.e2ee.cancelHandoff(approval) // "the digits differ"
            assertWiped(approval)
            assertEquals(E2eeHandoffStatus.Cancelled, new.service.e2ee.confirmHandoff(request))
            assertWiped(request)
        }
        handoff {
            val (request, approval, _) = compared()
            new.service.e2ee.cancelHandoff(request)
            assertWiped(request)
            assertEquals(E2eeHandoffStatus.Cancelled, old.service.e2ee.confirmHandoff(approval))
            assertNull(sealed(request))
        }
    }

    @Test
    fun leavingTheScreenWipesAndCancelsButNeverDestroysAKeyAlreadySent() {
        handoff {
            val request = request()
            new.service.e2ee.abandonHandoff(request)
            assertWiped(request)
            withTimeout(10_000) { while (server.handoffStatus("alice", request.id) != "cancelled") delay(20) }
        }
        handoff {
            val (request, approval, _) = compared()
            old.service.e2ee.confirmHandoff(approval)
            old.service.e2ee.abandonHandoff(approval)
            assertEquals(E2eeHandoffStatus.Unlocked, new.service.e2ee.confirmHandoff(request))
        }
    }

    @Test
    fun signingOutOrSwitchingAccountsMidWayWipesTheKeys() = handoff {
        val (request, approval, _) = compared()
        new.service.logout()
        assertWiped(request)
        assertEquals(E2eeHandoffStatus.Cancelled, new.service.e2ee.confirmHandoff(request))

        old.signIn(register = true, user = "bob")
        assertWiped(approval)
        assertEquals(E2eeHandoffStatus.Cancelled, old.service.e2ee.confirmHandoff(approval))
        assertNull(sealed(request))
    }

    @Test
    fun aRequestAnsweredAlreadyIsNotOfferedAndTheLimitIsReported() = handoff {
        val first = request()
        respond()
        assertTrue(old.service.e2ee.pendingHandoffs().isEmpty())
        repeat(2) { request() }
        val refused = runCatching { request() }.exceptionOrNull()
        assertEquals("handoff_limit", (refused as SyncApiException).code)
        assertIs<E2eeHandoffStatus.Compare>(newStatus(first))
    }
}
