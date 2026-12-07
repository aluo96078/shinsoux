package dev.shinsou.kmp.network

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AppTransportSecurityIosTest {
    @Test
    fun appTransportSecurityDecidesPlainHttpOnIos() {
        assertTrue(SelfHostedAddressPolicy.platformEnforcesAppTransportSecurity)
        assertFalse(SelfHostedAddressPolicy.plainHttpReachable("nas.lan"))
        assertTrue(SelfHostedAddressPolicy.plainHttpReachable("nas.local"))
    }
}
