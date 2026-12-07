package dev.shinsou.kmp.ui.work

import dev.shinsou.kmp.ui.i18n.ShinsouStrings
import dev.shinsou.kmp.ui.i18n.StringKey
import dev.shinsou.kmp.ui.i18n.text

/**
 * What the notification of a running long work says (the Android foreground service's), in the user's language: its [title], one [text]
 * line (the stage and how far it is, and that it continues an earlier import), the [percent] for the bar (null: not measurable) and the
 * label of its cancel button (null: it cannot be cancelled).
 */
public data class LocalWorkNotificationText(
    val title: String,
    val text: String,
    val percent: Int?,
    val cancelLabel: String?,
)

public fun ShinsouStrings.notificationTextOf(work: LocalWorkState): LocalWorkNotificationText {
    val stage = listOfNotNull(
        workPhase(work.progress.phase),
        workProgressLine(work.progress),
        workResumedLine(work.progress)?.let { text(StringKey.WORK_RESUMED_SHORT, work.progress.resumedChapters) },
    ).joinToString(" · ")
    return LocalWorkNotificationText(
        title = workHeadline(work),
        text = stage,
        percent = work.progress.fraction?.let { (it * 100f).toInt().coerceIn(0, 100) },
        cancelLabel = if (work.cancellable) text(if (work.cancelRequested) StringKey.WORK_CANCELLING else StringKey.CANCEL) else null,
    )
}
