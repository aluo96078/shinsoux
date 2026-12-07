package dev.shinsou.kmp.ui.browse

import dev.shinsou.kmp.plugin.server.ServerSecret
import dev.shinsou.kmp.plugin.server.ServerUrlCredentials
import kotlin.test.Test
import kotlin.test.assertEquals

class MovedServerAddressTest {
    private val keyed = "http://10.0.0.5/api/opds/${ServerUrlCredentials.PLACEHOLDER}"

    @Test
    fun aMovedKeyedFeedIsTestedWithTheKeyEnteredAgain() {
        assertEquals("http://10.0.0.5/api/opds/abc-12345678", probedAddress(keyed, ServerSecret.ApiKey("abc-12345678"), moving = true))
        // Nothing to fill: no key, a key that cannot go in a URL, or a server being added.
        assertEquals(keyed, probedAddress(keyed, null, moving = true))
        assertEquals(keyed, probedAddress(keyed, ServerSecret.ApiKey("a b"), moving = true))
        assertEquals(keyed, probedAddress(keyed, ServerSecret.ApiKey("abc-12345678"), moving = false))
        assertEquals("http://10.0.0.5/opds", probedAddress("http://10.0.0.5/opds", ServerSecret.ApiKey("abc-12345678"), moving = true))
        // The host name stays as written, even one that spells the placeholder; only the feed is filled.
        val p = ServerUrlCredentials.PLACEHOLDER
        assertEquals("http://nas$p.lan:8080/api/opds/abc-12345678", probedAddress("http://nas$p.lan:8080/api/opds/$p", ServerSecret.ApiKey("abc-12345678"), moving = true))
        assertEquals("nas$p.lan?key=abc-12345678", probedAddress("nas$p.lan?key=$p", ServerSecret.ApiKey("abc-12345678"), moving = true))
    }
}
