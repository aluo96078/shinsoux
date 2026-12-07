package dev.shinsou.kmp.reader

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * WKContentRuleList refuses a url-filter with alternation or grouping ("Compiling failed"), which kept
 * every EPUB from opening on iOS. The rules are checked here, where no WebKit is, against what its dialect allows.
 */
class EpubNetworkBlockRulesTest {
    private val rules: JsonArray = Json.parseToJsonElement(EPUB_EXTERNAL_NETWORK_BLOCK_RULES).jsonArray

    @Test
    fun everyRuleBlocksOneSchemeInTheDialectWebKitCompiles() {
        assertEquals(EPUB_EXTERNAL_NETWORK_BLOCK_SCHEMES.size, rules.size)
        rules.forEach { rule ->
            val filter = rule.jsonObject.getValue("trigger").jsonObject.getValue("url-filter").jsonPrimitive.content
            assertEquals("block", rule.jsonObject.getValue("action").jsonObject.getValue("type").jsonPrimitive.content)
            listOf('|', '(', ')', '{', '}').forEach { unsupported ->
                assertFalse(unsupported in filter, "'$filter' uses '$unsupported', which WebKit's content blocker does not compile")
            }
        }
    }

    @Test
    fun theNetworkAndTheDevicesFilesAreBlockedButNotThePrivatePublicationScheme() {
        val filters = EPUB_EXTERNAL_NETWORK_BLOCK_SCHEMES
        listOf("https:", "http:", "wss:", "ws:", "ftp:", "file:", "filesystem:", "blob:").forEach { scheme ->
            assertTrue(filters.any { Regex(it, RegexOption.IGNORE_CASE).containsMatchIn(scheme + "//x/") }, scheme)
        }
        assertFalse(filters.any { Regex(it, RegexOption.IGNORE_CASE).containsMatchIn("shinsou-epub://publication/a/index.html") })
    }
}
