package dev.shinsou.kmp.architecture

import dev.shinsou.kmp.navigation.DeepLinkParser
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * ADR-0015 §6.6: `shinsou://auth/callback` (the passkey hand-off) goes to PasskeyCallbackActivity and every
 * other `shinsou://` link still goes to MainActivity. Two activities must not match the same URL (the system
 * would ask which one to open), so MainActivity lists the hosts DeepLinkParser knows instead of the whole scheme.
 */
class AndroidDeepLinkManifestTest {
    // R5-1: the tests run in composeApp/.
    private val manifest = File("src/androidMain/AndroidManifest.xml").readText()
    private val dataElement = Regex("""<data\s+android:scheme="shinsou"([^>]*)/>""")

    private fun activityBlock(name: String): String {
        val start = manifest.indexOf("""android:name="dev.shinsou.kmp.$name"""")
        assertTrue(start >= 0, "$name is declared")
        return manifest.substring(start, manifest.indexOf("</activity>", start))
    }

    private fun hostsOf(block: String): List<String?> =
        dataElement.findAll(block).map { Regex("""android:host="([^"]+)"""").find(it.groupValues[1])?.groupValues?.get(1) }.toList()

    @Test
    fun mainActivityListsEveryLinkHostAndNotTheWholeScheme() {
        val hosts = hostsOf(activityBlock("MainActivity"))
        assertTrue(null !in hosts, "a scheme-only filter would also take shinsou://auth/callback")
        // Every route DeepLinkParser accepts (its first path segment is the manifest host).
        val accepted = listOf(
            "library", "updates", "history", "browse", "more", "settings", "manga/1", "chapter/2/1",
            "add-repository?url=https%3A%2F%2Fexample.com&fingerprint=abc", "add-dev-repository?url=https%3A%2F%2Fexample.com",
        )
        accepted.filter { DeepLinkParser.parse("shinsou://$it") != null }.forEach { route ->
            assertTrue(route.substringBefore('/').substringBefore('?') in hosts, "MainActivity takes shinsou://$route")
        }
        assertTrue(hosts.containsAll(listOf("library", "manga", "chapter", "settings")))
    }

    @Test
    fun theCallbackActivityTakesOnlyTheCallback() {
        val block = activityBlock("PasskeyCallbackActivity")
        assertEquals(listOf("auth"), hostsOf(block))
        assertNotNull(Regex("""android:path="/callback"""").find(block))
        assertTrue("""android:exported="true"""" in block)
    }

    @Test
    fun theParserIgnoresTheCallbackSoItIsNeverQueuedAsALink() {
        assertNull(DeepLinkParser.parse("shinsou://auth/callback?code=abc&state=xyz"))
    }
}
