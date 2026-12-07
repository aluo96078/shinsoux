package dev.shinsou.kmp.ui.work

import dev.shinsou.kmp.contract.LocalWorkKind
import dev.shinsou.kmp.contract.LocalWorkPhase
import dev.shinsou.kmp.contract.LocalWorkProgress
import dev.shinsou.kmp.contract.LocalWorkUnit
import dev.shinsou.kmp.ui.i18n.ShinsouStrings
import dev.shinsou.kmp.ui.i18n.StringKey
import dev.shinsou.kmp.ui.i18n.text

/*
 * The words of the long local work (docs/architecture/0011 section 3.8, stage S8): its title, the name of the stage it is in and how far
 * it is, in the user's language. The screen's card, the Android notification and the messages that follow it use the same ones.
 */

private const val KIBIBYTE: Long = 1024L
private const val MEBIBYTE: Long = KIBIBYTE * 1024L
private const val GIBIBYTE: Long = MEBIBYTE * 1024L

/**
 * [bytes] as a person reads a size: one decimal in GiB (the unit of a book that needs this screen), whole MiB and KiB below it. A
 * space is never a number of its own: "1.5 GiB", not "1.5GiB".
 */
public fun formatWorkBytes(bytes: Long): String {
    val value = bytes.coerceAtLeast(0L)
    return when {
        value >= GIBIBYTE -> {
            val tenths = (value * 10 + GIBIBYTE / 2) / GIBIBYTE
            "${tenths / 10}.${tenths % 10} GiB"
        }
        value >= MEBIBYTE -> "${(value + MEBIBYTE / 2) / MEBIBYTE} MiB"
        else -> "${(value + KIBIBYTE / 2) / KIBIBYTE} KiB"
    }
}

/** What the work is called: "Importing “book”" and the like. */
public fun ShinsouStrings.workTitle(kind: LocalWorkKind, name: String?): String {
    val shown = name.orEmpty()
    return when (kind) {
        LocalWorkKind.IMPORT -> text(StringKey.WORK_TITLE_IMPORT, shown)
        LocalWorkKind.RESPLIT -> text(StringKey.WORK_TITLE_RESPLIT, shown)
        LocalWorkKind.READ_AS_RICH_TEXT -> text(StringKey.WORK_TITLE_READ_AS_TEXT, shown)
        LocalWorkKind.UPGRADE_TO_RICH_TEXT -> text(StringKey.WORK_TITLE_UPGRADE, shown)
        LocalWorkKind.BACK_TO_EPUB_LAYOUT -> text(StringKey.WORK_TITLE_REVERT, shown)
        LocalWorkKind.BACKUP -> text(StringKey.WORK_TITLE_BACKUP)
        LocalWorkKind.RESTORE -> text(StringKey.WORK_TITLE_RESTORE)
    }
}

/**
 * What the work is called while it runs: [workTitle], or, for a batch import of several books, the book it is in ("Book 2 of 7: name"); the
 * numbers shown next to it ([workProgressLine]) are that book's own.
 */
public fun ShinsouStrings.workHeadline(work: LocalWorkState): String {
    val progress = work.progress
    return when {
        progress.batchTotal > 1 -> text(StringKey.WORK_BATCH_ITEM, progress.batchIndex, progress.batchTotal, progress.batchName.orEmpty())
        progress.batchTotal == 1 -> workTitle(work.kind, progress.batchName ?: work.name)
        else -> workTitle(work.kind, work.name)
    }
}

/** The name of the stage the work is in. */
public fun ShinsouStrings.workPhase(phase: LocalWorkPhase): String = text(
    when (phase) {
        LocalWorkPhase.PREPARING -> StringKey.WORK_PHASE_PREPARING
        LocalWorkPhase.READING_FILE -> StringKey.WORK_PHASE_READING_FILE
        LocalWorkPhase.DECODING_TEXT -> StringKey.WORK_PHASE_DECODING_TEXT
        LocalWorkPhase.FINDING_CHAPTERS -> StringKey.WORK_PHASE_FINDING_CHAPTERS
        LocalWorkPhase.CHECKING_BOOK -> StringKey.WORK_PHASE_CHECKING_BOOK
        LocalWorkPhase.EXTRACTING_TEXT -> StringKey.WORK_PHASE_EXTRACTING_TEXT
        LocalWorkPhase.SAVING_CHAPTERS -> StringKey.WORK_PHASE_SAVING_CHAPTERS
        LocalWorkPhase.FINISHING -> StringKey.WORK_PHASE_FINISHING
        LocalWorkPhase.CREATING_BACKUP -> StringKey.WORK_PHASE_CREATING_BACKUP
        LocalWorkPhase.WRITING_BACKUP -> StringKey.WORK_PHASE_WRITING_BACKUP
        LocalWorkPhase.RESTORING_BACKUP -> StringKey.WORK_PHASE_RESTORING_BACKUP
    },
)

/** How far the stage is: "1.2 GiB of 3.4 GiB", "Chapter 12 of 340", "2.1 GiB read" (no total); null when nothing is known. */
public fun ShinsouStrings.workProgressLine(progress: LocalWorkProgress): String? = when (progress.unit) {
    LocalWorkUnit.NONE -> null
    LocalWorkUnit.BYTES ->
        if (progress.total > 0L) {
            text(
                StringKey.WORK_PROGRESS_OF,
                formatWorkBytes(progress.done.coerceAtMost(progress.total)),
                formatWorkBytes(progress.total),
            )
        } else if (progress.done > 0L) {
            text(StringKey.WORK_PROGRESS_BYTES_READ, formatWorkBytes(progress.done))
        } else {
            null
        }
    LocalWorkUnit.CHAPTERS -> if (progress.total > 0L) text(StringKey.WORK_PROGRESS_CHAPTERS, progress.done, progress.total) else null
    LocalWorkUnit.ITEMS -> if (progress.total > 0L) text(StringKey.WORK_PROGRESS_OF, progress.done, progress.total) else null
}

/** The line that says an import goes on from an earlier one, or null when it does not. */
public fun ShinsouStrings.workResumedLine(progress: LocalWorkProgress): String? =
    if (progress.resumedChapters > 0) text(StringKey.WORK_RESUMED, progress.resumedChapters) else null
