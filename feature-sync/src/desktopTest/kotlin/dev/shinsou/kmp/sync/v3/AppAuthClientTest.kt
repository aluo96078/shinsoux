package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.crypto.SodiumPrimitives
import dev.shinsou.kmp.crypto.e2ee.Base64Url
import dev.shinsou.kmp.crypto.e2ee.E2ee
import dev.shinsou.kmp.sync.v3.passkey.AppAuthClient
import dev.shinsou.kmp.sync.v3.passkey.AuthCodeResult
import dev.shinsou.kmp.sync.v3.passkey.PasskeyAuthRequest
import dev.shinsou.kmp.sync.v3.passkey.PasskeyAuthenticator
import dev.shinsou.kmp.sync.v3.passkey.PasskeyDevice
import dev.shinsou.kmp.sync.v3.passkey.PasskeyException
import dev.shinsou.kmp.sync.v3.passkey.PasskeyFailure
import dev.shinsou.kmp.sync.v3.passkey.PasskeyIntent
import io.ktor.http.Url
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** ADR-0015 §6.6: PKCE, the state check, the authorize URL, the exchange and the sealedPrf opening. */
class AppAuthClientTest {
    private val device = PasskeyDevice("Pixel 9", "android", "2.0.0")
    private val appAuth = WireAppAuth()

    /** A browser that records the request and answers with whatever [answer] makes of it. */
    private class Recorder(override val supported: Boolean = true, val answer: (PasskeyAuthRequest) -> AuthCodeResult) : PasskeyAuthenticator {
        val requests = mutableListOf<PasskeyAuthRequest>()
        override suspend fun authorize(request: PasskeyAuthRequest): AuthCodeResult {
            requests += request
            return answer(request)
        }
    }

    private fun echo(request: PasskeyAuthRequest) = AuthCodeResult("the-code", request.state, "shinsou://auth/callback")

    private fun handoff(intent: PasskeyIntent = PasskeyIntent.Login, epk: ByteArray? = null) =
        AppAuthClient.Handoff("https://sync.example.com", appAuth, intent, device, epk)

    private fun reply(intent: String = "login") = WireAppTokenResponse(intent = intent)

    @Test
    fun theChallengeIsTheS256OfAThirtyTwoByteVerifier() = runBlocking<Unit> {
        val browser = Recorder(answer = ::echo)
        val sent = mutableListOf<WireAppTokenRequest>()
        val client = AppAuthClient(browser)
        client.run(handoff()) { request, _ -> sent += request; reply() }
        client.run(handoff()) { request, _ -> sent += request; reply() }

        val verifier = sent.first().codeVerifier
        assertTrue(Regex("^[A-Za-z0-9_-]{43}$").matches(verifier), "32 random bytes, base64url: $verifier")
        assertEquals(32, Base64Url.decode(verifier)?.size)
        val expected = Base64Url.encode(MessageDigest.getInstance("SHA-256").digest(verifier.encodeToByteArray()))
        assertEquals(expected, browser.requests.first().codeChallenge)
        assertEquals(43, browser.requests.first().codeChallenge.length)
        assertNotEquals(sent[0].codeVerifier, sent[1].codeVerifier)
        assertNotEquals(browser.requests[0].state, browser.requests[1].state)
        assertTrue(Regex("^[A-Za-z0-9._~-]{1,256}$").matches(browser.requests[0].state))
    }

    @Test
    fun theChallengeMatchesTheRfc7636Example() {
        assertEquals("E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM", AppAuthClient.challengeOf("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"))
    }

    @Test
    fun theAuthorizeUrlCarriesEveryParameter() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val epk = SodiumPrimitives.randomBytes(32)
        val browser = Recorder(answer = ::echo)
        AppAuthClient(browser).run(handoff(PasskeyIntent.Prf, epk)) { _, _ -> reply("prf") }
        val request = browser.requests.single()
        val url = Url(request.urlFor("http://127.0.0.1:50123/callback"))

        assertEquals("sync.example.com", url.host)
        assertEquals("/app-auth", url.encodedPath)
        assertEquals("shinsou-app", url.parameters["client"])
        assertEquals("prf", url.parameters["intent"])
        assertEquals("http://127.0.0.1:50123/callback", url.parameters["redirect_uri"])
        assertEquals(request.codeChallenge, url.parameters["code_challenge"])
        assertEquals(request.state, url.parameters["state"])
        assertContentEquals(epk, Base64Url.decode(url.parameters["epk"].orEmpty()))
        val deviceJson = Json.parseToJsonElement(Base64Url.decode(url.parameters["device"].orEmpty())!!.decodeToString()).jsonObject
        assertEquals("Pixel 9", deviceJson.getValue("name").jsonPrimitive.content)
        assertEquals("android", deviceJson.getValue("platform").jsonPrimitive.content)
        assertEquals("2.0.0", deviceJson.getValue("appVersion").jsonPrimitive.content)
    }

    @Test
    fun aLoginWithoutEpkSendsNone() = runBlocking<Unit> {
        val browser = Recorder(answer = ::echo)
        AppAuthClient(browser).run(handoff()) { _, _ -> reply() }
        assertNull(Url(browser.requests.single().urlFor("shinsou://auth/callback")).parameters["epk"])
    }

    @Test
    fun aDifferentStateIsRefusedBeforeTheCodeIsExchanged() = runBlocking<Unit> {
        var exchanged = false
        val client = AppAuthClient(Recorder { AuthCodeResult("c", "another-state", "shinsou://auth/callback") })
        val failure = assertFailsWith<PasskeyException> { client.run(handoff()) { _, _ -> exchanged = true; reply() } }
        assertEquals(PasskeyFailure.Protocol, failure.failure)
        assertEquals(false, exchanged)
    }

    @Test
    fun theExchangeUsesTheRedirectUriTheBrowserReportedAndTheConfiguredTokenPath() = runBlocking<Unit> {
        val client = AppAuthClient(Recorder { AuthCodeResult("c1", it.state, "http://127.0.0.1:4000/callback") })
        var seen: WireAppTokenRequest? = null
        var path: String? = null
        client.run(handoff()) { request, tokenPath -> seen = request; path = tokenPath; reply() }
        assertEquals("c1", seen?.code)
        assertEquals("http://127.0.0.1:4000/callback", seen?.redirectUri)
        assertEquals("/api/v1/auth/app/token", path)
    }

    @Test
    fun anAnswerForAnotherIntentIsRefused() = runBlocking<Unit> {
        val client = AppAuthClient(Recorder(answer = ::echo))
        val failure = assertFailsWith<PasskeyException> { client.run(handoff(PasskeyIntent.Login)) { _, _ -> reply("enroll") } }
        assertEquals(PasskeyFailure.Protocol, failure.failure)
    }

    @Test
    fun anUnsupportedAuthenticatorNeverOpensTheBrowser() = runBlocking<Unit> {
        val browser = Recorder(supported = false, answer = ::echo)
        val failure = assertFailsWith<PasskeyException> { AppAuthClient(browser).run(handoff()) { _, _ -> reply() } }
        assertEquals(PasskeyFailure.Unavailable, failure.failure)
        assertTrue(browser.requests.isEmpty())
    }

    // ---- sealedPrf -----------------------------------------------------------------------------

    @Test
    fun sealedPrfOpensWithTheEphemeralKeyAndTheMatchingCredential() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val keys = E2ee.newDeviceKeyPair()
        val credential = byteArrayOf(1, 2, 3, 4, 5)
        val kPrf = SodiumPrimitives.randomBytes(32)
        val response = WireAppTokenResponse(
            intent = "prf",
            sealedPrf = E2ee.sealPrf(credential, kPrf, keys.publicKey),
            credentialId = Base64Url.encode(credential),
        )
        val opened = assertNotNull(AppAuthClient.openPrf(response, keys))
        assertContentEquals(credential, opened.credentialId)
        assertContentEquals(kPrf, opened.kPrf)
    }

    @Test
    fun sealedPrfIsRejectedWhenTheCredentialIdDiffers() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val keys = E2ee.newDeviceKeyPair()
        val kPrf = SodiumPrimitives.randomBytes(32)
        // The seal names credential 1; the server's answer names credential 2.
        val response = WireAppTokenResponse(
            intent = "prf",
            sealedPrf = E2ee.sealPrf(byteArrayOf(1), kPrf, keys.publicKey),
            credentialId = Base64Url.encode(byteArrayOf(2)),
        )
        assertNull(AppAuthClient.openPrf(response, keys))
    }

    @Test
    fun sealedPrfIsRejectedForAnotherKeyAndWhenPartsAreMissing() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val keys = E2ee.newDeviceKeyPair()
        val other = E2ee.newDeviceKeyPair()
        val credential = byteArrayOf(7)
        val sealed = E2ee.sealPrf(credential, SodiumPrimitives.randomBytes(32), other.publicKey)
        val id = Base64Url.encode(credential)
        assertNull(AppAuthClient.openPrf(WireAppTokenResponse("prf", sealedPrf = sealed, credentialId = id), keys), "sealed for another key")
        assertNull(AppAuthClient.openPrf(WireAppTokenResponse("prf", sealedPrf = null, credentialId = id), keys), "no sealedPrf")
        assertNull(AppAuthClient.openPrf(WireAppTokenResponse("prf", sealedPrf = sealed, credentialId = null), keys), "no credentialId")
        assertNull(AppAuthClient.openPrf(WireAppTokenResponse("prf", sealedPrf = "not-base64!", credentialId = id), keys), "garbage")
    }
}
