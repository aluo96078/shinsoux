package dev.shinsou.kmp.domain.model

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals

/** The writing direction setting of docs/architecture/0010 section 3.12.1: it has a default, so settings stored before it still decode. */
class ReaderSettingsWritingModeTest {
    private val json = Json { ignoreUnknownKeys = false }

    @Test
    fun settingsStoredBeforeTheSettingExistedDecodeAsFollowTheBook() {
        val stored = """{"readingMode":"PAGER_RTL","novelFontSizeSp":22.0,"volumeKeys":true}"""
        val settings = json.decodeFromString<ReaderSettings>(stored)
        assertEquals(NovelWritingModePreference.FOLLOW_BOOK, settings.novelWritingMode)
        assertEquals(ReadingMode.PAGER_RTL, settings.readingMode)
        assertEquals(22f, settings.novelFontSizeSp)
    }

    @Test
    fun theSettingRoundTripsAndTheOthersAreUnchanged() {
        NovelWritingModePreference.entries.forEach { preference ->
            val settings = ReaderSettings(novelWritingMode = preference)
            val again = json.decodeFromString<ReaderSettings>(json.encodeToString(ReaderSettings.serializer(), settings))
            assertEquals(settings, again)
        }
        assertEquals(NovelWritingModePreference.FOLLOW_BOOK, ReaderSettings().novelWritingMode)
    }

    @Test
    fun theBuildHasVerticalTextOn() {
        assertEquals(true, ReaderFeatureFlags.VERTICAL_TEXT_READING)
    }
}
