package dev.shinsou.kmp.app

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LifecycleSequenceTest {
    /** A model of the two edges: each side effect looks at the sequence first, as `ShinsouComposition` does. */
    private class Model(val sequence: LifecycleSequence) {
        val effects = mutableListOf<String>()

        fun foreground(mine: Long) {
            if (sequence.current() == mine) effects += "resume downloads"
            if (sequence.current() == mine) effects += "stop background slices"
        }

        fun background(mine: Long) {
            if (sequence.current() == mine) effects += "prepare background"
            if (sequence.current() == mine) effects += "flush snapshot"
        }
    }

    @Test
    fun anOlderEdgeThatRunsLateDoesNothingAndTheNewerOneDoesAll() {
        val sequence = LifecycleSequence()
        val model = Model(sequence)
        val background = sequence.note(foreground = false)
        val foreground = sequence.note(foreground = true)

        // The coroutines run in the opposite order of the edges.
        model.foreground(foreground)
        model.background(background)

        assertEquals(listOf("resume downloads", "stop background slices"), model.effects)
        assertTrue(sequence.inForeground, "the flag and the number are one step: the newest edge was a foreground one")
    }

    @Test
    fun theNumberAndTheFlagMoveTogether() {
        val sequence = LifecycleSequence()
        val first = sequence.note(foreground = true)
        val second = sequence.note(foreground = false)

        assertTrue(second > first)
        assertFalse(sequence.inForeground)
        assertEquals(second, sequence.current())
    }
}
