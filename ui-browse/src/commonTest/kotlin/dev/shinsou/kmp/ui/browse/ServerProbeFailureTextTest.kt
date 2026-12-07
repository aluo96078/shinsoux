package dev.shinsou.kmp.ui.browse

import dev.shinsou.kmp.plugin.server.ServerCertificate
import dev.shinsou.kmp.plugin.server.ServerProbeResult.Failed.Policy
import dev.shinsou.kmp.plugin.server.ServerProbeResult.Failed.Reason
import dev.shinsou.kmp.ui.i18n.StringKey
import kotlin.test.Test
import kotlin.test.assertEquals

class ServerProbeFailureTextTest {
    @Test
    fun eachRefusalIsShownInItsOwnLocalizedSentence() {
        // No reason is shown through the English diagnostic it carries.
        assertEquals(StringKey.THE_SERVER_COULD_NOT_BE_REACHED, failureKey(Reason.UNREACHABLE, null))
        assertEquals(StringKey.A_USERNAME_CANNOT_CONTAIN_A_COLON, failureKey(Reason.POLICY, Policy.USERNAME_COLON))
        assertEquals(StringKey.THIS_CATALOGUE_DOES_NOT_CHECK_THE_KEY, failureKey(Reason.POLICY, Policy.KEY_NOT_CHECKED))
        assertEquals(StringKey.THIS_SERVER_CANNOT_CONFIRM_A_SIGN_IN, failureKey(Reason.POLICY, Policy.SIGN_IN_UNVERIFIABLE))
        assertEquals(StringKey.THE_CONNECTION_WAS_REFUSED_BY_THE_NETWORK, failureKey(Reason.POLICY, Policy.CONNECTION_REFUSED))
        assertEquals(StringKey.THE_CONNECTION_WAS_REFUSED_BY_THE_NETWORK, failureKey(Reason.POLICY, null))
        val keys = Reason.entries.filter { it != Reason.POLICY }.map { failureKey(it, null) } +
            Policy.entries.map { failureKey(Reason.POLICY, it) }
        assertEquals(keys.size, keys.toSet().size, "every reason and rule has its own sentence")
        assertEquals(false, keys.any { it == StringKey.CANNOT_REACH_THE_SERVER_X })
    }
}

class CertificateDetailsTest {
    @Test
    fun validityDatesAreWrittenAsUtcCalendarDates() {
        assertEquals("1970-01-01", utcDate(0))
        assertEquals("1969-12-31", utcDate(-1))
        assertEquals("2000-02-29", utcDate(951_782_400_000))
        assertEquals("2026-12-07", utcDate(1_796_601_600_000))
        assertEquals("2038-01-19", utcDate(2_147_483_647_000))
        val certificate = ServerCertificate("ab", "CN=books.lan", "CN=Home CA", 0, 951_782_400_000)
        assertEquals("1970-01-01" to "2000-02-29", certificateValidity(certificate))
        assertEquals("?" to "2000-02-29", certificateValidity(certificate.copy(notBeforeEpochMillis = null)))
        assertEquals(null, certificateValidity(certificate.copy(notBeforeEpochMillis = null, notAfterEpochMillis = null)))
    }
}
