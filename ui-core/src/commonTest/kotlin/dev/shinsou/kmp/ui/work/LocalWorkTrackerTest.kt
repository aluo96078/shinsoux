package dev.shinsou.kmp.ui.work

import dev.shinsou.kmp.contract.LocalWorkKind
import dev.shinsou.kmp.contract.LocalWorkPhase
import dev.shinsou.kmp.contract.LocalWorkProgress
import dev.shinsou.kmp.contract.LocalWorkProgressSession
import dev.shinsou.kmp.contract.LocalWorkUnit
import dev.shinsou.kmp.contract.localWorkReporter
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest

/** docs/architecture/0011 stage S8: the state of the long work, its progress, its cancel and what comes back to the screen. */
class LocalWorkTrackerTest {
    @Test
    fun theWorkIsShownWhileItRunsAndGoneWhenItIsDone() = runTest {
        val tracker = LocalWorkTracker(clock = { 5L })
        assertNull(tracker.state.value)
        val result = tracker.run(LocalWorkKind.IMPORT, "book.txt") {
            val state = tracker.state.value
            assertEquals(LocalWorkKind.IMPORT, state?.kind)
            assertEquals("book.txt", state?.name)
            assertEquals(5L, state?.startedAtEpochMillis)
            assertEquals(LocalWorkPhase.PREPARING, state?.progress?.phase)
            42
        }
        assertEquals(42, assertIs<LocalWorkResult.Completed<Int>>(result).value)
        assertNull(tracker.state.value)
        assertFalse(tracker.isRunning)
    }

    @Test
    fun theProgressTheWorkReportsToItsContextIsWhatTheStateShows() = runTest {
        val tracker = LocalWorkTracker()
        tracker.run(LocalWorkKind.IMPORT, "book.txt") {
            val session = LocalWorkProgressSession(currentCoroutineContext().localWorkReporter())
            session.phase(LocalWorkPhase.READING_FILE, LocalWorkUnit.BYTES, 1_000L)
            session.advance(400L)
            assertEquals(LocalWorkProgress(LocalWorkPhase.READING_FILE, LocalWorkUnit.BYTES, 400L, 1_000L), tracker.state.value?.progress)
            assertEquals(0.4f, tracker.state.value?.progress?.fraction)
            session.phase(LocalWorkPhase.SAVING_CHAPTERS, LocalWorkUnit.CHAPTERS, 8L)
            session.resumed(3)
            session.advance(5L)
            assertEquals(LocalWorkProgress(LocalWorkPhase.SAVING_CHAPTERS, LocalWorkUnit.CHAPTERS, 5L, 8L, resumedChapters = 3), tracker.state.value?.progress)
        }
    }

    @Test
    fun aNumberNeverGoesBackWithinAStageAndBytesAreReportedInPieces() = runTest {
        val tracker = LocalWorkTracker()
        val seen = mutableListOf<Long>()
        tracker.run(LocalWorkKind.IMPORT, "b") {
            val session = LocalWorkProgressSession(currentCoroutineContext().localWorkReporter())
            session.phase(LocalWorkPhase.READING_FILE, LocalWorkUnit.BYTES, 10L * 1024 * 1024)
            repeat(10) { index ->
                session.addBytes(64L * 1024)
                session.advance(1L) // behind where it is: ignored
                seen += tracker.state.value!!.progress.done
                if (index == 9) assertTrue(tracker.state.value!!.progress.done >= 256L * 1024)
            }
        }
        assertEquals(seen.sorted(), seen)
    }

    @Test
    fun cancellingEndsTheWorkWithAResultAndNotAnException() = runTest {
        val tracker = LocalWorkTracker()
        val started = CompletableDeferred<Unit>()
        val result = async {
            tracker.run(LocalWorkKind.IMPORT, "b") {
                started.complete(Unit)
                awaitCancellation()
            }
        }
        started.await()
        assertTrue(tracker.requestCancel())
        assertEquals(LocalWorkResult.Cancelled, result.await())
        assertNull(tracker.state.value, "a cancelled work is gone: nothing is left showing")
    }

    @Test
    fun aWorkThatCannotBeCancelledSaysSoAndRunsOn() = runTest {
        val tracker = LocalWorkTracker()
        val result = tracker.run(LocalWorkKind.RESTORE, null, cancellable = false) {
            assertFalse(tracker.requestCancel())
            assertFalse(tracker.requestStopBySystem())
            assertFalse(tracker.state.value!!.cancelRequested)
            "done"
        }
        assertEquals("done", assertIs<LocalWorkResult.Completed<String>>(result).value)
    }

    @Test
    fun theSystemStoppingAWorkIsToldApartFromTheUserCancelling() = runTest {
        val tracker = LocalWorkTracker()
        val started = CompletableDeferred<Unit>()
        val result = async { tracker.run(LocalWorkKind.IMPORT, "b") { started.complete(Unit); awaitCancellation() } }
        started.await()
        assertTrue(tracker.requestStopBySystem())
        assertEquals(LocalWorkResult.StoppedBySystem, result.await())
        assertNull(tracker.state.value)
    }

    @Test
    fun aFailureIsThrownAsItIsAndTheWorkIsGone() = runTest {
        val tracker = LocalWorkTracker()
        val failure = assertFailsWith<IllegalStateException> {
            tracker.run(LocalWorkKind.IMPORT, "b") { error("no room") }
        }
        assertEquals("no room", failure.message)
        assertNull(tracker.state.value)
        // The next work runs.
        assertIs<LocalWorkResult.Completed<Int>>(tracker.run(LocalWorkKind.IMPORT, "b") { 1 })
    }

    @Test
    fun theCallersOwnCancellationStaysAnException() = runTest {
        val tracker = LocalWorkTracker()
        val started = CompletableDeferred<Unit>()
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            tracker.run(LocalWorkKind.IMPORT, "b") { started.complete(Unit); awaitCancellation() }
        }
        started.await()
        job.cancel()
        job.join()
        assertTrue(job.isCancelled)
        assertNull(tracker.state.value)
    }

    @Test
    fun theResumedChaptersOfAnImportAreInTheResult() = runTest {
        val tracker = LocalWorkTracker()
        val result = tracker.run(LocalWorkKind.IMPORT, "b") {
            LocalWorkProgressSession(currentCoroutineContext().localWorkReporter()).resumed(7)
        }
        assertEquals(7, assertIs<LocalWorkResult.Completed<Unit>>(result).resumedChapters)
    }

    @Test
    fun aSecondWorkCannotStartWhileOneRuns() = runTest {
        val tracker = LocalWorkTracker()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val first = async { tracker.run(LocalWorkKind.IMPORT, "a") { started.complete(Unit); release.await() } }
        started.await()
        assertFailsWith<IllegalStateException> { tracker.run(LocalWorkKind.RESPLIT, "b") { } }
        // The caller that only wants its value (a backup) runs unshown instead.
        assertEquals(3, tracker.runUnlessBusy(LocalWorkKind.BACKUP, null) { 3 })
        release.complete(Unit)
        first.await()
    }

    @Test
    fun aBackupTheUserCancelsIsCancelledForItsCaller() = runTest {
        val tracker = LocalWorkTracker()
        val started = CompletableDeferred<Unit>()
        val outcome = async {
            runCatching { tracker.runUnlessBusy(LocalWorkKind.BACKUP, null) { started.complete(Unit); awaitCancellation() } }
        }
        started.await()
        tracker.requestCancel()
        assertTrue(outcome.await().exceptionOrNull() is CancellationException)
    }

    @Test
    fun theCancelButtonIsTurnedOffOnceItWasPressed() = runTest {
        val tracker = LocalWorkTracker()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val work = async {
            tracker.run(LocalWorkKind.IMPORT, "b") {
                started.complete(Unit)
                try { awaitCancellation() } finally { release.complete(Unit) }
            }
        }
        started.await()
        tracker.requestCancel()
        work.await()
        assertTrue(release.isCompleted)
    }

    @Test
    fun everyWorkThatEndsCountsWhicheverWayItEnds() = runTest {
        val tracker = LocalWorkTracker()
        assertEquals(0L, tracker.finishedCount.value)
        tracker.run(LocalWorkKind.IMPORT, "a") { }
        assertEquals(1L, tracker.finishedCount.value)
        runCatching { tracker.run(LocalWorkKind.IMPORT, "b") { error("no") } }
        assertEquals(2L, tracker.finishedCount.value)
        val started = CompletableDeferred<Unit>()
        val cancelled = async { tracker.run(LocalWorkKind.IMPORT, "c") { started.complete(Unit); awaitCancellation() } }
        started.await()
        tracker.requestCancel()
        cancelled.await()
        assertEquals(3L, tracker.finishedCount.value)
    }

    @Test
    fun theWorkPointOfNoReturnAndTheCancelCannotBothSucceed() = runTest {
        // Cancel first: the work is refused its point of no return and must stop.
        val first = LocalWorkTracker()
        val started = CompletableDeferred<Unit>()
        val refused = CompletableDeferred<Boolean>()
        val a = async {
            first.run(LocalWorkKind.RESTORE, null) {
                started.complete(Unit)
                kotlinx.coroutines.delay(Long.MAX_VALUE)
            }
        }
        started.await()
        val reporter = object : dev.shinsou.kmp.contract.LocalWorkReporter {
            override fun report(progress: LocalWorkProgress) = Unit
        }
        assertTrue(reporter.enterPointOfNoReturn(), "no screen: nothing can cancel")
        assertTrue(first.requestCancel())
        refused.complete(true)
        a.await()

        // Point of no return first: the cancel is refused, and the state says it cannot be cancelled.
        val second = LocalWorkTracker()
        val result = second.run(LocalWorkKind.RESTORE, null) {
            val session = LocalWorkProgressSession(currentCoroutineContext().localWorkReporter())
            assertTrue(session.pointOfNoReturn())
            assertFalse(second.state.value!!.cancellable)
            assertFalse(second.requestCancel())
            "committed"
        }
        assertEquals("committed", assertIs<LocalWorkResult.Completed<String>>(result).value)
    }

    @Test
    fun aCancelAlreadyAskedForRefusesThePointOfNoReturn() = runTest {
        val tracker = LocalWorkTracker()
        val started = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Boolean>()
        val work = async {
            tracker.run(LocalWorkKind.RESTORE, null) {
                val session = LocalWorkProgressSession(currentCoroutineContext().localWorkReporter())
                started.complete(Unit)
                // The cancel arrives while the work is between its last check and its point of no return (it cannot be interrupted there).
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                    while (!tracker.state.value!!.cancelRequested) kotlinx.coroutines.yield()
                    answer.complete(session.pointOfNoReturn())
                }
            }
        }
        started.await()
        tracker.requestCancel()
        assertFalse(answer.await(), "the work must stop instead of committing")
        work.await()
    }
}
