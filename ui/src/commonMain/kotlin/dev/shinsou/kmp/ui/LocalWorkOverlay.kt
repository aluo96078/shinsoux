package dev.shinsou.kmp.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.shinsou.kmp.ui.i18n.LocalShinsouStrings
import dev.shinsou.kmp.ui.i18n.StringKey
import dev.shinsou.kmp.ui.i18n.text
import dev.shinsou.kmp.ui.work.LocalWorkState
import dev.shinsou.kmp.ui.work.LocalWorkTracker
import dev.shinsou.kmp.ui.work.workPhase
import dev.shinsou.kmp.ui.work.workProgressLine
import dev.shinsou.kmp.ui.work.workResumedLine
import dev.shinsou.kmp.ui.work.workHeadline
import kotlinx.coroutines.delay

/** How long a work runs before its card is shown: an import of a small book is over by then and never flashes a card. */
internal const val LOCAL_WORK_CARD_DELAY_MILLIS: Long = 1_000L

/**
 * The card of the long local work that is running (docs/architecture/0011 section 3.8, stage S8): what it is, the stage it is in and how
 * far, whether it goes on in the background, and a button to cancel it. It appears when the work has run for [showAfterMillis]; a work
 * that is done before that is never shown.
 */
@Composable
internal fun LocalWorkOverlay(
    hosting: LongWorkHosting,
    modifier: Modifier = Modifier,
    tracker: LocalWorkTracker = LocalWorkTracker.shared,
    showAfterMillis: Long = LOCAL_WORK_CARD_DELAY_MILLIS,
) {
    val work by tracker.state.collectAsState()
    val current = work
    var shownFor by remember { mutableStateOf<Long?>(null) }
    LaunchedEffect(current?.id) {
        shownFor = null
        val id = current?.id ?: return@LaunchedEffect
        delay(showAfterMillis)
        shownFor = id
    }
    if (current != null && shownFor == current.id) {
        LocalWorkCard(current, hosting, onCancel = { tracker.requestCancel() }, modifier = modifier)
    }
}

/** The card itself, for a [work] and where the platform runs it ([hosting]). */
@Composable
internal fun LocalWorkCard(
    work: LocalWorkState,
    hosting: LongWorkHosting,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
    maxWidth: Dp = 560.dp,
) {
    val strings = LocalShinsouStrings.current
    val line = strings.workProgressLine(work.progress)
    val fraction = work.progress.fraction
    Card(
        modifier = modifier.fillMaxWidth().widthIn(max = maxWidth).testTag("local-work-card"),
        elevation = CardDefaults.cardElevation(defaultElevation = 6.dp),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                strings.workHeadline(work),
                style = MaterialTheme.typography.titleSmall,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.testTag("local-work-title"),
            )
            Text(
                listOfNotNull(strings.workPhase(work.progress.phase), line).joinToString(" · "),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.testTag("local-work-phase"),
            )
            if (fraction != null) {
                LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth().testTag("local-work-bar"))
            } else {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth().testTag("local-work-bar"))
            }
            strings.workResumedLine(work.progress)?.let { resumed ->
                Text(resumed, style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("local-work-resumed"))
            }
            hostingNote(hosting, strings)?.let { note ->
                Text(
                    note,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("local-work-hosting-note"),
                )
            }
            if (!work.cancellable) {
                // A work that cannot be stopped (a restore at its commit) says so instead of showing a button that does nothing.
                Text(
                    strings.text(StringKey.WORK_CANNOT_CANCEL_NOW),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.testTag("local-work-cannot-cancel"),
                )
            }
            if (work.cancellable) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                    TextButton(
                        onClick = onCancel,
                        enabled = !work.cancelRequested,
                        modifier = Modifier.testTag("local-work-cancel"),
                    ) {
                        Text(strings.text(if (work.cancelRequested) StringKey.WORK_CANCELLING else StringKey.CANCEL))
                    }
                }
            }
        }
    }
}

private fun hostingNote(hosting: LongWorkHosting, strings: dev.shinsou.kmp.ui.i18n.ShinsouStrings): String? = when (hosting) {
    LongWorkHosting.PLAIN -> null
    LongWorkHosting.CONTINUES_IN_BACKGROUND -> strings.text(StringKey.WORK_RUNS_IN_BACKGROUND)
    LongWorkHosting.NEEDS_FOREGROUND -> strings.text(StringKey.WORK_KEEP_APP_OPEN)
}
