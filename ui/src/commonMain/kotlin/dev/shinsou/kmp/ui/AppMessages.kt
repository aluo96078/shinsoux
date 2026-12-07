package dev.shinsou.kmp.ui

import dev.shinsou.kmp.ui.i18n.ShinsouStrings
import dev.shinsou.kmp.ui.i18n.StringKey
import dev.shinsou.kmp.ui.i18n.text

/**
 * R4-3 (docs/architecture/0006): how the app's state holders tell the user something (the
 * snackbar), in the language currently chosen. [strings] is read at the time of the message, so a
 * language change applies without recreating the holders.
 */
internal class AppMessages(
    private val strings: () -> ShinsouStrings,
    /** Shows a message with one action; the action runs when the user takes it. Null (previews, tests): the message is shown without it. */
    private val actionSink: (suspend (message: String, actionLabel: String, onAction: () -> Unit) -> Unit)? = null,
    private val sink: suspend (String) -> Unit,
) {
    val currentStrings: ShinsouStrings get() = strings()

    suspend fun show(message: String) = sink(message)

    suspend fun show(key: StringKey, vararg values: Any?) = sink(strings().text(key, *values))

    /** [show] of [key] with the action [actionKey]: [onAction] runs when the user takes it. */
    suspend fun showWithAction(key: StringKey, actionKey: StringKey, onAction: () -> Unit) {
        val message = strings().text(key)
        val action = actionSink
        if (action == null) sink(message) else action(message, strings().text(actionKey), onAction)
    }

    /**
     * What [failure] says in the user's language when it is a failed import or maintenance of local content ([localWorkFailureText]),
     * otherwise its own message, or [fallback] when it has none.
     */
    suspend fun showFailure(failure: Throwable, fallback: StringKey) =
        sink(localWorkFailureText(failure, strings()) ?: failure.message ?: strings().text(fallback))
}
