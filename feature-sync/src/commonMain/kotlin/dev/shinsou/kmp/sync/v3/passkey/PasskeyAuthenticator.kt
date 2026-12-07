package dev.shinsou.kmp.sync.v3.passkey

import dev.shinsou.kmp.crypto.e2ee.Base64Url
import dev.shinsou.kmp.sync.v3.SyncApiException
import io.ktor.http.encodeURLParameter
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** 瀏覽器交接的目的（`/app-auth?intent=`，伺服器 `docs/spec/passkey.md` §10.1）。 */
public enum class PasskeyIntent(public val wire: String) {
    /** 用 Passkey 登入（新裝置）。 */
    Login("login"),

    /** 用 Passkey 建立只有 Passkey 的帳號。 */
    Register("register"),

    /** 在已登入的帳號新增一把 Passkey。 */
    Enroll("enroll"),

    /** 為已解鎖的 App 取得 PRF 金鑰（加入 PRF 解鎖，或在鎖定時解鎖）。 */
    Prf("prf"),

    /** 只取得近期驗證（取代密碼）。 */
    Reauth("reauth"),
}

/** 這個 App 實例的名稱、平台與版本；網頁顯示「要把帳號交給哪個裝置」。 */
public data class PasskeyDevice(val name: String, val platform: String, val appVersion: String?, val installationId: String? = null, val installationSecret: String? = null)

/**
 * 一次 `/app-auth` 的請求。[authorizeUrl] 是伺服器的授權頁（不含 query），[codeChallenge]、[state]
 * 與 [epk] 都是 b64u 字串。平台實作只決定 `redirect_uri`，再用 [urlFor] 組出要開啟的網址。
 */
public class PasskeyAuthRequest(
    public val authorizeUrl: String,
    public val intent: PasskeyIntent,
    public val device: PasskeyDevice,
    public val codeChallenge: String,
    public val state: String,
    public val epk: String?,
) {
    /** 加上全部 query 參數後的網址；`redirect_uri` 由平台實作提供。 */
    public fun urlFor(redirectUri: String): String {
        val deviceJson = buildJsonObject {
            put("name", device.name)
            put("platform", device.platform)
            device.appVersion?.let { put("appVersion", it) }
            device.installationId?.let { put("installationId", it) }
        }.toString()
        val params = buildList {
            add("client" to CLIENT)
            add("intent" to intent.wire)
            add("redirect_uri" to redirectUri)
            add("code_challenge" to codeChallenge)
            add("state" to state)
            add("device" to Base64Url.encode(deviceJson.encodeToByteArray()))
            epk?.let { add("epk" to it) }
        }
        return authorizeUrl + "?" + params.joinToString("&") { (key, value) -> "$key=${value.encodeURLParameter()}" }
    }

    private companion object {
        const val CLIENT = "shinsou-app"
    }
}

/** 瀏覽器導回 `redirect_uri` 時帶的授權碼與 state；[redirectUri] 是實際使用的那一個，兌換時要逐字重送。 */
public data class AuthCodeResult(val code: String, val state: String, val redirectUri: String)

/**
 * 開啟系統瀏覽器完成 `/app-auth` 並取回授權碼（ADR-0015 §6.6）。Android 用 Custom Tabs、iOS 用
 * `ASWebAuthenticationSession`、桌面用 127.0.0.1 的一次性監聽。使用者取消丟 [PasskeyCancelledException]。
 */
public interface PasskeyAuthenticator {
    /** 這個裝置、這個版本能不能執行瀏覽器交接；false 時 UI 不顯示 Passkey 按鈕。 */
    public val supported: Boolean

    public suspend fun authorize(request: PasskeyAuthRequest): AuthCodeResult
}

/** 交接失敗的種類（不是伺服器的錯誤碼）。 */
public enum class PasskeyFailure(internal val code: String) {
    Cancelled("passkey_cancelled"),
    Unavailable("passkey_unavailable"),
    Protocol("passkey_protocol"),
    Timeout("passkey_timeout"),

    /** 這把 Passkey（或瀏覽器）沒有交出 PRF 結果，不能用來解鎖加密。 */
    PrfUnavailable("passkey_prf_unavailable"),
}

/** 瀏覽器交接在本機端失敗（取消、逾時、回呼不對）。繼承 [SyncApiException]，UI 照一般錯誤顯示。 */
public open class PasskeyException(public val failure: PasskeyFailure, message: String, cause: Throwable? = null) :
    SyncApiException(0, failure.code, message, cause = cause)

/** 丟出 [PasskeyException]；讓呼叫端的函式只有一個 throw。 */
public fun passkeyFailure(failure: PasskeyFailure, message: String, cause: Throwable? = null): Nothing =
    throw PasskeyException(failure, message, cause)

/** 使用者關掉瀏覽器或拒絕；UI 只需靜默回到原畫面。 */
public class PasskeyCancelledException(message: String = "The passkey sign-in was cancelled") :
    PasskeyException(PasskeyFailure.Cancelled, message)
