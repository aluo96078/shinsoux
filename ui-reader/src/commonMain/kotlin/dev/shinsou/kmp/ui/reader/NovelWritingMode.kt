package dev.shinsou.kmp.ui.reader

import dev.shinsou.kmp.domain.model.NovelWritingModePreference
import dev.shinsou.kmp.domain.model.ReaderFeatureFlags
import dev.shinsou.kmp.domain.model.ReadingMode

/**
 * Whether a text is set vertically (docs/architecture/0010 section 3.12.1): [preference] says so for every text book, or "follow
 * the book" and the book itself is [bookVertical]. Never when the build has vertical text off.
 */
internal fun novelVerticalActive(preference: NovelWritingModePreference, bookVertical: Boolean): Boolean =
    ReaderFeatureFlags.VERTICAL_TEXT_READING && when (preference) {
        NovelWritingModePreference.FOLLOW_BOOK -> bookVertical
        NovelWritingModePreference.HORIZONTAL -> false
        NovelWritingModePreference.VERTICAL -> true
    }

/**
 * The reading mode a text is paged in (docs/architecture/0010 section 3.12.5): pages of a vertical text always turn from right to
 * left, whichever way the setting says, and the setting is not changed. The scrolling modes stay what they are; the reader scrolls
 * them sideways.
 */
internal fun effectiveNovelReadingMode(mode: ReadingMode, vertical: Boolean): ReadingMode =
    if (vertical && !isNovelContinuousMode(mode)) ReadingMode.PAGER_RTL else mode
