package dev.shinsou.kmp.network

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SelfHostedAddressPolicyTest {
    @Test
    fun normalisesSchemeHostPortAndPath() {
        val address = SelfHostedAddressPolicy.parse("  HTTPS://Komga.Example.com:8443/komga/?x=1#f ")
        assertEquals("https://komga.example.com:8443/komga", address.baseUrl)
        assertEquals("https://komga.example.com:8443", address.origin)
        assertEquals("/komga", address.path)
        assertEquals(8443, address.port)
        assertFalse(address.insecureLan)
    }

    @Test
    fun defaultsToHttpOnTheLanAndHttpsElsewhere() {
        assertEquals("http://192.168.1.20:25600", SelfHostedAddressPolicy.parse("192.168.1.20:25600").baseUrl)
        assertEquals("http://nas", SelfHostedAddressPolicy.parse("nas").baseUrl)
        assertEquals("https://books.example.org", SelfHostedAddressPolicy.parse("books.example.org").baseUrl)
        assertTrue(SelfHostedAddressPolicy.parse("http://komga.lan").insecureLan)
    }

    @Test
    fun appTransportSecurityLetsPlainHttpReachOnlyLiteralsUnqualifiedAndLocalNames() {
        listOf("192.168.1.20", "100.101.102.103", "[fd7a:115c:a1e0::1]", "fd00::5", "nas", "NAS", "localhost", "komga.local", "Komga.LOCAL")
            .forEach { assertTrue(SelfHostedAddressPolicy.plainHttpReachable(it, appTransportSecurity = true), it) }
        listOf("nas.lan", "box.home.arpa", "nas.tail1234.ts.net", "app.localhost", "books.example.org", ".local", "", "nas.local.", "[nas]")
            .forEach { assertFalse(SelfHostedAddressPolicy.plainHttpReachable(it, appTransportSecurity = true), it) }
        // Without App Transport Security the address policy alone decides.
        assertTrue(SelfHostedAddressPolicy.plainHttpReachable("nas.lan", appTransportSecurity = false))
    }

    @Test
    fun acceptsTailscaleAddressesOverHttp() {
        val cgnat = SelfHostedAddressPolicy.parse("http://100.101.102.103:5000")
        assertTrue(cgnat.insecureLan)
        assertFalse(cgnat.requiresTailnetResolution)
        assertEquals("http://[fd7a:115c:a1e0::1]:4567", SelfHostedAddressPolicy.parse("http://[fd7a:115c:a1e0::1]:4567").baseUrl)
        // 100.128.0.0 is outside 100.64.0.0/10.
        assertFailsWith<SelfHostedAddressException> { SelfHostedAddressPolicy.parse("http://100.128.0.1") }
    }

    @Test
    fun everySpellingOfOneAddressGetsTheSameAnswer() {
        // An IPv4-mapped literal is the IPv4 address it stands for.
        assertTrue(SelfHostedAddressPolicy.parse("http://[::ffff:192.168.1.2]:8080").insecureLan)
        assertTrue(SelfHostedAddressPolicy.parse("http://[0:0:0:0:0:ffff:c0a8:102]").insecureLan)
        assertTrue(SelfHostedAddressPolicy.isTailnetAddress("::ffff:100.64.0.1"))
        assertEquals(
            SelfHostedAddressException.Reason.INSECURE_PUBLIC_HOST,
            assertFailsWith<SelfHostedAddressException> { SelfHostedAddressPolicy.parse("http://[::ffff:93.184.216.34]") }.reason,
        )
        // Non-canonical IPv6 spellings: loopback in full form, ranges judged by their first word.
        assertTrue(SelfHostedAddressPolicy.isLocalOrPrivateHost("[0:0:0:0:0:0:0:1]"))
        assertTrue(SelfHostedAddressPolicy.isLocalOrPrivateHost("FE80:0000::1"))
        assertTrue(SelfHostedAddressPolicy.isLocalOrPrivateHost("fd7a:115c:a1e0:0:0:0:0:1"))
        // 0fc0:: and 00fd:: only look like fc00::/7 when leading zeros are dropped.
        assertFalse(SelfHostedAddressPolicy.isLocalOrPrivateHost("0fc0::1"))
        assertFalse(SelfHostedAddressPolicy.isLocalOrPrivateHost("fd::1"))
        assertFalse(SelfHostedAddressPolicy.isLocalOrPrivateHost("2001:db8::1"))
        // Not IPv6 at all, however much it starts like a local range.
        assertFalse(SelfHostedAddressPolicy.isLocalOrPrivateHost("fe90::bogus"))
        assertFalse(SelfHostedAddressPolicy.isLocalOrPrivateHost("fd00::1::2"))
        assertFalse(SelfHostedAddressPolicy.isTailnetAddress("fd7a:115c:a1e0:bogus"))
        // Text a lax number parser would still read: a sign, an IPv4 tail past 255 or not last,
        // a group of five digits, `::` that stands for nothing, a stray colon.
        assertFalse(SelfHostedAddressPolicy.isTailnetAddress("fd7a:115c:a1e0::192.0.2.999"))
        assertFalse(SelfHostedAddressPolicy.isTailnetAddress("fd7a:115c:a1e0::0x64.1.2.3"))
        assertFalse(SelfHostedAddressPolicy.isLocalOrPrivateHost("fe80::+1"))
        assertFalse(SelfHostedAddressPolicy.isLocalOrPrivateHost("fe80::1.2.3.4:1"))
        assertFalse(SelfHostedAddressPolicy.isLocalOrPrivateHost("fe80::00001"))
        assertFalse(SelfHostedAddressPolicy.isLocalOrPrivateHost("fe80:0:0:0::0:0:0:1"))
        assertFalse(SelfHostedAddressPolicy.isLocalOrPrivateHost("fe80:::1"))
        assertFalse(SelfHostedAddressPolicy.isLocalOrPrivateHost(":fe80::1"))
        // Digits from other scripts are not hex digits, nor decimal ones in an IPv4 part.
        assertFalse(SelfHostedAddressPolicy.isLocalOrPrivateHost("fe80::\u0661"))
        assertFalse(SelfHostedAddressPolicy.isTailnetAddress("fd7a:115c:a1e0::100.64.0.\u0661"))
        assertFalse(SelfHostedAddressPolicy.isLocalOrPrivateHost("192.168.1.\u0661"))
        assertFalse(isCanonicalIpLiteral("192.0.2.\u0661"))
        // What stays valid: a zone id, an IPv4 tail in dotted decimal, `::` at either end.
        assertTrue(SelfHostedAddressPolicy.isLocalOrPrivateHost("fe80::1%en0"))
        assertTrue(SelfHostedAddressPolicy.isTailnetAddress("fd7a:115c:a1e0::100.64.0.1"))
        assertTrue(SelfHostedAddressPolicy.isLocalOrPrivateHost("fe80:0:0:0:0:0:0::"))
        assertEquals(
            SelfHostedAddressException.Reason.INVALID,
            assertFailsWith<SelfHostedAddressException> { SelfHostedAddressPolicy.parse("http://[fe90::bogus]") }.reason,
        )
    }

    @Test
    fun anAddressIsJudgedAsTheHostAUrlParserConnectsTo() {
        // Brackets hold a valid IPv6 literal and nothing else; it is stored in one spelling.
        listOf("https://[2001:::1]", "http://[local]", "http://[nas.lan]", "http://[fe80::1%25en0]", "http://[::1", "http://nas]", "http://[]").forEach { input ->
            assertEquals(
                SelfHostedAddressException.Reason.INVALID,
                assertFailsWith<SelfHostedAddressException>(input) { SelfHostedAddressPolicy.parse(input) }.reason,
                input,
            )
        }
        val loopback = SelfHostedAddressPolicy.parse("http://[0:0:0:0:0:0:0:1]:8080/opds")
        assertEquals("::1", loopback.host)
        assertEquals("http://[::1]:8080/opds", loopback.baseUrl)
        // An IPv4 address only in dotted decimal: `010` is octal (8) and `0x7f.1` is 127.0.0.1 to a URL parser.
        listOf("http://010.0.0.1", "http://0x7f.1", "http://2130706433", "http://192.168.01.2", "http://127.1").forEach { input ->
            assertEquals(
                SelfHostedAddressException.Reason.INVALID,
                assertFailsWith<SelfHostedAddressException>(input) { SelfHostedAddressPolicy.parse(input) }.reason,
                input,
            )
        }
        assertFalse(SelfHostedAddressPolicy.isLocalOrPrivateHost("010.0.0.1"))
        assertFalse(SelfHostedAddressPolicy.isLocalOrPrivateHost("192.168.01.2"))
        assertTrue(SelfHostedAddressPolicy.parse("http://10.0.0.1").insecureLan)
        assertTrue(SelfHostedAddressPolicy.parse("http://192.168.1.0.").insecureLan)
        assertEquals("cafe.lan", SelfHostedAddressPolicy.parse("http://cafe.lan").host)
    }

    @Test
    fun magicDnsNamesNeedAResolverCheckForHttp() {
        val address = SelfHostedAddressPolicy.parse("http://nas.tail1234.ts.net:25600")
        assertTrue(address.insecureLan)
        assertTrue(address.requiresTailnetResolution)
        assertFalse(SelfHostedAddressPolicy.parse("https://nas.tail1234.ts.net").requiresTailnetResolution)
        assertFalse(SelfHostedAddressPolicy.isTailnetName("ts.net"))
        assertTrue(SelfHostedAddressPolicy.isTailnetAddress("100.64.0.1"))
        assertTrue(SelfHostedAddressPolicy.isTailnetAddress("[fd7a:115c:a1e0:ab12::1]"))
        assertFalse(SelfHostedAddressPolicy.isTailnetAddress("93.184.216.34"))
        assertFalse(SelfHostedAddressPolicy.isTailnetAddress("fd00::1"))
    }

    @Test
    fun rejectsUnsafeOrMalformedAddresses() {
        fun reason(input: String) = assertFailsWith<SelfHostedAddressException> { SelfHostedAddressPolicy.parse(input) }.reason
        assertEquals(SelfHostedAddressException.Reason.EMPTY, reason("   "))
        assertEquals(SelfHostedAddressException.Reason.UNSUPPORTED_SCHEME, reason("ftp://nas"))
        assertEquals(SelfHostedAddressException.Reason.INSECURE_PUBLIC_HOST, reason("http://books.example.org"))
        assertEquals(SelfHostedAddressException.Reason.INVALID, reason("https://user:pass@books.example.org"))
        assertEquals(SelfHostedAddressException.Reason.INVALID, reason("https://books.example.org:0"))
        assertEquals(SelfHostedAddressException.Reason.INVALID, reason("https://books.example.org:"))
        assertEquals(SelfHostedAddressException.Reason.INVALID, reason("https://books example.org"))
    }
}
