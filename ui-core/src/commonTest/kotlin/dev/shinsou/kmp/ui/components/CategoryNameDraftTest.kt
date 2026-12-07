package dev.shinsou.kmp.ui.components

import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The category name dialogs keep what was typed until the commit went through (docs/architecture/0017 section 9.25). */
class CategoryNameDraftTest {
    @Test
    fun aCommitThatWentThroughCloses() = runTest {
        val draft = CategoryNameDraft()
        draft.start("")
        draft.edit("  Read later ")
        var committed: String? = null
        assertTrue(draft.submit { name -> committed = name; true })
        assertEquals("Read later", committed, "the trimmed name is what is committed")
        assertFalse(draft.failed)
        assertFalse(draft.committing)
    }

    @Test
    fun aRefusedCommitKeepsTheNameAndSaysSo() = runTest {
        val draft = CategoryNameDraft()
        draft.start("Old")
        draft.edit("New name")
        assertFalse(draft.submit { false }, "refused: the dialog stays open")
        assertEquals("New name", draft.name, "what was typed is still there")
        assertTrue(draft.failed)
        assertFalse(draft.committing)
        draft.edit("New name 2")
        assertFalse(draft.failed, "typing again clears the note")
        assertTrue(draft.submit { true }, "and it can be tried again")
    }

    @Test
    fun aCommitThatThrowsIsARefusal() = runTest {
        val draft = CategoryNameDraft()
        draft.start("")
        draft.edit("Name")
        assertFalse(draft.submit { error("the repository refused (injected)") })
        assertEquals("Name", draft.name)
        assertTrue(draft.failed)
    }

    @Test
    fun aSecondTapWhileACommitRunsIsNotACommitOfItsOwn() = runTest {
        val draft = CategoryNameDraft()
        draft.start("")
        draft.edit("Name")
        var commits = 0
        val inner = draft.submit { commits++; assertFalse(draft.submit { commits++; true }); true }
        assertTrue(inner)
        assertEquals(1, commits)
    }

    @Test
    fun typingIsIgnoredWhileACommitRuns() = runTest {
        val draft = CategoryNameDraft()
        draft.start("")
        draft.edit("Name")
        val gate = kotlinx.coroutines.CompletableDeferred<Boolean>()
        val running = launch { draft.submit { gate.await() } }
        testScheduler.runCurrent()
        assertTrue(draft.committing)
        draft.edit("Changed meanwhile")
        assertEquals("Name", draft.name, "what was sent is what stays")
        gate.complete(true)
        running.join()
        assertFalse(draft.committing)
    }

    @Test
    fun theResultOfACommitOfAnOpeningThatIsOverDoesNotTouchTheNewOne() = runTest {
        val draft = CategoryNameDraft()
        draft.start("")
        draft.edit("Old")
        val gate = kotlinx.coroutines.CompletableDeferred<Boolean>()
        var closed = true
        val running = launch { closed = draft.submit { gate.await() } }
        testScheduler.runCurrent()
        draft.start("") // the dialog was closed and opened again
        draft.edit("New")
        gate.complete(false)
        running.join()
        assertFalse(closed, "an old result does not close the new dialog")
        assertEquals("New", draft.name)
        assertFalse(draft.failed, "nor does it say the new one failed")
        assertFalse(draft.committing)
        gate.completeExceptionally(IllegalStateException())
    }
}
