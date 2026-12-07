package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.crypto.e2ee.Base64Url
import dev.shinsou.kmp.crypto.e2ee.E2ee
import dev.shinsou.kmp.sync.v3.passkey.AuthCodeResult
import dev.shinsou.kmp.sync.v3.passkey.PasskeyAuthRequest
import dev.shinsou.kmp.sync.v3.passkey.PasskeyAuthenticator
import dev.shinsou.kmp.sync.v3.passkey.PasskeyCancelledException
import dev.shinsou.kmp.sync.v3.passkey.PasskeyIntent

/**
 * 測試用的「瀏覽器頁面」：收到 [PasskeyAuthRequest] 後做網頁會做的事（向 [FakeSyncServer] 領一個授權碼，
 * 需要時用 epk 封裝 K_prf），再把授權碼交回。每個欄位控制一種情境。
 */
internal class FakePasskeyBrowser(private val server: FakeSyncServer, var username: String = "alice") : PasskeyAuthenticator {
    override var supported: Boolean = true

    /** 使用者關掉瀏覽器。 */
    var cancel = false

    /** 這次斷言用的 Passkey 與它的 K_prf；null 表示認證器沒有交出 PRF 結果。 */
    var credentialId: ByteArray? = byteArrayOf(9, 8, 7, 6)
    var kPrf: ByteArray? = null

    /** sealedPrf 內容裡寫的是另一把 credentialId（回應的 credentialId 不變）。 */
    var sealUnderOtherCredential = false

    /** 導回的 state 被改過。 */
    var tamperState = false

    val requests: MutableList<PasskeyAuthRequest> = mutableListOf()

    override suspend fun authorize(request: PasskeyAuthRequest): AuthCodeResult {
        requests += request
        if (cancel) throw PasskeyCancelledException()
        if (request.intent == PasskeyIntent.Register) server.createPasswordlessAccount(username)
        val credential = credentialId
        val key = kPrf
        val epk = request.epk?.let(Base64Url::decode)
        val sealed = if (credential != null && key != null && epk != null) {
            E2ee.sealPrf(if (sealUnderOtherCredential) byteArrayOf(1, 1, 1) else credential, key, epk)
        } else {
            null
        }
        val redirect = "shinsou://auth/callback"
        // What the web page sees is the URL: the `device` query parameter may carry the installation id but never its secret (the web page refuses it).
        val query = request.urlFor(redirect).substringAfter("device=").substringBefore('&')
        val queryDevice = Base64Url.decode(java.net.URLDecoder.decode(query, "UTF-8"))?.decodeToString().orEmpty()
        check("installationSecret" !in queryDevice) { "The /app-auth URL must not carry installationSecret" }
        val device = WireDeviceInfo(request.device.name, request.device.platform, request.device.appVersion, request.device.installationId)
        val code = server.issueAppCode(username, request.intent.wire, request.codeChallenge, redirect, device, sealed, credential)
        return AuthCodeResult(code, if (tamperState) "tampered" else request.state, redirect)
    }
}
