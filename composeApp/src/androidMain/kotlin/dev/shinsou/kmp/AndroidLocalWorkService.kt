package dev.shinsou.kmp

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import dev.shinsou.kmp.ui.work.LocalWorkTracker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * The foreground service of a long local work (docs/architecture/0011 section 3.8, stage S8): it keeps the process running while the user
 * is away from the app and shows the notification of the work, which can cancel it. Type `dataSync`, as the download service's.
 *
 * It ends itself when [LocalWorkTracker.shared] has no work, and its lifetime is the work's, not the other way round: the work runs in
 * the app's coroutines, and stopping the service never stops it (only [LocalWorkTracker.requestCancel] does). Android 15 limits how long a
 * `dataSync` service runs: [onTimeout] stops the work cleanly (what it saved stays; importing the file again continues) and leaves the
 * foreground, so the system does not have to crash the app.
 */
internal class AndroidLocalWorkService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        running = true
        startForeground(
            AndroidLocalWorkNotification.ID,
            AndroidLocalWorkNotification.build(this, LocalWorkTracker.shared.state.value),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
        wakeLock = (getSystemService(POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "shinsou:local-work")
            .apply { setReferenceCounted(false) }
        scope.launch {
            var shownAt = 0L
            LocalWorkTracker.shared.state.collect { work ->
                if (work == null) {
                    stopSelf()
                } else {
                    // Renewed while the work reports; a stalled work lets the screen-off CPU sleep again.
                    wakeLock?.acquire(WAKE_LOCK_TIMEOUT_MS)
                    val now = System.currentTimeMillis()
                    // A pass reports every chunk it reads: the notification is redrawn at a pace the system accepts.
                    if (now - shownAt >= MIN_UPDATE_INTERVAL_MS || work.cancelRequested) {
                        shownAt = now
                        AndroidLocalWorkNotification.update(this@AndroidLocalWorkService, work)
                    }
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when {
            intent?.action == AndroidLocalWorkNotification.ACTION_CANCEL -> LocalWorkTracker.shared.requestCancel()
            !LocalWorkTracker.shared.isRunning -> stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        // The time Android gives a data-sync service is up. The work is stopped where it can be continued from, and the service goes.
        LocalWorkTracker.shared.requestStopBySystem()
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        wakeLock?.takeIf { it.isHeld }?.release()
        running = false
        super.onDestroy()
    }

    companion object {
        private const val WAKE_LOCK_TIMEOUT_MS = 10 * 60 * 1000L
        private const val MIN_UPDATE_INTERVAL_MS = 500L

        @Volatile
        private var running = false

        /** Whether the service is up; for the host that starts and stops it. */
        val isRunning: Boolean get() = running

        fun start(context: Context) {
            if (running) return
            runCatching {
                context.startForegroundService(Intent(context, AndroidLocalWorkService::class.java))
            }.onFailure {
                // Only allowed while the app is visible (which it is: the user started the work there); the work runs on without it.
                Log.w("ShinsouLocalWork", "Could not start the long-work service", it)
            }
        }

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, AndroidLocalWorkService::class.java)) }
        }
    }
}
