package dev.shinsou.kmp.network

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AppTransportSecurityDesktopTest {
    @Test
    fun theDesktopTransportLetsPlainHttpReachEveryLocalName() {
        assertFalse(SelfHostedAddressPolicy.platformEnforcesAppTransportSecurity)
        assertTrue(SelfHostedAddressPolicy.plainHttpReachable("nas.lan"))
    }
}
