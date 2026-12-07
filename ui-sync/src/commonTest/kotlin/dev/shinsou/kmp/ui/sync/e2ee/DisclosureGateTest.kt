package dev.shinsou.kmp.ui.sync.e2ee

import dev.shinsou.kmp.sync.v3.e2ee.DisclosureRequiredException
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class DisclosureGateTest {
    private fun blinded(calls: MutableList<Boolean>): suspend (Boolean, Long?) -> Result<Int> = { confirm, _ ->
        calls += confirm
        if (confirm) Result.success(1) else Result.failure(DisclosureRequiredException("hash"))
    }

    @Test
    fun anOperationThatNeedsNoDisclosureRunsOnceWithoutAsking() = runTest {
        val gate = DisclosureGate(null)
        val calls = mutableListOf<Boolean>()
        val result = gate.run("Title") { confirm, _ -> calls += confirm; Result.success(7) }
        assertEquals(7, result.getOrThrow())
        assertEquals(listOf(false), calls)
        assertNull(gate.pending)
    }

    @Test
    fun confirmingRetriesWithConfirmDisclosure() = runTest {
        val gate = DisclosureGate(null)
        val calls = mutableListOf<Boolean>()
        val job = async { gate.run("Title", blinded(calls)) }
        runCurrent()
        val (title, decision) = assertNotNull(gate.pending)
        assertEquals("Title", title)
        decision.complete(DisclosureDecision(confirmed = true, dontAskAgain = false))
        assertEquals(1, job.await().getOrThrow())
        assertEquals(listOf(false, true), calls)
        assertNull(gate.pending)
    }

    @Test
    fun decliningKeepsTheOriginalFailureAndDoesNotRetry() = runTest {
        val gate = DisclosureGate(null)
        val calls = mutableListOf<Boolean>()
        val job = async { gate.run("Title", blinded(calls)) }
        runCurrent()
        assertNotNull(gate.pending).second.complete(DisclosureDecision(confirmed = false, dontAskAgain = false))
        assertIs<DisclosureRequiredException>(job.await().exceptionOrNull())
        assertEquals(listOf(false), calls)
    }
}
