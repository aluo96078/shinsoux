package dev.shinsou.kmp.local

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Which package titles say nothing about the book, so the imported file's name is shown instead. */
class LocalEpubTitlesTest {
    private val identifier = "044423a0-6dd3-4043-8b8b-b72adf6c262d"

    @Test
    fun hexDigestsOfTheUsualLengthsArePlaceholders() {
        listOf(32, 40, 64).forEach { length ->
            assertTrue(LocalEpubTitles.isPlaceholder("a1b2c3d4e5f60718".repeat(4).take(length), identifier), "length $length")
        }
        assertTrue(LocalEpubTitles.isPlaceholder("513AA11AF294405CA1F0F96B88E9605F", null))
        // Hex of another length is a word (a title like "deadbeef"), not a digest.
        assertFalse(LocalEpubTitles.isPlaceholder("deadbeef", identifier))
        assertFalse(LocalEpubTitles.isPlaceholder("a".repeat(33), identifier))
    }

    @Test
    fun uuidsAndTheBooksOwnIdentifierArePlaceholders() {
        assertTrue(LocalEpubTitles.isPlaceholder(identifier, null))
        assertTrue(LocalEpubTitles.isPlaceholder("urn:uuid:$identifier", null))
        assertTrue(LocalEpubTitles.isPlaceholder("{${identifier.uppercase()}}", null))
        assertTrue(LocalEpubTitles.isPlaceholder("isbn-9781234567897", "ISBN-9781234567897"))
        assertTrue(LocalEpubTitles.isPlaceholder(identifier, "urn:uuid:$identifier"))
    }

    @Test
    fun blankAndUnknownTitlesArePlaceholders() {
        listOf("", "   ", "Unknown", " unknown ", "Untitled", "未知", "無標題").forEach {
            assertTrue(LocalEpubTitles.isPlaceholder(it, null), "'$it'")
        }
    }

    @Test
    fun aRealTitleIsKept() {
        assertFalse(LocalEpubTitles.isPlaceholder("為了捧我推出道，我卻先出道了", identifier))
        assertFalse(LocalEpubTitles.isPlaceholder("Moby Dick", "moby-dick-2"))
        assertEquals("Moby Dick", LocalEpubTitles.displayTitle("  Moby Dick ", identifier, "file"))
    }

    @Test
    fun aPlaceholderGivesWayToTheFallback() {
        assertEquals("file", LocalEpubTitles.displayTitle("513aa11af294405ca1f0f96b88e9605f", identifier, "file"))
        assertEquals("file", LocalEpubTitles.displayTitle(null, identifier, "file"))
        assertEquals("file", LocalEpubTitles.displayTitle("Unknown", null, "file"))
    }
}
