package dev.shinsou.kmp.sync.v3.passkey

import dev.shinsou.kmp.crypto.Sha256
import dev.shinsou.kmp.crypto.SodiumKeyPair
import dev.shinsou.kmp.crypto.SodiumPrimitives
import dev.shinsou.kmp.crypto.e2ee.Base64Url
import dev.shinsou.kmp.crypto.e2ee.E2ee
import dev.shinsou.kmp.sync.v3.WireAppAuth
import dev.shinsou.kmp.sync.v3.WireAppTokenRequest
import dev.shinsou.kmp.sync.v3.WireAppTokenResponse

/** 從 sealedPrf 取出的 PRF 金鑰：[credentialId] 是原始 bytes，[kPrf] 用完要清掉。 */
internal class PrfKey(val credentialId: ByteArray, val kPrf: ByteArray)

/**
 * 瀏覽器交接的 App 端（ADR-0015 §6.6）：PKCE（32 bytes 驗證器、S256）、`state` 檢查、授權頁網址、
 * 授權碼兌換，以及用一次性 X25519 私鑰開啟 sealedPrf。
 *
 * 兌換授權碼的 HTTP 呼叫由呼叫端以 [exchange] 提供：登入類 intent 不帶權杖，其他的要帶現有的 Bearer。
 */
internal class AppAuthClient(private val authenticator: PasskeyAuthenticator) {
    val supported: Boolean get() = authenticator.supported

    /** 一次交接的參數；[epk] 為 null 表示這次不處理 PRF。 */
    class Handoff(
        val baseUrl: String,
        val appAuth: WireAppAuth,
        val intent: PasskeyIntent,
        val device: PasskeyDevice,
        val epk: ByteArray?,
    )

    suspend fun run(
        handoff: Handoff,
        exchange: suspend (WireAppTokenRequest, tokenPath: String) -> WireAppTokenResponse,
    ): WireAppTokenResponse {
        if (!authenticator.supported) passkeyFailure(PasskeyFailure.Unavailable, "Passkey sign-in is not available on this device")
        SodiumPrimitives.initialize()
        val verifier = Base64Url.encode(SodiumPrimitives.randomBytes(VERIFIER_BYTES))
        val state = Base64Url.encode(SodiumPrimitives.randomBytes(STATE_BYTES))
        val request = PasskeyAuthRequest(
            authorizeUrl = handoff.baseUrl + handoff.appAuth.authorizePath,
            intent = handoff.intent,
            device = handoff.device,
            codeChallenge = challengeOf(verifier),
            state = state,
            epk = handoff.epk?.let(Base64Url::encode),
        )
        val result = authenticator.authorize(request)
        if (result.state != state) passkeyFailure(PasskeyFailure.Protocol, "The browser answered with another state")
        val response = exchange(WireAppTokenRequest(result.code, verifier, result.redirectUri, handoff.device.installationSecret), handoff.appAuth.tokenPath)
        if (response.intent != handoff.intent.wire) passkeyFailure(PasskeyFailure.Protocol, "The server answered another intent")
        return response
    }

    internal companion object {
        const val VERIFIER_BYTES = 32
        const val STATE_BYTES = 16

        /** `base64url(SHA-256(code_verifier))`，43 字元。 */
        fun challengeOf(verifier: String): String = Base64Url.encode(Sha256.digest(verifier.encodeToByteArray()))

        /**
         * 用一次性私鑰開 [response] 的 sealedPrf：前綴、credentialId（與回應的 credentialId 逐位元比對）
         * 都吻合才回傳；任何一步失敗回傳 null（當作這把 Passkey 沒有可用的 wrap，不中斷流程）。
         */
        fun openPrf(response: WireAppTokenResponse, keys: SodiumKeyPair): PrfKey? {
            val credentialId = response.credentialId?.let(Base64Url::decode)
            val sealed = response.sealedPrf
            val kPrf = if (credentialId != null && sealed != null) {
                E2ee.openSealedPrf(sealed, keys.publicKey, keys.privateKey, credentialId)
            } else {
                null
            }
            return if (credentialId != null && kPrf != null) PrfKey(credentialId, kPrf) else null
        }
    }
}
