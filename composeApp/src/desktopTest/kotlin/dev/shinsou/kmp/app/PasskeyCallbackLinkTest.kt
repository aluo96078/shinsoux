package dev.shinsou.kmp.app

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** ADR-0015 §6.6: Android 的 PasskeyCallbackActivity 只在這個驗證通過時才叫起主畫面。 */
class PasskeyCallbackLinkTest {
    private val state = "st4te-_Z"

    private fun parse(uri: String?, expected: String? = state) = PasskeyCallbackLink.parse(uri, expected)

    @Test
    fun aValidCallbackYieldsTheCode() {
        assertEquals(PasskeyCallbackLink.Parsed.Code("abc"), parse("shinsou://auth/callback?code=abc&state=$state"))
        assertEquals(PasskeyCallbackLink.Parsed.Code("abc"), parse("shinsou://auth/callback?state=$state&code=abc#frag"))
        assertEquals(PasskeyCallbackLink.Parsed.Code("a b+c/é"), parse("shinsou://auth/callback?code=a+b%2Bc%2F%C3%A9&state=$state"))
        assertEquals(PasskeyCallbackLink.Parsed.Code("😀"), parse("shinsou://auth/callback?code=%F0%9F%98%80&state=$state"))
        assertEquals(PasskeyCallbackLink.Parsed.Code("😀"), parse("shinsou://auth/callback?code=😀&state=$state"))
    }

    @Test
    fun errorAndMissingCodeAreDistinguished() {
        assertEquals(PasskeyCallbackLink.Parsed.Cancelled, parse("shinsou://auth/callback?error=access_denied&state=$state"))
        assertEquals(PasskeyCallbackLink.Parsed.NoCode, parse("shinsou://auth/callback?state=$state"))
        // code 與 error 同時出現時以 code 為準（與桌面一致）。
        assertEquals(PasskeyCallbackLink.Parsed.Code("c"), parse("shinsou://auth/callback?code=c&error=x&state=$state"))
    }

    @Test
    fun theStateMustMatchTheInFlightRequest() {
        assertNull(parse("shinsou://auth/callback?code=abc&state=other"))
        assertNull(parse("shinsou://auth/callback?code=abc"))
        assertNull(parse("shinsou://auth/callback?code=abc&state="))
        assertNull(parse("shinsou://auth/callback?code=abc&state=$state", expected = null), "no hand-off in flight")
        assertNull(parse("shinsou://auth/callback?code=abc&state=${state.uppercase()}"))
    }

    @Test
    fun schemeHostAndPathAreExact() {
        val query = "?code=abc&state=$state"
        listOf(
            "https://auth/callback", "SHINSOU://auth/callback", "shinsou://Auth/callback", "shinsou://auth/Callback",
            "shinsou://auth/callback/", "shinsou://auth/callbackx", "shinsou://auth/callback/x", "shinsou://auth//callback",
            "shinsou://auth", "shinsou://auth/", "shinsou://other/callback", "shinsou://auth.evil/callback",
            "shinsou://user@auth/callback", "shinsou://auth:80/callback", "shinsou://x@auth/callback", "shinsou://library",
        ).forEach { assertNull(parse(it + query), it) }
    }

    @Test
    fun nonHierarchicalAndMalformedLinksAreRejectedWithoutThrowing() {
        assertNull(parse(null))
        assertNull(parse(""))
        assertNull(parse("shinsou:auth/callback?code=abc&state=$state"), "opaque URI")
        assertNull(parse("shinsou:?code=abc&state=$state"))
        assertNull(parse("shinsou://auth/callback?code=%zz&state=$state"))
        assertNull(parse("shinsou://auth/callback?code=%&state=$state"))
        assertNull(parse("shinsou://auth/callback?code=%C3&state=$state"), "truncated UTF-8")
        assertNull(parse("shinsou://auth/callback?code=%FF%FE&state=$state"), "invalid UTF-8")
        assertNull(parse("shinsou://auth/callback?code=a&code=b&state=$state"), "ambiguous duplicate")
        assertNull(parse("shinsou://auth/callback?code=a&state=$state&state=$state"))
    }
}
