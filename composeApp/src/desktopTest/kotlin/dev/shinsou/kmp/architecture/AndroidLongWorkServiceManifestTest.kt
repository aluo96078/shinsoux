package dev.shinsou.kmp.architecture

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * docs/architecture/0011 stage S8: the foreground service of a long import is declared the way Android 14 and 15 want it: its own
 * service element of type `dataSync`, not exported, with the permissions of a data-sync foreground service and of the notification, and
 * the class that answers the system's timeout of such a service.
 */
class AndroidLongWorkServiceManifestTest {
    private val manifest = File("src/androidMain/AndroidManifest.xml").readText()
    private val service = File("src/androidMain/kotlin/dev/shinsou/kmp/AndroidLocalWorkService.kt").readText()

    private fun serviceElement(name: String): String {
        val start = manifest.indexOf("""android:name="dev.shinsou.kmp.$name"""")
        assertTrue(start >= 0, "$name is declared")
        val open = manifest.lastIndexOf("<service", start)
        return manifest.substring(open, manifest.indexOf("/>", start) + 2)
    }

    @Test
    fun theServiceIsADataSyncForegroundServiceThatIsNotExported() {
        val element = serviceElement("AndroidLocalWorkService")
        assertTrue("""android:foregroundServiceType="dataSync"""" in element, element)
        assertTrue("""android:exported="false"""" in element, element)
    }

    @Test
    fun theManifestHasThePermissionsOfAForegroundServiceAndOfItsNotification() {
        listOf(
            "android.permission.FOREGROUND_SERVICE",
            "android.permission.FOREGROUND_SERVICE_DATA_SYNC",
            "android.permission.POST_NOTIFICATIONS",
        ).forEach { permission -> assertTrue("""<uses-permission android:name="$permission" />""" in manifest, "$permission is requested") }
    }

    @Test
    fun theServiceStartsInTheForegroundWithTheDataSyncTypeAndAnswersTheTimeoutOfAndroid15() {
        assertTrue("startForeground(" in service && "FOREGROUND_SERVICE_TYPE_DATA_SYNC" in service)
        assertTrue("override fun onTimeout(startId: Int, fgsType: Int)" in service, "Android 15 calls it when the time of a data-sync service is up")
        // The timeout stops the work where it can be continued from, and leaves the foreground.
        val timeout = service.substringAfter("override fun onTimeout").substringBefore("override fun onDestroy")
        assertTrue("requestStopBySystem()" in timeout && "stopSelf()" in timeout, timeout)
    }

    @Test
    fun theServiceEndsWhenTheWorkDoesAndNeverSticks() {
        assertTrue("if (work == null)" in service && "stopSelf()" in service)
        assertTrue("START_NOT_STICKY" in service, "the system does not restart it after the process is gone: the file is imported again instead")
        assertTrue("ACTION_CANCEL" in service && "requestCancel()" in service, "the notification's button cancels the work")
    }

    @Test
    fun theWorkRunsWithoutTheNotificationPermission() {
        // A refused start of the service, or a notification that cannot be shown, never fails the work: it only logs.
        val host = File("src/androidMain/kotlin/dev/shinsou/kmp/AndroidLocalWorkService.kt").readText()
        assertTrue("runCatching" in host && "Could not start the long-work service" in host)
    }
}
