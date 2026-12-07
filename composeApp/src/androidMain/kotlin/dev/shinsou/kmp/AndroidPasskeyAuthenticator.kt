package dev.shinsou.kmp

import android.app.Activity
import android.net.Uri
import androidx.browser.customtabs.CustomTabsIntent
import dev.shinsou.kmp.app.PasskeyCallbackLink
import dev.shinsou.kmp.sync.v3.passkey.AuthCodeResult
import dev.shinsou.kmp.sync.v3.passkey.PasskeyAuthRequest
import dev.shinsou.kmp.sync.v3.passkey.PasskeyAuthenticator
import dev.shinsou.kmp.sync.v3.passkey.PasskeyCancelledException
import dev.shinsou.kmp.sync.v3.passkey.PasskeyException
import dev.shinsou.kmp.sync.v3.passkey.PasskeyFailure
import dev.shinsou.kmp.sync.v3.passkey.passkeyFailure
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicReference

/**
 * Passkey 的瀏覽器交接（Android，ADR-0015 §6.6）：用 Custom Tabs 開 `/app-auth`，伺服器導回
 * `shinsou://auth/callback?code=…&state=…` 時由 [PasskeyCallbackActivity] 轉進來（[onCallback]）。
 *
 * 整個 process 只有一個：組合根與 Activity 共用同一份，Activity 在前景時 [attach] 自己。使用者關掉
 * Custom Tab 不會有回呼；Activity 在離開後回到前景（[onResumed]）時，若這次交接還沒收到回呼，
 * 寬限一小段時間後視為取消。
 */
internal object AndroidPasskeyAuthenticator : PasskeyAuthenticator {
    internal const val CALLBACK_SCHEME = "shinsou"
    internal const val CALLBACK_HOST = "auth"
    internal const val CALLBACK_PATH = "/callback"
    internal const val REDIRECT_URI = "$CALLBACK_SCHEME://$CALLBACK_HOST$CALLBACK_PATH"

    /** 等瀏覽器的上限；與桌面一致。 */
    private const val TIMEOUT_MILLIS = 5 * 60_000L

    /** 回到前景後還沒收到回呼時的寬限（回呼的 intent 可能晚於 onResume 幾百毫秒）。 */
    private const val CANCEL_GRACE_MILLIS = 1_500L

    private class Pending(val state: String) {
        val result = CompletableDeferred<AuthCodeResult>()

        @Volatile
        var sawPause = false
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val pending = AtomicReference<Pending?>(null)

    @Volatile
    private var activity: WeakReference<Activity>? = null

    override val supported: Boolean get() = activity?.get() != null

    fun attach(host: Activity) {
        activity = WeakReference(host)
    }

    fun detach(host: Activity) {
        if (activity?.get() === host) activity = null
    }

    /** 前景的 Activity 離開畫面（開啟 Custom Tab 就會走到這裡）。 */
    fun onPaused() {
        pending.get()?.sawPause = true
    }

    /** 回到前景：交接途中離開過、現在還沒有回呼，就是使用者關掉了瀏覽器。 */
    fun onResumed() {
        val waiting = pending.get() ?: return
        if (!waiting.sawPause) return
        scope.launch {
            delay(CANCEL_GRACE_MILLIS)
            if (pending.get() === waiting) waiting.result.completeExceptionally(PasskeyCancelledException())
        }
    }

    /**
     * [PasskeyCallbackActivity] 收到 `shinsou://auth/callback`：完整驗證（scheme/host/path、階層式、
     * state 符合進行中的交接）通過才把結果交給等待中的交接並回傳 true；無效一律忽略並回傳 false，
     * 呼叫端據此決定要不要叫起主畫面。
     */
    fun onCallback(data: Uri?): Boolean {
        val waiting = pending.get()
        // 非階層式的 Uri 不能呼叫 getQueryParameter（會丟 UnsupportedOperationException），直接拒絕。
        val parsed = if (waiting != null && data != null && data.isHierarchical) PasskeyCallbackLink.parse(data.toString(), waiting.state) else null
        if (waiting == null || parsed == null) return false
        when (parsed) {
            is PasskeyCallbackLink.Parsed.Code -> waiting.result.complete(AuthCodeResult(parsed.code, waiting.state, REDIRECT_URI))
            PasskeyCallbackLink.Parsed.Cancelled -> waiting.result.completeExceptionally(PasskeyCancelledException())
            PasskeyCallbackLink.Parsed.NoCode ->
                waiting.result.completeExceptionally(PasskeyException(PasskeyFailure.Protocol, "The callback carried no code"))
        }
        return true
    }

    override suspend fun authorize(request: PasskeyAuthRequest): AuthCodeResult {
        val host = activity?.get() ?: passkeyFailure(PasskeyFailure.Unavailable, "No window to open the browser from")
        val waiting = Pending(request.state)
        // 同時只有一次交接：新的取代舊的，舊的視為取消。
        pending.getAndSet(waiting)?.result?.completeExceptionally(PasskeyCancelledException())
        try {
            CustomTabsIntent.Builder().build().launchUrl(host, Uri.parse(request.urlFor(REDIRECT_URI)))
            return withTimeoutOrNull(TIMEOUT_MILLIS) { waiting.result.await() }
                ?: passkeyFailure(PasskeyFailure.Timeout, "The browser did not answer in time")
        } catch (missing: android.content.ActivityNotFoundException) {
            passkeyFailure(PasskeyFailure.Unavailable, "No browser is available", missing)
        } finally {
            pending.compareAndSet(waiting, null)
        }
    }
}
