package dev.shinsou.kmp.ui

import dev.shinsou.kmp.concurrent.runCatchingCancellable
import dev.shinsou.kmp.ui.i18n.StringKey
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * How a pane runs what the user asked for; a failure is reported in the snackbar.
 *
 * Library, content and download stores are written off the UI thread: a repository mutation runs
 * the sync dirty tracker's SQL before it returns, and the content and download stores are SQL and
 * file backed (R3-4, [dev.shinsou.kmp.content.sql.ContentSqlThreadGuard]). Platform pickers, sheets,
 * navigation and screen state stay on the UI thread.
 */
internal interface UserActions {
    /** Runs [block] on the UI thread: platform pickers and sheets, navigation, screen state. */
    fun onUi(block: suspend () -> Unit)

    /** Runs [block] off the UI thread, after the store actions started before it. */
    fun inStores(block: suspend () -> Unit)

    /** From an [onUi] action: runs [block] off the UI thread, in the same order as [inStores]. */
    suspend fun <T> stores(block: suspend () -> T): T

    /**
     * Tells the user [key] (with [values]) in the snackbar, in the language chosen at the time. A cancelled action can still tell:
     * it is shown from the shell's own scope.
     */
    fun showMessage(key: StringKey, vararg values: Any?) {}

    /** [showMessage] of [key] with a button [actionKey] that runs [onAction] when the user takes it. */
    fun showMessageWithAction(key: StringKey, actionKey: StringKey, onAction: () -> Unit) {}
}

/**
 * [UserActions] of the app shell. Store actions run one at a time on a serial view of the work
 * dispatcher, so they start in the order the user asked for them, exactly as they did when they
 * ran on the UI thread (a suspended action still lets the next one start).
 */
internal class ShellUserActions(private val environment: HolderEnvironment) : UserActions {
    private val storeDispatcher: CoroutineDispatcher = environment.storeDispatcher

    override fun onUi(block: suspend () -> Unit) {
        environment.scope.launch {
            runCatchingCancellable { block() }
                .onFailure { environment.messages.showFailure(it, StringKey.THE_OPERATION_COULD_NOT_BE_COMPLETED) }
        }
    }

    override fun inStores(block: suspend () -> Unit) = onUi { stores(block) }

    override suspend fun <T> stores(block: suspend () -> T): T = withContext(storeDispatcher) { block() }

    override fun showMessage(key: StringKey, vararg values: Any?) {
        environment.scope.launch { environment.messages.show(key, *values) }
    }

    override fun showMessageWithAction(key: StringKey, actionKey: StringKey, onAction: () -> Unit) {
        environment.scope.launch { environment.messages.showWithAction(key, actionKey, onAction) }
    }
}

/**
 * Runs [block] in the stores like [UserActions.inStores] and says whether it went through: a refusal (the sync could not record the
 * change, so the repository did not publish it) is shown in the snackbar and is `false`, so a dialog that took the user's typing can
 * stay open with it (docs/architecture/0017 section 9.25).
 */
internal suspend fun UserActions.committed(block: suspend () -> Unit): Boolean =
    runCatchingCancellable { stores(block) }
        .onFailure { showMessage(StringKey.THE_OPERATION_COULD_NOT_BE_COMPLETED) }
        .isSuccess
