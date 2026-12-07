package dev.shinsou.kmp.ui.browse

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CleartextConsentTest {
    @Test
    fun anyEditWithdrawsTheConsentEvenBackToTheSameValues() {
        val consent = CleartextConsent()
        assertFalse(consent.given)
        consent.set(true)
        assertTrue(consent.given)
        // Typed over and back again: the user agrees once more to what is about to be sent.
        consent.edited()
        assertFalse(consent.given)
        consent.set(true)
        consent.set(false)
        assertFalse(consent.given)
    }
}
