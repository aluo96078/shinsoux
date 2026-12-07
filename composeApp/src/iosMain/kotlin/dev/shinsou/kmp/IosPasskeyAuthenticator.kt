@file:OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)

package dev.shinsou.kmp

import dev.shinsou.kmp.sync.v3.passkey.AuthCodeResult
import dev.shinsou.kmp.sync.v3.passkey.PasskeyAuthRequest
import dev.shinsou.kmp.sync.v3.passkey.PasskeyAuthenticator
import dev.shinsou.kmp.sync.v3.passkey.PasskeyCancelledException
import dev.shinsou.kmp.sync.v3.passkey.PasskeyException
import dev.shinsou.kmp.sync.v3.passkey.PasskeyFailure
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import platform.AuthenticationServices.ASPresentationAnchor
import platform.AuthenticationServices.ASWebAuthenticationPresentationContextProvidingProtocol
import platform.AuthenticationServices.ASWebAuthenticationSession
import platform.AuthenticationServices.ASWebAuthenticationSessionErrorCodeCanceledLogin
import platform.AuthenticationServices.ASWebAuthenticationSessionErrorDomain
import platform.Foundation.NSURL
import platform.Foundation.NSURLComponents
import platform.Foundation.NSURLQueryItem
import platform.UIKit.UIApplication
import platform.UIKit.UIWindow
import platform.darwin.NSObject
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Passkey 的瀏覽器交接（iOS，ADR-0015 §6.6）：`ASWebAuthenticationSession`，callback scheme 為
 * `shinsou`。`prefersEphemeralWebBrowserSession = false`，沿用 Safari 的登入狀態與 iCloud 鑰匙圈裡的
 * Passkey。系統自己攔下 `shinsou://auth/callback`，不經過 App 的 deep link 處理。
 */
internal class IosPasskeyAuthenticator : PasskeyAuthenticator {
    override val supported: Boolean get() = true

    /** 進行中的 session 與它的視窗提供者：`presentationContextProvider` 是弱參照，要自己握住。 */
    private var active: Pair<ASWebAuthenticationSession, PresentationProvider>? = null

    override suspend fun authorize(request: PasskeyAuthRequest): AuthCodeResult = withContext(Dispatchers.Main) {
        val url = NSURL.URLWithString(request.urlFor(REDIRECT_URI))
            ?: throw PasskeyException(PasskeyFailure.Protocol, "The sign-in address is not valid")
        // 整體期限（與桌面、Android 一致）：逾時會取消協程，invokeOnCancellation 隨之取消 session。
        withTimeoutOrNull(TIMEOUT_MILLIS) { awaitSession(url) }
            ?: throw PasskeyException(PasskeyFailure.Timeout, "The browser did not answer in time")
    }

    private suspend fun awaitSession(url: NSURL): AuthCodeResult =
        suspendCancellableCoroutine { continuation ->
            val session = ASWebAuthenticationSession(
                uRL = url,
                callbackURLScheme = CALLBACK_SCHEME,
                completionHandler = { callback, error ->
                    active = null
                    when {
                        callback != null -> continuation.resumeWith(runCatching { result(callback) })
                        error != null && error.domain == ASWebAuthenticationSessionErrorDomain &&
                            error.code == ASWebAuthenticationSessionErrorCodeCanceledLogin -> continuation.resumeWithException(PasskeyCancelledException())
                        else -> continuation.resumeWithException(PasskeyException(PasskeyFailure.Unavailable, "The sign-in session failed"))
                    }
                },
            )
            val provider = PresentationProvider()
            session.presentationContextProvider = provider
            session.prefersEphemeralWebBrowserSession = false
            active = session to provider
            continuation.invokeOnCancellation {
                active = null
                session.cancel()
            }
            if (!session.start()) {
                active = null
                continuation.resumeWithException(PasskeyException(PasskeyFailure.Unavailable, "The sign-in session could not start"))
            }
        }

    private fun result(callback: NSURL): AuthCodeResult {
        val items = NSURLComponents(uRL = callback, resolvingAgainstBaseURL = false).queryItems
            ?.filterIsInstance<NSURLQueryItem>().orEmpty()
        fun value(name: String): String? = items.firstOrNull { it.name == name }?.value
        val code = value("code")
        return when {
            code != null -> AuthCodeResult(code, value("state").orEmpty(), REDIRECT_URI)
            value("error") != null -> throw PasskeyCancelledException()
            else -> throw PasskeyException(PasskeyFailure.Protocol, "The callback carried no code")
        }
    }

    private class PresentationProvider : NSObject(), ASWebAuthenticationPresentationContextProvidingProtocol {
        override fun presentationAnchorForWebAuthenticationSession(session: ASWebAuthenticationSession): ASPresentationAnchor {
            val windows = UIApplication.sharedApplication.windows.filterIsInstance<UIWindow>()
            return windows.firstOrNull { it.isKeyWindow() } ?: windows.firstOrNull() ?: UIWindow()
        }
    }

    private companion object {
        const val CALLBACK_SCHEME = "shinsou"
        const val REDIRECT_URI = "shinsou://auth/callback"

        /** 等使用者完成登入的上限；與桌面、Android 一致。 */
        const val TIMEOUT_MILLIS = 5 * 60_000L
    }
}
