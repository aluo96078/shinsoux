package dev.shinsou.kmp.ui.work

import dev.shinsou.kmp.contract.LocalWorkKind
import dev.shinsou.kmp.contract.LocalWorkPhase
import dev.shinsou.kmp.contract.LocalWorkProgressSession
import dev.shinsou.kmp.contract.LocalWorkUnit
import dev.shinsou.kmp.contract.localWorkReporter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * The life of what hosts a long work on a platform (the Android foreground service, the iOS background task; docs/architecture/0011
 * stage S8): it starts once a work has run long enough, follows it, and stops when the work ends or is cancelled.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LocalWorkHostingTest {
    private class Events {
        val all = mutableListOf<String>()

        /** Starts and stops; a notification is also redrawn when the cancel was asked for ("progress"), which these tests are not about. */
        val log: List<String> get() = all.filterNot { it.startsWith("progress:") }
    }

    private fun TestScope.hosting(tracker: LocalWorkTracker, events: Events, startAfter: Long = 1_000L) = LocalWorkHosting(
        tracker = tracker,
        scope = backgroundScope,
        startAfterMillis = startAfter,
        onStart = { events.all += "start:${it.kind}" },
        onProgress = { events.all += "progress:${it.progress.phase}" },
        onStop = { events.all += "stop" },
    ).also { it.start() }

    @Test
    fun aWorkThatEndsBeforeTheDelayNeverStartsAnything() = runTest {
        val tracker = LocalWorkTracker()
        val events = Events()
        val hosting = hosting(tracker, events)
        runCurrent()
        tracker.run(LocalWorkKind.IMPORT, "small.txt") { delay(400) }
        advanceUntilIdle()
        assertEquals(emptyList(), events.log)
        assertFalse(hosting.started)
    }

    @Test
    fun aLongWorkStartsTheHostingOnceAndStopsItWhenTheWorkIsDone() = runTest {
        val tracker = LocalWorkTracker()
        val events = Events()
        val hosting = hosting(tracker, events)
        runCurrent()
        val work = async {
            tracker.run(LocalWorkKind.IMPORT, "big.txt") {
                val session = LocalWorkProgressSession(currentCoroutineContext().localWorkReporter())
                delay(1_500)
                session.phase(LocalWorkPhase.SAVING_CHAPTERS, LocalWorkUnit.CHAPTERS, 10)
                delay(1_000)
            }
        }
        advanceTimeBy(900)
        runCurrent()
        assertEquals(emptyList(), events.log, "not before the delay")
        advanceTimeBy(200)
        runCurrent()
        assertEquals(listOf("start:IMPORT"), events.log)
        assertTrue(hosting.started)
        advanceTimeBy(600)
        runCurrent()
        assertTrue("progress:SAVING_CHAPTERS" in events.all, events.all.toString())
        work.await()
        advanceUntilIdle()
        assertEquals("stop", events.log.last())
        assertEquals(1, events.log.count { it == "stop" })
        assertFalse(hosting.started)
    }

    @Test
    fun cancellingTheWorkStopsTheHostingAndTheNextWorkStartsItAgain() = runTest {
        val tracker = LocalWorkTracker()
        val events = Events()
        hosting(tracker, events)
        runCurrent()
        val first = async { tracker.run(LocalWorkKind.IMPORT, "a") { awaitCancellation() } }
        advanceTimeBy(1_100)
        runCurrent()
        assertEquals(listOf("start:IMPORT"), events.log)
        assertTrue(tracker.requestCancel())
        first.await()
        runCurrent()
        assertEquals(listOf("start:IMPORT", "stop"), events.log)

        val second = async { tracker.run(LocalWorkKind.RESPLIT, "b") { delay(5_000) } }
        advanceTimeBy(1_100)
        runCurrent()
        assertEquals(listOf("start:IMPORT", "stop", "start:RESPLIT"), events.log)
        second.await()
        advanceUntilIdle()
        assertEquals("stop", events.log.last())
    }

    @Test
    fun theSystemEndingTheTimeStopsTheWorkAndTheHosting() = runTest {
        val tracker = LocalWorkTracker()
        val events = Events()
        hosting(tracker, events)
        runCurrent()
        val work = async { tracker.run(LocalWorkKind.IMPORT, "a") { awaitCancellation() } }
        advanceTimeBy(1_100)
        runCurrent()
        // What onTimeout of the Android service does.
        assertTrue(tracker.requestStopBySystem())
        assertEquals(LocalWorkResult.StoppedBySystem, work.await())
        runCurrent()
        assertEquals(listOf("start:IMPORT", "stop"), events.log)
    }

    @Test
    fun closingItStopsWhatIsStarted() = runTest {
        val tracker = LocalWorkTracker()
        val events = Events()
        val hosting = hosting(tracker, events, startAfter = 0L)
        runCurrent()
        val release = CompletableDeferred<Unit>()
        val work = async { tracker.run(LocalWorkKind.IMPORT, "a") { release.await() } }
        runCurrent()
        assertTrue(hosting.started)
        hosting.close()
        assertEquals(listOf("start:IMPORT", "stop"), events.log)
        release.complete(Unit)
        work.await()
    }
}
