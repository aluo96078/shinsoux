package dev.shinsou.kmp

import dev.shinsou.kmp.ui.work.LocalWorkHosting
import dev.shinsou.kmp.ui.work.LocalWorkTracker
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import platform.UIKit.UIApplication
import platform.UIKit.UIBackgroundTaskIdentifier
import platform.UIKit.UIBackgroundTaskInvalid

/**
 * What iOS can do for a long local work (docs/architecture/0011 section 3.8, stage S8): nothing that lasts. The app must stay in the
 * foreground ([dev.shinsou.kmp.ui.LongWorkHosting.NEEDS_FOREGROUND], which the work's card says), so while a work runs the screen does not
 * sleep, and when the user leaves anyway a UIKit background task asks for the seconds the system gives to wind up. When those are over
 * the work is stopped cleanly ([LocalWorkTracker.requestStopBySystem]): what it saved stays, and importing the same file again continues.
 */
@OptIn(ExperimentalForeignApi::class)
internal class IosLocalWorkKeeper(
    private val tracker: LocalWorkTracker = LocalWorkTracker.shared,
) {
    private var taskId: UIBackgroundTaskIdentifier = UIBackgroundTaskInvalid
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val hosting = LocalWorkHosting(
        tracker = tracker,
        scope = scope,
        // At once: the seconds a background task grants are the ones after the user has left, and a work may be left a moment after it starts.
        startAfterMillis = 0L,
        onStart = { begin() },
        onStop = { end() },
    )

    /** Starts watching the tracker; once per process. */
    fun attach() = hosting.start()

    private fun begin() {
        UIApplication.sharedApplication.idleTimerDisabled = true
        if (taskId != UIBackgroundTaskInvalid) return
        taskId = UIApplication.sharedApplication.beginBackgroundTaskWithName("shinsou-local-work") {
            // Called on the main thread just before the app is suspended: wind the work up where it can be continued from.
            tracker.requestStopBySystem()
            end()
        }
    }

    private fun end() {
        UIApplication.sharedApplication.idleTimerDisabled = false
        if (taskId == UIBackgroundTaskInvalid) return
        UIApplication.sharedApplication.endBackgroundTask(taskId)
        taskId = UIBackgroundTaskInvalid
    }
}
