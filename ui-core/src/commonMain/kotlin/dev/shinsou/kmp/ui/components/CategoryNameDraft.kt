package dev.shinsou.kmp.ui.components

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.shinsou.kmp.concurrent.runCatchingCancellable

/**
 * What a category name dialog holds while the commit it asked for is running (docs/architecture/0017 section 9.25): the typed name
 * stays until the commit says it was made. A commit the repository refuses (the sync may not record it) leaves the name where it
 * was typed and the dialog open, with [failed] set, so the user can try again or give up; only a commit that succeeded closes it.
 */
public class CategoryNameDraft {
    /** The text in the field. */
    public var name: String by mutableStateOf("")
        private set

    /** The last commit did not go through: the dialog shows it and keeps [name]. */
    public var failed: Boolean by mutableStateOf(false)
        private set

    /** A commit is running: it is asked for once at a time. */
    public var committing: Boolean by mutableStateOf(false)
        private set

    /** Which opening of the dialog a commit belongs to: a result that comes back after the dialog was closed or opened again is not for it. */
    private var opening = 0

    /** Opens the dialog on [initial]; whatever an earlier opening still has running no longer counts. */
    public fun start(initial: String) {
        opening++
        name = initial
        failed = false
        committing = false
    }

    /** The user typed: an earlier failure is no longer what the dialog is about. Ignored while a commit runs (the field is off then). */
    public fun edit(value: String) {
        if (committing) return
        name = value
        failed = false
    }

    /**
     * Runs [commit] with the trimmed name; true when it went through and this opening is still the one that asked (the dialog may close).
     * A failure, or an exception, is false. The result of a commit of an opening that is over changes nothing of the new one.
     */
    public suspend fun submit(commit: suspend (String) -> Boolean): Boolean {
        if (committing) return false
        val mine = opening
        committing = true
        failed = false
        val done = try {
            runCatchingCancellable { commit(name.trim()) }.getOrDefault(false)
        } finally {
            if (mine == opening) committing = false
        }
        val stillMine = mine == opening
        if (stillMine) failed = !done
        return stillMine && done
    }
}
