package dev.shinsou.kmp

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import dev.shinsou.kmp.ui.i18n.ShinsouStrings
import dev.shinsou.kmp.ui.i18n.StringKey
import dev.shinsou.kmp.ui.i18n.shinsouStringsFor
import dev.shinsou.kmp.ui.i18n.text
import dev.shinsou.kmp.ui.work.LocalWorkHosting
import dev.shinsou.kmp.ui.work.LocalWorkState
import dev.shinsou.kmp.ui.work.LocalWorkTracker
import dev.shinsou.kmp.ui.work.notificationTextOf
import kotlinx.coroutines.CoroutineScope

/**
 * Keeps a long local work (an import of a large book, a re-split, a conversion; docs/architecture/0011 section 3.8, stage S8) running when the
 * user leaves the app: a data-sync foreground service ([AndroidLocalWorkService]) with a notification that shows its progress and has a
 * cancel button. The service is started when a work has run for a second (a small import never shows one) and stops when the work ends,
 * whichever way. Without the notification permission (Android 13+) the service still runs; only its notification is not shown.
 */
internal object AndroidLocalWork {
    /** Language of the activity that last published a work: what the notification says. */
    @Volatile
    var strings: () -> ShinsouStrings = { shinsouStringsFor("en") }

    private var hosting: LocalWorkHosting? = null

    /** Starts watching [LocalWorkTracker.shared]; once per process. */
    @Synchronized
    fun attach(context: Context, scope: CoroutineScope, strings: () -> ShinsouStrings) {
        this.strings = strings
        if (hosting != null) return
        val application = context.applicationContext
        hosting = LocalWorkHosting(
            tracker = LocalWorkTracker.shared,
            scope = scope,
            onStart = { AndroidLocalWorkService.start(application) },
            onStop = { AndroidLocalWorkService.stop(application) },
        ).also { it.start() }
    }
}

/** The one ongoing notification of the foreground service of a long work. */
internal object AndroidLocalWorkNotification {
    const val ID = 2102
    private const val CHANNEL_ID = "local-work"
    const val ACTION_CANCEL = "dev.shinsou.kmp.action.CANCEL_LOCAL_WORK"

    fun build(context: Context, work: LocalWorkState?): Notification {
        val strings = AndroidLocalWork.strings()
        ensureChannel(context, strings)
        val open = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val builder = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        if (work == null) {
            return builder.setContentTitle(strings.text(StringKey.WORK_PHASE_PREPARING)).build()
        }
        val text = strings.notificationTextOf(work)
        builder.setContentTitle(text.title).setContentText(text.text)
        builder.setProgress(100, text.percent ?: 0, text.percent == null)
        text.cancelLabel?.let { label ->
            val cancel = PendingIntent.getService(
                context,
                1,
                Intent(context, AndroidLocalWorkService::class.java).setAction(ACTION_CANCEL),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            builder.addAction(Notification.Action.Builder(null, label, cancel).build())
        }
        return builder.build()
    }

    fun update(context: Context, work: LocalWorkState) {
        runCatching {
            context.getSystemService(NotificationManager::class.java).notify(ID, build(context, work))
        }.onFailure { Log.w("ShinsouLocalWork", "Could not update the notification of a long work", it) }
    }

    private fun ensureChannel(context: Context, strings: ShinsouStrings) {
        val manager = context.getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, strings.text(StringKey.WORK_NOTIFICATION_CHANNEL), NotificationManager.IMPORTANCE_LOW),
        )
    }
}
